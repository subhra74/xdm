// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.content.Context
import android.graphics.Typeface
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.TextView
import xdm.android.BottomSheet
import xdm.android.MainActivity
import xdm.android.R
import xdm.android.Tint
import xdm.android.Tints
import xdm.core.downloaders.DownloadType
import xdm.core.downloaders.TorrentPhase
import xdm.core.util.FormatHelper
import xdm.manager.DbRecord
import xdm.manager.RecordStatus
import java.text.Collator
import kotlin.concurrent.thread

/**
 * The Downloading tab ([finished] false: everything not finished, filtered by status) or the Finished
 * tab (finished files, filtered by category), in the [Sort] order the user picked (newest first until
 * then). Progress ticks rebind only the visible row of that download, never the whole list.
 *
 * Search swaps the title bar for a field that filters by file name as you type, within the current tab.
 *
 * A long press starts selecting: taps then tick rows, and the title bar becomes the selection bar
 * (Select all; Pause, Resume and Delete on Downloading, Share and Delete on Finished). A download row
 * has its pause/resume button and a more button ([DownloadActions]), a file row its more button. Back,
 * Done, or unticking the last row ends it.
 */
class DownloadListScreen(
    private val activity: MainActivity,
    root: View,
    private val finished: Boolean,
) : AndroidUiSink.Listener {
    /** A tab over the list: its label and which records it shows. */
    private class Filter(val label: String, val matches: (DbRecord) -> Boolean)

    /** The list's order. Sizes not known yet (0 or less) go last either way. */
    private enum class Sort(val label: Int) {
        NEWEST(R.string.sort_newest), OLDEST(R.string.sort_oldest),
        NAME_AZ(R.string.sort_name_az), NAME_ZA(R.string.sort_name_za),
        LARGEST(R.string.sort_largest), SMALLEST(R.string.sort_smallest),
    }

    private val downloads = Downloads.instance
    private val list: ListView = root.findViewById(R.id.list)
    private val empty: TextView = root.findViewById(R.id.list_empty)
    private val tabRow: LinearLayout = root.findViewById(R.id.list_tabs)
    private val tabScroll: HorizontalScrollView = root.findViewById(R.id.list_tabs_scroll)
    private val prefs = activity.getSharedPreferences("lists", Context.MODE_PRIVATE)
    private val prefKey = if (finished) "files_filter" else "downloads_filter"
    private val filters = if (finished) categoryFilters() else statusFilters()
    private var filter = prefs.getInt(prefKey, 0).coerceIn(filters.indices)
    private val sortKey = if (finished) "files_sort" else "downloads_sort"
    private var sort = Sort.entries.getOrElse(prefs.getInt(sortKey, 0)) { Sort.NEWEST }
    private var items: List<DbRecord> = emptyList()
    private val adapter = Adapter()
    private val titleBar: View = root.findViewById(R.id.list_bar)
    private val selectBar: View = root.findViewById(R.id.list_select_bar)
    private val selectCount: TextView = root.findViewById(R.id.select_count)
    private val addButton: View = root.findViewById(R.id.list_add)
    private val searchBar: View = root.findViewById(R.id.list_search_bar)
    private val searchField: EditText = root.findViewById(R.id.list_search)
    private val searchClear: View = root.findViewById(R.id.list_search_clear)
    private val folderBanner: TextView = root.findViewById(R.id.list_folder_banner)

    /** Whether the search bar is open; [query] is what it filters by (blank: nothing). */
    private var searching = false
    private var query = ""

    /** The ticked downloads while selecting, null otherwise. */
    private var selected: LinkedHashSet<Long>? = null

    init {
        root.findViewById<TextView>(R.id.list_title).setText(if (finished) R.string.tab_files else R.string.tab_downloads)
        addButton.setOnClickListener { NewDownloadDialog.show(activity) }
        root.findViewById<View>(R.id.list_menu).setOnClickListener { showMenu(it) }
        root.findViewById<View>(R.id.list_sort).setOnClickListener { showSort() }
        root.findViewById<View>(R.id.list_search_open).setOnClickListener { openSearch() }
        root.findViewById<View>(R.id.list_search_close).setOnClickListener { closeSearch() }
        searchClear.setOnClickListener { searchField.text.clear() }
        searchField.setHint(if (finished) R.string.search_files else R.string.search_downloads)
        searchField.setOnEditorActionListener { _, _, _ ->
            hideKeyboard()
            true
        }
        searchField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

            override fun afterTextChanged(s: Editable?) {
                query = s.toString().trim()
                searchClear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                reload()
            }
        })
        root.findViewById<View>(R.id.select_done).setOnClickListener { endSelection() }
        root.findViewById<View>(R.id.select_all).setOnClickListener { selectAll() }
        root.findViewById<View>(R.id.select_delete).setOnClickListener { confirmDeleteSelected() }
        root.findViewById<View>(R.id.select_pause).apply {
            visibility = if (finished) View.GONE else View.VISIBLE
            setOnClickListener { selectedRecords().filter { canPause(it) }.forEach { downloads.manager.stopDownload(it.id) } }
        }
        root.findViewById<View>(R.id.select_resume).apply {
            visibility = if (finished) View.GONE else View.VISIBLE
            setOnClickListener { resume(selectedRecords().filter { it.status.isStopped }) }
        }
        root.findViewById<View>(R.id.select_share).apply {
            visibility = if (finished) View.VISIBLE else View.GONE
            setOnClickListener { FileActions.shareAll(activity, selectedRecords()) }
        }
        filters.forEachIndexed { i, f ->
            tabRow.addView(TextView(activity, null, 0, R.style.Xdm_ListTab).apply {
                text = f.label
                setOnClickListener { selectFilter(i) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        list.adapter = adapter
        list.onItemClickListener = AdapterView.OnItemClickListener { _, _, pos, _ ->
            if (selected != null) toggle(items[pos].id) else onTap(items[pos])
        }
        list.onItemLongClickListener = AdapterView.OnItemLongClickListener { _, _, pos, _ ->
            if (selected == null) selected = LinkedHashSet()
            toggle(items[pos].id)
            true
        }
        downloads.host.ui.addListener(this)
        selectFilter(filter)
    }

    fun destroy() {
        downloads.host.ui.removeListener(this)
    }

    /** Back: ends selecting, else closes the search, if either was open. */
    fun handleBack(): Boolean {
        if (selected != null) {
            endSelection()
            return true
        }
        if (!searching) return false
        closeSearch()
        return true
    }

    private fun openSearch() {
        searching = true
        bars()
        searchField.requestFocus()
        activity.getSystemService(InputMethodManager::class.java).showSoftInput(searchField, InputMethodManager.SHOW_IMPLICIT)
    }

    /** Closes the search bar and shows everything again. */
    private fun closeSearch() {
        hideKeyboard()
        searching = false
        searchField.text.clear()
        bars()
    }

    private fun hideKeyboard() {
        activity.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(searchField.windowToken, 0)
        searchField.clearFocus()
    }

    /** One bar at a time: selection over search over the title. */
    private fun bars() {
        val selecting = selected != null
        selectBar.visibility = if (selecting) View.VISIBLE else View.GONE
        searchBar.visibility = if (!selecting && searching) View.VISIBLE else View.GONE
        titleBar.visibility = if (!selecting && !searching) View.VISIBLE else View.GONE
        addButton.visibility = if (selecting) View.GONE else View.VISIBLE
    }

    private fun showSort() {
        val sorts = Sort.entries
        BottomSheet(activity, activity.getString(R.string.sort_title))
            .choices(sorts.map { activity.getString(it.label) }, sort.ordinal) { which ->
                sort = sorts[which]
                prefs.edit().putInt(sortKey, which).apply()
                reload()
                list.setSelection(0)
            }
            .show()
    }

    private fun comparator(): Comparator<DbRecord> {
        val collator = Collator.getInstance().apply { strength = Collator.SECONDARY }
        val byName = Comparator<DbRecord> { a, b -> collator.compare(a.fileName, b.fileName) }
        val unknownSizeLast = compareBy<DbRecord> { it.size <= 0 }
        return when (sort) {
            Sort.NEWEST -> compareByDescending { it.date }
            Sort.OLDEST -> compareBy { it.date }
            Sort.NAME_AZ -> byName
            Sort.NAME_ZA -> byName.reversed()
            Sort.LARGEST -> unknownSizeLast.thenByDescending { it.size }
            Sort.SMALLEST -> unknownSizeLast.thenBy { it.size }
        }
    }

    private fun toggle(id: Long) {
        val set = selected ?: return
        if (!set.remove(id)) set.add(id)
        if (set.isEmpty()) endSelection() else selectionChanged()
    }

    private fun selectAll() {
        val set = selected ?: return
        // A second tap, with all of them ticked already, unticks them.
        if (items.all { it.id in set }) return endSelection()
        items.forEach { set.add(it.id) }
        selectionChanged()
    }

    private fun endSelection() {
        if (selected == null) return
        selected = null
        selectionChanged()
    }

    private fun selectionChanged() {
        val set = selected
        bars()
        if (set != null) selectCount.text = activity.getString(R.string.selection_count, set.size)
        for (i in 0 until list.childCount) {
            val pos = list.firstVisiblePosition + i
            if (pos < items.size) bind(list.getChildAt(i), items[pos])
        }
    }

    private fun selectedRecords(): List<DbRecord> = selected.orEmpty().mapNotNull { downloads.store.getById(it) }

    private fun canPause(rec: DbRecord) =
        rec.status == RecordStatus.DOWNLOADING || rec.status == RecordStatus.READY || rec.status == RecordStatus.ASSEMBLING

    /** Files can go from the list only or from storage too; downloads go with their parts. */
    private fun confirmDeleteSelected() {
        val recs = selectedRecords()
        if (recs.isEmpty()) return
        val sheet = BottomSheet(activity, activity.resources.getQuantityString(R.plurals.delete_selected_title, recs.size, recs.size))
        fun deleteAll(fromDisk: Boolean) {
            endSelection()
            recs.forEach { delete(it, fromDisk) }
        }
        if (finished) {
            sheet.item(R.string.action_delete_file) { deleteAll(fromDisk = true) }
            sheet.item(R.string.action_delete) { deleteAll(fromDisk = false) }
        } else {
            sheet.message(activity.getString(R.string.delete_selected_body))
            sheet.buttons(R.string.action_delete_download) {
                deleteAll(fromDisk = false)
                true
            }
        }
        sheet.show()
    }

    /** Shows [id]'s row, switching to All (and out of a search) when the current tab hides it. */
    fun reveal(id: Long) {
        if (items.none { it.id == id }) {
            if (searching) closeSearch()
            selectFilter(0)
        }
        val pos = items.indexOfFirst { it.id == id }
        if (pos >= 0) list.post { list.setSelection(pos) }
    }

    private fun statusFilters() = listOf(
        Filter(activity.getString(R.string.filter_all)) { true },
        Filter(activity.getString(R.string.filter_downloading)) {
            it.status == RecordStatus.DOWNLOADING || it.status == RecordStatus.ASSEMBLING || it.status == RecordStatus.MOVING
        },
        Filter(activity.getString(R.string.filter_queued)) { it.status == RecordStatus.READY },
        Filter(activity.getString(R.string.filter_paused)) { it.status == RecordStatus.PAUSED },
        Filter(activity.getString(R.string.filter_failed)) { it.status == RecordStatus.ERROR },
    )

    /** All, then each category; a file saved under None shows under the category its name belongs to. */
    private fun categoryFilters() = listOf(Filter(activity.getString(R.string.filter_all)) { true }) +
            downloads.settings.categories.map { c ->
                Filter(FileTypes.categoryName(activity, c)) { rec ->
                    rec.categoryId == c.id || (rec.categoryId == null && c.matches(rec.fileName))
                }
            }

    private fun selectFilter(index: Int) {
        filter = index
        prefs.edit().putInt(prefKey, index).apply()
        for (i in 0 until tabRow.childCount) (tabRow.getChildAt(i) as TextView).apply {
            isSelected = i == index
            typeface = if (i == index) MEDIUM else Typeface.DEFAULT
        }
        // The remembered tab may be past the screen's edge.
        tabRow.getChildAt(index)?.let { tab ->
            tabScroll.post {
                if (tab.left < tabScroll.scrollX || tab.right > tabScroll.scrollX + tabScroll.width) tabScroll.smoothScrollTo(tab.left, 0)
            }
        }
        reload()
    }

    private fun belongs(rec: DbRecord) = (rec.status == RecordStatus.FINISHED) == finished

    /** In this list, under the current tab, and matching the search. */
    private fun shows(rec: DbRecord) =
        belongs(rec) && filters[filter].matches(rec) && (query.isEmpty() || rec.fileName.contains(query, ignoreCase = true))

    private fun reload() {
        val all = downloads.store.filter { belongs(it) }
        items = all.filter { shows(it) }.sortedWith(comparator())
        // Rows that left this tab (deleted, finished, filtered out) can't stay ticked.
        selected?.let { set ->
            set.retainAll(items.map { it.id }.toSet())
            if (set.isEmpty()) endSelection() else selectionChanged()
        }
        adapter.notifyDataSetChanged()
        empty.text = when {
            query.isNotEmpty() -> activity.getString(if (finished) R.string.placeholder_search_files else R.string.placeholder_search_downloads, query)
            all.isNotEmpty() -> activity.getString(R.string.placeholder_filter)
            finished -> activity.getString(R.string.placeholder_files)
            else -> activity.getString(R.string.placeholder_downloads)
        }
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    override fun onListChanged() {
        reload()
        refreshFolderBanner()
    }

    /**
     * Downloading tab: a banner when a folder new downloads save to can't be written (storage permission
     * missing, or refused with no folder grant), so the user can fix it before a download fails. Shows the
     * folder's name only; tapping it asks for the permission or opens the folder picker.
     */
    fun refreshFolderBanner() {
        if (finished) return
        val settings = downloads.settings
        val storage = downloads.storage
        val folder = (listOf(settings.baseFolder, settings.noneFolder) + settings.categories.map { it.folder })
            .distinct()
            .firstOrNull { storage.needsPermission(it) || storage.needsGrant(it) }
        if (folder == null) {
            folderBanner.visibility = View.GONE
            return
        }
        // The permission is about storage as a whole, so no folder name then; a folder grant names its folder.
        folderBanner.text = if (storage.needsPermission(folder)) activity.getString(R.string.folder_banner_permission)
        else activity.getString(R.string.folder_banner, LocationLabels.name(activity, folder))
        folderBanner.setOnClickListener { activity.fixFolder(folder) { refreshFolderBanner() } }
        folderBanner.visibility = View.VISIBLE
    }

    /** The volume a starting download writes to looks too small (shown once, by the Downloading tab). */
    override fun onSpaceWarning(folder: String, needed: Long, free: Long) {
        if (finished) return
        val text = activity.getString(
            R.string.space_warning, LocationLabels.of(activity, folder),
            FormatHelper.formatSize(needed.toDouble()), FormatHelper.formatSize(free.toDouble()),
        )
        android.widget.Toast.makeText(activity, text, android.widget.Toast.LENGTH_LONG).show()
    }

    override fun onUpdated(id: Long) {
        val pos = items.indexOfFirst { it.id == id }
        val rec = downloads.store.getById(id)
        val shown = rec != null && shows(rec)
        // Finished, restarted, or its status left this tab's filter: the list changes.
        if ((pos >= 0) != shown) return reload()
        if (rec == null || pos < 0) return
        val child = list.getChildAt(pos - list.firstVisiblePosition) ?: return
        bind(child, rec)
    }

    private fun showMenu(anchor: View) {
        val menu = PopupMenu(activity, anchor)
        if (!finished) {
            menu.menu.add(0, MENU_PAUSE_ALL, 0, R.string.action_pause_all)
            menu.menu.add(0, MENU_RESUME_ALL, 1, R.string.action_resume_all)
        }
        menu.menu.add(0, MENU_STORAGE, 2, R.string.storage_settings)
        menu.menu.add(0, MENU_SETTINGS, 3, R.string.settings)
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_PAUSE_ALL -> downloads.store
                    .filter { canPause(it) }
                    .forEach { downloads.manager.stopDownload(it.id) }
                MENU_RESUME_ALL -> resumeAll()
                MENU_STORAGE -> StorageDialog.show(activity)
                MENU_SETTINGS -> activity.showSettings()
            }
            true
        }
        menu.show()
    }

    /** Resumes what is paused or failed; those whose folder needs a grant wait for their own Resume. */
    private fun resumeAll() {
        val ids = downloads.store.filter { it.status.isStopped }.filter { rec ->
            val folder = downloads.targetFolderOf(rec.id)
            folder == null || !downloads.storage.needsGrant(folder)
        }.map { it.id }
        MobileData.resume(activity, ids) { downloads.manager.resumeDownload(it) }
    }

    /** A finished file opens; a download shows its progress. */
    private fun onTap(rec: DbRecord) {
        if (rec.status == RecordStatus.FINISHED) FileActions.open(activity, rec) else ProgressSheet.show(activity, rec.id)
    }

    /** A download row's button: pause what runs or waits, resume what is paused or failed. */
    private fun onAction(rec: DbRecord) {
        when (rec.status) {
            RecordStatus.PAUSED, RecordStatus.ERROR -> resume(rec)
            RecordStatus.DOWNLOADING, RecordStatus.READY, RecordStatus.ASSEMBLING -> downloads.manager.stopDownload(rec.id)
            else -> {}
        }
    }

    /** Resumes, first asking for folder access when XDM can't write there any more. */
    private fun resume(rec: DbRecord) = resume(listOf(rec))

    /** Resumes [recs]; those whose folder needs a grant ask for it, the rest ask once about mobile data. */
    private fun resume(recs: List<DbRecord>) {
        val (needGrant, ready) = recs.partition { rec ->
            downloads.targetFolderOf(rec.id)?.let { downloads.storage.needsGrant(it) } == true
        }
        needGrant.forEach { activity.grantFolderFor(it.id) }
        MobileData.resume(activity, ready.map { it.id }) { downloads.manager.resumeDownload(it) }
    }

    /** A row's more button: everything a file, or an unfinished download, offers. */
    private fun showActions(rec: DbRecord) {
        if (finished) DownloadActions.forFile(activity, rec) { fromDisk -> delete(rec, fromDisk) }
        else DownloadActions.forDownload(activity, rec) { confirmDelete(rec) }
    }

    /** One download from its more button: its parts go with it. */
    private fun confirmDelete(rec: DbRecord) {
        BottomSheet(activity, activity.resources.getQuantityString(R.plurals.delete_selected_title, 1, 1))
            .message(activity.getString(R.string.delete_selected_body))
            .buttons(R.string.action_delete_download) {
                delete(rec, fromDisk = false)
                true
            }
            .show()
    }

    private fun delete(rec: DbRecord, fromDisk: Boolean) {
        Notifications.cancel(activity, rec.id)
        // Deleting touches storage (SAF calls): off the main thread.
        thread(name = "delete-download") { downloads.manager.deleteDownload(rec.id, fromDisk) }
    }

    private fun statusText(rec: DbRecord): String {
        torrentText(rec)?.let { return it }
        val size = if (rec.size > 0) FormatHelper.formatSize(rec.size.toDouble()) else ""
        val done = FormatHelper.formatSize(rec.downloaded.toDouble())
        val amount = if (size.isEmpty()) done else "$done / $size"
        return when (rec.status) {
            RecordStatus.FINISHED -> listOf(size, dateText(rec.date)).filter { it.isNotEmpty() }.joinToString(" · ")
            RecordStatus.DOWNLOADING ->
                if (rec.allocating >= 0) activity.getString(R.string.status_allocating, rec.allocating) + " · " + amount
                else "${rec.progress}% · ${FormatHelper.formatSize(rec.speed.toDouble())}/s · $amount"
            RecordStatus.READY -> activity.getString(R.string.status_queued)
            RecordStatus.PAUSED -> activity.getString(R.string.status_paused) + " · " + amount
            RecordStatus.ERROR -> activity.getString(R.string.status_failed) + " · " + amount
            RecordStatus.ASSEMBLING -> activity.getString(R.string.status_assembling, rec.progress)
            RecordStatus.MOVING -> activity.getString(R.string.status_moving, rec.progress)
        }
    }

    /**
     * A running or seeding torrent's line, as the desktop's row (`TorrentRowText`): what it is doing and its peers;
     * null where the usual text applies (paused, failed, finished and not seeding, no torrent figures yet).
     */
    private fun torrentText(rec: DbRecord): String? {
        if (rec.downloadType != DownloadType.Torrent) return null
        val t = rec.torrent
        if (rec.status == RecordStatus.FINISHED && rec.seeding) {
            val parts = mutableListOf(activity.getString(R.string.status_torrent_seeding), FormatHelper.formatSize(rec.size.toDouble()))
            if (t != null) parts += "↑" + speed(t.uploadSpeed)
            return parts.joinToString(" · ")
        }
        if (rec.status != RecordStatus.DOWNLOADING || t == null) return null
        val peers = activity.getString(R.string.status_torrent_peers, t.peers)
        return when (t.phase) {
            TorrentPhase.Metadata -> activity.getString(R.string.status_torrent_metadata) + " · " + peers
            TorrentPhase.Checking -> activity.getString(R.string.status_torrent_checking, t.checkPermille / 10)
            else -> {
                val total = if (t.wanted > 0) t.wanted else rec.size
                val amount = FormatHelper.formatSize(rec.downloaded.toDouble()) +
                    if (total > 0) " / " + FormatHelper.formatSize(total.toDouble()) else ""
                "${rec.progress}% · ↓${speed(rec.speed.toLong())} ↑${speed(t.uploadSpeed)} · $amount · $peers"
            }
        }
    }

    private fun speed(bytesPerSecond: Long) = FormatHelper.formatSize(bytesPerSecond.coerceAtLeast(0).toDouble()) + "/s"

    /** "Today", "Yesterday", then the date. */
    private fun dateText(date: Long): String =
        DateUtils.getRelativeTimeSpanString(date, System.currentTimeMillis(), DateUtils.DAY_IN_MILLIS).toString()

    private fun bind(view: View, rec: DbRecord) {
        val selecting = selected != null
        val ticked = selected?.contains(rec.id) == true
        view.isActivated = ticked
        view.findViewById<ImageView>(R.id.row_icon).apply {
            setImageResource(if (ticked) R.drawable.ic_row_selected else FileTypes.icon(rec.fileName))
            val tint = if (ticked) Tint(R.color.primary_container, R.color.on_primary_container) else Tints.forFile(rec.fileName)
            backgroundTintList = activity.getColorStateList(tint.background)
            imageTintList = activity.getColorStateList(tint.foreground)
        }
        // While selecting, a tap anywhere on the row ticks it.
        view.findViewById<View>(R.id.row_more).visibility = if (selecting) View.GONE else View.VISIBLE
        view.findViewById<TextView>(R.id.row_name).text = rec.fileName
        view.findViewById<TextView>(R.id.row_status).apply {
            text = statusText(rec)
            setTextColor(activity.getColor(if (rec.status == RecordStatus.ERROR) R.color.danger else R.color.text_secondary))
        }
        view.findViewById<View>(R.id.row_more).setOnClickListener { showActions(rec) }
        val bar = view.findViewById<SegmentBar>(R.id.row_progress)
        val button = view.findViewById<ImageButton>(R.id.row_action)
        button.setOnClickListener { onAction(rec) }
        if (finished) {
            bar.visibility = View.GONE
            button.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        val running = rec.status == RecordStatus.DOWNLOADING
        bar.set(
            downloads.host.ui.segments(rec.id), rec.progress,
            indeterminate = running && rec.size <= 0 && rec.downloaded <= 0, active = running || rec.status == RecordStatus.ASSEMBLING,
            failed = rec.status == RecordStatus.ERROR,
        )
        val (icon, label) = when (rec.status) {
            RecordStatus.DOWNLOADING, RecordStatus.READY, RecordStatus.ASSEMBLING -> R.drawable.ic_pause_circle to R.string.action_pause
            RecordStatus.PAUSED, RecordStatus.ERROR -> R.drawable.ic_play_circle to R.string.action_resume
            else -> 0 to 0
        }
        button.visibility = if (selecting) View.GONE else if (icon == 0) View.INVISIBLE else View.VISIBLE
        if (icon != 0) {
            button.setImageResource(icon)
            button.contentDescription = activity.getString(label)
        }
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].id
        override fun hasStableIds() = true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(activity).inflate(R.layout.download_row, parent, false)
            bind(view, items[position])
            return view
        }
    }

    private companion object {
        const val MENU_PAUSE_ALL = 1
        const val MENU_RESUME_ALL = 2
        const val MENU_STORAGE = 3
        const val MENU_SETTINGS = 4
        val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
}
