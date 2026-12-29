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
    fun userAgent(default: String,attempt: Int) = if(attempt < 2) default else
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    val headers = mapOf("Accept-Language" to "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7")
    /** The old mobile site's empty blue header that m.vk shows a WebView above its login form. */
    const val hideHeader = "(function(){if(document.getElementById('rawline-mhead'))return;var s=document.createElement('style');s.id='rawline-mhead';s.textContent='#mhead,.mhead{display:none!important}';(document.head||document.documentElement).appendChild(s)})();"
    /** m.vk opens VK ID without the number when its token request fails: remembers what was typed and fills the empty field once. */
    fun carryLogin(typed: String) = """(function(typed){var f=document.querySelector('input[name="login"]');if(!f)return '';var d=f.value.replace(/\D/g,'');if(!/^id\.vk\.(ru|com)$/.test(location.hostname))return d.length>=10?f.value:'';var want=typed.replace(/\D/g,'');if(window.__rawlineLogin||want.length<10||d.length>3||want.indexOf(d)!==0||/[^+\d\s]/.test(f.value))return '';window.__rawlineLogin=true;Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(f,typed);f.dispatchEvent(new Event('input',{bubbles:true}));return '';})""" + "('" + typed.filter { it.isDigit() || it == '+' || it == ' ' } + "')"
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
