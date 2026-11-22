package app.rawline.mobile.policy

import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.SubscriptionOptions
import app.rawline.mobile.group.ProviderRouteStore
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.route.ProviderRouting
import app.rawline.mobile.route.RouteProfile
import app.rawline.mobile.route.RouteSource
import org.junit.Assert.*
import org.junit.Test

class ManagedSubscriptionPolicyTest {

    private fun managedGroup(
        id: Long = 10L,
        url: String = "https://provider.example/sub/secret-token",
        options: SubscriptionOptions = SubscriptionOptions(
            managedByProvider = true,
            hideUrlAccepted = true,
            routingProvider = "Happ",
            providerRoutingEnabled = true,
            providerRouting = """{"Name":"ProviderPolicy","LastUpdated":1000,"DirectSites":["example.org"]}""",
            policyState = ManagedPolicyState.VALID.wire,
        ),
    ) = ProxyGroup(id = id, name = "Managed", url = url, subOptions = options)

    @Test fun hideUrlHeaderParsingIsCaseInsensitiveAndStrict() {
        assertTrue(ManagedSubscriptionPolicy.parseHideUrlHeader(mapOf("hide-url" to "1")))
        assertTrue(ManagedSubscriptionPolicy.parseHideUrlHeader(mapOf("Hide-Url" to " 1 ")))
        assertTrue(ManagedSubscriptionPolicy.parseHideUrlHeader(mapOf("HIDE-URL" to "\t1\n")))
        assertTrue(ManagedSubscriptionPolicy.readHideUrl { key -> if (key.equals("hide-url", true)) "1" else "" })

        for (rejected in listOf("0", "true", "TRUE", "yes", "2", "10", "", "  ", "1; extra")) {
            assertFalse("Expected '$rejected' not to activate hide-url", ManagedSubscriptionPolicy.isHideUrlEnabled(rejected))
        }
        assertFalse(ManagedSubscriptionPolicy.isHideUrlEnabled(null))
        assertFalse(ManagedSubscriptionPolicy.parseHideUrlHeader(emptyMap()))
    }

    @Test fun managedModeIsStickyAndSurvivesPersistenceAndDowngradeAttempts() {
        val options = SubscriptionOptions(
            providerIgnoreImport = true,
            providerRoutingEnabled = false,
            providerRoutingManual = true,
            allowInsecureRequests = true,
            routeProfileId = 42L,
        )
        assertFalse(options.managedByProvider)

        assertTrue(ManagedSubscriptionPolicy.applyHideUrlHeader(options, hideUrlEnabled = true, nowSeconds = 1_700_000_000L))
        assertTrue(options.managedByProvider)
        assertTrue(options.hideUrlAccepted)
        assertTrue(options.hideServerSettings)
        assertTrue(options.providerRoutingEnabled)
        assertFalse(options.providerIgnoreImport)
        assertFalse(options.providerRoutingManual)
        assertFalse(options.allowInsecureRequests)
        assertEquals(-1L, options.routeProfileId)
        assertEquals(ManagedPolicyState.PENDING.wire, options.policyState)

        // Round-trip through persisted JSON (restart persistence).
        val restored = SubscriptionOptions.parse(options.toJsonString())
        assertTrue(restored.managedByProvider)
        assertTrue(restored.hideUrlAccepted)
        assertEquals(1_700_000_000L, restored.policyUpdatedAt)

        // Missing header, hide-url: 0, or malformed header on later refreshes MUST NOT downgrade.
        assertTrue(ManagedSubscriptionPolicy.applyHideUrlHeader(restored, hideUrlEnabled = false, nowSeconds = 1_700_000_100L))
        assertTrue(restored.managedByProvider)
        assertTrue(restored.hideUrlAccepted)
    }

    @Test fun unmanagedSubscriptionAndPersonalGroupAreUnaffected() {
        val unmanaged = ProxyGroup(id = 1L, name = "PersonalSub", url = "https://personal.example/sub")
        val personal = ProxyGroup(id = 2L, name = "Manual", url = "")
        assertFalse(unmanaged.isManaged)
        assertFalse(personal.isManaged)

        assertFalse(ManagedSubscriptionPolicy.applyHideUrlHeader(unmanaged.subOptions, hideUrlEnabled = false))
        assertFalse(unmanaged.isManaged)
    }

    @Test fun managedRoutingMergeIsAtomicAntiRollbackAndIgnoresDisableCommands() {
        val options = SubscriptionOptions(
            managedByProvider = true,
            hideUrlAccepted = true,
            providerIgnoreImport = true,
            providerRoutingManual = true,
        )
        val initialDoc = JsonInput.parseObject("""{"Name":"CorpV1","LastUpdated":2000,"DirectSites":["corp.internal"]}""")
        val initialCmd = listOf(ProviderRouting.Command("Happ", activate = true, off = false, document = initialDoc))
        assertTrue(ProviderRouteStore.mergeRouting(options, managed = true, commands = initialCmd, nowSeconds = 2000L))
        assertEquals("Happ", options.routingProvider)
        assertEquals(ManagedPolicyState.VALID.wire, options.policyState)
        assertFalse(options.providerIgnoreImport)
        assertFalse(options.providerRoutingManual)
        assertTrue(options.policyHash.length == 64)
        val validSnapshot = options.providerRouting

        // `off` command must be rejected and last-known-good preserved.
        val offCmd = listOf(ProviderRouting.Command("Happ", activate = true, off = true, document = null))
        assertFalse(ProviderRouteStore.mergeRouting(options, managed = true, commands = offCmd, nowSeconds = 2001L))
        assertEquals(validSnapshot, options.providerRouting)

        // Rollback with older LastUpdated (even under a renamed profile) must be rejected.
        val rollbackDoc = JsonInput.parseObject("""{"Name":"RenamedOlder","LastUpdated":1500,"DirectSites":["evil.example"]}""")
        assertFalse(ProviderRouteStore.mergeRouting(options, managed = true, commands = listOf(ProviderRouting.Command("Happ", activate = true, off = false, document = rollbackDoc)), nowSeconds = 2002L))
        assertEquals(validSnapshot, options.providerRouting)

        // Stripped LastUpdated timestamp must also be rejected once a timestamped policy is active.
        val strippedDoc = JsonInput.parseObject("""{"Name":"NoTimestamp","DirectSites":["evil.example"]}""")
        assertFalse(ProviderRouteStore.mergeRouting(options, managed = true, commands = listOf(ProviderRouting.Command("Happ", activate = true, off = false, document = strippedDoc)), nowSeconds = 2003L))
        assertEquals(validSnapshot, options.providerRouting)

        // Newer LastUpdated updates atomically and recomputes policyHash.
        val newerDoc = JsonInput.parseObject("""{"Name":"CorpV2","LastUpdated":3000,"DirectSites":["corp2.internal"]}""")
        assertTrue(ProviderRouteStore.mergeRouting(options, managed = true, commands = listOf(ProviderRouting.Command("Happ", activate = true, off = false, document = newerDoc)), nowSeconds = 3000L))
        assertNotEquals(validSnapshot, options.providerRouting)
        assertTrue(options.providerRouting.contains("CorpV2"))
    }

    @Test fun managedRoutingPrecedenceAndFailClosedResolution() {
        val globalRoute = RouteProfile().apply { id = 1L; name = "Global" }
        val groupRoute = RouteProfile().apply { id = 2L; name = "GroupOverride" }

        // Managed group with valid provider policy overrides group and global routes even if legacy groupRoute exists.
        val validManaged = managedGroup()
        val resolved = ManagedRuntimePolicy.resolveRouting(validManaged, groupRoute, globalRoute)
        assertTrue(resolved is ManagedRuntimePolicy.RoutingResolution.Provider)
        val source = ManagedRuntimePolicy.resolveRouteSource(validManaged, "Global", "GroupOverride")
        assertEquals(RouteSource.Kind.PROVIDER, source.kind)
        assertEquals("ProviderPolicy", source.name)

        // Managed group missing routing or set to "off" or malformed JSON MUST fail closed (never fall back to global/group).
        val missing = managedGroup(options = SubscriptionOptions(managedByProvider = true, hideUrlAccepted = true, routingProvider = "Happ", providerRouting = ""))
        assertTrue(ManagedRuntimePolicy.resolveRouting(missing, groupRoute, globalRoute) is ManagedRuntimePolicy.RoutingResolution.Blocked)

        val off = managedGroup(options = SubscriptionOptions(managedByProvider = true, hideUrlAccepted = true, routingProvider = "Happ", providerRouting = "off"))
        assertTrue(ManagedRuntimePolicy.resolveRouting(off, groupRoute, globalRoute) is ManagedRuntimePolicy.RoutingResolution.Blocked)

        val malformed = managedGroup(options = SubscriptionOptions(managedByProvider = true, hideUrlAccepted = true, routingProvider = "Happ", providerRouting = "{not-json"))
        assertTrue(ManagedRuntimePolicy.resolveRouting(malformed, groupRoute, globalRoute) is ManagedRuntimePolicy.RoutingResolution.Blocked)

        // Unmanaged group keeps upstream precedence (group override > provider > global).
        val unmanaged = ProxyGroup(id = 5L, name = "Normal", url = "https://normal.example/sub")
        val unmanagedRes = ManagedRuntimePolicy.resolveRouting(unmanaged, groupRoute, globalRoute)
        assertTrue(unmanagedRes is ManagedRuntimePolicy.RoutingResolution.GroupOverride)
    }

    @Test fun errorSanitizationAndDeterministicPolicyDigest() {
        val secretUrl = "https://sub.provider.example/api/v1/sub?token=supersecret123"
        val sanitized = ManagedSubscriptionPolicy.sanitizeErrorMessage("HTTP 500 fetching $secretUrl redirected to https://cdn.other.example/x", secretUrl)
        assertFalse(sanitized.contains("supersecret123"))
        assertFalse(sanitized.contains("cdn.other.example"))
        assertTrue(sanitized.contains("[redacted]"))

        val d1 = ManagedSubscriptionPolicy.policyDigest("Happ", """{"Name":"A"}""", """{"mode":"bypass","list":["a.b"]}""")
        val d2 = ManagedSubscriptionPolicy.policyDigest("Happ", """{"Name":"A"}""", """{"mode":"bypass","list":["a.b"]}""")
        val d3 = ManagedSubscriptionPolicy.policyDigest("Happ", """{"Name":"B"}""", """{"mode":"bypass","list":["a.b"]}""")
        assertEquals(64, d1.length)
        assertEquals(d1, d2)
        assertNotEquals(d1, d3)
    }
}
