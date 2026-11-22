package app.rawline.mobile.policy

import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.SubscriptionOptions

/**
 * Centralized business-logic access control for provider-managed subscriptions (`hide-url: 1`).
 *
 * All UI and non-UI disclosure, editing, sharing, QR, clipboard, file export, group transfer,
 * backup/WebDAV, and log export pathways must consult this policy rather than relying on UI hiding alone.
 *
 * Security boundary: this policy protects against ordinary application-supported disclosure and export
 * paths. Because the client must hold connection parameters locally to establish tunnels, it does not
 * claim cryptographic secrecy or DRM against a device owner with root access, instrumentation, modified
 * binaries, or memory inspection.
 */
object SubscriptionAccessPolicy {

    /** True iff [group] is a provider-managed subscription (`hide-url: 1`). */
    fun isManaged(group: ProxyGroup?): Boolean = group != null && group.isManaged

    /** Raw subscription URL may be displayed to the user. */
    fun canViewSubscriptionUrl(group: ProxyGroup?): Boolean = !isManaged(group)

    /** Subscription URL may be modified or cleared by the user. */
    fun canEditSubscriptionUrl(group: ProxyGroup?): Boolean = !isManaged(group)

    /** Subscription URL may be copied to clipboard, turned into a QR code, or shared. */
    fun canCopyOrShareSubscriptionUrl(group: ProxyGroup?): Boolean = !isManaged(group)

    /**
     * Resolves an optional browser link for the subscription info card:
     * for managed subscriptions, ONLY an explicit `Profile-Web-Page-Url` ([webUrl]) is allowed —
     * never fall back to `group.url`.
     */
    fun browserInfoUrl(group: ProxyGroup?, webUrl: String?): String? {
        val explicit = webUrl?.trim().orEmpty()
        if (explicit.isNotEmpty()) return explicit
        if (isManaged(group)) return null
        return group?.url?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** Server configuration details (endpoint, credentials, parameters, raw JSON) may be viewed. */
    fun canViewServerConfig(group: ProxyGroup?): Boolean = !isManaged(group)

    /** Server configuration may be opened or modified in profile / JSON editors. */
    fun canEditServerConfig(group: ProxyGroup?): Boolean {
        if (isManaged(group)) return false
        if (group?.isSubscription == true && group.subOptions.hideServerSettings) return false
        return true
    }

    /** Server links, raw JSON, or generated core configs may be copied, shared, QR-encoded, or exported to files. */
    fun canExportServerConfig(group: ProxyGroup?): Boolean = !isManaged(group)

    /** Alias for clipboard/QR/share sheet export actions on a server. */
    fun canCopyOrShareServer(group: ProxyGroup?): Boolean = !isManaged(group)

    /** Raw server host:port address may be rendered on profile cards or search results. */
    fun canShowServerAddress(group: ProxyGroup?): Boolean = !isManaged(group)

    /** Profile search may inspect raw server host:port address (false = search by display name only). */
    fun canSearchServerAddress(group: ProxyGroup?): Boolean = !isManaged(group)

    /** Moving profiles between [sourceGroup] and [targetGroup] is blocked if either side is managed. */
    fun canMoveProfileBetweenGroups(sourceGroup: ProxyGroup?, targetGroup: ProxyGroup?): Boolean =
        !isManaged(sourceGroup) && !isManaged(targetGroup)

    /** Provider routing toggles, profile selection, ignore-import, and rule editing are locked in managed mode. */
    fun canModifyProviderRouting(group: ProxyGroup?): Boolean = !isManaged(group)

    /** Per-app proxy settings for this group are locked when managed mode is active. */
    fun canModifyProviderApps(group: ProxyGroup?): Boolean = !isManaged(group)

    /** Group-level route profile or front/landing proxy overrides are locked in managed mode. */
    fun canEditGroupRoutingOverrides(group: ProxyGroup?): Boolean = !isManaged(group)

    /** Group and its profiles may be serialized into `.rwlbackup` local or WebDAV backups. */
    fun canIncludeGroupInBackup(group: ProxyGroup?): Boolean = !isManaged(group)

    /**
     * SQLite-level check for backup export/restore without constructing Room entities.
     * Durable [providerManaged] column is primary; malformed JSON fails closed.
     */
    fun canIncludeGroupInBackup(
        url: String?,
        subOptionsJson: String?,
        providerManaged: Boolean = false,
    ): Boolean {
        if (providerManaged) return false
        val raw = subOptionsJson?.trim().orEmpty()
        if (raw.isEmpty() || raw == "{}") return true
        val parsed = app.rawline.mobile.outbound.json.JsonInput.parseObjectOrNull(raw)
            ?: return false // Fail closed: never export a group whose policy JSON is corrupt.
        return !SubscriptionOptions.fromJson(parsed).managedByProvider
    }

    /** True when a SQLite group row must be treated as provider-managed (durable column primary, corrupt JSON fail-closed). */
    fun isManagedRow(url: String?, subOptionsJson: String?, providerManaged: Boolean): Boolean =
        !canIncludeGroupInBackup(url, subOptionsJson, providerManaged)

    /** Central guard throwing [SecurityException] if an export/disclosure operation targets a managed group. */
    fun requireExportAllowed(group: ProxyGroup?, operation: String = "export") {
        if (isManaged(group)) {
            throw SecurityException("Managed by provider: $operation is not allowed")
        }
    }

    /** Central guard throwing [SecurityException] if editing a managed server is attempted. */
    fun requireEditAllowed(group: ProxyGroup?, operation: String = "edit") {
        if (!canEditServerConfig(group)) {
            throw SecurityException("Managed by provider: $operation is not allowed")
        }
    }

    /** Central guard throwing [SecurityException] if transferring a profile across a managed boundary is attempted. */
    fun requireMoveAllowed(sourceGroup: ProxyGroup?, targetGroup: ProxyGroup?) {
        if (!canMoveProfileBetweenGroups(sourceGroup, targetGroup)) {
            throw SecurityException("Managed by provider: moving profiles across managed groups is not allowed")
        }
    }

    /** Filters out any profile belonging to a managed group (e.g., for bulk JSON copy or relay hash tools). */
    fun filterExportableProfiles(
        profiles: List<ProxyEntity>,
        groupLookup: (Long) -> ProxyGroup?,
    ): List<ProxyEntity> = profiles.filter { canExportServerConfig(groupLookup(it.groupId)) }

    /** When any managed subscription is present, exported logs must always redact URLs and secrets. */
    fun shouldForceLogRedaction(groups: Collection<ProxyGroup>): Boolean = groups.any(::isManaged)
}
