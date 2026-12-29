package app.rawline.mobile.database

import android.os.Binder
import android.os.Build
import android.provider.Settings
import androidx.preference.PreferenceDataStore
import app.rawline.mobile.policy.SecureDefaultsMigration
import app.rawline.mobile.Key
import app.rawline.mobile.utils.Theme
import app.rawline.mobile.bg.BaseService
import app.rawline.mobile.bg.VpnService
import app.rawline.mobile.database.preference.OnPreferenceDataStoreChangeListener
import app.rawline.mobile.database.preference.RoomPreferenceDataStore
import app.rawline.mobile.database.preference.SettingsStore
import app.rawline.mobile.ktx.app
import app.rawline.mobile.ktx.boolean
import app.rawline.mobile.ktx.int
import app.rawline.mobile.ktx.long
import app.rawline.mobile.ktx.string
import app.rawline.mobile.ktx.stringToInt
import moe.matsuri.nb4a.TempDatabase
import java.util.UUID

object DataStore : OnPreferenceDataStoreChangeListener {

    // share service state in main & bg process
    @Volatile
    var serviceState = BaseService.State.Idle

    val configurationStore = SettingsStore({ SagerDatabase.instance }, SettingsRegistry::defaultOf)
    val profileCacheStore = RoomPreferenceDataStore(TempDatabase.profileCacheDao)

    // last used, but may not be running
    var currentProfile by configurationStore.long(Key.PROFILE_CURRENT)

    /** The involvedProfileIds of the config [currentProfile] last started with, for ProfileManager.runningUses. */
    var runningProfiles by configurationStore.stringList(Key.RUNNING_PROFILES)

    /** The routing profile the config [currentProfile] last started with was built with, 0 for a custom full config; read it through RouteManager.runningRouteId. */
    var runningRouteId by configurationStore.long(Key.RUNNING_ROUTE)

    var selectedProxy by configurationStore.long(Key.PROFILE_ID)

    // only in bg process
    @Volatile
    var vpnService: VpnService? = null
    @Volatile
    var baseService: BaseService.Interface? = null

    fun currentGroupId(): Long = GroupRepo.currentId()

    fun currentGroup(): ProxyGroup = GroupRepo.current()

    // ------------------------------------------------------------------------------------------------ Android-only

    var appTLSVersion by configurationStore.string(Key.APP_TLS_VERSION)
    var updateCheckAuto by configurationStore.boolean(Key.UPDATE_CHECK_AUTO) { true }
    var mobileListMode by configurationStore.string("qmobileListMode") { "groups" }
    var uiStyle by configurationStore.string("qmobileUiStyle") { "new" }
    var serverListRaised by configurationStore.boolean(Key.SERVER_LIST_RAISED)
    var providerGeoRestored by configurationStore.boolean(Key.PROVIDER_GEO_RESTORED)
    var updateSkippedVersionCode by configurationStore.long(Key.UPDATE_SKIPPED_VERSION_CODE)
    /** The profile id to restart once after an in-app update, 0 = none. */
    var resumeAfterUpdate by configurationStore.long(Key.RESUME_AFTER_UPDATE)
    var batteryPromptShown by configurationStore.boolean(Key.BATTERY_PROMPT_SHOWN)
    var logExportRedact by configurationStore.boolean(Key.LOG_EXPORT_REDACT) { true }
    /** The generated HWID used when ANDROID_ID is unavailable. */
    var hwidFallback by configurationStore.string(Key.HWID_FALLBACK)
    var wifiPermissionAsked by configurationStore.boolean(Key.WIFI_PERMISSION_ASKED)
    /** Why the last start failed, until the next start or until the user dismisses it. */
    var serviceError by configurationStore.string(Key.SERVICE_ERROR)
    /** [serviceError] asks for a working Direct DNS, so it offers the DNS settings instead of the logs. */
    var serviceErrorDns by configurationStore.boolean(Key.SERVICE_ERROR_DNS)
    /** [serviceError] is about Xray's geoip.dat / geosite.dat, so it offers the geo asset settings instead. */
    var serviceErrorGeo by configurationStore.boolean(Key.SERVICE_ERROR_GEO)
    /** [serviceError] is about remote rule-sets that could not be downloaded, so it offers to start without them. */
    var serviceErrorRuleSets by configurationStore.boolean(Key.SERVICE_ERROR_RULE_SETS)
    /** When (epoch ms) the user agreed to start without those rule-sets; the next start spends it, 0 = none. */
    var startWithoutRuleSets by configurationStore.long(Key.START_WITHOUT_RULE_SETS)
    var groupLayoutMode by configurationStore.stringToInt(Key.GROUP_LAYOUT_MODE) { 0 }

    var networkChangeResetConnections by configurationStore.boolean(Key.NETWORK_CHANGE_RESET_CONNECTIONS) { true }
    var wakeResetConnections by configurationStore.boolean(Key.WAKE_RESET_CONNECTIONS) { true }

    var appTheme by configurationStore.int(Key.APP_THEME) { Theme.GREY }
    var useSystemTheme by configurationStore.boolean(Key.USE_SYSTEM_THEME)
    var nightTheme by configurationStore.stringToInt(Key.NIGHT_THEME) { 1 }
    var amoledTheme by configurationStore.boolean(Key.AMOLED_THEME)
    var appLanguage by configurationStore.string(Key.APP_LANGUAGE) { "" }
    var mobileConnectedAt by configurationStore.long("mobile_connected_at")
    var testDefaults262Migrated by configurationStore.boolean("test_defaults_262_migrated")
    var mobilePinnedGroups by configurationStore.string("mobile_pinned_groups") { "" }
    var mobilePinnedProfiles by configurationStore.string(Key.MOBILE_PINNED_PROFILES) { "" }
    /** The desktop's warp_kept_profiles: WARP profiles of our own that a subscription's update leaves alone. */
    var warpKeptProfiles by configurationStore.string("warp_kept_profiles") { "" }

    var serviceMode by configurationStore.string(Key.SERVICE_MODE) { Key.MODE_VPN }
    val rootMode: Boolean get() = serviceMode == Key.MODE_ROOT

    /** The modes that capture the apps' traffic; their loopback listeners only serve Rawline itself. */
    val captureMode: Boolean get() = serviceMode == Key.MODE_VPN || rootMode

    var rootHideInterface by configurationStore.boolean(Key.ROOT_HIDE_INTERFACE) { true }
    var rootInterfaceName by configurationStore.string(Key.ROOT_INTERFACE_NAME) { "ifb9" }
    var rootPortLock by configurationStore.boolean(Key.ROOT_PORT_LOCK) { true }
    var rootDnsAllApps by configurationStore.boolean(Key.ROOT_DNS_ALL_APPS) { true }
    var rootOtherUsers by configurationStore.boolean(Key.ROOT_OTHER_USERS)
    var rootTether by configurationStore.boolean(Key.ROOT_TETHER) { true }
    var rootHotspotOnly by configurationStore.boolean(Key.ROOT_HOTSPOT_ONLY)
    var rootVpnRedirect by configurationStore.boolean(Key.ROOT_VPN_REDIRECT)
    var rootTproxy by configurationStore.boolean(Key.ROOT_TPROXY)
    var rootHideVpnService by configurationStore.boolean(Key.ROOT_HIDE_VPN_SERVICE)

    var showGroupInNotification by configurationStore.boolean(Key.SHOW_GROUP_IN_NOTIFICATION) { true }
    var showDirectSpeed by configurationStore.boolean(Key.SHOW_DIRECT_SPEED) { true }
    var alwaysShowAddress by configurationStore.boolean(Key.ALWAYS_SHOW_ADDRESS)
    var compactProfileRows by configurationStore.boolean(Key.COMPACT_PROFILE_ROWS)
    var compactGroupCards by configurationStore.boolean(Key.COMPACT_GROUP_CARDS)

    var logBufSize by configurationStore.int(Key.LOG_BUF_SIZE) { 0 }
    var hideFromRecentApps by configurationStore.boolean(Key.HIDE_FROM_RECENT_APPS)
    // The preview version whose hint was dismissed; the hint stays hidden for that version only
    var previewHintDismissedVersion by configurationStore.string(Key.PREVIEW_HINT_DISMISSED_VERSION) { "" }

    var allowAppsBypassVpn by configurationStore.boolean("allowAppsBypassVpn")
    var meteredNetwork by configurationStore.boolean(Key.METERED_NETWORK)
    var allowBypass by configurationStore.boolean(Key.ALLOW_BYPASS)
    var proxyApps by configurationStore.boolean(Key.PROXY_APPS)
    var bypass by configurationStore.boolean(Key.BYPASS_MODE) { true }
    var individual by configurationStore.string(Key.INDIVIDUAL)
    /** The VPN hands the mixed inbound to apps as the system HTTP proxy (only without inbound_auth). */
    var appendHttpProxy by configurationStore.boolean(Key.APPEND_HTTP_PROXY)
    var httpProxyBypass by configurationStore.string(Key.HTTP_PROXY_BYPASS) { "" }

    var webdavServer: String?
        get() = configurationStore.getString(Key.WEBDAV_SERVER)
        set(value) = configurationStore.putString(Key.WEBDAV_SERVER, value)

    var webdavUsername: String?
        get() = configurationStore.getString(Key.WEBDAV_USERNAME)
        set(value) = configurationStore.putString(Key.WEBDAV_USERNAME, value)

    var webdavPassword: String?
        get() = configurationStore.getString(Key.WEBDAV_PASSWORD)
        set(value) = configurationStore.putString(Key.WEBDAV_PASSWORD, value)

    var webdavPath: String?
        get() = configurationStore.getString(Key.WEBDAV_PATH) ?: "Rawline"
        set(value) = configurationStore.putString(Key.WEBDAV_PATH, value)

    /** This device in the WebDAV backup list: a random UUID made on first use, never backed up or restored. */
    val deviceId: String
        @Synchronized get() = configurationStore.getString(Key.DEVICE_ID)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().also { configurationStore.putString(Key.DEVICE_ID, it) }

    /** The name the user gave this device for WebDAV backups; empty = [defaultDeviceName]. */
    var deviceName by configurationStore.string(Key.DEVICE_NAME) { "" }

    fun effectiveDeviceName(): String = deviceName.trim().ifEmpty { defaultDeviceName() }

    /** The system's device name (Settings › About phone), else manufacturer and model. */
    fun defaultDeviceName(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            runCatching { Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME) }
                .getOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    }

    // ------------------------------------------------------------------------------------------------ desktop keys
    // SettingsRegistry: property = lowerCamelCase of the desktop key.

    // general
    var rememberEnable by SettingsRegistry.REMEMBER_ENABLE
    var relayDefaultQwdttMode by SettingsRegistry.RELAY_DEFAULT_QWDTT_MODE
    var relayDefaultWdttPlusMode by SettingsRegistry.RELAY_DEFAULT_WDTTPLUS_MODE
    var relayDefaultCsqttTransport by SettingsRegistry.RELAY_DEFAULT_CSQTT_TRANSPORT
    var relayDefaultCsqttSrtp by SettingsRegistry.RELAY_DEFAULT_CSQTT_SRTP
    var relayDefaultQwdttAuth by SettingsRegistry.RELAY_DEFAULT_QWDTT_AUTH
    var relayDefaultWdttplusAuth by SettingsRegistry.RELAY_DEFAULT_WDTTPLUS_AUTH
    var relayDefaultMrttAuth by SettingsRegistry.RELAY_DEFAULT_MRTT_AUTH
    var relayDefaultMrttTransport by SettingsRegistry.RELAY_DEFAULT_MRTT_TRANSPORT
    var relayImportDefaults by SettingsRegistry.RELAY_IMPORT_DEFAULTS
    var skipDeleteConfirmation by SettingsRegistry.SKIP_DELETE_CONFIRMATION
    var allowBetaUpdate by SettingsRegistry.ALLOW_BETA_UPDATE

    // inbound

    // hopefully hashCode = mHandle doesn't change, currently this is true from KitKat to Nougat
    private val userIndex by lazy { Binder.getCallingUserHandle().hashCode() }

    /** inbound_socks_port; a missing row means 2080 plus the Android user index. */
    var inboundSocksPort: Int
        get() = configurationStore.getRaw(SettingsRegistry.INBOUND_SOCKS_PORT.key)
            ?.let(SettingsRegistry.INBOUND_SOCKS_PORT::decode)
            ?: (SettingsRegistry.INBOUND_SOCKS_PORT.default + userIndex)
        set(value) = SettingsRegistry.INBOUND_SOCKS_PORT.write(configurationStore, value)

    var inboundAddress by SettingsRegistry.INBOUND_ADDRESS
    var inboundHttpPort: Int
        get() = configurationStore.getRaw(SettingsRegistry.INBOUND_HTTP_PORT.key)
            ?.let(SettingsRegistry.INBOUND_HTTP_PORT::decode)
            ?: (SettingsRegistry.INBOUND_HTTP_PORT.default + userIndex)
        set(value) = SettingsRegistry.INBOUND_HTTP_PORT.write(configurationStore, value)
    var disableMixedInbound by SettingsRegistry.DISABLE_MIXED_INBOUND

    /** disable_mixed_inbound only applies in VPN and Root mode: the proxy-only service mode needs the mixed inbound. */
    val mixedInboundDisabled: Boolean
        get() = disableMixedInbound && captureMode
    var randomInboundPort by SettingsRegistry.RANDOM_INBOUND_PORT
    var inboundAuth by SettingsRegistry.INBOUND_AUTH
    val effectiveInboundAuth: Boolean
        get() = inboundAuth || captureMode
    var inboundUser by SettingsRegistry.INBOUND_USER
    var inboundPass by SettingsRegistry.INBOUND_PASS
    var customInbound by SettingsRegistry.CUSTOM_INBOUND
    private var appListenerPass by configurationStore.string(Key.APP_LISTENER_PASS)
    /** TUN mode's loopback proxy has its own account: the user's inbound password may be shorter than VpnListenerPolicy's 32 characters. */
    private val appListener: Boolean get() = captureMode && !lanSharingEnabled
    val listenerUser: String get() = if (appListener) "rawline-app" else inboundUser
    val listenerPass: String get() = if (!appListener) inboundPass else managedListenerPass()
    val managedListenerUser: String get() = "rawline-app"
    fun managedListenerPass(): String = appListenerPass.takeIf { it.length >= 32 }
        ?: java.util.UUID.randomUUID().toString().replace("-", "").also { appListenerPass = it }

    /** inbound_address is anything but a loopback address (the desktop's "Allow other devices to connect"). */
    val allowLanAccess: Boolean
        get() = !SettingsRegistry.isLoopbackAddress(inboundAddress)

    /** Initialize the advertised proxy account before either the settings screen or the core reads it. */
    fun initGlobal() = SagerDatabase.instance.runInTransaction {
        configurationStore.withReadSnapshot {
            if (inboundUser.isEmpty()) inboundUser = "rawline_" + java.util.UUID.randomUUID().toString().take(8)
            if (inboundPass.isEmpty()) inboundPass = java.util.UUID.randomUUID().toString().replace("-", "")
            if (!configurationStore.contains(SettingsRegistry.INBOUND_AUTH.key)) inboundAuth = true
            if (!configurationStore.contains(SettingsRegistry.INBOUND_SOCKS_PORT.key)) {
                inboundSocksPort = inboundSocksPort
            }
            if (!configurationStore.contains(SettingsRegistry.INBOUND_HTTP_PORT.key)) inboundHttpPort = inboundHttpPort
            // Enforce Provider Edition locked settings on startup so upgraded installs converge to locked defaults.
            if (!blockQuic) blockQuic = true
            if (disablePrivateRangeBypass) disablePrivateRangeBypass = false
            if (vpnPrivateRanges != SettingsRegistry.DEFAULT_PRIVATE_RANGES) vpnPrivateRanges = SettingsRegistry.DEFAULT_PRIVATE_RANGES
            if (!httpProxyAuth) httpProxyAuth = true
            if (skipCert) skipCert = false
            if (xrayUseSystemCa) xrayUseSystemCa = false
            if (utlsFingerprint.isNotEmpty()) utlsFingerprint = ""
            if (userAgent2.isNotEmpty()) userAgent2 = ""
            if (!subSendHwid) subSendHwid = true
            if (subCustomHwidParams.isNotEmpty()) subCustomHwidParams = ""
        }
    }

    // tun
    var vpnStack by SettingsRegistry.VPN_STACK
    var vpnMtu by SettingsRegistry.VPN_MTU
    var vpnIpv6 by SettingsRegistry.VPN_IPV6
    var vpnTunIpv4Cidr by SettingsRegistry.VPN_TUN_IPV4_CIDR
    var vpnTunIpv6Cidr by SettingsRegistry.VPN_TUN_IPV6_CIDR
    var disablePrivateRangeBypass by SettingsRegistry.DISABLE_PRIVATE_RANGE_BYPASS
    var lanSharingEnabled by SettingsRegistry.LAN_SHARING_ENABLED
    var vpnPrivateRanges by SettingsRegistry.VPN_PRIVATE_RANGES
    var enableTunRouting by SettingsRegistry.ENABLE_TUN_ROUTING
    var killSwitch by SettingsRegistry.KILL_SWITCH
    var warpFinderNodeFilter by SettingsRegistry.WARP_FINDER_NODE_FILTER
    var blockUnownedTun by SettingsRegistry.BLOCK_UNOWNED_TUN
    var blockUnownedTunStrict by SettingsRegistry.BLOCK_UNOWNED_TUN_STRICT

    internal const val TUN_PROTECTION_MODES_MIGRATED = "tun_protection_modes_v1_migrated"
    fun migrateTunProtectionModes() {
        val isExistingInstall = configurationStore.contains(TUN_PROTECTION_MODES_MIGRATED) ||
            configurationStore.contains(SettingsRegistry.CURRENT_GROUP.key) ||
            configurationStore.contains(SettingsRegistry.INBOUND_SOCKS_PORT.key) ||
            configurationStore.contains(SettingsRegistry.ENABLE_TUN_ROUTING.key) ||
            configurationStore.contains(SettingsRegistry.RANDOM_INBOUND_PORT.key)
        SecureDefaultsMigration.run(
            contains = configurationStore::contains,
            getRaw = configurationStore::getRaw,
            putAll = configurationStore::putAll,
            isExistingInstall = isExistingInstall,
        )
    }

    var blockQuic by SettingsRegistry.BLOCK_QUIC

    /** 1.2.6 turns the QUIC block off once; the old default was on, and a backup or the desktop may have stored it. */
    fun migrateQuicBlock() {
        val marker = "block_quic_off_126_migrated"
        if (configurationStore.getBoolean(marker, false)) return
        configurationStore.putAll(mapOf(SettingsRegistry.BLOCK_QUIC.key to SettingsRegistry.BLOCK_QUIC.encode(false), marker to "true"))
    }
    var sniffRouteOnly by SettingsRegistry.SNIFF_ROUTE_ONLY
    var httpProxyAuth by SettingsRegistry.HTTP_PROXY_AUTH

    // routing
    var currentRouteId by SettingsRegistry.CURRENT_ROUTE_ID
    var outboundDomainStrategy by SettingsRegistry.OUTBOUND_DOMAIN_STRATEGY
    var domainStrategy by SettingsRegistry.DOMAIN_STRATEGY
    var rulesetMirror by SettingsRegistry.RULESET_MIRROR
    var adblockEnable by SettingsRegistry.ADBLOCK_ENABLE
    var routeAutoUpdate by SettingsRegistry.ROUTE_AUTO_UPDATE
    var routeAutoUpdateLast by SettingsRegistry.ROUTE_AUTO_UPDATE_LAST

    // dns
    var remoteDns by SettingsRegistry.REMOTE_DNS
    var remoteDnsDisableIpv6 by SettingsRegistry.REMOTE_DNS_DISABLE_IPV6
    var directDns by SettingsRegistry.DIRECT_DNS
    var directDnsDisableIpv6 by SettingsRegistry.DIRECT_DNS_DISABLE_IPV6
    var remoteDnsHistory by SettingsRegistry.REMOTE_DNS_HISTORY
    var directDnsHistory by SettingsRegistry.DIRECT_DNS_HISTORY
    var coreBoxUnderlyingDns by SettingsRegistry.CORE_BOX_UNDERLYING_DNS
    var dnsFinalOut by SettingsRegistry.DNS_FINAL_OUT
    var enableDnsRouting by SettingsRegistry.ENABLE_DNS_ROUTING
    var fakedns by SettingsRegistry.FAKEDNS
    var fakeipDisableIpv6 by SettingsRegistry.FAKEIP_DISABLE_IPV6
    var dnsUseHosts by SettingsRegistry.DNS_USE_HOSTS
    var dnsPredefinedEnable by SettingsRegistry.DNS_PREDEFINED_ENABLE
    var dnsPredefinedRules by SettingsRegistry.DNS_PREDEFINED_RULES
    var dnsCacheCapacity by SettingsRegistry.DNS_CACHE_CAPACITY
    var dnsQueryTimeout by SettingsRegistry.DNS_QUERY_TIMEOUT
    var dnsOptimistic by SettingsRegistry.DNS_OPTIMISTIC
    var dnsOptimisticTimeout by SettingsRegistry.DNS_OPTIMISTIC_TIMEOUT
    var dnsDisableCache by SettingsRegistry.DNS_DISABLE_CACHE
    var dnsDisableExpire by SettingsRegistry.DNS_DISABLE_EXPIRE
    var dnsPersistCache by SettingsRegistry.DNS_PERSIST_CACHE
    var dnsReverseMapping by SettingsRegistry.DNS_REVERSE_MAPPING
    var useDnsObject by SettingsRegistry.USE_DNS_OBJECT
    var dnsObject by SettingsRegistry.DNS_OBJECT
    var dnsRules by SettingsRegistry.DNS_RULES

    // presets
    var muxProtocol by SettingsRegistry.MUX_PROTOCOL
    var muxMode by SettingsRegistry.MUX_MODE
    var muxConcurrency by SettingsRegistry.MUX_CONCURRENCY
    var muxMaxConnections by SettingsRegistry.MUX_MAX_CONNECTIONS
    var muxMinStreams by SettingsRegistry.MUX_MIN_STREAMS
    var muxPadding by SettingsRegistry.MUX_PADDING
    var muxBrutal by SettingsRegistry.MUX_BRUTAL
    var muxBrutalUpMbps by SettingsRegistry.MUX_BRUTAL_UP_MBPS
    var muxBrutalDownMbps by SettingsRegistry.MUX_BRUTAL_DOWN_MBPS
    var muxDefaultOn by SettingsRegistry.MUX_DEFAULT_ON
    var xrayMuxConcurrency by SettingsRegistry.XRAY_MUX_CONCURRENCY
    var xrayMuxMaxConnections by SettingsRegistry.XRAY_MUX_MAX_CONNECTIONS
    var xrayMuxXudpConcurrency by SettingsRegistry.XRAY_MUX_XUDP_CONCURRENCY
    var xrayMuxXudpProxyUdp443 by SettingsRegistry.XRAY_MUX_XUDP_PROXY_UDP443
    var xrayMuxDefaultOn by SettingsRegistry.XRAY_MUX_DEFAULT_ON
    var fragmentDefaultOn by SettingsRegistry.FRAGMENT_DEFAULT_ON
    var fragmentImplementation by SettingsRegistry.FRAGMENT_IMPLEMENTATION
    var fragmentSize by SettingsRegistry.FRAGMENT_SIZE
    var fragmentSleep by SettingsRegistry.FRAGMENT_SLEEP
    var tlsTricksDefaultOn by SettingsRegistry.TLS_TRICKS_DEFAULT_ON
    var utlsFingerprint by SettingsRegistry.UTLS_FINGERPRINT
    var tlsSpoof by SettingsRegistry.TLS_SPOOF
    var tlsSpoofMethod by SettingsRegistry.TLS_SPOOF_METHOD
    var h2IdleTimeout by SettingsRegistry.H2_IDLE_TIMEOUT
    var h2KeepAlivePeriod by SettingsRegistry.H2_KEEP_ALIVE_PERIOD
    var h2StreamReceiveWindow by SettingsRegistry.H2_STREAM_RECEIVE_WINDOW
    var h2ConnectionReceiveWindow by SettingsRegistry.H2_CONNECTION_RECEIVE_WINDOW
    var h2MaxConcurrentStreams by SettingsRegistry.H2_MAX_CONCURRENT_STREAMS
    var quicInitialPacketSize by SettingsRegistry.QUIC_INITIAL_PACKET_SIZE
    var quicDisablePathMtuDiscovery by SettingsRegistry.QUIC_DISABLE_PATH_MTU_DISCOVERY

    // testing
    var testUrl by SettingsRegistry.TEST_URL
    var urlTestTimeoutMs by SettingsRegistry.URL_TEST_TIMEOUT_MS
    var relayTestTimeoutMs by SettingsRegistry.RELAY_TEST_TIMEOUT_MS
    var testConcurrent by SettingsRegistry.TEST_CONCURRENT
    var directTestUrl by SettingsRegistry.DIRECT_TEST_URL
    var exitCountryLookup by SettingsRegistry.EXIT_COUNTRY_LOOKUP
    var exitLookupProvider by SettingsRegistry.EXIT_LOOKUP_PROVIDER
    var speedTestMode by SettingsRegistry.SPEED_TEST_MODE
    var speedTestTimeoutMs by SettingsRegistry.SPEED_TEST_TIMEOUT_MS
    var simpleDlUrl by SettingsRegistry.SIMPLE_DL_URL

    // subscriptions (network)
    var userAgent2 by SettingsRegistry.USER_AGENT2
    var netUseProxy by SettingsRegistry.NET_USE_PROXY
    var netInsecure by SettingsRegistry.NET_INSECURE
    var subAutoUpdate by SettingsRegistry.SUB_AUTO_UPDATE
    var subServerInterval by SettingsRegistry.SUB_SERVER_INTERVAL
    var subAutoUpdateLast by SettingsRegistry.SUB_AUTO_UPDATE_LAST
    var subClear by SettingsRegistry.SUB_CLEAR
    var subShowChangePopup by SettingsRegistry.SUB_SHOW_CHANGE_POPUP
    var subSplitBalancers by SettingsRegistry.SUB_SPLIT_BALANCERS
    var subSendHwid by SettingsRegistry.SUB_SEND_HWID
    var subRequestTimeoutSeconds by SettingsRegistry.SUB_REQUEST_TIMEOUT
    var subUpdateOnOpen by SettingsRegistry.SUB_UPDATE_ON_OPEN
    var subPingOnOpen by SettingsRegistry.SUB_PING_ON_OPEN
    var subConnectOnOpen by SettingsRegistry.SUB_CONNECT_ON_OPEN
    var subConnectTarget by SettingsRegistry.SUB_CONNECT_TARGET
    var subNotifyUpdate by SettingsRegistry.SUB_NOTIFY_UPDATE
    var subCustomHwidParams by SettingsRegistry.SUB_CUSTOM_HWID_PARAMS
    var allowStoppingActiveProfile by SettingsRegistry.ALLOW_STOPPING_ACTIVE_PROFILE
    var subTlsVersion by SettingsRegistry.SUB_TLS_VERSION
    var subHttpVersion by SettingsRegistry.SUB_HTTP_VERSION
    var subRespectServerInterval by SettingsRegistry.SUB_RESPECT_SERVER_INTERVAL

    // warp
    var enableWarp by SettingsRegistry.ENABLE_WARP
    var warpProfile by SettingsRegistry.WARP_PROFILE
    var warpAmneziaPackets by SettingsRegistry.WARP_AMNEZIA_PACKETS
    var warpMode by SettingsRegistry.WARP_MODE
    var warpEp by SettingsRegistry.WARP_EP
    var warpPrivateKey by SettingsRegistry.WARP_PRIVATE_KEY
    var warpPublicKey by SettingsRegistry.WARP_PUBLIC_KEY
    var warpIfcAddrs by SettingsRegistry.WARP_IFC_ADDRS
    var warpReserved by SettingsRegistry.WARP_RESERVED
    var warpTosAccepted by SettingsRegistry.WARP_TOS_ACCEPTED
    var warpMasqueEp by SettingsRegistry.WARP_MASQUE_EP
    var warpMasquePrivateKey by SettingsRegistry.WARP_MASQUE_PRIVATE_KEY
    var warpMasquePeerPublicKey by SettingsRegistry.WARP_MASQUE_PEER_PUBLIC_KEY
    var warpMasqueIfcAddrs by SettingsRegistry.WARP_MASQUE_IFC_ADDRS
    var warpMasqueSni by SettingsRegistry.WARP_MASQUE_SNI
    var warpMasqueHttpMode by SettingsRegistry.WARP_MASQUE_HTTP_MODE
    var warpApiHosts by SettingsRegistry.WARP_API_HOSTS
    var warpApiTlsFragment by SettingsRegistry.WARP_API_TLS_FRAGMENT
    var warpApiTlsRecordFragment by SettingsRegistry.WARP_API_TLS_RECORD_FRAGMENT
    var warpApiTlsFragmentFallbackDelay by SettingsRegistry.WARP_API_TLS_FRAGMENT_FALLBACK_DELAY

    // core
    var logLevel by SettingsRegistry.LOG_LEVEL
    var xrayLogLevel by SettingsRegistry.XRAY_LOG_LEVEL
    var enableStats by SettingsRegistry.ENABLE_STATS
    var disableTrafficStats by SettingsRegistry.DISABLE_TRAFFIC_STATS
    var coreBoxClashApi by SettingsRegistry.CORE_BOX_CLASH_API
    var coreBoxClashListenAddr by SettingsRegistry.CORE_BOX_CLASH_LISTEN_ADDR
    var coreBoxClashApiSecret: String
        get() = SettingsRegistry.CORE_BOX_CLASH_API_SECRET.read(configurationStore).ifEmpty {
            UUID.randomUUID().toString().replace("-", "").also { coreBoxClashApiSecret = it }
        }
        set(value) = SettingsRegistry.CORE_BOX_CLASH_API_SECRET.write(configurationStore, value)

    /** core_box_api_secret; an empty one is replaced by a random one and saved, as SettingsRepo.cpp:15-19 does. */
    var coreBoxApiSecret: String
        get() = SettingsRegistry.CORE_BOX_API_SECRET.read(configurationStore).ifEmpty {
            UUID.randomUUID().toString().replace("-", "").also { coreBoxApiSecret = it }
        }
        set(value) = SettingsRegistry.CORE_BOX_API_SECRET.write(configurationStore, value)

    var coreBoxApiPort by SettingsRegistry.CORE_BOX_API_PORT
    var coreDnsInPort by SettingsRegistry.CORE_DNS_IN_PORT
    var xrayVlessPreference by SettingsRegistry.XRAY_VLESS_PREFERENCE
    var xrayGeoAutoUpdate by SettingsRegistry.XRAY_GEO_AUTO_UPDATE
    var xrayGeoipUrl by SettingsRegistry.XRAY_GEOIP_URL
    var xrayGeositeUrl by SettingsRegistry.XRAY_GEOSITE_URL
    var skipCert by SettingsRegistry.SKIP_CERT
    var useMozillaCerts by SettingsRegistry.USE_MOZILLA_CERTS
    var xrayUseSystemCa by SettingsRegistry.XRAY_USE_SYSTEM_CA
    var enableNtp by SettingsRegistry.ENABLE_NTP
    var ntpServerAddress by SettingsRegistry.NTP_SERVER_ADDRESS
    var ntpServerPort by SettingsRegistry.NTP_SERVER_PORT
    var ntpInterval by SettingsRegistry.NTP_INTERVAL
    var ntpOutbound by SettingsRegistry.NTP_OUTBOUND

    /** core_box_clash_api is on: a positive port. */
    val clashApiEnabled: Boolean get() = coreBoxClashApi > 0

    /** core_box_api_port is on: the sing-box API serves the dashboard on that loopback port. */
    val apiDashboardEnabled: Boolean get() = coreBoxApiPort > 0

    // ------------------------------------------------------------------------------------------------ old cache, DO NOT ADD

    var dirty by profileCacheStore.boolean(Key.PROFILE_DIRTY)
    var editingId by profileCacheStore.long(Key.PROFILE_ID)
    var editingGroup by profileCacheStore.long(Key.PROFILE_GROUP)

    var serverConfig by profileCacheStore.string(Key.SERVER_CONFIG)

    var groupName by profileCacheStore.string(Key.GROUP_NAME)
    /** 0 basic, 1 subscription: only chosen while creating a group. */
    var groupType by profileCacheStore.stringToInt(Key.GROUP_TYPE)

    var subscriptionLink by profileCacheStore.string(Key.SUBSCRIPTION_LINK)

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
    }
}
