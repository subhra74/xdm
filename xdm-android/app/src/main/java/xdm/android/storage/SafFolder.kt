// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.storage

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import xdm.core.storage.PositionalOutput
import xdm.core.storage.RandomAccessOutput
import xdm.core.storage.StorageFolder
import xdm.core.storage.TargetExistsException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * A folder inside a granted SAF tree: [tree] plus the path [rel] below it (`""` for the tree itself).
 * Its location is `<tree uri>#<rel>`; tree URIs are percent-encoded, so the first `#` separates them.
 *
 * On the external storage provider (phone storage, SD cards, USB drives) a child's document id is the
 * parent's plus `/name`, so lookups need no listing; other providers are walked by display name.
 * Files are written through one `openFileDescriptor("rw")` each: local providers back it with a real
 * file, so positional writes, seeks and `ftruncate` work on it.
 */
class SafFolder(
    private val resolver: ContentResolver,
    val tree: Grants.Tree,
    val rel: String,
) : StorageFolder {
    override val location: String get() = "${tree.uri}#$rel"
    override val localPath: String? get() = null

    override fun child(name: String): StorageFolder = SafFolder(resolver, tree, if (rel.isEmpty()) name else "$rel/$name")

    private val name: String get() = rel.substringAfterLast('/')
    private val parent: SafFolder? get() = if (rel.isEmpty()) null else SafFolder(resolver, tree, rel.substringBeforeLast('/', ""))

    /** This folder's document id, or null when it does not exist (other providers only). */
    private fun docId(): String? {
        if (tree.isExternalStorage) return join(tree.docId, rel)
        if (rel.isEmpty()) return tree.docId
        var id = tree.docId
        for (segment in rel.split('/')) id = findChild(id, segment)?.id ?: return null
        return id
    }

    private fun join(base: String, rel: String): String = when {
        rel.isEmpty() -> base
        base.endsWith(":") -> base + rel
        else -> "$base/$rel"
    }

    private fun uri(docId: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree.uri, docId)

    private class Doc(val id: String, val name: String, val mime: String?, val size: Long) {
        val isDir: Boolean get() = mime == Document.MIME_TYPE_DIR
    }

    private val columns = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE,
    )

    private fun doc(docId: String): Doc? = try {
        resolver.query(uri(docId), columns, null, null, null)?.use { c ->
            if (c.moveToFirst()) Doc(c.getString(0), c.getString(1), c.getString(2), if (c.isNull(3)) -1 else c.getLong(3))
            else null
        }
    } catch (e: Exception) {
        // The provider throws (FileNotFoundException, IllegalArgumentException) for a missing document.
        null
    }

    private fun children(docId: String): List<Doc> = try {
        resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree.uri, docId), columns, null, null, null)
            ?.use { c ->
                val list = ArrayList<Doc>(c.count)
                while (c.moveToNext()) {
                    list.add(Doc(c.getString(0), c.getString(1), c.getString(2), if (c.isNull(3)) -1 else c.getLong(3)))
                }
                list
            } ?: emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    private fun findChild(folderId: String, childName: String): Doc? =
        if (tree.isExternalStorage) doc(join(folderId, childName)) else children(folderId).firstOrNull { it.name == childName }

    private fun fileDoc(childName: String): Doc? = docId()?.let { findChild(it, childName) }

    override fun exists(): Boolean = docId()?.let { doc(it) }?.isDir == true

    /** The document URI of file [name], for Open and Share; null when there is no such file. */
    fun documentUri(name: String): Uri? = fileDoc(name)?.let { uri(it.id) }

    /** This folder's own document URI, or null when it does not exist. */
    fun folderUri(): Uri? = docId()?.let { uri(it) }

    override fun create(): Boolean {
        if (exists()) return true
        val parent = parent ?: return false
        if (!parent.create()) return false
        val parentId = parent.docId() ?: return false
        try {
            DocumentsContract.createDocument(resolver, uri(parentId), Document.MIME_TYPE_DIR, name)
        } catch (e: Exception) {
            return exists()
        }
        return exists()
    }

    override fun length(name: String): Long = fileDoc(name)?.takeUnless { it.isDir }?.size ?: -1

    override fun exists(name: String): Boolean = fileDoc(name) != null

    /** Creates the empty file [name]; a provider that had to pick another name means it is taken. */
    private fun createFile(name: String): Doc {
        val folderId = docId() ?: throw FileNotFoundException(location)
        val created = DocumentsContract.createDocument(resolver, uri(folderId), "application/octet-stream", name)
            ?: throw IOException("Could not create $name in $location")
        val doc = doc(DocumentsContract.getDocumentId(created)) ?: throw IOException("Created $name vanished")
        if (doc.name != name) {
            runCatching { DocumentsContract.deleteDocument(resolver, created) }
            throw TargetExistsException(name)
        }
        return doc
    }

    private fun openFd(name: String, create: Boolean): ParcelFileDescriptor {
        val doc = fileDoc(name)?.takeUnless { it.isDir }
            ?: if (create) createFile(name) else throw FileNotFoundException("$location :: $name")
        return resolver.openFileDescriptor(uri(doc.id), "rw") ?: throw IOException("No descriptor for $name")
    }

    override fun open(name: String, create: Boolean): RandomAccessOutput = SafOutput(openFd(name, create))

    /** Known only for the external storage provider, whose document ids name the volume. */
    override fun fillsGaps(): Boolean = tree.isExternalStorage && MountTable.fillsGapsForDocId(tree.docId)

    override fun openPositional(name: String, create: Boolean, length: Long?): PositionalOutput {
        val fd = openFd(name, create || length != null)
        val stream = ParcelFileDescriptor.AutoCloseOutputStream(fd)
        try {
            if (length != null && stream.channel.size() != length) Os.ftruncate(fd.fileDescriptor, length)
            return ChannelPositionalOutput(stream.channel, fd.fileDescriptor, stream)
        } catch (e: ErrnoException) {
            stream.close()
            throw e.rethrowAsIOException()
        }
    }

    override fun openRead(name: String): InputStream {
        val doc = fileDoc(name) ?: throw FileNotFoundException("$location :: $name")
        return resolver.openInputStream(uri(doc.id)) ?: throw IOException("No stream for $name")
    }

    override fun delete(name: String): Boolean {
        val doc = fileDoc(name) ?: return true
        runCatching { DocumentsContract.deleteDocument(resolver, uri(doc.id)) }
        return fileDoc(name) == null
    }

    /**
     * `renameDocument` is not atomic and never replaces, so an existing target is deleted first when
     * [replace]. The provider may pick another name for a clash: the rename is then undone and the
     * name reported as taken.
     */
    override fun rename(from: String, to: String, replace: Boolean) {
        val source = fileDoc(from) ?: throw FileNotFoundException("$location :: $from")
        if (fileDoc(to) != null) {
            if (!replace) throw TargetExistsException(to)
            if (!delete(to)) throw IOException("Could not replace $to in $location")
        }
        val renamed = DocumentsContract.renameDocument(resolver, uri(source.id), to) ?: uri(source.id)
        val result = doc(DocumentsContract.getDocumentId(renamed))
        if (result?.name != to) {
            runCatching { DocumentsContract.renameDocument(resolver, renamed, from) }
            throw TargetExistsException(to)
        }
    }

    override fun listFiles(): List<String> = docId()?.let { id -> children(id).filterNot { it.isDir }.map { it.name } }
        ?: emptyList()

    override fun deleteIfEmpty() {
        if (rel.isEmpty()) return
        val id = docId() ?: return
        if (children(id).isEmpty()) runCatching { DocumentsContract.deleteDocument(resolver, uri(id)) }
    }

    /** The tree root's free bytes, from the provider's roots (external storage provider only). */
    override fun usableSpace(): Long {
        if (!tree.isExternalStorage) return -1
        val rootId = tree.docId.substringBefore(':')
        return try {
            resolver.query(
                DocumentsContract.buildRootsUri(DocIds.EXTERNAL_STORAGE_AUTHORITY),
                arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID, DocumentsContract.Root.COLUMN_AVAILABLE_BYTES),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) if (c.getString(0) == rootId && !c.isNull(1)) return c.getLong(1)
                -1L
            } ?: -1
        } catch (e: Exception) {
            -1
        }
    }

    override fun force(name: String) {
        openFd(name, create = false).use {
            try {
                Os.fsync(it.fileDescriptor)
            } catch (e: ErrnoException) {
                throw e.rethrowAsIOException()
            }
        }
    }

    // ---- this location as one entry, file or folder: the torrent library's file calls (TorrentFs) ----------
    // External storage provider only: there a document id follows from the path, so a missing entry has one
    // too, and each call is one provider query. Errors are exceptions; TorrentFs turns them into errno values.

    private fun entryId(): String {
        if (!tree.isExternalStorage) throw ErrnoException("saf", OsConstants.ENOTSUP)
        return join(tree.docId, rel)
    }

    /** The parent's document id; the granted folder itself has none we may write in. */
    private fun parentId(): String = parent?.entryId() ?: throw ErrnoException("saf", OsConstants.EACCES)

    /** `[isDir 0/1, size, last modified ms]`; FileNotFoundException when missing. */
    fun entryStat(): LongArray {
        val c = resolver.query(uri(entryId()), STAT_COLUMNS, null, null, null) ?: throw FileNotFoundException(location)
        c.use {
            if (!it.moveToFirst()) throw FileNotFoundException(location)
            val dir = it.getString(0) == Document.MIME_TYPE_DIR
            val size = if (dir || it.isNull(1)) 0L else it.getLong(1)
            return longArrayOf(if (dir) 1 else 0, size, if (it.isNull(2)) 0L else it.getLong(2))
        }
    }

    /**
     * Opens the file with [mode] (`r`, `rw`, `rwt`) and returns its descriptor, detached: the caller owns it.
     * [create]: the file is new (the caller checked under its per-folder lock). A provider that had to pick
     * another name means another app took ours meanwhile: that copy is deleted and ours opened.
     */
    fun entryOpen(mode: String, create: Boolean): Int {
        val id = entryId()
        if (create) {
            val made = createEntry("application/octet-stream")
            if (DocumentsContract.getDocumentId(made) != id) runCatching { DocumentsContract.deleteDocument(resolver, made) }
        }
        val fd = resolver.openFileDescriptor(uri(id), mode) ?: throw IOException("No descriptor for $location")
        return fd.detachFd()
    }

    /** Creates this folder (its parent exists). A provider that picked another name means it is taken. */
    fun entryMkdir() {
        val id = entryId()
        val made = createEntry(Document.MIME_TYPE_DIR)
        if (DocumentsContract.getDocumentId(made) != id) {
            runCatching { DocumentsContract.deleteDocument(resolver, made) }
            throw TargetExistsException(location)
        }
    }

    /**
     * Creates this entry in its parent. A missing parent is FileNotFoundException (ENOENT), which is what makes
     * libtorrent create the folders and try again: Android 7 answers null there, later versions throw.
     */
    private fun createEntry(mime: String): Uri {
        val made = try {
            DocumentsContract.createDocument(resolver, uri(parentId()), mime, name)
        } catch (e: FileNotFoundException) {
            null
        }
        if (made != null) return made
        val parentExists = try {
            parent?.entryStat()?.get(0) == 1L
        } catch (e: FileNotFoundException) {
            false
        }
        if (!parentExists) throw FileNotFoundException("No folder ${parent?.location}")
        throw IOException("Could not create $location")
    }

    /**
     * Deletes the file, or the folder only when it is empty (ENOTEMPTY otherwise: `deleteDocument` on a folder
     * deletes everything in it, and libtorrent removes every parent folder of a torrent's files).
     */
    fun entryRemove(isDir: Boolean) {
        if (rel.isEmpty()) throw ErrnoException("saf", OsConstants.EBUSY) // never the granted folder itself
        val id = entryId()
        if (isDir && childCount(id) > 0) throw ErrnoException("saf", OsConstants.ENOTEMPTY)
        if (!DocumentsContract.deleteDocument(resolver, uri(id))) throw IOException("Could not delete $location")
    }

    /** Children of [id]; throws rather than answering 0 when the provider can't list them. */
    private fun childCount(id: String): Int =
        resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree.uri, id), arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)
            ?.use { it.count } ?: throw IOException("Could not list $location")

    /**
     * Renames or moves this file to [to] as POSIX `rename` does: an existing file there is replaced. EXDEV when
     * SAF can't do it in place (another grant or volume, or a provider without move), so libtorrent copies;
     * never EACCES, which would fail libtorrent's move instead.
     */
    fun entryRename(to: SafFolder) {
        val id = entryId()
        val toId = runCatching { to.entryId() }.getOrNull() ?: throw ErrnoException("saf", OsConstants.EXDEV)
        if (to.tree.uri != tree.uri || id.substringBefore(':') != toId.substringBefore(':')) {
            throw ErrnoException("saf", OsConstants.EXDEV)
        }
        if (rel.isEmpty() || to.rel.isEmpty()) throw ErrnoException("saf", OsConstants.EBUSY)
        if (id == toId) return
        val existing = try {
            to.entryStat()
        } catch (e: FileNotFoundException) {
            null
        }
        if (existing != null) {
            if (existing[0] == 1L) throw ErrnoException("saf", OsConstants.EISDIR)
            to.entryRemove(false)
        }
        var moved = uri(id)
        val fromParent = parentId()
        val toParent = to.parentId()
        if (fromParent != toParent) {
            moved = try {
                DocumentsContract.moveDocument(resolver, moved, uri(fromParent), uri(toParent))
            } catch (e: UnsupportedOperationException) {
                null
            } ?: throw ErrnoException("saf", OsConstants.EXDEV)
        }
        if (name != to.name) moved = DocumentsContract.renameDocument(resolver, moved, to.name) ?: moved
        if (DocumentsContract.getDocumentId(moved) != toId) throw TargetExistsException(to.location)
    }

    override fun equals(other: Any?) = other is SafFolder && other.location == location
    override fun hashCode() = location.hashCode()
    override fun toString() = location

    companion object {
        private val STAT_COLUMNS = arrayOf(Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)

        /** Parses a location written by [location]; null when it is not one of ours or its grant is gone. */
        fun parse(resolver: ContentResolver, grants: Grants, location: String): SafFolder? {
            val hash = location.indexOf('#')
            val treeUri = Uri.parse(if (hash < 0) location else location.substring(0, hash))
            val rel = if (hash < 0) "" else location.substring(hash + 1)
            val tree = grants.trees().firstOrNull { it.uri == treeUri }
                ?: runCatching { Grants.Tree(treeUri, DocumentsContract.getTreeDocumentId(treeUri)) }.getOrNull()
                ?: return null
            return SafFolder(resolver, tree, rel)
        }
    }
}

/** A SAF document opened "rw": one descriptor, a channel on it for seeks and writes, `ftruncate` for size. */
private class SafOutput(private val fd: ParcelFileDescriptor) : RandomAccessOutput {
    private val stream = ParcelFileDescriptor.AutoCloseOutputStream(fd)
    private val channel = stream.channel

    override fun write(b: ByteArray, off: Int, len: Int) {
        val buf = ByteBuffer.wrap(b, off, len)
        while (buf.hasRemaining()) channel.write(buf)
    }

    override fun seek(position: Long) {
        channel.position(position)
    }

    override fun position(): Long = channel.position()
    override fun length(): Long = channel.size()

    override fun setLength(length: Long) = try {
        Os.ftruncate(fd.fileDescriptor, length)
    } catch (e: ErrnoException) {
        throw e.rethrowAsIOException()
    }

    override fun force() = try {
        Os.fsync(fd.fileDescriptor)
    } catch (e: ErrnoException) {
        throw e.rethrowAsIOException()
    }

    override fun close() = stream.close()
}
