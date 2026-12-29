package app.rawline.mobile.outbound

import app.rawline.mobile.R
import app.rawline.mobile.outbound.common.DnsTunnels
import app.rawline.mobile.outbound.common.XrayChecks
import app.rawline.mobile.outbound.common.normalizeXrayNetwork
import app.rawline.mobile.outbound.common.xrayNetworks
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.link.Base64Strict
import app.rawline.mobile.outbound.link.LinkParser
import app.rawline.mobile.outbound.link.LinkQuery
import app.rawline.mobile.outbound.types.DnsTunnel
import app.rawline.mobile.outbound.types.Http
import app.rawline.mobile.outbound.types.OpenFluxKey
import app.rawline.mobile.outbound.types.S3Bypass
import app.rawline.mobile.outbound.types.Aivpn
import app.rawline.mobile.outbound.types.Freeturn
import app.rawline.mobile.outbound.types.MasqueClient
import app.rawline.mobile.outbound.types.Mrtt
import app.rawline.mobile.outbound.types.Sstp
import app.rawline.mobile.outbound.types.Ipsec
import app.rawline.mobile.outbound.types.WdttPlus
import app.rawline.mobile.outbound.types.Shadowsocks
import app.rawline.mobile.outbound.types.ShadowsocksR
import app.rawline.mobile.outbound.types.Socks
import app.rawline.mobile.validation.vtr
import java.util.concurrent.ConcurrentHashMap

/**
 * NewOutboundByType (src/configs/common/OutboundFactory.cpp:33-65), the link scheme table and link dispatch of
 * src/configs/sub/SubscriptionParser.cpp:48-67 / 510-559, and useXrayVless (src/configs/common/utils.cpp:50-72).
 *
 * Extension point for the per-type work packages: a new type lives in one file,
 * `app.rawline.mobile.outbound.types.<ClassName>` with a public no-argument constructor, where ClassName is
 * the entry of [CONVENTION_CLASSES] for its factory string. [newByType] finds it by name, so the factory itself
 * never changes; [register] can override any entry explicitly (an app initialiser may do that to avoid reflection
 * once every type exists). Release builds shrink with R8, so a keep rule for that package is required.
 */
object OutboundFactory {

    /** Const.hpp:70-74 Xray::XrayVlessPreference; the default is SettingsRepo.h:303. */
    enum class XrayVlessPreference { XhttpOnly, XhttpAndReality, AllVLESS }

    @JvmField
    val DEFAULT_XRAY_VLESS_PREFERENCE: XrayVlessPreference = XrayVlessPreference.XhttpAndReality

    /** Every factory string of OutboundFactory.cpp:35-61 (R2 Р В РІР‚в„ўР вЂ™Р’В§A). */
    @JvmField
    val ALL_TYPES: List<String> = listOf(
        "qwdtt", "csqtt", "mrtt", "wdttplus", "freeturn", "openflux", "openfluxkey", "olcrtc", "dnstt", "vaydns", "slipstream", "masterdns", "cottendns", "soar", "s3bypass", "aivpn", "sstp", "l2tp", "ikev2", "socks", "http", "shadowsocks", "chain", "autoselector", "vmess", "trojan", "vless", "xrayvless", "hysteria",
        "shadowsocksr", "tuic", "juicity", "trusttunnel", "anytls", "mieru", "snell", "shadowtls", "wireguard", "masque", "masque-client", "openvpn",
        "openconnect", "tailscale", "netbird", "sudoku", "ssh", "custom", "extracore", "naive", "direct",
    )

    /** OutboundFactory.cpp:44 and the JSON alias of openvpn.cpp:157-158. */
    private val TYPE_ALIASES = mapOf("wdtt" to "qwdtt", "hysteria2" to "hysteria", "openvpn-client" to "openvpn", "ssr" to "shadowsocksr")

    /** Desktop-only (extracore); always an [InvalidOutbound]. */
    @JvmField
    val UNSUPPORTED_TYPES: Set<String> = setOf("extracore")

    /** Factory string to the class expected in app.rawline.mobile.outbound.types for the types other packages add. */
    @JvmField
    val CONVENTION_CLASSES: Map<String, String> = mapOf(
        "vmess" to "Vmess", "trojan" to "Trojan", "vless" to "Vless", "xrayvless" to "XrayVless",
        "hysteria" to "Hysteria", "tuic" to "Tuic", "juicity" to "Juicity", "trusttunnel" to "TrustTunnel",
        "anytls" to "AnyTls", "mieru" to "Mieru", "snell" to "Snell", "shadowtls" to "ShadowTls",
        "wireguard" to "WireGuard", "masque" to "Masque", "openvpn" to "OpenVpn", "openconnect" to "OpenConnect",
        "tailscale" to "Tailscale", "netbird" to "NetBird", "sudoku" to "Sudoku",
        "ssh" to "Ssh", "custom" to "Custom", "naive" to "Naive", "direct" to "Direct", "chain" to "Chain",
        "autoselector" to "AutoSelector", "qwdtt" to "Qwdtt", "csqtt" to "Csqtt", "mrtt" to "Mrtt", "openflux" to "OpenFlux", "olcrtc" to "OlcRtc", "sstp" to "Sstp", "freeturn" to "Freeturn",
    )

    private const val TYPES_PACKAGE = "app.rawline.mobile.outbound.types."

    private val builtin: Map<String, () -> Outbound> = mapOf<String, () -> Outbound>(
        "socks" to { Socks() },
        "http" to { Http() },
        "shadowsocks" to { Shadowsocks() },
        "shadowsocksr" to { ShadowsocksR() },
        "dnstt" to { DnsTunnel("dnstt") },
        "vaydns" to { DnsTunnel("vaydns") },
        "slipstream" to { DnsTunnel("slipstream") },
        "masterdns" to { DnsTunnel("masterdns") },
        "cottendns" to { DnsTunnel("cottendns") },
        "soar" to { DnsTunnel("soar") },
        "s3bypass" to { S3Bypass() },
        "aivpn" to { Aivpn() },
        "openfluxkey" to { OpenFluxKey() },
        "sstp" to { Sstp() },
        "l2tp" to { Ipsec(true) },
        "ikev2" to { Ipsec(false) },
        "freeturn" to { Freeturn() },
        "mrtt" to { Mrtt() },
        "masque-client" to { MasqueClient() },
        "wdttplus" to { WdttPlus() },
    )

    private val registry = ConcurrentHashMap<String, () -> Outbound>()

    @JvmStatic
    fun register(type: String, constructor: () -> Outbound) {
        registry[canonicalType(type)] = constructor
    }

    @JvmStatic
    fun canonicalType(type: String): String = TYPE_ALIASES[type] ?: type

    /** NewOutboundByType: an [InvalidOutbound] (invalid=true) for unknown, unsupported or not yet ported types. */
    @JvmStatic
    fun newByType(type: String): Outbound {
        val canonical = canonicalType(type)
        registry[canonical]?.let { return it() }
        builtin[canonical]?.let { return it() }
        if (canonical !in UNSUPPORTED_TYPES) {
            CONVENTION_CLASSES[canonical]?.let { className -> instantiateByName(className)?.let { return it } }
        }
        return InvalidOutbound(canonical)
    }

    /** RefusedForeignType (OutboundFactory.cpp): the reason for types that must never come from links, subscriptions or shared route profiles. */
    @JvmStatic
    fun refusedForeignType(type: String): String = when (type) {
        "extracore" -> vtr(R.string.validation_refused_extracore)
        "chain" -> vtr(R.string.validation_refused_chain)
        "autoselector" -> vtr(R.string.validation_refused_autoselector)
        else -> ""
    }

    private fun instantiateByName(className: String): Outbound? = try {
        Class.forName(TYPES_PACKAGE + className).getDeclaredConstructor().newInstance() as? Outbound
    } catch (e: Throwable) {
        null
    }

    /** One row of kProtocols (SubscriptionParser.cpp:41-67). */
    class Protocol(
        @JvmField val type: String,
        @JvmField val schemes: List<String>,
        @JvmField val singbox: List<String>,
        @JvmField val clash: List<String>,
    )

    @JvmField
    val PROTOCOLS: List<Protocol> = listOf(
        // The wlruscfd/openflux-server fork's links, before the original's openflux://v1/.
        Protocol("openfluxkey", listOf("openflux://import"), listOf("openfluxkey"), emptyList()),
        Protocol("openflux", listOf("openflux://"), listOf("openflux"), emptyList()),
        Protocol("olcrtc", listOf("olcrtc://"), listOf("olcrtc"), emptyList()),
        // One model reads every DNS tunnel link and takes its transport from it.
        Protocol("dnstt", listOf("dnst://", "slipnet://", "masterdns://", "stormdns://", "cottendns://", "soar://"), listOf("dnstt"), emptyList()),
        Protocol("vaydns", emptyList(), listOf("vaydns"), emptyList()),
        Protocol("slipstream", emptyList(), listOf("slipstream"), emptyList()),
        Protocol("masterdns", emptyList(), listOf("masterdns"), emptyList()),
        Protocol("cottendns", emptyList(), listOf("cottendns"), emptyList()),
        Protocol("soar", emptyList(), listOf("soar"), emptyList()),
        Protocol("s3bypass", emptyList(), listOf("s3bypass"), emptyList()),
        Protocol("aivpn", listOf("aivpn://"), listOf("aivpn"), emptyList()),
        Protocol("sstp", listOf("sstp://"), listOf("sstp"), emptyList()),
        Protocol("l2tp", emptyList(), listOf("l2tp"), emptyList()),
        Protocol("ikev2", emptyList(), listOf("ikev2"), emptyList()),
        Protocol("freeturn", listOf("freeturn://"), listOf("freeturn"), emptyList()),
        Protocol("csqtt", listOf("csqtt://"), listOf("csqtt"), emptyList()),
        Protocol("mrtt", listOf("mrtt://"), listOf("mrtt"), emptyList()),
        // Every wdtt:// link speaks the original WDTT protocol, which WDTT Plus runs with all its workers; qwdtt:// is qWDTT.
        Protocol("wdttplus", listOf("wdtt://"), listOf("wdttplus"), emptyList()),
        Protocol("qwdtt", listOf("qwdtt://", "qwdtt:config"), listOf("qwdtt"), emptyList()),
        Protocol("socks", listOf("socks5://", "socks4://", "socks4a://", "socks://"), listOf("socks"), listOf("socks5")),
        Protocol("http", listOf("http://", "https://"), listOf("http"), listOf("http")),
        Protocol("shadowsocks", listOf("ss://"), listOf("shadowsocks"), listOf("ss")),
        Protocol("shadowsocksr", listOf("ssr://"), listOf("shadowsocksr","ssr"), listOf("ssr")),
        Protocol("vmess", listOf("vmess://"), listOf("vmess"), listOf("vmess")),
        Protocol("vless", listOf("vless://"), listOf("vless"), listOf("vless")),
        Protocol("trojan", listOf("trojan://"), listOf("trojan"), listOf("trojan")),
        Protocol("anytls", listOf("anytls://"), listOf("anytls"), listOf("anytls")),
        Protocol("sudoku", listOf("sudoku://"), listOf("sudoku"), listOf("sudoku")),
        Protocol("netbird", emptyList(), listOf("netbird"), emptyList()),
        Protocol("tailscale", emptyList(), listOf("tailscale"), emptyList()),
        Protocol("mieru", listOf("mierus://", "mieru://"), listOf("mieru"), emptyList()),
        Protocol("snell", listOf("snell://"), listOf("snell"), listOf("snell")),
        Protocol("hysteria", listOf("hysteria://", "hysteria2://", "hy2://"), listOf("hysteria", "hysteria2"), listOf("hysteria", "hysteria2")),
        Protocol("tuic", listOf("tuic://"), listOf("tuic"), listOf("tuic")),
        Protocol("juicity", listOf("juicity://"), listOf("juicity"), emptyList()),
        Protocol("trusttunnel", listOf("tt://"), listOf("trusttunnel"), emptyList()),
        Protocol("shadowtls", listOf("shadowtls://"), listOf("shadowtls"), emptyList()),
        Protocol("wireguard", listOf("awg://", "amneziawg://", "wg://", "wireguard://"), listOf("wireguard"), listOf("wireguard")),
        // masque:// links with Basic sign-in go to masque-client, see parseLink.
        Protocol("masque", listOf("masque://"), listOf("masque"), listOf("masque")),
        Protocol("masque-client", emptyList(), listOf("masque-client"), emptyList()),
        Protocol("ssh", listOf("ssh://"), listOf("ssh"), listOf("ssh")),
        Protocol("naive", listOf("naive+https://", "naive+quic://"), listOf("naive"), emptyList()),
        // dnst:// links of the masterdns transport go to masterdns, see parseLink.
        Protocol("dnstt", listOf("dnst://", "slipnet://", "slipnet-enc://", "slipnet-bundle-enc://"), listOf("dnstt"), emptyList()),
        Protocol("masterdns", listOf("masterdns://", "stormdns://"), listOf("masterdns"), emptyList()),
    )

    /** typeForScheme (SubscriptionParser.cpp:69-76): case-sensitive prefix match. */
    @JvmStatic
    fun typeForScheme(link: String): String? {
        // These schemes are read in any letter case, on the desktop too.
        for (p in PROTOCOLS) for (scheme in p.schemes)
            if (link.startsWith(scheme, ignoreCase = p.type in listOf("qwdtt", "csqtt", "mrtt", "wdttplus", "freeturn", "sstp", "olcrtc", "shadowsocksr"))) return p.type
        return null
    }

    /** typeForSingBox (SubscriptionParser.cpp:78-85): the factory string for a sing-box outbound `type`. */
    @JvmStatic
    fun typeForSingBox(type: String): String? {
        for (p in PROTOCOLS) for (name in p.singbox) if (type == name) return p.type
        return null
    }

    /** typeForClash (SubscriptionParser.cpp:87-94): the factory string for a Clash proxy `type`. */
    @JvmStatic
    fun typeForClash(type: String): String? {
        for (p in PROTOCOLS) for (name in p.clash) if (type == name) return p.type
        return null
    }

    /** linkEnablesTls (utils.cpp): the Tls.parseFromLink rule, a known security value, else an sni/peer unless security is explicitly off. */
    private fun linkEnablesTls(query: LinkQuery): Boolean {
        val security = query.value("security").trim().lowercase()
        if (security == "tls" || security == "true" || security == "1" || security == "reality") return true
        if (security == "none" || security == "false" || security == "0") return false
        // parseFromLink reads sni first and lets peer overwrite it.
        val serverName = if (query.has("peer")) query.value("peer") else query.value("sni")
        return serverName.isNotEmpty()
    }

    /** useXrayVless (utils.cpp): whether a vless:// link needs the Xray core. */
    @JvmStatic
    @JvmOverloads
    fun useXrayVless(link: String, preference: XrayVlessPreference = DEFAULT_XRAY_VLESS_PREFERENCE): Boolean {
        val url = LinkParser.parse(link)
        if (!url.isValid) return false
        val query = url.query
        val transport = normalizeXrayNetwork(query.value("type"))
        val encryption = query.value("encryption")
        val security = query.value("security").trim().lowercase()
        val xrayOnly = query.value("fm").isNotBlank() ||
            query.value("finalmask").isNotBlank() ||
            // sing-box has no counterpart to verifyPeerCertByName
            query.value("vcn").isNotBlank() ||
            // sing-box rejects the CBC suites `cs` is used for; Xray accepts them with fp=unsafe
            query.value("cs").isNotBlank() ||
            // sing-box VLESS takes only "" and xtls-rprx-vision
            query.value("flow").trim().lowercase() == "xtls-rprx-vision-udp443" ||
            (encryption.isNotEmpty() && encryption != "none") ||
            (query.value("extra").isNotBlank() && query.valueFully("extra").trim() != "{}") ||
            // sing-box REALITY cannot verify the ML-DSA-65 signature
            (security == "reality" && query.value("pqv").isNotBlank())
        // Throne's Xray stream refuses any other network, which sing-box VLESS may still carry (http, quic), but it would drop the Xray-only values.
        if (transport.isNotEmpty() && transport !in xrayNetworks) return xrayOnly
        // sing-box has no mKCP, so even a link Xray refuses goes there to get Xray's reason.
        if (transport == "kcp") return true
        // Xray refuses REALITY over ws and httpupgrade, which sing-box carries.
        if (!xrayOnly && XrayChecks.xrayRealityNetwork(security, transport).isNotEmpty()) return false
        // sing-box's http transport speaks the raw HTTP header only in plaintext; TLS (which a bare sni also enables) turns it into h2
        val rawHttpOverTls = (transport.isEmpty() || transport == "raw") &&
            query.value("headerType") == "http" &&
            linkEnablesTls(query)
        return xrayOnly ||
            preference == XrayVlessPreference.AllVLESS ||
            rawHttpOverTls ||
            transport == "xhttp" ||
            transport == "xdrive" ||
            (security == "reality" && preference == XrayVlessPreference.XhttpAndReality)
    }

    /**
     * The type resolution of Parser::jsonLink (SubscriptionParser.cpp:550-559): an object with `protocol` is an
     * Xray outbound ("xray" + protocol), otherwise `type` with the hysteria2 alias. Null for an invalid type. The
     * data is parsed into the result; like the desktop, the parse result itself does not reject the profile.
     */
    @JvmStatic
    fun fromJson(data: JsonObject): Outbound? {
        val outbound = if (data.contains("protocol") && !data.contains("type")) newByType("xray" + data.string("protocol"))
        else newByType(data.string("type"))
        if (outbound.invalid) return null
        outbound.parseFromJson(data)
        return outbound
    }

    /** Parser::jsonLink (SubscriptionParser.cpp:539-560): `rawline://add/<base64 of ExportToJson>` or `json://#<base64url>`. */
    @JvmStatic
    fun decodeJsonLink(link: String, rawlineAdd: Boolean): String? {
        val url = LinkParser.parse(link)
        if (!url.isValid) return null
        var dataBytes = if (rawlineAdd) Base64Strict.decode(url.path.drop(1)) else Base64Strict.decode(url.fragment ?: "", urlSafe = true)
        // ExportJsonLink emits the url-safe alphabet, which the standard decoder rejects whenever '-' or '_' occurs
        if ((dataBytes == null || dataBytes.isEmpty()) && rawlineAdd) dataBytes = Base64Strict.decode(url.path.drop(1), urlSafe = true)
        if (dataBytes == null || dataBytes.isEmpty()) return null
        return String(dataBytes, Charsets.UTF_8)
    }

    @JvmStatic
    fun parseJsonLink(link: String, rawlineAdd: Boolean): Outbound? =
        decodeJsonLink(link,rawlineAdd)?.let { app.rawline.mobile.outbound.`import`.ProfileImport.parse(it).outbounds.singleOrNull() }

    /**
     * Parser::link (SubscriptionParser.cpp:510-537) for one subscription line: comments and short lines are skipped,
     * json:// and rawline://add/ carry JSON, vless:// goes to xrayvless when [useXrayVless] says so, everything else
     * follows the scheme table. `vpn://` (desktop credential links) is not supported. Null when nothing was produced.
     */
    @JvmStatic
    @JvmOverloads
    fun parseLink(line: String, preference: XrayVlessPreference = DEFAULT_XRAY_VLESS_PREFERENCE): Outbound? {
        if (line.startsWith("//") || line.startsWith("#") || line.length < 2) return null
        if (line.startsWith("json://")) return parseJsonLink(line, false)
        if (app.rawline.mobile.route.UrlText.isAddLink(line)) return parseJsonLink(line, true)
        if (line.startsWith("vpn://", ignoreCase = true)) return null
        val profileType = typeForScheme(line) ?: return null
        val outbound = if (line.startsWith("vless://") && useXrayVless(line, preference)) newByType("xrayvless")
        else if (line.startsWith("dnst://") && DnsTunnels.linkTransport(line) == "masterdns") newByType("masterdns")
        else if (profileType == "masque" && MasqueClient.isGenericLink(line)) newByType("masque-client")
        else newByType(profileType)
        // QWDTT:// or Csqtt:// reach the model with the scheme it parses.
        val scheme = PROTOCOLS.first { it.type == profileType }.schemes.firstOrNull { line.startsWith(it, ignoreCase = true) }
        val link = if (scheme != null && profileType in listOf("qwdtt", "csqtt", "mrtt", "wdttplus", "freeturn", "sstp")) scheme + line.substring(scheme.length) else line
        if (!outbound.parseFromLink(link)) return null
        val extractedFromName = app.rawline.mobile.outbound.link.OutboundNameSanitizer.extract(outbound.name)
        outbound.name = extractedFromName.name
        if (outbound.serverDescription.isEmpty() && extractedFromName.serverDescription.isNotEmpty()) {
            outbound.serverDescription = extractedFromName.serverDescription
        }
        if (outbound.serverDescription.isEmpty() && link.contains("serverdescription", ignoreCase = true)) {
            val parsed = app.rawline.mobile.outbound.link.LinkParser.parse(link)
            val fromQuery = parsed.query.items
                .firstOrNull { it.first.equals("serverDescription", ignoreCase = true) }
                ?.second
                .orEmpty()
            val decoded = if (fromQuery.isNotEmpty()) {
                app.rawline.mobile.outbound.link.OutboundNameSanitizer.decodeServerDescription(fromQuery)
            } else {
                parsed.fragment?.let { app.rawline.mobile.outbound.link.OutboundNameSanitizer.extract(it).serverDescription }.orEmpty()
            }
            if (decoded.isNotEmpty()) outbound.serverDescription = decoded
        }
        return outbound
    }
}
