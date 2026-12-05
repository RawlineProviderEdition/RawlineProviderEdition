package app.rawline.mobile.bg.carrier

import app.rawline.mobile.outbound.types.Csqtt
import app.rawline.mobile.outbound.types.Mrtt
import app.rawline.mobile.outbound.types.Qwdtt
import org.junit.Assert.*
import org.junit.Test

class AccountLabTest {
    @Test fun aProfileTakesTheFirstBoundAccountUnlessItChoseAnother() {
        val linked = listOf("account-2", "account-5")
        assertEquals("account-2", AccountLab.chooseSlot("qwdtt", "", linked, "vk"))
        assertEquals("account-5", AccountLab.chooseSlot("qwdtt", "account-5", linked, "vk"))
        assertNull(AccountLab.chooseSlot("qwdtt", AccountLab.HASHES, linked, "vk"))
        // Without accounts the relay profile keeps its hashes; MRTT 1.3 has none and needs an account.
        assertNull(AccountLab.chooseSlot("csqtt", "", emptyList(), "vk"))
        assertThrows(IllegalStateException::class.java) { AccountLab.chooseSlot("mrtt", "", emptyList(), "max") }
        // A chosen account that was unbound is an error, never a silent switch to another one.
        assertThrows(IllegalStateException::class.java) { AccountLab.chooseSlot("qwdtt", "account-3", linked, "vk") }
        // MRTT switched from VK to MAX: its VK choice counts as none.
        assertEquals("max", AccountLab.chooseSlot("mrtt", "account-2", listOf("max"), "max"))
    }

    @Test fun slotsAndKeys() {
        assertEquals(AccountLab.SLOTS, AccountLab.vkSlots().size)
        assertEquals("account", AccountLab.vkSlots().first()); assertEquals("max-9", AccountLab.maxSlots().last())
        assertEquals("mrtt|vpn.example.com:46000", AccountLab.profileKey("mrtt", "vpn.example.com", 46000))
    }

    @Test fun maxAccountKeepsItsWebSession() {
        val account = AccountLab.maxTurnAccount(MaxAccount.Binding("t".repeat(40), "g1", "device-1", """{"deviceType":"WEB"}"""))
        assertEquals("max", account.string("provider")); assertEquals("device-1", account.string("device_id"))
        assertEquals("WEB", account.obj("user_agent").string("deviceType"))
    }

    @Test fun validationUsesAStandInAccountAndNeverTouchesTheProfile() {
        val mrtt = Mrtt().apply { server = "vpn.example.com"; password = "p"; provider = "max" }
        val checked = CarrierPlan.forValidation(mrtt) as Mrtt
        assertNotSame(mrtt, checked)
        assertEquals("max", checked.turnAccount!!.string("provider"))
        assertNull(mrtt.turnAccount)
        val hashless = Qwdtt().apply { server = "vpn.example.com"; password = "p"; hashes = emptyList(); hashSource = "manual" }
        assertNotNull((CarrierPlan.forValidation(hashless) as Qwdtt).turnAccount)
        val withHashes = Qwdtt().apply { server = "vpn.example.com"; password = "p"; hashes = listOf("a".repeat(16)) }
        assertSame(withHashes, CarrierPlan.forValidation(withHashes))
        val csqtt = Csqtt().apply { server = "vpn.example.com"; password = "p"; hashes = emptyList() }
        assertSame(csqtt, CarrierPlan.forValidation(csqtt))
    }

    @Test fun turnHelperAnnouncesOnlyALoopbackAddress() {
        val key = "A".repeat(43)
        assertEquals("http://127.0.0.1:40123/turn" to key, TurnAccountHelper.parse("TURN_ACCOUNT|http://127.0.0.1:40123/turn|$key\n"))
        assertNull(TurnAccountHelper.parse("TURN_ACCOUNT|http://192.0.2.1:40123/turn|$key"))
        assertNull(TurnAccountHelper.parse("TURN_ACCOUNT|http://127.0.0.1:40123/turn|short"))
        assertNull(TurnAccountHelper.parse("[qwdtt] TURN_ACCOUNT|http://127.0.0.1:1/turn|$key"))
    }
}
