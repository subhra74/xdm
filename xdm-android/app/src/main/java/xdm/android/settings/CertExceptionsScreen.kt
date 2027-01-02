// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.settings

import android.app.Activity
import android.app.Dialog
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import xdm.android.AppServices
import xdm.android.BottomSheet
import xdm.android.R
import xdm.core.network.http.CertExceptions

/**
 * The certificates the user chose to trust although the phone doesn't ([CertExceptions]), full screen
 * over Settings: each host with its certificate's fingerprint and when it was accepted, and Remove.
 * Removing one makes the browser and downloads ask again.
 */
class CertExceptionsScreen(private val activity: Activity, private val onChanged: () -> Unit) {
    private val dialog = Dialog(activity, R.style.Theme_Xdm)
    private val content = LayoutInflater.from(activity).inflate(R.layout.settings_screen, null)
    private val rows: LinearLayout = content.findViewById(R.id.settings_rows)

    init {
        dialog.setContentView(content)
        content.findViewById<TextView>(R.id.settings_title).setText(R.string.cert_exceptions)
        content.findViewById<View>(R.id.settings_back).setOnClickListener { dialog.dismiss() }
    }

    fun show() {
        refresh()
        dialog.show()
    }

    private fun refresh() {
        rows.removeAllViews()
        val entries = CertExceptions.list()
        if (entries.isEmpty()) {
            rows.addView(TextView(activity).apply {
                setText(R.string.cert_exceptions_empty)
                setTextColor(activity.getColor(R.color.text_secondary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                val dp = resources.displayMetrics.density
                setPadding((16 * dp).toInt(), (20 * dp).toInt(), (16 * dp).toInt(), 0)
            })
            return
        }
        entries.forEach { bindRow(it) }
    }

    private fun bindRow(entry: CertExceptions.Entry) {
        val row = LayoutInflater.from(activity).inflate(R.layout.setting_row, rows, false)
        row.findViewById<View>(R.id.setting_check).visibility = View.GONE
        row.findViewById<TextView>(R.id.setting_title).text = entry.host
        row.findViewById<TextView>(R.id.setting_subtitle).apply {
            text = activity.getString(R.string.cert_exception_detail, shortFingerprint(entry.fingerprint), date(entry.acceptedAt))
            isSingleLine = false
            maxLines = 2
        }
        row.findViewById<View>(R.id.setting_remove).apply {
            visibility = View.VISIBLE
            contentDescription = activity.getString(R.string.cert_exception_remove)
            setOnClickListener { confirmRemove(entry) }
        }
        row.setOnClickListener { confirmRemove(entry) }
        rows.addView(row)
    }

    private fun confirmRemove(entry: CertExceptions.Entry) {
        BottomSheet(activity, activity.getString(R.string.cert_exception_remove_title))
            .message(activity.getString(R.string.cert_exception_remove_body, entry.host) + "\n\nSHA-256 " + colons(entry.fingerprint))
            .buttons(R.string.cert_exception_remove) {
                CertExceptions.remove(entry.host, entry.fingerprint)
                // The browser remembers "proceed anyway" for the process; make it ask again.
                if (AppServices.tabsCreated) AppServices.tabs.clearSslPreferences()
                refresh()
                onChanged()
                true
            }
            .show()
    }

    private fun date(millis: Long): CharSequence =
        DateUtils.formatDateTime(activity, millis, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_MONTH)

    private companion object {
        /** The first and last four bytes, enough to tell certificates apart at a glance. */
        fun shortFingerprint(fp: String): String =
            if (fp.length <= 16) colons(fp) else colons(fp.take(8)) + "…" + colons(fp.takeLast(8))

        fun colons(hex: String): String = hex.uppercase().chunked(2).joinToString(":")
    }
}
