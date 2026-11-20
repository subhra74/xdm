// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.annotation.SuppressLint
import android.app.Activity
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import xdm.android.R
import xdm.core.util.FormatHelper
import xdm.manager.torrent.TorrentSelection

/**
 * A torrent's files as a folding tree, the rows of [TorrentSelection] (folders first, then files, by name). Used by
 * Add torrent (a checkbox per row, [checks]) and by Torrent details' Files tab (a priority and progress per row,
 * [trailing]). A [ListView] of a fixed height, so a torrent with thousands of files makes only the rows on
 * screen; it scrolls on its own inside the sheet.
 */
class TorrentTree(
    private val activity: Activity,
    /** All rows, folded or not; [visible] gives the ones to show. */
    private val visible: () -> List<TorrentSelection.Row>,
    private val isExpanded: (TorrentSelection.Row) -> Boolean,
    private val onFold: (TorrentSelection.Row) -> Unit,
    /** Checkbox state (true, false, null for some files of a folder) and its change; null: no checkboxes. */
    private val checks: Checks? = null,
    /** The text at the end of a row; the size when null. */
    private val trailing: ((TorrentSelection.Row) -> String)? = null,
    /** A tap on a row's text (not its arrow or checkbox). */
    private val onRowTap: ((TorrentSelection.Row) -> Unit)? = null,
) {
    class Checks(val state: (TorrentSelection.Row) -> Boolean?, val set: (TorrentSelection.Row, Boolean) -> Unit)

    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private val adapter = object : BaseAdapter() {
        override fun getCount() = visible().size
        override fun getItem(position: Int) = visible()[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder = (convertView?.tag as? Holder) ?: Holder()
            holder.bind(visible()[position])
            return holder.view
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    val view: ListView = ListView(activity).apply {
        adapter = this@TorrentTree.adapter
        divider = null
        isVerticalScrollBarEnabled = true
        // Inside the sheet's own scroll view: a drag that starts on the list scrolls the list.
        setOnTouchListener { v, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) v.parent.requestDisallowInterceptTouchEvent(true)
            false
        }
    }

    /** The rows changed (folded, ticked, new progress). */
    fun refresh() {
        adapter.notifyDataSetChanged()
        val rows = adapter.count
        val max = (activity.resources.displayMetrics.heightPixels * 0.4f).toInt()
        val wanted = (rows * dp(ROW_DP)).coerceAtMost(max).coerceAtLeast(dp(ROW_DP))
        if (view.layoutParams?.height != wanted) {
            view.layoutParams = (view.layoutParams ?: ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, wanted))
                .also { it.height = wanted }
            view.requestLayout()
        }
    }

    private inner class Holder {
        val check = CheckBox(activity).apply { visibility = if (checks == null) View.GONE else View.VISIBLE }
        val indent = View(activity)
        val arrow = TextView(activity).apply {
            gravity = Gravity.CENTER
            setTextColor(activity.getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        val icon = ImageView(activity)
        val name = TextView(activity).apply {
            setTextColor(activity.getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        val end = TextView(activity).apply {
            setTextColor(activity.getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isSingleLine = true
            setPadding(dp(8), 0, 0, 0)
        }
        val view = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(ROW_DP)
            addView(check, dp(40), dp(40))
            addView(indent, 0, 1)
            addView(arrow, dp(24), dp(ROW_DP))
            addView(icon, dp(20), dp(20))
            addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
            addView(end)
            tag = this@Holder
        }
        private var row: TorrentSelection.Row? = null

        init {
            arrow.setOnClickListener { row?.let { if (it.isFolder) { onFold(it); refresh() } } }
            check.setOnClickListener {
                val r = row ?: return@setOnClickListener
                checks?.set?.invoke(r, check.isChecked)
                refresh()
            }
            val tap = View.OnClickListener {
                val r = row ?: return@OnClickListener
                when {
                    onRowTap != null -> onRowTap.invoke(r)
                    r.isFolder -> { onFold(r); refresh() }
                    checks != null -> { checks.set(r, !(checks.state(r) ?: false)); refresh() }
                }
            }
            name.setOnClickListener(tap)
            end.setOnClickListener(tap)
            icon.setOnClickListener(tap)
        }

        fun bind(r: TorrentSelection.Row) {
            row = r
            indent.layoutParams = (indent.layoutParams as LinearLayout.LayoutParams).apply { width = dp(16 * r.depth) }
            arrow.text = if (!r.isFolder) "" else if (isExpanded(r)) "▾" else "▸"
            icon.setImageResource(if (r.isFolder) R.drawable.ic_folder else FileTypes.icon(r.name))
            icon.imageTintList = activity.getColorStateList(R.color.text_secondary)
            name.text = r.name
            end.text = trailing?.invoke(r) ?: FormatHelper.formatSize(r.size.toDouble())
            if (checks != null) {
                val state = checks.state(r)
                check.isChecked = state != false
                // Some files of a folder: a dimmed tick.
                check.alpha = if (state == null) 0.5f else 1f
            }
        }
    }

    private companion object {
        const val ROW_DP = 44
    }
}
