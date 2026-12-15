// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import xdm.android.browser.SearchEngines
import xdm.capture.MediaFilter
import xdm.manager.DownloadCategory
import xdm.manager.DownloadCompleteNotification
import xdm.manager.EngineConfig
import xdm.manager.torrent.TorrentClients
import java.io.File
import java.net.Proxy

/**
 * The engine's, media detection's and the app's own settings on Android, kept in `SharedPreferences`. What
 * the Settings screen edits is stored; the rest are the desktop's defaults, with fewer connections on
 * low-RAM phones. The proxy stays off until a network settings section exists.
 */
class AndroidSettings(context: Context) : EngineConfig {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val lowRam = context.getSystemService(ActivityManager::class.java).isLowRamDevice

    /** HLS/DASH segments when [segmentsOnPhone] is set, and for downloads to the phone itself. */
    override val tempFolder: String = File(context.noBackupFilesDir, "temp").absolutePath

    /** Where downloads go unless a category or the user picks another folder: `Download/XDM` by path. */
    val baseFolder: String
        get() = prefs.getString(KEY_BASE_FOLDER, null) ?: defaultBaseFolder

    @Suppress("DEPRECATION")
    private val defaultBaseFolder: String =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "XDM").absolutePath

    fun setBaseFolder(location: String) {
        // The None folder follows the download folder again, as on the desktop.
        prefs.edit().putString(KEY_BASE_FOLDER, location).remove(KEY_NONE_FOLDER).apply()
        categoriesCache = null
    }

    /** Where a download with no category goes: the folder last picked by hand under None, else [baseFolder]. */
    val noneFolder: String
        get() = prefs.getString(KEY_NONE_FOLDER, null) ?: baseFolder

    /**
     * The only remembered category state, as on the desktop: true once the user hand-picks None, false
     * again when they hand-pick a category. While true, the rules preselect nothing for captures.
     */
    var rememberNone: Boolean
        get() = prefs.getBoolean(KEY_REMEMBER_NONE, false)
        set(value) {
            if (value != rememberNone) prefs.edit().putBoolean(KEY_REMEMBER_NONE, value).apply()
        }

    /** The last [HISTORY_SIZE] folders picked by hand in the download sheets, most recent first. */
    val folderHistory: List<String>
        get() = prefs.getString(KEY_FOLDER_HISTORY, null)?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()

    /**
     * The user picked [location] for a download: with [addToHistory] it moves to the top of [folderHistory],
     * and it becomes the [noneFolder] when [noCategory] (a folder picked under a category is for that
     * download only).
     */
    fun folderPicked(location: String, noCategory: Boolean, addToHistory: Boolean) {
        val edit = prefs.edit()
        if (addToHistory) {
            val history = (listOf(location) + folderHistory.filter { it != location }).take(HISTORY_SIZE)
            edit.putString(KEY_FOLDER_HISTORY, history.joinToString("\n"))
        }
        if (noCategory) edit.putString(KEY_NONE_FOLDER, location)
        edit.apply()
    }

    /**
     * "Temporary files for streaming videos": false (default) keeps a download's segments on the volume it
     * is saved to (that volume's app folder), true always on phone storage.
     */
    var segmentsOnPhone: Boolean
        get() = prefs.getBoolean(KEY_SEGMENTS_ON_PHONE, false)
        set(value) = prefs.edit().putBoolean(KEY_SEGMENTS_ON_PHONE, value).apply()

    /** "Sort into folders by type": each category saves into its own sub-folder of [baseFolder]. */
    var sortByType: Boolean
        get() = prefs.getBoolean(KEY_SORT_BY_TYPE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SORT_BY_TYPE, value).apply()
            categoriesCache = null
        }

    override var maxParallelDownloads: Int
        get() = prefs.getInt(KEY_MAX_PARALLEL, if (lowRam) 2 else 3)
        set(value) = prefs.edit().putInt(KEY_MAX_PARALLEL, value).apply()

    override var maxSegments: Int
        get() = prefs.getInt(KEY_MAX_SEGMENTS, if (lowRam) 4 else 8)
        set(value) = prefs.edit().putInt(KEY_MAX_SEGMENTS, value).apply()

    override val showDownloadProgressWindow = false

    /** "Notify when a download finishes". */
    var notifyComplete: Boolean
        get() = prefs.getBoolean(KEY_NOTIFY_COMPLETE, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFY_COMPLETE, value).apply()

    override val downloadCompleteNotification: DownloadCompleteNotification
        get() = if (notifyComplete) DownloadCompleteNotification.NOTIFICATION else DownloadCompleteNotification.NONE

    /** "Wi-Fi only": downloads pause on a metered network and continue on an unmetered one ([NetworkWatcher]). */
    var wifiOnly: Boolean
        get() = prefs.getBoolean(KEY_WIFI_ONLY, false)
        set(value) = prefs.edit().putBoolean(KEY_WIFI_ONLY, value).apply()

    /** "Offer copied links": a web link on the clipboard is offered when XDM comes to the front. */
    var offerClipboard: Boolean
        get() = prefs.getBoolean(KEY_OFFER_CLIPBOARD, true)
        set(value) = prefs.edit().putBoolean(KEY_OFFER_CLIPBOARD, value).apply()

    /** "Ask before downloading shared links": off starts a shared file link at once, without the sheet. */
    var askForSharedLinks: Boolean
        get() = prefs.getBoolean(KEY_ASK_SHARED, true)
        set(value) = prefs.edit().putBoolean(KEY_ASK_SHARED, value).apply()

    /** The theme: [THEME_SYSTEM], [THEME_LIGHT] or [THEME_DARK]. */
    var theme: Int
        get() = prefs.getInt(KEY_THEME, THEME_SYSTEM)
        set(value) = prefs.edit().putInt(KEY_THEME, value).apply()

    /** The address bar's search engine, as a [SearchEngines] id. */
    var searchEngine: String
        get() = searchEngine(prefs).id
        set(value) = prefs.edit().putString(KEY_SEARCH_ENGINE, value).apply()

    /** What a new tab shows: [NEW_TAB_SEARCH] (the search engine's page) or [NEW_TAB_START] (XDM's start page). */
    var newTabPage: Int
        get() = prefs.getInt(KEY_NEW_TAB_PAGE, NEW_TAB_SEARCH)
        set(value) = prefs.edit().putInt(KEY_NEW_TAB_PAGE, value).apply()

    /** Whether the one-time "Keep XDM running" prompt was shown. */
    var keepRunningPrompted: Boolean
        get() = prefs.getBoolean(KEY_KEEP_RUNNING_PROMPTED, false)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_RUNNING_PROMPTED, value).apply()

    override val overwriteExistingFiles = false
    override val autoRenameOnConflict = true
    override val keepAwake = true
    override val markDownloadedFiles = true

    @Volatile
    private var categoriesCache: List<DownloadCategory>? = null

    /**
     * The built-in categories, each in its own folder under [baseFolder] (or all in it when sorting by type
     * is off). Replaced as a whole when the base folder changes, as [EngineConfig.categories] requires.
     */
    override val categories: List<DownloadCategory>
        get() = categoriesCache ?: DownloadCategory.defaults(baseFolder).map {
            if (sortByType) it.copy(folder = childLocation(baseFolder, it.name)) else it.copy(folder = baseFolder)
        }.also { categoriesCache = it }

    override val minVideoSize = 1024L
    override val skipDuplicateManifests = false
    override val videoExtensions = MediaFilter.DEFAULT_VIDEO_EXTENSIONS
    override val blockedHosts = MediaFilter.DEFAULT_BLOCKED_HOSTS

    /** Subtitle files a page loads are offered with its videos; no screen turns it off yet. */
    override var detectSubtitles: Boolean
        get() = prefs.getBoolean(KEY_DETECT_SUBTITLES, true)
        set(value) = prefs.edit().putBoolean(KEY_DETECT_SUBTITLES, value).apply()

    /** "Save as SRT" last chosen for a captured WebVTT/TTML subtitle. */
    var saveSubtitlesAsSrt: Boolean
        get() = prefs.getBoolean(KEY_SAVE_SUBTITLES_AS_SRT, true)
        set(value) = prefs.edit().putBoolean(KEY_SAVE_SUBTITLES_AS_SRT, value).apply()
    /** KB/s; 0 is no limit. */
    override var speedLimit: Int
        get() = prefs.getInt(KEY_SPEED_LIMIT, 0)
        set(value) = prefs.edit().putInt(KEY_SPEED_LIMIT, value).apply()

    /** On whenever a limit is set; the screen offers "Off" as a limit of 0. */
    override var speedLimiterEnabled: Boolean
        get() = speedLimit > 0
        set(_) {}
    // region BitTorrent (Settings → BitTorrent, as the desktop's Torrent panel; no seeding and no kept session on
    // Android: the process may be stopped at any time, and an idle session would only spend battery)

    /** 0: the random port picked at the first start, kept in the session state. */
    override var torrentPort: Int
        get() = prefs.getInt(KEY_TORRENT_PORT, 0)
        set(value) = prefs.edit().putInt(KEY_TORRENT_PORT, value).apply()

    override var torrentPortMapping: Boolean
        get() = prefs.getBoolean(KEY_TORRENT_PORT_MAPPING, true)
        set(value) = prefs.edit().putBoolean(KEY_TORRENT_PORT_MAPPING, value).apply()

    override var torrentDht: Boolean
        get() = prefs.getBoolean(KEY_TORRENT_DHT, true)
        set(value) = prefs.edit().putBoolean(KEY_TORRENT_DHT, value).apply()

    override var torrentLsd: Boolean
        get() = prefs.getBoolean(KEY_TORRENT_LSD, true)
        set(value) = prefs.edit().putBoolean(KEY_TORRENT_LSD, value).apply()

    override var torrentPex: Boolean
        get() = prefs.getBoolean(KEY_TORRENT_PEX, true)
        set(value) = prefs.edit().putBoolean(KEY_TORRENT_PEX, value).apply()

    override var torrentEncryption: Int
        get() = prefs.getInt(KEY_TORRENT_ENCRYPTION, EngineConfig.TORRENT_ENCRYPTION_PREFER)
        set(value) = prefs.edit().putInt(KEY_TORRENT_ENCRYPTION, value).apply()

    /** KB/s for all torrents together; 0 is no limit. */
    override var torrentDownloadLimit: Int
        get() = prefs.getInt(KEY_TORRENT_DOWN_LIMIT, 0)
        set(value) = prefs.edit().putInt(KEY_TORRENT_DOWN_LIMIT, value).apply()

    override var torrentUploadLimit: Int
        get() = prefs.getInt(KEY_TORRENT_UP_LIMIT, 0)
        set(value) = prefs.edit().putInt(KEY_TORRENT_UP_LIMIT, value).apply()

    override var torrentAddTrackers: Boolean
        get() = prefs.getBoolean(KEY_TORRENT_ADD_TRACKERS, false)
        set(value) = prefs.edit().putBoolean(KEY_TORRENT_ADD_TRACKERS, value).apply()

    override var torrentTrackerList: String
        get() = prefs.getString(KEY_TORRENT_TRACKERS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_TORRENT_TRACKERS, value).apply()

    /** The client identity's id ([TorrentClients]); libtorrent's own by default. */
    var torrentClient: String
        get() = prefs.getString(KEY_TORRENT_CLIENT, TorrentClients.DEFAULT) ?: TorrentClients.DEFAULT
        set(value) = prefs.edit().putString(KEY_TORRENT_CLIENT, value).apply()

    /** This app's version, which the "XDM" client identity reports. */
    val appVersion: String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull() ?: "1.0"

    override val torrentPeerIdPrefix: String? get() = TorrentClients.byId(torrentClient, appVersion).peerIdPrefix
    override val torrentUserAgent: String? get() = TorrentClients.byId(torrentClient, appVersion).userAgent

    // endregion

    override var maxRetries = 10
    override var useProxy = false
    override var socksProxy = false
    override var proxyHost = ""
    override var proxyPort = 0
    override var proxyUser = ""
    override var proxyPass = ""
    override fun toProxy(): Proxy? = null

    companion object {
        const val THEME_SYSTEM = 0
        const val THEME_LIGHT = 1
        const val THEME_DARK = 2

        const val NEW_TAB_SEARCH = 0
        const val NEW_TAB_START = 1

        /** Read before the engine exists (the activity's theme): the same preferences file. */
        fun theme(context: Context): Int =
            context.getSharedPreferences("settings", Context.MODE_PRIVATE).getInt(KEY_THEME, THEME_SYSTEM)

        private const val KEY_NOTIFY_COMPLETE = "notify_complete"
        private const val KEY_WIFI_ONLY = "wifi_only"
        private const val KEY_OFFER_CLIPBOARD = "offer_clipboard"
        /** The search engine to use, read straight from the preferences file (also before the engine exists). */
        fun searchEngine(context: Context): SearchEngines.Engine =
            searchEngine(context.getSharedPreferences("settings", Context.MODE_PRIVATE))

        /** The page a new tab (or Home) opens: the search engine's, or null for XDM's start page. */
        fun newTabUrl(context: Context): String? {
            val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            return if (prefs.getInt(KEY_NEW_TAB_PAGE, NEW_TAB_SEARCH) == NEW_TAB_START) null else searchEngine(prefs).homeUrl
        }

        private fun searchEngine(prefs: SharedPreferences) = SearchEngines.byId(prefs.getString(KEY_SEARCH_ENGINE, null))

        private const val KEY_THEME = "theme"
        private const val KEY_SEARCH_ENGINE = "search_engine"
        private const val KEY_NEW_TAB_PAGE = "new_tab_page"
        private const val KEY_ASK_SHARED = "ask_shared_links"
        private const val KEY_KEEP_RUNNING_PROMPTED = "keep_running_prompted"
        private const val KEY_SPEED_LIMIT = "speed_limit"
        private const val KEY_BASE_FOLDER = "base_folder"
        private const val KEY_SEGMENTS_ON_PHONE = "segments_on_phone"
        private const val KEY_SORT_BY_TYPE = "sort_by_type"
        private const val KEY_MAX_PARALLEL = "max_parallel"
        private const val KEY_MAX_SEGMENTS = "max_segments"
        private const val KEY_NONE_FOLDER = "none_folder"
        private const val KEY_FOLDER_HISTORY = "folder_history"
        private const val KEY_REMEMBER_NONE = "remember_none"
        private const val KEY_DETECT_SUBTITLES = "detect_subtitles"
        private const val KEY_SAVE_SUBTITLES_AS_SRT = "save_subtitles_as_srt"
        private const val KEY_TORRENT_PORT = "torrent_port"
        private const val KEY_TORRENT_PORT_MAPPING = "torrent_port_mapping"
        private const val KEY_TORRENT_DHT = "torrent_dht"
        private const val KEY_TORRENT_LSD = "torrent_lsd"
        private const val KEY_TORRENT_PEX = "torrent_pex"
        private const val KEY_TORRENT_ENCRYPTION = "torrent_encryption"
        private const val KEY_TORRENT_DOWN_LIMIT = "torrent_down_limit"
        private const val KEY_TORRENT_UP_LIMIT = "torrent_up_limit"
        private const val KEY_TORRENT_ADD_TRACKERS = "torrent_add_trackers"
        private const val KEY_TORRENT_TRACKERS = "torrent_trackers"
        private const val KEY_TORRENT_CLIENT = "torrent_client"
        private const val HISTORY_SIZE = 10
    }
}

/** The location of sub-folder [name] in [location]: a path joined, or a SAF location's relative path extended. */
fun childLocation(location: String, name: String): String = when {
    !location.startsWith("content:") -> File(location, name).absolutePath
    location.endsWith("#") -> location + name
    location.contains('#') -> "$location/$name"
    else -> "$location#$name"
}
