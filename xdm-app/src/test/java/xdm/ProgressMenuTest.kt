package xdm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import xdm.app.ui.screens.ProgressWindow
import java.awt.GraphicsEnvironment
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities

/** The progress window's own items of its More menu. */
class ProgressMenuTest : DownloadManagerTestBase() {

    private fun onWindow(id: Long, check: (ProgressWindow, List<JMenuItem>) -> Unit) {
        assumeFalse(GraphicsEnvironment.isHeadless(), "needs a display")
        SwingUtilities.invokeAndWait {
            val window = ProgressWindow(id)
            try {
                val menu = JPopupMenu().also { window.addMenuItems(it) }
                check(window, menu.components.filterIsInstance<JMenuItem>())
            } finally {
                window.dispose()
            }
        }
    }

    @Test
    fun aRunningVideo_canBePreviewed_andTheWindowHidden() {
        val task = hlsTask()
        dm.startHlsDownload(task)
        onWindow(task.id) { window, items ->
            assertEquals(listOf("CTX_PREVIEW", "PROGRESS_HIDE_WINDOW"), items.map { it.name })
            assertNotNull(items[0].icon)
            assertNull(items[1].icon)
            window.addNotify()
            assertTrue(window.isDisplayable)
            items[1].doClick()
            assertFalse(window.isDisplayable, "Hide closes the window")
        }
        assertTrue(activeSessions().containsKey(task.id), "and leaves the download running")
    }

    @Test
    fun whatCantBePreviewed_hasOnlyHide() {
        val task = httpTask()
        dm.startHttpDownload(task)
        onWindow(task.id) { _, items -> assertEquals(listOf("PROGRESS_HIDE_WINDOW"), items.map { it.name }) }
    }
}
