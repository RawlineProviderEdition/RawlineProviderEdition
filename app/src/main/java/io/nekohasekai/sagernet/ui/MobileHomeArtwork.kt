package app.rawline.mobile.ui

import android.graphics.*
import android.graphics.drawable.Drawable

/** Soft neutral layers drawn at the current viewport size, without bitmap scaling. */
class MobileHomeBackdrop : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun draw(canvas: Canvas) {
        if(MobileStyle.pastel) { drawPastel(canvas); return }
        if(MobileStyle.new) {
            // Soft light for the glass to lie on: true black or white stays the base.
            if (MobileStyle.grey) {
                val w = bounds.width().toFloat().coerceAtLeast(1f)
                val h = bounds.height().toFloat().coerceAtLeast(1f)
                paint.shader = LinearGradient(0f, 0f, w, h,
                    intArrayOf(Color.rgb(44, 46, 51), Color.rgb(35, 37, 41), Color.rgb(39, 41, 46)),
                    floatArrayOf(0f, .54f, 1f), Shader.TileMode.CLAMP)
                canvas.drawRect(bounds, paint)
                paint.shader = RadialGradient(w * .88f, h * .08f, maxOf(w, h) * .7f,
                    Color.argb(16, 185, 190, 200), Color.TRANSPARENT, Shader.TileMode.CLAMP)
                canvas.drawRect(bounds, paint)
                paint.shader = null
                return
            }
            if (MobileStyle.winter) {
                // A clear night: almost black at the top, violet towards the ground.
                paint.shader = LinearGradient(0f, 0f, 0f, bounds.height().toFloat().coerceAtLeast(1f),
                    intArrayOf(Color.rgb(7, 12, 32), Color.rgb(11, 15, 42), Color.rgb(14, 19, 49), Color.rgb(24, 21, 52)),
                    floatArrayOf(0f, .25f, .55f, 1f), Shader.TileMode.CLAMP)
                canvas.drawRect(bounds, paint)
                paint.shader = null
                return
            }
            canvas.drawColor(MobilePalette.background)
            if(!MobilePalette.light) return
            val w=bounds.width().toFloat(); val h=bounds.height().toFloat()
            val light=Color.argb(26,70,70,90)
            for((x,y,r) in listOf(Triple(.92f,.1f,.85f),Triple(.02f,.48f,.8f),Triple(.8f,.95f,.9f))) {
                paint.shader=RadialGradient(w*x,h*y,w*r,light,Color.TRANSPARENT,Shader.TileMode.CLAMP)
                canvas.drawRect(bounds,paint)
            }
            paint.shader=null
            return
        }
        if(MobilePalette.oled) { canvas.drawColor(Color.BLACK);return }
        val w = bounds.width().toFloat(); val h = bounds.height().toFloat()
        paint.shader = LinearGradient(0f, 0f, w, h,
            intArrayOf(MobilePalette.background, MobilePalette.toolbar, MobilePalette.background),
            floatArrayOf(0f, .55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(bounds, paint)
        paint.shader = LinearGradient(0f, 0f, w, h, Color.argb(9,180,186,192), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        val sweep = Path().apply {
            moveTo(-w*.3f, h*.08f); cubicTo(w*.72f,h*.22f,w*.08f,h*.68f,w*1.2f,h*.8f)
            lineTo(w*1.2f,h); cubicTo(w*.03f,h*.8f,w*.65f,h*.38f,-w*.3f,h*.25f); close()
        }
        canvas.drawPath(sweep, paint)
        paint.shader = RadialGradient(w*.15f,h*.16f,w*.95f,Color.argb(8,175,183,192),Color.TRANSPARENT,Shader.TileMode.CLAMP)
        canvas.drawRect(bounds,paint)
        paint.shader = null
    }
    /** The concept's wash by day, the same shapes in plum at night, and only a trace of colour on OLED black. */
    private fun drawPastel(canvas: Canvas) {
        val w = bounds.width().toFloat(); val h = bounds.height().toFloat()
        if (MobilePalette.oled) {
            canvas.drawColor(Color.BLACK)
            paint.shader = RadialGradient(w * .88f, h * .08f, w * .7f, Color.argb(28, 124, 90, 180), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            canvas.drawRect(bounds, paint)
            paint.shader = RadialGradient(w * .08f, h * .92f, w * .6f, Color.argb(22, 60, 90, 180), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            canvas.drawRect(bounds, paint)
            paint.shader = null
            return
        }
        if (MobilePalette.light) {
            paint.shader = LinearGradient(0f, 0f, w, h,
                intArrayOf(Color.rgb(255, 220, 208), Color.rgb(248, 228, 244), Color.rgb(226, 214, 248), Color.rgb(198, 216, 252)),
                floatArrayOf(0f, .34f, .68f, 1f), Shader.TileMode.CLAMP)
            canvas.drawRect(bounds, paint)
            paint.shader = RadialGradient(w * .5f, h * .42f, w * .7f, Color.argb(90, 255, 255, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            canvas.drawRect(bounds, paint)
            paint.shader = RadialGradient(w * .08f, h * .02f, w * .55f, Color.argb(70, 255, 186, 160), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            canvas.drawRect(bounds, paint)
            paint.shader = RadialGradient(w * .96f, h * .08f, w * .5f, Color.argb(50, 190, 170, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            canvas.drawRect(bounds, paint)
            paint.shader = null
            return
        }
        paint.shader = LinearGradient(0f, 0f, w, h,
            intArrayOf(Color.rgb(92, 58, 96), Color.rgb(46, 40, 78), Color.rgb(36, 62, 112)),
            floatArrayOf(0f, .46f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(bounds, paint)
        paint.shader = RadialGradient(w * .08f, h * .02f, w * .8f, Color.argb(120, 255, 150, 130), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        canvas.drawRect(bounds, paint)
        paint.shader = RadialGradient(w * .96f, h * .12f, w * .85f, Color.argb(110, 170, 130, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        canvas.drawRect(bounds, paint)
        paint.shader = RadialGradient(w * .2f, h * .96f, w * .9f, Color.argb(100, 90, 150, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        canvas.drawRect(bounds, paint)
        paint.shader = null
    }
    override fun setAlpha(alpha: Int) { }
    override fun setColorFilter(colorFilter: ColorFilter?) { }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.OPAQUE
}

/** Rings and a crisp power glyph; the surrounding view remains transparent. */
open class MobilePowerArtwork(private val accent: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    open var connected = false
        set(value) { field=value; invalidateSelf() }
    var statusText = ""
        set(value) { if(field!=value) { field=value;invalidateSelf() } }
    var elapsedText = ""
        set(value) { if(field!=value) { field=value;invalidateSelf() } }
    var workersText = ""
        set(value) { if(field!=value) { field=value;invalidateSelf() } }
    /** "[subscription] server" in use, drawn while connected when it fits. */
    var serverText = ""
        set(value) { if(field!=value) { field=value;invalidateSelf() } }
    var pressScale = 1f
        set(value) { field=value; invalidateSelf() }
    var captionSize = 0f
    open var connecting = false
    /** A remote or keyboard has no ripple to show where it stands: the ring says it. */
    open var focused = false
        set(value) { if (field != value) { field = value; invalidateSelf() } }
    override fun draw(canvas: Canvas) {
        val cx=bounds.exactCenterX(); val cy=bounds.exactCenterY()
        val r=minOf(bounds.width(),bounds.height())*.46f*pressScale
        if(focused) {
            paint.shader=null; paint.style=Paint.Style.STROKE; paint.strokeWidth=r*.045f; paint.color=MobilePalette.text
            canvas.drawCircle(cx,cy,r*1.06f,paint)
        }
        paint.style=Paint.Style.STROKE; paint.strokeWidth=r*.008f
        paint.shader=LinearGradient(cx-r,cy-r,cx+r,cy+r,androidx.core.graphics.ColorUtils.setAlphaComponent(accent,170),androidx.core.graphics.ColorUtils.setAlphaComponent(accent,80),Shader.TileMode.CLAMP)
        canvas.drawCircle(cx,cy,r,paint)
        paint.style=Paint.Style.FILL
        paint.shader=LinearGradient(cx,cy-r,cx,cy+r,MobilePalette.surface,MobilePalette.toolbar,Shader.TileMode.CLAMP)
        canvas.drawCircle(cx,cy,r*.83f,paint)
        paint.shader=RadialGradient(cx-r*.2f,cy-r*.3f,r*1.1f,
            intArrayOf(MobilePalette.surface,MobilePalette.surface,MobilePalette.toolbar),
            floatArrayOf(0f,.6f,1f),Shader.TileMode.CLAMP)
        canvas.drawCircle(cx,cy-r*.025f,r*.66f,paint)
        paint.shader=null
        paint.style=Paint.Style.STROKE; paint.strokeCap=Paint.Cap.ROUND
        paint.strokeWidth=r*.04f
        paint.color=if(connected) accent else MobilePalette.muted
        val glyph=r*.17f
        val glyphY=if(statusText.isNotEmpty()) cy-r*.2f else cy
        canvas.drawArc(RectF(cx-glyph,glyphY-glyph,cx+glyph,glyphY+glyph),-45f,270f,false,paint)
        canvas.drawLine(cx,glyphY-glyph*1.25f,cx,glyphY-glyph*.1f,paint)
        if(statusText.isNotEmpty()) {
            paint.style=Paint.Style.FILL
            paint.textAlign=Paint.Align.CENTER
            paint.textSize=if(captionSize>0f) captionSize else r*.112f
            val width=paint.measureText(statusText)
            if(width>r*1.55f) paint.textSize*=r*1.55f/width
            paint.typeface=Typeface.DEFAULT
            paint.color=MobilePalette.muted
            canvas.drawText(statusText,cx,cy+r*.17f,paint)
            paint.typeface=Typeface.DEFAULT_BOLD
            paint.color=MobilePalette.text
            if(connected) canvas.drawText(elapsedText,cx,cy+r*.39f,paint)
            if(workersText.isNotEmpty()) {
                paint.typeface=Typeface.DEFAULT
                paint.color=MobilePalette.muted
                canvas.drawText(workersText,cx,cy+(if(connected) r*.58f else r*.39f),paint)
            } else if(connected && serverText.isNotEmpty()) {
                paint.typeface=Typeface.DEFAULT
                paint.color=MobilePalette.muted
                paint.textSize*=.85f
                val line=android.text.TextUtils.ellipsize(serverText,android.text.TextPaint(paint),r*1.1f,android.text.TextUtils.TruncateAt.END).toString()
                canvas.drawText(line,cx,cy+r*.58f,paint)
            }
        }
    }
    override fun setAlpha(alpha: Int) { }
    override fun setColorFilter(colorFilter: ColorFilter?) { }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
