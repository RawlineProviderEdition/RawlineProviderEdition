@file:Suppress("SpellCheckingInspection")

package app.rawline.mobile.ktx

import app.rawline.mobile.BuildConfig
import app.rawline.mobile.Key
import app.rawline.mobile.R
import app.rawline.mobile.SagerNet
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.database.SubTlsVersion
import app.rawline.mobile.policy.SubscriptionAccessPolicy
import moe.matsuri.nb4a.utils.NGUtil
import okhttp3.ConnectionSpec
import okhttp3.Credentials
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import okhttp3.TlsVersion
import okio.Buffer
import java.io.IOException
import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

const val LOCALHOST = "127.0.0.1"

class HttpFetchResult(val body: String, private val headers: Headers) {
    fun header(name: String): String = headers[name] ?: ""
}

/** Locked to the app's default user agent in Provider Edition. */
fun appUserAgent(): String = USER_AGENT

/**
 * The mixed inbound as the app's HTTP proxy. sing-box closes a connection without credentials instead of answering 407,
 * so they go with the first request: for https through the CONNECT (OkHttp's preemptive proxy authentication), for
 * plain http on the request itself, which only the proxy reads.
 */
fun useAppHttpProxy(builder: OkHttpClient.Builder) {
    builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(appProxyHost(), DataStore.inboundHttpPort)))
    val managedRunning = isRunningGroupManaged()
    if (!managedRunning && !DataStore.effectiveInboundAuth) return
    val user = if (managedRunning) DataStore.managedListenerUser else DataStore.listenerUser
    val pass = if (managedRunning) DataStore.managedListenerPass() else DataStore.listenerPass
    val credential = Credentials.basic(user, pass)
    builder.proxyAuthenticator(object : okhttp3.Authenticator {
        override fun authenticate(route: Route?, response: Response): Request? {
            if (response.request.header("Proxy-Authorization") != null) return null
            return response.request.newBuilder().header("Proxy-Authorization", credential).build()
        }
    })
    builder.addInterceptor { chain ->
        val request = chain.request()
        chain.proceed(if (request.isHttps) request else request.newBuilder().header("Proxy-Authorization", credential).build())
    }
}

private fun isRunningGroupManaged(): Boolean = runCatching {
    val profileId = DataStore.currentProfile.takeIf { it > 0L } ?: return@runCatching false
    val groupId = SagerDatabase.proxyDao.getById(profileId)?.groupId ?: return@runCatching false
    val group = SagerDatabase.groupDao.getById(groupId)
    SubscriptionAccessPolicy.isManaged(group)
}.getOrDefault(false)

/** The mixed inbound as the app reaches it: TUN mode always listens on loopback (ConfigGenerator.buildInboundSection). */
fun appProxyHost(): String =
    if (DataStore.serviceMode == Key.MODE_VPN) LOCALHOST else DataStore.inboundAddress.let { if (it == "::") LOCALHOST else it }

/** App requests use the mixed inbound with net_use_proxy or in proxy service mode (HTTPRequestHelper.cpp:26). */
fun appRequestsViaProxy(): Boolean = DataStore.netUseProxy || DataStore.serviceMode == Key.MODE_PROXY

/**
 * Whether an app request that would use the proxy fails while no profile runs: only with net_use_proxy (or a
 * request that asks for the proxy itself). The proxy service mode alone goes direct then.
 */
fun appRequestsNeedProxy(useProxy: Boolean = false): Boolean = useProxy || DataStore.netUseProxy

// App-internal HTTP (subscriptions, update check): through the mixed inbound when [viaProxy] and the service is
// connected, direct otherwise. The main process never loads the core.
fun newHttpClient(
    viaProxy: Boolean = true,
    allowInsecure: Boolean = false,
    restrictTls13: Boolean = false,
    timeoutSeconds: Long = 30,
): OkHttpClient {
    val builder = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request=chain.request()
            chain.proceed(if(request.header("User-Agent")!=null) request
                else request.newBuilder().header("User-Agent",appUserAgent()).build())
        }
        .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
    if (viaProxy && DataStore.serviceState.connected) {
        builder.proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress(LOCALHOST, DataStore.inboundSocksPort)))
        if (DataStore.effectiveInboundAuth || isRunningGroupManaged()) SocksAuthenticator.install()
    }
    if (restrictTls13) {
        builder.connectionSpecs(
            listOf(
                ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS)
                    .tlsVersions(TlsVersion.TLS_1_3)
                    .build(),
                ConnectionSpec.CLEARTEXT,
            )
        )
    }
    if (allowInsecure) {
        val trustManager = TrustAllManager
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(trustManager), SecureRandom())
        builder.sslSocketFactory(sslContext.socketFactory, trustManager)
        builder.hostnameVerifier { _, _ -> true }
    }
    return builder.build()
}

fun fetchText(
    url: String,
    userAgent: String = appUserAgent(),
    viaProxy: Boolean = true,
    allowInsecure: Boolean = DataStore.netInsecure,
    restrictTls13: Boolean = false,
): HttpFetchResult {
    val request = Request.Builder().url(url).header("User-Agent", userAgent).build()
    newHttpClient(viaProxy, allowInsecure, restrictTls13).newCall(request).execute().use { response ->
        if (!response.isSuccessful) error("HTTP ${response.code}")
        return HttpFetchResult(response.body?.string().orEmpty(), response.headers)
    }
}

/** HttpGetOptions (HTTPRequestHelper.hpp): [maxBytes] 0 = no cap; [headers] are sent raw after the user agent. */
class HttpGetOptions(
    @JvmField val userAgent: String = "",
    @JvmField val headers: List<Pair<String, String>> = emptyList(),
    @JvmField val maxBytes: Long = 0L,
    @JvmField val useProxy: Boolean = false,
    @JvmField val timeoutSeconds: Int = 10,
    @JvmField val allowInsecure: Boolean = false,
    /** Android extra: appTLSVersion "1.3" allows TLS 1.3 only while [tlsVersion] is AUTO. */
    @JvmField val restrictTls13: Boolean = DataStore.appTLSVersion == "1.3",
    /** tlsProtocol: AUTO offers the platform's versions, TLS12 / TLS13 only that one. */
    @JvmField val tlsVersion: SubTlsVersion = SubTlsVersion.AUTO,
    /** http2: false speaks HTTP/1.1 only. */
    @JvmField val http2: Boolean = true,
)

/** HTTPResponse: [error] is empty on success; [data] also holds the body of an HTTP error status. */
class HttpGetResponse(@JvmField val data: ByteArray, private val headers: Headers?, @JvmField val error: String,
                      @JvmField val finalUrl: String = "") {
    val ok: Boolean get() = error.isEmpty()

    /** GetHeader: case-insensitive, preferring the last non-blank value when duplicate headers exist, "" when absent. */
    fun header(name: String): String =
        headers?.values(name)?.lastOrNull { it.isNotBlank() } ?: headers?.get(name) ?: ""

    /** All values for [name] (case-insensitive). */
    fun headerValues(name: String): List<String> = headers?.values(name).orEmpty()
}

private const val MAX_REDIRECTS = 20

/**
 * NetworkRequestHelper::HttpGet (HTTPRequestHelper.cpp:25-91): 10 s connect/inactivity timeouts, redirects followed
 * except from https to http, net_insecure, the user agent (options or user_agent2 / the app default), a body cap.
 * While a profile runs the request goes through the mixed inbound as an HTTP proxy in either service mode, as the
 * desktop's requests reach its tunnel (the app is outside its own TUN, the desktop GUI inside). While none runs it
 * fails with net_use_proxy or useProxy and goes direct otherwise ([appRequestsNeedProxy]).
 * Blocking: call it off the main thread.
 */
fun httpGet(url: String, options: HttpGetOptions = HttpGetOptions()): HttpGetResponse {
    val tlsVersion = if (options.tlsVersion == SubTlsVersion.AUTO && options.restrictTls13) SubTlsVersion.TLS13
    else options.tlsVersion
    if (tlsVersion == SubTlsVersion.TLS13 && !tls13Supported) {
        return HttpGetResponse(ByteArray(0), null, app.getString(R.string.subs_tls_unsupported))
    }
    val builder = OkHttpClient.Builder()
        .connectTimeout(options.timeoutSeconds.coerceIn(5, 300).toLong(), TimeUnit.SECONDS)
        .readTimeout(options.timeoutSeconds.coerceIn(5, 300).toLong(), TimeUnit.SECONDS)
        .writeTimeout(options.timeoutSeconds.coerceIn(5, 300).toLong(), TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
    val connected = DataStore.serviceState.connected
    if (!connected && appRequestsNeedProxy(options.useProxy)) {
        return HttpGetResponse(ByteArray(0), null, app.getString(R.string.subs_request_proxy_no_profile))
    }
    if (connected) {
        useAppHttpProxy(builder)
    }
    when (tlsVersion) {
        SubTlsVersion.AUTO -> Unit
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
    }
    if (!options.http2) builder.protocols(listOf(Protocol.HTTP_1_1))
    if (DataStore.netInsecure || options.allowInsecure) {
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(TrustAllManager), SecureRandom())
        builder.sslSocketFactory(sslContext.socketFactory, TrustAllManager)
        builder.hostnameVerifier { _, _ -> true }
    }
    val client = builder.build()

    val headers = Headers.Builder()
        .addUnsafeNonAscii("User-Agent", options.userAgent.ifEmpty { appUserAgent() })
    for ((name, value) in options.headers) headers.addUnsafeNonAscii(name, value)
    val requestHeaders = headers.build()

    try {
        var target = url.toHttpUrl()
        // OkHttp keeps a URL's (decoded) userinfo but never sends it.
        var authorization: String? = null
        if (target.username.isNotEmpty() || target.password.isNotEmpty()) {
            authorization = Credentials.basic(target.username, target.password, Charsets.UTF_8)
            target = target.newBuilder().username("").password("").build()
        }
        var redirects = 0
        while (true) {
            val request = Request.Builder().url(target).headers(requestHeaders)
                .apply { authorization?.let { header("Authorization", it) } }
                .build()
            val response = client.newCall(request).execute()
            if (response.isRedirect) {
                val location = response.header("Location")?.let { target.resolve(it) }
                if (location != null) {
                    response.close()
                    // NoLessSafeRedirectPolicy
                    if (target.isHttps && !location.isHttps) {
                        return HttpGetResponse(ByteArray(0), null, app.getString(R.string.subs_insecure_redirect))
                    }
                    if (++redirects > MAX_REDIRECTS) {
                        return HttpGetResponse(ByteArray(0), null, app.getString(R.string.subs_too_many_redirects))
                    }
                    // Like OkHttp's own redirects: the credentials never follow a hop to another scheme, host or port.
                    if (location.scheme != target.scheme || location.host != target.host || location.port != target.port) {
                        authorization = null
                    }
                    target = location
                    continue
                }
            }
            response.use {
                val body = readCapped(it, options.maxBytes)
                    ?: return HttpGetResponse(
                        ByteArray(0), it.headers,
                        app.getString(R.string.subs_response_too_large, options.maxBytes / (1024 * 1024)),
                    )
                val error = if (it.isSuccessful) "" else app.getString(
                    R.string.subs_http_error, target.toString(), "${it.code} ${it.message}".trim(),
                )
                return HttpGetResponse(body, it.headers, error, target.toString())
            }
        }
    } catch (e: Exception) {
        return HttpGetResponse(ByteArray(0), null, e.readableMessage)
    }
}

/**
 * A core runs connected. The :bg process asks its own service; the main process keeps the state the service
 * connection reported.
 */
fun serviceConnected(): Boolean = DataStore.baseService?.data?.state?.connected ?: DataStore.serviceState.connected

/**
 * True when either this app's VPN service is connected OR another VPN app owns an active Android VPN transport
 * (whose FakeDNS resolver can legitimately return synthetic ULA/CGNAT addresses such as `fc00::/18`).
 */
fun hasActiveVpnTransport(): Boolean {
    if (serviceConnected()) return true
    return runCatching {
        val cm = SagerNet.connectivity
        val active = cm.activeNetwork
        if (active != null && cm.getNetworkCapabilities(active)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true) {
            return@runCatching true
        }
        @Suppress("DEPRECATION")
        cm.allNetworks.any { network ->
            cm.getNetworkCapabilities(network)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }.getOrDefault(false)
}

/**
 * A client for app requests that stream their body: [httpGet]'s setup (net_insecure, app_tls_version, the mixed inbound
 * as an HTTP proxy when [viaProxy] and it exists) with OkHttp following redirects itself. Blocking calls.
 */
fun appHttpClient(viaProxy: Boolean, timeoutSeconds: Long = 30): OkHttpClient {
    val builder = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request=chain.request()
            chain.proceed(if(request.header("User-Agent")!=null) request
                else request.newBuilder().header("User-Agent",appUserAgent()).build())
        }
        .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
    if (viaProxy) {
        useAppHttpProxy(builder)
    }
    if (DataStore.appTLSVersion == "1.3") {
        builder.connectionSpecs(
            listOf(
                ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS).tlsVersions(TlsVersion.TLS_1_3).build(),
                ConnectionSpec.CLEARTEXT,
            )
        )
    }
    if (DataStore.netInsecure) {
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(TrustAllManager), SecureRandom())
        builder.sslSocketFactory(sslContext.socketFactory, TrustAllManager)
        builder.hostnameVerifier { _, _ -> true }
    }
    return builder.build()
}

/** The body, or null once it exceeds [maxBytes] (0 = no cap). */
private fun readCapped(response: Response, maxBytes: Long): ByteArray? {
    val body = response.body ?: return ByteArray(0)
    if (maxBytes > 0 && body.contentLength() > maxBytes) return null
    val buffer = Buffer()
    val source = body.source()
    while (source.read(buffer, 64 * 1024L) != -1L) {
        if (maxBytes > 0 && buffer.size > maxBytes) return null
    }
    return buffer.readByteArray()
}

// java.net's SOCKS5 client only takes credentials from the process-wide Authenticator.
private object SocksAuthenticator : Authenticator() {
    private val installed = AtomicBoolean(false)

    fun install() {
        if (installed.compareAndSet(false, true)) setDefault(this)
    }

    override fun getPasswordAuthentication(): PasswordAuthentication? {
        if (requestingProtocol?.startsWith("SOCKS", ignoreCase = true) != true) return null
        if (requestingHost != LOCALHOST && requestingSite?.isLoopbackAddress != true) return null
        val managedRunning = isRunningGroupManaged()
        val user = if (managedRunning) DataStore.managedListenerUser else DataStore.listenerUser
        val pass = if (managedRunning) DataStore.managedListenerPass() else DataStore.listenerPass
        return PasswordAuthentication(user, pass.toCharArray())
    }
}

/** QSslSocket::isProtocolSupported(TlsV1_3): Android 10 and later. */
private val tls13Supported: Boolean by lazy {
    runCatching { "TLSv1.3" in SSLContext.getDefault().supportedSSLParameters.protocols }.getOrDefault(false)
}

@Suppress("CustomX509TrustManager", "TrustAllX509TrustManager")
private object TrustAllManager : X509TrustManager {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
}

fun String.isIpAddress(): Boolean {
    return NGUtil.isIpv4Address(this) || NGUtil.isIpv6Address(this)
}

fun mkPort(): Int {
    val socket = Socket()
    socket.reuseAddress = true
    socket.bind(InetSocketAddress(0))
    val port = socket.localPort
    socket.close()
    return port
}

/** Whether a listener could bind [port] on loopback now; SO_REUSEADDR like the core's, so TIME_WAIT does not count. */
fun isLoopbackPortFree(port: Int): Boolean = try {
    ServerSocket().use {
        it.reuseAddress = true
        it.bind(InetSocketAddress(LOCALHOST, port))
    }
    true
} catch (_: IOException) {
    false
}

const val USER_AGENT = "RawlineMobile/" + BuildConfig.VERSION_NAME + " (Android)"
