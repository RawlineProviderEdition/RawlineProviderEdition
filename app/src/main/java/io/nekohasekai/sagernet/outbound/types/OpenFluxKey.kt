package app.rawline.mobile.outbound.types
import app.rawline.mobile.outbound.*
import app.rawline.mobile.outbound.json.*
import app.rawline.mobile.outbound.link.*
import app.rawline.mobile.bg.carrier.*

/**
 * A profile of the wlruscfd/openflux-server fork: the openflux://import?data=<base64url JSON> link its control plane
 * issues (controlplane/internal/api/deeplink.go), read as openflux-app's ProfileDeepLink reads it. The fork's exit
 * nodes frame traffic their own way, so it runs through the fork's own client (carriers/openfluxkey), not OpenFlux's.
 */
class OpenFluxKey:Outbound("openfluxkey"),NativeCarrier {
    override val carrierKind get()=CarrierKind.OPENFLUXKEY
    private var data=JsonObject()
    override fun displayType()="OpenFlux Key"
    override fun displayAddress()=runCatching { LinkParser.parse(docUrls().firstOrNull().orEmpty()).host }.getOrDefault("")
    val transport get()=data.string("transport")

    companion object {
        const val PREFIX="openflux://import"
        /** The bridge's transports (bridge/mobile.go buildTransport), "script" aside: it needs the fork's script packages. */
        val TRANSPORTS=listOf("yandex","volga","max","boards","mailru","mts","telemost","cupsonline","avito","yandex_multistream")
        /** openflux-app turns end-to-end encryption off for these: their carriers cannot hold it. */
        private val NO_E2E=listOf("mailru","boards","telemost","cupsonline","avito")
        fun e2eSupported(transport:String)=transport !in NO_E2E
        private val KEYS=listOf("transport","doc_url","doc_urls","key_token","control_url","e2e_encryption","max_token","max_uid","mtu")
    }

    /** The links the engine reads (bridge/mobile.go buildTransport): Multistream doc_urls only, other carriers doc_url only, MAX none. */
    private fun docUrls()=when(data.string("transport")) {
        "max" -> emptyList()
        "yandex_multistream" -> data.array("doc_urls").strings().map { it.trim() }
        else -> listOf(data.string("doc_url").trim())
    }.filter { it.isNotBlank() }

    override fun parseFromJson(obj:JsonObject):Boolean {
        if(obj.string("type")!="openfluxkey") return false
        data=JsonObject()
        for(key in KEYS) if(obj.contains(key)) data[key]=obj[key]!!
        name=obj.string("name").ifEmpty { obj.string("tag") }
        // "mtu":"1400" from another exporter: the bridge decodes numbers and switches typed.
        app.rawline.mobile.outbound.json.TypedFields.normalize(data,listOf("mtu","max_uid"),listOf("e2e_encryption"))
        data["transport"]=data.string("transport").lowercase().ifEmpty { "yandex" }
        val transport=data.string("transport")
        if(transport in NO_E2E) data.remove("e2e_encryption")
        // One link in the list of a single-document carrier is its document, as the engine reads doc_url only.
        if(transport!="yandex_multistream" && transport!="max" && data.string("doc_url").isBlank() && data.array("doc_urls").size==1)
            data["doc_url"]=data.array("doc_urls").strings().first().trim()
        // Only the fields of this transport stay, on import, save and export alike: a link never carries a MAX token,
        // or a document of a transport the profile no longer uses.
        if(transport=="max") { data.remove("doc_url");data.remove("doc_urls") }
        else {
            data.remove("max_token");data.remove("max_uid")
            data.remove(if(transport=="yandex_multistream") "doc_url" else "doc_urls")
        }
        // The MAX user id is a 64-bit number (Json.int keeps only Int); links may write it as a string.
        if(data.contains("max_uid")) data["max_uid"]=(data["max_uid"] as? String)?.trim()?.toLongOrNull() ?: data.integer("max_uid")
        server=displayAddress();serverPort=443
        return valid()
    }

    private fun valid()=problem()==null

    /** Why the engine would refuse the profile, as the desktop's Validate says it; null when it starts. */
    fun problem():String? {
        val transport=data.string("transport")
        if(transport !in TRANSPORTS) return "OpenFlux Key: неизвестный транспорт"
        app.rawline.mobile.outbound.json.TypedFields.firstInvalid(data,listOf("mtu","max_uid"),listOf("e2e_encryption"))?.let {
            return if(it=="mtu") "OpenFlux Key: MTU должен быть целым числом" else "OpenFlux Key: неверное значение поля $it"
        }
        // The engine wraps the carrier in E2E only with the key's token: a switch that does nothing must not look on.
        if(data.bool("e2e_encryption") && data.string("key_token").isBlank())
            return "OpenFlux Key: сквозному шифрованию нужен токен ключа (key_token). Выключите его или импортируйте ключ заново"
        if(transport=="max")
            return if(data.string("max_token").isNotBlank() && data.integer("max_uid")!=0L) null else "OpenFlux Key: для MAX нужны токен и ID"
        val docs=docUrls()
        if(transport=="yandex_multistream" && docs.size<2) return "OpenFlux Key: для нескольких Яндекс Документов нужны минимум две ссылки"
        if(docs.isEmpty()) return "OpenFlux Key: укажите ссылку на документ или доску"
        return if(docs.all { address ->
            runCatching { LinkParser.parse(address) }.getOrNull()?.let { it.isValid && it.scheme=="https" && it.host.isNotEmpty() }==true
        }) null else "OpenFlux Key: ссылка на документ вида https://…"
    }

    override fun parseFromLink(link:String):Boolean {
        val text=link.trim()
        if(!text.startsWith(PREFIX,ignoreCase=true) || text.length>65536) return false
        val query=text.substringBefore('#').substringAfter('?',"")
        val encoded=query.split('&').firstOrNull { it.startsWith("data=") }?.substringAfter('=') ?: return false
        val body=OpenFlux.normalizeBody(LinkCodec.decodeFully(encoded))
        val json=Base64Strict.decode(body,true) ?: return false
        val obj=runCatching { JsonInput.parseObject(String(json,Charsets.UTF_8)) }.getOrNull() ?: return false
        obj["type"]="openfluxkey"
        return parseFromJson(obj)
    }

    override fun exportToJson()=data.copy().also { it["type"]=type;if(name.isNotEmpty()) it["name"]=name }
    override fun exportIdentity()=data.copy().also { it["type"]=type }

    /** The link the fork's control plane and app write: the same fields, base64url without padding. */
    override fun exportToLink():String {
        val payload=jsonObjectOf("name" to name,"mode" to "key")
        for(key in listOf("control_url","key_token","doc_url","doc_urls","transport","e2e_encryption","max_token","max_uid","mtu"))
            if(data.contains(key)) payload[key]=data[key]!!
        return "$PREFIX?data="+Base64Strict.encode(payload.toCompact().toByteArray(Charsets.UTF_8),urlSafe=true,padding=false)
    }

    override fun build(ctx:BuildContext)=BuildResult(JsonObject(),"OpenFlux Key requires a prepared native transport bridge")
    override fun privateConfig(port:Int,udpPort:Int,credentials:CarrierBridgeCredentials)=data.copy().also {
        require(valid())
        it["socks"]="127.0.0.1:$port";it["socks_user"]=credentials.username;it["socks_pass"]=credentials.password
    }
}
