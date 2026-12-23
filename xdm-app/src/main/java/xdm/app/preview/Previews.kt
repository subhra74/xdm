package xdm.app.preview

import xdm.app.AppContext
import xdm.app.utils.AppDirs
import xdm.core.downloaders.DownloadType
import xdm.core.downloaders.FilePreview
import xdm.core.downloaders.PreviewStatus
import xdm.core.downloaders.SegmentPreview
import xdm.core.util.Logger
import xdm.integration.BrowserIntegration
import xdm.manager.DbRecord
import xdm.manager.RecordStatus
import java.io.Closeable
import java.io.File
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.concurrent.withLock

/**
 * The downloads being previewed: each has a random token, which its links carry instead of the download id (a web page can
 * send requests to the loopback address, and must not get at a file by guessing), and the replies being sent for it.
 *
 * [close] ends a preview for good before the download's files are renamed, moved or deleted. A pause does
 * not: the same link works again once the download is resumed.
 */
object Previews {
    private const val CLOSE_WAIT_MS = 2000L

    private val MEDIA_EXTENSIONS = setOf(
        "mp4", "m4v", "mov", "mkv", "webm", "avi", "flv", "wmv", "mpg", "mpeg", "ts", "m2ts", "mts", "3gp", "ogv",
        "mp3", "m4a", "aac", "ogg", "oga", "opus", "flac", "wav", "wma", "mka", "weba",
    )

    /** One previewed download. */
    class Entry internal constructor(val id: Long, val token: String) {
        private val lock = java.util.concurrent.locks.ReentrantLock()
        private val allLeft = lock.newCondition()
        private var closed = false
        private val replies = HashSet<Reply>()
        private val listeners = ArrayList<() -> Unit>()

        /** A reply being sent: what it holds open, closed under it when the preview ends. */
        inner class Reply internal constructor() : Closeable {
            private val held = ArrayList<Closeable>()

            /** Hands [resource] over to be closed with the preview; closes it at once if that has happened. */
            fun <T : Closeable> hold(resource: T): T {
                val late = lock.withLock { closed.also { if (!it) held.add(resource) } }
                if (late) {
                    resource.close()
                    throw java.io.IOException("Preview closed")
                }
                return resource
            }

            internal fun closeHeld() = held.forEach { runCatching { it.close() } }

            override fun close() {
                lock.withLock {
                    closeHeld()
                    replies.remove(this)
                    allLeft.signalAll()
                }
            }
        }

        /** Registers a reply, or null once the preview is closed. Done before the reply opens any file. */
        fun open(): Reply? = lock.withLock { if (closed) null else Reply().also { replies.add(it) } }

        /** Runs [action] when the preview ends, on the thread ending it; at once if it has ended. */
        fun whenClosed(action: () -> Unit) {
            val late = lock.withLock { closed.also { if (!it) listeners.add(action) } }
            if (late) action()
        }

        internal fun close() {
            val told = lock.withLock {
                closed = true
                replies.forEach { it.closeHeld() }
                var left = TimeUnit.MILLISECONDS.toNanos(CLOSE_WAIT_MS)
                while (replies.isNotEmpty() && left > 0) left = allLeft.awaitNanos(left)
                if (replies.isNotEmpty()) Logger.info("PREVIEW", "${replies.size} replies for $id are still open")
                listeners.toList()
            }
            told.forEach { it() }
        }
    }

    private val byId = HashMap<Long, Entry>()
    private val byToken = HashMap<String, Entry>()
    private val random = SecureRandom()

    /** Where the dropped playlists are: under the data folder, which a player outside a Flatpak's sandbox can read. */
    private val folder: File get() = File(AppDirs.root, "preview")

    /** The running preview of [id], or a new one. */
    fun open(id: Long): Entry = synchronized(this) {
        byId.getOrPut(id) {
            val token = ByteArray(16).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
            Entry(id, token).also { byToken[token] = it }
        }
    }

    fun find(token: String): Entry? = synchronized(this) { byToken[token] }

    /** Ends the preview of [id]: its replies are cut and its link stops working. Returns once its files are closed. */
    fun close(id: Long) {
        val entry = synchronized(this) { byId.remove(id)?.also { byToken.remove(it.token) } } ?: return
        entry.close()
        playlistFile(id).delete()
    }

    /** Whether Preview is offered for [record]: media, while it downloads. What it can really give is known on asking. */
    fun offeredFor(record: DbRecord): Boolean = record.status == RecordStatus.DOWNLOADING && when (record.downloadType) {
        DownloadType.Hls, DownloadType.Dash -> true
        DownloadType.Http -> isMedia(record.fileName)
        else -> false
    }

    /** Whether [fileName] is a video or audio file, by its extension. */
    fun isMedia(fileName: String?): Boolean =
        fileName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT) in MEDIA_EXTENSIONS

    /** A preview and its link for a player. */
    class Link internal constructor(val entry: Entry, val url: String)

    /** The link to [id] for a player, or null when it can't be previewed now. */
    fun link(id: Long, fileName: String): Link? {
        val source = (AppContext.downloader.preview(id) as? PreviewStatus.Ready)?.source ?: return null
        val name = when (source) {
            is SegmentPreview -> SegmentPreview.ENTRY
            is FilePreview -> URLEncoder.encode(fileName, Charsets.UTF_8).replace("+", "%20")
        }
        val entry = open(id)
        return Link(entry, "http://127.0.0.1:${BrowserIntegration.PORT}${PreviewServer.PATH}${entry.token}/$name")
    }

    /** Writes the playlist a player is given: one entry, [link], shown as [fileName]. */
    fun writePlaylist(id: Long, fileName: String, link: String): File {
        // Players take what is before a comma for the artist.
        val title = fileName.filterNot { it.isISOControl() }.replace(", ", " ").replace(',', ' ')
        // Not an HLS playlist (no #EXT-X tags), so players open the link in it as they would a typed one.
        return playlistFile(id).apply {
            parentFile.mkdirs()
            writeText("#EXTM3U\n#EXTINF:-1,$title\n$link\n")
        }
    }

    private fun playlistFile(id: Long) = File(folder, "preview-${id.toULong().toString(16)}.m3u")

    /** At startup: the links in the playlists an earlier run left no longer work. */
    fun cleanUp() {
        folder.listFiles { f -> f.name.startsWith("preview-") && f.name.endsWith(".m3u") }?.forEach { it.delete() }
    }
}
