package com.tvbridge.browserui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

internal object PlaybackSpeedList {
    fun label(rate: Float) = rate.toString().removeSuffix(".0") + "X"

    fun create(
        context: Context,
        scale: Float,
        rates: List<Float>,
        current: Float,
        rowBackground: (View, Boolean, Boolean) -> Drawable?,
        select: (Float) -> Unit
    ): LinearLayout {
        fun dp(value: Int) = (value * 2f * scale).roundToInt()
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val entries = rates.map { rate ->
            val currentRate = abs(rate - current) < 0.001f
            val title = TextView(context).apply {
                text = label(rate)
                includeFontPadding = false
                setTextSize(TypedValue.COMPLEX_UNIT_PX, 28f * scale)
                setTextColor(Color.WHITE)
                gravity = Gravity.START
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setTypeface(null, if (currentRate) Typeface.BOLD else Typeface.NORMAL)
            }
            val row = LinearLayout(context).apply {
                id = View.generateViewId()
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), 0, dp(10), 0)
                isFocusable = true
                isFocusableInTouchMode = true
                isSelected = currentRate
                contentDescription = if (currentRate) "${label(rate)}，当前倍速" else label(rate)
                background = rowBackground(this, false, false)
                if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
                setOnFocusChangeListener { _, focused ->
                    background = rowBackground(this, focused, false)
                    title.setTypeface(null, if (focused || currentRate) Typeface.BOLD else Typeface.NORMAL)
                }
                setOnKeyListener { _, key, _ ->
                    key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT
                }
                setOnClickListener { select(rate) }
                PlaybackButtonStyle.enableSingleTap(this)
            }
            row.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            if (currentRate) row.addView(ImageView(context).apply {
                setImageDrawable(PlaybackButtonStyle.checkMark())
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(8) })
            list.addView(row, LinearLayout.LayoutParams(dp(100), dp(40)))
            row
        }
        entries.forEachIndexed { index, row ->
            row.nextFocusUpId = entries[(index - 1).coerceAtLeast(0)].id
            row.nextFocusDownId = entries[(index + 1).coerceAtMost(entries.lastIndex)].id
        }
        return list
    }
}
