package app.rawline.mobile.outbound.config

import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.OutboundFactory
import app.rawline.mobile.outbound.QtStrings
import app.rawline.mobile.outbound.common.normalizeXrayNetwork
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.types.Masque
import app.rawline.mobile.outbound.types.WireGuard
import app.rawline.mobile.outbound.types.WireGuardPeer

/**
 * The built-in WARP hop of generate.cpp: the synthetic profile id (generate.h:98), the WireGuard or MASQUE endpoint
 * built from the warp_* settings (getWarpProfile, :475-524) and the missing-identity check of calculatePrerequisites
 * (:559-571). With enable_warp the main chain becomes [WARP as `proxy`, exit hop as `warp-bypass`, ...].
 */
object WarpHop {
    const val PROFILE_ID = -2408L

    const val MISSING_ERROR =
        "Включён «Весь трафик через WARP», но сам WARP не выбран или удалён. Откройте «Маршрутизация › WARP» и добавьте или выберите его."

    private const val PEER_KEY = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo="
    private const val HOST_SUFFIX = ".cloudflareclient.com"

    /** Whether the profile is a WARP one, wherever it came from. */
    fun isWarp(outbound: Outbound): Boolean = when (outbound) {
        is Masque -> true
        is WireGuard -> outbound.peer.let {
            it.public_key.trim() == PEER_KEY || it.address.trim().endsWith(HOST_SUFFIX, ignoreCase = true)
        }
        else -> false
    }

    /** Two WARP profiles with one key: Cloudflare keeps a single session for it, whatever profile holds it. */
    fun sameIdentity(first: Outbound?, second: Outbound?): Boolean {
        fun key(outbound: Outbound?) = outbound?.takeIf(::isWarp)?.let { (it as? Masque)?.private_key ?: (it as? WireGuard)?.private_key }.orEmpty()
        return key(first).isNotEmpty() && key(first) == key(second)
    }

    /** The warp_mode a WARP profile stands for. */
    fun modeOf(outbound: Outbound): String =
        if (outbound is WireGuard) (if (outbound.enable_amnezia) "amnezia" else "wireguard") else "masque"

    /** A copy of the chosen WARP profile, since a build may change its hop; null when it is gone or no WARP any more. */
    internal fun chosen(settings: GeneratorSettings, profiles: ProfileProvider): Outbound? {
        if (!settings.enableWarp || settings.warpProfile <= 0) return null
        val stored = profiles.get(settings.warpProfile)?.takeIf(::isWarp) ?: return null
        return OutboundFactory.newByType(stored.type).takeIf { !it.invalid && it.parseFromJson(stored.exportToJson().copy()) }?.apply { name = "warp" }
    }

    const val TCP_ONLY_ERROR =
        "WireGuard WARP requires UDP, but this transport supports TCP only. Select MASQUE in WARP settings and generate its config."

    /** Runtime copies only: a TCP carrier can carry MASQUE over HTTP/2, but cannot carry WireGuard UDP. */
    internal fun adaptToTransport(warp: Outbound?, tcpOnly: Boolean): String {
        if (!tcpOnly || warp == null) return ""
        if (warp is WireGuard) return TCP_ONLY_ERROR
        if (warp is Masque) { warp.http_version = 2; warp.disable_version_fallback = true }
        return ""
    }

    /** Whether a server of a stream protocol is set to a transport over UDP: QUIC, mKCP or Mieru's own. */
    private fun runsOverUdp(server: JsonObject): Boolean {
        if (server.bool("quic") || server.string("transport").equals("UDP", ignoreCase = true) || server.obj("transport").string("type") == "quic") return true
        // MASQUE IP kept to HTTP/3; with a fallback it can go over TCP.
        if (server.string("type") == "masque-client" && server.int("version") == 3 && server.bool("disable_version_fallback")) return true
        fun overUdp(stream: JsonObject) = when (normalizeXrayNetwork(stream.string("network"))) {
            "kcp", "quic", "hysteria" -> true
            // Xray takes HTTP/3 only for exactly this list, letter case included.
            "xhttp" -> stream.obj("tlsSettings").array("alpn").strings() == listOf("h3")
            else -> false
        }
        val stream = server.obj("streamSettings")
        val xhttp = stream.obj("xhttpSettings")
        return overUdp(stream) || overUdp(xhttp.obj("downloadSettings")) || overUdp(xhttp.obj("extra").obj("downloadSettings"))
    }

    /** Whether the hop's packets are QUIC, which usually goes to UDP/443: Vision below it refuses that unless told otherwise. */
    internal fun carriesQuic(hop: Outbound): Boolean = hop.type in QUIC || runsOverUdp(hop.exportToJson())

    /** Whether a hop puts UDP inside its own TCP connection, so a stream-only hop below it is enough. */
    private fun wrapsUdpInStream(hop: Outbound): Boolean {
        val obj = hop.exportToJson()
        if (runsOverUdp(obj)) return false
        if (hop.isXray() || (hop.type !in DATAGRAM && hop.type != "shadowsocks")) return true
        return obj["udp_over_tcp"] == true || obj.obj("udp_over_tcp").bool("enabled") || obj.obj("multiplex").bool("enabled")
    }

    /** Whether the hops from [first] on carry no UDP for what runs above them; hops[0] is the exit, each hop dials through the next. */
    internal fun chainIsTcpOnly(hops: List<Hop>, first: Int, carrierTcpOnly: (Hop) -> Boolean): Boolean =
        (first until hops.size).any { i ->
            (hops[i].outbound.type in STREAMS || carrierTcpOnly(hops[i])) && (i == first || !wrapsUdpInStream(hops[i - 1].outbound))
        }

    private val QUIC = setOf("masque", "masque-client", "hysteria", "hysteria2", "tuic", "juicity")
    private val STREAMS = setOf("http", "ssh", "shadowtls")
    private val DATAGRAM = STREAMS + setOf("socks", "wireguard", "masque", "hysteria", "hysteria2", "tuic", "juicity")

    /** Whether the identity of the active warp_mode is incomplete (:559-567); amnezia also needs its packets. */
    @JvmStatic
    fun missing(settings: GeneratorSettings): Boolean =
        if (settings.warpMode == "masque") {
            settings.warpMasquePrivateKey.isEmpty() || settings.warpMasquePeerPublicKey.isEmpty() ||
                settings.warpMasqueEp.isEmpty() || settings.warpMasqueIfcAddrs.isEmpty()
        } else {
            settings.warpPrivateKey.isEmpty() || settings.warpPublicKey.isEmpty() ||
                settings.warpEp.isEmpty() || settings.warpIfcAddrs.isEmpty() ||
                (settings.warpMode == "amnezia" && settings.warpAmneziaPackets.isEmpty())
        }

    /** getWarpProfile (:475-524): named "warp", MTU 1280, an endpoint either way; amnezia turns AmneziaWG on. */
    @JvmStatic
    fun outbound(settings: GeneratorSettings): Outbound {
        if (settings.warpMode == "masque") {
            val masque = Masque()
            masque.name = "warp"
            val (host, port) = splitEndpoint(settings.warpMasqueEp, 443)
            masque.server = host
            masque.serverPort = port
            masque.private_key = settings.warpMasquePrivateKey
            masque.peer_public_key = settings.warpMasquePeerPublicKey
            masque.address = settings.warpMasqueIfcAddrs.toMutableList()
            masque.mtu = 1280
            if (settings.warpMasqueSni.isNotEmpty()) masque.tls.server_name = settings.warpMasqueSni
            when (settings.warpMasqueHttpMode) {
                1 -> {
                    masque.http_version = 3
                    masque.disable_version_fallback = true
                }

                2 -> masque.http_version = 2
            }
            return masque
        }

        val wireGuard = WireGuard()
        wireGuard.name = "warp"
        val (host, port) = splitEndpoint(settings.warpEp, 2408)
        wireGuard.server = host
        wireGuard.serverPort = port
        wireGuard.private_key = settings.warpPrivateKey
        wireGuard.address = settings.warpIfcAddrs.toMutableList()
        wireGuard.peer = WireGuardPeer().apply {
            public_key = settings.warpPublicKey
            address = host
            this.port = port
            reserved = settings.warpReserved.mapTo(ArrayList()) { QtStrings.toInt(it) }
            persistent_keepalive = "10"
        }
        wireGuard.mtu = 1280
        if (settings.warpMode == "amnezia") {
            applyCamouflage(wireGuard, settings.warpAmneziaPackets)
        }
        return wireGuard
    }

    /** ApplyWarpCamouflage (warp.cpp): the AmneziaWG settings Cloudflare accepts. */
    @JvmStatic
    fun applyCamouflage(wireGuard: WireGuard, packets: List<String>) {
        wireGuard.enable_amnezia = true
        wireGuard.jc = 4
        wireGuard.jmin = 40
        wireGuard.jmax = 70
        // Cloudflare expects the standard WireGuard headers.
        wireGuard.h1 = "1"
        wireGuard.h2 = "2"
        wireGuard.h3 = "3"
        wireGuard.h4 = "4"
        wireGuard.i1 = packets.getOrElse(0) { "" }
        wireGuard.i2 = packets.getOrElse(1) { "" }
        wireGuard.i3 = packets.getOrElse(2) { "" }
        wireGuard.i4 = packets.getOrElse(3) { "" }
        wireGuard.i5 = packets.getOrElse(4) { "" }
    }

    /** splitWarpEndpoint (:457-473): host, host:port, [v6] or [v6]:port; a bare IPv6 address has no port. */
    @JvmStatic
    fun splitEndpoint(endpoint: String, defaultPort: Int): Pair<String, Int> {
        val ep = endpoint.trim()
        var host = ep
        var portText = ""
        if (ep.startsWith('[')) {
            val close = ep.indexOf(']')
            if (close < 0) return host to defaultPort
            host = ep.substring(1, close)
            if (ep.substring(close + 1).startsWith(':')) portText = ep.substring(close + 2)
        } else if (ep.count { it == ':' } == 1) {
            val separator = ep.lastIndexOf(':')
            host = ep.substring(0, separator)
            portText = ep.substring(separator + 1)
        }
        val parsed = QtStrings.toInt(portText)
        return host to if (parsed in 1..65535) parsed else defaultPort
    }
}
