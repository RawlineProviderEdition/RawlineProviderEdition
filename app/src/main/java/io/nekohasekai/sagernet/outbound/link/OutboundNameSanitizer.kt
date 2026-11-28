package app.rawline.mobile.outbound.link

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * Parses and strips client-specific `?serverDescription=<base64>` (and `&serverDescription=...` / percent-encoded
 * variants) attached to server remarks or URL queries by Happ / Incy / multi-client subscription panels.
 */
object OutboundNameSanitizer {

    const val MAX_SERVER_DESCRIPTION_LENGTH = 200

    private val RAW_PARAM = Regex("""(?i)([?&])serverdescription=([^&]*)""")
    private val ENCODED_PARAM = Regex("""(?i)(%3f|%26)serverdescription(?:%3d|=)((?:(?!%26|&).)*)""")
    private val ENCODED_Q_AMP = Regex("""(?i)%3f(?:%26|&)""")
    private val TRAILING_ENCODED_Q = Regex("""(?i)%3f$""")
    private val WHITESPACE_RUN = Regex("""\s+""")

    data class ExtractedName(
        val name: String,
        val serverDescription: String,
    )

    @JvmStatic
    fun extract(name: String): ExtractedName {
        if (name.isEmpty()) return ExtractedName(name, "")
        if (!name.contains("serverdescription", ignoreCase = true)) return ExtractedName(name, "")

        var description = ""
        var result = RAW_PARAM.replace(name) { match ->
            if (description.isEmpty()) {
                description = decodeServerDescription(match.groupValues[2])
            }
            if (match.groupValues[1] == "?") "?" else ""
        }
        result = result.replace("?&", "?").removeSuffix("?")

        result = ENCODED_PARAM.replace(result) { match ->
            if (description.isEmpty()) {
                description = decodeServerDescription(match.groupValues[2])
            }
            if (match.groupValues[1].equals("%3f", ignoreCase = true)) "%3F" else ""
        }
        result = ENCODED_Q_AMP.replace(result, "%3F")
        result = TRAILING_ENCODED_Q.replace(result, "")

        return ExtractedName(result.trimEnd(), description)
    }

    @JvmStatic
    fun sanitize(name: String): String = extract(name).name

    /**
     * Decodes a Happ / Incy `serverDescription` value (Base64-encoded UTF-8, standard or URL-safe, padded or
     * unpadded, optionally percent-encoded). Returns empty string if malformed or non-UTF-8.
     */
    @JvmStatic
    fun decodeServerDescription(rawValue: String): String {
        var candidate = rawValue.trim()
        if (candidate.isEmpty()) return ""
        repeat(2) {
            if (!candidate.contains('%')) return@repeat
            val decoded = LinkCodec.decodeFully(candidate).trim()
            if (decoded == candidate) return@repeat
            candidate = decoded
        }
        if (candidate.isEmpty()) return ""

        val compact = buildString(candidate.length) {
            for (c in candidate) {
                when (c) {
                    '\r', '\n', '\t' -> continue
                    // Form encoders sometimes turn Base64 '+' into space.
                    ' ' -> append('+')
                    '-' -> append('+')
                    '_' -> append('/')
                    else -> append(c)
                }
            }
        }
        val unpadded = compact.trimEnd('=')
        if (unpadded.isEmpty() || unpadded.length % 4 == 1) return ""
        for (c in unpadded) {
            val ok = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/'
            if (!ok) return ""
        }
        val padded = when (unpadded.length % 4) {
            2 -> "$unpadded=="
            3 -> "$unpadded="
            else -> unpadded
        }
        val bytes = Base64Strict.decode(padded, urlSafe = false) ?: return ""
        if (bytes.isEmpty()) return ""
        val decodedText = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            return ""
        }
        return sanitizeDescription(decodedText)
    }

    /** Normalizes control characters and whitespace and enforces a safe display length cap. */
    @JvmStatic
    fun sanitizeDescription(text: String): String {
        if (text.isBlank()) return ""
        val cleaned = buildString(text.length) {
            for (c in text) {
                if (c < ' ' || c == '\u007F') append(' ') else append(c)
            }
        }
        val collapsed = WHITESPACE_RUN.replace(cleaned, " ").trim()
        if (collapsed.isEmpty()) return ""
        return if (collapsed.length > MAX_SERVER_DESCRIPTION_LENGTH) {
            collapsed.substring(0, MAX_SERVER_DESCRIPTION_LENGTH).trimEnd()
        } else {
            collapsed
        }
    }
}
