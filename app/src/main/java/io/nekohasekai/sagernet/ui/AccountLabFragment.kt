package app.rawline.mobile.ui

import app.rawline.mobile.utils.ru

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
 * The account lab: the accounts of every service, to add, sign in again or unlink. A profile's own settings add them
 * too (TurnAccountPicker), and both show the same accounts.
 */
class AccountLabFragment : PreferenceFragmentCompat() {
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
                Row(slot,label,ru(store.loginStatus()) + if (duplicate) ru(" · Дубликат") else "")
            } to AccountLab.linkedMax().map { Row(it, ru("Аккаунт MAX"), ru("Группа: ") + MaxAccount.current(it)?.group.orEmpty()) }
        }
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
        fun note(text: String) = preferenceScreen.addPreference(Preference(context).apply {
            summary = text; isSelectable = false; isPersistent = false; isIconSpaceReserved = false
        })
        vk.forEach { row -> account(preferenceScreen, row, R.drawable.ic_mobile_vk, { MobileAlertDialogBuilder(context).setTitle(row.title)
            .setMessage(row.summary).setPositiveButton(ru("Войти заново")) { _, _ -> vkLogin(row.slot, true) }
            .setNegativeButton(android.R.string.cancel, null).show() }) { unlinkVk(row.slot) } }
        max.forEach { row -> account(preferenceScreen, row, R.drawable.ic_mobile_max, { maxLogin(row.slot, false) }) { unlinkMax(row.slot) } }
        preferenceScreen.addPreference(Preference(context).apply {
            key = "lab_add"; title = ru("Добавить TURN аккаунт"); isPersistent = false; setIcon(R.drawable.ic_mobile_people)
            setOnPreferenceClickListener {
                TurnAccountPicker.show(context) { _, login ->
                    if (login == null) Toast.makeText(context, ru("VK Teams работает без входа, добавлять его не нужно."), Toast.LENGTH_LONG).show()
                    else startActivity(login)
                }
                true
            }
        })
        if (vk.isEmpty() && max.isEmpty()) note(ru("Аккаунтов пока нет. Профили работают через VK Teams без входа."))
        note(ru("Аккаунты, через которые профили берут TURN. Добавить аккаунт можно здесь и в настройках самого профиля, он появится в обоих местах."))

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
        .setPositiveButton(ru("Отвязать")) { _, _ -> MaxAccount.clear(slot); needReload(); reload() }.show()
}
