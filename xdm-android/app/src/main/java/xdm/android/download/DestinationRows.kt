// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import xdm.android.BottomSheet
import xdm.android.R
import xdm.android.storage.DocIds
import xdm.android.storage.FolderPickerHost
import xdm.core.util.FormatHelper
import xdm.manager.CategoryRules
import xdm.manager.DownloadCategory
import java.io.File
import kotlin.concurrent.thread

/**
 * The rows the New download and video sheets share, as in the desktop's dialogs: Category with the
 * file's size beside it, Save to, the free space there, and Segments.
 *
 * With [autoCategory] (a capture from the browser) the category rules pick the category, and run again
 * as the file name changes until the user picks one; an address typed by hand starts at None. The folder
 * follows the category (None: the folder last picked under None) until the user picks a folder; picked
 * folders are remembered for the Save to list.
 */
class DestinationRows(
    private val activity: Activity,
    fileName: String,
    private val url: String?,
    private val pageUrl: String?,
    private val autoCategory: Boolean,
    /** False for a torrent: libtorrent has no segments to set. */
    private val withSegments: Boolean = true,
) {
    private val downloads = Downloads.instance
    private val density = activity.resources.displayMetrics.density
    private val categories = downloads.settings.categories
    // As on the desktop: captures start at the rule match unless None is remembered; the rest at None.
    private var category: DownloadCategory? = if (autoCategory && !downloads.settings.rememberNone) match(fileName) else null
    private var categoryPicked = false
    private var pickedFolder: String? = null
    private val main = Handler(Looper.getMainLooper())

    /** The file's size when known, for the low-space warning. */
    var size: Long? = null
        set(value) {
            field = value
            refreshSpace()
        }

    var segments: Int = downloads.settings.maxSegments.coerceIn(MIN_SEGMENTS, MAX_SEGMENTS)
        private set

    val categoryId: String? get() = category?.id

    /** The folder the file is saved to. */
    val folder: String get() = pickedFolder ?: defaultFolder

    /** Where the current category saves when no folder is picked. */
    private val defaultFolder: String get() = category?.folder ?: downloads.settings.noneFolder

    private val categoryValue = TextView(activity, null, 0, R.style.Xdm_FieldValue).apply {
        isClickable = true
        setOnClickListener { pickCategory() }
    }
    private val folderValue = TextView(activity, null, 0, R.style.Xdm_FieldValue).apply {
        isClickable = true
        background = null
        setOnClickListener { pickFolder() }
    }
    /** The file's size, or a stream's quality; set by the sheet. */
    val sizeInfo = TextView(activity).apply {
        setTextColor(activity.getColor(R.color.text_primary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        // Lines up with the category's value beside it; only as wide as its text needs.
        minHeight = dp(48)
        gravity = Gravity.CENTER
        isSingleLine = true
        text = "---"
    }
    private val space = TextView(activity).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(0, dp(6), 0, 0)
    }
    private val segmentCount = TextView(activity).apply {
        gravity = Gravity.CENTER
        minWidth = dp(32)
        setTextColor(activity.getColor(R.color.text_primary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
    }

    /** Android 7–10, the phone's storage without the permission: Download will ask for it. */
    private val storageNote = TextView(activity).apply {
        setText(R.string.destination_needs_storage)
        setTextColor(activity.getColor(R.color.text_secondary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        visibility = View.GONE
    }

    /** The rows, to add to the sheet's content under the name field. */
    val view: LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        listOfNotNull(categoryRow(), label(R.string.field_save_to), folderRow(), space, storageNote, segmentsRow().takeIf { withSegments })
            .forEach { addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
    }

    init {
        show()
    }

    /** The name was edited: until the user picks a category, a capture's category follows it. */
    fun fileNameChanged(name: String) {
        if (!autoCategory || categoryPicked || downloads.settings.rememberNone) return
        val matched = match(name)
        if (matched?.id == category?.id) return
        category = matched
        show()
    }

    private fun match(name: String): DownloadCategory? = CategoryRules.match(name, url, pageUrl, categories)

    private fun show() {
        categoryValue.text = FileTypes.categoryName(activity, category)
        folderValue.text = LocationLabels.of(activity, folder)
        storageNote.visibility = if (downloads.storage.needsPermission(folder)) View.VISIBLE else View.GONE
        refreshSpace()
    }

    private fun pickCategory() {
        val choices = listOf<DownloadCategory?>(null) + categories
        BottomSheet(activity, activity.getString(R.string.field_category))
            .choices(choices.map { FileTypes.categoryName(activity, it) }, choices.indexOfFirst { it?.id == category?.id }) {
                category = choices[it]
                categoryPicked = true
                // Only None is remembered: a hand-picked None sticks, a hand-picked category clears it.
                downloads.settings.rememberNone = category == null
                show()
            }
            .show()
    }

    /**
     * The category's folder, the download folder, the recently picked folders (none of which asks for
     * access again), or any folder through the system picker.
     */
    private fun pickFolder() {
        val base = downloads.settings.baseFolder
        val categoryFolder = category?.folder?.takeIf { it != base }
        val sheet = BottomSheet(activity, activity.getString(R.string.field_save_to))
        fun add(icon: Int, title: String, location: String) =
            sheet.option(icon, title, LocationLabels.of(activity, location), selected = location == folder) { choose(location) }
        categoryFolder?.let {
            add(FileTypes.categoryIcon(category), activity.getString(R.string.save_to_category, FileTypes.categoryName(activity, category)), it)
        }
        add(R.drawable.ic_download, activity.getString(R.string.save_to_base), base)
        val recent = downloads.settings.folderHistory.filter { it != base && it != categoryFolder }
        if (recent.isNotEmpty()) sheet.section(activity.getString(R.string.save_to_recent))
        recent.forEach { add(R.drawable.ic_history, folderName(it), it) }
        sheet.divider()
            .option(R.drawable.ic_folder, activity.getString(R.string.save_in_other), null, action = true) { browse() }
            .show()
    }

    /** A recent folder's own name (the last part of its path), or the volume's name for a volume's root. */
    private fun folderName(location: String): String {
        val label = LocationLabels.of(activity, location)
        return label.substringAfterLast(" › ").substringAfterLast('/').ifEmpty { label }
    }

    /** The system picker, opened at the folder chosen now. */
    private fun browse() {
        val start = folder.takeUnless { it.startsWith("content:") }?.let { DocIds.forPath(downloads.storage.volumes(), it) }
        (activity as? FolderPickerHost)?.pickFolder(start) { uri ->
            uri?.let { StorageDialog.grantedLocation(activity, it) }?.let { choose(it) }
        }
    }

    private fun choose(location: String) {
        // The category's own folder and the download folder are always in the list; the rest is history.
        val listed = location == category?.folder || location == downloads.settings.baseFolder
        if (category == null || !listed) downloads.settings.folderPicked(location, noCategory = category == null, addToHistory = !listed)
        // What the category follows anyway needs no pick.
        pickedFolder = location.takeIf { it != defaultFolder }
        show()
    }

    /** The folder's name opens the Save to list; the folder button goes straight to the system picker. */
    private fun folderRow(): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundResource(R.drawable.field_outline_clickable)
        addView(folderValue, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val size = activity.resources.getDimensionPixelSize(R.dimen.toolbar_button)
        addView(ImageButton(activity, null, 0, R.style.Xdm_ToolbarButton).apply {
            setImageResource(R.drawable.ic_folder)
            imageTintList = activity.getColorStateList(R.color.text_secondary)
            contentDescription = activity.getString(R.string.save_in_other)
            setOnClickListener { browse() }
        }, size, size)
    }

    /** Free space on the folder's volume, looked up off the main thread (SAF folders ask a provider). */
    private fun refreshSpace() {
        val location = folder
        val needed = size
        thread(name = "free-space") {
            val free = usableSpace(location)
            main.post {
                if (location != folder) return@post
                if (free == null) {
                    space.visibility = View.GONE
                    return@post
                }
                space.visibility = View.VISIBLE
                val freeText = FormatHelper.formatSize(free.toDouble())
                val low = needed != null && needed > free
                space.text = if (low) activity.getString(R.string.free_space_low, freeText, FormatHelper.formatSize(needed!!.toDouble()))
                else activity.getString(R.string.free_space, freeText)
                space.setTextColor(activity.getColor(if (low) R.color.danger else R.color.text_secondary))
            }
        }
    }

    /** A folder that doesn't exist yet (a category's, made on the first download) counts by its nearest parent. */
    private fun usableSpace(location: String): Long? {
        if (location.startsWith("content:")) {
            val storage = downloads.storage
            return listOf(location, location.substringBefore('#') + "#").firstNotNullOfOrNull { loc ->
                runCatching { storage.folder(loc).usableSpace() }.getOrNull()?.takeIf { it > 0 }
            }
        }
        var dir: File? = File(location)
        while (dir != null && !dir.isDirectory) dir = dir.parentFile
        return dir?.usableSpace?.takeIf { it > 0 }
    }

    /** Category on the left, taking the room; Size on the right, as wide as it needs and centred. */
    private fun categoryRow(): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(column(label(R.string.field_category), categoryValue), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // The size fills the height beside the category's value, so the two centre on the same line.
        val sizeColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(R.string.field_size).apply { gravity = Gravity.CENTER_HORIZONTAL },
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(sizeInfo, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        addView(sizeColumn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            marginStart = dp(16)
        })
        isBaselineAligned = false
    }

    private fun column(vararg views: View) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        views.forEach { addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
    }

    private fun segmentsRow(): View {
        fun stepper(icon: Int, description: Int, delta: Int) = ImageButton(activity, null, 0, R.style.Xdm_ToolbarButton).apply {
            setImageResource(icon)
            imageTintList = activity.getColorStateList(R.color.text_secondary)
            contentDescription = activity.getString(description)
            setOnClickListener {
                segments = (segments + delta).coerceIn(MIN_SEGMENTS, MAX_SEGMENTS)
                segmentCount.text = segments.toString()
            }
        }
        segmentCount.text = segments.toString()
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
            addView(TextView(activity).apply {
                setText(R.string.field_segments)
                setTextColor(activity.getColor(R.color.text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val size = activity.resources.getDimensionPixelSize(R.dimen.toolbar_button)
            addView(stepper(R.drawable.ic_remove, R.string.segments_less, -1), size, size)
            addView(segmentCount)
            addView(stepper(R.drawable.ic_add, R.string.segments_more, 1), size, size)
        }
    }

    private fun label(text: Int) = fieldLabel(activity, text)

    private fun dp(v: Int) = (v * density).toInt()

    companion object {
        const val MIN_SEGMENTS = 1
        const val MAX_SEGMENTS = 32

        /** The small caption over a field. */
        fun fieldLabel(activity: Activity, text: Int) = TextView(activity, null, 0, R.style.Xdm_FieldLabel).apply { setText(text) }
    }
}
