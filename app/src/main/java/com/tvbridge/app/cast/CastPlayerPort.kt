package com.tvbridge.app.cast

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.tvbridge.app.CrashReporter
import com.tvbridge.app.NativePlayback
import com.tvbridge.app.PlaybackDiagnostics
import com.tvbridge.app.cast.upnp.MimeInference

@OptIn(UnstableApi::class)
class CastPlayerPort(private val context: Context) : PlayerPort {

    @Volatile var session: CastSession? = null
    var onSurfaceRequested: ((uri: String, title: String?, generation: Long, prepare: () -> Unit) -> Unit)? = null
    var onPlaybackError: ((message: String) -> Unit)? = null

    @Volatile private var cachedPositionMs: Long = 0L
    @Volatile private var cachedDurationMs: Long = 0L
    @Volatile private var cachedBufferedPositionMs: Long = 0L
    @Volatile private var cachedIsLive: Boolean = false
    @Volatile private var lastUri: String? = null
    @Volatile private var latestRequestedGeneration: Long = -1L
    private var boundPlayerGeneration: Long = -1L
    private var retryCountForGeneration: Int = 0
    private var playbackRetryCount: Int = 0
    private var lastPlaybackRetryPositionMs: Long? = null
    private var pendingRetryResumeMs: Long? = null
    private var recoveringLiveWindow = false
    private var downgradedVideo = false
    private var manifestRetry = false
    private var chosenMime: String? = null
    @Volatile private var observedManifestMime: String? = null
    private var pendingRetry: Runnable? = null
    private var softwareTracks: Int = 0
    private var openedAtMs: Long = 0L
    @Volatile private var released: Boolean = false
    private val main = Handler(Looper.getMainLooper())
    private var exoPlayer: ExoPlayer? = null
    val player: ExoPlayer?
        get() = exoPlayer

    private val poller = object : Runnable {
        override fun run() {
            val p = exoPlayer
            if (released || p == null) return
            refreshCacheFrom(p)
            main.postDelayed(this, POLL_MS)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            val gen = boundPlayerGeneration
            if (gen < 0L) return
            when (state) {
                Player.STATE_READY -> {
                    cancelPendingRetry()
                    retryCountForGeneration = 0
                    recoveringLiveWindow = false
                    val p = exoPlayer ?: return
                    refreshCacheFrom(p)
                    session?.onPlayerPrepared(gen)
                }
                Player.STATE_ENDED -> session?.onPlayerEnded(gen)
                else -> {}
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val gen = boundPlayerGeneration
            val uri = lastUri
            if (gen < 0L || uri == null || gen != latestRequestedGeneration) return
            val boundSession = session
            if (boundSession != null && gen != boundSession.mediaGeneration()) return
            val player = exoPlayer
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW && !recoveringLiveWindow && player != null) {
                recoveringLiveWindow = true
                cancelPendingRetry()
                player.seekToDefaultPosition()
                player.prepare()
                return
            }
            if (error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES && !downgradedVideo && player != null &&
                player.currentTracks.groups.any { group -> group.type == C.TRACK_TYPE_VIDEO && (0 until group.length).any { index ->
                    val format = group.getTrackFormat(index)
                    !group.isTrackSelected(index) && group.isTrackSupported(index) && format.width in 1..1280 && format.height in 1..720
                } }) {
                downgradedVideo = true
                cancelPendingRetry()
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setMaxVideoSize(1280, 720).build()
                player.prepare()
                return
            }
            if (isDecoderError(error) && softwareTracks != 3 && NativePlayback.softwareAvailable()) {
                Log.i(TAG, "decoder error, rebuild with software tracks gen=$gen")
                softwareTracks = 3
                retryCountForGeneration = 0
                rebuildAndPrepare(uri, cachedPositionMs)
                return
            }
            val manifest = observedManifestMime
            if (!manifestRetry && player != null && manifest != null && manifest != chosenMime &&
                error.errorCode in setOf(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE)) {
                manifestRetry = true
                chosenMime = manifest
                cancelPendingRetry()
                prepareSourceOnMain(uri, if (session?.state == TransportState.PLAYING) cachedPositionMs else 0L)
                return
            }
            val classification = classifyError(error, uri)
            val sessionState = session?.state
            val midPlayback = sessionState == TransportState.PLAYING ||
                sessionState == TransportState.PAUSED_PLAYBACK
            val lastRetryPositionMs = lastPlaybackRetryPositionMs
            if (midPlayback && lastRetryPositionMs != null &&
                cachedPositionMs - lastRetryPositionMs > PLAYBACK_RETRY_PROGRESS_RESET_MS) {
                playbackRetryCount = 0
            }
            val delayMs = when (sessionState) {
                TransportState.TRANSITIONING ->
                    PlaybackErrorClassifier.retryDelayMs(classification, retryCountForGeneration)
                TransportState.PLAYING, TransportState.PAUSED_PLAYBACK ->
                    PlaybackErrorClassifier.playbackRetryDelayMs(classification, playbackRetryCount)
                else -> null
            }
            if (delayMs != null && gen == latestRequestedGeneration) {
                cancelPendingRetry()
                if (midPlayback) {
                    playbackRetryCount++
                    lastPlaybackRetryPositionMs = cachedPositionMs
                    pendingRetryResumeMs = cachedPositionMs
                } else {
                    retryCountForGeneration++
                }
                val task = Runnable {
                    pendingRetry = null
                    val resumeMs = pendingRetryResumeMs ?: 0L
                    pendingRetryResumeMs = null
                    if (!released && gen == latestRequestedGeneration && gen == boundPlayerGeneration &&
                        gen == session?.mediaGeneration()) {
                        prepareSourceOnMain(uri, resumeMs, session?.state != TransportState.PAUSED_PLAYBACK)
                    }
                }
                pendingRetry = task
                main.postDelayed(task, delayMs)
                return
            }
            if (gen == latestRequestedGeneration) {
                CrashReporter.signal(context, CrashReporter.Signal.CAST_PLAYBACK_ERROR, error.errorCode, "reason=${classification.code} stage=final source=${if(chosenMime==MimeInference.HLS) "hls" else if(chosenMime==MimeInference.DASH) "dash" else "progressive"} software=${softwareTracks} manifest_retry=${if(manifestRetry) 1 else 0}")
                onPlaybackError?.invoke(formatUserError(classification))
            }
            session?.onPlayerError(gen, classification.code)
        }

        override fun onTracksChanged(tracks: Tracks) {
            tracks.groups.forEach { group ->
                val selected = selectedFormats(group)
                when (group.type) {
                    C.TRACK_TYPE_VIDEO -> {
                        selected.firstOrNull()?.let {
                            it.sampleMimeType?.let { mime -> PlaybackDiagnostics.update("videoMime", mime) }
                            PlaybackDiagnostics.update("width", it.width)
                            PlaybackDiagnostics.update("height", it.height)
                        }
                    }
                    C.TRACK_TYPE_AUDIO -> {
                        selected.firstOrNull()?.let {
                            it.sampleMimeType?.let { mime -> PlaybackDiagnostics.update("audioMime", mime) }
                            if (it.channelCount > 0) PlaybackDiagnostics.update("audioChannels", it.channelCount)
                            if (it.sampleRate > 0) PlaybackDiagnostics.update("audioSampleRate", it.sampleRate)
                        }
                    }
                    else -> {}
                }
            }
        }
    }

    private val analyticsListener = object : AnalyticsListener {
        override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
            if (boundPlayerGeneration < 0L) return
            PlaybackDiagnostics.update("firstFrameMs", SystemClock.elapsedRealtime() - openedAtMs)
        }

        override fun onAudioInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
            format.sampleMimeType?.let { PlaybackDiagnostics.update("audioMime", it) }
            if (format.channelCount > 0) PlaybackDiagnostics.update("audioChannels", format.channelCount)
            if (format.sampleRate > 0) PlaybackDiagnostics.update("audioSampleRate", format.sampleRate)
        }

        override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
            format.sampleMimeType?.let { PlaybackDiagnostics.update("videoMime", it) }
            PlaybackDiagnostics.update("width", format.width)
            PlaybackDiagnostics.update("height", format.height)
        }
    }

    override fun prepareAndPlay(uri: String) = prepareAndPlay(uri, 0L)

    override fun prepareAndPlay(uri: String, startPositionMs: Long) {
        if (released) return
        val gen = session?.mediaGeneration() ?: 0L
        latestRequestedGeneration = gen
        lastUri = uri
        cachedPositionMs = startPositionMs.coerceAtLeast(0L)
        cachedDurationMs = 0L
        cachedBufferedPositionMs = 0L
        cachedIsLive = false
        PlaybackDiagnostics.start(session?.currentTitle ?: uri, uri, 0)
        main.post {
            if (released || gen != latestRequestedGeneration || gen != session?.mediaGeneration()) return@post
            cancelPendingRetry()
            retryCountForGeneration = 0
            playbackRetryCount = 0
            lastPlaybackRetryPositionMs = null
            recoveringLiveWindow = false
            downgradedVideo = false
            manifestRetry = false
            observedManifestMime = null
            chosenMime = MimeInference.guessMimeType(uri) ?: com.tvbridge.app.cast.upnp.DidlParser.extractManifestMime(session?.currentMetaData, uri, session?.currentSenderHost)
            if (softwareTracks != 0) {
                softwareTracks = 0
                exoPlayer?.let { it.stop(); it.release() }
                exoPlayer = null
            } else {
                exoPlayer?.let {
                    it.trackSelectionParameters = it.trackSelectionParameters.buildUpon().clearVideoSizeConstraints().build()
                }
            }
            boundPlayerGeneration = gen
            obtain()
            presentPlayer(uri, gen) { prepareSourceOnMain(uri, startPositionMs) }
        }
    }

    override fun play() {
        main.post { if (!released) exoPlayer?.play() }
    }

    override fun pause() {
        main.post { if (!released) exoPlayer?.pause() }
    }

    override fun seekTo(positionMs: Long) {
        main.post {
            if (released) return@post
            if (pendingRetryResumeMs != null) {
                pendingRetryResumeMs = positionMs.coerceAtLeast(0L)
                cachedPositionMs = positionMs.coerceAtLeast(0L)
            } else {
                exoPlayer?.seekTo(positionMs.coerceAtLeast(0L))
            }
        }
    }

    override fun stop() {
        latestRequestedGeneration = -1L
        main.post {
            if (released) return@post
            main.removeCallbacks(poller)
            cancelPendingRetry()
            retryCountForGeneration = 0
            playbackRetryCount = 0
            lastPlaybackRetryPositionMs = null
            boundPlayerGeneration = -1L
            exoPlayer?.let { it.stop(); it.release() }
            exoPlayer = null
            cachedPositionMs = 0L
            cachedDurationMs = 0L
            cachedBufferedPositionMs = 0L
            cachedIsLive = false
        }
    }

    override fun currentPositionMs(): Long = cachedPositionMs

    override fun currentDurationMs(): Long = cachedDurationMs

    override fun currentBufferedPositionMs(): Long = cachedBufferedPositionMs

    override fun isLive(): Boolean = cachedIsLive

    override fun setPlaybackSpeed(speed: Float) {
        main.post { if (!released) exoPlayer?.setPlaybackSpeed(speed) }
    }

    fun release() {
        released = true
        main.removeCallbacks(poller)
        main.post {
            main.removeCallbacks(poller)
            cancelPendingRetry()
            boundPlayerGeneration = -1L
            exoPlayer?.release()
            exoPlayer = null
        }
    }

    private fun obtain(): ExoPlayer =
        exoPlayer ?: NativePlayback.player(context, softwareTracks, 2000, false, false).also { created ->
            exoPlayer = created
            cachedPositionMs = 0L
            cachedDurationMs = 0L
            cachedBufferedPositionMs = 0L
            cachedIsLive = false
            created.addListener(playerListener)
            created.addAnalyticsListener(analyticsListener)
            main.removeCallbacks(poller)
            main.post(poller)
        }

    private fun rebuildAndPrepare(uri: String, positionMs: Long) {
        exoPlayer?.release()
        exoPlayer = null
        openedAtMs = SystemClock.elapsedRealtime()
        val p = obtain()
        presentPlayer(uri, boundPlayerGeneration) {
            p.setMediaSource(mediaSource(uri, chosenMime))
            p.setPlaybackSpeed(session?.playbackSpeed ?: 1.0f)
            if (positionMs > 0L) p.seekTo(positionMs)
            p.prepare()
            p.playWhenReady = true
        }
    }

    private fun presentPlayer(uri: String, generation: Long, prepare: () -> Unit) {
        onSurfaceRequested?.invoke(uri, session?.currentTitle, generation) {
            if (!released && generation == latestRequestedGeneration && generation == session?.mediaGeneration()) {
                runCatching { prepare() }.onFailure { session?.onPlayerError(generation, "prepare_failed") }
            }
        }
    }

    private fun prepareSourceOnMain(uri: String, startPositionMs: Long = 0L, playWhenReady: Boolean = true) {
        val p = obtain()
        openedAtMs = SystemClock.elapsedRealtime()
        p.setMediaSource(mediaSource(uri, chosenMime))
        p.setPlaybackSpeed(session?.playbackSpeed ?: 1.0f)
        if (startPositionMs > 0L) p.seekTo(startPositionMs)
        p.prepare()
        p.playWhenReady = playWhenReady
    }

    private fun dataSources(): DataSource.Factory {
        val senderHost = session?.currentSenderHost
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(MediaHttpHeaders.USER_AGENT)
            .setDefaultRequestProperties(mapOf("Accept" to "*/*"))
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(READ_TIMEOUT_MS)
        val generation = boundPlayerGeneration
        val factory = DataSource.Factory {
            http.createDataSource().apply {
                addTransferListener(object : androidx.media3.datasource.TransferListener {
                    override fun onTransferInitializing(source: DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) = Unit
                    override fun onTransferStart(source: DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) {
                        if (generation != latestRequestedGeneration || !isNetwork) return
                        val type = source.responseHeaders.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value?.firstOrNull()
                        MimeInference.manifestMime(type)?.let { observedManifestMime = it }
                    }
                    override fun onBytesTransferred(source: DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean, bytesTransferred: Int) = Unit
                    override fun onTransferEnd(source: DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) = Unit
                })
            }
        }
        return ResolvingDataSource.Factory(factory) { spec ->
            val raw = spec.uri.toString()
            val target = LoopbackUriRewriter.rewrite(raw, senderHost)?.let(Uri::parse) ?: spec.uri
            if (target.scheme?.lowercase() !in setOf("http", "https") || target.host.isNullOrBlank()) {
                throw java.io.IOException("Unsupported cast media URL")
            }
            if (target != spec.uri) spec.withUri(target) else spec
        }
    }

    private fun mediaSource(uri: String, mime: String?): androidx.media3.exoplayer.source.MediaSource {
        val item = MediaItem.Builder().setUri(uri).apply { mime?.let { setMimeType(it) } }.build()
        return when (mime) {
            MimeInference.HLS -> HlsMediaSource.Factory(dataSources()).createMediaSource(item)
            MimeInference.DASH -> DashMediaSource.Factory(dataSources()).createMediaSource(item)
            else -> ProgressiveMediaSource.Factory(dataSources()).createMediaSource(item)
        }
    }

    private fun selectedFormats(group: Tracks.Group): List<Format> =
        (0 until group.length).filter { group.isTrackSelected(it) }.map { group.getTrackFormat(it) }

    private fun refreshCacheFrom(p: ExoPlayer) {
        cachedDurationMs = if (p.duration == C.TIME_UNSET) 0L else p.duration
        cachedPositionMs = p.currentPosition.coerceAtLeast(0L)
        cachedBufferedPositionMs = p.bufferedPosition.coerceAtLeast(0L)
        cachedIsLive = p.isCurrentMediaItemLive
    }

    private fun cancelPendingRetry() {
        pendingRetry?.let { main.removeCallbacks(it) }
        pendingRetry = null
        pendingRetryResumeMs = null
    }

    private fun isDecoderError(error: PlaybackException): Boolean =
        error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED

    private fun classifyError(error: PlaybackException, uri: String): PlaybackErrorClassifier.Classification {
        var cause: Throwable? = error
        var httpStatusCode: Int? = null
        var depth = 0
        while (cause != null && depth < 16) {
            if (cause is HttpDataSource.InvalidResponseCodeException) {
                httpStatusCode = cause.responseCode
                break
            }
            cause = cause.cause
            depth++
        }
        return PlaybackErrorClassifier.classify(
            httpStatusCode = httpStatusCode,
            errorCodeName = error.errorCodeName,
            cause = error,
            uri = uri
        )
    }

    private fun formatUserError(classification: PlaybackErrorClassifier.Classification): String = when (classification.kind) {
        PlaybackErrorClassifier.Kind.HTTP -> "投屏链接被源站拒绝（${classification.code}），请换个源"
        PlaybackErrorClassifier.Kind.TLS_CERT, PlaybackErrorClassifier.Kind.TLS -> "投屏源安全连接失败"
        PlaybackErrorClassifier.Kind.TIMEOUT -> "投屏连接超时，请检查网络"
        PlaybackErrorClassifier.Kind.DNS -> "无法解析投屏地址"
        PlaybackErrorClassifier.Kind.CONN_REFUSED, PlaybackErrorClassifier.Kind.UNREACHABLE, PlaybackErrorClassifier.Kind.CONN_RESET, PlaybackErrorClassifier.Kind.NETWORK -> "无法连接投屏媒体源"
        PlaybackErrorClassifier.Kind.BAD_URL, PlaybackErrorClassifier.Kind.CLEARTEXT -> "投屏地址无效或不受支持"
        PlaybackErrorClassifier.Kind.CODEC -> "编码超出这台电视的解码能力，请降低清晰度或换个源"
        PlaybackErrorClassifier.Kind.FORMAT -> "这个格式电视播不了，请换个源或转码后再投"
        PlaybackErrorClassifier.Kind.OTHER -> "投屏播放失败"
    }

    companion object {
        private const val TAG = "OneCastPlayer"
        private const val POLL_MS = 500L
        private const val CONNECT_TIMEOUT_MS = 8000
        private const val READ_TIMEOUT_MS = 8000
        private const val PLAYBACK_RETRY_PROGRESS_RESET_MS = 60_000L
    }
}
