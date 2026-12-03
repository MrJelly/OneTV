package com.tvbridge.browserui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint

fun drawBrowserCursor(canvas: Canvas, paint: Paint, x: Float, y: Float, density: Float) {
    paint.style = Paint.Style.FILL
    paint.color = 0x80000000.toInt()
    canvas.drawCircle(x, y, (11 * density).toInt().toFloat(), paint)
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = (2 * density).toInt().toFloat()
    paint.color = Color.WHITE
    canvas.drawCircle(x, y, (8 * density).toInt().toFloat(), paint)
    paint.style = Paint.Style.FILL
    canvas.drawCircle(x, y, (2 * density).toInt().toFloat(), paint)
}
