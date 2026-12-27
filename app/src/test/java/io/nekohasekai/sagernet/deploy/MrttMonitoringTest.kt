package app.rawline.mobile.deploy

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class MrttMonitoringTest {
    @Test fun readsTheAnswer() {
        val state = MrttMonitoring(JSONObject("""{"cpu_percent":37.4,"cpu_cores":2,"load":"0.42","mem_total":1000,"mem_available":250,
            "disk_total":0,"disk_free":0,"devices":3,"configs":7,"active_configs":6,"tunnel_down_bps":1250000,"tunnel_up":9}"""))
        assertEquals(37.4, state.cpuPercent, 1e-9)
        assertEquals("0.42", state.load)
        assertEquals(.75, state.memoryShare, 1e-9)
        assertEquals(0.0, state.diskShare, 1e-9)
        assertEquals(listOf(3, 7, 6), listOf(state.devices, state.configs, state.activeConfigs))
        assertEquals(10.0, MrttMonitoring.megabits(state.rates.getValue("tunnel_down_bps")), 1e-9)
        assertEquals(0.0, state.rates.getValue("net_in_bps"), 1e-9)
        assertEquals(9L, state.tunnelUp)
    }

    @Test fun impossibleNumbersStayAboveZero() {
        val state = MrttMonitoring(JSONObject("""{"mem_total":10,"mem_available":20,"disk_total":10,"disk_free":20,"uptime":-5,"host_uptime":-5}"""))
        assertEquals(listOf(0L, 0L, 0L, 0L), listOf(state.memoryUsed, state.diskUsed, state.uptime, state.hostUptime))
    }

    @Test fun uptimeKeepsTwoUnits() {
        assertEquals(listOf(0L to "мин"), MrttMonitoring.uptime(59))
        assertEquals(listOf(1L to "ч", 1L to "мин"), MrttMonitoring.uptime(3_660))
        assertEquals(listOf(2L to "д", 3L to "ч"), MrttMonitoring.uptime(2 * 86_400 + 3 * 3_600 + 59))
    }

    @Test fun logIsNewestFirstWithoutSecrets() {
        val answer = JSONObject("""{"lines":["old","new hunter22"]}""")
        assertEquals(listOf("new [скрыто]", "old"), MrttMonitoring.log(answer, listOf("", "hunter22")))
        assertEquals(emptyList<String>(), MrttMonitoring.log(JSONObject(), listOf("x")))
    }
}
