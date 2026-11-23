package app.rawline.mobile.outbound.link

/**
 * Strips client-specific `?serverDescription=<base64>` (and `&serverDescription=...` / percent-encoded variants)
 * appended to server remarks by multi-client subscription panels.
 */
object OutboundNameSanitizer {

    private val RAW_PARAM = Regex("""(?i)([?&])serverdescription=[^&]*""")
    private val ENCODED_PARAM = Regex("""(?i)(%3f|%26)serverdescription(?:%3d|=)(?:(?!%26|&).)*""")
    private val ENCODED_Q_AMP = Regex("""(?i)%3f(?:%26|&)""")
    private val TRAILING_ENCODED_Q = Regex("""(?i)%3f$""")

    @JvmStatic
    fun sanitize(name: String): String {
        if (name.isEmpty()) return name
        if (!name.contains("serverdescription", ignoreCase = true)) return name

        var result = RAW_PARAM.replace(name) { match ->
            if (match.groupValues[1] == "?") "?" else ""
        }
        result = result.replace("?&", "?").removeSuffix("?")

        result = ENCODED_PARAM.replace(result) { match ->
            if (match.groupValues[1].equals("%3f", ignoreCase = true)) "%3F" else ""
        }
        result = ENCODED_Q_AMP.replace(result, "%3F")
        result = TRAILING_ENCODED_Q.replace(result, "")

        return result.trimEnd()
    }
}
