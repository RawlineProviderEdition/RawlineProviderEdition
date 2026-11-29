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

    /**
     * Filters package-added broadcasts before scheduling a debounced TUN reconnect:
     * only fresh installations (`EXTRA_REPLACING == false`) with a non-empty package name qualify.
     */
    @JvmStatic
    fun isEligiblePackageAdded(
        action: String?,
        isReplacing: Boolean,
        packageName: String?,
    ): Boolean = action == ACTION_PACKAGE_ADDED && !isReplacing && !packageName.isNullOrBlank()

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
     * - VPN must be active
     * - Per-app proxy must be enabled with at least one configured pattern
     * - At least one newly installed package (excluding our own app) matches the active bypass or allow list
     */
    @JvmStatic
    fun shouldReconnect(
        vpnActive: Boolean,
        policy: ActivePolicy,
        addedPackages: Collection<String>,
        selfPackage: String,
    ): Boolean {
        if (!vpnActive || !policy.enabled || policy.patterns.isEmpty() || addedPackages.isEmpty()) return false
        return addedPackages.any { pkg ->
            val trimmed = pkg.trim()
            trimmed.isNotEmpty() && trimmed != selfPackage && AppPackageMatcher.matchesAny(trimmed, policy.patterns)
        }
    }
}
