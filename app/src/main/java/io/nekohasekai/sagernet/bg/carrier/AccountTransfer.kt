package app.rawline.mobile.bg.carrier

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Interoperable encrypted transfer of VK and MAX account bindings across Desktop, Android, and iOS.
 * Format: "rawline-acc://v1/" + Base64URL(no-pad)( "RWA1" || salt[16] || nonce[12] || AES-256-GCM(gzip(json), aad="rawline-acc-v1") )
 */
object AccountTransfer {
    const val PREFIX = "rawline-acc://v1/"
    private val MAGIC = "RWA1".toByteArray(Charsets.US_ASCII)
    private val AAD = "rawline-acc-v1".toByteArray(Charsets.US_ASCII)
    private const val ITERATIONS = 100_000
    private val ESSENTIAL_VK_COOKIES = setOf(
        "remixsid", "remixnsid", "remixdsid", "remixstid", "remixstlid", "remixlang", "remixdmgr", "remixuac"
    )

    fun exportAccounts(slot: String?, password: String): Pair<String, Int> {
        require(password.length >= 4) { "Пароль должен содержать не менее 4 символов" }
        val accounts = JSONArray()
        val slots = if (!slot.isNullOrBlank()) listOf(slot) else AccountLab.vkSlots() + AccountLab.maxSlots()
        for (s in slots) {
            if (s.startsWith("max")) {
                val b = MaxAccount.current(s) ?: continue
                if (b.token.isBlank() || b.group.isBlank()) continue
                val item = JSONObject()
                    .put("provider", "max")
                    .put("token", b.token)
                    .put("group", b.group)
                if (b.device.isNotBlank()) item.put("device_id", b.device)
                runCatching { JSONObject(b.userAgent) }.getOrNull()?.takeIf { it.length() > 0 }?.let { item.put("max_ua", it) }
                accounts.put(item)
            } else {
                val snap = AccountLab.vk(s).exportSnapshot() ?: continue
                val item = JSONObject().put("provider", "vk")
                snap.optString("token").takeIf { it.isNotBlank() }?.let { item.put("token", it) }
                snap.optString("longToken").takeIf { it.isNotBlank() }?.let { item.put("long_token", it) }
                val expMs = snap.optLong("expiresAt", 0L)
                if (expMs > 0L) item.put("expires", expMs / 1000L)
                snap.optString("user").takeIf { it.isNotBlank() }?.let { item.put("user", it) }
                snap.optString("deviceId").takeIf { it.isNotBlank() }?.let { item.put("device_id", it) }
                snap.optString("userAgent").takeIf { it.isNotBlank() }?.let { item.put("user_agent", it) }
                val cookiesObj = snap.optJSONObject("cookies")
                if (cookiesObj != null) {
                    val cookiesArr = JSONArray()
                    val seen = HashSet<String>()
                    val keys = cookiesObj.keys()
                    while (keys.hasNext()) {
                        val origin = keys.next()
                        val host = runCatching { java.net.URI(origin).host.orEmpty() }.getOrDefault("vk.com")
                        val domain = if (host.startsWith("login.") || host.startsWith("id.") || host.startsWith("oauth.")) host else ".$host"
                        for (pair in cookiesObj.optString(origin).split(';')) {
                            val trimmed = pair.trim()
                            val eq = trimmed.indexOf('=')
                            if (eq <= 0) continue
                            val name = trimmed.substring(0, eq).trim()
                            val value = trimmed.substring(eq + 1).trim()
                            if (name !in ESSENTIAL_VK_COOKIES || value.isBlank()) continue
                            if (seen.add("$domain|$name")) {
                                cookiesArr.put(JSONObject()
                                    .put("name", name)
                                    .put("value", value)
                                    .put("domain", domain)
                                    .put("path", "/")
                                    .put("secure", true)
                                    .put("http_only", true))
                            }
                        }
                    }
                    if (cookiesArr.length() > 0) item.put("cookies", cookiesArr)
                }
                accounts.put(item)
            }
        }
        require(accounts.length() > 0) { "Нет привязанных аккаунтов для экспорта" }
        val rawJson = JSONObject().put("v", 1).put("accounts", accounts).toString().toByteArray(Charsets.UTF_8)
        val gz = ByteArrayOutputStream().use { out ->
            GZIPOutputStream(out).use { it.write(rawJson) }
            out.toByteArray()
        }
        val rng = SecureRandom()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val nonce = ByteArray(12).also { rng.nextBytes(it) }
        val key = deriveKey(password, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        cipher.updateAAD(AAD)
        val sealed = cipher.doFinal(gz)
        val blob = ByteArray(MAGIC.size + salt.size + nonce.size + sealed.size)
        System.arraycopy(MAGIC, 0, blob, 0, MAGIC.size)
        System.arraycopy(salt, 0, blob, MAGIC.size, salt.size)
        System.arraycopy(nonce, 0, blob, MAGIC.size + salt.size, nonce.size)
        System.arraycopy(sealed, 0, blob, MAGIC.size + salt.size + nonce.size, sealed.size)
        val encoded = Base64.encodeToString(blob, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        return (PREFIX + encoded) to accounts.length()
    }

    fun importAccounts(payload: String, password: String): Int {
        val trimmed = payload.trim()
        require(trimmed.startsWith(PREFIX)) { "Некорректный формат файла или QR-кода привязки" }
        val blob = runCatching {
            Base64.decode(trimmed.removePrefix(PREFIX), Base64.URL_SAFE or Base64.NO_WRAP)
        }.getOrElse { throw IllegalArgumentException("Повреждённый пакет привязки") }
        require(blob.size >= 4 + 16 + 12 + 16 && blob.copyOfRange(0, 4).contentEquals(MAGIC)) {
            "Повреждённый пакет привязки"
        }
        val salt = blob.copyOfRange(4, 20)
        val nonce = blob.copyOfRange(20, 32)
        val ciphertext = blob.copyOfRange(32, blob.size)
        val key = deriveKey(password, salt)
        val plainGz = runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
            cipher.updateAAD(AAD)
            cipher.doFinal(ciphertext)
        }.getOrElse { throw IllegalArgumentException("Неверный пароль или повреждённые данные") }
        val rawJson = GZIPInputStream(ByteArrayInputStream(plainGz)).use { it.readBytes() }
        val root = JSONObject(String(rawJson, Charsets.UTF_8))
        require(root.optInt("v", 0) == 1) { "Неподдерживаемая версия пакета привязки" }
        val accounts = root.optJSONArray("accounts") ?: JSONArray()
        var imported = 0
        for (i in 0 until accounts.length()) {
            val acc = accounts.optJSONObject(i) ?: continue
            when (acc.optString("provider")) {
                "vk" -> {
                    val token = acc.optString("token")
                    val longToken = acc.optString("long_token")
                    val cookiesArr = acc.optJSONArray("cookies")
                    if (token.isBlank() && longToken.isBlank() && (cookiesArr == null || cookiesArr.length() == 0)) continue
                    val user = acc.optString("user")
                    val slot = findVkSlot(user) ?: throw IllegalStateException("Нет свободного слота VK (максимум 9)")
                    val cookieMap = linkedMapOf<String, MutableList<String>>()
                    if (cookiesArr != null) {
                        for (j in 0 until cookiesArr.length()) {
                            val c = cookiesArr.optJSONObject(j) ?: continue
                            val name = c.optString("name")
                            val value = c.optString("value")
                            if (name.isBlank() || value.isBlank()) continue
                            val domain = c.optString("domain").trimStart('.').ifBlank { "vk.com" }
                            val origins = when {
                                domain == "vk.com" -> listOf("https://vk.com", "https://login.vk.com", "https://oauth.vk.com", "https://id.vk.com")
                                domain == "vk.ru" -> listOf("https://vk.ru", "https://login.vk.ru", "https://oauth.vk.ru", "https://id.vk.ru")
                                else -> listOf("https://$domain")
                            }
                            for (origin in origins) {
                                cookieMap.getOrPut(origin) { mutableListOf() }.add("$name=$value")
                            }
                        }
                    }
                    val cookies = cookieMap.mapValues { it.value.distinct().joinToString("; ") }
                    AccountLab.vk(slot).importSnapshot(
                        cookies = cookies,
                        userAgent = acc.optString("user_agent"),
                        token = token,
                        longToken = longToken,
                        expiresSec = acc.optLong("expires", 0L),
                        user = user,
                        deviceId = acc.optString("device_id")
                    )
                    imported++
                }
                "max" -> {
                    val token = acc.optString("token")
                    val group = acc.optString("group")
                    if (token.isBlank() || group.isBlank()) continue
                    val slot = findMaxSlot(group) ?: throw IllegalStateException("Нет свободного слота MAX (максимум 9)")
                    val ua = acc.optJSONObject("max_ua")?.toString() ?: "{}"
                    MaxAccount.save(MaxAccount.Binding(token = token, group = group, device = acc.optString("device_id"), userAgent = ua), slot)
                    imported++
                }
            }
        }
        require(imported > 0) { "В пакете не найдено ни одного корректного аккаунта" }
        return imported
    }

    private fun findVkSlot(user: String): String? {
        var free: String? = null
        for (slot in AccountLab.vkSlots()) {
            val store = AccountLab.vk(slot)
            if (!store.stored()) {
                if (free == null) free = slot
                continue
            }
            if (user.isNotBlank() && store.exportSnapshot()?.optString("user") == user) return slot
        }
        return free
    }

    private fun findMaxSlot(group: String): String? {
        var free: String? = null
        for (slot in AccountLab.maxSlots()) {
            if (!MaxAccount.stored(slot)) {
                if (free == null) free = slot
                continue
            }
            if (group.isNotBlank() && MaxAccount.current(slot)?.group == group) return slot
        }
        return free
    }

    private fun deriveKey(password: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256)
        val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(raw, "AES")
    }
}
