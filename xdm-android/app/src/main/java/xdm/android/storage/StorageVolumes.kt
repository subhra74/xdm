// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.storage

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import java.io.File

/**
 * A mounted storage volume: the phone's shared storage or an SD card (USB drives too when the system
 * lists them). [root] is its path (`/storage/emulated/0`, `/storage/<UUID>`); [appDir] is this app's own
 * folder there (`Android/data/<pkg>/files`), writable by path on every Android version without a
 * permission.
 */
class Volume(
    /** Null for the primary volume, the file system UUID (`1A2B-3C4D`) otherwise. */
    val uuid: String?,
    val primary: Boolean,
    val removable: Boolean,
    val root: File,
    val appDir: File?,
    val label: String,
    val volume: StorageVolume?,
) {
    /** The id the external storage documents provider uses for this volume: `primary` or the UUID. */
    val docRoot: String get() = if (primary) "primary" else uuid ?: ""

    fun contains(path: String) = path == root.path || path.startsWith(root.path + "/")

    /** [path] relative to [root], without a leading slash; empty for the root itself. */
    fun relative(path: String) = path.removePrefix(root.path).trimStart('/')

    override fun toString() = "$label ($root)"
}

/**
 * The mounted volumes. Roots come from `StorageVolume.getDirectory()` on 11+, and below that from
 * `getExternalFilesDirs()` matched to their volume, so no hidden API is called.
 */
object StorageVolumes {
    fun list(context: Context): List<Volume> {
        val sm = context.getSystemService(StorageManager::class.java)
        val appDirs = context.getExternalFilesDirs(null).filterNotNull()
        val result = ArrayList<Volume>()
        for (sv in sm.storageVolumes) {
            if (sv.state != Environment.MEDIA_MOUNTED) continue
            val appDir = appDirs.firstOrNull { sm.getStorageVolume(it) == sv }
            val root = when {
                Build.VERSION.SDK_INT >= 30 -> sv.directory
                appDir != null -> rootOf(appDir, context.packageName)
                sv.isPrimary -> @Suppress("DEPRECATION") Environment.getExternalStorageDirectory()
                else -> null
            } ?: continue
            result.add(
                Volume(
                    uuid = if (sv.isPrimary) null else sv.uuid,
                    primary = sv.isPrimary,
                    removable = sv.isRemovable,
                    root = root,
                    appDir = appDir,
                    label = sv.getDescription(context),
                    volume = sv,
                )
            )
        }
        return result.sortedBy { if (it.primary) 0 else 1 }
    }

    /** `/storage/X/Android/data/<pkg>/files` → `/storage/X`. */
    private fun rootOf(appDir: File, pkg: String): File? {
        val suffix = "/Android/data/$pkg/files"
        val p = appDir.path
        return if (p.endsWith(suffix)) File(p.removeSuffix(suffix)) else null
    }

    fun forPath(volumes: List<Volume>, path: String): Volume? =
        volumes.filter { it.contains(path) }.maxByOrNull { it.root.path.length }

    fun forDocRoot(volumes: List<Volume>, docRoot: String): Volume? = volumes.firstOrNull { it.docRoot == docRoot }
}

/**
 * Path ↔ document id on the external storage documents provider, by string: `/storage/emulated/0/a/b`
 * ↔ `primary:a/b`, `/storage/1A2B-3C4D/a` ↔ `1A2B-3C4D:a`.
 */
object DocIds {
    const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

    fun forPath(volumes: List<Volume>, path: String): String? {
        val v = StorageVolumes.forPath(volumes, path) ?: return null
        return v.docRoot + ":" + v.relative(path)
    }

    fun toPath(volumes: List<Volume>, docId: String): String? {
        val colon = docId.indexOf(':')
        if (colon < 0) return null
        val v = StorageVolumes.forDocRoot(volumes, docId.substring(0, colon)) ?: return null
        val rel = docId.substring(colon + 1).trim('/')
        return if (rel.isEmpty()) v.root.path else File(v.root, rel).path
    }

    /** Whether [child] is [parent] or inside it. */
    fun isWithin(parent: String, child: String): Boolean {
        if (child == parent) return true
        // `primary:` is the volume root: everything on that volume is inside it.
        return if (parent.endsWith(":")) child.startsWith(parent) else child.startsWith("$parent/")
    }
}
