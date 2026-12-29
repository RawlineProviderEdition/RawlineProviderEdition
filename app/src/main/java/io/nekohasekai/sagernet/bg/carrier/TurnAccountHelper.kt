package app.rawline.mobile.bg.carrier

import app.rawline.mobile.utils.kill
import app.rawline.mobile.utils.running
import app.rawline.mobile.utils.waitEnd
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The desktop runs WDTT Plus inside the qWDTT bridge, which serves it a bound account's TURN; on the phone
 * `libqwdtt.so -turn-account-config` does the same and WDTT Plus gets its address through the environment.
 */
class TurnAccountHelper private constructor(
    private val process: Process, val url: String, val key: String,
    private val lost: AtomicReference<String?>,
) : AutoCloseable {
    /** Why the helper stopped serving TURN after it announced its address; null while it serves. */
    fun lostReason(): String? = lost.get() ?: if (process.running()) null else "Помощник TURN для WDTT Plus завершился"

    override fun close() {
        runCatching { process.outputStream.write("STOP\n".toByteArray()); process.outputStream.close() }
        if (!runCatching { process.waitEnd(2000) }.getOrDefault(false)) runCatching { process.kill() }
    }

    fun environment(env: MutableMap<String, String>) {
        env["RAWLINE_TURN_ACCOUNT_URL"] = url
        env["RAWLINE_TURN_ACCOUNT_KEY"] = key
    }

    companion object {
        private val LINE = Regex("^TURN_ACCOUNT\\|(http://127\\.0\\.0\\.1:\\d{1,5}/turn)\\|([A-Za-z0-9_-]{16,128})$")

        /** Why the helper will not announce an address, from one of its lines; null while it may still. */
        internal fun failure(line: String): String? = when {
            line.startsWith("CAPTCHA_SOLVE|") ->
                "Сервис запросил капчу при получении TURN для WDTT Plus. Повторите подключение позже или заново войдите в аккаунт в «Лаборатории аккаунтов»"
            else -> NativeSessionPolicy.startupFailure(line)
        }

        /** A credentials error the helper may still retry: it ends nothing, but names the cause if the helper exits. */
        internal fun lastError(line: String): String? = NativeSessionPolicy.exitReason(line)?.let { "Аккаунт не выдал TURN для WDTT Plus: $it" }

        /** The helper's address and key from its announcement line, null for any other line. */
        internal fun parse(line: String): Pair<String, String>? = LINE.find(line.trim())?.let { it.groupValues[1] to it.groupValues[2] }

        /** [redact] cleans a line before its reason can reach the user; [log] gets every other line as it came. */
        fun start(nativeDirectory: File, config: File, timeoutMs: Long, redact: (String) -> String? = { it }, log: (String) -> Unit): TurnAccountHelper {
            val executable = File(nativeDirectory, "libqwdtt.so")
            check(executable.canExecute()) { "Transport client is not installed" }
            val process = ProcessBuilder(executable.absolutePath, "-turn-account-config", config.absolutePath)
                .directory(nativeDirectory).redirectErrorStream(true)
                .apply { if (app.rawline.mobile.SagerNet.hasApplication) NativeRoots.apply(app.rawline.mobile.SagerNet.application, environment()) }.start()
            // The address, or why there will be none: the helper exited, failed or asks for a check nobody here can show.
            val outcome = LinkedBlockingQueue<Result<Pair<String, String>>>()
            // Once announced, the helper is still read to its end: a later failure is kept for the watchdog.
            val announced = java.util.concurrent.atomic.AtomicBoolean(false)
            val lost = AtomicReference<String?>(null)
            Thread({
                var reason: String? = null
                runCatching { process.inputStream.bufferedReader().forEachLine { line ->
                    val found = parse(line)
                    if (found != null) { if (announced.compareAndSet(false, true)) outcome.offer(Result.success(found)); return@forEachLine }
                    log(line)
                    // A check line carries tokens and is dropped by the redactor: only its fixed text goes on.
                    val clean = if (line.startsWith("CAPTCHA_SOLVE|")) line else redact(line) ?: return@forEachLine
                    lastError(clean)?.let { reason = it }
                    failure(clean)?.let {
                        reason = it
                        if (announced.get()) lost.compareAndSet(null, it) else outcome.offer(Result.failure(IllegalStateException(it)))
                    }
                } }
                // End of output: the helper is gone, so no address will follow (or the announced one stops working).
                val end = reason ?: "Аккаунт не выдал TURN для WDTT Plus: помощник завершился"
                if (announced.get()) lost.compareAndSet(null, end) else outcome.offer(Result.failure(IllegalStateException(end)))
            }, "Rawline-turn-account").apply { isDaemon = true; start() }
            // Interrupted (a cancelled start under runInterruptible) or failed: the helper goes with it.
            val found = try {
                val result = outcome.poll(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
                    ?: Result.failure(IllegalStateException("Аккаунт не выдал TURN для WDTT Plus"))
                result.getOrThrow()
            } catch (error: Throwable) {
                runCatching { process.kill() }
                throw error
            }
            return TurnAccountHelper(process, found.first, found.second, lost)
        }
    }
}
