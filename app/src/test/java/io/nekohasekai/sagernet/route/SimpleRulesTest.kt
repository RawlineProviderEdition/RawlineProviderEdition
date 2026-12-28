package app.rawline.mobile.route

import org.junit.Assert.*
import org.junit.Test

class SimpleRulesTest {
    private val app = "package:org.example.app"
    private val site = "suffix:example.com"

    @Test fun linesOfAHost() {
        assertEquals(listOf("suffix:tile.example.org", "suffix:example.org", "keyword:example", "suffix:org"), SimpleRules.lines("Tile.Example.org"))
        assertEquals(listOf("suffix:vk.com", "suffix:com"), SimpleRules.lines("vk.com"))
        assertEquals(listOf("ip:192.0.2.1"), SimpleRules.lines("192.0.2.1"))
        assertEquals(listOf("ip:2001:db8::1"), SimpleRules.lines("2001:db8::1"))
        assertEquals("2001:db8::1", SimpleRules.hostOf("[2001:db8::1]:443"))
        assertEquals("example.org", SimpleRules.hostOf("example.org:443"))
        assertEquals("2001:db8::1", SimpleRules.hostOf("2001:db8::1"))
    }

    @Test fun aTargetMovesBetweenOutboundsAndLeavesNoEmptyRule() {
        val profile = RouteProfile()
        for (line in listOf(app, site, "ip:192.0.2.1")) {
            assertTrue(SimpleRules.add(profile, line, OutboundIds.DIRECT))
            assertTrue(SimpleRules.add(profile, line, 7L, "Server"))
            assertEquals(listOf(7L), SimpleRules.holders(profile, line))
            assertTrue(SimpleRules.add(profile, line, OutboundIds.BLOCK))
            assertEquals(listOf(OutboundIds.BLOCK), SimpleRules.holders(profile, line))
            SimpleRules.remove(profile, line, OutboundIds.BLOCK)
            assertTrue(profile.rules.isEmpty())
        }
    }

    @Test fun appsAndAddressesOfAServerAreTwoRules() {
        val profile = RouteProfile()
        SimpleRules.add(profile, app, 7L, "Server")
        SimpleRules.add(profile, site, 7L, "Server")
        SimpleRules.add(profile, "keyword:sample", 7L, "Server")
        assertEquals(2, profile.rules.size)
        assertEquals(listOf("org.example.app"), profile.rules[0].package_name.toList())
        assertEquals(listOf("sample"), profile.rules[1].domain_keyword.toList())
    }

    /** A rule with another condition is the user's own and is neither read as the target's nor changed. */
    @Test fun rulesWithOtherConditionsAreLeftAlone() {
        val own = RouteRule().apply { name = "Own"; package_name.add("org.example.app"); port.add("443"); outbound_id = 7 }
        val profile = RouteProfile().apply { rules.add(own) }
        assertFalse(SimpleRules.has(profile, app, 7L))
        SimpleRules.add(profile, app, OutboundIds.DIRECT)
        assertEquals(2, profile.rules.size)
        assertEquals(listOf("org.example.app"), own.package_name.toList())
    }

    @Test fun aBroaderRuleBeforeItIsNamed() {
        val profile = RouteProfile()
        SimpleRules.add(profile, site, OutboundIds.BLOCK)
        assertEquals(site to OutboundIds.BLOCK, SimpleRules.covering(profile, "suffix:api.example.com", OutboundIds.DIRECT))
        assertNull(SimpleRules.covering(profile, "suffix:myexample.com", OutboundIds.DIRECT))
        assertNull(SimpleRules.covering(profile, site, OutboundIds.DIRECT))
    }
}
