package app.rawline.mobile.bg.proto

import app.rawline.mobile.bg.AbstractInstance
import app.rawline.mobile.bg.CoreRuntime
import app.rawline.mobile.bg.SingBoxDashboard
import app.rawline.mobile.bg.XrayGeoAssets
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.database.RouteManager
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.isLoopbackPortFree
import app.rawline.mobile.ktx.mkPort
import app.rawline.mobile.ktx.readableMessage
import app.rawline.mobile.outbound.config.AutoSelectorBuild
import app.rawline.mobile.outbound.config.GeneratedConfig
import app.rawline.mobile.outbound.config.PortLease
import app.rawline.mobile.outbound.types.Custom
import app.rawline.core.mobile.Instance
import app.rawline.core.mobile.Mobile
import app.rawline.core.mobile.StartOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import app.rawline.mobile.bg.carrier.NativeConnectionStatus
import app.rawline.mobile.bg.carrier.NativeConnectionStage
import app.rawline.mobile.bg.carrier.CarrierPool

abstract class BoxInstance(
    val profile: ProxyEntity
) : AbstractInstance {

    lateinit var config: GeneratedConfig
    lateinit var core: CoreConfig
    lateinit var box: Instance

    private val carrierProcesses = mutableListOf<app.rawline.mobile.bg.carrier.CarrierPool.Lease>()
    private var nativeStatus:NativeConnectionStatus.Writer?=null
    private var nativeWatchdog:Job?=null
    private var selectorCarrierJob: Job? = null
    private var wakeCheck:Job?=null
    private var cpuLock:android.os.PowerManager.WakeLock?=null
    private var wifiLock:android.net.wifi.WifiManager.WifiLock?=null

    val boxOrNull: Instance? get() = if (::box.isInitialized) box else null

    /** This start does not wait for remote rule-sets the core has no copy of ([DeferredRuleSets]). */
    var deferRuleSets = false

    /** The routing profile [config] was built with (BuildConfigResult::routeId), 0 for a custom full config. */
    var routeId = 0L
        private set

    /** The bridge ports [config] listens on (Xray may bind them late), no other box's until [close]. */
    private val ports = PortLease()

    fun isInitialized(): Boolean {
        return ::config.isInitialized && ::box.isInitialized
    }

    protected open fun buildConfig() {
        moe.matsuri.nb4a.utils.DiagnosticLogging.prepare()
        val group = app.rawline.mobile.database.SagerDatabase.groupDao.getById(profile.groupId)
        val managed = app.rawline.mobile.policy.SubscriptionAccessPolicy.isManaged(group)
        if (managed && DataStore.serviceMode != app.rawline.mobile.Key.MODE_VPN) {
            throw app.rawline.mobile.policy.ManagedPolicyViolationException(
                "Managed subscription requires VPN (TUN) mode"
            )
        }
        if (managed) {
            // Managed mode strictly requires random loopback ports and never falls back to fixed ports or LAN sharing.
            val allocated = app.rawline.mobile.policy.ManagedRuntimePolicy.allocateRandomLocalPorts(
                portSupplier = ::mkPort,
                isPortUsable = ::isLoopbackPortFree,
            )
            DataStore.inboundSocksPort = allocated.socksPort
            DataStore.inboundHttpPort = allocated.httpPort
        } else {
            // random_inbound_port: a fresh port per start, saved so the app's own requests reach it (mainwindow_setup.cpp:193-196).
            if (DataStore.randomInboundPort && !DataStore.lanSharingEnabled) {
                DataStore.inboundSocksPort = mkPort()
                do { DataStore.inboundHttpPort = mkPort() } while(DataStore.inboundHttpPort == DataStore.inboundSocksPort)
            }
            // TUN mode's loopback proxy only carries the app's own requests: another app holding a port must not fail the start.
            if (DataStore.serviceMode == app.rawline.mobile.Key.MODE_VPN && !DataStore.lanSharingEnabled) {
                if (!isLoopbackPortFree(DataStore.inboundSocksPort)) DataStore.inboundSocksPort = mkPort()
                while (DataStore.inboundHttpPort == DataStore.inboundSocksPort || !isLoopbackPortFree(DataStore.inboundHttpPort)) DataStore.inboundHttpPort = mkPort()
            }
            // The dashboard is opt-in, so another app holding its port must not fail the start: it moves, and the
            // dashboard screen follows the saved port.
            if (DataStore.apiDashboardEnabled && !isLoopbackPortFree(DataStore.coreBoxApiPort)) {
                val port = mkPort()
                Logs.w("sing-box API port ${DataStore.coreBoxApiPort} is in use, the dashboard moves to $port")
                DataStore.coreBoxApiPort = port
            }
        }
        // A custom full config keeps its own rule-sets as written.
        if (isCustomFullConfig()) deferRuleSets = false
        val route = RouteManager.routeFor(profile.groupId)
        routeId = if (isCustomFullConfig()) 0L else route.id
        config = CoreConfigs.buildMain(profile, deferRuleSets, ports, route)
        if (managed || DataStore.serviceMode == app.rawline.mobile.Key.MODE_VPN) {
            app.rawline.mobile.bg.carrier.VpnListenerPolicy.check(config.coreConfig, if (managed) false else DataStore.lanSharingEnabled)
        }
        // Every app on the phone shares loopback: an Xray listener without a strong password never starts, in any mode.
        app.rawline.mobile.bg.carrier.VpnListenerPolicy.checkXray(config.xrayConfig.orEmpty())
        config.xrayFullConfigs.forEach { app.rawline.mobile.bg.carrier.VpnListenerPolicy.checkXray(it) }
    }

    protected open suspend fun loadConfig() {
        box = Mobile.newInstance(CoreRuntime.platform, core.toStartOptions(config.autoSelector))
    }

    open suspend fun init() {
        withContext(Dispatchers.IO) { buildConfig() }
        val managed = withContext(Dispatchers.IO) {
            app.rawline.mobile.policy.SubscriptionAccessPolicy.isManaged(
                app.rawline.mobile.database.SagerDatabase.groupDao.getById(profile.groupId)
            )
        }
        core = CoreConfig.from(config, listOf(CoreConfig.TAG_PROXY))
        CoreRuntime.applyLogLevel(config.coreConfig)
        ensureXrayAssets()
        // Before the start: the core downloads the dashboard itself when it finds the dir empty.
        if (!managed && DataStore.apiDashboardEnabled) withContext(Dispatchers.IO) { SingBoxDashboard.install() }
        if (deferRuleSets) {
            // The sets' initial_path; without the file the core falls back to fetching during the start.
            withContext(Dispatchers.IO) {
                runCatching { DeferredRuleSets.writeEmptySet() }.onFailure { Logs.w("rule-sets: ${it.readableMessage}") }
            }
        }
        try {
            val requiredCarriers = config.carrierPlans.filterNot { it.key in config.optionalCarrierKeys }
            if(requiredCarriers.any { it.kind in listOf(app.rawline.mobile.bg.carrier.CarrierKind.QWDTT,app.rawline.mobile.bg.carrier.CarrierKind.CSQTT,app.rawline.mobile.bg.carrier.CarrierKind.MRTT,app.rawline.mobile.bg.carrier.CarrierKind.WDTTPLUS,app.rawline.mobile.bg.carrier.CarrierKind.FREETURN,app.rawline.mobile.bg.carrier.CarrierKind.FREETURN_TCP) }) {
                nativeStatus=NativeConnectionStatus.Writer(profile.id).also { it.update(NativeConnectionStage.PREPARING) }
            }
            for(plan in requiredCarriers) {
                carrierProcesses.add(CarrierPool.acquire(plan,onStatus={ nativeStatus?.update(it) },onWorkers={ active,total -> nativeStatus?.updateWorkers(active,total) }))
            }
            nativeStatus?.update(NativeConnectionStage.CONNECTED)
            loadConfig()
        } catch(error:Throwable) {
            carrierProcesses.asReversed().forEach { it.close() };carrierProcesses.clear()
            throw error
        }
    }

    /** The geo asset downloads the start waits for; null once they are over. */
    protected open suspend fun onAssetProgress(progress: XrayGeoAssets.Progress?) {}

    /**
     * Fetches the data files the Xray configs about to start read (geoip: / geosite: rules) and that are missing;
     * throws [XrayGeoAssets.DownloadException] naming what could not be had.
     */
    private suspend fun ensureXrayAssets() {
        val configs = listOfNotNull(config.xrayConfig) + config.xrayFullConfigs
        if (configs.isEmpty()) return
        val missing = withContext(Dispatchers.IO) { XrayGeoAssets.missing(XrayGeoAssets.needed(configs)) }
        if (missing.isEmpty()) return
        val failures = try {
            XrayGeoAssets.ensure(missing) { onAssetProgress(it) }
        } finally {
            withContext(NonCancellable) { runCatching { onAssetProgress(null) } }
        }
        if (failures.isNotEmpty()) {
            throw XrayGeoAssets.DownloadException(
                failures.values.joinToString("\n"),
                fetchable = failures.keys.any { it in XrayGeoAssets.FILES },
            )
        }
    }

    override fun launch() {
        try {
            box.start()
        } catch (error: Throwable) {
            Logs.w("box start failed for profile ${profile.id}: ${error.message}")
            box.localDNSFailure()?.let { throw LocalDnsFailedException(it.servers, error) }
            // Not offered again by a start that went without them, nor for a custom full config.
            if (!deferRuleSets && DeferredRuleSets.isStartFailure(error.message) && !isCustomFullConfig()) {
                throw RuleSetDownloadFailedException(error)
            }
            throw error
        }
        CoreRuntime.attachRunning(box, profile.id, app.rawline.mobile.bg.RunningRouteRules(
            config.routeRuleOrigins, config.outboundNames, routeId,
        ))
        startSelectorCarriers()
        if(config.carrierPlans.isNotEmpty()) holdLocks()
        // Every required bridge is watched, not only the VK relays with a status card: an olcRTC, DNS tunnel or
        // OpenFlux helper that dies must reconnect or stop the service instead of leaving it "connected" offline.
        if(config.carrierPlans.any { it.key !in config.optionalCarrierKeys }) nativeWatchdog=CoroutineScope(Dispatchers.IO).launch {
            while(isActive) {
                delay(1000)
                val failure=config.carrierPlans.firstNotNullOfOrNull {
                    if (it.key in config.optionalCarrierKeys) null else CarrierPool.recoveryFailure(it)
                } ?: continue
                nativeStatus?.update(NativeConnectionStage.RECONNECTING)
                if(!failure.second) delay(2_000)
                withContext(Dispatchers.Main) {
                    val service=DataStore.baseService
                    if(service!=null && service.data.proxy===this@BoxInstance && service.data.state==app.rawline.mobile.bg.BaseService.State.Connected) {
                        if(failure.second) service.stopRunner(msg=failure.first)
                        else { Logs.i("Native transport watchdog: reconnecting");app.rawline.mobile.SagerNet.reloadService() }
                    }
                }
                break
            }
        }
        if (deferRuleSets) DeferredRuleSets.afterStart(box, config.coreConfig)
    }

    private fun startSelectorCarriers() {
        val selector = config.autoSelector ?: return
        val plans = config.carrierPlans.filter { it.key in config.optionalCarrierKeys }.distinctBy { it.key }
        if (plans.isEmpty()) return
        selectorCarrierJob = CoroutineScope(Dispatchers.IO).launch {
            // Each member's bridge is watched like a required one: a helper that dies or fails to start is started
            // again after a pause (2 s, doubling up to a minute) without touching the healthy members; a permanent
            // refusal (wrong password, cancelled check) leaves only that member out until the next start.
            for (plan in plans) launch {
                var pause = 2_000L
                while (isActive) {
                    var permanent = false
                    try {
                        val lease = CarrierPool.acquire(plan)
                        try {
                            launch { runCatching { box.autoSelectorAction(selector.groupTag, "recheck", "") } }
                            while (true) {
                                delay(1000)
                                val failure = CarrierPool.recoveryFailure(plan) ?: continue
                                Logs.w("Auto selector carrier ${plan.profileId}: ${failure.first}")
                                permanent = failure.second
                                break
                            }
                            pause = 2_000L
                        } finally {
                            lease.close()
                        }
                        // The selector leaves the dead bridge at once instead of at its next interval.
                        runCatching { box.autoSelectorAction(selector.groupTag, "recheck", "") }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Logs.w("Auto selector carrier ${plan.profileId}: ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
                    }
                    if (permanent) break
                    delay(pause)
                    pause = (pause * 2).coerceAtMost(60_000L)
                }
            }
        }
    }

    /**
     * Sleep kills the sockets of native transports (qWDTT, CSQTT, DNS tunnels...) while their clients may still report
     * live workers, so the watchdog never fires: after a wake, test the connection and reconnect when it stays dead.
     */
    fun checkAfterWake() {
        if(!isInitialized() || (config.carrierPlans.none { !it.kind.isFreeTurn } && config.xrayConfig == null && config.xrayFullConfigs.isEmpty()) || wakeCheck?.isActive==true) return
        wakeCheck=CoroutineScope(Dispatchers.IO).launch {
            // As the original qWDTT: test only once the phone's own network is validated again, up to 20 s.
            delay(2_000)
            val deadline=android.os.SystemClock.elapsedRealtime()+20_000
            while(!underlyingValidated() && android.os.SystemClock.elapsedRealtime()<deadline) delay(500)
            // No network yet: its return reconnects native transports on its own (BaseService.preInit).
            if(!underlyingValidated()) return@launch
            repeat(3) { attempt ->
                if(attempt>0) delay(4_000)
                if(runCatching { urlTestCurrent(box,core,DataStore.testUrl,10_000,exitsThroughVpn(profile)) }.isSuccess) return@launch
            }
            withContext(Dispatchers.Main) {
                val service=DataStore.baseService
                if(service!=null && service.data.proxy===this@BoxInstance && service.data.state==app.rawline.mobile.bg.BaseService.State.Connected) {
                    Logs.i("External transport wake check: reconnecting");app.rawline.mobile.SagerNet.reloadService()
                }
            }
        }
    }

    /** The screen went off again: a check now would test a sleeping network. */
    fun cancelWakeCheck() { wakeCheck?.cancel();wakeCheck=null }

    private fun underlyingValidated()=app.rawline.mobile.SagerNet.underlyingNetwork?.let {
        app.rawline.mobile.SagerNet.connectivity.getNetworkCapabilities(it)
            ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }==true

    /**
     * The original qWDTT and CSQTT apps hold the CPU and Wi-Fi awake for the whole tunnel: without it the phone's sleep
     * stops their keepalives and the TURN/DNS sessions expire, so after an unlock nothing is left to resume.
     */
    @Suppress("DEPRECATION")
    private fun holdLocks() {
        val context=app.rawline.mobile.ktx.app
        cpuLock=runCatching { app.rawline.mobile.SagerNet.power.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK,"rawline:native-transport")
            .apply { setReferenceCounted(false);acquire() } }.onFailure { Logs.w(it) }.getOrNull()
        val wifi=context.applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
        val mode=if(android.os.Build.VERSION.SDK_INT>=29) android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY else android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock=runCatching { wifi?.createWifiLock(mode,"rawline:native-transport")?.apply { setReferenceCounted(false);acquire() } }.onFailure { Logs.w(it) }.getOrNull()
    }

    private fun releaseLocks() {
        runCatching { cpuLock?.takeIf { it.isHeld }?.release() };cpuLock=null
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() };wifiLock=null
    }

    private fun isCustomFullConfig(): Boolean = (profile.outbound as? Custom)?.isFullConfig() == true

    override fun close() {
        selectorCarrierJob?.cancel()
        selectorCarrierJob = null
        nativeWatchdog?.cancel();nativeWatchdog=null
        wakeCheck?.cancel();wakeCheck=null
        releaseLocks()
        nativeStatus?.close();nativeStatus=null
        try {
            boxOrNull?.let(CoreRuntime::detachRunning)
            boxOrNull?.close()
        } finally {
            carrierProcesses.asReversed().forEach { it.close() };carrierProcesses.clear()
            ports.close()
        }
    }

}

/** A start that failed on the local DNS server; [servers] are the network's DNS servers it asked, empty for Android's resolver. */
class LocalDnsFailedException(val servers: String, cause: Throwable) : Exception(cause.message, cause)

/** A start that failed on a remote rule-set without a cached copy that could not be downloaded. */
class RuleSetDownloadFailedException(cause: Throwable) : Exception(cause.message, cause)

internal fun CoreConfig.toStartOptions(autoSelector: AutoSelectorBuild? = null): StartOptions = StartOptions().apply {
    this@toStartOptions.xrayConfig?.let(app.rawline.mobile.bg.carrier.VpnListenerPolicy::checkXray)
    this@toStartOptions.xrayFullConfigs.forEach(app.rawline.mobile.bg.carrier.VpnListenerPolicy::checkXray)
    coreConfig = this@toStartOptions.coreConfig
    needXray = this@toStartOptions.needXray
    xrayConfig = this@toStartOptions.xrayConfig ?: ""
    xrayOutboundDNSStrategy = xrayDnsStrategy
    this@toStartOptions.xrayFullConfigs.forEach(::addXrayFullConfig)
    // mainwindow_profile_lifecycle.cpp:231-239: the idle window must outlast the probe interval, or the sidecar
    // restarts every round; full configs stay resident (0).
    if (autoSelector != null && (needXray || this@toStartOptions.xrayFullConfigs.isNotEmpty())) {
        xrayLazyStart = true
        xrayIdleSeconds = maxOf(120, autoSelector.intervalSec * 2)
        xrayFullIdleSeconds = 0
    }
}
