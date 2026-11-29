package app.rawline.mobile.route

import app.rawline.mobile.outbound.json.*
import app.rawline.mobile.outbound.link.Base64Strict
import app.rawline.mobile.outbound.config.GeneratorSettings

/** Happ and Incy routing documents are kept with their subscription, including unknown fields. */
object ProviderRouting {
    data class Command(val provider: String, val activate: Boolean, val off: Boolean, val document: JsonObject?)

    private val link = Regex(
        "^(happ|incy)?://routing/(add|onadd|off)(?:/(.*)|\\?data=([^#]*))?$",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val BOOLEAN_ONLY_VALUES = setOf("0", "1", "true", "false", "on", "yes", "no")
    private val LIST_KEYS = listOf("DirectSites", "DirectIp", "ProxySites", "ProxyIp", "BlockSites", "BlockIp")
    private val CANONICAL_KEYS = mapOf(
        "name" to "Name",
        "globalproxy" to "GlobalProxy",
        "directsites" to "DirectSites",
        "directip" to "DirectIp",
        "proxysites" to "ProxySites",
        "proxyip" to "ProxyIp",
        "blocksites" to "BlockSites",
        "blockip" to "BlockIp",
        "routeorder" to "RouteOrder",
        "domainstrategy" to "DomainStrategy",
        "fakedns" to "FakeDNS",
        "remotednstype" to "RemoteDNSType",
        "remotednsdomain" to "RemoteDNSDomain",
        "remotednsip" to "RemoteDNSIP",
        "remotedns" to "RemoteDns",
        "domesticdnstype" to "DomesticDNSType",
        "domesticdnsdomain" to "DomesticDNSDomain",
        "domesticdnsip" to "DomesticDNSIP",
        "domesticdns" to "DomesticDns",
        "dnshosts" to "DnsHosts",
        "geoipurl" to "Geoipurl",
        "geositeurl" to "Geositeurl",
        "usechunkfiles" to "UseChunkFiles",
        "lastupdated" to "LastUpdated",
        "id" to "id",
        "isdefault" to "isDefault",
    )
    private val RECOGNIZED_ROUTING_KEYS = setOf(
        "GlobalProxy", "DirectSites", "DirectIp", "ProxySites", "ProxyIp", "BlockSites", "BlockIp",
        "Name", "RouteOrder", "DomainStrategy", "FakeDNS", "RemoteDNSDomain", "RemoteDNSIP",
        "DomesticDNSDomain", "DomesticDNSIP", "DnsHosts", "Geoipurl", "Geositeurl", "id",
    )

    // Browser launcher links carry the actual routing document in their url query.
    // Decode locally so the launcher HTML is never mistaken for a server subscription.
    private fun unwrap(text: String): String {
        val raw = text.trim().trimStart('\uFEFF').trim().removeSurrounding("\"").trim()
        if (raw.length > 2 * 1024 * 1024) return raw
        return runCatching {
            val uri = java.net.URI(raw)
            if (uri.scheme?.lowercase() !in listOf("http", "https") || uri.host.isNullOrBlank()) return@runCatching raw
            val parameter = uri.rawQuery.orEmpty().split('&').firstOrNull { it.substringBefore('=') == "url" }
                ?: return@runCatching raw
            val value = java.net.URLDecoder.decode(parameter.substringAfter('=', "").replace("+", "%2B"), "UTF-8").trim()
            if (link.matches(value) || IncyAutoroutingFetcher.isAutoroutingLink(value)) value else raw
        }.getOrDefault(raw)
    }

    /** Decodes standard or URL-safe base64, with or without padding, whitespace, or `base64:` prefix. */
    internal fun decodeLenientBase64(raw: String): String? {
        var text = raw.trim().trimStart('\uFEFF').trim()
        if (text.startsWith("base64:", ignoreCase = true)) {
            text = text.substring(7).trim()
        } else if (text.startsWith("base64,", ignoreCase = true)) {
            text = text.substring(7).trim()
        }
        val sb = StringBuilder(text.length)
        for (c in text) {
            when {
                c.isWhitespace() -> Unit
                c == '-' -> sb.append('+')
                c == '_' -> sb.append('/')
                else -> sb.append(c)
            }
        }
        val cleaned = sb.toString().trimEnd('=')
        if (cleaned.isEmpty()) return null
        val bytes = Base64Strict.decode(cleaned) ?: return null
        return String(bytes, Charsets.UTF_8).trimStart('\uFEFF')
    }

    private fun parseJsonObjectOrFirstArrayObject(text: String): JsonObject? {
        val value = JsonInput.parseValue(text) ?: return null
        return when (value) {
            is JsonObject -> value
            is JsonArray -> value.filterIsInstance<JsonObject>().firstOrNull()
            else -> null
        }
    }

    /** Attempts to parse a JSON object (or single-profile JSON array) directly, from lenient base64, or after percent-decoding. */
    private fun decodeJsonObject(payload: String): JsonObject? {
        val cleaned = payload.trim().trimStart('\uFEFF').trim()
        if (cleaned.isEmpty()) return null
        parseJsonObjectOrFirstArrayObject(cleaned)?.let { return it }
        decodeLenientBase64(cleaned)?.let { decoded ->
            parseJsonObjectOrFirstArrayObject(decoded.trim())?.let { return it }
        }
        if ('%' in cleaned) {
            val unescaped = runCatching {
                java.net.URLDecoder.decode(cleaned.replace("+", "%2B"), "UTF-8").trim()
            }.getOrNull()
            if (!unescaped.isNullOrBlank() && unescaped != cleaned) {
                parseJsonObjectOrFirstArrayObject(unescaped)?.let { return it }
                decodeLenientBase64(unescaped)?.let { decoded ->
                    parseJsonObjectOrFirstArrayObject(decoded.trim())?.let { return it }
                }
            }
        }
        return null
    }

    /**
     * Normalizes case-insensitive Happ/Incy keys to canonical names and coerces string/null list fields
     * (`DirectSites`, `DirectIp`, etc.) to clean `JsonArray`s while preserving all unknown fields untouched.
     */
    internal fun normalizeDocument(raw: JsonObject): JsonObject {
        val out = JsonObject()
        for ((k, v) in raw) {
            val canonical = CANONICAL_KEYS[k.lowercase()] ?: k
            if (canonical in LIST_KEYS) {
                val arr = when (v) {
                    is JsonArray -> JsonArray().apply {
                        for (item in v) {
                            val s = (item as? String)?.trim().orEmpty()
                            if (s.isNotEmpty()) add(s)
                        }
                    }
                    is String -> JsonArray().apply {
                        for (part in v.split(',', '\n', '\r', ';')) {
                            val s = part.trim()
                            if (s.isNotEmpty()) add(s)
                        }
                    }
                    else -> JsonArray()
                }
                require(arr.size <= 100000) { "Too many routing rules in $canonical" }
                out[canonical] = arr
            } else {
                out[canonical] = v
            }
        }
        return out
    }

    private fun validateRoutingDocument(raw: JsonObject, label: String): JsonObject {
        val json = normalizeDocument(raw)
        require(RECOGNIZED_ROUTING_KEYS.any { json.contains(it) }) { "Not a $label routing profile" }
        for (key in LIST_KEYS) {
            if (json.contains(key)) {
                require(json.isArray(key)) { "$key must be a list" }
                require(json.array(key).size <= 100000) { "Too many routing rules in $key" }
            }
        }
        return json
    }

    fun isLink(text: String) = link.matches(unwrap(text))

    fun parse(text: String, provider: String = "Happ"): Command {
        require(text.length <= 2 * 1024 * 1024) { "Routing profile is too large" }
        val raw = unwrap(text)
        val input = if (raw.contains("://routing/", ignoreCase = true) && !isLink(raw)) {
            provider.lowercase() + raw.substring(raw.indexOf("://routing/", ignoreCase = true))
        } else {
            raw
        }
        val match = link.matchEntire(input)
        val source = match?.groupValues?.get(1)?.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() } ?: provider
        if (input.equals("off", true) || match?.groupValues?.get(2)?.equals("off", true) == true) {
            return Command(source, false, true, null)
        }
        val rawPayload = match?.let {
            val segment = it.groupValues[3].ifEmpty { it.groupValues[4] }
            // Strip trailing fragment only when not a raw JSON object.
            val withoutFragment = if (segment.trimStart().startsWith("{")) segment else segment.substringBefore('#')
            withoutFragment.trim()
        } ?: input
        // Support base64-encoded routing links (double-wrapped) as well as raw JSON or base64 JSON.
        val parsedJson = decodeJsonObject(rawPayload)
            ?: decodeLenientBase64(rawPayload)?.let { inner ->
                val trimmedInner = inner.trim()
                if (isLink(trimmedInner)) return parse(trimmedInner, source)
                decodeJsonObject(trimmedInner)
            }
            ?: error("Профиль маршрутизации $source неполный или повреждён. Скопируйте ссылку целиком.")
        val json = validateRoutingDocument(parsedJson, source)
        return Command(source, match?.groupValues?.get(2)?.equals("onadd", true) == true, false, json)
    }

    /** Validates and parses a remote INCY/Happ autorouting document (raw JSON, base64 JSON, or routing link). */
    fun parseIncyAutoroutingJson(rawJson: String): JsonObject {
        require(rawJson.length <= 2 * 1024 * 1024) { "INCY autorouting profile is too large" }
        val cleaned = rawJson.trim().trimStart('\uFEFF').trim()
        if (isLink(cleaned)) {
            val cmd = parse(cleaned, "Incy")
            return cmd.document ?: throw IllegalArgumentException("INCY autorouting document is empty")
        }
        val parsed = decodeJsonObject(cleaned)
            ?: throw IllegalArgumentException("INCY autorouting document is not a valid JSON object")
        return validateRoutingDocument(parsed, "INCY")
    }

    data class Payload(
        val body: String,
        val commands: List<Command>,
        val warnings: List<String> = emptyList(),
        val autoroutingLinks: List<String> = emptyList(),
    )

    fun subscription(
        body: String,
        header: String = "",
        provider: String = "Happ",
        ignoreRouting: Boolean = false,
        autoroutingHeader: String = "",
    ): Payload {
        var text = body.trim().trimStart('\uFEFF')
        if (!text.contains("://") && !text.startsWith("{") && !text.startsWith("[")) {
            val decoded = decodeLenientBase64(text)
            if (!decoded.isNullOrEmpty() && (decoded.contains("://") || decoded.contains("#routing:", true) || decoded.contains("#autorouting:", true))) {
                text = decoded
            }
        }
        val commands = mutableListOf<Command>()
        val warnings = mutableListOf<String>()
        val autoroutingLinks = mutableListOf<String>()

        fun normalizeDirectiveText(value: String): String {
            var s = unwrap(value)
            if (s.startsWith("autorouting:", ignoreCase = true)) {
                s = unwrap(s.substring(12))
            } else if (s.startsWith("routing:", ignoreCase = true)) {
                s = unwrap(s.substring(8))
            }
            if ('%' in s && (
                    s.startsWith("incy%3a%2f%2f", ignoreCase = true) ||
                    s.startsWith("happ%3a%2f%2f", ignoreCase = true) ||
                    s.startsWith("https%3a%2f%2f", ignoreCase = true)
                )
            ) {
                runCatching { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8").trim() }
                    .getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { s = unwrap(it) }
            }
            return s
        }

        fun importRoute(value: String, allowBareHttps: Boolean = false) {
            val trimmed = normalizeDirectiveText(value)
            if (trimmed.isEmpty() || trimmed.lowercase() in BOOLEAN_ONLY_VALUES) return
            if (IncyAutoroutingFetcher.isAutoroutingLink(trimmed)) {
                autoroutingLinks.add(trimmed)
                return
            }
            if (allowBareHttps && trimmed.startsWith("https://", ignoreCase = true)) {
                autoroutingLinks.add("incy://autorouting/onadd/$trimmed")
                return
            }
            // Handle base64-wrapped remote autorouting directives / HTTPS routing URLs.
            decodeLenientBase64(trimmed)?.trim()?.let { decoded ->
                val normalizedDecoded = normalizeDirectiveText(decoded)
                if (IncyAutoroutingFetcher.isAutoroutingLink(normalizedDecoded)) {
                    autoroutingLinks.add(normalizedDecoded)
                    return
                }
                if (allowBareHttps && normalizedDecoded.startsWith("https://", ignoreCase = true)) {
                    autoroutingLinks.add("incy://autorouting/onadd/$normalizedDecoded")
                    return
                }
            }
            runCatching { parse(trimmed, provider) }
                .onSuccess { commands.add(it) }
                .onFailure { warnings.add(it.message ?: "Повреждённый профиль маршрутизации") }
        }

        fun importAutorouting(value: String, warnOnInvalid: Boolean) {
            val trimmedAuto = normalizeDirectiveText(value)
            when {
                trimmedAuto.isEmpty() || trimmedAuto.lowercase() in BOOLEAN_ONLY_VALUES -> Unit
                IncyAutoroutingFetcher.isAutoroutingLink(trimmedAuto) -> autoroutingLinks.add(trimmedAuto)
                trimmedAuto.startsWith("https://", ignoreCase = true) ->
                    autoroutingLinks.add("incy://autorouting/onadd/$trimmedAuto")
                isLink(trimmedAuto) || trimmedAuto.startsWith("{") || trimmedAuto.startsWith("[") ->
                    importRoute(trimmedAuto, allowBareHttps = true)
                else -> {
                    val decoded = decodeLenientBase64(trimmedAuto)?.trim()?.let(::normalizeDirectiveText)
                    when {
                        decoded != null && IncyAutoroutingFetcher.isAutoroutingLink(decoded) -> autoroutingLinks.add(decoded)
                        decoded != null && decoded.startsWith("https://", ignoreCase = true) ->
                            autoroutingLinks.add("incy://autorouting/onadd/$decoded")
                        decoded != null && (isLink(decoded) || decoded.startsWith("{") || decoded.startsWith("[")) ->
                            runCatching { parse(decoded, "Incy") }
                                .onSuccess { commands.add(it) }
                                .onFailure { if (warnOnInvalid) warnings.add(it.message ?: "Invalid autorouting header value") }
                        warnOnInvalid -> warnings.add("Invalid autorouting header value")
                    }
                }
            }
        }

        if (header.isNotBlank() && !ignoreRouting) {
            importRoute(header, allowBareHttps = true)
        }
        if (autoroutingHeader.isNotBlank() && !ignoreRouting) {
            importAutorouting(autoroutingHeader, warnOnInvalid = true)
        }

        var commentRouting = ""
        var commentAutorouting = ""
        val cleaned = text.lineSequence().filter { line ->
            val trimmed = line.trim()
            when {
                trimmed.startsWith("#") -> {
                    val colon = trimmed.indexOf(':')
                    if (colon > 1) {
                        val key = trimmed.substring(1, colon).trim().lowercase()
                        val value = trimmed.substring(colon + 1).trim()
                        if (key == "routing" && header.isBlank() && commentRouting.isBlank() && value.isNotEmpty()) {
                            commentRouting = value
                        } else if (key == "autorouting" && autoroutingHeader.isBlank() && commentAutorouting.isBlank() && value.isNotEmpty()) {
                            commentAutorouting = value
                        }
                    }
                    true
                }
                IncyAutoroutingFetcher.isAutoroutingLink(trimmed) -> {
                    if (!ignoreRouting) autoroutingLinks.add(unwrap(trimmed))
                    false
                }
                isLink(trimmed) -> {
                    if (!ignoreRouting) importRoute(trimmed)
                    false
                }
                else -> true
            }
        }.joinToString("\n")

        if (!ignoreRouting) {
            if (commentRouting.isNotBlank()) importRoute(commentRouting, allowBareHttps = true)
            if (commentAutorouting.isNotBlank()) importAutorouting(commentAutorouting, warnOnInvalid = false)
        }
        return Payload(cleaned, commands, warnings, autoroutingLinks.distinct())
    }

    fun truth(json: JsonObject, key: String, default: Boolean): Boolean = when (val value = json[key]) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> when (value.trim().lowercase()) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> default
        }
        else -> default
    }

    /** Converts Xray `ext:<file>:<tag>` entries into canonical `geosite:<tag>` / `geoip:<tag>` rule-set tags. */
    private fun normalizeGeoRuleSet(entry: String, ipList: Boolean): String? {
        if (entry.startsWith("geosite:", ignoreCase = true)) {
            val tag = entry.substring(8).trim()
            return if (tag.isNotEmpty()) "geosite:$tag" else null
        }
        if (entry.startsWith("geoip:", ignoreCase = true)) {
            val tag = entry.substring(6).trim()
            return if (tag.isNotEmpty()) "geoip:$tag" else null
        }
        if (entry.startsWith("ext:", ignoreCase = true)) {
            val rest = entry.substring(4)
            val colon = rest.lastIndexOf(':')
            if (colon > 0 && colon < rest.lastIndex) {
                val file = rest.substring(0, colon).lowercase()
                val tag = rest.substring(colon + 1).trim()
                if (tag.isNotEmpty()) {
                    return when {
                        file.contains("geoip") -> "geoip:$tag"
                        file.contains("geosite") -> "geosite:$tag"
                        ipList -> "geoip:$tag"
                        else -> "geosite:$tag"
                    }
                }
            }
        }
        return null
    }

    fun profile(json: JsonObject, provider: String): RouteProfile = RouteProfile.defaultProfile().apply {
        val doc = normalizeDocument(json)
        name = doc.string("Name").ifBlank { "$provider Default" }
        default_outbound_id = if (truth(doc, "GlobalProxy", true)) OutboundIds.PROXY else OutboundIds.DIRECT
        raw_route = jsonObjectOf("provider" to provider, "profile" to doc).toCompact()
        prevent_modifications = true
        val order = doc.string("RouteOrder").lowercase().split('-')
        val names = if (order.size == 3 && order.toSet() == setOf("block", "proxy", "direct")) order else listOf("block", "proxy", "direct")
        for (item in names) {
            val prefix = item.replaceFirstChar { it.uppercase() }
            val outbound = when (item) {
                "block" -> OutboundIds.BLOCK
                "direct" -> OutboundIds.DIRECT
                else -> OutboundIds.PROXY
            }
            for ((key, ip) in listOf("${prefix}Sites" to false, "${prefix}Ip" to true)) {
                val rule = RouteRule().apply { name = key; outbound_id = outbound }
                for (rawEntry in doc.array(key).strings()) {
                    val entry = rawEntry.trim()
                    if (entry.isEmpty() || entry.startsWith("#") || entry.startsWith("!")) continue
                    val geoTag = normalizeGeoRuleSet(entry, ip)
                    when {
                        geoTag != null -> rule.rule_set.add(geoTag)
                        ip -> {
                            val ipCandidate = if (entry.startsWith("ip:", ignoreCase = true)) entry.substring(3).trim() else entry
                            // Skip a single malformed/unsupported entry instead of failing the entire routing profile.
                            runCatching { MobileRouteInput.networks(ipCandidate) }
                                .onSuccess { rule.ip_cidr.addAll(it) }
                        }
                        entry.startsWith("full:", ignoreCase = true) -> rule.domain.add(entry.substring(5).trim())
                        entry.startsWith("regexp:", ignoreCase = true) -> rule.domain_regex.add(entry.substring(7).trim())
                        entry.startsWith("keyword:", ignoreCase = true) -> rule.domain_keyword.add(entry.substring(8).trim())
                        entry.startsWith("domain:", ignoreCase = true) -> rule.domain_suffix.add(entry.substring(7).trim())
                        else -> rule.domain_suffix.add(entry)
                    }
                }
                if (rule.domain.isNotEmpty() || rule.domain_suffix.isNotEmpty() || rule.domain_keyword.isNotEmpty() || rule.domain_regex.isNotEmpty() || rule.rule_set.isNotEmpty() || rule.ip_cidr.isNotEmpty()) {
                    rules.add(rule)
                }
            }
        }
        if (doc.string("DomainStrategy").equals("IPIfNonMatch", ignoreCase = true)) {
            val dns = rules.first()
            val domainRules = rules.drop(1).filter { it.name.endsWith("Sites") }
            val ipRules = rules.drop(1).filter { it.name.endsWith("Ip") }
            rules = mutableListOf(dns).apply {
                addAll(domainRules)
                if (ipRules.isNotEmpty()) add(RouteRule().apply { name = "Resolve unmatched domains"; action = "resolve"; strategy = "prefer_ipv4" })
                addAll(ipRules)
            }
        }
    }

    fun stored(profile: RouteProfile): Pair<String, JsonObject>? {
        val stored = JsonInput.parseObjectOrNull(profile.raw_route) ?: return null
        return if (stored.string("provider") in listOf("Happ", "Incy")) stored.string("provider") to stored.obj("profile") else null
    }

    private fun normalizeSettingsKeys(raw: JsonObject): JsonObject {
        val out = JsonObject()
        for ((k, v) in raw) {
            val canonical = CANONICAL_KEYS[k.lowercase()] ?: k
            if (canonical in LIST_KEYS) continue
            out[canonical] = v
        }
        return out
    }

    fun settings(json: JsonObject, base: GeneratorSettings): GeneratorSettings {
        val doc = normalizeSettingsKeys(json)
        fun dns(prefix: String, fallback: String): String {
            val type = doc.string("${prefix}DNSType").trim()
            val domain = doc.string("${prefix}DNSDomain").trim()
            val ip = doc.string("${prefix}DNSIP").ifBlank { doc.string("${prefix}Dns") }.trim()
            return when {
                // Preserve exact DNS protocol semantics: DoH uses DNSDomain; DoU uses plain UDP DNSIP (never rewritten to DoH).
                type.equals("DoH", true) && domain.isNotBlank() -> domain
                type.equals("DoT", true) && domain.isNotBlank() ->
                    if (domain.startsWith("tls://", ignoreCase = true)) domain else "tls://$domain"
                type.equals("DoU", true) -> ip.ifBlank { fallback }
                else -> ip.ifBlank { fallback }
            }
        }
        val hosts = doc.obj("DnsHosts").map { "${it.value} ${it.key}" }.toMutableList()
        for (prefix in listOf("Remote", "Domestic")) {
            val host = runCatching { java.net.URI(doc.string("${prefix}DNSDomain")).host }.getOrNull()
            val ip = doc.string("${prefix}DNSIP")
            if (!host.isNullOrBlank() && ip.isNotBlank() && !doc.obj("DnsHosts").contains(host)) hosts.add("$ip $host")
        }
        return base.copy(
            remoteDns = dns("Remote", "https://cloudflare-dns.com/dns-query"),
            directDns = dns("Domestic", "8.8.8.8"),
            fakeDns = truth(doc, "FakeDNS", false),
            dnsFinalOut = if (truth(doc, "GlobalProxy", true)) "remote" else "direct",
            dnsPredefinedEnable = true,
            dnsPredefinedRules = base.dnsPredefinedRules + hosts,
            resolveDomainStrategy = if (doc.string("DomainStrategy").equals("IPOnDemand", ignoreCase = true)) "prefer_ipv4" else "",
        )
    }
}
