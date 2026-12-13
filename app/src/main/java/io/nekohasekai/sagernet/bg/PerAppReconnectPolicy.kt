package app.rawline.mobile.bg

import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.outbound.config.AppPackageMatcher
import app.rawline.mobile.outbound.config.GeneratorSettings
import app.rawline.mobile.policy.ManagedRuntimePolicy

/**
 * Pure decision logic for automatically reloading the TUN interface when newly installed applications
 * match the active per-app proxy policy (exact package names or `.*` wildcard patterns).
 */
internal object PerAppReconnectPolicy {

    data class ActivePolicy(
        val enabled: Boolean,
        val bypass: Boolean,
        val patterns: List<String>,
    )

    const val ACTION_PACKAGE_ADDED = "android.intent.action.PACKAGE_ADDED"
    const val BURST_WINDOW_MS = 1750L

    /**
     * Filters package-added broadcasts before scheduling a TUN reconnect:
     * - Fresh installations (`EXTRA_REPLACING == false`) with a non-empty package name always qualify.
     * - Replacing installations (`EXTRA_REPLACING == true`) qualify only when the package was not yet
     *   tracked in [PackageCache] or its UID changed (e.g. installing over a system stub or previously
     *   removed-with-data app), never for normal in-place app updates.
     */
    @JvmStatic
    @JvmOverloads
    fun isEligiblePackageAdded(
        action: String?,
        isReplacing: Boolean,
        packageName: String?,
        wasAlreadyTracked: Boolean = true,
        previousUid: Int? = null,
        addedUid: Int? = null,
    ): Boolean {
        if (action != ACTION_PACKAGE_ADDED || packageName.isNullOrBlank()) return false
        if (!isReplacing) return true
        if (!wasAlreadyTracked) return true
        return previousUid != null && addedUid != null && addedUid >= 0 && previousUid != addedUid
    }

    /**
     * Adaptive burst debouncer for freshly installed packages:
     * - If only one app has been installed within the last [windowMs] (1.75 s) and no burst is pending,
     *   returns `0L` for an immediate reload/reconnect.
     * - Once two or more apps are installed within [windowMs], returns [windowMs] so batch installs
     *   coalesce into a single reload/reconnect after the burst settles.
     */
    @JvmStatic
    fun computePackageAddedDelayMs(
        nowElapsedMs: Long,
        lastAddedElapsedMs: Long,
        hasPendingAdded: Boolean,
        windowMs: Long = BURST_WINDOW_MS,
    ): Long {
        val inBurst = hasPendingAdded ||
            (lastAddedElapsedMs >= 0L && nowElapsedMs >= lastAddedElapsedMs && (nowElapsedMs - lastAddedElapsedMs) <= windowMs)
        return if (inBurst) windowMs else 0L
    }

    /**
     * Resolves the effective per-app proxy policy using the exact same precedence as [CoreConfigs.buildMain]:
     * provider-managed `ProviderApps` overrides user settings when active; otherwise user settings apply.
     */
    @JvmStatic
    fun resolveActivePolicy(
        group: ProxyGroup?,
        userProxyApps: Boolean,
        userBypass: Boolean,
        userIndividual: String,
    ): ActivePolicy = when (val resolution = ManagedRuntimePolicy.resolveAppPolicy(group)) {
        is ManagedRuntimePolicy.AppPolicyResolution.Apply -> ActivePolicy(
            enabled = !resolution.apps.off,
            bypass = resolution.apps.bypass,
            patterns = resolution.apps.packages,
        )
        is ManagedRuntimePolicy.AppPolicyResolution.Blocked -> ActivePolicy(
            enabled = false,
            bypass = true,
            patterns = emptyList(),
        )
        ManagedRuntimePolicy.AppPolicyResolution.UseUserSettings -> ActivePolicy(
            enabled = userProxyApps,
            bypass = userBypass,
            patterns = GeneratorSettings.splitLines(userIndividual),
        )
    }

    /**
     * Returns true iff the TUN should be re-established for [addedPackages]:
     * - VPN must be active and per-app proxy must be enabled.
     * - In bypass mode, ANY newly installed app (excluding our own) triggers a reload so both
     *   `VpnService.Builder` exclusions and `VpnAppGuard`'s static startup `allowedUids` stay current.
     * - In proxy-only mode, only newly installed apps matching the allowed list trigger a reload.
     */
    @JvmStatic
    fun shouldReconnect(
        vpnActive: Boolean,
        policy: ActivePolicy,
        addedPackages: Collection<String>,
        selfPackage: String,
    ): Boolean {
        if (!vpnActive || !policy.enabled || addedPackages.isEmpty()) return false
        val validAdded = addedPackages.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != selfPackage }
            .toList()
        if (validAdded.isEmpty()) return false
        if (policy.bypass) return true
        if (policy.patterns.isEmpty()) return false
        return validAdded.any { pkg -> AppPackageMatcher.matchesAny(pkg, policy.patterns) }
    }
}
