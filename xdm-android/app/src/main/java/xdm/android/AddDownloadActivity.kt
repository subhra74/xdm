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
import android.webkit.MimeTypeMap
import android.widget.Toast
import xdm.android.browser.UrlInput
import xdm.android.download.Downloads
import xdm.android.download.NewDownloadDialog
import xdm.android.download.StorageAccess
import kotlin.concurrent.thread
import xdm.android.download.StreamDownloadDialog
import xdm.android.storage.FolderPicker
import xdm.android.storage.FolderPickerHost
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
            StreamDownloadDialog.isStream(url, type) ->
                StreamDownloadDialog.show(this, url, type, headers.takeIf { it.isNotEmpty() }, cookie, referrer) { finish() }
            namesFile(url, type) && !AppServices.downloads.settings.askForSharedLinks ->
                downloadAtOnce(url, type, headers.takeIf { it.isNotEmpty() }, cookie, referrer)
            namesFile(url, type) -> NewDownloadDialog.show(
                this, url, headers = headers.takeIf { it.isNotEmpty() }, cookie = cookie, origin = referrer,
                mimeType = type, onClose = { finish() },
            )
            else -> {
                // A page: the browser finds its download, or its videos.
                openInBrowser(url)
                finish()
            }
        }
    }

    /** Text selected in another app, with no link in it: a web search (a bare domain opens as a page). */
    private fun searchSelection() {
        val text = intent.takeIf { it.action == Intent.ACTION_PROCESS_TEXT }
            ?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.trim()
        if (!text.isNullOrEmpty()) openInBrowser(UrlInput.toUrl(text))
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
        val name = android.webkit.URLUtil.guessFileName(url, null, type)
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
