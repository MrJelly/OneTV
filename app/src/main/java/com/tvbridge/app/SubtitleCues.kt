package com.tvbridge.app

object SubtitleCues {
    private val markupTag = Regex("<[^>]*>")
    data class Cue(val startMs: Long, val endMs: Long, val text: String)

    fun parse(input: String): List<Cue> {
        val cues = ArrayList<Cue>()
        val normalized = input.replace("\r\n", "\n").replace('\r', '\n')
        for (block in normalized.split("\n\n")) {
            if (cues.size >= MAX_CUES) break
            parseBlock(block)?.let { cues.add(it) }
        }
        cues.sortBy { it.startMs }
        return cues
    }

    fun activeText(cues: List<Cue>, positionMs: Long): String = buildString {
        for (cue in cues) {
            if (cue.startMs > positionMs) break
            if (positionMs < cue.endMs) {
                if (isNotEmpty()) append('\n')
                append(cue.text)
            }
        }
    }

    private fun parseBlock(block: String): Cue? {
        val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val timeIndex = lines.indexOfFirst { it.contains("-->") }
        if (timeIndex < 0) return null
        val parts = lines[timeIndex].split("-->")
        if (parts.size < 2) return null
        val start = parseTime(parts[0].trim().substringBefore(' ')) ?: return null
        val end = parseTime(parts[1].trim().substringBefore(' ')) ?: return null
        if (end <= start) return null
        val text = cleanText(lines.drop(timeIndex + 1).joinToString("\n"))
        if (text.isEmpty()) return null
        return Cue(start, end, text)
    }

    private fun parseTime(raw: String): Long? {
        val normalized = raw.trim().replace(',', '.')
        val fields = normalized.split(':')
        return runCatching {
            when (fields.size) {
                2 -> {
                    val minutes = fields[0].toLong()
                    val seconds = fields[1].split('.')
                    val sec = seconds[0].toLong()
                    val millis = if (seconds.size > 1) seconds[1].padEnd(3, '0').take(3).toLong() else 0L
                    (minutes * 60 + sec) * 1000 + millis
                }
                3 -> {
                    val hours = fields[0].toLong()
                    val minutes = fields[1].toLong()
                    val seconds = fields[2].split('.')
                    val sec = seconds[0].toLong()
                    val millis = if (seconds.size > 1) seconds[1].padEnd(3, '0').take(3).toLong() else 0L
                    ((hours * 60 + minutes) * 60 + sec) * 1000 + millis
                }
                else -> null
            }
        }.getOrNull()
    }

    private fun cleanText(raw: String): String {
        return raw.replace(markupTag, "")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
            .trim()
    }

    private const val MAX_CUES = 5000
}
