package com.tvbridge.app.cast.ssdp

import java.net.InetAddress

sealed interface SsdpInbound {

    data class MSearch(
        val st: String,
        val mxSeconds: Int?,
        val man: String?,
        val from: InetAddress,
        val fromPort: Int = 0,
    ) : SsdpInbound

    data class Ignored(val reason: String) : SsdpInbound
}

object SsdpMessageParser {

    fun parse(datagram: ByteArray, from: InetAddress, fromPort: Int = 0): SsdpInbound {
        val text = datagram.decodeToString().trimEnd('\u0000')
        val firstLineEnd = text.indexOf('\n').let { if (it == -1) text.length else it }
        val startLine = text.substring(0, firstLineEnd).trim { it == ' ' || it == '\r' || it == '\n' }
        if (!startLine.startsWith("M-SEARCH")) return SsdpInbound.Ignored("not M-SEARCH: $startLine")

        val headers = parseHeaders(text.substring(firstLineEnd))
        val man = headers["MAN"]?.replace("\"", "")?.trim()
        if (man.isNullOrEmpty()) return SsdpInbound.Ignored("missing MAN")
        if (!man.contains("ssdp:discover", ignoreCase = true)) {
            return SsdpInbound.Ignored("unknown MAN: $man")
        }
        val st = headers["ST"]?.trim()
        if (st.isNullOrEmpty()) return SsdpInbound.Ignored("missing ST")

        return SsdpInbound.MSearch(
            st = st,
            mxSeconds = headers["MX"]?.trim()?.toIntOrNull(),
            man = man,
            from = from,
            fromPort = fromPort,
        )
    }

    private fun parseHeaders(block: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        block.lineSequence().forEach { line ->
            val idx = line.indexOf(':')
            if (idx > 0) {
                map[line.substring(0, idx).trim().uppercase()] = line.substring(idx + 1).trim()
            }
        }
        return map
    }
}
