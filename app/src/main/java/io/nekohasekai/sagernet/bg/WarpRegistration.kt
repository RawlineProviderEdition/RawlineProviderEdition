package app.rawline.mobile.bg

import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.readableMessage
import app.rawline.mobile.outbound.json.jsonObjectOf
import app.rawline.core.mobile.Mobile
import app.rawline.core.mobile.WarpIdentity
import app.rawline.core.mobile.WarpRegisterRequest

/**
 * :bg side of ICoreService.warpRegister (rpc/warp.go through core/mobile/warp.go). Blocks the binder thread for at
 * most 10 s + 10 s per API host; like the desktop RPC, failures travel in "error" instead of as exceptions.
 */
object WarpRegistration {

    /** Returns sorted-key JSON: {"device_id","endpoint","error","ipv4","ipv6","license","peer_public_key","private_key","reserved","token"}. */
    fun register(
        tunnelType: String,
        proxy: String,
        apiHosts: Array<String>,
        useCurrent: Boolean,
        tlsFragment: Boolean,
        tlsRecordFragment: Boolean,
        tlsFragmentFallbackDelay: String,
        serverId: Long,
    ): String {
        var serverError = ""
        if (serverId > 0) try {
            val request = WarpRegisterRequest()
            request.tunnelType = tunnelType
            for (host in apiHosts) request.addAPIHost(host)
            WarpCheck.throughServer(serverId) { Mobile.warpRegisterThrough(CoreRuntime.platform, it, request) }?.let { return answer(it) }
        } catch (e: Throwable) {
            Logs.w(e)
            serverError = e.readableMessage
        }
        return try {
            answer(plain(tunnelType, proxy, apiHosts, useCurrent, tlsFragment, tlsRecordFragment, tlsFragmentFallbackDelay))
        } catch (e: Throwable) {
            Logs.w(e)
            jsonObjectOf("error" to listOf(serverError, e.readableMessage).filter { it.isNotEmpty() }.joinToString("; ")).toCompact()
        }
    }

    /** Through the connected tunnel, or directly. */
    private fun plain(
        tunnelType: String, proxy: String, apiHosts: Array<String>, useCurrent: Boolean,
        tlsFragment: Boolean, tlsRecordFragment: Boolean, tlsFragmentFallbackDelay: String,
    ): WarpIdentity {
        val request = WarpRegisterRequest()
        request.tunnelType = tunnelType
        request.proxy = proxy
        if (!useCurrent && proxy.isBlank()) {
            request.setTLSFragment(tlsFragment)
            request.setTLSRecordFragment(tlsRecordFragment)
            if (tlsFragment) request.setTLSFragmentFallbackDelay(tlsFragmentFallbackDelay)
        }
        for (host in apiHosts) request.addAPIHost(host)
        return if (useCurrent) {
            val running = CoreRuntime.running ?: error("Active tunnel has stopped; reconnect before registering WARP")
            running.instance.warpRegister(request)
        } else Mobile.warpRegister(request)
    }

    private fun answer(identity: WarpIdentity): String = jsonObjectOf(
            "device_id" to identity.deviceID.orEmpty(),
            "endpoint" to identity.endpoint.orEmpty(),
            "error" to "",
            "ipv4" to identity.iPv4.orEmpty(),
            "ipv6" to identity.iPv6.orEmpty(),
            "license" to identity.license.orEmpty(),
            "peer_public_key" to identity.peerPublicKey.orEmpty(),
            "private_key" to identity.privateKey.orEmpty(),
            "reserved" to identity.reserved.orEmpty(),
            "token" to identity.token.orEmpty(),
        ).toCompact()
}
