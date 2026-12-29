package app.rawline.mobile.outbound.types

import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.OutboundFactory
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.json.jsonObjectOf

/**
 * EmbedHop (chain.cpp): a chain an import builds carries its hops inside ({"type", "outbound"} objects in `list`), so
 * no other profile has to exist. In memory each is an id below every stored one, which ProfileManager resolves like
 * the rest; the ids mean nothing outside this process and are never stored.
 */
object EmbeddedHops {
    /** Far below the negative values used as markers (-1, WarpHop.PROFILE_ID). */
    private const val BASE = -(1L shl 40)

    // Compared as JSON values, so the order the keys were written in does not matter.
    private val ids = HashMap<JsonObject, Long>()
    private val hops = HashMap<Long, JsonObject>()

    @Synchronized
    fun embed(type: String, outbound: JsonObject): Long {
        val hop = jsonObjectOf("type" to type, "outbound" to outbound.copy())
        return ids.getOrPut(hop) { (BASE - ids.size).also { hops[it] = hop } }
    }

    fun embed(outbound: Outbound): Long = embed(outbound.type, outbound.exportToJson())

    fun contains(id: Long): Boolean = id <= BASE

    /** {"type", "outbound"}; null when this process never saw the id. */
    @Synchronized
    fun json(id: Long): JsonObject? = hops[id]?.copy()

    /** A fresh parse of the hop; null when it is unknown or cannot be read. */
    fun outbound(id: Long): Outbound? {
        val hop = json(id) ?: return null
        val outbound = OutboundFactory.newByType(hop.string("type"))
        return outbound.takeIf { !it.invalid && it.parseFromJson(hop.obj("outbound")) }
    }
}
