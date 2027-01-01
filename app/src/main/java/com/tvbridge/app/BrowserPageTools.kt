package com.tvbridge.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.webkit.WebView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.json.JSONObject
import org.json.JSONTokener

internal class BrowserPageTools(private val activity: Activity, private val dropdown: BrowserDropdown, private val host: Host) {
    interface Host {
        val page: WebView
        fun valid(): Boolean
        fun playSelectedVideo()
        fun switchPlaybackMode(native: Boolean)
        fun beforePageAction()
        fun pageActionFinished()
        fun fitPage()
        fun originalScale()
        fun desktopMode(): Boolean
        fun setDesktopMode(value: Boolean)
        fun settingsChanged()
        fun openGeckoPage(): Boolean
    }
    private var dialogRef = java.lang.ref.WeakReference<AlertDialog>(null)
    private var dialog: AlertDialog?
        get() = dialogRef.get()
        set(value) { dialogRef = java.lang.ref.WeakReference(value) }
    private var request = 0
    @Volatile var remoteSnapshot: String = "{}"
        private set
    private var revision = 0
    private var playlistScanAt = 0L
    private var remoteSelection = false
    private val expireRemote = Runnable { clearRemote() }
    private val script by lazy { activity.assets.open("sniffer/page-tools.js").bufferedReader().use { it.readText() } }
    private var injectedPage=java.lang.ref.WeakReference<WebView>(null)
    private var injectionEpoch=0
    fun onNavigation(){injectionEpoch++;injectedPage.clear();dismiss()}
    private fun evaluate(page:WebView,expression:String,done:(String)->Unit){
        val epoch=injectionEpoch
        val run={if(host.valid()&&host.page===page&&epoch==injectionEpoch)page.evaluateJavascript(expression){result->if(result!=null)done(result)}}
        if(injectedPage.get()===page){run();return}
        page.evaluateJavascript(script){
            if(host.valid()&&host.page===page&&epoch==injectionEpoch){injectedPage=java.lang.ref.WeakReference(page);run()}
        }
    }

    private fun clearRefs() { if (host.valid()) host.page.evaluateJavascript("if(window.__onePageTools)window.__onePageTools.clear();", null) }
    fun dismiss() { request++; dropdown.dismiss(); dialog?.dismiss(); dialog = null; clearRemote() }

    fun destroy() {
        activeUpdateRequest?.cancel()
        runCatching { activeUpdateDialog?.takeIf { it.isShowing }?.dismiss() }
        activeUpdateRequest = null
        activeUpdateDialog = null
        dismiss()
    }

    fun menu(anchor: android.view.View) {
        val stores = BrowserStores(activity)
        if (dropdown.consumeOutsideDismiss(anchor)) return
        if (dropdown.isShowingFor(anchor)) { dropdown.dismiss(); return }
        dismiss()
        val rows = mutableListOf<BrowserDropdown.Row>()
        fun pageRow(label: String, run: () -> Unit) = BrowserDropdown.Row(label) { if (!host.valid()) NativeUi.notice(activity, "请先打开网页") else run() }
        rows += pageRow("适配屏幕宽度") { host.fitPage() }
        rows += pageRow("原始比例") { host.originalScale() }
        if(host.valid())rows += BrowserDropdown.Row("网站兼容",value=if(stores.settings.siteCompatibility(host.page.url.orEmpty()))"开" else "关"){
            if(host.valid()){
                val page=host.page;val url=page.url.orEmpty()
                stores.settings.setSiteCompatibility(url,!stores.settings.siteCompatibility(url))
                host.settingsChanged();page.reload()
            }
        }
        if(host.valid())rows += BrowserDropdown.Row("站点过滤",value=if(stores.settings.siteFilter(host.page.url.orEmpty()))"开" else "关"){
            if(host.valid()){
                val page=host.page;val url=page.url.orEmpty()
                stores.settings.setSiteFilter(url,!stores.settings.siteFilter(url))
                host.settingsChanged();page.reload()
            }
        }
        rows += BrowserDropdown.Row("方向键模式", value = if (stores.settings.directFocus()) "直达焦点" else "虚拟光标") {
            stores.settings.setDirectFocus(!stores.settings.directFocus()); host.settingsChanged()
        }
        if (GeckoPluginBridge.canInstall() || GeckoPluginBridge.isInstalled(activity)) {
            val status = when {
                !GeckoPluginBridge.canLaunch() -> "系统引擎"
                !GeckoPluginBridge.isInstalled(activity) -> "未安装"
                stores.settings.useGeckoPlugin() -> "开"
                else -> "关"
            }
            rows += BrowserDropdown.Row("Gecko 插件", value = "$status ›") { geckoMenu(anchor) }
        }
        rows += BrowserDropdown.Row("播放方式", value = (if (stores.settings.playbackNative()) "原生播放" else "网页播放") + " ›") {
            val native = stores.settings.playbackNative()
            dropdown.show(activity, anchor, 200, listOf(
                BrowserDropdown.Row("网页播放", checked = !native) { stores.settings.setPlaybackNative(false); host.switchPlaybackMode(false) },
                BrowserDropdown.Row("原生播放", checked = native) { stores.settings.setPlaybackNative(true); host.switchPlaybackMode(true) }
            ))
        }
        rows += BrowserDropdown.Row("桌面网页", value = if (host.desktopMode()) "开" else "关") { host.setDesktopMode(!host.desktopMode()) }
        rows += BrowserDropdown.Row("自动全屏", value = if (stores.settings.autoFullscreen()) "开" else "关") { stores.settings.setAutoFullscreen(!stores.settings.autoFullscreen()); host.settingsChanged() }
        rows += BrowserDropdown.Row("搜索引擎", value = BrowserNavigation.engines[stores.settings.engine()] + " ›") {
            val current = stores.settings.engine()
            val choices = BrowserNavigation.engines.map { (key, name) ->
                BrowserDropdown.Row(name, checked = key == current) { stores.settings.setEngine(key); host.settingsChanged() }
            }
            dropdown.show(activity, anchor, 200, choices)
        }
        dropdown.show(activity, anchor, 200, rows)
    }

    fun geckoMenu(anchor: android.view.View) {
        val stores = BrowserStores(activity)
        val installed = GeckoPluginBridge.isInstalled(activity)
        val uninstall = BrowserDropdown.Row("卸载插件") { uninstallGeckoPlugin() }
        if (!GeckoPluginBridge.canInstall() && (!installed || !GeckoPluginBridge.canLaunch())) {
            NativeUi.notice(activity, "此设备使用 16 KB 内存页，当前插件仅支持 4 KB，已使用系统 WebView")
            if (installed) dropdown.show(activity, anchor, 200, listOf(uninstall))
            return
        }
        val rows = if (!installed) {
            listOf(BrowserDropdown.Row("安装插件") { promptInstallGeckoPlugin() })
        } else {
            val enabled = stores.settings.useGeckoPlugin()
            listOf(
                BrowserDropdown.Row(if (enabled) "切换到系统 WebView" else "启用 Gecko") {
                    stores.settings.setUseGeckoPlugin(!enabled)
                    host.settingsChanged()
                    if (!enabled && host.valid()) {
                        val opened = host.openGeckoPage()
                        if (!opened) NativeUi.notice(activity, "请先打开网页，再启用 Gecko")
                    }
                },
                if (GeckoPluginBridge.canInstall()) BrowserDropdown.Row("检查插件更新", value = GeckoPluginBridge.displayVersion(GeckoPluginBridge.installedVersion(activity))) {
                    checkGeckoPluginUpdate()
                } else BrowserDropdown.Row("系统兼容模式") {
                    NativeUi.notice(activity, "此插件依赖系统的 4 KB 兼容模式，建议使用系统 WebView")
                },
                uninstall
            )
        }
        dropdown.show(activity, anchor, 200, rows)
    }

    private fun scan(done: (JSONObject) -> Unit) {
        dismiss()
        if (!host.valid()) return
        val page = host.page; val url = page.url; val ticket = request
        val version = ++revision
        remoteSnapshot = JSONObject().put("revision", version).put("loading", true).toString()
        evaluate(page,"window.__onePageTools.scan();") { result ->
            if (ticket != request || !host.valid() || host.page !== page || page.url != url) return@evaluate
            val data = runCatching { JSONTokener(result).nextValue() as? String }.getOrNull()
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (data == null) {
                remoteSnapshot = JSONObject().put("revision", version).put("loading", false).put("error", "无法读取页面").toString()
                NativeUi.notice(activity, "无法读取页面，请稍后再试")
            } else {
                remoteSnapshot = data.put("revision", version).put("loading", false).toString()
                done(data)
            }
        }
    }

    fun inspect() {
        scan { remoteSelection = true }
        remoteSelection = true
        AppThreads.main.removeCallbacks(expireRemote)
        AppThreads.main.postDelayed(expireRemote, 60_000L)
    }

    fun clearRemote() { AppThreads.main.removeCallbacks(expireRemote); remoteSelection = false; remoteSnapshot = "{}"; clearRefs() }

    fun selectRemote(id: Int, label: String?, video: Boolean, version: Int): Boolean {
        val snapshot = runCatching { JSONObject(remoteSnapshot) }.getOrNull() ?: return false
        if (!host.valid() || snapshot.optInt("revision", -1) != version) return false
        val page = host.page
        if (!video) host.beforePageAction()
        val action = if (video) "selectVideo($id)" else "activate($id,${JSONObject.quote(label.orEmpty())})"
        page.evaluateJavascript("window.__onePageTools.$action;") { answer ->
            if (!host.valid() || host.page !== page) return@evaluateJavascript
            clearRemote()
            if (answer != "true") NativeUi.notice(activity, "页面已变化，请重新读取列表")
            else if (video) host.playSelectedVideo() else host.pageActionFinished()
        }
        return true
    }

    fun autoVideoProbe(done: (Boolean) -> Unit) {
        if (!host.valid() || dialog?.isShowing == true || dropdown.isShowing() || remoteSelection) { done(true); return }
        val page = host.page; val url = page.url
        evaluate(page,"window.__onePageTools.probeVideos();") { raw ->
            if (!host.valid() || host.page !== page || page.url != url) return@evaluate
            val data = runCatching { JSONObject(JSONTokener(raw).nextValue() as String) }.getOrNull()
            if ((data?.optInt("playing", 0) ?: 0) > 0) { done(true); takePlayingVideo() } else done(false)
        }
    }

    private fun takePlayingVideo() = scan { data ->
        val rows = data.optJSONArray("videos") ?: return@scan
        if (rows.length() == 0) return@scan
        var pick = 0
        for (i in 0 until rows.length()) if (rows.getJSONObject(i).optBoolean("playing")) { pick = i; break }
        val id = rows.getJSONObject(pick).getInt("id")
        val page = host.page; val url = page.url
        page.evaluateJavascript("window.__onePageTools.selectVideo($id);") { answer ->
            if (!host.valid() || host.page !== page || page.url != url) return@evaluateJavascript
            if (answer == "true") host.playSelectedVideo()
        }
    }

    fun playlist(anchor: android.view.View) {
        if (dropdown.consumeOutsideDismiss(anchor)) return
        if (dropdown.isShowingFor(anchor)) { dropdown.dismiss(); return }
        if (android.os.SystemClock.uptimeMillis() - playlistScanAt < 3000L) return
        playlistScanAt = android.os.SystemClock.uptimeMillis()
        scan { data ->
            playlistScanAt = 0L
            val groups = data.optJSONArray("groups") ?: return@scan
            if (groups.length() == 0) { NativeUi.notice(activity, "尚未识别到频道或选集，请在原网页展开列表后重试"); return@scan }
            fun showGroup(index: Int, start: Int = 0) {
                val group = groups.getJSONObject(index); val items = group.getJSONArray("items")
                fun activate(i: Int) {
                    val row = items.getJSONObject(i); val page = host.page; val url = page.url
                    host.beforePageAction()
                    page.evaluateJavascript("window.__onePageTools.activate(${row.getInt("id")},${JSONObject.quote(row.getString("label"))});") { answer ->
                        if (!host.valid() || host.page !== page) return@evaluateJavascript
                        if (answer != "true" && page.url == url) NativeUi.notice(activity, "列表已变化，请刷新后再选")
                        host.pageActionFinished()
                    }
                }
                val rows = mutableListOf<BrowserDropdown.Row>()
                if (groups.length() > 1) rows += BrowserDropdown.Row(group.optString("label"), value = "${index + 1}/${groups.length()}") { showGroup((index + 1) % groups.length()) }
                val current = (0 until items.length()).firstOrNull { items.getJSONObject(it).optBoolean("selected") }
                if (current != null && current > 0) rows += BrowserDropdown.Row("上一个") { activate(current - 1) }
                if (current != null && current < items.length() - 1) rows += BrowserDropdown.Row("下一个") { activate(current + 1) }
                for (i in start until minOf(start + 40, items.length())) {
                    val row = items.getJSONObject(i)
                    rows += BrowserDropdown.Row(row.getString("label"), checked = row.optBoolean("selected")) { activate(i) }
                }
                if (start > 0) rows += BrowserDropdown.Row("上一页") { showGroup(index, (start - 40).coerceAtLeast(0)) }
                if (start + 40 < items.length()) rows += BrowserDropdown.Row("下一页") { showGroup(index, start + 40) }
                rows += BrowserDropdown.Row("重新识别") { playlist(anchor) }
                if (!anchor.isAttachedToWindow) return
                dropdown.show(activity, anchor, 232, rows, showAbove = true)
            }
            showGroup(0)
        }
    }

    private fun showGeckoDialog(builder: AlertDialog.Builder) =
        NativeUi.show(builder, browserStyle = true)

    private fun promptInstallGeckoPlugin() {
        showGeckoDialog(AlertDialog.Builder(activity)
            .setTitle("安装增强浏览引擎插件 (GeckoView)")
            .setMessage("用于老旧电视 WebView 升级（Android 4.4+），约 57 MB，独立选装。")
            .setPositiveButton("下载并安装") { _, _ -> startGeckoPluginDownload() }
            .setNegativeButton("取消", null))
    }

    private fun uninstallGeckoPlugin() {
        showGeckoDialog(AlertDialog.Builder(activity)
            .setTitle("卸载增强浏览引擎插件")
            .setMessage("卸载后将无法使用 Gecko 增强引擎，浏览器会恢复使用系统 WebView。")
            .setPositiveButton("卸载") { _, _ ->
                try {
                    val intent = Intent(Intent.ACTION_DELETE).apply {
                        data = Uri.parse("package:${GeckoPluginBridge.PLUGIN_PACKAGE}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    activity.startActivity(intent)
                } catch (_: Exception) {
                    NativeUi.notice(activity, "无法打开系统卸载页")
                }
            }
            .setNegativeButton("取消", null))
    }

    private var activeUpdateRequest: GithubUpdates.Request? = null
    private var activeUpdateDialog: AlertDialog? = null

    private fun checkGeckoPluginUpdate() {
        activeUpdateRequest?.cancel()
        activeUpdateDialog?.takeIf { it.isShowing }?.dismiss()
        val req = GithubUpdates.Request()
        activeUpdateRequest = req
        val progressDialog = showGeckoDialog(AlertDialog.Builder(activity)
            .setTitle("正在检查插件更新")
            .setMessage("正在获取插件信息，自动选择可用线路…")
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ -> req.cancel() })
        activeUpdateDialog = progressDialog
        val app = activity.applicationContext
        AppThreads.onNet(onRejected = {
            activity.runOnUiThread {
                if (activeUpdateRequest === req) { activeUpdateRequest = null; activeUpdateDialog = null }
                if (progressDialog.isShowing) progressDialog.dismiss()
                if (!activity.isFinishing && !activity.isDestroyed) NativeUi.notice(activity, "任务繁忙，请稍后重试")
            }
        }) {
            try {
                val release = req.geckoPlugin() ?: error("尚未在 Releases 找到适配当前设备架构的插件包")
                val info = GeckoPluginBridge.installedInfo(app)
                val installed = info?.versionName
                val code = info?.let { androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(it) }
                val prompt = GeckoPluginBridge.updatePrompt(installed, code, release) {
                    val local = GeckoPluginBridge.installedApkSha256(app) ?: error("无法核对已安装插件，请稍后重试")
                    req.pluginDigest(release).equals(local, ignoreCase = true)
                }
                activity.runOnUiThread {
                    if (activeUpdateRequest === req) { activeUpdateRequest = null; activeUpdateDialog = null }
                    if (progressDialog.isShowing) progressDialog.dismiss()
                    if (req.cancelled() || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    if (prompt == null) {
                        NativeUi.notice(activity, "插件已是最新版本")
                        return@runOnUiThread
                    }
                    showGeckoDialog(AlertDialog.Builder(activity)
                        .setTitle("浏览器插件")
                        .setMessage(prompt)
                        .setPositiveButton("下载并安装") { _, _ -> startGeckoPluginDownload(release) }
                        .setNegativeButton("取消", null))
                }
            } catch (e: Exception) {
                val cancelled = req.cancelled()
                activity.runOnUiThread {
                    if (activeUpdateRequest === req) { activeUpdateRequest = null; activeUpdateDialog = null }
                    if (progressDialog.isShowing) progressDialog.dismiss()
                    if (!cancelled && !activity.isFinishing && !activity.isDestroyed) {
                        NativeUi.notice(activity, e.message?.takeIf { it.isNotBlank() } ?: "检查更新失败，请稍后重试")
                    }
                }
            }
        }
    }

    private fun startGeckoPluginDownload(prefetched: GithubUpdates.Release? = null) {
        activeUpdateRequest?.cancel()
        activeUpdateDialog?.takeIf { it.isShowing }?.dismiss()
        val req = GithubUpdates.Request()
        activeUpdateRequest = req
        val row = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        val label = TextView(activity).apply { text = "正在连接，自动选择下载线路…"; gravity = Gravity.CENTER; NativeUi.textSize(this, 30f); setTextColor(GlassUi.colors(activity, true)) }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; progressDrawable = WheelProgressDrawable(activity) }
        row.addView(label); row.addView(bar, LinearLayout.LayoutParams(-1, (6 * NativeUi.scale(activity)).toInt().coerceAtLeast(4)))
        val progressDialog = showGeckoDialog(AlertDialog.Builder(activity).setTitle("正在下载增强引擎插件").setView(row).setOnCancelListener { req.cancel() }.setNegativeButton("取消") { _, _ -> req.cancel() })
        activeUpdateDialog = progressDialog
        val app = activity.applicationContext
        AppThreads.onNet(onRejected = {
            activity.runOnUiThread {
                if (activeUpdateRequest === req) { activeUpdateRequest = null; activeUpdateDialog = null }
                if (progressDialog.isShowing) progressDialog.dismiss()
                if (!activity.isFinishing && !activity.isDestroyed) NativeUi.notice(activity, "任务繁忙，请稍后重试")
            }
        }) {
            try {
                val release = prefetched ?: req.geckoPlugin() ?: error("尚未在 Releases 找到适配当前设备架构的插件包")
                val sizeMb = String.format(java.util.Locale.ROOT, "%.1f MB", release.size / (1024.0 * 1024.0))
                activity.runOnUiThread {
                    if (progressDialog.isShowing) label.text = "下载中 · 0%（$sizeMb）"
                }
                val file = req.downloadGeckoPlugin(app, release) { pct ->
                    activity.runOnUiThread {
                        if (progressDialog.isShowing) { bar.progress = pct; label.text = "下载中 · $pct%（$sizeMb）" }
                    }
                }
                activity.runOnUiThread {
                    if (activeUpdateRequest === req) { activeUpdateRequest = null; activeUpdateDialog = null }
                    if (progressDialog.isShowing) progressDialog.dismiss()
                    if (!req.cancelled() && !activity.isFinishing && !activity.isDestroyed) {
                        ApkInstaller.of(activity).request(file)
                    }
                }
            } catch (e: Exception) {
                val cancelled = req.cancelled()
                activity.runOnUiThread {
                    if (activeUpdateRequest === req) { activeUpdateRequest = null; activeUpdateDialog = null }
                    if (progressDialog.isShowing) progressDialog.dismiss()
                    if (!cancelled && !activity.isFinishing && !activity.isDestroyed) {
                        showGeckoDialog(AlertDialog.Builder(activity).setTitle("下载未完成").setMessage(e.message?.takeIf { it.isNotBlank() } ?: "插件下载失败").setPositiveButton("重试") { _, _ -> startGeckoPluginDownload(prefetched) }.setNegativeButton("关闭", null))
                    }
                }
            }
        }
    }
}
