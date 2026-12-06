package com.tvbridge.app

import android.app.Application
import android.content.Context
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
        if (level == android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) trimCaches()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        trimCaches()
    }

    private fun trimCaches() {
        Hub.trimMemory()
        LauncherApps.trimMemory()
        HomeAppearance.trimMemory()
        GlassUi.trimMemory()
    }

    override fun onCreate() {
        super.onCreate()
        installCrashRecorder(this)
        if(DesktopTakeover.unlocked(this))runCatching{getSharedPreferences("startup",0).edit().remove("focus_trace").apply()}
    }

    companion object {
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
                previous?.uncaughtException(thread, error)
            }
        }

        fun lastCrash(context: Context): String? {
            return try {
                val file = File(context.applicationContext.filesDir, CRASH_FILE)
                if (!file.isFile) return null
                file.readText().takeIf { it.isNotBlank() }
            } catch (_: Throwable) {
                null
            }
        }
    }
}
