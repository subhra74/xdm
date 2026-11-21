// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import xdm.manager.DbRecord
import xdm.core.downloaders.DownloadType
import xdm.manager.RecordStatus

class TestNotificationProgress {
    private fun record(size: Long, progress: Int, type: DownloadType = DownloadType.Http) = DbRecord(
        id = 1, size = size, downloaded = size * progress / 100, progress = progress, date = 0, fileName = "f",
        eta = 0, speed = 0f, selected = false, status = RecordStatus.DOWNLOADING, downloadType = type,
    )

    @Test
    fun nothingStartedIsIndeterminate() {
        assertNull(Notifications.combinedProgress(emptyList()), "no downloads")
        assertNull(Notifications.combinedProgress(listOf(record(0, 0))), "probing, no size and no progress")
    }

    @Test
    fun streamWithoutSizeUsesItsPercentage() {
        assertEquals(400, Notifications.combinedProgress(listOf(record(0, 40))), "HLS at 40% with no byte size")
    }

    @Test
    fun sizedDownloadsAreWeightedBySize() {
        // 100 MB at 100% and 300 MB at 0%: a quarter of the bytes.
        assertEquals(250, Notifications.combinedProgress(listOf(record(100, 100), record(300, 0))), "byte-weighted")
    }

    @Test
    fun mixedWithStreamDoesNotFillTheBar() {
        // An HTTP file at 50% and a stream at 10%: the old byte sum read this as full.
        assertEquals(300, Notifications.combinedProgress(listOf(record(1000, 50), record(0, 10))), "plain average")
    }

    @Test
    fun startedSizedDownloadAtZeroShowsZero() {
        assertEquals(0, Notifications.combinedProgress(listOf(record(1000, 0))), "size known, nothing yet")
    }
}
