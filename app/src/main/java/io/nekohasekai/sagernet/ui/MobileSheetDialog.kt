package app.rawline.mobile.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.View
import android.graphics.Rect
import com.google.android.material.bottomsheet.BottomSheetDialog

class MobileSheetDialog(context: Context) : BottomSheetDialog(context) {
    // The sheets drag from anywhere; their lists scroll through nested scrolling.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        window?.decorView?.let { MobileFeedback.onTouchDown(it, event) }
        return super.dispatchTouchEvent(event)
    }

    override fun dismiss() {
        closedAt = android.os.SystemClock.uptimeMillis()
        super.dismiss()
    }

    private fun scrollWithSheet(view: View) {
        if (view is android.widget.ScrollView || view is androidx.core.widget.NestedScrollView) {
            view.isNestedScrollingEnabled = true
            MobilePalette.showScrollIndicator(view)
        }
        if (view is android.view.ViewGroup) for (index in 0 until view.childCount) scrollWithSheet(view.getChildAt(index))
    }

    override fun onStart() {
        super.onStart()
        window?.let { MobileScreenMotion.fullFrameRate(it);MobileFocusRing.attach(it) }
        run {
            // Open or closed, nothing in between: a half-open sheet is what felt like it stopped short.
            behavior.skipCollapsed = true
            behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
            findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { scrollWithSheet(it) }
        }
        findViewById<android.view.View>(com.google.android.material.R.id.design_bottom_sheet)?.apply {
            background=GradientDrawable().apply {
                setColor(MobilePalette.frosted);cornerRadius=MobilePalette.cardDp*resources.displayMetrics.density
            }
            clipToOutline=true
            run {
                // Rounded on top only: the lower edge lies below the screen, with no line along it.
                val radius=MobilePalette.cardDp*resources.displayMetrics.density
                val frost=android.graphics.drawable.InsetDrawable(GradientDrawable().apply {
                    setColor(MobilePalette.frosted);cornerRadius=radius;setStroke(1,MobilePalette.outline)
                },0,0,0,-radius.toInt())
                // The behaviour puts its own grey, square-cornered shape back on every layout.
                addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                    if (view.background !== frost) { view.background=frost;view.backgroundTintList=null }
                }
            }
        }
        window?.let { window ->
            window.setDimAmount(MobilePalette.windowDim)
            // Under the sheet: the theme's coloured bar would show as a stripe along the bottom.
            // Android 7 has only white buttons: on a light sheet they need a dark bar.
            window.navigationBarColor=when {
                android.os.Build.VERSION.SDK_INT < 26 && MobilePalette.light -> android.graphics.Color.BLACK
                MobileStyle.pastel -> MobilePalette.frosted
                else -> MobilePalette.background
            }
            androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars=MobilePalette.light
            if (android.os.Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced=false
        }
        if (android.os.Build.VERSION.SDK_INT >= 31) window?.let { window ->
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            window.attributes = window.attributes.apply { blurBehindRadius = (MobilePalette.BLUR_DP * context.resources.displayMetrics.density).toInt() }
        }
        window?.setWindowAnimations(app.rawline.mobile.R.style.MobileSheetSoft)
    }

    companion object {
        /** When a sheet last closed: the tap that closes one must not also reach what lies under it. */
        var closedAt = 0L
            private set
    }
}
