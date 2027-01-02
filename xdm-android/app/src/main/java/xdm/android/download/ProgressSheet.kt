// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.app.Activity
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import xdm.android.BottomSheet
import xdm.android.MainActivity
import xdm.android.R
import xdm.core.downloaders.DownloadError
import xdm.core.downloaders.DownloadType
import xdm.core.downloaders.TorrentPhase
import xdm.core.util.FormatHelper
import xdm.manager.DbRecord
import xdm.manager.RecordStatus

/**
 * One download's progress, like the desktop's progress window: name, status, segments, downloaded,
 * speed and time left, with Pause/Resume, Hide, and Show in Downloads. Opens right after Download, and
 * from a tap on an unfinished download. When the download ends it shows only the size, with Open folder,
 * Open file and a close button at the top, or says why it failed.
 */
class ProgressSheet private constructor(private val activity: Activity, private val id: Long) : AndroidUiSink.Listener {
    private val downloads = Downloads.instance
    private val density = activity.resources.displayMetrics.density
    private val name = text(16f, R.color.text_primary).apply {
        paint.isFakeBoldText = true
        maxLines = 2
    }
    private val status = text(13f, R.color.text_secondary).apply { setPadding(0, dp(10), 0, dp(14)) }
    private val close = ImageButton(activity, null, 0, R.style.Xdm_ToolbarButton).apply {
        setImageResource(R.drawable.ic_close)
        imageTintList = activity.getColorStateList(R.color.text_secondary)
        contentDescription = activity.getString(R.string.action_close)
        setOnClickListener { sheet.dismiss() }
    }
    private val bar = SegmentBar(activity)
    private val downloadedLabel = text(14f, R.color.text_secondary)
    private val downloaded = value()
    private val downloadedRow = stat(downloadedLabel, downloaded)
    private val speed = value()
    private val timeLeft = value()
    private val speedRow = stat(R.string.progress_speed, speed)
    private val timeLeftRow = stat(R.string.progress_time_left, timeLeft)
    private val error = text(14f, R.color.danger).apply { setPadding(0, dp(10), 0, 0) }

    /** Under a torrent: its files, peers and trackers. */
    private val torrentLink = text(14f, R.color.accent).apply {
        setText(R.string.torrent_details)
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        setPadding(0, dp(10), 0, dp(4))
        setOnClickListener { TorrentDetailsSheet.show(activity, this@ProgressSheet.id) }
    }

    /** Under a failed or paused HTTP download: its address may have expired. */
    private val refresh = text(14f, R.color.accent).apply {
        setText(R.string.refresh_link)
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        setPadding(0, dp(10), 0, dp(4))
        setOnClickListener {
            val main = activity as? MainActivity ?: return@setOnClickListener
            sheet.dismiss()
            RefreshLink.start(main, this@ProgressSheet.id)
        }
    }
    private val sheet = BottomSheet(activity, null)
    /** Open folder, once finished; on the right with Open file. */
    private val show: Button

    /** Show in Downloads, until finished: an icon at the left. */
    private val showInList: ImageButton
    private val hide: Button
    private val action: Button

    init {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(18), 0, dp(4))
            // The close button sits at the top right, beside the name; the name's first line lines up with it.
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { topMargin = dp(2) })
                val size = activity.resources.getDimensionPixelSize(R.dimen.toolbar_button)
                addView(close, LinearLayout.LayoutParams(size, size).apply {
                    topMargin = -dp(12)
                    marginEnd = -dp(12)
                })
            })
            addView(status)
            addView(bar, ViewGroup.LayoutParams.MATCH_PARENT, dp(8))
            addView(downloadedRow)
            addView(speedRow)
            addView(timeLeftRow)
            addView(error)
            addView(refresh, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(torrentLink, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        sheet.add(content)
        show = sheet.neutralView(R.string.action_open_folder) {
            val rec = downloads.store.getById(id)
            if (rec?.status == RecordStatus.FINISHED) {
                // No app shows folders: the file in XDM's Files tab instead.
                FileActions.openFolder(activity, rec) { (activity as? MainActivity)?.showDownload(id) }
            } else {
                (activity as? MainActivity)?.showDownload(id)
            }
            true
        }
        showInList = sheet.leadingIconView(R.drawable.ic_open_in_new, activity.getString(R.string.action_show_in_downloads)) {
            (activity as? MainActivity)?.showDownload(id)
            true
        }
        hide = sheet.buttonView(R.string.action_hide) { true }
        action = sheet.buttonView(R.string.action_pause) { onAction() }
        sheet.setOnDismissListener {
            downloads.host.ui.removeListener(this)
            if (open[id] === this) open.remove(id)
        }
        downloads.host.ui.addListener(this)
        bind()
    }

    override fun onUpdated(id: Long) {
        if (id == this.id) bind()
    }

    /** Deleted from the list: nothing left to show. */
    override fun onListChanged() {
        if (downloads.store.getById(id) == null) sheet.dismiss() else bind()
    }

    /** Pause what runs or waits, resume what stopped, open what finished; true closes the sheet. */
    private fun onAction(): Boolean {
        val rec = downloads.store.getById(id) ?: return true
        when (rec.status) {
            RecordStatus.DOWNLOADING, RecordStatus.READY, RecordStatus.ASSEMBLING -> downloads.manager.stopDownload(id)
            RecordStatus.PAUSED, RecordStatus.ERROR -> {
                val folder = downloads.targetFolderOf(id)
                when {
                    folder != null && downloads.storage.needsGrant(folder) -> (activity as? MainActivity)?.grantFolderFor(id)
                    // Failed on a certificate: the user trusts it for its host (Settings lists it), then the retry checks again.
                    certFailed(rec) -> MobileData.resume(activity, listOf(id)) { downloads.manager.resumeTrustingRefused(it) }
                    else -> MobileData.resume(activity, listOf(id)) { downloads.manager.resumeDownload(it) }
                }
            }
            RecordStatus.FINISHED -> {
                FileActions.open(activity, rec)
                return true
            }
            else -> {}
        }
        return false
    }

    private fun bind() {
        val rec = downloads.store.getById(id) ?: return
        name.text = rec.fileName
        val running = rec.status == RecordStatus.DOWNLOADING
        val total = rec.size.takeIf { it > 0 }
        status.text = when (rec.status) {
            RecordStatus.DOWNLOADING -> when {
                rec.allocating >= 0 -> activity.getString(R.string.status_allocating, rec.allocating)
                total == null && rec.downloaded <= 0 -> activity.getString(R.string.progress_starting)
                else -> activity.getString(R.string.progress_downloading, rec.progress)
            }
            RecordStatus.READY -> activity.getString(R.string.status_queued)
            RecordStatus.PAUSED -> activity.getString(R.string.status_paused)
            RecordStatus.ERROR -> activity.getString(R.string.status_failed)
            RecordStatus.ASSEMBLING -> activity.getString(R.string.status_assembling, rec.progress)
            RecordStatus.MOVING -> activity.getString(R.string.status_moving, rec.progress)
            RecordStatus.FINISHED -> activity.getString(R.string.progress_complete)
        }
        val torrent = rec.downloadType == DownloadType.Torrent
        torrentLink.visibility = if (torrent) View.VISIBLE else View.GONE
        // A torrent first fetches its file list, or checks what is on disk.
        if (torrent && running) rec.torrent?.let { t ->
            when (t.phase) {
                TorrentPhase.Metadata -> status.text = activity.getString(R.string.status_torrent_metadata)
                TorrentPhase.Checking -> status.text = activity.getString(R.string.status_torrent_checking, t.checkPermille / 10)
                else -> status.text = status.text.toString() + " · " + activity.getString(R.string.status_torrent_peers, t.peers)
            }
        }
        val finished = rec.status == RecordStatus.FINISHED
        bar.visibility = if (finished) View.GONE else View.VISIBLE
        speedRow.visibility = bar.visibility
        timeLeftRow.visibility = bar.visibility
        close.visibility = if (finished) View.VISIBLE else View.GONE
        downloadedLabel.setText(if (finished) R.string.field_size else R.string.progress_downloaded)
        // Finished: "Size 12 MB" reads as one line, not a label and a value at the far edge.
        // Set the params again: a start margin changed in place isn't resolved until then.
        downloadedLabel.layoutParams = (downloadedLabel.layoutParams as LinearLayout.LayoutParams).apply {
            width = if (finished) ViewGroup.LayoutParams.WRAP_CONTENT else 0
            weight = if (finished) 0f else 1f
        }
        downloaded.layoutParams = (downloaded.layoutParams as LinearLayout.LayoutParams).apply { marginStart = if (finished) dp(6) else 0 }
        bar.set(
            downloads.host.ui.segments(id), rec.progress,
            indeterminate = running && total == null && rec.downloaded <= 0,
            active = running || rec.status == RecordStatus.ASSEMBLING,
        )
        val done = FormatHelper.formatSize(rec.downloaded.toDouble())
        downloaded.text = when {
            finished -> total?.let { FormatHelper.formatSize(it.toDouble()) } ?: done
            total != null -> "$done / ${FormatHelper.formatSize(total.toDouble())}"
            else -> done
        }
        speed.text = if (running && rec.speed > 0) {
            activity.getString(R.string.progress_speed_value, FormatHelper.formatSize(rec.speed.toDouble()))
        } else "---"
        timeLeft.text = if (running && rec.eta > 0) FormatHelper.toLongEta(rec.eta) else "---"

        if (rec.status == RecordStatus.ERROR) {
            val folder = downloads.targetFolderOf(id)
            error.text = Notifications.errorText(
                activity, downloads.host.ui.error(id),
                folder != null && downloads.storage.needsGrant(folder), folder != null && downloads.storage.needsPermission(folder),
            )
            error.visibility = View.VISIBLE
        } else {
            error.visibility = View.GONE
        }

        refresh.visibility = if (activity is MainActivity && RefreshLink.supports(id)) View.VISIBLE else View.GONE

        show.visibility = if (finished) View.VISIBLE else View.GONE
        showInList.visibility = if (finished) View.GONE else View.VISIBLE
        // Finished: the close button at the top takes Hide's place, and Open folder joins Open file on the right.
        hide.visibility = if (finished) View.GONE else View.VISIBLE
        sheet.setNeutralApart(!finished)
        val label = when (rec.status) {
            RecordStatus.DOWNLOADING, RecordStatus.READY, RecordStatus.ASSEMBLING -> R.string.action_pause
            RecordStatus.PAUSED -> R.string.action_resume
            RecordStatus.ERROR -> if (certFailed(rec)) R.string.action_retry_trust_cert else R.string.action_retry
            RecordStatus.FINISHED -> R.string.action_open_file
            else -> 0
        }
        // A move can't be paused from here.
        action.visibility = if (label == 0) View.GONE else View.VISIBLE
        if (label != 0) action.setText(label)
    }

    /** Stopped by a certificate error, with a refused certificate the user can choose to trust. */
    private fun certFailed(rec: DbRecord) =
        rec.status == RecordStatus.ERROR && downloads.host.ui.error(id) == DownloadError.TlsError && downloads.manager.hasRefusedCerts(id)

    private fun stat(label: Int, value: TextView) = stat(text(14f, R.color.text_secondary).apply { setText(label) }, value)

    /** A label on the left and its value against the right edge. */
    private fun stat(label: TextView, value: TextView) = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(10), 0, 0)
        addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(value, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun value() = text(14f, R.color.text_primary).apply { gravity = Gravity.END }

    private fun text(sp: Float, color: Int) = TextView(activity).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(activity.getColor(color))
    }

    private fun dp(v: Int) = (v * density).toInt()

    companion object {
        /** At most one sheet per download: showing it again while it is open does nothing. */
        private val open = HashMap<Long, ProgressSheet>()

        /** Main thread. */
        fun show(activity: Activity, id: Long) {
            // One left from an activity that is gone doesn't count.
            if (open[id]?.activity === activity) return
            open[id] = ProgressSheet(activity, id).also { it.sheet.show() }
        }
    }
}
