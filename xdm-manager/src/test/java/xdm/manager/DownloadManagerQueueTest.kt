// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.manager

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import xdm.core.downloaders.DownloadError
import xdm.core.downloaders.DownloadType
import xdm.core.downloaders.HttpDownloadTaskInfo
import xdm.core.downloaders.DownloaderTask
import xdm.core.downloaders.TaskInfoDB
import xdm.core.downloaders.web.SegmentProgress
import xdm.core.downloaders.web.SlotProgress
import xdm.core.network.http.HttpAuth
import xdm.core.util.MovePhase
import java.io.File
import java.net.Proxy
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Queue order: [DownloadManager.moveQueued], [DownloadManager.downloadNext] and the places the list rows
 * show. One download runs at a time; its task never ends, so the rest stay queued.
 */
class DownloadManagerQueueTest {
    private lateinit var dir: File
    private lateinit var taskDB: TaskInfoDB
    private lateinit var store: MemoryStore
    private lateinit var dm: DownloadManager
    private val ui = RecordingUi()
    private val hooks = RecordingHooks()
    private val started = CopyOnWriteArrayList<Long>()

    @BeforeEach
    fun setup() {
        dir = Files.createTempDirectory("xdm-queue-test").toFile()
        taskDB = TaskInfoDB(dir.absolutePath)
        store = MemoryStore()
        val config = TestConfig(File(dir, "temp").absolutePath)
        EngineContext.host = object : EngineHost {
            override val config: EngineConfig = config
            override val ui: UiSink = this@DownloadManagerQueueTest.ui
            override val hooks: PlatformHooks = this@DownloadManagerQueueTest.hooks
            override val taskInfoDB: TaskInfoDB = taskDB
        }
        dm = DownloadManager(store, taskDB, dir.absolutePath, taskFactory = { _, id, _ ->
            object : DownloaderTask {
                override fun start() { started.add(id) }
                override fun resume() { started.add(id) }
                override fun stop() {}
                override fun deleteTemp() {}
            }
        })
    }

    @AfterEach
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun httpTask(id: Long) = HttpDownloadTaskInfo(
        id = id, url = "http://127.0.0.1:9/file", fileName = "f$id.bin", respectFileName = false, cookie = null,
        headers = null, origin = null, categoryId = null, targetFolder = dir.absolutePath,
        maxPiece = 0, authInfo = null, knownFileSize = null,
    )

    /** Download 1 runs; 2..[last] wait in that order. */
    private fun queueUp(last: Long) {
        for (id in 1L..last) dm.startHttpDownload(httpTask(id))
    }

    private fun order(): List<Long> =
        store.filter { dm.queuePosition(it.id) > 0 }.sortedBy { dm.queuePosition(it.id) }.map { it.id }

    @Test
    fun `waiting downloads are numbered in arrival order`() {
        queueUp(4)

        assertEquals(listOf<Long>(1), started, "one slot, so only the first runs")
        assertEquals(0, dm.queuePosition(1), "a running download has no place in the queue")
        assertEquals(listOf<Long>(2, 3, 4), order(), "the rest wait in arrival order")
        assertEquals(3, dm.queueLength(), "three waiting")
    }

    @Test
    fun `move up and down swap with the neighbour and stop at the ends`() {
        queueUp(4)

        dm.moveQueued(listOf(4), QueueMove.UP)
        assertEquals(listOf<Long>(2, 4, 3), order(), "4 passed 3")
        dm.moveQueued(listOf(2), QueueMove.UP)
        assertEquals(listOf<Long>(2, 4, 3), order(), "already first, nothing moves")
        dm.moveQueued(listOf(2), QueueMove.DOWN)
        assertEquals(listOf<Long>(4, 2, 3), order(), "2 dropped one place")
        dm.moveQueued(listOf(3), QueueMove.DOWN)
        assertEquals(listOf<Long>(4, 2, 3), order(), "already last, nothing moves")
    }

    @Test
    fun `several selected move as a block and keep their order`() {
        queueUp(6)

        dm.moveQueued(listOf(5, 3), QueueMove.UP)
        assertEquals(listOf<Long>(3, 2, 5, 4, 6), order(), "each went up one place")
        dm.moveQueued(listOf(3, 2), QueueMove.UP)
        assertEquals(listOf<Long>(3, 2, 5, 4, 6), order(), "a block at the front stays put")
        dm.moveQueued(listOf(2, 3), QueueMove.BOTTOM)
        assertEquals(listOf<Long>(5, 4, 6, 3, 2), order(), "to the end, in queue order")
        dm.moveQueued(listOf(6, 4), QueueMove.TOP)
        assertEquals(listOf<Long>(4, 6, 5, 3, 2), order(), "to the front, in queue order")
    }

    @Test
    fun `moves ignore running and unknown downloads and start nothing`() {
        queueUp(3)

        dm.moveQueued(listOf(1, 99), QueueMove.TOP)

        assertEquals(listOf<Long>(2, 3), order(), "queue unchanged")
        assertEquals(listOf<Long>(1), started, "nothing started")
    }

    @Test
    fun `download next puts a waiting download first`() {
        queueUp(4)

        dm.downloadNext(listOf(4))

        assertEquals(listOf<Long>(4, 2, 3), order(), "4 starts next")
        assertEquals(listOf<Long>(1), started, "the running download is not stopped for it")
    }

    @Test
    fun `download next queues a paused download at the front`() {
        queueUp(3)
        dm.startHttpDownload(httpTask(4), runNow = false)
        assertEquals(RecordStatus.PAUSED, store.getById(4)?.status, "added paused")

        dm.downloadNext(listOf(4))

        assertEquals(RecordStatus.READY, store.getById(4)?.status, "now waiting")
        assertEquals(listOf<Long>(4, 2, 3), order(), "and first in line")
    }

    @Test
    fun `pausing a waiting download renumbers the rest`() {
        queueUp(4)
        ui.updated.clear()

        dm.stopDownload(2)

        assertEquals(RecordStatus.PAUSED, store.getById(2)?.status, "paused")
        assertEquals(listOf<Long>(3, 4), order(), "3 and 4 moved up")
        assertTrue(ui.updated.containsAll(listOf<Long>(2, 3, 4)), "their rows were redrawn")
    }

    @Test
    fun `a move redraws only the rows whose place changed`() {
        queueUp(5)
        ui.updated.clear()

        dm.moveQueued(listOf(3), QueueMove.UP)

        assertEquals(setOf<Long>(2, 3), ui.updated.toSet(), "4 and 5 kept their places")
    }

    private class MemoryStore : DownloadStore {
        private val records = ArrayList<DbRecord>()
        val added = CopyOnWriteArrayList<Long>()

        @Synchronized
        override fun getById(id: Long): DbRecord? = records.firstOrNull { it.id == id }

        @Synchronized
        override fun filter(predicate: (DbRecord) -> Boolean): List<DbRecord> = records.filter(predicate)

        @Synchronized
        override fun add(rec: DbRecord) {
            records.add(rec)
            added.add(rec.id)
        }

        override fun update(rec: DbRecord) {}

        @Synchronized
        override fun remove(id: Long): Int? {
            val index = records.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: return null
            records.removeAt(index)
            return index
        }

        @Synchronized
        override fun removeWhere(predicate: (DbRecord) -> Boolean): List<DbRecord> {
            val removed = records.filter(predicate)
            records.removeAll(removed)
            return removed
        }
    }

    private class RecordingUi : UiSink {
        val events = CopyOnWriteArrayList<String>()

        override fun downloadAdded(id: Long) {
            events.add("added $id")
        }

        val updated = CopyOnWriteArrayList<Long>()

        override fun downloadUpdated(id: Long) {
            updated.add(id)
        }

        override fun downloadRemoved(id: Long, position: Int) {
            events.add("removed $id at $position")
        }

        override fun downloadsRemoved() {
            events.add("removed")
        }

        override fun showProgress(id: Long, fileName: String) {}
        override fun hideProgress(id: Long) {}
        override fun progress(
            id: Long, fileName: String?, downloaded: Long, size: Long, speed: Float, eta: Long, progress: Int,
            segments: Collection<SegmentProgress>, slots: List<SlotProgress>, files: BatchFileCounts?,
        ) {}

        override fun moveProgress(id: Long, phase: MovePhase, progress: Int) {}
        override fun downloadFailed(id: Long, error: DownloadError) {}
        override fun spaceWarning(folder: String, needed: Long, free: Long, isTempFolder: Boolean) {}
        override fun downloadCompleteDialog(id: Long, folder: String, fileName: String, fileSize: Long) {}
        override fun downloadCompleteNotification(folder: String, fileName: String) {}
    }

    private class RecordingHooks : PlatformHooks {
        val deleted = CopyOnWriteArrayList<Long>()

        @Volatile
        var awake = false

        override val httpAuth = HttpAuth { _, _ -> null }

        override fun keepAwake(on: Boolean) {
            awake = on
        }

        override fun usableSpace(folder: String): Long? = null
        override fun markDownloadedFile(file: File, source: DownloadSource) = true
        override fun downloadFinished(path: String, type: DownloadType) {}
        override fun downloadFailed(id: Long) {}
        override fun allDownloadsDone() {}

        override fun downloadDeleted(id: Long) {
            deleted.add(id)
        }
    }

    private class TestConfig(override var tempFolder: String) : EngineConfig {
        override val maxParallelDownloads = 1
        override val showDownloadProgressWindow = false
        override val downloadCompleteNotification = DownloadCompleteNotification.NONE
        override val overwriteExistingFiles = false
        override val autoRenameOnConflict = true
        override val keepAwake = true
        override val markDownloadedFiles = false
        override val categories = emptyList<DownloadCategory>()
        override val minVideoSize = 0L
        override val skipDuplicateManifests = false
        override val videoExtensions = emptyList<String>()
        override val blockedHosts = emptyList<String>()
        override val detectSubtitles = true
        override var speedLimit = 0
        override var speedLimiterEnabled = false
        override var maxSegments = 8
        override var maxRetries = 3
        override var useProxy = false
        override var socksProxy = false
        override var proxyHost = ""
        override var proxyPort = 0
        override var proxyUser = ""
        override var proxyPass = ""
        override fun toProxy(): Proxy? = null
    }
}
