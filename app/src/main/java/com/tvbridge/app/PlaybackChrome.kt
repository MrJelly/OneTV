package com.tvbridge.app

import com.tvbridge.browserui.roundedRectPath

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.view.View
import android.widget.Button
import android.widget.SeekBar
import com.tvbridge.browserui.PlaybackButtonStyle
import com.tvbridge.browserui.PlaybackSpeedList

internal object PlaybackChrome {
    fun panel(view: View, top: Boolean = false) = PlaybackButtonStyle.barScrim(top)

    fun controlSurface(view: View, radius: Float) =
        PlaybackButtonStyle.popupBackground(NativeUi.scale(view.context), radius)

    fun buttonBackground(view: View, radius: Float, overPage: Boolean = false, activateAsFocused: Boolean = false) =
        PlaybackButtonStyle.buttonBackground(NativeUi.scale(view.context), radius, overPage, activateAsFocused)

    fun speedLabel(rate: Float) = PlaybackSpeedList.label(rate)

    fun speedList(context: Context, rates: List<Float>, current: Float, select: (Float) -> Unit): com.tvbridge.browserui.UnifiedList {
        val scale = NativeUi.scale(context)
        return PlaybackSpeedList.create(
            context,
            scale,
            rates,
            current,
            { _, focused, selected -> PlaybackButtonStyle.listRow(scale, 16f, focused, selected) },
            select
        ).apply {
            background = PlaybackButtonStyle.panelBackground(scale, 18f)
        }
    }

    fun button(context: Context, label: String, action: () -> Unit) = Button(context).apply {
        text = label
        isFocusableInTouchMode = true
        isAllCaps = false
        includeFontPadding = false
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        if (Build.VERSION.SDK_INT >= 21) {
            backgroundTintList = null
            stateListAnimator = null
            elevation = 0f
        }
        if (Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
        val padding = (28 * NativeUi.scale(context)).toInt()
        setPadding(padding, 0, padding, 0)
        NativeUi.textSize(this, 30f)
        maxLines = 1
        background = buttonBackground(this, 24f)
        setTextColor(Color.WHITE)
        NativeUi.touchClicks(this)
        isFocusableInTouchMode = true
        setOnClickListener { action() }
    }
}

internal class PlaybackSeekBar(context: Context) : SeekBar(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val track = android.graphics.Path()
    private val arc = RectF()

    init {
        thumb = null
        setThumbOffset(0)
    }

    override fun onDraw(canvas: Canvas) {
        val start = paddingLeft.toFloat()
        val end = (width - paddingRight).coerceAtLeast(paddingLeft).toFloat()
        val center = height / 2f
        val scale = NativeUi.scale(context)
        val radius = (4f * scale).coerceAtLeast(1f)
        val span = end - start
        val range = max.coerceAtLeast(1).toFloat()
        val head = start + span * (progress / range)
        fun drawTrack(right: Float, color: Int) {
            if (right <= start) return
            paint.color = color
            canvas.drawPath(roundedRectPath(start, center - radius, right, center + radius, radius, track, arc), paint)
        }
        drawTrack(end, if (isEnabled) 0x80ffffff.toInt() else 0x40ffffff)
        if (secondaryProgress > progress) drawTrack(start + span * (secondaryProgress / range), 0xbfffffff.toInt())
        paint.color = if (isEnabled) Color.WHITE else 0x80ffffff.toInt()
        drawTrack(head, paint.color)
        val active = isFocused || isActivated
        if (active && isEnabled) {
            paint.color = 0x3dffffff
            canvas.drawCircle(head, center, (20f * scale).coerceAtLeast(2f), paint)
            paint.color = Color.WHITE
        }
        canvas.drawCircle(head, center, ((if (active) 14f else 11f) * scale).coerceAtLeast(1f), paint)
    }
}
