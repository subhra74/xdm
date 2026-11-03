// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.adblock

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.webkit.URLUtil
import android.widget.EditText
import android.widget.Toast
import xdm.android.BottomSheet
import xdm.android.R
import kotlin.concurrent.thread

/** The filter lists: switch lists on or off, add one by URL, update now. */
object FilterListsDialog {
    fun show(activity: Activity, adBlocker: AdBlocker) {
        val lists = adBlocker.lists().filter { !it.automatic }
        val checked = BooleanArray(lists.size) { lists[it].enabled }
        var changed = false
        BottomSheet(activity, activity.getString(R.string.adblock_lists))
            .toggles(lists.map { it.title }, checked) { which, on ->
                adBlocker.setListEnabled(lists[which].id, on)
                changed = true
            }
            .neutral(R.string.adblock_add_list) {
                addList(activity, adBlocker)
                true
            }
            .button(R.string.adblock_update_now) {
                update(activity, adBlocker)
                true
            }
            .button(R.string.action_done) {
                when {
                    // A list that isn't in the app was switched on: fetch it first.
                    adBlocker.needsDownload() -> update(activity, adBlocker, missingOnly = true)
                    changed -> thread(name = "adblock-recompile") { adBlocker.recompile() }
                }
                true
            }
            .show()
    }

    private fun addList(activity: Activity, adBlocker: AdBlocker) {
        val input = EditText(activity).apply {
            hint = activity.getString(R.string.adblock_add_list_hint)
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        // Validate before closing: a bad address keeps the sheet open with an error.
        BottomSheet(activity, activity.getString(R.string.adblock_add_list))
            .add(input)
            .buttons(R.string.adblock_add_list) {
                val url = input.text.toString().trim()
                if (!URLUtil.isNetworkUrl(url)) {
                    input.error = activity.getString(R.string.adblock_add_list_invalid)
                    return@buttons false
                }
                adBlocker.addList(url)
                update(activity, adBlocker)
                true
            }
            .show()
        input.requestFocus()
    }

    private fun update(activity: Activity, adBlocker: AdBlocker, missingOnly: Boolean = false) {
        val app = activity.applicationContext
        Toast.makeText(app, R.string.adblock_updating, Toast.LENGTH_SHORT).show()
        val total = if (missingOnly) adBlocker.lists().count { it.enabled && !it.bundled } else adBlocker.lists().count { it.enabled }
        thread(name = "adblock-update") {
            val updated = try {
                adBlocker.update(missingOnly)
            } catch (e: Exception) {
                0
            }
            Handler(Looper.getMainLooper()).post {
                val message = if (updated == 0) app.getString(R.string.adblock_update_failed) else app.getString(R.string.adblock_updated, updated, total)
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            }
        }
    }
}
