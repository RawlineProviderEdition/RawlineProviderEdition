package app.rawline.mobile.outbound.types

import app.rawline.mobile.outbound.*
import app.rawline.mobile.outbound.json.*
import app.rawline.mobile.outbound.link.*
import app.rawline.mobile.bg.carrier.CarrierKind
import app.rawline.mobile.bg.carrier.CarrierBridgeCredentials
import app.rawline.mobile.bg.carrier.mrttSessionKey
import java.util.UUID

/** Desktop qwdtt.cpp configuration, without persisted runtime ports or bridge secrets. */
open class Qwdtt : Outbound("qwdtt"), app.rawline.mobile.bg.carrier.NativeCarrier {
    companion object {
        const val MAX_HASHES = 6
        const val MAX_WORKERS = MAX_HASHES * 27
    }
    override val carrierKind get() = CarrierKind.QWDTT
    internal val hashSlots: Int get() = if (carrierKind == CarrierKind.WDTTPLUS) 4 else MAX_HASHES
    init { serverPort=56000 }
    var password=""
    var hashes:List<String> = emptyList()
    // The original app starts in WG mode with TURN over TCP.
    var mode="wg"
    var hashSource="manual"
    var hashSourceChosen=false
    // Set when the user edits the hash slots: a subscription refresh then keeps them all.
    var manualHashesOverride=false
    var rawPort=56003
    var directPort=56002
    var diagKey=""
    var customTurnIps=""
    internal var rawPortProvided=false
        private set
    internal var directPortProvided=false
        private set
    internal var customTurnIpsProvided=false
        private set
    var workers=9
    var turnTcp=true
    var obfs="audio"
    var goDns="yandex"
    var vkAnonPath="vkcalls"
    var captchaMode="auto"
    var deviceId=UUID.randomUUID().toString()
    var deviceIdProvided=false
    /** The lab account's TURN for one launch (AccountLab.turnAccount): never stored, exported or shared. */
    var teams=false
    var preferTeams = defaultTeams("qwdtt")
    /** The first MAX account of the lab, when the profile has no choice of its own. */
    var preferMax = defaultMax("qwdtt")
    /** Where this profile takes its TURN, once chosen in it (AccountLab.own): copies of one server so work through different accounts. */
    var turnSource = ""
    protected fun defaultMax(kind: String): Boolean = runCatching { app.rawline.mobile.outbound.RelayImportDefaults.max(kind) }.getOrDefault(false)
    protected fun defaultTeams(kind: String): Boolean = runCatching {
        if (kind == "mrtt") app.rawline.mobile.outbound.RelayImportDefaults.text("mrtt", "provider") == "teams"
        else app.rawline.mobile.outbound.RelayImportDefaults.flag(kind, "prefer_teams")
    }.getOrDefault(false)
    var turnAccount: JsonObject?=null
    /** Imported from a plain wdtt://host:dtls:wg:local:pass link: shown as WDTT and shared in that form. */
    var wdttLink=false
    var wdttWgPort=56001
    var wdttLocalPort=9000
    /** The VK calls this profile joins; null with automatic hashes, which come from the account per launch. */
    internal fun vkCallKey()=hashes.sorted().takeIf { hashSource!="auto" && hashSource!="auto_js" && it.isNotEmpty() }
    internal fun probeSessionKey() =
        if (carrierKind == CarrierKind.MRTT) mrttSessionKey(server, password, deviceId)
        else listOf(type, server,
            (if (carrierKind == CarrierKind.QWDTT && mode == "raw") rawPort else serverPort).toString(),
            if (carrierKind == CarrierKind.CSQTT) password else deviceId)
    override fun displayType()=(if(wdttLink) "WDTT" else "qWDTT")+if(mode == "wg") " (WG)" else " (RAW)"
    override fun parseFromJson(source:JsonObject):Boolean {
        // CSQTT, MRTT and TARVIS fill in their own defaults before they come through here as "qwdtt".
        val obj=if(this::class==Qwdtt::class) app.rawline.mobile.outbound.RelayImportDefaults.apply("qwdtt",source) else source
        if(obj.string("type") !in listOf("qwdtt","wdtt")) return false
        super.parseFromJson(obj)
        preferTeams = obj.bool("prefer_teams")
        preferMax = app.rawline.mobile.outbound.RelayImportDefaults.wantsMax(obj)
        turnSource = obj.string("turn_source")
        hashSource = if(obj.string("hash_source") == "auto") "auto" else "manual"
        hashSourceChosen = obj.contains("hash_source")
        manualHashesOverride = obj.bool("manual_hashes_override")
        if(obj.contains("peer")) {
            val peer=LinkParser.parse("udp://"+obj.string("peer"))
            if(!peer.isValid || peer.host.isEmpty()) return false
            server=peer.host; serverPort=peer.port(56000)
        }
        if(obj.contains("name")) name=obj.string("name")
        password=if(obj.contains("password")) obj.string("password") else obj.string("pass")
        val h=if(obj.contains("hashes")) "hashes" else "vkHashes"
        val items=if(obj.isArray(h)) obj.array(h).strings() else listOf(obj.string(h))
        hashes=items.flatMap { it.split(Regex("[,\\s]+")) }.map(VkCallHash::strip).filter { it.isNotBlank() }.distinct().take(MAX_HASHES)
        mode=when(val m=obj.string("mode").lowercase().ifEmpty { runCatching { app.rawline.mobile.database.DataStore.relayDefaultQwdttMode }.getOrDefault("wg") }) {
            "raw","rawtun" -> "raw"; "","wg","vpn","socks" -> "wg"; else -> m }
        val rawKey=listOf("raw_port", "rawPort", "raw").firstOrNull(obj::isNumber)
        rawPortProvided=rawKey != null
        rawPort=rawKey?.let(obj::int) ?: 56003
        val directKey=listOf("direct_port", "directPort", "direct").firstOrNull(obj::isNumber)
        directPortProvided=directKey != null
        directPort=directKey?.let(obj::int) ?: 56002
        diagKey=obj.string("diag_key").ifEmpty { obj.string("diagKey").ifEmpty { obj.string("dk") } }.trim()
        if(diagKey.isNotEmpty() && Base64Strict.decode(diagKey.trimEnd('='),true)?.size!=32) return false
        customTurnIpsProvided=obj.isString("custom_turn_ips")
        customTurnIps=obj.string("custom_turn_ips").trim()
        workers=if(obj.contains("workers")) obj.int("workers") else if(obj.contains("workersPerHash")) obj.int("workersPerHash") else 9
        workers=workers.coerceIn(9,(if(hashSource == "auto") MAX_HASHES else hashes.size.coerceIn(1,MAX_HASHES))*27)/9*9
        turnTcp=if(obj.contains("turn_tcp")) obj.bool("turn_tcp") else true
        if(carrierKind==CarrierKind.QWDTT && obj.contains("turn_transport")) {
            turnTcp=when(obj.string("turn_transport").trim().lowercase()) { "tcp","tls" -> true;"udp" -> false;else -> return false }
        }
        obfs=obj.string("obfs").ifEmpty { "audio" }
        goDns=obj.string("go_dns").ifEmpty { "yandex" }
        vkAnonPath=obj.string("vk_anon_path").ifEmpty { "vkcalls" }
        captchaMode=obj.string("captcha_mode").ifEmpty { "auto" }
        deviceIdProvided=obj.string("device_id").isNotEmpty()
        if(deviceIdProvided) deviceId=obj.string("device_id")
        wdttLink=obj.bool("legacy")
        wdttWgPort=if(obj.contains("wg_port")) obj.int("wg_port") else 56001
        wdttLocalPort=if(obj.contains("local_port")) obj.int("local_port") else 9000
        if(wdttWgPort !in 1..65535 || wdttLocalPort !in 1..65535) return false
        return server.isNotEmpty() && serverPort in 1..65535 && rawPort in 1..65535 && directPort in 1..65535 && mode in listOf("raw","wg")
    }
    override fun parseFromLink(link:String):Boolean = readQwdttLink(link).also {
        if (it) { preferTeams = defaultTeams("qwdtt"); preferMax = defaultMax("qwdtt") }
    }
    private fun readQwdttLink(link:String):Boolean {
        if(link.startsWith("wdtt://",true)) {
            val value=link.substring(7);val parts=value.substringBefore('#').split(':')
            if(parts.size !in 5..6) return false
            val port=parts[1].toIntOrNull() ?: return false
            val wg=parts[2].toIntOrNull()?.takeIf { it in 1..65535 } ?: return false
            val local=parts[3].toIntOrNull()?.takeIf { it in 1..65535 } ?: return false
            return parseFromJson(jsonObjectOf("type" to "qwdtt","legacy" to true,"wg_port" to wg,"local_port" to local,"peer" to Hosts.displayAddress(parts[0],port),
                "password" to LinkCodec.decodeFully(parts[4]),"hashes" to if(parts.size==6) LinkCodec.decodeFully(parts[5]) else "",
                "tag" to if(value.contains('#')) LinkCodec.decodeFully(value.substringAfter('#')) else ""))
        }
        val url=LinkParser.parse(link.replaceFirst("qwdtt:config","qwdtt://config"))
        if(!url.isValid || url.host!="config" || url.scheme!="qwdtt") return false
        val q=url.query
        if(!q.has("peer")) return false
        val obj=jsonObjectOf("type" to "qwdtt")
        for(key in listOf("peer","name","pass","password","hashes","hash_source","mode","obfs","go_dns","device_id","vk_anon_path","captcha_mode","dk","diag_key","custom_turn_ips","turn_transport"))
            if(q.has(key)) obj[key]=q.valueFormDecoded(key)
        for(key in listOf("raw_port","raw","direct_port","direct","workers")) if(q.has(key)) obj[key]=q.value(key).toIntOrNull() ?: return false
        if(q.has("turn_tcp")) obj["turn_tcp"]=q.value(key="turn_tcp") in listOf("1","true")
        if(!q.has("name")) obj["name"]=url.fragment ?: ""
        if(q.has("dtls_port") || q.has("server_port")) {
            val peer=LinkParser.parse("udp://"+obj.string("peer"))
            val port=q.value(if(q.has("dtls_port")) "dtls_port" else "server_port").toIntOrNull() ?: return false
            if(!peer.isValid || port !in 1..65535) return false
            obj["peer"]=Hosts.displayAddress(peer.host,port)
        }
        return parseFromJson(obj)
    }
    override fun exportToJson()=jsonObjectOf("type" to type,"tag" to name,"server" to server,"server_port" to serverPort,
        "hash_source" to hashSource,"password" to password,"hashes" to JsonArray.of(*hashes.toTypedArray()),"mode" to mode,"raw_port" to rawPort,
        "workers" to workers,"turn_tcp" to turnTcp,"obfs" to obfs,"go_dns" to goDns,"device_id" to deviceId,
        "direct_port" to directPort,"diag_key" to diagKey,"custom_turn_ips" to customTurnIps,
        "vk_anon_path" to vkAnonPath,"captcha_mode" to captchaMode).also {
            if (preferTeams && type in listOf("qwdtt","wdttplus","csqtt")) it["prefer_teams"]=true
            if (preferMax && type in listOf("qwdtt","wdttplus","csqtt")) it["prefer_max"]=true
            if (turnSource.isNotEmpty()) it["turn_source"]=turnSource
            if(manualHashesOverride) it["manual_hashes_override"]=true
            if(wdttLink) { it["legacy"]=true;it["wg_port"]=wdttWgPort;it["local_port"]=wdttLocalPort }
        }
    override fun exportIdentity()=exportToJson().also { it.remove("prefer_teams");it.remove("prefer_max");it.remove("turn_source");it.remove("tag");it.remove("device_id");it.remove("hash_source");it.remove("manual_hashes_override") }
    /** This phone's own id stays here; a profile not saved yet has a random one, which is nobody's. */
    override fun sharesDeviceId()=type=="qwdtt" && deviceIdProvided &&
        deviceId!=runCatching { app.rawline.mobile.bg.carrier.NativeHashPolicy.ownDeviceId() }.getOrNull()
    override fun exportToLink():String {
        if(wdttLink) return "wdtt://$server:$serverPort:$wdttWgPort:$wdttLocalPort:"+LinkCodec.percentEncodeAll(password)+":"+hashes.joinToString(",")+
            if(name.isNotBlank()) "#"+LinkCodec.percentEncodeAll(name) else ""
        val url=LinkBuilder("qwdtt");url.host="config";url.plusAsEscape=true
        url.addQueryItem("peer",Hosts.displayAddress(server,serverPort))
        url.addQueryItem("pass",password);url.addQueryItem("hashes",hashes.joinToString(","))
        for((key,value) in exportToJson()) if(key in listOf("mode","raw_port","workers","obfs","go_dns","vk_anon_path","captcha_mode")) url.addQueryItem(key,value.toString())
        if(sharesDeviceId()) url.addQueryItem("device_id",deviceId)
        url.addQueryItem("turn_tcp",if(turnTcp) "1" else "0");url.addQueryItem("name",name)
        url.addQueryItem("direct",directPort.toString())
        if(diagKey.isNotEmpty()) url.addQueryItem("dk",diagKey)
        if(customTurnIps.isNotEmpty()) url.addQueryItem("custom_turn_ips",customTurnIps)
        return url.build()
    }
    override fun build(ctx:BuildContext)=BuildResult(JsonObject(),"qWDTT requires a prepared native transport bridge")
    override fun privateConfig(port:Int, udpPort:Int, credentials:CarrierBridgeCredentials):JsonObject {
        require(server.isNotBlank() && serverPort in 1..65535 && rawPort in 1..65535)
        require(password.isNotEmpty() && password.none { it=='|' || it=='\n' || it=='\r' })
        require(deviceId.isNotEmpty() && deviceId.none { it=='|' || it=='\n' || it=='\r' })
        val account=turnAccount
        require(teams || account!=null || hashSource == "auto" || hashes.isNotEmpty()) { "Добавьте хеши VK в профиль или выберите автоматический источник" }
        require((teams || account!=null || hashSource == "auto" || hashes.size in 1..MAX_HASHES) && workers in 1..MAX_WORKERS)
        require(mode in listOf("raw","wg") && obfs in listOf("audio","video","unified"))
        require(vkAnonPath in listOf("vkcalls","legacy") && captchaMode in listOf("auto","wv","rjs"))
        return exportToJson().also {
            it.remove("turn_source")
            it["peer"]=Hosts.displayAddress(server,if(mode=="raw") rawPort else serverPort)
            it["listen"]=Hosts.displayAddress("127.0.0.1",udpPort)
            it["socks"]=Hosts.displayAddress("127.0.0.1",port)
            it["socks_user"]=credentials.username;it["socks_pass"]=credentials.password
            it["diag_ports"]="dtls=$serverPort,raw=$rawPort,direct=$directPort"
            it["network_dns"]=JsonArray.of(*DnsTunnel.systemResolvers().toTypedArray())
            // The account's own calls give TURN; the bridge names one worker group per nine workers.
            if(teams) { it["vk_auth"]="teams";it["hashes"]=JsonArray() }
            else if(account!=null) { it["turn_account"]=account;it["hashes"]=JsonArray();it["hash_source"]="manual" }
        }
    }
}
