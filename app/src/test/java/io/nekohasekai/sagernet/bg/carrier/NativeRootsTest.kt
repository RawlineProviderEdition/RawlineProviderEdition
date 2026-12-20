package app.rawline.mobile.bg.carrier

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

class NativeRootsTest {
    @Test fun goCarriersReceiveBundledRootsOnAndroid13WithoutAffectingRustCarriers() {
        assertFalse(NativeRoots.needed(0))
        assertTrue(NativeRoots.needed(24))
        assertFalse(NativeRoots.needed(26))
        assertFalse(NativeRoots.needed(33))

        // On Android 13 (API 33), olcRTC needs GlobalSign Root R46 for *.ktalk.ru.
        assertTrue(NativeRoots.neededForCarrier(CarrierKind.OLCRTC, 33))
        assertTrue(NativeRoots.neededForCarrier(CarrierKind.OLCRTC, 24))
        assertTrue(NativeRoots.neededForCarrier(CarrierKind.OLCRTC, 34))
        assertFalse(NativeRoots.neededForCarrier(CarrierKind.OLCRTC, 0))

        // Non-Go carriers must not receive a partial SSL_CERT_FILE on Android 8+.
        for (kind in listOf(CarrierKind.CSQTT, CarrierKind.AIVPN, CarrierKind.WDTTPLUS)) {
            assertFalse(NativeRoots.neededForCarrier(kind, 33))
            assertTrue(NativeRoots.neededForCarrier(kind, 24))
        }
    }

    @Test fun bundledRootsParseIntoBothIsrgAndGlobalSignR46Certificates() {
        val rawDir = listOf(
            File("app/src/main/res/raw"),
            File("src/main/res/raw"),
        ).first { it.isDirectory }
        val isrg = File(rawDir, "isrg_root_x1.pem").readBytes()
        val r46 = File(rawDir, "globalsign_root_r46.pem").readBytes()
        val combined = NativeRoots.combinePem(isrg, r46)

        val factory = CertificateFactory.getInstance("X.509")
        val certs = factory.generateCertificates(ByteArrayInputStream(combined))
            .map { it as X509Certificate }
        assertEquals(2, certs.size)
        val subjects = certs.map { it.subjectX500Principal.name }
        assertTrue(subjects.any { it.contains("ISRG Root X1") })
        assertTrue(subjects.any { it.contains("GlobalSign Root R46") })
    }
}
