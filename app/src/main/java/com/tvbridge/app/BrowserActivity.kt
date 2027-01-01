package com.tvbridge.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewRenderProcess
import android.webkit.WebViewRenderProcessClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.media3.common.util.UnstableApi
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

@androidx.annotation.OptIn(UnstableApi::class)
class BrowserActivity : Activity() {
    companion object {
        @Volatile var active: BrowserActivity? = null
            private set

        private val DPAD_KEYS = setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)
        private val OK_KEYS = setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)
        private const val VIEWPORT_ZOOM_JS =
            "(function(){var m=document.querySelector('meta[name=\"viewport\"]');if(!m){m=document.createElement('meta');m.name='viewport';m.content='width=1280';document.head.appendChild(m)}var c=(m.content||'').split(',').filter(function(v){return !/^\\s*(minimum-scale|maximum-scale|user-scalable)\\s*=/i.test(v)});c.push('minimum-scale=0.25','maximum-scale=5','user-scalable=yes');m.content=c.join(',');})();"
    }

    private lateinit var root: FrameLayout
    @Volatile private var webInstance: WebView? = null
    private var earlySniffRegistered = false
    @Volatile private var directFocusMode = false
    @Volatile private var siteFilterActive = false
    @Volatile private var siteFilterPage = ""
    private val web: WebView get() = checkNotNull(webInstance)
    private lateinit var cursor: BrowserCursorOverlay
    private lateinit var videoController: BrowserVideoController
    private lateinit var pageTools: BrowserPageTools
    private lateinit var toolbar: LinearLayout
    private lateinit var address: EditText
    private lateinit var progress: ProgressBar
    private lateinit var homepage: ScrollView
    private lateinit var homeContent: LinearLayout
    private lateinit var bookmarkButton: ToolbarButton
    private lateinit var playButton: ToolbarButton
    private lateinit var toolsButton: ToolbarButton
    private lateinit var historyButton: ToolbarButton

    private val sniffer = BrowserVideoSniffer()
    private val stores by lazy { BrowserStores(this) }

    private var editingAddress = false
    private var toolsCollapsed = false
    @Volatile private var desktop = true
    @Volatile private var remotePageOpen = false
    private val dropdown = BrowserDropdown()
    private var destroyed = false
    private var swipeStartY = 0f
    private var swipeOnPage = false
    private var scrolledAwayFromTop = false
    private var buttonHint: PopupWindow? = null
    private var bookmarkLayoutWidth = 0
    @Volatile private var currentPageUrl = ""
    private var lastSniffedCount = 0
    private var parkedHistory: Bundle? = null
    private var parkedHistoryIndex = 0
    private var parkedHistorySize = 0
    private var restorePageAfterGecko = false
    private var pageEpoch = 0
    private var pendingManualZoom = false
    private val zoomPreferences by lazy { getSharedPreferences("browser-page-zoom", MODE_PRIVATE) }
    private var fitTask: Runnable? = null
    private var autoFullscreenTask: Runnable? = null
    private var autoFullscreenEpoch = -1
    private var observedAutoFullscreen = false
    private var cancelMediaPermission:((Boolean)->Unit)?=null
    private var mediaPermissionToken:Any?=null
    private var unresponsiveTask:Runnable?=null
    private fun cancelUnresponsiveCheck(){unresponsiveTask?.let(root::removeCallbacks);unresponsiveTask=null}

    fun remotePlaybackState(): String {
        val state = runCatching { org.json.JSONObject(if (::videoController.isInitialized) videoController.playbackState else "{}") }.getOrElse { org.json.JSONObject() }
        return state.put("desktop", desktop).put("pageOpen", remotePageOpen).put("settings", stores.settings.snapshot())
            .put("history", stores.history.toJson())
            .put("discovery", org.json.JSONObject(if (::pageTools.isInitialized) pageTools.remoteSnapshot else "{}")).toString()
    }

    fun playDetectedVideo(done: (Boolean) -> Unit) {
        if (!::videoController.isInitialized) {
            done(false)
            return
        }
        if (stores.settings.playbackNative() && videoController.mode == BrowserVideoController.Mode.NONE) {
            videoController.switchToNativePlayback()
            done(true)
            return
        }
        videoController.playDetectedVideo(done)
    }

    private val toolbarMetrics by lazy { com.tvbridge.browserui.BrowserToolbarMetrics(this) }
    private fun toolbarPx(size: Int) = toolbarMetrics.px(size)

    private fun dp(n: Int) = (resources.displayMetrics.density * n).toInt()

    private fun pageScrolled(y: Int, oldY: Int) {
        if (videoController.mode == BrowserVideoController.Mode.CUSTOM || !::homepage.isInitialized) return
        if (y >= dp(24)) {
            scrolledAwayFromTop = true
            if (y > oldY) setToolsCollapsed(true)
        } else if (y <= 0 && scrolledAwayFromTop) {
            scrolledAwayFromTop = false
            setToolsCollapsed(false)
        }
    }

    private fun setToolsCollapsed(collapsed: Boolean) {
        if (toolsCollapsed == collapsed || videoController.mode == BrowserVideoController.Mode.CUSTOM) return
        toolsCollapsed = collapsed
        if (collapsed && address.hasFocus()) finishAddressEditing()
        toolbar.visibility = if (collapsed) View.GONE else View.VISIBLE
        updateInsets()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        ApkInstaller.of(this).restore(state)
        observedAutoFullscreen = stores.settings.autoFullscreen()
        restorePageAfterGecko = state?.getBoolean("one.restorePageAfterGecko", false) == true
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        window.decorView.systemUiVisibility = 5894 or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        root = FrameLayout(this).apply {
            background = GlassUi.backdrop(this)
            isFocusableInTouchMode = true
        }
        setContentView(root)
        desktop = getPreferences(0).getBoolean("desktop", true)

        cursor = BrowserCursorOverlay(this, dropdown, root, object : BrowserCursorOverlay.Host {
            override val webView: WebView get() = web
            override val toolbar: View get() = this@BrowserActivity.toolbar
            override val homepage: ScrollView get() = this@BrowserActivity.homepage
            override val address: EditText get() = this@BrowserActivity.address
            override val hasCustomVideo: Boolean get() = videoController.mode == BrowserVideoController.Mode.CUSTOM
            override val videoBarView: View? get() = videoController.videoBarView
            override val speedRowView: View? get() = videoController.speedRowView
            override val videoActive: Boolean get() = videoController.isVideoActive
            override fun closeSpeedRow() = videoController.closeSpeedRow()
            override fun onVideoTap(x: Float, y: Float) = videoController.handleTouchDown(x, y)
            override fun isHomepageVisible(): Boolean = this@BrowserActivity::homepage.isInitialized && homepage.visibility == View.VISIBLE
        })
        root.addView(cursor, FrameLayout.LayoutParams(-1, -1))
        dropdown.visibilityListener = { showing ->
            if (showing) cursor.screenPosition()?.let { dropdown.moveDot(it.first, it.second) }
        }

        videoController = BrowserVideoController(this, dropdown, root, sniffer, object : BrowserVideoController.Host {
            override val page: WebView? get() = webInstance
            override val webView: WebView get() = web
            override val toolbar: View get() = this@BrowserActivity.toolbar
            override val cursor: View get() = this@BrowserActivity.cursor
            override fun isHomepageVisible(): Boolean = ::homepage.isInitialized && homepage.visibility == View.VISIBLE
            override fun isDesktopMode(): Boolean = desktop
            override fun isToolsCollapsed(): Boolean = toolsCollapsed
            override fun isDestroyed(): Boolean = destroyed
            override fun isActive(): Boolean = active === this@BrowserActivity
            override fun showTools(show: Boolean) = this@BrowserActivity.showTools(show)
            override fun onVideoAvailabilityChanged(sniffedCount: Int) = updateVideoAvailability(sniffedCount)
            override fun showPageTools(anchor: View) = pageTools.playlist(anchor)
            override fun selectPageVideo() = playDetectedVideo {}
        })
        pageTools = BrowserPageTools(this, dropdown, object : BrowserPageTools.Host {
            override val page: WebView get() = web
            override fun valid() = !destroyed && webInstance != null && active === this@BrowserActivity && ::homepage.isInitialized && homepage.visibility != View.VISIBLE
            override fun playSelectedVideo() {
            if (stores.settings.playbackNative()) videoController.switchToNativePlayback(auto = true)
            else videoController.playSelectedWebVideo()
        }
            override fun switchPlaybackMode(native: Boolean) {
                if (native && !videoController.isNativePlaying && videoController.isVideoControllable) videoController.switchToNativePlayback()
                else if (!native && videoController.isNativePlaying) videoController.switchToWebPlayback()
            }
            override fun beforePageAction() {
                clearAddressFocus()
                if (videoController.mode == BrowserVideoController.Mode.PAGE) videoController.exitVideo()
                sniffer.clear()
                updateVideoAvailability(0)
            }
            override fun pageActionFinished() {
                if (!videoController.isVideoActive) showTools(false)
                schedulePageScale()
                autoFullscreenEpoch = -1
                scheduleAutoFullscreen()
            }
            override fun fitPage() = fitPageWidth()
            override fun originalScale() = originalPageScale()
            override fun desktopMode() = desktop
            override fun setDesktopMode(value: Boolean) = this@BrowserActivity.setDesktopMode(value)
            override fun settingsChanged() = onBrowserSettingsChanged()
            override fun openGeckoPage() = launchGeckoPage(web.url.orEmpty())
        })
        sniffer.onSniffed = { _, _, total ->
            AppThreads.main.post {
                if (!destroyed && ::videoController.isInitialized) {
                    videoController.onSniffedMedia(total)
                    scheduleAutoFullscreen()
                }
            }
        }

        buildToolbar()
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        root.addView(progress, FrameLayout.LayoutParams(-1, dp(3), Gravity.TOP))

        homeContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(28))
        }
        homepage = object : ScrollView(this) {
            override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
                super.onScrollChanged(l, t, oldl, oldt)
                pageScrolled(t, oldt)
            }
        }.apply {
            isFillViewport = true
            background = GlassUi.backdrop(this)
            addView(homeContent)
        }
        val insertIndex = root.indexOfChild(toolbar).coerceAtLeast(0)
        root.addView(homepage, insertIndex, FrameLayout.LayoutParams(-1, -1))
        homeContent.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = right - left - homeContent.paddingLeft - homeContent.paddingRight
            if (width > 0 && width != bookmarkLayoutWidth) renderBookmarks()
        }
        cursor.bringToFront()
        toolbar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateInsets()
            cursor.placeAtAddress()
        }
        address.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> cursor.placeAtAddress() }

        if (state?.getBundle("one.parkedHistory") != null) {
            parkedHistory = state.getBundle("one.parkedHistory")
            parkedHistoryIndex = state.getInt("one.parkedHistoryIndex")
            parkedHistorySize = state.getInt("one.parkedHistorySize")
            showHomepage()
        } else if (state != null && restorePageState(state)) {
            homepage.visibility = View.GONE
            remotePageOpen = true
            currentPageUrl = web.url.orEmpty()
            updateBookmarkButton()
            showTools(false)
        } else {
            showHomepage()
        }
        if (showGeckoManagement(intent)) return
        if (!handleExternalTakeover(intent) && state == null) intent.getStringExtra("address")?.let(::navigate)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (showGeckoManagement(intent)) return
        if (!handleExternalTakeover(intent)) intent.getStringExtra("address")?.let(::navigate)
    }

    private fun showGeckoManagement(intent: android.content.Intent): Boolean {
        if (!intent.getBooleanExtra("manage_gecko_plugin", false)) return false
        intent.removeExtra("manage_gecko_plugin")
        showTools(true)
        toolsButton.post { if (!isFinishing && toolsButton.isShown) pageTools.geckoMenu(toolsButton) }
        return true
    }

    private fun handleExternalTakeover(intent: android.content.Intent?): Boolean {
        if (intent?.action != GeckoPluginBridge.ACTION_PLAY_SNIFFED) return false
        restorePageAfterGecko = false
        val streamUrl = intent.getStringExtra(GeckoPluginBridge.EXTRA_STREAM_URL)?.trim().orEmpty()
        if (!streamUrl.startsWith("http://", true) && !streamUrl.startsWith("https://", true)) return false
        val headers = LinkedHashMap<String, String>()
        val referer = intent.getStringExtra(GeckoPluginBridge.EXTRA_REFERER)?.trim().orEmpty()
        val origin = intent.getStringExtra(GeckoPluginBridge.EXTRA_ORIGIN)?.trim().orEmpty()
        val ua = intent.getStringExtra(GeckoPluginBridge.EXTRA_UA)?.trim().orEmpty()
        val returnUrl = intent.getStringExtra(GeckoPluginBridge.EXTRA_RETURN_URL)?.trim().orEmpty()
        val returnDesktop = intent.getBooleanExtra(GeckoPluginBridge.EXTRA_RETURN_DESKTOP, true)
        android.util.Log.i("OneTakeover", "handoff received package=$packageName")
        if (referer.isNotEmpty()) headers["Referer"] = referer
        if (origin.isNotEmpty()) headers["Origin"] = origin
        homepage.visibility = View.GONE
        toolbar.visibility = View.GONE
        cursor.visibility = View.GONE
        active = this
        root.post {
            if (!destroyed) {
                val streamUrls = runCatching { org.json.JSONArray(intent.getStringExtra("extra_stream_urls").orEmpty()).let { arr -> (0 until arr.length()).map { arr.optString(it) } } }.getOrDefault(listOf(streamUrl))
                val perStream = runCatching { org.json.JSONArray(intent.getStringExtra("extra_stream_headers")) }.getOrNull()
                val subtitles = runCatching { org.json.JSONArray(intent.getStringExtra("extra_subtitles")) }.getOrNull()
                videoController.playExternalStreams(
                    speed = intent.getFloatExtra("extra_speed", 1f),
                    subtitles = List(minOf(4, subtitles?.length() ?: 0)) { subtitles!!.optString(it) },
                    streamHeaders = perStream,
                    urls = streamUrls.ifEmpty { listOf(streamUrl) },
                    seekToMs = intent.getLongExtra("extra_position_ms", 0L),
                    headers = headers,
                    userAgent = ua.ifEmpty { null },
                    referer = referer.ifEmpty { null },
                    onExit = { didRender ->
                        if (!destroyed) {
                            if (!didRender && returnUrl.isNotEmpty()) {
                                NativeUi.notice(this, "原生播放失败，正在返回网页")
                                val resumeMs = intent.getLongExtra("extra_return_position_ms", 0L)
                                if (GeckoPluginBridge.launch(this, returnUrl, returnDesktop, autoTakeover = false, resumePositionMs = resumeMs)) {
                                    finish()
                                } else {
                                    homepage.visibility = View.GONE
                                    navigate(returnUrl)
                                }
                            } else {
                                finish()
                            }
                        }
                    }
                )
            }
        }
        return true
    }

    private fun updateVideoAvailability(sniffedCount: Int) {
        lastSniffedCount = sniffedCount
        val onPage = ::homepage.isInitialized && homepage.visibility != View.VISIBLE
        if (::playButton.isInitialized) {
            playButton.isEnabled = onPage
            playButton.alpha = if (onPage) 1f else 0.5f
            playButton.contentDescription = "全屏播放"
            playButton.invalidate()
        }
    }

    private fun buildToolbar() {
        toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(toolbarPx(10), toolbarPx(8), toolbarPx(10), toolbarPx(8))
            background = PlaybackChrome.panel(this, top = true)
        }
        address = object:TvEditText(this){
            override fun onKeyPreIme(keyCode:Int,event:KeyEvent):Boolean{
                if(keyCode==KeyEvent.KEYCODE_BACK&&hasFocus()){
                    if(event.action==KeyEvent.ACTION_UP&&!event.isCanceled){
                        finishAddressEditing()
                    }
                    return true
                }
                return super.onKeyPreIme(keyCode,event)
            }
        }.apply {
            setSingleLine()
            hint = "网址或关键词 · ${BrowserNavigation.engines[stores.settings.engine()]}"
            NativeUi.textSize(this, 30f)
            minWidth = 0
            minimumWidth = 0
            setHorizontallyScrolling(true)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setTextColor(Color.WHITE)
            setHintTextColor(0xffe0e5ea.toInt())
            setSelectAllOnFocus(true)
            isFocusableInTouchMode = false
            setOnClickListener {
                if (!hasFocus()) {
                    requestFocusFromTouch()
                    selectAll()
                    (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                        .showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                }
            }
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(toolbarPx(16), 0, toolbarPx(16), 0)
            setOnEditorActionListener { _, action, event ->
                if (action == EditorInfo.IME_ACTION_GO || action == EditorInfo.IME_ACTION_SEARCH ||
                    event?.let { it.keyCode == KeyEvent.KEYCODE_ENTER && it.action == KeyEvent.ACTION_UP } == true) {
                    navigate(text.toString())
                    true
                } else false
            }
        }
        addButton(toolbar, "返回") { finish() }
        val addressGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumWidth = 0
            background = PlaybackChrome.buttonBackground(this, 24f, activateAsFocused = true)
        }
        toolbar.addView(addressGroup, LinearLayout.LayoutParams(0, toolbarPx(40), 1f).apply { setMargins(toolbarPx(2), 0, toolbarPx(2), 0) })
        addressGroup.addView(address, LinearLayout.LayoutParams(0, toolbarPx(40), 1f))
        val search = addButton(addressGroup, "打开") { navigate(address.text.toString()) }
        search.layoutParams = LinearLayout.LayoutParams(toolbarPx(36), toolbarPx(40))
        search.setPadding(toolbarPx(8), toolbarPx(6), toolbarPx(8), toolbarPx(6))
        search.background = ColorDrawable(Color.TRANSPARENT)
        address.onFocusChangeListener = View.OnFocusChangeListener { _, focused ->
            editingAddress = focused
            addressGroup.isActivated = focused || search.hasFocus()
        }
        search.onFocusChangeListener = View.OnFocusChangeListener { _, focused ->
            addressGroup.isActivated = focused || address.hasFocus()
        }
        addButton(toolbar, "主页") { showHomepage() }
        playButton = addButton(toolbar, "全屏播放") {
            if (homepage.visibility != View.VISIBLE) {
                playDetectedVideo { ok ->
                    if (!ok) NativeUi.notice(this, "当前网页未检测到可播放视频")
                }
            }
        }.apply {
            isEnabled = false
            alpha = 0.5f
            setOnLongClickListener {
                pageTools.menu(toolsButton)
                true
            }
        }
        bookmarkButton = addButton(toolbar, "收藏网页") { toggleBookmark() }.apply {
            isEnabled = false
            alpha = 0.5f
        }
        addButton(toolbar, "后退") {
            navigateHistory(-1)
        }
        addButton(toolbar, "前进") {
            navigateHistory(1)
        }
        addButton(toolbar, "刷新") {
            if (homepage.visibility != View.VISIBLE) {
                web.reload()
                showTools(false)
            }
        }
        historyButton = addButton(toolbar, "历史") { showHistory() }
        toolsButton = addButton(toolbar, "网页工具") { pageTools.menu(toolsButton) }
        dropdown.armToggle(historyButton)
        dropdown.armToggle(toolsButton)
        root.addView(toolbar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
    }

    private fun disposePage() {
        cancelMediaPermission?.invoke(false);cancelMediaPermission=null
        cancelUnresponsiveCheck()
        val old = webInstance ?: return
        webInstance = null
        earlySniffRegistered = false
        remotePageOpen = false
        old.webChromeClient = null
        old.webViewClient = WebViewClient()
        old.visibility = View.GONE
        root.removeView(old)
        runCatching { old.stopLoading(); old.settings.javaScriptEnabled = false; old.onPause() }
        old.destroy()
    }

    private fun restorePageState(state: Bundle): Boolean {
        if (webInstance == null && !createPage()) return false
        return web.restoreState(state) != null
    }

    private fun registerEarlySniff(view: WebView): Boolean {
        if (BuildConfig.KITKAT_APK || Build.VERSION.SDK_INT < 21) return false
        return runCatching {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return false
            WebViewCompat.addDocumentStartJavaScript(view, BrowserVideoSniffer.INJECT_SNIFF_JS, setOf("*"))
            true
        }.getOrDefault(false)
    }

    private fun createPage(): Boolean {
        disposePage()
        webInstance = runCatching {
            object : WebView(this) {
                override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
                    super.onScrollChanged(l, t, oldl, oldt)
                    pageScrolled(t, oldt)
                }
            }
        }.getOrNull() ?: return false
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        web.setBackgroundColor(0xff22262d.toInt())
        root.addView(web, 0, FrameLayout.LayoutParams(-1, -1))
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(false)
        }
        setAgent()
        earlySniffRegistered = registerEarlySniff(web)
        web.setDownloadListener { url, _, _, mimeType, _ ->
            val clean = url.lowercase().substringBefore('?').substringBefore('#')
            if (mimeType == "application/pdf" || clean.endsWith(".pdf")) NativeUi.notice(this, "该文件为 PDF，浏览器无法直接打开")
            else NativeUi.notice(this, "该链接为下载文件，浏览器无法直接打开")
        }
        web.webViewClient = object : WebViewClient() {
            private var pageErrorShown = false
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                if(view===webInstance){cancelMediaPermission?.invoke(false);applySiteCompatibility(view,url)}
                if (view === webInstance && ::homepage.isInitialized && homepage.visibility != View.VISIBLE) {
                    pageEpoch++
                    pageErrorShown = false
                    pageTools.onNavigation()
                    cancelPageScale()
                    cancelAutoFullscreen()
                    videoController.onNavigationStarted()
                    sniffer.clear()
                    currentPageUrl = url
                    updateBookmarkButton()
                    if (url.startsWith("http") && !earlySniffRegistered) {
                        view.evaluateJavascript(BrowserVideoSniffer.INJECT_SNIFF_JS, null)
                    }
                }
            }

            @android.annotation.TargetApi(21)
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if(request.url.scheme in listOf("http","https","about","data","javascript","blob"))return false
                return request.url.scheme.equals("file",true) || openExternalLink(request.url.toString())
            }

            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                if(Uri.parse(url).scheme in listOf("http","https","about","data","javascript","blob"))return false
                return Uri.parse(url).scheme.equals("file",true) || openExternalLink(url)
            }

            private fun openExternalLink(url: String): Boolean {
                val intent=if(url.startsWith("intent://"))runCatching{Intent.parseUri(url,Intent.URI_INTENT_SCHEME)}.getOrNull() else Intent(Intent.ACTION_VIEW,Uri.parse(url))
                if(intent==null){NativeUi.notice(this@BrowserActivity,"无法打开此链接");return true}
                intent.component=null;intent.selector=null;intent.setPackage(null);intent.action=Intent.ACTION_VIEW
                intent.addCategory(Intent.CATEGORY_BROWSABLE)
                intent.flags=0
                val ok=runCatching{this@BrowserActivity.packageManager.resolveActivity(intent,android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.exported==true}.getOrDefault(false)&&runCatching{this@BrowserActivity.startActivity(intent);true}.getOrDefault(false)
                if(!ok)NativeUi.notice(this@BrowserActivity,"无法打开此链接")
                return true
            }

            @android.annotation.TargetApi(23)
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if(view===webInstance&&request.isForMainFrame){
                    CrashReporter.signal(this@BrowserActivity,CrashReporter.Signal.WEBVIEW_LOAD_ERROR,error.errorCode,"stage=main_frame")
                    pageErrorShown=true;NativeUi.notice(this@BrowserActivity,"网页加载失败")
                }
            }

            @Suppress("DEPRECATION")
            override fun onReceivedError(view: WebView, errorCode: Int, description: String?, failingUrl: String?) {
                if(view===webInstance&&failingUrl==view.url){
                    CrashReporter.signal(this@BrowserActivity,CrashReporter.Signal.WEBVIEW_LOAD_ERROR,errorCode,"stage=main_frame_legacy")
                    pageErrorShown=true;NativeUi.notice(this@BrowserActivity,"网页加载失败")
                }
            }

            @android.annotation.TargetApi(23)
            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                if(view===webInstance&&request.isForMainFrame){CrashReporter.signal(this@BrowserActivity,CrashReporter.Signal.WEBVIEW_HTTP_ERROR,errorResponse.statusCode);pageErrorShown=true;NativeUi.notice(this@BrowserActivity,"网页加载失败（HTTP ${errorResponse.statusCode}）")}
            }

            override fun onReceivedSslError(view: WebView, handler: android.webkit.SslErrorHandler, error: android.net.http.SslError) {
                handler.cancel()
                if(view===webInstance&&error.url==view.url){
                    CrashReporter.signal(this@BrowserActivity,CrashReporter.Signal.WEBVIEW_TLS_ERROR,error.primaryError,"stage=main_frame")
                    pageErrorShown=true;NativeUi.notice(this@BrowserActivity, if (GeckoPluginBridge.canInstall()) "网页证书无法验证，请检查电视系统时间，或安装 Gecko 插件打开" else "网页证书无法验证，请检查电视系统时间")
                }
            }

            @android.annotation.TargetApi(21)
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (!request.isForMainFrame && view === webInstance) {
                    if (siteFilterActive && BrowserAdFilter.shouldBlock(request.url.host)) {
                        return WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
                    }
                    sniffer.record(
                        url = request.url.toString(),
                        requestHeaders = request.requestHeaders ?: emptyMap(),
                        expectedGeneration = sniffer.generation,
                        nowMs = SystemClock.uptimeMillis()
                    )
                }
                return null
            }

            @Suppress("DEPRECATION")
            override fun shouldInterceptRequest(view: WebView, url: String): WebResourceResponse? {
                if (Build.VERSION.SDK_INT >= 21) return null
                if (view === webInstance) {
                    if (siteFilterActive && url != siteFilterPage &&
                        BrowserAdFilter.shouldBlock(android.net.Uri.parse(url).host)) {
                        return WebResourceResponse("text/plain", "UTF-8", java.io.ByteArrayInputStream(byteArrayOf()))
                    }
                    sniffer.record(
                        url = url,
                        requestHeaders = emptyMap(),
                        expectedGeneration = sniffer.generation,
                        nowMs = SystemClock.uptimeMillis()
                    )
                }
                return null
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                if (view === webInstance && homepage.visibility != View.VISIBLE) {
                    if(sniffer.clearForUrlChange(currentPageUrl,url)){
                        pageEpoch++
                        cancelAutoFullscreen();cancelPageScale()
                        view.evaluateJavascript(BrowserVideoSniffer.RESET_SNIFF_JS, null)
                        pageTools.dismiss()
                        videoController.onSpaUrlChanged()
                        updateVideoAvailability(0)
                        stores.history.record(url,view.title.orEmpty())
                        if(!editingAddress)address.setText(url)
                        autoFullscreenEpoch=-1
                        scheduleAutoFullscreen()
                    }
                    currentPageUrl = url
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (view === webInstance && homepage.visibility != View.VISIBLE) {
                    currentPageUrl = url
                    updateBookmarkButton()
                    updateVideoAvailability(lastSniffedCount)
                }
                if (view === webInstance && homepage.visibility != View.VISIBLE && url != "about:blank" && !editingAddress) {
                    address.setText(url)
                }
                if (view === webInstance && url.startsWith("http")) {
                    if (homepage.visibility != View.VISIBLE) stores.history.record(url, view.title.orEmpty())
                    if (!earlySniffRegistered) view.evaluateJavascript(BrowserVideoSniffer.INJECT_SNIFF_JS, null)
                    view.evaluateJavascript(VIEWPORT_ZOOM_JS, null)
                    if (view.url == url) schedulePageScale()
                    if (view.url == url) scheduleAutoFullscreen()
                }
                if (view === webInstance && !pageErrorShown) {
                    val clean = url.lowercase().substringBefore('?').substringBefore('#')
                    val ext = clean.substringAfterLast('.', "")
                    if (ext in listOf("pdf", "apk", "zip", "rar", "7z", "exe", "dmg", "iso")) {
                        NativeUi.notice(this@BrowserActivity, if (ext == "pdf") "该页面为 PDF 文件，浏览器无法直接打开" else "浏览器无法直接打开该文件")
                    }
                }
            }

            override fun onScaleChanged(view: WebView, oldScale: Float, newScale: Float) {
                if (view === webInstance && pendingManualZoom) {
                    pendingManualZoom = false
                    zoomPreferences.edit().putString(zoomKey("mode"), "custom")
                        .putFloat(zoomKey("scale"), newScale / resources.displayMetrics.density).apply()
                }
            }

            @androidx.annotation.RequiresApi(26)
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view !== webInstance) return true
                CrashReporter.signal(this@BrowserActivity, CrashReporter.Signal.WEBVIEW_RENDERER_EXIT,
                    detail="crash=${detail.didCrash()} priority=${detail.rendererPriorityAtExit()} recovery=homepage")
                NativeUi.notice(this@BrowserActivity, "网页已停止，请重新打开")
                showHomepage(forceReset = true)
                return true
            }
        }
        web.setOnTouchListener { _, event ->
            if (event.pointerCount > 1) { cancelPageScale(); pendingManualZoom = true }
            if (event.actionMasked == MotionEvent.ACTION_UP) videoController.notePageGesture()
            false
        }
        web.webChromeClient = object : WebChromeClient() {
            @android.annotation.TargetApi(21)
            override fun onPermissionRequest(request:android.webkit.PermissionRequest){
                runOnUiThread{
                    cancelMediaPermission?.invoke(false)
                    val page=webInstance
                    val protectedResource=android.webkit.PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                    if(page==null||destroyed||request.origin.scheme!="https"||protectedResource !in request.resources){request.deny();return@runOnUiThread}
                    val epoch=pageEpoch;var resolved=false
                    mediaPermissionToken=request
                    val dialog=NativeUi.show(android.app.AlertDialog.Builder(this@BrowserActivity)
                        .setMessage("允许 ${request.origin.host.orEmpty()} 播放受保护内容？")
                        .setPositiveButton("允许"){_,_->resolved=true;runCatching{if(!destroyed&&page===webInstance&&epoch==pageEpoch)request.grant(arrayOf(protectedResource))else request.deny()}}
                        .setNegativeButton("取消"){_,_->resolved=true;runCatching{request.deny()}},browserStyle=true)
                    dialog.setOnDismissListener{NativeUi.handleExternalDismiss(dialog);if(!resolved){resolved=true;runCatching{request.deny()}};if(mediaPermissionToken===request){cancelMediaPermission=null;mediaPermissionToken=null}}
                    cancelMediaPermission={canceled->if(canceled)resolved=true;dialog.dismiss()}
                }
            }
            @android.annotation.TargetApi(21)
            override fun onPermissionRequestCanceled(request:android.webkit.PermissionRequest){runOnUiThread{if(mediaPermissionToken===request)cancelMediaPermission?.invoke(true)}}
            override fun onProgressChanged(view: WebView, value: Int) {
                if (view !== webInstance) return
                progress.progress = value
                progress.visibility = if (value >= 100) View.GONE else View.VISIBLE
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) =
                videoController.onShowCustomView(view, callback)

            override fun onHideCustomView() = videoController.onHideCustomView()
        }
        if (Build.VERSION.SDK_INT >= 29) {
            web.setWebViewRenderProcessClient(object : WebViewRenderProcessClient() {
                override fun onRenderProcessUnresponsive(view: WebView, renderer: WebViewRenderProcess?) {
                    if (view !== webInstance || destroyed) return
                    if(unresponsiveTask!=null)return
                    unresponsiveTask=Runnable{
                        unresponsiveTask=null
                        if(view===webInstance&&!destroyed&&active===this@BrowserActivity){
                            if(renderer?.terminate()!=true)showHomepage(forceReset=true)
                        }
                    }.also{root.postDelayed(it,12_000)}
                }
                override fun onRenderProcessResponsive(view: WebView, renderer: WebViewRenderProcess?) {if(view===webInstance)cancelUnresponsiveCheck()}
            })
        }
        return true
    }

    private fun showHomepage(forceReset: Boolean = false) {
        pageTools.dismiss()
        cancelPageScale()
        cancelAutoFullscreen()
        if (webInstance != null) videoController.exitVideo()
        if (forceReset) {
            parkedHistory = null
        } else if (webInstance != null && ::homepage.isInitialized && homepage.visibility != View.VISIBLE) {
            val state = Bundle()
            val history = runCatching { web.saveState(state) }.getOrNull()
            parkedHistory = state.takeIf { history != null }
            parkedHistoryIndex = history?.currentIndex ?: 0
            parkedHistorySize = history?.size ?: 0
            sniffer.clear()
            updateVideoAvailability(0)
        }
        disposePage()
        homepage.visibility = View.VISIBLE
        remotePageOpen = false
        currentPageUrl = ""
        renderBookmarks()
        updateBookmarkButton()
        progress.visibility = View.GONE
        scrolledAwayFromTop = false
        finishAddressEditing()
        showTools(true)
        address.setText("")
    }

    private fun clearAddressFocus() {
        editingAddress = false
        if (::address.isInitialized && address.hasFocus()) address.clearFocus()
        if (::address.isInitialized) {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(address.windowToken, 0)
        }
    }

    private fun finishAddressEditing() {
        clearAddressFocus()
        if (::homepage.isInitialized && homepage.visibility == View.VISIBLE) homepage.requestFocus()
        else webInstance?.requestFocus() ?: root.requestFocus()
    }

    private fun navigateHistory(offset: Int): Boolean {
        parkedHistory?.let { state ->
            if (parkedHistoryIndex + offset !in 0 until parkedHistorySize) return false
            parkedHistory = null
            if (!restorePageState(state)) return false
        }
        if (webInstance == null) return false
        if (!web.canGoBackOrForward(offset)) return false
        videoController.exitVideo()
        homepage.visibility = View.GONE
            remotePageOpen = true
        web.visibility = View.VISIBLE
        web.onResume()
        web.goBackOrForward(offset)
        showTools(false)
        return true
    }

    private fun updateBookmarkButton() {
        if (!::bookmarkButton.isInitialized) return
        val uri = Uri.parse(currentPageUrl)
        val usable = ::homepage.isInitialized && homepage.visibility != View.VISIBLE &&
            uri.scheme in listOf("http", "https") && !uri.host.isNullOrEmpty()
        bookmarkButton.isEnabled = usable
        bookmarkButton.alpha = if (usable) 1f else 0.5f
        bookmarkButton.isSelected = usable && stores.bookmarks.contains(currentPageUrl)
        bookmarkButton.isActivated = bookmarkButton.isSelected
        bookmarkButton.contentDescription = if (bookmarkButton.isSelected) "取消收藏网页" else "收藏网页"
        bookmarkButton.invalidate()
    }

    private fun toggleBookmark() {
        if (!bookmarkButton.isEnabled || homepage.visibility == View.VISIBLE) return
        val page = webInstance ?: return
        val title = page.title.orEmpty().ifBlank { Uri.parse(currentPageUrl).host.orEmpty() }
        val result = stores.bookmarks.toggle(currentPageUrl, title)
        updateBookmarkButton()
        val message = when (result) {
            BrowserBookmarks.Result.ADDED -> "已收藏网页"
            BrowserBookmarks.Result.REMOVED -> "已取消收藏"
            BrowserBookmarks.Result.FULL -> "最多收藏 100 个网页"
            else -> return
        }
        NativeUi.notice(this, message)
    }

    private fun showHistory() {
        if (dropdown.consumeOutsideDismiss(historyButton)) return
        if (dropdown.isShowingFor(historyButton)) { dropdown.dismiss(); return }
        val entries = stores.history.all()
        if (entries.isEmpty()) { NativeUi.notice(this, "暂无历史记录"); return }
        val rows = entries.take(50).map { entry ->
            BrowserDropdown.Row(
                entry.title.ifBlank { entry.url },
                actionLabel = "×",
                onAction = { stores.history.remove(entry.url); dropdown.dismiss(); showHistory() }
            ) { navigate(entry.url) }
        } + BrowserDropdown.Row("清空全部", footer = true) { stores.history.clear(); NativeUi.notice(this, "已清空历史记录") }
        dropdown.show(this, historyButton, 176, rows)
    }

    private fun renderBookmarks() {
        homeContent.removeAllViews()
        val available = (homeContent.width - homeContent.paddingLeft - homeContent.paddingRight)
            .takeIf { it > 0 } ?: (resources.displayMetrics.widthPixels - dp(48))
        bookmarkLayoutWidth = available
        val columns = (available / dp(216)).coerceAtLeast(1)
        val cardWidth = minOf(dp(248), (available - dp(12) * (columns - 1)) / columns)
        stores.bookmarks.all().chunked(columns).forEach { items ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
            homeContent.addView(row, LinearLayout.LayoutParams(-1, dp(80)).apply { bottomMargin = dp(12) })
            items.forEachIndexed { index, item ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GlassUi.surface(this, plain = true)
                    setPadding(dp(16), 0, dp(4), 0)
                }
                val label = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                    contentDescription = "${item.title}，${item.url}"
                    setOnClickListener { navigate(item.url) }
                    NativeUi.touchClicks(this)
                }
                label.addView(TextView(this).apply {
                    text = item.title
                    textSize = 16f
                    setTextColor(GlassUi.ink(this@BrowserActivity))
                    setTypeface(null, Typeface.BOLD)
                    setSingleLine()
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(-1, -2))
                label.addView(TextView(this).apply {
                    text = Uri.parse(item.url).host.orEmpty().removePrefix("www.")
                    textSize = 13f
                    setTextColor(GlassUi.ink(this@BrowserActivity))
                    setSingleLine()
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
                card.addView(label, LinearLayout.LayoutParams(0, -1, 1f))
                val remove = Button(this).apply {
                    text = "×"
                    textSize = 22f
                    contentDescription = "删除收藏：${item.title}"
                    isFocusable = false
                    isFocusableInTouchMode = false
                    minWidth = 0
                    minimumWidth = 0
                    minHeight = 0
                    minimumHeight = 0
                    if (Build.VERSION.SDK_INT >= 21) {
                        backgroundTintList = null
                        stateListAnimator = null
                    }
                    setPadding(0, 0, 0, 0)
                    setTextColor(GlassUi.ink(this@BrowserActivity))
                    background = null
                    setOnClickListener {
                        stores.bookmarks.remove(item.url)
                        renderBookmarks()
                        NativeUi.notice(this@BrowserActivity, "已删除收藏")
                    }
                    NativeUi.touchClicks(this)
                }
                label.setOnFocusChangeListener { _, focused ->
                    remove.setTypeface(null, if (focused) Typeface.BOLD else Typeface.NORMAL)
                }
                card.addView(remove, LinearLayout.LayoutParams(dp(40), dp(40)))
                row.addView(card, LinearLayout.LayoutParams(cardWidth, -1).apply { if (index > 0) leftMargin = dp(12) })
            }
        }
    }

    private fun setAgent() {
        if (webInstance == null) return
        val actual = WebSettings.getDefaultUserAgent(this)
        val engine = Regex("Chrome/[0-9.]+").find(actual)?.value ?: "Chrome/83.0.4103.120"
        web.settings.userAgentString = if (desktop) {
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) $engine Safari/537.36"
        } else {
            actual
        }
    }

    private fun setDesktopMode(value: Boolean) {
        desktop = value
        getPreferences(0).edit().putBoolean("desktop", desktop).apply()
        setAgent()
        if (homepage.visibility != View.VISIBLE) {
            webInstance?.reload()
            showTools(false)
        }
    }

    private fun zoomKey(suffix: String) = "${Uri.parse(web.url.orEmpty()).host.orEmpty()}:$suffix"

    private fun cancelPageScale() { fitTask?.let(root::removeCallbacks); fitTask = null; pendingManualZoom = false }

    private fun schedulePageScale() {
        cancelPageScale()
        val epoch = pageEpoch
        fitTask = Runnable {
            if (destroyed || active !== this || epoch != pageEpoch || homepage.visibility == View.VISIBLE || videoController.isVideoActive) return@Runnable
            when (zoomPreferences.getString(zoomKey("mode"), "fit")) {
                "custom" -> setPageScale(zoomPreferences.getFloat(zoomKey("scale"), 1f))
                "original" -> setPageScale(1f)
                else -> fitPageWidth(false)
            }
        }.also { root.postDelayed(it, 500L) }
    }

    @Suppress("DEPRECATION")
    private fun setPageScale(relative: Float) {
        val factor = (resources.displayMetrics.density * relative / web.scale).coerceIn(0.1f, 10f)
        if (Build.VERSION.SDK_INT >= 21) web.zoomBy(factor)
        else if (factor > 1.05f) web.zoomIn() else if (factor < .95f) web.zoomOut()
    }

    private fun originalPageScale() {
        if (webInstance == null) return
        cancelPageScale()
        zoomPreferences.edit().putString(zoomKey("mode"), "original").apply()
        setPageScale(1f)
    }

    private fun fitPageWidth(remember: Boolean = true) {
        if (homepage.visibility == View.VISIBLE || videoController.isVideoActive) return
        cancelPageScale()
        if (remember) zoomPreferences.edit().putString(zoomKey("mode"), "fit").apply()
        val page = web; val epoch = pageEpoch; val url = page.url
        page.evaluateJavascript("(function(){var d=document.documentElement,b=document.body,q=window.visualViewport;return [Math.max(d.clientWidth,d.scrollWidth,b?b.scrollWidth:0),q?q.width:innerWidth];})()") { result ->
            if (destroyed || active !== this || webInstance !== page || page.url != url || epoch != pageEpoch || videoController.isVideoActive) return@evaluateJavascript
            val values = runCatching { org.json.JSONArray(result) }.getOrNull() ?: return@evaluateJavascript
            val width = values.optDouble(0); val visible = values.optDouble(1)
            if (width > visible + 4 && visible > 0 && Build.VERSION.SDK_INT >= 21) web.zoomBy((visible / width).toFloat().coerceIn(.1f, 1f))
        }
    }

    private fun applySiteCompatibility(page:WebView,url:String?){
        siteFilterPage=url.orEmpty()
        siteFilterActive=stores.settings.siteFilter(siteFilterPage)
        directFocusMode=stores.settings.directFocus()
        if(Build.VERSION.SDK_INT>=21){
            val enabled=stores.settings.siteCompatibility(url.orEmpty())
            page.settings.mixedContentMode=if(enabled)android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE else android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(page,enabled)
        }
    }
    fun onBrowserSettingsChanged() {
        directFocusMode = stores.settings.directFocus()
        if (::cursor.isInitialized) {
            cursor.visibility = if (directFocusMode || GlobalPointer.enabled || videoController.isVideoActive) View.GONE else View.VISIBLE
            if (cursor.visibility == View.VISIBLE) cursor.bringToFront()
        }
        webInstance?.let{applySiteCompatibility(it,it.url)}
        if (::address.isInitialized) address.hint = "网址或关键词 · ${BrowserNavigation.engines[stores.settings.engine()]}"
        val enabled = stores.settings.autoFullscreen()
        if (enabled == observedAutoFullscreen) return
        observedAutoFullscreen = enabled
        cancelAutoFullscreen()
        autoFullscreenEpoch = -1
        scheduleAutoFullscreen()
    }

    private fun cancelAutoFullscreen() { autoFullscreenTask?.let(root::removeCallbacks); autoFullscreenTask = null }

    private fun scheduleAutoFullscreen(attempt: Int = 0) {
        if (attempt>=6 || !stores.settings.autoFullscreen() || autoFullscreenEpoch == pageEpoch || webInstance == null ||
            active !== this || homepage.visibility == View.VISIBLE || videoController.isVideoControllable) return
        cancelAutoFullscreen()
        val epoch = pageEpoch
        autoFullscreenTask = Runnable {
            if (epoch != pageEpoch || active !== this || webInstance == null || !stores.settings.autoFullscreen() || videoController.isVideoControllable) return@Runnable
            pageTools.autoVideoProbe { found ->
                if (epoch != pageEpoch) return@autoVideoProbe
                if (found) autoFullscreenEpoch = epoch else scheduleAutoFullscreen(attempt + 1)
            }
        }.also { root.postDelayed(it, if (attempt == 0) 800L else if (attempt < 5) 1500L else 2500L) }
    }

    private inner class ToolbarButton(key: String) : ImageButton(this@BrowserActivity) {
        var iconKey = key
            set(value) {
                field = value
                setImageDrawable(com.tvbridge.browserui.BrowserToolbarGlyph(value) { if (isSelected) 0xffb17b35.toInt() else Color.WHITE })
            }

        init {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(toolbarPx(11), toolbarPx(11), toolbarPx(11), toolbarPx(11))
            isFocusable = true
            isFocusableInTouchMode = true
            minimumWidth = 0
            minimumHeight = 0
            NativeUi.touchClicks(this)
            if (Build.VERSION.SDK_INT >= 21) {
                backgroundTintList = null
                stateListAnimator = null
            }
            if (Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
            background = PlaybackChrome.buttonBackground(this, 24f)
            setImageDrawable(com.tvbridge.browserui.BrowserToolbarGlyph(key) { if (isSelected) 0xffb17b35.toInt() else Color.WHITE })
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
            background = PlaybackChrome.controlSurface(this, 12f)
        }
        buttonHint = PopupWindow(label, -2, -2, false).apply {
            isTouchable = false
            showAsDropDown(anchor, 0, toolbarPx(4))
        }
        label.postDelayed({ buttonHint?.takeIf { it.contentView === label }?.dismiss() }, 1000L)
    }

    private fun addButton(row: LinearLayout, title: String, action: () -> Unit): ToolbarButton =
        ToolbarButton(
            when (title) {
                "返回" -> "exit"
                "打开" -> "search"
                "主页" -> "home"
                "接管播放", "网页播放", "全屏播放" -> "play"
                "收藏网页" -> "star"
                "后退" -> "history-back"
                "前进" -> "history-forward"
                "刷新" -> "refresh"
                "缩小" -> "minus"
                "放大" -> "plus"
                "网页工具" -> "list"
                "历史" -> "history"
                else -> "collapse"
            }
        ).apply {
            contentDescription = title
            if (Build.VERSION.SDK_INT >= 26) tooltipText = null
            setOnLongClickListener { showButtonHint(this, title); true }
            setOnClickListener { action() }
            row.addView(this, LinearLayout.LayoutParams(toolbarPx(40), toolbarPx(40)).apply { setMargins(toolbarPx(2), 0, toolbarPx(2), 0) })
        }

    private var lastNavigateValue = ""
    private var lastNavigateAt = 0L
    private fun launchGeckoPage(url:String):Boolean {
        if (!GeckoPluginBridge.launch(this, url, desktop, autoTakeover = stores.settings.autoFullscreen())) return false
        if (webInstance != null) {
            // Keep navigation state, not a second live engine behind the plugin.
            showHomepage()
            restorePageAfterGecko = parkedHistory != null
        }
        return true
    }
    private fun navigate(value: String) {
        val now = android.os.SystemClock.uptimeMillis()
        if (value == lastNavigateValue && now - lastNavigateAt < 800L) return
        lastNavigateValue = value
        lastNavigateAt = now
        val candidate = BrowserNavigation.resolve(value, stores.settings.engine())
        if (candidate == null) { NativeUi.notice(this, "请输入有效的网址或搜索关键词"); return }
        val uri = Uri.parse(candidate)
        if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrEmpty()) {
            NativeUi.notice(this, "请输入有效的网址")
            return
        }
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(address.windowToken, 0)
        videoController.exitVideo()
        parkedHistory = null
        sniffer.clear()
        updateVideoAvailability(0)
        webInstance?.stopLoading()
        finishAddressEditing()
        if (stores.settings.useGeckoPlugin() && GeckoPluginBridge.canLaunch() && GeckoPluginBridge.isInstalled(this)) {
            address.setText(candidate)
            stores.history.record(candidate, candidate)
            if (launchGeckoPage(candidate)) return
        }
        if (webInstance == null && !createPage()) {
            NativeUi.notice(this, if (GeckoPluginBridge.canInstall()) "系统 WebView 组件异常，无法打开网页，可安装 Gecko 插件后重试" else "系统 WebView 组件异常，请检查系统更新")
            return
        }
        address.setText(candidate)
        homepage.visibility = View.GONE
            remotePageOpen = true
        web.visibility = View.VISIBLE
        web.onResume()
        currentPageUrl = candidate
        updateBookmarkButton()
        web.loadUrl(candidate)
        showTools(false)
    }

    private fun showTools(show: Boolean) {
        val homeVisible = ::homepage.isInitialized && homepage.visibility == View.VISIBLE
        if (show) toolsCollapsed = false
        toolbar.visibility = if (!videoController.isVideoActive && !toolsCollapsed) View.VISIBLE else View.GONE
        updateVideoAvailability(if (homeVisible) 0 else lastSniffedCount)
        updateInsets()
        cursor.visibility = if (GlobalPointer.enabled || directFocusMode) View.GONE else View.VISIBLE
        cursor.bringToFront()
        if (show) {
            if (!editingAddress) {
                address.setText(webInstance?.url.orEmpty())
                if (address.hasFocus()) clearAddressFocus()
                if (directFocusMode && !GlobalPointer.enabled) toolbar.getChildAt(0)?.requestFocus()
                else {
                    toolbar.clearFocus()
                    if (homeVisible) homepage.requestFocus() else webInstance?.requestFocus() ?: root.requestFocus()
                }
            }
        } else {
            if (address.hasFocus()) clearAddressFocus()
            if (homeVisible) homepage.requestFocus() else webInstance?.requestFocus()
        }
    }

    private fun updateInsets() {
        for (view in listOfNotNull(webInstance, if (::homepage.isInitialized) homepage else null)) {
            val params = view.layoutParams as FrameLayout.LayoutParams
            if (params.topMargin != 0) {
                params.topMargin = 0
                view.layoutParams = params
            }
        }
        if (::homeContent.isInitialized) {
            val top = (toolbar.bottom.takeIf { it > 0 } ?: dp(46)) + dp(20)
            if (homeContent.paddingTop != top) homeContent.setPadding(dp(24), top, dp(24), dp(28))
        }
    }

    private var swallowVideoTouch = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            videoController.handleTouchDown(event.rawX, event.rawY)
            swallowVideoTouch = false
            if (videoController.isVideoActive) {
                val overBar = videoController.containsControls(event.rawX,event.rawY)
                if (!overBar) swallowVideoTouch = true
            }
            swipeStartY = event.y
            swipeOnPage = !videoController.isVideoActive && (toolsCollapsed || event.y > toolbar.bottom)
            if (swallowVideoTouch) return true
        } else if (swallowVideoTouch) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) swallowVideoTouch = false
            return true
        } else if (event.actionMasked == MotionEvent.ACTION_MOVE && swipeOnPage) {
            if (event.y - swipeStartY < -dp(20)) {
                setToolsCollapsed(true)
                swipeOnPage = false
            } else if (event.y - swipeStartY > dp(20) && swipeStartY < dp(48)) {
                setToolsCollapsed(false)
                swipeOnPage = false
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event:KeyEvent):Boolean = com.tvbridge.browserui.RemotePress.shared.consume(event,DesktopGuardService::checkKeyDelivery) || dispatchBrowserKey(event)
    private fun dispatchBrowserKey(event: KeyEvent): Boolean {
        if (dropdown.handleKey(event)) return true
        if (videoController.handleKeyEvent(event)) return true
        if(event.keyCode in DPAD_KEYS&&address.hasFocus())return super.dispatchKeyEvent(event)
        if (videoController.isVideoControllable && event.keyCode in DPAD_KEYS) {
            return super.dispatchKeyEvent(event)
        }
        if (directFocusMode && !GlobalPointer.enabled && toolbar.visibility == View.VISIBLE && event.keyCode in DPAD_KEYS) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    setToolsCollapsed(true)
                    showTools(false)
                }
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (toolsCollapsed) showTools(true) else {
                    setToolsCollapsed(true)
                    showTools(false)
                }
            }
            return true
        }
        if (event.keyCode in DPAD_KEYS) {
            if (directFocusMode && !GlobalPointer.enabled && homepage.visibility != View.VISIBLE && toolsCollapsed) {
                cursor.visibility = View.GONE
                return super.dispatchKeyEvent(event)
            }
            if (event.action == KeyEvent.ACTION_DOWN && (event.keyCode !in OK_KEYS || event.repeatCount == 0)) {
                if (event.keyCode in OK_KEYS) {
                    if (GlobalPointer.enabled) {
                        val point = GlobalPointer.position()
                        pointerClick(point.first, point.second)
                    } else {
                        cursor.visibility = View.VISIBLE
                        cursor.bringToFront()
                        cursor.click()
                    }
                } else if (GlobalPointer.enabled) {
                    val step = if (event.repeatCount > 6) 28f else 12f
                    GlobalPointer.move(
                        if (event.keyCode == 21) -step else if (event.keyCode == 22) step else 0f,
                        if (event.keyCode == 19) -step else if (event.keyCode == 20) step else 0f
                    )
                } else {
                    cursor.visibility = View.VISIBLE
                    cursor.bringToFront()
                    cursor.move(event.keyCode, event.repeatCount)
                }
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onBackPressed() {
        if (videoController.handleBackPressed()) return
        when {
            homepage.visibility == View.VISIBLE -> finish()
            !toolsCollapsed && ::toolbar.isInitialized && toolbar.visibility == View.VISIBLE -> {
                setToolsCollapsed(true)
                showTools(false)
            }
            webInstance?.canGoBack() == true -> webInstance?.goBack()
            else -> showHomepage()
        }
    }

    override fun onConfigurationChanged(config:android.content.res.Configuration){
        super.onConfigurationChanged(config)
        root.post{if(!destroyed){updateInsets();renderBookmarks();cursor.moveBy(0f,0f)}}
    }
    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putBoolean("one.restorePageAfterGecko", restorePageAfterGecko)
        ApkInstaller.attached(this)?.save(state)
        if (parkedHistory != null) {
            state.putBundle("one.parkedHistory", parkedHistory)
            state.putInt("one.parkedHistoryIndex", parkedHistoryIndex)
            state.putInt("one.parkedHistorySize", parkedHistorySize)
        } else if (webInstance != null && ::homepage.isInitialized && homepage.visibility != View.VISIBLE) {
            runCatching { web.saveState(state) }
        }
    }

    fun globalPointerChanged(enabled: Boolean) {
        cursor.visibility = if (enabled) View.GONE else View.VISIBLE
        if (enabled) cursor.placeAtAddress(false)
    }

    fun pointerClick(x: Int, y: Int) {
        val origin = IntArray(2)
        root.getLocationOnScreen(origin)
        cursor.clickAt((x - origin[0]).toFloat(), (y - origin[1]).toFloat())
    }

    internal fun returnToOneHome(): Boolean {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("show_home", true)
        )
        return true
    }

    fun remoteCommand(command: String, value: String = ""): Boolean {
        if (NativeUi.isDialogShowing()) NativeUi.dialogCommand(command)?.let{return it}
        if (NativeUi.isDialogShowing() && command in setOf("browserTouchMove", "browserTouchScroll", "touchMove", "touchScroll")) return true
        if (command in setOf("browserInspect", "browserChooseVideo", "browserChooseItem", "browserPageTools", "browserPlaylist", "browserSpeed", "browserLoop", "browserSelectSource")) clearAddressFocus()
        if (command.startsWith("browserTouch") && GlobalPointer.enabled) GlobalPointer.hide()
        if (command == "browserFullscreen" && !videoController.isVideoControllable) { playDetectedVideo {}; return true }
        videoController.handleRemoteCommand(command, value)?.let { return it }
        when (command) {
            "browserInspect" -> { pageTools.inspect(); return true }
            "browserClearSelection" -> { pageTools.clearRemote(); return true }
            "browserChooseVideo", "browserChooseItem" -> {
                val data = runCatching { org.json.JSONObject(value) }.getOrNull() ?: return false
                return pageTools.selectRemote(data.optInt("id", -1), data.optString("label"), command == "browserChooseVideo", data.optInt("revision", -1))
            }
            "browserPageTools" -> { pageTools.menu(toolsButton); return true }
            "browserPlay" -> { playDetectedVideo {}; return true }
            "browserHistoryDelete" -> { stores.history.remove(value); return true }
            "browserHistoryClear" -> { stores.history.clear(); return true }
            "browserPlaylist" -> { pageTools.playlist(toolsButton); return true }
            "browserFit" -> { fitPageWidth(); return true }
            "browserOriginal" -> { originalPageScale(); return true }
            "browserTouchMove" -> return remoteCommand("touchMove", value)
            "browserTouchScroll" -> return remoteCommand("touchScroll", value)
            "browserTouchClick" -> return remoteCommand("touchClick")
            "browserDesktopUa" -> {
                setDesktopMode(!desktop)
                NativeUi.notice(this, if (desktop) "已切换到电脑版" else "已切换到手机版")
                return true
            }
            "browserNavigate" -> {
                val url = BrowserNavigation.resolve(value, stores.settings.engine()) ?: return false
                navigate(url)
                return true
            }
            "browserBookmark" -> {
                if (homepage.visibility == View.VISIBLE) return false
                toggleBookmark()
                return true
            }
            "browserBack" -> {
                if (videoController.handleBackPressed()) return true
                return navigateHistory(-1)
            }
            "browserForward" -> {
                return navigateHistory(1)
            }
            "browserReload" -> {
                val page = webInstance ?: return false
                if (homepage.visibility == View.VISIBLE) return false
                videoController.exitVideo()
                page.reload()
                return true
            }
            "browserHome" -> {
                showHomepage()
                return true
            }
        }
        if (command == "inputText") {
            if (!RemoteText.valid(value)) return false
            if (currentFocus is android.widget.EditText) {
                if (!RemoteText.insert(currentFocus, value)) return false
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(address.windowToken, 0)
                return true
            }
            val page = webInstance ?: return false
            if (homepage.visibility == View.VISIBLE || !page.hasFocus() || !page.onCheckIsTextEditor()) return false
            val connection = page.onCreateInputConnection(EditorInfo()) ?: return false
            connection.finishComposingText()
            return connection.commitText(value, 1)
        }
        if (command == "touchMove" || command == "touchScroll") {
            val parts = value.split(',')
            if (parts.size != 2) return false
            val dx = parts[0].toFloatOrNull() ?: return false
            val dy = parts[1].toFloatOrNull() ?: return false
            if (!dx.isFinite() || !dy.isFinite()) return false
            if (videoController.mode == BrowserVideoController.Mode.CUSTOM) return false
            if (command == "touchMove") {
                if (!GlobalPointer.enabled) {
                    cursor.visibility = View.VISIBLE
                    cursor.bringToFront()
                }
                cursor.moveBy(dp(1) * dx.coerceIn(-240f, 240f), dp(1) * dy.coerceIn(-240f, 240f))
            } else if (homepage.visibility == View.VISIBLE) {
                homepage.scrollBy((dp(1) * dx.coerceIn(-600f, 600f)).toInt(), (dp(1) * dy.coerceIn(-600f, 600f)).toInt())
            } else {
                cursor.scroll(dp(1) * dx.coerceIn(-600f, 600f), dp(1) * dy.coerceIn(-600f, 600f))
            }
            return true
        }
        if (command == "touchClick") {
            if (videoController.mode == BrowserVideoController.Mode.CUSTOM) {
                val bar = videoController.videoBarView
                if ((bar != null && bar.visibility == View.VISIBLE && cursor.isOver(bar)) || videoController.speedRowView?.let{cursor.isOver(it)}==true) {
                    cursor.click()
                    return true
                }
                return remoteCommand("ok")
            }
            cursor.click()
            return true
        }
        val code=RemoteNavigation.keyCode(command)
        if(code==0||code==KeyEvent.KEYCODE_HOME||code==KeyEvent.KEYCODE_APP_SWITCH)return false
        return RemoteNavigation.press(code,send=::dispatchKeyEvent)
    }

    override fun onPause() {
        ApkInstaller.attached(this)?.onPause()
        cancelUnresponsiveCheck()
        pageTools.dismiss()
        cancelPageScale()
        cancelAutoFullscreen()
        buttonHint?.dismiss()
        buttonHint = null
        if (active === this) active = null
        if (::videoController.isInitialized) videoController.onActivityPause()
        webInstance?.onPause()
        super.onPause()
    }

    override fun onStop(){if(::videoController.isInitialized)videoController.onActivityStop();super.onStop()}

    override fun onResume() {
        super.onResume()
        active = this
        if (restorePageAfterGecko) {
            restorePageAfterGecko = false
            if (!navigateHistory(0)) showHomepage()
        }
        ApkInstaller.of(this).apply { onResume(); checkInstallStatus() }
        if (::homepage.isInitialized && homepage.visibility == View.VISIBLE) {
            renderBookmarks()
            updateBookmarkButton()
        }
        val nativePlayback=::videoController.isInitialized && videoController.ownsNativePlayback
        if (webInstance != null && homepage.visibility != View.VISIBLE && !nativePlayback) web.onResume()
        if (::videoController.isInitialized) videoController.onActivityResume()
        if (webInstance != null && homepage.visibility != View.VISIBLE && !nativePlayback) scheduleAutoFullscreen()
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        ApkInstaller.attached(this)?.onResult(request)
    }

    override fun onDestroy() {
        ApkInstaller.attached(this)?.destroy()
        NativeUi.dismissDialogs(this)
        if (active === this) active = null
        dropdown.visibilityListener = null
        parkedHistory = null
        sniffer.clear()
        if (!destroyed) {
            pageTools.destroy()
            cancelPageScale()
            cancelAutoFullscreen()
            destroyed = true
            if (::videoController.isInitialized) videoController.exitVideo()
            disposePage()
        }
        super.onDestroy()
    }
}
