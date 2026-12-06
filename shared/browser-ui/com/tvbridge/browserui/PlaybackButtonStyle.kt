package com.tvbridge.browserui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import kotlin.math.roundToInt

internal object PlaybackButtonStyle {
    const val DEEP_PANEL_COLOR = 0xe0101216.toInt()
    const val BUTTON_REST_COLOR = 0xb81c2028.toInt()
    const val ROW_REST_COLOR = 0x8c1c2028.toInt()
    const val ROW_FOCUS_COLOR = 0xd83a4250.toInt()
    const val PANEL_COLOR = 0xb222262d.toInt()

    fun resting(scale: Float, radius: Float, overPage: Boolean = false) = GradientDrawable().apply {
        cornerRadius = radius * scale
        setColor(PANEL_COLOR)
        setStroke((1.2f * scale).roundToInt().coerceAtLeast(1), 0x3dffffff)
    }

    fun focused(scale: Float, radius: Float) = GradientDrawable().apply {
        cornerRadius = radius * scale
        setColor(PANEL_COLOR)
        setStroke((1.8f * scale).roundToInt().coerceAtLeast(1), 0xd8ffffff.toInt())
    }

    fun selected(scale: Float, radius: Float) = GradientDrawable().apply {
        cornerRadius = radius * scale
        setColor(PANEL_COLOR)
        setStroke((2f * scale).roundToInt().coerceAtLeast(1), 0xff81c4d6.toInt())
    }

    fun buttonBackground(scale: Float, radius: Float, overPage: Boolean = false, activateAsFocused: Boolean = false) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), focused(scale, radius))
        addState(intArrayOf(android.R.attr.state_focused), focused(scale, radius))
        addState(intArrayOf(android.R.attr.state_selected), selected(scale, radius))
        if (overPage || activateAsFocused) {
            addState(intArrayOf(android.R.attr.state_activated), focused(scale, radius))
        }
        addState(intArrayOf(), resting(scale, radius, overPage))
    }

    fun barScrim(top: Boolean = false) = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        if (top) intArrayOf(DEEP_PANEL_COLOR, 0x90101216.toInt(), 0x00101216)
        else intArrayOf(0x00101216, 0xb0101216.toInt(), 0xe6101216.toInt())
    )

    fun popupBackground(scale: Float, radius: Float = 18f) = GradientDrawable().apply {
        cornerRadius = radius * scale
        setColor(PANEL_COLOR)
        setStroke((1.2f * scale).roundToInt().coerceAtLeast(1), 0x38ffffff)
    }

    fun panelBackground(scale: Float, radius: Float = 18f) = GradientDrawable().apply {
        cornerRadius = radius * scale
        setColor(PANEL_COLOR)
        setStroke((1.2f * scale).roundToInt().coerceAtLeast(1), 0x38ffffff)
    }

    fun panelBackgroundLegacy(scale: Float, radius: Float = 18f) = GradientDrawable().apply {
        cornerRadius = radius * scale
        setColor(BUTTON_REST_COLOR)
        setStroke((1.2f * scale).roundToInt().coerceAtLeast(1), 0x38ffffff)
    }

    fun checkMark() = object : Drawable() {
        override fun getIntrinsicWidth() = 24
        override fun getIntrinsicHeight() = 24
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.7f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }
        private val path = Path()
        override fun draw(canvas: Canvas) {
            canvas.save()
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
            path.reset()
            path.moveTo(5f, 12f)
            path.lineTo(10f, 17f)
            path.lineTo(20f, 7f)
            canvas.drawPath(path, paint)
            canvas.restore()
        }
        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }
        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    fun listRow(scale: Float, radius: Float = 16f, highlighted: Boolean = false, selected: Boolean = false) = GradientDrawable().apply {
        cornerRadius = radius * scale
        setColor(PANEL_COLOR)
        setStroke(
            ((if (highlighted) 1.8f else if (selected) 2f else 1.2f) * scale).roundToInt().coerceAtLeast(1),
            if (highlighted) 0xd8ffffff.toInt() else if (selected) 0xff81c4d6.toInt() else 0x2effffff
        )
    }

    fun listRowLegacy(scale: Float, radius: Float = 16f, highlighted: Boolean = false, selected: Boolean = false) = GradientDrawable().apply {
        cornerRadius = radius * scale
        setColor(if (highlighted) ROW_FOCUS_COLOR else ROW_REST_COLOR)
        setStroke(
            ((if (highlighted) 1.8f else if (selected) 2f else 1.2f) * scale).roundToInt().coerceAtLeast(1),
            if (highlighted) 0xd8ffffff.toInt() else if (selected) 0xff81c4d6.toInt() else 0x2effffff
        )
    }

    fun listRowStateList(scale: Float, radius: Float = 16f) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), listRow(scale, radius, highlighted = true))
        addState(intArrayOf(android.R.attr.state_focused), listRow(scale, radius, highlighted = true))
        addState(intArrayOf(android.R.attr.state_selected), listRow(scale, radius, highlighted = true))
        addState(intArrayOf(), listRow(scale, radius, highlighted = false))
    }

    fun listRowStateListLegacy(scale: Float, radius: Float = 16f) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), listRowLegacy(scale, radius, highlighted = true))
        addState(intArrayOf(android.R.attr.state_focused), listRowLegacy(scale, radius, highlighted = true))
        addState(intArrayOf(android.R.attr.state_selected), listRowLegacy(scale, radius, highlighted = true))
        addState(intArrayOf(), listRowLegacy(scale, radius, highlighted = false))
    }

    fun enableSingleTap(view: android.view.View) {
        view.isFocusableInTouchMode = true
        view.setOnTouchListener { target, event ->
            if (!target.isEnabled) return@setOnTouchListener false
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { target.isPressed = true; true }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (event.x < 0 || event.y < 0 || event.x >= target.width || event.y >= target.height) target.isPressed = false
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    val click = target.isPressed
                    target.isPressed = false
                    if (click) target.performClick()
                    true
                }
                android.view.MotionEvent.ACTION_CANCEL -> { target.isPressed = false; true }
                else -> false
            }
        }
    }
}
