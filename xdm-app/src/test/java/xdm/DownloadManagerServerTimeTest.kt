package xdm

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xdm.app.AppContext
import xdm.app.IPlatformInvoke
import xdm.core.downloaders.DownloadType
import xdm.manager.DownloadSource
import xdm.manager.RecordStatus
import java.io.File
import java.time.Instant

/** "Use the server's file timestamp": a finished file gets the server's Last-Modified as its own. */
class DownloadManagerServerTimeTest : DownloadManagerTestBase() {

    private val serverTime = Instant.parse("2025-01-28T07:25:38Z").toEpochMilli()
    private val data = ByteArray(1024 * 1024) { it.toByte() }
    private val fileServer = LocalFileServer(data).apply { lastModified = "Tue, 28 Jan 2025 07:25:38 GMT" }

    @AfterEach
    fun stopServer() {
        fileServer.stop()
    }

    private fun start(): Long {
        val task = httpTask().copy(url = fileServer.url("old"))
        dm.startHttpDownload(task)
        remember()
        return task.id
    }

    private fun finished(id: Long): File {
        assertTrue(waitFor(60_000) { appDB.getById(id)?.status == RecordStatus.FINISHED }, "download did not finish")
        return File(dir, appDB.getById(id)!!.fileName)
    }

    /** Some file systems keep times to two seconds only. */
    private fun assertDownloadTime(file: File, startedAt: Long) =
        assertTrue(file.lastModified() >= startedAt - 2000, "expected the download time, got ${Instant.ofEpochMilli(file.lastModified())}")

    @Test
    fun serverTimeIsUsedWhenTurnedOn() {
        config.getServerTime = true
        assertEquals(serverTime, finished(start()).lastModified())
    }

    @Test
    fun downloadTimeIsKeptWhenTurnedOff() {
        val startedAt = System.currentTimeMillis()
        assertDownloadTime(finished(start()), startedAt)
    }

    @Test
    fun downloadTimeIsKeptWithoutAReadableLastModified() {
        config.getServerTime = true
        for (header in listOf(null, "yesterday")) {
            fileServer.lastModified = header
            val startedAt = System.currentTimeMillis()
            assertDownloadTime(finished(start()), startedAt)
        }
    }

    @Test
    fun serverTimeSurvivesAPauseAndResume() {
        config.getServerTime = true
        val id = start()
        assertTrue(waitFor(20_000) { (appDB.getById(id)?.downloaded ?: 0L) in 1 until data.size.toLong() }, "no progress")
        dm.stopDownload(id)
        assertTrue(waitFor(20_000) { appDB.getById(id)?.status == RecordStatus.PAUSED }, "download never paused")

        dm.resumeDownload(id)
        remember()
        assertEquals(serverTime, finished(id).lastModified())
    }

    /** On Windows the mark is a stream of the file itself, so writing it changes the file's time. */
    @Test
    fun serverTimeIsSetAfterTheFileIsMarked() {
        config.getServerTime = true
        config.markDownloadedFiles = true
        var marked = false
        AppContext.platform = object : IPlatformInvoke {
            override fun runVirusScan(file: String) {}
            override fun runCustomCommand(path: String, type: DownloadType) {}
            override fun shutdownPC() {}
            override fun markDownloadedFile(file: File, source: DownloadSource): Boolean {
                marked = true
                return file.setLastModified(System.currentTimeMillis())
            }
        }
        assertEquals(serverTime, finished(start()).lastModified())
        assertTrue(marked, "the file was not marked")
    }
}
