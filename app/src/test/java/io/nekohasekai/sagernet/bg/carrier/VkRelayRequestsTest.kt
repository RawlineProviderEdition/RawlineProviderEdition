package app.rawline.mobile.bg.carrier

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class VkRelayRequestsTest {
    @Test fun callsStartMatchesOriginalQwdtt() {
        val request=VkRelayRequests.startCall("token+/=value")
        assertEquals("GET",request.method)
        assertEquals("api.vk.ru",request.url.host)
        assertEquals("/method/calls.start",request.url.encodedPath)
        assertEquals("5.199",request.url.queryParameter("v"))
        assertEquals("token+/=value",request.url.queryParameter("access_token"))
        assertNull(request.body)
    }
    @Test fun renewedCookiesReplaceTheStoredOnes() {
        val stored=mapOf("https://vk.ru" to "remixsid=first; gone=1","https://login.vk.ru" to "remixsid=first; p=1; gone=1","https://login.vk.com" to "remixsid=com")
        val url="https://login.vk.ru/?act=web_token".toHttpUrl()
        val after=VkRelayRequests.renewed(stored,url,listOf("remixsid=renewed; Domain=.vk.ru; Path=/; Max-Age=3600; Secure; HttpOnly","p=2; Path=/",
            "gone=DELETED; Domain=.vk.ru; Path=/; Max-Age=0","alien=1; Domain=.example.com; Path=/"))
        assertEquals("remixsid=renewed; p=2",after["https://login.vk.ru"]!!.split("; ").sorted().reversed().joinToString("; "))
        assertEquals("remixsid=renewed",after["https://vk.ru"])
        assertEquals("remixsid=com",after["https://login.vk.com"])
        assertFalse(after.values.any { "alien" in it })
        // A refusal never unlinks the account by itself.
        assertEquals(stored,VkRelayRequests.renewed(stored,url,listOf("remixsid=DELETED; Domain=.vk.ru; Path=/; Max-Age=0")))
        assertEquals(stored,VkRelayRequests.renewed(stored,"https://example.com/".toHttpUrl(),listOf("remixsid=x")))
    }
    @Test fun aRevokedTokenIsToldFromASilentService() {
        assertEquals(true,VkRelayRequests.tokenAccepted("""{"response":[{"id":7}]}"""))
        assertEquals(false,VkRelayRequests.tokenAccepted("""{"error":{"error_code":5}}"""))
        assertNull(VkRelayRequests.tokenAccepted("""{"error":{"error_code":6}}""")); assertNull(VkRelayRequests.tokenAccepted("<html>"))
        assertTrue(VkRelayOAuth.endless(0)); assertFalse(VkRelayOAuth.endless(86_400))
    }
    @Test fun cookieHeaderMergesOriginalDomainsWithoutDuplicateCookies() {
        assertEquals("remixsid=secret; remixlang=0; extra=1",VkRelayRequests.cookieHeader(mapOf(
            "https://vk.com" to "remixsid=secret; remixlang=0",
            "https://m.vk.com" to " remixsid=secret; extra=1",
            "https://evil.example" to "do-not-send=secret"
        )))
    }
}
