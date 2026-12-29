package app.rawline.mobile.outbound.config

import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

/** The "auto" servers of a subscription: full Xray configs whose routing ends in a balancer. */
class XrayBalancersTest {
    private fun config(): JsonObject = JsonInput.parseObject("""{"remarks":"Auto","inbounds":[{"tag":"socks","protocol":"socks","port":10808}],
        "outbounds":[{"tag":"direct","protocol":"freedom"},{"tag":"proxy-1","protocol":"vless","settings":{}},
        {"tag":"proxy-2","protocol":"trojan","settings":{},"streamSettings":{"sockopt":{"dialerProxy":"frag"}}},{"tag":"frag","protocol":"freedom"},{"tag":"block","protocol":"blackhole"}],
        "routing":{"balancers":[{"tag":"best","selector":["proxy"],"strategy":{"type":"leastPing"}}],
        "rules":[{"type":"field","domain":["geosite:private"],"outboundTag":"direct"},{"type":"field","inboundTag":["socks"],"balancerTag":"best"}]}}""")
    private fun JsonObject.objects(key: String) = array(key).filterIsInstance<JsonObject>()

    @Test fun preparingGivesTheBalancerItsTrafficItsChecksAndAFallback() {
        val config = config()
        XrayBalancers.prepare(config, "bridge")
        val balancer = config.obj("routing").objects("balancers").single()
        assertEquals("a server, never the direct outbound", "proxy-1", balancer.string("fallbackTag"))
        assertEquals(listOf("proxy"), config.obj("observatory").array("subjectSelector").strings())
        assertEquals(listOf("socks", "bridge"), config.obj("routing").objects("rules").last().array("inboundTag").strings())
    }

    @Test fun aProvidersOwnChecksAndFallbackStay() {
        val config = config()
        config["burstObservatory"] = JsonObject()
        config.obj("routing").objects("balancers").single()["fallbackTag"] = "direct"
        XrayBalancers.prepare(config, "bridge")
        assertFalse(config.contains("observatory"))
        assertEquals("direct", config.obj("routing").objects("balancers").single().string("fallbackTag"))
    }

    @Test fun splittingNamesEveryServerAndKeepsItsDialPath() {
        val servers = XrayBalancers.split(config())
        assertEquals(listOf("Auto · proxy-1", "Auto · proxy-2"), servers.map { it.name })
        assertFalse(servers[0].whole); assertEquals("vless", servers[0].config.string("protocol"))
        assertTrue(servers[1].whole)
        val own = servers[1].config
        assertFalse(own.obj("routing").contains("balancers"))
        assertEquals("proxy-2", own.objects("outbounds").first().string("tag"))
        assertEquals("proxy-2", own.obj("routing").objects("rules").last().string("outboundTag"))
        assertTrue(XrayBalancers.split(JsonInput.parseObject("""{"outbounds":[{"tag":"a","protocol":"vless"}]}""")).isEmpty())
    }

    @Test fun aChainKeepsTheProvidersServersApartFromItsOwnHops() {
        val generated = JsonInput.parseObject("""{"log":{},"inbounds":[{"tag":"in"}],"outbounds":[{"tag":"hop","protocol":"loopback"},{"tag":"next","protocol":"vless"}],
            "routing":{"rules":[{"inboundTag":["in"],"outboundTag":"hop"}]}}""")
        val result = XrayBalancers.chain(generated, config(), "next")
        val outbounds = result.objects("outbounds").associateBy { it.string("tag") }
        fun dialer(tag: String) = outbounds.getValue(tag).obj("streamSettings").obj("sockopt").string("dialerProxy")
        val next = XrayBalancers.CHAIN_TAG_PREFIX + "next"
        assertTrue(next in outbounds)
        assertEquals(next, dialer("proxy-1")); assertEquals("frag", dialer("proxy-2")); assertEquals("the end of the dial path", next, dialer("frag"))
        assertEquals("direct traffic stays direct", "", dialer("direct"))
        assertEquals("the app's rules come first", XrayBalancers.CHAIN_TAG_PREFIX + "hop", result.obj("routing").objects("rules").first().string("outboundTag"))
        assertEquals("in", result.objects("inbounds").single().string("tag"))
    }
}
