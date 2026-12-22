package com.tvbridge.browserui

import android.app.Activity
import kotlin.math.roundToInt

class BrowserToolbarMetrics(activity: Activity) {
    private val metrics = activity.resources.displayMetrics
    private val buttonPx = buttonPx(metrics.widthPixels, metrics.heightPixels)

    fun px(units: Int): Int = (buttonPx * units / 40f).roundToInt().coerceAtLeast(1)

    companion object {
        fun buttonPx(widthPixels: Int, heightPixels: Int): Float {
            val width = widthPixels.coerceAtLeast(1).toFloat()
            val scaled = minOf(widthPixels, heightPixels) * 80f / 1080f
            return scaled.coerceIn(width / 25f, width / 16f)
        }
    }
}
