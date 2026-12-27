package app.rawline.mobile.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.viewModels
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import app.rawline.mobile.R
import app.rawline.mobile.SagerNet
import app.rawline.mobile.deploy.DeployServer
import app.rawline.mobile.deploy.DeployStore
import app.rawline.mobile.deploy.MrttMonitoring
import app.rawline.mobile.deploy.QwdttAdmin
import app.rawline.mobile.deploy.SshSessions
import app.rawline.mobile.utils.ru
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** «Мониторинг и журнал» of an MRTT 2.7 server: its load every three seconds while the screen is shown, and its last log lines. */
class MrttMonitoringActivity : ServerScreenActivity() {
    private val ui by lazy { ServerUi(this) }
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var log: TextView
    private lateinit var logButton: TextView
    private lateinit var copyLog: View
    private lateinit var server: DeployServer
    private lateinit var admin: QwdttAdmin
    private val bars = HashMap<String, Pair<TextView, ProgressBar>>()
    private val values = HashMap<String, TextView>()
    private var polling: Job? = null
    private val shown by viewModels<Shown>()

    /** What the screen shows, for its next copy after a rotation. The log stays in memory only: it holds addresses of clients. */
    class Shown : ViewModel() {
        var state: MrttMonitoring? = null
        var rates = false
        var answeredAt = 0L
        var log: List<String>? = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(MobilePalette.background))
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(MobilePalette.screen) }
        val toolbar = Toolbar(this).apply {
            setTitleTextColor(MobilePalette.text); setNavigationIcon(R.drawable.baseline_arrow_back_24); setNavigationOnClickListener { finish() }
            title = ru("Мониторинг и журнал")
        }
        toolbar.menu.add(ru("Обновить")).setIcon(R.drawable.ic_mobile_refresh).setShowAsActionFlags(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            .setOnMenuItemClickListener { poll(); true }
        val content = ui.column().apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(24)) }
        progress = ProgressBar(this).apply { isIndeterminate = true; visibility = View.GONE }
        status = ui.text("", 14f, MobilePalette.muted).apply { visibility = View.GONE; setPadding(ui.dp(6), ui.dp(8), ui.dp(6), ui.dp(4)) }
        content.addView(progress); content.addView(status)
        content.addView(ui.section(ru("Сервер")))
        content.addView(ui.card().apply {
            usage(this, "cpu", ru("Процессор")); usage(this, "memory", ru("Память")); usage(this, "disk", ru("Диск"))
            stats(this, "host_uptime" to ru("VPS работает"), "uptime" to ru("MRTT работает"))
        })
        content.addView(ui.section(ru("Подключения")))
        content.addView(ui.card().apply {
            stats(this, "devices" to ru("Устройства в сети"), "connections" to ru("Потоки клиентов"))
            stats(this, "configs" to ru("Действующие конфиги"), "server_memory" to ru("Память MRTT"))
        })
        content.addView(ui.section(ru("Трафик")))
        content.addView(ui.card().apply {
            stats(this, "tunnel_down_bps" to ru("Клиентам"), "tunnel_up_bps" to ru("От клиентов"))
            stats(this, "net_in_bps" to ru("VPS принимает"), "net_out_bps" to ru("VPS отправляет"))
            stats(this, "tunnel_down" to ru("Клиентам с запуска"), "tunnel_up" to ru("От клиентов с запуска"))
        })
        content.addView(ui.section(ru("Журнал сервера")))
        content.addView(ui.card().apply {
            logButton = ui.button(ru("Показать журнал")) { loadLog() }
            copyLog = ui.copyButton(ru("Копировать")) { SagerNet.trySetPrimaryClip(log.text.toString()) }.apply { visibility = View.GONE }
            addView(LinearLayout(context).apply {
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(logButton, LinearLayout.LayoutParams(0, -2, 1f))
                addView(copyLog, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
            })
            log = ui.text(ru("Последние строки, новые сверху"), 13f, MobilePalette.muted).apply { setPadding(0, ui.dp(10), 0, 0); setTextIsSelectable(true) }
            addView(log)
        })
        root.addView(toolbar)
        root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(content) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()); view.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
        shown.state?.let { render(it, shown.rates) }
        shown.log?.let(::showLog)
        val id = intent.getStringExtra("server") ?: return finish()
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { runCatching { DeployStore.all().firstOrNull { it.id == id } }.getOrNull() }
            if (loaded == null) { finish(); return@launch }
            server = loaded; admin = QwdttAdmin(loaded); toolbar.subtitle = loaded["host"]
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) poll()
        }
    }

    override fun onResume() { super.onResume(); poll() }

    override fun onPause() { polling?.cancel(); polling = null; super.onPause() }

    /** The connection ends with the screen, also when the app goes to the background; only a rotation keeps it. */
    override fun onStop() {
        if (!isChangingConfigurations && this::server.isInitialized) SshSessions.close(server)
        super.onStop()
    }

    private fun usage(parent: LinearLayout, key: String, title: String) {
        val row = LinearLayout(this)
        val value = ui.text("…", 14f, MobilePalette.muted).apply { gravity = android.view.Gravity.END }
        row.addView(ui.text(title, 15f, bold = true)); row.addView(value, LinearLayout.LayoutParams(0, -2, 1f))
        val bar = MobileProgress.bar(this)
        parent.addView(row)
        parent.addView(bar, LinearLayout.LayoutParams(-1, ui.dp(8)).apply { topMargin = ui.dp(6); bottomMargin = ui.dp(12) })
        bars[key] = value to bar
    }

    private fun stats(parent: LinearLayout, vararg cells: Pair<String, String>) = parent.addView(LinearLayout(this).apply {
        setPadding(0, ui.dp(4), 0, ui.dp(6))
        for ((key, title) in cells) {
            val cell = ui.stat(title, "…")
            values[key] = cell.getChildAt(1) as TextView
            addView(cell, LinearLayout.LayoutParams(0, -2, 1f))
        }
    })

    private fun message(text: String) { status.text = text; status.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE }

    /** Stops at the first failure: a lost server is asked again by the button or on the next visit, not logged into for ever. */
    private fun poll() {
        if (!this::admin.isInitialized || polling?.isActive == true) return
        message(""); progress.visibility = View.VISIBLE
        polling = lifecycleScope.launch {
            try {
                while (true) {
                    val answer = withContext(Dispatchers.IO) { runCatching { admin.monitoring() } }
                    progress.visibility = View.GONE
                    show(answer.getOrElse { message(it.message?.let(::ru) ?: it.javaClass.simpleName); return@launch })
                    delay(3_000)
                }
            } finally { progress.visibility = View.GONE }
        }
    }

    private fun loadLog() {
        if (!this::admin.isInitialized) return
        logButton.isEnabled = false
        lifecycleScope.launch {
            val answer = withContext(Dispatchers.IO) { runCatching { admin.serverLog() } }
            logButton.isEnabled = true
            answer.onSuccess(::showLog).onFailure { message(it.message?.let(::ru) ?: it.javaClass.simpleName) }
        }
    }

    internal fun showLog(lines: List<String>) {
        shown.log = lines
        logButton.text = ru("Обновить журнал")
        log.text = if (lines.isEmpty()) ru("Журнал пуст") else lines.joinToString("\n")
        log.typeface = if (lines.isEmpty()) android.graphics.Typeface.DEFAULT else android.graphics.Typeface.MONOSPACE
        copyLog.visibility = if (lines.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun fill(key: String, share: Double, text: String) {
        val (value, bar) = bars.getValue(key)
        value.text = text
        bar.progress = (share.coerceIn(0.0, 1.0) * 100).toInt()
        bar.progressTintList = if (share >= .9) ColorStateList.valueOf(android.graphics.Color.rgb(232, 120, 112)) else null
    }

    internal fun show(state: MrttMonitoring) {
        // The server counts the rates between two requests less than a minute apart: the first answer has none.
        val now = android.os.SystemClock.elapsedRealtime()
        shown.rates = shown.answeredAt > 0 && now - shown.answeredAt < 60_000
        shown.answeredAt = now
        shown.state = state
        message("")
        render(state, shown.rates)
    }

    private fun render(state: MrttMonitoring, rates: Boolean) {
        val load = ru("ядер: ${state.cores} · нагрузка ${state.load}")
        fill("cpu", if (rates) state.cpuPercent / 100 else 0.0, (if (rates) "%.0f%%".format(state.cpuPercent) else "…") + " · " + load)
        fill("memory", state.memoryShare, "${ui.bytes(state.memoryUsed)} / ${ui.bytes(state.memoryTotal)}")
        fill("disk", state.diskShare, "${ui.bytes(state.diskUsed)} / ${ui.bytes(state.diskTotal)}")
        fun set(key: String, text: String) { values.getValue(key).text = text }
        set("host_uptime", uptime(state.hostUptime)); set("uptime", uptime(state.uptime))
        set("devices", state.devices.toString()); set("connections", state.connections.toString())
        set("configs", "${state.activeConfigs} / ${state.configs}"); set("server_memory", ui.bytes(state.serverMemory))
        for ((key, bytes) in state.rates) set(key, if (rates) "%.1f ".format(MrttMonitoring.megabits(bytes)) + ru("Мбит/с") else "…")
        set("tunnel_down", ui.bytes(state.tunnelDown)); set("tunnel_up", ui.bytes(state.tunnelUp))
    }

    private fun uptime(seconds: Long) = MrttMonitoring.uptime(seconds).joinToString(" ") { (value, unit) -> "$value ${ru(unit)}" }
}
