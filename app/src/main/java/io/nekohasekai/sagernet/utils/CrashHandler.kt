package app.rawline.mobile.utils

import android.content.Intent
import android.os.Process
import android.util.Log
import com.jakewharton.processphoenix.ProcessPhoenix
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.app
import app.rawline.mobile.ui.BlankActivity
import kotlin.system.exitProcess

/** Logs an uncaught exception and restarts into [BlankActivity], which shares a redacted log export. */
object CrashHandler : Thread.UncaughtExceptionHandler {

    /** Set by [BlankActivity] in the reborn process: a crash there must not start another report, or it loops. */
    @Volatile
    var reporting = false

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        if (reporting || runCatching { moe.matsuri.nb4a.utils.CoreLog.logLevel == "panic" }.getOrDefault(false)) {
            Process.killProcess(Process.myPid())
            exitProcess(10)
        }

        try {
            Log.e(thread.toString(), throwable.stackTraceToString())
        } catch (e: Exception) {
        }

        try {
            Logs.e(thread.toString())
            Logs.e(throwable.stackTraceToString())
        } catch (e: Exception) {
        }

        ProcessPhoenix.triggerRebirth(app, Intent(app, BlankActivity::class.java).apply {
            putExtra(BlankActivity.EXTRA_SEND_LOG, true)
        })
    }
}
