package app.rawline.mobile.route

import app.rawline.mobile.outbound.json.JsonInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A server test without the provider's geo file keeps everything but the rules that need it. */
class ProviderGeoTestRulesTest {
    /** Geo data that is not there costs only its own rules, and never sends the server's sites past the VPN. */
    @Test fun lostCategoriesTakeOnlyTheirOwnRules() {
        fun profile(globalProxy: Boolean) = ProviderRouting.profile(JsonInput.parseObject(
            """{"Name":"P","GlobalProxy":$globalProxy,"BlockSites":["geosite:missing"],"DirectSites":["geosite:missing","domain:example.com"],"ProxyIp":["geoip:missing","geoip:kept"],"ProxySites":["geosite:missing"]}"""), "Happ")
        val lost = setOf("geosite:missing", "geoip:missing")
        val open = profile(true)
        val before = open.rules.size
        assertFalse(ProviderGeoAssets.dropLost(open, lost))
        assertEquals(before - 2, open.rules.size)
        assertEquals(listOf("example.com"), open.rules.single { it.name == "DirectSites" }.domain_suffix.toList())
        assertEquals(listOf("geoip:kept"), open.rules.single { it.name == "ProxyIp" }.rule_set.toList())
        val closed = profile(false)
        assertTrue(ProviderGeoAssets.dropLost(closed, lost))
        assertEquals(OutboundIds.PROXY, closed.default_outbound_id)
        assertFalse(ProviderGeoAssets.dropLost(profile(false), setOf("geosite:other")))
    }

    private val config = """{"routing":{"rules":[{"domain":["geosite:ru"],"outboundTag":"direct"},{"ip":["!geoip:ru"],"outboundTag":"proxy"},""" +
        """{"domain":["example.com"],"outboundTag":"block"}]},"dns":{"hosts":{"geosite:ru":"192.0.2.1","example.com":"192.0.2.2"},"servers":[{"address":"1.1.1.1","domains":["geosite:ru"]},"8.8.8.8"]},"outbounds":[{"tag":"proxy"}]}"""

    @Test fun rulesAndDnsServersNamingTheMissingFileGo() {
        val noSites = JsonInput.parseObject(ProviderGeoAssets.withoutGeoRules(config, "geosite"))
        assertEquals(listOf("proxy", "block"), noSites.obj("routing").array("rules").map { (it as app.rawline.mobile.outbound.json.JsonObject).string("outboundTag") })
        assertEquals(listOf("8.8.8.8"), noSites.obj("dns").array("servers").strings())
        assertEquals(listOf("example.com"), noSites.obj("dns").obj("hosts").keys())
        assertEquals(1, noSites.array("outbounds").size)
        val noIps = JsonInput.parseObject(ProviderGeoAssets.withoutGeoRules(config, "geoip"))
        assertEquals(listOf("direct", "block"), noIps.obj("routing").array("rules").map { (it as app.rawline.mobile.outbound.json.JsonObject).string("outboundTag") })
        assertEquals("not json", ProviderGeoAssets.withoutGeoRules("not json", "geoip"))
    }
}
