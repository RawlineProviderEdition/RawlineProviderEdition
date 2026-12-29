package app.rawline.mobile.bg.carrier

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

class NativeRootsTest {
    @Test fun carriersReceiveFullBundledRootsOnAllAndroidVersions() {
        assertFalse(NativeRoots.needed(0))
        assertTrue(NativeRoots.needed(24))
        assertTrue(NativeRoots.needed(26))
        assertTrue(NativeRoots.needed(33))
        assertTrue(NativeRoots.needed(34))

        assertTrue(NativeRoots.neededForCarrier(CarrierKind.OLCRTC, 33))
        assertTrue(NativeRoots.neededForCarrier(CarrierKind.OLCRTC, 24))
        assertTrue(NativeRoots.neededForCarrier(CarrierKind.OLCRTC, 34))
        assertFalse(NativeRoots.neededForCarrier(CarrierKind.OLCRTC, 0))
    }

    @Test fun bundledNativeRootsContainIsrgAndGlobalSignR46Certificates() {
        val rawDir = listOf(
            File("app/src/main/res/raw"),
            File("src/main/res/raw"),
        ).first { it.isDirectory }
        val bundle = File(rawDir, "native_roots.pem").readBytes()

        val factory = CertificateFactory.getInstance("X.509")
        val certs = factory.generateCertificates(ByteArrayInputStream(bundle))
            .map { it as X509Certificate }
        assertTrue("Expected full root CA bundle", certs.size >= 50)
        val subjects = certs.map { it.subjectX500Principal.name }
        assertTrue(subjects.any { it.contains("ISRG Root X1") })
        assertTrue(subjects.any { it.contains("GlobalSign Root R46") })
    }
}
