package app.rawline.mobile.route

import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.SubscriptionOptions
import app.rawline.mobile.group.ProviderRouteStore
import app.rawline.mobile.outbound.config.ConfigGenerator
import app.rawline.mobile.outbound.config.GeneratorSettings
import app.rawline.mobile.outbound.config.ProfileProvider
import app.rawline.mobile.outbound.config.RoutingInput
import app.rawline.mobile.outbound.json.JsonArray
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.types.Socks
import app.rawline.mobile.policy.ManagedPolicyState
import app.rawline.mobile.policy.ManagedRuntimePolicy
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress

class IncyAutoroutingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    companion object {
        private const val EXACT_HEADER_VALUE =
            "incy://autorouting/onadd/https://plainraw.com/json/e7192f46b437"
        private const val EXACT_REMOTE_URL =
            "https://plainraw.com/json/e7192f46b437"

        /** Exact INCY remote autorouting JSON fixture (tested strictly offline via mocked transport). */
        private val EXACT_INCY_JSON = """
            {
              "Name": "OxyNet Routing [RU]",
              "GlobalProxy": "true",
              "UseChunkFiles": "true",
              "RemoteDNSType": "DoU",
              "RemoteDNSDomain": "https://cloudflare-dns.com/dns-query",
              "RemoteDNSIP": "1.1.1.1",
              "DomesticDNSType": "DoH",
              "DomesticDNSDomain": "https://common.dot.dns.yandex.net/dns-query",
              "DomesticDNSIP": "77.88.8.8",
              "Geoipurl": "https://github.com/runetfreedom/russia-v2ray-rules-dat/releases/latest/download/geoip.dat",
              "Geositeurl": "https://github.com/runetfreedom/russia-v2ray-rules-dat/releases/latest/download/geosite.dat",
              "LastUpdated": "",
              "DnsHosts": {},
              "RouteOrder": "block-proxy-direct",
              "DirectSites": [
                "geosite:private",
                "geosite:category-ru"
              ],
              "DirectIp": [
                "geoip:private",
                "geoip:ru",
                "geoip:by"
              ],
              "ProxySites": [],
              "ProxyIp": [],
              "BlockSites": [],
              "BlockIp": [],
              "DomainStrategy": "IPIfNonMatch",
              "FakeDNS": "true",
              "id": "4F24A1C2-6488-48EF-9F21-B519F53CDDF7",
              "isDefault": true
            }
        """.trimIndent()

        private val PUBLIC_DNS: (String) -> List<InetAddress> = { _ ->
            listOf(InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)))
        }
    }

    @Test
    fun parsesExactAutoroutingHeaderCaseInsensitively() {
        for (headerName in listOf("autorouting", "Autorouting", "AUTOROUTING", "aUtOrOuTiNg")) {
            val found = IncyAutoroutingFetcher.parseAutoroutingHeader(mapOf(headerName to "  $EXACT_HEADER_VALUE  "))
            assertEquals("Failed for header name $headerName", EXACT_HEADER_VALUE, found)
        }
    }

    @Test
    fun extractsNestedHttpsUrlWithoutSplittingAndSupportsPercentEncodedTarget() {
        val raw = IncyAutoroutingFetcher.parseDirective(EXACT_HEADER_VALUE)
        assertEquals(IncyAutoroutingFetcher.Action.ONADD, raw.action)
        assertEquals(EXACT_REMOTE_URL, raw.remoteUrl)

        val encoded = IncyAutoroutingFetcher.parseDirective(
            "incy://autorouting/onadd/https%3A%2F%2Fplainraw.com%2Fjson%2Fe7192f46b437"
        )
        assertEquals(IncyAutoroutingFetcher.Action.ONADD, encoded.action)
        assertEquals(EXACT_REMOTE_URL, encoded.remoteUrl)

        val addOnly = IncyAutoroutingFetcher.parseDirective("incy://autorouting/add/$EXACT_REMOTE_URL")
        assertEquals(IncyAutoroutingFetcher.Action.ADD, addOnly.action)
        assertEquals(EXACT_REMOTE_URL, addOnly.remoteUrl)

        val off = IncyAutoroutingFetcher.parseDirective("incy://autorouting/off")
        assertEquals(IncyAutoroutingFetcher.Action.OFF, off.action)
        assertNull(off.remoteUrl)
    }

    @Test
    fun subscriptionExtractsHeaderAndInlineAutoroutingWithoutBreakingNodeParsing() {
        val vless = "vless://11111111-1111-1111-1111-111111111111@example.org:443#RU-Node"
        val payloadFromHeader = ProviderRouting.subscription(
            body = vless,
            autoroutingHeader = EXACT_HEADER_VALUE,
            provider = "Incy",
        )
        assertEquals(vless, payloadFromHeader.body)
        assertEquals(listOf(EXACT_HEADER_VALUE), payloadFromHeader.autoroutingLinks)
        assertTrue(payloadFromHeader.warnings.isEmpty())

        val payloadFromInline = ProviderRouting.subscription(
            body = "$vless\n$EXACT_HEADER_VALUE",
            provider = "Incy",
        )
        assertEquals(vless, payloadFromInline.body)
        assertEquals(listOf(EXACT_HEADER_VALUE), payloadFromInline.autoroutingLinks)
        assertTrue(payloadFromInline.warnings.isEmpty())
    }

    @Test
    fun fetchesAndParsesExactIncyFixtureOfflineWithAllFieldsAndDnsSemantics() {
        val fetchedUrls = mutableListOf<String>()
        val transport = IncyAutoroutingFetcher.HttpTransport { url ->
            fetchedUrls.add(url)
            IncyAutoroutingFetcher.HttpResponse(code = 200, body = EXACT_INCY_JSON.toByteArray(Charsets.UTF_8))
        }

        val (commands, warnings) = IncyAutoroutingFetcher.resolveDirectives(
            links = listOf(EXACT_HEADER_VALUE),
            transport = transport,
            resolveHost = PUBLIC_DNS,
        )
        assertEquals(listOf(EXACT_REMOTE_URL), fetchedUrls)
        assertTrue("Unexpected warnings: $warnings", warnings.isEmpty())
        assertEquals(1, commands.size)

        val command = commands.single()
        assertEquals("Incy", command.provider)
        assertTrue(command.activate)
        assertFalse(command.off)

        val doc = command.document!!
        assertEquals("OxyNet Routing [RU]", doc.string("Name"))
        assertEquals("4F24A1C2-6488-48EF-9F21-B519F53CDDF7", doc.string("id"))
        assertEquals("", doc.string("LastUpdated"))
        assertTrue(ProviderRouting.truth(doc, "GlobalProxy", false))
        assertTrue(ProviderRouting.truth(doc, "FakeDNS", false))
        assertTrue(ProviderGeoAssets.usesChunkFiles(doc))
        assertTrue(ProviderRouting.truth(doc, "isDefault", false))
        assertEquals("block-proxy-direct", doc.string("RouteOrder"))
        assertEquals("IPIfNonMatch", doc.string("DomainStrategy"))
        assertEquals(
            "https://github.com/runetfreedom/russia-v2ray-rules-dat/releases/latest/download/geosite.dat",
            ProviderGeoAssets.url(doc, "geosite"),
        )
        assertEquals(
            "https://github.com/runetfreedom/russia-v2ray-rules-dat/releases/latest/download/geoip.dat",
            ProviderGeoAssets.url(doc, "geoip"),
        )

        // Exact DNS semantics: RemoteDNSType=DoU keeps plain UDP RemoteDNSIP ("1.1.1.1") and NEVER rewrites to DoH.
        val settings = ProviderRouting.settings(doc, GeneratorSettings())
        assertEquals("1.1.1.1", settings.remoteDns)
        assertEquals("https://common.dot.dns.yandex.net/dns-query", settings.directDns)
        assertTrue(settings.fakeDns)
        assertEquals("remote", settings.dnsFinalOut)
        assertTrue(settings.dnsPredefinedRules.contains("77.88.8.8 common.dot.dns.yandex.net"))
        assertTrue(settings.dnsPredefinedRules.contains("1.1.1.1 cloudflare-dns.com"))

        // Stored document preserves DoH URLs unchanged.
        assertEquals("https://cloudflare-dns.com/dns-query", doc.string("RemoteDNSDomain"))
        assertEquals("https://common.dot.dns.yandex.net/dns-query", doc.string("DomesticDNSDomain"))
    }

    @Test
    fun generatesEffectiveSingBoxRoutingConfigForExactIncyFixture() {
        val doc = ProviderRouting.parseIncyAutoroutingJson(EXACT_INCY_JSON)
        val profile = ProviderRouting.profile(doc, "Incy")
        val settings = ProviderRouting.settings(doc, GeneratorSettings(vpnMode = true))

        assertEquals("OxyNet Routing [RU]", profile.name)
        assertEquals(OutboundIds.PROXY, profile.default_outbound_id)

        // DirectSites and DirectIp must map to DIRECT, with IPIfNonMatch inserting a resolve rule between domain & IP rules.
        val directSitesRule = profile.rules.first { it.name == "DirectSites" }
        assertEquals(OutboundIds.DIRECT, directSitesRule.outbound_id)
        assertEquals(listOf("geosite:private", "geosite:category-ru"), directSitesRule.rule_set)

        val directIpRule = profile.rules.first { it.name == "DirectIp" }
        assertEquals(OutboundIds.DIRECT, directIpRule.outbound_id)
        assertEquals(listOf("geoip:private", "geoip:ru", "geoip:by"), directIpRule.rule_set)

        val domainIdx = profile.rules.indexOf(directSitesRule)
        val resolveIdx = profile.rules.indexOfFirst { it.action == "resolve" }
        val ipIdx = profile.rules.indexOf(directIpRule)
        assertTrue("IPIfNonMatch must order DirectSites -> resolve -> DirectIp", domainIdx < resolveIdx && resolveIdx < ipIdx)

        // End-to-end sing-box ConfigGenerator verification using resolved local provider rule-set tags.
        val resolvedCatalog = RuleSetCatalog(
            listOf(
                "geosite:private" to "file:///tmp/geosite-private.srs",
                "geosite:category-ru" to "file:///tmp/geosite-category-ru.srs",
                "geoip:private" to "file:///tmp/geoip-private.srs",
                "geoip:ru" to "file:///tmp/geoip-ru.srs",
                "geoip:by" to "file:///tmp/geoip-by.srs",
            )
        )
        val outbound = Socks().apply { server = "198.51.100.10"; serverPort = 1080 }
        val generated = ConfigGenerator(
            ProfileProvider { outbound },
            settings,
            routing = RoutingInput(profile, resolvedCatalog),
        ).build(1)
        assertNull("ConfigGenerator error: ${generated.error}", generated.error)

        val config = JsonInput.parseObject(generated.coreConfig)
        val route = config.obj("route")
        assertEquals("proxy", route.string("final"))
        val rules = route.array("rules").filterIsInstance<JsonObject>()
        assertTrue(
            "DirectSites rule must target direct with geosite:private & geosite:category-ru",
            rules.any { r ->
                r.string("outbound") == "direct" &&
                    (r["rule_set"] as? JsonArray)?.strings()?.containsAll(listOf("geosite:private", "geosite:category-ru")) == true
            },
        )
        assertTrue(
            "DirectIp rule must target direct with geoip:private, geoip:ru & geoip:by",
            rules.any { r ->
                r.string("outbound") == "direct" &&
                    (r["rule_set"] as? JsonArray)?.strings()?.containsAll(listOf("geoip:private", "geoip:ru", "geoip:by")) == true
            },
        )

        // Verify DNS servers in generated sing-box config reflect DoU (udp 1.1.1.1) remote and DoH Yandex direct.
        val dnsServers = config.obj("dns").array("servers").filterIsInstance<JsonObject>()
            .associateBy { it.string("tag") }
        val remoteDns = dnsServers.getValue("dns-remote")
        assertEquals("udp", remoteDns.string("type"))
        assertEquals("1.1.1.1", remoteDns.string("server"))
        val directDns = dnsServers.getValue("dns-direct")
        assertEquals("https", directDns.string("type"))
        assertEquals("common.dot.dns.yandex.net", directDns.string("server"))
    }

    @Test
    fun rejectsUnsafeSchemesPrivateIpsRedirectDowngradesOversizeAndRedactsSecrets() {
        // Reject non-HTTPS schemes.
        for (bad in listOf(
            "incy://autorouting/onadd/http://plainraw.com/json/secret",
            "incy://autorouting/onadd/file:///etc/passwd",
            "incy://autorouting/onadd/content://provider/secret",
            "incy://autorouting/onadd/https://localhost/json/secret",
        )) {
            assertTrue("Expected failure for $bad", runCatching { IncyAutoroutingFetcher.parseDirective(bad) }.isFailure)
        }

        // Reject private / loopback / link-local / CGNAT / IPv6 ULA / IPv4-mapped-private resolved IPs.
        val privateIps = listOf(
            "127.0.0.1",
            "10.0.0.1",
            "172.16.0.1",
            "192.168.1.1",
            "169.254.169.254",
            "100.64.0.1",
            "::1",
            "fc00::1",
            "fe80::1",
            "::ffff:127.0.0.1",
            "::ffff:10.0.0.5",
        )
        for (ip in privateIps) {
            val res = IncyAutoroutingFetcher.fetchValidatedDocument(
                initialUrl = EXACT_REMOTE_URL,
                transport = { error("Transport must never be called for private IP $ip") },
                resolveHost = { listOf(InetAddress.getByName(ip)) },
            )
            assertTrue("Expected failure for private IP $ip", res is IncyAutoroutingFetcher.FetchResult.Failure)
            val reason = (res as IncyAutoroutingFetcher.FetchResult.Failure).reason
            assertFalse("Error reason leaked secret token: $reason", reason.contains("e7192f46b437"))
        }

        // Reject HTTPS -> HTTP redirect downgrade.
        val downgrade = IncyAutoroutingFetcher.fetchValidatedDocument(
            initialUrl = EXACT_REMOTE_URL,
            transport = {
                IncyAutoroutingFetcher.HttpResponse(code = 302, location = "http://plainraw.com/json/downgraded")
            },
            resolveHost = PUBLIC_DNS,
        )
        assertTrue(downgrade is IncyAutoroutingFetcher.FetchResult.Failure)

        // Reject HTTPS -> private IP redirect target.
        val ssrfRedirect = IncyAutoroutingFetcher.fetchValidatedDocument(
            initialUrl = EXACT_REMOTE_URL,
            transport = {
                IncyAutoroutingFetcher.HttpResponse(code = 302, location = "https://internal.corp/secret")
            },
            resolveHost = { host ->
                if (host == "plainraw.com") PUBLIC_DNS(host) else listOf(InetAddress.getByName("10.1.2.3"))
            },
        )
        assertTrue(ssrfRedirect is IncyAutoroutingFetcher.FetchResult.Failure)

        // Reject oversize response and non-2xx HTTP status while redacting URL path token.
        val oversize = IncyAutoroutingFetcher.fetchValidatedDocument(
            initialUrl = EXACT_REMOTE_URL,
            transport = { IncyAutoroutingFetcher.HttpResponse(code = 200, truncated = true) },
            resolveHost = PUBLIC_DNS,
        )
        assertTrue(oversize is IncyAutoroutingFetcher.FetchResult.Failure)
        assertFalse((oversize as IncyAutoroutingFetcher.FetchResult.Failure).reason.contains("e7192f46b437"))

        val serverError = IncyAutoroutingFetcher.fetchValidatedDocument(
            initialUrl = EXACT_REMOTE_URL,
            transport = { IncyAutoroutingFetcher.HttpResponse(code = 500, body = "err".toByteArray()) },
            resolveHost = PUBLIC_DNS,
        )
        assertTrue(serverError is IncyAutoroutingFetcher.FetchResult.Failure)
        assertFalse((serverError as IncyAutoroutingFetcher.FetchResult.Failure).reason.contains("e7192f46b437"))
    }

    @Test
    fun geoAssetDownloadEnforcesHttpsSafeRedirectsValidationAndAtomicReplacement() {
        val target = File(tempFolder.root, "geoip.dat")
        target.writeBytes("LAST_KNOWN_GOOD".toByteArray())
        // Mark as stale (> 7 days old) so refresh runs.
        target.setLastModified(System.currentTimeMillis() - 10 * 86400000L)

        // Failed validation retains last-known-good file intact.
        val retained = ProviderGeoAssets.downloadAndInstall(
            address = "https://github.com/runetfreedom/russia-v2ray-rules-dat/releases/latest/download/geoip.dat",
            target = target,
            force = false,
            transport = { IncyAutoroutingFetcher.HttpResponse(code = 200, body = "CORRUPT".toByteArray()) },
            validateFile = { f -> check(f.readText() == "VALID_GEO_V2" || f.readText() == "LAST_KNOWN_GOOD") },
            resolveHost = PUBLIC_DNS,
        )
        assertEquals(target, retained)
        assertEquals("LAST_KNOWN_GOOD", target.readText())

        // Redirect downgrade fails safely without touching last-known-good when force=true.
        val downgradeResult = runCatching {
            ProviderGeoAssets.downloadAndInstall(
                address = "https://github.com/runetfreedom/russia-v2ray-rules-dat/releases/latest/download/geoip.dat",
                target = target,
                force = true,
                transport = { IncyAutoroutingFetcher.HttpResponse(code = 302, location = "http://insecure.example/geoip.dat") },
                validateFile = {},
                resolveHost = PUBLIC_DNS,
            )
        }
        assertTrue(downgradeResult.isFailure)
        assertEquals("LAST_KNOWN_GOOD", target.readText())

        // Valid HTTPS redirect + valid file replaces target atomically.
        val hops = mutableListOf<String>()
        val updated = ProviderGeoAssets.downloadAndInstall(
            address = "https://github.com/runetfreedom/russia-v2ray-rules-dat/releases/latest/download/geoip.dat",
            target = target,
            force = true,
            transport = { url ->
                hops.add(url)
                if (url.contains("github.com")) {
                    IncyAutoroutingFetcher.HttpResponse(code = 302, location = "https://objects.githubusercontent.com/geoip-v2.dat")
                } else {
                    IncyAutoroutingFetcher.HttpResponse(code = 200, body = "VALID_GEO_V2".toByteArray())
                }
            },
            validateFile = { f -> check(f.readText() == "VALID_GEO_V2") },
            resolveHost = PUBLIC_DNS,
        )
        assertEquals(2, hops.size)
        assertEquals(target, updated)
        assertEquals("VALID_GEO_V2", target.readText())
    }

    @Test
    fun geoAssetValidationStampSkipsRedundantReparseAndInvalidatesOnChange() {
        val target = File(tempFolder.root, "geosite.dat")
        var validateCalls = 0
        var fetchCalls = 0
        val url = "https://github.com/runetfreedom/russia-v2ray-rules-dat/releases/latest/download/geosite.dat"

        // Initial download validates temp once and writes the validation stamp.
        ProviderGeoAssets.downloadAndInstall(
            address = url,
            target = target,
            force = false,
            transport = {
                fetchCalls++
                IncyAutoroutingFetcher.HttpResponse(code = 200, body = "VALID_GEOSITE_V1".toByteArray())
            },
            validateFile = { f ->
                validateCalls++
                check(f.readText().startsWith("VALID_GEOSITE"))
            },
            resolveHost = PUBLIC_DNS,
        )
        assertEquals(1, fetchCalls)
        assertEquals(1, validateCalls)

        // Subsequent warm connect hits in-memory stamp: zero downloads, zero re-parses.
        ProviderGeoAssets.downloadAndInstall(
            address = url,
            target = target,
            force = false,
            transport = { error("Should not download fresh cached geo file") },
            validateFile = { validateCalls++ },
            resolveHost = PUBLIC_DNS,
        )
        assertEquals(1, validateCalls)

        // Cold process restart (memory cleared) hits on-disk .valid stamp: zero re-parses.
        ProviderGeoAssets.clearValidationMemoryForTest()
        ProviderGeoAssets.downloadAndInstall(
            address = url,
            target = target,
            force = false,
            transport = { error("Should not download fresh cached geo file after restart") },
            validateFile = { validateCalls++ },
            resolveHost = PUBLIC_DNS,
        )
        assertEquals(1, validateCalls)

        // External corruption/modification invalidates stamp and forces full re-validation + recovery download.
        target.writeBytes("CORRUPT".toByteArray())
        ProviderGeoAssets.downloadAndInstall(
            address = url,
            target = target,
            force = false,
            transport = {
                fetchCalls++
                IncyAutoroutingFetcher.HttpResponse(code = 200, body = "VALID_GEOSITE_V2".toByteArray())
            },
            validateFile = { f ->
                validateCalls++
                check(f.readText().startsWith("VALID_GEOSITE"))
            },
            resolveHost = PUBLIC_DNS,
        )
        assertEquals(2, fetchCalls)
        assertEquals(3, validateCalls) // 1 failed validation on CORRUPT + 1 validation on downloaded V2
        assertEquals("VALID_GEOSITE_V2", target.readText())
    }

    @Test
    fun refreshUpdatesExistingProfileByIncyIdWithoutDuplicatesEvenWhenNameChanges() {
        val options = SubscriptionOptions(managedByProvider = true, hideUrlAccepted = true)
        val initialDoc = ProviderRouting.parseIncyAutoroutingJson(EXACT_INCY_JSON)
        val cmd1 = ProviderRouting.Command(provider = "Incy", activate = true, off = false, document = initialDoc)

        assertTrue(ProviderRouteStore.mergeRouting(options, managed = true, commands = listOf(cmd1), ownerGid = 42L, nowSeconds = 1000L))
        val afterFirst = (JsonInput.parseValue(options.providerRoutingProfiles) as JsonArray).filterIsInstance<JsonObject>()
        assertEquals(1, afterFirst.size)
        assertEquals("OxyNet Routing [RU]", JsonInput.parseObject(options.providerRouting).string("Name"))

        // Second refresh with same INCY id, empty LastUpdated, updated Name and extra DirectSites entry:
        // must update in place without creating a duplicate profile.
        val updatedDoc = initialDoc.copy().apply {
            this["Name"] = "OxyNet Routing [RU v2]"
            this["DirectSites"] = JsonArray.of("geosite:private", "geosite:category-ru", "full:gosuslugi.ru")
        }
        val cmd2 = ProviderRouting.Command(provider = "Incy", activate = true, off = false, document = updatedDoc)
        assertTrue(ProviderRouteStore.mergeRouting(options, managed = true, commands = listOf(cmd2), ownerGid = 42L, nowSeconds = 2000L))

        val afterSecond = (JsonInput.parseValue(options.providerRoutingProfiles) as JsonArray).filterIsInstance<JsonObject>()
        assertEquals("Must not duplicate profile with same INCY id", 1, afterSecond.size)
        assertEquals("OxyNet Routing [RU v2]", JsonInput.parseObject(options.providerRouting).string("Name"))
        assertEquals(42L, ProviderRouteProfiles.ownerGid(afterSecond.single()))
        assertEquals("4F24A1C2-6488-48EF-9F21-B519F53CDDF7", ProviderRouteProfiles.profileId(afterSecond.single()))
    }

    @Test
    fun managedModeRetainsLastKnownGoodOnBadJsonBlocksInitialFailureAndIgnoresOff() {
        val group = ProxyGroup(
            id = 99L,
            name = "OxyNet Managed",
            url = "https://provider.example/sub/secret",
            providerManaged = true,
            subOptions = SubscriptionOptions(managedByProvider = true, hideUrlAccepted = true),
        )

        // Initial remote autorouting failure -> fail closed (Blocked, never falls back to client routing).
        assertTrue(
            ProviderRouteStore.mergeRouting(
                options = group.subOptions,
                managed = true,
                commands = emptyList(),
                ownerGid = group.id,
                hasRoutingFailure = true,
            )
        )
        assertEquals(ManagedPolicyState.INVALID.wire, group.subOptions.policyState)
        assertTrue(
            ManagedRuntimePolicy.resolveRouting(group, RouteProfile.defaultProfile(), RouteProfile.defaultProfile())
                is ManagedRuntimePolicy.RoutingResolution.Blocked
        )

        // Valid INCY autorouting arrives -> becomes active and resolves to Provider.
        val validDoc = ProviderRouting.parseIncyAutoroutingJson(EXACT_INCY_JSON)
        val validCmd = ProviderRouting.Command(provider = "Incy", activate = true, off = false, document = validDoc)
        assertTrue(ProviderRouteStore.mergeRouting(group.subOptions, managed = true, commands = listOf(validCmd), ownerGid = group.id))
        val activeBefore = group.subOptions.providerRouting
        val resolved = ManagedRuntimePolicy.resolveRouting(group, RouteProfile.defaultProfile(), RouteProfile.defaultProfile())
        assertTrue(resolved is ManagedRuntimePolicy.RoutingResolution.Provider)
        assertEquals("OxyNet Routing [RU]", (resolved as ManagedRuntimePolicy.RoutingResolution.Provider).profile.name)

        // Subsequent `incy://autorouting/off` command CANNOT disable managed routing.
        val (offCommands, _) = IncyAutoroutingFetcher.resolveDirectives(listOf("incy://autorouting/off"))
        assertFalse(ProviderRouteStore.mergeRouting(group.subOptions, managed = true, commands = offCommands, ownerGid = group.id))
        assertEquals(activeBefore, group.subOptions.providerRouting)

        // Subsequent malformed remote JSON fails fetch and leaves last-known-good profile untouched.
        val (badCommands, badWarnings) = IncyAutoroutingFetcher.resolveDirectives(
            links = listOf(EXACT_HEADER_VALUE),
            transport = { IncyAutoroutingFetcher.HttpResponse(code = 200, body = "{not-json".toByteArray()) },
            resolveHost = PUBLIC_DNS,
        )
        assertTrue(badCommands.isEmpty())
        assertEquals(1, badWarnings.size)
        assertFalse(
            ProviderRouteStore.mergeRouting(
                options = group.subOptions,
                managed = true,
                commands = badCommands,
                ownerGid = group.id,
                hasRoutingFailure = true,
            )
        )
        assertEquals(activeBefore, group.subOptions.providerRouting)
    }

    @Test
    fun unmanagedSubscriptionAllowsOffCommandAndNormalEditableBehavior() {
        val unmanagedGroup = ProxyGroup(
            id = 5L,
            name = "Normal Sub",
            url = "https://normal.example/sub",
            providerManaged = false,
            subOptions = SubscriptionOptions(managedByProvider = false),
        )
        val validDoc = ProviderRouting.parseIncyAutoroutingJson(EXACT_INCY_JSON)
        val addCmd = ProviderRouting.Command(provider = "Incy", activate = true, off = false, document = validDoc)
        assertTrue(ProviderRouteStore.mergeRouting(unmanagedGroup.subOptions, managed = false, commands = listOf(addCmd)))
        assertFalse(unmanagedGroup.isManaged)

        val (offCmds, _) = IncyAutoroutingFetcher.resolveDirectives(listOf("incy://autorouting/off"))
        assertTrue(ProviderRouteStore.mergeRouting(unmanagedGroup.subOptions, managed = false, commands = offCmds))
        assertEquals("off", unmanagedGroup.subOptions.providerRouting)
        val resolved = ManagedRuntimePolicy.resolveRouting(unmanagedGroup, RouteProfile.defaultProfile(), RouteProfile.defaultProfile())
        assertTrue(resolved is ManagedRuntimePolicy.RoutingResolution.ProviderOff)
    }
}
