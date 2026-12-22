package com.tvbridge.app

import android.content.Context
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.ResolvingDataSource

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object NativePlayback {
    val loadPolicy: LoadErrorHandlingPolicy = object : DefaultLoadErrorHandlingPolicy() {
        override fun getMinimumLoadableRetryCount(dataType: Int): Int = 3
        override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val http = generateSequence<Throwable>(info.exception) { it.cause }
                .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
            return if (info.exception is ParserException || http?.responseCode in listOf(401, 403, 404, 410)) {
                C.TIME_UNSET
            } else {
                super.getRetryDelayMsFor(info)
            }
        }
    }

    fun softwareAvailable():Boolean=NativeDecoders.available()
    internal fun lowRam(context: Context): Boolean = android.os.Build.VERSION.SDK_INT <= 21 ||
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)?.isLowRamDevice == true

    fun loadControl(context:Context,startupMs:Int=2000,live:Boolean=false):DefaultLoadControl {
        val lowRam = lowRam(context)
        val lowLatency = live && android.os.Build.VERSION.SDK_INT > 23 && !lowRam
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(if(lowLatency)8_000 else 15_000,if(lowLatency)20_000 else if(lowRam)30_000 else 45_000,startupMs,if(lowLatency)3_000 else 5_000)
            .setTargetBufferBytes((if(lowRam)24 else 48)*1024*1024)
            .setPrioritizeTimeOverSizeThresholds(lowLatency).build()
    }
    fun liveConfiguration():MediaItem.LiveConfiguration = MediaItem.LiveConfiguration.Builder()
        .setTargetOffsetMs(12_000).setMinPlaybackSpeed(0.98f).setMaxPlaybackSpeed(1.02f).build()
    fun player(context:Context,softwareTracks:Int=0,startupMs:Int=2000,live:Boolean=false,asyncCodecQueue:Boolean=false):ExoPlayer {
        val renderers=NativeDecoders.renderers(context,softwareTracks,asyncCodecQueue)
        renderers.setEnableDecoderFallback(true)
        return ExoPlayer.Builder(context,renderers)
            .setLoadControl(loadControl(context,startupMs,live))
            .setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, true)
            .build()
    }
    fun source(context:Context,url:String,attempt:PlaybackAttempts):MediaSource {
        val request=StreamRequest.parse(url)
        val item=MediaItem.Builder()
            .setUri(request.url)
            .apply{attempt.format.mime?.let{setMimeType(it)}}
            .setLiveConfiguration(MediaItem.LiveConfiguration.Builder()
                .setMinPlaybackSpeed(0.98f).setMaxPlaybackSpeed(1.02f).build())
            .build()
        if(url.startsWith("rtsp:",true))return RtspMediaSource.Factory()
            .setForceUseRtpTcp(attempt.rtspTcp).setTimeoutMs(8000).setUserAgent(request.headers["User-Agent"]?:"One/0.16 AndroidTV").createMediaSource(item)
        val http=DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(request.headers)
            .setUserAgent(request.headers["User-Agent"]?:"One/0.16 AndroidTV").setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(8000).setReadTimeoutMs(30000)
        val data=DefaultDataSource.Factory(context,http)
        return DefaultMediaSourceFactory(data).setLoadErrorHandlingPolicy(loadPolicy).createMediaSource(item)
    }
    fun browserSource(
        context: Context,
        url: String,
        userAgent: String,
        headers: Map<String, String>,
        attempt: PlaybackAttempts? = null,
        hintMime: String? = null
    ): MediaSource {
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(userAgent)
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(8000)
            .setReadTimeoutMs(20000)
        val cookies = runCatching { android.webkit.CookieManager.getInstance() }.getOrNull()
        val data = ResolvingDataSource.Factory(http) { spec ->
            val cookie = cookies?.let { runCatching { it.getCookie(spec.uri.toString()) }.getOrNull() }
            if (cookie.isNullOrEmpty()) spec else spec.withAdditionalHeaders(mapOf("Cookie" to cookie))
        }
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        val item = MediaItem.Builder().setUri(url).apply {
            val forcedMime = attempt?.format?.mime ?: hintMime
            when {
                forcedMime != null -> setMimeType(forcedMime)
                path.endsWith(".m3u8") -> setMimeType(MimeTypes.APPLICATION_M3U8)
                path.endsWith(".mpd") -> setMimeType(MimeTypes.APPLICATION_MPD)
            }
            if (path.endsWith(".m3u8") || forcedMime == MimeTypes.APPLICATION_M3U8) {
                setLiveConfiguration(liveConfiguration())
            }
        }.build()
        return DefaultMediaSourceFactory(DefaultDataSource.Factory(context, data))
            .setLoadErrorHandlingPolicy(loadPolicy)
            .createMediaSource(item)
    }
}
