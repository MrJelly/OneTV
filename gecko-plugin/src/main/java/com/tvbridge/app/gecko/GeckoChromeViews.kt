package com.tvbridge.app.gecko

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.KeyEvent
import android.view.View

internal class GeckoCursorView(context: Context) : View(context) {
    var cx = -1f
    var cy = -1f
    private var awake = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private fun dp(n: Int) = (density * n).toInt()
    private val r = dp(11).toFloat()
    private val idle = Runnable { awake = false; invalidate() }

    fun wake() {
        awake = true
        bringToFront()
        invalidate()
        removeCallbacks(idle)
        postDelayed(idle, 3000L)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(idle)
        super.onDetachedFromWindow()
    }

    fun move(keyCode: Int, step: Float): Float {
        if (cx < 0f || cy < 0f) { cx = width / 2f; cy = height / 2f }
        var scroll = 0f
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> cx = (cx - step).coerceAtLeast(r)
            KeyEvent.KEYCODE_DPAD_RIGHT -> cx = (cx + step).coerceAtMost((width - r).coerceAtLeast(r))
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (cy <= r * 4f) scroll = 2.5f
                cy = (cy - step).coerceAtLeast(r)
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (cy >= height - r * 4f) scroll = -2.5f
                cy = (cy + step).coerceAtMost((height - r).coerceAtLeast(r))
            }
        }
        wake()
        return scroll
    }

    fun moveBy(dx: Float, dy: Float) {
        if (cx < 0f || cy < 0f) { cx = width / 2f; cy = height / 2f }
        cx = (cx + dx).coerceIn(0f, width.toFloat())
        cy = (cy + dy).coerceIn(0f, height.toFloat())
        wake()
    }

    override fun onDraw(canvas: Canvas) {
        if (!awake) return
        if (cx < 0f || cy < 0f) { cx = width / 2f; cy = height / 2f }
        paint.style = Paint.Style.FILL
        paint.color = 0x80000000.toInt()
        canvas.drawCircle(cx, cy, dp(11).toFloat(), paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(2).toFloat()
        paint.color = Color.WHITE
        canvas.drawCircle(cx, cy, dp(8).toFloat(), paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy, dp(2).toFloat(), paint)
    }
}

internal class GlassPlate(
    private val radiusUnits: Float,
    private val scale: Float,
    private val focused: Boolean = false,
    private val activated: Boolean = false,
    private val dense: Boolean = false,
    private val border: Boolean = true,
    private val brighterVideo: Boolean = false,
    private val fillAlpha: Int = -1
) : Drawable() {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glossPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rect = RectF()
    private val rimRect = RectF()
    private var topGloss: Shader? = null
    private var botGloss: Shader? = null
    private var rimShader: Shader? = null
    private var lastW = -1
    private var lastH = -1

    private fun ensureShaders() {
        val b = bounds
        if (b.width() == lastW && b.height() == lastH) return
        lastW = b.width()
        lastH = b.height()
        rect.set(b)
        val sel = focused || activated
        val stroke = (if (sel) 2.2f else 1.2f) * scale
        rimPaint.strokeWidth = stroke
        rimRect.set(rect)
        rimRect.inset(stroke / 2f, stroke / 2f)
        if (rect.width() > 0f && rect.height() > 0f) {
            topGloss = LinearGradient(0f, rect.top, 0f, rect.top + rect.height() * 0.45f, 0x12FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
            botGloss = LinearGradient(0f, rect.bottom, 0f, rect.top + rect.height() * 0.55f, 0x12FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
            rimShader = if (sel) {
                LinearGradient(
                    rect.left, rect.top, rect.left, rect.bottom,
                    intArrayOf(0xF2FFFFFF.toInt(), 0x99FFFFFF.toInt(), 0x99FFFFFF.toInt(), 0xF2FFFFFF.toInt()),
                    floatArrayOf(0f, 0.4f, 0.6f, 1f),
                    Shader.TileMode.CLAMP
                )
            } else {
                LinearGradient(
                    rect.left, rect.top, rect.left, rect.bottom,
                    intArrayOf(0x8CFFFFFF.toInt(), 0x14FFFFFF, 0x14FFFFFF, 0x57FFFFFF),
                    floatArrayOf(0f, 0.4f, 0.6f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
        }
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        ensureShaders()
        val r = (radiusUnits * scale).coerceAtMost(minOf(rect.width(), rect.height()) / 2f)
        if (fillAlpha != 0) {
            val alpha = (178 + if (dense) 22 else 0).coerceIn(0, 242)
            fillPaint.color = if (brighterVideo) Color.argb(alpha, 34, 38, 45) else Color.argb(alpha, 18, 20, 24)
            if (r > 0f) canvas.drawRoundRect(rect, r, r, fillPaint) else canvas.drawRect(rect, fillPaint)
            topGloss?.let {
                glossPaint.shader = it
                if (r > 0f) canvas.drawRoundRect(rect, r, r, glossPaint) else canvas.drawRect(rect, glossPaint)
            }
            botGloss?.let {
                glossPaint.shader = it
                if (r > 0f) canvas.drawRoundRect(rect, r, r, glossPaint) else canvas.drawRect(rect, glossPaint)
            }
            glossPaint.shader = null
        }
        if (focused || activated) {
            fillPaint.color = 0x36FFFFFF
            if (r > 0f) canvas.drawRoundRect(rect, r, r, fillPaint) else canvas.drawRect(rect, fillPaint)
        }
        if (radiusUnits > 0f && border && rimShader != null) {
            rimPaint.color = Color.WHITE
            rimPaint.shader = rimShader
            val rr = (r - rimPaint.strokeWidth / 2f).coerceAtLeast(0f)
            if (rr > 0f) canvas.drawRoundRect(rimRect, rr, rr, rimPaint) else canvas.drawRect(rimRect, rimPaint)
            rimPaint.shader = null
        }
    }

    override fun setAlpha(alpha: Int) { fillPaint.alpha = alpha; rimPaint.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { fillPaint.colorFilter = cf; rimPaint.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
