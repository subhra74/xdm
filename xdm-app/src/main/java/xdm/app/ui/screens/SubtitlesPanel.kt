package xdm.app.ui.screens

import com.formdev.flatlaf.FlatClientProperties
import xdm.app.AppContext
import xdm.app.I8N.text
import xdm.app.ui.components.BusyOverlay
import xdm.app.utils.RemixIcon
import xdm.app.utils.ScaledEmptyBorder
import xdm.app.utils.createIcon
import xdm.app.utils.px
import xdm.app.utils.scaledSize
import xdm.app.ytdlp.YtDlpSubtitles
import xdm.app.ytdlp.YtInfo
import xdm.app.ytdlp.YtSubtitle
import xdm.core.util.FileUtils
import xdm.core.util.Logger
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.IdentityHashMap
import java.util.Locale
import javax.swing.AbstractCellEditor
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellEditor
import javax.swing.table.TableCellRenderer

/** One video on the Subtitles tab: its read ([info]) once there is one. Read from the EDT. */
internal interface SubtitleGroup {
    val title: String
    val info: YtInfo?
    val readError: String?
    val reading: Boolean

    /** False for a video that can't be read at all (members only, live): its group never opens. */
    val readable: Boolean
}

/**
 * The Video download dialog's Subtitles tab, for one video or a playlist: a group per video, a row
 * per subtitle with a Download button. A Download (or "Download for all") is a run the dialog waits
 * for behind a [BusyOverlay]: yt-dlp saves each subtitle into a work folder ([YtDlpSubtitles.save]),
 * and when all are done each is listed as a finished entry ([YtDlpSubtitles.list]); its button then
 * says Saved, or Retry when it failed. Cancel (or closing the dialog) stops yt-dlp and lists nothing.
 * A group not read yet is read when opened ([Host.read]). Uploaded subtitles come first; of the
 * automatic ones only the video's own language shows until "Show all auto-generated" (or "+ N more"
 * in that group) or a filter asks for them. EDT only.
 */
internal class SubtitlesPanel(
    private val host: Host,
    private val single: Boolean,
    /** The filter and the two checkboxes ([toolbar]) are placed by the host (in its tab strip). */
    barOutside: Boolean = false,
) : JPanel(BorderLayout()) {

    interface Host {
        val groups: List<SubtitleGroup>

        /** Reads [group] in the background, calling [SubtitlesPanel.groupChanged] when done. */
        fun read(group: SubtitleGroup)

        /** The file name [group]'s video is (or would be) saved under, with its extension; null while unknown. */
        fun videoFileName(group: SubtitleGroup): String?

        /** The folder [group]'s video goes to: its subtitles go beside it. */
        fun targetFolder(group: SubtitleGroup): String
        val categoryId: String?

        /** The videos "Download for all" covers: the ticked ones, or all when none is. */
        fun wantedGroups(): List<SubtitleGroup> = groups.filter { it.readable }

        /** Reads [group] in the background behind other reads (many at once), calling [groupChanged]. */
        fun readQueued(group: SubtitleGroup) = read(group)
    }

    /** A language of "Download for all": [code] as [languageOf] gives it, and how many read videos have it. */
    private data class Language(val code: String, val count: Int) {
        override fun toString(): String {
            val name = Locale.forLanguageTag(code).getDisplayName(Locale.getDefault()).takeIf { it.isNotBlank() && it != code } ?: code
            return if (count > 0) "$name ($count)" else name
        }
    }

    /** What "Download for all" covers: the videos still being read, and what came of the others. */
    private class Bulk(val language: String, val useAuto: Boolean, val translations: Boolean, val total: Int) {
        val pending: MutableSet<SubtitleGroup> = java.util.Collections.newSetFromMap(IdentityHashMap())
        var saved = 0
        var missing = 0
        var failed = 0
    }

    /** One subtitle a run saves. */
    private class Job(val group: SubtitleGroup, val info: YtInfo, val sub: YtSubtitle, val fileName: String, val targetFolder: String)

    private sealed class Item(val group: SubtitleGroup) {
        class Head(g: SubtitleGroup) : Item(g)
        class Sub(g: SubtitleGroup, val sub: YtSubtitle) : Item(g)
        class More(g: SubtitleGroup, val count: Int) : Item(g)
        class Note(g: SubtitleGroup, val text: String) : Item(g)
    }

    /** How a subtitle's run ended: the entry it listed, or null when it failed. */
    private class Outcome(val id: Long?)

    private val items = ArrayList<Item>()
    private val open = IdentityHashMap<SubtitleGroup, Boolean>()
    private val moreOpen = IdentityHashMap<SubtitleGroup, Boolean>()
    private val outcomes = IdentityHashMap<SubtitleGroup, HashMap<String, Outcome>>()

    private val txtFilter = JTextField().apply {
        columns = 16
        putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, text("VD_SUB_FILTER"))
        putClientProperty(FlatClientProperties.STYLE, "arc: 10")
    }
    private val chkAllAuto = JCheckBox(text("VD_SUB_SHOW_AUTO"))
    private val chkSrt = JCheckBox(text("VD_SUB_SRT"), AppContext.config.saveSubtitlesAsSrt)
    private val lblStatus = JLabel(" ")
    private val model = ItemsModel()
    private val table = JTable(model)

    private val cmbLanguage = javax.swing.JComboBox<Language>()
    private val chkUseAuto = JCheckBox(text("VD_SUB_BULK_AUTO"), true)
    private val btnBulk = JButton(" ")
    /** The last "Download for all": its counts stay on the status line. */
    private var bulk: Bulk? = null
    private var active: Run? = null

    /** Why the last single Download failed, on the status line until the next rebuild after another one. */
    private var lastError: String? = null
    private var languages: List<Language> = emptyList()

    /** The filter, Show all auto-generated and Save as SRT, in one row. */
    val toolbar: JPanel = JPanel().apply {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.X_AXIS)
        add(txtFilter.apply { maximumSize = preferredSize })
        add(Box.createRigidArea(scaledSize(12, 0)))
        add(chkAllAuto)
        add(Box.createRigidArea(scaledSize(12, 0)))
        add(chkSrt)
    }

    init {
        border = ScaledEmptyBorder(4, 4, 4, 4)
        if (!barOutside) add(JPanel(BorderLayout()).apply {
            border = ScaledEmptyBorder(0, 0, 6, 0)
            add(toolbar, BorderLayout.WEST)
        }, BorderLayout.NORTH)
        add(JScrollPane(table), BorderLayout.CENTER)
        // The status, and for a playlist "Download for all" on the same row.
        add(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            border = ScaledEmptyBorder(6, 2, 0, 0)
            add(lblStatus.apply { foreground = muted(); minimumSize = Dimension(0, 0) })
            add(Box.createHorizontalGlue())
            if (!single) {
                add(Box.createRigidArea(scaledSize(10, 0)))
                add(cmbLanguage.apply { maximumSize = preferredSize; toolTipText = text("VD_SUB_BULK_LANG") })
                add(Box.createRigidArea(scaledSize(8, 0)))
                add(chkUseAuto)
                add(Box.createRigidArea(scaledSize(8, 0)))
                add(btnBulk)
            }
        }, BorderLayout.SOUTH)
        btnBulk.addActionListener { startBulk() }

        table.tableHeader = null
        table.setShowGrid(false)
        table.intercellSpacing = Dimension(0, 0)
        table.rowHeight = 34.px
        table.fillsViewportHeight = true
        table.selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        table.putClientProperty("JTable.autoStartsEdit", false)
        table.putClientProperty("terminateEditOnFocusLost", true)
        table.columnModel.getColumn(0).cellRenderer = TextCell()
        table.columnModel.getColumn(1).apply {
            minWidth = 130.px; maxWidth = 130.px; preferredWidth = 130.px
            cellRenderer = ButtonCell()
            cellEditor = ButtonEditor()
        }
        table.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                val i = table.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
                if (table.columnAtPoint(e.point) == 0) clicked(items[i])
            }
        })

        txtFilter.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = rebuild()
            override fun removeUpdate(e: DocumentEvent) = rebuild()
            override fun changedUpdate(e: DocumentEvent) = rebuild()
        })
        chkAllAuto.addActionListener { rebuild() }
        chkSrt.addActionListener { AppContext.config.saveSubtitlesAsSrt = chkSrt.isSelected }

        // One video: its group is open. A playlist: the videos already read are.
        host.groups.forEach { open[it] = single || it.info != null }
        rebuild()
    }

    /** [group]'s read finished (or failed, or started): its rows are made again. */
    fun groupChanged(group: SubtitleGroup) {
        if (group.info != null && open[group] == null) open[group] = false
        active?.let { r ->
            val b = r.bulk
            if (b != null && group in b.pending && !group.reading && (group.info != null || group.readError != null)) {
                b.pending.remove(group)
                bulkPick(r, b, group)
                r.progress()
                r.maybeEnd()
            }
        }
        rebuild()
    }

    /** The ticked videos changed: the count on "Download for all". */
    fun wantedChanged() {
        if (single) return
        btnBulk.text = text("VD_SUB_BULK").format(host.wantedGroups().size)
        btnBulk.isEnabled = active == null && cmbLanguage.selectedItem != null && host.wantedGroups().isNotEmpty()
    }

    /** Every group may have changed (reads done, names changed). */
    fun refresh() = rebuild()

    /** The dialog closed: a run still going is cancelled. */
    fun stop() {
        active?.cancel()
    }

    private fun clicked(item: Item) {
        when (item) {
            is Item.Head -> toggle(item.group)
            is Item.More -> {
                moreOpen[item.group] = true
                rebuild()
            }
            else -> {}
        }
    }

    private fun toggle(g: SubtitleGroup) {
        if (!g.readable) return
        val on = open[g] != true
        open[g] = on
        if (on && g.info == null && !g.reading) host.read(g)
        rebuild()
    }

    private fun rebuild() {
        if (table.isEditing) table.cellEditor?.cancelCellEditing()
        val q = txtFilter.text.trim()
        items.clear()
        var total = 0
        for (g in host.groups) {
            val subs = g.info?.subtitles.orEmpty()
            total += subs.size
            val titleHit = q.isNotEmpty() && g.title.contains(q, ignoreCase = true)
            val matching = if (q.isEmpty() || titleHit) subs else subs.filter { matches(it, q) }
            if (q.isNotEmpty() && !titleHit && matching.isEmpty()) continue
            items.add(Item.Head(g))
            // A filter shows what it found, opened.
            if (open[g] != true && q.isEmpty()) continue
            when {
                g.info == null && g.readError != null -> items.add(Item.Note(g, g.readError!!))
                g.info == null -> items.add(Item.Note(g, text("VD_PL_LOADING_FORMATS")))
                subs.isEmpty() -> items.add(Item.Note(g, text("VD_SUB_NONE")))
                else -> {
                    val all = chkAllAuto.isSelected || moreOpen[g] == true || q.isNotEmpty()
                    val shownSubs = if (all) matching else matching.filter { !it.auto || it.original }
                    shownSubs.forEach { items.add(Item.Sub(g, it)) }
                    val hidden = matching.size - shownSubs.size
                    if (hidden > 0) items.add(Item.More(g, hidden))
                }
            }
        }
        model.fireTableDataChanged()
        updateLanguages()
        val read = host.groups.count { it.info != null }
        lblStatus.text = lastError ?: bulk?.let { bulkText(it) } ?: text("VD_SUB_STATUS").format(total, read, host.groups.size)
        wantedChanged()
    }

    // ---- download for all -----------------------------------------------------------------

    /** The languages the read videos have (uploaded, or automatic in the video's own language), most common first. */
    private fun updateLanguages() {
        if (single) return
        val counts = HashMap<String, Int>()
        host.groups.forEach { g ->
            g.info?.subtitles?.filter { !it.auto || it.original }?.map { languageOf(it.key) }?.toSet()
                ?.forEach { counts[it] = (counts[it] ?: 0) + 1 }
        }
        if (counts.isEmpty()) listOf(Locale.getDefault().language, "en").filter { it.isNotBlank() }.forEach { counts.putIfAbsent(it, 0) }
        val list = counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { Language(it.key, it.value) }
        if (list == languages) return
        val selected = (cmbLanguage.selectedItem as? Language)?.code
        languages = list
        cmbLanguage.removeAllItems()
        list.forEach { cmbLanguage.addItem(it) }
        val keep = list.indexOfFirst { it.code == selected }
        cmbLanguage.selectedIndex = if (keep >= 0) keep else 0
        cmbLanguage.maximumSize = cmbLanguage.preferredSize
    }

    private fun startBulk() {
        if (active != null) return
        lastError = null
        val lang = (cmbLanguage.selectedItem as? Language)?.code ?: return
        val wanted = host.wantedGroups()
        val b = Bulk(lang, chkUseAuto.isSelected, chkAllAuto.isSelected, wanted.size)
        bulk = b
        val r = Run(b)
        Logger.info("ytdlp", "Subtitles in $lang for ${wanted.size} videos")
        for (g in wanted) {
            when {
                g.info != null -> bulkPick(r, b, g)
                g.readError != null && !g.reading -> b.failed++
                else -> {
                    b.pending.add(g)
                    if (!g.reading) host.readQueued(g)
                }
            }
        }
        r.start()
    }

    /** [g] is read: its subtitle in the bulk's language goes into [r], unless it has none or one is saved. */
    private fun bulkPick(r: Run, b: Bulk, g: SubtitleGroup) {
        val info = g.info ?: run { b.failed++; return }
        val sub = pickFor(info, b.language, b.useAuto, b.translations) ?: run { b.missing++; return }
        if (state(g, sub) == State.SAVED) {
            b.saved++
            return
        }
        r.submit(job(g, info, sub))
    }

    private fun bulkText(b: Bulk): String {
        var t = text("VD_SUB_BULK_STATUS").format(Language(b.language, 0).toString(), b.saved, b.missing)
        if (b.failed > 0) t += "  ·  " + text("VD_SUB_BULK_FAILED").format(b.failed)
        return t
    }

    private fun matches(s: YtSubtitle, q: String) =
        s.key.contains(q, ignoreCase = true) || languageName(s).contains(q, ignoreCase = true)

    // ---- download -------------------------------------------------------------------------

    private fun keyOf(s: YtSubtitle) = "${s.auto}|${s.key}"

    private fun job(g: SubtitleGroup, info: YtInfo, s: YtSubtitle): Job {
        val name = subtitleName(host.videoFileName(g) ?: YtDlpSubtitlesNames.fallback(info), s, chkSrt.isSelected)
        return Job(g, info, s, name, host.targetFolder(g))
    }

    /** One subtitle's Download (or Retry): a run of its own. */
    private fun download(g: SubtitleGroup, s: YtSubtitle) {
        if (active != null) return
        lastError = null
        val info = g.info ?: return
        val r = Run(null)
        r.submit(job(g, info, s))
        r.start()
    }

    private enum class State { NEW, SAVED, FAILED, GONE }

    private fun state(g: SubtitleGroup, s: YtSubtitle): State {
        val o = outcomes[g]?.get(keyOf(s)) ?: return State.NEW
        val id = o.id ?: return State.FAILED
        return if (AppContext.db.getById(id) == null) State.GONE else State.SAVED
    }

    /**
     * Subtitles saved while the dialog waits ([overlay]): at most [YtDlpSubtitles.MAX_RUNNING] yt-dlp
     * runs at once, each in a folder of its own under [folder]. For "Download for all" ([bulk]) videos
     * not read yet join as their reads finish. When every one is done they are listed together
     * ([finish]); [cancel] stops them and lists nothing. Its fields are the EDT's.
     */
    private inner class Run(val bulk: Bulk?) {
        private val srt = chkSrt.isSelected
        private val cancelled = AtomicBoolean()
        private val folder = YtDlpSubtitles.runFolder()
        private val processes: MutableSet<AtomicReference<Process?>> = ConcurrentHashMap.newKeySet()
        private val pool = Executors.newFixedThreadPool(YtDlpSubtitles.MAX_RUNNING) { task ->
            Thread(task, "ytdlp-subtitle").apply { isDaemon = true }
        }
        private val overlay = BusyOverlay { cancel() }
        private val saved = ArrayList<Pair<Job, File>>()
        private val failed = ArrayList<Job>()
        private var queued = 0
        private var done = 0
        private var ended = false
        private var first: Job? = null

        fun submit(job: Job) {
            if (first == null) first = job
            val dir = File(folder, (queued++).toString())
            pool.execute {
                val ref = AtomicReference<Process?>()
                processes.add(ref)
                val result = runCatching { YtDlpSubtitles.save(job.info, job.sub, srt, dir, cancelled, ref) }
                processes.remove(ref)
                SwingUtilities.invokeLater { saved(job, result) }
            }
        }

        fun start() {
            active = this
            overlay.cover(this@SubtitlesPanel)
            progress()
            rebuild()
            maybeEnd()
        }

        private fun saved(job: Job, result: Result<File>) {
            if (ended) return
            done++
            result.onSuccess { saved.add(job to it) }.onFailure {
                Logger.error("ytdlp", "Couldn't save subtitle ${job.sub.key} of ${job.group.title}: ${it.message}")
                failed.add(job)
            }
            progress()
            maybeEnd()
        }

        fun progress() {
            val b = bulk
            if (b == null) {
                overlay.update(text("VD_SUB_RUN_ONE").format(first?.let { languageName(it.sub) } ?: ""))
                return
            }
            val finished = b.missing + b.failed + b.saved + done
            val reading = b.pending.size
            overlay.update(
                text("VD_SUB_RUN_N").format(finished.coerceAtMost(b.total), b.total),
                if (reading > 0) text("VD_SUB_RUN_READING").format(reading) else null,
                finished, b.total,
            )
        }

        fun maybeEnd() {
            if (ended || done < queued || bulk?.pending?.isNotEmpty() == true) return
            finish()
        }

        /** Every subtitle is done: the saved ones are listed, in the order they were asked for. */
        private fun finish() {
            ended = true
            pool.shutdown()
            for ((job, file) in saved) {
                val id = try {
                    YtDlpSubtitles.list(file, job.fileName, job.info.webpageUrl, job.targetFolder, host.categoryId, srt)
                } catch (e: Exception) {
                    Logger.error("ytdlp", "Couldn't list subtitle ${job.sub.key} of ${job.group.title}", e)
                    null
                }
                outcomes.getOrPut(job.group) { HashMap() }[keyOf(job.sub)] = Outcome(id)
                if (id != null) bulk?.let { it.saved++ } else bulk?.let { it.failed++ }
            }
            for (job in failed) {
                outcomes.getOrPut(job.group) { HashMap() }[keyOf(job.sub)] = Outcome(null)
                bulk?.let { it.failed++ }
            }
            if (bulk == null && failed.isNotEmpty()) {
                lastError = text("VD_SUB_ONE_FAILED").format(languageName(failed[0].sub))
            }
            deleteFolder()
            close()
        }

        /** Cancel, or the dialog closed: yt-dlp is stopped and nothing is listed. */
        fun cancel() {
            if (ended) return
            ended = true
            Logger.info("ytdlp", "Subtitle run cancelled")
            cancelled.set(true)
            processes.forEach { it.get()?.destroyForcibly() }
            pool.shutdownNow()
            if (bulk != null) this@SubtitlesPanel.bulk = null
            deleteFolder()
            close()
        }

        private fun deleteFolder() {
            Thread({
                pool.awaitTermination(30, TimeUnit.SECONDS)
                folder.deleteRecursively()
            }, "ytdlp-subtitle-cleanup").apply { isDaemon = true }.start()
        }

        private fun close() {
            overlay.uncover()
            if (active === this) active = null
            rebuild()
        }
    }

    // ---- table parts ----------------------------------------------------------------------

    private inner class ItemsModel : AbstractTableModel() {
        override fun getRowCount() = items.size
        override fun getColumnCount() = 2
        override fun getValueAt(r: Int, c: Int): Any = items[r]
        override fun isCellEditable(r: Int, c: Int): Boolean {
            val it = items[r] as? Item.Sub ?: return false
            return c == 1 && active == null && state(it.group, it.sub).let { s -> s == State.NEW || s == State.FAILED }
        }
        override fun setValueAt(v: Any?, r: Int, c: Int) {}
    }

    private fun background(sel: Boolean) = if (sel) table.selectionBackground else table.background
    private fun foreground(sel: Boolean) = if (sel) table.selectionForeground else table.foreground

    private val openIcon = createIcon(RemixIcon.ARROW_DOWN_S_LINE, 16, Color.GRAY)
    private val closedIcon = createIcon(RemixIcon.ARROW_RIGHT_S_LINE, 16, Color.GRAY)

    /** A video's title and counts, a subtitle's language and kind, "+ N more", or a note. */
    private inner class TextCell : JPanel(BorderLayout(8.px, 0)), TableCellRenderer {
        private val main = JLabel()
        private val side = JLabel()
        private val plain: Font = main.font
        private val bold: Font = plain.deriveFont(Font.BOLD)

        init {
            add(main, BorderLayout.CENTER)
            add(side, BorderLayout.EAST)
            side.font = plain.deriveFont(plain.size2D - 1f)
        }

        override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, focus: Boolean, r: Int, c: Int): Component {
            val item = v as Item
            background = background(sel)
            val fg = foreground(sel)
            main.foreground = fg
            main.icon = null
            main.font = plain
            side.text = ""
            side.foreground = if (sel) fg else muted()
            border = ScaledEmptyBorder(0, 6, 0, 8)
            when (item) {
                is Item.Head -> {
                    val g = item.group
                    main.font = bold
                    main.text = g.title
                    main.icon = if (open[g] == true || txtFilter.text.isNotBlank()) openIcon else closedIcon
                    if (!g.readable) main.foreground = muted()
                    val subs = g.info?.subtitles
                    side.text = when {
                        !g.readable -> text("VD_PL_UNAVAILABLE")
                        subs != null -> text("VD_SUB_COUNTS").format(subs.count { !it.auto }, subs.count { it.auto })
                        g.reading -> text("VD_PL_LOADING_FORMATS")
                        g.readError != null -> text("VD_SUB_READ_FAILED")
                        else -> text("VD_SUB_NOT_READ")
                    }
                }
                is Item.Sub -> {
                    border = ScaledEmptyBorder(0, 30, 0, 8)
                    main.text = languageName(item.sub)
                    side.text = text(when {
                        !item.sub.auto -> "VD_SUB_UPLOADED"
                        item.sub.original -> "VD_SUB_AUTO"
                        else -> "VD_SUB_AUTO_TRANSLATED"
                    }) + "  ·  " + item.sub.key.removeSuffix("-orig")
                }
                is Item.More -> {
                    border = ScaledEmptyBorder(0, 30, 0, 8)
                    main.text = text("VD_SUB_MORE").format(item.count)
                    main.foreground = UIManager.getColor("Component.linkColor") ?: fg
                }
                is Item.Note -> {
                    border = ScaledEmptyBorder(0, 30, 0, 8)
                    main.text = item.text
                    main.foreground = if (sel) fg else muted()
                }
            }
            return this
        }
    }

    private fun buttonText(state: State) = when (state) {
        State.NEW -> text("ND_DOWNLOAD")
        State.SAVED -> text("VD_SUB_SAVED")
        State.FAILED -> text("VD_PL_RETRY")
        State.GONE -> text("VD_SUB_REMOVED")
    }

    private fun button() = JButton().apply {
        isFocusable = false
        putClientProperty(FlatClientProperties.STYLE, "arc: 8; margin: 1,8,1,8")
    }

    private fun cellPanel(b: JButton) = JPanel(BorderLayout()).apply {
        border = ScaledEmptyBorder(4, 4, 4, 8)
        add(b, BorderLayout.CENTER)
    }

    private inner class ButtonCell : TableCellRenderer {
        private val button = button()
        private val panel = cellPanel(button)
        private val empty = JLabel().apply { isOpaque = true }

        override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, focus: Boolean, r: Int, c: Int): Component {
            val item = v as Item
            empty.background = background(sel)
            if (item !is Item.Sub) return empty
            val s = state(item.group, item.sub)
            button.text = buttonText(s)
            button.isEnabled = s == State.NEW || s == State.FAILED
            panel.background = background(sel)
            return panel
        }
    }

    private inner class ButtonEditor : AbstractCellEditor(), TableCellEditor {
        private val button = button()
        private val panel = cellPanel(button)
        private var item: Item.Sub? = null

        init {
            button.addActionListener {
                val it = item
                fireEditingStopped()
                if (it != null) SwingUtilities.invokeLater { download(it.group, it.sub) }
            }
        }

        override fun getTableCellEditorComponent(t: JTable, v: Any?, sel: Boolean, r: Int, c: Int): Component {
            val sub = v as Item.Sub
            item = sub
            button.text = buttonText(state(sub.group, sub.sub))
            panel.background = background(true)
            return panel
        }

        override fun getCellEditorValue(): Any? = item
    }

    private fun muted(): Color = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY

    companion object {
        /** A subtitle key's language: `-orig` and a country (`en-US`) dropped, a script (`zh-Hans`) kept. */
        fun languageOf(key: String): String {
            val k = key.removeSuffix("-orig")
            val parts = k.split('-')
            return if (parts.size == 2 && parts[1].length == 2 && parts[1].all { it.isLetter() }) parts[0] else k
        }

        /**
         * The subtitle "Download for all" takes from a video for [language]: an uploaded one (the exact
         * key first), else with [useAuto] the automatic one in the video's own language, else with
         * [translations] a machine translation; null when it has none.
         */
        fun pickFor(info: YtInfo, language: String, useAuto: Boolean, translations: Boolean): YtSubtitle? {
            val subs = info.subtitles
            subs.filter { !it.auto && languageOf(it.key) == language }.let { up ->
                (up.firstOrNull { it.key == language } ?: up.firstOrNull())?.let { return it }
            }
            if (useAuto) subs.firstOrNull { it.original && languageOf(it.key) == language }?.let { return it }
            if (translations) subs.firstOrNull { it.auto && !it.original && it.key == language }?.let { return it }
            return null
        }

        /**
         * The site's name for it, else the language's name in the user's language, else the key. An
         * auto track in the video's own language loses the site's "(Original)": its side text already
         * says it is auto-generated, and translations are marked as such.
         */
        fun languageName(s: YtSubtitle): String = s.name?.takeIf { it.isNotBlank() }
            ?.let { if (s.original) it.replace(Regex("""\s*\(Original\)\s*$""", RegexOption.IGNORE_CASE), "").ifBlank { it } else it }
            ?: run {
            val tag = s.key.removeSuffix("-orig")
            Locale.forLanguageTag(tag).getDisplayName(Locale.getDefault()).takeIf { it.isNotBlank() && it != tag } ?: s.key
        }

        /**
         * The subtitle's file name beside its video: the video's name without its extension, the
         * language (`en`, not `en-orig`), `.auto` for an automatic one, and `.srt` or `.vtt` (changed
         * when yt-dlp writes another format).
         */
        fun subtitleName(videoFileName: String, s: YtSubtitle, srt: Boolean): String {
            val base = videoFileName.substringBeforeLast('.', videoFileName)
            val lang = s.key.removeSuffix("-orig")
            val name = base + "." + lang + (if (s.auto) ".auto" else "") + "." + (if (srt) "srt" else "vtt")
            return FileUtils.sanitizeFileName(name)?.takeIf { it.isNotBlank() } ?: name
        }
    }
}

/** A name for a video's subtitles when the page can't say what the video is saved as. */
internal object YtDlpSubtitlesNames {
    fun fallback(info: YtInfo): String =
        (FileUtils.sanitizeFileName(info.title.take(150).trim())?.takeIf { it.isNotBlank() } ?: "video") + ".mp4"
}
