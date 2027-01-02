// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.content.Context
import xdm.android.storage.AndroidStorage
import xdm.core.downloaders.DownloadType
import xdm.core.downloaders.HttpDownloadTaskInfo
import xdm.core.downloaders.SubtitleTrack
import xdm.core.downloaders.TaskInfoDB
import xdm.core.network.http.CredentialPrompt
import xdm.core.network.http.HeaderMap
import xdm.core.network.http.HttpAuth
import xdm.core.util.CoreUtils
import xdm.core.util.getFileName
import xdm.manager.CategoryRules
import xdm.manager.DownloadManager
import xdm.manager.EngineContext
import xdm.manager.RecordStatus
import java.io.File

/**
 * The download engine for the whole process: settings, list, storage and the shared [DownloadManager],
 * created once in `Application.onCreate` like the desktop's `AppContext`. Every method may be called
 * from any thread.
 */
class Downloads private constructor(context: Context) {
    private val app: Context = context.applicationContext
    val settings = AndroidSettings(context)
    val storage = AndroidStorage(context)
    val store = SqliteDownloadStore(context)

    /** Config, list files, `.info`, `.state` and keys: the same tagged formats as the desktop. */
    val dataDir: String = File(context.filesDir, "xdm").apply { mkdirs() }.absolutePath
    val taskInfoDB = TaskInfoDB(dataDir)

    /** No credential prompt yet: a server login is answered with nothing. */
    val httpAuth = HttpAuth(CredentialPrompt { _, _ -> null })

    val host = AndroidEngineHost(context.applicationContext, settings, taskInfoDB, storage, httpAuth)
    val manager: DownloadManager

    private val prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)

    init {
        File(settings.tempFolder).mkdirs()
        EngineContext.host = host
        manager = DownloadManager(store = store, taskInfoDB = taskInfoDB, configDir = dataDir)
    }

    /**
     * Where a capture added without a sheet goes (a shared link started at once, a captured video started
     * directly), as on the desktop: the rule match unless None is remembered, in its category's folder,
     * else the None folder. Returns `categoryId to folder`.
     */
    fun destination(fileName: String?, url: String?, pageUrl: String?): Pair<String?, String> {
        val category = if (settings.rememberNone) null else CategoryRules.match(fileName, url, pageUrl, settings.categories)
        return category?.id to (category?.folder?.takeIf { it.isNotBlank() } ?: settings.noneFolder)
    }

    private val folderPrep = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "prepare-folders").apply { isDaemon = true } }

    /**
     * Creates the download folder, the None folder and every category's folder wherever XDM may write now,
     * so they exist before any download and can be found in the system picker. Run after access is given
     * (the storage permission, a folder grant), at start and when the folders change; off the main thread.
     * A folder XDM can't write yet is skipped: the download that needs it asks. On Android 10 and older the
     * new folders go to the media scanner too, so the picker's Downloads section lists them.
     */
    fun prepareFolders() {
        // One at a time: a folder grant's create makes "Video (1)" when another run has just made "Video".
        folderPrep.execute {
            val folders = (listOf(settings.baseFolder, settings.noneFolder) + settings.categories.map { it.folder })
                .filter { it.isNotBlank() }
                .distinct()
            val made = ArrayList<String>()
            for (location in folders) {
                if (storage.needsPermission(location) || storage.needsGrant(location)) continue
                val existed = !location.startsWith("content:") && File(location).isDirectory
                val ok = runCatching { storage.folder(location).create() }.getOrDefault(false)
                if (ok && !existed && !location.startsWith("content:")) made += location
            }
            if (made.isNotEmpty() && android.os.Build.VERSION.SDK_INT <= 29) {
                android.media.MediaScannerConnection.scanFile(app, made.toTypedArray(), null, null)
            }
        }
    }

    /**
     * Adds an HTTP download and starts it (or queues it behind the running ones); with [runNow] false it
     * waits paused. Returns its id.
     */
    fun addHttp(
        url: String, fileName: String?, folder: String? = null, categoryId: String? = null,
        headers: HeaderMap? = null, cookie: String? = null, origin: String? = null,
        contentDisposition: String? = null, mimeType: String? = null, size: Long? = null,
        segments: Int = settings.maxSegments, runNow: Boolean = true,
    ): Long {
        val name = fileName?.takeIf { it.isNotBlank() }
            ?: getFileName(url, contentDisposition, mimeType)
        val (category, target) = if (folder != null) categoryId to folder else destination(name, url, origin)
        val task = HttpDownloadTaskInfo(
            id = CoreUtils.uniqueId(), url = url, fileName = name, respectFileName = fileName != null,
            cookie = cookie, headers = headers, origin = origin, categoryId = category, targetFolder = target,
            maxPiece = segments, authInfo = null, knownFileSize = size?.takeIf { it > 0 },
        )
        return manager.startHttpDownload(task, runNow)
    }

    /** Adds [task] as the New download sheet filled it in, as the desktop's New download window does. */
    fun addHttp(task: HttpDownloadTaskInfo, runNow: Boolean): Long = manager.startHttpDownload(task, runNow)

    /**
     * Downloads captured video [videoId] into [folder] under [categoryId]; null when the capture is gone
     * (the tracker forgets old ones).
     */
    fun addVideo(
        videoId: Long, fileName: String, categoryId: String?, folder: String, segments: Int,
        subtitle: SubtitleTrack?, convertToSrt: Boolean = false,
    ): Long? = manager.addVideoDownload(videoId, fileName, categoryId, folder, segments, subtitle, convertToSrt)

    /** The folder [id] downloads into, from its task info. */
    fun targetFolderOf(id: Long): String? {
        val rec = store.getById(id) ?: return null
        return when (rec.downloadType) {
            DownloadType.Http -> taskInfoDB.getHttpTask(id)?.targetFolder
            DownloadType.Hls -> taskInfoDB.getHlsTask(id)?.targetFolder
            DownloadType.Dash -> taskInfoDB.getDashTask(id)?.targetFolder
            DownloadType.Batch -> taskInfoDB.getBatchTask(id)?.folder
            DownloadType.Torrent -> taskInfoDB.getTorrentTask(id)?.folder
        }
    }

    /**
     * Android stopped the foreground service after its time limit (15+): pauses everything that runs or
     * waits, and remembers it, so [resumeTimedOut] restarts exactly that and not what the user paused.
     */
    fun pauseForTimeout() {
        val ids = store.filter { it.status.isActive }.map { it.id }
        prefs.edit().putString(KEY_TIMED_OUT, ids.joinToString(",")).apply()
        ids.forEach { manager.stopDownload(it) }
    }

    /** Resumes what [pauseForTimeout] paused; true if there was anything. */
    fun resumeTimedOut(): Boolean {
        val ids = prefs.getString(KEY_TIMED_OUT, null)?.split(',')?.mapNotNull { it.toLongOrNull() }.orEmpty()
        prefs.edit().remove(KEY_TIMED_OUT).apply()
        ids.forEach { manager.resumeDownload(it) }
        return ids.isNotEmpty()
    }

    companion object {
        private const val KEY_TIMED_OUT = "timed_out"

        @Volatile
        private var created: Downloads? = null

        val instance: Downloads get() = created ?: error("Downloads.init was not called")

        fun init(context: Context): Downloads = synchronized(this) {
            created ?: Downloads(context.applicationContext).also { created = it }
        }
    }
}

/** Running, assembling, moving or queued: what keeps the foreground service up. */
val RecordStatus.isActive: Boolean
    get() = this == RecordStatus.DOWNLOADING || this == RecordStatus.ASSEMBLING || this == RecordStatus.READY ||
            this == RecordStatus.MOVING
