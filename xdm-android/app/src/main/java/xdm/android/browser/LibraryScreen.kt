// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import xdm.android.R

/** Bookmarks and history, full screen over the browser, with search. */
internal class LibraryScreen(
    private val activity: Activity,
    private val library: BrowserLibrary,
    private val open: (String) -> Unit,
    private val onBookmarksChanged: () -> Unit,
) {
    private val dialog = Dialog(activity, R.style.Theme_Xdm)
    private val content = LayoutInflater.from(activity).inflate(R.layout.library_screen, null)
    private val list = content.findViewById<ListView>(R.id.library_list)
    private val empty = content.findViewById<TextView>(R.id.library_empty)
    private val search = content.findViewById<EditText>(R.id.library_search)
    private val clear = content.findViewById<View>(R.id.library_clear)
    private val bookmarksTab = content.findViewById<View>(R.id.library_tab_bookmarks)
    private val historyTab = content.findViewById<View>(R.id.library_tab_history)
    private val adapter = Adapter()
    private var showingHistory = false

    init {
        // A full-screen dialog in the app's own theme, so it follows dark mode like the rest.
        dialog.setContentView(content)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            dialog.dismiss()
            open(adapter.pages[position].url)
        }
        content.findViewById<View>(R.id.library_back).setOnClickListener { dialog.dismiss() }
        bookmarksTab.setOnClickListener { select(history = false) }
        historyTab.setOnClickListener { select(history = true) }
        clear.setOnClickListener { askClearHistory() }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

            override fun afterTextChanged(s: Editable?) = reload()
        })
    }

    fun show(history: Boolean) {
        select(history)
        dialog.show()
    }

    private fun select(history: Boolean) {
        showingHistory = history
        bookmarksTab.isSelected = !history
        historyTab.isSelected = history
        clear.visibility = if (history) View.VISIBLE else View.GONE
        reload()
    }

    private fun reload() {
        val filter = search.text.toString().trim()
        val shown: (List<Page>) -> Unit = { pages ->
            adapter.pages = pages
            adapter.notifyDataSetChanged()
            empty.visibility = if (pages.isEmpty()) View.VISIBLE else View.GONE
            empty.setText(if (showingHistory) R.string.library_empty_history else R.string.library_empty_bookmarks)
        }
        when {
            showingHistory -> library.history(filter, LIMIT, shown)
            filter.isEmpty() -> library.bookmarks(LIMIT, shown)
            else -> library.searchBookmarks(filter, LIMIT, shown)
        }
    }

    private fun askClearHistory() {
        val now = System.currentTimeMillis()
        val since = longArrayOf(now - DateUtils.HOUR_IN_MILLIS, now - DateUtils.DAY_IN_MILLIS, now - DateUtils.WEEK_IN_MILLIS, 0)
        val labels = arrayOf(R.string.clear_last_hour, R.string.clear_last_day, R.string.clear_last_week, R.string.clear_all_time)
            .map { activity.getString(it) }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(R.string.clear_history)
            .setItems(labels) { _, which -> library.clearHistory(since[which]) { reload() } }
            .show()
    }

    private inner class Adapter : BaseAdapter() {
        var pages: List<Page> = emptyList()

        override fun getCount() = pages.size

        override fun getItem(position: Int) = pages[position]

        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: LayoutInflater.from(activity).inflate(R.layout.suggestion_row, parent, false)
            val page = pages[position]
            row.findViewById<ImageView>(R.id.suggestion_icon).setImageResource(if (showingHistory) R.drawable.ic_history else R.drawable.ic_star)
            row.findViewById<TextView>(R.id.suggestion_title).text = page.title.ifBlank { page.url }
            row.findViewById<TextView>(R.id.suggestion_subtitle).apply {
                visibility = View.VISIBLE
                text = if (showingHistory) {
                    UrlInput.display(page.url) + " · " + DateUtils.getRelativeTimeSpanString(page.time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                } else {
                    page.url
                }
            }
            row.findViewById<ImageButton>(R.id.suggestion_fill).apply {
                setImageResource(R.drawable.ic_close)
                contentDescription = activity.getString(R.string.library_remove)
                setOnClickListener {
                    if (showingHistory) {
                        library.removeHistory(page.url) { reload() }
                    } else {
                        library.removeBookmark(page.url) {
                            reload()
                            onBookmarksChanged()
                        }
                    }
                }
            }
            return row
        }
    }

    private companion object {
        const val LIMIT = 500
    }
}
