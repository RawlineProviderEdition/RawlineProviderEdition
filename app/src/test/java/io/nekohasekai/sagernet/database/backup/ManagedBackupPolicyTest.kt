package app.rawline.mobile.database.backup

import app.rawline.mobile.database.SubscriptionOptions
import org.junit.Assert.*
import org.junit.Test

class ManagedBackupPolicyTest {

    private val managedOpts = SubscriptionOptions(managedByProvider = true, hideUrlAccepted = true).toJsonString()
    private val normalOpts = SubscriptionOptions(managedByProvider = false).toJsonString()

    private fun groupTable(vararg rows: Array<Any?>) = SqlTable(
        columns = listOf("id", "name", "url", "sub_options_json", "display_order"),
        rows = rows.toMutableList(),
    )

    private fun profileTable(vararg rows: Array<Any?>) = SqlTable(
        columns = listOf("id", "gid", "name"),
        rows = rows.toMutableList(),
    )

    @Test fun exportExcludesManagedGroupsProfilesTabsAndMembers() {
        val managedIds = ManagedBackupPolicy.findManagedGroupIds(
            listOf(
                Triple(1L, "", ""),
                Triple(2L, "https://normal.example/sub", normalOpts),
                Triple(3L, "https://managed.example/sub/secret", managedOpts),
            ),
        )
        assertEquals(setOf(3L), managedIds)

        val groups = groupTable(
            arrayOf(1L, "Default", "", "", 0L),
            arrayOf(2L, "NormalSub", "https://normal.example/sub", normalOpts, 1L),
            arrayOf(3L, "ManagedSub", "https://managed.example/sub/secret", managedOpts, 2L),
        )
        val profiles = profileTable(
            arrayOf(10L, 1L, "Personal1"),
            arrayOf(20L, 2L, "Normal1"),
            arrayOf(30L, 3L, "SecretServer"),
        )
        val tabs = listOf(1L to 0L, 2L to 1L, 3L to 2L)
        val members = mapOf(1L to listOf(10L), 2L to listOf(20L), 3L to listOf(30L))

        val filtered = ManagedBackupPolicy.filterExport(managedIds, groups, profiles, tabs, members)
        assertEquals(listOf(1L, 2L), filtered.groups!!.rows.map { it[0] })
        assertEquals(listOf(10L, 20L), filtered.profiles!!.rows.map { it[0] })
        assertEquals(listOf(1L to 0L, 2L to 1L), filtered.tabs)
        assertFalse(filtered.members.containsKey(3L))
    }

    @Test fun restoreStripsManagedGroupsFromCraftedBackupEvenWhenLiveDbHasNone() {
        val emptyLiveGroups = groupTable()
        val emptyLiveProfiles = profileTable()
        val stagedGroups = groupTable(
            arrayOf(1L, "Personal", "", "", 0L),
            arrayOf(2L, "CraftedManaged", "https://managed.example/sub", managedOpts, 1L),
        )
        val stagedProfiles = profileTable(
            arrayOf(10L, 1L, "KeepMe"),
            arrayOf(20L, 2L, "DropMe"),
        )

        val merged = ManagedBackupPolicy.mergeForRestore(emptyLiveGroups, emptyLiveProfiles, stagedGroups, stagedProfiles)
        assertEquals(listOf(1L), merged.stagedGroupsToInsert.rows.map { it[0] })
        assertEquals(listOf(10L), merged.stagedProfilesToInsert.rows.map { it[0] })
        assertEquals(1, merged.skippedDuplicateManagedGroups)
    }

    @Test fun restorePreservesLiveManagedGroupsRemapsCollisionsAndDropsDuplicateUrls() {
        val liveManagedGroups = groupTable(
            arrayOf(1L, "LiveManaged", "https://managed.example/sub/secret", managedOpts, 0L),
        )
        val liveManagedProfiles = profileTable(
            arrayOf(100L, 1L, "LiveManagedServer"),
        )
        // Incoming backup has colliding group id=1 (personal), colliding profile id=100, and duplicate URL group id=2.
        val stagedGroups = groupTable(
            arrayOf(1L, "RestoredPersonal", "", "", 0L),
            arrayOf(2L, "AttemptedDowngrade", "https://managed.example/sub/secret", normalOpts, 1L),
            arrayOf(3L, "RestoredNormalSub", "https://other.example/sub", normalOpts, 2L),
        )
        val stagedProfiles = profileTable(
            arrayOf(100L, 1L, "RestoredServer1"),
            arrayOf(101L, 2L, "DroppedDuplicateServer"),
            arrayOf(102L, 3L, "RestoredServer2"),
        )

        val merged = ManagedBackupPolicy.mergeForRestore(liveManagedGroups, liveManagedProfiles, stagedGroups, stagedProfiles)
        // Duplicate URL group (id=2) and its profile (id=101) are dropped.
        assertEquals(1, merged.skippedDuplicateManagedGroups)
        // Colliding group id=1 was remapped to a fresh ID (> 3); id=3 stayed 3.
        val remappedGid = merged.remappedGroupIds[1L]
        assertNotNull(remappedGid)
        assertNotEquals(1L, remappedGid)
        // Colliding profile id=100 was remapped and re-parented to remappedGid.
        val remappedPid = merged.remappedProfileIds[100L]
        assertNotNull(remappedPid)
        val restoredP1 = merged.stagedProfilesToInsert.rows.single { it[2] == "RestoredServer1" }
        assertEquals(remappedPid, restoredP1[0])
        assertEquals(remappedGid, restoredP1[1])
        assertFalse(merged.stagedProfilesToInsert.rows.any { it[2] == "DroppedDuplicateServer" })

        // Live managed group and its profile are preserved intact in the merged view.
        assertTrue(merged.groups.rows.any { it[0] == 1L && it[1] == "LiveManaged" })
        assertTrue(merged.profiles.rows.any { it[0] == 100L && it[1] == 1L && it[2] == "LiveManagedServer" })

        // Settings remapping updates current_group and remember_id to the remapped IDs.
        val settings = linkedMapOf("current_group" to "1", "remember_id" to "100")
        ManagedBackupPolicy.remapSettings(
            settings = settings,
            remappedGroupIds = merged.remappedGroupIds,
            remappedProfileIds = merged.remappedProfileIds,
            groupKeys = listOf("current_group"),
            profileKeys = listOf("remember_id"),
        )
        assertEquals(remappedGid.toString(), settings["current_group"])
        assertEquals(remappedPid.toString(), settings["remember_id"])
    }

    @Test fun exportFailsClosedWhenGroupOptionsJsonIsMalformed() {
        val managedIds = ManagedBackupPolicy.findManagedGroupIds(
            listOf(
                Triple(1L, "", "{}"),
                Triple(2L, "https://normal.example/sub", normalOpts),
                Triple(3L, "https://unknown.example/sub", "{corrupted-json"),
                Triple(4L, "", managedOpts),
            ),
        )
        assertEquals(setOf(3L, 4L), managedIds)
    }

    @Test fun restoreMergesPinnedProfilesPreservingManagedAndRemappingCollisions() {
        val merged = ManagedBackupPolicy.mergePinnedProfiles(
            existingPinned = "100,999",
            liveManagedProfileIds = setOf(100L),
            stagedPinned = "100,101,102",
            remappedProfileIds = mapOf(100L to 103L),
            insertedStagedProfileIds = setOf(103L, 102L),
        )
        assertEquals("100,103,102", merged)
    }
}
