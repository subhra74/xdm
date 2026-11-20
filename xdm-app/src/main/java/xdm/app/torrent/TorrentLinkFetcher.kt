package xdm.app.torrent

import xdm.app.AppContext
import xdm.core.downloaders.HttpDownloadTaskInfo
import xdm.core.util.Logger
import xdm.manager.torrent.TorrentSource
import java.io.File
import javax.swing.SwingUtilities

/**
 * A .torrent link the browser handed over: XDM fetches the small file itself (with the browser's cookie and
 * headers, so links behind a sign-in work) and opens Add torrent with it instead of the new-download dialog.
 */
object TorrentLinkFetcher {
    /** Whether [info] is a .torrent link that should open Add torrent (torrents available). */
    fun wants(info: HttpDownloadTaskInfo): Boolean =
        AppContext.downloader.torrents.available &&
            (TorrentSource.isTorrentFile(info.fileName, null) ||
                TorrentSource.isTorrentFile(runCatching { java.net.URI(info.url).path }.getOrNull(), null))

    /**
     * Fetches [info] off the EDT into the app temp folder; [done] gets the saved file, or null when it could not
     * be fetched or is not a torrent, on the EDT.
     */
    fun fetch(info: HttpDownloadTaskInfo, done: (File?) -> Unit) {
        Thread({
            val file = runCatching { download(info) }
                .onFailure { Logger.error("Torrent", "Fetching the torrent link ${info.url} failed", it) }
                .getOrNull()
            SwingUtilities.invokeLater { done(file) }
        }, "torrent-link").apply { isDaemon = true }.start()
    }

    private fun download(info: HttpDownloadTaskInfo): File? {
        val bytes = fetchTorrent(info.url, info.headers, info.cookie) ?: return null
        val name = info.fileName.ifBlank { "link" }.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .let { if (it.endsWith(".torrent", ignoreCase = true)) it else "$it.torrent" }
        val file = File(AppContext.tempDir, "link-${info.id}-$name")
        file.writeBytes(bytes)
        file.deleteOnExit()
        return file
    }

    /**
     * Downloads [url] and returns it when it is a torrent (parses as one, at most 10 MB); null on any HTTP
     * error or when it is something else (an HTML sign-in page, say). Blocking: call it off the EDT.
     */
    fun fetchTorrent(url: String, headers: xdm.core.network.http.HeaderMap? = null, cookie: String? = null): ByteArray? =
        AppContext.downloader.fetchTorrentLink(url, headers, cookie)
}
