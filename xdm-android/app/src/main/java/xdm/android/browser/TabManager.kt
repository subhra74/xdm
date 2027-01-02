// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import xdm.android.adblock.AdBlocker
import xdm.android.adblock.ElementHiding
import xdm.android.download.AndroidSettings

/**
 * Owns the tabs and their WebViews for the whole process, outside any activity. WebViews are
 * created on a [MutableContextWrapper] that points at the current activity, so a recreated
 * activity takes over the live pages instead of reloading them.
 *
 * Only a few tabs keep a live WebView (one on low-RAM devices); the rest are saved with
 * [WebView.saveState] and recreated when shown. The normal tabs are also written to [TabStore]
 * and come back frozen after the process dies ([restore]). Main thread only.
 */
class TabManager(private val app: Application) : ComponentCallbacks2 {
    interface Listener {
        fun onTabsChanged() {}
        fun onCurrentTabChanged(tab: BrowserTab) {}
        fun onTabUpdated(tab: BrowserTab) {}
    }

    private val _tabs = ArrayList<BrowserTab>()
    val tabs: List<BrowserTab> get() = _tabs

    lateinit var current: BrowserTab
        private set

    val hasTabs: Boolean get() = _tabs.isNotEmpty()

    /** The browser UI of the current activity, if one is showing; clients use it for dialogs and fullscreen. */
    var ui: BrowserUi? = null

    var events: BrowserEvents = BrowserEvents.NONE
    var adBlocker: AdBlocker? = null
    var elementHiding: ElementHiding? = null
    var sites: SiteSettings? = null
    var library: BrowserLibrary? = null
    internal val popupGuard = PopupGuard(this)
    internal val pageScript = PageScript(this)
    internal val certErrors = CertErrors(app, this)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val listeners = ArrayList<Listener>()
    private var host: Activity? = null
    private var nextId = 1L

    private val activityManager = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

    private val maxLiveTabs: Int = when {
        activityManager.isLowRamDevice -> 1
        activityManager.memoryClass >= 256 -> 5
        else -> 3
    }

    /** Pictures for the tab switcher; none on low-RAM devices. */
    internal val thumbnails = TabThumbnails(app, enabled = !activityManager.isLowRamDevice)

    private var store: TabStore? = null
    private val saveTask = Runnable { saveNow() }

    /** Whether incognito tabs get their own cookie and storage profile; checked on first use. */
    val privateProfiles: Boolean by lazy { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }
    private var incognitoProfileReady = false

    init {
        app.registerComponentCallbacks(this)
    }

    /**
     * Brings back the tabs [store] saved, all frozen; only the one that was current gets a WebView
     * (and reloads its page) once the browser shows it. Call once, before anything opens a tab.
     */
    internal fun restore(store: TabStore) {
        this.store = store
        if (hasTabs) return
        val rows = store.load()
        var selected: BrowserTab? = null
        rows.forEach { row ->
            val tab = BrowserTab(row.id, incognito = false)
            tab.url = row.url
            tab.title = row.title
            tab.showingHome = row.showingHome || (row.url.isEmpty() && row.state == null)
            tab.desktopMode = row.desktop
            tab.savedState = row.state
            _tabs += tab
            if (row.current) selected = tab
            nextId = maxOf(nextId, row.id + 1)
        }
        thumbnails.keepOnly(_tabs.mapTo(HashSet()) { it.id })
        if (_tabs.isEmpty()) return
        Log.d(TAG, "${_tabs.size} tabs restored")
        setCurrent(selected ?: _tabs.last())
    }

    /** Saves the tab list a moment from now, so a burst of changes is written once. */
    private fun scheduleSave() {
        if (store == null) return
        mainHandler.removeCallbacks(saveTask)
        mainHandler.postDelayed(saveTask, SAVE_DELAY_MS)
    }

    /**
     * Writes the normal tabs now (the disk work runs in the background); called when the app is
     * hidden, since the process may be killed any time after that.
     */
    fun saveNow() {
        val store = store ?: return
        mainHandler.removeCallbacks(saveTask)
        val current = if (::current.isInitialized) current else null
        val rows = _tabs.filter { !it.incognito }.map { tab ->
            val state = tab.webView?.let { wv -> Bundle().takeIf { wv.saveState(it) != null } } ?: tab.savedState
            TabStore.Row(tab.id, tab.url, tab.title, tab.showingHome, tab.desktopMode, tab === current, state)
        }
        store.save(rows)
    }

    /** A tab's page, URL or title changed: worth saving (not for private tabs). */
    internal fun onTabNavigated(tab: BrowserTab) {
        if (!tab.incognito && tab in _tabs) scheduleSave()
    }

    fun addListener(listener: Listener) = listeners.add(listener)

    fun removeListener(listener: Listener) = listeners.remove(listener)

    /** Points every live WebView at [activity], so dialogs, dropdowns and file choosers have a window. */
    fun attach(activity: Activity) {
        host = activity
        _tabs.forEach { (it.webView?.context as? MutableContextWrapper)?.baseContext = activity }
    }

    /** Called when [activity] is destroyed; the WebViews stay alive on the application context. */
    fun detach(activity: Activity) {
        if (host !== activity) return
        host = null
        _tabs.forEach { tab ->
            tab.webView?.let { wv ->
                (wv.parent as? ViewGroup)?.removeView(wv)
                (wv.context as? MutableContextWrapper)?.baseContext = app
            }
        }
    }

    /** [url] null: the page Settings → New tab page picks (the search engine's), or XDM's start page. */
    fun newTab(url: String?, incognito: Boolean, select: Boolean = true, opener: BrowserTab? = null): BrowserTab {
        val page = url ?: AndroidSettings.newTabUrl(app)
        val tab = BrowserTab(nextId++, incognito)
        tab.opener = opener
        tab.lastUsed = SystemClock.elapsedRealtime()
        val at = if (hasTabs) _tabs.indexOf(opener ?: current).let { if (it < 0) _tabs.size else it + 1 } else 0
        _tabs.add(at, tab)
        if (!page.isNullOrEmpty()) {
            tab.showingHome = false
            tab.url = UrlTidy.clean(page) ?: page
        }
        // Selecting creates the WebView, which loads tab.url; a background tab loads when first shown.
        if (select || _tabs.size == 1) setCurrent(tab)
        notifyTabsChanged()
        scheduleSave()
        return tab
    }

    /**
     * A tab with a blank WebView for a page's window.open() to drive. [insert] shows it at once;
     * otherwise it stays out of the tab list until [adoptPopupTab] (see [PopupGuard]).
     */
    internal fun createPopupTab(opener: BrowserTab, insert: Boolean): BrowserTab {
        val tab = BrowserTab(nextId++, opener.incognito)
        tab.opener = opener
        tab.showingHome = false
        tab.lastUsed = SystemClock.elapsedRealtime()
        createWebView(tab)
        if (insert) adoptPopupTab(tab)
        return tab
    }

    /** Puts a held popup into the tab list, after its opener, and shows it. */
    internal fun adoptPopupTab(tab: BrowserTab) {
        if (tab in _tabs) return
        val opener = tab.opener
        _tabs.add(if (opener != null && opener in _tabs) _tabs.indexOf(opener) + 1 else _tabs.size, tab)
        tab.webView?.onResume()
        setCurrent(tab)
        notifyTabsChanged()
        scheduleSave()
    }

    fun select(tab: BrowserTab) {
        if (::current.isInitialized && current === tab) return
        setCurrent(tab)
    }

    private fun setCurrent(tab: BrowserTab) {
        if (::current.isInitialized && current !== tab) current.webView?.onPause()
        current = tab
        tab.lastUsed = SystemClock.elapsedRealtime()
        if (!tab.showingHome || tab.webView != null || tab.savedState != null) webViewFor(tab).onResume()
        trimLiveTabs()
        listeners.toList().forEach { it.onCurrentTabChanged(tab) }
        scheduleSave()
    }

    fun close(tab: BrowserTab) {
        val index = _tabs.indexOf(tab)
        if (index < 0) {
            // A popup that was never shown.
            popupGuard.forget(tab)
            destroyWebView(tab)
            return
        }
        popupGuard.clear(tab)
        certErrors.onTabClosed(tab)
        val wasCurrent = ::current.isInitialized && current === tab
        val lastPrivate = tab.incognito && _tabs.none { it !== tab && it.incognito }
        if (lastPrivate) clearIncognitoData(tab.webView)
        destroyWebView(tab)
        thumbnails.remove(tab.id)
        _tabs.removeAt(index)
        _tabs.forEach { if (it.opener === tab) it.opener = null }
        events.onTabClosed(tab)
        if (_tabs.isEmpty()) {
            newTab(null, incognito = false)
            return
        }
        if (wasCurrent) {
            val next = tab.opener?.takeIf { it in _tabs } ?: _tabs[minOf(index, _tabs.size - 1)]
            setCurrent(next)
        }
        notifyTabsChanged()
        scheduleSave()
    }

    fun closeAll() {
        _tabs.toList().forEach { if (it.incognito) clearIncognitoData(it.webView) }
        _tabs.toList().forEach { destroyWebView(it) }
        _tabs.clear()
        thumbnails.removeAll()
        newTab(null, incognito = false)
    }

    /**
     * Forgets every "proceed anyway" the WebViews remember for this process, so a certificate the user
     * no longer trusts is asked about again. The setting is per profile: every live WebView clears its
     * own, and with none live a short-lived one clears the default profile's. Main thread.
     */
    fun clearSslPreferences() {
        val live = _tabs.mapNotNull { it.webView }
        if (live.isNotEmpty()) {
            live.forEach { it.clearSslPreferences() }
            return
        }
        WebView(app).apply {
            clearSslPreferences()
            destroy()
        }
    }

    /** The live WebView for [tab], creating it (and restoring its saved state) when needed. */
    fun webViewFor(tab: BrowserTab): WebView {
        tab.webView?.let { return it }
        val wv = createWebView(tab)
        val state = tab.savedState
        tab.savedState = null
        when {
            state != null && wv.restoreState(state) != null -> Unit
            tab.url.isNotEmpty() -> {
                applySiteSettings(tab, tab.url)
                wv.loadUrl(tab.url)
            }
        }
        return wv
    }

    // setProfile is guarded by privateProfiles, which lint can't follow.
    @SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
    private fun createWebView(tab: BrowserTab): WebView {
        val wv = WebView(MutableContextWrapper(host ?: app))
        // A profile has to be set before the WebView is used for anything else.
        if (tab.incognito && privateProfiles) {
            ensureIncognitoProfile()
            WebViewCompat.setProfile(wv, INCOGNITO_PROFILE)
        }
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            if (tab.incognito && !privateProfiles) {
                cacheMode = WebSettings.LOAD_NO_CACHE
                @Suppress("DEPRECATION")
                saveFormData = false
            }
            if (tab.desktopMode) userAgentString = UserAgents.desktop(WebSettings.getDefaultUserAgent(app))
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        tab.cookies = if (tab.incognito && privateProfiles) {
            ProfileStore.getInstance().getOrCreateProfile(INCOGNITO_PROFILE).cookieManager
        } else {
            CookieManager.getInstance()
        }
        tab.userAgent = wv.settings.userAgentString
        elementHiding?.install(wv) { tab.pageUrl }
        pageScript.install(wv, tab)
        wv.webViewClient = TabWebViewClient(this, tab)
        wv.webChromeClient = TabChromeClient(this, tab)
        wv.setDownloadListener { url, userAgent, contentDisposition, mimeType, length ->
            events.onDownloadStart(tab, url, userAgent, contentDisposition, mimeType, length)
            ui?.onDownloadRequested(tab, url, contentDisposition, mimeType, length)
        }
        tab.webView = wv
        events.onWebViewCreated(tab, wv)
        Log.d(TAG, "WebView ${System.identityHashCode(wv)} created for tab ${tab.id}")
        return wv
    }

    /**
     * Applies the site's JavaScript and desktop choices to [tab]'s WebView before it loads [url];
     * both only take effect for loads that start afterwards.
     */
    fun applySiteSettings(tab: BrowserTab, url: String) {
        val wv = tab.webView ?: return
        val host = android.net.Uri.parse(url).host ?: return
        val site = sites?.get(host) ?: return
        if (wv.settings.javaScriptEnabled != site.javascript) wv.settings.javaScriptEnabled = site.javascript
        if (tab.desktopMode != site.desktop) {
            tab.desktopMode = site.desktop
            wv.settings.userAgentString = if (site.desktop) UserAgents.desktop(WebSettings.getDefaultUserAgent(app)) else null
        }
    }

    /**
     * The blocked count changed on an IO thread; tell the listeners on the main thread, at most
     * once per frame however fast requests are blocked.
     */
    internal fun postBlockedCount(tab: BrowserTab) {
        if (tab.blockedUpdatePending.compareAndSet(false, true)) {
            mainHandler.post {
                tab.blockedUpdatePending.set(false)
                notifyTabUpdated(tab)
            }
        }
    }

    /** Called by the WebView clients when a tab's title, URL or progress changes. */
    internal fun notifyTabUpdated(tab: BrowserTab) = listeners.toList().forEach { it.onTabUpdated(tab) }

    private fun notifyTabsChanged() = listeners.toList().forEach { it.onTabsChanged() }

    /**
     * The renderer process died (it is shared, so every live tab hears about it). The dead
     * WebView can't be reused: drop it and reload the page in a new one when the tab is shown.
     */
    internal fun onRendererGone(tab: BrowserTab, view: WebView) {
        if (tab.webView !== view) return
        tab.savedState = null
        destroyWebView(tab)
        if (::current.isInitialized && current === tab) {
            setCurrent(tab)
            ui?.onRendererRecovered(tab)
        }
    }

    private fun trimLiveTabs() {
        val live = _tabs.filter { it.webView != null && it !== current }.sortedByDescending { it.lastUsed }
        live.drop(maxLiveTabs - 1).forEach { freeze(it) }
    }

    /** Saves [tab]'s history and page state, then frees its WebView. */
    private fun freeze(tab: BrowserTab) {
        val wv = tab.webView ?: return
        val state = Bundle()
        tab.savedState = if (wv.saveState(state) != null) state else null
        destroyWebView(tab)
        Log.d(TAG, "Tab ${tab.id} frozen")
    }

    private fun destroyWebView(tab: BrowserTab) {
        val wv = tab.webView ?: return
        tab.webView = null
        (wv.parent as? ViewGroup)?.removeView(wv)
        wv.stopLoading()
        wv.webChromeClient = null
        wv.destroy()
    }

    private fun ensureIncognitoProfile() {
        if (incognitoProfileReady) return
        incognitoProfileReady = true
        // Leftovers from a previous process (it may have been killed with private tabs open).
        clearIncognitoData(null)
    }

    /** Deletes what private tabs stored. [lastView] is a private WebView still alive, for its cache. */
    @SuppressLint("RequiresFeature")
    private fun clearIncognitoData(lastView: WebView?) {
        if (!privateProfiles) {
            lastView?.clearHistory()
            return
        }
        lastView?.clearCache(true)
        val profile = ProfileStore.getInstance().getOrCreateProfile(INCOGNITO_PROFILE)
        profile.cookieManager.removeAllCookies(null)
        profile.webStorage.deleteAllData()
    }

    fun pauseTimers() {
        _tabs.firstNotNullOfOrNull { it.webView }?.pauseTimers()
    }

    fun resumeTimers() {
        _tabs.firstNotNullOfOrNull { it.webView }?.resumeTimers()
    }

    override fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) thumbnails.trim()
        // In the background or under pressure: keep only the current tab's WebView.
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            _tabs.filter { it.webView != null && !(::current.isInitialized && it === current) }.forEach { freeze(it) }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {}

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() = onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)

    companion object {
        const val TAG = "XDM.browser"
        private const val INCOGNITO_PROFILE = "incognito"
        private const val SAVE_DELAY_MS = 1500L
    }
}
