package com.tvbridge.app

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import androidx.media3.common.Player
import androidx.media3.common.VideoSize

class NativeVideoView(context: Context) : FrameLayout(context) {
    companion object {
        const val RESIZE_MODE_FIT = 0
        const val RESIZE_MODE_FILL = 3
        const val RESIZE_MODE_ZOOM = 4
        private const val ASPECT_RATIO_DEFORMATION_FRACTION = 0.01f
    }

    val videoSurfaceView: SurfaceView = SurfaceView(context)
    private val shutterView: View = View(context).apply { setBackgroundColor(Color.BLACK) }
    private var videoAspectRatio: Float = 0f

    var resizeMode: Int = RESIZE_MODE_FIT
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    private val listener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            updateAspectRatio(videoSize)
        }

        override fun onRenderedFirstFrame() {
            shutterView.visibility = View.INVISIBLE
        }
    }

    var player: Player? = null
        set(value) {
            if (field === value) return
            field?.let { old ->
                old.removeListener(listener)
                old.clearVideoSurfaceView(videoSurfaceView)
            }
            field = value
            if (value == null) {
                videoAspectRatio = 0f
                shutterView.visibility = View.VISIBLE
                requestLayout()
            } else {
                shutterView.visibility = View.VISIBLE
                value.addListener(listener)
                value.setVideoSurfaceView(videoSurfaceView)
                updateAspectRatio(value.videoSize)
            }
        }

    init {
        setBackgroundColor(Color.BLACK)
        addView(videoSurfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        addView(shutterView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun setShutterBackgroundColor(color: Int) {
        shutterView.setBackgroundColor(color)
    }

    private fun updateAspectRatio(size: VideoSize) {
        val ratio = if (size.width > 0 && size.height > 0) {
            (size.width * size.pixelWidthHeightRatio) / size.height.toFloat()
        } else 0f
        if (ratio != videoAspectRatio) {
            videoAspectRatio = ratio
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val containerW = measuredWidth
        val containerH = measuredHeight
        if (containerW <= 0 || containerH <= 0) return

        var targetW = containerW
        var targetH = containerH
        if (videoAspectRatio > 0f && resizeMode != RESIZE_MODE_FILL) {
            val viewAspect = containerW.toFloat() / containerH.toFloat()
            val diff = videoAspectRatio / viewAspect - 1f
            if (kotlin.math.abs(diff) > ASPECT_RATIO_DEFORMATION_FRACTION) {
                when (resizeMode) {
                    RESIZE_MODE_FIT -> {
                        if (diff > 0f) targetH = (containerW / videoAspectRatio).toInt()
                        else targetW = (containerH * videoAspectRatio).toInt()
                    }
                    RESIZE_MODE_ZOOM -> {
                        if (diff > 0f) targetW = (containerH * videoAspectRatio).toInt()
                        else targetH = (containerW / videoAspectRatio).toInt()
                    }
                }
            }
        }
        val sw = MeasureSpec.makeMeasureSpec(targetW.coerceAtLeast(1), MeasureSpec.EXACTLY)
        val sh = MeasureSpec.makeMeasureSpec(targetH.coerceAtLeast(1), MeasureSpec.EXACTLY)
        videoSurfaceView.measure(sw, sh)
        shutterView.measure(
            MeasureSpec.makeMeasureSpec(containerW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(containerH, MeasureSpec.EXACTLY)
        )
    }
}
