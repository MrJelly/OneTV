package com.tvbridge.app.cast.airplay.protocol

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

internal class AudioStreamReceiver @Throws(IOException::class) constructor(
    private val decryptor: MediaKeys.AudioDecryptor,
    private val listener: ReceiverListener,
    private val clientAddress: InetAddress,
    private val clientControlPort: Int,
    private val reorderWindow: Int
) {
    private val dataSocket: DatagramSocket = DatagramSocket(InetSocketAddress(0)).apply {
        receiveBufferSize = 1024 * 1024
        soTimeout = 1000
    }
    private val controlSocket: DatagramSocket = DatagramSocket(InetSocketAddress(0)).apply {
        soTimeout = 1000
    }
    private var dataThread: Thread? = null
    private var controlThread: Thread? = null
    @Volatile
    private var running: Boolean = false

    private val slots = arrayOfNulls<ByteArray>(SLOT_COUNT)
    private val slotSequence = IntArray(SLOT_COUNT)
    private val slotTimestamp = LongArray(SLOT_COUNT)
    private var initialized: Boolean = false
    private var nextSequence: Int = 0
    private var highestSequence: Int = 0
    private var resendSequence: Int = 0
    private var controlSequence: Int = 0

    private var packetsDelivered: Long = 0
    private var packetsSkipped: Long = 0
    private var resendsRequested: Long = 0
    private var packetsReceived: Long = 0

    fun dataPort(): Int {
        return dataSocket.localPort
    }

    fun controlPort(): Int {
        return controlSocket.localPort
    }

    fun start() {
        running = true
        dataThread = Thread({ receive(dataSocket, false) }, "AudioData").apply {
            priority = Thread.MAX_PRIORITY
        }
        controlThread = Thread({ receive(controlSocket, true) }, "AudioControl")
        dataThread?.start()
        controlThread?.start()
    }

    fun isRunning(): Boolean {
        return running
    }

    fun stop() {
        if (!running) {
            return
        }
        running = false
        dataSocket.close()
        controlSocket.close()
        dataThread?.interrupt()
        controlThread?.interrupt()
    }

    @Synchronized
    fun flush() {
        for (i in 0 until SLOT_COUNT) {
            slots[i] = null
        }
        initialized = false
    }

    private fun receive(socket: DatagramSocket, control: Boolean) {
        val buffer = ByteArray(2048)
        while (running) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (timeout: SocketTimeoutException) {
                continue
            } catch (error: IOException) {
                if (running) ReceiverLog.w(TAG, "Receive failed: $error")
                continue
            }
            val length = packet.length
            if (length < 12) {
                continue
            }
            val type = buffer[1].toInt() and 0x7F
            if (control) {
                if (type == 0x56 && length >= 16) {
                    enqueue(buffer, 4, length - 4)
                }
                continue
            }
            if (type == 0x60) {
                packetsReceived++
                enqueue(buffer, 0, length)
            }
        }
    }

    @Synchronized
    private fun enqueue(packet: ByteArray, offset: Int, length: Int) {
        if (length < 12) {
            return
        }
        val sequence = ((packet[offset + 2].toInt() and 0xFF) shl 8) or (packet[offset + 3].toInt() and 0xFF)
        val timestamp = ((packet[offset + 4].toLong() and 0xFFL) shl 24) or
            ((packet[offset + 5].toLong() and 0xFFL) shl 16) or
            ((packet[offset + 6].toLong() and 0xFFL) shl 8) or
            (packet[offset + 7].toLong() and 0xFFL)

        if (!initialized) {
            initialized = true
            nextSequence = sequence
            highestSequence = sequence
            resendSequence = sequence
        }
        val distance = (sequence - nextSequence).toShort().toInt()
        if (distance < 0) {
            return
        }
        if (distance >= RESET_DISTANCE) {
            ReceiverLog.w(TAG, "Sequence jumped from $nextSequence to $sequence, resetting")
            flush()
            initialized = true
            nextSequence = sequence
            highestSequence = sequence
            resendSequence = sequence
        }
        val slot = sequence % SLOT_COUNT
        if (slots[slot] != null && slotSequence[slot] == sequence) {
            return
        }
        val payload = ByteArray(length - 12)
        System.arraycopy(packet, offset + 12, payload, 0, payload.size)
        slots[slot] = payload
        slotSequence[slot] = sequence
        slotTimestamp[slot] = timestamp
        if ((sequence - highestSequence).toShort() > 0) {
            highestSequence = sequence
        }

        requestMissing()
        drain()
    }

    private fun requestMissing() {
        if (clientControlPort <= 0) {
            return
        }
        if ((resendSequence - nextSequence).toShort() < 0) {
            resendSequence = nextSequence
        }
        var first = -1
        var count = 0
        while ((resendSequence - highestSequence).toShort() < 0) {
            val slot = resendSequence % SLOT_COUNT
            val present = slots[slot] != null && slotSequence[slot] == resendSequence
            if (!present) {
                if (first < 0) first = resendSequence
                count++
            } else if (first >= 0) {
                sendResendRequest(first, count)
                first = -1
                count = 0
            }
            resendSequence = (resendSequence + 1) and 0xFFFF
        }
        if (first >= 0) {
            sendResendRequest(first, count)
        }
    }

    private fun sendResendRequest(firstSequence: Int, count: Int) {
        val request = ByteArray(8)
        request[0] = 0x80.toByte()
        request[1] = (0x55 or 0x80).toByte()
        request[2] = (controlSequence shr 8).toByte()
        request[3] = controlSequence.toByte()
        request[4] = (firstSequence shr 8).toByte()
        request[5] = firstSequence.toByte()
        request[6] = (count shr 8).toByte()
        request[7] = count.toByte()
        controlSequence = (controlSequence + 1) and 0xFFFF
        resendsRequested++
        try {
            controlSocket.send(DatagramPacket(request, request.size, clientAddress, clientControlPort))
        } catch (error: IOException) {
        }
    }

    private fun drain() {
        while (true) {
            val slot = nextSequence % SLOT_COUNT
            val payload = slots[slot]
            if (payload != null && slotSequence[slot] == nextSequence) {
                slots[slot] = null
                deliver(payload, slotTimestamp[slot])
                nextSequence = (nextSequence + 1) and 0xFFFF
                continue
            }
            val waiting = (highestSequence - nextSequence).toShort().toInt()
            if (waiting > reorderWindow) {
                packetsSkipped++
                nextSequence = (nextSequence + 1) and 0xFFFF
                continue
            }
            return
        }
    }

    private fun deliver(payload: ByteArray, timestamp: Long) {
        if (payload.size == 4 && payload[0] == 0x00.toByte() && payload[1] == 0x68.toByte() && payload[2] == 0x34.toByte() && payload[3] == 0x00.toByte()) {
            return
        }
        try {
            decryptor.decrypt(payload, 0, payload.size)
        } catch (error: Exception) {
            ReceiverLog.e(TAG, "Audio decryption failed", error)
            return
        }
        packetsDelivered++
        listener.onAudioFrame(payload, timestamp)
    }

    companion object {
        private const val TAG = "Audio"
        private const val SLOT_COUNT = 1024
        private const val RESET_DISTANCE = 512
    }
}
