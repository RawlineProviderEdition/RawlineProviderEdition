package app.rawline.mobile.route

import org.junit.Assert.*
import org.junit.Test

class RouteRuleCopyTest {
    private fun rule(title: String) = RouteRule().apply { name = title; package_name.add("org.example.app"); outbound_id = 7 }

    @Test fun theCopyIsItsOwnRuleWithTheSameContent() {
        val source = rule("Firefox").apply { disabled = true; type = RuleType.SIMPLE_ADDRESS_PROXY.id }
        val copy = RouteRuleCopy.of(source, listOf(source))!!
        assertEquals("Firefox 2", copy.name)
        assertTrue(copy.disabled)
        assertEquals(7L, copy.outbound_id)
        assertEquals(RuleType.CUSTOM.id, copy.type)
        copy.package_name.add("org.example.other")
        assertEquals(listOf("org.example.app"), source.package_name.toList())
    }

    @Test fun namesStayUnique() {
        val rules = listOf(rule("Firefox"), rule("Firefox 2"), rule("rule_4"))
        assertEquals("Firefox 3", RouteRuleCopy.name("Firefox", rules))
        assertEquals("Firefox 3", RouteRuleCopy.name("Firefox 2", rules))
        assertEquals("rule_5", RouteRuleCopy.name("rule_4", rules))
    }

    @Test fun anEndpointRuleHasNoCopy() {
        val rule = rule("vpn").apply { type = RuleType.ENDPOINT_PREFERRED_BY.id }
        assertNull(RouteRuleCopy.of(rule, listOf(rule)))
    }
}
