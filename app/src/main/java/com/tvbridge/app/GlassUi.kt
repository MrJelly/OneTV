package com.tvbridge.app

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.View
import java.lang.ref.WeakReference

object GlassUi {
    const val PANEL_RADIUS = 28f
    const val CHIP_RADIUS = 18f
    const val CIRCLE_RADIUS = 100f

    data class Frost(val bitmap: Bitmap, val width: Int, val height: Int, val left: Int = 0, val top: Int = 0)

    private fun tint(gain: Float, lift: Float) = ColorMatrixColorFilter(floatArrayOf(
        gain, 0f, 0f, 0f, lift, 0f, gain, 0f, 0f, lift,
        0f, 0f, gain, 0f, lift, 0f, 0f, 0f, 1f, 0f
    ))
    private val plateTintDark = tint(0.80f, 30f)
    private val plateTintLight = tint(0.85f, 40f)

    fun ink(context: Context, dark: Boolean = HomeAppearance.dark(context)) =
        if (dark) 0xffedf4fc.toInt() else 0xff263c50.toInt()

    fun muted(context: Context, dark: Boolean = HomeAppearance.dark(context)) =
        if (dark) 0xffbac8d8.toInt() else 0xff5e6c76.toInt()

    fun colors(context: Context, dark: Boolean = HomeAppearance.dark(context)) =
        ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(if (dark) 0xff9aa9b9.toInt() else 0xff83909d.toInt(), ink(context, dark))
        )

    fun activity(context: Context): Activity? {
        var c = context
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return c as? Activity
    }

    fun frost(b: Bitmap): Bitmap {
        val w = 320
        val h = (b.height * 320f / b.width).toInt().coerceIn(1, 320)
        val scaled = Bitmap.createScaledBitmap(b, w, h, true)
        val small = if(scaled===b)b.copy(Bitmap.Config.ARGB_8888,true) else scaled
        blurInPlace(small)
        return small
    }

    private fun blurPasses(px: IntArray, tmp: IntArray, w: Int, h: Int) {
        repeat(3) {
            pass(px, tmp, w, h, 7, horizontal = true)
            pass(tmp, px, w, h, 7, horizontal = false)
        }
    }

    private fun blurInPlace(bitmap: Bitmap) {
        val w = bitmap.width; val h = bitmap.height
        if (w < 2 || h < 2) return
        val px = IntArray(w * h)
        bitmap.getPixels(px, 0, w, 0, 0, w, h)
        val tmp = IntArray(px.size)
        blurPasses(px, tmp, w, h)
        bitmap.setPixels(px, 0, w, 0, 0, w, h)
        bitmap.setHasAlpha(px.any { it ushr 24 != 255 })
    }

    private fun pass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val lines = if (horizontal) h else w
        val len = if (horizontal) w else h
        val stride = if (horizontal) 1 else w
        val n = r * 2 + 1
        for (l in 0 until lines) {
            val base = if (horizontal) l * w else l
            var a = 0; var rr = 0; var g = 0; var b = 0
            for (k in -r..r) {
                val c = src[base + k.coerceIn(0, len - 1) * stride]
                a += c ushr 24; rr += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF
            }
            for (i in 0 until len) {
                val idx = base + i * stride
                dst[idx] = ((a / n) shl 24) or ((rr / n) shl 16) or ((g / n) shl 8) or (b / n)
                val old = src[base + (i - r).coerceIn(0, len - 1) * stride]
                val next = src[base + (i + r + 1).coerceIn(0, len - 1) * stride]
                a += (next ushr 24) - (old ushr 24)
                rr += ((next shr 16) and 0xFF) - ((old shr 16) and 0xFF)
                g += ((next shr 8) and 0xFF) - ((old shr 8) and 0xFF)
                b += (next and 0xFF) - (old and 0xFF)
            }
        }
    }

    private data class CachedWallpaperFrost(val key: String, val appearance: String, val frost: Frost)
    @Volatile private var cachedWallpaperFrost: CachedWallpaperFrost? = null
    private val wallpaperPending=mutableSetOf<String>()

    fun prewarmWallpaperFrost(context: Context) {
        val app = context.applicationContext
        val size = app.resources.displayMetrics
        val w = size.widthPixels.coerceAtLeast(1)
        val h = size.heightPixels.coerceAtLeast(1)
        val appearance = HomeAppearance.key(app)
        val key = "$appearance:$w:$h:0:0"
        if (cachedWallpaperFrost?.key == key) return
        val blurred = buildWallpaper(app, w, h, 0, 0)
        synchronized(this) {
            cachedWallpaperFrost = CachedWallpaperFrost(key, appearance, blurred)
        }
    }

    private fun wallpaper(context: Context): Frost {
        val size = context.resources.displayMetrics
        val root = activity(context)?.window?.decorView
        val w = root?.width?.takeIf { it > 0 } ?: size.widthPixels
        val h = root?.height?.takeIf { it > 0 } ?: size.heightPixels
        val point = IntArray(2)
        root?.getLocationOnScreen(point)
        val appearance=HomeAppearance.key(context)
        val key = "$appearance:$w:$h:${point[0]}:${point[1]}"
        cachedWallpaperFrost?.let { if (it.key == key) return it.frost }
        if(android.os.Looper.myLooper()==android.os.Looper.getMainLooper()){
            if(synchronized(this){wallpaperPending.add(key)}){
                val app=context.applicationContext
                val host=WeakReference(root)
                AppThreads.onIo(onRejected={synchronized(this){wallpaperPending.remove(key)}}){
                    val result=runCatching{buildWallpaper(app,w,h,point[0],point[1])}.getOrNull()
                    AppThreads.main.post{
                        synchronized(this){wallpaperPending.remove(key)}
                        if(result!=null&&HomeAppearance.key(app)==appearance){
                            synchronized(this){cachedWallpaperFrost=CachedWallpaperFrost(key,appearance,result)}
                            invalidateMaterials{it.usesWallpaperFrost(sceneFrostCache!=null)}
                            host.get()?.invalidate()
                        }
                    }
                }
            }
            return cachedWallpaperFrost?.frost?:staticFrost(context)
        }
        val blurred=buildWallpaper(context,w,h,point[0],point[1])
        synchronized(this) {
            cachedWallpaperFrost?.let { if (it.key == key) return it.frost }
            cachedWallpaperFrost = CachedWallpaperFrost(key, appearance, blurred)
            return blurred
        }
    }

    private fun buildWallpaper(context:Context,w:Int,h:Int,left:Int,top:Int):Frost{
        val targetH = (h * 320f / w).toInt().coerceAtLeast(1)
        val image = HomeAppearance.backdrop(context, 320, targetH, HomeAppearance.dark(context))
        return Frost(frost(image),w,h,left,top)
    }

    private var staticFrostBitmap: Bitmap? = null

    @Synchronized
    fun staticFrost(context: Context): Frost {
        if (staticFrostBitmap == null) {
            staticFrostBitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff2d4257.toInt()) }
        }
        val size = context.resources.displayMetrics
        val root = activity(context)?.window?.decorView
        val w = root?.width?.takeIf { it > 0 } ?: size.widthPixels
        val h = root?.height?.takeIf { it > 0 } ?: size.heightPixels
        return Frost(staticFrostBitmap!!, w, h, 0, 0)
    }

    fun snapshot(view: View, appearance: String): Frost {
        cachedWallpaperFrost?.let {
            if (it.appearance == appearance && it.frost.width == view.width && it.frost.height == view.height) return it.frost
        }
        val context = view.context
        return try {
            wallpaper(context)
        } catch (_: Exception) {
            staticFrost(context)
        }
    }

    private var sceneFrostCache: Frost? = null
    @Volatile private var sceneCaptureGen = 0
    @Volatile private var sceneCaptureRunning = false
    private var sceneBitmap: Bitmap? = null
    private var scenePx: IntArray? = null
    private var sceneTmp: IntArray? = null
    private val sceneMaterials = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Material, Boolean>())

    private fun registerSceneMaterial(material: Material) {
        synchronized(sceneMaterials) { sceneMaterials.add(material) }
    }

    private fun liveMaterials(): List<Material> {
        val all = synchronized(sceneMaterials) { sceneMaterials.toList() }
        val dead = all.filter { !it.targetAlive() }
        if (dead.isNotEmpty()) synchronized(sceneMaterials) { sceneMaterials.removeAll(dead.toSet()) }
        return all.filter { it.attached() }
    }

    private fun invalidateMaterials(match: (Material) -> Boolean) {
        liveMaterials().filter(match).forEach { it.invalidateSelf() }
    }

    fun invalidateScene() {
        synchronized(this) { sceneFrostCache = null; sceneCaptureGen++ }
        clearMaterialSamples()
    }

    private fun clearMaterialSamples(){
        val clear={liveMaterials().filter{it.usesFrost()}.forEach{it.clearSample()}}
        if(android.os.Looper.myLooper()==android.os.Looper.getMainLooper())clear() else AppThreads.main.post{clear()}
    }

    @Synchronized
    fun trimMemory() {
        sceneCaptureGen++
        sceneFrostCache = null
        cachedWallpaperFrost = null
        clearMaterialSamples()
        if (!sceneCaptureRunning) {
            sceneBitmap = null
            scenePx = null
            sceneTmp = null
        }
    }

    @Synchronized
    fun sceneFrost(context: Context): Frost {
        sceneFrostCache?.let { return it }
        return try { wallpaper(context) } catch (_: Exception) { staticFrost(context) }
    }

    fun prepareScene(context: Context) {
        val root = activity(context)?.window?.decorView ?: return
        val w = root.width.takeIf { it > 0 } ?: return
        val h = root.height.takeIf { it > 0 } ?: return
        val bw = (w / 10).coerceAtLeast(1); val bh = (h / 10).coerceAtLeast(1)
        val gen: Int
        val bitmap: Bitmap
        synchronized(this) {
            if (sceneCaptureRunning) return
            bitmap = try {
                sceneBitmap?.takeIf { it.width == bw && it.height == bh && !it.isRecycled }
                    ?: Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also { sceneBitmap = it }
            } catch (_: Throwable) {
                return
            }
            sceneCaptureRunning = true
            gen = sceneCaptureGen
        }
        val point = IntArray(2)
        try {
            root.getLocationOnScreen(point)
            if(android.os.Build.VERSION.SDK_INT>=26){
                val window=activity(context)!!.window
                AppThreads.onIo(onRejected={synchronized(this){sceneCaptureRunning=false}}){
                    try{
                        android.view.PixelCopy.request(window,bitmap,{result->
                            if(result==android.view.PixelCopy.SUCCESS)blurSceneCapture(bitmap,w,h,point,gen)
                            else synchronized(this){sceneCaptureRunning=false}
                        },AppThreads.main)
                    }catch(_:Throwable){synchronized(this){sceneCaptureRunning=false}}
                }
            }else{
                val canvas=android.graphics.Canvas(bitmap)
                canvas.scale(bw.toFloat()/w,bh.toFloat()/h)
                root.draw(canvas)
                blurSceneCapture(bitmap,w,h,point,gen)
            }
        } catch (_: Throwable) {
            synchronized(this) { sceneCaptureRunning = false }
            return
        }
    }

    private fun blurSceneCapture(bitmap:Bitmap,w:Int,h:Int,point:IntArray,gen:Int){
        val bw=bitmap.width;val bh=bitmap.height
        try {
            AppThreads.onIo(onRejected={synchronized(this){sceneCaptureRunning=false}}) {
                val frost = try {
                    val px=scenePx?.takeIf{it.size==bw*bh}?:IntArray(bw*bh).also{scenePx=it}
                    bitmap.getPixels(px,0,bw,0,0,bw,bh)
                    check(SceneFrame.hasContent(px))
                    val tmp = sceneTmp?.takeIf { it.size == px.size } ?: IntArray(px.size).also { sceneTmp = it }
                    blurPasses(px, tmp, bw, bh)
                    val out = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                    out.setPixels(px, 0, bw, 0, 0, bw, bh)
                    Frost(out, w, h, point[0], point[1])
                } catch (_: Throwable) {
                    null
                }
                AppThreads.main.post {
                    synchronized(this@GlassUi) { sceneCaptureRunning = false }
                    if (frost != null && gen == sceneCaptureGen) {
                        synchronized(this@GlassUi) { sceneFrostCache = frost }
                        invalidateMaterials { it.usesSceneFrost() }
                    }
                }
            }
        } catch (_: Throwable) {
            synchronized(this) { sceneCaptureRunning = false }
        }
    }

    private var videoMemoActivity: WeakReference<Activity>? = null
    private var videoMemoAt = 0L
    private var videoMemoValue = false

    fun video(context: Context): Boolean {
        val host = activity(context) ?: return computeVideo(context)
        val now = android.os.SystemClock.uptimeMillis()
        if (videoMemoActivity?.get() === host && now - videoMemoAt < 50) return videoMemoValue
        val value = computeVideo(context)
        videoMemoActivity = WeakReference(host)
        videoMemoAt = now
        videoMemoValue = value
        return value
    }

    private fun computeVideo(context: Context): Boolean {
        if (activity(context)?.javaClass?.name == "com.tvbridge.app.BrowserActivity") return false
        if (context.packageName == "com.tvbridge.engine") return true
        fun contains(view: View): Boolean {
            if (!view.isShown) return false
            if (view is android.view.SurfaceView || view is android.webkit.WebView) return true
            if (view is android.view.ViewGroup) {
                for (i in 0 until view.childCount) {
                    if (contains(view.getChildAt(i))) return true
                }
            }
            return false
        }
        return activity(context)?.window?.decorView?.let(::contains) ?: false
    }

    fun backdrop(view: View): Drawable = object : Drawable() {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val ready: () -> Unit = { view.invalidate() }
        override fun draw(canvas: Canvas) {
            val saved = canvas.save()
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            HomeAppearance.drawBackdrop(view.context, canvas, bounds.width(), bounds.height(), HomeAppearance.dark(view.context), paint, ready)
            canvas.restoreToCount(saved)
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
        @Deprecated("Legacy Drawable") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    fun surface(
        view: View,
        radius: Float = 24f,
        video: Boolean = video(view.context),
        dark: Boolean? = null,
        dense: Boolean = false,
        border: Boolean = true,
        scene: Boolean = false,
        plain: Boolean = false,
        nested: Boolean = false
    ): Drawable = Material(view, radius, video, dark, dense, border = border, scene = scene, plain = plain, nested = nested)

    fun homeGlass(view: View, radius: Float, screenLeft: Int? = null, screenTop: Int? = null): Drawable =
        Material(view, radius, false, true, false, homeGlass = true, screenLeft = screenLeft, screenTop = screenTop)

    fun dockGlass(view: View, radius: Float): Drawable =
        Material(view, radius, false, true, false, homeGlass = true, dock = true)

    fun sceneGlass(view: View, radius: Float, screenLeft: Int? = null, screenTop: Int? = null): Drawable =
        Material(view, radius, false, true, false, homeGlass = true, screenLeft = screenLeft, screenTop = screenTop, scene = true)

    fun settingsRow(view: View, video: Boolean = video(view.context), dark: Boolean? = null, heightPx: Int = NativeUi.settingsRowHeight(view.context)): Drawable =
        surface(view, 24f * heightPx / NativeUi.settingsRowHeight(view.context), video = video, dark = dark, plain = true, nested = !video)

    fun selectedBorder(view: View, radius: Float = 18f): Drawable {
        val scale = NativeUi.scale(view.context)
        fun borderDrawable(stroke: Float, strokeColor: Int, fillColor: Int) = GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = radius * scale
            if (stroke > 0f) setStroke(stroke.toInt(), strokeColor)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), borderDrawable(2.0f * scale, 0xf0ffffff.toInt(), 0x33ffffff))
            addState(intArrayOf(android.R.attr.state_focused), borderDrawable(2.0f * scale, 0xf0ffffff.toInt(), 0x33ffffff))
            addState(intArrayOf(android.R.attr.state_selected), borderDrawable(2.0f * scale, 0xf0ffffff.toInt(), 0x33ffffff))
            addState(intArrayOf(), borderDrawable(0f, 0x00000000, 0x00000000))
        }
    }

    object SmoothCorners {
        private const val SMOOTHING = 0.6f

        fun smoothRect(rect: RectF, radius: Float, bottomRadius: Float = radius, out: Path = Path()): Path {
            out.reset()
            if (radius <= 0f && bottomRadius <= 0f) {
                out.addRect(rect, Path.Direction.CW)
                return out
            }
            val budget = Math.min(rect.width(), rect.height()) / 2f
            if (budget <= 0f) {
                out.addRect(rect, Path.Direction.CW)
                return out
            }
            out.moveTo(rect.left + cornerP(radius, budget), rect.top)
            addCorner(out, radius, budget, rect.right, rect.top, 1f, 0f, 0f, 1f)
            addCorner(out, bottomRadius, budget, rect.right, rect.bottom, 0f, 1f, -1f, 0f)
            addCorner(out, bottomRadius, budget, rect.left, rect.bottom, -1f, 0f, 0f, -1f)
            addCorner(out, radius, budget, rect.left, rect.top, 0f, -1f, 1f, 0f)
            out.close()
            return out
        }

        private fun smoothing(radius: Float, budget: Float): Float {
            var s = SMOOTHING
            if (radius > 0f && (1f + s) * radius > budget) s = (budget / radius - 1f).coerceIn(0f, s)
            return s
        }

        private fun cornerP(radius: Float, budget: Float): Float {
            val r = Math.min(radius, budget).coerceAtLeast(0f)
            return Math.min((1f + smoothing(radius, budget)) * r, budget)
        }

        private fun addCorner(path: Path, radius: Float, budget: Float, vx: Float, vy: Float, ux: Float, uy: Float, wx: Float, wy: Float) {
            fun x(i: Float, j: Float) = vx + ux * i + wx * j
            fun y(i: Float, j: Float) = vy + uy * i + wy * j
            val s = smoothing(radius, budget)
            val r = Math.min(radius, budget).coerceAtLeast(0f)
            if (r <= 0f) {
                path.lineTo(vx, vy)
                return
            }
            val p = Math.min((1f + s) * r, budget)
            val arc = (Math.PI / 2.0 * (1.0 - s)).toFloat()
            val arcLen = Math.sin(arc / 2.0).toFloat() * r * Math.sqrt(2.0).toFloat()
            val alpha = (Math.PI.toFloat() / 2f - arc) / 2f
            val p3p4 = r * Math.tan(alpha / 2.0).toFloat()
            val beta = Math.PI.toFloat() / 4f * s
            val c = p3p4 * Math.cos(beta.toDouble()).toFloat()
            val d = c * Math.tan(beta.toDouble()).toFloat()
            val b = (p - arcLen - c - d) / 3f
            val a = 2f * b
            path.lineTo(x(-p, 0f), y(-p, 0f))
            path.cubicTo(x(-p + a, 0f), y(-p + a, 0f), x(-p + a + b, 0f), y(-p + a + b, 0f), x(-p + a + b + c, d), y(-p + a + b + c, d))
            val f0 = -Math.PI.toFloat() / 4f - arc / 2f
            val f1 = -Math.PI.toFloat() / 4f + arc / 2f
            val k = 4f / 3f * Math.tan(arc / 4.0).toFloat() * r
            val e0x = -r + r * Math.cos(f0.toDouble()).toFloat()
            val e0y = r + r * Math.sin(f0.toDouble()).toFloat()
            val e1x = -r + r * Math.cos(f1.toDouble()).toFloat()
            val e1y = r + r * Math.sin(f1.toDouble()).toFloat()
            path.cubicTo(
                x(e0x - k * Math.sin(f0.toDouble()).toFloat(), e0y + k * Math.cos(f0.toDouble()).toFloat()),
                y(e0x - k * Math.sin(f0.toDouble()).toFloat(), e0y + k * Math.cos(f0.toDouble()).toFloat()),
                x(e1x + k * Math.sin(f1.toDouble()).toFloat(), e1y - k * Math.cos(f1.toDouble()).toFloat()),
                y(e1x + k * Math.sin(f1.toDouble()).toFloat(), e1y - k * Math.cos(f1.toDouble()).toFloat()),
                x(e1x, e1y),
                y(e1x, e1y)
            )
            path.cubicTo(x(0f, p - a - b), y(0f, p - a - b), x(0f, p - a), y(0f, p - a), x(0f, p), y(0f, p))
        }
    }

    private class Material(
        view: View,
        private val radius: Float,
        private val video: Boolean,
        private val forceDark: Boolean?,
        private val dense: Boolean,
        private val border: Boolean = true,
        private val homeGlass: Boolean = false,
        private val screenLeft: Int? = null,
        private val screenTop: Int? = null,
        private val scene: Boolean = false,
        private val plain: Boolean = false,
        private val nested: Boolean = false,
        private val dock: Boolean = false
    ) : Drawable() {
        private var sampled: Bitmap? = null
        private var sampledShader: BitmapShader? = null
        fun clearSample(){sampled=null;sampledShader=null;paint.shader=null;invalidateSelf()}
        fun targetAlive() = target.get() != null
        fun attached() = target.get()?.isAttachedToWindow == true
        fun usesFrost() = !video && !nested
        fun usesSceneFrost() = usesFrost() && scene
        fun usesWallpaperFrost(sceneCached: Boolean) = usesFrost() && !(scene && sceneCached)
        private val placement = Matrix()
        private val target = WeakReference(view)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val rect = RectF()
        private val point = IntArray(2)
        private var isSelected = false
        private fun selected() = isSelected
        private val path = Path()
        private val edgePath = Path()
        private val edgeRect = RectF()
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private var geometryDirty = true
        private var geometryScale = -1f
        private var geometryDark: Boolean? = null
        private var nestedFill = Color.TRANSPARENT
        private var topHighlight: Shader? = null
        private var dockTint: Shader? = null
        private var bottomHighlight: Shader? = null

        init { registerSceneMaterial(this) }

        override fun onBoundsChange(bounds: Rect) { geometryDirty = true }

        private fun geometry(scale: Float, dark: Boolean) {
            if (!geometryDirty && geometryScale == scale && geometryDark == dark) return
            geometryDirty = false; geometryScale = scale; geometryDark = dark
            rect.set(bounds)
            val corner = radius * scale
            SmoothCorners.smoothRect(rect, corner, corner, path)
            dockTint = if (dock && rect.height() > 0f) LinearGradient(
                0f, rect.top, 0f, rect.bottom, intArrayOf(0x18ffffff, 0x04ffffff, 0x00ffffff),
                floatArrayOf(0f, .55f, 1f), Shader.TileMode.CLAMP
            ) else null
            val useNested = nested && !video
            val rimWidth = (if(homeGlass) 2.4f else if (scene) 2.0f else if (useNested && selected()) 2.0f else if (selected() && !plain) 2.2f else if (selected()) 1.8f else 1.2f) * scale
            rimPaint.strokeWidth = if (useNested) rimWidth * 2f else rimWidth
            if (useNested) {
                nestedFill = when {
                    !selected() -> Color.TRANSPARENT
                    dark -> 0x30ffffff
                    else -> 0x66ffffff
                }
                rimPaint.shader = null
                rimPaint.color = if (dark) {
                    if (selected()) 0xb0ffffff.toInt() else 0x32ffffff
                } else {
                    if (selected()) 0x68263c50 else 0x28263c50
                }
                topHighlight = null
                bottomHighlight = null
            } else if (plain) {
                nestedFill = Color.TRANSPARENT
                rimPaint.shader = null
                rimPaint.color = Color.argb(if (selected()) 178 else 56, 255, 255, 255)
                topHighlight = null
                bottomHighlight = null
            } else {
                nestedFill = Color.TRANSPARENT
                rimPaint.color = Color.WHITE
                rimPaint.shader = if (selected()) LinearGradient(rect.left,rect.top,rect.left,rect.bottom,
                    intArrayOf(0xf2ffffff.toInt(),0x99ffffff.toInt(),0x99ffffff.toInt(),0xf2ffffff.toInt()),
                    floatArrayOf(0f,.4f,.6f,1f),Shader.TileMode.CLAMP)
                else LinearGradient(rect.left,rect.top,rect.left,rect.bottom,
                    intArrayOf(0x8cffffff.toInt(),0x14ffffff,0x14ffffff,0x57ffffff),
                    floatArrayOf(0f,.4f,.6f,1f),Shader.TileMode.CLAMP)
                if (rect.width() > 0 && rect.height() > 0) {
                    topHighlight = LinearGradient(0f, rect.top, 0f, rect.top+rect.height()*0.45f, 0x12ffffff, 0x00ffffff, Shader.TileMode.CLAMP)
                    bottomHighlight = LinearGradient(0f, rect.bottom, 0f, rect.top+rect.height()*0.55f, 0x12ffffff, 0x00ffffff, Shader.TileMode.CLAMP)
                }
            }
            edgeRect.set(rect); edgeRect.inset(rimWidth / 2f, rimWidth / 2f)
            val edgeCorner = (corner - rimWidth / 2f).coerceAtLeast(0f)
            SmoothCorners.smoothRect(edgeRect, edgeCorner, edgeCorner, edgePath)
        }

        override fun isStateful() = true

        override fun onStateChange(state: IntArray): Boolean {
            val sel = state.any {
                it == android.R.attr.state_focused || it == android.R.attr.state_pressed ||
                    it == android.R.attr.state_selected
            }
            if (sel != isSelected) {
                isSelected = sel
                geometryDirty = true
                invalidateSelf()
                return true
            }
            return false
        }

        private fun frostSource(context:Context):Frost{
            if(scene)return sceneFrost(context)
            return try{wallpaper(context)}catch(_:Exception){staticFrost(context)}
        }

        private fun drawHomeGlass(canvas:Canvas,view:View){
            val source=try{frostSource(view.context)}catch(_:Exception){staticFrost(view.context)}
            view.getLocationOnScreen(point)
            val x=(screenLeft ?: (point[0]+(view.width*(view.scaleX-1f)/2f-view.translationX).toInt()))-source.left
            val y=(screenTop ?: (point[1]+(view.height*(view.scaleY-1f)/2f-view.translationY).toInt()))-source.top
            if (sampled !== source.bitmap) {
                sampled = source.bitmap
                sampledShader = BitmapShader(source.bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            }
            placement.setScale(source.width.toFloat() / source.bitmap.width, source.height.toFloat() / source.bitmap.height)
            placement.postTranslate(rect.left - x, rect.top - y)
            sampledShader?.setLocalMatrix(placement)
            paint.alpha = 255
            paint.shader = sampledShader
            paint.colorFilter = plateTintDark
            canvas.drawPath(path, paint)
            paint.colorFilter = null
            paint.shader = dockTint ?: topHighlight
            canvas.drawPath(path, paint)
            paint.shader = null
            canvas.drawPath(edgePath, rimPaint)
        }

        override fun draw(canvas: Canvas) {
            val view = target.get() ?: return
            val dark = forceDark ?: HomeAppearance.dark(view.context)
            val scale = NativeUi.scale(view.context)
            geometry(scale, dark)
            if (rect.width() <= 0 || rect.height() <= 0) return

            if (nested && !video) {
                val saved = canvas.save()
                canvas.clipPath(path)
                paint.style = Paint.Style.FILL
                paint.colorFilter = null
                paint.shader = null
                paint.color = nestedFill
                if (nestedFill != Color.TRANSPARENT) canvas.drawRect(rect, paint)
                if (radius > 0 && border) canvas.drawPath(path, rimPaint)
                canvas.restoreToCount(saved)
                return
            }
            if(homeGlass){drawHomeGlass(canvas,view);return}
            val saved = canvas.save()
            canvas.clipPath(path)

            if (video) {
                paint.style = Paint.Style.FILL
                paint.shader = null
                paint.colorFilter = null
                val alpha = ((if (dark) 212 else 205) + (if (dense) 16 else 0)).coerceIn(0, 244)
                paint.color = when {
                    dark -> Color.argb(alpha, 16, 18, 22)
                    else -> Color.argb(alpha, 233, 237, 240)
                }
                canvas.drawRect(rect, paint)
            } else {
                val source = frostSource(view.context)
                view.getLocationOnScreen(point)
                if (sampled !== source.bitmap) {
                    sampled = source.bitmap
                    sampledShader = BitmapShader(source.bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                }
                placement.setScale(source.width.toFloat() / source.bitmap.width, source.height.toFloat() / source.bitmap.height)
                placement.postTranslate((source.left - point[0]).toFloat(), (source.top - point[1]).toFloat())
                sampledShader!!.setLocalMatrix(placement)
                paint.shader = sampledShader
                paint.colorFilter = if (scene) null else if(dark)plateTintDark else plateTintLight
                paint.alpha = 255
                canvas.drawRect(rect, paint)
                paint.shader = null
                paint.colorFilter = null

                if (dense) {
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb(18, if (dark) 0 else 255, if (dark) 0 else 255, if (dark) 0 else 255)
                    canvas.drawRect(rect, paint)
                }
            }

            if (!nested && !plain) {
                paint.style = Paint.Style.FILL
                paint.shader = topHighlight
                canvas.drawRect(rect, paint)
                paint.shader = bottomHighlight
                canvas.drawRect(rect, paint)
                paint.shader = null
            }

            if (!nested && selected()) {
                paint.style = Paint.Style.FILL
                paint.color = if (dark) 0x36ffffff else 0x42ffffff
                canvas.drawRect(rect, paint)
            }

            canvas.restoreToCount(saved)

            if (radius <= 0 || !border) return

            canvas.drawPath(edgePath, rimPaint)
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(filter: ColorFilter?) {}
        @Deprecated("Legacy Drawable") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
