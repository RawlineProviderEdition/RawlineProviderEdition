package app.rawline.mobile.outbound.config

import app.rawline.mobile.outbound.json.*
import org.junit.Assert.*
import org.junit.Test

class VpnAppGuardTest {
    @Test fun sharedUidCannotBypassExcludedApp() {
        val packages=mapOf(10001 to listOf("browser"),10002 to listOf("allowed","excluded"))
        assertEquals(listOf(10001),VpnAppGuard.allowedUids(packages,setOf("excluded"),true))
        assertEquals(listOf(10001),VpnAppGuard.allowedUids(packages,setOf("browser"),false))
    }
    @Test fun guardRunsBeforeDnsAndUserRulesAndRejectsUnknownOwner() {
        val config=JsonInput.parseObject("""{"inbounds":[{"type":"tun","tag":"tun-in"}],"route":{"rules":[{"action":"hijack-dns"},{"action":"route","outbound":"proxy"}]}}""")
        VpnAppGuard.apply(config,listOf(10001))
        val route=config.obj("route")
        val first=route.array("rules")[0] as JsonObject
        assertEquals("reject",first.string("action"))
        val known=first.array("rules")[1] as JsonObject
        assertFalse(known.bool("invert"))
        val uid=first.array("rules")[2] as JsonObject
        assertTrue(uid.bool("invert"))
        assertEquals(10001,uid.array("user_id")[0].toString().toInt())
        assertTrue(route.bool("find_process"))
        assertEquals(3,route.array("rules").size)
    }
    @Test fun emptyAllowedListDoesNotBecomeAnUnrestrictedVpn() {
        val config=JsonInput.parseObject("""{"inbounds":[{"type":"tun","tag":"custom-tun"}]}""")
        VpnAppGuard.apply(config,emptyList())
        val guard=config.obj("route").array("rules")[0] as JsonObject
        assertEquals("custom-tun",guard.string("inbound"))
        assertEquals("reject",guard.string("action"))
    }
    @Test fun compiledMatcherMatchesIdenticallyToExactAndWildcardRules() {
        val patterns = setOf(
            " ru.sberbankmobile ",
            "com.yandex.*",
            "ru.*",
            "",
            "   ",
            ".*",
            "org.telegram.messenger",
        )
        val packages = buildMap<Int, List<String>> {
            put(10001, listOf("ru.sberbankmobile"))
            put(10002, listOf("com.yandex.browser"))
            put(10003, listOf("ru.ozon.app.android"))
            put(10004, listOf("rust.app"))
            put(10005, listOf("org.telegram.messenger"))
            put(10006, listOf("org.telegram.messenger.web"))
            for (i in 0 until 500) {
                put(20000 + i, listOf("com.example.app$i"))
            }
        }
        val largePatterns = patterns + (0 until 1000).map { "net.bypass.pkg$it" }
        val expectedBypass = packages.filter { (uid, names) ->
            uid >= 0 && names.isNotEmpty() && names.none { AppPackageMatcher.matchesAny(it, largePatterns) }
        }.keys.sorted()
        assertEquals(expectedBypass, VpnAppGuard.allowedUids(packages, largePatterns, bypass = true))
        val expectedProxy = packages.filter { (uid, names) ->
            uid >= 0 && names.isNotEmpty() && names.any { AppPackageMatcher.matchesAny(it, largePatterns) }
        }.keys.sorted()
        assertEquals(expectedProxy, VpnAppGuard.allowedUids(packages, largePatterns, bypass = false))
        assertEquals(listOf(10001, 10002, 10003, 10005), expectedProxy)
    }
}
