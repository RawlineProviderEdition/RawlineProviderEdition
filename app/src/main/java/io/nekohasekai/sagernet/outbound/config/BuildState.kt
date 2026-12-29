package app.rawline.mobile.outbound.config

import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.json.JsonArray
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.link.Hosts
import app.rawline.mobile.outbound.types.Dnstt
import app.rawline.mobile.outbound.types.MasterDns
import java.util.TreeMap
import java.util.IdentityHashMap

/** The tag vocabulary of generate.cpp:43-74. */
internal object Tags {
    const val PROXY = "proxy"
    const val DIRECT = "direct"
    const val WARP_BYPASS = "warp-bypass"

    const val DNS_REMOTE = "dns-remote"
    const val DNS_DIRECT = "dns-direct"
    const val DNS_LOCAL = "dns-local"
    const val DNS_FAKE = "dns-fake"
    const val DNS_HOSTS = "dns-hosts"
    const val DNS_ECH_PREFIX = "dns-ech"
    /** The servers of the user's DNS rules: `dns-user-<index>`. */
    const val DNS_USER_PREFIX = "dns-user"
    /** Per-chain clones of dns-remote dialed through a route outbound: `dns-remote-<chain tag>`. */
    const val DNS_REMOTE_CHAIN_PREFIX = "dns-remote-"

    const val DNS_IN = "dns-in"
    const val MIXED_IN = "mixed-in"
    const val TUN_IN = "tun-in"
    const val TPROXY_IN = "tproxy-in"
    const val XRAY_FULL_CONFIG_IN = "rawline-bridge"
    /** The full Xray config's inbound for traffic a Rawline rule sends to `proxy` ([XrayExplicitRouting]). */
    const val XRAY_EXPLICIT_IN = "rawline-bridge-rules"
    const val PROXY_EXPLICIT = "proxy-rules"

    const val MAIN_CHAIN_PREFIX = "config"
    const val ROUTE_CHAIN_PREFIX = "route"
    const val POOL_CHAIN_PREFIX = "pool"
    const val SELECTOR_UPSTREAM_PREFIX = "upstream"
    const val CHAIN_SELECTOR = "auto-selector"
    const val TEST_CHAIN_PREFIX = "proxy"
    const val TEST_XRAY_FULL_PREFIX = "xrayfull"
    const val BRIDGE_PREFIX = "bridge"
}

/** hopTag (generate.cpp:76). */
internal fun hopTag(prefix: String, index: Int): String = "$prefix-$index"

/** bridgeTagFor (generate.cpp:78-80): the sing-box inbound an Xray -> sing-box bridge lands on. */
internal fun bridgeTagFor(singIngressTag: String): String = "${Tags.BRIDGE_PREFIX}-$singIngressTag"

/** coreBridgeConfig (generate.cpp:173-178). */
internal class BridgeConfig(
    val needed: Boolean = false,
    val port: Int = -1,
    val auth: String = "",
    val host: String = "127.0.0.1",
)

/**
 * One resolved hop of a chain: the stored profile's outbound, or a synthetic one the generator created (the socks
 * hop into the Xray inbound, generate.cpp:1502-1508, with id -1).
 */
internal class Hop(val id: Long, val outbound: Outbound)

/** DomainSelectors (generate.cpp:85-95): the prefixed selector lists of one DNS routing target. */
internal class DomainSelectors {
    val ruleSets = JsonArray()
    val domains = JsonArray()
    val suffixes = JsonArray()
    val keywords = JsonArray()
    val regexes = JsonArray()

    fun hasInlineConditions(): Boolean =
        domains.isNotEmpty() || suffixes.isNotEmpty() || keywords.isNotEmpty() || regexes.isNotEmpty()
}

/**
 * BuildPrerequisites (generate.cpp:137-171) as far as Android generates them: no DNS-server hijack selectors, no
 * auxiliary endpoints and no address sets. Test builds leave it empty.
 */
internal class Prerequisites {
    var needDirectDnsRules = false
    val directDns = DomainSelectors()
    var needProxyDnsRules = false
    val proxyDns = DomainSelectors()

    /** The direct / proxy rules that depend on the network, in rule order: (DNS server tag, network conditions, sites). */
    val conditionalDns = ArrayList<Triple<String, JsonObject, DomainSelectors>>()

    /** The user's DNS rules that can be used, with their sites; the catalog lists are in [ruleSets]. */
    val userDns = ArrayList<Pair<DnsRule, DomainSelectors>>()

    /** The `ip:` values of the route -> direct rules; they bypass the tun only with enable_tun_routing. */
    val directIpCidrs = ArrayList<String>()

    /** vpn_private_ranges minus every range a non-direct rule takes away from direct (#1741). */
    val bypassedPrivateRanges = ArrayList<String>()

    /** -1 proxy, -2 direct, -5 warp-bypass (proxy without WARP) and every route outbound profile id -> its `route-<n>` tag. */
    val outboundMap = HashMap<Long, String>()

    /**
     * Per-app DNS exits in route-rule order: (dns server tag, chain tag or null when the server exists already,
     * packages, network types). App rules whose chain differs from dns-remote's `proxy` detour need the resolver
     * dialled through their own chain; `buildDnsSection` clones the remote resolver per chain tag and emits one
     * package rule per entry. Consecutive rules sharing server and networks merge into one entry.
     */
    val perAppDns = ArrayList<PerAppDns>()

    /** One hop list per route outbound, exit first. */
    val routeOutboundGroups = ArrayList<List<Long>>()

    /** route.rule_set: tag -> download URL, first-seen order. */
    val ruleSets = LinkedHashMap<String, String>()
}

/** One merged per-app DNS rule of [Prerequisites.perAppDns]. */
internal class PerAppDns(
    /** The DNS server tag the rule routes to (`dns-direct`, or `dns-remote-<chain>` to clone). */
    @JvmField val serverTag: String,
    /** The outbound the clone must detour through; null when [serverTag] names an existing server. */
    @JvmField val chainTag: String?,
    @JvmField val packages: MutableList<String> = mutableListOf(),
    @JvmField val networkTypes: MutableList<String> = mutableListOf(),
)

/** The per-build state of generate.cpp:180-207 that the sections share. */
internal class BuildState(val forTest: Boolean, val ports: PortLease) {
    val carrierPlans = LinkedHashMap<Long, app.rawline.mobile.bg.carrier.CarrierPlan>()
    val selectorCarriers = mutableSetOf<Long>()
    val requiredCarriers = mutableSetOf<Long>()
    var singToXrayTransitioned = false
    var xrayToSingTransitioned = false
    var proxyUsesXray = false
    /** The main proxy is a native bridge that carries TCP only (olcRTC data channels, FreeTurn TCP, DNS tunnels). */
    var proxyTcpOnly = false
    /** Chains with a hop that carries TCP only, by ingress tag: a resolver behind them must be stream-based. */
    val tcpOnlyTags = mutableSetOf<String>()
    /** OpenVPN / OpenConnect hops that carry only the routes their server advertises, by tag (the desktop's vpnGateTags). */
    val vpnGateTags = mutableSetOf<String>()
    var remotePrivateNetworks = false
    var sstpRemoteLan = false
    var sstpDnsTag = ""
    var wireGuardDns = ""
    /** The main WireGuard/AmneziaWG hop's interface MTU; 0 for any other proxy. */
    var wireGuardMtu = 0
    var tunnelDnsLabel: String? = null
    val vpnDnsEndpoints = linkedMapOf<String, String>()
    var vpnStrictDnsTag = ""
    val prerequisites = Prerequisites()

    var error = ""
    val outbounds = JsonArray()
    val endpoints = JsonArray()
    val xrayOutbounds = JsonArray()
    val xrayIngressTags = ArrayList<String>()
    val singIngressTags = ArrayList<String>()
    val singToXrayBridges = ArrayList<BridgeConfig>()
    val xrayToSingBridges = ArrayList<BridgeConfig>()

    /** Names whose HTTPS record a hop's ECH needs to fetch; they must not resolve over the proxy they unlock. */
    val echQueryNames = ArrayList<String>()

    /** DNS tunnel domains; a loopback stub resolver forwarding them back through the Tun must not reach dns-remote. */
    val dnsTunnelDomains = ArrayList<String>()

    /** ECH query name -> the hop's own resolver, key-sorted like the desktop's QMap (generate.cpp:209). */
    val echResolvers = TreeMap<String, String>()

    // BuildConfigResult (generate.h:35-51)
    val coreConfig = JsonObject()
    val routeRuleOrigins = IdentityHashMap<JsonObject, RouteRuleOrigin>()
    var xrayConfig = JsonObject()

    /** The full Xray config that is a hop of the main chain, and the tag its servers dial through ("" = directly). */
    var chainedFullConfig: JsonObject? = null
    var chainedFullConfigNext = ""

    /** [Tags.PROXY_EXPLICIT] when the main server is a full Xray config whose routing would send proxied traffic out directly. */
    var explicitProxyTag: String? = null
    var isXrayNeeded = false
    var tunIPv4Cidr: String? = null
    val xrayFullConfigs = ArrayList<String>()
    var autoSelector: AutoSelectorBuild? = null

    val failed: Boolean get() = error.isNotEmpty()

    /**
     * collectEchQueryName (generate.cpp:1403-1420): without a static config the core fetches the ECH list over DNS
     * first, and via dns-remote that dials the same hop. The core queries query_server_name when set, else the TLS
     * server name, else the dial host.
     */
    fun collectEchQueryName(hop: Outbound) {
        if (!hop.hasTls()) return
        val tls = hop.getTls()
        if (!tls.enabled || !tls.ech.enabled) return
        if (tls.ech.config.isNotEmpty() || tls.ech.config_path.isNotEmpty()) return
        val name = Hosts.toAceHost(tls.ech.serverName.ifEmpty { tls.server_name }.ifEmpty { hop.server }.trim())
        if (name.isEmpty() || Hosts.isIpAddress(name)) return
        if (DnsServers.usableEchResolver(tls.ech.resolver)) {
            if (!echResolvers.containsKey(name)) echResolvers[name] = tls.ech.resolver
        } else if (!echQueryNames.contains(name)) {
            echQueryNames.add(name)
        }
    }

    /** collectDnsTunnelDomains (generate.cpp). */
    fun collectDnsTunnelDomains(hop: Outbound) {
        val domains = when (hop) {
            is Dnstt -> listOf(hop.domain)
            is MasterDns -> hop.domains
            else -> return
        }
        for (domain in domains) {
            // sing-box lower-cases the query name but matches domain_suffix entries verbatim.
            val name = Hosts.toAceHost(domain.trim()).lowercase().removeSuffix(".")
            if (name.isNotEmpty() && !dnsTunnelDomains.contains(name)) dnsTunnelDomains.add(name)
        }
    }

    /** bridgeIngressMismatch (generate.cpp:209-213). */
    fun bridgeIngressMismatch(): String =
        if (xrayToSingBridges.size != singIngressTags.size) "xray to sing-box bridges count does not match ingress tags count" else ""
}
