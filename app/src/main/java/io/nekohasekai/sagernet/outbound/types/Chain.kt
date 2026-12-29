package app.rawline.mobile.outbound.types

import app.rawline.mobile.R
import app.rawline.mobile.outbound.BuildContext
import app.rawline.mobile.outbound.BuildResult
import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.OutboundFactory
import app.rawline.mobile.outbound.SecurityInfo
import app.rawline.mobile.outbound.json.JsonArray
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.json.JsonValues
import app.rawline.mobile.validation.Issue
import app.rawline.mobile.validation.Severity
import app.rawline.mobile.validation.vtr

/** chain (include/configs/outbounds/chain.h): a list of profile ids the generator expands into hops (R2 §F). */
class Chain : Outbound("chain") {

    /** chain.h:10: from in to out — list[0] is the hop the client dials first, the last entry is the exit. */
    @JvmField var list: ArrayList<Long> = ArrayList()

    /** chain.h:12. */
    override fun displayType(): String = "Chain Proxy"

    /** chain.h:14. */
    override fun displayAddress(): String = ""

    /** chain.h:17: no security of its own; it inherits whatever its hops use. */
    override fun security(): SecurityInfo = SecurityInfo()

    /** chain.h: holds no secret itself; every hop is checked separately. */
    override fun supportsCredentialStrip(): Boolean = true

    /** chain.h: the hops carry the servers. */
    override fun hasServerEndpoint(): Boolean = false

    /** chain.h Validate: the hop rules need the local profiles, so the chain editor checks them at save. */
    override fun validate(issues: MutableList<Issue>, ctx: BuildContext) {
        super.validate(issues, ctx)
        if (list.isEmpty()) issues.add(Issue(Severity.Error, "list", vtr(R.string.validation_chain_empty)))
    }

    /** chain.h:22-27 (`list` items via QJsonValue::toInt; widened to Long for Room ids). */
    override fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty()) return false
        if (obj.contains("name")) name = obj.string("name")
        if (obj.contains("list")) list = obj.array("list").mapTo(ArrayList()) { hop ->
            if (hop is JsonObject) EmbeddedHops.embed(hop.string("type"), hop.obj("outbound"))
            // An embedded id means nothing outside the process that gave it.
            else JsonValues.toInteger(hop).let { if (EmbeddedHops.contains(it)) -1L else it }
        }
        return true
    }

    /** chain.h:29-35: `name` (even empty), `type` and `list` (even empty) are always written. */
    override fun exportToJson(): JsonObject {
        val obj = JsonObject()
        obj["name"] = name
        obj["type"] = "chain"
        val ids = JsonArray()
        for (id in list) if (EmbeddedHops.contains(id)) ids.add(EmbeddedHops.json(id) ?: JsonObject()) else ids.add(id)
        obj["list"] = ids
        return obj
    }

    /** chain.cpp: a changed way to the same server is still that server. */
    override fun exportIdentity(): JsonObject {
        val exit = list.lastOrNull()?.let(EmbeddedHops::outbound) ?: return exportToJson()
        val obj = JsonObject()
        obj["exit"] = exit.type
        obj["identity"] = exit.exportIdentity()
        return obj
    }

    /** chain.cpp: refuses or cleans the embedded hops as an import of each would. */
    override fun stripForeignState(issues: MutableList<Issue>) {
        for ((i, id) in list.withIndex()) {
            if (!EmbeddedHops.contains(id)) continue
            val type = EmbeddedHops.json(id)?.string("type").orEmpty()
            val hop = EmbeddedHops.outbound(id)
            val refusal = OutboundFactory.refusedForeignType(type).ifEmpty { if (hop == null) vtr(R.string.validation_import_unparsed) else "" }
            if (refusal.isNotEmpty() || hop == null) {
                issues.add(Issue(Severity.Error, "list", refusal))
                continue
            }
            hop.stripForeignState(issues)
            list[i] = EmbeddedHops.embed(hop)
        }
    }

    /** chain.h:37-40. */
    override fun build(ctx: BuildContext): BuildResult = BuildResult(JsonObject(), "Cannot call Build on chain config")
}
