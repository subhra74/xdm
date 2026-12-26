package xdm.app.ui.screens

import xdm.app.AppContext
import xdm.app.I8N.text
import xdm.app.preview.Previews
import xdm.app.ui.components.FileDrag
import xdm.app.ui.components.MessageBox
import xdm.app.utils.DesktopApp
import xdm.app.utils.RemixIcon
import xdm.app.utils.ScaledEmptyBorder
import xdm.app.utils.SingleWindows
import xdm.app.utils.createIcon
import xdm.app.utils.px
import xdm.app.utils.scaledSize
import xdm.app.utils.shownWindow
import xdm.core.downloaders.PreviewStatus
import xdm.core.util.Logger
import xdm.core.util.PlatformUtils
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Toolkit
import java.awt.Window
import java.awt.datatransfer.StringSelection
import java.io.File
import java.io.IOException
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.UIManager
import kotlin.concurrent.thread

/**
 * Hands a running download to the user's own player: a button that opens it in VLC, a playlist file to drag onto
 * another player, and its link and path to copy. The system's default player is never started: the one it has for
 * a playlist often can't play the link.
 *
 * Not modal, and one per download ([SingleWindows]). It closes when the preview ends, since its link is dead
 * then; closing it leaves the preview running, for the player already has the link.
 */
class PreviewDialog private constructor(
    owner: Window?, fileName: String, private val link: String, private val playlist: File, showInOrderNote: Boolean,
) : JDialog(owner) {

    init {
        title = text("PREVIEW_TITLE")
        defaultCloseOperation = DISPOSE_ON_CLOSE
        val content = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = ScaledEmptyBorder(16, 16, 6, 16)
            add(note(text("PREVIEW_HINT"), muted = false))
            add(Box.createRigidArea(scaledSize(0, 12)))
            add(dragTile(fileName))
            if (PlatformUtils.isWindows) {
                add(Box.createRigidArea(scaledSize(0, 8)))
                add(note(text("PREVIEW_TASKBAR_NOTE"), muted = true))
            }
            if (showInOrderNote) {
                add(Box.createRigidArea(scaledSize(0, 8)))
                add(note(text("PREVIEW_IN_ORDER_NOTE"), muted = true))
            }
        }
        val btnVlc = vlcButton()
        val btnClose = JButton(text("LBL_CLOSE")).apply { addActionListener { dispose() } }
        val buttons = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            border = ScaledEmptyBorder(10, 16, 16, 16)
            add(copyButton("PREVIEW_COPY_LINK") { link })
            add(Box.createRigidArea(scaledSize(10, 0)))
            add(copyButton("PREVIEW_COPY_PATH") { playlist.absolutePath })
            add(Box.createRigidArea(scaledSize(20, 0)))
            add(Box.createHorizontalGlue())
            add(btnClose)
            add(Box.createRigidArea(scaledSize(10, 0)))
            add(btnVlc)
        }
        contentPane.layout = BorderLayout()
        contentPane.add(content, BorderLayout.CENTER)
        contentPane.add(buttons, BorderLayout.SOUTH)
        rootPane.defaultButton = btnVlc
        pack()
        isResizable = false
        setLocationRelativeTo(owner)
    }

    /** Text wrapped at the dialog's width. */
    private fun note(message: String, muted: Boolean) = JLabel(
        "<html><body style='width:${TEXT_WIDTH}px'>${escape(message)}</body></html>"
    ).apply {
        alignmentX = Component.LEFT_ALIGNMENT
        if (muted) foreground = UIManager.getColor("Label.disabledForeground")
    }

    private fun dragTile(fileName: String): JPanel {
        val label = JLabel(fileName, createIcon(RemixIcon.DRAG_DROP_FILL, 24, null), SwingConstants.LEFT).apply {
            // A file name is never markup.
            putClientProperty("html.disable", true)
            iconTextGap = 10.px
            toolTipText = null
        }
        val tile = JPanel(BorderLayout()).apply {
            name = "PREVIEW_DRAG"
            alignmentX = Component.LEFT_ALIGNMENT
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            background = UIManager.getColor("Table.background")
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createDashedBorder(UIManager.getColor("Component.borderColor") ?: Color.GRAY, 1f, 4f, 3f, true),
                ScaledEmptyBorder(14, 14, 14, 14),
            )
            add(label)
            // A long name is cut short instead of widening the dialog.
            preferredSize = java.awt.Dimension(10.px, preferredSize.height)
            maximumSize = java.awt.Dimension(Int.MAX_VALUE, preferredSize.height)
        }
        FileDrag.install({ listOf(playlist).filter { it.isFile } }, tile)
        return tile
    }

    /** Opens the link in VLC, or says that it isn't installed. */
    private fun vlcButton() = JButton(text("PREVIEW_OPEN_VLC")).apply {
        name = "PREVIEW_OPEN_VLC"
        addActionListener {
            isEnabled = false
            // Starting it may wait on a helper process (macOS `open`), so keep it off the EDT.
            thread(isDaemon = true, name = "vlc-launch") {
                val opened = DesktopApp.VLC.open(link)
                SwingUtilities.invokeLater {
                    isEnabled = true
                    if (!opened && this@PreviewDialog.isDisplayable) {
                        MessageBox.show(this@PreviewDialog, text("PREVIEW_TITLE"), text("PREVIEW_NO_VLC"))
                    }
                }
            }
        }
    }

    private fun copyButton(key: String, value: () -> String) = JButton(
        text(key), createIcon(RemixIcon.FILE_COPY_LINE, 16, null)
    ).apply {
        name = key
        addActionListener {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(value()), null)
            icon = createIcon(RemixIcon.CHECKBOX_CIRCLE_FILL, 16, Color(0x2ECC71))
            Timer(1100) { icon = createIcon(RemixIcon.FILE_COPY_LINE, 16, null) }.apply { isRepeats = false }.start()
        }
    }

    companion object {
        private const val TEXT_WIDTH = 330

        private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

        /** Shows the preview of [id], or says why there is none. EDT only. */
        fun show(from: Window?, id: Long, fileName: String) {
            val owner = shownWindow(from)
            val problem = when (AppContext.downloader.preview(id)) {
                is PreviewStatus.Ready -> null
                PreviewStatus.NotReady -> "PREVIEW_NOT_READY"
                PreviewStatus.Unsupported -> "PREVIEW_UNSUPPORTED"
            }
            val link = if (problem == null) Previews.link(id, fileName) else null
            if (link == null) {
                MessageBox.show(owner, text("CTX_PREVIEW"), text(problem ?: "PREVIEW_NOT_READY"))
                return
            }
            val playlist = try {
                Previews.writePlaylist(id, fileName, link.url)
            } catch (e: IOException) {
                Logger.error("PREVIEW", "Can't write the playlist of $id", e)
                MessageBox.show(owner, text("CTX_PREVIEW"), text("ERR_DISK_FAILED"))
                return
            }
            val split = AppContext.taskInfoDB.getHttpTask(id)?.let { !it.downloadInOrder && it.maxPiece != 1 } ?: false
            SingleWindows.show("preview" to id) {
                PreviewDialog(owner, fileName, link.url, playlist, split).also { dialog ->
                    link.entry.whenClosed { SwingUtilities.invokeLater { dialog.dispose() } }
                }
            }
        }
    }
}
