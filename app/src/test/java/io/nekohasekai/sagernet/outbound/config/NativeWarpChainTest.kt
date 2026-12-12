package app.rawline.mobile.outbound.config

import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.`import`.ProfileImport
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.json.jsonObjectOf
import app.rawline.mobile.outbound.types.OlcRtc
import app.rawline.mobile.outbound.types.Socks
import app.rawline.mobile.route.OutboundIds
import app.rawline.mobile.route.RouteProfile
import org.junit.Assert.*
import org.junit.Test

class NativeWarpChainTest {
    private val settings=GeneratorSettings(vpnMode=true,enableWarp=true,
        warpPrivateKey="private",warpPublicKey="public",warpEp="192.0.2.200:2408",warpIfcAddrs=listOf("172.16.0.2/32"),
        warpMasquePrivateKey="private",warpMasquePeerPublicKey="public",warpMasqueEp="192.0.2.200:443",warpMasqueIfcAddrs=listOf("172.16.0.2/32"))

    private fun checkBridge(profile:Outbound,settings:GeneratorSettings) {
        val before=profile.exportToJson().toCompact()
        val result=ConfigGenerator(ProfileProvider { if(it==1L) profile else null },settings).build(1)
        assertNull(profile.type+": "+result.error,result.error)
        assertEquals(1,result.carrierPlans.size)
        val plan=result.carrierPlans.single()
        val core=JsonInput.parseObject(result.coreConfig)
        val warp=core.array("endpoints").filterIsInstance<JsonObject>().single { it.string("tag")=="proxy" }
        assertEquals("warp-bypass",warp.string("detour"))
        if(profile is OlcRtc) assertEquals(2,warp.int("http_version"))
        val bridge=core.array("outbounds").filterIsInstance<JsonObject>().single { it.string("tag")=="warp-bypass" }
        assertEquals("socks",bridge.string("type"))
        assertEquals(if(profile is OlcRtc) "tcp" else "",bridge.string("network"))
        assertEquals("127.0.0.1",bridge.string("server"));assertEquals(plan.port,bridge.int("server_port"))
        assertEquals(plan.credentials.username,bridge.string("username"));assertEquals(plan.credentials.password,bridge.string("password"))
        assertFalse("The native loopback listener must be reached directly",bridge.contains("detour"))
        assertEquals(before,profile.exportToJson().toCompact())
    }

    @Test fun masqueReachesUdp443ThroughVision() {
        fun flow(mode:String):String {
            val profile=app.rawline.mobile.outbound.types.XrayVless().apply {
                server="192.0.2.1";serverPort=443;uuid="00000000-0000-0000-0000-000000000001";flow="xtls-rprx-vision"
            }
            val result=ConfigGenerator(ProfileProvider { if(it==1L) profile else null },settings.copy(warpMode=mode)).build(1)
            assertNull(result.error)
            return result.xrayConfig.orEmpty().let { Regex("xtls-rprx-vision[-a-z0-9]*").find(it)?.value.orEmpty() }
        }
        assertEquals("xtls-rprx-vision-udp443",flow("masque"))
        assertEquals("xtls-rprx-vision",flow("wireguard"))
    }

    @Test fun coldMasqueRuleSetsUseTheUpstreamProfile() {
        val profile = Socks().apply { server = "192.0.2.1"; serverPort = 1080 }
        fun buildRoute(config: GeneratorSettings, final: Long = OutboundIds.PROXY): JsonObject {
            val route = RouteProfile().apply { default_outbound_id = final }
            val result = ConfigGenerator(ProfileProvider { if (it == 1L) profile else null }, config,
                routing = RoutingInput(route, RoutingInput.DEFAULT.catalog)).build(1)
            assertNull(result.error)
            return JsonInput.parseObject(result.coreConfig).obj("route")
        }
        fun detour(route: JsonObject): String =
            route.array("rule_set").filterIsInstance<JsonObject>().single().obj("http_client").string("detour")

        val masque = settings.copy(warpMode = "masque", adblockEnable = true)
        fun direct(config: GeneratorSettings) = buildRoute(config).array("rule_set")
            .filterIsInstance<JsonObject>().single().bool("rawline_direct_first")
        assertFalse(direct(masque))
        for (mirror in 0..5) assertTrue(direct(masque.copy(directPublicRuleSets = true, rulesetMirror = mirror)))
        assertFalse(direct(masque.copy(directPublicRuleSets = true, deferRuleSets = true)))
        val route = buildRoute(masque)
        assertEquals("proxy", route.string("final"))
        assertEquals("warp-bypass", detour(route))
        assertEquals("", detour(buildRoute(masque, OutboundIds.DIRECT)))
        assertEquals("", detour(buildRoute(masque, OutboundIds.WARP_BYPASS)))
        assertEquals("", detour(buildRoute(masque.copy(enableWarp = false))))
        assertEquals("", detour(buildRoute(masque.copy(warpMode = "wireguard"))))
        assertEquals("proxy", detour(buildRoute(masque.copy(deferRuleSets = true))))
    }

    @Test fun wireGuardAndMasqueKeepTheAuthenticatedNativeEntry() {
        val links=listOf(
            "qwdtt://config?peer=192.0.2.1%3A56002&pass=fixture&hashes=demo_hash_123456789",
            "qwdtt://config?peer=192.0.2.1%3A56000&pass=fixture&hashes=demo_hash_123456789&mode=raw",
            "csqtt://connect?v=2&host=192.0.2.1&peer=46000&password=fixture&hashes=demo_hash_123456789",
            "wdtt://connect?v=1&host=192.0.2.1&dtls=56000&wg=56001&local=9000&password=fixture&hashes=demo_hash_123456789",
            "openflux://v1/TMpBCsIwEAXQu_y1aTCJm4B4EHEhNehAnAmTaUVK7y6ii771W2B65d5ErSOfF9i7FWSMU-vClbhgh0krMh5mrWfvia3oTOU1fNPwW77SXNwoN-K7P6nI87j_cyGE4GKM0aWUkjtsYL2snwAAAP__",
        )
        for(link in links) for(mode in listOf("wireguard","masque")) {
            val profile=ProfileImport.parse(link).outbounds.single()
            if (profile is app.rawline.mobile.outbound.types.Qwdtt) profile.turnAccount = app.rawline.mobile.outbound.json.jsonObjectOf("provider" to "vk", "token" to "fixture", "device_id" to "fixture-device")
            checkBridge(profile,settings.copy(warpMode=mode,warpMasqueHttpMode=2))
        }
    }

    @Test fun tcpOnlyOlcRtcCarriesMasqueHttp2() {
        val profile=OlcRtc().apply { assertTrue(parseFromJson(jsonObjectOf("type" to "olcrtc","room" to "https://meet.example.org/fixture","key" to "a".repeat(64)))) }
        for(mode in listOf(0,1,2)) checkBridge(profile,settings.copy(warpMode="masque",warpMasqueHttpMode=mode))
        val result=ConfigGenerator(ProfileProvider { if(it==1L) profile else null },settings.copy(warpMode="wireguard")).build(1)
        assertEquals(WarpHop.TCP_ONLY_ERROR,result.error)
    }
}
