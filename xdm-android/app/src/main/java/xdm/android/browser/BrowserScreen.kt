// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.KeyEvent
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import xdm.android.AppServices
import xdm.android.BarsController
import xdm.android.BottomSheet
import xdm.android.Checks
import xdm.android.R
import xdm.android.Tints
import xdm.android.adblock.FilterListsScreen
import xdm.android.capture.VideoButton
import xdm.android.download.AndroidSettings

/**
 * The Browser tab: toolbar, address bar, find bar, new tab page and the current tab's WebView.
 * Lives as long as its activity; the tabs and WebViews belong to [TabManager] and outlive it.
 */
class BrowserScreen(
    private val activity: Activity,
    private val root: View,
    private val tabs: TabManager,
    private val bars: BarsController,
    private val showDownloads: () -> Unit,
) : TabManager.Listener, BrowserUi, TabSwitcher.Actions, BrowserMenu.Actions {

    private val webArea = root.findViewById<FrameLayout>(R.id.web_area)
    private val home = root.findViewById<View>(R.id.home_view)
    private val homeIcon = root.findViewById<ImageView>(R.id.home_icon)
    private val homeTitle = root.findViewById<TextView>(R.id.home_title)
    private val homeBody = root.findViewById<TextView>(R.id.home_body)
    private val homeShortcuts = root.findViewById<GridView>(R.id.home_shortcuts)
    private val homeSearch = root.findViewById<View>(R.id.home_search)
    private val homeShortcutsEmpty = root.findViewById<View>(R.id.home_shortcuts_empty)
    private val toolbar = root.findViewById<View>(R.id.toolbar)
    private val navRow = root.findViewById<View>(R.id.nav_row)
    private val addressBox = root.findViewById<View>(R.id.address_box)
    private val security = root.findViewById<ImageView>(R.id.security)
    private val urlInput = root.findViewById<EditText>(R.id.url_input)
    private val clearButton = root.findViewById<ImageButton>(R.id.clear_button)
    private val shieldBadge = root.findViewById<TextView>(R.id.shield_badge)
    private val popupBadge = root.findViewById<TextView>(R.id.popup_badge)
    private val popupChip = root.findViewById<View>(R.id.popup_chip)
    private val popupChipLabel = root.findViewById<TextView>(R.id.popup_chip_label)
    private val popupChipOpen = root.findViewById<View>(R.id.popup_chip_open)
    private val videoBadge = root.findViewById<TextView>(R.id.video_badge)
    private val reloadButton = root.findViewById<ImageButton>(R.id.reload_button)
    private val tabsButton = root.findViewById<View>(R.id.tabs_button)
    private val tabCount = root.findViewById<TextView>(R.id.tab_count)
    private val menuButton = root.findViewById<ImageButton>(R.id.menu_button)
    private val progress = root.findViewById<ProgressBar>(R.id.progress)
    private val suggestions = root.findViewById<ListView>(R.id.suggestions)
    private val findRow = root.findViewById<View>(R.id.find_row)
    private val findInput = root.findViewById<EditText>(R.id.find_input)
    private val findCount = root.findViewById<TextView>(R.id.find_count)

    private val tabSwitcher = TabSwitcher(activity, activity.findViewById(R.id.root), tabs, this)
    private val menu = BrowserMenu(activity, this)
    private val shield = ShieldDropDown(activity)
    private val heldDropDown = HeldDropDown(activity, tabs)
    private val library = AppServices.library
    private val libraryScreen by lazy { LibraryScreen(activity, library, ::load, ::refreshShortcuts) }
    private val shortcutAdapter = ShortcutAdapter()
    private val videoButton = VideoButton(activity, webArea, videoBadge, AppServices.captureHost, AppServices.videoPreviews) { tabs.current }
    private val suggestionAdapter = SuggestionAdapter()

    private var shownWebView: WebView? = null
    /** The tab [shownWebView] belongs to, for its picture when the user leaves it. */
    private var shownTab: BrowserTab? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var compact = false
    private var visible = true

    /** The popup badge's background: a ring that empties until the newest held item is dropped. */
    private val popupRing = CountdownBadgeDrawable(
        activity.getColor(R.color.badge_popup_bg),
        activity.getColor(R.color.badge_popup_track),
        activity.getColor(R.color.badge_popup_text),
        1.5f * activity.resources.displayMetrics.density,
    )
    /** The held item the ring counts down for (the newest one of the shown tab). */
    private var countdownItem: HeldItem? = null
    private val countdownTick = object : Runnable {
        override fun run() {
            val item = countdownItem ?: return
            val left = item.heldAt + PopupGuard.HOLD_MS - SystemClock.elapsedRealtime()
            popupRing.fraction = left.toFloat() / PopupGuard.HOLD_MS
            if (left > 0) popupBadge.postDelayed(this, COUNTDOWN_TICK_MS)
        }
    }
    /** The URL field's own end padding, from the layout. */
    private val urlEndPadding = urlInput.paddingEnd
    /** The held item the chip over the address offers; null while the chip isn't showing. */
    private var chipItem: HeldItem? = null
    private val chipTimeout = Runnable { hidePopupChip(animate = true) }

    private val tab: BrowserTab get() = tabs.current

    init {
        // Lets the address field give its focus away when the user is done with it. A focusable
        // container draws a grey focus highlight over itself in keyboard mode; this one mustn't.
        root.isFocusableInTouchMode = true
        if (Build.VERSION.SDK_INT >= 26) root.defaultFocusHighlightEnabled = false
        tabs.ui = this
        tabs.addListener(this)
        if (!tabs.hasTabs) tabs.newTab(null, incognito = false)

        setUpAddressBar()
        setUpFindBar()
        tabsButton.setOnClickListener { showTabSwitcher() }
        menuButton.setOnClickListener {
            hideKeyboard()
            menu.show(toolbar, tab, dropDownHeight(), siteAdBlockState(), library.isBookmarked(tab.url))
        }
        shieldBadge.setOnClickListener { showShield() }
        popupBadge.background = popupRing
        popupBadge.setOnClickListener {
            hideKeyboard()
            heldDropDown.show(toolbar, tab, dropDownHeight())
        }
        // The chip sits at the end, by the badges: it grows out of and shrinks back into that side.
        popupChip.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            v.pivotX = if (v.layoutDirection == View.LAYOUT_DIRECTION_RTL) 0f else v.width.toFloat()
            v.pivotY = v.height / 2f
            // The URL stays readable beside the chip and stops where the chip starts.
            if (v.visibility == View.VISIBLE) setUrlEndRoom(v.width + CHIP_GAP_DP * v.resources.displayMetrics.density)
        }
        popupChip.setOnClickListener {
            hidePopupChip(animate = false)
            hideKeyboard()
            heldDropDown.show(toolbar, tab, dropDownHeight())
        }
        popupChipOpen.setOnClickListener {
            val item = chipItem
            hidePopupChip(animate = false)
            if (item != null && item in tab.held) tabs.popupGuard.open(tab, item)
        }
        reloadButton.setOnClickListener { if (tab.loading) tab.webView?.stopLoading() else reload() }
        home.setOnClickListener { focusAddressBar() }
        homeSearch.setOnClickListener { focusAddressBar() }
        suggestions.adapter = suggestionAdapter
        homeShortcuts.adapter = shortcutAdapter
        homeShortcuts.setOnItemClickListener { _, _, position, _ -> load(shortcutAdapter.pages[position].url) }
        homeShortcuts.setOnItemLongClickListener { _, _, position, _ ->
            val page = shortcutAdapter.pages[position]
            BottomSheet(activity, null)
                .message(activity.getString(R.string.shortcut_remove, page.title.ifBlank { UrlInput.display(page.url) }))
                .buttons(R.string.library_remove) {
                    library.removeBookmark(page.url) { refreshShortcuts() }
                    true
                }
                .show()
            true
        }
        suggestions.setOnItemClickListener { _, _, position, _ -> load(suggestionAdapter.items[position].url) }

        applySizing()
        showTab(tab)
    }

    // region Showing tabs

    private fun showTab(tab: BrowserTab) {
        val wv = if (!tab.showingHome || tab.webView != null || tab.savedState != null) tabs.webViewFor(tab) else null
        if (shownWebView !== wv) {
            shownWebView?.let { old ->
                old.setOnScrollChangeListener(null)
                old.setOnLongClickListener(null)
                old.setFindListener(null)
                if (old.parent === webArea) webArea.removeView(old)
            }
            wv?.let { attach(it) }
            shownWebView = wv
        }
        shownTab = tab
        home.visibility = if (tab.showingHome) View.VISIBLE else View.GONE
        if (tab.showingHome) {
            wv?.onPause()
            bindHome(tab)
        } else if (visible) {
            wv?.onResume()
        }
        videoButton.setPageShown(visible && !tab.showingHome)
        updateToolbar()
        bars.show()
    }

    private fun attach(wv: WebView) {
        (wv.parent as? ViewGroup)?.removeView(wv)
        webArea.addView(wv, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        wv.setOnScrollChangeListener { _, _, y, _, oldY -> bars.onScroll(y - oldY, y) }
        wv.setOnLongClickListener { onLongPress(wv) }
        wv.setFindListener { active, total, _ ->
            findCount.text = if (total == 0) "0/0" else activity.getString(R.string.find_count, active + 1, total)
        }
    }

    private fun bindHome(tab: BrowserTab) {
        homeIcon.setImageResource(if (tab.incognito) R.drawable.ic_incognito else R.drawable.ic_globe)
        homeTitle.setText(if (tab.incognito) R.string.home_incognito_title else R.string.home_title)
        if (tab.incognito) {
            homeBody.visibility = View.VISIBLE
            homeBody.text = if (tabs.privateProfiles) {
                activity.getString(R.string.home_incognito_body)
            } else {
                activity.getString(R.string.home_incognito_body) + "\n\n" + activity.getString(R.string.home_incognito_limited)
            }
        } else {
            homeBody.visibility = View.GONE
        }
        // Private tabs don't show what normal browsing saved.
        homeShortcuts.visibility = if (tab.incognito) View.GONE else View.VISIBLE
        homeShortcutsEmpty.visibility = View.GONE
        if (!tab.incognito) refreshShortcuts()
    }

    private fun refreshShortcuts() {
        library.bookmarks(homeShortcuts.numColumns * 3) { pages ->
            shortcutAdapter.pages = pages
            shortcutAdapter.notifyDataSetChanged()
            homeShortcutsEmpty.visibility = if (pages.isEmpty() && !tab.incognito) View.VISIBLE else View.GONE
        }
    }

    override fun onCurrentTabChanged(tab: BrowserTab) {
        // The old page is still on screen until the next frame: keep its picture for the switcher.
        if (shownTab !== tab) captureShown()
        closeFind()
        urlInput.clearFocus()
        showTab(tab)
    }

    override fun onTabsChanged() {
        updateTabCount()
        if (tabSwitcher.isShowing) tabSwitcher.refresh()
    }

    override fun onTabUpdated(tab: BrowserTab) {
        if (tab !== this.tab) return
        if (!tab.showingHome && home.visibility == View.VISIBLE) showTab(tab)
        val started = tab.loading && progress.visibility != View.VISIBLE
        videoButton.setPageShown(visible && !tab.showingHome)
        updateToolbar()
        if (started) bars.show()
    }

    // endregion

    // region Toolbar and address bar

    private fun updateToolbar() {
        val tab = tab
        // A site whose certificate failed the check isn't shown as secure, even after "Proceed anyway".
        val secure = UrlInput.isSecure(tab.url) && !tabs.certErrors.failed(tab)
        if (!urlInput.hasFocus()) urlInput.setText(if (tab.showingHome) "" else UrlInput.display(tab.url))
        // The new tab page has its own search box: the address field shows only while typing there.
        addressBox.visibility = if (tab.showingHome && !urlInput.hasFocus()) View.INVISIBLE else View.VISIBLE
        security.setImageResource(
            when {
                tab.showingHome -> R.drawable.ic_search
                secure -> R.drawable.ic_lock
                UrlInput.isWeb(tab.url) -> R.drawable.ic_insecure
                else -> R.drawable.ic_globe
            },
        )
        security.contentDescription = when {
            tab.showingHome -> null
            secure -> activity.getString(R.string.security_secure)
            else -> activity.getString(R.string.security_insecure)
        }
        val editing = urlInput.hasFocus()
        chipItem?.let { if (it !in tab.held || editing || tab.showingHome) hidePopupChip(animate = false, refresh = false) }
        reloadButton.visibility = if (editing || compact || tab.showingHome) View.GONE else View.VISIBLE
        reloadButton.setImageResource(if (tab.loading) R.drawable.ic_close else R.drawable.ic_refresh)
        reloadButton.contentDescription = activity.getString(if (tab.loading) R.string.action_stop else R.string.action_reload)
        val blocked = tab.blocked.get()
        shieldBadge.visibility = if (blocked > 0 && !editing && !tab.showingHome) View.VISIBLE else View.GONE
        shieldBadge.text = if (compact) "" else blocked.toString()
        shieldBadge.contentDescription = activity.resources.getQuantityString(R.plurals.adblock_blocked_count, blocked, blocked)
        val held = tab.held.size
        popupBadge.visibility = if (held > 0 && !editing && !tab.showingHome && chipItem == null) View.VISIBLE else View.GONE
        if (chipItem != null) updateChipLabel(tab)
        updateCountdown(tab.held.firstOrNull())
        popupBadge.text = if (compact) "" else held.toString()
        popupBadge.contentDescription = activity.resources.getQuantityString(R.plurals.held_count, held, held)
        videoButton.setBadgeRoom(!editing && !tab.showingHome, compact)
        val showProgress = tab.loading && !tab.showingHome
        progress.visibility = if (showProgress) View.VISIBLE else View.INVISIBLE
        progress.progress = tab.progress
        updateTabCount()
    }

    private fun updateTabCount() {
        val count = tabs.tabs.size
        tabCount.text = if (count > 99) ":D" else count.toString()
    }

    private fun setUpAddressBar() {
        urlInput.setOnFocusChangeListener { _, hasFocus ->
            addressBox.setBackgroundResource(if (hasFocus) R.drawable.address_bg_focused else R.drawable.address_bg)
            if (hasFocus) {
                bars.show(animate = false)
                urlInput.setText(if (tab.showingHome) "" else tab.url)
                urlInput.selectAll()
                updateSuggestions()
            } else {
                suggestions.visibility = View.GONE
                clearButton.visibility = View.GONE
                hideKeyboard()
            }
            updateToolbar()
        }
        urlInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

            override fun afterTextChanged(s: Editable?) {
                if (!urlInput.hasFocus()) return
                clearButton.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                updateSuggestions()
            }
        })
        urlInput.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_GO || enter) {
                load(UrlInput.toUrl(urlInput.text.toString(), AndroidSettings.searchEngine(activity).searchUrl))
                true
            } else {
                false
            }
        }
        clearButton.setOnClickListener { urlInput.setText("") }
    }

    private fun updateSuggestions() {
        val text = urlInput.text.toString().trim()
        val items = ArrayList<Suggestion>()
        if (text.isNotEmpty()) {
            val engine = AndroidSettings.searchEngine(activity)
            val url = UrlInput.toUrl(text, engine.searchUrl)
            if (!url.startsWith(engine.searchUrl)) {
                items += Suggestion(R.drawable.ic_globe, activity.getString(R.string.suggest_open, text), url, url, text)
            }
            items += Suggestion(
                R.drawable.ic_search, activity.getString(R.string.suggest_search, engine.name, text), null, engine.searchUrl + Uri.encode(text), text,
            )
        }
        suggestionAdapter.items = items
        suggestionAdapter.notifyDataSetChanged()
        // Nothing typed, nothing to suggest: the page underneath (the new tab page, say) stays in view.
        suggestions.visibility = if (urlInput.hasFocus() && text.isNotEmpty()) View.VISIBLE else View.GONE
        // Bookmarks and history follow once the database answers; private tabs don't get them.
        if (text.isEmpty() || tab.incognito) return
        library.suggest(text, MAX_SUGGESTIONS) { pages ->
            if (urlInput.text.toString().trim() != text) return@suggest
            val local = items.toMutableList()
            pages.forEach { page ->
                local += Suggestion(
                    if (library.isBookmarked(page.url)) R.drawable.ic_star else R.drawable.ic_history,
                    page.title.ifBlank { UrlInput.display(page.url) }, page.url, page.url, page.url,
                )
            }
            suggestionAdapter.items = local
            suggestionAdapter.notifyDataSetChanged()
        }
    }

    private fun focusAddressBar() {
        addressBox.visibility = View.VISIBLE // hidden on the new tab page, and a hidden view can't take focus
        urlInput.requestFocus()
        (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(urlInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard() {
        (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(root.windowToken, 0)
    }

    /** Opens [url] in a new tab; [fromApp]: another app sent it, and Back on its first page goes back there. */
    fun openInNewTab(url: String, fromApp: Boolean) {
        tabs.newTab(url, incognito = false).openedByApp = fromApp
    }

    /** Loads [url] in the current tab, leaving the new tab page if it was showing. */
    fun load(url: String) {
        if (url.isEmpty()) return
        val tab = tab
        urlInput.clearFocus()
        root.requestFocus()
        tab.showingHome = false
        val fresh = tab.webView == null && tab.savedState == null
        tab.url = url
        // A new WebView loads tab.url itself.
        val wv = tabs.webViewFor(tab)
        showTab(tab)
        if (!fresh) {
            tabs.applySiteSettings(tab, url)
            wv.loadUrl(url)
        }
    }

    // endregion

    // region Drop-downs and menu actions

    private fun showTabSwitcher() {
        hideKeyboard()
        urlInput.clearFocus()
        captureShown()
        tabSwitcher.show()
    }

    /**
     * Takes a picture of the page on screen for the tab switcher, unless something else covers it
     * (the new tab page, suggestions, fullscreen video, the switcher itself).
     */
    private fun captureShown() {
        val tab = shownTab ?: return
        val wv = shownWebView ?: return
        if (!visible || tab.showingHome || tab.webView !== wv || customView != null || tabSwitcher.isShowing) return
        if (suggestions.visibility == View.VISIBLE || home.visibility == View.VISIBLE) return
        tabs.thumbnails.capture(activity.window, wv, tab)
    }

    /** Room below the toolbar for a drop-down, stopping above the tab bar. */
    private fun dropDownHeight(): Int {
        val location = IntArray(2)
        toolbar.getLocationInWindow(location)
        val below = root.rootView.height - (location[1] + toolbar.height)
        val tabBar = activity.resources.getDimensionPixelSize(R.dimen.tab_bar_height)
        val margin = activity.resources.getDimensionPixelSize(R.dimen.popup_margin)
        return (below - tabBar - 2 * margin).coerceAtLeast(toolbar.height * 3)
    }

    override fun goBack() {
        val tab = tab
        val wv = tab.webView
        when {
            tab.showingHome && wv?.url != null -> {
                tab.showingHome = false
                showTab(tab)
            }
            wv != null && wv.canGoBack() -> wv.goBack()
            tab.opener != null -> tabs.close(tab)
        }
    }

    override fun goHome() {
        closeFind()
        // Settings → New tab page: the search engine's page, or XDM's start page.
        AndroidSettings.newTabUrl(activity)?.let { load(it); return }
        val tab = tab
        tab.showingHome = true
        showTab(tab)
    }

    override fun newTab(incognito: Boolean) {
        // On the start page the cursor goes to the address bar; an engine's page has its own search box.
        if (tabs.newTab(null, incognito).showingHome) focusAddressBar()
    }

    override fun goForward() {
        tab.webView?.goForward()
    }

    override fun reload() {
        val tab = tab
        // Site settings (JavaScript, desktop) only apply to loads that start after them.
        tab.webView?.let {
            tabs.applySiteSettings(tab, tab.url)
            it.reload()
        }
    }

    override fun showDownloads() = showDownloads.invoke()

    override fun showSettings() = (activity as xdm.android.MainActivity).showSettings()

    override fun showPageInfo() {
        val tab = tab
        val host = Uri.parse(tab.url).host ?: return
        val sites = AppServices.siteSettings
        val secure = UrlInput.isSecure(tab.url)
        val message = StringBuilder(tab.url).append("\n\n")
            .append(activity.getString(if (secure) R.string.page_info_secure else R.string.page_info_insecure))
        tab.webView?.certificate?.let { cert ->
            message.append("\n\n").append(activity.getString(R.string.page_info_certificate, cert.issuedTo.cName, cert.issuedBy.cName))
        }
        val view = LayoutInflater.from(activity).inflate(R.layout.page_info, null)
        view.findViewById<TextView>(R.id.page_info_text).text = message
        var changed = false
        fun check(id: Int, icon: Int, on: () -> Boolean, toggle: () -> Unit) {
            val row = view.findViewById<TextView>(id)
            fun bind() = Checks.bind(row, icon, on())
            bind()
            row.setOnClickListener {
                toggle()
                changed = true
                bind()
            }
        }
        check(R.id.site_adblock, R.drawable.ic_shield, { sites.get(host).adblock }) { sites.setAdBlock(host, !sites.get(host).adblock) }
        check(R.id.site_javascript, R.drawable.ic_settings, { sites.get(host).javascript }) { sites.setJavascript(host, !sites.get(host).javascript) }
        check(R.id.site_desktop, R.drawable.ic_desktop, { sites.get(host).desktop }) { sites.setDesktop(host, !sites.get(host).desktop) }
        val popupLabels = intArrayOf(R.string.popups_ask, R.string.popups_allow, R.string.popups_block).map { activity.getString(it) }.toTypedArray()
        val popups = view.findViewById<TextView>(R.id.site_popups)
        fun bindPopups() {
            popups.text = activity.getString(R.string.site_popups) + ": " + popupLabels[sites.get(host).popups]
        }
        bindPopups()
        popups.setOnClickListener {
            BottomSheet(activity, activity.getString(R.string.site_popups))
                .choices(popupLabels.toList(), sites.get(host).popups) { which ->
                    sites.setPopups(host, which)
                    bindPopups()
                }
                .show()
        }
        BottomSheet(activity, UrlInput.display(tab.url))
            .addFull(view)
            .button(R.string.action_done) { true }
            .apply { setOnDismissListener { if (changed) reload() } }
            .show()
    }

    override fun toggleBookmark() {
        val tab = tab
        if (library.isBookmarked(tab.url)) {
            library.removeBookmark(tab.url)
            Toast.makeText(activity, R.string.bookmark_removed, Toast.LENGTH_SHORT).show()
        } else {
            library.addBookmark(tab.url, tab.title)
            Toast.makeText(activity, R.string.bookmark_added, Toast.LENGTH_SHORT).show()
        }
    }

    override fun showLibrary() {
        hideKeyboard()
        libraryScreen.show(history = false)
    }

    override fun findInPage() {
        bars.enabled = false
        navRow.visibility = View.GONE
        findRow.visibility = View.VISIBLE
        findInput.setText("")
        findCount.text = ""
        findInput.requestFocus()
        (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(findInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun setUpFindBar() {
        findInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

            override fun afterTextChanged(s: Editable?) {
                if (findRow.visibility != View.VISIBLE) return
                val query = s.toString()
                if (query.isEmpty()) {
                    tab.webView?.clearMatches()
                    findCount.text = ""
                } else {
                    tab.webView?.findAllAsync(query)
                }
            }
        })
        findInput.setOnEditorActionListener { _, _, _ ->
            tab.webView?.findNext(true)
            hideKeyboard()
            true
        }
        root.findViewById<View>(R.id.find_previous).setOnClickListener { tab.webView?.findNext(false) }
        root.findViewById<View>(R.id.find_next).setOnClickListener { tab.webView?.findNext(true) }
        root.findViewById<View>(R.id.find_close).setOnClickListener { closeFind() }
    }

    private fun closeFind(): Boolean {
        if (findRow.visibility != View.VISIBLE) return false
        tab.webView?.clearMatches()
        findRow.visibility = View.GONE
        navRow.visibility = View.VISIBLE
        hideKeyboard()
        root.requestFocus()
        bars.enabled = true
        return true
    }

    override fun toggleDesktopSite() {
        val host = Uri.parse(tab.url).host ?: return
        AppServices.siteSettings.setDesktop(host, !tab.desktopMode)
        reload()
    }

    /** The current site's ad blocking switch, or null when there's no web page to switch. */
    private fun siteAdBlockState(): Boolean? {
        val host = Uri.parse(tab.url).host
        if (tab.showingHome || host == null || !UrlInput.isWeb(tab.url)) return null
        return AppServices.siteSettings.adBlockEnabled(host)
    }

    override fun toggleAdBlockForSite() {
        val host = Uri.parse(tab.url).host ?: return
        val sites = AppServices.siteSettings
        sites.setAdBlock(host, !sites.adBlockEnabled(host))
        reload()
    }

    private fun showShield() {
        hideKeyboard()
        shield.show(toolbar, tab.blocked.get(), siteAdBlockState() ?: true, ::toggleAdBlockForSite) {
            tabs.adBlocker?.let { FilterListsScreen(activity, it).show() }
        }
    }

    override fun share() = shareUrl(tab.url)

    private fun shareUrl(url: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
        activity.startActivity(Intent.createChooser(send, null))
    }

    // endregion

    // region Long press on links and images

    private fun onLongPress(wv: WebView): Boolean {
        val hit = wv.hitTestResult
        val extra = hit.extra ?: return false
        when (hit.type) {
            WebView.HitTestResult.SRC_ANCHOR_TYPE -> showLinkMenu(extra, null)
            WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                // The hit result names the image; the link around it comes back asynchronously.
                val handler = Handler(Looper.getMainLooper()) { msg ->
                    showLinkMenu(msg.data.getString("url") ?: extra, extra)
                    true
                }
                wv.requestFocusNodeHref(handler.obtainMessage())
            }
            WebView.HitTestResult.IMAGE_TYPE -> showLinkMenu(null, extra)
            else -> return false
        }
        return true
    }

    private fun showLinkMenu(link: String?, image: String?) {
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        fun add(label: Int, action: () -> Unit) {
            labels += activity.getString(label)
            actions += action
        }
        if (link != null && URLUtil.isNetworkUrl(link)) {
            add(R.string.link_open_new_tab) { tabs.newTab(link, tab.incognito, select = false) }
            add(R.string.link_open_incognito) { tabs.newTab(link, incognito = true) }
            add(R.string.link_copy) { copy(link) }
            add(R.string.link_share) { shareUrl(link) }
        }
        if (image != null && URLUtil.isNetworkUrl(image)) {
            add(R.string.image_open_new_tab) { tabs.newTab(image, tab.incognito, select = false) }
            add(R.string.image_copy) { copy(image) }
        }
        if (labels.isEmpty()) return
        val sheet = BottomSheet(activity, link ?: image)
        labels.forEachIndexed { i, label -> sheet.item(label, actions[i]) }
        sheet.show()
    }

    private fun copy(text: String) {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("URL", text))
        // Android 13+ shows its own confirmation.
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(activity, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    // endregion

    // region BrowserUi

    /**
     * The page handed a link over as a download: offers it with the headers of the request that led
     * there, the tab's cookies for it, the page as its origin and the size the server gave, turned into
     * a task the desktop's way ([xdm.android.download.NewDownloadDialog.captured]).
     */
    override fun onDownloadRequested(tab: BrowserTab, url: String, contentDisposition: String?, mimeType: String?, contentLength: Long) {
        val seen = AppServices.observedRequests.find(url)?.headers.orEmpty()
        val headers = seen.mapValues { listOf(it.value) }
        val cookie = android.webkit.CookieManager.getInstance().getCookie(url)
        val task = xdm.android.download.NewDownloadDialog.captured(
            url, headers.takeIf { it.isNotEmpty() }, cookie, tab.url, contentDisposition, mimeType, contentLength,
        ) ?: return
        // A Refresh link waiting for this page takes the file's address instead.
        if (xdm.android.download.RefreshLink.takeDownload(activity as xdm.android.MainActivity, url, task.headers, cookie)) return
        // A .torrent file: XDM fetches it (with this request's headers and cookie) and opens Add torrent, as the
        // desktop does for its extension. Without the torrent library it is an ordinary download.
        if (xdm.manager.torrent.TorrentSource.isTorrentFile(task.fileName, mimeType) && AppServices.downloads.manager.torrents.available) {
            xdm.android.download.TorrentDownloadDialog.show(activity, url, headers = task.headers, cookie = task.cookie)
            return
        }
        xdm.android.download.NewDownloadDialog.show(activity, task)
    }

    override fun onPopupHeld(tab: BrowserTab, item: HeldItem, fromTap: Boolean) {
        if (tab !== this.tab) return
        // After a tap the user expects something to open, so every time; otherwise once a page.
        if (!fromTap && tab.popupChipShown) return
        tab.popupChipShown = true
        if (urlInput.hasFocus() || tab.showingHome) return
        showPopupChip(item)
    }

    /** Shows what was held and an Open button at the end of the address for [CHIP_MS], then folds into the badge. */
    private fun showPopupChip(item: HeldItem) {
        chipItem = item
        updateChipLabel(tab)
        popupChip.removeCallbacks(chipTimeout)
        popupChip.postDelayed(chipTimeout, CHIP_MS)
        popupChip.animate().cancel()
        if (popupChip.visibility != View.VISIBLE) {
            popupChip.visibility = View.VISIBLE
            popupChip.alpha = 0f
            popupChip.scaleX = CHIP_START_SCALE
            popupChip.scaleY = CHIP_START_SCALE
        }
        popupChip.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(CHIP_ANIM_MS).start()
        popupChip.performHapticFeedback(
            if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.KEYBOARD_TAP,
        )
        updateToolbar()
    }

    /** Folds the chip away; the badge takes over. [refresh] is false when called from [updateToolbar]. */
    private fun hidePopupChip(animate: Boolean, refresh: Boolean = true) {
        popupChip.removeCallbacks(chipTimeout)
        if (chipItem == null) return
        chipItem = null
        popupChip.animate().cancel()
        if (animate) {
            popupChip.animate().alpha(0f).scaleX(CHIP_START_SCALE).scaleY(CHIP_START_SCALE).setDuration(CHIP_ANIM_MS)
                .withEndAction {
                    popupChip.visibility = View.GONE
                    setUrlEndRoom(0f)
                }.start()
        } else {
            popupChip.visibility = View.GONE
            setUrlEndRoom(0f)
        }
        if (!refresh) return
        updateToolbar()
        if (animate && popupBadge.visibility == View.VISIBLE) {
            // The chip shrinks into the badge.
            popupBadge.scaleX = CHIP_START_SCALE
            popupBadge.scaleY = CHIP_START_SCALE
            popupBadge.animate().scaleX(1f).scaleY(1f).setDuration(CHIP_ANIM_MS).start()
        }
    }

    /** Room kept free at the URL's end, over and above its own padding: the chip's width while it shows. */
    private fun setUrlEndRoom(room: Float) {
        val end = urlEndPadding + room.toInt()
        if (urlInput.paddingEnd != end) urlInput.setPaddingRelative(urlInput.paddingStart, urlInput.paddingTop, end, urlInput.paddingBottom)
    }

    private fun updateChipLabel(tab: BrowserTab) {
        val held = tab.held
        val res = activity.resources
        val label = when {
            held.size > 1 && held.all { it.kind == HeldItem.POPUP } -> res.getQuantityString(R.plurals.held_chip_popups, held.size, held.size)
            held.size > 1 -> res.getQuantityString(R.plurals.held_chip_items, held.size, held.size)
            else -> activity.getString(
                when (held.firstOrNull()?.kind) {
                    HeldItem.REDIRECT -> R.string.held_chip_redirect
                    HeldItem.APP -> R.string.held_chip_app
                    else -> R.string.held_chip_popup
                },
            )
        }
        popupChipLabel.text = label
        popupChipLabel.visibility = if (compact) View.GONE else View.VISIBLE
        popupChip.contentDescription = label
    }

    private fun updateCountdown(item: HeldItem?) {
        if (item === countdownItem) return
        popupBadge.removeCallbacks(countdownTick)
        countdownItem = item
        if (item != null) countdownTick.run()
    }

    override fun onRendererRecovered(tab: BrowserTab) {
        shownWebView = null
        showTab(tab)
        Toast.makeText(activity, R.string.page_crashed, Toast.LENGTH_SHORT).show()
    }

    override fun showJsDialog(tab: BrowserTab, kind: Int, message: String, defaultValue: String?, result: JsResult) {
        tab.dialogCount++
        val input = if (kind == DIALOG_PROMPT) BottomSheet.textField(activity).apply { setText(defaultValue) } else null
        val sheet = BottomSheet(activity, UrlInput.display(tab.url)).message(message)
        if (input != null) sheet.add(input)
        // Back or a tap outside cancels; every button answers the page itself.
        sheet.setOnCancelListener { result.cancel() }
        // From the second dialog on, the page can be told to stop.
        if (tab.dialogCount >= 2) {
            sheet.neutral(R.string.dialog_stop) {
                tab.dialogsStopped = true
                result.cancel()
                true
            }
        }
        if (kind != DIALOG_ALERT) {
            sheet.button(android.R.string.cancel) {
                result.cancel()
                true
            }
        }
        sheet.button(android.R.string.ok) {
            if (input != null) (result as JsPromptResult).confirm(input.text.toString()) else result.confirm()
            true
        }
        sheet.show()
    }

    override fun showCertificateError(tab: BrowserTab, host: String, reason: String, issuer: String, decide: (Boolean) -> Unit) {
        var answered = false
        fun answer(proceed: Boolean) {
            if (answered) return
            answered = true
            decide(proceed)
        }
        val text = buildString {
            append(reason).append("\n\n").append(host)
            if (issuer.isNotEmpty()) append('\n').append(activity.getString(R.string.cert_error_issuer, issuer))
            append("\n\n").append(activity.getString(R.string.cert_error_risk))
        }
        val sheet = BottomSheet(activity, activity.getString(R.string.cert_error_title)).message(text)
        // Back, a tap outside or the activity going away: go back.
        sheet.setOnDismissListener { answer(false) }
        // Going back is the main (filled) button; proceeding is the outlined one before it.
        sheet.button(R.string.cert_error_proceed) {
            answer(true)
            true
        }
        sheet.button(R.string.cert_error_back) {
            answer(false)
            true
        }
        sheet.show()
    }

    override fun showCustomView(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (customView != null) {
            callback.onCustomViewHidden()
            return
        }
        customView = view
        customViewCallback = callback
        view.setBackgroundColor(Color.BLACK)
        // In a container of our own, so the video button can sit on top of the player's view.
        val container = FrameLayout(activity).apply {
            addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        (activity.window.decorView as FrameLayout).addView(
            container, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        videoButton.setFullscreen(container)
        bars.enabled = false
        setSystemBarsHidden(true)
    }

    override fun hideCustomView() {
        val view = customView ?: return
        customView = null
        customViewCallback = null
        videoButton.setFullscreen(null)
        val container = view.parent as? ViewGroup
        container?.removeView(view)
        (container?.parent as? ViewGroup)?.removeView(container)
        setSystemBarsHidden(false)
        bars.enabled = true
    }

    private fun exitFullscreen() {
        customViewCallback?.onCustomViewHidden()
        hideCustomView()
    }

    @Suppress("DEPRECATION")
    private fun setSystemBarsHidden(hidden: Boolean) {
        val window = activity.window
        if (Build.VERSION.SDK_INT >= 30) {
            val controller = window.insetsController ?: return
            if (hidden) {
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsets.Type.systemBars())
            } else {
                controller.show(WindowInsets.Type.systemBars())
            }
        } else {
            window.decorView.systemUiVisibility = if (hidden) {
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            } else {
                0
            }
        }
    }

    override fun showFileChooser(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams): Boolean {
        fileCallback?.onReceiveValue(null)
        return try {
            activity.startActivityForResult(params.createIntent(), REQUEST_FILE)
            fileCallback = callback
            true
        } catch (e: ActivityNotFoundException) {
            fileCallback = null
            false
        }
    }

    /** The activity's result for [REQUEST_FILE]. */
    fun onFileChosen(resultCode: Int, data: Intent?) {
        fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
        fileCallback = null
    }

    override fun openExternal(tab: BrowserTab, uri: Uri, userGesture: Boolean): Boolean {
        // A page sending the user to an app without a tap waits behind the popup badge.
        if (!userGesture) {
            tabs.popupGuard.hold(tab, HeldItem(HeldItem.APP, uri.toString()))
            return false
        }
        // A magnet link is XDM's own: Add torrent here, not another app.
        if (uri.scheme.equals("magnet", ignoreCase = true)) {
            xdm.android.download.TorrentDownloadDialog.show(activity, uri.toString())
            return true
        }
        val intent = if (uri.scheme.equals("intent", ignoreCase = true)) {
            try {
                Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
            } catch (e: Exception) {
                return false
            }
        } else {
            Intent(Intent.ACTION_VIEW, uri)
        }
        // A page may only open apps the way a plain link can: no explicit components or selectors.
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        intent.component = null
        intent.selector = null
        return try {
            activity.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            val fallback = intent.getStringExtra("browser_fallback_url")
            if (fallback != null && URLUtil.isNetworkUrl(fallback)) {
                tab.webView?.loadUrl(fallback)
            } else {
                Toast.makeText(activity, R.string.no_app_for_link, Toast.LENGTH_SHORT).show()
            }
            false
        }
    }

    // endregion

    // region Activity hooks

    /** Back inside the browser; false when there is nothing left to go back to. */
    fun handleBack(): Boolean {
        if (tabSwitcher.isShowing) {
            tabSwitcher.dismiss()
            return true
        }
        if (customView != null) {
            exitFullscreen()
            return true
        }
        if (closeFind()) return true
        if (urlInput.hasFocus()) {
            urlInput.clearFocus()
            root.requestFocus()
            return true
        }
        if (!tab.canGoBack) {
            if (!tab.openedByApp) return false
            // The app that sent the link is under XDM in the back stack of tasks: show it again.
            tabs.close(tab)
            activity.moveTaskToBack(true)
            return true
        }
        goBack()
        return true
    }

    /** The Browser tab became visible or hidden (the user switched tabs at the bottom). */
    fun setVisible(visible: Boolean) {
        if (!visible) {
            // Leaving the browser (another screen, another app): the last chance for a fresh picture,
            // and the process may be killed from here on, so the tabs are saved too.
            captureShown()
            tabs.saveNow()
        }
        this.visible = visible
        videoButton.setPageShown(visible && !tab.showingHome)
        val wv = tab.webView ?: return
        if (visible && !tab.showingHome) {
            wv.onResume()
        } else if (!visible) {
            wv.evaluateJavascript(PAUSE_MEDIA, null)
            wv.onPause()
        }
    }

    /** Re-reads sizes after rotation or a window size change; the views were inflated with the old ones. */
    fun applySizing() {
        val res = activity.resources
        compact = res.getBoolean(R.bool.compact_toolbar)
        val toolbarHeight = res.getDimensionPixelSize(R.dimen.toolbar_height)
        (suggestions.layoutParams as ViewGroup.MarginLayoutParams).topMargin = toolbarHeight
        suggestions.requestLayout()
        addressBox.layoutParams = addressBox.layoutParams.apply { height = res.getDimensionPixelSize(R.dimen.address_height) }
        findInput.layoutParams = findInput.layoutParams.apply { height = res.getDimensionPixelSize(R.dimen.address_height) }
        val button = res.getDimensionPixelSize(R.dimen.toolbar_button)
        listOf(tabsButton, menuButton).forEach { it.layoutParams = it.layoutParams.apply { width = button; height = button } }
        val textSize = res.getDimension(R.dimen.url_text_size)
        urlInput.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize)
        findInput.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize)
        homeShortcuts.numColumns = res.getInteger(R.integer.home_columns)
        // The new tab page's search box: the page's width on a phone, at most 480dp on a tablet.
        val searchMax = (480 * res.displayMetrics.density).toInt()
        val searchRoom = (res.configuration.screenWidthDp * res.displayMetrics.density).toInt() - home.paddingStart - home.paddingEnd
        homeSearch.layoutParams = homeSearch.layoutParams.apply {
            width = if (searchRoom > searchMax) searchMax else ViewGroup.LayoutParams.MATCH_PARENT
        }
        // Badges: a small icon, with the count beside it unless the bar is compact.
        val icon = (14 * res.displayMetrics.density).toInt()
        listOf(shieldBadge to R.drawable.ic_shield, popupBadge to R.drawable.ic_popup_blocked, videoBadge to R.drawable.ic_download).forEach { (badge, drawable) ->
            // The popup badge is the one asking for a tap: a bigger icon inside its ring.
            val size = if (badge === popupBadge) (16 * res.displayMetrics.density).toInt() else icon
            val d = activity.getDrawable(drawable)!!.mutate().apply { setBounds(0, 0, size, size) }
            badge.setCompoundDrawablesRelative(d, null, null, null)
            badge.compoundDrawablePadding = if (compact) 0 else (2 * res.displayMetrics.density).toInt()
        }
        tabSwitcher.applySizing()
        menu.dismiss()
        shield.dismiss()
        heldDropDown.dismiss()
        updateToolbar()
    }

    fun destroy() {
        tabSwitcher.dismiss()
        menu.dismiss()
        shield.dismiss()
        heldDropDown.dismiss()
        exitFullscreen()
        videoButton.destroy()
        tabs.removeListener(this)
        if (tabs.ui === this) tabs.ui = null
        shownWebView?.let { if (it.parent === webArea) webArea.removeView(it) }
        shownWebView = null
        shownTab = null
    }

    // endregion

    private class Suggestion(val icon: Int, val title: String, val subtitle: String?, val url: String, val fill: String)

    private inner class ShortcutAdapter : BaseAdapter() {
        var pages: List<Page> = emptyList()

        override fun getCount() = pages.size

        override fun getItem(position: Int) = pages[position]

        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val tile = convertView ?: LayoutInflater.from(activity).inflate(R.layout.shortcut_tile, parent, false)
            val page = pages[position]
            val name = page.title.ifBlank { UrlInput.display(page.url) }
            // The title's first letter: hosts often start with "en." or "m.", which says nothing.
            tile.findViewById<TextView>(R.id.shortcut_letter).apply {
                text = name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"
                val tint = Tints.forKey(page.url)
                backgroundTintList = activity.getColorStateList(tint.background)
                setTextColor(activity.getColor(tint.foreground))
            }
            tile.findViewById<TextView>(R.id.shortcut_title).text = name
            tile.contentDescription = name
            return tile
        }
    }

    private inner class SuggestionAdapter : BaseAdapter() {
        var items: List<Suggestion> = emptyList()

        override fun getCount() = items.size

        override fun getItem(position: Int) = items[position]

        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: LayoutInflater.from(activity).inflate(R.layout.suggestion_row, parent, false)
            val item = items[position]
            row.findViewById<ImageView>(R.id.suggestion_icon).setImageResource(item.icon)
            row.findViewById<TextView>(R.id.suggestion_title).text = item.title
            row.findViewById<TextView>(R.id.suggestion_subtitle).apply {
                text = item.subtitle
                visibility = if (item.subtitle == null) View.GONE else View.VISIBLE
            }
            row.findViewById<View>(R.id.suggestion_fill).setOnClickListener {
                urlInput.setText(item.fill)
                urlInput.setSelection(urlInput.text.length)
            }
            return row
        }
    }

    companion object {
        const val REQUEST_FILE = 1001
        private const val MAX_SUGGESTIONS = 6
        private const val CHIP_MS = 8_000L
        private const val CHIP_ANIM_MS = 180L
        private const val CHIP_START_SCALE = 0.85f
        private const val CHIP_GAP_DP = 8
        private const val COUNTDOWN_TICK_MS = 32L
        private const val PAUSE_MEDIA = "document.querySelectorAll('video,audio').forEach(function(m){m.pause()})"
    }
}
