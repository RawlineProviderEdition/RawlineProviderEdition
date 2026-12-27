package app.rawline.mobile.deploy

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Installs and removals of MRTT servers, as its app runs them: each server has its own run, progress and error, several go
 * at once, one operation per server. Cancelling only breaks the connection and does not undo steps already done on the VPS.
 */
object MrttDeploy {
    private class Run(val id: String) {
        lateinit var job: Job
        @Volatile var session: Session? = null
        @Volatile var socket: java.net.Socket? = null
        @Volatile var trustReply: CompletableDeferred<Boolean>? = null
        @Volatile var cancelled = false
    }
    val states = MutableStateFlow<Map<String,DeployState>>(emptyMap())
    /** The name each running server is shown under. */
    val titles = MutableStateFlow<Map<String,String>>(emptyMap())
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val runs = java.util.concurrent.ConcurrentHashMap<String,Run>()
    fun running(id: String) = states.value[id]?.running==true
    private fun change(id: String,block: (DeployState) -> DeployState) = states.update { it+(id to block(it[id] ?: DeployState(id))) }
    private fun log(id: String,line: String) = change(id) { it.copy(logs=(it.logs+line+"\n").takeLast(200_000)) }
    private fun step(id: String,percent: Int,step: String) = change(id) { it.copy(percent=percent,step=step) }
    private fun redact(server: DeployServer,text: String): String {
        var result = text
        for(key in listOf("sshPassword","key","keyPassword","sudoPassword","password","adminToken")) if(server[key].isNotBlank()) result = result.replace(server[key],"[скрыто]")
        return result.replace(Regex("\\u001B\\[[0-9;]*[A-Za-z]"),"")
    }
    fun approve(id: String,approved: Boolean) { runs[id]?.trustReply?.complete(approved) }
    fun cancel(id: String) {
        val run = runs[id] ?: return
        if(run.cancelled) return
        run.cancelled = true
        change(id) { it.copy(stopping=true,step="Остановка…") }
        run.job.cancel(); run.trustReply?.complete(false)
        scope.launch { run.session?.disconnect(); runCatching { run.socket?.close() } }
    }
    fun cancelAll() = runs.keys.toList().forEach(::cancel)
    fun start(server: DeployServer,uninstall: Boolean) {
        if(running(server.id)) return
        val copy = DeployServer(JSONObject(server.json.toString()))
        // Automatic ports: free of the other services saved for this VPS; removal works on the installed ones.
        if(copy["manualPorts"]!="true") {
            copy["sshPort"]="22"
            if(!uninstall) DeployPorts.chooseAuto(copy,runCatching { DeployStore.all() }.getOrDefault(emptyList()))
            else { if(copy["peerPort"].isBlank()) copy["peerPort"]="46000"; if(copy["adminPort"].isBlank()) copy["adminPort"]="56002" }
        }
        val run = Run(server.id)
        runs[server.id] = run
        titles.update { it+(server.id to server["name"].ifBlank { server["host"] }) }
        states.update { it+(server.id to DeployState(server.id,true,0,"Подключение",config=server["config"])) }
        run.job = scope.launch {
            try { perform(run,copy,uninstall) }
            catch(e: Exception) {
                // Breaking off a blocking call surfaces as its own error; after a cancel it is the cancel, not a failure.
                if(e is CancellationException || run.cancelled) {
                    log(run.id,"Отменено пользователем. Уже выполненные на VPS шаги не откатываются: при необходимости запустите ещё раз.")
                    change(run.id) { it.copy(step="Отменено пользователем") }
                } else {
                    log(run.id,"Ошибка: "+redact(copy,e.message ?: e.javaClass.simpleName))
                    change(run.id) { it.copy(step="Ошибка установки или SSH") }
                }
            } finally {
                run.session?.disconnect(); runCatching { run.socket?.close() }
                // A new run for this server may already be going: it owns the state now.
                if(runs.remove(run.id,run)) {
                    val stored = DeployPorts.storedKeys.associateWith { copy[it] }
                    change(run.id) { it.copy(running=false,stopping=false,stored=stored) }
                    titles.update { it-run.id }
                }
            }
        }
    }
    private suspend fun connect(run: Run,server: DeployServer): Session {
        val jsch = JSch()
        if(server["auth"]=="key") jsch.addIdentity("Rawline",server["key"].toByteArray(),null,server["keyPassword"].takeIf { it.isNotEmpty() }?.toByteArray())
        jsch.hostKeyRepository = object : HostKeyRepository {
            override fun check(host: String,bytes: ByteArray): Int {
                val fingerprint = "SHA256:"+android.util.Base64.encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(bytes),android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
                val expected = server["hostKey"]
                if(expected.isNotBlank()) return if(expected==fingerprint) HostKeyRepository.OK else HostKeyRepository.CHANGED
                val reply = CompletableDeferred<Boolean>(); run.trustReply = reply
                change(run.id) { it.copy(trust=fingerprint) }
                val accepted = runBlocking { withTimeoutOrNull(120_000) { reply.await() } }==true
                change(run.id) { it.copy(trust="") }; run.trustReply = null
                if(!accepted) return HostKeyRepository.CHANGED
                server["hostKey"] = fingerprint; DeployStore.save(server)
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
        run.session = ssh
        ssh.setSocketFactory(object : SocketFactory {
            override fun createSocket(host: String,port: Int) = java.net.Socket().also { run.socket = it; if(run.cancelled) it.close() }.apply { connect(java.net.InetSocketAddress(host,port),30_000) }
            override fun getInputStream(socket: java.net.Socket) = socket.getInputStream()
            override fun getOutputStream(socket: java.net.Socket) = socket.getOutputStream()
        })
        ssh.setConfig("StrictHostKeyChecking","yes")
        ssh.setConfig("PreferredAuthentications",if(server["auth"]=="key") "publickey" else "password,keyboard-interactive")
        if(server["auth"]!="key") ssh.setPassword(server["sshPassword"])
        ssh.setServerAliveInterval(15000); ssh.setServerAliveCountMax(4)
        ssh.connect(30_000)
        currentCoroutineContext().ensureActive()
        return ssh
    }
    private suspend fun exec(run: Run,ssh: Session,server: DeployServer,command: String,timeout: Long,root: Boolean = true): Pair<Int,String> {
        val channel = ssh.openChannel("exec") as ChannelExec
        val plan = if(root) rootStdinPlan(command,server["sudoPassword"].ifBlank { server["sshPassword"] },"") else null
        channel.setCommand((plan?.command ?: command)+" 2>&1")
        channel.setInputStream(plan?.input.orEmpty().byteInputStream())
        val input = channel.inputStream
        val output = StringBuilder(); var pending = ""
        val deadline = System.currentTimeMillis()+timeout
        val buffer = ByteArray(8192)
        try {
            channel.connect(30_000)
            while(true) {
                currentCoroutineContext().ensureActive()
                check(System.currentTimeMillis()<deadline) { "Превышено время ожидания SSH-команды" }
                while(input.available()>0) {
                    val count = input.read(buffer); if(count<0) break
                    val part = String(buffer,0,count,Charsets.UTF_8); output.append(part); pending += part
                    while(pending.contains('\n')) {
                        val line = redact(server,pending.substringBefore('\n')); pending = pending.substringAfter('\n')
                        val stage = DeployProtocol.progress("mrtt",line)
                        if(stage!=null) change(run.id) { it.copy(percent=stage.first,step=stage.second,installerProgress=true) }
                        else if(!line.startsWith("MRTT_DEPLOY_") && !line.startsWith("MRTT_DNS_KEY|")) log(run.id,line)
                    }
                    if(output.length>1_000_000) output.delete(0,output.length-1_000_000)
                }
                if(channel.isClosed && input.available()==0) break
                delay(100)
            }
            return channel.exitStatus to output.toString()
        } finally { channel.disconnect() }
    }
    private suspend fun perform(run: Run,server: DeployServer,uninstall: Boolean) {
        server.validate(!uninstall)
        val ssh = connect(run,server)
        val machine = exec(run,ssh,server,"uname -m",30_000,root = false).second.trim()
        val arch = if(uninstall) "" else MrttBundle.arch(machine)
        step(run.id,5,"Загрузка файлов сервера")
        val files = mutableListOf("deploy.sh")
        if (!uninstall) {
            files.add("mrtt-server-linux-$arch")
            if (server["mdttDomain"].isNotEmpty()) files.add("mdtt-server-linux-$arch")
        }
        val bundle = MrttBundle.load(*files.toTypedArray())
        currentCoroutineContext().ensureActive()
        // A private folder of the SSH user: SFTP writes there without root, deploy.sh reads it as root.
        val dir = exec(run,ssh,server,"mktemp -d /tmp/mrtt-deploy.XXXXXXXX",30_000,root = false).second.trim()
        require(dir.matches(Regex("""/tmp/mrtt-deploy\.[A-Za-z0-9]{8}"""))) { "Не удалось создать временную папку на VPS" }
        try {
            val upload = linkedMapOf("deploy.sh" to bundle["deploy.sh"])
            if(!uninstall) {
                upload["mrtt-server"] = bundle["mrtt-server-linux-$arch"]
                upload["mrtt-admin.token"] = server["adminToken"].toByteArray()
                if(server["mdttDomain"].isNotEmpty()) upload["mdtt-server"] = bundle["mdtt-server-linux-$arch"]
            }
            val sftp = ssh.openChannel("sftp") as ChannelSftp
            sftp.connect(30_000)
            try {
                step(run.id,10,"Загрузка нового сервера")
                for((name,bytes) in upload) {
                    requireNotNull(bytes?.takeIf { it.isNotEmpty() }) { "В релизе MRTT нет файла $name" }
                    sftp.put(bytes!!.inputStream(),"$dir/$name"); sftp.chmod(384,"$dir/$name")
                }
            } finally { sftp.disconnect() }
            val environment = environment(server,dir)
            if(uninstall) {
                step(run.id,30,"Удаление через deploy.sh")
                // deploy.sh and sudo report a failure by the exit code only: the server is not marked removed then.
                val removal = exec(run,ssh,server,"$environment bash ${DeployProtocol.quote("$dir/deploy.sh")} uninstall",10*60_000L)
                require(removal.first==0) { "Удаление MRTT завершилось с ошибкой. Проверьте журнал и пароль sudo, затем повторите удаление" }
                server.recordUninstall(); DeployStore.save(server)
                change(run.id) { it.copy(config="",configCleared=true) }
                step(run.id,100,"Удаление завершено")
                return
            }
            step(run.id,15,"Установка сервера")
            val result = exec(run,ssh,server,"$environment bash ${DeployProtocol.quote("$dir/deploy.sh")} install",30*60_000L)
            require(DeployProtocol.successful("mrtt",result.first,result.second)) { MrttBundle.failure(result.second) }
            val pin = MrttBundle.pin(result.second)
            require(pin.isNotEmpty()) { "Не получен TLS-отпечаток API" }
            val key = MrttBundle.dnsKey(result.second).takeIf { server["mdttDomain"].isNotEmpty() }.orEmpty()
            if(key.isEmpty()) MrttBundle.dnsError(result.second)?.let { log(run.id,"MDTT не установлен: $it") }
            server["adminPin"] = pin; server["mdttKey"] = key; server["installed"] = "true"
            // MRTT 2.1+ has no owner password: as in the original app the deploy gives the server's API,
            // and configs are made on the server, each with a password the server generates.
            log(run.id,"Сервер установлен. Создайте конфиг в управлении сервером: пароль выдаёт сервер.")
            server.recordInstallation(""); DeployStore.save(server)
            change(run.id) { it.copy(config="",installedWithoutLink=true) }
            step(run.id,100,"Установка завершена")
        } finally {
            removeUpload(run,ssh,server,dir)
        }
    }

    /** The folder holds the administrator token. Stop closes the connection, so then a new one removes it. */
    private suspend fun removeUpload(run: Run,ssh: Session,server: DeployServer,dir: String) = withContext(NonCancellable) {
        val command = "rm -rf -- ${DeployProtocol.quote(dir)}"
        if(ssh.isConnected && runCatching { exec(run,ssh,server,command,10_000L).first }.getOrNull()==0) return@withContext
        // Never asks about an unknown server key: without a remembered one nothing was uploaded.
        if(server["hostKey"].isBlank()) return@withContext
        runCatching {
            val cleaner = Run(run.id)
            val cleanup = connect(cleaner,server)
            try { exec(cleaner,cleanup,server,command,10_000L) } finally { cleanup.disconnect() }
        }
    }

    /** What DeployTab.kt of the app passes to deploy.sh. */
    internal fun environment(server: DeployServer,dir: String): String {
        val dns = listOf(server["dns1"],server["dns2"]).filter { it.isNotBlank() }.joinToString(",").ifEmpty { "1.1.1.1,1.0.0.1" }
        return "env MRTT_UPLOAD_DIR=${DeployProtocol.quote(dir)} MRTT_DNS_SERVERS=${DeployProtocol.quote(dns)} MRTT_DTLS_PORT=${server.port("peerPort")}" +
            (if(server["manualPorts"]=="true" && server["mrttRawPort"].isNotBlank()) " MRTT_RAW_PORT=${server.port("mrttRawPort")}" else "") +
            " MRTT_ADMIN_PORT=${server.port("adminPort")} MRTT_DOCKER=${if(server["docker"]=="true") "1" else "0"} MRTT_SSH_PORT=${server.port("sshPort")}" +
            " MRTT_DNS_TUNNEL_DOMAIN=${DeployProtocol.quote(server["mdttDomain"])}"
    }
}
