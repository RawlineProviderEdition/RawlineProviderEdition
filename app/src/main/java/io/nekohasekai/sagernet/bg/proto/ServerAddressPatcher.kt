package app.rawline.mobile.bg.proto

import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.OutboundFactory
import app.rawline.mobile.outbound.json.JsonArray
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.link.Hosts
import app.rawline.mobile.outbound.types.AutoSelector
import app.rawline.mobile.outbound.types.Chain
import app.rawline.mobile.outbound.types.Custom
import app.rawline.mobile.outbound.types.Direct
import app.rawline.mobile.outbound.types.OpenConnect
import app.rawline.mobile.outbound.types.Sstp
import app.rawline.mobile.outbound.types.XrayVless

/**
 * Applies pre-tunnel bootstrap DNS resolution to an in-memory runtime clone of an [Outbound]
 * without mutating the stored profile and while preserving implicit TLS SNI / Reality SNI /
 * HTTP-family Host headers whenever the original config relied on the server hostname as default.
 */
object ServerAddressPatcher {
    private val NON_PROXY_SINGBOX_TYPES = setOf("direct", "block", "dns", "selector", "urltest")
    private val NON_PROXY_XRAY_PROTOCOLS = setOf("freedom", "blackhole", "dns", "loopback", "direct", "block")
    private val HOST_TRANSPORTS = setOf("ws", "http", "httpupgrade")

    /**
     * Returns a runtime clone of [outbound] with proxy server hostname(s) replaced by IP addresses
     * returned by [resolve], or [outbound] itself when no domain needed replacement or resolution failed.
     */
    fun apply(outbound: Outbound, resolve: (String) -> String?): Outbound {
        if (outbound.invalid || outbound is Direct || outbound is Chain || outbound is AutoSelector) {
            return outbound
        }
        if (outbound is Custom) {
            return patchCustom(outbound, resolve)
        }
        val origHost = outbound.getAddress().trim()
        if (origHost.isEmpty() || Hosts.isIpAddress(origHost)) return outbound
        val resolvedIp = resolveValidIp(origHost, resolve) ?: return outbound

        val clone = OutboundFactory.newByType(outbound.type)
        if (!clone.parseFromJson(outbound.exportToJson())) return outbound

        preserveImplicitHostFields(clone, origHost)
        if (clone is XrayVless) {
            patchXrayVlessDownloadSettings(clone, resolve)
        }
        clone.setAddress(resolvedIp)
        return clone
    }

    private fun resolveValidIp(domain: String, resolve: (String) -> String?): String? {
        val candidate = resolve(domain)?.trim().orEmpty()
        if (candidate.isEmpty() || !Hosts.isIpAddress(candidate)) return null
        return candidate.removePrefix("[").removeSuffix("]")
    }

    private fun preserveImplicitHostFields(outbound: Outbound, origHost: String) {
        if (outbound.hasTls()) {
            val tls = outbound.getTls()
            if ((tls.enabled || outbound.mustTls()) && tls.server_name.isBlank()) {
                tls.server_name = origHost
            }
        }
        if (outbound.hasTransport()) {
            val transport = outbound.getTransport()
            if (transport.type in HOST_TRANSPORTS && transport.host.isBlank() && !hasHostHeader(transport.headers)) {
                transport.host = origHost
            }
        }
        if (outbound is XrayVless) {
            val ss = outbound.streamSetting
            when (ss.security.trim().lowercase()) {
                "tls" -> if (ss.tls.serverName.isBlank()) ss.tls.serverName = origHost
                "reality" -> if (ss.reality.serverName.isBlank()) ss.reality.serverName = origHost
            }
            when (ss.network.trim().lowercase()) {
                "ws" -> if (ss.ws.host.isBlank() && !hasHostHeader(ss.ws.headers)) ss.ws.host = origHost
                "xhttp", "splithttp" -> if (ss.xhttp.host.isBlank() && !hasHostHeader(ss.xhttp.headers)) ss.xhttp.host = origHost
                "httpupgrade" -> if (ss.httpupgrade.host.isBlank() && !hasHostHeader(ss.httpupgrade.headers)) ss.httpupgrade.host = origHost
            }
        }
        if (outbound is Sstp && outbound.sni.isBlank()) {
            outbound.sni = origHost
        }
        if (outbound is OpenConnect && outbound.tls.server_name.isBlank()) {
            outbound.tls.server_name = origHost
        }
    }

    private fun patchXrayVlessDownloadSettings(outbound: XrayVless, resolve: (String) -> String?) {
        val raw = outbound.streamSetting.xhttp.downloadSettings.trim()
        if (raw.isEmpty()) return
        val dl = JsonInput.parseObjectOrNull(raw) ?: return
        val dlAddr = dl.string("address").trim()
        if (dlAddr.isEmpty() || Hosts.isIpAddress(dlAddr)) return
        val resolvedIp = resolveValidIp(dlAddr, resolve) ?: return
        preserveXrayStreamHostFields(dl, dlAddr)
        dl["address"] = resolvedIp
        outbound.streamSetting.xhttp.downloadSettings = dl.toCompact()
    }

    private fun hasHostHeader(pairs: List<String>): Boolean {
        var i = 0
        while (i + 1 < pairs.size) {
            if (pairs[i].equals("host", ignoreCase = true) && pairs[i + 1].isNotBlank()) return true
            i += 2
        }
        return false
    }

    private fun patchCustom(custom: Custom, resolve: (String) -> String?): Outbound {
        val root = JsonInput.parseObjectOrNull(custom.config) ?: return custom
        var changed = false
        when (custom.subtype) {
            Custom.CUSTOM_OUTBOUND -> {
                changed = patchSingBoxOutbound(root, resolve)
            }
            Custom.CUSTOM_FULL_CONFIG -> {
                for (listKey in listOf("outbounds", "endpoints")) {
                    val items = root[listKey] as? JsonArray ?: continue
                    for (item in items) {
                        if (item is JsonObject && patchSingBoxOutbound(item, resolve)) {
                            changed = true
                        }
                    }
                }
            }
            Custom.CUSTOM_XRAY_OUTBOUND -> {
                changed = patchXrayOutbound(root, resolve)
            }
            Custom.CUSTOM_XRAY_FULL_CONFIG -> {
                val items = root["outbounds"] as? JsonArray
                if (items != null) {
                    for (item in items) {
                        if (item is JsonObject && patchXrayOutbound(item, resolve)) {
                            changed = true
                        }
                    }
                }
            }
            else -> return custom
        }
        if (!changed) return custom
        return Custom().apply {
            parseFromJson(custom.exportToJson())
            config = root.toCompact()
        }
    }

    private fun patchSingBoxOutbound(obj: JsonObject, resolve: (String) -> String?): Boolean {
        val type = obj.string("type").trim().lowercase()
        if (type in NON_PROXY_SINGBOX_TYPES) return false
        var changed = false
        val server = obj.string("server").trim()
        if (server.isNotEmpty() && !Hosts.isIpAddress(server)) {
            val resolvedIp = resolveValidIp(server, resolve)
            if (resolvedIp != null) {
                preserveSingBoxJsonHostFields(obj, server)
                obj["server"] = resolvedIp
                changed = true
            }
        }
        val peers = obj["peers"] as? JsonArray
        if (peers != null) {
            for (peer in peers) {
                if (peer !is JsonObject) continue
                val peerAddr = peer.string("address").trim()
                if (peerAddr.isNotEmpty() && !Hosts.isIpAddress(peerAddr)) {
                    val resolvedIp = resolveValidIp(peerAddr, resolve)
                    if (resolvedIp != null) {
                        peer["address"] = resolvedIp
                        changed = true
                    }
                }
            }
        }
        return changed
    }

    private fun preserveSingBoxJsonHostFields(obj: JsonObject, origHost: String) {
        val tls = obj["tls"] as? JsonObject
        if (tls != null && tls.bool("enabled") && tls.string("server_name").isBlank()) {
            tls["server_name"] = origHost
        }
        val transport = obj["transport"] as? JsonObject ?: return
        when (transport.string("type").trim().lowercase()) {
            "ws" -> {
                val headers = (transport["headers"] as? JsonObject) ?: JsonObject().also { transport["headers"] = it }
                if (!hasJsonHostHeader(headers)) {
                    headers["Host"] = origHost
                }
            }
            "httpupgrade" -> {
                if (transport.string("host").isBlank()) {
                    transport["host"] = origHost
                }
            }
            "http" -> {
                val existingHost = transport["host"]
                val empty = when (existingHost) {
                    null -> true
                    is String -> existingHost.isBlank()
                    is JsonArray -> existingHost.isEmpty()
                    else -> false
                }
                if (empty) {
                    transport["host"] = JsonArray.of(origHost)
                }
            }
        }
    }

    private fun patchXrayOutbound(obj: JsonObject, resolve: (String) -> String?): Boolean {
        val protocol = obj.string("protocol").trim().lowercase()
        if (protocol in NON_PROXY_XRAY_PROTOCOLS) return false
        val settings = obj["settings"] as? JsonObject ?: return false
        var changed = false
        var firstOrigHost = ""

        val flatAddress = settings.string("address").trim()
        if (flatAddress.isNotEmpty() && !Hosts.isIpAddress(flatAddress)) {
            val resolvedIp = resolveValidIp(flatAddress, resolve)
            if (resolvedIp != null) {
                if (firstOrigHost.isEmpty()) firstOrigHost = flatAddress
                settings["address"] = resolvedIp
                changed = true
            }
        }

        for (listKey in listOf("vnext", "servers")) {
            val list = settings[listKey] as? JsonArray ?: continue
            for (item in list) {
                if (item !is JsonObject) continue
                val addr = item.string("address").trim()
                if (addr.isNotEmpty() && !Hosts.isIpAddress(addr)) {
                    val resolvedIp = resolveValidIp(addr, resolve)
                    if (resolvedIp != null) {
                        if (firstOrigHost.isEmpty()) firstOrigHost = addr
                        item["address"] = resolvedIp
                        changed = true
                    }
                }
            }
        }

        val peers = settings["peers"] as? JsonArray
        if (peers != null) {
            for (peer in peers) {
                if (peer !is JsonObject) continue
                val endpoint = peer.string("endpoint").trim()
                val split = splitHostPort(endpoint)
                if (split != null && !Hosts.isIpAddress(split.first)) {
                    val resolvedIp = resolveValidIp(split.first, resolve)
                    if (resolvedIp != null) {
                        peer["endpoint"] = "${Hosts.formatForUrl(resolvedIp)}:${split.second}"
                        changed = true
                    }
                }
            }
        }

        if (changed && firstOrigHost.isNotEmpty()) {
            val stream = obj["streamSettings"] as? JsonObject
            if (stream != null) {
                preserveXrayStreamHostFields(stream, firstOrigHost)
            }
        }

        // Also patch XHTTP downloadSettings.address if it points to a domain.
        val stream = obj["streamSettings"] as? JsonObject
        val xhttp = (stream?.get("xhttpSettings") as? JsonObject)
            ?: (stream?.get("splithttpSettings") as? JsonObject)
        val extra = xhttp?.get("extra") as? JsonObject
        val downloadSettings = extra?.get("downloadSettings") as? JsonObject
        if (downloadSettings != null) {
            val dlAddr = downloadSettings.string("address").trim()
            if (dlAddr.isNotEmpty() && !Hosts.isIpAddress(dlAddr)) {
                val resolvedIp = resolveValidIp(dlAddr, resolve)
                if (resolvedIp != null) {
                    preserveXrayStreamHostFields(downloadSettings, dlAddr)
                    downloadSettings["address"] = resolvedIp
                    changed = true
                }
            }
        }

        return changed
    }

    private fun preserveXrayStreamHostFields(stream: JsonObject, origHost: String) {
        when (stream.string("security").trim().lowercase()) {
            "tls" -> {
                val tls = (stream["tlsSettings"] as? JsonObject)
                    ?: JsonObject().also { stream["tlsSettings"] = it }
                if (tls.string("serverName").isBlank()) {
                    tls["serverName"] = origHost
                }
            }
            "reality" -> {
                val reality = (stream["realitySettings"] as? JsonObject)
                    ?: JsonObject().also { stream["realitySettings"] = it }
                if (reality.string("serverName").isBlank()) {
                    reality["serverName"] = origHost
                }
            }
        }
        when (stream.string("network").trim().lowercase()) {
            "ws" -> {
                val ws = (stream["wsSettings"] as? JsonObject)
                    ?: JsonObject().also { stream["wsSettings"] = it }
                val headers = ws["headers"] as? JsonObject
                if (ws.string("host").isBlank() && (headers == null || !hasJsonHostHeader(headers))) {
                    ws["host"] = origHost
                }
            }
            "xhttp", "splithttp" -> {
                val key = if (stream.contains("splithttpSettings") && !stream.contains("xhttpSettings")) {
                    "splithttpSettings"
                } else {
                    "xhttpSettings"
                }
                val xhttp = (stream[key] as? JsonObject)
                    ?: JsonObject().also { stream[key] = it }
                val headers = xhttp["headers"] as? JsonObject
                if (xhttp.string("host").isBlank() && (headers == null || !hasJsonHostHeader(headers))) {
                    xhttp["host"] = origHost
                }
            }
            "httpupgrade" -> {
                val hu = (stream["httpupgradeSettings"] as? JsonObject)
                    ?: JsonObject().also { stream["httpupgradeSettings"] = it }
                val headers = hu["headers"] as? JsonObject
                if (hu.string("host").isBlank() && (headers == null || !hasJsonHostHeader(headers))) {
                    hu["host"] = origHost
                }
            }
        }
    }

    private fun hasJsonHostHeader(headers: JsonObject): Boolean {
        for ((k, v) in headers) {
            if (k.equals("host", ignoreCase = true)) {
                val text = when (v) {
                    is String -> v
                    is JsonArray -> v.firstOrNull()?.toString().orEmpty()
                    else -> ""
                }
                if (text.isNotBlank()) return true
            }
        }
        return false
    }

    private fun splitHostPort(endpoint: String): Pair<String, String>? {
        if (endpoint.isEmpty()) return null
        if (endpoint.startsWith('[')) {
            val close = endpoint.indexOf(']')
            if (close < 2 || close + 2 > endpoint.length || endpoint[close + 1] != ':') return null
            val host = endpoint.substring(1, close)
            val port = endpoint.substring(close + 2)
            return if (port.isNotEmpty()) host to port else null
        }
        val colon = endpoint.lastIndexOf(':')
        if (colon <= 0 || colon == endpoint.length - 1) return null
        val host = endpoint.substring(0, colon)
        if (host.contains(':')) return null
        val port = endpoint.substring(colon + 1)
        return host to port
    }
}
