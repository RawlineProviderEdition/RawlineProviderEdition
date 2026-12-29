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
    private fun numbers(vararg values: Int) = values.map { Option(it, it.toString()) }
    /** "max" is written to a profile as prefer_max ([wantsMax]): the first MAX account. */
    private val teams = listOf(Option(false, "Аккаунт VK"), Option("max", "Аккаунт MAX"), Option(true, "VK Teams (без аккаунта)"))
    private val tarvisFingerprints = listOf(Option("firefox", "Firefox"), Option("chrome", "Chrome"), Option("safari", "Safari"),
        Option("ios", "iOS"), Option("android", "Android"), Option("random", "Случайный"))

    val protocols = listOf(
        Protocol("qwdtt", "qWDTT", listOf(
            Field("prefer_teams", "Вход", teams, false, listOf("prefer_max")),
            Field("mode", "Режим туннеля", listOf(Option("wg", "WG"), Option("raw", "RAW")), "wg"),
            Field("turn_tcp", "Транспорт TURN", listOf(Option(false, "UDP"), Option(true, "TCP")), true, listOf("turn_transport")),
            Field("captcha_mode", "Обработка капчи", captcha, "auto"),
            Field("obfs", "Обфускация", listOf(Option("audio", "Аудио"), Option("video", "Видео"), Option("unified", "Аудио + видео")), "audio"),
            Field("go_dns", "DNS для VK", listOf(Option("yandex", "Яндекс"), Option("cloudflare", "Cloudflare"), Option("google", "Google"),
                Option("doh-yandex", "DoH Яндекс"), Option("doh-cloudflare", "DoH Cloudflare"), Option("doh-google", "DoH Google"),
                Option("operator", "DNS оператора")), "yandex"),
            Field("workers", "Потоки", numbers(9, 18, 27, 36, 45, 54), 9, listOf("workersPerHash"), "С одним хешем или VK Teams — не больше 27"),
        )),
        Protocol("wdttplus", "TARVIS (WDTT Plus)", listOf(
            Field("prefer_teams", "Вход", teams, false, listOf("prefer_max")),
            Field("engine", "Движок", listOf(Option("qwdtt", "qWDTT"), Option("wdttplus", "TARVIS (WDTT Plus)")), "qwdtt",
                hint = "Для ссылок wdtt:// старого формата"),
            Field("mode", "Режим qWDTT", listOf(Option("wg", "WG"), Option("raw", "RAW")), "wg", hint = "Когда профиль работает на движке qWDTT"),
            Field("captcha_mode", "Обработка капчи", captcha, "auto"),
            Field("tcp_only", "Транспорт", listOf(Option(false, "UDP и TCP"), Option(true, "Только TURN/TLS, TCP и MASQUE HTTP/2")), false),
            Field("vkcalls_preflight", "Проверка VK Calls", listOf(Option(true, "Перед подключением"), Option(false, "Не проверять")), true),
            Field("fingerprint", "Отпечаток TLS", tarvisFingerprints, "firefox"),
            Field("rt_masque", "Резерв WARP MASQUE", listOf(Option(false, "Выключен"), Option(true, "Включён (принимаю условия Cloudflare)")), false),
            Field("workers", "Потоки", numbers(9, 18, 27, 36, 54, 72, 108), 18, hint = "Предел сервера действует всегда"),
        )),
        Protocol("mrtt", "MRTT", listOf(
            Field("provider", "Вход", listOf(Option("vk", "Аккаунт VK"), Option("max", "Аккаунт MAX"), Option("teams", "VK Teams (без аккаунта)")), "vk",
                listOf("transport", "binding"), "Если ссылка не называет сервис и не несёт привязку"),
            Field("turn_transport", "Транспорт TURN", listOf(Option("udp", "UDP"), Option("tcp", "TCP")), "udp"),
            Field("srtp_mode", "Режим SRTP", srtp, "auto"),
            Field("workers", "Потоки", numbers(3, 6, 9, 12, 18, 24, 36, 50, 100), 9),
        )),
        Protocol("csqtt", "CSQTT", listOf(
            Field("prefer_teams", "Вход", teams, false, listOf("prefer_max")),
            Field("turn_transport", "Транспорт TURN", listOf(Option("udp", "UDP"), Option("tcp_tls", "TCP/TLS")), "udp", listOf("turn_tcp")),
            Field("srtp_mode", "Режим SRTP", srtp, "auto"),
            Field("obfs", "Обфускация", listOf(Option("unified", "Аудио + видео"), Option("audio", "Аудио"), Option("video", "Видео")), "unified"),
            Field("captcha_mode", "Обработка капчи", captcha, "auto"),
            Field("fingerprint", "Отпечаток TLS", listOf(Option("firefox", "Firefox"), Option("chrome", "Chrome"), Option("safari", "Safari"),
                Option("edge", "Edge"), Option("opera", "Opera")), "firefox"),
            Field("csqtt_version", "Версия", listOf(Option("2.5.0", "CSQTT 2.5.0"), Option("2.5.3", "CSQTTR 2.5.3"), Option("3.0.0", "CSQTTR 3.0"),
                Option("2.6.0", "CSQTT 2.6 (SanityProtocol)"), Option("2.1.9", "CSQTT 2.1.9")), "2.5.0", hint = "Если ссылка не называет версию"),
            Field("workers", "Потоки", numbers(5, 10, 20, 30, 40, 50, 100), 10),
            Field("dpi_split", "Дробление TCP/TLS", listOf(Option("off", "Выключено"), Option("light", "Лёгкое"), Option("medium", "Среднее"),
                Option("heavy", "Сильное")), "off", hint = "Для CSQTT 2.6 с транспортом TCP/TLS"),
        )),
        // The mode, the bond and the obfuscation must match the server: its link names them, so they are not offered here.
        Protocol("freeturn", "FreeTurn", listOf(
            Field("prefer_teams", "Вход", teams, false, listOf("prefer_max")),
            Field("relay_transport", "Транспорт TURN", listOf(Option("tcp", "TCP/TLS"), Option("udp", "UDP")), "tcp"),
            Field("threads", "Потоки", numbers(4, 8, 12, 16, 24, 32, 48, 64), 12),
            Field("streams_per_cred", "Потоков на учётку", numbers(4, 6, 8, 10, 12, 16, 24), 12),
            Field("dns_mode", "DNS клиента", listOf(Option("auto", "Автоматически"), Option("plain", "UDP/53"), Option("doh", "DNS-over-HTTPS")), "auto"),
        )),
        // The service and the channel come from the room itself; these are what a link may leave out.
        Protocol("olcrtc", "olcRTC", listOf(
            Field("dns", "DNS", listOf(Option("8.8.8.8:53", "Google (8.8.8.8)"), Option("1.1.1.1:53", "Cloudflare (1.1.1.1)"),
                Option("77.88.8.8:53", "Яндекс (77.88.8.8)"), Option("9.9.9.9:53", "Quad9 (9.9.9.9)")), "8.8.8.8:53"),
            Field("vp8-fps", "VP8: кадров/с", numbers(15, 24, 30, 45, 60, 90, 120), 60, hint = "Комнаты VK Teams, VK Calls, MTS Link и DION"),
            Field("vp8-batch", "VP8: кадров в пакете", numbers(8, 16, 32, 48, 64), 64),
            Field("fps", "SEI: кадров/с", numbers(15, 24, 30, 45, 60, 90, 120), 30),
            Field("batch", "SEI: кадров в пакете", numbers(8, 16, 32, 48, 64), 64),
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

    // A stored number comes back from JSON as another integer type.
    private fun offered(field: Field, value: Any?): Option? = field.options.firstOrNull {
        it.value == value || it.value is Int && value is Number && value.toLong() == it.value.toLong()
    }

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

    /** The default sign-in is the first MAX account. */
    fun max(kind: String): Boolean = value(kind, "prefer_teams") == "max"
    /** The same choice in a profile's JSON: its own prefer_max, or the default [apply] has filled in. */
    fun wantsMax(obj: JsonObject): Boolean = obj.bool("prefer_max") || obj["prefer_teams"]?.toString() == "max"

    fun isBuiltin(kind: String, key: String): Boolean = field(kind, key).let { it == null || value(kind, key) == it.builtin }
    /** Nothing in the protocol's set differs from the built-in values. */
    fun isBuiltin(kind: String): Boolean = find(kind)?.fields.orEmpty().all { isBuiltin(kind, it.key) }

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
