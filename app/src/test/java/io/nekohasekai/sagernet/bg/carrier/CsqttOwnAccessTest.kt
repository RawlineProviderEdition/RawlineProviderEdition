package app.rawline.mobile.bg.carrier

import app.rawline.mobile.outbound.types.Csqtt
import org.junit.Assert.*
import org.junit.Test

/** RawlineMobile#43: an imported CSQTT profile with its own VK token or hashes connects without the account lab. */
class CsqttOwnAccessTest {
    @Test fun aProfileTokenOrHashesAreItsOwnAccess() {
        assertTrue(CarrierPlan.ownsCsqttAccess(Csqtt().apply { hashSource = "auto_js"; vkAccessToken = "vk1.a.token" }))
        assertTrue(CarrierPlan.ownsCsqttAccess(Csqtt().apply { hashSource = "manual"; hashes = listOf("A".repeat(20)) }))
        assertFalse(CarrierPlan.ownsCsqttAccess(Csqtt().apply { hashSource = "auto_js"; vkAccessToken = "  " }))
        assertFalse(CarrierPlan.ownsCsqttAccess(Csqtt().apply { hashSource = "auto"; hashes = listOf("A".repeat(20)) }))
        assertFalse(CarrierPlan.ownsCsqttAccess(Csqtt().apply { hashSource = "manual"; hashes = emptyList() }))
    }

    private val plain = "csqtt://connect?v=2&host=vpn.example.org&peer=46000&password=p1&name=A"

    @Test fun aPlainLinkCarriesItsTokenOrHashesAsOwnAccess() {
        val token = Csqtt().also { assertTrue(it.parseFromLink("$plain&token=vk1.a.token")) }
        assertEquals("auto_js", token.hashSource)
        assertEquals("vk1.a.token", token.vkAccessToken)
        assertTrue(CarrierPlan.ownsCsqttAccess(token))
        val hashed = Csqtt().also { assertTrue(it.parseFromLink("$plain&hashes=" + "A".repeat(20))) }
        assertEquals("manual", hashed.hashSource)
        assertTrue(CarrierPlan.ownsCsqttAccess(hashed))
        assertFalse(Csqtt().parseFromLink("$plain&token=vk1.a.token&hashes=" + "A".repeat(20)))
        assertFalse(Csqtt().parseFromLink("$plain&token="))
    }

    @Test fun aSubscriptionSwitchingBetweenTokenAndHashesMovesTheProfile() {
        val onHashes = Csqtt().also { assertTrue(it.parseFromLink("$plain&hashes=" + "A".repeat(20))) }
        val nowToken = Csqtt().also { assertTrue(it.parseFromLink("$plain&token=vk1.a.token")) }
        NativeHashPolicy.preserve(nowToken, listOf(onHashes))
        assertEquals("auto_js", nowToken.hashSource)
        assertTrue(CarrierPlan.ownsCsqttAccess(nowToken))
        val nowHashes = Csqtt().also { assertTrue(it.parseFromLink("$plain&hashes=" + "B".repeat(20))) }
        NativeHashPolicy.preserve(nowHashes, listOf(nowToken))
        assertEquals("manual", nowHashes.hashSource)
        assertTrue(CarrierPlan.ownsCsqttAccess(nowHashes))
        // A user's choice of client-created hashes stays when the subscription brings hashes.
        val clientMade = Csqtt().also { assertTrue(it.parseFromLink(plain)); it.hashSource = "auto" }
        val again = Csqtt().also { assertTrue(it.parseFromLink("$plain&hashes=" + "C".repeat(20))) }
        NativeHashPolicy.preserve(again, listOf(clientMade))
        assertEquals("auto", again.hashSource)
    }
}
