package com.tvbridge.app.cast.airplay.receiver

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import com.tvbridge.app.cast.airplay.protocol.AlacDecoder
import com.tvbridge.app.cast.airplay.protocol.ReceiverLog
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

internal class AudioRenderer {

    private val queue = LinkedBlockingDeque<Any>()
    private var thread: Thread? = null
    @Volatile
    private var running = false
    @Volatile
    private var volume = 1.0f

    private var compressionType = 0
    private var samplesPerFrame = 0
    private var queueLimit = 0
    private var lowLatency = false

    private var track: AudioTrack? = null
    private var codec: MediaCodec? = null
    private var alacDecoder: AlacDecoder? = null
    private var alacOutput: ShortArray? = null
    private var pcmBuffer = ByteArray(16384)
    private val bufferInfo = MediaCodec.BufferInfo()
    private var appliedVolume = -1f
    private var decodeErrors = 0L
    private var framesWritten = 0L
    private var trackBufferFrames = 0

    @Synchronized
    fun start(compressionType: Int, samplesPerFrame: Int, screenAudio: Boolean) {
        stop()
        this.compressionType = compressionType
        this.samplesPerFrame = samplesPerFrame
        val frameMilliseconds = max(1, (if (samplesPerFrame > 0) samplesPerFrame else 352) * 1000 / SAMPLE_RATE)
        lowLatency = screenAudio
        queueLimit = if (screenAudio) max(4, 150 / frameMilliseconds) else max(64, 4000 / frameMilliseconds)
        queue.clear()
        framesWritten = 0
        running = true
        val worker = Thread({ loop() }, "AudioPlayback")
        worker.priority = Thread.MAX_PRIORITY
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

    fun onFrame(frame: ByteArray) {
        if (!running) {
            return
        }
        while (queue.size >= queueLimit) {
            queue.pollFirst()
        }
        queue.offerLast(frame)
    }

    fun flush() {
        queue.clear()
        queue.offerLast(FLUSH)
    }

    fun setVolume(decibels: Float) {
        volume = if (decibels <= -144f) {
            0f
        } else {
            10.0.pow(max(decibels, -30f) / 20.0).toFloat()
        }
    }

    private fun loop() {
        try {
            openOutput()
            openDecoder()
            while (running) {
                val item: Any? = try {
                    queue.pollFirst(20, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                }
                try {
                    applyVolume()
                    if (item === FLUSH) {
                        flushOutput()
                    } else if (item is ByteArray) {
                        decode(item)
                    }
                    drainCodec(0)
                } catch (error: RuntimeException) {
                    decodeErrors++
                    ReceiverLog.w(TAG, "Audio output error $decodeErrors: $error")
                    if (codec != null) {
                        val broken = codec
                        codec = null
                        runCatching { broken?.stop() }
                        runCatching { broken?.release() }
                        runCatching { openDecoder() }
                    }
                }
            }
        } catch (error: Throwable) {
            ReceiverLog.e(TAG, "Audio playback thread failed", error)
        } finally {
            release()
        }
    }

    @Suppress("DEPRECATION")
    private fun openOutput() {
        val minimum = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        var size = max(minimum * 3 / 2, 8192)
        size -= size % 4
        trackBufferFrames = size / (2 * CHANNELS)
        val audioTrack = AudioTrack(
            AudioManager.STREAM_MUSIC,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
            size,
            AudioTrack.MODE_STREAM
        )
        track = audioTrack
        audioTrack.play()
    }

    @Throws(Exception::class)
    private fun openDecoder() {
        when (compressionType) {
            COMPRESSION_ALAC -> {
                val decoder = AlacDecoder.forAirPlay(samplesPerFrame)
                alacDecoder = decoder
                alacOutput = ShortArray(decoder.maximumOutputSamples())
            }
            COMPRESSION_AAC_ELD -> openAacDecoder(
                byteArrayOf(0xF8.toByte(), 0xE8.toByte(), 0x50, 0x00),
                MediaCodecInfo.CodecProfileLevel.AACObjectELD
            )
            COMPRESSION_AAC_LC -> openAacDecoder(
                byteArrayOf(0x12, 0x10),
                MediaCodecInfo.CodecProfileLevel.AACObjectLC
            )
            COMPRESSION_PCM -> Unit
            else -> ReceiverLog.w(TAG, "Unsupported audio compression type $compressionType")
        }
    }

    @Throws(Exception::class)
    private fun openAacDecoder(audioSpecificConfig: ByteArray, profile: Int) {
        val format = MediaFormat.createAudioFormat("audio/mp4a-latm", SAMPLE_RATE, CHANNELS)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(audioSpecificConfig))
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, profile)
        format.setInteger(MediaFormat.KEY_IS_ADTS, 0)
        val decoder = try {
            MediaCodec.createByCodecName("OMX.google.aac.decoder")
        } catch (_: Exception) {
            MediaCodec.createDecoderByType("audio/mp4a-latm")
        }
        codec = decoder
        decoder.configure(format, null, null, 0)
        decoder.start()
    }

    @Suppress("DEPRECATION")
    private fun decode(frame: ByteArray) {
        try {
            val activeCodec = codec
            val activeAlac = alacDecoder
            if (activeCodec != null) {
                val index = activeCodec.dequeueInputBuffer(20000)
                if (index < 0) {
                    return
                }
                val input = if (Build.VERSION.SDK_INT >= 21) {
                    activeCodec.getInputBuffer(index)!!
                } else {
                    activeCodec.inputBuffers[index]
                }
                input.clear()
                if (frame.size > input.remaining()) {
                    activeCodec.queueInputBuffer(index, 0, 0, 0, 0)
                    return
                }
                input.put(frame)
                activeCodec.queueInputBuffer(index, 0, frame.size, 0, 0)
                drainCodec(5000)
            } else if (activeAlac != null) {
                val output = alacOutput!!
                val frames = activeAlac.decode(frame, 0, frame.size, output)
                writeShorts(output, frames * CHANNELS)
            } else if (compressionType == COMPRESSION_PCM) {
                var i = 0
                while (i + 1 < frame.size) {
                    val high = frame[i]
                    frame[i] = frame[i + 1]
                    frame[i + 1] = high
                    i += 2
                }
                writeBytes(frame, frame.size - (frame.size and 1))
            }
        } catch (error: Exception) {
            decodeErrors++
            if (decodeErrors <= 5 || decodeErrors % 100 == 0L) {
                ReceiverLog.w(TAG, "Audio decode error $decodeErrors: $error")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun drainCodec(initialTimeoutMicroseconds: Long) {
        var timeoutMicroseconds = initialTimeoutMicroseconds
        while (true) {
            val activeCodec = codec ?: break
            val index = activeCodec.dequeueOutputBuffer(bufferInfo, timeoutMicroseconds)
            if (index >= 0) {
                if (bufferInfo.size > 0) {
                    val output = if (Build.VERSION.SDK_INT >= 21) {
                        activeCodec.getOutputBuffer(index)!!
                    } else {
                        activeCodec.outputBuffers[index]
                    }
                    if (pcmBuffer.size < bufferInfo.size) {
                        pcmBuffer = ByteArray(bufferInfo.size)
                    }
                    output.position(bufferInfo.offset)
                    output.get(pcmBuffer, 0, bufferInfo.size)
                    activeCodec.releaseOutputBuffer(index, false)
                    writeBytes(pcmBuffer, bufferInfo.size)
                } else {
                    activeCodec.releaseOutputBuffer(index, false)
                }
                timeoutMicroseconds = 0
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return
            }
        }
    }

    private fun admit(sampleFrames: Int): Boolean {
        val played = track!!.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val backlog = max(0L, framesWritten - played)
        if (lowLatency && played > 0 && backlog > trackBufferFrames + BACKLOG_ALLOWANCE_FRAMES) {
            return false
        }
        return true
    }

    private fun writeBytes(data: ByteArray, length: Int) {
        val sampleFrames = length / (2 * CHANNELS)
        if (!admit(sampleFrames)) {
            return
        }
        val activeTrack = track!!
        var written = 0
        while (written < length && running) {
            val result = activeTrack.write(data, written, length - written)
            if (result <= 0) {
                break
            }
            written += result
        }
        framesWritten += (written / (2 * CHANNELS)).toLong()
    }

    private fun writeShorts(data: ShortArray, length: Int) {
        if (!admit(length / CHANNELS)) {
            return
        }
        val activeTrack = track!!
        var written = 0
        while (written < length && running) {
            val result = activeTrack.write(data, written, length - written)
            if (result <= 0) {
                break
            }
            written += result
        }
        framesWritten += (written / CHANNELS).toLong()
    }

    @Suppress("DEPRECATION")
    private fun applyVolume() {
        val current = volume
        val activeTrack = track
        if (current != appliedVolume && activeTrack != null) {
            if (Build.VERSION.SDK_INT >= 21) {
                activeTrack.setVolume(current)
            } else {
                activeTrack.setStereoVolume(current, current)
            }
            appliedVolume = current
        }
    }

    private fun flushOutput() {
        val activeTrack = track
        if (activeTrack != null) {
            activeTrack.pause()
            activeTrack.flush()
            activeTrack.play()
            framesWritten = 0
        }
        val activeCodec = codec
        if (activeCodec != null) {
            try {
                activeCodec.flush()
            } catch (error: Exception) {
                ReceiverLog.w(TAG, "Codec flush failed: $error")
            }
        }
    }

    private fun release() {
        appliedVolume = -1f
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
        alacDecoder = null
        val activeTrack = track
        if (activeTrack != null) {
            try {
                activeTrack.pause()
                activeTrack.flush()
                activeTrack.stop()
            } catch (_: Exception) {
            }
            try {
                activeTrack.release()
            } catch (_: Exception) {
            }
            track = null
        }
    }

    companion object {
        private const val TAG = "AudioRenderer"
        private const val SAMPLE_RATE = 44100
        private const val CHANNELS = 2
        private const val COMPRESSION_PCM = 1
        private const val COMPRESSION_ALAC = 2
        private const val COMPRESSION_AAC_LC = 4
        private const val COMPRESSION_AAC_ELD = 8
        private const val BACKLOG_ALLOWANCE_FRAMES = SAMPLE_RATE / 20
        private val FLUSH = Any()
    }
}
