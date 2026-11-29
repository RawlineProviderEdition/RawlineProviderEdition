package app.rawline.mobile.policy

import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.SettingsRegistry
import app.rawline.mobile.database.SubUserInfo
import app.rawline.mobile.database.SubscriptionOptions
import app.rawline.mobile.group.DeviceDetails
import app.rawline.mobile.group.ProviderApps
import app.rawline.mobile.group.ProviderRouteStore
import app.rawline.mobile.group.RequestIdentity
import app.rawline.mobile.group.SubscriptionFetch
import app.rawline.mobile.outbound.BuildContext
import app.rawline.mobile.outbound.config.GeneratorSettings
import app.rawline.mobile.outbound.`import`.ProfileImport
import app.rawline.mobile.outbound.link.OutboundNameSanitizer
import app.rawline.mobile.outbound.types.Socks
import app.rawline.mobile.route.IncyAutoroutingFetcher
import app.rawline.mobile.route.ProviderRouting
import app.rawline.mobile.route.RouteProfile
import app.rawline.mobile.ui.route.RouteQuickSwitch
import app.rawline.mobile.update.UpdateChecker
import app.rawline.mobile.update.UpdateDiscoveryPolicy
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.util.Base64

class ProviderEditionFollowupTest {

    @Test
    fun updatePopupPromptsOncePerReleaseAndTargetsForkRepository() {
        assertEquals("RawlineProviderEdition/RawlineProviderEdition", UpdateChecker.REPOSITORY)
        assertEquals("https://github.com/RawlineProviderEdition/RawlineProviderEdition", UpdateChecker.REPOSITORY_URL)
        assertEquals("https://github.com/RawlineProviderEdition/RawlineProviderEdition/releases", UpdateChecker.RELEASES_PAGE)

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

        // End-to-end ProfileImport check on a real VLESS link with ?serverDescription=<base64> in fragment.
        val vless = "vless://11111111-1111-1111-1111-111111111111@example.org:443?encryption=none&type=tcp#%F0%9F%87%A9%F0%9F%87%AA%20Germany%3FserverDescription%3DSGVsbG8gd29ybGQ%3D"
        val imported = ProfileImport.parse(vless)
        assertEquals(1, imported.outbounds.size)
        val parsedVless = imported.outbounds.single()
        assertEquals("🇩🇪 Germany", parsedVless.name)
        assertEquals("🇩🇪 Germany", parsedVless.displayName())
        assertEquals("Hello world", parsedVless.displayServerDescription())
        assertEquals("Hello world", parsedVless.displaySubtitle())

        // XrayVless (XHTTP + TLS) with ?serverDescription=<base64> shows decoded description instead of "VLESS (Xray) / XHTTP / TLS".
        val ruDescB64 = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("Быстрый маршрут • YouTube".toByteArray(Charsets.UTF_8))
        val xrayLink = "vless://11111111-1111-1111-1111-111111111111@example.org:443?encryption=none&security=tls&type=xhttp#🇫🇮 Finland?serverDescription=$ruDescB64"
        val xrayImported = ProfileImport.parse(xrayLink).outbounds.single()
        assertEquals("VLESS (Xray) / XHTTP / TLS", xrayImported.displayProtocol())
        assertEquals("🇫🇮 Finland", xrayImported.displayName())
        assertEquals("Быстрый маршрут • YouTube", xrayImported.displayServerDescription())
        assertEquals("Быстрый маршрут • YouTube", xrayImported.displaySubtitle())

        // ProxyEntity storage round-trip preserves serverDescription for XrayVless, and dedupKey strips it.
        val storedXray = app.rawline.mobile.database.ProxyEntity().putOutbound(xrayImported)
        val reloadedXray = app.rawline.mobile.database.ProxyEntity(
            type = storedXray.type,
            name = storedXray.name,
            outboundJson = storedXray.outboundJson,
        )
        assertEquals("Быстрый маршрут • YouTube", reloadedXray.displayServerDescription())
        assertEquals("Быстрый маршрут • YouTube", reloadedXray.displaySubtitle())
        assertEquals("VLESS (Xray) / XHTTP / TLS", reloadedXray.displayProtocol())

        val plainXrayLink = "vless://11111111-1111-1111-1111-111111111111@example.org:443?encryption=none&security=tls&type=xhttp#🇫🇮 Finland"
        val plainXray = ProfileImport.parse(plainXrayLink).outbounds.single()
        assertEquals("", plainXray.displayServerDescription())
        assertEquals("VLESS (Xray) / XHTTP / TLS", plainXray.displaySubtitle())
        assertEquals(plainXray.exportJsonLink(stripMetadata = true), xrayImported.exportJsonLink(stripMetadata = true))

        // Query-string placement (?type=xhttp&serverDescription=<base64>#Name) is also accepted.
        val queryDescLink = "vless://11111111-1111-1111-1111-111111111111@example.org:443?encryption=none&security=tls&type=xhttp&serverDescription=U3RyZWFtaW5nIE5vZGU%3D#🇳🇱 NL-1"
        val queryImported = ProfileImport.parse(queryDescLink).outbounds.single()
        assertEquals("🇳🇱 NL-1", queryImported.displayName())
        assertEquals("Streaming Node", queryImported.displayServerDescription())
        assertEquals("Streaming Node", queryImported.displaySubtitle())

        // Invalid Base64 / non-UTF-8 falls back cleanly to protocol label without mojibake.
        val badB64Link = "vless://11111111-1111-1111-1111-111111111111@example.org:443?encryption=none&security=tls&type=xhttp#🇺🇸 US?serverDescription=!!!not-base64!!!"
        val badImported = ProfileImport.parse(badB64Link).outbounds.single()
        assertEquals("🇺🇸 US", badImported.displayName())
        assertEquals("", badImported.displayServerDescription())
        assertEquals("VLESS (Xray) / XHTTP / TLS", badImported.displaySubtitle())

        // Control chars / newlines inside decoded description are collapsed to single spaces.
        val multilineB64 = java.util.Base64.getEncoder().encodeToString("Line 1\n\tLine 2".toByteArray(Charsets.UTF_8))
        assertEquals("Line 1 Line 2", OutboundNameSanitizer.decodeServerDescription(multilineB64))

        // Already-saved legacy outbound with dirty name renders clean name and decoded description.
        val legacy = Socks().apply {
            server = "198.51.100.1"
            serverPort = 1080
            name = "🇯🇵 Tokyo?serverDescription=dGVzdA=="
        }
        assertEquals("🇯🇵 Tokyo", legacy.displayName())
        assertEquals("test", legacy.displayServerDescription())
        assertEquals("test", legacy.displaySubtitle())
    }

    @Test
    fun exactUserAutoroutingHeaderAndJsonSucceedEndToEndWithoutWarnings() {
        val exactHeader = "incy://autorouting/onadd/https://plainraw.com/json/e7192f46b437"
        val exactJson = """{"DirectSites":["geosite:private","geosite:category-ru"],"DomesticDNSType":"DoH","DomesticDNSIP":"77.88.8.8","isDefault":true,"DnsHosts":{},"LastUpdated":"","RouteOrder":"block-proxy-direct","ProxyIp":[],"RemoteDNSDomain":"https://cloudflare-dns.com/dns-query","BlockSites":[],"RemoteDNSType":"DoU","GlobalProxy":"true","ProxySites":[],"BlockIp":[],"Geoipurl":"https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geoip.dat","DomesticDNSDomain":"https://common.dot.dns.yandex.net/dns-query","UseChunkFiles":"true","id":"4F24A1C2-6488-48EF-9F21-B519F53CDDF7","Name":"OxyNet Routing [RU]","DomainStrategy":"IPIfNonMatch","RemoteDNSIP":"1.1.1.1","Geositeurl":"https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geosite.dat","FakeDNS":"true","DirectIp":["geoip:private","geoip:ru","geoip:by"]}"""
        val vless = "vless://11111111-1111-1111-1111-111111111111@example.org:443#Node"

        val payload = ProviderRouting.subscription(
            body = vless,
            header = "",
            autoroutingHeader = exactHeader,
        )
        assertTrue("Expected zero warnings, got ${payload.warnings}", payload.warnings.isEmpty())
        assertEquals(listOf(exactHeader), payload.autoroutingLinks)

        // Mixed DNS (stub ULA + public IPv4) succeeds without rejecting the host.
        val (commands, warnings) = IncyAutoroutingFetcher.resolveDirectives(
            links = payload.autoroutingLinks,
            transport = { url ->
                assertEquals("https://plainraw.com/json/e7192f46b437", url)
                IncyAutoroutingFetcher.HttpResponse(code = 200, body = exactJson.toByteArray(Charsets.UTF_8))
            },
            resolveHost = {
                listOf(
                    InetAddress.getByName("fc00::1"),
                    InetAddress.getByName("104.21.48.10"),
                )
            },
            skipDnsCheck = false,
        )
        assertTrue("Expected zero fetch warnings, got $warnings", warnings.isEmpty())
        assertEquals(1, commands.size)
        assertTrue(commands.single().activate)
        assertEquals("Incy", commands.single().provider)

        // Merge into a managed subscription and resolve runtime policy + DNS settings.
        val options = SubscriptionOptions(managedByProvider = true)
        val merged = ProviderRouteStore.mergeRouting(
            options = options,
            managed = true,
            commands = commands,
            nowSeconds = 1_700_000_000L,
            ownerGid = 42L,
        )
        assertTrue(merged)
        assertEquals(ManagedPolicyState.VALID.wire, options.policyState)
        assertEquals("Incy", options.routingProvider)

        val group = ProxyGroup(
            id = 42L,
            name = "OxyNet",
            url = "https://panel.example/sub/token",
            providerManaged = true,
            subOptions = options,
        )
        val resolution = ManagedRuntimePolicy.resolveRouting(
            group = group,
            groupRoute = RouteProfile.defaultProfile(),
            globalRoute = RouteProfile.defaultProfile(),
        )
        assertTrue("Expected Provider routing, got $resolution", resolution is ManagedRuntimePolicy.RoutingResolution.Provider)
        val allowed = resolution as ManagedRuntimePolicy.RoutingResolution.Provider
        assertEquals("OxyNet Routing [RU]", allowed.profile.name)
        val directSites = allowed.profile.rules.first { it.name == "DirectSites" }
        assertTrue(directSites.rule_set.containsAll(listOf("geosite:private", "geosite:category-ru")))
        val directIp = allowed.profile.rules.first { it.name == "DirectIp" }
        assertTrue(directIp.rule_set.containsAll(listOf("geoip:private", "geoip:ru", "geoip:by")))

        val settings = ProviderRouting.settings(allowed.document, GeneratorSettings())
        assertEquals("1.1.1.1", settings.remoteDns)
        assertEquals("https://common.dot.dns.yandex.net/dns-query", settings.directDns)
        assertTrue(settings.fakeDns)
    }

    @Test
    fun autoroutingLenientHeaderVariantsAndExceptionRedactionWork() {
        val vless = "vless://11111111-1111-1111-1111-111111111111@example.org:443#Node"
        val expected = "incy://autorouting/onadd/https://plainraw.com/json/e7192f46b437"

        // Accidental "autorouting:" prefix inside header value.
        val prefixed = ProviderRouting.subscription(body = vless, autoroutingHeader = "autorouting: $expected")
        assertTrue(prefixed.warnings.isEmpty())
        assertEquals(listOf(expected), prefixed.autoroutingLinks)

        // Percent-encoded header value.
        val pct = ProviderRouting.subscription(
            body = vless,
            autoroutingHeader = "incy%3A%2F%2Fautorouting%2Fonadd%2Fhttps%3A%2F%2Fplainraw.com%2Fjson%2Fe7192f46b437",
        )
        assertTrue(pct.warnings.isEmpty())
        assertEquals(listOf(expected), pct.autoroutingLinks)

        // Base64-encoded header value.
        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(expected.toByteArray(Charsets.UTF_8))
        val fromB64 = ProviderRouting.subscription(body = vless, autoroutingHeader = b64)
        assertTrue(fromB64.warnings.isEmpty())
        assertEquals(listOf(expected), fromB64.autoroutingLinks)

        // Deduplicated when header and body carry the same directive.
        val dup = ProviderRouting.subscription(body = "$expected\n$vless", autoroutingHeader = expected)
        assertTrue(dup.warnings.isEmpty())
        assertEquals(listOf(expected), dup.autoroutingLinks)

        // Transport exception containing secret URL path must be redacted in failure reason.
        val fail = IncyAutoroutingFetcher.fetchValidatedDocument(
            initialUrl = "https://plainraw.com/json/e7192f46b437",
            transport = { throw IOException("Reset on https://plainraw.com/json/e7192f46b437?key=secret") },
            resolveHost = { listOf(InetAddress.getByName("104.21.48.10")) },
            skipDnsCheck = false,
        )
        assertTrue(fail is IncyAutoroutingFetcher.FetchResult.Failure)
        val reason = (fail as IncyAutoroutingFetcher.FetchResult.Failure).reason
        assertTrue("Expected exception class in reason: $reason", reason.contains("IOException"))
        assertFalse("Must never leak secret token path: $reason", reason.contains("e7192f46b437"))
        assertFalse("Must never leak query secret: $reason", reason.contains("secret"))
    }

    @Test
    fun managedRoutingTargetOpensReadOnlyDetailsDirectlyWhenDocumentPresent() {
        val managedWithDoc = ProxyGroup(
            id = 7L,
            name = "OxyNet",
            url = "https://panel.example/sub/token",
            providerManaged = true,
            subOptions = SubscriptionOptions(
                managedByProvider = true,
                providerRouting = """{"Name":"OxyNet Routing [RU]"}""",
            ),
        )
        assertEquals(7L to true, RouteQuickSwitch.managedRoutingTarget(managedWithDoc))

        val managedEmpty = ProxyGroup(
            id = 8L,
            name = "OxyNet",
            url = "https://panel.example/sub/token",
            providerManaged = true,
            subOptions = SubscriptionOptions(managedByProvider = true, providerRouting = ""),
        )
        assertEquals(8L to false, RouteQuickSwitch.managedRoutingTarget(managedEmpty))

        val managedOff = ProxyGroup(
            id = 9L,
            name = "OxyNet",
            url = "https://panel.example/sub/token",
            providerManaged = true,
            subOptions = SubscriptionOptions(managedByProvider = true, providerRouting = "off"),
        )
        assertEquals(9L to false, RouteQuickSwitch.managedRoutingTarget(managedOff))

        val unmanaged = ProxyGroup(
            id = 10L,
            name = "Regular",
            url = "https://example.org/sub",
            providerManaged = false,
        )
        assertNull(RouteQuickSwitch.managedRoutingTarget(unmanaged))
        assertNull(RouteQuickSwitch.managedRoutingTarget(null))
    }

    @Test
    fun subscriptionFetchNeverSpoofsV2rayNgUserAgentOnHtmlDecoyPage() {
        val device = DeviceDetails(hwid = "abc123", os = "Android", osVersion = "15", model = "Pixel 9")
        val identity = RequestIdentity.defaultIdentity(device = device)
        val commitHash = app.rawline.mobile.BuildConfig.BUILD_COMMIT_HASH
        assertTrue("Expected 7-char lowercase hex commit hash, got '$commitHash'", commitHash.matches(Regex("[0-9a-f]{7}")))
        val expectedUa = "Happ/3.0 RWPE-7XLESLA56TXZ44HQ92-$commitHash"
        assertEquals(expectedUa, RequestIdentity.defaultUserAgent())
        assertEquals(expectedUa, identity.userAgent)
        assertEquals("Happ/3.0 RWPE-7XLESLA56TXZ44HQ92-a1b2c3d", RequestIdentity.formatDefaultUserAgent("a1b2c3d"))
        assertEquals("Happ/3.0 RWPE-7XLESLA56TXZ44HQ92", RequestIdentity.formatDefaultUserAgent(""))

        val seenUserAgents = mutableListOf<String>()
        val result = SubscriptionFetch.request("https://sub.example/token", identity) { _, reqIdentity ->
            seenUserAgents.add(reqIdentity.userAgent)
            if (reqIdentity.userAgent == expectedUa) {
                SubscriptionFetch.Result("<!doctype html><html><body>Decoy error page</body></html>", SubUserInfo(), null)
            } else {
                SubscriptionFetch.Result("vless://11111111-1111-1111-1111-111111111111@1.1.1.1:1111#FakeDecoy", SubUserInfo(), null)
            }
        }

        assertEquals(listOf(expectedUa), seenUserAgents)
        assertTrue(result.body.startsWith("<!doctype html>"))
        assertFalse(result.body.contains("FakeDecoy"))
    }

    @Test
    fun providerAppsHandlesBothListAndListSetWithCommaFoldedScalarHeaders() {
        val headers = mapOf(
            "per-app-proxy-enable" to "1, 1",
            "per-app-proxy-mode" to "bypass, bypass",
            "per-app-proxy-list" to "com.legacy.app",
            "per-app-proxy-list-set" to "com.rawline.bank,com.rawline.gov",
        )
        val parsed = ProviderApps.readResult(header = { key -> headers[key].orEmpty() }, body = "")
        assertTrue(parsed is ProviderApps.ParseResult.Valid)
        assertEquals(
            ProviderApps(ProviderApps.BYPASS, listOf("com.rawline.bank", "com.rawline.gov")),
            (parsed as ProviderApps.ParseResult.Valid).apps,
        )
    }
}
