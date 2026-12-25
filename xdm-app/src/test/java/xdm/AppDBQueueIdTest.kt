package xdm

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import xdm.app.AppDB
import xdm.core.downloaders.DownloadType
import xdm.manager.DbRecord
import xdm.manager.RecordStatus
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** A download's named queue ([DbRecord.queueId]) is saved in the download list files. */
class AppDBQueueIdTest {
    private lateinit var dir: File

    @BeforeEach
    fun setup() {
        dir = Files.createTempDirectory("xdm-appdb-queue-test").toFile()
    }

    @AfterEach
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun record(id: Long, status: RecordStatus, queueId: String?) = DbRecord(
        id = id, size = 10, downloaded = 0, progress = 0, date = 1, fileName = "f$id.bin", eta = 0,
        speed = 0f, selected = false, status = status, downloadType = DownloadType.Http, queueId = queueId,
    )

    private fun reload() = AppDB(dir.absolutePath).apply { loadRecords() }

    @Test
    fun `the queue survives a save and load in every list file`() {
        val db = AppDB(dir.absolutePath)
        db.add(record(1, RecordStatus.PAUSED, "night"))
        db.add(record(2, RecordStatus.READY, "night"))
        db.add(record(3, RecordStatus.FINISHED, "other"))

        val loaded = reload()
        assertEquals("night", loaded.getById(1)?.queueId, "paused list")
        assertEquals("night", loaded.getById(2)?.queueId, "active list")
        assertEquals("other", loaded.getById(3)?.queueId, "finished list")
    }

    @Test
    fun `a download of the main queue has no queue after a load`() {
        val db = AppDB(dir.absolutePath)
        val moved = record(2, RecordStatus.PAUSED, "night")
        db.add(record(1, RecordStatus.PAUSED, null))
        db.add(moved)
        moved.queueId = null
        db.update(moved)

        val loaded = reload()
        assertNull(assertNotNull(loaded.getById(1), "saved").queueId, "never had one")
        assertNull(assertNotNull(loaded.getById(2), "saved").queueId, "moved back to the main queue")
    }
}
