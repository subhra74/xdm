// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.webkit.URLUtil
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import xdm.android.BottomSheet
import xdm.android.MainActivity
import xdm.android.R
import xdm.capture.CaptureContext
import xdm.core.network.http.HeaderMap
import xdm.manager.RecordStatus

/**
 * "Refresh link" for a paused or failed HTTP download whose address stopped working (expired, signed
 * links). Either the page it came from opens in the browser and the next file the page hands over, or
 * the next video picked there, becomes the download's new address; or the address is typed by hand.
 * Only the address, headers and cookie change; the parts already downloaded are kept. Main thread.
 */
object RefreshLink {
    /** The download waiting for a new link from the browser, or null. */
    private var pending: Long? = null

    /** Whether Refresh link applies to [id]: an HTTP download that is paused or failed. */
    fun supports(id: Long): Boolean {
        val downloads = Downloads.instance
        val rec = downloads.store.getById(id) ?: return false
        return rec.status.isStopped && downloads.taskInfoDB.getHttpTask(id) != null
    }

    fun start(activity: MainActivity, id: Long) {
        val downloads = Downloads.instance
        val rec = downloads.store.getById(id) ?: return
        val page = downloads.manager.getRefererPage(id)
        val sheet = BottomSheet(activity, activity.getString(R.string.refresh_link))
            .message(activity.getString(R.string.refresh_link_body, rec.fileName))
        if (page != null) {
            sheet.option(R.drawable.ic_globe, activity.getString(R.string.refresh_open_page), page) {
                pending = id
                activity.openUrl(page)
                showBar(activity, waiting = true)
            }
        }
        sheet.option(R.drawable.ic_fill_in, activity.getString(R.string.refresh_enter_address), null) { enterAddress(activity, id) }
        sheet.show()
    }

    /**
     * The browser has a file download for the user: when a refresh is waiting, it takes the link and true
     * comes back (no New download sheet); otherwise false.
     */
    fun takeDownload(activity: MainActivity, url: String, headers: HeaderMap?, cookie: String?): Boolean {
        val id = pending ?: return false
        apply(activity, id, url, headers, cookie)
        return true
    }

    /** As [takeDownload], for a video picked in the browser; a stream (HLS/DASH) can't replace a file's link. */
    fun takeVideo(activity: MainActivity, videoId: Long): Boolean {
        val id = pending ?: return false
        val source = CaptureContext.tracker.getHttpVideo(videoId)
        if (source == null) {
            Toast.makeText(activity, R.string.refresh_not_a_file, Toast.LENGTH_LONG).show()
            return true
        }
        apply(activity, id, source.url, source.headers, source.cookie)
        return true
    }

    private fun apply(activity: MainActivity, id: Long, url: String, headers: HeaderMap?, cookie: String?) {
        pending = null
        Downloads.instance.manager.updateDownloadLink(id, url, headers, cookie)
        showBar(activity, waiting = false, id = id)
    }

    /** Typing the new address by hand, with the cookie the old one used (servers often need it). */
    private fun enterAddress(activity: MainActivity, id: Long) {
        val task = Downloads.instance.taskInfoDB.getHttpTask(id) ?: return
        val url = BottomSheet.textField(activity).apply {
            hint = activity.getString(R.string.new_download_url)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setText(task.url)
        }
        val cookie = BottomSheet.textField(activity).apply {
            hint = activity.getString(R.string.refresh_cookie)
            setText(task.cookie.orEmpty())
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            listOf(
                DestinationRows.fieldLabel(activity, R.string.field_address), url,
                DestinationRows.fieldLabel(activity, R.string.refresh_cookie), cookie,
            ).forEach { addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
        }
        BottomSheet(activity, activity.getString(R.string.refresh_enter_address))
            .add(content)
            .buttons(R.string.refresh_apply) {
                val address = url.text.toString().trim()
                if (!URLUtil.isNetworkUrl(address)) {
                    url.error = activity.getString(R.string.new_download_invalid)
                    return@buttons false
                }
                pending = null
                Downloads.instance.manager.updateDownloadLink(id, address, task.headers, cookie.text.toString().trim().ifEmpty { null })
                Toast.makeText(activity, R.string.refresh_done, Toast.LENGTH_SHORT).show()
                true
            }
            .show()
    }

    /** The bar over the bottom tabs: waiting for the page, or done with Resume. */
    private fun showBar(activity: MainActivity, waiting: Boolean, id: Long = 0) {
        val bar = activity.findViewById<View>(R.id.refresh_bar)
        val title = bar.findViewById<TextView>(R.id.refresh_title)
        val hint = bar.findViewById<TextView>(R.id.refresh_hint)
        val action = bar.findViewById<TextView>(R.id.refresh_action)
        bar.findViewById<View>(R.id.refresh_close).setOnClickListener {
            pending = null
            bar.visibility = View.GONE
        }
        val name = Downloads.instance.store.getById(pending ?: id)?.fileName.orEmpty()
        if (waiting) {
            title.text = activity.getString(R.string.refresh_waiting, name)
            hint.setText(R.string.refresh_waiting_hint)
            action.visibility = View.GONE
        } else {
            title.setText(R.string.refresh_done)
            hint.text = name
            val stopped = Downloads.instance.store.getById(id)?.status?.let { it == RecordStatus.PAUSED || it == RecordStatus.ERROR } == true
            action.visibility = if (stopped) View.VISIBLE else View.GONE
            action.setOnClickListener {
                bar.visibility = View.GONE
                MobileData.resume(activity, listOf(id)) { Downloads.instance.manager.resumeDownload(it) }
                activity.showDownload(id)
            }
        }
        bar.visibility = View.VISIBLE
    }
}
