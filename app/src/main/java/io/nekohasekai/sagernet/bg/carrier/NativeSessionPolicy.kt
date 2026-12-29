package app.rawline.mobile.bg.carrier

import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.link.LinkParser

internal fun mrttSessionKey(host: String, password: String, deviceId: String) =
    listOf("mrtt", host.lowercase(), password, deviceId)

internal object NativeSessionPolicy {
    // The CSQTT wrapper waits for Rust's VK creator/bot leave operations before it exits.
    fun shutdownGraceMs(kind: CarrierKind) = when(kind) { CarrierKind.CSQTT,CarrierKind.MRTT -> 20_000L; CarrierKind.SSTP,CarrierKind.FREETURN,CarrierKind.FREETURN_TCP -> 3_000L; else -> 1_000L }
    fun probeConfig(kind:CarrierKind,privateJson:String,interactive:Boolean,latencyProbe:Boolean=!interactive):String {
        if(kind == CarrierKind.WDTTPLUS) {
            if(!latencyProbe) return privateJson
            return JsonInput.parseObject(privateJson).also {
                val args=it.array("args").strings().toMutableList()
                val count=args.indexOf("-n")
                if(count >= 0 && count+1 < args.size) args[count+1]="9"
                it["args"]=app.rawline.mobile.outbound.json.JsonArray.of(*args.toTypedArray())
            }.toCompact()
        }
        if((interactive && !latencyProbe) || kind !in listOf(CarrierKind.QWDTT,CarrierKind.CSQTT,CarrierKind.MRTT)) return privateJson
        return JsonInput.parseObject(privateJson).also {
            // Native auto captcha is allowed, visible prompts are refused by the Android bridge.
            it["probe_only"]=true;it["interactive_captcha"]=true
            if(kind==CarrierKind.QWDTT && latencyProbe) it["workers"]=9
        }.toCompact()
    }

    fun startupTimeoutMs(kind:CarrierKind,requested:Long):Long = when(kind) {
        CarrierKind.QWDTT,CarrierKind.CSQTT,CarrierKind.MRTT,CarrierKind.WDTTPLUS,CarrierKind.FREETURN,CarrierKind.FREETURN_TCP -> requested.coerceAtLeast(300_000L)
        // DNS tunnels measure MTU and handshake query by query; S3 Bypass waits for the bucket.
        CarrierKind.DNSTT,CarrierKind.VAYDNS,CarrierKind.SLIPSTREAM,CarrierKind.MASTERDNS,CarrierKind.COTTENDNS,CarrierKind.SOAR,CarrierKind.S3BYPASS,CarrierKind.AIVPN,CarrierKind.SSTP -> requested.coerceAtLeast(120_000L)
        else -> requested
    }
    private val callErrorCode=Regex("error_code[\\s]*[:=][\\s]*[\"']?([0-9]+)",RegexOption.IGNORE_CASE)
    fun unavailableCall(line:String):Boolean {
        val code=callErrorCode.find(line)?.groupValues?.get(1)?.toIntOrNull()
        return line.contains("Call not found",ignoreCase=true) || code==951 || code==954 || (code!=null && code in 9000..9999)
    }
    fun rotatedHashes(privateJson:String,attempt:Int):String {
        if(attempt==0) return privateJson
        val config=JsonInput.parseObject(privateJson)
        val hashes=config.array("hashes").strings()
        if(hashes.isEmpty()) return privateJson
        val offset=attempt%hashes.size
        config["hashes"]=app.rawline.mobile.outbound.json.JsonArray().also { array ->
            (hashes.drop(offset)+hashes.take(offset)).forEach { array.add(it) }
        }
        return config.toCompact()
    }

    /** TURN transports whose server keeps one session per device. */
    val SHARED_KINDS=listOf(CarrierKind.QWDTT,CarrierKind.CSQTT,CarrierKind.MRTT,CarrierKind.WDTTPLUS)

    /** The same remote session and the same password: what one tunnel measures holds for the other profile. */
    fun sameAccess(firstKind:CarrierKind,first:String,secondKind:CarrierKind,second:String):Boolean {
        if(firstKind !in SHARED_KINDS || !sharesRemoteSession(firstKind,first,secondKind,second)) return false
        fun password(json:String)=JsonInput.parseObject(json).let {
            if(firstKind==CarrierKind.WDTTPLUS) it.obj("start").string("connection_password") else it.string("password")
        }
        return password(first).isNotEmpty() && password(first)==password(second)
    }

    private fun peerOf(kind:CarrierKind,json:String)=JsonInput.parseObject(json).let { if(kind==CarrierKind.WDTTPLUS) argument(it,"-peer") else it.string("peer") }

    /**
     * [sameAccess] for one server named by its domain in one profile and by its address in the other: as text they are
     * two servers, and a test would sign in as the same device again. [resolve] is asked only when all else matches.
     */
    fun sameAccessByAddress(kind:CarrierKind,first:String,second:String,resolve:(String)->Set<String>):Boolean {
        val peer=peerOf(kind,first);val other=peerOf(kind,second)
        val host=LinkParser.parse("udp://$peer").host;val otherHost=LinkParser.parse("udp://$other").host
        if(host.isEmpty() || otherHost.isEmpty() || host.equals(otherHost,ignoreCase=true)) return false
        // The second one as if it named the server like the first; its port stays its own.
        val named=peer.substringBeforeLast(':')+":"+other.substringAfterLast(':')
        val renamed=JsonInput.parseObject(second).also {
            if(kind==CarrierKind.WDTTPLUS) {
                val args=it.array("args").strings().toMutableList();args[args.indexOf("-peer")+1]=named
                it["args"]=app.rawline.mobile.outbound.json.JsonArray.of(*args.toTypedArray())
            } else it["peer"]=named
        }.toCompact()
        return sameAccess(kind,first,kind,renamed) && resolve(host).intersect(resolve(otherHost)).isNotEmpty()
    }

    private fun argument(json:app.rawline.mobile.outbound.json.JsonObject,flag:String):String {
        val args=json.array("args").strings();val index=args.indexOf(flag)
        return if(index>=0) args.getOrNull(index+1).orEmpty() else ""
    }

    fun sharesRemoteSession(firstKind:CarrierKind,first:String,secondKind:CarrierKind,second:String):Boolean {
        if(firstKind==CarrierKind.OPENFLUX && secondKind==CarrierKind.OPENFLUX) {
            // An OpenFlux exit serves one client at a time: a second one on any shared carrier takes the session over.
            fun carriers(json:String)=JsonInput.parseObject(json).array("transports")
                .filterIsInstance<app.rawline.mobile.outbound.json.JsonObject>()
                .map { it.string("type")+" "+it.string(if(it.string("type")=="direct") "dial" else "url").trim() }.toSet()
            return carriers(first).intersect(carriers(second)).isNotEmpty()
        }
        if(firstKind==CarrierKind.OPENFLUXKEY && secondKind==CarrierKind.OPENFLUXKEY) {
            // One board or document carries one client of the fork's exit.
            fun documents(json:String)=JsonInput.parseObject(json).let { (it.array("doc_urls").strings()+it.string("doc_url")).filter(String::isNotBlank).toSet() }
            return documents(first).intersect(documents(second)).isNotEmpty()
        }
        if(firstKind==CarrierKind.SSTP && secondKind==CarrierKind.SSTP) {
            val a=JsonInput.parseObject(first);val b=JsonInput.parseObject(second)
            return a.string("server").isNotBlank() && a.string("server")==b.string("server") &&
                a.int("server_port")==b.int("server_port") && a.string("username")==b.string("username")
        }
        if(firstKind!=secondKind || firstKind !in SHARED_KINDS) return false
        val a=JsonInput.parseObject(first);val b=JsonInput.parseObject(second)
        if(firstKind==CarrierKind.MRTT) {
            val host = LinkParser.parse("udp://" + a.string("peer")).host
            val otherHost = LinkParser.parse("udp://" + b.string("peer")).host
            return host.isNotEmpty() && a.string("password").isNotEmpty() &&
                mrttSessionKey(host, a.string("password"), a.string("device_id")) ==
                mrttSessionKey(otherHost, b.string("password"), b.string("device_id"))
        }
        if(firstKind==CarrierKind.CSQTT) return a.string("peer").isNotBlank() && a.string("password").isNotEmpty() &&
            a.string("peer")==b.string("peer") && a.string("password")==b.string("password")
        if(firstKind == CarrierKind.WDTTPLUS) {
            val peer=argument(a,"-peer"); val device=argument(a,"-device-id")
            return peer.isNotBlank() && device.isNotBlank() && peer == argument(b,"-peer") && device == argument(b,"-device-id")
        }
        return a.string("peer").isNotEmpty() && a.string("device_id").isNotEmpty() &&
            a.string("peer")==b.string("peer") && a.string("device_id")==b.string("device_id")
    }
    /**
     * A reason the native client logs right before it gives up and exits with code 0, e.g. MRTT's
     * "[ГРУППА #1] Ошибка кредов: VK: VPS не получил токен звонка". Without it the user only saw "exit code 0".
     */
    fun exitReason(line:String):String? {
        val marker = listOf("Ошибка кредов:", "Фатальная ошибка:").firstOrNull { line.contains(it) } ?: return null
        val text = line.substringAfter(marker).trim().removePrefix("FATAL_AUTH:").trim()
        if (text.isEmpty()) return null
        return if (marker.startsWith("Ошибка кредов")) "не удалось получить TURN-доступ: $text" else text
    }
    /** Fixed texts for the server's public refusal codes (WDTT Plus SERVER_REJECTED_V1, DENIED:<code>). */
    fun rejectionMessage(code:String):String = when(code) {
        "wrong_password" -> "Сервер отклонил пароль подключения. Проверьте пароль в профиле"
        "expired" -> "Срок действия пароля истёк. Продлите доступ на сервере"
        "device_mismatch" -> DEVICE_BOUND
        "deactivated" -> "Доступ отключён на сервере"
        "server_storage" -> "Сервер не смог сохранить привязку устройства. Повторите позже или проверьте сервер"
        "protocol" -> "Клиент и сервер несовместимы по версии протокола. Обновите сервер или клиент"
        else -> "Сервер отказал в доступе"
    }
    /** The AIVPN client writes this and stops for good; a key switched off for a while is asked again and has no such line. */
    private const val AIVPN_REFUSED="Handshake rejected by server: "
    private fun aivpnRefusal(reason:String):String = when {
        reason.startsWith("one-time key already used") -> "Одноразовый ключ AIVPN уже использован. Получите новый ключ на сервере"
        reason.startsWith("client expired") -> "Срок действия ключа AIVPN истёк. Продлите доступ на сервере"
        reason.startsWith("access revoked") -> "Доступ по этому ключу AIVPN отозван на сервере"
        reason.startsWith("mTLS certificate rejected") -> "Сервер AIVPN не принял сертификат устройства"
        else -> "Сервер AIVPN отказал в доступе"
    }
    private const val DEVICE_BOUND="Пароль уже привязан к другому устройству. Для этого устройства или клиента создайте на сервере отдельный доступ или сбросьте привязку"
    private val rejectionCode=Regex("(?:SERVER_REJECTED_V1\\||DENIED:)([a-z_]+)")
    private fun boundElsewhere(line:String)=line.contains("привязан к другому устройству") || line.contains("уже привязан")
    fun startupFailure(line:String):String? = when {
        line.startsWith("Soar:") -> "Ошибка Soar: " + line.substringAfter("Soar:").trim()
        line.startsWith("olcRTC: session failed:") -> "Ошибка olcRTC: " + line.substringAfter("olcRTC: session failed:").trim()
        line.trim() == "olcRTC: configuration rejected" -> "Ошибка olcRTC: неверная конфигурация профиля"
        // Said apart from a wrong password: the same server account is in use by another device or client.
        // The bundled CSQTT bridge rewrites the refusal into its own sentence before it ends the session.
        (line.contains("FATAL_AUTH:") && boundElsewhere(line)) || line.contains("Пароль CSQTT привязан к другому устройству") -> DEVICE_BOUND
        rejectionCode.containsMatchIn(line) -> rejectionMessage(rejectionCode.find(line)!!.groupValues[1])
        line.contains("FATAL_AUTH:") && line.contains("срок действия пароля истёк", true) -> rejectionMessage("expired")
        line.contains("[MRTT] FATAL_AUTH:") -> line.substringAfter("[MRTT] FATAL_AUTH:").trim()
        line.contains("[MRTT] FATAL_PROTOCOL:") -> line.substringAfter("[MRTT] FATAL_PROTOCOL:").trim()
        line.trim() == "FATAL_FREETURN: ${FreeTurnRetry.EXPIRED}" -> FreeTurnRetry.EXPIRED
        line.contains("FATAL_FREETURN:") -> "Ошибка FreeTurn: " + line.substringAfter("FATAL_FREETURN:").trim()
        line.contains(AIVPN_REFUSED) && line.contains("not retrying") -> aivpnRefusal(line.substringAfter(AIVPN_REFUSED))
        line.contains("SSTP_AUTH_FAILED") -> "Сервер SSTP отклонил авторизацию: проверьте имя пользователя и пароль"
        line.contains("SSTP_TLS_FAILED") -> "Ошибка TLS SSTP: проверьте сертификат сервера и SNI"
        line.contains("FATAL_SSTP:") -> "Ошибка SSTP: " + line.substringAfter("FATAL_SSTP:").trim()
        line.contains("SSTP connection failed:") -> "Ошибка SSTP: " + line.substringAfter("SSTP connection failed:").trim()
        line.contains("SSTP configuration error:") -> "Ошибка SSTP: " + line.substringAfter("SSTP configuration error:").trim()
        line.contains("SSTP virtualNet error:") -> "Ошибка SSTP: " + line.substringAfter("SSTP virtualNet error:").trim()
        line.contains("FATAL_AUTH:") || line.contains("Сервер отказал в авторизации CSQTT") -> "Сервер отклонил авторизацию: проверьте пароль, срок доступа и привязку устройства"
        line.contains("FATAL_PROTOCOL:") || line.contains("Клиент и сервер CSQTT несовместимы") -> rejectionMessage("protocol")
        else -> null
    }
}
