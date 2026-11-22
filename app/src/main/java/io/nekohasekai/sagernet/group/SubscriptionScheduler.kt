package app.rawline.mobile.group

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteCoroutineWorker
import androidx.work.multiprocess.RemoteListenableWorker
import androidx.work.multiprocess.RemoteWorkManager
import androidx.work.multiprocess.RemoteWorkerService
import com.google.common.util.concurrent.ListenableFuture
import app.rawline.mobile.R
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.app
import app.rawline.mobile.ktx.runOnDefaultDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The automatic subscription update (GroupUpdater::CheckAutoUpdate on PeriodicRunner, mainwindow_setup.cpp): each
 * group follows its own [interval] and is due that long after its last successful update or automatic attempt.
 * WorkManager polls at the common period of those intervals and the worker queues the due groups in :bg. Anything
 * [interval] reads changing calls [schedule]; a poll that finds the plan changed reschedules itself.
 *
 * WorkManager honours the initial delay only on the first enqueue, so the polls keep their own grid while manual
 * refreshes move the due times off it: a poll takes every group due before the middle of the next period, which never
 * skips a cycle and starts a group at most half a period early.
 */
object SubscriptionScheduler {

    const val MIN_INTERVAL_MINUTES = 30

    private const val WORK_NAME = "RawlineSubscriptionScheduler"
    private const val OLD_WORK_NAME = "SubscriptionScheduler"

    /** The per-group updater of v11 and older, whose worker class is gone. */
    private const val LEGACY_WORK_NAME = "SubscriptionUpdater"

    private const val KEY_PERIOD = "period"

    /** autoAttempts (GroupUpdater.hpp): in :bg memory, so a new :bg process retries a failing group once. */
    private val attempts = ConcurrentHashMap<Long, Long>()

    /** Keep manual updates alive after the activity closes, without a foreground notification. */
    fun holdQueue() {
        runOnDefaultDispatcher {
            try {
                val request=OneTimeWorkRequest.Builder(QueueTask::class.java).setInputData(
                    Data.Builder()
                        .putString(RemoteListenableWorker.ARGUMENT_PACKAGE_NAME,app.packageName)
                        .putString(RemoteListenableWorker.ARGUMENT_CLASS_NAME,RemoteWorkerService::class.java.name)
                        .build()
                ).build()
                RemoteWorkManager.getInstance(app).enqueueUniqueWork("SubscriptionQueue",ExistingWorkPolicy.APPEND_OR_REPLACE,listOf(request)).await()
            } catch(e: Exception) { Logs.w("SubscriptionScheduler: queue worker failed",e) }
        }
    }

    class QueueTask(appContext: Context,params: WorkerParameters):RemoteCoroutineWorker(appContext,params) {
        override suspend fun doRemoteWork(): Result {
            SubscriptionQueue.awaitIdle()
            return Result.success()
        }
    }

    /**
     * A subscription's own period, else (with sub_server_interval on) the period its server asks for, else
     * sub_auto_update; null when it is not updated automatically. The server period only replaces the common one, so
     * it never turns automatic updates on by itself, and it is kept within [MIN_INTERVAL_MINUTES] and a week.
     */
    fun intervalOf(group: app.rawline.mobile.database.ProxyGroup): Int? {
        if (group.url.isEmpty() || group.archive || group.skipAutoUpdate) return null
        val common = DataStore.subAutoUpdate.takeIf { it >= MIN_INTERVAL_MINUTES } ?: return null
        val respectServer = group.subOptions.respectServerInterval
            ?: (DataStore.subServerInterval && DataStore.subRespectServerInterval)
        val serverHours = if (respectServer) group.subInfo.serverInterval else 0
        if (serverHours > 0) {
            return (serverHours.toLong() * 60L)
                .coerceIn(MIN_INTERVAL_MINUTES.toLong(), MAX_SERVER_INTERVAL_MINUTES.toLong())
                .toInt()
        }
        group.subOptions.autoUpdateMinutes.takeIf { it >= MIN_INTERVAL_MINUTES }?.let { return it }
        group.subOptions.updateInterval.takeIf { it >= MIN_INTERVAL_MINUTES }?.let { return it }
        return common
    }

    internal const val MAX_SERVER_INTERVAL_MINUTES = 7 * 24 * 60

    /** The worker wakes at the shortest period in use; each run refreshes only the subscriptions that are due. */
    private fun shortestInterval(): Int = GroupRepo.all().mapNotNull(::intervalOf).minOrNull() ?: 0

    /** A run a little early (WorkManager timing) still counts, so a period is never skipped whole. */
    private fun due(group: app.rawline.mobile.database.ProxyGroup, interval: Int, now: Long) =
        now - group.subLastUpdate >= interval * 60L * 9 / 10

    /**
     * ResolveAutoUpdate (GroupUpdater.cpp:429-440) in seconds, 0 = not updated automatically: the server's
     * profile-update-interval when followed and sent, else the group's interval, else sub_auto_update. Nothing is
     * automatic while sub_auto_update is off.
     */
    fun interval(
        group: ProxyGroup,
        global: Int = DataStore.subAutoUpdate,
        respectServer: Boolean = DataStore.subRespectServerInterval,
    ): Long {
        if (global < MIN_INTERVAL_MINUTES || group.url.isEmpty() || group.archive || group.skipAutoUpdate) return 0L
        val options = group.subOptions
        val serverHours = group.subInfo.serverInterval
        if ((options.respectServerInterval ?: respectServer) && serverHours > 0) {
            val minutes = (serverHours.toLong() * 60L).coerceIn(MIN_INTERVAL_MINUTES.toLong(), MAX_SERVER_INTERVAL_MINUTES.toLong())
            return minutes * 60L
        }
        if (options.updateInterval > 0) return maxOf(options.updateInterval, MIN_INTERVAL_MINUTES) * 60L
        return global * 60L
    }

    /** Whether [group]'s automatic update follows the server's interval when it sends one. */
    fun followsServerInterval(group: ProxyGroup): Boolean =
        group.subOptions.respectServerInterval ?: DataStore.subRespectServerInterval

    /** autoUpdateDue (GroupUpdater.cpp:519-523): a failed attempt waits the interval too. */
    private fun due(group: ProxyGroup, interval: Long): Long {
        val last = maxOf(group.subLastUpdate, attempts[group.id] ?: 0L)
        return if (last <= 0) 0 else last + interval
    }

    private class Plan(val period: Long, val initialDelay: Long)

    /** The poll period is the intervals' greatest common divisor (at least [MIN_INTERVAL_MINUTES]); null = no poll. */
    private fun plan(now: Long): Plan? {
        val global = DataStore.subAutoUpdate
        if (global < MIN_INTERVAL_MINUTES) return null
        val respectServer = DataStore.subRespectServerInterval
        var period = 0L
        var next = Long.MAX_VALUE
        for (group in GroupRepo.all()) {
            val interval = interval(group, global, respectServer)
            if (interval <= 0) continue
            period = gcd(period, interval)
            next = minOf(next, due(group, interval))
        }
        if (period <= 0) return null
        period = period.coerceAtLeast(MIN_INTERVAL_MINUTES * 60L)
        return Plan(period, (next - now).coerceIn(0L, period))
    }

    private tailrec fun gcd(a: Long, b: Long): Long = if (b == 0L) a else gcd(b, a % b)

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000

    /**
     * Plans the periodic poll from the groups and the settings, or cancels it while nothing is updated automatically.
     * UPDATE (app start included) registers the job again whatever happened to it, and keeps the current period's start.
     */
    fun schedule() {
        runOnDefaultDispatcher {
            try {
                val workManager = RemoteWorkManager.getInstance(app)
                workManager.cancelUniqueWork(LEGACY_WORK_NAME).await()
                workManager.cancelUniqueWork(OLD_WORK_NAME).await()
                val plan = plan(nowSeconds())
                if (plan == null) {
                    workManager.cancelUniqueWork(WORK_NAME).await()
                    return@runOnDefaultDispatcher
                }
                val request = PeriodicWorkRequest.Builder(UpdateTask::class.java, plan.period, TimeUnit.SECONDS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInitialDelay(plan.initialDelay, TimeUnit.SECONDS)
                    .setInputData(
                        // The worker runs in the :bg process, where the queue lives.
                        Data.Builder()
                            .putString(RemoteListenableWorker.ARGUMENT_PACKAGE_NAME, app.packageName)
                            .putString(RemoteListenableWorker.ARGUMENT_CLASS_NAME, RemoteWorkerService::class.java.name)
                            .putLong(KEY_PERIOD, plan.period)
                            .build()
                    )
                    .build()
                workManager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request).await()
            } catch (e: Throwable) {
                Logs.w("SubscriptionScheduler: scheduling failed", e)
            }
        }
    }

    /**
     * CheckAutoUpdate (GroupUpdater.cpp:525-535) for a poll every [period] seconds: queues every group due before the
     * middle of the next period in tab order; returns how many.
     */
    private fun checkAutoUpdate(period: Long): Int {
        val now = nowSeconds()
        val horizon = now + period / 2
        val global = DataStore.subAutoUpdate
        val respectServer = DataStore.subRespectServerInterval
        var queued = 0
        for (group in GroupRepo.all()) {
            val interval = interval(group, global, respectServer)
            if (interval <= 0 || due(group, interval) > horizon) continue
            attempts[group.id] = now
            Logs.i(app.getString(R.string.subs_auto_update_running, group.displayName()))
            // Failures go to the log only (notifyErrors is off for a background refresh).
            SubscriptionQueue.refreshGroup(group.id, showDiff = false, foreground = false)
            queued++
        }
        return queued
    }

    private suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { cont ->
        addListener({
            try {
                cont.resume(get())
            } catch (e: Throwable) {
                cont.resumeWithException(e)
            }
        }, { it.run() })
    }

    class UpdateTask(appContext: Context, params: WorkerParameters) : RemoteCoroutineWorker(appContext, params) {
        override suspend fun doRemoteWork(): Result {
            val period = inputData.getLong(KEY_PERIOD, 0L)
            if (checkAutoUpdate(period.takeIf { it > 0 } ?: (MIN_INTERVAL_MINUTES * 60L)) > 0) SubscriptionQueue.awaitIdle()
            // The plan moved without a reschedule (a restored backup, a server interval, a removed group): follow it.
            if (plan(nowSeconds())?.period != period) schedule()
            return Result.success()
        }
    }

    /** Refreshes the subscriptions whose period has passed; the periodic worker and [watch] share it. */
    private val refreshing = kotlinx.coroutines.sync.Mutex()
    suspend fun refreshDue() = refreshing.withLock {
        val now = System.currentTimeMillis() / 1000
        val groups = GroupRepo.all().filter { group -> intervalOf(group)?.let { due(group, it, now) } == true }
        if (groups.isEmpty()) return@withLock
        DataStore.subAutoUpdateLast = now
        Logs.i(app.getString(R.string.subs_auto_update_running, app.getString(R.string.subs_auto_update_task)))
        for (group in groups) SubscriptionQueue.refreshGroup(group.id, false, foreground = false)
        SubscriptionQueue.awaitIdle()
    }

    /**
     * While a profile runs, its foreground service keeps :bg awake, so the service looks for due subscriptions itself:
     * vivo and Xiaomi defer WorkManager's periodic work for hours, and updates stopped until the app was opened.
     */
    fun watch(): kotlinx.coroutines.Job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
        while (isActive) {
            delay(5 * 60_000L)
            try { refreshDue() } catch (e: Exception) { Logs.w("SubscriptionScheduler: update while connected failed", e) }
        }
    }
}
