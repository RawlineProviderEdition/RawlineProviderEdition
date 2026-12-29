package app.rawline.mobile.outbound.types

import app.rawline.mobile.R
import app.rawline.mobile.outbound.BuildContext
import app.rawline.mobile.outbound.import.ClashProxy
import app.rawline.mobile.outbound.BuildResult
import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.QtStrings
import app.rawline.mobile.outbound.common.Tls
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.json.JsonValues
import app.rawline.mobile.outbound.link.Base64Strict
import app.rawline.mobile.outbound.link.Hosts
import app.rawline.mobile.outbound.link.LinkBuilder
import app.rawline.mobile.outbound.link.LinkCodec
import app.rawline.mobile.outbound.link.LinkParser
import app.rawline.mobile.validation.Issue
import app.rawline.mobile.validation.ParseDiag
import app.rawline.mobile.validation.Severity
import app.rawline.mobile.validation.Validation
import app.rawline.mobile.validation.acceptOptional
import app.rawline.mobile.validation.addIssue
import app.rawline.mobile.validation.vtr

/** The Checks of http.h. */
object HttpChecks {
    @JvmField
    val VERSIONS: List<String> = listOf("0", "1", "2", "3")

    /** The core sends Proxy-Authorization only when a user name is set. */
    @JvmStatic
    fun httpAuth(username: String, password: String): String {
        if (password.isEmpty() || username.isNotEmpty()) return ""
        return vtr(R.string.validation_socks_username_missing)
    }

    /** HTTP/3 and HTTP/2 without fallback need TLS, and only HTTP/1.1 sends a path or a Host header. */
    @JvmStatic
    fun httpVersion(version: Int, fallback: Boolean, tls: Boolean, path: String, headers: List<String>): String {
        if (version == 3 && !tls) return vtr(R.string.validation_http_version_tls)
        if (version == 2 && !fallback && !tls) return vtr(R.string.validation_http2_version_tls)
        val host = headers.filterIndexed { i, _ -> i % 2 == 0 }.any { it.equals("host", ignoreCase = true) }
        if ((version == 2 || version == 3) && (path.isNotEmpty() || host)) return vtr(R.string.validation_http_version_path)
        return ""
    }
}

/** http (include/configs/outbounds/http.h, src/configs/outbounds/http.cpp). */
class Http : Outbound("http") {
    @JvmField var username: String = ""
    @JvmField var password: String = ""
    @JvmField var path: String = ""
    @JvmField var headers: MutableList<String> = ArrayList()
    /** 0 = HTTP/2 over TLS falling back to HTTP/1.1 (HTTP/1.1 with a path or Host header), 1, 2 or 3. */
    @JvmField var version: Int = 0
    @JvmField var disable_version_fallback: Boolean = false
    @JvmField var tls: Tls = Tls()

    override fun hasTls(): Boolean = true
    override fun getTls(): Tls = tls

    /** The import said nothing about the certificate, so "Allow insecure" was turned on for it. Not stored. */
    @JvmField var insecureAssumed: Boolean = false

    /**
     * http::StoresInsecure (http.cpp): TLS to a bare IP with no SNI, certificate or pin. An import turns "Allow insecure"
     * on there unless its source decides, and the value is always stored, so turning it off is remembered.
     */
    fun storesInsecure(): Boolean = tls.enabled && Hosts.isIpAddress(server) && tls.server_name.isEmpty() && tls.exportToJson().let {
        !it.contains("certificate") && !it.contains("certificate_path") && !it.contains("certificate_sha256") && !it.contains("certificate_public_key_sha256")
    }

    private fun assumeInsecure() {
        tls.insecure = true
        insecureAssumed = true
    }

    /** For an import, never for a stored profile: a profile saved without the value has the check on. */
    fun assumeInsecureUnlessStated(source: JsonObject) {
        if (storesInsecure() && !source.obj("tls").contains("insecure")) assumeInsecure()
    }

    /** http::ParseFromLink (http.cpp). */
    override fun parseFromLink(link: String): Boolean {
        val url = LinkParser.parse(link)
        if (!url.isValid) return false
        // A web page is not a proxy: subscriptions also list their site or support links, which became HTTP profiles.
        // A proxy link has no page path (its HTTP path goes in ?path=) and names a port, credentials or a profile name.
        if (url.path.isNotEmpty() && url.path != "/") return false
        if (url.port == -1 && url.userName.isEmpty() && url.password.isEmpty() && url.fragment.isNullOrEmpty()) return false
        val q = url.query
        super.parseFromLink(url)
        username = url.userName
        password = url.password
        // v2rayN base64s "user:pass" into the username; a plain name like "user" is valid base64 too
        if (password.isEmpty() && username.isNotEmpty()) {
            val decoded = Base64Strict.decodeToString(username)
            if (decoded.contains(':')) {
                username = QtStrings.substrBefore(decoded, ":")
                password = QtStrings.substrAfter(decoded, ":")
            }
        }
        // some providers set only the password (http://:token@host); the username must equal it
        if (username.isEmpty() && password.isNotEmpty()) username = password
        // The same names as in a MASQUE link. A wrong value refuses the link: "HTTP/3 only" must not turn into any version.
        if (q.has("http_version")) version = q.value("http_version").takeIf { it in HttpChecks.VERSIONS }?.toInt() ?: return false
        if (q.has("disable_version_fallback")) disable_version_fallback = when (q.value("disable_version_fallback")) {
            "true", "1" -> true
            "false", "0" -> false
            else -> return false
        }
        if (q.has("path")) path = q.value("path")
        val rawHeaders = q.value("headers")
        if (rawHeaders.isNotEmpty()) {
            // A comma inside a name or value stays escaped in the PrettyDecoded value, so items decode after the split.
            headers = QtStrings.split(rawHeaders, ",").mapTo(ArrayList()) { LinkCodec.decodeFully(it) }
            if (headers.size % 2 != 0) {
                ParseDiag.warn("headers", vtr(R.string.validation_http_headers_unpaired))
                headers = ArrayList()
            }
        }
        if (url.scheme == "https" || q.value("security") == "tls") {
            tls.parseFromLink(url)
            tls.enabled = true
            if (storesInsecure() && !q.has("allowInsecure") && !q.has("allow_insecure") && !q.has("insecure")) assumeInsecure()
        }
        if (serverPort == 0) serverPort = if (tls.enabled) 443 else 80
        return true
    }

    /** http::ParseFromClash (http.cpp). */
    override fun parseFromClash(node: JsonObject): Boolean {
        val proxy = ClashProxy(node)
        if (proxy.type != "http") return false
        baseParseFromClash(proxy)
        username = proxy.string("username")
        password = proxy.string("password")
        tls.parseFromClash(node, clashTlsOn(proxy))
        return true
    }

    /** http::ParseFromJson (http.cpp). */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty() || obj.string("type") != "http") return false
        super.parseFromJson(obj)
        if (obj.contains("username")) username = obj.string("username")
        if (obj.contains("password")) password = obj.string("password")
        if (obj.contains("path")) path = obj.string("path")
        if (obj.contains("headers") && obj.isObject("headers")) headers = JsonValues.objectToPairList(obj.obj("headers"))
        if (obj.contains("version")) {
            val value = obj.int("version")
            val text = value.toString()
            if (!ParseDiag.active() || acceptOptional("version", Validation.oneOf(text, HttpChecks.VERSIONS), text)) version = value
        }
        if (obj.contains("disable_version_fallback")) disable_version_fallback = obj.bool("disable_version_fallback")
        if (obj.contains("tls")) {
            tls.parseFromJson(obj.obj("tls"))
            if (ParseDiag.active()) assumeInsecureUnlessStated(obj)
        }
        return true
    }

    /** http::ExportToLink (http.cpp). */
    override fun exportToLink(): String {
        val url = LinkBuilder(if (tls.enabled) "https" else "http")
        url.host = server
        url.port = serverPort
        if (name.isNotEmpty()) url.fragment = name
        if (username.isNotEmpty()) url.setUserName(username)
        if (password.isNotEmpty()) url.setPassword(password)
        if (path.isNotEmpty()) url.addQueryItem("path", path)
        // Bare commas separate the items, so a comma inside one goes out as %2C.
        if (headers.isNotEmpty()) {
            url.addQueryItemPercentEncoded("headers", headers.joinToString(",") { LinkCodec.encodeQueryPart(it).replace(",", "%2C") })
        }
        if (version != 0) url.addQueryItem("http_version", version.toString())
        if (disable_version_fallback) url.addQueryItem("disable_version_fallback", "true")
        url.addQueryItems(tls.exportToLink())
        if (storesInsecure() && !tls.insecure) url.addQueryItem("allowInsecure", "false")
        url.addQueryItems(baseLinkQuery())
        return url.build()
    }

    /** http::ExportToJson (http.cpp). */
    override fun exportToJson(): JsonObject {
        val obj = JsonObject()
        obj["type"] = "http"
        obj.merge(baseExportToJson())
        if (username.isNotEmpty()) obj["username"] = username
        if (password.isNotEmpty()) obj["password"] = password
        if (path.isNotEmpty()) obj["path"] = path
        val headerObj = JsonValues.pairListToObject(headers)
        if (headerObj.isNotEmpty()) obj["headers"] = headerObj
        if (version != 0) obj["version"] = version
        if (disable_version_fallback) obj["disable_version_fallback"] = true
        val tlsObj = tls.exportToJson()
        if (tlsObj.isNotEmpty()) {
            if (storesInsecure()) tlsObj["insecure"] = tls.insecure
            obj["tls"] = tlsObj
        }
        return obj
    }

    /** http::Build (http.cpp). */
    override fun build(ctx: BuildContext): BuildResult {
        val obj = JsonObject()
        obj["type"] = "http"
        obj.merge(baseBuild(ctx))
        if (username.isNotEmpty()) obj["username"] = username
        if (password.isNotEmpty()) obj["password"] = password
        if (path.isNotEmpty()) obj["path"] = path
        val headerObj = JsonValues.pairListToObject(headers)
        if (headerObj.isNotEmpty()) obj["headers"] = headerObj
        if (version != 0) obj["version"] = version
        if (disable_version_fallback) obj["disable_version_fallback"] = true
        val tlsObj = tls.build(ctx)
        // HTTP/3 dials through qtls, which takes neither uTLS nor REALITY.
        if (version == 3) {
            tlsObj.remove("utls")
            tlsObj.remove("reality")
        }
        if (tlsObj.isNotEmpty()) obj["tls"] = tlsObj
        return BuildResult(obj)
    }

    /** http::DisplayType (http.cpp). */
    override fun displayType(): String = if (tls.enabled) "HTTPS" else "HTTP"

    /** http::Validate (http.cpp). */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        issues.addIssue(Severity.Warning, "password", HttpChecks.httpAuth(username, password))
        val versionText = version.toString()
        issues.addIssue(Severity.Error, "version", Validation.oneOf(versionText, HttpChecks.VERSIONS), versionText)
        issues.addIssue(Severity.Error, "version", HttpChecks.httpVersion(version, !disable_version_fallback, tls.enabled, path, headers))
    }

    companion object {
        /** Subscription::CertificateCheckKey (GroupUpdater.cpp): the proxies by IP whose certificate is checked. */
        @JvmStatic
        fun checkedProxies(previous: Collection<Outbound>): Set<String> = previous.filterIsInstance<Http>()
            .filter { it.storesInsecure() && !it.tls.insecure }.mapTo(HashSet()) { it.exportIdentity().toCompact() }

        /** Subscription::PreserveCertificateCheck: an update leaves the check on unless the subscription itself decides. */
        @JvmStatic
        fun preserveCertificateCheck(incoming: Outbound, checked: Set<String>) {
            if (incoming is Http && incoming.insecureAssumed && incoming.exportIdentity().toCompact() in checked) incoming.tls.insecure = false
        }
    }
}
