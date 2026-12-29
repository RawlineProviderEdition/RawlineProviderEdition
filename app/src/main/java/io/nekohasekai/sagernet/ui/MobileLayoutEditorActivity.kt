package app.rawline.mobile.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.transition.ChangeBounds
import android.transition.TransitionManager
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.SwitchCompat
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.rawline.mobile.Key
import app.rawline.mobile.R
import app.rawline.mobile.database.DataStore
import java.util.Locale

/** Where the home screen's parts stand: the same answers for the home screen and its editor. */
object MobileHomeLayout {
    private val store get() = DataStore.configurationStore
    private fun position(bottom: Boolean) = if (bottom) "bottom" else "top"

    var tilesBottom: Boolean
        get() = store.getString("qmobileNewTilesPosition") == "bottom"
        set(value) = store.putString("qmobileNewTilesPosition", position(value))
    var tilesNearList: Boolean
        get() = store.getBoolean("qmobileTilesNearList", false)
        set(value) = store.putBoolean("qmobileTilesNearList", value)
    var extendedTiles: Boolean
        get() = store.getString("qmobileNewTiles") == "on"
        set(value) = store.putString("qmobileNewTiles", if (value) "on" else "off")
    var controlBottom: Boolean
        get() = store.getString("qmobileControlPosition") == "bottom"
        set(value) = store.putString("qmobileControlPosition", position(value))
    var controlSwitches: Boolean
        get() = store.getString("qmobileHomeControl") == "switches"
        set(value) = store.putString("qmobileHomeControl", if (value) "switches" else "button")
    var chipBottom: Boolean
        get() = store.getString("qmobileChipPosition") == "bottom"
        set(value) = store.putString("qmobileChipPosition", position(value))
    var chipHidden: Boolean
        get() = store.getBoolean("qmobileChipHidden", false)
        set(value) = store.putBoolean("qmobileChipHidden", value)
    fun groupHeaderJoined(landscape: Boolean): Boolean =
        store.getBoolean("qmobileGroupHeaderJoined", !landscape)

    fun setGroupHeaderJoined(joined: Boolean) {
        store.putBoolean("qmobileGroupHeaderJoined", joined)
    }

    /** Between the connection control and the servers, rather than on the control's outer side. */
    var chipNearList: Boolean
        get() = store.getBoolean("qmobileChipNearList", false)
        set(value) = store.putBoolean("qmobileChipNearList", value)
    /** The parts ("tiles", "chip", "control") above the server list that scroll away with it (portrait); the rest stay on the screen. */
    var scrollParts: Set<String>
        get() = (store.getString("qmobileScrollParts") ?: defaultScrollParts()).split(',').filter { it.isNotEmpty() }.toSet().let { stored ->
            // Joined parts lie together right above the list: the subscription between a joined control and the list
            // scrolls too, and one above a control that stays on the screen does not.
            val joined = if (chipBottom || controlBottom) stored
            else if ("control" in stored) if (chipNearList) stored + "chip" else stored
            else if (!chipNearList) stored - "chip" else stored
            if (chipHidden) joined - "chip" else joined
        }
        set(value) = store.putString("qmobileScrollParts", value.sorted().joinToString(","))

    /** Until the user separates something, all but the header scrolls; a header between the control and the list has to go with them. */
    private fun defaultScrollParts() = if (tilesNearList && !tilesBottom && !controlBottom) "chip,control,tiles" else "chip,control"

    /** Back to one scroll for everything under the header, where the parts stand is kept. */
    fun joinAll() {
        store.remove("qmobileScrollParts")
        store.remove("qmobileGroupHeaderJoined")
    }

    /** Once, with the update that made one scroll the default; what the user separates later stays. */
    fun migrateJoined() {
        val marker = "home_parts_joined_migrated"
        if (store.getBoolean(marker, false)) return
        joinAll()
        store.putBoolean(marker, true)
    }
    /** A smaller connect button, or lower switches. */
    var compactControl: Boolean
        get() = store.getBoolean("qmobileCompactControl", false)
        set(value) = store.putBoolean("qmobileCompactControl", value)
    var compactTiles: Boolean
        get() = store.getBoolean("qmobileCompactTiles", false)
        set(value) = store.putBoolean("qmobileCompactTiles", value)
    /** A mode switch taken off the screen ("" none, or Key.MODE_VPN / Key.MODE_PROXY); its place shows the server in use. */
    var hiddenSwitch: String
        get() = store.getString("qmobileHiddenSwitch").orEmpty()
        set(value) = store.putString("qmobileHiddenSwitch", value)
    var proxySwitchFirst: Boolean
        get() = store.getBoolean("qmobileProxySwitchFirst", false)
        set(value) = store.putBoolean("qmobileProxySwitchFirst", value)

    fun modeSwitches(): List<Pair<String, Int>> {
        val modes = listOf(Key.MODE_VPN to R.string.service_mode_vpn, Key.MODE_PROXY to R.string.service_mode_proxy)
        return if (proxySwitchFirst) modes.asReversed() else modes
    }

    /** The quick tiles of the tile bar, by id; the settings tile always stays. */
    val QUICK_TILES = listOf("mode", "route", "groups", "updates")
    var hiddenTiles: Set<String>
        get() = store.getString("qmobileHiddenTiles").orEmpty().split(',').filter { it in QUICK_TILES }.toSet()
        set(value) = store.putString("qmobileHiddenTiles", QUICK_TILES.filter { it in value }.joinToString(","))
    fun tileSize() = if (compactTiles) 40 else 48
    fun orbSize(new: Boolean) = if (compactControl) 148 else if (new) 190 else 188
}
