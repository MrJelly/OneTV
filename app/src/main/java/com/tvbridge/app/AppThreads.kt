package com.tvbridge.app

import android.os.Handler
import android.os.Looper
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object AppThreads {
    private fun daemonFactory(prefix: String): ThreadFactory = ThreadFactory { runnable ->
        Thread(runnable, prefix).apply { isDaemon = true }
    }

    val state: ExecutorService = Executors.newSingleThreadExecutor(daemonFactory("app-state"))

    val boot: ExecutorService = Executors.newSingleThreadExecutor(daemonFactory("app-boot"))

    val persist: ExecutorService = Executors.newSingleThreadExecutor(daemonFactory("app-persist"))

    private fun pool(name: String, size: Int, capacity: Int): ExecutorService {
        val seq = AtomicInteger(1)
        return ThreadPoolExecutor(size, size, 30L, TimeUnit.SECONDS, LinkedBlockingQueue(capacity),
            ThreadFactory { task -> Thread(task, "app-$name-${seq.getAndIncrement()}").apply { isDaemon = true } }
        ).apply { allowCoreThreadTimeOut(true) }
    }

    private val io = pool("io", OneApplication.byHeap(8, 4), 256)
    private val net = pool("net", OneApplication.byHeap(6, 3), 128)

    val main = Handler(Looper.getMainLooper())

    fun onState(block: () -> Unit) = state.execute(block)
    fun onBoot(block: () -> Unit) = boot.execute(block)
    fun onPersist(block: () -> Unit) = persist.execute(block)
    fun onIo(onRejected:()->Unit = {}, block: () -> Unit):Boolean = TaskSubmission.submit(io,{
        android.util.Log.w("AppThreads","IO queue full; task rejected")
        onRejected()
    },block)
    fun onNet(onRejected:()->Unit = {}, block: () -> Unit):Boolean = TaskSubmission.submit(net,{
        android.util.Log.w("AppThreads","Network queue full; task rejected")
        onRejected()
    },block)
}
