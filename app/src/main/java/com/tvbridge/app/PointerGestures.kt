package com.tvbridge.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Looper
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
import androidx.annotation.WorkerThread
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PointerGestures : AccessibilityService() {
    companion object {
        @Volatile private var bound: PointerGestures? = null
        val ready: Boolean get() = bound != null
        val overlayContext: Context? get() = bound

        fun performGlobal(service: AccessibilityService, cmd: String): Boolean = when (cmd) {
            "back" -> service.performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> service.performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> service.performGlobalAction(GLOBAL_ACTION_RECENTS)
            "power" -> Build.VERSION.SDK_INT >= 21 && service.performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
            else -> false
        }

        fun performSystemAction(cmd: String): Boolean = bound?.let { performGlobal(it, cmd) } == true

        @WorkerThread
        fun tap(x: Int, y: Int): Boolean? =
            send(x, y, x, y, ViewConfiguration.getTapTimeout().toLong())

        @WorkerThread
        fun scroll(points: IntArray): Boolean? {
            if (points.size != 4) return null
            if (points[0] == points[2] && points[1] == points[3]) return true
            return send(points[0], points[1], points[2], points[3], 160L)
        }

        @Synchronized
        private fun send(x: Int, y: Int, endX: Int, endY: Int, duration: Long): Boolean? {
            if (Build.VERSION.SDK_INT < 24 || Looper.myLooper() == Looper.getMainLooper()) return null
            val service = bound ?: return null
            val path = Path().apply {
                moveTo(x.toFloat(), y.toFloat())
                if (endX != x || endY != y) lineTo(endX.toFloat(), endY.toFloat())
            }
            return GestureDispatcher.send(service, path, duration)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (Build.VERSION.SDK_INT >= 24 &&
            ((serviceInfo?.capabilities ?: 0) and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) != 0) {
            bound = this
            Hub.activity?.onPointerServiceConnected()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    private fun disconnected() {
        if (bound === this) {
            bound = null
            GlobalPointer.onPointerServiceDisconnected(this)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnected()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnected()
        super.onDestroy()
    }
}

@RequiresApi(24)
private object GestureDispatcher {
    fun send(service: AccessibilityService, path: Path, duration: Long): Boolean? {
        val done = CountDownLatch(1)
        var completed = false
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                completed = true
                done.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription) {
                done.countDown()
            }
        }
        val accepted = try {
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, duration.coerceAtLeast(1L)))
                .build()
            service.dispatchGesture(gesture, callback, null)
        } catch (_: RuntimeException) {
            return false
        }
        if (!accepted) return null
        return try {
            done.await(1500, TimeUnit.MILLISECONDS) && completed
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}
