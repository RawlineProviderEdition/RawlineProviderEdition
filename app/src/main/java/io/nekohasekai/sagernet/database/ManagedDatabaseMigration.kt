package app.rawline.mobile.database

import androidx.sqlite.db.SupportSQLiteDatabase
import app.rawline.mobile.outbound.json.JsonInput

/**
 * Room schema 18 -> 19 migration adding durable `groups.provider_managed INTEGER NOT NULL DEFAULT 0`.
 *
 * Pure classification logic is separated from SQLite execution so both the backfill rules and SQL
 * migration path are exhaustively unit-testable.
 */
object ManagedDatabaseMigration {

    const val COLUMN_PROVIDER_MANAGED = "provider_managed"

    data class LegacyGroupRow(
        val id: Long,
        val url: String?,
        val subOptionsJson: String?,
        val providerManaged: Boolean = false,
    )

    /**
     * Determines the migrated durable `provider_managed` state for a group row:
     * - Already-populated `provider_managed = 1` is never downgraded to `0`.
     * - Empty / blank / `{}` legacy `sub_options_json` remains unmanaged (`false`).
     * - Valid legacy JSON backfills from `managed_by_provider`.
     * - Malformed non-empty JSON fails conservatively (`true`) so damaged metadata can never downgrade a managed group.
     */
    fun classifyLegacyProviderManaged(
        url: String?,
        subOptionsJson: String?,
        existingProviderManaged: Boolean = false,
    ): Boolean {
        if (existingProviderManaged) return true
        val raw = subOptionsJson?.trim().orEmpty()
        if (raw.isEmpty() || raw == "{}") return false
        val parsed = JsonInput.parseObjectOrNull(raw)
            ?: return true // Conservative managed classification on corrupt legacy JSON.
        return SubscriptionOptions.fromJson(parsed).managedByProvider
    }

    /** Computes durable `provider_managed` targets for a snapshot of group rows. */
    fun computeBackfill(rows: List<LegacyGroupRow>): Map<Long, Boolean> =
        rows.associate { row ->
            row.id to classifyLegacyProviderManaged(row.url, row.subOptionsJson, row.providerManaged)
        }

    /**
     * Executes schema migration 18 -> 19 within Room's migration transaction:
     * 1. Adds `groups.provider_managed INTEGER NOT NULL DEFAULT 0` if not already present.
     * 2. Backfills `provider_managed = 1` for every legacy managed or malformed-JSON group.
     * 3. Never overwrites an already-1 `provider_managed` value with `0`.
     */
    fun migrate18To19(db: SupportSQLiteDatabase) {
        var hasColumn = false
        db.query("PRAGMA table_info(`groups`)").use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (nameIdx >= 0 && c.getString(nameIdx) == COLUMN_PROVIDER_MANAGED) {
                    hasColumn = true
                    break
                }
            }
        }
        if (!hasColumn) {
            db.execSQL("ALTER TABLE `groups` ADD COLUMN `provider_managed` INTEGER NOT NULL DEFAULT 0")
        }

        val toPromote = ArrayList<Long>()
        db.query("SELECT `id`, `url`, `sub_options_json`, `provider_managed` FROM `groups`").use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val url = if (c.isNull(1)) null else c.getString(1)
                val subOptionsJson = if (c.isNull(2)) null else c.getString(2)
                val existing = !c.isNull(3) && c.getLong(3) != 0L
                if (!existing && classifyLegacyProviderManaged(url, subOptionsJson, existingProviderManaged = false)) {
                    toPromote.add(id)
                }
            }
        }
        if (toPromote.isNotEmpty()) {
            db.compileStatement("UPDATE `groups` SET `provider_managed` = 1 WHERE `id` = ?").use { stmt ->
                for (id in toPromote) {
                    stmt.clearBindings()
                    stmt.bindLong(1, id)
                    stmt.executeUpdateDelete()
                }
            }
        }
    }

    /** Idempotently adds upstream 1.1.7's `profiles.service_checks` column when absent. */
    fun ensureServiceChecksColumn(db: SupportSQLiteDatabase) {
        var hasColumn = false
        db.query("PRAGMA table_info(`profiles`)").use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (nameIdx >= 0 && c.getString(nameIdx) == "service_checks") {
                    hasColumn = true
                    break
                }
            }
        }
        if (!hasColumn) {
            db.execSQL("ALTER TABLE `profiles` ADD COLUMN `service_checks` TEXT NOT NULL DEFAULT ''")
        }
    }

    /**
     * Reconciles schema 19 -> 20 after both Provider Edition (added `groups.provider_managed`) and upstream
     * 1.1.7 (added `profiles.service_checks`) independently used schema version 19.
     */
    fun migrate19To20(db: SupportSQLiteDatabase) {
        migrate18To19(db)
        ensureServiceChecksColumn(db)
    }

    /** Idempotently adds upstream 1.2.9's `profiles.endpoint_json` column when absent. */
    fun ensureEndpointJsonColumn(db: SupportSQLiteDatabase) {
        var hasColumn = false
        db.query("PRAGMA table_info(`profiles`)").use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (nameIdx >= 0 && c.getString(nameIdx) == "endpoint_json") {
                    hasColumn = true
                    break
                }
            }
        }
        if (!hasColumn) {
            db.execSQL("ALTER TABLE `profiles` ADD COLUMN `endpoint_json` TEXT NOT NULL DEFAULT '{}'")
        }
    }

    /**
     * Reconciles schema 20 -> 21 after both Provider Edition (v1.2.6 reconciliation) and upstream 1.2.9
     * (adding `profiles.endpoint_json` and the IP list / scanner tables) independently used schema version 20.
     */
    fun migrate20To21(db: SupportSQLiteDatabase) {
        migrate19To20(db)
        ensureEndpointJsonColumn(db)
        IpListSchema.create(db)
    }
}
