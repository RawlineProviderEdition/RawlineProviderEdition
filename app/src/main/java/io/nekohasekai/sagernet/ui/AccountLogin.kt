package app.rawline.mobile.ui

import android.content.Context
import android.content.Intent
import android.widget.Toast
import app.rawline.mobile.bg.carrier.AccountLab
import app.rawline.mobile.utils.ru

/** "Добавить аккаунт VK" and "Добавить аккаунт MAX", in the account lab and in a profile's own settings. */
object AccountLogin {
    /** [open] gets the first free slot of [provider] ("vk" or "max") and the screen that binds an account to it. */
    fun start(context: Context, provider: String, open: (slot: String, login: Intent) -> Unit) {
        val slot = AccountLab.freeSlot(provider)
        if (slot == null) {
            Toast.makeText(context, ru("Все места для аккаунтов этого сервиса заняты. Отвяжите ненужный в лаборатории аккаунтов."), Toast.LENGTH_LONG).show()
            return
        }
        if (provider == "max") MaxLoginActivity.confirmRisk(context) {
            open(slot, Intent(context, MaxLoginActivity::class.java).putExtra("slot", slot).putExtra("fresh", AccountLab.linkedMax().isNotEmpty()))
        } else open(slot, Intent(context, VkRelayActivity::class.java).putExtra("login", true).putExtra("slot", slot).putExtra("fresh", true))
    }
}
