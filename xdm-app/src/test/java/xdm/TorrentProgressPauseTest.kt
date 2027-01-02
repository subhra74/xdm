package xdm

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import xdm.app.AppContext
import xdm.app.AppInstance
import xdm.app.I8N.text
import xdm.app.IAppInstance
import xdm.app.ui.screens.TorrentProgressWindow
import xdm.core.downloaders.DownloadStatusInfo.TorrentProgress
import xdm.core.downloaders.DownloadType
import xdm.core.downloaders.DownloaderTask
import xdm.core.downloaders.PauseEvent
import xdm.core.downloaders.TorrentPhase
import xdm.manager.DbRecord
import xdm.manager.RecordStatus
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Window
import java.lang.reflect.Proxy
import javax.swing.JLabel
import javax.swing.SwingUtilities

/** Pause in a torrent's progress window keeps the window open with Resume; any other pause closes it. */
class TorrentProgressPauseTest : DownloadManagerTestBase() {
    private val id = 1L

    @BeforeEach
    fun openWindow() {
        assumeFalse(GraphicsEnvironment.isHeadless(), "opens a window")
        // The real progress windows, without the main window the other calls update.
        val real = AppInstance()
        val used = setOf("showProgressWindow", "hideProgressWindow", "progressSessionEnded")
        AppContext.app = Proxy.newProxyInstance(
            IAppInstance::class.java.classLoader, arrayOf(IAppInstance::class.java)
        ) { _, method, args -> if (method.name in used) method.invoke(real, *args) else null } as IAppInstance
        appDB.add(
            DbRecord(
                id = id, size = 1000, downloaded = 0, progress = 0, date = 1, fileName = "pack", eta = 0, speed = 0f,
                selected = false, status = RecordStatus.PAUSED, downloadType = DownloadType.Torrent,
            )
        )
        startSession()
    }

    @AfterEach
    fun closeWindows() {
        if (!GraphicsEnvironment.isHeadless()) onEdt { windows().forEach { it.dispose() } }
    }

    private fun <T> onEdt(block: () -> T): T {
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun windows() = Window.getWindows().filterIsInstance<TorrentProgressWindow>().filter { it.isDisplayable }

    private fun labels(c: Component): List<JLabel> =
        listOfNotNull(c as? JLabel) + (c as? Container)?.components.orEmpty().flatMap(::labels)

    /** The torrent runs, with a speed and peers, and its progress window is shown as the manager does. */
    private fun startSession() {
        activeSessions()[id] = object : DownloaderTask {
            override fun start() {}
            override fun resume() {}
            override fun stop() = host().onDownloadPaused(id, PauseEvent.PausedByUser)
            override fun deleteTemp() {}
        }
        appDB.getById(id)!!.apply {
            status = RecordStatus.DOWNLOADING
            speed = 5000f
            torrent = TorrentProgress(TorrentPhase.Downloading, 1000, 3000, 0, 0f, 12, 3, 0, false)
        }
        AppContext.app.showProgressWindow(id, "pack")
        val shown = { onEdt { windows().singleOrNull()?.let { w -> action(w).text == text("MENU_PAUSE") && speeds(w) } == true } }
        assertTrue(waitFor(cond = shown), "the window shows the running torrent")
    }

    private fun action(w: TorrentProgressWindow) = w.rootPane.defaultButton

    private fun speeds(w: TorrentProgressWindow) = labels(w).any { "↓" in it.text.orEmpty() }

    @Test
    fun `its own Pause button keeps the window open with Resume`() {
        val w = onEdt { windows().single() }
        onEdt { action(w).doClick(0) }
        assertEquals(RecordStatus.PAUSED, appDB.getById(id)?.status, "the download paused")
        assertTrue(onEdt { w.isShowing }, "the window stays open")
        assertTrue(waitFor { onEdt { action(w).text == text("MENU_RESUME") } }, "the button resumes")
        assertFalse(onEdt { speeds(w) }, "no speed left over from the session that ended")

        startSession()
        assertEquals(listOf(w), onEdt { windows() }, "resumed in the same window")
        dm.stopDownload(id)
        assertTrue(onEdt { windows().isEmpty() }, "a later pause from the list closes it")
    }

    @Test
    fun `a pause from elsewhere closes the window`() {
        dm.stopDownload(id)
        assertTrue(onEdt { windows().isEmpty() }, "closed")
    }
}
