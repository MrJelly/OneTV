package com.tvbridge.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.*
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.KeyEvent.*
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.*

internal object RemoteNavigation {
    enum class Result { SENT, FOCUSED, UNHANDLED }

    fun keyCode(command: String): Int = when (command) {
        "up" -> KEYCODE_DPAD_UP
        "down" -> KEYCODE_DPAD_DOWN
        "left" -> KEYCODE_DPAD_LEFT
        "right" -> KEYCODE_DPAD_RIGHT
        "ok" -> KEYCODE_DPAD_CENTER
        "back" -> KEYCODE_BACK
        "home" -> KEYCODE_HOME
        "recents" -> KEYCODE_APP_SWITCH
        "menu" -> KEYCODE_MENU
        else -> KEYCODE_UNKNOWN
    }

    fun press(code:Int,acceptUp:Boolean=false,send:(KeyEvent)->Boolean):Boolean {
        val down=send(KeyEvent(ACTION_DOWN,code))
        val up=send(KeyEvent(ACTION_UP,code))
        return down||acceptUp&&up
    }

    fun dispatch(code:Int): Result {
        if (code == KEYCODE_UNKNOWN) return Result.UNHANDLED
        val inputKey = code in KEYCODE_DPAD_UP..KEYCODE_DPAD_CENTER || code == KEYCODE_MENU
        if (inputKey && RemoteInputService.isActive && RemoteInputService.sendNavigationKey(code)) return Result.SENT
        val result = PointerGestures.navigate(code)
        if (result != Result.UNHANDLED) return result
        return sent((code == KEYCODE_BACK || (inputKey && !RemoteInputService.isActive)) &&
            RemoteInputService.sendNavigationKey(code))
    }

    private fun sent(ok: Boolean) = if (ok) Result.SENT else Result.UNHANDLED

    fun perform(service: AccessibilityService, code: Int): Result {
        val global = when (code) {
            KEYCODE_BACK -> GLOBAL_ACTION_BACK
            KEYCODE_HOME -> GLOBAL_ACTION_HOME
            KEYCODE_APP_SWITCH -> GLOBAL_ACTION_RECENTS
            else -> 0
        }
        if (global != 0) return sent(service.performGlobalAction(global))
        if (code !in KEYCODE_DPAD_UP..KEYCODE_DPAD_CENTER) return Result.UNHANDLED
        if (Build.VERSION.SDK_INT >= 33) {
            val action = when (code) {
                KEYCODE_DPAD_UP -> GLOBAL_ACTION_DPAD_UP
                KEYCODE_DPAD_DOWN -> GLOBAL_ACTION_DPAD_DOWN
                KEYCODE_DPAD_LEFT -> GLOBAL_ACTION_DPAD_LEFT
                KEYCODE_DPAD_RIGHT -> GLOBAL_ACTION_DPAD_RIGHT
                else -> GLOBAL_ACTION_DPAD_CENTER
            }
            if (service.performGlobalAction(action)) return Result.SENT
        }
        val root = service.rootInActiveWindow ?: return Result.UNHANDLED
        try {
            val focus = root.findFocus(FOCUS_INPUT)
                ?: root.findFocus(FOCUS_ACCESSIBILITY)
                ?: return initialFocus(root)
            try {
                if (code == KEYCODE_DPAD_CENTER) {
                    if (!focus.isEnabled || !focus.isVisibleToUser) return Result.UNHANDLED
                    if (isListContainer(focus)) return initialFocus(focus)
                    if (focus.childCount > 0 && !supportsAction(focus, ACTION_CLICK)) return confirmChild(focus)
                    if (actOnParent(focus, ACTION_CLICK)) return Result.SENT
                    return sent(focus.childCount == 0 && tapNodeCenter(service, focus))
                }
                if (!focus.isClickable && !focus.isEditable && focus.childCount > 0 &&
                    findInitial(focus, 0, intArrayOf(160))) return Result.FOCUSED
                val direction = when (code) {
                    KEYCODE_DPAD_UP -> View.FOCUS_UP
                    KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
                    KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
                    else -> View.FOCUS_RIGHT
                }
                val next = focus.focusSearch(direction)
                if (next != null) {
                    try {
                        if (next != focus && next.isVisibleToUser && next.isEnabled &&
                            next.performAction(ACTION_FOCUS)) return Result.SENT
                    } finally {
                        release(next)
                    }
                }
                if (moveWithinList(focus, direction)) return Result.SENT
                if (moveGeometrically(root, focus, direction)) return Result.SENT
                val scroll = if (direction == View.FOCUS_UP || direction == View.FOCUS_LEFT)
                    ACTION_SCROLL_BACKWARD else ACTION_SCROLL_FORWARD
                return sent(actOnParent(focus, scroll))
            } finally {
                release(focus)
            }
        } finally {
            release(root)
        }
    }

    private fun moveWithinList(focus: AccessibilityNodeInfo, direction: Int): Boolean {
        val parent = focus.parent ?: return false
        var target: AccessibilityNodeInfo? = null
        try {
            val origin = Rect().also(focus::getBoundsInScreen)
            val bounds = Rect()
            var distance = Int.MAX_VALUE
            for (index in 0 until minOf(parent.childCount, 80)) {
                val child = parent.getChild(index) ?: continue
                if (!child.isVisibleToUser || !child.isEnabled || !child.isFocusable || child == focus) {
                    release(child)
                    continue
                }
                child.getBoundsInScreen(bounds)
                val gap = when (direction) {
                    View.FOCUS_UP -> origin.top - bounds.bottom
                    View.FOCUS_DOWN -> bounds.top - origin.bottom
                    View.FOCUS_LEFT -> origin.left - bounds.right
                    else -> bounds.left - origin.right
                }
                val aligned = if (direction == View.FOCUS_UP || direction == View.FOCUS_DOWN)
                    bounds.right > origin.left && bounds.left < origin.right
                else bounds.bottom > origin.top && bounds.top < origin.bottom
                if (aligned && gap >= 0 && gap < distance) {
                    target?.let(::release)
                    target = child
                    distance = gap
                } else release(child)
            }
            return target?.performAction(ACTION_FOCUS) == true
        } finally {
            target?.let(::release)
            release(parent)
        }
    }

    private fun tapNodeCenter(service: AccessibilityService, node: AccessibilityNodeInfo): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        val capabilities = service.serviceInfo?.capabilities ?: 0
        if ((capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) == 0) return false
        val bounds = Rect().also(node::getBoundsInScreen)
        if (bounds.isEmpty) return false
        val metrics = service.resources.displayMetrics
        if (metrics.widthPixels > 0 && metrics.heightPixels > 0 &&
            !bounds.intersect(0, 0, metrics.widthPixels, metrics.heightPixels)) return false
        val path = Path().apply { moveTo(bounds.centerX().toFloat(), bounds.centerY().toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60L))
            .build()
        return runCatching { service.dispatchGesture(gesture, null, null) }.getOrDefault(false)
    }

    private fun isListContainer(node: AccessibilityNodeInfo): Boolean {
        if (node.isScrollable || node.collectionInfo != null) return true
        val cls = node.className?.toString().orEmpty()
        return cls.endsWith("RecyclerView") || cls.endsWith("ListView") ||
            cls.endsWith("GridView") || cls.endsWith("ScrollView") ||
            cls.endsWith("ViewPager") || cls.endsWith("ViewPager2")
    }

    @Suppress("DEPRECATION")
    private fun supportsAction(node: AccessibilityNodeInfo, action: Int): Boolean = when (action) {
        ACTION_CLICK -> node.isClickable || (node.actions and ACTION_CLICK) != 0
        else -> node.isScrollable || (node.actions and action) != 0
    }

    internal fun confirmChild(container: AccessibilityNodeInfo): Result {
        var target: AccessibilityNodeInfo? = null
        var remaining = 80
        fun scan(node: AccessibilityNodeInfo, depth: Int): Boolean {
            if (depth > 8 || isListContainer(node)) return false
            for (index in 0 until node.childCount) {
                if (remaining-- <= 0) return false
                val child = node.getChild(index) ?: return false
                try {
                    if (!child.isVisibleToUser || !child.isEnabled) continue
                    if (isListContainer(child)) return false
                    if (supportsAction(child, ACTION_CLICK)) {
                        if (target != null) return false
                        target = child
                    }
                    if (child.childCount > 0 && !scan(child, depth + 1)) return false
                } finally {
                    if (child !== target) release(child)
                }
            }
            return true
        }
        return try {
            if (scan(container, 0) && target != null) {
                sent(target?.performAction(ACTION_CLICK) == true)
            } else {
                initialFocus(container)
            }
        } finally {
            target?.let(::release)
        }
    }

    private fun moveGeometrically(root: AccessibilityNodeInfo, focus: AccessibilityNodeInfo, direction: Int): Boolean {
        val origin = Rect().also(focus::getBoundsInScreen)
        if (origin.isEmpty) return false
        val bounds = Rect()
        var best: AccessibilityNodeInfo? = null
        var bestScore = Long.MAX_VALUE
        val remaining = intArrayOf(220)
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 20 || remaining[0]-- <= 0) return
            for (index in 0 until node.childCount) {
                if (remaining[0] <= 0) break
                val child = node.getChild(index) ?: continue
                var keep = false
                try {
                    if (child.isVisibleToUser && child.isEnabled) {
                        if (child.isFocusable && child != focus &&
                            (child.isClickable || child.isEditable || child.childCount == 0)) {
                            child.getBoundsInScreen(bounds)
                            val score = directionalScore(origin, bounds, direction)
                            if (score < bestScore) {
                                best?.let(::release)
                                best = child
                                bestScore = score
                                keep = true
                            }
                        }
                        visit(child, depth + 1)
                    }
                } finally {
                    if (!keep) release(child)
                }
            }
        }
        visit(root, 0)
        return try {
            best?.performAction(ACTION_FOCUS) == true
        } finally {
            best?.let(::release)
        }
    }

    private fun directionalScore(origin: Rect, candidate: Rect, direction: Int): Long {
        if (candidate.isEmpty) return Long.MAX_VALUE
        val major: Long
        val minor: Long
        when (direction) {
            View.FOCUS_UP -> {
                if (candidate.centerY() >= origin.centerY() || candidate.bottom > origin.bottom) return Long.MAX_VALUE
                major = (origin.top - candidate.bottom).coerceAtLeast(0).toLong()
                minor = kotlin.math.abs(origin.centerX() - candidate.centerX()).toLong()
            }
            View.FOCUS_DOWN -> {
                if (candidate.centerY() <= origin.centerY() || candidate.top < origin.top) return Long.MAX_VALUE
                major = (candidate.top - origin.bottom).coerceAtLeast(0).toLong()
                minor = kotlin.math.abs(origin.centerX() - candidate.centerX()).toLong()
            }
            View.FOCUS_LEFT -> {
                if (candidate.centerX() >= origin.centerX() || candidate.right > origin.right) return Long.MAX_VALUE
                major = (origin.left - candidate.right).coerceAtLeast(0).toLong()
                minor = kotlin.math.abs(origin.centerY() - candidate.centerY()).toLong()
            }
            else -> {
                if (candidate.centerX() <= origin.centerX() || candidate.left < origin.left) return Long.MAX_VALUE
                major = (candidate.left - origin.right).coerceAtLeast(0).toLong()
                minor = kotlin.math.abs(origin.centerY() - candidate.centerY()).toLong()
            }
        }
        return 13L * major * major + minor * minor
    }

    private fun initialFocus(node: AccessibilityNodeInfo) =
        if (findInitial(node, 0, intArrayOf(160))) Result.FOCUSED else Result.UNHANDLED

    private fun findInitial(node: AccessibilityNodeInfo, depth: Int, remaining: IntArray): Boolean {
        if (depth > 20 || remaining[0]-- <= 0) return false
        if (node.isVisibleToUser && node.isEnabled && node.isFocusable && !isListContainer(node) &&
            (node.isClickable || node.isEditable || node.childCount == 0) && node.performAction(ACTION_FOCUS)) return true
        for (index in 0 until node.childCount) {
            if (remaining[0] <= 0) break
            val child = node.getChild(index) ?: continue
            try {
                if (findInitial(child, depth + 1, remaining)) return true
            } finally {
                release(child)
            }
        }
        return false
    }

    private fun actOnParent(focus: AccessibilityNodeInfo, action: Int): Boolean {
        var node: AccessibilityNodeInfo? = focus
        repeat(20) {
            val current = node ?: return false
            try {
                if (action == ACTION_CLICK && isListContainer(current)) return false
                if (supportsAction(current, action) && current.isEnabled && current.isVisibleToUser && current.performAction(action)) return true
                node = current.parent
            } finally {
                if (current !== focus) release(current)
            }
        }
        node?.let(::release)
        return false
    }

    @Suppress("DEPRECATION")
    private fun release(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < 33) node.recycle()
    }
}
