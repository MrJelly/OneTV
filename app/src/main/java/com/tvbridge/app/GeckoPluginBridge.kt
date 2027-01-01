package com.tvbridge.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.ResultReceiver
import java.security.MessageDigest

object GeckoPluginBridge {
    const val PLUGIN_PACKAGE = "com.tvbridge.app.gecko"
    const val PLUGIN_ACTIVITY = "com.tvbridge.app.gecko.GeckoBrowserActivity"
    const val ACTION_OPEN = "com.tvbridge.app.action.OPEN_GECKO_BROWSER"
    const val ACTION_PLAY_SNIFFED = "com.tvbridge.app.action.PLAY_SNIFFED_VIDEO"
    const val EXTRA_URL = GeckoLaunch.EXTRA_URL
    const val EXTRA_DESKTOP = GeckoLaunch.EXTRA_DESKTOP
    private const val EXTRA_POINTER = GeckoLaunch.EXTRA_POINTER
    const val EXTRA_HOST_PACKAGE = GeckoLaunch.EXTRA_HOST_PACKAGE
    const val EXTRA_AUTO_TAKEOVER = GeckoLaunch.EXTRA_AUTO_TAKEOVER
    const val EXTRA_STREAM_URL = "extra_stream_url"
    const val EXTRA_REFERER = "extra_referer"
    const val EXTRA_ORIGIN = "extra_origin"
    const val EXTRA_UA = "extra_ua"
    const val EXTRA_TITLE = "extra_title"
    const val EXTRA_RETURN_URL = "extra_return_url"
    const val EXTRA_RETURN_DESKTOP = "extra_return_desktop"

    private var remote: ResultReceiver? = null
    private var remoteOwner: ResultReceiver? = null
    @Volatile private var remoteUpdatedAt = 0L
    @Volatile private var latestRemoteState: String? = null
    val remoteState: String? get() =
        latestRemoteState?.takeIf { android.os.SystemClock.uptimeMillis() - remoteUpdatedAt < 12_000L }

    fun clearRemoteConnection() {
        remote = null
        remoteOwner = null
        latestRemoteState = null
    }

    fun remoteCommand(command: String, value: String = ""): Boolean {
        val endpoint = remote ?: return false
        if (remoteState == null || command !in remoteCommands) return false
        endpoint.send(0, Bundle().apply {
            putString("command", command)
            putString("value", value)
        })
        return true
    }

    private val remoteCommands = setOf(
        "browserOpen", "browserNavigate", "browserHome", "browserReload", "browserBack", "browserForward",
        "browserBookmark", "browserPageTools", "browserPlaylist", "browserDesktopUa", "browserPlay",
        "browserFullscreen", "browserToggle", "browserStop", "browserRewind", "browserFastForward", "browserSeek",
        "browserSpeed", "browserLoop", "browserFit", "browserOriginal", "browserInspect", "browserChooseItem",
        "browserChooseVideo", "browserClearSelection",
        "browserTouchMove", "browserTouchScroll", "browserTouchClick", "browserSettingsChanged",
        "up", "down", "left", "right", "ok", "menu", "back", "home", "inputText"
    )

    fun parseChromeMajor(versionOrUa: String?): Int? {
        if (versionOrUa.isNullOrBlank()) return null
        val match = Regex("(?:Chrome/|Chromium/|^)(\\d+)(?:\\.|$)").find(versionOrUa.trim())
            ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    fun isWebViewOutdated(sdkInt: Int, chromeMajor: Int?): Boolean {
        if (chromeMajor != null) return chromeMajor < 85
        return sdkInt in 19..25
    }

    // The optional, KitKat-compatible runtime is built for 4 KB pages. Check the OS, never the brand.
    private val pageBytes by lazy {
        if (Build.VERSION.SDK_INT >= 35) runCatching {
            android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE)
        }.getOrDefault(0L) else 4096L
    }

    internal fun compatible(sdk: Int, page: Long, installed: Boolean): Boolean =
        sdk >= 19 && (page <= 4096L || (installed && sdk >= 36 && page == 16384L))

    // Android 16 can run an existing plugin in page-size compatibility mode.
    fun canInstall() = compatible(Build.VERSION.SDK_INT, pageBytes, installed = false)
    fun canLaunch() = compatible(Build.VERSION.SDK_INT, pageBytes, installed = true)

    fun isInstalled(context: Context): Boolean {
        val pm = context.packageManager
        val ownSig = signingSha256(pm, context.packageName) ?: return false
        val pluginSig = signingSha256(pm, PLUGIN_PACKAGE) ?: return false
        if (!ownSig.contentEquals(pluginSig)) return false
        val probe = Intent(ACTION_OPEN).setComponent(ComponentName(PLUGIN_PACKAGE, PLUGIN_ACTIVITY))
        return runCatching { pm.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY) != null }.getOrDefault(false)
    }

    fun installedVersion(context: Context) = installedInfo(context)?.versionName

    fun installedInfo(context: Context): android.content.pm.PackageInfo? {
        if (!isInstalled(context)) return null
        return runCatching {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(PLUGIN_PACKAGE, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(PLUGIN_PACKAGE, 0)
            }
            info
        }.getOrNull()
    }

    fun installedApkSha256(context: Context): String? {
        if (!isInstalled(context)) return null
        return runCatching {
            val pm = context.packageManager
            val path = pm.getApplicationInfo(PLUGIN_PACKAGE, 0).sourceDir
            val digest = MessageDigest.getInstance("SHA-256")
            java.io.FileInputStream(java.io.File(path)).use { input ->
                val buffer = ByteArray(8192)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }.getOrNull()
    }

    fun displayVersion(version: String?): String = version?.takeIf { it.isNotBlank() } ?: "未知"

    internal fun updatePrompt(
        installed: String?, code: Long?, release: GithubUpdates.Release, sameFile: () -> Boolean
    ): String? {
        val candidate = release.pluginCode
        fun label(name: String?, build: Long?) = displayVersion(name) + (build?.let { "（构建 $it）" } ?: "")
        if (code == null) return "安装插件 ${label(release.version, candidate)}？"
        val comparison = when {
            candidate != null && candidate != code -> candidate.compareTo(code)
            installed != null && GithubUpdates.newer(installed, release.version) -> -1
            installed != null && GithubUpdates.newer(release.version, installed) -> 1
            else -> 0
        }
        if (comparison < 0) return null
        if (comparison == 0) {
            if (sameFile()) return null
            return "插件 ${label(release.version, candidate)} 的安装文件与已发布的文件不同。是否重新下载并安装？"
        }
        return "当前版本为 ${label(installed, code)}\n新版本为 ${label(release.version, candidate)}\n\n是否下载并安装？"
    }

    fun launch(context: Context, url: String, desktop: Boolean, autoTakeover: Boolean = true, resumePositionMs: Long = 0L): Boolean {
        val uri = android.net.Uri.parse(url.trim())
        if ((uri.scheme != "http" && uri.scheme != "https") || uri.host.isNullOrEmpty()) return false
        if (!canLaunch() || !isInstalled(context)) return false
        val app = context.applicationContext
        val intent = Intent(ACTION_OPEN).apply {
            component = ComponentName(PLUGIN_PACKAGE, PLUGIN_ACTIVITY)
            putExtra(EXTRA_URL, url.trim())
            putExtra(GeckoLaunch.EXTRA_SEARCH_ENGINE, BrowserStores(app).settings.engine())
            putExtra(EXTRA_DESKTOP, desktop)
            putExtra(EXTRA_AUTO_TAKEOVER, autoTakeover)
            if (resumePositionMs > 0L) putExtra("extra_resume_position_ms", resumePositionMs)
            putExtra(EXTRA_HOST_PACKAGE, context.packageName)
            val receiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
                override fun onReceiveResult(resultCode: Int, data: Bundle?) {
                    val payload = data ?: return
                    when (payload.getString("operation")) {
                        "attach" -> {
                            remote = payload.getParcelable("endpoint")
                            remoteOwner = this
                            remoteUpdatedAt = android.os.SystemClock.uptimeMillis()
                            latestRemoteState = "{}"
                            return
                        }
                        "detach" -> {
                            if (remoteOwner === this) {
                                clearRemoteConnection()
                            }
                            return
                        }
                        "state" -> {
                            if (remoteOwner === this) {
                                remoteUpdatedAt = android.os.SystemClock.uptimeMillis()
                                latestRemoteState = payload.getString("state")?.take(64_000)
                            }
                            return
                        }
                    }
                    val reply = payload.getParcelable<ResultReceiver>("reply") ?: return
                    payload.getString("operation")?.let { operation ->
                        val stores = BrowserStores(app)
                        val url = payload.getString("url").orEmpty().take(2000)
                        val title = payload.getString("title").orEmpty().take(100)
                        val result = Bundle()
                        when (operation) {
                            "managePlugin" -> result.putBoolean("opened", runCatching {
                                app.startActivity(Intent(app, BrowserActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    .putExtra("manage_gecko_plugin", true))
                            }.isSuccess)
                            "resolve" -> result.putString("url", BrowserNavigation.resolve(url, stores.settings.engine()))
                            "visit" -> stores.history.record(url, title)
                            "visitTitle" -> stores.history.record(url, title, updateTitleOnly=true)
                            "history" -> result.putString("items", stores.history.toJson().toString())
                            "removeHistory" -> stores.history.remove(url)
                            "clearHistory" -> stores.history.clear()
                            "bookmarks" -> result.putString("items", org.json.JSONArray().apply {
                                stores.bookmarks.all().forEach { put(org.json.JSONObject().put("url", it.url).put("title", it.title)) }
                            }.toString())
                            "bookmark" -> result.putString("result", stores.bookmarks.toggle(url, title).name)
                            "removeBookmark" -> stores.bookmarks.remove(url)
                            "isBookmarked" -> result.putBoolean("checked", stores.bookmarks.contains(url))
                            "settings" -> {
                                result.putString("engine", stores.settings.engine())
                                result.putBoolean("autoFullscreen", stores.settings.autoFullscreen())
                                result.putBoolean("directFocus", stores.settings.directFocus())
                                result.putBoolean("siteFilter", stores.settings.siteFilter(url))
                                result.putBoolean("playbackNative", stores.settings.playbackNative())
                                result.putStringArrayList("blockedHosts", ArrayList(BrowserAdFilter.blockedHosts))
                            }
                            "setDirectFocus" -> stores.settings.setDirectFocus(payload.getBoolean("enabled"))
                            "setSiteFilter" -> stores.settings.setSiteFilter(url, payload.getBoolean("enabled"))
                            "setEngine" -> stores.settings.setEngine(url)
                            "setAutoFullscreen" -> stores.settings.setAutoFullscreen(payload.getBoolean("enabled"))
                            "setPlaybackNative" -> stores.settings.setPlaybackNative(payload.getBoolean("enabled"))
                            "disableGecko" -> stores.settings.setUseGeckoPlugin(false)
                            "recoveryFailed" -> if (url == "crash" || url == "killed") {
                                CrashReporter.signal(app, CrashReporter.Signal.GECKO_RECOVERY_FAILED, detail = "reason=$url stage=session")
                            }
                            "loadSignal" -> if (url in setOf("start_timeout", "paint_timeout", "load_error_retry", "load_error_final")) {
                                CrashReporter.signal(app, CrashReporter.Signal.GECKO_LOAD_ERROR, detail = "branch=$url stage=plugin")
                            }
                            else -> return
                        }
                        reply.send(1, result)
                        return
                    }
                    if (GlobalPointer.enabled) {
                        GlobalPointer.move(payload.getFloat("dx"), payload.getFloat("dy"))
                        val (x, y) = GlobalPointer.position()
                        reply.send(1, Bundle().apply {
                            putInt("x", x)
                            putInt("y", y)
                        })
                    } else reply.send(0, null)
                }
            }
            val parcel = Parcel.obtain()
            try {
                receiver.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                putExtra(EXTRA_POINTER, ResultReceiver.CREATOR.createFromParcel(parcel))
            } finally {
                parcel.recycle()
            }
        }
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    private fun signingSha256(pm: PackageManager, pkg: String): ByteArray? = runCatching {
        val certBytes = if (Build.VERSION.SDK_INT >= 28) {
            val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
            val signing = info.signingInfo ?: return null
            val signers = if (signing.hasMultipleSigners()) signing.apkContentsSigners else signing.signingCertificateHistory
            signers?.firstOrNull()?.toByteArray()
        } else {
            val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
            info.signatures?.firstOrNull()?.toByteArray()
        } ?: return null
        MessageDigest.getInstance("SHA-256").digest(certBytes)
    }.getOrNull()
}
