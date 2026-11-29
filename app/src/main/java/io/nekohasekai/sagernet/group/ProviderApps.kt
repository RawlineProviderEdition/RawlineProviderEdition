package app.rawline.mobile.group

import app.rawline.mobile.database.SubHttpVersion
import app.rawline.mobile.database.SubTlsVersion
import app.rawline.mobile.ktx.HttpGetOptions
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.httpGet
import app.rawline.mobile.outbound.config.AppPackageMatcher
import app.rawline.mobile.outbound.json.JsonArray
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.json.jsonObjectOf
import app.rawline.mobile.outbound.link.Base64Strict

/**
 * The apps a Happ or Incy subscription puts through the VPN or past it (`per-app-proxy-*` headers, or `#name: value`
 * lines in the body). They replace the user's own app mode while a server of that subscription runs; a subscription
 * that sends none of the fields leaves the user's settings alone.
 *
 * Happ: per-app-proxy-mode off|on|bypass, per-app-proxy-list (comma separated), per-app-proxy-list-invert (all apps
 * except the list). Incy: per-app-proxy-enable 1|0, per-app-proxy-mode proxy|bypass, per-app-proxy-list (CSV,
 * newlines, base64 or a URL of a text file).
 */
data class ProviderApps(val mode: String, val packages: List<String>) {
    val off: Boolean get() = mode == OFF
    val bypass: Boolean get() = mode == BYPASS

    fun toJson(): String = jsonObjectOf("mode" to mode, "list" to JsonArray().apply { packages.forEach { add(it) } }).toCompact()

    sealed class ParseResult {
        data object Absent : ParseResult()
        data class Valid(val apps: ProviderApps) : ParseResult()
        data class Invalid(val reason: String) : ParseResult()
    }

    companion object {
        const val OFF = "off"
        const val PROXY = "proxy"
        const val BYPASS = "bypass"

        fun fromJson(text: String): ProviderApps? {
            val json = JsonInput.parseObjectOrNull(text) ?: return null
            val mode = json.string("mode")
            if (mode !in listOf(OFF, PROXY, BYPASS)) return null
            return ProviderApps(mode, json.array("list").strings())
        }

        /** The stored form, "" when the subscription says nothing about apps or the policy is invalid. */
        fun read(header: (String) -> String, body: String): String =
            (readResult(header, body) as? ParseResult.Valid)?.apps?.toJson().orEmpty()

        /** Explicit parse outcome distinguishing absent headers from valid and invalid provider app policies. */
        fun readResult(header: (String) -> String, body: String, fetch: (String) -> String = ::download): ParseResult {
            val fields = HashMap<String, String>()
            for (key in KEYS) header(key).trim().takeIf { it.isNotEmpty() }?.let { fields[key] = it }
            // Body lines only fill what the headers left out: headers win, as in Incy.
            for (raw in body.lineSequence().take(200)) {
                val line = raw.trim()
                if (!line.startsWith('#')) continue
                val colon = line.indexOf(':')
                if (colon < 0) continue
                val key = line.substring(1, colon).trim().lowercase()
                if (key in KEYS && key !in fields) fields[key] = line.substring(colon + 1).trim()
            }
            return parseResult(fields, fetch)
        }

        private val KEYS = listOf(
            "app-proxy-enable",
            "per-app-proxy-enable",
            "app-proxy-mode",
            "per-app-proxy-mode",
            "app-proxy-list-set",
            "per-app-proxy-list-set",
            "app-proxy-list",
            "per-app-proxy-list",
            "app-proxy-list-invert",
            "per-app-proxy-list-invert",
        )

        internal fun parse(fields: Map<String, String>, fetch: (String) -> String = ::download): ProviderApps? =
            (parseResult(fields, fetch) as? ParseResult.Valid)?.apps

        internal fun parseResult(fields: Map<String, String>, fetch: (String) -> String = ::download): ParseResult {
            val normalized = HashMap<String, String>(fields.size)
            for ((k, v) in fields) {
                val lk = k.trim().lowercase()
                val tv = v.trim()
                if (lk in KEYS && tv.isNotEmpty()) normalized[lk] = tv
            }
            if (normalized.isEmpty()) return ParseResult.Absent
            fun lastToken(raw: String?): String? =
                raw?.split(',')?.map { it.trim() }?.lastOrNull { it.isNotEmpty() }
            val enable = lastToken(normalized["app-proxy-enable"] ?: normalized["per-app-proxy-enable"])
            if (enable == "0" || enable.equals("false", true)) return ParseResult.Valid(ProviderApps(OFF, emptyList()))
            val rawMode = lastToken(normalized["app-proxy-mode"] ?: normalized["per-app-proxy-mode"])?.lowercase()
            var mode = when (rawMode) {
                "off" -> return ParseResult.Valid(ProviderApps(OFF, emptyList()))
                "bypass" -> BYPASS
                "on", "proxy" -> PROXY
                null, "" -> if (enable == "1" || enable.equals("true", true)) PROXY else null
                else -> return ParseResult.Invalid("Unsupported per-app-proxy-mode: $rawMode")
            }
            // Strict precedence:
            // app-proxy-list-set > per-app-proxy-list-set > app-proxy-list > per-app-proxy-list > *-list-invert.
            // This lets providers keep `app-proxy-list` for Incy while targeting Rawline with `app-proxy-list-set`.
            val directList = normalized["app-proxy-list-set"]
                ?: normalized["per-app-proxy-list-set"]
                ?: normalized["app-proxy-list"]
                ?: normalized["per-app-proxy-list"]
            val invertList = normalized["app-proxy-list-invert"] ?: normalized["per-app-proxy-list-invert"]
            val listText = directList ?: invertList
            // "All apps except the list": only invert when no direct list / list-set was supplied.
            if (directList == null && invertList != null) {
                mode = if (mode == BYPASS) PROXY else BYPASS
            }
            if (mode == null) return ParseResult.Invalid("Missing per-app-proxy mode")
            val packages = packages(listText.orEmpty(), fetch)
            // A mode without apps would put nothing (or everything) in the VPN: invalid/empty list.
            if (packages.isEmpty()) return ParseResult.Invalid("Empty or invalid per-app-proxy package list")
            return ParseResult.Valid(ProviderApps(mode, packages))
        }

        private fun decodeLenientBase64(value: String): String {
            val sb = StringBuilder(value.length)
            for (c in value) {
                when {
                    c.isWhitespace() -> Unit
                    c == '-' -> sb.append('+')
                    c == '_' -> sb.append('/')
                    else -> sb.append(c)
                }
            }
            val bytes = Base64Strict.decode(sb.toString().trimEnd('=')) ?: return ""
            return String(bytes, Charsets.UTF_8)
        }

        internal fun packages(value: String, fetch: (String) -> String): List<String> {
            var text = value.trim()
            if (text.startsWith("http://", true) || text.startsWith("https://", true)) {
                text = fetch(text)
            } else if (text.startsWith("base64:", true)) {
                decodeLenientBase64(text.substring(7)).takeIf { it.contains('.') }?.let { text = it }
            } else if (!text.contains('.') || (!text.contains(',') && !text.contains('\n') && !AppPackageMatcher.isValidEntry(text))) {
                decodeLenientBase64(text).takeIf { it.contains('.') }?.let { text = it }
            }
            return text.split(',', '\n', '\r', ';', ' ', '\t').map { it.trim() }.filter { AppPackageMatcher.isValidEntry(it) }.distinct()
        }

        internal fun download(url: String, identity: RequestIdentity? = null): String {
            val options = if (identity != null) {
                HttpGetOptions(
                    userAgent = identity.userAgent,
                    headers = listOf("Accept" to "*/*") + identity.headers(),
                    maxBytes = 256L * 1024,
                    timeoutSeconds = identity.timeoutSeconds.coerceAtLeast(15),
                    allowInsecure = identity.allowInsecureRequests,
                    tlsVersion = identity.tlsVersion,
                    http2 = identity.httpVersion != SubHttpVersion.HTTP11,
                )
            } else {
                HttpGetOptions(
                    userAgent = RequestIdentity.defaultUserAgent(),
                    headers = listOf("Accept" to "*/*"),
                    maxBytes = 256L * 1024,
                    timeoutSeconds = 15,
                    tlsVersion = SubTlsVersion.AUTO,
                )
            }
            val response = httpGet(url, options)
            if (!response.ok) {
                Logs.w("per-app-proxy-list: ${response.error}")
                return ""
            }
            return String(response.data, Charsets.UTF_8)
        }
    }
}
