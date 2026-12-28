package com.tvbridge.app.cast.ssdp

import android.util.Log
import com.tvbridge.app.cast.Net
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class SsdpAgent(
    private val identity: SsdpIdentity,
    private val locationProvider: () -> String? = { identity.location },
    private val responder: SsdpResponder = SsdpResponder(
        identity = identity,
        locationProvider = locationProvider,
    ),
) {
    @Volatile private var running = false
    internal var onHandoff: ((String) -> Unit)? = null

    internal fun announceHandoff(key: String) {
        if (!running) return
        runCatching {
            scheduler.execute {
                if (!running) return@execute
                val message = responder.handoff(key) ?: return@execute
                multicast(listOf(message, message), InetAddress.getByAddress(GROUP_BYTES))
            }
        }
    }
    @Volatile private var socket: MulticastSocket? = null
    @Volatile private var joinedIp: String? = null
    @Volatile private var retryDelayMs = INITIAL_RETRY_DELAY_MS
    private var listenThread: Thread? = null

    val isBound: Boolean
        get() = socket?.let { !it.isClosed } == true

    @Volatile var bindFailed: Boolean = false
        private set
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "ssdp-scheduler").apply { isDaemon = true }
    }

    fun start() {
        if (running) return
        running = true
        val group = InetAddress.getByAddress(GROUP_BYTES)

        scheduler.execute {
            if (!running) return@execute
            openAndJoinSocket(group)
            announceAliveBurst(group)
        }

        listenThread = Thread {
            val buf = ByteArray(2048)
            var searchWindowStart = 0L
            var searchCount = 0
            while (running) {
                val sock = socket
                if (sock == null || sock.isClosed) {
                    val waitMs = retryDelayMs
                    try {
                        Thread.sleep(waitMs)
                    } catch (_: InterruptedException) {
                        if (!running) break
                    }
                    if (running) {
                        openAndJoinSocket(group)
                        if (isBound) {
                            retryDelayMs = INITIAL_RETRY_DELAY_MS
                            announceAliveBurst(group)
                        } else {
                            retryDelayMs = (waitMs * 2).coerceAtMost(MAX_RETRY_DELAY_MS)
                        }
                    }
                    continue
                }
                retryDelayMs = INITIAL_RETRY_DELAY_MS
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    sock.receive(packet)
                    if (packet.address.isLoopbackAddress) continue
                    val copy = packet.data.copyOf(packet.length)
                    if (copy.firstOrNull() == 'N'.code.toByte() && packet.port == PORT && joinedIp != null &&
                        packet.address.hostAddress != joinedIp) {
                        val text = String(copy, Charsets.US_ASCII)
                        if (text.startsWith(HANDOFF_PREFIX)) {
                            val key = text.substringAfter(HANDOFF_PREFIX).substringBefore("\r\n")
                            if (key.length == 36) onHandoff?.invoke(key)
                            continue
                        }
                    }
                    when (val msg = SsdpMessageParser.parse(copy, packet.address, packet.port)) {
                        is SsdpInbound.MSearch -> {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - searchWindowStart >= 1000L) {
                                searchWindowStart = now
                                searchCount = 0
                            }
                            if (searchCount < 32) {
                                searchCount++
                                scheduleResponses(msg)
                            }
                        }
                        is SsdpInbound.Ignored -> Unit
                    }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }.apply {
            name = "ssdp-listener"
            isDaemon = true
            start()
        }

        val refreshSec = (identity.maxAgeSeconds / 2).toLong().coerceIn(30L, ALIVE_REFRESH_MAX_SEC)
        scheduler.scheduleWithFixedDelay(
            { multicast(responder.aliveMessages(), group) },
            refreshSec,
            refreshSec,
            TimeUnit.SECONDS,
        )
    }

    fun rebindToActiveNetwork() {
        if (!running) return
        retryDelayMs = INITIAL_RETRY_DELAY_MS
        val group = InetAddress.getByAddress(GROUP_BYTES)
        runCatching {
            scheduler.execute {
                if (!running) return@execute
                openAndJoinSocket(group, forceRecreate = true)
                announceAliveBurst(group)
            }
        }
    }

    fun reannounce() {
        if (!running) return
        val group = InetAddress.getByAddress(GROUP_BYTES)
        runCatching {
            scheduler.execute {
                if (!running) return@execute
                multicast(responder.byebyeMessages(), group)
                announceAliveBurst(group, initialDelayMs = REANNOUNCE_GAP_MS)
            }
        }
    }

    @Synchronized
    private fun openAndJoinSocket(group: InetAddress, forceRecreate: Boolean = false) {
        if (!running) return
        val currentLan = Net.lanInterfaceAndIpv4()
        val currentIp = currentLan?.second
        val existing = socket
        if (!forceRecreate && existing != null && !existing.isClosed && currentIp != null && currentIp == joinedIp) {
            return
        }
        runCatching { existing?.close() }
        socket = null
        joinedIp = null

        var sock: MulticastSocket? = null
        runCatching {
            sock = MulticastSocket(null)
            sock.apply {
                reuseAddress = true
                runCatching { timeToLive = MULTICAST_TTL }
                bind(InetSocketAddress(PORT))
                joinMulticastOnLan(this, group, currentLan?.first)
            }
            socket = sock
            joinedIp = currentIp
            bindFailed = false
        }.onFailure { e ->
            runCatching { sock?.close() }
            bindFailed = true
            Log.w(TAG, "SSDP socket bind/join deferred: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun joinMulticastOnLan(
        sock: MulticastSocket,
        group: InetAddress,
        lanInterface: NetworkInterface?,
    ) {
        if (lanInterface != null) {
            val joinedOnInterface = runCatching {
                sock.networkInterface = lanInterface
                sock.joinGroup(InetSocketAddress(group, PORT), lanInterface)
            }.isSuccess
            if (joinedOnInterface) return
        }
        runCatching { sock.joinGroup(group) }
    }

    private fun announceAliveBurst(group: InetAddress, initialDelayMs: Long = 0L) {

        repeat(3) { burst ->
            runCatching {
                scheduler.schedule({
                    if (running) multicast(responder.aliveMessages(), group)
                }, initialDelayMs + burst * 350L, TimeUnit.MILLISECONDS)
            }
        }
    }

    fun stop() {
        val sock: MulticastSocket?
        synchronized(this) {
            if (!running) return
            running = false
            sock = socket
            socket = null
            joinedIp = null
            bindFailed = false
        }
        if (sock != null && !sock.isClosed) {
            val group = InetAddress.getByAddress(GROUP_BYTES)
            val byebyeTask = runCatching {
                scheduler.submit {
                    responder.byebyeMessages().forEach { bytes ->
                        runCatching { sock.send(DatagramPacket(bytes, bytes.size, group, PORT)) }
                    }
                }
            }.getOrNull()
            runCatching { byebyeTask?.get(BYEBYE_WAIT_MS, TimeUnit.MILLISECONDS) }
        }
        scheduler.shutdownNow()
        listenThread?.interrupt()
        runCatching { sock?.close() }
    }

    private fun scheduleResponses(msg: SsdpInbound.MSearch) {
        val responses = responder.responsesFor(msg)
        if (responses.isEmpty()) return
        val delayMs = responder.responseDelayMs(msg.mxSeconds)
        val target = InetSocketAddress(msg.from, msg.fromPort)
        val sendBatch = Runnable {
            val sock = socket ?: return@Runnable
            responses.forEach { bytes ->
                runCatching { sock.send(DatagramPacket(bytes, bytes.size, target)) }
            }
        }
        runCatching {
            scheduler.schedule(sendBatch, delayMs, TimeUnit.MILLISECONDS)

            scheduler.schedule(sendBatch, delayMs + REPLY_REDUNDANCY_GAP_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun multicast(messages: List<ByteArray>, group: InetAddress) {
        if (messages.isEmpty()) return
        val sock = socket ?: return
        messages.forEach { bytes ->
            runCatching {
                sock.send(DatagramPacket(bytes, bytes.size, group, PORT))
            }
        }
    }

    companion object {
        private const val TAG = "OneSsdp"
        private const val HANDOFF_PREFIX = "NOTIFY * HTTP/1.1\r\nX-One-Handoff: "
        const val GROUP = "239.255.255.250"
        private val GROUP_BYTES = byteArrayOf(239.toByte(), 255.toByte(), 255.toByte(), 250.toByte())
        const val PORT = 1900
        private const val MULTICAST_TTL = 4
        private const val ALIVE_REFRESH_MAX_SEC = 60L
        private const val REPLY_REDUNDANCY_GAP_MS = 200L
        private const val BYEBYE_WAIT_MS = 300L
        private const val REANNOUNCE_GAP_MS = 150L
        private const val INITIAL_RETRY_DELAY_MS = 1_000L
        private const val MAX_RETRY_DELAY_MS = 60_000L
    }
}
