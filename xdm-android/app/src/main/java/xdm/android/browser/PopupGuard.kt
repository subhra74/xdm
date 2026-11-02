// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.webkit.WebView
import xdm.adblock.Domains

/** Something a page tried to open, held until the user decides. */
class HeldItem(val kind: Int, val url: String, var popup: BrowserTab?, val reason: Int = NO_TAP) {
    companion object {
        const val POPUP = 0
        const val REDIRECT = 1
        const val APP = 2

        // Why a popup was held, shown in the list.
        const val NO_TAP = 0
        const val TAPPED = 1
        const val SPONSORED = 2
        const val NOT_THE_TAPPED_LINK = 3
    }
}

/**
 * Popups, redirects and app links. Every popup gets a real WebView, kept off-screen until its
 * target is known (its first request, usually within milliseconds), so one the user opens keeps
 * its `window.opener` (sign-in and payment pages need it). Then:
 *
 * - a `$popup` filter rule match is dropped and counted on the shield;
 * - a tap on a link marked `rel="sponsored"` is held, even on a site whose popups are allowed;
 * - a site whose popups the user allowed gets the popup as a tab;
 * - a tapped popup to one of a short, fixed list of sign-in and payment pages opens as a tab,
 *   so "Sign in with ..." buttons keep working;
 * - everything else is held behind the popup badge. A tap alone isn't trusted: ad scripts open
 *   a window on any tap anywhere on the page, and sites dress ads up as ordinary links.
 *
 * Held popups stay live for [HOLD_MS], then only their URL is kept. Main thread only, apart
 * from [onPopupTarget], which posts.
 */
internal class PopupGuard(private val manager: TabManager) {
    private class Pending(val opener: BrowserTab, val userGesture: Boolean, val tap: TapInfo?)

    private val main = Handler(Looper.getMainLooper())
    private val pending = HashMap<BrowserTab, Pending>()

    fun onCreateWindow(opener: BrowserTab, userGesture: Boolean, resultMsg: Message): Boolean {
        val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
        if (!userGesture && sitePopups(opener) == SiteSettings.POPUPS_BLOCK) return false
        val popup = manager.createPopupTab(opener, insert = false)
        popup.awaitingTarget = true
        // The page script reported the tap at pointerdown, well before the click opened this.
        val tap = opener.lastTap?.takeIf { userGesture && SystemClock.elapsedRealtime() - it.time < TAP_WINDOW_MS }
        pending[popup] = Pending(opener, userGesture, tap)
        transport.webView = popup.webView
        resultMsg.sendToTarget()
        // A popup the opener writes into itself never loads a URL; decide on it anyway.
        main.postDelayed({ decide(popup, popup.pageUrl.ifEmpty { "about:blank" }) }, TARGET_WAIT_MS)
        return true
    }

    /** The popup's first top-level URL; called on its WebView's IO thread. */
    fun onPopupTarget(popup: BrowserTab, url: String) {
        main.post { decide(popup, url) }
    }

    private fun decide(popup: BrowserTab, url: String) {
        val p = pending.remove(popup) ?: return
        popup.awaitingTarget = false
        val opener = p.opener
        if (manager.adBlocker?.isBlockedPopup(url, opener.pageUrl) == true) {
            manager.close(popup)
            opener.blocked.incrementAndGet()
            manager.notifyTabUpdated(opener)
            return
        }
        val popups = sitePopups(opener)
        val sponsored = p.tap?.sponsored == true
        when {
            sponsored -> hold(opener, HeldItem(HeldItem.POPUP, url, popup, HeldItem.SPONSORED), fromTap = true)
            popups == SiteSettings.POPUPS_ALLOW -> manager.adoptPopupTab(popup)
            p.userGesture && popups != SiteSettings.POPUPS_BLOCK && isSignIn(url) -> manager.adoptPopupTab(popup)
            else -> hold(opener, HeldItem(HeldItem.POPUP, url, popup, reason(p, url)), fromTap = p.userGesture)
        }
    }

    private fun reason(p: Pending, url: String): Int {
        if (!p.userGesture) return HeldItem.NO_TAP
        val tapped = p.tap?.href.orEmpty()
        // The tap was on a link, but what opened is somewhere else: a script rode on the tap.
        return if (tapped.isNotEmpty() && site(tapped) != site(url)) HeldItem.NOT_THE_TAPPED_LINK else HeldItem.TAPPED
    }

    private fun isSignIn(url: String): Boolean {
        val host = Uri.parse(url).host?.lowercase() ?: return false
        return SIGN_IN_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    private fun site(url: String) = Uri.parse(url).host?.lowercase()?.let { Domains.base(it) }

    /** Whether a cross-site navigation of [tab]'s page to [url] that the user didn't tap for should be held. */
    fun shouldHoldRedirect(tab: BrowserTab, url: Uri): Boolean {
        if (!tab.pageFinished || sitePopups(tab) == SiteSettings.POPUPS_ALLOW) return false
        val from = Uri.parse(tab.url).host ?: return false
        val to = url.host ?: return false
        return Domains.base(from.lowercase()) != Domains.base(to.lowercase())
    }

    fun hold(opener: BrowserTab, item: HeldItem, fromTap: Boolean = false) {
        if (sitePopups(opener) == SiteSettings.POPUPS_BLOCK || opener.held.size >= MAX_HELD) {
            item.popup?.let { manager.close(it) }
            opener.heldDropped++
        } else {
            opener.held.add(0, item)
            item.popup?.webView?.onPause()
            main.postDelayed({
                // After a while keep only the address: the page behind it may be running ads.
                val popup = item.popup
                if (popup != null && item in opener.held) {
                    item.popup = null
                    manager.close(popup)
                }
            }, HOLD_MS)
        }
        manager.notifyTabUpdated(opener)
        // The user tapped and seemingly nothing happened: point them at the badge.
        if (fromTap) manager.ui?.onPopupHeld(opener)
    }

    fun open(opener: BrowserTab, item: HeldItem) {
        opener.held.remove(item)
        when (item.kind) {
            HeldItem.POPUP -> {
                val popup = item.popup
                if (popup != null) manager.adoptPopupTab(popup) else manager.newTab(item.url, opener.incognito, opener = opener)
            }
            HeldItem.REDIRECT -> opener.webView?.loadUrl(item.url)
            HeldItem.APP -> manager.ui?.openExternal(opener, Uri.parse(item.url), userGesture = true)
        }
        manager.notifyTabUpdated(opener)
    }

    fun block(opener: BrowserTab, item: HeldItem) {
        opener.held.remove(item)
        item.popup?.let { manager.close(it) }
        manager.notifyTabUpdated(opener)
    }

    /** The opener moved to another page: what its old page tried to open no longer applies. */
    fun clear(opener: BrowserTab) {
        if (opener.held.isEmpty() && opener.heldDropped == 0) return
        opener.held.toList().forEach { item -> item.popup?.let { manager.close(it) } }
        opener.held.clear()
        opener.heldDropped = 0
        manager.notifyTabUpdated(opener)
    }

    fun forget(popup: BrowserTab) {
        pending.remove(popup)
    }

    private fun sitePopups(tab: BrowserTab): Int {
        val host = Uri.parse(tab.url).host ?: return SiteSettings.POPUPS_ASK
        return manager.sites?.get(host)?.popups ?: SiteSettings.POPUPS_ASK
    }

    private companion object {
        /**
         * Sign-in and payment pages that open in a popup from a button, often on another site.
         * Kept short and fixed: these alone open on a tap without asking.
         */
        val SIGN_IN_HOSTS = setOf(
            "accounts.google.com", "appleid.apple.com", "login.microsoftonline.com", "login.live.com",
            "facebook.com", "github.com", "x.com", "twitter.com", "discord.com", "linkedin.com",
            "paypal.com", "checkout.stripe.com", "auth0.com", "okta.com",
        )
        const val MAX_HELD = 3
        const val HOLD_MS = 30_000L
        const val TARGET_WAIT_MS = 2_000L
        const val TAP_WINDOW_MS = 2_000L
    }
}
