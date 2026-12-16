package app.rawline.mobile.deploy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeployPortsTest {
    private fun server(id: String, kind: String, host: String = "203.0.113.5") =
        DeployServer.create(kind).also { it.json.put("id", id); it["host"] = host }

    private fun clash(vararg servers: DeployServer) =
        servers.flatMap { DeployPorts.held(it) }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys

    @Test
    fun csqttMrttAndQwdttOnOneVpsGetSeparatePorts() {
        val csqtt = server("a", "csqtt").also { DeployPorts.chooseAuto(it, emptyList()) }
        assertEquals("46000", csqtt["peerPort"])
        val mrtt = server("b", "mrtt").also { DeployPorts.chooseAuto(it, listOf(csqtt)) }
        assertEquals("46010", mrtt["peerPort"])
        val qwdtt = server("c", "qwdtt").also { DeployPorts.chooseAuto(it, listOf(csqtt, mrtt)) }
        assertEquals("56000", qwdtt["peerPort"])
        assertTrue(clash(csqtt, mrtt, qwdtt).isEmpty())
        val tarvis = server("d", "wdttplus").also { DeployPorts.chooseAuto(it, listOf(csqtt, mrtt, qwdtt)) }
        assertEquals("56010", tarvis["peerPort"])
        assertTrue(clash(csqtt, mrtt, qwdtt, tarvis).isEmpty())
    }

    @Test
    fun csqttDoesNotHoldItsUnusedWireGuardPort() {
        val qwdtt = server("a", "qwdtt").also { DeployPorts.chooseAuto(it, emptyList()) }
        val csqtt = server("b", "csqtt").also { DeployPorts.chooseAuto(it, listOf(qwdtt)) }
        assertEquals("46000", csqtt["peerPort"])
        assertEquals(46000, csqtt.port("peerPort"))
        assertEquals(setOf(46000, 46002), DeployPorts.held(csqtt))
    }

    @Test
    fun reinstallKeepsItsPortsAfterTheNeighbourIsGone() {
        val qwdtt = server("a", "qwdtt").also { DeployPorts.chooseAuto(it, emptyList()) }
        val tarvis = server("b", "wdttplus").also { DeployPorts.chooseAuto(it, listOf(qwdtt)); it.recordInstallation("x") }
        assertEquals("56010", tarvis["peerPort"])
        DeployPorts.chooseAuto(tarvis, emptyList())
        assertEquals("56010", tarvis["peerPort"])
    }

    @Test
    fun otherHostsDoNotMoveIt() {
        val elsewhere = server("a", "qwdtt", "198.51.100.7").also { DeployPorts.chooseAuto(it, emptyList()) }
        val here = server("b", "wdttplus").also { DeployPorts.chooseAuto(it, listOf(elsewhere)) }
        assertEquals("56000", here["peerPort"])
    }

    @Test
    fun theOpenEditorKeepsWhatTheDeployStored() {
        assertTrue(DeployPorts.storedKeys.containsAll(listOf("peerPort", "webPort", "hostKey", "adminPin", "mdttKey")))
    }
}

class OlcRtcTeamsRoomTest {
    @Test
    fun bareCodeBecomesTheInvite() {
        assertEquals("https://calls.myteam.mail.ru/join/42m0mOTS_rL-OS", DeployServer.teamsRoom(" 42m0mOTS_rL-OS "))
        assertEquals("", DeployServer.teamsRoom("https://evil.example/join/x"))
    }
}
