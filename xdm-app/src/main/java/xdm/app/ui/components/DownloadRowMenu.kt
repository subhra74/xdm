package xdm.app.ui.components

import xdm.app.AppContext
import xdm.app.I8N.text
import xdm.app.NamedQueues
import xdm.core.downloaders.DownloadType
import xdm.manager.DbRecord
import xdm.manager.QueueMove
import xdm.manager.RecordStatus
import java.awt.Component
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities

/**
 * The download menu shown by a row's ⋯ button and, in the Classic list, by a right click. Built
 * fresh for every show, from the record(s) it acts on.
 *
 * [withPrimaryActions] adds Open, Open folder, Pause/Resume and Delete to the single-row menu.
 * Classic sets it, since a right click is far from the row buttons; Modern keeps its ⋯ menu as is.
 */
class DownloadRowMenu(private val withPrimaryActions: Boolean) {

    /** The menu for one [entry], for its row's ⋯ button; [invoker] is any component of that row. */
    fun forRow(entry: DbRecord, invoker: Component): JPopupMenu = singleMenu(entry, invoker)

    /** The menu for [entries] at ([x], [y]) in [invoker]: the single-row menu for one, the bulk menu for more. */
    fun showAt(entries: List<DbRecord>, invoker: Component, x: Int, y: Int) {
        val menu = when (entries.size) {
            0 -> return
            1 -> singleMenu(entries[0], invoker)
            else -> bulkMenu(entries, invoker)
        }
        menu.show(invoker, x, y)
    }

    private fun singleMenu(ent: DbRecord, invoker: Component): JPopupMenu {
        val menu = JPopupMenu()
        val window = { SwingUtilities.getWindowAncestor(invoker) }
        if (withPrimaryActions) {
            menu.item("CTX_OPEN_FILE") { AppMenuHandler.openFile(ent, window()) }
            if (ent.status == RecordStatus.FINISHED) {
                menu.item("CTX_OPEN_FOLDER") { AppMenuHandler.openFolder(ent, window()) }
            }
            if (ent.canPause) menu.item("MENU_PAUSE") { AppMenuHandler.pauseDownload(ent) }
            if (ent.canResume) menu.item("MENU_RESUME") { AppMenuHandler.resumeDownload(ent) }
            menu.addSeparator()
        }
        val queueOrder = queueItems(menu, listOf(ent))
        val queue = queueSubmenu(listOf(ent), window)?.also { menu.add(it) }
        if (queueOrder || queue != null) menu.addSeparator()
        val torrent = ent.downloadType == DownloadType.Torrent
        if (torrent && ent.status == RecordStatus.FINISHED) {
            if (ent.seeding) menu.item("TORRENT_STOP_SEEDING") { AppContext.downloader.stopSeeding(ent.id) }
            else if (AppContext.downloader.torrents.available && AppContext.downloader.torrentFilesPresent(ent.id)) {
                // Only with its files on disk: a deleted download has nothing to seed.
                menu.item("TORRENT_START_SEEDING") { AppMenuHandler.startSeeding(ent, window()) }
            }
        }
        // A batch has many links and no single one to refresh; a torrent has no link that expires.
        if (ent.status.isStopped && !AppContext.refreshLinkInProgress.get() && ent.downloadType != DownloadType.Batch && !torrent) {
            menu.item("MENU_REFRESH_LINK") { AppContext.app.showRefreshWindow(ent.id) }
        }
        if (ent.status.isStopped) {
            menu.item("MENU_SCHEDULE") { AppContext.app.showSchedulerWindow(ent.id) }
        }
        if (ent.status == RecordStatus.DOWNLOADING || xdm.app.torrent.TorrentRowText.isSeeding(ent)) {
            menu.item("LBL_SHOW_PROGRESS") { AppContext.app.showProgressWindow(ent.id, ent.fileName) }
        }
        if (ent.downloadType == DownloadType.Batch && ent.status == RecordStatus.FINISHED && ent.failedFiles > 0) {
            menu.item("CTX_RETRY_FAILED") { AppContext.downloader.retryFailedFiles(ent.id) }
        }
        // Change folder: stopped single-file downloads only, never while one is being moved.
        // Torrents move through libtorrent instead (the torrent window, later).
        if (ent.status.isStopped && ent.downloadType != DownloadType.Batch && !torrent && !AppContext.downloader.isMoving(ent.id)) {
            menu.item("CTX_CHANGE_FOLDER") { AppMenuHandler.changeFolder(ent, window()) }
        }
        if (ent.canRestart) {
            menu.item("MENU_RESTART") { AppMenuHandler.restartDownload(ent) }
        }
        menu.item(if (torrent) "TORRENT_COPY_MAGNET" else "CTX_COPY_URL") { AppMenuHandler.copyUrl(ent) }
        menu.item("MENU_PROPERTIES") { AppContext.app.showPropertiesWindow(ent) }
        if (withPrimaryActions) {
            menu.addSeparator()
            menu.item("TOOL_DELETE") { AppMenuHandler.deleteDownload(ent, window()) }
        }
        return menu
    }

    /** Only the actions that make sense for many downloads, each shown when it applies to at least one. */
    private fun bulkMenu(entries: List<DbRecord>, invoker: Component): JPopupMenu {
        val menu = JPopupMenu()
        if (entries.any { it.canResume }) {
            menu.item("MENU_RESUME") { entries.filter { it.canResume }.forEach { AppMenuHandler.resumeDownload(it) } }
        }
        if (entries.any { it.canPause }) {
            menu.item("MENU_PAUSE") { entries.filter { it.canPause }.forEach { AppMenuHandler.pauseDownload(it) } }
        }
        if (entries.any { it.canRestart }) {
            menu.item("MENU_RESTART") { entries.filter { it.canRestart }.forEach { AppMenuHandler.restartDownload(it) } }
        }
        if (menu.componentCount > 0 && entries.any { it.queuePosition > 0 || it.status.isStopped }) menu.addSeparator()
        queueItems(menu, entries)
        queueSubmenu(entries) { SwingUtilities.getWindowAncestor(invoker) }?.let { menu.add(it) }
        if (menu.componentCount > 0) menu.addSeparator()
        menu.item("TOOL_DELETE") {
            AppMenuHandler.deleteSelectedDownloads(entries, SwingUtilities.getWindowAncestor(invoker))
        }
        return menu
    }

    /**
     * The queue-order items for [entries]: Download next for waiting and stopped ones, and the moves for
     * waiting ones, each shown only when it would change something. Returns whether any was added.
     */
    private fun queueItems(menu: JPopupMenu, entries: List<DbRecord>): Boolean {
        val dm = AppContext.downloader
        val count = menu.componentCount
        val ids = entries.map { it.id }
        val positions = entries.map { it.queuePosition }.filter { it > 0 }
        val length = dm.queueLength()
        // Nothing to gain when the waiting ones already lead the queue and none is stopped.
        val alreadyNext = positions.sorted() == (1..positions.size).toList()
                // First in line, but held back by its stopped queue.
                && entries.none { NamedQueues.byId(it.queueId) != null }
        if (entries.any { it.status.isStopped } || (positions.isNotEmpty() && !alreadyNext)) {
            menu.item("CTX_DOWNLOAD_NEXT") { dm.downloadNext(ids) }
        }
        if (positions.any { it > 1 }) menu.item("CTX_MOVE_UP") { dm.moveQueued(ids, QueueMove.UP) }
        if (positions.any { it < length }) {
            menu.item("CTX_MOVE_DOWN") { dm.moveQueued(ids, QueueMove.DOWN) }
            menu.item("CTX_MOVE_LAST") { dm.moveQueued(ids, QueueMove.BOTTOM) }
        }
        return menu.componentCount > count
    }

    private val DbRecord.queuePosition: Int
        get() = if (status == RecordStatus.READY) AppContext.downloader.queuePosition(id) else 0

    private val DbRecord.canRestart: Boolean
        get() = (status.isStopped || status == RecordStatus.FINISHED) && downloadType != DownloadType.Batch
                && downloadType != DownloadType.Torrent && !isPageText

    /** A subtitle saved from text (the page's, or one yt-dlp wrote): it was never downloaded, so there is nothing to restart. */
    private val DbRecord.isPageText: Boolean
        get() = downloadType == DownloadType.Http && AppContext.taskInfoDB.getHttpTask(id)?.savedFromText == true

    private fun JPopupMenu.item(id: String, action: () -> Unit) {
        add(JMenuItem(text(id)).apply {
            name = id
            addActionListener { action() }
        })
    }
}
