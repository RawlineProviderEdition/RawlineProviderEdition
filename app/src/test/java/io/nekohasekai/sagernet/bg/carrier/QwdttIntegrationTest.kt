package app.rawline.mobile.bg.carrier

import app.rawline.mobile.outbound.OutboundFactory
import app.rawline.mobile.outbound.types.Qwdtt
import app.rawline.mobile.outbound.json.JsonInput
import org.junit.Assert.*
import org.junit.Test

class QwdttIntegrationTest {
    @Test fun version145LinksKeepSixHashesAndDiagnostics() {
        val hashes=(1..6).map { "fixture_hash_12345678$it" }
        val key="A".repeat(43)
        val profile=Qwdtt()
        assertTrue(profile.parseFromLink("qwdtt://config?peer=192.0.2.1%3A46000&pass=fixture&hashes=${hashes.joinToString(",")}&workers=162&raw=46003&direct=46002&dk=$key&turn_transport=tcp"))
        assertEquals(hashes,profile.hashes);assertEquals(162,profile.workers)
        val restored=Qwdtt().apply { assertTrue(parseFromLink(profile.exportToLink())) }
        assertEquals(key,restored.diagKey);assertEquals(46003,restored.rawPort);assertEquals(46002,restored.directPort)
        assertEquals("dtls=46000,raw=46003,direct=46002",restored.privateConfig(19001,19002,CarrierBridgeCredentials("user","secret")).string("diag_ports"))
        assertFalse(Qwdtt().parseFromLink(profile.exportToLink().replace("direct=46002","direct=-1")))
        assertFalse(Qwdtt().parseFromLink(profile.exportToLink().replace(key,"bad-key")))
    }
    @Test fun wgDoesNotInferDirectTransportFromPortOrLegacyFlag() {
        for (port in listOf(56000,56002,46000)) for (legacy in listOf("","&no_dtls=1")) {
            val link="qwdtt://config?peer=192.0.2.1%3A$port&pass=fixture&hashes=demo_hash_123456789&workers=18&port=9000$legacy"
            val profile=Qwdtt().apply { assertTrue(parseFromLink(link)) }
            val saved=profile.exportToJson().also { it["no_dtls"]=true }
            assertTrue(profile.parseFromJson(saved))
            assertEquals("wg",profile.mode)
            val config=profile.privateConfig(19001,19002,CarrierBridgeCredentials("user","pass"))
            assertEquals("192.0.2.1:$port",config.string("peer"))
            assertEquals("127.0.0.1:19002",config.string("listen"))
            assertFalse(config.contains("no_dtls"))
            assertFalse(profile.exportToLink().contains("no_dtls"))
            val restored=Qwdtt().apply { assertTrue(parseFromLink(profile.exportToLink())) }
            assertEquals("wg",restored.mode)
            assertEquals(port,restored.serverPort)
            profile.mode="raw"
            assertEquals("192.0.2.1:56003",profile.privateConfig(19001,19002,CarrierBridgeCredentials("user","pass")).string("peer"))
        }
        val csqtt=app.rawline.mobile.outbound.types.Csqtt().apply {
            assertTrue(parseFromJson(app.rawline.mobile.outbound.json.jsonObjectOf("type" to "csqtt","server" to "192.0.2.1","server_port" to 56002,"password" to "fixture")))
        }
        assertFalse(csqtt.exportToJson().contains("no_dtls"))
    }
    private fun profile()=Qwdtt().apply {
        turnAccount = app.rawline.mobile.outbound.json.jsonObjectOf("provider" to "vk", "token" to "fixture", "device_id" to "fixture-device")
        assertTrue(parseFromLink("qwdtt://config?peer=192.0.2.1%3A56000&pass=a%2Bb&hashes=demo_hash_123456789&device_id=stable-test&mode=raw"))
    }
    @Test fun importPreservesLiteralPlusAndDeviceIdentity() {
        val original=profile()
        assertEquals("a+b",original.password)
        val restored=Qwdtt()
        assertTrue(restored.parseFromLink(original.exportToLink()))
        assertEquals(original.password,restored.password)
        assertEquals("stable-test",restored.deviceId)
        assertEquals("qwdtt",OutboundFactory.typeForScheme(original.exportToLink()))
        assertTrue(OutboundFactory.newByType("qwdtt") is Qwdtt)
    }
    @Test fun ownDeviceIdStaysOutOfSharedLinks() {
        val own=Qwdtt().apply { assertTrue(parseFromLink("qwdtt://config?peer=192.0.2.1%3A56000&pass=p")) }
        assertFalse(own.exportToLink().contains("device_id"))
        assertFalse(OutboundFactory.decodeJsonLink(own.exportJsonLink(),true)!!.contains("device_id"))
        assertEquals(own.deviceId,own.exportToJson().string("device_id"))
        assertTrue(Qwdtt().parseFromLink(own.exportToLink()))
        // A server bound to another device's id accepts only that.
        assertTrue(OutboundFactory.decodeJsonLink(profile().exportJsonLink(),true)!!.contains("stable-test"))
    }
    @Test fun runtimePlanDoesNotPersistPortsOrBridgeSecrets() {
        val profile=profile()
        val before=profile.exportToJson().toCompact()
        val plan=CarrierPlan.qwdtt(7,profile)
        val config=JsonInput.parseObject(plan.privateJson)
        assertEquals("127.0.0.1:"+plan.port,config.string("socks"))
        assertEquals(plan.credentials.username,config.string("socks_user"))
        assertEquals(plan.credentials.password,plan.outbound().password)
        assertEquals(before,profile.exportToJson().toCompact())
        assertFalse(before.contains(plan.credentials.password))
        assertEquals("stable-test",config.string("device_id"))
    }
    @Test fun nameAndDeviceIdDoNotChangeSubscriptionIdentity() {
        val profile=profile()
        val identity=profile.exportIdentity().toCompact()
        profile.name="Renamed";profile.deviceId="another-device"
        assertEquals(identity,profile.exportIdentity().toCompact())
    }
    @Test fun invalidPrivateConfigIsRejectedBeforeNativeLaunch() {
        val profile=profile();profile.password="bad|secret"
        try { CarrierPlan.qwdtt(7,profile);fail("invalid password accepted") } catch(_:IllegalArgumentException) {}
    }
    @Test fun excessQwdttHashesKeepFirstSixSlots() {
        val input=profile().exportToJson()
        val hashes=(1..7).map { "test_hash_123456789_$it" }
        input["hashes"]=app.rawline.mobile.outbound.json.JsonArray.of(*hashes.toTypedArray())
        val restored=Qwdtt()
        assertTrue(restored.parseFromJson(input))
        assertEquals(hashes.take(6),restored.hashes)
        assertEquals(hashes.take(6),Qwdtt().apply { assertTrue(parseFromLink(restored.exportToLink())) }.hashes)
    }
    @Test fun excessCsqttLinkHashesKeepFirstSixSlots() {
        val hashes=(1..8).map { "test_hash_123456789_$it" }
        val link="csqtt://connect?v=2&host=192.0.2.1&peer=46000&password=test-password&hashes="+hashes.joinToString("+")
        val restored=app.rawline.mobile.outbound.types.Csqtt()
        assertTrue(restored.parseFromLink(link))
        assertEquals(hashes.take(6),restored.hashes)
        val again=app.rawline.mobile.outbound.types.Csqtt()
        assertTrue(again.parseFromLink(restored.exportToLink()))
        assertEquals(restored.hashes,again.hashes)
    }

}
