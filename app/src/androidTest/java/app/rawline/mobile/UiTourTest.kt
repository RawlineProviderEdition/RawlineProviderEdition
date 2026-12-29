package app.rawline.mobile

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.RouteManager
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.outbound.types.Socks
import app.rawline.mobile.route.ProviderGeoAssets
import app.rawline.mobile.ui.*
import app.rawline.mobile.ui.profile.profileSettingsIntent
import app.rawline.mobile.ui.profile.settingsActivityFor
import app.rawline.mobile.ui.route.RouteProfileActivity
import app.rawline.mobile.ui.route.RuleSetPickerActivity
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Photographs one screen per run (`-e screen N`), so that a screen that cannot open costs only its own picture. Fixtures only, nothing connects. */
@RunWith(AndroidJUnit4::class)
class UiTourTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private var current: Activity? = null
    private fun open(intent: Intent) {
        val monitor = instrumentation.addMonitor(intent.component?.className, null, false)
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        current = instrumentation.waitForMonitorWithTimeout(monitor, 10_000)
        instrumentation.removeMonitor(monitor)
        Thread.sleep(3500)
    }
    private fun open(activity: Class<out Activity>, build: Intent.() -> Unit = {}) = open(Intent(context, activity).apply(build))
    private fun resumed(): Activity = requireNotNull(current)
    private fun main(id: Int) {
        open(MainActivity::class.java)
        instrumentation.runOnMainSync { (resumed() as MainActivity).displayFragmentWithId(id) }
        Thread.sleep(2500)
    }
    private fun screen(fragment: String) {
        open(MainActivity::class.java)
        instrumentation.runOnMainSync { (resumed() as MainActivity).openSettingsScreen(fragment, "") }
        Thread.sleep(2500)
    }
    private fun appearance() {
        main(R.id.nav_settings)
        val activity = resumed() as MainActivity
        val title = activity.getString(R.string.settings_appearance)
        instrumentation.runOnMainSync {
            val settings = activity.supportFragmentManager.findFragmentById(R.id.fragment_holder) as SettingsFragment
            val root = settings.childFragmentManager.findFragmentById(R.id.settings) as SettingsPreferenceFragment
            val row = requireNotNull(root.findPreference<androidx.preference.Preference>("qmobileAppearance"))
            check(settings.onPreferenceStartFragment(root, row)) { "The Appearance row does not open a screen" }
            settings.childFragmentManager.executePendingTransactions()
            val current = settings.childFragmentManager.findFragmentById(R.id.settings)
            check(current is app.rawline.mobile.ui.settings.AppearanceSettingsFragment) { "Appearance did not open" }
            check(settings.toolbar?.title?.toString() == title) { "Expected title '$title', got '${settings.toolbar?.title}'" }
        }
        Thread.sleep(700)
    }

    /** Clicks the topmost shown view with [label] itself: before Android 10 the accessibility tree came back empty. */
    private fun clickView(label: String) = instrumentation.runOnMainSync {
        val found = mutableListOf<android.view.View>()
        fun walk(view: android.view.View) {
            if (!view.isShown) return
            val text = (view as? android.widget.TextView)?.text?.toString()
            if (text?.contains(label) == true || view.contentDescription?.toString() == label) found += view
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        walk(resumed().window.decorView)
        var view = found.minByOrNull { IntArray(2).also(it::getLocationOnScreen)[1] }
        while (view != null && !view.isClickable) view = view.parent as? android.view.View
        android.util.Log.i("UiTour", "clickView \"$label\": ${view?.javaClass?.simpleName ?: "nothing"}")
        view?.performClick()
    }

    /** Taps by the label a person sees, in any window, popups included. */
    private fun tap(label: String) {
        val nodes = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label).orEmpty()
        var node: AccessibilityNodeInfo? = nodes.firstOrNull { it.text?.toString() == label || it.contentDescription?.toString() == label } ?: nodes.firstOrNull()
        while (node != null && !node.isClickable) node = node.parent
        if (android.os.Build.VERSION.SDK_INT < 29 || node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true) clickView(label)
        Thread.sleep(2000)
    }
    private fun tap(string: Int) = tap(context.getString(string))
    /**
     * The middle, on the screen, of the shown view whose text or description is [label] (or contains it, unless [exact]),
     * looked up in the app's own windows, dialogs included, the topmost first: the accessibility tree missed some screens.
     */
    private fun centerOf(label: String, exact: Boolean = true): IntArray? {
        var point: IntArray? = null
        instrumentation.runOnMainSync {
            fun matches(view: android.view.View): Boolean {
                val text = (view as? android.widget.TextView)?.text?.toString()
                val description = view.contentDescription?.toString()
                return if (exact) text == label || description == label else text?.contains(label) == true || description?.contains(label) == true
            }
            fun find(view: android.view.View): android.view.View? {
                if (!view.isShown) return null
                if (matches(view)) return view
                if (view is android.view.ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
                return null
            }
            for (root in android.view.inspector.WindowInspector.getGlobalWindowViews().asReversed()) {
                val view = find(root) ?: continue
                val location = IntArray(2).also(view::getLocationOnScreen)
                point = intArrayOf(location[0] + view.width / 2, location[1] + view.height / 2)
                break
            }
        }
        return point
    }
    /** A real touch at the middle of [label], as a finger presses it. */
    private fun press(label: String, required: Boolean = true, exact: Boolean = true): Boolean {
        val point = centerOf(label, exact)
        if (point == null) { check(!required) { "no \"$label\" on the screen" }; return false }
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "input tap ${point[0]} ${point[1]}")).use { it.readBytes() }
        Thread.sleep(2000)
        return true
    }
    private fun topmost(label: String) = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label).orEmpty()
        .minByOrNull { node -> android.graphics.Rect().also(node::getBoundsInScreen).top }
    private fun tapTopmost(label: String) {
        var node = topmost(label)
        while (node != null && !node.isClickable) node = node.parent
        if (android.os.Build.VERSION.SDK_INT < 29 || node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true) clickView(label)
        Thread.sleep(2000)
    }
    /** A finger across the row that shows [label]; fractions of the screen's width. */
    private fun swipe(label: String, from: Float, to: Float) {
        val bounds = android.graphics.Rect().also { topmost(label)?.getBoundsInScreen(it) }
        val width = context.resources.displayMetrics.widthPixels
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "input swipe ${(width * from).toInt()} ${bounds.centerY()} ${(width * to).toInt()} ${bounds.centerY()} 350")).use { it.readBytes() }
        Thread.sleep(1200)
    }
    private fun fixtures(): Pair<ProxyGroup, ProxyEntity> {
        val existing = SagerDatabase.groupDao.allGroups().firstOrNull { it.name == "Sub 3" }
        val group = existing ?: ProxyGroup(name = "Sub 3", url = "https://example.invalid/sub").also { it.id = SagerDatabase.groupDao.insert(it) }
        if (existing == null) SagerDatabase.proxyDao.insert(listOf("🇷🇺 ru-tcp-reality", "🇫🇮 fi-xhttp-tls", "🇩🇪 de-gaming-hy2", "plain-server").mapIndexed { index, name ->
            ProxyEntity(groupId = group.id, userOrder = index.toLong()).putOutbound(Socks().apply { this.name = name; server = "192.0.2.1"; serverPort = 1080 })
        })
        return group to SagerDatabase.proxyDao.getByGroup(group.id).first()
    }
    private fun allowBatteryForTour() {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "cmd deviceidle whitelist +" + context.packageName,
        )).use { it.readBytes() }
    }

    /** Pictures for the README: made-up subscriptions and servers of the supported protocols, nothing private. */
    private fun demo(): ProxyGroup {
        allowBatteryForTour()
        SagerDatabase.groupDao.allGroups().filter { it.name == "Sub 3" }.forEach { SagerDatabase.groupDao.deleteById(it.id) }
        val now = System.currentTimeMillis() / 1000
        fun group(name: String, info: app.rawline.mobile.database.SubUserInfo, servers: List<Triple<String, app.rawline.mobile.outbound.Outbound, Int>>): ProxyGroup {
            SagerDatabase.groupDao.allGroups().firstOrNull { it.name == name }?.let { return it }
            val group = ProxyGroup(name = name, url = "https://example.invalid/" + name.last(), subMetadata = info).also { it.id = SagerDatabase.groupDao.insert(it) }
            SagerDatabase.proxyDao.insert(servers.mapIndexed { index, (title, bean, ping) ->
                ProxyEntity(groupId = group.id, userOrder = index.toLong(), latency = ping, latencyAt = now)
                    .putOutbound(bean.apply { this.name = title; server = "203.0.113." + (index + 10); serverPort = 443 })
            })
            return group
        }
        val gb = 1024L * 1024 * 1024
        return group("Серверы", app.rawline.mobile.database.SubUserInfo(valid = true, hasQuota = true, download = 3 * gb + 800 * 1024 * 1024, total = 200 * gb), listOf(
            Triple("🇳🇱 Нидерланды", app.rawline.mobile.outbound.types.Vless(), 61),
            Triple("🇫🇮 Финляндия", app.rawline.mobile.outbound.types.Qwdtt(), 197),
            Triple("🇸🇪 Швеция", app.rawline.mobile.outbound.types.Csqtt(), 214),
            Triple("🇪🇪 Эстония", app.rawline.mobile.outbound.types.Mrtt(), 88),
            Triple("🇱🇹 Литва", app.rawline.mobile.outbound.types.TrustTunnel(), 73),
            Triple("🇫🇷 Франция", app.rawline.mobile.outbound.types.WdttPlus(), 165),
            Triple("🇨🇿 Чехия", app.rawline.mobile.outbound.types.Freeturn(), 142),
            Triple("🇳🇴 Норвегия", app.rawline.mobile.outbound.types.S3Bypass(), 158),
        ))
    }
    private fun home(mode: String, control: String = "button", bottom: Boolean = false, chip: String = "top", tiles: String = "off", readme: Boolean = false) {
        val group = if (readme) demo().also { DataStore.selectedProxy = SagerDatabase.proxyDao.getByGroup(it.id).first().id } else fixtures().first
        DataStore.configurationStore.putBoolean("qmobileChipNearList", false)
        DataStore.configurationStore.putString("qmobileHomeControl", control)
        DataStore.configurationStore.putString("qmobileControlPosition", if (bottom) "bottom" else "top")
        DataStore.configurationStore.putString("qmobileChipPosition", chip)
        DataStore.configurationStore.putString("qmobileNewTiles", tiles)
        DataStore.mobileListMode = mode
        GroupRepo.setCurrent(group.id)
        open(MainActivity::class.java)
        if (!readme) ProviderGeoAssets.states.value = mapOf(group.id to ProviderGeoAssets.Status(complete = true))
        Thread.sleep(1000)
    }
    private fun orb(connected: Boolean, bottom: Boolean = false, control: String = "button", readme: Boolean = false, lines: Boolean = false) {
        home("groups", control, bottom = bottom, readme = readme)
        if (readme) {
            val connectedAt = android.os.SystemClock.elapsedRealtime() - 129_000
            val host = resumed() as MainActivity
            // Use the real connected-state rendering with a demo profile and no running VPN.
            repeat(10) {
                instrumentation.runOnMainSync {
                    DataStore.serviceMode = Key.MODE_VPN
                    DataStore.serviceState = app.rawline.mobile.bg.BaseService.State.Connected
                    DataStore.mobileConnectedAt = connectedAt
                    val fragment = host.supportFragmentManager.findFragmentById(R.id.fragment_holder)
                    check(fragment is MobileHomeFragment)
                    fragment.updateState()
                }
                Thread.sleep(100)
            }
            return
        }
        // The home screen rewrites the state every second from the real service, so it is held here until the picture.
        repeat(24) {
            instrumentation.runOnMainSync {
                var switched = false
                fun walk(view: android.view.View) {
                    // The VPN switch, the first of the two, as a live connection shows it.
                    if (connected && view is androidx.appcompat.widget.SwitchCompat) { view.isChecked = !switched; switched = true }
                    (view.background as? MobilePowerArtwork)?.let { it.connected = connected; it.connecting = !connected; it.statusText = if (connected) "Подключено" else "Подключение"; it.elapsedText = "00:12:49"; it.workersText = "27/27" }
                    // The speed and the check belong to a live connection, which the emulator has none of.
                    if (connected && view is android.widget.TextView) {
                        val label = view.text.toString()
                        if (label.startsWith("↓") || label.startsWith("↑")) (view.parent as android.view.View).visibility = android.view.View.VISIBLE
                        if (label == context.getString(R.string.qmobile_check_connection)) view.visibility = android.view.View.VISIBLE
                        // The three lines a live connection writes beside the switches, a long subscription name among them.
                        if (lines && view.tag == "switchCell") view.text = listOf("Подключено  00:12:49", "svc-cdn.cloud-node.uk подписка с длинным именем", "🇸🇪 se-tcp-reality-long-server-name")
                            .joinToString("\n") { android.text.TextUtils.ellipsize(it, view.paint, (view.width - view.totalPaddingLeft - view.totalPaddingRight).toFloat().coerceAtLeast(1f), android.text.TextUtils.TruncateAt.END).toString() }
                    }
                    if (view is android.view.ViewGroup) for (index in 0 until view.childCount) walk(view.getChildAt(index))
                }
                walk(resumed().window.decorView)
            }
            Thread.sleep(100)
        }
    }
    private fun frameOf(title: Int): android.graphics.Rect {
        val found = android.graphics.Rect()
        instrumentation.runOnMainSync {
            val views = java.util.ArrayList<android.view.View>()
            resumed().window.decorView.findViewsWithText(views, context.getString(title), android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
            views.first().getGlobalVisibleRect(found)
        }
        return found
    }
    /** Clicks the app's own view with this description, whatever window the system shows over it. */
    private fun click(title: Int) {
        instrumentation.runOnMainSync {
            val views = java.util.ArrayList<android.view.View>()
            resumed().window.decorView.findViewsWithText(views, context.getString(title), android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
            views.first().performClick()
        }
        Thread.sleep(2000)
    }
    private fun touch(action: Int, x: Float, y: Float, downAt: Long) =
        instrumentation.sendPointerSync(android.view.MotionEvent.obtain(downAt, android.os.SystemClock.uptimeMillis(), action, x, y, 0))
    private fun editor(reset: Boolean = true, tutorial: Boolean = false) {
        fixtures()
        // The first visit plays the tutorial over the editor; only its own pictures want it.
        DataStore.configurationStore.putBoolean("qmobileLayoutTutorialSeen", !tutorial)
        if (reset) { MobileHomeLayout.tilesNearList = false; MobileHomeLayout.tilesBottom = false; MobileHomeLayout.controlBottom = false; MobileHomeLayout.chipBottom = false; MobileHomeLayout.chipNearList = false; MobileHomeLayout.extendedTiles = false; MobileHomeLayout.controlSwitches = false }
        open(MobileLayoutEditorActivity::class.java)
    }
    private fun shot(name: String, contentOnly: Boolean = false) {
        val screenshot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            var top = 0
            if (contentOnly) instrumentation.runOnMainSync {
                val decor = resumed().window.decorView
                val insets = androidx.core.view.ViewCompat.getRootWindowInsets(decor)
                top = insets?.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars())?.top ?: 0
            }
            val bitmap = if (top in 1 until screenshot.height) {
                Bitmap.createBitmap(screenshot, 0, top, screenshot.width, screenshot.height - top)
            } else screenshot
            try {
                File(context.filesDir, "tour-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
            } finally {
                if (bitmap !== screenshot) bitmap.recycle()
            }
        } finally {
            screenshot.recycle()
        }
    }

    private val screens: List<Pair<String, () -> Unit>> = listOf(
        "home-groups" to { home("groups") },
        "home-list" to { home("list") },
        "home-connecting" to { orb(false) },
        "home-connected" to { orb(true) },
        "home-switches" to { home("groups", "switches") },
        "home-bottom" to { home("groups", bottom = true) },
        "home-bottom-connected" to { orb(true, true) },
        "home-bottom-switches" to { home("groups", "switches", true) },
        "home-chip-bottom" to { home("groups", chip = "bottom", tiles = "on") },
        "home-all-bottom" to { home("groups", "switches", true, "bottom") },
        "home-empty" to {
            DataStore.configurationStore.putString("qmobileHomeControl", "button")
            DataStore.configurationStore.putString("qmobileControlPosition", "top")
            DataStore.configurationStore.putString("qmobileChipPosition", "top")
            DataStore.configurationStore.putString("qmobileNewTiles", "off")
            SagerDatabase.groupDao.allGroups().filter { it.name == "Sub 3" }.forEach { SagerDatabase.groupDao.deleteById(it.id) }
            open(MainActivity::class.java)
            Thread.sleep(1000)
        },
        "home-sheet" to { home("groups"); tap("ru-tcp-reality"); Thread.sleep(1500) },
        "home-picker" to { home("groups"); tapTopmost("Sub 3") },
        "home-menu" to { home("groups"); tap(R.string.qmobile_quick_menu) },
        "home-notice" to { home("groups"); instrumentation.runOnMainSync { MobileTopNotice.show(resumed(), "Подписка «Sub 3» успешно обновлена") }; Thread.sleep(600) },
        "home-add" to { home("groups"); tap(R.string.qmobile_add) },
        "home-tests" to { home("groups"); tap(R.string.qmobile_tests) },
        "home-more" to { home("groups"); tap(R.string.qmobile_more) },
        "settings" to { main(R.id.nav_settings) },
        "about" to { main(R.id.nav_about) },
        "groups" to { fixtures(); main(R.id.nav_group) },
        "routes" to { main(R.id.nav_route) },
        "tools" to { main(R.id.nav_tools) },
        "backup" to { main(R.id.nav_settings); tap(R.string.qmobile_backup); tap("Локально") },
        "general" to { main(R.id.nav_settings); tap(R.string.qmobile_general) },
        "dns" to { screen("app.rawline.mobile.ui.settings.DnsSettingsFragment") },
        "subscription-settings" to { screen("app.rawline.mobile.ui.settings.SubscriptionSettingsFragment") },
        "appearance" to { appearance() },
        "style-menu" to {
            appearance()
            press(resumed().getString(R.string.theme))
            check(centerOf("Rawline OLED", exact = false) != null && centerOf("Rawline White", exact = false) != null) {
                "The theme selector did not open"
            }
        },
        "routing-settings" to { screen("app.rawline.mobile.ui.settings.RoutingSettingsFragment") },
        "logs" to { main(R.id.nav_settings); tap(R.string.qmobile_logs) },
        "vk" to { open(VkRelayActivity::class.java) },
        "accounts" to { screen("app.rawline.mobile.ui.AccountLabFragment") },
        "happ-profile" to { open(ProviderRouteActivity::class.java) },
        "provider-routing" to { val (group, _) = fixtures(); open(ProviderRoutingActivity::class.java) { putExtra("groupId", group.id) } },
        "route-profile" to { RouteManager.ensureDefault(); open(RouteProfileActivity::class.java) { putExtra(RouteProfileActivity.EXTRA_PROFILE_ID, RouteManager.current().id) } },
        "rule-sets" to { open(RuleSetPickerActivity::class.java) },
        "apps" to { open(AppListActivity::class.java) },
        "app-manager" to { open(AppManagerActivity::class.java) },
        "group-editor" to { val (group, _) = fixtures(); open(GroupSettingsActivity::class.java) { putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, group.id) } },
        "subscription-editor" to { val (group, _) = fixtures(); open(SubscriptionEditorActivity::class.java) { putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, group.id) } },
        "profile-editor" to { val (_, proxy) = fixtures(); open(proxy.profileSettingsIntent(context, false)) },
        "profile-select" to { fixtures(); open(ProfileSelectActivity::class.java) },
        "webdav" to { open(WebDAVSettingsActivity::class.java) },
        "autoselector" to { open(AutoSelectorStatusActivity::class.java) },
        "home-sheet-delete" to { home("groups"); tap("ru-tcp-reality"); Thread.sleep(1500); swipe("fi-xhttp-tls", .8f, .3f) },
        "home-sheet-share" to { home("groups"); tap("ru-tcp-reality"); Thread.sleep(1500); swipe("fi-xhttp-tls", .2f, .8f) },
        "picker-share" to { home("groups"); tapTopmost("Sub 3"); swipe("Sub 3", .2f, .7f); tap(R.string.action_copy) },
        "home-switches" to {
            DataStore.configurationStore.putString("qmobileHomeControl", "switches")
            DataStore.configurationStore.putString("qmobileHomeTilesMode", "standard")
            home("groups")
        },
    ) + listOf("vless", "trojan", "hysteria", "wireguard", "openvpn", "qwdtt", "csqtt", "wdttplus", "openflux", "chain", "autoselector").map { type ->
        "new-$type" to { fixtures(); open(settingsActivityFor(type)) { putExtra("qmobileProfileType", type); putExtra("qmobileGroupId", fixtures().first.id) } }
    } + listOf(
        "layout-editor" to { editor() },
        "layout-editor-gestures" to {
            MobileHomeLayout.chipHidden = false
            MobileHomeLayout.hiddenSwitch = ""
            MobileHomeLayout.proxySwitchFirst = false
            editor()
            val tiles = frameOf(R.string.qmobile_layout_tiles)
            val x = tiles.exactCenterX(); val y = tiles.exactCenterY()
            // Hold, drag past the list's middle, let go.
            val downAt = android.os.SystemClock.uptimeMillis()
            touch(android.view.MotionEvent.ACTION_DOWN, x, y, downAt)
            Thread.sleep(900)
            val end = context.resources.displayMetrics.heightPixels * .9f
            for (step in 1..12) { touch(android.view.MotionEvent.ACTION_MOVE, x, y + (end - y) * step / 12, downAt); Thread.sleep(30) }
            touch(android.view.MotionEvent.ACTION_UP, x, end, downAt)
            Thread.sleep(600)
            check(MobileHomeLayout.tilesBottom) { "dragging the tiles down did not move them" }
            val moved = frameOf(R.string.qmobile_layout_tiles)
            check(moved.top > y) { "the tiles are still drawn at the top" }
            // Two quick taps.
            repeat(2) {
                val at = android.os.SystemClock.uptimeMillis()
                touch(android.view.MotionEvent.ACTION_DOWN, moved.exactCenterX(), moved.exactCenterY(), at)
                touch(android.view.MotionEvent.ACTION_UP, moved.exactCenterX(), moved.exactCenterY(), at)
                Thread.sleep(90)
            }
            Thread.sleep(700)
            check(MobileHomeLayout.extendedTiles) { "a double tap did not switch the tiles" }
            val control = frameOf(R.string.qmobile_layout_control)
            repeat(2) {
                val at = android.os.SystemClock.uptimeMillis()
                touch(android.view.MotionEvent.ACTION_DOWN, control.exactCenterX(), control.exactCenterY(), at)
                touch(android.view.MotionEvent.ACTION_UP, control.exactCenterX(), control.exactCenterY(), at)
                Thread.sleep(90)
            }
            Thread.sleep(700)
            check(MobileHomeLayout.controlSwitches) { "a double tap did not switch the connection control" }
            if (MobileStyle.modern) {
                // The subscription goes from above the control to between it and the list.
                val chip = frameOf(R.string.qmobile_layout_chip)
                val under = frameOf(R.string.qmobile_layout_control).bottom.toFloat()
                val startX = chip.exactCenterX(); val startY = chip.exactCenterY()
                val at = android.os.SystemClock.uptimeMillis()
                touch(android.view.MotionEvent.ACTION_DOWN, startX, startY, at)
                Thread.sleep(900)
                for (step in 1..8) { touch(android.view.MotionEvent.ACTION_MOVE, startX, startY + (under - startY) * step / 8, at); Thread.sleep(30) }
                touch(android.view.MotionEvent.ACTION_UP, startX, under, at)
                Thread.sleep(600)
                check(MobileHomeLayout.chipNearList && !MobileHomeLayout.chipBottom) { "the subscription did not move under the connection control" }
                check(frameOf(R.string.qmobile_layout_chip).top >= frameOf(R.string.qmobile_layout_control).bottom - 2) { "the subscription is not drawn under the connection control" }
                val mode = DataStore.serviceMode
                val frame = frameOf(R.string.qmobile_layout_control)
                val switchX = frame.left + frame.width() * .25f
                val switchY = frame.top + frame.height() * .60f
                val swapAt = android.os.SystemClock.uptimeMillis()
                touch(android.view.MotionEvent.ACTION_DOWN, switchX, switchY, swapAt)
                Thread.sleep(850)
                touch(android.view.MotionEvent.ACTION_UP, switchX, switchY, swapAt)
                check(MobileHomeLayout.proxySwitchFirst && DataStore.serviceMode == mode) { "holding a switch did not only change the layout" }
                val originalChip = frameOf(R.string.qmobile_layout_chip)
                val removeButton = frameOf(R.string.qmobile_layout_remove_subscription)
                press(context.getString(R.string.qmobile_layout_remove_subscription))
                check(MobileHomeLayout.chipHidden && centerOf(context.getString(R.string.qmobile_layout_chip)) != null) {
                    "the disabled subscription block lost its placeholder"
                }
                val hiddenChip = frameOf(R.string.qmobile_layout_chip)
                val restoreButton = frameOf(R.string.qmobile_layout_restore_subscription)
                check(kotlin.math.abs(originalChip.height() - hiddenChip.height()) <= 4 &&
                    kotlin.math.abs(removeButton.centerX() - restoreButton.centerX()) <= 4 &&
                    kotlin.math.abs(removeButton.centerY() - restoreButton.centerY()) <= 4) {
                    "hiding the subscription changed the block size or moved its restore button"
                }
                press(context.getString(R.string.qmobile_layout_restore_subscription))
                check(!MobileHomeLayout.chipHidden) { "the subscription block did not return" }
                val heading = frameOf(R.string.qmobile_layout_group_header)
                val headingButtonX = heading.right - heading.width() * .065f
                val headingButtonY = heading.top + heading.height() * .22f
                val landscape = context.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                val joined = MobileHomeLayout.groupHeaderJoined(landscape)
                val otherParts = MobileHomeLayout.scrollParts
                val toggleAt = android.os.SystemClock.uptimeMillis()
                touch(android.view.MotionEvent.ACTION_DOWN, headingButtonX, headingButtonY, toggleAt)
                touch(android.view.MotionEvent.ACTION_UP, headingButtonX, headingButtonY, toggleAt)
                Thread.sleep(650)
                check(MobileHomeLayout.groupHeaderJoined(landscape) != joined && MobileHomeLayout.scrollParts == otherParts) {
                    "the list heading is not independently joinable"
                }
            }
        },
        "home-after-editor" to { open(MainActivity::class.java); Thread.sleep(1000) },
        "new-mrtt" to { fixtures(); open(settingsActivityFor("mrtt")) { putExtra("qmobileProfileType", "mrtt"); putExtra("qmobileGroupId", fixtures().first.id) } },
        // The routing line under the subscription opens the profiles' sheet.
        "home-route-sheet" to { RouteManager.ensureDefault(); home("groups"); click(R.string.qmobile_route_chip) },
        "readme-top" to { orb(true, readme = true) },
        "readme-switches" to { orb(true, bottom = true, control = "switches", readme = true) },
        // The connected home screen in each control layout, the state lines as updateState writes them.
        "home-switches-connected" to { layout(); orb(true, control = "switches", lines = true) },
        "home-switch-removed-connected" to { layout(hiddenSwitch = app.rawline.mobile.Key.MODE_PROXY); orb(true, control = "switches", lines = true) },
        "home-compact-connected" to { layout(compact = true); orb(true) },
        "home-compact-idle" to { layout(compact = true); home("groups") },
        "home-tile-removed" to { layout(hiddenTiles = setOf("groups")); home("groups", tiles = "on") },
        "layout-editor-selected" to {
            // A layout from before the update joins once; what is separated after it stays.
            layout()
            MobileHomeLayout.scrollParts = emptySet(); MobileHomeLayout.setGroupHeaderJoined(false)
            DataStore.configurationStore.remove("home_parts_joined_migrated")
            MobileHomeLayout.migrateJoined()
            check(MobileHomeLayout.scrollParts == setOf("chip", "control") && MobileHomeLayout.groupHeaderJoined(false)) { "the update did not join the blocks" }
            MobileHomeLayout.scrollParts = emptySet()
            MobileHomeLayout.migrateJoined()
            check(MobileHomeLayout.scrollParts.isEmpty() && MobileHomeLayout.groupHeaderJoined(false)) { "the user's choice was reset" }
            layout(); editor()
            Thread.sleep(1200)
            // Every part's buttons are shown and opaque from the start, without a tap.
            instrumentation.runOnMainSync {
                val views = java.util.ArrayList<android.view.View>()
                resumed().window.decorView.findViewsWithText(views, context.getString(R.string.qmobile_layout_swap), android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                check(views.any { view -> view.isShown && view.width > 0 && view.height > 0 && view.getGlobalVisibleRect(android.graphics.Rect()) && generateSequence(view) { it.parent as? android.view.View }.all { it.alpha > .99f } }) {
                    // What each button and its strip and frame are, to see why it is not seen.
                    "the selected part's buttons are not shown: " + views.joinToString(" | ") { view ->
                        val strip = view.parent as android.view.View; val frame = strip.parent as android.view.View
                        "shown=${view.isShown} size=${view.width}x${view.height} visible=${view.getGlobalVisibleRect(android.graphics.Rect())} " +
                            "strip=${strip.left},${strip.top},${strip.width}x${strip.height} a=${strip.alpha} anim=${strip.animation} " +
                            "frame=${frame.width}x${frame.height} padTop=${frame.paddingTop} clip=${(frame as? android.view.ViewGroup)?.clipChildren} " +
                            "alphas=" + generateSequence(view) { it.parent as? android.view.View }.map { it.alpha }.toList()
                    }
                }
            }
            // Anywhere on the part shows them, not only its top: a tap away hides them, a tap low on the part shows them again.
            for (fraction in listOf(.12f, .5f, .88f)) {
                // The tiles take the selection first, then a tap on the control, measured where it stands now.
                val tiles = frameOf(R.string.qmobile_layout_tiles)
                fun tapAt(x: Float, y: Float) {
                    val tap = android.os.SystemClock.uptimeMillis()
                    touch(android.view.MotionEvent.ACTION_DOWN, x, y, tap)
                    touch(android.view.MotionEvent.ACTION_UP, x, y, tap)
                    Thread.sleep(900)
                }
                tapAt(tiles.exactCenterX(), tiles.exactCenterY())
                val now = frameOf(R.string.qmobile_layout_control)
                tapAt(now.exactCenterX(), now.top + now.height() * fraction)
                instrumentation.runOnMainSync {
                    val views = java.util.ArrayList<android.view.View>()
                    resumed().window.decorView.findViewsWithText(views, context.getString(R.string.qmobile_layout_swap), android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                    val controlLabel = context.getString(R.string.qmobile_layout_control)
                    val own = views.filter { ((it.parent as android.view.View).parent as android.view.View).contentDescription == controlLabel }
                    check(own.any { (it.parent as android.view.View).alpha > .99f && it.getGlobalVisibleRect(android.graphics.Rect()) }) {
                        "a tap at ${(fraction * 100).toInt()}% of the control's height ($now) did not show its buttons: " +
                            views.map { ((it.parent as android.view.View).parent as android.view.View).contentDescription.toString() + "=" + (it.parent as android.view.View).alpha }
                    }
                }
            }
        },
    ) + (0..4).map { step ->
        // Each tutorial step half way through its loop.
        "layout-tutorial-$step" to {
            layout()
            editor(tutorial = true)
            repeat(step) { press(context.getString(R.string.qmobile_layout_tutorial_next)) }
            val captions = listOf(R.string.qmobile_layout_step_drag, R.string.qmobile_layout_step_double,
                R.string.qmobile_layout_step_pinch, R.string.qmobile_layout_step_remove, R.string.qmobile_layout_step_scroll)
            check(centerOf(context.getString(captions[step])) != null) { "the requested tutorial step was not shown" }
            Thread.sleep(2100L - if (step > 0) 2000L else 0L)
        }
    } + listOf(
        // The control joined to the list: one dashed outline round both.
        "layout-editor-joined" to { layout(); MobileHomeLayout.scrollParts = setOf("control"); editor(); Thread.sleep(800) },
        // The subscription between a joined control and the list scrolls with them, on the home screen as in the editor.
        "home-joined-chip-near" to {
            layout(compact = true); MobileHomeLayout.chipNearList = true; MobileHomeLayout.scrollParts = setOf("control")
            check(!MobileStyle.modern || "chip" in MobileHomeLayout.scrollParts) { "the subscription under a joined control is not joined" }
            orb(true)
        },
        "layout-editor-joined-chip-near" to {
            layout(); MobileHomeLayout.chipNearList = true; MobileHomeLayout.scrollParts = setOf("control"); editor(); Thread.sleep(800)
        },
        // Regression: a profile added to a new chain is its hop; once it was only shown and the chain saved empty.
        "chain-add" to {
            // The way a user does it: the picker, the group, the server.
            val (group, hop) = fixtures()
            open(app.rawline.mobile.ui.profile.ChainSettingsActivity::class.java)
            press(context.getString(R.string.add_profile))
            press(group.name, required = false)
            // The list draws the leading flag emoji as a picture, so the name is found without it.
            press(hop.displayName().substringAfterLast(' '), exact = false)
            Thread.sleep(1500)
            val stored = DataStore.profileCacheStore.getString("chainProxyIds").orEmpty()
            check(stored.split(',').contains(hop.id.toString())) { "the added hop is not in the chain: \"$stored\"" }
            check(topmost(context.getString(R.string.validation_chain_empty)) == null) { "the chain with a hop still says it is empty" }
        },
        // Regression: the import notice says how many came in, not the class of the result.
        "import-notice" to {
            main(R.id.nav_mobile_home)
            val group = fixtures().first
            val before = SagerDatabase.proxyDao.getByGroup(group.id).size
            instrumentation.runOnMainSync {
                app.rawline.mobile.ui.SubscribeFlows.importInto(resumed() as androidx.fragment.app.FragmentActivity,
                    "vless://00000000-0000-0000-0000-000000000001@192.0.2.9:443?security=none#import-check", group.id)
            }
            Thread.sleep(2500)
            check(SagerDatabase.proxyDao.getByGroup(group.id).size == before + 1) { "the pasted server was not imported" }
            check(topmost("TextImport") == null) { "the import notice shows the result's class instead of a count" }
        },
        // The tutorial turns its pages by a swipe as well as by its button.
        "layout-tutorial-swipe" to {
            layout(); editor(tutorial = true)
            val caption = context.getString(R.string.qmobile_layout_step_drag)
            val bounds = android.graphics.Rect()
            for (attempt in 1..20) {
                topmost(caption)?.getBoundsInScreen(bounds)
                if (!bounds.isEmpty) break
                Thread.sleep(100)
            }
            check(!bounds.isEmpty) { "the tutorial did not open" }
            val width = context.resources.displayMetrics.widthPixels
            val y = bounds.top - 20
            android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                "input swipe ${(width * .80f).toInt()} $y ${(width * .20f).toInt()} $y 350")).use { it.readBytes() }
            Thread.sleep(1500)
            check(topmost(context.getString(R.string.qmobile_layout_step_double)) != null) { "a swipe to the left did not open the second step" }
            // Back to the right, ending on "Next": one page back, and the button is not pressed as well.
            val next = android.graphics.Rect().also { topmost(context.getString(R.string.qmobile_layout_tutorial_next))?.getBoundsInScreen(it) }
            check(!next.isEmpty) { "no Next button in the tutorial" }
            android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                "input swipe ${(width * .15f).toInt()} ${next.centerY()} ${next.centerX()} ${next.centerY()} 300")).use { it.readBytes() }
            Thread.sleep(1500)
            check(topmost(context.getString(R.string.qmobile_layout_step_drag)) != null) { "a swipe to the right ending on Next did not go back to the first step" }
        },
        // Regression: a VPS leaves the list by a swipe, its delete button and the confirmation.
        "deploy-remove" to {
            val server = app.rawline.mobile.deploy.DeployServer.create("mrtt")
            for ((key, value) in listOf("name" to "Removable VPS", "host" to "203.0.113.30")) server[key] = value
            app.rawline.mobile.deploy.DeployStore.save(server)
            open(VkRelayActivity::class.java)
            press("Деплой")
            val row = checkNotNull(centerOf("Removable VPS")) { "the saved VPS is not in the list" }
            val width = context.resources.displayMetrics.widthPixels
            android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                "input swipe ${(width * .85f).toInt()} ${row[1]} ${(width * .25f).toInt()} ${row[1]} 350")).use { it.readBytes() }
            Thread.sleep(1200)
            press("Удалить VPS из списка")
            press("Удалить")
            Thread.sleep(1000)
            check(app.rawline.mobile.deploy.DeployStore.all().none { it.id == server.id }) { "the swiped VPS is still stored" }
            check(topmost("Removable VPS") == null) { "the removed VPS is still shown" }
        },
        "home-subscription-picker-once" to {
            layout()
            MobileHomeLayout.chipHidden = false
            home("groups")
            fun tapTitle(bottom: Boolean): android.view.View {
                val titles = mutableListOf<Pair<android.view.View, android.graphics.Rect>>()
                instrumentation.runOnMainSync {
                    fun collect(view: android.view.View) {
                        if (!view.isShown) return
                        if (view is android.widget.TextView && view.text.toString() == "Sub 3") {
                            val bounds = android.graphics.Rect()
                            if (view.getGlobalVisibleRect(bounds)) titles.add(view to bounds)
                        }
                        if (view is android.view.ViewGroup) for (i in 0 until view.childCount) collect(view.getChildAt(i))
                    }
                    collect(resumed().window.decorView)
                }
                check(titles.size == if (MobileHomeLayout.chipHidden) 1 else 2) {
                    "visible subscription labels: ${titles.size}, picker block hidden: ${MobileHomeLayout.chipHidden}"
                }
                val (title, bounds) = if (bottom) titles.maxBy { it.second.top } else titles.minBy { it.second.top }
                val time = android.os.SystemClock.uptimeMillis()
                touch(android.view.MotionEvent.ACTION_DOWN, bounds.exactCenterX(), bounds.exactCenterY(), time)
                touch(android.view.MotionEvent.ACTION_UP, bounds.exactCenterX(), bounds.exactCenterY(), time)
                return title
            }
            val footer = context.getString(R.string.qmobile_manage_groups)
            tapTitle(bottom = true)
            Thread.sleep(400)
            check(centerOf(footer) == null) { "the second heading opened a duplicate picker" }
            tapTitle(bottom = false)
            Thread.sleep(750)
            check(centerOf(footer) != null) { "the separate block did not open the picker" }
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            Thread.sleep(400)
            MobileHomeLayout.chipHidden = true
            home("groups")
            val onlyTitle = tapTitle(bottom = true)
            Thread.sleep(800)
            check(centerOf(footer) != null) { "the only heading did not open the picker" }
            // Send clicks to the original heading; touches at the same coordinates could select a sheet item.
            instrumentation.runOnMainSync {
                val heading = onlyTitle.parent.parent as android.view.View
                repeat(2) { check(heading.performClick()) }
            }
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            Thread.sleep(600)
            check(centerOf(footer) == null) { "the picker opened more than once" }
        },
        "layout-title-next-to-connection" to {
            layout()
            editor()
            val tiles = frameOf(R.string.qmobile_layout_tiles)
            val control = frameOf(R.string.qmobile_layout_control)
            val x = tiles.exactCenterX()
            val startY = tiles.exactCenterY()
            val targetY = control.bottom - control.height() * .12f
            val time = android.os.SystemClock.uptimeMillis()
            touch(android.view.MotionEvent.ACTION_DOWN, x, startY, time)
            Thread.sleep(850)
            for (step in 1..10) {
                touch(android.view.MotionEvent.ACTION_MOVE, x, startY + (targetY - startY) * step / 10, time)
                Thread.sleep(30)
            }
            touch(android.view.MotionEvent.ACTION_UP, x, targetY, time)
            Thread.sleep(650)
            check(MobileHomeLayout.tilesNearList && !MobileHomeLayout.tilesBottom)
            check(frameOf(R.string.qmobile_layout_tiles).top >= frameOf(R.string.qmobile_layout_control).bottom - 2) {
                "the title returned above the connection block"
            }
            check("tiles" in MobileHomeLayout.scrollParts) { "the header between the control and the list does not scroll with them" }
            val lowered = frameOf(R.string.qmobile_layout_tiles).exactCenterY()
            val backAt = android.os.SystemClock.uptimeMillis()
            touch(android.view.MotionEvent.ACTION_DOWN, x, lowered, backAt)
            Thread.sleep(850)
            for (step in 1..10) {
                touch(android.view.MotionEvent.ACTION_MOVE, x, lowered + (startY - lowered) * step / 10, backAt)
                Thread.sleep(30)
            }
            touch(android.view.MotionEvent.ACTION_UP, x, startY, backAt)
            Thread.sleep(650)
            check(!MobileHomeLayout.tilesNearList && "tiles" !in MobileHomeLayout.scrollParts) { "the header back at the top still scrolls" }
        },
        "home-reuse-connection-control" to {
            layout()
            orb(connected = true, bottom = true)
            instrumentation.runOnMainSync {
                val activity = resumed() as MainActivity
                val fragments = activity.supportFragmentManager
                val home = fragments.findFragmentById(R.id.fragment_holder)
                check(home is app.rawline.mobile.ui.MobileHomeFragment)
                val view = home.requireView()
                repeat(2) { activity.displayFragmentWithId(activity.homeId) }
                fragments.executePendingTransactions()
                check(fragments.findFragmentById(R.id.fragment_holder) === home && home.view === view)
                activity.displayFragmentWithId(R.id.nav_group)
                fragments.executePendingTransactions()
                activity.displayFragmentWithId(activity.homeId)
                fragments.executePendingTransactions()
                check(fragments.findFragmentById(R.id.fragment_holder) === home && home.view === view && !home.isHidden)
            }
            Thread.sleep(450)
        },
        "layout-tutorial-frame-timing" to {
            layout()
            editor(tutorial = true)
            fun graphicsStats(command: String): String =
                android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                    "dumpsys gfxinfo ${context.packageName}$command",
                )).bufferedReader().use { it.readText() }
            graphicsStats(" reset")
            Thread.sleep(4200)
            val stats = graphicsStats("")
            File(context.filesDir, "tour-tutorial-frames.txt").writeText(stats)
            val rendered = Regex("Total frames rendered: (\\d+)").findAll(stats).sumOf { it.groupValues[1].toInt() }
            check(rendered > 0) { "the tutorial produced no frames" }
        },
        "subscription-action-pressed-shape" to {
            home("groups")
            instrumentation.runOnMainSync {
                val density = context.resources.displayMetrics.density
                fun px(dp: Int) = (dp * density).toInt()
                val shape = MobilePalette.subscriptionActionShape(context)
                shape.setBounds(0, 0, px(40), px(48))
                val bitmap = Bitmap.createBitmap(px(40), px(48), Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(bitmap)
                shape.draw(canvas)
                check(android.graphics.Color.alpha(bitmap.getPixel(px(20), px(24))) == 0)
                bitmap.eraseColor(android.graphics.Color.TRANSPARENT)
                shape.state = intArrayOf(android.R.attr.state_enabled, android.R.attr.state_pressed)
                shape.jumpToCurrentState()
                shape.draw(canvas)
                val fill = bitmap.getPixel(px(20), px(24))
                check(android.graphics.Color.alpha(fill) > 0)
                check(listOf(6 to 24, 33 to 24, 20 to 10, 20 to 37).all { (x, y) ->
                    bitmap.getPixel(px(x), px(y)) == fill
                }) { "the press did not fill the whole rounded square" }
                check(android.graphics.Color.alpha(bitmap.getPixel(px(3), px(7))) == 0) {
                    "the press was drawn outside the rounded corner"
                }
            }
        },
        "tun-stack-help-and-reload" to {
            val previous = DataStore.vpnStack
            val state = DataStore.serviceState
            try {
                DataStore.vpnStack = ""
                allowBatteryForTour()
                screen("app.rawline.mobile.ui.settings.TunSettingsFragment")
                check(centerOf(context.getString(R.string.tun_stack_summary), exact = false) != null)
                instrumentation.runOnMainSync {
                    DataStore.serviceState = app.rawline.mobile.bg.BaseService.State.Connected
                }
                val title = context.getString(R.string.tun_stack)
                for ((label, value, description) in listOf(
                    Triple("System", "system", R.string.tun_stack_system_summary),
                    Triple("gVisor", "gvisor", R.string.tun_stack_gvisor_summary),
                    Triple("Mixed", "mixed", R.string.tun_stack_mixed_summary),
                    Triple(context.getString(R.string.tun_stack_auto), "", R.string.tun_stack_summary),
                )) {
                    press(title)
                    press(label)
                    check(DataStore.vpnStack == value) { "the selected stack was not saved" }
                    check(centerOf(context.getString(description), exact = false) != null) { "the selected stack has the wrong help text" }
                    check(centerOf(context.getString(R.string.need_reload), exact = false) != null) { "no reconnect prompt after stack change" }
                }
            } finally {
                DataStore.serviceState = state
                DataStore.vpnStack = previous
            }
        },
        "appearance-palette-selection" to {
            allowBatteryForTour()
            appearance()
            val title = context.getString(R.string.theme)
            for ((name, style, night) in listOf(
                Triple("Rawline Pastel Dark", "pastel", 1),
                Triple("Rawline Pastel Light", "pastel", 2),
                Triple("Rawline Grey", "grey", 1),
                Triple("Rawline White", "new", 2),
                Triple("Rawline Winter", "winter", 1),
                Triple("Rawline OLED", "new", 1),
            )) {
                press(title)
                if (centerOf(name, exact = false) == null) {
                    val from = checkNotNull(centerOf("Rawline Pastel Dark", exact = false))
                    val to = checkNotNull(centerOf("Rawline OLED", exact = false))
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                        "input swipe ${from[0]} ${from[1]} ${to[0]} ${to[1]} 350",
                    )).use { it.readBytes() }
                    Thread.sleep(600)
                }
                press(name, exact = false)
                check(DataStore.uiStyle == style && DataStore.nightTheme == night) { "incorrect saved palette for $name" }
                check(centerOf(name) != null) { "saved palette label $name is missing from settings" }
                val value = android.util.TypedValue()
                val theme = resumed().theme
                check(theme.resolveAttribute(android.R.attr.switchStyle, value, true) && value.resourceId == R.style.MobilePlatformSwitch) {
                    "$name shows the stock switch"
                }
                check(theme.resolveAttribute(R.attr.qtRowRadius, value, true)) { "$name lost the shapes of our style" }
            }
        },
        "warp" to {
            kotlinx.coroutines.runBlocking {
                if (app.rawline.mobile.ui.warp.WarpProfiles.all().isEmpty()) {
                    val identity = app.rawline.mobile.ui.warp.WarpClient.Identity("", "", "", "172.16.0.2", "", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
                        "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=", "engage.cloudflareclient.com:2408", listOf("0", "0", "0"))
                    val saved = app.rawline.mobile.ui.warp.WarpProfiles.save(
                        app.rawline.mobile.ui.warp.WarpProfiles.outbound("wireguard", "WARP 1", identity, emptyList()), null)
                    app.rawline.mobile.ui.warp.WarpProfiles.choose(saved.id)
                }
            }
            screen("app.rawline.mobile.ui.settings.WarpSettingsFragment")
        },
        "warp-add" to {
            screen("app.rawline.mobile.ui.settings.WarpSettingsFragment")
            press(app.rawline.mobile.utils.ru("Добавить WARP"))
            check(centerOf(app.rawline.mobile.utils.ru("Проверить и добавить")) != null) { "the Add WARP window did not open" }
        },
        // A made-up server that is not installed: the emulator reaches no VPS, the numbers come from the test.
        "mrtt-monitoring" to { monitoring(bottom = false) },
        "mrtt-monitoring-log" to { monitoring(bottom = true) },
        "route-rule-menu" to { ruleMenu() },
        "route-rule-duplicated" to {
            ruleMenu()
            press(context.getString(R.string.iplist_duplicate))
            Thread.sleep(1500)
            checkNotNull(centerOf("Work 2")) { "The duplicated rule is not in the list" }
        },
        // Just tapped, the chips are the ones a stain used to stay on.
        "route-tester" to {
            RouteManager.ensureDefault()
            open(app.rawline.mobile.ui.route.RouteTesterActivity::class.java) {
                putExtra(app.rawline.mobile.ui.route.RouteTesterActivity.EXTRA_ROUTE_ID, RouteManager.current().id)
            }
            press("UDP")
            press("IPv6")
        },
        "connections-app-menu" to { connections(whole = true) },
        "connections-one-menu" to { connections(whole = false) },
        "connections-rules" to {
            connections(whole = false)
            press(app.rawline.mobile.utils.ru("Напрямую"))
            check(centerOf("*.example.org") != null) { "The rules window has no targets" }
        },
        "connections-server-rules" to {
            connections(whole = true)
            press(app.rawline.mobile.utils.ru("Другой сервер"))
            check(centerOf(app.rawline.mobile.utils.ru("Выберите сервер")) != null) { "The server window did not open" }
        },
        // The arrow of the TURN source opens the binding buttons.
        "new-mrtt-binding" to {
            fixtures(); open(settingsActivityFor("mrtt")) { putExtra("qmobileProfileType", "mrtt"); putExtra("qmobileGroupId", fixtures().first.id) }
            check(centerOf(app.rawline.mobile.utils.ru("Привязать аккаунт VK")) == null) { "The binding buttons are open from the start" }
            instrumentation.runOnMainSync { resumed().findViewById<android.view.View>(R.id.turn_source_expand).performClick() }
            Thread.sleep(1200)
            check(centerOf(app.rawline.mobile.utils.ru("Привязать аккаунт VK")) != null) { "The arrow did not open the binding buttons" }
        },
    )

    /** Made-up connections; the long-press menu of the app or of its first connection open. */
    private fun connections(whole: Boolean) {
        RouteManager.ensureDefault()
        home("groups")
        val activity = resumed() as MainActivity
        val screen = app.rawline.mobile.ui.CurrentConnectionsFragment()
        instrumentation.runOnMainSync {
            activity.displayFragment(screen)
            activity.supportFragmentManager.executePendingTransactions()
        }
        Thread.sleep(1000)
        fun show() = instrumentation.runOnMainSync {
            screen.showConnections(listOf("tile.example.org" to "tcp", "192.0.2.10:443" to "udp").mapIndexed { index, (to, protocol) ->
                app.rawline.mobile.ui.ActiveConnection("$index", context.packageName, to, protocol, "proxy", 1200, 34000)
            })
        }
        show()
        Thread.sleep(500)
        val list = screen.requireView().findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.current_connection_list)
        fun row() = list.findViewHolderForAdapterPosition(0)!!.itemView as android.view.ViewGroup
        if (!whole) {
            instrumentation.runOnMainSync { row().performClick() }
            Thread.sleep(500)
        }
        instrumentation.runOnMainSync {
            val target = if (whole) row() else (row().getChildAt(2) as android.view.ViewGroup).getChildAt(0)
            check(target.performLongClick()) { "No long-press menu" }
        }
        Thread.sleep(1000)
        check(centerOf(app.rawline.mobile.utils.ru("Другой сервер")) != null) { "The menu did not open" }
    }

    /** A route profile with two rules, the first one's long-press menu open. */
    private fun ruleMenu() {
        val profile = app.rawline.mobile.route.RouteProfile().apply {
            name = "Sample"
            for ((title, suffix) in listOf("Work" to "example.com", "Media" to "example.org"))
                rules.add(app.rawline.mobile.route.RouteRule().apply { name = title; domain_suffix.add(suffix) })
        }
        open(RouteProfileActivity::class.java) {
            putExtra(RouteProfileActivity.EXTRA_PROFILE_JSON, app.rawline.mobile.ui.route.RouteJson.profileToJson(profile))
        }
        Thread.sleep(1500)
        instrumentation.runOnMainSync {
            val list = resumed().findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rule_list)
            val row = (0 until list.childCount).map(list::getChildAt).first { it.findViewById<android.widget.TextView>(R.id.rule_name)?.text == "Work" }
            check(row.performLongClick()) { "A rule row has no long-press menu" }
        }
        Thread.sleep(1500)
    }
    private fun monitoring(bottom: Boolean) {
        val server = app.rawline.mobile.deploy.DeployServer.create("mrtt")
        for ((key, value) in listOf("name" to "Sample VPS", "host" to "203.0.113.31")) server[key] = value
        app.rawline.mobile.deploy.DeployStore.save(server)
        open(MrttMonitoringActivity::class.java) { putExtra("server", server.id) }
        Thread.sleep(2500)
        val state = app.rawline.mobile.deploy.MrttMonitoring(org.json.JSONObject("""{"cpu_percent":37,"cpu_cores":2,"load":"0.42",
            "mem_total":2147483648,"mem_available":1181116006,"disk_total":32212254720,"disk_free":2147483648,"host_uptime":1234567,"uptime":98765,
            "server_memory":48234496,"connections":24,"devices":3,"configs":7,"active_configs":6,"tunnel_down_bps":2650000,"tunnel_up_bps":310000,
            "net_in_bps":2990000,"net_out_bps":3010000,"tunnel_down":53687091200,"tunnel_up":4831838208}"""))
        instrumentation.runOnMainSync {
            val screen = resumed() as MrttMonitoringActivity
            screen.show(state); screen.show(state)
            screen.showLog(listOf("2026/12/27 12:00:03 [CONN] new device", "2026/12/27 12:00:00 [START] server is ready"))
        }
        Thread.sleep(500)
        if (bottom) {
            instrumentation.runOnMainSync {
                fun scroll(view: android.view.View): android.widget.ScrollView? = view as? android.widget.ScrollView
                    ?: (view as? android.view.ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { scroll(group.getChildAt(it)) } }
                scroll(resumed().window.decorView)?.fullScroll(android.view.View.FOCUS_DOWN)
            }
            Thread.sleep(700)
        }
    }

    /** The editor's choices back to the defaults, then [hiddenSwitch], [hiddenTiles] and [compact]. */
    private fun layout(hiddenSwitch: String = "", hiddenTiles: Set<String> = emptySet(), compact: Boolean = false) {
        MobileHomeLayout.hiddenSwitch = hiddenSwitch
        MobileHomeLayout.hiddenTiles = hiddenTiles
        MobileHomeLayout.compactControl = compact
        MobileHomeLayout.compactTiles = false
        MobileHomeLayout.chipNearList = false
        MobileHomeLayout.chipHidden = false
        MobileHomeLayout.tilesNearList = false
        MobileHomeLayout.tilesBottom = false
        MobileHomeLayout.joinAll()
    }

    @Test fun photographOneScreen() {
        val arguments = InstrumentationRegistry.getArguments()
        val index = arguments.getString("screen")?.toInt() ?: return
        val (name, go) = screens.getOrNull(index) ?: return
        val style = arguments.getString("style") ?: "classic"
        val night = arguments.getString("night")?.toInt() ?: 1
        DataStore.uiStyle = style
        DataStore.nightTheme = night
        app.rawline.mobile.utils.Theme.currentNightMode = night
        DataStore.selectedProxy = fixtures().second.id
        // A failing step leaves its picture: the instrumentation output does not reach the job log.
        runCatching(go).onFailure { shot("$style$night-%02d-%s-failed".format(index, name)); throw it }
        shot("$style$night-%02d-%s".format(index, name), contentOnly = name.startsWith("readme-"))
    }
}
