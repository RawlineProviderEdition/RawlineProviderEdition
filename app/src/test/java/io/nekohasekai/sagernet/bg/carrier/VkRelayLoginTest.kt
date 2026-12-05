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
    @Test fun tokenWindowOpensOnlyAfterAVkSession() {
        // Client 6287487 refuses a sign-in that starts in its OAuth window («Unknown method passed»).
        val first = java.net.URI(VkRelayLogin.oauthFirstUrl())
        assertFalse(first.host.startsWith("oauth.vk."))
        assertFalse(first.toString().contains("authorize"))
        val session = listOf("remixlang=0; remixsid=abcdef0123456789")
        assertFalse(VkRelayLogin.readyForOAuth("https://m.vk.ru/", listOf("remixlang=0")))
        assertFalse(VkRelayLogin.readyForOAuth("https://id.vk.ru/authorize?x=1", session))
        assertFalse(VkRelayLogin.readyForOAuth("https://oauth.vk.ru/authorize?client_id=6287487", session))
        assertFalse(VkRelayLogin.readyForOAuth("https://vk.ru.evil.example/", session))
        assertTrue(VkRelayLogin.readyForOAuth("https://m.vk.ru/feed", session))
    }
    @Test fun authorizeUrlHasNoRevoke() {
        // revoke=1 shows VK ID's «Продолжить как …», which ends on oauth.vk.ru with HTTP 405.
        val uri = java.net.URI(VkRelayAccount.authorizeUrl("s"))
        assertEquals("oauth.vk.ru", uri.host)
        assertFalse(uri.query.contains("revoke"))
    }
}
