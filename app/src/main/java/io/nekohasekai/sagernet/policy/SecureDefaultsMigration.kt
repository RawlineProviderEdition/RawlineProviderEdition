package app.rawline.mobile.policy

import app.rawline.mobile.database.SettingsRegistry

/**
 * One-time versioned migration for the secure defaults:
 * - TUN routing: enabled
 * - Extended TUN0 protection (and parent unowned TUN protection): enabled
 * - Random local port: enabled
 * - Refresh subscriptions on open: enabled
 * - Use server-provided refresh interval (`sub_server_interval` & `sub_respect_server_interval`): enabled
 * - sing-box API (`core_box_api_port`): disabled (`-9091`)
 *
 * On fresh installs, the registry defaults apply directly and the migration markers are recorded.
 * On existing installs upgrading from an older version, explicitly saved user choices are preserved,
 * while unset keys adopt the new secure defaults without clobbering future user changes.
 */
object SecureDefaultsMigration {

    const val MIGRATION_MARKER = "secure_defaults_v1_migrated"
    const val LEGACY_TUN_MIGRATION_MARKER = "tun_protection_modes_v1_migrated"

    /** Keys whose secure default changed in this release, mapped to their encoded secure default. */
    val SECURE_DEFAULTS: Map<String, String> = linkedMapOf(
        SettingsRegistry.ENABLE_TUN_ROUTING.key to SettingsRegistry.ENABLE_TUN_ROUTING.encode(true),
        SettingsRegistry.BLOCK_UNOWNED_TUN.key to SettingsRegistry.BLOCK_UNOWNED_TUN.encode(true),
        SettingsRegistry.BLOCK_UNOWNED_TUN_STRICT.key to SettingsRegistry.BLOCK_UNOWNED_TUN_STRICT.encode(true),
        SettingsRegistry.RANDOM_INBOUND_PORT.key to SettingsRegistry.RANDOM_INBOUND_PORT.encode(true),
        SettingsRegistry.SUB_UPDATE_ON_OPEN.key to SettingsRegistry.SUB_UPDATE_ON_OPEN.encode(true),
        SettingsRegistry.SUB_SERVER_INTERVAL.key to SettingsRegistry.SUB_SERVER_INTERVAL.encode(true),
        SettingsRegistry.SUB_RESPECT_SERVER_INTERVAL.key to SettingsRegistry.SUB_RESPECT_SERVER_INTERVAL.encode(true),
        SettingsRegistry.CORE_BOX_API_PORT.key to SettingsRegistry.CORE_BOX_API_PORT.encode(-9091),
    )

    /**
     * Runs once per install. Pure and idempotent so it can be verified directly in unit tests.
     *
     * @param contains checks whether a setting key is explicitly persisted in the store.
     * @param getRaw reads the raw string value for a key, or null if absent.
     * @param putAll atomically writes the resulting key-value map to the store.
     * @param isExistingInstall true when upgrading an install that already has stored user settings.
     * @return true if the migration ran on this call, false if it had already run.
     */
    fun run(
        contains: (String) -> Boolean,
        getRaw: (String) -> String?,
        putAll: (Map<String, String>) -> Unit,
        isExistingInstall: Boolean,
    ): Boolean {
        if (getRaw(MIGRATION_MARKER) == "true") return false

        val updates = LinkedHashMap<String, String>()
        if (!isExistingInstall) {
            // Fresh install: commit secure defaults and both markers atomically so legacy migrations never reset strict mode.
            updates.putAll(SECURE_DEFAULTS)
        } else {
            // Upgrade from an older version: preserve every key the user explicitly stored;
            // only apply secure defaults to keys that were never explicitly written.
            for ((key, defaultEncoded) in SECURE_DEFAULTS) {
                if (!contains(key)) {
                    updates[key] = defaultEncoded
                }
            }
        }
        updates[LEGACY_TUN_MIGRATION_MARKER] = "true"
        updates[MIGRATION_MARKER] = "true"
        putAll(updates)
        return true
    }
}
