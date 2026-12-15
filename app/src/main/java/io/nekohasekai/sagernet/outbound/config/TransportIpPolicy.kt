package app.rawline.mobile.outbound.config

import app.rawline.mobile.outbound.BuildContext
import app.rawline.mobile.outbound.Outbound

/**
 * Native transport bridges (qWDTT, CSQTT, olcRTC, DNS tunnels...) dial IPv4 only, as the desktop marks every native
 * transport (generate.cpp ipv4TransportTags). The group's front and landing proxies carry all of the traffic too.
 * Never change saved global settings.
 */
object TransportIpPolicy {
    private fun native(outbound: Outbound?, profiles: ProfileProvider): Boolean = when {
        outbound == null -> false
        outbound is app.rawline.mobile.bg.carrier.NativeCarrier -> true
        outbound.type == "chain" -> TypeAccess.chainHops(outbound).any { profiles.get(it) is app.rawline.mobile.bg.carrier.NativeCarrier }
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
