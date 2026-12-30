package app.rawline.mobile.policy

import app.rawline.mobile.bg.carrier.VpnListenerPolicy
import app.rawline.mobile.database.SettingsRegistry
import app.rawline.mobile.outbound.config.ConfigGenerator
import app.rawline.mobile.outbound.config.GeneratorSettings
import app.rawline.mobile.outbound.config.ProfileProvider
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.types.Socks
import org.junit.Assert.*
import org.junit.Test

class ManagedSecurityEnforcementTest {

    @Test fun secureDefaultsAreEnabledInRegistry() {
        assertTrue(SettingsRegistry.ENABLE_TUN_ROUTING.default)
        assertTrue(SettingsRegistry.BLOCK_UNOWNED_TUN.default)
        assertTrue(SettingsRegistry.BLOCK_UNOWNED_TUN_STRICT.default)
        assertTrue(SettingsRegistry.RANDOM_INBOUND_PORT.default)
        assertTrue(SettingsRegistry.SUB_UPDATE_ON_OPEN.default)
        assertTrue(SettingsRegistry.SUB_SERVER_INTERVAL.default)
        assertTrue(SettingsRegistry.SUB_RESPECT_SERVER_INTERVAL.default)
        assertTrue("sing-box API must be disabled by default", SettingsRegistry.CORE_BOX_API_PORT.default < 0)
        assertEquals(-9091, SettingsRegistry.CORE_BOX_API_PORT.default)
    }

    @Test fun secureDefaultsMigrationFreshInstallAndSafeUpgrade() {
        // Fresh install: writes all secure defaults and markers.
        val freshStore = LinkedHashMap<String, String>()
        val ranFresh = SecureDefaultsMigration.run(
            contains = freshStore::containsKey,
            getRaw = freshStore::get,
            putAll = freshStore::putAll,
            isExistingInstall = false,
        )
        assertTrue(ranFresh)
        assertEquals("true", freshStore[SettingsRegistry.ENABLE_TUN_ROUTING.key])
        assertEquals("true", freshStore[SettingsRegistry.BLOCK_UNOWNED_TUN.key])
        assertEquals("true", freshStore[SettingsRegistry.BLOCK_UNOWNED_TUN_STRICT.key])
        assertEquals("true", freshStore[SettingsRegistry.RANDOM_INBOUND_PORT.key])
        assertEquals("true", freshStore[SettingsRegistry.SUB_UPDATE_ON_OPEN.key])
        assertEquals("true", freshStore[SettingsRegistry.SUB_RESPECT_SERVER_INTERVAL.key])
        assertEquals("-9091", freshStore[SettingsRegistry.CORE_BOX_API_PORT.key])
        assertEquals("true", freshStore[SecureDefaultsMigration.MIGRATION_MARKER])

        // Idempotent second call does nothing even if user later flips a toggle.
        freshStore[SettingsRegistry.RANDOM_INBOUND_PORT.key] = "false"
        assertFalse(
            SecureDefaultsMigration.run(
                contains = freshStore::containsKey,
                getRaw = freshStore::get,
                putAll = freshStore::putAll,
                isExistingInstall = true,
            ),
        )
        assertEquals("false", freshStore[SettingsRegistry.RANDOM_INBOUND_PORT.key])

        // Upgrade from older install: preserves explicit user values, fills unset keys only.
        val upgradeStore = linkedMapOf(
            SettingsRegistry.RANDOM_INBOUND_PORT.key to "false",
            SettingsRegistry.CORE_BOX_API_PORT.key to "9091",
        )
        val ranUpgrade = SecureDefaultsMigration.run(
            contains = upgradeStore::containsKey,
            getRaw = upgradeStore::get,
            putAll = upgradeStore::putAll,
            isExistingInstall = true,
        )
        assertTrue(ranUpgrade)
        assertEquals("false", upgradeStore[SettingsRegistry.RANDOM_INBOUND_PORT.key])
        assertEquals("9091", upgradeStore[SettingsRegistry.CORE_BOX_API_PORT.key])
        assertEquals("true", upgradeStore[SettingsRegistry.ENABLE_TUN_ROUTING.key])
        assertEquals("true", upgradeStore[SettingsRegistry.BLOCK_UNOWNED_TUN_STRICT.key])
    }

    @Test fun managedSettingsEnforcementGeneratesHardenedSingBoxConfig() {
        val insecure = GeneratorSettings(
            vpnMode = false,
            enableTunRouting = false,
            blockUnownedTun = false,
            blockUnownedTunStrict = false,
            lanSharingEnabled = true,
            inboundAddress = "0.0.0.0",
            mixedAuth = false,
            mixedUsername = "app-user",
            mixedPassword = "01234567890123456789012345678901",
            appProxyEnabled = true,
            httpProxyEnabled = true,
            customInboundJson = """{"inbounds":[{"type":"socks","listen":"0.0.0.0","listen_port":9999}]}""",
            apiPort = 9091,
            clashApiEnabled = true,
            clashApiPort = 9090,
        )

        // Unmanaged passes through unchanged.
        assertEquals(insecure, ManagedRuntimePolicy.enforceSettings(insecure, managed = false, sdkInt = 34))

        // Managed forces every security invariant on.
        val enforced = ManagedRuntimePolicy.enforceSettings(insecure, managed = true, sdkInt = 34)
        assertTrue(enforced.vpnMode)
        assertTrue(enforced.enableTunRouting)
        assertTrue(enforced.blockUnownedTun)
        assertTrue(enforced.blockUnownedTunStrict)
        assertFalse(enforced.lanSharingEnabled)
        assertEquals(SettingsRegistry.LOOPBACK_ADDRESS, enforced.inboundAddress)
        assertTrue(enforced.mixedAuth)
        assertFalse(enforced.httpProxyEnabled)
        assertTrue(enforced.apiPort < 0)
        assertFalse(enforced.clashApiEnabled)
        assertTrue(enforced.clashApiPort < 0)

        // Feed enforced settings into real ConfigGenerator and inspect generated sing-box JSON.
        val profile = Socks().apply { server = "198.51.100.10"; serverPort = 1080 }
        val built = ConfigGenerator(ProfileProvider { profile }, enforced).build(1L)
        assertNull(built.error)
        VpnListenerPolicy.check(built.coreConfig)

        val root = JsonInput.parseObject(built.coreConfig)
        val inbounds = root.array("inbounds").filterIsInstance<JsonObject>()
        assertTrue(inbounds.any { it.string("type") == "tun" })
        val nonTun = inbounds.filter { it.string("type") != "tun" }
        assertTrue("No custom non-loopback listener allowed", nonTun.all { it.string("listen") == "127.0.0.1" })
        assertTrue("All local proxy listeners must require auth", nonTun.all { it.array("users").size == 1 })

        // Verify strict unowned TUN guard rule is present.
        val route = root.obj("route")
        assertTrue(route.bool("find_process"))
        val strictGuards = route.array("rules").filterIsInstance<JsonObject>().filter { rule ->
            rule.string("action") == "reject" &&
                rule.array("rules").filterIsInstance<JsonObject>().any { it.contains("package_name_regex") }
        }
        assertEquals(1, strictGuards.size)

        // Verify neither Clash API nor sing-box TCP API listener/dashboard is exposed (listen_port == 0 stats-only).
        val experimental = root.obj("experimental")
        assertFalse(experimental.contains("clash_api"))
        val services = root.array("services").filterIsInstance<JsonObject>()
        for (svc in services) {
            assertEquals("API service must not open a TCP port when apiPort < 0", 0, svc.int("listen_port"))
            assertFalse("API service must not enable dashboard when apiPort < 0", svc.contains("dashboard"))
        }
    }

    @Test fun managedModeForceDisablesKillSwitch() {
        assertFalse(ManagedRuntimePolicy.effectiveKillSwitch(userEnabled = true, managed = true))
        assertTrue(ManagedRuntimePolicy.effectiveKillSwitch(userEnabled = true, managed = false))
        assertFalse(ManagedRuntimePolicy.effectiveKillSwitch(userEnabled = false, managed = false))

        val enabled = GeneratorSettings(killSwitch = true)
        assertFalse(ManagedRuntimePolicy.enforceSettings(enabled, managed = true, sdkInt = 34).killSwitch)
        assertTrue(ManagedRuntimePolicy.enforceSettings(enabled, managed = false, sdkInt = 34).killSwitch)
    }

    @Test fun randomLocalPortAllocationRetriesCollisionsAndFailsClosed() {
        val sequence = ArrayDeque(listOf(41000, 41000, 41001))
        val allocated = ManagedRuntimePolicy.allocateRandomLocalPorts(portSupplier = { sequence.removeFirst() })
        assertEquals(41000, allocated.socksPort)
        assertEquals(41001, allocated.httpPort)

        // Exhaustion or socket failure MUST fail closed rather than falling back to fixed ports (10808/10809).
        assertThrows(ManagedPolicyViolationException::class.java) {
            ManagedRuntimePolicy.allocateRandomLocalPorts(
                portSupplier = { throw java.io.IOException("bind failed") },
                maxAttempts = 4,
            )
        }
        assertThrows(ManagedPolicyViolationException::class.java) {
            ManagedRuntimePolicy.allocateRandomLocalPorts(
                portSupplier = { 0 },
                maxAttempts = 4,
            )
        }
    }
}
