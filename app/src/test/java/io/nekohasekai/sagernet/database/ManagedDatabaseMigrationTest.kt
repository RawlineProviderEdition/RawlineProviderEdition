package app.rawline.mobile.database

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteStatement
import app.rawline.mobile.database.backup.ManagedBackupPolicy
import app.rawline.mobile.database.backup.SqlTable
import app.rawline.mobile.group.ProviderRouteStore
import app.rawline.mobile.policy.SubscriptionAccessPolicy
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class ManagedDatabaseMigrationTest {

    private fun fakeCursor(columnNames: Array<String>, data: List<Array<Any?>>): Cursor {
        var idx = -1
        return Proxy.newProxyInstance(
            Cursor::class.java.classLoader,
            arrayOf(Cursor::class.java),
        ) { _, method, args ->
            when (method.name) {
                "moveToNext" -> { idx++; idx < data.size }
                "getColumnIndex" -> columnNames.indexOf(args[0] as String)
                "isNull" -> data[idx][args[0] as Int] == null
                "getLong" -> (data[idx][args[0] as Int] as Number).toLong()
                "getString" -> data[idx][args[0] as Int] as? String
                "close" -> null
                else -> null
            }
        } as Cursor
    }

    @Test
    fun freshGroupDefaultsToUnmanaged() {
        val group = ProxyGroup(id = 1L, name = "Default", url = "https://example.org/sub")
        assertFalse(group.providerManaged)
        assertFalse(group.subOptions.managedByProvider)
        assertFalse(group.isManaged)
    }

    @Test
    fun backfillClassifiesLegacyManagedUnmanagedCorruptAndNeverDowngrades() {
        val managedJson = SubscriptionOptions(managedByProvider = true, hideUrlAccepted = true).toJsonString()
        val normalJson = SubscriptionOptions(managedByProvider = false).toJsonString()

        val result = ManagedDatabaseMigration.computeBackfill(
            listOf(
                ManagedDatabaseMigration.LegacyGroupRow(id = 1L, url = "", subOptionsJson = "{}", providerManaged = false),
                ManagedDatabaseMigration.LegacyGroupRow(id = 2L, url = "https://normal.example/sub", subOptionsJson = normalJson, providerManaged = false),
                ManagedDatabaseMigration.LegacyGroupRow(id = 3L, url = "https://provider.example/sub", subOptionsJson = managedJson, providerManaged = false),
                ManagedDatabaseMigration.LegacyGroupRow(id = 4L, url = "https://broken.example/sub", subOptionsJson = "{corrupted-json", providerManaged = false),
                ManagedDatabaseMigration.LegacyGroupRow(id = 5L, url = "https://already.example/sub", subOptionsJson = "{}", providerManaged = true),
            )
        )

        assertEquals(false, result[1L])
        assertEquals(false, result[2L])
        assertEquals(true, result[3L])
        assertEquals(true, result[4L]) // Corrupted legacy JSON fails conservatively to managed.
        assertEquals(true, result[5L]) // Existing provider_managed=1 is NEVER downgraded to 0.
    }

    @Test
    fun migration18To19And19To20ExecuteAlterTableBackfillAndReconcileServiceChecks() {
        val groupColumns = mutableListOf("id", "url", "sub_options_json")
        val profileColumns = mutableListOf("id", "gid", "name")
        data class Row(val id: Long, val url: String, val subOptionsJson: String, var providerManaged: Long)
        val rows = mutableListOf(
            Row(1L, "", "{}", 0L),
            Row(2L, "https://normal.example/sub", SubscriptionOptions(managedByProvider = false).toJsonString(), 0L),
            Row(3L, "https://managed.example/sub", SubscriptionOptions(managedByProvider = true, hideUrlAccepted = true).toJsonString(), 0L),
            Row(4L, "https://corrupt.example/sub", "{not-valid-json", 0L),
        )
        val executedSql = mutableListOf<String>()

        fun createFakeDb(): SupportSQLiteDatabase {
            return Proxy.newProxyInstance(
                SupportSQLiteDatabase::class.java.classLoader,
                arrayOf(SupportSQLiteDatabase::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "query" -> {
                        val sql = args[0] as String
                        when {
                            sql == "PRAGMA table_info(`groups`)" -> fakeCursor(
                                arrayOf("cid", "name", "type"),
                                groupColumns.mapIndexed { i, col -> arrayOf<Any?>(i, col, "TEXT") },
                            )
                            sql == "PRAGMA table_info(`profiles`)" -> fakeCursor(
                                arrayOf("cid", "name", "type"),
                                profileColumns.mapIndexed { i, col -> arrayOf<Any?>(i, col, "TEXT") },
                            )
                            sql.startsWith("SELECT `id`, `url`, `sub_options_json`, `provider_managed`") -> fakeCursor(
                                arrayOf("id", "url", "sub_options_json", "provider_managed"),
                                rows.map { r -> arrayOf<Any?>(r.id, r.url, r.subOptionsJson, r.providerManaged) },
                            )
                            else -> error("Unexpected query: $sql")
                        }
                    }
                    "execSQL" -> {
                        val sql = args[0] as String
                        executedSql.add(sql)
                        if (sql.contains("ADD COLUMN `provider_managed`")) {
                            groupColumns.add("provider_managed")
                        }
                        if (sql.contains("ADD COLUMN `service_checks`")) {
                            profileColumns.add("service_checks")
                        }
                        null
                    }
                    "compileStatement" -> {
                        var boundId = -1L
                        Proxy.newProxyInstance(
                            SupportSQLiteStatement::class.java.classLoader,
                            arrayOf(SupportSQLiteStatement::class.java),
                        ) { _, stmtMethod, stmtArgs ->
                            when (stmtMethod.name) {
                                "clearBindings" -> { boundId = -1L; null }
                                "bindLong" -> { boundId = stmtArgs[1] as Long; null }
                                "executeUpdateDelete" -> {
                                    val target = rows.firstOrNull { it.id == boundId }
                                    if (target != null) { target.providerManaged = 1L; 1 } else 0
                                }
                                "close" -> null
                                else -> null
                            }
                        }
                    }
                    else -> null
                }
            } as SupportSQLiteDatabase
        }

        val db = createFakeDb()
        SagerDatabase.MIGRATION_18_19.migrate(db)

        assertTrue("Migration must add provider_managed column", executedSql.any { it.contains("ADD COLUMN `provider_managed` INTEGER NOT NULL DEFAULT 0") })
        assertTrue("Migration must add service_checks column", executedSql.any { it.contains("ADD COLUMN `service_checks` TEXT NOT NULL DEFAULT ''") })
        assertEquals(0L, rows.first { it.id == 1L }.providerManaged)
        assertEquals(0L, rows.first { it.id == 2L }.providerManaged)
        assertEquals(1L, rows.first { it.id == 3L }.providerManaged)
        assertEquals(1L, rows.first { it.id == 4L }.providerManaged)

        // Running 19 -> 20 idempotently when columns already exist must NOT fail or downgrade row 3 even if JSON is wiped.
        val countBefore = executedSql.size
        rows.first { it.id == 3L }.let { r -> rows[rows.indexOf(r)] = r.copy(subOptionsJson = "{}") }
        SagerDatabase.MIGRATION_19_20.migrate(db)
        assertEquals(countBefore, executedSql.size)
        assertEquals(1L, rows.first { it.id == 3L }.providerManaged)

        // Existing Provider Edition v19 DB (has provider_managed, missing service_checks) adds only service_checks.
        profileColumns.remove("service_checks")
        SagerDatabase.MIGRATION_19_20.migrate(db)
        assertTrue(profileColumns.contains("service_checks"))
        assertEquals(1, executedSql.count { it.contains("ADD COLUMN `provider_managed`") })
        assertEquals(2, executedSql.count { it.contains("ADD COLUMN `service_checks`") })
    }

    @Test
    fun durableProviderManagedPersistsEvenWhenSubOptionsJsonIsEmptyOrCorrupted() {
        // Simulates reload after process restart where durable column is 1 even if JSON is empty.
        val reloaded = ProxyGroup(
            id = 10L,
            name = "Provider Sub",
            url = "https://provider.example/sub/token",
            providerManaged = true,
            subOptions = SubscriptionOptions.parse("{}"),
        )
        assertTrue(reloaded.isManaged)
        assertTrue(SubscriptionAccessPolicy.isManaged(reloaded))
        assertFalse(SubscriptionAccessPolicy.canIncludeGroupInBackup(reloaded.url, "{}", providerManaged = true))

        // Corrupt JSON on a subscription fails closed even if durable column was 0.
        val parsedCorrupt = SubscriptionOptions.parse("{broken-json")
        assertTrue(parsedCorrupt.parseCorrupted)
        val corruptGroup = ProxyGroup(
            id = 11L,
            name = "Damaged Sub",
            url = "https://provider.example/sub",
            providerManaged = false,
            subOptions = parsedCorrupt,
        )
        assertTrue(corruptGroup.isManaged)
        assertFalse(SubscriptionAccessPolicy.canIncludeGroupInBackup(corruptGroup.url, "{broken-json", providerManaged = false))
    }

    @Test
    fun atomicManagedLatchPersistsDurableFlagAndAbortsImportOnPersistenceFailure() {
        val stored = ProxyGroup(
            id = 20L,
            name = "Incoming",
            url = "https://provider.example/sub/secret",
            providerManaged = false,
            subOptions = SubscriptionOptions(managedByProvider = false),
        )
        var afterCommitCount = 0

        // Persistence failure (write returns 0) throws and NEVER runs onAfterCommit.
        val failed = runCatching {
            ProviderRouteStore.latchManagedAtomically(
                gid = 20L,
                hideUrl = true,
                nowSeconds = 1000L,
                runTransaction = { block -> block() },
                readGroup = { stored.copy() },
                writeGroup = { 0 },
                onAfterCommit = { afterCommitCount++ },
            )
        }
        assertTrue("Write failure must abort transaction", failed.isFailure)
        assertEquals(0, afterCommitCount)

        // Successful persistence sets durable providerManaged = true and clears overrides atomically.
        var committed: ProxyGroup? = null
        val latched = ProviderRouteStore.latchManagedAtomically(
            gid = 20L,
            hideUrl = true,
            nowSeconds = 1000L,
            runTransaction = { block -> block() },
            readGroup = { stored.copy().apply { routeId = 5L; frontProxyId = 6L; landingProxyId = 7L; importSubRoute = true } },
            writeGroup = { committed = it; 1 },
            onAfterCommit = { afterCommitCount++ },
        )
        assertTrue(latched)
        assertEquals(1, afterCommitCount)
        assertNotNull(committed)
        assertTrue(committed!!.providerManaged)
        assertTrue(committed!!.subOptions.managedByProvider)
        assertEquals(-1L, committed!!.routeId)
        assertEquals(-1L, committed!!.frontProxyId)
        assertEquals(7L, committed!!.landingProxyId)
        assertFalse(committed!!.importSubRoute)

        // Subsequent refresh without hide-url (hideUrl = false) MUST NOT downgrade durable providerManaged.
        var afterRefresh: ProxyGroup? = null
        val stillManaged = ProviderRouteStore.latchManagedAtomically(
            gid = 20L,
            hideUrl = false,
            nowSeconds = 2000L,
            runTransaction = { block -> block() },
            readGroup = { committed!!.copy() },
            writeGroup = { afterRefresh = it; 1 },
        )
        assertTrue(stillManaged)
        assertTrue(afterRefresh!!.providerManaged)
        assertTrue(afterRefresh!!.subOptions.managedByProvider)
    }

    @Test
    fun backupExportAndRestoreHonorDurableProviderManagedColumnEvenWithEmptyJson() {
        val excluded = ManagedBackupPolicy.findManagedGroupIdsFromRows(
            listOf(
                ManagedBackupPolicy.GroupBackupRow(1L, "", "{}", providerManaged = false),
                ManagedBackupPolicy.GroupBackupRow(2L, "https://normal.example/sub", "{}", providerManaged = false),
                ManagedBackupPolicy.GroupBackupRow(3L, "https://managed.example/sub", "{}", providerManaged = true),
            )
        )
        assertEquals(setOf(3L), excluded)

        // Crafted backup containing a group with provider_managed=1 and empty JSON is stripped on restore.
        val stagedGroups = SqlTable(
            columns = listOf("id", "name", "url", "sub_options_json", "provider_managed", "display_order"),
            rows = mutableListOf(
                arrayOf<Any?>(1L, "Personal", "", "{}", 0L, 0L),
                arrayOf<Any?>(2L, "CraftedManaged", "https://managed.example/sub", "{}", 1L, 1L),
            ),
        )
        val stagedProfiles = SqlTable(
            columns = listOf("id", "gid", "name"),
            rows = mutableListOf(
                arrayOf<Any?>(10L, 1L, "Keep"),
                arrayOf<Any?>(20L, 2L, "Drop"),
            ),
        )
        val (cleanGroups, cleanProfiles) = ManagedBackupPolicy.stripManagedFromStaged(stagedGroups, stagedProfiles)
        assertEquals(listOf(1L), cleanGroups.rows.map { it[0] })
        assertEquals(listOf(10L), cleanProfiles.rows.map { it[0] })

        // Live managed group with durable provider_managed=1 is preserved across restore even if backup tries to re-import its URL.
        val liveGroups = SqlTable(
            columns = listOf("id", "name", "url", "sub_options_json", "provider_managed", "display_order"),
            rows = mutableListOf(
                arrayOf<Any?>(1L, "LiveManaged", "https://managed.example/sub/token", "{}", 1L, 0L),
            ),
        )
        val liveProfiles = SqlTable(
            columns = listOf("id", "gid", "name"),
            rows = mutableListOf(arrayOf<Any?>(100L, 1L, "ManagedNode")),
        )
        val incomingGroups = SqlTable(
            columns = listOf("id", "name", "url", "sub_options_json", "provider_managed", "display_order"),
            rows = mutableListOf(
                arrayOf<Any?>(1L, "RestoredPersonal", "", "{}", 0L, 0L),
                arrayOf<Any?>(2L, "DowngradeAttempt", "https://managed.example/sub/token", "{}", 0L, 1L),
            ),
        )
        val incomingProfiles = SqlTable(
            columns = listOf("id", "gid", "name"),
            rows = mutableListOf(
                arrayOf<Any?>(100L, 1L, "PersonalNode"),
                arrayOf<Any?>(101L, 2L, "DroppedNode"),
            ),
        )
        val merged = ManagedBackupPolicy.mergeForRestore(liveGroups, liveProfiles, incomingGroups, incomingProfiles)
        assertEquals(1, merged.skippedDuplicateManagedGroups)
        assertTrue(merged.groups.rows.any { it[0] == 1L && it[1] == "LiveManaged" && it[4] == 1L })
        assertTrue(merged.profiles.rows.any { it[0] == 100L && it[2] == "ManagedNode" })
        assertFalse(merged.stagedProfilesToInsert.rows.any { it[2] == "DroppedNode" })
    }
}
