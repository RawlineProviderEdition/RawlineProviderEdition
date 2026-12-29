package app.rawline.mobile.utils

import android.content.Context
import org.json.JSONObject

/**
 * Relay, deploy and account screens keep their texts in Russian in the code. With another app language they are shown
 * in English from assets/ru_en.json (the desktop client has the same file). A key with {} also covers a filled-in text.
 */
object RuText {
    @Volatile private var dictionary: Dictionary? = null

    class Dictionary(entries: Map<String, String>) {
        private val exact = entries
        private val patterns = entries.filterKeys { "{}" in it && it.any(Char::isLetter) }.map { (key, value) ->
            Regex(key.split("{}").joinToString("(.*?)") { if (it.isEmpty()) "" else Regex.escape(it) }, RegexOption.DOT_MATCHES_ALL) to value
        }

        fun translate(text: String): String {
            exact[text]?.let { return it }
            if (text.none { it in 'А'..'я' || it == 'ё' || it == 'Ё' }) return text
            for ((pattern, value) in patterns) {
                val parts = pattern.matchEntire(text)?.groupValues?.drop(1) ?: continue
                val pieces = value.split("{}")
                return buildString {
                    pieces.forEachIndexed { index, piece ->
                        append(piece)
                        if (index < pieces.lastIndex) append(parts.getOrNull(index)?.let(::translate).orEmpty())
                    }
                }
            }
            return text
        }
    }

    /** Call with an activity's context: it carries the in-app language. */
    fun refresh(context: Context) {
        val language = context.resources.configuration.locales[0].language
        if (language == "ru" || language == "be") dictionary = null
        else if (dictionary == null) dictionary = runCatching {
            val json = JSONObject(context.assets.open("ru_en.json").bufferedReader().use { it.readText() })
            Dictionary(json.keys().asSequence().associateWith { json.getString(it) })
        }.getOrNull()
    }

    fun translate(text: String): String = dictionary?.translate(text) ?: text
}

fun ru(text: String): String = RuText.translate(text)

/** The Russian texts a layout file holds itself. */
fun android.view.View.translateTexts() {
    contentDescription?.let { contentDescription = ru(it.toString()) }
    if (this is android.widget.TextView && this !is android.widget.EditText) text = ru(text.toString())
    if (this is android.view.ViewGroup) for (i in 0 until childCount) getChildAt(i).translateTexts()
}
