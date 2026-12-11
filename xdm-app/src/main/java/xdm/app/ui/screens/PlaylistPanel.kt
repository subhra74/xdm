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
import xdm.app.ytdlp.YtDlp
import xdm.app.ytdlp.YtDlpChoices
import xdm.app.ytdlp.YtDlpException
import xdm.app.ytdlp.YtDlpTasks
import xdm.app.ytdlp.YtFormat
import xdm.app.ytdlp.YtInfo
import xdm.app.ytdlp.YtPlaylist
import xdm.app.ytdlp.YtPlaylistEntry
import xdm.core.util.FileUtils
import xdm.core.util.FormatHelper
import xdm.core.util.Logger
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.GridLayout
import java.awt.Window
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
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.ListCellRenderer
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import javax.swing.UIManager
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * The Video download dialog's playlist page: the entries of a playlist read with `--flat-playlist`
 * as a list of tiles (title, number, length and size), each with a checkbox. Ticked entries are read
 * in the background ([LOOKUPS] yt-dlp runs at a time, playlist order) only to show their size, which
 * follows the page's settings ([YtDlpChoices.pick]). Download adds each ticked entry in playlist order
 * like a single video ([YtDlpTasks.build]), reusing those reads ([resolveRow]: one run per entry);
 * links that expire while a download waits in the queue are renewed by [xdm.app.ytdlp.YtDlpRefresh].
 *
 * Settings: video or audio, container and highest quality, applied to every entry. Not offered:
 * subtitles and thumbnails (the single video page has neither).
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
    private val onDone: () -> Unit,
) : JPanel(BorderLayout()) {

    private class Row(val entry: YtPlaylistEntry) {
        @Volatile var checked = entry.unavailable == null
        @Volatile var info: YtInfo? = null
        @Volatile var error: String? = null
        @Volatile var looking = false
        @Volatile var queued = false
        @Volatile var added = false

        /** EDT only: what the current settings give this entry. */
        var pick: PlaylistPick? = null

        val selectable get() = entry.unavailable == null && !added
        val wanted get() = checked && selectable
    }

    private val rows = playlist.entries.map { Row(it) }

    private val chkAll = JCheckBox(text("VD_PL_SELECT_ALL"))
    private val lblTitle = JLabel(text("VD_PL_TITLE").format(playlist.title, rows.size))
    private val txtFilter = JTextField().apply {
        columns = 14
        putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, text("VD_PL_FILTER"))
        putClientProperty(FlatClientProperties.STYLE, "arc: 10")
    }
    private val shown = DefaultListModel<Row>()
    private val list = object : JList<Row>(shown) {
        // Tiles take the list's width, so a long title ends in "…" instead of scrolling sideways.
        override fun getScrollableTracksViewportWidth() = true

        override fun getToolTipText(e: MouseEvent): String? {
            val i = locationToIndex(e.point).takeIf { it >= 0 && getCellBounds(it, it)?.contains(e.point) == true } ?: return null
            val r = shown.getElementAt(i)
            return r.error ?: r.entry.title
        }
    }
    private val cmbKind = JComboBox(arrayOf(text("VD_PL_VIDEO"), text("VD_PL_AUDIO")))
    private val cmbContainer = JComboBox<String>()
    private val cmbQuality = JComboBox<String>()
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

    private val pool: ExecutorService = Executors.newFixedThreadPool(LOOKUPS) { r ->
        Thread(r, "yt-dlp-playlist").apply { isDaemon = true }
    }
    private val cancelled = AtomicBoolean()
    private val processes = ConcurrentHashMap.newKeySet<AtomicReference<Process?>>()
    @Volatile private var adding = false
    private var settingCombos = false

    /** The button that sends the dialog's Enter to Download. */
    val defaultButton: JButton get() = btnDownload

    init {
        border = ScaledEmptyBorder(4, 4, 4, 4)
        add(header(pageUrl), BorderLayout.NORTH)
        add(JScrollPane(list), BorderLayout.CENTER)
        add(options(), BorderLayout.SOUTH)

        list.cellRenderer = Tile()
        // Tiles show yt-dlp's reason for a failed entry, and long titles, as tooltips.
        ToolTipManager.sharedInstance().registerComponent(list)
        list.visibleRowCount = 5
        rows.forEach { shown.addElement(it) }
        // A click anywhere on a tile ticks it; Space ticks the selected tiles.
        list.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e) || e.isShiftDown || e.isMetaDown || e.isControlDown) return
                val i = list.locationToIndex(e.point).takeIf { it >= 0 && list.getCellBounds(it, it)?.contains(e.point) == true } ?: return
                toggle(listOf(shown.getElementAt(i)))
            }
        })
        list.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_SPACE) toggle(list.selectedValuesList).also { e.consume() }
            }
        })

        fillCombos(audio = lastAudio)
        cmbKind.selectedIndex = if (lastAudio) 1 else 0
        cmbKind.addActionListener {
            lastAudio = cmbKind.selectedIndex == 1
            fillCombos(lastAudio)
            settingsChanged()
        }
        cmbContainer.addActionListener { if (!settingCombos) settingsChanged() }
        cmbQuality.addActionListener { if (!settingCombos) settingsChanged() }
        chkAll.addActionListener { selectAll(chkAll.isSelected) }
        txtFilter.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = filter()
            override fun removeUpdate(e: DocumentEvent) = filter()
            override fun changedUpdate(e: DocumentEvent) = filter()
        })
        btnBack.addActionListener { onBack() }
        btnCancel.addActionListener { SwingUtilities.getWindowAncestor(this)?.dispose() }
        btnDownload.addActionListener { download() }

        picker.reset(sampleName(), pageUrl, pageUrl)
        settingsChanged()
        queueLookups()
    }

    // ---- layout ---------------------------------------------------------------------------

    private fun header(pageUrl: String): JPanel {
        val p = JPanel()
        p.layout = BoxLayout(p, BoxLayout.Y_AXIS)
        // A link to one video inside the playlist: the video alone is one click away.
        playlist.entryNamedBy(pageUrl)?.let { one ->
            p.add(JPanel(BorderLayout(10.px, 0)).apply {
                putClientProperty(FlatClientProperties.STYLE, "background: darken(@background,4%); arc: 10")
                border = ScaledEmptyBorder(6, 10, 6, 6)
                add(JLabel(text("VD_PL_ONE_VIDEO").format(one.title)), BorderLayout.CENTER)
                add(JButton(text("VD_PL_ONLY_THIS")).apply { addActionListener { onOnlyVideo(one.url!!) } }, BorderLayout.EAST)
                alignmentX = Component.LEFT_ALIGNMENT
            })
            p.add(Box.createRigidArea(scaledSize(0, 8)))
        }
        p.add(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            border = ScaledEmptyBorder(0, 0, 6, 0)
            alignmentX = Component.LEFT_ALIGNMENT
            add(chkAll)
            add(Box.createRigidArea(scaledSize(10, 0)))
            lblTitle.toolTipText = playlist.title
            lblTitle.foreground = muted()
            add(lblTitle)
            add(Box.createHorizontalGlue())
            add(Box.createRigidArea(scaledSize(10, 0)))
            add(txtFilter.apply { maximumSize = preferredSize })
        })
        return p
    }

    private fun options(): JPanel {
        val p = JPanel(GridBagLayout()).apply { border = ScaledEmptyBorder(8, 0, 0, 0) }
        fun at(x: Int, y: Int, w: Int = 1, weightX: Double = 0.0) = GridBagConstraints().apply {
            gridx = x; gridy = y; gridwidth = w; weightx = weightX
            fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.WEST
            insets = scaledInsets(2, 0, 2, 10)
        }
        // Download, Container and Quality: three equal columns, labels above.
        p.add(JLabel(text("VD_PL_KIND")), at(0, 0, weightX = 1.0))
        p.add(JLabel(text("VD_PL_CONTAINER")), at(1, 0, weightX = 1.0))
        p.add(JLabel(text("VD_QUALITY")), at(2, 0, weightX = 1.0))
        p.add(cmbKind, at(0, 1, weightX = 1.0))
        p.add(cmbContainer, at(1, 1, weightX = 1.0))
        p.add(cmbQuality, at(2, 1, weightX = 1.0))

        val where = JPanel(GridBagLayout())
        picker.addTo(where, firstRow = 0, leftInset = 0)
        p.add(where, at(0, 2, 3, 1.0).apply { insets = scaledInsets(8, 0, 2, 0) })

        p.add(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            add(chkSubfolder)
            add(Box.createRigidArea(scaledSize(14, 0)))
            add(chkNumber)
            add(Box.createHorizontalGlue())
            add(JLabel(text("ND_SEGMENTS")))
            add(Box.createRigidArea(scaledSize(8, 0)))
            add(spnSegments.apply { maximumSize = preferredSize })
        }, at(0, 3, 3, 1.0))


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
        }, at(0, 5, 3, 1.0).apply { insets = scaledInsets(6, 0, 0, 0) })
        return p
    }

    // ---- settings -------------------------------------------------------------------------

    private fun fillCombos(audio: Boolean) {
        settingCombos = true
        try {
            cmbContainer.removeAllItems()
            (if (audio) AUDIO_CONTAINERS else VIDEO_CONTAINERS).forEach { cmbContainer.addItem(containerLabel(it)) }
            cmbQuality.removeAllItems()
            (if (audio) AUDIO_KBPS else VIDEO_HEIGHTS).forEach { cmbQuality.addItem(qualityLabel(it, audio)) }
            cmbContainer.selectedIndex = if (audio) lastAudioContainer else lastVideoContainer
            cmbQuality.selectedIndex = if (audio) lastAudioQuality else lastVideoQuality
        } finally {
            settingCombos = false
        }
    }

    private fun want(): PlaylistWant {
        val audio = cmbKind.selectedIndex == 1
        val container = (if (audio) AUDIO_CONTAINERS else VIDEO_CONTAINERS)[cmbContainer.selectedIndex.coerceAtLeast(0)]
        val quality = (if (audio) AUDIO_KBPS else VIDEO_HEIGHTS)[cmbQuality.selectedIndex.coerceAtLeast(0)]
        return PlaylistWant(audio, container, if (audio) null else quality, if (audio) quality else null)
    }

    private fun settingsChanged() {
        if (cmbKind.selectedIndex == 1) {
            lastAudioContainer = cmbContainer.selectedIndex.coerceAtLeast(0)
            lastAudioQuality = cmbQuality.selectedIndex.coerceAtLeast(0)
        } else {
            lastVideoContainer = cmbContainer.selectedIndex.coerceAtLeast(0)
            lastVideoQuality = cmbQuality.selectedIndex.coerceAtLeast(0)
        }
        val w = want()
        rows.forEach { r -> r.pick = r.info?.let { YtDlpChoices.pick(it, w) } }
        picker.fileNameChanged(sampleName())
        list.repaint()
        updateState()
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
        list.repaint()
        queueLookups()
        updateState()
    }

    /** Select all ticks the tiles the filter shows. */
    private fun selectAll(on: Boolean) {
        if (adding) return
        (0 until shown.size).map { shown.getElementAt(it) }.filter { it.selectable }.forEach { it.checked = on }
        list.repaint()
        queueLookups()
        updateState()
    }

    private fun filter() {
        val q = txtFilter.text.trim()
        shown.clear()
        rows.filter { q.isEmpty() || it.entry.title.contains(q, ignoreCase = true) }.forEach { shown.addElement(it) }
        scrollToTop()
        updateState()
    }

    private fun updateState() {
        val wanted = rows.count { it.wanted }
        val visible = (0 until shown.size).map { shown.getElementAt(it) }.filter { it.selectable }
        chkAll.isSelected = visible.isNotEmpty() && visible.all { it.checked }
        chkAll.isEnabled = !adding && visible.isNotEmpty()
        val ticked = rows.filter { it.wanted }
        val pending = ticked.count { it.info == null && it.error == null }
        btnDownload.text = text("VD_PL_DOWNLOAD").format(wanted)
        // Every size is known before downloading starts.
        btnDownload.isEnabled = !adding && wanted > 0 && pending == 0
        val loading = !adding && pending > 0
        barLoading.isVisible = loading
        if (loading) {
            barLoading.maximum = ticked.size
            barLoading.value = ticked.size - pending
        }
        listOf(cmbKind, cmbContainer, cmbQuality, chkSubfolder, chkNumber, spnSegments, btnBack, txtFilter,
            picker.categoryCombo, picker.folderCombo, picker.addButton, picker.browseButton).forEach { it.isEnabled = !adding }
        if (adding) return
        val known = FormatHelper.formatSize(ticked.mapNotNull { it.pick?.choice?.size }.sum().toDouble())
        lblStatus.text = if (wanted == 0) text("VD_PL_STATUS_NONE").format(rows.count { it.selectable })
        else if (pending == 0) text("VD_PL_STATUS").format(wanted, rows.count { it.selectable }, known)
        else text("VD_PL_LOADING").format(ticked.size - pending, ticked.size, known)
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
    }

    /**
     * Reads [row] once: a background read and Download never both run yt-dlp for one entry. [retry]
     * (Download) tries again an entry whose earlier read failed.
     */
    private fun resolveRow(row: Row, retry: Boolean = false): YtInfo? = synchronized(row) {
        row.info?.let { return it }
        if ((row.error != null && !retry) || cancelled.get()) return null
        row.error = null
        row.looking = true
        SwingUtilities.invokeLater { if (!cancelled.get()) list.repaint() }
        val ref = AtomicReference<Process?>()
        processes.add(ref)
        try {
            YtDlp.resolve(row.entry.url!!, cancelled, processRef = ref, playlistFirst = false).also { row.info = it }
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

    private fun rowChanged(row: Row) {
        row.pick = row.info?.let { YtDlpChoices.pick(it, want()) }
        list.repaint()
        updateState()
    }

    // ---- download -------------------------------------------------------------------------

    /**
     * Reads each ticked entry and adds it, one after another in playlist order, so the downloads
     * appear in the list in that order. An entry that fails stays ticked with yt-dlp's reason.
     */
    private fun download() {
        val chosen = rows.filter { it.wanted }
        if (chosen.isEmpty() || adding) return
        adding = true
        updateState()
        val want = want()
        val number = chkNumber.isSelected
        val digits = maxOf(2, playlist.entries.size.toString().length)
        val base = picker.targetFolder
        val folder = if (!chkSubfolder.isSelected) base
        else File(base, FileUtils.sanitizeFileName(playlist.title.take(100).trim())?.takeIf { it.isNotBlank() } ?: "playlist").path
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
                    val pick = YtDlpChoices.pick(info, want) ?: throw YtDlpException(text("VD_PL_NO_FORMAT"))
                    pick.note?.let { Logger.info("ytdlp", "Playlist entry ${row.entry.index}: $it, ${pick.choice.label}") }
                    val choice = pick.choice
                    // Pieces need the exact size; ask the server for files yt-dlp gave only an estimate for.
                    val sizes = choice.formats
                        .filter { it.kind == YtFormat.Kind.FILE && it.fileSize == null && it.url != null }
                        .mapNotNull { f -> YtDlpTasks.probeSize(f)?.let { f.id to it } }.toMap()
                    var name = YtDlpChoices.fileName(info, choice)
                    if (number) name = String.format(Locale.ROOT, "%0${digits}d - ", row.entry.index) + name
                    name = unique(name, used)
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
            SwingUtilities.invokeLater { finished(failed) }
        }, "yt-dlp-playlist-add").apply { isDaemon = true }.start()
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

    private fun finished(failed: Int) {
        if (cancelled.get()) return
        adding = false
        if (failed == 0) return onDone()
        list.repaint()
        updateState()
        lblStatus.text = text("VD_PL_FAILED").format(failed)
    }

    /** Shows the first tile (the list may open scrolled after its first layout). */
    fun scrollToTop() = SwingUtilities.invokeLater { if (shown.size > 0) list.ensureIndexIsVisible(0) }

    /** Ends the reads and the adding; the downloads already added stay. */
    fun stop() {
        cancelled.set(true)
        processes.forEach { it.get()?.destroy() }
        pool.shutdownNow()
        picker.dispose()
    }

    // ---- tiles ----------------------------------------------------------------------------

    /** A tile: checkbox, video icon, the title, and the number, length and size (or why it can't be had). */
    private inner class Tile : JPanel(BorderLayout(10.px, 0)), ListCellRenderer<Row> {
        private val check = JCheckBox().apply { isOpaque = false }
        private val icon = JLabel(createIcon(RemixIcon.MOVIE_LINE, 32, Color.GRAY))
        private val title = JLabel()
        private val detail = JLabel()

        init {
            border = ScaledEmptyBorder(6, 8, 6, 8)
            add(JPanel(BorderLayout(6.px, 0)).apply {
                isOpaque = false
                add(check, BorderLayout.WEST)
                add(icon, BorderLayout.EAST)
            }, BorderLayout.WEST)
            add(JPanel(GridLayout(2, 1, 0, 2.px)).apply {
                isOpaque = false
                add(title)
                add(detail)
            }, BorderLayout.CENTER)
            detail.font = detail.font.deriveFont(detail.font.size2D - 1f)
        }

        override fun getListCellRendererComponent(
            list: JList<out Row>, value: Row, index: Int, isSelected: Boolean, cellHasFocus: Boolean,
        ): Component {
            background = if (isSelected) list.selectionBackground else list.background
            val fg = if (isSelected) list.selectionForeground else list.foreground
            check.isSelected = value.wanted || value.added
            check.isEnabled = value.selectable
            title.text = value.entry.title
            title.foreground = if (value.selectable || value.added) fg else muted()
            val length = length(value.entry.duration)
            val number = "#${value.entry.index}"
            val failed = value.error != null && !value.added
            detail.text = when {
                value.added -> text("VD_PL_ADDED")
                value.entry.unavailable != null -> unavailableText(value.entry.unavailable)
                failed -> value.error
                else -> listOf(number, length, sizeText(value)).filter { it.isNotEmpty() }.joinToString("  ·  ")
            }
            detail.foreground = when {
                failed -> FAILED_COLOR
                isSelected -> fg
                else -> muted()
            }
            return this
        }
    }

    /** The picked format's size; "…" while the entry is being read, empty when unknown or not ticked. */
    private fun sizeText(r: Row): String {
        val c = r.pick?.choice ?: return if (r.wanted && (r.looking || r.queued)) "…" else ""
        val size = c.size ?: return ""
        return (if (c.sizeExact) "" else "~") + FormatHelper.formatSize(size.toDouble())
    }

    private fun unavailableText(u: YtPlaylistEntry.Unavailable) = when (u) {
        YtPlaylistEntry.Unavailable.PLAYLIST -> text("VD_PL_NESTED")
        YtPlaylistEntry.Unavailable.RESTRICTED -> text("VD_PL_RESTRICTED")
        YtPlaylistEntry.Unavailable.LIVE -> text("VD_PL_LIVE")
        YtPlaylistEntry.Unavailable.NO_LINK -> text("VD_PL_UNAVAILABLE")
    }

    private fun muted(): Color = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY

    companion object {
        private val FAILED_COLOR = Color(0xD9, 0x53, 0x4F)
        private const val LOOKUPS = 2

        private val VIDEO_CONTAINERS = listOf("mp4", "mkv", null)
        private val AUDIO_CONTAINERS = listOf("m4a", "opus", null)
        private val VIDEO_HEIGHTS = listOf(null, 2160, 1440, 1080, 720, 480, 360, 240)
        private val AUDIO_KBPS = listOf(null, 160, 128, 64)

        // The last settings, kept for the app run. EDT only.
        private var lastAudio = false
        private var lastVideoContainer = 0
        private var lastVideoQuality = VIDEO_HEIGHTS.indexOf(1080)
        private var lastAudioContainer = 0
        private var lastAudioQuality = 0

        private fun containerLabel(c: String?) = c?.uppercase(Locale.ROOT) ?: text("VD_PL_ANY")

        private fun qualityLabel(q: Int?, audio: Boolean) = when {
            q == null -> text("VD_PL_BEST")
            audio -> "$q kbps"
            q == 2160 -> "2160p (4K)"
            q == 1440 -> "1440p (2K)"
            else -> "${q}p"
        }

        /** m:ss, or h:mm:ss from an hour; empty when unknown. */
        private fun length(seconds: Double?): String {
            val s = seconds?.toLong()?.takeIf { it > 0 } ?: return ""
            return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s % 3600 / 60, s % 60)
            else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
        }
    }
}
