// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android

import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.view.View
import android.widget.TextView
import xdm.android.download.LinkKind
import xdm.android.download.NewDownloadDialog

/**
 * "Offer copied links": when XDM comes back to the front with a web link on the clipboard that it hasn't
 * offered yet, a bar above the bottom tabs offers to download it (a web page: to open it in the browser). The
 * bar stays until Download (Open) or ✕, or
 * until XDM goes to the background; on Android 12+ it appears once the system's "pasted from your
 * clipboard" notice, shown in the same place, is gone. Only links copied while XDM was away
 * count: one copied inside XDM (the address bar, Copy link) is never offered back. Android 12+ tells the
 * user each time an app reads the clipboard, so the clip itself is read only when its timestamp shows it
 * is new (8.0+; older versions have no timestamp and fall back to "not the link offered last").
 */
object ClipboardOffer {
    /** When XDM last went to the background ([System.currentTimeMillis]); 0 before that. */
    private var leftAt = 0L

    /** Set when XDM comes to the front; the first focus after that checks the clipboard. */
    private var returned = false

    /** From the activity's `onStart`. */
    fun onStart() {
        returned = true
    }

    /** The bar on screen, or waiting to appear; null when there is none. */
    private var bar: View? = null

    /** The bar's delayed appearance (Android 12+), cancelled if XDM leaves first. */
    private var pendingShow: Runnable? = null

    /** From the activity's `onStop`: the offer ends with the visit. */
    fun onStop() {
        leftAt = System.currentTimeMillis()
        hide()
    }

    private const val KEY_STAMP = "clip_stamp"
    private const val KEY_LAST = "clip_last"
    /** How long the system's clipboard notice stays (a short toast) and a little more. */
    private const val NOTICE_MS = 2500L
    /** A web link, or a magnet link (offered as a torrent). */
    private val URL = Regex("""https?://\S+|magnet:\?\S+""", RegexOption.IGNORE_CASE)

    /** From the activity's `onWindowFocusChanged(true)`: only the first focus after coming back counts. */
    fun check(activity: MainActivity) {
        if (!returned) return
        returned = false
        if (!AppServices.downloads.settings.offerClipboard) return
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        val description = clipboard.primaryClipDescription ?: return
        if (!description.hasMimeType("text/*")) return
        val prefs = activity.getSharedPreferences("lists", Context.MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 26) {
            val stamp = description.timestamp
            // Copied before XDM went away: inside XDM, or already passed over.
            if (stamp == prefs.getLong(KEY_STAMP, 0) || stamp <= leftAt) return
            prefs.edit().putLong(KEY_STAMP, stamp).apply()
        }
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)?.toString() ?: return
        val url = URL.find(text)?.value?.trimEnd('.', ',', ')', '"', '\'') ?: return
        if (url == prefs.getString(KEY_LAST, null)) return
        prefs.edit().putString(KEY_LAST, url).apply()
        show(activity, url)
    }

    private fun show(activity: MainActivity, url: String) {
        hide()
        val view = activity.findViewById<View>(R.id.clip_bar)
        bar = view
        view.findViewById<TextView>(R.id.clip_url).text = url
        // A web page is opened, not downloaded: saving its HTML would show nothing useful.
        val page = !url.startsWith("magnet:", ignoreCase = true) && !LinkKind.namesFile(url, null)
        view.findViewById<TextView>(R.id.clip_offer).setText(if (page) R.string.clip_offer_page else R.string.clip_offer)
        val action = view.findViewById<TextView>(R.id.clip_download)
        action.setText(if (page) R.string.action_open else R.string.action_download)
        action.setOnClickListener {
            hide()
            if (page) activity.openUrl(url) else NewDownloadDialog.show(activity, url = url)
        }
        view.findViewById<View>(R.id.clip_close).setOnClickListener { hide() }
        val appear = Runnable {
            pendingShow = null
            view.visibility = View.VISIBLE
        }
        // Android 12+ shows its clipboard notice where the bar goes: wait for it to go.
        if (Build.VERSION.SDK_INT >= 31) {
            pendingShow = appear
            view.postDelayed(appear, NOTICE_MS)
        } else {
            appear.run()
        }
    }

    private fun hide() {
        val view = bar ?: return
        pendingShow?.let { view.removeCallbacks(it) }
        pendingShow = null
        view.visibility = View.GONE
        bar = null
    }
}
