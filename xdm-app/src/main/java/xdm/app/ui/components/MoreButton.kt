package xdm.app.ui.components

import xdm.app.I8N.text
import xdm.app.ui.screens.settings.settingsAccentColor
import xdm.app.utils.RemixIcon
import xdm.app.utils.createIcon
import javax.swing.JButton
import javax.swing.JCheckBoxMenuItem
import javax.swing.JFrame
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

/**
 * A progress window's "More" button: a menu with "Show details" (checked while the window shows its
 * details: the segment table or the torrent tabs) and "Speed limit…", which opens the download's speed limit
 * card over [frame] ([SpeedLimitPane]). The menu is built on each click, so the check and the speed glyph's
 * color (accent while a limit applies) are current. [addItems] adds the window's own items at the end.
 */
fun moreButton(
    frame: JFrame, id: Long, detailsShown: () -> Boolean, addItems: (JPopupMenu) -> Unit = {}, showDetails: (Boolean) -> Unit,
): JButton {
    val speed = SpeedLimitPane.install(frame, id)
    return JButton(text("TW_MORE")).apply {
        addActionListener {
            val menu = JPopupMenu()
            menu.add(JCheckBoxMenuItem(text("PROGRESS_SHOW_DETAILS"), detailsShown()).apply {
                addActionListener { showDetails(isSelected) }
            })
            menu.add(JMenuItem(text("SPEED_LIMIT_MENU")).apply {
                icon = createIcon(
                    RemixIcon.DASHBOARD_2_FILL, 16, if (SpeedLimitPane.isLimited(id)) settingsAccentColor() else null,
                )
                addActionListener { speed.open() }
            })
            addItems(menu)
            menu.show(this, 0, height)
        }
    }
}
