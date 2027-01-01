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

    // Legacy hash selections fall back to the first linked account.
    internal fun chooseSlot(type: String, chosen: String, linked: List<String>, provider: String): String? {
        val family = if (provider == "max") "max" else "account"
        // An account of the other service (MRTT switched from VK to MAX) counts as none chosen.
        val wanted = chosen.takeIf { it.startsWith(family) }.orEmpty()
        if (wanted.isEmpty()) return linked.firstOrNull()
            ?: error("Привяжите аккаунт ${provider.uppercase()} в лаборатории аккаунтов для ${type.uppercase()}")
        check(wanted in linked) { "Аккаунт ${provider.uppercase()} профиля отвязан. Выберите другой аккаунт в профиле" }
        return wanted
    }

    /** VK Teams guest calls instead of an account. */
    const val TEAMS = "teams"

    /**
     * Where a profile takes its TURN: the account it chose, whatever its service; none chosen is the first VK account,
     * and guest VK Teams calls when there is none. A chosen account that was unbound is an error, never another service.
     */
    internal fun sourceSlot(chosen: String, vk: List<String>, max: List<String>): String = when {
        chosen == TEAMS -> TEAMS
        chosen.startsWith("account") || chosen.startsWith("max") -> {
            check(chosen in vk || chosen in max) { "Аккаунт профиля отвязан. Выберите другой аккаунт в профиле" }
            chosen
        }
        else -> vk.firstOrNull() ?: TEAMS
    }

    /** The turn_account of a launch config, or null when the profile works by its hashes. */
    fun turnAccount(type: String, server: String, port: Int, provider: String = "vk", interactive: Boolean = true, password: String = ""): JsonObject? {
        val slot = chooseSlot(type, profileAccount(type, server, port, password), if (provider == "max") linkedMax() else linkedVk(), provider) ?: return null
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
