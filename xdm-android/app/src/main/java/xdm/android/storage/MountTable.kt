// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.storage

import android.util.Log
import xdm.core.storage.isGapFillingFileSystem
import java.io.File

/**
 * Which file system a path lives on, from `/proc/self/mounts`. `StorageVolume` does not say.
 *
 * Apps see shared storage and SD cards through a layer in front of the real file system: FUSE on Android
 * 11+, sdcardfs (or esdfs) before that, mounted at `/storage/<volume id>`. The real one is mounted at
 * `/mnt/media_rw/<volume id>`, e.g. `/mnt/media_rw/1A2B-3C4D vfat`, and that line is still readable.
 */
internal object MountTable {
    private const val TAG = "XdmStorage"

    /** Layers in front of the real file system. */
    private val PROXIES = setOf("fuse", "sdcardfs", "esdfs")

    private class Mount(val point: String, val type: String)

    /** Whether [path] is on FAT32 or exFAT (see [xdm.core.storage.PlatformFileOps.fillsGaps]). Never throws. */
    fun fillsGaps(path: String): Boolean = try {
        val mounts = read()
        var mount = mountFor(mounts, path)
        if (mount != null && mount.type in PROXIES) {
            // Phone storage (`emulated`) is ext4 or f2fs behind the proxy; a card's real mount is by volume id.
            val id = path.removePrefix("/storage/").substringBefore('/').takeIf { path.startsWith("/storage/") }
            mount = if (id == null || id == "emulated" || id == "self") null
            else mounts.firstOrNull { it.point == "/mnt/media_rw/$id" }
        }
        mount != null && isGapFillingFileSystem(mount.type)
    } catch (e: Exception) {
        Log.i(TAG, "Could not read the mount table for $path: $e")
        false
    }

    /** Whether the volume a SAF document id names (`1A2B-3C4D:Download/x`) is FAT32 or exFAT. */
    fun fillsGapsForDocId(docId: String): Boolean {
        val volume = docId.substringBefore(':')
        if (volume.isEmpty() || volume == "primary" || volume == "home") return false
        return fillsGaps("/storage/$volume")
    }

    private fun read(): List<Mount> = File("/proc/self/mounts").readLines().mapNotNull { line ->
        val parts = line.split(' ')
        if (parts.size < 3) null else Mount(unescape(parts[1]), parts[2])
    }

    /** The mount whose point is the longest prefix of [path]. */
    private fun mountFor(mounts: List<Mount>, path: String): Mount? =
        mounts.filter { path == it.point || path.startsWith(it.point.trimEnd('/') + "/") }.maxByOrNull { it.point.length }

    /** Mount points escape space, tab, newline and backslash as octal (`\040`). */
    private fun unescape(s: String): String {
        if ('\\' !in s) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 4 <= s.length) {
                val code = s.substring(i + 1, i + 4).toIntOrNull(8)
                if (code != null) {
                    out.append(code.toChar())
                    i += 4
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }
}
