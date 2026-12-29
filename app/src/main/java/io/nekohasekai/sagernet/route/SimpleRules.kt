package app.rawline.mobile.route

import app.rawline.mobile.utils.ru

/**
 * One-target rules added from the connections screen, as the desktop's menu does (RouteProfile::AppendSimpleRule and
 * what goes with it). A line is "suffix:example.com", "keyword:example", "ip:192.0.2.1" or "package:org.example"; an outbound
 * is PROXY, DIRECT, BLOCK, WARP_BYPASS or a server's id.
 */
object SimpleRules {
    private val ADDRESS = setOf("domain", "domain_suffix", "domain_keyword", "domain_regex", "rule_set", "ip_cidr")
    private val FIXED = listOf(OutboundIds.DIRECT, OutboundIds.PROXY, OutboundIds.BLOCK, OutboundIds.WARP_BYPASS)

    private fun attr(line: String) = when (line.substringBefore(':')) {
        "suffix" -> "domain_suffix"
        "keyword" -> "domain_keyword"
        "ip" -> "ip_cidr"
        "package" -> "package_name"
        else -> error("Unknown rule line")
    }

    private fun value(line: String) = line.substringAfter(':').trim().let { if (attr(line).startsWith("domain")) it.lowercase() else it }

    /** The rules that send this kind of target to [outbound], and nothing else. */
    private fun rulesFor(profile: RouteProfile, line: String, outbound: Long): List<RouteRule> {
        val address = attr(line) != "package_name"
        return profile.rules.filter { rule ->
            if (address && outbound < 0) {
                val type = RuleType.ofId(rule.type)
                return@filter type.isSimpleAddress && type.simpleOutbound == outbound
            }
            val own = if (address) ADDRESS else setOf("package_name")
            rule.type == RuleType.CUSTOM.id && !rule.disabled && rule.hasMatchConditions() && targetOf(rule) == outbound &&
                rule.nonDefaultAttributes().all { it in own }
        }
    }

    private fun targetOf(rule: RouteRule): Long? = when (rule.effectiveAction()) {
        "reject" -> OutboundIds.BLOCK
        "route" -> rule.outbound_id
        else -> null
    }

    fun has(profile: RouteProfile, line: String, outbound: Long): Boolean =
        rulesFor(profile, line, outbound).any { value(line) in it.currentValues(attr(line)) }

    /** Everywhere but [except] the line already sits. */
    fun holders(profile: RouteProfile, line: String, except: Long? = null): List<Long> =
        (FIXED + profile.rules.map { it.outbound_id }.filter { it > 0 }.distinct()).filter { it != except && has(profile, line, it) }

    /** Adds the line to the rules of [outbound], taking it out of all others: with one target in two the earlier rule wins silently. */
    fun add(profile: RouteProfile, line: String, outbound: Long, serverName: String = ""): Boolean {
        if (!has(profile, line, outbound)) {
            if (attr(line) != "package_name" && outbound < 0) {
                if (!profile.appendSimpleAddressRule(line, outbound)) return false
            } else {
                if (RouteRule.checkValue(attr(line), value(line))?.severity == app.rawline.mobile.validation.Severity.Error) return false
                val rule = rulesFor(profile, line, outbound).firstOrNull() ?: RouteRule().apply {
                    name = uniqueName(profile, ruleName(line, outbound, serverName))
                    if (outbound == OutboundIds.BLOCK) action = "reject" else outbound_id = outbound
                    profile.rules.add(this)
                }
                rule.setValues(attr(line), rule.currentValues(attr(line)) + value(line))
            }
        }
        for (other in holders(profile, line, outbound)) remove(profile, line, other)
        return true
    }

    fun remove(profile: RouteProfile, line: String, outbound: Long) {
        for (rule in rulesFor(profile, line, outbound)) {
            val left = rule.currentValues(attr(line)) - value(line)
            if (left.size == rule.currentValues(attr(line)).size) continue
            rule.setValues(attr(line), left)
            // Without a condition left the rule would catch all traffic.
            if (!rule.hasMatchConditions()) profile.rules.remove(rule)
        }
    }

    /** A broader address of another outbound that is matched before the line would be: its line and outbound. */
    fun covering(profile: RouteProfile, line: String, outbound: Long): Pair<String, Long>? {
        val kind = attr(line)
        if (kind != "domain_suffix" && kind != "domain_keyword") return null
        val value = value(line)
        val own = rulesFor(profile, line, outbound).firstOrNull()
        for (rule in profile.rules) {
            if (rule === own) break
            if (rule.disabled) continue
            val other = targetOf(rule)?.takeIf { it != outbound && rule in rulesFor(profile, line, it) } ?: continue
            rule.domain_keyword.firstOrNull { it.isNotEmpty() && it.lowercase() in value && !(kind == "domain_keyword" && it.lowercase() == value) }
                ?.let { return "keyword:$it" to other }
            if (kind == "domain_suffix") rule.domain_suffix.firstOrNull { it.isNotEmpty() && value.endsWith("." + it.lowercase()) }
                ?.let { return "suffix:$it" to other }
        }
        return null
    }

    /** What a connection to [host] can be ruled by, the desktop's list: every level of the name, its keyword, or the address. */
    fun lines(host: String): List<String> {
        if (host.isBlank()) return emptyList()
        if (isAddress(host)) return listOf("ip:$host")
        val labels = host.lowercase().split('.').filter(String::isNotEmpty)
        val lines = labels.indices.mapTo(ArrayList()) { "suffix:" + labels.drop(it).joinToString(".") }
        // Names under 4 letters are left out: they would catch far too much.
        labels.getOrNull(labels.size - 2)?.takeIf { it.length >= 4 }?.let { lines.add(lines.size - 1, "keyword:$it") }
        return lines
    }

    fun label(line: String): String = when (line.substringBefore(':')) {
        "suffix" -> "*." + line.substringAfter(':')
        "keyword" -> "*" + line.substringAfter(':') + "*"
        else -> line.substringAfter(':')
    }

    /** "example.com:443", "192.0.2.1:443", "[2001:db8::1]:443" or without the port. */
    fun hostOf(destination: String): String {
        val text = destination.trim()
        if (text.startsWith("[")) return text.substring(1).substringBefore(']')
        return if (text.count { it == ':' } == 1) text.substringBefore(':') else text
    }

    private fun isAddress(host: String) = ':' in host || host.split('.').let { parts -> parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 } }

    private fun ruleName(line: String, outbound: Long, server: String): String {
        val app = attr(line) == "package_name"
        return when (outbound) {
            OutboundIds.DIRECT -> ru("Приложения напрямую")
            OutboundIds.PROXY -> ru("Приложения через прокси")
            OutboundIds.BLOCK -> ru("Заблокированные приложения")
            OutboundIds.WARP_BYPASS -> ru("Приложения в обход WARP")
            else -> server + " (" + (if (app) ru("приложения") else ru("адреса")) + ")"
        }
    }

    private fun uniqueName(profile: RouteProfile, base: String): String =
        generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first { name -> profile.rules.none { it.name == name } }
}
