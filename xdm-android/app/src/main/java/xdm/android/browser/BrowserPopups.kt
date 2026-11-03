// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.app.Activity
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ListView
import android.widget.PopupWindow
import android.widget.TextView
import xdm.android.R

/** A drop-down under the browser toolbar, sized to fit between the toolbar and the tab bar. */
internal fun dropDown(activity: Activity, content: View, width: Int): PopupWindow {
    // The window draws the rounded background (and its shadow); the content must not draw it
    // again. A fresh drawable each time, since some drop-downs reuse their content view.
    content.background = null
    return PopupWindow(content, width, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
        setBackgroundDrawable(activity.getDrawable(R.drawable.popup_bg))
        elevation = 8 * activity.resources.displayMetrics.density
        isOutsideTouchable = true
        animationStyle = android.R.style.Animation_Dialog
    }
}

/**
 * The tab drop-down: Back, Home, New tab and Incognito on top (where the thumb already is),
 * then the open tabs.
 */
internal class TabDropDown(
    private val activity: Activity,
    private val tabs: TabManager,
    private val actions: Actions,
) {
    interface Actions {
        fun goBack()
        fun goHome()
        fun newTab(incognito: Boolean)
    }

    private val content = LayoutInflater.from(activity).inflate(R.layout.tab_dropdown, null)
    private val list = content.findViewById<ListView>(R.id.tab_list)
    private val label = content.findViewById<TextView>(R.id.tab_list_label)
    private val back = content.findViewById<TextView>(R.id.action_back)
    private val adapter = Adapter()
    private var popup: PopupWindow? = null
    private var anchor: View? = null
    private var maxHeight = 0

    init {
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            tabs.select(tabs.tabs[position])
            dismiss()
        }
        back.setOnClickListener {
            dismiss()
            actions.goBack()
        }
        content.findViewById<View>(R.id.action_home).setOnClickListener {
            dismiss()
            actions.goHome()
        }
        content.findViewById<View>(R.id.action_new_tab).setOnClickListener {
            dismiss()
            actions.newTab(incognito = false)
        }
        content.findViewById<View>(R.id.action_incognito).setOnClickListener {
            dismiss()
            actions.newTab(incognito = true)
        }
        content.findViewById<View>(R.id.close_all_tabs).setOnClickListener {
            dismiss()
            tabs.closeAll()
        }
    }

    val isShowing: Boolean get() = popup?.isShowing == true

    fun show(anchor: View, maxHeight: Int) {
        this.anchor = anchor
        this.maxHeight = maxHeight
        val margin = activity.resources.getDimensionPixelSize(R.dimen.popup_margin)
        val width = anchor.width - 2 * margin
        refresh()
        popup = dropDown(activity, content, width).also {
            it.height = measure(width)
            it.showAsDropDown(anchor, margin, 0, Gravity.START)
        }
        list.setSelection(tabs.tabs.indexOf(tabs.current))
    }

    /** Re-reads the tabs, for example after one was closed from the list. */
    fun refresh() {
        val current = tabs.current
        back.isEnabled = current.canGoBack
        back.alpha = if (back.isEnabled) 1f else 0.38f
        label.text = activity.resources.getQuantityString(R.plurals.tab_count, tabs.tabs.size, tabs.tabs.size)
        adapter.notifyDataSetChanged()
        val shown = popup ?: return
        if (shown.isShowing) shown.update(shown.width, measure(shown.width))
    }

    private fun measure(width: Int): Int {
        content.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST),
        )
        return content.measuredHeight
    }

    fun dismiss() {
        popup?.dismiss()
        popup = null
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = tabs.tabs.size

        override fun getItem(position: Int) = tabs.tabs[position]

        override fun getItemId(position: Int) = tabs.tabs[position].id

        override fun hasStableIds() = true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: LayoutInflater.from(activity).inflate(R.layout.tab_row, parent, false)
            val tab = tabs.tabs[position]
            row.isActivated = tab === tabs.current
            row.findViewById<ImageView>(R.id.tab_icon).setImageResource(if (tab.incognito) R.drawable.ic_incognito else R.drawable.ic_globe)
            row.findViewById<TextView>(R.id.tab_title).text = tabTitle(activity, tab)
            row.findViewById<TextView>(R.id.tab_host).text = when {
                tab.showingHome && tab.incognito -> activity.getString(R.string.tab_private)
                tab.showingHome -> ""
                else -> UrlInput.display(tab.url)
            }
            row.findViewById<ImageButton>(R.id.tab_close).setOnClickListener {
                tabs.close(tab)
                refresh()
            }
            return row
        }
    }
}

internal fun tabTitle(activity: Activity, tab: BrowserTab): String = when {
    tab.showingHome -> activity.getString(R.string.tab_untitled)
    tab.title.isNotBlank() -> tab.title
    else -> UrlInput.display(tab.url)
}

/** The ⋮ menu: an icon row (forward, reload on narrow screens, downloads, page info) and the rows. */
internal class BrowserMenu(private val activity: Activity, private val actions: Actions) {
    interface Actions {
        fun goForward()
        fun reload()
        fun showDownloads()
        fun showPageInfo()
        fun newTab(incognito: Boolean)
        fun findInPage()
        fun toggleDesktopSite()
        fun toggleAdBlockForSite()
        fun toggleBookmark()
        fun showLibrary()
        fun share()
    }

    private var popup: PopupWindow? = null

    /** [adBlockOn] is the site's ad blocking state, or null to hide that row (no page). */
    fun show(anchor: View, tab: BrowserTab, maxHeight: Int, adBlockOn: Boolean?, bookmarked: Boolean) {
        val content = LayoutInflater.from(activity).inflate(R.layout.browser_menu, null)
        val onPage = !tab.showingHome && tab.url.isNotEmpty()
        fun item(id: Int, enabled: Boolean = true, action: () -> Unit) {
            val view = content.findViewById<View>(id)
            view.isEnabled = enabled
            view.alpha = if (enabled) 1f else 0.38f
            view.setOnClickListener {
                popup?.dismiss()
                action()
            }
        }
        item(R.id.menu_forward, tab.canGoForward) { actions.goForward() }
        item(R.id.menu_reload, onPage) { actions.reload() }
        content.findViewById<View>(R.id.menu_reload).visibility =
            if (activity.resources.getBoolean(R.bool.compact_toolbar)) View.VISIBLE else View.GONE
        item(R.id.menu_downloads) { actions.showDownloads() }
        item(R.id.menu_page_info, onPage) { actions.showPageInfo() }
        item(R.id.menu_new_tab) { actions.newTab(incognito = false) }
        item(R.id.menu_new_incognito_tab) { actions.newTab(incognito = true) }
        item(R.id.menu_find, onPage) { actions.findInPage() }
        item(R.id.menu_desktop_site, onPage) { actions.toggleDesktopSite() }
        item(R.id.menu_share, onPage) { actions.share() }
        item(R.id.menu_bookmark, onPage && !tab.incognito) { actions.toggleBookmark() }
        content.findViewById<ImageButton>(R.id.menu_bookmark).apply {
            setImageResource(if (bookmarked) R.drawable.ic_star_filled else R.drawable.ic_star)
            contentDescription = activity.getString(if (bookmarked) R.string.menu_bookmarked else R.string.menu_bookmark)
        }
        item(R.id.menu_library) { actions.showLibrary() }
        item(R.id.menu_adblock) { actions.toggleAdBlockForSite() }
        content.findViewById<TextView>(R.id.menu_adblock).apply {
            visibility = if (adBlockOn == null) View.GONE else View.VISIBLE
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_shield, 0, if (adBlockOn == true) R.drawable.ic_check_on else R.drawable.ic_check_off, 0)
        }
        content.findViewById<TextView>(R.id.menu_desktop_site).setCompoundDrawablesRelativeWithIntrinsicBounds(
            R.drawable.ic_desktop, 0, if (tab.desktopMode) R.drawable.ic_check_on else R.drawable.ic_check_off, 0,
        )

        val width = activity.resources.getDimensionPixelSize(R.dimen.menu_width)
        val margin = activity.resources.getDimensionPixelSize(R.dimen.popup_margin)
        popup = dropDown(activity, content, width).also {
            content.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST),
            )
            it.height = content.measuredHeight
            it.showAsDropDown(anchor, -margin, 0, Gravity.END)
        }
    }

    fun dismiss() {
        popup?.dismiss()
        popup = null
    }
}

/** What the shield badge opens: the page's blocked count, the site switch and the filter lists. */
internal class ShieldDropDown(private val activity: Activity) {
    private var popup: PopupWindow? = null

    fun show(anchor: View, blocked: Int, siteOn: Boolean, onToggleSite: () -> Unit, onLists: () -> Unit) {
        val content = LayoutInflater.from(activity).inflate(R.layout.shield_dropdown, null)
        content.findViewById<TextView>(R.id.shield_count).text =
            activity.resources.getQuantityString(R.plurals.adblock_blocked_count, blocked, blocked)
        content.findViewById<TextView>(R.id.shield_site).apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_globe, 0, if (siteOn) R.drawable.ic_check_on else R.drawable.ic_check_off, 0)
            setOnClickListener {
                dismiss()
                onToggleSite()
            }
        }
        content.findViewById<View>(R.id.shield_lists).setOnClickListener {
            dismiss()
            onLists()
        }
        val width = activity.resources.getDimensionPixelSize(R.dimen.menu_width)
        val margin = activity.resources.getDimensionPixelSize(R.dimen.popup_margin)
        popup = dropDown(activity, content, width).also { it.showAsDropDown(anchor, -margin, 0, Gravity.END) }
    }

    fun dismiss() {
        popup?.dismiss()
        popup = null
    }
}

/** What the popup badge opens: the held popups, redirects and app links, and the site switches. */
internal class HeldDropDown(private val activity: Activity, private val tabs: TabManager) {
    private var popup: PopupWindow? = null

    fun show(anchor: View, opener: BrowserTab, maxHeight: Int) {
        val content = LayoutInflater.from(activity).inflate(R.layout.held_dropdown, null)
        content.findViewById<TextView>(R.id.held_title).text = activity.getString(R.string.held_title, UrlInput.display(opener.url))
        val list = content.findViewById<ListView>(R.id.held_list)
        val adapter = object : BaseAdapter() {
            override fun getCount() = opener.held.size

            override fun getItem(position: Int) = opener.held[position]

            override fun getItemId(position: Int) = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = convertView ?: LayoutInflater.from(activity).inflate(R.layout.held_row, parent, false)
                val item = opener.held[position]
                row.findViewById<TextView>(R.id.held_kind).setText(
                    when {
                        item.reason == HeldItem.TAB_UNDER -> R.string.held_tab_under
                        item.kind == HeldItem.REDIRECT -> R.string.held_redirect
                        item.kind == HeldItem.APP -> R.string.held_app
                        item.reason == HeldItem.SPONSORED -> R.string.held_sponsored
                        item.reason == HeldItem.NOT_THE_TAPPED_LINK -> R.string.held_not_tapped_link
                        item.reason == HeldItem.SCRIPT_CLICK -> R.string.held_script_click
                        item.reason == HeldItem.TAPPED -> R.string.held_popup_tapped
                        else -> R.string.held_popup
                    },
                )
                row.findViewById<TextView>(R.id.held_url).text = item.url
                row.findViewById<View>(R.id.held_open).setOnClickListener {
                    dismiss()
                    tabs.popupGuard.open(opener, item)
                }
                row.findViewById<View>(R.id.held_block).setOnClickListener {
                    tabs.popupGuard.block(opener, item)
                    if (opener.held.isEmpty()) dismiss() else notifyDataSetChanged()
                }
                return row
            }
        }
        list.adapter = adapter
        val host = android.net.Uri.parse(opener.url).host
        content.findViewById<View>(R.id.held_always_allow).setOnClickListener {
            dismiss()
            if (host != null) tabs.sites?.setPopups(host, SiteSettings.POPUPS_ALLOW)
            // Allowing means the user wants what was held: open the popups now.
            opener.held.filter { it.kind == HeldItem.POPUP }.forEach { tabs.popupGuard.open(opener, it) }
        }
        content.findViewById<View>(R.id.held_always_block).setOnClickListener {
            dismiss()
            if (host != null) tabs.sites?.setPopups(host, SiteSettings.POPUPS_BLOCK)
            opener.held.toList().forEach { tabs.popupGuard.block(opener, it) }
        }
        val margin = activity.resources.getDimensionPixelSize(R.dimen.popup_margin)
        val width = anchor.width - 2 * margin
        content.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST),
        )
        popup = dropDown(activity, content, width).also {
            it.height = content.measuredHeight
            it.showAsDropDown(anchor, margin, 0, Gravity.START)
        }
    }

    fun dismiss() {
        popup?.dismiss()
        popup = null
    }
}
