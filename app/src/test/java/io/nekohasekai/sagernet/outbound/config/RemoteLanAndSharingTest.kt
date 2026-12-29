package app.rawline.mobile.outbound.config

import app.rawline.mobile.outbound.json.JsonArray
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.json.jsonObjectOf
import app.rawline.mobile.outbound.types.OpenConnect
import app.rawline.mobile.outbound.types.Socks
import app.rawline.mobile.outbound.types.Qwdtt
import app.rawline.mobile.outbound.BuildContext
import app.rawline.mobile.bg.carrier.VpnListenerPolicy
import org.junit.Assert.*
import org.junit.Test

class RemoteLanAndSharingTest {
    @Test fun routerManagedWireGuardUsesRouterDnsWithoutLocalSiteRules() {
        val wg = app.rawline.mobile.outbound.types.WireGuard()
        assertTrue(wg.parseFromLink("""
            [Interface]
            PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
            Address = 10.10.0.2/32, fd00::a0a:2/128
            DNS = 192.168.1.1
            MTU = 1376
            [Peer]
            PublicKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAE=
            AllowedIPs = 0.0.0.0/0, ::/0
            PersistentKeepalive = 25
            Endpoint = 192.0.2.1:51820
        """.trimIndent()))
        val saved = app.rawline.mobile.outbound.types.WireGuard()
        assertTrue(saved.parseFromJson(wg.exportToJson()))
        for (bypass in listOf(false, true)) for (block in listOf(false, true)) {
            val result = ConfigGenerator(ProfileProvider { saved }, GeneratorSettings(vpnMode=true, bypassLan=bypass,
                remoteDns="https://cloudflare-dns.com/dns-query", blockQuic=block)).build(1)
            assertNull(result.error)
            val root = JsonInput.parseObject(result.coreConfig)
            val remote = root.obj("dns").array("servers").filterIsInstance<JsonObject>().single { it.string("tag")=="dns-remote" }
            assertEquals("udp/wireguard",result.tunnelDnsLabel)
            assertEquals("192.168.1.1",remote.string("server"))
            assertEquals("proxy",remote.string("detour"))
            assertEquals("proxy",root.obj("route").string("final"))
            val rules = root.obj("route").array("rules").filterIsInstance<JsonObject>()
            assertTrue(rules.any { it.string("action")=="hijack-dns" })
            // WireGuard follows the one Block QUIC switch like every other proxy.
            assertEquals(block, rules.any { it.string("action")=="reject" && it.int("port")==443 })
            assertEquals(1376,root.array("endpoints").filterIsInstance<JsonObject>().first { it.string("tag")=="proxy" }.int("mtu"))
            // The TUN interface takes the WireGuard MTU (1500 by default), as the WireGuard apps set it.
            assertEquals(1376,root.array("inbounds").filterIsInstance<JsonObject>().first { it.string("type")=="tun" }.int("mtu"))
        }
    }

    @Test fun wireGuardAllowedNetworksSurviveImportAndExport() {
        val config = """
            [Interface]
            PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
            Address = 10.0.0.2/32
            DNS = 10.0.0.1, 10.0.0.3, 10.0.0.1
            [Peer]
            PublicKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAE=
            AllowedIPs = 10.8.0.0/24, fd00:800::/64
            Endpoint = [2001:db8::8]:51820
        """.trimIndent()
        val profile = app.rawline.mobile.outbound.types.WireGuard()
        assertTrue(profile.parseFromLink(config))
        val networks = listOf("10.8.0.0/24", "fd00:800::/64")
        assertEquals(networks, profile.peer.build(BuildContext()).array("allowed_ips").toList())
        val restored = app.rawline.mobile.outbound.types.WireGuard()
        assertTrue(restored.parseFromJson(profile.exportToJson()))
        assertEquals(networks, restored.peer.allowedNetworks())
        assertTrue(restored.parseFromLink(profile.exportToLink()))
        assertEquals(networks, restored.peer.allowedNetworks())
        assertTrue(profile.exportWireGuardConf()!!.contains("AllowedIPs = 10.8.0.0/24, fd00:800::/64"))
        assertFalse(app.rawline.mobile.outbound.types.WireGuard().parseFromLink(config.replace("10.8.0.0/24", "invalid")))
    }

    @Test fun wireGuardRoutesBrowsersByDomainAndAppsByPackage() {
        val wg = app.rawline.mobile.outbound.types.WireGuard()
        assertTrue(wg.parseFromLink("""
            [Interface]
            PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
            Address = 10.0.0.2/32
            DNS = 10.0.0.1, 10.0.0.3, 10.0.0.1
            [Peer]
            PublicKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAE=
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = 192.0.2.1:51820
        """.trimIndent()))
        val route = app.rawline.mobile.route.RouteProfile.defaultProfile().apply {
            default_outbound_id = app.rawline.mobile.route.OutboundIds.DIRECT
            rules.add(app.rawline.mobile.route.RouteRule().apply {
                domain_suffix.add("example.org")
                outbound_id = app.rawline.mobile.route.OutboundIds.PROXY
            })
            rules.add(app.rawline.mobile.route.RouteRule().apply {
                package_name.add("org.example.app")
                outbound_id = app.rawline.mobile.route.OutboundIds.PROXY
            })
        }
        for (block in listOf(false,true)) {
            val result = ConfigGenerator(ProfileProvider { wg }, GeneratorSettings(vpnMode=true,blockQuic=block),
                routing=RoutingInput(route,app.rawline.mobile.route.RuleSetCatalog(emptyList()))).build(1)
            assertNull(result.error)
            val generated = JsonInput.parseObject(result.coreConfig)
            val addresses = generated.obj("dns").array("servers").filterIsInstance<JsonObject>()
                .filter { it.string("detour")=="proxy" }.map { it.string("server") }
            assertEquals(listOf("10.0.0.1","10.0.0.3"), addresses)
            val config = generated.obj("route")
            assertEquals("direct",config.string("final"))
            val rules = config.array("rules").filterIsInstance<JsonObject>()
            val sniff = rules.indexOfFirst { it.string("action")=="sniff" }
            assertEquals(block, rules.any { it.string("action")=="reject" && it.toCompact().contains("example.org") })
            assertFalse(generated.obj("dns").contains("optimistic"))
            val site = rules.indexOfFirst { it.array("domain_suffix").contains("example.org") && it.string("outbound")=="proxy" }
            assertTrue(sniff >= 0 && site > sniff)
            assertTrue(rules.any { it.array("package_name").contains("org.example.app") && it.string("outbound")=="proxy" })
        }
    }

    @Test fun sstpServerDnsUsesItsAuthenticatedBridgeAndLeavesSavedDnsAlone() {
        val profile=app.rawline.mobile.outbound.types.Sstp().apply { server="vpn.example.org";username="user";password="secret" }
        val settings=GeneratorSettings(vpnMode=true,remoteDns="https://cloudflare-dns.com/dns-query")
        for(enabled in listOf(false,true)) {
            profile.useServerDns=enabled
            val result=ConfigGenerator(ProfileProvider { if(it==1L) profile else null },settings).build(1)
            assertNull(result.error)
            val remote=JsonInput.parseObject(result.coreConfig).obj("dns").array("servers").filterIsInstance<JsonObject>().first { it.string("tag")=="dns-remote" }
            assertEquals(if(enabled) "tcp" else "https",remote.string("type"))
            assertEquals(if(enabled) "127.0.0.53" else "cloudflare-dns.com",remote.string("server"))
            assertEquals("proxy",remote.string("detour"))
            assertEquals("https://cloudflare-dns.com/dns-query",settings.remoteDns)
        }
    }

    @Test fun wireGuardDnsLineIsTheRemoteResolverThroughTheTunnel() {
        val profile=app.rawline.mobile.outbound.types.WireGuard()
        assertTrue(profile.parseFromLink(listOf("[Interface]", "PrivateKey = wFNC2jmaWZaW3SrWi4FpXDQmVM8KPgtwlahJ8or8i1g=",
            "Address = 10.88.3.164/32", "DNS = 1.1.1.1", "", "[Peer]", "PublicKey = tjMSwMQMt0wGxNHzOQhYuY20//KhyQpAYPpcexim00s=",
            "Endpoint = wg.example.org:51111", "AllowedIPs = 0.0.0.0/0").joinToString("\n")))
        val settings=GeneratorSettings(vpnMode=true,remoteDns="https://8.8.8.8/dns-query")
        val config=JsonInput.parseObject(ConfigGenerator(ProfileProvider { if(it==1L) profile else null },settings).build(1).coreConfig)
        val remote=config.obj("dns").array("servers").filterIsInstance<JsonObject>().first { it.string("tag")=="dns-remote" }
        assertEquals("udp",remote.string("type"));assertEquals("1.1.1.1",remote.string("server"));assertEquals("proxy",remote.string("detour"))
        // The core's endpoint has no DNS field; the line stays in the saved profile only.
        assertFalse(config.array("endpoints").filterIsInstance<JsonObject>().any { it.contains("dns") })
        assertEquals(listOf("1.1.1.1"),app.rawline.mobile.outbound.types.WireGuard().apply { parseFromJson(profile.exportToJson()) }.dns)
    }

    @Test fun openConnectCamouflageSecretReachesTheServerUrl() {
        // Issue 39: ocserv camouflage takes https://host/?secret; the core gets the query with the address.
        val pasted = OpenConnect().apply { assertTrue(setServerUrl("https://my.vpn.info/?secret")) }
        assertEquals("my.vpn.info/?secret", pasted.composeServer())
        assertEquals("my.vpn.info/?secret", OpenConnect().apply { server = "my.vpn.info"; server_path = "?secret" }.composeServer())
    }

    @Test fun openConnectAndOpenVpnDnsModesReachTheirEndpoint() {
        for(mode in listOf("none","prefer","strict")) for(type in listOf("openconnect","openvpn")) {
            val profile=if(type=="openconnect") OpenConnect().apply { server="vpn.example.org";tunnel_dns=mode }
                else app.rawline.mobile.outbound.types.OpenVpn().apply { server="vpn.example.org";tunnel_dns=mode }
            val result=ConfigGenerator(ProfileProvider { if(it==1L) profile else null },GeneratorSettings(vpnMode=true)).build(1)
            assertNull(result.error)
            val dns=JsonInput.parseObject(result.coreConfig).obj("dns")
            val vpn=dns.array("servers").filterIsInstance<JsonObject>().firstOrNull { it.string("tag")=="dns-vpn-proxy" }
            assertEquals(mode!="none",vpn!=null)
            if(vpn!=null) {
                assertEquals(type,vpn.string("type"));assertEquals("proxy",vpn.string("endpoint"))
                assertEquals(mode=="strict",vpn.bool("accept_default_resolvers"))
                assertTrue(dns.array("rules").filterIsInstance<JsonObject>().any { it.array("preferred_by").contains("dns-vpn-proxy") })
            }
            assertEquals(if(mode=="strict") "dns-vpn-proxy" else "dns-remote",(dns.array("rules").last() as JsonObject).string("server"))
        }
    }
    @Test fun lanControlsRemainIndependentWithServerRouteSelection() {
        for(remote in listOf(false,true)) for(bypass in listOf(false,true))
            for(sharing in listOf(false,true)) for(legacyLan in listOf(false,true)) {
                val profile=if(remote) OpenConnect().apply { server="vpn.example.org" }
                    else Socks().apply { server="192.0.2.1";serverPort=1080 }
                val result=ConfigGenerator(ProfileProvider { profile },GeneratorSettings(
                    vpnMode=true,bypassLan=bypass,lanSharingEnabled=sharing,
                    inboundAddress=if(legacyLan) "::" else "127.0.0.1",
                    mixedUsername="sharing-user",mixedPassword="01234567890123456789012345678901"
                )).build(1)
                assertNull(result.error)
                VpnListenerPolicy.check(result.coreConfig,sharing)
                val config=JsonInput.parseObject(result.coreConfig)
                val inbounds=config.array("inbounds").filterIsInstance<JsonObject>()
                val tun=inbounds.first { it.string("type")=="tun" }
                assertEquals(bypass && !remote,tun.array("route_exclude_address").contains("192.168.0.0/16"))
                assertEquals(sharing,inbounds.any { it.string("type")=="socks" })
                val rules=config.obj("route").array("rules").filterIsInstance<JsonObject>()
                assertEquals(remote,rules.any { it.bool("ip_is_private") && it.array("preferred_by").contains("proxy") })
                assertEquals(remote && bypass,rules.any { it.bool("ip_is_private") && it.string("outbound")=="direct" })
                assertFalse(rules.any { it.bool("ip_is_private") && it.string("outbound")=="proxy" && it.array("preferred_by").isEmpty() })
            }
    }
    @Test fun connectedLanPrecedesBroadVpnIncludesOnlyWhenBypassIsOn() {
        for (profile in listOf(OpenConnect().apply { server="vpn.example.org" },
            app.rawline.mobile.outbound.types.OpenVpn().apply { server="vpn.example.org" })) {
            for (bypass in listOf(true, false)) {
                val settings = GeneratorSettings(vpnMode=true, bypassLan=bypass,
                    localLanCidrs=listOf("192.168.31.0/24", "203.0.113.0/24", "0.0.0.0/0"))
                val result = ConfigGenerator(ProfileProvider { profile }, settings).build(1)
                assertNull(result.error)
                val rules = JsonInput.parseObject(result.coreConfig).obj("route").array("rules").filterIsInstance<JsonObject>()
                val local = rules.indexOfFirst { it.string("outbound") == "direct" && it.array("ip_cidr").contains("192.168.31.0/24") }
                val vpn = rules.indexOfFirst { it.array("preferred_by").contains("proxy") }
                assertTrue(vpn >= 0)
                if (bypass) {
                    assertTrue(local in 0 until vpn)
                    assertEquals(1, rules[local].array("ip_cidr").size)
                } else assertEquals(-1, local)
            }
        }
    }

    @Test fun remoteLanUsesAdvertisedRoutesForOpenConnectAndOpenVpn() {
        for(profile in listOf(OpenConnect().apply { server="vpn.example.org" },
            app.rawline.mobile.outbound.types.OpenVpn().apply { server="vpn.example.org" })) {
            val result=ConfigGenerator(ProfileProvider { profile },GeneratorSettings(vpnMode=true)).build(1)
            assertNull(result.error)
            val rules=JsonInput.parseObject(result.coreConfig).obj("route").array("rules").filterIsInstance<JsonObject>()
            val preferred=rules.indexOfFirst { it.array("preferred_by").contains("proxy") }
            val local=rules.indexOfFirst { it.bool("ip_is_private") && it.string("outbound")=="direct" }
            assertTrue("Missing preferred routes for ${profile.type}",preferred>=0)
            assertTrue(local>preferred)
        }
    }
    @Test fun sstpAndIpsecReachTheServersLanButKeepThePhonesOwnNetwork() {
        val profiles = listOf(
            app.rawline.mobile.outbound.types.Sstp().apply { server = "vpn.example.org"; username = "user"; password = "secret" },
            app.rawline.mobile.outbound.types.Ipsec(true).apply {
                assertTrue(parseFromJson(jsonObjectOf("type" to "l2tp", "server" to "vpn.example.org",
                    "username" to "user", "password" to "secret", "psk" to "test-key")))
            },
            app.rawline.mobile.outbound.types.Ipsec(false).apply {
                assertTrue(parseFromJson(jsonObjectOf("type" to "ikev2", "server" to "vpn.example.org",
                    "username" to "user", "password" to "secret")))
            },
        )
        for (profile in profiles) checkLocalLanBypass(profile)
    }

    private fun checkLocalLanBypass(profile: app.rawline.mobile.outbound.Outbound) {
        val result=ConfigGenerator(ProfileProvider { profile },GeneratorSettings(vpnMode=true,localLanCidrs=listOf("192.168.31.0/24"))).build(1)
        assertNull(result.error)
        val config=JsonInput.parseObject(result.coreConfig)
        val rules=config.obj("route").array("rules").filterIsInstance<JsonObject>()
        val remote=rules.indexOfFirst { it.bool("ip_is_private") && it.string("outbound")=="proxy" }
        assertTrue(remote>=0)
        assertTrue(remote<rules.indexOfFirst { it.bool("ip_is_private") && it.string("outbound")=="direct" })
        val tun=config.array("inbounds").filterIsInstance<JsonObject>().first { it.string("type")=="tun" }
        assertFalse(tun.array("route_exclude_address").contains("192.168.0.0/16"))
        assertTrue(tun.array("route_exclude_address").contains("192.168.31.0/24"))
        val overlapping = ConfigGenerator(ProfileProvider { profile }, GeneratorSettings(vpnMode = true,
            bypassLan = false, localLanCidrs = listOf("192.168.31.0/24"))).build(1)
        assertNull(overlapping.error)
        val overlappingTun = JsonInput.parseObject(overlapping.coreConfig).array("inbounds")
            .filterIsInstance<JsonObject>().first { it.string("type") == "tun" }
        assertFalse(overlappingTun.array("route_exclude_address").contains("192.168.31.0/24"))
    }
    @Test fun openConnectPreservesTheEscapedHttpsPath() {
        val profile = OpenConnect()
        assertTrue(profile.setServerUrl("https://vpn.example.org:444/team%2Fbranch/%3F"))
        val expected = "vpn.example.org:444/team%2Fbranch/%3F"
        assertEquals(expected, profile.build(BuildContext()).json.string("server"))
        val restored = OpenConnect()
        assertTrue(restored.parseFromJson(profile.exportToJson()))
        assertEquals(expected, restored.composeServer())
        assertTrue(profile.setServerUrl("https://vpn.example.org/?0ret6rew"))
        assertEquals("vpn.example.org/?0ret6rew", profile.build(BuildContext()).json.string("server"))
        assertTrue(restored.parseFromJson(profile.exportToJson()))
        assertEquals("vpn.example.org/?0ret6rew", restored.composeServer())
        assertFalse(profile.setServerUrl("https://vpn.example.org/group#fragment"))
    }
    @Test fun explicitUserLanRoutePrecedesServerPreference() {
        val profile=OpenConnect().apply { server="vpn.example.org" }
        val route=app.rawline.mobile.route.RouteProfile.defaultProfile().apply {
            rules.add(app.rawline.mobile.route.RouteRule().apply {
                name="Local printer";ip_cidr.add("192.168.1.25/32")
                action="route";outbound_id=app.rawline.mobile.route.OutboundIds.DIRECT
            })
        }
        val result=ConfigGenerator(ProfileProvider { profile },GeneratorSettings(vpnMode=true),
            routing=RoutingInput(route,app.rawline.mobile.route.RuleSetCatalog(emptyList()))).build(1)
        assertNull(result.error)
        val rules=JsonInput.parseObject(result.coreConfig).obj("route").array("rules").filterIsInstance<JsonObject>()
        val userRule=rules.indexOfFirst { it.array("ip_cidr").contains("192.168.1.25/32") && it.string("outbound")=="direct" }
        assertTrue(userRule>=0)
        assertTrue(userRule<rules.indexOfFirst { it.array("preferred_by").contains("proxy") })
    }
    @Test fun sharingIsExplicitAndAlwaysAuthenticated() {
        val profile=Socks().apply { server="192.0.2.1";serverPort=1080 }
        val result=ConfigGenerator(ProfileProvider { profile },GeneratorSettings(vpnMode=true,
            mixedInboundEnabled=false,lanSharingEnabled=true,mixedAuth=false,
            mixedUsername="sharing-user",mixedPassword="01234567890123456789012345678901")).build(1)
        assertNull(result.error)
        VpnListenerPolicy.check(result.coreConfig,true)
        try { VpnListenerPolicy.check(result.coreConfig);fail("LAN opened without explicit permission") } catch(_:IllegalStateException) {}
        val mixed=JsonInput.parseObject(result.coreConfig).array("inbounds").filterIsInstance<JsonObject>().first { it.string("type")=="socks" }
        assertEquals("0.0.0.0",mixed.string("listen"))
        assertEquals(1,mixed.array("users").size)
    }
    @Test fun qwdttUsesRuntimeIpv4WithoutChangingGlobalPreferences() {
        val original=GeneratorSettings(vpnMode=true,ipv6Enabled=true,remoteDnsDisableIpv6=false)
        assertTrue(TransportIpPolicy.ipv4Only(Qwdtt(),ProfileProvider { null }))
        assertTrue(TransportIpPolicy.ipv4Only(app.rawline.mobile.outbound.types.Csqtt(),ProfileProvider { null }))
        assertFalse(TransportIpPolicy.ipv4Only(Socks(),ProfileProvider { null }))
        // The VK relays are IPv4-only, and a group's front or landing relay carries all traffic. DNS tunnels and olcRTC
        // let their server dial IPv6 (1.2.5 broke a DNSTT whose server reaches YouTube only over IPv6).
        assertFalse(TransportIpPolicy.ipv4Only(app.rawline.mobile.outbound.types.OlcRtc(),ProfileProvider { null }))
        assertFalse(TransportIpPolicy.ipv4Only(app.rawline.mobile.outbound.types.DnsTunnel(),ProfileProvider { null }))
        assertTrue(TransportIpPolicy.ipv4Only(app.rawline.mobile.outbound.types.WdttPlus(),ProfileProvider { null }))
        assertTrue(TransportIpPolicy.ipv4Only(Socks(),ProfileProvider { if(it==7L) Qwdtt() else null },-1L,7L))
        assertFalse(TransportIpPolicy.ipv4Only(Socks(),ProfileProvider { Socks() },-1L,7L))
        val effective=TransportIpPolicy.settings(original)
        assertFalse(effective.ipv6Enabled)
        assertTrue(effective.remoteDnsDisableIpv6)
        assertEquals("ipv4_only",TransportIpPolicy.context(BuildContext()).directDomainStrategy())
        val proxy=Socks().apply { server="192.0.2.1";serverPort=1080 }
        val generated=ConfigGenerator(ProfileProvider { proxy },effective,TransportIpPolicy.context(BuildContext())).build(1)
        assertNull(generated.error)
        val config=JsonInput.parseObject(generated.coreConfig)
        val tun=config.array("inbounds").filterIsInstance<JsonObject>().first { it.string("type")=="tun" }
        assertEquals(1,tun.array("address").size)
        assertTrue(config.obj("dns").array("rules").filterIsInstance<JsonObject>().any {
            it.string("action")=="predefined" && it.array("query_type").contains("AAAA")
        })
        assertTrue(original.ipv6Enabled)
        assertFalse(original.remoteDnsDisableIpv6)
    }
    @Test fun browsersFallBackFromQuicAndUnusableIpv6() {
        val proxy=Socks().apply { server="192.0.2.1";serverPort=1080 }
        val config=JsonInput.parseObject(ConfigGenerator(ProfileProvider { proxy },GeneratorSettings(vpnMode=true,ipv6Enabled=false,blockQuic=true)).build(1).coreConfig)
        assertTrue(config.obj("route").array("rules").filterIsInstance<JsonObject>().any {
            it.string("network")=="udp" && it.string("action")=="reject" && it.int("port")==443
        })
        val first=config.obj("dns").array("rules")[0] as JsonObject
        assertEquals("predefined",first.string("action"))
        assertTrue(first.array("query_type").contains("AAAA"))
    }

    @Test fun theQuicTwinKeepsTheMatchAndDropsTheRouteOptions() {
        val rules=JsonArray().add(jsonObjectOf("network_type" to JsonArray.of("wifi"),"udp_disable_domain_unmapping" to true,
            "tls_spoof" to "example.org","action" to "route","outbound" to Tags.PROXY))
        val twin=guardQuic(rules,0,finalIsProxy=false).filterIsInstance<JsonObject>().first()
        // A Wi-Fi-only proxy rule refuses QUIC on Wi-Fi only, and the twin carries no route option sing-box would refuse.
        assertEquals("logical",twin.string("type"))
        assertEquals(jsonObjectOf("network_type" to JsonArray.of("wifi")),twin.array("rules")[0])
    }

    @Test fun quicIsRefusedOnlyOnTheWayToAProxy() {
        val rules=JsonArray()
            .add(jsonObjectOf("action" to "sniff"))
            .add(jsonObjectOf("domain_suffix" to JsonArray.of("example.ru"), "action" to "route", "outbound" to Tags.DIRECT))
            .add(jsonObjectOf("domain_suffix" to JsonArray.of("example.com"), "action" to "route", "outbound" to Tags.PROXY))
        val guarded=guardQuic(rules,1,finalIsProxy=true).filterIsInstance<JsonObject>()
        assertEquals(listOf("sniff","route","reject","route","reject"),guarded.map { it.string("action") })
        assertEquals("logical",guarded[2].string("type"))
        assertEquals(jsonObjectOf("network" to "udp","port" to 443,"action" to "reject","no_drop" to true),guarded.last())
        assertEquals(4,guardQuic(rules,1,finalIsProxy=false).size)
        val proxy=Socks().apply { server="192.0.2.1";serverPort=1080 }
        val open=JsonInput.parseObject(ConfigGenerator(ProfileProvider { proxy },GeneratorSettings(vpnMode=true)).build(1).coreConfig)
        // The TCP owner guard is logical too; only an actual UDP/443 condition denotes the QUIC block.
        assertTrue(open.obj("route").array("rules").filterIsInstance<JsonObject>().none {
            it.int("port")==443 || it.array("rules").filterIsInstance<JsonObject>().any { condition ->
                condition.string("network")=="udp" && condition.int("port")==443
            }
        })
    }
}
