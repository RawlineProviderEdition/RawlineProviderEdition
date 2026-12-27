package app.rawline.mobile.outbound

import app.rawline.mobile.outbound.json.jsonObjectOf
import app.rawline.mobile.outbound.types.Csqtt
import app.rawline.mobile.outbound.types.Qwdtt
import app.rawline.mobile.outbound.types.WdttPlus
import org.junit.Assert.*
import org.junit.Test

/** Import defaults fill only what an imported source leaves out, and only during an import. */
class RelayImportDefaultsTest {
    private val csqtt = "csqtt://connect?v=2&host=vpn.example.org&peer=46000&password=p1&name=A"

    @Test fun defaultsApplyOnlyWhileImporting() {
        val bare = jsonObjectOf("type" to "csqtt", "server" to "vpn.example.org", "server_port" to 46000, "password" to "p1")
        assertSame(bare, RelayImportDefaults.apply("csqtt", bare))
        val filled = RelayImportDefaults.importing { RelayImportDefaults.apply("csqtt", bare) }
        for (field in RelayImportDefaults.find("csqtt")!!.fields) assertTrue(field.key, filled.contains(field.key) || field.aliases.any(filled::contains))
        assertFalse("the source is not changed", bare.contains("obfs"))
        assertFalse(RelayImportDefaults.active)
    }

    @Test fun aValueTheSourceNamesWins() {
        val given = jsonObjectOf("type" to "qwdtt", "turn_transport" to "udp", "mode" to "raw")
        val filled = RelayImportDefaults.importing { RelayImportDefaults.apply("qwdtt", given) }
        assertFalse("an alias is the source's own choice", filled.contains("turn_tcp"))
        assertEquals("raw", filled.string("mode"))
    }

    @Test fun subclassesTakeTheirOwnDefaultsNotQwdtts() {
        // CSQTT and TARVIS go through the qWDTT parser as "qwdtt": qWDTT's set must not reach them there.
        val imported = RelayImportDefaults.importing { Csqtt().also { assertTrue(it.parseFromLink(csqtt)) } }
        assertEquals("unified", imported.obfs)
        assertEquals("udp", imported.turnTransport)
        val tarvis = RelayImportDefaults.importing {
            WdttPlus().also { assertTrue(it.parseFromJson(jsonObjectOf("type" to "wdttplus", "server" to "vpn.example.org", "server_port" to 56000, "password" to "p1"))) }
        }
        assertEquals("firefox", tarvis.fingerprint)
        assertTrue(tarvis.vkCallsPreflight)
        val qwdtt = RelayImportDefaults.importing { Qwdtt().also { assertTrue(it.parseFromLink("qwdtt://config?peer=192.0.2.1%3A56000&pass=fixture&hashes=demo_hash_123456789")) } }
        assertEquals("audio", qwdtt.obfs)
        assertTrue(qwdtt.turnTcp)
    }

    @Test fun theChosenVersionReachesLinksThatNameNone() {
        // Both forms of the link leave the version to «Режимы по умолчанию»; outside an import it is 2.5.0.
        for (link in listOf(csqtt, app.rawline.mobile.outbound.link.formatCsqttLink("vpn.example.org", 46000, "p1"))) {
            val profile = Csqtt()
            assertTrue(profile.parseFromLink(link))
            assertEquals("2.5.0", profile.version)
            assertEquals("off", profile.dpiSplit)
        }
        assertEquals("", app.rawline.mobile.outbound.link.parseCsqttLink(app.rawline.mobile.outbound.link.formatCsqttLink("vpn.example.org", 46000, "p1"))!!.version)
    }

    @Test fun freeTurnAndOlcRtcKeepWhatTheirLinksSay() {
        val freeturn = RelayImportDefaults.importing { app.rawline.mobile.outbound.types.Freeturn().also {
            assertTrue(it.parseFromJson(jsonObjectOf("type" to "freeturn", "server" to "192.0.2.1", "threads" to 5, "relay_transport" to "udp"))) } }
        assertEquals(5, freeturn.threads); assertEquals("udp", freeturn.relayTransport); assertEquals(12, freeturn.streamsPerCred)
        val link = "olcrtc://vkteams?vp8channel<vp8-fps=25>@room#" + "ab".repeat(32) + "\$R"
        val olcrtc = RelayImportDefaults.importing { app.rawline.mobile.outbound.types.OlcRtc().also { assertTrue(it.parseFromLink(link)) } }
        val json = olcrtc.exportToJson()
        assertEquals("25", json.obj("options").string("vp8-fps"))
        assertFalse("the bridge's own value is not written", json.obj("options").contains("vp8-batch"))
        assertFalse("options never land beside the profile's fields", json.contains("vp8-fps") || json.contains("fps"))
    }

    @Test fun aSubscriptionUpdateKeepsTheUsersFreeTurnAndOlcRtcChoices() {
        fun freeturn(threads: Int, transport: String, port: Int) = app.rawline.mobile.outbound.types.Freeturn().also {
            assertTrue(it.parseFromJson(jsonObjectOf("type" to "freeturn", "name" to "N", "server" to "192.0.2.1", "server_port" to port, "threads" to threads, "relay_transport" to transport))) }
        val incoming = freeturn(12, "tcp", 57000)
        app.rawline.mobile.bg.carrier.NativeHashPolicy.preserveOther(incoming, listOf(freeturn(24, "udp", 56000)))
        assertEquals(24, incoming.threads); assertEquals("udp", incoming.relayTransport); assertEquals(57000, incoming.serverPort)
        fun olcrtc(dns: String, key: String) = app.rawline.mobile.outbound.types.OlcRtc().also {
            assertTrue(it.parseFromJson(jsonObjectOf("type" to "olcrtc", "name" to "O", "provider" to "vkteams", "transport" to "vp8channel", "room" to "room", "key" to key.repeat(32), "dns" to dns))) }
        val room = olcrtc("8.8.8.8:53", "cd")
        app.rawline.mobile.bg.carrier.NativeHashPolicy.preserveOther(room, listOf(olcrtc("1.1.1.1:53", "ab")))
        assertEquals("1.1.1.1:53", room.exportToJson().string("dns")); assertEquals("cd".repeat(32), room.exportToJson().string("key"))
    }

    @Test fun theMaxChoiceIsStoredByEveryTurnProtocol() {
        for (kind in listOf("qwdtt", "wdttplus", "csqtt", "freeturn")) {
            assertTrue(kind, RelayImportDefaults.find(kind)!!.fields.first { it.key == "prefer_teams" }.options.any { it.value == "max" })
            fun read(source: app.rawline.mobile.outbound.json.JsonObject) = when (kind) {
                "qwdtt" -> Qwdtt(); "csqtt" -> Csqtt(); "freeturn" -> app.rawline.mobile.outbound.types.Freeturn(); else -> app.rawline.mobile.outbound.types.WdttPlus()
            }.also { assertTrue(kind, it.parseFromJson(source)) }
            // What an import with the MAX default fills in.
            val profile = read(jsonObjectOf("type" to kind, "server" to "192.0.2.1", "server_port" to 56000, "password" to "p", "prefer_teams" to "max"))
            val stored = read(profile.exportToJson())
            assertEquals(kind, app.rawline.mobile.bg.carrier.AccountLab.ANY_MAX, app.rawline.mobile.bg.carrier.AccountLab.defaultSource(stored))
            assertFalse(kind, stored.exportToJson().contains("prefer_teams"))
            assertFalse(kind, stored.exportIdentity().contains("prefer_max"))
        }
    }

    @Test fun everyBuiltinIsOneOfItsOptions() {
        for (protocol in RelayImportDefaults.protocols) for (field in protocol.fields)
            assertTrue("${protocol.kind}.${field.key}", field.options.any { it.value == field.builtin })
    }
}
