// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import xdm.android.BottomSheet
import xdm.android.MainActivity
import xdm.android.R
import xdm.android.storage.DocIds
import xdm.core.downloaders.DownloadType
import xdm.core.util.FormatHelper
import xdm.manager.ChangeFolderPlan
import xdm.manager.ChangeFolderResult
import xdm.manager.DbRecord
import xdm.manager.RecordStatus
import xdm.manager.getFileFolder
import kotlin.concurrent.thread

/**
 * What a row's ⋮ offers. A finished file: Open, Share, Rename, Move to, Properties and the two deletes. An
 * unfinished download: Refresh link and Change folder while it is paused or failed, then Properties and
 * Delete. Main thread.
 */
object DownloadActions {
    private val main = Handler(Looper.getMainLooper())

    fun forFile(activity: MainActivity, rec: DbRecord, delete: (fromDisk: Boolean) -> Unit) {
        val sheet = BottomSheet(activity, rec.fileName)
        sheet.item(R.string.action_open) { FileActions.open(activity, rec) }
        sheet.item(R.string.action_share) { FileActions.share(activity, rec) }
        if (rec.downloadType == DownloadType.Torrent) sheet.item(R.string.torrent_details) { TorrentDetailsSheet.show(activity, rec.id) }
        if (FinishedFiles.supports(rec)) {
            sheet.item(R.string.action_rename) { rename(activity, rec) }
            sheet.item(R.string.action_move) { move(activity, rec) }
        }
        sheet.item(R.string.action_properties) { properties(activity, rec) }
        sheet.item(R.string.action_delete_file) { delete(true) }
        sheet.item(R.string.action_delete) { delete(false) }
        sheet.show()
    }

    fun forDownload(activity: MainActivity, rec: DbRecord, delete: () -> Unit) {
        val downloads = Downloads.instance
        val sheet = BottomSheet(activity, rec.fileName)
        if (RefreshLink.supports(rec.id)) sheet.item(R.string.refresh_link) { RefreshLink.start(activity, rec.id) }
        if (rec.downloadType == DownloadType.Torrent) sheet.item(R.string.torrent_details) { TorrentDetailsSheet.show(activity, rec.id) }
        val folder = downloads.targetFolderOf(rec.id)
        if (folder != null && downloads.manager.changeFolderPlan(rec.id, folder) != ChangeFolderPlan.NOT_ALLOWED) {
            sheet.item(R.string.action_change_folder) { changeFolder(activity, rec) }
        }
        sheet.item(R.string.action_properties) { properties(activity, rec) }
        sheet.item(R.string.action_delete_download) { delete() }
        sheet.show()
    }

    // region Finished files

    private fun rename(activity: MainActivity, rec: DbRecord) {
        val field = BottomSheet.textField(activity).apply {
            isSingleLine = true
            setText(rec.fileName)
            // The name without its extension is selected, ready to type over.
            val dot = rec.fileName.lastIndexOf('.').takeIf { it > 0 } ?: rec.fileName.length
            setSelection(0, dot)
        }
        BottomSheet(activity, activity.getString(R.string.action_rename))
            .add(field)
            .buttons(R.string.action_rename) {
                val name = field.text.toString().trim()
                if (name.isEmpty() || name.contains('/') || name == "." || name == "..") {
                    field.error = activity.getString(R.string.rename_invalid)
                    return@buttons false
                }
                thread(name = "rename-file") {
                    val error = runCatching { FinishedFiles.rename(activity, rec, name) }.exceptionOrNull()
                    main.post {
                        val text = when (error) {
                            null -> return@post
                            is FileAlreadyExistsException -> activity.getString(R.string.rename_taken, name)
                            else -> activity.getString(R.string.rename_failed, error.message ?: error.javaClass.simpleName)
                        }
                        Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
                    }
                }
                true
            }
            .show()
        field.requestFocus()
    }

    private fun move(activity: MainActivity, rec: DbRecord) {
        val current = Downloads.instance.targetFolderOf(rec.id)
        FolderChooser.show(activity, activity.getString(R.string.action_move), current) { location ->
            val app = activity.applicationContext
            Toast.makeText(app, app.getString(R.string.moving_file, rec.fileName), Toast.LENGTH_SHORT).show()
            thread(name = "move-file") {
                val result = runCatching { FinishedFiles.move(app, rec, location) }
                main.post {
                    val text = result.fold(
                        { app.getString(R.string.moved_file, it, LocationLabels.of(app, location)) },
                        { app.getString(R.string.move_failed, rec.fileName, it.message ?: it.javaClass.simpleName) },
                    )
                    Toast.makeText(app, text, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // endregion

    /** Moves a paused or failed download, with its parts, to another folder before it goes on. */
    private fun changeFolder(activity: MainActivity, rec: DbRecord) {
        val downloads = Downloads.instance
        FolderChooser.show(activity, activity.getString(R.string.action_change_folder), downloads.targetFolderOf(rec.id)) { location ->
            val app = activity.applicationContext
            when (downloads.manager.changeFolderPlan(rec.id, location)) {
                ChangeFolderPlan.SAME -> return@show
                ChangeFolderPlan.NOT_ALLOWED -> return@show Toast.makeText(app, R.string.change_folder_not_now, Toast.LENGTH_LONG).show()
                ChangeFolderPlan.PART_UNAVAILABLE -> return@show Toast.makeText(app, R.string.change_folder_part_missing, Toast.LENGTH_LONG).show()
                ChangeFolderPlan.MOVE -> {}
            }
            downloads.manager.changeFolder(rec.id, location) { result ->
                val text = when (result) {
                    ChangeFolderResult.DONE -> app.getString(R.string.moved_file, rec.fileName, LocationLabels.of(app, location))
                    ChangeFolderResult.NO_SPACE -> app.getString(R.string.change_folder_no_space)
                    ChangeFolderResult.CANCELLED -> return@changeFolder
                    ChangeFolderResult.FAILED -> app.getString(R.string.move_failed, rec.fileName, "")
                }
                main.post { Toast.makeText(app, text, Toast.LENGTH_LONG).show() }
            }
        }
    }

    /** Everything known about a download, in selectable text. */
    private fun properties(activity: MainActivity, rec: DbRecord) {
        val downloads = Downloads.instance
        val url = when (rec.downloadType) {
            DownloadType.Http -> downloads.taskInfoDB.getHttpTask(rec.id)?.url
            DownloadType.Hls -> downloads.taskInfoDB.getHlsTask(rec.id)?.url
            DownloadType.Dash -> downloads.taskInfoDB.getDashTask(rec.id)?.url
            else -> null
        }
        val folder = getFileFolder(rec)?.second
        val type = when (rec.downloadType) {
            DownloadType.Hls -> "HLS"
            DownloadType.Dash -> "DASH"
            DownloadType.Batch -> activity.getString(R.string.prop_type_batch)
            else -> FileTypes.categoryName(activity, downloads.settings.categories.firstOrNull { it.matches(rec.fileName) })
        }
        val status = when (rec.status) {
            RecordStatus.FINISHED -> activity.getString(R.string.progress_complete)
            RecordStatus.DOWNLOADING ->
                if (rec.allocating >= 0) activity.getString(R.string.status_allocating, rec.allocating)
                else activity.getString(R.string.progress_downloading, rec.progress)
            RecordStatus.READY -> activity.getString(R.string.status_queued)
            RecordStatus.PAUSED -> activity.getString(R.string.status_paused)
            RecordStatus.ERROR -> activity.getString(R.string.status_failed)
            RecordStatus.ASSEMBLING -> activity.getString(R.string.status_assembling, rec.progress)
            RecordStatus.MOVING -> activity.getString(R.string.status_moving, rec.progress)
        }
        val size = when {
            rec.size > 0 -> FormatHelper.formatSize(rec.size.toDouble())
            rec.downloaded > 0 -> FormatHelper.formatSize(rec.downloaded.toDouble())
            else -> null
        }
        val rows = listOf(
            R.string.prop_file to rec.fileName,
            R.string.prop_address to url,
            R.string.prop_page to downloads.manager.getRefererPage(rec.id),
            R.string.prop_folder to folder?.let { LocationLabels.of(activity, it) },
            R.string.field_size to size,
            R.string.prop_added to DateUtils.formatDateTime(activity, rec.date, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR),
            R.string.prop_type to type,
            R.string.prop_status to status,
        )
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            rows.forEach { (label, value) ->
                if (value.isNullOrEmpty()) return@forEach
                addView(DestinationRows.fieldLabel(activity, label), ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                addView(TextView(activity).apply {
                    text = value
                    setTextIsSelectable(true)
                    setTextColor(activity.getColor(R.color.text_primary))
                    textSize = 14f
                }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val pad = (8 * resources.displayMetrics.density).toInt()
            setPadding(0, 0, 0, pad)
        }
        BottomSheet(activity, activity.getString(R.string.action_properties)).add(content).button(R.string.action_close) { true }.show()
    }
}

/**
 * Picking a folder to move into: the download folder, each category's folder, the recent folders, or any
 * folder through the system picker. Main thread.
 */
object FolderChooser {
    fun show(activity: MainActivity, title: String, current: String?, onPick: (String) -> Unit) {
        val settings = Downloads.instance.settings
        val base = settings.baseFolder
        val sheet = BottomSheet(activity, title)
        val listed = LinkedHashSet<String>()
        fun add(icon: Int, name: String, location: String) {
            if (!listed.add(location)) return
            sheet.option(icon, name, LocationLabels.of(activity, location), selected = location == current) { onPick(location) }
        }
        add(R.drawable.ic_download, activity.getString(R.string.save_to_base), base)
        settings.categories.filter { it.folder != base }.forEach {
            add(FileTypes.categoryIcon(it), FileTypes.categoryName(activity, it), it.folder)
        }
        val recent = settings.folderHistory.filter { it !in listed }
        if (recent.isNotEmpty()) sheet.section(activity.getString(R.string.save_to_recent))
        recent.forEach { add(R.drawable.ic_history, LocationLabels.of(activity, it).substringAfterLast(" › ").substringAfterLast('/'), it) }
        sheet.divider()
            .option(R.drawable.ic_folder, activity.getString(R.string.save_in_other), null, action = true) {
                val start = current?.takeUnless { it.startsWith("content:") }?.let { DocIds.forPath(Downloads.instance.storage.volumes(), it) }
                activity.pickFolder(start) { uri ->
                    uri?.let { StorageDialog.grantedLocation(activity, it) }?.let { location ->
                        settings.folderPicked(location, noCategory = false, addToHistory = true)
                        onPick(location)
                    }
                }
            }
            .show()
    }
}
