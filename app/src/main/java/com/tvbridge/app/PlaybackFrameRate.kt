package com.tvbridge.app

import android.os.Build
import android.view.Surface

object PlaybackFrameRate {
    fun shouldApply(sdkInt: Int, enabled: Boolean, videoFps: Float): Boolean =
        sdkInt >= 30 && enabled && videoFps.isFinite() && videoFps > 1f && videoFps <= 120f

    fun apply(playerView: NativeVideoView, enabled: Boolean, videoFps: Float) {
        if (!shouldApply(Build.VERSION.SDK_INT, enabled, videoFps)) return
        val surface = playerView.videoSurfaceView.holder?.surface ?: return
        if (!surface.isValid) return
        applySurface(surface, videoFps)
    }

    fun clear(playerView: NativeVideoView) {
        if (Build.VERSION.SDK_INT < 30) return
        val surface = playerView.videoSurfaceView.holder?.surface ?: return
        if (!surface.isValid) return
        applySurface(surface, 0f)
    }

    private fun applySurface(surface: Surface, fps: Float) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                surface.setFrameRate(
                    fps,
                    if (fps > 0f) Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE else Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                    Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS
                )
            } else if (Build.VERSION.SDK_INT >= 30) {
                surface.setFrameRate(
                    fps,
                    if (fps > 0f) Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE else Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
                )
            }
        }
    }
}
