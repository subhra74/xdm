// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.os.SystemClock
import android.webkit.WebResourceRequest
import android.webkit.WebView

/**
 * What the browser reports from its native hooks: [ObservedRequests] keeps recent requests for
 * downloads, and media capture (`xdm.android.capture`) builds on them.
 */
interface BrowserEvents {
    /** Called on the main thread right after [tab]'s WebView is created, before it loads anything. */
    fun onWebViewCreated(tab: BrowserTab, webView: WebView) {}

    /** Called on a WebView IO thread for every request the page makes (ad-blocked ones excluded); must return quickly. */
    fun onRequest(tab: BrowserTab, request: WebResourceRequest) {}

    /** Called on the main thread when [tab]'s main frame starts loading [url]. */
    fun onPageStarted(tab: BrowserTab, url: String) {}

    /** Called on the main thread when [tab]'s title changed. */
    fun onTitleChanged(tab: BrowserTab) {}

    /** Called on the main thread when [tab] is closed. */
    fun onTabClosed(tab: BrowserTab) {}

    /** Called on the main thread when a page hands over a download. */
    fun onDownloadStart(tab: BrowserTab, url: String, userAgent: String?, contentDisposition: String?, mimeType: String?, contentLength: Long) {}

    companion object {
        val NONE = object : BrowserEvents {}
    }
}

/**
 * Recent GET requests by URL, so a download the WebView hands over can be matched with the
 * request that started it (its headers, frame and tab). Bounded in size and age.
 */
class ObservedRequests(private val capacity: Int = 512, private val maxAgeMs: Long = 5 * 60_000L) : BrowserEvents {
    class Entry(val url: String, val tabId: Long, val mainFrame: Boolean, val headers: Map<String, String>, val time: Long)

    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?) = size > capacity
    }

    override fun onRequest(tab: BrowserTab, request: WebResourceRequest) {
        if (!request.method.equals("GET", ignoreCase = true)) return
        val url = request.url.toString()
        val entry = Entry(url, tab.id, request.isForMainFrame, request.requestHeaders ?: emptyMap(), SystemClock.elapsedRealtime())
        synchronized(entries) { entries[url] = entry }
    }

    fun find(url: String): Entry? = synchronized(entries) {
        val entry = entries[url] ?: return null
        if (SystemClock.elapsedRealtime() - entry.time > maxAgeMs) {
            entries.remove(url)
            null
        } else {
            entry
        }
    }

    override fun onTabClosed(tab: BrowserTab) {
        synchronized(entries) { entries.values.removeAll { it.tabId == tab.id } }
    }
}
