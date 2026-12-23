package app.rawline.mobile.group

import app.rawline.mobile.database.SubscriptionOptions
import app.rawline.mobile.policy.ManagedSubscriptionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerAddressResolveTest {

    @Test
    fun parsesExactIncyHappHeaders() {
        val headers = mapOf(
            "server-address-resolve-enable" to "1",
            "server-address-resolve-dns-domain" to "https://common.dot.dns.yandex.net/dns-query",
            "server-address-resolve-dns-ip" to "77.88.8.8",
        )
        val config = ServerAddressResolve.read({ headers[it].orEmpty() }, "vless://u@node.example.com:443#NL")
        assertTrue(config.enabled)
        assertTrue(config.active)
        assertEquals("https://common.dot.dns.yandex.net/dns-query", config.dnsDomain)
        assertEquals("77.88.8.8", config.dnsIp)
        assertEquals("https://common.dot.dns.yandex.net/dns-query", config.effectiveDnsDomain())
        assertEquals("77.88.8.8", config.effectiveDnsIp())
    }

    @Test
    fun disableHeaderTurnsOffResolution() {
        val headers = mapOf(
            "server-address-resolve-enable" to "0",
            "server-address-resolve-dns-domain" to "https://common.dot.dns.yandex.net/dns-query",
            "server-address-resolve-dns-ip" to "77.88.8.8",
        )
        val config = ServerAddressResolve.read({ headers[it].orEmpty() }, "")
        assertFalse(config.enabled)
        assertFalse(config.active)
        assertEquals("", config.dnsDomain)
        assertEquals("", config.dnsIp)
        assertEquals("", config.effectiveDnsDomain())
        assertEquals("", config.effectiveDnsIp())
    }

    @Test
    fun headersWinOverBodyCommentLines() {
        val headers = mapOf(
            "server-address-resolve-enable" to "1",
            "server-address-resolve-dns-domain" to "https://common.dot.dns.yandex.net/dns-query",
        )
        val body = """
            #server-address-resolve-enable: 0
            #server-address-resolve-dns-domain: https://dns.google/dns-query
            #server-address-resolve-dns-ip: 77.88.8.8
            vless://u@node.example.com:443#NL
        """.trimIndent()
        val config = ServerAddressResolve.read({ headers[it].orEmpty() }, body)
        assertTrue(config.enabled)
        assertEquals("https://common.dot.dns.yandex.net/dns-query", config.dnsDomain)
        assertEquals("77.88.8.8", config.dnsIp)
    }

    @Test
    fun readsBodyCommentLinesWhenHeadersAbsent() {
        val body = """
            //server-address-resolve-enable: 1
            #server-address-resolve-dns-domain: common.dot.dns.yandex.net
            #server-address-resolve-dns-ip: [2a02:6b8::feed:0ff]
            vless://u@node.example.com:443#NL
        """.trimIndent()
        val config = ServerAddressResolve.read({ "" }, body)
        assertTrue(config.enabled)
        assertEquals("https://common.dot.dns.yandex.net/dns-query", config.dnsDomain)
        assertEquals("2a02:6b8::feed:ff", config.dnsIp)
    }

    @Test
    fun rejectsUnsafeOrMalformedDomainAndIpValues() {
        assertEquals("", ServerAddressResolve.normalizeDnsDomain("http://common.dot.dns.yandex.net/dns-query"))
        assertEquals("", ServerAddressResolve.normalizeDnsDomain("https://user:pass@common.dot.dns.yandex.net/dns-query"))
        assertEquals("", ServerAddressResolve.normalizeDnsDomain("https://common.dot.dns.yandex.net/dns-query#frag"))
        assertEquals("", ServerAddressResolve.normalizeDnsDomain("https://bad host/dns-query"))
        assertEquals("https://doh.example.com:8443/custom", ServerAddressResolve.normalizeDnsDomain("https://doh.example.com:8443/custom"))
        assertEquals("https://doh.example.com/dns-query", ServerAddressResolve.normalizeDnsDomain("https://doh.example.com/"))

        assertEquals("", ServerAddressResolve.normalizeDnsIp("not-an-ip"))
        assertEquals("", ServerAddressResolve.normalizeDnsIp("010.0.0.1"))
        assertEquals("", ServerAddressResolve.normalizeDnsIp("999.88.8.8"))
        assertEquals("", ServerAddressResolve.normalizeDnsIp("fe80::1%eth0"))
        assertEquals("77.88.8.8", ServerAddressResolve.normalizeDnsIp(" 77.88.8.8 "))
        assertEquals("2606:4700:4700::1111", ServerAddressResolve.normalizeDnsIp("[2606:4700:4700::1111]"))
    }

    @Test
    fun defaultsWhenOnlyEnableOrOnlyIpSupplied() {
        val onlyEnable = ServerAddressResolve.Config(enabled = true)
        assertEquals(ServerAddressResolve.DEFAULT_DNS_DOMAIN, onlyEnable.effectiveDnsDomain())
        assertEquals(ServerAddressResolve.DEFAULT_DNS_IP, onlyEnable.effectiveDnsIp())

        val onlyYandexIp = ServerAddressResolve.Config(enabled = true, dnsIp = "77.88.8.8")
        assertEquals("https://common.dot.dns.yandex.net/dns-query", onlyYandexIp.effectiveDnsDomain())
        assertEquals("77.88.8.8", onlyYandexIp.effectiveDnsIp())
    }

    @Test
    fun subscriptionOptionsPersistenceAndPolicyPreservation() {
        assertEquals("{}", SubscriptionOptions().toJsonString())

        val options = SubscriptionOptions(
            serverAddressResolveEnabled = true,
            serverAddressResolveDnsDomain = "https://common.dot.dns.yandex.net/dns-query",
            serverAddressResolveDnsIp = "77.88.8.8",
        )
        val roundTripped = SubscriptionOptions.parse(options.toJsonString())
        assertEquals(options, roundTripped)
        assertEquals(
            ServerAddressResolve.Config(true, "https://common.dot.dns.yandex.net/dns-query", "77.88.8.8"),
            roundTripped.serverAddressResolveConfig(),
        )

        val target = SubscriptionOptions()
        ManagedSubscriptionPolicy.preserveProviderPolicy(options, target)
        assertTrue(target.serverAddressResolveEnabled)
        assertEquals("https://common.dot.dns.yandex.net/dns-query", target.serverAddressResolveDnsDomain)
        assertEquals("77.88.8.8", target.serverAddressResolveDnsIp)
    }

    @Test
    fun providerRouteStoreMergesAndClearsServerAddressResolve() {
        val options = SubscriptionOptions()
        val enabled = ServerAddressResolve.Config(
            enabled = true,
            dnsDomain = "https://common.dot.dns.yandex.net/dns-query",
            dnsIp = "77.88.8.8",
        )
        assertTrue(ProviderRouteStore.mergeServerAddressResolve(options, enabled))
        assertFalse(ProviderRouteStore.mergeServerAddressResolve(options, enabled))
        assertTrue(options.serverAddressResolveEnabled)
        assertEquals("https://common.dot.dns.yandex.net/dns-query", options.serverAddressResolveDnsDomain)
        assertEquals("77.88.8.8", options.serverAddressResolveDnsIp)

        assertTrue(ProviderRouteStore.mergeServerAddressResolve(options, ServerAddressResolve.Config(enabled = false)))
        assertFalse(options.serverAddressResolveEnabled)
        assertEquals("", options.serverAddressResolveDnsDomain)
        assertEquals("", options.serverAddressResolveDnsIp)
        assertFalse(ProviderRouteStore.mergeServerAddressResolve(options, ServerAddressResolve.Config(enabled = false)))
    }
}
