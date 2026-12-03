package com.tvbridge.app

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal object ProcessOutput {
    fun read(process: Process, timeoutMs: Long): String? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(1, 120_000))
        val stdout = task { drain(process.inputStream, true) }
        val stderr = task { drain(process.errorStream, false) }
        val exit = task { process.waitFor() }
        try {
            if (exit.before(deadline) != 0) return null
            stderr.before(deadline)
            return stdout.before(deadline)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } catch (_: TimeoutException) {
            return null
        } catch (_: ExecutionException) {
            return null
        } finally {
            stdout.cancel(true)
            stderr.cancel(true)
            exit.cancel(true)
            task { process.destroy() }
        }
    }

    private fun drain(stream: InputStream, capture: Boolean): String = stream.use {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val count = it.read(buffer)
            if (count < 0) break
            if (capture) {
                val available = 1024 * 1024 - output.size()
                if (available > 0) output.write(buffer, 0, minOf(available, count))
            }
        }
        output.toString("UTF-8")
    }

    private fun <T> task(block: () -> T): FutureTask<T> = FutureTask<T> { block() }.also { work ->
        Thread(work, "one-process-io").apply { isDaemon = true }.start()
    }

    private fun <T> FutureTask<T>.before(deadline: Long): T =
        get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
}
