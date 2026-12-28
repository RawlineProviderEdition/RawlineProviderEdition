package app.rawline.mobile.ui.warp

import app.rawline.mobile.R
import app.rawline.mobile.aidl.ICoreService
import app.rawline.mobile.bg.CoreServiceClient
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.ktx.appProxyHost
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.app
import app.rawline.mobile.ktx.appRequestsNeedProxy
import app.rawline.mobile.ktx.appRequestsViaProxy
import app.rawline.mobile.ktx.LOCALHOST
import app.rawline.mobile.ktx.readableMessage
import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.config.WarpHop
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.link.LinkCodec
import app.rawline.mobile.outbound.types.Masque
import app.rawline.mobile.utils.ru
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Main-process side of the WARP registration (src/configs/sub/warp.cpp); the core call itself runs in :bg. */
object WarpClient {

    const val TUNNEL_WIREGUARD = "wireguard"
    const val TUNNEL_MASQUE = "masque"
    /** The warp_mode that runs the WireGuard identity as AmneziaWG; it registers as [TUNNEL_WIREGUARD]. */
    const val MODE_AMNEZIA = "amnezia"
    const val DEFAULT_API_HOST = "api.cloudflareclient.com"
    const val TERMS_URL = "https://www.cloudflare.com/application/terms/"

    /** One registration of the requested tunnel type; device id, token and license are not stored (as on the desktop). */
    class Identity(
        val deviceId: String,
        val token: String,
        val license: String,
        val ipv4: String,
        val ipv6: String,
        val privateKey: String,
        val peerPublicKey: String,
        val endpoint: String,
        val reserved: List<String>,
    ) {
        /** `ipv4/32`, `ipv6/128` (dialog_manage_routes.cpp:481-483). */
        val addresses: List<String>
            get() = listOfNotNull(
                ipv4.takeIf { it.isNotEmpty() }?.let { "$it/32" },
                ipv6.takeIf { it.isNotEmpty() }?.let { "$it/128" },
            )

        /** The endpoint split into host (IPv6 unbracketed) and port (edit_wireguard.cpp:44-49); null without a port. */
        fun endpointHostPort(): Pair<String, String>? {
            val sep = endpoint.lastIndexOf(':')
            if (sep <= 0) return null
            var host = endpoint.substring(0, sep)
            if (host.startsWith('[') && host.endsWith(']')) host = host.substring(1, host.length - 1)
            return host to endpoint.substring(sep + 1)
        }
    }

    fun modeName(mode: String): String = app.getString(
        when (mode) {
            TUNNEL_MASQUE -> R.string.warp_mode_masque
            MODE_AMNEZIA -> R.string.warp_mode_amnezia
            else -> R.string.warp_mode_wireguard
        }
    )

    /** Whether the settings hold a whole identity of [mode]; amnezia also needs its packets. */
    fun isConfigured(mode: String): Boolean = if (mode == TUNNEL_MASQUE) {
        DataStore.warpMasquePrivateKey.isNotEmpty() && DataStore.warpMasquePeerPublicKey.isNotEmpty() &&
            DataStore.warpMasqueEp.isNotEmpty() && DataStore.warpMasqueIfcAddrs.isNotEmpty()
    } else {
        DataStore.warpPrivateKey.isNotEmpty() && DataStore.warpPublicKey.isNotEmpty() &&
            DataStore.warpEp.isNotEmpty() && DataStore.warpIfcAddrs.isNotEmpty() &&
            (mode != MODE_AMNEZIA || DataStore.warpAmneziaPackets.isNotEmpty())
    }

    /** Whether there is a WARP for all traffic: the chosen profile, else the identity in the settings. */
    fun isGenerated(): Boolean =
        if (DataStore.warpProfile > 0) WarpProfiles.byId(DataStore.warpProfile) != null else isConfigured(DataStore.warpMode)

    /** The mode of the WARP all traffic uses. */
    fun modeInUse(): String =
        DataStore.warpProfile.takeIf { it > 0 }?.let(WarpProfiles::byId)?.let(WarpHop::modeOf) ?: DataStore.warpMode

    /** normalizeWarpApiHosts (dialog_manage_routes.cpp:38-49). */
    fun normalizeApiHosts(text: String?): List<String> {
        val hosts = ArrayList<String>()
        for (line in text.orEmpty().split('\n')) {
            var host = line.trim().lowercase()
            if (host.startsWith("https://")) host = host.substring(8)
            else if (host.startsWith("http://")) host = host.substring(7)
            val end = host.indexOfFirst { it == '/' || it == '?' || it == '#' }
            if (end >= 0) host = host.substring(0, end)
            if (host.isNotEmpty() && host !in hosts) hosts.add(host)
        }
        return hosts
    }

    /**
     * warpProxy (warp.cpp:10-25) with the Android app-request rule of ktx/Nets.kt httpGet: when app requests use the
     * proxy they go through the mixed inbound, which speaks HTTP; without that inbound a VPN tunnels the request.
     * While no profile runs only net_use_proxy fails, the proxy service mode goes direct. "" is a direct request.
     */
    fun proxy(): String {
        if (!appRequestsViaProxy()) return ""
        if (!DataStore.serviceState.connected) {
            if (appRequestsNeedProxy()) error(app.getString(R.string.warp_proxy_not_started))
            return ""
        }
        if (DataStore.mixedInboundDisabled) return ""
        var host = DataStore.inboundAddress.let { if (it == "::") LOCALHOST else it }
        if (host.contains(':')) host = "[$host]"
        val credentials = if (DataStore.effectiveInboundAuth) {
            val user = LinkCodec.percentEncodeAll(DataStore.listenerUser)
            "$user:${LinkCodec.percentEncodeAll(DataStore.listenerPass)}@"
        } else {
            ""
        }
        return "http://$credentials$host:${DataStore.inboundHttpPort}"
    }

    /** RegisterWarp (warp.cpp) through ICoreService.warpRegister, through the server [serverId], directly past the VPN with 0, or with [AS_APP] as the
     * app's other requests go. The chosen way is the only one; failures throw with the core's text. */
    suspend fun register(tunnelType: String, serverId: Long = AS_APP): Identity = withContext(Dispatchers.IO) {
        val useCurrent = serverId == AS_APP && DataStore.serviceState.connected
        val proxy = if (useCurrent || serverId != AS_APP) "" else proxy()
        val hosts = DataStore.warpApiHosts.toTypedArray()
        val fragment = DataStore.warpApiTlsFragment
        val recordFragment = DataStore.warpApiTlsRecordFragment
        val fallbackDelay = if (fragment) DataStore.warpApiTlsFragmentFallbackDelay.trim() else ""
        val raw = try {
            stoppable({ service, id -> service.stopWarpRegister(id) }) { id ->
                CoreServiceClient.call {
                    it.warpRegister(tunnelType, proxy, hosts, useCurrent, fragment, recordFragment, fallbackDelay, serverId, id)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w(e)
            null
        }
        val result = raw?.let { JsonInput.parseObjectOrNull(it) }
            ?: error(app.getString(R.string.warp_core_unreachable))
        val coreError = result.string("error")
        if (coreError.isNotEmpty()) error(coreError)
        Identity(
            deviceId = result.string("device_id"),
            token = result.string("token"),
            license = result.string("license"),
            ipv4 = result.string("ipv4"),
            ipv6 = result.string("ipv6"),
            privateKey = result.string("private_key"),
            peerPublicKey = result.string("peer_public_key"),
            endpoint = result.string("endpoint"),
            reserved = result.string("reserved").split(',').map { it.trim() }.filter { it.isNotEmpty() },
        )
    }

    /**
     * GenerateWarpCamouflage (warp.cpp): a fresh offline QUIC flight through ICoreService.genQuicSignature, the
     * amnezia mode's I1-I5. A failure, or anything but one to five non-empty packets, fails with the text to show.
     */
    suspend fun generateCamouflage(): Result<List<String>> = withContext(Dispatchers.IO) {
        val raw = try {
            CoreServiceClient.call { it.genQuicSignature(CAMOUFLAGE_DOMAIN) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w(e)
            null
        }
        val result = raw?.let { JsonInput.parseObjectOrNull(it) }
        val packets = result?.array("packets")?.strings().orEmpty()
        var message = if (result == null) app.getString(R.string.warp_core_unreachable) else result.string("error")
        if (message.isEmpty() && (packets.isEmpty() || packets.size > 5 || packets.any { it.isEmpty() })) {
            message = app.getString(R.string.warp_quic_signature_invalid)
        }
        if (message.isEmpty()) {
            Result.success(packets)
        } else {
            Result.failure(IllegalStateException(app.getString(R.string.warp_quic_signature_failed, message)))
        }
    }

    /** What a page opened through a WARP showed; [unsupported]: the server runs apart, so nothing can be tried in advance. */
    class Check(val latency: Int, val node: String, val error: String, val unsupported: Boolean) {
        val connected get() = !unsupported && error.isEmpty()
    }

    /** The call blocks its thread until it is over, so cancelling it has to [stop] the work itself. */
    private suspend fun <T> stoppable(stop: (ICoreService, String) -> Unit, call: suspend (String) -> T): T = coroutineScope {
        val id = java.util.UUID.randomUUID().toString()
        var done = false
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!done) withContext(NonCancellable) {
                    runCatching { CoreServiceClient.call { stop(it, id) } }.onFailure { Logs.w(it) }
                }
            }
        }
        try {
            call(id).also { done = true }
        } finally {
            watcher.cancel()
        }
    }

    /** CheckWarp (warp.cpp) through ICoreService.checkWarp, behind [serverId] when it is > 0. */
    suspend fun check(outbound: Outbound, serverId: Long): Check = withContext(Dispatchers.IO) {
        val type = outbound.type
        val json = outbound.exportToJson().toCompact()
        val raw = try {
            stoppable({ service, id -> service.stopWarpCheck(id) }) { id -> CoreServiceClient.call { it.checkWarp(type, json, serverId, id) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w(e)
            null
        }
        val result = raw?.let { JsonInput.parseObjectOrNull(it) }
            ?: return@withContext Check(0, "", app.getString(R.string.warp_core_unreachable), false)
        Check(result.int("latency"), result.string("node"), result.string("error"), result.bool("unsupported"))
    }

    /** A WARP that connected, or why there is none: [reason] for the user, [details] for the log. */
    class Draft(val outbound: Outbound?, val check: Check?, val reason: String, val details: String) {
        val ready get() = outbound != null && check != null && (check.connected || check.unsupported)
    }

    /**
     * PrepareWarp (warp.cpp): registers and checks a WARP of [mode], "auto" trying every kind until one connects. Nothing
     * is saved. [identities] keeps the registrations between tries, so a repeat does not register another device.
     */
    suspend fun prepare(
        mode: String, name: String, serverId: Long, identities: MutableMap<String, Identity>, handshakeOnly: Boolean, progress: (String) -> Unit,
    ): Draft {
        val server = if (serverId > 0) withContext(Dispatchers.IO) { ProfileManager.getProfile(serverId) } else null
        val modes = when {
            mode != MODE_AUTO -> listOf(mode)
            // A server in a program of its own cannot be tried in advance; MASQUE also passes where only TCP does.
            server != null && server.outbound.isExtraCore() -> listOf(TUNNEL_MASQUE)
            else -> listOf(TUNNEL_WIREGUARD, MODE_AMNEZIA, TUNNEL_MASQUE)
        }
        if (server != null && server.outbound.isExtraCore() && identities.isEmpty() && ProfileManager.runningProfileId() != serverId) return Draft(
            null, null, ru("Сервер «${server.displayName()}» работает через отдельную программу. Сначала подключитесь к нему, затем повторите, или выберите другой."), "",
        )
        val details = ArrayList<String>()
        var draft: Outbound? = null
        var registered = false
        for (kind in modes) {
            val title = modeName(kind)
            val tunnel = if (kind == TUNNEL_MASQUE) TUNNEL_MASQUE else TUNNEL_WIREGUARD
            val identity = identities[tunnel] ?: run {
                progress(ru("Регистрирую WARP в Cloudflare…"))
                try {
                    register(tunnel, serverId).also { identities[tunnel] = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    details += "$title: ${e.readableMessage}"
                    null
                }
            }
            if (identity == null) {
                // Without one registration the next kind has nothing to go on either.
                if (draft == null) break
                continue
            }
            registered = true
            val packets = if (kind == MODE_AMNEZIA) generateCamouflage() else Result.success(emptyList())
            val packetsError = packets.exceptionOrNull()
            if (packetsError != null) {
                details += "$title: ${packetsError.readableMessage}"
                continue
            }
            val outbound = WarpProfiles.outbound(kind, name, identity, packets.getOrThrow())
            if (outbound is Masque) outbound.detour_handshake_only = handshakeOnly
            progress(ru(if (server == null) "Проверяю подключение: $title…" else "Проверяю подключение через «${server.displayName()}»: $title…"))
            val check = check(outbound, serverId)
            if (check.connected || check.unsupported) return Draft(outbound, check, "", "")
            details += "$title: ${check.error}"
            // The plain WireGuard draft is the one an address search starts from.
            if (draft == null) draft = outbound
        }
        val reason = when {
            draft == null && !registered && server != null ->
                "Через сервер «${server.displayName()}» не удалось зарегистрировать WARP: сервер не работает или закрывает Cloudflare. Выберите другой сервер."
            draft == null && !registered ->
                "Cloudflare не зарегистрировал WARP напрямую: его сервер не ответил или отказал. Если Cloudflare закрыт в вашей сети, " +
                    "выберите рабочий сервер в поле «Подключать» или включите фрагментацию TLS ниже на этом экране."
            draft == null -> "Не удалось собрать настройки WARP. Повторите ещё раз."
            server != null && handshakeOnly ->
                "WARP открылся через сервер «${server.displayName()}» не полностью или не перешёл на прямое подключение. Так бывает, если сервер не пропускает UDP, " +
                    "ваша сеть закрывает Cloudflare или сервер выходит на другой узел Cloudflare. Выберите другой сервер " +
                    "или снимите галку «Через сервер только подключиться»."
            server != null -> "Через сервер «${server.displayName()}» WARP не подключается: сервер не работает, не пропускает UDP или закрывает Cloudflare. " +
                "Выберите другой сервер или другой вид WARP."
            else -> "Напрямую WARP не подключается: в вашей сети этот адрес Cloudflare не отвечает. " +
                "Найдите рабочий адрес или подключайте WARP через свой сервер."
        }
        return Draft(draft, null, ru(reason), details.joinToString("\n"))
    }

    const val MODE_AUTO = "auto"
    private const val AS_APP = -1L

    private const val CAMOUFLAGE_DOMAIN = "www.cloudflare.com"
}
