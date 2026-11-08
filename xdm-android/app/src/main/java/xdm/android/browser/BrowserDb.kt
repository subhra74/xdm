// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.concurrent.ConcurrentHashMap

/** The browser's own data: per-site settings, bookmarks, history and the open tabs. Framework SQLite, WAL mode. */
class BrowserDb(context: Context) : SQLiteOpenHelper(context, "browser.db", null, 2) {
    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE site_settings (host TEXT PRIMARY KEY, adblock INTEGER NOT NULL DEFAULT 1, " +
                "popups INTEGER NOT NULL DEFAULT 0, javascript INTEGER NOT NULL DEFAULT 1, desktop INTEGER NOT NULL DEFAULT 0)",
        )
        db.execSQL("CREATE TABLE bookmarks (id INTEGER PRIMARY KEY, url TEXT NOT NULL, title TEXT NOT NULL, created INTEGER NOT NULL)")
        db.execSQL("CREATE UNIQUE INDEX bookmarks_url ON bookmarks(url)")
        db.execSQL(
            "CREATE TABLE history (id INTEGER PRIMARY KEY, url TEXT NOT NULL UNIQUE, title TEXT NOT NULL, " +
                "visited INTEGER NOT NULL, visits INTEGER NOT NULL DEFAULT 1)",
        )
        db.execSQL("CREATE INDEX history_visited ON history(visited)")
        createTabs(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createTabs(db)
    }

    /** Version 2: the open tabs, in order, so they come back after the process dies (see [TabStore]). */
    private fun createTabs(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE tabs (id INTEGER PRIMARY KEY, position INTEGER NOT NULL, url TEXT NOT NULL, title TEXT NOT NULL, " +
                "home INTEGER NOT NULL, desktop INTEGER NOT NULL, current INTEGER NOT NULL, state BLOB)",
        )
    }
}

/**
 * Per-site choices, kept in memory for the WebView IO threads (ad blocking asks on every request)
 * and written through to [BrowserDb]. Keys are hosts without "www.".
 */
class SiteSettings(private val db: BrowserDb) {
    class Site(val adblock: Boolean = true, val popups: Int = POPUPS_ASK, val javascript: Boolean = true, val desktop: Boolean = false)

    private val sites = ConcurrentHashMap<String, Site>()

    init {
        db.readableDatabase.rawQuery("SELECT host, adblock, popups, javascript, desktop FROM site_settings", null).use { c ->
            while (c.moveToNext()) {
                sites[c.getString(0)] = Site(c.getInt(1) != 0, c.getInt(2), c.getInt(3) != 0, c.getInt(4) != 0)
            }
        }
    }

    fun get(host: String): Site = sites[key(host)] ?: DEFAULT

    fun adBlockEnabled(host: String) = get(host).adblock

    fun setAdBlock(host: String, enabled: Boolean) = update(host) { Site(enabled, it.popups, it.javascript, it.desktop) }

    fun setPopups(host: String, popups: Int) = update(host) { Site(it.adblock, popups, it.javascript, it.desktop) }

    fun setJavascript(host: String, enabled: Boolean) = update(host) { Site(it.adblock, it.popups, enabled, it.desktop) }

    fun setDesktop(host: String, desktop: Boolean) = update(host) { Site(it.adblock, it.popups, it.javascript, desktop) }

    private fun update(host: String, change: (Site) -> Site) {
        val key = key(host)
        if (key.isEmpty()) return
        val site = change(get(key))
        sites[key] = site
        val values = ContentValues().apply {
            put("host", key)
            put("adblock", if (site.adblock) 1 else 0)
            put("popups", site.popups)
            put("javascript", if (site.javascript) 1 else 0)
            put("desktop", if (site.desktop) 1 else 0)
        }
        db.writableDatabase.insertWithOnConflict("site_settings", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    companion object {
        const val POPUPS_ASK = 0
        const val POPUPS_ALLOW = 1
        const val POPUPS_BLOCK = 2
        private val DEFAULT = Site()

        fun key(host: String) = host.lowercase().removePrefix("www.")
    }
}

/** A bookmark or history entry. */
class Page(val url: String, val title: String, val time: Long)

/**
 * Bookmarks and history. Every query runs on one background thread and answers on the main
 * thread, so the UI never touches the disk.
 */
class BrowserLibrary(private val db: BrowserDb) {
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "browser-db") }
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /** URLs of all bookmarks, kept in memory so the menu's star needs no query. */
    private val bookmarked: MutableSet<String> = java.util.Collections.newSetFromMap(ConcurrentHashMap())

    init {
        worker.execute {
            db.readableDatabase.rawQuery("SELECT url FROM bookmarks", null).use { c -> while (c.moveToNext()) bookmarked += c.getString(0) }
        }
    }

    fun isBookmarked(url: String) = url in bookmarked

    fun addBookmark(url: String, title: String, done: () -> Unit = {}) {
        bookmarked += url
        write(done) {
            val values = ContentValues().apply {
                put("url", url)
                put("title", title.ifBlank { url })
                put("created", System.currentTimeMillis())
            }
            it.insertWithOnConflict("bookmarks", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun removeBookmark(url: String, done: () -> Unit = {}) {
        bookmarked -= url
        write(done) { it.delete("bookmarks", "url = ?", arrayOf(url)) }
    }

    fun bookmarks(limit: Int, result: (List<Page>) -> Unit) =
        query(result) { pages(it, "SELECT url, title, created FROM bookmarks ORDER BY created DESC LIMIT $limit") }

    /** Records a visit to a page; called when it finishes loading (never for private tabs). */
    fun recordVisit(url: String, title: String) = write({}) {
        val now = System.currentTimeMillis()
        val updated = it.compileStatement("UPDATE history SET visits = visits + 1, visited = ?, title = CASE WHEN ? = '' THEN title ELSE ? END WHERE url = ?").run {
            bindLong(1, now)
            bindString(2, title)
            bindString(3, title)
            bindString(4, url)
            executeUpdateDelete()
        }
        if (updated == 0) {
            it.insert("history", null, ContentValues().apply {
                put("url", url)
                put("title", title)
                put("visited", now)
            })
        }
        // Keep the table bounded; the oldest visits go first.
        it.execSQL("DELETE FROM history WHERE id IN (SELECT id FROM history ORDER BY visited DESC LIMIT -1 OFFSET $MAX_HISTORY)")
    }

    fun history(filter: String, limit: Int, result: (List<Page>) -> Unit) = query(result) {
        if (filter.isBlank()) {
            pages(it, "SELECT url, title, visited FROM history ORDER BY visited DESC LIMIT $limit")
        } else {
            val like = "%" + escape(filter) + "%"
            pages(it, "SELECT url, title, visited FROM history WHERE url LIKE ? ESCAPE '\\' OR title LIKE ? ESCAPE '\\' ORDER BY visited DESC LIMIT $limit", like, like)
        }
    }

    fun searchBookmarks(filter: String, limit: Int, result: (List<Page>) -> Unit) = query(result) {
        val like = "%" + escape(filter) + "%"
        pages(it, "SELECT url, title, created FROM bookmarks WHERE url LIKE ? ESCAPE '\\' OR title LIKE ? ESCAPE '\\' ORDER BY created DESC LIMIT $limit", like, like)
    }

    /** Address bar suggestions: bookmarks first, then the most visited matching history. */
    fun suggest(text: String, limit: Int, result: (List<Page>) -> Unit) = query(result) { database ->
        val like = "%" + escape(text) + "%"
        val out = LinkedHashMap<String, Page>()
        pages(database, "SELECT url, title, created FROM bookmarks WHERE url LIKE ? ESCAPE '\\' OR title LIKE ? ESCAPE '\\' LIMIT $limit", like, like).forEach { out[it.url] = it }
        pages(database, "SELECT url, title, visited FROM history WHERE url LIKE ? ESCAPE '\\' OR title LIKE ? ESCAPE '\\' ORDER BY visits DESC, visited DESC LIMIT $limit", like, like)
            .forEach { if (it.url !in out) out[it.url] = it }
        out.values.take(limit)
    }

    fun removeHistory(url: String, done: () -> Unit = {}) = write(done) { it.delete("history", "url = ?", arrayOf(url)) }

    /** Deletes history visited after [since] (0 for all of it). */
    fun clearHistory(since: Long, done: () -> Unit = {}) = write(done) { it.delete("history", "visited >= ?", arrayOf(since.toString())) }

    private fun pages(database: SQLiteDatabase, sql: String, vararg args: String): List<Page> =
        database.rawQuery(sql, args).use { c ->
            val out = ArrayList<Page>(c.count)
            while (c.moveToNext()) out += Page(c.getString(0), c.getString(1), c.getLong(2))
            out
        }

    private fun escape(text: String) = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    private fun <T> query(result: (T) -> Unit, block: (SQLiteDatabase) -> T) {
        worker.execute {
            val value = block(db.readableDatabase)
            main.post { result(value) }
        }
    }

    private fun write(done: () -> Unit, block: (SQLiteDatabase) -> Unit) {
        worker.execute {
            block(db.writableDatabase)
            main.post(done)
        }
    }

    private companion object {
        const val MAX_HISTORY = 5000
    }
}
