package com.tvbridge.app.gecko

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.KeyEvent
import android.view.View

internal class GeckoCursorView(context: Context) : View(context) {
    var cx = -1f
    var cy = -1f
    var awake = false
        private set
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private fun dp(n: Int) = (density * n).toInt()
    private val r = dp(11).toFloat()
    private val idle = Runnable { awake = false; invalidate() }
    var onTopEdge: (() -> Unit)? = null
    var onLeaveTopEdge: (() -> Unit)? = null
    private var inTopZone = false
    val isInTopZone: Boolean get() = cy >= 0f && cy <= dp(48)
    private fun checkTopEdge() {
        val inZone = cy >= 0f && cy <= dp(48)
        val entered = inZone && !inTopZone
        val left = !inZone && inTopZone
        inTopZone = inZone
        if (entered) onTopEdge?.invoke()
        if (left) onLeaveTopEdge?.invoke()
    }

    fun refreshTopEdge() {
        checkTopEdge()
    }

    fun wake() {
        awake = true
        val p = parent as? android.view.ViewGroup
        if (p != null && p.getChildAt(p.childCount - 1) !== this) bringToFront()
        invalidate()
        removeCallbacks(idle)
        postDelayed(idle, 3000L)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(idle)
        super.onDetachedFromWindow()
    }

    fun move(keyCode: Int, step: Float): Float {
        if (cx < 0f || cy < 0f) { cx = width / 2f; cy = height / 2f }
        var scroll = 0f
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> cx = (cx - step).coerceAtLeast(r)
            KeyEvent.KEYCODE_DPAD_RIGHT -> cx = (cx + step).coerceAtMost((width - r).coerceAtLeast(r))
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (cy <= r * 4f) scroll = 2.5f
                cy = (cy - step).coerceAtLeast(r)
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (cy >= height - r * 4f) scroll = -2.5f
                cy = (cy + step).coerceAtMost((height - r).coerceAtLeast(r))
            }
        }
        wake()
        checkTopEdge()
        return scroll
    }

    fun moveBy(dx: Float, dy: Float) {
        if (cx < 0f || cy < 0f) { cx = width / 2f; cy = height / 2f }
        cx = (cx + dx).coerceIn(0f, width.toFloat())
        cy = (cy + dy).coerceIn(0f, height.toFloat())
        wake()
        checkTopEdge()
    }

    override fun onDraw(canvas: Canvas) {
        if (!awake) return
        if (cx < 0f || cy < 0f) { cx = width / 2f; cy = height / 2f }
        com.tvbridge.browserui.drawBrowserCursor(canvas, paint, cx, cy, density)
    }
}
