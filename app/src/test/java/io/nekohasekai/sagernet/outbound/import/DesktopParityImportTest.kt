package app.rawline.mobile.outbound.`import`

import app.rawline.mobile.outbound.common.Tls
import app.rawline.mobile.outbound.common.XrayTls
import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.config.ConfigGenerator
import app.rawline.mobile.outbound.config.GeneratorSettings
import app.rawline.mobile.outbound.config.ProfileProvider
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.types.Chain
import app.rawline.mobile.outbound.types.Csqtt
import app.rawline.mobile.outbound.types.EmbeddedHops
import app.rawline.mobile.outbound.types.Custom
import app.rawline.mobile.outbound.types.Qwdtt
import org.junit.Assert.*
import org.junit.Test

/** Import rules shared with the desktop parser (SubscriptionParser.cpp). */
class DesktopParityImportTest {
    @Test fun qwdttAndCsqttSchemesInAnyCaseAndBacktickedBotLinks() {
        val qwdtt = ProfileImport.parse("QWDTT://config?peer=192.0.2.1%3A56000&pass=secret&hashes=exampleHash123456789")
        assertTrue(qwdtt.messages.toString(), qwdtt.outbounds.single() is Qwdtt)
        val csqtt = ProfileImport.parse("Csqtt://connect?v=2&host=192.0.2.2&peer=46000&password=secret")
        assertTrue(csqtt.messages.toString(), csqtt.outbounds.single() is Csqtt)
        val bot = ProfileImport.parse("`qwdtt://config?peer=192.0.2.1%3A56000&pass=secret&hashes=exampleHash123456789`")
        assertEquals("192.0.2.1", (bot.outbounds.single() as Qwdtt).server)
    }

    @Test fun certificatePinAliasMatchesPcsInBothTlsParsers() {
        val endpoint = "trojan://password@example.test:443?security=tls"
        val primary = "ab".repeat(32)
        val alias = "cd".repeat(32)
        val expected = Tls().apply { assertTrue(parseFromLink("$endpoint&pcs=$primary")) }.certificate_sha256
        assertEquals(1, expected.size)
        assertEquals(expected, Tls().apply { assertTrue(parseFromLink("$endpoint&pinSHA256=$primary")) }.certificate_sha256)
        val both = "$endpoint&pinSHA256=$alias&pcs=$primary"
        assertEquals(expected, Tls().apply { assertTrue(parseFromLink(both)) }.certificate_sha256)
        assertEquals(primary, XrayTls().apply { assertTrue(parseFromLink(both)) }.pinnedPeerCertSha256)
        assertEquals(alias, XrayTls().apply { assertTrue(parseFromLink("$endpoint&pinSHA256=$alias")) }.pinnedPeerCertSha256)
    }

    @Test fun xrayOutboundListSplitsAndRoutedConfigStaysWhole() {
        val bare = """{"outbounds":[{"protocol":"trojan","tag":"a","settings":{"servers":[{"address":"a.example","port":443,"password":"p"}]}},{"protocol":"trojan","tag":"b","settings":{"servers":[{"address":"b.example","port":443,"password":"p"}]}},{"protocol":"freedom","tag":"direct"}],"inbounds":[{"port":1080,"protocol":"socks"}]}"""
        val split = ProfileImport.parse(bare)
        assertEquals(split.messages.toString(), 2, split.outbounds.size)
        val routed = ProfileImport.parse(bare.dropLast(1) + ""","routing":{"rules":[]}}""")
        assertEquals(Custom.CUSTOM_XRAY_FULL_CONFIG, (routed.outbounds.single() as Custom).subtype)
    }

    @Test fun aServerBehindAnotherOneKeepsItsFirstHop() {
        fun out(tag: String, extra: String = "") =
            """{"protocol":"trojan","tag":"$tag","settings":{"address":"$tag.example","port":443,"password":"p"}$extra}"""
        val list = listOf(
            out("a", ""","proxySettings":{"tag":"front"}"""),
            out("b", ""","streamSettings":{"sockopt":{"dialerProxy":"front"}}"""),
            out("c", ""","streamSettings":{"sockopt":{"dialerProxy":"frag"}}"""),
            out("front"), """{"protocol":"freedom","tag":"frag"}""",
        ).joinToString(",")
        for (body in listOf("[$list]", """{"outbounds":[$list]}""")) {
            val result = ProfileImport.parse(body)
            assertEquals(result.messages.toString(), listOf("a", "b", "c"), result.outbounds.map { it.name })
            val profiles = result.outbounds.map { it as Custom }
            for (chain in profiles.take(2)) {
                assertEquals(Custom.CUSTOM_XRAY_FULL_CONFIG, chain.subtype)
                assertTrue(chain.config.contains("front.example"))
            }
            assertEquals(Custom.CUSTOM_XRAY_OUTBOUND, profiles[2].subtype)
        }
    }

    @Test fun aDroppedFirstHopIsReported() {
        val entry = "proxies:\n  - {name: exit, type: socks5, server: 192.0.2.8, port: 1080, dialer-proxy: "
        for (missing in listOf("front", "exit")) {
            val clash = ProfileImport.parse(entry + missing + "}\n")
            assertTrue(clash.outbounds.isEmpty())
            assertEquals(clash.messages.toString(), 1, clash.reports.count { !it.imported })
        }
        val direct = ProfileImport.parse(entry + "DIRECT}\n")
        assertEquals("socks", direct.outbounds.single().type)
        assertTrue(direct.messages.isEmpty())
        val vless = ProfileImport.parse("""{"outbounds":[{"protocol":"vless","tag":"exit","settings":{"address":"example.net","port":443,"id":"bf000d23-0752-40b4-affe-68f7707a9661","encryption":"none"},"streamSettings":{"network":"tcp","sockopt":{"dialerProxy":"missing"}}}]}""")
        assertTrue(vless.outbounds.isEmpty())
        assertTrue(vless.messages.isNotEmpty())
        val group = ProfileImport.parse("""{"outbounds":[{"type":"socks","tag":"exit","server":"192.0.2.8","server_port":1080,"detour":"select"},{"type":"selector","tag":"select","outbounds":["exit"]}]}""")
        assertTrue(group.outbounds.isEmpty())
        fun reference(options: String) = ProfileImport.parse("""{"outbounds":[{"type":"socks","tag":"exit","server":"192.0.2.8","server_port":1080,"detour":{"tag":"front"$options}},{"type":"http","tag":"front","server":"192.0.2.6","server_port":8080}]}""")
        assertEquals(listOf("chain", "http"), reference("").outbounds.map { it.type })
        assertEquals(listOf("http"), reference(""","peer":"a"""").outbounds.map { it.type })
    }

    private fun addresses(outbound: Outbound) = (outbound as Chain).list.map { EmbeddedHops.outbound(it)!!.server }

    @Test fun clashAndSingBoxHopsBecomeAChain() {
        val clash = ProfileImport.parse("""
            proxies:
              - {name: exit, type: socks5, server: 192.0.2.8, port: 1080, dialer-proxy: middle}
              - {name: middle, type: socks5, server: 192.0.2.7, port: 1080, dialer-proxy: front}
              - {name: front, type: http, server: 192.0.2.6, port: 8080}
        """.trimIndent())
        assertEquals(clash.messages.toString(), listOf("chain", "chain", "http"), clash.outbounds.map { it.type })
        assertEquals("exit", clash.outbounds[0].name)
        assertEquals(listOf("192.0.2.6", "192.0.2.7", "192.0.2.8"), addresses(clash.outbounds[0]))
        val box = ProfileImport.parse("""{"outbounds":[{"type":"socks","tag":"exit","server":"192.0.2.8","server_port":1080,"detour":"cut"},{"type":"direct","tag":"cut","detour":"front"},{"type":"http","tag":"front","server":"192.0.2.6","server_port":8080},{"type":"shadowsocks","tag":"ss","method":"aes-128-gcm","password":"p","detour":"tls"},{"type":"shadowtls","tag":"tls","server":"192.0.2.5","server_port":443,"version":3,"password":"p","tls":{"enabled":true,"server_name":"example.org"}}]}""")
        assertEquals(box.messages.toString(), 4, box.outbounds.size)
        assertEquals(listOf("192.0.2.6", "192.0.2.8"), addresses(box.outbounds[0]))
        assertEquals(listOf("192.0.2.5", "192.0.2.5"), addresses(box.outbounds[2]))
    }

    /** A plain list keeps its chains, and nested wrappers end at one depth limit. */
    @Test fun aSingBoxListKeepsItsChains() {
        val list = ProfileImport.parse("""[{"type":"socks","tag":"exit","server":"192.0.2.8","server_port":1080,"detour":"entry"},{"type":"socks","tag":"entry","server":"192.0.2.6","server_port":1080}]""")
        assertEquals(listOf("192.0.2.6", "192.0.2.8"), addresses(list.outbounds.single { it is Chain }))
        fun nested(times: Int) = (1..times).fold("""{"type":"socks","server":"192.0.2.8","server_port":1080}""") { inner, _ -> """{"profiles":[$inner]}""" }
        assertEquals(1, ProfileImport.parse(nested(3)).outbounds.size)
        assertEquals(0, ProfileImport.parse(nested(40)).outbounds.size)
    }

    @Test fun aChainStoresItsHopsAndDialsThroughThem() {
        val chain = ProfileImport.parse("""
            proxies:
              - {name: exit, type: socks5, server: 192.0.2.8, port: 1080, dialer-proxy: front}
              - {name: front, type: http, server: 192.0.2.6, port: 8080}
        """.trimIndent()).outbounds[0] as Chain
        val stored = chain.exportToJson().toCompact()
        val copy = Chain().apply { parseFromJson(JsonInput.parseObject(stored)) }
        assertEquals(chain.list, copy.list)
        assertEquals(stored, copy.exportToJson().toCompact())
        val result = ConfigGenerator(ProfileProvider { if (it == 1L) copy else EmbeddedHops.outbound(it) }, GeneratorSettings()).build(1L)
        assertNull(result.error)
        val outbounds = JsonInput.parseObject(result.coreConfig).array("outbounds").filterIsInstance<JsonObject>().associateBy { it.string("server") }
        assertEquals(outbounds.getValue("192.0.2.6").string("tag"), outbounds.getValue("192.0.2.8").string("detour"))
        assertFalse(outbounds.getValue("192.0.2.6").contains("detour"))
    }

    @Test fun customJsonOfAnEndpointTypeGoesToTheEndpoints() {
        for (type in listOf("wireguard", "masque", "masque-client", "openvpn-client", "openconnect"))
            assertTrue(type, Custom.fromSingBoxOutboundText("""{"type":"$type","tag":"x"}""")!!.isEndpoint())
        assertFalse(Custom.fromSingBoxOutboundText("""{"type":"vless","tag":"x"}""")!!.isEndpoint())
    }

    /** Rawline for iOS shares the core's own JSON. */
    @Test fun serversSharedByTheIosAppAreImported() {
        val key = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
        val uuid = "bf000d23-0752-40b4-affe-68f7707a9661"
        fun shared(text: String): Outbound {
            val result = ProfileImport.parse("rawline://add/" + app.rawline.mobile.outbound.link.Base64Strict.encode(text, urlSafe = true, padding = false))
            assertEquals(result.messages.toString(), 1, result.outbounds.size)
            return result.outbounds.single().also { assertEquals("iOS", it.name) }
        }
        assertEquals("vless", shared("""{"type":"vless","tag":"iOS","server":"192.0.2.1","server_port":443,"uuid":"$uuid","tls":{"enabled":true}}""").type)
        assertEquals("xrayvless", shared("""{"protocol":"vless","tag":"iOS","settings":{"address":"192.0.2.1","port":443,"id":"$uuid","encryption":"none"},"streamSettings":{"network":"xhttp","security":"tls","xhttpSettings":{"path":"/a"}}}""").type)
        val wireGuard = shared("""{"type":"wireguard","tag":"iOS","address":["10.0.0.2/32"],"private_key":"$key","workers":2,"peers":[{"address":"192.0.2.1","port":51820,"public_key":"$key","allowed_ips":["0.0.0.0/0"]}]}""") as app.rawline.mobile.outbound.types.WireGuard
        assertEquals(2, wireGuard.worker_count)
        assertEquals("192.0.2.1", wireGuard.peer.address)
        val masque = shared("""{"type":"masque-client","tag":"iOS","server":"192.0.2.1","server_port":8443,"address":["10.0.0.2/32"],"mtu":1400,"version":3,"disable_version_fallback":true,"headers":{"X-A":"b"},"tls":{"enabled":true}}""") as app.rawline.mobile.outbound.types.MasqueClient
        assertEquals(1400, masque.mtu)
        assertEquals(3, masque.version)
        assertTrue(masque.disable_version_fallback)
        assertEquals(listOf("X-A", "b"), masque.headers)
        // A field the profile has no place for still keeps the JSON as it is.
        assertEquals("custom", shared("""{"type":"wireguard","tag":"iOS","address":["10.0.0.2/32"],"private_key":"$key","listen_port":5000,"peers":[{"address":"192.0.2.1","port":51820,"public_key":"$key"}]}""").type)
    }

    @Test fun singBoxConfigWithRoutingSplitsIntoServers() {
        val body = """{"inbounds":[{"type":"mixed","listen_port":2080}],"outbounds":[{"type":"selector","tag":"select","outbounds":["v","h"]},{"type":"vless","tag":"v","server":"192.0.2.1","server_port":443,"uuid":"bf000d23-0752-40b4-affe-68f7707a9661"},{"type":"hysteria2","tag":"h","server":"192.0.2.2","server_port":443,"password":"p"},{"type":"direct","tag":"direct"}],"route":{"final":"select"}}"""
        val result = ProfileImport.parse(body)
        assertEquals(result.messages.toString(), listOf("vless", "hysteria"), result.outbounds.map { it.type })
    }
}
