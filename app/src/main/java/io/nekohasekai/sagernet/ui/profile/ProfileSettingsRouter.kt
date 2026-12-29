package app.rawline.mobile.ui.profile

import android.content.Context
import android.content.Intent
import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.outbound.OutboundFactory

/** The editor activity of a desktop profile type string ("custom" and unknown types open the raw JSON editor). */
fun settingsActivityFor(type: String): Class<out ProfileSettingsActivity<*>> =
    when (OutboundFactory.canonicalType(type)) {
        "qwdtt", "csqtt", "mrtt", "wdttplus", "freeturn", "openflux", "openfluxkey", "olcrtc", "dnstt", "vaydns", "slipstream", "masterdns", "cottendns", "soar", "s3bypass", "aivpn", "sstp", "l2tp", "ikev2" -> NativeTransportSettingsActivity::class.java
        "socks" -> SocksSettingsActivity::class.java
        "http" -> HttpSettingsActivity::class.java
        "shadowsocks" -> ShadowsocksSettingsActivity::class.java
        "shadowsocksr" -> ShadowsocksRSettingsActivity::class.java
        "vmess" -> VMessSettingsActivity::class.java
        "vless" -> VlessSettingsActivity::class.java
        "xrayvless" -> XrayVlessSettingsActivity::class.java
        "trojan" -> TrojanSettingsActivity::class.java
        "hysteria" -> HysteriaSettingsActivity::class.java
        "tuic" -> TuicSettingsActivity::class.java
        "juicity" -> JuicitySettingsActivity::class.java
        "anytls" -> AnyTLSSettingsActivity::class.java
        "shadowtls" -> ShadowTLSSettingsActivity::class.java
        "ssh" -> SSHSettingsActivity::class.java
        "naive" -> NaiveSettingsActivity::class.java
        "mieru" -> MieruSettingsActivity::class.java
        "snell" -> SnellSettingsActivity::class.java
        "wireguard" -> WireGuardSettingsActivity::class.java
        "trusttunnel" -> TrustTunnelSettingsActivity::class.java
        "dnstt" -> DnsttSettingsActivity::class.java
        "masterdns" -> MasterDnsSettingsActivity::class.java
        "direct" -> DirectSettingsActivity::class.java
        "masque" -> MasqueSettingsActivity::class.java
        "masque-client" -> MasqueClientSettingsActivity::class.java
        "openvpn" -> OpenVpnSettingsActivity::class.java
        "openconnect" -> OpenConnectSettingsActivity::class.java
        "tailscale" -> TailscaleSettingsActivity::class.java
        "netbird" -> NetBirdSettingsActivity::class.java
        "sudoku" -> SudokuSettingsActivity::class.java
        "chain" -> ChainSettingsActivity::class.java
        "autoselector" -> AutoSelectorSettingsActivity::class.java
        else -> CustomSettingsActivity::class.java
    }

fun ProxyEntity.profileSettingsIntent(ctx: Context, isSubscription: Boolean): Intent =
    Intent(ctx, settingsActivityFor(type)).apply {
        putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, id)
        putExtra(ProfileSettingsActivity.EXTRA_IS_SUBSCRIPTION, isSubscription)
    }
