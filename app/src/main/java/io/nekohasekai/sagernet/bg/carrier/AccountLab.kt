package app.rawline.mobile.bg.carrier

import app.rawline.mobile.database.DataStore
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.json.jsonObjectOf
import org.json.JSONObject

/**
 * The account lab: several VK and MAX accounts, bound as MRTT 1.3 binds them on the phone. Relay profiles get TURN
 * from an account's own calls (turn_account), as the desktop's RelayTurnAccount gives it; the choice of account is
 * kept per server address and port, so a subscription update keeps it.
 */
object AccountLab {
    const val SLOTS = 9
    /** A profile switched back to its VK hashes. */
    const val HASHES = "hashes"
    private const val SELECTION = "vkAccountSelection"
    private const val HASH_ACCOUNT = "vkHashAccount"

    fun vkSlots() = (1..SLOTS).map { if (it == 1) "account" else "account-$it" }
    fun maxSlots() = (1..SLOTS).map { if (it == 1) "max" else "max-$it" }

    private val stores = HashMap<String, VkAccountStore>()
    @Synchronized fun vk(slot: String): VkAccountStore {
        require(slot in vkSlots())
        return if (slot == "account") VkRelayAccount else stores.getOrPut(slot) { VkAccountStore(slot) }
    }

    class Entry(val id: String, val provider: String, val name: String)

    internal fun checkVkIdentity(slot: String, id: String, linked: Map<String,String>): String? {
        val current = linked[slot].orEmpty()
        if (current.isNotBlank() && current != id) return "Войдите в прежний аккаунт VK ID $current"
        if (current != id && id in linked.values) return "VK ID $id уже добавлен. Выберите его для повторного входа."
        return null
    }

    fun linkedVk() = vkSlots().filter { vk(it).linked() }
    fun linkedMax() = maxSlots().filter { MaxAccount.current(it) != null }

    /** Every bound account in slot order, VK first. */
    fun accounts(): List<Entry> = linkedVk().map { Entry(it, "vk", vk(it).displayName()) } +
        linkedMax().map { Entry(it, "max", "MAX: группа " + MaxAccount.current(it)?.group.orEmpty()) }

    /** The next free slot of [provider], null when all nine are taken. */
    fun freeSlot(provider: String): String? =
        if (provider == "max") maxSlots().firstOrNull { MaxAccount.current(it) == null } else vkSlots().firstOrNull { !vk(it).linked() }

    /** The VK account that creates call hashes (the "#" generator and the hash mode); the first bound one by default. */
    fun hashAccount(): VkAccountStore {
        // Unit tests run without the app and its settings: the first bound account.
        val chosen = if (app.rawline.mobile.SagerNet.hasApplication) DataStore.configurationStore.getString(HASH_ACCOUNT, "").orEmpty() else ""
        val linked = linkedVk()
        return vk(if (chosen in linked) chosen else linked.firstOrNull() ?: "account")
    }
    fun setHashAccount(slot: String) { DataStore.configurationStore.putString(HASH_ACCOUNT, slot) }

    fun profileKey(type: String, server: String, port: Int, password: String = ""): String {
        val endpoint = "$type|$server:$port"
        if (password.isEmpty() || type !in listOf("mrtt", "qwdtt", "wdttplus", "csqtt")) return endpoint
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("$endpoint\u0000$password".toByteArray())
        return endpoint + "|" + digest.joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    /** The profile's account: empty for the first bound one, a slot, or [HASHES]. */
    fun profileAccount(type: String, server: String, port: Int, password: String = "", fallback: String = ""): String = if (!app.rawline.mobile.SagerNet.hasApplication) "" else runCatching {
        val all = JSONObject(DataStore.configurationStore.getString(SELECTION, "{}").orEmpty().ifEmpty { "{}" })
        all.optString(profileKey(type, server, port, password), all.optString(profileKey(type, server, port), fallback))
    }.getOrDefault("")

    /** Only the choice made for this very profile (server, port and password); empty when there is none. */
    fun profileChoice(type: String, server: String, port: Int, password: String): String = if (!app.rawline.mobile.SagerNet.hasApplication || password.isEmpty()) "" else runCatching {
        JSONObject(DataStore.configurationStore.getString(SELECTION, "{}").orEmpty().ifEmpty { "{}" }).optString(profileKey(type, server, port, password))
    }.getOrDefault("")

    /** Drops the server-wide choice, so profiles of that server follow their own setting again. */
    @Synchronized fun clearProfileAccount(type: String, server: String, port: Int) {
        val all = runCatching { JSONObject(DataStore.configurationStore.getString(SELECTION, "{}").orEmpty().ifEmpty { "{}" }) }.getOrElse { JSONObject() }
        if (all.remove(profileKey(type, server, port)) != null) DataStore.configurationStore.putString(SELECTION, all.toString())
    }

    @Synchronized fun setProfileAccount(type: String, server: String, port: Int, slot: String, password: String = "") {
        val all = runCatching { JSONObject(DataStore.configurationStore.getString(SELECTION, "{}").orEmpty().ifEmpty { "{}" }) }.getOrElse { JSONObject() }
        // An explicit default must override a previous endpoint-wide choice.
        all.put(profileKey(type, server, port, password), slot)
        DataStore.configurationStore.putString(SELECTION, all.toString())
    }

    private fun unlinkedError(provider: String) = "Аккаунт ${provider.uppercase()}, через который работал профиль, отвязан. " +
        "Привяжите его снова в лаборатории аккаунтов или выберите в профиле другой источник TURN"

    private fun signedOutError(provider: String) = "Вход в аккаунт ${provider.uppercase()} больше не действует. " +
        "Войдите заново в лаборатории аккаунтов или выберите в профиле другой источник TURN"

    /** An account is stored but its session cannot be used: its profiles get an error, not another service. */
    fun signedOut(provider: String): Boolean = if (provider == "max") linkedMax().isEmpty() && maxSlots().any(MaxAccount::stored)
        else linkedVk().isEmpty() && vkSlots().any { vk(it).stored() }

    /**
     * The provider's last account is being unlinked: the keys of the profiles that ran on "the first one". They keep
     * asking for it ([keep]) instead of moving to VK Teams, which is for profiles that never had an account.
     */
    internal fun profilesOnFirst(provider: String, outbounds: Sequence<app.rawline.mobile.outbound.Outbound>, chosen: (String, String, Int, String, String) -> String): List<String> =
        onFirst(provider, outbounds.filter { own(it).isEmpty() }, chosen).map { it.second }.distinct().toList()

    /** Each profile that runs on the provider's first account, with the key of its server's choice. */
    internal fun onFirst(provider: String, outbounds: Sequence<app.rawline.mobile.outbound.Outbound>,
                         chosen: (String, String, Int, String, String) -> String): Sequence<Pair<app.rawline.mobile.outbound.Outbound, String>> {
        val family = if (provider == "max") "max" else "account"
        return outbounds.mapNotNull { outbound ->
            val type = outbound.type
            val password: String
            val fallback: String
            when (outbound) {
                is app.rawline.mobile.outbound.types.Mrtt -> {
                    if (outbound.provider != provider || (outbound.useServer && outbound.hasServerBinding())) return@mapNotNull null
                    password = outbound.password; fallback = ""
                }
                is app.rawline.mobile.outbound.types.Freeturn -> {
                    if (outbound.provider == "direct") return@mapNotNull null
                    password = ""; fallback = defaultSource(outbound)
                }
                is app.rawline.mobile.outbound.types.Qwdtt -> {
                    if (outbound is app.rawline.mobile.outbound.types.Csqtt && CarrierPlan.ownsCsqttAccess(outbound)) return@mapNotNull null
                    password = outbound.password; fallback = defaultSource(outbound)
                }
                else -> return@mapNotNull null
            }
            val choice = ownOr(own(outbound)) { chosen(type, outbound.server, outbound.serverPort, password, fallback) }
            val followsFirst = if (outbound is app.rawline.mobile.outbound.types.Mrtt) !choice.startsWith(family)
                else if (provider == "max") choice == ANY_MAX else choice.isEmpty() || choice == HASHES
            if (followsFirst) outbound to profileKey(type, outbound.server, outbound.serverPort, password) else null
        }
    }

    internal fun profilesOnFirst(provider: String): List<String> = profilesOnFirst(provider,
        app.rawline.mobile.database.SagerDatabase.proxyDao.getAll().asSequence().map { it.outbound }, ::profileAccount)

    /** The profiles among them that keep their source in themselves. */
    internal fun ownersOnFirst(provider: String): List<Long> = app.rawline.mobile.database.SagerDatabase.proxyDao.getAll().filter {
        val outbound = it.outbound
        own(outbound).isNotEmpty() && onFirst(provider, sequenceOf(outbound), ::profileAccount).any()
    }.map { it.id }

    /** As [keep], in the profiles themselves. */
    internal fun keepOwn(ids: List<Long>, provider: String) {
        val slot = if (provider == "max") "max" else "account"
        for (id in ids) {
            val profile = app.rawline.mobile.database.SagerDatabase.proxyDao.getById(id) ?: continue
            val outbound = profile.outbound
            when (outbound) {
                is app.rawline.mobile.outbound.types.Freeturn -> outbound.turnSource = slot
                is app.rawline.mobile.outbound.types.Qwdtt -> outbound.turnSource = slot
                else -> continue
            }
            profile.putOutbound(outbound)
            app.rawline.mobile.database.SagerDatabase.proxyDao.updateOutbound(profile.id, profile.type, profile.name, profile.outboundJson)
        }
    }

    /** The source of [outbound] named as VK Teams; MRTT names its service in a field of its own. */
    internal fun nameTeams(outbound: app.rawline.mobile.outbound.Outbound) {
        when (outbound) {
            is app.rawline.mobile.outbound.types.Mrtt -> outbound.provider = TEAMS
            is app.rawline.mobile.outbound.types.Freeturn -> outbound.turnSource = TEAMS
            is app.rawline.mobile.outbound.types.Qwdtt -> outbound.turnSource = TEAMS
        }
    }

    /**
     * An account of [provider] is about to be stored. Binding changes no profile's TURN source: those that worked through
     * VK Teams for want of an account stay there, and the account is chosen in the profile. Reads the database.
     */
    fun beforeBinding(provider: String) {
        if (if (provider == "max") maxSlots().any(MaxAccount::stored) else vkSlots().any { vk(it).stored() }) return
        val dao = app.rawline.mobile.database.SagerDatabase.proxyDao
        val groups = mutableSetOf<Long>()
        for (profile in dao.getAll()) {
            val outbound = profile.outbound
            if (onFirst(provider, sequenceOf(outbound), ::profileAccount).none()) continue
            nameTeams(outbound)
            profile.putOutbound(outbound)
            dao.updateOutbound(profile.id, profile.type, profile.name, profile.outboundJson)
            groups.add(profile.groupId)
        }
        if (groups.isNotEmpty()) app.rawline.mobile.ktx.runOnDefaultDispatcher { groups.forEach { app.rawline.mobile.database.GroupRepo.postReload(it) } }
    }

    @Synchronized internal fun keep(keys: List<String>, provider: String) {
        if (keys.isEmpty()) return
        val all = runCatching { JSONObject(DataStore.configurationStore.getString(SELECTION, "{}").orEmpty().ifEmpty { "{}" }) }.getOrElse { JSONObject() }
        // The slot a new sign-in takes first: binding the account again makes them work.
        for (key in keys) all.put(key, if (provider == "max") "max" else "account")
        DataStore.configurationStore.putString(SELECTION, all.toString())
    }

    /** Reads the database: not on the main thread. */
    fun unlinkMax(slot: String) {
        val last = linkedMax().none { it != slot }
        val keys = if (last) profilesOnFirst("max") else emptyList()
        val owners = if (last) ownersOnFirst("max") else emptyList()
        MaxAccount.clear(slot)
        keep(keys, "max")
        keepOwn(owners, "max")
    }

    // Legacy hash selections fall back to the first linked account.
    internal fun chooseSlot(type: String, chosen: String, linked: List<String>, provider: String): String? {
        val family = if (provider == "max") "max" else "account"
        // An account of the other service (MRTT switched from VK to MAX) counts as none chosen.
        val wanted = chosen.takeIf { it.startsWith(family) }.orEmpty()
        if (wanted.isEmpty()) return linked.firstOrNull()
            ?: error("Привяжите аккаунт ${provider.uppercase()} в лаборатории аккаунтов для ${type.uppercase()}")
        check(wanted in linked) { unlinkedError(provider) }
        return wanted
    }

    /** VK Teams guest calls instead of an account. */
    const val TEAMS = "teams"
    /** The first bound MAX account, whichever it is: the counterpart of an empty choice for VK. */
    const val ANY_MAX = "any-max"

    /** A profile's own explicit choice of the first bound account. */
    const val FIRST = "first"
    /** The source kept in the profile itself (turn_source): [FIRST], [TEAMS], [ANY_MAX] or a slot; empty while none was chosen in it. */
    fun own(outbound: app.rawline.mobile.outbound.Outbound): String = when (outbound) {
        is app.rawline.mobile.outbound.types.Freeturn -> outbound.turnSource
        is app.rawline.mobile.outbound.types.Qwdtt -> outbound.turnSource
        else -> ""
    }
    /** [own] as [profileAccount] gives a choice, else the older one [stored] for the server. */
    fun ownOr(own: String, stored: () -> String): String = if (own.isEmpty()) stored() else if (own == FIRST) "" else own
    /** What the profile works through: its own source, else the choice stored for its server, else its defaults. */
    fun choice(outbound: app.rawline.mobile.outbound.Outbound): String = ownOr(own(outbound)) {
        val password = (outbound as? app.rawline.mobile.outbound.types.Qwdtt)?.password.orEmpty()
        profileAccount(outbound.type, outbound.server, outbound.serverPort, password, if (outbound is app.rawline.mobile.outbound.types.Mrtt) "" else defaultSource(outbound))
    }

    /** What a profile with no choice of its own follows. */
    fun defaultSource(outbound: app.rawline.mobile.outbound.Outbound): String {
        val (teams, max) = when (outbound) {
            is app.rawline.mobile.outbound.types.Freeturn -> outbound.preferTeams to outbound.preferMax
            is app.rawline.mobile.outbound.types.Qwdtt -> outbound.preferTeams to outbound.preferMax
            else -> false to false
        }
        return if (teams) TEAMS else if (max) ANY_MAX else ""
    }

    /**
     * Where a profile takes its TURN: the account it chose, whatever its service; none chosen is the first VK account
     * (the first MAX one for [ANY_MAX]), and guest VK Teams calls when there is none. A chosen account that was unbound is an error, never another service.
     */
    internal fun sourceSlot(chosen: String, vk: List<String>, max: List<String>, vkSignedOut: Boolean = false, maxSignedOut: Boolean = false): String = when {
        chosen == TEAMS -> TEAMS
        chosen == ANY_MAX -> max.firstOrNull() ?: if (maxSignedOut) error(signedOutError("max")) else TEAMS
        chosen.startsWith("account") || chosen.startsWith("max") -> {
            check(chosen in vk || chosen in max) { unlinkedError(if (chosen.startsWith("max")) "max" else "vk") }
            chosen
        }
        else -> vk.firstOrNull() ?: if (vkSignedOut) error(signedOutError("vk")) else TEAMS
    }

    /** The turn_account of a launch config, or null when the profile works by its hashes. */
    fun turnAccount(type: String, server: String, port: Int, provider: String = "vk", interactive: Boolean = true, password: String = "", own: String = ""): JsonObject? {
        val slot = chooseSlot(type, ownOr(own) { profileAccount(type, server, port, password) }, if (provider == "max") linkedMax() else linkedVk(), provider) ?: return null
        return slotTurnAccount(slot, interactive)
    }

    /** The turn_account of one lab slot. */
    fun slotTurnAccount(slot: String, interactive: Boolean = true): JsonObject {
        if (slot in maxSlots()) {
            val (binding,renewal) = MaxAccount.forUse(slot) ?: error("Аккаунт MAX не привязан")
            check(binding.device.isNotEmpty()) { "Привяжите аккаунт MAX заново в лаборатории аккаунтов: нужна сессия нового входа" }
            return maxTurnAccount(binding).also { it["renewal"] = jsonObjectOf("path" to renewal.absolutePath, "key" to binding.renewKey) }
        }
        val account = vk(slot)
        check(account.linked()) { "Аккаунт VK не привязан" }
        return jsonObjectOf("provider" to "vk", "token" to account.tokenForCalls(interactive), "device_id" to account.deviceId())
    }

    internal fun maxTurnAccount(binding: MaxAccount.Binding): JsonObject = jsonObjectOf("provider" to "max", "token" to binding.token,
        "device_id" to binding.device, "group_id" to binding.group).also { account ->
        JsonInput.parseObjectOrNull(binding.userAgent)?.takeIf { !it.isEmpty() }?.let { account["user_agent"] = it }
    }
}
