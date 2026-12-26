package com.tvbridge.app.cast.airplay.receiver

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.Surface
import com.tvbridge.app.cast.CastArbitration
import com.tvbridge.app.cast.Net
import com.tvbridge.app.cast.airplay.protocol.AirPlayServer
import com.tvbridge.app.cast.airplay.protocol.MulticastDnsResponder
import com.tvbridge.app.cast.airplay.protocol.ReceiverConfiguration
import com.tvbridge.app.cast.airplay.protocol.ReceiverListener
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.SecureRandom

internal class MirrorReceiver(
    private val context: Context,
    private val name: String,
    private val onStatus: (String, Boolean) -> Unit,
    private val onVideoSize: (Int, Int) -> Unit,
    private val onFirstFrame: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("one-airplay-network").apply { start() }
    private val worker = Handler(thread.looper)
    private val video = VideoRenderer(context.applicationContext)
    private val audio = AudioRenderer()
    @Volatile private var closed = false
    @Volatile private var panelVisible = false
    @Volatile private var endpoint: Pair<NetworkInterface, InetAddress>? = null
    val ready get() = endpoint != null
    private var server: AirPlayServer? = null
    private var discovery: MulticastDnsResponder? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var activeListener: MirrorListener? = null
    private val networkCheck = object : Runnable {
        override fun run() {
            try {
                val network = findNetwork()
                if (network != endpoint || server == null) replaceEndpoint(network)
            } finally {
                if (!closed) worker.postDelayed(this, 5_000L)
            }
        }
    }

    fun start() {
        video.onPicture = { token, width, height ->
            main.post {
                if (!closed && video.isCurrent(token)) {
                    onVideoSize(width, height)
                    onFirstFrame()
                }
            }
        }
        video.start()
        worker.post(networkCheck)
    }

    fun attach(surface: Surface?) {
        if (!closed) video.setSurface(surface)
    }

    fun onPanelShown() {
        panelVisible = true
        if (!closed) worker.post { if (panelVisible) activeListener?.startAudioOutput() }
    }

    fun onPanelHidden() {
        panelVisible = false
        if (!closed) worker.post { if (!panelVisible) activeListener?.stopAudioOutput() }
    }

    fun disconnect() {
        if (!closed) worker.post { server?.disconnectStreamingClient() }
    }

    fun close() {
        if (closed) return
        closed = true
        panelVisible = false
        main.removeCallbacksAndMessages(null)
        worker.removeCallbacks(networkCheck)
        worker.post {
            try {
                replaceEndpoint(null)
            } finally {
                video.stop()
                thread.quitSafely()
            }
        }
    }

    private fun replaceEndpoint(network: Pair<NetworkInterface, InetAddress>?) {
        activeListener?.deactivate()
        activeListener = null
        discovery?.stop()
        discovery = null
        server?.stop()
        server = null
        runCatching { multicast?.release() }
        multicast = null
        panelVisible = false
        video.reset()
        endpoint = null
        if (closed) return
        if (network == null) {
            status("等待局域网连接")
            return
        }
        try {
            val config = ReceiverConfiguration(name, identity("device", 6), identity("seed", 32), 1280, 720, 30, PORT)
            val listener = MirrorListener(config.name)
            activeListener = listener
            val receiver = AirPlayServer(config, listener, CastArbitration.arbiter).also { server = it }
            receiver.start()
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicast = wifi?.createMulticastLock("One:AirPlay")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            val services = listOf(
                MulticastDnsResponder.Service(config.name, "_airplay._tcp.local", PORT, receiver.airPlayTxtRecord()),
                MulticastDnsResponder.Service(config.raopInstanceName(), "_raop._tcp.local", PORT, receiver.raopTxtRecord()),
            )
            MulticastDnsResponder(network.second, network.first, config.hostName(), services)
                .also { discovery = it }.start()
            endpoint = network
            status("在 iPhone 控制中心选择「${config.name}」")
        } catch (error: Exception) {
            Log.w(TAG, "AirPlay receiver unavailable", error)
            replaceEndpoint(null)
            status("接收器启动失败，正在重试")
        }
    }

    private fun status(message: String, playing: Boolean = false) {
        main.post { if (!closed) onStatus(message, playing) }
    }

    private fun identity(key: String, length: Int): ByteArray {
        val prefs = runCatching { context.getSharedPreferences("airplay", Context.MODE_PRIVATE) }.getOrNull()
        val saved = prefs?.getString(key, null)?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() }
        if (saved?.size == length) return saved
        return ByteArray(length).also {
            SecureRandom().nextBytes(it)
            prefs?.edit()?.putString(key, Base64.encodeToString(it, Base64.NO_WRAP))?.apply()
        }
    }

    private fun findNetwork(): Pair<NetworkInterface, InetAddress>? = Net.lanInterfaceAndAddress()

    private inner class MirrorListener(private val displayName: String) : ReceiverListener {
        @Volatile var active = true
        private val valid get() = active && !closed
        override fun onClientConnected(clientName: String?, clientModel: String?) = Unit
        override fun onClientDisconnected() = Unit
        override fun onMirroringStarted() {
            if (!valid) return
            video.reset()
            status("正在镜像", true)
        }
        override fun onMirroringStopped() {
            if (!valid) return
            panelVisible = false
            stopAudioOutput()
            video.reset()
            status("在 iPhone 控制中心选择「$displayName」")
        }
        override fun onVideoParameters(sps: ByteArray, pps: ByteArray, width: Int, height: Int) {
            if (valid) video.onParameters(sps, pps, width, height)
        }
        override fun onVideoFrame(accessUnit: ByteArray, timestampNanoseconds: Long, keyFrame: Boolean) {
            if (valid) video.onFrame(accessUnit, timestampNanoseconds, keyFrame)
        }
        @Volatile private var screenAudio = false
        private val audioLock = Any()
        private var audioCompressionType = 0
        private var audioSamplesPerFrame = 0
        @Volatile private var audioOutputStarted = false

        fun deactivate() {
            synchronized(audioLock) {
                active = false
                stopAudioOutput()
            }
        }

        fun startAudioOutput() {
            synchronized(audioLock) {
                if (!valid || !screenAudio || !panelVisible || audioOutputStarted) return
                audioOutputStarted = true
                audio.start(audioCompressionType, audioSamplesPerFrame, true)
            }
        }

        fun stopAudioOutput() {
            synchronized(audioLock) {
                if (!audioOutputStarted) return
                audioOutputStarted = false
                audio.stop()
            }
        }

        override fun onAudioStarted(compressionType: Int, samplesPerFrame: Int, screenAudio: Boolean) {
            if (!valid) return
            synchronized(audioLock) {
                this.screenAudio = screenAudio
                audioCompressionType = compressionType
                audioSamplesPerFrame = samplesPerFrame
                if (audioOutputStarted) {
                    audioOutputStarted = false
                    audio.stop()
                }
            }
            if (screenAudio) startAudioOutput()
        }
        override fun onAudioFrame(frame: ByteArray, rtpTimestamp: Long) {
            if (valid && screenAudio && audioOutputStarted) audio.onFrame(frame)
        }
        override fun onAudioFlush() { if (valid && screenAudio && audioOutputStarted) audio.flush() }
        override fun onAudioStopped() {
            screenAudio = false
            stopAudioOutput()
        }
        override fun onVolume(decibels: Float) { if (valid && screenAudio) audio.setVolume(decibels) }
        override fun onPhoto(image: ByteArray) = Unit
        override fun onPhotoStopped() = Unit
    }

    private companion object {
        const val PORT = 7000
        const val TAG = "OneAirPlay"
    }
}
