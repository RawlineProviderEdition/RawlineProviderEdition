package app.rawline.mobile.outbound.types

import org.junit.Assert.*
import org.junit.Test

class XrayLegacyRuntimeTest {
    @Test fun providerXhttpKeepsRoutingAndUsersWithoutChangingTheSubscription() {
        val profile = Custom().apply {
            subtype = Custom.CUSTOM_XRAY_FULL_CONFIG
            config = """{"outbounds":[{"protocol":"vless","tag":"proxy","settings":{"vnext":[{"address":"example.org","port":443,"users":[{"id":"test-id","flow":"vision","level":2}]}]},"streamSettings":{"network":"xhttp"}},{"protocol":"freedom","tag":"direct"}],"routing":{"domainStrategy":"AsIs"}}"""
        }
        val runtime = profile.xrayRuntimeConfig()
        val out = runtime.array("outbounds")[0] as app.rawline.mobile.outbound.json.JsonObject
        val flat=out.obj("settings")
        assertFalse(flat.contains("vnext"))
        assertEquals("example.org",flat.string("address"))
        assertEquals(443,flat.int("port"))
        assertEquals("test-id",flat.string("id"))
        assertEquals(2,flat.int("level"))
        assertEquals("none",flat.string("encryption"))
        assertEquals("xhttp",out.obj("streamSettings").string("network"))
        assertEquals("AsIs",runtime.obj("routing").string("domainStrategy"))
        assertTrue(profile.config.contains("vnext"))
    }

    @Test fun removedProxySettingsStillDialThroughTheirHop() {
        val profile = Custom().apply {
            subtype = Custom.CUSTOM_XRAY_FULL_CONFIG
            config = """{"outbounds":[{"protocol":"vless","tag":"proxy","settings":{"address":"example.org","port":443,"id":"test-id","encryption":"none"},"proxySettings":{"tag":"front"},"streamSettings":{"network":"tcp"}},{"protocol":"socks","tag":"front","settings":{"address":"example.net","port":1080}}]}"""
        }
        val out = profile.xrayRuntimeConfig().array("outbounds")[0] as app.rawline.mobile.outbound.json.JsonObject
        assertFalse(out.contains("proxySettings"))
        assertEquals("tcp", out.obj("streamSettings").string("network"))
        assertEquals("front", out.obj("streamSettings").obj("sockopt").string("dialerProxy"))
        assertTrue(profile.config.contains("proxySettings"))
    }

    @Test fun oldSingleOutboundAndAmbiguousLists() {
        val profile=Custom().apply { subtype=Custom.CUSTOM_XRAY_OUTBOUND }
        for (protocol in listOf("vmess","vless","http","socks","shadowsocks","trojan")) {
            val key=if(protocol in listOf("vmess","vless")) "vnext" else "servers"
            profile.config="""{"protocol":"$protocol","settings":{"$key":[{"address":"example.org","port":443,"users":[{"id":"abc"}]}]}}"""
            assertEquals("example.org",profile.xrayRuntimeConfig().obj("settings").string("address"))
            profile.config=profile.config.replace("""{"id":"abc"}""","""{"id":"abc"},{"id":"other"}""")
            assertTrue(profile.xrayRuntimeConfig().obj("settings").contains(key))
        }
    }
}
