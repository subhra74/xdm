package xdm.app.ui.components

import xdm.app.AppContext
import xdm.app.I8N.text
import xdm.app.ui.screens.settings.SettingsToggle
import xdm.app.ui.screens.settings.rounded
import xdm.app.ui.screens.settings.settingsMutedColor
import xdm.app.utils.ScaledEmptyBorder
import xdm.app.utils.px
import xdm.app.utils.scaledSize
import xdm.core.downloaders.DownloadType
import xdm.core.util.Logger
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagLayout
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.KeyStroke
import javax.swing.SpinnerNumberModel
import javax.swing.UIManager
import kotlin.concurrent.thread

/**
 * The speed limit of one download, the only place it is changed: a small card over its progress window, on the
 * window's glass pane ([install]), not a dialog; the window's More menu [open]s it. The card
 * shows the download's own limit, or the global one while it follows that ("Use global setting"); turning the
 * limit off there means no limit for this download even under a global one. Apply saves it with the download
 * and the running download picks it up at once.
 *
 * A torrent's global limit is the torrent one in Settings, which caps all torrents together and so still applies.
 * EDT only.
 */
class SpeedLimitPane private constructor(
    private val frame: JFrame,
    private val id: Long,
) : JComponent() {
    private val torrent = AppContext.db.getById(id)?.downloadType == DownloadType.Torrent
    private val tglLimit = SettingsToggle()
    private val spnLimit = rounded(JSpinner(SpinnerNumberModel(DEFAULT_KBPS, 1, MAX_KBPS, 1))).apply {
        preferredSize = java.awt.Dimension(100.px, preferredSize.height)
        maximumSize = preferredSize
    }
    private val chkGlobal = JCheckBox(text("SPEED_LIMIT_USE_GLOBAL")).apply { isOpaque = false }
    private val btnApply = JButton(text("SPEED_LIMIT_APPLY")).apply { addActionListener { apply() } }
    private val btnCancel = JButton(text("ND_CANCEL")).apply { addActionListener { close() } }
    private val lblNote = JLabel().apply {
        foreground = settingsMutedColor()
        font = font.deriveFont(font.size2D - 1f)
    }
    private val card = Card()

    /** The window's default button while the card is open: Enter applies instead of pausing the download. */
    private var savedDefault: JButton? = null

    init {
        isOpaque = false
        layout = GridBagLayout()
        // Clicks and the pointer stop here; a click outside the card closes it.
        val mouse = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (!card.bounds.contains(e.point)) close()
            }
        }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        // Tab stays in the card, never on the controls under it.
        isFocusCycleRoot = true
        getInputMap(WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "close")
        actionMap.put("close", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) = close()
        })

        val title = JLabel(text("SPEED_LIMIT_TITLE")).apply { font = font.deriveFont(Font.BOLD) }
        val head = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(title, BorderLayout.WEST)
            add(tglLimit, BorderLayout.EAST)
        }
        val value = Box.createHorizontalBox().apply {
            add(spnLimit)
            add(Box.createRigidArea(scaledSize(8, 0)))
            add(JLabel(text("MSG_SPEED_LIMIT_UNIT")).apply { foreground = settingsMutedColor() })
            add(Box.createHorizontalGlue())
        }
        val buttons = Box.createHorizontalBox().apply {
            add(Box.createHorizontalGlue())
            add(btnCancel)
            add(Box.createRigidArea(scaledSize(8, 0)))
            add(btnApply)
        }
        card.layout = BoxLayout(card, BoxLayout.Y_AXIS)
        card.border = ScaledEmptyBorder(10, 14, 10, 14)
        for (c in listOf(head, value, chkGlobal, lblNote, buttons)) {
            c.alignmentX = LEFT_ALIGNMENT
            card.add(c)
            if (c !== buttons) card.add(Box.createRigidArea(scaledSize(0, 6)))
        }
        add(card)

        tglLimit.addActionListener { updateEnabled() }
        chkGlobal.addActionListener { if (chkGlobal.isSelected) showGlobal(); updateEnabled() }
    }

    private fun globalOn(): Boolean =
        if (torrent) AppContext.config.torrentDownloadLimit > 0
        else AppContext.config.speedLimiterEnabled && AppContext.config.speedLimit > 0

    private fun globalKbps(): Int =
        (if (torrent) AppContext.config.torrentDownloadLimit else AppContext.config.speedLimit)
            .takeIf { it > 0 } ?: DEFAULT_KBPS

    private fun showGlobal() {
        tglLimit.isSelected = globalOn()
        spnLimit.value = globalKbps().coerceIn(1, MAX_KBPS)
    }

    private fun load() {
        val own = AppContext.db.getById(id)?.speedLimit
        chkGlobal.isSelected = own == null
        when {
            own == null -> showGlobal()
            own == 0 -> { tglLimit.isSelected = false; spnLimit.value = globalKbps().coerceIn(1, MAX_KBPS) }
            else -> { tglLimit.isSelected = true; spnLimit.value = own.coerceIn(1, MAX_KBPS) }
        }
        // Off on a torrent lifts only its own limit: the torrent limit in Settings still caps all of them.
        lblNote.text = if (torrent && AppContext.config.torrentDownloadLimit > 0)
            text("SPEED_LIMIT_TORRENT_NOTE").replace("%limit%", AppContext.config.torrentDownloadLimit.toString())
        else ""
        lblNote.isVisible = lblNote.text.isNotEmpty()
        updateEnabled()
    }

    private fun updateEnabled() {
        tglLimit.isEnabled = !chkGlobal.isSelected
        spnLimit.isEnabled = !chkGlobal.isSelected && tglLimit.isSelected
    }

    /** Shows the card over the window with the download's current setting. */
    fun open() {
        load()
        savedDefault = frame.rootPane.defaultButton
        frame.rootPane.defaultButton = btnApply
        isVisible = true
        revalidate()
        repaint()
        (if (spnLimit.isEnabled) (spnLimit.editor as JSpinner.DefaultEditor).textField else btnApply).requestFocusInWindow()
    }

    private fun close() {
        if (!isVisible) return
        isVisible = false
        frame.rootPane.defaultButton = savedDefault
        savedDefault?.requestFocusInWindow()
    }

    private fun apply() {
        runCatching { spnLimit.commitEdit() } // a typed value not yet committed
        val limit = when {
            chkGlobal.isSelected -> null
            !tglLimit.isSelected -> 0
            else -> (spnLimit.value as Int).coerceIn(1, MAX_KBPS)
        }
        close()
        // Saving rewrites the download list: off the EDT.
        thread(isDaemon = true, name = "speed-limit") {
            try {
                AppContext.downloader.setSpeedLimit(id, limit)
            } catch (e: Exception) {
                Logger.error("XDM", "Unable to set the speed limit of $id", e)
            }
        }
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.color = Color(0, 0, 0, 80)
        g2.fillRect(0, 0, width, height)
        g2.dispose()
    }

    /** The rounded surface the controls sit on. */
    private class Card : JPanel() {
        init { isOpaque = false }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = 14.px
            g2.color = UIManager.getColor("Panel.background") ?: Color.WHITE
            g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.color = UIManager.getColor("Component.borderColor") ?: Color.GRAY
            g2.stroke = BasicStroke(1f)
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.dispose()
        }
    }

    companion object {
        private const val DEFAULT_KBPS = 100
        private const val MAX_KBPS = 10_000_000

        /** Puts the speed limit card for download [id] on [frame]'s glass pane; [open] shows it. */
        fun install(frame: JFrame, id: Long): SpeedLimitPane = SpeedLimitPane(frame, id).also { frame.glassPane = it }

        /** Whether a speed limit applies to [id] now: its own, else the global one for its kind. */
        fun isLimited(id: Long): Boolean {
            val rec = AppContext.db.getById(id)
            val own = rec?.speedLimit
            return when {
                own != null -> own > 0
                rec?.downloadType == DownloadType.Torrent -> AppContext.config.torrentDownloadLimit > 0
                else -> AppContext.config.speedLimiterEnabled && AppContext.config.speedLimit > 0
            }
        }
    }
}
