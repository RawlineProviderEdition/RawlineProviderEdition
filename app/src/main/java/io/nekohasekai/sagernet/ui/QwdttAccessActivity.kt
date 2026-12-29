package app.rawline.mobile.ui

import app.rawline.mobile.utils.ru

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import app.rawline.mobile.R
import app.rawline.mobile.deploy.DeployServer
import app.rawline.mobile.deploy.DeployStore
import app.rawline.mobile.deploy.QwdttAdmin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** «Пользователи и подписки» of a qWDTT server, the original app's access list over the admin API. */
class QwdttAccessActivity : ServerScreenActivity() {
    private val ui by lazy { ServerUi(this) }
    private lateinit var list: LinearLayout
    private lateinit var status: android.widget.TextView
    private lateinit var progress: ProgressBar
    private lateinit var search: android.widget.EditText
    private lateinit var server: DeployServer
    private lateinit var admin: QwdttAdmin
    private var items: List<QwdttAdmin.Access> = emptyList()
    /** An MRTT 2.7 server: the same admin API, and its configs get TURN from the server's own accounts. */
    private val mrtt by lazy { server.kind == "mrtt" }
    private val mrttAdmin by lazy { app.rawline.mobile.deploy.MrttAdmin(server) }
    /** The server's accounts: id → provider. */
    private var serverAccounts: Map<String, String> = emptyMap()
    private var busy: String? = null
    private val dates = SimpleDateFormat("dd.MM.yyyy", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(MobilePalette.background))
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(MobilePalette.screen) }
        val toolbar = Toolbar(this).apply {
            setTitleTextColor(MobilePalette.text); setNavigationIcon(R.drawable.baseline_arrow_back_24); setNavigationOnClickListener { finish() }
            title = ru("Пользователи и подписки")
        }
        val accountsItem = toolbar.menu.add(ru("Аккаунты сервера")).setIcon(R.drawable.ic_mobile_people).setShowAsActionFlags(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            .setOnMenuItemClickListener { accountsSheet(); true }.apply { isVisible = false }
        toolbar.menu.add(ru("Обновить")).setIcon(R.drawable.ic_mobile_refresh).setShowAsActionFlags(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            .setOnMenuItemClickListener { refresh(); true }
        toolbar.menu.add(ru("Новый доступ")).setIcon(R.drawable.ic_mobile_add).setShowAsActionFlags(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            .setOnMenuItemClickListener { form(null); true }
        val content = ui.column().apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(24)) }
        search = ui.input(ru("Поиск")).apply {
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12)); background = ui.card().background
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { render() }
            })
        }
        progress = ui.toolbarSpinner(toolbar)
        status = ui.text("", 14f, MobilePalette.muted).apply { gravity = Gravity.CENTER; setPadding(0, ui.dp(16), 0, 0) }
        list = ui.column()
        content.addView(search); content.addView(status); content.addView(list)
        root.addView(toolbar)
        root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(content) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()); view.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
        val id = intent.getStringExtra("server") ?: return finish()
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { runCatching { DeployStore.all().firstOrNull { it.id == id } }.getOrNull() }
            if (loaded == null) { finish(); return@launch }
            server = loaded; admin = QwdttAdmin(loaded); toolbar.subtitle = loaded["host"]
            if (mrtt) {
                toolbar.title = ru("Конфиги MRTT")
                accountsItem.isVisible = true
                content.addView(ui.button(ru("Управление трафиком · SOCKS5")) { localProxy() }, 0,
                    LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(8) })
                content.addView(ui.button(ru("Подписки MRTT")) { subscriptions() }, 0,
                    LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(8) })
            }
            items = ServerSeen.get("access", loaded.id) ?: emptyList()
            if (items.isEmpty()) status.text = ru("Загрузка…")
            refresh()
        }.holdFirstFrame(window.decorView)
    }

    /** Runs a server call off the UI thread; failures land in the status line, as in the original. */
    private fun <T> request(key: String? = null, call: () -> T, done: (T) -> Unit) {
        busy = key; progress.visibility = View.VISIBLE; render()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(call) }
            busy = null; progress.visibility = View.INVISIBLE
            result.onSuccess(done).onFailure { status.text = it.message?.let(::ru) ?: it.javaClass.simpleName; render() }
        }
    }

    private fun refresh() {
        if (!this::admin.isInitialized) return
        request(null, { if (mrtt) serverAccounts = runCatching { mrttAdmin.accounts() }.getOrDefault(serverAccounts); admin.list() }) {
            val first = items.isEmpty()
            items = it; ServerSeen.put("access", server.id, it)
            status.text = if (it.isNotEmpty()) "" else if (mrtt) ru("Конфигов пока нет. Создайте первый кнопкой «+».") else ru("Доступов пока нет. Создайте первый кнопкой «+».")
            render()
            if (first) ui.appear(list)
        }
    }

    private fun render() {
        if (!this::list.isInitialized) return
        list.removeAllViews()
        val query = search.text.toString().trim()
        items.filter { query.isEmpty() || it.label.contains(query, true) || it.password.contains(query, true) || it.vkHash.contains(query, true) }
            .forEach { list.addView(card(it), LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(12) }) }
    }

    private fun expires(access: QwdttAdmin.Access) = if (access.expiresAt > 0) dates.format(Date(access.expiresAt * 1000)) else ru("бессрочно")

    private fun card(access: QwdttAdmin.Access) = ui.card().apply {
        isFocusable = true; setOnClickListener { details(access) }; MobileFeedback.apply(this)
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ui.column().apply {
                addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(ui.text(access.title, 18f, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                    val chip = when { access.deactivated -> ru("выключен"); access.activeDevices > 0 -> ru("активен"); else -> null }
                    if (chip != null) addView(ui.text(chip, 12f, if (access.deactivated) android.graphics.Color.rgb(232, 170, 80) else android.graphics.Color.rgb(110, 200, 120))
                        .apply { setPadding(ui.dp(10), 0, 0, 0) })
                })
                if (access.label.isNotBlank()) addView(ui.text(access.password, 13f, MobilePalette.muted, mono = true))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ui.iconButton(R.drawable.ic_mobile_copy_outline, if (mrtt) ru("Скопировать ссылку MRTT") else ru("Скопировать ссылку qWDTT")) {
                if (mrtt) {
                    request(access.password, { mrttAdmin.link(access.password, access.title, access.diagKey) }) { link ->
                        app.rawline.mobile.SagerNet.trySetPrimaryClip(link)
                        Toast.makeText(this@QwdttAccessActivity, ru("Скопировано"), Toast.LENGTH_SHORT).show()
                    }
                } else {
                    app.rawline.mobile.SagerNet.trySetPrimaryClip(admin.links(access).first)
                    Toast.makeText(this@QwdttAccessActivity, ru("Скопировано"), Toast.LENGTH_SHORT).show()
                }
            }, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
        })
        addView(LinearLayout(context).apply {
            setPadding(0, ui.dp(14), 0, ui.dp(14))
            addView(ui.stat(ru("Истекает"), expires(access)), LinearLayout.LayoutParams(0, -2, 1f))
            addView(ui.stat(ru("Устройства"), "${access.deviceIds.size}/${access.maxDevices}"), LinearLayout.LayoutParams(0, -2, 1f))
            addView(ui.stat(ru("Трафик"), ui.bytes(access.upBytes + access.downBytes)), LinearLayout.LayoutParams(0, -2, 1f))
        })
        if (busy == access.password) addView(ProgressBar(context).apply { isIndeterminate = true })
        else addView(LinearLayout(context).apply {
            addView(ui.button(if (access.deactivated) ru("Включить") else ru("Выключить")) {
                request(access.password, { admin.setActive(access.password, access.deactivated) }) { refresh() }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = ui.dp(8) })
            addView(ui.button(ru("Удалить"), danger = true) { confirmDelete(access) }, LinearLayout.LayoutParams(0, -2, 1f))
        })
    }

    private fun confirmDelete(access: QwdttAdmin.Access) {
        MobileAlertDialogBuilder(this).setTitle(ru("Удалить пароль?"))
            .setMessage(ru("Пароль «${access.title}» и все привязанные устройства будут удалены безвозвратно."))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(ru("Удалить")) { _, _ -> request(access.password, { admin.delete(access.password) }) { refresh() } }.show()
    }

    /** Create or edit: name, days and devices. */
    private fun form(existing: QwdttAdmin.Access?) {
        if (!this::admin.isInitialized) return
        if (mrtt && existing != null) request(existing.password, { mrttAdmin.binding(existing.password) }) { form(existing, it) }
        else form(existing, emptyMap())
    }

    private fun accountIds(joined: String?) = joined.orEmpty().split(',').filter { it.isNotEmpty() }

    private fun form(existing: QwdttAdmin.Access?, bound: Map<String, String>) {
        val sheet = MobileSheetDialog(this)
        val body = ui.column(20).apply { setBackgroundColor(MobilePalette.surface) }
        body.addView(ui.text(if (existing == null) (if (mrtt) ru("Новый конфиг") else ru("Новый пароль доступа")) else (if (mrtt) ru("Изменить конфиг") else ru("Изменить доступ")), 22f, bold = true))
        val label = ui.field(body, ru("Имя (кому выдан)"), existing?.label.orEmpty())
        // MRTT: the server accounts this config gets TURN from; since 2.7 a service may have several, tried in order.
        val chosen = linkedMapOf("vk" to accountIds(bound["vk"]), "max" to accountIds(bound["max"]))
        if (mrtt) {
            for (provider in listOf("vk", "max")) {
                // The bound ones stay even when the account list did not load: saving another field never unbinds a config.
                val ids = (accountIds(bound[provider]) + serverAccounts.filterValues { it == provider }.keys.sorted()).distinct()
                fun title() = ru("Аккаунт сервера ${provider.uppercase()}: ") + chosen.getValue(provider).joinToString(", ").ifEmpty { ru("Нет") }
                val pick = ui.button(title()) {}
                pick.isEnabled = ids.isNotEmpty()
                pick.setOnClickListener {
                    val checks = BooleanArray(ids.size) { ids[it] in chosen.getValue(provider) }
                    MobileAlertDialogBuilder(this).setTitle(ru("Аккаунт сервера ${provider.uppercase()}"))
                        .setMultiChoiceItems(ids.toTypedArray(), checks) { _, which, on -> checks[which] = on }
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(ru("Выбрать")) { _, _ ->
                            chosen[provider] = ids.filterIndexed { index, _ -> checks[index] }; pick.text = title()
                        }.show()
                }
                body.addView(pick, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(8) })
            }
            body.addView(ui.text(if (serverAccounts.isEmpty()) ru("На сервере нет аккаунтов: конфиг работает через аккаунт VK или MAX того, кто его импортирует. Аккаунты сервера добавляются кнопкой «Аккаунты сервера».")
                else ru("С аккаунтом сервера клиент получает TURN через MDTT или HTTPS. Для личного режима выберите свой аккаунт VK или MAX.") + "\n" +
                    ru("Можно отметить несколько аккаунтов одного сервиса: если один откажет, сервер возьмёт следующий. Нужен сервер MRTT 2.7."), 13f, MobilePalette.muted)
                .apply { setPadding(0, ui.dp(8), 0, 0) })
        }
        val left = ui.column(); val right = ui.column()
        val days = ui.field(left, if (mrtt) ru("Дней (0 — бессрочно)") else if (existing == null) ru("Дней") else ru("Продлить на дней (пусто — без изменений)"), if (existing == null) "30" else "", number = true)
        val devices = ui.field(right, ru("Устройств"), (existing?.maxDevices ?: 1).toString(), number = true)
        body.addView(LinearLayout(this).apply {
            addView(left, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = ui.dp(8) })
            addView(right, LinearLayout.LayoutParams(0, -2, 1f))
        })
        body.addView(ui.gap(12))
        body.addView(ui.button(if (existing == null) ru("Создать") else ru("Сохранить"), primary = true) {
            val maxDevices = devices.text.toString().toIntOrNull()?.takeIf { it in 1..100 }
                ?: return@button Toast.makeText(this, ru("Устройств: от 1 до 100"), Toast.LENGTH_SHORT).show()
            val dayCount = days.text.toString().toIntOrNull()
            val dayLimit = if (mrtt) 365 else 3650
            val minimum = if (mrtt) 0 else 1
            if ((existing == null || days.text.isNotBlank()) && (dayCount == null || dayCount !in minimum..dayLimit))
                return@button Toast.makeText(this, ru("Дней: от $minimum до $dayLimit"), Toast.LENGTH_SHORT).show()
            sheet.dismiss()
            val rebind = mrtt && chosen.any { (provider, ids) -> ids != accountIds(bound[provider]) }
            val accounts = chosen.values.flatten()
            // A changed binding is issued for the days the config has left, as the desktop does.
            fun bindAfter(saved: QwdttAdmin.Access) {
                if (!rebind || saved.password.isEmpty()) return
                val left = if (saved.expiresAt == 0L) 365 else ((saved.expiresAt - System.currentTimeMillis() / 1000 + 86399) / 86400).coerceIn(1, 365).toInt()
                mrttAdmin.bind(saved.password, accounts, left)
            }
            if (existing == null) request(null, { admin.create(label.text.toString().trim(), emptyList(), dayCount!!, maxDevices).also(::bindAfter) }) { refresh(); details(it) }
            else request(existing.password, { admin.update(existing.password, label.text.toString().trim(), null, maxDevices, dayCount).also(::bindAfter) }) { refresh(); details(it) }
        })
        sheet.setContentView(ScrollView(MobilePalette.scrollContext(this)).apply { addView(body) }); sheet.show()
    }

    /** The access with its QR code, both share links, password and bound devices. */
    private fun newSubscription() {
        request(null, { DeployStore.all().filter { it.kind == "mrtt" && it.id != server.id && it["adminToken"].isNotBlank() && it["adminPin"].isNotBlank() && it["host"].isNotBlank() && (it["adminPort"].toIntOrNull() ?: 0) in 1..65535 } }) { others ->
            val sheet = MobileSheetDialog(this)
            val body = ui.column(20)
            body.addView(ui.text(ru("Новая подписка MRTT"), 20f, bold = true))
            val title = ui.field(body, ru("Название"))
            val days = ui.field(body, ru("Дней (0 — бессрочно)"), "30", number = true)
            val limit = ui.field(body, ru("Устройств (0 — без ограничения)"), "1", number = true)
            var provider = "vk"
            ui.dropdown(body, ru("Аккаунт"), listOf("vk" to "VK", "max" to "MAX"), provider) { provider = it }
            body.addView(ui.text(ru("Устройства учитываются на ${admin.nodeAddress()}. Выберите конфиги для подписки."), 14f, MobilePalette.muted))
            val selected = linkedMapOf<QwdttAdmin, MutableList<String>>()
            fun showSources(node: QwdttAdmin, list: List<QwdttAdmin.Access>, parent: LinearLayout) {
                val chosen = mutableListOf<String>()
                selected[node] = chosen
                parent.addView(ui.text(node.nodeAddress(), 16f, bold = true))
                list.filterNot { it.deactivated }.forEachIndexed { index, item ->
                    parent.addView(android.widget.CheckBox(this).apply {
                        text = item.label.ifBlank { ru("Конфиг #${index + 1}") }
                        setTextColor(MobilePalette.text)
                        setOnCheckedChangeListener { _, checked ->
                            if (checked) chosen.add(item.password) else chosen.remove(item.password)
                        }
                    })
                }
            }
            showSources(admin, items, body)
            for (other in others) {
                val node = QwdttAdmin(other)
                val group = ui.column()
                body.addView(group)
                group.addView(ui.textButton(ru("Загрузить конфиги · ${node.nodeAddress()}")) {
                    group.getChildAt(0).isEnabled = false
                    lifecycleScope.launch {
                        val result = withContext(Dispatchers.IO) { runCatching { node.list() } }
                        if (!sheet.isShowing) return@launch
                        result.onSuccess { group.removeAllViews(); showSources(node, it, group) }
                            .onFailure {
                                group.getChildAt(0).isEnabled = true
                                Toast.makeText(this@QwdttAccessActivity, it.message?.let(::ru), Toast.LENGTH_LONG).show()
                            }
                    }
                })
            }
            body.addView(ui.button(ru("Создать и включить"), primary = true) {
                val name = title.text.toString().trim()
                val duration = days.text.toString().toIntOrNull() ?: -1
                val count = limit.text.toString().toIntOrNull() ?: -1
                val sources = selected.filterValues { it.isNotEmpty() }.mapValues { it.value.toList() }
                if (name.isBlank() || duration !in 0..365 || count !in 0..10000 || admin !in sources) {
                    Toast.makeText(this, ru("Проверьте поля и выберите конфиг текущего сервера"), Toast.LENGTH_LONG).show()
                } else {
                    sheet.dismiss()
                    request(null, { admin.createSubscription(name, provider, duration, count, sources) }) { subscriptions() }
                }
            })
            sheet.setContentView(ScrollView(MobilePalette.scrollContext(this)).apply { addView(body) })
            sheet.show()
        }
    }

    private fun subscriptions() {
        request(null, { admin.mrttSubscriptions() }) { rows ->
            val sheet = MobileSheetDialog(this)
            val body = ui.column(20)
            body.addView(ui.text(ru("Подписки MRTT"), 20f, bold = true))
            body.addView(ui.textButton(ru("Создать подписку")) { sheet.dismiss(); newSubscription() })
            if (rows.isEmpty()) body.addView(ui.text(ru("На сервере нет подписок"), 14f, MobilePalette.muted))
            for (row in rows) {
                body.addView(ui.gap(14))
                body.addView(ui.text(row.name, 16f, bold = true))
                if (row.nodes.isNotEmpty()) body.addView(ui.text(row.nodes.joinToString(", "), 14f, MobilePalette.muted))
                val state = if (row.enabled) ru("Включена") else ru("Отключена")
                val expiry = if (row.expires > 0) dates.format(Date(row.expires * 1000)) else ru("бессрочно")
                body.addView(ui.text(ru("$state · Устройств ${row.devices} / ${if (row.limit > 0) row.limit.toString() else "∞"} · $expiry"), 14f, MobilePalette.muted))
                for (member in row.members) {
                    val title = member.label.ifBlank { server["host"] }
                    body.addView(ui.button(ru("Добавить в профили · $title")) {
                        sheet.dismiss()
                        request(member.password, { mrttAdmin.link(member.password, title, member.diagKey) }) { addToProfiles(it, title) }
                    })
                }
            }
            sheet.setContentView(ScrollView(MobilePalette.scrollContext(this)).apply { addView(body) })
            sheet.show()
        }
    }

    private fun localProxy(action: String = "", data: org.json.JSONObject? = null) {
        request(null, { admin.localProxy(action, data) }) { state ->
            val sheet = MobileSheetDialog(this)
            val body = ui.column(20)
            val active = state.optString("active_profile_id")
            body.addView(ui.text(ru("Направить в прокси"), 20f, bold = true))
            body.addView(ui.text(ru("SOCKS5 на 127.0.0.1 сервера для всех клиентов MRTT. Частные адреса идут напрямую.")))
            fun submit(path: String, value: org.json.JSONObject) {
                sheet.dismiss()
                localProxy(path, value)
            }
            fun editProxy(profile: org.json.JSONObject) {
                sheet.dismiss()
                val editor = MobileSheetDialog(this)
                val form = ui.column(20)
                form.addView(ui.text(ru("Локальный SOCKS5"), 20f, bold = true))
                val name = ui.field(form, ru("Название"), profile.optString("name"))
                val port = ui.field(form, ru("Порт"), profile.optInt("port", 1080).toString(), number = true)
                val user = ui.field(form, ru("Логин"), profile.optString("username"))
                val pass = ui.field(form, ru("Пароль"), profile.optString("password"), secret = true)
                form.addView(ui.button(ru("Сохранить"), primary = true) {
                    val number = port.text.toString().toIntOrNull() ?: 0
                    when {
                        name.text.isBlank() -> name.error = ru("Укажите название")
                        number !in 1..65535 -> port.error = ru("Допустимы порты 1–65535")
                        user.text.isEmpty() != pass.text.isEmpty() -> pass.error = ru("Логин и пароль задаются вместе")
                        else -> {
                            editor.dismiss()
                            localProxy("", org.json.JSONObject().put("id", profile.optString("id"))
                                .put("name", name.text.toString().trim()).put("port", number)
                                .put("username", user.text.toString()).put("password", pass.text.toString()))
                        }
                    }
                })
                editor.setContentView(ScrollView(MobilePalette.scrollContext(this)).apply { addView(form) })
                editor.show()
            }
            if (active.isEmpty()) body.addView(ui.text(ru("Прокси выключен")))
            else {
                if (!state.optBoolean("port_listening", true)) body.addView(ui.text(ru("Порт прокси недоступен. Проверьте SOCKS5 на сервере.")))
                body.addView(ui.textButton(ru("Выключить прокси")) { submit("/activate", org.json.JSONObject().put("id", "")) })
            }
            val profiles = state.optJSONArray("profiles")
            for (i in 0 until (profiles?.length() ?: 0)) {
                val item = profiles?.optJSONObject(i) ?: continue
                val id = item.optString("id")
                val label = item.optString("name") + " · 127.0.0.1:" + item.optInt("port")
                body.addView(ui.text(if (id == active) "✓ $label" else label, 16f, bold = true))
                body.addView(ui.textButton(ru("Изменить")) { editProxy(item) })
                val ref = org.json.JSONObject().put("id", id)
                if (id != active) {
                    body.addView(ui.textButton(ru("Направить в прокси")) { submit("/activate", ref) })
                    body.addView(ui.textButton(ru("Удалить")) {
                        android.app.AlertDialog.Builder(this).setMessage(ru("Удалить $label?"))
                            .setNegativeButton(ru("Отмена"), null).setPositiveButton(ru("Удалить")) { _, _ -> submit("/delete", ref) }.show()
                    })
                }
            }
            body.addView(ui.button(ru("Добавить прокси")) { editProxy(org.json.JSONObject()) })
            sheet.setContentView(ScrollView(MobilePalette.scrollContext(this)).apply { addView(body) })
            sheet.show()
        }
    }

    private fun newExit(access: QwdttAdmin.Access) {
        val sheet = MobileSheetDialog(this)
        val body = ui.column(20)
        body.addView(ui.text(ru("Новое исходящее MRTT"), 20f, bold = true))
        val name = ui.field(body, ru("Название"))
        val host = ui.field(body, ru("Адрес выхода"))
        val cascade = ui.column()
        val port = ui.field(cascade, ru("Порт"), "46000", number = true)
        val password = ui.field(cascade, ru("Пароль конфига"), secret = true)
        val xray = ui.column().apply { visibility = View.GONE }
        val outbound = ui.field(xray, ru("Исходящее Xray (JSON)"), multiline = true)
        var kind = "mrtt"
        ui.dropdown(body, ru("Тип"), listOf("mrtt" to ru("Каскад MRTT"), "xray" to "Xray · VLESS, Hysteria 2, WARP MASQUE"), kind) {
            kind = it
            cascade.visibility = if (it == "mrtt") View.VISIBLE else View.GONE
            xray.visibility = if (it == "xray") View.VISIBLE else View.GONE
        }
        body.addView(cascade)
        body.addView(xray)
        body.addView(ui.button(ru("Добавить исходящее"), primary = true) {
            val label = name.text.toString().trim()
            val address = host.text.toString().trim()
            val number = port.text.toString().toIntOrNull() ?: 0
            val secret = if (kind == "mrtt") password.text.toString() else outbound.text.toString()
            if (label.isBlank() || address.isBlank() || secret.isBlank() || (kind == "mrtt" && number !in 1..65535) ||
                (kind == "xray" && runCatching { org.json.JSONObject(secret) }.isFailure)) {
                Toast.makeText(this, ru("Проверьте параметры исходящего"), Toast.LENGTH_LONG).show()
            } else {
                sheet.dismiss()
                request(access.password, { mrttAdmin.createExit(kind, label, address, number, secret) }) { routes(access) }
            }
        })
        sheet.setContentView(ScrollView(MobilePalette.scrollContext(this)).apply { addView(body) })
        sheet.show()
    }

    private fun createRouting(access: QwdttAdmin.Access, exits: org.json.JSONArray?) {
        val sheet = MobileSheetDialog(this)
        val body = ui.column(20)
        body.addView(ui.text(ru("Новый профиль правил"), 20f, bold = true))
        val name = ui.field(body, ru("Название"))
        val options = mutableListOf("entry" to ru("Входная нода"), "direct" to ru("Выход подключения"), "block" to ru("Блокировать"))
        for (i in 0 until (exits?.length() ?: 0)) {
            val row = exits?.optJSONObject(i) ?: continue
            val id = row.optString("id")
            if (id.isNotBlank()) options.add(id to row.optString("name").ifBlank { id })
        }
        body.addView(ui.text(ru("Правила проверяются сверху вниз. Адреса в одном правиле разделяйте запятой."), 14f, MobilePalette.muted))
        val rows = ui.column()
        body.addView(rows)
        val rules = mutableListOf<() -> Pair<String, List<String>>>()
        fun addRule() {
            if (rules.size >= 64) return
            val row = ui.column()
            val input = ui.field(row, ru("Домены, IPv4 или CIDR"))
            var target = "entry"
            ui.dropdown(row, ru("Действие"), options, target) { target = it }
            val read = { target to input.text.toString().lowercase(Locale.ROOT).split(',').map { it.trim() }.filter { it.isNotBlank() } }
            rules.add(read)
            row.addView(ui.textButton(ru("Удалить правило"), danger = true) {
                rows.removeView(row)
                rules.remove(read)
            })
            rows.addView(row)
        }
        addRule()
        body.addView(ui.textButton(ru("Добавить правило")) { addRule() })
        body.addView(ui.button(ru("Создать"), primary = true) {
            val title = name.text.toString().trim()
            val entries = rules.map { it() }
            if (title.isBlank() || entries.any { it.second.size !in 1..64 }) {
                Toast.makeText(this, ru("Укажите название и от 1 до 64 адресов в каждом правиле"), Toast.LENGTH_LONG).show()
            } else {
                sheet.dismiss()
                request(access.password, { mrttAdmin.createRouting(title, entries) }) { routes(access) }
            }
        })
        sheet.setContentView(ScrollView(MobilePalette.scrollContext(this)).apply { addView(body) })
        sheet.show()
    }

    private fun routes(access: QwdttAdmin.Access) {
        request(access.password, { mrttAdmin.routeOptions(access.password) }) { response ->
            val sheet = MobileSheetDialog(this)
            val body = ui.column(20)
            body.addView(ui.text(ru("Маршрутизация MRTT"), 20f, bold = true))
            fun addChoice(routing: Boolean) {
                val options = mutableListOf("" to (if (routing) ru("Без правил") else ru("По умолчанию на сервере")))
                if (!routing) options.add("direct" to ru("Входная нода"))
                val list = response.optJSONArray(if (routing) "routing_profiles" else "exits")
                for (i in 0 until (list?.length() ?: 0)) {
                    val item = list?.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    if (id.isBlank()) continue
                    val name = item.optString("name").ifBlank { id }
                    val kind = item.optString("kind")
                    options.add(id to if (kind.isEmpty()) name else "$name · $kind")
                }
                val key = if (routing) "routing_configs" else "configs"
                val selected = response.optJSONArray(key)?.optString(0).orEmpty()
                ui.dropdown(body, if (routing) ru("Профиль правил") else ru("Выход подключения"), options, selected) { id ->
                    if (id != selected) {
                        sheet.dismiss()
                        request(access.password, { mrttAdmin.setRoute(access.password, routing, id) }) {
                            Toast.makeText(this, ru("Маршрут сохранён на сервере"), Toast.LENGTH_SHORT).show()
                            routes(access)
                        }
                    }
                }
            }
            addChoice(false)
            body.addView(ui.textButton(ru("Добавить исходящее")) { sheet.dismiss(); newExit(access) })
            addChoice(true)
            body.addView(ui.textButton(ru("Создать профиль правил")) {
                sheet.dismiss()
                createRouting(access, response.optJSONArray("exits"))
            })
            val exits = response.optJSONArray("exits")
            if (exits != null && exits.length() > 0) {
                val url = ui.field(body, ru("Адрес проверки"), "https://www.google.com/generate_204")
                val result = ui.text("", 14f, MobilePalette.muted)
                val buttons = ui.column()
                fun probe(indices: List<Int>) {
                    val target = url.text.toString().trim()
                    buttons.isEnabled = false
                    for (i in 0 until buttons.childCount) buttons.getChildAt(i).isEnabled = false
                    result.text = ru("Проверка…")
                    lifecycleScope.launch {
                        try {
                            val lines = mutableListOf<String>()
                            for (i in indices) {
                                if (!sheet.isShowing) break
                                val entry = exits.optJSONObject(i) ?: continue
                                val id = entry.optString("id")
                                val title = entry.optString("name").ifBlank { id }
                                val latency = withContext(Dispatchers.IO) {
                                    runCatching { ru("${mrttAdmin.pingExit(id, target)} мс") }.getOrElse { ru("Нет ответа") }
                                }
                                lines.add("$title · $latency")
                                result.text = lines.joinToString("\n")
                            }
                        } finally {
                            buttons.isEnabled = true
                            for (i in 0 until buttons.childCount) buttons.getChildAt(i).isEnabled = true
                        }
                    }
                }
                if (exits.length() > 1) buttons.addView(ui.textButton(ru("Проверить все выходы")) { probe((0 until exits.length()).toList()) })
                for (i in 0 until exits.length()) {
                    val entry = exits.optJSONObject(i) ?: continue
                    val title = entry.optString("name").ifBlank { entry.optString("id") }
                    buttons.addView(ui.textButton(ru("Проверить · $title")) { probe(listOf(i)) })
                }
                body.addView(result)
                body.addView(buttons)
            }
            sheet.setContentView(ScrollView(MobilePalette.scrollContext(this)).apply { addView(body) })
            sheet.show()
        }
    }

    private fun details(access: QwdttAdmin.Access, resolvedLink: String? = null) {
        if (mrtt && resolvedLink == null) {
            request(access.password, { mrttAdmin.link(access.password, access.title, access.diagKey) }) { details(access, it) }
            return
        }
        val sheet = MobileSheetDialog(this)
        val body = ui.column(20).apply { setBackgroundColor(MobilePalette.surface) }
        body.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ui.text(access.title, 22f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
            addView(ui.iconButton(R.drawable.ic_mobile_edit, ru("Изменить")) { sheet.dismiss(); form(access) }, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
        })
        if (mrtt) {
            val link = requireNotNull(resolvedLink)
            body.addView(ui.button(ru("Серверная маршрутизация и исходящие")) { sheet.dismiss(); routes(access) },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(8); bottomMargin = ui.dp(8) })
            body.addView(ui.linkRow(ru("Ссылка MRTT"), link))
            body.addView(ui.qrRow(link))
            body.addView(ui.button(ru("В мои профили")) { addToProfiles(link, access.title + " · " + server["name"].ifBlank { server["host"] }) },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(8) })
        } else {
            val (qwdtt, wdtt) = admin.links(access)
            body.addView(ui.linkRow(ru("Ссылка qWDTT"), qwdtt))
            body.addView(ui.qrRow(qwdtt))
            body.addView(ui.linkRow(ru("Ссылка WDTT (легаси)"), wdtt))
        }
        body.addView(ui.linkRow(ru("Пароль"), access.password, lines = 1))
        body.addView(LinearLayout(this).apply {
            setPadding(0, ui.dp(14), 0, 0)
            addView(ui.stat(ru("Истекает"), expires(access)), LinearLayout.LayoutParams(0, -2, 1f))
            addView(ui.stat(ru("Устройства"), "${access.deviceIds.size}/${access.maxDevices}"), LinearLayout.LayoutParams(0, -2, 1f))
            addView(ui.stat(ru("Трафик"), ui.bytes(access.upBytes + access.downBytes)), LinearLayout.LayoutParams(0, -2, 1f))
        })
        if (access.deviceIds.isNotEmpty()) {
            body.addView(ui.text(ru("Привязанные устройства"), 14f, MobilePalette.muted).apply { setPadding(0, ui.dp(16), 0, ui.dp(4)) })
            access.deviceIds.forEach { device ->
                body.addView(ui.deviceRow(device) {
                    sheet.dismiss(); request(access.password, { admin.unbind(access.password, device) }) { refresh(); details(it) }
                })
            }
        }
        sheet.setContentView(ScrollView(MobilePalette.scrollContext(this)).apply { addView(body) }); sheet.show()
    }

    private fun addToProfiles(link: String, name: String) = lifecycleScope.launch {
        val added = withContext(Dispatchers.IO) { runCatching {
            app.rawline.mobile.outbound.import.ProfileImport.parse(link).outbounds
                .onEach { it.name = name; app.rawline.mobile.database.ProfileManager.createProfile(app.rawline.mobile.database.DataStore.currentGroupId(), it) }.size
        } }
        Toast.makeText(this@QwdttAccessActivity, if (added.getOrDefault(0) > 0) ru("Добавлено в профили") else ru("Не удалось добавить профиль"), Toast.LENGTH_SHORT).show()
    }

    /** The server's own VK and MAX accounts: loaded from this phone's account lab, they give TURN to bound configs through MDTT. */
    private fun accountsSheet() {
        val sheet = MobileSheetDialog(this)
        val body = ui.column(20).apply { setBackgroundColor(MobilePalette.surface) }
        body.addView(ui.text(ru("Аккаунты сервера"), 22f, bold = true))
        body.addView(ui.text(ru("Аккаунты VK и MAX, через которые сервер выдаёт TURN конфигам с серверной привязкой. Загружаются из лаборатории аккаунтов этого телефона."), 13f, MobilePalette.muted)
            .apply { setPadding(0, ui.dp(6), 0, ui.dp(10)) })
        if (serverAccounts.isEmpty()) body.addView(ui.text(ru("На сервере нет аккаунтов"), 14f, MobilePalette.muted))
        for ((id, provider) in serverAccounts.toSortedMap()) body.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ui.text(provider.uppercase() + " · " + id, 15f), LinearLayout.LayoutParams(0, -2, 1f))
            addView(ui.button(ru("Удалить"), danger = true) {
                MobileAlertDialogBuilder(this@QwdttAccessActivity).setTitle(ru("Удалить аккаунт?"))
                    .setMessage(ru("$id будет удалён с сервера. Выданные для него привязки перестанут работать."))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(ru("Удалить")) { _, _ -> sheet.dismiss(); request(null, { mrttAdmin.removeAccount(id) }) { refresh() } }.show()
            })
        })
        body.addView(ui.button(ru("Загрузить из лаборатории"), primary = true) {
            val lab = app.rawline.mobile.bg.carrier.AccountLab.accounts()
            if (lab.isEmpty()) return@button Toast.makeText(this, ru("В лаборатории аккаунтов нет привязанных VK или MAX."), Toast.LENGTH_LONG).show()
            MobileAlertDialogBuilder(this).setTitle(ru("Аккаунт лаборатории"))
                .setItems(lab.map { it.provider.uppercase() + " · " + it.name }.toTypedArray()) { _, which ->
                    sheet.dismiss()
                    request(null, { mrttAdmin.importAccount(lab[which].id) }) { status.text = ru("Аккаунт $it сохранён на сервере"); refresh() }
                }.show()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(12) })
        sheet.setContentView(ScrollView(MobilePalette.scrollContext(this)).apply { addView(body) }); sheet.show()
    }

    override fun onDestroy() {
        if (isFinishing && this::server.isInitialized && server.kind == "mrtt") app.rawline.mobile.deploy.SshSessions.close(server)
        super.onDestroy()
    }
}
