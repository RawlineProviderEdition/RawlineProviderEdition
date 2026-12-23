package app.rawline.mobile.bg.proto

import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import app.rawline.mobile.SagerNet
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.group.ServerAddressResolve
import app.rawline.mobile.outbound.link.Hosts
import moe.matsuri.nb4a.utils.CoreLog
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * Pure RFC 1035 / RFC 8484 DNS wire-format codec for pre-tunnel bootstrap DoH queries (`A` and `AAAA`).
 */
object DnsWireCodec {
    const val TYPE_A = 1
    const val TYPE_AAAA = 28
    private const val CLASS_IN = 1
    private const val HEADER_SIZE = 12
    private const val MAX_DOMAIN_LENGTH = 253
    private const val MAX_LABEL_LENGTH = 63

    data class DnsRecord(val address: String, val ttlSeconds: Long)

    /** Builds a standard RFC 8484 DNS query packet (ID=0, RD=1, single question) or null for invalid domains. */
    fun buildQuery(domain: String, qtype: Int): ByteArray? {
        if (qtype != TYPE_A && qtype != TYPE_AAAA) return null
        val trimmed = domain.trim()
        if (trimmed.isEmpty() || Hosts.isIpAddress(trimmed)) return null
        val ace = Hosts.toAceHost(trimmed).trimEnd('.')
        if (ace.isEmpty() || ace.length > MAX_DOMAIN_LENGTH) return null
        val labels = ace.split('.')
        val out = ByteArrayOutputStream(HEADER_SIZE + ace.length + 6)
        // Header: ID=0x0000, Flags=0x0100 (RD=1), QDCOUNT=1, AN/NS/AR=0
        out.write(0x00)
        out.write(0x00)
        out.write(0x01)
        out.write(0x00)
        out.write(0x00)
        out.write(0x01)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        for (label in labels) {
            if (label.isEmpty() || label.length > MAX_LABEL_LENGTH) return null
            if (!label.all { it.code in 0x21..0x7E }) return null
            out.write(label.length)
            for (c in label) out.write(c.code)
        }
        out.write(0x00)
        out.write((qtype ushr 8) and 0xFF)
        out.write(qtype and 0xFF)
        out.write((CLASS_IN ushr 8) and 0xFF)
        out.write(CLASS_IN and 0xFF)
        return out.toByteArray()
    }

    /** Parses an RFC 8484 DNS wire response and extracts matching `A` or `AAAA` answer records. */
    fun parseResponse(packet: ByteArray, expectedType: Int): List<DnsRecord> {
        if (packet.size < HEADER_SIZE) return emptyList()
        val flags = u16(packet, 2)
        val isResponse = (flags and 0x8000) != 0
        val rcode = flags and 0x000F
        if (!isResponse || rcode != 0) return emptyList()

        val qdCount = u16(packet, 4)
        val anCount = u16(packet, 6)
        var offset = HEADER_SIZE

        for (i in 0 until qdCount) {
            offset = skipName(packet, offset)
            if (offset < 0 || offset + 4 > packet.size) return emptyList()
            offset += 4 // QTYPE + QCLASS
        }

        val records = ArrayList<DnsRecord>(anCount.coerceAtMost(16))
        for (i in 0 until anCount) {
            offset = skipName(packet, offset)
            if (offset < 0 || offset + 10 > packet.size) break
            val rrType = u16(packet, offset)
            val rrClass = u16(packet, offset + 2)
            val ttl = u32(packet, offset + 4)
            val rdLength = u16(packet, offset + 8)
            offset += 10
            if (offset + rdLength > packet.size) break

            if (rrClass == CLASS_IN && rrType == expectedType) {
                when (expectedType) {
                    TYPE_A -> if (rdLength == 4) {
                        val ip = "${packet[offset].toInt() and 0xFF}." +
                            "${packet[offset + 1].toInt() and 0xFF}." +
                            "${packet[offset + 2].toInt() and 0xFF}." +
                            "${packet[offset + 3].toInt() and 0xFF}"
                        records.add(DnsRecord(ip, ttl))
                    }
                    TYPE_AAAA -> if (rdLength == 16) {
                        val raw = packet.copyOfRange(offset, offset + 16)
                        records.add(DnsRecord(Hosts.formatIpv6(raw), ttl))
                    }
                }
            }
            offset += rdLength
        }
        return records
    }

    private fun skipName(packet: ByteArray, start: Int): Int {
        var pos = start
        var steps = 0
        while (pos < packet.size && steps++ < 128) {
            val len = packet[pos].toInt() and 0xFF
            if (len == 0) return pos + 1
            val tag = len and 0xC0
            if (tag == 0xC0) {
                if (pos + 1 >= packet.size) return -1
                val ptr = ((len and 0x3F) shl 8) or (packet[pos + 1].toInt() and 0xFF)
                if (ptr >= packet.size) return -1
                return pos + 2
            }
            if (tag != 0) return -1
            pos += 1 + len
            if (pos > packet.size) return -1
        }
        return -1
    }

    private fun u16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun u32(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFF) shl 24) or
            ((buf[offset + 1].toLong() and 0xFF) shl 16) or
            ((buf[offset + 2].toLong() and 0xFF) shl 8) or
            (buf[offset + 3].toLong() and 0xFF)
}

/**
 * SocketFactory that binds each unconnected TCP socket to the physical underlying network AND
 * protects it via `VpnService.protect(socket)` BEFORE `connect()`, so pre-tunnel DoH calls
 * never route back into an active VPN TUN interface (including when switching nodes while connected).
 */
internal class ProtectedSocketFactory(
    private val bindSocket: (Socket) -> Unit,
    private val protectSocket: (Socket) -> Boolean,
    private val delegate: SocketFactory = SocketFactory.getDefault(),
) : SocketFactory() {
    private fun prepareUnconnected(): Socket {
        val socket = delegate.createSocket()
        try {
            // Ensure the underlying OS socket fd is allocated before binding/protecting.
            runCatching { socket.reuseAddress }
            bindSocket(socket)
            protectSocket(socket)
        } catch (e: IOException) {
            runCatching { socket.close() }
            throw e
        } catch (e: RuntimeException) {
            runCatching { socket.close() }
            throw e
        }
        return socket
    }

    override fun createSocket(): Socket = prepareUnconnected()

    override fun createSocket(host: String, port: Int): Socket =
        connectPrepared(InetSocketAddress(host, port))

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        connectPrepared(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket =
        connectPrepared(InetSocketAddress(host, port))

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        connectPrepared(InetSocketAddress(address, port), InetSocketAddress(localAddress, localPort))

    private fun connectPrepared(
        remote: InetSocketAddress,
        local: InetSocketAddress? = null,
    ): Socket {
        val socket = prepareUnconnected()
        try {
            if (local != null) {
                socket.bind(local)
            }
            socket.connect(remote)
            return socket
        } catch (e: IOException) {
            runCatching { socket.close() }
            throw e
        }
    }
}

/**
 * Pre-tunnel bootstrap DoH resolver matching INCY / Happ `server-address-resolve-*` headers:
 * dials the pinned DoH IP directly on port 443 (with full TLS SNI + X.509 certificate verification
 * for the DoH endpoint domain) over the protected underlying physical network, without consulting
 * local OS/ISP DNS and without altering in-tunnel browsing DNS.
 */
object BootstrapDohResolver {
    private val DNS_MESSAGE_MEDIA_TYPE = "application/dns-message".toMediaType()
    private const val CONNECT_TIMEOUT_SECONDS = 5L
    private const val READ_TIMEOUT_SECONDS = 5L
    private const val WRITE_TIMEOUT_SECONDS = 5L
    private const val CALL_TIMEOUT_SECONDS = 8L
    private const val MAX_RESPONSE_BYTES = 64 * 1024
    private const val MIN_CACHE_TTL_SECONDS = 15L
    private const val MAX_CACHE_TTL_SECONDS = 300L
    private const val MAX_CACHE_ENTRIES = 256
    private const val MAX_CLIENT_ENTRIES = 16

    private data class CacheKey(
        val dohUrl: String,
        val pinnedIp: String,
        val domain: String,
        val strategy: String,
        val networkHandle: Long,
        val hasGlobalIpv6: Boolean,
    )

    private data class CacheEntry(
        val address: String,
        val expiresAtMs: Long,
    )

    private data class ClientKey(
        val dohUrl: String,
        val pinnedIp: String,
        val networkHandle: Long,
    )

    private val answerCache = ConcurrentHashMap<CacheKey, CacheEntry>()
    private val clientCache = ConcurrentHashMap<ClientKey, OkHttpClient>()

    /** Parses a canonical IPv4 or IPv6 literal directly to raw bytes without ever invoking OS DNS (`getaddrinfo`). */
    fun parseIpBytes(rawIp: String): ByteArray? {
        val normalized = ServerAddressResolve.normalizeDnsIp(rawIp)
        if (normalized.isEmpty()) return null
        if (normalized.contains(':')) {
            return Hosts.parseIpv6(normalized)
        }
        val parts = normalized.split('.')
        if (parts.size != 4) return null
        return ByteArray(4) { idx -> parts[idx].toInt().toByte() }
    }

    /**
     * Constructs an OkHttp [Dns] that pins [endpointHost] to [pinnedIp] with zero OS DNS lookups.
     * Any lookup for a different hostname is explicitly rejected.
     */
    fun buildPinnedDns(endpointHost: String, pinnedIp: String): Dns? {
        val targetHost = endpointHost.trim()
        if (targetHost.isEmpty()) return null
        val ipText = pinnedIp.trim().ifEmpty {
            if (Hosts.isIpAddress(targetHost)) targetHost else ""
        }
        if (ipText.isEmpty()) return null
        val ipBytes = parseIpBytes(ipText) ?: return null
        val pinnedAddress = InetAddress.getByAddress(targetHost, ipBytes)
        return object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (hostname.equals(targetHost, ignoreCase = true)) {
                    return listOf(pinnedAddress)
                }
                throw UnknownHostException("Bootstrap DoH refused unpinned hostname lookup: $hostname")
            }
        }
    }

    /** Returns true if [address] is a globally routable unicast IPv6 address (excludes link-local, ULA, loopback, multicast). */
    internal fun isGlobalUnicastIpv6(address: InetAddress): Boolean {
        if (address !is Inet6Address) return false
        if (address.isLinkLocalAddress || address.isLoopbackAddress || address.isMulticastAddress || address.isAnyLocalAddress) {
            return false
        }
        val raw = address.address
        if (raw.size != 16) return false
        // Exclude Unique Local Addresses (fc00::/7) which do not imply public IPv6 internet routing.
        if ((raw[0].toInt() and 0xFE) == 0xFC) return false
        return true
    }

    /**
     * Ordered DNS query types for the active direct domain strategy and underlying link IPv6 capability.
     * Always queries/prefers `A` (IPv4) on IPv4-only networks (`hasGlobalIpv6 == false`) so dual-stack
     * proxy hostnames never select unreachable `AAAA` records on IPv4-only carriers.
     */
    fun queryTypesForStrategy(strategy: String, hasGlobalIpv6: Boolean = true): List<Int> =
        when (strategy.trim().lowercase()) {
            "ipv4_only" -> listOf(DnsWireCodec.TYPE_A)
            "ipv6_only" -> listOf(DnsWireCodec.TYPE_AAAA)
            "prefer_ipv6" -> if (hasGlobalIpv6) {
                listOf(DnsWireCodec.TYPE_AAAA, DnsWireCodec.TYPE_A)
            } else {
                listOf(DnsWireCodec.TYPE_A)
            }
            else -> if (hasGlobalIpv6) {
                listOf(DnsWireCodec.TYPE_A, DnsWireCodec.TYPE_AAAA)
            } else {
                listOf(DnsWireCodec.TYPE_A)
            }
        }

    fun clearCache() {
        answerCache.clear()
        clientCache.clear()
    }

    /**
     * Resolves a VPN proxy server [domain] via pre-tunnel DoH using [config].
     * Returns a numeric IPv4/IPv6 string on success, or `null` if resolution fails (caller falls back safely).
     */
    fun resolve(
        config: ServerAddressResolve.Config,
        domain: String,
        strategy: String = "",
        managed: Boolean = false,
    ): String? {
        val network = resolvePhysicalNetwork()
        val networkHandle = networkHandleOf(network)
        val hasGlobalIpv6 = underlyingHasGlobalIpv6(network)
        return resolveInternal(
            config = config,
            domain = domain,
            strategy = strategy,
            networkHandle = networkHandle,
            hasGlobalIpv6 = hasGlobalIpv6,
            nowMs = System::currentTimeMillis,
            exchange = { dohUrl, pinnedIp, queryBytes ->
                exchangeOverOkHttp(dohUrl, pinnedIp, network, networkHandle, queryBytes)
            },
            onLog = { level, message ->
                if (!managed) CoreLog.write("[$level] $message")
                else CoreLog.write("[$level] Bootstrap DoH: $message")
            },
            managed = managed,
        )
    }

    internal fun resolveInternal(
        config: ServerAddressResolve.Config,
        domain: String,
        strategy: String = "",
        networkHandle: Long = 0L,
        hasGlobalIpv6: Boolean = true,
        nowMs: () -> Long = System::currentTimeMillis,
        exchange: (dohUrl: String, pinnedIp: String, queryBytes: ByteArray) -> ByteArray?,
        onLog: (level: String, message: String) -> Unit = { _, _ -> },
        managed: Boolean = false,
    ): String? {
        if (!config.active) return null
        val trimmed = domain.trim()
        if (trimmed.isEmpty() || Hosts.isIpAddress(trimmed)) return null
        val aceDomain = Hosts.toAceHost(trimmed).trimEnd('.').lowercase()
        if (aceDomain.isEmpty()) return null

        val dohUrl = config.effectiveDnsDomain()
        val pinnedIp = config.effectiveDnsIp()
        if (dohUrl.isEmpty()) return null

        val normalizedStrategy = strategy.trim().lowercase()
        val cacheKey = CacheKey(dohUrl, pinnedIp, aceDomain, normalizedStrategy, networkHandle, hasGlobalIpv6)
        val now = nowMs()
        answerCache[cacheKey]?.let { cached ->
            if (now < cached.expiresAtMs) return cached.address
            answerCache.remove(cacheKey, cached)
        }

        val qtypes = queryTypesForStrategy(normalizedStrategy, hasGlobalIpv6)
        var lastError: String? = null
        for (qtype in qtypes) {
            val query = DnsWireCodec.buildQuery(aceDomain, qtype) ?: continue
            val response = try {
                exchange(dohUrl, pinnedIp, query)
            } catch (e: Exception) {
                lastError = "${e.javaClass.simpleName}: ${e.message.orEmpty()}"
                null
            } ?: continue
            val records = DnsWireCodec.parseResponse(response, qtype)
            val chosen = records.firstOrNull { Hosts.isIpAddress(it.address) }
            if (chosen != null) {
                val ttlSec = chosen.ttlSeconds.coerceIn(MIN_CACHE_TTL_SECONDS, MAX_CACHE_TTL_SECONDS)
                putCache(cacheKey, CacheEntry(chosen.address, now + ttlSec * 1000L))
                val via = if (pinnedIp.isNotEmpty()) "$dohUrl via $pinnedIp" else dohUrl
                if (managed) {
                    onLog("Info", "Resolved server address via $via (ttl=${ttlSec}s)")
                } else {
                    onLog("Info", "Bootstrap DoH resolved $aceDomain -> ${chosen.address} via $via (ttl=${ttlSec}s)")
                }
                return chosen.address
            }
        }

        if (lastError != null) {
            if (managed) {
                onLog("Warning", "Failed to resolve server address ($lastError); falling back to default resolver")
            } else {
                onLog("Warning", "Bootstrap DoH failed for $aceDomain ($lastError); falling back to default resolver")
            }
        }
        return null
    }

    private fun putCache(key: CacheKey, entry: CacheEntry) {
        if (answerCache.size >= MAX_CACHE_ENTRIES) {
            answerCache.clear()
        }
        answerCache[key] = entry
    }

    private fun exchangeOverOkHttp(
        dohUrl: String,
        pinnedIp: String,
        network: Network?,
        networkHandle: Long,
        queryBytes: ByteArray,
    ): ByteArray? {
        val url = dohUrl.toHttpUrlOrNull() ?: return null
        val client = getOrCreateClient(url.host, dohUrl, pinnedIp, network, networkHandle)
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-message")
            .header("Content-Type", "application/dns-message")
            .post(queryBytes.toRequestBody(DNS_MESSAGE_MEDIA_TYPE))
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}")
            }
            val body = response.body ?: return null
            if (body.contentLength() > MAX_RESPONSE_BYTES) {
                throw IOException("DoH response too large")
            }
            val bytes = body.bytes()
            if (bytes.size > MAX_RESPONSE_BYTES) {
                throw IOException("DoH response too large")
            }
            return bytes
        }
    }

    private fun getOrCreateClient(
        endpointHost: String,
        dohUrl: String,
        pinnedIp: String,
        network: Network?,
        networkHandle: Long,
    ): OkHttpClient {
        val key = ClientKey(dohUrl, pinnedIp, networkHandle)
        clientCache[key]?.let { return it }
        if (clientCache.size >= MAX_CLIENT_ENTRIES) {
            clientCache.clear()
        }
        val socketFactory = ProtectedSocketFactory(
            bindSocket = { socket ->
                if (network != null) {
                    network.bindSocket(socket)
                }
            },
            protectSocket = { socket ->
                DataStore.vpnService?.protect(socket) ?: false
            },
        )
        val builder = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .socketFactory(socketFactory)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        val pinnedDns = buildPinnedDns(endpointHost, pinnedIp)
        if (pinnedDns != null) {
            builder.dns(pinnedDns)
        } else if (network != null) {
            builder.dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    network.getAllByName(hostname).toList()
            })
        }
        val created = builder.build()
        return clientCache.putIfAbsent(key, created) ?: created
    }

    private fun resolvePhysicalNetwork(): Network? {
        runCatching { SagerNet.underlyingNetwork }.getOrNull()?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return runCatching {
                val cm = SagerNet.connectivity
                val active = cm.activeNetwork ?: return@runCatching null
                val caps = cm.getNetworkCapabilities(active) ?: return@runCatching null
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) null else active
            }.getOrNull()
        }
        return null
    }

    private fun underlyingHasGlobalIpv6(network: Network?): Boolean {
        if (network == null) return false
        return runCatching {
            val props = SagerNet.connectivity.getLinkProperties(network) ?: return false
            props.linkAddresses.any { isGlobalUnicastIpv6(it.address) }
        }.getOrDefault(false)
    }

    private fun networkHandleOf(network: Network?): Long {
        if (network == null) return 0L
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { network.networkHandle }.getOrDefault(0L)
        } else {
            network.hashCode().toLong()
        }
    }
}
