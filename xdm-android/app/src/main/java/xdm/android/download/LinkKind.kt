// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.webkit.MimeTypeMap
import java.util.Locale

/**
 * Whether a link handed to XDM is a file to download or a web page. A page goes to XDM's browser, where
 * the page's own download (or its videos) is caught: downloading it would only save its HTML, which
 * shows nothing useful when opened on its own.
 */
object LinkKind {
    /** Whether [url] is a file to download: the sender says what type it is, or its name ends in one. */
    fun namesFile(url: String, type: String?): Boolean {
        if (type != null && !type.startsWith("text/html")) return true
        val ext = MimeTypeMap.getFileExtensionFromUrl(url).lowercase(Locale.ROOT)
        if (ext.isEmpty()) return false
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: return ext !in PAGE_EXTENSIONS
        return !mime.startsWith("text/html") && mime != "application/xhtml+xml"
    }

    /** Extensions of pages, not files, that the platform has no type for. */
    private val PAGE_EXTENSIONS = setOf("php", "asp", "aspx", "jsp", "cgi", "do", "action")
}
