// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core.downloaders

/** Whether a running download can be watched before it is finished ([DownloaderTask.preview]). */
sealed class PreviewStatus {
    class Ready(val source: PreviewSource) : PreviewStatus()

    /** Not now: nothing is known about the file yet, or the download is stopped or being finished. */
    object NotReady : PreviewStatus()

    /** Never for this download: its size is unknown, or no player could read its parts while they arrive. */
    object Unsupported : PreviewStatus()
}

/** What a local server needs to play a download that is still running. Every member may be called from any thread. */
sealed interface PreviewSource {
    /** The download stopped, failed or is being finished: nothing more will become readable here. */
    val ended: Boolean
}

/** A download written into one file. */
interface FilePreview : PreviewSource {
    /** The part file. It has its full [size] from the start, so its length says nothing about what is in it. */
    val path: String
    val size: Long

    /** How many bytes from the start of the file are written, without a gap. Takes no lock. */
    fun readyBytes(): Long
}

/** A download made of segments (HLS, DASH), offered as HLS playlists that grow as segments finish. */
interface SegmentPreview : PreviewSource {
    /**
     * The playlist [name] ([ENTRY] or one it refers to); null when there is none, or nothing to play yet. The first
     * reading of one that a newly read [ENTRY] refers to gives only its beginning, where the player then starts.
     */
    fun playlist(name: String): String?

    /** The finished segment a playlist names `seg/<name>`. */
    fun segment(name: String): SegmentFile?

    /** The AES-128 key a playlist names `key/<index>`. */
    fun key(index: Int): ByteArray?

    /** The media of a segment starts [offset] bytes into the file at [path]. */
    class SegmentFile(val path: String, val offset: Long)

    companion object {
        const val ENTRY = "index.m3u8"
    }
}
