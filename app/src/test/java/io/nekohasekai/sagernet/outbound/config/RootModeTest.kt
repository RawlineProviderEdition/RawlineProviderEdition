package app.rawline.mobile.outbound.config

import app.rawline.mobile.bg.carrier.VpnListenerPolicy
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.types.Socks
import org.junit.Assert.*
import org.junit.Test

class RootModeTest {
    private val base = GeneratorSettings(
        vpnMode = true, rootMode = true, rootHideInterface = true, appProxyEnabled = true, fakeDns = true,
        mixedUsername = "app-user", mixedPassword = "01234567890123456789012345678901",
        perAppEnabled = true, perAppBypass = true, perAppPackages = listOf("com.example.direct"),
        perAppAllowedUids = listOf(10001), blockUnownedTun = true, tunStack = "system",
    )

    private fun build(settings: GeneratorSettings): GeneratedConfig {
        val profile = Socks().apply { server = "192.0.2.1"; serverPort = 1080 }
        return ConfigGenerator(ProfileProvider { profile }, settings).build(1).also { assertNull(it.error) }
    }

    private fun GeneratedConfig.core() = JsonInput.parseObject(coreConfig)
    private fun JsonObject.inbounds() = array("inbounds").map { it as JsonObject }
    private fun JsonObject.rules() = obj("route").array("rules").map { it as JsonObject }

    @Test fun hiddenTunGetsTheNetworksMtuAndGvisor() {
        val result = build(base)
        val tun = result.core().inbounds().single { it.string("type") == "tun" }
        assertEquals(1500, tun.int("mtu"))
        assertEquals("gvisor", tun.string("stack"))
        assertFalse(tun.contains("auto_redirect"))
        assertEquals("com.example.direct", tun.array("exclude_package").single().toString().trim('"'))
        assertNull(result.rootTproxy)
        VpnListenerPolicy.check(result.coreConfig)
    }

    @Test fun visibleTunKeepsTheUsersStackAndMtu() {
        val tun = build(base.copy(rootHideInterface = false, tunMtu = 1400)).core().inbounds().single { it.string("type") == "tun" }
        assertEquals(1400, tun.int("mtu"))
        assertEquals("system", tun.string("stack"))
    }

    /** Root also carries other apps' DNS and tethered devices, which the app and owner guards would refuse. */
    @Test fun rootHasNoAppGuardsAndNoFakeIp() {
        val core = build(base).core()
        assertTrue(core.rules().none { it.string("type") == "logical" && it.string("action") == "reject" })
        assertFalse(core.toCompact().contains("\"fakeip\""))
    }

    @Test fun tproxyReplacesTheTunInTheRulesToo() {
        val result = build(base.copy(rootTproxy = true, resolveDomainStrategy = "prefer_ipv4"))
        val core = result.core()
        assertTrue(core.inbounds().none { it.string("type") == "tun" })
        val tproxy = core.inbounds().single { it.string("tag") == Tags.TPROXY_IN }
        assertEquals(ConfigGenerator.ROOT_TPROXY_TYPE, tproxy.string("type"))
        assertTrue(tproxy.int("listen_port") > 0)
        assertTrue(core.inbounds().any { it.string("tag") == Tags.DNS_IN })
        assertFalse(core.obj("route").toCompact().contains("\"tun-in\""))
        assertEquals(listOf("com.example.direct"), result.rootTproxy!!.excludePackages)
        assertTrue(result.rootTproxy!!.includePackages.isEmpty())
        VpnListenerPolicy.check(result.coreConfig, tproxy = true)
        assertThrows(IllegalStateException::class.java) { VpnListenerPolicy.check(result.coreConfig) }
    }

    @Test fun vpnWithRootOnlyAddsTheRedirect() {
        val vpn = base.copy(rootMode = false, fakeDns = false)
        val plain = build(vpn).core().inbounds().single { it.string("type") == "tun" }
        val redirect = build(vpn.copy(rootVpnRedirect = true)).core().inbounds().single { it.string("type") == "tun" }
        assertFalse(plain.contains("auto_redirect"))
        assertTrue(redirect.toCompact().contains("\"auto_redirect\":true"))
        assertEquals("system", redirect.string("stack"))
    }
}
