package com.tvbridge.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.Matrix
import android.graphics.PorterDuff
import android.graphics.drawable.BitmapDrawable
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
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
        private class Rim(val side: Int, val stroke: Float, val shader: BitmapShader)
        private var rim: Rim? = null
        val RIM_COLORS = intArrayOf(0xa0ffffff.toInt(), 0x10ffffff, 0x10ffffff, 0x66ffffff)
        val RIM_STOPS = floatArrayOf(0f, 0.36f, 0.64f, 1f)
    }
    var title=""
    var role=""
    var banner:Drawable?=null
        set(value) {
            if (field === value) return
            field = value
            combined = null
            invalidate()
        }
    var artEntry:LauncherApps.Entry?=null
    var preview:List<Pair<String,LauncherApps.Entry?>>?=null
    var placeholderTint=0
    var tintTop=0xff3a3a3f.toInt()
    var focusHook:((Boolean)->Unit)?=null
    var focusAnimHook:(()->Unit)?=null
    var homeGridIndex = -1
    private var focusFrac=0f
    private var focusAnimator:android.animation.ValueAnimator?=null
    val focusFraction get()=focusFrac
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()
    private val plateBounds=RectF()
    private val rimRect = RectF()
    private val arcRect = RectF()
    private var rimRadius = 0f
    private var fallbackShader:LinearGradient?=null
    private var cachedW = 0
    private var cachedH = 0
    private var rimStroke = 1f
    private var glossShader: LinearGradient? = null
    private var bottomShader: LinearGradient? = null
    private var combined: Shader? = null
    private var rimShader: LinearGradient? = null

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
        if (banner == null || banner is HomeFolderArtwork) invalidate()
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
        if (homeGridIndex < 0 && android.os.Build.VERSION.SDK_INT >= 21) translationZ = if (f > 0.01f) 16f * f else 0f
        if (banner == null || banner is HomeFolderArtwork) invalidate()
        focusAnimHook?.invoke()
    }

    override fun onDetachedFromWindow() {
        focusAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    private val cornerRadius get() = height * APP_TILE_CORNER_FRACTION

    private fun ensureGeometry(w: Float, h: Float) {
        if (cachedW == width && cachedH == height) return
        combined = null
        cachedW = width
        cachedH = height
        plateBounds.set(0f,0f,w,h)
        fallbackShader=LinearGradient(0f,0f,0f,h,0xffaebfd0.toInt(),0xff71859a.toInt(),Shader.TileMode.CLAMP)
        val radius = cornerRadius

        if (android.os.Build.VERSION.SDK_INT < 21) roundedRectPath(0f, 0f, w, h, radius, clipPath, arcRect)

        rimStroke = (1.4f * resources.displayMetrics.density).coerceIn(1.5f, 3.2f)
        val rim = rimStroke / 2f
        rimRadius = (radius - rim).coerceAtLeast(0f)
        rimRect.set(rim, rim, w - rim, h - rim)

        glossShader = LinearGradient(0f, 0f, 0f, h * 0.55f, 0x59ffffff, 0x00ffffff, Shader.TileMode.CLAMP)
        bottomShader = LinearGradient(0f, h, 0f, h * 0.5f, 0x30ffffff, 0x00ffffff, Shader.TileMode.CLAMP)
        rimShader = LinearGradient(
            0f, 0f, 0f, h,
            RIM_COLORS,
            RIM_STOPS,
            Shader.TileMode.CLAMP
        )
    }

    private fun flatIcon(): Bitmap? {
        if (android.os.Build.VERSION.SDK_INT < 28 || homeGridIndex < 0 || !isHardwareAccelerated ||
            width != height || width !in 1..384) return null
        val icon = banner as? BitmapDrawable ?: return null
        return icon.bitmap?.takeIf { it.width == it.height && icon.alpha == 255 && icon.colorFilter == null }
    }

    override fun hasOverlappingRendering() = flatIcon() == null

    private fun withRim(bitmap: Bitmap): Shader {
        combined?.let { return it }
        val clamp = Shader.TileMode.CLAMP
        val edge = rim?.takeIf { it.side == width && it.stroke == rimStroke } ?: run {
            val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = rimStroke
                shader = rimShader
            }
            Canvas(image).drawRoundRect(rimRect, rimRadius, rimRadius, pen)
            Rim(width, rimStroke, BitmapShader(image, clamp, clamp)).also { rim = it }
        }
        val icon = BitmapShader(bitmap, clamp, clamp)
        val scale = width.toFloat() / bitmap.width
        icon.setLocalMatrix(Matrix().apply { setScale(scale, scale) })
        return ComposeShader(icon, edge.shader, PorterDuff.Mode.SRC_OVER).also { combined = it }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        ensureGeometry(w, h)

        if (canvas.isHardwareAccelerated) flatIcon()?.let {
            paint.isFilterBitmap = true
            paint.shader = withRim(it)
            canvas.drawRect(plateBounds, paint)
            paint.shader = null
            return
        }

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
        } else if (AppIconGlass.ready() == null) {
            paint.style = Paint.Style.FILL
            if (placeholderTint != 0) paint.color = placeholderTint else paint.shader = fallbackShader
            canvas.drawRect(0f, 0f, w, h, paint)
            paint.shader = null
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

    }
}
