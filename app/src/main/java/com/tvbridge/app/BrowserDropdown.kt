package com.tvbridge.app

import android.app.Activity
import android.graphics.Color
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.PopupWindow
import com.tvbridge.browserui.PlaybackButtonStyle
import com.tvbridge.browserui.UnifiedList

internal object BrowserChromeStyle {
    const val RADIUS_DP = 18f
    fun background(view: View) = PlaybackButtonStyle.panelBackground(NativeUi.scale(view.context), RADIUS_DP)
}

internal class BrowserDropdown {
    class Row(
        val label: String,
        val value: String? = null,
        val checked: Boolean = false,
        val indent: Boolean = false,
        val footer: Boolean = false,
        val actionLabel: String? = null,
        val onAction: (() -> Unit)? = null,
        val onClick: () -> Unit
    )

    private var window: PopupWindow? = null
    private var owner: View? = null
    private var panelView: UnifiedList? = null
    private var frameView: android.widget.FrameLayout? = null
    private var dotView: View? = null
    private var dotSizePx = 0
    private var dotPos: Pair<Float, Float>? = null
    private var selfDismissing = false
    private var outsideAnchor = java.lang.ref.WeakReference<View>(null)
    private var outsideAt = 0L
    var visibilityListener: ((Boolean) -> Unit)? = null

    fun isShowing(): Boolean = window?.isShowing == true
    fun isShowingFor(anchor: View): Boolean = isShowing() && owner === anchor

    fun handleKey(event: KeyEvent): Boolean {
        if (!isShowing()) return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) dismiss()
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (event.action == KeyEvent.ACTION_DOWN) hideDot()
                return panelView?.handleKey(event) ?: false
            }
            else -> return false
        }
    }

    private fun restoreAnchorFocus(anchor: View?) {
        if (anchor == null || anchor is android.widget.EditText) return
        val focused = anchor.rootView?.findFocus()
        if (focused is android.widget.EditText) focused.clearFocus()
        (anchor.context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
            ?.hideSoftInputFromWindow(anchor.windowToken, 0)
        if (anchor.isShown) anchor.requestFocusFromTouch()
    }

    fun dismiss() {
        val current = window
        val anchor = owner
        window = null
        owner = null
        panelView = null
        frameView = null
        dotView = null
        dotPos = null
        if (current != null) {
            selfDismissing = true
            current.dismiss()
            selfDismissing = false
            restoreAnchorFocus(anchor)
            visibilityListener?.invoke(false)
        }
    }

    fun dispatchTap(screenX: Float, screenY: Float): Boolean {
        val panel = panelView ?: return false
        if (!isShowing()) return false
        val loc = IntArray(2)
        panel.getLocationOnScreen(loc)
        val x = screenX - loc[0]
        val y = screenY - loc[1]
        if (x < 0 || y < 0 || x >= panel.width || y >= panel.height) return false
        val time = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, time + if (action == MotionEvent.ACTION_UP) 40 else 0, action, x, y, 0)
            try {
                panel.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
        return true
    }

    fun scrollList(dy: Float): Boolean {
        val list = panelView?.listView ?: return false
        if (!isShowing()) return false
        list.smoothScrollBy(dy.toInt(), 250)
        return true
    }

    fun moveDot(screenX: Float, screenY: Float) {
        dotPos = screenX to screenY
        applyDot()
    }

    fun hideDot() {
        dotView?.visibility = View.GONE
    }

    private fun applyDot() {
        val frame = frameView ?: return
        val dot = dotView ?: return
        val pos = dotPos ?: return
        if (frame.width == 0) {
            frame.post { applyDot() }
            return
        }
        val loc = IntArray(2)
        frame.getLocationOnScreen(loc)
        val lp = dot.layoutParams as android.widget.FrameLayout.LayoutParams
        lp.leftMargin = (pos.first - loc[0] - dotSizePx / 2f).toInt()
        lp.topMargin = (pos.second - loc[1] - dotSizePx / 2f).toInt()
        dot.layoutParams = lp
        dot.visibility = View.VISIBLE
    }

    fun consumeOutsideDismiss(anchor: View): Boolean {
        val hit = outsideAnchor.get() === anchor && SystemClock.uptimeMillis() - outsideAt < 500
        if (hit) {
            outsideAnchor.clear()
            outsideAt = 0L
        }
        return hit
    }

    fun armToggle(anchor: View) {
        var closing = false
        anchor.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    closing = isShowingFor(anchor) || consumeOutsideDismiss(anchor)
                    if (closing) dismiss()
                    closing
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val consumed = closing
                    closing = false
                    consumed
                }
                else -> closing
            }
        }
    }

    fun show(activity: Activity, anchor: View, widthDp: Int, rows: List<Row>, outsideTouchable: Boolean = true, showAbove: Boolean = false): Boolean {
        if (activity.isFinishing || activity.isDestroyed || !anchor.isAttachedToWindow) return false
        if (isShowingFor(anchor)) {
            dismiss()
            return false
        }
        dismiss()
        val editing = activity.currentFocus ?: anchor.rootView?.findFocus()
        if (editing is android.widget.EditText && editing !== anchor) {
            editing.clearFocus()
            (activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                ?.hideSoftInputFromWindow(editing.windowToken, 0)
        }
        fun dp(v: Int) = (v * 2 * NativeUi.scale(activity)).toInt()
        val frame = android.graphics.Rect()
        anchor.getWindowVisibleDisplayFrame(frame)
        val location = IntArray(2)
        anchor.getLocationOnScreen(location)
        val available = if (showAbove) location[1] - frame.top - dp(8) else frame.bottom - location[1] - anchor.height - dp(8)
        val items = rows.filterNot { it.footer }
        val actions = rows.filter { it.footer }
        val actionHeight = actions.size * dp(40) + if (items.isNotEmpty() && actions.isNotEmpty()) dp(6) else 0
        val maxH = minOf((activity.resources.displayMetrics.heightPixels * 0.6f).toInt(), available) - dp(16)
        val rowHeight = dp(40).coerceAtLeast(1)
        val visibleRows = ((maxH - actionHeight + dp(6)) / (rowHeight + dp(6))).coerceIn(if (items.isEmpty()) 0 else 1, items.size.coerceAtLeast(1))
        val panel = UnifiedList(
            activity,
            NativeUi.scale(activity),
            UnifiedList.Style(
                checkDrawable = { AppIcons.Vector("check") { Color.WHITE } },
                styleFooterButton = { button -> NativeUi.styleDialogAction(button, video = true, dark = true) }
            )
        )
        panel.onBeforeActivate = { dismiss() }
        panel.setRows(rows.map { UnifiedList.Row(it.label, it.value, it.checked, it.indent, it.footer, icon = null, actionLabel = it.actionLabel, onAction = it.onAction, onClick = it.onClick) }, visibleRows)
        val totalH = panel.contentHeight(visibleRows)
        val shell = object : android.widget.FrameLayout(activity) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean =
                com.tvbridge.browserui.RemotePress.shared.consume(event,DesktopGuardService::checkKeyDelivery) || handleKey(event) || super.dispatchKeyEvent(event)
        }
        shell.systemUiVisibility = activity.window.decorView.systemUiVisibility
        shell.addView(panel, android.widget.FrameLayout.LayoutParams(-1, -2))
        dotSizePx = dp(36)
        val dotPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        val dot = object : View(activity) {
            override fun onDraw(canvas: android.graphics.Canvas) {
                val cx = width / 2f
                val cy = height / 2f
                dotPaint.style = android.graphics.Paint.Style.FILL
                dotPaint.color = 0x80000000.toInt()
                canvas.drawCircle(cx, cy, dp(13).toFloat(), dotPaint)
                dotPaint.style = android.graphics.Paint.Style.STROKE
                dotPaint.strokeWidth = dp(2).toFloat()
                dotPaint.color = Color.WHITE
                canvas.drawCircle(cx, cy, dp(10).toFloat(), dotPaint)
                dotPaint.style = android.graphics.Paint.Style.FILL
                canvas.drawCircle(cx, cy, dp(2).toFloat(), dotPaint)
            }
        }
        dot.visibility = View.GONE
        dot.isClickable = false
        dot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        shell.addView(dot, android.widget.FrameLayout.LayoutParams(dotSizePx, dotSizePx))
        val popupWidth = dp(widthDp.coerceAtLeast(176)).coerceAtMost(activity.resources.displayMetrics.widthPixels - dp(24))
        val popup = PopupWindow(shell, popupWidth, ViewGroup.LayoutParams.WRAP_CONTENT, true)
        popup.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        popup.isOutsideTouchable = outsideTouchable
        popup.setOnDismissListener {
            if (window === popup) {
                val anchor = owner
                if (!selfDismissing) {
                    outsideAnchor = java.lang.ref.WeakReference(owner)
                    outsideAt = SystemClock.uptimeMillis()
                    restoreAnchorFocus(anchor)
                }
                window = null
                owner = null
                panelView = null
                frameView = null
                dotView = null
                dotPos = null
                visibilityListener?.invoke(false)
            }
        }
        try {
            val y = if (showAbove) -(totalH + anchor.height + dp(4)) else dp(4)
            popup.showAsDropDown(anchor, anchor.width - popupWidth, y)
        } catch (_: android.view.WindowManager.BadTokenException) {
            return false
        }
        window = popup
        owner = anchor
        panelView = panel
        frameView = shell
        dotView = dot
        outsideAnchor.clear()
        outsideAt = 0L
        visibilityListener?.invoke(true)
        shell.post { applyDot() }
        shell.post { if (window === popup) panel.focusInitial() }
        return true
    }
}
