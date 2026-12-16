package app.rawline.mobile.deploy

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeployPortsTest {
    private fun server(id: String, kind: String, host: String = "203.0.113.5") =
        DeployServer(JSONObject().put("id", id).put("kind", kind).put("host", host))

    @Test
    fun secondServiceOnTheSameHostMovesUp() {
        val qwdtt = server("a", "qwdtt").also { DeployPorts.chooseAuto(it, emptyList()) }
        assertEquals("56000", qwdtt["peerPort"])
        val mrtt = server("b", "mrtt").also { DeployPorts.chooseAuto(it, listOf(qwdtt)) }
        assertEquals("56010", mrtt["peerPort"])
        assertEquals("56012", mrtt["adminPort"])
        val tarvis = server("c", "wdttplus").also { DeployPorts.chooseAuto(it, listOf(qwdtt, mrtt)) }
        assertEquals("56020", tarvis["peerPort"])
        assertTrue(DeployPorts.held(tarvis).none { it in DeployPorts.held(qwdtt) + DeployPorts.held(mrtt) })
    }

    @Test
    fun otherHostsAndItsOwnRecordDoNotMoveIt() {
        val elsewhere = server("a", "qwdtt", "198.51.100.7").also { DeployPorts.chooseAuto(it, emptyList()) }
        val again = server("b", "mrtt").also { it["peerPort"] = "56000" }
        DeployPorts.chooseAuto(again, listOf(elsewhere, again))
        assertEquals("56000", again["peerPort"])
    }
}
