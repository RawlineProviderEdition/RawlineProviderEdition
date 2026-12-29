package app.rawline.mobile.ui

import app.rawline.mobile.utils.ru

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.*
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.preference.*
import app.rawline.mobile.R
import app.rawline.mobile.bg.carrier.VkRelayAccount
import app.rawline.mobile.bg.carrier.VkRelayLogin
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*

class VkRelayActivity : ThemedActivity() {
    private var web: WebView? = null
    @SuppressLint("SetJavaScriptEnabled") override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(MobilePalette.screen) }
        val toolbar = Toolbar(this).apply {
            title = if(intent.getBooleanExtra("login",false)) ru("Вход VK") else ru("Деплой протоколов"); setTitleTextColor(MobilePalette.text)
            setNavigationIcon(R.drawable.baseline_arrow_back_24); setNavigationOnClickListener { finish() }
        }
        val content = FrameLayout(this).apply { id = android.R.id.content + 2 }
        root.addView(toolbar); root.addView(content,LinearLayout.LayoutParams(-1,0,1f)); setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view,insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()); view.setPadding(bars.left,bars.top,bars.right,bars.bottom); insets
        }
        if(intent.getBooleanExtra("login",false)) {
            val slot = intent.getStringExtra("slot")?.takeIf { it in app.rawline.mobile.bg.carrier.AccountLab.vkSlots() } ?: "account"
            val cookieDomains = listOf("vk.com","vk.ru","m.vk.com","m.vk.ru","login.vk.com","login.vk.ru","oauth.vk.com","oauth.vk.ru","id.vk.com","id.vk.ru")
            fun cookies(): Map<String,String> = cookieDomains.associate { host -> "https://$host" to CookieManager.getInstance().getCookie("https://$host").orEmpty() }
            var loginAttempt = 0
            var completedLogin = false
            var lastRetry = -1
            var retryingLogin = false
            fun applySettings(view: WebView) {
                view.settings.apply {
                    javaScriptEnabled = true;domStorageEnabled = true;databaseEnabled = true
                    mediaPlaybackRequiresUserGesture = false;loadWithOverviewMode = true;useWideViewPort = true
                    cacheMode = WebSettings.LOAD_DEFAULT;javaScriptCanOpenWindowsAutomatically = true
                    setSupportMultipleWindows(true)
                    userAgentString = VkRelayLogin.userAgent(WebSettings.getDefaultUserAgent(this@VkRelayActivity),loginAttempt)
                }
                CookieManager.getInstance().setAcceptThirdPartyCookies(view,true)
            }
            fun retryLogin() {
                val view = web ?: return
                if(completedLogin || retryingLogin || lastRetry == loginAttempt) return
                lastRetry = loginAttempt
                if(loginAttempt >= 2) {
                    MobileAlertDialogBuilder(this).setTitle(ru("Вход VK"))
                        .setMessage(ru("VK отклонил все три варианта входа. Попробуйте привязать аккаунт позже."))
                        .setPositiveButton(android.R.string.ok,null).show()
                    return
                }
                retryingLogin=true;loginAttempt++
                val manager=CookieManager.getInstance()
                manager.removeAllCookies {
                    if(isFinishing || isDestroyed) return@removeAllCookies
                    manager.flush();applySettings(view)
                    view.loadUrl(VkRelayLogin.startUrl(loginAttempt),VkRelayLogin.headers)
                }
            }
            web = WebView(this).apply {
                settings.javaScriptEnabled = true; settings.domStorageEnabled = true
                settings.allowFileAccess = false; settings.allowContentAccess = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                CookieManager.getInstance().setAcceptCookie(true)
                applySettings(this)
                addJavascriptInterface(object {
                    @JavascriptInterface fun onLoginError() {
                        runOnUiThread {
                            val current=web?.url
                            if(current != null && runCatching { app.rawline.mobile.bg.carrier.VkRelayOAuth.trustedHttps(java.net.URI(current)) }.getOrDefault(false))
                                retryLogin()
                        }
                    }
                },"RawlineVkLogin")
                webChromeClient = object : WebChromeClient() {
                    override fun onJsAlert(view: WebView?,url: String?,message: String?,result: JsResult?): Boolean {
                        if(message.orEmpty().contains("Unknown method",ignoreCase=true)) {
                            result?.cancel();retryLogin();return true
                        }
                        return false
                    }
                    override fun onCreateWindow(view: WebView,isDialog: Boolean,isUserGesture: Boolean,resultMsg: android.os.Message): Boolean {
                        val popup=WebView(this@VkRelayActivity)
                        popup.webViewClient=object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(child: WebView,request: WebResourceRequest): Boolean {
                                val target=request.url.toString()
                                if(runCatching { app.rawline.mobile.bg.carrier.VkRelayOAuth.trustedHttps(java.net.URI(target)) }.getOrDefault(false))
                                    view.loadUrl(target,VkRelayLogin.headers)
                                child.destroy();return true
                            }
                        }
                        (resultMsg.obj as WebView.WebViewTransport).webView=popup;resultMsg.sendToTarget()
                        return true
                    }
                }
                webViewClient = object : WebViewClient() {
                    // onPageFinished waits for every resource, so VK's empty header would stay on screen until then.
                    override fun onPageCommitVisible(view: WebView,url: String?) {
                        if(url != null && runCatching { app.rawline.mobile.bg.carrier.VkRelayOAuth.trustedHttps(java.net.URI(url)) }.getOrDefault(false))
                            view.evaluateJavascript(VkRelayLogin.hideHeader,null)
                    }
                    override fun onPageFinished(view: WebView,url: String?) {
                        retryingLogin=false
                        if(url != null && runCatching { app.rawline.mobile.bg.carrier.VkRelayOAuth.trustedHttps(java.net.URI(url)) }.getOrDefault(false))
                        { view.evaluateJavascript(VkRelayLogin.errorWatcher,null);view.evaluateJavascript(VkRelayLogin.hideHeader,null) }
                        if(!completedLogin && url != null && runCatching { app.rawline.mobile.bg.carrier.VkRelayOAuth.trustedHttps(java.net.URI(url)) }.getOrDefault(false) && !VkRelayLogin.awaitingLogin(url.orEmpty()) && cookies().values.any { value -> value.split(';').any { it.trim().startsWith("remixsid=") && it.substringAfter('=').trim().length >= 8 } }) {
                            completedLogin=true
                            CookieManager.getInstance().flush()
                            val sessionCookies=cookies()
                            val userAgent=view.settings.userAgentString
                            lifecycleScope.launch {
                                val result=withContext(Dispatchers.IO) { runCatching { app.rawline.mobile.bg.carrier.AccountLab.vk(slot).verifyAndLink(sessionCookies,userAgent) } }
                                if(result.getOrNull() == "") { Toast.makeText(this@VkRelayActivity,ru("Аккаунт VK привязан"),Toast.LENGTH_SHORT).show();finish() }
                                else {
                                    completedLogin=false
                                    Toast.makeText(this@VkRelayActivity,result.getOrNull() ?: ru("VK не подтвердил вход. Проверьте сеть и повторите авторизацию."),Toast.LENGTH_LONG).show()
                                    if (result.isSuccess) finish()
                                }
                            }
                        }
                    }
                    override fun shouldOverrideUrlLoading(view: WebView,request: WebResourceRequest): Boolean {
                        val uri = request.url
                        if(uri.scheme != "https") return true
                        if(uri.host in listOf("oauth.vk.ru","oauth.vk.com") && uri.path == "/blank.html") {
                            return true
                        }
                        val host = uri.host.orEmpty()
                        return !(host == "vk.ru" || host.endsWith(".vk.ru") || host == "vk.com" || host.endsWith(".vk.com"))
                    }
                }
                // Another lab account signs in without the WebView's current VK session; the bound ones keep their own copies.
                if(intent.getBooleanExtra("fresh",false) && state==null) CookieManager.getInstance().removeAllCookies {
                    CookieManager.getInstance().flush()
                    if(!isFinishing && !isDestroyed) web?.loadUrl(VkRelayLogin.startUrl(loginAttempt),VkRelayLogin.headers)
                } else loadUrl(VkRelayLogin.startUrl(loginAttempt),VkRelayLogin.headers)
            }
            content.addView(web,FrameLayout.LayoutParams(-1,-1))
            lifecycleScope.launch {
                var typed=""
                while(isActive) {
                    delay(400)
                    val view=web ?: break
                    if(!runCatching { app.rawline.mobile.bg.carrier.VkRelayOAuth.trustedHttps(java.net.URI(view.url.orEmpty())) }.getOrDefault(false)) continue
                    view.evaluateJavascript(VkRelayLogin.carryLogin(typed)) { value ->
                        value?.trim('"')?.takeIf { it.isNotEmpty() && it != "null" }?.let { typed=it }
                    }
                }
            }
        } else if(state == null) supportFragmentManager.beginTransaction().replace(content.id,Screen()).commit()
    }
    override fun onDestroy() { web?.apply { stopLoading(); (parent as? android.view.ViewGroup)?.removeView(this); destroy() }; web = null; super.onDestroy() }
    class Screen : PreferenceFragmentCompat() {
        override fun onCreateAnimator(transit: Int, enter: Boolean, nextAnim: Int): android.animation.Animator? =
            MobileScreenMotion.create(this, nextAnim)
        override fun onCreatePreferences(state: Bundle?,rootKey: String?) { preferenceScreen = preferenceManager.createPreferenceScreen(requireContext()); build() }
        override fun onViewCreated(view: android.view.View,state: Bundle?) {
            super.onViewCreated(view,state);MobileSettingsStyle.apply(this,view)
        }
        // Back from a protocol's screen: its line shows the new choices.
        override fun onResume() {
            super.onResume()
            for (protocol in app.rawline.mobile.outbound.RelayImportDefaults.protocols)
                findPreference<Preference>("relay_defaults_" + protocol.kind)?.summary = app.rawline.mobile.outbound.RelayImportDefaults.summary(protocol.kind)
        }
        private fun build() {
            preferenceScreen.removeAll()
            // The deploy first, then the modes of new profiles; VK and MAX accounts live in the account lab.
            val deploy = PreferenceCategory(requireContext()).apply { title = ru("Управление серверами") }
            preferenceScreen.addPreference(deploy)
            // Each protocol's own deploy.
            for(kind in listOf("mrtt","qwdtt","csqtt","wdttplus","freeturn","olcrtc")) deploy.addPreference(Preference(requireContext()).apply {
                title = ru("Деплой ") + DeployActivity.title(kind)
                setIcon(R.drawable.ic_mobile_core);widgetLayoutResource=R.layout.qmobile_preference_arrow
                fragment=DeployListFragment::class.java.name
                extras.putString("kind",kind)
                // Outside the settings this screen has its own window: the list opens in it.
                setOnPreferenceClickListener {
                    if(parentFragment is SettingsFragment) false else {
                        parentFragmentManager.beginTransaction().replace((requireView().parent as android.view.View).id,DeployListFragment().apply { arguments=Bundle().apply { putString("kind",kind) } }).addToBackStack(null).commit();true
                    }
                }
            })
            // What each relay protocol's new and imported profiles take where their link names nothing: a screen per protocol.
            val modes = PreferenceCategory(requireContext()).apply {
                title = ru("Режимы по умолчанию")
                summary = ru("Параметры импорта, если ссылка или подписка их не задаёт. Выбор в самом профиле остаётся и после обновления подписки")
            }
            preferenceScreen.addPreference(modes)
            for (protocol in app.rawline.mobile.outbound.RelayImportDefaults.protocols) modes.addPreference(Preference(requireContext()).apply {
                title = protocol.title; key = "relay_defaults_" + protocol.kind; isPersistent = false
                summary = app.rawline.mobile.outbound.RelayImportDefaults.summary(protocol.kind)
                setIcon(R.drawable.ic_mobile_settings);widgetLayoutResource=R.layout.qmobile_preference_arrow
                fragment=RelayImportDefaultsFragment::class.java.name
                extras.putString("kind",protocol.kind)
                setOnPreferenceClickListener {
                    if(parentFragment is SettingsFragment) false else {
                        parentFragmentManager.beginTransaction().replace((requireView().parent as android.view.View).id,RelayImportDefaultsFragment().apply { arguments=Bundle().apply { putString("kind",protocol.kind) } }).addToBackStack(null).commit();true
                    }
                }
            })
        }
    }
}
