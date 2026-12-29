package app.rawline.mobile.bg.carrier

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

/** qWDTT's request format, independently testable without an Android account. */
internal object VkRelayRequests {
    val cookieDomains=listOf("https://vk.com","https://vk.ru","https://m.vk.com","https://m.vk.ru",
        "https://login.vk.com","https://login.vk.ru","https://oauth.vk.com","https://oauth.vk.ru","https://id.vk.com","https://id.vk.ru")
    fun cookieHeader(cookies: Map<String,String>) = cookieDomains.flatMap { host ->
        cookies[host].orEmpty().split(';').map { it.trim() }.filter { it.isNotEmpty() }
    }.distinct().joinToString("; ")
    /**
     * The stored cookies after an answer from [url], as a browser keeps them: VK renews the session in its answers, and
     * the old values stop working sooner or later. remixsid is never dropped here, so a refusal cannot unlink the account.
     */
    fun renewed(stored: Map<String,String>,url: okhttp3.HttpUrl,setCookies: List<String>): Map<String,String> {
        if(!VkRelayOAuth.trustedHttps(url.toUri())) return stored
        val result=LinkedHashMap(stored)
        // Not okhttp3.Cookie: its domain check needs an app context, which :bg does not give it.
        for(cookie in setCookies.flatMap { runCatching { java.net.HttpCookie.parse("Set-Cookie: $it") }.getOrDefault(emptyList()) }) {
            // A path other than the root serves other pages than the ones asked here.
            if((cookie.path ?: "/")!="/") continue
            val named=cookie.domain?.trimStart('.')?.lowercase().orEmpty()
            if(named.isNotEmpty() && (named !in listOf("vk.com","vk.ru") && !named.endsWith(".vk.com") && !named.endsWith(".vk.ru") ||
                url.host!=named && !url.host.endsWith(".$named"))) continue
            val over=cookie.maxAge==0L
            val value=cookie.value.orEmpty()
            if(cookie.name=="remixsid" && (over || value.isEmpty() || value.equals("DELETED",true))) continue
            for(address in cookieDomains) {
                val host=address.substringAfter("://")
                if(if(named.isEmpty()) host!=url.host else host!=named && !host.endsWith(".$named")) continue
                val kept=result[address].orEmpty().split(';').map { it.trim() }.filter { it.isNotEmpty() && it.substringBefore('=')!=cookie.name }
                val next=if(over) kept else kept+"${cookie.name}=$value"
                if(next.isEmpty()) result.remove(address) else result[address]=next.joinToString("; ")
            }
        }
        return result
    }
    /** Whether VK still takes a token: null when it did not say. */
    fun tokenAccepted(body: String): Boolean? = runCatching {
        val json=org.json.JSONObject(body)
        if(json.has("response")) true else if(json.getJSONObject("error").getInt("error_code") in listOf(5,27,28)) false else null
    }.getOrNull()
    /** The token vk.com's own web page takes: login.<domain>/?act=web_token with the session of login.<domain>. */
    fun webToken(domain: String,cookies: String,userAgent: String): Request = Request.Builder().url("https://login.$domain/?act=web_token")
        .header("Cookie",cookies).header("User-Agent",userAgent)
        .header("Origin","https://$domain").header("Referer","https://$domain/")
        .post(okhttp3.FormBody.Builder().add("version","1").add("app_id","6287487").add("access_token","").build()).build()
    fun finishCall(token: String,callId: String): Request = Request.Builder().url(
        "https://api.vk.ru/method/calls.forceFinish".toHttpUrl().newBuilder()
            .addQueryParameter("access_token",token).addQueryParameter("v","5.199")
            .addQueryParameter("call_id",callId).build()
    ).get().build()
    fun startCall(token: String): Request = Request.Builder().url(
        "https://api.vk.ru/method/calls.start".toHttpUrl().newBuilder()
            .addQueryParameter("access_token",token).addQueryParameter("v","5.199").build()
    ).get().build()
}
