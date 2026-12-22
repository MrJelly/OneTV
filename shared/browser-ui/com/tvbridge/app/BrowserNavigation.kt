package com.tvbridge.app

import java.net.URI
import java.net.URLEncoder

internal object BrowserNavigation {
    val engines = linkedMapOf("bing" to "必应", "baidu" to "百度", "google" to "Google")
    fun resolve(input: String, engine: String): String? {
        val value = input.trim()
        if (value.isEmpty() || value.length > 2000 || value.any { it.isISOControl() }) return null
        val explicit = value.contains("://")
        val address = explicit || (!value.any { it.isWhitespace() } &&
            (Regex("^localhost(?::[0-9]+)?(?:/.*)?$", RegexOption.IGNORE_CASE).matches(value) || Regex("^[^/\\s]+\\.[^/\\s]+(?:/.*)?$").matches(value)))
        if (address) {
            val raw = if (explicit) value else "https://$value"
            val url = raw.toByteArray(Charsets.UTF_8).joinToString("") { byte ->
                if (byte < 0) "%%%02X".format(byte.toInt() and 0xff) else byte.toInt().toChar().toString()
            }
            return runCatching { URI(url).takeIf { it.scheme?.lowercase() in listOf("http", "https") && it.userInfo == null && !it.host.isNullOrEmpty() }?.toASCIIString() }.getOrNull()
        }
        if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(value)) return null
        val base = when (engine) { "baidu" -> "https://www.baidu.com/s?wd="; "google" -> "https://www.google.com/search?q="; else -> "https://cn.bing.com/search?q=" }
        return base + URLEncoder.encode(value, "UTF-8")
    }
}
