package app.rawline.mobile.bg.carrier

import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.OutboundFactory
import app.rawline.mobile.outbound.json.jsonObjectOf
import app.rawline.mobile.outbound.types.Csqtt
import app.rawline.mobile.outbound.types.Freeturn
import app.rawline.mobile.outbound.types.Mrtt
import app.rawline.mobile.outbound.types.Qwdtt
import app.rawline.mobile.outbound.types.Socks
import java.net.ServerSocket
import java.net.DatagramSocket
import java.net.InetAddress

/** One generation owns its bridge; no runtime secret is written back to a stored profile. */
class CarrierPlan private constructor(
    val profileId:Long, val kind:CarrierKind, val port:Int, val key:String,
    val tcpOnly: Boolean,
    val credentials:CarrierBridgeCredentials, val privateJson:String,
    internal val freeTurnVkSlot: String?,
) {
    fun outbound()=Socks().also {
        it.server="127.0.0.1";it.serverPort=port
        it.username=credentials.username;it.password=credentials.password
    }
    companion object {
        /**
         * [withAccount] false checks the configuration only: automatic hashes are not requested from VK.
         * [interactive] false (tests) never waits for a VK sign-in.
         */
        fun qwdtt(profileId:Long, profile:NativeCarrier, withAccount:Boolean=true, interactive:Boolean=true):CarrierPlan {
            val key=keyOf(profile,if(withAccount) AccountLab.choice(profile as Outbound) else "validation")
            CarrierPool.activePlan(key)?.let { return it }
            var vkSlot: String? = null
            val runtimeProfile = if(withAccount) withLabAccount(profile, interactive) { vkSlot = it } else forValidation(profile)
            val loopback=InetAddress.getByName("127.0.0.1")
            val credentials=CarrierBridgeCredentials.fresh()
            return ServerSocket(0,1,loopback).use { tcp -> DatagramSocket(0,loopback).use { udp ->
                CarrierPlan(profileId,profile.carrierKind,tcp.localPort,key,profile.isTcpOnlyBridge,credentials,
                    runtimeProfile.privateConfig(tcp.localPort,udp.localPort,credentials).also {
                        if(profile is Qwdtt && profile.type=="qwdtt" && !it.contains("vk_auth") && profile.hashSource=="auto" && !it.contains("turn_account")) it["vk_auth"]="account"
                    }.toCompact(), vkSlot)
            } }
        }

        private fun keyOf(profile:NativeCarrier, selection:String):String {
            val identity=(profile as Outbound).exportToJson().also { it.remove("name");it.remove("tag") }.toCompact()
            return java.security.MessageDigest.getInstance("SHA-256").digest((identity+"\u0000"+selection).toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
        }

        /**
         * The connected tunnel of the same server, device and password when [profile] differs from it only in its other
         * settings. A second session would take that tunnel over, so tests go through it.
         */
        fun connectedWithOtherSettings(profile:NativeCarrier):CarrierPlan? {
            if(profile.carrierKind !in NativeSessionPolicy.SHARED_KINDS) return null
            if(CarrierPool.activePlan(keyOf(profile,AccountLab.choice(profile as Outbound)))!=null) return null
            // A configuration that cannot be written is the build's error to report.
            val config=runCatching { forValidation(profile).privateConfig(1,1,CarrierBridgeCredentials.fresh()).toCompact() }.getOrNull() ?: return null
            return CarrierPool.connectedPlan(profile.carrierKind,config) ?: CarrierPool.connectedPlans(profile.carrierKind).firstOrNull {
                NativeSessionPolicy.sameAccessByAddress(profile.carrierKind,it.privateJson,config,::addressesOf) }
        }

        /** Never for long: an unanswered name counts as another server. */
        private fun addressesOf(host:String):Set<String> {
            val lookup=java.util.concurrent.FutureTask { InetAddress.getAllByName(host).mapNotNull { it.hostAddress }.toSet() }
            Thread(lookup,"test-host").apply { isDaemon=true }.start()
            return runCatching { lookup.get(2,java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(emptySet())
        }

        private fun copyOf(profile: Qwdtt): Qwdtt = (OutboundFactory.newByType(profile.type) as Qwdtt).also { check(it.parseFromJson(profile.exportToJson())) }
        private fun copyOf(profile: Freeturn): Freeturn = Freeturn().also { check(it.parseFromJson(profile.exportToJson())) }

        /**
         * The launch's own account, as the desktop's RelayTurnAccount gives it: MRTT the server's binding or a lab account,
         * FreeTurn and the qWDTT family the chosen account of any service or VK Teams guest calls.
         */
        internal fun withLabAccount(profile: NativeCarrier, interactive: Boolean, onFreeTurnSlot: (String) -> Unit = {}): NativeCarrier = when {
            profile is Mrtt -> when {
                profile.provider=="teams" || (profile.useServer && profile.hasServerBinding()) -> profile
                // Nothing bound and nothing chosen: guest calls, as in the other relay profiles.
                !AccountLab.choice(profile).startsWith(if(profile.provider=="max") "max" else "account") &&
                    (if(profile.provider=="max") AccountLab.linkedMax() else AccountLab.linkedVk()).isEmpty() && !AccountLab.signedOut(profile.provider) ->
                    (copyOf(profile) as Mrtt).also { it.provider = "teams" }
                else -> (copyOf(profile) as Mrtt).also { it.turnAccount = AccountLab.turnAccount("mrtt", profile.server, profile.serverPort, profile.provider, interactive, profile.password, profile.turnSource) }
            }
            profile is Freeturn -> {
                val slot = if(profile.provider == "direct") null else source(profile)
                when {
                    slot == null -> profile
                    slot == AccountLab.TEAMS -> copyOf(profile).also { it.teams = true }
                    slot.startsWith("max") -> copyOf(profile).also { it.turnAccount = AccountLab.slotTurnAccount(slot, interactive) }
                    else -> {
                        onFreeTurnSlot(slot)
                        val account = AccountLab.vk(slot)
                        // Creating a call may itself refresh the token.
                        profile.forAccount { account.hashes(1, interactive).single() }.also {
                            it.vkToken = account.tokenForCalls(interactive)
                        }
                    }
                }
            }
            // An imported CSQTT profile carries its own VK token (Auto JS) or its own call hashes: it connects with them
            // as it did before 1.2.0, as on the desktop: only a choice made for this very profile overrides them, never
            // the import default or the server-wide choice.
            profile is Csqtt && profile.turnAccount == null && ownsCsqttAccess(profile) &&
                AccountLab.ownOr(profile.turnSource) { AccountLab.profileChoice(profile.type, profile.server, profile.serverPort, profile.password) }.let { it.isEmpty() || it == AccountLab.HASHES } -> profile
            profile is Qwdtt -> {
                val slot = if(profile.turnAccount != null) "" else source(profile)
                if(slot == AccountLab.TEAMS) copyOf(profile).also { it.teams = true }
                else {
                    val account = profile.turnAccount ?: AccountLab.slotTurnAccount(slot, interactive)
                    // CSQTT joins with a VK account through its own Auto JS: the account's token. TURN of any other
                    // service comes from the bridge.
                    if(profile is Csqtt && account.string("provider") == "vk") (copyOf(profile) as Csqtt).also {
                        it.hashSource = "auto_js"; it.vkAnonPath = "auto_js"; it.vkAccessToken = account.string("token")
                    } else copyOf(profile).also { it.turnAccount = account }
                }
            }
            else -> profile
        }

        /** The profile's TURN source: a lab slot or [AccountLab.TEAMS]. */
        private fun source(profile: Outbound) = AccountLab.sourceSlot(AccountLab.choice(profile), AccountLab.linkedVk(), AccountLab.linkedMax(), AccountLab.signedOut("vk"), AccountLab.signedOut("max"))

        /** The profile can reach VK by itself: its own Auto JS token, or manual call hashes. */
        internal fun ownsCsqttAccess(profile: Csqtt): Boolean =
            (profile.hashSource == "auto_js" && profile.vkAccessToken.isNotBlank()) ||
                (profile.hashSource == "manual" && profile.hashes.isNotEmpty())

        /** A configuration check only: the account is the launch's, so a stand-in takes its place. */
        internal fun forValidation(profile: NativeCarrier): NativeCarrier = when {
            profile is Mrtt -> (copyOf(profile) as Mrtt).also { it.turnAccount = jsonObjectOf("provider" to profile.provider, "token" to "validation") }
            profile is Freeturn -> (if (profile.provider == "direct") copyOf(profile) else profile.forAccount { "validation" }).also { it.vkToken = "validation" }
            profile is Csqtt -> (copyOf(profile) as Csqtt).also { it.hashSource="auto_js"; it.vkAnonPath="auto_js"; it.vkAccessToken="validation" }
            profile is Qwdtt ->
                copyOf(profile).also { it.turnAccount = jsonObjectOf("provider" to "vk", "token" to "validation") }
            else -> profile
        }
    }
}
