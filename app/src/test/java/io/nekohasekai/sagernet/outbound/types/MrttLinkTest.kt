package app.rawline.mobile.outbound.types

import app.rawline.mobile.deploy.DeployProtocol
import app.rawline.mobile.deploy.DeployServer
import app.rawline.mobile.deploy.MrttAdmin
import app.rawline.mobile.deploy.MrttBundle
import app.rawline.mobile.outbound.import.ProfileImport
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.jsonObjectOf
import org.junit.Assert.*
import org.junit.Test

/** MRTT 1.5 links (LegacyMrttLink of the app), server bindings and the server bundle. */
class MrttLinkTest {
    private val pin = "sha256/" + "A".repeat(43) + "="
    private val key = "0123456789abcdef0123456789abcdef"
    private fun link(plain: String) = Mrtt.SCHEME + Mrtt.encrypt(plain)
    private fun encode(value: String) = java.net.URLEncoder.encode(value, "UTF-8")

    @Test fun readsAV2LinkWithServerAccess() {
        val sa = jsonObjectOf("pin" to pin, "bp" to 57000, "dns" to "m.example.org", "dk" to key, "prov" to "max").toCompact()
        val profile = Mrtt().apply {
            assertTrue(parseFromLink(link("connect?v=2&name=Home&host=vpn.example.com&peer=46000&password=p1&client=9000&workers=12&sa=" + encode(sa))))
        }
        assertEquals("vpn.example.com", profile.server); assertEquals(46000, profile.serverPort)
        assertEquals("max", profile.provider); assertEquals(12, profile.workers)
        assertTrue(profile.hasServerBinding())
        val grant = profile.serverBinding("max")
        assertEquals("https://vpn.example.com:57000/api/turn-binding", grant.string("url"))
        assertEquals(Mrtt.bindingGrant("max", "p1"), grant.string("grant"))
        assertEquals("m.example.org", grant.string("dns"))
        assertEquals(sa, Mrtt.importLink(profile.exportToLink())!!.string("server_access"))
    }
    @Test fun aLinkWithoutMdttRunsOnTheClientsOwnAccount() {
        val profile = Mrtt().apply { assertTrue(parseFromLink(link("connect?v=2&host=h.example&peer=46000&password=p&sa=" + encode(jsonObjectOf("pin" to pin).toCompact())))) }
        assertEquals("vk", profile.provider)
        assertFalse(profile.hasServerBinding())
        // Older links' hashes and rooms are not MRTT 1.3's: they import without them.
        val old = Mrtt().apply { assertTrue(parseFromLink(link("connect?v=2&host=h.example&peer=1&password=p&hashes=" + "a".repeat(16)))) }
        assertTrue(old.hashes.isEmpty())
    }
    @Test fun grantIsTheServersBindingSecret() {
        val grant = Mrtt.bindingGrant("vk", "secret")
        assertTrue(grant.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertNotEquals(grant, Mrtt.bindingGrant("max", "secret"))
    }
    @Test fun aV3LinkNeedsAGrantForItsOwnPeer() {
        val grant = jsonObjectOf("provider" to "vk", "peer" to "vpn.example.com:46000", "url" to "https://vpn.example.com:56002/api/turn-binding",
            "grant" to Mrtt.bindingGrant("vk", "p"), "pin" to pin, "dns" to "m.example.org", "dk" to key).toCompact()
        val plain = "connect?v=3&host=vpn.example.com&peer=46000&password=p&binding=" + encode(grant)
        assertEquals("vk", Mrtt.importLink(link(plain))!!.string("provider"))
        assertNull(Mrtt.importLink(link(plain.replace("peer=46000", "peer=46001"))))
    }
    @Test fun sharingADeployedClientUpdatesOnlyThePeerPort() {
        val stale = "connect?v=2&host=vpn.example.com&peer=43000&password=a%2Bb&future=%2B"
        val updated = Mrtt.withPeerPort(link(stale), 43817)
        assertEquals(stale.replace("peer=43000", "peer=43817"), Mrtt.decrypt(updated.removePrefix(Mrtt.SCHEME)))
        assertEquals(updated, Mrtt.withPeerPort(updated, 43817))
    }
    @Test fun refusesWhatTheOriginalRefuses() {
        for (plain in listOf("connect?v=2&host=127.0.0.1&peer=1&password=p", "connect?v=2&host=h&peer=70000&password=p",
            "connect?v=1&host=h&peer=1&password=p", "connect?v=2&host=h&peer=1&password=p&peer=2", "mrtt://connect?v=2&host=h&peer=1"))
            assertNull(plain, Mrtt.importLink(link(plain)))
        assertNull(Mrtt.importLink("csqtt://x"))
    }
    @Test fun subscriptionTakesOnlyValidLinks() {
        val ok = link("connect?v=2&host=vpn.example.com&peer=46000&password=p")
        val sub = Mrtt.SUBSCRIPTION_SCHEME + Mrtt.encrypt(jsonObjectOf("v" to 1, "name" to "S", "links" to app.rawline.mobile.outbound.json.JsonArray.of(
            jsonObjectOf("name" to "ok", "link" to ok), jsonObjectOf("name" to "bad", "link" to "vless://x@y:1"))).toCompact())
        val parsed = ProfileImport.parse(sub).outbounds
        assertEquals(listOf("ok"), parsed.map { it.name })
        assertEquals("mrtt", parsed.single().type)
    }
    @Test fun deployedServerLinkCarriesItsAccess() {
        val server = DeployServer(org.json.JSONObject().put("kind", "mrtt").put("host", "vpn.example.com").put("peerPort", "46000")
            .put("adminPort", "56002").put("mdttDomain", "m.example.org"))
        val access = JsonInput.parseObject(Mrtt.importLink(MrttAdmin.link(server, "p", "Мой", pin, key, ""))!!.string("server_access"))
        assertEquals(pin, access.string("pin")); assertFalse(access.contains("bp")); assertEquals("m.example.org", access.string("dns"))
        server["adminPort"] = "57000"; server["mdttDomain"] = ""
        val other = JsonInput.parseObject(Mrtt.importLink(MrttAdmin.link(server, "p", "", pin, "", ""))!!.string("server_access"))
        assertEquals(57000, other.int("bp")); assertFalse(other.contains("dns"))
    }
    @Test fun labAccountsAsTheServerStoresThem() {
        assertEquals("vk", MrttAdmin.serverId("account")); assertEquals("vk-3", MrttAdmin.serverId("account-3"))
        assertEquals("max-2", MrttAdmin.serverId("max-2"))
        val vk = MrttAdmin.serverAccount(jsonObjectOf("provider" to "vk", "token" to "t", "device_id" to "d"))
        assertEquals("vk", vk.getString("transport")); assertFalse(vk.has("group_id"))
        val max = MrttAdmin.serverAccount(jsonObjectOf("provider" to "max", "token" to "t", "device_id" to "d", "group_id" to "g",
            "user_agent" to jsonObjectOf("deviceType" to "WEB")))
        assertEquals("web", max.getString("transport")); assertEquals("WEB", max.getJSONObject("user_agent").getString("deviceType"))
    }
    @Test fun serverDeployMarkers() {
        assertTrue(DeployProtocol.successful("mrtt", 0, "x\nMRTT_DEPLOY_OK\n"))
        assertFalse(DeployProtocol.successful("mrtt", 0, "not MRTT_DEPLOY_OK"))
        assertEquals(50 to "Шаг", DeployProtocol.progress("mrtt", "MRTT_PROGRESS|0.5|Шаг"))
        assertEquals("порт занят", MrttBundle.failure("[i] шаг\n[✗] первая\n[✗] порт занят\n"))
        assertTrue(MrttBundle.failure("").isNotEmpty())
        assertEquals(pin, MrttBundle.pin("MRTT_ADMIN_PIN|$pin\n"))
        assertEquals(key, MrttBundle.dnsKey("MRTT_DNS_KEY|$key\n"))
        assertEquals("", MrttBundle.dnsKey("MRTT_DNS_KEY|short\n"))
        assertEquals("arm64", MrttBundle.arch("aarch64\n")); assertEquals("amd64", MrttBundle.arch("x86_64")); assertEquals("armv7", MrttBundle.arch("armv7l"))
        assertThrows(IllegalStateException::class.java) { MrttBundle.arch("mips") }
    }
    @Test fun readsPlainUstarEntriesWithoutTheReleaseFolder() {
        val header = ByteArray(512)
        "mrtt-server-v1.5/deploy.sh".toByteArray().copyInto(header)
        "00000000003 ".toByteArray().copyInto(header, 124)
        header[156] = '0'.code.toByte()
        val files = MrttBundle.untar(header + "abc".toByteArray().copyOf(512) + ByteArray(1024))
        assertEquals("abc", files.getValue("deploy.sh").toString(Charsets.UTF_8))
    }
    @Test fun deployLeavesTheRawPortOff() {
        // MRTT 1.5's -listen-raw (56003) is often the panel's WDTT port: like the PC, the deploy does not enable it.
        val server = DeployServer(org.json.JSONObject().put("kind", "mrtt").put("host", "vpn.example.com").put("peerPort", "46000").put("adminPort", "56002").put("sshPort", "22"))
        val env = app.rawline.mobile.deploy.MrttDeploy.environment(server, "/root/mrtt")
        assertTrue(env.contains("MRTT_DTLS_PORT=46000"))
        assertFalse(env.contains("MRTT_RAW_PORT"))
    }
}
