package app.rawline.mobile.bg.carrier

import android.content.Context
import android.os.Build
import android.system.Os
import app.rawline.mobile.R
import java.io.File

/**
 * Android 7.0 ships without ISRG Root X1 (added in 7.1.1), so Go helpers that read the system store reject every
 * Let's Encrypt site: VK Teams (u.myteam.vmailru.net), many subscription hosts and relay panels.
 * Go reads SSL_CERT_FILE in addition to the system directories, so pointing it at the bundled root only adds trust.
 */
object NativeRoots {
    private const val NAME = "native-roots.pem"
    @Volatile private var path: String? = null

    /** SDK_INT is 0 on the JVM of unit tests, which has no Android trust store to fix. */
    fun needed() = Build.VERSION.SDK_INT in 1 until Build.VERSION_CODES.O

    /** Writes the bundled roots once and exports them for in-process Go code and every child process. */
    fun install(context: Context) {
        if (!needed()) return
        runCatching {
            val file = File(context.noBackupFilesDir, NAME)
            val bytes = context.resources.openRawResource(R.raw.isrg_root_x1).use { it.readBytes() }
            if (!file.isFile || !file.readBytes().contentEquals(bytes)) {
                val temp = File(file.parentFile, "$NAME.tmp")
                temp.writeBytes(bytes)
                check(temp.renameTo(file))
            }
            path = file.absolutePath
            if (Os.getenv("SSL_CERT_FILE").isNullOrEmpty()) Os.setenv("SSL_CERT_FILE", file.absolutePath, true)
        }
    }

    /** Adds the roots to a ProcessBuilder environment: the copy may predate [install]. */
    fun apply(context: Context, environment: MutableMap<String, String>) {
        if (!needed()) return
        if (path == null) install(context)
        path?.let { environment.putIfAbsent("SSL_CERT_FILE", it) }
    }
}
