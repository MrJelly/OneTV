package com.tvbridge.app

internal object GeckoLaunch {
    const val EXTRA_URL = "extra_url"
    const val EXTRA_DESKTOP = "extra_desktop"
    const val EXTRA_AUTO_TAKEOVER = "extra_auto_takeover"
    const val EXTRA_HOST_PACKAGE = "extra_host_package"
    const val EXTRA_SEARCH_ENGINE = "extra_search_engine"
    const val EXTRA_POINTER = "extra_pointer"

    enum class Action { LOAD_PAGE, OPEN_SESSION, OPEN_CURRENT, REATTACH, NONE }

    fun webUrl(value: String?): String? = value?.trim()?.takeIf { url ->
        url.none { it.isWhitespace() || it.isISOControl() } &&
            Regex("(?i)^https?://[^/?#]+").containsMatchIn(url)
    }

    fun initialUrl(intentUrl: String?, savedUrl: String?): String =
        webUrl(savedUrl) ?: webUrl(intentUrl).orEmpty()

    fun newIntentAction(url: String, sessionOpen: Boolean, sessionMounted: Boolean, optionsChanged: Boolean): Action = when {
        optionsChanged -> Action.OPEN_SESSION
        url.isNotEmpty() -> Action.LOAD_PAGE
        sessionOpen && !sessionMounted -> Action.REATTACH
        !sessionOpen -> Action.OPEN_CURRENT
        else -> Action.NONE
    }

    fun loadPageNeedsSession(sessionOpen: Boolean, sessionMounted: Boolean): Boolean =
        !sessionOpen

    fun resumeReattaches(sessionOpen: Boolean, sessionMounted: Boolean): Boolean =
        sessionOpen && !sessionMounted

    fun resumeNeedsSession(sessionOpen: Boolean, sessionMounted: Boolean, currentUrl: String): Boolean =
        !sessionOpen && currentUrl.isNotEmpty()

    fun watchdogShouldRetry(
        tokenCurrent: Boolean,
        finishing: Boolean,
        exiting: Boolean,
        alreadyRetried: Boolean,
        navigating: Boolean,
        urlCurrent: Boolean
    ): Boolean = tokenCurrent && !finishing && !exiting && !alreadyRetried && navigating && urlCurrent

    fun paintWatchdogShouldRetry(
        tokenCurrent: Boolean,
        finishing: Boolean,
        exiting: Boolean,
        alreadyRetried: Boolean,
        painted: Boolean,
        urlCurrent: Boolean
    ): Boolean = tokenCurrent && !finishing && !exiting && !alreadyRetried && !painted && urlCurrent

    fun loadErrorShouldRetry(
        finishing: Boolean,
        exiting: Boolean,
        alreadyRetried: Boolean,
        urlCurrent: Boolean
    ): Boolean = !finishing && !exiting && !alreadyRetried && urlCurrent

    fun manualLoadNeedsFreshSession(sameUrl: Boolean, painted: Boolean, hasSession: Boolean): Boolean =
        hasSession && sameUrl && !painted

    enum class LoadAction { NONE, DEFER, RETRY, FINAL }

    fun loadErrorMessage(category: Int, code: Int): String = when {
        category == 6 && code == 38 -> "网页打不开：电视的网络代理拒绝了连接，请关闭代理或检查代理设置后重试"
        category == 6 -> "网页打不开：电视的网络代理有问题，请关闭代理或检查代理设置后重试"
        code == 37 -> "网页打不开：找不到这个网站地址，请检查网址或网络后重试"
        code == 53 -> "网页打不开：网址格式不对，请检查后重试"
        category == 2 -> "网页打不开：网站安全证书有问题，请检查电视系统时间后重试"
        category == 3 -> "网页打不开：网络连接中断或超时，请检查网络后重试"
        else -> "网页加载失败，请检查网络后重试（类别 $category，代码 $code）"
    }

    class Navigation(val epoch: Int, val url: String, private val previousUrl: String, alreadyRetried: Boolean = false) {
        var started = false
            private set
        var painted = false
            private set
        var retried = alreadyRetried
        var location = url
            private set

        fun onStart(candidate: String): Boolean {
            if (candidate.isEmpty() || candidate == "about:blank" || painted) return false
            if (!started && candidate != url && candidate == previousUrl) return false
            started = true
            location = candidate
            return true
        }

        fun onLocation(candidate: String): Boolean {
            if (candidate.isEmpty() || candidate == "about:blank" || painted) return false
            if (!started && candidate != url && candidate == previousUrl) return false
            started = true
            location = candidate
            return true
        }

        fun onPaint(): Boolean {
            if (!started || painted) return false
            painted = true
            return true
        }

        fun errorMatches(uri: String?): Boolean =
            !uri.isNullOrEmpty() && (uri == url || uri == location)

        fun watchdogAction(paintPhase: Boolean, resumed: Boolean, finishing: Boolean, exiting: Boolean): LoadAction = when {
            painted || retried || finishing || exiting -> LoadAction.NONE
            !paintPhase && started -> LoadAction.NONE
            !resumed -> LoadAction.DEFER
            else -> LoadAction.RETRY
        }

        fun loadErrorAction(uri: String?, resumed: Boolean, finishing: Boolean, exiting: Boolean): LoadAction = when {
            !errorMatches(uri) || finishing || exiting -> LoadAction.NONE
            !resumed -> LoadAction.DEFER
            retried -> LoadAction.FINAL
            else -> LoadAction.RETRY
        }
    }
}
