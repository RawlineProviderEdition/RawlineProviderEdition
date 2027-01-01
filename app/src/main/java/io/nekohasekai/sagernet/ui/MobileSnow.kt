package app.rawline.mobile.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlin.math.sin

/**
 * Rawline Winter's snow, over the whole screen and out of the way of touches and TalkBack. A flake's place follows from
 * the time alone. With animations off or in battery saver the flakes stand still.
 */
class MobileSnow private constructor(context: Context) : View(context), DefaultLifecycleObserver {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private var falling = false
    private var seconds = 0f
    private var last = 0L
    private val tick = object : Runnable {
        override fun run() {
            if (!falling) return
            val now = SystemClock.uptimeMillis()
            seconds += (now - last).coerceIn(0, 100) / 1000f
            last = now
            invalidate()
            postOnAnimationDelayed(this, FRAME_MS)
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        isFocusable = false
    }

    override fun onStart(owner: LifecycleOwner) {
        val saving = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true
        falling = !saving && ValueAnimator.areAnimatorsEnabled()
        last = SystemClock.uptimeMillis()
        removeCallbacks(tick)
        if (falling) postOnAnimation(tick)
    }

    override fun onStop(owner: LifecycleOwner) {
        falling = false
        removeCallbacks(tick)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width / density
        val h = height / density
        if (w <= 0f || h <= 0f) return
        val count = (w * h / 7000f).toInt().coerceIn(16, 60)
        for (i in 0 until count) {
            // The golden ratio and its kin spread the flakes evenly without a random table.
            val depth = part(i, .7548776662)
            val fall = (part(i, .5698402910) * (h + 12f) + seconds * (9f + depth * 20f)) % (h + 12f) - 6f
            val sway = sin(seconds * (.25f + part(i, .4142135624) * .4f) + i) * (6f + depth * 10f)
            paint.color = Color.argb(70 + (depth * 110f).toInt(), 225, 232, 255)
            canvas.drawCircle((part(i, .6180339887) * w + sway) * density, fall * density, (.8f + depth * 1.1f) * density, paint)
        }
    }

    private fun part(i: Int, step: Double) = ((i + 1) * step % 1.0).toFloat()

    companion object {
        private const val FRAME_MS = 33L

        fun attach(activity: ThemedActivity) {
            val snow = MobileSnow(activity)
            // Beside the content, not in it: screens replace and measure their content themselves.
            (activity.window.decorView as ViewGroup).addView(snow, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            snow.elevation = 100 * snow.density
            snow.outlineProvider = null
            activity.lifecycle.addObserver(snow)
        }
    }
}
