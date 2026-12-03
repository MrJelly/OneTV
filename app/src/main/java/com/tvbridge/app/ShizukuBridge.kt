package com.tvbridge.app

import android.content.pm.PackageManager

object ShizukuBridge {
    private fun shizukuClass(): Class<*>? = runCatching {
        Class.forName("rikka.shizuku.Shizuku")
    }.getOrNull()

    fun isReady(): Boolean {
        val cls = shizukuClass() ?: return false
        return runCatching {
            val alive = cls.getMethod("pingBinder").invoke(null) as? Boolean ?: false
            if (!alive) return false
            val perm = cls.getMethod("checkSelfPermission").invoke(null) as? Int ?: -1
            perm == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun exec(command: String, timeoutMs: Long = 10_000L): String? {
        if (!isReady()) return null
        val cls = shizukuClass() ?: return null
        return runCatching {
            val method = cls.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            val process = method.invoke(null, arrayOf("sh", "-c", command), null, null) as? Process
                ?: return null
            ProcessOutput.read(process, timeoutMs)
        }.getOrNull()
    }
}
