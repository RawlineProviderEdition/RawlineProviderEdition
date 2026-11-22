package app.rawline.mobile.policy

import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.SubscriptionOptions
import app.rawline.mobile.group.ProviderApps
import app.rawline.mobile.group.ProviderRouteStore
import app.rawline.mobile.bg.TunApplicationPolicy
import app.rawline.mobile.outbound.config.VpnAppGuard
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class ManagedProviderAppsTest {

    private fun b64(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    @Test fun bareBase64AndPrefixedBase64ForListSetAndList() {
        val bare = b64("com.google.chrome,org.telegram.messenger\nru.sberbankmobile")
        val fromListSet = ProviderApps.parseResult(mapOf(
            "per-app-proxy-enable" to "1",
            "per-app-proxy-mode" to "bypass",
            "per-app-proxy-list-set" to bare,
        ))
        assertTrue(fromListSet is ProviderApps.ParseResult.Valid)
        val apps = (fromListSet as ProviderApps.ParseResult.Valid).apps
        assertEquals(ProviderApps.BYPASS, apps.mode)
        assertEquals(listOf("com.google.chrome", "org.telegram.messenger", "ru.sberbankmobile"), apps.packages)

        val prefixed = ProviderApps.parseResult(mapOf(
            "per-app-proxy-mode" to "proxy",
            "per-app-proxy-list-set" to "base64:$bare",
        ))
        assertEquals(
            ProviderApps(ProviderApps.PROXY, listOf("com.google.chrome", "org.telegram.messenger", "ru.sberbankmobile")),
            (prefixed as ProviderApps.ParseResult.Valid).apps,
        )
    }

    @Test fun enableBypassProxyOffListSetAndListInvertModes() {
        // enable: 1 + bypass + CSV/newline
        val bypassCsv = ProviderApps.parseResult(mapOf(
            "per-app-proxy-enable" to "1",
            "per-app-proxy-mode" to "bypass",
            "per-app-proxy-list" to "ru.vk.app, ru.ozon.app.android\ncom.bank.client",
        )) as ProviderApps.ParseResult.Valid
        assertEquals(ProviderApps.BYPASS, bypassCsv.apps.mode)
        assertEquals(listOf("ru.vk.app", "ru.ozon.app.android", "com.bank.client"), bypassCsv.apps.packages)

        // proxy / on
        val proxyOn = ProviderApps.parseResult(mapOf(
            "per-app-proxy-mode" to "on",
            "per-app-proxy-list" to "com.example.one",
        )) as ProviderApps.ParseResult.Valid
        assertEquals(ProviderApps.PROXY, proxyOn.apps.mode)

        // off / enable=0
        val offMode = ProviderApps.parseResult(mapOf("per-app-proxy-mode" to "off")) as ProviderApps.ParseResult.Valid
        assertTrue(offMode.apps.off)
        val disableFlag = ProviderApps.parseResult(mapOf("per-app-proxy-enable" to "0", "per-app-proxy-list" to "com.a.b")) as ProviderApps.ParseResult.Valid
        assertTrue(disableFlag.apps.off)

        // list-set overrides list/list-invert
        val listSet = ProviderApps.parseResult(mapOf(
            "per-app-proxy-mode" to "proxy",
            "per-app-proxy-list" to "com.old.app",
            "per-app-proxy-list-set" to "com.new.app",
        )) as ProviderApps.ParseResult.Valid
        assertEquals(listOf("com.new.app"), listSet.apps.packages)

        // list-invert flips proxy -> bypass and bypass -> proxy
        val invertOn = ProviderApps.parseResult(mapOf(
            "per-app-proxy-mode" to "on",
            "per-app-proxy-list-invert" to "com.excluded.app",
        )) as ProviderApps.ParseResult.Valid
        assertEquals(ProviderApps.BYPASS, invertOn.apps.mode)
        assertEquals(listOf("com.excluded.app"), invertOn.apps.packages)

        val invertBypass = ProviderApps.parseResult(mapOf(
            "per-app-proxy-mode" to "bypass",
            "per-app-proxy-list-invert" to "com.only.app",
        )) as ProviderApps.ParseResult.Valid
        assertEquals(ProviderApps.PROXY, invertBypass.apps.mode)
    }

    @Test fun malformedBase64EmptyOrInvalidListReturnsInvalid() {
        assertTrue(ProviderApps.parseResult(emptyMap()) is ProviderApps.ParseResult.Absent)
        assertTrue(ProviderApps.parseResult(mapOf("per-app-proxy-mode" to "proxy", "per-app-proxy-list" to "!!!not-base64!!!")) is ProviderApps.ParseResult.Invalid)
        assertTrue(ProviderApps.parseResult(mapOf("per-app-proxy-mode" to "bypass", "per-app-proxy-list-set" to "   ")) is ProviderApps.ParseResult.Invalid)
        assertTrue(ProviderApps.parseResult(mapOf("per-app-proxy-mode" to "unknown", "per-app-proxy-list" to "com.a.b")) is ProviderApps.ParseResult.Invalid)
        assertTrue(ProviderApps.parseResult(mapOf("per-app-proxy-enable" to "1", "per-app-proxy-list" to "no_dots_here")) is ProviderApps.ParseResult.Invalid)
    }

    @Test fun installedAndNotYetInstalledPackagesResolveSafelyThroughVpnGuards() {
        val parsed = ProviderApps.parseResult(mapOf(
            "per-app-proxy-enable" to "1",
            "per-app-proxy-mode" to "bypass",
            "per-app-proxy-list-set" to b64("com.installed.bank,com.future.uninstalled.app"),
        )) as ProviderApps.ParseResult.Valid
        // Both installed and not-yet-installed package names are preserved in the policy.
        assertEquals(listOf("com.installed.bank", "com.future.uninstalled.app"), parsed.apps.packages)

        // UID resolution handles installed packages & shared UIDs without failing on absent packages.
        val uidMap = mapOf(10001 to listOf("com.browser.app"), 10002 to listOf("com.installed.bank"))
        assertEquals(listOf(10001), VpnAppGuard.allowedUids(uidMap, parsed.apps.packages.toSet(), bypass = true))

        // TunApplicationPolicy keeps our own app excluded from TUN in both bypass and include modes.
        val resolvedBypass = TunApplicationPolicy.resolve("app.rawline.mobile", emptyList(), parsed.apps.packages)
        assertTrue(resolvedBypass.excluded.contains("app.rawline.mobile"))
        assertTrue(resolvedBypass.excluded.contains("com.installed.bank"))
        assertTrue(resolvedBypass.excluded.contains("com.future.uninstalled.app"))

        val resolvedInclude = TunApplicationPolicy.resolve("app.rawline.mobile", listOf("app.rawline.mobile", "com.installed.bank"), emptyList())
        assertFalse(resolvedInclude.included.contains("app.rawline.mobile"))
        assertEquals(listOf("com.installed.bank"), resolvedInclude.included)
    }

    @Test fun managedOverrideIgnoresIgnoreImportRetainsLastKnownGoodAndFailsClosed() {
        val options = SubscriptionOptions(
            managedByProvider = true,
            hideUrlAccepted = true,
            providerIgnoreImport = true,
        )
        val group = ProxyGroup(id = 7L, name = "Managed", url = "https://corp.example/sub", subOptions = options)

        // Initial invalid policy with no last-known-good MUST mark invalid & block fail-closed.
        assertTrue(ProviderRouteStore.mergeApps(options, managed = true, result = ProviderApps.ParseResult.Invalid("bad base64")))
        assertTrue(options.appPolicyRequired)
        assertEquals(ManagedPolicyState.INVALID.wire, options.appPolicyState)
        assertTrue(ManagedRuntimePolicy.resolveAppPolicy(group) is ManagedRuntimePolicy.AppPolicyResolution.Blocked)

        // Valid policy applies even though providerIgnoreImport was originally true.
        val valid = ProviderApps(ProviderApps.BYPASS, listOf("com.bank.a", "com.bank.b"))
        assertTrue(ProviderRouteStore.mergeApps(options, managed = true, result = ProviderApps.ParseResult.Valid(valid), nowSeconds = 5000L))
        assertFalse(options.providerIgnoreImport)
        val applied = ManagedRuntimePolicy.resolveAppPolicy(group)
        assertEquals(ManagedRuntimePolicy.AppPolicyResolution.Apply(valid), applied)

        // Subsequent invalid or absent update MUST retain last-known-good policy.
        ProviderRouteStore.mergeApps(options, managed = true, result = ProviderApps.ParseResult.Invalid("broken update"))
        assertEquals(ManagedRuntimePolicy.AppPolicyResolution.Apply(valid), ManagedRuntimePolicy.resolveAppPolicy(group))
        ProviderRouteStore.mergeApps(options, managed = true, result = ProviderApps.ParseResult.Absent)
        assertEquals(ManagedRuntimePolicy.AppPolicyResolution.Apply(valid), ManagedRuntimePolicy.resolveAppPolicy(group))

        // Corrupt persisted JSON on a managed group MUST fail closed.
        options.providerApps = "{corrupt"
        assertTrue(ManagedRuntimePolicy.resolveAppPolicy(group) is ManagedRuntimePolicy.AppPolicyResolution.Blocked)
    }
}
