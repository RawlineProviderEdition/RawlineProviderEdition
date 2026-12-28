package app.rawline.mobile.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.PowerManager
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlin.math.cos
import kotlin.math.sin

/**
 * Rawline Winter's snow, over the whole screen and out of the way of touches and TalkBack. A flake's place follows from
 * the time alone, once per frame of the screen. With animations off or in battery saver the flakes stand still.
 */
class MobileSnow private constructor(context: Context) : View(context), DefaultLifecycleObserver {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private var falling = false
    private var seconds = 0f
    private var last = 0L
    private val frames = Choreographer.getInstance()
    private val tick = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            if (!falling) return
            if (last != 0L) seconds += (now - last).coerceIn(0, 100_000_000) / 1e9f
            last = now
            invalidate()
            frames.postFrameCallback(this)
        }
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(120, 225, 232, 255)
    }
    // A six-armed snowflake with arms one unit long.
    private val crystal = Path().apply {
        for (arm in 0 until 6) {
            val angle = Math.PI * arm / 3
            fun point(x: Double, y: Double) = Pair((x * cos(angle) - y * sin(angle)).toFloat(), (x * sin(angle) + y * cos(angle)).toFloat())
            fun line(x: Double, y: Double, toX: Double, toY: Double) {
                val (fromX, fromY) = point(x, y)
                val (endX, endY) = point(toX, toY)
                moveTo(fromX, fromY)
                lineTo(endX, endY)
            }
            line(.0, .0, .0, -1.0)
            for ((from, size) in arrayOf(.45 to .3, .72 to .2)) for (side in intArrayOf(-1, 1)) line(.0, -from, side * size * .8, -from - size * .6)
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
        last = 0L
        frames.removeFrameCallback(tick)
        if (falling) frames.postFrameCallback(tick)
    }

    override fun onStop(owner: LifecycleOwner) {
        falling = false
        frames.removeFrameCallback(tick)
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
        for (i in 0 until if (w * h < 450_000f) 2 else 3) {
            val radius = 9f + part(i, .7548776662) * 4f
            val fall = (part(i, .5698402910) * (h + 40f) + seconds * (13f + part(i, .4142135624) * 9f)) % (h + 40f) - 20f
            val sway = sin(seconds * (.2f + part(i, .3247179572) * .2f) + 2 * i) * 18f
            canvas.save()
            canvas.translate((part(i, .6180339887) * w + sway) * density, fall * density)
            canvas.rotate(seconds * (if (i % 2 == 0) 7f else -9f) + 40f * i)
            canvas.scale(radius * density, radius * density)
            linePaint.strokeWidth = 1.2f / radius
            canvas.drawPath(crystal, linePaint)
            canvas.restore()
        }
    }

    private fun part(i: Int, step: Double) = ((i + 1) * step % 1.0).toFloat()

    companion object {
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
