package app.rawline.mobile.ui

import android.app.Activity
import android.content.Intent
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import app.rawline.mobile.SagerNet
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.database.RouteManager
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.ktx.needReload
import app.rawline.mobile.ktx.snackbar
import app.rawline.mobile.route.OutboundIds
import app.rawline.mobile.route.RouteProfile
import app.rawline.mobile.route.RouteRule
import app.rawline.mobile.route.RouteSource
import app.rawline.mobile.route.RuleEnv
import app.rawline.mobile.route.SimpleRules
import app.rawline.mobile.utils.ru
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The long-press menu of a connection or of a whole app, the desktop's connection menu (mainwindow_connections.cpp). */
internal class ConnectionActions(private val fragment: CurrentConnectionsFragment) {
    private class Target(val label: String, val line: String, val divider: Boolean = false)

    private var picked: ((Long) -> Unit)? = null
    private val picker = fragment.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = result.data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: 0L
        if (result.resultCode == Activity.RESULT_OK && id > 0L) picked?.invoke(id)
    }

    /** [connection] null: the whole app. [packageName] is empty when the owner is no installed app. */
    fun show(anchor: View, connection: ActiveConnection?, packageName: String, appName: String, ids: List<String>, expandAll: (Boolean) -> Unit) {
        val host = connection?.let { SimpleRules.hostOf(it.destination) }.orEmpty()
        val lines = SimpleRules.lines(host)
        val targets = lines.mapIndexed { index, line ->
            // The last level alone reroutes a whole zone, so it sits apart.
            Target(SimpleRules.label(line), line, index > 0 && index == lines.lastIndex)
        } + listOfNotNull(packageName.takeIf(String::isNotEmpty)?.let { Target(ru("Приложение {}").replace("{}", appName), "package:$it", lines.isNotEmpty()) })
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val (route, blocker) = withContext(Dispatchers.IO) { activeRoute() }
            val context = fragment.context ?: return@launch
            if (!anchor.isAttachedToWindow) return@launch
            val menu = MobileRowMenu(context)
            if (connection != null && connection.rule.isNotBlank()) {
                menu.row(ru("Сработало правило: {}").replace("{}", connection.rule.let { if (it.length > 90) it.take(89) + "…" else it }))
                menu.divider()
            }
            if (targets.isNotEmpty()) {
                menu.row(ru("Изменить правила в «{}»").replace("{}", route.name) + if (blocker.isEmpty()) "" else "\n" + blocker)
                for (outbound in listOf(OutboundIds.DIRECT, OutboundIds.PROXY, OutboundIds.BLOCK, OutboundIds.WARP_BYPASS)) {
                    if (outbound == OutboundIds.WARP_BYPASS && !DataStore.enableWarp) continue
                    menu.row(label(outbound), blocker.isEmpty()) { rules(route.id, targets, outbound) }
                }
                menu.row(ru("Другой сервер"), blocker.isEmpty()) { rules(route.id, targets, null) }
                menu.divider()
            }
            if (host.isNotEmpty()) menu.row(ru("Копировать адрес ({})").replace("{}", host)) { copy(host) }
            if (packageName.isNotEmpty()) menu.row(ru("Копировать имя пакета")) { copy(packageName) }
            menu.divider()
            menu.row(when {
                connection != null -> ru("Закрыть соединение")
                else -> ru("Закрыть все соединения «{}»").replace("{}", appName) + " (" + ids.size + ")"
            }) { close(ids) }
            menu.divider()
            menu.row(ru("Развернуть всё")) { expandAll(true) }
            menu.row(ru("Свернуть всё")) { expandAll(false) }
            menu.show(anchor)
        }
    }

    private fun label(outbound: Long) = when (outbound) {
        OutboundIds.DIRECT -> ru("Напрямую")
        OutboundIds.PROXY -> ru("Прокси")
        OutboundIds.BLOCK -> ru("Блокировать")
        OutboundIds.WARP_BYPASS -> ru("В обход WARP")
        else -> ProfileManager.getProfile(outbound)?.displayName() ?: "#$outbound"
    }

    /** The routing profile in effect and why it cannot be changed here, empty when it can. */
    private fun activeRoute(): Pair<RouteProfile, String> {
        val route = RouteManager.get(RouteManager.activeRouteId()) ?: RouteManager.current()
        val group = SagerDatabase.proxyDao.getById(ProfileManager.runningProfileId())?.let { GroupRepo.get(it.groupId) }
        val owner = GroupRepo.get(route.source_gid)
        return route to when {
            RouteSource.of(group).providerLocked -> ru("Сейчас действует маршрутизация подписки, правила клиента не применяются.")
            route.is_raw -> ru("Этот профиль маршрутизации задан текстом JSON.")
            route.prevent_modifications -> ru("Этот профиль маршрутизации защищён от изменений.")
            route.is_remote && route.auto_update -> ru("Этот профиль маршрутизации обновляется по ссылке.")
            owner != null && owner.importSubRoute -> ru("Этот профиль маршрутизации обновляет подписка «{}».").replace("{}", owner.displayName())
            else -> ""
        }
    }

    /** One box per target, ticked where it already sits; only boxes that were changed are applied. [fixed] null: a server picked here. */
    private fun rules(routeId: Long, targets: List<Target>, fixed: Long?) {
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val route = withContext(Dispatchers.IO) { RouteManager.get(routeId) } ?: return@launch
            val context = fragment.context ?: return@launch
            val density = context.resources.displayMetrics.density
            fun dp(value: Int) = (value * density).toInt()
            var outbound = fixed ?: targets.firstNotNullOfOrNull { target -> SimpleRules.holders(route, target.line).firstOrNull { it > 0L } } ?: 0L
            val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
            body.addView(TextView(context).apply {
                textSize = 14f; setTextColor(MobilePalette.muted)
                text = (if (fixed != null) ru("Профиль маршрутизации «{}». Отмеченное попадает в правила «{}»; снятая галка удаляет правило.")
                    .replaceFirst("{}", route.name).replaceFirst("{}", label(fixed))
                else ru("Профиль маршрутизации «{}». Отмеченное идёт через выбранный сервер; снятая галка удаляет правило.").replaceFirst("{}", route.name))
            })
            val problem = TextView(context).apply { textSize = 13f; setTextColor(MobilePalette.muted); visibility = View.GONE }
            val server = TextView(context).apply {
                textSize = 15f; setTextColor(MobilePalette.text); minimumHeight = dp(48)
                gravity = android.view.Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(10))
                background = android.graphics.drawable.GradientDrawable().apply { setColor(MobilePalette.well); cornerRadius = MobilePalette.wellDp * density }
                isClickable = true; isFocusable = true
            }
            if (fixed == null) {
                body.addView(server, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
                body.addView(problem)
            }
            val before = BooleanArray(targets.size)
            val boxes = targets.map { target ->
                if (target.divider) body.addView(View(context).apply { setBackgroundColor(MobilePalette.outline) },
                    LinearLayout.LayoutParams(-1, maxOf(1, dp(1) / 2)).apply { setMargins(0, dp(6), 0, dp(6)) })
                CheckBox(context).apply { textSize = 15f; setTextColor(MobilePalette.text); minimumHeight = dp(44) }.also { body.addView(it, LinearLayout.LayoutParams(-1, -2)) }
            }
            val dialog = MobileAlertDialogBuilder(context)
                .setTitle(if (fixed != null) ru("Правила «{}»").replace("{}", label(fixed)) else ru("Правила сервера"))
                .setView(android.widget.ScrollView(MobilePalette.scrollContext(context)).apply { addView(body) })
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val changes = targets.indices.filter { boxes[it].isChecked != before[it] }.map { targets[it].line to boxes[it].isChecked }
                    if (changes.isNotEmpty()) save(routeId, outbound, changes)
                }.create()
            fun refresh() {
                val reason = if (outbound > 0L) RouteRule.outboundProblem(outbound, RuleEnv.storedProfiles()) else ""
                server.text = if (outbound > 0L) label(outbound) else ru("Выберите сервер")
                problem.text = reason
                problem.visibility = if (reason.isEmpty()) View.GONE else View.VISIBLE
                val usable = outbound != 0L && reason.isEmpty()
                dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.isEnabled = usable
                targets.forEachIndexed { index, target ->
                    before[index] = usable && SimpleRules.has(route, target.line, outbound)
                    val notes = ArrayList<String>()
                    SimpleRules.holders(route, target.line, outbound).takeIf { it.isNotEmpty() }
                        ?.let { notes.add(ru("сейчас в «{}»").replace("{}", it.joinToString(", ", transform = ::label))) }
                    if (usable) SimpleRules.covering(route, target.line, outbound)?.let { (line, other) ->
                        notes.add(ru("раньше сработает {} в «{}»").replaceFirst("{}", SimpleRules.label(line)).replaceFirst("{}", label(other)))
                    }
                    boxes[index].text = target.label + if (notes.isEmpty()) "" else "  (" + notes.joinToString("; ") + ")"
                    boxes[index].isChecked = before[index]
                    boxes[index].isEnabled = usable
                }
            }
            fun choose() {
                picked = { id -> outbound = id; if (dialog.isShowing) refresh() }
                picker.launch(Intent(context, ProfileSelectActivity::class.java).apply {
                    ProfileManager.getProfile(outbound)?.let { putExtra(ProfileSelectActivity.EXTRA_SELECTED, it) }
                })
            }
            server.setOnClickListener { choose() }
            dialog.show()
            MobileAlertDialogBuilder.style(dialog)
            refresh()
        }
    }

    private fun save(routeId: Long, outbound: Long, changes: List<Pair<String, Boolean>>) {
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val failed = withContext(Dispatchers.IO) {
                // Read again: the profile may have been edited while the window was open.
                val route = RouteManager.get(routeId) ?: return@withContext changes.map { it.first }
                val failed = changes.filter { (line, on) ->
                    if (on) !SimpleRules.add(route, line, outbound, if (outbound > 0L) label(outbound) else "")
                    else { SimpleRules.remove(route, line, outbound); false }
                }.map { it.first }
                if (failed.size < changes.size) RouteManager.save(route)
                failed
            }
            if (fragment.view == null) return@launch
            if (failed.isNotEmpty()) fragment.snackbar(ru("Не удалось добавить: {}").replace("{}", failed.joinToString(", ", transform = SimpleRules::label))).show()
            else fragment.needReload()
        }
    }

    private fun copy(text: String) {
        if (SagerNet.trySetPrimaryClip(text)) fragment.snackbar(ru("Скопировано: {}").replace("{}", text)).show()
    }

    private fun close(ids: List<String>) {
        val port = DataStore.coreBoxApiPort
        val secret = DataStore.coreBoxApiSecret
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val closed = withContext(Dispatchers.IO) { ConnectionFeed.close(port, secret, ids) }
            if (!closed && fragment.view != null) fragment.snackbar(ru("Не удалось закрыть соединение")).show()
        }
    }
}
