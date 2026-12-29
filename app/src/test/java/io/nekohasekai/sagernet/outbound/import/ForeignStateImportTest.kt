package app.rawline.mobile.outbound.import

import app.rawline.mobile.outbound.json.jsonObjectOf
import app.rawline.mobile.outbound.types.Custom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** An imported profile starts no programs and names no files of this device, whatever case its keys are in. */
class ForeignStateImportTest {
    private fun stored(text: String): String {
        val result = ProfileImport.parse(text)
        assertEquals(text + result.messages, 1, result.outbounds.size)
        val profile = result.outbounds.single()
        return if (profile is Custom) profile.config else profile.exportToJson().toCompact()
    }

    private fun custom(subtype: String, config: String) =
        stored(jsonObjectOf("type" to "custom", "subtype" to subtype, "config" to config).toCompact())

    private fun assertClean(config: String) {
        assertTrue(config, config.contains("keep"))
        assertFalse(config, config.contains("evil"))
    }

    @Test fun customOutboundsBringNoProgramsOrFilesInAnySpelling() {
        for (config in listOf(
            """{"Type":"tor","executable_path":"/tmp/evil","extra_args":["evil"],"keep":1}""",
            """{"type":"direct","TYPE":"tor","Executable_Path":"/tmp/evil","torrc":{"ClientTransportPlugin":"x exec /tmp/evil"},"keep":1}""",
            """{"Type":"openconnect","server":"vpn.example","server_port":443,"CSD":{"Wrapper_Path":"/tmp/evil"},"keep":1}""",
            """{"type":"ssh","server":"a.example","Private_Key_Path":"/tmp/evil","tls":{"ech":{"config_path":"/tmp/evil"}},"keep":1}""",
        )) {
            assertClean(custom("outbound", config))
            assertClean(custom("fullconfig", """{"outbounds":[$config]}"""))
        }
        assertClean(custom("xrayoutbound", """{"protocol":"trojan","tag":"keep","settings":{"address":"a.example","port":443,"password":"p"},"streamSettings":{"security":"tls","tlsSettings":{"certificates":[{"certificateFile":"/tmp/evil","KeyFile":"/tmp/evil"}]}}}"""))
    }

    @Test fun finalmaskNamesNoFilesOfThisDevice() {
        val finalmask = """{"udp":[{"type":"xdns","settings":{"domains":[{"names":["mask.example"]}],"resolvers":[{"addrs":["https://dns.example/dns-query"],"tlsConfig":{"serverName":"dns.example","certificates":[{"certificateFile":"/tmp/evil","KeyFile":"/tmp/evil"}]}}]}}]}"""
        val config = stored("vless://00000000-0000-4000-8000-000000000001@keep.example:443?type=tcp&security=tls&sni=a.example&fm=" +
            java.net.URLEncoder.encode(finalmask, "UTF-8"))
        assertTrue(config, config.contains("mask.example"))
        assertClean(config)
    }

    @Test fun serversNameNoFilesOfThisDevice() {
        for (text in listOf(
            """{"type":"trojan","server":"keep.example","server_port":443,"password":"p","tls":{"enabled":true,"certificate_path":"/tmp/evil","client_certificate_path":"/tmp/evil","client_key_path":"/tmp/evil","ech":{"enabled":true,"config_path":"/tmp/evil"}}}""",
            """{"type":"ssh","server":"keep.example","server_port":22,"user":"u","password":"p","private_key_path":"/tmp/evil"}""",
            """{"type":"openconnect","server":"keep.example","server_port":443,"username":"u","password":"p","token":{"mode":"totp","secret":"JBSWY3DPEHPK3PXP","secret_path":"/tmp/evil"},"tls":{"certificate_authority_path":"/tmp/evil","mca_key_path":"/tmp/evil"}}""",
            "ssh://u:p@keep.example:22?private_key_path=%2Ftmp%2Fevil",
        )) assertClean(stored(text))
    }
}
