package app.rawline.mobile.bg

import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.readableMessage
import app.rawline.mobile.outbound.json.jsonObjectOf
import app.rawline.core.mobile.Mobile
import app.rawline.core.mobile.WarpIdentity
import app.rawline.core.mobile.WarpRegisterRequest
import java.util.UUID

/**
 * :bg side of ICoreService.warpRegister (rpc/warp.go through core/mobile/warp.go). Blocks the binder thread for at
 * most 10 s + 10 s per API host; like the desktop RPC, failures travel in "error" instead of as exceptions.
 */
object WarpRegistration {

    private const val EARLY_STOPS = 32

    // The registrations that run, and the last stops that came before their start; some of those starts never come.
    private val requests = HashMap<String, WarpRegisterRequest>()
    private val stopped = LinkedHashSet<String>()

    private fun begin(id: String): WarpRegisterRequest = synchronized(requests) {
        WarpRegisterRequest().also {
            if (stopped.remove(id)) it.cancel()
            requests[id] = it
        }
    }

    fun stop(registerId: String) {
        if (registerId.isEmpty()) return
        synchronized(requests) {
            val running = requests[registerId]
            if (running != null) running.cancel()
            else if (stopped.add(registerId) && stopped.size > EARLY_STOPS) stopped.remove(stopped.first())
        }
        // A server's transport may still be starting, before the core is asked.
        WarpCheck.cancel(registerId)
    }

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
        registerId: String,
    ): String {
        val id = registerId.ifEmpty { UUID.randomUUID().toString() }
        val request = begin(id)
        return try {
            request.tunnelType = tunnelType
            for (host in apiHosts) request.addAPIHost(host)
            answer(
                if (serverId > 0 && CoreRuntime.running?.profileId != serverId)
                    WarpCheck.throughServer(serverId, id) { Mobile.warpRegisterThrough(CoreRuntime.platform, it, request) }
                else plain(request, proxy, useCurrent || serverId > 0, tlsFragment, tlsRecordFragment, tlsFragmentFallbackDelay)
            )
        } catch (e: Throwable) {
            // The chosen way is the only one: a failure is reported, never retried another way.
            Logs.w(e)
            jsonObjectOf("error" to e.readableMessage).toCompact()
        } finally {
            synchronized(requests) { requests.remove(id) }
        }
    }

    /** Through the connected tunnel, or directly. */
    private fun plain(
        request: WarpRegisterRequest, proxy: String, useCurrent: Boolean,
        tlsFragment: Boolean, tlsRecordFragment: Boolean, tlsFragmentFallbackDelay: String,
    ): WarpIdentity {
        request.proxy = proxy
        if (!useCurrent && proxy.isBlank()) {
            request.setTLSFragment(tlsFragment)
            request.setTLSRecordFragment(tlsRecordFragment)
            if (tlsFragment) request.setTLSFragmentFallbackDelay(tlsFragmentFallbackDelay)
        }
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
