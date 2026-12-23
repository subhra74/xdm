// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xdm.core.downloaders.FilePreview
import xdm.core.downloaders.PreviewStatus
import xdm.core.downloaders.web.http.Chunk
import xdm.core.downloaders.web.http.ChunkStatus
import xdm.core.downloaders.web.http.HttpDownloaderTask
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Watching an HTTP download while it runs: what [HttpDownloaderTask.preview] gives, and "Download in order". */
class TestHttpInOrder : HttpDownloadTestBase() {
    private val mb = 1024 * 1024

    private fun chunk(offset: Long, length: Long, downloaded: Long) = Chunk(
        id = offset, offset = offset, length = AtomicLong(length), downloaded = AtomicLong(downloaded),
        status = AtomicReference(ChunkStatus.Downloading), fileHandle = AtomicReference(null), lastTakeOver = AtomicLong(0),
    )

    /** About 1.6 MB/s per connection. */
    private fun slow() = ConnPlan(throttleChunk = 32 * 1024, throttleSleepMs = 20)

    private fun HttpDownloaderTask.filePreview(): FilePreview? = (preview() as? PreviewStatus.Ready)?.source as? FilePreview

    @Test
    fun readyFromStart_stopsAtTheFirstGap() {
        fun ready(vararg c: Chunk) = HttpDownloaderTask.readyFromStart(c.toList())
        assertEquals(0, ready())
        assertEquals(40, ready(chunk(0, 100, 40), chunk(100, 100, 100)), "the first chunk is not finished")
        assertEquals(150, ready(chunk(100, 100, 50), chunk(0, 100, 100), chunk(200, 100, 100)), "in any order")
        assertEquals(0, ready(chunk(100, 100, 100)), "nothing at the start")
    }

    @Test
    fun window_followsTheSpeedWithinItsLimits() {
        assertEquals(2L * mb, HttpDownloaderTask.inOrderWindow(0f, 0))
        assertEquals(2L * mb, HttpDownloaderTask.inOrderWindow(1f * mb, 8))
        assertEquals(5L * mb, HttpDownloaderTask.inOrderWindow(10f * mb, 8))
        assertEquals(16L * mb, HttpDownloaderTask.inOrderWindow(500f * mb, 8))
    }

    @Test
    fun inOrder_connectionsFillTheFrontAndTheFileIsIntact() {
        val bytes = randomData(24 * mb, seed = 71)
        val ep = server.register("/movie", Endpoint(bytes, plan = { slow() }))
        val host = host()
        val task = newTask(71, "/movie", host, maxSegments = 4).apply { inOrder = true }
        task.start()

        assertTrue(waitFor(20_000) { (task.filePreview()?.readyBytes() ?: 0) > 8 * mb }, "the front never grew")
        val preview = task.filePreview()!!
        val ready = preview.readyBytes().toInt()
        assertEquals(bytes.size.toLong(), preview.size)
        val head = ByteArray(ready).also { RandomAccessFile(preview.path, "r").use { f -> f.readFully(it) } }
        assertArrayEquals(bytes.copyOf(ready), head, "every byte reported ready is written")
        // Four windows of 2 MB, plus what one more second downloads before the next split.
        assertTrue(task.downloadedBytes - ready < 12 * mb, "${task.downloadedBytes} downloaded, only $ready from the start")

        awaitSuccess(host, 60)
        assertChecksumMatches(host, bytes)
        assertTrue(ep.connCount.get() > 4, "windows were split off one after another")
        assertTrue(preview.ended, "the preview ends with the download")
        assertEquals(PreviewStatus.NotReady, task.preview())
    }

    @Test
    fun inOrder_turnedOnWhileRunning_keepsTheFileIntact() {
        val bytes = randomData(16 * mb, seed = 72)
        server.register("/later", Endpoint(bytes, plan = { slow() }))
        val host = host()
        val task = newTask(72, "/later", host, maxSegments = 4)
        task.start()
        assertTrue(waitFor(10_000) { task.downloadedBytes > 2 * mb })
        task.inOrder = true
        awaitSuccess(host, 60)
        assertChecksumMatches(host, bytes)
    }

    @Test
    fun unknownSize_cannotBePreviewed() {
        val bytes = randomData(2 * mb, seed = 73)
        server.register("/stream", Endpoint(bytes, resumeSupported = false, plan = { slow().copy(omitContentLength = true) }))
        val host = host()
        val task = newTask(73, "/stream", host, maxSegments = 4)
        assertEquals(PreviewStatus.NotReady, task.preview(), "nothing is known before the first reply")
        task.start()
        assertTrue(waitFor(5_000) { task.preview() == PreviewStatus.Unsupported }, "got ${task.preview()}")
        awaitSuccess(host)
    }
}
