// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.manager.torrent

import xdm.manager.RecordStatus

/** What Add torrent offers for a torrent already in the list (one session holds an info-hash once). */
enum class DuplicateAction {
    /** Running, seeding or waiting in the queue: open its progress window. */
    SHOW,
    /** Paused or failed: resume that entry (libtorrent re-checks what is on disk). */
    RESUME,
    /** Finished with its files on disk: seed it. */
    SEED,
    /** Finished but its files are gone: drop the old entry and add this one. */
    DOWNLOAD_AGAIN;

    companion object {
        fun of(status: RecordStatus, seeding: Boolean, filesPresent: Boolean): DuplicateAction = when {
            seeding -> SHOW
            status == RecordStatus.FINISHED -> if (filesPresent) SEED else DOWNLOAD_AGAIN
            status == RecordStatus.PAUSED || status == RecordStatus.ERROR -> RESUME
            else -> SHOW
        }
    }
}
