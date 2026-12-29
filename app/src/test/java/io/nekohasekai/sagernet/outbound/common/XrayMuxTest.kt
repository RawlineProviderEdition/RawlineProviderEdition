package app.rawline.mobile.outbound.common

import app.rawline.mobile.outbound.BuildContext
import app.rawline.mobile.outbound.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XrayMuxTest {
    @Test fun absentXhttpExtrasDoNotWarnButMalformedExtrasDo() {
        for (extra in listOf("null", "{}", "")) {
            app.rawline.mobile.validation.ParseDiag.Scope().use { scope ->
                assertTrue(XrayXhttp().parseFromLink("vless://id@example.org:443?type=xhttp&extra=$extra"))
                assertTrue("Unexpected warning for extra=$extra", scope.issues().isEmpty())
            }
        }
        app.rawline.mobile.validation.ParseDiag.Scope().use { scope ->
            XrayXhttp().parseFromLink("vless://id@example.org:443?type=xhttp&extra=broken")
            assertTrue(scope.issues().isNotEmpty())
        }
    }

    @Test fun poolCapAndUdp443RoundTrip() {
        val mux = XrayMultiplex()
        mux.parseFromLink("vless://id@example.org:443?mux=1&mux_max_connections=4&mux_xudp_proxy_udp443=Skip")
        assertEquals(4, mux.maxConnections)
        assertEquals("skip", mux.xudpProxyUDP443)
        val built = mux.build(BuildContext())
        assertEquals(4, (built["maxConnections"] as Number).toInt())
        assertEquals("skip", built["xudpProxyUDP443"])

        val restored = XrayMultiplex()
        restored.parseFromJson(mux.exportToJson())
        assertEquals(4, restored.maxConnections)
        // ParseFromJson also loads the database, so only an import drops values; validate refuses them before a start
        val loaded = XrayMultiplex()
        loaded.parseFromJson(JsonObject().also { it["enabled"] = true; it["xudpProxyUDP443"] = "bogus"; it["maxConnections"] = 99999 })
        assertEquals("bogus", loaded.xudpProxyUDP443)
        assertEquals(99999, loaded.maxConnections)
    }

    @Test fun systemCaOnlyWhenEnabled() {
        val stream = XrayStreamSetting().apply {
            security = "tls"
            tls.serverName = "example.org"
        }
        val outbound = app.rawline.mobile.outbound.json.jsonObjectOf("protocol" to "vless", "streamSettings" to stream.build(BuildContext()).json)
        assertNull(outbound.obj("streamSettings").obj("tlsSettings")["useSystemCA"])
        // The setting applies to the whole Xray outbound (ChainBuilder), the XHTTP download leg included.
        useXraySystemCA(outbound)
        assertTrue(outbound.obj("streamSettings").obj("tlsSettings")["useSystemCA"] == true)
    }

    @Test fun xdriveSurvivesJson() {
        val stream = XrayStreamSetting()
        stream.parseFromJson(app.rawline.mobile.outbound.json.JsonInput.parseObject(
            """{"network":"xdrive","security":"none","address":"front.example","port":443,
            "xdriveSettings":{"service":"Google Drive","remoteFolder":"q","secrets":["a","b","c"],"pollIntervalMs":250}}"""
        ))
        assertEquals("google-drive", stream.xdrive.service)
        assertEquals(250L, stream.xdrive.pollIntervalMs)
        val json = stream.exportToJson()
        assertEquals("front.example", json["address"])
        assertEquals(3, json.obj("xdriveSettings").array("secrets").size)
    }

    /** Xray reads settings.multiplex and refuses negative counts there. */
    @Test fun muxGoesIntoTheSettingsXrayReads() {
        assertEquals(8, XrayMuxSettings(concurrency = 0, xudp_concurrency = 0).build().int("maxInnerConns"))
        val tcpOnly = XrayMuxSettings(concurrency = 4, xudp_concurrency = -1).build()
        assertEquals(1, tcpOnly.int("xudpMaxInnerConns"))
        assertTrue(XrayMuxSettings(concurrency = -1, xudp_concurrency = -1).build().isEmpty())
        val udpOnly = XrayMuxSettings(concurrency = -1, xudp_concurrency = 16).build()
        assertTrue(!udpOnly.contains("maxInnerConns") && !udpOnly.contains("enabled"))

        fun built(link: String): JsonObject {
            val profile = app.rawline.mobile.outbound.types.XrayVless()
            assertTrue(profile.parseFromLink(link))
            return profile.buildXray(BuildContext(xrayMuxDefaultOn = true)).json
        }
        val id = "11111111-1111-4111-8111-111111111111"
        val raw = built("vless://$id@example.org:443?type=raw&encryption=none")
        assertTrue(!raw.contains("mux") && raw.obj("settings").obj("multiplex").int("maxInnerConns") > 0)
        // XHTTP pools connections itself: Keep Default leaves Mux off there, an explicit On does not.
        assertTrue(!built("vless://$id@example.org:443?type=xhttp&encryption=none").obj("settings").contains("multiplex"))
        assertTrue(built("vless://$id@example.org:443?type=xhttp&encryption=none&mux=1").obj("settings").contains("multiplex"))
    }

    @Test fun customConfigsWithTheOldMuxAreConverted() {
        val custom = app.rawline.mobile.outbound.types.Custom().apply {
            subtype = app.rawline.mobile.outbound.types.Custom.CUSTOM_XRAY_OUTBOUND
            config = """{"protocol":"vless","mux":{"enabled":true,"concurrency":-1,"xudpConcurrency":16,"xudpProxyUDP443":"allow"},
                "settings":{"vnext":[{"address":"example.org","port":443,"users":[{"id":"x","encryption":"none"}]}]}}"""
        }
        val result = custom.xrayRuntimeConfig()
        assertTrue(!result.contains("mux") && !result.obj("settings").contains("vnext"))
        val multiplex = result.obj("settings").obj("multiplex")
        assertEquals(16, multiplex.int("xudpMaxInnerConns"))
        assertEquals("allow", multiplex.string("xudpProxyUDP443"))
        assertTrue(!multiplex.contains("maxInnerConns"))
        // settings.multiplex as Xray named its counts before 26.12.22.
        custom.config = """{"protocol":"vless","settings":{"address":"example.org","port":443,"id":"x","encryption":"none",
            "multiplex":{"concurrency":4,"xudpConcurrency":2}}}"""
        val renamed = custom.xrayRuntimeConfig().obj("settings").obj("multiplex")
        assertEquals(4, renamed.int("maxInnerConns"))
        assertEquals(2, renamed.int("xudpMaxInnerConns"))
        assertTrue(!renamed.contains("concurrency") && !renamed.contains("xudpConcurrency"))
    }
}
