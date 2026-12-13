package xdm.app.ui.components

import xdm.core.util.Logger
import xdm.manager.DbRecord
import xdm.manager.RecordStatus
import xdm.manager.getFileFolder
import java.awt.Component
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.dnd.DnDConstants
import java.awt.dnd.DragGestureEvent
import java.awt.dnd.DragSource
import java.awt.dnd.DragSourceAdapter
import java.awt.dnd.DragSourceDropEvent
import java.io.File
import javax.swing.JTable

/** Files as `javaFileListFlavor`; AWT offers them to native targets as a file drop (`text/uri-list` on Linux). */
class FileTransferable(private val files: List<File>) : Transferable {
    override fun getTransferDataFlavors() = arrayOf(DataFlavor.javaFileListFlavor)

    override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.javaFileListFlavor

    override fun getTransferData(flavor: DataFlavor): Any {
        if (!isDataFlavorSupported(flavor)) throw UnsupportedFlavorException(flavor)
        return files
    }
}

/**
 * Dragging finished downloads out of the list into a file manager, mail, chat or any other app that takes files.
 * Copy only: the list keeps pointing at the file, so a drop target must not move it away (Explorer and Finder
 * move by default on the same disk when the source allows it).
 */
object FileDrag {
    /** True from the start of a drag until its drop ends; the list keeps its hover row while it is set. */
    @Volatile
    var active = false
        private set

    /** Makes [components] drag sources; [files] gives what to drag when a drag starts (empty: no drag). */
    fun install(files: () -> List<File>, vararg components: Component) {
        val source = DragSource.getDefaultDragSource()
        for (c in components) {
            source.createDefaultDragGestureRecognizer(c, DnDConstants.ACTION_COPY) { dge: DragGestureEvent ->
                val list = files()
                if (list.isEmpty()) return@createDefaultDragGestureRecognizer
                try {
                    active = true
                    dge.startDrag(DragSource.DefaultCopyDrop, FileTransferable(list), object : DragSourceAdapter() {
                        override fun dragDropEnd(dsde: DragSourceDropEvent) {
                            active = false
                        }
                    })
                } catch (e: Exception) {
                    // InvalidDnDOperationException when another drag is still running.
                    active = false
                    Logger.error(e)
                }
            }
        }
    }

    /** The files of the [records] that are finished and still on disk (a batch or torrent folder counts as one). */
    fun filesOf(records: List<DbRecord>): List<File> = records.mapNotNull { ent ->
        if (ent.status != RecordStatus.FINISHED) return@mapNotNull null
        val (name, folder) = getFileFolder(ent) ?: return@mapNotNull null
        if (name == null || folder == null) return@mapNotNull null
        File(folder, name).takeIf { it.exists() }
    }
}

/**
 * What a drag from list row [viewRow] ([entry]) carries: the whole selection when the row is part of it, as in a
 * file manager, otherwise that row alone.
 */
internal fun dragFilesForRow(table: JTable, model: MainListViewModel, viewRow: Int, entry: DbRecord?): List<File> {
    if (viewRow == -1 || entry == null) return emptyList()
    val records = if (viewRow < table.rowCount && table.isRowSelected(viewRow)) {
        table.selectedRows.asList().mapNotNull { model.getItemAt(table.convertRowIndexToModel(it)) }
    } else {
        listOf(entry)
    }
    return FileDrag.filesOf(records)
}
