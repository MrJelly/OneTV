package com.tvbridge.app.cast.ssdp

import java.util.UUID

data class SsdpIdentity(
    val uuid: String,
    val location: String,
    val serverToken: String,
    val maxAgeSeconds: Int = 1800,
)

object DeviceUuid {
    private const val SALT = "com.tvbridge.app:"
    private val UNUSABLE_IDS = setOf("null", "unknown", "9774d56d682e549c")

    fun derive(deviceId: String?): String? {
        val trimmed = deviceId?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.lowercase() in UNUSABLE_IDS) return null
        return "uuid:${UUID.nameUUIDFromBytes("$SALT$trimmed".toByteArray(Charsets.UTF_8))}"
    }
}

object LanEndpointPolicy {
    fun isUsableLanIp(ip: String?): Boolean {
        val trimmed = ip?.trim().orEmpty()
        return trimmed.isNotEmpty() && trimmed != "0.0.0.0" && !trimmed.startsWith("127.")
    }

    fun formatEndpoint(ip: String?, port: Int): String =
        if (!isUsableLanIp(ip) || port <= 0) "" else "${ip!!.trim()}:$port"

    fun locationUrl(ip: String?, port: Int): String? {
        val ep = formatEndpoint(ip, port)
        return if (ep.isEmpty()) null else "http://$ep/desc.xml"
    }
}
