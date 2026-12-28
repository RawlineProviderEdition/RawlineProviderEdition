package app.rawline.mobile.ui.profile

import app.rawline.mobile.utils.ru

import app.rawline.mobile.outbound.types.VkCallHash
import android.os.Bundle
import android.text.InputType
import android.widget.Toast
import androidx.preference.*
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.OutboundFactory
import app.rawline.mobile.outbound.json.*
import app.rawline.mobile.bg.carrier.NativeCarrier
import app.rawline.mobile.bg.carrier.CarrierBridgeCredentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.matsuri.nb4a.ui.SimpleMenuPreference
import app.rawline.mobile.ui.AnchoredTextPreference
import app.rawline.mobile.ui.HashTextPreference
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import app.rawline.mobile.R

/** MasterDnsVPN client keys with a field of their own (the original client_config); empty keeps the engine's default. */
private val MASTERDNS_FIELDS=listOf("RESOLVER_BALANCING_STRATEGY","PACKET_DUPLICATION_COUNT","SETUP_PACKET_DUPLICATION_COUNT",
    "UPLOAD_COMPRESSION_TYPE","DOWNLOAD_COMPRESSION_TYPE","BASE_ENCODE_DATA","MIN_UPLOAD_MTU","MAX_UPLOAD_MTU","MIN_DOWNLOAD_MTU","MAX_DOWNLOAD_MTU")

/** Typed controls edit the exported document, preserving unrecognized members. */
/** The protocols whose TURN can come from guest VK Teams calls instead of an account (MRTT picks it as its provider). */
private val TEAMS_TYPES = listOf("qwdtt","wdttplus","csqtt","freeturn")

class NativeTransportSettingsActivity : ProfileSettingsActivity<Outbound>() {
    override fun createEntity(): Outbound = OutboundFactory.newByType(intent.getStringExtra("qmobileProfileType") ?: proxyEntity?.type ?: "qwdtt")
    private fun cache(path: String) = "native.$path"
    private var document = JsonObject()
    private val fields = linkedMapOf<String, Any>()
    /** olcRTC options the profile did not set: the bridge picks them, so a save leaves them out again. */
    private val absentOptions = mutableSetOf<String>()
    /** The profile's lab account: empty for the first bound one, a slot, or Teams; null where the type has none. */
    private var accountChoice: String? = null
    /** Takes the account whose sign-in screen just closed, if it was bound. */
    private var settleAccount: (() -> Unit)? = null
    /** The binding buttons under the TURN source are open. */
    private var bindingOpen = false

    /** FreeTurn's calls, one per line or comma, as its client reads them. */
    private fun freeturnCalls() = document.string("links").split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
    /** Six fields as CSQTT has; a profile that came with more calls keeps a field for each. */
    private fun freeturnSlots() = maxOf(6, freeturnCalls().size)


    override fun Outbound.init() {
        if(this is app.rawline.mobile.outbound.types.Qwdtt && DataStore.editingId == 0L) {
            app.rawline.mobile.bg.carrier.NativeHashPolicy.applyDefaultSource(this,
                DataStore.configurationStore.getString(app.rawline.mobile.bg.carrier.VkRelayAccount.DEFAULT_SOURCE,"manual"))
        }
        document = exportToJson().copy()
        fields.clear()
        // A choice made in another editor session (cancelled or of another profile) never carries over; the same
        // session's choice comes back after a rotation from the draft that restoreAfterRecreation puts back.
        DataStore.profileCacheStore.remove(cache("account_choice"))
        DataStore.profileCacheStore.remove(cache("account_adding"))
        if(type == "olcrtc") {
            for((key,value) in mapOf("provider" to "jitsi","transport" to "datachannel","room" to "","key" to "","token" to "","channel" to "","dns" to "8.8.8.8:53"))
                if(!document.contains(key)) document[key]=value
            val options=document.obj("options")
            absentOptions.clear()
            for((key,value) in optionDefaults)
                if(!options.contains(key)) { absentOptions+=key;options[key]=value }
            // The bridge's own width: 1920 for QR, 1080 for tile (carriers/olcrtc).
            if("video-w" in absentOptions && options.string("video-codec")!="tile") options["video-w"]=1920
            document["options"]=options
        }
        // A new profile is a Session; an imported one keeps exactly what its link says.
        if(type == "openflux" && document.array("transports").isEmpty()) {
            for((key,value) in mapOf("secret" to "","negotiate" to true))
                if(!document.contains(key)) document[key]=value
        }
        if(type == "openflux" && !document.contains("context")) document["context"]=""
        if(type == "openfluxkey")
            for((key,value) in mapOf("transport" to "boards","doc_url" to "","doc_urls" to JsonArray(),"max_uid" to 0L,"max_token" to "","key_token" to "","e2e_encryption" to false))
                if(!document.contains(key)) document[key]=value
        if(type in dnsTypes) {
            val defaults=linkedMapOf<String,Any>("domain" to "","resolvers" to JsonArray())
            when(type) {
                "dnstt" -> defaults["pubkey"]=""
                "vaydns" -> defaults.putAll(mapOf("pubkey" to "","record_type" to "txt","dnstt_compat" to false,"clientid_size" to 2,"idle_timeout" to "","keepalive" to ""))
                "slipstream" -> defaults.putAll(mapOf("cert" to "","authoritative" to false,"congestion_control" to "bbr","keep_alive_interval" to 400))
                "masterdns","cottendns" -> defaults.putAll(mapOf("mkey" to "","encryption" to 1))
                "soar" -> defaults["pubkey"]=""
            }
            for((key,value) in defaults) if(!document.contains(key)) document[key]=value
            if(type=="masterdns" && !document.contains("options")) document["options"]=JsonObject()
            if(type=="soar") {
                // The advanced Soar settings of an imported profile stay as they came.
                val soar=document.obj("soar")
                for((key,value) in mapOf("discovery" to true,"country" to "IR")) if(!soar.contains(key)) soar[key]=value
                document["soar"]=soar
            }
            if(type=="cottendns") {
                // The other WhiteDNS settings of an imported profile stay as they came.
                val cotten=document.obj("cotten")
                val preset=cotten.string("configPreset").trim().lowercase()
                cotten["configPreset"]=if(preset in app.rawline.mobile.outbound.types.DnsTunnel.COTTEN_PRESETS) preset else "default"
                document["cotten"]=cotten
            }
            if(!app.rawline.mobile.outbound.types.DnsTunnel.keyed(type)) {
                val backend=document.obj("backend")
                for(key in listOf("user","password","pk","method")) if(!backend.contains(key)) backend[key]=""
                document["backend"]=backend
            }
        }
        if (type in listOf("l2tp", "ikev2")) {
            if (!document.contains("server")) document["server"] = ""
            if (!document.contains("server_port")) document["server_port"] = 500
        }
        if(type == "sstp") {
            for((key,value) in mapOf("server" to "","server_port" to 443,"username" to "","password" to "","sni" to "","allow_insecure" to false,"use_server_dns" to false))
                if(!document.contains(key)) document[key]=value
        }
        if(type == "s3bypass") {
            val storage=document.obj("storage")
            for(key in listOf("endpoint","region","bucket","prefix","accessKey","secretKey")) if(!storage.contains(key)) storage[key]=""
            if(!storage.contains("sessionsDir")) storage["sessionsDir"]="sessions"
            document["storage"]=storage
            // The original app's client tuning (its server side uses 20 ms, 300 s and 2 MB).
            val tuning=document.obj("tuning")
            for((key,value) in mapOf("pollIntervalMs" to 100,"writeIntervalMs" to 80,"idleTimeoutSec" to 3600,"maxFileSizeBytes" to 16777216))
                if(!tuning.contains(key)) tuning[key]=value
            document["tuning"]=tuning
        }
        if(type == "aivpn")
            for((key,value) in mapOf("key" to "","mask" to "auto","polymorphic" to false,"adaptive_level" to 0,"dns" to ""))
                if(!document.contains(key)) document[key]=value
        fun write(obj: JsonObject, prefix: String = "") {
            for ((key, value) in obj) {
                if (key == "type") continue
                val path = if (prefix.isEmpty()) key else "$prefix.$key"
                if (value is JsonObject && !(type=="masterdns" && path=="options")) write(value, path)
                else {
                    fields[path] = value
                    DataStore.profileCacheStore.putString(cache(path), when(value) {
                        is JsonArray -> if(key in listOf("hashes","resolvers","doc_urls")) value.strings().joinToString("\n") else value.toCompact()
                        is JsonObject -> value.toCompact()
                        else -> value.toString()
                    })
                }
            }
        }
        write(document)
        if(type=="masterdns") {
            // The carrier upper-cases every key, so a key of any case is the same setting.
            val options=document.obj("options")
            for(key in MASTERDNS_FIELDS) {
                val value=options.keys().firstOrNull { it.uppercase()==key }?.let { options[it] }
                fields["mdns.$key"]=""
                DataStore.profileCacheStore.putString(cache("mdns.$key"),if(value is JsonObject || value is JsonArray) "" else value?.toString().orEmpty())
            }
            val rest=options.copy().also { o -> o.keys().filter { it.uppercase() in MASTERDNS_FIELDS }.forEach(o::remove) }
            DataStore.profileCacheStore.putString(cache("options"),rest.toCompact())
        }
        val order = when(type) {
            "qwdtt" -> listOf("name","server","server_port","mode","password","raw_port","direct_port","diag_key","workers","turn_tcp","custom_turn_ips","obfs","go_dns","device_id")
            "mrtt" -> listOf("name","server","server_port","password","provider","use_server","workers","turn_transport","srtp_mode","custom_turn_ips")
            "csqtt" -> listOf("name","server","server_port","csqtt_version","password","workers","turn_transport","dpi_split","srtp_mode","obfs","fingerprint","client_ids","custom_turn_ips","device_id")
            "wdttplus" -> listOf("name","server","server_port","engine","mode","raw_port","wg_port","local_port","password","workers","tcp_only","turn_sni","rt_masque","rt_masque_server_bootstrap","device_id")
            "openflux" -> listOf("name","secret") + openFluxKinds.map { "transport_$it" } + listOf("context")
            "dnstt" -> listOf("name","domain","pubkey","resolvers") + backendFields
            "vaydns" -> listOf("name","domain","pubkey","resolvers","record_type","dnstt_compat","clientid_size","idle_timeout","keepalive") + backendFields
            "slipstream" -> listOf("name","domain","cert","resolvers","authoritative","congestion_control","keep_alive_interval") + backendFields
            "masterdns","cottendns" -> listOf("name","domain","mkey","encryption","cotten.configPreset","resolvers") + MASTERDNS_FIELDS.map { "mdns.$it" } + "options"
            "soar" -> listOf("name","domain","pubkey","resolvers","soar.discovery","soar.country")
            "sstp" -> listOf("name","server","server_port","username","password","sni","allow_insecure","use_server_dns")
            "l2tp" -> listOf("name", "server", "server_port", "username", "password", "psk")
            "ikev2" -> listOf("name", "server", "server_port", "username", "password", "psk", "local_id", "remote_id", "ca")
            "freeturn" -> listOf("name","server","server_port","provider") + (1..freeturnSlots()).map { "hash_$it" } + listOf("wg_config","tunnel_mode","bond","relay_transport","threads","streams_per_cred",
                "obf_profile","obf_key","obf_timing","client_id","dns_mode","dns_servers","turn_host")
            "openfluxkey" -> listOf("name","transport","doc_url","doc_urls","max_uid","max_token","key_token","e2e_encryption")
            "aivpn" -> listOf("name","key","mask","polymorphic","adaptive_level","dns")
            "s3bypass" -> listOf("name") + listOf("endpoint","region","bucket","prefix","sessionsDir","accessKey","secretKey").map { "storage.$it" } +
                listOf("pollIntervalMs","writeIntervalMs","idleTimeoutSec","maxFileSizeBytes").map { "tuning.$it" }
            else -> listOf("name","provider","transport","room","key","token","channel","dns","device_id") + optionDefaults.keys.map { "options.$it" }
        }
        if(type=="freeturn") {
            // The calls are kept as the client reads them, one per line; each gets a field like the other relays' hashes.
            val calls=freeturnCalls()
            for(i in 1..freeturnSlots()) {
                fields["hash_$i"]=calls.getOrElse(i-1) { "" }
                DataStore.profileCacheStore.putString(cache("hash_$i"),calls.getOrElse(i-1) { "" })
            }
        }
        if(type=="openflux") for(kind in openFluxKinds) {
            val existing=document.array("transports").filterIsInstance<JsonObject>().firstOrNull { it.string("type")==kind }
            // Rarer carriers get a field only when the profile already uses them.
            if(existing==null && kind !in listOf("yandex","mailru","cupsonline")) continue
            val value=existing?.string(if(kind=="direct") "dial" else "url").orEmpty()
            fields["transport_$kind"]=value
            DataStore.profileCacheStore.putString(cache("transport_$kind"),value)
        }
        // write() skips every "type" member; the backend's is a field of its own.
        if(type in dnsTypes && !app.rawline.mobile.outbound.types.DnsTunnel.keyed(type)) {
            val kind=document.obj("backend").string("type").ifEmpty { "socks" }
            fields["backend_type"]=kind
            DataStore.profileCacheStore.putString(cache("backend_type"),kind)
        }
        if(!fields.containsKey("name")) {
            fields["name"]=name
            DataStore.profileCacheStore.putString(cache("name"),name)
        }
        val ordered=order.mapNotNull { path -> fields[path]?.let { path to it } }
        fields.clear()
        fields.putAll(ordered)

    }

    override fun Outbound.serialize() {
        val result = document.copy()
        for ((path, original) in fields) {
            if(path.startsWith("transport_") || path.startsWith("mdns.") || path=="backend_type" || (path.startsWith("hash_") && path != "hash_source")) continue
            val parts = path.split('.')
            var obj = result
            for (part in parts.dropLast(1)) obj = obj.obj(part)
            val key = parts.last()
            val text = DataStore.profileCacheStore.getString(cache(path)) ?: ""
            if(path.startsWith("options.") && text.isBlank()) { obj.remove(key); continue }
            obj[key] = when(original) {
                is Boolean -> text.toBooleanStrict()
                is Number -> if(path=="max_uid" && text.isBlank()) 0L else text.toLong()
                is JsonArray -> if(key in listOf("hashes","resolvers","doc_urls")) JsonArray.of(*text.split(Regex("[,\\s]+" )).filter { it.isNotBlank() }.toTypedArray())
                    else JsonInput.parseValue(text) as? JsonArray ?: error("$key: JSON array required")
                is JsonObject -> if(text.isBlank()) JsonObject() else JsonInput.parseObjectOrNull(text) ?: error("$key: JSON object required")
                else -> text
            }
        }
        if(type=="masterdns") {
            val options=(result["options"] as? JsonObject) ?: JsonObject().also { result["options"]=it }
            for(key in MASTERDNS_FIELDS) {
                options.keys().filter { it.uppercase()==key }.forEach(options::remove)
                val text=DataStore.profileCacheStore.getString(cache("mdns.$key")).orEmpty().trim()
                if(text.isEmpty()) continue
                options[key]=when(text) { "true" -> true; "false" -> false; else -> text.toLongOrNull() ?: throw IllegalArgumentException(ru("MasterDNS: в поле $key нужно число")) }
            }
        }
        // The form edits name, MRTT stores the display name in tag.
        if (type=="mrtt") result["tag"]=result.string("name")
        if(type=="freeturn") result["hash_source"]="manual"
        if(type=="freeturn")
            result["links"]=fields.keys.filter { it.startsWith("hash_") && it != "hash_source" }.map { DataStore.profileCacheStore.getString(cache(it))?.trim().orEmpty() }.filter { it.isNotEmpty() }.joinToString("\n")
        if(type=="olcrtc") {
            val transport=DataStore.profileCacheStore.getString(cache("transport")).orEmpty()
            val options=result.obj("options")
            for(key in optionDefaults.keys) if(!optionVisible(key,transport)) options.remove(key)
            // An option the profile left out stays out while it still holds the bridge's value for it,
            // so a rename does not pin a size; the width default follows the codec (QR 1920, tile 1080).
            for(key in absentOptions) {
                if(!options.contains(key)) continue
                val text=options[key].toString()
                val bridgeValue=if(key=="video-w") (if(options.string("video-codec")=="tile") "1080" else "1920") else optionDefaults[key].toString()
                // Only the bridge's own value for the chosen codec: a width the user set (1080 for QR, 1920 for tile) stays.
                if(text==bridgeValue) options.remove(key)
            }
        }
        if(type=="openflux") {
            val transports=JsonArray()
            fun edited(kind:String)=DataStore.profileCacheStore.getString(cache("transport_$kind"))?.trim().orEmpty()
            val handled=mutableSetOf<String>()
            // The first carrier of a type is the one its field edits; any further ones pass through untouched.
            for(item in document.array("transports").filterIsInstance<JsonObject>()) {
                val kind=item.string("type")
                if(fields.containsKey("transport_$kind") && handled.add(kind)) {
                    val value=edited(kind)
                    if(value.isNotEmpty()) transports.add(item.copy().also { it[if(kind=="direct") "dial" else "url"]=value })
                } else transports.add(item.copy())
            }
            for(kind in openFluxKinds) {
                if(!fields.containsKey("transport_$kind") || kind in handled || edited(kind).isEmpty()) continue
                transports.add(jsonObjectOf("type" to kind,(if(kind=="direct") "dial" else "url") to edited(kind)))
            }
            result["transports"]=transports
            if(result.string("context").isBlank()) result.remove("context")
            if(result.string("secret").isEmpty()) result.remove("secret")
            // Several carriers only work as a Session.
            if(transports.size>1) result["negotiate"]=true
        }
        if(fields.containsKey("backend_type")) {
            val backend=result.obj("backend")
            backend["type"]=DataStore.profileCacheStore.getString(cache("backend_type")) ?: "socks"
            // Keep only what the chosen service uses, so a link shares no stale password or key.
            val used=when(backend.string("type")) { "ssh" -> listOf("user","password","pk"); "shadowsocks" -> listOf("password","method"); else -> listOf("user","password") }
            for(key in listOf("user","password","pk","method")) if(key !in used || backend.string(key).isEmpty()) backend.remove(key)
            result["backend"]=backend
        }
        if(type in dnsTypes) for(key in listOf("cert","idle_timeout","keepalive")) if(result.string(key).isBlank()) result.remove(key)
        // Only what the profile carries: empty fields of the other OpenFlux carriers stay out of the profile and its link.
        if(type=="openfluxkey") {
            for(key in listOf("doc_url","key_token","max_token")) if(result.string(key).isBlank()) result.remove(key)
            if(result.integer("max_uid")==0L) result.remove("max_uid")
            if(result.array("doc_urls").isEmpty()) result.remove("doc_urls")
            if(!result.bool("e2e_encryption")) result.remove("e2e_encryption")
            // Hidden fields of another transport stay in the draft only: the saved profile keeps this transport's.
            when(result.string("transport")) {
                "max" -> { result.remove("doc_url");result.remove("doc_urls") }
                "yandex_multistream" -> { result.remove("doc_url");result.remove("max_token");result.remove("max_uid") }
                else -> { result.remove("doc_urls");result.remove("max_token");result.remove("max_uid") }
            }
        }
        if (type in TEAMS_TYPES && accountChoice!=null) {
            result["prefer_teams"]=accountChoice=="teams"
            result["prefer_max"]=accountChoice==app.rawline.mobile.bg.carrier.AccountLab.ANY_MAX || accountChoice.orEmpty().startsWith("max")
        }
        // Kept in the profile itself, so copies of one server work through different accounts.
        accountChoice?.let { result["turn_source"]=it.ifEmpty { app.rawline.mobile.bg.carrier.AccountLab.FIRST } }
        val candidate = OutboundFactory.newByType(type)
        // A profile may be saved without hashes and get them later; the launch asks for them.
        val checked = if(type in listOf("qwdtt","csqtt","mrtt","wdttplus") && result.array("hashes").isEmpty()) result.copy().also { it["hashes"]=JsonArray.of("0".repeat(16)) } else result
        require(candidate.parseFromJson(checked)) { (candidate as? app.rawline.mobile.outbound.types.OpenFluxKey)?.problem() ?: ru("Проверьте параметры профиля") }
        // The account is the launch's: the check stands in for it.
        if(candidate is app.rawline.mobile.outbound.types.Mrtt) candidate.turnAccount=jsonObjectOf("provider" to candidate.provider,"token" to "validation")
        if(candidate is app.rawline.mobile.outbound.types.Freeturn) candidate.vkToken="validation"
        if (candidate is NativeCarrier) app.rawline.mobile.bg.carrier.CarrierPlan.forValidation(candidate).privateConfig(1080,1081,CarrierBridgeCredentials("validation","validation"))
        require(parseFromJson(result))
    }

    override suspend fun saveAndExit() {
        try { super.saveAndExit() }
        catch (e: IllegalArgumentException) {
            withContext(Dispatchers.Main) { Toast.makeText(this@NativeTransportSettingsActivity, e.message ?: ru("Проверьте параметры профиля"), Toast.LENGTH_LONG).show() }
        }
    }

    override fun PreferenceFragmentCompat.createPreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
        val labels = mutableMapOf("tag" to ru("Название"), "name" to ru("Название"), "server" to ru("Адрес сервера"),
            "server_port" to ru("Порт сервера"), "password" to ru("Пароль"), "hashes" to ru("Хэши VK"),
            "hash_source" to ru("Источник хешей"), "workers" to ru("Воркеры"), "turn_tcp" to ru("Транспорт TURN"), "mode" to ru("Режим"),
            "turn_transport" to ru("Транспорт TURN"), "srtp_mode" to ru("Режим SRTP"), "fingerprint" to ru("TLS-профиль VK"),
            "client_ids" to "Client ID VK", "custom_turn_ips" to ru("Серверы TURN"), "vk_access_token" to "VK access token",
            "direct_port" to ru("Порт Direct"), "diag_key" to ru("Ключ диагностики"), "raw_port" to ru("Порт RAW"), "engine" to ru("Движок"), "csqtt_version" to ru("Версия CSQTT"), "dpi_split" to ru("Дробление TCP/TLS"), "wg_port" to ru("Порт WG"), "local_port" to ru("Локальный порт"), "obfs" to ru("Маскировка"), "go_dns" to "DNS VK",
            "device_id" to ru("Идентификатор устройства"), "vk_anon_path" to ru("Авторизация VK"), "captcha_mode" to ru("Режим капчи"),
            "tcp_only" to "TCP/TLS", "turn_sni" to ru("Внешний SNI"), "rt_masque" to ru("Резерв MASQUE"),
            "secret" to ru("Секрет"), "context" to ru("Контекст"), "codec" to ru("Кодек"),
            "negotiate" to ru("Согласование транспорта"), "transports" to ru("Транспорты (JSON)"),
            "provider" to ru("Сервис"), "transport" to ru("Транспорт"), "room" to ru("Комната / ссылка"),
            "key" to ru("Ключ (64 HEX)"), "token" to ru("Токен сервиса"), "channel" to ru("Канал комнаты"), "dns" to "DNS",
            "vp8-fps" to ru("VP8: кадров/с"), "vp8-batch" to ru("VP8: кадров в пакете"), "fps" to ru("SEI: кадров/с"), "batch" to ru("SEI: кадров в пакете"),
            "frag" to ru("SEI: размер фрагмента"), "ack-ms" to ru("SEI: ожидание ACK, мс"), "video-w" to ru("Видео: ширина"), "video-h" to ru("Видео: высота"),
            "video-fps" to ru("Видео: кадров/с"), "video-qr-size" to ru("QR: размер фрагмента (0 — авто)"), "video-tile-module" to ru("Tile: размер модуля"),
            "video-tile-rs" to ru("Tile: восстановление, %"), "video-codec" to ru("Кодек видео"), "video-qr-recovery" to ru("Восстановление QR"),
            "domain" to ru("Домен туннеля"), "pubkey" to ru("Публичный ключ сервера"), "resolvers" to ru("DNS-резолверы"),
            "record_type" to ru("Тип DNS-записи"), "dnstt_compat" to ru("Совместимость с DNSTT"), "clientid_size" to ru("Размер ClientID, байт"),
            "idle_timeout" to ru("Тайм-аут простоя"), "keepalive" to ru("Интервал keepalive"), "cert" to ru("Сертификат сервера (PEM)"),
            "authoritative" to ru("Резолвер — авторитетный сервер"), "congestion_control" to ru("Управление перегрузкой"),
            "keep_alive_interval" to ru("Keepalive QUIC, мс"), "mkey" to ru("Ключ шифрования"), "encryption" to ru("Шифрование"), "configPreset" to ru("Пресет CottenDNS"),
            "discovery" to ru("Искать рабочие резолверы страны"), "country" to ru("Страна сети"),
            "use_server_dns" to getString(R.string.sstp_use_server_dns),
            "links" to ru("Ссылки на звонки VK"), "wg_config" to ru("Конфигурация WireGuard или AmneziaWG (пусто: свой VPN-профиль в цепочке)"), "tunnel_mode" to ru("Режим"),
            "bond" to ru("Объединять сессии (bond)"), "relay_transport" to ru("Транспорт до TURN"), "threads" to ru("Потоки"), "streams_per_cred" to ru("Потоков на учётку"),
            "obf_profile" to ru("Обфускация"), "obf_key" to ru("Ключ обфускации (64 HEX)"), "obf_timing" to ru("Задержка обфускации, мс"), "client_id" to "Client ID",
            "dns_mode" to ru("DNS клиента"), "dns_servers" to ru("DNS-серверы клиента"), "turn_host" to ru("TURN-сервер (необязательно)"),
            "backend_type" to ru("Сервис на сервере"), "user" to ru("Логин"), "username" to ru("Имя пользователя"), "sni" to "SNI (Server Name)", "allow_insecure" to ru("Разрешить недоверенный сертификат"), "pk" to ru("Приватный ключ SSH"), "method" to ru("Метод шифрования"),
            "endpoint" to ru("Адрес хранилища (endpoint)"), "region" to ru("Регион"), "bucket" to ru("Корзина (bucket)"), "prefix" to ru("Префикс"),
            "sessionsDir" to ru("Каталог сессий"), "accessKey" to "Access Key", "secretKey" to "Secret Key",
            "pollIntervalMs" to ru("Опрос хранилища, мс"), "writeIntervalMs" to ru("Запись в хранилище, мс"),
            "idleTimeoutSec" to ru("Тайм-аут простоя, с"), "maxFileSizeBytes" to ru("Наибольший объект, байт"),
            "doc_url" to ru("Ссылка на документ или доску"), "key_token" to ru("Ключ доступа"), "e2e_encryption" to ru("Сквозное шифрование ключом"),
            "doc_urls" to ru("Ссылки на документы (по одной в строке, минимум две)"), "max_uid" to ru("ID собеседника MAX"), "max_token" to ru("Токен аккаунта MAX"),
            "options" to ru("Другие параметры MasterDNS (JSON)"),
            "RESOLVER_BALANCING_STRATEGY" to ru("Выбор резолверов"), "PACKET_DUPLICATION_COUNT" to ru("Дублирование пакетов (1–10)"),
            "SETUP_PACKET_DUPLICATION_COUNT" to ru("Дублирование пакетов установки потока"), "UPLOAD_COMPRESSION_TYPE" to ru("Сжатие отправки"),
            "DOWNLOAD_COMPRESSION_TYPE" to ru("Сжатие приёма"), "BASE_ENCODE_DATA" to ru("Base-кодирование данных"),
            "MIN_UPLOAD_MTU" to ru("MTU отправки: минимум"), "MAX_UPLOAD_MTU" to ru("MTU отправки: максимум"),
            "MIN_DOWNLOAD_MTU" to ru("MTU приёма: минимум"), "MAX_DOWNLOAD_MTU" to ru("MTU приёма: максимум"),
            "mask" to ru("Маска трафика"), "polymorphic" to ru("Полиморфная маска на основе выбранной"), "adaptive_level" to ru("Уровень адаптации"),
            "use_server" to ru("Аккаунт сервера"), "mtu" to "MTU")
        val choices = mutableMapOf("hash_source" to listOf("manual","auto"),"mode" to listOf("raw","wg"), "obfs" to listOf("audio","video","unified"),
            "vk_anon_path" to listOf("vkcalls","legacy"), "captcha_mode" to listOf("auto","wv","rjs"),
            "provider" to listOf("jitsi","telemost","wbstream","vkcalls","vkteams","mtslink","dion","salutejazz","max","ktalk","bitrix24"),
            "transport" to listOf("datachannel","vp8channel","seichannel","videochannel"),
            "turn_tcp" to listOf("false","true"), "video-codec" to listOf("qrcode","tile"),
            "video-qr-recovery" to listOf("low","medium","high","highest"),
            "backend_type" to listOf("socks","ssh","shadowsocks"), "record_type" to app.rawline.mobile.outbound.types.DnsTunnel.RECORD_TYPES,
            "congestion_control" to listOf("bbr","dcubic"), "encryption" to listOf("0","1","2","3","4","5"),
            "configPreset" to app.rawline.mobile.outbound.types.DnsTunnel.COTTEN_PRESETS,
            "method" to listOf("chacha20-ietf-poly1305","aes-256-gcm","aes-128-gcm"),
            "engine" to listOf("wdttplus","qwdtt"), "csqtt_version" to app.rawline.mobile.outbound.types.Csqtt.VERSIONS,
            "tunnel_mode" to listOf("udp","tcp"), "relay_transport" to listOf("tcp","udp"),
            "obf_profile" to app.rawline.mobile.outbound.types.Freeturn.OBF_PROFILES, "dns_mode" to listOf("auto","plain","doh"))
        if(editingOutbound.type=="freeturn") choices["provider"]=listOf("vk","direct")
        val captions=mutableMapOf("backend_type" to listOf("SOCKS5","SSH","Shadowsocks"),"record_type" to app.rawline.mobile.outbound.types.DnsTunnel.RECORD_TYPES.map { it.uppercase() },
            "congestion_control" to listOf("BBR","DCUBIC"),"encryption" to listOf(ru("Нет"),"XOR","ChaCha20","AES-128-GCM","AES-192-GCM","AES-256-GCM"),"configPreset" to listOf("Default","Speed","Survival","TCP Survival","Master/Storm"),"hash_source" to listOf(ru("Вручную"),ru("Созданные в клиенте")),"mode" to listOf("RAW","WG"),"turn_tcp" to listOf("UDP","TCP"),
            "vk_anon_path" to listOf(ru("Звонок VK"),ru("Капча")),"captcha_mode" to listOf(ru("Автоматически, с переходом в браузер"),ru("Окно браузера"),ru("Автоматически")),
            "provider" to listOf("Jitsi",ru("Телемост"),"WBStream","VK Calls","VK Teams","MTS Link","DION","SaluteJazz","MAX","Kontur Talk","Bitrix24"),"obfs" to listOf(ru("Аудио"),ru("Видео")),
            "engine" to listOf("TARVIS (WDTT Plus)","qWDTT"),"csqtt_version" to listOf("CSQTT 2.5.0","CSQTTR 2.5.3","CSQTT 2.6 (SanityProtocol)","CSQTT 2.1.9"),
            "tunnel_mode" to listOf(ru("UDP: встроенный WireGuard"),ru("TCP: первое звено цепочки")),"relay_transport" to listOf("TCP/TLS","UDP"),
            "dns_mode" to listOf(ru("Автоматически"),"UDP/53","DNS-over-HTTPS"))
        if(editingOutbound.type=="qwdtt") captions["obfs"]=listOf(ru("Аудио"),ru("Видео"),ru("Аудио + видео"))
        if(editingOutbound.type=="freeturn") captions["provider"]=listOf(ru("Через TURN звонка"),ru("Напрямую к серверу"))
        if(editingOutbound.type=="masterdns") {
            choices["RESOLVER_BALANCING_STRATEGY"]=listOf("","1","2","3","4","5","6","7","8")
            captions["RESOLVER_BALANCING_STRATEGY"]=listOf(ru("По умолчанию"),ru("Случайно"),ru("По кругу"),ru("Меньше потерь"),ru("Меньше задержка"),ru("Гибридная оценка"),
                ru("Потери, затем задержка"),ru("Лучшие по потерям, случайно"),ru("Лучшие по потерям, по кругу"))
            for(key in listOf("UPLOAD_COMPRESSION_TYPE","DOWNLOAD_COMPRESSION_TYPE")) {
                choices[key]=listOf("","0","1","2","3"); captions[key]=listOf(ru("По умолчанию"),ru("Нет"),"ZSTD","LZ4","ZLIB")
            }
            choices["BASE_ENCODE_DATA"]=listOf("","true","false"); captions["BASE_ENCODE_DATA"]=listOf(ru("По умолчанию"),ru("Включено"),ru("Выключено"))
        }
        if(editingOutbound.type=="aivpn") {
            choices["mask"]=app.rawline.mobile.outbound.types.Aivpn.MASKS
            captions["mask"]=listOf(ru("Автоматически"))+app.rawline.mobile.outbound.types.Aivpn.MASKS.drop(1)
            choices["adaptive_level"]=listOf("0","1","2","3")
            labels["key"]=ru("Ключ подключения (aivpn://…)")
            labels["dns"]=ru("DNS внутри туннеля (до четырёх IPv4 через запятую; пусто — как в оригинале)")
        }
        if(editingOutbound.type=="openfluxkey") {
            choices["transport"]=app.rawline.mobile.outbound.types.OpenFluxKey.TRANSPORTS
            captions["transport"]=listOf(ru("Яндекс Документы"),ru("Яндекс Волга"),"MAX",ru("Яндекс Доски"),"Mail.ru",ru("МТС Линк"),ru("Телемост"),"Cups.online",ru("Авито"),ru("Яндекс Документы, несколько"))
        }
        if(editingOutbound.type=="mrtt") {
            choices["provider"]=listOf("vk","max","teams")
            captions["provider"]=listOf("VK","MAX",ru("VK Teams (без аккаунта)"))
            choices["turn_transport"]=listOf("udp","tcp")
            captions["turn_transport"]=listOf("UDP","TCP")
            choices["srtp_mode"]=listOf("auto","wrap","dtls")
            captions["srtp_mode"]=listOf(ru("Автоматически"),"WRAP-SRTP","DTLS-SRTP")
            labels["provider"]=ru("Сервис")
        }
        if(editingOutbound.type=="csqtt") {
            choices["hash_source"]=listOf("manual","auto","auto_js")
            captions["hash_source"]=listOf(ru("Вручную"),ru("Созданные в клиенте"),"Auto JS")
            choices["vk_anon_path"]=listOf("vkcalls","legacy","auto_js")
            captions["vk_anon_path"]=listOf(ru("Звонок VK"),ru("Капча"),"Auto JS")
            choices["obfs"]=listOf("unified","audio","video")
            captions["obfs"]=listOf(ru("Аудио + видео"),ru("Аудио"),ru("Видео"))
            choices["turn_transport"]=listOf("udp","tcp_tls")
            captions["turn_transport"]=listOf("UDP","TCP/TLS")
            choices["srtp_mode"]=listOf("auto","wrap","dtls")
            captions["srtp_mode"]=listOf(ru("Автоматически"),"WRAP-SRTP","DTLS-SRTP")
            choices["fingerprint"]=listOf("firefox","chrome","safari","edge","opera")
            choices["dpi_split"]=app.rawline.mobile.outbound.types.Csqtt.DPI_SPLITS
            captions["dpi_split"]=listOf(ru("Выключено"),ru("Лёгкое"),ru("Среднее"),ru("Сильное"))
        }
        val editors=linkedMapOf<String,Preference>()
        val lab=app.rawline.mobile.bg.carrier.AccountLab
        val accountType=editingOutbound.type
        fun cachedServer()=DataStore.profileCacheStore.getString(cache("server")).orEmpty().trim()
        fun cachedPassword()=DataStore.profileCacheStore.getString(cache("password")).orEmpty()
        fun cachedPort()=DataStore.profileCacheStore.getString(cache("server_port"))?.toIntOrNull() ?: 0
        // An unsaved choice in the draft (the screen was recreated) wins over the stored one.
        val draftChoice=DataStore.profileCacheStore.getString(cache("account_choice"))?.takeIf { it.startsWith("slot:") }?.removePrefix("slot:")
        // A CSQTT profile with its own VK token or call hashes uses them unless a choice was made for this very
        // profile, as CarrierPlan and the desktop editor read it: a server-wide or import default does not show here
        // (a Save would otherwise store it for the profile and drop its own access).
        val csqttOwn=accountType=="csqtt" && DataStore.profileCacheStore.getString(cache("hash_source")).orEmpty().let { source ->
            (source=="auto_js" && DataStore.profileCacheStore.getString(cache("vk_access_token")).orEmpty().isNotBlank()) ||
                (source=="manual" && DataStore.profileCacheStore.getString(cache("hashes")).orEmpty().isNotBlank()) }
        if(accountType in listOf("qwdtt","csqtt","wdttplus","freeturn","mrtt")) accountChoice=draftChoice ?: lab.ownOr(lab.own(editingOutbound)) { if(csqttOwn)
            lab.profileChoice(accountType,cachedServer(),cachedPort(),cachedPassword()) else lab.profileAccount(accountType,cachedServer(),cachedPort(),cachedPassword(),
            if(accountType in TEAMS_TYPES) lab.defaultSource(editingOutbound) else "") }
        val addAccounts=listOf(Triple("vk",ru("Привязать аккаунт VK"),R.drawable.ic_mobile_vk),Triple("max",ru("Привязать аккаунт MAX"),R.drawable.ic_mobile_max)).associate { (provider,text,icon) ->
            provider to Preference(requireContext()).apply { key="bind_$provider";isPersistent=false;title=text;setIcon(icon);isVisible=false }
        }
        // The row chooses the source; the arrow at its right end opens the binding buttons under it.
        val accountPick=object: Preference(requireContext()) {
            override fun onBindViewHolder(holder: PreferenceViewHolder) {
                super.onBindViewHolder(holder)
                (holder.findViewById(R.id.turn_source_expand) as? android.widget.ImageView)?.apply {
                    rotation=if(bindingOpen) -90f else 90f
                    contentDescription=if(bindingOpen) ru("Скрыть привязку аккаунтов") else ru("Показать привязку аккаунтов")
                    setOnClickListener {
                        bindingOpen=!bindingOpen
                        animate().rotation(if(bindingOpen) -90f else 90f).setDuration(180).start()
                        contentDescription=if(bindingOpen) ru("Скрыть привязку аккаунтов") else ru("Показать привязку аккаунтов")
                        addAccounts.values.forEach { it.isVisible=bindingOpen }
                    }
                }
            }
        }.apply { key="turn_source_pick";isPersistent=false;setIcon(R.drawable.ic_mobile_people);widgetLayoutResource=R.layout.turn_source_expand;isVisible=accountChoice!=null }
        val mrtt=editingOutbound as? app.rawline.mobile.outbound.types.Mrtt
        /** The services this MRTT profile has the server's own account for (MDTT or pinned HTTPS). */
        val serverServices=if(mrtt?.hasServerBinding()==true) listOf("vk","max").filter { runCatching { mrtt.serverBinding(it) }.isSuccess } else emptyList()
        /**
         * A CSQTT profile's own access, as CarrierPlan reads it: with no lab account named it connects with its own
         * VK token or call hashes (hidden fields of the form, so read from the draft). Null when it has none.
         */
        fun csqttOwnAccess(): String? {
            if(accountType!="csqtt") return null
            val source=DataStore.profileCacheStore.getString(cache("hash_source")).orEmpty()
            val token=DataStore.profileCacheStore.getString(cache("vk_access_token")).orEmpty()
            val hashes=DataStore.profileCacheStore.getString(cache("hashes")).orEmpty()
            return when {
                source=="auto_js" && token.isNotBlank() -> ru("Собственный токен VK профиля")
                source=="manual" && hashes.isNotBlank() -> ru("Собственные хеши VK профиля")
                else -> null
            }
        }
        /** The chosen entry of [accountOptions]. MRTT keeps its service and the server's account in fields of its own. */
        fun currentAccount(): String {
            val choice=accountChoice.orEmpty()
            if(accountType!="mrtt") return choice.takeIf { it=="teams" || it==lab.ANY_MAX || it.startsWith("account") || it.startsWith("max") }.orEmpty()
            val provider=DataStore.profileCacheStore.getString(cache("provider"))
            return when {
                provider=="teams" -> "teams"
                serverServices.isNotEmpty() && DataStore.profileCacheStore.getString(cache("use_server")).toBoolean() -> "server:$provider"
                provider=="max" -> choice.takeIf { it.startsWith("max") } ?: lab.ANY_MAX
                else -> choice.takeIf { it.startsWith("account") }.orEmpty()
            }
        }
        /** The picker's choices: the first bound account, each bound one. */
        fun accountOptions(): List<Pair<String,String>> {
            val vk=lab.linkedVk().isNotEmpty()
            val first="" to (csqttOwnAccess()?.let { ru("$it (по умолчанию)") } ?: if(vk) ru("Первый аккаунт VK (по умолчанию)") else ru("VK Teams без аккаунта (по умолчанию)"))
            // Only for a profile that follows it: the bound accounts are listed anyway.
            val anyMax=if(currentAccount()!=lab.ANY_MAX) emptyList() else listOf(lab.ANY_MAX to
                if(lab.linkedMax().isEmpty()) ru("Первый аккаунт MAX (пока нет: VK Teams)") else ru("Первый аккаунт MAX"))
            return serverServices.map { "server:$it" to ru("Аккаунт сервера")+" (${it.uppercase()})" }+first+anyMax+
                lab.accounts().map { it.id to (if(it.provider=="vk") "VK: "+it.name else it.name) }+("teams" to ru("VK Teams (без аккаунта)"))
        }
        fun refreshAccountPick() {
            if(accountChoice==null) return
            accountPick.title=ru("Источник TURN")
            val choice=currentAccount()
            accountPick.summary=accountOptions().firstOrNull { it.first==choice }?.second ?: ru("Аккаунт отвязан. Выберите другой в профиле")
            addAccounts.values.forEach { it.isVisible=bindingOpen && accountPick.isVisible }
        }
        fun refreshEditors() {
            val source=DataStore.profileCacheStore.getString(cache("hash_source"))
            val automatic = editingOutbound.type in listOf("qwdtt","csqtt","wdttplus") || (editingOutbound.type=="freeturn" && DataStore.profileCacheStore.getString(cache("provider"))=="direct")
            editors["vk_access_token"]?.isVisible=source=="auto_js"
            (editors["vk_access_token"] as? EditTextPreference)?.dialogMessage=ru("Необязательно: если поле пустое, токен берётся из общей привязки VK в разделе «Лаборатория аккаунтов».")
            editors["rt_masque_server_bootstrap"]?.isEnabled=DataStore.profileCacheStore.getString(cache("rt_masque")) == "true"
            editors.filterKeys { it.startsWith("hash_") && it != "hash_source" }.values.forEach { it.isVisible = !automatic }
            editors["raw_port"]?.isEnabled=DataStore.profileCacheStore.getString(cache("mode"))!="wg"
            // A plain WDTT link: qWDTT's mode and RAW port matter only on the qWDTT engine.
            if(editingOutbound.type=="wdttplus") {
                editors["engine"]?.isVisible=document.bool("legacy")
                val qwdttEngine=document.bool("legacy") && DataStore.profileCacheStore.getString(cache("engine"))=="qwdtt"
                editors["mode"]?.isVisible=qwdttEngine;editors["raw_port"]?.isVisible=qwdttEngine
                val legacy = (editingOutbound as app.rawline.mobile.outbound.types.WdttPlus).legacy
                for (i in 5..6) editors["hash_$i"]?.isVisible = !automatic && legacy && qwdttEngine
            }
            // A FreeTurn straight to its server makes no VK call: no account to pick.
            if(editingOutbound.type=="freeturn") accountPick.isVisible=DataStore.profileCacheStore.getString(cache("provider"))!="direct"
            if(editingOutbound.type=="openfluxkey") {
                // Only the fields the engine reads for this carrier, and E2E only where it is applied.
                val carrier=DataStore.profileCacheStore.getString(cache("transport")).orEmpty()
                editors["doc_url"]?.isVisible=carrier!="max" && carrier!="yandex_multistream"
                editors["doc_urls"]?.isVisible=carrier=="yandex_multistream"
                editors["max_uid"]?.isVisible=carrier=="max"
                editors["max_token"]?.isVisible=carrier=="max"
                val supported=app.rawline.mobile.outbound.types.OpenFluxKey.e2eSupported(carrier)
                val hasKey=DataStore.profileCacheStore.getString(cache("key_token")).orEmpty().isNotBlank()
                (editors["e2e_encryption"] as? SwitchPreference)?.apply {
                    if(!supported && isChecked) { isChecked=false;DataStore.profileCacheStore.putString(cache("e2e_encryption"),"false") }
                    // Without a key a switch that is on can still be turned off, never on again: nothing is lowered silently.
                    // The draft value: the change listener runs before the switch shows its new state.
                    val on=DataStore.profileCacheStore.getString(cache("e2e_encryption"))?.toBoolean() ?: isChecked
                    isEnabled=supported && (hasKey || on)
                    summary=when { !supported -> ru("Этот транспорт не поддерживает сквозное шифрование"); !hasKey -> ru("Работает только с ключом доступа"); else -> null }
                }
            }
            if(editingOutbound.type=="mrtt") {
                // Both are chosen in the TURN source.
                editors["provider"]?.isVisible=false
                editors["use_server"]?.isVisible=false
            }
            // With a lab account the call is the account's: the hashes matter only in the hash mode.
            if(editingOutbound.type in listOf("qwdtt","csqtt","wdttplus")) {
                for((key,editor) in editors) if(key.startsWith("hash_") || key in listOf("vk_access_token")) editor.isVisible=false
            }
            refreshAccountPick()
            if(editingOutbound.type in listOf("qwdtt","csqtt","wdttplus")) {
                val count=editors.keys.filter { it.startsWith("hash_") && it != "hash_source" }.map { DataStore.profileCacheStore.getString(cache(it))?.trim().orEmpty() }.filter { it.isNotEmpty() }.distinct().size.coerceAtLeast(1)
                val csqtt=editingOutbound.type=="csqtt"
                val max=if(csqtt) 100 else if(editingOutbound is app.rawline.mobile.outbound.types.WdttPlus) app.rawline.mobile.bg.carrier.NativeHashPolicy.workerLimit(editingOutbound as app.rawline.mobile.outbound.types.WdttPlus)
                    else if(automatic) app.rawline.mobile.outbound.types.Qwdtt.MAX_WORKERS else (count*27).coerceAtMost(app.rawline.mobile.outbound.types.Qwdtt.MAX_WORKERS)
                (editors["workers"] as? ListPreference)?.apply {
                    entries=(if(csqtt) listOf(5)+(10..100 step 10) else (9..max step 9).toList()).map(Int::toString).toTypedArray();entryValues=entries
                    val raw=DataStore.profileCacheStore.getString(cache("workers"))?.toIntOrNull() ?: 9
                    val selected=if(csqtt) app.rawline.mobile.outbound.types.Csqtt.normalizeWorkers(raw) else raw.coerceIn(9,max)/9*9
                    value=selected.toString()
                }
            }
            // Only the CSQTT 2.6 client splits the start of a TCP/TLS stream.
            editors["dpi_split"]?.isVisible=DataStore.profileCacheStore.getString(cache("csqtt_version"))=="2.6.0" && DataStore.profileCacheStore.getString(cache("turn_transport"))=="tcp_tls"
            val backend=DataStore.profileCacheStore.getString(cache("backend_type")) ?: "socks"
            val backendUses=when(backend) { "ssh" -> listOf("user","password","pk"); "shadowsocks" -> listOf("password","method"); else -> listOf("user","password") }
            for(key in listOf("user","password","pk","method")) editors["backend.$key"]?.isVisible=key in backendUses
            val transport=DataStore.profileCacheStore.getString(cache("transport")).orEmpty()
            for((path,preference) in editors) if(path.startsWith("options.")) {
                val key=path.substringAfter('.')
                if(key in listOf("video-codec","video-qr-recovery")) { preference.isVisible=true;preference.isEnabled=transport=="videochannel" }
                else preference.isVisible=optionVisible(key,transport)
            }
            if(editingOutbound.type=="olcrtc") findPreference<Preference>("olcrtc_note")?.summary=
                olcRtcNote(DataStore.profileCacheStore.getString(cache("provider")).orEmpty(),transport)
        }
        for ((path, value) in fields) {
            val key = path.substringAfterLast('.')
            val preference: Preference = when {
                value is Boolean && key!="turn_tcp" -> SwitchPreference(requireContext()).apply {
                    isPersistent = false
                    if(key == "use_server_dns") summary = getString(R.string.sstp_use_server_dns_summary)
                    // With a data store the framework re-reads a non-persistent switch on attach and finds only the default value.
                    isChecked = DataStore.profileCacheStore.getString(cache(path)).toBoolean()
                    setDefaultValue(isChecked)
                    setOnPreferenceChangeListener { _, next -> DataStore.profileCacheStore.putString(cache(path), next.toString()); refreshEditors(); true }
                }
                key=="workers" && editingOutbound.type=="mrtt" -> androidx.preference.SeekBarPreference(requireContext()).apply {
                    isPersistent=false
                    min=1
                    max=app.rawline.mobile.outbound.types.Mrtt.MAX_WORKERS
                    seekBarIncrement=1
                    showSeekBarValue=true
                    val initial=(DataStore.profileCacheStore.getString(cache(path))?.toIntOrNull()
                        ?: app.rawline.mobile.outbound.types.Mrtt.DEFAULT_WORKERS).coerceIn(min,max)
                    setDefaultValue(initial)
                    this.value=initial
                }
                choices.containsKey(key) || key=="workers" -> SimpleMenuPreference(requireContext()).apply {
                    if(key == "hash_source") optionEnabled = { index -> index != 1 || (editingOutbound.type in listOf("qwdtt","csqtt","mrtt","wdttplus","freeturn") && app.rawline.mobile.bg.carrier.AccountLab.hashAccount().linked() && !app.rawline.mobile.bg.carrier.AccountLab.hashAccount().needsRelink()) }
                    entryValues = (choices[key] ?: listOf("9")).toTypedArray()
                    entries = (captions[key] ?: choices[key] ?: listOf("9")).toTypedArray()
                    this.value=DataStore.profileCacheStore.getString(cache(path))
                    summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                }
                else -> (if(path in listOf("go_dns","dns")) AnchoredTextPreference(requireContext())
                    else if(path.startsWith("hash_") && path!="hash_source") HashTextPreference(requireContext())
                    else EditTextPreference(requireContext())).apply {
                    summaryProvider = if (key in listOf("password", "secret", "diag_key", "psk", "max_token") || path.endsWith(".password")) {
                        androidx.preference.Preference.SummaryProvider<EditTextPreference> { pref ->
                            val text = pref.text
                            if (text.isNullOrEmpty()) ru("Не указано") else "••••••••"
                        }
                    } else {
                        EditTextPreference.SimpleSummaryProvider.getInstance()
                    }
                    positiveButtonText=getString(android.R.string.ok)
                    negativeButtonText=getString(android.R.string.cancel)
                    setOnBindEditTextListener {
                        it.inputType = when {
                            value is Number || path.startsWith("mdns.") -> InputType.TYPE_CLASS_NUMBER
                                key in listOf("password","secret","diag_key","psk","max_token") -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                                key == "ca" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                            key in listOf("hashes","cert","pk","links","wg_config") || value is JsonArray || value is JsonObject -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                        }
                    }
                    setOnPreferenceChangeListener { _, next ->
                        val text = next.toString()
                        when {
                            value is Number -> text.toLongOrNull() != null
                            value is JsonArray && key != "hashes" -> JsonInput.parseValue(text) is JsonArray
                            else -> true
                        }
                    }
                }
            }
            preference.key = cache(path)
            preference.title = when {
                path=="transport_direct" -> ru("Сервер (адрес:порт)")
                path.startsWith("hash_") && path != "hash_source" -> ru("Ссылка на звонок VK ") + path.removePrefix("hash_")
                path=="transport_yandex" -> ru("Документ Яндекс")
                path=="transport_mailru" -> ru("Документ Mail.ru")
                path=="transport_cupsonline" -> ru("Документ Cups.online")
                path=="transport_vyandex" -> ru("Документ Яндекс (Volga)")
                path=="transport_boards" -> ru("Доска Яндекс")
                path=="transport_telemost" -> ru("Конференция Телемост")
                path=="transport_avito" -> ru("Комната Авито")
                else -> labels[key] ?: path.removePrefix("options.")
            }
            if(preference is EditTextPreference) preference.dialogTitle = preference.title
            if(path=="options" && value is JsonObject) {
                preference.summaryProvider=null
                preference.summary=ru("Балансировка резолверов, MTU, дублирование и тайм-ауты. Пусто: настройки движка.")
            }
            if(editingOutbound.type=="wdttplus") when(key) {
                "tcp_only" -> preference.summary=ru("Отключить внешний UDP и использовать TCP/TLS")
                "rt_masque" -> preference.summary=ru("Резерв через Cloudflare. При первом включении потребуется регистрация Cloudflare")
                "rt_masque_server_bootstrap" -> { preference.title=ru("Регистрация MASQUE по SSH"); preference.summary=ru("Для первой регистрации использовать сохранённый SSH-доступ к этому серверу") }
            }
            preference.setOnPreferenceChangeListener { _, next ->
                // A full VK call link pasted into a hash field keeps only its hash, as in the original apps.
                val text=if(path.startsWith("hash_") && path!="hash_source") VkCallHash.strip(next.toString()) else next.toString()
                if(key == "hash_source" && text == "auto" && (editingOutbound.type !in listOf("qwdtt","csqtt","mrtt","wdttplus","freeturn") || !app.rawline.mobile.bg.carrier.AccountLab.hashAccount().linked() || app.rawline.mobile.bg.carrier.AccountLab.hashAccount().needsRelink())) return@setOnPreferenceChangeListener false
                val range=optionLimits[path.removePrefix("options.")]
                if(value is Number && text.toLongOrNull()==null) return@setOnPreferenceChangeListener false
                if(path.startsWith("mdns.") && choices[key]==null && text.isNotBlank() && text.toLongOrNull()==null) return@setOnPreferenceChangeListener false
                if(value is JsonObject && text.isNotBlank() && JsonInput.parseObjectOrNull(text)==null) return@setOnPreferenceChangeListener false
                if(range!=null && text.toIntOrNull()?.let { it in range }!=true) return@setOnPreferenceChangeListener false
                if(key in listOf("server_port","raw_port","direct_port") && text.toIntOrNull()?.let { it in 1..65535 }!=true) return@setOnPreferenceChangeListener false
                // An automatic width follows the codec until the user types one: QR 1920, tile 1080.
                if(editingOutbound.type=="olcrtc" && path=="options.video-codec" && "video-w" in absentOptions) {
                    val auto={ codec:String? -> if(codec=="tile") "1080" else "1920" }
                    val width=DataStore.profileCacheStore.getString(cache("options.video-w"))
                    if(width==null || width==auto(DataStore.profileCacheStore.getString(cache(path)))) {
                        DataStore.profileCacheStore.putString(cache("options.video-w"),auto(text))
                        (editors["options.video-w"] as? EditTextPreference)?.text=auto(text)
                    }
                }
                DataStore.profileCacheStore.putString(cache(path),text)
                if(editingOutbound.type=="csqtt") {
                    val linked=when {
                        path=="hash_source" -> "vk_anon_path" to if(text=="auto_js") "auto_js" else "vkcalls"
                        path=="vk_anon_path" && text=="auto_js" -> "hash_source" to "auto_js"
                        path=="vk_anon_path" && DataStore.profileCacheStore.getString(cache("hash_source"))=="auto_js" -> "hash_source" to "manual"
                        else -> null
                    }
                    linked?.let { (key,value) -> DataStore.profileCacheStore.putString(cache(key),value);(editors[key] as? ListPreference)?.value=value }
                }
                if(path.startsWith("hash_") && path!="hash_source") (editors[path] as? HashTextPreference)?.setCheckStatus(null)
                if(path=="provider" && editingOutbound.type=="olcrtc") {
                    val current=DataStore.profileCacheStore.getString(cache("transport"))
                    val transport = when {
                        text in listOf("salutejazz","max","ktalk","bitrix24") -> "datachannel"
                        text in listOf("vkcalls","vkteams","mtslink","dion") || (text=="telemost" && current in listOf("datachannel","seichannel")) ||
                            (text=="wbstream" && current=="datachannel") -> "vp8channel"
                        else -> null
                    }
                    if (transport != null) {
                        DataStore.profileCacheStore.putString(cache("transport"), transport)
                        (editors["transport"] as? ListPreference)?.value = transport
                    }
                }
                refreshEditors()
                if(text!=next.toString()) { (preference as EditTextPreference).text=text;false } else true
            }
            if(path in listOf("go_dns","dns")) (preference as AnchoredTextPreference).onSelect = { anchor ->
                val values=(if(path=="go_dns") listOf("yandex","cloudflare","google","doh-yandex","doh-cloudflare","doh-google","operator")
                    else listOf("8.8.8.8:53","1.1.1.1:53","77.88.8.8:53")).toMutableList()
                val current=DataStore.profileCacheStore.getString(cache(path)).orEmpty()
                if(current.isNotEmpty() && current !in values) values.add(current)
                values.add(ru("Ввести вручную"))
                app.rawline.mobile.ui.MobileSelector.showAt(anchor, values,
                    values.indexOf(DataStore.profileCacheStore.getString(cache(path)))) { index ->
                    if(index==values.lastIndex) onDisplayPreferenceDialog(preference)
                    else if(preference.callChangeListener(values[index])) preference.text=values[index]
                }
            }
            editors[path]=preference
            preferenceScreen.addPreference(preference)
            if(path==(if(accountType=="freeturn") "provider" else if(accountType=="mrtt") "use_server" else "password")) { preferenceScreen.addPreference(accountPick);addAccounts.values.forEach(preferenceScreen::addPreference) }
        }
        fun chooseAccount(picked:String) {
            if(accountType=="mrtt") {
                val server=picked.startsWith("server:")
                DataStore.profileCacheStore.putString(cache("provider"),when {
                    server -> picked.removePrefix("server:")
                    picked=="teams" -> "teams"
                    picked.startsWith("max") || picked==lab.ANY_MAX -> "max"
                    else -> "vk"
                })
                if(serverServices.isNotEmpty()) DataStore.profileCacheStore.putString(cache("use_server"),server.toString())
                (editors["provider"] as? ListPreference)?.value=DataStore.profileCacheStore.getString(cache("provider"))
            }
            // Kept in the draft: it is stored with the final server, port and password only once the profile saves.
            accountChoice=if(accountType=="mrtt" && (picked=="teams" || picked==lab.ANY_MAX || picked.startsWith("server:"))) "" else picked
            // Marks the draft as changed, so leaving asks to save the new choice.
            DataStore.profileCacheStore.putString(cache("account_choice"),"slot:"+accountChoice)
            refreshEditors()
        }
        settleAccount={
            val slot=DataStore.profileCacheStore.getString(cache("account_adding")).orEmpty()
            if(slot.isNotEmpty() && isAdded) {
                DataStore.profileCacheStore.remove(cache("account_adding"))
                // The new account joins the list and is chosen there by hand: a source that was VK Teams is named so.
                if(slot in lab.linkedVk() || slot in lab.linkedMax()) {
                    if(DataStore.profileCacheStore.getString(cache("account_guest"))=="true") chooseAccount("teams") else refreshAccountPick()
                    Toast.makeText(requireContext(),ru("Аккаунт привязан. Чтобы работать через него, выберите его в «Источнике TURN»."),Toast.LENGTH_LONG).show()
                }
            }
        }
        for((provider,row) in addAccounts) row.setOnPreferenceClickListener {
            app.rawline.mobile.ui.AccountLogin.start(requireContext(),provider) { slot,login ->
                // With no account of the service the default works through VK Teams, and binding does not change that.
                val current=currentAccount()
                val follows=if(provider=="max") current==lab.ANY_MAX else current.isEmpty() && csqttOwnAccess()==null
                val stored=if(provider=="max") lab.maxSlots().any(app.rawline.mobile.bg.carrier.MaxAccount::stored) else lab.vkSlots().any { lab.vk(it).stored() }
                DataStore.profileCacheStore.putString(cache("account_guest"),(follows && !stored).toString())
                DataStore.profileCacheStore.putString(cache("account_adding"),slot);startActivity(login)
            }
            true
        }
        accountPick.setOnPreferenceClickListener {
            val options=accountOptions()
            val current=options.indexOfFirst { it.first==currentAccount() }.coerceAtLeast(0)
            app.rawline.mobile.ui.MobileAlertDialogBuilder(requireContext()).setTitle(accountPick.title)
                .setSingleChoiceItems(options.map { it.second }.toTypedArray(),current) { dialog,which ->
                    dialog.dismiss()
                    val picked=options[which].first
                    // The warning of the original app when MAX is chosen.
                    if(picked=="server:max" || picked.startsWith("max")) app.rawline.mobile.ui.MaxLoginActivity.confirmRisk(requireContext()) { chooseAccount(picked) }
                    else chooseAccount(picked)
                }.setNegativeButton(android.R.string.cancel,null).show()
            true
        }
        refreshEditors()
        // The original qWDTT list shows the password's device slots and frees this phone's one.
        val qwdtt=editingOutbound as? app.rawline.mobile.outbound.types.Qwdtt
        if(qwdtt!=null && qwdtt.type=="qwdtt" && DataStore.editingId!=0L) preferenceScreen.addPreference(Preference(requireContext()).apply {
            title=ru("Устройства на сервере");summary=ru("Сколько устройств привязано к паролю");isPersistent=false
            setOnPreferenceClickListener {
                summary=ru("Проверка…")
                lifecycleScope.launch {
                    val status=withContext(Dispatchers.IO) { app.rawline.mobile.deploy.QwdttProfileApi.status(qwdtt) }
                    if(status==null) { summary=ru("Сервер не сообщает об устройствах для этого пароля");return@launch }
                    summary=ru("Привязано ${status.boundDevices} из ${status.maxDevices}, активно ${status.activeDevices}")+
                        if(status.currentBound) ru(". Это устройство привязано") else ru(". Это устройство не привязано")
                    if(!status.currentBound) return@launch
                    val ui = app.rawline.mobile.ui.ServerUi(requireContext())
                    val content = ui.column(20)
                    val dialog = app.rawline.mobile.ui.MobileAlertDialogBuilder(requireContext())
                        .setTitle(ru("Устройства на сервере")).setView(content)
                        .setNegativeButton(android.R.string.cancel, null).create()
                    content.addView(ui.text(ru("Привязано ${status.boundDevices} из ${status.maxDevices}, активно ${status.activeDevices}"), 14f))
                    content.addView(ui.deviceRow("", ru("Это устройство")) {
                            dialog.dismiss()
                            lifecycleScope.launch {
                                val ok=withContext(Dispatchers.IO) { app.rawline.mobile.deploy.QwdttProfileApi.unbind(qwdtt) }
                                Toast.makeText(requireContext(),if(ok) ru("Устройство отвязано") else ru("Не удалось отвязать устройство"),Toast.LENGTH_SHORT).show()
                                if(ok) summary=ru("Это устройство отвязано")
                            }
                    })
                    dialog.show()
                }
                true
            }
        })
        if(editingOutbound.type in dnsTypes) preferenceScreen.addPreference(Preference(requireContext()).apply {
            summary=(if(editingOutbound.type=="slipstream" || app.rawline.mobile.outbound.types.DnsTunnel.keyed(editingOutbound.type)) ru("Резолверы: по одному в строке, IP или IP:порт (UDP).")
                else ru("Резолверы: по одному в строке — IP или IP:порт (UDP), https://… (DoH), tls://… (DoT)."))+
                ru(" Без резолверов используются DNS-серверы текущей сети.")+
                if(app.rawline.mobile.outbound.types.DnsTunnel.keyed(editingOutbound.type)) "" else ru(" Через туннель передаётся только TCP, DNS-запросы идут по TCP.")
            isSelectable=false
        })
        if(app.rawline.mobile.scan.ScanProfiles.isDnsTunnelBase(editingOutbound)) {
            preferenceScreen.addPreference(Preference(requireContext()).apply {
                key=app.rawline.mobile.ui.scan.ScannerUi.KEY_FIND_RESOLVERS
                isPersistent=false
                setIcon(R.drawable.ic_baseline_manage_search_24)
                title=getString(R.string.scan_resolver_title)
            })
            app.rawline.mobile.ui.scan.ScannerUi.bindFindResolvers(this@NativeTransportSettingsActivity,this)
        }
        if(editingOutbound.type=="s3bypass") preferenceScreen.addPreference(Preference(requireContext()).apply {
            summary=ru("Доступ к корзине S3 и префикс выдаёт сервер S3 Bypass. Параметры опроса и записи совпадают с оригинальным клиентом.")
            isSelectable=false
        })
        if(editingOutbound.type=="olcrtc") preferenceScreen.addPreference(Preference(requireContext()).apply {
            key="olcrtc_note"
            summary=olcRtcNote(DataStore.profileCacheStore.getString(cache("provider")).orEmpty(),
                DataStore.profileCacheStore.getString(cache("transport")).orEmpty())
            isSelectable=false
        })
    }

    /** Back from the resolver search with "Use as resolvers": the best addresses go to the resolvers field. */
    override fun onResume() {
        super.onResume()
        settleAccount?.invoke()
        val list=app.rawline.mobile.ui.scan.ScannerUi.takeResolverList(DataStore.editingId)
        if(list<0) return
        lifecycleScope.launch {
            val best=withContext(Dispatchers.IO) { app.rawline.mobile.ui.scan.ScannerUi.bestResolvers(list) }
            val screen=supportFragmentManager.findFragmentById(R.id.settings) as? PreferenceFragmentCompat ?: return@launch
            if(best.isNotEmpty()) screen.findPreference<EditTextPreference>(cache("resolvers"))?.text=best.joinToString("\n")
        }
    }

    private val dnsTypes=app.rawline.mobile.outbound.types.DnsTunnel.TYPES
    private val backendFields=listOf("backend_type","backend.user","backend.password","backend.pk","backend.method")
    /** OpenFlux carriers in the order the original apps list them. */
    private val openFluxKinds=listOf("yandex","vyandex","boards","mailru","cupsonline","avito","telemost","direct")
    private val optionDefaults=linkedMapOf<String,Any>("vp8-fps" to 60,"vp8-batch" to 64,"fps" to 30,"batch" to 64,"frag" to 900,"ack-ms" to 2000,
        "video-w" to 1080,"video-h" to 1080,"video-fps" to 30,"video-qr-size" to 0,"video-tile-module" to 4,"video-tile-rs" to 0,"video-codec" to "qrcode","video-qr-recovery" to "low")
    private val optionLimits=mapOf("vp8-fps" to 1..120,"vp8-batch" to 1..64,"fps" to 1..120,"batch" to 1..64,"frag" to 1..65535,"ack-ms" to 1..60000,
        "video-w" to 1..4096,"video-h" to 1..4096,"video-fps" to 1..120,"video-qr-size" to 0..65535,"video-tile-module" to 1..270,"video-tile-rs" to 0..200)
    /** What the chosen service and channel carry, as OlcRtc.isTcpOnlyBridge decides it. */
    private fun olcRtcNote(provider:String,transport:String)=
        (if(app.rawline.mobile.outbound.types.OlcRtc.tcpOnly(provider,transport)) ru("Через этот канал передаётся только TCP.") else ru("Канал передаёт TCP и UDP."))+
            ru(" Параметры транспорта должны совпадать с сервером.")
    private fun optionVisible(key:String,transport:String)=when(transport) {
        "videochannel" -> key.startsWith("video-")
        "vp8channel" -> key.startsWith("vp8-")
        "seichannel" -> !key.contains('-') || key=="ack-ms"
        else -> false
    }
}
