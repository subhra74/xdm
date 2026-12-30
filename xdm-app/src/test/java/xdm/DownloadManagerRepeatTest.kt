package xdm

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xdm.app.AppContext
import xdm.app.DownloadScheduler
import xdm.app.ScheduleEntry
import xdm.app.ScheduleType
import xdm.core.downloaders.HttpDownloadTaskInfo
import xdm.manager.RecordStatus
import java.io.File
import java.util.Calendar
import java.util.Random

/** A weekly schedule downloads its HTTP file again on every run, against a local server. */
class DownloadManagerRepeatTest : DownloadManagerTestBase() {

    private val data = ByteArray(64 * 1024).apply { Random(7).nextBytes(this) }
    private val fileServer = LocalFileServer(data)

    @AfterEach
    fun stopServer() = fileServer.stop()

    private fun reportTask() = httpTask().copy(
        url = fileServer.url("old"), fileName = "report.mp3", respectFileName = true,
    )

    private fun status(id: Long) = appDB.getById(id)?.status

    private fun awaitStatus(id: Long, status: RecordStatus) {
        remember()
        assertTrue(waitFor(20_000) { status(id) == status && !activeSessions().containsKey(id) },
            "expected $status, was ${status(id)}")
    }

    /** Runs [task] to the end for the first time and clears the request log. */
    private fun firstRun(task: HttpDownloadTaskInfo) {
        dm.startHttpDownload(task)
        awaitStatus(task.id, RecordStatus.FINISHED)
        fileServer.requests.clear()
    }

    private fun assertDownloadedAgain(id: Long, name: String = "report.mp3") {
        assertTrue(waitFor(20_000) { fileServer.requests.isNotEmpty() }, "the server was never asked again")
        awaitStatus(id, RecordStatus.FINISHED)
        assertEquals(name, appDB.getById(id)!!.fileName)
        assertArrayEquals(data, File(dir, name).readBytes())
    }

    private fun entry(id: Long, type: ScheduleType, at: Calendar) = ScheduleEntry(
        downloadId = id, scheduleType = type,
        hour = at.get(Calendar.HOUR_OF_DAY), minute = at.get(Calendar.MINUTE),
        daysOfWeek = if (type == ScheduleType.WEEKLY) (Calendar.SUNDAY..Calendar.SATURDAY).toSet() else emptySet(),
        epochMillis = if (type == ScheduleType.WEEKLY) -1L else at.timeInMillis,
    )

    @Test
    fun weeklyScheduleDownloadsTheFileAgainOnTheFollowingDays() {
        val task = reportTask()
        firstRun(task)
        val scheduler = DownloadScheduler(appDB, dir.absolutePath)
        AppContext.scheduler = scheduler
        val day = Calendar.getInstance()
        scheduler.addEntry(entry(task.id, ScheduleType.WEEKLY, day))

        repeat(2) {
            // The transfer folder is emptied between runs and the server has a new file.
            assertTrue(File(dir, "report.mp3").delete())
            Random(100L + it).nextBytes(data)
            fileServer.requests.clear()
            day.add(Calendar.DAY_OF_MONTH, 1)
            scheduler.tick(day.timeInMillis)
            assertDownloadedAgain(task.id)
        }
        assertTrue(scheduler.contains(task.id), "the weekly schedule is kept")
    }

    @Test
    fun entryThatAlreadyFailedOnItsSecondRunRecovers() {
        val task = reportTask()
        firstRun(task)
        assertTrue(File(dir, "report.mp3").delete())
        // What a weekly schedule used to do.
        dm.resumeDownload(task.id)
        awaitStatus(task.id, RecordStatus.ERROR)
        assertTrue(fileServer.requests.isEmpty())

        dm.downloadAgain(task.id)
        assertDownloadedAgain(task.id)
    }

    @Test
    fun partialDownloadIsResumed() {
        val big = ByteArray(4 * 1024 * 1024).apply { Random(9).nextBytes(this) }
        val server = LocalFileServer(big)
        try {
            val task = reportTask().copy(url = server.url("old"))
            dm.startHttpDownload(task)
            assertTrue(waitFor(20_000) { (appDB.getById(task.id)?.downloaded ?: 0L) in 1 until big.size.toLong() })
            dm.stopDownload(task.id)
            awaitStatus(task.id, RecordStatus.PAUSED)
            server.requests.clear()

            dm.downloadAgain(task.id)
            remember()
            assertTrue(waitFor(60_000) { status(task.id) == RecordStatus.FINISHED })
            assertArrayEquals(big, File(dir, "report.mp3").readBytes())
            assertFalse(server.requests.any { it.rangeStart == 0L }, "it started over instead of resuming")
        } finally {
            server.stop()
        }
    }

    @Test
    fun nameTakenOnOneRunIsNotKeptForTheNext() {
        val task = reportTask()
        firstRun(task)
        dm.downloadAgain(task.id)
        assertTrue(waitFor(20_000) { File(dir, "report_1.mp3").isFile }, "${dir.list()?.toList()}")
        awaitStatus(task.id, RecordStatus.FINISHED)
        assertEquals("report.mp3", taskDB.getHttpTask(task.id)!!.requestedFileName)

        File(dir, "report.mp3").delete()
        File(dir, "report_1.mp3").delete()
        fileServer.requests.clear()
        dm.downloadAgain(task.id)
        assertDownloadedAgain(task.id)
        assertNull(taskDB.getHttpTask(task.id)!!.requestedFileName)
    }

    @Test
    fun redirectedLinkIsAskedAgainForTheCurrentFile() {
        val task = reportTask().copy(sourceUrl = fileServer.linkUrl, sourceCookie = "site=1")
        firstRun(task)
        File(dir, "report.mp3").delete()
        fileServer.validToken = "new"

        dm.downloadAgain(task.id)
        assertTrue(waitFor(20_000) { taskDB.getHttpTask(task.id)?.url == fileServer.url("new") })
        assertDownloadedAgain(task.id)
        assertEquals(listOf<String?>("site=1"), fileServer.linkCookies.toList())
    }

    @Test
    fun unpublishedCompleteFileIsPublishedNotDownloadedAgain() {
        config.autoRenameOnConflict = false
        File(dir, "report.mp3").writeText("in the way")
        val task = reportTask()
        dm.startHttpDownload(task)
        awaitStatus(task.id, RecordStatus.ERROR)
        File(dir, "report.mp3").delete()
        fileServer.requests.clear()

        dm.downloadAgain(task.id)
        awaitStatus(task.id, RecordStatus.FINISHED)
        assertTrue(fileServer.requests.isEmpty(), "the bytes on disk were thrown away")
        assertArrayEquals(data, File(dir, "report.mp3").readBytes())
    }
}
