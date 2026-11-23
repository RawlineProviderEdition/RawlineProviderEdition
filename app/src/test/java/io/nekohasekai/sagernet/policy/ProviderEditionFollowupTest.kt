package app.rawline.mobile.policy

import app.rawline.mobile.database.SettingsRegistry
import app.rawline.mobile.group.DeviceDetails
import app.rawline.mobile.group.ProviderApps
import app.rawline.mobile.group.RequestIdentity
import app.rawline.mobile.outbound.BuildContext
import app.rawline.mobile.outbound.config.GeneratorSettings
import app.rawline.mobile.outbound.`import`.ProfileImport
import app.rawline.mobile.outbound.link.OutboundNameSanitizer
import app.rawline.mobile.outbound.types.Socks
import app.rawline.mobile.route.IncyAutoroutingFetcher
import app.rawline.mobile.route.ProviderRouting
import app.rawline.mobile.update.UpdateChecker
import app.rawline.mobile.update.UpdateDiscoveryPolicy
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.util.Base64

class ProviderEditionFollowupTest {

    @Test
    fun updatePopupPromptsOncePerReleaseAndTargetsForkRepository() {
        assertEquals("bloodofhadesx/RawlineMobile", UpdateChecker.REPOSITORY)

        // First discovery of versionCode 102 should auto-prompt.
        assertTrue(
            UpdateDiscoveryPolicy.shouldAutoPrompt(
                offerVersionCode = 102L,
                offerVersionName = "1.0.2",
                lastPromptedCode = 0L,
                lastPromptedVersion = "",
                inAppUpdater = true,
                autoCheckEnabled = true,
                uiVisible = false,
                managerBusy = false,
            )
        )
        // Same version in the same session must NOT pop up again after "Later".
        assertFalse(
            UpdateDiscoveryPolicy.shouldAutoPrompt(
                offerVersionCode = 102L,
                offerVersionName = "1.0.2",
                lastPromptedCode = 102L,
                lastPromptedVersion = "1.0.2",
                inAppUpdater = true,
                autoCheckEnabled = true,
                uiVisible = false,
                managerBusy = false,
            )
        )
        // A newer release (103) discovered later in the same session prompts again.
        assertTrue(
            UpdateDiscoveryPolicy.shouldAutoPrompt(
                offerVersionCode = 103L,
                offerVersionName = "1.0.3",
                lastPromptedCode = 102L,
                lastPromptedVersion = "1.0.2",
                inAppUpdater = true,
                autoCheckEnabled = true,
                uiVisible = false,
                managerBusy = false,
            )
        )
        // Never interrupts active update dialog or running download/install, or disabled auto-check.
        assertFalse(
            UpdateDiscoveryPolicy.shouldAutoPrompt(103L, "1.0.3", 0L, "", true, true, uiVisible = true, managerBusy = false)
        )
        assertFalse(
            UpdateDiscoveryPolicy.shouldAutoPrompt(103L, "1.0.3", 0L, "", true, true, uiVisible = false, managerBusy = true)
        )
        assertFalse(
            UpdateDiscoveryPolicy.shouldAutoPrompt(103L, "1.0.3", 0L, "", true, autoCheckEnabled = false, uiVisible = false, managerBusy = false)
        )
        // Legacy tag-only offer (versionCode = 0) deduplicates by versionName.
        assertTrue(
            UpdateDiscoveryPolicy.shouldAutoPrompt(0L, "1.0.5", 0L, "", true, true, false, false)
        )
        assertFalse(
            UpdateDiscoveryPolicy.shouldAutoPrompt(0L, "1.0.5", 0L, "1.0.5", true, true, false, false)
        )
    }

    @Test
    fun providerSettingsBuildContextAndRequestIdentityLocksAreEnforced() {
        val weakenedSettings = GeneratorSettings(
            blockQuic = false,
            bypassLan = false,
            privateRanges = listOf("1.2.3.4/32"),
            httpProxyAuth = false,
        )
        val enforcedSettings = ManagedRuntimePolicy.enforceProviderSettings(weakenedSettings)
        assertTrue(enforcedSettings.blockQuic)
        assertTrue(enforcedSettings.bypassLan)
        assertEquals(SettingsRegistry.DEFAULT_PRIVATE_RANGES, enforcedSettings.privateRanges)
        assertTrue(enforcedSettings.httpProxyAuth)

        val weakenedContext = BuildContext(
            skipCert = true,
            utlsFingerprint = "chrome",
            xrayUseSystemCA = true,
        )
        val enforcedContext = ManagedRuntimePolicy.enforceBuildContext(weakenedContext)
        assertFalse(enforcedContext.skipCert)
        assertEquals("", enforcedContext.utlsFingerprint)
        assertFalse(enforcedContext.xrayUseSystemCA)

        val device = DeviceDetails(hwid = "abc123", os = "Android", osVersion = "15", model = "Pixel 9")
        val identity = RequestIdentity.defaultIdentity(device = device, userAgent = "Happ/3.0 Rawline/1.0")
        assertEquals("Happ/3.0 Rawline/1.0", identity.userAgent)
        assertTrue(identity.sendHwid)
        assertFalse(identity.sendHwidInCookie)
        assertFalse(identity.allowInsecureRequests)
        assertEquals(
            listOf(
                "x-hwid" to "abc123",
                "x-device-os" to "Android",
                "x-ver-os" to "15",
                "x-device-model" to "Pixel 9",
            ),
            identity.headers(),
        )
    }

    @Test
    fun providerRoutingHandlesRealWorldFormatsWithoutDamagedRoutingErrors() {
        // 1. JSON with null arrays, comma-separated string list, case-insensitive keys, ext: tags, and a bad IP entry.
        val messyJson = """
            {
              "name": "OxyNet Custom",
              "globalproxy": true,
              "directSites": "geosite:private, ext:geosite_ru.dat:category-ru, full:gosuslugi.ru",
              "directIp": ["GeoIP:ru", "ext:geoip.dat:private", "192.168.0.0/16", "#comment", "not-an-ip-entry"],
              "ProxySites": null,
              "ProxyIp": null,
              "BlockSites": [],
              "BlockIp": ""
            }
        """.trimIndent()
        val urlSafeUnpadded = Base64.getUrlEncoder().withoutPadding().encodeToString(("\uFEFF" + messyJson).toByteArray(Charsets.UTF_8))
        val parsed = ProviderRouting.parse("happ://routing/onadd/$urlSafeUnpadded", "Happ")
        assertTrue(parsed.activate)
        assertFalse(parsed.off)
        val doc = parsed.document!!
        assertEquals("OxyNet Custom", doc.string("Name"))

        val profile = ProviderRouting.profile(doc, "Happ")
        assertEquals("OxyNet Custom", profile.name)
        val directSites = profile.rules.first { it.name == "DirectSites" }
        assertTrue(directSites.rule_set.contains("geosite:private"))
        assertTrue(directSites.rule_set.contains("geosite:category-ru"))
        assertTrue(directSites.domain.contains("gosuslugi.ru"))

        val directIp = profile.rules.first { it.name == "DirectIp" }
        assertTrue(directIp.rule_set.contains("geoip:ru"))
        assertTrue(directIp.rule_set.contains("geoip:private"))
        assertTrue(directIp.ip_cidr.contains("192.168.0.0/16"))

        // 2. Remote HTTPS URL inside happ://routing/onadd/https://... or bare https:// header routes to autoroutingLinks with 0 warnings.
        val vless = "vless://11111111-1111-1111-1111-111111111111@example.org:443#Node"
        val fromHappRemote = ProviderRouting.subscription(
            body = vless,
            header = "happ://routing/onadd/https://plainraw.com/json/abc123",
        )
        assertTrue("Unexpected warnings: ${fromHappRemote.warnings}", fromHappRemote.warnings.isEmpty())
        assertEquals(listOf("happ://routing/onadd/https://plainraw.com/json/abc123"), fromHappRemote.autoroutingLinks)

        val fromBareHttps = ProviderRouting.subscription(
            body = vless,
            header = "https://plainraw.com/json/abc123",
        )
        assertTrue(fromBareHttps.warnings.isEmpty())
        assertEquals(listOf("incy://autorouting/onadd/https://plainraw.com/json/abc123"), fromBareHttps.autoroutingLinks)

        // 3. Boolean routing header ("1") produces zero warnings.
        val fromBool = ProviderRouting.subscription(body = vless, header = "1")
        assertTrue(fromBool.warnings.isEmpty())
        assertTrue(fromBool.commands.isEmpty())

        // 4. Base64-encoded subscription body containing #autorouting: comment extracts link cleanly.
        val bodyWithComment = "#autorouting: incy://autorouting/onadd/https://plainraw.com/json/xyz\n$vless"
        val b64Body = Base64.getUrlEncoder().withoutPadding().encodeToString(bodyWithComment.toByteArray(Charsets.UTF_8))
        val fromB64Body = ProviderRouting.subscription(body = b64Body)
        assertTrue(fromB64Body.warnings.isEmpty())
        assertEquals(listOf("incy://autorouting/onadd/https://plainraw.com/json/xyz"), fromB64Body.autoroutingLinks)

        // 5. JSON-array wrapped Happ routing profile parses cleanly.
        val arrayWrapped = """[{"Name":"ArrayProfile","GlobalProxy":true,"DirectSites":["geosite:ru"]}]"""
        val arrayParsed = ProviderRouting.parse("happ://routing/onadd/${Base64.getUrlEncoder().withoutPadding().encodeToString(arrayWrapped.toByteArray(Charsets.UTF_8))}")
        assertEquals("ArrayProfile", arrayParsed.document!!.string("Name"))

        // 6. Base64-wrapped autorouting URL in `routing` header routes to autoroutingLinks with 0 warnings.
        val b64Auto = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("incy://autorouting/onadd/https://plainraw.com/json/b64link".toByteArray(Charsets.UTF_8))
        val fromB64Header = ProviderRouting.subscription(body = vless, header = b64Auto)
        assertTrue("Unexpected warnings: ${fromB64Header.warnings}", fromB64Header.warnings.isEmpty())
        assertEquals(listOf("incy://autorouting/onadd/https://plainraw.com/json/b64link"), fromB64Header.autoroutingLinks)
    }

    @Test
    fun autoroutingFetcherWorksThroughFakeDnsProxyWhileStillBlockingLiteralPrivateIps() {
        val validJson = """{"Name":"OxyNet","GlobalProxy":"true","DirectSites":["geosite:ru"],"DirectIp":["geoip:ru"]}"""
        // Even if local DNS returns FakeIP fc00::1, skipDnsCheck = true (VPN proxy active) succeeds for public domain.
        val proxied = IncyAutoroutingFetcher.fetchValidatedDocument(
            initialUrl = "https://plainraw.com/json/secret123",
            transport = { IncyAutoroutingFetcher.HttpResponse(code = 200, body = ("\uFEFF$validJson").toByteArray(Charsets.UTF_8)) },
            resolveHost = { listOf(InetAddress.getByName("fc00::1")) },
            skipDnsCheck = true,
        )
        assertTrue("Expected success when proxying over VPN, got $proxied", proxied is IncyAutoroutingFetcher.FetchResult.Success)

        // Literal private/loopback/ULA IPs and localhost MUST STILL be blocked even when skipDnsCheck = true.
        for (blocked in listOf(
            "https://127.0.0.1/json/secret",
            "https://10.0.0.1/json/secret",
            "https://192.168.1.1/json/secret",
            "https://[::1]/json/secret",
            "https://[fc00::1]/json/secret",
            "https://localhost/json/secret",
        )) {
            val res = IncyAutoroutingFetcher.fetchValidatedDocument(
                initialUrl = blocked,
                transport = { error("Transport must never be called for $blocked") },
                skipDnsCheck = true,
            )
            assertTrue("Expected blocked failure for $blocked", res is IncyAutoroutingFetcher.FetchResult.Failure)
        }
    }

    @Test
    fun appProxyListSetPrioritizedOverAppProxyListAndPerAppProxyList() {
        val headers = mapOf(
            "app-proxy-enable" to "1",
            "app-proxy-mode" to "bypass",
            "app-proxy-list" to "com.incy.only.app",
            "per-app-proxy-list" to "com.legacy.app",
            "app-proxy-list-set" to "com.rawline.bank,com.rawline.gov",
        )
        val res = ProviderApps.readResult(header = { key -> headers[key].orEmpty() }, body = "")
        assertTrue(res is ProviderApps.ParseResult.Valid)
        val apps = (res as ProviderApps.ParseResult.Valid).apps
        assertEquals(ProviderApps.BYPASS, apps.mode)
        assertEquals(listOf("com.rawline.bank", "com.rawline.gov"), apps.packages)

        // Also works with per-app-proxy-mode + app-proxy-list-set + URL-safe unpadded base64.
        val encodedSet = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("ru.sberbankmobile,ru.tinkoff.mb".toByteArray(Charsets.UTF_8))
        val mixed = mapOf(
            "per-app-proxy-mode" to "bypass",
            "app-proxy-list" to "com.incy.fallback",
            "app-proxy-list-set" to encodedSet,
        )
        val mixedRes = ProviderApps.readResult(header = { key -> mixed[key].orEmpty() }, body = "")
        assertEquals(
            ProviderApps(ProviderApps.BYPASS, listOf("ru.sberbankmobile", "ru.tinkoff.mb")),
            (mixedRes as ProviderApps.ParseResult.Valid).apps,
        )

        // Falls back to app-proxy-list when app-proxy-list-set is absent.
        val fallback = mapOf(
            "app-proxy-mode" to "proxy",
            "app-proxy-list" to "org.telegram.messenger",
        )
        val fallbackRes = ProviderApps.readResult(header = { key -> fallback[key].orEmpty() }, body = "")
        assertEquals(
            ProviderApps(ProviderApps.PROXY, listOf("org.telegram.messenger")),
            (fallbackRes as ProviderApps.ParseResult.Valid).apps,
        )
    }

    @Test
    fun serverDescriptionQueryParamIsStrippedFromServerNames() {
        assertEquals(
            "🇩🇪 Germany",
            OutboundNameSanitizer.sanitize("🇩🇪 Germany?serverDescription=SGVsbG8gd29ybGQ="),
        )
        assertEquals(
            "🇩🇪 Germany",
            OutboundNameSanitizer.sanitize("🇩🇪 Germany ?serverDescription=SGVsbG8gd29ybGQ%3D"),
        )
        assertEquals(
            "🇫🇮 Finland?tag=fast",
            OutboundNameSanitizer.sanitize("🇫🇮 Finland?serverDescription=YWJjMTIz&tag=fast"),
        )
        assertEquals(
            "🇫🇮 Finland?tag=fast",
            OutboundNameSanitizer.sanitize("🇫🇮 Finland?tag=fast&serverDescription=YWJjMTIz"),
        )
        assertEquals(
            "🇳🇱 Netherlands",
            OutboundNameSanitizer.sanitize("🇳🇱 Netherlands%3FserverDescription%3DSGVsbG8%3D"),
        )
        assertEquals(
            "🇺🇸 USA #1 (Fast)",
            OutboundNameSanitizer.sanitize("🇺🇸 USA #1 (Fast)"),
        )

        // End-to-end ProfileImport check on a real VLESS link with ?serverDescription=<base64>.
        val vless = "vless://11111111-1111-1111-1111-111111111111@example.org:443?encryption=none&type=tcp#%F0%9F%87%A9%F0%9F%87%AA%20Germany%3FserverDescription%3DSGVsbG8gd29ybGQ%3D"
        val imported = ProfileImport.parse(vless)
        assertEquals(1, imported.outbounds.size)
        assertEquals("🇩🇪 Germany", imported.outbounds.single().name)
        assertEquals("🇩🇪 Germany", imported.outbounds.single().displayName())

        // Already-saved legacy outbound with dirty name renders clean in displayName().
        val legacy = Socks().apply {
            server = "198.51.100.1"
            serverPort = 1080
            name = "🇯🇵 Tokyo?serverDescription=dGVzdA=="
        }
        assertEquals("🇯🇵 Tokyo", legacy.displayName())
    }
}
