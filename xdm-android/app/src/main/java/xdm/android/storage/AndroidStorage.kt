// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.storage

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import xdm.core.storage.LocalStorage
import xdm.core.storage.PositionalOutput
import xdm.core.storage.RandomAccessOutput
import xdm.core.storage.Storage
import xdm.core.storage.StorageFile
import xdm.core.storage.StorageFolder
import xdm.core.storage.TargetExistsException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Android's [Storage] (private-docs/docs/android-app.md §6): **path first, with a SAF grant as the
 * safety net**. A location is a path (the default `Download/XDM`, and every folder picked in a volume
 * the external storage provider serves) or `<tree uri>#<rel>` for a picked folder with no path.
 *
 * A path folder works through `java.io` where Android lets this app write there, and through the SAF
 * tree that covers it everywhere else: SD cards before Android 11, folders other than `Download/` and
 * `Documents/` on 11+, files this app no longer owns after a reinstall. A path refused with no grant
 * covering it is remembered ([needsGrant]) so the UI can ask the user to pick that folder.
 */
class AndroidStorage(private val context: Context) : Storage {
    val grants = Grants(context.contentResolver)

    @Volatile
    private var cachedVolumes: List<Volume>? = null

    /** Path folders that went to SAF after a path operation was refused there. */
    private val safOnly: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Path folders refused with no grant to fall back on. */
    private val refused: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun volumes(): List<Volume> = cachedVolumes ?: StorageVolumes.list(context).also { cachedVolumes = it }

    /** Re-reads volumes and grants: a card was inserted or removed, or the user came back to the app. */
    fun refresh() {
        cachedVolumes = null
        grants.refresh()
        // Access may have been given meanwhile (Storage turned on in Settings, a card put back): forget
        // refusals, so the folder isn't sent to the picker for nothing. A folder still refused is marked again
        // on its next write.
        refused.clear()
    }

    override fun folder(location: String): StorageFolder =
        if (location.startsWith("content:")) {
            SafFolder.parse(context.contentResolver, grants, location)
                ?: throw IllegalArgumentException("Not a folder location: $location")
        } else {
            PathFolder(this, File(location).absolutePath)
        }

    /** The granted SAF folder for [path], or null when no grant covers it. */
    fun safFolderFor(path: String): SafFolder? {
        val docId = DocIds.forPath(volumes(), path) ?: return null
        val tree = grants.covering(docId) ?: return null
        val rel = docId.removePrefix(tree.docId).trimStart(':', '/')
        return SafFolder(context.contentResolver, tree, rel)
    }

    /**
     * A SAF document URI for [file] when it is reached through a grant (null for a plain path file: the
     * media scanner gives those a URI).
     */
    fun documentUri(file: StorageFile): Uri? {
        val folder = file.folder
        if (folder is SafFolder) return folder.documentUri(file.name)
        if (folder.localPath != null) return null
        return safFolderFor(folder.location)?.documentUri(file.name)
    }

    /** The path a granted tree maps to, or null when it is not on a mounted volume. */
    fun pathOf(tree: Grants.Tree): String? = if (tree.isExternalStorage) DocIds.toPath(volumes(), tree.docId) else null

    /**
     * Whether files can be written in [path] with `java.io` as this app: on Android
     * 11+ only in `Download/` and `Documents/` of a volume and this app's own folder; before that the
     * phone's shared storage with the storage permission, and only the app's own folder on an SD card.
     * Before 11 both storage permissions are needed: Android 7–10 mounts the writable view of shared
     * storage only when reading is allowed too, so write alone still refuses every write.
     */
    fun pathWritable(path: String): Boolean {
        val v = StorageVolumes.forPath(volumes(), path) ?: return true // app-private storage
        v.appDir?.let { if (path == it.path || path.startsWith(it.path + "/")) return true }
        if (Build.VERSION.SDK_INT >= 30) {
            val top = v.relative(path).substringBefore('/')
            return top == "Download" || top == "Documents"
        }
        return v.primary && STORAGE_PERMISSIONS.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    /**
     * True when XDM cannot write [location] and the user must grant it in the system picker: a path
     * operation there was refused, or on Android 11+ (where files left by an earlier install are no longer
     * ours) it is shared storage that no grant covers.
     */
    fun needsGrant(location: String): Boolean {
        if (location.startsWith("content:")) return grants.trees().none { location.startsWith(it.uri.toString()) }
        if (safFolderFor(location) != null) return false
        return location in refused || !pathWritable(location)
    }

    /**
     * True when [location] is on the phone's own shared storage on Android 7–10 and the storage
     * permission (read and write) is missing: asking for it again is the one-tap fix, rather than
     * picking the folder in the system picker.
     */
    fun needsPermission(location: String): Boolean {
        if (Build.VERSION.SDK_INT >= 30 || location.startsWith("content:")) return false
        val v = StorageVolumes.forPath(volumes(), location) ?: return false
        if (!v.primary || v.appDir?.let { location == it.path || location.startsWith(it.path + "/") } == true) return false
        if (STORAGE_PERMISSIONS.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) return false
        // A folder grant covering it works without the permission: writes go through the grant.
        return safFolderFor(location) == null
    }

    internal fun isSafOnly(path: String) = path in safOnly

    internal fun switchToSaf(path: String) {
        if (safOnly.add(path)) Log.i(TAG, "Path writes refused in $path; using its SAF grant")
    }

    internal fun markRefused(path: String) {
        if (refused.add(path)) Log.w(TAG, "Path writes refused in $path and no grant covers it")
    }

    internal fun clearRefused(path: String) {
        refused.remove(path)
    }

    companion object {
        const val TAG = "XdmStorage"

        /** Shared storage on Android 7–10 needs both: writes are refused unless reading is allowed too. */
        val STORAGE_PERMISSIONS = arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }
}

/**
 * A path folder (see [AndroidStorage]): `java.io` where Android allows it, else the SAF grant that covers
 * it. An operation the path refuses is retried through SAF, and the folder then stays on SAF.
 */
private class PathFolder(private val storage: AndroidStorage, private val path: String) : StorageFolder {
    private val local = LocalStorage.folder(path)

    override val location: String get() = path
    override val localPath: String? get() = if (onSaf()) null else path

    private fun saf(): SafFolder? = storage.safFolderFor(path)

    /** On SAF when switched there before, or when paths can't write here and a grant can. */
    private fun onSaf(): Boolean = storage.isSafOnly(path) || (!storage.pathWritable(path) && saf() != null)

    private inline fun <T> io(op: (StorageFolder) -> T): T {
        if (onSaf()) saf()?.let { return op(it) }
        try {
            return op(local).also { storage.clearRefused(path) }
        } catch (e: TargetExistsException) {
            throw e
        } catch (e: IOException) {
            val saf = saf()
            if (saf == null) {
                if (isPermissionError(e)) storage.markRefused(path)
                throw e
            }
            // Refused, or a file the path view can't see (ours before a reinstall): SAF sees the real folder.
            val result = try {
                op(saf)
            } catch (e2: IOException) {
                e.addSuppressed(e2)
                throw e
            }
            storage.switchToSaf(path)
            return result
        }
    }

    override fun child(name: String): StorageFolder = storage.folder("$path/$name")

    override fun exists(): Boolean = local.exists() || (saf()?.exists() == true)

    override fun create(): Boolean {
        if ((!onSaf() && local.create()) || saf()?.create() == true) return true
        // Refused with no grant to fall back on: the UI then asks the user to pick the folder.
        if (saf() == null) storage.markRefused(path)
        return false
    }

    /** A file another app holds (or ours before a reinstall) is invisible to paths on 11+; SAF sees it. */
    override fun length(name: String): Long {
        if (onSaf()) saf()?.let { return it.length(name) }
        val n = local.length(name)
        if (n >= 0 || Build.VERSION.SDK_INT < 30) return n
        return saf()?.length(name) ?: -1
    }

    override fun exists(name: String): Boolean {
        if (onSaf()) saf()?.let { return it.exists(name) }
        if (local.exists(name)) return true
        return Build.VERSION.SDK_INT >= 30 && saf()?.exists(name) == true
    }

    override fun open(name: String, create: Boolean): RandomAccessOutput = io { it.open(name, create) }

    override fun openPresized(name: String, length: Long): RandomAccessOutput = io { it.openPresized(name, length) }

    override fun openPositional(name: String, create: Boolean, length: Long?): PositionalOutput =
        io { it.openPositional(name, create, length) }

    override fun openRead(name: String): InputStream = io { it.openRead(name) }

    override fun delete(name: String): Boolean {
        if (!onSaf() && local.delete(name) && !exists(name)) return true
        return saf()?.delete(name) ?: !local.exists(name)
    }

    override fun rename(from: String, to: String, replace: Boolean) = io { it.rename(from, to, replace) }

    override fun listFiles(): List<String> {
        if (onSaf()) saf()?.let { return it.listFiles() }
        return local.listFiles()
    }

    /** The volume decides, not the route: the path's file system is the SAF grant's too. */
    override fun fillsGaps(): Boolean = local.fillsGaps()

    override fun deleteIfEmpty() {
        if (onSaf()) saf()?.deleteIfEmpty() else local.deleteIfEmpty()
    }

    /** `StatFs` through the path works even where writes don't. */
    override fun usableSpace(): Long = local.usableSpace().takeIf { it >= 0 } ?: saf()?.usableSpace() ?: -1

    override fun force(name: String) = io { it.force(name) }

    override fun sync() {
        if (!onSaf()) local.sync()
    }

    override fun equals(other: Any?) = other is PathFolder && other.path == path
    override fun hashCode() = path.hashCode()
    override fun toString() = path
}
