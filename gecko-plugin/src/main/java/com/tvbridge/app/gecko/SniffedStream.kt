package com.tvbridge.app.gecko

import com.tvbridge.app.GeckoLaunch
import org.json.JSONObject

/** Keep the headers and URL together as a stream moves through discovery, ranking and handoff. */
internal data class SniffedStream(val url: String, val referer: String, val origin: String, val ua: String) {
    fun headers(page: String): JSONObject = JSONObject().put("Referer", referer.ifBlank { page }).put("Origin", origin)

    companion object {
        const val LIMIT = 6

        fun candidates(page: String, activeUrl: String?, discovered: List<SniffedStream>): List<SniffedStream> {
            val active = GeckoLaunch.webUrl(activeUrl)?.let { url ->
                discovered.firstOrNull { it.url == url } ?: SniffedStream(url, page, "", "")
            }
            return (listOfNotNull(active) + discovered)
                .filter { GeckoLaunch.webUrl(it.url) != null }
                .distinctBy { it.url }
                .sortedBy {
                    when {
                        it.url.contains(".m3u8", true) -> 0
                        it.url.contains(".mpd", true) -> 1
                        else -> 2
                    }
                }.take(LIMIT)
        }
    }
}
