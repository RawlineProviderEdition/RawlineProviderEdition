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

    fun profileKey(type: String, server: String, port: Int) = "$type|$server:$port"

    /** The profile's account: empty for the first bound one, a slot, or [HASHES]. */
    fun profileAccount(type: String, server: String, port: Int): String = if (!app.rawline.mobile.SagerNet.hasApplication) "" else runCatching {
        JSONObject(DataStore.configurationStore.getString(SELECTION, "{}").orEmpty().ifEmpty { "{}" }).optString(profileKey(type, server, port))
    }.getOrDefault("")

    @Synchronized fun setProfileAccount(type: String, server: String, port: Int, slot: String) {
        val all = runCatching { JSONObject(DataStore.configurationStore.getString(SELECTION, "{}").orEmpty().ifEmpty { "{}" }) }.getOrElse { JSONObject() }
        if (slot.isEmpty()) all.remove(profileKey(type, server, port)) else all.put(profileKey(type, server, port), slot)
        DataStore.configurationStore.putString(SELECTION, all.toString())
    }

    /**
     * RelayTurnAccount of the desktop: [HASHES] gives null (the profile's hashes), none chosen the first bound account
     * of [provider]. A chosen account that was unbound is an error, and so is MRTT without any account.
     */
    internal fun chooseSlot(type: String, chosen: String, linked: List<String>, provider: String): String? {
        if (chosen == HASHES) return null
        val family = if (provider == "max") "max" else "account"
        // An account of the other service (MRTT switched from VK to MAX) counts as none chosen.
        val wanted = chosen.takeIf { it.startsWith(family) }.orEmpty()
        if (wanted.isEmpty()) return linked.firstOrNull()
            ?: if (type == "mrtt") error("Привяжите аккаунт ${provider.uppercase()} в лаборатории аккаунтов: профиль MRTT работает через него") else null
        check(wanted in linked) { "Аккаунт ${provider.uppercase()} профиля отвязан. Выберите другой аккаунт в профиле" }
        return wanted
    }

    /** The turn_account of a launch config, or null when the profile works by its hashes. */
    fun turnAccount(type: String, server: String, port: Int, provider: String = "vk", interactive: Boolean = true): JsonObject? {
        val slot = chooseSlot(type, profileAccount(type, server, port), if (provider == "max") linkedMax() else linkedVk(), provider) ?: return null
        return slotTurnAccount(slot, interactive)
    }

    /** The turn_account of one lab slot. */
    fun slotTurnAccount(slot: String, interactive: Boolean = true): JsonObject {
        if (slot in maxSlots()) {
            val binding = MaxAccount.current(slot) ?: error("Аккаунт MAX не привязан")
            check(binding.device.isNotEmpty()) { "Привяжите аккаунт MAX заново в лаборатории аккаунтов: нужна сессия нового входа" }
            return maxTurnAccount(binding)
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
