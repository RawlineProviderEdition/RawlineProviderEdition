package app.rawline.mobile.policy

import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.SubscriptionOptions
import org.junit.Assert.*
import org.junit.Test

class SubscriptionAccessPolicyTest {

    private val managed = ProxyGroup(
        id = 10L,
        name = "Corporate VPN",
        url = "https://vpn.corp.example/sub/secret-key",
        subOptions = SubscriptionOptions(managedByProvider = true, hideUrlAccepted = true),
    )

    private val unmanagedSub = ProxyGroup(
        id = 20L,
        name = "Personal Sub",
        url = "https://personal.example/sub/normal",
        subOptions = SubscriptionOptions(managedByProvider = false),
    )

    private val personalGroup = ProxyGroup(
        id = 30L,
        name = "Default",
        url = "",
    )

    @Test fun managedSubscriptionBlocksAllDisclosureEditAndExportPaths() {
        assertTrue(SubscriptionAccessPolicy.isManaged(managed))
        assertFalse(SubscriptionAccessPolicy.canViewSubscriptionUrl(managed))
        assertFalse(SubscriptionAccessPolicy.canEditSubscriptionUrl(managed))
        assertFalse(SubscriptionAccessPolicy.canCopyOrShareSubscriptionUrl(managed))
        assertFalse(SubscriptionAccessPolicy.canViewServerConfig(managed))
        assertFalse(SubscriptionAccessPolicy.canEditServerConfig(managed))
        assertFalse(SubscriptionAccessPolicy.canExportServerConfig(managed))
        assertFalse(SubscriptionAccessPolicy.canCopyOrShareServer(managed))
        assertFalse(SubscriptionAccessPolicy.canShowServerAddress(managed))
        assertFalse(SubscriptionAccessPolicy.canSearchServerAddress(managed))
        assertFalse(SubscriptionAccessPolicy.canModifyProviderRouting(managed))
        assertFalse(SubscriptionAccessPolicy.canModifyProviderApps(managed))
        assertFalse(SubscriptionAccessPolicy.canEditGroupRoutingOverrides(managed))
        assertFalse(SubscriptionAccessPolicy.canIncludeGroupInBackup(managed))
        assertFalse(SubscriptionAccessPolicy.canIncludeGroupInBackup(managed.url, managed.subOptions.toJsonString()))

        assertThrows(SecurityException::class.java) { SubscriptionAccessPolicy.requireExportAllowed(managed, "share") }
        assertThrows(SecurityException::class.java) { SubscriptionAccessPolicy.requireEditAllowed(managed, "edit") }
    }

    @Test fun unmanagedAndPersonalGroupsRetainFullFunctionality() {
        for (group in listOf(unmanagedSub, personalGroup)) {
            assertFalse(SubscriptionAccessPolicy.isManaged(group))
            assertTrue(SubscriptionAccessPolicy.canViewSubscriptionUrl(group))
            assertTrue(SubscriptionAccessPolicy.canEditSubscriptionUrl(group))
            assertTrue(SubscriptionAccessPolicy.canCopyOrShareSubscriptionUrl(group))
            assertTrue(SubscriptionAccessPolicy.canViewServerConfig(group))
            assertTrue(SubscriptionAccessPolicy.canEditServerConfig(group))
            assertTrue(SubscriptionAccessPolicy.canExportServerConfig(group))
            assertTrue(SubscriptionAccessPolicy.canCopyOrShareServer(group))
            assertTrue(SubscriptionAccessPolicy.canShowServerAddress(group))
            assertTrue(SubscriptionAccessPolicy.canSearchServerAddress(group))
            assertTrue(SubscriptionAccessPolicy.canModifyProviderRouting(group))
            assertTrue(SubscriptionAccessPolicy.canModifyProviderApps(group))
            assertTrue(SubscriptionAccessPolicy.canEditGroupRoutingOverrides(group))
            assertTrue(SubscriptionAccessPolicy.canIncludeGroupInBackup(group))
            SubscriptionAccessPolicy.requireExportAllowed(group, "share")
            SubscriptionAccessPolicy.requireEditAllowed(group, "edit")
        }
    }

    @Test fun browserInfoUrlNeverFallsBackToManagedSubscriptionUrl() {
        assertNull(SubscriptionAccessPolicy.browserInfoUrl(managed, ""))
        assertNull(SubscriptionAccessPolicy.browserInfoUrl(managed, "   "))
        assertEquals(
            "https://portal.corp.example/account",
            SubscriptionAccessPolicy.browserInfoUrl(managed, "https://portal.corp.example/account"),
        )
        // Unmanaged subscriptions still fall back to group.url when webUrl is empty.
        assertEquals(unmanagedSub.url, SubscriptionAccessPolicy.browserInfoUrl(unmanagedSub, ""))
    }

    @Test fun profileMoveGuardBlocksAnyCrossBoundaryTransfer() {
        assertFalse(SubscriptionAccessPolicy.canMoveProfileBetweenGroups(managed, personalGroup))
        assertFalse(SubscriptionAccessPolicy.canMoveProfileBetweenGroups(personalGroup, managed))
        assertFalse(SubscriptionAccessPolicy.canMoveProfileBetweenGroups(managed, unmanagedSub))
        assertFalse(SubscriptionAccessPolicy.canMoveProfileBetweenGroups(managed, managed))
        assertTrue(SubscriptionAccessPolicy.canMoveProfileBetweenGroups(personalGroup, unmanagedSub))

        assertThrows(SecurityException::class.java) {
            SubscriptionAccessPolicy.requireMoveAllowed(managed, personalGroup)
        }
        assertThrows(SecurityException::class.java) {
            SubscriptionAccessPolicy.requireMoveAllowed(personalGroup, managed)
        }
        SubscriptionAccessPolicy.requireMoveAllowed(personalGroup, unmanagedSub)
    }

    @Test fun filterExportableProfilesAndForcedLogRedaction() {
        val groups = mapOf(managed.id to managed, unmanagedSub.id to unmanagedSub, personalGroup.id to personalGroup)
        val pManaged = ProxyEntity(id = 1L, groupId = managed.id)
        val pUnmanaged = ProxyEntity(id = 2L, groupId = unmanagedSub.id)
        val pPersonal = ProxyEntity(id = 3L, groupId = personalGroup.id)

        val exportable = SubscriptionAccessPolicy.filterExportableProfiles(listOf(pManaged, pUnmanaged, pPersonal), groups::get)
        assertEquals(listOf(2L, 3L), exportable.map { it.id })

        assertTrue(SubscriptionAccessPolicy.shouldForceLogRedaction(listOf(unmanagedSub, managed)))
        assertFalse(SubscriptionAccessPolicy.shouldForceLogRedaction(listOf(unmanagedSub, personalGroup)))
    }
}
