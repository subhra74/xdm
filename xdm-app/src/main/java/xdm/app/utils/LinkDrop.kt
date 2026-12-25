package xdm.app.utils

import xdm.app.AppContext
import java.awt.Component
import java.awt.Container
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.io.File
import javax.swing.JComponent
import javax.swing.TransferHandler
import javax.swing.text.JTextComponent

/**
 * The web links in [html], in order, each once. The page wrote it, so its length is capped and a tag never
 * runs into the next one, which keeps the search linear.
 */
internal fun linksInHtml(html: String): List<String> =
    Regex("""<a\s(?:[^<>]*?\s)?href\s*=\s*(["'])(.*?)\1""", RegexOption.IGNORE_CASE).findAll(html.take(1_000_000))
        .map { it.groupValues[2].replace("&amp;", "&") }.filter { validateURL(it) }.distinct().toList()

/** Takes links, selected text with links, and .torrent files dropped anywhere on the main window. */
object LinkDrop : TransferHandler() {
    /** The dragged part of the page only; the flavors without a `document` are never offered. */
    private val HTML = DataFlavor.fragmentHtmlFlavor

    /** As many as the extension sends for "Download all". */
    private const val MAX_LINKS = 5000
    private fun readResolve(): Any = LinkDrop

    /** On [root] and everything in it but text fields, since lists and tables bring handlers that refuse links. */
    fun install(root: Component) {
        if (root is JTextComponent) return
        if (root is JComponent) root.transferHandler = this
        if (root is Container) root.components.forEach { install(it) }
    }

    override fun canImport(support: TransferSupport): Boolean {
        if (!support.isDrop) return false
        // Never a move, which would take the text out of the document it is dragged from.
        support.dropAction = listOf(COPY, LINK).firstOrNull { support.sourceDropActions and it != 0 } ?: return false
        // Else the sidebar's lists select the row under the mouse, and so change the filter.
        support.setShowDropLocation(false)
        return support.isDataFlavorSupported(DataFlavor.stringFlavor)
                || support.isDataFlavorSupported(DataFlavor.javaFileListFlavor) || support.isDataFlavorSupported(HTML)
    }

    override fun importData(support: TransferSupport): Boolean = canImport(support) && take(support.transferable)

    /** Hands what was dropped to the right window; false when it holds nothing to download. */
    internal fun take(data: Transferable): Boolean {
        files(data)?.let { torrents ->
            torrents.forEach { AppContext.app.openTorrent(it) }
            return torrents.isNotEmpty()
        }
        val text = read(data, DataFlavor.stringFlavor).orEmpty()
        // Magnet links only, never a path: a page chooses this text, and merely looking for a file on a
        // network path signs in to that server. Real .torrent files come as files.
        if (text.trim().startsWith("magnet:?", ignoreCase = true)) {
            AppContext.app.openTorrent(text.trim())
            return true
        }
        // The text of a dragged link is its address; that of a dragged selection is prose, with the links in its HTML.
        val links = text.lines().map { it.trim() }.filter { validateURL(it) }.distinct()
            .ifEmpty { linksInHtml(read(data, HTML).orEmpty()) }.take(MAX_LINKS)
        if (links.isEmpty()) return false
        AppContext.app.offerLinks(links)
        return true
    }

    private fun read(data: Transferable, flavor: DataFlavor): String? =
        if (data.isDataFlavorSupported(flavor)) runCatching { data.getTransferData(flavor) as? String }.getOrNull() else null

    /** The .torrent files dropped, or null when no files were. */
    private fun files(data: Transferable): List<String>? {
        if (!data.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) return null
        val files = runCatching { data.getTransferData(DataFlavor.javaFileListFlavor) as List<*> }.getOrNull() ?: return null
        return files.filterIsInstance<File>().filter { it.extension.equals("torrent", true) }.map { it.absolutePath }
    }
}
