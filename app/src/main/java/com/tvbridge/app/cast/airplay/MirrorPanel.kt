package com.tvbridge.app.cast.airplay

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.tvbridge.app.NativeUi
import com.tvbridge.app.PlaybackChrome
import com.tvbridge.app.cast.airplay.receiver.MirrorReceiver
import kotlin.math.roundToInt

internal class MirrorPanel(
    context: Context,
    private val receiver: MirrorReceiver,
    private val exit: () -> Unit,
) : FrameLayout(context), SurfaceHolder.Callback {
    private val video = SurfaceView(context)
    private val cover = View(context).apply { setBackgroundColor(Color.BLACK) }
    private var videoWidth = 0
    private var videoHeight = 0
    private val title = TextView(context).apply {
        text = "iPhone 屏幕镜像"
        setTextColor(Color.WHITE)
        NativeUi.textSize(this, 30f)
    }
    private val controls = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = PlaybackChrome.panel(this, top = true)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        addView(PlaybackChrome.button(context, "退出镜像", exit), LinearLayout.LayoutParams(-2, dp(40)))
    }
    private val hideControls = Runnable { hideBar() }
    private val revealCover = Runnable { cover.visibility = View.GONE }

    init {
        setBackgroundColor(Color.BLACK)
        keepScreenOn = true
        isFocusableInTouchMode = true
        video.holder.addCallback(this)
        addView(video, LayoutParams(-1, -1, Gravity.CENTER))
        addView(cover, LayoutParams(-1, -1))
        addView(controls, LayoutParams(-1, -2, Gravity.TOP))
        controls.visibility = View.GONE
        setOnClickListener { showBar() }
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitVideo() }
    }

    fun videoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (width == videoWidth && height == videoHeight) return
        val ratioChanged = videoWidth == 0 ||
            kotlin.math.abs(width.toDouble() / height - videoWidth.toDouble() / videoHeight) >
            videoWidth.toDouble() / videoHeight * 0.01
        videoWidth = width
        videoHeight = height
        if (!ratioChanged) return
        fitVideo()
    }

    fun firstFrame() {
        removeCallbacks(revealCover)
        if (cover.visibility == View.VISIBLE) postDelayed(revealCover, if (videoHeight > videoWidth) 350L else 32L)
    }

    fun handleKey(code: Int): Boolean = when (code) {
        KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_DPAD_UP -> { showBar(); true }
        KeyEvent.KEYCODE_DPAD_DOWN -> {
            if (controls.visibility == View.VISIBLE) { hideBar(); true } else false
        }
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> controls.visibility == View.VISIBLE
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
            if (controls.hasFocus()) controls.findFocus()?.performClick() else showBar()
            true
        }
        else -> false
    }

    fun back() {
        if (controls.visibility == View.VISIBLE) hideBar() else exit()
    }

    private fun showBar() {
        controls.visibility = View.VISIBLE
        controls.getChildAt(1)?.post { controls.getChildAt(1)?.requestFocusFromTouch() }
        removeCallbacks(hideControls)
        postDelayed(hideControls, 5_000)
    }

    private fun hideBar() {
        removeCallbacks(hideControls)
        controls.visibility = View.GONE
        requestFocus()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        removeCallbacks(revealCover)
        postDelayed(revealCover, 2_000L)
        receiver.attach(holder.surface)
    }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        receiver.attach(null)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(hideControls)
        removeCallbacks(revealCover)
        super.onDetachedFromWindow()
    }

    private fun fitVideo() {
        if (videoWidth <= 0 || videoHeight <= 0 || width == 0 || height == 0) return
        val ratio = videoWidth.toDouble() / videoHeight
        val fittedWidth = minOf(width, (height * ratio).roundToInt())
        val fittedHeight = minOf(height, (width / ratio).roundToInt())
        if (video.layoutParams.width == fittedWidth && video.layoutParams.height == fittedHeight) return
        video.layoutParams = LayoutParams(fittedWidth, fittedHeight, Gravity.CENTER)
    }

    private fun dp(value: Int) = (value * 2 * NativeUi.scale(context)).roundToInt()
}
