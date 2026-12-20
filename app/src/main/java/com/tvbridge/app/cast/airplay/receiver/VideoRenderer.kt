package com.tvbridge.app.cast.airplay.receiver

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Looper
import android.view.Surface
import com.tvbridge.app.cast.airplay.protocol.ReceiverLog
import com.tvbridge.app.cast.airplay.protocol.SequenceParameterSetRewriter
import java.nio.ByteBuffer
import java.util.ArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max

internal fun visibleExtent(size: Int?, start: Int?, end: Int?): Int? {
    if (size == null || size !in 1..8192) return null
    if (start == null || end == null || start < 0 || end < start || end >= size) return size
    return end - start + 1
}

internal class VideoRenderer {

    fun interface SizeListener {
        fun onVideoSize(width: Int, height: Int)
    }

    private class Parameters(
        val sps: ByteArray,
        val pps: ByteArray,
        val width: Int,
        val height: Int
    )

    private class Frame(
        val data: ByteArray,
        val presentationMicroseconds: Long,
        val keyFrame: Boolean
    )

    private class SurfaceChange(val surface: Surface?) {
        val handled = CountDownLatch(1)
    }

    private val queue = LinkedBlockingQueue<Any>()
    @Volatile
    private var sizeListener: SizeListener? = null
    @Volatile
    private var videoWidth = 0
    private var pendingSize: Pair<Int, Int>? = null
    @Volatile
    private var videoHeight = 0
    @Volatile
    private var awaitingKeyFrame = false
    private var thread: Thread? = null
    @Volatile
    private var running = false

    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var parameters: Parameters? = null
    private val cache = ArrayList<Frame>()
    private var cachedBytes = 0
    private var cacheValid = false
    private val bufferInfo = MediaCodec.BufferInfo()
    private var framesDecoded = 0L
    private var framesDropped = 0L
    private var lastPresentation = 0L

    @Synchronized
    fun start() {
        if (running) {
            return
        }
        running = true
        val worker = Thread({ loop() }, "VideoDecoder")
        worker.priority = Thread.MAX_PRIORITY - 1
        thread = worker
        worker.start()
    }

    @Synchronized
    fun stop() {
        running = false
        val worker = thread
        if (worker != null) {
            worker.interrupt()
            try {
                worker.join(2000)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            thread = null
        }
        queue.clear()
    }

    fun setSizeListener(listener: SizeListener?) {
        sizeListener = listener
        if (listener != null && videoWidth > 0) {
            listener.onVideoSize(videoWidth, videoHeight)
        }
    }

    fun setSurface(newSurface: Surface?) {
        val change = SurfaceChange(newSurface)
        queue.offer(change)
        if (newSurface == null && Looper.myLooper() != Looper.getMainLooper()) {
            try {
                change.handled.await(1, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun reset() {
        removeQueued(true)
        queue.offer(RESET)
    }

    private fun removeQueued(includeParameters: Boolean) {
        for (item in queue.toTypedArray()) {
            if (item is Frame || (includeParameters && item is Parameters)) {
                queue.remove(item)
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun onParameters(sps: ByteArray, pps: ByteArray, width: Int, height: Int) {
        val size = runCatching {
            androidx.media3.container.NalUnitUtil.parseSpsNalUnit(sps, 0, sps.size)
        }.getOrNull()
        val valid = size != null && size.width in 1..8192 && size.height in 1..8192
        queue.offer(Parameters(sps, pps, if (valid) size!!.width else width, if (valid) size!!.height else height))
    }

    fun onFrame(data: ByteArray, timestampNanoseconds: Long, keyFrame: Boolean) {
        if (queue.size > QUEUE_LIMIT) {
            ReceiverLog.w(TAG, "Decoder backlog of ${queue.size} items, waiting for next key frame")
            removeQueued(false)
            awaitingKeyFrame = true
        }
        if (awaitingKeyFrame) {
            if (!keyFrame) {
                return
            }
            awaitingKeyFrame = false
        }
        queue.offer(Frame(data, timestampNanoseconds / 1000, keyFrame))
    }

    private fun loop() {
        try {
            while (running) {
                var item: Any? = queue.poll()
                if (item == null) {
                    if (codec != null) {
                        drainOutput(4000)
                        continue
                    }
                    item = try {
                        queue.poll(10, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                try {
                    if (item is Frame) {
                        handleFrame(item)
                    } else if (item is Parameters) {
                        handleParameters(item)
                    } else if (item is SurfaceChange) {
                        handleSurface(item.surface)
                    } else if (item === RESET) {
                        releaseCodec()
                        parameters = null
                        pendingSize = null
                        videoWidth = 0
                        videoHeight = 0
                        clearCache()
                        awaitingKeyFrame = false
                    }
                    drainOutput(0)
                } catch (error: RuntimeException) {
                    ReceiverLog.e(TAG, "Decoder error, restarting the codec", error)
                    restartCodec()
                } finally {
                    if (item is SurfaceChange) {
                        item.handled.countDown()
                    }
                }
            }
        } catch (error: Throwable) {
            ReceiverLog.e(TAG, "Video decoder thread failed", error)
        } finally {
            running = false
            releaseCodec()
            clearCache()
            parameters = null
        }
    }

    private fun handleParameters(next: Parameters) {
        val current = parameters
        val changed = current == null || current.width != next.width || current.height != next.height ||
            !current.sps.contentEquals(next.sps) || !current.pps.contentEquals(next.pps)
        parameters = next
        if (changed) {
            clearCache()
            if (surface != null) {
                configureCodec()
            }
        }
    }

    private fun handleSurface(newSurface: Surface?) {
        if (newSurface === surface) {
            return
        }
        releaseCodec()
        surface = newSurface
        if (surface != null && parameters != null) {
            restartCodec()
        }
    }

    private fun restartCodec() {
        configureCodec()
        if (codec != null && cacheValid) {
            for (frame in ArrayList(cache)) {
                queueFrame(frame)
            }
        }
    }

    private fun handleFrame(frame: Frame) {
        if (frame.keyFrame) {
            clearCache()
            cacheValid = true
        }
        if (cacheValid) {
            cache.add(frame)
            cachedBytes += frame.data.size
            if (cache.size > MAXIMUM_CACHED_FRAMES || cachedBytes > MAXIMUM_CACHED_BYTES) {
                clearCache()
            }
        }
        if (codec != null) {
            queueFrame(frame)
        }
    }

    private fun clearCache() {
        cache.clear()
        cachedBytes = 0
        cacheValid = false
    }

    private fun configureCodec() {
        releaseCodec()
        val current = parameters
        val activeSurface = surface
        if (current == null || activeSurface == null || !activeSurface.isValid) {
            return
        }
        val width = if (current.width > 0) current.width else 1920
        val height = if (current.height > 0) current.height else 1080
        pendingSize = width to height
        try {
            val format = MediaFormat.createVideoFormat(MIME_TYPE, width, height)
            val sps = SequenceParameterSetRewriter.rewrite(current.sps)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(withStartCode(sps)))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(withStartCode(current.pps)))
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, max(width * height, 1024 * 1024))
            format.setInteger("vdec-lowlatency", 1)
            format.setInteger("vdec-no-reorder", 1)
            val decoder = MediaCodec.createDecoderByType(MIME_TYPE)
            codec = decoder
            if (Build.VERSION.SDK_INT >= 30 &&
                decoder.codecInfo.getCapabilitiesForType(MIME_TYPE)
                    .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            ) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            if (Build.VERSION.SDK_INT >= 23) {
                format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            decoder.configure(format, activeSurface, null, 0)
            decoder.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT)
            decoder.start()
            lastPresentation = 0
        } catch (error: Exception) {
            ReceiverLog.e(TAG, "Could not start the H.264 decoder", error)
            releaseCodec()
        }
    }

    private fun releaseCodec() {
        pendingSize = null
        val activeCodec = codec
        if (activeCodec != null) {
            try {
                activeCodec.stop()
            } catch (_: Exception) {
            }
            try {
                activeCodec.release()
            } catch (_: Exception) {
            }
            codec = null
        }
    }

    @Suppress("DEPRECATION")
    private fun queueFrame(frame: Frame) {
        val deadline = System.currentTimeMillis() + 500
        while (running) {
            val activeCodec = codec ?: break
            val index = try {
                activeCodec.dequeueInputBuffer(10000)
            } catch (error: RuntimeException) {
                ReceiverLog.e(TAG, "dequeueInputBuffer failed, restarting decoder", error)
                releaseCodec()
                return
            }
            if (index >= 0) {
                val buffer = if (Build.VERSION.SDK_INT >= 21) {
                    activeCodec.getInputBuffer(index)
                } else {
                    activeCodec.inputBuffers[index]
                }
                if (buffer == null || buffer.capacity() < frame.data.size) {
                    ReceiverLog.w(TAG, "Frame of ${frame.data.size} bytes does not fit the input buffer")
                    activeCodec.queueInputBuffer(index, 0, 0, frame.presentationMicroseconds, 0)
                    framesDropped++
                    return
                }
                buffer.clear()
                buffer.put(frame.data)
                val presentation = max(frame.presentationMicroseconds, lastPresentation + 1)
                lastPresentation = presentation
                activeCodec.queueInputBuffer(
                    index,
                    0,
                    frame.data.size,
                    presentation,
                    if (frame.keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                )
                return
            }
            drainOutput(0)
            if (System.currentTimeMillis() > deadline) {
                framesDropped++
                ReceiverLog.w(TAG, "No decoder input buffer for 500 ms, dropping a frame")
                return
            }
        }
    }

    private fun publishSize(width: Int, height: Int) {
        if (width !in 1..8192 || height !in 1..8192 || (width == videoWidth && height == videoHeight)) return
        videoWidth = width
        videoHeight = height
        sizeListener?.onVideoSize(width, height)
    }

    private fun drainOutput(timeoutMicroseconds: Long) {
        while (true) {
            val activeCodec = codec ?: break
            val index = try {
                activeCodec.dequeueOutputBuffer(bufferInfo, timeoutMicroseconds)
            } catch (error: RuntimeException) {
                ReceiverLog.e(TAG, "dequeueOutputBuffer failed", error)
                throw error
            }
            if (index >= 0) {
                activeCodec.releaseOutputBuffer(index, true)
                if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    pendingSize?.let {
                        pendingSize = null
                        publishSize(it.first, it.second)
                    }
                }
                framesDecoded++
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                runCatching {
                    activeCodec.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT)
                }
                val format = runCatching { activeCodec.outputFormat }.getOrNull() ?: continue
                fun value(key: String) = runCatching { format.getInteger(key) }.getOrNull()
                val width = visibleExtent(value("width"), value("crop-left"), value("crop-right"))
                val height = visibleExtent(value("height"), value("crop-top"), value("crop-bottom"))
                if (width != null && height != null) pendingSize = width to height
            } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return
            }
        }
    }

    companion object {
        private const val TAG = "VideoRenderer"
        private const val MIME_TYPE = "video/avc"
        private const val MAXIMUM_CACHED_FRAMES = 600
        private const val MAXIMUM_CACHED_BYTES = 24 * 1024 * 1024
        private const val QUEUE_LIMIT = 90
        private val RESET = Any()

        private fun withStartCode(nal: ByteArray): ByteArray {
            val result = ByteArray(nal.size + 4)
            result[3] = 1
            System.arraycopy(nal, 0, result, 4, nal.size)
            return result
        }
    }
}
