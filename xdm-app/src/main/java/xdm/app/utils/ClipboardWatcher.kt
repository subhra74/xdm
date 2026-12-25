package xdm.app.utils

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xdm.app.AppContext
import xdm.app.OS
import xdm.app.utils.win.Win32Clipboard
import xdm.core.util.Logger

/**
 * The link in [text] when that is all it holds and its file type is one XDM takes from the browser, else
 * null: a copied paragraph, or the address of an ordinary page, must not open a window.
 */
fun copiedDownloadLink(text: String, extensions: Collection<String>, blockedHosts: Collection<String>): String? {
    val link = text.trim()
    if (link.length > 4096 || link.any { it.isWhitespace() }) return null
    val url = link.toHttpUrlOrNull() ?: return null
    if (blockedHosts.any { it.isNotBlank() && url.host.contains(it, ignoreCase = true) }) return null
    val extension = url.pathSegments.last().substringAfterLast('.', "")
    return link.takeIf { extension.isNotEmpty() && extensions.any { it.equals(extension, ignoreCase = true) } }
}

/**
 * Offers to download a file link the moment it is copied, in any program. Windows only: it asks Windows for
 * the clipboard's change counter, which costs nothing and does not open the clipboard; the text is only read
 * after a change. What XDM copied itself is left alone. Nothing copied is logged or kept.
 */
object ClipboardWatcher {
    private const val POLL_MS = 500L
    private const val REPEAT_MS = 2000L
    private const val READ_TRIES = 4

    fun start() {
        if (detectOS() != OS.Windows) return
        Thread({
            var seen = Win32Clipboard.sequenceNumber()
            var tries = 0
            var lastHash = 0
            var lastAt = 0L
            while (true) {
                Thread.sleep(POLL_MS)
                runCatching {
                    val now = Win32Clipboard.sequenceNumber()
                    if (now == seen) return@runCatching
                    val mine = !AppContext.config.watchClipboard || Win32Clipboard.isOwnedByThisProcess()
                    val text = if (mine) null else getClipBoardText()
                    // Null too while another program has the clipboard open: look again at the next polls.
                    if (!mine && text == null && ++tries < READ_TRIES) return@runCatching
                    seen = now
                    tries = 0
                    if (text == null) return@runCatching
                    // Some programs write the clipboard several times for one copy.
                    val hash = text.hashCode()
                    val at = System.currentTimeMillis()
                    val repeated = hash == lastHash && at - lastAt < REPEAT_MS
                    lastHash = hash
                    lastAt = at
                    if (repeated) return@runCatching
                    val config = AppContext.config
                    copiedDownloadLink(text, config.fileExtensions, config.blockedHosts)?.let { AppContext.app.offerLink(it) }
                }.onFailure { Logger.error("Clipboard check failed", it) }
            }
        }, "clipboard-watcher").apply { isDaemon = true }.start()
    }
}
