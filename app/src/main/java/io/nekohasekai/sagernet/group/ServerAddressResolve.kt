package app.rawline.mobile.group

import app.rawline.mobile.outbound.`import`.ProfileImport
import app.rawline.mobile.outbound.link.Hosts
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * INCY / Happ subscription pre-tunnel bootstrap DNS resolution headers:
 * - `server-address-resolve-enable: 1` (or `0`)
 * - `server-address-resolve-dns-domain: https://common.dot.dns.yandex.net/dns-query`
 * - `server-address-resolve-dns-ip: 77.88.8.8`
 *
 * HTTP response headers take priority over leading `#` / `//` subscription body comment headers.
 */
object ServerAddressResolve {
    const val HEADER_ENABLE = "server-address-resolve-enable"
    const val HEADER_DNS_DOMAIN = "server-address-resolve-dns-domain"
    const val HEADER_DNS_IP = "server-address-resolve-dns-ip"

    const val DEFAULT_DNS_DOMAIN = "https://dns.google/dns-query"
    const val DEFAULT_DNS_IP = "8.8.8.8"
    private const val DEFAULT_DOH_PATH = "/dns-query"
    private const val HEAD_CHARS = 16384

    private val KNOWN_DOH_BY_IP = mapOf(
        "77.88.8.8" to "https://common.dot.dns.yandex.net/dns-query",
        "77.88.8.1" to "https://common.dot.dns.yandex.net/dns-query",
        "8.8.8.8" to "https://dns.google/dns-query",
        "8.8.4.4" to "https://dns.google/dns-query",
        "1.1.1.1" to "https://cloudflare-dns.com/dns-query",
        "1.0.0.1" to "https://cloudflare-dns.com/dns-query",
        "9.9.9.9" to "https://dns.quad9.net/dns-query",
        "149.112.112.112" to "https://dns.quad9.net/dns-query",
        "94.140.14.14" to "https://dns.adguard-dns.com/dns-query",
        "94.140.15.15" to "https://dns.adguard-dns.com/dns-query",
    )

    data class Config(
        val enabled: Boolean = false,
        val dnsDomain: String = "",
        val dnsIp: String = "",
    ) {
        val active: Boolean
            get() = enabled && effectiveDnsDomain().isNotEmpty()

        fun effectiveDnsDomain(): String {
            if (!enabled) return ""
            val normalizedDomain = normalizeDnsDomain(dnsDomain)
            if (normalizedDomain.isNotEmpty()) return normalizedDomain
            val normalizedIp = normalizeDnsIp(dnsIp)
            if (normalizedIp.isNotEmpty()) {
                return KNOWN_DOH_BY_IP[normalizedIp]
                    ?: "https://${Hosts.formatForUrl(normalizedIp)}$DEFAULT_DOH_PATH"
            }
            return DEFAULT_DNS_DOMAIN
        }

        fun effectiveDnsIp(): String {
            if (!enabled) return ""
            val normalizedIp = normalizeDnsIp(dnsIp)
            if (normalizedIp.isNotEmpty()) return normalizedIp
            if (normalizeDnsDomain(dnsDomain).isEmpty()) return DEFAULT_DNS_IP
            return ""
        }

        fun normalized(): Config {
            if (!enabled) return Config(enabled = false, dnsDomain = "", dnsIp = "")
            return Config(
                enabled = true,
                dnsDomain = normalizeDnsDomain(dnsDomain),
                dnsIp = normalizeDnsIp(dnsIp),
            )
        }
    }

    /** Reads the three headers from HTTP response headers first, falling back to leading `#`/`//` body lines. */
    fun read(header: (String) -> String, body: String): Config {
        val fields = LinkedHashMap<String, String>(3)
        for (key in listOf(HEADER_ENABLE, HEADER_DNS_DOMAIN, HEADER_DNS_IP)) {
            val value = header(key).trim()
            if (value.isNotEmpty()) fields[key] = value
        }
        if (fields.size < 3 && body.isNotEmpty()) {
            val head = if (body.length > HEAD_CHARS) body.substring(0, HEAD_CHARS) else body
            ProfileImport.Scan.forEachLine(head) { rawLine ->
                val line = ProfileImport.Scan.trim(rawLine)
                if (line.isEmpty()) return@forEachLine true
                if (!line.startsWith('#') && !line.startsWith("//")) return@forEachLine false
                val comment = ProfileImport.Scan.trim(
                    if (line.startsWith("//")) line.substring(2) else line.substring(1),
                )
                val colon = comment.indexOf(':')
                if (colon < 0) return@forEachLine true
                val key = ProfileImport.Scan.trim(comment.substring(0, colon)).lowercase()
                if (key == HEADER_ENABLE || key == HEADER_DNS_DOMAIN || key == HEADER_DNS_IP) {
                    val value = ProfileImport.Scan.trim(comment.substring(colon + 1))
                    if (value.isNotEmpty() && !fields.containsKey(key)) {
                        fields[key] = value
                    }
                }
                true
            }
        }
        return parse(fields)
    }

    fun parse(fields: Map<String, String>): Config {
        var rawEnable = ""
        var rawDomain = ""
        var rawIp = ""
        for ((k, v) in fields) {
            val key = k.trim().lowercase()
            val value = v.trim()
            if (value.isEmpty()) continue
            when (key) {
                HEADER_ENABLE -> rawEnable = value
                HEADER_DNS_DOMAIN -> rawDomain = value
                HEADER_DNS_IP -> rawIp = value
            }
        }
        val enabled = parseEnable(rawEnable) ?: false
        if (!enabled) return Config(enabled = false, dnsDomain = "", dnsIp = "")
        return Config(
            enabled = true,
            dnsDomain = normalizeDnsDomain(rawDomain),
            dnsIp = normalizeDnsIp(rawIp),
        )
    }

    fun parseEnable(raw: String?): Boolean? = when (raw?.trim()?.lowercase()) {
        "1", "true" -> true
        "0", "false" -> false
        else -> null
    }

    /**
     * Validates and normalizes a DoH endpoint URL (strictly `https://`, no userinfo, no control/whitespace chars).
     * Bare domains (e.g. `common.dot.dns.yandex.net`) are normalized to `https://<host>/dns-query`.
     */
    fun normalizeDnsDomain(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text.any { it.isWhitespace() || it.isISOControl() }) return ""
        val candidate = if ("://" in text) text else "https://$text"
        if (!candidate.startsWith("https://", ignoreCase = true)) return ""
        val parsed = candidate.toHttpUrlOrNull() ?: return ""
        if (parsed.scheme != "https") return ""
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return ""
        if (parsed.fragment != null) return ""
        val host = parsed.host.trim()
        if (host.isEmpty() || Hosts.normalizeHost(host, false) == null) return ""
        val hasExplicitPath = parsed.encodedPath.isNotEmpty() && parsed.encodedPath != "/"
        val builder = parsed.newBuilder()
        if (!hasExplicitPath) {
            builder.encodedPath(DEFAULT_DOH_PATH)
        }
        return builder.build().toString()
    }

    /** Validates and normalizes a pinned IPv4 or IPv6 literal (no zone IDs, no hostnames, no octal/hex IPv4). */
    fun normalizeDnsIp(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.isISOControl() }) return ""
        val unbracketed = if (trimmed.startsWith('[') && trimmed.endsWith(']') && trimmed.length > 2) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
        if (unbracketed.contains('%')) return ""
        if (isCanonicalIpv4(unbracketed)) return unbracketed
        val ipv6 = Hosts.parseIpv6(unbracketed) ?: return ""
        return Hosts.formatIpv6(ipv6)
    }

    private fun isCanonicalIpv4(text: String): Boolean {
        val parts = text.split('.')
        if (parts.size != 4) return false
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return false
            if (part.length > 1 && part[0] == '0') return false
            if (!part.all { it in '0'..'9' }) return false
            if (part.toInt() > 255) return false
        }
        return true
    }
}
