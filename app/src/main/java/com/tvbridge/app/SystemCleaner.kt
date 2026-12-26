package com.tvbridge.app

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

object SystemCleaner {
    private val running = AtomicBoolean(false)
    private var uiListener: (() -> Unit)? = null

    data class MemoryStats(val availBytes: Long, val totalBytes: Long)
    data class CleanResult(
        val freedMemBytes: Long,
        val freedCacheBytes: Long,
        val deepMode: Boolean,
        val availMemBytes: Long,
        val availStorageBytes: Long
    )

    fun memoryStats(context: Context): MemoryStats {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return MemoryStats(0L, 0L)
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return MemoryStats(info.availMem.coerceAtLeast(0L), info.totalMem.coerceAtLeast(0L))
    }

    fun storageAvailBytes(): Long = runCatching {
        val stat = StatFs(Environment.getDataDirectory().path)
        if (Build.VERSION.SDK_INT >= 18) stat.availableBytes
        else {
            @Suppress("DEPRECATION")
            stat.availableBlocks.toLong() * stat.blockSize.toLong()
        }
    }.getOrDefault(0L).coerceAtLeast(0L)

    fun summary(context: Context): String {
        val mem = memoryStats(context)
        return if (mem.availBytes > 0L) "可用 ${formatSize(mem.availBytes)}" else "清理缓存"
    }

    fun formatSize(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        return when {
            b >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f GB", b / (1024.0 * 1024.0 * 1024.0))
            b >= 1024L * 1024L -> "${b / (1024L * 1024L)} MB"
            b >= 1024L -> "${b / 1024L} KB"
            else -> "$b B"
        }
    }

    internal fun formatResult(result: CleanResult): String {
        val parts = mutableListOf<String>()
        if (result.freedMemBytes >= 1024L * 1024L) parts += "释放内存 ${formatSize(result.freedMemBytes)}"
        if (result.freedCacheBytes >= 1024L) parts += "清理缓存 ${formatSize(result.freedCacheBytes)}"
        val avail = if (result.availMemBytes > 0L) "（当前可用 ${formatSize(result.availMemBytes)}）" else ""
        return when {
            parts.isNotEmpty() -> "已${parts.joinToString("，")}$avail"
            result.deepMode -> "已完成深度清理$avail"
            else -> "当前状态良好$avail"
        }
    }

    internal fun shouldProtect(
        pkg: String,
        ownPackage: String,
        isSystemOnly: Boolean,
        protectedSet: Set<String>
    ): Boolean {
        if (pkg.isBlank() || pkg == ownPackage) return true
        if (isSystemOnly) return true
        if (pkg in protectedSet) return true
        return false
    }

    private fun systemProtectedPackages(context: Context): Set<String> {
        val set = HashSet<String>()
        set.add(context.packageName)
        runCatching {
            val ime = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD).orEmpty()
            ime.substringBefore('/').takeIf { it.isNotBlank() }?.let(set::add)
        }
        runCatching {
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            enabled.split(':').forEach { entry ->
                entry.substringBefore('/').takeIf { it.isNotBlank() }?.let(set::add)
            }
        }
        return set
    }

    private fun dirSize(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var total = 0L
        val children = dir.listFiles() ?: return 0L
        for (child in children) {
            total += if (child.isDirectory) dirSize(child) else child.length().coerceAtLeast(0L)
        }
        return total
    }

    private fun staleApkSize(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var total = 0L
        val children = dir.listFiles() ?: return 0L
        for (child in children) {
            if (child.isFile && child.name.endsWith(".apk", ignoreCase = true)) {
                total += child.length().coerceAtLeast(0L)
            }
        }
        return total
    }

    private fun ownCacheBytes(context: Context): Long {
        val app = context.applicationContext
        return dirSize(app.cacheDir) + dirSize(app.externalCacheDir) + staleApkSize(app.filesDir)
    }

    private fun clearDir(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var freed = 0L
        val children = dir.listFiles() ?: return 0L
        for (child in children) {
            if (child.isDirectory) {
                freed += clearDir(child)
                runCatching { child.delete() }
            } else {
                val len = child.length().coerceAtLeast(0L)
                if (runCatching { child.delete() }.getOrDefault(false)) freed += len
            }
        }
        return freed
    }

    private fun clearStaleApks(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var freed = 0L
        val children = dir.listFiles() ?: return 0L
        for (child in children) {
            if (child.isFile && child.name.endsWith(".apk", ignoreCase = true)) {
                val len = child.length().coerceAtLeast(0L)
                if (runCatching { child.delete() }.getOrDefault(false)) freed += len
            }
        }
        return freed
    }

    private fun cleanNow(context: Context): CleanResult {
        val appContext = context.applicationContext
        val beforeMem = memoryStats(appContext).availBytes
        val beforeStorage = storageAvailBytes()

        var clearedOwnBytes = 0L
        clearedOwnBytes += clearDir(appContext.cacheDir)
        clearedOwnBytes += clearDir(appContext.externalCacheDir)
        clearedOwnBytes += clearStaleApks(appContext.filesDir)

        val protected = systemProtectedPackages(appContext)
        val pm = appContext.packageManager
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (am != null && Build.VERSION.SDK_INT < 34) {
            val installed = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
            for (app in installed) {
                val isSystemOnly = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                    (app.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                if (!shouldProtect(app.packageName, appContext.packageName, isSystemOnly, protected)) {
                    runCatching { am.killBackgroundProcesses(app.packageName) }
                }
            }
        }

        val deepViaAdb = runCatching { Hub.adb.cleanSystem(killBackground = true, trimCaches = true) }.getOrDefault(false)

        runCatching { Thread.sleep(300L) }
        val afterMem = memoryStats(appContext).availBytes
        val afterStorage = storageAvailBytes()
        val freedMem = (afterMem - beforeMem).coerceAtLeast(0L)
        val storageGain = (afterStorage - beforeStorage).coerceAtLeast(0L)
        val freedCache = maxOf(clearedOwnBytes, storageGain)

        return CleanResult(
            freedMemBytes = freedMem,
            freedCacheBytes = freedCache,
            deepMode = deepViaAdb,
            availMemBytes = afterMem,
            availStorageBytes = afterStorage
        )
    }

    fun settings(activity: Activity, changed: () -> Unit) {
        val unit = NativeUi.scale(activity)
        fun dp(n: Int) = (n * 2 * unit).toInt()
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
        }

        fun statusLabel() = TextView(activity).apply {
            NativeUi.textSize(this, 30f)
            setTextColor(GlassUi.ink(activity))
        }
        val memoryView = statusLabel()
        val storageView = statusLabel()
        val cacheView = statusLabel().apply { visibility = android.view.View.GONE }
        val stats = LinearLayout(activity).apply {
            gravity = android.view.Gravity.CENTER
            addView(memoryView, LinearLayout.LayoutParams(-2, -2))
            addView(storageView, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(14) })
            addView(cacheView, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(14) })
        }
        body.addView(stats, LinearLayout.LayoutParams(-1, -2))
        body.addView(android.view.View(activity), LinearLayout.LayoutParams(1, dp(14)))

        fun refresh() {
            val mem = memoryStats(activity)
            val storage = storageAvailBytes()
            memoryView.text = "内存 ${formatSize(mem.availBytes)} / ${formatSize(mem.totalBytes)}"
            storageView.text = "存储可用 ${formatSize(storage)}"
            changed()
            AppThreads.onIo {
                val cache = ownCacheBytes(activity)
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    cacheView.visibility = if (cache >= 1024L) android.view.View.VISIBLE else android.view.View.GONE
                    cacheView.text = "缓存 ${formatSize(cache)}"
                }
            }
        }

        val cleanBtn = android.widget.Button(activity).apply {
            text = "立即清理"
            isAllCaps = false
            maxLines = 1
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            if (Build.VERSION.SDK_INT >= 21) {
                backgroundTintList = null
                stateListAnimator = null
                elevation = 0f
            }
            if (Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
            background = GlassUi.surface(this, 18f)
            NativeUi.textSize(this, 30f)
            setTextColor(GlassUi.colors(activity))
            setPadding(dp(16), 0, dp(16), 0)
            NativeUi.touchClicks(this)
        }
        body.addView(cleanBtn, LinearLayout.LayoutParams(-2, dp(40)))
        fun syncCleanButton() {
            val active = running.get()
            cleanBtn.isEnabled = !active
            cleanBtn.text = if (active) "正在清理…" else "立即清理"
        }
        syncCleanButton()
        val listener: () -> Unit = {
            syncCleanButton()
            refresh()
        }
        uiListener = listener
        cleanBtn.setOnClickListener {
            if (!running.compareAndSet(false, true)) return@setOnClickListener
            syncCleanButton()
            AppThreads.onIo(onRejected = {
                running.set(false)
                activity.runOnUiThread {
                    syncCleanButton()
                    if (uiListener !== listener) uiListener?.invoke()
                    NativeUi.notice(activity, "任务繁忙，请稍后重试")
                }
            }) {
                val result = runCatching { cleanNow(activity) }.getOrNull()
                running.set(false)
                activity.runOnUiThread {
                    if (activity.isFinishing || (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed)) return@runOnUiThread
                    syncCleanButton()
                    if (uiListener !== listener) uiListener?.invoke()
                    if (result != null) {
                        NativeUi.notice(activity, formatResult(result))
                        if (uiListener === listener || uiListener == null) refresh()
                    } else {
                        NativeUi.notice(activity, "清理失败，请稍后重试")
                    }
                }
            }
        }

        refresh()
        val dialog = NativeUi.show(
            AlertDialog.Builder(activity)
                .setTitle("一键清理")
                .setView(body),
            widthDp = 360,
            initialFocus = cleanBtn
        )
        dialog.setOnDismissListener {
            NativeUi.handleExternalDismiss(dialog)
            if (uiListener === listener) uiListener = null
        }
    }
}
