// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.storage

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import xdm.core.storage.CrossDeviceException
import xdm.core.storage.PlatformFileOps
import xdm.core.storage.PositionalOutput
import xdm.core.storage.TargetExistsException
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * [PlatformFileOps] on `android.system.Os`, for every API level: Android 7 has no `java.nio.file`
 * (private-docs/docs/android-legacy-io.md §4).
 */
object AndroidFileOps : PlatformFileOps {
    private const val TAG = "XdmStorage"

    override fun moveAtomic(src: File, dst: File, replace: Boolean) {
        if (!replace && dst.exists()) throw TargetExistsException(dst.path)
        try {
            Os.rename(src.path, dst.path)
        } catch (e: ErrnoException) {
            throw translate(e, src, dst, replace)
        }
    }

    /** Within one folder `rename(2)` is atomic, so the same as [moveAtomic]. */
    override fun rename(src: File, dst: File, replace: Boolean) = moveAtomic(src, dst, replace)

    /**
     * EXDEV is a cross-device move. On Android 11+ a name another app holds is invisible to `exists`, and the
     * rename onto it is refused (EEXIST, or EACCES/EPERM from the media provider's FUSE daemon): with our own
     * source still there, that means the name is taken, not that the folder is closed to us.
     */
    private fun translate(e: ErrnoException, src: File, dst: File, replace: Boolean): IOException = when {
        e.errno == OsConstants.EXDEV -> CrossDeviceException(src.path, dst.path).apply { initCause(e) }
        !replace && e.errno in TAKEN_ERRNOS && src.exists() && !dst.exists() ->
            TargetExistsException(dst.path).apply { initCause(e) }
        else -> e.rethrowAsIOException()
    }

    private val TAKEN_ERRNOS = setOf(OsConstants.EEXIST, OsConstants.EACCES, OsConstants.EPERM)

    override fun forceDirectory(dir: File) {
        val fd = open(dir.path, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(fd)
        } catch (e: ErrnoException) {
            throw e.rethrowAsIOException()
        } finally {
            close(fd)
        }
    }

    override fun createOwnerOnly(file: File) {
        close(open(file.path, OsConstants.O_CREAT or OsConstants.O_TRUNC or OsConstants.O_WRONLY, "600".toInt(8)))
    }

    override fun restrictToOwner(file: File) {
        try {
            Os.chmod(file.path, if (file.isDirectory) "700".toInt(8) else "600".toInt(8))
        } catch (e: ErrnoException) {
            Log.w(TAG, "Unable to restrict $file to its owner", e)
        }
    }

    override fun fillsGaps(dir: File): Boolean = MountTable.fillsGaps(dir.absolutePath)

    /**
     * Creates [file] and sets its length with `ftruncate`, which leaves a hole on ext4, f2fs and the FUSE
     * mounts in front of them. On FAT32/exFAT cards (kernels before 6.8 for exFAT) it writes zeros over the
     * whole length inside the call; a large download there is filled in steps instead (see `fillsGaps`).
     * Best effort, as the interface says.
     */
    override fun createSparse(file: File, length: Long) {
        if (file.exists()) return
        try {
            val fd = Os.open(file.path, OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY, "600".toInt(8))
            try {
                if (length > 0) Os.ftruncate(fd, length)
            } finally {
                close(fd)
            }
        } catch (e: ErrnoException) {
            Log.i(TAG, "Could not create $file sized $length: $e")
        }
    }

    override fun deleteTree(dir: File): Result<Unit> = runCatching { deleteRecursively(dir) }

    private fun deleteRecursively(f: File) {
        val isLink = try {
            OsConstants.S_ISLNK(Os.lstat(f.path).st_mode)
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENOENT) return
            throw e.rethrowAsIOException()
        }
        // A symbolic link is unlinked, never followed into.
        if (!isLink && f.isDirectory) f.listFiles()?.forEach { deleteRecursively(it) }
        if (!f.delete() && f.exists()) Log.w(TAG, "Could not delete $f")
    }

    /** One channel that every chunk writes through at its own offsets (`pwrite`), as the desktop does. */
    override fun openPositional(file: File, length: Long?): PositionalOutput {
        val raf = RandomAccessFile(file, "rw")
        try {
            if (length != null && raf.length() != length) Os.ftruncate(raf.fd, length)
            return ChannelPositionalOutput(raf.channel, raf.fd, raf)
        } catch (e: ErrnoException) {
            raf.close()
            throw e.rethrowAsIOException()
        } catch (e: IOException) {
            raf.close()
            throw e
        }
    }

    private fun open(path: String, flags: Int, mode: Int): FileDescriptor = try {
        Os.open(path, flags, mode)
    } catch (e: ErrnoException) {
        throw e.rethrowAsIOException()
    }

    private fun close(fd: FileDescriptor) {
        try {
            Os.close(fd)
        } catch (_: ErrnoException) {
        }
    }
}

/**
 * [PositionalOutput] over one [FileChannel]: `FileChannel.write(buffer, position)` is a `pwrite`, which
 * needs no shared file position, so chunks write in parallel. [owner] is closed with it (the
 * `RandomAccessFile` or the SAF descriptor the channel came from).
 */
internal class ChannelPositionalOutput(
    private val channel: FileChannel,
    private val fd: FileDescriptor,
    private val owner: java.io.Closeable,
) : PositionalOutput {
    override fun write(position: Long, b: ByteArray, off: Int, len: Int) = uninterrupted {
        val buf = ByteBuffer.wrap(b, off, len)
        var p = position
        while (buf.hasRemaining()) p += channel.write(buf, p)
    }

    override fun length(): Long = uninterrupted { channel.size() }

    override fun force() = uninterrupted {
        try {
            Os.fsync(fd)
        } catch (e: ErrnoException) {
            throw e.rethrowAsIOException()
        }
    }

    override fun close() {
        try {
            channel.close()
        } finally {
            owner.close()
        }
    }

    /** An interrupt closes a `FileChannel` for every thread; the chunks share this one. */
    private inline fun <T> uninterrupted(io: () -> T): T {
        val interrupted = Thread.interrupted()
        try {
            return io()
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}

/** True when [e] (or a cause) is the kernel or provider saying this app may not touch the file. */
internal fun isPermissionError(e: Throwable): Boolean {
    var t: Throwable? = e
    while (t != null) {
        if (t is ErrnoException && (t.errno == OsConstants.EACCES || t.errno == OsConstants.EPERM)) return true
        if (t is SecurityException) return true
        val m = t.message
        // java.io reports errno only in the message: "open failed: EACCES (Permission denied)".
        if (m != null && (m.contains("EACCES (") || m.contains("EPERM ("))) return true
        t = t.cause
    }
    return false
}
