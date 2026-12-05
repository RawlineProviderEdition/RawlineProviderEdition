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
 * the first bound account unless their editor picks another; "#" creates call hashes with the chosen VK account.
 */
class AccountLabFragment : PreferenceFragmentCompat() {
    private var hashItem: MenuItem? = null
    private class Row(val slot: String, val title: String, val summary: String)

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
        hashItem = (parentFragment as? ToolbarFragment)?.toolbar?.menu?.add("#")?.apply {
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { openHashes(); true }
        }
    }

    override fun onPause() {
        hashItem?.let { (parentFragment as? ToolbarFragment)?.toolbar?.menu?.removeItem(it.itemId) }
        hashItem = null
        super.onPause()
    }

    private fun openHashes() {
        if (AccountLab.linkedVk().isEmpty()) Toast.makeText(requireContext(), "Сначала привяжите аккаунт VK", Toast.LENGTH_LONG).show()
        else startActivity(Intent(requireContext(), VkHashesActivity::class.java))
    }

    private fun vkLogin(slot: String, fresh: Boolean) = startActivity(Intent(requireContext(), VkRelayActivity::class.java)
        .putExtra("login", true).putExtra("slot", slot).putExtra("fresh", fresh))

    private fun maxLogin(slot: String, fresh: Boolean) = MaxLoginActivity.confirmRisk(requireContext()) {
        startActivity(Intent(requireContext(), MaxLoginActivity::class.java).putExtra("slot", slot).putExtra("fresh", fresh))
    }

    private fun reload() = lifecycleScope.launch {
        val (vk, max) = withContext(Dispatchers.IO) {
            AccountLab.linkedVk().map { slot ->
                val store = AccountLab.vk(slot)
                val id = store.uiInfo().displayName
                Row(slot, if (store.needsRelink()) "Подтвердить привязку VK" else store.displayName().takeIf { it != "VK ID: " } ?: "VK ID: $id",
                    if (id.isNotBlank()) "ID: $id" else "")
            } to AccountLab.linkedMax().map { Row(it, "Аккаунт MAX", "Группа: " + MaxAccount.current(it)?.group.orEmpty()) }
        }
        if (isAdded) build(vk, max)
    }

    private fun build(vk: List<Row>, max: List<Row>) {
        val context = requireContext()
        preferenceScreen.removeAll()
        fun category(title: String, summary: String? = null) = PreferenceCategory(context).apply { this.title = title; this.summary = summary }
            .also(preferenceScreen::addPreference)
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

        val vkGroup = category("Аккаунты VK", "Профили qWDTT, WDTT, WDTT Plus, CSQTT, FreeTurn и MRTT берут TURN у первого аккаунта, если в профиле не выбран другой")
        vk.forEach { row -> account(vkGroup, row, R.drawable.ic_mobile_vk, { vkLogin(row.slot, false) }) { unlinkVk(row.slot) } }
        AccountLab.freeSlot("vk")?.let { slot -> add(vkGroup, if (vk.isEmpty()) "Привязать аккаунт VK" else "Добавить аккаунт VK", R.drawable.ic_mobile_vk) { vkLogin(slot, vk.isNotEmpty()) } }

        val maxGroup = category("Аккаунты MAX")
        max.forEach { row -> account(maxGroup, row, R.drawable.ic_mobile_max, { maxLogin(row.slot, false) }) { unlinkMax(row.slot) } }
        AccountLab.freeSlot("max")?.let { slot -> add(maxGroup, if (max.isEmpty()) "Привязать MAX" else "Добавить аккаунт MAX", R.drawable.ic_mobile_max) { maxLogin(slot, max.isNotEmpty()) } }

        val hashes = category("Хеши звонков")
        val ready = vk.isNotEmpty()
        hashes.addPreference(SimpleMenuPreference(context).apply {
            key = "vkRelayDefaultHashes"; title = "Хеши новых профилей qWDTT, CSQTT и WDTT Plus"; setIcon(R.drawable.ic_mobile_hash)
            isPersistent = false; entries = arrayOf("Вручную", "Авто"); entryValues = arrayOf("manual", "auto")
            optionEnabled = { index -> index != 1 || ready }
            value = DataStore.configurationStore.getString(VkRelayAccount.DEFAULT_SOURCE, "manual").takeIf { it == "auto" && ready } ?: "manual"
            summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
            setOnPreferenceChangeListener { _, next -> if (next == "auto" && !ready) false else { DataStore.configurationStore.putString(VkRelayAccount.DEFAULT_SOURCE, next as String); true } }
        })
        if (ready) add(hashes, "Генерация хешей", R.drawable.ic_mobile_hash) { openHashes() }
        hashes.addPreference(Preference(context).apply {
            summary = "В режиме Авто повышенные риски бана аккаунта ВК, используйте на свой страх и риск."
            isSelectable = false; isPersistent = false; isIconSpaceReserved = false
        })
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
