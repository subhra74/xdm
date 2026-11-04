// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.adblock

import android.app.Activity
import android.app.Dialog
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.URLUtil
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import xdm.android.BottomSheet
import xdm.android.R
import kotlin.concurrent.thread

/**
 * The filter lists, full screen over the browser: switch lists on or off, add one by URL, remove one
 * that was added, update now. Leaving the screen applies the changes: lists switched on that aren't in
 * the app are downloaded first, otherwise the engine is recompiled if anything changed.
 */
class FilterListsScreen(private val activity: Activity, private val adBlocker: AdBlocker) {
    private val dialog = Dialog(activity, R.style.Theme_Xdm)
    private val content = LayoutInflater.from(activity).inflate(R.layout.filter_lists_screen, null)
    private val rows: LinearLayout = content.findViewById(R.id.lists_rows)
    private val updateButton: View = content.findViewById(R.id.lists_update)
    private val main = Handler(Looper.getMainLooper())
    private var changed = false

    /** Switches made so far; an update clears [changed] only if none came while it ran. */
    private var edits = 0

    init {
        // A full-screen dialog in the app's own theme, so it follows dark mode like the rest.
        dialog.setContentView(content)
        content.findViewById<View>(R.id.lists_back).setOnClickListener { dialog.dismiss() }
        content.findViewById<View>(R.id.lists_add).setOnClickListener { addList() }
        updateButton.setOnClickListener { update(missingOnly = false) }
        dialog.setOnDismissListener {
            when {
                // A list that isn't in the app was switched on: fetch it first.
                adBlocker.needsDownload() -> update(missingOnly = true)
                changed -> thread(name = "adblock-recompile") { adBlocker.recompile() }
            }
        }
    }

    fun show() {
        refresh()
        dialog.show()
    }

    /** Rebuilds the rows; the update dates come from the files, read off the main thread. */
    private fun refresh() {
        val lists = adBlocker.lists().filter { !it.automatic }
        rows.removeAllViews()
        val subtitles = lists.map { list -> bindRow(list) }
        thread(name = "adblock-list-dates") {
            val dates = lists.map { if (adBlocker.isAvailable(it)) adBlocker.updatedAt(it.id) else null }
            main.post {
                lists.forEachIndexed { i, list -> subtitles[i].text = subtitle(list, dates[i]) }
            }
        }
    }

    /** Adds [list]'s row; returns its subtitle, filled in once the date is known. */
    private fun bindRow(list: AdBlocker.FilterList): TextView {
        val row = LayoutInflater.from(activity).inflate(R.layout.filter_list_row, rows, false)
        val check = row.findViewById<CheckBox>(R.id.list_row_check)
        val subtitle = row.findViewById<TextView>(R.id.list_row_subtitle)
        row.findViewById<TextView>(R.id.list_row_title).text = list.title
        subtitle.text = subtitle(list, null)
        check.isChecked = list.enabled
        row.setOnClickListener {
            check.isChecked = !check.isChecked
            adBlocker.setListEnabled(list.id, check.isChecked)
            changed = true
            edits++
        }
        // Read out as a checkbox, though the row takes the tap.
        row.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = CheckBox::class.java.name
                info.isCheckable = true
                info.isChecked = check.isChecked
            }
        }
        if (!list.bundled && list.id.startsWith(CUSTOM_PREFIX)) {
            row.findViewById<View>(R.id.list_row_remove).apply {
                visibility = View.VISIBLE
                setOnClickListener { confirmRemove(list) }
            }
        }
        rows.addView(row)
        return subtitle
    }

    /** Where the list comes from, then how fresh the copy is. */
    private fun subtitle(list: AdBlocker.FilterList, updated: Long?): String {
        val source = if (list.bundled) activity.getString(R.string.adblock_list_built_in) else Uri.parse(list.url).host ?: list.url
        val state = when {
            updated != null -> activity.getString(
                R.string.adblock_list_updated,
                DateUtils.getRelativeTimeSpanString(updated, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS),
            )
            list.bundled || adBlocker.isAvailable(list) -> null
            list.enabled -> activity.getString(R.string.adblock_list_not_downloaded)
            else -> activity.getString(R.string.adblock_list_downloads_when_on)
        }
        return listOfNotNull(source, state).joinToString(" · ")
    }

    private fun confirmRemove(list: AdBlocker.FilterList) {
        BottomSheet(activity, activity.getString(R.string.adblock_remove_list_title))
            .message(list.url)
            .buttons(R.string.adblock_remove_list) {
                adBlocker.removeList(list.id)
                if (list.enabled) changed = true
                refresh()
                true
            }
            .show()
    }

    private fun addList() {
        val input = BottomSheet.textField(activity).apply {
            hint = activity.getString(R.string.adblock_add_list_hint)
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        // Validate before closing: a bad address keeps the sheet open with an error.
        BottomSheet(activity, activity.getString(R.string.adblock_add_list))
            .add(input)
            .buttons(R.string.adblock_add_list) {
                val url = input.text.toString().trim()
                if (!URLUtil.isNetworkUrl(url)) {
                    input.error = activity.getString(R.string.adblock_add_list_invalid)
                    return@buttons false
                }
                adBlocker.addList(url)
                refresh()
                update(missingOnly = true)
                true
            }
            .show()
        input.requestFocus()
    }

    /** Downloads the lists ([missingOnly]: just the ones not here yet), then shows the new dates. */
    private fun update(missingOnly: Boolean) {
        val app = activity.applicationContext
        Toast.makeText(app, R.string.adblock_updating, Toast.LENGTH_SHORT).show()
        val total = if (missingOnly) adBlocker.lists().count { it.enabled && !adBlocker.isAvailable(it) } else adBlocker.lists().count { it.enabled }
        val editsBefore = edits
        updateButton.isEnabled = false
        updateButton.alpha = 0.4f
        thread(name = "adblock-update") {
            val updated = try {
                adBlocker.update(missingOnly)
            } catch (e: Exception) {
                0
            }
            main.post {
                val message = if (updated == 0) app.getString(R.string.adblock_update_failed) else app.getString(R.string.adblock_updated, updated, total)
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
                updateButton.isEnabled = true
                updateButton.alpha = 1f
                // update() recompiled with the switches made before it started.
                if (edits == editsBefore) changed = false
                if (dialog.isShowing) refresh()
            }
        }
    }

    private companion object {
        /** [AdBlocker.addList] ids. */
        const val CUSTOM_PREFIX = "custom-"
    }
}
