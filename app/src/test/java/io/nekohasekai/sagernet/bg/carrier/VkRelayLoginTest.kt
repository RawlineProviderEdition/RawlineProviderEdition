package app.rawline.mobile.bg.carrier

import org.junit.Assert.*
import org.junit.Test

class VkRelayLoginTest {
    @Test fun cookieDoesNotInterruptTheVkIdLoginFlow() {
        assertTrue(VkRelayLogin.awaitingLogin("https://id.vk.ru/authorize"))
        assertTrue(VkRelayLogin.awaitingLogin("https://id.vk.com/auth"))
        assertFalse(VkRelayLogin.awaitingLogin("https://m.vk.ru/"))
    }
    @Test fun retriesMobileThenDesktopWithMatchingUserAgent() {
        assertEquals("https://m.vk.ru/login",VkRelayLogin.startUrl(0))
        assertEquals("https://m.vk.ru/",VkRelayLogin.startUrl(1))
        assertEquals("https://vk.ru/login",VkRelayLogin.startUrl(2))
        assertEquals("default",VkRelayLogin.userAgent("default",1))
        assertTrue(VkRelayLogin.userAgent("default",2).contains("Windows NT"))
    }
    @Test fun typedNumberCannotBreakOutOfTheScript() {
        assertTrue(VkRelayLogin.carryLogin("+7 000 111 22 33").endsWith("('+7 000 111 22 33')"))
        assertTrue(VkRelayLogin.carryLogin("+7');alert(1);('").endsWith("('+71')"))
    }
    @Test fun authorizeUrlIsTheOAuthWindow() {
        val uri = java.net.URI(VkRelayAccount.authorizeUrl("s"))
        assertEquals("oauth.vk.ru", uri.host)
        assertEquals("https://oauth.vk.ru/blank.html", java.net.URLDecoder.decode(uri.rawQuery.substringAfter("redirect_uri=").substringBefore('&'), "UTF-8"))
        assertTrue(uri.query.contains("display=mobile") && uri.query.contains("client_id=6287487") && uri.query.contains("scope=messages"))
        assertFalse(uri.query.contains("revoke"))
    }
    @Test fun theOldAddressStandsInWhenTheNewOneFails() {
        val first = VkRelayAccount.authorizeUrl("s")
        assertEquals(VkRelayAccount.authorizeUrl("s", "oauth.vk.com"), VkRelayOAuth.nextHost(first))
        assertEquals(null, VkRelayOAuth.nextHost(VkRelayAccount.authorizeUrl("s", "oauth.vk.com")))
        assertEquals(null, VkRelayOAuth.nextHost("https://vk.com/"))
        val asked = mutableListOf<String>()
        assertEquals("token", VkRelayOAuth.firstHost { asked += it; if (it == "oauth.vk.ru") throw java.io.IOException("gone") else "token" })
        assertEquals(listOf("oauth.vk.ru", "oauth.vk.com"), asked)
        asked.clear()
        assertEquals("first", VkRelayOAuth.firstHost { asked += it; "first" })
        assertEquals(listOf("oauth.vk.ru"), asked)
    }
    @Test fun aPageWithoutATokenEndsTheFirstAddress() {
        assertTrue(VkRelayOAuth.failedStatus(405) && VkRelayOAuth.failedStatus(502) && !VkRelayOAuth.failedStatus(200))
        assertTrue(VkRelayOAuth.deadEnd("https://oauth.vk.ru/blank.html", true))
        assertTrue(VkRelayOAuth.deadEnd("https://oauth.vk.ru/blank.html", false))
        assertTrue(VkRelayOAuth.deadEnd("https://id.vk.ru/auth?uuid=1", true))
        assertFalse(VkRelayOAuth.deadEnd("https://id.vk.ru/auth?uuid=1", false))
        assertFalse(VkRelayOAuth.deadEnd("https://oauth.vk.ru/blank.html#error=access_denied&state=s", true))
        assertFalse(VkRelayOAuth.deadEnd("https://example.org/blank.html", true))
    }
}
