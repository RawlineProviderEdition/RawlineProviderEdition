package app.rawline.mobile.group

import app.rawline.mobile.outbound.`import`.ProfileImport
import app.rawline.mobile.outbound.types.Mrtt
import org.junit.Assert.*
import org.junit.Test

class InlineSubscriptionsTest {
    private fun link(host: String) = Mrtt.SCHEME + Mrtt.encrypt("connect?v=2&name=Home&host=$host&peer=56800&password=fixture&client=9000&workers=9")
    private val home = link("203.0.113.10")
    private val away = link("203.0.113.11")
    private val sub = Mrtt.encodeSubscription("Fixture", listOf("One" to home, "Two" to away))

    @Test fun aSubscriptionIsFoundUnderItsCaptionAndNamedByItself() {
        assertEquals(listOf(sub), InlineSubscriptions.find("MRTT подписка:\n$sub\n"))
        assertEquals(listOf(sub), InlineSubscriptions.find("`$sub`"))
        assertTrue(InlineSubscriptions.isLink(sub))
        assertEquals("Fixture", InlineSubscriptions.name(sub))
        assertEquals("MRTT", InlineSubscriptions.name(Mrtt.encodeSubscription("", listOf("One" to home))))
        assertNull(InlineSubscriptions.name("mrttsub://broken"))
        // Over 1 MiB nothing is decrypted, as on the desktop.
        assertNull(InlineSubscriptions.name(Mrtt.encodeSubscription("x".repeat(1 shl 20), listOf("One" to home))))
    }

    @Test fun otherLinksStayAPlainImport() {
        assertTrue(InlineSubscriptions.find("$sub\n$home").isEmpty())
        assertTrue(InlineSubscriptions.find(home).isEmpty())
        assertFalse(InlineSubscriptions.isLink("https://example.test/sub"))
        assertEquals("https://example.test/sub", InlineSubscriptions.shown("https://example.test/sub"))
        assertEquals("mrttsub://…", InlineSubscriptions.shown(sub))
    }

    @Test fun theLinkIsItsOwnContent() {
        assertEquals(listOf("One", "Two"), ProfileImport.parse(sub).outbounds.map { it.name })
    }

    @Test fun jsonListsOfLinksImport() {
        assertEquals(2, ProfileImport.parse("""{"links":["$home",{"name":"x","link":"$away"}]}""").outbounds.size)
        assertEquals(2, ProfileImport.parse("""["$home","$away"]""").outbounds.size)
    }
}
