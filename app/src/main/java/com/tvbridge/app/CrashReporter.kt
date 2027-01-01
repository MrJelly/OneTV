package com.tvbridge.app

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

internal object CrashReporter {
    enum class Signal(val code: String) {
        DESKTOP_GUARD_UNBOUND("desktop.guard_unbound"),
        DESKTOP_HANDOVER_ERROR("desktop.handover_error"),
        DESKTOP_RESTORE_INCOMPLETE("desktop.restore_incomplete"),
        DESKTOP_TAKEOVER_STATE("desktop.takeover_state"),
        CAST_PLAYBACK_ERROR("cast.playback_error"),
        WEBVIEW_LOAD_ERROR("browser.webview_load_error"),
        WEBVIEW_TLS_ERROR("browser.webview_tls_error"),
        WEBVIEW_HTTP_ERROR("browser.webview_http_error"),
        WEBVIEW_RENDERER_EXIT("browser.webview_renderer_exit"),
        GECKO_RECOVERY_FAILED("browser.gecko_recovery_failed"),
        GECKO_LOAD_ERROR("browser.gecko_load_error"),
        BROWSER_PLAYBACK_ERROR("browser.playback_error"),
        LIVE_PLAYBACK_ERROR("live.playback_error"),
        WEATHER_FETCH_ERROR("weather.fetch_error"),
        BOOT_LAUNCH_FAILED("boot.launch_failed"),
        REMOTE_FOREGROUND_REJECTED("remote.foreground_rejected"),
    }

    private const val MAX_FILES = 8
    private const val MAX_BYTES = 24_576
    private const val RETRY_MS = 60_000L
    private const val SIGNAL_INTERVAL_MS = 15 * 60_000L
    private val symbol = Regex("[\\p{L}\\p{N}_.$<>-]+")
    private val safeDetail = Regex("[A-Za-z][A-Za-z0-9_]*=[A-Za-z0-9_-]+(?: [A-Za-z][A-Za-z0-9_]*=[A-Za-z0-9_-]+)*")
    private val sending = AtomicBoolean(false)
    private val signalTimes = java.util.LinkedHashMap<String, Long>()
    @Volatile private var nextAttempt = 0L
    private val endpoint = runCatching {
        URL(BuildConfig.DIAGNOSTICS_URL).takeIf {
            it.protocol == "https" && it.host.isNotEmpty() && it.userInfo == null && it.ref == null
        }
    }.getOrNull()
    private val configured = endpoint != null && BuildConfig.DIAGNOSTICS_TOKEN.isNotBlank()

    fun record(context: Context, error: Throwable) {
        if (!configured) return
        val causes = JSONArray()
        var current: Throwable? = error
        repeat(3) {
            val cause = current ?: return@repeat
            val frames = JSONArray()
            cause.stackTrace.take(24).forEach { frame ->
                val owner = frame.className.takeIf(symbol::matches)?.take(120) ?: return@forEach
                val method = frame.methodName.takeIf(symbol::matches)?.take(56) ?: return@forEach
                val file = frame.fileName?.takeIf(symbol::matches)?.take(80) ?: "Unknown Source"
                val location = if (frame.lineNumber > 0) "$file:${frame.lineNumber}" else file
                frames.put("$owner.$method($location)")
            }
            causes.put(JSONObject().put("type", cause.javaClass.name.take(160)).put("frames", frames))
            current = cause.cause?.takeIf { it !== cause }
        }
        persist(context, "crash", JSONObject().put("causes", causes))
    }

    fun signal(context: Context, signal: Signal, code: Int? = null, detail: String? = null) {
        if (!configured) return
        val now = SystemClock.elapsedRealtime()
        val safe = detail?.takeIf { it.length <= 240 && safeDetail.matches(it) }
        val key = "$signal/$code/$safe"
        synchronized(signalTimes) {
            val last = signalTimes[key]
            if (last != null && now - last < SIGNAL_INTERVAL_MS) return
            signalTimes.entries.removeAll { now - it.value >= SIGNAL_INTERVAL_MS }
            if (signalTimes.size >= 64) signalTimes.remove(signalTimes.keys.first())
            signalTimes[key] = now
        }
        val app = context.applicationContext
        AppThreads.onIo(onRejected = { synchronized(signalTimes) { signalTimes.remove(key) } }) {
            runCatching { persist(app, signal.code, JSONObject().put("code", code).put("detail", safe)) }
            flush(app)
        }
    }

    private fun directory(context: Context): File {
        val base = if (Build.VERSION.SDK_INT >= 21) context.noBackupFilesDir else context.filesDir
        val dir = File(base, "diagnostics")
        if (Build.VERSION.SDK_INT < 21) migrateLegacyDiagnostics(File(context.cacheDir, "diagnostics"), dir)
        return dir
    }

    @Synchronized
    internal fun migrateLegacyDiagnostics(legacy: File, target: File) {
        val legacyFiles = runCatching { legacy.listFiles()?.toList() }.getOrNull().orEmpty()
        if (legacyFiles.isEmpty()) return
        if (runCatching { legacy.canonicalPath == target.canonicalPath }.getOrDefault(false)) return
        if (!target.isDirectory && !target.mkdirs()) return
        legacyFiles.filter { it.isFile }.forEach { file ->
            val destination = File(target, file.name)
            if (destination.exists()) {
                runCatching { AtomicFile(file).delete() }
            } else if (!runCatching { file.renameTo(destination) }.getOrDefault(false)) {
                val copied = runCatching {
                    val stored = AtomicFile(destination)
                    val output = stored.startWrite()
                    try {
                        file.inputStream().use { it.copyTo(output) }
                        stored.finishWrite(output)
                    } catch (error: Throwable) {
                        stored.failWrite(output)
                        throw error
                    }
                }.isSuccess
                if (copied) runCatching { AtomicFile(file).delete() }
            }
        }
        runCatching { legacy.delete() }
    }

    @Synchronized
    private fun persist(context: Context, type: String, details: JSONObject) {
        val dir = directory(context)
        if (!dir.isDirectory && !dir.mkdirs()) return
        val id = UUID.randomUUID().toString()
        val bytes = details.put("id", id).put("type", type)
            .put("occurred", System.currentTimeMillis() / 1000)
            .put("manufacturer", Build.MANUFACTURER.orEmpty().take(64))
            .put("model", Build.MODEL.orEmpty().take(96))
            .put("api", Build.VERSION.SDK_INT)
            .put("version", BuildConfig.VERSION_NAME)
            .put("build", BuildConfig.VERSION_CODE)
            .put("variant", BuildConfig.DIAGNOSTICS_VARIANT)
            .put("revision", BuildConfig.DIAGNOSTICS_REVISION.take(40))
            .toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES) return
        val existing = files(dir)
        val overflow = existing.size - MAX_FILES + 1
        if (overflow > 0) {
            val ordered = existing.sortedBy { !it.name.startsWith("event-") }
            if (type != "crash" && ordered.take(overflow).any { it.name.startsWith("crash-") }) return
            ordered.take(overflow).forEach { AtomicFile(it).delete() }
        }
        val file = AtomicFile(File(dir, "${if (type == "crash") "crash" else "event"}-$id.json"))
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (error: Throwable) {
            file.failWrite(output)
            throw error
        }
    }

    private fun files(dir: File): List<File> =
        dir.listFiles { _, name -> name.endsWith(".json") }?.sortedBy { it.lastModified() }.orEmpty()

    fun flush(context: Context) {
        val url = endpoint ?: return
        val now = SystemClock.elapsedRealtime()
        if (!configured || now < nextAttempt || !sending.compareAndSet(false, true)) return
        val app = context.applicationContext
        AppThreads.onIo(onRejected = { sending.set(false) }) {
            try {
                for (file in files(directory(app)).take(MAX_FILES)) {
                    val stored = AtomicFile(file)
                    val bytes = synchronized(this) { runCatching { stored.readFully() }.getOrNull() } ?: continue
                    val status = upload(app, url, bytes)
                    if (status in 200..299 || status == 400 || status == 401 || status == 403 || status == 413) stored.delete()
                    else { nextAttempt = SystemClock.elapsedRealtime() + RETRY_MS; break }
                }
            } catch (_: Exception) {
                nextAttempt = SystemClock.elapsedRealtime() + RETRY_MS
            } finally {
                sending.set(false)
            }
        }
    }

    private fun upload(context: Context, url: URL, bytes: ByteArray): Int {
        val connection = url.openConnection() as HttpsURLConnection
        try {
            LegacyTls.install(context)
            LegacyTls.configure(connection)
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("X-One-Token", BuildConfig.DIAGNOSTICS_TOKEN)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            return connection.responseCode
        } finally {
            connection.disconnect()
        }
    }
}
