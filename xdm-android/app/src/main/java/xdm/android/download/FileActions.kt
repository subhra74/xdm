// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import android.widget.Toast
import xdm.android.R
import xdm.android.storage.DocIds
import xdm.android.storage.SafFolder
import xdm.core.downloaders.DownloadType
import xdm.core.storage.StorageFolder
import xdm.manager.DbRecord
import xdm.manager.finishedFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Open and Share for finished files. A SAF document has its own URI; a path file gets one from the media
 * scanner (it indexes `Download/` and app folders alike), so no file provider is needed.
 */
object FileActions {
    fun open(activity: Activity, rec: DbRecord) {
        // A torrent of several files is a folder: shown in the Files app (the files tab of XDM when none can).
        if (rec.downloadType == DownloadType.Torrent) return torrentFolder(activity, rec) { folder ->
            if (folder == null) openFile(activity, rec)
            else showFolder(activity, folder) { (activity as? xdm.android.MainActivity)?.showDownload(rec.id) }
        }
        openFile(activity, rec)
    }

    private fun openFile(activity: Activity, rec: DbRecord) = withUri(activity, rec) { uri, mime ->
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        start(activity, Intent.createChooser(intent, rec.fileName))
    }

    fun share(activity: Activity, rec: DbRecord) {
        // A folder can't be shared as one file: a torrent of several files opens instead.
        if (rec.downloadType == DownloadType.Torrent) return torrentFolder(activity, rec) { folder ->
            if (folder == null) shareFile(activity, rec) else open(activity, rec)
        }
        shareFile(activity, rec)
    }

    private fun shareFile(activity: Activity, rec: DbRecord) = withUri(activity, rec) { uri, mime ->
        val intent = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        start(activity, Intent.createChooser(intent, rec.fileName))
    }

    /**
     * Shows the folder [rec] was saved in, in the system's Files app (its document URI as a directory).
     * Runs [fallback] when the folder has no such URI or no app opens it.
     */
    fun openFolder(activity: Activity, rec: DbRecord, fallback: () -> Unit) {
        val main = Handler(Looper.getMainLooper())
        Thread {
            val folder = finishedFile(rec)?.folder
            main.post { showFolder(activity, folder, fallback) }
        }.apply { name = "folder-uri" }.start()
    }

    /**
     * The folder a torrent of several files was saved as (`<save folder>/<name>`), or null on the main thread for a
     * single-file torrent (or one whose folder is gone): then it is a file like any other.
     */
    private fun torrentFolder(activity: Activity, rec: DbRecord, then: (StorageFolder?) -> Unit) {
        val main = Handler(Looper.getMainLooper())
        Thread {
            val task = Downloads.instance.taskInfoDB.getTorrentTask(rec.id)
            // exists() is true only for a folder: a single-file torrent's name is a file.
            val folder = task?.let { Downloads.instance.storage.folder(it.folder).child(rec.fileName) }?.takeIf { it.exists() }
            main.post { if (!activity.isDestroyed) then(folder) }
        }.apply { name = "torrent-folder" }.start()
    }

    /** [folder] in the system's Files app (its document URI as a directory); [fallback] when it can't be shown. */
    private fun showFolder(activity: Activity, folder: StorageFolder?, fallback: () -> Unit) {
        val main = Handler(Looper.getMainLooper())
        Thread {
            val storage = Downloads.instance.storage
            val uri = when {
                folder == null -> null
                folder is SafFolder -> folder.folderUri()
                else -> folder.localPath?.let { path ->
                    storage.safFolderFor(path)?.folderUri()
                        ?: DocIds.forPath(storage.volumes(), path)?.let { DocumentsContract.buildDocumentUri(DocIds.EXTERNAL_STORAGE_AUTHORITY, it) }
                }
            }
            main.post {
                if (uri == null) return@post fallback()
                val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try {
                    activity.startActivity(intent)
                } catch (e: ActivityNotFoundException) {
                    fallback()
                }
            }
        }.apply { name = "folder-uri" }.start()
    }

    private fun start(activity: Activity, intent: Intent) {
        try {
            activity.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(activity, R.string.no_app_for_file, Toast.LENGTH_SHORT).show()
        }
    }

    private fun mimeOf(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"

    /** Shares several files at once; those that are gone are left out. */
    fun shareAll(activity: Activity, recs: List<DbRecord>) {
        val main = Handler(Looper.getMainLooper())
        Thread {
            val found = recs.mapNotNull { rec -> resolve(activity, rec) }
            main.post {
                when {
                    found.isEmpty() -> Toast.makeText(activity, R.string.file_missing, Toast.LENGTH_SHORT).show()
                    found.size == 1 -> {
                        val intent = Intent(Intent.ACTION_SEND).setType(found[0].second).putExtra(Intent.EXTRA_STREAM, found[0].first)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        start(activity, Intent.createChooser(intent, null))
                    }
                    else -> {
                        // One type for all when they share it, else the common family (video/*), else anything.
                        val types = found.map { it.second }.distinct()
                        val families = types.map { it.substringBefore('/') }.distinct()
                        val type = types.singleOrNull() ?: families.singleOrNull()?.let { "$it/*" } ?: "*/*"
                        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType(type)
                            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(found.map { it.first }))
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        start(activity, Intent.createChooser(intent, null))
                    }
                }
            }
        }.apply { name = "file-uris" }.start()
    }

    /** Resolves [rec]'s file to a content URI off the main thread, then runs [action] on it. */
    private fun withUri(activity: Activity, rec: DbRecord, action: (Uri, String) -> Unit) {
        val main = Handler(Looper.getMainLooper())
        Thread {
            val found = resolve(activity, rec)
            main.post {
                if (found != null) action(found.first, found.second)
                else Toast.makeText(activity, R.string.file_missing, Toast.LENGTH_SHORT).show()
            }
        }.apply { name = "file-uri" }.start()
    }

    /** [rec]'s file as a content URI with its type, or null when it is gone. Blocks: not on the main thread. */
    private fun resolve(activity: Activity, rec: DbRecord): Pair<Uri, String>? {
        val file = finishedFile(rec)
        if (file == null || !file.exists) return null
        val mime = mimeOf(file.name)
        val path = file.localPath ?: return Downloads.instance.storage.documentUri(file)?.let { it to mime }
        MediaUris.get(path)?.let { return it to mime }
        val latch = CountDownLatch(1)
        var scanned: Uri? = null
        MediaScannerConnection.scanFile(activity.applicationContext, arrayOf(path), arrayOf(mime)) { p, uri ->
            if (uri != null) MediaUris.remember(p, uri)
            scanned = uri
            latch.countDown()
        }
        latch.await(10, TimeUnit.SECONDS)
        return scanned?.let { it to mime }
    }
}
