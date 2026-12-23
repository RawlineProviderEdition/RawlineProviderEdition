package app.rawline.mobile.policy

import app.rawline.mobile.database.SubscriptionOptions
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Validation state of a persisted provider policy for a managed subscription. */
enum class ManagedPolicyState(val wire: String) {
    NONE(""),
    PENDING("pending"),
    VALID("valid"),
    INVALID("invalid");

    companion object {
        fun of(wire: String?): ManagedPolicyState =
            entries.firstOrNull { it.wire == wire } ?: NONE
    }
}

/**
 * Per-subscription provider-controlled managed policy helpers:
 * - Case-insensitive `hide-url: 1` header parsing.
 * - Sticky non-downgrading managed activation across refreshes and restarts.
 * - SHA-256 policy digests and safe error redaction.
 * - Startup refresh deduplication across rapid repeated app launches.
 */
object ManagedSubscriptionPolicy {

    const val HEADER_HIDE_URL = "hide-url"

    private val URL_PATTERN = Regex("""[A-Za-z][A-Za-z0-9+.\-]*://[^\s"'<>]+""")

    /** Strictly accepts `"1"` (ignoring surrounding whitespace); rejects `"0"`, `"true"`, empty, etc. */
    fun isHideUrlEnabled(rawValue: String?): Boolean = rawValue?.trim() == "1"

    /** Reads `hide-url` from a case-insensitive header accessor (e.g. OkHttp `Headers::get`). */
    fun readHideUrl(header: (String) -> String): Boolean = isHideUrlEnabled(header(HEADER_HIDE_URL))

    /** Case-insensitive `hide-url` lookup over an arbitrary header map. */
    fun parseHideUrlHeader(headers: Map<String, String>): Boolean {
        val value = headers.entries.firstOrNull { it.key.equals(HEADER_HIDE_URL, ignoreCase = true) }?.value
        return isHideUrlEnabled(value)
    }

    /**
     * Applies `hide-url: 1` activation to [options] without ever downgrading an already-managed subscription.
     * Returns whether managed mode is active after this transition.
     */
    fun applyHideUrlHeader(options: SubscriptionOptions, hideUrlEnabled: Boolean, nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean {
        if (hideUrlEnabled) {
            options.managedByProvider = true
            options.hideUrlAccepted = true
            if (options.policyState.isEmpty()) {
                options.policyState = ManagedPolicyState.PENDING.wire
            }
            if (options.policyUpdatedAt <= 0L) {
                options.policyUpdatedAt = nowSeconds
            }
        }
        if (options.managedByProvider) {
            enforceManagedInvariants(options)
        }
        return options.managedByProvider
    }

    /** Enforces non-negotiable subscription-option invariants while managed mode is active. */
    fun enforceManagedInvariants(options: SubscriptionOptions) {
        if (!options.managedByProvider) return
        options.hideServerSettings = true
        options.providerRoutingEnabled = true
        options.providerIgnoreImport = false
        options.providerRoutingManual = false
        options.allowInsecureRequests = false
        options.routeProfileId = -1L
    }

    /** Copies all provider-owned policy fields from [source] onto [target] (used when saving harmless group edits). */
    fun preserveProviderPolicy(source: SubscriptionOptions, target: SubscriptionOptions) {
        target.routingProvider = source.routingProvider
        target.providerRoutingEnabled = source.providerRoutingEnabled
        target.providerRoutingManual = source.providerRoutingManual
        target.providerRouting = source.providerRouting
        target.providerRoutingProfiles = source.providerRoutingProfiles
        target.providerIgnoreImport = source.providerIgnoreImport
        target.providerApps = source.providerApps
        target.managedByProvider = source.managedByProvider
        target.hideUrlAccepted = source.hideUrlAccepted
        target.policyHash = source.policyHash
        target.policyUpdatedAt = source.policyUpdatedAt
        target.policyState = source.policyState
        target.appPolicyRequired = source.appPolicyRequired
        target.appPolicyState = source.appPolicyState
        target.serverAddressResolveEnabled = source.serverAddressResolveEnabled
        target.serverAddressResolveDnsDomain = source.serverAddressResolveDnsDomain
        target.serverAddressResolveDnsIp = source.serverAddressResolveDnsIp
        if (target.managedByProvider) enforceManagedInvariants(target)
    }

    /** Deterministic SHA-256 hex digest of the stored provider routing + app policy state. */
    fun policyDigest(routingProvider: String, providerRouting: String, providerApps: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(routingProvider.toByteArray(Charsets.UTF_8))
        md.update(0)
        md.update(providerRouting.toByteArray(Charsets.UTF_8))
        md.update(0)
        md.update(providerApps.toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Removes raw URLs (especially a managed subscription URL) from user-facing or logged error strings. */
    fun sanitizeErrorMessage(text: String, managedUrl: String = ""): String {
        var out = text
        if (managedUrl.isNotBlank()) {
            out = out.replace(managedUrl, "[redacted]")
        }
        out = URL_PATTERN.replace(out, "[redacted-url]")
        return out
    }
}

/**
 * Prevents duplicate subscription refresh bursts when the application is opened repeatedly in quick succession.
 * Tracks per-group in-flight/cooldown timestamps using an injectable clock for deterministic unit tests.
 */
class StartupRefreshDeduplicator(
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val lastTriggered = ConcurrentHashMap<Long, Long>()

    /** Returns the subset of [groupIds] eligible for a startup refresh right now and marks them triggered. */
    fun filterEligible(groupIds: List<Long>): List<Long> {
        val now = clockMs()
        val eligible = ArrayList<Long>(groupIds.size)
        for (gid in groupIds.distinct()) {
            var accepted = false
            lastTriggered.compute(gid) { _, prev ->
                if (prev == null || now - prev >= cooldownMs) {
                    accepted = true
                    now
                } else {
                    prev
                }
            }
            if (accepted) eligible.add(gid)
        }
        return eligible
    }

    /** Clears recorded timestamps (used in tests or explicit resets). */
    fun reset() = lastTriggered.clear()

    companion object {
        const val DEFAULT_COOLDOWN_MS = 30_000L
    }
}
