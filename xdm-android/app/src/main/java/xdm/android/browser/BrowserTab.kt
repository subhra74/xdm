// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One browser tab. Only a few tabs hold a live [webView]; the others keep [savedState] and get a
 * new WebView when they are shown again (see [TabManager]).
 */
class BrowserTab(val id: Long, val incognito: Boolean) {
    /** Last committed URL; "" for a tab that never loaded anything. */
    var url = ""
    /** Read by media capture off the main thread. */
    @Volatile
    var title = ""
    var webView: WebView? = null
    var savedState: Bundle? = null
    var progress = 100
    var loading = false
    var desktopMode = false

    /** Where this tab's cookies live (the private profile's store for incognito); set with its WebView. */
    @Volatile
    var cookies: CookieManager? = null

    /** The user agent its WebView sends, for requests XDM makes on the page's behalf. */
    @Volatile
    var userAgent: String? = null

    /** The new tab page is shown over the WebView (or instead of it, before the first load). */
    var showingHome = true

    /** The tab that opened this one as a popup; Back on its first page returns there. */
    var opener: BrowserTab? = null

    /** Opened for another app's link: Back on its first page closes it and returns to that app. */
    var openedByApp = false

    var lastUsed = 0L

    /**
     * Main-frame URL as last seen on the WebView's IO thread; the request hooks need it to tell
     * third-party requests apart, and [url] is only updated later on the main thread.
     */
    @Volatile
    var pageUrl = ""

    /** Requests the ad blocker stopped on the current page (counted on IO threads). */
    val blocked = AtomicInteger()
    internal val blockedUpdatePending = AtomicBoolean()

    /** A popup whose first top-level URL hasn't been seen yet (set and read on different threads). */
    @Volatile
    internal var awaitingTarget = false

    /** The user's last tap, as the page script saw it (see [PageScript]). */
    var lastTap: TapInfo? = null

    /** When a popup from the user's tap was last stopped; a cross-site jump right after it is a tab-under. */
    var popupStoppedAt = 0L

    /** Popups, redirects and app links the page started without a tap, newest first. */
    val held = ArrayList<HeldItem>()

    /** The held-popup chip was shown on the current page; later holds without a tap only count on the badge. */
    var popupChipShown = false

    /** The current page has finished loading; redirects after that without a tap are suspect. */
    var pageFinished = false

    /**
     * "host|certificate fingerprint" the user went back from: the error page's own follow-up requests
     * (its icon, a retry) are refused without asking again until the next page load. Set on the main
     * thread, cleared on a WebView IO thread.
     */
    @Volatile
    internal var certDeclined: String? = null

    /** JavaScript dialogs the current page has shown, and whether the user stopped them. */
    var dialogCount = 0
    var dialogsStopped = false

    val canGoBack: Boolean
        get() = (showingHome && webView?.url != null) || webView?.canGoBack() == true || opener != null

    val canGoForward: Boolean
        get() = !showingHome && webView?.canGoForward() == true
}
