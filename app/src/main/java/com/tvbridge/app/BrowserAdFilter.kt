package com.tvbridge.app

import java.util.Locale

object BrowserAdFilter {
    internal val blockedHosts = setOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "google-analytics.com",
        "googletagmanager.com",
        "adservice.google.com",
        "hm.baidu.com",
        "cpro.baidu.com",
        "pos.baidu.com",
        "eclick.baidu.com",
        "dup.baidustatic.com",
        "cnzz.com",
        "umeng.com",
        "tanx.com",
        "mmstat.com",
        "mediav.com",
        "gdt.qq.com",
        "l.qq.com",
        "taboola.com",
        "outbrain.com"
    )

    fun shouldBlock(host: String?): Boolean {
        val clean = host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (clean.isEmpty()) return false
        var candidate = clean
        while (true) {
            if (candidate in blockedHosts) return true
            val dot = candidate.indexOf('.')
            if (dot < 0 || dot == candidate.lastIndex) return false
            candidate = candidate.substring(dot + 1)
        }
    }
}
