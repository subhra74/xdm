// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import xdm.android.BottomSheet
import xdm.android.R
import xdm.android.storage.AndroidStorage

/**
 * The storage permission on Android 7–10, asked for where it's needed: before a download into the
 * phone's shared storage starts, when such a folder is chosen, and from the "can't save here" banner
 * and a failed download's Retry. Refused, it says why in a sheet: Allow asks again; refused for good
 * (the system won't ask any more), Open settings takes the user to XDM's app settings.
 *
 * Activities that call [ensure] forward [onRequestPermissionsResult] here.
 */
object StorageAccess {
    const val REQUEST = 7103

    private class Pending(val folder: String, val onReady: () -> Unit, val onCancel: () -> Unit)

    private var pending: Pending? = null

    /**
     * Runs [onReady] once XDM may save in [folder]: at once when no permission is needed (Android 11+,
     * SD cards, folders covered by a grant, or already allowed), else after the user allows it. [onCancel]
     * runs if the user leaves without allowing it.
     */
    fun ensure(activity: Activity, folder: String, onCancel: () -> Unit = {}, onReady: () -> Unit) {
        if (!Downloads.instance.storage.needsPermission(folder)) return onReady()
        pending = Pending(folder, onReady, onCancel)
        activity.requestPermissions(AndroidStorage.STORAGE_PERMISSIONS, REQUEST)
    }

    /** The activity's permission result; true when it was this request. */
    fun onRequestPermissionsResult(activity: Activity, requestCode: Int, permissions: Array<out String>, results: IntArray): Boolean {
        if (requestCode != REQUEST) return false
        val p = pending ?: return true
        pending = null
        if (results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }) {
            // Android remounts storage for the running app, so writes work at once.
            Downloads.instance.storage.clearRefused(p.folder)
            Downloads.instance.prepareFolders()
            p.onReady()
        } else {
            explain(activity, p, forGood = permissions.any { !activity.shouldShowRequestPermissionRationale(it) })
        }
        return true
    }

    private fun explain(activity: Activity, p: Pending, forGood: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) return p.onCancel()
        var acted = false
        BottomSheet(activity, activity.getString(R.string.storage_needed_title))
            .message(activity.getString(if (forGood) R.string.storage_needed_settings else R.string.storage_needed_body))
            .buttons(if (forGood) R.string.storage_open_settings else R.string.storage_allow) {
                acted = true
                if (forGood) {
                    // Coming back refreshes what depends on it (the banner); the user starts the download again.
                    openSettings(activity)
                    p.onCancel()
                } else {
                    ensure(activity, p.folder, p.onCancel, p.onReady)
                }
                true
            }
            .apply { setOnDismissListener { if (!acted) p.onCancel() } }
            .show()
    }

    private fun openSettings(activity: Activity) {
        activity.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}
