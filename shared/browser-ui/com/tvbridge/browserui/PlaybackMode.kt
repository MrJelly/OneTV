package com.tvbridge.browserui

object PlaybackMode {
    const val GLOBAL_NATIVE = "native"
    const val GLOBAL_WEB = "web"
    const val SITE_FOLLOW = "follow"
    const val SITE_NATIVE = "native"
    const val SITE_WEB = "web"
    const val NOTE = "三角始终网页全屏；本次切换不改档位"

    fun global(value: String?) = if (value == GLOBAL_NATIVE) GLOBAL_NATIVE else GLOBAL_WEB
    fun site(value: String?) = when (value) {
        SITE_NATIVE -> SITE_NATIVE
        SITE_WEB -> SITE_WEB
        else -> SITE_FOLLOW
    }
    fun resolveNative(global: String?, site: String?) = when (site(site)) {
        SITE_NATIVE -> true
        SITE_WEB -> false
        else -> global(global) == GLOBAL_NATIVE
    }
    fun globalLabel(value: String?) = if (global(value) == GLOBAL_NATIVE) "原生优先" else "网页播放"
    fun siteLabel(value: String?) = when (site(value)) {
        SITE_NATIVE -> "本站原生"
        SITE_WEB -> "本站网页"
        else -> "跟随全局"
    }
    fun effectiveLabel(global: String?, site: String?) =
        if (resolveNative(global, site)) "原生优先" else "网页播放"
}
