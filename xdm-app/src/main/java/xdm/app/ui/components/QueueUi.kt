package xdm.app.ui.components

import xdm.app.AppContext
import xdm.app.I8N.text
import xdm.app.NamedQueue
import xdm.app.NamedQueues
import xdm.app.ui.screens.settings.count
import xdm.app.ui.screens.settings.countSpinner
import xdm.app.ui.screens.settings.rounded
import xdm.app.ui.screens.settings.settingsButton
import xdm.app.utils.ScaledEmptyBorder
import xdm.app.utils.px
import xdm.app.utils.scaledInsets
import xdm.app.utils.scaledSize
import xdm.manager.DbRecord
import xdm.manager.RecordStatus
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dialog
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Window
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Locale
import java.util.UUID
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JRadioButtonMenuItem
import javax.swing.JSpinner
import javax.swing.JTextField
import javax.swing.SpinnerNumberModel

/** "Queue [Main queue ▾]" for the download dialogs. Takes no room while there are no named queues. */
class QueueChooser : JPanel() {
    private val queues = NamedQueues.all
    private val combo = rounded(JComboBox((listOf(text("QUEUE_MAIN")) + queues.map { it.name }).toTypedArray()))

    /** Null for the main queue. */
    val selectedId: String? get() = queues.getOrNull(combo.selectedIndex - 1)?.id

    init {
        isOpaque = false
        isVisible = queues.isNotEmpty()
        layout = BoxLayout(this, BoxLayout.X_AXIS)
        combo.name = "ND_QUEUE"
        add(Box.createRigidArea(scaledSize(12, 0)))
        add(JLabel(text("QUEUE")))
        add(Box.createRigidArea(scaledSize(8, 0)))
        add(combo.apply { maximumSize = preferredSize })
        maximumSize = preferredSize
    }

    /** Runs [add], which adds downloads, so that they join the picked queue. */
    fun <T> addTo(add: () -> T): T = AppContext.downloader.addTo(selectedId, add)
}

/** The "Queue" submenu of the download menu. Null when none of [entries] is unfinished. */
fun queueSubmenu(entries: List<DbRecord>, window: () -> Window?): JMenu? {
    val ids = entries.filter { it.status != RecordStatus.FINISHED }.map { it.id }
    if (ids.isEmpty()) return null
    val current = entries.map { NamedQueues.byId(it.queueId)?.id }.distinct().singleOrNull()
    val same = entries.map { NamedQueues.byId(it.queueId)?.id }.distinct().size == 1
    val group = ButtonGroup()
    return JMenu(text("QUEUE")).apply {
        name = "QUEUE"
        fun choice(label: String, id: String?) = add(JRadioButtonMenuItem(label, same && current == id).apply {
            group.add(this)
            addActionListener { AppContext.downloader.setQueue(ids, id) }
        })
        choice(text("QUEUE_MAIN"), null)
        NamedQueues.all.forEach { choice(it.name, it.id) }
        addSeparator()
        add(JMenuItem(text("QUEUE_NEW")).apply {
            addActionListener {
                QueueDialog(window(), null).showDialog()?.let { AppContext.downloader.setQueue(ids, it.id) }
            }
        })
    }
}

/** Start or Stop, Edit and Delete for a queue in the sidebar. */
fun queueMenu(queue: NamedQueue, window: () -> Window?): JPopupMenu = JPopupMenu().apply {
    fun item(id: String, action: () -> Unit) = add(JMenuItem(text(id)).apply {
        name = id
        addActionListener { action() }
    })
    if (NamedQueues.isRunning(queue.id)) item("QUEUE_STOP") { NamedQueues.stop(queue.id) }
    else item("QUEUE_START") { NamedQueues.start(queue.id) }
    addSeparator()
    item("CAT_EDIT") { QueueDialog(window(), queue).showDialog() }
    item("CAT_DELETE") {
        if (MessageBox.confirm(window(), text("QUEUE_DELETE"), text("QUEUE_DELETE_MSG").format(queue.name))) {
            NamedQueues.delete(queue.id)
        }
    }
}

/** Adds a queue, or edits [existing]. */
class QueueDialog(parent: Window?, private val existing: NamedQueue?) :
    JDialog(parent, text(if (existing == null) "QUEUE_NEW_TITLE" else "QUEUE_EDIT_TITLE"), Dialog.ModalityType.APPLICATION_MODAL) {
    private val txtName = rounded(JTextField(existing?.name.orEmpty())).apply { columns = 18; name = "QUEUE_NAME" }
    private val spnMax = countSpinner(MAX_ACTIVE).apply { count = existing?.maxActive ?: 1 }
    private val start = TimeRow("QUEUE_START_AT", existing?.startAt, 2 * 60)
    private val stop = TimeRow("QUEUE_STOP_AT", existing?.stopAt, 8 * 60)
    private val days = DayOfWeek.entries.map {
        JCheckBox(it.getDisplayName(TextStyle.SHORT, Locale.getDefault()), it.value in (existing?.days ?: (1..7).toSet()))
    }
    private var result: NamedQueue? = null

    /** A check box that switches an hour:minute pair on. */
    private inner class TimeRow(label: String, minutes: Int?, default: Int) : JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)) {
        private val hour = field((minutes ?: default) / 60, 23)
        private val minute = field((minutes ?: default) % 60, 59)
        val box = JCheckBox(text(label), minutes != null).apply { addActionListener { sync() } }
        val value: Int? get() = if (box.isEnabled && box.isSelected) (hour.value as Int) * 60 + minute.value as Int else null

        init {
            isOpaque = false
            add(hour)
            add(JLabel(" : "))
            add(minute)
        }

        private fun field(value: Int, max: Int) = JSpinner(SpinnerNumberModel(value, 0, max, 1)).apply {
            editor = JSpinner.NumberEditor(this, "00")
            (editor as JSpinner.DefaultEditor).textField.columns = 2
        }

        fun enableFields() {
            hour.isEnabled = box.isEnabled && box.isSelected
            minute.isEnabled = hour.isEnabled
        }
    }

    init {
        val form = JPanel(GridBagLayout()).apply { border = ScaledEmptyBorder(14, 16, 4, 16) }
        var row = 0
        fun addRow(label: Component, field: Component) {
            form.add(label, GridBagConstraints().apply {
                gridx = 0; gridy = row; anchor = GridBagConstraints.WEST; insets = scaledInsets(5, 0, 5, 12)
            })
            form.add(field, GridBagConstraints().apply {
                gridx = 1; gridy = row; weightx = 1.0; anchor = GridBagConstraints.WEST; insets = scaledInsets(5, 0, 5, 0)
            })
            row++
        }
        addRow(JLabel(text("CAT_NAME")), txtName)
        addRow(JLabel(text("QUEUE_MAX")), spnMax)
        addRow(start.box, start)
        addRow(stop.box, stop)
        addRow(JLabel(text("QUEUE_DAYS")), JPanel(FlowLayout(FlowLayout.LEFT, 4.px, 0)).apply {
            isOpaque = false
            days.forEach { add(it) }
        })
        val save = settingsButton(text("DESC_SAVE_Q")) { onSave() }
        rootPane.defaultButton = save
        layout = BorderLayout()
        add(form, BorderLayout.CENTER)
        add(Box.createHorizontalBox().apply {
            border = ScaledEmptyBorder(8, 16, 14, 16)
            add(Box.createHorizontalGlue())
            add(settingsButton(text("ND_CANCEL")) { dispose() })
            add(Box.createRigidArea(scaledSize(10, 0)))
            add(save)
        }, BorderLayout.SOUTH)
        defaultCloseOperation = DISPOSE_ON_CLOSE
        sync()
        pack()
        isResizable = false
        setLocationRelativeTo(parent)
    }

    /** A stop time and days only mean something with a start time. */
    private fun sync() {
        stop.box.isEnabled = start.box.isSelected
        days.forEach { it.isEnabled = start.box.isSelected }
        start.enableFields()
        stop.enableFields()
    }

    private fun onSave() {
        val name = txtName.text.trim()
        val picked = days.indices.filter { days[it].isSelected }.map { it + 1 }.toSet()
        val problem = when {
            name.isEmpty() -> "MSG_CAT_NAME_MISSING"
            NamedQueues.all.any { it.id != existing?.id && it.name.equals(name, true) } || name.equals(text("QUEUE_MAIN"), true) ->
                "QUEUE_NAME_TAKEN"
            start.value != null && picked.isEmpty() -> "MSG_SHD_MESSAGE1"
            else -> null
        }
        if (problem != null) return MessageBox.show(this, title, text(problem))
        result = NamedQueue(
            id = existing?.id ?: UUID.randomUUID().toString(), name = name, maxActive = spnMax.count,
            startAt = start.value, stopAt = stop.value, days = picked.ifEmpty { (1..7).toSet() },
        ).also { NamedQueues.save(it) }
        dispose()
    }

    /** Blocks until closed; the saved queue, or null when cancelled. */
    fun showDialog(): NamedQueue? {
        isVisible = true
        return result
    }

    private companion object {
        const val MAX_ACTIVE = 20
    }
}
