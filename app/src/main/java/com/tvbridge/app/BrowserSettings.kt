package com.tvbridge.app

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.net.URI
import java.util.Locale

internal class BrowserSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("browser-settings", Context.MODE_PRIVATE)
    fun engine() = prefs.getString("search_engine", "bing")?.takeIf { it in BrowserNavigation.engines } ?: "bing"
    fun autoFullscreen() = prefs.getBoolean("auto_fullscreen", false)
    private fun siteKey(url:String)=runCatching{val uri=URI(url);if(uri.scheme !in listOf("http","https")||uri.host.isNullOrEmpty())null else "site_compat:${uri.scheme}://${uri.host.lowercase(Locale.ROOT)}:${uri.port.takeIf{it!=-1}?:if(uri.scheme=="https")443 else 80}"}.getOrNull()
    fun siteCompatibility(url:String)=siteKey(url)?.let{prefs.getBoolean(it,false)}?:false
    fun setSiteCompatibility(url:String,enabled:Boolean){siteKey(url)?.let{prefs.edit().putBoolean(it,enabled).apply()}}
    private fun filterKey(url:String)=siteKey(url)?.replaceFirst("site_compat:","site_filter:")
    fun siteFilter(url:String)=filterKey(url)?.let{prefs.getBoolean(it,false)}?:false
    fun setSiteFilter(url:String,enabled:Boolean){filterKey(url)?.let{prefs.edit().putBoolean(it,enabled).apply()}}
    fun directFocus()=prefs.getBoolean("direct_focus",false)
    fun setDirectFocus(enabled:Boolean){prefs.edit().putBoolean("direct_focus",enabled).apply()}
    fun useGeckoPlugin()=prefs.getBoolean("use_gecko_plugin", Build.VERSION.SDK_INT >= 21)
    fun setUseGeckoPlugin(enabled:Boolean){prefs.edit().putBoolean("use_gecko_plugin",enabled).apply()}
    fun setEngine(engine: String): Boolean {
        if (engine !in BrowserNavigation.engines) return false
        prefs.edit().putString("search_engine", engine).apply(); return true
    }
    fun setAutoFullscreen(enabled: Boolean) { prefs.edit().putBoolean("auto_fullscreen", enabled).apply() }
    fun playbackNative() = prefs.getString("playback_global", "web") == "native"
    fun setPlaybackNative(native: Boolean) { prefs.edit().putString("playback_global", if (native) "native" else "web").apply() }
    fun snapshot() = JSONObject().put("searchEngine", engine()).put("autoFullscreen", autoFullscreen())
}
