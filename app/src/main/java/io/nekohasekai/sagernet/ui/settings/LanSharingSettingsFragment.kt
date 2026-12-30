package app.rawline.mobile.ui.settings

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.SwitchPreference
import app.rawline.mobile.R
import app.rawline.mobile.SagerNet
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.SettingsRegistry
import app.rawline.mobile.ktx.needReload
import app.rawline.mobile.utils.ru
import app.rawline.mobile.widget.QRCodeDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface

object LanSharingSettings {
    private var cachedAddresses: String? = null
    private var cachedIps: List<String> = emptyList()
    fun bind(
        fragment: androidx.preference.PreferenceFragmentCompat,
        isLocked: () -> Boolean = { false },
    ) {
        fragment.findPreference<Preference>("sharingAddresses")!!.summary =
            cachedAddresses ?: fragment.getString(R.string.lan_sharing_loading)
        fragment.findPreference<Preference>("sharingAddresses")!!.setOnPreferenceClickListener {
            SagerNet.trySetPrimaryClip(it.summary?.toString().orEmpty()); true
        }
        fragment.findPreference<Preference>("sharingQr")?.apply {
            title = ru("Поделиться VPN по QR-коду")
            summary = ru("Быстрое подключение другого устройства без ввода пароля")
            setOnPreferenceClickListener {
                if (!isLocked()) showShareQr(fragment, isLocked)
                true
            }
        }
        fragment.findPreference<Preference>("sharingHotspot")!!.setOnPreferenceClickListener {
            runCatching { fragment.startActivity(Intent("android.settings.TETHER_SETTINGS")) }
                .onFailure { fragment.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
            true
        }
    }
    private fun showShareQr(
        fragment: androidx.preference.PreferenceFragmentCompat,
        isLocked: () -> Boolean,
    ) {
        if (isLocked()) return
        val ctx = fragment.requireContext()
        if (!DataStore.lanSharingEnabled) {
            DataStore.lanSharingEnabled = true
            fragment.findPreference<SwitchPreference>(SettingsRegistry.LAN_SHARING_ENABLED.key)?.isChecked = true
            fragment.needReload()
        }
        val ip = cachedIps.firstOrNull()
        if (ip.isNullOrBlank()) {
            Toast.makeText(ctx, fragment.getString(R.string.lan_sharing_no_address), Toast.LENGTH_LONG).show()
            return
        }
        val port = DataStore.inboundSocksPort
        val user = DataStore.inboundUser.trim()
        val pass = DataStore.inboundPass
        val useAuth = DataStore.inboundAuth || DataStore.lanSharingEnabled
        val creds = if (useAuth && (user.isNotEmpty() || pass.isNotEmpty())) {
            "${Uri.encode(user)}:${Uri.encode(pass)}@"
        } else ""
        val label = Uri.encode(Build.MODEL?.takeIf { it.isNotBlank() } ?: "Rawline")
        val link = "socks5://$creds$ip:$port#$label"
        QRCodeDialog(link, ru("Раздать VPN · $ip:$port")).show(fragment.parentFragmentManager, "lan-share-qr")
    }
    fun refresh(fragment: androidx.preference.PreferenceFragmentCompat) =
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val addresses=withContext(Dispatchers.IO) {
                runCatching { NetworkInterface.getNetworkInterfaces().toList().filter {
                    it.isUp && !it.isLoopback && listOf("tun","wg","rmnet","ccmni","pdp").none { prefix -> it.name.startsWith(prefix) }
                }.flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
                    .filter { it.isSiteLocalAddress }.mapNotNull { it.hostAddress }.distinct() }.getOrDefault(emptyList())
            }
            val summary=addresses.joinToString("\n").ifEmpty { fragment.getString(R.string.lan_sharing_no_address) }
            cachedIps=addresses
            cachedAddresses=summary
            fragment.findPreference<Preference>("sharingAddresses")?.let { preference ->
                if(preference.summary?.toString()!=summary) preference.summary=summary
            }
        }
}

/** Compatibility for a beta 1 screen restored by Android after an update. */
@androidx.annotation.Keep
class LanSharingSettingsFragment : TunSettingsFragment()
