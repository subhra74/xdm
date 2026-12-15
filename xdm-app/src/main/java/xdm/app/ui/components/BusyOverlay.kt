package xdm.app.ui.components

import com.formdev.flatlaf.FlatClientProperties
import xdm.app.I8N.text
import xdm.app.utils.ScaledEmptyBorder
import xdm.app.utils.px
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Graphics
import java.awt.GridBagLayout
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseMotionAdapter
import javax.swing.AbstractAction
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JRootPane
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.UIManager

/**
 * Covers a whole window (its glass pane) while work the user waits for runs: a message, a progress
 * bar and Cancel. Nothing behind it takes a click or a key; Esc is Cancel, and the window's default
 * button is off until [hide]. EDT only.
 */
class BusyOverlay(private val onCancel: () -> Unit) : JPanel(GridBagLayout()) {
    private val lblMessage = JLabel(" ")
    private val lblDetail = JLabel(" ")
    private val bar = JProgressBar()
    private val btnCancel = JButton(text("ND_CANCEL"))

    private var root: JRootPane? = null
    private var oldGlass: Component? = null
    private var oldGlassVisible = false
    private var oldDefault: JButton? = null

    init {
        isOpaque = false
        isFocusCycleRoot = true
        // Swallow the mouse, so nothing behind is clicked or hovered.
        addMouseListener(object : MouseAdapter() {})
        addMouseMotionListener(object : MouseMotionAdapter() {})
        lblDetail.foreground = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY
        val card = JPanel(BorderLayout(0, 8.px)).apply {
            putClientProperty(FlatClientProperties.STYLE, "background: lighten(@background,6%); arc: 14")
            border = ScaledEmptyBorder(16, 18, 14, 18)
            add(JPanel(BorderLayout(0, 2.px)).apply {
                isOpaque = false
                add(lblMessage, BorderLayout.NORTH)
                add(lblDetail, BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(bar, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(btnCancel, BorderLayout.EAST)
            }, BorderLayout.SOUTH)
            preferredSize = Dimension(380.px, preferredSize.height)
        }
        add(card)
        btnCancel.addActionListener { onCancel() }
        getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "cancel")
        actionMap.put("cancel", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) = onCancel()
        })
    }

    /** [message] above the bar, [detail] (muted) below it; [done] of [total], or a moving bar when [total] is 0. */
    fun update(message: String, detail: String? = null, done: Int = 0, total: Int = 0) {
        lblMessage.text = message
        lblDetail.text = detail ?: " "
        bar.isIndeterminate = total <= 0
        if (total > 0) {
            bar.maximum = total
            bar.value = done.coerceIn(0, total)
        }
    }

    /** Covers the window [over] is in. */
    fun cover(over: Component) {
        val r = SwingUtilities.getRootPane(over) ?: return
        root = r
        oldGlass = r.glassPane
        oldGlassVisible = r.glassPane.isVisible
        oldDefault = r.defaultButton
        r.defaultButton = null
        r.glassPane = this
        isVisible = true
        revalidate()
        btnCancel.requestFocusInWindow()
    }

    /** Gives the window back as it was. */
    fun uncover() {
        val r = root ?: return
        root = null
        isVisible = false
        oldGlass?.let {
            r.glassPane = it
            it.isVisible = oldGlassVisible
        }
        r.defaultButton = oldDefault
        oldGlass = null
        oldDefault = null
    }

    override fun paintComponent(g: Graphics) {
        g.color = Color(0, 0, 0, 110)
        g.fillRect(0, 0, width, height)
        super.paintComponent(g)
    }
}
