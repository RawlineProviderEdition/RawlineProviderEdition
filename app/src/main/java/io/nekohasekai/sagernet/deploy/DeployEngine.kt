package app.rawline.mobile.deploy

import app.rawline.mobile.bg.carrier.AccountLab
import app.rawline.mobile.bg.carrier.NativeHashPolicy
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.ktx.app
import app.rawline.mobile.bg.carrier.VkRelayAccount
import app.rawline.mobile.outbound.types.WdttPlus
import com.jcraft.jsch.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

data class DeployState(val serverId: String = "",val running: Boolean = false,val percent: Int = 0,val step: String = "",val logs: String = "",val config: String = "",val trust: String = "",val installerProgress: Boolean = false,val configCleared: Boolean = false,
    /** MRTT 2.1+: installed, and there is no link (configs are made on the server). */
    val installedWithoutLink: Boolean = false,val stopping: Boolean = false,val question: DeployQuestion? = null,
    /** What the operation stored in the server (ports it chose, pinned keys): the open editor takes them, so its Save keeps them. */
    val stored: Map<String,String> = emptyMap())

/** A choice the running operation needs from the user; the answer is an option index or -1. */
data class DeployQuestion(val title: String,val message: String,val options: List<String>)

object DeployEngine {
    val state = MutableStateFlow(DeployState())
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private var job: Job? = null
    @Volatile private var session: Session? = null
    // Session.disconnect() is a no-op until the handshake ends, so Stop closes the socket itself.
    @Volatile private var socket: java.net.Socket? = null
    @Volatile private var download: okhttp3.Call? = null
    @Volatile private var trustReply: CompletableDeferred<Boolean>? = null
    @Volatile private var questionReply: CompletableDeferred<Int>? = null
    @Volatile private var rolledBack = false
    fun approveHost(approved: Boolean) { trustReply?.complete(approved) }
    fun answer(choice: Int) { questionReply?.complete(choice) }
    /** Blocking SSH, SFTP and download calls ignore coroutine cancellation, so each is broken off here. */
    fun cancel() {
        if(!state.value.running || state.value.stopping) return
        state.update { it.copy(stopping=true,step="Остановка…") }
        log("Остановка по запросу…")
        job?.cancel();trustReply?.complete(false);questionReply?.complete(-1);download?.cancel()
        scope.launch { session?.disconnect();runCatching { socket?.close() } }
    }
    private fun loginSource(server: DeployServer?) = when(server?.get("profileLogin")) { "teams" -> AccountLab.TEAMS; "max" -> AccountLab.ANY_MAX; else -> "" }
    /** "Вход в профилях", as on the desktop: VK Teams or the first MAX account for every profile of this server, or each profile's own choice.
     *  Applied when the server is saved and when it is installed (the tunnel port may have moved). */
    fun applyProfileLogin(server: DeployServer) {
        if(server.kind !in listOf("qwdtt","csqtt","wdttplus","freeturn") || server["host"].isBlank()) return
        runCatching {
            val host=server["host"].trim(); val port=server.port("peerPort")
            // A port another saved server of this kind has on this VPS is that server's: a new server still on the
            // default port (its install moves it) must not change that server's choice.
            if(runCatching { DeployStore.all() }.getOrDefault(emptyList()).any { it.id != server.id && it.kind == server.kind &&
                    it["host"].trim().equals(host, true) && runCatching { it.port("peerPort") }.getOrNull() == port }) return
            val login=loginSource(server)
            if(login.isNotEmpty()) AccountLab.setProfileAccount(server.kind,host,port,login)
            else if(AccountLab.profileAccount(server.kind,host,port) in listOf(AccountLab.TEAMS,AccountLab.ANY_MAX)) AccountLab.clearProfileAccount(server.kind,host,port)
        }
    }
    /** [removeData] chooses WDTT Plus's full removal over keeping /etc/wdtt; other protocols ignore it. */
    fun start(server: DeployServer, uninstall: Boolean, removeData: Boolean = false) {
        if(state.value.running) return
        rolledBack = false
        val copy = DeployServer(JSONObject(server.json.toString()))
        val saved = runCatching { DeployStore.all() }.getOrDefault(emptyList())
        val formerPeer = runCatching { copy.port("peerPort") }.getOrDefault(0)
        // Removal works on the ports the service was installed with.
        if(!uninstall && copy["manualPorts"] != "true" && copy.kind != "olcrtc") DeployPorts.chooseAuto(copy,saved)
        state.value = DeployState(server.id,true,0,"Подключение",config=server["config"])
        job = scope.launch {
            try {
                run(copy,uninstall,removeData)
                // "Вход в профилях", once the service is on the VPS with its ports: VK Teams for every profile of
                // this server, or each profile's own choice. A moved tunnel takes the server's VK Teams with it; the
                // old port goes back to the server of this kind that has it on this VPS (Save wrote this one's there).
                if(!uninstall) {
                    val peer = runCatching { copy.port("peerPort") }.getOrDefault(0)
                    val owner = saved.firstOrNull { it.id != copy.id && it.kind == copy.kind &&
                            it["host"].trim().equals(copy["host"].trim(), true) && runCatching { it.port("peerPort") }.getOrNull() == formerPeer }
                    if(peer != formerPeer && formerPeer > 0 && loginSource(owner) != loginSource(copy))
                        runCatching { 
                            if(AccountLab.profileAccount(copy.kind,copy["host"].trim(),formerPeer)==loginSource(copy)) {
                                if(loginSource(owner).isEmpty()) AccountLab.clearProfileAccount(copy.kind,copy["host"].trim(),formerPeer)
                                else AccountLab.setProfileAccount(copy.kind,copy["host"].trim(),formerPeer,loginSource(owner))
                            } }
                    applyProfileLogin(copy)
                }
            }
            catch(e: Exception) {
                // Breaking off a blocking call surfaces as its own error; after Stop it is the stop, not a failure.
                if(e is CancellationException || state.value.stopping) {
                    log(if(rolledBack) "Операция остановлена. Изменения на VPS отменены, прежнее состояние восстановлено."
                        else "Операция остановлена. Уже выполненные на VPS шаги не откатываются: при необходимости запустите установку или удаление заново.")
                    update(state.value.percent,"Операция остановлена")
                } else { log("Ошибка: "+redact(copy,e.message ?: e.javaClass.simpleName));update(state.value.percent,"Ошибка установки или SSH") }
                if(e is CancellationException) throw e
            }
            finally {
                session?.disconnect();session = null;runCatching { socket?.close() };socket = null;download = null
                val stored = DeployPorts.storedKeys.associateWith { copy[it] }
                state.update { it.copy(running=false,stopping=false,trust="",question=null,stored=stored) }
            }
        }
    }
    // Stop writes from the UI thread while the job logs, so these changes are atomic.
    private fun update(percent: Int,step: String) { state.update { it.copy(percent=percent,step=step) } }
    private fun log(line: String) { state.update { it.copy(logs=(it.logs+line+"\n").takeLast(200_000)) } }
    private suspend fun ask(title: String,message: String,vararg options: String): Int {
        val reply = CompletableDeferred<Int>();questionReply = reply
        state.update { it.copy(question=DeployQuestion(title,message,options.toList())) }
        try { return reply.await() } finally { questionReply = null;state.update { it.copy(question=null) } }
    }
    private fun redact(server: DeployServer,text: String): String {
        var result = text
        for(key in listOf("sshPassword","key","keyPassword","sudoPassword","password","webPassword","botToken","adminToken","secretPath")) {
            val secret = server[key]
            if(secret.isNotBlank()) result = result.replace(secret,"[скрыто]")
        }
        return result.replace(Regex("\\u001B\\[[0-9;]*[A-Za-z]"),"")
    }
    fun quote(value: String) = DeployProtocol.quote(value)
    private fun root(command: String): String = "if [ \"\$(id -u)\" = 0 ]; then bash -c ${quote(command)}; else sudo -S -p '' bash -c ${quote(command)}; fi"
    /** [stoppable] lets Stop break the handshake; a recovery connection after Stop must not be. */
    private suspend fun connect(server: DeployServer,stoppable: Boolean): Session {
        val jsch = JSch()
        val key = server["key"].toByteArray()
        if(server["auth"] == "key") jsch.addIdentity("Rawline",key,null,server["keyPassword"].takeIf { it.isNotEmpty() }?.toByteArray())
        // Host verification precedes sending a password or authenticating with the private key.
        jsch.hostKeyRepository = object : HostKeyRepository {
            override fun check(host: String, bytes: ByteArray): Int {
                val fingerprint = "SHA256:"+android.util.Base64.encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(bytes),android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
                val expected = server["hostKey"]
                if(expected.isNotBlank()) return if(expected == fingerprint) HostKeyRepository.OK else HostKeyRepository.CHANGED
                val reply = CompletableDeferred<Boolean>();trustReply = reply
                state.update { it.copy(trust=fingerprint) }
                val accepted = runBlocking { withTimeoutOrNull(120_000) { reply.await() } } == true
                state.update { it.copy(trust="") };trustReply = null
                if(!accepted) return HostKeyRepository.CHANGED
                server["hostKey"] = fingerprint;DeployStore.save(server)
                return HostKeyRepository.OK
            }
            override fun add(hostkey: HostKey?,userinfo: UserInfo?) {}
            override fun remove(host: String?,type: String?) {}
            override fun remove(host: String?,type: String?,key: ByteArray?) {}
            override fun getKnownHostsRepositoryID() = "Rawline encrypted servers"
            override fun getHostKey(): Array<HostKey> = emptyArray()
            override fun getHostKey(host: String?,type: String?): Array<HostKey> = emptyArray()
        }
        val ssh = jsch.getSession(server["user"],server["host"],server.port("sshPort"))
        if(stoppable) session = ssh
        ssh.setSocketFactory(object : SocketFactory {
            override fun createSocket(host: String,port: Int) = java.net.Socket().also { if(stoppable) { socket = it;if(state.value.stopping) it.close() } }.apply { connect(java.net.InetSocketAddress(host,port),30_000) }
            override fun getInputStream(socket: java.net.Socket) = socket.getInputStream()
            override fun getOutputStream(socket: java.net.Socket) = socket.getOutputStream()
        })
        ssh.setConfig("StrictHostKeyChecking","yes")
        ssh.setConfig("PreferredAuthentications",if(server["auth"] == "key") "publickey" else "password,keyboard-interactive")
        if(server["auth"] != "key") ssh.setPassword(server["sshPassword"])
        ssh.setServerAliveInterval(15000);ssh.setServerAliveCountMax(4)
        if(stoppable) currentCoroutineContext().ensureActive()
        ssh.connect(30_000)
        if(stoppable) currentCoroutineContext().ensureActive()
        return ssh
    }
    private suspend fun run(server: DeployServer,uninstall: Boolean,removeData: Boolean) {
        server.validate(!uninstall)
        val ssh = connect(server,stoppable=true)
        if (server.kind == "olcrtc") {
            runOlcRtc(ssh, server, uninstall)
            return
        }
        val machine = exec(ssh,server,"uname -m",30_000).second.trim()
        if(server.kind == "wdttplus") { runWdttPlus(ssh,server,uninstall,removeData,machine);return }
        if(server.kind == "freeturn") { runFreeturn(ssh,server,uninstall);return }
        if(server.kind == "qwdtt") {
            // qWDTT's deploy.sh cleans wdtt.service, /usr/local/bin/wdtt-server and /etc/wdtt, which WDTT Plus uses too:
            // the server itself says whose they are, not this phone's list of servers.
            val probe = exec(ssh,server,root(DeployProtocol.qwdttForeignProbe()),30_000)
            val foreign = DeployProtocol.qwdttForeign(probe.second).takeIf { probe.first == 0 }
            require(foreign != null) { "Не удалось проверить, чья установка WDTT на сервере. Операция qWDTT остановлена до изменений" }
            require(!foreign) { DeployProtocol.QWDTT_FOREIGN_REFUSAL }
        }
        val source = if(server.kind == "qwdtt") Pair("https://github.com/SpaceNeuroX/proxy-turn-vk-android/releases/download/v1.5.1/qwdtt-1.5.1-universal.apk","f2fd464e22083fa7e60c5d5fc83ab1596e2e35789e97ebe25fc9411c40ee5f9a")
            else Pair("https://github.com/ttrroyy/MRTT/releases/download/v2.5.0-legacy/CSQTT-universal.apk","bbc261eff2fce56b0ee774271416b0764b34ee16349e9e250ce3c8d45d660d0f")
        update(5,"Загрузка официального установщика")
        val apk = artifact(source.first,source.second)
        val binaryName = if(server.kind == "qwdtt") {
            require(machine == "x86_64" || uninstall) { "Официальный qWDTT установщик содержит сервер только для x86_64" }; "assets/server"
        } else when(machine) {
            "x86_64","amd64" -> "assets/csqtt-linux-amd64"
            "aarch64","arm64" -> "assets/csqtt-linux-arm64"
            "armv7l","armv7" -> "assets/csqtt-linux-armv7"
            else -> error("Архитектура VPS не поддерживается: $machine")
        }
        var uploaded = false
        val sftp = ssh.openChannel("sftp") as ChannelSftp
        try {
            sftp.connect(30_000)
            fun upload(path: String,bytes: ByteArray) { sftp.putPrivate(bytes.inputStream(),path) }
            ZipFile(apk).use { zip ->
                fun entry(name: String): ByteArray {
                    val item = zip.getEntry(name) ?: error("Нет файла установщика $name")
                    require(item.size in 1..30_000_000)
                    return zip.getInputStream(item).use { it.readBytes() }
                }
                upload("/tmp/deploy.sh",entry("assets/deploy.sh"))
                if(!uninstall) {
                    // As in the original apps a new server is bound to this phone's own identity.
                    if(server["installed"]!="true") server.set("deviceId",ownDeviceId())
                    update(30,"Передача файлов на VPS")
                    val binary=entry(binaryName)
                    if(server.kind == "qwdtt") require(DeployProtocol.safeQwdttServer(binary)) { "Устаревший сервер qWDTT: требуется сборка для wdtt0 и /etc/wdtt" }
                    upload(if(server.kind == "qwdtt") "/tmp/wdtt-server" else "/tmp/.csqtt-upload-server",binary)
                    if(server.kind == "qwdtt") {
                        upload("/tmp/wdtt-main.password",server["password"].toByteArray())
                        upload("/tmp/wdtt-admin.token",server["adminToken"].toByteArray())
                        upload("/tmp/wdtt-bot.token",server["botToken"].toByteArray())
                    } else {
                        val docker=server["docker"] == "true"
                        val environment=linkedMapOf("CSQTT_WEB_USER" to server["webUser"],"CSQTT_WEB_PASS" to server["webPassword"],
                            "CSQTT_PUBLIC_IP" to server["host"],"CSQTT_WEB_SECRET_PATH" to server["secretPath"])
                        upload("/tmp/.csqtt-upload-web.env",environment.entries.joinToString("\n",postfix="\n") {
                            "${it.key}=${CsqttDeployPolicy.environmentValue(it.value,docker)}"
                        }.toByteArray())
                        upload("/tmp/.csqtt-upload-overrides.json",JSONObject().put("main_password",server["password"]).toString().toByteArray())
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            uploaded = true
        } finally {
            sftp.disconnect()
            // Once deploy.sh runs, it takes these files itself.
            if(!uploaded) removeUpload(ssh,server,root("rm -f /tmp/wdtt-main.password /tmp/wdtt-admin.token /tmp/wdtt-bot.token /tmp/.csqtt-upload-web.env /tmp/.csqtt-upload-overrides.json"))
        }
        val env = if(server.kind == "qwdtt") "WDTT_DTLS_PORT=${server.port("peerPort")} WDTT_WG_PORT=${server.port("wgPort")} WDTT_RAW_PORT=${server.port("rawPort")} WDTT_DIRECT_PORT=${server.port("directPort")} WDTT_ADMIN_PORT=${server.port("adminPort")} WDTT_SSH_PORT=${server.port("sshPort")} WDTT_ADMIN_ID=${quote(server["adminId"])} WDTT_DNS_SERVERS=${quote(server["dns1"]+","+server["dns2"])}"
            else "CSQTT_PEER_PORT=${server.port("peerPort")} CSQTT_WEB_PORT=${server.port("webPort")} CSQTT_SSH_PORT=${server.port("sshPort")} CSQTT_DEPLOY_MODE=${if(server["docker"] == "true") "docker" else "systemd"} CSQTT_PUBLIC_IP=${quote(server["host"])} CSQTT_WEB_SECRET_PATH=${quote(server["secretPath"])}"
        update(45,if(uninstall) "Удаление" else "Установка и запуск сервиса")
        val installer = "env $env bash /tmp/deploy.sh ${if(uninstall) "uninstall" else "install"}"
        // A failed qWDTT reinstall puts the server it replaced back.
        val result = exec(ssh,server,root(if(server.kind == "qwdtt" && !uninstall) DeployProtocol.qwdttGuardedInstall(installer) else installer),30*60_000L)
        require(result.first == 0) { when(server.kind) {
            "csqtt" -> CsqttDeployPolicy.failure(result.first,result.second)
            "qwdtt" -> DeployProtocol.qwdttInstallFailure(result.first,result.second)
            else -> "Установщик завершился с кодом ${result.first}"
        } }
        if(!uninstall) {
            require(DeployProtocol.successful(server.kind,result.first,result.second)) { "Установщик не подтвердил запуск сервиса" }
            if(server.kind == "qwdtt") {
                val pin = Regex("WDTT_ADMIN_PIN\\|(sha256/[A-Za-z0-9+/=]+)").find(result.second)?.groupValues?.get(1).orEmpty()
                require(pin.isNotBlank()) { "Не получен TLS-отпечаток панели" };server["adminPin"] = pin
            }
            val json = JSONObject().put("type",server.kind).put("name",server["name"]).put("server",server["host"]).put("server_port",server.port("peerPort"))
                .put("password",server["password"]).put("device_id",server["deviceId"]).put("hashes",org.json.JSONArray())
                .put("hash_source",DataStore.configurationStore.getString(VkRelayAccount.DEFAULT_SOURCE,"manual"))
            if(server.kind == "qwdtt") json.put("raw_port",server.port("rawPort")).put("direct_port",server.port("directPort"))
            val config=DeployConfig.link(json,ownDeviceId())
            server.recordInstallation(config);DeployStore.save(server)
            state.update { it.copy(config=config) }
        } else {
            server.recordUninstall();DeployStore.save(server)
            state.update { it.copy(config="",configCleared=true) }
        }
        update(100,if(uninstall) "Удаление завершено" else "Установка завершена")
    }
    /**
     * WDTT Plus, as its app's performDeploy: root and ownership checks, a persistent server copy and a
     * rollback copy before an update, the prepared passwords.json, deploy.sh under the update lock, then
     * the binary hash, service, admin socket and preserved clients are verified; a failed update is rolled back.
     */
    private suspend fun runWdttPlus(ssh: Session,server: DeployServer,uninstall: Boolean,removeData: Boolean,machine: String) {
        val ops = wdttPlusOps(ssh,server)
        update(3,"Проверяю root-права...");ops.verifyRootAccess()
        if(uninstall) { uninstallWdttPlus(ops,server,if(removeData) ServerUninstallMode.RemoveAll else ServerUninstallMode.PreserveData);return }
        require(machine == "x86_64" || machine == "amd64") { "Официальный сервер WDTT Plus собран только для x86_64" }
        resolveEarlierWdttPlusUpdate(ops,server)
        update(4,"Проверяю владельца установки...")
        val ownership = ops.ownership().let { found ->
            if(found != DeploymentOwnership.UnknownExisting || !ops.hasUnmarkedRawlineData()) return@let found
            require(ask("Данные WDTT Plus без службы","На VPS остались данные WDTT Plus (клиенты, ключи WireGuard) без службы и сервера: так их оставляло удаление в qThrone 1.8.1 и раньше. " +
                "Если это ваш сервер, данные будут отмечены как сохранённые и подхвачены установкой.","Сохранить данные и установить") == 0) { "Установка отменена: данные на VPS не подтверждены" }
            ops.adoptUnmarkedRawlineData()
            ops.ownership()
        }
        val mode = when(ownership) {
            DeploymentOwnership.NoInstall -> DeployMode.FreshInstall
            DeploymentOwnership.IncompleteAndroidDeploy -> {
                // WDTT Plus offers only a full reset for an incomplete Android install.
                require(ask("Неполная установка WDTT Plus","На VPS осталась неполная установка WDTT Plus. Её можно только сбросить: /etc/wdtt, служба и сервер будут удалены, затем сервер установится заново. Перед сбросом создаётся страховочная копия.",
                    "Сбросить и установить") == 0) { "Установка отменена: неполную установку можно только сбросить" }
                DeployMode.ResetAll
            }
            DeploymentOwnership.AndroidDeploy, DeploymentOwnership.PreservedAndroidData -> {
                when(ask("Деплой WDTT Plus","Обновление сохранит клиентов, привязки устройств, ключи и статистику. Полный сброс удалит эти данные; перед ним создаётся страховочная копия.",
                    "Обновить с сохранением", "Сбросить и установить")) {
                    0 -> DeployMode.PreserveData
                    1 -> {
                        require(ask("Сброс данных WDTT Plus","Будут удалены все клиенты, пароли, привязки и ключи WireGuard на этом сервере. Старые ссылки перестанут работать.",
                            "Удалить данные и установить заново") == 0) { "Сброс отменён" }
                        DeployMode.ResetAll
                    }
                    else -> error("Установка отменена")
                }
            }
            // The standalone installer and unknown installs are refused below with WDTT Plus's messages.
            else -> DeployMode.PreserveData
        }
        assertDeploymentMayBeUpdated(ownership,mode)
        if(ownership == DeploymentOwnership.AndroidDeploy) {
            // A server whose owner password was lost cannot authenticate an admin backup.
            // Preserve its original files through the rollback path before repairing that field.
            val current = ops.readRemotePasswordsJson()
            val recoverOwner = mode == DeployMode.PreserveData && current != null &&
                validatePasswordsDbForPreserving(JSONObject(current),server["password"])
            if(recoverOwner) log("Главный пароль отсутствует в базе. Он будет восстановлен из параметров сервера; клиенты и ключи сохранятся в страховочной копии.")
            else { update(5,"Создаю постоянную копию перед деплоем...");createPersistentSafetyBackup(server) }
        }
        update(6,"Загрузка официального установщика")
        val apk = artifact("https://github.com/Ivan4537/WDTT-Plus/releases/download/v24/TARVIS-v24-arm64-v8a-release.apk",
            "24b9da1b25d7f39592a51bafd459605ca7e6e6dbfdf78dbed7186cfe42245261")
        val (script,binary) = ZipFile(apk).use { zip ->
            fun entry(name: String): ByteArray {
                val item = zip.getEntry(name) ?: error("Нет файла установщика $name")
                require(item.size in 1..30_000_000)
                return zip.getInputStream(item).use { it.readBytes() }
            }
            entry("assets/deploy.sh") to entry("assets/server")
        }
        require(!unsafeLegacyWdttPlusServer(binary)) { "server asset выглядит устаревшим: найдено wg0 или /etc/wireguard без /etc/wdtt и wdtt0" }
        val expectedServerSha256 = java.security.MessageDigest.getInstance("SHA-256").digest(binary).joinToString("") { "%02x".format(it.toInt() and 255) }
        val desiredDns = normalizedDeployDns(server["dns"].ifBlank { "1.1.1.1" })
        val ports = "${server.port("peerPort")},${server.port("wgPort")},${server.port("localPort")}"
        val attemptId = java.util.UUID.randomUUID().toString()
        var preparationStarted = false
        var rollbackPrepared = false
        var installationVerified = false
        var preservedDbJson: String? = null
        var staging: String? = null
        try {
            var currentDbJsonForDeploy: String? = null
            if(mode == DeployMode.PreserveData || (mode == DeployMode.ResetAll && ownership in setOf(DeploymentOwnership.AndroidDeploy,
                    DeploymentOwnership.PreservedAndroidData,DeploymentOwnership.IncompleteAndroidDeploy))) {
                update(26,"Проверка сохранённых данных...")
                // Reset is also the recovery path for an incomplete or corrupt database.
                // Back up the raw files, without requiring a usable main_password in discarded data.
                fun validated(json: String) = json.also { validatePasswordsDbForPreserving(JSONObject(it),server["password"]) }
                var currentDbJson = if(mode == DeployMode.PreserveData) ops.readRemotePasswordsJson()?.let(::validated) else null
                if(mode == DeployMode.PreserveData && currentDbJson == null) throw IllegalStateException(
                    "обновление с сохранением остановлено: на сервере нет passwords.json; создание пустой базы вместо неизвестного состояния запрещено")
                preparationStarted = true
                update(28,"Создаю страховочную копию...")
                ops.prepareServerUpdateRollback(attemptId)
                rollbackPrepared = true
                // The first read was preflight only. The daemon has now flushed and stopped: use this stable database.
                currentDbJson = if(mode == DeployMode.PreserveData) ops.readRemotePasswordsJson()?.let(::validated) else null
                if(mode == DeployMode.PreserveData && currentDbJson == null) throw IllegalStateException("После подготовки копии база сервера не найдена; обновление остановлено")
                currentDbJsonForDeploy = currentDbJson
                if(mode == DeployMode.PreserveData) preservedDbJson = currentDbJson
                if(ownership == DeploymentOwnership.PreservedAndroidData) ops.markPreservedAndroidData()
            }
            val database = prepareDeployDatabaseJson(if(mode == DeployMode.PreserveData) currentDbJsonForDeploy else null,
                server["password"],"","",desiredDns,ports)
            update(32,"Загрузка на сервер...")
            val dir = exec(ssh,server,"mktemp -d /tmp/wdtt-plus-deploy.XXXXXX",30_000,quiet=true).second.trim().lines().last()
            require(dir.matches(Regex("""/tmp/wdtt-plus-deploy\.[A-Za-z0-9]+"""))) { "Не удалось подготовить временный каталог" }
            staging = dir
            exec(ssh,server,"chmod 700 ${quote(dir)}",30_000,quiet=true)
            val sftp = ssh.openChannel("sftp") as ChannelSftp
            sftp.connect(30_000)
            try {
                fun upload(path: String,bytes: ByteArray,permissions: Int) { sftp.putPrivate(bytes.inputStream(),path,permissions) }
                upload("$dir/deploy.sh",script,384)
                upload("$dir/server",binary,448)
                upload("$dir/passwords.json",database.toByteArray(),384)
            } finally { sftp.disconnect() }
            if(mode == DeployMode.ResetAll) {
                update(40,"Сброс старых данных...")
                require(ops.ownership() == ownership) { "состояние установки изменилось после проверки; сброс остановлен" }
                assertDeploymentMayBeUpdated(ownership,DeployMode.ResetAll)
                ops.execChecked(serverUpdateApplyGuardScript("wdtt_stop_service; pkill -x wdtt-server 2>/dev/null || true; rm -rf /etc/wdtt; " +
                    "rm -f /etc/systemd/system/wdtt.service /usr/local/bin/wdtt-server; systemctl daemon-reload",attemptId),30_000L)
            }
            update(45,when(mode) { DeployMode.PreserveData -> "Обновление с сохранением данных"; DeployMode.ResetAll -> "Сброс и установка"; else -> "Установка и запуск сервиса" })
            // Left by an interrupted removal, it stops the original's next update; a live install does not need it.
            val clearStale = if(mode == DeployMode.PreserveData && (ownership == DeploymentOwnership.AndroidDeploy || ownership == DeploymentOwnership.LegacyAndroidDeploy))
                "rm -f /etc/wdtt/.android-deploy-preserved\n" else ""
            val installCommand = clearStale + "env WDTT_DTLS_PORT=${server.port("peerPort")} WDTT_WG_PORT=${server.port("wgPort")} WDTT_SSH_PORT=${server.port("sshPort")} " +
                "WDTT_INSTALL_MODE=${when(mode) { DeployMode.FreshInstall -> "fresh"; DeployMode.PreserveData -> "preserve"; DeployMode.ResetAll -> "reset" }} " +
                "WDTT_PRESERVE_DATA=${if(mode == DeployMode.PreserveData) 1 else 0} " +
                "WDTT_STAGED_SERVER=${quote("$dir/server")} WDTT_STAGED_DB=${quote("$dir/passwords.json")} " +
                "bash ${quote("$dir/deploy.sh")}"
            val (code,output) = exec(ssh,server,rootCommand(if(rollbackPrepared) serverUpdateApplyGuardScript(installCommand,attemptId)
                else serverUpdateShellContext()+"\nwdtt_lock\n"+installCommand),30*60_000L)
            if(code != 0 || Regex("^error:",RegexOption.MULTILINE).containsMatchIn(output))
                throw IllegalStateException("Серверная операция не завершена:\n"+serverUpdateFailureDetail(output))
            check(markerValue(output,"WDTT_INSTALL_RESULT") == "success") { "не удалось подтвердить установку: нет итогового подтверждения скрипта" }
            update(92,"Проверяю установку...")
            val missing = wdttPlusInstallMissing(ops.exec(WDTT_PLUS_VERIFY_INSTALL,20_000L),expectedServerSha256)
            check(missing.isEmpty()) { "скрипт завершился, но проверка не прошла: $missing" }
            val updatedDbJson = ops.readRemotePasswordsJson() ?: throw IllegalStateException("после обновления не найдена база passwords.json")
            validatePasswordsDbStructure(JSONObject(updatedDbJson))
            preservedDbJson?.let { validatePreservedServerState(it,updatedDbJson) }
            installationVerified = true
            if(rollbackPrepared) {
                // Data, binary identity and service have been verified; a cleanup failure must not revert a working server.
                rollbackPrepared = false
                runCatching { ops.cleanupServerUpdateRollback(attemptId) }
                    .onFailure { log("Сервер обновлён. Очистка страховочной копии не завершена: ${redact(server,it.message.orEmpty())}") }
            }
            val link = WdttPlus().apply {
                this.server = server["host"]; serverPort = server.port("peerPort"); wgPort = server.port("wgPort"); localPort = server.port("localPort")
                password = server["password"]; name = server["name"].ifBlank { "TARVIS (WDTT Plus)" }
            }.exportToLink()
            server.recordInstallation(link);DeployStore.save(server)
            state.update { it.copy(config=link) }
            update(100,if(mode == DeployMode.PreserveData) "Обновление завершено" else "Установка завершена")
        } catch(e: Exception) {
            if(preparationStarted && !installationVerified) withContext(NonCancellable) { recoverWdttPlus(ssh,server,attemptId) }
            throw e
        } finally {
            staging?.let { dir -> removeUpload(ssh,server,rootCommand("rm -f -- ${quote("$dir/deploy.sh")} ${quote("$dir/server")} ${quote("$dir/passwords.json")}; rmdir -- ${quote(dir)}")) }
        }
    }
    /** Removes an installation's files with its secrets. Stop closes the connection, so then a new one does it. */
    private suspend fun removeUpload(ssh: Session,server: DeployServer,command: String) = withContext(NonCancellable) {
        if(ssh.isConnected && runCatching { exec(ssh,server,command,10_000,quiet=true).first }.getOrNull() == 0) return@withContext
        // Never asks about an unknown server key: without a remembered one nothing was uploaded.
        if(server["hostKey"].isNotBlank()) runCatching {
            val cleanup = connect(server,stoppable=false)
            try { exec(cleanup,server,command,10_000,quiet=true) } finally { cleanup.disconnect() }
        }
    }
    /** One recovery connection after a failed or stopped update, as WDTT Plus's recoverServerUpdateAfterFailure. */
    private suspend fun recoverWdttPlus(ssh: Session,server: DeployServer,attemptId: String) {
        log("Восстанавливаю прежнее состояние сервера…")
        runCatching {
            val recovery = if(ssh.isConnected) ssh else connect(server,stoppable=false)
            try { wdttPlusOps(recovery,server).recoverServerUpdateAfterFailure(attemptId) } finally { if(recovery !== ssh) recovery.disconnect() }
        }.onSuccess { rolledBack = true;log("Прежнее состояние WDTT Plus восстановлено.") }
            .onFailure { log("Откат не выполнен: ${redact(server,it.message.orEmpty())}. При следующей установке приложение предложит восстановить прежнее состояние.") }
    }
    /** A rollback copy left by an earlier attempt blocks the update until the user resolves it, as in WDTT Plus. */
    private suspend fun resolveEarlierWdttPlusUpdate(ops: WdttPlusDeployOps,server: DeployServer) {
        val title = "Незавершённое обновление WDTT Plus"
        val intro = "На сервере остались данные предыдущей попытки обновления WDTT Plus. "
        val action = when(val state = ops.inspectServerUpdateRollback()) {
            ServerUpdateRollbackState.None -> return
            ServerUpdateRollbackState.PreparationIncomplete -> ServerUpdateRollbackAction.CancelPreparation.takeIf {
                ask(title,intro+"Подготовка страховочной копии была прервана до замены сервера. Можно восстановить прежнее состояние службы и сохранить незавершённую копию отдельно. Настройки и бинарник не заменяются.",
                    "Восстановить работу и сохранить копию отдельно") == 0 }
            ServerUpdateRollbackState.Committed -> ServerUpdateRollbackAction.KeepCurrentAndDeleteBackup.takeIf {
                ask(title,intro+"Обновление было подтверждено, но удаление страховочной копии не завершилось. Приложение проверит рабочую установку перед удалением только этой копии.",
                    "Проверить сервер и удалить копию") == 0 }
            is ServerUpdateRollbackState.PreparedValid -> when(ask(title,intro+"Копия проверена и готова к восстановлению. Если текущая установка уже полностью работает, можно удалить только эту копию: " +
                    "приложение сначала проверит бинарник, конфигурацию, unit и активную службу.","Восстановить прежнее состояние","Текущее работает — удалить копию")) {
                0 -> ServerUpdateRollbackAction.RestorePrevious
                1 -> ServerUpdateRollbackAction.KeepCurrentAndDeleteBackup
                else -> null
            }
            is ServerUpdateRollbackState.PreparedCorrupted -> {
                check(state.diagnostic == "missing or unsafe state") { "Страховочная копия неполная или не прошла проверку: ${state.diagnostic}. Нужна ручная проверка сервера по SSH" }
                ServerUpdateRollbackAction.ArchiveLegacyPreparation.takeIf {
                    ask(title,intro+"Страховочная копия неполная. Если сервер работает, приложение может проверить установку и сохранить старую копию отдельно, не удаляя её.",
                        "Проверить сервер и сохранить копию отдельно") == 0 }
            }
            is ServerUpdateRollbackState.UnknownState -> error("Состояние страховочной копии не распознано: ${state.diagnostic}. Обычный деплой заблокирован до ручной проверки по SSH")
        } ?: error("Установка отменена: сначала нужно разобраться с копией прошлого обновления")
        update(4,"Обрабатываю копию прошлого обновления...")
        log(ops.resolveServerUpdateRollback(action,server["password"]))
    }
    /** WDTT Plus's createPersistentSafetyBackup: an old server without backups keeps only the rollback copy. */
    private suspend fun createPersistentSafetyBackup(server: DeployServer) {
        try { runInterruptible { WdttPlusAdmin(server).createBackup("pre_deploy") } }
        catch(e: Exception) {
            if(e is CancellationException) throw e
            val message = e.message.orEmpty().lowercase()
            if(listOf("не поддерживает","неизвестная admin-команда","admin_socket_unavailable","старый wdtt-server").any { it in message })
                log("Постоянная копия недоступна на прежней версии сервера; страховочная копия обновления остаётся включённой.")
            else throw IllegalStateException("не удалось создать обязательную серверную копию перед изменением: ${e.message}",e)
        }
    }
    /** WDTT Plus's performUninstall: its own steps and their verification, keeping or removing /etc/wdtt. */
    private suspend fun uninstallWdttPlus(ops: WdttPlusDeployOps,server: DeployServer,mode: ServerUninstallMode) {
        update(12,"Проверяю владельца установки...")
        ops.assertAndroidDeployMayManageServer("удаления")
        if(mode == ServerUninstallMode.PreserveData) { update(16,"Защищаю сохраняемые данные...");ops.markPreservedAndroidData() }
        wdttPlusUninstallSteps(mode,server.port("sshPort"),server.port("peerPort"),server.port("wgPort")).forEachIndexed { index,(step,command) ->
            update(22+index*16,step);ops.exec(command,15_000L)
        }
        update(94,"Проверяю результат...")
        require(wdttPlusUninstallVerified(ops.exec(wdttPlusUninstallProbe(mode),15_000L),mode)) {
            "удаление завершилось не полностью; проверьте состояние сервера и повторите операцию"
        }
        server.recordUninstall();DeployStore.save(server)
        state.update { it.copy(config="",configCleared=true) }
        update(100,if(mode == ServerUninstallMode.PreserveData) "Удаление завершено, данные сохранены" else "Удаление завершено, данные удалены")
    }
    private fun wdttPlusOps(ssh: Session,server: DeployServer) = WdttPlusDeployOps { command,timeout ->
        exec(ssh,server,command,timeout,quiet=true).let { (code,output) -> when {
            code < 0 -> output.trimEnd()+"\nerror: SSH channel closed before exit status\n"
            code != 0 -> output.trimEnd()+"\nerror: remote command exited with code $code\n"
            else -> output
        } }
    }

    /** FreeTurn's own installer, pinned to the release of the client this app carries; it answers in JSON and sets up the server. */
    private suspend fun runFreeturn(ssh: Session,server: DeployServer,uninstall: Boolean) {
        update(10,"Загрузка установщика FreeTurn")
        val script=artifact(FreeturnRpc.INSTALLER,FreeturnRpc.INSTALLER_SHA256).readBytes()
        val sftp=ssh.openChannel("sftp") as ChannelSftp
        sftp.connect(30_000)
        try { sftp.putPrivate(script.inputStream(),"/tmp/.freeturn-install.sh") } finally { sftp.disconnect() }
        val target=quote(FreeturnRpc.SCRIPT)
        update(25,if(uninstall) "Удаление" else "Установка и запуск сервиса")
        val prepare="install -D -m 0700 /tmp/.freeturn-install.sh $target && rm -f /tmp/.freeturn-install.sh && bash $target "
        val arguments=if(uninstall) listOf("uninstall","--target=all","--purge") else listOf("apply")+FreeturnRpc.applyArguments(server)
        // The answer holds the client's keys: only the script's log lines reach the console.
        val result=exec(ssh,server,root(prepare+arguments.joinToString(" ") { quote(it) }),30*60_000L,quiet=true)
        val data=try { FreeturnRpc.data(result.second) } catch(e: org.json.JSONException) { throw IllegalStateException("Не удалось прочитать ответ установщика FreeTurn") }
        if(uninstall) {
            server.recordUninstall();DeployStore.save(server)
            state.update { it.copy(config="",configCleared=true) }
        } else {
            val link=data.getJSONObject("owner").getString("link")
            server.recordInstallation(link);DeployStore.save(server)
            state.update { it.copy(config=link) }
            log("Сервер установлен. Добавьте ссылку на звонок VK в импортированный профиль.")
        }
        update(100,if(uninstall) "Удаление завершено" else "Установка завершена")
    }

    private suspend fun runOlcRtc(ssh: Session, server: DeployServer, uninstall: Boolean) {
        val script = app.assets.open("olcrtc_install.sh").bufferedReader().use { it.readText() }.replace("\r\n", "\n")
        val action = if (uninstall) "remove" else "install"
        val room = server["olcRoom"].trim().let { if (server["olcService"] == "vkteams" && it.isNotEmpty()) DeployServer.teamsRoom(it) else it }
        // Jitsi: a room the user gives. VK Teams: the server makes its own guest call, which is Rawline's addition
        // to olcRTC; the installer builds it in (carriers/olcrtc/patch, copied into the assets).
        val teams = server["olcService"] == "vkteams"
        fun asset(name: String) = android.util.Base64.encodeToString(app.assets.open("olcrtc/$name").use { it.readBytes() }
            .toString(Charsets.UTF_8).replace("\r\n", "\n").toByteArray(), android.util.Base64.NO_WRAP)
        val command = "bash -c ${quote(script)} olcrtc ${quote(action)} ${quote(server.id)} ${quote(room)}" +
            if (teams) " vkteams ${asset("rawline_create.go.txt")}" else ""
        update(20, "olcRTC: подготовка сервиса на VPS")
        val (status, output) = exec(ssh, server, root(command), 20 * 60_000L, quiet = true)
        check(status == 0) { "Установка или удаление olcRTC завершилось с кодом $status" }
        if (uninstall) {
            server.recordUninstall()
            state.update { it.copy(config = "", configCleared = true) }
        } else {
            val key = Regex("(?m)^OLCRTC_KEY=([a-f0-9]{64})\\r?$").find(output)?.groupValues?.get(1)
                ?: error("Установщик olcRTC не вернул ключ подключения")
            val joined = Regex("(?m)^OLCRTC_ROOM=(https://[a-zA-Z0-9.-]+(:[0-9]{1,5})?/[a-zA-Z0-9._/-]+)\\r?$").find(output)?.groupValues?.get(1) ?: room
            check(joined.isNotEmpty()) { "Установщик olcRTC не вернул звонок VK Teams" }
            val link = (if (teams) "olcrtc://vkteams?vp8channel@" else "olcrtc://jitsi?datachannel@") + "$joined#$key$${android.net.Uri.encode(server["name"])}"
            server.recordInstallation(link)
            state.update { it.copy(config = link) }
        }
        DeployStore.save(server)
        update(100, if (uninstall) "Удаление завершено" else "Установка завершена")
    }

    private suspend fun artifact(url: String,sha: String): File {
        val target = File(app.cacheDir,"deploy-$sha.apk")
        fun digest(file: File): String {
            val hash = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input -> val buffer = ByteArray(65536);while(true) { val count=input.read(buffer);if(count<0) break;hash.update(buffer,0,count) } }
            return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        if(target.exists() && digest(target) == sha) return target
        target.delete()
        val http = OkHttpClient.Builder().callTimeout(5,TimeUnit.MINUTES).build()
        try {
            val call=http.newCall(Request.Builder().url(url).build());download=call
            currentCoroutineContext().ensureActive()
            call.execute().use { response ->
                check(response.isSuccessful) { "Не удалось загрузить установщик: HTTP ${response.code}" }
                val body=response.body ?: error("Пустой установщик");val total=body.contentLength()
                body.byteStream().use { input -> target.outputStream().use { output ->
                    val buffer=ByteArray(65536);var read=0L
                    while(true) { currentCoroutineContext().ensureActive();val count=input.read(buffer);if(count<0) break;read+=count;check(read<=80_000_000);output.write(buffer,0,count);update(if(total>0) 5+(read*20/total).toInt() else 5,"Загрузка установщика") }
                } }
            }
            check(digest(target) == sha) { "Контрольная сумма установщика не совпала" }
            return target
        } catch(e: Exception) { target.delete();throw e }
    }
    /** [quiet] keeps a command's output, such as a base64 copy of passwords.json, out of the console. */
    private suspend fun exec(ssh: Session,server: DeployServer,command: String,timeout: Long,quiet: Boolean = false): Pair<Int,String> {
        val channel=ssh.openChannel("exec") as ChannelExec
        val plan=deployStdinPlan(command,server["sudoPassword"].ifBlank { server["sshPassword"] })
        channel.setCommand("${plan?.command ?: command} 2>&1")
        channel.setInputStream(plan?.input.orEmpty().byteInputStream())
        val input=channel.inputStream
        val output=StringBuilder();var pending=""
        val deadline=System.currentTimeMillis()+timeout
        try {
            channel.connect(30_000)
            val buffer=ByteArray(8192)
            while(true) {
                currentCoroutineContext().ensureActive()
                check(System.currentTimeMillis()<deadline) { "Превышено время ожидания SSH-команды" }
                while(input.available()>0) {
                    val count=input.read(buffer);if(count<0) break
                    val part=String(buffer,0,count,Charsets.UTF_8);output.append(part);pending+=part
                    while(pending.contains('\n')) {
                        val line=redact(server,pending.substringBefore('\n'));pending=pending.substringAfter('\n')
                        val stage=DeployProtocol.progress(server.kind,line)
                        if(stage!=null) state.update { it.copy(percent=stage.first,step=stage.second,installerProgress=true) }
                        else if(!quiet) log(line)
                    }
                    if(output.length>1_000_000) output.delete(0,output.length-1_000_000)
                }
                if(channel.isClosed && input.available()==0) break
                delay(100)
            }
            if(pending.isNotBlank() && !quiet) log(redact(server,pending))
            return channel.exitStatus to output.toString()
        } finally { channel.disconnect() }
    }
    private fun ownDeviceId(): String = NativeHashPolicy.ownDeviceId()
}
