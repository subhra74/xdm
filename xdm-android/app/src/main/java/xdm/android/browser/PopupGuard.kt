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

/**
 * Something a page tried to open, offered behind the popup badge for [PopupGuard.HOLD_MS].
 * A held real popup keeps its [popup] tab (off-screen) meanwhile, so Open keeps `window.opener`.
 */
class HeldItem(val kind: Int, val url: String, var popup: BrowserTab? = null, val reason: Int = NO_TAP) {
    /** When it was held ([SystemClock.elapsedRealtime]); it's dropped [PopupGuard.HOLD_MS] later. */
    var heldAt = 0L

    companion object {
        const val POPUP = 0
        const val REDIRECT = 1
        const val APP = 2

        // Why it was held, shown in the list.
        const val NO_TAP = 0
        const val TAPPED = 1
        const val SPONSORED = 2
        const val NOT_THE_TAPPED_LINK = 3
        const val SCRIPT_CLICK = 4
        const val TAB_UNDER = 5
    }
}

/**
 * Popups, redirects and app links.
 *
 * Script `window.open` calls get a decoy from the page script and are offered here.
 * Real windows (links with `target=_blank`, allowed `window.open` calls) get a WebView kept
 * off-screen until its first request names the target, then:
 *
 * - a listed host is dropped and counted on the shield;
 * - a tap on a link marked `rel="sponsored"` is held, even on a site whose popups are allowed;
 * - a site whose popups the user allowed gets it as a tab;
 * - after a tap, a sign-in or payment page from a short fixed list opens as a tab;
 * - everything else is held, labelled "not the link you tapped" when the window goes to
 *   another site than the tapped link. A tap alone isn't trusted: ad scripts ride on taps and
 *   sites dress ads up as ordinary links.
 *
 * A page jumping to another site after loading without a tap, an app link without a tap, a
 * tab-under and clicks the page made itself are held the same way.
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
        // Its target is only known later, but the opener may jump to the ad before that (tab-under).
        if (userGesture) opener.popupStoppedAt = SystemClock.elapsedRealtime()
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
        if (isListed(opener, url)) {
            manager.close(popup)
            stopped(opener, p.userGesture)
            return
        }
        val popups = sitePopups(opener)
        val reason = reason(p, url)
        when {
            p.tap?.sponsored == true -> hold(opener, HeldItem(HeldItem.POPUP, url, popup, HeldItem.SPONSORED), fromTap = true)
            popups == SiteSettings.POPUPS_ALLOW -> adopt(opener, popup)
            p.userGesture && isSignIn(url) -> adopt(opener, popup)
            else -> hold(opener, HeldItem(HeldItem.POPUP, url, popup, reason), fromTap = p.userGesture)
        }
    }

    private fun adopt(opener: BrowserTab, popup: BrowserTab) {
        // It opened, so it wasn't a stopped popup: no tab-under check follows.
        opener.popupStoppedAt = 0L
        manager.adoptPopupTab(popup)
    }

    private fun reason(p: Pending, url: String): Int = if (!p.userGesture) HeldItem.NO_TAP else reason(p.tap, url)

    private fun reason(tap: TapInfo?, url: String): Int {
        val tapped = tap?.href.orEmpty()
        // The tap was on a link, but what opened is somewhere else: a script rode on the tap.
        return if (tapped.isNotEmpty() && site(tapped) != site(url)) HeldItem.NOT_THE_TAPPED_LINK else HeldItem.TAPPED
    }

    /** A window.open the page script answered with a decoy. */
    fun onDecoyOpen(opener: BrowserTab, url: String, userGesture: Boolean) {
        if (url.isNotEmpty() && isListed(opener, url)) {
            stopped(opener, userGesture)
            return
        }
        if (userGesture) opener.popupStoppedAt = SystemClock.elapsedRealtime()
        val reason = if (!userGesture) HeldItem.NO_TAP else reason(opener.lastTap, url)
        hold(opener, HeldItem(HeldItem.POPUP, url.ifEmpty { "about:blank" }, null, reason), userGesture)
    }

    private fun isListed(opener: BrowserTab, url: String) =
        manager.adBlocker?.isBlockedPopup(url, opener.pageUrl.ifEmpty { opener.url }) == true

    /** A popup dropped for its listed host: counted on the shield, and a tab-under may follow. */
    private fun stopped(opener: BrowserTab, userGesture: Boolean) {
        if (userGesture) opener.popupStoppedAt = SystemClock.elapsedRealtime()
        opener.blocked.incrementAndGet()
        manager.notifyTabUpdated(opener)
    }

    fun popupsAllowed(tab: BrowserTab): Boolean = sitePopups(tab) == SiteSettings.POPUPS_ALLOW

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

    /**
     * A tab-under: the user tapped, a popup was stopped, and the page now jumps to another
     * site that isn't the link they tapped (the script meant the popup for the real page and this
     * tab for the ad). The page script catches most of these itself; this is the fallback.
     */
    fun isTabUnder(tab: BrowserTab, url: Uri): Boolean {
        if (SystemClock.elapsedRealtime() - tab.popupStoppedAt > TAB_UNDER_MS) return false
        if (sitePopups(tab) == SiteSettings.POPUPS_ALLOW) return false
        val from = Uri.parse(tab.url).host?.lowercase() ?: return false
        val to = url.host?.lowercase() ?: return false
        if (Domains.base(from) == Domains.base(to)) return false
        val tapped = tab.lastTap?.href.orEmpty()
        return tapped.isEmpty() || site(tapped) != Domains.base(to)
    }

    fun hold(opener: BrowserTab, item: HeldItem, fromTap: Boolean = false) {
        if (sitePopups(opener) == SiteSettings.POPUPS_BLOCK) {
            item.popup?.let { manager.close(it) }
            return
        }
        // Newest first; a page flooding popups pushes out its oldest ones.
        item.heldAt = SystemClock.elapsedRealtime()
        opener.held.add(0, item)
        item.popup?.webView?.onPause()
        while (opener.held.size > MAX_HELD) discard(opener.held.removeAt(opener.held.size - 1))
        main.postDelayed({
            if (opener.held.remove(item)) {
                discard(item)
                manager.notifyTabUpdated(opener)
            }
        }, HOLD_MS)
        manager.notifyTabUpdated(opener)
        // Say so over the address: after a tap the user expects something to open.
        manager.ui?.onPopupHeld(opener, item, fromTap)
    }

    private fun discard(item: HeldItem) {
        item.popup?.let { manager.close(it) }
        item.popup = null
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
        discard(item)
        manager.notifyTabUpdated(opener)
    }

    /** The opener moved to another page: what its old page tried to open no longer applies. */
    fun clear(opener: BrowserTab) {
        opener.popupChipShown = false
        if (opener.held.isEmpty()) return
        opener.held.toList().forEach(::discard)
        opener.held.clear()
        manager.notifyTabUpdated(opener)
    }

    fun forget(popup: BrowserTab) {
        pending.remove(popup)
    }

    private fun sitePopups(tab: BrowserTab): Int {
        val host = Uri.parse(tab.pageUrl.ifEmpty { tab.url }).host ?: return SiteSettings.POPUPS_ASK
        return manager.sites?.get(host)?.popups ?: SiteSettings.POPUPS_ASK
    }

    companion object {
        /**
         * Sign-in and payment pages that open in a popup from a button, often on another site.
         * Kept short and fixed: these get a real window (they need `window.opener`).
         */
        val SIGN_IN_HOSTS = setOf(
            "accounts.google.com", "appleid.apple.com", "login.microsoftonline.com", "login.live.com",
            "facebook.com", "github.com", "x.com", "twitter.com", "discord.com", "linkedin.com",
            "paypal.com", "checkout.stripe.com", "auth0.com", "okta.com",
        )
        const val HOLD_MS = 15_000L
        private const val MAX_HELD = 3
        private const val TAB_UNDER_MS = 2_000L
        private const val TARGET_WAIT_MS = 2_000L
        private const val TAP_WINDOW_MS = 2_000L
    }
}
