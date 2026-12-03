package app.rawline.mobile.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.os.Build
import android.os.SystemClock
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.ColorUtils
import app.rawline.mobile.R
import kotlin.math.*

/**
 * The new style's connect button: a disc whose edge is a slow wave, stronger once connected, with rings travelling out of it.
 * While connecting a bright stroke runs round the edge. Everything eases between the states; nothing jumps.
 */
class MobileOrbArtwork(context: Context, private val idleText: String, private val compact: Boolean = false) : MobilePowerArtwork(0) {
    private val density = context.resources.displayMetrics.density
    private val font = runCatching { ResourcesCompat.getFont(context, R.font.geologica) }.getOrNull() ?: Typeface.DEFAULT
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Path()
    private val box = RectF()
    private var wave = 0f
    private var spin = 0f
    private var lit = 0f
    private var lastFrame = 0L
    private var angle = 0f
    private var phase = 0f
    private val waitForFocus = Runnable { invalidateSelf() }
    /** The disc's square, when the view is wider and taller than it: the text under it then has the view's width. */
    var discSize = 0
    /** The subscription in use, beside [serverText] on the line under the caption; shown connected or not. */
    var groupText = ""
        set(value) { if (field != value) { field = value; invalidateSelf() } }
    /** How wide the text under the disc may be, 0 for the view's width (the dock keeps its corners for the check and speed). */
    var textRoom = 0f
    /** Told when the subscription and server take two lines or go back to one: the view grows by a line for them. */
    var linesChanged: ((Int) -> Unit)? = null
    private var serverLines = 1
    private val serverHitArea = RectF()
    fun hitsServer(x: Float, y: Float) = connected && serverHitArea.contains(x, y)
    override var connected = false
        set(value) { if (field != value) { field = value; invalidateSelf() } }
    override var focused = false
        set(value) { if (field != value) { field = value; invalidateSelf() } }
    override var connecting = false
        set(value) { if (field != value) { field = value; invalidateSelf() } }
    // Rebuilt only when the button moves or is pressed, never for a plain animation frame.
    private var shaderKey = Float.NaN
    private var glow: Shader? = null
    private var dropBody: Shader? = null
    private var caustic: Shader? = null
    private var glint: Shader? = null
    private var rimShader: Shader? = null
    private var runner: Shader? = null
    private var combined: Shader? = null

    private fun moving() = Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()

    private fun ease(value: Float, target: Float, dt: Float, ms: Float): Float {
        val next = value + (target - value) * (1f - exp(-dt / ms))
        return if (abs(next - target) < .004f) target else next
    }

    private fun shaders(cx: Float, cy: Float, base: Float, day: Boolean, ink: Int) {
        val key = cx * 31f + cy * 7f + base
        if (key == shaderKey) return
        shaderKey = key
        glow = RadialGradient(cx, cy, base * 1.55f, ColorUtils.setAlphaComponent(ink, 34), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        // A drop: thin at the top, gathering light low in its body.
        dropBody = RadialGradient(cx, cy + base * .62f, base * 1.5f,
            if (day) Color.argb(235, 255, 255, 255) else Color.argb(60, 255, 255, 255),
            if (day) Color.argb(120, 232, 232, 240) else Color.argb(16, 255, 255, 255), Shader.TileMode.CLAMP)
        // The bright patch high on the left, and the caustic glow under it.
        val light = Math.toRadians(241.0).toFloat()
        glint = RadialGradient(cx + base * .7f * cos(light), cy + base * .7f * sin(light), base * .8f, Color.argb(if (day) 200 else 60, 255, 255, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        caustic = RadialGradient(cx, cy + base * 1.05f, base * .85f, ColorUtils.setAlphaComponent(if (day) Color.BLACK else Color.WHITE, if (day) 22 else 80), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        rimShader = LinearGradient(0f, cy - base, 0f, cy + base,
            ColorUtils.setAlphaComponent(if (day) Color.BLACK else Color.WHITE, if (day) 34 else 190),
            ColorUtils.setAlphaComponent(if (day) Color.BLACK else Color.WHITE, if (day) 16 else 46), Shader.TileMode.CLAMP)
        // One fill instead of three: each new path of the wave costs the renderer on every frame. Older renderers cannot nest these.
        combined = if (Build.VERSION.SDK_INT >= 28) ComposeShader(ComposeShader(dropBody!!, glint!!, PorterDuff.Mode.SRC_OVER), caustic!!, PorterDuff.Mode.SRC_OVER) else null
        runner = SweepGradient(cx, cy, intArrayOf(Color.TRANSPARENT, ink, Color.TRANSPARENT), floatArrayOf(0f, .62f, .63f))
    }

    override fun draw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 8f else (now - lastFrame).coerceIn(1, 100).toFloat()
        lastFrame = now
        val waveTo = if (connected) 1f else if (connecting) .6f else .3f
        val spinTo = if (connecting) 1f else 0f
        val litTo = if (connected || connecting) 1f else 0f
        val animated = moving()
        if (animated) {
            wave = ease(wave, waveTo, dt, 320f); spin = ease(spin, spinTo, dt, 240f); lit = ease(lit, litTo, dt, 260f)
            angle = (angle + dt * (.14f + .24f * spin)) % 360f
            phase = (phase + dt * (.00035f + .001f * spin)) % (2f * PI.toFloat())
        } else { wave = waveTo; spin = spinTo; lit = litTo }

        val cx = bounds.exactCenterX()
        val disc = if (discSize > 0) discSize else minOf(bounds.width(), bounds.height())
        val rest = radius(disc)
        val base = rest * pressScale
        // The rings fade out inside the view: it clips whatever leaves it.
        val cy = bounds.top + centerY(disc)
        val ink = MobilePalette.text
        val day = MobilePalette.light
        shaders(cx, cy, base, day, ink)

        // The rings leave the edge and fade before they reach the caption.
        if (lit > .01f && animated) {
            paint.style = Paint.Style.STROKE; paint.shader = null; paint.strokeWidth = density
            val cycle = 3400f
            for (index in 0 until 3) {
                val travel = ((now % cycle.toLong()) / cycle + index / 3f) % 1f
                paint.color = ColorUtils.setAlphaComponent(ink, ((1f - travel) * (1f - travel) * 70f * wave).toInt())
                canvas.drawCircle(cx, cy, base * (1.08f + .5f * travel), paint)
            }
        }
        paint.color = Color.BLACK
        // A soft light behind the disc grows with the connection.
        if (lit > .01f) {
            paint.style = Paint.Style.FILL
            paint.shader = glow; paint.alpha = (255f * lit).toInt()
            canvas.drawCircle(cx, cy, base * 1.55f, paint)
        }
        edge.rewind()
        val steps = 144
        for (step in 0..steps) {
            val theta = step * 2.0 * PI / steps
            val swell = 1f + wave * .06f * sin(8.0 * theta + phase * 8).toFloat() + wave * .02f * sin(3.0 * theta - phase * 3).toFloat()
            val x = cx + base * swell * cos(theta).toFloat(); val y = cy + base * swell * sin(theta).toFloat()
            if (step == 0) edge.moveTo(x, y) else edge.lineTo(x, y)
        }
        edge.close()
        paint.style = Paint.Style.FILL
        val body = combined
        if (body != null) {
            paint.shader = body; paint.alpha = if (day) 255 else (127f + 128f * lit).toInt()
            canvas.drawPath(edge, paint)
        } else {
            paint.shader = dropBody; paint.alpha = if (day) 255 else (127f + 128f * lit).toInt()
            canvas.drawPath(edge, paint)
            paint.shader = glint; paint.alpha = 255
            canvas.drawPath(edge, paint)
            paint.shader = caustic; paint.alpha = if (day) 255 else (108f + 147f * lit).toInt()
            canvas.drawPath(edge, paint)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = density * 1.2f
        paint.shader = rimShader; paint.alpha = 255
        canvas.drawPath(edge, paint)

        if (focused) {
            paint.shader = null; paint.color = ink; paint.strokeWidth = 2f * density
            canvas.drawCircle(cx, cy, base * 1.2f, paint)
        }
        // The stroke that runs round while connecting.
        if (spin > .01f) {
            canvas.save(); canvas.rotate(angle * 2f, cx, cy)
            paint.strokeWidth = 3f * density; paint.strokeCap = Paint.Cap.ROUND
            paint.shader = runner; paint.alpha = (255f * spin).toInt()
            val ring = base * 1.14f
            box.set(cx - ring, cy - ring, cx + ring, cy + ring)
            canvas.drawArc(box, 0f, 225f, false, paint)
            canvas.restore()
        }
        paint.shader = null

        // Power symbol.
        val glyph = base * .34f
        paint.style = Paint.Style.STROKE; paint.strokeCap = Paint.Cap.ROUND; paint.strokeWidth = base * .055f
        paint.color = ColorUtils.blendARGB(MobilePalette.muted, ink, lit)
        box.set(cx - glyph, cy - glyph, cx + glyph, cy + glyph)
        canvas.drawArc(box, -55f, 290f, false, paint)
        canvas.drawLine(cx, cy - glyph * 1.3f, cx, cy - glyph * .15f, paint)

        // Caption under the waves, with the workers of WDTT, qWDTT and CSQTT beside the time.
        paint.style = Paint.Style.FILL; paint.textAlign = Paint.Align.CENTER; paint.typeface = font
        val wide = (if (textRoom > 0f) minOf(textRoom, bounds.width().toFloat()) else bounds.width().toFloat()) * .94f
        // Measure wrapping at the design size. Measuring at the fitted size lets the extra line change
        // its own width and repeatedly resize the dock and the list above it.
        paint.textSize = 12f * density
        val lines = if (groupText.isNotEmpty() && serverText.isNotEmpty() &&
            paint.measureText(groupText + "  ·  " + serverText) > wide) 2 else 1
        if (lines != serverLines) {
            serverLines = lines
            linesChanged?.invoke(lines)
        }
        val withServer = serverText.isNotEmpty() || groupText.isNotEmpty()
        val fit = ((bounds.bottom - cy - rest) / ((if (withServer) 70f + (serverLines - 1) * 17f else 51f) * density)).coerceIn(.6f, 1f)
        val top = cy + rest + 22f * density * fit
        val timerBaseline = top + 25f * density * fit
        val idleInTimer = compact && !connected && statusText.isEmpty() && workersText.isEmpty()
        fun line(text: String, size: Float, y: Float, available: Float = wide) {
            paint.textSize = size * density * fit
            val measured = paint.measureText(text)
            if (measured > available) paint.textSize *= available / measured
            canvas.drawText(text, cx, y, paint)
        }
        paint.color = MobilePalette.muted
        if (idleInTimer) line(idleText, 13f, timerBaseline, bounds.width() * .94f)
        else line(statusText.ifEmpty { idleText }, 13f, top)
        if (connected) {
            paint.color = ink; paint.isFakeBoldText = true
            line(if (workersText.isEmpty()) elapsedText else "$elapsedText   $workersText", 16f, timerBaseline)
            paint.isFakeBoldText = false
        } else if (workersText.isNotEmpty()) {
            paint.color = MobilePalette.muted
            line(workersText, 13f, top + 22f * density * fit)
        }
        // The compact layout keeps the selected subscription and profile at the same height when idle.
        serverHitArea.setEmpty()
        if (withServer) {
            val baseline = top + (if (connected || workersText.isNotEmpty() || idleInTimer) 44f else 22f) * density * fit
            val size = 12f * density * fit
            serverLine(canvas, cx, baseline, size, wide, ink)
            serverHitArea.set(cx - wide / 2, baseline - size * 1.2f, cx + wide / 2,
                minOf(bounds.bottom.toFloat(), baseline + size * (if (serverLines == 2) 1.9f else .7f)))
        }
        // The wave moves at the screen's own rate, as the list scrolling beside it does (at 60 a second it looked
        // jerky next to a 120 Hz scroll); a window over it or a screen change pauses it.
        if (animated) {
            unscheduleSelf(waitForFocus)
            val view = callback as? android.view.View
            val free = !frozen && view?.hasWindowFocus() != false
            if (free && view != null) view.postInvalidateOnAnimation()
            else scheduleSelf(waitForFocus, now + 150L)
        }
    }

    private val serverTextPaint = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG)
    private var fittedCaption: FittedCaption? = null

    private data class FittedCaption(
        val group: String, val server: String, val lines: Int, val available: Float, val size: Float,
        val first: String, val second: String, val firstSize: Float, val secondSize: Float,
        val firstWidth: Float, val secondWidth: Float,
    )

    /** Keep the original name if it fits at a readable size, then elide only the remaining excess. */
    private fun serverLine(canvas: Canvas, cx: Float, y: Float, size: Float, wide: Float, ink: Int) {
        val text = serverTextPaint
        text.typeface = font
        val caption = fittedCaption?.takeIf {
            it.group == groupText && it.server == serverText && it.lines == serverLines &&
                it.available == wide && it.size == size
        } ?: run {
            val separator = if (groupText.isNotEmpty() && serverText.isNotEmpty()) "  ·  " else ""
            val head = groupText + separator
            if (serverLines == 2 || groupText.isEmpty() || serverText.isEmpty()) {
                fun fit(value: String): Triple<String, Float, Float> {
                    text.textSize = size
                    val measured = text.measureText(value)
                    if (measured > wide && measured > 0f)
                        text.textSize = (size * wide / measured).coerceAtLeast(size * .76f)
                    val clipped = android.text.TextUtils.ellipsize(value, text, wide,
                        android.text.TextUtils.TruncateAt.END).toString()
                    return Triple(clipped, text.textSize, text.measureText(clipped))
                }
                val (first, firstSize, firstWidth) = fit(groupText)
                val (second, secondSize, secondWidth) = fit(serverText)
                FittedCaption(groupText, serverText, serverLines, wide, size, first, second, firstSize, secondSize,
                    firstWidth, secondWidth)
            } else {
                text.textSize = size
                FittedCaption(groupText, serverText, serverLines, wide, size, head, serverText, size, size,
                    text.measureText(head), text.measureText(serverText))
            }
        }.also { fittedCaption = it }
        val firstX = cx - (if (serverLines == 2) caption.firstWidth else caption.firstWidth + caption.secondWidth) / 2
        text.textSize = caption.firstSize
        text.color = MobilePalette.muted
        canvas.drawText(caption.first, firstX, y, text)
        text.textSize = caption.secondSize
        text.color = ink
        if (serverLines == 2) {
            canvas.drawText(caption.second, cx - caption.secondWidth / 2, y + size * 1.35f, text)
        } else {
            canvas.drawText(caption.second, firstX + caption.firstWidth, y, text)
        }
    }

    companion object {
        /** A screen change draws through a layer; repainting that layer every frame is what makes it stutter. */
        @JvmStatic var frozen = false
        /** Where the disc sits in a button of [size]: the panel at the bottom curves around it. */
        fun radius(size: Int) = size * .27f
        fun centerY(size: Int) = radius(size) * 1.6f
    }
}
