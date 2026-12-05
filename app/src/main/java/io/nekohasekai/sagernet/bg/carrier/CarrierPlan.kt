package app.rawline.mobile.bg.carrier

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
            val identity=(profile as app.rawline.mobile.outbound.Outbound).exportToJson().also { it.remove("name");it.remove("tag") }.toCompact()
            val key=java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
            CarrierPool.activePlan(key)?.let { return it }
            val runtimeProfile = if(withAccount) withLabAccount(profile, interactive) else forValidation(profile)
            val loopback=InetAddress.getByName("127.0.0.1")
            val credentials=CarrierBridgeCredentials.fresh()
            return ServerSocket(0,1,loopback).use { tcp -> DatagramSocket(0,loopback).use { udp ->
                CarrierPlan(profileId,profile.carrierKind,tcp.localPort,key,profile.isTcpOnlyBridge,credentials,
                    runtimeProfile.privateConfig(tcp.localPort,udp.localPort,credentials).also {
                        if(profile is Qwdtt && profile.type=="qwdtt" && profile.hashSource=="auto" && !it.contains("turn_account")) it["vk_auth"]="account"
                    }.toCompact())
            } }
        }

        private fun copyOf(profile: Qwdtt): Qwdtt = (OutboundFactory.newByType(profile.type) as Qwdtt).also { check(it.parseFromJson(profile.exportToJson())) }
        private fun copyOf(profile: Freeturn): Freeturn = Freeturn().also { check(it.parseFromJson(profile.exportToJson())) }

        /**
         * The launch's own account, as the desktop's RelayTurnAccount gives it: MRTT the server's binding or a lab account,
         * FreeTurn the VK token of a lab account, the qWDTT family the chosen lab account or, in the hash mode, its hashes.
         */
        internal fun withLabAccount(profile: NativeCarrier, interactive: Boolean): NativeCarrier = when {
            profile is Mrtt -> if(profile.useServer && profile.hasServerBinding()) profile
                else (copyOf(profile) as Mrtt).also { it.turnAccount = AccountLab.turnAccount("mrtt", profile.server, profile.serverPort, profile.provider, interactive) }
            profile is Freeturn -> {
                if(profile.provider == "direct") profile
                else {
                    val token = AccountLab.turnAccount("freeturn", profile.server, profile.serverPort, "vk", interactive)?.string("token").orEmpty()
                    val hashes = AccountLab.hashAccount()
                    val base = if(profile.hashSource == "auto")
                        profile.withCalls(hashes.selectedHashes(hashes.selectionKey(profile.type, profile.server, profile.serverPort)).ifEmpty { hashes.hashes(1, interactive) })
                        else copyOf(profile)
                    base.also { it.vkToken = token }
                }
            }
            profile is Qwdtt -> {
                val account = AccountLab.turnAccount(profile.type, profile.server, profile.serverPort, "vk", interactive)
                when {
                    account == null -> {
                        val hashes = AccountLab.hashAccount()
                        NativeHashPolicy.runtimeProfile(profile, hashes.selectedHashes(hashes.selectionKey(profile.type, profile.server, profile.serverPort)),
                            { hashes.hashes(it, interactive) }) { hashes.tokenForCalls(interactive) }
                    }
                    // CSQTT joins with an account through its own Auto JS: the account's token.
                    profile is Csqtt -> (copyOf(profile) as Csqtt).also { it.hashSource = "auto_js"; it.vkAnonPath = "auto_js"; it.vkAccessToken = account.string("token") }
                    else -> copyOf(profile).also { it.turnAccount = account }
                }
            }
            else -> profile
        }

        /** A configuration check only: the account is the launch's, so a stand-in takes its place. */
        internal fun forValidation(profile: NativeCarrier): NativeCarrier = when {
            profile is Mrtt -> (copyOf(profile) as Mrtt).also { it.turnAccount = jsonObjectOf("provider" to profile.provider, "token" to "validation") }
            profile is Freeturn -> copyOf(profile).also { it.vkToken = "validation" }
            profile is Qwdtt && profile.hashSource == "manual" && profile.hashes.isEmpty() && profile !is Csqtt ->
                copyOf(profile).also { it.turnAccount = jsonObjectOf("provider" to "vk", "token" to "validation") }
            else -> profile
        }
    }
}
