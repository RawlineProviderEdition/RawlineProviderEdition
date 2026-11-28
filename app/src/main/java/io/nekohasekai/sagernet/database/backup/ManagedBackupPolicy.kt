package app.rawline.mobile.database.backup

import app.rawline.mobile.policy.SubscriptionAccessPolicy

/**
 * Pure, JVM-testable backup export exclusion and restore preservation rules for provider-managed subscriptions.
 *
 * - Export: strips managed subscription groups, all of their profiles, their tab ordering entries, and any
 *   selection references pointing to excluded managed IDs. Unrelated user groups and profiles are untouched.
 * - Restore: preserves existing managed groups and their profiles verbatim (never overwriting, clearing, or
 *   downgrading them), remaps any colliding group/profile IDs in the incoming backup, and drops incoming groups
 *   whose URL duplicates an existing managed subscription URL.
 */
internal object ManagedBackupPolicy {

    data class FilteredExport(
        val excludedGroupIds: Set<Long>,
        val groups: SqlTable?,
        val profiles: SqlTable?,
        val tabs: List<Pair<Long, Long>>,
        val members: Map<Long, List<Long>>,
    )

    data class RestoredMerge(
        val groups: SqlTable,
        val profiles: SqlTable,
        val stagedGroupsToInsert: SqlTable,
        val stagedProfilesToInsert: SqlTable,
        val remappedGroupIds: Map<Long, Long>,
        val remappedProfileIds: Map<Long, Long>,
        val skippedDuplicateManagedGroups: Int,
    )

    data class GroupBackupRow(
        val id: Long,
        val url: String?,
        val subOptionsJson: String?,
        val providerManaged: Boolean = false,
    )

    /** Identifies group IDs that must never be exported because they are provider-managed (durable column primary). */
    fun findManagedGroupIds(groupRows: Iterable<Triple<Long, String?, String?>>): Set<Long> =
        findManagedGroupIdsFromRows(groupRows.map { (id, url, opts) -> GroupBackupRow(id, url, opts, false) })

    /** Identifies managed group IDs using durable [GroupBackupRow.providerManaged] as primary authority. */
    fun findManagedGroupIdsFromRows(groupRows: Iterable<GroupBackupRow>): Set<Long> {
        val excluded = LinkedHashSet<Long>()
        for (row in groupRows) {
            if (!SubscriptionAccessPolicy.canIncludeGroupInBackup(row.url, row.subOptionsJson, row.providerManaged)) {
                excluded.add(row.id)
            }
        }
        return excluded
    }

    /** Filters an export snapshot so no managed group, URL, credential, profile, or managed policy is written. */
    fun filterExport(
        excludedGroupIds: Set<Long>,
        groups: SqlTable?,
        profiles: SqlTable?,
        tabs: List<Pair<Long, Long>>,
        members: Map<Long, List<Long>>,
    ): FilteredExport {
        if (excludedGroupIds.isEmpty()) {
            return FilteredExport(excludedGroupIds, groups, profiles, tabs, members)
        }
        val filteredGroups = groups?.let { table ->
            val idIdx = table.index("id")
            val out = SqlTable(table.columns)
            for (row in table.rows) {
                val id = (row[idIdx] as? Number)?.toLong()
                if (id == null || id !in excludedGroupIds) out.rows.add(row)
            }
            out
        }
        val filteredProfiles = profiles?.let { table ->
            val gidIdx = table.index("gid")
            val out = SqlTable(table.columns)
            for (row in table.rows) {
                val gid = (row[gidIdx] as? Number)?.toLong()
                if (gid == null || gid !in excludedGroupIds) out.rows.add(row)
            }
            out
        }
        val filteredTabs = tabs.filter { it.first !in excludedGroupIds }
        val filteredMembers = LinkedHashMap<Long, List<Long>>()
        for ((gid, ids) in members) {
            if (gid !in excludedGroupIds) filteredMembers[gid] = ids
        }
        return FilteredExport(excludedGroupIds, filteredGroups, filteredProfiles, filteredTabs, filteredMembers)
    }

    /** Strips any managed subscription groups (and their member profiles) from staged backup tables. */
    fun stripManagedFromStaged(
        stagedGroups: SqlTable,
        stagedProfiles: SqlTable,
    ): Pair<SqlTable, SqlTable> {
        val idIdx = stagedGroups.index("id")
        val urlIdx = stagedGroups.index("url")
        val optIdx = stagedGroups.index("sub_options_json").takeIf { it >= 0 }
            ?: stagedGroups.index("sub_options")
        val managedIdx = stagedGroups.index("provider_managed")
        if (idIdx < 0) return stagedGroups to stagedProfiles
        val excluded = HashSet<Long>()
        val cleanGroups = SqlTable(stagedGroups.columns)
        for (row in stagedGroups.rows) {
            val id = (row[idIdx] as? Number)?.toLong() ?: continue
            val url = urlIdx.takeIf { it >= 0 }?.let { row[it] as? String }
            val opts = optIdx.takeIf { it >= 0 }?.let { row[it] as? String }
            val durableManaged = (managedIdx.takeIf { it >= 0 }?.let { (row[it] as? Number)?.toLong() } ?: 0L) != 0L
            if (!SubscriptionAccessPolicy.canIncludeGroupInBackup(url, opts, durableManaged)) {
                excluded.add(id)
            } else {
                cleanGroups.rows.add(row)
            }
        }
        if (excluded.isEmpty()) return stagedGroups to stagedProfiles
        val gidIdx = stagedProfiles.index("gid")
        val cleanProfiles = SqlTable(stagedProfiles.columns)
        for (row in stagedProfiles.rows) {
            val gid = gidIdx.takeIf { it >= 0 }?.let { (row[it] as? Number)?.toLong() }
            if (gid == null || gid !in excluded) cleanProfiles.rows.add(row)
        }
        return cleanGroups to cleanProfiles
    }

    /**
     * Merges staged backup groups/profiles with existing live managed groups/profiles so a restore can never
     * delete, overwrite, or shadow an existing managed subscription, nor import managed subscriptions from a backup.
     */
    fun mergeForRestore(
        existingManagedGroups: SqlTable,
        existingManagedProfiles: SqlTable,
        stagedGroups: SqlTable,
        stagedProfiles: SqlTable,
    ): RestoredMerge {
        val (cleanStagedGroups, cleanStagedProfiles) = stripManagedFromStaged(stagedGroups, stagedProfiles)
        if (existingManagedGroups.rows.isEmpty()) {
            return RestoredMerge(
                groups = cleanStagedGroups,
                profiles = cleanStagedProfiles,
                stagedGroupsToInsert = cleanStagedGroups,
                stagedProfilesToInsert = cleanStagedProfiles,
                remappedGroupIds = emptyMap(),
                remappedProfileIds = emptyMap(),
                skippedDuplicateManagedGroups = stagedGroups.rows.size - cleanStagedGroups.rows.size,
            )
        }
        val stagedGroups = cleanStagedGroups
        val stagedProfiles = cleanStagedProfiles

        val existingGroupIdIdx = existingManagedGroups.index("id")
        val existingGroupUrlIdx = existingManagedGroups.index("url")
        val existingGroupOrderIdx = existingManagedGroups.index("display_order")
        val existingProfileIdIdx = existingManagedProfiles.index("id")

        val protectedGroupIds = existingManagedGroups.rows
            .mapNotNull { (it[existingGroupIdIdx] as? Number)?.toLong() }
            .toHashSet()
        val protectedUrls = existingManagedGroups.rows
            .mapNotNull { (existingGroupUrlIdx.takeIf { i -> i >= 0 }?.let { i -> it[i] as? String })?.trim()?.takeIf(String::isNotEmpty) }
            .toHashSet()
        val protectedProfileIds = existingManagedProfiles.rows
            .mapNotNull { (it[existingProfileIdIdx] as? Number)?.toLong() }
            .toHashSet()

        val stagedGroupIdIdx = stagedGroups.index("id")
        val stagedGroupUrlIdx = stagedGroups.index("url")
        val stagedGroupOrderIdx = stagedGroups.index("display_order")
        val stagedProfileIdIdx = stagedProfiles.index("id")
        val stagedProfileGidIdx = stagedProfiles.index("gid")

        var nextGroupId = maxOf(
            protectedGroupIds.maxOrNull() ?: 0L,
            stagedGroups.rows.mapNotNull { (it[stagedGroupIdIdx] as? Number)?.toLong() }.maxOrNull() ?: 0L,
        ) + 1L
        var nextProfileId = maxOf(
            protectedProfileIds.maxOrNull() ?: 0L,
            stagedProfiles.rows.mapNotNull { (it[stagedProfileIdIdx] as? Number)?.toLong() }.maxOrNull() ?: 0L,
        ) + 1L

        val usedGroupIds = HashSet(protectedGroupIds)
        val usedProfileIds = HashSet(protectedProfileIds)
        val groupIdMap = HashMap<Long, Long>()
        val skippedGroupIds = HashSet<Long>()
        val profileIdMap = HashMap<Long, Long>()

        val stagedGroupsToInsert = SqlTable(stagedGroups.columns)
        for (row in stagedGroups.rows) {
            val oldId = (row[stagedGroupIdIdx] as? Number)?.toLong() ?: continue
            val url = stagedGroupUrlIdx.takeIf { it >= 0 }?.let { row[it] as? String }?.trim().orEmpty()
            if (url.isNotEmpty() && url in protectedUrls) {
                skippedGroupIds.add(oldId)
                continue
            }
            val copy = row.copyOf()
            if (oldId in usedGroupIds) {
                while (nextGroupId in usedGroupIds) nextGroupId++
                val newId = nextGroupId++
                copy[stagedGroupIdIdx] = newId
                groupIdMap[oldId] = newId
                usedGroupIds.add(newId)
            } else {
                usedGroupIds.add(oldId)
            }
            stagedGroupsToInsert.rows.add(copy)
        }

        val stagedProfilesToInsert = SqlTable(stagedProfiles.columns)
        for (row in stagedProfiles.rows) {
            val oldGid = (row[stagedProfileGidIdx] as? Number)?.toLong() ?: continue
            if (oldGid in skippedGroupIds) continue
            val oldId = (row[stagedProfileIdIdx] as? Number)?.toLong() ?: continue
            val copy = row.copyOf()
            groupIdMap[oldGid]?.let { copy[stagedProfileGidIdx] = it }
            if (oldId in usedProfileIds) {
                while (nextProfileId in usedProfileIds) nextProfileId++
                val newId = nextProfileId++
                copy[stagedProfileIdIdx] = newId
                profileIdMap[oldId] = newId
                usedProfileIds.add(newId)
            } else {
                usedProfileIds.add(oldId)
            }
            stagedProfilesToInsert.rows.add(copy)
        }

        val mergedGroups = SqlTable(stagedGroups.columns).apply { rows.addAll(stagedGroupsToInsert.rows) }
        val mergedProfiles = SqlTable(stagedProfiles.columns).apply { rows.addAll(stagedProfilesToInsert.rows) }

        var maxDisplayOrder = mergedGroups.rows.mapNotNull {
            stagedGroupOrderIdx.takeIf { i -> i >= 0 }?.let { i -> (it[i] as? Number)?.toLong() }
        }.maxOrNull() ?: -1L

        if (existingManagedGroups.columns == stagedGroups.columns) {
            for (row in existingManagedGroups.rows) {
                val copy = row.copyOf()
                if (existingGroupOrderIdx >= 0) {
                    maxDisplayOrder += 1L
                    copy[existingGroupOrderIdx] = maxDisplayOrder
                }
                mergedGroups.rows.add(copy)
            }
        }
        if (existingManagedProfiles.columns == stagedProfiles.columns) {
            for (row in existingManagedProfiles.rows) {
                mergedProfiles.rows.add(row.copyOf())
            }
        }

        return RestoredMerge(
            groups = mergedGroups,
            profiles = mergedProfiles,
            stagedGroupsToInsert = stagedGroupsToInsert,
            stagedProfilesToInsert = stagedProfilesToInsert,
            remappedGroupIds = groupIdMap,
            remappedProfileIds = profileIdMap,
            skippedDuplicateManagedGroups = skippedGroupIds.size,
        )
    }

    /** Remaps `current_group`, `remember_id`, and Android profile selection keys if their targets moved on restore. */
    fun remapSettings(
        settings: MutableMap<String, String>?,
        remappedGroupIds: Map<Long, Long>,
        remappedProfileIds: Map<Long, Long>,
        groupKeys: List<String>,
        profileKeys: List<String>,
    ) {
        if (settings == null) return
        if (remappedGroupIds.isNotEmpty()) {
            for (key in groupKeys) {
                val old = settings[key]?.trim()?.toLongOrNull() ?: continue
                remappedGroupIds[old]?.let { settings[key] = it.toString() }
            }
        }
        if (remappedProfileIds.isNotEmpty()) {
            for (key in profileKeys) {
                val old = settings[key]?.trim()?.toLongOrNull() ?: continue
                remappedProfileIds[old]?.let { settings[key] = it.toString() }
            }
        }
    }

    /**
     * Merges pinned profile IDs across restore: keeps pinned IDs belonging to preserved live managed profiles,
     * remaps staged pinned IDs when colliding IDs moved, and drops IDs that were stripped from the backup.
     */
    fun mergePinnedProfiles(
        existingPinned: String?,
        liveManagedProfileIds: Set<Long>,
        stagedPinned: String?,
        remappedProfileIds: Map<Long, Long>,
        insertedStagedProfileIds: Set<Long>,
    ): String {
        val merged = LinkedHashSet<Long>()
        if (liveManagedProfileIds.isNotEmpty() && !existingPinned.isNullOrBlank()) {
            for (token in existingPinned.split(',')) {
                val id = token.trim().toLongOrNull() ?: continue
                if (id in liveManagedProfileIds) merged.add(id)
            }
        }
        if (!stagedPinned.isNullOrBlank()) {
            for (token in stagedPinned.split(',')) {
                val old = token.trim().toLongOrNull() ?: continue
                val target = remappedProfileIds[old] ?: old
                if (target in insertedStagedProfileIds) merged.add(target)
            }
        }
        return merged.joinToString(",")
    }
}
