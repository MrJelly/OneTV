package com.tvbridge.app.cast.airplay.receiver

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.Surface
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
) {
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("one-airplay-network").apply { start() }
    private val worker = Handler(thread.looper)
    private val video = VideoRenderer()
    private val audio = AudioRenderer()
    @Volatile private var closed = false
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
        video.setSizeListener { width, height -> main.post { if (!closed) onVideoSize(width, height) } }
        video.start()
        worker.post(networkCheck)
    }

    fun attach(surface: Surface?) {
        if (!closed) video.setSurface(surface)
    }

    fun disconnect() {
        if (!closed) worker.post { server?.disconnectStreamingClient() }
    }

    fun close() {
        if (closed) return
        closed = true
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
        activeListener?.active = false
        activeListener = null
        discovery?.stop()
        discovery = null
        server?.stop()
        server = null
        multicast?.let { if (it.isHeld) it.release() }
        multicast = null
        audio.stop()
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
            val receiver = AirPlayServer(config, listener).also { server = it }
            receiver.start()
            val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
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
        override fun onClientDisconnected() {
            if (!valid) return
            audio.stop()
            onMirroringStopped()
        }
        override fun onMirroringStarted() {
            if (!valid) return
            video.reset()
            status("正在镜像", true)
        }
        override fun onMirroringStopped() {
            if (!valid) return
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
        override fun onAudioStarted(compressionType: Int, samplesPerFrame: Int, screenAudio: Boolean) {
            if (!valid) return
            this.screenAudio = screenAudio
            if (screenAudio) audio.start(compressionType, samplesPerFrame, true)
        }
        override fun onAudioFrame(frame: ByteArray, rtpTimestamp: Long) {
            if (valid && screenAudio) audio.onFrame(frame)
        }
        override fun onAudioFlush() { if (valid && screenAudio) audio.flush() }
        override fun onAudioStopped() {
            screenAudio = false
            if (valid) audio.stop()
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
