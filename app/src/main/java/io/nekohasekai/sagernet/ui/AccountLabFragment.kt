package app.rawline.mobile.ui

import android.content.Intent
import android.os.Bundle
import android.view.MenuItem
import android.webkit.CookieManager
import android.widget.ImageButton
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.preference.*
import app.rawline.mobile.R
import app.rawline.mobile.bg.carrier.AccountLab
import app.rawline.mobile.bg.carrier.MaxAccount
import app.rawline.mobile.bg.carrier.VkRelayAccount
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.ktx.needReload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.matsuri.nb4a.ui.SimpleMenuPreference

/**
 * The account lab: up to nine VK and nine MAX accounts, bound as MRTT 1.3 binds them. Relay profiles take TURN from
 * the first bound account unless their editor picks another.
 */
class AccountLabFragment : PreferenceFragmentCompat() {
    private class Row(val slot: String, val title: String, val summary: String)
    /** The open tab, as MRTT shows its accounts: 0 VK, 1 MAX. */
    private var tab = 0
    private var rows: Pair<List<Row>, List<Row>> = emptyList<Row>() to emptyList()

    override fun onCreateAnimator(transit: Int, enter: Boolean, nextAnim: Int): android.animation.Animator? =
        MobileScreenMotion.create(this, nextAnim)

    override fun onCreatePreferences(state: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
    }

    override fun onViewCreated(view: android.view.View, state: Bundle?) {
        super.onViewCreated(view, state); MobileSettingsStyle.apply(this, view)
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

    private fun reload() = lifecycleScope.launch {
        val (vk, max) = withContext(Dispatchers.IO) {
            val ids = AccountLab.linkedVk().associateWith { AccountLab.vk(it).uiInfo().displayName }
            ids.map { (slot, id) ->
                val store = AccountLab.vk(slot)
                val duplicate = id.isNotBlank() && ids.values.count { it == id } > 1
                val number = AccountLab.vkSlots().indexOf(slot) + 1
                val label = if (id.isBlank()) "VK · №$number" else "VK ID: $id" + if (duplicate) " · №$number" else ""
                Row(slot,label,store.loginStatus() + if (duplicate) " · Дубликат" else "")
            } to AccountLab.linkedMax().map { Row(it, "Аккаунт MAX", "Группа: " + MaxAccount.current(it)?.group.orEmpty()) }
        }
        rows = vk to max
        if (isAdded) build(vk, max)
    }

    private fun build(vk: List<Row>, max: List<Row>) {
        val context = requireContext()
        preferenceScreen.removeAll()
        fun account(group: PreferenceGroup, row: Row, icon: Int, edit: () -> Unit, unlink: () -> Unit) = group.addPreference(object : Preference(context) {
            override fun onBindViewHolder(holder: PreferenceViewHolder) {
                super.onBindViewHolder(holder)
                (holder.findViewById(android.R.id.summary) as? android.widget.TextView)?.setTextColor(MobilePalette.muted)
                (holder.findViewById(R.id.relay_edit) as? ImageButton)?.apply {
                    imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.accent(context)); setOnClickListener { edit() }
                }
                (holder.findViewById(R.id.vk_unlink) as? ImageButton)?.apply {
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
                        tabs.post { if (isAdded) build(rows.first, rows.second) }
                    }
                    override fun onTabUnselected(t: com.google.android.material.tabs.TabLayout.Tab) {}
                    override fun onTabReselected(t: com.google.android.material.tabs.TabLayout.Tab) {}
                })
            }
        }.apply { key = "lab_tabs"; layoutResource = R.layout.account_lab_tabs; isSelectable = false; isPersistent = false })

        if (tab == 0) {
            vk.forEach { row -> account(preferenceScreen, row, R.drawable.ic_mobile_vk, { MobileAlertDialogBuilder(context).setTitle(row.title)
                .setMessage(row.summary).setPositiveButton("Войти заново") { _, _ -> vkLogin(row.slot, true) }
                .setNegativeButton(android.R.string.cancel, null).show() }) { unlinkVk(row.slot) } }
            AccountLab.freeSlot("vk")?.let { slot -> add(preferenceScreen, if (vk.isEmpty()) "Привязать аккаунт VK" else "Добавить аккаунт VK", R.drawable.ic_mobile_vk) { vkLogin(slot, true) } }
            note("qWDTT, TARVIS, CSQTT, FreeTurn и MRTT берут TURN у первого аккаунта, если в профиле не выбран другой. VK Teams работает без аккаунта: выберите его в профиле.")
        } else {
            max.forEach { row -> account(preferenceScreen, row, R.drawable.ic_mobile_max, { maxLogin(row.slot, false) }) { unlinkMax(row.slot) } }
            AccountLab.freeSlot("max")?.let { slot -> add(preferenceScreen, if (max.isEmpty()) "Привязать аккаунт MAX" else "Добавить аккаунт MAX", R.drawable.ic_mobile_max) { maxLogin(slot, max.isNotEmpty()) } }
            note("Аккаунты MAX дают TURN профилям MRTT.")
        }

        view?.let { MobileSettingsStyle.apply(this, it) }
    }

    private fun unlinkVk(slot: String) = MobileAlertDialogBuilder(requireContext()).setTitle("Отвязать VK")
        .setMessage("Сессия этого аккаунта VK будет удалена из приложения. Профили, выбравшие его, перестанут подключаться, пока не выберут другой.")
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton("Отвязать") { _, _ ->
            lifecycleScope.launch {
                val result = runCatching { AccountLab.vk(slot).unlinkWithManualHashes() }
                if (!isAdded) return@launch
                if (result.isFailure) { Toast.makeText(requireContext(), "Не удалось отвязать аккаунт VK", Toast.LENGTH_LONG).show(); return@launch }
                val cookies = CookieManager.getInstance()
                for (domain in listOf("https://vk.ru", "https://vk.com", "https://oauth.vk.ru", "https://oauth.vk.com", "https://login.vk.ru", "https://login.vk.com", "https://id.vk.ru")) {
                    cookies.getCookie(domain)?.split(';')?.forEach { cookie -> cookies.setCookie(domain, cookie.substringBefore('=').trim() + "=; Max-Age=0; Path=/") }
                }
                cookies.flush()
                needReload(); reload()
            }
        }.show()

    private fun unlinkMax(slot: String) = MobileAlertDialogBuilder(requireContext()).setTitle("Отвязать MAX")
        .setMessage("Токен и группа MAX будут удалены из этого приложения. Профили MRTT, выбравшие этот аккаунт, перестанут подключаться.")
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton("Отвязать") { _, _ -> MaxAccount.clear(slot); needReload(); reload() }.show()
}
