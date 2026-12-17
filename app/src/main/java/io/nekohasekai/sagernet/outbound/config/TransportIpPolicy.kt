package app.rawline.mobile.outbound.config

import app.rawline.mobile.outbound.BuildContext
import app.rawline.mobile.outbound.Outbound

/**
 * The VK relay bridges (qWDTT, WDTT Plus, CSQTT, MRTT, FreeTurn) carry an IPv4-only netstack, so their tunnel and DNS
 * stay IPv4; the group's front and landing proxies carry all of the traffic too. DNS tunnels, olcRTC and the other
 * SOCKS bridges let their server dial the target, IPv6 included: 1.2.5 made them IPv4-only as well, and a DNSTT whose
 * server reaches YouTube only over IPv6 stopped loading it. Never change saved global settings.
 */
object TransportIpPolicy {
    private val RELAYS = setOf("qwdtt", "csqtt", "mrtt", "wdttplus", "freeturn")

    private fun native(outbound: Outbound?, profiles: ProfileProvider): Boolean = when {
        outbound == null -> false
        outbound.type in RELAYS -> true
        outbound.type == "chain" -> TypeAccess.chainHops(outbound).any { profiles.get(it)?.type in RELAYS }
        else -> false
    }

    fun ipv4Only(profile: Outbound, profiles: ProfileProvider, vararg groupProxies: Long): Boolean =
        native(profile, profiles) || groupProxies.any { it > 0 && native(profiles.get(it), profiles) }

    fun settings(base: GeneratorSettings) = base.copy(
        ipv6Enabled = false, remoteDnsDisableIpv6 = true, fakeIpDisableIpv6 = true,
        resolveDomainStrategy = "ipv4_only",
    )
    fun context(base: BuildContext) = base.copy(directDnsDisableIpv6 = true, defaultDomainStrategy = "ipv4_only")
}
