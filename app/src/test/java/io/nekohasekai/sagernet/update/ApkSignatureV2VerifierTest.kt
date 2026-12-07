package app.rawline.mobile.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ApkSignatureV2VerifierTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun verifiesValidV2RsaSha512Apk() {
        val kp = generateRsaKeyPair()
        val certDer = buildSelfSignedCert(kp, "SHA512withRSA", OID_SHA512_WITH_RSA, includeAlgNull = true)
        val apk = writeSignedApk(
            zipBytes = buildMinimalZip("payload".toByteArray()),
            v2Signers = listOf(TestSigner(kp, certDer, 0x0104, "SHA512withRSA", "SHA-512")),
        )
        assertEquals(setOf(sha256Hex(certDer)), ApkSignatureV2Verifier.verifySignersSha256(apk))
    }

    @Test
    fun verifiesValidV2EcdsaSha256Apk() {
        val kp = generateEcKeyPair()
        val certDer = buildSelfSignedCert(kp, "SHA256withECDSA", OID_SHA256_WITH_ECDSA, includeAlgNull = false)
        val apk = writeSignedApk(
            zipBytes = buildMinimalZip("ec-payload".toByteArray()),
            v2Signers = listOf(TestSigner(kp, certDer, 0x0201, "SHA256withECDSA", "SHA-256")),
        )
        assertEquals(setOf(sha256Hex(certDer)), ApkSignatureV2Verifier.verifySignersSha256(apk))
    }

    @Test
    fun verifiesMultiChunkApkOverOneMegabyte() {
        val kp = generateRsaKeyPair()
        val certDer = buildSelfSignedCert(kp, "SHA256withRSA", OID_SHA256_WITH_RSA, includeAlgNull = true)
        val payload = ByteArray(1_350_000) { (it * 31 + 7).toByte() }
        val apk = writeSignedApk(
            zipBytes = buildMinimalZip(payload, stored = true),
            v2Signers = listOf(TestSigner(kp, certDer, 0x0103, "SHA256withRSA", "SHA-256")),
        )
        assertEquals(setOf(sha256Hex(certDer)), ApkSignatureV2Verifier.verifySignersSha256(apk))
    }

    @Test
    fun verifiesV3AndRespectsSdkRangeWithoutDowngradeOnTamper() {
        val kpV2 = generateRsaKeyPair()
        val certV2 = buildSelfSignedCert(kpV2, "SHA256withRSA", OID_SHA256_WITH_RSA, includeAlgNull = true)
        val kpV3 = generateEcKeyPair()
        val certV3 = buildSelfSignedCert(kpV3, "SHA256withECDSA", OID_SHA256_WITH_ECDSA, includeAlgNull = false)

        val apk = writeSignedApk(
            zipBytes = buildMinimalZip("v3-payload".toByteArray()),
            v2Signers = listOf(TestSigner(kpV2, certV2, 0x0103, "SHA256withRSA", "SHA-256")),
            v3Signers = listOf(TestSigner(kpV3, certV3, 0x0201, "SHA256withECDSA", "SHA-256", minSdk = 28, maxSdk = 36)),
        )
        // SDK 33 uses v3 signer
        assertEquals(setOf(sha256Hex(certV3)), ApkSignatureV2Verifier.verifySignersSha256(apk, sdkInt = 33))
        // SDK 26 has no matching v3 signer and falls back to v2
        assertEquals(setOf(sha256Hex(certV2)), ApkSignatureV2Verifier.verifySignersSha256(apk, sdkInt = 26))

        // Corrupting a byte in v3 block must fail rather than downgrade to v2 on SDK 33
        val tampered = tmp.newFile("tampered-v3.apk")
        val bytes = apk.readBytes()
        val v3IdBytes = byteArrayOf(0xc0.toByte(), 0x68, 0x53, 0xf0.toByte())
        val idx = indexOf(bytes, v3IdBytes)
        assertNotNull(idx)
        bytes[idx!! + 24] = (bytes[idx + 24].toInt() xor 0xff).toByte()
        tampered.writeBytes(bytes)
        assertNull(ApkSignatureV2Verifier.verifySignersSha256(tampered, sdkInt = 33))
    }

    @Test
    fun rejectsTamperedPayloadOrSignatureOrSubstitutedCertOrUnsignedZip() {
        val kp = generateRsaKeyPair()
        val certDer = buildSelfSignedCert(kp, "SHA512withRSA", OID_SHA512_WITH_RSA, includeAlgNull = true)
        val unsigned = tmp.newFile("unsigned.apk").apply { writeBytes(buildMinimalZip("hello".toByteArray())) }
        assertNull(ApkSignatureV2Verifier.verifySignersSha256(unsigned))

        val signed = writeSignedApk(
            zipBytes = buildMinimalZip("hello-world-payload".toByteArray(), stored = true),
            v2Signers = listOf(TestSigner(kp, certDer, 0x0104, "SHA512withRSA", "SHA-512")),
        )
        assertEquals(setOf(sha256Hex(certDer)), ApkSignatureV2Verifier.verifySignersSha256(signed))

        // Flip a byte in ZIP section 1
        val badPayload = tmp.newFile("bad-payload.apk")
        val pBytes = signed.readBytes()
        pBytes[40] = (pBytes[40].toInt() xor 0x01).toByte()
        badPayload.writeBytes(pBytes)
        assertNull(ApkSignatureV2Verifier.verifySignersSha256(badPayload))

        // Substituted certificate whose public key doesn't match signer's publicKey
        val otherKp = generateRsaKeyPair()
        val otherCert = buildSelfSignedCert(otherKp, "SHA512withRSA", OID_SHA512_WITH_RSA, includeAlgNull = true)
        val badCert = writeSignedApk(
            zipBytes = buildMinimalZip("hello".toByteArray()),
            v2Signers = listOf(TestSigner(kp, otherCert, 0x0104, "SHA512withRSA", "SHA-512")),
        )
        assertNull(ApkSignatureV2Verifier.verifySignersSha256(badCert))
    }

    @Test
    fun parsesBinaryManifestUtf16AndUtf8IncludingVersionCodeMajor() {
        val axmlUtf16 = buildBinaryManifest(
            packageName = "app.rawline.mobile",
            versionCode = 115002,
            versionCodeMajor = 0,
            utf8 = false,
        )
        val info16 = ApkSignatureV2Verifier.parseBinaryManifest(axmlUtf16)
        assertEquals(ApkSignatureV2Verifier.ManifestInfo("app.rawline.mobile", 115002L), info16)

        val axmlUtf8 = buildBinaryManifest(
            packageName = "app.rawline.mobile",
            versionCode = 115002,
            versionCodeMajor = 2,
            utf8 = true,
        )
        val apkFile = tmp.newFile("manifest-test.apk")
        apkFile.writeBytes(buildMinimalZip("ok".toByteArray(), manifestBytes = axmlUtf8))
        val info8 = ApkSignatureV2Verifier.parseManifestInfo(apkFile)
        val expectedCode = (2L shl 32) or 115002L
        assertEquals(ApkSignatureV2Verifier.ManifestInfo("app.rawline.mobile", expectedCode), info8)
    }

    // --- Synthetic APK / V2 / V3 / DER / AXML test builders ---

    private data class TestSigner(
        val kp: KeyPair,
        val certDer: ByteArray,
        val algId: Int,
        val jcaSigAlg: String,
        val digestName: String,
        val minSdk: Int = 24,
        val maxSdk: Int = Int.MAX_VALUE,
    )

    private fun generateRsaKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun generateEcKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun buildMinimalZip(
        payload: ByteArray,
        stored: Boolean = false,
        manifestBytes: ByteArray? = null,
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            if (manifestBytes != null) {
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(manifestBytes)
                zos.closeEntry()
            }
            val entry = ZipEntry("assets/test.bin")
            if (stored) {
                entry.method = ZipEntry.STORED
                entry.size = payload.size.toLong()
                entry.compressedSize = payload.size.toLong()
                val crc = java.util.zip.CRC32().apply { update(payload) }
                entry.crc = crc.value
            }
            zos.putNextEntry(entry)
            zos.write(payload)
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun writeSignedApk(
        zipBytes: ByteArray,
        v2Signers: List<TestSigner> = emptyList(),
        v3Signers: List<TestSigner> = emptyList(),
    ): File {
        val eocdOff = findEocd(zipBytes)
        val buf = ByteBuffer.wrap(zipBytes).order(ByteOrder.LITTLE_ENDIAN)
        val cdSize = buf.getInt(eocdOff + 12)
        val cdOff = buf.getInt(eocdOff + 16)
        val section1 = zipBytes.copyOfRange(0, cdOff)
        val section3 = zipBytes.copyOfRange(cdOff, eocdOff)
        val section4Orig = zipBytes.copyOfRange(eocdOff, zipBytes.size)

        val digestsByName = HashMap<String, ByteArray>()
        for (s in v2Signers + v3Signers) {
            digestsByName.getOrPut(s.digestName) {
                // Before signing block insertion, section4 cdOffset already equals section1.size (= sigBlockStart)
                computeChunkedDigest(s.digestName, section1, section3, section4Orig)
            }
        }

        val pairs = ByteArrayOutputStream()
        if (v2Signers.isNotEmpty()) {
            val v2 = encodeSchemeBlock(v2Signers, digestsByName, isV3 = false)
            writePair(pairs, 0x7109871a, v2)
        }
        if (v3Signers.isNotEmpty()) {
            val v3 = encodeSchemeBlock(v3Signers, digestsByName, isV3 = true)
            writePair(pairs, 0xf05368c0.toInt(), v3)
        }
        val pairBytes = pairs.toByteArray()
        val sizeOfBlock = pairBytes.size.toLong() + 24L
        val sigBlock = ByteArrayOutputStream().apply {
            write(longLe(sizeOfBlock))
            write(pairBytes)
            write(longLe(sizeOfBlock))
            write("APK Sig Block 42".toByteArray(Charsets.US_ASCII))
        }.toByteArray()

        val section4Updated = section4Orig.copyOf()
        ByteBuffer.wrap(section4Updated).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(16, cdOff + sigBlock.size)

        val file = tmp.newFile("signed-${System.nanoTime()}.apk")
        file.outputStream().use { out ->
            out.write(section1)
            out.write(sigBlock)
            out.write(section3)
            out.write(section4Updated)
        }
        return file
    }

    private fun encodeSchemeBlock(
        signers: List<TestSigner>,
        digestsByName: Map<String, ByteArray>,
        isV3: Boolean,
    ): ByteArray {
        val signersBuf = ByteArrayOutputStream()
        for (s in signers) {
            val digestEntry = ByteArrayOutputStream().apply {
                write(intLe(s.algId))
                writeLenPrefixed(digestsByName.getValue(s.digestName))
            }.toByteArray()
            val digestsSeq = ByteArrayOutputStream().apply { writeLenPrefixed(digestEntry) }.toByteArray()
            val certsSeq = ByteArrayOutputStream().apply { writeLenPrefixed(s.certDer) }.toByteArray()
            val signedData = ByteArrayOutputStream().apply {
                writeLenPrefixed(digestsSeq)
                writeLenPrefixed(certsSeq)
                if (isV3) {
                    write(intLe(s.minSdk))
                    write(intLe(s.maxSdk))
                }
                writeLenPrefixed(ByteArray(0)) // additional attributes
            }.toByteArray()

            val sigBytes = Signature.getInstance(s.jcaSigAlg).apply {
                initSign(s.kp.private)
                update(signedData)
            }.sign()
            val sigEntry = ByteArrayOutputStream().apply {
                write(intLe(s.algId))
                writeLenPrefixed(sigBytes)
            }.toByteArray()
            val sigsSeq = ByteArrayOutputStream().apply { writeLenPrefixed(sigEntry) }.toByteArray()

            val signerBytes = ByteArrayOutputStream().apply {
                writeLenPrefixed(signedData)
                if (isV3) {
                    write(intLe(s.minSdk))
                    write(intLe(s.maxSdk))
                }
                writeLenPrefixed(sigsSeq)
                writeLenPrefixed(s.kp.public.encoded)
            }.toByteArray()
            signersBuf.writeLenPrefixed(signerBytes)
        }
        return ByteArrayOutputStream().apply { writeLenPrefixed(signersBuf.toByteArray()) }.toByteArray()
    }

    private fun computeChunkedDigest(jcaAlg: String, vararg sections: ByteArray): ByteArray {
        val chunkSize = 1024 * 1024
        val totalChunks = sections.sumOf { if (it.isEmpty()) 0 else (it.size + chunkSize - 1) / chunkSize }
        val topMd = MessageDigest.getInstance(jcaAlg)
        topMd.update(0x5a.toByte())
        topMd.update(intLe(totalChunks))
        val chunkMd = MessageDigest.getInstance(jcaAlg)
        for (sec in sections) {
            var pos = 0
            while (pos < sec.size) {
                val len = minOf(chunkSize, sec.size - pos)
                chunkMd.reset()
                chunkMd.update(0xa5.toByte())
                chunkMd.update(intLe(len))
                chunkMd.update(sec, pos, len)
                topMd.update(chunkMd.digest())
                pos += len
            }
        }
        return topMd.digest()
    }

    private fun buildBinaryManifest(
        packageName: String,
        versionCode: Int,
        versionCodeMajor: Int,
        utf8: Boolean,
    ): ByteArray {
        val strings = listOf("versionCode", "versionCodeMajor", "package", "manifest", packageName)
        val resIds = intArrayOf(0x0101021b, 0x01010576)

        val strData = ByteArrayOutputStream()
        val offsets = IntArray(strings.size)
        for (i in strings.indices) {
            offsets[i] = strData.size()
            if (utf8) {
                val utf8Bytes = strings[i].toByteArray(Charsets.UTF_8)
                strData.write(strings[i].length)
                strData.write(utf8Bytes.size)
                strData.write(utf8Bytes)
                strData.write(0)
            } else {
                val u16 = strings[i].toByteArray(Charsets.UTF_16LE)
                strData.write(shortLe(strings[i].length))
                strData.write(u16)
                strData.write(shortLe(0))
            }
        }
        while (strData.size() % 4 != 0) strData.write(0)
        val strDataBytes = strData.toByteArray()

        val spHeaderSize = 28
        val stringsStart = spHeaderSize + strings.size * 4
        val spChunkSize = stringsStart + strDataBytes.size
        val spChunk = ByteArrayOutputStream().apply {
            write(shortLe(0x0001))
            write(shortLe(spHeaderSize))
            write(intLe(spChunkSize))
            write(intLe(strings.size))
            write(intLe(0)) // styleCount
            write(intLe(if (utf8) (1 shl 8) else 0))
            write(intLe(stringsStart))
            write(intLe(0)) // stylesStart
            for (o in offsets) write(intLe(o))
            write(strDataBytes)
        }.toByteArray()

        val rmChunk = ByteArrayOutputStream().apply {
            write(shortLe(0x0180))
            write(shortLe(8))
            write(intLe(8 + resIds.size * 4))
            for (id in resIds) write(intLe(id))
        }.toByteArray()

        val attrs = ByteArrayOutputStream()
        fun addAttr(ns: Int, nameIdx: Int, rawVal: Int, type: Int, data: Int) {
            attrs.write(intLe(ns))
            attrs.write(intLe(nameIdx))
            attrs.write(intLe(rawVal))
            attrs.write(shortLe(8))
            attrs.write(0)
            attrs.write(type)
            attrs.write(intLe(data))
        }
        addAttr(ns = -1, nameIdx = 2, rawVal = 4, type = 0x03, data = 4) // package
        addAttr(ns = 0, nameIdx = 0, rawVal = -1, type = 0x10, data = versionCode) // versionCode
        if (versionCodeMajor != 0) {
            addAttr(ns = 0, nameIdx = 1, rawVal = -1, type = 0x10, data = versionCodeMajor)
        }
        val attrCount = if (versionCodeMajor != 0) 3 else 2
        val attrBytes = attrs.toByteArray()
        val seChunkSize = 16 + 20 + attrBytes.size
        val seChunk = ByteArrayOutputStream().apply {
            write(shortLe(0x0102))
            write(shortLe(16))
            write(intLe(seChunkSize))
            write(intLe(1))
            write(intLe(-1))
            write(intLe(-1)) // ns
            write(intLe(3)) // "manifest"
            write(shortLe(20)) // attrStart
            write(shortLe(20)) // attrSize
            write(shortLe(attrCount))
            write(shortLe(0))
            write(shortLe(0))
            write(shortLe(0))
            write(attrBytes)
        }.toByteArray()

        val totalSize = 8 + spChunk.size + rmChunk.size + seChunk.size
        return ByteArrayOutputStream().apply {
            write(shortLe(0x0003))
            write(shortLe(8))
            write(intLe(totalSize))
            write(spChunk)
            write(rmChunk)
            write(seChunk)
        }.toByteArray()
    }

    private fun buildSelfSignedCert(
        kp: KeyPair,
        jcaSigAlg: String,
        sigAlgOid: ByteArray,
        includeAlgNull: Boolean,
    ): ByteArray {
        val algId = derSeq(if (includeAlgNull) sigAlgOid + byteArrayOf(0x05, 0x00) else sigAlgOid)
        val cnAttr = derSeq(byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03) + derTag(0x0c, "RawlineTest".toByteArray()))
        val name = derSeq(derTag(0x31, cnAttr))
        val validity = derSeq(
            derTag(0x17, "240101000000Z".toByteArray()) + derTag(0x17, "350101000000Z".toByteArray()),
        )
        val version = derTag(0xa0, derTag(0x02, byteArrayOf(0x02)))
        val serial = derTag(0x02, byteArrayOf(0x01))
        val tbs = derSeq(version + serial + algId + name + validity + name + kp.public.encoded)
        val sig = Signature.getInstance(jcaSigAlg).apply {
            initSign(kp.private)
            update(tbs)
        }.sign()
        val bitString = derTag(0x03, byteArrayOf(0x00) + sig)
        return derSeq(tbs + algId + bitString)
    }

    private fun derSeq(content: ByteArray): ByteArray = derTag(0x30, content)

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 0x80 -> out.write(len)
            len < 0x100 -> {
                out.write(0x81)
                out.write(len)
            }
            else -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xff)
                out.write(len and 0xff)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun findEocd(zip: ByteArray): Int {
        val buf = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN)
        for (i in zip.size - 22 downTo 0) {
            if (buf.getInt(i) == 0x06054b50) return i
        }
        throw IllegalStateException("EOCD not found")
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int? {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return null
    }

    private fun writePair(out: ByteArrayOutputStream, id: Int, value: ByteArray) {
        out.write(longLe(4L + value.size))
        out.write(intLe(id))
        out.write(value)
    }

    private fun ByteArrayOutputStream.writeLenPrefixed(bytes: ByteArray) {
        write(intLe(bytes.size))
        write(bytes)
    }

    private fun shortLe(v: Int): ByteArray = byteArrayOf((v and 0xff).toByte(), ((v ushr 8) and 0xff).toByte())

    private fun intLe(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private fun longLe(v: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private val OID_SHA256_WITH_RSA = byteArrayOf(0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x0b)
        private val OID_SHA512_WITH_RSA = byteArrayOf(0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x0d)
        private val OID_SHA256_WITH_ECDSA = byteArrayOf(0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x04, 0x03, 0x02)
    }
}
