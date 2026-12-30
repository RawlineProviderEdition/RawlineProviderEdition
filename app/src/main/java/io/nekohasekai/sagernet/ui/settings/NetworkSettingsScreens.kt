package app.rawline.mobile.ui.settings

import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreference
import app.rawline.mobile.Key
import app.rawline.mobile.R
import app.rawline.mobile.ui.holdFirstFrame
import androidx.lifecycle.lifecycleScope
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.database.RouteManager
import app.rawline.mobile.database.SettingValidators
import app.rawline.mobile.database.SettingsRegistry
import app.rawline.mobile.database.preference.EditTextPreferenceModifiers
import app.rawline.mobile.group.RemoteRouteUpdater
import app.rawline.mobile.ktx.needReload
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.policy.SubscriptionAccessPolicy
import app.rawline.mobile.ui.AppManagerActivity
import app.rawline.mobile.ui.GroupSettingsActivity
import app.rawline.mobile.ui.MainActivity
import app.rawline.mobile.ui.route.RouteQuickSwitch
import app.rawline.mobile.validation.Empty
import app.rawline.mobile.validation.Family
import app.rawline.mobile.validation.Severity
import app.rawline.mobile.validation.Validation
import app.rawline.mobile.validation.vtr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.matsuri.nb4a.ui.EditConfigPreference
import moe.matsuri.nb4a.ui.MTUPreference
import moe.matsuri.nb4a.ui.SimpleMenuPreference
import kotlin.math.abs

/**
 * The mixed inbound (Basic Settings › Inbound Settings) and the DNS server port (Basic Settings › Core), plus the
 * Android system HTTP proxy switch and its bypass list.
 */
open class InboundSettingsFragment(@androidx.annotation.XmlRes preferences: Int = R.xml.settings_inbound) : SettingsScreenFragment(preferences) {
    private val inboundGate = ManagedPreferenceGate()
    private var inboundLockJob: kotlinx.coroutines.Job? = null
    private var syncInboundUi: (() -> Unit)? = null

    override fun beforeInflate() {
        DataStore.initGlobal()
    }

    override fun bind() {
        val port = pref<EditTextPreference>(SettingsRegistry.INBOUND_SOCKS_PORT.key)
        val httpPort = pref<EditTextPreference>(SettingsRegistry.INBOUND_HTTP_PORT.key)
        val randomPort = pref<SwitchPreference>(SettingsRegistry.RANDOM_INBOUND_PORT.key)
        val allowLan = pref<SwitchPreference>(KEY_ALLOW_LAN)
        val auth = pref<SwitchPreference>(SettingsRegistry.INBOUND_AUTH.key)
        val user = pref<EditTextPreference>(SettingsRegistry.INBOUND_USER.key)
        val pass = pref<EditTextPreference>(SettingsRegistry.INBOUND_PASS.key)
        findPreference<Preference>("qmobileResetSocks")?.setOnPreferenceClickListener {
            DataStore.inboundUser = "rawline_"+java.util.UUID.randomUUID().toString().take(8)
            DataStore.inboundPass = java.util.UUID.randomUUID().toString().replace("-", "")
            user.text=DataStore.inboundUser;pass.text=DataStore.inboundPass
            needReload();true
        }
        val appendHttpProxy = pref<SwitchPreference>(Key.APPEND_HTTP_PROXY)
        val httpProxyBypass = pref<EditTextPreference>(Key.HTTP_PROXY_BYPASS)
        val dnsInPort = pref<EditTextPreference>(SettingsRegistry.CORE_DNS_IN_PORT.key)

        // The four local listeners need distinct ports; the Clash and sing-box API ports are on the Core screen.
        gateText(port.key, SettingChecks.listenPort(SettingChecks.Listener.MIXED), invalid = R.string.invalid_port, valid = SettingValidators::isPort)
        port.setOnBindEditTextListener(EditTextPreferenceModifiers.Port)
        checkText(httpPort.key, R.string.invalid_port, valid = { SettingValidators.isPort(it) && it.toIntOrNull()!=DataStore.inboundSocksPort })
        httpPort.setOnBindEditTextListener(EditTextPreferenceModifiers.Port)
        // dialog_basic_settings.cpp:255-256.
        gateText(dnsInPort.key, SettingChecks.listenPort(SettingChecks.Listener.DNS), invalid = R.string.invalid_port, valid = SettingValidators::isPort)
        dnsInPort.setOnBindEditTextListener(EditTextPreferenceModifiers.Port)
        checkText(pass.key,R.string.qmobile_socks_password_invalid,valid={ it.length>=32 })
        pass.setOnBindEditTextListener { it.inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }
        // The address itself has no field: the LAN switch writes it, so a restored one that is not an IP marks the switch.
        validation.bind(KEY_ALLOW_LAN) {
            val address = DataStore.inboundAddress
            Validation.ip(address).ifEmpty { null }?.let { vtr(R.string.validation_form_issue, address, it) }.orEmpty()
        }
        pass.summaryProvider = GroupSettingsActivity.PasswordSummaryProvider
        httpProxyBypass.setOnBindEditTextListener(EditTextPreferenceModifiers.Hosts)
        httpProxyBypass.summaryProvider = LinesSummaryProvider(maxLines = 1)
        pref<EditConfigPreference>(SettingsRegistry.CUSTOM_INBOUND.key).useConfigStore(SettingsRegistry.CUSTOM_INBOUND.key)

        allowLan.isChecked = DataStore.allowLanAccess
        // This legacy switch binds the proxy-only listener; VPN sharing has its own explicit switch.
        allowLan.isVisible = !DataStore.captureMode && findPreference<Preference>(SettingsRegistry.LAN_SHARING_ENABLED.key)==null
        allowLan.setOnPreferenceChangeListener { _, newValue ->
            if (inboundGate.isLocked) return@setOnPreferenceChangeListener false
            DataStore.inboundAddress = if (newValue as Boolean) SettingsRegistry.LAN_ADDRESS else SettingsRegistry.LOOPBACK_ADDRESS
            needReload()
            true
        }

        var mixedDisabled = DataStore.disableMixedInbound
        fun updateHttpProxyState(authOn: Boolean = auth.isChecked, append: Boolean = appendHttpProxy.isChecked) {
            val locked = inboundGate.isLocked
            appendHttpProxy.isEnabled = !locked && !mixedDisabled && !authOn
            if (!inboundGate.isConfirmedManaged) {
                appendHttpProxy.summary = getString(
                    when {
                        mixedDisabled -> R.string.append_http_proxy_mixed_disabled
                        authOn -> R.string.append_http_proxy_auth_on
                        else -> R.string.append_http_proxy_sum
                    }
                )
            }
            httpProxyBypass.isEnabled = !locked && appendHttpProxy.isEnabled && append
        }

        fun updateMixedState(disabled: Boolean) {
            mixedDisabled = disabled
            val locked = inboundGate.isLocked
            val sharing = !locked && DataStore.lanSharingEnabled && DataStore.captureMode
            if (sharing && !auth.isChecked) auth.isChecked = true
            for (p in listOf(port, httpPort, randomPort, allowLan, auth, user, pass)) p.isEnabled = !disabled
            randomPort.isEnabled = !locked && !disabled && !sharing
            allowLan.isEnabled = !locked && !disabled
            auth.isEnabled = !locked && !disabled && !sharing
            if (!inboundGate.isConfirmedManaged) {
                if (disabled && !sharing) {
                    port.summaryProvider = null
                    port.summary = getString(R.string.mixed_inbound_disabled)
                } else {
                    port.summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
                }
            }
            port.isEnabled = !locked && (!disabled || sharing)
            httpPort.isEnabled = !locked && (!disabled || sharing)
            user.isEnabled = sharing || (!disabled && auth.isChecked)
            pass.isEnabled = sharing || (!disabled && auth.isChecked)
            if (locked) {
                findPreference<Preference>(SettingsRegistry.LAN_SHARING_ENABLED.key)?.isEnabled = false
                findPreference<Preference>(SettingsRegistry.CUSTOM_INBOUND.key)?.isEnabled = false
            }
            updateHttpProxyState()
        }
        syncInboundUi = { updateMixedState(DataStore.disableMixedInbound) }
        updateMixedState(mixedDisabled)
        findPreference<SwitchPreference>(SettingsRegistry.LAN_SHARING_ENABLED.key)?.setOnPreferenceChangeListener { _, value ->
            if (inboundGate.isLocked) return@setOnPreferenceChangeListener false
            DataStore.lanSharingEnabled = value as Boolean
            if(DataStore.serviceMode == Key.MODE_PROXY) DataStore.inboundAddress = if(value) SettingsRegistry.LAN_ADDRESS else SettingsRegistry.LOOPBACK_ADDRESS
            updateMixedState(mixedDisabled)
            needReload()
            true
        }
        pref<SwitchPreference>(SettingsRegistry.DISABLE_MIXED_INBOUND.key).setOnPreferenceChangeListener { _, newValue ->
            val disabled = newValue as Boolean
            if (disabled && DataStore.serviceMode == Key.MODE_PROXY) {
                Toast.makeText(
                    requireContext(),
                    getString(R.string.disable_mixed_inbound_proxy_toast, DataStore.inboundSocksPort),
                    Toast.LENGTH_LONG
                ).show()
            }
            updateMixedState(disabled)
            needReload()
            true
        }
        auth.setOnPreferenceChangeListener { _, newValue ->
            if (inboundGate.isLocked) return@setOnPreferenceChangeListener false
            val enabled = newValue as Boolean
            user.isEnabled = DataStore.lanSharingEnabled || enabled
            pass.isEnabled = DataStore.lanSharingEnabled || enabled
            updateHttpProxyState(authOn = enabled)
            needReload()
            true
        }
        appendHttpProxy.setOnPreferenceChangeListener { _, newValue ->
            if (inboundGate.isLocked) return@setOnPreferenceChangeListener false
            updateHttpProxyState(append = newValue as Boolean)
            needReload()
            true
        }
        // VpnService.Builder.setHttpProxy needs Android 10.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            appendHttpProxy.isVisible = false
            httpProxyBypass.isVisible = false
        }
        user.setOnPreferenceChangeListener { _, value ->
            if (value.toString().isBlank()) false else { needReload(); true }
        }
        reloadOn(randomPort.key, httpProxyBypass.key)
        applyManagedInboundLocks()
    }

    override fun onResume() {
        super.onResume()
        applyManagedInboundLocks()
    }

    protected suspend fun isActiveGroupManaged(): Boolean = ManagedSettingsUi.isActiveProfileGroupManaged()

    protected open fun applyManagedInboundLocks() {
        inboundGate.disablePending(this, MANAGED_INBOUND_KEYS)
        inboundLockJob?.cancel()
        inboundLockJob = lifecycleScope.launch {
            val managed = isActiveGroupManaged()
            if (!isAdded) return@launch
            if (managed) {
                inboundGate.markManaged()
                val label = getString(R.string.managed_by_provider)
                inboundGate.lockSwitch(findPreference(SettingsRegistry.RANDOM_INBOUND_PORT.key), true, label)
                inboundGate.lockSwitch(findPreference(KEY_ALLOW_LAN), false, label)
                inboundGate.lockSwitch(findPreference(SettingsRegistry.LAN_SHARING_ENABLED.key), false, label)
                inboundGate.lockSwitch(findPreference(SettingsRegistry.INBOUND_AUTH.key), true, label)
                inboundGate.lockSwitch(findPreference(Key.APPEND_HTTP_PROXY), false, label)
                inboundGate.lockPreference(findPreference(Key.HTTP_PROXY_BYPASS), label)
                inboundGate.lockPreference(findPreference(SettingsRegistry.CUSTOM_INBOUND.key), label)
                inboundGate.lockPreference(findPreference(SettingsRegistry.INBOUND_SOCKS_PORT.key), label)
                inboundGate.lockPreference(findPreference(SettingsRegistry.INBOUND_HTTP_PORT.key), label)
            } else {
                inboundGate.markUnmanaged()
                inboundGate.unlock(
                    findPreference(SettingsRegistry.RANDOM_INBOUND_PORT.key),
                    enabled = true,
                    restoredChecked = DataStore.randomInboundPort,
                )
                inboundGate.unlock(
                    findPreference(KEY_ALLOW_LAN),
                    enabled = true,
                    restoredChecked = DataStore.allowLanAccess,
                )
                inboundGate.unlock(
                    findPreference(SettingsRegistry.LAN_SHARING_ENABLED.key),
                    enabled = true,
                    restoredChecked = DataStore.lanSharingEnabled,
                )
                inboundGate.unlock(
                    findPreference(SettingsRegistry.INBOUND_AUTH.key),
                    enabled = true,
                    restoredChecked = DataStore.inboundAuth,
                )
                inboundGate.unlock(
                    findPreference(Key.APPEND_HTTP_PROXY),
                    enabled = true,
                    restoredChecked = DataStore.appendHttpProxy,
                )
                inboundGate.unlock(findPreference(Key.HTTP_PROXY_BYPASS), enabled = true)
                inboundGate.unlock(findPreference(SettingsRegistry.CUSTOM_INBOUND.key), enabled = true)
                inboundGate.unlock(findPreference(SettingsRegistry.INBOUND_SOCKS_PORT.key), enabled = true)
                inboundGate.unlock(findPreference(SettingsRegistry.INBOUND_HTTP_PORT.key), enabled = true)
                syncInboundUi?.invoke()
            }
        }
    }

    private companion object {
        const val KEY_ALLOW_LAN = "inboundAllowLan"
        val MANAGED_INBOUND_KEYS = listOf(
            SettingsRegistry.RANDOM_INBOUND_PORT.key,
            KEY_ALLOW_LAN,
            SettingsRegistry.LAN_SHARING_ENABLED.key,
            SettingsRegistry.INBOUND_AUTH.key,
            Key.APPEND_HTTP_PROXY,
            Key.HTTP_PROXY_BYPASS,
            SettingsRegistry.CUSTOM_INBOUND.key,
            SettingsRegistry.INBOUND_SOCKS_PORT.key,
            SettingsRegistry.INBOUND_HTTP_PORT.key,
        )
    }
}

/** Tun Settings: stack, MTU, IPv6, tun routing, private range bypass, per-app proxy and the tun addresses. */
open class TunSettingsFragment : InboundSettingsFragment(R.xml.settings_tun_combined) {
    /** Per-app proxy lives on the routing screen here; this screen has the switch only where its layout holds one. */
    private var proxyApps: SwitchPreference? = null
    private val tunGate = ManagedPreferenceGate()
    private var tunLockJob: kotlinx.coroutines.Job? = null

    override fun bind() {
        super.bind()
        LanSharingSettings.bind(this) { tunGate.isLocked }
        reloadOn(
            SettingsRegistry.VPN_MTU.key, SettingsRegistry.VPN_IPV6.key,
            SettingsRegistry.ENABLE_TUN_ROUTING.key, SettingsRegistry.BLOCK_UNOWNED_TUN.key, SettingsRegistry.BLOCK_UNOWNED_TUN_STRICT.key, SettingsRegistry.BLOCK_QUIC.key,
            SettingsRegistry.SNIFF_ROUTE_ONLY.key, SettingsRegistry.HTTP_PROXY_AUTH.key,
        )
        val stack = pref<SimpleMenuPreference>(SettingsRegistry.VPN_STACK.key)
        stack.summaryProvider = Preference.SummaryProvider<SimpleMenuPreference> { preference ->
            val selected = preference.entry ?: getString(R.string.tun_stack_auto)
            val description = when (preference.value) {
                "system" -> R.string.tun_stack_system_summary
                "gvisor" -> R.string.tun_stack_gvisor_summary
                "mixed" -> R.string.tun_stack_mixed_summary
                else -> R.string.tun_stack_summary
            }
            "$selected\n${getString(description)}"
        }
        stack.setOnPreferenceChangeListener { _, next ->
            if (stack.value.orEmpty() != next) view?.post { needReload() }
            true
        }
        val mtu = pref<MTUPreference>(SettingsRegistry.VPN_MTU.key)
        val vpnIpv6 = pref<SwitchPreference>(SettingsRegistry.VPN_IPV6.key)
        validation.bind(mtu.key, Validation.Rules.int(MIN_MTU.toLong(), MAX_MTU.toLong(), Empty.Required)).gate()
        validation.addRule(listOf(mtu.key, vpnIpv6.key), Severity.Warning, mtu.title?.toString()) {
            val value = Validation.toInt(mtu.value.orEmpty())
            if (!vpnIpv6.isChecked || value == null || value >= MIN_IPV6_MTU || value < MIN_MTU) ""
            else vtr(R.string.validation_mtu_ipv6, MIN_IPV6_MTU.toString())
        }

        val ranges = pref<StringListPreference>(SettingsRegistry.VPN_PRIVATE_RANGES.key)
        val bypass = pref<SwitchPreference>(KEY_BYPASS_PRIVATE_RANGES)
        bypass.isChecked = !DataStore.disablePrivateRangeBypass
        ranges.isEnabled = bypass.isChecked
        bypass.setOnPreferenceChangeListener { _, newValue ->
            DataStore.disablePrivateRangeBypass = !(newValue as Boolean)
            ranges.isEnabled = newValue
            needReload()
            true
        }
        val saved = DataStore.vpnPrivateRanges
        val widened = saved.map(SettingChecks::withPrefixLength)
        if (widened != saved) ranges.showUnsaved(widened.joinToString("\n"))
        reloadOn(ranges.key)
        // Checked only while the bypass is on: the list is disabled, neither checked nor used, while it is off.
        validation.bindLines(ranges.key, SettingChecks::privateRange).gate()
        pref<Preference>(KEY_RESTORE_RANGES).setOnPreferenceClickListener {
            ranges.text = SettingsRegistry.DEFAULT_PRIVATE_RANGES.joinToString("\n")
            needReload()
            true
        }

        val ipv4 = pref<EditTextPreference>(SettingsRegistry.VPN_TUN_IPV4_CIDR.key)
        val ipv6 = pref<EditTextPreference>(SettingsRegistry.VPN_TUN_IPV6_CIDR.key)
        gateText(ipv4.key, Validation.Rules.cidr(Family.V4), invalid = R.string.invalid_cidr) { SettingValidators.isCidr(it, ipv6 = false) }
        gateText(ipv6.key, Validation.Rules.cidr(Family.V6), invalid = R.string.invalid_cidr) { SettingValidators.isCidr(it, ipv6 = true) }
        pref<Preference>(KEY_RESTORE_ADDRESSES).setOnPreferenceClickListener {
            ipv4.text = SettingsRegistry.DEFAULT_TUN_IPV4_CIDR
            ipv6.text = SettingsRegistry.DEFAULT_TUN_IPV6_CIDR
            needReload()
            true
        }

        proxyApps = findPreference(Key.PROXY_APPS)
        // Only switching it on opens the app list: that screen turns per-app proxy on, so it could never go off here.
        proxyApps?.setOnPreferenceChangeListener { _, newValue ->
            if (tunGate.isLocked) return@setOnPreferenceChangeListener false
            if (newValue as Boolean) {
                DataStore.dirty = true
                startActivity(Intent(activity, AppManagerActivity::class.java))
            }
            true
        }
        applyProviderTunLocks()
        applyManagedTunLocks()
    }

    override fun onViewCreated(view: android.view.View, savedInstanceState: android.os.Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        LanSharingSettings.refresh(this).holdFirstFrame(view)
    }

    override fun onResume() {
        super.onResume()
        LanSharingSettings.refresh(this)
        proxyApps?.isChecked = DataStore.proxyApps
        applyProviderTunLocks()
        applyManagedTunLocks()
    }

    /** Unconditional Provider Edition TUN locks: Block QUIC, Bypass private ranges, and HTTP proxy auth stay ON. */
    private fun applyProviderTunLocks() {
        val label = getString(R.string.managed_by_provider)
        fun lockSwitch(key: String, checked: Boolean) {
            findPreference<SwitchPreference>(key)?.apply {
                isPersistent = false
                isChecked = checked
                isEnabled = false
                summaryProvider = null
                summary = label
            }
        }
        fun lockPref(key: String) {
            findPreference<Preference>(key)?.apply {
                isEnabled = false
                summaryProvider = null
                summary = label
            }
        }
        lockSwitch(SettingsRegistry.BLOCK_QUIC.key, true)
        lockSwitch(KEY_BYPASS_PRIVATE_RANGES, true)
        lockPref(SettingsRegistry.VPN_PRIVATE_RANGES.key)
        lockPref(KEY_RESTORE_RANGES)
        lockSwitch(SettingsRegistry.HTTP_PROXY_AUTH.key, true)
    }

    private fun applyManagedTunLocks() {
        tunGate.disablePending(this, MANAGED_TUN_KEYS)
        tunLockJob?.cancel()
        tunLockJob = lifecycleScope.launch {
            val managed = isActiveGroupManaged()
            if (!isAdded) return@launch
            if (managed) {
                tunGate.markManaged()
                val label = getString(R.string.managed_by_provider)
                tunGate.lockSwitch(findPreference(SettingsRegistry.ENABLE_TUN_ROUTING.key), true, label)
                tunGate.lockSwitch(
                    findPreference(SettingsRegistry.BLOCK_UNOWNED_TUN.key),
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
                    label,
                )
                tunGate.lockSwitch(findPreference(SettingsRegistry.BLOCK_UNOWNED_TUN_STRICT.key), true, label)
                tunGate.lockPreference(findPreference<SwitchPreference>(Key.PROXY_APPS), label)
                tunGate.lockPreference(findPreference(KEY_SHARING_QR), label)
            } else {
                tunGate.markUnmanaged()
                tunGate.unlock(
                    findPreference(SettingsRegistry.ENABLE_TUN_ROUTING.key),
                    enabled = true,
                    restoredChecked = DataStore.enableTunRouting,
                )
                tunGate.unlock(
                    findPreference(SettingsRegistry.BLOCK_UNOWNED_TUN.key),
                    enabled = true,
                    restoredChecked = DataStore.blockUnownedTun,
                )
                tunGate.unlock(
                    findPreference(SettingsRegistry.BLOCK_UNOWNED_TUN_STRICT.key),
                    enabled = true,
                    restoredChecked = DataStore.blockUnownedTunStrict,
                )
                tunGate.unlock(findPreference<SwitchPreference>(Key.PROXY_APPS), enabled = true)
                tunGate.unlock(findPreference(KEY_SHARING_QR), enabled = true)
            }
        }
    }

    private companion object {
        const val MIN_MTU = 1000
        const val MAX_MTU = 10000
        const val MIN_IPV6_MTU = 1280
        const val KEY_BYPASS_PRIVATE_RANGES = "tunBypassPrivateRanges"
        const val KEY_RESTORE_RANGES = "tunRestoreRanges"
        const val KEY_RESTORE_ADDRESSES = "tunRestoreAddresses"
        const val KEY_SHARING_QR = "sharingQr"
        val MANAGED_TUN_KEYS = listOf(
            SettingsRegistry.ENABLE_TUN_ROUTING.key,
            SettingsRegistry.BLOCK_UNOWNED_TUN.key,
            SettingsRegistry.BLOCK_UNOWNED_TUN_STRICT.key,
            Key.PROXY_APPS,
            KEY_SHARING_QR,
        )
    }
}

/**
 * Routing Settings › Common (domain strategies, rule-set mirror), AdBlock and the remote route profile auto update;
 * the route profiles themselves live on the Route screen.
 */
class RoutingSettingsFragment : SettingsScreenFragment(R.xml.settings_routing) {
    private var routeNameReady = false
    private var routeLoad: kotlinx.coroutines.Job? = null
    private val routingGate = ManagedPreferenceGate()

    override fun onViewCreated(view: android.view.View, savedInstanceState: android.os.Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Keep the previous screen until the real route name has been bound and measured.
        app.rawline.mobile.ui.FirstFrame.hold(view) { routeNameReady }
        showCurrentRoute()
    }


    override fun bind() {
        pref<Preference>("ipLists").setOnPreferenceClickListener {
            startActivity(android.content.Intent(requireContext(), app.rawline.mobile.ui.iplist.IpListsActivity::class.java))
            true
        }
        pref<SwitchPreference>(Key.PROXY_APPS).setOnPreferenceChangeListener { _, newValue ->
            if (routingGate.isLocked) return@setOnPreferenceChangeListener false
            if (newValue as Boolean) startActivity(Intent(activity, AppManagerActivity::class.java))
            DataStore.dirty = true
            true
        }
        routingGate.disablePending(this, MANAGED_ROUTING_KEYS)
        pref<Preference>("routingApplications").setOnPreferenceClickListener {
            startActivity(Intent(activity, AppManagerActivity::class.java))
            true
        }

        pref<Preference>(KEY_ROUTE_PROFILES).setOnPreferenceClickListener {
            if (routingGate.isLocked) return@setOnPreferenceClickListener true
            (activity as? MainActivity)?.displayFragment(app.rawline.mobile.ui.RouteFragment())
            true
        }
        pref<Preference>(KEY_CURRENT_ROUTE).setOnPreferenceClickListener {
            RouteQuickSwitch.show(this) { showCurrentRoute() }
            true
        }

        reloadOn(
            SettingsRegistry.OUTBOUND_DOMAIN_STRATEGY.key, SettingsRegistry.DOMAIN_STRATEGY.key,
            SettingsRegistry.RULESET_MIRROR.key, SettingsRegistry.ADBLOCK_ENABLE.key,
        )
        for ((key, note) in listOf(
            SettingsRegistry.OUTBOUND_DOMAIN_STRATEGY.key to R.string.outbound_domain_strategy_sum,
            SettingsRegistry.DOMAIN_STRATEGY.key to R.string.resolve_domain_strategy_sum,
        )) {
            pref<SimpleMenuPreference>(key).summaryProvider =
                Preference.SummaryProvider<SimpleMenuPreference> { "${it.entry}\n${getString(note)}" }
        }

        val enabled = pref<SwitchPreference>(KEY_AUTO_UPDATE)
        val interval = pref<EditTextPreference>(KEY_AUTO_UPDATE_INTERVAL)
        fun minutes() = abs(DataStore.routeAutoUpdate).takeIf { it > 0 } ?: -SettingsRegistry.ROUTE_AUTO_UPDATE.default

        enabled.isChecked = DataStore.routeAutoUpdate > 0
        interval.text = minutes().toString()
        interval.isEnabled = enabled.isChecked
        interval.summaryProvider = Preference.SummaryProvider<EditTextPreference> {
            getString(R.string.auto_update_interval_sum, minutes())
        }
        interval.setOnBindEditTextListener(EditTextPreferenceModifiers.Number)

        enabled.setOnPreferenceChangeListener { _, newValue ->
            val on = newValue as Boolean
            DataStore.routeAutoUpdate = if (on) minutes() else -minutes()
            interval.isEnabled = on
            RemoteRouteUpdater.schedule()
            true
        }
        interval.setOnPreferenceChangeListener { _, newValue ->
            val value = newValue?.toString()?.trim()?.toIntOrNull() ?: return@setOnPreferenceChangeListener false
            DataStore.routeAutoUpdate = if (enabled.isChecked) value else -value
            RemoteRouteUpdater.schedule()
            true
        }
        validation.bind(interval.key, SettingChecks.autoUpdateMinutes).gate()
    }

    override fun onResume() {
        super.onResume()
        // Setting it writes the store, and any write asks for a service reload: only when it really changed.
        pref<SwitchPreference>(Key.PROXY_APPS).apply { if (isChecked != DataStore.proxyApps) isChecked = DataStore.proxyApps }
        routingGate.disablePending(this, MANAGED_ROUTING_KEYS)
        showCurrentRoute()
    }

    private fun showCurrentRoute() {
        if (routeLoad?.isActive == true) return
        routeLoad = lifecycleScope.launch {
            try {
                val (name, managed, providerRouteName) = withContext(Dispatchers.IO) {
                    val activeGroupId = listOf(DataStore.currentProfile, DataStore.selectedProxy)
                        .firstOrNull { it > 0L }
                        ?.let { ProfileManager.getProfile(it)?.groupId }
                        ?: DataStore.currentGroupId()
                    val activeGroup = activeGroupId.takeIf { it > 0L }?.let { GroupRepo.get(it) }
                    val isManaged = SubscriptionAccessPolicy.isManaged(activeGroup)
                    val providerName = if (isManaged && activeGroup != null) {
                        JsonInput.parseObjectOrNull(activeGroup.subOptions.providerRouting)
                            ?.string("Name")
                            ?.trim()
                            .orEmpty()
                            .ifBlank { activeGroup.subOptions.routingProvider.trim() }
                    } else {
                        ""
                    }
                    Triple(RouteManager.current().name, isManaged, providerName)
                }
                if (!isAdded) return@launch
                if (managed) {
                    routingGate.markManaged()
                    val label = getString(R.string.managed_by_provider)
                    findPreference<Preference>(KEY_CURRENT_ROUTE)?.summary =
                        if (providerRouteName.isNotBlank()) "$providerRouteName · $label" else label
                    routingGate.lockPreference(findPreference<SwitchPreference>(Key.PROXY_APPS), label)
                    routingGate.lockPreference(findPreference(KEY_ROUTE_PROFILES), label)
                    routingGate.lockPreference(findPreference(KEY_XRAY_GEO), label)
                } else {
                    routingGate.markUnmanaged()
                    findPreference<Preference>(KEY_CURRENT_ROUTE)?.summary = name
                    routingGate.unlock(findPreference<SwitchPreference>(Key.PROXY_APPS), enabled = true)
                    routingGate.unlock(findPreference(KEY_ROUTE_PROFILES), enabled = true)
                    routingGate.unlock(findPreference(KEY_XRAY_GEO), enabled = true)
                }
            } finally {
                routeNameReady = true
                view?.requestLayout()
            }
        }
    }

    private companion object {
        const val KEY_AUTO_UPDATE = "routeAutoUpdateEnabled"
        const val KEY_AUTO_UPDATE_INTERVAL = "routeAutoUpdateInterval"
        const val KEY_ROUTE_PROFILES = "routeProfiles"
        const val KEY_CURRENT_ROUTE = "currentRouteProfile"
        const val KEY_XRAY_GEO = "xrayGeoSettingsEntry"
        val MANAGED_ROUTING_KEYS = listOf(Key.PROXY_APPS, KEY_ROUTE_PROFILES, KEY_XRAY_GEO)
    }
}
