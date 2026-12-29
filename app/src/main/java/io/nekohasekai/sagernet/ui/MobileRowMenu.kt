package app.rawline.mobile.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import app.rawline.mobile.R

/** A popup menu whose long rows wrap: PopupMenu cuts them at half the screen. */
class MobileRowMenu(private val context: Context) {
    private val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var window: PopupWindow? = null
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()

    /** Without [click] the row is a heading. */
    fun row(title: String, enabled: Boolean = true, click: (() -> Unit)? = null) {
        rows.addView(TextView(context).apply {
            text = title
            textSize = if (click == null) 13f else 15f
            setTextColor(if (click == null || !enabled) MobilePalette.muted else MobilePalette.text)
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(if (click == null) 36 else 46)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            if (click != null && enabled) {
                isClickable = true
                isFocusable = true
                MobileFeedback.apply(this)
                setOnClickListener { window?.dismiss(); click() }
            }
        }, LinearLayout.LayoutParams(-1, -2))
    }

    fun divider() {
        rows.addView(View(context).apply { setBackgroundColor(MobilePalette.outline) },
            LinearLayout.LayoutParams(-1, maxOf(1, dp(1) / 2)).apply { setMargins(dp(16), dp(4), dp(16), dp(4)) })
    }

    fun show(anchor: View) {
        val scroll = ScrollView(MobilePalette.scrollContext(context)).apply {
            MobilePalette.showScrollIndicator(this)
            addView(rows)
        }
        val metrics = context.resources.displayMetrics
        val content = MobilePalette.insetPopupScroller(scroll)
        val popup = PopupWindow(content, minOf(metrics.widthPixels - dp(32), dp(320)),
            ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(androidx.core.content.ContextCompat.getDrawable(context, R.drawable.bg_popup_menu))
            animationStyle = R.style.PopupMenuAnimation
            elevation = dp(8).toFloat()
        }
        val frame = android.graphics.Rect().also { anchor.getWindowVisibleDisplayFrame(it) }
        val place = IntArray(2).also { anchor.getLocationOnScreen(it) }
        content.measure(View.MeasureSpec.makeMeasureSpec(popup.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((frame.height() - dp(32)).coerceAtLeast(1), View.MeasureSpec.AT_MOST))
        popup.height = content.measuredHeight
        // Below the row, or as far up as the screen's lower edge asks for.
        val top = minOf(place[1] + anchor.height, frame.bottom - dp(16) - popup.height).coerceAtLeast(frame.top + dp(16))
        window = popup
        popup.showAtLocation(anchor, Gravity.TOP or Gravity.START, place[0] + dp(16), top)
    }
}
