package app.rawline.mobile.outbound

import app.rawline.mobile.database.DataStore
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject

/**
 * The settings a relay profile takes when its link or subscription names none: one set per protocol, chosen in
 * «Режимы по умолчанию» (the desktop's Configs::RelayImportDefaults). They apply only while a document is imported
 * ([importing], ProfileImport.parse) and to profiles created by hand; a stored profile is never touched, and a
 * subscription update keeps the profile's own choice (NativeHashPolicy.preserve), so the user's choice always wins.
 */
object RelayImportDefaults {
    class Option(val value: Any, val label: String)
    class Field(val key: String, val title: String, val options: List<Option>, val builtin: Any,
                val aliases: List<String> = emptyList(), val hint: String = "")
    class Protocol(val kind: String, val title: String, val fields: List<Field>)

    private val captcha = listOf(Option("auto", "Автоматически, с окном браузера при неудаче"), Option("wv", "Окно браузера"), Option("rjs", "Автоматически"))
    private val srtp = listOf(Option("auto", "Автоматически"), Option("wrap", "WRAP-SRTP"), Option("dtls", "DTLS-SRTP"))
    private val teams = listOf(Option(false, "Аккаунт VK"), Option(true, "VK Teams (без аккаунта)"))
    private val tarvisFingerprints = listOf(Option("firefox", "Firefox"), Option("chrome", "Chrome"), Option("safari", "Safari"),
        Option("ios", "iOS"), Option("android", "Android"), Option("random", "Случайный"))

    val protocols = listOf(
        Protocol("qwdtt", "qWDTT", listOf(
            Field("prefer_teams", "Вход", teams, false),
            Field("mode", "Режим туннеля", listOf(Option("wg", "WG"), Option("raw", "RAW")), "wg"),
            Field("turn_tcp", "Транспорт TURN", listOf(Option(false, "UDP"), Option(true, "TCP")), true, listOf("turn_transport")),
            Field("captcha_mode", "Обработка капчи", captcha, "auto"),
            Field("obfs", "Обфускация", listOf(Option("audio", "Аудио"), Option("video", "Видео")), "audio"),
            Field("go_dns", "DNS для VK", listOf(Option("yandex", "Яндекс"), Option("cloudflare", "Cloudflare"), Option("google", "Google"),
                Option("doh-yandex", "DoH Яндекс"), Option("doh-cloudflare", "DoH Cloudflare"), Option("doh-google", "DoH Google"),
                Option("operator", "DNS оператора")), "yandex"),
        )),
        Protocol("wdttplus", "TARVIS (WDTT Plus)", listOf(
            Field("prefer_teams", "Вход", teams, false),
            Field("engine", "Движок", listOf(Option("qwdtt", "qWDTT"), Option("wdttplus", "TARVIS (WDTT Plus)")), "qwdtt",
                hint = "Для ссылок wdtt:// старого формата"),
            Field("mode", "Режим qWDTT", listOf(Option("wg", "WG"), Option("raw", "RAW")), "wg", hint = "Когда профиль работает на движке qWDTT"),
            Field("captcha_mode", "Обработка капчи", captcha, "auto"),
            Field("tcp_only", "Транспорт", listOf(Option(false, "UDP и TCP"), Option(true, "Только TURN/TLS, TCP и MASQUE HTTP/2")), false),
            Field("vkcalls_preflight", "Проверка VK Calls", listOf(Option(true, "Перед подключением"), Option(false, "Не проверять")), true),
            Field("fingerprint", "Отпечаток TLS", tarvisFingerprints, "firefox"),
            Field("rt_masque", "Резерв WARP MASQUE", listOf(Option(false, "Выключен"), Option(true, "Включён (принимаю условия Cloudflare)")), false),
        )),
        Protocol("mrtt", "MRTT", listOf(
            Field("provider", "Вход", listOf(Option("vk", "Аккаунт VK"), Option("max", "Аккаунт MAX"), Option("teams", "VK Teams (без аккаунта)")), "vk",
                listOf("transport", "binding"), "Если ссылка не называет сервис и не несёт привязку"),
            Field("turn_transport", "Транспорт TURN", listOf(Option("udp", "UDP"), Option("tcp", "TCP")), "udp"),
            Field("srtp_mode", "Режим SRTP", srtp, "auto"),
        )),
        Protocol("csqtt", "CSQTT", listOf(
            Field("prefer_teams", "Вход", teams, false),
            Field("turn_transport", "Транспорт TURN", listOf(Option("udp", "UDP"), Option("tcp_tls", "TCP/TLS")), "udp", listOf("turn_tcp")),
            Field("srtp_mode", "Режим SRTP", srtp, "auto"),
            Field("obfs", "Обфускация", listOf(Option("unified", "Универсальная"), Option("audio", "Аудио"), Option("video", "Видео")), "unified"),
            Field("captcha_mode", "Обработка капчи", captcha, "auto"),
            Field("fingerprint", "Отпечаток TLS", listOf(Option("firefox", "Firefox"), Option("chrome", "Chrome"), Option("safari", "Safari"),
                Option("edge", "Edge"), Option("opera", "Opera")), "firefox"),
            Field("csqtt_version", "Версия", listOf(Option("2.5.0", "CSQTT 2.5.0"), Option("2.5.3", "CSQTTR 2.5.3"), Option("2.1.9", "CSQTT 2.1.9")), "2.5.0",
                hint = "Если ссылка не называет версию"),
        )),
    )

    fun find(kind: String) = protocols.firstOrNull { it.kind == kind }
    private fun field(kind: String, key: String) = find(kind)?.fields?.firstOrNull { it.key == key }

    private fun stored(): JsonObject = runCatching { JsonInput.parseObjectOrNull(DataStore.relayImportDefaults) }.getOrNull() ?: JsonObject()

    /** The single choices of earlier versions, until the protocol's screen stores a set. */
    private fun legacy(kind: String, key: String): Any? = runCatching {
        when ("$kind.$key") {
            "qwdtt.prefer_teams" -> DataStore.relayDefaultQwdttAuth == "teams"
            "qwdtt.mode" -> DataStore.relayDefaultQwdttMode
            "wdttplus.prefer_teams" -> DataStore.relayDefaultWdttplusAuth == "teams"
            "wdttplus.mode" -> DataStore.relayDefaultWdttPlusMode
            "mrtt.provider" -> if (DataStore.relayDefaultMrttAuth == "teams") "teams" else "vk"
            "mrtt.turn_transport" -> if (DataStore.relayDefaultMrttTransport == "tcp_tls") "tcp" else "udp"
            "csqtt.turn_transport" -> DataStore.relayDefaultCsqttTransport
            "csqtt.srtp_mode" -> DataStore.relayDefaultCsqttSrtp
            else -> null
        }
    }.getOrNull()

    private fun storeLegacy(kind: String, key: String, value: Any) {
        when ("$kind.$key") {
            "qwdtt.prefer_teams" -> DataStore.relayDefaultQwdttAuth = if (value == true) "teams" else "vk"
            "qwdtt.mode" -> DataStore.relayDefaultQwdttMode = value.toString()
            "wdttplus.prefer_teams" -> DataStore.relayDefaultWdttplusAuth = if (value == true) "teams" else "vk"
            "wdttplus.mode" -> DataStore.relayDefaultWdttPlusMode = value.toString()
            // MAX has no earlier setting: the earlier one says VK, which a downgrade then uses.
            "mrtt.provider" -> DataStore.relayDefaultMrttAuth = if (value == "teams") "teams" else "vk"
            "mrtt.turn_transport" -> DataStore.relayDefaultMrttTransport = if (value == "tcp") "tcp_tls" else "udp"
            "csqtt.turn_transport" -> DataStore.relayDefaultCsqttTransport = value.toString()
            "csqtt.srtp_mode" -> DataStore.relayDefaultCsqttSrtp = value.toString()
        }
    }

    private fun offered(field: Field, value: Any?): Option? = field.options.firstOrNull { it.value == value }

    /** The chosen value, or the built-in one when nothing (valid) is chosen. */
    fun value(kind: String, key: String): Any? {
        val f = field(kind, key) ?: return null
        val chosen = stored().obj(kind)[key]
        offered(f, chosen)?.let { return it.value }
        offered(f, legacy(kind, key))?.let { return it.value }
        return f.builtin
    }
    fun text(kind: String, key: String): String = value(kind, key)?.toString().orEmpty()
    fun flag(kind: String, key: String): Boolean = value(kind, key) == true

    /** Stores a protocol's whole set at once; values outside a field's options are dropped. */
    fun store(kind: String, values: Map<String, Any>) {
        val protocol = find(kind) ?: return
        val all = stored()
        val set = JsonObject()
        for (f in protocol.fields) {
            val option = offered(f, values[f.key]) ?: continue
            set[f.key] = option.value
            storeLegacy(kind, f.key, option.value)
        }
        all[kind] = set
        DataStore.relayImportDefaults = all.toCompact()
    }

    /** A short line of the protocol's current choices, for the list of protocols. */
    fun summary(kind: String): String {
        val protocol = find(kind) ?: return ""
        val parts = protocol.fields.mapNotNull { f ->
            val current = value(kind, f.key)
            if (current == f.builtin) null else offered(f, current)?.let { f.title + ": " + it.label }
        }
        return if (parts.isEmpty()) "Стандартные параметры" else parts.joinToString(" · ")
    }

    private val depth = ThreadLocal.withInitial { 0 }
    val active: Boolean get() = depth.get() > 0

    /** Runs an import: relay profiles parsed in [block] fill what their source leaves out from the chosen defaults. */
    fun <T> importing(block: () -> T): T {
        depth.set(depth.get() + 1)
        try {
            return block()
        } finally {
            depth.set(depth.get() - 1)
        }
    }

    /** A copy of [obj] with what it leaves out filled in, during an import only. */
    fun apply(kind: String, obj: JsonObject): JsonObject {
        if (!active) return obj
        val protocol = find(kind) ?: return obj
        val result = obj.copy()
        for (f in protocol.fields) {
            if (result.contains(f.key) || f.aliases.any(result::contains)) continue
            result[f.key] = value(kind, f.key)
        }
        return result
    }
}
