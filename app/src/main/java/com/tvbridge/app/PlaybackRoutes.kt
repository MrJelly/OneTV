package com.tvbridge.app

import android.content.Context

class PlaybackRoutes(context:Context) {
    private val prefs = context.getSharedPreferences("playback-routes",0)
    private val health = context.getSharedPreferences("playback-route-health",0)
    private var channel: LiveChannel? = null
    private val failed = mutableSetOf<Int>()
    private var manualAvoid: Int? = null

    private var primaryCount = 0

    fun begin(value: LiveChannel, primary: Int = value.streams.size): Int {
        primaryCount = primary
        channel = value
        failed.clear()
        manualAvoid = null
        val remembered = prefs.getString(PlaylistParser.digest(value.id),null)
        return (0 until primaryCount).minByOrNull { index ->
            val key = PlaylistParser.digest(value.streams[index])
            scoreByKey(key, key == remembered)
        } ?: 0
    }

    fun matchesPrimary(count: Int) = count == primaryCount

    fun reconcile(value: LiveChannel, primary: Int, index: Int): Int {
        val old = channel ?: return begin(value, primary)
        val retained = old.streams.getOrNull(index)?.let { value.streams.indexOf(it) } ?: -1
        if (old.id != value.id || retained < 0) return begin(value, primary)
        val misses = failed.mapNotNull { old.streams.getOrNull(it) }
        failed.clear()
        value.streams.forEachIndexed { i, url -> if (url in misses) failed.add(i) }
        manualAvoid = manualAvoid?.let { value.streams.indexOf(old.streams[it]).takeIf { i -> i >= 0 } }
        channel = value
        primaryCount = primary
        return retained
    }

    fun rendered(index: Int, firstFrameMs: Long = 0) {
        val value = channel ?: return
        val url = value.streams.getOrNull(index) ?: return
        failed.clear()
        manualAvoid = null
        if (value.id == "cast") return
        if (firstFrameMs > 0) {
            val previous = sample(url)
            val sampleMs = firstFrameMs.coerceIn(100, 30_000)
            val average = if (previous == null || previous.latency == 0L) sampleMs else (previous.latency * 3 + sampleMs) / 4
            save(url, average, 0)
        }
        if (index >= primaryCount) return
        val key = PlaylistParser.digest(value.id)
        val digest = PlaylistParser.digest(url)
        if (prefs.getString(key,null) == digest) return
        val edit = prefs.edit()
        if (prefs.all.size >= 200 && !prefs.contains(key)) prefs.all.keys.take(50).forEach { edit.remove(it) }
        edit.putString(key,digest).apply()
    }

    fun hasAlternative(index: Int) = channel?.streams?.indices?.any { it != index && it !in failed } == true

    fun next(index: Int): Int? {
        val value = channel ?: return null
        failed.add(index)
        if (value.id != "cast") value.streams.getOrNull(index)?.let { url ->
            val previous = sample(url)
            save(url, previous?.latency ?: 0, ((previous?.failures ?: 0) + 1).coerceAtMost(4))
        }
        val preferPrimary = (0 until primaryCount).any { it !in failed && it != manualAvoid }
        return (1..value.streams.size).map { (index+it)%value.streams.size }
            .filter { it !in failed && (!preferPrimary || it < primaryCount) }.minByOrNull { if (it == manualAvoid) Long.MAX_VALUE else score(value.streams[it], false) }
    }

    fun manual(previous: Int? = null) {
        failed.clear()
        manualAvoid = previous
    }

    private data class Health(val at: Long, val latency: Long, val failures: Int)

    private fun sampleByKey(key: String): Health? {
        val parts = health.getString(key, null)?.split(',') ?: return null
        if (parts.size != 3) return null
        val at = parts[0].toLongOrNull() ?: return null
        val elapsed = System.currentTimeMillis() - at
        if (elapsed !in 0..86_400_000L) return null
        return Health(at, parts[1].toLongOrNull() ?: return null, parts[2].toIntOrNull() ?: return null)
    }

    private fun sample(url: String): Health? = sampleByKey(PlaylistParser.digest(url))

    private fun scoreByKey(key: String, remembered: Boolean): Long {
        val saved = sampleByKey(key)
        val latency = saved?.latency?.takeIf { it > 0 } ?: 4_000L
        return latency + (saved?.failures ?: 0) * 8_000L - if (remembered) 1_000L else 0L
    }

    private fun score(url: String, remembered: Boolean): Long = scoreByKey(PlaylistParser.digest(url), remembered)

    private fun save(url: String, latency: Long, failures: Int) {
        val key = PlaylistParser.digest(url)
        val edit = health.edit()
        if (!health.contains(key) && health.all.size >= 300) {
            health.all.entries.sortedBy { (_, value) -> value.toString().substringBefore(',').toLongOrNull() ?: 0 }
                .take(50).forEach { edit.remove(it.key) }
        }
        edit.putString(key, "${System.currentTimeMillis()},$latency,$failures").apply()
    }
}
