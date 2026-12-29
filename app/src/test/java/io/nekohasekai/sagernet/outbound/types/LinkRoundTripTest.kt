package app.rawline.mobile.outbound.types

import app.rawline.mobile.outbound.OutboundFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** Fields a share link used to lose, and the VLESS encryption string Xray would refuse only at start. */
class LinkRoundTripTest {
    private val key32 = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })

    @Test fun httpHeadersKeepTheirCommas() {
        val http = Http().apply { server = "example.com"; serverPort = 80; headers = arrayListOf("Accept", "a,b", "X-Rate", "50%25") }
        val read = Http()
        assertTrue(read.parseFromLink(http.exportToLink()))
        assertEquals(listOf("Accept", "a,b", "X-Rate", "50%25"), read.headers.toList())
    }

    @Test fun anyTlsKeepsAnExplicitZeroOfIdleSessions() {
        val source = AnyTls().apply { server = "example.com"; serverPort = 443; password = "p"; min_idle_session = 0 }
        val read = AnyTls()
        assertTrue(read.parseFromLink(source.exportToLink()))
        assertEquals(0, read.min_idle_session)
    }

    @Test fun hysteriaKeepsItsBase64Auth() {
        val source = Hysteria().apply {
            server = "example.com"; serverPort = 443; protocol_version = "1"; auth_type = "BASE64"; auth = "c2VjcmV0+/8="
        }
        val read = Hysteria()
        assertTrue(read.parseFromLink(source.exportToLink()))
        assertEquals("BASE64", read.auth_type)
        assertEquals("c2VjcmV0+/8=", read.auth)
    }

    @Test fun vmessKeepsTheTlsFieldsItsSchemaHasNoRoomFor() {
        val source = Vmess().apply {
            server = "example.com"; serverPort = 443; uuid = "00000000-0000-4000-8000-000000000001"
            tls.enabled = true; tls.server_name = "sni.example"; tls.min_version = "1.3"
        }
        val read = Vmess()
        assertTrue(read.parseFromLink(source.exportToLink()))
        assertTrue(read.tls.enabled)
        assertEquals("sni.example", read.tls.server_name)
        assertEquals("1.3", read.tls.min_version)
    }

    @Test fun vmessExtraIsReadUnderBothNames() {
        val source = Vmess().apply {
            server = "example.com"; serverPort = 443; uuid = "00000000-0000-4000-8000-000000000001"
            tls.enabled = true; tls.min_version = "1.3"
        }
        val body = String(Base64.getDecoder().decode(source.exportToLink().removePrefix("vmess://")))
        assertTrue(body.contains("\"throneExtra\""))
        val desktop = body.replace("\"throneExtra\"", "\"rawlineExtra\"")
        val read = Vmess()
        assertTrue(read.parseFromLink("vmess://" + Base64.getEncoder().encodeToString(desktop.toByteArray())))
        assertEquals("1.3", read.tls.min_version)
    }

    @Test fun sshKeysSurviveStrictEscaping() {
        val key = "a>>???"
        val encoded = Base64.getEncoder().encodeToString(key.toByteArray())
        assertTrue(encoded.contains('+') && encoded.contains('/'))
        val link = "ssh://u@192.0.2.1:22?private_key=" + encoded.replace("+", "%2B").replace("/", "%2F").replace("=", "%3D")
        val read = Ssh()
        assertTrue(read.parseFromLink(link))
        assertEquals(key, read.private_key)
    }

    @Test fun clashTuicKeepsUdpOverStream() {
        val node = app.rawline.mobile.outbound.json.JsonInput.parseObject(
            """{"type":"tuic","name":"t","server":"192.0.2.1","port":443,"uuid":"00000000-0000-4000-8000-000000000001","password":"p","udp-over-stream":true}"""
        )
        val read = Tuic()
        assertTrue(read.parseFromClash(node))
        assertTrue(read.udp_over_stream)
    }

    @Test fun amneziaLinksOfPanelsAreRead() {
        val link = "amneziawg://$key32@example.com:51820?publickey=$key32&address=10.0.0.2/32&rekeyaftertime=100-120&randomtrailers=true#n"
        val wireGuard = OutboundFactory.parseLink(link) as WireGuard
        assertEquals("100-120", wireGuard.rekey_after_time)
        assertTrue(wireGuard.random_trailers)
    }

    @Test fun vlessEncryptionIsCheckedBeforeTheStart() {
        fun check(tail: String) = XrayVlessChecks.xrayVlessEncryption("mlkem768x25519plus.native.0rtt.$tail")
        val good = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(1184))
        val broken = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(1184) { -1 })
        for (tail in listOf(key32, good, "100-111-1111.75-0-111.50-0-3333.$key32")) assertEquals(tail, "", check(tail))
        for (tail in listOf(broken, "100-111-1111", "$key32.100-111-1111", "99-111-1111.$key32", "100-111.$key32", "100-65000-65000.0-0-0.0-9000-9000.$key32")) {
            assertNotEquals(tail, "", check(tail))
        }
    }
}
