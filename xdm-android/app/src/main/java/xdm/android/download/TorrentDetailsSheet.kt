// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import xdm.android.BottomSheet
import xdm.android.R
import xdm.core.downloaders.TorrentPhase
import xdm.core.util.FormatHelper
import xdm.manager.RecordStatus
import xdm.manager.torrent.FilePriority
import xdm.manager.torrent.PeerText
import xdm.manager.torrent.TorrentDetails
import xdm.manager.torrent.TorrentFiles
import xdm.manager.torrent.TorrentInfo
import xdm.manager.torrent.TorrentPeer
import xdm.manager.torrent.TorrentSelection
import xdm.manager.torrent.TorrentTracker
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Torrent details, the desktop's torrent window (`TorrentWindow`) as a sheet: General, Files, Peers and Trackers.
 * Live figures exist only while the torrent is in the session; until then General and Files come from its saved
 * metadata. Read about once a second on a thread of its own (engine calls stay off the main thread) while the
 * sheet is open.
 */
class TorrentDetailsSheet private constructor(private val activity: Activity, private val id: Long) {
    private val downloads = Downloads.instance
    private val manager = downloads.manager
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "torrent-details").apply { isDaemon = true } }
    private val busy = AtomicBoolean(false)
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private val task = downloads.taskInfoDB.getTorrentTask(id)
    private var details: TorrentDetails? = null
    private var saved: TorrentInfo? = null
    private var filesPresent = true
    private var polls = 0

    private val sheet = BottomSheet(activity, downloads.store.getById(id)?.fileName ?: task?.name).minHeight(0.8f)

    // region tabs

    private val tabs = listOf(R.string.tw_general, R.string.tw_files, R.string.tw_peers, R.string.tw_trackers)
    private var tab = 0
    private val tabViews = tabs.mapIndexed { i, label ->
        TextView(activity).apply {
            setText(label)
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(4), dp(10), dp(4), dp(10))
            setOnClickListener { select(i) }
        }
    }
    private val tabStrip = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        tabViews.forEach { addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
    }

    private val general = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    /** The pieces, as at the top of the desktop's torrent window. */
    private val pieceBar = PieceBarView(activity)
    private val filesPane = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val peersPane = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val trackersPane = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val panes = listOf(general, filesPane, peersPane, trackersPane)

    // endregion

    // region files

    private var selection: TorrentSelection? = null
    private var files: TorrentFiles? = null
    private val tree = TorrentTree(
        activity,
        visible = { selection?.visibleRows ?: emptyList() },
        isExpanded = { selection?.isExpanded(it) == true },
        onFold = { selection?.toggle(it) },
        trailing = { row -> fileText(row) },
        onRowTap = { row -> if (row.isFolder) { selection?.toggle(row); refreshTree() } else pickPriority(row) },
    )
    private val filesNote = note()

    // endregion

    private var peers: List<TorrentPeer> = emptyList()
    private var trackers: List<TorrentTracker> = emptyList()
    private val peersList = list({ peers.size }) { i, view -> bindPeer(peers[i], view) }
    private val peersNote = note()
    private val trackersList = list({ trackers.size }) { i, view -> bindTracker(trackers[i], view) }
    private val trackersNote = note()

    private val poll = object : Runnable {
        override fun run() {
            refresh()
            main.postDelayed(this, 1000)
        }
    }

    private fun open() {
        filesPane.addView(filesNote)
        filesPane.addView(tree.view, ViewGroup.LayoutParams.MATCH_PARENT, dp(44))
        peersPane.addView(peersNote)
        peersPane.addView(peersList, ViewGroup.LayoutParams.MATCH_PARENT, listHeight())
        trackersPane.addView(trackersNote)
        trackersPane.addView(trackersList, ViewGroup.LayoutParams.MATCH_PARENT, listHeight())
        trackersPane.addView(TextView(activity).apply {
            setText(R.string.tw_add_trackers)
            setTextColor(activity.getColor(R.color.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(10), 0, dp(4))
            setOnClickListener { addTrackers() }
        })
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(tabStrip)
            panes.forEach { addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
        }
        sheet.add(content)
        sheet.button(R.string.action_close) { true }
        sheet.setOnDismissListener {
            main.removeCallbacksAndMessages(null)
            worker.shutdownNow()
        }
        select(0)
        sheet.show()
        main.post(poll)
    }

    private fun select(i: Int) {
        tab = i
        tabViews.forEachIndexed { j, v ->
            v.setTextColor(activity.getColor(if (j == i) R.color.accent else R.color.text_secondary))
            v.paint.isFakeBoldText = j == i
            v.invalidate()
        }
        panes.forEachIndexed { j, p -> p.visibility = if (j == i) View.VISIBLE else View.GONE }
        show()
    }

    /** Reads live details (and, until it has them, the saved metadata) off the main thread. */
    private fun refresh() {
        if (!busy.compareAndSet(false, true)) return
        runCatching {
            worker.execute {
                val d = runCatching { manager.torrentDetails(id) }.getOrNull()
                if (polls++ % 5 == 0) filesPresent = runCatching { manager.torrentFilesPresent(id) }.getOrDefault(true)
                val s = saved ?: runCatching { manager.torrentFiles(id) }.getOrNull()
                main.post {
                    busy.set(false)
                    details = d
                    saved = s
                    show()
                }
            }
        }.onFailure { busy.set(false) }
    }

    private fun show() {
        val info = details?.info ?: saved
        if (info != null && (files == null || files!!.info.files.size != info.files.size)) {
            selection = TorrentSelection(info)
            files = TorrentFiles(info, task?.filePriorities ?: ByteArray(0))
        }
        when (tab) {
            0 -> showGeneral(info)
            1 -> showFiles()
            2 -> showPeers()
            3 -> showTrackers()
        }
    }

    // region General

    private fun showGeneral(info: TorrentInfo?) {
        general.removeAllViews()
        val rec = downloads.store.getById(id)
        val st = details?.status
        val finished = rec?.status == RecordStatus.FINISHED
        pieceBar.pieces = details?.pieces
        pieceBar.complete = finished && filesPresent
        general.addView(pieceBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10)).apply {
            topMargin = dp(10)
            bottomMargin = dp(6)
        })
        // A finished torrent that doesn't seed has nothing live to show: no note for that.
        if (st == null && !finished) general.addView(note().apply { setText(R.string.tw_not_running) })
        if (rec?.status == RecordStatus.FINISHED && !filesPresent) {
            general.addView(note().apply {
                setText(R.string.tw_files_missing)
                setTextColor(activity.getColor(R.color.danger))
            })
        }
        row(R.string.tw_status, statusText())
        if (st != null) {
            val pct = if (st.totalWanted > 0) (st.totalWantedDone * 100 / st.totalWanted).toInt() else 0
            row(R.string.tw_downloaded, "${size(st.totalWantedDone)} / ${size(st.totalWanted)} ($pct%)")
            row(R.string.tw_uploaded, size(st.allTimeUpload) + " · " +
                activity.getString(R.string.tw_ratio_value, String.format(Locale.ROOT, "%.2f", st.ratio)))
            row(R.string.progress_speed, "↓" + speed(st.downloadRate.toLong()) + "   ↑" + speed(st.uploadRate.toLong()))
            row(R.string.tw_peers_row, activity.getString(R.string.tw_connected, st.peers, st.seeds) +
                if (st.complete >= 0 || st.incomplete >= 0) "\n" + activity.getString(R.string.tw_swarm,
                    st.complete.coerceAtLeast(0), st.incomplete.coerceAtLeast(0)) else "")
            if (st.availabilityMilli >= 0) row(R.string.tw_availability, String.format(Locale.ROOT, "%.2f", st.availabilityMilli / 1000.0))
            if (st.numPieces > 0) {
                row(R.string.tw_pieces, "${st.piecesDone} / ${st.numPieces}" +
                    (info?.pieceLength?.let { " × " + size(it.toLong()) } ?: ""))
            }
        } else if (rec != null) {
            if (finished) row(R.string.field_size, size(rec.size))
            else row(R.string.tw_downloaded, size(rec.downloaded) + if (rec.size > 0) " / " + size(rec.size) else "")
        }
        val key = info?.key ?: task?.key
        if (key != null) row(R.string.tw_hash, key)
        task?.folder?.let { row(R.string.tw_save_path, it) }
        rec?.let { row(R.string.tw_added, date(it.date)) }
        if (st != null && st.completedTime > 0) row(R.string.tw_completed, date(st.completedTime * 1000))
        info?.comment?.takeIf { it.isNotBlank() }?.let { row(R.string.tw_comment, it) }
        info?.creator?.takeIf { it.isNotBlank() }?.let { row(R.string.tw_created_by, it) }
    }

    private fun statusText(): String {
        val rec = downloads.store.getById(id) ?: return ""
        val t = rec.torrent
        if (rec.status == RecordStatus.FINISHED) {
            return activity.getString(if (rec.seeding) R.string.status_torrent_seeding else R.string.status_finished)
        }
        if (rec.status == RecordStatus.DOWNLOADING && t != null) {
            return when (t.phase) {
                TorrentPhase.Metadata -> activity.getString(R.string.status_torrent_metadata)
                TorrentPhase.Checking -> activity.getString(R.string.status_torrent_checking, t.checkPermille / 10)
                else -> activity.getString(R.string.progress_downloading, rec.progress)
            }
        }
        return activity.getString(when (rec.status) {
            RecordStatus.READY -> R.string.status_queued
            RecordStatus.PAUSED -> R.string.status_paused
            RecordStatus.ERROR -> R.string.status_failed
            else -> R.string.status_downloading
        })
    }

    private fun row(label: Int, value: String) {
        general.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(6))
            addView(TextView(activity).apply {
                setText(label)
                setTextColor(activity.getColor(R.color.text_secondary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            }, LinearLayout.LayoutParams(dp(110), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(TextView(activity).apply {
                text = value
                setTextColor(activity.getColor(R.color.text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextIsSelectable(true)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })
    }

    // endregion

    // region Files

    private fun showFiles() {
        val f = files
        if (f == null) {
            filesNote.setText(R.string.status_torrent_metadata)
            filesNote.visibility = View.VISIBLE
            tree.view.visibility = View.GONE
            return
        }
        filesNote.visibility = View.GONE
        tree.view.visibility = View.VISIBLE
        val live = details?.info
        val rec = downloads.store.getById(id)
        if (live != null) f.updateProgress(live)
        else if (rec?.status == RecordStatus.FINISHED && filesPresent) f.markComplete()
        else f.updateProgress(null)
        refreshTree()
    }

    private fun refreshTree(): Unit = tree.refresh()

    private fun fileText(row: TorrentSelection.Row): String {
        val f = files ?: return size(row.size)
        val progress = f.progress(row)?.let { "$it% · " } ?: ""
        return size(row.size) + " · " + progress + priorityName(f.priority(row))
    }

    private fun priorityName(p: Byte?): String = activity.getString(when (p) {
        null -> R.string.tw_prio_mixed
        FilePriority.SKIP -> R.string.tw_prio_skip
        FilePriority.LOW -> R.string.tw_prio_low
        FilePriority.HIGH -> R.string.tw_prio_high
        else -> R.string.tw_prio_normal
    })

    /** Skip, Low, Normal or High for a file: saved, and applied at once to a running torrent. */
    private fun pickPriority(row: TorrentSelection.Row) {
        val f = files ?: return
        val levels = TorrentFiles.LEVELS
        val current = levels.indexOf(f.priority(row))
        BottomSheet(activity, row.name).choices(levels.map { priorityName(it) }, current) { i ->
            f.setPriority(row, levels[i])
            val priorities = f.priorities()
            refreshTree()
            worker.execute { runCatching { manager.setTorrentFilePriorities(id, priorities) } }
        }.show()
    }

    // endregion

    // region Peers and Trackers

    private fun showPeers() {
        peers = details?.peers.orEmpty().sortedByDescending { it.downloadRate + it.uploadRate }
        peersNote.setText(if (details == null) R.string.tw_not_running else R.string.tw_no_peers)
        peersNote.visibility = if (peers.isEmpty()) View.VISIBLE else View.GONE
        (peersList.adapter as BaseAdapter).notifyDataSetChanged()
    }

    private fun bindPeer(p: TorrentPeer, view: TwoLine) {
        view.first.text = "${p.ip}:${p.port}  ${p.client}"
        val parts = mutableListOf("↓" + speed(p.downloadRate.toLong()) + " ↑" + speed(p.uploadRate.toLong()), "${p.progressPpm / 10000}%")
        PeerText.flags(p).takeIf { it.isNotEmpty() }?.let { parts += it }
        PeerText.sources(p).takeIf { it.isNotEmpty() }?.let { parts += it }
        view.second.text = parts.joinToString(" · ")
    }

    private fun showTrackers() {
        trackers = details?.trackers.orEmpty()
        trackersNote.setText(if (details == null) R.string.tw_not_running else R.string.tw_no_trackers)
        trackersNote.visibility = if (trackers.isEmpty()) View.VISIBLE else View.GONE
        (trackersList.adapter as BaseAdapter).notifyDataSetChanged()
    }

    private fun bindTracker(t: TorrentTracker, view: TwoLine) {
        view.first.text = t.url
        val status = activity.getString(when (t.status) {
            TorrentTracker.WORKING -> R.string.tw_trk_working
            TorrentTracker.UPDATING -> R.string.tw_trk_updating
            TorrentTracker.ERROR -> R.string.tw_trk_error
            else -> R.string.tw_trk_not_contacted
        })
        val parts = mutableListOf(status)
        if (t.seeds >= 0 || t.peers >= 0) parts += activity.getString(R.string.tw_swarm, t.seeds.coerceAtLeast(0), t.peers.coerceAtLeast(0))
        t.message.takeIf { it.isNotBlank() }?.let { parts += it }
        view.second.text = parts.joinToString(" · ")
    }

    private fun addTrackers() {
        val field = BottomSheet.textField(activity).apply {
            hint = activity.getString(R.string.tw_add_trackers_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_VARIATION_URI
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
        }
        BottomSheet(activity, activity.getString(R.string.tw_add_trackers)).add(field).buttons(R.string.action_add) {
            val text = field.text.toString()
            if (text.isBlank()) return@buttons true
            worker.execute {
                val ok = runCatching { manager.addTorrentTrackers(id, text) }.getOrDefault(false)
                if (!ok) main.post { Toast.makeText(activity, R.string.tw_add_trackers_failed, Toast.LENGTH_LONG).show() }
            }
            true
        }.show()
    }

    private class TwoLine(val view: LinearLayout, val first: TextView, val second: TextView)

    private fun list(count: () -> Int, bind: (Int, TwoLine) -> Unit): ListView = ListView(activity).apply {
        divider = null
        adapter = object : BaseAdapter() {
            override fun getCount() = count()
            override fun getItem(position: Int): Any = position
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val holder = convertView?.tag as? TwoLine ?: run {
                    val first = TextView(activity).apply {
                        setTextColor(activity.getColor(R.color.text_primary))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        isSingleLine = true
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                    val second = TextView(activity).apply {
                        setTextColor(activity.getColor(R.color.text_secondary))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        maxLines = 2
                    }
                    val box = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, dp(6), 0, dp(6))
                        addView(first)
                        addView(second)
                    }
                    TwoLine(box, first, second).also { box.tag = it }
                }
                bind(position, holder)
                return holder.view
            }
        }
        // Inside the sheet's own scroll view: a drag that starts on the list scrolls the list.
        setOnTouchListener { v, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) v.parent.requestDisallowInterceptTouchEvent(true)
            false
        }
    }

    // endregion

    private fun listHeight() = (activity.resources.displayMetrics.heightPixels * 0.45f).toInt()

    private fun note() = TextView(activity).apply {
        setTextColor(activity.getColor(R.color.text_secondary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setPadding(0, dp(8), 0, dp(8))
    }

    private fun size(bytes: Long) = FormatHelper.formatSize(bytes.coerceAtLeast(0).toDouble())

    private fun speed(bytesPerSecond: Long) = size(bytesPerSecond) + "/s"

    private fun date(millis: Long) = DateUtils.formatDateTime(activity, millis,
        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR)

    companion object {
        fun show(activity: Activity, id: Long) = TorrentDetailsSheet(activity, id).open()
    }
}
