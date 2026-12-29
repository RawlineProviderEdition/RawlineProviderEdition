package app.rawline.mobile.bg.carrier

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import app.rawline.mobile.ktx.app
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.outbound.types.Qwdtt
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The first VK account of the account lab; its file and keys are those of the single binding of earlier versions. */
object VkRelayAccount : VkAccountStore("account") {
    const val DEFAULT_SOURCE = "vkRelayDefaultHashSource"
    const val MAX_HASHES = 30
}

/**
 * One VK account of the account lab ("account", "account-2".."account-9"), bound as MRTT binds it on the phone:
 * the VK sign-in, then the OAuth token of client 6287487, and a device of its own for its calls.
 * Credentials stay outside profiles, exports, backups and logs, shared with :bg.
 */
open class VkAccountStore(val slot: String) {
    private val ALIAS = "Rawline.vk.relay"
    private val hashCreationLock = Any()
    private fun storage() = AtomicFile(File(app.noBackupFilesDir,if(slot=="account") "vk-relay-account" else "vk-relay-$slot"))
    private fun key(createIfMissing: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS,null) as? SecretKey)?.let { return it }
        if (!createIfMissing) throw IllegalStateException("VK relay keystore key missing")
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    @Synchronized private fun read(): JSONObject = locked {
        runCatching {
            val bytes = storage().readFully()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,key(createIfMissing = false),GCMParameterSpec(128,bytes.copyOfRange(0,12)))
            JSONObject(String(cipher.doFinal(bytes.copyOfRange(12,bytes.size)),Charsets.UTF_8))
        }.getOrElse { JSONObject() }
    }
    @Synchronized private fun write(json: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE,key(createIfMissing = true)) }
        val bytes = cipher.iv + cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))
        val file = storage(); val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) } catch(error: Exception) { file.failWrite(output); throw error }
    }
    /** The screens and :bg write the same file: one process at a time, however deep the calls nest. */
    private var lockDepth = 0
    private fun <T> locked(action: () -> T): T = synchronized(this) {
        if(lockDepth>0) return@synchronized action()
        java.io.RandomAccessFile(File(app.noBackupFilesDir,"vk-account-$slot.lock"),"rw").use { file ->
            file.channel.lock().use { lockDepth++; try { action() } finally { lockDepth-- } }
        }
    }
    /** VK may renew the session's cookies even in an answer without a token: they are kept, or the next try uses dead ones. */
    private fun keepCookies(session: JSONObject) = locked {
        val stored=read()
        val renewed=session.optJSONObject("cookies")
        if(renewed!=null && stored.optString("bindingId")==session.optString("bindingId") && stored.optJSONObject("cookies")?.toString().let { it!=null && it!=renewed.toString() })
            write(stored.put("cookies",renewed))
    }
    private fun writeCurrent(session: JSONObject) = locked {
        val stored=read()
        // Renewed cookies are still the same binding; an unlinked or newly linked account is another one.
        check(stored.has("cookies")==session.has("cookies") && stored.optString("bindingId")==session.optString("bindingId")) { "Привязка VK была изменена" }
        write(session)
    }
    /** An account is here, even one whose session can no longer be read. */
    fun stored() = storage().baseFile.exists()
    fun linked() = read().optJSONObject("cookies")?.toString()?.contains("remixsid=") == true
    /** The device of this account's own calls (auth.anonymLogin with the call token), kept so VK sees one device. */
    fun deviceId(): String = locked {
        val session=read()
        session.optString("deviceId").ifBlank { java.util.UUID.randomUUID().toString().also { writeCurrent(session.put("deviceId",it)) } }
    }
    fun needsRelink() = read().optString("authClient") != "qwdtt-account-turn"
    fun sessionCookies(): Map<String,String> {
        val cookies=read().optJSONObject("cookies") ?: return emptyMap()
        return cookies.keys().asSequence().associateWith { cookies.optString(it) }
    }
    internal fun exportSnapshot(): JSONObject? = locked {
        val session = read()
        if (!session.has("cookies") && session.optString("token").isBlank() && session.optString("longToken").isBlank()) return@locked null
        JSONObject(session.toString())
    }
    internal fun importSnapshot(
        cookies: Map<String, String>,
        userAgent: String,
        token: String,
        longToken: String,
        expiresSec: Long,
        user: String,
        deviceId: String
    ) = locked {
        val session = JSONObject()
        if (cookies.isNotEmpty()) session.put("cookies", JSONObject(cookies))
        if (userAgent.isNotBlank()) session.put("userAgent", userAgent)
        if (token.isNotBlank()) session.put("token", token)
        if (longToken.isNotBlank()) session.put("longToken", longToken)
        if (expiresSec > 0L) session.put("expiresAt", expiresSec * 1000L)
        if (user.isNotBlank()) session.put("user", user)
        session.put("deviceId", deviceId.ifBlank { java.util.UUID.randomUUID().toString() })
        session.put("authClient", "qwdtt-account-turn")
        session.put("bindingId", java.util.UUID.randomUUID().toString())
        write(session)
    }
    fun sessionUserAgent() = read().optString("userAgent")
    fun linkSession(cookies: Map<String,String>, userAgent: String) = locked {
        require(cookies.values.any { value -> value.split(';').any { it.trim().startsWith("remixsid=") && it.substringAfter('=').isNotBlank() } })
        val previous=read()
        val oldCookies=previous.optJSONObject("cookies")
        val sameSession=oldCookies!=null && cookies.any { (host,value) -> value==oldCookies.optString(host) && value.contains("remixsid=") }
        val session=if(sameSession) previous else JSONObject()
        session.put("cookies",JSONObject(cookies)).put("userAgent",userAgent).put("authClient","qwdtt-account-turn")
            .put("bindingId",java.util.UUID.randomUUID().toString())
        write(session)
    }
    fun userId() = read().optString("user")
    fun displayName() = read().optString("name").ifBlank {
        uiInfo().displayName.takeIf { it.isNotBlank() }?.let { "VK ID: $it" } ?: "VK · №${AccountLab.vkSlots().indexOf(slot)+1}"
    }
    fun loginStatus(): String {
        val session = read()
        return when {
            needsRelink() -> "Требуется повторный вход"
            session.optLong("verifiedAt") == 0L -> "Вход не проверен"
            session.optLong("expires") <= System.currentTimeMillis() -> "Требуется проверка входа"
            else -> "Вход подтверждён"
        }
    }

    /** Validate a proposed session before replacing any stored account. */
    fun verifyAndLink(cookies: Map<String,String>, agent: String): String {
        val previous = read()
        val candidate = JSONObject().put("cookies", JSONObject(cookies)).put("userAgent",agent)
            .put("authClient","qwdtt-account-turn").put("bindingId",java.util.UUID.randomUUID().toString())
        val token = webToken(candidate, false) ?: refreshToken(candidate, false) ?: error("Подтвердите вход в VK")
        val request = Request.Builder().url("https://api.vk.ru/method/users.get")
            .post(FormBody.Builder().add("access_token", token).add("v","5.199").add("fields","photo_100").build()).build()
        val person = client.newCall(request).execute().use {
            check(it.isSuccessful)
            JSONObject(it.body?.string().orEmpty()).getJSONArray("response").getJSONObject(0)
        }
        val id = person.getLong("id").also { check(it > 0) }.toString()
        // While the sign-in is fresh, VK may also give a token without an end date; no matter if not.
        if(!candidate.has("longToken")) runCatching {
            val spare=JSONObject(candidate.toString())
            if(refreshToken(spare,false)!=null && spare.has("longToken") && spare.optString("user").let { it.isBlank() || it==id })
                candidate.put("longToken",spare.getString("longToken")).put("cookies",spare.getJSONObject("cookies"))
        }
        candidate.put("user",id).put("verifiedAt",System.currentTimeMillis())
            .put("name", listOf(person.optString("first_name"),person.optString("last_name")).joinToString(" ").trim())
            .put("avatar",person.optString("photo_100"))
        synchronized(AccountLab) {
            val ids = AccountLab.linkedVk().associateWith { AccountLab.vk(it).uiInfo().displayName }
            AccountLab.checkVkIdentity(slot,id,ids)?.let { return it }
            AccountLab.beforeBinding("vk")
            locked {
                check(previous.toString() == read().toString())
                if (ids[slot] == id && previous.has("deviceId")) candidate.put("deviceId",previous.getString("deviceId"))
                write(candidate)
                webTokenFailedAt = 0L
            }
        }
        return ""
    }
    fun avatarUrl() = read().optString("avatar")
    data class UiInfo(val linked: Boolean,val needsRelink: Boolean,val displayName: String,val hashes: Int)
    fun uiInfo(): UiInfo {
        val session=read()
        val stored=session.optJSONObject("cookies")
        val id=session.optString("user").ifBlank { VkRelayOAuth.userIdFromCookies(stored?.keys()?.asSequence()?.map { stored.optString(it) }?.toList().orEmpty()) }
        return UiInfo(linked(),needsRelink(),id,session.optJSONArray("hashes")?.length() ?: 0)
    }
    fun refreshIdentity() {
        val session = read()
        if(session.optString("token").isBlank() || session.optString("name").isNotBlank()) return
        runCatching {
            val request = Request.Builder().url("https://api.vk.ru/method/users.get")
                .post(FormBody.Builder().add("access_token",session.getString("token")).add("v","5.199").add("fields","photo_100").build()).build()
            val person = client.newCall(request).execute().use { response ->
                check(response.isSuccessful)
                JSONObject(response.body?.string().orEmpty()).getJSONArray("response").getJSONObject(0)
            }
            locked {
                val latest=read()
                // Never resurrect credentials if the account was unlinked during the request.
                if(latest.optString("token")==session.optString("token")) {
                    latest.put("name",listOf(person.optString("first_name"),person.optString("last_name")).filter { it.isNotBlank() }.joinToString(" "))
                    latest.put("avatar",person.optString("photo_100"))
                    write(latest)
                }
            }
        }
    }
    suspend fun unlinkWithManualHashes() {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            // Other bound VK accounts keep serving the profiles; only the last one switches them to manual hashes.
            if(AccountLab.vkSlots().any { it!=slot && AccountLab.vk(it).linked() }) { unlink(); return@withContext }
            val keys = AccountLab.profilesOnFirst("vk")
            val owners = AccountLab.ownersOnFirst("vk")
            val groups = mutableSetOf<Long>()
            val db = SagerDatabase.instance
            db.runInTransaction {
                for(profile in SagerDatabase.proxyDao.getAll()) {
                    (profile.outbound as? app.rawline.mobile.outbound.types.Freeturn)?.let { freeturn ->
                        freeturn.hashSource = "manual"
                        profile.putOutbound(freeturn)
                        SagerDatabase.proxyDao.updateOutbound(profile.id,profile.type,profile.name,profile.outboundJson)
                        groups.add(profile.groupId)
                    }
                    val outbound = profile.outbound as? Qwdtt ?: continue
                    // A CSQTT profile with a token of its own does not use the account.
                    if ((outbound as? app.rawline.mobile.outbound.types.Csqtt)?.vkAccessToken?.isNotBlank() == true) continue
                    outbound.hashSource = "manual"
                    outbound.hashSourceChosen = true
                    profile.putOutbound(outbound)
                    SagerDatabase.proxyDao.updateOutbound(profile.id,profile.type,profile.name,profile.outboundJson)
                    groups.add(profile.groupId)
                }
            }
            DataStore.configurationStore.putString(VkRelayAccount.DEFAULT_SOURCE,"manual")
            unlink()
            AccountLab.keep(keys,"vk")
            AccountLab.keepOwn(owners,"vk")
            for(group in groups) GroupRepo.postReload(group)
        }
    }
    // VK moved to .ru; the old address stands in. On .ru VK ID's «Продолжить как …» can end with HTTP 405: the token is
    // read from the address whatever the status, and without one the window goes on to .com (VkRelayOAuth.deadEnd).
    fun authorizeUrl(state: String,host: String=VkRelayOAuth.HOSTS.first()): String = "https://$host/authorize?client_id=6287487&display=mobile&redirect_uri=https%3A%2F%2F$host%2Fblank.html&response_type=token&scope=messages&state=$state&v=5.199"
    /** MRTT's VkOwnerDialog: the session of the sign-in and the OAuth token taken right after it in the same window. */
    fun bind(cookies: Map<String,String>,userAgent: String,token: String,user: String,expiresIn: Long) {
        store(cookies,userAgent,token,user,expiresIn)
        refreshIdentity()
    }
    private fun store(cookies: Map<String,String>,userAgent: String,token: String,user: String,expiresIn: Long) = locked {
        require(token.isNotBlank() && token.length<=4096 && token.none { it.isWhitespace() })
        linkSession(cookies,userAgent)
        val session=read()
        if(session.optString("user").let { it.isNotBlank() && it!=user }) session.remove("name")
        session.put("token",token).put("user",user)
            .put("expires",VkRelayOAuth.tokenUntil(System.currentTimeMillis(),expiresIn))
        if(VkRelayOAuth.endless(expiresIn)) session.put("longToken",token)
        if(session.optString("deviceId").isBlank()) session.put("deviceId",java.util.UUID.randomUUID().toString())
        write(session)
    }
    fun unlink() = locked { storage().delete() }
    private val client = OkHttpClient.Builder().connectTimeout(15,TimeUnit.SECONDS)
        .readTimeout(20,TimeUnit.SECONDS).callTimeout(30,TimeUnit.SECONDS).build()
    private fun renewCookies(session: JSONObject, response: okhttp3.Response) {
        val stored=session.optJSONObject("cookies") ?: return
        val before=stored.keys().asSequence().associateWith { stored.optString(it) }
        val after=VkRelayRequests.renewed(before,response.request.url,response.headers("Set-Cookie"))
        if(after!=before) session.put("cookies",JSONObject(after))
    }
    /** The token without an end date, once VK confirms it; a revoked one is forgotten and leads to a new sign-in. */
    private fun longToken(session: JSONObject, persist: Boolean = true): String? {
        val token=session.optString("longToken").takeIf { it.isNotBlank() } ?: return null
        val request=Request.Builder().url("https://api.vk.ru/method/users.get")
            .post(FormBody.Builder().add("access_token",token).add("v","5.199").build()).build()
        val accepted=try {
            client.newCall(request).execute().use { if(it.isSuccessful) VkRelayRequests.tokenAccepted(it.body?.string().orEmpty()) else null }
        } catch(_: java.io.IOException) { null }
        if(accepted==false) session.remove("longToken")
        if(accepted==true) session.put("token",token).put("expires",VkRelayOAuth.tokenUntil(System.currentTimeMillis(),0))
        if(persist && accepted!=null) writeCurrent(session)
        return token.takeIf { accepted==true }
    }
    private fun oauthOrLongToken(session: JSONObject, persist: Boolean = true): String? =
        (try { refreshToken(session,persist) } catch(_: java.io.IOException) { null }) ?: longToken(session,persist)
    // The background process reads an encrypted snapshot, never the UI process's CookieManager.
    private fun refreshToken(session: JSONObject, persist: Boolean = true): String? {
        val token=runCatching { VkRelayOAuth.firstHost { host -> refreshToken(session, persist, host) } }
        // The connection may break after VK has already renewed the cookies.
        if(token.getOrNull()==null && persist) keepCookies(session)
        return token.getOrThrow()
    }
    private fun refreshToken(session: JSONObject, persist: Boolean, host: String): String? {
        val cookies = session.optJSONObject("cookies") ?: return null
        val state = java.util.UUID.randomUUID().toString()
        val http = client.newBuilder().followRedirects(false).followSslRedirects(false).build()
        var url = authorizeUrl(state,host)
        val fresh = LinkedHashMap<String,String>()
        // qWDTT avoids non-local returns from inline loops here because of ART verifier failures.
        for(step in 0 until 12) {
            val uri = java.net.URI(url)
            if(!VkRelayOAuth.trustedHttps(uri)) return null
            val request = Request.Builder().url(url)
                .header("User-Agent",session.optString("userAgent"))
                .header("Accept","text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            val saved = VkRelayRequests.cookieHeader(cookies.keys().asSequence().associateWith { cookies.optString(it) })
            val header = (saved.split("; ").filter { it.isNotBlank() && it.substringBefore('=') !in fresh } + fresh.map { "${it.key}=${it.value}" }).joinToString("; ")
            if(header.isNotBlank()) request.header("Cookie",header)
            val next = http.newCall(request.build()).execute().use { response ->
                for(cookie in response.headers("Set-Cookie")) cookie.substringBefore(';').let { pair ->
                    val name = pair.substringBefore('=').trim()
                    val value = pair.substringAfter('=',"")
                    // A redirect may clear the session cookie for its own step only; the saved one still signs in.
                    val cleared = name == "remixsid" && (value.isBlank() || value.equals("DELETED",true) || cookie.contains("max-age=0;",true) || cookie.endsWith("max-age=0",true))
                    if(pair.contains('=') && !cleared) fresh[name] = value
                }
                renewCookies(session,response)
                val location = response.header("Location")
                if(location != null) response.request.url.resolve(location)?.toString()
                else if(response.isSuccessful) VkRelayOAuth.nextAuthorizeUrl(response.body?.string().orEmpty())
                else null
            } ?: return null
            val fields = VkRelayOAuth.tokenFields(next,state)
            if(fields != null) {
                VkRelayOAuth.userId(next)?.let { session.put("user",it) }
                session.put("token",fields.first)
                session.put("expires",VkRelayOAuth.tokenUntil(System.currentTimeMillis(),fields.second))
                if(VkRelayOAuth.endless(fields.second)) session.put("longToken",fields.first)
                if (persist) writeCurrent(session)
                return fields.first
            }
            url = next
        }
        return null
    }
    internal fun replaceRejectedToken(rejected: String): String = synchronized(hashCreationLock) {
        val session = read()
        // A rebind or another refresh may have replaced this account since launch.
        check(rejected.isNotBlank() && session.optString("token") == rejected &&
            session.optString("authClient") == "qwdtt-account-turn") { FreeTurnRetry.EXPIRED }
        session.put("expires", 0L)
        if(session.optString("longToken")==rejected) session.remove("longToken")
        writeCurrent(session)
        val user = session.optString("user")
        val token = FreeTurnRetry.replacement(rejected, { webToken(session, false) }, { oauthOrLongToken(session, false) })
        if(token==null) keepCookies(session)
        check(token != null && user == session.optString("user")) { FreeTurnRetry.EXPIRED }
        writeCurrent(session)
        token
    }

    fun tokenForCalls(interactive: Boolean=true): String = synchronized(hashCreationLock) {
        val session=read()
        check(session.optString("authClient")=="qwdtt-account-turn") { "Перепривяжите аккаунт VK" }
        tokenForCalls(session, interactive).also { check(it.isNotBlank()) { "Откройте привязку VK для подтверждения входа" } }
    }
    // Without [interactive] an expired session fails at once instead of waiting for a sign-in nobody sees (a ping).
    @Volatile private var webTokenFailedAt=0L
    /** login.vk.ru, then login.vk.com: the web page's own token from the saved session, without a window. */
    private fun webToken(session: JSONObject, persist: Boolean = true): String? {
        val now=System.currentTimeMillis()
        if(persist && now-webTokenFailedAt < VkRelayOAuth.TOKEN_RETRY_MS) return null
        val cookies=session.optJSONObject("cookies") ?: return null
        for(domain in listOf("vk.ru","vk.com")) {
            val header=cookies.optString("https://login.$domain")
            if(header.isBlank()) continue
            val token=try {
                client.newCall(VkRelayRequests.webToken(domain,header,session.optString("userAgent"))).execute().use { renewCookies(session,it); VkRelayOAuth.webTokenFrom(it.body?.string().orEmpty()) }
            } catch(_: java.io.IOException) { null }
            if(token!=null) {
                session.put("token",token).put("expires",VkRelayOAuth.tokenUntil(System.currentTimeMillis(),0))
                if (persist) writeCurrent(session)
                return token
            }
        }
        if (persist) { webTokenFailedAt=System.currentTimeMillis(); keepCookies(session) }
        return null
    }
    private fun tokenForCalls(session: JSONObject, interactive: Boolean=true): String = VkRelayOAuth.obtainToken(
        session.optString("token"),session.optLong("expires"),System.currentTimeMillis(),
        { webToken(session) }, { oauthOrLongToken(session) }, { if(!interactive) null else VkTokenRequest.obtain(slot)?.let { (token,expires) ->
            session.put("token",token).put("expires",VkRelayOAuth.tokenUntil(System.currentTimeMillis(),expires))
            if(VkRelayOAuth.endless(expires)) session.put("longToken",token)
            writeCurrent(session)
            token
        } }
    ).orEmpty()

    fun cachedHashes(): List<String> = read().optJSONArray("hashes")?.let { list -> (0 until list.length()).map(list::getString) }.orEmpty()
    /** Which created hashes a server's profiles use; kept here so they stay out of profiles, exports and share links. */
    fun selectionKey(type: String,server: String,port: Int) = "$type|$server:$port"
    fun selectedHashes(key: String): List<String> {
        val session=read()
        val created=session.optJSONArray("hashes")?.let { list -> (0 until list.length()).map(list::getString) }.orEmpty()
        return session.optJSONObject("selectedHashes")?.optJSONArray(key)?.let { list -> (0 until list.length()).map(list::getString) }.orEmpty().filter { it in created }
    }
    @Synchronized fun selectHashes(key: String,hashes: List<String>) {
        val session=read()
        session.put("selectedHashes",(session.optJSONObject("selectedHashes") ?: JSONObject()).put(key,org.json.JSONArray(hashes)))
        writeCurrent(session)
    }
    /**
     * Removes hashes and ends the VK calls behind them. A call VK refuses to end, or one created before call ids
     * were kept, is still removed here; returns how many were left running.
     */
    fun deleteHashes(drop: Collection<String>): Int = synchronized(hashCreationLock) {
        val session=read()
        val ids=session.optJSONObject("callIds") ?: org.json.JSONObject()
        val kept=org.json.JSONArray()
        var unfinished=0
        var token: String?=null
        for(hash in cachedHashes()) {
            if(hash !in drop) { kept.put(hash); continue }
            val id=ids.optString(hash); ids.remove(hash)
            if(id.isEmpty()) { unfinished++; continue }
            val current=token ?: runCatching { tokenForCalls(session) }.getOrDefault("").also { token=it }
            val ended=current.isNotEmpty() && runCatching {
                client.newCall(VkRelayRequests.finishCall(current,id)).execute().use { response ->
                    response.isSuccessful && JSONObject(response.body?.string().orEmpty()).has("response")
                }
            }.getOrDefault(false)
            if(!ended) unfinished++
        }
        session.put("hashes",kept).put("callIds",ids)
        writeCurrent(session)
        unfinished
    }
    fun hashes(count: Int, interactive: Boolean=true, onProgress: (List<String>) -> Unit={}): List<String> {
      synchronized(hashCreationLock) {
        require(count in 1..VkRelayAccount.MAX_HASHES)
        val session = read()
        check(session.optString("authClient") == "qwdtt-account-turn") { "Перепривяжите аккаунт VK: способ авторизации обновлён" }
        val cached = session.optJSONArray("hashes")
        if(cached != null && cached.length() >= count) return (0 until count).map { cached.getString(it) }
        var token = tokenForCalls(session, interactive)
        check(token.isNotBlank()) { "Откройте привязку VK для подтверждения входа" }
        check(session.optLong("retryAfter") <= System.currentTimeMillis()) { "VK ограничил запросы. Повторите позже или используйте ручные хеши" }
        val hashes = mutableListOf<String>()
        if(cached != null) for(i in 0 until cached.length()) hashes.add(cached.getString(i))
        var refreshedToken=false
        while(hashes.size < count) {
            if(hashes.isNotEmpty()) Thread.sleep(2000)
            val request = VkRelayRequests.startCall(token)
            val json = client.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "Не удалось создать звонок VK: HTTP ${response.code}" }
                JSONObject(response.body?.string() ?: error("Пустой ответ VK"))
            }
            val vkError = json.optJSONObject("error")
            if(vkError != null) {
                val code = vkError.optInt("error_code")
                if(code in listOf(4,5,27,28)) session.put("expires",0L)
                if(code in listOf(6,9,14,29)) session.put("retryAfter",System.currentTimeMillis()+60*60*1000L)
                writeCurrent(session)
                if(code in listOf(4,5,27,28) && !refreshedToken) {
                    refreshedToken=true
                    token=tokenForCalls(session, interactive)
                    check(token.isNotBlank()) { "Откройте привязку VK для подтверждения входа" }
                    continue
                }
                error("Не удалось создать звонок VK: код ${vkError.optInt("error_code")}")
            }
            val call = json.optJSONObject("response") ?: error("VK не вернул ссылку звонка")
            val hash = call.optString("join_link").substringAfterLast('/').substringBefore('?').substringBefore('#')
            check(hash.length >= 16 && hash.none { it.isWhitespace() || it == '|' || it == ',' }) { "VK вернул некорректный хеш" }
            hashes.add(hash)
            call.optString("call_id").takeIf { it.isNotEmpty() }?.let { id ->
                session.put("callIds",(session.optJSONObject("callIds") ?: JSONObject()).put(hash,id))
            }
            session.put("hashes",org.json.JSONArray(hashes)); writeCurrent(session); onProgress(hashes.toList())
        }
        return hashes.take(count)
      }
    }
}
