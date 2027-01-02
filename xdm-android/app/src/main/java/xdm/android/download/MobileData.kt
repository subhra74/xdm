// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.app.Activity
import android.widget.Toast
import xdm.android.AppServices
import xdm.android.BottomSheet
import xdm.android.R

/**
 * What the user starts or resumes while "Download on Wi-Fi only" holds downloads back (a metered network):
 * a sheet asks "Download now" or "Wait for Wi-Fi" instead of the download pausing again by itself. With
 * Wi-Fi only off, or on Wi-Fi, everything goes ahead at once. Main thread.
 */
object MobileData {
    /** Resumes [ids] (with [resume]), asking first on mobile data. */
    fun resume(activity: Activity, ids: List<Long>, resume: (Long) -> Unit) {
        if (ids.isEmpty()) return
        val watcher = AppServices.networkWatcher
        if (!watcher.mustWait()) return ids.forEach(resume)
        ask(activity) { now ->
            if (now) {
                watcher.allow(ids)
                ids.forEach(resume)
            } else {
                watcher.queue(ids)
                Toast.makeText(activity, R.string.mobile_data_waiting, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Before a new download is added: on mobile data asks, and with "Download now" lets the next one run.
     * [add] runs either way; with "Wait for Wi-Fi" the download pauses as it starts and goes on on Wi-Fi.
     */
    fun beforeAdd(activity: Activity, add: () -> Unit) {
        val watcher = AppServices.networkWatcher
        if (!watcher.mustWait()) return add()
        ask(activity) { now ->
            if (now) watcher.allowNext()
            add()
        }
    }

    /**
     * A sheet's Download button: with nothing to ask, runs [add] and returns true (the sheet closes);
     * otherwise asks over [sheet], which closes after the choice, and returns false. Asks first for the
     * storage permission when saving in [folder] needs it (Android 7–10, the phone's shared storage).
     */
    fun downloadButton(activity: Activity, sheet: android.app.Dialog, folder: String, add: () -> Unit): Boolean {
        if (Downloads.instance.storage.needsPermission(folder)) {
            StorageAccess.ensure(activity, folder) { if (downloadButton(activity, sheet, folder, add)) sheet.dismiss() }
            return false
        }
        if (!AppServices.networkWatcher.mustWait()) {
            add()
            return true
        }
        beforeAdd(activity) {
            add()
            sheet.dismiss()
        }
        return false
    }

    private fun ask(activity: Activity, onChoice: (now: Boolean) -> Unit) {
        BottomSheet(activity, activity.getString(R.string.mobile_data_title))
            .message(activity.getString(R.string.mobile_data_body))
            .button(R.string.mobile_data_wait) {
                onChoice(false)
                true
            }
            .button(R.string.mobile_data_now) {
                onChoice(true)
                true
            }
            .show()
    }
}
