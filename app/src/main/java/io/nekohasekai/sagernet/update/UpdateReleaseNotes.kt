package app.rawline.mobile.update

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import org.json.JSONObject

/** Verification metadata travels in the GitHub release body, without a downloadable sidecar. */
object UpdateReleaseNotes {
    const val START = "<!-- rawline-update\n"
    const val END = "\n-->"
    private const val MAX_LENGTH = 256 * 1024
    private val HTML_COMMENT = Regex("<!--[\\s\\S]*?-->")
    private val HEADING = Regex("^\\s*(#{1,4})\\s+(.+?)\\s*$")
    private val BULLET = Regex("^\\s*(?:[-*•]|\\d+\\.)\\s+(.+?)\\s*$")
    private val HR = Regex("^\\s*[-*_]{3,}\\s*$")
    private val MD_LINK = Regex("\\[([^\\]]+)]\\([^)]+\\)")
    private val MD_BOLD = Regex("\\*\\*([^*]+)\\*\\*")
    private val MD_CODE = Regex("`([^`]+)`")

    fun containsMetadata(body: String) = body.replace("\r\n", "\n").contains(START)

    fun metadata(releaseBody: String): JSONObject? {
        val body = releaseBody.replace("\r\n", "\n")
        val start = body.indexOf(START)
        if (start < 0) return null
        require(body.indexOf(START, start + START.length) < 0) { "Duplicate update metadata" }
        val content = start + START.length
        val end = body.indexOf(END, content)
        require(end >= content && end - content <= MAX_LENGTH) { "Invalid update metadata" }
        return JSONObject(body.substring(content, end))
    }

    fun visible(releaseBody: String): String {
        val body = releaseBody.replace("\r\n", "\n")
        val start = body.indexOf(START)
        if (start < 0) return body.trim()
        val end = body.indexOf(END, start + START.length)
        return (body.substring(0, start) + if (end < 0) "" else body.substring(end + END.length)).trim()
    }

    /** Extracts the "Что нового..." section and formats bullet items cleanly without raw Markdown syntax. */
    fun formatted(releaseBody: String, versionName: String): CharSequence {
        val clean = visible(releaseBody).replace(HTML_COMMENT, "")
        val lines = clean.split('\n')

        fun isWhatsNew(title: String): Boolean {
            val low = title.lowercase()
            return "что нового" in low || "what's new" in low || "whats new" in low ||
                "изменени" in low || "changelog" in low
        }
        fun isStop(title: String): Boolean {
            val low = title.lowercase()
            return "sha256" in low || "checksum" in low || "контрольн" in low ||
                "установк" in low || "скачать" in low || "download" in low
        }

        var sectionTitle = ""
        val items = mutableListOf<String>()
        var startIdx = -1
        var startLevel = 0

        for (i in lines.indices) {
            val m = HEADING.matchEntire(lines[i]) ?: continue
            if (isWhatsNew(m.groupValues[2])) {
                startIdx = i + 1
                startLevel = m.groupValues[1].length
                sectionTitle = m.groupValues[2].trim()
                break
            }
        }

        if (startIdx >= 0) {
            for (i in startIdx until lines.size) {
                val line = lines[i]
                if (HR.matches(line)) break
                val hm = HEADING.matchEntire(line)
                if (hm != null) {
                    if (hm.groupValues[1].length <= startLevel || isStop(hm.groupValues[2])) break
                    continue
                }
                val bm = BULLET.matchEntire(line)
                if (bm != null) items += bm.groupValues[1].trim()
            }
        }

        if (items.isEmpty()) {
            for (line in lines) {
                val hm = HEADING.matchEntire(line)
                if (hm != null && isStop(hm.groupValues[2])) break
                val bm = BULLET.matchEntire(line)
                if (bm != null) items += bm.groupValues[1].trim()
            }
        }

        if (items.isEmpty()) return ""
        val title = sectionTitle.ifEmpty {
            if (versionName.isNotBlank()) "Что нового в $versionName" else "Что нового"
        }

        val sb = SpannableStringBuilder()
        val titleStart = sb.length
        sb.append(stripInline(title))
        sb.setSpan(StyleSpan(Typeface.BOLD), titleStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        for (item in items.take(25)) {
            sb.append("\n• ")
            appendFormattedInline(sb, item)
        }
        return sb
    }

    private fun stripInline(text: String): String =
        text.replace(MD_LINK, "$1").replace(MD_BOLD, "$1").replace(MD_CODE, "$1").trim()

    private fun appendFormattedInline(sb: SpannableStringBuilder, raw: String) {
        val text = raw.replace(MD_LINK, "$1").replace(MD_CODE, "$1").trim()
        var cursor = 0
        for (m in MD_BOLD.findAll(text)) {
            if (m.range.first > cursor) sb.append(text, cursor, m.range.first)
            val start = sb.length
            sb.append(m.groupValues[1])
            sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            cursor = m.range.last + 1
        }
        if (cursor < text.length) sb.append(text, cursor, text.length)
    }
}
