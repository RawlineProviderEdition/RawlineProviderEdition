package app.rawline.mobile.outbound.config

import app.rawline.mobile.R
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.validation.vtr
import app.rawline.mobile.outbound.BuildContext
import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.OutboundChecks
import app.rawline.mobile.outbound.json.JsonArray
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.json.JsonValues
import app.rawline.mobile.outbound.json.jsonObjectOf
import app.rawline.mobile.outbound.types.AutoSelector
import app.rawline.mobile.outbound.types.Chain
import app.rawline.mobile.route.OutboundIds
import app.rawline.mobile.route.RouteProfile
import app.rawline.mobile.route.RuleSets
import app.rawline.mobile.route.RuleType
import app.rawline.mobile.validation.Empty
import app.rawline.mobile.validation.Family
import app.rawline.mobile.validation.Validation

/**
 * The desktop's config generator (src/configs/generate.cpp) for the Android app: [build] is BuildSingBoxConfig
 * (:2319-2395) for one selected profile under the route profile of [routing], [buildTest] is BuildTestConfig
 * (:2544-2693) for a batch of URL-test candidates. Sections are emitted in the desktop's order and serialised
 * compact with sorted keys, so a config matches the desktop's byte for byte wherever the inputs match.
 *
 * Not generated on Android (desktop-only or out of scope): raw route profiles, the `hijack` / `hijack-dns`
 * inbounds, route_exclude_address_set, TLS spoof, extra cores, auxiliary VPN endpoints, the L3 bridge and Tailscale profiles.
 */
class ConfigGenerator @JvmOverloads constructor(
    private val profiles: ProfileProvider,
    settings: GeneratorSettings,
    buildContext: BuildContext = BuildContext.DEFAULT,
    private val routing: RoutingInput = RoutingInput.DEFAULT,
    /** Unix seconds: result freshness and warm-health ages of auto-selector members. */
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private val chosenWarp = WarpHop.chosen(settings, profiles)
    private val settings = chosenWarp?.let { settings.copy(warpMode = WarpHop.modeOf(it)) } ?: settings
    private val buildContext = buildContext.copy(visionUdp443 = this.settings.enableWarp && this.settings.warpMode == "masque")

    private fun warpHop(): Outbound = chosenWarp ?: WarpHop.outbound(settings)

    /** A server that already leaves through the chosen WARP is not wrapped in it again: one identity cannot carry itself. */
    private fun leavesThroughChosenWarp(profileId: Long, landingProxyId: Long, frontProxyId: Long): Boolean {
        val warp = settings.warpProfile
        if (chosenWarp == null) return false
        val hops = profiles.get(profileId)?.takeIf { it.type == "chain" }?.let { TypeAccess.chainHops(it) }.orEmpty()
        // A copy of it under another id holds the same identity.
        val chosen = profiles.get(warp)
        return (hops + listOf(profileId, landingProxyId, frontProxyId)).any { it == warp || (it > 0 && WarpHop.sameIdentity(profiles.get(it), chosen)) }
    }

    /** The WireGuard or MASQUE server the main path already leaves through, -1 when it is another kind. */
    private fun tunnelExitOf(reads: ProfileProvider, profileId: Long, landingProxyId: Long): Long {
        val exit = if (landingProxyId > 0) landingProxyId
            else reads.get(profileId)?.takeIf { it.type == "chain" }?.let { TypeAccess.chainHops(it).lastOrNull() } ?: profileId
        return if (reads.get(exit)?.type in listOf("wireguard", "masque")) exit else -1L
    }

    /**
     * The config for the started profile [profileId]; [landingProxyId] becomes the exit and [frontProxyId] the
     * entry of the main chain when > 0 (the group's landing / front proxy, generate.cpp:1815-1832). An auto-selector
     * ignores both: each member is built with the landing / front proxy of the tracked group it came from, the one its
     * plan checked it against. The bridge ports go to [ports], which the box running the config closes; without one
     * they are leased for the build only. [groupName] names the group when its landing / front proxy is gone.
     */
    @JvmOverloads
    fun build(
        profileId: Long, landingProxyId: Long = -1, frontProxyId: Long = -1, ports: PortLease? = null, groupName: String = "",
    ): GeneratedConfig {
        val lease = ports ?: PortLease()
        try {
            return buildLeased(profileId, landingProxyId, frontProxyId, lease, groupName)
        } finally {
            if (ports == null) lease.close()
        }
    }

    private fun buildLeased(profileId: Long, landingProxyId: Long, frontProxyId: Long, ports: PortLease, groupName: String): GeneratedConfig {
        if (settings.enableWarp && leavesThroughChosenWarp(profileId, landingProxyId, frontProxyId))
            return ConfigGenerator(profiles, settings.copy(enableWarp = false), buildContext, routing, clock)
                .buildLeased(profileId, landingProxyId, frontProxyId, ports, groupName)
        val reads = RecordingProfiles(profiles)
        if (chosenWarp != null) reads.get(settings.warpProfile)
        val profile = reads.get(profileId) ?: return GeneratedConfig.failure("Profile $profileId does not exist")
        if (profile.invalid) return GeneratedConfig.failure("Profile $profileId has a type this build cannot use: ${profile.type}")
        // A custom full config is the whole core config (:2320-2350), never wrapped in WARP.
        val custom = TypeAccess.asCustom(profile)
        if (custom != null && custom.isFullConfig()) {
            val core = custom.build(buildContext).json
            if (core.isEmpty()) return GeneratedConfig.failure("Custom full config is not a valid JSON object")
            var tproxy: RootTproxyCapture? = null
            if(settings.vpnMode && core.array("inbounds").filterIsInstance<JsonObject>().none { it.string("type")=="tun" }) {
                val inbounds=core.array("inbounds")
                val state=BuildState(forTest=false, ports)
                if(settings.tproxyRoot) {
                    inbounds.add(buildTproxyInbound(state) ?: return GeneratedConfig.failure(state.error.orEmpty()))
                    inbounds.add(dnsInbound())
                    tproxy=rootTproxyCapture(state)
                } else inbounds.add(buildTunInbound(state))
                core["inbounds"]=inbounds
                if(core.obj("dns").array("servers").isEmpty()) {
                    core["dns"]=jsonObjectOf("servers" to JsonArray.of(jsonObjectOf(
                        "type" to "udp","tag" to Tags.DNS_DIRECT,"server" to "1.1.1.1")))
                }
                val route=core.obj("route")
                route["auto_detect_interface"]=true
                if(!route.contains("default_domain_resolver")) {
                    val server=(core.obj("dns").array("servers").firstOrNull() as? JsonObject)?.string("tag").orEmpty()
                    if(server.isNotEmpty()) route["default_domain_resolver"]=jsonObjectOf("server" to server)
                }
                core["route"]=route
            }
            if(appGuard) VpnAppGuard.apply(core,settings.perAppAllowedUids)
            return GeneratedConfig(
                coreConfig = core.toCompact(),
                xrayConfig = null,
                needXray = false,
                xrayDnsStrategy = "",
                xrayFullConfigs = emptyList(),
                outboundTags = emptyList(),
                tagToProfileId = emptyMap(),
                fullConfigs = emptyMap(),
                skipped = emptyMap(),
                tunIPv4Cidr = tunIPv4CidrOf(core),
                rootTproxy = tproxy,
                error = null,
                involvedProfileIds = reads.ids,
            )
        }
        val storedRoute = routing.profile
            ?: return GeneratedConfig.failure("Routing profile does not exist, try resetting the route profile in Routing Settings")
        val route = routeProfileForBuild(storedRoute)
        val storedIndexes = storedRoute.rules.indices.filter { !storedRoute.rules[it].disabled }

        // One plan serves the Xray decision and the build (the desktop plans twice, :446-452 and :1631).
        val selectorHop = if (profile.type == "chain") TypeAccess.chainHops(profile).firstNotNullOfOrNull { id ->
            (reads.get(id) as? AutoSelector)?.let { id to it }
        } else null
        val selector = (profile as? AutoSelector)?.let { profileId to it } ?: selectorHop
        val plan = selector?.let { (id, outbound) -> AutoSelectorPlanner(routing.selectors, clock).plan(id, outbound) }
        // An auto-selector builds each member with the landing / front proxy of the group it came from.
        val landing = if (profile is AutoSelector) -1L else landingProxyId
        val front = if (profile is AutoSelector) -1L else frontProxyId

        val state = BuildState(forTest = false, ports)
        val remoteVpnTypes = listOf("openconnect", "openvpn")
        // SSTP advertises no routes: its peer's LAN is every private range except the phone's own network.
        state.sstpRemoteLan = settings.vpnMode && profile.type in listOf("sstp", "l2tp", "ikev2")
        state.remotePrivateNetworks = state.sstpRemoteLan || settings.vpnMode &&
            (profile.type in remoteVpnTypes || (profile.type == "chain" &&
                TypeAccess.chainHops(profile).firstOrNull()?.let { reads.get(it)?.type in remoteVpnTypes } == true))
        for (id in route.usedOutboundIds()) {
            if (id < 0 || id == profileId) continue
            // A rule's Xray full config runs as its proxy outbound (the main profile keeps the whole config).
            (reads.get(id) as? app.rawline.mobile.outbound.types.Custom)?.routeOutbound()?.let { reads.overrides[id] = it }
        }
        val chains = ChainBuilder(reads, buildContext, state, if (settings.enableWarp) warpHop() else null)
        calculatePrerequisites(state, chains, reads, profile, profileId, route, landing, front, plan)
        if (state.failed) return GeneratedConfig.failure(state.error)

        buildLogSection(state)
        buildNtpSection(state)
        buildCertificateSection(state)
        buildInboundSection(state)
        val origin = HopOrigin(profile, listOf(ChainGroup(groupName, landing, front)))
        buildOutboundsSection(state, chains, reads, profile, profileId, landing, front, plan, selectorHop, origin)
        if (state.failed) return GeneratedConfig.failure(state.error)
        clampTunToWireGuard(state)
        buildDnsSection(state, useDnsObj = true)
        buildRouteSection(state, route, storedIndexes)
        if (state.failed) return GeneratedConfig.failure(state.error)
        val routeRules = state.coreConfig.obj("route").array("rules")
        val routeOrigins = routeRules.filterIsInstance<JsonObject>().map { rule ->
            state.routeRuleOrigins[rule] ?: RouteRuleOrigin(RouteRuleOriginKind.QUIC_GUARD)
        }
        if(appGuard) VpnAppGuard.apply(state.coreConfig,settings.perAppAllowedUids)
        val guardCount = (state.coreConfig.obj("route").array("rules").size - routeRules.size).coerceAtLeast(0)
        buildExperimentalSection(state)
        buildServicesSection(state)
        buildXrayConfig(state)
        if (state.failed) return GeneratedConfig.failure(state.error)

        val anyXray = state.isXrayNeeded || state.xrayFullConfigs.isNotEmpty()
        return GeneratedConfig(
            coreConfig = state.coreConfig.toCompact(),
            tunnelDnsLabel = state.tunnelDnsLabel,
            xrayConfig = if (state.isXrayNeeded) state.xrayConfig.toCompact() else null,
            needXray = state.isXrayNeeded,
            xrayDnsStrategy = if (anyXray) buildContext.xrayOutboundDomainStrategy() else "",
            xrayFullConfigs = ArrayList(state.xrayFullConfigs),
            outboundTags = emptyList(),
            tagToProfileId = emptyMap(),
            fullConfigs = emptyMap(),
            skipped = emptyMap(),
            tunIPv4Cidr = state.tunIPv4Cidr,
            error = null,
            involvedProfileIds = reads.ids,
            autoSelector = state.autoSelector,
            rootTproxy = if (settings.tproxyRoot) rootTproxyCapture(state) else null,
            carrierPlans = state.carrierPlans.values.toList(),
            optionalCarrierKeys = state.selectorCarriers.mapNotNull { state.carrierPlans[it]?.key }.toSet() -
                state.requiredCarriers.mapNotNull { state.carrierPlans[it]?.key }.toSet(),
            routeRuleOrigins = List(guardCount) { RouteRuleOrigin(RouteRuleOriginKind.PER_APP_GUARD) } + routeOrigins,
            outboundNames = buildMap {
                for ((id, tag) in state.prerequisites.outboundMap) {
                    if (id >= 0) reads.get(id)?.let { put(tag, it.displayName()) }
                }
                put(Tags.PROXY, profile.displayName())
            },
        )
    }

    /**
     * The profile the build works on: a copy (the desktop copies it too, :1964) without its disabled rules, which the
     * desktop skips in every rule walk (23b5bfcb), and with the Linux-only `bypass` action turned into `route` to the
     * same outbound (D12), so it also feeds the DNS and tun lists like any route rule.
     */
    private fun routeProfileForBuild(profile: RouteProfile): RouteProfile = profile.copy().also { copy ->
        copy.rules.removeAll { it.disabled }
        for (rule in copy.rules) if (rule.action == "bypass") rule.action = "route"
    }

    /**
     * calculatePrerequisites (:542-745) minus auxiliary endpoints, the DNS-server hijack and extra cores: the WARP
     * identity check, the Xray decision, the route outbounds, the rule-sets, the DNS site lists and the tun exclusions.
     */
    private fun calculatePrerequisites(
        state: BuildState, chains: ChainBuilder, reads: ProfileProvider, profile: Outbound, profileId: Long, route: RouteProfile,
        landingProxyId: Long, frontProxyId: Long, plan: AutoSelectorPlan?,
    ) {
        val pre = state.prerequisites
        if (settings.enableWarp && chosenWarp == null && (settings.warpProfile > 0 || WarpHop.missing(settings))) {
            state.error = WarpHop.MISSING_ERROR
            return
        }
        pre.outboundMap[OutboundIds.PROXY] = Tags.PROXY
        pre.outboundMap[OutboundIds.DIRECT] = Tags.DIRECT
        pre.outboundMap[OutboundIds.WARP_BYPASS] = if (settings.enableWarp) Tags.WARP_BYPASS else Tags.PROXY
        state.proxyUsesXray = chains.proxyPathUsesXray(profile, plan?.build ?: emptyList())

        // Route outbounds (:580-618), each profile once (D12): a chain takes as many suffixes as it has hops.
        // Each outbound is wrapped in its group's landing / front proxies exactly like the main chain
        // (buildOutboundsSection), so a server the group only dials through its front proxy is not left bare here.
        var suffix = 0
        val tunnelExit = if (settings.enableWarp || plan != null) -1L else tunnelExitOf(reads, profileId, landingProxyId)
        for (id in route.usedOutboundIds()) {
            if (id < 0) continue
            // One identity cannot run twice: a rule to the WARP that already carries everything takes that path.
            // So does a rule to a chain that ends in it.
            val running = if (chosenWarp != null) settings.warpProfile else tunnelExit
            val exit = if (running > 0) tunnelExitOf(reads, id, routeChainWrap(reads, id).first ?: -1L) else -1L
            if (running > 0 && (id == running || exit == running || WarpHop.sameIdentity(reads.get(exit), reads.get(running)))) {
                pre.outboundMap[id] = Tags.PROXY
                continue
            }
            val needed = reads.get(id)
            if (needed == null) {
                state.error = "The routing profile is referencing outbounds that no longer exist, consider revising your settings"
                return
            }
            if (needed.isExtraCore() || TypeAccess.isCustomFullConfig(needed) || needed.isXrayFullConfig()) {
                state.error = "Профиль «${needed.displayName()}» нельзя выбрать в правилах маршрутизации: это полный конфиг Xray или sing-box, он работает только как основной. Выберите обычный профиль."
                return
            }
            val (landing, front) = routeChainWrap(reads, id)
            val hopIds = ArrayList<Long>()
            if (landing != null) hopIds.add(landing)
            if (needed.type == "chain") {
                val hops = TypeAccess.chainHops(needed)
                if (hops.isEmpty()) {
                    state.error = "Chain outbound in routing profile is empty or corrupted"
                    return
                }
                for (hopId in hops) {
                    val hop = reads.get(hopId)
                    if (hop == null) {
                        state.error = "Chain outbound in routing profile contains a missing profile"
                        return
                    }
                    if (hop.isExtraCore() || TypeAccess.isCustomFullConfig(hop) || hop.isXrayFullConfig() || hop.type == "chain") {
                        state.error = "Chain hops in routing profile cannot use an extra core, a custom full config, or be of type chain"
                        return
                    }
                }
                hopIds.addAll(hops.asReversed().toList())
            } else {
                hopIds.add(id)
            }
            if (front != null) hopIds.add(front)
            for (hopId in hopIds) {
                val hop = reads.get(hopId) ?: continue
                if (chains.usesXrayCore(hop)) state.proxyUsesXray = true
            }
            pre.outboundMap[id] = hopTag(Tags.ROUTE_CHAIN_PREFIX, suffix)
            pre.routeOutboundGroups.add(hopIds.toList())
            suffix += hopIds.size
        }

        collectRuleSets(state, route)
        if (state.failed) return
        if (!state.forTest) collectUserDns(state)

        if (settings.enableDnsRouting) {
            val directSites = route.directSites()
            parseDomainSelectors(directSites, pre.directDns)
            pre.needDirectDnsRules = directSites.isNotEmpty()
            // With a direct final DNS these need an explicit remote-DNS carve-out.
            val proxySites = route.proxySites()
            parseDomainSelectors(proxySites, pre.proxyDns)
            pre.needProxyDnsRules = proxySites.isNotEmpty()
            for (entry in route.conditionalSites()) {
                val selectors = DomainSelectors()
                parseDomainSelectors(entry.sites, selectors)
                val server = if (entry.outbound == OutboundIds.DIRECT) Tags.DNS_DIRECT else Tags.DNS_REMOTE
                pre.conditionalDns.add(Triple(server, entry.conditions, selectors))
            }
        }

        for (id in groupProxyIds(landingProxyId, frontProxyId, plan)) {
            if (id <= 0) continue
            val groupProxy = reads.get(id) ?: continue
            if (chains.usesXrayCore(groupProxy)) state.proxyUsesXray = true
        }

        parseSelectorList(route.directIps()) { prefix, value -> if (prefix == "ip:") pre.directIpCidrs.add(value) }

        if (settings.bypassLan && !state.remotePrivateNetworks) {
            // sing-tun keeps an excluded range out of the tun entirely, so a rule aimed at one would never fire (#1741).
            val hijacked = route.hijackedIps(settings.privateRanges)
            for (saved in settings.privateRanges) {
                if (saved.isBlank()) continue
                val range = DnsServers.routeExcludePrefix(saved)
                if (range.isEmpty()) {
                    if (settings.vpnMode && !state.forTest) Logs.w("Skipped the Tun private range \"${saved.trim()}\": it is not a valid IP address or CIDR.")
                    continue
                }
                if (hijacked.none { Cidrs.overlap(range, it) }) pre.bypassedPrivateRanges.add(range)
            }
        }

        collectPerAppDns(pre, route)
    }

    /**
     * DNS exits of the app rules: the core resolves a connection through the dns rules with its own metadata
     * (fakeip is skipped for those queries, dns/router.go:309), so a rule naming packages and a chain other than
     * dns-remote's own `proxy` detour needs a per-chain resolver. The rule's network conditions carry over;
     * reject/hijack-dns rules resolve nothing and `proxy`/`warp-bypass`-without-WARP already is dns-remote's detour.
     * Consecutive rules sharing chain and networks merge; a package named by an earlier rule keeps that exit
     * (route rules are first-match, and a later duplicate rule would shadow it).
     */
    private fun collectPerAppDns(pre: Prerequisites, route: RouteProfile) {
        val seenPackages = HashSet<String>()
        for (rule in route.rules) {
            if (rule.type == RuleType.ENDPOINT_PREFERRED_BY.id) continue
            if (rule.effectiveAction() != "route" || rule.package_name.isEmpty()) continue
            val chain = pre.outboundMap[rule.outbound_id] ?: continue
            val entry: PerAppDns = when {
                chain == Tags.PROXY -> continue
                chain == Tags.DIRECT -> PerAppDns(Tags.DNS_DIRECT, null)
                else -> PerAppDns("${Tags.DNS_REMOTE_CHAIN_PREFIX}$chain", chain)
            }
            val packages = rule.package_name.map { it.trim() }.filter { it.isNotEmpty() && seenPackages.add(it) }
            if (packages.isEmpty()) continue
            val networks = rule.network_type.map { it.trim() }.filter { it.isNotEmpty() }
            val last = pre.perAppDns.lastOrNull()
            if (last != null && last.serverTag == entry.serverTag && last.networkTypes == networks) {
                last.packages.addAll(packages)
            } else {
                entry.packages.addAll(packages)
                entry.networkTypes.addAll(networks)
                pre.perAppDns.add(entry)
            }
        }
    }

    /**
     * The landing / front proxies the main path dials: the given pair, or for an auto-selector those of the groups its
     * built members came from, each once.
     */
    private fun groupProxyIds(landingProxyId: Long, frontProxyId: Long, plan: AutoSelectorPlan?): Collection<Long> {
        if (plan == null) return listOf(frontProxyId, landingProxyId)
        val ids = LinkedHashSet<Long>()
        for (id in plan.build) {
            val group = plan.groupOf(id) ?: continue
            ids.add(group.frontProxyId)
            ids.add(group.landingProxyId)
        }
        return ids
    }

    /**
     * The group pair of a route outbound, each side null when unset or dangling (the group editor resets a deleted
     * front / landing proxy on open, as dialog_edit_group.cpp:42-49 does): a route chain must never fail the start
     * over a stale group reference, it is built without that side instead.
     */
    private fun routeChainWrap(reads: ProfileProvider, id: Long): Pair<Long?, Long?> {
        val (landing, front) = reads.groupProxies(id)
        val l = if (landing > 0 && reads.get(landing) != null) landing else null
        val f = if (front > 0 && reads.get(front) != null) front else null
        return l to f
    }

    /** The tag of the routing rules' path that leaves through the profile [exit], "" when no rule runs it. */
    private fun routeTagEndingIn(state: BuildState, reads: ProfileProvider, exit: Long): String {
        var suffix = 0
        for (hops in state.prerequisites.routeOutboundGroups) {
            if (hops.first() == exit || WarpHop.sameIdentity(reads.get(hops.first()), reads.get(exit))) return hopTag(Tags.ROUTE_CHAIN_PREFIX, suffix)
            suffix += hops.size
        }
        return ""
    }

    /**
     * get_used_rule_sets resolved the way buildRuleSetArray does (:1916-1936): an `.srs` URL downloads verbatim under
     * its hashed tag, a srslist name through the ruleset_mirror. Entries are trimmed and deduplicated by tag (the core
     * refuses a repeated tag), and an unknown name fails here instead of at core start (D12).
     */
    private fun collectRuleSets(state: BuildState, route: RouteProfile) {
        val sets = state.prerequisites.ruleSets
        for ((index, rule) in route.rules.withIndex()) {
            if (rule.type == RuleType.ENDPOINT_PREFERRED_BY.id) continue
            for (raw in rule.rule_set) {
                val entry = raw.trim()
                if (entry.isEmpty()) continue
                val tag = RuleSets.tagFor(entry)
                if (sets.containsKey(tag)) continue
                if (RuleSets.isUrl(entry)) {
                    sets[tag] = entry
                    continue
                }
                val listed = if (entry == RuleSets.ADBLOCK_TAG) RuleSets.ADBLOCK_URL else routing.catalog.urlOf(entry)
                if (listed == null) {
                    val ruleName = rule.name.ifBlank { "#${index + 1}" }
                    state.error = "Unknown rule-set \"$entry\" in rule \"$ruleName\" of routing profile \"${route.name}\""
                    return
                }
                sets[tag] = RuleSets.mirrorLink(listed, settings.rulesetMirror)
            }
        }
    }

    /**
     * The user's DNS rules. One the editor would refuse (a typo stored by an older version, a server it cannot read)
     * is left out rather than stopping the connection, and so is a catalog list it does not know.
     */
    private fun collectUserDns(state: BuildState) {
        val pre = state.prerequisites
        for (rule in settings.dnsRules) {
            if (!rule.enabled || rule.problem().isNotEmpty()) continue
            val match = DnsRules.parse(rule.sites)
            val selectors = DomainSelectors()
            match.domains.forEach { selectors.domains.add(it) }
            match.suffixes.forEach { selectors.suffixes.add(it) }
            match.keywords.forEach { selectors.keywords.add(it) }
            match.regexes.forEach { selectors.regexes.add(it) }
            for (entry in match.ruleSets) {
                val url = if (RuleSets.isUrl(entry)) entry else {
                    val listed = routing.catalog.urlOf(entry) ?: continue
                    RuleSets.mirrorLink(listed, settings.rulesetMirror)
                }
                val tag = RuleSets.tagFor(entry)
                pre.ruleSets.putIfAbsent(tag, url)
                selectors.ruleSets.add(tag)
            }
            if (selectors.hasInlineConditions() || selectors.ruleSets.isNotEmpty()) pre.userDns.add(rule to selectors)
        }
    }

    private fun parseDomainSelectors(items: List<String>, sink: DomainSelectors) = parseSelectorList(items) { prefix, value ->
        when (prefix) {
            "ruleset:" -> sink.ruleSets.add(value)
            "domain:" -> sink.domains.add(value)
            "suffix:" -> sink.suffixes.add(value)
            "keyword:" -> sink.keywords.add(value)
            "regex:" -> sink.regexes.add(value)
        }
    }

    /** parseSelectorList (:116-134): the first prefix a trimmed item starts with takes the trimmed rest, if any. */
    private fun parseSelectorList(items: List<String>, sink: (prefix: String, value: String) -> Unit) {
        for (raw in items) {
            val item = raw.trim()
            val prefix = SELECTOR_PREFIXES.firstOrNull { item.startsWith(it) } ?: continue
            val value = item.substring(prefix.length).trim()
            if (value.isNotEmpty()) sink(prefix, value)
        }
    }

    /**
     * One test box for every candidate at once (BuildTestConfig, :2544-2693): a candidate is a chain under the
     * prefix `proxy-<profile id>` whose ingress tag `proxy-<profile id>-0` is reported in
     * [GeneratedConfig.outboundTags]. The desktop numbers candidates per build instead; ids keep the tags of builds
     * that test at once (a failed probe's halves) apart, as the core's result buffers are process-wide. There is no
     * `proxy` tag, no inbounds except the Xray -> sing-box bridges, no experimental or services section, and the
     * DNS falls through to dns-direct. Xray candidates share one Xray config; custom Xray full configs each get
     * their own instance ([GeneratedConfig.xrayFullConfigs]). The bridge ports go to [ports] as in [build].
     */
    @JvmOverloads
    fun buildTest(candidates: List<TestCandidate>, ports: PortLease? = null): GeneratedConfig {
        val lease = ports ?: PortLease()
        try {
            return buildTestLeased(candidates, lease)
        } finally {
            if (ports == null) lease.close()
        }
    }

    /**
     * The scan's probe box: every candidate is the scan's base cloned onto one target, so the candidate check is
     * skipped (the base was checked once) and one failed build fails the whole box.
     */
    fun buildScanTest(candidates: List<TestCandidate>): GeneratedConfig =
        PortLease().use { lease -> buildTestLeased(candidates, lease, chainPrefix = "scan", validate = false) }

    @JvmOverloads
    fun buildChainStepTest(hops: List<Long>, landingProxyId: Long, frontProxyId: Long, ports: PortLease? = null): ChainStepBuild {
        if (hops.isEmpty()) return ChainStepBuild(error = vtr(R.string.chain_step_no_hops))
        val front = frontProxyId.takeIf { it > 0 } ?: -1L
        val landing = landingProxyId.takeIf { it > 0 } ?: -1L
        val involved = ArrayList(hops)
        if (front > 0) involved.add(front)
        if (landing > 0) involved.add(landing)
        for (id in involved) {
            val hop = profiles.get(id) ?: return ChainStepBuild(
                error = vtr(if (id == front || id == landing) R.string.chain_step_group_proxy_missing else R.string.chain_step_hop_missing),
            )
            if (hop.isExtraCore() || hop.isXrayFullConfig()) return ChainStepBuild(error = vtr(R.string.chain_step_untestable))
            if (hop.type == "autoselector") return ChainStepBuild(error = vtr(R.string.chain_step_selector))
        }
        val lease = ports ?: PortLease()
        try {
            val checker = ChainBuilder(profiles, buildContext.copy(buildingTestConfig = true), BuildState(forTest = true, lease))
            val rejected = rejectedMembers(checker, profiles, involved.distinct())
            for ((id, reason) in rejected) Logs.w("Invalid ent ${profiles.get(id)?.name.orEmpty()}: $reason")
            if (front in rejected || landing in rejected) return ChainStepBuild(error = vtr(R.string.chain_step_group_proxy_invalid))
            val invalidHops = hops.indices.filterTo(LinkedHashSet<Int>()) { hops[it] in rejected }
            val hasLanding = landing > 0

            val overrides = HashMap<Long, Outbound>()
            val probes = HashMap<Long, ChainStepProbe>()
            val exitTypes = HashMap<Long, String>()
            val candidates = ArrayList<TestCandidate>()
            var nextId = -2_000_000L
            fun addProbe(topFirst: List<Long>, probe: ChainStepProbe) {
                val chain = Chain()
                if (front > 0) chain.list.add(front)
                chain.list.addAll(topFirst)
                val id = nextId--
                overrides[id] = chain
                probes[id] = probe
                exitTypes[id] = profiles.get(topFirst.last())?.type.orEmpty()
                candidates.add(TestCandidate(id))
            }
            var pathValid = true
            for (i in hops.indices) {
                if (i in invalidHops) {
                    pathValid = false
                    continue
                }
                if (i > 0) addProbe(listOf(hops[i]), ChainStepProbe(i, alone = true))
                if (pathValid) addProbe(hops.subList(0, i + 1), ChainStepProbe(i, alone = false))
            }
            if (hasLanding) {
                addProbe(listOf(landing), ChainStepProbe(hops.size, alone = true))
                if (pathValid) addProbe(hops + landing, ChainStepProbe(hops.size, alone = false))
            }
            if (candidates.isEmpty()) return ChainStepBuild(invalidHops = invalidHops, hasLanding = hasLanding)

            val synthetic = object : ProfileProvider {
                override fun get(id: Long): Outbound? = overrides[id] ?: profiles.get(id)

                override fun groupProxies(profileId: Long): Pair<Long, Long> = profiles.groupProxies(profileId)
            }
            val build = ConfigGenerator(
                profiles = synthetic, settings = settings, buildContext = buildContext, routing = routing, clock = clock,
            ).buildTestLeased(candidates, lease)
            if (!build.ok) return ChainStepBuild(error = build.error.orEmpty(), invalidHops = invalidHops, hasLanding = hasLanding)
            val tagToProbe = LinkedHashMap<String, ChainStepProbe>()
            val vpnEndpointTags = ArrayList<String>()
            for ((tag, id) in build.tagToProfileId) {
                probes[id]?.let { tagToProbe[tag] = it }
                val exitType = exitTypes[id]
                if (exitType == "openvpn" || exitType == "openconnect") vpnEndpointTags.add(tag)
            }
            return ChainStepBuild("", build, tagToProbe, invalidHops, vpnEndpointTags, hasLanding)
        } finally {
            if (ports == null) lease.close()
        }
    }

    private fun buildTestLeased(
        candidates: List<TestCandidate>, ports: PortLease, chainPrefix: String = Tags.TEST_CHAIN_PREFIX, validate: Boolean = true,
    ): GeneratedConfig {
        val ctx = buildContext.copy(buildingTestConfig = true)
        val state = BuildState(forTest = true, ports)
        val chains = ChainBuilder(profiles, ctx, state)
        // The DNS section comes before the chains here, so their ECH query names are collected up front (:2714-2719).
        for (candidate in candidates) {
            for (hopId in chains.unwrapChain(candidate.id)) profiles.get(hopId)?.let { state.collectEchQueryName(it) }
        }
        buildDnsSection(state, useDnsObj = false)
        buildLogSection(state)
        buildCertificateSection(state)
        buildNtpSection(state)

        val outboundTags = ArrayList<String>()
        val tagToProfileId = LinkedHashMap<String, Long>()
        val fullConfigs = LinkedHashMap<Long, String>()
        val xrayFullConfigs = ArrayList<String>()
        val skipped = LinkedHashMap<Long, String>()

        // A repeated candidate would repeat its id-derived tags.
        val resolved = candidates.distinctBy { it.id }.map { it to profiles.get(it.id) }
        var xrayCount = 0
        var chainCount = 0
        for ((_, outbound) in resolved) {
            if (outbound == null) continue
            if (outbound.isXray()) xrayCount++
            if (outbound.type == "chain") chainCount++
        }
        // Reserved in one batch so no two candidates collide; every chain is assumed to transition twice (:2553-2554).
        val xrayPorts = ports.reserve(xrayCount + 2 * chainCount)
        var xrayPortIdx = 0

        for ((candidate, outbound) in resolved) {
            val id = candidate.id
            if (outbound == null) {
                skipped[id] = "Profile does not exist"
                continue
            }
            val skipReason = classifyTestCandidate(outbound)
            if (skipReason != null) {
                skipped[id] = skipReason
                continue
            }
            if (outbound.invalid) {
                skipped[id] = "Unsupported profile type: ${outbound.type}"
                continue
            }
            if (outbound.isXrayFullConfig()) {
                val invalid = chains.candidateError(listOf(id))
                if (invalid.isNotEmpty()) {
                    skipped[id] = invalid
                    continue
                }
                // The single xrayConfig slot is drained per full config so they all share one sing-box.
                val mark = ChainBuildMark(state)
                val tag = chains.buildOutboundChain(ChainRequest(listOf(id), prefix = "${Tags.TEST_XRAY_FULL_PREFIX}-$id"))
                if (state.failed) {
                    skipped[id] = state.error
                    mark.rollback()
                    continue
                }
                if (!state.isXrayNeeded || state.xrayConfig.isEmpty()) {
                    skipped[id] = "Custom Xray full config produced no Xray config"
                    continue
                }
                xrayFullConfigs.add(state.xrayConfig.toCompact())
                state.xrayConfig = JsonObject()
                state.isXrayNeeded = false
                outboundTags.add(tag)
                tagToProfileId[tag] = id
                continue
            }
            val customCandidate = TypeAccess.asCustom(outbound)
            if (customCandidate != null && customCandidate.isFullConfig()) {
                // Passed through as its own config with the inbounds emptied (:2606-2612).
                val obj = customCandidate.configObject()
                obj["inbounds"] = JsonArray()
                fullConfigs[id] = obj.toCompact()
                continue
            }
            val hopIds = ArrayList<Long>()
            if (candidate.landingProxyId > 0) hopIds.add(candidate.landingProxyId)
            hopIds.addAll(chains.unwrapChain(id))
            if (candidate.frontProxyId > 0) hopIds.add(candidate.frontProxyId)
            val origin = HopOrigin(outbound, listOf(ChainGroup(candidate.groupName, candidate.landingProxyId, candidate.frontProxyId)))
            val invalid = if (validate) chains.candidateError(hopIds, origin) else ""
            if (invalid.isNotEmpty()) {
                skipped[id] = invalid
                continue
            }
            var singToXrayPort = -1
            var xrayToSingPort = -1
            if (outbound.isXray()) singToXrayPort = xrayPorts[xrayPortIdx++]
            if (outbound.type == "chain") {
                singToXrayPort = xrayPorts[xrayPortIdx++]
                xrayToSingPort = xrayPorts[xrayPortIdx++]
            }
            val mark = ChainBuildMark(state)
            val tag = chains.buildOutboundChain(
                ChainRequest(
                    hopIds, "$chainPrefix-$id",
                    singToXrayPort = singToXrayPort, xrayToSingPort = xrayToSingPort, origin = origin,
                ),
            )
            // skipFailedBuild (generate.cpp): a profile whose chain fails halfway is reported failed; the rest still test.
            if (state.failed) {
                if (!validate) return GeneratedConfig.failure(state.error)
                skipped[id] = state.error
                mark.rollback()
                continue
            }
            outboundTags.add(tag)
            tagToProfileId[tag] = id
        }

        buildXrayConfig(state)
        if (state.failed) return GeneratedConfig.failure(state.error)
        state.outbounds.add(jsonObjectOf("type" to "direct", "tag" to Tags.DIRECT))
        state.coreConfig["outbounds"] = state.outbounds
        state.coreConfig["endpoints"] = state.endpoints
        val inbounds = JsonArray()
        val routeRules = JsonArray()
        for (i in state.xrayToSingBridges.indices) {
            val bridge = state.xrayToSingBridges[i]
            inbounds.add(socksBridgeInbound("${Tags.BRIDGE_PREFIX}-${bridge.port}", bridge))
            // The desktop never fills its rule list here (:2656-2668), which leaves a bridge on the box's first
            // outbound; routing it into its tailing hop like the main config does is what the bridge is for.
            if (i < state.singIngressTags.size) {
                routeRules.add(jsonObjectOf("inbound" to "${Tags.BRIDGE_PREFIX}-${bridge.port}", "action" to "route", "outbound" to state.singIngressTags[i]))
            }
        }
        val xrayDnsStrategy = if (state.isXrayNeeded || xrayFullConfigs.isNotEmpty()) ctx.xrayOutboundDomainStrategy() else ""
        // A running tun owns the OS resolver, so the sidecar resolves against the probe box's dns-direct instead.
        val route = jsonObjectOf(
            "auto_detect_interface" to true,
            "default_domain_resolver" to directDomainResolver(ctx),
        )
        if (routeRules.isNotEmpty()) route["rules"] = routeRules
        state.coreConfig["route"] = route
        state.coreConfig["inbounds"] = inbounds

        return GeneratedConfig(
            coreConfig = state.coreConfig.toCompact(),
            tunnelDnsLabel = state.tunnelDnsLabel,
            xrayConfig = if (state.isXrayNeeded) state.xrayConfig.toCompact() else null,
            needXray = state.isXrayNeeded,
            xrayDnsStrategy = xrayDnsStrategy,
            xrayFullConfigs = xrayFullConfigs,
            outboundTags = outboundTags,
            tagToProfileId = tagToProfileId,
            fullConfigs = fullConfigs,
            skipped = skipped,
            tunIPv4Cidr = null,
            error = null,
            carrierPlans = state.carrierPlans.values.toList(),
        )
    }

    /** classifyTestCandidate (:2236-2259): the skip reason, or null when the candidate is built. */
    private fun classifyTestCandidate(outbound: Outbound): String? {
        if (outbound.isExtraCore()) return "Skipping extra-core conf"
        if (outbound.isXrayFullConfig()) return null
        if (outbound.type == "chain") {
            for (hopId in TypeAccess.chainHops(outbound)) {
                val hop = profiles.get(hopId) ?: continue
                if (hop.isExtraCore() || hop.isXrayFullConfig()) {
                    return "Skipping chain with terminal (extra-core or Xray full config) hop (cannot test)"
                }
                if (hop is AutoSelector) return "Skipping chain with an auto selector hop (test its members instead)"
            }
            return null
        }
        if (outbound.type == "tailscale") return "Skipping Tailscale conf"
        if (outbound.type == "autoselector") return "Skipping auto selector conf (test its members instead)"
        return null
    }

    // ------------------------------------------------------------------------------------------------ sections

    /** buildLogSection (:757-759). */
    private fun buildLogSection(state: BuildState) {
        state.coreConfig["log"] = jsonObjectOf("level" to settings.logLevel)
    }

    /** buildNTPSection (:761-771). */
    private fun buildNtpSection(state: BuildState) {
        if (!settings.ntpEnabled) return
        state.coreConfig["ntp"] = jsonObjectOf(
            "enabled" to true,
            "server" to settings.ntpServer,
            "server_port" to settings.ntpServerPort,
            "interval" to settings.ntpInterval,
            "detour" to if (settings.ntpOutbound == Tags.PROXY && !state.forTest) Tags.PROXY else Tags.DIRECT,
        )
    }

    /** buildCertificateSection (:773-776). */
    private fun buildCertificateSection(state: BuildState) {
        state.coreConfig["certificate"] = jsonObjectOf("store" to if (settings.useMozillaCerts) "mozilla" else "system")
    }

    /**
     * buildInboundSection (:1118-1210): dns-in, mixed-in, tun-in (tproxy-in in Root mode without an interface), then
     * the custom inbounds; bridges come later.
     */
    private fun buildInboundSection(state: BuildState) {
        if (state.forTest) return
        val inbounds = JsonArray()
        // Android apps share loopback across UIDs. VPN uses the core's native TUN,
        // so exposing a second proxy/DNS listener would bypass per-app VPN selection.
        // TPROXY without a tun needs the DNS one: on kernels without port rules root sends the queries there.
        if (!settings.vpnMode || settings.tproxyRoot) inbounds.add(dnsInbound())
        if ((settings.mixedInboundEnabled && !settings.vpnMode) || (settings.vpnMode && (settings.lanSharingEnabled || settings.appProxyEnabled))) {
            require(settings.mixedPort != settings.httpPort) { "SOCKS5 and HTTP ports must differ" }
            val mixed = jsonObjectOf(
                "tag" to Tags.MIXED_IN,
                "type" to "socks",
                "listen" to if (!settings.vpnMode) settings.mixedListen else if (settings.lanSharingEnabled) "0.0.0.0" else "127.0.0.1",
                "listen_port" to settings.mixedPort,
            )
            if (settings.mixedAuth || settings.vpnMode) {
                mixed["users"] = JsonArray.of(jsonObjectOf("username" to settings.mixedUsername, "password" to settings.mixedPassword))
            }
            inbounds.add(mixed)
            inbounds.add(mixed.copy().also { http ->
                http["tag"] = "http-in"
                http["type"] = "http"
                http["listen_port"] = settings.httpPort
                // Many devices' Wi-Fi proxy settings have no login field; only sharing may leave the HTTP proxy open.
                if (!settings.httpProxyAuth && settings.vpnMode && settings.lanSharingEnabled) http.remove("users")
            })
        }
        when {
            settings.tproxyRoot -> buildTproxyInbound(state)?.let { inbounds.add(it) }
            settings.vpnMode -> inbounds.add(buildTunInbound(state))
        }
        for (item in JsonInput.parseObject(settings.customInboundJson).array("inbounds")) inbounds.add(item)
        state.coreConfig["inbounds"] = inbounds
    }

    /** Not in Root mode: its uid rules pick the apps, and it also carries other apps' DNS and tethered devices. */
    private val appGuard: Boolean get() = settings.vpnMode && !settings.rootMode && settings.perAppEnabled

    private fun dnsInbound(): JsonObject =
        jsonObjectOf("tag" to Tags.DNS_IN, "type" to "direct", "listen" to "127.0.0.1", "listen_port" to settings.dnsInPort)

    /**
     * Root mode without an interface: the root helper TPROXYs the captured traffic into this listener, which takes the
     * tun's place in the rules. Its port is leased with the bridge ports, a free one each start.
     */
    private fun buildTproxyInbound(state: BuildState): JsonObject? {
        val port = state.ports.reserve(1, "::")[0].takeIf { it > 0 } ?: state.ports.reserve(1, "0.0.0.0")[0]
        if (port <= 0) {
            state.error = "No free port for the TPROXY inbound"
            return null
        }
        return jsonObjectOf("tag" to Tags.TPROXY_IN, "type" to ROOT_TPROXY_TYPE, "listen" to "::", "listen_port" to port)
    }

    /**
     * Root mode without an interface (TPROXY) has no tun inbound to carry what the root helper captures: the per-app
     * lists, IPv6, and the tun's route_exclude_address minus the tun's own subnets.
     */
    private fun rootTproxyCapture(state: BuildState): RootTproxyCapture {
        val packages = perAppList()
        return RootTproxyCapture(
            includePackages = if (settings.perAppBypass) emptyList() else packages,
            excludePackages = if (settings.perAppBypass) packages else emptyList(),
            bypass = routeExcludeAddresses(state, tunSubnets = false),
            ipv6 = settings.ipv6Enabled,
        )
    }

    /**
     * The tun inbound of :1141-1180 with the Android field set of design В§2.4: no interface_name / auto_redirect
     * (the platform opens the device), per-app package lists instead of uid rules, the opt-in system HTTP proxy handed
     * to the VpnService builder through `platform.http_proxy`, and an explicit 1.14 `dns_mode`. Auto omits `stack`, preserving sing-tun's
     * default, as on the desktop.
     */
    /**
     * A WireGuard/AmneziaWG profile's VPN interface takes the config's MTU when it is lower, as the WireGuard apps and
     * YPtun set it: apps then size packets and TCP segments for the tunnel. With 1500 on the interface and 1376 in a
     * Keenetic config, large UDP datagrams could not enter the tunnel and some sites stalled behind the router.
     */
    private fun clampTunToWireGuard(state: BuildState) {
        if (state.wireGuardMtu <= 0) return
        for (inbound in state.coreConfig.array("inbounds")) {
            val tun = inbound as? JsonObject ?: continue
            if (tun["type"] != "tun") continue
            val current = tun.int("mtu").takeIf { it > 0 } ?: continue
            if (state.wireGuardMtu < current) tun["mtu"] = state.wireGuardMtu
        }
    }

    private fun buildTunInbound(state: BuildState): JsonObject {
        val tun = JsonObject()
        tun["tag"] = Tags.TUN_IN
        tun["type"] = "tun"
        tun["auto_route"] = true
        // VPN + root: root runs the redirect for the platform.
        if (settings.vpnRedirect) tun["auto_redirect"] = true
        tun["mtu"] = if (settings.hiddenRootTun) ROOT_HIDDEN_TUN_MTU else settings.tunMtu
        if (settings.hiddenRootTun) {
            // The system stack answers TCP from the tun's own address, which the kernel only takes while it is assigned.
            tun["stack"] = "gvisor"
        } else if (settings.tunStack.isNotEmpty()) {
            require(settings.tunStack in setOf("system", "gvisor", "mixed")) { "Unknown TUN stack" }
            tun["stack"] = settings.tunStack
        }
        tun["strict_route"] = settings.tunStrictRoute
        state.tunIPv4Cidr = settings.tunIPv4Cidr
        val address = JsonArray.of(settings.tunIPv4Cidr)
        if (settings.ipv6Enabled) address.add(settings.tunIPv6Cidr)
        tun["address"] = address
        tun["route_exclude_address"] = JsonArray().also { array -> routeExcludeAddresses(state).forEach { array.add(it) } }
        // hijack (the 1.14 default, spelled out): OpenTun receives the tun's derived DNS address for the VPN builder
        // and connections to it are hijacked into the DNS module; "disabled" would leave apps on the LAN resolver,
        // which the bypassed private ranges keep outside the tun (fork docs/configuration/inbound/tun.md, dns_mode).
        tun["dns_mode"] = "hijack"
        val packages = perAppList()
        if (packages.isNotEmpty()) {
            tun[if (settings.perAppBypass) "exclude_package" else "include_package"] = JsonValues.stringArray(packages)
        }
        // ProxyInfo carries no credentials: apps would only get 407 from a mixed inbound with users.
        if (settings.mixedInboundEnabled && !settings.vpnMode && settings.httpProxyEnabled && !settings.mixedAuth) {
            val httpProxy = jsonObjectOf("enabled" to true, "server" to "127.0.0.1", "server_port" to settings.mixedPort)
            val bypass = JsonValues.stringArray(settings.httpProxyBypassDomains.map { it.trim() })
            if (bypass.isNotEmpty()) httpProxy["bypass_domain"] = bypass
            tun["platform"] = jsonObjectOf("http_proxy" to httpProxy)
        }
        return tun
    }

    /** The inbound of the platform's captured traffic: tun-in, or tproxy-in in Root mode without an interface. */
    private val captureInbound: String get() = if (settings.tproxyRoot) Tags.TPROXY_IN else Tags.TUN_IN

    /** The per-app packages, empty while the per-app mode is off. */
    private fun perAppList(): List<String> =
        if (settings.perAppEnabled) settings.perAppPackages.map { it.trim() }.filter { it.isNotEmpty() } else emptyList()

    /**
     * route_exclude_address (:1158-1178): loopback, broadcast and the bypassed private ranges while the bypass is on,
     * plus the direct ip_cidr values with enable_tun_routing. Never route_exclude_address_set: the Android tun ignores
     * address sets (D13). The desktop cuts the tun subnet out only on macOS; Android needs it too, since the tun DNS
     * address (tun address + 1) lies in 172.16.0.0/12 and an excluded one takes every query out of the tunnel (D13).
     */
    private fun routeExcludeAddresses(state: BuildState, tunSubnets: Boolean = true): List<String> {
        val pre = state.prerequisites
        var excluded: List<String> = ArrayList<String>().apply {
            if (settings.bypassLan) {
                add("127.0.0.0/8")
                add("255.255.255.255/32")
                addAll(pre.bypassedPrivateRanges)
            }
            // The kill switch lets nothing out around the tun, so direct IPs reach the direct outbound.
            if (settings.enableTunRouting && !settings.killSwitch && !state.remotePrivateNetworks) {
                // The route rule drops a bare IPv6's zone (Prefixable), so the exclusion must too; anything unparsable fails that rule anyway.
                // What does not fit stays in the tun, where the route rule sends it out directly all the same.
                val budget = Cidrs.RouteBudget(MAX_EXCLUDED_ROUTES)
                for (item in pre.directIpCidrs) {
                    var text = item.trim()
                    val zone = text.indexOf('%')
                    if (zone > 0 && text.substring(0, zone).contains(':') && !text.contains('/')) text = text.substring(0, zone)
                    val range = DnsServers.routeExcludePrefix(text)
                    if (range.isNotEmpty() && Cidrs.parse(range)?.let(budget::add) != false) add(range)
                }
            }
            if (state.sstpRemoteLan && settings.bypassLan) addAll(settings.localLanCidrs)
        }
        if (!tunSubnets) return excluded
        excluded = Cidrs.subtract(excluded, settings.tunIPv4Cidr)
        if (settings.ipv6Enabled) excluded = Cidrs.subtract(excluded, settings.tunIPv6Cidr)
        return excluded
    }

    /**
     * buildOutboundsSection (:1795-1911): the main chain (WARP in front of it with enable_warp) or the auto-selector
     * group, one chain per route outbound, then bridges and `direct`. [origin] names a deleted hop of the main and route chains.
     */
    private fun buildOutboundsSection(
        state: BuildState, chains: ChainBuilder, reads: ProfileProvider, profile: Outbound, profileId: Long,
        landingProxyId: Long, frontProxyId: Long, plan: AutoSelectorPlan?,
        selectorHop: Pair<Long, AutoSelector>?, origin: HopOrigin,
    ) {
        val warpWrap = settings.enableWarp
        if (profile is AutoSelector && plan != null) {
            val request = SelectorGroupRequest(if (warpWrap) Tags.WARP_BYPASS else Tags.PROXY, landsOnProxy = warpWrap)
            buildAutoSelectorGroup(state, chains, reads, profile, profileId, plan, request)
            if (state.failed) return
            if (warpWrap) {
                buildWarpInFrontOfSelector(state)
                if (state.failed) return
            }
        } else if (selectorHop != null && plan != null) {
            buildChainAroundSelector(
                state, chains, reads, profile, selectorHop.first, selectorHop.second, plan, landingProxyId, frontProxyId, warpWrap, origin,
            )
            if (state.failed) return
        } else {
            // Exit first: the landing proxy becomes "proxy", the stored chain list is reversed, the front proxy is dialed directly.
            val hopIds = ArrayList<Long>()
            if (landingProxyId > 0) hopIds.add(landingProxyId)
            if (profile.type == "chain") hopIds.addAll(TypeAccess.chainHops(profile).asReversed()) else hopIds.add(profileId)
            if (frontProxyId > 0) hopIds.add(frontProxyId)
            if (hopIds.isEmpty()) {
                state.error = "The chain has no hops"
                return
            }
            if (warpWrap) hopIds.add(0, WarpHop.PROFILE_ID)
            chains.buildOutboundChain(
                ChainRequest(hopIds, Tags.MAIN_CHAIN_PREFIX, includeProxy = true, warpWrap = warpWrap, origin = origin),
            )
            if (state.failed) return
        }

        var routeSuffix = 0
        for (group in state.prerequisites.routeOutboundGroups) {
            chains.buildOutboundChain(
                ChainRequest(group, Tags.ROUTE_CHAIN_PREFIX, link = group.size > 1, startSuffix = routeSuffix, origin = origin),
            )
            if (state.failed) return
            routeSuffix += group.size
        }

        // The Xray -> sing-box bridges of the main and the route chains alike, hence after every chain.
        val mismatch = state.bridgeIngressMismatch()
        if (mismatch.isNotEmpty()) {
            state.error = mismatch
            return
        }
        val inbounds = state.coreConfig.array("inbounds")
        for (i in state.xrayToSingBridges.indices) {
            inbounds.add(socksBridgeInbound(mainBridgeTag(state, i), state.xrayToSingBridges[i]))
        }
        state.coreConfig["inbounds"] = inbounds

        state.outbounds.add(jsonObjectOf("type" to "direct", "tag" to Tags.DIRECT))
        state.coreConfig["endpoints"] = state.endpoints
        state.coreConfig["outbounds"] = state.outbounds
    }

    /** SelectorGroupRequest (generate.cpp) without the traffic crediting, which the service derives from [AutoSelectorBuild]. */
    private class SelectorGroupRequest(
        val groupTag: String,
        /** Every member dials through this outbound; empty when they are dialed directly. */
        val upstreamTag: String = "",
        val upstreamResolvesViaDns: Boolean = false,
        /** Bytes land on WARP or the exit hops rather than on a member. */
        val landsOnProxy: Boolean = false,
    ) {
        /** Set when a member's outermost hop looks hostnames up via DNS rules. */
        var headsResolveViaDns = false
    }

    private fun mainBridgeTag(state: BuildState, index: Int): String {
        val ingress = state.singIngressTags[index]
        val tag = bridgeTagFor(ingress)
        // Several Xray members can cross into the same shared sing-box outbound.
        return if (state.singIngressTags.count { it == ingress } == 1) tag
        else "$tag-${state.xrayToSingBridges[index].port}"
    }

    /**
     * buildChainAroundSelector (generate.cpp): a chain with an auto-selector hop. The hops above the selector and the
     * group's front proxy are built once as `upstream-<n>`, which every member's chain detours into; the hops below it,
     * the group's landing proxy and WARP are the main chain, whose last hop detours into the group. The group is
     * `auto-selector`, or `proxy` / `warp-bypass` when nothing but WARP is below it.
     */
    private fun buildChainAroundSelector(
        state: BuildState, chains: ChainBuilder, reads: ProfileProvider, chain: Outbound, selectorId: Long,
        selector: AutoSelector, plan: AutoSelectorPlan, landingProxyId: Long, frontProxyId: Long, warpWrap: Boolean,
        origin: HopOrigin,
    ) {
        val list = TypeAccess.chainHops(chain)
        val at = list.indexOf(selectorId)
        val exitIds = ArrayList<Long>()
        if (warpWrap) exitIds.add(WarpHop.PROFILE_ID)
        if (landingProxyId > 0) exitIds.add(landingProxyId)
        for (i in list.size - 1 downTo at + 1) exitIds.add(list[i])
        val upstreamIds = ArrayList<Long>()
        for (i in at - 1 downTo 0) upstreamIds.add(list[i])
        if (frontProxyId > 0) upstreamIds.add(frontProxyId)

        for (id in exitIds + upstreamIds) {
            if (id == WarpHop.PROFILE_ID) continue
            val hop = reads.get(id)
            if (hop == null) {
                state.error = chains.missingHopError(id, origin)
                return
            }
            if (hop.type == "autoselector") {
                state.error = vtr(R.string.validation_chain_selector_twice)
                return
            }
            if (hop.isExtraCore() || TypeAccess.isCustomFullConfig(hop) || hop.isXrayFullConfig()) {
                state.error = vtr(R.string.validation_chain_selector_custom)
                return
            }
        }

        if (exitIds.any { reads.get(it) is app.rawline.mobile.bg.carrier.NativeCarrier }) {
            state.error = "A native transport must be the directly connected entry of a chain"
            return
        }

        var upstreamTag = ""
        var upstreamResolvesViaDns = false
        if (upstreamIds.isNotEmpty()) {
            upstreamTag = chains.buildOutboundChain(ChainRequest(upstreamIds, Tags.SELECTOR_UPSTREAM_PREFIX, origin = origin))
            if (state.failed) return
            upstreamResolvesViaDns = reads.get(upstreamIds.first())?.let(chains::resolvesHostnamesViaDnsRules) == true
        }

        val onlyWarp = exitIds == listOf(WarpHop.PROFILE_ID)
        val groupTag = when {
            exitIds.isEmpty() -> Tags.PROXY
            onlyWarp -> Tags.WARP_BYPASS
            else -> Tags.CHAIN_SELECTOR
        }
        val request = SelectorGroupRequest(groupTag, upstreamTag, upstreamResolvesViaDns, landsOnProxy = exitIds.isNotEmpty())
        buildAutoSelectorGroup(state, chains, reads, selector, selectorId, plan, request)
        if (state.failed || exitIds.isEmpty()) return
        if (onlyWarp) {
            buildWarpInFrontOfSelector(state)
            return
        }
        chains.buildOutboundChain(
            ChainRequest(
                exitIds, Tags.MAIN_CHAIN_PREFIX, includeProxy = true, warpWrap = warpWrap, origin = origin,
                tailDetour = groupTag, tailResolvesViaDns = request.headsResolveViaDns,
            ),
        )
    }

    /**
     * buildAutoSelectorGroup (:1622-1776): per member of the plan's build a chain `[landing?, member, front?]` with
     * the landing / front proxy of the member's own group ([AutoSelectorPlan.groupOf]) under `pool-<i>` (ingress
     * `pool-<i>-0`) with the bridge ports reserved in one batch, custom Xray full configs drained
     * into their own instances, then the core `auto-selector` outbound over the members with the warm health of
     * fresh results and the pin. It is `proxy`, or `warp-bypass` when WARP takes `proxy`.
     */
    private fun buildAutoSelectorGroup(
        state: BuildState, chains: ChainBuilder, reads: ProfileProvider, selector: AutoSelector, selectorId: Long,
        plan: AutoSelectorPlan, request: SelectorGroupRequest,
    ) {
        if (!plan.ok) {
            state.error = plan.error
            return
        }
        val groupTag = request.groupTag
        val viaUpstream = request.upstreamTag.isNotEmpty()

        class PlannedMember(val member: SelectorMember, val hopIds: List<Long>, val bridges: MemberBridges, val origin: HopOrigin, val runningTag: String = "")

        // One member the core rejects fails the whole group's start, so drop it instead.
        val existingCarrierIds = state.carrierPlans.keys.toSet()
        val rejected = rejectedMembers(chains, reads, plan.build)
        val plannedMembers = ArrayList<PlannedMember>()
        val qwdttSessions = mutableMapOf<List<String>, Long>()
        var bridgeCount = 0
        for (id in plan.build.sortedBy { it != selector.pinnedID }) {
            if (id in rejected) continue
            val member = plan.member(id) ?: continue
            // each member goes through the landing / front proxy of its own group
            val memberGroup = plan.groupOf(id) ?: continue
            if (reads.get(id) == null) continue
            val hopIds = ArrayList<Long>()
            if (memberGroup.landingProxyId > 0) hopIds.add(memberGroup.landingProxyId)
            hopIds.add(id)
            if (memberGroup.frontProxyId > 0) hopIds.add(memberGroup.frontProxyId)
            // The WARP that carries everything cannot also be a member behind itself.
            if (chosenWarp != null && hopIds.any { it == settings.warpProfile || WarpHop.sameIdentity(reads.get(it), reads.get(settings.warpProfile)) }) continue
            // A rule already runs this WireGuard or MASQUE server, and one identity cannot run twice: the group takes that path.
            val runningTag = if (reads.get(hopIds.first())?.type in listOf("wireguard", "masque")) routeTagEndingIn(state, reads, hopIds.first()) else ""
            if (runningTag.isNotEmpty()) {
                // Members with one WARP key share that path, and a group lists a path once.
                if (!viaUpstream && plannedMembers.none { it.runningTag == runningTag }) plannedMembers.add(PlannedMember(member, hopIds, MemberBridges(false, false, false), HopOrigin(selector, emptyList()), runningTag))
                continue
            }
            if (viaUpstream && (!chains.fitsBeforeUpstream(hopIds) ||
                    hopIds.any { reads.get(it) is app.rawline.mobile.bg.carrier.NativeCarrier })) continue
            if (reads.get(hopIds.first())?.let(chains::resolvesHostnamesViaDnsRules) == true) request.headsResolveViaDns = true
            // Separate profiles with the same qWDTT device and peer cannot run together.
            val sessions = hopIds.mapNotNull { hop ->
                val profile = reads.get(hop) as? app.rawline.mobile.outbound.types.Qwdtt
                profile?.takeIf { it.carrierKind == app.rawline.mobile.bg.carrier.CarrierKind.QWDTT }
                    ?.probeSessionKey()?.drop(1)?.let { it to hop }
            }.distinct()
            if (sessions.map { it.first }.toSet().size != sessions.size ||
                sessions.any { (key, hop) -> qwdttSessions[key]?.let { it != hop } == true }) continue
            qwdttSessions.putAll(sessions)
            val bridges = chains.bridgesFor(hopIds, viaUpstream)
            bridgeCount += bridges.count
            val origin = HopOrigin(selector, listOf(ChainGroup(memberGroup.name, memberGroup.landingProxyId, memberGroup.frontProxyId)))
            plannedMembers.add(PlannedMember(member, hopIds, bridges, origin))
        }
        // Preliminary validation may have prepared bridges for candidates that will never be emitted.
        state.carrierPlans.keys.retainAll(existingCarrierIds + plannedMembers.flatMap { it.hopIds })
        // One batch for every member: reserving per member can deal the same port twice.
        val bridgePorts = state.ports.reserve(bridgeCount)
        var portIdx = 0

        val builtAt = clock()
        val warm = JsonArray()
        var pinnedTag = ""
        val memberTags = JsonArray()
        val tierTags = List(if (selector.prioritized()) selector.tiers.size else 0) { JsonArray() }
        val members = LinkedHashMap<String, Long>()
        for ((idx, planned) in plannedMembers.withIndex()) {
            val bridges = planned.bridges
            val tag = if (planned.runningTag.isNotEmpty()) planned.runningTag else chains.buildOutboundChain(
                ChainRequest(
                    planned.hopIds,
                    hopTag(Tags.POOL_CHAIN_PREFIX, idx),
                    singToXrayPort = if (bridges.singToXray) bridgePorts[portIdx++] else -1,
                    xrayToSingPort = if (bridges.xrayToSing) bridgePorts[portIdx++] else -1,
                    xrayFullConfigPort = if (bridges.xrayFullConfig) bridgePorts[portIdx++] else -1,
                    origin = planned.origin,
                    tailDetour = request.upstreamTag,
                    tailResolvesViaDns = request.upstreamResolvesViaDns,
                    selectorMember = true,
                ),
            )
            if (state.failed) return
            // buildOutboundChain has one Xray config slot; drain it per member.
            if (bridges.xrayFullConfig) {
                if (state.xrayConfig.isEmpty()) {
                    state.error = "Custom Xray full config member produced no Xray config"
                    return
                }
                state.xrayFullConfigs.add(state.xrayConfig.toCompact())
                state.xrayConfig = JsonObject()
                state.isXrayNeeded = false
            }
            val member = planned.member
            memberTags.add(tag)
            // Members matching no tier stay unlisted: the core ranks them after the last tier.
            plan.tierOf[member.id]?.let { tier -> tierTags.getOrNull(tier)?.add(tag) }
            members[tag] = member.id
            if (member.id == selector.pinnedID) pinnedTag = tag
            if (!viaUpstream && member.latency != 0 && member.latencyAt > 0 && selector.resultValidityMins > 0) {
                val age = builtAt - member.latencyAt
                if (age >= 0 && age <= selector.resultValidityMins.toLong() * 60) {
                    // rtt 0 is how the core reads "known bad" rather than "never measured".
                    warm.add(jsonObjectOf("tag" to tag, "rtt" to (if (member.latency > 0) member.latency else 0), "age" to age))
                }
            }
        }
        if (memberTags.isEmpty()) {
            state.error = "Auto selector produced no usable members"
            return
        }
        // DNS through the group goes through whichever member it picks: one TCP-only bridge among them (CSQTT, MRTT,
        // a DNS tunnel...) makes the group's resolvers stream-based, or names stop resolving on that member.
        if (memberTags.strings().any { it in state.tcpOnlyTags }) {
            state.tcpOnlyTags.add(groupTag)
            if (groupTag == Tags.PROXY) state.proxyTcpOnly = true
        }

        val group = jsonObjectOf(
            "type" to "auto-selector",
            "tag" to groupTag,
            "outbounds" to memberTags,
            "url" to selector.testURL.ifEmpty { settings.testUrl },
            "interval" to "${selector.intervalSec}s",
            "bench_interval" to "${selector.benchIntervalSec}s",
            "watch_interval" to "${selector.watchIntervalSec}s",
            "active_size" to selector.activeSize,
            "sampling" to selector.sampling,
            "tolerance" to if (!selector.prioritized() && !selector.balance) 0 else selector.toleranceMs,
            "expected" to selector.expected,
            "dial_retries" to selector.dialRetries,
            "interrupt_exist_connections" to selector.interruptOnSwitch,
        )
        if (selector.prioritized()) {
            group["strategy"] = "priority"
            group["tiers"] = JsonArray().also { array -> tierTags.forEach(array::add) }
            group["failback_checks"] = selector.failbackChecks
            group["failback_delay"] = "${selector.failbackDelaySec}s"
            if (selector.failbackInterrupt) group["failback_interrupt"] = true
        }
        if (selector.stallCheck) group["stall_check"] = true
        if (selector.passive) {
            group["passive"] = jsonObjectOf("enabled" to true, "site_memory" to "${selector.siteMemoryMins}m")
        }
        if (warm.isNotEmpty()) group["warm"] = warm
        if (pinnedTag.isNotEmpty()) group["pinned"] = pinnedTag
        if (selector.maxRTTms > 0) group["max_rtt"] = "${selector.maxRTTms}ms"
        // Never the latency test URL: that one is fetched through the proxy and is routinely blocked directly.
        val connectivityUrl = selector.connectivityURL.ifEmpty { settings.directTestUrl }
        if (connectivityUrl.isNotEmpty()) group["connectivity_url"] = connectivityUrl
        if (selector.balance) {
            group["balance"] = true
            group["balance_mode"] = selector.balanceMode
            group["balance_interval"] = "${selector.balanceIntervalSec}s"
        }
        state.outbounds.add(group)
        state.autoSelector = AutoSelectorBuild(
            groupTag = groupTag,
            selectorId = selectorId,
            members = members,
            rejected = rejected,
            intervalSec = selector.intervalSec,
            warp = request.landsOnProxy,
            upstream = viaUpstream,
        )
    }

    /**
     * invalidProfileIDs (:1602-1620) over the plan's build: every member must pass the structural check of a test
     * candidate (hop scan, Build / BuildXray), and then the core check of [RoutingInput.memberCheck] when one is set.
     */
    private fun rejectedMembers(chains: ChainBuilder, reads: ProfileProvider, ids: List<Long>): Map<Long, String> {
        val rejected = LinkedHashMap<Long, String>()
        val valid = ArrayList<Pair<Long, Outbound>>()
        // A bad global fragment setting is not the member's fault; the desktop's IsValid passes it and the start names it.
        val fragmentError = OutboundChecks.fragmentSettingsError(buildContext)
        for (id in ids) {
            val outbound = reads.get(id) ?: continue
            val error = chains.candidateError(listOf(id))
            if (error.isNotEmpty() && error != fragmentError) rejected[id] = error
            // A native transport (qWDTT, CSQTT...) is reached through its loopback bridge, which candidateError just
            // checked; on its own it builds no core outbound, so the core check would always turn it away.
            else if (outbound !is app.rawline.mobile.bg.carrier.NativeCarrier) valid.add(id to outbound)
        }
        val check = routing.memberCheck ?: return rejected
        if (valid.isNotEmpty()) rejected.putAll(check.rejected(valid, buildContext))
        return rejected
    }

    /** buildWarpInFrontOfSelector (:1779-1792): the group holds warp-bypass, so WARP is `proxy` dialing through it. */
    private fun buildWarpInFrontOfSelector(state: BuildState) {
        val warp = warpHop()
        val error = WarpHop.adaptToTransport(warp, state.carrierPlans.values.any { it.tcpOnly })
        if (error.isNotEmpty()) { state.error = error; return }
        val result = warp.buildChecked(buildContext)
        if (!result.ok) {
            state.error += result.error
            return
        }
        val obj = result.json
        obj["tag"] = Tags.PROXY
        obj["detour"] = Tags.WARP_BYPASS
        if (warp.isEndpoint()) state.endpoints.add(obj) else state.outbounds.add(obj)
    }

    /**
     * buildDNSSection (:873-1114) without the Tailscale, tunnel DNS, extra-core and DNS-server hijack rules. The DNS
     * values in [settings] are RouteDns::Current's; a routing profile with its own DNS also overrides the DNS object.
     */
    private fun buildDnsSection(state: BuildState, useDnsObj: Boolean) {
        if (!buildContext.routeOwnsDns && buildContext.useDnsObject && useDnsObj) {
            val dns = JsonInput.parseObject(settings.dnsObject)
            if (settings.deferRuleSets && dns.isArray("rules")) {
                // As in appendDnsRoutingRules; a whole rule goes, since dropping only its rule_set would widen it.
                val rules = JsonArray()
                dns.array("rules").filterNot(::referencesRuleSet).forEach { rules.add(it) }
                dns["rules"] = rules
            }
            state.coreConfig["dns"] = dns
            return
        }
        val servers = JsonArray()
        val rules = JsonArray()
        // Merged in front of `rules` at the end.
        val headRules = JsonArray()
        // The emitted remote resolver, cloned per route chain for the app rules below; null in a test box.
        var remoteBase: JsonObject? = null
        val dnsMembers = LinkedHashMap<String, List<String>>()
        val remoteBases = ArrayList<JsonObject>()
        fun addresses(text: String) = DnsServers.splitAddresses(text).ifEmpty { listOf(text) }
        fun roleTags(tag: String, count: Int) = (0 until count).map { if (it == 0) tag else hopTag(tag, it) }
        // A TCP-only bridge, alone or as a hop of the chain, cannot carry a udp, h3 or quic resolver (DnsServers.streamOnly).
        fun tcpOnlyDns(server: JsonObject, detour: String = Tags.PROXY): JsonObject {
            val tcpOnly = detour in state.tcpOnlyTags || (detour == Tags.PROXY && state.proxyTcpOnly)
            if (!tcpOnly) return server
            return DnsServers.streamOnly(server) ?: server.also {
                if (state.error.isEmpty()) state.error = "DNS quic://${server.string("server")} не проходит через транспорт, который передаёт только TCP. " +
                    "Укажите адрес tls:// или https:// того же DNS-сервера."
            }
        }

        if (!state.forTest) {
            // The authenticated SSTP bridge resolves this alias using only negotiated VPN resolvers.
            // A WireGuard exit resolves through its own DNS line, as the official clients do.
            val remoteAddresses = when {
                state.sstpDnsTag.isNotEmpty() -> listOf("tcp://127.0.0.53")
                state.wireGuardDns.isNotEmpty() -> addresses(state.wireGuardDns)
                else -> addresses(settings.remoteDns)
            }
            val tags = roleTags(Tags.DNS_REMOTE, remoteAddresses.size)
            dnsMembers[Tags.DNS_REMOTE] = tags
            for ((index, address) in remoteAddresses.withIndex()) {
                var remoteDnsObj = DnsServers.buildDnsObj(address)
                // Xray resolves through this server's transport and cannot carry udp or quic (:882-885).
                if (state.proxyUsesXray) remoteDnsObj = DnsServers.forXray(remoteDnsObj)
                remoteDnsObj = tcpOnlyDns(remoteDnsObj)
                if (index == 0) {
                    state.tunnelDnsLabel = when {
                        state.sstpDnsTag.isNotEmpty() -> "tcp/sstp"
                        state.wireGuardDns.isNotEmpty() && !state.proxyUsesXray -> "udp/wireguard"
                        // The log names what runs: a udp server the transport carries over TCP is not "udp" there.
                        else -> app.rawline.mobile.bg.proto.DnsDiagnostics.describe("${remoteDnsObj.string("type")}://${remoteDnsObj.string("server")}")
                            .takeIf { remoteDnsObj.string("type") != DnsServers.buildDnsObj(address).string("type") }
                    }
                }
                remoteDnsObj["tag"] = tags[index]
                remoteDnsObj["domain_resolver"] = Tags.DNS_LOCAL
                remoteDnsObj["detour"] = state.sstpDnsTag.ifEmpty { Tags.PROXY }
                servers.add(remoteDnsObj)
                remoteBases.add(remoteDnsObj)
                if (remoteBase == null) remoteBase = remoteDnsObj
            }
        }

        val directAddresses = addresses(settings.directDns)
        val directTags = roleTags(Tags.DNS_DIRECT, directAddresses.size)
        dnsMembers[Tags.DNS_DIRECT] = directTags
        for ((index, address) in directAddresses.withIndex()) {
            val directDnsObj = DnsServers.buildDnsObj(address, state.forTest)
            directDnsObj["tag"] = directTags[index]
            directDnsObj["domain_resolver"] = Tags.DNS_LOCAL
            servers.add(directDnsObj)
        }

        appFamilyGuard(state)?.let { headRules.add(it) }

        if (!state.forTest && settings.dnsPredefinedEnable) {
            val predefined = PredefinedDns.parse(settings.dnsPredefinedRules) ?: emptyList()
            for (entry in predefined) {
                emitPredefinedFamily(headRules, entry.domain, entry.v4, "A")
                emitPredefinedFamily(headRules, entry.domain, entry.v6, "AAAA")
            }
        }

        if (!state.forTest && settings.dnsUseHosts) {
            servers.add(jsonObjectOf("tag" to Tags.DNS_HOSTS, "type" to "hosts"))
            // The transport NXDOMAINs whatever it cannot answer, hence the preferred_by gate and query_type limit.
            headRules.add(
                jsonObjectOf(
                    "preferred_by" to JsonArray.of(Tags.DNS_HOSTS),
                    "query_type" to JsonArray.of("A", "AAAA"),
                    "action" to "route",
                    "server" to Tags.DNS_HOSTS,
                    "disable_cache" to true,
                ),
            )
        }

        if (!state.forTest && state.echQueryNames.isNotEmpty()) {
            headRules.add(
                jsonObjectOf(
                    "domain" to JsonValues.stringArray(state.echQueryNames),
                    "query_type" to JsonArray.of("HTTPS"),
                    "action" to "route",
                    "server" to Tags.DNS_DIRECT,
                ),
            )
        }

        if (!state.forTest && state.dnsTunnelDomains.isNotEmpty()) {
            headRules.add(
                jsonObjectOf(
                    "domain_suffix" to JsonValues.stringArray(state.dnsTunnelDomains),
                    "action" to "route",
                    "server" to Tags.DNS_DIRECT,
                ),
            )
        }

        var remoteDnsTag = Tags.DNS_REMOTE
        if (!state.forTest) for ((endpoint, type) in state.vpnDnsEndpoints) {
            val tag = "dns-vpn-$endpoint"
            val server = jsonObjectOf("tag" to tag, "type" to type, "endpoint" to endpoint)
            if (endpoint == state.vpnStrictDnsTag) {
                server["accept_default_resolvers"] = true
                server["accept_search_domain"] = true
                remoteDnsTag = tag
            }
            servers.add(server)
            headRules.add(jsonObjectOf("preferred_by" to JsonArray.of(tag), "action" to "route", "server" to tag))
        }

        if (settings.fakeIp) {
            val fakeServer = jsonObjectOf("tag" to Tags.DNS_FAKE, "type" to "fakeip", "inet4_range" to "198.18.0.0/15")
            // No inet6_range makes the transport answer AAAA empty itself; the rule stays on both types.
            // Not fc00::/18: the Tun's fc00::/7 private-range bypass would route fake addresses outside it.
            if (!settings.fakeIpDisableIpv6) fakeServer["inet6_range"] = "2001:db8::/32"
            servers.add(fakeServer)
            rules.add(jsonObjectOf("query_type" to JsonArray.of("A", "AAAA"), "action" to "route", "server" to Tags.DNS_FAKE))
        }

        // Below the fakeip rule, which keeps answering A / AAAA for these sites as on the desktop (R6 В§3.5).
        val pre = state.prerequisites
        // The user's DNS rules first: a site named there resolves through its server whatever the profile's lists say.
        if (!state.forTest) for ((index, entry) in pre.userDns.withIndex()) {
            val (rule, selectors) = entry
            val tag = hopTag(Tags.DNS_USER_PREFIX, index)
            var server = DnsServers.buildDnsObj(rule.server)
            val type = server.string("type")
            val viaProxy = !rule.direct && type !in listOf("local", "dhcp")
            // Through Xray a resolver cannot use udp or quic, as for dns-remote.
            if (viaProxy && state.proxyUsesXray) server = DnsServers.forXray(server)
            if (viaProxy && state.sstpDnsTag.isEmpty()) server = tcpOnlyDns(server)
            server["tag"] = tag
            if (type != "local" && type != "dhcp") server["domain_resolver"] = Tags.DNS_LOCAL
            if (viaProxy) server["detour"] = state.sstpDnsTag.ifEmpty { Tags.PROXY }
            servers.add(server)
            appendDnsRoutingRules(rules, selectors, tag, if (rule.direct) buildContext.directDnsDisableIpv6 else settings.remoteDnsDisableIpv6)
        }
        // App rules resolve through the chain their connections take (collectPerAppDns): a connection's own
        // resolver query skips the fakeip rule anyway (dns/router.go:309), so sitting behind it routes the real
        // answer per chain while the apps keep answering fakeip exactly as before. Ahead of the site lists, so
        // the exit an app was routed to wins the way its route rule wins.
        if (!state.forTest) for (entry in pre.perAppDns) {
            if (entry.chainTag != null) {
                if (remoteBase == null) continue // no remote resolver to clone (custom dns object)
                if (servers.none { (it as? JsonObject)?.string("tag") == entry.serverTag }) {
                    val tags = roleTags(entry.serverTag, remoteBases.size)
                    dnsMembers[entry.serverTag] = tags
                    for ((index, resolver) in remoteBases.withIndex()) {
                        // The application's own chain may carry TCP only where the main one does not.
                        val clone = tcpOnlyDns(resolver.copy(), entry.chainTag)
                        clone["tag"] = tags[index]
                        clone["detour"] = entry.chainTag
                        servers.add(clone)
                    }
                }
            }
            val rule = JsonObject()
            rule["package_name"] = JsonValues.stringArray(entry.packages)
            if (entry.networkTypes.isNotEmpty()) rule["network_type"] = JsonValues.stringArray(entry.networkTypes)
            rule["action"] = "route"
            rule["server"] = entry.serverTag
            rules.add(rule)
        }
        // Ahead of the site lists, so on its network a rule's DNS server wins the way its route does.
        for ((server, conditions, selectors) in pre.conditionalDns) {
            if (state.forTest && server == Tags.DNS_REMOTE) continue
            val disableIPv6 = if (server == Tags.DNS_DIRECT) buildContext.directDnsDisableIpv6 else settings.remoteDnsDisableIpv6
            appendDnsRoutingRules(rules, selectors, if (server == Tags.DNS_REMOTE) remoteDnsTag else server, disableIPv6, conditions)
        }
        if (pre.needDirectDnsRules) appendDnsRoutingRules(rules, pre.directDns, Tags.DNS_DIRECT, buildContext.directDnsDisableIpv6)

        // A test box builds no dns-remote server at all, so its fall-through goes out direct.
        val useDirectFinalDns = state.forTest || settings.dnsFinalOut == Tags.DIRECT
        if (!state.forTest && pre.needProxyDnsRules && useDirectFinalDns) {
            appendDnsRoutingRules(rules, pre.proxyDns, remoteDnsTag, settings.remoteDnsDisableIpv6)
        }
        appendDnsRoute(
            rules, JsonObject(),
            if (useDirectFinalDns) Tags.DNS_DIRECT else remoteDnsTag,
            if (useDirectFinalDns) buildContext.directDnsDisableIpv6 else settings.remoteDnsDisableIpv6,
        )

        val dnsLocalObj = DnsServers.buildDnsObj(settings.underlyingDns.ifEmpty { "local" }, state.forTest)
        dnsLocalObj["tag"] = Tags.DNS_LOCAL
        servers.add(dnsLocalObj)

        // Each resolver's rule is prepended to the head rules in turn (:1150-1165), so the last one leads.
        val echRules = ArrayList<JsonObject>()
        var echDnsIdx = 0
        for ((name, resolver) in state.echResolvers) {
            val tag = hopTag(Tags.DNS_ECH_PREFIX, echDnsIdx++)
            val echDnsObj = DnsServers.buildDnsObj(resolver, state.forTest)
            echDnsObj["tag"] = tag
            echDnsObj["domain_resolver"] = Tags.DNS_LOCAL
            servers.add(echDnsObj)
            echRules.add(0, jsonObjectOf("domain" to JsonArray.of(name), "query_type" to JsonArray.of("HTTPS"), "action" to "route", "server" to tag))
        }

        // A router that routes by domain (Keenetic) must resolve the name itself, so a public resolver on the same
        // DNS line may not outrun it.
        val ordered = if (state.wireGuardDns.isNotEmpty() && state.sstpDnsTag.isEmpty()) setOf(Tags.DNS_REMOTE) else emptySet()
        val allRules = JsonArray()
        // A Tun without IPv6 cannot carry it: empty AAAA answers send browsers straight to IPv4.
        if (!state.forTest && settings.vpnMode && !settings.ipv6Enabled)
            allRules.add(jsonObjectOf("query_type" to JsonArray.of("AAAA"), "action" to "predefined"))
        for (rule in echRules) allRules.add(rule)
        for (rule in headRules) allRules.add(rule)
        for (rule in rules) allRules.add(rule)
        val dns = jsonObjectOf("servers" to servers, "rules" to expandDnsRaces(allRules, dnsMembers, ordered), "cache_capacity" to settings.dnsCacheCapacity)
        if (settings.dnsDisableCache) dns["disable_cache"] = true
        if (settings.dnsDisableExpire) dns["disable_expire"] = true
        if (settings.dnsReverseMapping) dns["reverse_mapping"] = true
        val queryTimeout = validDuration(settings.dnsQueryTimeout)
        if (queryTimeout.isNotEmpty()) dns["timeout"] = queryTimeout
        // The core refuses the config outright when optimistic meets either cache switch.
        if (state.wireGuardDns.isEmpty() && settings.dnsOptimistic && !settings.dnsDisableCache && !settings.dnsDisableExpire) {
            val optimisticTimeout = validDuration(settings.dnsOptimisticTimeout)
            dns["optimistic"] = if (optimisticTimeout.isEmpty()) true
            else jsonObjectOf("enabled" to true, "timeout" to optimisticTimeout)
        }
        state.coreConfig["dns"] = dns
    }

    /**
     * #90, Android-only: without FakeIP apps resolve names themselves, so the route's `resolve` action only ever sees
     * IP literals and an "only" resolve strategy did nothing. This answers the other family empty for the queries
     * apps send instead. It is no rule `strategy`: that needs the legacy DNS mode, which the query_type rules here
     * rule out (dns/router.go resolveLegacyDNSMode). Proxy-server and direct-domain lookups name their server
     * (domain_resolver) and never walk the rules, so only the app-facing inbounds are affected. ipv6_only is left out
     * while the tun has no IPv6 address: Android then keeps VPN apps off IPv6, and A-less answers would cut them off.
     */
    private fun appFamilyGuard(state: BuildState): JsonObject? {
        if (state.forTest || settings.fakeIp) return null
        val dropped = when (settings.resolveDomainStrategy) {
            "ipv4_only" -> "AAAA"
            "ipv6_only" -> if (settings.vpnMode && !settings.ipv6Enabled) return null else "A"
            else -> return null
        }
        return jsonObjectOf(
            "inbound" to JsonArray.of(Tags.DNS_IN, Tags.MIXED_IN, captureInbound),
            "query_type" to JsonArray.of(dropped),
            "action" to "predefined",
        )
    }

    // The desktop never stores a malformed duration (dialog_manage_routes.cpp:230-237) and the core rejects one.
    private fun validDuration(text: String): String = text.trim().takeIf { isValidDuration(it) } ?: ""

    /**
     * appendDnsRoutingRules (:386-399): one rule-set rule and one inline rule that always carries all four keys, both
     * narrowed by the route rule's network [conditions] if it has any.
     */
    private fun appendDnsRoutingRules(
        rules: JsonArray, selectors: DomainSelectors, server: String, disableIPv6: Boolean, conditions: JsonObject = JsonObject(),
    ) {
        // A DNS rule pins the DNS mode a set's metadata implies at start (dns/router.go:229-276): the download of a
        // set that started empty could flip it and be refused before it is cached (rule_set_remote.go:214), so
        // every later start would fail on it again.
        if (selectors.ruleSets.isNotEmpty() && !settings.deferRuleSets) {
            appendDnsRoute(rules, conditions.copy().merge(jsonObjectOf("rule_set" to selectors.ruleSets)), server, disableIPv6)
        }
        if (selectors.hasInlineConditions()) {
            appendDnsRoute(
                rules,
                conditions.copy().merge(
                    jsonObjectOf(
                        "domain" to selectors.domains,
                        "domain_suffix" to selectors.suffixes,
                        "domain_keyword" to selectors.keywords,
                        "domain_regex" to selectors.regexes,
                    )
                ),
                server, disableIPv6,
            )
        }
    }

    /** A DNS rule, or a logical one's sub-rule, that matches a rule-set. */
    private fun referencesRuleSet(rule: Any): Boolean =
        rule is JsonObject && (rule.contains("rule_set") || rule.array("rules").any(::referencesRuleSet))

    // "*." is rewritten to the queried name by the core; a family without an address is refused rather than passed
    // through, else the other family defeats the override (:936-957).
    private fun emitPredefinedFamily(rules: JsonArray, domain: String, addresses: List<String>, type: String) {
        if (addresses.isEmpty()) {
            rules.add(jsonObjectOf("domain" to domain, "action" to "predefined", "query_type" to type, "rcode" to "NXDOMAIN"))
            return
        }
        val answers = JsonArray()
        for (address in addresses) answers.add("*. IN $type $address")
        rules.add(jsonObjectOf("domain" to domain, "action" to "predefined", "query_type" to type, "rcode" to "NOERROR", "answer" to answers))
    }

    // The pinned core starts evaluated queries before waiting on the following response race.
    // The servers of a role in [ordered] are a preference, not equals: the next one answers only when the one before it is silent.
    internal fun expandDnsRaces(rules: JsonArray, members: Map<String, List<String>>, ordered: Set<String> = emptySet()): JsonArray {
        val result = JsonArray()
        var groups = 0
        for (item in rules) {
            val rule = item as? JsonObject
            val servers = rule?.let { members[it.string("server")] }.orEmpty()
            if (rule == null || rule.string("action") != "route" || servers.size < 2) {
                result.add(item)
                continue
            }
            val prefix = "race${groups++}-"
            val inOrder = rule.string("server") in ordered
            for ((index, server) in servers.withIndex()) {
                val evaluate = rule.copy()
                evaluate["action"] = "evaluate"
                evaluate["server"] = server
                evaluate["tag"] = "$prefix$index"
                if (inOrder && index < servers.lastIndex) evaluate["timeout"] = "2s"
                result.add(evaluate)
            }
            // Without `race` a rule waits for its own response, so the order of the servers holds.
            if (inOrder) {
                for (index in servers.indices) for (rcode in listOf("NOERROR", "NXDOMAIN")) {
                    result.add(jsonObjectOf("match_response" to "$prefix$index", "response_rcode" to rcode, "action" to "respond"))
                }
            } else for (rcode in listOf("NOERROR", "NXDOMAIN")) for (index in servers.indices) {
                result.add(jsonObjectOf("match_response" to "$prefix$index", "response_rcode" to rcode,
                    "action" to "respond", "race" to true))
            }
            val failure = rule.copy()
            failure.remove("server")
            failure["action"] = "predefined"
            failure["rcode"] = "SERVFAIL"
            result.add(failure)
        }
        return result
    }

    // appendDnsRoute (:370-383): the AAAA guard answers empty instead of falling through to another server.
    private fun appendDnsRoute(rules: JsonArray, conditions: JsonObject, server: String, disableIPv6: Boolean) {
        if (disableIPv6) {
            val guard = conditions.copy()
            guard["query_type"] = JsonArray.of("AAAA")
            guard["action"] = "predefined"
            rules.add(guard)
        }
        val route = conditions.copy()
        route["action"] = "route"
        route["server"] = server
        rules.add(route)
    }

    /** buildRouteSection (:1957-2146) for a structured route profile. */
    private fun buildRouteSection(state: BuildState, route: RouteProfile, storedIndexes: List<Int>) {
        val profileRules = getRouteRules(state, route, storedIndexes)
        if (state.failed) return
        val mismatch = state.bridgeIngressMismatch()
        if (mismatch.isNotEmpty()) {
            state.error = mismatch
            return
        }
        val rules = JsonArray()
        fun append(rule: JsonObject, origin: RouteRuleOriginKind) {
            rules.add(rule)
            state.routeRuleOrigins[rule] = RouteRuleOrigin(origin)
        }
        // Bridge rules come first: what Xray hands back must reach its tailing hop before any other rule sees it.
        for (i in state.xrayToSingBridges.indices) {
            append(jsonObjectOf("inbound" to mainBridgeTag(state, i), "action" to "route", "outbound" to state.singIngressTags[i]), RouteRuleOriginKind.XRAY_BRIDGE)
        }
        // SO_BINDTODEVICE can inject ownerless traffic from the tunnel's own address. Basic protection leaves
        // UDP/ICMP and forwarded client addresses alone; strict protection also checks these ownerless flows.
        if (settings.blockUnownedTun && settings.vpnMode && !settings.rootMode && !state.forTest) {
            val traffic = jsonObjectOf("inbound" to JsonArray.of(Tags.TUN_IN))
            if (!settings.blockUnownedTunStrict) {
                traffic["network"] = "tcp"
                traffic["source_ip_cidr"] = JsonArray.of(
                    settings.tunIPv4Cidr.substringBefore('/') + "/32", settings.tunIPv6Cidr.substringBefore('/') + "/128")
            }
            append(jsonObjectOf(
                "type" to "logical", "mode" to "and", "action" to "reject",
                "rules" to JsonArray.of(
                    traffic,
                    jsonObjectOf("package_name_regex" to JsonArray.of(".*"), "invert" to true),
                    jsonObjectOf("user_id" to JsonArray.of(0, 1000, 1001, 1002, 1010, 1016, 1020, 1021, 1036, 1051, 1052, 1073, 1076, 2000, 9999), "invert" to true),
                ),
            ), RouteRuleOriginKind.TUN_GUARD)
        }
        append(jsonObjectOf("action" to "sniff").also { if (!settings.sniffRouteOnly) it["override_destination"] = true }, RouteRuleOriginKind.SNIFF)
        if (settings.resolveDomainStrategy.isNotEmpty()) {
            append(jsonObjectOf("inbound" to JsonArray.of(Tags.MIXED_IN, "http-in", captureInbound), "action" to "resolve", "strategy" to settings.resolveDomainStrategy), RouteRuleOriginKind.RESOLVE)
        }
        append(jsonObjectOf("protocol" to "dns", "action" to "hijack-dns"), RouteRuleOriginKind.DNS_HIJACK)
        if (!state.forTest) append(jsonObjectOf("inbound" to Tags.DNS_IN, "action" to "reject"), RouteRuleOriginKind.DNS_INBOUND_REJECT)
        val quicGuardFrom = rules.size
        for (rule in profileRules) rules.add(rule)
        if (state.remotePrivateNetworks) {
            // Server-advertised include/exclude routes are matched dynamically by the endpoint.
            // Only use the primary egress: auxiliary route endpoints and inner hops must not bypass a chain.
            val primaryVpn = state.endpoints.filterIsInstance<JsonObject>().firstOrNull {
                it.string("tag") == Tags.PROXY && it.string("type") in listOf("openconnect", "openvpn-client")
            }
            if (primaryVpn != null && settings.bypassLan) {
                // A server can include a range covering the local router. Keep explicit
                // user rules first, then only the connected private subnet, then VPN routes.
                val privateRanges = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16").mapNotNull { Cidrs.parse(it) }
                val local = settings.localLanCidrs.filter { cidr ->
                    val prefix = Cidrs.parse(cidr) ?: return@filter false
                    privateRanges.any { Cidrs.contains(it, prefix) } && !Cidrs.overlap(cidr, settings.tunIPv4Cidr)
                }
                if (local.isNotEmpty()) append(jsonObjectOf("ip_cidr" to JsonArray.of(*local.toTypedArray()),
                    "action" to "route", "outbound" to Tags.DIRECT), RouteRuleOriginKind.REMOTE_NETWORK)
            }
            if (primaryVpn != null) append(jsonObjectOf(
                "ip_is_private" to true, "preferred_by" to JsonArray.of(Tags.PROXY),
                "action" to "route", "outbound" to Tags.PROXY), RouteRuleOriginKind.REMOTE_NETWORK)
            if (state.sstpRemoteLan) append(jsonObjectOf("ip_is_private" to true, "action" to "route", "outbound" to Tags.PROXY), RouteRuleOriginKind.REMOTE_NETWORK)
            if (settings.bypassLan) append(jsonObjectOf(
                "ip_is_private" to true, "action" to "route", "outbound" to Tags.DIRECT), RouteRuleOriginKind.REMOTE_NETWORK)
        }
        val defaultOutbound = route.default_outbound_id
        // A block default is a direct final that nothing reaches (:2064-2068, :2126-2128).
        if (defaultOutbound == OutboundIds.BLOCK) append(jsonObjectOf("action" to "reject"), RouteRuleOriginKind.BLOCK_FINAL)

        val finalTag = when (defaultOutbound) {
            OutboundIds.BLOCK -> Tags.DIRECT
            OutboundIds.WARP_BYPASS -> if (settings.enableWarp) Tags.WARP_BYPASS else Tags.PROXY
            else -> OutboundIds.toName(defaultOutbound)
        }
        // A VPN that carries only its advertised routes (a corporate split tunnel) takes what they cover; anything
        // else is refused at once, as on the desktop (generate.cpp vpnFallthroughRules), instead of timing out inside it.
        if (!state.forTest && finalTag in state.vpnGateTags) {
            append(jsonObjectOf("action" to "resolve").also { if (settings.resolveDomainStrategy.isNotEmpty()) it["strategy"] = settings.resolveDomainStrategy },
                RouteRuleOriginKind.RESOLVE)
            append(jsonObjectOf("preferred_by" to JsonArray.of(finalTag), "action" to "route", "outbound" to finalTag), RouteRuleOriginKind.REMOTE_NETWORK)
            append(jsonObjectOf("action" to "reject"), RouteRuleOriginKind.BLOCK_FINAL)
        }
        val routeObj = JsonObject()
        // One switch for every proxy, WireGuard and AmneziaWG included.
        routeObj["rules"] = if (!state.forTest && settings.blockQuic)
            guardQuic(rules, quicGuardFrom, finalTag != Tags.DIRECT) else rules
        val ruleSetDetour = when {
            settings.deferRuleSets -> Tags.PROXY
            settings.enableWarp && settings.warpMode == "masque" && finalTag == Tags.PROXY -> Tags.WARP_BYPASS
            else -> ""
        }
        routeObj["rule_set"] = buildRuleSetArray(state, ruleSetDetour)
        routeObj["final"] = finalTag
        if (settings.trafficStats || (settings.blockUnownedTun && settings.vpnMode && !settings.rootMode) ||
            state.prerequisites.perAppDns.isNotEmpty()) routeObj["find_process"] = true
        routeObj["default_domain_resolver"] = directDomainResolver(buildContext)
        if (settings.vpnMode) routeObj["auto_detect_interface"] = true
        state.coreConfig["route"] = routeObj
    }

    /**
     * get_route_rules(false, outboundMap) (RouteProfile.cpp:593-628) with get_rule_json (RouteRule.cpp:82-190): simple
     * rules without a condition are skipped and the adblock reject goes in front of the first `route` rule, else last.
     * Endpoint rules are skipped (no auxiliary endpoints on Android), rule-level TLS spoof is dropped (D8), so is a
     * TLS fragment fallback delay the core would refuse (an imported value; the editor checks its own), the two
     * fragment switches become the one method the core takes, and a rule
     * whose apps include unidentified ones, or that has both apps and package regexes, becomes a logical rule
     * ([RouteRule.toConfigJson]).
     */
    private fun getRouteRules(state: BuildState, route: RouteProfile, storedIndexes: List<Int>): JsonArray {
        val out = JsonArray()
        fun addAdblock() {
            val rule = adblockRule()
            out.add(rule)
            state.routeRuleOrigins[rule] = RouteRuleOrigin(RouteRuleOriginKind.AD_BLOCK)
        }
        var addedAdblock = false
        for ((index, rule) in route.rules.withIndex()) {
            val type = RuleType.ofId(rule.type)
            if (type == RuleType.ENDPOINT_PREFERRED_BY) continue
            if (type != RuleType.CUSTOM && rule.isEmpty()) continue
            // A rule that names `proxy` beats the full Xray config's own direct exits ([XrayExplicitRouting]).
            val explicit = state.explicitProxyTag.takeIf { rule.outbound_id == OutboundIds.PROXY }
            val json = rule.toConfigJson(explicit ?: state.prerequisites.outboundMap[rule.outbound_id])
            if (json.isEmpty()) {
                state.error = "Aborted generating routing section, an error has occurred"
                return out
            }
            var stripped = json.contains("tls_spoof")
            json.remove("tls_spoof")
            json.remove("tls_spoof_method")
            if (json.contains("tls_fragment_fallback_delay") && validDuration(json.string("tls_fragment_fallback_delay")).isEmpty()) {
                json.remove("tls_fragment_fallback_delay")
                stripped = true
            }
            // Since sing-box 1.15 a rule names one method and the core refuses both old switches together, which a stored
            // or imported rule can carry: segment wins.
            val segment = json.contains("tls_fragment")
            val record = json.remove("tls_record_fragment") != null
            if (segment) json["tls_fragment"] = "segment" else if (record) json["tls_fragment"] = "record"
            // The core refuses a route-options rule left without options ("empty route option action").
            if (stripped && json.string("action") == "route-options" && ROUTE_OPTION_KEYS.none { json.contains(it) }) continue
            if (!addedAdblock && settings.adblockEnable && json.string("action") == "route") {
                addAdblock()
                addedAdblock = true
            }
            out.add(json)
            state.routeRuleOrigins[json] = RouteRuleOrigin(RouteRuleOriginKind.PROFILE_RULE, storedIndexes[index], rule.name)
        }
        if (!addedAdblock && settings.adblockEnable) addAdblock()
        return out
    }

    /** no_drop: past 50 rejects in 30 s the core would silently drop instead, stalling ad-heavy pages on SYN retries. */
    private fun adblockRule(): JsonObject =
        jsonObjectOf("action" to "reject", "rule_set" to JsonArray.of(RuleSets.ADBLOCK_TAG), "no_drop" to true)

    /**
     * MASQUE becomes ready after the router loads uncached rule sets, so initial downloads must use its upstream.
     */
    private fun buildRuleSetArray(state: BuildState, downloadDetour: String): JsonArray {
        val out = JsonArray()
        val sets = state.prerequisites.ruleSets
        for ((tag, url) in sets) out.add(remoteRuleSet(tag, url, downloadDetour))
        if (settings.adblockEnable && !sets.containsKey(RuleSets.ADBLOCK_TAG)) {
            out.add(remoteRuleSet(RuleSets.ADBLOCK_TAG, RuleSets.mirrorLink(RuleSets.ADBLOCK_URL, settings.rulesetMirror), downloadDetour))
        }
        return out
    }

    private fun remoteRuleSet(tag: String, url: String, downloadDetour: String): JsonObject {
        if (url.startsWith("file://")) return jsonObjectOf("type" to "local", "tag" to tag, "format" to "binary", "path" to url.removePrefix("file://"))
        val ruleSet = jsonObjectOf("type" to "remote", "tag" to tag, "format" to "binary", "url" to url)
        if (settings.deferRuleSets) {
            // StartContext reads initial_path only without a cached copy, instead of failing the start on a fetch
            // (rule_set_remote.go:97-140); the updater then fetches such a set right away (rule_set_updater.go:45-50).
            ruleSet["initial_path"] = EMPTY_RULE_SET_PATH
        }
        // The presets' sets ship with the app, so their first start needs no download.
        if (tag in settings.bundledRuleSets) ruleSet["initial_path"] = "$BUNDLED_RULE_SET_DIR/$tag.srs"
        if (settings.directPublicRuleSets && !settings.deferRuleSets) {
            val uri = runCatching { java.net.URI(url) }.getOrNull()
            if (uri != null && uri.scheme == "https" && uri.port in listOf(-1, 443) && uri.rawUserInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null && uri.rawPath?.endsWith(".srs") == true &&
                uri.host in setOf("raw.githubusercontent.com", "cdn.jsdelivr.net", "testingcf.jsdelivr.net",
                    "fastly.jsdelivr.net", "gcore.jsdelivr.net", "quantil.jsdelivr.net")) {
                ruleSet["rawline_direct_first"] = true
            }
        }
        if (downloadDetour.isNotEmpty()) ruleSet["http_client"] = jsonObjectOf("detour" to downloadDetour)
        return ruleSet
    }

    /** buildExperimentalSection (:2133-2155). */
    private fun buildExperimentalSection(state: BuildState) {
        if (state.forTest) return
        val experimental = JsonObject()
        if (settings.clashApiEnabled) {
            // An empty host would listen on every interface.
            var listenHost = settings.clashApiListen.trim().ifEmpty { "127.0.0.1" }
            if (listenHost.contains(':') && !listenHost.startsWith('[') && Validation.ip(listenHost.substringBefore('%'), Family.V6).isEmpty()) {
                listenHost = "[$listenHost]"
            }
            val clashApi = jsonObjectOf(
                "external_controller" to "$listenHost:${settings.clashApiPort}",
                "secret" to settings.clashApiSecret,
            )
            if (settings.clashApiExternalUi.isNotEmpty()) clashApi["external_ui"] = settings.clashApiExternalUi
            experimental["clash_api"] = clashApi
        }
        // enabled is unconditional: the same file backs the remote rule-set cache and the auto-selector's last pick.
        // FakeIP mappings are always kept: apps still dial the previous run's fake addresses (TTL 600 s) after a
        // restart, which Android does on every reload, and a fresh store does not know them.
        experimental["cache_file"] = jsonObjectOf(
            "enabled" to true,
            // Fake addresses outlive a core restart in the apps' DNS caches, so their mapping must too.
            "store_fakeip" to (settings.dnsPersistCache || settings.fakeIp),
            "store_dns" to settings.dnsPersistCache,
        )
        state.coreConfig["experimental"] = experimental
    }

    /**
     * buildServicesSection (:2186-2212): the core builds the traffic tracker from the mere presence of an api service;
     * with a port it also serves the sing-box dashboard, the copy the app bundles and unpacks into [DASHBOARD_PATH]
     * before the start, like the desktop.
     */
    private fun buildServicesSection(state: BuildState) {
        if (state.forTest) return
        val dashboard = settings.apiPort > 0
        if (!dashboard && !settings.trafficStats) return
        val api = jsonObjectOf(
            "type" to "api",
            "listen" to "127.0.0.1",
            "listen_port" to if (dashboard) settings.apiPort else 0,
            "secret" to settings.apiSecret,
        )
        if (dashboard) {
            // Defaults to "*", i.e. any page the user visits could reach loopback.
            api["access_control_allow_origin"] = JsonArray.of("http://127.0.0.1:${settings.apiPort}")
            api["dashboard"] = jsonObjectOf("enabled" to true, "path" to DASHBOARD_PATH)
        }
        state.coreConfig["services"] = JsonArray.of(api)
    }

    /** buildXrayConfig (:2189-2221): one socks inbound and routing rule per Xray ingress, no dns object. */
    private fun buildXrayConfig(state: BuildState) {
        if (state.xrayOutbounds.isEmpty()) return
        state.isXrayNeeded = true
        if (state.xrayIngressTags.size != state.singToXrayBridges.size) {
            state.error = "xray ingress tags size does not match bridge count!"
            return
        }
        val inbounds = JsonArray()
        val routeRules = JsonArray()
        for (i in state.xrayIngressTags.indices) {
            val outboundTag = state.xrayIngressTags[i]
            val inboundTag = "$outboundTag-inbound"
            inbounds.add(xraySocksInbound(inboundTag, state.singToXrayBridges[i]))
            routeRules.add(jsonObjectOf("type" to "field", "inboundTag" to JsonArray.of(inboundTag), "outboundTag" to outboundTag))
        }
        state.xrayConfig["log"] = jsonObjectOf(
            "loglevel" to settings.xrayLogLevel,
            "access" to if (settings.xrayLogLevel == "info") "" else "none",
        )
        state.xrayConfig["inbounds"] = inbounds
        state.xrayConfig["outbounds"] = state.xrayOutbounds
        state.xrayConfig["routing"] = jsonObjectOf("domainStrategy" to "AsIs", "rules" to routeRules)
        state.chainedFullConfig?.let { state.xrayConfig = XrayBalancers.chain(state.xrayConfig, it, state.chainedFullConfigNext) }
    }

    /** The first IPv4 tun address of a custom full config (:2316-2331). */
    private fun tunIPv4CidrOf(core: JsonObject): String? {
        for (item in core.array("inbounds")) {
            val inbound = item as? JsonObject ?: continue
            if (inbound.string("type") != "tun") continue
            val addresses = if (inbound.isString("address")) listOf(inbound.string("address")) else inbound.array("address").strings()
            val cidr = addresses.firstOrNull { it.isNotEmpty() && !it.contains(':') }
            if (cidr != null) return cidr
        }
        return null
    }

    companion object {
        /**
         * apiDashboardDir (generate.h:10-11), the api service's `dashboard.path` relative to the core's working dir;
         * not the Clash external_ui dir, which holds a different UI.
         */
        const val DASHBOARD_PATH = "sb-dashboard"

        /** The empty binary rule-set a deferred start begins uncached sets with, relative to the core's working dir. */
        const val EMPTY_RULE_SET_PATH = "empty-rule-set.srs"

        /** The unpacked bundled rule-sets (`<tag>.srs`), relative to the core's working dir. */
        const val BUNDLED_RULE_SET_DIR = "rule-sets"

        /** Routes a VPN can safely have on Android before 13. */
        private const val MAX_EXCLUDED_ROUTES = 2000

        /** Root mode's hidden tun takes the default network's MTU: a connected socket's IP_MTU reports the route's. */
        private const val ROOT_HIDDEN_TUN_MTU = 1500

        /** The core's transparent listener of Root mode without an interface (Rawline core/mobile). */
        const val ROOT_TPROXY_TYPE = "root_tproxy"

        private val SELECTOR_PREFIXES = listOf("ruleset:", "domain:", "suffix:", "keyword:", "regex:", "ip:")

        /**
         * The JSON fields of the fork's RawRouteOptionsActionOptions (option/rule_action.go). network_type is a match
         * condition there, not an option, so it never keeps a route-options rule from being empty.
         */
        internal val routeOptionKeys get() = ROUTE_OPTION_KEYS
        private val ROUTE_OPTION_KEYS = listOf(
            "override_address", "override_port", "network_strategy", "fallback_delay", "udp_disable_domain_unmapping",
            "udp_connect", "udp_timeout", "tls_fragment", "tls_fragment_fallback_delay", "tls_record_fragment", "tls_spoof",
            "tls_spoof_method",
        )

        /** IsValidDuration (generate.cpp): the sing-box duration grammar ([Validation.duration]), not negative, e.g. `1m30s`. */
        @JvmStatic
        fun isValidDuration(text: String): Boolean = Validation.duration(text, Validation.DurationRule(Empty.Required)).isEmpty()
    }
}

/** ChainBuildMark (generate.cpp): what buildOutboundChain leaves behind, so a test batch can drop a profile whose chain failed halfway. */
private class ChainBuildMark(private val state: BuildState) {
    private val outbounds = state.outbounds.size
    private val endpoints = state.endpoints.size
    private val xrayOutbounds = state.xrayOutbounds.size
    private val xrayIngressTags = state.xrayIngressTags.size
    private val singIngressTags = state.singIngressTags.size
    private val singToXrayBridges = state.singToXrayBridges.size
    private val xrayToSingBridges = state.xrayToSingBridges.size
    private val echQueryNames = state.echQueryNames.size
    private val dnsTunnelDomains = state.dnsTunnelDomains.size
    private val echResolvers = HashSet(state.echResolvers.keys)
    private val xrayConfig = state.xrayConfig
    private val isXrayNeeded = state.isXrayNeeded

    private fun <T> truncate(list: MutableList<T>, size: Int) {
        while (list.size > size) list.removeAt(list.size - 1)
    }

    fun rollback() {
        state.outbounds.truncate(outbounds)
        state.endpoints.truncate(endpoints)
        state.xrayOutbounds.truncate(xrayOutbounds)
        truncate(state.xrayIngressTags, xrayIngressTags)
        truncate(state.singIngressTags, singIngressTags)
        truncate(state.singToXrayBridges, singToXrayBridges)
        truncate(state.xrayToSingBridges, xrayToSingBridges)
        truncate(state.echQueryNames, echQueryNames)
        truncate(state.dnsTunnelDomains, dnsTunnelDomains)
        state.echResolvers.keys.retainAll(echResolvers)
        state.xrayConfig = xrayConfig
        state.isXrayNeeded = isXrayNeeded
        state.error = ""
    }
}

/** What Root mode without an interface captures ([GeneratedConfig.rootTproxy]). */
class RootTproxyCapture(
    @JvmField val includePackages: List<String>,
    @JvmField val excludePackages: List<String>,
    /** The destinations left out of the capture, both families. */
    @JvmField val bypass: List<String>,
    @JvmField val ipv6: Boolean,
)

/** Records every profile id a build reads (buildProfileSink, generate.cpp:411-418). */
private class RecordingProfiles(private val inner: ProfileProvider) : ProfileProvider {
    val ids = LinkedHashSet<Long>()
    /** Profiles built in another form than stored: a route rule's Xray full config becomes its proxy outbound. */
    val overrides = HashMap<Long, Outbound>()

    override fun get(id: Long): Outbound? = (overrides[id] ?: inner.get(id))?.also { ids.add(id) }

    override fun groupProxies(profileId: Long): Pair<Long, Long> = inner.groupProxies(profileId)
}

/**
 * QUIC that a proxy carries badly stalls the browser without an error; refused, it falls back to TCP at once.
 * Only traffic headed for a proxy is refused: each proxy rule from [from] on gets a QUIC twin that rejects.
 */
internal fun guardQuic(rules: JsonArray, from: Int, finalIsProxy: Boolean, block: (String) -> Boolean = { true }): JsonArray {
    val quic = jsonObjectOf("network" to "udp", "port" to 443)
    // no_drop: after 50 refusals in 30 s the core would drop QUIC silently instead, and apps that keep trying it
    // (Instagram, YouTube) then wait for a timeout rather than switching to TCP at once.
    fun reject(rule: JsonObject) = rule.also { it["action"] = "reject"; it["no_drop"] = true }
    val guarded = JsonArray()
    for ((index, item) in rules.withIndex()) {
        val rule = item as? JsonObject
        val outbound = rule?.string("outbound").orEmpty()
        if (rule != null && index >= from && rule.string("action").ifEmpty { "route" } == "route" && outbound.isNotEmpty() && outbound != Tags.DIRECT && block(outbound)) {
            val condition = rule.copy()
            // Only the action and its options go: network_type is a match condition (Wi-Fi, cellular) and stays,
            // or a Wi-Fi-only proxy rule would refuse QUIC on every network.
            for (key in listOf("action", "outbound", "fallback_network_type") + ConfigGenerator.routeOptionKeys) condition.remove(key)
            guarded.add(if (condition.isEmpty()) reject(quic.copy())
                else reject(jsonObjectOf("type" to "logical", "mode" to "and", "rules" to JsonArray().add(condition).add(quic.copy()))))
        }
        guarded.add(item)
    }
    if (finalIsProxy) guarded.add(reject(quic.copy()))
    return guarded
}
