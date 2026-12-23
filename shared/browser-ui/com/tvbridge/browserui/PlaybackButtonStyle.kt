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
    const val ROW_FILL_COLOR = 0x4b22262d
    const val ROW_FOCUS_FILL_COLOR = 0x6e22262d
    const val PANEL_COLOR = 0xb222262d.toInt()
    const val FOCUS_STROKE_COLOR = 0xd8ffffff.toInt()
    const val CURRENT_STROKE_COLOR = 0xff81c4d6.toInt()
    const val REST_STROKE_COLOR = 0x2effffff

    fun listRowStrokeColor(highlighted: Boolean, selected: Boolean) =
        if (highlighted) FOCUS_STROKE_COLOR else if (selected) CURRENT_STROKE_COLOR else REST_STROKE_COLOR

    fun resting(scale: Float, radius: Float, overPage: Boolean = false) = GradientDrawable().apply {
        cornerRadius = radius * scale
        setColor(PANEL_COLOR)
        setStroke((1.2f * scale).roundToInt().coerceAtLeast(1), 0x3dffffff)
    }

    fun focused(scale: Float, radius: Float) = GradientDrawable().apply {
        cornerRadius = radius * scale
        setColor(PANEL_COLOR)
        setStroke((1.8f * scale).roundToInt().coerceAtLeast(1), FOCUS_STROKE_COLOR)
    }

    fun selected(scale: Float, radius: Float) = GradientDrawable().apply {
        cornerRadius = radius * scale
        setColor(PANEL_COLOR)
        setStroke((2f * scale).roundToInt().coerceAtLeast(1), CURRENT_STROKE_COLOR)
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
        setColor(if (highlighted) ROW_FOCUS_FILL_COLOR else ROW_FILL_COLOR)
        setStroke(
            ((if (highlighted) 1.8f else if (selected) 2f else 1.2f) * scale).roundToInt().coerceAtLeast(1),
            listRowStrokeColor(highlighted, selected)
        )
    }

    fun listRowLegacy(scale: Float, radius: Float = 16f, highlighted: Boolean = false, selected: Boolean = false) = GradientDrawable().apply {
        cornerRadius = radius * scale
        setColor(if (highlighted) ROW_FOCUS_FILL_COLOR else ROW_FILL_COLOR)
        setStroke(
            ((if (highlighted) 1.8f else if (selected) 2f else 1.2f) * scale).roundToInt().coerceAtLeast(1),
            listRowStrokeColor(highlighted, selected)
        )
    }

    fun listRowStateList(scale: Float, radius: Float = 16f, current: Boolean = false, selectedHighlights: Boolean = true) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), listRow(scale, radius, highlighted = true, selected = current))
        addState(intArrayOf(android.R.attr.state_focused), listRow(scale, radius, highlighted = true, selected = current))
        if (selectedHighlights) addState(intArrayOf(android.R.attr.state_selected), listRow(scale, radius, highlighted = true, selected = current))
        addState(intArrayOf(), listRow(scale, radius, selected = current))
    }

    fun listRowStateListLegacy(scale: Float, radius: Float = 16f, current: Boolean = false) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), listRowLegacy(scale, radius, highlighted = true, selected = current))
        addState(intArrayOf(android.R.attr.state_focused), listRowLegacy(scale, radius, highlighted = true, selected = current))
        addState(intArrayOf(android.R.attr.state_selected), listRowLegacy(scale, radius, highlighted = true, selected = current))
        addState(intArrayOf(), listRowLegacy(scale, radius, selected = current))
    }

    fun enableSingleTap(view: android.view.View) {
        view.isFocusableInTouchMode = true
        var longClicked = false
        val longPress = Runnable { if (view.isPressed && view.isLongClickable) longClicked = view.performLongClick() }
        view.setOnTouchListener { target, event ->
            if (!target.isEnabled) return@setOnTouchListener false
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    longClicked = false
                    target.isPressed = true
                    target.postDelayed(longPress, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (event.x < 0 || event.y < 0 || event.x >= target.width || event.y >= target.height) {
                        target.isPressed = false
                        target.removeCallbacks(longPress)
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    val click = target.isPressed && !longClicked
                    target.isPressed = false
                    target.removeCallbacks(longPress)
                    if (click) target.performClick()
                    true
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    target.isPressed = false
                    target.removeCallbacks(longPress)
                    true
                }
                else -> false
            }
        }
    }
}
