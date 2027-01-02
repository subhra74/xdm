// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Message
import android.view.View
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import xdm.adblock.RequestType
import xdm.android.adblock.AdBlocker

/** What the WebView clients need from the screen that shows the browser. */
interface BrowserUi {
    /** The page handed [url] over as a download; [contentLength] is -1 when the server gave none. */
    fun onDownloadRequested(tab: BrowserTab, url: String, contentDisposition: String?, mimeType: String?, contentLength: Long)

    fun onRendererRecovered(tab: BrowserTab)

    /** [item] went behind the popup badge instead of opening; [fromTap] when the user tapped for it. */
    fun onPopupHeld(tab: BrowserTab, item: HeldItem, fromTap: Boolean)

    /** A JavaScript alert, confirm or prompt; [result] must always be answered. */
    fun showJsDialog(tab: BrowserTab, kind: Int, message: String, defaultValue: String?, result: JsResult)

    fun showCustomView(view: View, callback: WebChromeClient.CustomViewCallback)

    fun hideCustomView()

    fun showFileChooser(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams): Boolean

    /**
     * The page's own site failed the certificate check: ask whether to go back or proceed anyway, and
     * call [decide] with true for proceed. Closing the sheet any other way is going back.
     */
    fun showCertificateError(tab: BrowserTab, host: String, reason: String, issuer: String, decide: (Boolean) -> Unit)

    /** A link to a non-web scheme (intent:, market:, tel:, ...). Returns true if it was handled. */
    fun openExternal(tab: BrowserTab, uri: Uri, userGesture: Boolean): Boolean
}

internal class TabWebViewClient(private val manager: TabManager, private val tab: BrowserTab) : WebViewClient() {
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val scheme = request.url.scheme?.lowercase() ?: return false
        if (scheme == "http" || scheme == "https") {
            // A cross-site jump the user didn't tap for, after the page had loaded: hold it.
            if (request.isForMainFrame && !request.hasGesture() && !request.isRedirect && manager.popupGuard.shouldHoldRedirect(tab, request.url)) {
                manager.popupGuard.hold(tab, HeldItem(HeldItem.REDIRECT, request.url.toString()))
                return true
            }
            // A tab-under: right after a popup from the tap was stopped, the page jumps elsewhere.
            if (request.isForMainFrame && request.hasGesture() && manager.popupGuard.isTabUnder(tab, request.url)) {
                tab.popupStoppedAt = 0L
                manager.popupGuard.hold(tab, HeldItem(HeldItem.REDIRECT, request.url.toString(), reason = HeldItem.TAB_UNDER), fromTap = true)
                return true
            }
            // Click-tracking redirect pages and tracking parameters: go to the tidy address instead.
            if (request.isForMainFrame && !request.isRedirect && request.method == "GET") {
                UrlTidy.clean(request.url.toString())?.let { clean ->
                    view.loadUrl(clean)
                    return true
                }
            }
            if (request.isForMainFrame) manager.applySiteSettings(tab, request.url.toString())
            return false
        }
        if (scheme in WEB_SCHEMES) return false
        // "Proceed anyway" on the certificate error page.
        if (manager.certErrors.isOwnLink(request.url)) {
            if (request.isForMainFrame && request.hasGesture()) manager.certErrors.proceedTarget(request.url)?.let { view.loadUrl(it) }
            return true
        }
        // "Continue anyway" on the page the ad blocker put in place of a blocked one.
        manager.adBlocker?.continueTarget(request.url)?.let { target ->
            if (request.isForMainFrame && request.hasGesture()) {
                manager.adBlocker?.allowPage(target)
                view.loadUrl(target)
            }
            return true
        }
        // Non-web links leave the browser only through an app; never load them in the page.
        if (request.isForMainFrame) manager.ui?.openExternal(tab, request.url, request.hasGesture())
        return true
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        // A page or frame about to load: register its site's scriptlets before it commits.
        if (request.isForMainFrame || AdBlocker.typeOf(request) == RequestType.SUBDOCUMENT) {
            val url = request.url
            val page = if (request.isForMainFrame) url.toString() else tab.pageUrl
            if (url.scheme == "http" || url.scheme == "https") view.post { manager.pageScript.registerSite(view, page, url) }
        }
        if (request.isForMainFrame) {
            // A page the user didn't proceed to after a certificate error: the error page instead.
            manager.certErrors.errorPage(request.url.toString())?.let { return it }
            tab.certDeclined = null
            tab.pageUrl = request.url.toString()
            if (tab.awaitingTarget) {
                tab.awaitingTarget = false
                manager.popupGuard.onPopupTarget(tab, request.url.toString())
            }
            if (tab.blocked.getAndSet(0) != 0) manager.postBlockedCount(tab)
        }
        manager.adBlocker?.intercept(request, tab.pageUrl)?.let { blocked ->
            tab.blocked.incrementAndGet()
            manager.postBlockedCount(tab)
            return blocked
        }
        manager.events.onRequest(tab, request)
        return null
    }

    override fun onPageCommitVisible(view: WebView, url: String) {
        manager.elementHiding?.applyLate(view, url)
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        // Whatever the previous page tried to open no longer applies.
        manager.popupGuard.clear(tab)
        tab.pageFinished = false
        tab.dialogCount = 0
        tab.dialogsStopped = false
        tab.url = url
        tab.pageUrl = url
        tab.loading = true
        tab.showingHome = false
        manager.events.onPageStarted(tab, url)
        manager.notifyTabUpdated(tab)
    }

    override fun onPageFinished(view: WebView, url: String) {
        if (!tab.incognito && UrlInput.isWeb(url) && !tab.pageFinished) manager.library?.recordVisit(url, view.title.orEmpty())
        tab.pageFinished = true
        tab.url = url
        tab.loading = false
        tab.progress = 100
        manager.notifyTabUpdated(tab)
        manager.onTabNavigated(tab)
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
        // Also fires for history.pushState navigations, which never reach onPageStarted.
        if (tab.url != url) {
            tab.url = url
            manager.notifyTabUpdated(tab)
            manager.onTabNavigated(tab)
        }
    }

    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
        manager.certErrors.onError(tab, view, handler, error)
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        manager.onRendererGone(tab, view)
        return true
    }

    private companion object {
        val WEB_SCHEMES = setOf("http", "https", "about", "data", "blob", "javascript")
    }
}

const val DIALOG_ALERT = 0
const val DIALOG_CONFIRM = 1
const val DIALOG_PROMPT = 2

internal class TabChromeClient(private val manager: TabManager, private val tab: BrowserTab) : WebChromeClient() {
    override fun onProgressChanged(view: WebView, newProgress: Int) {
        tab.progress = newProgress
        manager.notifyTabUpdated(tab)
    }

    override fun onReceivedTitle(view: WebView, title: String?) {
        tab.title = title.orEmpty()
        manager.events.onTitleChanged(tab)
        manager.notifyTabUpdated(tab)
        manager.onTabNavigated(tab)
    }

    override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean =
        manager.popupGuard.onCreateWindow(tab, isUserGesture, resultMsg)

    override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult) = jsDialog(DIALOG_ALERT, message, null, result)

    override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult) = jsDialog(DIALOG_CONFIRM, message, null, result)

    override fun onJsPrompt(view: WebView, url: String, message: String, defaultValue: String?, result: JsPromptResult) =
        jsDialog(DIALOG_PROMPT, message, defaultValue, result)

    private fun jsDialog(kind: Int, message: String, defaultValue: String?, result: JsResult): Boolean {
        val ui = manager.ui
        // A page in a background tab (or with no screen) doesn't get to show dialogs.
        if (ui == null || tab !== manager.current || tab.dialogsStopped) {
            result.cancel()
            return true
        }
        ui.showJsDialog(tab, kind, message, defaultValue, result)
        return true
    }

    override fun onCloseWindow(window: WebView) {
        if (tab.webView === window) manager.close(tab)
    }

    override fun onShowCustomView(view: View, callback: CustomViewCallback) {
        val ui = manager.ui
        if (ui == null) callback.onCustomViewHidden() else ui.showCustomView(view, callback)
    }

    override fun onHideCustomView() {
        manager.ui?.hideCustomView()
    }

    override fun onShowFileChooser(webView: WebView, filePathCallback: ValueCallback<Array<Uri>>, fileChooserParams: FileChooserParams): Boolean =
        manager.ui?.showFileChooser(filePathCallback, fileChooserParams) ?: false

    // Camera, microphone and location need runtime permissions and a prompt; denied until those exist.
    override fun onPermissionRequest(request: PermissionRequest) = request.deny()

    override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) =
        callback.invoke(origin, false, false)
}
