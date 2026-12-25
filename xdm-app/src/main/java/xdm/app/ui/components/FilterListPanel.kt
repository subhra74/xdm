package xdm.app.ui.components


import xdm.app.AppContext
import xdm.app.I8N.text
import xdm.app.NamedQueues
import xdm.app.displayName
import xdm.app.utils.RemixIcon
import xdm.app.utils.ScaledEmptyBorder
import xdm.app.utils.createIcon
import xdm.app.utils.openInDefaultBrowser
import xdm.app.utils.px
import xdm.manager.DbRecord
import xdm.manager.DownloadCategory
import xdm.manager.RecordStatus
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.font.TextAttribute
import java.awt.geom.RoundRectangle2D
import javax.swing.*
import javax.swing.border.MatteBorder

/**
 * The main window's sidebar: a "Library" section filtering by download state and a "File types"
 * section filtering by category, each row showing how many downloads it matches.
 */
class FilterListPanel(
    val stateChanged: (FilterState) -> Unit,
    val categoryChanged: (DownloadCategory?) -> Unit,
    val queueChanged: (String?) -> Unit = {}
) :
    JPanel() {
    private val jsp: JScrollPane
    private val root: JPanel
    private val catFilterModel = DefaultListModel<FilterItem>()
    private val catFilterList: JList<FilterItem>
    private val stateFilterList: JList<FilterItem>
    private val queueModel = DefaultListModel<FilterItem>()
    private val queueList: JList<FilterItem>

    /** Unfinished downloads by queue id; null is all of them. */
    private var queueCounts = emptyMap<String?, Int>()

    private var stateCounts = emptyMap<FilterState, Int>()

    /** Keyed by category id; null is "All types". */
    private var categoryCounts = emptyMap<String?, Int>()
    private var countSource: (() -> List<DbRecord>)? = null

    /** Downloads report progress many times a second; recount at most a few times a second. */
    private val countTimer = Timer(250) { recount() }.apply { isRepeats = false }

    /** The config's categories as the rows were last built from; the config listener compares against it. */
    private var shownCategories = emptyList<DownloadCategory>()

    init {
        val stateFilterModel = DefaultListModel<FilterItem>()
        stateFilterList = sidebarList(stateFilterModel)
        stateFilterModel.addElement(
            FilterItem.State(
                FilterState.All, text("CAT_ALL"),
                makeIcon(RemixIcon.ARROW_DOWN_CIRCLE_LINE, false),
                makeIcon(RemixIcon.ARROW_DOWN_CIRCLE_FILL, true)
            )
        )
        stateFilterModel.addElement(
            FilterItem.State(
                FilterState.Incomplete,
                text("CAT_INCOMPLETE"),
                makeIcon(RemixIcon.PROGRESS_2_LINE, false),
                makeIcon(RemixIcon.PROGRESS_2_FILL, true)
            )
        )
        stateFilterModel.addElement(
            FilterItem.State(
                FilterState.Completed,
                text("CAT_FINISHED"),
                makeIcon(RemixIcon.CHECKBOX_CIRCLE_LINE, false),
                makeIcon(RemixIcon.CHECKBOX_CIRCLE_FILL, true)
            )
        )

        fillCategories()
        catFilterList = sidebarList(catFilterModel)
        queueList = sidebarList(queueModel)
        // Before the first fill, so no change is missed; the schedule starts and stops queues on its own thread.
        NamedQueues.addListener { SwingUtilities.invokeLater { reloadQueues() } }
        fillQueues()

        val box = FilterBox().apply {
            add(sectionLabel(text("CAT_SECTION_LIBRARY")))
            add(stateFilterList)
            add(Box.createVerticalStrut(14.px))
            add(queueHeader())
            add(queueList)
            add(Box.createVerticalStrut(14.px))
            add(sectionLabel(text("CAT_SECTION_TYPES")))
            add(catFilterList)
            border = ScaledEmptyBorder(14, 2, 14, 2)
            isOpaque = true
            background = AppTheme.sidebarBackground
        }

        jsp = JScrollPane(box).apply {
            border = BorderFactory.createEmptyBorder()
            // The rows never fill the sidebar's height, so the viewport has to carry the
            // same colour as the panel -- otherwise the strip below the last row shows the
            // scroll pane's own background instead.
            isOpaque = true
            background = AppTheme.sidebarBackground
            viewport.isOpaque = true
            viewport.background = AppTheme.sidebarBackground
        }

        // The "Feedback / Question?" link stays pinned below the lists rather than scrolling with them.
        root = JPanel(BorderLayout()).apply {
            add(jsp, BorderLayout.CENTER)
            add(feedbackLink(), BorderLayout.SOUTH)
            border = MatteBorder(0, 0, 0, 1, AppTheme.sidebarBorder)
            background = AppTheme.sidebarBackground
        }

        stateFilterList.selectedIndex = 0
        catFilterList.selectedIndex = 0

        stateFilterList.addListSelectionListener {
            val index = stateFilterList.selectedIndex
            if (index != -1) {
                val state = stateFilterModel[index] as FilterItem.State
                stateChanged(state.state)
            }
        }

        catFilterList.addListSelectionListener {
            val index = catFilterList.selectedIndex
            if (index != -1) {
                val category = catFilterModel[index] as FilterItem.Category
                categoryChanged(category.category)
            }
        }

        queueList.selectedIndex = 0
        queueList.addListSelectionListener {
            (queueList.selectedValue as? FilterItem.Queue)?.let { queueChanged(it.queue?.id) }
        }
        queueList.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = popup(e)
            override fun mouseReleased(e: MouseEvent) = popup(e)

            private fun popup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val index = queueList.locationToIndex(e.point)
                if (index == -1 || !queueList.getCellBounds(index, index).contains(e.point)) return
                val queue = (queueModel[index] as FilterItem.Queue).queue ?: return
                queueList.selectedIndex = index
                queueMenu(queue) { SwingUtilities.getWindowAncestor(root) }.show(queueList, e.x, e.y)
            }
        })
        // Categories change from Settings and from a download dialog's + button; follow the config
        // rather than either caller. The listener may fire on any thread, and fires for every config
        // change, so only rebuild when the category list itself differs. The main window lives as
        // long as the app, so the listener is never removed.
        AppContext.config.addChangeListener {
            SwingUtilities.invokeLater {
                if (AppContext.config.categories != shownCategories) reloadCategories()
            }
        }
    }

    /**
     * Sets where the row counts come from and counts once; [scheduleRecount] then refreshes them
     * whenever the list changes. Call on the EDT.
     */
    fun countsFrom(source: () -> List<DbRecord>) {
        countSource = source
        recount()
    }

    fun scheduleRecount() {
        if (!countTimer.isRunning) countTimer.start()
    }

    private fun recount() {
        val records = countSource?.invoke() ?: return
        val finished = records.count { it.status == RecordStatus.FINISHED }
        stateCounts = mapOf(
            FilterState.All to records.size,
            FilterState.Incomplete to records.size - finished,
            FilterState.Completed to finished
        )
        val counts = HashMap<String?, Int>()
        counts[null] = records.size
        for (cat in AppContext.config.categories) {
            counts[cat.id] = records.count { it.categoryId == cat.id }
        }
        categoryCounts = counts
        val unfinished = records.filter { it.status != RecordStatus.FINISHED }
        queueCounts = NamedQueues.all.associate { q -> q.id to unfinished.count { it.queueId == q.id } } + (null to unfinished.size)
        queueList.repaint()
        stateFilterList.repaint()
        catFilterList.repaint()
    }

    private fun countOf(item: FilterItem): Int? = when (item) {
        is FilterItem.State -> stateCounts[item.state]
        is FilterItem.Category -> categoryCounts[item.category?.id]
        is FilterItem.Queue -> queueCounts[item.queue?.id]
    }

    /** "Queues" with a + button; the rows below it only show once there is a named queue. */
    private fun queueHeader(): JComponent = JPanel(BorderLayout()).apply {
        isOpaque = false
        alignmentX = 0f
        add(sectionLabel(text("QUEUES")).apply { border = ScaledEmptyBorder(0, 18, 0, 10) }, BorderLayout.CENTER)
        add(JButton(createIcon(RemixIcon.ADD_LINE, 14, AppTheme.sidebarIcon)).apply {
            name = "QUEUE_NEW"
            putClientProperty("JButton.buttonType", "toolBarButton")
            toolTipText = text("QUEUE_NEW_TITLE")
            accessibleContext.accessibleName = text("QUEUE_NEW_TITLE")
            addActionListener { QueueDialog(SwingUtilities.getWindowAncestor(root), null).showDialog() }
        }, BorderLayout.EAST)
        border = ScaledEmptyBorder(0, 0, 4, 12)
        maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    /** A running queue shows the play glyph in the accent colour, a stopped one the pause glyph. */
    private fun fillQueues() {
        queueModel.clear()
        val dot = CategoryDotIcon(AppTheme.tileHue(null))
        queueModel.addElement(FilterItem.Queue(null, text("QUEUE_ALL"), dot, dot))
        for (queue in NamedQueues.all) {
            val icon = if (NamedQueues.isRunning(queue.id)) makeIcon(RemixIcon.PLAY_CIRCLE_LINE, true)
            else makeIcon(RemixIcon.PAUSE_CIRCLE_LINE, false)
            queueModel.addElement(FilterItem.Queue(queue, queue.name, icon, icon))
        }
        queueList.isVisible = NamedQueues.all.isNotEmpty()
    }

    /** As [reloadCategories]: keeps the selected queue while it exists. */
    private fun reloadQueues() {
        val selectedId = (queueList.selectedValue as? FilterItem.Queue)?.queue?.id
        fillQueues()
        queueList.putClientProperty(FilterListRenderer.HOVER_INDEX, -1)
        queueList.selectedIndex = (0 until queueModel.size())
            .firstOrNull { (queueModel[it] as FilterItem.Queue).queue?.id == selectedId } ?: 0
        recount()
        // The rows name their queue, so they are redrawn too.
        queueChanged((queueList.selectedValue as FilterItem.Queue).queue?.id)
        root.revalidate()
    }

    private fun fillCategories() {
        shownCategories = AppContext.config.categories
        catFilterModel.clear()
        val allDot = CategoryDotIcon(AppTheme.tileHue(null))
        catFilterModel.addElement(FilterItem.Category(null, text("CAT_ALL_TYPES"), allDot, allDot))
        for (cat in AppContext.config.categories) {
            val dot = CategoryDotIcon(AppTheme.categoryColor(cat))
            catFilterModel.addElement(FilterItem.Category(cat, cat.displayName, dot, dot))
        }
    }

    /**
     * Rebuilds the category rows from the config after its category list changes.
     * Keeps the current selection when that category still exists, otherwise falls back
     * to "All types" so the list never shows a filter the user can no longer see.
     */
    private fun reloadCategories() {
        val selectedId = (catFilterList.selectedValue as? FilterItem.Category)?.category?.id
        fillCategories()
        // The hovered row may have moved or gone; the next mouse move sets it again.
        catFilterList.putClientProperty(FilterListRenderer.HOVER_INDEX, -1)
        val index = (0 until catFilterModel.size())
            .firstOrNull { (catFilterModel[it] as FilterItem.Category).category?.id == selectedId }
            ?: 0
        catFilterList.selectedIndex = index
        recount()
        // Notify unconditionally: when the index is unchanged the selection listener does
        // not fire, but the category behind it may have been edited, so the list still
        // needs to re-filter and repaint its icons.
        categoryChanged((catFilterModel[index] as FilterItem.Category).category)
    }

    /**
     * A sidebar list: reports an unbounded maximum width but its natural height. Inside the
     * vertical [FilterBox] a plain JList would be capped at its preferred width, leaving the
     * selection pill stopping short of the sidebar's edge; the height stays preferred so the
     * two stacked lists do not share out the leftover vertical space between them. Tracks the
     * row under the mouse for the renderer's hover pill.
     */
    private fun sidebarList(model: DefaultListModel<FilterItem>): JList<FilterItem> =
        object : JList<FilterItem>(model) {
            override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
        }.apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            isOpaque = false
            cellRenderer = FilterListRenderer(::countOf)
            alignmentX = 0f
            // Side padding so the pill floats clear of the panel edges.
            border = ScaledEmptyBorder(0, 10, 0, 10)
            val hover = object : MouseAdapter() {
                override fun mouseMoved(e: MouseEvent) = setHover(locationToIndex(e.point).takeIf {
                    it != -1 && getCellBounds(it, it).contains(e.point)
                } ?: -1)

                override fun mouseExited(e: MouseEvent) = setHover(-1)

                private fun setHover(index: Int) {
                    if (getClientProperty(FilterListRenderer.HOVER_INDEX) != index) {
                        putClientProperty(FilterListRenderer.HOVER_INDEX, index)
                        repaint()
                    }
                }
            }
            addMouseListener(hover)
            addMouseMotionListener(hover)
        }

    /** The small spaced-out uppercase caption above each section, lined up with the row text. */
    private fun sectionLabel(title: String): JLabel = JLabel(title.uppercase()).apply {
        font = font.deriveFont(Font.BOLD, 9.0f.px).deriveFont(mapOf(TextAttribute.TRACKING to 0.08f))
        foreground = AppTheme.sidebarSection
        alignmentX = 0f
        border = ScaledEmptyBorder(0, 18, 8, 10)
    }

    /**
     * The "Feedback / Question?" link at the foot of the sidebar: opens SUPPORT.md on GitHub, which points to the
     * issue tracker first. Drawn as a centred label in a rounded outline with the same width, height and corner
     * radius as a row's pill, so it lines up with the rows. Text and outline are in the accent colour; on hover
     * the box fills with a faint tint of it.
     * The label truncates with an ellipsis instead of widening the sidebar.
     */
    private fun feedbackLink(): JComponent {
        var hovered = false
        val label = JLabel(text("SIDEBAR_FEEDBACK"), SwingConstants.CENTER).apply {
            font = font.deriveFont(Font.PLAIN, font.size2D - 1f)
            foreground = AppTheme.accent
        }
        val card = object : JPanel(BorderLayout()) {
            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
                val stroke = 1f.px
                val inset = stroke / 2.0
                val arc = 14.px.toDouble()
                val shape = RoundRectangle2D.Double(inset, inset, width - stroke.toDouble(), height - stroke.toDouble(), arc, arc)
                val accent = AppTheme.accent
                if (hovered) {
                    g2.color = Color(accent.red, accent.green, accent.blue, 38)
                    g2.fill(shape)
                }
                g2.stroke = BasicStroke(stroke)
                g2.color = accent
                g2.draw(shape)
                g2.dispose()
            }
        }.apply {
            isOpaque = false
            border = ScaledEmptyBorder(9, 8, 9, 8)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            toolTipText = SUPPORT_URL
            add(label, BorderLayout.CENTER)
        }
        card.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e)) openInDefaultBrowser(SUPPORT_URL)
            }

            override fun mouseEntered(e: MouseEvent) = setHover(true)

            override fun mouseExited(e: MouseEvent) = setHover(false)

            private fun setHover(on: Boolean) {
                hovered = on
                card.repaint()
            }
        })
        // 12px sides: the lists' 10px padding plus the box's 2px, so the card lines up with the pills.
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = ScaledEmptyBorder(6, 12, 10, 12)
            add(card)
        }
    }

    /** State rows draw the outlined glyph muted, and the filled one in the accent when selected. */
    private fun makeIcon(icon: RemixIcon, selected: Boolean): Icon =
        createIcon(icon, 16, if (selected) AppTheme.accent else AppTheme.sidebarIcon)

    /**
     * Stretches to the scroll pane's width instead of to the lists' preferred width, so a
     * selected row's pill spans the whole sidebar (less the lists' own side padding) rather
     * than stopping at the end of the longest label.
     */
    private class FilterBox : JPanel(), Scrollable {
        init {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
        }

        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = 24.px
        override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
            visibleRect.height

        override fun getScrollableTracksViewportWidth(): Boolean = true

        /** Fill the viewport when the rows are shorter than it, but scroll when they are not. */
        override fun getScrollableTracksViewportHeight(): Boolean =
            (parent as? JViewport)?.let { it.height > preferredSize.height } ?: false
    }

    val component: Component
        get() = this.root

    private companion object {
        const val SUPPORT_URL = "https://github.com/subhra74/xdm/blob/master/SUPPORT.md"
    }
}
