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

    @Test fun everyBuiltinIsOneOfItsOptions() {
        for (protocol in RelayImportDefaults.protocols) for (field in protocol.fields)
            assertTrue("${protocol.kind}.${field.key}", field.options.any { it.value == field.builtin })
    }
}
