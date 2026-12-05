package app.rawline.mobile.bg.carrier

import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The desktop runs WDTT Plus inside the qWDTT bridge, which serves it a bound account's TURN; on the phone
 * `libqwdtt.so -turn-account-config` does the same and WDTT Plus gets its address through the environment.
 */
class TurnAccountHelper private constructor(private val process: Process, val url: String, val key: String) : AutoCloseable {
    override fun close() {
        runCatching { process.outputStream.write("STOP\n".toByteArray()); process.outputStream.close() }
        if (!runCatching { process.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(false)) runCatching { process.destroyForcibly() }
    }

    fun environment(env: MutableMap<String, String>) {
        env["RAWLINE_TURN_ACCOUNT_URL"] = url
        env["RAWLINE_TURN_ACCOUNT_KEY"] = key
    }

    companion object {
        private val LINE = Regex("^TURN_ACCOUNT\\|(http://127\\.0\\.0\\.1:\\d{1,5}/turn)\\|([A-Za-z0-9_-]{16,128})$")

        /** The helper's address and key from its announcement line, null for any other line. */
        internal fun parse(line: String): Pair<String, String>? = LINE.find(line.trim())?.let { it.groupValues[1] to it.groupValues[2] }

        fun start(nativeDirectory: File, config: File, timeoutMs: Long, log: (String) -> Unit): TurnAccountHelper {
            val executable = File(nativeDirectory, "libqwdtt.so")
            check(executable.canExecute()) { "Transport client is not installed" }
            val process = ProcessBuilder(executable.absolutePath, "-turn-account-config", config.absolutePath)
                .directory(nativeDirectory).redirectErrorStream(true).start()
            val announced = LinkedBlockingQueue<Pair<String, String>>(1)
            Thread({ runCatching { process.inputStream.bufferedReader().forEachLine { line ->
                val found = parse(line)
                if (found != null) announced.offer(found) else log(line)
            } } }, "Rawline-turn-account").apply { isDaemon = true; start() }
            val found = announced.poll(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
            if (found == null) {
                runCatching { process.destroyForcibly() }
                error("Аккаунт VK не выдал TURN для WDTT Plus")
            }
            return TurnAccountHelper(process, found.first, found.second)
        }
    }
}
