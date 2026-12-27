package app.rawline.mobile.utils

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Android 7 has no java.util.Base64 and lacks Process.isAlive, destroyForcibly and the timed waitFor (all of them came
 * with Android 8): calling one stops the app with NoSuchMethodError. These do the same everywhere.
 */
@OptIn(ExperimentalEncodingApi::class)
object PlainBase64 {
    /** Standard alphabet with padding. */
    fun encode(bytes: ByteArray): String = Base64.Default.encode(bytes)
    /** URL alphabet without padding. */
    fun encodeUrl(bytes: ByteArray): String = Base64.UrlSafe.encode(bytes).trimEnd('=')
    /** Standard alphabet, padding optional; throws IllegalArgumentException on anything else. */
    fun decode(text: String): ByteArray = Base64.Default.decode(padded(text))
    /** URL alphabet, padding optional; throws IllegalArgumentException on anything else. */
    fun decodeUrl(text: String): ByteArray = Base64.UrlSafe.decode(padded(text))
    private fun padded(text: String): String {
        val bare = if (text.length % 4 == 0) text else text.trimEnd('=')
        return bare.padEnd((bare.length + 3) / 4 * 4, '=')
    }
}

fun Process.running(): Boolean = try { exitValue(); false } catch (_: IllegalThreadStateException) { true }

/** True once the process has ended, false when [timeoutMs] ran out first. */
fun Process.waitEnd(timeoutMs: Long): Boolean {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (running()) {
        if (System.nanoTime() >= deadline) return false
        Thread.sleep(20)
    }
    return true
}

/** Android's destroy() is already SIGKILL. */
fun Process.kill() { try { destroyForcibly() } catch (_: NoSuchMethodError) { destroy() } }
