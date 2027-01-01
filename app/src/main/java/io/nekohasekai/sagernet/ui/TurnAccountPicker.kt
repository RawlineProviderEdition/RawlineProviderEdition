package app.rawline.mobile.ui

import android.content.Context
import android.content.Intent
import android.text.Editable
import android.text.TextWatcher
import app.rawline.mobile.bg.carrier.AccountLab
import app.rawline.mobile.bg.carrier.TurnServices
import app.rawline.mobile.utils.ru

/** "Добавить TURN аккаунт": a service is found by its name or link and opens its own sign-in. */
object TurnAccountPicker {
    /** [picked] gets [AccountLab.TEAMS] with no sign-in, or the free slot and the screen that binds an account to it. */
    fun show(context: Context, picked: (slot: String, login: Intent?) -> Unit) {
        val ui = ServerUi(context)
        val content = ui.column(20)
        val search = ui.input(ru("Название сервиса или ссылка"))
        val found = ui.column()
        content.addView(search)
        content.addView(ui.gap())
        content.addView(found)
        val dialog = MobileAlertDialogBuilder(context).setTitle(ru("Добавить TURN аккаунт")).setView(content)
            .setNegativeButton(android.R.string.cancel, null).create()
        fun choose(service: TurnServices.Service) {
            if (!service.login) { dialog.dismiss(); picked(AccountLab.TEAMS, null); return }
            val slot = AccountLab.freeSlot(service.id)
            if (slot == null) {
                found.removeAllViews()
                ui.hint(found, ru("Все места для аккаунтов этого сервиса заняты. Отвяжите ненужный в лаборатории аккаунтов."))
                return
            }
            dialog.dismiss()
            if (service.id == "max") MaxLoginActivity.confirmRisk(context) {
                picked(slot, Intent(context, MaxLoginActivity::class.java).putExtra("slot", slot).putExtra("fresh", AccountLab.linkedMax().isNotEmpty()))
            } else picked(slot, Intent(context, VkRelayActivity::class.java).putExtra("login", true).putExtra("slot", slot).putExtra("fresh", true))
        }
        fun list(typed: String) {
            found.removeAllViews()
            val services = TurnServices.find(typed)
            services.forEach { service ->
                found.addView(ui.item(service.name, if (service.login) null else ru("Без входа")) { choose(service) })
                found.addView(ui.gap(6))
            }
            if (services.isEmpty()) ui.hint(found, if (typed.isBlank()) ru("Начните вводить название сервиса, поддерживаемые появятся в списке.")
                else ru("Такой сервис пока не поддерживается."))
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = list(s?.toString().orEmpty())
        })
        list("")
        dialog.show()
    }
}
