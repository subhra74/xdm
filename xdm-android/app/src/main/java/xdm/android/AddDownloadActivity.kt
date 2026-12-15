// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Browser
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.widget.Toast
import xdm.android.browser.UrlInput
import xdm.android.download.AndroidSettings
import xdm.android.download.Downloads
import xdm.android.download.NewDownloadDialog
import xdm.android.download.StorageAccess
import kotlin.concurrent.thread
import xdm.android.download.StreamDownloadDialog
import xdm.android.download.TorrentDownloadDialog
import xdm.android.storage.FolderPicker
import xdm.android.storage.FolderPickerHost
import xdm.manager.torrent.TorrentSource
import java.util.Locale

/**
 * Links from other apps: Share, the text-selection menu and Open with (file and media links). It shows
 * the New download sheet (or the Stream sheet for `.m3u8`/`.mpd`) over the app that sent the link, and
 * closes with it; it starts no browser. With "Ask before downloading shared links" off, a file link starts
 * at once in its usual folder instead (streams still ask for a quality). A shared link that names no file
 * opens in XDM's browser, where the page's own download is caught; selected text that holds no link is
 * searched for there. Browsers that hand downloads to other apps (Via and the like)
 * send their request headers in [Browser.EXTRA_HEADERS]; the cookie, user agent and referrer go with the
 * download.
 */
class AddDownloadActivity : Activity(), FolderPickerHost {
    private val folderPicker = FolderPicker(this)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        Themes.apply(this, newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Rotated with the sheet open: the sheet is gone with the old instance; nothing to show again.
        if (savedInstanceState != null) return finish()
        AppServices.downloads
        AppServices.networkWatcher.start()
        if (openTorrent(intent)) return
        val url = linkOf(intent) ?: return searchSelection()
        val type = intent.type?.takeIf { intent.action == Intent.ACTION_VIEW }
        val headers = HashMap<String, List<String>>()
        var cookie: String? = null
        intent.getBundleExtra(Browser.EXTRA_HEADERS)?.let { bundle ->
            for (key in bundle.keySet()) {
                @Suppress("DEPRECATION")
                val value = bundle.get(key)?.toString() ?: continue
                if (key.equals("Cookie", ignoreCase = true)) cookie = value else headers[key] = listOf(value)
            }
        }
        val referrer = headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value?.firstOrNull()
            ?: referrerOf(intent)
        when {
            // A link to a .torrent file: XDM fetches the small file and opens Add torrent, as the desktop does.
            TorrentSource.isTorrentFile(Uri.parse(url).path, type) -> TorrentDownloadDialog.show(
                this, url, headers = headers.takeIf { it.isNotEmpty() }, cookie = cookie, onClose = { finish() },
            )
            StreamDownloadDialog.isStream(url, type) ->
                StreamDownloadDialog.show(this, url, type, headers.takeIf { it.isNotEmpty() }, cookie, referrer) { finish() }
            namesFile(url, type) && !AppServices.downloads.settings.askForSharedLinks ->
                downloadAtOnce(url, type, headers.takeIf { it.isNotEmpty() }, cookie, referrer)
            namesFile(url, type) -> NewDownloadDialog.show(
                this, NewDownloadDialog.captured(url, headers.takeIf { it.isNotEmpty() }, cookie, referrer, null, type, null),
                url, onClose = { finish() },
            )
            else -> {
                // A page: the browser finds its download, or its videos.
                openInBrowser(url)
                finish()
            }
        }
    }

    /**
     * A magnet link (opened, shared or selected) or a .torrent file (opened or shared from a file app): Add torrent
     * over the other app. True when the intent was one.
     */
    private fun openTorrent(intent: Intent): Boolean {
        magnetOf(intent)?.let {
            TorrentDownloadDialog.show(this, it, onClose = { finish() })
            return true
        }
        val file = torrentFileOf(intent) ?: return false
        val app = applicationContext
        thread(name = "read-torrent") {
            val name = runCatching {
                contentResolver.query(file, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull() ?: file.lastPathSegment ?: "torrent"
            val bytes = runCatching { contentResolver.openInputStream(file)?.use { readUpTo(it, MAX_TORRENT_BYTES) } }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (bytes == null) {
                    Toast.makeText(app, R.string.torrent_not_a_torrent, Toast.LENGTH_LONG).show()
                    return@runOnUiThread finish()
                }
                TorrentDownloadDialog.show(this, torrent = bytes, fileName = name, onClose = { finish() })
            }
        }
        return true
    }

    /** Text selected in another app, with no link in it: a web search (a bare domain opens as a page). */
    private fun searchSelection() {
        val text = intent.takeIf { it.action == Intent.ACTION_PROCESS_TEXT }
            ?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.trim()
        if (!text.isNullOrEmpty()) openInBrowser(UrlInput.toUrl(text, AndroidSettings.searchEngine(this).searchUrl))
        finish()
    }

    private fun openInBrowser(url: String) =
        startActivity(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(Uri.parse(url)))

    /**
     * Adds the download with its usual category and folder, without the sheet (asking for storage first
     * when that folder needs it), then closes.
     */
    private fun downloadAtOnce(url: String, type: String?, headers: Map<String, List<String>>?, cookie: String?, referrer: String?) {
        val app = applicationContext
        val name = xdm.core.util.getFileName(url, null, type)
        val folder = Downloads.instance.destination(name, url, referrer).second
        StorageAccess.ensure(this, folder, onCancel = { finish() }) {
            thread(name = "add-shared") {
                Downloads.instance.addHttp(url, null, headers = headers, cookie = cookie, origin = referrer, mimeType = type)
            }
            Toast.makeText(app, app.getString(R.string.shared_link_started, name), Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        StorageAccess.onRequestPermissionsResult(this, requestCode, permissions, grantResults)
    }

    override fun pickFolder(initialDocId: String?, callback: (Uri?) -> Unit) = folderPicker.pick(initialDocId, callback)

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        folderPicker.onActivityResult(requestCode, resultCode, data)
    }

    override fun finish() {
        super.finish()
        // Leave as quietly as it came: no closing animation over the other app.
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private companion object {
        val URL = Regex("""https?://[^\s"'<>]+""")
        val MAGNET = Regex("""magnet:\?[^\s"'<>]+""", RegexOption.IGNORE_CASE)
        const val TORRENT_TYPE = "application/x-bittorrent"
        /** libtorrent's own limit for a .torrent file. */
        const val MAX_TORRENT_BYTES = 10 * 1024 * 1024

        /** A magnet link the intent opens, or the first one in its shared or selected text. */
        fun magnetOf(intent: Intent): String? {
            if (intent.action == Intent.ACTION_VIEW) {
                return intent.dataString?.takeIf { it.startsWith("magnet:", ignoreCase = true) }
            }
            val text = when (intent.action) {
                Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
                Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
                else -> null
            } ?: return null
            return MAGNET.find(text)?.value?.trimEnd('.', ',', ')', ']')
        }

        /** A .torrent file opened or shared from a file app (by its type, or a name ending in .torrent). */
        @Suppress("DEPRECATION")
        fun torrentFileOf(intent: Intent): Uri? {
            val uri = when (intent.action) {
                Intent.ACTION_VIEW -> intent.data?.takeIf { it.scheme == "content" || it.scheme == "file" }
                Intent.ACTION_SEND -> intent.getParcelableExtra(Intent.EXTRA_STREAM)
                else -> null
            } ?: return null
            return uri.takeIf { intent.type == TORRENT_TYPE || TorrentSource.isTorrentFile(it.lastPathSegment, null) }
        }

        /** The stream's bytes, or null when there are more than [max]. */
        fun readUpTo(input: java.io.InputStream, max: Int): ByteArray? {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) return out.toByteArray()
                out.write(buf, 0, n)
                if (out.size() > max) return null
            }
        }

        /** The web link the intent carries: the shared or selected text's first link, or the opened address. */
        fun linkOf(intent: Intent): String? {
            val text = when (intent.action) {
                Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
                Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
                Intent.ACTION_VIEW -> intent.dataString
                else -> null
            } ?: return null
            return URL.find(text)?.value?.trimEnd('.', ',', ')', ']')
        }

        /** The web page the sender names as where the link came from; an app referrer doesn't count. */
        @Suppress("DEPRECATION")
        fun referrerOf(intent: Intent): String? =
            intent.getParcelableExtra<Uri>(Intent.EXTRA_REFERRER)?.toString()?.takeIf { it.startsWith("http") }
                ?: intent.getStringExtra(Intent.EXTRA_REFERRER_NAME)?.takeIf { it.startsWith("http") }

        /** Whether [url] is a file to download: the sender says what type it is, or its name ends in one. */
        fun namesFile(url: String, type: String?): Boolean {
            if (type != null && !type.startsWith("text/html")) return true
            val ext = MimeTypeMap.getFileExtensionFromUrl(url).lowercase(Locale.ROOT)
            if (ext.isEmpty()) return false
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: return ext !in PAGE_EXTENSIONS
            return !mime.startsWith("text/html") && mime != "application/xhtml+xml"
        }

        /** Extensions of pages, not files, that the platform has no type for. */
        val PAGE_EXTENSIONS = setOf("php", "asp", "aspx", "jsp", "cgi", "do", "action")
    }
}
