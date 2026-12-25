// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.manager

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import xdm.core.downloaders.DownloadError
import xdm.core.downloaders.DownloadHost
import xdm.core.downloaders.DownloadStatusInfo
import xdm.core.downloaders.DownloadType
import xdm.core.downloaders.DownloaderTask
import xdm.core.downloaders.HttpDownloadTaskInfo
import xdm.core.downloaders.PauseEvent
import xdm.core.downloaders.TaskInfoDB
import xdm.core.downloaders.web.SegmentProgress
import xdm.core.downloaders.web.SlotProgress
import xdm.core.network.http.HttpAuth
import xdm.core.util.MovePhase
import java.io.File
import java.net.Proxy
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Named queues in the engine ([DownloadManager.queueGate], [DownloadManager.setQueue],
 * [DownloadManager.startQueue], [DownloadManager.stopQueue]). A fake task runs until the test ends it with
 * [finish]; stopping one reports the pause at once, on the calling thread.
 */
class NamedQueueEngineTest {
    private lateinit var dir: File
    private lateinit var taskDB: TaskInfoDB
    private lateinit var store: ListStore
    private lateinit var config: QueueConfig
    private lateinit var host: DownloadHost
    private lateinit var dm: DownloadManager
    private val hooks = CountingHooks()
    private val started = CopyOnWriteArrayList<Long>()

    /** Real tasks report a pause later, once their files are safe; [paused] does so here. */
    private var slowStop = false
    private val stopping = CopyOnWriteArrayList<Long>()

    /** The queues that are started, with how many downloads each may run. */
    private val limits = ConcurrentHashMap<String, Int>()

    @BeforeEach
    fun setup() {
        dir = Files.createTempDirectory("xdm-named-queue-test").toFile()
        taskDB = TaskInfoDB(dir.absolutePath)
        store = ListStore()
        config = QueueConfig(File(dir, "temp").absolutePath)
        EngineContext.host = object : EngineHost {
            override val config: EngineConfig = this@NamedQueueEngineTest.config
            override val ui: UiSink = SilentUi()
            override val hooks: PlatformHooks = this@NamedQueueEngineTest.hooks
            override val taskInfoDB: TaskInfoDB = taskDB
        }
        dm = DownloadManager(store, taskDB, dir.absolutePath, taskFactory = { _, id, taskHost ->
            host = taskHost
            object : DownloaderTask {
                override fun start() { started.add(id) }
                override fun resume() { started.add(id) }
                override fun stop() { if (slowStop) stopping.add(id) else taskHost.onDownloadPaused(id, PauseEvent.PausedByUser) }
                override fun deleteTemp() {}
            }
        })
        dm.queueGate = QueueGate { queueId, running -> running < (limits[queueId] ?: 0) }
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

    /** Adds [ids] to the main queue, as "Download now" does. */
    private fun download(vararg ids: Long) {
        for (id in ids) dm.startHttpDownload(httpTask(id))
    }

    /** Adds [ids] to [QUEUE], as the New download window does with a queue picked. */
    private fun addToQueue(vararg ids: Long) {
        for (id in ids) {
            dm.startHttpDownload(httpTask(id), runNow = false)
            dm.setQueue(listOf(id), QUEUE)
        }
    }

    private fun startQueue(maxActive: Int) {
        limits[QUEUE] = maxActive
        dm.startQueue(QUEUE)
    }

    private fun stopQueue() {
        limits.remove(QUEUE)
        dm.stopQueue(QUEUE)
    }

    private fun finish(id: Long) = host.onDownloadSuccess(
        DownloadStatusInfo.FinalInfo(
            id = id, fileSize = 1, finalFileName = "f$id.bin", finalOutputFolder = dir.absolutePath,
        )
    )

    private fun paused(id: Long) {
        stopping.remove(id)
        host.onDownloadPaused(id, PauseEvent.PausedByUser)
    }

    @Test
    fun `a queue started again before its pause came through goes on`() {
        slowStop = true
        startQueue(1)
        addToQueue(1)
        stopQueue()
        startQueue(1)
        paused(1)
        assertEquals(listOf<Long>(1, 1), started, "resumed as soon as the pause was reported")
        assertEquals(0, hooks.allDone, "nothing ended")
    }

    @Test
    fun `a pause by hand is kept although the queue was started again`() {
        slowStop = true
        startQueue(1)
        addToQueue(1)
        stopQueue()
        startQueue(1)
        dm.stopDownload(1)
        paused(1)
        assertEquals(listOf<Long>(1), started, "the user paused it")
        assertEquals(RecordStatus.PAUSED, status(1), "stays paused")
    }

    @Test
    fun `a queue that stays stopped keeps the paused one`() {
        slowStop = true
        startQueue(1)
        addToQueue(1)
        stopQueue()
        paused(1)
        assertEquals(listOf<Long>(1), started, "not started again")
        assertEquals(RecordStatus.PAUSED, status(1), "paused")
    }

    @Test
    fun `a refreshed link resumes only what its queue or the user lets run`() {
        startQueue(1)
        addToQueue(1)
        host.onDownloadFailed(1, DownloadError.LinkExpired)
        limits.remove(QUEUE)
        dm.resumeRefreshed(1)
        assertEquals(listOf<Long>(1), started, "its queue was stopped meanwhile")
        dm.resumeDownload(1)
        host.onDownloadFailed(1, DownloadError.LinkExpired)
        dm.resumeRefreshed(1)
        assertEquals(listOf<Long>(1, 1, 1), started, "started by hand, so it goes on")
    }

    @Test
    fun `resuming a held download by hand starts it`() {
        config.maxParallelDownloads = 2
        dm.addTo(QUEUE) { dm.startHttpDownload(httpTask(1)) }
        assertEquals(RecordStatus.READY, status(1), "waits for its queue")
        dm.resumeDownload(1)
        assertEquals(listOf<Long>(1), started, "its own schedule or the user starts it")
    }

    private fun status(id: Long): RecordStatus? = store.getById(id)?.status

    @Test
    fun `without a gate or queue ids downloads run in order as before`() {
        dm.queueGate = null
        config.maxParallelDownloads = 2

        download(1, 2, 3, 4)
        assertEquals(listOf<Long>(1, 2), started, "two slots")
        finish(1)
        assertEquals(listOf<Long>(1, 2, 3), started, "the next in line takes the free slot")
        finish(2)
        finish(3)
        assertEquals(0, hooks.allDone, "4 still runs")
        finish(4)
        assertEquals(1, hooks.allDone, "reported once, when the last one ended")
    }

    @Test
    fun `a held download does not start and does not block the main queue behind it`() {
        config.maxParallelDownloads = 1
        download(1, 2, 3)
        dm.setQueue(listOf(2), QUEUE)

        finish(1)
        assertEquals(listOf<Long>(1, 3), started, "3 passed the held 2")
        finish(3)
        assertEquals(listOf<Long>(1, 3), started, "2 stays held with every slot free")
        assertEquals(RecordStatus.READY, status(2), "and still waits")
    }

    @Test
    fun `starting a queue runs at most its own limit and the next when one finishes`() {
        addToQueue(1, 2, 3)
        assertEquals(emptyList<Long>(), started, "the queue is stopped")
        assertFalse(dm.isQueueBusy(QUEUE), "all three are paused")

        startQueue(maxActive = 2)
        assertEquals(listOf<Long>(1, 2), started, "two at once")
        assertEquals(RecordStatus.READY, status(3), "the third waits")
        finish(1)
        assertEquals(listOf<Long>(1, 2, 3), started, "and takes the free place")
        assertTrue(dm.isQueueBusy(QUEUE), "2 and 3 run")
        finish(2)
        finish(3)
        assertFalse(dm.isQueueBusy(QUEUE), "nothing left to run")
    }

    @Test
    fun `the global limit still caps a queue`() {
        config.maxParallelDownloads = 2
        download(1)
        addToQueue(2, 3, 4)

        startQueue(maxActive = 3)
        assertEquals(listOf<Long>(1, 2), started, "one of the two slots was taken")
        finish(1)
        assertEquals(listOf<Long>(1, 2, 3), started, "the main queue's slot is free for it now")
    }

    @Test
    fun `stopping a queue pauses its running downloads and holds the waiting ones`() {
        addToQueue(1, 2)
        startQueue(maxActive = 1)
        download(3)

        stopQueue()
        assertEquals(RecordStatus.PAUSED, status(1), "it was running")
        assertEquals(RecordStatus.READY, status(2), "it was waiting and still is")
        assertEquals(RecordStatus.DOWNLOADING, status(3), "the main queue goes on")
        assertEquals(listOf<Long>(1, 3), started, "1's place was not given to 2")

        startQueue(maxActive = 1)
        assertEquals(listOf<Long>(1, 3, 2), started, "2 kept its place, ahead of the paused 1")
    }

    @Test
    fun `moving to a stopped queue pauses and moving to a running one starts`() {
        download(1)
        dm.setQueue(listOf(1), QUEUE)
        assertEquals(RecordStatus.PAUSED, status(1), "its new queue is stopped")

        limits[OTHER] = 1
        dm.setQueue(listOf(1), OTHER)
        assertEquals(RecordStatus.DOWNLOADING, status(1), "its new queue runs")
        assertEquals(listOf<Long>(1, 1), started, "started again")
    }

    @Test
    fun `resuming by hand starts one download of a stopped queue`() {
        addToQueue(1, 2)

        dm.resumeDownload(2)

        assertEquals(listOf<Long>(2), started, "the user asked for it")
        assertEquals(RecordStatus.PAUSED, status(1), "the rest of the queue stays stopped")
    }

    @Test
    fun `download next frees a held download`() {
        config.maxParallelDownloads = 1
        download(1, 2)
        dm.setQueue(listOf(2), QUEUE)
        finish(1)
        assertEquals(listOf<Long>(1), started, "2 is held")

        dm.downloadNext(listOf(2))

        assertEquals(listOf<Long>(1, 2), started, "started by hand, though its queue is stopped")
    }

    @Test
    fun `adding or moving to a stopped queue does not report all downloads done`() {
        addToQueue(1)
        assertEquals(0, hooks.allDone, "added")
        dm.setQueue(listOf(1), OTHER)
        assertEquals(0, hooks.allDone, "moved to another stopped queue")
        dm.setQueue(listOf(1), null)
        assertEquals(0, hooks.allDone, "moved back to the main queue, still paused")
    }

    @Test
    fun `the last runnable download reports all done though held ones are left`() {
        config.maxParallelDownloads = 1
        download(1, 2)
        dm.setQueue(listOf(2), QUEUE)
        assertEquals(0, hooks.allDone, "1 still runs")

        finish(1)
        assertEquals(1, hooks.allDone, "only the held 2 is left")

        addToQueue(3)
        dm.setQueue(listOf(2), OTHER)
        assertEquals(1, hooks.allDone, "nothing ended since, so not reported again")
    }

    @Test
    fun `held downloads are not pending`() {
        config.maxParallelDownloads = 1
        download(1, 2)
        dm.setQueue(listOf(2), QUEUE)
        assertTrue(dm.hasPendingDownloads(), "1 runs")

        finish(1)
        assertFalse(dm.hasPendingDownloads(), "2 waits for its stopped queue")

        startQueue(maxActive = 1)
        assertTrue(dm.hasPendingDownloads(), "its queue runs now")
    }

    private companion object {
        const val QUEUE = "night"
        const val OTHER = "other"
    }

    private class ListStore : DownloadStore {
        private val records = ArrayList<DbRecord>()

        @Synchronized
        override fun getById(id: Long): DbRecord? = records.firstOrNull { it.id == id }

        @Synchronized
        override fun filter(predicate: (DbRecord) -> Boolean): List<DbRecord> = records.filter(predicate)

        @Synchronized
        override fun add(rec: DbRecord) {
            records.add(rec)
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

    private class SilentUi : UiSink {
        override fun downloadAdded(id: Long) {}
        override fun downloadUpdated(id: Long) {}
        override fun downloadRemoved(id: Long, position: Int) {}
        override fun downloadsRemoved() {}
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

    private class CountingHooks : PlatformHooks {
        /** How often [allDownloadsDone] was reported. */
        @Volatile
        var allDone = 0

        override val httpAuth = HttpAuth { _, _ -> null }
        override fun keepAwake(on: Boolean) {}
        override fun usableSpace(folder: String): Long? = null
        override fun markDownloadedFile(file: File, source: DownloadSource) = true
        override fun downloadFinished(path: String, type: DownloadType) {}
        override fun downloadFailed(id: Long) {}
        override fun allDownloadsDone() {
            allDone++
        }

        override fun downloadDeleted(id: Long) {}
    }

    private class QueueConfig(override var tempFolder: String) : EngineConfig {
        override var maxParallelDownloads = 10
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
