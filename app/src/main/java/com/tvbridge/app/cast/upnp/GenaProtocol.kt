package com.tvbridge.app.cast.upnp

import java.net.URI

object GenaProtocol {

    const val DEFAULT_TIMEOUT = 1800
    const val MIN_TIMEOUT = 60
    const val MAX_TIMEOUT = 86_400
    const val MAX_CALLBACKS_PER_SUB = 4
    private const val SECOND_PREFIX = "Second-"

    fun parseTimeout(raw: String?): Int {
        val value = raw?.trim() ?: return DEFAULT_TIMEOUT
        if (!value.startsWith(SECOND_PREFIX, ignoreCase = true)) return DEFAULT_TIMEOUT
        val tail = value.substring(SECOND_PREFIX.length).trim()
        if (tail.equals("infinite", ignoreCase = true)) return DEFAULT_TIMEOUT
        return tail.toIntOrNull()?.coerceIn(MIN_TIMEOUT, MAX_TIMEOUT) ?: DEFAULT_TIMEOUT
    }

    fun parseCallbacks(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return Regex("<([^>]+)>")
            .findAll(raw)
            .map { it.groupValues[1].trim() }
            .filter(::isAllowedCallbackUrl)
            .distinct()
            .take(MAX_CALLBACKS_PER_SUB)
            .toList()
    }

    fun isAllowedCallbackUrl(url: String): Boolean {
        if (url.isEmpty() || url.any { it == '\r' || it == '\n' || it < ' ' }) return false
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (!uri.scheme.equals("http", ignoreCase = true)) return false
        val host = uri.host?.trim()?.lowercase() ?: return false
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "0.0.0.0" || host.startsWith("127.")) return false
        if (host == "::1" || host == "[::1]") return false
        if (host.startsWith("::ffff:127.") || host.startsWith("[::ffff:127.")) return false
        if (uri.port != -1 && uri.port !in 1..65535) return false
        return true
    }

    fun nextSeq(current: Long): Long {
        val next = (current + 1L) and 0xFFFF_FFFFL
        return if (next == 0L) 1L else next
    }
}
