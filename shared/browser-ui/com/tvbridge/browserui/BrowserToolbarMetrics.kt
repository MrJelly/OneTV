package com.tvbridge.browserui

import android.app.Activity
import android.graphics.Point
import android.os.Build
import kotlin.math.roundToInt

class BrowserToolbarMetrics(activity: Activity) {
    private val buttonPx: Float

    init {
        val size = if (Build.VERSION.SDK_INT >= 30) {
            val bounds = activity.windowManager.currentWindowMetrics.bounds
            Point(bounds.width(), bounds.height())
        } else {
            @Suppress("DEPRECATION")
            Point().also { activity.windowManager.defaultDisplay.getRealSize(it) }
        }
        val width = size.x.coerceAtLeast(1).toFloat()
        val scaled = minOf(size.x, size.y) * 80f / 1080f
        buttonPx = scaled.coerceIn(width / 25f, width / 16f)
    }

    fun px(units: Int): Int = (buttonPx * units / 40f).roundToInt().coerceAtLeast(1)
}
