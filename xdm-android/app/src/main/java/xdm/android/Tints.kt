// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android

import xdm.android.download.FileTypes

/** A pale fill and the dark mark drawn on it, as colour resources. */
class Tint(val background: Int, val foreground: Int)

/** The tinted circles and tiles: one colour pair per file type, reused for the home page shortcuts. */
object Tints {
    private val VIDEO = Tint(R.color.type_video_bg, R.color.type_video_fg)
    private val MUSIC = Tint(R.color.type_music_bg, R.color.type_music_fg)
    private val ARCHIVE = Tint(R.color.type_archive_bg, R.color.type_archive_fg)
    private val DOCUMENT = Tint(R.color.type_document_bg, R.color.type_document_fg)
    private val APP = Tint(R.color.type_app_bg, R.color.type_app_fg)
    private val IMAGE = Tint(R.color.type_image_bg, R.color.type_image_fg)
    private val OTHER = Tint(R.color.type_other_bg, R.color.type_other_fg)
    private val PALETTE = listOf(APP, MUSIC, IMAGE, VIDEO, ARCHIVE, DOCUMENT)

    /** By the same groups as [FileTypes.icon]. */
    fun forFile(fileName: String): Tint = when (FileTypes.icon(fileName)) {
        R.drawable.ic_file_video -> VIDEO
        R.drawable.ic_file_music -> MUSIC
        R.drawable.ic_file_archive -> ARCHIVE
        R.drawable.ic_file_document -> DOCUMENT
        R.drawable.ic_file_app -> APP
        R.drawable.ic_file_image -> IMAGE
        else -> OTHER
    }

    /** A colour that stays with [key] (a shortcut keeps its colour as others come and go). */
    fun forKey(key: String): Tint = PALETTE[Math.floorMod(key.hashCode(), PALETTE.size)]
}
