// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.storage

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract

/** An activity that can open the system folder picker for the sheets it shows ([FolderPicker]). */
interface FolderPickerHost {
    /**
     * Opens the system folder picker, at [initialDocId] on the external storage provider where Android
     * supports it (8.0+); [callback] gets the tree URI, or null when the user backed out.
     */
    fun pickFolder(initialDocId: String?, callback: (Uri?) -> Unit)
}

/**
 * The system folder picker for one activity: the activity starts it through [pick] and hands its results
 * to [onActivityResult]. Both the main screen and the sheet over other apps own one, so "Another folder…"
 * works in either.
 */
class FolderPicker(private val activity: Activity) {
    private var callback: ((Uri?) -> Unit)? = null

    fun pick(initialDocId: String?, callback: (Uri?) -> Unit) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        )
        if (initialDocId != null && Build.VERSION.SDK_INT >= 26) {
            intent.putExtra(
                DocumentsContract.EXTRA_INITIAL_URI,
                DocumentsContract.buildDocumentUri(DocIds.EXTERNAL_STORAGE_AUTHORITY, initialDocId),
            )
        }
        this.callback = callback
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, REQUEST)
        } catch (e: ActivityNotFoundException) {
            this.callback = null
            callback(null)
        }
    }

    /** True when the result was the picker's. */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST) return false
        val cb = callback
        callback = null
        cb?.invoke(if (resultCode == Activity.RESULT_OK) data?.data else null)
        return true
    }

    private companion object {
        const val REQUEST = 7101
    }
}
