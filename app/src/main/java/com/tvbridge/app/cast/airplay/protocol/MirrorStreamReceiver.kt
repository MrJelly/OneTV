package com.tvbridge.app.cast.airplay.protocol

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException

internal class MirrorStreamReceiver @Throws(IOException::class) constructor(
    private val decryptor: MediaKeys.MirrorDecryptor,
    private val listener: ReceiverListener,
    private val peer: InetAddress,
    private val onEnded: (MirrorStreamReceiver) -> Unit,
) {

    private val serverSocket: ServerSocket = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(0))
    }
    private var thread: Thread? = null
    @Volatile
    private var running = false
    @Volatile
    private var connection: Socket? = null

    private var framesReceived = 0L
    private var bytesReceived = 0L

    fun localPort(): Int = serverSocket.localPort

    fun start() {
        running = true
        thread = Thread({
            try {
                receive()
            } catch (error: Exception) {
                if (running) {
                    ReceiverLog.w(TAG, "Mirroring stream ended: $error")
                }
            } catch (error: OutOfMemoryError) {
                if (running) {
                    ReceiverLog.w(TAG, "Mirroring stream ended: $error")
                }
            } finally {
                closeQuietly()
                if (running) onEnded(this@MirrorStreamReceiver)
            }
        }, "MirrorStreamReceiver").apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
    }

    fun stop() {
        running = false
        closeQuietly()
        thread?.interrupt()
    }

    private fun closeQuietly() {
        try {
            serverSocket.close()
        } catch (_: IOException) {
        }
        val current = connection
        if (current != null) {
            try {
                current.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun acceptPeer(): Socket {
        val deadline = System.nanoTime() + 30_000_000_000L
        while (running) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) break
            serverSocket.soTimeout = (remaining / 1_000_000L).coerceAtLeast(1L).toInt()
            val socket = serverSocket.accept()
            if (socket.inetAddress == peer) return socket
            socket.close()
        }
        throw java.net.SocketTimeoutException("Mirroring peer did not connect")
    }

    @Throws(Exception::class)
    private fun receive() {
        val socket = acceptPeer()
        connection = socket
        if (!running) {
            socket.close()
            return
        }
        socket.tcpNoDelay = true
        socket.receiveBufferSize = 1024 * 1024
        val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 256 * 1024))
        val header = ByteArray(HEADER_SIZE)
        var stopping = false

        while (running) {
            try {
                input.readFully(header)
            } catch (_: EOFException) {
                return
            } catch (_: SocketException) {
                return
            }
            val payloadSize = readIntLittleEndian(header, 0)
            val payloadType = header[4].toInt() and 0xFF
            val payloadOption = header[6].toInt() and 0xFF
            if (payloadSize < 0 || payloadSize > MAXIMUM_PAYLOAD) {
                throw IOException("Invalid mirroring payload size $payloadSize")
            }
            val payload = ByteArray(payloadSize)
            input.readFully(payload)
            bytesReceived += HEADER_SIZE + payloadSize

            when (payloadType) {
                0x00 -> {
                    if (stopping) {
                        stopping = false
                        socket.soTimeout = 0
                    }
                    decryptor.decrypt(payload, 0, payloadSize)
                    handleVideo(payload, readLongLittleEndian(header, 8))
                }
                0x01 -> {
                    val stop = payloadOption == 0x56 || payloadOption == 0x5E
                    if (stop != stopping) {
                        stopping = stop
                        socket.soTimeout = if (stop) 3000 else 0
                    }
                    if (!stop) handleParameterSets(header, payload, payloadOption)
                }
            }
        }
    }

    private fun handleVideo(payload: ByteArray, timestamp: Long) {
        var keyFrame = false
        var position = 0
        while (position + 4 <= payload.size) {
            val nalLength = ((payload[position].toInt() and 0xFF) shl 24) or
                ((payload[position + 1].toInt() and 0xFF) shl 16) or
                ((payload[position + 2].toInt() and 0xFF) shl 8) or
                (payload[position + 3].toInt() and 0xFF)
            if (nalLength <= 0 || nalLength > payload.size - position - 4) {
                ReceiverLog.w(
                    TAG,
                    "Dropping frame with invalid NAL length $nalLength at $position of ${payload.size} (decryption out of step?)",
                )
                return
            }
            payload[position] = 0
            payload[position + 1] = 0
            payload[position + 2] = 0
            payload[position + 3] = 1
            val nalType = payload[position + 4].toInt() and 0x1F
            if (nalType == 5) {
                keyFrame = true
            }
            position += 4 + nalLength
        }
        framesReceived++
        listener.onVideoFrame(payload, TimingClient.ntpToNanoseconds(timestamp), keyFrame)
    }

    private fun handleParameterSets(header: ByteArray, payload: ByteArray, payloadOption: Int) {
        if (payload.size < 11) {
            return
        }
        val spsLength = ((payload[6].toInt() and 0xFF) shl 8) or (payload[7].toInt() and 0xFF)
        if (8 + spsLength + 3 > payload.size) {
            ReceiverLog.w(TAG, "Malformed SPS/PPS packet")
            return
        }
        val sps = ByteArray(spsLength)
        System.arraycopy(payload, 8, sps, 0, spsLength)
        val ppsOffset = 8 + spsLength + 1
        val ppsLength = ((payload[ppsOffset].toInt() and 0xFF) shl 8) or (payload[ppsOffset + 1].toInt() and 0xFF)
        if (ppsOffset + 2 + ppsLength > payload.size) {
            ReceiverLog.w(TAG, "Malformed PPS in parameter packet")
            return
        }
        val pps = ByteArray(ppsLength)
        System.arraycopy(payload, ppsOffset + 2, pps, 0, ppsLength)

        val width = Float.fromBits(readIntLittleEndian(header, 56)).toInt()
        val height = Float.fromBits(readIntLittleEndian(header, 60)).toInt()
        val sourceWidth = Float.fromBits(readIntLittleEndian(header, 40)).toInt()
        val sourceHeight = Float.fromBits(readIntLittleEndian(header, 44)).toInt()
        ReceiverLog.i(TAG, "Video parameters option=$payloadOption size=${width}x$height source=${sourceWidth}x$sourceHeight")
        listener.onVideoParameters(sps, pps, width, height)
    }

    companion object {
        private const val TAG = "Mirror"
        private const val HEADER_SIZE = 128
        private const val MAXIMUM_PAYLOAD = 8 * 1024 * 1024

        private fun readIntLittleEndian(data: ByteArray, offset: Int): Int {
            return (data[offset].toInt() and 0xFF) or
                ((data[offset + 1].toInt() and 0xFF) shl 8) or
                ((data[offset + 2].toInt() and 0xFF) shl 16) or
                ((data[offset + 3].toInt() and 0xFF) shl 24)
        }

        private fun readLongLittleEndian(data: ByteArray, offset: Int): Long {
            return (readIntLittleEndian(data, offset).toLong() and 0xFFFFFFFFL) or
                (readIntLittleEndian(data, offset + 4).toLong() shl 32)
        }
    }
}
