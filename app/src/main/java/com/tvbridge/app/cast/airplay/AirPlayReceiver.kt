package com.tvbridge.app.cast.airplay

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.tvbridge.app.Hub
import com.tvbridge.app.MainActivity
import com.tvbridge.app.cast.CastPrefs
import com.tvbridge.app.cast.CastReceiver
import com.tvbridge.app.cast.airplay.receiver.MirrorReceiver

internal object AirPlayReceiver {
    private const val NOTIFICATION_ID = 3
    private const val SURFACE_TIMEOUT_MS = 20_000L
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var receiver: MirrorReceiver? = null
    private var app: Context? = null
    private var deviceName: String? = null
    private var pending: MirrorReceiver? = null
    private val surfaceTimeout = Runnable { if (pending != null) disconnect() }
    private var width = 0
    private var height = 0
    var inUse = false
        private set

    val ready get() = receiver?.ready == true

    fun start(context: Context, name: String) {
        val application = context.applicationContext
        main.post {
            if (!CastPrefs.enabled(application) || receiver != null && deviceName == name) return@post
            stopOnMain()
            app = application
            deviceName = name
            lateinit var source: MirrorReceiver
            source = MirrorReceiver(application, name, { _, playing ->
                if (receiver === source) {
                    if (playing) requestPicture(source) else clearPicture()
                }
            }, { w, h ->
                if (receiver === source) {
                    width = w
                    height = h
                    Hub.activity?.updateMirrorSize(w, h)
                }
            })
            receiver = source
            source.start()
        }
    }

    fun stop() { main.post { stopOnMain() } }

    fun disconnect() {
        clearPicture()
        receiver?.disconnect()
    }

    fun presentPending(activity: MainActivity): Boolean {
        val source = pending ?: return false
        if (source !== receiver || !activity.showMirror(source)) return false
        pending = null
        main.removeCallbacks(surfaceTimeout)
        if (width > 0 && height > 0) activity.updateMirrorSize(width, height)
        app?.let { CastReceiver.cancelCastNotification(it, NOTIFICATION_ID) }
        return true
    }

    private fun requestPicture(source: MirrorReceiver) {
        if (CastReceiver.hasActivePlayback()) {
            source.disconnect()
            return
        }
        inUse = true
        pending = source
        if (Hub.activity?.let(::presentPending) == true) return
        app?.let { CastReceiver.requestCastScreen(it, NOTIFICATION_ID, "收到 iPhone 镜像请求") }
        main.removeCallbacks(surfaceTimeout)
        main.postDelayed(surfaceTimeout, SURFACE_TIMEOUT_MS)
    }

    private fun clearPicture() {
        main.removeCallbacks(surfaceTimeout)
        inUse = false
        pending = null
        width = 0
        height = 0
        app?.let { CastReceiver.cancelCastNotification(it, NOTIFICATION_ID) }
        Hub.activity?.closeMirror()
    }

    private fun stopOnMain() {
        receiver?.close()
        receiver = null
        deviceName = null
        clearPicture()
        app = null
    }
}
