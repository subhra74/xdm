package xdm.app.ui.components

import xdm.core.downloaders.web.streaming.downloader.hls.HlsPlaylistStore
import xdm.app.AppContext
import xdm.app.AppContext.downloader
import xdm.app.I8N.text
import xdm.app.MessageBoxResult
import xdm.app.ui.screens.AddTorrentDialog
import xdm.app.ui.screens.AppWindow
import xdm.app.ui.screens.BatchUrlDialog
import xdm.app.ui.screens.ChangeFolderDialog
import xdm.app.ui.screens.StreamDownloadDialog
import xdm.app.ui.screens.VideoDownloadDialog
import xdm.app.utils.SingleWindows
import xdm.app.utils.captureDestination
import xdm.app.utils.openFileExternal
import xdm.app.utils.openFolderExternal
import xdm.app.utils.setClipBoardText
import xdm.core.downloaders.DownloadType
import xdm.core.util.CoreUtils
import xdm.core.util.Logger
//import xdman.Config
//import xdman.constants.MessageBoxResult
//import xdman.ui.components.BatchPatternDialog
import xdm.manager.DbRecord
import xdm.manager.RecordStatus
import xdm.manager.getFileFolder
import java.awt.Window
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.Charset
import java.util.*
import javax.swing.JComboBox
import javax.swing.JOptionPane

object AppMenuHandler {

    data class SelectionResult(val approve: Boolean, val deleteFromDisk: Boolean)

    fun openFile(ent: DbRecord?, window: Window?) {
        if (ent == null) return
        if (ent.status == RecordStatus.FINISHED) {
            Logger.info("Opening file for id: " + ent.id)
            val (fileName: String?, folder: String?) = getFileFolder(ent) ?: return
            if (fileName != null && folder != null) {
                try {
                    openFileExternal(fileName, folder);
                } catch (e: FileNotFoundException) {
                    Logger.info(e);
                    MessageBox.show(
                        window,
                        text("ERR_MSG_FILE_NOT_FOUND"),
                        text("ERR_MSG_FILE_NOT_FOUND_MSG")
                    );
                } catch (e: Exception) {
                    Logger.error(e);
                }
            }
        }
    }

    fun openFolder(ent: DbRecord?, window: Window?) {
        if (ent == null) return
        if (ent.status == RecordStatus.FINISHED) {
            Logger.error("Opening folder for id: " + ent.id)
            val (fileName: String?, folder: String?) = getFileFolder(ent) ?: return
            if (folder != null) {
                try {
                    Logger.info("Folder: $folder File: $fileName")
                    openFolderExternal(fileName, folder)
                } catch (e: FileNotFoundException) {
                    Logger.error(e)
                    MessageBox.show(
                        window,
                        text("ERR_MSG_FILE_NOT_FOUND"),
                        text("ERR_MSG_FILE_NOT_FOUND_MSG")
                    )
                } catch (e: Exception) {
                    Logger.error(e)
                }
            }
        }
    }

    /**
     * Restart: submits the download again exactly like a new browser capture (docs/download-categories.md
     * §6.2): a new entry with a new id, its category and folder resolved afresh, the duplicate prompt as
     * usual. The old entry is left as it is. Offered for stopped and finished HTTP, HLS and DASH downloads.
     */
    fun restartDownload(ent: DbRecord?) {
        if (ent == null) return
        if (!(ent.status.isStopped || ent.status == RecordStatus.FINISHED)) return
        val db = AppContext.taskInfoDB
        when (ent.downloadType) {
            DownloadType.Http -> db.getHttpTask(ent.id)?.let { t ->
                // A subtitle saved from the text the page held was never downloaded: nothing to restart.
                if (t.savedFromText) return
                val (categoryId, folder) = captureDestination(t.fileName, t.url, t.origin)
                AppContext.app.addDownload(
                    t.copy(
                        id = CoreUtils.uniqueId(), categoryId = categoryId, targetFolder = folder,
                        etag = null,
                    )
                )
            }

            DownloadType.Hls -> db.getHlsTask(ent.id)?.let { t ->
                // The playlists' text from the capture, kept until the download finishes: the links may
                // not give it a second time.
                val texts = HlsPlaylistStore.load(ent.id, AppContext.configDir)
                val vid = AppContext.videoTracker.addRestart(t.copy(id = CoreUtils.uniqueId(), playlistTexts = texts))
                AppContext.videoTracker.addVideoDownload(vid)
            }

            DownloadType.Dash -> db.getDashTask(ent.id)?.let { t ->
                val vid = AppContext.videoTracker.addRestart(t.copy(id = CoreUtils.uniqueId()))
                AppContext.videoTracker.addVideoDownload(vid)
            }

            else -> {}
        }
    }

    /** Opens Change folder for a stopped download (docs/download-categories.md §6.1). */
    fun changeFolder(ent: DbRecord?, window: Window?) {
        if (ent == null || !ent.status.isStopped || ent.downloadType == DownloadType.Batch) return
        SingleWindows.show("change-folder" to ent.id) { ChangeFolderDialog(window, ent) }
    }

    fun resumeDownload(ent: DbRecord?) {
        if (ent == null) return
        downloader.resumeDownload(ent.id)
    }

    fun pauseDownload(ent: DbRecord?) {
        if (ent == null) return
        downloader.stopDownload(ent.id)
    }

    private fun showConfirmDeleteDialog(window: Window?): SelectionResult {
        val ret = MessageBox.confirmWithCheckBox(
            window,
            text("DEL_TITLE"),
            text("DEL_SEL_TEXT"),
            text("LBL_DELETE_FILE")
        )
        return SelectionResult(
            approve = ret != MessageBoxResult.CANCEL,
            deleteFromDisk = ret == MessageBoxResult.YES_WITH_SELECTION
        )
    }

    /** Tells the user that downloads being moved were left out of a delete. */
    private fun warnMovingSkipped(window: Window?) =
        MessageBox.show(window, text("CAT_DELETE"), text("MSG_DELETE_SKIPPED_MOVING"))

    fun deleteDownload(ent: DbRecord?, window: Window?) {
        if (ent == null) return
        if (downloader.isMoving(ent.id)) return warnMovingSkipped(window)
        val (approve, deleteFromDisk) = showConfirmDeleteDialog(window)
        if (approve) {
            Logger.info("XDM", "Deleting ${ent.id}")
            downloader.deleteDownload(ent.id, deleteFromDisk)
        }
    }

    fun deleteSelectedDownloads(selectedItems: List<DbRecord>, window: Window?) {
        val (approve, deleteFromDisk) = showConfirmDeleteDialog(window)
        if (approve) {
            Logger.info("XDM", "Deleting ${selectedItems.size} selected")
            val (moving, rest) = selectedItems.partition { downloader.isMoving(it.id) }
            downloader.deleteDownloads(rest.map { it.id }, deleteFromDisk)
            if (moving.isNotEmpty()) warnMovingSkipped(window)
        }
    }

    fun stopQueue(name: String?) {
        //    String queueId = "";
        //    String[] arr = name.split(":");
        //    if (arr.length > 1) {
        //      queueId = arr[1].trim();
        //    }
        //    DownloadQueue q = XDMApp.getInstance().getQueueById(queueId);
        //    if (q != null) {
        //      q.stop();
        //    }
    }

    fun openTranslationPage() {
        //XDMUtils.browseURL("https://github.com/subhra74/xdm/wiki/Submitting-translations-for-XDM")
    }

    fun openSupportPage() {
        //XDMUtils.browseURL("https://github.com/subhra74/xdm/wiki")
    }

    fun openBugReportPage() {
        //XDMUtils.browseURL("https://github.com/subhra74/xdm/issues")
    }

    fun optimizeRWin() {
//        val cmbLang =
//            JComboBox(
//                arrayOf(
//                    text("LBL_NET_OPT_DEF"),
//                    text("LBL_NET_OPT_64"),
//                    text("LBL_NET_OPT_128"),
//                    text("LBL_NET_OPT_256")
//                )
//            )
//        cmbLang.selectedIndex = 0
//
//        val prompt = text("LBL_NET_OPT_MSG")
//
//        val obj = arrayOfNulls<Any>(2)
//        obj[0] = prompt
//        obj[1] = cmbLang
//
//        when (Config.getInstance().tcpWindowSize) {
//            64 -> cmbLang.setSelectedIndex(1)
//            128 -> cmbLang.setSelectedIndex(2)
//            256 -> cmbLang.setSelectedIndex(3)
//            else -> cmbLang.setSelectedIndex(0)
//        }
//
//        if (JOptionPane.showOptionDialog(
//                null,
//                obj,
//                text("LBL_OPTIMIZE_NETWORK"),
//                JOptionPane.OK_CANCEL_OPTION,
//                JOptionPane.PLAIN_MESSAGE,
//                null,
//                null,
//                null
//            )
//            == JOptionPane.OK_OPTION
//        ) {
//            val index = cmbLang.selectedIndex
//            if (index != -1) {
//                when (index) {
//                    1 -> Config.getInstance().tcpWindowSize = 64
//                    2 -> Config.getInstance().tcpWindowSize = 128
//                    3 -> Config.getInstance().tcpWindowSize = 256
//                    else -> Config.getInstance().tcpWindowSize = 0
//                }
//            }
//        }
    }

    /** "Batch download": asks for the links, then shows the batch dialog. */
    fun showBatchDialog(window: Window?) {
        SingleWindows.show(BatchUrlDialog::class) { BatchUrlDialog(window) }
    }

    /**
     * "Torrent download": the add-torrent dialog, with [initial] (a magnet link or .torrent path) or a magnet
     * link from the clipboard filled in. Each call opens another dialog. Says so when the torrent library
     * could not be loaded.
     */
    fun showTorrentDialog(window: Window?, initial: String? = null) {
        if (!AppContext.downloader.torrents.available) {
            MessageBox.show(window, text("NEW_TORRENT_DOWNLOAD"), text("TORRENT_UNAVAILABLE"), JOptionPane.ERROR_MESSAGE)
            return
        }
        val clip = initial ?: runCatching {
            java.awt.Toolkit.getDefaultToolkit().systemClipboard.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String
        }.getOrNull()?.trim()?.takeIf { it.startsWith("magnet:?", ignoreCase = true) }
        val dialog = AddTorrentDialog(xdm.app.utils.shownWindow(window), clip)
        dialog.isVisible = true
        // Opened at startup (XDM launched with a torrent), the main window can come up over it: front it again.
        javax.swing.SwingUtilities.invokeLater { dialog.toFront() }
    }

    /** Start seeding a finished torrent; says so when it cannot (its resume data or files are gone). */
    fun startSeeding(ent: DbRecord, window: Window?) {
        if (!AppContext.downloader.startSeeding(ent.id)) {
            MessageBox.show(window, text("TORRENT_START_SEEDING"), text("TORRENT_SEEDING_FAILED"), JOptionPane.ERROR_MESSAGE)
        }
    }

    /** "Stream download (HLS/DASH)": a non-modal dialog; each click opens another. */
    fun showStreamDialog(window: Window?) {
        StreamDownloadDialog(window).isVisible = true
    }

    /** "Video download": a page URL resolved by yt-dlp; one dialog at a time (it also manages the tools). */
    fun showVideoDialog(window: Window?) {
        SingleWindows.show(VideoDownloadDialog::class) { VideoDownloadDialog(window) }
    }

    fun openFile(window: AppWindow?) {
        //    var items = window.getSelectedDownloads();
        //    if (!items.isEmpty()) {
        //      openFile(items.get(0), window);
        //    }
    }

    fun showLanguageDlg(window: AppWindow?) {
//        val langMap = Properties()
//        var `in`: InputStream? = null
//        try {
//            `in` = AppMenuHandler::class.java.getResourceAsStream("/lang/map")
//            if (`in` == null) {
//                `in` = FileInputStream("lang/map")
//            }
//            langMap.load(InputStreamReader(`in`, Charset.forName("utf-8")))
//        } catch (e: Exception) {
//            Logger.error(e)
//        } finally {
//            if (`in` != null) {
//                try {
//                    `in`.close()
//                } catch (e2: Exception) {
//                }
//            }
//        }
//
//        var index = 0
//
//        val keyList = ArrayList(langMap.stringPropertyNames())
//        val valList = Vector<String>()
//
//        for (i in keyList.indices) {
//            val name = keyList[i]
//            val `val` = langMap.getProperty(name)
//            valList.add(`val`)
//            if (name == Config.getInstance().language) {
//                index = i
//            }
//        }
//
//        val cmbLang = JComboBox(valList)
//        cmbLang.selectedIndex = index
//
//        val prompt = text("MSG_LANG1")
//
//        val obj = arrayOfNulls<Any>(3)
//        obj[0] = prompt
//        obj[1] = cmbLang
//        obj[2] = text("MSG_LANG2")
//
//        if (JOptionPane.showOptionDialog(
//                window,
//                obj,
//                text("MSG_LANG1"),
//                JOptionPane.OK_CANCEL_OPTION,
//                JOptionPane.PLAIN_MESSAGE,
//                null,
//                null,
//                null
//            )
//            == JOptionPane.OK_OPTION
//        ) {
//            index = cmbLang.selectedIndex
//            if (index != -1) {
//                Config.getInstance().language = keyList[index]
//            }
//            val lang = langMap.getProperty(cmbLang.selectedItem.toString() + "")
//            if (lang != null) Config.getInstance().language = lang
//        }
    }

    fun changeFile(window: AppWindow?) {
        //    var items = window.getSelectedDownloads();
        //    if (items == null || items.isEmpty()) {
        //      return;
        //    }
        //    var ent = items.get(0);
        //    if (ent.getState() == XDMConstants.FINISHED) {
        //      return;
        //    }
        //    JFileChooser jfc = new JFileChooser();
        //    jfc.setSelectedFile(
        //        new File(
        //            XDMApp.getInstance().getOutputFolder(ent.getId()),
        //            XDMApp.getInstance().getOutputFile(ent.getId(), false)));
        //    if (jfc.showSaveDialog(window) == JFileChooser.APPROVE_OPTION) {
        //      File f = jfc.getSelectedFile();
        //      ent.setFolder(f.getParent());
        //      ent.setFile(f.getName());
        //      XDMApp.getInstance().fileNameChanged(ent.getId());
        //    }
    }

    fun openRefreshPage(window: AppWindow?) {
        //    var items = window.getSelectedDownloads();
        //    if (items == null || items.isEmpty()) {
        //      return;
        //    }
        //    DownloadEntry ent = items.get(0);
        //    if (ent == null) {
        //      return;
        //    }
        //    if (!(ent.getState() == XDMConstants.PAUSED || ent.getState() == XDMConstants.FAILED)) {
        //      return;
        //    }
        //    try {
        //      //      HttpMetadata md = HttpMetadata.load(ent.getId());
        //      //				RefreshUrlPage rp = RefreshUrlPage.getPage(this);
        //      //				rp.setDetails(md);
        //      //				rp.showPanel();
        //    } catch (Exception e2) {
        //      Logger.log(e2);
        //    }
    }



    fun startQueue(name: String?) {
        //    String queueId = "";
        //    String[] arr = name.split(":");
        //    if (arr.length > 1) {
        //      queueId = arr[1].trim();
        //    }
        //    DownloadQueue q = XDMApp.getInstance().getQueueById(queueId);
        //    if (q != null) {
        //      q.start();
        //    }
    }

    fun showProgressWindow(window: AppWindow?) {
        //    var items = window.getSelectedDownloads();
        //    if (items == null || items.isEmpty()) {
        //      return;
        //    }
        //    DownloadEntry ent = items.get(0);
        //    XDMApp.getInstance().showPrgWnd(ent.getId());
    }

    fun deleteCompleted(window: AppWindow?) {
        //    if (xdm.app.ui.components.MessageBox.confirm(
        //        window, text("DEL_TITLE"), text("DEL_FINISHED_TEXT"))) {
        //      XDMApp.getInstance().deleteCompleted();
        //    }
    }

    fun copyUrl(record: DbRecord) {
        val url = when (record.downloadType) {
            DownloadType.Http -> AppContext.taskInfoDB.getHttpTask(record.id)?.url
            DownloadType.Hls -> AppContext.taskInfoDB.getHlsTask(record.id)?.url
            DownloadType.Dash -> AppContext.taskInfoDB.getDashTask(record.id)?.url
            // A batch has no single link: copy the page its links came from.
            DownloadType.Batch -> AppContext.taskInfoDB.getBatchTask(record.id)?.origin
            // Added from a .torrent file: a magnet link from its info-hash and name.
            DownloadType.Torrent -> AppContext.taskInfoDB.getTorrentTask(record.id)?.let {
                it.magnet ?: "magnet:?xt=urn:btih:${it.key}&dn=" + java.net.URLEncoder.encode(it.name, "UTF-8").replace("+", "%20")
            }
            else -> null
        }
        if (url != null) {
            setClipBoardText(url)
        }
    }
}
