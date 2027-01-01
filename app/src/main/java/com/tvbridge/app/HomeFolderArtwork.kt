package com.tvbridge.app

import com.tvbridge.browserui.roundedRectPath

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.Drawable

internal class HomeFolderArtwork(previews: List<Drawable>) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val baked: Bitmap = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888).also { bmp ->
        val c = Canvas(bmp)
        val scale = 192f / 180f
        c.scale(scale, scale)
        val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val cellSheen = LinearGradient(0f, 0f, 0f, 46f * 0.55f, 0x59ffffff, 0x00ffffff, Shader.TileMode.CLAMP)
        val cellRim = LinearGradient(
            0f, 0f, 0f, 46f,
            intArrayOf(0xe6ffffff.toInt(), 0x40ffffff, 0x2effffff, 0x8cffffff.toInt()),
            floatArrayOf(0f, 0.4f, 0.6f, 1f),
            Shader.TileMode.CLAMP
        )
        val outline = roundedRectPath(0f, 0f, 46f, 46f, 10f)
        previews.take(9).forEachIndexed { index, art ->
            val fx = 13f + (index % 3) * 54f
            val fy = 13f + (index / 3) * 54f
            val cellSave = c.save()
            c.translate(fx, fy)
            cellPaint.style = Paint.Style.FILL
            cellPaint.shader = null
            cellPaint.color = 0x38ffffff
            c.drawPath(outline, cellPaint)
            art.setBounds(0, 0, 46, 46)
            val clipped = c.save()
            c.clipPath(outline)
            art.draw(c)
            cellPaint.style = Paint.Style.FILL
            cellPaint.shader = cellSheen
            c.drawRect(0f, 0f, 46f, 46f, cellPaint)
            cellPaint.shader = null
            c.restoreToCount(clipped)
            cellPaint.style = Paint.Style.STROKE
            cellPaint.strokeWidth = 1.6f
            cellPaint.shader = cellRim
            c.drawPath(outline, cellPaint)
            cellPaint.shader = null
            c.restoreToCount(cellSave)
        }
    }

    override fun draw(canvas: Canvas) {
        if (!baked.isRecycled) canvas.drawBitmap(baked, null, bounds, paint)
    }

    override fun getIntrinsicWidth() = 192
    override fun getIntrinsicHeight() = 192
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
