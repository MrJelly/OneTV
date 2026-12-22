package com.tvbridge.browserui

import android.content.Context
import android.graphics.drawable.Drawable
import android.view.View
import kotlin.math.abs

internal object PlaybackSpeedList {
    fun label(rate: Float) = rate.toString().removeSuffix(".0") + "X"

    fun create(
        context: Context,
        scale: Float,
        rates: List<Float>,
        current: Float,
        rowBackground: (View, Boolean, Boolean) -> Drawable?,
        select: (Float) -> Unit
    ): UnifiedList {
        val list = UnifiedList(
            context,
            scale,
            UnifiedList.Style(
                panelBackground = false,
                contentWidthDp = 116,
                rowBackground = { _, s, checked -> PlaybackButtonStyle.listRowStateList(s, 16f, current = checked) }
            )
        )
        list.setRows(
            rates.map { rate ->
                UnifiedList.Row(label(rate), checked = abs(rate - current) < 0.001f) { select(rate) }
            }
        )
        return list
    }
}
