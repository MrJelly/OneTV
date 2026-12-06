package com.tvbridge.app.cast

import kotlin.math.abs

object OsdFormatter {

    fun formatSeekDelta(deltaMs: Long): String {
        val sign = if (deltaMs >= 0) "+" else "-"
        val totalSec = abs(deltaMs) / 1000L
        return if (totalSec < 60L) {
            "$sign${totalSec}s"
        } else {
            val min = totalSec / 60L
            val sec = totalSec % 60L
            "$sign%d:%02d".format(java.util.Locale.US, min, sec)
        }
    }

    fun formatClock(ms: Long): String {
        val totalSec = ms.coerceAtLeast(0L) / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) {
            "%d:%02d:%02d".format(java.util.Locale.US, h, m, s)
        } else {
            "%02d:%02d".format(java.util.Locale.US, m, s)
        }
    }

    fun progressPermille(positionMs: Long, durationMs: Long): Int {
        if (durationMs <= 0L) return 0
        val ratio = (positionMs.coerceAtLeast(0L) * 1000L) / durationMs
        return ratio.toInt().coerceIn(0, 1000)
    }

    fun formatSpeed(speed: Float): String {
        val scaled = kotlin.math.round(speed * 100f).toInt()
        return if (scaled % 10 == 0) {
            "%.1fx".format(java.util.Locale.US, scaled / 100.0)
        } else {
            "%.2fx".format(java.util.Locale.US, scaled / 100.0)
        }
    }
}
