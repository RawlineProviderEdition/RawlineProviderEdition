package app.rawline.mobile.outbound.types

import app.rawline.mobile.outbound.BuildContext
import app.rawline.mobile.outbound.OutboundFactory
import org.junit.Assert.*
import org.junit.Test

class HttpTest {
    @Test fun httpsKeepsTlsThroughImportStorageAndExport() {
        val imported=OutboundFactory.parseLink("https://192.0.2.1:4443/#HTTPS") as Http
        assertTrue(imported.tls.enabled)
        assertEquals("HTTPS",imported.displayType())
        val restored=Http()
        assertTrue(restored.parseFromJson(imported.exportToJson()))
        assertTrue(restored.build(BuildContext()).json.obj("tls").bool("enabled"))
        assertTrue(restored.exportToLink().startsWith("https://"))
        assertTrue(restored.tls.insecure)
    }
    @Test fun proxyByIpIsImportedWithInsecureOnAndRemembersTheChoice() {
        val link="https://user:pass@192.0.2.1:4443/#Proxy"
        fun read(text:String)=Http().apply { assertTrue(parseFromLink(text)) }
        val profile=read(link)
        assertTrue(profile.tls.insecure && profile.insecureAssumed)
        assertTrue(Http.checkedProxies(listOf(profile)).isEmpty())
        profile.tls.insecure=false
        assertFalse(Http().apply { parseFromJson(profile.exportToJson()) }.tls.insecure)
        assertFalse(read(profile.exportToLink()).tls.insecure)
        // A subscription update brings the same link again.
        val checked=Http.checkedProxies(listOf(profile))
        val again=read(link);val explicit=read("https://user:pass@192.0.2.1:4443/?allowInsecure=true#Proxy");val other=read("https://user:pass@192.0.2.2:4443/#Proxy")
        for(incoming in listOf(again,explicit,other)) Http.preserveCertificateCheck(incoming,checked)
        assertFalse(again.tls.insecure)
        assertTrue(explicit.tls.insecure && other.tls.insecure)
        for(query in listOf("sni=example.com","tls_certificate_path=ca.pem","pcs="+"a".repeat(64),"allowInsecure=0"))
            assertFalse(query,read("https://192.0.2.1:4443/?$query").tls.insecure)
        assertFalse(read("https://proxy.example.org:4443").tls.insecure)
    }
    @Test fun savedProxyWithoutTheValueKeepsItsCheck() {
        val json=Http().apply { assertTrue(parseFromLink("https://192.0.2.1:4443")) }.exportToJson().also { it.obj("tls").remove("insecure") }
        assertFalse(Http().apply { assertTrue(parseFromJson(json)) }.tls.insecure)
        val imported=app.rawline.mobile.outbound.`import`.ProfileImport.parse(json.toCompact()).outbounds.single() as Http
        assertTrue(imported.tls.insecure)
    }
    @Test fun plainHttpStaysPlain() {
        val profile=Http()
        assertTrue(profile.parseFromLink("http://192.0.2.1:8080"))
        assertEquals("HTTP",profile.displayType())
        assertFalse(profile.tls.enabled)
    }

    @Test fun linkKeepsTheForcedVersion() {
        val forced=Http()
        assertTrue(forced.parseFromLink("https://192.0.2.1:4443/?http_version=3&disable_version_fallback=true"))
        assertEquals(3,forced.version)
        assertTrue(forced.disable_version_fallback)
        val copy=Http()
        assertTrue(copy.parseFromLink(forced.exportToLink()))
        assertEquals(forced.exportToJson().toCompact(),copy.exportToJson().toCompact())
        assertFalse(Http().parseFromLink("https://192.0.2.1:4443/?http_version=9"))
        assertFalse(Http().parseFromLink("https://192.0.2.1:4443/?disable_version_fallback=typo"))
    }

    @org.junit.Test fun subscriptionWebLinksAreNotProxies() {
        org.junit.Assert.assertFalse(Http().parseFromLink("https://t.me/rawvpn_support"))
        org.junit.Assert.assertFalse(Http().parseFromLink("https://raw-vpn.example.org"))
        org.junit.Assert.assertTrue(Http().parseFromLink("https://proxy.example.org#Office"))
        org.junit.Assert.assertTrue(Http().parseFromLink("http://user:pass@proxy.example.org"))
    }
}
