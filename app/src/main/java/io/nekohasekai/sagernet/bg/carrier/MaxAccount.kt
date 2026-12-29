package app.rawline.mobile.bg.carrier

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import app.rawline.mobile.ktx.app
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The MAX accounts of the account lab ("max", "max-2".."max-9"), as MRTT's MaxOwnerDialog binds one: the web client's
 * token and device, the group from the page's address and the browser's user agent, nothing else of the account.
 * They stay outside profiles, exports, backups and logs, shared with :bg like the VK accounts.
 */
object MaxAccount {
    /** [device] is empty for a binding of an earlier version, which needs a new sign-in. [userAgent]: MRTT's user_agent map as JSON. */
    data class Binding(val token: String, val group: String, val device: String = "", val userAgent: String = "{}",
        /** The key of the file where the TURN helper leaves a session MAX renewed (qwdtt/turn_account.go). */
        val renewKey: String = "")
    private const val ALIAS = "Rawline.max.account"
    private fun storage(slot: String) = AtomicFile(File(app.noBackupFilesDir,if(slot=="max") "max-account" else "max-account-$slot"))
    private fun key(createIfMissing: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS,null) as? SecretKey)?.let { return it }
        if (!createIfMissing) throw IllegalStateException("MAX account keystore key missing")
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    /** The interface and :bg share these files: one of them at a time changes a binding. */
    private var lockDepth = 0
    private fun <T> locked(action: () -> T): T = synchronized(this) {
        if (lockDepth > 0) return@synchronized action()
        java.io.RandomAccessFile(File(app.noBackupFilesDir,"max-account.lock"),"rw").use { file ->
            file.channel.lock().use { lockDepth++; try { action() } finally { lockDepth-- } }
        }
    }
    private const val RENEWAL_AAD = "rawline-max-session"
    private fun renewalPrefix(slot: String) = "$slot.renewed-"
    // Named by its key: a helper of an earlier binding never writes over the file of the new one.
    private fun renewalFile(slot: String,key: String) = File(app.noBackupFilesDir,renewalPrefix(slot)+hash(key).take(16))
    private fun hash(value: String) = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun dropRenewals(slot: String) {
        app.noBackupFilesDir.listFiles()?.filter { it.name.startsWith(renewalPrefix(slot)) }?.forEach { it.delete() }
    }
    /** The token of a helper's file when it continues [token]; null for a foreign, damaged or already taken one. */
    internal fun renewedToken(data: ByteArray,key: String,token: String): String? = runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,javax.crypto.spec.SecretKeySpec(key.decodeBase64()!!.toByteArray(),"AES"),GCMParameterSpec(128,data.copyOfRange(0,12)))
        cipher.updateAAD(RENEWAL_AAD.toByteArray(Charsets.UTF_8))
        val json = JSONObject(String(cipher.doFinal(data.copyOfRange(12,data.size)),Charsets.UTF_8))
        val replaced = json.getJSONArray("replaced")
        json.getString("token").takeIf { next -> validToken(next) && next!=token && (0 until replaced.length()).any { replaced.getString(it)==hash(token) } }
    }.getOrNull()
    /**
     * The binding for a launch: with the session a helper renewed since, and the place where it leaves the next one.
     * MAX's own page keeps a renewed session itself; here it would otherwise end with the helper.
     */
    @Synchronized fun forUse(slot: String): Pair<Binding,File>? = locked {
        val stored = current(slot) ?: return@locked null
        var binding = stored
        if(binding.renewKey.isEmpty()) binding = binding.copy(
            renewKey=ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }.toByteString().base64())
        val file = renewalFile(slot,binding.renewKey)
        runCatching { file.readBytes() }.getOrNull()?.let { renewedToken(it,binding.renewKey,binding.token) }?.let { binding = binding.copy(token=it) }
        if(binding!=stored) write(binding,slot)
        binding to file
    }
    /** A binding is here, even one that can no longer be read. */
    fun stored(slot: String) = storage(slot).baseFile.exists()
    @Synchronized fun current(slot: String = "max"): Binding? = locked {
        runCatching {
            val bytes = storage(slot).readFully()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,key(createIfMissing = false),GCMParameterSpec(128,bytes.copyOfRange(0,12)))
            val json = JSONObject(String(cipher.doFinal(bytes.copyOfRange(12,bytes.size)),Charsets.UTF_8))
            Binding(json.getString("token"),json.getString("group"),json.optString("device"),json.optString("userAgent").ifEmpty { "{}" },json.optString("renewKey"))
        }.getOrNull()
    }
    /** Stores the session web.max.ru itself renewed in the sign-in window, when [old] is still the stored one. */
    @Synchronized fun renew(slot: String,old: String,next: String) = locked {
        val stored = current(slot)
        if(stored!=null && stored.token==old && validToken(next)) write(stored.copy(token=next),slot)
    }
    /** A new sign-in: nothing a helper of the earlier one still writes reaches it. */
    @Synchronized fun save(binding: Binding, slot: String = "max") = locked { write(binding,slot); dropRenewals(slot) }
    private fun write(binding: Binding, slot: String) {
        require(validToken(binding.token) && validGroup(binding.group) && (binding.device.isEmpty() || validDevice(binding.device)))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE,key(createIfMissing = true)) }
        val bytes = cipher.iv + cipher.doFinal(JSONObject().put("token",binding.token).put("group",binding.group)
            .put("device",binding.device).put("userAgent",binding.userAgent).put("renewKey",binding.renewKey).toString().toByteArray(Charsets.UTF_8))
        val file = storage(slot); val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) } catch(error: Exception) { file.failWrite(output); throw error }
    }
    @Synchronized fun clear(slot: String = "max") = locked { storage(slot).delete(); dropRenewals(slot) }

    private val GROUP_ID = Regex("-?[0-9]{1,64}")
    private val GROUP_PARAMS = setOf("chat_id","chatId","chat","chat_id_str")
    fun validGroup(value: String) = value.length<=64 && GROUP_ID.matches(value)
    fun validToken(value: String) = value.length in 32..4096 && value.none(Char::isWhitespace)
    fun validDevice(value: String) = value.length in 4..128 && value.none { it.isWhitespace() || it=='|' }
    /** MRTT's user_agent of a web binding: what MAX's web client reports, as MaxOwnerDialog builds it. */
    fun userAgent(agent: String, locale: String, screen: String, zone: String, osVersion: String): String = JSONObject()
        .put("deviceType","WEB").put("pushDeviceType","WEBPUSH").put("appVersion","26.10.3").put("deviceName","Android WebView")
        .put("osVersion",osVersion).put("headerUserAgent",agent).put("locale",locale).put("deviceLocale",locale)
        .put("screen",screen).put("timezone",zone).toString()
    fun isMaxUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return uri.scheme.equals("https",ignoreCase=true) && uri.rawUserInfo==null && (uri.port==-1 || uri.port==443) &&
            (host=="max.ru" || host.endsWith(".max.ru"))
    }
    fun groupIdFromUrl(url: String): String? {
        if(!isMaxUrl(url)) return null
        val uri = URI(url)
        val segments = uri.path.orEmpty().trim('/').split('/')
        val candidate = when(segments.firstOrNull()) { "chat","chats","c" -> segments.getOrNull(1); else -> segments.firstOrNull() }
        if(candidate!=null && validGroup(candidate)) return candidate
        return uri.rawQuery.orEmpty().split('&').firstNotNullOfOrNull { parameter ->
            val pair = parameter.split('=',limit=2)
            if(pair.size!=2 || pair[0] !in GROUP_PARAMS) return@firstNotNullOfOrNull null
            runCatching { URLDecoder.decode(pair[1],"UTF-8") }.getOrNull()?.takeIf(::validGroup)
        }
    }
}
