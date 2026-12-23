package app.rawline.mobile.group

import app.rawline.mobile.database.*
import app.rawline.mobile.policy.ManagedPolicyState
import app.rawline.mobile.policy.ManagedSubscriptionPolicy
import app.rawline.mobile.route.ProviderRouteProfiles
import app.rawline.mobile.route.ProviderRouting
import app.rawline.mobile.outbound.json.*

object ProviderRouteStore {

    /**
     * Pure, testable atomic managed-state latch:
     * persists durable `providerManaged = true` + legacy `subOptions.managedByProvider = true` inside [runTransaction]
     * and invokes [onAfterCommit] only if the transaction commits cleanly. Any write/transaction failure aborts
     * without running [onAfterCommit] so callers never import profiles as unmanaged.
     */
    internal fun latchManagedAtomically(
        gid: Long,
        hideUrl: Boolean,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
        runTransaction: (() -> Boolean) -> Boolean,
        readGroup: (Long) -> ProxyGroup?,
        writeGroup: (ProxyGroup) -> Int,
        onAfterCommit: (Long) -> Unit = {},
    ): Boolean {
        val committedManaged = runTransaction {
            val group = readGroup(gid) ?: return@runTransaction false
            if (!group.isSubscription && !group.providerManaged) return@runTransaction false
            val wasManaged = group.isManaged
            val isNowManaged = ManagedSubscriptionPolicy.applyHideUrlHeader(
                group.subOptions,
                hideUrl || wasManaged,
                nowSeconds,
            )
            if (!isNowManaged && !wasManaged) return@runTransaction false
            // Durable database column is authoritative and strictly one-way (never downgraded).
            group.providerManaged = true
            group.subOptions.managedByProvider = true
            ManagedSubscriptionPolicy.enforceManagedInvariants(group.subOptions)
            // Clear any user-chosen group route or front proxy override once managed.
            // Landing proxy exits after the VLESS node and does not expose the provider domain, so it is preserved.
            group.routeId = -1L
            group.frontProxyId = -1L
            group.importSubRoute = false
            val updated = writeGroup(group)
            check(updated > 0) { "Failed to persist durable provider_managed latch for group $gid" }
            true
        }
        if (committedManaged) onAfterCommit(gid)
        return committedManaged
    }

    /** Atomically activates sticky durable managed mode when `hide-url: 1` is received; never downgrades existing managed groups. */
    fun applyManagedHeader(gid: Long, hideUrl: Boolean, nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean =
        latchManagedAtomically(
            gid = gid,
            hideUrl = hideUrl,
            nowSeconds = nowSeconds,
            runTransaction = { block -> SagerDatabase.instance.runInTransaction(java.util.concurrent.Callable { block() }) },
            readGroup = { GroupRepo.get(it) },
            writeGroup = { SagerDatabase.groupDao.update(it) },
        )

    /** Every refresh replaces the stored apps for unmanaged groups; managed groups keep last-known-good on invalid/absent updates. */
    fun applyApps(gid: Long, apps: String) {
        val parsed = if (apps.isBlank()) ProviderApps.ParseResult.Absent
        else ProviderApps.fromJson(apps)?.let { ProviderApps.ParseResult.Valid(it) }
            ?: ProviderApps.ParseResult.Invalid("Invalid stored provider app policy")
        applyAppsResult(gid, parsed)
    }

    /** Persists INCY / Happ pre-tunnel bootstrap DNS resolution headers (`server-address-resolve-*`). */
    fun applyServerAddressResolve(gid: Long, config: ServerAddressResolve.Config) =
        SagerDatabase.instance.runInTransaction {
            val group = GroupRepo.get(gid) ?: return@runInTransaction
            val changed = mergeServerAddressResolve(group.subOptions, config)
            if (!changed) return@runInTransaction
            if (group.isManaged) group.providerManaged = true
            SagerDatabase.groupDao.update(group)
        }

    /** Pure, testable transition for `server-address-resolve-*` subscription headers. */
    internal fun mergeServerAddressResolve(options: SubscriptionOptions, config: ServerAddressResolve.Config): Boolean {
        val normalized = config.normalized()
        val changed = options.serverAddressResolveEnabled != normalized.enabled ||
            options.serverAddressResolveDnsDomain != normalized.dnsDomain ||
            options.serverAddressResolveDnsIp != normalized.dnsIp
        if (!changed) return false
        options.serverAddressResolveEnabled = normalized.enabled
        options.serverAddressResolveDnsDomain = normalized.dnsDomain
        options.serverAddressResolveDnsIp = normalized.dnsIp
        return true
    }

    fun applyAppsResult(gid: Long, result: ProviderApps.ParseResult, nowSeconds: Long = System.currentTimeMillis() / 1000) =
        SagerDatabase.instance.runInTransaction {
            val group = GroupRepo.get(gid) ?: return@runInTransaction
            val managed = group.isManaged
            val changed = mergeApps(group.subOptions, managed, result, nowSeconds)
            if (!changed) return@runInTransaction
            if (managed) group.providerManaged = true
            SagerDatabase.groupDao.update(group)
        }

    /** Pure, testable per-app policy transition for both managed and unmanaged subscriptions. */
    internal fun mergeApps(
        options: SubscriptionOptions,
        managed: Boolean,
        result: ProviderApps.ParseResult,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): Boolean {
        if (!managed) {
            val value = if (options.providerIgnoreImport) "" else (result as? ProviderApps.ParseResult.Valid)?.apps?.toJson().orEmpty()
            if (options.providerApps == value) return false
            options.providerApps = value
            return true
        }
        options.managedByProvider = true
        ManagedSubscriptionPolicy.enforceManagedInvariants(options)
        return when (result) {
            is ProviderApps.ParseResult.Valid -> {
                val encoded = result.apps.toJson()
                val nextDigest = ManagedSubscriptionPolicy.policyDigest(options.routingProvider, options.providerRouting, encoded)
                val changed = options.providerApps != encoded ||
                    !options.appPolicyRequired ||
                    options.appPolicyState != ManagedPolicyState.VALID.wire ||
                    options.policyHash != nextDigest
                options.providerApps = encoded
                options.appPolicyRequired = true
                options.appPolicyState = ManagedPolicyState.VALID.wire
                options.policyHash = nextDigest
                options.policyUpdatedAt = nowSeconds
                changed
            }

            is ProviderApps.ParseResult.Invalid -> {
                // Keep last-known-good valid provider app policy if present; otherwise fail closed.
                val hasValidLastKnownGood = options.providerApps.isNotBlank() &&
                    ProviderApps.fromJson(options.providerApps)?.let { it.off || it.packages.isNotEmpty() } == true
                if (hasValidLastKnownGood) {
                    val changed = !options.appPolicyRequired
                    options.appPolicyRequired = true
                    changed
                } else {
                    val changed = !options.appPolicyRequired || options.appPolicyState != ManagedPolicyState.INVALID.wire
                    options.appPolicyRequired = true
                    options.appPolicyState = ManagedPolicyState.INVALID.wire
                    changed
                }
            }

            is ProviderApps.ParseResult.Absent -> {
                // Never erase a previously accepted managed app policy when a partial/failed refresh omits the headers.
                false
            }
        }
    }

    fun apply(
        gid: Long,
        commands: List<ProviderRouting.Command>,
        fullJson: Boolean = false,
        hasRoutingFailure: Boolean = false,
    ) {
        val groupSnapshot = GroupRepo.get(gid) ?: return
        val managed = groupSnapshot.isManaged
        if (commands.isEmpty() && !(managed && hasRoutingFailure)) return
        if (!managed && groupSnapshot.subOptions.providerIgnoreImport) return
        // A failed geo download shows on the status card and is retried on connect; the routing is saved regardless.
        for (command in commands) command.document?.let {
            runCatching { app.rawline.mobile.route.ProviderGeoAssets.prepare(gid, it) }
                .onFailure { error -> app.rawline.mobile.ktx.Logs.w("Provider geo files", error) }
        }
        SagerDatabase.instance.runInTransaction {
            val group = GroupRepo.get(gid) ?: return@runInTransaction
            val currentManaged = group.isManaged
            val changed = mergeRouting(
                options = group.subOptions,
                managed = currentManaged,
                commands = commands,
                ownerGid = gid,
                hasRoutingFailure = hasRoutingFailure,
            )
            if (!changed) return@runInTransaction
            if (currentManaged) group.providerManaged = true
            SagerDatabase.groupDao.update(group)
        }
    }

    /**
     * Pure, testable routing merge enforcing managed-mode invariants:
     * - Ignores `providerIgnoreImport`, `providerRoutingManual`, and `off` commands in managed mode.
     * - Validates every candidate profile before replacing last-known-good state.
     * - Enforces anti-rollback when positive monotonic `LastUpdated` timestamps are present while accepting
     *   valid INCY documents whose `LastUpdated` is empty (`""`).
     * - Identifies provider-owned profiles by INCY `id` + source + subscription ownership to prevent duplicates.
     * - Updates `policyHash`, `policyUpdatedAt`, and `policyState` atomically.
     */
    internal fun mergeRouting(
        options: SubscriptionOptions,
        managed: Boolean,
        commands: List<ProviderRouting.Command>,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
        ownerGid: Long = -1L,
        hasRoutingFailure: Boolean = false,
    ): Boolean {
        if (commands.isEmpty()) {
            if (managed && hasRoutingFailure && options.providerRouting.isBlank() &&
                options.policyState != ManagedPolicyState.INVALID.wire
            ) {
                options.managedByProvider = true
                ManagedSubscriptionPolicy.enforceManagedInvariants(options)
                options.policyState = ManagedPolicyState.INVALID.wire
                return true
            }
            return false
        }
        if (!managed && options.providerIgnoreImport) return false

        val effectiveCommands = if (managed) {
            options.managedByProvider = true
            ManagedSubscriptionPolicy.enforceManagedInvariants(options)
            val currentActiveStamp = JsonInput.parseObjectOrNull(options.providerRouting)
                ?.variantLong("LastUpdated")
                ?.takeIf { it > 0L } ?: 0L
            // In managed mode, never allow `off` to disable provider routing; validate each document individually
            // so one malformed or rolled-back command cannot corrupt or wipe the last-known-good policy.
            commands.filter { command ->
                if (command.off) return@filter false
                val document = command.document ?: return@filter false
                if (currentActiveStamp > 0L) {
                    val incomingStamp = document.variantLong("LastUpdated")
                    if (incomingStamp <= 0L || incomingStamp < currentActiveStamp) return@filter false
                }
                runCatching { ProviderRouting.profile(document, command.provider) }.isSuccess
            }
        } else {
            for (command in commands) {
                val document = command.document ?: continue
                ProviderRouting.profile(document, command.provider)
            }
            commands
        }

        if (effectiveCommands.isEmpty()) {
            if (managed && options.providerRouting.isBlank() && options.policyState != ManagedPolicyState.INVALID.wire) {
                options.policyState = ManagedPolicyState.INVALID.wire
                return true
            }
            return false
        }

        val profiles = (JsonInput.parseValue(options.providerRoutingProfiles) as? JsonArray)
            ?.filterIsInstance<JsonObject>().orEmpty()
        val merged = ProviderRouteProfiles.merge(
            existing = profiles,
            selection = options.providerRouting,
            legacyProvider = options.routingProvider,
            commands = effectiveCommands,
            manual = if (managed) false else options.providerRoutingManual,
            ownerGid = ownerGid,
        )
        val activatedManaged = if (managed) {
            effectiveCommands.lastOrNull { it.activate && it.document != null }
                ?.let { cmd -> ProviderRouteProfiles.tagged(cmd.document!!, cmd.provider, ownerGid) }
        } else null
        val selectedJson = activatedManaged?.toCompact() ?: merged.selected
        val selectedProvider = activatedManaged?.let { ProviderRouteProfiles.source(it, merged.provider) } ?: merged.provider
        if (managed && (selectedJson.isBlank() || selectedJson == "off" || selectedProvider.isBlank())) {
            // Never overwrite a valid last-known-good managed policy with empty or "off".
            return false
        }
        options.providerRouting = selectedJson
        options.routingProvider = selectedProvider
        options.providerRoutingProfiles = JsonArray().apply { merged.profiles.forEach { add(it) } }.toCompact()
        if (managed) {
            ManagedSubscriptionPolicy.enforceManagedInvariants(options)
            options.policyState = ManagedPolicyState.VALID.wire
            options.policyHash = ManagedSubscriptionPolicy.policyDigest(
                options.routingProvider,
                options.providerRouting,
                options.providerApps,
            )
            options.policyUpdatedAt = nowSeconds
        }
        return true
    }
}
