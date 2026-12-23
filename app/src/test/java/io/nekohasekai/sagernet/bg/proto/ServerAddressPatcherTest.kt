package app.rawline.mobile.bg.proto

import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.types.Custom
import app.rawline.mobile.outbound.types.Sstp
import app.rawline.mobile.outbound.types.Vless
import app.rawline.mobile.outbound.types.WireGuard
import app.rawline.mobile.outbound.types.XrayVless
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class ServerAddressPatcherTest {

    @Test
    fun vlessReplacesServerPreservesImplicitTlsSniAndWsHostWithoutMutatingOriginal() {
        val original = Vless().apply {
            server = "nl1.example.com"
            serverPort = 443
            uuid = "11111111-1111-1111-1111-111111111111"
            tls.enabled = true
            tls.server_name = ""
            transport.type = "ws"
            transport.host = ""
        }

        val patched = ServerAddressPatcher.apply(original) { host ->
            if (host == "nl1.example.com") "203.0.113.10" else null
        } as Vless

        assertNotSame(original, patched)
        // Original entity remains untouched for persistence.
        assertEquals("nl1.example.com", original.server)
        assertEquals("", original.tls.server_name)
        assertEquals("", original.transport.host)

        // Runtime clone dials resolved IP while preserving SNI and WS Host.
        assertEquals("203.0.113.10", patched.server)
        assertEquals("nl1.example.com", patched.tls.server_name)
        assertEquals("nl1.example.com", patched.transport.host)
    }

    @Test
    fun explicitSniAndHostAreNotOverwritten() {
        val original = Vless().apply {
            server = "edge.example.com"
            serverPort = 443
            uuid = "11111111-1111-1111-1111-111111111111"
            tls.enabled = true
            tls.server_name = "cdn.custom.net"
            transport.type = "ws"
            transport.host = "ws.custom.net"
        }

        val patched = ServerAddressPatcher.apply(original) { "198.51.100.20" } as Vless
        assertEquals("198.51.100.20", patched.server)
        assertEquals("cdn.custom.net", patched.tls.server_name)
        assertEquals("ws.custom.net", patched.transport.host)
    }

    @Test
    fun xrayVlessPreservesTlsAndXhttpHost() {
        val original = XrayVless().apply {
            server = "xhttp.example.com"
            serverPort = 443
            uuid = "11111111-1111-1111-1111-111111111111"
            streamSetting.security = "tls"
            streamSetting.tls.serverName = ""
            streamSetting.network = "xhttp"
            streamSetting.xhttp.host = ""
        }

        val patched = ServerAddressPatcher.apply(original) { "203.0.113.44" } as XrayVless
        assertEquals("203.0.113.44", patched.server)
        assertEquals("xhttp.example.com", patched.streamSetting.tls.serverName)
        assertEquals("xhttp.example.com", patched.streamSetting.xhttp.host)
    }

    @Test
    fun sstpAndWireGuardResolveDomainCleanly() {
        val sstp = Sstp().apply {
            server = "sstp.example.com"
            serverPort = 443
            username = "u"
            password = "p"
            sni = ""
        }
        val patchedSstp = ServerAddressPatcher.apply(sstp) { "198.51.100.55" } as Sstp
        assertEquals("198.51.100.55", patchedSstp.server)
        assertEquals("sstp.example.com", patchedSstp.sni)

        val wg = WireGuard().apply {
            peer.address = "wg.example.com"
            peer.port = 51820
        }
        val patchedWg = ServerAddressPatcher.apply(wg) { "198.51.100.66" } as WireGuard
        assertEquals("198.51.100.66", patchedWg.getAddress())
        assertEquals("wg.example.com", wg.getAddress())
    }

    @Test
    fun customXrayFullConfigPatchesProxyOutboundAndPreservesSniWithoutTouchingDirect() {
        val custom = Custom().apply {
            subtype = Custom.CUSTOM_XRAY_FULL_CONFIG
            config = """
                {
                  "outbounds": [
                    {
                      "tag": "proxy",
                      "protocol": "vless",
                      "settings": {
                        "vnext": [
                          {
                            "address": "de1.example.com",
                            "port": 443,
                            "users": [{"id": "11111111-1111-1111-1111-111111111111"}]
                          }
                        ]
                      },
                      "streamSettings": {
                        "network": "ws",
                        "security": "tls",
                        "tlsSettings": {},
                        "wsSettings": {"path": "/ws"}
                      }
                    },
                    {
                      "tag": "direct",
                      "protocol": "freedom",
                      "settings": {}
                    }
                  ]
                }
            """.trimIndent()
        }

        val patched = ServerAddressPatcher.apply(custom) { host ->
            if (host == "de1.example.com") "203.0.113.88" else null
        } as Custom

        val root = JsonInput.parseObject(patched.config)
        val proxy = root.array("outbounds")[0] as app.rawline.mobile.outbound.json.JsonObject
        val vnext0 = proxy.obj("settings").array("vnext")[0] as app.rawline.mobile.outbound.json.JsonObject
        assertEquals("203.0.113.88", vnext0.string("address"))
        val stream = proxy.obj("streamSettings")
        assertEquals("de1.example.com", stream.obj("tlsSettings").string("serverName"))
        assertEquals("de1.example.com", stream.obj("wsSettings").string("host"))
    }

    @Test
    fun ipAddressAndResolverFailureReturnOriginalUnchanged() {
        val ipNode = Vless().apply {
            server = "203.0.113.1"
            serverPort = 443
            uuid = "11111111-1111-1111-1111-111111111111"
        }
        assertSame(ipNode, ServerAddressPatcher.apply(ipNode) { error("must not resolve IP literals") })

        val domainNode = Vless().apply {
            server = "fail.example.com"
            serverPort = 443
            uuid = "11111111-1111-1111-1111-111111111111"
        }
        assertSame(domainNode, ServerAddressPatcher.apply(domainNode) { null })
    }
}
