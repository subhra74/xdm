package xdm.app.ui.components

import xdm.manager.DownloadCategory
import xdm.manager.RecordStatus
import javax.swing.RowFilter

/** [filterCategory] is null for "All types". */
class MainListViewFilter(
    var filterState: FilterState,
    var filterCategory: DownloadCategory?,
    var searchText: String,
    /** Only the downloads of this named queue; null for all. */
    var filterQueue: String? = null,
) :
    RowFilter<MainListViewModel, Int>() {
    override fun include(entry: Entry<out MainListViewModel, out Int>): Boolean {
        val index = entry.identifier
        val model = entry.model as MainListViewModel
        if (index < 0 || index >= model.rowCount) return false
        val rec = model.getItemAt(index) ?: return false
        if (searchText.isNotBlank() && !rec.fileName.contains(searchText, ignoreCase = true)) {
            return false
        }
        if (filterQueue != null && rec.queueId != filterQueue) return false
        return when (filterState) {
            FilterState.Incomplete -> {
                if (rec.status == RecordStatus.FINISHED) {
                    return false
                }
                matchCategory(rec.categoryId)
            }

            FilterState.Completed -> {
                if (rec.status != RecordStatus.FINISHED) {
                    return false
                }
                matchCategory(rec.categoryId)
            }

            else -> matchCategory(rec.categoryId)
        }
    }

    /** A download is listed under the category it was saved with; None downloads only under All types. */
    private fun matchCategory(categoryId: String?): Boolean =
        filterCategory?.let { it.id == categoryId } ?: true
}
