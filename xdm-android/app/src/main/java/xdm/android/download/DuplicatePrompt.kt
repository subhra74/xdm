// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.app.Activity
import xdm.android.BottomSheet
import xdm.android.MainActivity
import xdm.android.R
import xdm.core.util.FormatHelper
import xdm.manager.DbRecord
import xdm.manager.DuplicateKind
import xdm.manager.DuplicateMatch
import xdm.manager.RecordStatus

/**
 * The New download sheet's duplicate prompt, as on the desktop: the existing download's name, size and
 * status, with Download again, Cancel (drops the new download), and Resume for a paused or failed one or
 * Open folder for a finished one (both also drop it). Swiping it away goes back to the form.
 */
object DuplicatePrompt {
    fun show(activity: Activity, match: DuplicateMatch, onCancel: () -> Unit, onAgain: () -> Unit) {
        val rec = match.record
        val details = listOfNotNull(
            rec.fileName,
            rec.size.takeIf { it > 0 }?.let { FormatHelper.formatSize(it.toDouble()) },
            statusText(activity, rec),
        )
        val intro = activity.getString(if (match.kind == DuplicateKind.SAME_URL) R.string.dup_same else R.string.dup_likely)
        val sheet = BottomSheet(activity, activity.getString(R.string.dup_title))
            .message(intro + "\n\n" + details.joinToString("\n") + "\n\n" + activity.getString(R.string.dup_ask))
        when (rec.status) {
            RecordStatus.FINISHED -> sheet.neutral(R.string.action_open_folder) {
                FileActions.openFolder(activity, rec) { (activity as? MainActivity)?.showDownload(rec.id) }
                onCancel()
                true
            }
            RecordStatus.PAUSED, RecordStatus.ERROR -> sheet.neutral(R.string.action_resume) {
                MobileData.resume(activity, listOf(rec.id)) { Downloads.instance.manager.resumeDownload(it) }
                onCancel()
                true
            }
            else -> Unit
        }
        sheet.button(android.R.string.cancel) {
            onCancel()
            true
        }.button(R.string.dup_download_again) {
            onAgain()
            true
        }.show()
    }

    private fun statusText(activity: Activity, rec: DbRecord): String = when (rec.status) {
        RecordStatus.FINISHED -> activity.getString(R.string.status_finished)
        RecordStatus.READY -> activity.getString(R.string.status_queued)
        RecordStatus.PAUSED -> activity.getString(R.string.status_paused)
        RecordStatus.ERROR -> activity.getString(R.string.status_failed)
        RecordStatus.DOWNLOADING, RecordStatus.ASSEMBLING, RecordStatus.MOVING -> activity.getString(R.string.status_downloading)
    }
}
