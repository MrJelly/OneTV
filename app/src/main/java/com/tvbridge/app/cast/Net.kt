package com.tvbridge.app.cast

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

object Net {

    fun lanIpv4(): String? = lanInterfaceAndIpv4()?.second

    fun lanInterfaceAndIpv4(): Pair<NetworkInterface, String>? =
        lanInterfaceAndAddress()?.let { (nif, addr) -> addr.hostAddress?.let { nif to it } }

    fun lanInterfaceAndAddress(): Pair<NetworkInterface, InetAddress>? = runCatching {
        val candidates = NetworkInterface.getNetworkInterfaces()
            ?.asSequence()
            ?.filter { it.isUp && !it.isLoopback }
            ?.mapNotNull { nif ->
                val ipv4 = nif.inetAddresses.asSequence()
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull { it.isSiteLocalAddress }
                ipv4?.let { nif to (it as InetAddress) }
            }
            ?.toList()
            .orEmpty()

        if (candidates.isEmpty()) return@runCatching null

        candidates.minByOrNull { (nif, _) -> interfaceRank(nif) }
    }.getOrNull()

    private fun interfaceRank(nif: NetworkInterface): Int {
        val name = nif.name.orEmpty().lowercase()
        val isTunnelOrVirtual = nif.isPointToPoint || nif.isVirtual ||
            name.startsWith("tun") || name.startsWith("tap") ||
            name.startsWith("ppp") || name.startsWith("p2p") ||
            name.startsWith("rmnet") || name.startsWith("dummy")
        val multicast = runCatching { nif.supportsMulticast() }.getOrDefault(false)
        return when {
            !isTunnelOrVirtual && multicast && name.startsWith("eth") -> 0
            !isTunnelOrVirtual && multicast && name.startsWith("wlan") -> 1
            !isTunnelOrVirtual && multicast -> 2
            !isTunnelOrVirtual -> 3
            else -> 4
        }
    }
}
