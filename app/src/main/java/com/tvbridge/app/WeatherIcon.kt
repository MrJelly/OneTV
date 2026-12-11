package com.tvbridge.app

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

internal class WeatherIcon(type: String) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.65f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    var color: Int
        get() = paint.color
        set(value) { paint.color = value }

    private val glyph = Path().apply {
        fun line(x: Float, y: Float, endX: Float, endY: Float) {
            moveTo(x, y)
            lineTo(endX, endY)
        }
        fun cloud() {
            moveTo(7f, 16f)
            cubicTo(1.6f, 16f, 1.2f, 8f, 7f, 8f)
            cubicTo(8f, 2f, 16.8f, 1.3f, 18.5f, 7.8f)
            cubicTo(24f, 7.6f, 24.4f, 16f, 19f, 16f)
            close()
        }

        when (type) {
            "sun" -> {
                addCircle(12f, 12f, 4.4f, Path.Direction.CW)
                for (i in 0 until 8) {
                    val angle = Math.PI * i / 4
                    val dx = kotlin.math.cos(angle).toFloat()
                    val dy = kotlin.math.sin(angle).toFloat()
                    line(12f + dx * 7f, 12f + dy * 7f, 12f + dx * 10f, 12f + dy * 10f)
                }
            }
            "moon" -> {
                moveTo(20.8f, 14.3f)
                cubicTo(18.8f, 23f, 6.8f, 23.4f, 3.8f, 15.4f)
                cubicTo(1.7f, 9.5f, 5.7f, 4.1f, 11f, 3f)
                cubicTo(8.4f, 9.9f, 14.4f, 16.4f, 20.8f, 14.3f)
                close()
            }
            "partly" -> {
                moveTo(4f, 11f)
                cubicTo(3f, 7.3f, 7f, 4.7f, 10f, 6.3f)
                line(6f, 3.6f, 5.4f, 2f)
                line(2.7f, 6f, 1.4f, 5.1f)
                moveTo(7.5f, 20f)
                cubicTo(2f, 20f, 2f, 13f, 7.5f, 13f)
                cubicTo(8.5f, 7.1f, 17.2f, 7.1f, 18.5f, 13f)
                cubicTo(23.9f, 13f, 24f, 20f, 18.5f, 20f)
                close()
            }
            else -> {
                cloud()
                when (type) {
                    "fog" -> {
                        line(4f, 19f, 20f, 19f)
                        line(7f, 22f, 17f, 22f)
                    }
                    "rain" -> {
                        for (x in listOf(7f, 12f, 17f)) line(x, 19f, x - 1.2f, 22f)
                    }
                    "snow" -> {
                        for (x in listOf(7f, 12f, 17f)) addCircle(x, 20.5f, .35f, Path.Direction.CW)
                    }
                    "storm" -> {
                        moveTo(13f, 16f)
                        lineTo(10f, 20f)
                        lineTo(14f, 20f)
                        lineTo(11.5f, 23f)
                    }
                }
            }
        }
    }

    private val verticalOffset = RectF().let {
        glyph.computeBounds(it, true)
        12f - it.centerY()
    }

    override fun draw(canvas: Canvas) {
        val saved = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
        canvas.translate(0f, verticalOffset)
        if (bounds.width() > 0) canvas.drawPath(glyph, paint)
        canvas.restoreToCount(saved)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
