package app.rawline.mobile.database.preference

import androidx.preference.PreferenceDataStore
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.ktx.PreferenceProxy
import app.rawline.mobile.outbound.json.JsonArray
import app.rawline.mobile.outbound.json.JsonInput

/**
 * The configuration store: a [PreferenceDataStore] over the `settings` table of [SagerDatabase] in the desktop's
 * encodings (SettingsRepo.cpp): booleans "true"/"false" (read back "true" or "1"), integers as decimal text, string
 * lists and string sets as compact JSON arrays, strings raw. The table is shared by both processes and read without a
 * cache; the database is resolved on first use.
 *
 * The one-argument getters return what is stored (null when the row is missing or unparsable). The two-argument
 * [PreferenceDataStore] getters fall back to [defaults] (the encoded default of a registered key) before the
 * caller's default, so a preference screen shows the effective value of a key without persisting it.
 */
@Suppress("MemberVisibilityCanBePrivate", "unused")
class SettingsStore(
    private val databaseProvider: () -> SagerDatabase,
    private val defaults: (String) -> String? = { null },
) : PreferenceDataStore() {

    private val database get() = databaseProvider()
    private val dao get() = database.settingsDao()
    private val readSnapshot = ThreadLocal<MutableMap<String, String>?>()

    /**
     * Executes [block] against a single-query snapshot of the `settings` table on the current thread so
     * bulk readers (such as config generation) perform one SQLite SELECT instead of 100+ individual lookups.
     * Any write/removal inside [block] updates the snapshot and persists immediately to SQLite.
     */
    fun <T> withReadSnapshot(block: () -> T): T {
        if (readSnapshot.get() != null) return block()
        val snapshot = dao.all().associateTo(HashMap()) { it.key to it.value }
        readSnapshot.set(snapshot)
        return try {
            block()
        } finally {
            readSnapshot.remove()
        }
    }

    private fun readRaw(key: String): String? {
        val snapshot = readSnapshot.get()
        return if (snapshot != null) snapshot[key] else dao[key]
    }

    // ------------------------------------------------------------------------------------------------ raw access

    fun contains(key: String): Boolean = readRaw(key) != null

    fun getRaw(key: String): String? = readRaw(key)

    /** Every stored row, sorted by key. */
    fun all(): Map<String, String> = dao.all().associateTo(LinkedHashMap()) { it.key to it.value }

    /** Upserts [values] in one transaction; listeners are not notified (bulk restores restart the app). */
    fun putAll(values: Map<String, String>) {
        if (values.isEmpty()) return
        database.runInTransaction {
            dao.putAll(values.map { (key, value) -> SettingEntry(key, value) })
        }
        readSnapshot.get()?.putAll(values)
    }

    fun reset() {
        dao.reset()
        readSnapshot.get()?.clear()
    }

    fun remove(key: String) {
        dao.delete(key)
        readSnapshot.get()?.remove(key)
        fireChangeListener(key)
    }

    private fun write(key: String, value: String) {
        // A screen re-persists its switches on open; an unchanged value must not read as a settings change.
        if (readRaw(key) == value) return
        dao.put(SettingEntry(key, value))
        readSnapshot.get()?.put(key, value)
        fireChangeListener(key)
    }

    // ------------------------------------------------------------------------------------------------ typed reads

    fun getBoolean(key: String): Boolean? = readRaw(key)?.let(::decodeBoolean)
    fun getFloat(key: String): Float? = readRaw(key)?.trim()?.toFloatOrNull()
    fun getInt(key: String): Int? = readRaw(key)?.let(::decodeInt)
    fun getLong(key: String): Long? = readRaw(key)?.let(::decodeLong)
    fun getString(key: String): String? = readRaw(key)
    fun getStringList(key: String): List<String>? = readRaw(key)?.let(::decodeList)
    fun getStringSet(key: String): MutableSet<String>? = getStringList(key)?.toMutableSet()

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        getBoolean(key) ?: defaults(key)?.let(::decodeBoolean) ?: defValue

    override fun getFloat(key: String, defValue: Float): Float =
        getFloat(key) ?: defaults(key)?.trim()?.toFloatOrNull() ?: defValue

    override fun getInt(key: String, defValue: Int): Int =
        getInt(key) ?: defaults(key)?.let(::decodeInt) ?: defValue

    override fun getLong(key: String, defValue: Long): Long =
        getLong(key) ?: defaults(key)?.let(::decodeLong) ?: defValue

    override fun getString(key: String, defValue: String?): String? =
        getString(key) ?: defaults(key) ?: defValue

    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        getStringSet(key) ?: defaults(key)?.let(::decodeList)?.toMutableSet() ?: defValues

    fun getStringList(key: String, defValue: List<String>): List<String> =
        getStringList(key) ?: defaults(key)?.let(::decodeList) ?: defValue

    // ------------------------------------------------------------------------------------------------ typed writes

    override fun putBoolean(key: String, value: Boolean) = write(key, encodeBoolean(value))
    override fun putFloat(key: String, value: Float) = write(key, value.toString())
    override fun putInt(key: String, value: Int) = write(key, value.toString())
    override fun putLong(key: String, value: Long) = write(key, value.toString())

    override fun putString(key: String, value: String?) = if (value == null) remove(key) else write(key, value)

    override fun putStringSet(key: String, values: MutableSet<String>?) =
        if (values == null) remove(key) else write(key, encodeList(values))

    fun putStringList(key: String, values: List<String>?) =
        if (values == null) remove(key) else write(key, encodeList(values))

    fun putBoolean(key: String, value: Boolean?) = if (value == null) remove(key) else putBoolean(key, value)
    fun putFloat(key: String, value: Float?) = if (value == null) remove(key) else putFloat(key, value)
    fun putInt(key: String, value: Int?) = if (value == null) remove(key) else putInt(key, value)
    fun putLong(key: String, value: Long?) = if (value == null) remove(key) else putLong(key, value)

    /** The JSON-array delegate next to the PreferenceDataStore ones of ktx/Preferences.kt. */
    fun stringList(
        name: String,
        defaultValue: () -> List<String> = { emptyList() },
    ) = PreferenceProxy(name, defaultValue, ::getStringList, ::putStringList)

    // ------------------------------------------------------------------------------------------------ listeners

    private val listeners = HashSet<OnPreferenceDataStoreChangeListener>()

    private fun fireChangeListener(key: String) {
        val listeners = synchronized(listeners) {
            listeners.toList()
        }
        listeners.forEach { it.onPreferenceDataStoreChanged(this, key) }
    }

    fun registerChangeListener(listener: OnPreferenceDataStoreChangeListener) {
        synchronized(listeners) {
            listeners.add(listener)
        }
    }

    fun unregisterChangeListener(listener: OnPreferenceDataStoreChangeListener) {
        synchronized(listeners) {
            listeners.remove(listener)
        }
    }

    companion object {
        @JvmStatic
        fun encodeBoolean(value: Boolean): String = if (value) "true" else "false"

        /** SettingsRepo.cpp:312-313. */
        @JvmStatic
        fun decodeBoolean(raw: String): Boolean = raw == "true" || raw == "1"

        @JvmStatic
        fun decodeInt(raw: String): Int? = raw.trim().toIntOrNull()

        @JvmStatic
        fun decodeLong(raw: String): Long? = raw.trim().toLongOrNull()

        /** QJsonDocument(QJsonArray::fromStringList(list)).toJson(Compact): blanks are kept. */
        @JvmStatic
        fun encodeList(values: Collection<String>): String {
            val array = JsonArray()
            for (value in values) array.add(value)
            return array.toCompact()
        }

        /** Null when [raw] is not a JSON array, the case in which the desktop keeps the default. */
        @JvmStatic
        fun decodeList(raw: String): List<String>? = (JsonInput.parseValue(raw) as? JsonArray)?.strings()
    }
}
