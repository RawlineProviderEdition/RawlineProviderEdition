package app.rawline.mobile.deploy

import org.junit.Assert.*
import org.junit.Test

/** What the pinned installers refuse on the server is refused before SSH, with the conflicting fields named. */
class DeployInstallerLimitsTest {
    private fun server(kind: String, vararg values: Pair<String, String>) = DeployServer.create(kind).apply {
        this["host"]="203.0.113.5";this["sshPassword"]="x";this["password"]=if(kind=="csqtt") "Abcdef1234567890" else "password1"
        this["webUser"]="admin";this["webPassword"]="Secret1";this["manualPorts"]="true"
        for((key,value) in values) this[key]=value
    }
    private fun refused(server: DeployServer) = runCatching { server.validate(true) }.isFailure

    @Test fun csqttPortsThatTheInstallerRefuses() {
        assertFalse(refused(server("csqtt")))
        assertTrue(refused(server("csqtt","peerPort" to "46002")))
        assertTrue(refused(server("csqtt","peerPort" to "22")))
        assertTrue(refused(server("csqtt","peerPort" to "80")))
        assertTrue(refused(server("csqtt","webPort" to "22")))
    }
    @Test fun freeturnComparesPortsOnlyForItsOwnWireGuard() {
        assertTrue(refused(server("freeturn","peerPort" to "56000","wgPort" to "56000")))
        assertFalse(refused(server("freeturn","peerPort" to "56000","wgPort" to "56001")))
        assertFalse(refused(server("freeturn","peerPort" to "56000","wgPort" to "56000","ftBackend" to "external","ftConnect" to "[fd00::1]:51820")))
        assertTrue(refused(server("freeturn","ftBackend" to "external","ftConnect" to "10.0.0.1:65536")))
        assertTrue(refused(server("freeturn","ftBackend" to "external","ftConnect" to "fd00::1:51820")))
        assertFalse(refused(server("freeturn","ftBackend" to "external","ftConnect" to "vpn.example.com:65535")))
    }
    @Test fun wdttPlusTakesAtMostFourDnsServers() {
        assertFalse(refused(server("wdttplus","dns" to "")))
        assertFalse(refused(server("wdttplus","dns" to "1.1.1.1,1.0.0.1,8.8.8.8,2001:4860:4860::8888")))
        assertTrue(refused(server("wdttplus","dns" to "1.1.1.1,1.0.0.1,8.8.8.8,8.8.4.4,9.9.9.9")))
        assertTrue(refused(server("wdttplus","dns" to "1.1.1.1,")))
        assertTrue(refused(server("wdttplus","dns" to ",1.1.1.1")))
        assertTrue(refused(server("wdttplus","dns" to "1.1.1.1,,8.8.8.8")))
        assertTrue(refused(server("wdttplus","dns" to "1.1.1.256")))
    }
}
