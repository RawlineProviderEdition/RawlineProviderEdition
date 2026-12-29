package app.rawline.mobile.ui

import app.rawline.mobile.utils.ru

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.webkit.CookieManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.preference.*
import app.rawline.mobile.R
import app.rawline.mobile.bg.carrier.AccountLab
import app.rawline.mobile.bg.carrier.AccountTransfer
import app.rawline.mobile.bg.carrier.MaxAccount
import app.rawline.mobile.ktx.needReload
import app.rawline.mobile.widget.QRCodeDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The account lab: up to nine VK and nine MAX accounts, each service on a tab of its own with its own button. Relay
 * profiles take TURN from the first VK account unless their editor picks another; it adds accounts too.
 */
class AccountLabFragment : PreferenceFragmentCompat() {
    private data class Row(val slot: String, val title: String, val summary: String)
    /** The open tab, as MRTT shows its accounts: 0 VK, 1 MAX. */
    private var tab = 0
    private var rows: Pair<List<Row>, List<Row>>? = null
    private var pendingExportPayload: String? = null

    private val saveExportFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val payload = pendingExportPayload ?: return@registerForActivityResult
        pendingExportPayload = null
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    requireContext().contentResolver.openOutputStream(uri)?.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                        ?: error("Не удалось открыть файл")
                }
            }
            if (!isAdded) return@launch
            Toast.makeText(requireContext(), if (res.isSuccess) ru("Привязка сохранена в файл") else ru("Не удалось сохранить файл"), Toast.LENGTH_LONG).show()
        }
    }

    private val openImportFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    requireContext().contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
                }.getOrDefault("")
            }
            if (isAdded && text.isNotBlank()) promptImportPassword(text)
            else if (isAdded) Toast.makeText(requireContext(), ru("Не удалось прочитать файл"), Toast.LENGTH_LONG).show()
        }
    }

    private val scanImportQr = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = result.data?.getStringExtra(ScannerActivity.EXTRA_SCANNED_TEXT).orEmpty()
        if (isAdded && text.isNotBlank()) promptImportPassword(text)
    }

    override fun onCreateAnimator(transit: Int, enter: Boolean, nextAnim: Int): android.animation.Animator? =
        MobileScreenMotion.create(this, nextAnim)

    override fun onCreatePreferences(state: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
    }

    override fun onViewCreated(view: android.view.View, state: Bundle?) {
        super.onViewCreated(view, state)
        // The accounts as last seen are there from the first frame; onResume reads them again.
        val known = seen
        if (known != null) { rows = known; build(known.first, known.second) } else FirstFrame.hold(view) { rows != null }
        reload()
        MobileSettingsStyle.apply(this, view)
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun vkLogin(slot: String, fresh: Boolean) = startActivity(Intent(requireContext(), VkRelayActivity::class.java)
        .putExtra("login", true).putExtra("slot", slot).putExtra("fresh", fresh))

    private fun maxLogin(slot: String, fresh: Boolean) = MaxLoginActivity.confirmRisk(requireContext()) {
        startActivity(Intent(requireContext(), MaxLoginActivity::class.java).putExtra("slot", slot).putExtra("fresh", fresh))
    }

    private fun login(provider: String) = AccountLogin.start(requireContext(), provider) { _, screen -> startActivity(screen) }

    private fun reload() = lifecycleScope.launch {
        val (vk, max) = withContext(Dispatchers.IO) {
            val ids = AccountLab.vkSlots().filter { AccountLab.vk(it).stored() }.associateWith { AccountLab.vk(it).uiInfo().displayName }
            ids.map { (slot, id) ->
                val store = AccountLab.vk(slot)
                val duplicate = id.isNotBlank() && ids.values.count { it == id } > 1
                val number = AccountLab.vkSlots().indexOf(slot) + 1
                val label = if (id.isBlank()) "VK · №$number" else "VK ID: $id" + if (duplicate) " · №$number" else ""
                Row(slot,label,ru(store.loginStatus()) + if (duplicate) ru(" · Дубликат") else "")
            } to AccountLab.maxSlots().filter(MaxAccount::stored).map { slot ->
                Row(slot, ru("Аккаунт MAX"), MaxAccount.current(slot)?.let { ru("Группа: ") + it.group } ?: ru("Требуется повторный вход"))
            }
        }
        val next = vk to max
        seen = next
        if (!isAdded || rows == next) return@launch
        val first = rows == null
        rows = next
        build(vk, max)
        if (first) showRowsNow()
    }

    private fun build(vk: List<Row>, max: List<Row>) {
        val context = requireContext()
        preferenceScreen.removeAll()
        fun account(group: PreferenceGroup, row: Row, icon: Int, edit: () -> Unit, unlink: () -> Unit) = group.addPreference(object : Preference(context) {
            override fun onBindViewHolder(holder: PreferenceViewHolder) {
                super.onBindViewHolder(holder)
                (holder.findViewById(android.R.id.summary) as? android.widget.TextView)?.setTextColor(MobilePalette.muted)
                (holder.findViewById(R.id.relay_edit) as? ImageButton)?.apply {
                    contentDescription = ru("Изменить привязку")
                    imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.accent(context)); setOnClickListener { edit() }
                }
                (holder.findViewById(R.id.vk_unlink) as? ImageButton)?.apply {
                    contentDescription = ru("Отвязать")
                    imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.accent(context)); setOnClickListener { unlink() }
                }
            }
        }.apply {
            key = "lab_" + row.slot; title = row.title; summary = row.summary.ifEmpty { null }; isPersistent = false
            setIcon(icon); widgetLayoutResource = R.layout.relay_account_actions
            setOnPreferenceClickListener { edit(); true }
        })
        fun add(group: PreferenceGroup, title: String, icon: Int, click: () -> Unit) = group.addPreference(Preference(context).apply {
            this.title = title; setIcon(icon); isPersistent = false; widgetLayoutResource = R.layout.qmobile_preference_arrow
            setOnPreferenceClickListener { click(); true }
        })

        fun note(text: String) = preferenceScreen.addPreference(Preference(context).apply {
            summary = text; isSelectable = false; isPersistent = false; isIconSpaceReserved = false
        })
        preferenceScreen.addPreference(object : Preference(context) {
            override fun onBindViewHolder(holder: PreferenceViewHolder) {
                super.onBindViewHolder(holder)
                val tabs = holder.findViewById(R.id.account_lab_tabs) as com.google.android.material.tabs.TabLayout
                tabs.clearOnTabSelectedListeners()
                tabs.removeAllTabs()
                tabs.addTab(tabs.newTab().setText(if (vk.isEmpty()) "VK" else "VK · ${vk.size}"), tab == 0)
                tabs.addTab(tabs.newTab().setText(if (max.isEmpty()) "MAX" else "MAX · ${max.size}"), tab == 1)
                tabs.setTabTextColors(MobilePalette.muted, MobilePalette.accent(context))
                tabs.setSelectedTabIndicatorColor(MobilePalette.accent(context))
                tabs.addOnTabSelectedListener(object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
                    override fun onTabSelected(selected: com.google.android.material.tabs.TabLayout.Tab) {
                        if (selected.position == tab) return
                        tab = selected.position
                        tabs.post { if (isAdded) rows?.let { build(it.first, it.second) } }
                    }
                    override fun onTabUnselected(t: com.google.android.material.tabs.TabLayout.Tab) {}
                    override fun onTabReselected(t: com.google.android.material.tabs.TabLayout.Tab) {}
                })
            }
        }.apply { key = "lab_tabs"; layoutResource = R.layout.account_lab_tabs; isSelectable = false; isPersistent = false })

        if (tab == 0) {
            vk.forEach { row -> account(preferenceScreen, row, R.drawable.ic_mobile_vk, { MobileAlertDialogBuilder(context).setTitle(row.title)
                .setMessage(row.summary).setPositiveButton(ru("Войти заново")) { _, _ -> vkLogin(row.slot, true) }
                .setNegativeButton(android.R.string.cancel, null).show() }) { unlinkVk(row.slot) } }
            add(preferenceScreen, if (vk.isEmpty()) ru("Привязать аккаунт VK") else ru("Добавить аккаунт VK"), R.drawable.ic_mobile_vk) { login("vk") }
            note(ru("Привязка не меняет источник TURN в профилях: выберите аккаунт в самом профиле. Что берут новые профили, задаётся в «Режимах TURN протоколов»."))
        } else {
            max.forEach { row -> account(preferenceScreen, row, R.drawable.ic_mobile_max, { maxLogin(row.slot, false) }) { unlinkMax(row.slot) } }
            add(preferenceScreen, if (max.isEmpty()) ru("Привязать аккаунт MAX") else ru("Добавить аккаунт MAX"), R.drawable.ic_mobile_max) { login("max") }
            note(ru("Привязка не меняет источник TURN в профилях: выберите аккаунт в самом профиле. Что берут новые профили, задаётся в «Режимах TURN протоколов»."))
        }

        val allRows = vk + max
        if (allRows.isNotEmpty()) {
            add(preferenceScreen, ru("Экспорт привязок (файл / QR)"), R.drawable.ic_mobile_qr) { showExportDialog(allRows) }
        }
        add(preferenceScreen, ru("Импорт привязок (файл / QR)"), R.drawable.ic_mobile_backup) { showImportDialog() }

        view?.let { MobileSettingsStyle.apply(this, it) }
    }

    private fun unlinkVk(slot: String) = MobileAlertDialogBuilder(requireContext()).setTitle(ru("Отвязать VK"))
        .setMessage(ru("Сессия этого аккаунта VK будет удалена из приложения. Профили, выбравшие его, перестанут подключаться, пока не выберут другой."))
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(ru("Отвязать")) { _, _ ->
            lifecycleScope.launch {
                val result = runCatching { AccountLab.vk(slot).unlinkWithManualHashes() }
                if (!isAdded) return@launch
                if (result.isFailure) { Toast.makeText(requireContext(), ru("Не удалось отвязать аккаунт VK"), Toast.LENGTH_LONG).show(); return@launch }
                val cookies = CookieManager.getInstance()
                for (domain in listOf("https://vk.ru", "https://vk.com", "https://oauth.vk.ru", "https://oauth.vk.com", "https://login.vk.ru", "https://login.vk.com", "https://id.vk.ru")) {
                    cookies.getCookie(domain)?.split(';')?.forEach { cookie -> cookies.setCookie(domain, cookie.substringBefore('=').trim() + "=; Max-Age=0; Path=/") }
                }
                cookies.flush()
                needReload(); reload()
            }
        }.show()

    private fun unlinkMax(slot: String) = MobileAlertDialogBuilder(requireContext()).setTitle(ru("Отвязать MAX"))
        .setMessage(ru("Токен и группа MAX будут удалены из этого приложения. Профили, выбравшие этот аккаунт, перестанут подключаться."))
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(ru("Отвязать")) { _, _ ->
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { AccountLab.unlinkMax(slot) }
                if (isAdded) { needReload(); reload() }
            }
        }.show()

    private fun showExportDialog(allRows: List<Row>) {
        val ctx = requireContext()
        val labels = allRows.map { "${it.title} → QR-код" } + allRows.map { "${it.title} → файл (.rawacc)" } + ru("Все аккаунты → файл (.rawacc)")
        MobileAlertDialogBuilder(ctx)
            .setTitle(ru("Экспорт привязок"))
            .setItems(labels.toTypedArray()) { _, which ->
                val qrMode = which < allRows.size
                val slot = when {
                    which < allRows.size -> allRows[which].slot
                    which < allRows.size * 2 -> allRows[which - allRows.size].slot
                    else -> null
                }
                val title = if (slot != null) allRows.first { it.slot == slot }.title else ru("Привязки Rawline")
                promptExportPassword(slot, title, qrMode)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun promptExportPassword(slot: String?, title: String, qrMode: Boolean) {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = ru("Пароль (не менее 4 символов)")
        }
        MobileAlertDialogBuilder(ctx)
            .setTitle(ru("Пароль для шифрования"))
            .setMessage(ru("Он понадобится при импорте на другом устройстве."))
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(ru("Продолжить")) { _, _ ->
                val pass = input.text?.toString().orEmpty()
                lifecycleScope.launch {
                    val res = withContext(Dispatchers.IO) { runCatching { AccountTransfer.exportAccounts(slot, pass) } }
                    if (!isAdded) return@launch
                    res.onSuccess { (payload, _) ->
                        if (qrMode) {
                            if (QRCodeDialog.fits(payload)) {
                                QRCodeDialog(payload, title).show(parentFragmentManager, "account-qr")
                            } else {
                                Toast.makeText(ctx, ru("Данные слишком велики для QR — сохраните в файл .rawacc"), Toast.LENGTH_LONG).show()
                                pendingExportPayload = payload
                                saveExportFile.launch("rawline-accounts.rawacc")
                            }
                        } else {
                            pendingExportPayload = payload
                            saveExportFile.launch("rawline-accounts.rawacc")
                        }
                    }.onFailure { err ->
                        Toast.makeText(ctx, err.message ?: ru("Ошибка экспорта"), Toast.LENGTH_LONG).show()
                    }
                }
            }.show()
    }

    private fun showImportDialog() {
        val ctx = requireContext()
        val items = arrayOf(ru("Сканировать QR-код"), ru("Открыть файл (.rawacc)"), ru("Вставить код"))
        MobileAlertDialogBuilder(ctx)
            .setTitle(ru("Импорт привязок"))
            .setItems(items) { _, which ->
                when (which) {
                    0 -> scanImportQr.launch(Intent(ctx, ScannerActivity::class.java).putExtra(ScannerActivity.EXTRA_RETURN_RESULT, true))
                    1 -> openImportFile.launch(arrayOf("*/*"))
                    2 -> {
                        val input = EditText(ctx).apply { hint = "rawline-acc://v1/..." }
                        MobileAlertDialogBuilder(ctx)
                            .setTitle(ru("Вставить код привязки"))
                            .setView(input)
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(ru("Далее")) { _, _ ->
                                val code = input.text?.toString().orEmpty().trim()
                                if (code.isNotEmpty()) promptImportPassword(code)
                            }.show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun promptImportPassword(payload: String) {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = ru("Пароль шифрования")
        }
        MobileAlertDialogBuilder(ctx)
            .setTitle(ru("Импорт привязок"))
            .setMessage(ru("Введите пароль, заданный при экспорте:"))
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(ru("Импортировать")) { _, _ ->
                val pass = input.text?.toString().orEmpty()
                lifecycleScope.launch {
                    val res = withContext(Dispatchers.IO) { runCatching { AccountTransfer.importAccounts(payload, pass) } }
                    if (!isAdded) return@launch
                    res.onSuccess { count ->
                        Toast.makeText(ctx, ru("Импортировано аккаунтов: $count"), Toast.LENGTH_LONG).show()
                        needReload(); reload()
                    }.onFailure { err ->
                        Toast.makeText(ctx, err.message ?: ru("Ошибка импорта"), Toast.LENGTH_LONG).show()
                    }
                }
            }.show()
    }

    private companion object {
        /** The rows as last shown, names and states only. */
        var seen: Pair<List<Row>, List<Row>>? = null
    }
}
