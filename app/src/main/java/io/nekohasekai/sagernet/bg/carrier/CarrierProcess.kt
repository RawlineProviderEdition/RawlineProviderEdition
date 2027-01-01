package app.rawline.mobile.bg.carrier

import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

enum class CarrierKind(val executable: String, val configFlag: String, val minimumApi: Int) {
    QWDTT("libqwdtt.so", "-config", 24),
    CSQTT("libqwdtt.so", "-csqtt-config", 26),
    MRTT("libmrtt.so", "-config", 26),
    OPENFLUX("libopenflux.so", "--rawline-config", 24),
    OPENFLUXKEY("libopenfluxkey.so", "--rawline-config", 24),
    OLCRTC("libolcrtc.so", "--rawline-config", 24),
    DNSTT("libdnstun.so", "--rawline-config", 24),
    VAYDNS("libdnstun.so", "--rawline-config", 24),
    SLIPSTREAM("libdnstun.so", "--rawline-config", 24),
    MASTERDNS("libmasterdns.so", "--rawline-config", 24),
    COTTENDNS("libcottendns.so", "--rawline-config", 24),
    SOAR("libsoar.so", "--rawline-config", 24),
    S3BYPASS("libs3bypass.so", "--rawline-config", 24),
    AIVPN("libaivpn.so", "--rawline-config", 24),
    SSTP("libsstp.so", "--rawline-config", 24),
    // WDTT Plus takes flags and its secrets as START_CONFIG on stdin, as its own app starts it.
    WDTTPLUS("libwdttplus.so", "", 24),
    FREETURN("libfreeturn.so", "--rawline-config", 24),
    // TCP mode forwards streams to the server's backend: nothing else can reach it through this hop.
    FREETURN_TCP("libfreeturn.so", "--rawline-config", 24);

    val isFreeTurn get() = this == FREETURN || this == FREETURN_TCP

    // SOCKS payload capability: TURN over TCP still carries inner UDP in qWDTT, CSQTT and WDTT Plus.
    val tcpOnly: Boolean get() = this in listOf(OLCRTC, DNSTT, VAYDNS, SLIPSTREAM, MASTERDNS, COTTENDNS, SOAR, FREETURN_TCP)
}

/** Per-launch credentials, deliberately without a generated toString() containing secrets. */
class CarrierBridgeCredentials(val username: String, val password: String) {
    init {
        require(username.toByteArray(Charsets.UTF_8).size in 1..255)
        require(password.toByteArray(Charsets.UTF_8).size in 1..255)
    }
    companion object {
        fun fresh() = CarrierBridgeCredentials(UUID.randomUUID().toString(), UUID.randomUUID().toString())
    }
}

/** Native client owner. Config secrets are removed before provider output enters application logs. */
class CarrierProcess private constructor(private val process: Process, private val config: File, allowInteractions: Boolean, private val kind: CarrierKind,
    private val onStatus: (NativeConnectionStage) -> Unit) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val startupFailure = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private val unavailableCall = AtomicBoolean(false)
    /** The last reason the child logged for giving up, shown when it then exits cleanly before it was ready. */
    private val lastExitReason = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private class UnavailableCall:IllegalStateException("VK: выбранный хеш недоступен; звонок не найден")
    private class TransientStartup(message: String = "Временная ошибка авторизации VK; повторите подключение"):IllegalStateException(message)
    private val captcha=CarrierCaptchaBridge(process,allowUi=allowInteractions,client=when(kind) { CarrierKind.CSQTT,CarrierKind.MRTT -> "csqtt"; CarrierKind.WDTTPLUS -> "wdttplus"; CarrierKind.OPENFLUX -> "openflux"; CarrierKind.OPENFLUXKEY -> "openfluxkey"; CarrierKind.FREETURN,CarrierKind.FREETURN_TCP -> "freeturn"; else -> "qwdtt" })
    private val health=NativeTransportHealth(
        minimumRecoveryPeak=if(kind==CarrierKind.CSQTT) 10 else if(kind==CarrierKind.MRTT) 1 else 9,
        freeTurn=kind.isFreeTurn,
    )
    private var wdttLifecycle: WdttPlusLifecycle? = null
    private var wdttBootstrap: WdttPlusBootstrapRelay? = null
    private var turnAccount: TurnAccountHelper? = null
    private var wdttDeadSince=0L
    fun recoveryFailure(): Pair<String,Boolean>? {
        if(closed.get() || captcha.waiting) return null
        if(captcha.userCancelled) return (if(kind in listOf(CarrierKind.OPENFLUX,CarrierKind.OPENFLUXKEY)) "Проверка Яндекса отменена" else "Подтверждение VK отменено") to true
        startupFailure.get()?.let { return it to true }
        val exited=try { process.exitValue();true } catch(_:IllegalThreadStateException) { false }
        // WDTT Plus v20 keeps a live Go process through loss of workers, DNS and network handovers.
        // Its native connection policy repairs individual channels without creating new VK calls.
        if(kind == CarrierKind.WDTTPLUS) {
            // The account's TURN helper died under a running client: its relays cannot be renewed, reconnect.
            turnAccount?.lostReason()?.let { return it to false }
            if(!exited) { wdttDeadSince=0L; return null }
            val now=System.nanoTime()/1_000_000
            if(wdttDeadSince == 0L) wdttDeadSince=now
            if(now-wdttDeadSince < 60_000L) return null
        }
        if(health.wrongPassword(false)) return WRONG_PASSWORD to true
        return if(exited || health.needsRestart(false,false)) "Транспорт потерял соединение" to false else null
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        wdttLifecycle?.close(); wdttLifecycle = null
        wdttBootstrap?.close(); wdttBootstrap = null
        captcha.close()
        turnAccount?.close(); turnAccount = null
        runCatching { process.outputStream.write("STOP\n".toByteArray()); process.outputStream.flush() }
        runCatching { process.outputStream.close() }
        // Let the Go wrapper shut down its Rust child before sending SIGTERM.
        val deadline=System.nanoTime()+NativeSessionPolicy.shutdownGraceMs(kind)*1_000_000L
        var exited=false
        while(System.nanoTime()<deadline) {
            exited=try { process.exitValue();true } catch(_:IllegalThreadStateException) { false }
            if(exited) break
            try { Thread.sleep(20) } catch(_:InterruptedException) { Thread.currentThread().interrupt();break }
        }
        if(!exited) {
            runCatching { process.destroy() }
            val terminated=runCatching { process.waitFor(1,java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(false)
            if(!terminated) {
                runCatching { process.destroyForcibly() }
                runCatching { process.waitFor(1,java.util.concurrent.TimeUnit.SECONDS) }
            }
        }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        config.parentFile?.deleteRecursively()
    }

    companion object {
        private const val WRONG_PASSWORD="Неверный пароль подключения или несовместимый WRAP: сервер не отвечает на рукопожатие"

        suspend fun start(
            kind: CarrierKind, nativeDirectory: File, privateDirectory: File,
            apiLevel: Int, privateJson: String, socksPort: Int,
            bridgeCredentials: CarrierBridgeCredentials,
            timeoutMs: Long = 60_000,
            freeTurnVkSlot: String? = null,
            allowInteractions: Boolean = true,
            onStatus: (NativeConnectionStage) -> Unit = {},
            onCreated: ((CarrierProcess) -> Unit)? = null,
            onWorkers: (Int, Int) -> Unit = { _, _ -> },
            launch: (ProcessBuilder) -> Process = { it.start() },
        ): CarrierProcess {
            val hashes=app.rawline.mobile.outbound.json.JsonInput.parseObject(privateJson).array("hashes").size
            val attempts=if(kind==CarrierKind.QWDTT) hashes.coerceIn(1,app.rawline.mobile.outbound.types.Qwdtt.MAX_HASHES) else 1
            val deadline=System.nanoTime()+NativeSessionPolicy.startupTimeoutMs(kind,timeoutMs)*1_000_000
            var attempt=0
            var retries=0
            val vkRetry = FreeTurnRetry(freeTurnVkSlot.takeIf { kind.isFreeTurn })
            var currentJson = privateJson
            while(attempt<attempts) {
                coroutineContext.ensureActive()
                val remaining=(deadline-System.nanoTime())/1_000_000
                check(remaining>0) { "Transport client startup timed out" }
                try {
                    var launchJson=NativeSessionPolicy.rotatedHashes(currentJson,attempt)
                    // Every launch is a new epoch on the server, as in the original app; a retry included.
                    if(kind==CarrierKind.CSQTT) {
                        launchJson=CsqttEpoch.apply(launchJson,CsqttEpoch.reserve(),CsqttEpoch.salt())
                    }
                    return startOnce(kind,nativeDirectory,privateDirectory,apiLevel,
                        launchJson,socksPort,bridgeCredentials,
                        remaining,allowInteractions,onStatus,onCreated,onWorkers,launch)
                } catch(error:UnavailableCall) {
                    if(attempt==attempts-1) throw error
                    attempt++
                    runCatching { onStatus(NativeConnectionStage.RECONNECTING) }
                    moe.matsuri.nb4a.utils.CoreLog.write("[Info] [QWDTT] VK call unavailable; trying another configured hash")
                } catch(error:TransientStartup) {
                    if(retries>=2) throw error
                    retries++
                    runCatching { onStatus(NativeConnectionStage.RECONNECTING) }
                    moe.matsuri.nb4a.utils.CoreLog.write("[Info] [${kind.name}] Retrying transient transport startup ($retries/2)")
                    delay(retries*2_000L)
                } catch (error: IllegalStateException) {
                    coroutineContext.ensureActive()
                    currentJson = vkRetry.retry(error) { slot ->
                        val config = app.rawline.mobile.outbound.json.JsonInput.parseObject(currentJson)
                        val budget = (deadline - System.nanoTime()) / 1_000_000
                        val token = kotlinx.coroutines.withTimeoutOrNull(budget) {
                            kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                                AccountLab.vk(slot).replaceRejectedToken(config.string("vk_token"))
                            }
                        } ?: error("Transport client startup timed out")
                        config["vk_token"] = token
                        config.toCompact()
                    }
                }
            }
            error("No transport candidate")
        }

        private suspend fun startOnce(
            kind: CarrierKind, nativeDirectory: File, privateDirectory: File,
            apiLevel: Int, privateJson: String, socksPort: Int,
            bridgeCredentials: CarrierBridgeCredentials,
            timeoutMs: Long = 60_000,
            allowInteractions: Boolean = true,
            onStatus: (NativeConnectionStage) -> Unit,
            onCreated: ((CarrierProcess) -> Unit)?,
            onWorkers: (Int, Int) -> Unit = { _, _ -> },
            launch: (ProcessBuilder) -> Process = { it.start() },
        ): CarrierProcess {
            // withContext may discard a successful return when cancellation wins the
            // dispatcher hand-off. Keep ownership outside it so that process is closed too.
            var owner: CarrierProcess? = null
            var pendingBootstrap: WdttPlusBootstrapRelay? = null
            var pendingAccount: TurnAccountHelper? = null
            try {
                return withContext(Dispatchers.IO) {
                    require(apiLevel >= kind.minimumApi) { "Transport requires Android API ${kind.minimumApi}" }
                    require(socksPort in 1..65535 && timeoutMs > 0)
                    require(privateJson.toByteArray(Charsets.UTF_8).size <= 65_536) { "Transport configuration is too large" }
                    val executable = File(nativeDirectory, kind.executable)
                    check(executable.isFile && executable.canExecute()) { "Transport client is not installed" }
                    if (kind == CarrierKind.CSQTT) {
                        val binary = when(app.rawline.mobile.outbound.json.JsonInput.parseObject(privateJson).string("protocol_variant")) {
                            "csqttr" -> "libcsqttr.so"
                            "csqtt26" -> "libcsqtt26.so"
                            "compat" -> "libcsqtt_compat.so"
                            else -> "libcsqtt_transport.so"
                        }
                        check(File(nativeDirectory,binary).canExecute()) { "CSQTT transport is missing: $binary" }
                    }
                    if (kind == CarrierKind.SLIPSTREAM) {
                        check(File(nativeDirectory, "libslipstream.so").canExecute()) { "Slipstream transport client is not installed" }
                    }
                    check(privateDirectory.isDirectory || privateDirectory.mkdirs()) { "Private transport directory unavailable" }
                    val sessionDirectory=File(privateDirectory,"session-"+UUID.randomUUID().toString())
                    check(sessionDirectory.mkdir()) { "Cannot create private transport session" }
                    val config=File(sessionDirectory,"config.json")
                    check(config.createNewFile()) { "Cannot create private transport configuration" }
                    try {
                        check(config.setReadable(false, false) && config.setWritable(false, false)
                            && config.setReadable(true, true) && config.setWritable(true, true)) { "Cannot protect transport configuration" }
                        config.writeText(privateJson, Charsets.UTF_8)
                        val startedAt = System.nanoTime()
                        val launchConfig = if (kind == CarrierKind.WDTTPLUS) org.json.JSONObject(privateJson) else null
                        val command = if (launchConfig != null) {
                            val args = launchConfig.getJSONArray("args")
                            val flags = (0 until args.length()).map { args.getString(it) }
                            if ("-vk-teams=true" in flags) {
                                val state = File(app.rawline.mobile.ktx.app.noBackupFilesDir, "wdttplus/teams")
                                check(state.isDirectory || state.mkdirs()) { "Cannot create private VK Teams state" }
                                val start = launchConfig.getJSONObject("start")
                                val peer = flags[flags.indexOf("-peer")+1]
                                val device = flags[flags.indexOf("-device-id")+1]
                                val password = start.getString("connection_password")
                                fun digest(value: String) = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
                                val id = digest("wdttplus/teams/id\u0000$peer\u0000$device\u0000$password").take(16).joinToString("") { "%02x".format(it.toInt() and 255) }
                                val secret = digest("wdttplus/teams/key\u0000$device\u0000$password\u0000$peer")
                                start.put("teams_store",File(state,"$id.enc").absolutePath)
                                start.put("teams_key",android.util.Base64.encodeToString(secret,android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING))
                            }
                            val masque = if ("-rt-masque=true" in flags) {
                                val state = File(app.rawline.mobile.ktx.app.noBackupFilesDir,"wdttplus")
                                check(state.isDirectory || state.mkdirs()) { "Cannot create private WDTT Plus state" }
                                val masqueConfig=File(state,"rt-masque-v1.json")
                                val bootstrap = if(WdttPlusBootstrapPolicy.needed(true,launchConfig.optBoolean("masque_server_bootstrap"),masqueConfig.exists())) {
                                    val peerIndex=flags.indexOf("-peer")
                                    val peer=app.rawline.mobile.outbound.link.LinkParser.parse("udp://"+flags.getOrNull(peerIndex+1).orEmpty())
                                    if(peerIndex >= 0 && peer.isValid) WdttPlusBootstrapRelay.start(peer.host,peer.port(56000)) else null
                                } else null
                                pendingBootstrap=bootstrap
                                listOf("-rt-masque-config",masqueConfig.absolutePath,"-rt-masque-accept-tos=true") +
                                    WdttPlusBootstrapPolicy.arguments(true,launchConfig.optBoolean("masque_server_bootstrap"),masqueConfig.exists(),bootstrap?.address)
                            } else emptyList()
                            listOf(executable.absolutePath) + flags + masque
                        } else listOf(executable.absolutePath, kind.configFlag, config.absolutePath)
                        val builder = ProcessBuilder(command)
                            .directory(if (launchConfig != null) sessionDirectory else nativeDirectory).redirectErrorStream(true)
                        if (launchConfig != null) builder.environment()["LD_LIBRARY_PATH"] = nativeDirectory.absolutePath
                        if (launchConfig?.has("turn_account") == true) {
                            val redact = CarrierLogRedactor(privateJson, bridgeCredentials)
                            // Cancellable: stopping the service while VK answers ends the wait and the helper.
                            pendingAccount = kotlinx.coroutines.runInterruptible {
                                TurnAccountHelper.start(nativeDirectory, config, timeoutMs, redact::redact) { line ->
                                    redact.redact(line)?.let { moe.matsuri.nb4a.utils.CoreLog.write("[Info] [TURN] $it") }
                                }
                            }
                            pendingAccount!!.environment(builder.environment())
                        }
                        builder.environment()["XDG_CACHE_HOME"] = privateDirectory.absolutePath
                        if (app.rawline.mobile.SagerNet.hasApplication) NativeRoots.apply(app.rawline.mobile.ktx.app, builder.environment(), kind)
                        // The original CSQTT app caps the Rust client's worker pool the same way.
                        if (kind == CarrierKind.CSQTT) {
                            builder.environment()["RAYON_NUM_THREADS"] = "2"
                            // Lifecycle events (stream count, panel restarts) for the watchdog; no addresses or hashes.
                            builder.environment()["CSQTT_DIAGNOSTICS"] = "1"
                        }
                        // Lifecycle events (stream count, panel restarts) for the watchdog; no addresses or hashes.
                        if (kind == CarrierKind.MRTT) {
                            builder.environment()["MRTT_DIAGNOSTICS"] = "1"
                            // MRTT 1.3 writes its private launch files with os.CreateTemp: inside this session.
                            builder.environment()["TMPDIR"] = sessionDirectory.absolutePath
                        }
                        // aivpn-client keeps its server descriptors under HOME and its control token under XDG_RUNTIME_DIR.
                        if (kind == CarrierKind.AIVPN) {
                            val state = File(privateDirectory, "aivpn")
                            check(state.isDirectory || state.mkdirs()) { "Cannot create private AIVPN state" }
                            builder.environment()["HOME"] = state.absolutePath
                            builder.environment()["XDG_RUNTIME_DIR"] = sessionDirectory.absolutePath
                        }
                        val child = try { launch(builder) } catch (_: Exception) {
                            throw IllegalStateException("Cannot start transport client")
                        }
                        val running = CarrierProcess(child, config,allowInteractions,kind,onStatus)
                        owner = running
                        running.wdttBootstrap=pendingBootstrap; pendingBootstrap=null
                        running.turnAccount=pendingAccount; pendingAccount=null
                        onCreated?.invoke(running)
                        if (launchConfig != null) {
                            val start = android.util.Base64.encodeToString(launchConfig.getJSONObject("start").toString().toByteArray(Charsets.UTF_8),
                                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
                            val line = "START_CONFIG|" + start + '\n'
                            synchronized(child) { child.outputStream.write(line.toByteArray(Charsets.UTF_8)); child.outputStream.flush() }
                            running.wdttLifecycle = WdttPlusLifecycle(app.rawline.mobile.ktx.app) { command ->
                                synchronized(child) { runCatching {
                                    child.outputStream.write((command+'\n').toByteArray(Charsets.UTF_8)); child.outputStream.flush()
                                } }
                            }
                        }
                        if (kind == CarrierKind.QWDTT) {
                            val context = runCatching { app.rawline.mobile.ktx.app }.getOrNull()
                            running.wdttLifecycle = context?.let { WdttPlusLifecycle(it) { event ->
                                val command = when (event) {
                                    "DEVICE_SLEEP" -> "SCREEN_OFF"
                                    "DEVICE_WAKE" -> "SCREEN_ON"
                                    else -> null
                                }
                                if (command != null) synchronized(child) { runCatching {
                                    child.outputStream.write((command+'\n').toByteArray(Charsets.UTF_8)); child.outputStream.flush()
                                } }
                            } }
                        }
                        if (kind.isFreeTurn) {
                            val send = { command: String -> synchronized(child) { runCatching { child.outputStream.write((command+'\n').toByteArray(Charsets.UTF_8)); child.outputStream.flush() } }; Unit }
                            // The original's "operator DNS": without own servers the network's resolvers answer what the operator lets through.
                            val ownDns = org.json.JSONObject(privateJson).getJSONObject("core").getJSONObject("dns").getJSONArray("servers").length() > 0
                            fun networkDns() { if (!ownDns) physicalDns(app.rawline.mobile.ktx.app).takeIf { it.isNotEmpty() }?.let { send("DNS|$it") } }
                            networkDns()
                            running.wdttLifecycle = WdttPlusLifecycle(app.rawline.mobile.ktx.app) { command ->
                                if (command == "CONNECTION_NETWORK") networkDns()
                                send(command)
                            }
                        }
                        val authStage = if (kind in listOf(CarrierKind.MRTT, CarrierKind.CSQTT, CarrierKind.FREETURN, CarrierKind.FREETURN_TCP))
                            mrttAuthorization(app.rawline.mobile.outbound.json.JsonInput.parseObject(privateJson))
                        else NativeConnectionStage.AUTHORIZING
                        runCatching { onStatus(originalStage(kind, if (kind in listOf(CarrierKind.QWDTT, CarrierKind.CSQTT, CarrierKind.MRTT, CarrierKind.WDTTPLUS, CarrierKind.FREETURN, CarrierKind.FREETURN_TCP)) authStage else NativeConnectionStage.CONNECTING)) }
                        val redactor = CarrierLogRedactor(privateJson, bridgeCredentials)
                        val totalWorkers = configuredWorkers(kind, privateJson)
                        moe.matsuri.nb4a.utils.CoreLog.write("[Info] [${kind.name}] Starting native transport")
                        val outputReader=Thread({ runCatching { child.inputStream.bufferedReader().use { input ->
                            input.forEachLine { line ->
                                runCatching {
                                    val stage = running.health.accept(line)
                                    onStatus(originalStage(kind, if (kind == CarrierKind.MRTT && (stage == NativeConnectionStage.AUTHORIZING ||
                                        stage == NativeConnectionStage.PREPARING || stage == NativeConnectionStage.WAITING_VK)) authStage else stage))
                                }
                                if (totalWorkers > 0) running.health.activeWorkers()?.let { runCatching { onWorkers(it.coerceAtMost(totalWorkers), totalWorkers) } }
                                running.captcha.accept(line)
                                if(NativeSessionPolicy.unavailableCall(line)) running.unavailableCall.set(true)
                                NativeSessionPolicy.startupFailure(line)?.let(redactor::redact)?.let {
                                    running.startupFailure.compareAndSet(null, it)
                                }
                                NativeSessionPolicy.exitReason(line)?.let(redactor::redact)?.let { running.lastExitReason.set(it) }
                                redactor.redact(line)?.let { safe -> moe.matsuri.nb4a.utils.CoreLog.write("[Info] [${kind.name}] $safe") }
                            }
                        } }.also { running.captcha.close() } }, "Rawline-carrier-output").apply { isDaemon = true; start() }
                        // One budget for the whole start: the TURN helper's wait counts against it.
                        var deadline = startedAt + timeoutMs * 1_000_000
                        var lastWaitTick=System.nanoTime()
                        var interactionBudget=20L*60*1_000_000_000L
                        while (System.nanoTime() < deadline) {
                            coroutineContext.ensureActive()
                            check(!running.captcha.interactionRequired) { "VK confirmation required; connect this profile before testing" }
                            check(!running.captcha.userCancelled) { "VK confirmation cancelled" }
                            running.startupFailure.get()?.let { throw IllegalStateException(it) }
                            if(running.health.wrongPassword(running.captcha.waiting)) throw IllegalStateException(WRONG_PASSWORD)
                            if(kind in listOf(CarrierKind.QWDTT,CarrierKind.CSQTT,CarrierKind.MRTT) && running.health.needsRestart(running.captcha.waiting,true)) throw TransientStartup()
                            val now=System.nanoTime()
                            if(running.captcha.waiting) {
                                val paused=(now-lastWaitTick).coerceAtMost(interactionBudget)
                                deadline+=paused;interactionBudget-=paused
                            }
                            lastWaitTick=now
                            val exitCode = try { child.exitValue() } catch (_: IllegalThreadStateException) { null }
                            if (exitCode != null) {
                                outputReader.join(200)
                                running.startupFailure.get()?.let { throw IllegalStateException(it) }
                                if(kind==CarrierKind.QWDTT && running.unavailableCall.get()) throw UnavailableCall()
                                val logged = running.lastExitReason.get()?.let { "${kind.name}: $it" }
                                // A transient failure is retried; when the retries run out the user sees the logged reason.
                                if(kind in listOf(CarrierKind.QWDTT,CarrierKind.CSQTT,CarrierKind.MRTT) && running.health.transientFailure)
                                    throw if(logged != null) TransientStartup(logged) else TransientStartup()
                                val reason = logged ?: "${kind.name} stopped before becoming ready (exit code $exitCode)"
                                // An interface change can terminate the child before it reports its health.
                                // Explicit configuration/credential failures were handled above.
                                if (kind == CarrierKind.CSQTT && exitCode == 1) throw TransientStartup(reason)
                                error(reason)
                            }
                            if (socksReady(socksPort, bridgeCredentials)) {
                                moe.matsuri.nb4a.utils.CoreLog.write("[Info] [${kind.name}] Native transport ready")
                                runCatching { onStatus(NativeConnectionStage.CONNECTED) }
                                return@withContext running
                            }
                            running.startupFailure.get()?.let { throw IllegalStateException(it) }
                            delay(100)
                        }
                        throw IllegalStateException("Transport client startup timed out")
                    } catch (error: Throwable) {
                        // The pool closes a cancelled startup off the service thread, keeping its session reserved.
                        if (error is kotlinx.coroutines.CancellationException && onCreated != null && owner != null) {
                            owner = null
                            throw error
                        }
                        pendingBootstrap?.close(); pendingBootstrap=null
                        pendingAccount?.close(); pendingAccount=null
                        owner?.close()
                        config.parentFile?.deleteRecursively()
                        throw error
                    }
                }
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException && onCreated != null && owner != null) {
                    owner = null
                    throw error
                }
                pendingBootstrap?.close()
                pendingAccount?.close()
                owner?.close()
                throw error
            }
        }

        /** The worker count the client was started with: qWDTT/CSQTT "workers", WDTT Plus "-n"; 0 for other clients. */
        /** The resolvers of the physical network, the VPN's own excluded. */
        private fun physicalDns(context: android.content.Context): String {
            val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return ""
            // The network the service follows (Wi-Fi or mobile, whichever carries traffic), not the first one listed.
            val network = app.rawline.mobile.SagerNet.underlyingNetwork?.takeIf {
                connectivity.getNetworkCapabilities(it)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
            } ?: connectivity.activeNetwork?.takeIf {
                connectivity.getNetworkCapabilities(it)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
            } ?: connectivity.allNetworks.firstOrNull {
                val capabilities = connectivity.getNetworkCapabilities(it)
                capabilities?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                    capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            } ?: return ""
            return connectivity.getLinkProperties(network)?.dnsServers.orEmpty().mapNotNull { it.hostAddress }.joinToString(",")
        }

        internal fun configuredWorkers(kind: CarrierKind, privateJson: String): Int = runCatching {
            val json = org.json.JSONObject(privateJson)
            when (kind) {
                CarrierKind.QWDTT, CarrierKind.CSQTT, CarrierKind.MRTT -> json.optInt("workers")
                CarrierKind.FREETURN, CarrierKind.FREETURN_TCP -> json.getJSONObject("core").getJSONObject("turn").optInt("n")
                CarrierKind.WDTTPLUS -> json.getJSONArray("args").let { args ->
                    (0 until args.length() - 1).firstOrNull { args.getString(it) == "-n" }?.let { args.getString(it + 1).toInt() } ?: 0
                }
                else -> 0
            }
        }.getOrDefault(0)

        internal fun socksReady(port: Int, credentials: CarrierBridgeCredentials): Boolean = runCatching {
            // A loopback address alone does not isolate this listener from other Android apps.
            // Reject a client which accepts the no-authentication method, even if auth also works.
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 200)
                socket.soTimeout = 200
                socket.getOutputStream().write(byteArrayOf(5, 1, 0))
                val input = socket.getInputStream()
                // Only a listener that picks "no authentication" fails here. RFC 1928 asks for 0xFF, but olcRTC (and
                // other bridges) answer with their own method (2) or close: neither lets a client in without the password.
                val version = input.read()
                val method = input.read()
                if (version == 5 && method == 0) return@runCatching false
            }
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 200)
                socket.soTimeout = 200
                val output = socket.getOutputStream()
                output.write(byteArrayOf(5, 1, 2))
                val input = socket.getInputStream()
                if (input.read() != 5 || input.read() != 2) return@runCatching false
                val username = credentials.username.toByteArray(Charsets.UTF_8)
                val password = credentials.password.toByteArray(Charsets.UTF_8)
                output.write(byteArrayOf(1, username.size.toByte()) + username +
                    byteArrayOf(password.size.toByte()) + password)
                input.read() == 1 && input.read() == 0
            }
        }.getOrDefault(false)
    }
}
