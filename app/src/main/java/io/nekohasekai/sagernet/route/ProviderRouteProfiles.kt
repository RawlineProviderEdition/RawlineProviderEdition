package app.rawline.mobile.route

import app.rawline.mobile.outbound.json.*
import java.security.MessageDigest

/** Keep each provider's original so a later update can split formerly identical choices safely. */
object ProviderRouteProfiles {
    fun sourceDocument(selection:String, saved:String):JsonObject =
        JsonInput.parseObjectOrNull(selection)?.takeIf { it.isNotEmpty() }
            ?: (JsonInput.parseValue(saved) as? JsonArray)?.filterIsInstance<JsonObject>()?.firstOrNull()
            ?: JsonObject()
    private const val SOURCE="_rawline_source"
    private const val OLD_SOURCE="_qthrone_source"
    private const val OWNER_GID="_rawline_owner_gid"
    private const val CONTENT_HASH="_rawline_content_sha256"
    private fun canonicalProvider(value:String)=when(value.lowercase()) { "happ" -> "Happ";"incy" -> "Incy";else -> value.ifBlank { "Happ" } }
    fun source(document:JsonObject,fallback:String="Happ") = canonicalProvider(document.string(SOURCE).ifEmpty { document.string(OLD_SOURCE) }.ifBlank { fallback })
    fun profileId(document:JsonObject):String = document.string("id").trim()
    fun ownerGid(document:JsonObject):Long = document.integer(OWNER_GID)
    fun tagged(document:JsonObject,provider:String,ownerGid:Long=-1L)=document.copy().apply {
        this[SOURCE]=canonicalProvider(provider)
        if(ownerGid>0L) this[OWNER_GID]=ownerGid
    }
    fun externalDocument(document:JsonObject)=document.copy().apply {
        remove(SOURCE);remove(OLD_SOURCE);remove(OWNER_GID);remove(CONTENT_HASH)
    }
    /** Stable identity: source + INCY `id` when present, falling back to source + `Name` when `id` is absent. */
    fun key(document:JsonObject,fallback:String="Happ"):String {
        val provider=source(document,fallback)
        val id=profileId(document)
        return if(id.isNotEmpty()) "$provider\u0000id:$id" else "$provider\u0000${document.string("Name")}"
    }
    /** Deterministic SHA-256 content digest of an external INCY/Happ profile document (for empty LastUpdated dedup). */
    fun contentHash(document:JsonObject):String {
        val canonical=externalDocument(document).apply { remove("LastUpdated") }.toCompact()
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
    fun sameSettings(a:JsonObject,b:JsonObject):Boolean {
        fun clean(document:JsonObject)=externalDocument(document).apply { remove("Name");remove("LastUpdated") }
        return clean(a)==clean(b)
    }
    data class Choice(val document:JsonObject,val keys:Set<String>,val label:String,val providers:String)
    fun choices(profiles:List<JsonObject>,selected:JsonObject,fallback:String):List<Choice> {
        val groups=mutableListOf<MutableList<JsonObject>>()
        for(raw in profiles) {
            val document=tagged(raw,source(raw,fallback))
            val matching=groups.firstOrNull { sameSettings(it.first(),document) }
            if(matching==null) groups.add(mutableListOf(document)) else matching.add(document)
        }
        return groups.map { group ->
            val document=group.firstOrNull { key(it)==key(selected,fallback) } ?: group.first()
            Choice(document,group.map { key(it) }.toSet(),document.string("Name").ifBlank { "Default" },
                group.map { source(it) }.distinct().joinToString(" / "))
        }
    }
    data class Result(val profiles:List<JsonObject>,val selected:String,val provider:String)
    fun requiresReload(beforeEnabled:Boolean,afterEnabled:Boolean,before:String,after:String):Boolean {
        if(!beforeEnabled && !afterEnabled) return false
        if(beforeEnabled!=afterEnabled) return true
        if(before==after) return false
        val a=JsonInput.parseObjectOrNull(before);val b=JsonInput.parseObjectOrNull(after)
        return if(a!=null && b!=null) !sameSettings(a,b) else true
    }
    private fun findMatchIndex(profiles:List<JsonObject>,document:JsonObject,fallback:String):Int {
        val targetKey=key(document,fallback)
        val exact=profiles.indexOfFirst { key(it,fallback)==targetKey }
        if(exact>=0) return exact
        // Upgrade smoothly when a previously saved profile had no `id` yet and now arrives with the same provider + Name.
        val incomingId=profileId(document)
        val incomingName=document.string("Name")
        val incomingSource=source(document,fallback)
        if(incomingId.isNotEmpty() && incomingName.isNotEmpty()) {
            return profiles.indexOfFirst {
                profileId(it).isEmpty() && source(it,fallback)==incomingSource && it.string("Name")==incomingName
            }
        }
        return -1
    }
    fun merge(existing:List<JsonObject>,selection:String,legacyProvider:String,
        commands:List<ProviderRouting.Command>,manual:Boolean,ownerGid:Long=-1L):Result {
        val fallback=legacyProvider.ifBlank { "Happ" }
        val firstImport=selection.isBlank()
        val profiles=existing.map { tagged(it,source(it,fallback),ownerGid(it).takeIf { g -> g > 0L } ?: ownerGid) }.toMutableList()
        var selected=JsonInput.parseObjectOrNull(selection)?.let {
            tagged(it,source(it,fallback),ownerGid(it).takeIf { g -> g > 0L } ?: ownerGid)
        }?.toCompact() ?: selection
        for(command in commands) {
            if(command.off) { if(!manual) selected="off";continue }
            val document=command.document?.let { tagged(it,command.provider,ownerGid) } ?: continue
            val index=findMatchIndex(profiles,document,fallback)
            if(index>=0) {
                val previous=profiles[index]
                val oldStamp=previous.variantLong("LastUpdated");val stamp=document.variantLong("LastUpdated")
                if(stamp>0 && oldStamp>0 && stamp<oldStamp) continue
                // When LastUpdated is empty/absent, detect unchanged duplicate content by hash and update atomically on change.
                val sameContent=stamp<=0 && oldStamp<=0 && contentHash(previous)==contentHash(document) &&
                    previous.string("Name")==document.string("Name") && profileId(previous)==profileId(document)
                val replacement=if(sameContent) previous else document
                profiles[index]=replacement
                val active=JsonInput.parseObjectOrNull(selected)
                if(active!=null && (key(active,fallback)==key(previous,fallback) || key(active,fallback)==key(document,fallback))) {
                    selected=replacement.toCompact()
                }
            } else profiles.add(document)
            if(selected.isBlank() || (command.activate && !manual && firstImport)) selected=document.toCompact()
        }
        val provider=JsonInput.parseObjectOrNull(selected)?.let { source(it,fallback) } ?: fallback
        return Result(profiles,selected,provider)
    }
}
