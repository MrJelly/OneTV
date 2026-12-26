package com.tvbridge.app

import android.app.Application
import android.content.Context
import android.content.ComponentCallbacks2
import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class OneApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        if (android.os.Build.VERSION.SDK_INT < 21) androidx.multidex.MultiDex.install(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        trimCaches(level)
    }

    private fun trimCaches(level: Int) {
        if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return
        if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) return
        val low = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        val critical = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        Hub.trimMemory(low)
        if (low) {
            LauncherApps.trimMemory(critical)
            HomeAppearance.trimMemory(critical)
        }
        if (critical) {
            GlassUi.trimMemory()
            UiSounds.release()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        trimCaches(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    override fun onCreate() {
        super.onCreate()
        smallHeap = DeviceProfile.lowRam(this) || Runtime.getRuntime().maxMemory() <= 128L * 1024 * 1024
        installCrashRecorder(this)
        if(DesktopTakeover.unlocked(this))runCatching{getSharedPreferences("startup",0).edit().remove("focus_trace").apply()}
    }

    companion object {
        @Volatile private var smallHeap = false
        internal fun byHeap(normal: Int, small: Int) = if (smallHeap) small else normal
        internal fun cacheBytes(normal: Int, small: Int) = byHeap(normal, small) * 1024 * 1024
        private const val CRASH_FILE = "last-crash.txt"
        private val installed = AtomicBoolean(false)

        fun installCrashRecorder(context: Context) {
            if (!installed.compareAndSet(false, true)) return
            val app = context.applicationContext
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                try {
                    val dir = app.filesDir
                    if (dir != null && (dir.isDirectory || dir.mkdirs())) {
                        File(dir, CRASH_FILE).writeText(
                            "Thread: ${thread.name}\n" + Log.getStackTraceString(error)
                        )
                    }
                } catch (_: Throwable) {
                }
                try {
                    CrashReporter.record(app, error)
                } catch (_: Throwable) {
                }
                previous?.uncaughtException(thread, error)
            }
        }
    }
}
