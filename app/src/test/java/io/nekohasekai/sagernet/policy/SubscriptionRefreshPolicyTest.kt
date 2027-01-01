package app.rawline.mobile.policy

import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.SettingsRegistry
import app.rawline.mobile.database.SubUserInfo
import app.rawline.mobile.database.SubscriptionOptions
import app.rawline.mobile.group.SubscriptionMetadata
import app.rawline.mobile.group.SubscriptionScheduler
import org.junit.Assert.*
import org.junit.Test

class SubscriptionRefreshPolicyTest {

    @Test fun refreshDefaultsAreEnabled() {
        assertTrue(SettingsRegistry.SUB_UPDATE_ON_OPEN.default)
        assertTrue(SettingsRegistry.SUB_SERVER_INTERVAL.default)
        assertTrue(SettingsRegistry.SUB_RESPECT_SERVER_INTERVAL.default)
    }

    @Test fun profileUpdateIntervalParsingAndBounds() {
        assertEquals(12, SubscriptionMetadata.parseUpdateInterval("12"))
        assertEquals(24, SubscriptionMetadata.parseUpdateInterval("24h"))
        assertEquals(48, SubscriptionMetadata.parseUpdateInterval("2d"))
        assertEquals(2, SubscriptionMetadata.parseUpdateInterval("7200s"))

        // Invalid, zero, negative, or missing values return 0.
        for (bad in listOf("", "  ", "0", "-5", "abc", "NaN")) {
            assertEquals("Expected '$bad' -> 0", 0, SubscriptionMetadata.parseUpdateInterval(bad))
        }

        // Huge server intervals are bounded safely in metadata and capped to 7 days in the scheduler.
        val parsedHuge = SubscriptionMetadata.parseUpdateInterval("9999999")
        assertEquals(24 * 366, parsedHuge)

        val group = ProxyGroup(
            id = 1L,
            name = "Sub",
            url = "https://sub.example/feed",
            subMetadata = SubUserInfo(serverInterval = parsedHuge, valid = true),
            subOptions = SubscriptionOptions(),
        )
        val scheduledSeconds = SubscriptionScheduler.interval(group, global = 60, respectServer = true)
        assertEquals(SubscriptionScheduler.MAX_SERVER_INTERVAL_MINUTES * 60L, scheduledSeconds)

        // Missing server interval falls back to global interval.
        val noServerInterval = ProxyGroup(id = 2L, name = "Sub2", url = "https://sub.example/feed2")
        assertEquals(60 * 60L, SubscriptionScheduler.interval(noServerInterval, global = 60, respectServer = true))

        // Valid 6h server interval is respected.
        val sixHour = ProxyGroup(
            id = 3L,
            name = "Sub3",
            url = "https://sub.example/feed3",
            subMetadata = SubUserInfo(serverInterval = 6, valid = true),
        )
        assertEquals(6 * 3600L, SubscriptionScheduler.interval(sixHour, global = 60, respectServer = true))
    }

    @Test fun startupRefreshDeduplicatorPreventsRapidBurstsAndAllowsAfterCooldown() {
        var nowMs = 10_000L
        val deduplicator = StartupRefreshDeduplicator(cooldownMs = 30_000L, clockMs = { nowMs })

        // First open triggers all distinct groups.
        assertEquals(listOf(1L, 2L), deduplicator.filterEligible(listOf(1L, 2L, 1L)))

        // Immediate repeat open triggers none; newly added group 3 triggers.
        nowMs += 5_000L
        assertEquals(listOf(3L), deduplicator.filterEligible(listOf(1L, 2L, 3L)))

        // After cooldown passes for 1 & 2, they become eligible again while 3 is still cooling down.
        nowMs += 26_000L // total 31s since 1 & 2; 26s since 3
        assertEquals(listOf(1L, 2L), deduplicator.filterEligible(listOf(1L, 2L, 3L)))

        // After 5s more, 3 is eligible again.
        nowMs += 5_000L
        assertEquals(listOf(3L), deduplicator.filterEligible(listOf(1L, 2L, 3L)))
    }

    @Test fun profileTitleHeaderUpdatesExistingSubscriptionNameAutomatically() {
        // Managed subscription updates to the new Profile-Title even when it already had an older title.
        assertEquals(
            "Updated Provider Title",
            app.rawline.mobile.group.SubscriptionRefresh.resolveUpdatedGroupName(
                currentName = "NetCone Private Node",
                url = "https://sub.example.com/token",
                providerTitle = "  Updated Provider Title  ",
                isManaged = true,
                managedFallback = "Managed by provider",
            ),
        )
        // Unmanaged subscription also pulls updated Profile-Title automatically.
        assertEquals(
            "New Unmanaged Title",
            app.rawline.mobile.group.SubscriptionRefresh.resolveUpdatedGroupName(
                currentName = "Old Title",
                url = "https://sub.example.com/feed",
                providerTitle = "New Unmanaged Title",
                isManaged = false,
                managedFallback = "Managed by provider",
            ),
        )
        // Without Profile-Title, existing custom names stay untouched while blank/raw-host managed names fall back safely.
        assertEquals(
            "Custom Name",
            app.rawline.mobile.group.SubscriptionRefresh.resolveUpdatedGroupName(
                currentName = "Custom Name",
                url = "https://sub.example.com/feed",
                providerTitle = "",
                isManaged = false,
                managedFallback = "Managed by provider",
            ),
        )
        assertEquals(
            "Managed by provider",
            app.rawline.mobile.group.SubscriptionRefresh.resolveUpdatedGroupName(
                currentName = "sub.example.com",
                url = "https://sub.example.com/token",
                providerTitle = "",
                isManaged = true,
                managedFallback = "Managed by provider",
            ),
        )
    }
}
