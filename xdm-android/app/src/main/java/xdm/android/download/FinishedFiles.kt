// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.content.Context
import android.media.MediaScannerConnection
import xdm.core.downloaders.DownloadType
import xdm.core.storage.StorageFolder
import xdm.manager.DbRecord
import xdm.manager.RecordStatus
import xdm.manager.finishedFile
import java.io.File
import java.io.IOException

/**
 * Move and Rename for finished files. The file's place is its download's task info (`targetFolder` and
 * `fileName`), so both change the file first and then that, and the record's name with it. Batches (a
 * folder of files) are left out. Blocking: call off the main thread.
 */
object FinishedFiles {
    /** Whether [rec] is a finished single file these work on. */
    fun supports(rec: DbRecord) = rec.status == RecordStatus.FINISHED &&
            (rec.downloadType == DownloadType.Http || rec.downloadType == DownloadType.Hls || rec.downloadType == DownloadType.Dash)

    /**
     * Moves [rec]'s file into [location], under a free name there; a rename when both are paths on one
     * volume, else a copy then a delete. Returns the name it got there.
     */
    fun move(context: Context, rec: DbRecord, location: String): String {
        val downloads = Downloads.instance
        val file = finishedFile(rec)?.takeIf { it.exists } ?: throw IOException("The file is no longer there")
        val target = downloads.storage.folder(location)
        if (!target.exists() && !target.create()) throw IOException("Couldn't create $location")
        if (file.folder.location == target.location) return file.name
        val name = freeName(target, file.name)
        val from = file.localPath
        val toDir = target.localPath
        val renamed = from != null && toDir != null && File(from).renameTo(File(toDir, name))
        if (!renamed) {
            copy(file.folder, file.name, target, name)
            if (!file.delete()) {
                target.delete(name)
                throw IOException("Couldn't remove the original")
            }
        }
        update(rec, folder = location, name = name)
        scan(context, from, target, name)
        return name
    }

    /** Renames [rec]'s file to [name] in its folder; refuses a name that is taken. */
    fun rename(context: Context, rec: DbRecord, name: String) {
        val file = finishedFile(rec)?.takeIf { it.exists } ?: throw IOException("The file is no longer there")
        if (name == file.name) return
        if (file.folder.exists(name)) throw FileAlreadyExistsException(File(name))
        file.folder.rename(file.name, name, replace = false)
        update(rec, folder = null, name = name)
        scan(context, file.localPath, file.folder, name)
    }

    private fun copy(from: StorageFolder, fromName: String, to: StorageFolder, toName: String) {
        try {
            from.openRead(fromName).use { input ->
                to.open(toName, create = true).use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    out.force()
                }
            }
        } catch (e: IOException) {
            to.delete(toName)
            throw e
        }
    }

    /** [name], or "name_1.ext", "name_2.ext"… when [folder] has it already. */
    private fun freeName(folder: StorageFolder, name: String): String {
        if (!folder.exists(name)) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val base = name.substring(0, dot)
        val ext = name.substring(dot)
        return generateSequence(1) { it + 1 }.map { "${base}_$it$ext" }.first { !folder.exists(it) }
    }

    /** Writes the new folder (null: unchanged) and name to the task info and the record. */
    private fun update(rec: DbRecord, folder: String?, name: String) {
        val downloads = Downloads.instance
        val db = downloads.taskInfoDB
        when (rec.downloadType) {
            DownloadType.Http -> db.getHttpTask(rec.id)?.let {
                if (folder != null) it.targetFolder = folder
                it.fileName = name
                db.saveHttpTask(it)
            }
            DownloadType.Hls -> db.getHlsTask(rec.id)?.let {
                if (folder != null) it.targetFolder = folder
                it.fileName = name
                db.saveHlsTask(it)
            }
            DownloadType.Dash -> db.getDashTask(rec.id)?.let {
                if (folder != null) it.targetFolder = folder
                it.fileName = name
                db.saveDashTask(it)
            }
            else -> {}
        }
        rec.fileName = name
        downloads.store.update(rec)
        downloads.host.ui.downloadUpdated(rec.id)
    }

    /**
     * Galleries and players should see the file at its new place and forget the old one (scanning a path
     * that is gone removes its entry). A SAF document is indexed by its provider.
     */
    private fun scan(context: Context, oldPath: String?, folder: StorageFolder, name: String) {
        val paths = listOfNotNull(oldPath, folder.localPath?.let { File(it, name).path })
        if (paths.isEmpty()) return
        MediaScannerConnection.scanFile(context.applicationContext, paths.toTypedArray(), null) { p, uri ->
            if (uri != null) MediaUris.remember(p, uri)
        }
    }
}
