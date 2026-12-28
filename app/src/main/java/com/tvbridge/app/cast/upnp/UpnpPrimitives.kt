package com.tvbridge.app.cast.upnp

import java.util.Locale

enum class UpnpService(val serviceType: String, val pathSegment: String) {
    AVT("urn:schemas-upnp-org:service:AVTransport:1", "avt"),
    RCS("urn:schemas-upnp-org:service:RenderingControl:1", "rcs"),
    CM("urn:schemas-upnp-org:service:ConnectionManager:1", "cmn");

    companion object {
        fun fromUrn(urn: String?): UpnpService? =
            entries.firstOrNull { it.serviceType == urn }
    }
}

data class RendererDescription(
    val friendlyName: String,
    val uuid: String,
    val manufacturer: String,
    val modelName: String,
    val baseUrl: String,
)

object UpnpTime {
    private val pattern = Regex("""^(\d+):(\d{1,2}):(\d{1,2})(\.\d+)?$""")

    fun parseHmsToMs(text: String?): Long? {
        val value = text?.trim() ?: return null
        val secondsOnly = value.toLongOrNull()
        if (secondsOnly != null) return secondsOnly.takeIf { it in 0..Long.MAX_VALUE / 1000 }?.times(1000)
        val m = pattern.matchEntire(value) ?: return null
        val hours = m.groupValues[1].toLongOrNull() ?: return null
        if (hours > Long.MAX_VALUE / 3_600_000 - 1) return null
        val minutes = m.groupValues[2].toLong()
        val seconds = m.groupValues[3].toLong()
        if (minutes >= 60 || seconds >= 60) return null
        val fractionSeconds = m.groupValues[4].takeIf { it.isNotEmpty() }?.toDouble() ?: 0.0
        return hours * 3_600_000 + minutes * 60_000 + seconds * 1_000 + (fractionSeconds * 1_000).toLong()
    }

    fun renderMsToHms(ms: Long): String {
        val total = ms.coerceAtLeast(0) / 1000
        return "%d:%02d:%02d".format(Locale.US, total / 3600, (total % 3600) / 60, total % 60)
    }
}

internal object XmlUtil {
    fun escape(text: String?): String = buildString {
        for (c in text ?: return "") {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(c)
            }
        }
    }
}

object MimeInference {
    const val HLS: String = "application/vnd.apple.mpegurl"
    const val DASH: String = "application/dash+xml"

    fun manifestMime(contentType: String?): String? = when (contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)) {
        "application/vnd.apple.mpegurl", "application/mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl" -> HLS
        DASH -> DASH
        else -> null
    }

    fun guessMimeType(uri: String?): String? = when {
        uri == null -> null
        uri.contains("m3u8", ignoreCase = true) -> HLS
        uri.contains(".mpd", ignoreCase = true) -> DASH
        else -> null
    }
}
