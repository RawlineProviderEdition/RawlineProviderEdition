package app.rawline.mobile.deploy

import app.rawline.mobile.bg.carrier.AccountLab
import app.rawline.mobile.ktx.app
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.json.jsonObjectOf
import app.rawline.mobile.outbound.link.Hosts
import app.rawline.mobile.outbound.types.Mrtt
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.Session
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/** MRTT's own server release: deploy.sh, the server and MDTT for each architecture. */
object MrttBundle {
    const val URL = "https://github.com/ttrroyy/MRTT/releases/download/v1.3/mrtt_server-v1.3.tar.gz"
    const val SHA256 = "4e78f5eb8f1f7717f27e8cdb0516305301f6a16b18b33033c4e9ec75334a73fe"
    private const val DIR = "mrtt-server-v1.3/"
    fun load(): Map<String,ByteArray> {
        val cached = File(app.cacheDir,"mrtt-server-$SHA256.tar.gz")
        fun digest(file: File): String {
            val hash = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input -> val buffer = ByteArray(65536); while(true) { val count = input.read(buffer); if(count<0) break; hash.update(buffer,0,count) } }
            return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        if(!cached.exists() || digest(cached)!=SHA256) {
            cached.delete()
            OkHttpClient.Builder().callTimeout(5,TimeUnit.MINUTES).build().newCall(Request.Builder().url(URL).build()).execute().use { response ->
                check(response.isSuccessful) { "Загрузка файлов сервера: HTTP ${response.code}" }
                cached.outputStream().use { output -> response.body!!.byteStream().copyTo(output) }
            }
            check(digest(cached)==SHA256) { cached.delete(); "Контрольная сумма файлов сервера не совпала" }
        }
        return untar(GZIPInputStream(ByteArrayInputStream(cached.readBytes())).readBytes())
    }
    /** Plain files of a ustar archive, named without the release folder. */
    internal fun untar(data: ByteArray): Map<String,ByteArray> {
        val files = linkedMapOf<String,ByteArray>()
        var at = 0
        while(at+512<=data.size && data[at]!=0.toByte()) {
            val name = String(data,at,100,Charsets.US_ASCII).substringBefore('\u0000').removePrefix("./").removePrefix(DIR)
            val size = String(data,at+124,12,Charsets.US_ASCII).trim { it=='\u0000' || it==' ' }.toLong(8).toInt()
            val kind = data[at+156].toInt().toChar()
            if(kind=='0' || kind=='\u0000') files[name] = data.copyOfRange(at+512,at+512+size)
            at += 512+(size+511)/512*512
        }
        return files
    }
    fun arch(machine: String) = when(machine.trim().lowercase()) {
        "x86_64","amd64" -> "amd64"
        "aarch64","arm64" -> "arm64"
        "armv7l","armv7","armhf" -> "armv7"
        else -> error("Архитектура VPS ${machine.trim()} пока не поддерживается. Поддерживаются: x86_64, aarch64, armv7l")
    }
    /** The installer's die() prints "[✗] reason"; the last one is why it stopped. */
    fun failure(output: String): String =
        output.lineSequence().mapNotNull { it.substringAfter("[✗]","").trim().takeIf(String::isNotEmpty) }.lastOrNull()?.take(360)
            ?: "Установщик не подтвердил запуск MRTT"
    private val PIN = Regex("(?m)^MRTT_ADMIN_PIN\\|(sha256/[A-Za-z0-9+/=]{44})\\s*$")
    private val KEY = Regex("(?m)^MRTT_DNS_KEY\\|([0-9a-f]{32})\\s*$")
    private val DNS_ERROR = Regex("(?m)^MRTT_DNS_ERROR\\|(.*)$")
    fun pin(output: String) = PIN.find(output)?.groupValues?.get(1).orEmpty()
    fun dnsKey(output: String) = KEY.find(output)?.groupValues?.get(1).orEmpty()
    fun dnsError(output: String) = DNS_ERROR.find(output)?.groupValues?.get(1)?.trim()
}

class MrttApiException(message: String): IOException(message)

/**
 * An MRTT 1.3 server: its configs go through the qWDTT admin API (QwdttAdmin, tunnelled over SSH), its own VK and MAX
 * accounts and their bindings to configs over SSH, as ProviderSharing.kt of the app and the desktop's mrttAdmin keep them.
 */
class MrttAdmin(private val server: DeployServer) {
    val available: Boolean get() = server["installed"]=="true" && server["adminPin"].startsWith("sha256/") && server["adminToken"].isNotBlank()

    private fun root(ssh: Session,script: String,payload: String): String {
        val plan = rootStdinPlan("bash -c "+DeployProtocol.quote(script),server["sudoPassword"].ifBlank { server["sshPassword"] },payload)
        val channel = ssh.openChannel("exec") as ChannelExec
        channel.setCommand(plan.command+" 2>&1")
        channel.setInputStream(plan.input.byteInputStream())
        val input = channel.inputStream
        channel.connect(30_000)
        try {
            val output = input.bufferedReader().use { it.readText() }
            while(!channel.isClosed) Thread.sleep(50)
            if(channel.exitStatus!=0) throw MrttApiException(output.trim().takeLast(300).ifEmpty { "Команда MRTT на VPS завершилась с ошибкой. Обновите сервер." })
            return output
        } finally { channel.disconnect() }
    }
    private fun run(script: String,payload: String = "") = SshSessions.use(server) { root(it,script,payload) }

    /** The server's accounts: id → provider. */
    fun accounts(): Map<String,String> {
        val output = run("test -d /etc/mrtt/max-accounts && test -s /etc/mrtt/max.key || { echo '{}'; exit 0; }\n$ACCOUNTS --provider-list")
        val json = runCatching { JSONObject(output.trim()) }.getOrElse { throw MrttApiException("Сервер не вернул список аккаунтов. Обновите MRTT на VPS.") }
        return json.keys().asSequence().associateWith { json.optString(it) }
    }
    /** Saves a lab account on the server under its own ID. */
    fun importAccount(slot: String): String {
        val id = serverId(slot)
        run(importScript(id),serverAccount(AccountLab.slotTurnAccount(slot)).toString())
        return id
    }
    fun removeAccount(id: String) {
        require(ACCOUNT_ID.matches(id)) { "Некорректный ID аккаунта" }
        run("$ACCOUNTS$BINDINGS --provider-remove '$id'")
    }
    /** The server accounts a config gets its TURN from: provider → account ID. */
    fun binding(password: String): Map<String,String> {
        if(password.isEmpty()) return emptyMap()
        val output = run("test -s /etc/mrtt/turn-bindings.json || { echo '[]'; exit 0; }\n/usr/local/bin/mrtt-server$BINDINGS --list-turn-bindings",
            JSONObject().put("passwords",JSONArray().put(password)).toString())
        val list = runCatching { JSONArray(output.trim()) }.getOrElse { throw MrttApiException("Сервер не вернул привязки. Обновите MRTT на VPS.") }
        val first = list.optJSONObject(0) ?: return emptyMap()
        return first.keys().asSequence().associateWith { first.optString(it) }
    }
    fun bind(password: String,accounts: List<String>,days: Int) {
        require(password.isNotEmpty() && accounts.size<=2 && accounts.all(ACCOUNT_ID::matches))
        run("$ACCOUNTS$BINDINGS --issue-turn-binding",JSONObject().put("accounts",JSONArray(accounts))
            .put("peer",Hosts.displayAddress(server["host"],server.port("peerPort"))).put("days",days.coerceIn(1,365)).put("password",password).toString())
    }
    /** A config's link, made as the deploy makes the owner's. */
    fun link(password: String,name: String,diagKey: String = "") = link(server,password,name,server["adminPin"],server["mdttKey"],diagKey)

    companion object {
        private const val ACCOUNTS = "/usr/local/bin/mrtt-server --provider-accounts-dir /etc/mrtt/max-accounts --provider-key-file /etc/mrtt/max.key"
        private const val BINDINGS = " --turn-bindings /etc/mrtt/turn-bindings.json"
        private val ACCOUNT_ID = Regex("^[A-Za-z0-9_-]{1,64}$")

        /** A lab slot on the server: account-2 → vk-2, max → max. */
        internal fun serverId(slot: String) = if(slot.startsWith("account")) "vk"+slot.removePrefix("account") else slot

        /** A lab account as the server stores it (provider_accounts.go of MRTT). */
        internal fun serverAccount(turn: JsonObject): JSONObject = if(turn.string("provider")=="max") {
            val agent = turn.obj("user_agent").let { if(it.isEmpty()) JSONObject() else JSONObject(it.toCompact()) }
            JSONObject().put("transport","web").put("token",turn.string("token")).put("device_id",turn.string("device_id"))
                .put("group_id",turn.string("group_id")).put("user_agent",agent)
        } else JSONObject().put("transport","vk").put("token",turn.string("token")).put("device_id",turn.string("device_id"))

        /** providerImportCommand of MaxOwnerDialog.kt: the first account also creates the key and the binding registry. */
        private fun importScript(id: String) = """set -eu
umask 077
test -x /usr/local/bin/mrtt-server
exec 9>/run/lock/mrtt-max-owner
flock -x 9
restart=0
test -f /etc/mrtt/turn-bindings.json && test -d /etc/mrtt/max-accounts || restart=1
install -d -m 0700 /etc/mrtt/max-accounts
if [ ! -e /etc/mrtt/max.key ]; then
    key=${'$'}(mktemp /etc/mrtt/.max-key.XXXXXXXX)
    trap 'rm -f -- "${'$'}key"' EXIT
    openssl rand -base64 32 > "${'$'}key"
    mv -T -- "${'$'}key" /etc/mrtt/max.key
fi
$ACCOUNTS --provider-import '$id'
if [ ! -e /etc/mrtt/turn-bindings.json ]; then
    registry=${'$'}(mktemp /etc/mrtt/.bindings.XXXXXXXX)
    printf '%s\n' '{"grants":{}}' > "${'$'}registry"
    mv -T -- "${'$'}registry" /etc/mrtt/turn-bindings.json
fi
if [ "${'$'}restart" = 1 ]; then systemctl restart mrtt; fi
systemctl is-active --quiet mrtt"""

        /**
         * LegacyMrttLink.shareProfile of the app for a config of this server, with serverAccessJson: the API pin, its
         * port when not the default, and MDTT when it is set up.
         */
        fun link(server: DeployServer,password: String,name: String,pin: String,dnsKey: String,diagKey: String): String {
            fun encode(value: String) = URLEncoder.encode(value,"UTF-8")
            val title = name.ifEmpty { "MRTT "+server["host"] }.take(100)
            val fields = mutableListOf("v=2","name="+encode(title),"host="+encode(server["host"].trim()),"peer="+server.port("peerPort"),
                "password="+encode(password),"client=9000","workers=${Mrtt.DEFAULT_WORKERS}")
            if(diagKey.isNotEmpty()) fields += "dk="+encode(diagKey)
            if(pin.isNotEmpty()) {
                val access = jsonObjectOf("pin" to pin)
                val apiPort = server["adminPort"].toIntOrNull() ?: Mrtt.BINDING_PORT
                if(apiPort!=Mrtt.BINDING_PORT && apiPort>0) access["bp"] = apiPort
                if(server["mdttDomain"].isNotEmpty() && dnsKey.isNotEmpty()) { access["dns"] = server["mdttDomain"]; access["dk"] = dnsKey }
                fields += "sa="+encode(access.toCompact())
            }
            return Mrtt.SCHEME+Mrtt.encrypt("connect?"+fields.joinToString("&"))
        }
    }
}
