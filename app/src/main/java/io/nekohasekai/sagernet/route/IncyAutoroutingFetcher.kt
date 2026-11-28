package app.rawline.mobile.route

import app.rawline.mobile.database.SubHttpVersion
import app.rawline.mobile.database.SubTlsVersion
import app.rawline.mobile.group.RequestIdentity
import app.rawline.mobile.ktx.appHttpClient
import app.rawline.mobile.ktx.hasActiveVpnTransport
import app.rawline.mobile.ktx.serviceConnected
import app.rawline.mobile.outbound.json.JsonObject
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.TlsVersion
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Safe parser and remote HTTPS JSON fetcher for INCY autorouting directives:
 *   `autorouting: incy://autorouting/onadd/https://plainraw.com/json/e7192f46b437`
 *
 * Security invariants:
 * - HTTPS only (rejects http://, file://, content://, ftp://, etc.).
 * - Manual redirect handling: forbids HTTP downgrades and re-validates every hop + final destination.
 * - Rejects loopback, link-local, RFC1918 private, CGNAT, IPv6 ULA, multicast, and unspecified destinations.
 * - Enforces connect/read/call timeouts, HTTP 2xx, and a strict 2 MiB streaming response limit.
 * - Validates JSON structure and routing profile semantics before returning success.
 * - Redacts path/query/fragment tokens from URLs before logging or returning error messages.
 */
object IncyAutoroutingFetcher {

    const val HEADER_AUTOROUTING = "autorouting"
    const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
    const val MAX_REDIRECTS = 5
    const val CONNECT_TIMEOUT_SECONDS = 15L
    const val READ_TIMEOUT_SECONDS = 15L
    const val CALL_TIMEOUT_SECONDS = 30L

    enum class Action { ADD, ONADD, OFF }

    data class Directive(
        val action: Action,
        val remoteUrl: String?,
    )

    data class HttpResponse(
        val code: Int,
        val location: String? = null,
        val body: ByteArray = ByteArray(0),
        val truncated: Boolean = false,
    )

    fun interface HttpTransport {
        fun get(url: String): HttpResponse
    }

    sealed class FetchResult {
        data class Success(val document: JsonObject, val finalUrl: String) : FetchResult()
        data class Failure(val reason: String) : FetchResult()
    }

    private val LINK_PREFIX = Regex("^(?:incy|happ)://autorouting/(add|onadd|off)(?:(?:/|\\?url=)(.*))?$", RegexOption.IGNORE_CASE)
    private val REMOTE_ROUTING_LINK = Regex(
        "^(?:incy|happ)://routing/(add|onadd)(?:/|\\?url=)((?:https://|https%3a%2f%2f).*)$",
        RegexOption.IGNORE_CASE,
    )
    private val LITERAL_IPV4 = Regex("^\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$")

    /** Case-insensitive `autorouting` header lookup over an arbitrary header map. */
    fun parseAutoroutingHeader(headers: Map<String, String>): String =
        headers.entries.firstOrNull { it.key.equals(HEADER_AUTOROUTING, ignoreCase = true) }?.value?.trim().orEmpty()

    /** Reads the `autorouting` header via a case-insensitive accessor (e.g. OkHttp `Headers::get`). */
    fun readAutoroutingHeader(header: (String) -> String): String = header(HEADER_AUTOROUTING).trim()

    /** True if [text] is an `incy://autorouting/...`, `happ://autorouting/...`, or remote HTTPS `routing` link. */
    fun isAutoroutingLink(text: String): Boolean {
        val trimmed = text.trim()
        return LINK_PREFIX.matches(trimmed) || REMOTE_ROUTING_LINK.matches(trimmed)
    }

    /**
     * Parses an `incy://autorouting/<action>/<nested-https-url>` (or `happ://autorouting/...`, remote HTTPS
     * `(happ|incy)://routing/(add|onadd)/https://...`, or bare `https://...`) directive without mis-splitting
     * the nested URL on `:` or `/`. Supports raw and percent-encoded nested HTTPS URLs.
     */
    fun parseDirective(text: String): Directive {
        val trimmed = text.trim()
        require(trimmed.length <= 8192) { "INCY autorouting directive is too long" }
        if (trimmed.startsWith("https://", ignoreCase = true)) {
            val uri = parseAndValidateScheme(trimmed)
            return Directive(Action.ONADD, uri.toASCIIString())
        }
        val match = LINK_PREFIX.matchEntire(trimmed) ?: REMOTE_ROUTING_LINK.matchEntire(trimmed)
            ?: throw IllegalArgumentException("Invalid INCY autorouting directive")
        val action = when (match.groupValues[1].lowercase()) {
            "onadd" -> Action.ONADD
            "add" -> Action.ADD
            "off" -> return Directive(Action.OFF, null)
            else -> throw IllegalArgumentException("Unsupported INCY autorouting action")
        }
        val rawTarget = match.groupValues[2].trim()
        require(rawTarget.isNotEmpty()) { "INCY autorouting URL is missing" }
        val decodedTarget = if (rawTarget.startsWith("https%3a%2f%2f", ignoreCase = true) ||
            rawTarget.startsWith("http%3a%2f%2f", ignoreCase = true)
        ) {
            URLDecoder.decode(rawTarget.replace("+", "%2B"), "UTF-8").trim()
        } else {
            rawTarget
        }
        val uri = parseAndValidateScheme(decodedTarget)
        return Directive(action, uri.toASCIIString())
    }

    private val URL_IN_TEXT = Regex("""[A-Za-z][A-Za-z0-9+.\-]*://[^\s"'<>]+""")

    /** Redacts path, query, and fragment tokens so remote autorouting secrets never appear in logs. */
    fun redactUrlForLog(url: String): String = runCatching {
        val uri = URI(url.trim())
        val scheme = uri.scheme?.lowercase() ?: "https"
        val host = uri.host?.takeIf { it.isNotBlank() } ?: "[redacted-host]"
        val portSuffix = if (uri.port > 0 && uri.port != 443) ":${uri.port}" else ""
        "$scheme://$host$portSuffix/[redacted]"
    }.getOrDefault("[redacted-url]")

    /** Redacts any embedded URLs inside exception text so tokens/paths never leak in logs or UI messages. */
    private fun redactExceptionDetail(e: Exception): String {
        val raw = e.message?.trim().orEmpty()
        if (raw.isEmpty()) return e.javaClass.simpleName
        val safe = URL_IN_TEXT.replace(raw) { redactUrlForLog(it.value) }.take(140)
        return "${e.javaClass.simpleName}: $safe"
    }

    /** Parses a literal IPv4 or IPv6 host string without performing DNS resolution, or returns null for hostnames. */
    private fun parseLiteralIpOrNull(host: String): InetAddress? {
        val unbracketed = host.removePrefix("[").removeSuffix("]")
        val isLiteral = LITERAL_IPV4.matches(unbracketed) || ':' in unbracketed
        if (!isLiteral) return null
        return runCatching { InetAddress.getByName(unbracketed) }.getOrNull()
    }

    /** Validates syntax, strict HTTPS scheme, and rejects localhost/literal private IPs (no DNS lookup). */
    fun parseAndValidateScheme(url: String): URI {
        val trimmed = url.trim()
        require(trimmed.isNotEmpty()) { "Remote URL is empty" }
        require(trimmed.none { it.isWhitespace() || it.code < 0x20 }) { "Remote URL contains illegal characters" }
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid remote URL syntax")
        }
        val scheme = uri.scheme?.lowercase().orEmpty()
        require(scheme == "https") { "Only HTTPS URLs are permitted (got ${scheme.ifEmpty { "none" }})" }
        val host = uri.host?.trim().orEmpty()
        require(host.isNotEmpty()) { "Remote HTTPS URL is missing a host" }
        require(uri.rawUserInfo.isNullOrEmpty()) { "Remote HTTPS URL must not embed credentials" }
        val lowerHost = host.lowercase().trimEnd('.')
        require(lowerHost != "localhost" && !lowerHost.endsWith(".localhost") && !lowerHost.endsWith(".local")) {
            "Localhost destinations are not permitted"
        }
        parseLiteralIpOrNull(lowerHost)?.let { literalIp ->
            require(isPublicAddress(literalIp)) {
                "Blocked non-public destination for ${redactUrlForLog(trimmed)}"
            }
        }
        return uri
    }

    /** Returns true iff [address] is a globally routable public IP (rejecting loopback, private, link-local, ULA, CGNAT, etc.). */
    fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return false
        }
        val bytes = address.address
        if (address is Inet4Address && bytes.size == 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            // 0.0.0.0/8 ("this network"), 10.0.0.0/8, 100.64.0.0/10 (CGNAT), 127.0.0.0/8,
            // 169.254.0.0/16, 172.16.0.0/12, 192.168.0.0/16, 224.0.0.0/4+, 255.255.255.255
            if (b0 == 0 || b0 == 10 || b0 == 127 || b0 >= 224) return false
            if (b0 == 100 && b1 in 64..127) return false
            if (b0 == 169 && b1 == 254) return false
            if (b0 == 172 && b1 in 16..31) return false
            if (b0 == 192 && b1 == 168) return false
            return true
        }
        if (address is Inet6Address && bytes.size == 16) {
            val first = bytes[0].toInt() and 0xFF
            // Unique Local Address fc00::/7
            if ((first and 0xFE) == 0xFC) return false
            // IPv4-mapped IPv6 ::ffff:0:0/96 -> validate embedded IPv4 address.
            val isV4Mapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
                (bytes[10].toInt() and 0xFF) == 0xFF &&
                (bytes[11].toInt() and 0xFF) == 0xFF
            if (isV4Mapped) {
                val v4 = InetAddress.getByAddress(bytes.copyOfRange(12, 16))
                return isPublicAddress(v4)
            }
            return true
        }
        return false
    }

    /**
     * Validates HTTPS scheme, host safety, and (unless [skipDnsCheck] is true because the request runs through an
     * active VPN where local DNS returns FakeIP `fc00::/18` or ISP-poisoned answers) that at least one resolved IP
     * is a globally routable public address. Literal non-public IPs and localhost are ALWAYS blocked.
     */
    fun validateRemoteHttpsUrl(
        url: String,
        resolveHost: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
        skipDnsCheck: Boolean = false,
    ): URI {
        val uri = parseAndValidateScheme(url)
        if (skipDnsCheck) return uri
        val host = uri.host!!
        val addresses = try {
            resolveHost(host)
        } catch (_: Exception) {
            throw IllegalArgumentException("Failed to resolve host for ${redactUrlForLog(url)}")
        }
        require(addresses.isNotEmpty()) { "Host did not resolve to any address for ${redactUrlForLog(url)}" }
        require(addresses.any { isPublicAddress(it) }) {
            "Blocked non-public destination for ${redactUrlForLog(url)}"
        }
        return uri
    }

    /**
     * Fetches and validates an INCY autorouting JSON document over HTTPS with manual redirect checking,
     * public-IP verification on every hop, size bounds, and full profile validation before returning success.
     */
    fun fetchValidatedDocument(
        initialUrl: String,
        transport: HttpTransport = defaultTransport(),
        resolveHost: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
        maxBytes: Int = MAX_RESPONSE_BYTES,
        maxRedirects: Int = MAX_REDIRECTS,
        skipDnsCheck: Boolean = false,
    ): FetchResult {
        var currentUri = try {
            validateRemoteHttpsUrl(initialUrl, resolveHost, skipDnsCheck)
        } catch (e: Exception) {
            return FetchResult.Failure(e.message ?: "Invalid autorouting URL")
        }

        var hops = 0
        while (true) {
            val currentUrl = currentUri.toASCIIString()
            val response = try {
                transport.get(currentUrl)
            } catch (e: Exception) {
                return FetchResult.Failure("Failed to fetch ${redactUrlForLog(currentUrl)}: ${redactExceptionDetail(e)}")
            }

            if (response.code in listOf(301, 302, 303, 307, 308)) {
                if (hops >= maxRedirects) {
                    return FetchResult.Failure("Too many redirects fetching ${redactUrlForLog(currentUrl)}")
                }
                val location = response.location?.trim().orEmpty()
                if (location.isEmpty()) {
                    return FetchResult.Failure("Redirect missing Location header from ${redactUrlForLog(currentUrl)}")
                }
                val resolved = try {
                    currentUri.resolve(location).toASCIIString()
                } catch (_: Exception) {
                    return FetchResult.Failure("Invalid redirect target from ${redactUrlForLog(currentUrl)}")
                }
                currentUri = try {
                    validateRemoteHttpsUrl(resolved, resolveHost, skipDnsCheck)
                } catch (e: Exception) {
                    return FetchResult.Failure(e.message ?: "Blocked redirect destination")
                }
                hops++
                continue
            }

            if (response.code !in 200..299) {
                return FetchResult.Failure("HTTP ${response.code} from ${redactUrlForLog(currentUrl)}")
            }
            if (response.truncated || response.body.size > maxBytes) {
                return FetchResult.Failure("Autorouting response exceeds size limit from ${redactUrlForLog(currentUrl)}")
            }
            if (response.body.isEmpty()) {
                return FetchResult.Failure("Empty autorouting response from ${redactUrlForLog(currentUrl)}")
            }

            val bodyText = String(response.body, Charsets.UTF_8)
            val document = try {
                ProviderRouting.parseIncyAutoroutingJson(bodyText)
            } catch (e: Exception) {
                return FetchResult.Failure("Invalid INCY autorouting JSON from ${redactUrlForLog(currentUrl)}: ${e.message}")
            }
            // Validate full profile construction before accepting so bad rules never replace last-known-good.
            val built = runCatching { ProviderRouting.profile(document, "Incy") }
            if (built.isFailure) {
                return FetchResult.Failure(
                    "Invalid INCY autorouting profile from ${redactUrlForLog(currentUrl)}: ${built.exceptionOrNull()?.message}"
                )
            }
            return FetchResult.Success(document, currentUrl)
        }
    }

    /**
     * Resolves a list of `incy://autorouting/...` links into [ProviderRouting.Command]s plus redacted warnings.
     * Injectable [transport] and [resolveHost] enable deterministic offline unit tests.
     */
    fun resolveDirectives(
        links: List<String>,
        transport: HttpTransport = defaultTransport(),
        resolveHost: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
        skipDnsCheck: Boolean = false,
    ): Pair<List<ProviderRouting.Command>, List<String>> {
        val commands = ArrayList<ProviderRouting.Command>()
        val warnings = ArrayList<String>()
        for (raw in links) {
            val directive = try {
                parseDirective(raw)
            } catch (e: Exception) {
                warnings.add(e.message ?: "Invalid INCY autorouting directive")
                continue
            }
            if (directive.action == Action.OFF) {
                commands.add(ProviderRouting.Command(provider = "Incy", activate = false, off = true, document = null))
                continue
            }
            val remoteUrl = directive.remoteUrl ?: continue
            when (val fetched = fetchValidatedDocument(remoteUrl, transport, resolveHost, skipDnsCheck = skipDnsCheck)) {
                is FetchResult.Success -> {
                    commands.add(
                        ProviderRouting.Command(
                            provider = "Incy",
                            activate = directive.action == Action.ONADD,
                            off = false,
                            document = fetched.document,
                        )
                    )
                }
                is FetchResult.Failure -> warnings.add(fetched.reason)
            }
        }
        return commands to warnings
    }

    /**
     * Production OkHttp transport with disabled auto-redirects, strict timeouts, streaming size enforcement,
     * public-IP DNS filtering when direct, RequestIdentity TLS/HTTP/User-Agent parity, and HTTP/1.1 retry on I/O errors.
     */
    fun defaultTransport(
        maxBytes: Int = MAX_RESPONSE_BYTES,
        identity: RequestIdentity? = null,
        viaProxy: Boolean? = null,
        skipDnsCheck: Boolean? = null,
    ): HttpTransport = HttpTransport { url ->
        val useProxy = viaProxy ?: serviceConnected()
        val skipDns = skipDnsCheck ?: (useProxy || hasActiveVpnTransport())
        val timeout = maxOf(CONNECT_TIMEOUT_SECONDS, identity?.timeoutSeconds?.coerceIn(5, 300)?.toLong() ?: CONNECT_TIMEOUT_SECONDS)
        val userAgent = identity?.userAgent?.takeIf { it.isNotBlank() } ?: RequestIdentity.defaultUserAgent()
        val forceHttp11 = identity?.httpVersion == SubHttpVersion.HTTP11

        fun buildClient(http11Only: Boolean): OkHttpClient {
            val builder = appHttpClient(useProxy, timeout)
                .newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(timeout, TimeUnit.SECONDS)
                .readTimeout(maxOf(READ_TIMEOUT_SECONDS, timeout), TimeUnit.SECONDS)
                .callTimeout(maxOf(CALL_TIMEOUT_SECONDS, timeout * 2), TimeUnit.SECONDS)
            if (!useProxy && !skipDns) {
                builder.dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val public = Dns.SYSTEM.lookup(hostname).filter(::isPublicAddress)
                        if (public.isEmpty()) throw UnknownHostException("No public IP for $hostname")
                        return public
                    }
                })
            }
            when (identity?.tlsVersion) {
                SubTlsVersion.TLS12 -> builder.connectionSpecs(
                    listOf(
                        ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS).tlsVersions(TlsVersion.TLS_1_2).build(),
                        ConnectionSpec.CLEARTEXT,
                    )
                )
                SubTlsVersion.TLS13 -> builder.connectionSpecs(
                    listOf(
                        ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS).tlsVersions(TlsVersion.TLS_1_3).build(),
                        ConnectionSpec.CLEARTEXT,
                    )
                )
                else -> Unit
            }
            if (http11Only) builder.protocols(listOf(Protocol.HTTP_1_1))
            return builder.build()
        }

        fun executeOnce(http11Only: Boolean): HttpResponse {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "application/json, text/plain, */*")
                .build()
            return buildClient(http11Only).newCall(request).execute().use { response ->
                val location = response.header("Location")
                if (response.code in listOf(301, 302, 303, 307, 308)) {
                    return@use HttpResponse(code = response.code, location = location)
                }
                val body = response.body ?: return@use HttpResponse(code = response.code, location = location)
                val contentLength = body.contentLength()
                if (contentLength > maxBytes) {
                    return@use HttpResponse(code = response.code, location = location, truncated = true)
                }
                val out = ByteArrayOutputStream()
                body.byteStream().use { input ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) {
                            return@use HttpResponse(code = response.code, location = location, truncated = true)
                        }
                        out.write(buffer, 0, read)
                    }
                }
                HttpResponse(code = response.code, location = location, body = out.toByteArray(), truncated = false)
            }
        }

        try {
            executeOnce(forceHttp11)
        } catch (firstError: IOException) {
            if (forceHttp11) throw firstError
            // Retry once over HTTP/1.1 when HTTP/2 is disrupted by middleboxes/Cloudflare DPI.
            executeOnce(http11Only = true)
        }
    }
}
