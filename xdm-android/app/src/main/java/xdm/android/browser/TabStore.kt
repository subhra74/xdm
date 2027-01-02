// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.content.ContentValues
import android.os.Bundle
import android.os.Parcel
import android.util.Log
import java.util.concurrent.Executors

/**
 * The open tabs in [BrowserDb], so they come back after the process dies. Private tabs are never
 * written. Each row keeps the tab's [android.webkit.WebView.saveState] bundle (its back/forward
 * history), marshalled from a [Parcel]; that format may change with a WebView update, so a bundle
 * that no longer restores just leaves the tab to load its URL.
 */
internal class TabStore(private val db: BrowserDb) {
    class Row(
        val id: Long,
        val url: String,
        val title: String,
        val showingHome: Boolean,
        val desktop: Boolean,
        val current: Boolean,
        val state: Bundle?,
    )

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "browser-tabs") }

    /** Reads the saved tabs, in order. Runs on the calling thread (once, when the tabs are first needed). */
    fun load(): List<Row> = try {
        db.readableDatabase.rawQuery("SELECT id, url, title, home, desktop, current, state FROM tabs ORDER BY position", null).use { c ->
            val out = ArrayList<Row>(c.count)
            while (c.moveToNext()) {
                val state = if (c.isNull(6)) null else unmarshall(c.getBlob(6))
                out += Row(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3) != 0, c.getInt(4) != 0, c.getInt(5) != 0, state)
            }
            out
        }
    } catch (e: Exception) {
        Log.w(TabManager.TAG, "Saved tabs unreadable", e)
        emptyList()
    }

    /**
     * Replaces the saved tabs with [rows]. The bundles are marshalled here, on the caller's thread,
     * because a live tab's bundle is made on the main thread and is not shared after that; the write
     * runs on the worker.
     */
    fun save(rows: List<Row>) {
        val values = rows.mapIndexed { position, row ->
            ContentValues().apply {
                put("id", row.id)
                put("position", position)
                put("url", row.url)
                put("title", row.title)
                put("home", if (row.showingHome) 1 else 0)
                put("desktop", if (row.desktop) 1 else 0)
                put("current", if (row.current) 1 else 0)
                val bytes = row.state?.let(::marshall)
                if (bytes != null && bytes.size <= MAX_STATE_BYTES) put("state", bytes) else putNull("state")
            }
        }
        worker.execute {
            try {
                val database = db.writableDatabase
                database.beginTransaction()
                try {
                    database.delete("tabs", null, null)
                    values.forEach { database.insert("tabs", null, it) }
                    database.setTransactionSuccessful()
                } finally {
                    database.endTransaction()
                }
            } catch (e: Exception) {
                Log.w(TabManager.TAG, "Saving tabs failed", e)
            }
        }
    }

    private fun marshall(bundle: Bundle): ByteArray? {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeBundle(bundle)
            parcel.marshall()
        } catch (e: Exception) {
            null
        } finally {
            parcel.recycle()
        }
    }

    private fun unmarshall(bytes: ByteArray): Bundle? {
        val parcel = Parcel.obtain()
        return try {
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            parcel.readBundle(TabStore::class.java.classLoader)
        } catch (e: Exception) {
            null
        } finally {
            parcel.recycle()
        }
    }

    private companion object {
        /** A longer history than this is dropped; the tab then reopens at its URL with no Back. */
        const val MAX_STATE_BYTES = 256 * 1024
    }
}
