package app.rawline.mobile.bg.carrier

import org.junit.Assert.*
import org.junit.Test
import java.net.URI

class VkRelayOAuthTest {
    @Test fun tokenLookupFollowsProxyTurnVkAndroid() {
        val none: () -> String? = { error("Must not be reached") }
        assertEquals("cached",VkRelayOAuth.obtainToken("cached",120_000,0,none,none,none))
        // web_token first: no OAuth chain, no window.
        assertEquals("web",VkRelayOAuth.obtainToken("",0,0,{ "web" },none,none))
        var httpCalls=0;var windows=0
        assertEquals("http-token",VkRelayOAuth.obtainToken("",0,0,{ null },{ httpCalls++;"http-token" },none))
        assertEquals(1,httpCalls)
        assertEquals("window-token",VkRelayOAuth.obtainToken("expired",0,0,{ throw java.io.IOException("offline") },{ throw java.io.IOException("offline") },{ windows++;"window-token" }))
        assertEquals(1,windows)
        assertNull(VkRelayOAuth.obtainToken("",0,0,{ null },{ null },{ null }))
        assertEquals("window-token",VkRelayOAuth.obtainToken("",0,0,{ "bad\ntoken" },{ "bad token" },{ "window-token" }))
    }
    @Test fun webTokenAnswer() {
        assertEquals("vk1.a.token",VkRelayOAuth.webTokenFrom("""{"type":"okay","data":{"access_token":"vk1.a.token","expires":1}}"""))
        assertNull(VkRelayOAuth.webTokenFrom("""{"type":"error","error_info":"not logged in","error_code":1}"""))
        assertNull(VkRelayOAuth.webTokenFrom("""{"data":{"access_token":""}}"""))
        assertNull(VkRelayOAuth.webTokenFrom("""{"data":{"access_token":"two words"}}"""))
        assertNull(VkRelayOAuth.webTokenFrom("<html>"))
    }
    @Test fun webTokenRequestAsVkComSendsIt() {
        val request=VkRelayRequests.webToken("vk.ru","remixsid=abc","UA")
        assertEquals("https://login.vk.ru/?act=web_token",request.url.toString())
        assertEquals("POST",request.method)
        assertEquals("remixsid=abc",request.header("Cookie")); assertEquals("UA",request.header("User-Agent"))
        assertEquals("https://vk.ru",request.header("Origin")); assertEquals("https://vk.ru/",request.header("Referer"))
        val form=request.body as okhttp3.FormBody
        assertEquals(mapOf("version" to "1","app_id" to "6287487","access_token" to ""),(0 until form.size).associate { form.name(it) to form.value(it) })
    }
    @Test fun oauthChainSteps() {
        // A token in Location ends the chain; otherwise location.href, otherwise the grant_access link.
        assertEquals("t" to 0L,VkRelayOAuth.tokenFields("https://oauth.vk.com/blank.html#access_token=t&state=s","s"))
        assertEquals("t" to 0L,VkRelayOAuth.tokenFields("https://oauth.vk.ru/blank.html#access_token=t&state=s","s"))
        assertNull(VkRelayOAuth.tokenFields("https://oauth.vk.com/authorize?client_id=6287487","s"))
        assertEquals("https://oauth.vk.com/blank.html#access_token=t&state=s",VkRelayOAuth.nextAuthorizeUrl("<script>location.href = 'https://oauth.vk.com/blank.html#access_token=t&state=s';</script>"))
        assertEquals("https://login.vk.com/?act=grant_access&client_id=6287487&hash=h",VkRelayOAuth.nextAuthorizeUrl("<form action=\"https://login.vk.com/?act=grant_access&amp;client_id=6287487&amp;hash=h\">"))
        assertNull(VkRelayOAuth.nextAuthorizeUrl("<html>nothing</html>"))
    }
    @Test fun queryCallbacksStillRequireTheMatchingStateAndAnUnambiguousToken() {
        assertEquals("query-token" to 60L,VkRelayOAuth.tokenFields("https://oauth.vk.com/blank.html?access_token=query-token&expires_in=60&state=expected","expected"))
        assertNull(VkRelayOAuth.tokenFields("https://oauth.vk.com/blank.html?state=wrong#access_token=token&state=expected","expected"))
        assertNull(VkRelayOAuth.tokenFields("https://oauth.vk.com/blank.html#access_token=bad%0Atoken&state=expected","expected"))
        assertNull(VkRelayOAuth.tokenFields("https://oauth.vk.com/blank.html#access_token=bad%00token&state=expected","expected"))
    }

    @Test fun acceptsOnlyMatchingVkCallback() {
        assertEquals("test-token" to 3600L,VkRelayOAuth.tokenFields("https://oauth.vk.com/blank.html#access_token=test-token&expires_in=3600&state=expected","expected"))
        assertNull(VkRelayOAuth.tokenFields("https://oauth.vk.com/blank.html#access_token=test-token&state=wrong","expected"))
        assertNull(VkRelayOAuth.tokenFields("https://example.com/blank.html#access_token=test-token&state=expected","expected"))
    }
    @Test fun rejectsLookalikesAndInsecureRedirects() {
        assertTrue(VkRelayOAuth.trustedHttps(URI("https://login.vk.com/?act=grant_access")))
        for(url in listOf("http://vk.com/","https://vk.com.example.com/","https://vk.com@evil.test/","https://vk.com:8443/")) {
            assertFalse(VkRelayOAuth.trustedHttps(URI(url)))
        }
    }
    @Test fun extractsHtmlAuthorizationRedirect() {
        assertEquals("https://login.vk.com/?act=grant_access&x=1",VkRelayOAuth.nextAuthorizeUrl("<a href=\"https://login.vk.com/?act=grant_access&amp;x=1\">"))
    }
    @Test fun aCallsTokenServesConnectsAndPingsForThirtyMinutes() {
        val minute=60_000L
        // As proxy-turn-vk-android: 30 min, or VK's expires_in when shorter.
        assertEquals(30*minute,VkRelayOAuth.tokenUntil(0,0))
        assertEquals(30*minute,VkRelayOAuth.tokenUntil(0,86400))
        assertEquals(10*minute,VkRelayOAuth.tokenUntil(0,600))
        assertEquals(5*minute,VkRelayOAuth.TOKEN_RETRY_MS)
        val until=VkRelayOAuth.tokenUntil(0,0)
        val none: () -> String? = { error("No new token while the cached one is valid") }
        for(now in listOf(0L,minute,29*minute)) assertEquals("t",VkRelayOAuth.obtainToken("t",until,now,none,none,none))
        assertEquals("new",VkRelayOAuth.obtainToken("t",until,30*minute,{ "new" },none,none))
    }
}
