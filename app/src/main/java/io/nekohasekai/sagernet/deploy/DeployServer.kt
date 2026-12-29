package app.rawline.mobile.deploy

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import app.rawline.mobile.ktx.app
import app.rawline.mobile.outbound.link.Hosts
import app.rawline.mobile.outbound.types.Mrtt
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class DeployServer(val json: JSONObject) {
    val id: String get() = json.getString("id")
    val kind: String get() = json.getString("kind")
    operator fun get(key: String): String = json.optString(key)
    operator fun set(key: String,value: String) { json.put(key,value) }
    fun isEmptyDraft(): Boolean {
        val defaults=create(kind).json
        val generated=setOf("id","deviceId","adminToken","secretPath")
        val keys=(json.keys().asSequence().toSet()+defaults.keys().asSequence().toSet())-generated
        return keys.all { json.optString(it)==defaults.optString(it) }
    }
    fun port(key: String): Int {
        // Automatic ports: the original defaults until an install chose them (autoPorts); then the ports DeployPorts chose, which the server
        // keeps (a second service on the VPS moves them). Custom values stay stored for the manual mode meanwhile.
        val value=if(kind=="csqtt" && get("manualPorts")!="true") when(key) {
            "sshPort" -> "22"
            "peerPort" -> if(get("autoPorts")=="true") get(key) else "46000"
            "webPort" -> if(get("autoPorts")=="true") get(key) else "46002"
            else -> get(key)
        } else get(key)
        return value.toInt().also { require(it in 1..65535) }
    }
    fun recordInstallation(config: String) { set("installed","true");set("config",config) }
    fun recordUninstall() { set("installed","false");set("config","") }
    fun panelUrl(): String = "https://"+Hosts.displayAddress(get("host").ifBlank { "IP" },
        port("webPort"))+get("secretPath").takeIf { it.isNotBlank() }?.let { "/$it" }.orEmpty()
    fun editSignature(): String = json.keys().asSequence()
        .filterNot { json.optString(it).isEmpty() || it in setOf("config","installed","hostKey","exitHostKeys","adminPin","mdttKey","autoPorts") || (it in setOf("manualPorts","docker") && json.optString(it)!="true") }.sorted()
        .joinToString(";") { key -> val value=json.optString(key);"${key.length}:$key${value.length}:$value" }
    fun validateAddress() {
        require(get("host").matches(Regex("[A-Za-z0-9.:_-]+"))) { "Укажите IP или домен без схемы и порта" }
        require(get("user").matches(Regex("[A-Za-z0-9_.-]+"))) { "Укажите логин SSH" }
    }
    fun validate(install: Boolean) {
        require(kind in listOf("qwdtt","csqtt","mrtt","wdttplus","freeturn","olcrtc"))
        validateAddress()
        if (kind == "olcrtc") {
            port("sshPort")
            require(if (get("auth") == "key") get("key").isNotBlank() else get("sshPassword").isNotBlank()) { "Укажите данные для входа по SSH" }
            require(id.matches(Regex("[a-fA-F0-9-]{36}")))
            val room = get("olcRoom").trim()
            if (get("olcService") == "vkteams")
                require(!install || room.isEmpty() || teamsRoom(room).isNotEmpty()) {
                    "Укажите приглашение VK Teams (https://calls.myteam.mail.ru/join/код или сам код) или оставьте поле пустым"
                }
            else require(!install || room.matches(Regex("https://[a-zA-Z0-9.-]+(:[0-9]{1,5})?/[a-zA-Z0-9._/-]+"))) {
                "Укажите адрес комнаты Jitsi вида https://сервер/комната"
            }
            return
        }
        if(kind=="mrtt") require(!get("host").contains(':')) { "Укажите IP или домен без порта" }
        for(key in listOf("sshPort","peerPort")) port(key)
        when(kind) {
            "qwdtt" -> { port("wgPort"); port("rawPort"); port("adminPort"); port("directPort") }
            "wdttplus" -> { port("wgPort"); port("localPort") }
            "freeturn" -> port("wgPort")
            "mrtt" -> port("adminPort")
            else -> port("webPort")
        }
        if(get("auth") == "key") require(get("key").isNotBlank()) { "Загрузите SSH-ключ" }
        else require(get("sshPassword").isNotBlank()) { "Введите пароль SSH" }
        if(kind=="csqtt") {
            // CSQTT's validate_distinct_network_ports refuses these on the server, after the upload.
            val peer=port("peerPort"); val web=port("webPort"); val ssh=port("sshPort")
            require(peer!=ssh) { "Порт туннеля совпадает с портом SSH" }
            require(peer!=80) { "Порт туннеля не может быть 80: его не принимает установщик CSQTT" }
            require(web!=ssh) { "Порт панели совпадает с портом SSH" }
            require(peer!=web) { "Порт туннеля совпадает с портом панели" }
        }
        // FreeTurn's install.sh refuses a new WireGuard on the relay's own port; an external VPN does not use it.
        if(kind=="freeturn" && get("ftBackend")!="external") require(port("peerPort")!=port("wgPort")) { "Порт WireGuard должен отличаться от порта FreeTurn" }
        if(kind=="mrtt") {
            if(get("manualPorts")=="true" && get("mrttRawPort").isNotBlank()) {
                require(port("mrttRawPort") != port("peerPort")) { "UDP-порты RAW и MRTT должны различаться" }
            }
            require(setOf(port("peerPort"),port("adminPort"),port("sshPort")).size==3) { "Порты MRTT, API и SSH должны различаться" }
            require(get("mdttDomain").isEmpty() || (get("mdttDomain").length<=120 && get("mdttDomain").matches(Regex("""^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$""")))) { "Некорректный домен MDTT" }
        }
        if(!install) return
        if(kind=="mrtt") {
            require(get("adminToken").length>=32) { "Нет токена API: создайте сервер заново" }
            return
        }
        if(kind == "freeturn") {
            if(get("ftBackend") == "external") require(externalAddress(get("ftConnect"))) { "Укажите адрес VPN на сервере: хост:порт (порт 1–65535, IPv6 в квадратных скобках)" }
            return
        }
        require(get("password").isNotBlank() && get("password").none { it == '|' }) { "Задайте пароль туннеля" }
        for(key in listOf("password","webUser","webPassword","botToken")) require(get(key).none { it == '\n' || it == '\r' || it == '\u0000' })
        if(kind == "wdttplus") {
            require(get("password").length in 8..256) { "Главный пароль: от 8 до 256 символов" }
            require(get("dns").isBlank() || get("dns").matches(Regex("[0-9a-fA-F:.,]{1,255}"))) { "DNS: адреса через запятую" }
            // As WDTT Plus's deploy.sh parses WDTT_DNS: one to four addresses, no empty entries.
            if(get("dns").isNotBlank()) get("dns").split(',').let { list ->
                require(list.size<=4) { "DNS: не больше четырёх адресов" }
                list.firstOrNull { !ipLiteral(it) }?.let { throw IllegalArgumentException("DNS: некорректный адрес «$it»") }
            }
        } else if(kind == "csqtt") {
            require(get("password").matches(Regex("[A-Za-z0-9]{16}"))) { "Пароль туннеля: ровно 16 латинских букв и цифр" }
            require(get("webUser").matches(Regex("[A-Za-z0-9]+")) && get("webPassword").matches(Regex("[A-Za-z0-9]+"))) { "Логин и пароль панели: латиница и цифры" }
            require(get("secretPath").matches(Regex("[A-Za-z0-9_-]{16,128}"))) { "Создайте секретный путь панели" }
        }
        else {
            require(get("adminId").all(Char::isDigit))
            for(key in listOf("dns1","dns2")) require(get(key).split('.').let { it.size == 4 && it.all { part -> part.toIntOrNull()?.let { it in 0..255 } == true } }) { "DNS должен быть IPv4-адресом" }
        }
    }
    companion object {
        internal fun ipLiteral(value: String): Boolean {
            if(value.contains('.') && !value.contains(':'))
                return value.split('.').let { it.size==4 && it.all { part -> part.length in 1..3 && part.all(Char::isDigit) && part.toInt() in 0..255 } }
            if(!value.matches(Regex("[0-9a-fA-F:]{2,39}")) || value.split("::").size>2) return false
            val groups=value.split(':').filter { it.isNotEmpty() }
            return groups.all { it.length<=4 } && (if(value.contains("::")) groups.size<8 else groups.size==8)
        }

        /** install.sh's --connect: host:port, the port 1-65535, an IPv6 host in brackets. */
        internal fun externalAddress(value: String): Boolean {
            if(!value.matches(Regex("""[A-Za-z0-9.:\[\]-]+:[0-9]{1,5}"""))) return false
            val split=value.lastIndexOf(':')
            val host=value.substring(0,split); val port=value.substring(split+1).toInt()
            if(port !in 1..65535 || host.isEmpty()) return false
            return if(host.startsWith('[')) host.endsWith(']') && ipLiteral(host.substring(1,host.length-1)) && host.substring(1,host.length-1).contains(':')
                else !host.contains(':') && !host.contains('[') && !host.contains(']')
        }

        /** A VK Teams invite or its bare code, as olcRTC's provider takes them; "" for anything else. */
        fun teamsRoom(value: String): String {
            val trimmed = value.trim()
            val url = if (trimmed.matches(Regex("[a-zA-Z0-9_-]+"))) "https://calls.myteam.mail.ru/join/$trimmed" else trimmed
            return url.takeIf { it.matches(Regex("https://calls\\.myteam\\.mail\\.ru/join/[a-zA-Z0-9_-]+")) }.orEmpty()
        }
        fun create(kind: String) = DeployServer(JSONObject().put("id",java.util.UUID.randomUUID().toString()).put("kind",kind)).apply {
            set("name","");set("user","root");set("auth","password");set("sshPort","22")
            set("peerPort",if(kind == "csqtt" || kind == "mrtt") "46000" else "56000");set("localPort","9000");set("dns","")
            set("wgPort","56001");set("directPort","56002");set("rawPort","56003");if(kind=="mrtt") set("mrttRawPort","46003");set("adminPort","56002");set("webPort","46002")
            set("dns1","1.1.1.1");set("dns2","1.0.0.1");set("deviceId",java.util.UUID.randomUUID().toString())
            set("adminToken",java.util.UUID.randomUUID().toString()+java.util.UUID.randomUUID().toString())
            if(kind == "csqtt") set("secretPath",java.util.UUID.randomUUID().toString())
            if(kind == "freeturn") { set("wgPort","51820");set("ftMethod","docker");set("ftBackend","new");set("ftMode","udp");set("ftObf","rtpopus3") }
        }
    }
}

/** SSH credentials are local-only: encrypted, excluded from backups and profile exports. */
object DeployStore {
    private fun file() = AtomicFile(File(app.noBackupFilesDir,"deploy-servers"))
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("Rawline.deploy",null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES","AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("Rawline.deploy",KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
        }.generateKey()
    }
    /**
     * The list as last read or written in this process. A server screen draws from it at once instead of opening empty
     * and filling in after the KeyStore decryption; it then reads the file and redraws only if something changed.
     */
    @Volatile private var snapshot: String? = null
    private fun parse(text: String): List<DeployServer> = JSONArray(text).let { items -> (0 until items.length()).map { DeployServer(items.getJSONObject(it)) } }
    fun cached(): List<DeployServer>? = snapshot?.let { runCatching { parse(it) }.getOrNull() }
    @Synchronized fun all(): List<DeployServer> {
        if(!file().baseFile.exists()) { snapshot = "[]"; return emptyList() }
        val bytes = file().readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,bytes.copyOfRange(0,12)))
        val text = String(cipher.doFinal(bytes.copyOfRange(12,bytes.size)),Charsets.UTF_8)
        snapshot = text
        return parse(text)
    }
    @Synchronized fun save(server: DeployServer) {
        val stored = all()
        // Confirmed on the server's exit IP screen; an editor opened before that does not know them.
        if(server["exitHostKeys"].isEmpty()) stored.firstOrNull { it.id == server.id }?.get("exitHostKeys")?.takeIf { it.isNotEmpty() }?.let { server["exitHostKeys"] = it }
        val items = stored.filter { it.id != server.id } + server
        write(items)
    }
    @Synchronized fun remove(id: String) { write(all().filter { it.id != id }) }
    @Synchronized fun savedServers(): List<DeployServer> {
        val stored=all()
        val kept=stored.filterNot { it.isEmptyDraft() }
        if(kept.size!=stored.size) write(kept)
        return kept
    }
    @Synchronized fun removeEmptyDrafts() { savedServers() }
    private fun write(items: List<DeployServer>) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE,key()) }
        val text = JSONArray(items.map { it.json }).toString()
        val data = cipher.iv+cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        val output = file().startWrite()
        try { output.write(data);file().finishWrite(output);snapshot = text } catch(e: Exception) { file().failWrite(output);snapshot = null;throw e }
    }
}

/** Automatic ports: the installers' defaults, moved up in steps of 10 until no other service saved for the same
 *  host holds one of them. qWDTT, MRTT and TARVIS all start at 56000, so a second one on a VPS used to clash. */
object DeployPorts {
    private val keys = listOf("peerPort","wgPort","rawPort","directPort","adminPort","webPort","localPort")
    /** What a deploy writes into the server for later operations; the open editor must not lose them. */
    val storedKeys = keys + listOf("hostKey","adminPin","mdttKey","autoPorts")
    // MRTT's tunnel starts at 46000 here, as it always has on Android (the desktop starts it at 56000).
    private fun defaults(kind: String) = mapOf("peerPort" to if(kind=="csqtt" || kind=="mrtt") 46000 else 56000,
        "wgPort" to if(kind=="freeturn") 51820 else 56001,"rawPort" to 56003,"directPort" to 56002,
        "adminPort" to 56002,"webPort" to 46002,"localPort" to 9000)
    /** The ports a deployed service holds on its VPS, as the installers use them. */
    fun held(s: DeployServer): Set<Int> {
        val used = when(s.kind) {
            "qwdtt" -> listOf("peerPort","wgPort","rawPort","adminPort","directPort")
            "wdttplus" -> listOf("peerPort","wgPort","localPort")
            "mrtt" -> listOf("peerPort","adminPort") + if(s["manualPorts"]=="true") listOf("mrttRawPort") else emptyList()
            "olcrtc" -> emptyList()
            "freeturn" -> listOf("peerPort","wgPort")
            // CSQTT: the tunnel and its panel; wgPort is only the form's unused default here.
            else -> listOf("peerPort","webPort")
        }
        // port(): what the service really listens on, e.g. CSQTT's defaults while a custom value waits for manual mode.
        return used.mapNotNull { key -> runCatching { s.port(key) }.getOrNull() }.toSet()
    }
    fun chooseAuto(server: DeployServer, saved: List<DeployServer>) {
        val host = server["host"].trim().lowercase()
        val taken = saved.filter { it.id != server.id && it["host"].trim().lowercase() == host }.flatMap { held(it) }.toSet()
        // A reinstall keeps the ports the service already has, unless another service took one of them since.
        val current = held(server)
        server["autoPorts"] = "true"
        if(server["installed"]=="true" && current.isNotEmpty() && current.all { it in 1..65535 } && current.none { it in taken }) return
        val base = defaults(server.kind)
        val step = (0 until 100).firstOrNull { step ->
            for(key in keys) server[key] = (base.getValue(key) + step * 10).toString()
            val ports = held(server)
            ports.none { it in taken } && ports.all { it <= 65535 }
        } ?: 0
        for(key in keys) server[key] = (base.getValue(key) + step * 10).toString()
    }
}
