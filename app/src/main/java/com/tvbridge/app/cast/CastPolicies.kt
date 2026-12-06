package com.tvbridge.app.cast

import java.util.Collections
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

object VolumeMath {
    fun clampPercent(percent: Int): Int = percent.coerceIn(0, 100)

    fun mapPercentToSteps(percent: Int, maxSteps: Int): Int =
        Math.round(clampPercent(percent) * maxSteps / 100.0).toInt()
}

object SeekStepPolicy {
    private val LADDER_MS = longArrayOf(10_000L, 30_000L, 60_000L, 120_000L, 300_000L)

    fun stepFor(repeatCount: Int, forward: Boolean = true): Long {
        val magnitude = LADDER_MS[(repeatCount / 5).coerceIn(0, LADDER_MS.size - 1)]
        return if (forward) magnitude else -magnitude
    }
}

object TransportActions {
    fun forState(state: TransportState, hasMedia: Boolean, isLive: Boolean = false): String =
        when (state) {
            TransportState.PLAYING -> if (isLive) "Pause,Stop" else "Pause,Stop,Seek"
            TransportState.PAUSED_PLAYBACK -> if (isLive) "Play,Stop" else "Play,Stop,Seek"
            TransportState.TRANSITIONING -> "Stop"
            TransportState.STOPPED -> when {
                !hasMedia -> ""
                isLive -> "Play"
                else -> "Play,Seek"
            }
            TransportState.NO_MEDIA_PRESENT -> ""
        }
}

object PlaybackSpeedPolicy {
    const val DEFAULT_SPEED = 1.0f
    val STEPS: List<Float> = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

    fun nextSpeed(current: Float): Float {
        val index = STEPS.indexOfFirst { abs(it - current) < 0.001f }
        if (index < 0) return DEFAULT_SPEED
        return STEPS[(index + 1) % STEPS.size]
    }

    fun parseExplicitUpnpSpeed(raw: String?): Float? {
        val value = raw?.trim()?.toFloatOrNull() ?: return null
        if (abs(value - DEFAULT_SPEED) < 0.001f) return null
        return STEPS.firstOrNull { abs(it - value) < 0.001f }
    }

    fun formatUpnpSpeed(speed: Float): String {
        val scaled = round(speed * 100f).toInt()
        return when {
            scaled % 100 == 0 -> (scaled / 100).toString()
            scaled % 10 == 0 -> "%.1f".format(Locale.US, scaled / 100.0)
            else -> "%.2f".format(Locale.US, scaled / 100.0)
        }
    }
}

object MediaHttpHeaders {
    const val USER_AGENT: String =
        "Mozilla/5.0 (Linux; Android 9; TV) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0.0.0 Safari/537.36"

    fun forUri(uri: String?): Map<String, String> =
        if (uri != null && (uri.startsWith("http://", ignoreCase = true) || uri.startsWith("https://", ignoreCase = true))) {
            Collections.unmodifiableMap(linkedMapOf("User-Agent" to USER_AGENT, "Accept" to "*/*"))
        } else {
            emptyMap()
        }
}
