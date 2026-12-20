package com.tvbridge.app.cast.airplay.protocol

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

internal class TimingClient @Throws(IOException::class) constructor(
    private val clientAddress: InetAddress,
    private val clientPort: Int,
) {

    private val socket: DatagramSocket = DatagramSocket(InetSocketAddress(0)).apply {
        soTimeout = 500
    }
    private var thread: Thread? = null
    @Volatile
    private var running = false
    @Volatile
    private var offsetNanoseconds = 0L

    fun localPort(): Int = socket.localPort

    fun start() {
        running = true
        thread = Thread({ loop() }, "TimingClient").also { it.start() }
    }

    fun stop() {
        running = false
        socket.close()
        thread?.interrupt()
    }

    fun offsetNanoseconds(): Long = offsetNanoseconds

    private fun loop() {
        val buffer = ByteArray(128)
        var nextRequest = 0L
        while (running) {
            val now = System.currentTimeMillis()
            if (clientPort > 0 && now >= nextRequest) {
                sendRequest()
                nextRequest = now + REQUEST_INTERVAL_MILLISECONDS
            }
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (error: IOException) {
                if (running) ReceiverLog.w(TAG, "Receive failed: $error")
                continue
            }
            if (packet.length < 32) {
                continue
            }
            val type = buffer[1].toInt() and 0x7F
            val receiveTime = ntpNow()
            if (type == 0x53) {
                val originate = readLong(buffer, 8)
                val remoteReceive = readLong(buffer, 16)
                val remoteTransmit = readLong(buffer, 24)
                val offset = ((remoteReceive - originate) + (remoteTransmit - receiveTime)) / 2
                offsetNanoseconds = ntpToNanoseconds(offset)
            } else if (type == 0x52) {
                val reply = ByteArray(32)
                reply[0] = 0x80.toByte()
                reply[1] = 0xD3.toByte()
                reply[3] = 7
                System.arraycopy(buffer, 24, reply, 8, 8)
                writeLong(reply, 16, receiveTime)
                writeLong(reply, 24, ntpNow())
                try {
                    socket.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                } catch (error: IOException) {
                    ReceiverLog.w(TAG, "Reply failed: $error")
                }
            }
        }
    }

    private fun sendRequest() {
        val request = ByteArray(32)
        request[0] = 0x80.toByte()
        request[1] = 0xD2.toByte()
        request[3] = 7
        writeLong(request, 24, ntpNow())
        try {
            socket.send(DatagramPacket(request, request.size, clientAddress, clientPort))
        } catch (error: IOException) {
            if (running) ReceiverLog.w(TAG, "Request failed: $error")
        }
    }

    companion object {
        private const val TAG = "Timing"
        private const val SECONDS_FROM_1900_TO_1970 = 2208988800L
        private const val REQUEST_INTERVAL_MILLISECONDS = 3000

        fun ntpNow(): Long {
            val milliseconds = System.currentTimeMillis()
            val seconds = milliseconds / 1000 + SECONDS_FROM_1900_TO_1970
            val fraction = ((milliseconds % 1000) shl 32) / 1000
            return (seconds shl 32) or fraction
        }

        fun ntpToNanoseconds(ntp: Long): Long {
            val seconds = ntp shr 32
            val fraction = ntp and 0xFFFFFFFFL
            return seconds * 1000000000L + ((fraction * 1000000000L) ushr 32)
        }

        private fun readLong(data: ByteArray, offset: Int): Long {
            var value = 0L
            for (i in 0 until 8) {
                value = (value shl 8) or (data[offset + i].toLong() and 0xFFL)
            }
            return value
        }

        private fun writeLong(data: ByteArray, offset: Int, value: Long) {
            var current = value
            for (i in 7 downTo 0) {
                data[offset + i] = current.toByte()
                current = current ushr 8
            }
        }
    }
}
