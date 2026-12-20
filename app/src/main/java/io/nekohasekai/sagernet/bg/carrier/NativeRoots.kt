package app.rawline.mobile.bg.carrier

import android.content.Context
import android.os.Build
import android.system.Os
import app.rawline.mobile.R
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Older Android releases lack modern root CAs in `/system/etc/security/cacerts`:
 * - Android 7.0 lacks ISRG Root X1 (Let's Encrypt: VK Teams, subscriptions, panels).
 * - Android < 14 lacks GlobalSign Root R46 (used by `*.ktalk.ru` without an R1 cross-sign).
 *
 * Go's `crypto/x509` reads `SSL_CERT_FILE` in addition to `/system/etc/security/cacerts`, so pointing
 * Go carriers at this bundle only adds trust. Process-wide `SSL_CERT_FILE` stays scoped to Android 7
 * so non-Go (Rust/OpenSSL) carriers on Android 8+ never have their system CA directories overridden.
 */
object NativeRoots {
    private const val NAME = "native-roots.pem"
    @Volatile private var path: String? = null

    /** SDK_INT is 0 on the JVM of unit tests, which has no Android trust store to fix. */
    fun needed(sdkInt: Int = Build.VERSION.SDK_INT) = sdkInt in 1 until Build.VERSION_CODES.O

    /** Go helpers always merge SSL_CERT_FILE with system dirs; safe across all Android versions. */
    fun neededForCarrier(kind: CarrierKind, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        if (sdkInt < 1) return false
        return isGoCarrier(kind) || needed(sdkInt)
    }

    internal fun isGoCarrier(kind: CarrierKind): Boolean =
        kind !in setOf(CarrierKind.CSQTT, CarrierKind.AIVPN, CarrierKind.WDTTPLUS)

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
            val isrg = context.resources.openRawResource(R.raw.isrg_root_x1).use { it.readBytes() }
            val r46 = context.resources.openRawResource(R.raw.globalsign_root_r46).use { it.readBytes() }
            val bytes = combinePem(isrg, r46)
            if (!file.isFile || !file.readBytes().contentEquals(bytes)) {
                val temp = File(file.parentFile, "$NAME.tmp")
                temp.writeBytes(bytes)
                check(temp.renameTo(file))
            }
            file.absolutePath.also { path = it }
        }.getOrNull()
    }

    /** Writes the bundled roots once and exports them for in-process Go code on Android 7. */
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

    /** Adds the roots to a carrier ProcessBuilder environment; Go carriers receive them on all Android versions. */
    fun apply(context: Context, environment: MutableMap<String, String>, kind: CarrierKind) {
        if (!neededForCarrier(kind)) return
        ensureBundle(context)?.let { environment.putIfAbsent("SSL_CERT_FILE", it) }
    }
}
