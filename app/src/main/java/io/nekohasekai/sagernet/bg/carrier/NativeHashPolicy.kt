package app.rawline.mobile.bg.carrier

import app.rawline.mobile.outbound.types.Qwdtt
import app.rawline.mobile.outbound.types.WdttPlus
import app.rawline.mobile.outbound.types.Csqtt
import app.rawline.mobile.outbound.types.Mrtt
import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.OutboundFactory

object NativeHashPolicy {
    /** These clients can share the created hashes. CSQTT also accepts a link's own token. MRTT 1.3 has no hashes. */
    fun supportsAutomatic(profile: Qwdtt) = profile.type in listOf("qwdtt", "csqtt", "wdttplus")

    fun applyDefaultSource(profile: Qwdtt, source: String?) {
        if (!supportsAutomatic(profile) || profile.hashSourceChosen) return
        profile.hashSource = if (source == "auto") "auto" else "manual"
        profile.hashSourceChosen = true
    }

    /** A launch-only copy keeps account calls out of stored profiles, exports and subscriptions. */
    fun runtimeProfile(profile: Qwdtt, obtainHashes: (Int) -> List<String>): Qwdtt =
        runtimeProfile(profile, obtainHashes) { VkRelayAccount.tokenForCalls() }

    internal fun runtimeProfile(profile: Qwdtt, obtainHashes: (Int) -> List<String>, obtainToken: () -> String): Qwdtt =
        runtimeProfile(profile, emptyList(), obtainHashes, obtainToken)

    /** [picked]: the created hashes chosen for this server; none chosen takes the first ones and creates what is missing. */
    internal fun runtimeProfile(profile: Qwdtt, picked: List<String>, obtainHashes: (Int) -> List<String>, obtainToken: () -> String): Qwdtt {
        if (!supportsAutomatic(profile)) return profile
        if(profile is Csqtt && profile.hashSource=="auto_js") {
            if(profile.vkAccessToken.isNotBlank()) return profile
            val copy=Csqtt()
            check(copy.parseFromJson(profile.exportToJson()))
            copy.vkAccessToken=obtainToken()
            check(copy.vkAccessToken.isNotBlank() && copy.vkAccessToken.length<=4096 && copy.vkAccessToken.none { it.isWhitespace() || it.isISOControl() }) {
                "Не удалось получить токен привязанного аккаунта VK"
            }
            return copy
        }
        if (profile.hashSource != "auto") return profile
        val copy = OutboundFactory.newByType(profile.type) as Qwdtt
        check(copy.parseFromJson(profile.exportToJson()))
        val slots = profile.hashSlots
        val count = (if(profile is Csqtt) (copy.workers+9)/10 else (copy.workers+26)/27).coerceIn(1, slots)
        val hashes = picked.take(slots).ifEmpty { obtainHashes(count) }
        check((picked.isNotEmpty() || hashes.size == count) && hashes.isNotEmpty() && hashes.distinct().size == hashes.size && hashes.all {
            it.matches(Regex("[A-Za-z0-9_-]{16,512}"))
        }) { "VK не вернул необходимые хеши звонков" }
        copy.hashes = hashes.toList()
        copy.hashSource = "manual"
        // Fewer chosen hashes than the workers were set for carry only what each hash can take.
        if (picked.isNotEmpty() && copy !is WdttPlus) copy.workers = copy.workers.coerceAtMost(hashes.size * if (copy is Csqtt) 10 else 27)
        return copy
    }

    fun subscriptionIdentity(profile: Qwdtt): String = profile.exportIdentity().also {
        it.remove("hashes")
        it.remove("workers")
    }.toCompact()
    fun defaultDeviceId(hwid: String): String = java.util.UUID.nameUUIDFromBytes(
        ("Rawline-native:"+hwid).toByteArray(Charsets.UTF_8)).toString()
    /** One identity per phone: servers bind passwords to it. */
    fun ownDeviceId(): String = defaultDeviceId(app.rawline.mobile.group.DeviceDetails.get().hwid)
    fun preserve(incoming: Qwdtt, previous: List<Qwdtt>) {
        val sameType = previous.filter { it.type == incoming.type }
        val named = if(incoming.name.isNotBlank()) sameType.filter { it.name == incoming.name } else emptyList()
        val matches = if(named.size == 1) named else sameType.filter {
            it.server == incoming.server && it.serverPort == incoming.serverPort && it.password == incoming.password
        }
        // Own access the subscription now brings: a VK token (Auto JS) or call hashes.
        val ownToken = incoming is Csqtt && incoming.hashSource == "auto_js" && incoming.vkAccessToken.isNotBlank()
        val ownHashes = incoming is Csqtt && incoming.hashSource == "manual" && incoming.hashes.isNotEmpty()
        matches.singleOrNull()?.let {
            incoming.deviceId=it.deviceId
            incoming.deviceIdProvided=true
            incoming.hashSource = it.hashSource; incoming.hashSourceChosen = true
            // A CSQTT subscription that switches between a token and hashes moves the profile with it;
            // otherwise the new access would sit unused behind the old source (RawlineMobile#43).
            if (ownToken && it.hashSource != "auto_js") incoming.hashSource = "auto_js"
            if (ownHashes && it.hashSource == "auto_js") incoming.hashSource = "manual"
            incoming.manualHashesOverride = it.manualHashesOverride
            // Slots the user edited stay as they are; otherwise the subscription owns its leading slots
            // and local trailing slots survive until replaced.
            if (it.hashSource == "manual") incoming.hashes = if (it.manualHashesOverride) it.hashes
                else mergeSlots(incoming.hashes,it.hashes,it.hashSlots)
            // Everything below is the user's choice, kept like hashes and workers.
            incoming.preferTeams=it.preferTeams
            incoming.preferMax=it.preferMax
            if(incoming !is Mrtt) incoming.turnSource=it.turnSource
            incoming.mode=it.mode
            incoming.turnTcp=it.turnTcp
            incoming.captchaMode=it.captchaMode
            if(incoming.type=="qwdtt") {
                incoming.obfs=it.obfs;incoming.vkAnonPath=it.vkAnonPath;incoming.goDns=it.goDns
                if(!incoming.rawPortProvided) incoming.rawPort=it.rawPort
                if(!incoming.directPortProvided) incoming.directPort=it.directPort
                if(!incoming.customTurnIpsProvided) incoming.customTurnIps=it.customTurnIps
                if(incoming.diagKey.isBlank()) incoming.diagKey=it.diagKey
            }
            if(incoming is Csqtt && it is Csqtt) {
                incoming.turnTransport=it.turnTransport;incoming.srtpMode=it.srtpMode;incoming.obfs=it.obfs
                incoming.vkAnonPath=it.vkAnonPath;incoming.fingerprint=it.fingerprint;incoming.clientIds=it.clientIds
                incoming.customTurnIps=it.customTurnIps;incoming.version=it.version;incoming.dpiSplit=it.dpiSplit
                // An updated token in the subscription wins; a locally entered one survives an absent one.
                if(incoming.vkAccessToken.isBlank()) incoming.vkAccessToken=it.vkAccessToken
            }
            // MRTT 1.3: the service and the TURN source are the user's choice, as the app keeps them per profile.
            if(incoming is Mrtt && it is Mrtt) {
                incoming.turnTransport=it.turnTransport;incoming.srtpMode=it.srtpMode;incoming.customTurnIps=it.customTurnIps
                // Do not carry client mode or a different service across a changed server grant.
                if (incoming.server == it.server && incoming.serverPort == it.serverPort && incoming.password == it.password &&
                    incoming.binding == it.binding && incoming.serverAccess == it.serverAccess) {
                    incoming.provider=it.provider
                    incoming.useServer=it.useServer
                    incoming.turnSource=it.turnSource
                }
            }
            if(incoming is WdttPlus && it is WdttPlus) {
                incoming.tcpOnly=it.tcpOnly;incoming.turnSni=it.turnSni;incoming.rtMasque=it.rtMasque
                incoming.rtMasqueServerBootstrap=it.rtMasqueServerBootstrap;incoming.fingerprint=it.fingerprint
                incoming.clientIds=it.clientIds;incoming.vkCallsPreflight=it.vkCallsPreflight
                incoming.engine=it.engine;incoming.rawPort=it.rawPort
            }
            incoming.workers=when(incoming) {
                is Csqtt -> Csqtt.normalizeWorkers(it.workers)
                is Mrtt -> it.workers.coerceIn(1,Mrtt.MAX_WORKERS)
                is WdttPlus -> WdttPlus.normalizeWorkers(it.workers,incoming.maxWorkers)
                else -> preservedWorkers(it.workers,workerLimit(incoming))
            }
        }
    }
    /**
     * FreeTurn and olcRTC: how this device reaches the service is the user's choice across a subscription update; the
     * server, the room and the keys are the subscription's (the desktop's Subscription::PreserveRelaySettings).
     */
    fun preserveOther(incoming: Outbound, previous: Collection<Outbound>) {
        val current = incoming.exportToJson()
        val address = when (incoming.type) { "freeturn" -> listOf("server", "server_port"); "olcrtc" -> listOf("provider", "room"); else -> return }
        val sameType = previous.filter { it.type == incoming.type }
        val named = if (incoming.name.isNotBlank()) sameType.filter { it.name == incoming.name } else emptyList()
        val old = (if (named.size == 1) named else sameType.filter { candidate ->
            candidate.exportToJson().let { json -> address.all { json[it]?.toString() == current[it]?.toString() } }
        }).singleOrNull()?.exportToJson() ?: return
        if (incoming.type == "freeturn") {
            for (key in listOf("relay_transport", "threads", "streams_per_cred", "dns_mode")) if (old.contains(key)) current[key] = old[key]
            current["prefer_teams"] = old.bool("prefer_teams")
            current["prefer_max"] = old.bool("prefer_max")
            if (old.contains("turn_source")) current["turn_source"] = old["turn_source"]
        } else {
            if (old.contains("dns")) current["dns"] = old["dns"]
            if (old.string("transport") == current.string("transport")) {
                val options = current.obj("options").copy()
                val chosen = old.obj("options")
                for (key in listOf("vp8-fps", "vp8-batch", "fps", "batch")) if (chosen.contains(key)) options[key] = chosen[key]
                if (options.isNotEmpty()) current["options"] = options
            }
        }
        incoming.parseFromJson(current)
    }
    fun workerLimit(profile:Qwdtt):Int {
        if(profile is Csqtt) return 100
        if(profile is Mrtt) return Mrtt.MAX_WORKERS
        val slots=if(profile is WdttPlus) 4 else Qwdtt.MAX_HASHES
        val hashes=if(profile.hashSource=="auto") slots else profile.hashes.size.coerceIn(1,slots)
        // WDTT Plus groups 9 workers each up to 108 whatever the hash count.
        if(profile is WdttPlus) return (profile.maxWorkers / 9 * 9).takeIf { it >= 9 }?.coerceAtMost(108) ?: 108
        return (hashes*27).coerceAtMost(Qwdtt.MAX_WORKERS)
    }
    /** The user's count stays; it only drops when the new hash slots no longer allow it. */
    fun preservedWorkers(previous:Int,currentLimit:Int):Int = previous.coerceIn(9,currentLimit)/9*9
    fun mergeSlots(subscription:List<String>, previous:List<String>,limit:Int):List<String> {
        val prefix=subscription.take(limit)
        return (prefix+previous.drop(prefix.size)).distinct().take(limit)
    }
}
