package com.tvbridge.app

import com.tvbridge.browserui.roundedRectPath

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

class WheelProgressDrawable(context: Context) : Drawable() {
    private val scale = NativeUi.scale(context)
    private val dark = HomeAppearance.dark(context)
    private val trackFill = if (dark) 0x2effffff else 0x33000000
    private val fillColor = 0xccf5f1e8.toInt()
    private val borderColor = 0x55ffffff
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = android.graphics.Path()
    private val arc = RectF()
    override fun onLevelChange(level: Int): Boolean {
        invalidateSelf()
        return true
    }
    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val left = b.left.toFloat()
        val top = b.top.toFloat()
        val right = b.right.toFloat()
        val bottom = b.bottom.toFloat()
        val r = b.height() / 2f
        paint.style = Paint.Style.FILL
        paint.color = trackFill
        canvas.drawPath(roundedRectPath(left, top, right, bottom, r, path, arc), paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = scale
        paint.color = borderColor
        val inset = scale / 2
        canvas.drawPath(roundedRectPath(left + inset, top + inset, right - inset, bottom - inset, r, path, arc), paint)
        val frac = (level / 10000f).coerceIn(0f, 1f)
        if (frac > 0f) {
            val fillRight = left + (right - left) * frac
            paint.style = Paint.Style.FILL
            paint.color = fillColor
            canvas.save()
            canvas.clipRect(left, top, fillRight, bottom)
            canvas.drawPath(roundedRectPath(left, top, right, bottom, r, path, arc), paint)
            canvas.restore()
        }
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
