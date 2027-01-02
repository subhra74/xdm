// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import xdm.android.BottomSheet
import xdm.android.MainActivity
import xdm.android.R
import xdm.core.downloaders.TorrentDownloadTaskInfo
import xdm.core.network.http.HeaderMap
import xdm.core.util.CoreUtils
import xdm.core.util.FormatHelper
import xdm.core.util.Logger
import xdm.manager.RecordStatus
import xdm.manager.torrent.DuplicateAction
import xdm.manager.torrent.MetadataFetch
import xdm.manager.torrent.TorrentSelection
import xdm.manager.torrent.TorrentSource
import java.io.File
import kotlin.concurrent.thread

/**
 * Add torrent, as on the desktop (`AddTorrentDialog`): a magnet link (or a bare info-hash), a link to a .torrent
 * file, or a .torrent file's bytes, then its name, category and folder, its files to tick, Download in order, and
 * Cancel, Later and Download.
 *
 * A .torrent is parsed at once. For a magnet the file list is fetched from peers (the session starts then, so the
 * DHT bootstrap begins as the sheet opens); Download before it arrives adds the magnet with every file. Closing the
 * sheet cancels the fetch. A torrent already in the list offers Show, Resume or Download again instead.
 */
object TorrentDownloadDialog {
    /**
     * [source]: what the field starts with (a magnet link, a hash, or an http(s) link to a .torrent, fetched with
     * [headers] and [cookie]). [torrent]: a .torrent file's bytes instead, named [fileName]. [onClose] then closes
     * the activity that shows it (opened over another app).
     */
    fun show(
        activity: Activity, source: String? = null, torrent: ByteArray? = null, fileName: String? = null,
        headers: HeaderMap? = null, cookie: String? = null, onClose: (() -> Unit)? = null,
    ) {
        Sheet(activity, source, torrent, fileName, headers, cookie, onClose).open()
    }

    /**
     * Whether [text] is a complete magnet link (its info-hash whole) or a bare info-hash: something this sheet takes.
     * `magnet:?` alone is not, so a link being typed is not taken half-way.
     */
    fun isMagnet(text: String): Boolean {
        val m = TorrentSource.of(text) { false } as? TorrentSource.Magnet ?: return false
        return FULL_HASH.containsMatchIn(m.uri)
    }

    private val FULL_HASH = Regex("""xt=urn:bt(ih:([0-9a-fA-F]{40}|[A-Za-z2-7]{32})|mh:[0-9a-fA-F]{68})(&|$)""")

    private class Sheet(
        private val activity: Activity,
        private val initial: String?,
        private val givenTorrent: ByteArray?,
        private val fileName: String?,
        private val headers: HeaderMap?,
        private val cookie: String?,
        private val onClose: (() -> Unit)?,
    ) {
        private val downloads = Downloads.instance
        private val torrents = downloads.manager.torrents
        private val main = Handler(Looper.getMainLooper())
        private val density = activity.resources.displayMetrics.density
        private fun dp(v: Int) = (v * density).toInt()

        private val sourceField = BottomSheet.textField(activity).apply {
            hint = activity.getString(R.string.torrent_source)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setText(if (givenTorrent != null) fileName.orEmpty() else initial.orEmpty())
            // A .torrent file is what it is: nothing to type.
            isEnabled = givenTorrent == null
        }
        private val nameValue = text(16f, R.color.text_primary).apply { setPadding(0, dp(4), 0, dp(4)) }
        private val state = text(13f, R.color.text_secondary).apply { setPadding(0, dp(6), 0, dp(6)) }
        private val rows = DestinationRows(activity, fileName ?: "", null, null, autoCategory = true, withSegments = false)
        private val count = text(13f, R.color.text_secondary)
        private val allLink = link(R.string.torrent_select_all) { selectAll(true) }
        private val noneLink = link(R.string.torrent_select_none) { selectAll(false) }
        private val sequential = CheckBox(activity).apply {
            setText(R.string.torrent_sequential)
            setTextColor(activity.getColor(R.color.text_primary))
        }

        private var selection: TorrentSelection? = null
        private val tree = TorrentTree(
            activity,
            visible = { selection?.visibleRows ?: emptyList() },
            isExpanded = { selection?.isExpanded(it) == true },
            onFold = { selection?.toggle(it) },
            checks = TorrentTree.Checks(
                state = { r -> selection?.let { s -> if (s.isPartial(r)) null else s.isSelected(r) } ?: false },
                set = { r, on -> selection?.set(r, on); updateCount() },
            ),
        )
        private val filesBlock = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(tree.view, ViewGroup.LayoutParams.MATCH_PARENT, dp(44))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(6), 0, dp(6))
                addView(count, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(allLink)
                addView(noneLink)
            })
        }

        private val sheet = BottomSheet(activity, activity.getString(R.string.torrent_add_title))
        private lateinit var later: Button
        private lateinit var download: Button

        /** What the field resolved to, and what is known about it. */
        private var source: TorrentSource? = null
        private var key: String? = null
        private var torrentBytes: ByteArray? = null
        private var fetch: MetadataFetch? = null
        /** Bumped on every new source, so a late answer for an old one is dropped. */
        private var generation = 0
        private var duplicateId: Long? = null
        private var duplicateAction: DuplicateAction? = null
        private var busy = false

        private val sourceTimer = Runnable { sourceChanged() }
        private val fetchingTimer = object : Runnable {
            override fun run() {
                if (fetch == null || !sheet.isShowing) return
                showFetching()
                main.postDelayed(this, 1000)
            }
        }

        fun open() {
            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                listOf(
                    DestinationRows.fieldLabel(activity, R.string.torrent_field_source), sourceField,
                    DestinationRows.fieldLabel(activity, R.string.torrent_field_name), nameValue, state,
                    rows.view, filesBlock, sequential,
                ).forEach { addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
            }
            sheet.add(content)
            sheet.button(android.R.string.cancel) { true }
            later = sheet.buttonView(R.string.action_later) { add(now = false) }
            download = sheet.buttonView(R.string.action_download) { add(now = true) }
            sheet.setOnDismissListener {
                generation++
                fetch?.cancel()
                fetch = null
                main.removeCallbacksAndMessages(null)
                onClose?.invoke()
            }
            sourceField.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (givenTorrent != null) return
                    main.removeCallbacks(sourceTimer)
                    main.postDelayed(sourceTimer, 400)
                }
            })
            nameValue.text = " "
            if (givenTorrent != null) {
                sourceField.isFocusable = false
                sourceField.isFocusableInTouchMode = false
            }
            // Opened with something to add: no keyboard until the user taps the field (Android 7 focuses the first one).
            if (givenTorrent != null || !initial.isNullOrEmpty()) {
                sheet.window?.setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                        android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                )
            }
            sheet.show()
            // The library loads and the session warms up off the main thread (DHT bootstrap while the user looks).
            thread(name = "torrent-open") {
                val available = torrents.available
                if (available) runCatching { torrents.warmUp() }
                main.post {
                    if (!sheet.isShowing) return@post
                    if (!available) {
                        Toast.makeText(activity, R.string.torrent_unavailable, Toast.LENGTH_LONG).show()
                        sheet.dismiss()
                        return@post
                    }
                    if (givenTorrent != null) showTorrentAsync(givenTorrent) else sourceChanged()
                }
            }
            if (givenTorrent == null && initial.isNullOrEmpty()) sourceField.requestFocus()
            updateButtons()
        }

        /** Re-reads the field: fetches a .torrent link, or starts fetching a magnet's file list. */
        private fun sourceChanged() {
            val s = TorrentSource.of(sourceField.text.toString()) { false }
            if (s == source && s != null) return
            generation++
            fetch?.cancel()
            fetch = null
            source = s
            key = null
            torrentBytes = null
            duplicateId = null
            duplicateAction = null
            showSelection(null)
            when (s) {
                null -> {
                    nameValue.text = " "
                    showState(if (sourceField.text.isBlank()) "" else activity.getString(R.string.torrent_not_recognised))
                }
                is TorrentSource.Link -> startLinkFetch(s)
                is TorrentSource.Magnet -> startFetch(s)
                is TorrentSource.TorrentFile -> {}
            }
            updateButtons()
        }

        private fun showTorrentAsync(bytes: ByteArray) {
            val gen = generation
            thread(name = "torrent-parse") {
                val info = torrents.parse(bytes)
                main.post {
                    if (gen != generation || !sheet.isShowing) return@post
                    if (info == null) return@post showState(activity.getString(R.string.torrent_not_a_torrent))
                    torrentBytes = bytes
                    key = info.key
                    nameValue.text = info.name
                    rows.fileNameChanged(info.name)
                    showSelection(TorrentSelection(info))
                    showState("")
                    checkDuplicate()
                }
            }
        }

        /** Downloads a .torrent link (the app's proxy settings apply), then shows it like a file. */
        private fun startLinkFetch(s: TorrentSource.Link) {
            val gen = generation
            nameValue.text = " "
            showState(activity.getString(R.string.torrent_link_fetching))
            thread(name = "torrent-link") {
                val bytes = runCatching { downloads.manager.fetchTorrentLink(s.url, headers, cookie) }
                    .onFailure { Logger.error("Torrent", "Fetching ${s.url} failed", it) }.getOrNull()
                main.post {
                    if (gen != generation || !sheet.isShowing) return@post
                    if (bytes == null) showState(activity.getString(R.string.torrent_link_failed)) else showTorrentAsync(bytes)
                    updateButtons()
                }
            }
        }

        private fun startFetch(s: TorrentSource.Magnet) {
            val gen = generation
            nameValue.text = TorrentSource.displayName(s.uri) ?: " "
            thread(name = "torrent-metadata") {
                val k = torrents.magnetKey(s.uri)
                main.post {
                    if (gen != generation || !sheet.isShowing) return@post
                    if (k == null) {
                        nameValue.text = " "
                        return@post showState(activity.getString(R.string.torrent_not_recognised))
                    }
                    key = k
                    if (nameValue.text.isBlank()) nameValue.text = k
                    rows.fileNameChanged(nameValue.text.toString())
                    checkDuplicate { dup ->
                        if (dup) return@checkDuplicate
                        showFetching()
                        // The session may start here (sockets, saved state): off the main thread.
                        thread(name = "torrent-metadata") {
                            val f = runCatching {
                                torrents.fetchMetadata(s.uri, downloads.settings.tempFolder) { bytes ->
                                    main.post { metadataArrived(gen, bytes) }
                                }
                            }.onFailure { Logger.error("Torrent", "Metadata fetch failed to start", it) }.getOrNull()
                            main.post {
                                if (gen == generation && sheet.isShowing) {
                                    fetch = f
                                    main.postDelayed(fetchingTimer, 1000)
                                } else f?.cancel()
                                if (f == null) metadataArrived(gen, null)
                            }
                        }
                    }
                    updateButtons()
                }
            }
        }

        private fun metadataArrived(gen: Int, bytes: ByteArray?) {
            if (gen != generation || !sheet.isShowing) return
            fetch = null
            main.removeCallbacks(fetchingTimer)
            if (bytes == null) {
                // Cancelled or failed: Download still adds the magnet, with every file.
                return showState(activity.getString(R.string.torrent_metadata_failed))
            }
            thread(name = "torrent-parse") {
                val info = torrents.parse(bytes)
                main.post {
                    if (gen != generation || !sheet.isShowing) return@post
                    if (info == null) return@post showState(activity.getString(R.string.torrent_metadata_failed))
                    torrentBytes = bytes
                    nameValue.text = info.name
                    showSelection(TorrentSelection(info))
                    showState("")
                    updateButtons()
                }
            }
        }

        private fun showFetching() = showState(activity.getString(R.string.torrent_getting_metadata, torrents.dhtNodes.toInt()))

        /**
         * When this torrent is already in the list, picks what Download offers instead (Show, Resume, Download
         * again) and says so; [then] hears whether nothing more is to be fetched for it. Android does not seed yet,
         * so a finished torrent with its files is shown rather than seeded.
         */
        private fun checkDuplicate(then: (Boolean) -> Unit = {}) {
            val k = key ?: return then(false)
            val gen = generation
            thread(name = "torrent-duplicate") {
                val id = downloads.manager.findTorrent(k)
                val rec = id?.let { downloads.store.getById(it) }
                val present = rec != null && (rec.status != RecordStatus.FINISHED || downloads.manager.torrentFilesPresent(rec.id))
                main.post {
                    if (gen != generation || !sheet.isShowing) return@post
                    if (id == null || rec == null) {
                        duplicateId = null
                        duplicateAction = null
                        updateButtons()
                        return@post then(false)
                    }
                    val action = DuplicateAction.of(rec.status, rec.seeding, present).let {
                        if (it == DuplicateAction.SEED) DuplicateAction.SHOW else it
                    }
                    duplicateId = id
                    duplicateAction = action
                    showState(activity.getString(when {
                        action == DuplicateAction.RESUME -> R.string.torrent_dup_paused
                        action == DuplicateAction.DOWNLOAD_AGAIN -> R.string.torrent_dup_missing
                        rec.status == RecordStatus.FINISHED -> R.string.torrent_dup_finished
                        else -> R.string.torrent_dup_running
                    }))
                    updateButtons()
                    then(action != DuplicateAction.DOWNLOAD_AGAIN)
                }
            }
        }

        private fun showSelection(sel: TorrentSelection?) {
            selection = sel
            filesBlock.visibility = if (sel == null) View.GONE else View.VISIBLE
            tree.refresh()
            updateCount()
        }

        private fun selectAll(on: Boolean) {
            selection?.setAll(on)
            tree.refresh()
            updateCount()
        }

        private fun updateCount() {
            val sel = selection
            if (sel == null) {
                rows.size = null
                rows.sizeInfo.text = "---"
                return
            }
            val size = FormatHelper.formatSize(sel.selectedSize.toDouble())
            count.text = activity.getString(R.string.torrent_files_count, sel.selectedCount, sel.fileCount, size)
            rows.size = sel.selectedSize
            rows.sizeInfo.text = size
            updateButtons()
        }

        private fun updateButtons() {
            if (!::download.isInitialized) return
            val dup = duplicateAction
            download.setText(when (dup) {
                DuplicateAction.SHOW -> R.string.torrent_show
                DuplicateAction.RESUME -> R.string.torrent_resume
                else -> R.string.action_download
            })
            later.visibility = if (dup == null || dup == DuplicateAction.DOWNLOAD_AGAIN) View.VISIBLE else View.GONE
            val ready = key != null && !busy && (selection == null || selection!!.selectedCount > 0)
            download.isEnabled = ready
            later.isEnabled = ready
        }

        private fun showState(s: String) {
            state.text = s
            state.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
        }

        /** Download (or Later); false keeps the sheet open (it closes itself once the add is done). */
        private fun add(now: Boolean): Boolean {
            val k = key ?: return false
            if (busy) return false
            val existing = duplicateId
            when (duplicateAction) {
                DuplicateAction.SHOW, DuplicateAction.SEED -> {
                    if (existing != null) showExisting(existing)
                    return true
                }
                DuplicateAction.RESUME -> {
                    if (existing != null) MobileData.resume(activity, listOf(existing)) { downloads.manager.resumeDownload(it) }
                    if (existing != null) showExisting(existing)
                    return true
                }
                else -> {}
            }
            val folder = rows.folder
            if (folder.startsWith("content:")) {
                Toast.makeText(activity, R.string.torrent_needs_path, Toast.LENGTH_LONG).show()
                return false
            }
            val sel = selection
            val magnet = (source as? TorrentSource.Magnet)?.uri
            val task = TorrentDownloadTaskInfo(
                id = CoreUtils.uniqueId(),
                key = k,
                name = sel?.info?.name ?: magnet?.let { TorrentSource.displayName(it) } ?: k,
                folder = folder,
                magnet = magnet,
                categoryId = rows.categoryId,
                filePriorities = sel?.priorities() ?: ByteArray(0),
                sequential = sequential.isChecked,
            )
            val bytes = torrentBytes
            val doAdd = {
                busy = true
                updateButtons()
                thread(name = "add-torrent") {
                    // A torrent's sizes are exact: a volume that can't hold the files refuses it (none known yet
                    // for a magnet without its file list, or a volume that reports no space).
                    val free = runCatching { downloads.storage.folder(folder).usableSpace() }.getOrNull()?.takeIf { it > 0 }
                        ?: nearestFree(folder)
                    val needed = sel?.selectedSize ?: 0L
                    if (free != null && needed > free) {
                        main.post {
                            busy = false
                            updateButtons()
                            showState(activity.getString(R.string.torrent_no_room,
                                FormatHelper.formatSize(free.toDouble()), FormatHelper.formatSize(needed.toDouble())))
                        }
                        return@thread
                    }
                    if (duplicateAction == DuplicateAction.DOWNLOAD_AGAIN && existing != null) {
                        // Its files are gone: the old entry goes (nothing on disk to delete) and this one is added.
                        downloads.manager.deleteDownload(existing, false)
                    }
                    val id = downloads.manager.startTorrentDownload(task, bytes, runNow = now)
                    main.post {
                        busy = false
                        if (id == null) {
                            updateButtons()
                            Toast.makeText(activity, R.string.torrent_already_added, Toast.LENGTH_LONG).show()
                            return@post
                        }
                        sheet.dismiss()
                        showAdded(id, now)
                    }
                }
                Unit
            }
            // As New download: on mobile data with Wi-Fi only on, Download asks first; both ask for storage.
            if (now) {
                MobileData.downloadButton(activity, sheet, folder) { doAdd() }
                return false
            }
            if (downloads.storage.needsPermission(folder)) {
                StorageAccess.ensure(activity, folder) { doAdd() }
                return false
            }
            doAdd()
            return false
        }

        /** Free space of a folder that doesn't exist yet, by its nearest parent. */
        private fun nearestFree(location: String): Long? {
            var dir: File? = File(location)
            while (dir != null && !dir.isDirectory) dir = dir.parentFile
            return dir?.usableSpace?.takeIf { it > 0 }
        }

        /** The entry already in the list: its progress here, or XDM opened at it when over another app. */
        private fun showExisting(id: Long) {
            if (activity is MainActivity && onClose == null) return ProgressSheet.show(activity, id)
            activity.startActivity(
                android.content.Intent(activity, MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(Notifications.EXTRA_ACTION, Notifications.ACTION_SHOW_DOWNLOAD)
                    .putExtra(Notifications.EXTRA_ID, id)
            )
        }

        private fun showAdded(id: Long, now: Boolean) {
            val app = activity.applicationContext
            val name = downloads.store.getById(id)?.fileName ?: nameValue.text.toString()
            // Over another app the activity is gone by now: a toast says it was added.
            if (onClose != null || activity.isFinishing || activity.isDestroyed || activity !is MainActivity || !now) {
                Toast.makeText(app, app.getString(R.string.download_added, name), Toast.LENGTH_SHORT).show()
                return
            }
            ProgressSheet.show(activity, id)
        }

        private fun text(sp: Float, color: Int) = TextView(activity).apply {
            setTextColor(activity.getColor(color))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        }

        private fun link(label: Int, action: () -> Unit) = TextView(activity).apply {
            setText(label)
            setTextColor(activity.getColor(R.color.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12), dp(4), dp(4), dp(4))
            setOnClickListener { action() }
        }
    }
}
