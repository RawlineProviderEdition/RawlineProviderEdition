package app.rawline.mobile.ui

import android.os.Bundle
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import app.rawline.mobile.outbound.RelayImportDefaults
import moe.matsuri.nb4a.ui.SimpleMenuPreference

/** One relay protocol's import defaults (RelayImportDefaults), a screen of its own like the desktop's window. */
class RelayImportDefaultsFragment : PreferenceFragmentCompat() {
    private val kind get() = arguments?.getString("kind").orEmpty()

    override fun onCreateAnimator(transit: Int, enter: Boolean, nextAnim: Int): android.animation.Animator? =
        MobileScreenMotion.create(this, nextAnim)

    override fun onCreatePreferences(state: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
        build()
    }

    override fun onViewCreated(view: android.view.View, state: Bundle?) {
        super.onViewCreated(view, state); MobileSettingsStyle.apply(this, view)
    }

    private fun key(field: RelayImportDefaults.Field) = "relay_default_${kind}_${field.key}"

    private fun build() {
        val protocol = RelayImportDefaults.find(kind) ?: return
        val group = PreferenceCategory(requireContext()).apply {
            title = "Параметры импорта — " + protocol.title
            summary = "Новые и импортированные профили получают эти параметры, если ссылка их не задаёт. " +
                "Уже добавленные профили и выбор в самом профиле не меняются."
        }
        preferenceScreen.addPreference(group)
        for (field in protocol.fields) group.addPreference(SimpleMenuPreference(requireContext()).apply {
            title = field.title; key = key(field); isPersistent = false
            entries = field.options.map { if (it.value == field.builtin) it.label + " (по умолчанию)" else it.label }.toTypedArray()
            entryValues = field.options.indices.map(Int::toString).toTypedArray()
            value = indexOf(field, RelayImportDefaults.value(kind, field.key))
            summaryProvider = Preference.SummaryProvider<ListPreference> { preference ->
                if (field.hint.isEmpty()) preference.entry else "${preference.entry}\n${field.hint}"
            }
            setOnPreferenceChangeListener { _, new ->
                val option = field.options.getOrNull(new.toString().toIntOrNull() ?: -1) ?: return@setOnPreferenceChangeListener false
                save(protocol, mapOf(field.key to option.value)); true
            }
        })
        group.addPreference(Preference(requireContext()).apply {
            title = "Сбросить"; summary = "Вернуть стандартные параметры"; isPersistent = false
            setOnPreferenceClickListener {
                save(protocol, protocol.fields.associate { it.key to it.builtin })
                // The menus show the reset values in place: the screen is not rebuilt.
                for (field in protocol.fields) findPreference<SimpleMenuPreference>(key(field))?.value = indexOf(field, field.builtin)
                true
            }
        })
    }

    private fun indexOf(field: RelayImportDefaults.Field, value: Any?) =
        field.options.indexOfFirst { it.value == value }.coerceAtLeast(0).toString()

    /** The protocol's whole set with [changes] over its current values, stored at once. */
    private fun save(protocol: RelayImportDefaults.Protocol, changes: Map<String, Any>) {
        val values = protocol.fields.associate { it.key to (changes[it.key] ?: RelayImportDefaults.value(kind, it.key) ?: it.builtin) }
        RelayImportDefaults.store(kind, values)
    }
}
