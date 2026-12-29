package app.rawline.mobile.ui.warp

import app.rawline.mobile.outbound.types.Masque
import app.rawline.mobile.outbound.types.WireGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WarpProfilesTest {
    private val identity = WarpClient.Identity(
        deviceId = "", token = "", license = "", ipv4 = "172.16.0.2", ipv6 = "",
        privateKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAE=",
        peerPublicKey = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=",
        endpoint = "engage.cloudflareclient.com:2408", reserved = listOf("1", "2", "3"),
    )

    @Test fun everyModeBecomesAnOrdinaryProfile() {
        val amnezia = WarpProfiles.outbound(WarpClient.MODE_AMNEZIA, " WARP 1 ", identity, listOf("<b 0x01>")) as WireGuard
        assertEquals("WARP 1", amnezia.name)
        assertEquals(2408, amnezia.serverPort)
        assertEquals(listOf("172.16.0.2/32"), amnezia.address.toList())
        assertEquals(listOf(1, 2, 3), amnezia.peer.reserved.toList())
        assertTrue(amnezia.enable_amnezia)
        assertEquals("<b 0x01>", amnezia.i1)
        assertTrue(WarpProfiles.isWarp(amnezia))

        assertFalse((WarpProfiles.outbound(WarpClient.TUNNEL_WIREGUARD, "WARP 2", identity, emptyList()) as WireGuard).enable_amnezia)
        val masque = WarpProfiles.outbound(WarpClient.TUNNEL_MASQUE, "WARP 3", identity, emptyList())
        assertTrue(masque is Masque && WarpProfiles.isWarp(masque))
        assertFalse(WarpProfiles.isWarp(WireGuard()))
    }

    @Test fun namesDoNotRepeat() = assertEquals("WARP 2", WarpProfiles.nextName(listOf("WARP 1", "WARP 3")))
}
