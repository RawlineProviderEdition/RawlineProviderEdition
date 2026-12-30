package app.rawline.mobile.bg

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.net.IpPrefix
import android.net.ProxyInfo
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import app.rawline.mobile.*
import app.rawline.mobile.bg.root.RootClient
import app.rawline.mobile.bg.root.RootServiceSupport
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.ktx.*
import app.rawline.mobile.policy.SubscriptionAccessPolicy
import app.rawline.mobile.ui.VpnRequestActivity
import app.rawline.mobile.utils.PackageCache
import app.rawline.mobile.utils.PlatformNotifications
import app.rawline.core.mobile.Mobile
import app.rawline.core.mobile.RoutePrefix
import app.rawline.core.mobile.RoutePrefixIterator
import app.rawline.core.mobile.StringIterator
import app.rawline.core.mobile.TunOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetAddress
import android.net.VpnService as BaseVpnService

class VpnService : BaseVpnService(),
    BaseService.Interface {

    companion object {

        const val PRIVATE_VLAN4_CLIENT = "172.19.0.1"
        const val PRIVATE_VLAN4_ROUTER = "172.19.0.2"
        const val FAKEDNS_VLAN4_CLIENT = "198.18.0.0"
        const val PRIVATE_VLAN6_CLIENT = "fdfe:dcba:9876::1"
        const val PRIVATE_VLAN6_ROUTER = "fdfe:dcba:9876::2"

    }

    private val tunnelLock = Any()
    private var conn: ParcelFileDescriptor? = null
    private var acceptingTun = false
    private var pendingTun: ParcelFileDescriptor? = null

    // Keep Android's VPN network until establish() installs the replacement.
    // The core owns a duplicate descriptor, closed independently during shutdown.
    fun releasePendingTun() {
        val old = synchronized(tunnelLock) { pendingTun.also { pendingTun = null } }
        runCatching { old?.close() }.onFailure { Logs.w("Closing pending TUN failed: $it") }
    }

    private fun detachTun(): ParcelFileDescriptor? = synchronized(tunnelLock) {
        acceptingTun = false
        conn.also { conn = null }
    }

    /** The kill switch's tunnel while it stands in for the core's ([KillSwitch]). */
    @Volatile
    private var blockConn: ParcelFileDescriptor? = null
    private val blockLock = Any()

    /** Another VPN took over or the user disconnected this one: the kill switch must not take the VPN back. */
    @Volatile
    private var revoked = false

    private var metered = false

    /** VPN + root: this start's tun runs sing-tun's auto-redirect through the root helper. */
    private var rootRedirect = false
    private val rootSupport = RootServiceSupport(this)

    override var upstreamInterfaceName: String? = null

    private val deferredAddedLock = Any()
    private val deferredAddedPackages = LinkedHashSet<String>()

    private val packageAddedListener = PackageCache.PackageAddedListener { addedPackages ->
        onPackagesAdded(addedPackages)
    }

    override fun onCreate() {
        super.onCreate()
        PackageCache.addPackageAddedListener(packageAddedListener)
        runOnDefaultDispatcher { PackageCache.register() }
    }

    /** Set before the core is configured: Xray dials as soon as it starts, and its sockets need protect() already. */
    override suspend fun preInit() {
        rootRedirect = DataStore.rootVpnRedirect && !SagerNet.isSelectedProfileManaged()
        if (rootRedirect) Logs.i("root: ${rootSupport.requireRoot()}")
        super.preInit()
        DataStore.vpnService = this
    }

    override val trafficBlocked: Boolean get() = blockConn != null

    override fun keepsBlock(): Boolean = !revoked && KillSwitch.enabled

    override fun killSwitchBeforeStart() {
        if (!keepsBlock()) {
            // Managed subscriptions force the kill switch off, including a block held from a previous start.
            releaseBlock()
            return
        }
        // The old core's tunnel, kept for a restart, holds the traffic just as well.
        if (synchronized(tunnelLock) { pendingTun == null }) blockTraffic()
    }

    override fun killSwitchOff() {
        super.killSwitchOff()
        endBlock()
    }

    /** Puts the kill switch's tunnel up in place of any other; false when it is off or Android refuses it. */
    private fun blockTraffic(): Boolean {
        if (!keepsBlock()) return false
        synchronized(blockLock) {
            if (blockConn != null) return true
            val pfd = try {
                KillSwitch.establish(this)
            } catch (e: Exception) {
                Logs.w("kill switch: cannot block", e)
                null
            }
            if (pfd == null) return false
            blockConn = pfd
        }
        KillSwitch.holder = this
        Logs.i("kill switch: traffic blocked")
        return true
    }

    /** Takes the kill switch's tunnel down; a tunnel that replaced it stays. */
    private fun releaseBlock() {
        val pfd = synchronized(blockLock) { blockConn.also { blockConn = null } } ?: return
        if (KillSwitch.holder === this) KillSwitch.holder = null
        runCatching { pfd.close() }
        Logs.i("kill switch: block released")
    }

    /** Ends the kill switch's hold; when stopped behind it, the notification and the service go too. Main thread. */
    fun endBlock() {
        releaseBlock()
        if (data.state != BaseService.State.Stopped) return
        data.notification?.destroy()
        data.notification = null
        if (data.closeReceiverRegistered) {
            runCatching { unregisterReceiver(data.receiver) }
            data.closeReceiverRegistered = false
        }
        stopSelf()
    }

    override suspend fun startProcesses() {
        synchronized(tunnelLock) { acceptingTun = true }
        DataStore.vpnService = this
        try {
            super.startProcesses()
        } finally {
            // Only the core's own tunnel lifts the kill switch.
            if (synchronized(tunnelLock) { conn == null }) blockTraffic()
            // A custom config without a TUN or a failed start must not leave the old VPN active.
            releasePendingTun()
        }
    }

    private fun isStartOrRestartInFlight(state: BaseService.State): Boolean =
        (state == BaseService.State.Stopping && data.notification != null) ||
            (state == BaseService.State.Connecting && DataStore.vpnService !== this)

    private fun onPackagesAdded(addedPackages: Set<String>) {
        if (addedPackages.isEmpty()) return
        val state = data.state
        if (isStartOrRestartInFlight(state)) {
            synchronized(deferredAddedLock) { deferredAddedPackages.addAll(addedPackages) }
            Logs.i("PerAppAutoReconnect deferred=${addedPackages.joinToString(",")} state=$state")
            return
        }
        if (DataStore.vpnService !== this || DataStore.serviceMode != Key.MODE_VPN || !state.canStop) return
        val activeGroup = runCatching {
            val groupId = data.proxy?.profile?.groupId
                ?: DataStore.currentProfile.takeIf { it > 0L }?.let { SagerDatabase.proxyDao.getById(it)?.groupId }
                ?: DataStore.selectedProxy.takeIf { it > 0L }?.let { SagerDatabase.proxyDao.getById(it)?.groupId }
            groupId?.takeIf { it > 0L }?.let { SagerDatabase.groupDao.getById(it) }
        }.getOrNull()
        val policy = PerAppReconnectPolicy.resolveActivePolicy(
            group = activeGroup,
            userProxyApps = DataStore.proxyApps,
            userBypass = DataStore.bypass,
            userIndividual = DataStore.individual,
        )
        if (!PerAppReconnectPolicy.shouldReconnect(
                vpnActive = state.canStop,
                policy = policy,
                addedPackages = addedPackages,
                selfPackage = packageName,
            )
        ) return
        runOnMainDispatcher {
            val currentState = data.state
            if (isStartOrRestartInFlight(currentState)) {
                synchronized(deferredAddedLock) { deferredAddedPackages.addAll(addedPackages) }
                return@runOnMainDispatcher
            }
            if (DataStore.vpnService !== this@VpnService || !currentState.canStop) return@runOnMainDispatcher
            Logs.i(
                "PerAppAutoReconnect matched=${addedPackages.joinToString(",")} " +
                    "mode=${if (policy.bypass) "bypass" else "proxy"} keepTun=false"
            )
            // Force a full TUN teardown before re-establishing so Android flushes old UID routing
            // and sockets and visibly reconnects with the updated per-app allow/disallow list.
            reload(keepTun = false)
        }
    }

    override suspend fun lateInit() {
        super.lateInit()
        if (rootRedirect) rootSupport.lockPorts(listOf(Process.myUid() / PackageCache.PER_USER_RANGE))
        val deferred = synchronized(deferredAddedLock) {
            if (deferredAddedPackages.isEmpty()) {
                emptySet()
            } else {
                LinkedHashSet(deferredAddedPackages).also { deferredAddedPackages.clear() }
            }
        }
        if (deferred.isNotEmpty()) {
            runOnIoDispatcher { onPackagesAdded(deferred) }
        }
    }

    @Suppress("EXPERIMENTAL_API_USAGE")
    override suspend fun killProcesses(keepTun: Boolean): Throwable? {
        // Up before the core's tunnel goes down, so nothing leaves in between.
        if (!keepTun && !blockTraffic()) releaseBlock()
        releasePendingTun()
        val currentConnection = synchronized(tunnelLock) {
            val current = detachTun()
            if (keepTun) { pendingTun = current; null } else current
        }
        var cleanupError: Throwable? = null
        Logs.i(
            "VpnLifecycleTrace stage=tun-close begin " +
                "hasConnection=${currentConnection != null}"
        )
        try {
            currentConnection?.close()
            Logs.i("VpnLifecycleTrace stage=tun-close success")
        } catch (error: Throwable) {
            Logs.w(
                "VpnLifecycleTrace stage=tun-close failed " +
                    "type=${error.javaClass.name} message=${error.message}"
            )
            cleanupError = error
        }
        super.killProcesses(keepTun)?.let { error ->
            if (cleanupError == null) {
                cleanupError = error
            } else if (cleanupError !== error) {
                cleanupError?.addSuppressed(error)
            }
        }
        withContext(Dispatchers.IO) { rootSupport.unlockPorts() }
        Logs.i(
            "VpnLifecycleTrace stage=kill done hasCleanupError=${cleanupError != null}"
        )
        return cleanupError
    }

    override fun onBind(intent: Intent) = when (intent.action) {
        SERVICE_INTERFACE -> super<BaseVpnService>.onBind(intent)
        else -> super<BaseService.Interface>.onBind(intent)
    }

    override val data = BaseService.Data(this)
    override val tag = "SagerNetVpnService"
    override fun createNotification(profileName: String) =
        ServiceNotification(this, profileName, "service-vpn-status", true)

    private fun isAlwaysOnVpn(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && runCatching { isAlwaysOn }.getOrDefault(false)

    override fun onNoProfile() {
        if (isAlwaysOnVpn()) PlatformNotifications.alwaysOnNoProfile(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val selectedManaged = runCatching {
            val profile = SagerDatabase.proxyDao.getById(DataStore.selectedProxy)
            val group = profile?.let { SagerDatabase.groupDao.getById(it.groupId) }
            SubscriptionAccessPolicy.isManaged(group)
        }.getOrDefault(false)
        // The system starts an always-on VPN or a managed profile requires TUN mode.
        if (DataStore.serviceMode != Key.MODE_VPN && (isAlwaysOnVpn() || selectedManaged)) {
            val fromRoot = DataStore.rootMode
            DataStore.serviceMode = Key.MODE_VPN
            // Rules a Root mode stop kept behind the kill switch would hold the apps this VPN is to carry.
            if (fromRoot && RootClient.notDenied) runOnDefaultDispatcher {
                try {
                    RootClient.cleanup()
                } catch (e: Exception) {
                    Logs.w("root cleanup: ${e.readableMessage}")
                }
            }
        }
        val vpnMode = DataStore.serviceMode == Key.MODE_VPN
        if (vpnMode && prepare(this) == null) {
            revoked = false
            return super<BaseService.Interface>.onStartCommand(intent, flags, startId)
        }
        // Started as a foreground service: stopping before startForeground would crash the process.
        if (data.notification == null) data.notification = createNotification("")
        if (vpnMode) {
            startActivity(Intent(this, VpnRequestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        stopRunner()
        return Service.START_NOT_STICKY
    }

    inner class NullConnectionException : NullPointerException(),
        BaseService.ExpectedException {
        override fun getLocalizedMessage() = getString(R.string.reboot_required)
    }

    // The generated tun inbound is the only source of truth for the interface layout.
    fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) error("android: missing VPN permission")
        val builder = Builder()
            .setConfigureIntent(SagerNet.configureIntent(this))
            .setSession(getString(R.string.app_name))
            .setMtu(options.getMTU())

        options.getInet4Address().forEach { builder.addAddress(it.address(), it.prefix()) }
        options.getInet6Address().forEach { builder.addAddress(it.address(), it.prefix()) }

        if (options.getAutoRoute()) {
            if (options.getDNSMode().value != Mobile.DNSModeDisabled) {
                options.getDNSServerAddress().toList().forEach { builder.addDnsServer(it) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // A family gets its default route only when the tun has an address of it: without any address or
                // route of a family (and no allowFamily call) Android blocks that family, so IPv6 fails fast
                // instead of vanishing into a tun that has no IPv6 address (the core does the same below API 33).
                val inet4RouteAddress = options.getInet4RouteAddress()
                if (inet4RouteAddress.hasNext()) {
                    inet4RouteAddress.forEach { builder.addRoute(it.address(), it.prefix()) }
                } else if (options.getInet4Address().hasNext()) {
                    builder.addRoute("0.0.0.0", 0)
                }
                val inet6RouteAddress = options.getInet6RouteAddress()
                if (inet6RouteAddress.hasNext()) {
                    inet6RouteAddress.forEach { builder.addRoute(it.address(), it.prefix()) }
                } else if (options.getInet6Address().hasNext()) {
                    builder.addRoute("::", 0)
                }
                // Builder.check rejects a loopback prefix ("Bad address"), and loopback never enters the tun anyway.
                options.getInet4RouteExcludeAddress().forEach {
                    val address = InetAddress.getByName(it.address())
                    if (!address.isLoopbackAddress) builder.excludeRoute(IpPrefix(address, it.prefix()))
                }
                options.getInet6RouteExcludeAddress().forEach {
                    val address = InetAddress.getByName(it.address())
                    if (!address.isLoopbackAddress) builder.excludeRoute(IpPrefix(address, it.prefix()))
                }
            } else {
                // Builder.excludeRoute only exists from API 33; below that the core pre-splits
                // "everything minus the excludes" into plain ranges that replace the default routes.
                options.getInet4RouteRange().forEach { builder.addRoute(it.address(), it.prefix()) }
                options.getInet6RouteRange().forEach { builder.addRoute(it.address(), it.prefix()) }
            }
        }

        // Native transport sockets cannot call the in-process protect(fd). Keep this
        // application's UID outside every TUN: a native probe may start while a
        // regular protocol is connected, after this builder has already run.
        val packages = TunApplicationPolicy.resolve(
            packageName,
            options.getIncludePackage().toList(),
            options.getExcludePackage().toList(),
            PackageCache.snapshot().packageMap.keys,
        )
        val allowed = packages.included.count { try { builder.addAllowedApplication(it); true } catch(_:PackageManager.NameNotFoundException) { false } }
        // None of the chosen apps is installed: Android then takes every app in, and Rawline must stay out as in KillSwitch.
        if (packages.included.isNotEmpty() && allowed == 0) builder.addDisallowedApplication(packageName)
        packages.excluded.forEach { try { builder.addDisallowedApplication(it) } catch(_:PackageManager.NameNotFoundException) {} }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && options.isHTTPProxyEnabled()) {
            builder.setHttpProxy(
                ProxyInfo.buildDirectProxy(
                    options.getHTTPProxyServer(),
                    options.getHTTPProxyServerPort(),
                    options.getHTTPProxyBypassDomain().toList().filter { it.isNotBlank() },
                )
            )
        }

        val activeGroup = data.proxy?.profile?.groupId?.let { SagerDatabase.groupDao.getById(it) }
        val managed = SubscriptionAccessPolicy.isManaged(activeGroup)
        if (!managed && DataStore.allowBypass) builder.allowBypass()
        updateUnderlyingNetwork(builder)
        metered = DataStore.meteredNetwork
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(metered)
        return synchronized(tunnelLock) {
            check(acceptingTun && data.state.canStop) { "VPN service is stopping" }
            val connection = builder.establish() ?: throw NullConnectionException()
            val old = conn
            conn = connection
            // The core's tunnel has replaced the kill switch's: nothing went out in between.
            releaseBlock()
            releasePendingTun()
            runCatching { old?.close() }.onFailure { Logs.w("Closing replaced TUN failed: $it") }
            connection.fd
        }
    }

    fun updateUnderlyingNetwork(builder: Builder? = null) {
        val networks = SagerNet.underlyingNetwork?.let { arrayOf(it) }
        if (builder != null) {
            if (networks != null) builder.setUnderlyingNetworks(networks)
        } else {
            // null once the network is lost: the VPN follows the system default instead of declaring a gone network.
            setUnderlyingNetworks(networks)
        }
    }

    override fun onRevoke() {
        revoked = true
        if (data.state == BaseService.State.Stopped) {
            endBlock()
        } else {
            releaseBlock()
            stopRunner()
        }
    }

    override fun onDestroy() {
        PackageCache.removePackageAddedListener(packageAddedListener)
        synchronized(deferredAddedLock) { deferredAddedPackages.clear() }
        releaseBlock()
        releasePendingTun()
        runCatching { detachTun()?.close() }.onFailure { Logs.w("Closing TUN on destroy failed: $it") }
        if (DataStore.vpnService === this) DataStore.vpnService = null
        super.onDestroy()
        data.binder.close()
    }
}

private inline fun RoutePrefixIterator.forEach(block: (RoutePrefix) -> Unit) {
    while (hasNext()) block(next())
}

private fun StringIterator.toList(): List<String> {
    val values = ArrayList<String>()
    while (hasNext()) values.add(next())
    return values
}
