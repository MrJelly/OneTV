package com.tvbridge.app.cast.airplay.receiver

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.tvbridge.app.cast.airplay.protocol.ReceiverLog
import com.tvbridge.app.cast.airplay.protocol.SequenceParameterSetRewriter
import java.nio.ByteBuffer
import java.util.ArrayDeque

internal fun visibleExtent(size: Int?, start: Int?, end: Int?): Int? {
    if (size == null || size !in 1..8192) return null
    if (start == null || end == null || start < 0 || end < start || end >= size) return size
    return end - start + 1
}

internal class MirrorFrames {
    class Frame(val data: ByteArray, val timestamp: Long, val key: Boolean)

    private val pending = ArrayDeque<Frame>()
    private val history = ArrayDeque<Frame>()
    private var historyBytes = 0
    private var waitingForKey = true
    var queuedBytes = 0
        private set
    var replayUntil: Frame? = null
        private set

    fun clear() {
        pending.clear()
        queuedBytes = 0
        history.clear()
        historyBytes = 0
        replayUntil = null
        waitingForKey = true
    }

    fun offer(frame: Frame): Boolean {
        if (pending.size >= 90 || queuedBytes + frame.data.size > 4 * 1024 * 1024 && pending.isNotEmpty()) {
            clear()
        }
        if (waitingForKey && !frame.key) return false
        if (frame.key) {
            waitingForKey = false
            history.clear()
            historyBytes = 0
        }
        if (frame.key || history.isNotEmpty()) {
            historyBytes += frame.data.size
            if (history.size < 60 && historyBytes <= 2 * 1024 * 1024) history.addLast(frame)
            else {
                history.clear()
                historyBytes = 0
            }
        }
        pending.addLast(frame)
        queuedBytes += frame.data.size
        return true
    }

    fun replay() {
        pending.clear()
        pending.addAll(history)
        queuedBytes = historyBytes
        replayUntil = history.peekLast()
        waitingForKey = history.isEmpty()
    }

    fun poll(): Frame? = pending.pollFirst()?.also {
        queuedBytes -= it.data.size
        if (it === replayUntil) replayUntil = null
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class VideoRenderer(private val context: android.content.Context? = null) {
    private var timing: androidx.media3.exoplayer.video.VideoFrameReleaseHelper? = null
    private class Parameters(val sps: ByteArray, val pps: ByteArray, val width: Int, val height: Int)
    private val lock = Object()
    private val frames = MirrorFrames()
    private var surface: Surface? = null
    private var parameters: Parameters? = null
    private var worker: HandlerThread? = null
    private var handler: Handler? = null
    private var scheduled = false
    private var active = -1
    private var retried = false
    private val step = Runnable {
        try {
            decode()
        } finally {
            synchronized(lock) {
                scheduled = false
                if (active != generation || inFlight.isNotEmpty() ||
                    surface != null && parameters != null && frames.queuedBytes > 0) wake()
            }
        }
    }

    private fun wake() {
        lock.notifyAll()
        if (running && !scheduled) scheduled = handler?.post(step) == true
    }
    @Volatile private var running = false
    @Volatile private var generation = 0
    var onPicture: ((Int, Int, Int) -> Unit)? = null

    private var codec: MediaCodec? = null
    private val info = MediaCodec.BufferInfo()
    private val inFlight = ArrayDeque<Long>()
    private var lastOutput = 0L
    private var anchor = 0L
    private var lastPts = 0L
    private var renderFrom = 0L
    private var width = 0
    private var height = 0
    private var picturePending = true

    fun isCurrent(token: Int) = running && token == generation

    @Synchronized fun start() {
        if (worker?.isAlive == true) return
        val thread = HandlerThread("OneMirrorVideo").apply { start() }
        worker = thread
        synchronized(lock) {
            handler = Handler(thread.looper)
            running = true
        }
    }

    @Synchronized fun stop() {
        synchronized(lock) {
            running = false
            surface = null
            reset()
            handler?.post { release() }
            handler = null
            worker?.quitSafely()
        }
        try { worker?.join(1500) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    fun setSurface(next: Surface?) {
        synchronized(lock) {
            if (!running || surface === next) return
            if (surface != null || frames.replayUntil != null) frames.replay()
            surface = next
            generation++
            wake()
        }
    }

    fun reset() {
        synchronized(lock) {
            generation++
            parameters = null
            frames.clear()
            wake()
        }
    }

    fun onParameters(sps: ByteArray, pps: ByteArray, width: Int, height: Int) {
        if (sps.isEmpty() || pps.isEmpty()) return
        val size = runCatching { androidx.media3.container.NalUnitUtil.parseSpsNalUnit(sps, 0, sps.size) }.getOrNull()
        val w = size?.width?.takeIf { it in 1..8192 } ?: width.takeIf { it in 1..8192 } ?: 1280
        val h = size?.height?.takeIf { it in 1..8192 } ?: height.takeIf { it in 1..8192 } ?: 720
        synchronized(lock) {
            if (!running) return
            val old = parameters
            if (old != null) {
                if (old.sps.contentEquals(sps) && old.pps.contentEquals(pps)) return
                frames.clear()
            }
            parameters = Parameters(sps, pps, w, h)
            generation++
            wake()
        }
    }

    fun onFrame(data: ByteArray, timestampNanoseconds: Long, keyFrame: Boolean) {
        synchronized(lock) {
            if (!running || data.isEmpty()) return
            if (frames.offer(MirrorFrames.Frame(data, timestampNanoseconds, keyFrame))) wake()
        }
    }

    private fun framesReady() = synchronized(lock) { frames.replayUntil == null }

    private fun decode() {
        if (!running) return
        if (active != generation) {
            release()
            active = generation
            retried = false
        }
        try {
            val frame = synchronized(lock) {
                if (!isCurrent(active) || surface == null || parameters == null) return
                frames.poll()
            }
            if (frame != null) {
                if (codec == null) {
                    val setup = synchronized(lock) {
                        if (!isCurrent(active)) return
                        parameters!! to surface!!
                    }
                    configure(setup.first, setup.second, retried)
                }
                feed(frame, active)
            }
            if (isCurrent(active)) drain(active, if (frame == null) 10_000L else 0L)
            if (!picturePending && frame?.key == true && framesReady()) retried = false
        } catch (error: Exception) {
            if (!isCurrent(active)) return
            ReceiverLog.e(TAG, "Mirror decoder failed, replay=${!retried}", error)
            synchronized(lock) {
                if (isCurrent(active)) {
                    if (retried) frames.clear() else frames.replay()
                    active = ++generation
                    retried = true
                }
            }
            release()
        }
    }

    private fun configure(config: Parameters, target: Surface, fallback: Boolean) {
        check(target.isValid) { "Mirror surface unavailable" }
        width = config.width
        height = config.height
        val format = MediaFormat.createVideoFormat(MIME_TYPE, width, height)
        val sps = if (fallback) config.sps else SequenceParameterSetRewriter.rewrite(config.sps)
        format.setByteBuffer("csd-0", withStartCode(sps))
        format.setByteBuffer("csd-1", withStartCode(config.pps))
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, (width * height).coerceIn(1024 * 1024, 4 * 1024 * 1024))
        val decoder = MediaCodec.createDecoderByType(MIME_TYPE)
        codec = decoder
        if (!fallback && Build.VERSION.SDK_INT >= 30 &&
            decoder.codecInfo.getCapabilitiesForType(MIME_TYPE).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
        ) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        if (!fallback && Build.VERSION.SDK_INT >= 23) format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        decoder.configure(format, target, null, 0)
        decoder.start()
        timing = context?.let { androidx.media3.exoplayer.video.VideoFrameReleaseHelper(it) }
        timing?.onStarted()
        decoder.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT)
    }

    private fun release() {
        val decoder = codec
        codec = null
        timing?.onStopped()
        timing = null
        if (decoder != null) {
            runCatching { decoder.stop() }
            runCatching { decoder.release() }
        }
        inFlight.clear()
        picturePending = true
        anchor = 0
        lastPts = 0
        renderFrom = 0
    }

    @Suppress("DEPRECATION")
    private fun feed(frame: MirrorFrames.Frame, token: Int) {
        val decoder = codec ?: return
        val deadline = System.nanoTime() + STALL_NS
        while (isCurrent(token)) {
            check(System.nanoTime() < deadline) { "Mirror input stalled" }
            val index = decoder.dequeueInputBuffer(5_000)
            if (index < 0) {
                drain(token, 0)
                continue
            }
            val buffer = if (Build.VERSION.SDK_INT >= 21) decoder.getInputBuffer(index) else decoder.inputBuffers[index]
            check(buffer != null && buffer.capacity() >= frame.data.size) { "Mirror input too large: ${frame.data.size}" }
            buffer.clear()
            buffer.put(frame.data)
            val now = System.nanoTime() / 1000
            val source = frame.timestamp / 1000
            if (anchor == 0L || source + anchor - now !in -150_000L..150_000L) {
                anchor = now + 80_000 - source
                timing?.onPositionReset()
            }
            val pts = maxOf(source + anchor, lastPts + 1)
            lastPts = pts
            if (!framesReady()) renderFrom = pts + 1
            decoder.queueInputBuffer(index, 0, frame.data.size, pts, if (frame.key) MediaCodec.BUFFER_FLAG_SYNC_FRAME else 0)
            if (inFlight.isEmpty()) lastOutput = System.nanoTime()
            check(inFlight.size < 90) { "Mirror decoder stopped returning timestamps" }
            inFlight.addLast(pts)
            return
        }
    }

    private fun drain(token: Int, waitUs: Long) {
        val decoder = codec ?: return
        var timeout = waitUs
        while (isCurrent(token)) {
            val index = decoder.dequeueOutputBuffer(info, timeout)
            timeout = 0
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = decoder.outputFormat
                fun value(key: String) = runCatching { format.getInteger(key) }.getOrNull()
                val w = visibleExtent(value("width"), value("crop-left"), value("crop-right"))
                val h = visibleExtent(value("height"), value("crop-top"), value("crop-bottom"))
                if (w != null && h != null && (width != w || height != h)) {
                    width = w
                    height = h
                    picturePending = true
                }
                continue
            }
            if (index < 0 && index != MediaCodec.INFO_TRY_AGAIN_LATER) continue
            if (index < 0) {
                if (inFlight.isNotEmpty() && System.nanoTime() - lastOutput > STALL_NS) {
                    check(!picturePending && inFlight.size < 4) { "Mirror output stalled" }
                    inFlight.clear()
                }
                return
            }
            val pts = info.presentationTimeUs
            val frame = info.flags and (MediaCodec.BUFFER_FLAG_CODEC_CONFIG or MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0
            if (frame) {
                while (inFlight.isNotEmpty() && inFlight.first <= pts) inFlight.removeFirst()
                lastOutput = System.nanoTime()
            }
            val render = frame && isCurrent(token) && pts >= renderFrom &&
                (picturePending || System.nanoTime() / 1000 - pts <= 80_000)
            if (!render) {
                decoder.releaseOutputBuffer(index, false)
                continue
            }
            timing?.onNextFrame(pts)
            val now = System.nanoTime()
            val target = (pts * 1000).coerceIn(now, now + 100_000_000L)
            val releaseAt = timing?.adjustReleaseTime(target) ?: target
            if (Build.VERSION.SDK_INT >= 21) {
                decoder.releaseOutputBuffer(index, releaseAt)
            } else {
                synchronized(lock) {
                    while (isCurrent(token)) {
                        val waitMs = (releaseAt - System.nanoTime()) / 1_000_000L
                        if (waitMs <= 0) break
                        lock.wait(waitMs)
                    }
                }
                decoder.releaseOutputBuffer(index, isCurrent(token))
            }
            if (picturePending && isCurrent(token)) {
                picturePending = false
                onPicture?.invoke(token, width, height)
            }
        }
    }

    companion object {
        private const val TAG = "VideoRenderer"
        private const val MIME_TYPE = "video/avc"
        private const val STALL_NS = 2_000_000_000L
        private fun withStartCode(nal: ByteArray): ByteBuffer =
            ByteBuffer.wrap(ByteArray(nal.size + 4).also {
                it[3] = 1
                System.arraycopy(nal, 0, it, 4, nal.size)
            })
    }
}
