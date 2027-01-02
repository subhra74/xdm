// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.ViewGroup
import android.webkit.URLUtil
import android.widget.LinearLayout
import android.widget.Toast
import xdm.android.AppServices
import xdm.android.BottomSheet
import xdm.android.MainActivity
import xdm.android.R
import xdm.capture.CaptureHandler
import xdm.capture.ExtensionMessage
import xdm.core.downloaders.HttpDownloadTaskInfo
import xdm.core.network.http.HeaderMap
import xdm.core.util.CoreUtils
import xdm.core.util.FormatHelper
import xdm.core.util.getFileName
import xdm.manager.torrent.TorrentSource
import kotlin.concurrent.thread

/**
 * New download, laid out like the desktop's: address and file, then category with the size beside it,
 * folder, free space and segments, and Cancel, Later and Download. Opened from the + button (empty),
 * with a link from the clipboard ([url]), and for a link the browser or another app hands over as a
 * download ([task], built by [captured] through the desktop's own path). [onClose] then closes the
 * activity that shows it. Download opens the [ProgressSheet] (a toast instead when the activity is
 * closing); Later adds it paused.
 */
object NewDownloadDialog {
    /**
     * A download handed over with what the browser knew about it, turned into a task the way the
     * desktop does it for its extension's `/download` message ([CaptureHandler.toDownload]): its
     * headers filtered, size, origin, category and folder. Chrome hands the extension the name it
     * already took from Content-Disposition; the WebView gives the raw header, so the name comes
     * from xdm-core's parser here.
     */
    fun captured(
        url: String, headers: HeaderMap?, cookie: String?, origin: String?, contentDisposition: String?,
        mimeType: String?, size: Long?,
    ): HttpDownloadTaskInfo? {
        // CaptureHandler reads CaptureContext, which the capture host sets up. A link opened or shared while the
        // app wasn't running arrives before the browser has created it.
        AppServices.captureHost
        return captureMessage(url, headers, cookie, origin, contentDisposition, mimeType, size)
    }

    private fun captureMessage(
        url: String, headers: HeaderMap?, cookie: String?, origin: String?, contentDisposition: String?,
        mimeType: String?, size: Long?,
    ): HttpDownloadTaskInfo? = CaptureHandler.toDownload(
        ExtensionMessage(
            url = url, cookie = cookie, requestHeaders = headers?.toMutableMap(),
            filename = getFileName(url, contentDisposition, mimeType), tabUrl = origin,
            fileSize = size?.takeIf { it > 0 }, mimeType = mimeType,
        )
    )

    fun show(activity: Activity, task: HttpDownloadTaskInfo? = null, url: String? = null, onClose: (() -> Unit)? = null) {
        // A magnet link is a torrent: Add torrent instead.
        if (url != null && TorrentDownloadDialog.isMagnet(url)) return TorrentDownloadDialog.show(activity, url, onClose = onClose)
        val given = task?.url ?: url
        // The name the sheet opened with, to tell a name the user typed from the one it was given.
        val initialName = task?.fileName ?: url?.let { getFileName(it) }.orEmpty()
        val urlField = BottomSheet.textField(activity).apply {
            hint = activity.getString(R.string.new_download_url)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setText(given.orEmpty())
        }
        val nameField = BottomSheet.textField(activity).apply {
            hint = activity.getString(R.string.new_download_name)
            isSingleLine = true
            setText(initialName)
        }
        // A handed-over link is sorted by the category rules; an address typed by hand starts at None.
        val rows = DestinationRows(activity, initialName, given, task?.origin, autoCategory = given != null)
        val size = task?.knownFileSize?.takeIf { it > 0 }
        rows.size = size
        rows.sizeInfo.text = size?.let { FormatHelper.formatSize(it.toDouble()) } ?: "---"

        // Set once the sheet exists: a magnet link or a .torrent link moves to Add torrent.
        var toTorrent: ((String, HttpDownloadTaskInfo?) -> Unit)? = null
        // Until the name is edited by hand, it follows the address.
        var settingName = false
        var nameEdited = false
        nameField.addTextChangedListener(afterChange {
            if (!settingName) nameEdited = true
            rows.fileNameChanged(it)
        })
        // A magnet link moves to Add torrent once typing stops (a paste at once, typing not half-way).
        val magnetCheck = Runnable {
            val text = urlField.text.toString().trim()
            if (TorrentDownloadDialog.isMagnet(text)) toTorrent?.invoke(text, null)
        }
        urlField.addTextChangedListener(afterChange {
            urlField.removeCallbacks(magnetCheck)
            if (it.trim().startsWith("magnet:", ignoreCase = true)) urlField.postDelayed(magnetCheck, 600)
            if (nameEdited) return@afterChange
            settingName = true
            nameField.setText(if (URLUtil.isNetworkUrl(it.trim())) getFileName(it.trim()) else "")
            settingName = false
        })

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            listOf(
                DestinationRows.fieldLabel(activity, R.string.field_address), urlField,
                DestinationRows.fieldLabel(activity, R.string.field_file), nameField, rows.view,
            ).forEach { addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
        }
        val sheet = BottomSheet(activity, activity.getString(R.string.new_download)).add(content)
        var switched = false
        if (onClose != null) sheet.setOnDismissListener { if (!switched) onClose() }
        toTorrent = { source, captured ->
            switched = true
            sheet.dismiss()
            TorrentDownloadDialog.show(activity, source, headers = captured?.headers, cookie = captured?.cookie, onClose = onClose)
        }

        // Set while the duplicate lookup runs, so a second tap doesn't add it twice.
        var checking = false
        fun submit(now: Boolean): Boolean {
            if (checking) return false
            val address = urlField.text.toString().trim()
            // A link to a .torrent file: Add torrent fetches it (with the browser's headers and cookie).
            if (URLUtil.isNetworkUrl(address) && TorrentSource.isTorrentFile(Uri.parse(address).path, null) &&
                Downloads.instance.manager.torrents.available
            ) {
                toTorrent?.invoke(address, task?.takeIf { it.url == address })
                return false
            }
            if (!URLUtil.isNetworkUrl(address)) {
                urlField.error = activity.getString(R.string.new_download_invalid)
                return false
            }
            // A web page typed or pasted here, not a download the browser caught: downloading it would only
            // save its HTML. It opens in the browser instead, where the page's own download is caught. A
            // file name typed by hand says the page itself is wanted.
            if (task?.url != address && !nameEdited && !LinkKind.namesFile(address, null)) {
                openPage(activity, address)
                sheet.dismiss()
                return false
            }
            val name =nameField.text.toString().trim().ifEmpty { getFileName(address) }
            // As on the desktop: what the browser saw (headers, cookie, size, ETag) belongs to the
            // address it captured, not to one typed over it; a name the user changed is kept.
            val captured = task?.takeIf { it.url == address }
            val folder = rows.folder
            val newTask = HttpDownloadTaskInfo(
                id = CoreUtils.uniqueId(), url = address, fileName = name,
                respectFileName = !name.equals(initialName, ignoreCase = true),
                cookie = captured?.cookie, headers = captured?.headers, origin = task?.origin,
                categoryId = rows.categoryId, targetFolder = folder, maxPiece = rows.segments, authInfo = null,
                knownFileSize = captured?.knownFileSize, etag = captured?.etag,
            )
            val add = { thread(name = "add-download") {
                val id = Downloads.instance.addHttp(newTask, runNow = now)
                val app = activity.applicationContext
                activity.runOnUiThread {
                    val added = app.getString(R.string.download_added, name)
                    // Over another app the activity is gone by now: a toast says it was added.
                    if (onClose != null) return@runOnUiThread Toast.makeText(app, added, Toast.LENGTH_SHORT).show()
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    if (now) ProgressSheet.show(activity, id)
                    else Toast.makeText(activity, added, Toast.LENGTH_SHORT).show()
                }
            }; Unit }
            // On mobile data with Wi-Fi only on, Download asks first; both ask for storage when it's needed.
            fun proceed(): Boolean {
                if (now) return MobileData.downloadButton(activity, sheet, folder, add)
                if (Downloads.instance.storage.needsPermission(folder)) {
                    StorageAccess.ensure(activity, folder) {
                        add()
                        sheet.dismiss()
                    }
                    return false
                }
                add()
                return true
            }
            // As on the desktop, an entry already in the list is asked about first. The lookup reads the
            // index file and may check the finished file on storage: off the main thread.
            checking = true
            thread(name = "duplicate-check") {
                val match = Downloads.instance.manager.duplicates.find(address, name, captured?.knownFileSize, captured?.etag)
                activity.runOnUiThread {
                    checking = false
                    if (activity.isFinishing || activity.isDestroyed || !sheet.isShowing) return@runOnUiThread
                    if (match == null) {
                        if (proceed()) sheet.dismiss()
                    } else {
                        DuplicatePrompt.show(activity, match, onCancel = { sheet.dismiss() }, onAgain = { if (proceed()) sheet.dismiss() })
                    }
                }
            }
            return false
        }
        sheet.button(android.R.string.cancel) { true }
            .button(R.string.action_later) { submit(now = false) }
            .button(R.string.action_download) { submit(now = true) }
        sheet.show()
        // An empty address field gets the keyboard straight away.
        if (given == null) urlField.requestFocus()
    }

    /** Opens the web page [url] in XDM's browser, with a note that its downloads are caught there. */
    fun openPage(activity: Activity, url: String) {
        if (activity is MainActivity) {
            activity.openUrl(url)
        } else {
            // Over another app (Share, Open with): the browser comes up in front of it.
            activity.startActivity(Intent(activity, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(Uri.parse(url)))
        }
        Toast.makeText(activity.applicationContext, R.string.page_link_opened, Toast.LENGTH_LONG).show()
    }

    private fun afterChange(onChange: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) = onChange(s?.toString().orEmpty())
    }
}
