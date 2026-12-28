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

    @Test fun aProfileTakesTurnOfAnyServiceAndOfGuestCallsByDefault() {
        val vk = listOf("account-2"); val max = listOf("max")
        assertEquals(AccountLab.TEAMS, AccountLab.sourceSlot("", emptyList(), emptyList()))
        assertEquals(AccountLab.TEAMS, AccountLab.sourceSlot("", emptyList(), max))
        assertEquals("account-2", AccountLab.sourceSlot("", vk, max))
        assertEquals("max", AccountLab.sourceSlot("max", vk, max))
        assertEquals(AccountLab.TEAMS, AccountLab.sourceSlot(AccountLab.TEAMS, vk, max))
        // MAX as the default: its first account, or guest calls while there is none.
        assertEquals("max", AccountLab.sourceSlot(AccountLab.ANY_MAX, vk, max))
        assertEquals(AccountLab.TEAMS, AccountLab.sourceSlot(AccountLab.ANY_MAX, vk, emptyList()))
        assertThrows(IllegalStateException::class.java) { AccountLab.sourceSlot(AccountLab.ANY_MAX, vk, emptyList(), maxSignedOut = true) }
        // A chosen account that was unbound is an error, never a silent switch to another service.
        assertThrows(IllegalStateException::class.java) { AccountLab.sourceSlot("max-2", vk, max) }
    }

    @Test fun aSignedOutAccountIsAnErrorAndNotGuestCalls() {
        assertThrows(IllegalStateException::class.java) { AccountLab.sourceSlot("", emptyList(), emptyList(), vkSignedOut = true) }
        assertEquals(AccountLab.TEAMS, AccountLab.sourceSlot(AccountLab.TEAMS, emptyList(), emptyList(), vkSignedOut = true))
    }

    @Test fun unlinkingTheLastAccountKeepsItsProfilesOnIt() {
        fun qwdtt(name: String, teams: Boolean = false) = Qwdtt().apply { server = "vpn.example.com"; serverPort = 56000; password = name; preferTeams = teams }
        val follows = qwdtt("follows"); val guest = qwdtt("guest", teams = true); val picked = qwdtt("picked")
        val onMax = qwdtt("on-max").apply { preferMax = true }
        val own = Csqtt().apply { server = "vpn.example.com"; serverPort = 46000; password = "own"; hashSource = "manual"; hashes = listOf("hash") }
        val vkMrtt = Mrtt().apply { server = "vpn.example.com"; serverPort = 46000; password = "vk"; provider = "vk" }
        val maxMrtt = Mrtt().apply { server = "vpn.example.com"; serverPort = 46000; password = "max"; provider = "max" }
        fun keys(provider: String) = AccountLab.profilesOnFirst(provider, sequenceOf(follows, guest, picked, onMax, own, vkMrtt, maxMrtt)) { _, _, _, password, fallback ->
            if (password == "picked") "account-2" else fallback
        }
        assertEquals(listOf(AccountLab.profileKey("qwdtt", "vpn.example.com", 56000, "follows"), AccountLab.profileKey("mrtt", "vpn.example.com", 46000, "vk")), keys("vk"))
        assertEquals(listOf(AccountLab.profileKey("qwdtt", "vpn.example.com", 56000, "on-max"), AccountLab.profileKey("mrtt", "vpn.example.com", 46000, "max")), keys("max"))
    }

    @Test fun bindingAnAccountLeavesGuestProfilesOnTeams() {
        val vk = listOf("account"); val max = listOf("max")
        val follows = Qwdtt().apply { server = "vpn.example.com"; serverPort = 56000; password = "p" }
        val first = Qwdtt().apply { server = "vpn.example.com"; serverPort = 56000; password = "p"; turnSource = AccountLab.FIRST }
        val onMax = Qwdtt().apply { server = "vpn.example.com"; serverPort = 56000; password = "p"; turnSource = AccountLab.ANY_MAX }
        val freeturn = app.rawline.mobile.outbound.types.Freeturn().apply { server = "vpn.example.com"; serverPort = 56000 }
        for (profile in listOf(follows, first, onMax, freeturn)) {
            AccountLab.nameTeams(profile)
            assertEquals(AccountLab.TEAMS, AccountLab.sourceSlot(AccountLab.choice(profile), vk, max))
        }
        val mrtt = Mrtt().apply { server = "vpn.example.com"; serverPort = 46000; password = "p"; provider = "vk" }
        AccountLab.nameTeams(mrtt)
        assertEquals("teams", mrtt.provider)
    }

    @Test fun copiesOfOneServerKeepTheirOwnSources() {
        fun copy(source: String) = Qwdtt().apply { server = "vpn.example.com"; serverPort = 56000; password = "p"; turnSource = source }
        val vk = copy("account-2"); val max = copy("max"); val teams = copy(AccountLab.TEAMS); val first = copy(AccountLab.FIRST); val none = copy("")
        assertEquals(listOf("account-2", "max", AccountLab.TEAMS, ""), listOf(vk, max, teams, first).map(AccountLab::choice))
        assertEquals(listOf("account-2", "max", AccountLab.TEAMS, "account-2"), listOf(vk, max, teams, first).map {
            AccountLab.sourceSlot(AccountLab.choice(it), listOf("account-2"), listOf("max")) })
        // A profile that never chose follows what is stored for its server.
        assertEquals("max", AccountLab.ownOr(none.turnSource) { "max" })
        assertEquals(listOf(first, none), AccountLab.onFirst("vk", sequenceOf(vk, max, teams, first, none)) { _, _, _, _, fallback -> fallback }.map { it.first }.toList())
        for (profile in listOf(Qwdtt(), app.rawline.mobile.outbound.types.WdttPlus(), Csqtt(), Mrtt(), app.rawline.mobile.outbound.types.Freeturn())) {
            val json = profile.exportToJson(); json["server"] = "vpn.example.com"; json["server_port"] = 46000; json["password"] = "p"; json["turn_source"] = "max-2"
            assertTrue(profile.type, profile.parseFromJson(json))
            assertEquals(profile.type, "max-2", profile.exportToJson().string("turn_source"))
            assertFalse(profile.type, profile.exportIdentity().contains("turn_source"))
            // It names an account of this phone: a shared link leaves it out.
            val shared = String(java.util.Base64.getUrlDecoder().decode(profile.exportJsonLink().removePrefix("rawline://add/")))
            assertFalse(profile.type, shared.contains("turn_source"))
        }
        val updated = copy(""); NativeHashPolicy.preserve(updated, listOf(max))
        assertEquals("max", updated.turnSource)
        assertFalse(max.privateConfigForTest().contains("turn_source"))
    }
    private fun Qwdtt.privateConfigForTest() = also { it.teams = true }.privateConfig(1080, 1081, CarrierBridgeCredentials("u", "p"))

    @Test fun anotherServicesAccountReachesTheBridge() {
        val account = AccountLab.maxTurnAccount(MaxAccount.Binding("t".repeat(40), "g1", "device-1", "{}"))
        val credentials = CarrierBridgeCredentials("u", "p")
        val csqtt = Csqtt().apply { server = "vpn.example.com"; password = "p"; hashes = emptyList(); turnAccount = account }.privateConfig(1080, 1081, credentials)
        assertEquals("max", csqtt.obj("turn_account").string("provider")); assertFalse(csqtt.contains("vk_access_token"))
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

    @Test fun aMaxSessionRenewedByTheHelperContinuesTheBoundOne() {
        fun hash(value: String) = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
        val first = "a".repeat(40); val second = "b".repeat(40)
        val secret = ByteArray(32) { 7 }
        val key = java.util.Base64.getEncoder().encodeToString(secret)
        // As acctRenewal.save of qwdtt/turn_account.go writes it: nonce, then AES-GCM.
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        val nonce = ByteArray(12) { 1 }
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(secret, "AES"), javax.crypto.spec.GCMParameterSpec(128, nonce))
        cipher.updateAAD("rawline-max-session".toByteArray())
        val file = nonce + cipher.doFinal("""{"token":"$second","replaced":["${hash(first)}"]}""".toByteArray())
        assertEquals(second, MaxAccount.renewedToken(file, key, first))
        assertNull(MaxAccount.renewedToken(file, key, second))
        assertNull(MaxAccount.renewedToken(file, key, "c".repeat(40)))
        assertNull(MaxAccount.renewedToken(file, java.util.Base64.getEncoder().encodeToString(ByteArray(32)), first))
        assertNull(MaxAccount.renewedToken(ByteArray(3), key, first))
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
