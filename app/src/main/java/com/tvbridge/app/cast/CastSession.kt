package com.tvbridge.app.cast

import com.tvbridge.app.cast.upnp.DidlParser
import java.util.concurrent.CopyOnWriteArrayList

enum class TransportState { NO_MEDIA_PRESENT, TRANSITIONING, PLAYING, PAUSED_PLAYBACK, STOPPED }

interface PlayerPort {
    fun prepareAndPlay(uri: String)

    fun prepareAndPlay(uri: String, startPositionMs: Long) {
        prepareAndPlay(uri)
        if (startPositionMs > 0L) seekTo(startPositionMs)
    }
    fun play()
    fun pause()
    fun seekTo(ms: Long)
    fun stop()
    fun currentPositionMs(): Long
    fun currentDurationMs(): Long

    fun currentBufferedPositionMs(): Long = 0L

    fun isLive(): Boolean = false

    fun setPlaybackSpeed(speed: Float) = Unit
}

fun interface VolumeSink {
    fun onVolumeChanged(percent: Int)
}

fun interface MuteSink {
    fun onMuteChanged(muted: Boolean)
}

fun interface SpeedSink {
    fun onSpeedChanged(speed: Float)
}

class CastSession(
    private val port: PlayerPort,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val arbiter: CastArbiter = CastArbiter(),
) {

    fun interface Listener {
        fun onStateChanged(state: TransportState)
    }

    fun interface AudioListener {
        fun onAudioChanged(volume: Int, muted: Boolean)
    }

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val audioListeners = CopyOnWriteArrayList<AudioListener>()
    @Volatile private var volumeSink: VolumeSink? = null
    @Volatile private var muteSink: MuteSink? = null
    @Volatile private var speedSink: SpeedSink? = null

    @Volatile var state: TransportState = TransportState.NO_MEDIA_PRESENT
        private set
    @Volatile var currentUri: String? = null
        private set
    @Volatile var currentSenderHost: String? = null
        private set
    @Volatile var currentTitle: String? = null
        private set
    @Volatile var currentMetaData: String? = null
        private set
    data class QueuedMedia(val uri: String, val metadata: String?, val senderHost: String?)
    @Volatile var nextMedia: QueuedMedia? = null
        private set
    @Volatile var volume: Int = 100
        private set
    @Volatile var muted: Boolean = false
        private set
    @Volatile var playbackSpeed: Float = PlaybackSpeedPolicy.DEFAULT_SPEED
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile var endedNaturally: Boolean = false
        private set

    private var claim: CastArbiter.Claim? = null
    private var generation: Long = 0L
    // A sender can pause before a surface exists. Transport state alone cannot tell us readiness.
    private var preparedGeneration: Long = -1L
    private var pendingSeekMs: Long? = null
    private var speedFromUpnp = false

    private var elapsedAccumulatedMs = 0L
    private var elapsedRunningSinceMs: Long? = null

    fun mediaGeneration(): Long = synchronized(lock) { generation }

    private fun claimLocked(): Boolean {
        if (arbiter.isOwner(claim)) return true
        val granted = arbiter.tryClaim(CastKind.DLNA, this) ?: return false
        claim = granted
        return true
    }

    private fun releaseClaimLocked() {
        arbiter.release(claim)
        claim = null
    }

    fun isLive(): Boolean = port.isLive()

    fun addListener(l: Listener) {
        listeners += l
    }

    fun removeListener(l: Listener) {
        listeners -= l
    }

    fun addAudioListener(l: AudioListener) {
        audioListeners += l
    }

    fun removeAudioListener(l: AudioListener) {
        audioListeners -= l
    }

    fun setVolumeSink(sink: VolumeSink) {
        volumeSink = sink
    }

    fun setMuteSink(sink: MuteSink) {
        muteSink = sink
    }

    fun setSpeedSink(sink: SpeedSink) {
        speedSink = sink
    }

    @JvmOverloads
    fun setUri(uri: String?, metaData: String?, senderHost: String? = null): Boolean {
        val next = synchronized(lock) {
            val normalizedSender = LoopbackUriRewriter.normalizeSenderHost(senderHost)
            val resolvedUri = LoopbackUriRewriter.rewrite(uri, normalizedSender)?.takeIf { it.isNotEmpty() }
            if (resolvedUri != null && !claimLocked()) return false
            if (resolvedUri == null) releaseClaimLocked()
            if (state != TransportState.NO_MEDIA_PRESENT && state != TransportState.STOPPED) {
                port.stop()
            }
            generation++
            pendingSeekMs = null
            nextMedia = null
            currentUri = resolvedUri
            currentSenderHost = resolvedUri?.let { normalizedSender }
            currentMetaData = currentUri?.let { metaData }
            currentTitle = currentMetaData?.let { DidlParser.extractTitle(it) }
            lastError = null
            endedNaturally = false
            resetPlaybackSpeedLocked()
            resetElapsedLocked()
            state = TransportState.NO_MEDIA_PRESENT
            state
        }
        notifyListeners(next)
        return true
    }

    fun setNextUri(uri: String?, metadata: String?, senderHost: String?): Boolean = synchronized(lock) {
        val sender = LoopbackUriRewriter.normalizeSenderHost(senderHost)
        val resolved = LoopbackUriRewriter.rewrite(uri, sender)?.takeIf { it.isNotEmpty() }
        if (resolved != null && arbiter.ownerKind() == CastKind.AIRPLAY) return false
        nextMedia = resolved?.let { QueuedMedia(it, metadata, sender) }
        true
    }

    fun play(): Boolean {
        val next: TransportState? = synchronized(lock) {
            when (state) {
                TransportState.PAUSED_PLAYBACK -> {
                    if (!claimLocked()) return false
                    port.play()
                    markElapsedRunningLocked()
                    state = TransportState.PLAYING
                    state
                }
                TransportState.PLAYING, TransportState.TRANSITIONING -> {
                    if (arbiter.ownerKind() == CastKind.AIRPLAY) return false
                    null
                }
                else -> {
                    val uri = currentUri ?: return true
                    if (!claimLocked()) return false
                    lastError = null
                    endedNaturally = false
                    val startPositionMs = pendingSeekMs ?: 0L
                    pendingSeekMs = null
                    port.prepareAndPlay(uri, startPositionMs)
                    resetElapsedLocked()
                    markElapsedRunningLocked()
                    state = TransportState.TRANSITIONING
                    state
                }
            }
        }
        next?.let(::notifyListeners)
        return true
    }

    fun pause() {
        val next: TransportState? = synchronized(lock) {
            when (state) {
                TransportState.PLAYING, TransportState.PAUSED_PLAYBACK, TransportState.TRANSITIONING -> {
                    port.pause()
                    markElapsedPausedLocked()
                    state = TransportState.PAUSED_PLAYBACK
                    state
                }
                else -> null
            }
        }
        next?.let(::notifyListeners)
    }

    fun resume(): Boolean = play()

    private var announcedGeneration = -1L

    private fun handoffKey(): String? {
        val sender = currentSenderHost ?: return null
        val uri = runCatching { java.net.URI(currentUri ?: return null) }.getOrNull() ?: return null
        val path = uri.rawPath.orEmpty()
        val media = if (path.startsWith("/upgcxcode/") && path.substringAfterLast('/').substringBefore('-').toLongOrNull() != null) {
            "ugc/" + path.substringAfterLast('/').substringBefore('-')
        } else uri.toString().substringBefore('#')
        return java.util.UUID.nameUUIDFromBytes("$sender\n$media".toByteArray(Charsets.UTF_8)).toString()
    }

    internal fun claimHandoff(): String? = synchronized(lock) {
        if (state != TransportState.PLAYING || generation == announcedGeneration) return null
        announcedGeneration = generation
        handoffKey()
    }

    internal fun acceptHandoff(key: String) = stopIfMatching(key)

    fun stop() = stopIfMatching(null)

    private fun stopIfMatching(key: String?) {
        val next = synchronized(lock) {
            if (key != null) {
                when (state) {
                    TransportState.PLAYING, TransportState.PAUSED_PLAYBACK, TransportState.TRANSITIONING ->
                        if (key != handoffKey()) return
                    else -> return
                }
            }
            generation++
            pendingSeekMs = null
            nextMedia = null
            releaseClaimLocked()
            port.stop()
            resetElapsedLocked()
            endedNaturally = false
            state = TransportState.STOPPED
            state
        }
        notifyListeners(next)
    }

    fun seekTo(ms: Long) {
        synchronized(lock) {
            if (isLive()) return
            val targetMs = ms.coerceAtLeast(0L)
            if (state == TransportState.PLAYING || state == TransportState.PAUSED_PLAYBACK) {
                if (preparedGeneration == generation) {
                    pendingSeekMs = null
                    port.seekTo(targetMs)
                    return
                }
            }
            if (currentUri != null) pendingSeekMs = targetMs
        }
    }

    fun cyclePlaybackSpeed(): Float? {
        val next = synchronized(lock) {
            if (!canAdjustSpeedLocked()) return null
            val candidate = PlaybackSpeedPolicy.nextSpeed(playbackSpeed)
            playbackSpeed = candidate
            speedFromUpnp = false
            port.setPlaybackSpeed(candidate)
            candidate
        }
        speedSink?.onSpeedChanged(next)
        return next
    }

    fun setPlaybackSpeed(speed: Float, fromUpnp: Boolean = false): Boolean {
        val applied = synchronized(lock) {
            if (!canAdjustSpeedLocked()) return false
            val matched = PlaybackSpeedPolicy.STEPS.firstOrNull { kotlin.math.abs(it - speed) < 0.001f }
                ?: return false
            if (fromUpnp && matched == PlaybackSpeedPolicy.DEFAULT_SPEED && !speedFromUpnp) return true
            playbackSpeed = matched
            speedFromUpnp = fromUpnp && matched != PlaybackSpeedPolicy.DEFAULT_SPEED
            port.setPlaybackSpeed(matched)
            matched
        }
        speedSink?.onSpeedChanged(applied)
        return true
    }

    private fun canAdjustSpeedLocked(): Boolean {
        if (isLive()) return false
        return when (state) {
            TransportState.PLAYING, TransportState.PAUSED_PLAYBACK, TransportState.TRANSITIONING -> true
            else -> false
        }
    }

    private fun resetPlaybackSpeedLocked() {
        playbackSpeed = PlaybackSpeedPolicy.DEFAULT_SPEED
        speedFromUpnp = false
        port.setPlaybackSpeed(PlaybackSpeedPolicy.DEFAULT_SPEED)
    }

    @JvmOverloads
    fun onPlayerPrepared(expectedGeneration: Long? = null) {
        val next: TransportState? = synchronized(lock) {
            if (expectedGeneration != null && expectedGeneration != generation) return
            lastError = null
            if (isLive() && playbackSpeed != PlaybackSpeedPolicy.DEFAULT_SPEED) {
                resetPlaybackSpeedLocked()
            }
            if (state == TransportState.STOPPED || state == TransportState.NO_MEDIA_PRESENT) return
            preparedGeneration = generation
            val pending = pendingSeekMs
            pendingSeekMs = null
            if (pending != null && !isLive()) port.seekTo(pending)
            if (state == TransportState.TRANSITIONING) {
                state = TransportState.PLAYING
                state
            } else {
                null
            }
        }
        next?.let(::notifyListeners)
    }

    @JvmOverloads
    fun onPlayerEnded(expectedGeneration: Long? = null) {
        val next: TransportState? = synchronized(lock) {
            if (expectedGeneration != null && expectedGeneration != generation) return
            if (state != TransportState.STOPPED && state != TransportState.NO_MEDIA_PRESENT) {
                port.stop()
                resetElapsedLocked()
                val queued = nextMedia
                nextMedia = null
                pendingSeekMs = null
                if (queued != null && claimLocked()) {
                    generation++
                    currentUri = queued.uri
                    currentMetaData = queued.metadata
                    currentTitle = queued.metadata?.let { DidlParser.extractTitle(it) }
                    currentSenderHost = queued.senderHost
                    lastError = null
                    endedNaturally = false
                    resetPlaybackSpeedLocked()
                    state = TransportState.TRANSITIONING
                    markElapsedRunningLocked()
                    port.prepareAndPlay(queued.uri)
                } else {
                    generation++
                    releaseClaimLocked()
                    endedNaturally = true
                    state = TransportState.STOPPED
                }
                state
            } else {
                null
            }
        }
        next?.let(::notifyListeners)
    }

    @JvmOverloads
    fun onPlayerError(expectedGeneration: Long? = null, reason: String? = null) {
        val next: TransportState? = synchronized(lock) {
            if (expectedGeneration != null && expectedGeneration != generation) return
            if (state == TransportState.STOPPED || state == TransportState.NO_MEDIA_PRESENT) return
            generation++
            pendingSeekMs = null
            releaseClaimLocked()
            lastError = reason?.takeIf { it.isNotBlank() } ?: "PLAYBACK_ERROR"
            endedNaturally = false
            port.stop()
            resetElapsedLocked()
            state = TransportState.STOPPED
            state
        }
        next?.let(::notifyListeners)
    }

    fun bufferedPositionMs(): Long = synchronized(lock) {
        when (state) {
            TransportState.PLAYING, TransportState.PAUSED_PLAYBACK, TransportState.TRANSITIONING ->
                if (isLive()) 0L else port.currentBufferedPositionMs().coerceAtLeast(0L)
            else -> 0L
        }
    }

    fun positionMs(): Long = synchronized(lock) {
        when (state) {
            TransportState.PLAYING, TransportState.PAUSED_PLAYBACK, TransportState.TRANSITIONING ->
                if (isLive()) elapsedMsLocked() else port.currentPositionMs().coerceAtLeast(0)
            else -> 0L
        }
    }

    fun durationMs(): Long = synchronized(lock) {
        when (state) {
            TransportState.PLAYING, TransportState.PAUSED_PLAYBACK, TransportState.TRANSITIONING ->
                if (isLive()) 0L else port.currentDurationMs().coerceAtLeast(0)
            else -> 0L
        }
    }

    private fun elapsedMsLocked(): Long =
        elapsedAccumulatedMs + (elapsedRunningSinceMs?.let { (clockMs() - it).coerceAtLeast(0) } ?: 0L)

    private fun markElapsedRunningLocked() {
        if (elapsedRunningSinceMs == null) elapsedRunningSinceMs = clockMs()
    }

    private fun markElapsedPausedLocked() {
        elapsedRunningSinceMs?.let { elapsedAccumulatedMs += (clockMs() - it).coerceAtLeast(0) }
        elapsedRunningSinceMs = null
    }

    private fun resetElapsedLocked() {
        elapsedAccumulatedMs = 0L
        elapsedRunningSinceMs = null
    }

    fun setVolume(percent: Int) = updateVolume(percent, true)

    internal fun updateDeviceVolume(percent: Int) = updateVolume(percent, false)

    private fun updateVolume(percent: Int, apply: Boolean) {
        val clamped = VolumeMath.clampPercent(percent)
        val currentMuted = synchronized(lock) {
            volume = clamped
            muted
        }
        if (apply) volumeSink?.onVolumeChanged(clamped)
        audioListeners.forEach { it.onAudioChanged(clamped, currentMuted) }
    }

    fun setMute(mute: Boolean) = updateMute(mute, true)

    internal fun updateDeviceMute(mute: Boolean) = updateMute(mute, false)

    private fun updateMute(mute: Boolean, apply: Boolean) {
        val currentVol = synchronized(lock) {
            muted = mute
            volume
        }
        if (apply) muteSink?.onMuteChanged(mute)
        audioListeners.forEach { it.onAudioChanged(currentVol, mute) }
    }

    private fun notifyListeners(next: TransportState) {
        listeners.forEach { it.onStateChanged(next) }
    }
}
