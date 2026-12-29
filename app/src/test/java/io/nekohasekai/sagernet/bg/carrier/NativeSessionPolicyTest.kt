package app.rawline.mobile.bg.carrier

import app.rawline.mobile.outbound.types.Mrtt
import org.junit.Assert.*
import org.junit.Test

class NativeSessionPolicyTest {
    @Test fun nineWorkerProbeNeverChangesTheProfileOrAnInteractiveConnection() {
        val source="""{"peer":"192.0.2.1:56003","device_id":"phone","workers":108,"mode":"raw","hashes":["one","two","three"]}"""
        val probe=app.rawline.mobile.outbound.json.JsonInput.parseObject(NativeSessionPolicy.probeConfig(CarrierKind.QWDTT,source,false))
        assertEquals(9,probe.int("workers"))
        assertEquals("raw",probe.string("mode"))
        assertTrue(probe.bool("probe_only"))
        assertTrue(probe.bool("interactive_captcha"))
        assertEquals(source,NativeSessionPolicy.probeConfig(CarrierKind.QWDTT,source,true))
        val speed=app.rawline.mobile.outbound.json.JsonInput.parseObject(NativeSessionPolicy.probeConfig(CarrierKind.QWDTT,source,false,latencyProbe=false))
        assertEquals(108,speed.int("workers"))
        assertTrue(speed.bool("probe_only"))
        val cs=app.rawline.mobile.outbound.json.JsonInput.parseObject(NativeSessionPolicy.probeConfig(CarrierKind.CSQTT,source,false))
        assertEquals(108,cs.int("workers"))
        assertTrue(cs.bool("interactive_captcha"))
    }

    @Test fun vkPreparationHasItsOwnBudgetForBothCarriers() {
        for(kind in listOf(CarrierKind.QWDTT,CarrierKind.CSQTT,CarrierKind.WDTTPLUS)) {
            assertEquals(300_000L,NativeSessionPolicy.startupTimeoutMs(kind,60_000))
            assertEquals(400_000L,NativeSessionPolicy.startupTimeoutMs(kind,400_000))
        }
        assertEquals(60_000L,NativeSessionPolicy.startupTimeoutMs(CarrierKind.OPENFLUX,60_000))
    }
    @Test fun unavailableFirstCallCanTryEveryHashWithoutChangingTheStoredConfig() {
        val source="""{"peer":"192.0.2.1:56003","device_id":"phone","hashes":["closed","second","third"],"password":"fixture"}"""
        assertTrue(NativeSessionPolicy.unavailableCall("step2: Call not found (error_code=951)"))
        assertTrue(NativeSessionPolicy.unavailableCall("VK returns error: invalid join link (error_code=954)"))
        assertTrue(NativeSessionPolicy.unavailableCall("VK error_code=9001"))
        assertFalse(NativeSessionPolicy.unavailableCall("VK error_code=29"))
        assertFalse(NativeSessionPolicy.unavailableCall("VK error_code=14 captcha"))
        assertFalse(NativeSessionPolicy.unavailableCall("network timeout"))
        assertFalse(NativeSessionPolicy.unavailableCall("FATAL_AUTH: wrong password"))
        for(attempt in 0..2) {
            val candidate=app.rawline.mobile.outbound.json.JsonInput.parseObject(NativeSessionPolicy.rotatedHashes(source,attempt))
            assertEquals(listOf("closed","second","third")[attempt],candidate.array("hashes").strings().first())
            assertEquals(setOf("closed","second","third"),candidate.array("hashes").strings().toSet())
            assertEquals("fixture",candidate.string("password"))
            assertEquals("phone",candidate.string("device_id"))
        }
        assertEquals(source,NativeSessionPolicy.rotatedHashes(source,0))
    }

    @Test fun differentHashesMustNotCreateAnotherSessionForAnActiveDevice() {
        for(kind in listOf(CarrierKind.QWDTT,CarrierKind.CSQTT)) {
            val active="""{"peer":"192.0.2.1:46000","password":"shared","device_id":"phone","hashes":["a"]}"""
            val changed="""{"peer":"192.0.2.1:46000","password":"shared","device_id":"phone","hashes":["b"],"workers":27}"""
            assertTrue(NativeSessionPolicy.sharesRemoteSession(kind,active,kind,changed))
            assertFalse(NativeSessionPolicy.sharesRemoteSession(kind,active,kind,changed.replace("192.0.2.1","192.0.2.2")))
            assertEquals(kind==CarrierKind.CSQTT,NativeSessionPolicy.sharesRemoteSession(kind,active,kind,changed.replace("phone","another")))
            if(kind==CarrierKind.CSQTT) assertFalse(NativeSessionPolicy.sharesRemoteSession(kind,active,kind,changed.replace("shared","different")))
        }
        assertFalse(NativeSessionPolicy.sharesRemoteSession(CarrierKind.CSQTT,"{}",CarrierKind.CSQTT,"{}"))
    }

    @Test fun testsGoThroughTheConnectedTunnelOnlyWithTheSamePassword() {
        for(kind in listOf(CarrierKind.QWDTT,CarrierKind.CSQTT,CarrierKind.MRTT)) {
            val active="""{"peer":"server.example:46000","password":"shared","device_id":"phone","workers":36}"""
            assertTrue(NativeSessionPolicy.sameAccess(kind,active,kind,active.replace("36","100")))
            assertFalse(NativeSessionPolicy.sameAccess(kind,active,kind,active.replace("shared","other")))
            assertFalse(NativeSessionPolicy.sameAccess(kind,active,kind,active.replace("server.example","other.example")))
        }
        val plus="""{"args":["-peer","server.example:56000","-device-id","phone","-n","36"],"start":{"connection_password":"shared"}}"""
        assertTrue(NativeSessionPolicy.sameAccess(CarrierKind.WDTTPLUS,plus,CarrierKind.WDTTPLUS,plus.replace("36","9")))
        assertFalse(NativeSessionPolicy.sameAccess(CarrierKind.WDTTPLUS,plus,CarrierKind.WDTTPLUS,plus.replace("shared","other")))
    }

    @Test fun aServerNamedByItsAddressIsTheConnectedOne() {
        val names=mapOf("server.example" to setOf("192.0.2.7"),"192.0.2.7" to setOf("192.0.2.7"),"192.0.2.8" to setOf("192.0.2.8"))
        fun same(kind:CarrierKind,a:String,b:String)=NativeSessionPolicy.sameAccessByAddress(kind,a,b) { names.getValue(it) }
        for(kind in listOf(CarrierKind.QWDTT,CarrierKind.CSQTT,CarrierKind.MRTT)) {
            val active="""{"peer":"server.example:46000","password":"shared","device_id":"phone","workers":36}"""
            assertTrue(same(kind,active,active.replace("server.example","192.0.2.7")))
            assertFalse(same(kind,active,active.replace("server.example","192.0.2.8")))
            assertFalse(same(kind,active,active.replace("server.example","192.0.2.7").replace("shared","other")))
        }
        val plus="""{"args":["-peer","server.example:56000","-device-id","phone","-n","36"],"start":{"connection_password":"shared"}}"""
        assertTrue(same(CarrierKind.WDTTPLUS,plus,plus.replace("server.example","192.0.2.7")))
        assertFalse(same(CarrierKind.WDTTPLUS,plus,plus.replace("server.example","192.0.2.8")))
        assertFalse("another port is another installation",same(CarrierKind.WDTTPLUS,plus,plus.replace("server.example:56000","192.0.2.7:56010")))
    }

    @Test fun mrttProbeAndVpnUseTheSameServerEpoch() {
        val kind = CarrierKind.MRTT
        val active = """{"peer":"Server.example:46000","password":"shared","device_id":"phone"}"""
        val same = active.replace("Server.example:46000", "server.example:46001")
        val profile = Mrtt().apply { server = "Server.example"; password = "shared"; deviceId = "phone" }
        val key = profile.probeSessionKey()
        profile.server = "server.example"
        profile.serverPort = 46001
        assertEquals(key, profile.probeSessionKey())
        assertTrue(NativeSessionPolicy.sharesRemoteSession(kind, active, kind, same))
        assertFalse(NativeSessionPolicy.sharesRemoteSession(kind, active, kind, same.replace("phone", "tablet")))
        assertFalse(NativeSessionPolicy.sharesRemoteSession(kind, active, kind, same.replace("shared", "other")))
        assertFalse(NativeSessionPolicy.sharesRemoteSession(kind, active, kind, same.replace("server.example", "other.example")))
        profile.password = "other"
        assertNotEquals(key, profile.probeSessionKey())
    }

    @Test fun wdttPlusProbeAndVpnCannotReplaceTheSameRemoteDevice() {
        val source="""{"args":["-peer","192.0.2.1:56000","-n","108","-device-id","phone"],"start":{"vk_hashes":"a","connection_password":"p"}}"""
        val changed=source.replace("108","18").replace("\"a\"","\"b\"")
        assertTrue(NativeSessionPolicy.sharesRemoteSession(CarrierKind.WDTTPLUS,source,CarrierKind.WDTTPLUS,changed))
        assertFalse(NativeSessionPolicy.sharesRemoteSession(CarrierKind.WDTTPLUS,source,CarrierKind.WDTTPLUS,changed.replace("phone","other")))
        assertFalse(NativeSessionPolicy.sharesRemoteSession(CarrierKind.WDTTPLUS,source,CarrierKind.WDTTPLUS,changed.replace("192.0.2.1","192.0.2.2")))
        val probe=app.rawline.mobile.outbound.json.JsonInput.parseObject(NativeSessionPolicy.probeConfig(CarrierKind.WDTTPLUS,source,false))
        val args=probe.array("args").strings()
        assertEquals("9",args[args.indexOf("-n")+1])
        assertEquals("a",probe.obj("start").string("vk_hashes"))
        assertEquals(source,NativeSessionPolicy.probeConfig(CarrierKind.WDTTPLUS,source,true))
        assertEquals(source,NativeSessionPolicy.probeConfig(CarrierKind.WDTTPLUS,source,false,latencyProbe=false))
    }

    @Test fun openFluxExitServesOneClientSoSharedCarriersAreOneSession() {
        val active="""{"negotiate":true,"transports":[{"type":"vyandex","url":"https://docs.yandex.ru/d/A"},{"type":"direct","dial":"203.0.113.7:9443"}]}"""
        val sameNode="""{"negotiate":true,"transports":[{"type":"direct","dial":"203.0.113.7:9443"}]}"""
        val otherNode="""{"negotiate":true,"transports":[{"type":"vyandex","url":"https://docs.yandex.ru/d/B"}]}"""
        assertTrue(NativeSessionPolicy.sharesRemoteSession(CarrierKind.OPENFLUX,active,CarrierKind.OPENFLUX,sameNode))
        assertFalse(NativeSessionPolicy.sharesRemoteSession(CarrierKind.OPENFLUX,active,CarrierKind.OPENFLUX,otherNode))
        // olcRTC rooms carry a session per client.
        assertFalse(NativeSessionPolicy.sharesRemoteSession(CarrierKind.OLCRTC,"""{"room":"r"}""",CarrierKind.OLCRTC,"""{"room":"r"}"""))
    }
    @Test fun serverRejectionsAreReportedWithoutEchoingSecretsOrGuessingOneCause() {
        val message=NativeSessionPolicy.startupFailure("[worker] FATAL_AUTH: private-password private-device")!!
        assertFalse(message.contains("private"))
        assertTrue(message.contains("пароль"))
        assertTrue(message.contains("привязку"))
        assertNotNull(NativeSessionPolicy.startupFailure("FATAL_PROTOCOL: other version"))
        assertNull(NativeSessionPolicy.startupFailure("[READY] worker is up"))
        assertEquals("Ошибка Soar: soar: no usable resolvers", NativeSessionPolicy.startupFailure("Soar: soar: no usable resolvers"))
        assertEquals("Ошибка olcRTC: client: ktalk: service unreachable", NativeSessionPolicy.startupFailure("olcRTC: session failed: client: ktalk: service unreachable"))
        assertEquals("Ошибка olcRTC: неверная конфигурация профиля", NativeSessionPolicy.startupFailure("olcRTC: configuration rejected"))
        // A password bound to another device is named as such, not as a generic rejection.
        assertTrue(NativeSessionPolicy.startupFailure("[ВОРКЕР #1] Фатальная ошибка: FATAL_AUTH: secret привязан к другому устройству")!!.contains("другому устройству"))
    }
    @Test fun aCleanExitIsExplainedByTheLastLoggedReason() {
        assertEquals("не удалось получить TURN-доступ: VK: VPS не получил токен звонка (messages.getCallToken)",
            NativeSessionPolicy.exitReason("2026/12/13 19:39:50.389349 [ГРУППА #1] Ошибка кредов: VK: VPS не получил токен звонка (messages.getCallToken)"))
        assertNull(NativeSessionPolicy.exitReason("[КЛИЕНТ] Все воркеры завершены"))
        assertNull(NativeSessionPolicy.exitReason("[ГРУППА #1] Ошибка кредов:   "))
    }
    @Test fun refusedAivpnKeyNamesItsCause() {
        assertEquals("Доступ по этому ключу AIVPN отозван на сервере", NativeSessionPolicy.startupFailure("ERROR aivpn: Handshake rejected by server: access revoked — not retrying"))
        assertTrue(NativeSessionPolicy.startupFailure("Handshake rejected by server: client expired — not retrying")!!.contains("истёк"))
        assertNull(NativeSessionPolicy.startupFailure("Handshake rejected by server: client disabled (reason=3)"))
    }
    @Test fun bridgeAndServerRefusalsKeepTheirExactCause() {
        val bound = NativeSessionPolicy.rejectionMessage("device_mismatch")
        // The bundled CSQTT bridge rewrites FATAL_AUTH into its own sentence.
        assertEquals(bound, NativeSessionPolicy.startupFailure("[CSQTT] Пароль CSQTT привязан к другому устройству. Создайте отдельный пароль для этого ПК."))
        assertEquals(bound, NativeSessionPolicy.startupFailure("[MRTT] FATAL_AUTH: пароль привязан к другому устройству"))
        assertEquals(bound, NativeSessionPolicy.startupFailure("DENIED:device_mismatch"))
        assertEquals(bound, NativeSessionPolicy.startupFailure("2026/12/14 10:00:00.000000 SERVER_REJECTED_V1|device_mismatch"))
        assertFalse(bound.contains("ПК"))
        assertEquals(NativeSessionPolicy.rejectionMessage("expired"), NativeSessionPolicy.startupFailure("SERVER_REJECTED_V1|expired"))
        assertEquals(NativeSessionPolicy.rejectionMessage("denied"), NativeSessionPolicy.startupFailure("SERVER_REJECTED_V1|something_else"))
        assertEquals(NativeSessionPolicy.rejectionMessage("protocol"), NativeSessionPolicy.startupFailure("[CSQTT] Клиент и сервер CSQTT несовместимы по версии протокола или числу потоков."))
        // "not bound" is a different refusal from "bound elsewhere".
        assertNotEquals(bound, NativeSessionPolicy.startupFailure("FATAL_AUTH: устройство не привязано"))
    }
}
