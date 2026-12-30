package app.rawline.mobile.ui.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.lifecycleScope

import androidx.preference.Preference
import androidx.preference.SwitchPreference
import app.rawline.mobile.BootReceiver
import app.rawline.mobile.BuildConfig
import app.rawline.mobile.Key
import app.rawline.mobile.R
import app.rawline.mobile.SagerNet
import app.rawline.mobile.bg.BaseService
import app.rawline.mobile.bg.ServiceNotification
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.database.SettingsRegistry
import app.rawline.mobile.ktx.needReload
import app.rawline.mobile.ktx.remove
import app.rawline.mobile.policy.SubscriptionAccessPolicy
import app.rawline.mobile.ui.MainActivity
import app.rawline.mobile.ui.MobileAlertDialogBuilder
import app.rawline.mobile.ui.MobilePalette
import app.rawline.mobile.utils.AlwaysOnVpn
import app.rawline.mobile.utils.AppLocale
import app.rawline.mobile.utils.BatteryOptimizations
import app.rawline.mobile.utils.OemBackground
import app.rawline.mobile.utils.Theme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.matsuri.nb4a.ui.SimpleMenuPreference

/** Service mode, auto connect (remember_enable) and the connection behaviour switches. */
class GeneralSettingsFragment : SettingsScreenFragment(R.xml.settings_general) {

    private lateinit var autoConnect: SwitchPreference
    private lateinit var alwaysOn: Preference
    private lateinit var battery: Preference
    private lateinit var rootSettings: Preference
    private lateinit var serviceMode: SimpleMenuPreference
    private lateinit var killSwitch: SwitchPreference
    private val managedGate = ManagedPreferenceGate()
    private var managedLockJob: kotlinx.coroutines.Job? = null

    override fun bind() {
        serviceMode = pref(Key.SERVICE_MODE)
        rootSettings = pref(KEY_ROOT_SETTINGS)
        serviceMode.setOnPreferenceChangeListener { _, newValue ->
            if (managedGate.isLocked) return@setOnPreferenceChangeListener false
            changeMode(newValue.toString())
            false
        }
        // The boot receiver follows the switch at once, not only at the next service start.
        autoConnect = pref(SettingsRegistry.REMEMBER_ENABLE.key)
        autoConnect.setOnPreferenceChangeListener { _, newValue ->
            BootReceiver.enabled = newValue as Boolean
            true
        }
        if (Build.VERSION.SDK_INT < 28) {
            pref<Preference>(Key.METERED_NETWORK).remove()
        }
        pref<SwitchPreference>(Key.HIDE_FROM_RECENT_APPS).setOnPreferenceChangeListener { _, newValue ->
            (activity as? MainActivity)?.applyHideFromRecentApps(newValue as Boolean)
            true
        }
        reloadOn(Key.METERED_NETWORK)
        killSwitch = pref(SettingsRegistry.KILL_SWITCH.key)
        killSwitch.setOnPreferenceChangeListener { _, newValue ->
            if (managedGate.isLocked) return@setOnPreferenceChangeListener false
            if (newValue == false) {
                SagerNet.killSwitchOff()
                // Kept root rules outlive a killed service, which would have taken the broadcast.
                val state = DataStore.serviceState
                if (DataStore.rootMode && (state == BaseService.State.Stopped || state == BaseService.State.Idle)) {
                    ServiceModes.cleanUpRoot()
                }
            }
            // It keeps the direct IPs of enable_tun_routing in the tun.
            if (DataStore.enableTunRouting) needReload()
            true
        }
        reloadOn("allowAppsBypassVpn")

        alwaysOn = pref(KEY_ALWAYS_ON_VPN)
        alwaysOn.setOnPreferenceClickListener {
            if (managedGate.isLocked) return@setOnPreferenceClickListener true
            if (!AlwaysOnVpn.openSettings(requireContext())) toast(R.string.vpn_settings_missing)
            true
        }
        battery = pref(KEY_BATTERY_OPTIMIZATION)
        battery.setOnPreferenceClickListener {
            val context = requireContext()
            if (!BatteryOptimizations.launch(context, BatteryOptimizations.actionIntent(context))) {
                toast(R.string.battery_settings_missing)
            }
            true
        }
        pref<Preference>(KEY_BACKGROUND_RESTRICTIONS).setOnPreferenceClickListener {
            OemBackground.open(requireContext())
            true
        }
        // Populate summaries before the list is first measured, not midway through the entrance.
        refreshStates()
    }

    override fun onResume() {
        super.onResume()
        refreshStates()
    }

    /**
     * The menu is off while the mode changes. Turning it back on rebinds it, which also drops a refused pick from its
     * spinner: picking the same entry again would not reach the listener otherwise.
     */
    private fun changeMode(mode: String) {
        if (managedGate.isLocked && mode != Key.MODE_VPN) return
        serviceMode.isEnabled = false
        lifecycleScope.launch {
            try {
                ServiceModes.change(requireContext(), mode) { serviceMode.value = it }
            } finally {
                serviceMode.isEnabled = !managedGate.isLocked
                showRootSettings()
            }
        }
    }

    /**
     * Nothing about root shows without root this app could get, but a root setting still in use keeps what turns it
     * off: Root mode its menu entry, "Use in TUN mode" the Root screen, which TUN mode keeps for TUN + root.
     */
    private fun showRootSettings() {
        val modes = ServiceModes.offered()
        val root = modes.any { it.first == Key.MODE_ROOT }
        rootSettings.isVisible = !managedGate.isLocked && (root || DataStore.rootVpnRedirect) && DataStore.captureMode
        if (!managedGate.isConfirmedManaged) {
            killSwitch.setSummary(if (root) R.string.kill_switch_summary_root else R.string.kill_switch_summary)
        }
        if (modes.size == serviceMode.entryValues?.size) return
        serviceMode.entryValues = Array<CharSequence>(modes.size) { modes[it].first }
        serviceMode.entries = Array<CharSequence>(modes.size) { getString(modes[it].second) }
    }

    private fun refreshStates() {
        if (!::battery.isInitialized) return
        showRootSettings()
        val context = requireContext()
        battery.setSummary(
            when (BatteryOptimizations.state(context)) {
                BatteryOptimizations.State.UNRESTRICTED -> R.string.battery_state_unrestricted
                BatteryOptimizations.State.OPTIMIZED -> R.string.battery_state_optimized
                BatteryOptimizations.State.RESTRICTED -> R.string.battery_state_restricted
            }
        )
        val alwaysOnState = AlwaysOnVpn.state()
        val alwaysOnSummary = when (alwaysOnState) {
            AlwaysOnVpn.State.OFF -> R.string.always_on_vpn_off
            AlwaysOnVpn.State.ON -> R.string.always_on_vpn_on
            AlwaysOnVpn.State.LOCKDOWN -> R.string.always_on_vpn_lockdown
            AlwaysOnVpn.State.UNKNOWN -> R.string.always_on_vpn_unknown
        }
        if (!managedGate.isConfirmedManaged) alwaysOn.setSummary(alwaysOnSummary)
        val superseded = alwaysOnState == AlwaysOnVpn.State.ON || alwaysOnState == AlwaysOnVpn.State.LOCKDOWN
        autoConnect.setSummary(if (superseded) R.string.auto_connect_superseded else R.string.auto_connect_summary)
        managedGate.disablePending(this, MANAGED_GENERAL_KEYS)
        managedLockJob?.cancel()
        managedLockJob = lifecycleScope.launch {
            val managed = ManagedSettingsUi.isActiveProfileGroupManaged()
            if (!isAdded) return@launch
            if (managed) {
                managedGate.markManaged()
                val label = getString(R.string.managed_by_provider)
                managedGate.lockPreference(findPreference(Key.SERVICE_MODE), label)
                managedGate.lockSwitch(findPreference(Key.ALLOW_BYPASS), false, label)
                managedGate.lockPreference(findPreference(KEY_ROOT_SETTINGS), label)
                managedGate.lockSwitch(killSwitch, false, label)
                managedGate.lockPreference(alwaysOn, label)
                rootSettings.isVisible = false
            } else {
                managedGate.markUnmanaged()
                managedGate.unlock(findPreference(Key.SERVICE_MODE), enabled = true)
                managedGate.unlock(
                    findPreference(Key.ALLOW_BYPASS),
                    enabled = true,
                    restoredChecked = DataStore.allowBypass,
                )
                managedGate.unlock(findPreference(KEY_ROOT_SETTINGS), enabled = true)
                managedGate.unlock(killSwitch, enabled = true, restoredChecked = DataStore.killSwitch)
                managedGate.unlock(alwaysOn, enabled = true)
                showRootSettings()
                alwaysOn.setSummary(alwaysOnSummary)
            }
        }
    }

    private companion object {
        const val KEY_ALWAYS_ON_VPN = "alwaysOnVpn"
        const val KEY_BATTERY_OPTIMIZATION = "batteryOptimization"
        const val KEY_BACKGROUND_RESTRICTIONS = "backgroundRestrictions"
        const val KEY_UPDATES = "cag_updates"
        const val KEY_ROOT_SETTINGS = "rootSettings"
        val MANAGED_GENERAL_KEYS = listOf(
            Key.SERVICE_MODE,
            Key.ALLOW_BYPASS,
            KEY_ROOT_SETTINGS,
            SettingsRegistry.KILL_SWITCH.key,
            KEY_ALWAYS_ON_VPN,
        )
    }
}

/** Theme, language, profile list and notification options (all Android-only). */
class AppearanceSettingsFragment : SettingsScreenFragment(R.xml.settings_appearance) {

    override fun onViewCreated(view: View, savedInstanceState: android.os.Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        findPreference<SimpleMenuPreference>("qmobileSurfaceTheme")?.let(::showSurfaceChoice)
    }

    override fun onResume() {
        super.onResume()
        // The menu is not stored: recreate would restore whatever label was showing.
        findPreference<SimpleMenuPreference>("qmobileSurfaceTheme")?.let(::showSurfaceChoice)
    }

    override fun bind() {
        pref<Preference>("qmobileEditLayout").setOnPreferenceClickListener {
            startActivity(android.content.Intent(requireContext(), app.rawline.mobile.ui.MobileLayoutEditorActivity::class.java)); true
        }
        pref<SimpleMenuPreference>("qmobileSurfaceTheme").apply {
            showSurfaceChoice(this)
            setOnPreferenceChangeListener { _, selected ->
                DataStore.uiStyle = when (selected) {
                    "pastel-dark", "pastel-light" -> "pastel"
                    "grey" -> "grey"
                    "winter" -> "winter"
                    else -> "new"
                }
                DataStore.amoledTheme = false
                DataStore.nightTheme = if (selected == "light" || selected == "pastel-light") 2 else 1
                Theme.currentNightMode = DataStore.nightTheme
                // The recreated host applies night mode. Applying it here as well
                // causes a second recreation while the old preference row is rebinding.
                applyThemeInstantly()
                true
            }
        }
        pref<SimpleMenuPreference>(Key.APP_LANGUAGE).setOnPreferenceChangeListener { _, newValue ->
            AppLocale.apply(newValue as String)
            true
        }
        for (key in listOf("qmobileNotificationSpeed", Key.SHOW_DIRECT_SPEED, Key.SHOW_GROUP_IN_NOTIFICATION)) {
            pref<SwitchPreference>(key).setOnPreferenceChangeListener { _, _ ->
                view?.post { SagerNet.refreshNotification() }
                true
            }
        }
        pref<Preference>(Key.NOTIFICATION_ACTIONS).apply {
            summary = notificationActionsSummary()
            setOnPreferenceClickListener {
                pickNotificationActions(this)
                true
            }
        }
    }

    private fun notificationActionsSummary(): String {
        val names = resources.getStringArray(R.array.notification_action_entries)
        val values = resources.getStringArray(R.array.notification_action_values)
        return ServiceNotification.notificationActions().mapNotNull { value -> names.getOrNull(values.indexOf(value)) }
            .joinToString(", ").ifEmpty { getString(androidx.preference.R.string.not_set) }
    }

    private fun pickNotificationActions(preference: Preference) {
        val builder = MobileAlertDialogBuilder(requireContext())
        val dialogContext = builder.context
        val values = resources.getStringArray(R.array.notification_action_values)
        val chosen = ServiceNotification.notificationActions()
        val padding = (20 * resources.displayMetrics.density).toInt()
        val rows = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, 0, padding, 0)
        }
        val checkboxes = resources.getStringArray(R.array.notification_action_entries).mapIndexed { i, label ->
            AppCompatCheckBox(dialogContext).apply {
                text = label
                isSingleLine = false
                isChecked = values[i] in chosen
                rows.addView(this, LinearLayout.LayoutParams(-1, -2))
            }
        }
        fun updateEnabled() {
            val full = checkboxes.count { it.isChecked } >= ServiceNotification.MAX_ACTIONS
            checkboxes.forEach { it.isEnabled = it.isChecked || !full }
        }
        checkboxes.forEach { it.setOnCheckedChangeListener { _, _ -> updateEnabled() } }
        updateEnabled()
        val scroller = ScrollView(MobilePalette.scrollContext(dialogContext)).apply { addView(rows) }
        builder.setTitle(preference.title)
            .setView(scroller)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                DataStore.configurationStore.putStringList(Key.NOTIFICATION_ACTIONS, values.filterIndexed { i, _ -> checkboxes[i].isChecked })
                preference.summary = notificationActionsSummary()
                SagerNet.refreshNotification()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showSurfaceChoice(preference: SimpleMenuPreference) {
        preference.value = when {
            app.rawline.mobile.ui.MobileStyle.pastel ->
                if (app.rawline.mobile.ui.MobilePalette.light) "pastel-light" else "pastel-dark"
            app.rawline.mobile.ui.MobileStyle.grey -> "grey"
            app.rawline.mobile.ui.MobileStyle.winter -> "winter"
            DataStore.nightTheme == 2 -> "light"
            else -> "oled"
        }
    }

    // Appearance changes apply at once: the recreated host applies the theme and the AMOLED overlay
    // from DataStore in onCreate; posted to the next frame to stay out of the running preference/dialog transaction
    private fun applyThemeInstantly() {
        val host = activity ?: return
        host.window?.decorView?.post {
            if (!host.isFinishing && !host.isDestroyed) {
                app.rawline.mobile.ui.MobileScreenMotion.holdForRecreate(host) {
                    if (!host.isFinishing && !host.isDestroyed) ActivityCompat.recreate(host)
                }
            }
        }
    }

    private companion object {
        const val KEY_NOTIFICATION_PERMISSION = "notificationPermission"
    }
}
