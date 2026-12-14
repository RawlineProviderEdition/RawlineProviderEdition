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
}
