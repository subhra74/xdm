// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.capture

import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebView
import org.json.JSONObject
import xdm.android.browser.BrowserEvents
import xdm.android.browser.BrowserTab
import xdm.android.browser.ObservedRequests
import xdm.capture.BilibiliCdnRule
import xdm.capture.BlockedSites
import xdm.capture.CaptureContext
import xdm.capture.CaptureHandler
import xdm.capture.ExtensionMessage
import xdm.capture.MediaFilter
import xdm.capture.MetaCdnRule
import xdm.capture.SafeStr
import xdm.capture.VideoHelper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Media capture in the browser: the extension's job on the desktop, from four sources that each
 * see part of what a page loads, all ending in the shared [CaptureHandler]:
 *
 * - **A, native hooks** ([onRequest]): every request with its headers, never a sub-resource's
 *   response. Split-track CDN requests (Facebook, Instagram, bilibili) go straight to capture, which
 *   probes them itself.
 * - **B, the page script** ([MediaScript]): response headers of `fetch`/XHR loads, and manifest
 *   text, joined with A's request headers by URL.
 * - **C, the manifest fetch**: a manifest A saw that B never reported (loaded by a worker, or a
 *   body the script couldn't read) goes to capture without a body, and the capture module fetches
 *   it as it does for the desktop extension.
 * - **D, one probe**: a file a media element plays (the script's `<video>` report, or A's
 *   `Range: bytes=0-` request when B didn't report it within [RANGE_WAIT_MS]) is asked for its first
 *   byte to learn its type and size. B's report for the URL cancels A's waiting probe.
 *
 * Each URL is handed over once per page. All work runs on one ordered thread, so a page's clear
 * never overtakes its captures; probes run on a small pool of their own.
 */
class MediaCapture(private val observed: ObservedRequests) : BrowserEvents {
    /** What has been handed to capture on a tab's current page; replaced when the page changes. */
    private class PageState(val blocked: Boolean) {
        private val handled = object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > MAX_URLS_PER_PAGE
        }

        /** A `Range: bytes=0-` request's fallback probe, waiting for the script's report, by URL. */
        private val fallbacks = HashMap<String, ScheduledFuture<*>>()

        /** True the first time [key] is claimed on this page. */
        @Synchronized
        fun claim(key: String): Boolean = handled.put(key, true) == null

        /** Starts [key]'s fallback with [schedule], unless it is already handled or waiting. */
        @Synchronized
        fun startFallback(key: String, schedule: () -> ScheduledFuture<*>) {
            if (handled.containsKey(key) || fallbacks.containsKey(key) || fallbacks.size >= MAX_URLS_PER_PAGE) return
            fallbacks[key] = schedule()
        }

        /** Called by the fallback when it fires: false if the script's report cancelled it meanwhile. */
        @Synchronized
        fun fallbackDue(key: String): Boolean = fallbacks.remove(key) != null

        /** The script reported [key]: its fallback is not needed. */
        @Synchronized
        fun cancelFallback(key: String) {
            fallbacks.remove(key)?.cancel(false)
        }

        /** The tab left this page. */
        @Synchronized
        fun cancelFallbacks() {
            fallbacks.values.forEach { it.cancel(false) }
            fallbacks.clear()
        }
    }

    private val pages = ConcurrentHashMap<Long, PageState>()

    private val worker = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "media-capture").apply { isDaemon = true } }.apply {
        removeOnCancelPolicy = true
    }

    /** Probes block on the network; a page full of media elements drops probes rather than queueing them. */
    private val probes = ThreadPoolExecutor(
        2, 2, 30L, TimeUnit.SECONDS, LinkedBlockingQueue(32),
        { r -> Thread(r, "media-probe").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }

    override fun onWebViewCreated(tab: BrowserTab, webView: WebView) {
        MediaScript.install(webView, CaptureContext.host.config) { onScriptMessage(tab, it) }
    }

    override fun onPageStarted(tab: BrowserTab, url: String) {
        pages.put(tab.id, PageState(BlockedSites.isBlockedUrl(url)))?.cancelFallbacks()
        val msg = ExtensionMessage(tabId = tab.id.toString(), tabUrl = url)
        worker.execute { CaptureHandler.onTabNavigated(msg) }
    }

    override fun onTitleChanged(tab: BrowserTab) {
        val title = tab.title.takeIf { it.isNotBlank() } ?: return
        val msg = ExtensionMessage(tabId = tab.id.toString(), tabUrl = tab.pageUrl, tabTitle = title)
        worker.execute { CaptureHandler.onTabUpdated(msg) }
    }

    override fun onTabClosed(tab: BrowserTab) {
        observed.onTabClosed(tab)
        pages.remove(tab.id)?.cancelFallbacks()
        // No page URL: the tab's captures are cleared whatever page it was on.
        val msg = ExtensionMessage(tabId = tab.id.toString())
        worker.execute { CaptureHandler.onTabNavigated(msg) }
    }

    override fun onDownloadStart(tab: BrowserTab, url: String, userAgent: String?, contentDisposition: String?, mimeType: String?, contentLength: Long) =
        observed.onDownloadStart(tab, url, userAgent, contentDisposition, mimeType, contentLength)

    /** Layer A, on a WebView IO thread: only sorts and schedules. */
    override fun onRequest(tab: BrowserTab, request: WebResourceRequest) {
        observed.onRequest(tab, request)
        if (request.isForMainFrame || !request.method.equals("GET", ignoreCase = true)) return
        val url = request.url.toString()
        if (!isWeb(url)) return
        val page = pageOf(tab) ?: return
        if (BlockedSites.isBlockedUrl(url)) return
        when {
            isManifestUrl(url) -> worker.schedule({ manifestFallback(tab, page, url) }, MANIFEST_WAIT_MS, TimeUnit.MILLISECONDS)
            // A <track> element's file never passes through fetch/XHR, so the script cannot report it;
            // one that did (with its text) claims the URL first.
            CaptureContext.host.config.detectSubtitles && MediaFilter.isSubtitle(url, null) ->
                worker.schedule({ manifestFallback(tab, page, url) }, MANIFEST_WAIT_MS, TimeUnit.MILLISECONDS)
            isSplitTrack(url) -> worker.execute { if (current(tab, page)) submit(tab, url, null, null, null) }
            startsAtZero(request.requestHeaders) -> page.startFallback(url) {
                worker.schedule({ rangeFallback(tab, page, url) }, RANGE_WAIT_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    /** Layer B (and the media-element half of D): a report from the page script, on the main thread. */
    private fun onScriptMessage(tab: BrowserTab, data: JSONObject) {
        val url = data.optString("u")
        if (!isWeb(url)) return
        val page = pageOf(tab) ?: return
        if (BlockedSites.isBlockedUrl(url)) return
        // The script knows what loaded this URL; A's guess is not needed.
        page.cancelFallback(url)
        when (data.optString("t")) {
            "res" -> {
                val headers = HashMap<String, String>()
                data.optStringOrNull("ct")?.let { headers["content-type"] = it }
                data.optStringOrNull("cl")?.let { headers["content-length"] = it }
                data.optStringOrNull("cr")?.let { headers["content-range"] = it }
                val body = data.optStringOrNull("body")
                // The same rule again on this side: the page could send anything over the channel.
                if (!MediaFilter.isMedia(url, data.optInt("s"), headers["content-type"], CaptureContext.host.config)) return
                worker.execute {
                    if (current(tab, page) && page.claim(url)) submit(tab, url, headers, body, "xmlhttprequest")
                }
            }
            "el" -> worker.execute {
                if (!current(tab, page) || !page.claim(url)) return@execute
                // A native HLS/DASH player: the manifest goes the manifest way.
                if (isManifestUrl(url)) submit(tab, url, null, null, null) else probe(tab, page, url, "media")
            }
        }
    }

    /** Layer D from A: a `Range: bytes=0-` request the script did not report in time. */
    private fun rangeFallback(tab: BrowserTab, page: PageState, url: String) {
        if (!page.fallbackDue(url) || !current(tab, page) || !page.claim(url)) return
        Log.d(TAG, "Range request without a script report, probing it: $url")
        probe(tab, page, url, null)
    }

    /** Layer C: a manifest (or subtitle file) was requested but the script never reported it. */
    private fun manifestFallback(tab: BrowserTab, page: PageState, url: String) {
        if (!current(tab, page) || !page.claim(url)) return
        Log.d(TAG, "Manifest without a script report, fetching it: $url")
        submit(tab, url, null, null, null)
    }

    /** Layer D: the first byte of [url], for its type and size. */
    private fun probe(tab: BrowserTab, page: PageState, url: String, resourceType: String?) {
        val headers = requestHeaders(tab, url)
        val cookie = tab.cookies?.getCookie(url)
        probes.execute {
            val found = try {
                VideoHelper.probeRange(url, headers, cookie)
            } catch (e: Exception) {
                Log.d(TAG, "Probe failed: $url", e)
                null
            } ?: return@execute
            // What the extension would have seen in onHeadersReceived for this file. The probe's
            // 206 stands in for the element's own 200/206.
            if (!MediaFilter.isMedia(url, 206, found.contentType, CaptureContext.host.config)) return@execute
            val response = HashMap<String, String>()
            found.contentType?.let { response["content-type"] = it }
            found.totalSize?.let { response["content-range"] = "bytes 0-0/$it" }
            worker.execute { if (current(tab, page)) submit(tab, url, response, null, resourceType) }
        }
    }

    /** Hands one request to capture, as the extension's `/media` message would. Worker thread. */
    private fun submit(tab: BrowserTab, url: String, response: Map<String, String>?, body: String?, resourceType: String?) {
        val msg = ExtensionMessage(
            url = url,
            cookie = tab.cookies?.getCookie(url),
            requestHeaders = requestHeaders(tab, url),
            responseHeaders = response?.mapValuesTo(HashMap()) { listOf(SafeStr(it.value)) },
            method = "GET",
            userAgent = tab.userAgent,
            tabUrl = tab.pageUrl,
            tabId = tab.id.toString(),
            tabTitle = tab.title.takeIf { it.isNotBlank() },
            resourceType = resourceType,
        )
        try {
            CaptureHandler.onMedia(msg, body)
        } catch (e: Exception) {
            Log.w(TAG, "Capture failed: $url", e)
        }
    }

    /**
     * The request's own headers from layer A when it was seen, else what the page would send. Never
     * `Range` (a probe sets its own); the capture module drops the other hop-specific ones.
     */
    private fun requestHeaders(tab: BrowserTab, url: String): HashMap<String, List<String>> {
        val headers = HashMap<String, List<String>>()
        observed.find(url)?.headers?.forEach { (name, value) ->
            if (!name.equals("Range", ignoreCase = true)) headers[name] = listOf(value)
        }
        if (headers.keys.none { it.equals("Referer", ignoreCase = true) } && isWeb(tab.pageUrl)) headers["Referer"] = listOf(tab.pageUrl)
        if (headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) tab.userAgent?.let { headers["User-Agent"] = listOf(it) }
        return headers
    }

    /** The tab's current page, or null when nothing may be captured there (a blocked site). */
    private fun pageOf(tab: BrowserTab): PageState? =
        (pages[tab.id] ?: PageState(BlockedSites.isBlockedUrl(tab.pageUrl)).let { pages.putIfAbsent(tab.id, it) ?: it })
            .takeUnless { it.blocked }

    /** Whether [page] is still what [tab] shows: work for a page the tab has left is dropped. */
    private fun current(tab: BrowserTab, page: PageState) = pages[tab.id] === page

    private fun JSONObject.optStringOrNull(name: String): String? = if (isNull(name)) null else optString(name).takeIf { it.isNotEmpty() }

    companion object {
        private const val TAG = "XDM.capture"
        private const val MAX_URLS_PER_PAGE = 512

        /**
         * How long a manifest request waits for the script's report (with its body) before it is
         * fetched instead. The script reports when the whole body is in, which on a cold connection
         * took over 2 s on the emulator; a late report after this is dropped, at the cost of one fetch.
         */
        const val MANIFEST_WAIT_MS = 4_000L

        /**
         * How long a `Range: bytes=0-` request waits for the script to report it as a fetch, or as a
         * media element's file, before it is probed instead. The element is reported at `loadstart`,
         * ahead of its request, but a fetch is reported only when its response is in; a report
         * cancels the wait, so this only delays capture where the script is missing.
         */
        const val RANGE_WAIT_MS = 15_000L

        private val MANIFEST_PATH = Regex("""\.(m3u8|mpd)$""", RegexOption.IGNORE_CASE)

        fun isWeb(url: String?) = url != null && (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true))

        /** An HLS or DASH manifest by its path, as players name them. */
        fun isManifestUrl(url: String): Boolean = MANIFEST_PATH.containsMatchIn(url.substringBefore('#').substringBefore('?'))

        fun isSplitTrack(url: String) = MetaCdnRule.match(url) != null || BilibiliCdnRule.match(url) != null

        /** A media element's first load asks for the whole file from byte 0 (`bytes=0-`). */
        fun startsAtZero(headers: Map<String, String>?): Boolean =
            headers?.entries?.any { it.key.equals("Range", ignoreCase = true) && it.value.trim().equals("bytes=0-", ignoreCase = true) } == true
    }
}
