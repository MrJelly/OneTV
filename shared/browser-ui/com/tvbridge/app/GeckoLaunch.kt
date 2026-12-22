package com.tvbridge.app

internal object GeckoLaunch {
    const val EXTRA_URL = "extra_url"
    const val EXTRA_DESKTOP = "extra_desktop"
    const val EXTRA_AUTO_TAKEOVER = "extra_auto_takeover"
    const val EXTRA_HOST_PACKAGE = "extra_host_package"
    const val EXTRA_SEARCH_ENGINE = "extra_search_engine"
    const val EXTRA_POINTER = "extra_pointer"

    enum class Action { LOAD_PAGE, OPEN_SESSION, OPEN_CURRENT, NONE }

    fun webUrl(value: String?): String? = value?.trim()?.takeIf { url ->
        url.none { it.isWhitespace() || it.isISOControl() } &&
            Regex("(?i)^https?://[^/?#]+").containsMatchIn(url)
    }

    fun initialUrl(intentUrl: String?, savedUrl: String?): String =
        webUrl(savedUrl) ?: webUrl(intentUrl).orEmpty()

    fun newIntentAction(url: String, sessionOpen: Boolean, sessionMounted: Boolean, optionsChanged: Boolean): Action = when {
        optionsChanged -> Action.OPEN_SESSION
        url.isNotEmpty() -> Action.LOAD_PAGE
        !sessionOpen || !sessionMounted -> Action.OPEN_CURRENT
        else -> Action.NONE
    }

    fun loadPageNeedsSession(sessionOpen: Boolean, sessionMounted: Boolean): Boolean =
        !sessionOpen || !sessionMounted

    fun resumeNeedsSession(sessionOpen: Boolean, sessionMounted: Boolean, currentUrl: String): Boolean =
        (!sessionOpen || !sessionMounted) && currentUrl.isNotEmpty()

    fun watchdogShouldRetry(
        tokenCurrent: Boolean,
        finishing: Boolean,
        exiting: Boolean,
        alreadyRetried: Boolean,
        navigating: Boolean,
        urlCurrent: Boolean
    ): Boolean = tokenCurrent && !finishing && !exiting && !alreadyRetried && navigating && urlCurrent
}
