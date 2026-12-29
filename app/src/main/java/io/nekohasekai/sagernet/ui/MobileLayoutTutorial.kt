package app.rawline.mobile.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import app.rawline.mobile.R
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The layout editor's tutorial: each gesture played by a finger on a small home screen drawn with the app's own
 * tiles, button, switches and servers, one short line under it. It lies over the editor;
 * skipped or finished, [onClose] runs.
 */
class MobileLayoutTutorial(context: Context, private val onClose: () -> Unit) : FrameLayout(context) {
    private enum class Step(val caption: Int) {
        DRAG(R.string.qmobile_layout_step_drag), DOUBLE(R.string.qmobile_layout_step_double), PINCH(R.string.qmobile_layout_step_pinch),
        REMOVE(R.string.qmobile_layout_step_remove), SCROLL(R.string.qmobile_layout_step_scroll)
    }

    private fun dp(n: Float) = n * resources.displayMetrics.density
    private var step = 0
    private val demo = Demo(context)
    private val caption = TextView(context).apply {
        setTextColor(Color.WHITE); textSize = 18f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        setPadding(dp(24f).toInt(), dp(18f).toInt(), dp(24f).toInt(), dp(8f).toInt())
    }
    private val dots = LinearLayout(context).apply { gravity = Gravity.CENTER }
    private val indicators = Step.entries.map {
        android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL }
    }
    private val next = TextView(context)

    init {
        // Keep the editor hidden when the demo fades between loops.
        setBackgroundColor(Color.BLACK)
        isClickable = true; isFocusable = true
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        val metrics = resources.displayMetrics
        // The whole screen at its own shape, as the editor's miniature shows it, in the room the caption and buttons leave.
        val aspect = metrics.heightPixels.toFloat() / metrics.widthPixels
        val width = minOf(metrics.widthPixels - dp(48f).toInt(), ((metrics.heightPixels - dp(240f)) / aspect).toInt())
        column.addView(demo, LinearLayout.LayoutParams(width, (width * aspect).toInt()))
        column.addView(caption, LinearLayout.LayoutParams(-1, -2))
        indicators.forEach { indicator ->
            dots.addView(View(context).apply { background = indicator },
                LinearLayout.LayoutParams(dp(7f).toInt(), dp(7f).toInt()).apply { marginStart = dp(4f).toInt(); marginEnd = dp(4f).toInt() })
        }
        column.addView(dots, LinearLayout.LayoutParams(-1, dp(22f).toInt()))
        val buttons = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(32f).toInt(), dp(14f).toInt(), dp(32f).toInt(), 0) }
        buttons.addView(TextView(context).apply {
            text = context.getString(R.string.qmobile_layout_tutorial_skip); textSize = 15f
            setTextColor(ColorUtils.setAlphaComponent(Color.WHITE, 200)); setPadding(dp(8f).toInt(), dp(12f).toInt(), dp(8f).toInt(), dp(12f).toInt())
            setOnClickListener { close() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val accent = MobilePalette.accent(context)
        next.apply {
            textSize = 15f; typeface = Typeface.DEFAULT_BOLD; setTextColor(contrastOn(accent)); gravity = Gravity.CENTER
            setPadding(dp(26f).toInt(), dp(11f).toInt(), dp(26f).toInt(), dp(11f).toInt())
            background = android.graphics.drawable.GradientDrawable().apply { setColor(accent); cornerRadius = dp(22f) }
            setOnClickListener { if (step == Step.values().lastIndex) close() else show(step + 1) }
        }
        buttons.addView(next, LinearLayout.LayoutParams(-2, -2))
        column.addView(buttons, LinearLayout.LayoutParams(-1, -2))
        addView(column, LayoutParams(-1, -2, Gravity.CENTER))
        show(0)
    }

    private fun show(index: Int) {
        step = index
        val current = Step.values()[index]
        caption.text = context.getString(current.caption)
        caption.alpha = 0f; caption.animate().alpha(1f).setDuration(180).start()
        next.text = context.getString(if (index == Step.values().lastIndex) R.string.qmobile_layout_tutorial_done else R.string.qmobile_layout_tutorial_next)
        indicators.forEachIndexed { i, indicator ->
            indicator.setColor(if (i == index) Color.WHITE else ColorUtils.setAlphaComponent(Color.WHITE, 90))
        }
        demo.step = current
    }

    // A swipe turns the page: to the left the next step, to the right the one before.
    // By the distance alone: a fling detector missed slow swipes and those its long press had taken.
    private var downX = 0f
    private var downY = 0f

    // Every touch passes here once; the buttons still get their taps.
    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> { downX = event.x; downY = event.y }
            android.view.MotionEvent.ACTION_UP -> {
                val dx = event.x - downX
                if (kotlin.math.abs(dx) >= dp(48f) && kotlin.math.abs(dx) > kotlin.math.abs(event.y - downY)) {
                    val target = step + if (dx < 0) 1 else -1
                    if (target in Step.values().indices) show(target)
                    // A swipe ending on "Next" must not also press it: the buttons get a cancel instead.
                    val cancel = android.view.MotionEvent.obtain(event).apply { action = android.view.MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    fun close() {
        animate().alpha(0f).setDuration(180).withEndAction { (parent as? ViewGroup)?.removeView(this); onClose() }.start()
    }

    override fun onDetachedFromWindow() {
        demo.stop()
        super.onDetachedFromWindow()
    }

    /**
     * The editor's own miniature, scaled the way the editor scales it, and a finger playing [step] over and over: every
     * size, padding and outline is the editor's (MobileLayoutEditorActivity), drawn in real dp under one scale.
     */
    private inner class Demo(context: Context) : View(context) {
        var step = Step.DRAG
            set(value) { field = value; invalidate() }
        private var t = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var dashLines = FloatArray(160)
        private val backdrop = MobileHomeBackdrop()
        private var backdropBitmap: android.graphics.Bitmap? = null
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val layerBounds = RectF()
        private val layers = HashMap<String, Bitmap>()
        private var renderScale = 0f
        private val previewClip = android.graphics.Path()
        private val clipBounds = RectF()
        private val font = TextView(context).typeface
        private val boldFont = Typeface.create(font, Typeface.BOLD)
        private val subscription = context.getString(R.string.subscription)
        private val quickIcons = intArrayOf(R.drawable.ic_mobile_settings, R.drawable.ic_mobile_tun, R.drawable.ic_mobile_route,
            R.drawable.ic_mobile_subscriptions, R.drawable.ic_mobile_update)
        private val headingIcons = intArrayOf(R.drawable.ic_mobile_refresh, R.drawable.ic_mobile_test, R.drawable.ic_mobile_more)
        private val box = RectF()
        private val ui = ServerUi(context)
        // The switch cells as the editor builds them, so the switch, its label and its wrapping are the real ones.
        private val switchCells = listOf(R.string.service_mode_vpn, R.string.service_mode_proxy).map { label ->
            LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14f).toInt(), dp(2f).toInt(), dp(8f).toInt(), dp(2f).toInt()); background = MobilePalette.rowShape(context)
                addView(ui.text(context.getString(label), 14f), LinearLayout.LayoutParams(0, -2, 1f))
                addView(androidx.appcompat.widget.SwitchCompat(context).apply { isClickable = false; isFocusable = false })
            }
        }
        private val checkLine = ui.text(context.getString(R.string.qmobile_check_connection), 12f, MobilePalette.muted).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10f).toInt(), 0, dp(6f).toInt(), 0)
        }

        /** Lays [view] out at [width] x [height] and draws it at ([x], [y]). */
        private fun place(view: View, x: Float, y: Float, width: Float, height: Float) {
            val w = width.toInt(); val h = height.toInt()
            if (view.width != w || view.height != h) {
                view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, w, h)
            }
            c.save(); c.translate(x, y); view.draw(c); c.restore()
        }
        private val accent = MobilePalette.accent(context)
        private val orb = MobileOrbArtwork(context, context.getString(R.string.qmobile_orb_idle)).apply {
            groupText = context.getString(R.string.subscription); serverText = Locale("", "de").displayCountry
        }
        private val flags = listOf("de", "fi", "nl", "se", "us", "jp", "gb", "ca", "fr", "pl")
        private val countries = flags.map { Locale("", it).displayCountry }
        private val flagBitmaps by lazy { flags.map { MobileCountryFlags.bitmap(context, it) } }
        private val clock = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 4200; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
            addUpdateListener {
                t = it.animatedValue as Float
                invalidate()
            }
        }
        private lateinit var c: Canvas

        override fun onAttachedToWindow() { super.onAttachedToWindow(); clock.start() }
        fun stop() = clock.cancel()

        // Rasterize unchanged miniature content at the displayed size and move it as a texture.
        private inline fun layer(key: String, x: Float, y: Float, w: Float, h: Float, fade: Float = 1f, draw: () -> Unit) {
            val bitmap = layers.getOrPut(key) {
                val texture = Bitmap.createBitmap(
                    (w * renderScale).toInt().coerceAtLeast(1), (h * renderScale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888,
                )
                val previous = c
                c = Canvas(texture).apply { scale(texture.width / w, texture.height / h) }
                try { draw() } finally { c = previous }
                texture
            }
            layerBounds.set(x, y, x + w, y + h)
            bitmapPaint.alpha = (255 * fade).toInt()
            c.drawBitmap(bitmap, null, layerBounds, bitmapPaint)
            bitmapPaint.alpha = 255
        }

        private fun span(from: Float, to: Float) = ((t - from) / (to - from)).coerceIn(0f, 1f)
        private fun ease(x: Float) = x * x * (3 - 2 * x)
        private fun lerp(a: Float, b: Float, x: Float) = a + (b - a) * x
        private fun pulse(at: Float) = span(at, at + .05f) * (1 - span(at + .05f, at + .1f))

        /** A row or tile of the app's own colour and corner; [fade] multiplies its alpha, as a view's alpha does. */
        private fun surface(left: Float, top: Float, right: Float, bottom: Float, color: Int = MobilePalette.surface, fade: Float = 1f, radius: Float = dp(MobilePalette.rowDp.toFloat())) {
            box.set(left, top, right, bottom)
            paint.style = Paint.Style.FILL; paint.pathEffect = null
            paint.color = ColorUtils.setAlphaComponent(color, (Color.alpha(color) * fade).toInt())
            c.drawRoundRect(box, radius, radius, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1f)
            paint.color = ColorUtils.setAlphaComponent(MobilePalette.outline, (Color.alpha(MobilePalette.outline) * fade).toInt())
            c.drawRoundRect(box, radius, radius, paint)
        }

        /** A part's dashed outline, breathing as the editor's do. */
        private fun outline(left: Float, top: Float, right: Float, bottom: Float, held: Boolean = false) {
            val radius = minOf(dp(MobilePalette.rowDp + 4f), (right - left) / 2, (bottom - top) / 2)
            if (radius <= 0f) return
            paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(2f)
            val alpha = if (held) 255 else (157 + 98 * kotlin.math.sin(t * 4200f / 1300f * 6.283f)).toInt()
            paint.color = ColorUtils.setAlphaComponent(MobilePalette.text, alpha)
            val interval = dp(12f)
            val dashFraction = 7f / 12f
            var count = 0
            fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
                if (count == dashLines.size) dashLines = dashLines.copyOf(count * 2)
                dashLines[count++] = x1
                dashLines[count++] = y1
                dashLines[count++] = x2
                dashLines[count++] = y2
            }
            fun dashes(length: Float, draw: (Float, Float) -> Unit) {
                val segments = (length / interval).roundToInt().coerceAtLeast(1)
                val step = length / segments
                val dash = step * dashFraction
                for (i in 0 until segments) draw((i + .5f) * step - dash / 2, dash)
            }
            dashes(right - left - 2 * radius) { start, length ->
                val x = left + radius + start
                line(x, top, x + length, top)
                line(x, bottom, x + length, bottom)
            }
            dashes(bottom - top - 2 * radius) { start, length ->
                val y = top + radius + start
                line(left, y, left, y + length)
                line(right, y, right, y + length)
            }
            if (count > 0) c.drawLines(dashLines, 0, count, paint)
            // Fill each curve with evenly spaced dashes while keeping the straight edges batched.
            val diameter = radius * 2
            val arcLength = Math.PI.toFloat() * radius / 2
            dashes(arcLength) { start, length ->
                val angle = 90f * start / arcLength
                val arc = 90f * length / arcLength
                c.drawArc(left, top, left + diameter, top + diameter, 180f + angle, arc, false, paint)
                c.drawArc(right - diameter, top, right, top + diameter, 270f + angle, arc, false, paint)
                c.drawArc(right - diameter, bottom - diameter, right, bottom, angle, arc, false, paint)
                c.drawArc(left, bottom - diameter, left + diameter, bottom, 90f + angle, arc, false, paint)
            }
        }

        // Loaded once each: inflating every icon on every frame made the loop stutter.
        private val icons = HashMap<Int, android.graphics.drawable.Drawable?>()
        private fun icon(res: Int, cx: Float, cy: Float, size: Float, color: Int, fade: Float = 1f) {
            val drawable = icons.getOrPut(res) { ContextCompat.getDrawable(context, res)?.mutate() } ?: return
            drawable.setTint(color); drawable.alpha = (255 * fade).toInt()
            drawable.setBounds((cx - size / 2).toInt(), (cy - size / 2).toInt(), (cx + size / 2).toInt(), (cy + size / 2).toInt())
            drawable.draw(c)
        }

        /** The editor's small round button: [diameter] 26 dp on the strip, 20 dp in a tile's corner. */
        private fun badge(res: Int, cx: Float, cy: Float, fill: Int, diameter: Float, inset: Float, pressed: Float = 0f, fade: Float = 1f) {
            val r = diameter / 2 * (1 - .12f * pressed)
            paint.style = Paint.Style.FILL; paint.color = ColorUtils.setAlphaComponent(fill, (Color.alpha(fill) * fade).toInt())
            c.drawCircle(cx, cy, r, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1f); paint.color = ColorUtils.setAlphaComponent(MobilePalette.text, (60 * fade).toInt())
            c.drawCircle(cx, cy, r, paint)
            // A plain button keeps the text colour on its grey disc, as the editor tints it.
            icon(res, cx, cy, diameter - 2 * inset, if (fill == MobilePalette.badge) MobilePalette.text else contrastOn(fill), fade)
        }

        private fun text(value: String, x: Float, y: Float, size: Float, color: Int = MobilePalette.text, bold: Boolean = false) {
            paint.style = Paint.Style.FILL; paint.color = color; paint.textSize = size; paint.typeface = if (bold) boldFont else font
            paint.textAlign = Paint.Align.LEFT
            c.drawText(value, x, y, paint)
        }

        private fun finger(x: Float, y: Float, press: Float, visible: Float) {
            if (visible <= 0f) return
            paint.style = Paint.Style.FILL
            paint.color = ColorUtils.setAlphaComponent(Color.WHITE, (80 * visible * press).toInt())
            c.drawCircle(x, y, dp(30f), paint)
            paint.color = ColorUtils.setAlphaComponent(Color.BLACK, (60 * visible).toInt())
            c.drawCircle(x, y + dp(2f), dp(17f), paint)
            paint.color = ColorUtils.setAlphaComponent(Color.WHITE, (235 * visible).toInt())
            c.drawCircle(x, y, dp(lerp(17f, 13f, press)), paint)
        }

        override fun onDraw(canvas: Canvas) {
            c = canvas
            // The real screen, in real dp, scaled to this view as the editor scales its miniature.
            val metrics = resources.displayMetrics
            if (width == 0 || height == 0) return
            val w = metrics.widthPixels.toFloat()
            val h = maxOf(metrics.heightPixels.toFloat(), dp(620f))
            val k = minOf(width / w, height / h)
            if (renderScale != k) {
                layers.clear()
                renderScale = k
            }
            canvas.save()
            canvas.translate((width - w * k) / 2, (height - h * k) / 2)
            canvas.scale(k, k)
            box.set(0f, 0f, w, h)
            val corner = dp(MobilePalette.cardDp.toFloat())
            paint.style = Paint.Style.FILL; paint.pathEffect = null; paint.color = MobilePalette.background
            canvas.drawRoundRect(box, corner, corner, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1f); paint.color = MobilePalette.outline
            canvas.drawRoundRect(box, corner, corner, paint)
            if (clipBounds != box) {
                clipBounds.set(box)
                previewClip.rewind()
                previewClip.addRoundRect(clipBounds, corner, corner, android.graphics.Path.Direction.CW)
            }
            canvas.clipPath(previewClip)
            if (MobileStyle.tinted || MobilePalette.light) {
                val bw = (w * k).toInt().coerceAtLeast(1)
                val bh = (h * k).toInt().coerceAtLeast(1)
                val texture = backdropBitmap?.takeIf { it.width == bw && it.height == bh }
                    ?: android.graphics.Bitmap.createBitmap(bw, bh, android.graphics.Bitmap.Config.ARGB_8888).also {
                        backdrop.setBounds(0, 0, bw, bh)
                        backdrop.draw(Canvas(it))
                        backdropBitmap = it
                    }
                canvas.drawBitmap(texture, null, box, bitmapPaint)
            }

            // MobileLayoutEditorActivity: column padding 16 (12 on top), parts 8 apart, each framed 8 dp inside its outline.
            val side = dp(16f); val frame = dp(8f); val gap = dp(8f)
            val left = side + frame; val right = w - side - frame
            val tile = dp(48f)
            val orbSize = dp(190f); val compactOrb = dp(148f)
            val strip = dp(32f)   // every outline's top is 40 dp: the part's buttons are always on it
            val tilesTop = dp(12f) + gap + frame + strip
            val chipTop = tilesTop + tile + frame + gap + frame + strip
            // The control's outline top, plus the frame; its content starts a strip lower (body).
            val controlTop = chipTop + tile + frame + gap + frame
            val body = controlTop + strip
            val cx = w / 2
            fun outlineAround(top: Float, height: Float, grown: Float = 0f, held: Boolean = false) =
                outline(side, top - frame - strip * grown, w - side, top + height + frame, held)
            fun tiles(y: Float) = layer("tiles", 0f, y, w, tile) {
                val each = (right - left - gap * 4) / 5
                quickIcons.forEachIndexed { i, res ->
                    val x = left + i * (each + gap)
                    surface(x, 0f, x + each, tile)
                    icon(res, x + each / 2, tile / 2, dp(24f), MobilePalette.text)
                }
            }
            fun chip(y: Float, fade: Float = 1f) = layer("chip", 0f, y, w, tile, fade) {
                surface(left, 0f, right - tile - gap, tile)
                text(subscription, left + dp(16f), tile / 2 + dp(6f), dp(16f), bold = true)
                surface(right - tile, 0f, right, tile)
                icon(R.drawable.ic_mobile_add, right - tile / 2, tile / 2, dp(24f), MobilePalette.text)
            }
            val headingSpace = dp(49f)
            fun groupHeader(y: Float, chipHidden: Boolean = false, visibleTop: Float = 0f) {
                if (y < visibleTop || y + headingSpace > h) return
                layer(if (chipHidden) "header-with-add" else "header", 0f, y, w, headingSpace) {
                    val slot = dp(33f)
                    val button = dp(30f)
                    val top = dp(2f)
                    val count = headingIcons.size + if (chipHidden) 1 else 0
                    val start = right - slot * count
                    text(subscription, left + dp(4f), dp(23f), dp(16f), bold = true)
                    text(context.getString(R.string.qmobile_layout_preview_routing), left + dp(4f), dp(44f), dp(11f), MobilePalette.muted)
                    for (index in 0 until count) {
                        val drawable = if (chipHidden && index == 0) R.drawable.ic_mobile_add else headingIcons[index - (count - headingIcons.size)]
                        val x = start + index * slot + (slot - button) / 2
                        surface(x, top, x + button, top + button, Color.TRANSPARENT,
                            radius = dp(MobilePalette.subscriptionActionDp.toFloat()))
                        icon(drawable, x + button / 2, top + button / 2, dp(18f), MobilePalette.text)
                    }
                }
            }
            fun rows(top: Float, bottom: Float = h, insideFrame: Boolean = false) {
                if (top >= bottom) return
                val rowLeft = if (insideFrame) left else side
                val rowRight = w - rowLeft
                c.save(); c.clipRect(0f, 0f, w, bottom)
                layer(if (insideFrame) "servers-framed" else "servers", 0f, top, w, h) {
                    val flagPath = android.graphics.Path()
                    var y = dp(6f)
                    var i = 0
                    while (y < h) {
                        surface(rowLeft, y, rowRight, y + dp(56f))
                        flagBitmaps[i % flags.size]?.let { flag ->
                            val flagLeft = rowLeft + dp(10f)
                            val flagTop = y + dp(14f)
                            val size = dp(28f)
                            val radius = dp(10f)
                            box.set(flagLeft, flagTop, flagLeft + size, flagTop + size)
                            flagPath.rewind()
                            flagPath.addRoundRect(box, radius, radius, android.graphics.Path.Direction.CW)
                            c.save(); c.clipPath(flagPath)
                            c.drawBitmap(flag, null, box, bitmapPaint)
                            c.restore()
                            paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1f)
                            paint.color = ColorUtils.setAlphaComponent(MobilePalette.muted, if (MobilePalette.light) 70 else 110)
                            c.drawRoundRect(box, radius, radius, paint)
                        }
                        text(countries[i % flags.size], rowLeft + dp(48f), y + dp(33f), dp(15f), bold = true)
                        y += dp(62f); i++
                    }
                }
                c.restore()
            }
            fun drawOrb(top: Float, size: Float) {
                val k = size / orbSize
                c.save(); c.translate(left, top); c.scale(k, k, (right - left) / 2, 0f)
                layer("connection-button", 0f, 0f, right - left, orbSize + dp(16f)) {
                    orb.discSize = orbSize.toInt()
                    orb.setBounds(0, 0, (right - left).toInt(), (orbSize + dp(16f)).toInt())
                    orb.draw(c)
                }
                c.restore()
            }
            val switchesHeight = dp(52f) + dp(40f)
            fun switches(y: Float, reversed: Boolean = false) = layer(
                if (reversed) "switches-reversed" else "switches", 0f, y, w, switchesHeight,
            ) {
                val top = 0f
                // Two switches 52 dp tall, 8 dp apart, and the check line under them: the editor's own views, drawn here.
                val half = (right - left - gap) / 2
                for (index in switchCells.indices) place(switchCells[if (reversed) 1 - index else index], left + index * (half + gap), top, half, dp(52f))
                place(checkLine, left, top + dp(52f), right - left, dp(40f))
            }
            fun strip(top: Float, grown: Float, scrollLit: Boolean, scrollPressed: Float = 0f, swapPressed: Float = 0f, swap: Boolean = true, scrollFade: Float = 1f) {
                // The selected outline's buttons: 26 dp, 8 apart, 6 dp under the outline and 14 dp from its right edge:
                // the arrows join the part to the list, the other changes its look. The size is a pinch only.
                if (grown <= 0f) return
                val y = top - frame - strip * grown + dp(6f) + dp(13f)
                val last = w - side - dp(14f) - dp(13f)
                badge(R.drawable.ic_layout_scroll, last - dp(34f), y, if (scrollLit) accent else MobilePalette.badge, dp(26f), dp(5f), scrollPressed, scrollFade)
                if (swap) badge(R.drawable.ic_layout_swap, last, y, MobilePalette.badge, dp(26f), dp(5f), swapPressed)
            }
            fun block(top: Float, height: Float, scale: Float = 1f, lift: Float = 0f, grown: Float = 0f, content: (Float) -> Unit) {
                // Picked up, the part grows 3 % and covers the list with the screen's colour, as the editor does it.
                val s = scale * (1 + .03f * lift)
                c.save()
                if (lift == 0f) c.clipRect(side, top - frame, w - side, top + height + frame)
                c.scale(s, s, cx, top + height / 2)
                if (lift > 0f) surface(side, top - frame - strip * grown, w - side, top + height + frame, MobilePalette.background, radius = dp(MobilePalette.rowDp + 4f))
                content(top)
                c.restore()
                outlineAround(top, height, grown, held = lift > .5f)
            }
            val chipActionX = w - side - dp(27f)
            val chipActionY = chipTop - frame - strip + dp(19f)
            fun chipControls(hidden: Boolean = false) {
                outlineAround(chipTop, tile, 1f)
                strip(chipTop, 1f, false, swap = false, scrollFade = if (hidden) .3f else 1f)
                badge(if (hidden) R.drawable.ic_mobile_add else R.drawable.ic_layout_remove,
                    chipActionX, chipActionY, if (hidden) accent else MobilePalette.badge, dp(26f), dp(5f))
            }
            fun still() {
                outlineAround(tilesTop, tile, 1f); strip(tilesTop, 1f, false)
                chipControls()
            }
            val orbHeight = orbSize + dp(16f)
            fun listTop(controlHeight: Float, grown: Float = 0f) = controlTop + strip * grown + controlHeight + frame + gap
            when (step) {
                Step.DRAG -> {
                    // Held, the part lifts; past the list's middle the list takes its place; let go, it settles in.
                    val slot = h - side - frame - orbHeight
                    val top = lerp(body, slot, ease(span(.25f, .7f)))
                    val swapped = ease(span(.47f, .513f))
                    tiles(tilesTop); chip(chipTop); still()
                    val headerTop = lerp(listTop(orbHeight, 1f), controlTop - frame, swapped)
                    if (headerTop + headingSpace <= top - frame - strip || headerTop >= top + orbHeight + frame) {
                        groupHeader(headerTop)
                    }
                    rows(headerTop + headingSpace, lerp(h, slot - frame - strip - gap, swapped))
                    val lift = span(.14f, .18f) * (1 - span(.72f, .76f))
                    block(top, orbHeight, lift = lift, grown = 1f) { drawOrb(it, orbSize) }
                    strip(top, 1f, false)
                    finger(cx, top + orbSize * .43f, span(.08f, .14f) * (1 - span(.72f, .76f)), span(.02f, .08f) * (1 - span(.78f, .86f)))
                }
                Step.DOUBLE -> {
                    val switchesOn = t >= .23f && t < .85f
                    val reversed = t >= .61f
                    val height = if (switchesOn) switchesHeight else orbHeight
                    tiles(tilesTop); chip(chipTop); still()
                    val headerTop = listTop(height, 1f)
                    groupHeader(headerTop); rows(headerTop + headingSpace)
                    block(body, height, grown = 1f) { top ->
                        if (switchesOn) switches(top, reversed) else drawOrb(top, orbSize)
                    }
                    strip(body, 1f, false)
                    val x = if (switchesOn) lerp(cx, left + (right - left) / 4, ease(span(.27f, .39f))) else cx
                    val y = body + if (switchesOn) dp(26f) else orbSize * .43f
                    val held = span(.42f, .5f) * (1 - span(.64f, .73f))
                    finger(x, y, pulse(.14f) + pulse(.20f) + held, span(.06f, .12f) * (1 - span(.76f, .84f)))
                }
                Step.PINCH -> {
                    // The part follows the fingers within 15 %; let go, it springs back and takes the new size.
                    val squeeze = ease(span(.15f, .45f)); val spread = ease(span(.6f, .85f))
                    val compact = ease(span(.47f, .517f)) * (1 - ease(span(.87f, .917f)))
                    val size = lerp(orbSize, compactOrb, compact)
                    val scale = when {
                        t < .47f -> 1 - .15f * squeeze
                        t < .6f -> lerp(.85f, 1f, ease(span(.47f, .505f)))
                        t < .87f -> 1 + .15f * spread
                        else -> lerp(1.15f, 1f, ease(span(.87f, .905f)))
                    }
                    tiles(tilesTop); chip(chipTop); still()
                    val headerTop = listTop(size + dp(16f), 1f)
                    groupHeader(headerTop); rows(headerTop + headingSpace)
                    block(body, size + dp(16f), scale, grown = 1f) { drawOrb(it, size) }
                    strip(body, 1f, false)
                    val apart = if (t < .52f) lerp(dp(90f), dp(36f), squeeze) else lerp(dp(36f), dp(90f), spread)
                    val cy = body + size * .43f
                    val visible = span(.05f, .12f) * (1 - span(.46f, .5f)) + span(.54f, .6f) * (1 - span(.86f, .9f))
                    finger(cx - apart, cy - apart * .5f, .6f, visible); finger(cx + apart, cy + apart * .5f, .6f, visible)
                }
                Step.REMOVE -> {
                    val hidden = t >= .27f && t < .71f
                    tiles(tilesTop); outlineAround(tilesTop, tile, 1f); strip(tilesTop, 1f, false)
                    chip(chipTop, if (hidden) .3f else 1f)
                    finger(chipActionX, chipActionY, pulse(.22f) + pulse(.66f), span(.12f, .2f) * (1 - span(.78f, .86f)))
                    chipControls(hidden)
                    val top = body
                    block(top, orbHeight, grown = 1f) { drawOrb(it, orbSize) }
                    strip(top, 1f, false)
                    val headerTop = listTop(orbHeight, 1f)
                    groupHeader(headerTop, hidden); rows(headerTop + headingSpace)
                }
                Step.SCROLL -> {
                    val joined = t >= .25f && t < .77f
                    val scroll = -dp(105f) * ease(span(.38f, .5f)) * (1 - ease(span(.58f, .7f)))
                    tiles(tilesTop); chip(chipTop); still()
                    block(body, orbHeight, grown = 1f) { drawOrb(it, orbSize) }
                    strip(body, 1f, false)
                    val top = listTop(orbHeight, 1f) + strip
                    val limit = top - strip
                    val frameBottom = if (joined) h - dp(10f) else top + headingSpace + frame
                    if (joined) {
                        c.save(); c.clipRect(left, top, right, frameBottom - frame)
                        groupHeader(top + scroll, visibleTop = top)
                        rows(top + headingSpace + scroll, frameBottom - frame, insideFrame = true)
                        c.restore()
                    } else {
                        groupHeader(top)
                        rows(frameBottom + gap)
                    }
                    outline(side, limit, w - side, frameBottom)
                    val x = w - side - dp(27f)
                    val y = limit + dp(19f)
                    badge(R.drawable.ic_layout_scroll, x, y, if (joined) accent else MobilePalette.badge, dp(26f), dp(5f))
                    val scrollGesture = t in .38f..0.70f
                    finger(if (scrollGesture) cx else x, if (scrollGesture) h - dp(50f) + scroll else y,
                        if (scrollGesture) 1f else pulse(.20f) + pulse(.72f),
                        span(.08f, .16f) * (1 - span(.8f, .88f)))
                }
            }
            // Fade inside the clipped card to avoid compositing a translucent layer for the entire demo.
            val fade = span(0f, .04f) * (1 - span(.95f, 1f))
            if (fade < 1f) canvas.drawColor(Color.argb((255 * (1 - fade)).toInt(), 0, 0, 0))
            canvas.restore()
        }
    }
}
