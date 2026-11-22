package app.rawline.mobile.bg

import androidx.core.app.NotificationCompat
import app.rawline.mobile.R
import app.rawline.mobile.SagerNet
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.app
import app.rawline.mobile.ktx.readableMessage
import app.rawline.mobile.policy.SubscriptionAccessPolicy
import app.rawline.core.mobile.DiagnosticsRequest
import app.rawline.core.mobile.Mobile
import java.io.File

/**
 * :bg side of ICoreService.captureDiagnostics (core/mobile/diagnostics.go): the core profiles the process it runs in,
 * which is this one. Keeps the service in the foreground for the window, so the capture survives the app going to the
 * background while the user reproduces a problem.
 */
object CoreDiagnostics {

    private const val FOREGROUND_REASON = "diagnostics"

    /** Blocks the binder thread for the window; returns "" or the error. */
    fun capture(
        durationMs: Int,
        contention: Boolean,
        trace: Boolean,
        attachmentPaths: Array<String>,
        outputPath: String,
    ): String {
        return try {
            val runningId = CoreRuntime.running?.profileId
                ?: DataStore.currentProfile.takeIf { it > 0L }
            val runningGroup = runningId?.let { SagerDatabase.proxyDao.getById(it)?.groupId }
                ?.let { SagerDatabase.groupDao.getById(it) }
            if (SubscriptionAccessPolicy.isManaged(runningGroup)) {
                return app.getString(R.string.managed_diagnostics_disabled)
            }
            val request = DiagnosticsRequest()
            request.durationMs = durationMs
            request.contention = contention
            request.trace = trace
            for (path in attachmentPaths) {
                val file = File(path)
                if (file.isFile) request.addAttachment(file.name, file.readBytes())
            }
            CoreForeground.acquire(FOREGROUND_REASON, notification())
            try {
                Mobile.captureDiagnostics(request, outputPath)
            } finally {
                CoreForeground.release(FOREGROUND_REASON)
            }
            ""
        } catch (e: Throwable) {
            Logs.w(e)
            e.readableMessage
        }
    }

    fun stop() = Mobile.stopDiagnostics()

    private fun notification() = NotificationCompat.Builder(app, CoreForeground.CHANNEL)
        .setSmallIcon(R.drawable.ic_rawline_tile)
        .setContentTitle(app.getString(R.string.app_name))
        .setContentText(app.getString(R.string.diagnostics_notification))
        .setProgress(0, 0, true)
        .setOngoing(true)
        .setSilent(true)
        .setShowWhen(false)
        .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        .setContentIntent(SagerNet.configureIntent(app))
        .build()
}
