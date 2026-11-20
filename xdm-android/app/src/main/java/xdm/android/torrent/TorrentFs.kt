// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.torrent

import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import xdm.android.storage.AndroidStorage
import xdm.android.storage.SafFolder
import xdm.core.storage.TargetExistsException
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap

/**
 * File access of the torrent library in folders this app can write only through a SAF grant
 * (private-docs/docs/torrent-android-saf.md). The library (`xt_android_fs.cpp`) overrides libc's file calls
 * inside itself; a path inside a folder [route]d here comes back to the upcalls below, which do it through the
 * grant ([SafFolder]'s entry operations). Every other path goes straight to libc.
 *
 * The library keeps the POSIX rules (EISDIR, O_EXCL, EXDEV between routed and other folders, one create at a
 * time per parent folder); each upcall returns 0 or a descriptor, or `-errno`. They run on libtorrent's disk
 * threads: no UI, no locks shared with the UI or `DownloadManager`.
 */
object TorrentFs {
    private const val TAG = "XdmTorrentFs"
    private val MODES = arrayOf("r", "rw", "rwt")

    @Volatile
    private var storage: AndroidStorage? = null

    /** Whether the library took the upcalls; without them no folder can be routed. */
    @Volatile
    var installed = false
        private set

    private val routes: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Hooks the library up. Call once after loading it, on a thread Java started (the app's class loader). */
    fun init(storage: AndroidStorage): Boolean {
        this.storage = storage
        installed = runCatching { install() == 0 }.onFailure { Log.e(TAG, "install failed", it) }.getOrDefault(false)
        return installed
    }

    /** Routes [folder] (an absolute path) and everything below it through its SAF grant. Routes are kept. */
    fun route(folder: String): Boolean {
        if (!installed) return false
        if (folder in routes) return true
        val ok = route(folder.toByteArray(Charsets.UTF_8)) == 0
        if (ok && routes.add(folder)) Log.i(TAG, "Torrent files in $folder go through its SAF grant")
        return ok
    }

    fun isRouted(folder: String): Boolean = folder in routes

    @JvmStatic
    private external fun install(): Int

    @JvmStatic
    private external fun route(folder: ByteArray): Int

    // ---- upcalls from the library (names and signatures are looked up by install()) ------------------------

    @JvmStatic
    fun open(path: ByteArray, mode: Int, create: Boolean): Int =
        call("open ${MODES[mode]}${if (create) " create" else ""}", path) { entry(path).entryOpen(MODES[mode], create) }

    /** `[0 or -errno, isDir 0/1, size, last modified ms]`. */
    @JvmStatic
    fun stat(path: ByteArray): LongArray = try {
        val s = entry(path).entryStat()
        longArrayOf(0, s[0], s[1], s[2])
    } catch (e: Exception) {
        longArrayOf(-errno(e).toLong(), 0, 0, 0)
    }.also { if (verbose()) Log.v(TAG, "stat ${String(path, Charsets.UTF_8)}: ${it.joinToString()}") }

    @JvmStatic
    fun mkdir(path: ByteArray): Int = call("mkdir", path) {
        entry(path).entryMkdir()
        0
    }

    @JvmStatic
    fun rename(from: ByteArray, to: ByteArray): Int = call("rename to ${String(to, Charsets.UTF_8)}", from) {
        // A target no grant covers can't be reached in place: EXDEV makes libtorrent copy.
        val target = runCatching { entry(to) }.getOrNull() ?: throw ErrnoException("saf", OsConstants.EXDEV)
        entry(from).entryRename(target)
        0
    }

    @JvmStatic
    fun remove(path: ByteArray, isDir: Boolean): Int = call(if (isDir) "remove folder" else "remove", path) {
        entry(path).entryRemove(isDir)
        0
    }

    private fun entry(path: ByteArray): SafFolder {
        val p = normalize(String(path, Charsets.UTF_8))
        return storage?.safFolderFor(p) ?: throw ErrnoException("saf", OsConstants.EACCES) // grant gone
    }

    /** As POSIX reads a path: repeated and trailing slashes and `.` parts mean nothing (libtorrent passes `dir/`). */
    internal fun normalize(path: String): String {
        val parts = path.split('/').filter { it.isNotEmpty() && it != "." }
        return "/" + parts.joinToString("/")
    }

    private inline fun call(what: String, path: ByteArray, op: () -> Int): Int {
        val rc = try {
            op()
        } catch (e: Exception) {
            if (verbose()) Log.v(TAG, "$what ${String(path, Charsets.UTF_8)}", e)
            -errno(e)
        }
        if (verbose()) Log.v(TAG, "$what ${String(path, Charsets.UTF_8)}: $rc")
        return rc
    }

    /** Every upcall in the log: `adb shell setprop log.tag.XdmTorrentFs VERBOSE`. */
    private fun verbose() = Log.isLoggable(TAG, Log.VERBOSE)

    private fun errno(e: Exception): Int = when (e) {
        is ErrnoException -> e.errno
        is TargetExistsException -> OsConstants.EEXIST
        is FileNotFoundException -> OsConstants.ENOENT
        is SecurityException -> OsConstants.EACCES // grant revoked, card swapped
        is IllegalArgumentException -> OsConstants.ENOENT // the provider's answer for a missing document
        else -> {
            Log.w(TAG, "SAF call failed", e)
            OsConstants.EIO
        }
    }
}
