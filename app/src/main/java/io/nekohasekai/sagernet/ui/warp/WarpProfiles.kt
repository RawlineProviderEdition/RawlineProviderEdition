package app.rawline.mobile.ui.warp

import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.RouteManager
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.database.SettingsMapper
import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.config.WarpHop
import app.rawline.mobile.outbound.types.Chain
import app.rawline.mobile.outbound.types.Masque
import app.rawline.mobile.outbound.types.WireGuard
import app.rawline.mobile.outbound.types.WireGuardPeer
import app.rawline.mobile.outbound.QtStrings

/** WARP identities of their own (the desktop's MakeWarpProfile): ordinary profiles for chains and routing rules. */
object WarpProfiles {

    const val GROUP = "WARP"

    /** [mode] is a warp_mode; [packets] are the AmneziaWG I1-I5. */
    fun outbound(mode: String, name: String, identity: WarpClient.Identity, packets: List<String>): Outbound {
        if (mode == WarpClient.TUNNEL_MASQUE) return Masque().apply {
            this.name = name.trim()
            val (host, port) = WarpHop.splitEndpoint(identity.endpoint, 443)
            server = host
            serverPort = port
            private_key = identity.privateKey.trim()
            peer_public_key = identity.peerPublicKey.trim()
            address = identity.addresses.toMutableList()
            mtu = 1280
        }
        return WireGuard().apply {
            this.name = name.trim()
            val (host, port) = WarpHop.splitEndpoint(identity.endpoint, 2408)
            server = host
            serverPort = port
            private_key = identity.privateKey.trim()
            address = identity.addresses.toMutableList()
            mtu = 1280
            peer = WireGuardPeer().also {
                it.public_key = identity.peerPublicKey.trim()
                it.address = host
                it.port = port
                it.reserved = identity.reserved.mapTo(ArrayList()) { value -> QtStrings.toInt(value) }
                it.persistent_keepalive = "10"
            }
            if (mode == WarpClient.MODE_AMNEZIA) WarpHop.applyCamouflage(this, packets)
        }
    }

    /** Whether the profile is a WARP one, wherever it came from. */
    fun isWarp(outbound: Outbound): Boolean = WarpHop.isWarp(outbound)

    fun modeName(outbound: Outbound): String = WarpClient.modeName(WarpHop.modeOf(outbound))

    // The identities older versions kept in the settings instead of a profile, shown under these ids.
    const val BUILTIN_WIREGUARD = -2L
    const val BUILTIN_MASQUE = -3L

    private fun builtinMode(id: Long): String =
        if (id == BUILTIN_MASQUE) WarpClient.TUNNEL_MASQUE else DataStore.warpMode.takeIf { it != WarpClient.TUNNEL_MASQUE } ?: WarpClient.TUNNEL_WIREGUARD

    /** A saved WARP or, for a BUILTIN id, the settings' identity as an unsaved one. */
    fun byId(id: Long): Outbound? {
        if (id > 0) return ProfileManager.getProfile(id)?.outbound?.takeIf(::isWarp)
        val mode = builtinMode(id)
        return if (WarpClient.isConfigured(mode)) WarpHop.outbound(SettingsMapper.generatorSettings().copy(warpMode = mode)) else null
    }

    /** The WARP all traffic uses when the switch is on; 0 when none is chosen. */
    fun chosenId(): Long = when {
        !WarpClient.isGenerated() -> 0L
        DataStore.warpProfile > 0 -> DataStore.warpProfile
        else -> if (DataStore.warpMode == WarpClient.TUNNEL_MASQUE) BUILTIN_MASQUE else BUILTIN_WIREGUARD
    }

    fun choose(id: Long) {
        DataStore.warpProfile = if (id > 0) id else -1L
        if (id < 0) DataStore.warpMode = builtinMode(id)
    }

    private fun clearBuiltin(id: Long) {
        if (id == BUILTIN_MASQUE) DataStore.warpMasquePrivateKey = "" else DataStore.warpPrivateKey = ""
    }

    /** Makes the settings' identity an ordinary profile, so it can be edited like the others. */
    suspend fun materialize(id: Long): Long {
        if (id > 0) return id
        val used = chosenId() == id
        val outbound = byId(id) ?: return 0L
        outbound.name = nextName(all().map { it.displayName() })
        val saved = save(outbound, null)
        clearBuiltin(id)
        if (used) choose(saved.id)
        return saved.id
    }

    /** Deletes a WARP; when all traffic went through it, the switch goes off with it. */
    suspend fun delete(id: Long) {
        val used = chosenId() == id
        if (id > 0) ProfileManager.getProfile(id)?.let { ProfileManager.deleteProfile(it.groupId, id) } else clearBuiltin(id)
        if (used) {
            DataStore.warpProfile = -1L
            DataStore.enableWarp = false
        }
    }

    /** Off the main thread. */
    fun all(): List<ProxyEntity> = SagerDatabase.proxyDao.getByTypes(listOf("wireguard", "masque")).filter { isWarp(it.outbound) }

    fun nextName(taken: Collection<String>): String = generateSequence(1) { it + 1 }.map { "WARP $it" }.first { it !in taken }

    private val WARP_TYPES = setOf("wireguard", "masque", "chain")

    /** The profiles a subscription's update must not delete: made here, not sent by the provider. */
    fun isKept(profile: ProxyEntity, kept: Set<Long> = keptIds()): Boolean = profile.id in kept && profile.type in WARP_TYPES

    fun keptIds(): Set<Long> = DataStore.warpKeptProfiles.split(',').mapNotNullTo(LinkedHashSet()) { it.toLongOrNull() }

    @Synchronized
    private fun keep(ids: List<Long>) {
        // Ids of deleted profiles leave the list here, so it never outgrows the profiles themselves.
        val alive = SagerDatabase.proxyDao.getEntities(keptIds().toList()).mapTo(LinkedHashSet()) { it.id }
        DataStore.warpKeptProfiles = (alive + ids).joinToString(",")
    }

    /** The profile's own traffic leaves through WARP: it is one, or its chain or its group's proxies hold one. Reads the database. */
    fun usesWarp(profile: ProxyEntity, group: ProxyGroup? = null): Boolean {
        val hops = when (profile.type) {
            "wireguard", "masque" -> if (isWarp(profile.outbound)) return true else emptyList()
            "chain" -> (profile.outbound as? Chain)?.list.orEmpty()
            else -> emptyList()
        } + listOfNotNull(group?.frontProxyId, group?.landingProxyId)
        val ids = hops.filter { it > 0 }
        return ids.isNotEmpty() && SagerDatabase.proxyDao.getEntities(ids).any { isWarp(it.outbound) }
    }

    /** WARP is on for every server, or a rule of [group]'s routing sends traffic to a WARP profile. Reads the database. */
    fun connectionUsesWarp(group: ProxyGroup?): Boolean {
        if (DataStore.enableWarp) return true
        val route = runCatching { if (group == null) RouteManager.current() else RouteManager.routeFor(group.id) }.getOrNull() ?: return false
        val targets = (route.usedOutboundIds() + route.default_outbound_id).filter { it > 0 }
        return targets.isNotEmpty() && SagerDatabase.proxyDao.getEntities(targets).any { usesWarp(it) }
    }

    /** Where a new WARP can go: any group in use, subscriptions included; the WARP group first. */
    fun targets(): List<ProxyGroup> = GroupRepo.all().filter { !it.archive }.sortedBy { if (it.name == GROUP && !it.isSubscription) 0 else 1 }

    /** Saves [outbound] to [groupId] (0: the WARP group); with [server] also a chain that dials the server first and leaves through WARP. */
    suspend fun save(outbound: Outbound, server: ProxyEntity?, groupId: Long = 0L): ProxyEntity {
        val group = GroupRepo.get(groupId)?.takeIf { !it.archive }
            ?: GroupRepo.all().firstOrNull { !it.isSubscription && !it.archive && it.name == GROUP }
            ?: GroupRepo.add(ProxyGroup(name = GROUP))
        val saved = ProfileManager.createProfile(group.id, outbound)
        val chain = if (server == null) null else ProfileManager.createProfile(group.id, Chain().apply {
            name = server.displayName() + " + " + outbound.name
            list = arrayListOf(server.id, saved.id)
        })
        keep(listOfNotNull(saved.id, chain?.id))
        return saved
    }
}
