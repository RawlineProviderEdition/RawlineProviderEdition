package app.rawline.mobile.outbound.config

import app.rawline.mobile.outbound.common.setXrayDialerProxy
import app.rawline.mobile.outbound.json.JsonArray
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.json.jsonObjectOf

/** Full Xray configs with balancers ("auto" servers of a subscription): kept working, split into servers, put into chains. */
object XrayBalancers {
    private val INFRA = setOf("freedom", "direct", "blackhole", "block", "dns", "loopback")
    private const val PROBE_URL = "https://www.gstatic.com/generate_204"

    /** Prefix of the app's own outbounds inside a chained full config, so they never clash with the provider's tags. */
    const val CHAIN_TAG_PREFIX = "rawline-chain-"

    private fun objects(array: JsonArray) = array.filterIsInstance<JsonObject>()
    private fun balancers(config: JsonObject) = objects(config.obj("routing").array("balancers"))
    private fun strategy(balancer: JsonObject) = balancer.obj("strategy").string("type").lowercase()
    private fun isInfra(outbound: JsonObject) = outbound.string("protocol").lowercase() in INFRA
    private fun dialer(outbound: JsonObject) =
        outbound.obj("streamSettings").obj("sockopt").string("dialerProxy").ifEmpty { outbound.obj("proxySettings").string("tag") }

    private fun catchAll(rule: JsonObject) = rule.all { it.key in setOf("type", "outboundTag", "balancerTag", "ruleTag", "network", "inboundTag") }

    /** Xray takes one selector as a plain string too. */
    fun selectors(owner: JsonObject, key: String = "selector"): List<String> =
        (owner[key] as? String)?.let(::listOf) ?: owner.array(key).strings()

    fun has(config: JsonObject): Boolean = balancers(config).isNotEmpty()

    /** What the app's changed inbounds and a provider's omissions break in a balancer config; the rest runs as written. */
    fun prepare(config: JsonObject, bridgeTag: String) {
        adoptInbounds(config, bridgeTag)
        val observed = balancers(config).filter { strategy(it) == "leastping" || strategy(it) == "leastload" }
        if (observed.isEmpty()) return
        // Without an observatory these strategies have nothing to choose by, and Xray refuses to start.
        if (!config.contains("observatory") && !config.contains("burstObservatory")) {
            val selectors = JsonArray()
            observed.flatMap { selectors(it) }.distinct().forEach(selectors::add)
            if (observed.any { strategy(it) == "leastload" }) config["burstObservatory"] = jsonObjectOf(
                "subjectSelector" to selectors,
                "pingConfig" to jsonObjectOf("destination" to PROBE_URL, "interval" to "1m", "sampling" to 3, "timeout" to "5s"),
            ) else config["observatory"] = jsonObjectOf(
                "subjectSelector" to selectors, "probeURL" to PROBE_URL, "probeInterval" to "1m", "enableConcurrency" to true,
            )
        }
        // Before the first check, or with every server down, such a balancer names nothing and Xray takes the config's
        // first outbound (or a blackhole fallbackTag like "block"), breaking URL tests and initial traffic.
        val outbounds = objects(config.array("outbounds"))
        fun isBlackholeTag(tag: String): Boolean {
            if (tag.isEmpty()) return true
            val target = outbounds.firstOrNull { it.string("tag") == tag } ?: return false
            val proto = target.string("protocol").lowercase()
            return proto == "blackhole" || proto == "block"
        }
        for (balancer in observed) {
            if (!isBlackholeTag(balancer.string("fallbackTag"))) continue
            val selectors = selectors(balancer)
            val first = outbounds.firstOrNull { out ->
                val tag = out.string("tag")
                tag.isNotEmpty() && !isInfra(out) && selectors.any(tag::startsWith)
            } ?: continue
            balancer["fallbackTag"] = first.string("tag")
        }
    }

    /**
     * The provider's inbounds are replaced by the bridge. When its last word ("everything else to the balancer") names
     * those inbounds, nothing would reach the balancer any more: the bridge joins them.
     */
    private fun adoptInbounds(config: JsonObject, bridgeTag: String) {
        val rules = objects(config.obj("routing").array("rules"))
        fun tags(rule: JsonObject): List<String> = when (val value = rule["inboundTag"]) {
            is String -> listOf(value)
            is JsonArray -> value.strings()
            else -> emptyList()
        }
        if (rules.any { catchAll(it) && (!it.contains("inboundTag") || bridgeTag in tags(it)) }) return
        val outbounds = objects(config.array("outbounds"))
        val balancerTags = balancers(config).map { it.string("tag") }
        val internal = buildSet {
            add(config.obj("dns").string("tag")); add(config.obj("api").string("tag"))
            outbounds.filter { it.string("protocol") == "loopback" }.forEach { add(it.obj("settings").string("inboundTag")) }
            objects(config.obj("reverse").array("bridges")).forEach { add(it.string("tag")) }
        }
        val main = rules.lastOrNull { rule ->
            catchAll(rule) && tags(rule).any { it !in internal } && (rule.string("balancerTag") in balancerTags ||
                outbounds.any { it.string("tag") == rule.string("outboundTag") && !isInfra(it) })
        } ?: return
        val own = tags(main).filterTo(HashSet()) { it !in internal }
        for (rule in rules) if (tags(rule).any(own::contains))
            rule["inboundTag"] = JsonArray().also { list -> tags(rule).forEach(list::add); list.add(bridgeTag) }
    }

    /** One server of a split config: a plain outbound, or ([whole]) a config of its own when it dials through others. */
    class Server(val name: String, val config: JsonObject, val whole: Boolean)

    /** The servers of a config with balancers, one by one; empty when it has none. */
    fun split(config: JsonObject): List<Server> {
        if (!has(config)) return emptyList()
        val outbounds = objects(config.array("outbounds"))
        val dialed = outbounds.mapNotNullTo(HashSet()) { dialer(it).ifEmpty { null } }
        val servers = outbounds.filter { !isInfra(it) && it.string("tag") !in dialed }
        val remarks = config.string("remarks")
        return servers.mapIndexed { index, out ->
            val tag = out.string("tag")
            val label = tag.ifEmpty { "${index + 1}" }
            val name = if (remarks.isEmpty()) label else if (servers.size == 1) remarks else "$remarks · $label"
            if (dialer(out).isEmpty() || tag.isEmpty()) return@mapIndexed Server(name, out.copy().also { it["tag"] = name }, false)
            val own = config.copy()
            for (key in listOf("inbounds", "observatory", "burstObservatory")) own.remove(key)
            own["remarks"] = name
            val routing = own.obj("routing")
            routing.remove("balancers")
            for (rule in objects(routing.array("rules"))) if (rule.contains("balancerTag")) {
                rule.remove("balancerTag"); rule["outboundTag"] = tag
            }
            val ordered = JsonArray()
            objects(own.array("outbounds")).sortedByDescending { it.string("tag") == tag }.forEach(ordered::add)
            own["outbounds"] = ordered
            Server(name, own, true)
        }
    }

    /** The servers the balancer of the main traffic chooses from; empty when that traffic goes to one outbound. */
    fun pool(config: JsonObject): List<JsonObject> {
        val list = balancers(config)
        if (list.isEmpty()) return emptyList()
        val outbounds = objects(config.array("outbounds"))
        val internal = buildSet {
            add(config.obj("dns").string("tag")); add(config.obj("api").string("tag"))
            outbounds.filter { it.string("protocol") == "loopback" }.forEach { add(it.obj("settings").string("inboundTag")) }
            objects(config.obj("reverse").array("bridges")).forEach { add(it.string("tag")) }
            remove("")
        }
        for (rule in objects(config.obj("routing").array("rules"))) {
            if (!catchAll(rule)) continue
            if (rule.contains("inboundTag")) {
                val inTags = when (val value = rule["inboundTag"]) {
                    is String -> listOf(value)
                    is JsonArray -> value.strings()
                    else -> emptyList()
                }.filter { it.isNotEmpty() }
                if (inTags.isNotEmpty() && inTags.all { it in internal }) continue
            }
            val tag = rule.string("balancerTag")
            val balancer = list.firstOrNull { tag.isNotEmpty() && it.string("tag") == tag }
            if (balancer != null) {
                val selectors = selectors(balancer)
                return outbounds.filter { out -> !isInfra(out) && selectors.any(out.string("tag")::startsWith) }
            }
            // Without an inbound condition this rule already takes everything, so a later balancer gets nothing.
            if (!rule.contains("inboundTag")) return emptyList()
        }
        return emptyList()
    }

    /**
     * Joins the app's chain ([generated]: its bridges and hops) and a full config that is one of its hops into one Xray
     * config. The hop itself is a loopback outbound of [generated] that enters the provider's routing through
     * [bridgeTag]; its servers dial through the hop [nextTag] when there is one.
     */
    fun chain(generated: JsonObject, user: JsonObject, nextTag: String): JsonObject {
        val config = user.copy()
        val provided = objects(config.array("outbounds"))
        val chainTags = objects(generated.array("outbounds")).mapTo(HashSet()) { it.string("tag") }
        fun renamed(tag: String) = CHAIN_TAG_PREFIX + tag

        // A selector is a prefix, so an empty or short one would take the chain's own hops too: it becomes the exact
        // servers of the provider it names.
        fun narrow(owner: JsonObject, key: String) {
            val own = selectors(owner, key)
            if (own.none { CHAIN_TAG_PREFIX.startsWith(it) }) return
            owner[key] = JsonArray().also { list ->
                provided.filter { !isInfra(it) }.map { it.string("tag") }.filter { tag -> tag.isNotEmpty() && own.any(tag::startsWith) }.forEach(list::add)
            }
        }
        balancers(config).forEach { narrow(it, "selector") }
        for (key in listOf("observatory", "burstObservatory")) if (config.contains(key)) narrow(config.obj(key), "subjectSelector")

        if (nextTag.isNotEmpty()) {
            val dialed = provided.mapNotNullTo(HashSet()) { dialer(it).ifEmpty { null } }
            // The end of each server's own dial path: the server, or the fragmenting outbound it dials through.
            for (out in provided) if (dialer(out).isEmpty() && (!isInfra(out) || out.string("tag") in dialed)) setXrayDialerProxy(out, renamed(nextTag))
        }
        fun relink(value: Any?) {
            when (value) {
                is JsonObject -> for (key in value.map { it.key }) {
                    val item = value[key]
                    if (key == "dialerProxy" && item is String && item in chainTags) value[key] = renamed(item) else relink(item)
                }
                is JsonArray -> value.forEach(::relink)
            }
        }
        // The provider's outbounds stay first: Xray's default is the first one.
        val outbounds = JsonArray().also { list -> provided.forEach(list::add) }
        for (out in objects(generated.array("outbounds"))) outbounds.add(out.copy().also { relink(it); it["tag"] = renamed(it.string("tag")) })
        val rules = JsonArray()
        for (rule in objects(generated.obj("routing").array("rules"))) rules.add(rule.copy().also { it["outboundTag"] = renamed(it.string("outboundTag")) })
        val routing = config.obj("routing").copy()
        routing.array("rules").forEach(rules::add)
        routing["rules"] = rules
        config["routing"] = routing
        config["outbounds"] = outbounds
        config["inbounds"] = generated.array("inbounds")
        config["log"] = generated.obj("log")
        return config
    }

    /** The outbound a full config takes the place of in the chain. */
    fun hop(bridgeTag: String): JsonObject = jsonObjectOf(
        "protocol" to "loopback",
        "settings" to jsonObjectOf("inboundTag" to bridgeTag, "sniffing" to jsonObjectOf(
            "enabled" to true, "destOverride" to JsonArray.of("http", "tls", "quic"), "routeOnly" to false,
        )),
    )
}
