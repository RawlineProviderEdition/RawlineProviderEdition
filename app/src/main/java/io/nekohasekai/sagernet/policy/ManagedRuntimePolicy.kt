package app.rawline.mobile.policy

import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.SettingsRegistry
import app.rawline.mobile.group.ProviderApps
import app.rawline.mobile.outbound.config.GeneratorSettings
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.route.ProviderRouting
import app.rawline.mobile.route.RouteProfile
import app.rawline.mobile.route.RouteSource

/** Thrown when a managed subscription's mandatory security or routing policy cannot be satisfied (fail-closed). */
class ManagedPolicyViolationException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * Runtime enforcement of provider-managed policies during config generation, local port allocation,
 * domain/IP routing resolution, and per-app routing resolution.
 */
object ManagedRuntimePolicy {

    data class LocalPortAllocation(val socksPort: Int, val httpPort: Int)

    sealed class RoutingResolution {
        data class Provider(val profile: RouteProfile, val provider: String, val document: JsonObject) : RoutingResolution()
        data class GroupOverride(val profile: RouteProfile) : RoutingResolution()
        data class ProviderOff(val profile: RouteProfile) : RoutingResolution()
        data class Global(val profile: RouteProfile) : RoutingResolution()
        data class Blocked(val reason: String) : RoutingResolution()
    }

    sealed class AppPolicyResolution {
        data class Apply(val apps: ProviderApps) : AppPolicyResolution()
        data object UseUserSettings : AppPolicyResolution()
        data class Blocked(val reason: String) : AppPolicyResolution()
    }

    /**
     * Allocates two distinct random local loopback ports using [portSupplier].
     * Never falls back to fixed ports if allocation fails; throws [ManagedPolicyViolationException] instead.
     */
    fun allocateRandomLocalPorts(
        portSupplier: () -> Int,
        isPortUsable: (Int) -> Boolean = { it in 1..65535 },
        maxAttempts: Int = 32,
    ): LocalPortAllocation {
        fun nextPort(exclude: Int = -1): Int {
            var lastError: Throwable? = null
            repeat(maxAttempts) {
                val candidate = try {
                    portSupplier()
                } catch (e: Throwable) {
                    lastError = e
                    -1
                }
                if (candidate in 1..65535 && candidate != exclude && isPortUsable(candidate)) {
                    return candidate
                }
            }
            throw ManagedPolicyViolationException(
                "Unable to allocate a random local port safely",
                lastError,
            )
        }
        val socks = nextPort()
        val http = nextPort(exclude = socks)
        return LocalPortAllocation(socksPort = socks, httpPort = http)
    }

    /**
     * Enforces unconditional Provider Edition runtime locks on [settings]:
     * - Block QUIC enabled
     * - Bypass private ranges enabled (with default RFC1918/link-local/ULA ranges)
     * - HTTP proxy authentication enabled
     */
    fun enforceProviderSettings(settings: GeneratorSettings): GeneratorSettings = settings.copy(
        blockQuic = true,
        bypassLan = true,
        privateRanges = SettingsRegistry.DEFAULT_PRIVATE_RANGES,
        httpProxyAuth = true,
    )

    /**
     * Enforces unconditional Provider Edition build-context locks on [context]:
     * - Always allow insecure (`skipCert`) disabled
     * - Default uTLS fingerprint locked to default (`""`)
     * - System certificates for Xray (`xrayUseSystemCA`) disabled
     */
    fun enforceBuildContext(context: app.rawline.mobile.outbound.BuildContext): app.rawline.mobile.outbound.BuildContext =
        context.copy(
            skipCert = false,
            utlsFingerprint = "",
            xrayUseSystemCA = false,
        )

    /**
     * Enforces mandatory TUN, extended TUN0 protection, loopback binding, internal auth, and Provider Edition
     * network security locks on [settings] when connecting to a profile owned by a managed subscription.
     */
    fun enforceSettings(
        settings: GeneratorSettings,
        managed: Boolean,
        sdkInt: Int = 29,
    ): GeneratorSettings {
        if (!managed) return settings
        val disabledApiPort = if (settings.apiPort > 0) -settings.apiPort else settings.apiPort.takeIf { it < 0 } ?: -9091
        val disabledClashPort = if (settings.clashApiPort > 0) -settings.clashApiPort else settings.clashApiPort.takeIf { it < 0 } ?: -9090
        return enforceProviderSettings(settings).copy(
            vpnMode = true,
            rootMode = false,
            rootHideInterface = false,
            rootTproxy = false,
            rootVpnRedirect = false,
            killSwitch = false,
            enableTunRouting = true,
            blockUnownedTun = sdkInt >= 29,
            blockUnownedTunStrict = true,
            lanSharingEnabled = false,
            inboundAddress = SettingsRegistry.LOOPBACK_ADDRESS,
            mixedAuth = true,
            httpProxyEnabled = false,
            customInboundJson = "{\"inbounds\": []}",
            apiPort = disabledApiPort,
            clashApiEnabled = false,
            clashApiPort = disabledClashPort,
        )
    }

    /**
     * Resolves domain/IP routing with strict precedence and fail-closed validation in managed mode:
     * - Managed: provider routing ALWAYS beats group and global routes; ignoring/disabling/off is disallowed;
     *   missing or malformed provider routing returns [RoutingResolution.Blocked] (never falls back to client routing).
     * - Unmanaged: preserves existing Rawline precedence (group route > provider route > global route).
     */
    fun resolveRouting(
        group: ProxyGroup?,
        groupRoute: RouteProfile,
        globalRoute: RouteProfile,
    ): RoutingResolution {
        val options = group?.subOptions
        if (SubscriptionAccessPolicy.isManaged(group)) {
            val provider = options?.routingProvider.orEmpty().trim()
            val rawRouting = options?.providerRouting.orEmpty().trim()
            if (provider.isEmpty() || rawRouting.isEmpty() || rawRouting.equals("off", ignoreCase = true)) {
                return RoutingResolution.Blocked(
                    "Provider routing policy is missing or disabled for managed subscription"
                )
            }
            val document = JsonInput.parseObjectOrNull(rawRouting)
                ?: return RoutingResolution.Blocked(
                    "Provider routing policy is malformed for managed subscription"
                )
            val built = runCatching { ProviderRouting.profile(document, provider) }
                .getOrElse { err ->
                    return RoutingResolution.Blocked(
                        "Provider routing policy could not be validated: ${err.message ?: "invalid policy"}"
                    )
                }
            return RoutingResolution.Provider(built, provider, document)
        }

        // Unmanaged: preserve upstream precedence.
        val chosenGroupRoute = groupRoute.takeIf { it.id != globalRoute.id && !it.is_raw }
        if (chosenGroupRoute != null) return RoutingResolution.GroupOverride(chosenGroupRoute.copy())
        val bound = options?.takeIf { it.routingProvider.isNotBlank() && it.providerRoutingEnabled }
        if (bound != null) {
            if (bound.providerRouting == "off") {
                return RoutingResolution.ProviderOff(RouteProfile.defaultProfile())
            }
            val doc = JsonInput.parseObjectOrNull(bound.providerRouting) ?: JsonObject()
            return RoutingResolution.Provider(
                ProviderRouting.profile(doc, bound.routingProvider),
                bound.routingProvider,
                doc,
            )
        }
        return RoutingResolution.Global(globalRoute.copy())
    }

    /**
     * Resolves per-app proxy policy:
     * - Managed: provider app policy overrides user per-app settings unconditionally (ignoring `providerIgnoreImport`).
     *   If stored policy JSON is corrupt or a required app policy failed validation with no last-known-good value,
     *   returns [AppPolicyResolution.Blocked] rather than silently falling back to user selections.
     * - Unmanaged: preserves upstream behavior.
     */
    fun resolveAppPolicy(group: ProxyGroup?): AppPolicyResolution {
        val options = group?.subOptions ?: return AppPolicyResolution.UseUserSettings
        if (SubscriptionAccessPolicy.isManaged(group)) {
            val raw = options.providerApps.trim()
            if (raw.isNotEmpty()) {
                val parsed = ProviderApps.fromJson(raw)
                if (parsed == null || (!parsed.off && parsed.packages.isEmpty())) {
                    return AppPolicyResolution.Blocked(
                        "Provider per-app routing policy is invalid for managed subscription"
                    )
                }
                return AppPolicyResolution.Apply(parsed)
            }
            if (options.appPolicyRequired || options.appPolicyState == ManagedPolicyState.INVALID.wire) {
                return AppPolicyResolution.Blocked(
                    "Required provider per-app routing policy is missing or invalid"
                )
            }
            return AppPolicyResolution.UseUserSettings
        }

        if (options.providerIgnoreImport) return AppPolicyResolution.UseUserSettings
        val parsed = options.providerApps.takeIf { it.isNotBlank() }?.let(ProviderApps::fromJson)
        return if (parsed != null) AppPolicyResolution.Apply(parsed) else AppPolicyResolution.UseUserSettings
    }

    /**
     * Resolves the RouteSource UI/status summary with managed precedence so managed groups always
     * report provider-locked routing even if a legacy group route_id existed before activation.
     */
    fun resolveRouteSource(
        group: ProxyGroup?,
        globalName: String,
        groupOwnRouteName: String?,
    ): RouteSource.Info {
        if (group == null) return RouteSource.Info(RouteSource.Kind.CLIENT, globalName, null)
        val options = group.subOptions
        if (SubscriptionAccessPolicy.isManaged(group)) {
            val apps = options.providerApps.takeIf { it.isNotBlank() }?.let(ProviderApps::fromJson)
            val provider = options.routingProvider.ifBlank { "Provider" }
            val name = JsonInput.parseObjectOrNull(options.providerRouting)?.string("Name").orEmpty()
            return RouteSource.Info(RouteSource.Kind.PROVIDER, name.ifBlank { provider }, apps)
        }
        val apps = options.takeUnless { it.providerIgnoreImport || !it.providerRoutingEnabled }
            ?.providerApps?.let(ProviderApps::fromJson)
        if (groupOwnRouteName != null) return RouteSource.Info(RouteSource.Kind.GROUP, groupOwnRouteName, apps)
        return RouteSource.kind(options.routingProvider, options.providerRoutingEnabled, options.providerRouting, globalName, apps)
    }

    /** True when the effective security policy requires TUN mode and random local ports to be locked ON. */
    fun requiresLockedSecurity(group: ProxyGroup?): Boolean = SubscriptionAccessPolicy.isManaged(group)

    /** Kill switch is force-disabled while a provider-managed subscription is active. */
    fun effectiveKillSwitch(userEnabled: Boolean, managed: Boolean): Boolean = userEnabled && !managed
}
