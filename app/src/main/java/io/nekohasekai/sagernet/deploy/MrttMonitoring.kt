package app.rawline.mobile.deploy

import org.json.JSONObject

/** The load of an MRTT 2.7 server, its /admin/monitoring answer. Rates are bytes a second. */
class MrttMonitoring(o: JSONObject) {
    val cpuPercent = o.optDouble("cpu_percent", 0.0)
    val cores = o.optInt("cpu_cores")
    val load: String = o.optString("load")
    val memoryTotal = o.optLong("mem_total")
    val memoryUsed = (memoryTotal - o.optLong("mem_available")).coerceAtLeast(0)
    val diskTotal = o.optLong("disk_total")
    val diskUsed = (diskTotal - o.optLong("disk_free")).coerceAtLeast(0)
    val hostUptime = o.optLong("host_uptime").coerceAtLeast(0)
    val uptime = o.optLong("uptime").coerceAtLeast(0)
    val serverMemory = o.optLong("server_memory")
    val connections = o.optInt("connections")
    val devices = o.optInt("devices")
    val configs = o.optInt("configs")
    val activeConfigs = o.optInt("active_configs")
    val tunnelUp = o.optLong("tunnel_up")
    val tunnelDown = o.optLong("tunnel_down")
    val rates = listOf("tunnel_down_bps", "tunnel_up_bps", "net_in_bps", "net_out_bps").associateWith { o.optDouble(it, 0.0) }
    val memoryShare get() = share(memoryUsed, memoryTotal)
    val diskShare get() = share(diskUsed, diskTotal)

    companion object {
        const val OLD_SERVER = "Мониторинг есть на сервере MRTT 2.7 и новее. Обновите сервер."

        private fun share(used: Long, total: Long) = if (total <= 0) 0.0 else used.toDouble() / total

        fun megabits(bytesPerSecond: Double) = bytesPerSecond * 8 / 1_000_000

        /** The two largest units: days and hours, hours and minutes, or minutes. */
        fun uptime(seconds: Long): List<Pair<Long, String>> = when {
            seconds >= 86_400 -> listOf(seconds / 86_400 to "д", seconds % 86_400 / 3_600 to "ч")
            seconds >= 3_600 -> listOf(seconds / 3_600 to "ч", seconds % 3_600 / 60 to "мин")
            else -> listOf(seconds / 60 to "мин")
        }

        /** The newest lines first, without the secrets of this server. */
        fun log(answer: JSONObject, secrets: List<String>): List<String> {
            val lines = answer.optJSONArray("lines") ?: return emptyList()
            return List(lines.length()) { index ->
                secrets.filter(String::isNotBlank).fold(lines.optString(index)) { line, secret -> line.replace(secret, "[скрыто]") }
            }.asReversed()
        }
    }
}
