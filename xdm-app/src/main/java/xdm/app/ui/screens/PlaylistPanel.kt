package xdm.app.ui.screens

import com.formdev.flatlaf.FlatClientProperties
import xdm.app.AppContext
import xdm.app.I8N.text
import xdm.app.ui.components.DestinationPicker
import xdm.app.ui.screens.settings.count
import xdm.app.ui.screens.settings.segmentsSpinner
import xdm.app.utils.RemixIcon
import xdm.app.utils.ScaledEmptyBorder
import xdm.app.utils.createIcon
import xdm.app.utils.px
import xdm.app.utils.sameWidth
import xdm.app.utils.scaledInsets
import xdm.app.utils.scaledSize
import xdm.app.ytdlp.PlaylistPick
import xdm.app.ytdlp.PlaylistWant
import xdm.app.ytdlp.SaveAs
import xdm.app.ytdlp.VideoChoice
import xdm.app.ytdlp.YtDlp
import xdm.app.ytdlp.YtDlpChoices
import xdm.app.ytdlp.YtDlpException
import xdm.app.ytdlp.YtDlpSubtitles
import xdm.app.ytdlp.YtDlpTasks
import xdm.app.ytdlp.YtFormat
import xdm.app.ytdlp.YtInfo
import xdm.app.ytdlp.YtPlaylist
import xdm.app.ytdlp.YtPlaylistEntry
import xdm.core.media.muxer.MuxContainer
import xdm.core.util.FileUtils
import xdm.core.util.FormatHelper
import xdm.core.util.Logger
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.GridLayout
import java.awt.Window
import java.awt.event.ActionEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.AbstractAction
import javax.swing.AbstractCellEditor
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import javax.swing.UIManager
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellEditor
import javax.swing.table.TableCellRenderer

/**
 * The Video download dialog's playlist page: the entries of a playlist read with `--flat-playlist`
 * as a table (checkbox, title with number and length, and a format button). Ticked entries are read
 * in the background ([LOOKUPS] yt-dlp runs at a time, playlist order); a read entry's button shows
 * the format it gets and its size. Download adds each ticked entry in playlist order like a single
 * video ([YtDlpTasks.build]), reusing those reads ([resolveRow]: one run per entry); links that
 * expire while a download waits in the queue are renewed by [xdm.app.ytdlp.YtDlpRefresh].
 *
 * Defaults (Default quality, which includes audio only, and Default container) pick each entry's
 * format ([YtDlpChoices.pick]). An entry's format button opens the details card, where its video,
 * audio, container and file name can be chosen ([Row.custom], [Row.customName]); the defaults then
 * no longer change it. Not offered yet: subtitles and thumbnails.
 *
 * EDT only, except the reads and the adding, which report back with invokeLater. [stop] (the dialog
 * closed, or Back) ends both; downloads already added stay.
 */
internal class PlaylistPanel(
    owner: Window,
    private val playlist: YtPlaylist,
    pageUrl: String,
    private val onBack: () -> Unit,
    private val onOnlyVideo: (String) -> Unit,
) : JPanel(CardLayout()) {

    private class Row(val entry: YtPlaylistEntry) : SubtitleGroup {
        @Volatile var checked = entry.unavailable == null
        @Volatile override var info: YtInfo? = null
        @Volatile var error: String? = null
        @Volatile var looking = false

        override val title: String get() = entry.title
        override val readError: String? get() = error
        override val reading: Boolean get() = looking
        override val readable: Boolean get() = entry.unavailable == null
        @Volatile var queued = false
        @Volatile var added = false

        /** EDT only: what the defaults give this entry. */
        var pick: PlaylistPick? = null

        /** EDT only: the format chosen on the details card, which the defaults no longer change; null follows them. */
        var custom: VideoChoice? = null

        /** EDT only: the file name typed on the details card (its extension follows the container); null for the default. */
        var customName: String? = null

        /** EDT only: what Download gets. */
        val choice: VideoChoice? get() = custom ?: pick?.choice
        val isCustom: Boolean get() = custom != null || customName != null

        val selectable get() = entry.unavailable == null && !added
        val wanted get() = checked && selectable

        /** Being read, or waiting to be: its format button says "Loading…". */
        val loading get() = info == null && error == null && (looking || (wanted && queued))
    }

    private val rows = playlist.entries.map { Row(it) }
    private val shown = ArrayList<Row>(rows)

    // ---- list card ------------------------------------------------------------------------

    private val chkAll = JCheckBox(text("VD_PL_SELECT_ALL"))
    /** Asks for no width: in the tab strip it takes what is left, ending in "…" ([videosBar]). */
    private val lblTitle = object : JLabel(text("VD_PL_TITLE").format(playlist.title, rows.size)) {
        override fun getPreferredSize(): Dimension = Dimension(0, super.getPreferredSize().height)
        override fun getMinimumSize(): Dimension = preferredSize
    }
    private val txtFilter = JTextField().apply {
        columns = 14
        putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, text("VD_PL_FILTER"))
        putClientProperty(FlatClientProperties.STYLE, "arc: 10")
    }
    private val model = RowsModel()
    private val table = object : JTable(model) {
        override fun getToolTipText(e: MouseEvent): String? {
            val i = rowAtPoint(e.point).takeIf { it >= 0 } ?: return null
            val r = shown[i]
            return r.error ?: r.entry.title
        }
    }
    private val cmbQuality = JComboBox(QUALITIES.map { qualityLabel(it) }.toTypedArray())
    private val cmbContainer = JComboBox<String>()
    private val picker = DestinationPicker(owner, capture = true)
    private val chkSubfolder = JCheckBox(text("VD_PL_SUBFOLDER"), true)
    private val chkNumber = JCheckBox(text("VD_PL_NUMBER"))
    private val spnSegments = segmentsSpinner().apply { count = AppContext.config.maxSegments }
    /** Beside Back: what is ticked and its size; while sizes load, with [barLoading] after it. */
    private val lblStatus = JLabel(" ")

    /** Shown while sizes load: Download waits until every ticked entry is read. */
    private val barLoading = JProgressBar().apply {
        preferredSize = Dimension(100.px, 4.px)
        maximumSize = preferredSize
    }
    private val btnBack = JButton(text("CS_BACK"))
    private val btnCancel = JButton(text("ND_CANCEL"))
    private val btnDownload = JButton(" ")

    // ---- details card ---------------------------------------------------------------------

    /** The entry the details card shows; null while the list shows. */
    private var detailRow: Row? = null
    private val btnDetailsBack = JButton(text("CS_BACK"), createIcon(RemixIcon.ARROW_LEFT_LINE, 16))
    private val btnDetailsDone = JButton(text("CS_BACK"))
    private val lblDetailsTitle = JLabel()
    private val lblDetailsSub = JLabel()
    private val btnPrev = JButton(createIcon(RemixIcon.ARROW_UP_S_LINE, 16)).apply { toolTipText = text("VD_PL_PREV") }
    private val btnNext = JButton(createIcon(RemixIcon.ARROW_DOWN_S_LINE, 16)).apply { toolTipText = text("VD_PL_NEXT") }
    private val cmbMode = JComboBox(arrayOf(text("VD_PL_VIDEO_AUDIO"), text("VD_PL_AUDIO")))
    private val cmbVideo = JComboBox<YtFormat>()
    private val cmbAudio = JComboBox<YtFormat>()
    private val cmbFormatContainer = JComboBox<String>()
    private val lblHint = JLabel(" ")
    private val txtName = JTextField()
    private val btnUseDefault = JButton().apply {
        putClientProperty(FlatClientProperties.BUTTON_TYPE, FlatClientProperties.BUTTON_TYPE_BORDERLESS)
    }
    private val detailsBody = JPanel(CardLayout())
    private val lblMessage = JLabel(" ", SwingConstants.CENTER)
    private val barMessage = JProgressBar().apply { isIndeterminate = true; preferredSize = Dimension(100.px, 4.px) }
    private val btnRetry = JButton(text("VD_PL_RETRY"))
    private var filling = false

    private val pool: ExecutorService = Executors.newFixedThreadPool(LOOKUPS) { r ->
        Thread(r, "yt-dlp-playlist").apply { isDaemon = true }
    }
    private val cancelled = AtomicBoolean()
    private val processes = ConcurrentHashMap.newKeySet<AtomicReference<Process?>>()
    @Volatile private var adding = false
    private var settingCombos = false

    /** The entries' reads kept on disk for their subtitles ([YtDlpSubtitles]); deleted in [stop]. */
    private val spools = ConcurrentHashMap.newKeySet<File>()

    private val subtitles = SubtitlesPanel(object : SubtitlesPanel.Host {
        override val groups: List<SubtitleGroup> get() = rows
        override fun read(group: SubtitleGroup) = read(group as Row, retry = group.error != null)
        override fun videoFileName(group: SubtitleGroup): String? {
            val row = group as Row
            val info = row.info ?: return null
            val choice = row.choice ?: return null
            return videoName(info, choice, row.entry.index, row.customName, chkNumber.isSelected)
        }
        override fun targetFolder(group: SubtitleGroup): String = playlistFolder()
        override val categoryId: String? get() = picker.selectedCategory?.id
        override fun wantedGroups(): List<SubtitleGroup> =
            rows.filter { it.checked && it.readable }.ifEmpty { rows.filter { it.readable } }
        override fun readQueued(group: SubtitleGroup) = readInPool(group as Row)
    }, single = false, barOutside = true)
    private val tabs = JTabbedPane()

    /** The button that sends the dialog's Enter to Download (Back on the details card). */
    val defaultButton: JButton get() = if (detailRow != null) btnDetailsDone else btnDownload

    init {
        add(listCard(pageUrl), CARD_LIST)
        add(detailsCard(), CARD_DETAILS)
        setupTable()

        cmbQuality.selectedIndex = lastQuality
        fillContainers()
        cmbQuality.addActionListener {
            if (settingCombos) return@addActionListener
            lastQuality = cmbQuality.selectedIndex.coerceAtLeast(0)
            fillContainers()
            settingsChanged()
        }
        cmbContainer.addActionListener {
            if (settingCombos) return@addActionListener
            if (quality().audio) lastAudioContainer = cmbContainer.selectedIndex.coerceAtLeast(0)
            else lastVideoContainer = cmbContainer.selectedIndex.coerceAtLeast(0)
            settingsChanged()
        }
        chkAll.addActionListener { selectAll(chkAll.isSelected) }
        txtFilter.document.addDocumentListener(onChange { filter() })
        btnBack.addActionListener { onBack() }
        btnCancel.addActionListener { SwingUtilities.getWindowAncestor(this)?.dispose() }
        btnDownload.addActionListener { download() }
        wireDetails()

        picker.reset(sampleName(), pageUrl, pageUrl)
        settingsChanged()
        queueLookups()
    }

    // ---- layout ---------------------------------------------------------------------------

    private fun listCard(pageUrl: String): JPanel = JPanel(BorderLayout()).apply {
        border = ScaledEmptyBorder(4, 4, 4, 4)
        tabs.addTab(text("VD_TAB_VIDEOS"), JPanel(BorderLayout()).apply {
            border = ScaledEmptyBorder(6, 0, 0, 0)
            header(pageUrl)?.let { add(it, BorderLayout.NORTH) }
            add(JScrollPane(table), BorderLayout.CENTER)
        })
        tabs.addTab(text("VD_TAB_SUBTITLES"), subtitles)
        // Each tab's filter row sits in the tab strip, beside the tabs, so the lists keep their height.
        val bars = CardLayout()
        val bar = JPanel(bars).apply {
            isOpaque = false
            border = ScaledEmptyBorder(0, 12, 0, 0)
            add(videosBar(), "videos")
            add(JPanel(BorderLayout()).apply { isOpaque = false; add(subtitles.toolbar, BorderLayout.EAST) }, "subtitles")
        }
        tabs.putClientProperty(FlatClientProperties.TABBED_PANE_TRAILING_COMPONENT, bar)
        tabs.addChangeListener {
            bars.show(bar, if (tabs.selectedIndex == 1) "subtitles" else "videos")
            if (tabs.selectedIndex == 1) subtitles.refresh()
        }
        add(tabs, BorderLayout.CENTER)
        add(options(), BorderLayout.SOUTH)
    }

    /** The "only this video" banner for a link to one video inside the playlist; null otherwise. */
    private fun header(pageUrl: String): JPanel? {
        val one = playlist.entryNamedBy(pageUrl) ?: return null
        return JPanel(BorderLayout()).apply {
            border = ScaledEmptyBorder(0, 0, 6, 0)
            add(JPanel(BorderLayout(10.px, 0)).apply {
                putClientProperty(FlatClientProperties.STYLE, "background: darken(@background,4%); arc: 10")
                border = ScaledEmptyBorder(6, 10, 6, 6)
                add(JLabel(text("VD_PL_ONE_VIDEO").format(one.title)), BorderLayout.CENTER)
                add(JButton(text("VD_PL_ONLY_THIS")).apply { addActionListener { onOnlyVideo(one.url!!) } }, BorderLayout.EAST)
            }, BorderLayout.CENTER)
        }
    }

    /**
     * Select all, the playlist's title and the filter, in the tab strip. The title asks for no width,
     * so a long one never squeezes the tabs: it takes what the strip has left, ending in "…".
     */
    private fun videosBar(): JPanel = JPanel(BorderLayout(10.px, 0)).apply {
        isOpaque = false
        add(chkAll, BorderLayout.WEST)
        lblTitle.toolTipText = playlist.title
        lblTitle.foreground = muted()
        add(lblTitle, BorderLayout.CENTER)
        add(JPanel(java.awt.GridBagLayout()).apply {
            isOpaque = false
            add(txtFilter)
        }, BorderLayout.EAST)
    }

    private fun options(): JPanel {
        val p = JPanel(GridBagLayout()).apply { border = ScaledEmptyBorder(8, 0, 0, 0) }
        fun at(x: Int, y: Int, w: Int = 1, weightX: Double = 0.0) = GridBagConstraints().apply {
            gridx = x; gridy = y; gridwidth = w; weightx = weightX
            fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.WEST
            insets = scaledInsets(2, 0, 2, 10)
        }
        // Two columns: the defaults on the left take the spare width and shrink first; Category and
        // Save to on the right keep their fixed width.
        // Asks for little width, so the row fits with the picker at its own size: a GridBag row wider
        // than its panel falls back to every part's minimum (this one's being nothing). The spare
        // width goes to it (weightx).
        val defaults = object : JPanel(GridBagLayout()) {
            override fun getPreferredSize(): Dimension = super.getPreferredSize().let { Dimension(minOf(it.width, 200.px), it.height) }
            override fun getMinimumSize(): Dimension = Dimension(0, super.getMinimumSize().height)
        }
        fun default(key: String, tip: String, combo: JComponent, y: Int) {
            combo.toolTipText = text(tip)
            defaults.add(JLabel(text(key)).apply { toolTipText = text(tip) }, GridBagConstraints().apply {
                gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; insets = scaledInsets(5, 0, 5, 10)
            })
            combo.minimumSize = Dimension(60.px, combo.preferredSize.height)
            defaults.add(combo, GridBagConstraints().apply {
                gridx = 1; gridy = y; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = scaledInsets(5, 0, 5, 0)
            })
        }
        default("VD_PL_QUALITY", "VD_PL_DEFAULT_QUALITY", cmbQuality, 0)
        default("VD_PL_CONTAINER", "VD_PL_DEFAULT_CONTAINER", cmbContainer, 1)
        p.add(defaults, at(0, 0, weightX = 1.0).apply { insets = scaledInsets(0, 0, 0, 20) })

        val where = JPanel(GridBagLayout())
        picker.addTo(where, firstRow = 0, leftInset = 0)
        p.add(where, at(1, 0).apply { fill = GridBagConstraints.NONE; anchor = GridBagConstraints.EAST; insets = scaledInsets(0, 0, 0, 0) })

        p.add(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            add(chkSubfolder)
            add(Box.createRigidArea(scaledSize(14, 0)))
            add(chkNumber)
            add(Box.createHorizontalGlue())
            add(JLabel(text("ND_SEGMENTS")))
            add(Box.createRigidArea(scaledSize(8, 0)))
            add(spnSegments.apply { maximumSize = preferredSize })
        }, at(0, 3, 2, 1.0))

        sameWidth(btnBack, btnCancel)
        p.add(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            border = ScaledEmptyBorder(6, 0, 0, 0)
            add(btnBack)
            add(Box.createRigidArea(scaledSize(14, 0)))
            // May shrink (ending in "…") so a long message never pushes the buttons out.
            add(lblStatus.apply { foreground = muted(); minimumSize = Dimension(0, 0) })
            add(Box.createRigidArea(scaledSize(8, 0)))
            add(barLoading)
            add(Box.createHorizontalGlue())
            add(btnCancel)
            add(Box.createRigidArea(scaledSize(10, 0)))
            add(btnDownload)
        }, at(0, 5, 2, 1.0).apply { insets = scaledInsets(6, 0, 0, 0) })
        return p
    }

    /**
     * The table: no header or grid, rows as tall as two lines. A click on the checkbox or title ticks
     * the row; the format column is a button (a cell editor, so one click presses it). Space ticks
     * the selected rows; Enter stays the dialog's Download; the context-menu key or Shift+F10 opens
     * the focused row's details.
     */
    private fun setupTable() {
        table.tableHeader = null
        table.setShowGrid(false)
        table.intercellSpacing = Dimension(0, 0)
        table.rowHeight = TitleCell().preferredSize.height
        table.fillsViewportHeight = true
        table.selectionModel.selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
        table.putClientProperty("JTable.autoStartsEdit", false)
        table.putClientProperty("terminateEditOnFocusLost", true)
        table.setDefaultRenderer(java.lang.Boolean::class.java, CheckCell())
        table.columnModel.getColumn(COL_CHECK).apply { minWidth = 30.px; maxWidth = 30.px; preferredWidth = 30.px }
        table.columnModel.getColumn(COL_TITLE).cellRenderer = TitleCell()
        table.columnModel.getColumn(COL_FORMAT).apply {
            minWidth = 220.px; maxWidth = 220.px; preferredWidth = 220.px
            cellRenderer = FormatCell()
            cellEditor = FormatEditor()
        }
        // Tooltips: yt-dlp's reason for a failed entry, and long titles.
        ToolTipManager.sharedInstance().registerComponent(table)

        table.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e) || e.isShiftDown || e.isMetaDown || e.isControlDown) return
                val i = table.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
                if (table.columnAtPoint(e.point) != COL_FORMAT) toggle(listOf(shown[i]))
            }
        })
        table.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when {
                    e.keyCode == KeyEvent.VK_SPACE -> toggle(table.selectedRows.map { shown[it] }).also { e.consume() }
                    e.keyCode == KeyEvent.VK_CONTEXT_MENU || (e.keyCode == KeyEvent.VK_F10 && e.isShiftDown) -> {
                        table.selectionModel.leadSelectionIndex.takeIf { it in shown.indices }?.let { formatClicked(shown[it]) }
                        e.consume()
                    }
                }
            }
        })
        val enter = KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)
        table.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(enter, "xdm-download")
        table.actionMap.put("xdm-download", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) {
                if (btnDownload.isEnabled) btnDownload.doClick()
            }
        })
    }

    private fun detailsCard(): JPanel {
        val p = JPanel(BorderLayout()).apply { border = ScaledEmptyBorder(4, 4, 4, 4) }
        lblDetailsTitle.font = lblDetailsTitle.font.deriveFont(java.awt.Font.BOLD)
        lblDetailsSub.foreground = muted()
        lblDetailsTitle.minimumSize = Dimension(0, 0)
        p.add(JPanel(BorderLayout(10.px, 0)).apply {
            border = ScaledEmptyBorder(0, 0, 12, 0)
            add(btnDetailsBack, BorderLayout.WEST)
            add(JPanel(GridLayout(2, 1, 0, 2.px)).apply {
                add(lblDetailsTitle)
                add(lblDetailsSub)
            }, BorderLayout.CENTER)
            add(JPanel(GridLayout(1, 2, 4.px, 0)).apply {
                add(btnPrev)
                add(btnNext)
            }, BorderLayout.EAST)
        }, BorderLayout.NORTH)

        val form = JPanel(GridBagLayout())
        fun label(s: String, y: Int) = form.add(JLabel(s).apply { horizontalAlignment = SwingConstants.RIGHT }, GridBagConstraints().apply {
            gridx = 0; gridy = y; anchor = GridBagConstraints.EAST; insets = scaledInsets(4, 0, 4, 10)
        })
        fun field(c: JComponent, y: Int) = form.add(c, GridBagConstraints().apply {
            gridx = 1; gridy = y; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = scaledInsets(4, 0, 4, 0)
        })
        listOf(cmbMode, cmbVideo, cmbAudio, cmbFormatContainer).forEach { it.preferredSize = Dimension(200.px, it.preferredSize.height) }
        cmbVideo.renderer = formatRenderer("—") { YtDlpChoices.videoLabel(it) }
        // Nothing to pick when the video file holds its own audio.
        cmbAudio.renderer = formatRenderer(text("VD_PL_AUDIO_IN_VIDEO")) { YtDlpChoices.audioLabel(it) }
        cmbFormatContainer.renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(l: JList<*>?, v: Any?, i: Int, s: Boolean, f: Boolean): Component =
                super.getListCellRendererComponent(l, (v as? String)?.uppercase(Locale.ROOT) ?: v, i, s, f)
        }
        lblHint.foreground = muted()
        label(text("VD_PL_KIND"), 0); field(cmbMode, 0)
        label(text("VD_PL_VIDEO"), 1); field(cmbVideo, 1)
        label(text("VD_PL_STREAM_AUDIO"), 2); field(cmbAudio, 2)
        label(text("VD_PL_CONTAINER"), 3); field(cmbFormatContainer, 3)
        field(lblHint, 4)
        label(text("VD_PL_FILE_NAME"), 5); field(txtName, 5)
        form.add(JPanel(), GridBagConstraints().apply { gridx = 0; gridy = 6; gridwidth = 2; weighty = 1.0; fill = GridBagConstraints.BOTH })
        detailsBody.add(form, BODY_FORM)

        val message = JPanel(GridBagLayout())
        message.add(lblMessage, GridBagConstraints().apply { gridx = 0; gridy = 0; insets = scaledInsets(0, 0, 10, 0) })
        message.add(barMessage, GridBagConstraints().apply { gridx = 0; gridy = 1 })
        message.add(btnRetry, GridBagConstraints().apply { gridx = 0; gridy = 2; insets = scaledInsets(10, 0, 0, 0) })
        detailsBody.add(message, BODY_MESSAGE)
        p.add(detailsBody, BorderLayout.CENTER)

        p.add(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            border = ScaledEmptyBorder(6, 0, 0, 0)
            add(btnUseDefault)
            add(Box.createHorizontalGlue())
            add(btnDetailsDone)
        }, BorderLayout.SOUTH)
        return p
    }

    private fun formatRenderer(none: String, label: (YtFormat) -> String) = object : DefaultListCellRenderer() {
        override fun getListCellRendererComponent(l: JList<*>?, v: Any?, i: Int, s: Boolean, f: Boolean): Component =
            super.getListCellRendererComponent(l, (v as? YtFormat)?.let(label) ?: none, i, s, f)
    }

    // ---- defaults -------------------------------------------------------------------------

    private fun quality(): Quality = QUALITIES[cmbQuality.selectedIndex.coerceAtLeast(0)]

    /** Default container follows Default quality: MP4 / MKV / Any for video, M4A / Opus / Any for audio. */
    private fun fillContainers() {
        settingCombos = true
        try {
            val audio = quality().audio
            cmbContainer.removeAllItems()
            (if (audio) AUDIO_CONTAINERS else VIDEO_CONTAINERS).forEach { cmbContainer.addItem(containerLabel(it)) }
            cmbContainer.selectedIndex = if (audio) lastAudioContainer else lastVideoContainer
        } finally {
            settingCombos = false
        }
    }

    private fun want(): PlaylistWant {
        val q = quality()
        val container = (if (q.audio) AUDIO_CONTAINERS else VIDEO_CONTAINERS)[cmbContainer.selectedIndex.coerceAtLeast(0)]
        return PlaylistWant(q.audio, container, if (q.audio) null else q.value, if (q.audio) q.value else null)
    }

    private fun settingsChanged() {
        val w = want()
        rows.forEach { r -> r.pick = r.info?.let { YtDlpChoices.pick(it, w) } }
        // A choice that now equals what the defaults give is no longer the entry's own.
        rows.forEach { r -> if (r.custom != null && r.custom == r.pick?.choice) r.custom = null }
        picker.fileNameChanged(sampleName())
        table.repaint()
        updateState()
        if (detailRow != null) fillDetails()
    }

    /** A name with the container's extension, for the category rules (Video, Music). */
    private fun sampleName(): String {
        val w = want()
        return "playlist." + (w.container ?: if (w.audioOnly) "m4a" else "mp4")
    }

    // ---- ticking --------------------------------------------------------------------------

    private fun toggle(picked: List<Row>) {
        if (adding) return
        val targets = picked.filter { it.selectable }
        if (targets.isEmpty()) return
        val on = !targets.all { it.checked }
        targets.forEach { it.checked = on }
        table.repaint()
        queueLookups()
        updateState()
    }

    /** Select all ticks the rows the filter shows. */
    private fun selectAll(on: Boolean) {
        if (adding) return
        shown.filter { it.selectable }.forEach { it.checked = on }
        table.repaint()
        queueLookups()
        updateState()
    }

    private fun filter() {
        val q = txtFilter.text.trim()
        if (table.isEditing) table.cellEditor?.cancelCellEditing()
        shown.clear()
        rows.filterTo(shown) { q.isEmpty() || it.entry.title.contains(q, ignoreCase = true) }
        model.fireTableDataChanged()
        scrollToTop()
        updateState()
    }

    private fun updateState() {
        val wanted = rows.count { it.wanted }
        val visible = shown.filter { it.selectable }
        chkAll.isSelected = visible.isNotEmpty() && visible.all { it.checked }
        chkAll.isEnabled = !adding && visible.isNotEmpty()
        val ticked = rows.filter { it.wanted }
        val pending = ticked.count { it.info == null && it.error == null }
        // Names what it downloads: on the Subtitles tab a bare "Download 3" reads as 3 subtitles.
        btnDownload.text = if (wanted == 1) text("VD_PL_DOWNLOAD_ONE") else text("VD_PL_DOWNLOAD").format(wanted)
        subtitles.wantedChanged()
        // Every size is known before downloading starts.
        btnDownload.isEnabled = !adding && wanted > 0 && pending == 0
        val loading = !adding && pending > 0
        barLoading.isVisible = loading
        if (loading) {
            barLoading.maximum = ticked.size
            barLoading.value = ticked.size - pending
        }
        listOf(cmbQuality, cmbContainer, chkSubfolder, chkNumber, spnSegments, btnBack, txtFilter,
            picker.categoryCombo, picker.folderCombo, picker.addButton, picker.browseButton).forEach { it.isEnabled = !adding }
        if (adding) return
        val known = FormatHelper.formatSize(ticked.mapNotNull { it.choice?.size }.sum().toDouble())
        val custom = ticked.count { it.isCustom }
        lblStatus.text = (if (wanted == 0) text("VD_PL_STATUS_NONE").format(rows.count { it.selectable })
        else if (pending == 0) text("VD_PL_STATUS").format(wanted, rows.count { it.selectable }, known)
        else text("VD_PL_LOADING").format(ticked.size - pending, ticked.size, known)) +
            (if (custom > 0) "  ·  " + text("VD_PL_CUSTOM_COUNT").format(custom) else "")
    }

    // ---- background reads -----------------------------------------------------------------

    /** Every ticked entry not read yet goes to the pool, in playlist order. */
    private fun queueLookups() {
        if (adding) return
        rows.filter { it.wanted && it.info == null && it.error == null && !it.queued }.forEach { row ->
            row.queued = true
            pool.execute {
                // Unticked while waiting, or Download took over: nothing to do here.
                if (!cancelled.get() && !adding && row.checked) resolveRow(row)
                row.queued = false
                SwingUtilities.invokeLater { if (!cancelled.get()) rowChanged(row) }
            }
        }
        table.repaint()
    }

    /** Reads [row] in the pool, behind the reads already waiting (Download for all on the Subtitles tab). */
    private fun readInPool(row: Row) {
        if (row.info != null || row.queued || row.looking || cancelled.get()) return
        row.queued = true
        pool.execute {
            if (!cancelled.get()) resolveRow(row, retry = true)
            row.queued = false
            SwingUtilities.invokeLater { if (!cancelled.get()) rowChanged(row) }
        }
    }

    /**
     * Reads [row] once: a background read and Download never both run yt-dlp for one entry. [retry]
     * (Download, Retry) tries again an entry whose earlier read failed.
     */
    private fun resolveRow(row: Row, retry: Boolean = false): YtInfo? = synchronized(row) {
        row.info?.let { return it }
        if ((row.error != null && !retry) || cancelled.get()) return null
        row.error = null
        row.looking = true
        SwingUtilities.invokeLater { if (!cancelled.get()) table.repaint() }
        val ref = AtomicReference<Process?>()
        processes.add(ref)
        try {
            val spool = YtDlpSubtitles.spoolFile()
            spools.add(spool)
            YtDlp.resolve(row.entry.url!!, cancelled, processRef = ref, playlistFirst = false, spool = spool).also {
                if (it.rawFile == null) spools.remove(spool)
                row.info = it
            }
        } catch (e: Exception) {
            if (!cancelled.get()) {
                row.error = (e as? YtDlpException)?.reason ?: e.message ?: e.javaClass.simpleName
                Logger.info("ytdlp", "Playlist entry ${row.entry.index}: ${row.error}")
            }
            null
        } finally {
            processes.remove(ref)
            row.looking = false
        }
    }

    /** Reads [row] off the EDT now, outside the pool's order (its details card, or Retry). */
    private fun read(row: Row, retry: Boolean) {
        if (row.looking || cancelled.get()) return
        if (retry) row.error = null
        row.looking = true
        table.repaint()
        subtitles.groupChanged(row)
        Thread({
            row.looking = false
            resolveRow(row, retry)
            SwingUtilities.invokeLater { if (!cancelled.get()) rowChanged(row) }
        }, "yt-dlp-playlist-entry").apply { isDaemon = true }.start()
    }

    private fun rowChanged(row: Row) {
        row.pick = row.info?.let { YtDlpChoices.pick(it, want()) }
        table.repaint()
        updateState()
        if (row === detailRow) fillDetails()
        subtitles.groupChanged(row)
    }

    // ---- the format button and the details card -------------------------------------------

    /** A failed entry's button reads it again; any other opens its details (reading it when not read). */
    private fun formatClicked(row: Row) {
        if (adding || !row.selectable || row.loading) return
        if (row.error != null) return read(row, retry = true)
        showDetails(row)
    }

    private fun showDetails(row: Row) {
        if (table.isEditing) table.cellEditor?.stopCellEditing()
        detailRow = row
        if (row.info == null && row.error == null) read(row, retry = false)
        fillDetails()
        (layout as CardLayout).show(this, CARD_DETAILS)
        SwingUtilities.getRootPane(this)?.defaultButton = btnDetailsDone
    }

    private fun showList() {
        val row = detailRow
        detailRow = null
        (layout as CardLayout).show(this, CARD_LIST)
        SwingUtilities.getRootPane(this)?.defaultButton = btnDownload
        val i = shown.indexOf(row)
        if (i >= 0) {
            table.setRowSelectionInterval(i, i)
            table.scrollRectToVisible(table.getCellRect(i, 0, true))
        }
        table.requestFocusInWindow()
        updateState()
    }

    /** The selectable entry before or after the shown one, as the list is filtered. */
    private fun neighbour(step: Int): Row? {
        val i = shown.indexOf(detailRow ?: return null)
        if (i < 0) return null
        var j = i + step
        while (j in shown.indices) {
            if (shown[j].selectable) return shown[j]
            j += step
        }
        return null
    }

    private fun wireDetails() {
        btnDetailsBack.addActionListener { showList() }
        btnDetailsDone.addActionListener { showList() }
        btnPrev.addActionListener { neighbour(-1)?.let { showDetails(it) } }
        btnNext.addActionListener { neighbour(1)?.let { showDetails(it) } }
        btnRetry.addActionListener { detailRow?.let { read(it, retry = true); fillDetails() } }
        btnUseDefault.addActionListener {
            val row = detailRow ?: return@addActionListener
            row.custom = null
            row.customName = null
            rowEdited()
        }
        cmbMode.addActionListener { if (!filling) modeChanged() }
        cmbVideo.addActionListener { if (!filling) streamsChanged(video = cmbVideo.selectedItem as? YtFormat, keepAudio = true) }
        cmbAudio.addActionListener { if (!filling) streamsChanged(video = cmbVideo.selectedItem as? YtFormat, keepAudio = true) }
        cmbFormatContainer.addActionListener { if (!filling) streamsChanged(video = cmbVideo.selectedItem as? YtFormat, keepAudio = true) }
        txtName.document.addDocumentListener(onChange {
            if (filling) return@onChange
            val row = detailRow ?: return@onChange
            val info = row.info ?: return@onChange
            val choice = row.choice ?: return@onChange
            val typed = txtName.text.trim()
            row.customName = typed.takeIf { it.isNotEmpty() && it != YtDlpChoices.fileName(info, choice) }
            if (row.customName != null) row.checked = true
            table.repaint()
            updateState()
            fillHeader(row)
        })
    }

    /** Video and audio, or Audio only: the first of the other kind, the best audio for a video. */
    private fun modeChanged() {
        val row = detailRow ?: return
        val info = row.info ?: return
        if (cmbMode.selectedIndex == 1) {
            val audio = YtDlpChoices.audios(info, null).firstOrNull() ?: return fillDetails()
            setChoice(row, YtDlpChoices.compose(null, audio, YtDlpChoices.containers(null, audio).first()))
        } else {
            val video = YtDlpChoices.videos(info).firstOrNull() ?: return fillDetails()
            streamsChanged(video, keepAudio = false)
        }
    }

    /**
     * The details card's streams changed: the audio is kept when it still goes with [video] (else
     * the one [YtDlpChoices.of] would merge with), and the container when it still fits.
     */
    private fun streamsChanged(video: YtFormat?, keepAudio: Boolean) {
        val row = detailRow ?: return
        val info = row.info ?: return
        val audioOnly = cmbMode.selectedIndex == 1
        val v = if (audioOnly) null else video
        val audios = YtDlpChoices.audios(info, v)
        val current = cmbAudio.selectedItem as? YtFormat
        val a = when {
            v != null && v.hasAudio -> null
            keepAudio && current != null && current in audios -> current
            v != null -> YtDlpChoices.defaultAudio(v, audios)
            else -> audios.firstOrNull()
        }
        val containers = YtDlpChoices.containers(v, a)
        val wanted = cmbFormatContainer.selectedItem as? String
        val container = wanted?.takeIf { it in containers } ?: containers.firstOrNull() ?: return fillDetails()
        setChoice(row, YtDlpChoices.compose(v, a, container))
    }

    /** [choice] becomes the entry's own unless it is what the defaults give; choosing ticks it. */
    private fun setChoice(row: Row, choice: VideoChoice?) {
        if (choice == null) return fillDetails()
        row.custom = choice.takeIf { it != row.pick?.choice }
        row.customName = row.customName?.let { MuxContainer.withExtension(it, choice.container) }
        row.checked = true
        rowEdited()
    }

    private fun rowEdited() {
        table.repaint()
        queueLookups()
        updateState()
        fillDetails()
    }

    private fun fillHeader(row: Row) {
        lblDetailsTitle.text = "#${row.entry.index}  ${row.entry.title}"
        lblDetailsTitle.toolTipText = row.entry.title
        lblDetailsSub.text = listOf(length(row.entry.duration), if (row.isCustom) text("VD_PL_CUSTOM") else text("VD_PL_DEFAULT_FORMAT"))
            .filter { it.isNotEmpty() }.joinToString("  ·  ")
        btnPrev.isEnabled = neighbour(-1) != null
        btnNext.isEnabled = neighbour(1) != null
        val auto = row.pick?.choice
        btnUseDefault.text = text("VD_PL_USE_DEFAULT").format(auto?.let { shortLabel(it) } ?: text("VD_PL_DEFAULT_FORMAT"))
        btnUseDefault.isVisible = row.isCustom
    }

    /** Shows [detailRow]: its streams, container and name, or why they aren't there yet. */
    private fun fillDetails() {
        val row = detailRow ?: return
        fillHeader(row)
        val info = row.info
        val body = detailsBody.layout as CardLayout
        if (info == null) {
            val failed = row.error != null
            lblMessage.text = if (failed) row.error else text("VD_PL_LOADING_FORMATS")
            lblMessage.foreground = if (failed) FAILED_COLOR else UIManager.getColor("Label.foreground")
            barMessage.isVisible = !failed
            btnRetry.isVisible = failed
            body.show(detailsBody, BODY_MESSAGE)
            return
        }
        val choice = row.choice
        if (choice == null) {
            lblMessage.text = text("VD_PL_NO_FORMAT")
            lblMessage.foreground = FAILED_COLOR
            barMessage.isVisible = false
            btnRetry.isVisible = false
            body.show(detailsBody, BODY_MESSAGE)
            return
        }
        filling = true
        try {
            val (video, audio, container) = YtDlpChoices.parts(choice)
            val videos = YtDlpChoices.videos(info).let { if (video != null && video !in it) listOf(video) + it else it }
            cmbMode.selectedIndex = if (video == null) 1 else 0
            cmbMode.isEnabled = videos.isNotEmpty()

            cmbVideo.removeAllItems()
            videos.forEach { cmbVideo.addItem(it) }
            cmbVideo.selectedItem = video
            cmbVideo.isEnabled = video != null

            val audios = YtDlpChoices.audios(info, video).let { if (audio != null && audio !in it) listOf(audio) + it else it }
            cmbAudio.removeAllItems()
            audios.forEach { cmbAudio.addItem(it) }
            cmbAudio.selectedItem = audio
            // Audio inside the video file: the box shows "In the video file", nothing to pick.
            cmbAudio.isEnabled = audio != null

            val containers = YtDlpChoices.containers(video, audio).let { if (container !in it) listOf(container) + it else it }
            cmbFormatContainer.removeAllItems()
            containers.forEach { cmbFormatContainer.addItem(it) }
            cmbFormatContainer.selectedItem = container
            cmbFormatContainer.isEnabled = containers.size > 1

            val total = choice.size?.let { (if (choice.sizeExact) "" else "~") + FormatHelper.formatSize(it.toDouble()) }
            val mp4Missing = video != null && audio != null && "mp4" !in containers
            lblHint.text = listOfNotNull(
                if (mp4Missing) text("VD_PL_MP4_NEEDS") else null,
                total?.let { text("VD_PL_TOTAL").format(it) },
            ).joinToString("  ·  ").ifEmpty { " " }

            val name = row.customName ?: YtDlpChoices.fileName(info, choice)
            if (txtName.text != name) txtName.text = name
        } finally {
            filling = false
        }
        body.show(detailsBody, BODY_FORM)
    }

    private fun shortLabel(c: VideoChoice) = YtDlpChoices.shortLabel(c, text("VD_PL_AUDIO_SHORT"))

    // ---- download -------------------------------------------------------------------------

    /**
     * Reads each ticked entry and adds it, one after another in playlist order, so the downloads
     * appear in the list in that order. An entry that fails stays ticked with yt-dlp's reason. An
     * entry's own format and name ([Row.custom], [Row.customName]) are taken as they are now; a
     * typed name is used as it is, without the number.
     */
    private fun download() {
        val chosen = rows.filter { it.wanted }
        if (chosen.isEmpty() || adding) return
        if (table.isEditing) table.cellEditor?.cancelCellEditing()
        adding = true
        updateState()
        table.repaint()
        val want = want()
        val customs = chosen.associateWith { it.custom }
        val names = chosen.associateWith { it.customName }
        val number = chkNumber.isSelected
        val folder = playlistFolder()
        val category = picker.selectedCategory?.id
        val segments = spnSegments.count
        val temp = AppContext.config.tempFolder
        Thread({
            val used = HashSet<String>()
            var failed = 0
            File(folder).mkdirs()
            for ((n, row) in chosen.withIndex()) {
                if (cancelled.get()) break
                SwingUtilities.invokeLater { if (!cancelled.get()) lblStatus.text = text("VD_PL_ADDING").format(n + 1, chosen.size) }
                try {
                    val info = resolveRow(row, retry = true) ?: throw YtDlpException(row.error ?: text("VD_PL_UNAVAILABLE"))
                    val choice = customs[row] ?: run {
                        val pick = YtDlpChoices.pick(info, want) ?: throw YtDlpException(text("VD_PL_NO_FORMAT"))
                        pick.note?.let { Logger.info("ytdlp", "Playlist entry ${row.entry.index}: $it, ${pick.choice.label}") }
                        pick.choice
                    }
                    // Pieces need the exact size; ask the server for files yt-dlp gave only an estimate for.
                    val sizes = choice.formats
                        .filter { it.kind == YtFormat.Kind.FILE && it.fileSize == null && it.url != null }
                        .mapNotNull { f -> YtDlpTasks.probeSize(f)?.let { f.id to it } }.toMap()
                    val name = unique(videoName(info, choice, row.entry.index, names[row], number), used)
                    val task = YtDlpTasks.build(info, choice, SaveAs(name, folder, category, segments, temp), sizes)
                    if (cancelled.get()) break
                    SwingUtilities.invokeAndWait { YtDlpTasks.start(task) }
                    row.added = true
                } catch (e: Exception) {
                    if (cancelled.get()) break
                    failed++
                    row.error = (e as? YtDlpException)?.reason ?: e.message ?: e.javaClass.simpleName
                    Logger.info("ytdlp", "Playlist entry ${row.entry.index}: ${row.error}")
                }
                SwingUtilities.invokeLater { rowChanged(row) }
            }
            val done = chosen.count { it.added }
            SwingUtilities.invokeLater { finished(done, failed) }
        }, "yt-dlp-playlist-add").apply { isDaemon = true }.start()
    }

    /** The folder the videos go to: the destination, or a folder named after the playlist in it. */
    private fun playlistFolder(): String {
        val base = picker.targetFolder
        if (!chkSubfolder.isSelected) return base
        return File(base, FileUtils.sanitizeFileName(playlist.title.take(100).trim())?.takeIf { it.isNotBlank() } ?: "playlist").path
    }

    /**
     * An entry's file name: the one typed on its details card (with the container's extension, no
     * number), else the video's title with [number]'s "01 - " in front. Any thread.
     */
    private fun videoName(info: YtInfo, choice: VideoChoice, index: Int, typedName: String?, number: Boolean): String {
        val typed = typedName?.let { FileUtils.sanitizeFileName(MuxContainer.withExtension(it, choice.container)) }
            ?.takeIf { it.isNotBlank() }
        if (typed != null) return typed
        val name = YtDlpChoices.fileName(info, choice)
        val digits = maxOf(2, playlist.entries.size.toString().length)
        return if (number) String.format(Locale.ROOT, "%0${digits}d - ", index) + name else name
    }

    /** Two entries with the same title get "name (2).mp4" rather than one file. */
    private fun unique(name: String, used: MutableSet<String>): String {
        var candidate = name
        var i = 2
        while (!used.add(candidate.lowercase(Locale.ROOT))) {
            val dot = name.lastIndexOf('.')
            candidate = if (dot > 0) "${name.substring(0, dot)} ($i)${name.substring(dot)}" else "$name ($i)"
            i++
        }
        return candidate
    }

    /** Adding ended: the dialog stays open (subtitles may still be wanted); Cancel becomes Close. */
    private fun finished(added: Int, failed: Int) {
        if (cancelled.get()) return
        adding = false
        table.repaint()
        updateState()
        if (added > 0) btnCancel.text = text("LBL_CLOSE")
        lblStatus.text = if (failed > 0) text("VD_PL_FAILED").format(failed) else text("VD_PL_ADDED_N").format(added)
        subtitles.refresh()
    }

    /** Shows the first row (the table may open scrolled after its first layout). */
    fun scrollToTop() = SwingUtilities.invokeLater { if (shown.isNotEmpty()) table.scrollRectToVisible(table.getCellRect(0, 0, true)) }

    /** Ends the reads and the adding; the downloads already added stay. */
    fun stop() {
        cancelled.set(true)
        subtitles.stop()
        spools.forEach { it.delete() }
        processes.forEach { it.get()?.destroy() }
        pool.shutdownNow()
        picker.dispose()
    }

    // ---- table parts ----------------------------------------------------------------------

    private inner class RowsModel : AbstractTableModel() {
        override fun getRowCount() = shown.size
        override fun getColumnCount() = 3
        override fun getColumnClass(c: Int): Class<*> = if (c == COL_CHECK) java.lang.Boolean::class.java else Row::class.java
        override fun getValueAt(r: Int, c: Int): Any = if (c == COL_CHECK) shown[r].let { it.wanted || it.added } else shown[r]
        override fun isCellEditable(r: Int, c: Int) = c == COL_FORMAT && canPress(shown[r])
        override fun setValueAt(v: Any?, r: Int, c: Int) {}
    }

    private fun canPress(r: Row) = r.selectable && !adding && !r.loading

    private fun background(selected: Boolean) = if (selected) table.selectionBackground else table.background
    private fun foreground(selected: Boolean) = if (selected) table.selectionForeground else table.foreground

    /** The tick; greyed for entries that can't be had. */
    private inner class CheckCell : JCheckBox(), TableCellRenderer {
        init {
            horizontalAlignment = SwingConstants.CENTER
            isBorderPainted = false
        }

        override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, focus: Boolean, r: Int, c: Int): Component {
            val row = shown[r]
            isSelected = v == true
            isEnabled = row.selectable
            background = background(sel)
            isOpaque = true
            return this
        }
    }

    /** Video icon, the title, and the number and length (or why it can't be had). */
    private inner class TitleCell : JPanel(BorderLayout(10.px, 0)), TableCellRenderer {
        private val icon = JLabel(createIcon(RemixIcon.MOVIE_LINE, 28, Color.GRAY))
        private val title = JLabel("Title")
        private val detail = JLabel("#1")

        init {
            border = ScaledEmptyBorder(6, 4, 6, 8)
            add(icon, BorderLayout.WEST)
            add(JPanel(GridLayout(2, 1, 0, 2.px)).apply {
                isOpaque = false
                add(title)
                add(detail)
            }, BorderLayout.CENTER)
            detail.font = detail.font.deriveFont(detail.font.size2D - 1f)
        }

        override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, focus: Boolean, r: Int, c: Int): Component {
            val row = v as Row
            background = background(sel)
            val fg = foreground(sel)
            title.text = row.entry.title
            title.foreground = if (row.selectable || row.added) fg else muted()
            val failed = row.error != null && !row.added
            detail.text = when {
                row.added -> text("VD_PL_ADDED")
                row.entry.unavailable != null -> unavailableText(row.entry.unavailable)
                failed -> row.error
                else -> listOf("#${row.entry.index}", length(row.entry.duration)).filter { it.isNotEmpty() }.joinToString("  ·  ")
            }
            detail.foreground = when {
                failed -> FAILED_COLOR
                sel -> fg
                else -> muted()
            }
            return this
        }
    }

    /**
     * The format button's text: "Loading…" while read, the format and size it gets (tagged Custom
     * when its own), "Retry" after a failed read, "Choose format" when not read (not ticked).
     */
    private fun buttonText(r: Row): String {
        if (r.loading) return text("VD_PL_LOADING_BTN")
        if (r.error != null) return text("VD_PL_RETRY")
        val c = r.choice ?: return text("VD_PL_CHOOSE")
        val size = c.size?.let { (if (c.sizeExact) "" else "~") + FormatHelper.formatSize(it.toDouble()) }
        val parts = listOfNotNull(if (r.isCustom) text("VD_PL_CUSTOM") else null, shortLabel(c), size)
        return parts.joinToString(" · ")
    }

    private fun styleButton(b: JButton, r: Row) {
        b.text = buttonText(r)
        b.isEnabled = canPress(r)
        b.icon = if (b.isEnabled && r.error == null) arrowIcon else null
    }

    private val arrowIcon = createIcon(RemixIcon.ARROW_RIGHT_S_LINE, 14, Color.GRAY)

    private fun formatButton() = JButton().apply {
        horizontalAlignment = SwingConstants.LEADING
        horizontalTextPosition = SwingConstants.LEADING
        iconTextGap = 4.px
        isFocusable = false
        putClientProperty(FlatClientProperties.STYLE, "arc: 8; margin: 2,8,2,6")
    }

    /** Paints the button in rows not being clicked; empty for entries that can't be had. */
    private inner class FormatCell : TableCellRenderer {
        private val button = formatButton()
        private val panel = JPanel(BorderLayout()).apply {
            border = ScaledEmptyBorder(8, 4, 8, 8)
            add(button, BorderLayout.CENTER)
        }
        private val empty = JLabel()

        override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, focus: Boolean, r: Int, c: Int): Component {
            val row = v as Row
            panel.background = background(sel)
            empty.background = background(sel)
            empty.isOpaque = true
            if (!row.selectable) return empty
            styleButton(button, row)
            return panel
        }
    }

    /** The same button as a cell editor, so a click on it presses it: opens the details (or reads again). */
    private inner class FormatEditor : AbstractCellEditor(), TableCellEditor {
        private val button = formatButton()
        private val panel = JPanel(BorderLayout()).apply {
            border = ScaledEmptyBorder(8, 4, 8, 8)
            add(button, BorderLayout.CENTER)
        }
        private var row: Row? = null

        init {
            button.addActionListener {
                val r = row
                fireEditingStopped()
                if (r != null) SwingUtilities.invokeLater { formatClicked(r) }
            }
        }

        override fun getTableCellEditorComponent(t: JTable, v: Any?, sel: Boolean, r: Int, c: Int): Component {
            val rw = v as Row
            row = rw
            panel.background = background(true)
            styleButton(button, rw)
            return panel
        }

        override fun getCellEditorValue(): Any? = row
    }

    private fun unavailableText(u: YtPlaylistEntry.Unavailable) = when (u) {
        YtPlaylistEntry.Unavailable.PLAYLIST -> text("VD_PL_NESTED")
        YtPlaylistEntry.Unavailable.RESTRICTED -> text("VD_PL_RESTRICTED")
        YtPlaylistEntry.Unavailable.LIVE -> text("VD_PL_LIVE")
        YtPlaylistEntry.Unavailable.NO_LINK -> text("VD_PL_UNAVAILABLE")
    }

    private fun muted(): Color = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY

    private fun onChange(action: () -> Unit) = object : DocumentListener {
        override fun insertUpdate(e: DocumentEvent) = action()
        override fun removeUpdate(e: DocumentEvent) = action()
        override fun changedUpdate(e: DocumentEvent) = action()
    }

    /** One Default quality step: a video height, or an audio bitrate ([audio]); null is the best. */
    private data class Quality(val audio: Boolean, val value: Int?)

    companion object {
        private val FAILED_COLOR = Color(0xD9, 0x53, 0x4F)
        private const val LOOKUPS = 2

        private const val CARD_LIST = "list"
        private const val CARD_DETAILS = "details"
        private const val BODY_FORM = "form"
        private const val BODY_MESSAGE = "message"
        private const val COL_CHECK = 0
        private const val COL_TITLE = 1
        private const val COL_FORMAT = 2

        private val VIDEO_CONTAINERS = listOf("mp4", "mkv", null)
        private val AUDIO_CONTAINERS = listOf("m4a", "opus", null)
        private val QUALITIES = listOf(null, 2160, 1440, 1080, 720, 480, 360, 240).map { Quality(false, it) } +
            listOf(null, 160, 128, 64).map { Quality(true, it) }

        // The last defaults, kept for the app run. EDT only.
        private var lastQuality = QUALITIES.indexOf(Quality(false, 1080))
        private var lastVideoContainer = 0
        private var lastAudioContainer = 0

        private fun containerLabel(c: String?) = c?.uppercase(Locale.ROOT) ?: text("VD_PL_ANY")

        private fun qualityLabel(q: Quality) = when {
            q.audio && q.value == null -> text("VD_PL_AUDIO_BEST")
            q.audio -> text("VD_PL_AUDIO_KBPS").format(q.value)
            q.value == null -> text("VD_PL_BEST")
            q.value == 2160 -> "2160p (4K)"
            q.value == 1440 -> "1440p (2K)"
            else -> "${q.value}p"
        }

        /** m:ss, or h:mm:ss from an hour; empty when unknown. */
        private fun length(seconds: Double?): String {
            val s = seconds?.toLong()?.takeIf { it > 0 } ?: return ""
            return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s % 3600 / 60, s % 60)
            else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
        }
    }
}
