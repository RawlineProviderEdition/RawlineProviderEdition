package app.rawline.mobile.bg.carrier

import android.content.Context
import android.os.Build
import android.system.Os
import app.rawline.mobile.R
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Go helpers read the system store as the factory left it, and an old one rejects newer certificate authorities: Android 7.0
 * has no ISRG Root X1 (VK Teams, many subscriptions and panels), Android < 14 has no GlobalSign Root R46 (Kontur Talk).
 * Updates to the store since Android 14 live in an APEX that Go never reads, so every version gets the full bundled roots.
 * Go reads SSL_CERT_FILE in addition to the system directories, so pointing it at them only adds trust.
 */
object NativeRoots {
    private const val NAME = "native-roots.pem"
    @Volatile private var path: String? = null

    /** SDK_INT is 0 on the JVM of unit tests, which has no Android trust store to fix. */
    fun needed(sdkInt: Int = Build.VERSION.SDK_INT) = sdkInt > 0

    /** Full modern root CA bundle (`native_roots.pem`) is safe for carriers across all Android versions. */
    fun neededForCarrier(kind: CarrierKind, sdkInt: Int = Build.VERSION.SDK_INT): Boolean = needed(sdkInt)

    internal fun combinePem(vararg certs: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (cert in certs) {
            if (cert.isEmpty()) continue
            out.write(cert)
            if (cert.last() != '\n'.code.toByte()) out.write('\n'.code)
        }
        return out.toByteArray()
    }

    private fun ensureBundle(context: Context): String? {
        path?.let { existing -> if (File(existing).isFile) return existing }
        return runCatching {
            val file = File(context.noBackupFilesDir, NAME)
            val bytes = context.resources.openRawResource(R.raw.native_roots).use { it.readBytes() }
            if (!file.isFile || !file.readBytes().contentEquals(bytes)) {
                val temp = File(file.parentFile, "$NAME.tmp")
                temp.writeBytes(bytes)
                check(temp.renameTo(file))
            }
            file.absolutePath.also { path = it }
        }.getOrNull()
    }

    /** Writes the bundled roots once and exports them for in-process Go code. */
    fun install(context: Context) {
        if (!needed()) return
        runCatching {
            val bundlePath = ensureBundle(context) ?: return
            if (Os.getenv("SSL_CERT_FILE").isNullOrEmpty()) Os.setenv("SSL_CERT_FILE", bundlePath, true)
        }
    }

    /** Adds the roots to a ProcessBuilder environment: the copy may predate [install]. */
    fun apply(context: Context, environment: MutableMap<String, String>) {
        if (!needed()) return
        ensureBundle(context)?.let { environment.putIfAbsent("SSL_CERT_FILE", it) }
    }

    /** Adds the roots to a carrier ProcessBuilder environment. */
    fun apply(context: Context, environment: MutableMap<String, String>, kind: CarrierKind) {
        if (!neededForCarrier(kind)) return
        ensureBundle(context)?.let { environment.putIfAbsent("SSL_CERT_FILE", it) }
    }
}
