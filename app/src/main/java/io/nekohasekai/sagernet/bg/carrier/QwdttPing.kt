package app.rawline.mobile.bg.carrier

import app.rawline.mobile.utils.kill
import app.rawline.mobile.utils.running
import app.rawline.mobile.utils.waitEnd
import app.rawline.mobile.ktx.app
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.link.Hosts
import app.rawline.mobile.outbound.types.Qwdtt
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext

/**
 * qWDTT's own latency probe, as the original app runs it: `-ping-only` takes one set of VK credentials and makes
 * one TURN allocation and DTLS handshake with the server. No tunnel, worker group or device session is created,
 * so a sweep over a subscription cannot run into VK's credential limits or displace the connected VPN.
 */
// MRTT's client has the same probe, for profiles of the server the VPN is connected to.
object QwdttPing {
    class Outcome(val latency: Int, val error: String = "")

    private val result = Regex("^PING_RESULT\\|([0-9]{1,9})$")

    /** The client's log line once VK gave credentials: the handshake budget starts there. */
    private fun authorized(line: String) = line.contains("[VK Auth] Success") || line.contains("[VK Auth] Using cached credentials")

    suspend fun measure(profileId: Long, profile: NativeCarrier, authBudgetMs: Long, handshakeMs: Long, connected: CarrierPlan? = null): Outcome = withContext(Dispatchers.IO) {
        val authDeadline = System.nanoTime() + authBudgetMs * 1_000_000
        // Automatic hashes come from VK over blocking calls: a stop interrupts them, the VK budget bounds them,
        // and a ping never waits for a sign-in.
        val plan = try {
            withTimeout(authBudgetMs) { runInterruptible { CarrierPlan.qwdtt(profileId, profile, interactive = false) } }
        } catch (_: TimeoutCancellationException) {
            return@withContext Outcome(0, "VK не выдал хеши звонков вовремя")
        }
        val json = JsonInput.parseObject(
            NativeSessionPolicy.probeConfig(profile.carrierKind, plan.privateJson, interactive = false, latencyProbe = true)).also { config ->
            // The handshake is DTLS; the RAW port speaks without it. The original app pings the DTLS port in every mode.
            (profile as? Qwdtt)?.let { config["peer"] = Hosts.displayAddress(it.server, it.serverPort) }
            // A server that shares out workers counts them per device: the ping must not ask for another number.
            connected?.let { running -> JsonInput.parseObject(running.privateJson).int("workers").takeIf { it > 0 }?.let { config["workers"] = it } }
        }.toCompact()
        val binary = File(app.applicationInfo.nativeLibraryDir, profile.carrierKind.executable)
        check(binary.canExecute()) { "Transport client is not installed" }
        val root = File(app.cacheDir, "carriers")
        check(root.isDirectory || root.mkdirs()) { "Private transport directory unavailable" }
        val folder = File(root, "ping-" + UUID.randomUUID())
        check(folder.mkdir()) { "Cannot create private transport session" }
        try {
            val config = File(folder, "config.json")
            check(config.createNewFile() && config.setReadable(false, false) && config.setWritable(false, false) &&
                config.setReadable(true, true) && config.setWritable(true, true)) { "Cannot protect transport configuration" }
            config.writeText(json, Charsets.UTF_8)
            val process = ProcessBuilder(binary.absolutePath, "-config", config.absolutePath, "-ping-only")
                .directory(binary.parentFile).redirectErrorStream(true)
                .apply { environment()["XDG_CACHE_HOME"] = root.absolutePath; NativeRoots.apply(app, environment()) }
                .start()
            // Automatic VK checks are solved as for a tunnel; one that needs the user fails the probe instead.
            val captcha = CarrierCaptchaBridge(process, allowUi = false)
            val latency = java.util.concurrent.atomic.AtomicInteger(-1)
            // Set once, by the first credentials: later hashes share the same handshake budget.
            val handshakeDeadline = java.util.concurrent.atomic.AtomicLong(0)
            val reader = Thread({
                runCatching {
                    process.inputStream.bufferedReader().forEachLine { line ->
                        captcha.accept(line)
                        if (authorized(line)) handshakeDeadline.compareAndSet(0, System.nanoTime() + handshakeMs * 1_000_000)
                        result.find(line.trim())?.let { latency.set(it.groupValues[1].toInt()) }
                    }
                }
            }, "Rawline-qwdtt-ping").apply { isDaemon = true; start() }
            try {
                while (process.running()) {
                    coroutineContext.ensureActive()
                    val now = System.nanoTime()
                    val handshake = handshakeDeadline.get()
                    if (handshake == 0L && now > authDeadline) return@withContext Outcome(0, "VK не выдал доступ к звонку вовремя")
                    if (handshake != 0L && now > handshake) return@withContext Outcome(0, "TURN/DTLS handshake timed out")
                    delay(100)
                }
                reader.join(500)
                when {
                    latency.get() >= 0 -> Outcome(latency.get())
                    captcha.interactionRequired -> Outcome(0, "Требуется подтверждение VK: подключите профиль")
                    else -> Outcome(0, "TURN/DTLS handshake failed")
                }
            } finally {
                captcha.close()
                if (process.running()) {
                    runCatching { process.outputStream.write("STOP\n".toByteArray()); process.outputStream.flush() }
                    runCatching { process.destroy() }
                    if (!runCatching { process.waitEnd(1000) }.getOrDefault(false))
                        runCatching { process.kill() }
                }
                runCatching { process.inputStream.close() }
            }
        } finally {
            folder.deleteRecursively()
        }
    }
}
