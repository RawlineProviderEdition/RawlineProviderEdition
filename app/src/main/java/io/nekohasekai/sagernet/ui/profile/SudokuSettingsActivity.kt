package app.rawline.mobile.ui.profile

import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import app.rawline.mobile.R
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.outbound.common.Tls
import app.rawline.mobile.outbound.json.JsonWriter
import app.rawline.mobile.outbound.types.SUDOKU_DEFAULT_CONNECTIONS
import app.rawline.mobile.outbound.types.SUDOKU_MAX_CONNECTIONS
import app.rawline.mobile.outbound.types.SUDOKU_UDP_FORCE
import app.rawline.mobile.outbound.types.Sudoku
import app.rawline.mobile.outbound.types.SudokuChecks
import app.rawline.mobile.ui.ValidationForm
import app.rawline.mobile.validation.Validation

/** Sudoku v2; TLS exists only with the HTTP mask. */
class SudokuSettingsActivity : BindingSettingsActivity<Sudoku>() {

    override fun createEntity() = Sudoku()
    override val preferencesResource = R.xml.sudoku_preferences

    init {
        pbm.text("name")
        pbm.text("server")
        pbm.int("serverPort")
        pbm.text("private_key")
        pbm.text("server_public_key")
        pbm.text("udp_mode")
        pbm.bool("http_mask")
        pbm.text("http_mask_host")
        pbm.int("connections")
        pbm.text("table_type")
        TlsBlock.bind(pbm)
    }

    override fun Sudoku.writeUnboundToCache() {
        DataStore.profileCacheStore.putString(KEY_PADDING_RATE, JsonWriter.formatDouble(padding_rate))
    }

    override fun Sudoku.readUnboundFromCache() {
        padding_rate = SudokuChecks.paddingRateValue(DataStore.profileCacheStore.getString(KEY_PADDING_RATE).orEmpty())
        if (DataStore.profileCacheStore.getString("connections").isNullOrBlank()) connections = SUDOKU_DEFAULT_CONNECTIONS
        // Not saved without the mask either; what its hidden rows hold must not stop a save.
        if (!http_mask) tls = Tls()
    }

    override fun issueKey(field: String): String? = if (field == "http_mask.host") "http_mask_host" else null

    override fun PreferenceFragmentCompat.onPreferencesCreated() {
        portInput("serverPort")
        numberInput("connections")
        passwordSummary("private_key")
        TlsBlock.setup(this, mustTls = false)
        val tlsOn = { DataStore.profileCacheStore.getBoolean("tls.enabled", false) }
        onSwitch("http_mask") { mask ->
            setVisible(mask, "http_mask_host")
            findPreference<PreferenceCategory>("tlsCategory")?.isVisible = mask
            setVisible(mask && tlsOn(), "tlsCamouflageCategory", "tlsEchCategory")
        }
        onMenu("udp_mode") { TlsBlock.setQuic(this, it == SUDOKU_UDP_FORCE) }
    }

    override fun ValidationForm.bindValidation() {
        bind("connections", Validation.Rules.int(1, SUDOKU_MAX_CONNECTIONS.toLong()))
        bind(KEY_PADDING_RATE, SudokuChecks::paddingRate)
    }

    private companion object {
        const val KEY_PADDING_RATE = "padding_rate"
    }

}
