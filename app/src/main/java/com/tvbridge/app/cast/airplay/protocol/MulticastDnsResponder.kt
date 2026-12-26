package com.tvbridge.app.cast.airplay.protocol

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.nio.charset.Charset
import java.util.ArrayList
import java.util.Locale

class MulticastDnsResponder(
    private val address: InetAddress,
    private val networkInterface: NetworkInterface?,
    private val hostName: String,
    private val services: List<Service>
) {

    class Service(
        internal val instanceName: String,
        internal val serviceType: String,
        internal val port: Int,
        internal val txtRecord: ByteArray
    ) {
        internal fun fullName(): String = "$instanceName.$serviceType"
    }

    @Volatile
    private var socket: MulticastSocket? = null
    private var thread: Thread? = null
    @Volatile
    private var running = false

    @Suppress("DEPRECATION")
    @Synchronized
    @Throws(IOException::class)
    fun start() {
        val multicastSocket = MulticastSocket(null as SocketAddress?)
        try {
            multicastSocket.reuseAddress = true
            multicastSocket.bind(InetSocketAddress(PORT))
            multicastSocket.timeToLive = 255
            if (networkInterface != null) {
                multicastSocket.networkInterface = networkInterface
                try {
                    multicastSocket.joinGroup(InetSocketAddress(InetAddress.getByName(GROUP), PORT), networkInterface)
                } catch (_: IOException) {
                    multicastSocket.joinGroup(InetAddress.getByName(GROUP))
                }
            } else {
                multicastSocket.joinGroup(InetAddress.getByName(GROUP))
            }
            multicastSocket.soTimeout = 1000
        } catch (error: Exception) {
            multicastSocket.close()
            throw error
        }
        socket = multicastSocket
        running = true
        val worker = Thread({ serve() }, "MulticastDnsResponder")
        thread = worker
        worker.start()
    }

    @Synchronized
    fun stop() {
        running = false
        val current = socket
        if (current != null) {
            try {
                sendMulticast(buildAnnouncement(0))
            } catch (error: Exception) {
                ReceiverLog.w(TAG, "Goodbye announcement failed", error)
            }
            current.close()
            socket = null
        }
        val worker = thread
        if (worker != null) {
            worker.interrupt()
            thread = null
        }
    }

    private fun serve() {
        val announcementTimes = longArrayOf(0L, 1000L, 3000L)
        var announcementIndex = 0
        val startTime = System.currentTimeMillis()
        val buffer = ByteArray(9000)
        while (running) {
            val elapsed = System.currentTimeMillis() - startTime
            if (announcementIndex < announcementTimes.size && elapsed >= announcementTimes[announcementIndex]) {
                try {
                    sendMulticast(buildAnnouncement(-1))
                } catch (error: IOException) {
                    ReceiverLog.w(TAG, "Announcement failed", error)
                }
                announcementIndex++
            }
            val current = socket ?: break
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                current.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (error: IOException) {
                if (running) {
                    ReceiverLog.w(TAG, "Receive failed", error)
                }
                continue
            }
            try {
                handleQuery(packet)
            } catch (error: Exception) {
            }
        }
    }

    @Throws(IOException::class)
    private fun sendMulticast(message: ByteArray) {
        val current = socket ?: return
        current.send(DatagramPacket(message, message.size, InetAddress.getByName(GROUP), PORT))
    }

    @Throws(IOException::class)
    private fun handleQuery(packet: DatagramPacket) {
        val data = packet.data
        val length = packet.length
        if (length < 12) {
            return
        }
        val flags = readShort(data, 2)
        if ((flags and 0x8000) != 0) {
            return
        }
        val questionCount = readShort(data, 4)
        var position = 12

        val answer = Message()
        var unicastRequested = false
        var i = 0
        while (i < questionCount && position < length) {
            val name = StringBuilder()
            position = readName(data, position, length, name)
            if (position + 4 > length) break
            val type = readShort(data, position)
            val questionClass = readShort(data, position + 2)
            position += 4
            if ((questionClass and 0x8000) != 0) {
                unicastRequested = true
            }
            appendAnswers(name.toString().lowercase(Locale.US), type, answer)
            i++
        }
        if (answer.isEmpty()) {
            return
        }

        val legacyUnicast = packet.port != PORT
        val response = answer.encode(if (legacyUnicast) readShort(data, 0) else 0, legacyUnicast)
        val current = socket
        if (current != null && (legacyUnicast || unicastRequested)) {
            current.send(DatagramPacket(response, response.size, packet.address, packet.port))
        }
        if (!legacyUnicast) {
            sendMulticast(response)
        }
    }

    private fun appendAnswers(name: String, type: Int, message: Message) {
        val host = hostName.lowercase(Locale.US)
        if (name == host && (type == TYPE_A || type == TYPE_ANY)) {
            message.addAddress(hostName, HOST_TTL, address, false)
        }
        if (name == SERVICE_ENUMERATION && (type == TYPE_PTR || type == TYPE_ANY)) {
            for (service in services) {
                message.addPointer(SERVICE_ENUMERATION, SERVICE_TTL, service.serviceType)
            }
        }
        for (service in services) {
            val serviceType = service.serviceType.lowercase(Locale.US)
            val fullName = service.fullName().lowercase(Locale.US)
            if (name == serviceType && (type == TYPE_PTR || type == TYPE_ANY)) {
                message.addPointer(service.serviceType, SERVICE_TTL, service.fullName())
                message.addService(service, hostName, true)
                message.addText(service, true)
                message.addAddress(hostName, HOST_TTL, address, true)
            } else if (name == fullName) {
                if (type == TYPE_SRV || type == TYPE_ANY) {
                    message.addService(service, hostName, false)
                    message.addAddress(hostName, HOST_TTL, address, true)
                }
                if (type == TYPE_TXT || type == TYPE_ANY) {
                    message.addText(service, false)
                }
            }
        }
    }

    private fun buildAnnouncement(ttlOverride: Int): ByteArray {
        val message = Message()
        message.ttlOverride = ttlOverride
        for (service in services) {
            message.addPointer(service.serviceType, SERVICE_TTL, service.fullName())
            message.addService(service, hostName, false)
            message.addText(service, false)
        }
        message.addAddress(hostName, HOST_TTL, address, false)
        return message.encode(0, false)
    }

    private class Record {
        var name: String = ""
        var type: Int = 0
        var ttl: Int = 0
        var cacheFlush: Boolean = false
        var additional: Boolean = false
        var rdata: ByteArray = ByteArray(0)
        var rdataName: String = ""
        var srvPort: Int = 0
    }

    private class Message {
        val records = ArrayList<Record>()
        var ttlOverride = -1

        fun isEmpty(): Boolean = records.isEmpty()

        fun add(name: String, type: Int, ttl: Int, cacheFlush: Boolean, additional: Boolean): Record {
            val existing = find(name, type)
            if (existing != null) {
                existing.additional = existing.additional && additional
                return existing
            }
            val record = Record()
            record.name = name
            record.type = type
            record.ttl = ttl
            record.cacheFlush = cacheFlush
            record.additional = additional
            records.add(record)
            return record
        }

        fun addAddress(hostName: String, ttl: Int, address: InetAddress, additional: Boolean) {
            add(hostName, TYPE_A, ttl, true, additional).rdata = address.address
        }

        fun addPointer(name: String, ttl: Int, target: String) {
            for (existing in records) {
                if (existing.type == TYPE_PTR &&
                    existing.name.equals(name, ignoreCase = true) &&
                    existing.rdataName.equals(target, ignoreCase = true)
                ) {
                    return
                }
            }
            val record = Record()
            record.name = name
            record.type = TYPE_PTR
            record.ttl = ttl
            record.rdataName = target
            records.add(record)
        }

        fun addService(service: Service, hostName: String, additional: Boolean) {
            val record = add(service.fullName(), TYPE_SRV, HOST_TTL, true, additional)
            record.rdataName = hostName
            record.srvPort = service.port
        }

        fun addText(service: Service, additional: Boolean) {
            add(service.fullName(), TYPE_TXT, SERVICE_TTL, true, additional).rdata = service.txtRecord
        }

        fun find(name: String, type: Int): Record? {
            for (record in records) {
                if (record.type == type && record.name.equals(name, ignoreCase = true)) {
                    return record
                }
            }
            return null
        }

        fun encode(transactionId: Int, legacyUnicast: Boolean): ByteArray {
            val answers = ArrayList<Record>()
            val additionals = ArrayList<Record>()
            for (record in records) {
                (if (record.additional) additionals else answers).add(record)
            }
            val out = ByteArrayOutputStream()
            writeShort(out, transactionId)
            writeShort(out, 0x8400)
            writeShort(out, 0)
            writeShort(out, answers.size)
            writeShort(out, 0)
            writeShort(out, additionals.size)
            for (record in answers) writeRecord(out, record, legacyUnicast)
            for (record in additionals) writeRecord(out, record, legacyUnicast)
            return out.toByteArray()
        }

        private fun writeRecord(out: ByteArrayOutputStream, record: Record, legacyUnicast: Boolean) {
            writeName(out, record.name)
            writeShort(out, record.type)
            var recordClass = CLASS_IN
            if (record.cacheFlush && !legacyUnicast) {
                recordClass = recordClass or CACHE_FLUSH
            }
            writeShort(out, recordClass)
            var ttl = if (ttlOverride >= 0) ttlOverride else record.ttl
            if (legacyUnicast) {
                ttl = minOf(ttl, 10)
            }
            writeInt(out, ttl)

            val rdata = ByteArrayOutputStream()
            when (record.type) {
                TYPE_A, TYPE_TXT -> {
                    val bytes = if (record.rdata.isEmpty()) byteArrayOf(0) else record.rdata
                    rdata.write(bytes, 0, bytes.size)
                }
                TYPE_PTR -> writeName(rdata, record.rdataName)
                TYPE_SRV -> {
                    writeShort(rdata, 0)
                    writeShort(rdata, 0)
                    writeShort(rdata, record.srvPort)
                    writeName(rdata, record.rdataName)
                }
            }
            writeShort(out, rdata.size())
            val encoded = rdata.toByteArray()
            out.write(encoded, 0, encoded.size)
        }
    }

    companion object {
        private const val TAG = "MulticastDns"
        private val UTF_8: Charset = Charset.forName("UTF-8")
        private const val PORT = 5353
        private const val GROUP = "224.0.0.251"

        private const val TYPE_A = 1
        private const val TYPE_PTR = 12
        private const val TYPE_TXT = 16
        private const val TYPE_SRV = 33
        private const val TYPE_ANY = 255
        private const val CLASS_IN = 1
        private const val CACHE_FLUSH = 0x8000

        private const val HOST_TTL = 120
        private const val SERVICE_TTL = 4500
        private const val SERVICE_ENUMERATION = "_services._dns-sd._udp.local"

        fun encodeTxtRecord(entries: Map<String, String>): ByteArray {
            val out = ByteArrayOutputStream()
            for ((key, value) in entries) {
                val item = "$key=$value".toByteArray(UTF_8)
                val length = minOf(item.size, 255)
                out.write(length)
                out.write(item, 0, length)
            }
            return out.toByteArray()
        }

        internal fun labels(name: String): List<String> {
            val result = ArrayList<String>()
            var current = name
            val serviceIndex = current.indexOf("._")
            if (serviceIndex > 0 && !current.startsWith("_")) {
                result.add(current.substring(0, serviceIndex))
                current = current.substring(serviceIndex + 1)
            }
            for (label in current.split('.')) {
                if (label.isNotEmpty()) {
                    result.add(label)
                }
            }
            return result
        }

        private fun writeName(out: ByteArrayOutputStream, name: String) {
            for (label in labels(name)) {
                val bytes = label.toByteArray(UTF_8)
                val length = minOf(bytes.size, 63)
                out.write(length)
                out.write(bytes, 0, length)
            }
            out.write(0)
        }

        @Throws(IOException::class)
        private fun readName(data: ByteArray, startPosition: Int, limit: Int, name: StringBuilder): Int {
            var position = startPosition
            var end = -1
            var jumps = 0
            while (true) {
                if (position >= limit) {
                    throw IOException("Name runs past packet")
                }
                val length = data[position].toInt() and 0xFF
                if (length == 0) {
                    position++
                    break
                }
                if ((length and 0xC0) == 0xC0) {
                    if (++jumps > 16 || position + 1 >= limit) {
                        throw IOException("Invalid name compression pointer")
                    }
                    val pointer = ((length and 0x3F) shl 8) or (data[position + 1].toInt() and 0xFF)
                    if (pointer >= limit) {
                        throw IOException("Name compression pointer out of bounds")
                    }
                    if (end < 0) {
                        end = position + 2
                    }
                    position = pointer
                    continue
                }
                if (position + 1 + length > limit) {
                    throw IOException("DNS label exceeds packet bounds")
                }
                if (name.isNotEmpty()) {
                    name.append('.')
                }
                name.append(String(data, position + 1, length, UTF_8))
                position += 1 + length
            }
            return if (end >= 0) end else position
        }

        private fun readShort(data: ByteArray, position: Int): Int {
            return ((data[position].toInt() and 0xFF) shl 8) or (data[position + 1].toInt() and 0xFF)
        }

        private fun writeShort(out: ByteArrayOutputStream, value: Int) {
            out.write((value shr 8) and 0xFF)
            out.write(value and 0xFF)
        }

        private fun writeInt(out: ByteArrayOutputStream, value: Int) {
            writeShort(out, (value shr 16) and 0xFFFF)
            writeShort(out, value and 0xFFFF)
        }

        fun isUsableAddress(address: InetAddress?): Boolean {
            return address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress
        }
    }
}
