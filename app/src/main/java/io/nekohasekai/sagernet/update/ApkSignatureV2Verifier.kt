package app.rawline.mobile.update

import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PSSParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.zip.ZipFile

/**
 * Low-memory, streaming APK Signature Scheme v2/v3 verifier and minimal binary AndroidManifest
 * reader used as a fallback when Android's in-process [android.content.pm.PackageManager.getPackageArchiveInfo]
 * fails (e.g., AOSP bugs #159537841/#243324820 on Android 9-13 or 32-bit armv7 mmap exhaustion on
 * large APKs). Reads the APK sequentially with a fixed 1 MiB buffer and zero memory-mapping.
 */
object ApkSignatureV2Verifier {

    data class ManifestInfo(val packageName: String, val versionCode: Long)

    private const val ZIP_EOCD_SIG = 0x06054b50
    private const val ZIP64_EOCD_LOCATOR_SIG = 0x07064b50
    private const val ZIP_EOCD_MIN_SIZE = 22
    private const val ZIP_MAX_COMMENT = 65535
    private const val ZIP_EOCD_CD_SIZE_OFFSET = 12
    private const val ZIP_EOCD_CD_OFFSET_OFFSET = 16
    private const val ZIP_EOCD_COMMENT_LEN_OFFSET = 20

    private val APK_SIG_BLOCK_MAGIC = "APK Sig Block 42".toByteArray(Charsets.US_ASCII)
    private const val APK_SIG_BLOCK_MIN_SIZE = 32L
    private const val APK_SIG_BLOCK_MAX_SIZE = 32L * 1024L * 1024L
    private const val APK_SIG_SCHEME_V2_BLOCK_ID = 0x7109871a
    private const val APK_SIG_SCHEME_V3_BLOCK_ID = 0xf05368c0.toInt()

    private const val CHUNK_SIZE = 1024 * 1024

    // APK Signature Scheme v2/v3 algorithm IDs
    private const val SIG_RSA_PSS_SHA256 = 0x0101
    private const val SIG_RSA_PSS_SHA512 = 0x0102
    private const val SIG_RSA_PKCS1_SHA256 = 0x0103
    private const val SIG_RSA_PKCS1_SHA512 = 0x0104
    private const val SIG_ECDSA_SHA256 = 0x0201
    private const val SIG_ECDSA_SHA512 = 0x0202
    private const val SIG_DSA_SHA256 = 0x0301

    private const val DIGEST_CHUNKED_SHA256 = 1
    private const val DIGEST_CHUNKED_SHA512 = 2

    private const val RES_XML_TYPE = 0x0003
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val ATTR_VERSION_CODE_RES_ID = 0x0101021b
    private const val ATTR_VERSION_CODE_MAJOR_RES_ID = 0x01010576

    private data class SigAlgSpec(
        val keyAlgorithm: String,
        val jcaSignatureAlgorithm: String,
        val contentDigestAlgorithm: Int,
        val pssSpec: PSSParameterSpec? = null,
    )

    private fun sigAlgSpec(algId: Int): SigAlgSpec? = when (algId) {
        SIG_RSA_PSS_SHA256 -> SigAlgSpec(
            "RSA", "SHA256withRSA/PSS", DIGEST_CHUNKED_SHA256,
            PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1),
        )
        SIG_RSA_PSS_SHA512 -> SigAlgSpec(
            "RSA", "SHA512withRSA/PSS", DIGEST_CHUNKED_SHA512,
            PSSParameterSpec("SHA-512", "MGF1", MGF1ParameterSpec.SHA512, 64, 1),
        )
        SIG_RSA_PKCS1_SHA256 -> SigAlgSpec("RSA", "SHA256withRSA", DIGEST_CHUNKED_SHA256)
        SIG_RSA_PKCS1_SHA512 -> SigAlgSpec("RSA", "SHA512withRSA", DIGEST_CHUNKED_SHA512)
        SIG_ECDSA_SHA256 -> SigAlgSpec("EC", "SHA256withECDSA", DIGEST_CHUNKED_SHA256)
        SIG_ECDSA_SHA512 -> SigAlgSpec("EC", "SHA512withECDSA", DIGEST_CHUNKED_SHA512)
        SIG_DSA_SHA256 -> SigAlgSpec("DSA", "SHA256withDSA", DIGEST_CHUNKED_SHA256)
        else -> null
    }

    /**
     * Cryptographically verifies the APK Signature Scheme v3 (if matching [sdkInt]) or v2 block
     * over the entire APK file and returns lowercase hex SHA-256 digests of the verified signer
     * X.509 certificates, or null if the APK is unsigned, malformed, or fails verification.
     */
    private sealed class SchemeResult {
        class Verified(val signers: Set<String>) : SchemeResult()
        object NoMatchingSigner : SchemeResult()
        object Invalid : SchemeResult()
    }

    fun verifySignersSha256(file: File, sdkInt: Int = Int.MAX_VALUE): Set<String>? = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val fileLen = raf.length()
            val layout = findApkSigningBlock(raf, fileLen) ?: return null
            val v3Block = layout.blocks[APK_SIG_SCHEME_V3_BLOCK_ID]
            val v2Block = layout.blocks[APK_SIG_SCHEME_V2_BLOCK_ID]
            if (v3Block != null) {
                when (val r = verifySchemeBlock(raf, fileLen, layout, v3Block, isV3 = true, sdkInt = sdkInt)) {
                    is SchemeResult.Verified -> return r.signers
                    is SchemeResult.Invalid -> return null
                    is SchemeResult.NoMatchingSigner -> Unit
                }
            }
            if (v2Block != null) {
                return (verifySchemeBlock(raf, fileLen, layout, v2Block, isV3 = false, sdkInt = sdkInt) as? SchemeResult.Verified)?.signers
            }
            null
        }
    }.getOrNull()

    /**
     * Parses `package` and `android:versionCode` (including `versionCodeMajor`) directly from the
     * binary `AndroidManifest.xml` inside [file] without invoking `PackageManager`.
     */
    fun parseManifestInfo(file: File): ManifestInfo? = runCatching {
        ZipFile(file).use { zip ->
            val entry = zip.getEntry("AndroidManifest.xml") ?: return null
            if (entry.size > 8L * 1024L * 1024L) return null
            val bytes = zip.getInputStream(entry).use { it.readBytes() }
            parseBinaryManifest(bytes)
        }
    }.getOrNull()

    internal fun parseBinaryManifest(bytes: ByteArray): ManifestInfo? {
        if (bytes.size < 8) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val fileType = buf.getShort(0).toInt() and 0xffff
        val fileHeaderSize = buf.getShort(2).toInt() and 0xffff
        val fileSize = buf.getInt(4)
        if (fileType != RES_XML_TYPE || fileHeaderSize < 8 || fileSize > bytes.size) return null

        var strings: List<String> = emptyList()
        var resourceIds = IntArray(0)
        var pos = fileHeaderSize

        while (pos + 8 <= fileSize) {
            val chunkType = buf.getShort(pos).toInt() and 0xffff
            val chunkHeaderSize = buf.getShort(pos + 2).toInt() and 0xffff
            val chunkSize = buf.getInt(pos + 4)
            if (chunkSize < 8 || chunkHeaderSize < 8 || pos + chunkSize > fileSize) return null

            when (chunkType) {
                RES_STRING_POOL_TYPE -> {
                    strings = parseStringPool(bytes, buf, pos, chunkHeaderSize, chunkSize) ?: return null
                }
                RES_XML_RESOURCE_MAP_TYPE -> {
                    val count = (chunkSize - chunkHeaderSize) / 4
                    resourceIds = IntArray(count) { i -> buf.getInt(pos + chunkHeaderSize + i * 4) }
                }
                RES_XML_START_ELEMENT_TYPE -> {
                    if (pos + chunkHeaderSize + 20 > pos + chunkSize) return null
                    val ext = pos + chunkHeaderSize
                    val nameIdx = buf.getInt(ext + 4)
                    val attrStart = buf.getShort(ext + 8).toInt() and 0xffff
                    val attrSize = buf.getShort(ext + 10).toInt() and 0xffff
                    val attrCount = buf.getShort(ext + 12).toInt() and 0xffff
                    val tagName = strings.getOrNull(nameIdx)
                    if (tagName == "manifest" && attrSize >= 20) {
                        var packageName: String? = null
                        var versionMinor: Int? = null
                        var versionMajor = 0
                        val attrsBase = ext + attrStart
                        for (i in 0 until attrCount) {
                            val a = attrsBase + i * attrSize
                            if (a + 20 > pos + chunkSize) return null
                            val attrNs = buf.getInt(a)
                            val attrNameIdx = buf.getInt(a + 4)
                            val rawValIdx = buf.getInt(a + 8)
                            val valType = bytes[a + 15].toInt() and 0xff
                            val valData = buf.getInt(a + 16)
                            val attrName = strings.getOrNull(attrNameIdx)
                            val attrResId = if (attrNameIdx in resourceIds.indices) resourceIds[attrNameIdx] else 0

                            if (attrNs == -1 && attrName == "package") {
                                packageName = if (valType == 0x03) strings.getOrNull(valData) else strings.getOrNull(rawValIdx)
                            } else if ((attrResId == ATTR_VERSION_CODE_RES_ID || attrName == "versionCode") && valType in 0x10..0x1f) {
                                versionMinor = valData
                            } else if ((attrResId == ATTR_VERSION_CODE_MAJOR_RES_ID || attrName == "versionCodeMajor") && valType in 0x10..0x1f) {
                                versionMajor = valData
                            }
                        }
                        if (!packageName.isNullOrEmpty() && versionMinor != null) {
                            val longCode = (versionMajor.toLong() shl 32) or (versionMinor.toLong() and 0xffffffffL)
                            return ManifestInfo(packageName, longCode)
                        }
                        return null
                    }
                }
            }
            pos += chunkSize
        }
        return null
    }

    private fun parseStringPool(
        bytes: ByteArray,
        buf: ByteBuffer,
        chunkStart: Int,
        headerSize: Int,
        chunkSize: Int,
    ): List<String>? {
        if (headerSize < 28) return null
        val stringCount = buf.getInt(chunkStart + 8)
        val flags = buf.getInt(chunkStart + 16)
        val stringsStart = buf.getInt(chunkStart + 20)
        if (stringCount < 0 || stringsStart < headerSize || stringsStart > chunkSize) return null
        val isUtf8 = (flags and (1 shl 8)) != 0
        val offsetsBase = chunkStart + headerSize
        val dataBase = chunkStart + stringsStart
        val chunkEnd = chunkStart + chunkSize
        if (offsetsBase + stringCount.toLong() * 4L > dataBase) return null

        val result = ArrayList<String>(stringCount)
        for (i in 0 until stringCount) {
            val relOff = buf.getInt(offsetsBase + i * 4)
            if (relOff < 0) return null
            var p = dataBase + relOff
            if (p >= chunkEnd) return null
            if (isUtf8) {
                // Skip UTF-16 code-unit length (1 or 2 bytes)
                val first16 = bytes[p++].toInt() and 0xff
                if ((first16 and 0x80) != 0) p++
                if (p >= chunkEnd) return null
                // Read UTF-8 byte length (1 or 2 bytes)
                val b0 = bytes[p++].toInt() and 0xff
                val byteLen = if ((b0 and 0x80) != 0) {
                    if (p >= chunkEnd) return null
                    ((b0 and 0x7f) shl 8) or (bytes[p++].toInt() and 0xff)
                } else {
                    b0
                }
                if (p + byteLen > chunkEnd) return null
                result += String(bytes, p, byteLen, Charsets.UTF_8)
            } else {
                if (p + 2 > chunkEnd) return null
                val u0 = buf.getShort(p).toInt() and 0xffff
                p += 2
                val charLen = if ((u0 and 0x8000) != 0) {
                    if (p + 2 > chunkEnd) return null
                    val u1 = buf.getShort(p).toInt() and 0xffff
                    p += 2
                    ((u0 and 0x7fff) shl 16) or u1
                } else {
                    u0
                }
                val byteLen = charLen * 2
                if (byteLen < 0 || p + byteLen > chunkEnd) return null
                result += String(bytes, p, byteLen, Charsets.UTF_16LE)
            }
        }
        return result
    }

    private data class ApkSigningLayout(
        val sigBlockStart: Long,
        val cdOffset: Long,
        val eocdOffset: Long,
        val blocks: Map<Int, ByteArray>,
    )

    private fun findApkSigningBlock(raf: RandomAccessFile, fileLen: Long): ApkSigningLayout? {
        if (fileLen < ZIP_EOCD_MIN_SIZE) return null
        val maxSearch = minOf(fileLen, (ZIP_EOCD_MIN_SIZE + ZIP_MAX_COMMENT).toLong()).toInt()
        val tailStart = fileLen - maxSearch
        val tail = ByteArray(maxSearch)
        raf.seek(tailStart)
        raf.readFully(tail)
        val tailBuf = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)

        var eocdOffset = -1L
        for (i in maxSearch - ZIP_EOCD_MIN_SIZE downTo 0) {
            if (tailBuf.getInt(i) == ZIP_EOCD_SIG) {
                val commentLen = tailBuf.getShort(i + ZIP_EOCD_COMMENT_LEN_OFFSET).toInt() and 0xffff
                if (i + ZIP_EOCD_MIN_SIZE + commentLen == maxSearch) {
                    eocdOffset = tailStart + i
                    break
                }
            }
        }
        if (eocdOffset < 0) return null

        // Reject ZIP64 EOCD locator immediately preceding EOCD.
        if (eocdOffset >= 20) {
            val locBuf = ByteArray(4)
            raf.seek(eocdOffset - 20)
            raf.readFully(locBuf)
            if (ByteBuffer.wrap(locBuf).order(ByteOrder.LITTLE_ENDIAN).getInt(0) == ZIP64_EOCD_LOCATOR_SIG) {
                return null
            }
        }

        val eocdRel = (eocdOffset - tailStart).toInt()
        val cdSize = tailBuf.getInt(eocdRel + ZIP_EOCD_CD_SIZE_OFFSET).toLong() and 0xffffffffL
        val cdOffset = tailBuf.getInt(eocdRel + ZIP_EOCD_CD_OFFSET_OFFSET).toLong() and 0xffffffffL
        if (cdOffset == 0xffffffffL || cdSize == 0xffffffffL || cdOffset + cdSize != eocdOffset) return null
        if (cdOffset < APK_SIG_BLOCK_MIN_SIZE) return null

        val footer = ByteArray(24)
        raf.seek(cdOffset - 24)
        raf.readFully(footer)
        for (i in APK_SIG_BLOCK_MAGIC.indices) {
            if (footer[8 + i] != APK_SIG_BLOCK_MAGIC[i]) return null
        }
        val sizeBottom = ByteBuffer.wrap(footer, 0, 8).order(ByteOrder.LITTLE_ENDIAN).getLong(0)
        if (sizeBottom < 24L || sizeBottom > APK_SIG_BLOCK_MAX_SIZE) return null
        val totalSize = sizeBottom + 8L
        val sigBlockStart = cdOffset - totalSize
        if (sigBlockStart < 0) return null

        val header = ByteArray(8)
        raf.seek(sigBlockStart)
        raf.readFully(header)
        val sizeTop = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getLong(0)
        if (sizeTop != sizeBottom) return null

        val pairsLen = (sizeBottom - 24L).toInt()
        val pairsBytes = ByteArray(pairsLen)
        raf.seek(sigBlockStart + 8L)
        raf.readFully(pairsBytes)
        val pairsBuf = ByteBuffer.wrap(pairsBytes).order(ByteOrder.LITTLE_ENDIAN)

        val blocks = LinkedHashMap<Int, ByteArray>()
        while (pairsBuf.hasRemaining()) {
            if (pairsBuf.remaining() < 12) return null
            val pairLen = pairsBuf.getLong()
            if (pairLen < 4L || pairLen > pairsBuf.remaining().toLong()) return null
            val id = pairsBuf.getInt()
            val value = ByteArray((pairLen - 4L).toInt())
            pairsBuf.get(value)
            blocks[id] = value
        }
        return ApkSigningLayout(sigBlockStart, cdOffset, eocdOffset, blocks)
    }

    private fun verifySchemeBlock(
        raf: RandomAccessFile,
        fileLen: Long,
        layout: ApkSigningLayout,
        blockBytes: ByteArray,
        isV3: Boolean,
        sdkInt: Int,
    ): SchemeResult {
        val blockBuf = ByteBuffer.wrap(blockBytes).order(ByteOrder.LITTLE_ENDIAN)
        val signers = readLengthPrefixedSlice(blockBuf) ?: return SchemeResult.Invalid
        if (blockBuf.hasRemaining()) return SchemeResult.Invalid

        val certFactory = CertificateFactory.getInstance("X.509")
        val contentDigests = LinkedHashMap<Int, ByteArray>()
        val verifiedSigners = HashSet<String>()
        var signerCount = 0

        while (signers.hasRemaining()) {
            val signer = readLengthPrefixedSlice(signers) ?: return SchemeResult.Invalid
            val signedDataBytes = readLengthPrefixedBytes(signer) ?: return SchemeResult.Invalid
            var v3MinSdk = 0
            var v3MaxSdk = 0
            if (isV3) {
                if (signer.remaining() < 8) return SchemeResult.Invalid
                v3MinSdk = signer.getInt()
                v3MaxSdk = signer.getInt()
                if (sdkInt < v3MinSdk || sdkInt > v3MaxSdk) continue
            }
            val signatures = readLengthPrefixedSlice(signer) ?: return SchemeResult.Invalid
            val publicKeyBytes = readLengthPrefixedBytes(signer) ?: return SchemeResult.Invalid

            val supportedSigs = ArrayList<Pair<Int, ByteArray>>()
            while (signatures.hasRemaining()) {
                val entry = readLengthPrefixedSlice(signatures) ?: return SchemeResult.Invalid
                if (entry.remaining() < 8) return SchemeResult.Invalid
                val algId = entry.getInt()
                val sigBytes = readLengthPrefixedBytes(entry) ?: return SchemeResult.Invalid
                if (sigAlgSpec(algId) != null) {
                    supportedSigs += algId to sigBytes
                }
            }
            if (supportedSigs.isEmpty()) return SchemeResult.Invalid

            val verifiedAlgIds = HashSet<Int>()
            for ((algId, sigBytes) in supportedSigs) {
                val spec = sigAlgSpec(algId) ?: return SchemeResult.Invalid
                val pubKey = KeyFactory.getInstance(spec.keyAlgorithm)
                    .generatePublic(X509EncodedKeySpec(publicKeyBytes))
                val verifier = Signature.getInstance(spec.jcaSignatureAlgorithm)
                if (spec.pssSpec != null) verifier.setParameter(spec.pssSpec)
                verifier.initVerify(pubKey)
                verifier.update(signedDataBytes)
                if (!verifier.verify(sigBytes)) return SchemeResult.Invalid
                verifiedAlgIds += algId
            }

            // Parse signedData and enforce algorithm + public key + v3 SDK invariants
            val signedData = ByteBuffer.wrap(signedDataBytes).order(ByteOrder.LITTLE_ENDIAN)
            val digestsSlice = readLengthPrefixedSlice(signedData) ?: return SchemeResult.Invalid
            val certsSlice = readLengthPrefixedSlice(signedData) ?: return SchemeResult.Invalid
            if (isV3) {
                if (signedData.remaining() < 8) return SchemeResult.Invalid
                val sdMinSdk = signedData.getInt()
                val sdMaxSdk = signedData.getInt()
                if (sdMinSdk != v3MinSdk || sdMaxSdk != v3MaxSdk) return SchemeResult.Invalid
            }

            val digestAlgIds = HashSet<Int>()
            while (digestsSlice.hasRemaining()) {
                val entry = readLengthPrefixedSlice(digestsSlice) ?: return SchemeResult.Invalid
                if (entry.remaining() < 8) return SchemeResult.Invalid
                val algId = entry.getInt()
                val digestBytes = readLengthPrefixedBytes(entry) ?: return SchemeResult.Invalid
                val spec = sigAlgSpec(algId) ?: continue
                digestAlgIds += algId
                val existing = contentDigests[spec.contentDigestAlgorithm]
                if (existing != null) {
                    if (!MessageDigest.isEqual(existing, digestBytes)) return SchemeResult.Invalid
                } else {
                    contentDigests[spec.contentDigestAlgorithm] = digestBytes
                }
            }
            if (digestAlgIds != verifiedAlgIds) return SchemeResult.Invalid

            val firstCertBytes = readLengthPrefixedBytes(certsSlice) ?: return SchemeResult.Invalid
            val cert = certFactory.generateCertificate(ByteArrayInputStream(firstCertBytes)) as? X509Certificate
                ?: return SchemeResult.Invalid
            if (!cert.publicKey.encoded.contentEquals(publicKeyBytes)) return SchemeResult.Invalid

            val certSha256 = MessageDigest.getInstance("SHA-256").digest(firstCertBytes).toHex()
            verifiedSigners += certSha256
            signerCount++
        }

        if (signerCount == 0) return if (isV3) SchemeResult.NoMatchingSigner else SchemeResult.Invalid
        if (contentDigests.isEmpty()) return SchemeResult.Invalid
        if (isV3 && signerCount != 1) return SchemeResult.Invalid

        // Verify whole-file chunked Merkle-tree digests using streaming reads (zero mmap).
        if (!verifyContentDigests(raf, fileLen, layout, contentDigests)) return SchemeResult.Invalid
        return SchemeResult.Verified(verifiedSigners)
    }

    private fun verifyContentDigests(
        raf: RandomAccessFile,
        fileLen: Long,
        layout: ApkSigningLayout,
        expectedDigests: Map<Int, ByteArray>,
    ): Boolean {
        val s1Len = layout.sigBlockStart
        val s3Len = layout.eocdOffset - layout.cdOffset
        val s4Len = fileLen - layout.eocdOffset
        if (s1Len < 0 || s3Len < 0 || s4Len < ZIP_EOCD_MIN_SIZE || s4Len > (ZIP_EOCD_MIN_SIZE + ZIP_MAX_COMMENT).toLong()) {
            return false
        }

        val totalChunksLong = chunkCount(s1Len) + chunkCount(s3Len) + chunkCount(s4Len)
        if (totalChunksLong <= 0 || totalChunksLong > Int.MAX_VALUE) return false
        val totalChunks = totalChunksLong.toInt()

        // Read EOCD section and patch central directory offset to sigBlockStart per v2/v3 spec.
        val eocdPatched = ByteArray(s4Len.toInt())
        raf.seek(layout.eocdOffset)
        raf.readFully(eocdPatched)
        ByteBuffer.wrap(eocdPatched).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(ZIP_EOCD_CD_OFFSET_OFFSET, layout.sigBlockStart.toInt())

        val buffer = ByteArray(CHUNK_SIZE)
        val chunkHeader = ByteArray(5)
        chunkHeader[0] = 0xa5.toByte()

        for ((digestAlg, expected) in expectedDigests) {
            val jcaAlg = when (digestAlg) {
                DIGEST_CHUNKED_SHA256 -> "SHA-256"
                DIGEST_CHUNKED_SHA512 -> "SHA-512"
                else -> return false
            }
            val topMd = MessageDigest.getInstance(jcaAlg)
            val topHeader = ByteArray(5)
            topHeader[0] = 0x5a.toByte()
            putIntLe(topHeader, 1, totalChunks)
            topMd.update(topHeader)

            val chunkMd = MessageDigest.getInstance(jcaAlg)

            fun hashFileSection(start: Long, length: Long) {
                var offset = start
                var remaining = length
                while (remaining > 0) {
                    val len = minOf(remaining, CHUNK_SIZE.toLong()).toInt()
                    raf.seek(offset)
                    raf.readFully(buffer, 0, len)
                    chunkMd.reset()
                    putIntLe(chunkHeader, 1, len)
                    chunkMd.update(chunkHeader)
                    chunkMd.update(buffer, 0, len)
                    topMd.update(chunkMd.digest())
                    offset += len
                    remaining -= len
                }
            }

            hashFileSection(0L, s1Len)
            hashFileSection(layout.cdOffset, s3Len)

            // Hash patched EOCD section (always <= ~65 KiB, single chunk)
            var ePos = 0
            while (ePos < eocdPatched.size) {
                val len = minOf(eocdPatched.size - ePos, CHUNK_SIZE)
                chunkMd.reset()
                putIntLe(chunkHeader, 1, len)
                chunkMd.update(chunkHeader)
                chunkMd.update(eocdPatched, ePos, len)
                topMd.update(chunkMd.digest())
                ePos += len
            }

            if (!MessageDigest.isEqual(topMd.digest(), expected)) return false
        }
        return true
    }

    private fun chunkCount(length: Long): Long = if (length == 0L) 0L else (length + CHUNK_SIZE - 1L) / CHUNK_SIZE

    private fun putIntLe(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xff).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xff).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xff).toByte()
        dst[offset + 3] = ((value ushr 24) and 0xff).toByte()
    }

    private fun readLengthPrefixedSlice(src: ByteBuffer): ByteBuffer? {
        if (src.remaining() < 4) return null
        val len = src.getInt()
        if (len < 0 || len > src.remaining()) return null
        val oldLimit = src.limit()
        val end = src.position() + len
        src.limit(end)
        val slice = src.slice().order(ByteOrder.LITTLE_ENDIAN)
        src.position(end)
        src.limit(oldLimit)
        return slice
    }

    private fun readLengthPrefixedBytes(src: ByteBuffer): ByteArray? {
        if (src.remaining() < 4) return null
        val len = src.getInt()
        if (len < 0 || len > src.remaining()) return null
        val bytes = ByteArray(len)
        src.get(bytes)
        return bytes
    }

    private val HEX = "0123456789abcdef".toCharArray()

    private fun ByteArray.toHex(): String {
        val out = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xff
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0f]
        }
        return String(out)
    }
}
