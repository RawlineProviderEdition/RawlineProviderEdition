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
    @Test fun authorizeUrlIsTheOAuthVkComWindow() {
        // oauth.vk.ru and revoke=1 show VK ID's «Продолжить как …», which ends with HTTP 405.
        val uri = java.net.URI(VkRelayAccount.authorizeUrl("s"))
        assertEquals("oauth.vk.com", uri.host)
        assertEquals("https://oauth.vk.com/blank.html", java.net.URLDecoder.decode(uri.rawQuery.substringAfter("redirect_uri=").substringBefore('&'), "UTF-8"))
        assertTrue(uri.query.contains("display=mobile") && uri.query.contains("client_id=6287487") && uri.query.contains("scope=messages"))
        assertFalse(uri.query.contains("revoke"))
    }
}
