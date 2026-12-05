package app.rawline.mobile.bg.carrier

/** qWDTT's three login routes; VK ID's WebView error must advance the route once. */
internal object VkRelayLogin {
    fun awaitingLogin(url: String): Boolean = runCatching {
        val uri=java.net.URI(url)
        uri.host in listOf("id.vk.com","id.vk.ru") &&
            listOf("authorize","login","auth").any { url.contains(it,ignoreCase=true) }
    }.getOrDefault(false)
    fun startUrl(attempt: Int) = when(attempt) {
        0 -> "https://m.vk.ru/login"
        1 -> "https://m.vk.ru/"
        else -> "https://vk.ru/login"
    }
    /**
     * The token window of client 6287487: VK ID refuses a sign-in that begins in the OAuth window («Unknown method passed»),
     * so it signs in on the login routes first and opens the OAuth page only once a session exists (as 1.1.8 and the desktop).
     */
    fun oauthFirstUrl() = startUrl(0)
    /** A VK session (remixsid) exists and the page is no longer VK ID's sign-in form: time for the OAuth page. */
    fun readyForOAuth(url: String,cookies: Collection<String>): Boolean =
        !awaitingLogin(url) && runCatching { java.net.URI(url).host.orEmpty() }.getOrDefault("").let { host ->
            host !in listOf("oauth.vk.ru","oauth.vk.com") && (host=="vk.ru" || host.endsWith(".vk.ru") || host=="vk.com" || host.endsWith(".vk.com"))
        } && cookies.any { value -> value.split(';').any { it.trim().startsWith("remixsid=") && it.substringAfter('=').trim().length >= 8 } }
    fun userAgent(default: String,attempt: Int) = if(attempt < 2) default else
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    val headers = mapOf("Accept-Language" to "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7")
    /** The old mobile site's empty blue header that m.vk shows a WebView above its login form. */
    const val hideHeader = "(function(){if(document.getElementById('rawline-mhead'))return;var s=document.createElement('style');s.id='rawline-mhead';s.textContent='#mhead,.mhead{display:none!important}';(document.head||document.documentElement).appendChild(s)})();"
    val errorWatcher = """
        (function() {
            if(window.__rawline_login_watcher) return;
            window.__rawline_login_watcher=true;
            function check() {
                var t=((document.body && document.body.innerText)||'').toLowerCase();
                if(t.indexOf('unknown method')!==-1) window.RawlineVkLogin.onLoginError();
            }
            setInterval(check,900);
            if(document.documentElement) new MutationObserver(check).observe(document.documentElement,
                {childList:true,subtree:true,characterData:true});
            check();
        })();
    """.trimIndent()
}
