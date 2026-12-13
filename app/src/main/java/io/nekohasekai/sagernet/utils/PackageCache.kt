package app.rawline.mobile.utils

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import app.rawline.mobile.bg.PerAppReconnectPolicy
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.app
import app.rawline.mobile.ktx.runOnIoDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object PackageCache {

    /** UserHandle.PER_USER_RANGE (hidden API). */
    const val PER_USER_RANGE = 100000

    private const val RELOAD_DELAY_MS = 1000L
    private const val PACKAGE_ADDED_DEBOUNCE_MS = PerAppReconnectPolicy.BURST_WINDOW_MS

    fun interface PackageAddedListener {
        fun onPackagesAdded(addedPackages: Set<String>)
    }

    /**
     * One complete listing. A reload builds the next one aside and publishes it whole, so readers (the core's
     * connection owner lookups on Go threads among them) never see a half-built map and never wait for a reload.
     */
    class Snapshot(
        internal val generation: Long,
        val installedApps: Map<String, ApplicationInfo>,
        val packageMap: Map<String, Int>,
        val uidMap: Map<Int, List<String>>,
    ) {
        private val labels = ConcurrentHashMap<String, String>()
        private val appIdMap by lazy { uidMap.mapKeys { it.key % PER_USER_RANGE } }

        /**
         * The packages of [uid]. The listing holds this user's apps only, so a uid of another user or profile (a dual
         * app, the work profile, the private space: userId * [PER_USER_RANGE] + appId) falls back to its app id.
         */
        fun packagesOf(uid: Int): List<String> = uidMap[uid] ?: appIdMap[uid % PER_USER_RANGE].orEmpty()

        fun loadLabel(packageName: String): String {
            labels[packageName]?.let { return it }
            val info = installedApps[packageName] ?: return packageName
            return info.loadLabel(app.packageManager).toString().also { labels[packageName] = it }
        }
    }

    @Volatile
    private var current: Snapshot? = null
    private val generations = AtomicLong()
    private val publishLock = Any()
    private val loaded = Mutex(true)
    private val initialLoadReleased = AtomicBoolean(false)
    private val registerd = AtomicBoolean(false)

    val installedApps: Map<String, ApplicationInfo> get() = snapshot().installedApps
    val packageMap: Map<String, Int> get() = snapshot().packageMap
    val uidMap: Map<Int, List<String>> get() = snapshot().uidMap

    /** The coalesced reload after package broadcasts; touched on the main thread only. */
    private var pendingReload: Job? = null
    private val packageAddedListeners = CopyOnWriteArrayList<PackageAddedListener>()
    private val pendingAddedLock = Any()
    private val pendingAddedPackages = LinkedHashMap<String, Int?>()
    private var lastAddedElapsedMs: Long = -1L

    fun addPackageAddedListener(listener: PackageAddedListener) {
        packageAddedListeners.addIfAbsent(listener)
    }

    fun removePackageAddedListener(listener: PackageAddedListener) {
        packageAddedListeners.remove(listener)
    }

    // called from init (suspend)
    fun register() {
        if (registerd.getAndSet(true)) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val action = intent.action
                val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                // An update sends REMOVED (replacing) and then ADDED: the ADDED one is enough.
                if (action == Intent.ACTION_PACKAGE_REMOVED && replacing) return
                val pkg = intent.data?.schemeSpecificPart?.trim().orEmpty()
                val extraUid = intent.getIntExtra(Intent.EXTRA_UID, -1).takeIf { it >= 0 }
                val previousSnapshot = current
                val previousUid = if (pkg.isNotEmpty()) previousSnapshot?.packageMap?.get(pkg) else null
                val wasAlreadyTracked = previousSnapshot != null && previousUid != null
                val nowElapsedMs = SystemClock.elapsedRealtime()
                val delayMs = synchronized(pendingAddedLock) {
                    if (PerAppReconnectPolicy.isEligiblePackageAdded(
                            action = action,
                            isReplacing = replacing,
                            packageName = pkg,
                            wasAlreadyTracked = wasAlreadyTracked,
                            previousUid = previousUid,
                            addedUid = extraUid,
                        )
                    ) {
                        val computedDelay = PerAppReconnectPolicy.computePackageAddedDelayMs(
                            nowElapsedMs = nowElapsedMs,
                            lastAddedElapsedMs = lastAddedElapsedMs,
                            hasPendingAdded = pendingAddedPackages.isNotEmpty(),
                            windowMs = PACKAGE_ADDED_DEBOUNCE_MS,
                        )
                        lastAddedElapsedMs = nowElapsedMs
                        pendingAddedPackages[pkg] = extraUid
                        computedDelay
                    } else {
                        if (action == Intent.ACTION_PACKAGE_REMOVED && !replacing && pkg.isNotEmpty()) {
                            pendingAddedPackages.remove(pkg)
                        }
                        if (pendingAddedPackages.isNotEmpty()) PACKAGE_ADDED_DEBOUNCE_MS else RELOAD_DELAY_MS
                    }
                }
                // Single fresh install reloads immediately; 2+ installs within 1.75 s coalesce until the burst settles.
                pendingReload?.cancel()
                pendingReload = runOnIoDispatcher {
                    if (delayMs > 0L) delay(delayMs)
                    try {
                        val candidates = synchronized(pendingAddedLock) {
                            LinkedHashMap(pendingAddedPackages)
                        }
                        val fresh = reload(ensurePackages = candidates)
                        ensureActive()
                        val added = synchronized(pendingAddedLock) {
                            if (pendingAddedPackages.isEmpty()) {
                                emptySet()
                            } else {
                                pendingAddedPackages.keys
                                    .filter { it in fresh.packageMap }
                                    .toCollection(LinkedHashSet())
                                    .also { pendingAddedPackages.clear() }
                            }
                        }
                        if (added.isNotEmpty()) {
                            for (listener in packageAddedListeners) {
                                try {
                                    listener.onPackagesAdded(added)
                                } catch (e: Exception) {
                                    Logs.w(e)
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logs.w(e)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        var receiverRegistered = false
        try {
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            receiverRegistered = true
            reload()
        } catch (e: Throwable) {
            if (!receiverRegistered) registerd.set(false)
            Logs.w("PackageCache.register failed", e)
        } finally {
            if (initialLoadReleased.compareAndSet(false, true)) {
                loaded.unlock()
            }
        }
    }

    /** Returns the published listing: this one, or a newer one that a later reload already put in place. */
    @SuppressLint("InlinedApi")
    fun reload(ensurePackages: Map<String, Int?> = emptyMap()): Snapshot {
        val generation = generations.incrementAndGet()
        // Query ApplicationInfo once with flags = 0 (no GET_META_DATA and no separate PackageInfo IPC):
        // GET_META_DATA deserializes every APK's manifest meta-data Bundle over Binder IPC (a multi-second stall
        // on cold start), and every consumer only needs packageName, uid, flags, label, and icon.
        val installed = app.packageManager.getInstalledApplications(0)
        val installedApps = HashMap<String, ApplicationInfo>((installed.size + ensurePackages.size) * 2)
        val packageMap = HashMap<String, Int>((installed.size + ensurePackages.size) * 2)
        val uidMap = HashMap<Int, MutableList<String>>(installed.size + ensurePackages.size)
        for (info in installed) {
            val pkg = info.packageName
            installedApps[pkg] = info
            packageMap[pkg] = info.uid
            uidMap.getOrPut(info.uid) { ArrayList(2) }.add(pkg)
        }
        for ((pkg, fallbackUid) in ensurePackages) {
            if (pkg.isBlank() || pkg in packageMap) continue
            var notFound = false
            val info = try {
                app.packageManager.getApplicationInfo(pkg, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                notFound = true
                null
            } catch (_: Throwable) {
                null
            }
            if (info != null) {
                installedApps[pkg] = info
                packageMap[pkg] = info.uid
                uidMap.getOrPut(info.uid) { ArrayList(2) }.add(pkg)
            } else if (!notFound && fallbackUid != null && fallbackUid >= 0) {
                // OEM package-list restrictions (e.g. MIUI GET_INSTALLED_APPS) can omit an app from
                // getInstalledApplications while ACTION_PACKAGE_ADDED still delivers its package & UID.
                packageMap[pkg] = fallbackUid
                uidMap.getOrPut(fallbackUid) { ArrayList(2) }.add(pkg)
            }
        }
        val fresh = Snapshot(
            generation,
            installedApps,
            packageMap,
            uidMap,
        )
        // Reloads run unserialized (after package broadcasts and for the app lists, both on IO), so one that queried
        // earlier must not replace a listing published by a later one.
        return synchronized(publishLock) {
            current?.takeIf { it.generation > generation } ?: fresh.also { current = it }
        }
    }

    /** The published listing, waiting for the first load when there is none yet. Take it once per lookup. */
    fun snapshot(): Snapshot = current ?: run {
        awaitLoadSync()
        // A failed first load must not hang or crash the core's owner lookups (Go callback threads).
        current ?: Snapshot(0, emptyMap(), emptyMap(), emptyMap())
    }

    operator fun get(uid: Int) = snapshot().uidMap[uid]
    operator fun get(packageName: String) = snapshot().packageMap[packageName]

    fun awaitLoadSync() {
        if (current != null) return
        register()
        runBlocking {
            loaded.withLock {
                // just await
            }
        }
    }

    fun loadLabel(packageName: String) = snapshot().loadLabel(packageName)

}