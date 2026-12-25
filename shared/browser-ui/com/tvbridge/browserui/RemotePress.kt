package com.tvbridge.browserui

import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewConfiguration

class RemotePress {
    private class Press {
        var key = -1
        var down = -1L
        var received = 0L
        var streak = 0
    }
    private val devices = linkedMapOf<Int,Press>()

    fun consume(event: KeyEvent, checkGuard: (() -> Unit)? = null): Boolean {
        if (event.keyCode !in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER &&
            event.keyCode != KeyEvent.KEYCODE_ENTER) return false
        return filter(event.deviceId, event.keyCode, event.downTime, event.action, event.repeatCount,
            event.eventTime, SystemClock.uptimeMillis(), ViewConfiguration.getLongPressTimeout(), checkGuard)
    }

    internal fun filter(id:Int, code:Int, start:Long, action:Int, repeat:Int, at:Long, now:Long,
                        hold:Int, checkGuard:(() -> Unit)? = null):Boolean {
        val press = devices[id] ?: run {
            if (action != KeyEvent.ACTION_DOWN || repeat != 0) return false
            if (devices.size >= 8) devices.remove(devices.keys.first())
            Press().also { devices[id] = it }
        }
        with(press) {
            val same = code == key && start == down
            if (action == KeyEvent.ACTION_UP && same) key = -1
            if (action != KeyEvent.ACTION_DOWN) return false
            if (repeat > 0) return same && now - received < hold
            val late = now - at >= 450
            streak = if (!late) 0 else if (now - received > 5000) 1 else streak + 1
            key = if (late) code else -1
            down = start
            received = now
            if (streak == 3) {
                streak = 0
                checkGuard?.invoke()
            }
            return false
        }
    }

    companion object { val shared = RemotePress() }
}
