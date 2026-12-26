package com.tvbridge.app.cast.airplay.protocol

import com.tvbridge.app.cast.CastArbiter
import com.tvbridge.app.cast.CastKind
import com.tvbridge.app.cast.airplay.protocol.fairplay.FairPlay
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.Charset
import java.util.ArrayList
import java.util.LinkedHashMap

class AirPlayServer(
    private val configuration: ReceiverConfiguration,
    private val listener: ReceiverListener,
    private val arbiter: CastArbiter = CastArbiter()
) {

    private val airPlayTxtRecord: ByteArray = MulticastDnsResponder.encodeTxtRecord(configuration.airPlayTxt())
    private val raopTxtRecord: ByteArray = MulticastDnsResponder.encodeTxtRecord(configuration.raopTxt())

    private var serverSocket: ServerSocket? = null
    private val connections = ArrayList<Connection>()
    private var streamingConnection: Connection? = null
    private var activeAudioReceiver: AudioStreamReceiver? = null
    private val audioLock = Any()

    fun airPlayTxtRecord(): ByteArray = airPlayTxtRecord

    fun raopTxtRecord(): ByteArray = raopTxtRecord

    @Synchronized
    @Throws(IOException::class)
    fun start() {
        if (serverSocket != null) return
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(configuration.controlPort))
            Thread({ acceptLoop(socket) }, "AirPlayAccept").start()
            serverSocket = socket
        } finally {
            if (serverSocket !== socket) socket.close()
        }
    }

    fun stop() {
        val open: List<Connection>
        synchronized(this) {
            try {
                serverSocket?.close()
            } catch (_: IOException) {
            }
            serverSocket = null
            open = ArrayList(connections)
        }
        for (connection in open) {
            connection.close()
        }
    }

    fun disconnectStreamingClient() {
        val current = synchronized(this) { streamingConnection }
        current?.close()
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            try {
                val socket = server.accept()
                socket.tcpNoDelay = true
                val connection = Connection(socket)
                val accepted = synchronized(this) {
                    if (serverSocket !== server) {
                        socket.close()
                        false
                    } else if (connections.size >= MAXIMUM_CONNECTIONS) {
                        ReceiverLog.w(TAG, "Refusing connection from " + connection.remoteAddress + ": too many open")
                        socket.close()
                        false
                    } else {
                        connections.add(connection)
                        true
                    }
                }
                if (!accepted) continue
                val thread = Thread({ connection.run() }, "AirPlayConnection-" + socket.inetAddress.hostAddress)
                thread.start()
            } catch (error: IOException) {
                if (!server.isClosed) {
                    ReceiverLog.w(TAG, "Accept failed", error)
                }
            }
        }
    }

    private fun stopAudioReceiver(receiver: AudioStreamReceiver) {
        synchronized(audioLock) {
            receiver.stop()
            if (activeAudioReceiver === receiver) activeAudioReceiver = null
        }
    }

    private fun activateAudioReceiver(receiver: AudioStreamReceiver) {
        synchronized(audioLock) {
            val active = activeAudioReceiver
            if (active != null && active !== receiver && active.isRunning()) {
                ReceiverLog.w(TAG, "Stopping a second audio stream that was still running")
                active.stop()
            }
            activeAudioReceiver = receiver
        }
    }

    @Synchronized
    private fun releaseStreaming(connection: Connection): Boolean {
        connections.remove(connection)
        if (streamingConnection === connection) {
            streamingConnection = null
            return true
        }
        return false
    }

    private inner class Connection(val socket: Socket) {
        val remoteAddress: String = (socket.inetAddress?.hostAddress ?: "unknown") + ":" + socket.port
        val pairing = LegacyPairing(configuration.identitySeed)
        val fairPlay = FairPlay()

        var sessionKey: ByteArray? = null
        var audioInitializationVector: ByteArray? = null
        var timingClient: TimingClient? = null
        var mirrorReceiver: MirrorStreamReceiver? = null
        var audioReceiver: AudioStreamReceiver? = null
        var announcedClient = false
        private var claim: CastArbiter.Claim? = null
        @Volatile
        var closed = false

        fun run() {
            try {
                val input: InputStream = BufferedInputStream(socket.getInputStream())
                val output: OutputStream = BufferedOutputStream(socket.getOutputStream())
                while (!closed) {
                    socket.soTimeout = if (mirrorReceiver != null || audioReceiver != null) 0 else 30_000
                    val request: ControlMessage
                    try {
                        request = ControlMessage.read(input) ?: break
                    } catch (error: ControlMessage.BodyTooLargeException) {
                        val rejected = ControlMessage.Response().status(413, "Payload Too Large")
                        if (error.protocol.startsWith("RTSP")) {
                            rejected.headers["Server"] = "AirTunes/" + ReceiverConfiguration.SOURCE_VERSION
                            val sequence = error.cseq
                            if (sequence != null) {
                                rejected.headers["CSeq"] = sequence
                            }
                        }
                        rejected.write(output, error.protocol)
                        break
                    }
                    val response = ControlMessage.Response()
                    try {
                        handle(request, response)
                    } catch (error: Exception) {
                        ReceiverLog.e(TAG, "Failed to handle " + request.method + " " + request.path, error)
                        if (request.method == "SETUP") releaseClaimIfIdle()
                        response.status(500, "Internal Server Error")
                    } catch (error: OutOfMemoryError) {
                        ReceiverLog.e(TAG, "Failed to handle " + request.method + " " + request.path, error)
                        if (request.method == "SETUP") releaseClaimIfIdle()
                        response.status(500, "Internal Server Error")
                    }
                    val rtsp = request.protocol.startsWith("RTSP")
                    if (rtsp) {
                        response.headers["Server"] = "AirTunes/" + ReceiverConfiguration.SOURCE_VERSION
                        val sequence = request.header("CSeq")
                        if (sequence != null) {
                            response.headers["CSeq"] = sequence
                        }
                    }
                    response.write(output, request.protocol)
                    if (response.closeAfterSending) {
                        break
                    }
                }
            } catch (error: IOException) {
                if (!closed) {
                    ReceiverLog.i(TAG, "Connection $remoteAddress ended: $error")
                }
            } catch (error: RuntimeException) {
                if (!closed) {
                    ReceiverLog.i(TAG, "Connection $remoteAddress ended: $error")
                }
            } catch (error: OutOfMemoryError) {
                if (!closed) {
                    ReceiverLog.i(TAG, "Connection $remoteAddress ended: $error")
                }
            } finally {
                close()
            }
        }

        fun close() {
            synchronized(this) {
                if (closed) return
                closed = true
            }
            try {
                socket.close()
            } catch (_: IOException) {
            }
            val wasStreaming = stopStreams()
            releaseClaim()
            if (releaseStreaming(this) || wasStreaming) {
                listener.onClientDisconnected()
            }
        }

        @Synchronized
        fun stopStreams(): Boolean {
            var any = false
            val mirror = mirrorReceiver
            if (mirror != null) {
                mirror.stop()
                mirrorReceiver = null
                listener.onMirroringStopped()
                any = true
            }
            val audio = audioReceiver
            if (audio != null) {
                stopAudioReceiver(audio)
                audioReceiver = null
                listener.onAudioStopped()
                any = true
            }
            val timing = timingClient
            if (timing != null) {
                timing.stop()
                timingClient = null
            }
            return any
        }

        private fun acquireClaim(response: ControlMessage.Response): Boolean {
            val previous = synchronized(this) {
                if (closed) return false
                if (arbiter.isOwner(claim)) return true
                synchronized(this@AirPlayServer) {
                    claim = arbiter.tryClaim(CastKind.AIRPLAY, this, pairing.isVerified())
                    if (claim == null) {
                        response.status(453, "Not Enough Bandwidth")
                        response.closeAfterSending = true
                        return false
                    }
                    streamingConnection.also { streamingConnection = this }
                }
            }
            if (previous !== this) previous?.stopStreams()
            return true
        }

        private fun releaseClaim() {
            arbiter.release(claim)
            claim = null
        }

        private fun releaseClaimIfIdle() {
            synchronized(this) {
                if (mirrorReceiver == null && audioReceiver == null) releaseClaim()
            }
        }

        @Throws(Exception::class)
        private fun handle(request: ControlMessage, response: ControlMessage.Response) {
            val method = request.method
            val path = request.path
            if (request.protocol.startsWith("RTSP") && request.header("CSeq") != null && method != "RECORD") {
                response.header("Audio-Jack-Status", "connected; type=digital")
            }

            if (method == "GET" && path.startsWith("/info")) {
                response.body("application/x-apple-binary-plist", BinaryPropertyList.write(info(request)))
            } else if (method == "POST" && path == "/pair-setup") {
                if (request.body.size != 32) {
                    ReceiverLog.w(TAG, "pair-setup with " + request.body.size + " bytes (PIN pairing is not supported)")
                }
                response.body("application/octet-stream", pairing.pairSetup())
            } else if (method == "POST" && path == "/pair-verify") {
                val reply = pairing.pairVerify(request.body)
                if (request.body.isNotEmpty() && request.body[0].toInt() == 0 && !pairing.isVerified()) {
                    response.status(470, "Connection Authorization Required")
                    response.closeAfterSending = true
                }
                response.body("application/octet-stream", reply)
            } else if (method == "POST" && path == "/fp-setup") {
                val reply = fairPlay.setup(request.body)
                if (reply == null) {
                    ReceiverLog.w(
                        TAG,
                        "Unsupported FairPlay request of " + request.body.size + " bytes, type " +
                            if (request.body.size > 4) request.body[4].toInt() else -1
                    )
                    response.status(501, "Not Implemented")
                } else {
                    response.body("application/octet-stream", reply)
                }
            } else if (method == "OPTIONS") {
                response.header("Public", "SETUP, RECORD, FLUSH, TEARDOWN, OPTIONS, GET_PARAMETER, SET_PARAMETER")
            } else if (method == "SETUP") {
                setup(request, response)
            } else if (method == "RECORD") {
                response.header("Audio-Latency", "11025")
                response.header("Audio-Jack-Status", "connected; type=analog")
            } else if (method == "GET_PARAMETER") {
                val text = String(request.body, ASCII)
                if (text.contains("volume")) {
                    response.body("text/parameters", "volume: 0.000000\r\n".toByteArray(ASCII))
                }
            } else if (method == "SET_PARAMETER") {
                setParameter(request)
            } else if (method == "FLUSH") {
                synchronized(this) {
                    audioReceiver?.flush()
                }
                listener.onAudioFlush()
            } else if (method == "TEARDOWN") {
                teardown(request)
            } else if (method == "POST" && (path == "/feedback" || path == "/audioMode")) {
            } else if (method == "POST" && path == "/reverse") {
                response.status(101, "Switching Protocols")
                response.header("Upgrade", "PTTH/1.0")
                response.header("Connection", "Upgrade")
            } else if (method == "GET" && path == "/server-info") {
                response.body("text/x-apple-plist+xml", serverInfoXml().toByteArray(Charset.forName("UTF-8")))
            } else if (method == "GET" && path == "/slideshow-features") {
                response.body(
                    "text/x-apple-plist+xml",
                    ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                        "<plist version=\"1.0\"><dict><key>themes</key><array/></dict></plist>\n").toByteArray(ASCII)
                )
            } else if (method == "PUT" && path.startsWith("/photo")) {
                val action = request.header("X-Apple-AssetAction")
                if (request.body.isNotEmpty() && (action == null || action != "cacheOnly")) {
                    listener.onPhoto(request.body)
                } else if ("displayCached" == action) {
                    response.status(412, "Precondition Failed")
                }
            } else if (method == "POST" && path == "/stop") {
                listener.onPhotoStopped()
            } else {
                ReceiverLog.i(TAG, "Unhandled request $method $path ${request.protocol}")
                response.status(
                    if (request.protocol.startsWith("RTSP")) 200 else 404,
                    if (request.protocol.startsWith("RTSP")) "OK" else "Not Found"
                )
            }
        }

        private fun info(request: ControlMessage): Map<String, Any> {
            val info = LinkedHashMap<String, Any>()
            var qualifier: String? = null
            val contentType = request.header("Content-Type")
            if (contentType != null && contentType.contains("apple-binary-plist") && request.body.isNotEmpty()) {
                val list = BinaryPropertyList.parseDictionary(request.body)["qualifier"]
                if (list is List<*> && list.isNotEmpty()) {
                    qualifier = list[0].toString()
                }
            }
            if ("txtAirPlay" == qualifier) {
                info["txtAirPlay"] = airPlayTxtRecord
            } else if ("txtRAOP" == qualifier) {
                info["txtRAOP"] = raopTxtRecord
            }
            if (contentType != null) {
                return info
            }

            val deviceIdentifier = configuration.deviceIdentifierText(true)
            info["deviceID"] = deviceIdentifier
            info["macAddress"] = deviceIdentifier
            info["pk"] = LegacyPairing.publicKeyForSeed(configuration.identitySeed)
            info["features"] = ReceiverConfiguration.FEATURES
            info["name"] = configuration.name
            info["pi"] = configuration.pairingIdentifier()
            info["vv"] = 2L
            info["statusFlags"] = 68L
            info["keepAliveLowPower"] = true
            info["sourceVersion"] = ReceiverConfiguration.SOURCE_VERSION
            info["keepAliveSendStatsAsBody"] = true
            info["model"] = ReceiverConfiguration.MODEL
            if (request.header("CSeq") == null) {
                return info
            }
            info["initialVolume"] = -15.0

            val latencies = ArrayList<Any>()
            for (type in longArrayOf(100L, 101L)) {
                val latency = LinkedHashMap<String, Any>()
                latency["type"] = type
                latency["inputLatencyMicros"] = 0L
                latency["audioType"] = "default"
                latency["outputLatencyMicros"] = false
                latencies.add(latency)
            }
            info["audioLatencies"] = latencies

            val formats = ArrayList<Any>()
            for (type in longArrayOf(100L, 101L)) {
                val format = LinkedHashMap<String, Any>()
                format["audioOutputFormats"] = 0x3fffffcL
                format["type"] = type
                format["audioInputFormats"] = 0x3fffffcL
                formats.add(format)
            }
            info["audioFormats"] = formats

            val display = LinkedHashMap<String, Any>()
            display["uuid"] = configuration.displayIdentifier()
            display["widthPhysical"] = 0L
            display["heightPhysical"] = 0L
            display["width"] = configuration.displayWidth.toLong()
            display["height"] = configuration.displayHeight.toLong()
            display["widthPixels"] = configuration.displayWidth.toLong()
            display["heightPixels"] = configuration.displayHeight.toLong()
            display["rotation"] = false
            display["refreshRate"] = 1.0 / 60.0
            display["maxFPS"] = configuration.maximumFramesPerSecond.toLong()
            display["overscanned"] = false
            display["features"] = 14L
            val displays = ArrayList<Any>()
            displays.add(display)
            info["displays"] = displays
            return info
        }

        private fun serverInfoXml(): String {
            return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n" +
                "<plist version=\"1.0\"><dict>" +
                "<key>deviceid</key><string>" + configuration.deviceIdentifierText(true) + "</string>" +
                "<key>features</key><integer>" + ReceiverConfiguration.FEATURES + "</integer>" +
                "<key>macAddress</key><string>" + configuration.deviceIdentifierText(true) + "</string>" +
                "<key>model</key><string>" + ReceiverConfiguration.MODEL + "</string>" +
                "<key>protovers</key><string>1.0</string>" +
                "<key>srcvers</key><string>" + ReceiverConfiguration.SOURCE_VERSION + "</string>" +
                "</dict></plist>\n"
        }

        @Throws(Exception::class)
        private fun setup(request: ControlMessage, response: ControlMessage.Response) {
            val body = BinaryPropertyList.parseDictionary(request.body)
            val reply = LinkedHashMap<String, Any>()

            val ekey = body["ekey"]
            val eiv = body["eiv"]
            if (ekey is ByteArray && eiv is ByteArray) {
                if (!fairPlay.isReady()) {
                    throw IllegalStateException("SETUP before FairPlay handshake")
                }
                if (!acquireClaim(response)) return
                stopStreams()
                val fairPlayKey = fairPlay.decryptAesKey(ekey)
                sessionKey = MediaKeys.sessionKey(fairPlayKey, pairing.getSharedSecret())
                audioInitializationVector = eiv

                val clientName = stringValue(body["name"], "AirPlay client")
                val clientModel = stringValue(body["model"], "")

                val clientTimingPort = portValue(body["timingPort"])
                synchronized(this) {
                    check(!closed && arbiter.isOwner(claim))
                    val timing = TimingClient(socket.inetAddress, clientTimingPort)
                    timingClient = timing
                    timing.start()
                    reply["timingPort"] = timing.localPort().toLong()
                }
                reply["eventPort"] = 0L
                if (!announcedClient) {
                    announcedClient = true
                    listener.onClientConnected(clientName, clientModel)
                }
            }

            val streams = body["streams"]
            if (streams is List<*>) {
                val key = sessionKey ?: throw IllegalStateException("Stream SETUP before session SETUP")
                if (!acquireClaim(response)) return
                val replyStreams = ArrayList<Any>()
                var wantsScreen = false
                for (item in streams) {
                    if (item !is Map<*, *>) continue
                    @Suppress("UNCHECKED_CAST")
                    val stream = item as Map<String, Any?>
                    val type = longValue(stream["type"])
                    val replyStream = LinkedHashMap<String, Any>()
                    if (type == 110L) {
                        wantsScreen = true
                        val connectionIdentifier = longValue(stream["streamConnectionID"])
                        val decryptor = MediaKeys.MirrorDecryptor(key, connectionIdentifier)
                        synchronized(this) {
                            check(!closed && arbiter.isOwner(claim))
                            val mirror = MirrorStreamReceiver(decryptor, listener, socket.inetAddress) { ended ->
                                synchronized(this) {
                                    if (mirrorReceiver === ended) {
                                        stopStreams()
                                        releaseClaim()
                                    }
                                }
                            }
                            try {
                                mirror.start()
                            } catch (error: Throwable) {
                                mirror.stop()
                                throw error
                            }
                            mirrorReceiver?.stop()
                            mirrorReceiver = mirror
                            replyStream["dataPort"] = mirror.localPort().toLong()
                            listener.onMirroringStarted()
                        }
                        replyStream["type"] = 110L
                    } else if (type == 96L) {
                        val compressionType = longValue(stream["ct"]).toInt()
                        val samples = longValue(stream["spf"])
                        require(samples in 0L..8192L) { "Invalid samples per frame" }
                        val samplesPerFrame = samples.toInt()
                        val usingScreen = true == stream["usingScreen"]
                        if (usingScreen || compressionType == 8) wantsScreen = true
                        val clientControlPort = portValue(stream["controlPort"])
                        val reorderWindow = if (compressionType == 8) 6 else 24
                        val iv = audioInitializationVector ?: throw IllegalStateException("Audio SETUP before session SETUP")
                        val decryptor = MediaKeys.AudioDecryptor(key, iv)
                        synchronized(this) {
                            check(!closed && arbiter.isOwner(claim))
                            audioReceiver?.let(::stopAudioReceiver)
                            val audio = AudioStreamReceiver(
                                decryptor,
                                listener,
                                socket.inetAddress,
                                clientControlPort,
                                reorderWindow
                            )
                            audioReceiver = audio
                            listener.onAudioStarted(compressionType, samplesPerFrame, usingScreen || compressionType == 8)
                            activateAudioReceiver(audio)
                            audio.start()
                            replyStream["dataPort"] = audio.dataPort().toLong()
                            replyStream["controlPort"] = audio.controlPort().toLong()
                        }
                        replyStream["type"] = 96L
                    } else {
                        ReceiverLog.w(TAG, "SETUP for unknown stream type $type")
                        continue
                    }
                    replyStreams.add(replyStream)
                }
                if (!wantsScreen && mirrorReceiver == null) releaseClaim()
                reply["streams"] = replyStreams
            }
            response.body("application/x-apple-binary-plist", BinaryPropertyList.write(reply))
        }

        private fun setParameter(request: ControlMessage) {
            val contentType = request.header("Content-Type") ?: return
            if (contentType.startsWith("text/parameters")) {
                val text = String(request.body, ASCII).trim()
                if (text.startsWith("volume:")) {
                    try {
                        listener.onVolume(text.substring(7).trim().toFloat())
                    } catch (_: NumberFormatException) {
                        ReceiverLog.w(TAG, "Bad volume parameter: $text")
                    }
                }
            }
        }

        private fun teardown(request: ControlMessage) {
            val body = BinaryPropertyList.parseDictionary(request.body)
            val streams = body["streams"]
            var teardownAudio = false
            var teardownVideo = false
            if (streams is List<*> && streams.isNotEmpty()) {
                for (item in streams) {
                    if (item is Map<*, *>) {
                        val type = longValue(item["type"])
                        teardownAudio = teardownAudio || type == 96L
                        teardownVideo = teardownVideo || type == 110L
                    }
                }
            } else {
                teardownAudio = true
                teardownVideo = true
            }
            synchronized(this) {
                val audio = audioReceiver
                if (teardownAudio && audio != null) {
                    stopAudioReceiver(audio)
                    audioReceiver = null
                    listener.onAudioStopped()
                }
                val mirror = mirrorReceiver
                if (teardownVideo && mirror != null) {
                    mirror.stop()
                    mirrorReceiver = null
                    listener.onMirroringStopped()
                }
                val timing = timingClient
                if (audioReceiver == null && mirrorReceiver == null && timing != null) {
                    timing.stop()
                    timingClient = null
                }
                if (audioReceiver == null && mirrorReceiver == null) {
                    releaseClaim()
                }
            }
        }
    }

    companion object {
        private const val TAG = "AirPlayServer"
        private val ASCII: Charset = Charset.forName("US-ASCII")
        private const val MAXIMUM_CONNECTIONS = 16

        private fun portValue(value: Any?): Int {
            val port = longValue(value)
            require(port in 0L..65535L) { "Invalid AirPlay port" }
            return port.toInt()
        }

        private fun longValue(value: Any?): Long = if (value is Number) value.toLong() else 0L

        private fun stringValue(value: Any?, fallback: String): String = if (value is String) value else fallback
    }
}
