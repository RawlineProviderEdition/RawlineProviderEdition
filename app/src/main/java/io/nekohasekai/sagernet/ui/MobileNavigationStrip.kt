package app.rawline.mobile.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.min

/**
 * The window's own background under the system's Back, Home and Recents buttons. Lists run to the edge of the screen,
 * and without it their rows showed through between the buttons. Gesture navigation has no buttons and stays clear.
 */
@SuppressLint("ViewConstructor")
class MobileNavigationStrip private constructor(context: Context) : View(context) {
    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isSaveEnabled = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ViewCompat.requestApplyInsets(this)
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        invalidate()
        return insets
    }

    override fun onDraw(canvas: Canvas) {
        val insets = ViewCompat.getRootWindowInsets(this) ?: return
        val bars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
        // Zero for the gesture handle: only a bar with buttons takes taps.
        val buttons = insets.getInsets(WindowInsetsCompat.Type.tappableElement())
        cover(canvas, 0, height - min(bars.bottom, buttons.bottom), width, height)
        cover(canvas, 0, 0, min(bars.left, buttons.left), height)
        cover(canvas, width - min(bars.right, buttons.right), 0, width, height)
    }

    private fun cover(canvas: Canvas, left: Int, top: Int, right: Int, bottom: Int) {
        if (right <= left || bottom <= top) return
        canvas.save()
        canvas.clipRect(left, top, right, bottom)
        canvas.drawColor(MobilePalette.background)
        // Drawn over the whole window, so the strip continues the picture behind the screen without a seam.
        rootView.background?.draw(canvas)
        canvas.restore()
    }

    companion object {
        fun attach(window: Window) {
            (window.decorView as ViewGroup).addView(MobileNavigationStrip(window.context),
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }
}
