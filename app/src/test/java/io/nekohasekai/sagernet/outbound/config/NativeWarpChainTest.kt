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

    /** SSH, HTTP and ShadowTLS carry no UDP, so WireGuard WARP is refused there and MASQUE goes over HTTP/2. */
    @Test fun warpOverStreamOnlyServers() {
        val ssh=app.rawline.mobile.outbound.types.Ssh().apply { server="192.0.2.1";serverPort=22;user="u";password="p" }
        fun build(hop:Outbound,mode:String)=ConfigGenerator(ProfileProvider { if(it==1L) hop else null },settings.copy(warpMode=mode)).build(1)
        assertEquals(WarpHop.TCP_ONLY_ERROR,build(ssh,"wireguard").error)
        val masque=build(ssh,"masque")
        assertNull(masque.error)
        assertEquals(2,JsonInput.parseObject(masque.coreConfig).array("endpoints").filterIsInstance<JsonObject>().single().int("http_version"))
        assertNull(build(Socks().apply { server="192.0.2.1";serverPort=1080 },"wireguard").error)
        val shadow=app.rawline.mobile.outbound.types.Shadowsocks()
        val tls=Hop(3,app.rawline.mobile.outbound.types.ShadowTls())
        assertTrue(WarpHop.chainIsTcpOnly(listOf(Hop(2,shadow),tls),0) { false })
        assertFalse(WarpHop.chainIsTcpOnly(listOf(Hop(2,app.rawline.mobile.outbound.types.Trojan()),tls),0) { false })
        // VLESS over QUIC sends datagrams itself; over WebSocket it needs a stream only, from a DNS tunnel too.
        fun vless(transport:String)=app.rawline.mobile.outbound.types.Vless().apply {
            assertTrue(parseFromJson(JsonInput.parseObject("""{"type":"vless","server":"192.0.2.1","server_port":443,"uuid":"00000000-0000-0000-0000-000000000001","transport":{"type":"$transport"}}""")))
        }
        fun own(only:Boolean)=app.rawline.mobile.outbound.types.MasqueClient().apply { version=3;disable_version_fallback=only }
        assertTrue(WarpHop.chainIsTcpOnly(listOf(Hop(2,own(true)),tls),0) { false })
        assertFalse(WarpHop.chainIsTcpOnly(listOf(Hop(2,own(false)),tls),0) { false })
        val dns=Hop(4,Socks())
        assertTrue(WarpHop.chainIsTcpOnly(listOf(Hop(2,vless("quic")),tls),0) { false })
        assertFalse(WarpHop.chainIsTcpOnly(listOf(Hop(2,vless("ws")),tls),0) { false })
        assertFalse(WarpHop.chainIsTcpOnly(listOf(Hop(2,vless("ws")),dns),0) { it===dns })
        assertTrue(WarpHop.chainIsTcpOnly(listOf(Hop(2,Socks()),dns),0) { it===dns })
        assertTrue(WarpHop.chainIsTcpOnly(listOf(dns),0) { it===dns })
    }

    /** A chosen WARP profile replaces the settings' identity, is not nested into itself and is refused once deleted. */
    @Test fun chosenWarpProfile() {
        val own=app.rawline.mobile.outbound.types.WireGuard().apply {
            name="WARP 1";server="192.0.2.77";serverPort=2408;private_key="mine";address=mutableListOf("172.16.0.3/32")
            peer=app.rawline.mobile.outbound.types.WireGuardPeer().also { it.public_key="bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=";it.address="192.0.2.77";it.port=2408 }
        }
        val before=own.exportToJson().toCompact()
        val socks=Socks().apply { server="192.0.2.1";serverPort=1080 }
        val chain=app.rawline.mobile.outbound.types.Chain().apply { list=arrayListOf(1L,5L) }
        val profiles=ProfileProvider { when(it) { 1L->socks;5L->own;6L->chain;else->null } }
        fun build(id:Long,warp:Long)=ConfigGenerator(profiles,settings.copy(warpProfile=warp,warpPrivateKey="")).build(id)
        fun warps(result:GeneratedConfig)=JsonInput.parseObject(result.coreConfig).array("endpoints").filterIsInstance<JsonObject>()
        val wrapped=build(1,5)
        assertNull(wrapped.error)
        assertEquals("mine",warps(wrapped).single { it.string("tag")=="proxy" }.string("private_key"))
        assertTrue(5L in wrapped.involvedProfileIds)
        for(id in listOf(5L,6L)) build(id,5).let { assertNull(it.error);assertEquals(1,warps(it).size) }
        assertEquals(WarpHop.MISSING_ERROR,build(1,9).error)
        assertEquals(before,own.exportToJson().toCompact())
    }

    /** One identity runs once: a rule to the WARP the connection leaves through takes its path, and it is no member behind itself. */
    @Test fun oneWarpIdentityRunsOnce() {
        val own=WarpHop.outbound(settings.copy(warpMode="masque")).apply { name="WARP 1" }
        val socks=Socks().apply { server="192.0.2.1";serverPort=1080 }
        val selector=app.rawline.mobile.outbound.types.AutoSelector().apply { gids=mutableListOf(5) }
        val profiles=mapOf(1L to socks,5L to own,6L to app.rawline.mobile.outbound.types.Chain().apply { list=arrayListOf(1L,5L) },9L to selector)
        val route=RouteProfile().apply {
            default_outbound_id=OutboundIds.PROXY
            rules.add(app.rawline.mobile.route.RouteRule().apply { domain.add("example.com");action="route";outbound_id=5L })
        }
        val off=settings.copy(enableWarp=false)
        for(id in listOf(5L,6L)) {
            val result=ConfigGenerator(ProfileProvider(profiles::get),off,routing=RoutingInput(route,RoutingInput.DEFAULT.catalog)).build(id)
            assertNull(result.error)
            val core=JsonInput.parseObject(result.coreConfig)
            assertEquals(1,core.array("endpoints").filterIsInstance<JsonObject>().size)
            assertTrue(core.obj("route").array("rules").filterIsInstance<JsonObject>().any { "example.com" in it.array("domain").strings() && it.string("outbound")=="proxy" })
        }
        val store=SelectorStore { if(it==5L) SelectorGroup(5,"Tests",-1,-1,null,null,listOf(SelectorMember(1,socks,0,0,""),SelectorMember(5,own,0,0,""))) else null }
        val result=ConfigGenerator(ProfileProvider(profiles::get),settings.copy(warpProfile=5L),
            routing=RoutingInput(RoutingInput.DEFAULT.profile,RoutingInput.DEFAULT.catalog,store)).build(9L)
        assertNull(result.error)
        assertEquals(1,JsonInput.parseObject(result.coreConfig).array("endpoints").filterIsInstance<JsonObject>().size)
        assertEquals(listOf(1L),requireNotNull(result.autoSelector).members.values.toList())
        // Without the common WARP it stays a member, on the path the rule already runs.
        val shared=ConfigGenerator(ProfileProvider(profiles::get),off,routing=RoutingInput(route,RoutingInput.DEFAULT.catalog,store)).build(9L)
        assertNull(shared.error)
        assertEquals(1,JsonInput.parseObject(shared.coreConfig).array("endpoints").filterIsInstance<JsonObject>().size)
        assertEquals(setOf(1L,5L),requireNotNull(shared.autoSelector).members.values.toSet())
        // The same key under another id is the same tunnel: one endpoint, and the shared path is listed once.
        val twin=WarpHop.outbound(settings.copy(warpMode="masque")).apply { name="WARP 2" }
        val withTwin=profiles+(7L to twin)
        val twins=SelectorStore { if(it==5L) SelectorGroup(5,"Tests",-1,-1,null,null,listOf(SelectorMember(1,socks,0,0,""),SelectorMember(5,own,0,0,""),SelectorMember(7,twin,0,0,""))) else null }
        val pair=ConfigGenerator(ProfileProvider(withTwin::get),off,routing=RoutingInput(route,RoutingInput.DEFAULT.catalog,twins)).build(9L)
        assertNull(pair.error)
        assertEquals(1,JsonInput.parseObject(pair.coreConfig).array("endpoints").filterIsInstance<JsonObject>().size)
        assertEquals(2,requireNotNull(pair.autoSelector).members.size)
        val behind=ConfigGenerator(ProfileProvider(withTwin::get),settings.copy(warpProfile=5L)).build(7L)
        assertNull(behind.error)
        assertEquals(1,JsonInput.parseObject(behind.coreConfig).array("endpoints").filterIsInstance<JsonObject>().size)
        // A rule to a chain that ends in the running WARP takes its path too.
        val chained=RouteProfile().apply {
            default_outbound_id=OutboundIds.PROXY
            rules.add(app.rawline.mobile.route.RouteRule().apply { domain.add("example.com");action="route";outbound_id=6L })
        }
        for(config in listOf(off,settings.copy(warpProfile=5L))) {
            val ruled=ConfigGenerator(ProfileProvider(profiles::get),config,routing=RoutingInput(chained,RoutingInput.DEFAULT.catalog)).build(5L)
            assertNull(ruled.error)
            assertEquals(1,JsonInput.parseObject(ruled.coreConfig).array("endpoints").filterIsInstance<JsonObject>().size)
        }
    }

    /** Lists that are already on the phone, a provider's included, are not taken for ones still loading; Block stays Block. */
    @Test fun onlyListsStillLoadingCloseTheRoute() {
        fun route(final:Long)=RouteProfile().apply {
            default_outbound_id=final
            rules.add(app.rawline.mobile.route.RouteRule().apply { rule_set.add("geosite-provider-1");action="route";outbound_id=OutboundIds.PROXY })
        }
        fun closed(route:RouteProfile,ready:Boolean)=app.rawline.mobile.bg.proto.DeferredRuleSets.failClosed(route) { ready }
        assertFalse(closed(route(OutboundIds.DIRECT),true))
        assertTrue(closed(route(OutboundIds.DIRECT),false))
        val block=route(OutboundIds.BLOCK)
        assertFalse(closed(block,false))
        assertEquals(OutboundIds.BLOCK,block.default_outbound_id)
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

    /** A MASQUE profile of the user's own in a chain needs the same as the built-in one. */
    @Test fun ownMasqueReachesUdp443ThroughVisionInAChain() {
        fun flow(exit:Outbound):String {
            val entry=app.rawline.mobile.outbound.types.XrayVless().apply {
                server="192.0.2.1";serverPort=443;uuid="00000000-0000-0000-0000-000000000001";flow="xtls-rprx-vision"
            }
            val profiles=mapOf<Long,Outbound>(1L to entry,2L to exit,3L to app.rawline.mobile.outbound.types.Chain().apply { list=arrayListOf(1,2) })
            val result=ConfigGenerator(ProfileProvider { profiles[it] },settings.copy(enableWarp=false)).build(3)
            assertNull(result.error)
            assertEquals("xtls-rprx-vision",entry.flow)
            return result.xrayConfig.orEmpty().let { Regex("xtls-rprx-vision[-a-z0-9]*").find(it)?.value.orEmpty() }
        }
        assertEquals("xtls-rprx-vision-udp443",flow(WarpHop.outbound(settings.copy(warpMode="masque"))))
        assertEquals("xtls-rprx-vision-udp443",flow(app.rawline.mobile.outbound.types.Tuic().apply { server="192.0.2.2";serverPort=443;uuid="00000000-0000-0000-0000-000000000001";password="p" }))
        assertEquals("xtls-rprx-vision",flow(Socks().apply { server="192.0.2.2";serverPort=1080 }))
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
