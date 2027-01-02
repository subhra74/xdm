// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import xdm.core.downloaders.DownloadType
import xdm.manager.DbRecord
import xdm.manager.DownloadStore
import xdm.manager.RecordStatus

/**
 * The download list on Android: live records in memory (the manager changes progress in place), each
 * persisted change one row write in SQLite (WAL). Records are kept oldest first, the order the desktop
 * list uses; the screens sort for display.
 *
 * Every method locks the store instance, the same monitor the manager takes around its
 * read-modify-write sequences.
 *
 * A failed write (disk full, I/O error) is logged and dropped: the in-memory list stays right and the
 * app keeps running, as the desktop list does when a save fails. The row catches up on the next write.
 */
class SqliteDownloadStore(context: Context) : DownloadStore {
    private val helper = object : SQLiteOpenHelper(context, "downloads.db", null, VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE downloads (id INTEGER PRIMARY KEY, file_name TEXT NOT NULL, size INTEGER NOT NULL, " +
                        "downloaded INTEGER NOT NULL, progress INTEGER NOT NULL, date INTEGER NOT NULL, " +
                        "status TEXT NOT NULL, type TEXT NOT NULL, category TEXT, failed_files INTEGER NOT NULL)"
            )
            db.execSQL("CREATE INDEX downloads_status ON downloads(status)")
        }

        /** The app has not been released: an older list (development builds only) is dropped, not migrated. */
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS downloads")
            onCreate(db)
        }

        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = onUpgrade(db, oldVersion, newVersion)
    }

    private val records = ArrayList<DbRecord>()
    private val byId = HashMap<Long, DbRecord>()

    init {
        load()
    }

    private fun load() {
        helper.readableDatabase.query(
            "downloads",
            arrayOf("id", "file_name", "size", "downloaded", "progress", "date", "status", "type", "category", "failed_files"),
            null, null, null, null, "date, id",
        ).use { c ->
            while (c.moveToNext()) {
                val type = runCatching { DownloadType.valueOf(c.getString(7)) }.getOrNull() ?: continue
                val saved = runCatching { RecordStatus.valueOf(c.getString(6)) }.getOrDefault(RecordStatus.PAUSED)
                val rec = DbRecord(
                    id = c.getLong(0), fileName = c.getString(1), size = c.getLong(2), downloaded = c.getLong(3),
                    progress = c.getInt(4), date = c.getLong(5), eta = 0, speed = 0f, selected = false,
                    // Nothing runs after a restart: what was in flight comes back paused, as on the desktop.
                    status = if (saved == RecordStatus.FINISHED || saved == RecordStatus.ERROR) saved else RecordStatus.PAUSED,
                    downloadType = type, failedFiles = c.getInt(9), categoryId = c.getString(8),
                )
                records.add(rec)
                byId[rec.id] = rec
            }
        }
    }

    private fun values(rec: DbRecord) = ContentValues().apply {
        put("id", rec.id)
        put("file_name", rec.fileName)
        put("size", rec.size)
        put("downloaded", rec.downloaded)
        put("progress", rec.progress)
        put("date", rec.date)
        put("status", rec.status.name)
        put("type", rec.downloadType.name)
        put("category", rec.categoryId)
        put("failed_files", rec.failedFiles)
    }

    @Synchronized
    override fun getById(id: Long): DbRecord? = byId[id]

    @Synchronized
    override fun filter(predicate: (DbRecord) -> Boolean): List<DbRecord> = records.filter(predicate)

    @Synchronized
    fun all(): List<DbRecord> = ArrayList(records)

    @Synchronized
    override fun add(rec: DbRecord) {
        byId[rec.id]?.let { records.remove(it) }
        records.add(rec)
        byId[rec.id] = rec
        write("add ${rec.id}") {
            it.insertWithOnConflict("downloads", null, values(rec), SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    @Synchronized
    override fun update(rec: DbRecord) {
        if (byId[rec.id] == null) return
        write("update ${rec.id}") { it.update("downloads", values(rec), "id = ?", arrayOf(rec.id.toString())) }
    }

    @Synchronized
    override fun remove(id: Long): Int? {
        val rec = byId.remove(id) ?: return null
        val position = records.indexOf(rec)
        records.removeAt(position)
        write("remove $id") { it.delete("downloads", "id = ?", arrayOf(id.toString())) }
        return position
    }

    @Synchronized
    override fun removeWhere(predicate: (DbRecord) -> Boolean): List<DbRecord> {
        val removed = records.filter(predicate)
        if (removed.isEmpty()) return removed
        removed.forEach {
            records.remove(it)
            byId.remove(it.id)
        }
        write("remove ${removed.size}") { db ->
            db.beginTransaction()
            try {
                removed.forEach { db.delete("downloads", "id = ?", arrayOf(it.id.toString())) }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return removed
    }

    /** Runs one database write; a failure is logged, not thrown (see the class comment). */
    private inline fun write(what: String, block: (SQLiteDatabase) -> Unit) {
        try {
            block(helper.writableDatabase)
        } catch (e: SQLiteException) {
            Log.e("XDM.store", "Couldn't save the download list ($what)", e)
        }
    }

    private companion object {
        /** 3: the per-download ignore_cert_errors column is gone (certificate exceptions replaced it). */
        const val VERSION = 3
    }
}
