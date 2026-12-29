package app.rawline.mobile.ui

import app.rawline.mobile.utils.ru

import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import app.rawline.mobile.R
import app.rawline.mobile.deploy.DeployManager
import app.rawline.mobile.deploy.DeployStore
import app.rawline.mobile.deploy.OutboundProfileForms
import app.rawline.mobile.deploy.OutboundServerSnapshot
import app.rawline.mobile.deploy.ProxyKind
import app.rawline.mobile.deploy.SshCredentials
import app.rawline.mobile.deploy.WdttPlusExit
import app.rawline.mobile.deploy.externalProxyCredentialsIssue
import app.rawline.mobile.deploy.friendlyDeployError
import app.rawline.mobile.deploy.isValidPublicHost
import app.rawline.mobile.deploy.localProxyCredentialsIssue
import app.rawline.mobile.deploy.tunInterfaceNameIssue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** «Выходной IP и прокси» of WDTT Plus: where the server's clients leave to the internet. */
class WdttPlusExitActivity : ServerScreenActivity() {
    private val ui by lazy { ServerUi(this) }
    private lateinit var body: LinearLayout
    private lateinit var exit: WdttPlusExit
    private var snapshot: OutboundServerSnapshot? = null
    private var busy = false
    private var running = ""
    private var step = ""
    private var result = ""
    private var failed = false
    private var pendingConfig: EditText? = null
    private var trustDialog: android.app.Dialog? = null

    override fun onDestroy() {
        // The connection waits for the answer; without the screen it is a refusal.
        trustDialog?.dismiss()
        super.onDestroy()
    }

    private val pickConfig = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val text = runCatching { contentResolver.openInputStream(uri)?.use { it.readBytes().take(64 * 1024).toByteArray().decodeToString() } }.getOrNull()
        pendingConfig?.setText(text.orEmpty())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(MobilePalette.background))
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(MobilePalette.screen) }
        val toolbar = Toolbar(this).apply {
            setTitleTextColor(MobilePalette.text); setNavigationIcon(R.drawable.baseline_arrow_back_24); setNavigationOnClickListener { finish() }
            title = ru("Выходной IP и прокси")
        }
        toolbar.menu.add(ru("Загрузить настройки")).setIcon(R.drawable.ic_mobile_refresh).setShowAsActionFlags(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            .setOnMenuItemClickListener { load(); true }
        body = ui.column().apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(24)) }
        root.addView(toolbar)
        root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()); view.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
        val id = intent.getStringExtra("server") ?: return finish()
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { runCatching { DeployStore.all().firstOrNull { it.id == id } }.getOrNull() }
            if (loaded == null) { finish(); return@launch }
            exit = WdttPlusExit(applicationContext, loaded); toolbar.subtitle = loaded["host"]; load()
        }.holdFirstFrame(window.decorView)
    }

    private fun load() {
        if (!this::exit.isInitialized) return
        run(ru("Читаю настройки выходного IP")) { exit.summary(exit.snapshot()) }
    }

    /**
     * WDTT Plus's runOutboundAction: modes that switch the route first check the server has no conflicting route,
     * and every action ends by re-reading the server and warning about anything left half set up.
     */
    private fun run(label: String, preflight: Boolean = false, action: suspend () -> String) {
        if (busy || !this::exit.isInitialized) return
        busy = true; running = label; step = ""; result = ""; failed = false; render()
        val onProgress: (Float, String) -> Unit = { _, text -> runOnUiThread { step = text; render() } }
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO + DeployManager.progress.asContextElement(onProgress) + DeployManager.trust.asContextElement(::askTrust)) {
                runCatching {
                    if (preflight) exit.snapshot().also { snapshot = it }.routeConflictMessage?.let { return@runCatching ru("Установка остановлена. $it") }
                    val text = action().ifBlank { ru("$label: готово") }
                    val after = runCatching { exit.snapshot() }.getOrNull()
                    if (after != null) snapshot = after
                    val warning = if (after == null) ru("Действие завершено, но обновить состояние сервера не удалось.") else exit.warning(after)
                    listOfNotNull(text, warning?.let { ru("Проверьте сервер: $it") }).joinToString("\n")
                }
            }
            busy = false
            outcome.onSuccess { result = it }.onFailure { result = friendlyDeployError(it, ru("выходной IP")); failed = true }
            render()
        }
    }

    /** Called from the connection's own thread, which waits for the answer. */
    private fun askTrust(text: String): Boolean {
        val answer = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        runOnUiThread {
            if (isFinishing || isDestroyed) { answer.offer(false); return@runOnUiThread }
            trustDialog = MobileAlertDialogBuilder(this).setTitle(ru("Ключ сервера SSH")).setMessage(ru(text))
                .setPositiveButton(ru("Доверять")) { _, _ -> answer.offer(true) }
                .setNegativeButton(android.R.string.cancel) { _, _ -> answer.offer(false) }
                .setOnDismissListener { answer.offer(false) }.show()
        }
        return answer.poll(120, java.util.concurrent.TimeUnit.SECONDS) == true
    }

    private fun confirm(message: String, action: () -> Unit) {
        MobileAlertDialogBuilder(this).setTitle(message).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(ru("Продолжить")) { _, _ -> action() }.show()
    }

    private fun render() {
        body.removeAllViews()
        body.addView(ui.card().apply {
            val s = snapshot
            addView(ui.text(ru("Текущий выход"), 14f, MobilePalette.muted))
            addView(ui.text(s?.modeLabel ?: ru("не загружен"), 20f, bold = true))
            s?.routeConflictMessage?.let { addView(ui.text(it, 14f, android.graphics.Color.rgb(232, 170, 80)).apply { setPadding(0, ui.dp(8), 0, 0) }) }
            addView(LinearLayout(context).apply {
                setPadding(0, ui.dp(12), 0, 0)
                addView(ui.button(ru("Статус")) { run(ru("Проверяю текущий выход WDTT")) { exit.status() } }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = ui.dp(8) })
                addView(ui.button(ru("Диагностика")) { run(ru("Собираю диагностику выхода WDTT")) { exit.diagnostics() } }, LinearLayout.LayoutParams(0, -2, 1f))
            })
            addView(ui.button(ru("Вернуть прямой выход"), primary = true) { run(ru("Возвращаю прямой выход WDTT")) { exit.direct() } }
                .apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(8) } })
        })
        if (busy || result.isNotEmpty()) body.addView(ui.card().apply {
            addView(ui.text(running, 16f, bold = true))
            if (busy) {
                addView(ProgressBar(context).apply { isIndeterminate = true })
                if (step.isNotEmpty()) addView(ui.text(step, 14f, MobilePalette.muted))
            } else addView(ui.text(result, 13f, if (failed) android.graphics.Color.rgb(232, 110, 100) else MobilePalette.text, mono = true).apply { setTextIsSelectable(true) })
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(12) })
        body.addView(ui.section(ru("Куда выпускать клиентов")))
        val forms = snapshot?.let(exit::forms) ?: OutboundProfileForms("", "", "", "", "", "", "", "", "", "", "", "", "", "", "", "")
        listOf<Triple<String, String, () -> Unit>>(
            Triple(ru("Прокси на этом VPS"), ru("SOCKS5 3proxy на этом сервере"), { localProxy(forms) }),
            Triple(ru("Внешний TCP-прокси"), ru("SOCKS5 или HTTP через redsocks"), { externalProxy(forms) }),
            Triple(ru("Существующий TUN-интерфейс"), ru("Выход через уже запущенный VPN на сервере"), { tun(forms) }),
            Triple(ru("Другой сервер"), ru("WireGuard через второй VPS"), { vps(forms) }),
            Triple(ru("Бесплатный WARP"), ru("Cloudflare WARP через wgcf"), { warp() }),
            Triple(ru("VPN/WireGuard-файл"), ru("Свой конфиг WireGuard"), { wireGuardFile(forms) }),
        ).forEach { (name, hint, open) ->
            body.addView(ui.tile(name, hint, R.drawable.ic_mobile_arrow_forward) { if (!busy) open() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(8) })
        }
    }

    private fun sheet(title: String, fill: (LinearLayout, MobileSheetDialog) -> Unit) {
        val sheet = MobileSheetDialog(this)
        val content = ui.column(20).apply { setBackgroundColor(MobilePalette.surface) }
        content.addView(ui.text(title, 22f, bold = true))
        fill(content, sheet)
        sheet.setContentView(ScrollView(MobilePalette.scrollContext(this)).apply { addView(content) }); sheet.show()
    }

    private fun field(parent: LinearLayout, label: String, value: String, number: Boolean = false, secret: Boolean = false): EditText {
        return ui.field(parent, label, value, number, secret)
    }

    private fun actions(parent: LinearLayout, vararg buttons: Pair<String, () -> Unit>) {
        buttons.toList().chunked(2).forEach { row ->
            parent.addView(LinearLayout(this).apply {
                setPadding(0, ui.dp(10), 0, 0)
                row.forEachIndexed { index, (label, click) ->
                    addView(ui.button(label, primary = label == buttons.first().first, danger = label.startsWith(ru("Удалить"))) { click() },
                        LinearLayout.LayoutParams(0, -2, 1f).apply { if (index == 0 && row.size > 1) marginEnd = ui.dp(8) })
                }
            })
        }
    }

    private fun error(parent: LinearLayout): TextView = ui.text("", 14f, android.graphics.Color.rgb(232, 110, 100)).also { parent.addView(it) }

    private fun localProxy(forms: OutboundProfileForms) = sheet(ru("Прокси на этом VPS")) { body, sheet ->
        body.addView(ui.text(ru("Устанавливает SOCKS5 на этом сервере. Клиенты WDTT выходят как обычно, а прокси можно использовать отдельно."), 14f, MobilePalette.muted))
        val port = field(body, ru("Порт SOCKS5"), forms.localProxyPort.ifBlank { "1080" }, number = true)
        val login = field(body, ru("Логин"), forms.localProxyLogin)
        val password = field(body, ru("Пароль"), forms.localProxyPassword, secret = true)
        val problem = error(body)
        fun values(): Triple<Int, String, String>? {
            val p = port.text.toString().toIntOrNull()
            val issue = if (p == null || p !in 1..65533) ru("Порт SOCKS5 должен быть от 1 до 65533.") else localProxyCredentialsIssue(login.text.toString(), password.text.toString())
            problem.text = issue.orEmpty()
            return if (issue == null) Triple(p!!, login.text.toString(), password.text.toString()) else null
        }
        actions(body,
            ru("Установить") to { values()?.let { (p, l, w) -> sheet.dismiss(); run(ru("Устанавливаю прокси на этом сервере")) {
                exit.installLocal(forms.copy(localProxyPort = p.toString(), localProxyLogin = l, localProxyPassword = w), p, l, w) } } },
            ru("Проверить") to { values()?.let { (p, l, w) -> sheet.dismiss(); run(ru("Проверяю прокси на этом сервере")) { exit.checkLocal(p, l, w) } } },
            ru("Остановить") to { sheet.dismiss(); run(ru("Останавливаю прокси на этом сервере")) { exit.stopLocal() } },
            ru("Удалить") to { confirm(ru("Удалить прокси с этого сервера?")) { sheet.dismiss(); run(ru("Удаляю прокси с этого сервера")) { exit.removeLocal() } } },
        )
    }

    private fun externalProxy(forms: OutboundProfileForms) = sheet(ru("Внешний TCP-прокси")) { body, sheet ->
        body.addView(ui.text(ru("TCP-трафик клиентов WDTT пойдёт через указанный прокси, остальной трафик сервера не меняется."), 14f, MobilePalette.muted))
        var kind = ProxyKind.entries.firstOrNull { it.name == forms.externalProxyKindName } ?: ProxyKind.Socks5
        val kinds = LinearLayout(this).apply { setPadding(0, ui.dp(12), 0, 0) }
        fun drawKinds() {
            kinds.removeAllViews()
            ProxyKind.entries.forEach { option ->
                kinds.addView(ui.button(option.label, primary = option == kind) { kind = option; drawKinds() },
                    LinearLayout.LayoutParams(0, -2, 1f).apply { if (option == ProxyKind.Socks5) marginEnd = ui.dp(8) })
            }
        }
        drawKinds(); body.addView(kinds)
        val host = field(body, ru("Адрес прокси"), forms.externalProxyHost)
        val port = field(body, ru("Порт"), forms.externalProxyPort, number = true)
        val login = field(body, ru("Логин (необязательно)"), forms.externalProxyLogin)
        val password = field(body, ru("Пароль"), forms.externalProxyPassword, secret = true)
        val problem = error(body)
        fun ok(): Boolean {
            val p = port.text.toString().toIntOrNull()
            val issue = when {
                !host.text.toString().trim().isValidPublicHost() -> ru("Укажите домен или IPv4 прокси без схемы и порта.")
                p == null || p !in 1..65535 -> ru("Порт прокси должен быть от 1 до 65535.")
                else -> externalProxyCredentialsIssue(login.text.toString(), password.text.toString())
            }
            problem.text = issue.orEmpty(); return issue == null
        }
        val h = { host.text.toString().trim() }; val p = { port.text.toString().toInt() }
        actions(body,
            ru("Включить") to { if (ok()) { sheet.dismiss(); val k = kind; val (l, w) = login.text.toString() to password.text.toString()
                run(ru("Проверяю и включаю внешний TCP-прокси"), preflight = true) {
                    exit.enableExternal(forms.copy(externalProxyKindName = k.name, externalProxyHost = h(), externalProxyPort = p().toString(),
                        externalProxyLogin = l, externalProxyPassword = w), k, h(), p(), l, w)
                } } },
            ru("Проверить") to { if (ok()) { sheet.dismiss(); val k = kind; val (l, w) = login.text.toString() to password.text.toString()
                run(ru("Проверяю доступность внешнего TCP-прокси")) { exit.checkExternal(k, h(), p(), l, w) } } },
            ru("Удалить") to { confirm(ru("Удалить настройки внешнего TCP-прокси?")) { sheet.dismiss(); run(ru("Удаляю настройки внешнего TCP-прокси")) { exit.deleteExternal() } } },
        )
    }

    private fun tun(forms: OutboundProfileForms) = sheet(ru("Существующий TUN-интерфейс")) { body, sheet ->
        body.addView(ui.text(ru("Клиенты WDTT выйдут через интерфейс VPN, который уже работает на сервере. Если он упадёт, трафик клиентов блокируется, а не уходит напрямую."), 14f, MobilePalette.muted))
        val name = field(body, ru("Имя интерфейса"), forms.tunInterface)
        val found = ui.column(); body.addView(found)
        val problem = error(body)
        body.addView(ui.text(ru("Найти интерфейсы на сервере"), 15f, ui.accent).apply {
            setPadding(0, ui.dp(10), 0, 0)
            setOnClickListener {
                found.removeAllViews(); found.addView(ProgressBar(context).apply { isIndeterminate = true })
                lifecycleScope.launch {
                    val list = withContext(Dispatchers.IO) { runCatching { exit.tunCandidates() } }
                    found.removeAllViews()
                    list.onFailure { problem.text = friendlyDeployError(it, ru("поиск интерфейсов")) }.onSuccess { items ->
                        if (items.isEmpty()) found.addView(ui.text(ru("Подходящих интерфейсов не найдено."), 14f, MobilePalette.muted))
                        items.forEach { item ->
                            found.addView(ui.text("${item.name} · ${if (item.isUp) ru("работает") else ru("остановлен")}", 15f).apply {
                                setPadding(0, ui.dp(8), 0, ui.dp(8)); setOnClickListener { name.setText(item.name) }
                            })
                        }
                    }
                }
            }
        })
        actions(body,
            ru("Включить") to {
                val value = name.text.toString().trim()
                val issue = tunInterfaceNameIssue(value); problem.text = issue.orEmpty()
                if (issue == null) { sheet.dismiss(); run(ru("Включаю выход через TUN-интерфейс"), preflight = true) { exit.enableTun(forms.copy(tunInterface = value), value) } }
            },
            ru("Проверить") to { sheet.dismiss(); run(ru("Проверяю выход через TUN-интерфейс")) { exit.checkTun() } },
            ru("Удалить") to { confirm(ru("Удалить настройку TUN-выхода?")) { sheet.dismiss(); run(ru("Удаляю настройку TUN-выхода")) { exit.deleteTun() } } },
        )
    }

    private fun vps(forms: OutboundProfileForms) = sheet(ru("Другой сервер")) { body, sheet ->
        body.addView(ui.text(ru("На втором VPS ставится WireGuard, и клиенты WDTT выходят в интернет с его IP. Пароль второго сервера нужен только на время настройки и нигде не сохраняется."), 14f, MobilePalette.muted))
        val host = field(body, ru("Адрес второго VPS"), forms.wireGuardExitHost)
        val sshPort = field(body, ru("SSH-порт"), forms.wireGuardExitSshPort.ifBlank { "22" }, number = true)
        val user = field(body, ru("SSH-логин"), forms.wireGuardExitUser.ifBlank { "root" })
        val password = field(body, ru("SSH-пароль"), "", secret = true)
        val wgPort = field(body, ru("Порт WireGuard"), forms.wireGuardExitPort.ifBlank { "51820" }, number = true)
        val problem = error(body)
        fun target(needWg: Boolean): List<Any>? {
            val sp = sshPort.text.toString().toIntOrNull(); val wp = wgPort.text.toString().toIntOrNull()
            val issue = when {
                !host.text.toString().trim().isValidPublicHost() -> ru("Укажите домен или IPv4 второго VPS без схемы и порта.")
                sp == null || sp !in 1..65535 -> ru("SSH-порт должен быть от 1 до 65535.")
                user.text.isBlank() -> ru("Укажите SSH-логин второго VPS.")
                password.text.isEmpty() -> ru("Введите SSH-пароль второго VPS.")
                needWg && (wp == null || wp !in 1..65535) -> ru("Порт WireGuard должен быть от 1 до 65535.")
                else -> null
            }
            problem.text = issue.orEmpty()
            return if (issue == null) listOf(host.text.toString().trim(), sp!!, user.text.toString().trim(), SshCredentials(password.text.toString()), wp ?: 0) else null
        }
        actions(body,
            ru("Настроить") to { target(true)?.let { (h, sp, u, c, wp) -> sheet.dismiss()
                run(ru("Настраиваю WireGuard-выход через другой сервер"), preflight = true) {
                    exit.installVps(forms.copy(wireGuardExitHost = h as String, wireGuardExitSshPort = sp.toString(), wireGuardExitUser = u as String,
                        wireGuardExitPort = wp.toString()), h, sp as Int, u, c as SshCredentials, wp as Int)
                } } },
            ru("Проверить") to { sheet.dismiss(); run(ru("Проверяю выход через другой сервер")) { exit.checkWireGuard("wireguard_vps") } },
            ru("Удалить") to { target(false)?.let { (h, sp, u, c) -> confirm(ru("Удалить выход через другой сервер?")) { sheet.dismiss()
                run(ru("Удаляю выход через другой сервер")) { exit.deleteVps(h as String, sp as Int, u as String, c as SshCredentials) } } } },
        )
    }

    private fun warp() = sheet(ru("Бесплатный WARP")) { body, sheet ->
        body.addView(ui.text(ru("Клиенты WDTT выходят через Cloudflare WARP. Сервер сам следит за соединением и перезапускает его при сбое."), 14f, MobilePalette.muted))
        val mtu = field(body, "MTU", snapshot?.warpMtu?.ifBlank { null } ?: "1280", number = true)
        val problem = error(body)
        actions(body,
            ru("Установить / восстановить") to {
                val value = mtu.text.toString().toIntOrNull()
                if (value == null || value !in 1280..1500) problem.text = ru("MTU WARP должен быть от 1280 до 1500.")
                else { sheet.dismiss(); run(ru("Устанавливаю и проверяю бесплатный WARP"), preflight = true) { exit.installWarp(value) } }
            },
            ru("Проверить") to { sheet.dismiss(); run(ru("Проверяю бесплатный WARP")) { exit.checkWireGuard("warp_free") } },
            ru("Перезапустить") to { sheet.dismiss(); run(ru("Перезапускаю и проверяю бесплатный WARP")) { exit.restartWarp() } },
            ru("Обновить wgcf") to { sheet.dismiss(); run(ru("Проверяю обновление wgcf")) { exit.updateWgcf() } },
            ru("Сбросить регистрацию") to { confirm(ru("Сбросить регистрацию WARP?")) { sheet.dismiss(); run(ru("Сбрасываю регистрацию WARP")) { exit.resetWarp() } } },
            ru("Удалить") to { confirm(ru("Удалить бесплатный WARP?")) { sheet.dismiss(); run(ru("Удаляю бесплатный WARP и возвращаю прямой выход")) { exit.deleteWarp() } } },
        )
    }

    private fun wireGuardFile(forms: OutboundProfileForms) = sheet(ru("VPN/WireGuard-файл")) { body, sheet ->
        body.addView(ui.text(ru("Конфиг WireGuard применяется только к клиентам WDTT. Опасные команды из файла убираются перед загрузкой."), 14f, MobilePalette.muted))
        val config = field(body, ru("Конфиг"), forms.importedWireGuardConfig).apply {
            isSingleLine = false; minLines = 6; gravity = Gravity.TOP; typeface = android.graphics.Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val problem = error(body)
        body.addView(ui.text(ru("Выбрать файл"), 15f, ui.accent).apply {
            setPadding(0, ui.dp(10), 0, 0); setOnClickListener { pendingConfig = config; pickConfig.launch(arrayOf("*/*")) }
        })
        actions(body,
            ru("Включить") to {
                val text = config.text.toString()
                exit.validateWireGuard(text).onFailure { problem.text = ru("Ошибка VPN/WireGuard-файла: ${it.message}") }.onSuccess {
                    sheet.dismiss(); run(ru("Включаю VPN/WireGuard-выход из файла"), preflight = true) { exit.enableWireGuardFile(forms.copy(importedWireGuardConfig = text), text) }
                }
            },
            ru("Проверить файл") to {
                problem.text = exit.validateWireGuard(config.text.toString()).fold({ ru("Файл подходит.") }, { ru("Ошибка VPN/WireGuard-файла: ${it.message}") })
            },
            ru("Проверить сервер") to { sheet.dismiss(); run(ru("Проверяю установленный VPN/WireGuard-выход")) { exit.checkWireGuard("imported_wg") } },
            ru("Удалить") to { confirm(ru("Удалить VPN/WireGuard-файл с сервера?")) { sheet.dismiss(); run(ru("Удаляю VPN/WireGuard-файл")) { exit.deleteWireGuardFile() } } },
        )
    }
}
