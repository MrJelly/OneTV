package com.tvbridge.app

/** Main-thread state. A rejected background start never consumes the HOME loop budget. */
internal class HomeLaunchPolicy {
    private val arrivals = java.util.ArrayDeque<Long>()
    private var pendingAt: Long? = null
    private var failures = 0
    private var retryAt = 0L
    private var pausedUntil = 0L
    private var lastResult = "暂无自动拉回记录"
    private var lastAt = -1L

    fun description(now: Long): String {
        if (paused(now)) return "频繁返回桌面，暂停 ${(pausedUntil-now+999)/1000} 秒"
        if (lastAt < 0) return lastResult
        val result=if (pendingAt != null && now >= retryAt) "未确认返回桌面" else lastResult
        return "${(now-lastAt)/1000} 秒前 · $result"
    }

    private fun record(now:Long, result:String) {
        lastAt=now
        lastResult=result
    }

    fun paused(now: Long) = now < pausedUntil

    fun reset() {
        arrivals.clear()
        pendingAt = null
        failures = 0
        retryAt = 0L
        pausedUntil = 0L
    }

    fun canRequest(now: Long): Boolean {
        if (paused(now) || now < retryAt) return false
        if (pendingAt != null) {
            // A firmware can ignore startActivity without throwing.
            rejected(now,"未确认返回桌面")
            return false
        }
        while (arrivals.isNotEmpty() && now - arrivals.first >= 30_000) arrivals.removeFirst()
        if (arrivals.size < 3) return true
        pausedUntil = now + 60_000
        return false
    }

    fun requested(now: Long) {
        record(now,"已请求返回桌面")
        pendingAt = now
        retryAt = now + 2500
    }

    fun rejected(now: Long, reason:String="系统拒绝启动") {
        record(now,reason)
        pendingAt = null
        retryAt = now + (1000L shl failures)
        failures = minOf(failures + 1, 4)
    }

    fun resumed(now: Long) {
        pendingAt?.let {
            if (now - it in 0..2500) {
                arrivals.addLast(now)
                record(now,"已回到 One")
            }
        }
        pendingAt = null
        failures = 0
        retryAt = 0L
    }
}
