package app.rawline.mobile.route

/** "Duplicate" of a route rule (RouteItem::on_duplicate_route_item_clicked on the desktop). */
object RouteRuleCopy {
    private val NUMBERED = Regex("rule_(\\d{1,6})")
    private val TAIL = Regex(" \\d{1,4}$")

    fun nextRuleName(rules: List<RouteRule>): String {
        val used = rules.mapTo(HashSet()) { it.name }
        var n = rules.mapNotNull { NUMBERED.matchEntire(it.name)?.groupValues?.get(1)?.toIntOrNull() }.maxOrNull() ?: 0
        do n++ while ("rule_$n" in used)
        return "rule_$n"
    }

    /** "Firefox" gives "Firefox 2", then "Firefox 3"; a rule_N takes the next free number. */
    fun name(source: String, rules: List<RouteRule>): String {
        if (source.isBlank() || NUMBERED.matches(source)) return nextRuleName(rules)
        val used = rules.mapTo(HashSet()) { it.name }
        val base = source.replace(TAIL, "")
        return generateSequence(2) { it + 1 }.map { "$base $it" }.first { it !in used }
    }

    /** The rule's twin, or null for an endpoint's rule, which its endpoint owns. The simple lists have one rule per type, so the twin is a custom one. */
    fun of(rule: RouteRule, rules: List<RouteRule>): RouteRule? {
        if (rule.type == RuleType.ENDPOINT_PREFERRED_BY.id) return null
        return rule.copy().apply { name = name(rule.name, rules); type = RuleType.CUSTOM.id }
    }
}
