package com.tvbridge.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import android.view.View

internal const val APP_TILE_CORNER_FRACTION = 0.245f

internal fun roundedRectPath(l:Float,t:Float,r:Float,b:Float,radius:Float,p:Path=Path(),arc:RectF=RectF()):Path{
    val rr=minOf(radius,(r-l)/2f,(b-t)/2f).coerceAtLeast(0f)
    p.reset()
    p.moveTo(l+rr,t)
    p.lineTo(r-rr,t)
    arc.set(r-2*rr,t,r,t+2*rr);p.arcTo(arc,-90f,90f)
    p.lineTo(r,b-rr)
    arc.set(r-2*rr,b-2*rr,r,b);p.arcTo(arc,0f,90f)
    p.lineTo(l+rr,b)
    arc.set(l,b-2*rr,l+2*rr,b);p.arcTo(arc,90f,90f)
    p.lineTo(l,t+rr)
    arc.set(l,t,l+2*rr,t+2*rr);p.arcTo(arc,180f,90f)
    p.close()
    return p
}

class AppTileView(context:Context):View(context) {
    private companion object {
        val RIM_COLORS = intArrayOf(0xa0ffffff.toInt(), 0x10ffffff, 0x10ffffff, 0x66ffffff)
        val RIM_STOPS = floatArrayOf(0f, 0.36f, 0.64f, 1f)
    }
    var title=""
    var role=""
    var sortKey=0
    var banner:Drawable?=null
    var icon:Drawable?=null
    var placeholderTint=0
    var tintTop=0xff3a3a3f.toInt()
    var tintBottom=0xff26262b.toInt()
    var badge=false
    var badgeIcon=false
    var glyph:Drawable?=null
    var focusHook:((Boolean)->Unit)?=null
    var focusAnimHook:(()->Unit)?=null
    var homeGridIndex = -1
    private var focusFrac=0f
    private var focusAnimator:android.animation.ValueAnimator?=null
    val focusFraction get()=focusFrac
    var plateFrac=1f
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()
    private val badgeClipPath = Path()
    private val innerIconClipPath = Path()
    private val plateBounds=RectF()
    private val rimRect = RectF()
    private val arcRect = RectF()
    private var glyphLabel = ""
    private var glyphLabelTitle: String? = null
    private var glyphLabelWidth = 0f
    private var glyphLabelTextSize = 0f
    private var rimRadius = 0f
    private var fallbackShader:LinearGradient?=null
    private var cachedW = 0
    private var cachedH = 0
    private var rimStroke = 1f
    private var glossShader: LinearGradient? = null
    private var bottomShader: LinearGradient? = null
    private var rimShader: LinearGradient? = null
    private var fillShader: LinearGradient? = null
    private var fillShaderKey = 0
    private val starDrawable by lazy { AppIcons.Vector("star") { Color.WHITE } }

    init {
        AppIconGlass.observe(this)
        isFocusable = true
        isFocusableInTouchMode = true
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            stateListAnimator = null
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    if (view.width > 0 && view.height > 0) {
                        outline.setRoundRect(0, 0, view.width, view.height, view.height * APP_TILE_CORNER_FRACTION)
                    }
                }
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        invalidate()
        focusHook?.invoke(focused)
        animateFocus(focused)
    }

    private fun animateFocus(focused: Boolean) {
        focusAnimator?.cancel()
        val target = if (focused) 1f else 0f
        if (focusFrac == target) {
            applyFocusFrac()
            return
        }
        val animator = focusAnimator ?: android.animation.ValueAnimator().also { created ->
            created.addUpdateListener {
                focusFrac = it.animatedValue as Float
                applyFocusFrac()
            }
            focusAnimator = created
        }
        if (focused) {
            animator.interpolator = android.view.animation.OvershootInterpolator(1.15f)
        } else {
            animator.interpolator = android.view.animation.DecelerateInterpolator()
        }
        animator.duration = if (focused) 190L else 140L
        animator.setFloatValues(focusFrac, target)
        animator.start()
    }

    private fun applyFocusFrac() {
        val f = focusFrac
        val s = if (homeGridIndex >= 0) 1f else 1f + 0.05f * f
        scaleX = s
        scaleY = s
        if (android.os.Build.VERSION.SDK_INT >= 21) translationZ = if (f > 0.01f) 16f * f else 0f
        invalidate()
        focusAnimHook?.invoke()
    }

    override fun onDetachedFromWindow() {
        focusAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    private val cornerRadius get() = height * APP_TILE_CORNER_FRACTION

    private fun ensureGeometry(w: Float, h: Float) {
        if (cachedW == width && cachedH == height) return
        cachedW = width
        cachedH = height
        plateBounds.set(0f,0f,w,h)
        fallbackShader=LinearGradient(0f,0f,0f,h,0xffaebfd0.toInt(),0xff71859a.toInt(),Shader.TileMode.CLAMP)
        val radius = cornerRadius

        roundedRectPath(0f, 0f, w, h, radius, clipPath, arcRect)

        rimStroke = (1.4f * resources.displayMetrics.density).coerceIn(1.5f, 3.2f)
        val rim = rimStroke / 2f
        rimRadius = (radius - rim).coerceAtLeast(0f)
        rimRect.set(rim, rim, w - rim, h - rim)

        val badgeSize = h * 0.62f
        val bl = w / 2f - badgeSize / 2f
        val bt = h * 0.50f - badgeSize / 2f
        roundedRectPath(bl, bt, bl + badgeSize, bt + badgeSize, badgeSize * 0.24f, badgeClipPath, arcRect)

        val iconSize = h * 0.56f
        val iconLeft = (w - iconSize) / 2f
        val iconTop = (h - iconSize) / 2f
        roundedRectPath(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize, iconSize * 0.08f, innerIconClipPath, arcRect)

        glossShader = LinearGradient(0f, 0f, 0f, h * 0.55f, 0x59ffffff, 0x00ffffff, Shader.TileMode.CLAMP)
        bottomShader = LinearGradient(0f, h, 0f, h * 0.5f, 0x30ffffff, 0x00ffffff, Shader.TileMode.CLAMP)
        rimShader = LinearGradient(
            0f, 0f, 0f, h,
            RIM_COLORS,
            RIM_STOPS,
            Shader.TileMode.CLAMP
        )
        fillShader = null
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        ensureGeometry(w, h)

        val useClipPath = android.os.Build.VERSION.SDK_INT < 21
        if (useClipPath) {
            canvas.save()
            canvas.clipPath(clipPath)
        }
        val art = banner
        val drawIconGlass = art == null || art is HomeFolderArtwork
        if (drawIconGlass) AppIconGlass.ready()?.let{canvas.drawBitmap(it,null,plateBounds,paint)}
        if (art != null) {
            val iw = art.intrinsicWidth.coerceAtLeast(1)
            val ih = art.intrinsicHeight.coerceAtLeast(1)
            val s = maxOf(w / iw, h / ih)
            val dw = iw * s
            val dh = ih * s
            art.setBounds(((w - dw) / 2).toInt(), ((h - dh) / 2).toInt(), ((w + dw) / 2).toInt(), ((h + dh) / 2).toInt())
            art.draw(canvas)
        } else {
            paint.style = Paint.Style.FILL
            val glyphArt = glyph
            if (glyphArt == null) {
                if(AppIconGlass.ready()!=null){
                } else if (placeholderTint != 0) {
                    paint.color = placeholderTint
                    canvas.drawRect(0f, 0f, w, h, paint)
                } else {
                    paint.shader = fallbackShader
                    canvas.drawRect(0f, 0f, w, h, paint)
                    paint.shader = null
                }
            } else {
                val key = (tintTop * 31 + tintBottom) * 31 + 1
                if (fillShader == null || fillShaderKey != key) {
                    fillShaderKey = key
                    fillShader = LinearGradient(0f, 0f, w * 0.4f, h, tintTop, tintBottom, Shader.TileMode.CLAMP)
                }
                paint.shader = fillShader
                canvas.drawRect(0f, 0f, w, h, paint)
                paint.shader = null
            }
            if (glyphArt != null) {
                val size = h * 0.87f
                val cx = w / 2f
                val cy = h * 0.40f
                glyphArt.setBounds((cx - size / 2).toInt(), (cy - size / 2).toInt(), (cx + size / 2).toInt(), (cy + size / 2).toInt())
                glyphArt.draw(canvas)
            } else icon?.let {
                val skipInnerClip = android.os.Build.VERSION.SDK_INT < 21
                if (badgeIcon) {
                    val size = h * 0.62f
                    val cx = w / 2f
                    val cy = h * 0.50f
                    canvas.save()
                    if (!skipInnerClip) canvas.clipPath(badgeClipPath)
                    val iw = it.intrinsicWidth.coerceAtLeast(1)
                    val ih = it.intrinsicHeight.coerceAtLeast(1)
                    val s = maxOf(size / iw, size / ih)
                    val dw = iw * s
                    val dh = ih * s
                    it.setBounds((cx - dw / 2).toInt(), (cy - dh / 2).toInt(), (cx + dw / 2).toInt(), (cy + dh / 2).toInt())
                    it.draw(canvas)
                    canvas.restore()
                } else {
                    val size = h * 0.56f
                    val cx = w / 2f
                    val cy = h * 0.50f
                    canvas.save()
                    if (!skipInnerClip) canvas.clipPath(innerIconClipPath)
                    it.setBounds((cx - size / 2).toInt(), (cy - size / 2).toInt(), (cx + size / 2).toInt(), (cy + size / 2).toInt())
                    it.draw(canvas)
                    canvas.restore()
                }
            }
        }
        if (art == null && glyph != null) {
            paint.color = Color.WHITE
            paint.textSize = maxOf(h * .15f, NativeUi.BODY_TEXT_SIZE * NativeUi.scale(context))
            paint.typeface = Typeface.DEFAULT_BOLD
            paint.setShadowLayer(h * .03f, 0f, h * .012f, 0x99000000.toInt())
            if (glyphLabelTitle != title || glyphLabelWidth != w || glyphLabelTextSize != paint.textSize) {
                glyphLabelTitle = title
                glyphLabelWidth = w
                glyphLabelTextSize = paint.textSize
                glyphLabel = TextUtils.ellipsize(title, paint, w * .88f, TextUtils.TruncateAt.END).toString()
            }
            canvas.drawText(glyphLabel, (w - paint.measureText(glyphLabel)) / 2f, h * .90f, paint)
            paint.clearShadowLayer()
        }

        if (drawIconGlass) {
            paint.style = Paint.Style.FILL
            paint.alpha = (255 * (0.70f + 0.30f * focusFrac)).toInt().coerceIn(0, 255)
            paint.shader = glossShader
            canvas.drawRect(0f, 0f, w, h, paint)
            paint.shader = bottomShader
            canvas.drawRect(0f, 0f, w, h, paint)
            paint.shader = null
        }

        if (useClipPath) canvas.restore()

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = rimStroke
        paint.color = Color.WHITE
        paint.shader = rimShader
        canvas.drawRoundRect(rimRect, rimRadius, rimRadius, paint)
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.alpha = 255

        if (badge) {
            val size = (h * 0.17f).toInt().coerceAtLeast(1)
            val margin = (h * 0.07f).toInt()
            starDrawable.setBounds(width - margin - size, margin, width - margin, margin + size)
            starDrawable.draw(canvas)
        }
    }
}
