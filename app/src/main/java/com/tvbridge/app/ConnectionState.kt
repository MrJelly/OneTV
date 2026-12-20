package com.tvbridge.app

import android.content.Context
import android.os.Build
import android.os.SystemClock
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

object ConnectionState {
    @Volatile private var cachedAddresses = emptyList<String>()
    @Volatile private var cachedAddressesMs = 0L
    private val refreshing = AtomicBoolean(false)

    private const val FRESH_TTL_MS = 30_000L
    private const val EMPTY_RETRY_MS = 5_000L

    fun invalidate() {
        cachedAddresses = emptyList()
        cachedAddressesMs = 0L
    }

    fun addresses(context: Context, port: Int, onUpdated: (() -> Unit)? = null): List<String> {
        val current = cachedAddresses
        val now = SystemClock.elapsedRealtime()
        val age = now - cachedAddressesMs
        val fresh = if (current.isNotEmpty()) {
            age < FRESH_TTL_MS && current.all { it.endsWith(":$port") }
        } else {
            cachedAddressesMs != 0L && age < EMPTY_RETRY_MS
        }
        if (fresh) return current

        if (refreshing.compareAndSet(false, true)) {
            val app = context.applicationContext
            AppThreads.onIo(onRejected={refreshing.set(false)}) {
                var changed = false
                try {
                    val found = compute(app, port)
                    changed = found != cachedAddresses
                    cachedAddresses = found
                    cachedAddressesMs = SystemClock.elapsedRealtime()
                } finally {
                    refreshing.set(false)
                }
                if (changed) onUpdated?.invoke()
            }
        }
        return current
    }

    private fun compute(context: Context, port: Int): List<String> {
        return try {
            val linkProps = if (Build.VERSION.SDK_INT >= 23) {
                runCatching {
                    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                    manager.activeNetwork?.let(manager::getLinkProperties)
                }.getOrNull()
            } else null
            val preferred = if (Build.VERSION.SDK_INT >= 23) linkProps?.interfaceName else null
            val interfaces = runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                    .filter { it.isUp && !it.isLoopback }
                    .sortedBy { if (it.name == preferred) 0 else if (it.name.startsWith("eth") || it.name.startsWith("wlan")) 1 else 2 }
            }.getOrDefault(emptyList())
            val lan = interfaces.filter { !it.isPointToPoint }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
                .filter { it.isSiteLocalAddress }.map { "http://${it.hostAddress}:$port" }
            if (lan.isNotEmpty()) return lan

            if (Build.VERSION.SDK_INT >= 23 && linkProps != null) {
                val fromLink = linkProps.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>()
                    .filter { it.isSiteLocalAddress }.map { "http://${it.hostAddress}:$port" }
                if (fromLink.isNotEmpty()) return fromLink
            }

            val p2p = interfaces.filter { it.isPointToPoint }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
                .filter { it.isSiteLocalAddress }.map { "http://${it.hostAddress}:$port" }
            if (p2p.isNotEmpty()) return p2p

            val routed = runCatching {
                DatagramSocket().use { socket ->
                    socket.connect(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)), 53)
                    (socket.localAddress as? Inet4Address)
                        ?.takeIf { !it.isLoopbackAddress && !it.isAnyLocalAddress && !it.isLinkLocalAddress }
                        ?.hostAddress
                }
            }.getOrNull()
            if (routed != null) listOf("http://$routed:$port") else emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }
}
