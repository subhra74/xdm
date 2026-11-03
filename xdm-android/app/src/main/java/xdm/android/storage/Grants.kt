// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.storage

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract

/**
 * The folder trees the user granted through the system picker (`OPEN_DOCUMENT_TREE`). Android keeps
 * them (`takePersistableUriPermission`, at most 128, 512 on 11+), so the list is read from
 * `persistedUriPermissions` each time rather than stored: a grant lost to "clear data" or a reformatted
 * card is gone from it, and XDM then asks again instead of failing silently.
 */
class Grants(private val resolver: ContentResolver) {
    /** A tree the user granted, with its document id on the external storage provider when it has one. */
    class Tree(val uri: Uri, val docId: String) {
        val isExternalStorage: Boolean get() = uri.authority == DocIds.EXTERNAL_STORAGE_AUTHORITY
    }

    @Volatile
    private var cached: List<Tree>? = null

    fun trees(): List<Tree> = cached ?: load().also { cached = it }

    private fun load(): List<Tree> = resolver.persistedUriPermissions
        .filter { it.isWritePermission && DocumentsContract.isTreeUri(it.uri) }
        .mapNotNull { p -> runCatching { Tree(p.uri, DocumentsContract.getTreeDocumentId(p.uri)) }.getOrNull() }

    /** Keeps the grant from a picker result. */
    fun take(treeUri: Uri) {
        resolver.takePersistableUriPermission(
            treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        cached = null
    }

    fun release(treeUri: Uri) {
        runCatching {
            resolver.releasePersistableUriPermission(
                treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        cached = null
    }

    /** Re-reads the list, after a grant may have been lost (the app came back to the foreground). */
    fun refresh() {
        cached = null
    }

    /**
     * The narrowest granted tree on the external storage provider that holds [docId], so one grant
     * covers every sub-folder of it.
     */
    fun covering(docId: String): Tree? = trees()
        .filter { it.isExternalStorage && DocIds.isWithin(it.docId, docId) }
        .maxByOrNull { it.docId.length }
}
