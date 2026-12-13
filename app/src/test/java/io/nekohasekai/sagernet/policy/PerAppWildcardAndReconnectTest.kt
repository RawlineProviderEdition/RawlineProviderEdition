package app.rawline.mobile.policy

import app.rawline.mobile.bg.PerAppReconnectPolicy
import app.rawline.mobile.bg.TunApplicationPolicy
import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.SubscriptionOptions
import app.rawline.mobile.group.ProviderApps
import app.rawline.mobile.outbound.config.AppPackageMatcher
import app.rawline.mobile.outbound.config.VpnAppGuard
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class PerAppWildcardAndReconnectTest {

    private fun b64(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    @Test
    fun wildcardMatchingAndValidationFollowStrictPrefixBoundaries() {
        assertTrue(AppPackageMatcher.isWildcard("ru.*"))
        assertTrue(AppPackageMatcher.isWildcard("com.yandex.*"))
        assertTrue(AppPackageMatcher.isWildcard("ru.sber.bank.*"))
        assertTrue(AppPackageMatcher.isValidEntry("ru.*"))
        assertTrue(AppPackageMatcher.isValidEntry("ru.sberbankmobile"))

        // Reject unsafe or malformed wildcard expressions.
        for (invalid in listOf("*", ".*", "ru*", "ru.**", "ru.*.*", "123.*", "ru..*", "com.foo.*.bar", "")) {
            assertFalse("Expected invalid wildcard: $invalid", AppPackageMatcher.isWildcard(invalid))
            assertFalse("Expected invalid entry: $invalid", AppPackageMatcher.isValidEntry(invalid))
        }

        // Prefix wildcard boundary checks.
        assertTrue(AppPackageMatcher.matches("ru.sberbankmobile", "ru.*"))
        assertTrue(AppPackageMatcher.matches("ru.ozon.app.android", "ru.*"))
        assertFalse(AppPackageMatcher.matches("rust.app", "ru.*"))
        assertFalse(AppPackageMatcher.matches("com.ru.app", "ru.*"))
        assertFalse(AppPackageMatcher.matches("ru.", "ru.*"))

        // Multi-segment wildcard.
        assertTrue(AppPackageMatcher.matches("com.yandex.browser", "com.yandex.*"))
        assertTrue(AppPackageMatcher.matches("com.yandex.maps.nav", "com.yandex.*"))
        assertFalse(AppPackageMatcher.matches("com.yandexx.browser", "com.yandex.*"))

        // Exact package names still match strictly.
        assertTrue(AppPackageMatcher.matches("org.telegram.messenger", "org.telegram.messenger"))
        assertFalse(AppPackageMatcher.matches("org.telegram.messenger.web", "org.telegram.messenger"))
    }

    @Test
    fun runtimeExpansionDeduplicatesAndPreservesUninstalledExactEntries() {
        val installed = listOf(
            "ru.sberbankmobile",
            "ru.ozon.app.android",
            "rust.app",
            "com.ru.app",
            "com.yandex.browser",
            "com.google.chrome",
        )
        val expanded = AppPackageMatcher.expand(
            patterns = listOf("ru.*", "ru.sberbankmobile", "com.yandex.*", "com.future.uninstalled", "ru.*"),
            installedPackages = installed,
        )
        assertEquals(
            listOf(
                "ru.ozon.app.android",
                "ru.sberbankmobile",
                "com.yandex.browser",
                "com.future.uninstalled",
            ),
            expanded,
        )
    }

    @Test
    fun providerAppsParsesAndPersistsRawWildcardsAcrossHeaderBase64AndUrlSources() {
        // Direct CSV header with raw wildcards + exact package.
        val csv = ProviderApps.parseResult(mapOf(
            "per-app-proxy-enable" to "1",
            "per-app-proxy-mode" to "bypass",
            "per-app-proxy-list-set" to "ru.*, com.yandex.*, org.telegram.messenger, *, ru*",
        )) as ProviderApps.ParseResult.Valid
        assertEquals(ProviderApps.BYPASS, csv.apps.mode)
        assertEquals(listOf("ru.*", "com.yandex.*", "org.telegram.messenger"), csv.apps.packages)

        // JSON persistence keeps raw wildcard strings unexpanded.
        val reloaded = ProviderApps.fromJson(csv.apps.toJson())
        assertEquals(csv.apps, reloaded)

        // Single raw wildcard value must not be misdetected as Base64.
        val singleWildcard = ProviderApps.parseResult(mapOf(
            "per-app-proxy-mode" to "bypass",
            "per-app-proxy-list-set" to "ru.*",
        )) as ProviderApps.ParseResult.Valid
        assertEquals(listOf("ru.*"), singleWildcard.apps.packages)

        // Base64-encoded wildcard list decodes and stores raw wildcards.
        val fromB64 = ProviderApps.parseResult(mapOf(
            "per-app-proxy-mode" to "bypass",
            "per-app-proxy-list-set" to b64("ru.*\ncom.yandex.*"),
        )) as ProviderApps.ParseResult.Valid
        assertEquals(listOf("ru.*", "com.yandex.*"), fromB64.apps.packages)

        // URL-fetched plain text list preserves raw wildcards.
        val fromUrl = ProviderApps.readResult(
            header = { key ->
                when (key) {
                    "per-app-proxy-enable" -> "1"
                    "per-app-proxy-mode" -> "bypass"
                    "per-app-proxy-list-set" -> "https://example.com/apps.txt"
                    else -> ""
                }
            },
            body = "",
            fetch = { "ru.*\ncom.vkontakte.android\nnot_valid_*" },
        ) as ProviderApps.ParseResult.Valid
        assertEquals(listOf("ru.*", "com.vkontakte.android"), fromUrl.apps.packages)
    }

    @Test
    fun vpnAppGuardAndTunApplicationPolicyExpandWildcardsConsistently() {
        val uidMap = mapOf(
            10001 to listOf("com.google.chrome"),
            10002 to listOf("ru.sberbankmobile"),
            10003 to listOf("rust.app"),
            10004 to listOf("com.ru.app"),
            10005 to listOf("com.shared.a", "ru.ozon.app.android"),
            10006 to listOf("app.rawline.mobile"),
        )
        val installed = uidMap.values.flatten()
        val patterns = listOf("ru.*", "ru.sberbankmobile")

        // Bypass mode: UIDs owning any ru.* app are excluded from TUN guard; rust.app and com.ru.app stay allowed.
        assertEquals(
            listOf(10001, 10003, 10004, 10006),
            VpnAppGuard.allowedUids(uidMap, patterns.toSet(), bypass = true),
        )
        val bypassTun = TunApplicationPolicy.resolve(
            app = "app.rawline.mobile",
            included = emptyList(),
            excluded = patterns,
            installedPackages = installed,
        )
        assertEquals(emptyList<String>(), bypassTun.included)
        assertEquals(
            listOf("ru.ozon.app.android", "ru.sberbankmobile", "app.rawline.mobile"),
            bypassTun.excluded,
        )

        // Proxy-only mode: only UIDs matching ru.* are allowed; TunApplicationPolicy resolves and deduplicates.
        assertEquals(
            listOf(10002, 10005),
            VpnAppGuard.allowedUids(uidMap, patterns.toSet(), bypass = false),
        )
        val includeTun = TunApplicationPolicy.resolve(
            app = "app.rawline.mobile",
            included = listOf("ru.*", "ru.sberbankmobile", "app.rawline.mobile"),
            excluded = emptyList(),
            installedPackages = installed,
        )
        assertEquals(listOf("ru.ozon.app.android", "ru.sberbankmobile"), includeTun.included)
        assertEquals(emptyList<String>(), includeTun.excluded)

        // Proxy-only mode fails closed if wildcard matches zero installed apps.
        assertThrows(IllegalArgumentException::class.java) {
            TunApplicationPolicy.resolve(
                app = "app.rawline.mobile",
                included = listOf("jp.*"),
                excluded = emptyList(),
                installedPackages = installed,
            )
        }
    }

    @Test
    fun packageAddedReconnectPolicyRespectsUpdatesStateAndWildcardMatches() {
        // Normal app updates (EXTRA_REPLACING = true for an already-tracked app with same UID) must never trigger reconnect.
        assertFalse(PerAppReconnectPolicy.isEligiblePackageAdded(PerAppReconnectPolicy.ACTION_PACKAGE_ADDED, isReplacing = true, packageName = "ru.sberbankmobile"))
        assertFalse(
            PerAppReconnectPolicy.isEligiblePackageAdded(
                PerAppReconnectPolicy.ACTION_PACKAGE_ADDED,
                isReplacing = true,
                packageName = "ru.sberbankmobile",
                wasAlreadyTracked = true,
                previousUid = 10250,
                addedUid = 10250,
            )
        )
        // Installing over an untracked stub / removed-with-data package or with a changed UID must trigger reconnect.
        assertTrue(
            PerAppReconnectPolicy.isEligiblePackageAdded(
                PerAppReconnectPolicy.ACTION_PACKAGE_ADDED,
                isReplacing = true,
                packageName = "ru.sberbankmobile",
                wasAlreadyTracked = false,
                previousUid = null,
                addedUid = 10310,
            )
        )
        assertTrue(
            PerAppReconnectPolicy.isEligiblePackageAdded(
                PerAppReconnectPolicy.ACTION_PACKAGE_ADDED,
                isReplacing = true,
                packageName = "ru.sberbankmobile",
                wasAlreadyTracked = true,
                previousUid = 10250,
                addedUid = 10310,
            )
        )
        assertFalse(PerAppReconnectPolicy.isEligiblePackageAdded("android.intent.action.PACKAGE_REMOVED", isReplacing = false, packageName = "ru.sberbankmobile"))
        assertFalse(PerAppReconnectPolicy.isEligiblePackageAdded(PerAppReconnectPolicy.ACTION_PACKAGE_ADDED, isReplacing = false, packageName = ""))
        assertTrue(PerAppReconnectPolicy.isEligiblePackageAdded(PerAppReconnectPolicy.ACTION_PACKAGE_ADDED, isReplacing = false, packageName = "ru.sberbankmobile"))

        val bypassPolicy = PerAppReconnectPolicy.ActivePolicy(
            enabled = true,
            bypass = true,
            patterns = listOf("ru.*", "com.bank.exact"),
        )
        // Bypass mode: reconnect for any newly installed app (bypassed or non-bypassed) so both
        // VpnService.Builder exclusions and VpnAppGuard's static allowedUids snapshot stay current.
        assertTrue(PerAppReconnectPolicy.shouldReconnect(true, bypassPolicy, listOf("ru.sberbankmobile"), "app.rawline.mobile"))
        assertTrue(PerAppReconnectPolicy.shouldReconnect(true, bypassPolicy, listOf("com.bank.exact"), "app.rawline.mobile"))
        assertTrue(PerAppReconnectPolicy.shouldReconnect(true, bypassPolicy, listOf("com.game.other", "ru.ozon.app.android"), "app.rawline.mobile"))
        assertTrue(PerAppReconnectPolicy.shouldReconnect(true, bypassPolicy, listOf("rust.app", "com.ru.app"), "app.rawline.mobile"))
        // Self-package install must never trigger reconnect.
        assertFalse(PerAppReconnectPolicy.shouldReconnect(true, bypassPolicy, listOf("app.rawline.mobile"), "app.rawline.mobile"))

        // Stopped VPN or disabled per-app proxy must never trigger reconnect.
        assertFalse(PerAppReconnectPolicy.shouldReconnect(false, bypassPolicy, listOf("ru.sberbankmobile"), "app.rawline.mobile"))
        assertFalse(
            PerAppReconnectPolicy.shouldReconnect(
                true,
                bypassPolicy.copy(enabled = false),
                listOf("ru.sberbankmobile"),
                "app.rawline.mobile",
            )
        )

        // Proxy-only mode: reconnect only if newly installed app matches the allowed list.
        val proxyOnlyPolicy = PerAppReconnectPolicy.ActivePolicy(
            enabled = true,
            bypass = false,
            patterns = listOf("com.yandex.*"),
        )
        assertTrue(PerAppReconnectPolicy.shouldReconnect(true, proxyOnlyPolicy, listOf("com.yandex.browser"), "app.rawline.mobile"))
        assertFalse(PerAppReconnectPolicy.shouldReconnect(true, proxyOnlyPolicy, listOf("com.google.chrome"), "app.rawline.mobile"))

        // Adaptive burst debounce: immediate (0 ms) for single install; 1750 ms once 2+ installs arrive within 1750 ms.
        assertEquals(
            0L,
            PerAppReconnectPolicy.computePackageAddedDelayMs(
                nowElapsedMs = 10_000L,
                lastAddedElapsedMs = -1L,
                hasPendingAdded = false,
            ),
        )
        assertEquals(
            PerAppReconnectPolicy.BURST_WINDOW_MS,
            PerAppReconnectPolicy.computePackageAddedDelayMs(
                nowElapsedMs = 10_800L,
                lastAddedElapsedMs = 10_000L,
                hasPendingAdded = false,
            ),
        )
        assertEquals(
            PerAppReconnectPolicy.BURST_WINDOW_MS,
            PerAppReconnectPolicy.computePackageAddedDelayMs(
                nowElapsedMs = 11_750L,
                lastAddedElapsedMs = 10_000L,
                hasPendingAdded = false,
            ),
        )
        assertEquals(
            0L,
            PerAppReconnectPolicy.computePackageAddedDelayMs(
                nowElapsedMs = 11_751L,
                lastAddedElapsedMs = 10_000L,
                hasPendingAdded = false,
            ),
        )
        assertEquals(
            PerAppReconnectPolicy.BURST_WINDOW_MS,
            PerAppReconnectPolicy.computePackageAddedDelayMs(
                nowElapsedMs = 20_000L,
                lastAddedElapsedMs = 10_000L,
                hasPendingAdded = true,
            ),
        )

        // Provider-managed per-app policy takes precedence over disabled user settings.
        val managedGroup = ProxyGroup(
            id = 10L,
            name = "Provider",
            url = "https://panel.example/sub",
            providerManaged = true,
            subOptions = SubscriptionOptions(
                managedByProvider = true,
                hideUrlAccepted = true,
                providerApps = ProviderApps(ProviderApps.BYPASS, listOf("ru.*")).toJson(),
            ),
        )
        val resolved = PerAppReconnectPolicy.resolveActivePolicy(
            group = managedGroup,
            userProxyApps = false,
            userBypass = false,
            userIndividual = "",
        )
        assertTrue(resolved.enabled)
        assertTrue(resolved.bypass)
        assertEquals(listOf("ru.*"), resolved.patterns)
        assertTrue(PerAppReconnectPolicy.shouldReconnect(true, resolved, listOf("ru.tinkoff.mb"), "app.rawline.mobile"))
        assertTrue(PerAppReconnectPolicy.shouldReconnect(true, resolved, listOf("com.example.other"), "app.rawline.mobile"))
    }
}
