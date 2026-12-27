package com.tvbridge.app

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

@androidx.annotation.OptIn(UnstableApi::class)
internal class BrowserVideoController(
    private val activity: Activity,
    private val dropdown: BrowserDropdown,
    private val root: FrameLayout,
    private val sniffer: BrowserVideoSniffer,
    private val host: Host
) {

    interface Host {
        val page: WebView?
        val webView: WebView
        val toolbar: View
        val cursor: View
        fun isHomepageVisible(): Boolean
        fun isDesktopMode(): Boolean
        fun isToolsCollapsed(): Boolean
        fun isDestroyed(): Boolean
        fun isActive(): Boolean
        fun showTools(show: Boolean)
        fun onVideoAvailabilityChanged(sniffedCount: Int)
        fun showPageTools(anchor: View)
        fun selectPageVideo()
    }

    var customView: View? = null
        private set
    var videoBarView: LinearLayout? = null
        private set
    @Volatile var playbackState: String = "{}"
        private set

    enum class Mode { NONE, CUSTOM, PAGE, WEB }

    val mode: Mode
        get() = when {
            pagePlayer != null -> Mode.PAGE
            customView != null -> Mode.CUSTOM
            webVideoActive -> Mode.WEB
            else -> Mode.NONE
        }

    val isVideoActive: Boolean
        get() = mode != Mode.NONE

    val isBusyOrActive: Boolean
        get() = isVideoActive || playbackPhase == "searching" || playbackPhase == "loading"

    val isVideoControllable: Boolean
        get() = isVideoActive || webVideoControllable

    private val prefs = activity.getSharedPreferences("browser-video-prefs", Activity.MODE_PRIVATE)
    private var manualSoftwareDecode: Boolean = prefs.getBoolean("software_decode", false)
    private var aspectMode: Int = prefs.getInt("aspect_mode", 0).coerceIn(0, 2)

    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private var pagePlayer: ExoPlayer? = null
    private var nativeSurface: NativeVideoView? = null
    private var webPausedForNative = false
    private var externalUserAgent: String? = null
    private var externalReferer: String? = null
    private var onExternalExit: ((Boolean) -> Unit)? = null
    private var externalRendered = false
    private var speedRow: com.tvbridge.browserui.UnifiedList? = null
    val speedRowView:View? get()=speedRow
    private var speedButton: Button? = null
    private var loopButton: Button? = null
    private var playlistButton: Button? = null
    private var barPlay: Button? = null
    private var barExit: Button? = null
    private var lastBarFocus: View? = null
    private var barSeek: SeekBar? = null
    private var barTime: TextView? = null
    private var barSeeking = false
    private var barPolling = false
    private var webVideoActive = false
    private var webVideoControllable = false
    private var webExpanded = false
    private var seekEditing = false
    private var pageGestureAt = -10_000L
    private var webVideoPositionMs = 0L
    private var webVideoDurationMs = 0L
    private var webVideoError = 0
    private var videoSpeed = 1.0f
    private val videoSpeeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    private var loopVideo = false
    private var videoGeneration = 0L
    private var videoDeadline: Runnable? = null
    private var webPollPending = false
    private var playbackPhase = "idle"
    private var sessionSources = emptyList<String>()
    private var sourceIndex = 0

    private var subtitleView: TextView? = null
    private var subtitleCues: List<SubtitleCues.Cue> = emptyList()
    private var subtitleUrl: String? = null
    private var subtitleSources: List<String> = emptyList()
    private var subtitleOffsetMs: Long = 0L
    private var subtitleEnabled: Boolean = false
    private var subtitleTicking: Boolean = false
    private val subtitleTick = Runnable { tickSubtitles() }

    private var resumeNativeOnForeground = false
    private var resumeWebOnForeground = false
    private data class ParkedNative(val urls:List<String>,val index:Int,val position:Long,val play:Boolean)
    private var parkedNative:ParkedNative?=null

    private val barHide: Runnable = Runnable { if (dropdown.isShowing()) root.postDelayed(barHide, 1000L) else hideVideoBar() }
    private val barPoll = Runnable { pollVideoBar() }

    fun notePageGesture() {
        pageGestureAt = SystemClock.uptimeMillis()
    }

    fun onNavigationStarted() {
        exitVideo()
        host.onVideoAvailabilityChanged(0)
    }

    fun onSpaUrlChanged() {
        exitVideo()
        host.onVideoAvailabilityChanged(0)
    }

    fun onSniffedMedia(total: Int) {
        if (!host.isDestroyed() && !host.isHomepageVisible()) host.onVideoAvailabilityChanged(total)
    }

    fun onActivityPause() {
        webPollPending = false
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideVideoBar()
        stopBarPoll()
        stopSubtitleTick()
        pagePlayer?.let { player ->
            resumeNativeOnForeground = player.playWhenReady
            player.pause()
            return
        }
        if (webVideoActive || webVideoControllable) {
            resumeWebOnForeground = playbackPhase == "playing"
            host.page?.evaluateJavascript(jsVideo("v.pause();return true;"), null)
        } else if (playbackPhase == "searching" || playbackPhase == "loading") {
            exitVideoBar()
        }
    }

    fun onActivityResume() {
        webPollPending = false
        parkedNative?.let{state->
            parkedNative=null
            if(!host.isHomepageVisible())playNativeCandidates(state.urls,videoGeneration,state.index,state.position,state.play,videoSpeed)
            return
        }
        pagePlayer?.let { player ->
            if (resumeNativeOnForeground) player.play()
            resumeNativeOnForeground = false
            startSubtitleTick()
            startBarPoll()
            refreshVideoBar()
            return
        }
        if (webVideoActive || webVideoControllable) {
            if (resumeWebOnForeground) {
                host.webView.evaluateJavascript(jsVideo("var p=v.play();if(p&&p.catch)p.catch(function(){});return true;"), null)
            }
            resumeWebOnForeground = false
            startBarPoll()
            refreshVideoBar()
        }
    }

    fun onActivityStop(){
        val player=pagePlayer?:return
        if (onExternalExit != null && activity.isFinishing) {
            exitVideo()
            return
        }
        val saved=ParkedNative(sessionSources,sourceIndex,if(player.isCurrentMediaItemSeekable)player.currentPosition.coerceAtLeast(0) else 0L,resumeNativeOnForeground)
        exitVideo(keepSubtitles = true)
        host.page?.onPause()
        parkedNative=saved
    }

    fun onShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (customView != null) {
            callback.onCustomViewHidden()
            return
        }
        val withinGesture = SystemClock.uptimeMillis() - pageGestureAt <= CUSTOM_VIEW_GESTURE_WINDOW_MS
        if (!withinGesture && !webVideoActive && playbackPhase != "searching") {
            callback.onCustomViewHidden()
            return
        }
        webVideoActive = true
        webVideoControllable = true
        host.showTools(false)
        customView = view
        customCallback = callback
        host.toolbar.visibility = View.GONE
        host.webView.visibility = View.GONE
        host.cursor.visibility = View.GONE
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        view.requestFocus()
        host.cursor.visibility = if (GlobalPointer.enabled) View.GONE else View.VISIBLE
        host.cursor.bringToFront()
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showVideoBar()
    }

    fun onHideCustomView() {
        exitWebFullscreen()
    }

    private fun exitWebFullscreen(): Boolean {
        if (pagePlayer != null) return false
        if (customView == null && !webExpanded) return false
        if (webExpanded) host.page?.evaluateJavascript(RESTORE_VIDEO_JS, null)
        webExpanded = false
        webVideoActive = false
        webVideoControllable = false
        val callback = customCallback
        customCallback = null
        customView?.let { root.removeView(it) }
        customView = null
        callback?.onCustomViewHidden()
        host.page?.visibility = View.VISIBLE
        host.cursor.visibility = if (GlobalPointer.enabled) View.GONE else View.VISIBLE
        host.toolbar.visibility = if (host.isToolsCollapsed()) View.GONE else View.VISIBLE
        hideVideoBar()
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        publishPlayback("idle")
        host.page?.requestFocus()
        return true
    }

    val isNativePlaying: Boolean get() = pagePlayer != null

    fun playDetectedVideo(done: (Boolean) -> Unit) {
        if (playbackPhase == "searching" || playbackPhase == "loading") {
            NativeUi.notice(activity, "正在检测视频")
            done(true)
            return
        }
        pagePlayer?.let { player ->
            if (player.playWhenReady) player.pause() else player.play()
            showVideoBar()
            done(true)
            return
        }
        if (customView != null || webVideoActive) {
            host.webView.evaluateJavascript(jsVideo("if(v.paused){v.play();}else{v.pause();}return true;"), null)
            showVideoBar()
            done(true)
            return
        }
        if (host.isHomepageVisible()) {
            done(false)
            return
        }
        publishPlayback("searching")
        fallbackWebVideo { found ->
            if (!found) {
                publishPlayback("failed")
                NativeUi.notice(activity, "当前网页暂无可播放视频")
            }
            done(found)
        }
    }

    fun switchToNativePlayback(auto: Boolean = false) {
        if (pagePlayer != null) {
            NativeUi.notice(activity, "已是原生播放")
            return
        }
        if (host.isHomepageVisible()) {
            NativeUi.notice(activity, "请先打开网页")
            return
        }
        val page = host.webView
        val address = page.url
        if (auto && sniffer.sitePolicy(address) == BrowserVideoSniffer.SitePolicy.WEB_ONLY) {
            fallbackWebVideo { if (!it) publishPlayback("idle") }
            return
        }
        val generation = ++videoGeneration
        val seekToMs = webVideoPositionMs
        publishPlayback("searching")
        page.evaluateJavascript(BrowserVideoSniffer.DOM_DETECT_JS) { result ->
            if (host.isDestroyed() || !host.isActive() || host.isHomepageVisible() || page !== host.webView ||
                page.url != address || videoGeneration != generation
            ) return@evaluateJavascript
            val payload = parseDomPayload(result)
            val domActiveUrl = payload?.optString("activeUrl")?.takeIf { it.isNotBlank() }
            val domFallbackUrl = payload?.optString("fallbackUrl")?.takeIf { it.isNotBlank() }
            val jsUrls = payload?.optJSONArray("jsUrls")?.let { arr ->
                (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
            } ?: emptyList()
            val playable = sniffer.mergeCandidates(domActiveUrl, domFallbackUrl, jsUrls, SystemClock.uptimeMillis())
            if (playable.isEmpty()) {
                if (auto) {
                    fallbackWebVideo { if (!it) publishPlayback("idle") }
                } else {
                    publishPlayback(if (webVideoControllable) "playing" else "idle")
                    NativeUi.notice(activity, "原生播放暂无可用视频源，已保留网页播放")
                }
                return@evaluateJavascript
            }
            if (webExpanded) page.evaluateJavascript(RESTORE_VIDEO_JS, null)
            webExpanded = false
            webVideoActive = false
            val position = payload?.optLong("positionMs", seekToMs) ?: seekToMs
            val speed = payload?.optDouble("rate")?.toFloat()?.takeIf { it in 0.25f..4f } ?: videoSpeed
            playNativeCandidates(playable, generation, seekToMs = position, speed = speed)
        }
    }

    fun switchToWebPlayback() {
        if (pagePlayer == null) {
            playDetectedVideo {}
            return
        }
        switchToWebPlayer()
    }

    fun playSelectedWebVideo() {
        exitVideo()
        fallbackWebVideo { if (!it) { publishPlayback("failed"); NativeUi.notice(activity, "无法控制该视频，请使用原网页播放器") } }
    }

    private fun parseDomPayload(result: String?): JSONObject? = runCatching {
        val raw = JSONTokener(result).nextValue()
        when (raw) {
            is String -> JSONObject(raw)
            is JSONObject -> raw
            else -> null
        }
    }.getOrNull()

    private fun playNativeCandidates(
        urls: List<String>,
        generation: Long,
        startAt: Int = 0,
        seekToMs: Long = 0L,
        autoPlay:Boolean=true,
        speed:Float=1f
    ) {
        videoSpeed = speed
        sessionSources = urls
        var surface: NativeVideoView? = null
        val attempts = PlaybackAttempts()
        var lastCode: Int? = null
        var failureStage = "prepare"
        val liveRetries = PlaybackRetryBudget(4)
        var resumeMs = seekToMs

        fun startAttempt(index: Int, resetAttempts: Boolean) {
            if (host.isDestroyed() || !host.isActive() || videoGeneration != generation) return
            clearVideoDeadline()
            val previous = pagePlayer
            if (previous != null && !previous.isCurrentMediaItemLive && previous.currentPosition > 0) resumeMs = previous.currentPosition
            pagePlayer = null
            surface?.player = null
            previous?.release()
            if (index >= urls.size) {
                val external = onExternalExit != null
                exitVideo()
                if (external) return
                fallbackWebVideo { ok ->
                    if (!ok) {
                        CrashReporter.signal(activity, CrashReporter.Signal.BROWSER_PLAYBACK_ERROR, lastCode,
                            "stage=$failureStage candidates=${urls.size} fallback=web_failed")
                        publishPlayback("failed")
                        NativeUi.notice(activity, "原生和网页播放均未成功")
                    }
                }
                return
            }
            if(!webPausedForNative){
                val page=host.page
                if(page==null){webPausedForNative=true;startAttempt(index,resetAttempts);return}
                videoDeadline=Runnable{
                    if(generation==videoGeneration){videoGeneration++;publishPlayback("failed");NativeUi.notice(activity,"网页未响应，请重试或使用原网页播放器")}
                }.also{root.postDelayed(it,4000)}
                page.evaluateJavascript("(function visit(d,n){if(!d||n>3)return;var m=d.querySelectorAll('video,audio');for(var i=0;i<m.length;i++)m[i].pause();var f=d.querySelectorAll('iframe');for(var j=0;j<Math.min(f.length,24);j++){try{visit(f[j].contentDocument,n+1)}catch(e){}}})(document,0);"){
                    if(!host.isDestroyed()&&host.isActive()&&!host.isHomepageVisible()&&generation==videoGeneration){
                        clearVideoDeadline()
                        page.onPause();webPausedForNative=true;startAttempt(index,resetAttempts)
                    }
                }
                return
            }
            val url = urls[index]
            if (resetAttempts) {
                attempts.reset(url, sniffer.mimeHint(url))
                liveRetries.reset()
            }
            sourceIndex = index
            publishPlayback("loading")
            try {
                val swTracks = if (manualSoftwareDecode && NativePlayback.softwareAvailable()) 3 else attempts.softwareTracks
                val player = NativePlayback.player(activity, softwareTracks = swTracks, live = url.contains(".m3u8", true))
                pagePlayer = player
                val view = surface ?: NativeVideoView(activity).apply {
                    setBackgroundColor(Color.BLACK)
                    setShutterBackgroundColor(Color.BLACK)
                    surface = this
                    nativeSurface = this
                    customView = this
                    applyAspectMode(this)
                    root.addView(this, FrameLayout.LayoutParams(-1, -1))
                    host.showTools(false)
                    host.page?.visibility = View.GONE
                    host.cursor.visibility = View.GONE
                    activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                view.player = player
                var rendered = false
                var firstFrameDeadline: Runnable? = null
                player.repeatMode = if (loopVideo) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                player.setPlaybackSpeed(videoSpeed)
                fun retryBeforeFirstFrame(): Boolean {
                    if (manualSoftwareDecode || player.videoFormat == null ||
                        !attempts.softwareFallback(NativePlayback.softwareAvailable(), 2)) return false
                    startAttempt(index, resetAttempts = false)
                    return true
                }
                player.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() {
                        if (pagePlayer !== player) return
                        markStarted()
                    }

                    private fun markStarted() {
                        rendered = true
                        externalRendered = true
                        clearVideoDeadline()
                        showVideoBar()
                    }

                    override fun onPlaybackStateChanged(state: Int) {
                        if (rendered && pagePlayer === player) refreshVideoBar()
                    }

                    private var playingSince = 0L
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (pagePlayer !== player) return
                        if (isPlaying) {
                            playingSince = SystemClock.elapsedRealtime()
                            val tracks = player.currentTracks
                            if (!rendered && !tracks.containsType(C.TRACK_TYPE_VIDEO) && tracks.isTypeSelected(C.TRACK_TYPE_AUDIO)) markStarted()
                        } else {
                            if (playingSince > 0 && SystemClock.elapsedRealtime() - playingSince >= 10_000) liveRetries.reset()
                            playingSince = 0L
                        }
                        if (rendered) refreshVideoBar()
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (pagePlayer !== player) return
                        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW &&
                            liveRetries.retry(SystemClock.elapsedRealtime(), playingSince)) {
                            playingSince = 0L
                            publishPlayback("loading")
                            clearVideoDeadline()
                            val retry = Runnable {
                                if (pagePlayer !== player || videoGeneration != generation || host.isDestroyed()) return@Runnable
                                videoDeadline = if (rendered) null else firstFrameDeadline
                                videoDeadline?.let { root.postDelayed(it, NATIVE_FIRST_FRAME_TIMEOUT_MS) }
                                player.seekToDefaultPosition()
                                player.prepare()
                            }
                            videoDeadline = retry
                            root.postDelayed(retry, 300L shl (liveRetries.used - 1))
                            return
                        }
                        lastCode = error.errorCode
                        failureStage = if (rendered) "playback" else "first_frame"
                        if (!rendered && error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT && retryBeforeFirstFrame()) return
                        if (isDecoderError(error)) {
                            val mime = (error as? ExoPlaybackException)?.rendererFormat?.sampleMimeType.orEmpty()
                            val track = when {
                                mime.startsWith("audio/") -> 1
                                mime.startsWith("video/") -> 2
                                else -> 3
                            }
                            if (attempts.softwareFallback(NativePlayback.softwareAvailable(), track)) {
                                startAttempt(index, resetAttempts = false)
                                return
                            }
                        }
                        if (isParsingError(error) && attempts.nextFormat()) {
                            startAttempt(index, resetAttempts = false)
                            return
                        }
                        startAttempt(index + 1, resetAttempts = true)
                    }
                })
                firstFrameDeadline = Runnable {
                    if (pagePlayer === player && !rendered && !retryBeforeFirstFrame()) {
                        lastCode = PlaybackException.ERROR_CODE_TIMEOUT
                        failureStage = "first_frame"
                        startAttempt(index + 1, resetAttempts = true)
                    }
                }
                videoDeadline = firstFrameDeadline
                firstFrameDeadline?.let { root.postDelayed(it, NATIVE_FIRST_FRAME_TIMEOUT_MS) }

                val headers = sniffer.playbackHeaders(url, externalReferer ?: host.page?.url, includeCookies = onExternalExit == null)
                val ua = externalUserAgent?.takeIf { it.isNotBlank() } ?: host.page?.settings?.userAgentString ?: "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 Chrome/115.0.0.0 Mobile Safari/537.36"
                player.setMediaSource(
                    NativePlayback.browserSource(
                        activity,
                        url,
                        ua,
                        headers,
                        attempts,
                        sniffer.mimeHint(url)
                    )
                )
                loadSubtitles(url)
                if (resumeMs > 0L) player.seekTo(resumeMs)
                player.playWhenReady = autoPlay
                val startPlay = Runnable {
                    if (pagePlayer !== player || host.isDestroyed()) return@Runnable
                    player.prepare()
                    if (!autoPlay && host.isActive()) { clearVideoDeadline(); publishPlayback("paused"); showVideoBar() }
                }
                if (Build.VERSION.SDK_INT < 23) view.postDelayed(startPlay, 120L) else startPlay.run()
            } catch (_: RuntimeException) {
                startAttempt(index + 1, resetAttempts = true)
            }
        }
        startAttempt(startAt, resetAttempts = true)
    }

    private fun loadSubtitles(videoUrl: String) {
        val generation = videoGeneration
        if (subtitleUrl != null && subtitleCues.isNotEmpty() && subtitleSources == sessionSources) {
            if (subtitleEnabled) {
                ensureSubtitleView()
                layoutSubtitleView()
                startSubtitleTick()
                tickSubtitles()
            }
            return
        }
        val candidates = sniffer.subtitleUrls()
        if (candidates.isEmpty()) {
            clearSubtitles()
            return
        }
        stopSubtitleTick()
        subtitleCues = emptyList()
        subtitleUrl = null
        subtitleSources = emptyList()
        subtitleEnabled = false
        subtitleView?.visibility = View.GONE
        val page = host.page
        val headers = sniffer.playbackHeaders(videoUrl, externalReferer ?: page?.url, includeCookies = false)
        val userAgent = externalUserAgent ?: page?.settings?.userAgentString.orEmpty()
        AppThreads.onIo {
            val loaded = fetchSubtitle(candidates, headers, userAgent)
            root.post {
                if (generation != videoGeneration || pagePlayer == null) return@post
                if (loaded == null) {
                    clearSubtitles()
                    return@post
                }
                subtitleCues = loaded.first
                subtitleUrl = loaded.second
                subtitleSources = sessionSources
                subtitleOffsetMs = 0L
                subtitleEnabled = true
                ensureSubtitleView()
                layoutSubtitleView()
                startSubtitleTick()
                tickSubtitles()
                NativeUi.notice(activity, "字幕已加载，可在设置里开关与微调")
            }
        }
    }

    private fun fetchSubtitle(
        candidates: List<String>,
        headers: Map<String, String>,
        userAgent: String
    ): Pair<List<SubtitleCues.Cue>, String>? {
        for (candidate in candidates.take(MAX_SUBTITLE_ATTEMPTS)) {
            val text = runCatching { downloadText(candidate, headers, userAgent) }.getOrNull() ?: continue
            if (text.isEmpty()) continue
            val cues = SubtitleCues.parse(text)
            if (cues.isNotEmpty()) return cues to candidate
        }
        return null
    }

    private fun downloadText(url: String, headers: Map<String, String>, userAgent: String): String {
        val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        try {
            connection.connectTimeout = 8000
            connection.readTimeout = 10000
            connection.setRequestProperty("User-Agent", userAgent)
            headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            if (connection.responseCode != java.net.HttpURLConnection.HTTP_OK) return ""
            val stream = connection.inputStream
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_SUBTITLE_BYTES) return ""
                out.write(buffer, 0, read)
            }
            return out.toString("UTF-8").removePrefix("\uFEFF")
        } finally {
            connection.disconnect()
        }
    }

    private fun startSubtitleTick() {
        if (subtitleTicking) return
        subtitleTicking = true
        root.removeCallbacks(subtitleTick)
        root.post(subtitleTick)
    }

    private fun stopSubtitleTick() {
        subtitleTicking = false
        root.removeCallbacks(subtitleTick)
    }

    private var lastSubtitleText = ""
    private var lastSubtitleBarHeight = -1

    private fun tickSubtitles() {
        if (!subtitleTicking) return
        val player = pagePlayer
        if (player == null || !subtitleEnabled || subtitleCues.isEmpty()) {
            subtitleTicking = false
            lastSubtitleText = ""
            lastSubtitleBarHeight = -1
            subtitleView?.visibility = View.GONE
            return
        }
        val barHeight = videoBarView?.takeIf { it.visibility == View.VISIBLE }?.height ?: 0
        if (barHeight != lastSubtitleBarHeight) {
            lastSubtitleBarHeight = barHeight
            layoutSubtitleView()
        }
        val position = player.currentPosition.coerceAtLeast(0L) + subtitleOffsetMs
        val text = SubtitleCues.activeText(subtitleCues, position)
        val view = subtitleView
        if (view != null) {
            if (text.isEmpty()) {
                lastSubtitleText = ""
                if (view.visibility != View.GONE) view.visibility = View.GONE
            } else {
                if (text != lastSubtitleText) {
                    lastSubtitleText = text
                    view.text = text
                }
                if (view.visibility != View.VISIBLE) view.visibility = View.VISIBLE
            }
        }
        root.postDelayed(subtitleTick, SUBTITLE_TICK_MS)
    }

    private fun ensureSubtitleView() {
        val view = subtitleView ?: TextView(activity).apply {
            setTextColor(Color.WHITE)
            NativeUi.textSize(this, 34f)
            setShadowLayer(6f, 0f, 3f, Color.BLACK)
            gravity = Gravity.CENTER
            maxLines = 3
            isFocusable = false
            visibility = View.GONE
            setPadding(videoBarSize(32), videoBarSize(8), videoBarSize(32), videoBarSize(8))
        }.also {
            root.addView(it, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            subtitleView = it
        }
        view.bringToFront()
        layoutSubtitleView()
    }

    private fun layoutSubtitleView() {
        val view = subtitleView ?: return
        val params = view.layoutParams as? FrameLayout.LayoutParams ?: return
        val scale = NativeUi.scale(activity)
        val barHeight = videoBarView?.takeIf { it.visibility == View.VISIBLE }?.height ?: 0
        val margin = if (barHeight > 0) barHeight + (16 * scale).toInt() else (64 * scale).toInt()
        if (params.bottomMargin != margin) {
            params.bottomMargin = margin
            view.layoutParams = params
        }
    }

    private fun setSubtitleEnabled(enabled: Boolean) {
        if (subtitleCues.isEmpty()) return
        subtitleEnabled = enabled
        if (enabled) {
            ensureSubtitleView()
            layoutSubtitleView()
            startSubtitleTick()
            tickSubtitles()
            NativeUi.notice(activity, "字幕已开启")
        } else {
            stopSubtitleTick()
            subtitleView?.visibility = View.GONE
            NativeUi.notice(activity, "字幕已关闭")
        }
    }

    private fun adjustSubtitleOffset(deltaMs: Long) {
        if (!subtitleEnabled || subtitleCues.isEmpty()) return
        subtitleOffsetMs = (subtitleOffsetMs + deltaMs).coerceIn(-MAX_SUBTITLE_OFFSET_MS, MAX_SUBTITLE_OFFSET_MS)
        val label = if (deltaMs > 0) "快" else "慢"
        val seconds = String.format(java.util.Locale.US, "%+.1f", subtitleOffsetMs / 1000.0)
        NativeUi.notice(activity, "字幕已调$label 0.5 秒（当前 $seconds 秒）")
        tickSubtitles()
    }

    private fun clearSubtitles() {
        stopSubtitleTick()
        subtitleCues = emptyList()
        subtitleUrl = null
        subtitleSources = emptyList()
        subtitleEnabled = false
        subtitleView?.visibility = View.GONE
    }

    private fun applyAspectMode(view: NativeVideoView? = nativeSurface) {
        val target = view ?: return
        target.resizeMode = when (aspectMode) {
            1 -> NativeVideoView.RESIZE_MODE_FILL
            2 -> NativeVideoView.RESIZE_MODE_ZOOM
            else -> NativeVideoView.RESIZE_MODE_FIT
        }
    }

    private fun aspectLabel(): String = when (aspectMode) {
        1 -> "画面 铺满"
        2 -> "画面 裁切"
        else -> "画面 自适应"
    }

    private fun cycleAspectMode() {
        aspectMode = (aspectMode + 1) % 3
        prefs.edit().putInt("aspect_mode", aspectMode).apply()
        applyAspectMode()
        NativeUi.notice(activity, "已切换为${aspectLabel()}")
    }

    private fun toggleSoftwareDecode() {
        if (!NativePlayback.softwareAvailable()) return
        val player = pagePlayer ?: return
        val sources = sessionSources
        if (sources.isEmpty()) return
        val currentIndex = sourceIndex.coerceIn(0, sources.lastIndex)
        val resumePos = player.currentPosition.coerceAtLeast(0L)
        val playing = player.playWhenReady
        manualSoftwareDecode = !manualSoftwareDecode
        prefs.edit().putBoolean("software_decode", manualSoftwareDecode).apply()
        NativeUi.notice(activity, if (manualSoftwareDecode) "已切换软解播放" else "已切换硬解播放")
        exitVideo(keepSubtitles = true)
        playNativeCandidates(sources, videoGeneration, currentIndex, resumePos, playing, videoSpeed)
    }

    private fun switchToWebPlayer() {
        exitVideo()
        fallbackWebVideo { ok ->
            if (!ok) {
                publishPlayback("idle")
                NativeUi.notice(activity, "已切回网页，请点击页面播放")
            }
        }
    }

    private fun isDecoderError(error: PlaybackException): Boolean = when (error.errorCode) {
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> true
        else -> false
    }

    private fun isParsingError(error: PlaybackException): Boolean = when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED -> true
        else -> false
    }

    private fun fallbackWebVideo(done: (Boolean) -> Unit) {
        val generation = videoGeneration
        val page = host.page ?: run { done(false); return }
        val url = page.url
        if (webPausedForNative) {
            runCatching { page.onResume() }
            webPausedForNative = false
        }
        publishPlayback("loading")
        videoDeadline = Runnable {
            if (videoGeneration == generation && playbackPhase == "loading") {
                exitVideoBar()
                publishPlayback("failed")
            }
        }.also { root.postDelayed(it, 6000L) }
        page.evaluateJavascript(
            jsVideo("v.loop=$loopVideo;v.playbackRate=1;var p=v.play();if(p&&p.catch)p.catch(function(){});" + EXPAND_VIDEO_JS)
        ) { result ->
            if (host.isDestroyed() || !host.isActive() || host.isHomepageVisible() || page !== host.webView ||
                page.url != url || generation != videoGeneration
            ) {
                return@evaluateJavascript
            }
            if (result?.trim() != "true") {
                clearVideoDeadline()
                done(false)
                return@evaluateJavascript
            }
            videoSpeed = 1f
            showExpandedVideo()
            done(true)
        }
    }

    private fun showExpandedVideo() {
        webExpanded = true
        webVideoActive = true
        webVideoControllable = true
        host.toolbar.visibility = View.GONE
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showVideoBar()
    }

    fun playExternalStream(
        url: String,
        headers: Map<String, String>,
        userAgent: String? = null,
        referer: String? = null,
        onExit: ((Boolean) -> Unit)? = null
    ) {
        onExternalExit = null
        exitVideo()
        sniffer.clear()
        externalRendered = false
        externalUserAgent = userAgent
        externalReferer = referer
        onExternalExit = onExit
        val merged = HashMap(headers)
        if (!referer.isNullOrBlank() && merged.keys.none { it.equals("Referer", true) }) merged["Referer"] = referer
        sniffer.record(url, merged, sniffer.generation, SystemClock.uptimeMillis())
        host.page?.let { runCatching { it.onPause() } }
        webPausedForNative = true
        playNativeCandidates(listOf(url), ++videoGeneration)
    }

    fun playExternalStreams(urls: List<String>, headers: Map<String, String>, streamHeaders: JSONArray? = null, subtitles: List<String> = emptyList(), speed: Float = 1f, userAgent: String? = null, referer: String? = null, seekToMs: Long = 0L, onExit: ((Boolean) -> Unit)? = null) {
        val clean = urls.filter { it.startsWith("http://",true) || it.startsWith("https://",true) }.distinct().take(6)
        if (clean.isEmpty()) { onExit?.invoke(false); return }
        onExternalExit = null
        exitVideo()
        sniffer.clear()
        externalRendered = false
        externalUserAgent = userAgent
        externalReferer = referer
        onExternalExit = onExit
        val now = SystemClock.uptimeMillis()
        clean.forEach { url ->
            val item = streamHeaders?.optJSONObject(urls.indexOf(url))
            val request = if (item == null) headers else listOf("Referer", "Origin").mapNotNull { name ->
                item.optString(name).takeIf { it.isNotBlank() && '\r' !in it && '\n' !in it }?.let { name to it }
            }.toMap()
            sniffer.record(url, request + ("Sec-Fetch-Dest" to "video"), sniffer.generation, now)
        }
        subtitles.filter { it.startsWith("https://") || it.startsWith("http://") }.forEach {
            sniffer.record(it, emptyMap(), sniffer.generation, now)
        }
        host.page?.let { runCatching { it.onPause() } }
        webPausedForNative = true
        playNativeCandidates(clean, ++videoGeneration, seekToMs = seekToMs, speed = speed.takeIf { it in 0.25f..4f } ?: 1f)
    }

    fun exitVideo(keepSubtitles: Boolean = false) {
        val exitCallback = onExternalExit
        val didRender = externalRendered
        onExternalExit = null
        externalRendered = false
        externalUserAgent = null
        externalReferer = null
        val page=host.page
        parkedNative=null
        webVideoError=0
        videoGeneration++
        clearVideoDeadline()
        webPollPending = false
        resumeNativeOnForeground = false
        resumeWebOnForeground = false
        pageGestureAt = -10_000L
        if (webPausedForNative) {
            runCatching { page?.onResume() }
            webPausedForNative = false
        }
        if (webExpanded) page?.evaluateJavascript(RESTORE_VIDEO_JS, null)
        webExpanded = false
        webVideoActive = false
        webVideoControllable = false
        hideVideoBar()
        sessionSources = emptyList()
        sourceIndex = 0
        nativeSurface?.player = null
        pagePlayer?.let { runCatching { it.pause() }; runCatching { it.stop() }; it.release() }
        pagePlayer = null
        nativeSurface = null
        stopBarPoll()
        if (keepSubtitles) {
            stopSubtitleTick()
            subtitleView?.visibility = View.GONE
        } else {
            clearSubtitles()
            subtitleOffsetMs = 0L
        }
        customView?.let { root.removeView(it) }
        customView = null
        publishPlayback("idle")
        val callback = customCallback
        customCallback = null
        callback?.onCustomViewHidden()
        page?.visibility = View.VISIBLE
        host.cursor.visibility = if (GlobalPointer.enabled) View.GONE else View.VISIBLE
        host.toolbar.visibility = if (host.isToolsCollapsed()) View.GONE else View.VISIBLE
        page?.requestFocus()
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        exitCallback?.invoke(didRender)
    }

    fun exitVideoBar() {
        if (pagePlayer != null || playbackPhase == "searching") {
            exitVideo()
            return
        }
        if (exitWebFullscreen()) return
        exitVideo()
    }

    fun containsControls(x:Float,y:Float):Boolean = listOfNotNull(videoBarView,speedRow).any{
        val rect=android.graphics.Rect()
        it.visibility==View.VISIBLE&&it.getGlobalVisibleRect(rect)&&rect.contains(x.toInt(),y.toInt())
    }

    fun handleTouchDown(rawX: Float, rawY: Float) {
        if (!isVideoControllable) return
        val bar = videoBarView
        if (bar != null && bar.visibility == View.VISIBLE) {
            if (containsControls(rawX,rawY)) showVideoBar() else hideVideoBar()
        } else if (isVideoActive) showVideoBar()
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY || event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (isVideoControllable) toggleVideoPlay() else if (!host.isHomepageVisible()) host.selectPageVideo()
            }
            return true
        }
        if (speedRow != null && event.keyCode in intArrayOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) {
            return speedRow!!.handleKey(event)
        }
        if (isVideoControllable && event.keyCode in DPAD_KEYS) {
            if (videoBarView?.visibility != View.VISIBLE) {
                if (event.action == KeyEvent.ACTION_DOWN) showVideoBar()
                return true
            }
            root.removeCallbacks(barHide)
            if (speedRow == null) root.postDelayed(barHide, BAR_AUTO_HIDE_MS)
            return false
        }
        if (event.keyCode == KeyEvent.KEYCODE_MENU && isVideoControllable) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (videoBarView?.visibility == View.VISIBLE) hideVideoBar() else showVideoBar()
            }
            return true
        }
        return false
    }

    fun handleBackPressed(): Boolean {
        if (speedRow != null) {
            closeSpeedRow()
            showVideoBar()
            return true
        }
        if (seekEditing) {
            seekEditing = false
            barSeek?.isActivated = false
            showVideoBar()
            return true
        }
        if (isBusyOrActive) {
            exitVideoBar()
            return true
        }
        return false
    }

    fun handleRemoteCommand(command: String, value: String): Boolean? {
        return when (command) {
            "browserSelectSource" -> {
                if (onExternalExit != null) return false
                val sources = sessionSources
                val index = value.toIntOrNull()?.takeIf { it in sources.indices } ?: return false
                val player = pagePlayer
                val position = player?.takeUnless { it.isCurrentMediaItemLive }?.currentPosition ?: 0L
                val speed = videoSpeed
                val play = player?.playWhenReady ?: true
                exitVideo(keepSubtitles = true)
                playNativeCandidates(sources, videoGeneration, index, position, play, speed)
                true
            }
            "browserStop" -> {
                if (!isBusyOrActive) return false
                exitVideoBar()
                true
            }
            "browserSeek" -> {
                val ms = value.toLongOrNull()?.takeIf { it >= 0 } ?: return false
                if (pagePlayer?.isCurrentMediaItemSeekable != true && (!(webVideoActive || webVideoControllable) || webVideoDurationMs <= 0)) {
                    return false
                }
                seekVideoTo(ms)
                true
            }
            "browserRewind", "browserFastForward" -> {
                if (pagePlayer?.isCurrentMediaItemSeekable != true && (!(webVideoActive || webVideoControllable) || webVideoDurationMs <= 0)) {
                    return false
                }
                seekVideoBy(if (command == "browserRewind") -10_000L else 10_000L)
                true
            }
            "browserFullscreen" -> {
                if (customView != null || webExpanded || pagePlayer != null) {
                    exitVideoBar()
                    return true
                }
                if (host.isHomepageVisible()) return false
                val page = host.page ?: return false
                val generation = videoGeneration
                page.evaluateJavascript(jsVideo(EXPAND_VIDEO_JS)) { result ->
                    if (host.isDestroyed() || !host.isActive() || generation != videoGeneration) return@evaluateJavascript
                    if (result?.trim() == "true") showExpandedVideo()
                    else NativeUi.notice(activity, "当前网页没有可全屏的视频")
                }
                true
            }
            "browserSpeed" -> setVideoSpeed(value.toFloatOrNull() ?: return false)
            "browserLoop" -> {
                loopVideo = !loopVideo
                loopButton?.isSelected = loopVideo
                pagePlayer?.let {
                    it.repeatMode = if (loopVideo) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                }
                if (pagePlayer == null && !host.isHomepageVisible()) {
                    val loop = if (loopVideo) "true" else "false"
                    host.page?.evaluateJavascript(jsVideo("v.loop=$loop;return true;"), null)
                }
                NativeUi.notice(activity, if (loopVideo) "已开启单曲循环" else "已关闭单曲循环")
                true
            }
            else -> null
        }
    }

    private fun publishPlayback(phase: String, position: Long = 0, duration: Long = 0, seekable: Boolean = false) {
        if (host.isActive() && phase in setOf("playing", "loading", "searching")) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        playbackPhase = phase
        val labels = sessionSources.mapIndexed { idx, url -> sniffer.sourceLabel(url, idx) }
        playbackState = JSONObject()
            .put("phase", phase)
            .put("errorCode",webVideoError)
            .put("title", host.page?.title.orEmpty().take(120))
            .put("position", position)
            .put("duration", duration)
            .put("seekable", seekable)
            .put("speed", videoSpeed.toDouble())
            .put("loop", loopVideo)
            .put("desktop", host.isDesktopMode())
            .put("fullscreen", customView != null || webExpanded)
            .put("sourceIndex", sourceIndex)
            .put("sources", JSONArray(labels))
            .toString()
    }

    private fun clearVideoDeadline() {
        videoDeadline?.let(root::removeCallbacks)
        videoDeadline = null
    }

    private fun videoBarSize(value: Int) = (value * 2 * NativeUi.scale(activity)).toInt()

    private fun videoBarButton(label: String, run: () -> Unit): Button {
        return PlaybackChrome.button(activity, label) { run(); showVideoBar() }.apply {
            setOnKeyListener { view, key, event -> if (event.action == KeyEvent.ACTION_DOWN && (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT)) moveBarFocus(view, key == KeyEvent.KEYCODE_DPAD_LEFT) else false }
        }
    }

    private fun createVideoBar() {
        if (videoBarView != null) return
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = PlaybackChrome.panel(this)
            setPadding(videoBarSize(12), videoBarSize(10), videoBarSize(12), videoBarSize(10))
            visibility = View.GONE
            isFocusable = false
            isFocusableInTouchMode = false
        }
        val rewindButton = videoBarButton("快退") { seekVideoBy(-10_000) }.apply { contentDescription = "快退 10 秒" }
        val playButton = videoBarButton("播放") { toggleVideoPlay() }
        val forwardButton = videoBarButton("快进") { seekVideoBy(10_000) }.apply { contentDescription = "快进 10 秒" }
        val exitButton = videoBarButton("退出全屏") { exitVideoBar() }.also { barExit = it }
        val widest = listOf(rewindButton, playButton, forwardButton, exitButton).maxOf {
            it.paint.measureText(it.text.toString()).toInt() + 1 + it.paddingLeft + it.paddingRight
        }
        bar.addView(rewindButton, LinearLayout.LayoutParams(widest, videoBarSize(40)).apply { marginEnd = videoBarSize(8) })
        barPlay = playButton.also {
            bar.addView(it, LinearLayout.LayoutParams(widest, videoBarSize(40)).apply { marginEnd = videoBarSize(8) })
        }
        bar.addView(forwardButton, LinearLayout.LayoutParams(widest, videoBarSize(40)).apply { marginEnd = videoBarSize(8) })
        barSeek = PlaybackSeekBar(activity).apply {
            setPadding(videoBarSize(10), 0, videoBarSize(10), 0)
            max = 0
            progress = 0
            isFocusable = true
            isFocusableInTouchMode = true
            contentDescription = "播放进度，按确认调整"
            background = PlaybackChrome.buttonBackground(this, 24f, activateAsFocused = true)
            setOnFocusChangeListener { _, focused ->
                if (!focused) {
                    seekEditing = false
                    isActivated = false
                }
            }
            setOnKeyListener { _, key, event ->
                when (key) {
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                            seekEditing = !seekEditing
                            isActivated = seekEditing
                            if (seekEditing) NativeUi.notice(activity, "左右键调整进度，再按确认结束")
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            val left = key == KeyEvent.KEYCODE_DPAD_LEFT
                            if (seekEditing) seekVideoBy(if (left) -10_000 else 10_000)
                            else moveBarFocus(this, left)
                        }
                        true
                    }
                    else -> false
                }
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    seekBar.invalidate()
                    if (fromUser) updateBarTime(progress.toLong(), barDurationMs())
                }
                override fun onStartTrackingTouch(seekBar: SeekBar) {
                    barSeeking = true
                    showVideoBar()
                }
                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    barSeeking = false
                    seekVideoTo(seekBar.progress.toLong())
                    showVideoBar()
                }
            })
        }.also {
            bar.addView(it, LinearLayout.LayoutParams(0, videoBarSize(40), 1f).apply { marginEnd = videoBarSize(8) })
        }
        barTime = TextView(activity).apply {
            text = "0:00 / --:--"
            setTextColor(Color.WHITE)
            NativeUi.textSize(this, 30f)
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = false
            setSingleLine()
        }.also {
            bar.addView(it, LinearLayout.LayoutParams(-2, videoBarSize(40)).apply { marginEnd = videoBarSize(8) })
        }
        bar.addView(exitButton, LinearLayout.LayoutParams(widest, videoBarSize(40)))
        fun addOption(button: Button) {
            bar.addView(button, LinearLayout.LayoutParams(widest, videoBarSize(40)).apply { marginStart = videoBarSize(8) })
        }
        speedButton = videoBarButton("倍速") { toggleSpeedRow() }.also(::addOption)
        loopButton = videoBarButton("循环播放") { handleRemoteCommand("browserLoop", "") }.also(::addOption)
        val playlistBtn = videoBarButton("选集") { playlistButton?.let { host.showPageTools(it) } }
        playlistBtn.contentDescription = "频道／选集"
        playlistButton = playlistBtn
        addOption(playlistBtn)
        addOption(videoBarButton("设置") {
            val options=mutableListOf("切换软／硬解","画面比例：${aspectLabel()}","切回网页播放")
            if(sessionSources.size>1)options.add("下一条线路")
            if(subtitleCues.isNotEmpty()){
                options.add(if(subtitleEnabled)"字幕：关" else "字幕：开")
                if(subtitleEnabled){options.add("字幕快 0.5 秒");options.add("字幕慢 0.5 秒")}
            }
            NativeUi.show(android.app.AlertDialog.Builder(activity).setTitle("原生播放设置"),browserStyle=true,listItems=options,onListItem={i->
                when(options[i]){
                    "切换软／硬解"->toggleSoftwareDecode()
                    "切回网页播放"->switchToWebPlayer()
                    "下一条线路"->handleRemoteCommand("browserSelectSource",((sourceIndex+1)%sessionSources.size).toString())
                    "字幕：开"->setSubtitleEnabled(true)
                    "字幕：关"->setSubtitleEnabled(false)
                    "字幕快 0.5 秒"->adjustSubtitleOffset(SUBTITLE_STEP_MS)
                    "字幕慢 0.5 秒"->adjustSubtitleOffset(-SUBTITLE_STEP_MS)
                    else->if(options[i].startsWith("画面比例"))cycleAspectMode()
                }
            })
        }.apply { tag = "native-settings" })
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        videoBarView = bar
    }

    private fun moveBarFocus(from: View, left: Boolean): Boolean {
        val bar = from.parent as? LinearLayout ?: return false
        val items = (0 until bar.childCount).map { bar.getChildAt(it) }.filter { it.visibility == View.VISIBLE && it.isFocusable }
        if (items.isEmpty()) return false
        val index = items.indexOf(from)
        if (index < 0) return false
        val next = if (left) (index - 1 + items.size) % items.size else (index + 1) % items.size
        items[next].requestFocus()
        return true
    }

    fun showVideoBar() {
        if (!isVideoControllable) return
        createVideoBar()
        val bar = videoBarView ?: return
        val opening = bar.visibility != View.VISIBLE
        bar.bringToFront()
        speedRow?.bringToFront()
        speedButton?.text = speedLabel(videoSpeed)
        loopButton?.isSelected = loopVideo
        bar.findViewWithTag<View>("native-settings")?.visibility = if (pagePlayer!=null) View.VISIBLE else View.GONE
        barExit?.text = "退出全屏"
        bar.visibility = View.VISIBLE
        if (opening || bar.findFocus() == null) {
            val target = lastBarFocus?.takeIf { it.isAttachedToWindow && it.visibility == View.VISIBLE && it.isFocusable } ?: barPlay
            target?.post { target.requestFocusFromTouch() }
        }
        root.removeCallbacks(barHide)
        if (speedRow == null) root.postDelayed(barHide, BAR_AUTO_HIDE_MS)
        startBarPoll()
        refreshVideoBar()
        layoutSubtitleView()
    }

    fun hideVideoBar() {
        videoBarView?.findFocus()?.let { lastBarFocus = it }
        dropdown.dismiss()
        closeSpeedRow(false)
        seekEditing = false
        barSeek?.isActivated = false
        root.removeCallbacks(barHide)
        if (!isVideoControllable) stopBarPoll()
        videoBarView?.visibility = View.GONE
        layoutSubtitleView()
    }

    private fun startBarPoll() {
        if (barPolling) return
        barPolling = true
        root.removeCallbacks(barPoll)
        root.postDelayed(barPoll, 500L)
    }

    private fun stopBarPoll() {
        barPolling = false
        root.removeCallbacks(barPoll)
    }

    private fun pollVideoBar() {
        if (!barPolling) return
        if (!isVideoControllable) {
            barPolling = false
            return
        }
        refreshVideoBar()
        val delay = if (videoBarView?.visibility == View.VISIBLE) 500L else 2000L
        root.postDelayed(barPoll, delay)
    }

    private fun refreshVideoBar() {
        pagePlayer?.let { player ->
            val phase = when {
                player.playbackState == Player.STATE_ENDED -> "ended"
                player.playbackState == Player.STATE_BUFFERING -> "loading"
                player.isPlaying -> "playing"
                else -> "paused"
            }
            val duration = player.duration.coerceAtLeast(0)
            val position = player.currentPosition.coerceAtLeast(0)
            publishPlayback(phase, position, duration, player.isCurrentMediaItemSeekable)
            if (videoBarView?.visibility != View.VISIBLE) return
            barSeek?.isEnabled = player.isCurrentMediaItemSeekable
            barPlay?.text = if (player.isPlaying) "暂停" else "播放"
            updateBarProgress(position, duration)
            return
        }
        if (!(webVideoActive || webVideoControllable) || webPollPending) return
        val generation = videoGeneration
        webPollPending = true
        host.webView.evaluateJavascript(
            jsVideo("if(v.error&&!v.paused)v.pause();var d=v.duration;if(!isFinite(d))d=0;return (v.paused?'1':'0')+'|'+v.currentTime+'|'+d+'|'+v.readyState+'|'+(v.error?v.error.code:0)+'|'+(v.ended?'1':'0');")
        ) { result ->
            if (generation == videoGeneration) webPollPending = false
            if (host.isDestroyed() || !host.isActive() || generation != videoGeneration || !(webVideoActive || webVideoControllable)) {
                return@evaluateJavascript
            }
            val text = runCatching { JSONTokener(result).nextValue() as? String }.getOrNull()
            if (text == null) {
                if (!webVideoActive && customView == null && webVideoControllable) {
                    webVideoControllable = false
                    hideVideoBar()
                    publishPlayback("idle")
                }
                return@evaluateJavascript
            }
            val parts = text.split('|')
            if (parts.size != 6) return@evaluateJavascript
            val paused = parts[0] == "1"
            val current = parts[1].toDoubleOrNull() ?: return@evaluateJavascript
            val duration = parts[2].toDoubleOrNull() ?: return@evaluateJavascript
            val positionMs = (current * 1000).toLong().coerceAtLeast(0)
            val durationMs = (duration * 1000).toLong().coerceAtLeast(0)
            webVideoPositionMs = positionMs
            webVideoDurationMs = durationMs
            val ready = (parts[3].toIntOrNull() ?: 0) >= 2
            val error=parts[4].toIntOrNull()?:0
            if(error>0&&webVideoError!=error)NativeUi.notice(activity,"网页播放器出错（$error），可换视频或尝试原生播放")
            webVideoError=error
            if(error>0)host.webView.keepScreenOn=false
            if (error>0||parts[5]=="1"||(ready&&!paused)) clearVideoDeadline()
            val phase = when{error>0->"failed";parts[5]=="1"->"ended";paused->"paused";!ready->"loading";else->"playing"}
            publishPlayback(phase, positionMs, durationMs, durationMs > 0)
            barSeek?.isEnabled = durationMs > 0
            if (videoBarView?.visibility != View.VISIBLE) return@evaluateJavascript
            barPlay?.text = if (paused) "播放" else "暂停"
            updateBarProgress(positionMs, durationMs)
        }
    }

    private fun updateBarProgress(positionMs: Long, durationMs: Long) {
        val seek = barSeek ?: return
        if (durationMs > 0) {
            val max = durationMs.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
            if (seek.max != max) seek.max = max
            if (!barSeeking) seek.progress = positionMs.coerceIn(0, seek.max.toLong()).toInt()
        } else {
            if (seek.max != 0) seek.max = 0
            if (!barSeeking) seek.progress = 0
        }
        if (!barSeeking) updateBarTime(positionMs, durationMs)
    }

    private fun updateBarTime(positionMs: Long, durationMs: Long) {
        barTime?.text = if (durationMs > 0) {
            formatVideoTime(positionMs) + " / " + formatVideoTime(durationMs)
        } else {
            formatVideoTime(positionMs) + " / --:--"
        }
    }

    private fun formatVideoTime(ms: Long): String {
        val totalSeconds = (ms / 1000).toInt().coerceAtLeast(0)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            "$hours:${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}"
        } else {
            "$minutes:${seconds.toString().padStart(2, '0')}"
        }
    }

    private fun barDurationMs(): Long = pagePlayer?.duration?.coerceAtLeast(0) ?: webVideoDurationMs

    private fun seekVideoBy(offsetMs: Long) {
        pagePlayer?.let { player ->
            val position = (player.currentPosition + offsetMs).coerceAtLeast(0)
            player.seekTo(if (player.duration > 0) position.coerceAtMost(player.duration) else position)
            showVideoBar()
            return
        }
        if (host.isHomepageVisible()) return
        val offsetSec = offsetMs / 1000
        host.webView.evaluateJavascript(
            jsVideo("var d=v.duration;var t=v.currentTime+($offsetSec);if(isFinite(d)){t=Math.max(0,Math.min(d,t));}else{t=Math.max(0,t);}v.currentTime=t;return true;"),
            null
        )
        showVideoBar()
    }

    private fun seekVideoTo(positionMs: Long) {
        pagePlayer?.let { player ->
            player.seekTo(if (player.duration > 0) positionMs.coerceIn(0, player.duration) else positionMs.coerceAtLeast(0))
            showVideoBar()
            return
        }
        if (host.isHomepageVisible()) return
        val seconds = positionMs / 1000.0
        host.webView.evaluateJavascript(
            jsVideo("var d=v.duration;var t=($seconds);if(isFinite(d)){t=Math.max(0,Math.min(d,t));}else{t=Math.max(0,t);}v.currentTime=t;return true;"),
            null
        )
        showVideoBar()
    }

    private fun toggleVideoPlay() {
        pagePlayer?.let { player ->
            if (player.playWhenReady) {
                player.pause()
            } else {
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                player.play()
            }
            showVideoBar()
            return
        }
        if (customView != null || webVideoActive || webVideoControllable) {
            host.webView.evaluateJavascript(jsVideo("if(v.paused){v.play();}else{v.pause();}return true;"), null)
            showVideoBar()
            return
        }
        if (host.isHomepageVisible()) return
        playDetectedVideo {}
    }

    private fun speedLabel(rate: Float) = PlaybackChrome.speedLabel(rate)

    private fun toggleSpeedRow() {
        if (speedRow != null) {
            closeSpeedRow()
            return
        }
        val bar = videoBarView ?: return
        val row = PlaybackChrome.speedList(activity, videoSpeeds, videoSpeed) {
            closeSpeedRow()
            setVideoSpeed(it)
        }
        speedRow = row
        root.addView(row, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = bar.height + videoBarSize(4)
            marginEnd = (bar.width - (speedButton?.right ?: bar.width)).coerceAtLeast(videoBarSize(12))
        })
        row.post { row.focusInitial() }
    }

    fun closeSpeedRow(restoreFocus: Boolean = true) {
        val row = speedRow ?: return
        speedRow = null
        root.removeView(row)
        if (restoreFocus) speedButton?.requestFocusFromTouch()
    }

    private fun setVideoSpeed(rate: Float): Boolean {
        if (rate !in videoSpeeds || host.isHomepageVisible()) return false
        if (!isVideoControllable) return false
        videoSpeed = rate
        pagePlayer?.setPlaybackSpeed(rate)
        if (pagePlayer == null) {
            host.webView.evaluateJavascript(jsVideo("v.playbackRate=($rate);return true;"), null)
        }
        showVideoBar()
        return true
    }

    private fun jsVideo(body: String): String =
        "(function(){try{" + PICK_VIDEO_JS + body + "}catch(e){return null;}})()"

    companion object {
        private const val BAR_AUTO_HIDE_MS = 5000L
        private const val NATIVE_FIRST_FRAME_TIMEOUT_MS = 22_000L
        private const val CUSTOM_VIEW_GESTURE_WINDOW_MS = 2500L
        private const val SUBTITLE_TICK_MS = 150L
        private const val SUBTITLE_STEP_MS = 500L
        private const val MAX_SUBTITLE_OFFSET_MS = 30_000L
        private const val MAX_SUBTITLE_ATTEMPTS = 3
        private const val MAX_SUBTITLE_BYTES = 1_048_576
        private val DPAD_KEYS = setOf(19, 20, 21, 22, 23, 66)

        private const val PICK_VIDEO_JS =
            "var videos=[];function collect(doc,depth){if(!doc||depth>3)return;" +
                "var list=doc.querySelectorAll('video');for(var i=0;i<list.length;i++)videos.push(list[i]);" +
                "var frames=doc.querySelectorAll('iframe');for(var j=0;j<frames.length;j++){try{collect(frames[j].contentDocument,depth+1);}catch(e){}}}" +
                "var v=window.__oneExpandedVideo||window.__oneSelectedVideo;" +
                "if(v&&!v.ownerDocument.documentElement.contains(v)){v=null;delete window.__oneSelectedVideo;}var fe=document.fullscreenElement||document.webkitFullscreenElement;" +
                "if(!v&&fe&&fe.tagName==='VIDEO')v=fe;" +
                "if(!v){collect(document,0);for(var i=0;i<videos.length;i++){if(!videos[i].paused){v=videos[i];break;}}}" +
                "if(!v&&videos.length>0)v=videos[0];if(!v)return null;"

        private const val EXPAND_VIDEO_JS =
            "if(!window.__oneExpandedVideo){" +
                "var nodes=[v];var player=v.closest&&v.closest('.video-js');if(player)nodes.push(player);" +
                "var frame=v.ownerDocument.defaultView.frameElement;" +
                "while(frame){nodes.push(frame);frame=frame.ownerDocument.defaultView.frameElement;}" +
                "window.__oneExpandedStyles=nodes.map(function(n){return [n,n.getAttribute('style')];});" +
                "nodes.forEach(function(n){n.style.cssText+=';position:fixed!important;max-width:none!important;max-height:none!important;z-index:2147483647!important;background:#000!important;object-fit:contain!important;transform:none!important;margin:0!important;padding:0!important;box-sizing:border-box!important;';});" +
                "var windows=[];nodes.forEach(function(n){var w=n.ownerDocument.defaultView;if(windows.indexOf(w)<0)windows.push(w);});" +
                "var layout=function(){nodes.forEach(function(n){var w=n.ownerDocument.defaultView,q=w.visualViewport;" +
                "var p={left:(q?q.offsetLeft:0)+'px',top:(q?q.offsetTop:0)+'px',width:(q?q.width:w.innerWidth)+'px',height:(q?q.height:w.innerHeight)+'px',right:'auto',bottom:'auto'};" +
                "Object.keys(p).forEach(function(k){var old=n.style.getPropertyValue(k),same=old===p[k]||(/px$/.test(p[k])&&Math.abs(parseFloat(old)-parseFloat(p[k]))<0.02);if(!same||n.style.getPropertyPriority(k)!=='important')n.style.setProperty(k,p[k],'important');});});};" +
                "window.__oneExpandedWindows=windows;window.__oneExpandedLayout=layout;" +
                "if(window.MutationObserver){var observer=new MutationObserver(layout);nodes.forEach(function(n){observer.observe(n,{attributes:true,attributeFilter:['style']});});window.__oneExpandedObserver=observer;}" +
                "windows.forEach(function(w){w.addEventListener('resize',layout);if(w.visualViewport){w.visualViewport.addEventListener('resize',layout);w.visualViewport.addEventListener('scroll',layout);}});layout();" +
                "window.__oneExpandedVideo=v;}return true;"

        private const val RESTORE_VIDEO_JS =
            "(function(){if(window.__oneExpandedObserver)window.__oneExpandedObserver.disconnect();var layout=window.__oneExpandedLayout;(window.__oneExpandedWindows||[]).forEach(function(w){w.removeEventListener('resize',layout);if(w.visualViewport){w.visualViewport.removeEventListener('resize',layout);w.visualViewport.removeEventListener('scroll',layout);}});" +
                "(window.__oneExpandedStyles||[]).forEach(function(p){if(p[1]===null)p[0].removeAttribute('style');else p[0].setAttribute('style',p[1]);});" +
                "delete window.__oneExpandedObserver;delete window.__oneExpandedWindows;delete window.__oneExpandedLayout;delete window.__oneExpandedStyles;delete window.__oneExpandedVideo;})()"
    }
}
