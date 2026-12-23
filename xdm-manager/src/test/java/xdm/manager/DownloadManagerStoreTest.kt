// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.manager

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import xdm.capture.CaptureContext
import xdm.capture.CaptureHost
import xdm.capture.CapturedSubtitle
import xdm.capture.CapturedVideoTracker
import xdm.capture.StreamingVideoDisplayInfo
import xdm.core.downloaders.DownloadError
import xdm.core.downloaders.DownloadType
import xdm.core.downloaders.HttpDownloadTaskInfo
import xdm.core.downloaders.TaskInfoDB
import xdm.core.downloaders.web.SegmentProgress
import xdm.core.downloaders.web.SlotProgress
import xdm.core.media.subtitle.Subtitles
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
 * The manager on a store and host that are not the desktop's, as on Android: every list change goes
 * through [DownloadStore] and every notification through [UiSink] / [PlatformHooks].
 */
class DownloadManagerStoreTest {
    private lateinit var dir: File
    private lateinit var taskDB: TaskInfoDB
    private lateinit var store: MemoryStore
    private lateinit var dm: DownloadManager
    private val ui = RecordingUi()
    private val hooks = RecordingHooks()

    @BeforeEach
    fun setup() {
        dir = Files.createTempDirectory("xdm-manager-test").toFile()
        taskDB = TaskInfoDB(dir.absolutePath)
        store = MemoryStore()
        val config = TestConfig(File(dir, "temp").absolutePath)
        EngineContext.host = object : EngineHost {
            override val config: EngineConfig = config
            override val ui: UiSink = this@DownloadManagerStoreTest.ui
            override val hooks: PlatformHooks = this@DownloadManagerStoreTest.hooks
            override val taskInfoDB: TaskInfoDB = taskDB
        }
        dm = DownloadManager(store, taskDB, dir.absolutePath)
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

    @Test
    fun `a download added paused is stored once and shown`() {
        dm.startHttpDownload(httpTask(1), runNow = false)

        val rec = assertNotNull(store.getById(1), "the record is in the store")
        assertEquals(RecordStatus.PAUSED, rec.status, "added without running, so paused")
        assertEquals(listOf<Long>(1), store.added, "added through the store")
        assertEquals(listOf("added 1"), ui.events, "the list was told")
        assertNotNull(taskDB.getHttpTask(1), "task info written")
    }

    @Test
    fun `readers are released before a download's files are deleted`() {
        dm.startHttpDownload(httpTask(1), runNow = false)
        dm.deleteDownload(1, fromDisk = false)
        assertEquals(listOf<Long>(1), hooks.released.distinct())
    }

    @Test
    fun `download in order is saved with the download`() {
        dm.startHttpDownload(httpTask(1), runNow = false)
        dm.setDownloadInOrder(1, true)
        assertTrue(TaskInfoDB(dir.absolutePath).getHttpTask(1)!!.downloadInOrder, "on disk")
        dm.setDownloadInOrder(1, false)
        assertFalse(TaskInfoDB(dir.absolutePath).getHttpTask(1)!!.downloadInOrder)
    }

    @Test
    fun `deleting an idle download removes it from the store and its metadata`() {
        dm.startHttpDownload(httpTask(2), runNow = false)
        dm.deleteDownload(2, fromDisk = false)

        assertNull(store.getById(2), "the record is gone")
        assertNull(taskDB.getHttpTask(2), "task info deleted")
        assertTrue("removed" in ui.events, "the list refreshed once")
        assertEquals(listOf<Long>(2), hooks.deleted, "the app was told to drop what it keeps for it")
    }

    @Test
    fun `a download's own speed limit is kept on its record`() {
        dm.startHttpDownload(httpTask(4), runNow = false)
        assertNull(dm.speedLimitOf(4), "follows the global limit at first")
        dm.setSpeedLimit(4, 120)
        assertEquals(120, store.getById(4)?.speedLimit, "own limit")
        dm.setSpeedLimit(4, 0)
        assertEquals(0, dm.speedLimitOf(4), "no limit")
        dm.setSpeedLimit(4, null)
        assertNull(dm.speedLimitOf(4), "back to the global limit")
    }

    /** Captures a subtitle the page built, holding [text], and picks it as the video dialog would. */
    private fun savePageSubtitle(text: String, srt: Boolean): Long {
        CaptureContext.host = object : CaptureHost {
            override val config = EngineContext.host.config
            override val httpAuth = hooks.httpAuth
            override fun destination(fileName: String?, url: String?, pageUrl: String?) = null to dir.absolutePath
            override fun videoListChanged() {}
            override fun offerVideo(videoId: Long, fileName: String, size: Long, contentType: String?) {}
        }
        val tracker = CapturedVideoTracker()
        CaptureContext.tracker = tracker
        val textFile = File(dir, "captured.txt").apply { writeText(text) }
        val captured = CapturedSubtitle(
            task = httpTask(50).copy(url = "blob:https://player.example/0b8f", fileName = "Show.en.vtt", maxPiece = 1),
            display = StreamingVideoDisplayInfo(tabId = "7"),
            format = Subtitles.Format.VTT,
            language = "en",
            textFile = textFile,
        )
        tracker.addSubtitle(captured)
        val id = assertNotNull(dm.addVideoDownload(50, "Show.en.vtt", null, dir.absolutePath, convertToSrt = srt))
        val deadline = System.currentTimeMillis() + 5_000
        while (store.getById(id)?.status != RecordStatus.FINISHED && System.currentTimeMillis() < deadline) Thread.sleep(20)
        return id
    }

    private val vtt = "WEBVTT\n\n00:00:06.119 --> 00:00:09.792\nLook\n"

    @Test
    fun `a page-built subtitle is saved from its text, not downloaded`() {
        val id = savePageSubtitle(vtt, srt = false)
        val rec = assertNotNull(store.getById(id))
        assertEquals(RecordStatus.FINISHED, rec.status, "finished without the engine")
        assertEquals("Show.en.vtt", rec.fileName)
        assertEquals(vtt, File(dir, "Show.en.vtt").readText(), "the page's text, as it was")
        assertEquals(vtt.length.toLong(), rec.size)
        assertEquals(listOf(File(dir, "Show.en.vtt").absolutePath), hooks.finished, "the finished-download actions ran")
        assertFalse(dir.listFiles()!!.any { it.name.endsWith(".xdm-part") }, "no part file left")
        assertTrue(taskDB.getHttpTask(id)!!.savedFromText, "never downloaded, so marked: no Restart")
        assertFalse(ui.events.any { it.startsWith("complete") || it.startsWith("notified") }, "saved text finishes quietly")
    }

    @Test
    fun `text the app saved is listed as a finished entry`() {
        val source = File(dir, "work/sub.en.srt").apply { parentFile.mkdirs(); writeText("1\n00:00:01,000 --> 00:00:02,000\nHi\n") }
        val id = assertNotNull(dm.saveText(httpTask(60).copy(fileName = "Song.en.srt", maxPiece = 1), source))
        val deadline = System.currentTimeMillis() + 5_000
        while (store.getById(id)?.status != RecordStatus.FINISHED && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(RecordStatus.FINISHED, store.getById(id)?.status)
        assertEquals(source.readText(), File(dir, "Song.en.srt").readText(), "written to the target folder")
        assertFalse(ui.events.any { it.startsWith("complete") || it.startsWith("notified") }, "no dialog or notification")
    }

    @Test
    fun `a page-built subtitle is converted when Save as SRT is on`() {
        val id = savePageSubtitle(vtt, srt = true)
        val rec = assertNotNull(store.getById(id))
        assertEquals("Show.en.srt", rec.fileName)
        val srt = File(dir, "Show.en.srt").readText().removePrefix("\uFEFF")
        assertTrue(srt.startsWith("1\r\n00:00:06,119 --> 00:00:09,792") || srt.startsWith("1\n00:00:06,119 --> 00:00:09,792"), srt)
        assertEquals(File(dir, "Show.en.srt").length(), rec.size, "the size is the converted file's")
    }

    @Test
    fun `nothing queued means no wake lock`() {
        dm.startHttpDownload(httpTask(3), runNow = false)
        assertFalse(dm.hasPendingDownloads(), "a paused download is not pending")
        assertFalse(hooks.awake, "no wake lock held")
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

        override fun downloadUpdated(id: Long) {}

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
        override fun downloadCompleteDialog(id: Long, folder: String, fileName: String, fileSize: Long) {
            events.add("complete $id")
        }

        override fun downloadCompleteNotification(folder: String, fileName: String) {
            events.add("notified $fileName")
        }
    }

    private class RecordingHooks : PlatformHooks {
        val deleted = CopyOnWriteArrayList<Long>()
        val released = CopyOnWriteArrayList<Long>()

        override fun releaseReaders(id: Long) {
            released.add(id)
        }

        @Volatile
        var awake = false

        override val httpAuth = HttpAuth { _, _ -> null }

        override fun keepAwake(on: Boolean) {
            awake = on
        }

        override fun usableSpace(folder: String): Long? = null
        override fun markDownloadedFile(file: File, source: DownloadSource) = true
        val finished = CopyOnWriteArrayList<String>()

        override fun downloadFinished(path: String, type: DownloadType) {
            finished.add(path)
        }
        override fun downloadFailed(id: Long) {}
        override fun allDownloadsDone() {}

        override fun downloadDeleted(id: Long) {
            deleted.add(id)
        }
    }

    private class TestConfig(override var tempFolder: String) : EngineConfig {
        override val maxParallelDownloads = 2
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
