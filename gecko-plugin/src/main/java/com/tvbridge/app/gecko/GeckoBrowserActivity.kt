package com.tvbridge.app.gecko

import android.app.Activity
import com.tvbridge.app.BrowserNavigation
import com.tvbridge.app.GeckoLaunch
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.ResultReceiver
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.tvbridge.browserui.PlaybackButtonStyle
import com.tvbridge.browserui.PlaybackSpeedList
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension

class GeckoBrowserActivity : Activity() {
    data class SniffedStream(
        val url: String,
        val referer: String,
        val origin: String,
        val ua: String
    )

    data class DomVideoState(
        val hasVideo: Boolean = false,
        val hasBlob: Boolean = false,
        val playingLarge: Boolean = false,
        val activeUrl: String = "",
        val paused: Boolean = true,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val rate: Float = 1f,
        val loop: Boolean = false
    )

    companion object {
        const val EXTRA_URL = GeckoLaunch.EXTRA_URL
        const val EXTRA_DESKTOP = GeckoLaunch.EXTRA_DESKTOP
        const val EXTRA_AUTO_TAKEOVER = GeckoLaunch.EXTRA_AUTO_TAKEOVER
        private const val EXTRA_HOST_PACKAGE = GeckoLaunch.EXTRA_HOST_PACKAGE
        private const val DEFAULT_HOST_PACKAGE = "com.tvbridge.app"
        private const val HOST_BROWSER_ACTIVITY = "com.tvbridge.app.BrowserActivity"
        private const val ACTION_PLAY_SNIFFED = "com.tvbridge.app.action.PLAY_SNIFFED_VIDEO"
        private const val EXTRA_STREAM_URL = "extra_stream_url"
        private const val EXTRA_REFERER = "extra_referer"
        private const val EXTRA_ORIGIN = "extra_origin"
        private const val EXTRA_UA = "extra_ua"
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_RETURN_URL = "extra_return_url"
        private const val EXTRA_RETURN_DESKTOP = "extra_return_desktop"
        private const val BAR_AUTO_HIDE_MS = 5000L
        private val WEB_ONLY_HOSTS = setOf("pan.quark.cn", "yangshipin.cn")

        @Volatile private var sharedRuntime: GeckoRuntime? = null
        @Volatile private var snifferInstalled = false
        @Volatile private var activeActivity: GeckoBrowserActivity? = null
        @Volatile private var snifferPort: WebExtension.Port? = null
        private var latestOwner = 0L
        private val shutdownHandler = Handler(Looper.getMainLooper())
        private val shutdown = Runnable {
            if (activeActivity != null) return@Runnable
            runCatching { sharedRuntime?.shutdown() }
            sharedRuntime = null
            snifferInstalled = false
            android.os.Process.killProcess(android.os.Process.myPid())
        }
        private val pageSequence = java.util.concurrent.atomic.AtomicInteger()
        @Volatile private var pendingWebCmd: JSONObject? = null

        private fun validProxy(host: String, port: Int) =
            host.isNotEmpty() && port in 1..65535 && host.none { it.isWhitespace() || it == '"' || it == '\\' || it == '#' } &&
                (host.all { it.isLetterOrDigit() || it in "._-" } || host.all { it.isLetterOrDigit() || it in ".:[]%_" })

        private fun proxyConfig(context: Context): String {
            fun pair(scheme: String): Pair<String, Int> =
                System.getProperty("$scheme.proxyHost")?.trim().orEmpty() to
                    (System.getProperty("$scheme.proxyPort")?.trim()?.toIntOrNull() ?: 0)
            var (host, port) = pair("https")
            if (!validProxy(host, port)) {
                val http = pair("http")
                host = http.first; port = http.second
            }
            if (!validProxy(host, port) && Build.VERSION.SDK_INT >= 23) {
                runCatching {
                    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                    val proxy = cm.getLinkProperties(cm.activeNetwork)?.httpProxy
                    if (proxy != null) { host = proxy.host.orEmpty(); port = proxy.port }
                }
            }
            if (!validProxy(host, port) && Build.VERSION.SDK_INT < 23) {
                runCatching {
                    val raw = android.provider.Settings.Global.getString(context.contentResolver, android.provider.Settings.Global.HTTP_PROXY)?.trim().orEmpty()
                    val colon = raw.lastIndexOf(':')
                    if (colon > 0) {
                        val h = raw.substring(0, colon).trim()
                        val p = raw.substring(colon + 1).trim().toIntOrNull() ?: 0
                        if (validProxy(h, p)) { host = h; port = p }
                    }
                }
                if (!validProxy(host, port)) {
                    runCatching {
                        @Suppress("DEPRECATION")
                        val h = android.net.Proxy.getDefaultHost()?.trim().orEmpty()
                        @Suppress("DEPRECATION")
                        val p = android.net.Proxy.getDefaultPort()
                        if (validProxy(h, p)) { host = h; port = p }
                    }
                }
            }
            if (!validProxy(host, port)) return "prefs:\n  network.proxy.type: 0\n"
            val safe = host.replace("\\", "\\\\").replace("\"", "\\\"")
            return "prefs:\n  network.proxy.type: 1\n  network.proxy.http: \"$safe\"\n  network.proxy.http_port: $port\n  network.proxy.ssl: \"$safe\"\n  network.proxy.ssl_port: $port\n  network.proxy.no_proxies_on: \"localhost, 127.0.0.1\"\n"
        }

        @Synchronized
        private fun runtime(context: Context): GeckoRuntime {
            val rt = sharedRuntime ?: run {
                val configText = proxyConfig(context)
                val config = listOf(context.filesDir, context.cacheDir).firstNotNullOfOrNull { dir ->
                    runCatching {
                        java.io.File(dir, "geckoview-config.yaml").apply { writeText(configText) }.absolutePath
                    }.getOrNull()
                }
                val settings = GeckoRuntimeSettings.Builder()
                    .configFilePath(config)
                    .javaScriptEnabled(true)
                    .forceUserScalableEnabled(true)
                    .consoleOutput(false)
                    .build()
                GeckoRuntime.create(context.applicationContext, settings).also { sharedRuntime = it }
            }
            if (!snifferInstalled) {
                snifferInstalled = true
                rt.webExtensionController
                    .ensureBuiltIn("resource://android/assets/sniffer/", "sniffer@tvbridge.app")
                    .accept({ ext ->
                        Handler(Looper.getMainLooper()).post {
                            if (sharedRuntime !== rt) return@post
                            if (ext == null) snifferInstalled = false else bindSniffer(ext)
                        }
                    }, { _ -> if (sharedRuntime === rt) snifferInstalled = false })
            }
            return rt
        }

        private fun bindSniffer(ext: WebExtension) {
            ext.setMessageDelegate(object : WebExtension.MessageDelegate {
                private fun handleSniffMessage(message: Any) {
                    val obj = message as? JSONObject ?: return
                    val activity = activeActivity ?: return
                    val epoch = obj.optInt("epoch", -1)
                    if (epoch != activity.pageEpoch || activity.navigating) return
                    when (obj.optString("type")) {
                        "fullscreenResult" -> {
                            activity.onFullscreenResult(obj.optInt("id", -1), obj.optBoolean("ok"))
                            return
                        }
                        "dom" -> {
                            val dom = DomVideoState(
                                hasVideo = obj.optBoolean("hasVideo", false),
                                hasBlob = obj.optBoolean("hasBlob", false),
                                playingLarge = obj.optBoolean("playingLarge", false),
                                activeUrl = obj.optString("activeUrl", "").trim(),
                                paused = obj.optBoolean("paused", true),
                                positionMs = obj.optLong("positionMs", 0L).coerceAtLeast(0L),
                                durationMs = obj.optLong("durationMs", 0L).coerceAtLeast(0L),
                                rate = obj.optDouble("rate", 1.0).toFloat().coerceIn(0.25f, 4f),
                                loop = obj.optBoolean("loop", false)
                            )
                            activity.onDomUpdated(dom, epoch)
                            return
                        }
                        "playlist" -> {
                            val groups = obj.optJSONArray("groups") ?: org.json.JSONArray()
                            activeActivity?.onPlaylistScanned(groups)
                            return
                        }
                        "playlistResult" -> {
                            activeActivity?.onPlaylistActivated(obj.optBoolean("ok", false))
                            return
                        }
                    }
                    val url = obj.optString("url", "").trim()
                    if (url.startsWith("http://", true) || url.startsWith("https://", true)) {
                        val stream = SniffedStream(
                            url = url,
                            referer = obj.optString("referer", ""),
                            origin = obj.optString("origin", ""),
                            ua = obj.optString("ua", "")
                        )
                        activity.onStreamSniffed(stream, epoch)
                    }
                }
                override fun onMessage(
                    nativeApp: String,
                    message: Any,
                    sender: WebExtension.MessageSender
                ): GeckoResult<Any>? {
                    handleSniffMessage(message)
                    return null
                }
                override fun onConnect(port: WebExtension.Port) {
                    snifferPort = port
                    port.setDelegate(object : WebExtension.PortDelegate {
                        override fun onPortMessage(message: Any, p: WebExtension.Port) {
                            handleSniffMessage(message)
                        }
                        override fun onDisconnect(p: WebExtension.Port) {
                            if (snifferPort === p) snifferPort = null
                        }
                    })
                    activeActivity?.bindWebPage()
                    val pending = pendingWebCmd
                    if (pending != null) {
                        pendingWebCmd = null
                        runCatching { port.postMessage(pending) }
                    }
                }
            }, "tvbridgeSniffer")
        }

        private val DPAD_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER
        )
    }

    private lateinit var root: FrameLayout
    private lateinit var geckoView: GeckoView
    private lateinit var toolbar: LinearLayout
    private lateinit var addressInput: android.widget.EditText
    private lateinit var takeoverBtn: android.widget.ImageButton
    private lateinit var cursor: GeckoCursorView
    private var loadingView: android.widget.TextView? = null
    private var session: GeckoSession? = null
    private var canGoBack = false
    private var canGoForward = false
    private var desktopMode = true
    private var recoveredSession = false
    private var failedSession: Pair<GeckoSession, String>? = null
    private var fullScreen = false
    private var webFullScreen = false
    private var webVideoControllable = false
    private var currentUrl = ""
    private var pageTitle = ""
    private var lastSniffed: SniffedStream? = null
    private val subtitleUrls = linkedSetOf<String>()
    private val sniffedStreams = mutableListOf<SniffedStream>()
    private var domState = DomVideoState()
    private var pageEpoch = pageSequence.incrementAndGet()
    private var navigating = false
    private var navigation: GeckoLaunch.Navigation? = null
    private var navigationSequence = 0
    private var resumed = false
    private fun beginNavigation(url: String, alreadyRetried: Boolean = false): GeckoLaunch.Navigation {
        val nav = GeckoLaunch.Navigation(++navigationSequence, url, currentUrl, alreadyRetried)
        navigation = nav
        return nav
    }
    private fun armLoadWatchdog(nav: GeckoLaunch.Navigation) {
        scheduleLoadWatchdog(nav, paintPhase = false, delayMs = 4000L)
        scheduleLoadWatchdog(nav, paintPhase = true, delayMs = 12000L)
    }
    private fun scheduleLoadWatchdog(nav: GeckoLaunch.Navigation, paintPhase: Boolean, delayMs: Long) {
        root.postDelayed({
            if (navigation !== nav) return@postDelayed
            when (nav.watchdogAction(paintPhase, resumed && activeActivity === this, isFinishing, exiting)) {
                GeckoLaunch.LoadAction.DEFER -> scheduleLoadWatchdog(nav, paintPhase, 2000L)
                GeckoLaunch.LoadAction.RETRY -> {
                    nav.retried = true
                    hostRequest("loadSignal", if (paintPhase) "paint_timeout" else "start_timeout")
                    openSession(nav.url, recovery = true, alreadyRetried = true)
                    setToolbarVisible(false)
                }
                else -> Unit
            }
        }, delayMs)
    }
    private fun showLoading() {
        loadingView?.let {
            it.text = "正在打开网页…"
            it.visibility = View.VISIBLE
        }
    }
    private fun hideLoading() {
        loadingView?.visibility = View.GONE
        startupCover?.visibility = View.GONE
    }
    private var fullscreenRequest = 0
    private var fullscreenPending = false
    private val fullscreenTimeout = Runnable { onFullscreenResult(fullscreenRequest, false) }
    private fun bindWebPage() {
        if (!navigating && currentUrl.isNotBlank()) {
            runCatching { snifferPort?.postMessage(JSONObject().put("cmd", "bindPage").put("url", currentUrl).put("epoch", pageEpoch)) }
        }
    }
    private var autoFullscreenEpoch = -1
    private var autoTakeoverEnabled = true
    private var toolsPopup: android.widget.PopupWindow? = null
    private var buttonHint: android.widget.PopupWindow? = null
    private var noticeView: TextView? = null
    private var noticeDismiss: Runnable? = null
    private var bookmarkButton: android.widget.ImageButton? = null
    private var searchEngine = "bing"
    private var directFocusMode = false
    private var siteFilter = false
    private var playbackNative = false
    private var startupCover: View? = null
    private var resumePositionMs = 0L
    private var blockedHosts = emptyList<String>()
    private var remoteDiscovery = JSONObject()
    private var remoteInspect = false
    private val engines = BrowserNavigation.engines

    private var pointer: ResultReceiver? = null
    private var hostComponent: ComponentName? = null
    private var swipeStartY = 0f
    private var swipeOnPage = false
    private var swallowVideoTouch = false

    private var videoBarView: LinearLayout? = null
    private var speedRow: com.tvbridge.browserui.UnifiedList? = null
    private var barPlay: Button? = null
    private var barExit: Button? = null
    private var barSeek: SeekBar? = null
    private var barTime: TextView? = null
    private var speedButton: Button? = null
    private var loopButton: Button? = null
    private var playlistButton: Button? = null
    private var playlistAnchor: View? = null
    private var playlistPopup: android.widget.PopupWindow? = null
    private var listPopupWindow: android.widget.PopupWindow? = null
    private var listPopupView: com.tvbridge.browserui.UnifiedList? = null
    private var playlistScanAt = 0L
    private var lastBarFocus: View? = null
    private var seekEditing = false
    private var barSeeking = false
    private var videoSpeed = 1.0f
    private val videoSpeeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    private var loopVideo = false
    private val barHide: Runnable = Runnable {
        if (playlistPopup?.isShowing == true) root.postDelayed(barHide, 1000L) else hideVideoBar()
    }
    private val isVideoFullscreen: Boolean get() = webFullScreen || fullScreen
    private val isVideoControllable: Boolean get() = isVideoFullscreen || webVideoControllable

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun uiScale(): Float {
        val m = resources.displayMetrics
        return minOf(m.widthPixels / 1920f, m.heightPixels / 1080f)
    }
    private val toolbarMetrics by lazy { com.tvbridge.browserui.BrowserToolbarMetrics(this) }
    private fun toolbarPx(size: Int) = toolbarMetrics.px(size)
    private fun videoBarSize(v: Int): Int = (v * 2 * uiScale()).toInt()

    private fun applyImmersiveUi() {
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = 5894 or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveUi()
    }

    private fun resetPageMediaState() {
        if (webFullScreen || fullscreenPending) setWebFullScreen(false, markAutoConsumed = false)
        webVideoControllable = false
        hideVideoBar()
        pageEpoch = pageSequence.incrementAndGet()
        cancelHandoff()
        pendingWebCmd = null
        autoFullscreenEpoch = -1
        lastSniffed = null
        sniffedStreams.clear()
        subtitleUrls.clear()
        domState = DomVideoState()
        pageTitle = ""
        root.removeCallbacks(pendingAutoTakeover)
        root.removeCallbacks(enterWebFullscreen)
        playlistPopup?.dismiss()
        playlistPopup = null
        refreshTakeoverButton()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shutdownHandler.removeCallbacks(shutdown)
        owner = ++latestOwner
        applyImmersiveUi()
        updateLaunchOptions(intent)
        desktopMode = savedInstanceState?.getBoolean(EXTRA_DESKTOP, desktopMode) ?: desktopMode
        root = FrameLayout(this).apply { setBackgroundColor(0xff22262d.toInt()) }
        geckoView = GeckoView(this).apply { setBackgroundColor(0xff22262d.toInt()); coverUntilFirstPaint(0xff22262d.toInt()) }
        root.addView(geckoView, FrameLayout.LayoutParams(-1, -1))
        startupCover = View(this).apply { setBackgroundColor(0xff22262d.toInt()) }
        root.addView(startupCover, FrameLayout.LayoutParams(-1, -1))
        loadingView = android.widget.TextView(this).apply {
            text = "正在启动浏览器…"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 30f * uiScale())
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding((28 * uiScale()).toInt(), (14 * uiScale()).toInt(), (28 * uiScale()).toInt(), (14 * uiScale()).toInt())
            background = PlaybackButtonStyle.panelBackground(uiScale(), 18f)
        }
        root.addView(loadingView, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply {
            leftMargin = (32 * uiScale()).toInt()
            rightMargin = (32 * uiScale()).toInt()
        })

        toolbar = buildToolbar()
        toolbar.visibility = View.GONE
        root.addView(toolbar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        cursor = GeckoCursorView(this)
        cursor.onTopEdge = {}
        cursor.onLeaveTopEdge = {}
        root.addView(cursor, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)

        val initialUrl = GeckoLaunch.initialUrl(intent.getStringExtra(EXTRA_URL), savedInstanceState?.getString(EXTRA_URL))
        root.post { if (!isFinishing && !exiting && session == null) openSession(initialUrl) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        shutdownHandler.removeCallbacks(shutdown)
        owner = ++latestOwner
        exiting = false
        setIntent(intent)
        val previousHost = hostComponent
        val previousDesktop = desktopMode
        val previousPointer = pointer
        updateLaunchOptions(intent)
        if (activeActivity === this && previousPointer !== pointer) {
            previousPointer?.send(0, Bundle().apply { putString("operation", "detach") })
            attachRemote()
        }
        val url = GeckoLaunch.webUrl(intent.getStringExtra(EXTRA_URL)).orEmpty()
        val optionsChanged = previousHost != hostComponent || desktopMode != previousDesktop
        when (GeckoLaunch.newIntentAction(url, session?.isOpen == true, session != null && geckoView.session === session, optionsChanged)) {
            GeckoLaunch.Action.OPEN_SESSION -> {
                resetPageMediaState()
                openSession(url.ifEmpty { currentUrl })
            }
            GeckoLaunch.Action.LOAD_PAGE -> loadPage(url)
            GeckoLaunch.Action.REATTACH -> reattachSession()
            GeckoLaunch.Action.OPEN_CURRENT -> openSession(currentUrl)
            GeckoLaunch.Action.NONE -> Unit
        }
    }

    private fun reattachSession() {
        val current = session ?: return
        if (!current.isOpen || geckoView.session === current) return
        runCatching {
            if (geckoView.session != null) geckoView.releaseSession()
            geckoView.setSession(current)
            current.setActive(activeActivity === this)
        }
    }

    private fun updateLaunchOptions(intent: Intent) {
        desktopMode = intent.getBooleanExtra(EXTRA_DESKTOP, true)
        intent.getStringExtra(GeckoLaunch.EXTRA_SEARCH_ENGINE)?.takeIf { it in BrowserNavigation.engines }?.let { searchEngine = it }
        autoTakeoverEnabled = intent.getBooleanExtra(EXTRA_AUTO_TAKEOVER, true)
        resumePositionMs = intent.getLongExtra("extra_resume_position_ms", 0L)
        pointer = intent.getParcelableExtra(GeckoLaunch.EXTRA_POINTER)
        val host = intent.getStringExtra(EXTRA_HOST_PACKAGE) ?: DEFAULT_HOST_PACKAGE
        hostComponent = if (host != packageName && packageManager.checkSignatures(packageName, host) == PackageManager.SIGNATURE_MATCH) {
            ComponentName(host, HOST_BROWSER_ACTIVITY)
        } else null
    }

    private fun buildToolbar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(toolbarPx(10), toolbarPx(8), toolbarPx(10), toolbarPx(8))
            background = PlaybackButtonStyle.barScrim(top = true)
        }
        fun iconBtn(kind: String, desc: String, action: () -> Unit): android.widget.ImageButton =
            android.widget.ImageButton(this).apply {
                contentDescription = desc
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                setPadding(toolbarPx(11), toolbarPx(11), toolbarPx(11), toolbarPx(11))
                minimumWidth = 0
                minimumHeight = 0
                isFocusable = true
                isFocusableInTouchMode = true
                background = PlaybackButtonStyle.buttonBackground(uiScale(), 24f)
                if (android.os.Build.VERSION.SDK_INT >= 21) {
                    backgroundTintList = null
                    stateListAnimator = null
                }
                if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
                setImageDrawable(com.tvbridge.browserui.BrowserToolbarGlyph(kind) {
                    if (isActivated) 0xffb17b35.toInt() else Color.WHITE
                })
                setOnLongClickListener { showButtonHint(this, desc); true }
                setOnClickListener { action() }
                PlaybackButtonStyle.enableSingleTap(this)
            }
        fun slot() = LinearLayout.LayoutParams(toolbarPx(40), toolbarPx(40)).apply {
            setMargins(toolbarPx(2), 0, toolbarPx(2), 0)
        }
        bar.addView(iconBtn("exit", "返回") { releaseMemoryAndExit(150L) }, slot())

        val addressGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumWidth = 0
            background = PlaybackButtonStyle.buttonBackground(uiScale(), 24f, activateAsFocused = true)
        }
        addressInput = object : android.widget.EditText(this) {
            override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
                runCatching { super.onInitializeAccessibilityNodeInfo(info) }
            }
            override fun performLongClick(): Boolean {
                showAddressEditMenu()
                return true
            }
        }.apply {
            setSingleLine()
            setHorizontallyScrolling(true)
            hint = "网址或关键词 · ${engines[searchEngine]}"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 30f * uiScale())
            minWidth = 0
            minimumWidth = 0
            setTextColor(Color.WHITE)
            setHintTextColor(0xFFE0E5EA.toInt())
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(toolbarPx(16), 0, toolbarPx(16), 0)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setSelectAllOnFocus(true)
            val noActionMode = object : android.view.ActionMode.Callback {
                override fun onCreateActionMode(mode: android.view.ActionMode, menu: android.view.Menu) = false
                override fun onPrepareActionMode(mode: android.view.ActionMode, menu: android.view.Menu) = false
                override fun onActionItemClicked(mode: android.view.ActionMode, item: android.view.MenuItem) = false
                override fun onDestroyActionMode(mode: android.view.ActionMode) {}
            }
            customSelectionActionModeCallback = noActionMode
            if (android.os.Build.VERSION.SDK_INT >= 23) customInsertionActionModeCallback = noActionMode
            setOnFocusChangeListener { _, hasFocus -> addressGroup.isActivated = hasFocus || addressGroup.getChildAt(1)?.hasFocus() == true }
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_GO ||
                    actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
                    event?.let { it.keyCode == KeyEvent.KEYCODE_ENTER && it.action == KeyEvent.ACTION_UP } == true) {
                    navigateInput(text.toString())
                    true
                } else false
            }
        }
        addressGroup.addView(addressInput, LinearLayout.LayoutParams(0, toolbarPx(40), 1f))
        val searchBtn = iconBtn("search", "打开") { navigateInput(addressInput.text.toString()) }.apply {
            setPadding(toolbarPx(8), toolbarPx(6), toolbarPx(8), toolbarPx(6))
            background = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            setOnFocusChangeListener { _, hasFocus -> addressGroup.isActivated = hasFocus || addressInput.hasFocus() }
        }
        addressGroup.addView(searchBtn, LinearLayout.LayoutParams(toolbarPx(36), toolbarPx(40)))
        bar.addView(addressGroup, LinearLayout.LayoutParams(0, toolbarPx(40), 1f).apply { setMargins(toolbarPx(2), 0, toolbarPx(2), 0) })

        bar.addView(iconBtn("home", "主页") { showSavedPages(toolbar.getChildAt(2), false) }, slot())
        takeoverBtn = iconBtn("play", "全屏播放") {
            activateDetectedVideo()
        }
        bar.addView(takeoverBtn, slot())
        bookmarkButton = iconBtn("star", "收藏网页") { toggleBookmark() }.apply {
            isEnabled = false
            alpha = 0.5f
        }.also { bar.addView(it, slot()) }
        bar.addView(iconBtn("history-back", "后退") {
            setToolbarVisible(false)
            if (canGoBack) session?.goBack() else releaseMemoryAndExit(150L)
        }, slot())
        bar.addView(iconBtn("history-forward", "前进") {
            setToolbarVisible(false)
            if (canGoForward) session?.goForward()
        }, slot())
        bar.addView(iconBtn("refresh", "刷新") {
            resetPageMediaState()
            reloadPage()
            setToolbarVisible(false)
        }, slot())
        val historyButton = iconBtn("history", "历史") { showSavedPages(toolbar.getChildAt(toolbar.childCount - 2), true) }
        bar.addView(historyButton, slot())
        bar.addView(iconBtn("list", "网页工具") {
            showToolsMenu(toolbar.getChildAt(toolbar.childCount - 1))
        }, slot())
        return bar
    }

    private fun parcelReceiver(receiver: ResultReceiver): ResultReceiver {
        val parcel = Parcel.obtain()
        return try {
            receiver.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            ResultReceiver.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private fun hostRequest(operation: String, url: String = currentUrl, enabled: Boolean = false, done: (Bundle) -> Unit = {}) {
        val bridge = pointer ?: return
        val callback = object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(code: Int, data: Bundle?) {
                if (!isFinishing && code == 1 && data != null) done(data)
            }
        }
        bridge.send(0, Bundle().apply {
            putString("operation", operation)
            putString("url", url)
            putString("title", pageTitle)
            putBoolean("enabled", enabled)
            putParcelable("reply", parcelReceiver(callback))
        })
    }

    private fun showAddressEditMenu() {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as? android.content.ClipboardManager ?: return
        val paste = runCatching {
            clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        }.getOrNull().orEmpty()
        if (paste.isEmpty() && addressInput.text.isEmpty()) return
        showListPopup(addressInput, 240, title = "编辑") { row ->
            if (paste.isNotEmpty()) row.row("粘贴", icon = "plus") {
                val start = addressInput.selectionStart.takeIf { it >= 0 } ?: addressInput.length()
                val end = addressInput.selectionEnd.takeIf { it >= 0 } ?: start
                val from = minOf(start, end)
                addressInput.text.replace(from, maxOf(start, end), paste)
                addressInput.setSelection(from + paste.length)
            }
            if (addressInput.text.isNotEmpty()) {
                row.row("复制", icon = "layers") {
                    val start = addressInput.selectionStart.takeIf { it >= 0 } ?: 0
                    val end = addressInput.selectionEnd.takeIf { it >= 0 } ?: start
                    val selected = if (end > start) addressInput.text.subSequence(start, end).toString() else addressInput.text.toString()
                    if (selected.isNotEmpty()) runCatching { clipboard.setPrimaryClip(android.content.ClipData.newPlainText("OneTV", selected)) }
                }
                row.row("全选", icon = "check") { addressInput.requestFocus(); addressInput.selectAll() }
                row.row("清空", icon = "trash") { addressInput.setText("") }
            }
            row.row("取消", dialogButton = true) {}
        }
    }

    private var lastNavigateValue = ""
    private var lastNavigateAt = 0L
    private fun navigateInput(raw: String) {
        val now = android.os.SystemClock.uptimeMillis()
        if (raw == lastNavigateValue && now - lastNavigateAt < 800L) return
        lastNavigateValue = raw
        lastNavigateAt = now
        val target = BrowserNavigation.resolve(raw, searchEngine)
        if (target == null) {
            notice("请输入有效的网址或搜索关键词")
            return
        }
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(addressInput.windowToken, 0)
        loadPage(target)
    }

    private fun loadPage(url: String) {
        val current = session
        val freshForBlank = GeckoLaunch.manualLoadNeedsFreshSession(url == currentUrl, navigation?.painted == true, current != null)
        resetPageMediaState()
        addressInput.setText(url)
        if (current != null && !freshForBlank) reattachSession()
        if (current == null || freshForBlank || GeckoLaunch.loadPageNeedsSession(current.isOpen, geckoView.session === current)) {
            openSession(url)
            setToolbarVisible(false)
            return
        }
        navigating = true
        val nav = beginNavigation(url)
        currentUrl = url
        updateBookmarkButton()
        recoveredSession = false
        failedSession = null
        current.setActive(true)
        showLoading()
        current.loadUri(url)
        armLoadWatchdog(nav)
        setToolbarVisible(false)
    }

    private fun reloadPage() {
        val current = session
        if (current == null || !current.isOpen || recoveredSession || navigation?.painted != true) {
            openSession(currentUrl)
        } else {
            val nav = beginNavigation(currentUrl)
            navigating = true
            showLoading()
            current.reload()
            armLoadWatchdog(nav)
        }
    }

    private fun toggleBookmark() {
        hostRequest("bookmark") { result ->
            val label = when (result.getString("result")) {
                "ADDED" -> "已收藏"
                "REMOVED" -> "已取消收藏"
                "FULL" -> "收藏已满"
                else -> "请先打开网页"
            }
            notice(label)
            updateBookmarkButton()
        }
    }

    private fun View.setControlEnabled(enabled: Boolean) {
        isEnabled = enabled
        alpha = if (enabled) 1f else 0.5f
    }

    private fun notice(message: String, long: Boolean = false) {
        runOnUiThread {
            if (isFinishing || !::root.isInitialized) return@runOnUiThread
            noticeDismiss?.let { root.removeCallbacks(it) }
            noticeView?.let { old ->
                old.animate().cancel()
                (old.parent as? android.view.ViewGroup)?.removeView(old)
            }
            val unit = uiScale()
            val noticeMaxWidth = ((root.width.takeIf { it > 0 } ?: (1920 * unit).toInt()) - (64 * unit).toInt()).coerceAtMost((1280 * unit).toInt()).coerceAtLeast((320 * unit).toInt())
            val label = TextView(this).apply {
                text = message
                gravity = Gravity.CENTER
                maxLines = 3
                maxWidth = noticeMaxWidth
                setTextColor(Color.WHITE)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 30f * unit)
                setPadding((24 * unit).toInt(), (16 * unit).toInt(), (24 * unit).toInt(), (16 * unit).toInt())
                background = PlaybackButtonStyle.panelBackground(unit, 18f)
                isFocusable = false
                isClickable = false
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                alpha = 0f
                translationY = -24 * unit
            }
            root.addView(label, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply {
                leftMargin = (32 * unit).toInt()
                rightMargin = (32 * unit).toInt()
            })
            label.bringToFront()
            noticeView = label
            label.animate().alpha(1f).translationY(0f).setDuration(160).start()
            val dismiss = Runnable {
                noticeDismiss = null
                label.animate().alpha(0f).translationY(-20 * unit).setDuration(160)
                    .withEndAction { (label.parent as? android.view.ViewGroup)?.removeView(label) }.start()
            }
            noticeDismiss = dismiss
            root.postDelayed(dismiss, if (long) 3500L else 1840L)
        }
    }

    private fun showButtonHint(anchor: View, title: String) {
        buttonHint?.dismiss()
        if (!anchor.isShown || isFinishing) return
        val label = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(toolbarPx(10), toolbarPx(5), toolbarPx(10), toolbarPx(5))
            background = PlaybackButtonStyle.popupBackground(uiScale(), 12f)
        }
        buttonHint = android.widget.PopupWindow(label, -2, -2, false).apply {
            isTouchable = false
            showAsDropDown(anchor, 0, toolbarPx(4))
        }
        label.postDelayed({ buttonHint?.takeIf { it.contentView === label }?.dismiss() }, 1000L)
    }

    private fun updateBookmarkButton() {
        val url = currentUrl
        val uri = android.net.Uri.parse(url)
        val enabled = pointer != null && uri.scheme in listOf("http", "https") && !uri.host.isNullOrEmpty()
        bookmarkButton?.setControlEnabled(enabled)
        fun mark(checked: Boolean) {
            bookmarkButton?.apply {
                isActivated = checked
                isSelected = checked
                contentDescription = if (checked) "取消收藏网页" else "收藏网页"
                invalidate()
            }
        }
        if (enabled) hostRequest("isBookmarked", url) { if (url == currentUrl) mark(it.getBoolean("checked")) }
        else mark(false)
    }

    private val localHistory by lazy { com.tvbridge.app.BrowserHistory(this) }

    private fun recordVisit(url: String = currentUrl, updateTitle: Boolean = false) {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return
        if (updateTitle && localHistory.all().firstOrNull()?.url != url) return
        localHistory.record(url, pageTitle)
        hostRequest("visit", url)
    }

    private fun showSavedPages(anchor: View, history: Boolean) {
        if (toolsPopup?.isShowing == true) { toolsPopup?.dismiss(); return }
        fun show(items: org.json.JSONArray) {
            if (isFinishing || !anchor.isShown || toolsPopup != null) return
            if (items.length() == 0) {
                notice(if (history) "暂无历史记录" else "暂无收藏")
                return
            }
            showListPopup(anchor, if (history) 176 else 232) { row ->
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val url = item.optString("url")
                    row.row(item.optString("title").ifBlank { url }, actionLabel = "×", onAction = {
                        if (history) {
                            localHistory.remove(url)
                            hostRequest("removeHistory", url)
                        } else {
                            hostRequest("removeBookmark", url)
                            updateBookmarkButton()
                        }
                        toolsPopup?.dismiss()
                        toolsPopup = null
                        showSavedPages(anchor, history)
                    }) { loadPage(url) }
                }
                if (history) row.row("清空全部", footer = true) {
                    localHistory.clear()
                    hostRequest("clearHistory")
                    notice("已清空历史记录")
                }
            }
        }
        if (history && pointer == null) {
            show(localHistory.toJson())
            return
        }
        val fallback = Runnable { if (history) show(localHistory.toJson()) }
        if (history) root.postDelayed(fallback, 600L)
        hostRequest(if (history) "history" else "bookmarks") { result ->
            root.removeCallbacks(fallback)
            show(runCatching { org.json.JSONArray(result.getString("items").orEmpty()) }.getOrElse { org.json.JSONArray() })
        }
    }

    private fun showToolsMenu(anchor: View) {
        if (toolsPopup?.isShowing == true) {
            toolsPopup?.dismiss()
            return
        }
        showListPopup(anchor, 200, toggleOnAnchor = true) { row ->
            row.row("适配屏幕宽度", null) { sendWebCmd("fitWidth"); setToolbarVisible(false) }
            row.row("原始比例", null) { sendWebCmd("originalScale"); setToolbarVisible(false) }
            row.row("站点过滤", if (siteFilter) "开" else "关") {
                hostRequest("setSiteFilter", enabled = !siteFilter) {
                    siteFilter = !siteFilter
                    sendSiteFilter()
                    reloadPage()
                }
            }
            row.row("方向键模式", if (directFocusMode) "直达焦点" else "虚拟光标") {
                directFocusMode = !directFocusMode
                hostRequest("setDirectFocus", enabled = directFocusMode)
                cursor.visibility = if (directFocusMode) View.GONE else View.VISIBLE
            }
            row.row("Gecko 插件", "开 ›") {
                showListPopup(anchor, 200, toggleOnAnchor = true) { choice ->
                    choice.row("管理插件", null) {
                        if (pointer == null) {
                            notice("请从 One 浏览器打开插件管理")
                        }
                        hostRequest("managePlugin") {
                            if (!it.getBoolean("opened")) notice("无法打开插件管理")
                        }
                    }
                    if (pointer != null) choice.row("切换到系统 WebView", null) {
                        hostRequest("disableGecko") { releaseMemoryAndExit(150L) }
                    }
                }
            }
            row.row("播放方式", (if (playbackNative) "原生播放" else "网页播放") + " ›") {
                showListPopup(anchor, 200, toggleOnAnchor = true) { choice ->
                    choice.row("网页播放", checked = !playbackNative) {
                        val wasNative = playbackNative
                        playbackNative = false
                        hostRequest("setPlaybackNative", enabled = false)
                        if (wasNative && !isVideoFullscreen && (domState.hasVideo || lastSniffed != null)) activateDetectedVideo()
                    }
                    choice.row("原生播放", checked = playbackNative) {
                        val wasNative = playbackNative
                        playbackNative = true
                        hostRequest("setPlaybackNative", enabled = true)
                        if (!wasNative && !shouldUseWebFullscreen() && (domState.hasVideo || lastSniffed != null)) switchToNativePlayback()
                    }
                }
            }
            row.row("桌面网页", if (desktopMode) "开" else "关") {
                desktopMode = !desktopMode
                resetPageMediaState()
                openSession(currentUrl)
                setToolbarVisible(false)
            }
            row.row("自动全屏", if (autoTakeoverEnabled) "开" else "关") {
                autoTakeoverEnabled = !autoTakeoverEnabled
                hostRequest("setAutoFullscreen", enabled = autoTakeoverEnabled)
                if (autoTakeoverEnabled) autoFullscreenEpoch = -1
            }
            row.row("搜索引擎", engines[searchEngine] + " ›") {
                showListPopup(anchor, 200, toggleOnAnchor = true) { choice ->
                    engines.forEach { (id, label) ->
                        choice.row(label, checked = searchEngine == id) {
                            hostRequest("setEngine", id) { searchEngine = id }
                        }
                    }
                }
            }
            row.row("频道／选集", null) { requestPlaylist(anchor) }
        }
    }

    private inner class ListRows(
        private val add: (String, String?, String?, Boolean, Boolean, String?, Boolean, (() -> Unit)?, () -> Unit) -> Unit
    ) {
        fun row(
            label: String,
            value: String? = null,
            actionLabel: String? = null,
            footer: Boolean = false,
            dialogButton: Boolean = false,
            icon: String? = null,
            checked: Boolean = false,
            onAction: (() -> Unit)? = null,
            action: () -> Unit
        ) = add(label, value, actionLabel, footer, dialogButton, icon, checked, onAction, action)
    }

    private fun showListPopup(
        anchor: View,
        width: Int,
        playlist: Boolean = false,
        toggleOnAnchor: Boolean = false,
        title: String? = null,
        fill: (ListRows) -> Unit
    ) {
        if (!anchor.isAttachedToWindow) return
        if (anchor !== addressInput && addressInput.hasFocus()) {
            addressInput.clearFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(addressInput.windowToken, 0)
        }
        val above = playlist && anchor === playlistButton
        val existing = if (playlist) playlistPopup else toolsPopup
        existing?.let { it.dismiss(); return }
        var activePopup: android.widget.PopupWindow? = null
        val rows = mutableListOf<com.tvbridge.browserui.UnifiedList.Row>()
        fill(ListRows { label, value, actionLabel, footer, dialogButton, icon, checked, onAction, action ->
            rows += com.tvbridge.browserui.UnifiedList.Row(
                label, value, checked, footer = footer, dialogButton = dialogButton, icon = icon,
                actionLabel = actionLabel,
                onAction = onAction?.let { handler -> { activePopup?.dismiss(); handler() } },
                onClick = action
            )
        })
        val unified = com.tvbridge.browserui.UnifiedList(
            this,
            uiScale(),
            com.tvbridge.browserui.UnifiedList.Style(
                paddingDp = if (title != null) 0 else 8,
                panelBackground = title == null,
                iconDrawable = { key, color -> com.tvbridge.browserui.BrowserToolbarGlyph(key) { color } }
            )
        )
        unified.onBeforeActivate = { activePopup?.dismiss() }
        val frame = Rect()
        anchor.getWindowVisibleDisplayFrame(frame)
        val location = IntArray(2)
        anchor.getLocationOnScreen(location)
        val gap = videoBarSize(4)
        val clearance = videoBarSize(8)
        val maxHeight = (resources.displayMetrics.heightPixels * .60f).toInt()
        val available = if (above) location[1] - frame.top - clearance else frame.bottom - location[1] - anchor.height - clearance
        val rowHeight = videoBarSize(40)
        val padding = if (title != null) videoBarSize(28) else videoBarSize(16)
        val header = if (title != null) (42f * uiScale()).toInt() + videoBarSize(12) else 0
        val itemCount = rows.count { !it.footer && !it.dialogButton }
        val footerCount = rows.size - itemCount
        val footerHeight = footerCount * rowHeight + (footerCount + if (itemCount > 0 && footerCount > 0) 0 else -1).coerceAtLeast(0) * videoBarSize(6)
        val visibleRows = ((minOf(maxHeight, available) - padding - header - footerHeight + videoBarSize(6)) / (rowHeight + videoBarSize(6))).coerceIn(if (itemCount == 0) 0 else 1, itemCount.coerceAtLeast(1))
        unified.setRows(rows, visibleRows)
        val popupHeight = unified.contentHeight(visibleRows) + if (title != null) padding + header else 0
        val viewport = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (title != null) {
                background = PlaybackButtonStyle.panelBackground(uiScale(), 18f)
                setPadding(videoBarSize(16), videoBarSize(14), videoBarSize(16), videoBarSize(14))
                addView(TextView(this@GeckoBrowserActivity).apply {
                    text = title
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 34f * uiScale())
                    setTextColor(Color.WHITE)
                    setTypeface(null, android.graphics.Typeface.BOLD)
                }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = videoBarSize(12) })
            }
            addView(unified, LinearLayout.LayoutParams(-1, -2))
        }
        val shell = object : android.widget.FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if(com.tvbridge.browserui.RemotePress.shared.consume(event))return true
                if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_MENU) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) activePopup?.dismiss()
                    return true
                }
                return unified.handleKey(event) || super.dispatchKeyEvent(event)
            }
        }
        shell.addView(viewport, android.widget.FrameLayout.LayoutParams(-1, -1))
        val popupWidth = minOf(videoBarSize(width.coerceAtLeast(176)), (frame.width() - videoBarSize(24)).coerceAtLeast(1))
        val popup = android.widget.PopupWindow(shell, popupWidth, popupHeight, true)
        activePopup = popup
        popup.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        popup.isOutsideTouchable = true
        if (toggleOnAnchor) {
            val anchorBounds = Rect(location[0], location[1], location[0] + anchor.width, location[1] + anchor.height)
            popup.setTouchInterceptor { _, event ->
                val tapOnAnchor = (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_OUTSIDE) &&
                    anchorBounds.contains(event.rawX.toInt(), event.rawY.toInt())
                if (tapOnAnchor) popup.dismiss()
                tapOnAnchor
            }
        }
        popup.setOnDismissListener {
            if (listPopupWindow === popup) {
                listPopupWindow = null
                listPopupView = null
            }
            if (playlistPopup === popup) {
                playlistPopup = null
                if (above) showVideoBar()
            } else if (toolsPopup === popup) {
                toolsPopup = null
            }
            if (anchor !== addressInput) {
                if (addressInput.hasFocus()) addressInput.clearFocus()
                (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .hideSoftInputFromWindow(anchor.windowToken, 0)
                if (anchor.isAttachedToWindow && anchor.isShown) anchor.requestFocus()
            }
        }
        listPopupWindow = popup
        listPopupView = unified
        if (playlist) playlistPopup = popup else toolsPopup = popup
        if (above) {
            val x = (location[0] + anchor.width - popupWidth).coerceIn(frame.left, (frame.right - popupWidth).coerceAtLeast(frame.left))
            val y = (location[1] - popupHeight - gap).coerceAtLeast(frame.top)
            popup.showAtLocation(root, Gravity.NO_GRAVITY, x, y)
            root.removeCallbacks(barHide)
        } else {
            popup.showAsDropDown(anchor, anchor.width - popupWidth, gap)
        }
        viewport.post { if (popup.isShowing) unified.focusInitial() }
    }

    private fun clearAddressFocus() {
        if (::addressInput.isInitialized && addressInput.hasFocus()) addressInput.clearFocus()
        if (::addressInput.isInitialized) {
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(addressInput.windowToken, 0)
        }
    }

    private fun setToolbarVisible(show: Boolean) {
        if (show) {
            toolbar.visibility = View.VISIBLE
            toolbar.bringToFront()
            if (directFocusMode) {
                cursor.visibility = View.GONE
                toolbar.post {
                    if (toolbar.isShown && directFocusMode) toolbar.getChildAt(0)?.requestFocus()
                }
            } else {
                geckoView.requestFocus()
                cursor.visibility = View.VISIBLE
                toolbar.post {
                    if (toolbar.isShown && !directFocusMode) {
                        cursor.cy = (toolbar.top + toolbar.bottom) / 2f
                        cursor.moveBy(0f, 0f)
                    }
                }
            }
        } else {
            toolbar.visibility = View.GONE
            clearAddressFocus()
            toolbar.clearFocus()
            if (cursor.cy >= 0f && cursor.cy < dp(48)) {
                cursor.cy = dp(56).toFloat()
                cursor.refreshTopEdge()
            }
            cursor.visibility = View.VISIBLE
            cursor.bringToFront()
            cursor.invalidate()
        }
    }

    private fun isWebOnlySite(url: String): Boolean {
        val host = android.net.Uri.parse(url).host?.lowercase().orEmpty()
        if (host.isEmpty()) return false
        return WEB_ONLY_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    private fun shouldUseWebFullscreen(): Boolean {
        if (isWebOnlySite(currentUrl)) return true
        if (domState.hasBlob && domState.activeUrl.isEmpty() && domState.playingLarge) return true
        if (android.os.Build.VERSION.SDK_INT < 21 && !autoTakeoverEnabled) return true
        return false
    }

    private fun sendWebPayload(payload: JSONObject) {
        payload.put("epoch", pageEpoch)
        val port = snifferPort
        if (port != null) {
            pendingWebCmd = null
            runCatching { port.postMessage(payload) }
        } else {
            pendingWebCmd = payload
        }
    }

    private fun sendWebCmd(cmd: String) {
        sendWebPayload(JSONObject().put("cmd", cmd))
    }

    private val enterWebFullscreen = Runnable {
        if (!isFinishing && !navigating && !fullscreenPending && autoTakeoverEnabled && !isVideoFullscreen && autoFullscreenEpoch != pageEpoch) {
            autoFullscreenEpoch = pageEpoch
            setWebFullScreen(true)
        }
    }

    private val pendingAutoTakeover = Runnable {
        if (isFinishing || navigating || fullscreenPending || isVideoFullscreen || !autoTakeoverEnabled || autoFullscreenEpoch == pageEpoch) return@Runnable
        if (lastSniffed == null && !domState.hasVideo) return@Runnable
        autoFullscreenEpoch = pageEpoch
        if (playbackNative && !shouldUseWebFullscreen()) {
            switchToNativePlayback()
        } else {
            setWebFullScreen(true)
        }
    }

    private fun refreshTakeoverButton() {
        takeoverBtn.setControlEnabled(currentUrl.isNotBlank())
    }

    private fun activateDetectedVideo() {
        if (isVideoFullscreen) {
            sendWebCmd("togglePlay")
            showVideoBar()
            return
        }
        if (playbackNative && !shouldUseWebFullscreen()) {
            if (domState.hasVideo || lastSniffed != null) {
                switchToNativePlayback()
            } else {
                val epoch = pageEpoch
                sendWebCmd("detect")
                root.postDelayed({
                    if (epoch == pageEpoch && !isFinishing && !isVideoFullscreen) {
                        if (domState.hasVideo || lastSniffed != null) switchToNativePlayback()
                        else notice("当前网页暂无可播放视频")
                    }
                }, 700L)
            }
            return
        }
        if (domState.hasVideo || lastSniffed != null) {
            autoFullscreenEpoch = pageEpoch
            setWebFullScreen(true)
        } else {
            val epoch = pageEpoch
            sendWebCmd("detect")
            root.postDelayed({
                if (epoch == pageEpoch && !isFinishing && !isVideoFullscreen) {
                    if (domState.hasVideo || lastSniffed != null) {
                        autoFullscreenEpoch = pageEpoch
                        setWebFullScreen(true)
                    } else notice("当前网页暂无可播放视频")
                }
            }, 700L)
        }
    }

    private var pendingHandoff: Runnable? = null

    private fun cancelHandoff() {
        pendingHandoff?.let { root.removeCallbacks(it) }
        pendingHandoff = null
    }

    private fun switchToNativePlayback() {
        if (pendingHandoff != null) return
        if (snifferPort == null || !domState.hasVideo) return handoffCurrentStreams()
        val epoch = pageEpoch
        val handoff = Runnable {
            cancelHandoff()
            if (!isFinishing && !navigating && epoch == pageEpoch) handoffCurrentStreams()
        }
        pendingHandoff = handoff
        root.postDelayed(handoff, 350L)
        sendWebCmd("detect")
    }

    private fun handoffCurrentStreams() {
        val candidates = sniffedStreams.toList()
        val dom = domState.activeUrl.takeIf { it.startsWith("http") }
        val all = (listOfNotNull(dom?.let { candidates.firstOrNull { candidate -> candidate.url == it } ?: SniffedStream(it, currentUrl, "", "") }) + candidates)
            .distinctBy { it.url }
            .sortedBy { if (it.url.contains(".m3u8", true)) 0 else if (it.url.contains(".mpd", true)) 1 else 2 }
            .take(6)
        if (all.isEmpty()) {
            notice("原生播放暂无可用视频源，已保留网页播放")
            return
        }
        handoffToNativePlayer(all)
    }

    private fun setWebFullScreen(enable: Boolean, markAutoConsumed: Boolean = true) {
        root.removeCallbacks(enterWebFullscreen)
        root.removeCallbacks(pendingAutoTakeover)
        root.removeCallbacks(fullscreenTimeout)
        fullscreenRequest++
        fullscreenPending = enable
        if (enable) {
            if (markAutoConsumed) autoFullscreenEpoch = pageEpoch
            sendWebPayload(JSONObject().put("cmd", "fullscreen").put("id", fullscreenRequest))
            root.postDelayed(fullscreenTimeout, 7000L)
        } else {
            webFullScreen = false
            if (markAutoConsumed) autoFullscreenEpoch = pageEpoch
            sendWebCmd("exitFullscreen")
            if (!fullScreen) {
                webVideoControllable = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                cursor.visibility = if (directFocusMode) View.GONE else View.VISIBLE
                if (!directFocusMode) cursor.bringToFront()
                geckoView.requestFocus()
                hideVideoBar()
                sendWebCmd("stopPoll")
            }
        }
    }

    private fun onFullscreenResult(id: Int, ok: Boolean) {
        runOnUiThread {
            if (!fullscreenPending || id != fullscreenRequest || isFinishing) return@runOnUiThread
            fullscreenPending = false
            root.removeCallbacks(fullscreenTimeout)
            if (ok) {
                webFullScreen = true
                webVideoControllable = true
                toolbar.visibility = View.GONE
                cursor.visibility = View.GONE
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                showVideoBar()
            } else {
                sendWebCmd("exitFullscreen")
                setToolbarVisible(true)
                notice("网页未能进入全屏")
            }
            publishRemoteState()
        }
    }

    private fun onDomUpdated(dom: DomVideoState, epoch: Int) {
        runOnUiThread {
            if (isFinishing || navigating || epoch != pageEpoch) return@runOnUiThread
            domState = dom
            publishRemoteState()
            videoSpeed = dom.rate
            loopVideo = dom.loop
            if (dom.hasVideo && pendingHandoff != null) { pendingHandoff?.run(); return@runOnUiThread }
            refreshTakeoverButton()
            if (webVideoControllable && !dom.hasVideo && !isVideoFullscreen) {
                webVideoControllable = false
                hideVideoBar()
                sendWebCmd("stopPoll")
            }
            if (resumePositionMs > 0L && dom.hasVideo) {
                val target = resumePositionMs
                resumePositionMs = 0L
                sendWebPayload(JSONObject().put("cmd", "seekTo").put("positionMs", target))
            }
            if (isVideoControllable) refreshVideoBar()
            if (autoTakeoverEnabled && !isVideoFullscreen && autoFullscreenEpoch != pageEpoch &&
                dom.hasBlob && dom.activeUrl.isEmpty() && dom.playingLarge) {
                root.removeCallbacks(pendingAutoTakeover)
                root.removeCallbacks(enterWebFullscreen)
                root.postDelayed(enterWebFullscreen, 400L)
            }
        }
    }

    private fun onStreamSniffed(stream: SniffedStream, epoch: Int) {
        runOnUiThread {
            if (isFinishing || navigating || epoch != pageEpoch) return@runOnUiThread
            val path = stream.url.substringBefore('?').substringBefore('#')
            if (path.endsWith(".vtt", true) || path.endsWith(".srt", true)) {
                subtitleUrls.remove(stream.url)
                subtitleUrls.add(stream.url)
                if (subtitleUrls.size > 4) subtitleUrls.remove(subtitleUrls.first())
                return@runOnUiThread
            }
            lastSniffed = stream
            sniffedStreams.removeAll { it.url == stream.url }
            sniffedStreams.add(stream)
            while (sniffedStreams.size > 6) sniffedStreams.removeAt(0)
            refreshTakeoverButton()
            sendWebCmd("detect")
            if (!autoTakeoverEnabled || isVideoFullscreen || autoFullscreenEpoch == pageEpoch) return@runOnUiThread
            root.removeCallbacks(pendingAutoTakeover)
            root.postDelayed(pendingAutoTakeover, 650L)
        }
    }

    private fun videoBarButton(label: String, action: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        includeFontPadding = false
        maxLines = 1
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 30f * uiScale())
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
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
        setPadding(videoBarSize(14), 0, videoBarSize(14), 0)
        isFocusable = true
        isFocusableInTouchMode = true
        background = PlaybackButtonStyle.buttonBackground(uiScale(), 24f)
        setOnKeyListener { view, key, event ->
            if (event.action == KeyEvent.ACTION_DOWN && (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                moveBarFocus(view, key == KeyEvent.KEYCODE_DPAD_LEFT)
            } else false
        }
        setOnClickListener {
            showVideoBar()
            action()
        }
        PlaybackButtonStyle.enableSingleTap(this)
    }

    private fun createVideoBar() {
        if (videoBarView != null) return
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = PlaybackButtonStyle.barScrim()
            setPadding(videoBarSize(12), videoBarSize(10), videoBarSize(12), videoBarSize(10))
            visibility = View.GONE
        }
        val rewindBtn = videoBarButton("快退") { seekVideoBy(-10_000L) }
        val playBtn = videoBarButton("暂停") {
            sendWebCmd("togglePlay")
            showVideoBar()
        }
        val forwardBtn = videoBarButton("快进") { seekVideoBy(10_000L) }
        val exitBtn = videoBarButton("退出全屏") {
            if (webFullScreen) setWebFullScreen(false)
            else if (fullScreen) exitNativeFullscreen()
            else stopWebVideo()
        }.also { barExit = it }
        val widest = listOf(rewindBtn, playBtn, forwardBtn, exitBtn).maxOf {
            it.paint.measureText(it.text.toString()).toInt() + 1 + it.paddingLeft + it.paddingRight
        }
        bar.addView(rewindBtn, LinearLayout.LayoutParams(widest, videoBarSize(40)).apply { marginEnd = videoBarSize(8) })
        barPlay = playBtn.also {
            bar.addView(it, LinearLayout.LayoutParams(widest, videoBarSize(40)).apply { marginEnd = videoBarSize(8) })
        }
        bar.addView(forwardBtn, LinearLayout.LayoutParams(widest, videoBarSize(40)).apply { marginEnd = videoBarSize(8) })
        barSeek = object : SeekBar(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            private val track = RectF()
            override fun onDraw(canvas: Canvas) {
                val start = paddingLeft.toFloat()
                val end = (width - paddingRight).coerceAtLeast(paddingLeft).toFloat()
                val center = height / 2f
                val radius = videoBarSize(2).coerceAtLeast(1).toFloat()
                val fraction = if (max > 0) progress.toFloat() / max else 0f
                val thumbX = start + (end - start) * fraction
                track.set(start, center - radius, end, center + radius)
                paint.color = if (isEnabled) 0x80FFFFFF.toInt() else 0x40FFFFFF
                canvas.drawRoundRect(track, radius, radius, paint)
                paint.color = if (isEnabled) Color.WHITE else 0x80FFFFFF.toInt()
                if (thumbX > start) {
                    track.right = thumbX
                    canvas.drawRoundRect(track, radius, radius, paint)
                }
                val active = isFocused || isActivated
                if (active && isEnabled) {
                    paint.color = 0x3DFFFFFF
                    canvas.drawCircle(thumbX, center, videoBarSize(10).coerceAtLeast(2).toFloat(), paint)
                    paint.color = Color.WHITE
                }
                canvas.drawCircle(thumbX, center, (if (active) 14f * uiScale() else 11f * uiScale()).coerceAtLeast(1f), paint)
            }
        }.apply {
            thumb = null
            setThumbOffset(0)
            setPadding(videoBarSize(10), 0, videoBarSize(10), 0)
            max = 0
            progress = 0
            isFocusable = true
            isFocusableInTouchMode = true
            contentDescription = "播放进度，按确认调整"
            background = PlaybackButtonStyle.buttonBackground(uiScale(), 24f, activateAsFocused = true)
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
                            if (seekEditing) notice("左右键调整进度，再按确认结束")
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            val left = key == KeyEvent.KEYCODE_DPAD_LEFT
                            if (seekEditing) seekVideoBy(if (left) -10_000L else 10_000L)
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
                    if (fromUser) updateBarTime(progress.toLong(), domState.durationMs)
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
        barTime = TextView(this).apply {
            text = "0:00 / --:--"
            setTextColor(Color.WHITE)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 30f * uiScale())
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = false
            setSingleLine()
        }.also {
            bar.addView(it, LinearLayout.LayoutParams(-2, videoBarSize(40)).apply { marginEnd = videoBarSize(8) })
        }
        bar.addView(exitBtn, LinearLayout.LayoutParams(widest, videoBarSize(40)))
        fun addOption(btn: Button) {
            bar.addView(btn, LinearLayout.LayoutParams(widest, videoBarSize(40)).apply { marginStart = videoBarSize(8) })
        }
        speedButton = videoBarButton(speedLabel(videoSpeed)) { toggleSpeedRow() }.also(::addOption)
        loopButton = videoBarButton("循环播放") { toggleLoop() }.also(::addOption)
        playlistButton = videoBarButton("选集") {
            playlistButton?.let(::requestPlaylist)
        }.apply {
            contentDescription = "频道／选集"
        }.also(::addOption)
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        videoBarView = bar
    }

    private fun requestPlaylist(anchor: View) {
        if (playlistPopup?.isShowing == true) {
            playlistPopup?.dismiss()
            playlistPopup = null
            return
        }
        val now = SystemClock.uptimeMillis()
        if (now - playlistScanAt < 1500L) return
        playlistScanAt = now
        playlistAnchor = anchor
        sendWebCmd("scanPlaylist")
    }

    private fun onPlaylistScanned(groups: org.json.JSONArray) {
        if (remoteInspect) {
            remoteInspect = false
            remoteDiscovery = JSONObject().put("groups", groups).put("phase", "ready")
                .put("revision", pageEpoch)
            publishRemoteState()
            return
        }
        runOnUiThread {
            playlistScanAt = 0L
            if (isFinishing) return@runOnUiThread
            if (groups.length() == 0) {
                notice("尚未识别到频道或选集，请在原网页展开列表后重试")
                return@runOnUiThread
            }
            val anchor = playlistAnchor?.takeIf { it.isAttachedToWindow && it.isShown }
                ?: playlistButton?.takeIf { it.isAttachedToWindow && it.isShown }
                ?: toolbar.takeIf { it.isAttachedToWindow }
                ?: root
            showPlaylistPopup(anchor, groups, 0, 0)
        }
    }

    private fun onPlaylistActivated(ok: Boolean) {
        runOnUiThread {
            if (isFinishing) return@runOnUiThread
            if (!ok) {
                notice("列表已变化，请刷新后再选")
            } else {
                autoFullscreenEpoch = -1
                sendWebCmd("detect")
            }
        }
    }

    private fun showPlaylistPopup(anchor: View, groups: org.json.JSONArray, groupIndex: Int, start: Int) {
        playlistPopup?.dismiss()
        playlistPopup = null
        if (!anchor.isAttachedToWindow || groupIndex !in 0 until groups.length()) return
        val group = groups.optJSONObject(groupIndex) ?: return
        val items = group.optJSONArray("items") ?: return

        data class MenuRow(val label: String, val value: String? = null, val checked: Boolean = false, val onClick: () -> Unit)
        val rows = mutableListOf<MenuRow>()
        if (groups.length() > 1) {
            rows += MenuRow(group.optString("label", "列表"), "${groupIndex + 1}/${groups.length()}") {
                showPlaylistPopup(anchor, groups, (groupIndex + 1) % groups.length(), 0)
            }
        }
        fun activateItem(i: Int) {
            val row = items.optJSONObject(i) ?: return
            playlistPopup?.dismiss()
            playlistPopup = null
            sendWebPayload(
                JSONObject()
                    .put("cmd", "activatePlaylist")
                    .put("id", row.optInt("id", -1))
                    .put("label", row.optString("label", ""))
            )
            showVideoBar()
        }
        val current = (0 until items.length()).firstOrNull { items.optJSONObject(it)?.optBoolean("selected") == true }
        if (current != null && current > 0) rows += MenuRow("上一个") { activateItem(current - 1) }
        if (current != null && current < items.length() - 1) rows += MenuRow("下一个") { activateItem(current + 1) }
        val end = minOf(start + 40, items.length())
        for (i in start until end) {
            val row = items.optJSONObject(i) ?: continue
            val selected = row.optBoolean("selected", false)
            rows += MenuRow(row.optString("label", ""), checked = selected) { activateItem(i) }
        }
        if (start > 0) rows += MenuRow("上一页") { showPlaylistPopup(anchor, groups, groupIndex, (start - 40).coerceAtLeast(0)) }
        if (end < items.length()) rows += MenuRow("下一页") { showPlaylistPopup(anchor, groups, groupIndex, end) }
        rows += MenuRow("重新识别") {
            playlistPopup?.dismiss()
            playlistPopup = null
            requestPlaylist(anchor)
        }

        showListPopup(anchor, 232, playlist = true) { add ->
            rows.forEach { add.row(it.label, it.value, checked = it.checked, action = it.onClick) }
        }
    }

    private fun moveBarFocus(from: View, left: Boolean): Boolean {
        val bar = from.parent as? LinearLayout ?: return false
        val items = (0 until bar.childCount).map { bar.getChildAt(it) }.filter { it.visibility == View.VISIBLE && it.isFocusable }
        if (items.isEmpty()) return false
        val index = items.indexOf(from)
        if (index < 0) return false
        val next = if (left) (index - 1 + items.size) % items.size else (index + 1) % items.size
        items[next].requestFocusFromTouch()
        return true
    }

    private fun exitNativeFullscreen() {
        fullScreen = false
        autoFullscreenEpoch = pageEpoch
        webVideoControllable = false
        session?.exitFullScreen()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        cursor.visibility = if (directFocusMode) View.GONE else View.VISIBLE
        if (!directFocusMode) cursor.bringToFront()
        geckoView.requestFocus()
        hideVideoBar()
        sendWebCmd("stopPoll")
    }

    private fun stopWebVideo() {
        sendWebCmd("pause")
        webVideoControllable = false
        hideVideoBar()
        sendWebCmd("stopPoll")
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun showVideoBar() {
        if (!isVideoControllable) return
        createVideoBar()
        val bar = videoBarView ?: return
        val opening = bar.visibility != View.VISIBLE
        cursor.visibility = View.GONE
        bar.bringToFront()
        speedRow?.bringToFront()
        bar.visibility = View.VISIBLE
        barExit?.text = "退出全屏"
        refreshVideoBar()
        if (opening || bar.findFocus() == null) {
            val target = lastBarFocus?.takeIf { it.isAttachedToWindow && it.visibility == View.VISIBLE && it.isFocusable } ?: barPlay
            target?.post { target.requestFocusFromTouch() }
        }
        root.removeCallbacks(barHide)
        if (speedRow == null) root.postDelayed(barHide, BAR_AUTO_HIDE_MS)
    }

    private fun hideVideoBar() {
        videoBarView?.findFocus()?.let { lastBarFocus = it }
        playlistPopup?.dismiss()
        playlistPopup = null
        closeSpeedRow(false)
        seekEditing = false
        barSeek?.isActivated = false
        root.removeCallbacks(barHide)
        videoBarView?.visibility = View.GONE
        if (!isVideoFullscreen && ::cursor.isInitialized) {
            cursor.visibility = if (directFocusMode) View.GONE else View.VISIBLE
            if (!directFocusMode) cursor.bringToFront()
        }
    }

    private fun refreshVideoBar() {
        barPlay?.text = if (domState.paused) "播放" else "暂停"
        speedButton?.text = speedLabel(videoSpeed)
        loopButton?.let {
            it.isSelected = loopVideo
        }
        val duration = domState.durationMs.coerceAtLeast(0L)
        val position = domState.positionMs.coerceAtLeast(0L)
        val seekable = duration > 0L
        barSeek?.let { seek ->
            seek.isEnabled = seekable
            if (!barSeeking) {
                val maxVal = if (seekable) duration.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else 0
                if (seek.max != maxVal) seek.max = maxVal
                seek.progress = if (seekable) position.coerceIn(0L, maxVal.toLong()).toInt() else 0
            }
            seek.invalidate()
        }
        if (!barSeeking) updateBarTime(position, duration)
    }

    private fun updateBarTime(positionMs: Long, durationMs: Long) {
        val pos = formatTime(positionMs)
        val dur = if (durationMs > 0L) formatTime(durationMs) else "--:--"
        barTime?.text = "$pos / $dur"
    }

    private fun formatTime(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        val h = total / 3600L
        val m = (total % 3600L) / 60L
        val s = total % 60L
        return if (h > 0L) String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s) else String.format(java.util.Locale.ROOT, "%d:%02d", m, s)
    }

    private fun speedLabel(rate: Float): String = PlaybackSpeedList.label(rate)

    private fun toggleSpeedRow() {
        if (speedRow != null) {
            closeSpeedRow()
            return
        }
        val bar = videoBarView ?: return
        val row = PlaybackSpeedList.create(
            this,
            uiScale(),
            videoSpeeds,
            videoSpeed,
            { _, focused, selected -> PlaybackButtonStyle.listRow(uiScale(), 16f, focused, selected) }
        ) { rate ->
            closeSpeedRow()
            setVideoSpeed(rate)
        }.apply {
            background = PlaybackButtonStyle.panelBackground(uiScale(), 18f)
        }
        speedRow = row
        root.addView(row, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = bar.height + videoBarSize(4)
            marginEnd = (bar.width - (speedButton?.right ?: bar.width)).coerceAtLeast(videoBarSize(12))
        })
        row.post { row.focusInitial() }
        root.removeCallbacks(barHide)
    }

    private fun closeSpeedRow(restoreFocus: Boolean = true) {
        val row = speedRow ?: return
        speedRow = null
        root.removeView(row)
        if (restoreFocus) speedButton?.requestFocusFromTouch()
    }

    private fun setVideoSpeed(rate: Float) {
        videoSpeed = rate
        sendWebPayload(JSONObject().put("cmd", "setSpeed").put("rate", rate.toDouble()))
        showVideoBar()
    }

    private fun toggleLoop() {
        loopVideo = !loopVideo
        sendWebPayload(JSONObject().put("cmd", "setLoop").put("loop", loopVideo))
        notice(if (loopVideo) "已开启单曲循环" else "已关闭单曲循环")
        showVideoBar()
    }

    private fun seekVideoBy(deltaMs: Long) {
        sendWebPayload(JSONObject().put("cmd", "seekBy").put("deltaMs", deltaMs))
        showVideoBar()
    }

    private fun seekVideoTo(positionMs: Long) {
        sendWebPayload(JSONObject().put("cmd", "seekTo").put("positionMs", positionMs))
        showVideoBar()
    }

    private fun containsVideoControls(x: Float, y: Float): Boolean = listOfNotNull(videoBarView, speedRow).any {
        val rect = android.graphics.Rect()
        it.visibility == View.VISIBLE && it.getGlobalVisibleRect(rect) && rect.contains(x.toInt(), y.toInt())
    }

    private fun handoffToNativePlayer(streams: List<SniffedStream>) {
        val stream = streams.first()
        val host = hostComponent ?: run {
            notice("未检测到主程序，无法原生播放")
            return
        }
        val intent = Intent(ACTION_PLAY_SNIFFED).apply {
            component = host
            putExtra(EXTRA_STREAM_URL, stream.url)
            putExtra("extra_stream_urls", org.json.JSONArray(streams.map { it.url }).toString())
            putExtra("extra_stream_headers", org.json.JSONArray(streams.map {
                org.json.JSONObject().put("Referer", it.referer.ifBlank { currentUrl }).put("Origin", it.origin)
            }).toString())
            putExtra("extra_subtitles", org.json.JSONArray(subtitleUrls).toString())
            putExtra("extra_speed", domState.rate.toFloat())
            putExtra("extra_position_ms", domState.positionMs)
            putExtra(EXTRA_REFERER, stream.referer.ifBlank { currentUrl })
            putExtra(EXTRA_ORIGIN, stream.origin)
            putExtra(EXTRA_UA, stream.ua)
            putExtra(EXTRA_TITLE, pageTitle)
            putExtra(EXTRA_RETURN_URL, currentUrl)
            putExtra(EXTRA_RETURN_DESKTOP, desktopMode)
            putExtra("extra_return_position_ms", domState.positionMs)
        }
        runCatching { startActivity(intent) }
            .onSuccess {
                sendWebCmd("pause")
                releaseMemoryAndExit(250L)
            }
            .onFailure {
                notice("无法启动原生播放器")
            }
    }

    private var owner = 0L
    private var exiting = false
    private val lifecycleHandler = Handler(Looper.getMainLooper())
    private val releaseInBackground = Runnable {
        if (!isFinishing && activeActivity !== this && session != null) {
            releaseMemoryAndExit(0L, preserveTask = true)
        }
    }

    private fun releaseMemoryAndExit(delayMs: Long = 150L, preserveTask: Boolean = false) {
        if (exiting) return
        exiting = true
        lifecycleHandler.removeCallbacks(releaseInBackground)
        if (activeActivity === this) activeActivity = null
        root.removeCallbacks(barHide)
        root.removeCallbacks(enterWebFullscreen)
        root.removeCallbacks(pendingAutoTakeover)
        root.removeCallbacks(fullscreenTimeout)
        playlistPopup?.dismiss()
        playlistPopup = null
        toolsPopup?.dismiss()
        toolsPopup = null
        buttonHint?.dismiss()
        buttonHint = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching { geckoView.releaseSession() }
        runCatching {
            session?.setActive(false)
            session?.close()
        }
        session = null
        if (!preserveTask && !isFinishing) finish()
        if (owner != latestOwner) return
        if (delayMs > 0L) shutdownHandler.postDelayed(shutdown, delayMs) else shutdown.run()
    }

    private fun recoverSession(failed: GeckoSession, reason: String) {
        if (failed !== session || isFinishing || exiting) return
        failedSession = failed to reason
        if (activeActivity !== this) return
        failedSession = null
        if (recoveredSession || currentUrl.isEmpty()) {
            hostRequest("recoveryFailed", reason)
            hideLoading()
            setToolbarVisible(true)
            notice("网页进程已停止，请刷新网页", true)
            return
        }
        resetPageMediaState()
        openSession(currentUrl, recovery = true)
    }

    private fun handleLoadError(failed: GeckoSession, uri: String?, category: Int, code: Int) {
        if (failed !== session) return
        val nav = navigation ?: return
        when (nav.loadErrorAction(uri, resumed && activeActivity === this, isFinishing, exiting)) {
            GeckoLaunch.LoadAction.DEFER -> root.postDelayed({
                if (navigation === nav && failed === session) handleLoadError(failed, uri, category, code)
            }, 2000L)
            GeckoLaunch.LoadAction.RETRY -> {
                nav.retried = true
                hostRequest("loadSignal", "load_error_retry")
                openSession(nav.url, recovery = true, alreadyRetried = true)
                setToolbarVisible(false)
            }
            GeckoLaunch.LoadAction.FINAL -> {
                hostRequest("loadSignal", "load_error_final")
                navigating = false
                hideLoading()
                setToolbarVisible(true)
                notice(GeckoLaunch.loadErrorMessage(category, code), true)
            }
            GeckoLaunch.LoadAction.NONE -> Unit
        }
    }

    private fun openSession(requestedUrl: String, recovery: Boolean = false, alreadyRetried: Boolean = recovery) {
        val url = requestedUrl.ifEmpty { currentUrl }
        recoveredSession = recovery
        failedSession = null
        val previous = session
        val settings = GeckoSessionSettings.Builder()
            .usePrivateMode(false)
            .useTrackingProtection(true)
            .userAgentMode(
                if (desktopMode) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                else GeckoSessionSettings.USER_AGENT_MODE_MOBILE
            )
            .build()
        val next = GeckoSession(settings)
        next.permissionDelegate = object : GeckoSession.PermissionDelegate {
            override fun onContentPermissionRequest(
                session: GeckoSession,
                perm: GeckoSession.PermissionDelegate.ContentPermission
            ): GeckoResult<Int> {
                val allow = perm.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE ||
                    perm.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE ||
                    perm.permission == GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS
                return GeckoResult.fromValue(
                    if (allow) GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                    else GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
                )
            }
        }
        var pageLocationSeen = false
        next.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                if (session !== this@GeckoBrowserActivity.session) return
                if (url == "about:blank") return
                runOnUiThread {
                    if (session !== this@GeckoBrowserActivity.session) return@runOnUiThread
                    val existing = navigation
                    if (existing == null || existing.painted) {
                        if (existing != null && url.substringBefore('#') == existing.location.substringBefore('#')) return@runOnUiThread
                        val nav = beginNavigation(url)
                        nav.onStart(url)
                        pageLocationSeen = true
                        if (!navigating) resetPageMediaState()
                        navigating = true
                        showLoading()
                        armLoadWatchdog(nav)
                    } else if (existing.onStart(url)) {
                        pageLocationSeen = true
                        if (!navigating) resetPageMediaState()
                        navigating = true
                    }
                }
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                if (session !== this@GeckoBrowserActivity.session) return
                if (pageLocationSeen && navigation?.painted == true) runOnUiThread { hideLoading() }
                if (!navigating) return
                if (!pageLocationSeen && currentUrl.isNotBlank() && currentUrl != "about:blank") return
                navigating = false
                bindWebPage()
            }
        }
        next.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(session: GeckoSession, url: String?, perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>) {
                if (!url.isNullOrEmpty()) {
                    if (url == "about:blank") return
                    runOnUiThread {
                        if (session !== this@GeckoBrowserActivity.session) return@runOnUiThread
                        val existing = navigation
                        if (existing != null && !existing.painted && !existing.onLocation(url)) return@runOnUiThread
                        pageLocationSeen = true
                        if (!navigating && url.substringBefore('#') != currentUrl.substringBefore('#')) resetPageMediaState()
                        currentUrl = url
                        navigating = false
                        bindWebPage()
                        if (!addressInput.hasFocus()) addressInput.setText(url)
                        if (url != "about:blank") recordVisit(url)
                        refreshHostSettings(updateAuto = false)
                        updateBookmarkButton()
                        publishRemoteState()
                    }
                }
            }
            override fun onLoadError(session: GeckoSession, uri: String?, error: org.mozilla.geckoview.WebRequestError): GeckoResult<String>? {
                if (session === this@GeckoBrowserActivity.session) {
                    runOnUiThread { handleLoadError(session, uri, error.category, error.code) }
                }
                return null
            }
            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                if (session === this@GeckoBrowserActivity.session) this@GeckoBrowserActivity.canGoBack = canGoBack
            }
            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
                if (session === this@GeckoBrowserActivity.session) this@GeckoBrowserActivity.canGoForward = canGoForward
            }
        }
        next.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onFirstContentfulPaint(session: GeckoSession) {
                if (session === this@GeckoBrowserActivity.session) {
                    runOnUiThread {
                        if (session !== this@GeckoBrowserActivity.session) return@runOnUiThread
                        if (navigation?.onPaint() == true) hideLoading()
                    }
                }
            }
            override fun onCrash(session: GeckoSession) = recoverSession(session, "crash")
            override fun onKill(session: GeckoSession) = recoverSession(session, "killed")
            override fun onTitleChange(session: GeckoSession, title: String?) {
                if (!title.isNullOrBlank()) {
                    runOnUiThread {
                        if (session !== this@GeckoBrowserActivity.session) return@runOnUiThread
                        pageTitle = title.trim()
                        addressInput.hint = pageTitle
                        recordVisit(updateTitle = true)
                        publishRemoteState()
                    }
                }
            }
            override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
                runOnUiThread {
                    if (session !== this@GeckoBrowserActivity.session) return@runOnUiThread
                    this@GeckoBrowserActivity.fullScreen = fullScreen
                    autoFullscreenEpoch = pageEpoch
                    if (fullScreen) {
                        webVideoControllable = true
                        toolbar.visibility = View.GONE
                        cursor.visibility = View.GONE
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        sendWebCmd("startPoll")
                        showVideoBar()
                    } else if (!webFullScreen) {
                        webVideoControllable = false
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        cursor.visibility = if (directFocusMode) View.GONE else View.VISIBLE
                        if (!directFocusMode) cursor.bringToFront()
                        hideVideoBar()
                        sendWebCmd("stopPoll")
                    }
                }
            }
        }
        val opened = runCatching {
            next.open(runtime(this))
            if (geckoView.session != null) geckoView.releaseSession()
            geckoView.coverUntilFirstPaint(0xff22262d.toInt())
            geckoView.setSession(next)
            next.setActive(activeActivity === this)
        }
        if (opened.isFailure) {
            runCatching { next.close() }
            if (previous != null && geckoView.session !== previous) runCatching {
                if (geckoView.session != null) geckoView.releaseSession()
                geckoView.setSession(previous)
            }
            runOnUiThread { hideLoading() }
            notice("浏览引擎启动失败，请重试或切回系统浏览器", true)
            return
        }
        session = next
        canGoBack = false
        canGoForward = false
        runCatching { previous?.close() }
        if (url.isNotEmpty()) {
            navigating = true
            val nav = beginNavigation(url, alreadyRetried)
            currentUrl = url
            addressInput.setText(url)
            showLoading()
            next.loadUri(url)
            armLoadWatchdog(nav)
        } else {
            runOnUiThread {
                hideLoading()
                setToolbarVisible(true)
            }
        }
    }

    override fun onBackPressed() {
        root.removeCallbacks(enterWebFullscreen)
        root.removeCallbacks(pendingAutoTakeover)
        when {
            playlistPopup?.isShowing == true -> {
                playlistPopup?.dismiss()
                playlistPopup = null
            }
            toolsPopup?.isShowing == true -> toolsPopup?.dismiss()
            fullscreenPending -> setWebFullScreen(false)
            speedRow != null -> {
                closeSpeedRow()
                showVideoBar()
            }
            seekEditing -> {
                seekEditing = false
                barSeek?.isActivated = false
                showVideoBar()
            }
            webFullScreen -> setWebFullScreen(false)
            fullScreen -> exitNativeFullscreen()
            toolbar.visibility == View.VISIBLE -> setToolbarVisible(false)
            canGoBack -> session?.goBack()
            else -> releaseMemoryAndExit(150L)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            swallowVideoTouch = false
            if (isVideoFullscreen) {
                val bar = videoBarView
                val overControls = containsVideoControls(ev.rawX, ev.rawY)
                if (bar != null && bar.visibility == View.VISIBLE) {
                    if (overControls) showVideoBar() else hideVideoBar()
                } else {
                    showVideoBar()
                }
                if (!overControls) {
                    swallowVideoTouch = true
                    return true
                }
            }
            if (!isVideoFullscreen && webVideoControllable && videoBarView?.visibility == View.VISIBLE) {
                if (containsVideoControls(ev.rawX, ev.rawY)) showVideoBar() else hideVideoBar()
            }
            swipeStartY = ev.y
            swipeOnPage = !isVideoFullscreen && (toolbar.visibility != View.VISIBLE || ev.y > toolbar.bottom)
        } else if (swallowVideoTouch) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                swallowVideoTouch = false
            }
            return true
        } else if (ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            swipeOnPage = false
        } else if (ev.actionMasked == MotionEvent.ACTION_MOVE && swipeOnPage) {
            if (ev.y - swipeStartY < -dp(20)) {
                setToolbarVisible(false)
                swipeOnPage = false
            } else if (ev.y - swipeStartY > dp(20) && swipeStartY < dp(48)) {
                setToolbarVisible(true)
                swipeOnPage = false
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if(com.tvbridge.browserui.RemotePress.shared.consume(event))return true
        if (event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY || event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                activateDetectedVideo()
            }
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (isVideoControllable) {
                    if (videoBarView?.visibility == View.VISIBLE) hideVideoBar() else showVideoBar()
                } else {
                    setToolbarVisible(toolbar.visibility != View.VISIBLE)
                }
            }
            return true
        }
        if (speedRow != null && event.keyCode in intArrayOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) {
            return speedRow!!.handleKey(event)
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                onBackPressed()
            }
            return true
        }
        if (toolbar.visibility == View.VISIBLE) {
            if (!directFocusMode && !addressInput.hasFocus() && event.keyCode in DPAD_KEYS) {
                if (event.action == KeyEvent.ACTION_DOWN) moveLocalPointer(event.keyCode, event.repeatCount)
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (event.action == KeyEvent.ACTION_DOWN) setToolbarVisible(false)
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (isVideoControllable && event.keyCode in DPAD_KEYS) {
            if (videoBarView?.visibility != View.VISIBLE) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val select = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER
                    if (!isVideoFullscreen || directFocusMode || (select && !cursor.awake)) showVideoBar()
                    else moveLocalPointer(event.keyCode, event.repeatCount)
                }
                return true
            }
            root.removeCallbacks(barHide)
            if (speedRow == null) root.postDelayed(barHide, BAR_AUTO_HIDE_MS)
            return super.dispatchKeyEvent(event)
        }
        if (event.keyCode in DPAD_KEYS) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val bridge = pointer
                if (bridge != null) {
                    val key = event.keyCode
                    val repeat = event.repeatCount
                    val step = if (repeat > 6) 28f else 12f
                    val reply = object : ResultReceiver(Handler(Looper.getMainLooper())) {
                        override fun onReceiveResult(code: Int, data: Bundle?) {
                            if (isFinishing || toolbar.visibility == View.VISIBLE) return
                            if (code == 1 && data != null) {
                                cursor.visibility = View.GONE
                                val origin = IntArray(2)
                                root.getLocationOnScreen(origin)
                                val x = (data.getInt("x") - origin[0]).toFloat()
                                val y = (data.getInt("y") - origin[1]).toFloat()
                                if ((key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER) && repeat == 0) tapGecko(x, y)
                            } else handlePageKey(key, repeat)
                        }
                    }
                    bridge.send(0, Bundle().apply {
                        putFloat("dx", if (key == KeyEvent.KEYCODE_DPAD_LEFT) -step else if (key == KeyEvent.KEYCODE_DPAD_RIGHT) step else 0f)
                        putFloat("dy", if (key == KeyEvent.KEYCODE_DPAD_UP) -step else if (key == KeyEvent.KEYCODE_DPAD_DOWN) step else 0f)
                        val parcel = Parcel.obtain()
                        try {
                            reply.writeToParcel(parcel, 0)
                            parcel.setDataPosition(0)
                            putParcelable("reply", ResultReceiver.CREATOR.createFromParcel(parcel))
                        } finally {
                            parcel.recycle()
                        }
                    })
                } else handlePageKey(event.keyCode, event.repeatCount)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handlePageKey(key: Int, repeat: Int) {
        if (directFocusMode) {
            cursor.visibility = View.GONE
            if (repeat == 0 || key !in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) {
                sendWebPayload(JSONObject().put("cmd", "focusKey").put("key", key))
            }
        } else moveLocalPointer(key, repeat)
    }

    private fun moveLocalPointer(key: Int, repeat: Int) {
        cursor.visibility = View.VISIBLE
        cursor.wake()
        if (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER) {
            if (repeat == 0) clickLocalPointer()
        } else {
            val step = (if (repeat > 6) 28f else 12f) * resources.displayMetrics.density
            cursor.bringToFront()
            val edge = cursor.move(key, step)
            if (toolbar.visibility == View.VISIBLE && key == KeyEvent.KEYCODE_DPAD_DOWN && cursor.cy > toolbar.bottom) {
                setToolbarVisible(false)
            } else if (!isVideoFullscreen && toolbar.visibility != View.VISIBLE && edge != 0f) {
                scrollGecko(cursor.cx, cursor.cy, edge)
            }
        }
    }

    private fun clickLocalPointer() {
        cursor.visibility = View.VISIBLE
        cursor.moveBy(0f, 0f)
        val popup = listPopupWindow
        val list = listPopupView
        if (popup?.isShowing == true && list != null) {
            val origin = IntArray(2)
            root.getLocationOnScreen(origin)
            val loc = IntArray(2)
            list.getLocationOnScreen(loc)
            val x = cursor.cx + origin[0] - loc[0]
            val y = cursor.cy + origin[1] - loc[1]
            if (x < 0f || y < 0f || x >= list.width || y >= list.height) {
                popup.dismiss()
            } else {
                val now = SystemClock.uptimeMillis()
                for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(now, now + if (action == MotionEvent.ACTION_UP) 40 else 0, action, x, y, 0)
                    try {
                        list.dispatchTouchEvent(event)
                    } finally {
                        event.recycle()
                    }
                }
            }
            return
        }
        val speed = speedRow
        if (speed != null && speed.visibility == View.VISIBLE) {
            val origin = IntArray(2)
            root.getLocationOnScreen(origin)
            val loc = IntArray(2)
            speed.getLocationOnScreen(loc)
            val x = cursor.cx + origin[0] - loc[0]
            val y = cursor.cy + origin[1] - loc[1]
            if (x < 0f || y < 0f || x >= speed.width || y >= speed.height) {
                closeSpeedRow()
            } else {
                val now = SystemClock.uptimeMillis()
                for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(now, now + if (action == MotionEvent.ACTION_UP) 40 else 0, action, x, y, 0)
                    try {
                        speed.dispatchTouchEvent(event)
                    } finally {
                        event.recycle()
                    }
                }
            }
            return
        }
        val onToolbar = toolbar.visibility == View.VISIBLE && cursor.cy in toolbar.top.toFloat()..toolbar.bottom.toFloat()
        val origin = IntArray(2)
        root.getLocationOnScreen(origin)
        val onVideoBar = isVideoControllable && containsVideoControls(cursor.cx + origin[0], cursor.cy + origin[1])
        if (onToolbar || onVideoBar) {
            if (onVideoBar) showVideoBar()
            tapGecko(cursor.cx, cursor.cy, root)
        } else {
            tapGecko(cursor.cx, cursor.cy)
        }
    }

    private fun tapGecko(x: Float, y: Float, target: View = geckoView) {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(now, now + 24, MotionEvent.ACTION_UP, x, y, 0)
        target.dispatchTouchEvent(down)
        target.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    private fun scrollGecko(x: Float, y: Float, vScroll: Float) {
        val now = SystemClock.uptimeMillis()
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x; this.y = y; setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll)
        })
        val ev = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        geckoView.dispatchGenericMotionEvent(ev)
        ev.recycle()
    }

    private val remoteReceiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
        override fun onReceiveResult(code: Int, data: Bundle?) {
            if (activeActivity !== this@GeckoBrowserActivity || isFinishing || data == null) return
            val value = data.getString("value").orEmpty()
            if (data.getString("command") in setOf("browserInspect", "browserChooseVideo", "browserChooseItem", "browserPageTools", "browserPlaylist", "browserSpeed", "browserLoop")) clearAddressFocus()
            when (data.getString("command")) {
                "browserOpen" -> setToolbarVisible(true)
                "browserHome" -> { setToolbarVisible(true); showSavedPages(toolbar.getChildAt(2), false) }
                "home" -> releaseMemoryAndExit(150L)
                "browserNavigate" -> navigateInput(value)
                "browserReload" -> { resetPageMediaState(); reloadPage() }
                "browserBack", "back" -> onBackPressed()
                "browserForward" -> if (canGoForward) session?.goForward()
                "browserBookmark" -> toggleBookmark()
                "browserPageTools" -> { setToolbarVisible(true); showToolsMenu(toolbar.getChildAt(toolbar.childCount - 1)) }
                "browserPlaylist" -> {
                    val button = playlistButton
                    if (isVideoControllable && button != null) {
                        showVideoBar()
                        requestPlaylist(button)
                    } else {
                        setToolbarVisible(true)
                        requestPlaylist(toolbar.getChildAt(toolbar.childCount - 1))
                    }
                }
                "browserDesktopUa" -> { desktopMode = !desktopMode; resetPageMediaState(); openSession(currentUrl) }
                "browserPlay" -> activateDetectedVideo()
                "browserFullscreen" -> if (isVideoFullscreen) onBackPressed() else setWebFullScreen(true)
                "browserStop" -> if (isVideoFullscreen) onBackPressed() else if (webVideoControllable) stopWebVideo()
                "browserToggle" -> { sendWebCmd("togglePlay"); if (isVideoControllable) showVideoBar() }
                "browserRewind" -> seekVideoBy(-10_000L)
                "browserFastForward" -> seekVideoBy(10_000L)
                "browserFit" -> sendWebCmd("fitWidth")
                "browserOriginal" -> sendWebCmd("originalScale")
                "browserInspect" -> {
                    remoteInspect = true
                    remoteDiscovery = JSONObject().put("phase", "scanning")
                    publishRemoteState()
                    sendWebCmd("scanPlaylist")
                }
                "browserClearSelection" -> {
                    remoteInspect = false
                    remoteDiscovery = JSONObject()
                    publishRemoteState()
                }
                "browserChooseItem", "browserChooseVideo" -> {
                    val selected = runCatching { JSONObject(value) }.getOrNull() ?: return
                    if (selected.optInt("revision", -1) != pageEpoch) return
                    sendWebPayload(JSONObject().put("cmd", "activatePlaylist")
                        .put("id", selected.optInt("id", -1)).put("label", selected.optString("label")))
                }
                "browserSeek" -> value.toLongOrNull()?.let(::seekVideoTo)
                "browserSpeed" -> value.toFloatOrNull()?.takeIf { it in videoSpeeds }?.let(::setVideoSpeed)
                "browserLoop" -> toggleLoop()
                "browserTouchClick" -> clickLocalPointer()
                "browserTouchMove", "browserTouchScroll" -> {
                    val parts = value.split(',', limit = 2)
                    val dx = parts.getOrNull(0)?.toFloatOrNull()
                    val dy = parts.getOrNull(1)?.toFloatOrNull()
                    if (dx != null && dy != null && dx.isFinite() && dy.isFinite()) {
                        if (data.getString("command") == "browserTouchScroll") {
                            if (listPopupWindow?.isShowing != true && speedRow == null) scrollGecko(cursor.cx, cursor.cy, -dy / 40f)
                        }
                        else {
                            cursor.visibility = View.VISIBLE
                            cursor.moveBy(dx, dy)
                        }
                    }
                }
                "browserSettingsChanged" -> refreshHostSettings()
                "inputText" -> if (addressInput.hasFocus()) addressInput.append(value.take(2000))
                else -> {
                    val key = when (data.getString("command")) {
                        "up" -> KeyEvent.KEYCODE_DPAD_UP
                        "down" -> KeyEvent.KEYCODE_DPAD_DOWN
                        "left" -> KeyEvent.KEYCODE_DPAD_LEFT
                        "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
                        "ok" -> KeyEvent.KEYCODE_DPAD_CENTER
                        "menu" -> KeyEvent.KEYCODE_MENU
                        else -> return
                    }
                    val popup = listPopupWindow?.takeIf { it.isShowing }?.contentView
                    if (popup != null) {
                        popup.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
                        popup.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
                    } else {
                        dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
                        dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
                    }
                }
            }
        }
    }

    private fun sendSiteFilter() {
        val site = android.net.Uri.parse(currentUrl).host.orEmpty().lowercase(java.util.Locale.ROOT)
        sendWebPayload(JSONObject().put("cmd", "siteFilter").put("site", site)
            .put("enabled", siteFilter).put("hosts", org.json.JSONArray(blockedHosts)))
    }

    private fun refreshHostSettings(updateAuto: Boolean = true) {
        val url = currentUrl
        hostRequest("settings", url) {
            searchEngine = it.getString("engine") ?: "bing"
            addressInput.hint = "网址或关键词 · ${engines[searchEngine]}"
            if (updateAuto) autoTakeoverEnabled = it.getBoolean("autoFullscreen")
            directFocusMode = it.getBoolean("directFocus")
            playbackNative = it.getBoolean("playbackNative")
            if (url == currentUrl) {
                siteFilter = it.getBoolean("siteFilter")
                blockedHosts = it.getStringArrayList("blockedHosts").orEmpty()
                sendSiteFilter()
            }
        }
    }

    private fun publishRemoteState() {
        if (activeActivity !== this) return
        val state = JSONObject()
            .put("phase", when { !domState.hasVideo -> "idle"; domState.paused -> "paused"; else -> "playing" })
            .put("title", pageTitle.take(120)).put("url", currentUrl.take(2000))
            .put("pageOpen", currentUrl.isNotEmpty()).put("discovery", remoteDiscovery)
            .put("position", domState.positionMs).put("duration", domState.durationMs)
            .put("seekable", domState.durationMs > 0).put("fullscreen", isVideoFullscreen)
            .put("desktop", desktopMode).put("speed", domState.rate.toDouble()).put("loop", domState.loop)
        pointer?.send(0, Bundle().apply { putString("operation", "state"); putString("state", state.toString()) })
    }

    private val remoteHeartbeat = object : Runnable {
        override fun run() {
            if (activeActivity !== this@GeckoBrowserActivity) return
            publishRemoteState()
            root.postDelayed(this, 4000L)
        }
    }

    private fun attachRemote() {
        pointer?.send(0, Bundle().apply {
            putString("operation", "attach")
            putParcelable("endpoint", parcelReceiver(remoteReceiver))
        })
        root.removeCallbacks(remoteHeartbeat)
        remoteHeartbeat.run()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
        root.removeCallbacks(remoteHeartbeat)
        pointer?.send(0, Bundle().apply { putString("operation", "detach") })
        if (fullscreenPending) setWebFullScreen(false, markAutoConsumed = false)
        cancelPendingUi()
        if (activeActivity === this) activeActivity = null
        session?.setActive(false)
    }

    override fun onStop() {
        super.onStop()
        if (!isFinishing && !exiting && session != null) {
            lifecycleHandler.removeCallbacks(releaseInBackground)
            lifecycleHandler.postDelayed(releaseInBackground, 60_000L)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(EXTRA_URL, currentUrl)
        outState.putBoolean(EXTRA_DESKTOP, desktopMode)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        lifecycleHandler.removeCallbacks(releaseInBackground)
        shutdownHandler.removeCallbacks(shutdown)
        if (owner != latestOwner) owner = ++latestOwner
        activeActivity = this
        attachRemote()
        refreshHostSettings(updateAuto = false)
        updateBookmarkButton()
        failedSession?.let { (session, reason) -> recoverSession(session, reason) }
        if (GeckoLaunch.resumeReattaches(session?.isOpen == true, session != null && geckoView.session === session)) reattachSession()
        if (GeckoLaunch.resumeNeedsSession(session?.isOpen == true, session != null && geckoView.session === session, currentUrl) && !isFinishing) {
            exiting = false
            openSession(currentUrl)
        } else if (addressInput.text.isEmpty() && currentUrl.isNotEmpty()) {
            addressInput.setText(currentUrl)
        }
        session?.setActive(true)
    }

    private fun cancelPendingUi() {
        cancelHandoff()
        playlistPopup?.dismiss()
        playlistPopup = null
        toolsPopup?.dismiss()
        root.removeCallbacks(enterWebFullscreen)
        root.removeCallbacks(pendingAutoTakeover)
        root.removeCallbacks(barHide)
        root.removeCallbacks(fullscreenTimeout)
        fullscreenPending = false
    }

    override fun onDestroy() {
        cancelPendingUi()
        lifecycleHandler.removeCallbacks(releaseInBackground)
        val closing = isFinishing
        if (activeActivity === this) activeActivity = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching { geckoView.releaseSession() }
        runCatching {
            session?.setActive(false)
            session?.close()
        }
        session = null
        super.onDestroy()
        if (closing && !exiting && owner == latestOwner) {
            exiting = true
            shutdown.run()
        }
    }
}
