package app.rawline.mobile.outbound.types

import app.rawline.mobile.bg.carrier.CarrierBridgeCredentials
import app.rawline.mobile.bg.carrier.NativeHashPolicy
import app.rawline.mobile.outbound.OutboundFactory
import app.rawline.mobile.outbound.link.encryptCsqttPayload
import app.rawline.mobile.outbound.link.formatCsqttLink
import org.junit.Assert.*
import org.junit.Test

class CsqttRebirthTest {
    @Test fun original219LinksKeepAllSixHashesAndPasswordEscapes() {
        val hashes=(1..6).map { "0123456789abcdef-hash$it" }
        val link="csqtt://connect?v=2&host=198.51.100.19&peer=46000&password=old%2Bpass%40word&hashes="+hashes.joinToString("+")
        val profile=OutboundFactory.parseLink(link) as Csqtt
        assertEquals("old+pass@word",profile.password)
        assertEquals(hashes,profile.hashes)
        val html="<!DOCTYPE html><html><input value='$link'><a href='$link'>Connect</a></html>"
        val imported=app.rawline.mobile.outbound.`import`.ProfileImport.parse(html).outbounds.single() as Csqtt
        assertEquals(profile.exportIdentity().toCompact(),imported.exportIdentity().toCompact())
    }

    @Test fun preliminary250AesGcmFormatAndHtmlSubscriptionsRemainCompatible() {
        // Independent AES-GCM vector using the key seed and nonce layout found in the supplied 2.5.0 APK.
        val link="csqtt://AAECAwQFBgcICQoLnWJ4sGLhXEU4Lx5kmNv4OgG3nIAwttrQ9J8P4vf_mYSVcA21sCLBNlFIYwCVOGm4NBpIOEwOveKOn3k9OmGrnU1kpW32LX1P0DYwJIoD72fH_zBQH5eZPx1htJPKCYwG_P6KzrnibBCrY2UYCouGNKq--cwoSbO-Zv1WI6UBk5mQ98ct_g"
        val html="<!doctype html><html><input readonly value=\"$link\"><a href=\"$link\">Connect</a></html>"
        val profile=app.rawline.mobile.outbound.`import`.ProfileImport.parse(html).outbounds.single() as Csqtt
        assertEquals("198.51.100.25",profile.server)
        assertEquals("Pre250-Secret",profile.password)
        assertEquals(listOf("0123456789abcdef123456","fedcba9876543210abcdef"),profile.hashes)
    }

    @Test(timeout=2000) fun brokenHtmlCannotMakeLinkExtractionScanAcrossTags() {
        val html="<!DOCTYPE html><html>"+"<a ".repeat(30_000)+"x></html>"
        assertTrue(app.rawline.mobile.outbound.`import`.ProfileImport.parse(html).outbounds.isEmpty())
    }
    @Test fun importsOriginalQrSubscriptionOnceAndCreatesFreshRuntimeSessions() {
        val link=formatCsqttLink("192.0.2.1",32322,"examplePassword1",listOf("exampleHash123456789"))
        val html="""<!DOCTYPE html><html><body><input readonly value="$link"><a href="$link">Connect</a></body></html>"""
        val p=app.rawline.mobile.outbound.`import`.ProfileImport.parse(html).outbounds.single() as Csqtt
        assertEquals(32322,p.serverPort)
        assertEquals(listOf("exampleHash123456789"),p.hashes)
        val first=p.privateConfig(10808,9000,CarrierBridgeCredentials.fresh())
        val second=p.privateConfig(10808,9000,CarrierBridgeCredentials.fresh())
        assertTrue(first.integer("generation")>0)
        assertEquals(32,first.string("salt").length)
        assertNotEquals(first.string("salt"),second.string("salt"))
        assertFalse(p.exportToJson().contains("salt"))
        assertFalse(p.exportToJson().contains("generation"))
    }
    @Test fun importsLegacyAndNewLinksThroughTheSameFactory() {
        val forms=listOf("csqtt://secret@192.0.2.1:46000", "csqtt://connect?v=2&host=192.0.2.1&peer=46000&password=secret",
            formatCsqttLink("192.0.2.1",46000,"secret"))
        for(link in forms) {
            val p=OutboundFactory.parseLink(link) as? Csqtt
            assertNotNull(link,p)
            assertEquals("192.0.2.1",p!!.server)
            assertEquals("secret",p.password)
        }
    }
    @Test fun tokenLinksUseOriginalAutoJsAndSurviveJsonAndExport() {
        val p=Csqtt()
        assertTrue(p.parseFromLink(formatCsqttLink("2001:db8::1",46000,"secret",token="vk1.private+token")))
        assertEquals("auto_js",p.hashSource)
        assertEquals("auto_js",p.vkAnonPath)
        assertEquals("vk1.private+token",p.vkAccessToken)
        assertSame(p,NativeHashPolicy.runtimeProfile(p) { error("Token link must not use another account") })
        p.turnTransport="tcp_tls";p.srtpMode="dtls";p.workers=100
        val restored=Csqtt()
        assertTrue(restored.parseFromJson(p.exportToJson()))
        assertEquals(p.exportToJson().toCompact(),restored.exportToJson().toCompact())
        val runtime=restored.privateConfig(10808,9000,CarrierBridgeCredentials.fresh())
        assertEquals("tcp_tls",runtime.string("turn_transport"))
        assertEquals("dtls",runtime.string("srtp_mode"))
        assertEquals(100,runtime.int("workers"))
        assertTrue(Csqtt().parseFromLink(restored.exportToLink()))
    }
    /** The forms swg-panel writes (js/csqtt-guard.js): plain for its 2.1 line, sealed for the newer ones. */
    @Test fun swgPanelLinksChooseTheClientTheirServerSpeaks() {
        val base="connect?v=2&host=192.0.2.1&peer=46000&password=secret"
        fun sealed(rest:String)=Csqtt().also { assertTrue(rest,it.parseFromLink("csqtt://"+encryptCsqttPayload(base+rest))) }
        fun plain(rest:String)=Csqtt().also { assertTrue(rest,it.parseFromLink("csqtt://"+base+rest)) }
        for(read in listOf(::sealed,::plain)) {
            assertEquals("2.5.0",read("").version)
            assertEquals("2.1.9",read("&mcrf_generation=1").version)
            val teams=read("&calls=server&teams=https%3A%2F%2Fteams.example%2Fa+https%3A%2F%2Fteams.example%2Fb")
            assertEquals("2.6.0",teams.version);assertTrue(teams.preferTeams)
            val both=read("&hashes=0123456789abcdef-hash1&calls=hashes&teams=https%3A%2F%2Fteams.example%2Fa&prov=dion")
            assertEquals("2.6.0",both.version);assertFalse(both.preferTeams);assertEquals(1,both.hashes.size)
            assertEquals("2.5.3",read("&csqtt_version=2.5.3&teams=x").version)
        }
    }
    @Test fun version26RunsItsOwnClientAndSurvivesSharing() {
        val p=Csqtt()
        assertTrue(p.parseFromLink(formatCsqttLink("192.0.2.1",46000,"secret",listOf("0123456789abcdef-hash1"),version="2.6.0")))
        p.turnTransport="tcp_tls";p.dpiSplit="medium"
        val runtime=p.privateConfig(10808,9000,CarrierBridgeCredentials.fresh())
        assertEquals("csqtt26",runtime.string("protocol_variant"));assertEquals("medium",runtime.string("dpi_split"))
        val shared=Csqtt().also { assertTrue(it.parseFromLink(p.exportToLink())) }
        assertEquals("2.6.0",shared.version)
        val updated=Csqtt().also { assertTrue(it.parseFromLink(formatCsqttLink("192.0.2.1",46000,"secret"))) }
        NativeHashPolicy.preserve(updated,listOf(p))
        assertEquals("2.6.0",updated.version);assertEquals("medium",updated.dpiSplit)
        assertFalse(Csqtt().parseFromJson(p.exportToJson().also { it["dpi_split"]="other" }))
    }
    @Test fun malformedEncryptedLinksCannotBecomeLegacyProfiles() {
        for(payload in listOf("connect?v=2&host=192.0.2.1&peer=46000&token=one&token=two",
            "connect?v=2&host=192.0.2.1&peer=0&password=secret"))
            assertFalse(Csqtt().parseFromLink("csqtt://"+encryptCsqttPayload(payload)))
    }
    @Test fun workersFollowLegacy250PolicyWithoutDependingOnHashCount() {
        for((request,expected) in listOf(1 to 5,5 to 5,9 to 5,10 to 10,18 to 10,99 to 90,100 to 100,126 to 100))
            assertEquals(expected,Csqtt.normalizeWorkers(request))
        assertEquals(100,NativeHashPolicy.workerLimit(Csqtt()))
    }
    @Test fun oldTcpAndOriginalSrtpNamesAreNormalized() {
        val p=Csqtt()
        assertTrue(p.parseFromJson(app.rawline.mobile.outbound.json.jsonObjectOf(
            "type" to "csqtt","server" to "192.0.2.1","server_port" to 46000,"turn_tcp" to true,"srtp_mode" to "wrap-srtp")))
        assertEquals("tcp_tls",p.turnTransport)
        assertEquals("wrap",p.srtpMode)
    }
    @Test fun twoProfilesWithTheSamePasswordCannotProbeOverAnActiveSession() {
        val first=Csqtt().apply { server="192.0.2.1";password="shared";deviceId="first" }
        val second=Csqtt().apply { server=first.server;password=first.password;deviceId="second" }
        assertEquals(first.probeSessionKey(),second.probeSessionKey())
        second.password="another"
        assertNotEquals(first.probeSessionKey(),second.probeSessionKey())
    }
}
