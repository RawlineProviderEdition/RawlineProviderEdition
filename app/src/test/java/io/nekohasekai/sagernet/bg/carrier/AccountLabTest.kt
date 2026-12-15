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
        assertEquals("account-2", AccountLab.chooseSlot("qwdtt", AccountLab.HASHES, linked, "vk"))
        assertThrows(IllegalStateException::class.java) { AccountLab.chooseSlot("csqtt", "", emptyList(), "vk") }
        assertThrows(IllegalStateException::class.java) { AccountLab.chooseSlot("mrtt", "", emptyList(), "max") }
        // A chosen account that was unbound is an error, never a silent switch to another one.
        assertThrows(IllegalStateException::class.java) { AccountLab.chooseSlot("qwdtt", "account-3", linked, "vk") }
        // MRTT switched from VK to MAX: its VK choice counts as none.
        assertEquals("max", AccountLab.chooseSlot("mrtt", "account-2", listOf("max"), "max"))
    }

    @Test fun sameEndpointDifferentCredentialsDoNotShareAccountChoices() {
        for (type in listOf("mrtt", "qwdtt", "wdttplus", "csqtt")) {
            fun key(password: String) = AccountLab.profileKey(type, "vpn.example.com", 46000, password)
            assertNotEquals(key("one-secret"), key("other-secret"))
            assertFalse(key("one-secret").contains("one-secret"))
            assertEquals(key("one-secret"), key("one-secret"))
        }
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
        val checkedQwdtt = CarrierPlan.forValidation(withHashes) as Qwdtt
        assertNotSame(withHashes, checkedQwdtt)
        assertEquals("validation", checkedQwdtt.turnAccount!!.string("token"))
        assertNull(withHashes.turnAccount)
        val csqtt = Csqtt().apply { server = "vpn.example.com"; password = "p"; hashes = emptyList() }
        val checkedCsqtt = CarrierPlan.forValidation(csqtt) as Csqtt
        assertNotSame(csqtt, checkedCsqtt)
        assertEquals("validation", checkedCsqtt.vkAccessToken)
        assertEquals("", csqtt.vkAccessToken)
    }

    @Test fun csqttrVersionSurvivesEncryptedShare() {
        val profile = Csqtt()
        assertTrue(profile.parseFromLink("csqtt://connect?v=2&host=192.0.2.1&peer=46000&password=test-password&csqtt_version=2.5.3"))
        assertEquals("2.5.3", profile.version)
        val restored = Csqtt()
        assertTrue(restored.parseFromLink(profile.exportToLink()))
        assertEquals(profile.version, restored.version)
        assertEquals(profile.password, restored.password)
        assertTrue(restored.displayType().startsWith("CSQTTR"))
    }

    @Test fun turnHelperAnnouncesOnlyALoopbackAddress() {
        val key = "A".repeat(43)
        assertEquals("http://127.0.0.1:40123/turn" to key, TurnAccountHelper.parse("TURN_ACCOUNT|http://127.0.0.1:40123/turn|$key\n"))
        assertNull(TurnAccountHelper.parse("TURN_ACCOUNT|http://192.0.2.1:40123/turn|$key"))
        assertNull(TurnAccountHelper.parse("TURN_ACCOUNT|http://127.0.0.1:40123/turn|short"))
        // The helper's own refusal or a check it cannot show ends the wait at once, not after five minutes.
        assertNotNull(TurnAccountHelper.failure("CAPTCHA_SOLVE|1|auto|https://vk.com/c|token"))
        // A credentials error may still be retried by the helper: it only names the cause once the helper exits.
        assertNull(TurnAccountHelper.failure("[ГРУППА #1] Ошибка кредов: VK: VPS не получил токен звонка"))
        assertNotNull(TurnAccountHelper.lastError("[ГРУППА #1] Ошибка кредов: VK: VPS не получил токен звонка"))
        assertNotNull(TurnAccountHelper.failure("FATAL_AUTH: неверный пароль"))
        assertNull(TurnAccountHelper.failure("[КЛИЕНТ] Запрос кредов"))
        assertNull(TurnAccountHelper.parse("[qwdtt] TURN_ACCOUNT|http://127.0.0.1:1/turn|$key"))
    }
    @org.junit.Test fun verifiedVkAccountIdentity() {
        val linked = mapOf("account" to "42")
        org.junit.Assert.assertNotNull(AccountLab.checkVkIdentity("account-2","42",linked))
        org.junit.Assert.assertNotNull(AccountLab.checkVkIdentity("account","37",linked))
        org.junit.Assert.assertNull(AccountLab.checkVkIdentity("account","42",linked))
        org.junit.Assert.assertNull(AccountLab.checkVkIdentity("account-2","37",linked))
    }
}
