package app.rawline.mobile.deploy

import android.util.Base64
import app.rawline.mobile.outbound.link.LinkCodec
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

private const val MAX_ANSWER = 8L * 1024 * 1024

/** The whole answer, or an error when it is larger than any real one: it must not take the app's memory. */
internal fun okhttp3.ResponseBody.limitedString(limit: Long = MAX_ANSWER): String {
    if (contentLength() > limit || source().request(limit + 1)) throw IllegalStateException("Ответ сервера слишком большой")
    return string()
}

/**
 * The qWDTT server's admin API, as the original app's AdminApiClient uses it: HTTPS on the admin
 * port, the certificate pinned to the fingerprint the installer printed, the admin token as Bearer.
 */
class QwdttAdmin(private val server: DeployServer) {
    /** One access password with its limits and usage, the server's /admin/passwords entry. */
    class Access(
        val password: String, val label: String, val vkHash: String, val maxDevices: Int,
        val deviceIds: List<String>, val expiresAt: Long, val deactivated: Boolean,
        val downBytes: Long, val upBytes: Long, val activeDevices: Int,
        val diagKey: String = "", val rawPort: Int = 0, val directPort: Int = 0,
    ) {
        val hashes: List<String> get() = vkHash.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
        val title: String get() = label.ifBlank { password }
    }

    val available: Boolean get() = server["installed"] == "true" && server["adminPin"].startsWith("sha256/") && server["adminToken"].isNotBlank()

    private val client: OkHttpClient by lazy {
        val pin = server["adminPin"]
        require(pin.startsWith("sha256/") && pin.length > 10) { "Отпечаток админ-панели не сохранён. Обновите сервер." }
        val expected = Base64.decode(pin.removePrefix("sha256/"), Base64.DEFAULT)
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                throw CertificateException("Client certificates are not accepted")
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val certificate = chain?.firstOrNull() ?: throw CertificateException("Server certificate is missing")
                val actual = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
                if (!MessageDigest.isEqual(expected, actual)) throw CertificateException("Сертификат сервера не совпадает с сохранённым")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        OkHttpClient.Builder().sslSocketFactory(context.socketFactory, trust).hostnameVerifier { _, _ -> true }
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).writeTimeout(8, TimeUnit.SECONDS).build()
    }

    private fun url(path: String, local: Int = 0): String {
        if (local > 0) return "https://127.0.0.1:$local$path"
        val host = server["host"].trim().let { if (it.contains(':') && !it.startsWith('[')) "[$it]" else it }
        return "https://$host:${server.port("adminPort")}$path"
    }

    /** MRTT's API port is often filtered on the way to the VPS: the call goes through SSH to its loopback, still pinned. */
    private fun call(path: String, form: Map<String, String>?, json: JSONObject? = null): JSONObject {
        if (server.kind != "mrtt") return call(path, form, 0, json)
        return SshSessions.use(server) { ssh ->
            val local = ssh.setPortForwardingL("127.0.0.1", 0, "127.0.0.1", server.port("adminPort"))
            try { call(path, form, local, json) } finally { runCatching { ssh.delPortForwardingL("127.0.0.1", local) } }
        }
    }

    private fun call(path: String, form: Map<String, String>?, local: Int, json: JSONObject?): JSONObject {
        val request = Request.Builder().url(url(path, local)).header("Authorization", "Bearer " + server["adminToken"]).apply {
            if (json != null) post(json.toString().toRequestBody("application/json".toMediaType()))
            else if (form == null) get() else post(FormBody.Builder().apply { form.forEach { (k, v) -> add(k, v) } }.build())
        }.build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.limitedString().orEmpty()
            if (!response.isSuccessful) {
                val error = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                throw IllegalStateException(error.ifBlank { "HTTP ${response.code}" })
            }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        }
    }

    private fun parse(o: JSONObject) = Access(
        password = o.optString("password"), label = o.optString("label"), vkHash = o.optString("vk_hash"),
        maxDevices = o.optInt("max_devices", 1),
        deviceIds = o.optJSONArray("device_ids")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty(),
        expiresAt = o.optLong("expires_at", 0L), deactivated = o.optBoolean("is_deactivated", false),
        downBytes = o.optLong("down_bytes", 0L), upBytes = o.optLong("up_bytes", 0L), activeDevices = o.optInt("active_devices", 0),
        diagKey = o.optString("diag_key"), rawPort = o.optInt("raw_port"), directPort = o.optInt("direct_port"),
    )

    data class Subscription(val name: String, val enabled: Boolean, val nodes: List<String>,
        val devices: Int, val limit: Int, val expires: Long, val members: List<Access>)

    fun nodeAddress() = url("").removePrefix("https://")

    fun createSubscription(name: String, provider: String, days: Int, limit: Int,
                           sources: Map<QwdttAdmin, List<String>>) {
        require(sources.isNotEmpty() && sources.keys.first() === this && sources.keys.all { it.server.kind == "mrtt" })
        val nodes = sources.keys.map { it.nodeAddress() }
        require(nodes.distinct().size == nodes.size) { "Один сервер выбран дважды" }
        val id = java.util.UUID.randomUUID().toString()
        val token = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        fun QwdttAdmin.send(op: String, data: JSONObject = JSONObject()) =
            call("/admin/subscriptions", null, data.put("id", id).put("op", op))
        val touched = mutableListOf<QwdttAdmin>()
        var expiry = 0L
        try {
            for ((node, passwords) in sources) {
                val data = JSONObject().put("name", name).put("provider", provider).put("enabled", false)
                    .put("sources", org.json.JSONArray(passwords)).put("nodes", org.json.JSONArray(nodes))
                    .put("max_devices", limit)
                if (nodes.size > 1) {
                    val admission = JSONObject().put("token", token)
                    if (node !== this) admission.put("endpoint", nodes.first()).put("pin", server["adminPin"])
                    data.put("admission", admission)
                }
                if (node === this) data.put("days", days) else data.put("shared_expiry", expiry)
                touched.add(node)
                val saved = node.send("save", data).getJSONArray("subscriptions")
                val fragment = (0 until saved.length()).map { saved.getJSONObject(it) }.first { it.optString("id") == id }
                if (node === this) expiry = fragment.optLong("expires_at")
                check(days == 0 || expiry > 0) { "Не удалось подтвердить срок подписки" }
            }
            for (node in touched) node.send("enable", JSONObject().put("enabled", true))
        } catch (failure: Exception) {
            val checkNodes = touched.asReversed().filter { node -> runCatching { node.send("delete") }.isFailure }
            if (checkNodes.isNotEmpty()) error("Проверьте подписку «$name» на " + checkNodes.joinToString { it.nodeAddress() })
            throw failure
        }
    }

    fun localProxy(action: String, data: JSONObject?): JSONObject {
        require(server.kind == "mrtt" && action in listOf("", "/activate", "/delete"))
        return call("/admin/local-proxy" + action, null, data)
    }

    /** The load and the log of a server since MRTT 2.7; an older one has no such pages. */
    private fun watch(path: String): JSONObject {
        require(server.kind == "mrtt")
        return try { call(path, null) } catch (error: IllegalStateException) {
            throw if (error.message == "HTTP 404") IllegalStateException(MrttMonitoring.OLD_SERVER) else error
        }
    }

    fun monitoring() = MrttMonitoring(watch("/admin/monitoring"))

    fun serverLog() = MrttMonitoring.log(watch("/admin/log"),
        listOf("sshPassword", "key", "keyPassword", "sudoPassword", "password", "adminToken").map { server[it] })

    fun mrttSubscriptions(): List<Subscription> {
        require(server.kind == "mrtt")
        val rows = call("/admin/subscriptions", null).getJSONArray("subscriptions")
        return List(rows.length()) { i ->
            val sub = rows.getJSONObject(i)
            val nodes = sub.optJSONArray("nodes")
            val members = sub.getJSONArray("members")
            Subscription(sub.optString("name").ifBlank { sub.optString("id") }, sub.optBoolean("enabled"),
                List(nodes?.length() ?: 0) { nodes!!.getString(it) }, sub.optJSONArray("devices")?.length() ?: 0,
                sub.optInt("max_devices"), sub.optLong("expires_at"),
                List(members.length()) { parse(members.getJSONObject(it)) }.filter { it.password.isNotEmpty() })
        }
    }

    fun list(): List<Access> = subscriptions(call("/admin/passwords", null).optJSONArray("passwords")
        ?.let { a -> (0 until a.length()).map { parse(a.getJSONObject(it)) } }.orEmpty())

    /** Subscriptions only: the deploy's own password is the server owner's unlimited access, not a user. */
    internal fun subscriptions(all: List<Access>) = all.filterNot { it.password.isNotEmpty() && it.password == server["password"] }

    fun create(label: String, hashes: List<String>, days: Int, maxDevices: Int): Access = parse(call("/admin/passwords",
        buildMap {
            // MRTT configs have no hashes: their TURN is an account's.
            if (server.kind != "mrtt") put("vk_hash", hashes.joinToString(",")); put("days", days.toString()); put("max_devices", maxDevices.toString())
            if (label.isNotBlank()) put("label", label)
        }))

    /** Only the given fields change; null leaves a field as it is on the server. */
    fun update(password: String, label: String?, hashes: List<String>?, maxDevices: Int?, days: Int?): Access = parse(call("/admin/passwords/update",
        buildMap {
            put("password", password)
            label?.let { put("label", it) }; hashes?.let { put("vk_hash", it.joinToString(",")) }
            maxDevices?.let { put("max_devices", it.toString()) }; days?.let { put("days", it.toString()) }
        }))

    fun setActive(password: String, active: Boolean): Access =
        parse(call(if (active) "/admin/passwords/activate" else "/admin/passwords/deactivate", mapOf("password" to password)))

    fun unbind(password: String, deviceId: String): Access =
        parse(call("/admin/passwords/unbind-device", mapOf("password" to password, "device_id" to deviceId)))

    fun delete(password: String) { call("/admin/passwords/delete", mapOf("password" to password)) }

    /** The links of one access: qwdtt:// like the original admin tab, and the legacy wdtt:// form. */
    fun links(access: Access): Pair<String, String> = links(server, access.title, access.password, access.hashes, access.diagKey, access.rawPort, access.directPort)

    companion object {
        fun links(server: DeployServer, name: String, password: String, hashes: List<String>, diagKey: String = "", rawPort: Int = 0, directPort: Int = 0): Pair<String, String> {
            val host = server["host"].trim()
            val peer = server.port("peerPort")
            val qwdtt = DeployConfig.link(org.json.JSONObject().put("type", "qwdtt").put("name", name).put("server", host)
                .put("server_port", peer).put("password", password).put("hashes", org.json.JSONArray(hashes)).apply {
                    if(rawPort>0) put("raw_port",rawPort) else server["rawPort"].toIntOrNull()?.let { put("raw_port",it) }
                    if(directPort>0) put("direct_port",directPort) else server["directPort"].toIntOrNull()?.let { put("direct_port",it) }
                    if(diagKey.isNotBlank()) put("diag_key",diagKey)
                })
            // wdtt://<server>:<dtls_port>:<wg_port>:<local_port>:<password>:<vk_hash>
            val wdtt = "wdtt://$host:$peer:${server["wgPort"].ifBlank { "56001" }}:9000:${LinkCodec.percentEncodeAll(password)}:${hashes.joinToString(",")}"
            return qwdtt to wdtt
        }
    }
}
