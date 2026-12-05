package app.rawline.mobile.bg.carrier

import java.net.URI
import java.net.URLDecoder

/** Redirects stay on VK; tokens and cookies never reach an external redirect target. */
internal object VkRelayOAuth {
    /**
     * proxy-turn-vk-android 1.4.6: the cached token, then login.vk.*'s web_token (no window), then the OAuth chain over
     * HTTP, and only last the oauth.vk.com window.
     */
    fun obtainToken(cached: String, expires: Long, now: Long, webToken: () -> String?, http: () -> String?, window: () -> String?): String? {
        if(validToken(cached) && expires>now) return cached
        val fromCookies=try { webToken() } catch(_: java.io.IOException) { null }
        if(fromCookies!=null && validToken(fromCookies)) return fromCookies
        val refreshed=try { http() } catch(_: java.io.IOException) { null }
        return refreshed?.takeIf(::validToken) ?: window()?.takeIf(::validToken)
    }
    /** data.access_token of login.vk.*'s act=web_token answer. */
    fun webTokenFrom(body: String): String? = runCatching {
        org.json.JSONObject(body).optJSONObject("data")?.optString("access_token")?.takeIf(::validToken)
    }.getOrNull()
    /** As proxy-turn-vk-android: a calls token is kept 30 min (VK's expires_in when shorter); a rejected one is replaced once. */
    const val TOKEN_LIFETIME_MS = 30 * 60_000L
    /** After a failed web_token the next try waits this long. */
    const val TOKEN_RETRY_MS = 5 * 60_000L
    fun tokenUntil(now: Long, expiresIn: Long): Long = now + if(expiresIn > 0) minOf(expiresIn*1000, TOKEN_LIFETIME_MS) else TOKEN_LIFETIME_MS
    private fun validToken(token: String) = token.isNotBlank() && token.length<=4096 && token.none { it.isWhitespace() || it.isISOControl() }
    fun trustedHttps(uri: URI): Boolean {
        val host = uri.host.orEmpty().lowercase()
        return uri.scheme == "https" && uri.userInfo == null && (uri.port == -1 || uri.port == 443) &&
            (host == "vk.com" || host.endsWith(".vk.com") || host == "vk.ru" || host.endsWith(".vk.ru"))
    }
    fun tokenFields(url: String,state: String): Pair<String,Long>? = runCatching {
        val uri = URI(url)
        if(!trustedHttps(uri) || uri.host !in listOf("oauth.vk.com","oauth.vk.ru") || uri.path != "/blank.html") return null
        val parts = listOfNotNull(uri.rawQuery,uri.rawFragment).flatMap { it.split('&') }.filter(String::isNotEmpty).map { field ->
            URLDecoder.decode(field.substringBefore('='),"UTF-8") to URLDecoder.decode(field.substringAfter('=',""),"UTF-8")
        }
        if(parts.map { it.first }.distinct().size!=parts.size) return null
        val fields=parts.toMap()
        val token = fields["access_token"].orEmpty()
        if(fields["state"] != state || !validToken(token)) return null
        token to (fields["expires_in"]?.toLongOrNull() ?: 0L)
    }.getOrNull()
    fun userId(url: String): String? = Regex("[#?&]user_id=(\\d+)").find(url)?.groupValues?.get(1)
    /** VK keeps the signed-in id in remixmid; "0" means nobody. */
    fun userIdFromCookies(cookies: Collection<String>): String = cookies.asSequence().flatMap { it.split(';') }
        .map { it.trim() }.firstOrNull { it.startsWith("remixmid=") }?.substringAfter('=')?.takeIf { it.isNotBlank() && it != "0" }.orEmpty()
    fun nextAuthorizeUrl(body: String): String? {
        val href = Regex("""location\.href\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.get(1)
        if(href != null) return href.replace("&amp;","&")
        return Regex("""(https://login\.vk\.(?:com|ru)/\?act=grant_access[^"'\s<]+)""")
            .find(body)?.groupValues?.get(1)?.replace("&amp;","&")
    }
}
