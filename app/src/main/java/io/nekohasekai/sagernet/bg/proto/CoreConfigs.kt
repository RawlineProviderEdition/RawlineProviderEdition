package app.rawline.mobile.bg.proto

import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.RouteManager
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.database.SettingsMapper
import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.config.ChainStepBuild
import app.rawline.mobile.outbound.config.ConfigGenerator
import app.rawline.mobile.outbound.config.GeneratedConfig
import app.rawline.mobile.outbound.config.GeneratorSettings
import app.rawline.mobile.outbound.config.PortLease
import app.rawline.mobile.outbound.config.ProfileProvider
import app.rawline.mobile.outbound.config.RoutingInput
import app.rawline.mobile.outbound.config.TestCandidate
import app.rawline.mobile.route.RouteDns
import app.rawline.mobile.route.RouteProfile
import app.rawline.mobile.scan.EndpointSources

/**
 * The config generator wired to the app: profiles come from the profile table, the settings and the build-time
 * globals from DataStore through [SettingsMapper], the route profile of the profile's group and the rule-set list from
 * RouteManager (main configs only; test configs read only the current profile's own DNS), the landing / front proxy
 * from the profile's group.
 */
object CoreConfigs {

    /** Stored profiles by id, each row parsed once per generation; group pairs resolved once per profile id too. */
    private class DatabaseProfiles(
        private val geoFallback: app.rawline.mobile.outbound.json.JsonObject = app.rawline.mobile.outbound.json.JsonObject(),
        private val forTest: Boolean = false,
        private val diagnostic: Boolean = false,
        private val resolveServerAddresses: Boolean = !diagnostic,
        private val directDomainStrategy: String = "",
    ) : ProfileProvider {
        private val cache = HashMap<Long, Outbound?>()
        private val groupCache = HashMap<Long, Pair<Long, Long>>()
        override fun get(id: Long): Outbound? = cache.getOrPut(id) {
            app.rawline.mobile.database.ProfileManager.getProfile(id)?.let {
                if (diagnostic) return@let it.outbound
                // A profile that takes its address from an IP list is handed out as a copy dialing it.
                val stored = it.outbound
                val applied = EndpointSources.apply(it)
                if (applied !== stored) applied
                else prepareOutbound(
                    profile = it,
                    fallback = geoFallback,
                    forTest = forTest,
                    resolveServerAddresses = resolveServerAddresses,
                    directDomainStrategy = directDomainStrategy,
                )
            }
        }
        override fun groupProxies(profileId: Long): Pair<Long, Long> = groupCache.getOrPut(profileId) {
            val groupId = SagerDatabase.proxyDao.getById(profileId)?.groupId ?: -1L
            if (groupId > 0) CoreConfigs.groupProxies(groupId).let { it.first to it.second } else -1L to -1L
        }
    }

    /** Geo sources and pre-tunnel bootstrap DNS resolution belong to the subscription even when routing is off. */
    fun prepareOutbound(
        profile: ProxyEntity,
        fallback: app.rawline.mobile.outbound.json.JsonObject = app.rawline.mobile.outbound.json.JsonObject(),
        forTest: Boolean = false,
        resolveServerAddresses: Boolean = true,
        directDomainStrategy: String = "",
    ): Outbound {
        val group = SagerDatabase.groupDao.getById(profile.groupId)
        val options = group?.subOptions
        var prepared = profile.outbound
        if (prepared is app.rawline.mobile.outbound.types.Custom && prepared.isXrayFullConfig()) {
            val document = options?.takeIf { it.routingProvider.isNotBlank() }?.let {
                app.rawline.mobile.route.ProviderRouteProfiles.sourceDocument(it.providerRouting, it.providerRoutingProfiles)
            }?.takeIf { it.isNotEmpty() } ?: fallback
            prepared = app.rawline.mobile.outbound.types.Custom().apply {
                parseFromJson(prepared.exportToJson())
                config = app.rawline.mobile.route.ProviderGeoAssets.xrayConfig(document, config, forTest)
            }
        }
        if (resolveServerAddresses && options != null) {
            val resolveConfig = options.serverAddressResolveConfig()
            if (resolveConfig.active) {
                val managed = app.rawline.mobile.policy.SubscriptionAccessPolicy.isManaged(group)
                prepared = ServerAddressPatcher.apply(prepared) { domain ->
                    BootstrapDohResolver.resolve(resolveConfig, domain, directDomainStrategy, managed = managed)
                }
            }
        }
        return prepared
    }

    /** [dns]: the routing profile's own DNS, null for the global one; [settings] must be mapped with the same. */
    fun generator(
        routing: RoutingInput = RoutingInput.DEFAULT,
        settings: GeneratorSettings = SettingsMapper.generatorSettings(),
        dns: RouteDns? = null,
    ): ConfigGenerator = ConfigGenerator(DatabaseProfiles(), settings, SettingsMapper.buildContext(dns), routing)

    /**
     * The main config of [profile]; throws with the generator's message when it cannot be built. [deferRuleSets]
     * is GeneratorSettings.deferRuleSets, for a start the user let go without its rule-sets. A config that will run
     * leases its bridge ports to [ports] (ConfigGenerator.build). [route] is the routing profile of the profile's group.
     */
    fun buildMain(
        profile: ProxyEntity,
        deferRuleSets: Boolean = false,
        ports: PortLease? = null,
        route: RouteProfile = RouteManager.routeFor(profile.groupId),
        resolveServerAddresses: Boolean = true,
    ): GeneratedConfig {
        val group = SagerDatabase.groupDao.getById(profile.groupId)
        val managed = app.rawline.mobile.policy.SubscriptionAccessPolicy.isManaged(group)
        if (managed) {
            // Managed subscriptions are strictly fail-closed: never disable provider routing or fall back to client routing.
            return buildMainWith(profile, deferRuleSets, ports, route, resolveServerAddresses = resolveServerAddresses)
        }
        val options = group?.subOptions
        if (options != null && options.routingProvider.isNotBlank() && options.providerRoutingEnabled && route.id == RouteManager.current().id) {
            try {
                return buildMainWith(profile, deferRuleSets, ports, route, resolveServerAddresses = resolveServerAddresses)
            } catch (e: Exception) {
                // A provider profile that cannot be used must not cost the connection: the subscription's own
                // routing goes off and the client's takes over, as when it was never enabled. Kept on when the
                // profile fails anyway, as the provider's routing was not the cause then.
                group.subOptions = options.copy(providerRoutingEnabled = false)
                SagerDatabase.groupDao.update(group)
                val fallback = runCatching { buildMainWith(profile, deferRuleSets, ports, route, resolveServerAddresses = resolveServerAddresses) }
                if (fallback.isFailure) {
                    group.subOptions = options
                    SagerDatabase.groupDao.update(group)
                    throw e
                }
                moe.matsuri.nb4a.utils.CoreLog.write("[Warning] Happ / Incy routing of \"${group.name}\" is unavailable (${e.message}); turned off, the client's routing is used")
                return fallback.getOrThrow()
            }
        }
        return buildMainWith(profile, deferRuleSets, ports, route, resolveServerAddresses = resolveServerAddresses)
    }

    fun buildRuleTest(profile: ProxyEntity, route: RouteProfile, inbound: String): GeneratedConfig =
        buildMainWith(profile, deferRuleSets = false, ports = null, groupRoute = route, diagnostic = true, diagnosticInbound = inbound)

    private fun buildMainWith(
        profile: ProxyEntity,
        deferRuleSets: Boolean,
        ports: PortLease?,
        groupRoute: RouteProfile,
        diagnostic: Boolean = false,
        diagnosticInbound: String = "",
        resolveServerAddresses: Boolean = true,
    ): GeneratedConfig = DataStore.configurationStore.withReadSnapshot {
        val group = SagerDatabase.groupDao.getById(profile.groupId)
        val managed = app.rawline.mobile.policy.SubscriptionAccessPolicy.isManaged(group)
        val (rawLanding, rawFront, groupName) = groupProxies(profile.groupId)
        // Landing proxy exits AFTER the VLESS node (does not expose VLESS server domain/IP), so it stays unlocked.
        // Front proxy dials the VLESS node directly (would expose VLESS host:port), so it stays locked in managed mode.
        val landing = rawLanding
        val front = if (managed) -1L else rawFront
        val t0 = android.os.SystemClock.elapsedRealtime()
        var resolvedProvider: Pair<String, app.rawline.mobile.outbound.json.JsonObject>? = null
        val route = if (diagnostic && !managed) {
            groupRoute.copy()
        } else {
            when (val routingResolution = app.rawline.mobile.policy.ManagedRuntimePolicy.resolveRouting(
                group = group,
                groupRoute = groupRoute,
                globalRoute = RouteManager.current(),
            )) {
                is app.rawline.mobile.policy.ManagedRuntimePolicy.RoutingResolution.Provider -> {
                    resolvedProvider = routingResolution.provider to routingResolution.document
                    routingResolution.profile
                }
                is app.rawline.mobile.policy.ManagedRuntimePolicy.RoutingResolution.GroupOverride -> routingResolution.profile
                is app.rawline.mobile.policy.ManagedRuntimePolicy.RoutingResolution.ProviderOff -> routingResolution.profile
                is app.rawline.mobile.policy.ManagedRuntimePolicy.RoutingResolution.Global -> routingResolution.profile
                is app.rawline.mobile.policy.ManagedRuntimePolicy.RoutingResolution.Blocked -> {
                    throw app.rawline.mobile.policy.ManagedPolicyViolationException(routingResolution.reason)
                }
            }
        }
        val tRoute = android.os.SystemClock.elapsedRealtime()
        // Provider routing below still wins over the routing profile's own DNS, which wins over Settings > DNS.
        val dns = route.activeDns()
        var settings = SettingsMapper.generatorSettings(dns).copy(
            deferRuleSets = deferRuleSets,
            // Only a config that will run has bridge ports to lease.
            bundledRuleSets = if (ports != null) app.rawline.mobile.bg.BundledRuleSets.install() else emptySet(),
        )
        settings = when (diagnosticInbound) {
            "tun-in" -> settings.copy(vpnMode = true, rootMode = false)
            "mixed-in", "http-in" -> settings.copy(vpnMode = false, rootMode = false, mixedInboundEnabled = true)
            else -> settings
        }
        val tSettings = android.os.SystemClock.elapsedRealtime()
        var tPkg = tSettings
        // Provider per-app policy replaces user app mode; managed mode fails closed if invalid/missing when required.
        when (val appResolution = app.rawline.mobile.policy.ManagedRuntimePolicy.resolveAppPolicy(group)) {
            is app.rawline.mobile.policy.ManagedRuntimePolicy.AppPolicyResolution.Blocked -> {
                throw app.rawline.mobile.policy.ManagedPolicyViolationException(appResolution.reason)
            }
            is app.rawline.mobile.policy.ManagedRuntimePolicy.AppPolicyResolution.Apply -> {
                val apps = appResolution.apps
                val allowedUids = if (apps.off) {
                    emptyList()
                } else {
                    val uidMap = app.rawline.mobile.utils.PackageCache.snapshot().uidMap
                    tPkg = android.os.SystemClock.elapsedRealtime()
                    app.rawline.mobile.outbound.config.VpnAppGuard.allowedUids(
                        uidMap, apps.packages.toSet(), apps.bypass,
                    )
                }
                settings = settings.copy(
                    perAppEnabled = !apps.off, perAppBypass = apps.bypass, perAppPackages = apps.packages,
                    perAppAllowedUids = allowedUids,
                )
            }
            app.rawline.mobile.policy.ManagedRuntimePolicy.AppPolicyResolution.UseUserSettings -> Unit
        }
        val tApps = android.os.SystemClock.elapsedRealtime()
        if (managed) {
            settings = settings.copy(
                mixedUsername = DataStore.managedListenerUser,
                mixedPassword = DataStore.managedListenerPass(),
            )
        }
        settings = app.rawline.mobile.policy.ManagedRuntimePolicy.enforceSettings(settings, managed, android.os.Build.VERSION.SDK_INT)
        if (!diagnostic) {
            val enabled = route.rules.filterNot { it.disabled }
            val sites = enabled.count { it.domain.isNotEmpty() || it.domain_suffix.isNotEmpty() || it.domain_keyword.isNotEmpty() || it.domain_regex.isNotEmpty() }
            val apps = enabled.count { it.package_name.isNotEmpty() }
            moe.matsuri.nb4a.utils.CoreLog.write("[Info] Routing profile=${route.id} group=${profile.groupId} rules=${enabled.size} domains=$sites apps=$apps block_quic=${settings.blockQuic}")
        }
        var routing = SettingsMapper.routingInput(route)
        val fullJson = profile.outbound.isXrayFullConfig()
        val providerRouting = resolvedProvider ?: app.rawline.mobile.route.ProviderRouting.stored(route)
        if (!diagnostic) app.rawline.mobile.route.ProviderGeoAssets.dropInstalledCopies()
        val geoFallback = providerRouting?.second ?: app.rawline.mobile.outbound.json.JsonObject()
        val inspectProfiles = DatabaseProfiles(geoFallback, diagnostic = true)
        providerRouting?.let { (_, document) ->
            if (fullJson) {
                val tunnel = app.rawline.mobile.route.ProviderRouting.settings(document,settings)
                settings = settings.copy(remoteDns = tunnel.remoteDns, dnsPredefinedRules = tunnel.dnsPredefinedRules, fakeDns = false)
                routing = SettingsMapper.routingInput(app.rawline.mobile.route.RouteProfile.defaultProfile())
            } else {
                // First: a lost geo list may turn the document's direct default into the server.
                val catalog = app.rawline.mobile.route.ProviderGeoAssets.resolve(route, document, routing.catalog, localOnly = diagnostic)
                settings = app.rawline.mobile.route.ProviderRouting.settings(document, settings)
                routing = RoutingInput(route, catalog, routing.selectors, routing.memberCheck)
            }
        }
        val tGeo = android.os.SystemClock.elapsedRealtime()
        val bundled = settings.bundledRuleSets
        // A provider's list is already a file on the phone, so it is never empty.
        val ready = { tag: String -> tag in bundled || routing.catalog.urlOf(tag)?.startsWith("file://") == true }
        if (deferRuleSets && DeferredRuleSets.failClosed(route, ready)) settings = settings.copy(dnsFinalOut = "remote")
        var context = SettingsMapper.buildContext(dns)
        if (app.rawline.mobile.outbound.config.TransportIpPolicy.ipv4Only(profile.outbound, inspectProfiles, landing, front)) {
            settings = app.rawline.mobile.outbound.config.TransportIpPolicy.settings(settings)
            context = app.rawline.mobile.outbound.config.TransportIpPolicy.context(context)
            moe.matsuri.nb4a.utils.CoreLog.write("[Info] ${profile.outbound.displayType()} uses IPv4-only tunnel and DNS; saved IPv6 preference is unchanged")
        }
        // Re-assert mandatory managed & provider security settings after provider/transport transforms so nothing can weaken them.
        settings = app.rawline.mobile.policy.ManagedRuntimePolicy.enforceProviderSettings(settings)
        settings = app.rawline.mobile.policy.ManagedRuntimePolicy.enforceSettings(settings, managed, android.os.Build.VERSION.SDK_INT)
        context = app.rawline.mobile.policy.ManagedRuntimePolicy.enforceBuildContext(context)
        val profiles = DatabaseProfiles(
            geoFallback = geoFallback,
            diagnostic = diagnostic,
            resolveServerAddresses = !diagnostic && resolveServerAddresses,
            directDomainStrategy = context.directDomainStrategy(),
        )
        val generated = EndpointSources.scope {
            ConfigGenerator(profiles, settings, context, routing).build(profile.id, landing, front, ports, groupName)
        }
        val tGen = android.os.SystemClock.elapsedRealtime()
        moe.matsuri.nb4a.utils.CoreLog.write(
            "[Debug] Profile ${profile.id} prep timings: route=${tRoute - t0}ms settings=${tSettings - tRoute}ms pkg=${tPkg - tSettings}ms guard=${tApps - tPkg}ms geo=${tGeo - tApps}ms gen=${tGen - tGeo}ms"
        )
        if (!generated.ok) error(generated.error ?: "config generation failed")
        moe.matsuri.nb4a.utils.CoreLog.write("[Info] "+DnsDiagnostics.summary(settings,providerRouting!=null,generated.tunnelDnsLabel))
        generated
    }

    /** One test config for every candidate at once, each under its own group's landing / front proxy. */
    fun buildTest(profileIds: List<Long>, ports: PortLease? = null): GeneratedConfig {
        val groups = HashMap<Long, Triple<Long, Long, String>>()
        val candidates = profileIds.map { id ->
            val groupId = SagerDatabase.proxyDao.getById(id)?.groupId ?: -1L
            val (landing, front, groupName) = groups.getOrPut(groupId) { groupProxies(groupId) }
            TestCandidate(id, landing, front, groupName)
        }
        val dns = RouteManager.customDns(DataStore.currentRouteId)
        val fallback = app.rawline.mobile.route.ProviderRouting.stored(RouteManager.current())?.second
            ?: app.rawline.mobile.outbound.json.JsonObject()
        val ctx = SettingsMapper.buildContext(dns)
        return EndpointSources.scope {
            ConfigGenerator(
                DatabaseProfiles(fallback, forTest = true, resolveServerAddresses = true, directDomainStrategy = ctx.directDomainStrategy()),
                SettingsMapper.generatorSettings(dns),
                ctx,
            ).buildTest(candidates, ports)
        }
    }

    fun buildChainStepTest(hops: List<Long>, groupId: Long, ports: PortLease): ChainStepBuild {
        val (landing, front, _) = groupProxies(groupId)
        val dns = RouteManager.customDns(DataStore.currentRouteId)
        val fallback = app.rawline.mobile.route.ProviderRouting.stored(RouteManager.current())?.second
            ?: app.rawline.mobile.outbound.json.JsonObject()
        val ctx = SettingsMapper.buildContext(dns)
        return EndpointSources.scope {
            ConfigGenerator(
                DatabaseProfiles(fallback, forTest = true, resolveServerAddresses = true, directDomainStrategy = ctx.directDomainStrategy()),
                SettingsMapper.generatorSettings(dns),
                ctx,
            ).buildChainStepTest(hops, landing, front, ports)
        }
    }

    /** (landing_proxy_id, front_proxy_id, name) of a group, -1 when unset (any id <= 0 is "none"). */
    private fun groupProxies(groupId: Long): Triple<Long, Long, String> {
        val group: ProxyGroup = (if (groupId > 0) SagerDatabase.groupDao.getById(groupId) else null) ?: return Triple(-1L, -1L, "")
        val landing = group.landingProxyId.takeIf { it > 0 } ?: -1L
        if (app.rawline.mobile.policy.SubscriptionAccessPolicy.isManaged(group)) {
            return Triple(landing, -1L, group.displayName())
        }
        val front = group.frontProxyId.takeIf { it > 0 } ?: -1L
        return Triple(landing, front, group.displayName())
    }
}
