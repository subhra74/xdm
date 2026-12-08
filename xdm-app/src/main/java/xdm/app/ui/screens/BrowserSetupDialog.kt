package xdm.app.ui.screens

import xdm.app.I8N
import xdm.app.ui.components.BrowserExtensionPanel
import xdm.app.ui.screens.settings.settingsAccentColor
import xdm.app.ui.screens.settings.settingsButton
import xdm.app.ui.screens.settings.settingsCard
import xdm.app.ui.screens.settings.settingsRow
import xdm.app.ui.screens.settings.settingsSectionLabel
import xdm.app.ui.screens.settings.settingsTitle
import xdm.app.utils.ScaledEmptyBorder
import xdm.app.utils.VIDEO_WAYS_GUIDE_URL
import xdm.app.utils.openInDefaultBrowser
import xdm.app.utils.px
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.GridLayout
import java.awt.LayoutManager
import java.awt.Window
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.Box
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel

/**
 * Shown on first run: points the user at the browser extension, which is how downloads reach XDM,
 * and at the two ways to download a video (from the playing page, or by pasting its link).
 */
class BrowserSetupDialog(owner: Window?) : JDialog(owner) {

    private val btnDone = settingsButton(I8N.text("BROWSER_SETUP_DONE")) { dispose() }

    init {
        title = I8N.text("BROWSER_SETUP_TITLE")
        //isModal = true
        defaultCloseOperation = DISPOSE_ON_CLOSE

        val panel = JPanel().apply {
            layout = BorderLayout(10.px, 5.px)
            border = ScaledEmptyBorder(15, 20, 15, 20)

            add(settingsTitle(I8N.text("BROWSER_SETUP_TITLE")).apply {
                font = font.deriveFont(15f.px)
                // settingsTitle's own 18px bottom gap is sized for a settings page; too much here.
                border = ScaledEmptyBorder(0, 2, 6, 0)
            }, BorderLayout.NORTH)
            // Same card as the settings Browsers section, so the list sits on it instead of standing apart.
            // The tiles are centred in it: the card is often taller than they are (see CardsLayout).
            val browsers = settingsCard(JPanel(GridBagLayout()).apply {
                isOpaque = false
                add(BrowserExtensionPanel().apply { border = ScaledEmptyBorder(14, 0, 16, 0) }, GridBagConstraints().apply {
                    fill = GridBagConstraints.HORIZONTAL
                    weightx = 1.0
                })
            })
            add(JPanel(CardsLayout()).apply {
                isOpaque = false
                add(browsers)
                add(settingsSectionLabel(I8N.text("VIDEO_WAYS_TITLE")))
                add(videoWaysCard())
            })

            add(Box.createHorizontalBox().apply {
                alignmentX = Component.LEFT_ALIGNMENT
                border = ScaledEmptyBorder(12, 0, 0, 0)
                add(learnMoreLink())
                add(Box.createHorizontalGlue())
                add(btnDone)
            }, BorderLayout.SOUTH)
        }

        contentPane.add(panel)
        rootPane.defaultButton = btnDone
        addWindowListener(object : WindowAdapter() {
            override fun windowOpened(e: WindowEvent) {
                btnDone.requestFocusInWindow()
            }
        })
        pack()
        // The wrapped descriptions only know their height once they have their final width: lay out
        // at that width first, then take the height the content asks for.
        // The width is kept in a local: on macOS `width` can still read the packed size here.
        val w = maxOf(width, 650.px)
        setSize(w, height)
        validate()
        invalidateTree(contentPane)
        // A fixed height, unless the cards at their preferred heights need more.
        setSize(w, maxOf(minimumSize.height, HEIGHT.px))
        minimumSize = size
        setLocationRelativeTo(owner)
    }

    private fun invalidateTree(c: Component) {
        c.invalidate()
        if (c is Container) c.components.forEach(::invalidateTree)
    }

    /** "From the browser" and "From a link" side by side in one card, to keep the dialog short. */
    private fun videoWaysCard() = settingsCard(JPanel(GridLayout(1, 2, 18.px, 0)).apply {
        isOpaque = false
        add(settingsRow(I8N.text("VIDEO_WAYS_BROWSER"), I8N.text("VIDEO_WAYS_BROWSER_SUB")))
        add(settingsRow(I8N.text("VIDEO_WAYS_LINK"), I8N.text("VIDEO_WAYS_LINK_SUB")))
    })

    /**
     * Stacks the browser card, the video section's caption and the video card. The two cards share the
     * height left over equally; when the video card needs more than half (a long translation, a larger
     * font), the browser card gives up its share down to its preferred height. The window grows only when
     * both are at their preferred height and still do not fit.
     */
    private class CardsLayout : LayoutManager {
        private val gap get() = 14.px

        override fun layoutContainer(parent: Container) {
            val (browsers, caption, video) = parent.components
            val ins = parent.insets
            val w = parent.width - ins.left - ins.right
            val captionH = caption.preferredSize.height
            val free = parent.height - ins.top - ins.bottom - gap - captionH
            val browsersH = maxOf(browsers.preferredSize.height, minOf(free / 2, free - video.preferredSize.height))
            var y = ins.top
            browsers.setBounds(ins.left, y, w, browsersH)
            y += browsersH + gap
            caption.setBounds(ins.left, y, w, captionH)
            y += captionH
            video.setBounds(ins.left, y, w, maxOf(0, parent.height - ins.bottom - y))
        }

        override fun preferredLayoutSize(parent: Container): Dimension {
            val ins = parent.insets
            val sizes = parent.components.map { it.preferredSize }
            return Dimension(
                sizes.maxOf { it.width } + ins.left + ins.right,
                sizes.sumOf { it.height } + gap + ins.top + ins.bottom,
            )
        }

        override fun minimumLayoutSize(parent: Container) = preferredLayoutSize(parent)
        override fun addLayoutComponent(name: String?, comp: Component?) {}
        override fun removeLayoutComponent(comp: Component?) {}
    }

    /** Opens the website guide that explains both ways. */
    private fun learnMoreLink() = JLabel(I8N.text("VIDEO_WAYS_MORE")).apply {
        foreground = settingsAccentColor()
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) = openInDefaultBrowser(VIDEO_WAYS_GUIDE_URL)
        })
    }

    private companion object {
        /** Window height at 100%: the two cards then share the space left over equally. */
        const val HEIGHT = 443
    }
}
