// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.app.Activity
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.ViewGroup
import android.webkit.URLUtil
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import xdm.android.BottomSheet
import xdm.android.R
import xdm.core.network.http.HeaderMap
import xdm.core.util.FormatHelper
import kotlin.concurrent.thread

/**
 * New download, laid out like the desktop's: address and file, then category with the size beside it,
 * folder, free space and segments, and Cancel, Later and Download. Opened from the
 * + button, and by the browser for a link the page hands over as a download (with the request's headers
 * and cookies). Download opens the [ProgressSheet]; Later adds it paused.
 */
object NewDownloadDialog {
    fun show(
        activity: Activity, url: String? = null, fileName: String? = null, headers: HeaderMap? = null,
        cookie: String? = null, origin: String? = null, contentDisposition: String? = null, mimeType: String? = null,
        size: Long? = null,
    ) {
        val initialName = fileName ?: url?.let { URLUtil.guessFileName(it, contentDisposition, mimeType) }.orEmpty()
        val urlField = EditText(activity).apply {
            hint = activity.getString(R.string.new_download_url)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setText(url.orEmpty())
        }
        val nameField = EditText(activity).apply {
            hint = activity.getString(R.string.new_download_name)
            isSingleLine = true
            setText(initialName)
        }
        // A browser capture is sorted by the category rules; an address typed by hand starts at None.
        val rows = DestinationRows(activity, initialName, url, origin, autoCategory = url != null)
        rows.size = size?.takeIf { it > 0 }
        rows.sizeInfo.text = size?.takeIf { it > 0 }?.let { FormatHelper.formatSize(it.toDouble()) } ?: "---"

        // Until the name is edited by hand, it follows the address.
        var settingName = false
        var nameEdited = fileName != null
        nameField.addTextChangedListener(afterChange {
            if (!settingName) nameEdited = true
            rows.fileNameChanged(it)
        })
        urlField.addTextChangedListener(afterChange {
            if (nameEdited) return@afterChange
            settingName = true
            nameField.setText(if (URLUtil.isNetworkUrl(it.trim())) URLUtil.guessFileName(it.trim(), null, null) else "")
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

        fun submit(now: Boolean): Boolean {
            val address = urlField.text.toString().trim()
            if (!URLUtil.isNetworkUrl(address)) {
                urlField.error = activity.getString(R.string.new_download_invalid)
                return false
            }
            val name = nameField.text.toString().trim().takeIf { it.isNotEmpty() }
            // The browser's headers and size belong to the address it captured, not to one typed over it.
            val same = address == url
            val folder = rows.folder
            val categoryId = rows.categoryId
            val segments = rows.segments
            thread(name = "add-download") {
                val id = Downloads.instance.addHttp(
                    address, name, folder = folder, categoryId = categoryId, headers = headers.takeIf { same },
                    cookie = cookie.takeIf { same }, origin = origin, contentDisposition = contentDisposition.takeIf { same },
                    mimeType = mimeType.takeIf { same }, size = size.takeIf { same }, segments = segments, runNow = now,
                )
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    if (now) ProgressSheet.show(activity, id)
                    else Toast.makeText(activity, activity.getString(R.string.download_added, name ?: address), Toast.LENGTH_SHORT).show()
                }
            }
            return true
        }
        sheet.button(android.R.string.cancel) { true }
            .button(R.string.action_later) { submit(now = false) }
            .button(R.string.action_download) { submit(now = true) }
        sheet.show()
        // An empty address field gets the keyboard straight away.
        if (url == null) urlField.requestFocus()
    }

    private fun afterChange(onChange: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) = onChange(s?.toString().orEmpty())
    }
}
