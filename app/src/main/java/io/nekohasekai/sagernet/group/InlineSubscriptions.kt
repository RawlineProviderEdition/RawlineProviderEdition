package app.rawline.mobile.group

import app.rawline.mobile.outbound.types.Mrtt
import app.rawline.mobile.route.UrlText

/**
 * A link that carries its servers in itself (mrttsub://, rawline://add/) can be a subscription's address: an update reads
 * the link again, without the network.
 */
object InlineSubscriptions {
    private val MRTT = Regex("""(?i)(?<![\w.+-])mrttsub://[A-Za-z0-9_+/=-]+""")

    fun isLink(url: String): Boolean = url.trim().let { text ->
        text.none(Char::isWhitespace) && (text.startsWith(Mrtt.SUBSCRIPTION_SCHEME, ignoreCase = true) || UrlText.isAddLink(text))
    }

    /** The mrttsub:// links of a pasted text, with or without words around them; empty when it also holds other links. */
    fun find(text: String): List<String> {
        val links = MRTT.findAll(text).map { it.value }.distinct().toList()
        return if (links.isEmpty() || MRTT.replace(text, "").contains("://")) emptyList() else links
    }

    /** The name written in an mrttsub:// link ("MRTT" when it has none), null when the link is damaged. */
    fun name(link: String): String? = if (Mrtt.decodeSubscription(link) == null) null
        else Mrtt.subscriptionName(link).trim().take(100).ifEmpty { "MRTT" }

    /** The address as lists show it: an inline link is long and holds passwords, so only its kind. */
    fun shown(url: String): String = if (isLink(url)) url.trim().substringBefore("://").lowercase() + "://…" else url
}
