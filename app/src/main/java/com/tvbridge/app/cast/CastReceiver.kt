package com.tvbridge.app.cast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import com.tvbridge.app.Hub
import com.tvbridge.app.MainActivity
import com.tvbridge.app.NativeUi
import com.tvbridge.app.AppThreads
import com.tvbridge.app.R
import com.tvbridge.app.cast.airplay.AirPlayReceiver
import com.tvbridge.app.cast.ssdp.DeviceUuid
import com.tvbridge.app.cast.ssdp.LanEndpointPolicy
import com.tvbridge.app.cast.ssdp.SsdpAgent
import com.tvbridge.app.cast.ssdp.SsdpIdentity
import com.tvbridge.app.cast.upnp.ControlServer
import com.tvbridge.app.cast.upnp.LastChangeEvent
import com.tvbridge.app.cast.upnp.RendererDescription
import com.tvbridge.app.cast.upnp.SoapRouter
import com.tvbridge.app.cast.upnp.SubscriptionRegistry
import com.tvbridge.app.cast.upnp.UpnpTime
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

object CastReceiver {
    const val PREFERRED_PORT = 49152
    private const val WATCH_PERIOD_SEC = 30L
    private const val ENDED_NOTICE_MS = 2000L
    private const val SURFACE_TIMEOUT_MS = 20_000L
    private const val CAST_NOTIFICATION = 2
    internal data class SurfaceRequest(
        val session: CastSession,
        val generation: Long,
        val uri: String,
        val title: String?,
        val expiresAt: Long,
        val prepare: () -> Unit,
    )
    @Volatile private var friendlyName: String = CastPrefs.DEFAULT_NAME
    @Volatile private var server: ControlServer? = null
    @Volatile private var agent: SsdpAgent? = null
    @Volatile private var events: SubscriptionRegistry? = null
    @Volatile private var session: CastSession? = null
    @Volatile private var port: CastPlayerPort? = null
    @Volatile private var appContext: Context? = null
    private val surfaceTimeout = Runnable {
        val request = pendingSurface ?: return@Runnable
        pendingSurface = null
        cancelNotification()
        if (session === request.session && request.session.mediaGeneration() == request.generation) request.session.stop()
    }
    private var pendingSurface: SurfaceRequest? = null
        set(value) {
            mainHandler.removeCallbacks(surfaceTimeout)
            field = value
        }
    private val mainHandler = Handler(Looper.getMainLooper())

    fun playerPort(): CastPlayerPort? = port
    fun castSession(): CastSession? = session
    fun stopSession() { session?.stop() }
    internal fun isCurrent(request: SurfaceRequest): Boolean =
        session === request.session && request.session.mediaGeneration() == request.generation &&
            SystemClock.elapsedRealtime() < request.expiresAt

    internal fun presentPending(activity: MainActivity): Boolean {
        val request = pendingSurface ?: return false
        if (!isCurrent(request) || !activity.showCast(request)) return false
        pendingSurface = null
        cancelNotification()
        request.prepare()
        return true
    }
    @Volatile private var lastLanIp: String? = null
    @Volatile private var boundPort: Int = 0
    private var lock: WifiManager.MulticastLock? = null
    private var watcher: ScheduledExecutorService? = null
    private var audio: AudioManager? = null
    private var lastLegacyMuted: Boolean? = null
    private var mutedAtLevel: Int? = null

    @Synchronized fun start(context: Context) {
        val app = context.applicationContext
        if (!CastPrefs.enabled(app)) return
        friendlyName = CastPrefs.friendlyName(app)
        AirPlayReceiver.start(app, friendlyName)
        if (server != null) return
        appContext = app
        audio = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val registry = SubscriptionRegistry()
        events = registry
        val playerPort = CastPlayerPort(app)
        val castSession = CastSession(playerPort, arbiter = CastArbitration.arbiter)
        playerPort.session = castSession
        playerPort.onSurfaceRequested = { uri, title, generation, prepare ->
            surfaceCast(SurfaceRequest(castSession, generation, uri, title, SystemClock.elapsedRealtime() + SURFACE_TIMEOUT_MS, prepare))
        }
        playerPort.onPlaybackError = { message ->
            mainHandler.post {
                val target = Hub.activity ?: appContext
                if (target != null) NativeUi.notice(target, message)
            }
        }
        session = castSession
        port = playerPort
        syncDeviceVolume(castSession)
        castSession.setVolumeSink { applyDeviceVolume(it) }
        castSession.setMuteSink { applyDeviceMute(it) }
        castSession.addListener { registry.publish("avt", eventBody("avt")) }
        castSession.addAudioListener { _, _ -> registry.publish("rcs", eventBody("rcs")) }
        castSession.setSpeedSink { registry.publish("avt", eventBody("avt")) }
        castSession.addListener { state ->
            if (state == TransportState.STOPPED || state == TransportState.NO_MEDIA_PRESENT) {
                val generation = castSession.mediaGeneration()
                val delay = if (castSession.endedNaturally) ENDED_NOTICE_MS else 0L
                mainHandler.postDelayed({
                    if (session !== castSession || castSession.mediaGeneration() != generation || castSession.state != state) return@postDelayed
                    pendingSurface = null
                    cancelNotification()
                    Hub.activity?.closeCast()
                }, delay)
            }
        }
        val router = SoapRouter(castSession) { syncDeviceVolume(castSession) }
        val uuid = DeviceUuid.derive(androidId(app)) ?: "uuid:${UUID.randomUUID()}"
        val http = runCatching {
            ControlServer.startWithFallback(
                PREFERRED_PORT,
                descriptionProvider = { rendererDescription(uuid) },
                router = router,
                events = registry,
                eventBody = { eventBody(it) },
                serverToken = serverToken(),
            )
        }.getOrNull() ?: run { stopDlna(); return }
        server = http
        boundPort = http.boundPort
        val identity = SsdpIdentity(uuid, "", serverToken())
        val ssdp = SsdpAgent(identity, locationProvider = { LanEndpointPolicy.locationUrl(Net.lanIpv4(), boundPort) })
        ssdp.onHandoff = castSession::acceptHandoff
        castSession.addListener { state ->
            if (state == TransportState.PLAYING) castSession.claimHandoff()?.let(ssdp::announceHandoff)
        }
        acquireLock(app)
        agent = ssdp
        ssdp.start()
        lastLanIp = Net.lanIpv4()
        watcher = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "cast-lan-watch").apply { isDaemon = true }
        }.also {
            it.scheduleWithFixedDelay({ pollLanIp() }, WATCH_PERIOD_SEC, WATCH_PERIOD_SEC, TimeUnit.SECONDS)
        }
    }

    @Synchronized fun stop() {
        AirPlayReceiver.stop()
        stopDlna()
    }

    private fun stopDlna() {
        session?.takeIf { it.state != TransportState.STOPPED }?.stop()
        watcher?.shutdownNow()
        watcher = null
        agent?.stop()
        agent = null
        server?.stop()
        server = null
        events?.shutdown()
        events = null
        port?.release()
        port = null
        session = null
        boundPort = 0
        lastLanIp = null
        cancelNotification()
        mainHandler.post {
            if (session == null) {
                pendingSurface = null
                Hub.activity?.closeCast()
            }
        }
        appContext = null
        runCatching { lock?.release() }
        lock = null
        audio = null
        lastLegacyMuted = null
        mutedAtLevel = null
    }

    private fun surfaceCast(request: SurfaceRequest) {
        if (!isCurrent(request)) return
        if (CastArbitration.arbiter.ownerKind() == CastKind.AIRPLAY) {
            request.session.stop()
            return
        }
        pendingSurface = request
        val activity = Hub.activity
        if (activity != null && presentPending(activity)) return
        val ctx = appContext ?: return
        requestCastScreen(ctx, CAST_NOTIFICATION, "收到投屏请求")
        mainHandler.postDelayed(surfaceTimeout, SURFACE_TIMEOUT_MS)
    }

    internal fun requestCastScreen(context: Context, notificationId: Int, title: String) {
        val open = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (CastAlerts.mayStart(context) && runCatching { context.startActivity(open) }.isSuccess) return
        if (!CastAlerts.canNotify(context)) return
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(NotificationChannel(CastAlerts.CHANNEL, "投屏请求", NotificationManager.IMPORTANCE_DEFAULT))
                Notification.Builder(context, CastAlerts.CHANNEL)
            } else Notification.Builder(context)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
            val intent = PendingIntent.getActivity(context, notificationId, open, flags)
            manager.notify(notificationId, builder.setSmallIcon(R.drawable.notification_icon)
                .setContentTitle(title).setContentText("打开 One 播放").setContentIntent(intent).setAutoCancel(true).build())
        }
    }

    private fun cancelNotification() {
        appContext?.let { cancelCastNotification(it, CAST_NOTIFICATION) }
    }

    internal fun cancelCastNotification(context: Context, id: Int) {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(id)
    }

    fun reannounce() {
        agent?.reannounce()
    }

    fun rebind() {
        agent?.rebindToActiveNetwork()
    }

    fun boundPort(): Int = boundPort

    fun isEnabled(context: Context): Boolean = CastPrefs.enabled(context)

    fun friendlyName(context: Context): String = CastPrefs.friendlyName(context)

    fun status(context: Context): String = when {
        !isEnabled(context) -> "已关闭"
        server == null -> "接收未启动"
        lastLanIp == null -> "未连接局域网"
        agent?.bindFailed == true -> "发现端口被占用"
        CastAlerts.delivery(context) == CastAlerts.Delivery.FOREGROUND -> "仅前台可用"
        else -> friendlyName(context)
    }

    fun setEnabled(context: Context, enabled: Boolean, onApplied: () -> Unit) {
        CastPrefs.setEnabled(context, enabled)
        val app = context.applicationContext
        AppThreads.onBoot {
            try {
                if (CastPrefs.enabled(app)) start(app) else stopReceiver()
            } finally {
                mainHandler.post(onApplied)
            }
        }
    }

    fun setFriendlyName(context: Context, name: String) {
        CastPrefs.setFriendlyName(context, name)
        friendlyName = CastPrefs.friendlyName(context)
        AirPlayReceiver.start(context, friendlyName)
        AppThreads.onBoot { reannounce() }
    }

    @Synchronized private fun stopReceiver() {
        session?.stop()
        stop()
    }

    private fun eventBody(service: String): String {
        val s = session ?: return ""
        return when (service) {
            "rcs" -> LastChangeEvent.renderingControl(s.volume, s.muted)
            else -> LastChangeEvent.avTransport(
                transportState = s.state.name,
                currentUri = s.currentUri,
                currentTrackDuration = UpnpTime.renderMsToHms(s.durationMs()),
                isLive = s.isLive(),
                playbackSpeed = PlaybackSpeedPolicy.formatUpnpSpeed(s.playbackSpeed),
            )
        }
    }

    private fun rendererDescription(uuid: String): RendererDescription =
        RendererDescription(
            friendlyName = friendlyName,
            uuid = uuid,
            manufacturer = "OneTV",
            modelName = friendlyName,
            baseUrl = Net.lanIpv4()?.let { "http://$it:$boundPort" }.orEmpty(),
        )

    private fun syncDeviceVolume(castSession: CastSession) {
        val audio = audio ?: return
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (VolumeMath.mapPercentToSteps(castSession.volume, max) != cur) {
            castSession.updateDeviceVolume((cur * 100 + max / 2) / max)
        }
        val muted = if (Build.VERSION.SDK_INT >= 23) audio.isStreamMute(AudioManager.STREAM_MUSIC) else lastLegacyMuted == true && (mutedAtLevel == null || cur == 0)
        if (castSession.muted != muted) castSession.updateDeviceMute(muted)
    }

    private fun applyDeviceVolume(percent: Int) {
        val audio = audio ?: return
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, VolumeMath.mapPercentToSteps(percent, max), 0)
    }

    private fun applyDeviceMute(muted: Boolean) {
        val audio = audio ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
            } else if (!muted && mutedAtLevel != null) {
                val saved = mutedAtLevel
                mutedAtLevel = null
                lastLegacyMuted = false
                if (saved != null && audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0)
                }
            } else {
                if (lastLegacyMuted == muted) return
                try {
                    @Suppress("DEPRECATION")
                    audio.setStreamMute(AudioManager.STREAM_MUSIC, muted)
                    lastLegacyMuted = muted
                } catch (e: SecurityException) {
                    if (muted) {
                        val level = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                        if (level > 0) {
                            audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                            mutedAtLevel = level
                        }
                    }
                    lastLegacyMuted = muted
                }
            }
        }
    }

    private fun pollLanIp() {
        val current = Net.lanIpv4()
        if (current == lastLanIp) return
        lastLanIp = current
        agent?.rebindToActiveNetwork()
    }

    private fun acquireLock(app: Context) {
        try {
            val wifi = app.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            lock = wifi?.createMulticastLock("One:ssdp")?.also {
                it.setReferenceCounted(false)
                it.acquire()
            }
        } catch (_: RuntimeException) {
        }
    }

    private fun androidId(app: Context): String? =
        runCatching { Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID) }.getOrNull()

    private fun serverToken(): String =
        "Android/${Build.VERSION.RELEASE} UPnP/1.0 OneTV/1.0"
}
