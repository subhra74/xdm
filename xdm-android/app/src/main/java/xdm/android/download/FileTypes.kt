// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.content.Context
import xdm.android.R
import xdm.manager.DownloadCategory

/** File-type icons and category names, the same groups as the desktop's. */
object FileTypes {
    private val ICONS: Map<String, Int> = buildMap {
        fun put(icon: Int, vararg exts: String) = exts.forEach { put(it, icon) }
        put(R.drawable.ic_file_video, "mp4", "mkv", "webm", "avi", "ts", "mov", "m4v", "wmv", "flv", "mpg", "mpeg", "3gp", "ogv")
        put(R.drawable.ic_file_music, "mp3", "aac", "wav", "ac3", "m4a", "flac", "ogg", "oga", "opus", "wma")
        put(R.drawable.ic_file_archive, "zip", "rar", "7z", "gz", "tar", "tgz", "tz", "bz2", "xz", "zst", "cab")
        put(R.drawable.ic_file_document, "pdf", "doc", "docx", "ppt", "pptx", "xls", "xlsx", "odt", "odf", "ods", "odp", "rtf", "txt", "epub")
        put(R.drawable.ic_file_app, "apk", "xapk", "apks", "exe", "msi", "msix", "deb", "dmg", "rpm", "iso", "pkg", "sh", "py", "appimage", "jar", "img")
        put(R.drawable.ic_file_image, "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "avif", "svg")
    }

    /** The icon for a file of this name, from its extension; a plain file when it is unknown. */
    fun icon(fileName: String): Int = ICONS[fileName.substringAfterLast('.', "").lowercase()] ?: R.drawable.ic_file

    /** A category's icon: its file type's for the built-ins, a folder for one the user made or None. */
    fun categoryIcon(category: DownloadCategory?): Int = when (category?.id) {
        "CAT_DOCUMENTS" -> R.drawable.ic_file_document
        "CAT_COMPRESSED" -> R.drawable.ic_file_archive
        "CAT_MUSIC" -> R.drawable.ic_file_music
        "CAT_VIDEOS" -> R.drawable.ic_file_video
        "CAT_PROGRAMS" -> R.drawable.ic_file_app
        else -> R.drawable.ic_folder
    }

    /** A category's name in the UI language (built-ins), or as the user named it; null is None. */
    fun categoryName(context: Context, category: DownloadCategory?): String {
        val res = when (category?.id) {
            null -> return context.getString(R.string.category_none)
            "CAT_DOCUMENTS" -> R.string.category_documents
            "CAT_COMPRESSED" -> R.string.category_compressed
            "CAT_MUSIC" -> R.string.category_music
            "CAT_VIDEOS" -> R.string.category_video
            "CAT_PROGRAMS" -> R.string.category_programs
            else -> return category.name
        }
        return context.getString(res)
    }
}
