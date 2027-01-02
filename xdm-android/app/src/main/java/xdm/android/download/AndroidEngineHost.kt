// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import xdm.android.storage.AndroidStorage
import xdm.android.storage.SafFolder
import xdm.android.storage.StorageVolumes
import xdm.android.torrent.TorrentFs
import xdm.core.downloaders.DownloadError
import xdm.core.downloaders.DownloadType
import xdm.core.downloaders.TaskInfoDB
import xdm.core.downloaders.web.SegmentProgress
import xdm.core.downloaders.web.SlotProgress
import xdm.core.network.http.HttpAuth
import xdm.core.util.MovePhase
import xdm.manager.BatchFileCounts
import xdm.manager.DownloadSource
import xdm.manager.EngineHost
import xdm.manager.PlatformHooks
import xdm.manager.UiSink
import xdm.manager.torrent.NativeTorrent
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** The download lifecycle's view of the Android app (private-docs/docs/android-app.md §5). */
class AndroidEngineHost(
    private val context: Context,
    override val config: AndroidSettings,
    override val taskInfoDB: TaskInfoDB,
    override val storage: AndroidStorage,
    httpAuth: HttpAuth,
) : EngineHost {
    override val ui = AndroidUiSink(context, storage)
    override val hooks: PlatformHooks = AndroidPlatformHooks(context, storage, httpAuth)

    /**
     * Segments stay on the volume the download is saved to (in this app's folder there, writable by path on
     * every version), unless the user chose phone storage for them. Downloads to the phone use the app's
     * private storage either way.
     */
    override fun streamingTempFolder(targetFolder: String): String {
        if (config.segmentsOnPhone) return config.tempFolder
        val volumes = storage.volumes()
        val volume = if (targetFolder.startsWith("content:")) {
            runCatching { storage.folder(targetFolder) as SafFolder }.getOrNull()
                ?.takeIf { it.tree.isExternalStorage }
                ?.let { StorageVolumes.forDocRoot(volumes, it.tree.docId.substringBefore(':')) }
        } else {
            StorageVolumes.forPath(volumes, targetFolder)
        }
        if (volume == null || volume.primary) return config.tempFolder
        val dir = File(volume.appDir ?: return config.tempFolder, "temp")
        return if (dir.isDirectory || dir.mkdirs()) dir.path else config.tempFolder
    }
}

/**
 * Engine events for the screens and notifications. Called on download threads; listeners hear about
 * them on the main thread, with updates for the same download coalesced to one per frame.
 */
class AndroidUiSink(private val context: Context, private val storage: AndroidStorage) : UiSink {
    interface Listener {
        /** Records were added or removed: read the list again. */
        fun onListChanged() {}

        /** [id]'s record changed (status, progress, name). */
        fun onUpdated(id: Long) {}

        fun onSpaceWarning(folder: String, needed: Long, free: Long) {}
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = ArrayList<Listener>()
    private val dirty: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val flushPosted = AtomicBoolean()
    private val segments = ConcurrentHashMap<Long, LongArray>()
    private val errors = ConcurrentHashMap<Long, DownloadError>()

    /**
     * [id]'s latest segments as start, length, downloaded triples; null before its first progress event in
     * this run (the bar then shows the overall percentage).
     */
    fun segments(id: Long): LongArray? = segments[id]

    /** Why [id] last failed in this run; null when it hasn't. */
    fun error(id: Long): DownloadError? = errors[id]

    /** Main thread. */
    fun addListener(l: Listener) = listeners.add(l)

    /** Main thread. */
    fun removeListener(l: Listener) = listeners.remove(l)

    private fun each(action: (Listener) -> Unit) {
        main.post { listeners.toList().forEach(action) }
    }

    override fun downloadAdded(id: Long) = each { it.onListChanged() }

    override fun downloadUpdated(id: Long) {
        dirty.add(id)
        if (flushPosted.compareAndSet(false, true)) {
            main.post {
                flushPosted.set(false)
                val ids = dirty.toList()
                dirty.removeAll(ids.toSet())
                listeners.toList().forEach { l -> ids.forEach { l.onUpdated(it) } }
            }
        }
    }

    override fun downloadRemoved(id: Long, position: Int) {
        segments.remove(id)
        errors.remove(id)
        each { it.onListChanged() }
    }
    override fun downloadsRemoved() = each { it.onListChanged() }
    override fun showProgress(id: Long, fileName: String) {}
    override fun hideProgress(id: Long) {}

    override fun progress(
        id: Long, fileName: String?, downloaded: Long, size: Long, speed: Float, eta: Long, progress: Int,
        segments: Collection<SegmentProgress>, slots: List<SlotProgress>, files: BatchFileCounts?,
    ) {
        // The engine keeps changing these objects, so a copy is taken now. Assembling reports none: the last stays.
        if (segments.isNotEmpty()) {
            val list = try {
                segments.toList()
            } catch (e: ConcurrentModificationException) {
                null
            }
            if (list != null) {
                val flat = LongArray(list.size * 3)
                list.forEachIndexed { i, s ->
                    flat[i * 3] = s.start
                    flat[i * 3 + 1] = s.length
                    flat[i * 3 + 2] = s.downloaded
                }
                this.segments[id] = flat
            }
        }
        downloadUpdated(id)
    }

    override fun moveProgress(id: Long, phase: MovePhase, progress: Int) = downloadUpdated(id)

    override fun downloadFailed(id: Long, error: DownloadError) {
        errors[id] = error
        val downloads = Downloads.instance
        val rec = downloads.store.getById(id) ?: return
        val folder = downloads.targetFolderOf(id)
        Notifications.failed(
            context, id, rec.fileName, error, folder != null && storage.needsGrant(folder), folder != null && storage.needsPermission(folder),
        )
    }

    override fun spaceWarning(folder: String, needed: Long, free: Long, isTempFolder: Boolean) =
        each { it.onSpaceWarning(folder, needed, free) }

    override fun downloadCompleteDialog(id: Long, folder: String, fileName: String, fileSize: Long) =
        Notifications.completed(context, id, folder, fileName)

    override fun downloadCompleteNotification(folder: String, fileName: String) {
        val id = Downloads.instance.store.filter { it.fileName == fileName }.lastOrNull()?.id ?: return
        Notifications.completed(context, id, folder, fileName)
    }
}

class AndroidPlatformHooks(
    private val context: Context,
    private val storage: AndroidStorage,
    override val httpAuth: HttpAuth,
) : PlatformHooks {
    override fun keepAwake(on: Boolean) = DownloadService.setActive(context, on)

    override fun usableSpace(folder: String): Long? =
        runCatching { storage.folder(folder).usableSpace() }.getOrNull()?.takeIf { it >= 0 }

    /**
     * Android has no "downloaded from the internet" mark; instead the file is handed to the media scanner,
     * so galleries and players see it at once and Open gets a content URI for it. A SAF document is indexed
     * by its provider and never gets here.
     */
    override fun markDownloadedFile(file: File, source: DownloadSource): Boolean {
        MediaScannerConnection.scanFile(context, arrayOf(file.path), null) { path, uri ->
            if (uri != null) MediaUris.remember(path, uri) else Log.i(TAG, "Not indexed: $path")
        }
        return true
    }

    override fun downloadFinished(path: String, type: DownloadType) {}
    override fun downloadFailed(id: Long) {}
    override fun allDownloadsDone() {}
    override fun downloadDeleted(id: Long) {}

    /**
     * The system's CAs as one PEM file, written once per process: OpenSSL in the torrent library can't read
     * Android's certificate folder (its file names use another hash). User-added CAs are left out, as Android
     * leaves them out for apps by default.
     */
    override fun torrentCaFile(): String? = caFile

    private val caFile: String? by lazy {
        try {
            val store = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
            val pem = StringBuilder()
            for (alias in store.aliases()) {
                if (!alias.startsWith("system:")) continue
                val cert = store.getCertificate(alias) ?: continue
                pem.append("-----BEGIN CERTIFICATE-----\n")
                Base64.encodeToString(cert.encoded, Base64.NO_WRAP).chunked(64).forEach { pem.append(it).append('\n') }
                pem.append("-----END CERTIFICATE-----\n")
            }
            val file = File(context.filesDir, "torrent-ca.pem")
            val tmp = File(context.filesDir, "torrent-ca.pem.tmp")
            tmp.writeText(pem.toString())
            if (!tmp.renameTo(file)) throw IOException("Could not write $file")
            file.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "No CA bundle for torrent trackers", e)
            null
        }
    }

    /** `libxdmtorrent.so` from jniLibs, when this build has it; then the SAF upcalls ([TorrentFs]). */
    override fun loadTorrentLibrary(): Boolean {
        try {
            System.loadLibrary("xdmtorrent")
        } catch (e: UnsatisfiedLinkError) {
            Log.i(TAG, "No torrent library in this build")
            return false
        }
        if (!NativeTorrent.abiMatches()) {
            Log.w(TAG, "Torrent library speaks another C API than ${NativeTorrent.ABI}")
            return false
        }
        if (!TorrentFs.init(storage)) Log.w(TAG, "Torrents can't use folders reached only through a grant")
        return true
    }

    /**
     * The same rule as HTTP downloads' path folders (`PathFolder.onSaf`), so XDM's own access to a torrent's files
     * and libtorrent's agree: a folder switched to SAF, or not writable by path with a grant covering it, is
     * routed through the grant; a writable one stays a plain path; neither is refused (and the UI then offers to
     * pick it). libtorrent needs a path, so a `content:` location of a provider without one is refused.
     */
    override fun prepareTorrentFolder(path: String, refused: Boolean): Boolean {
        if (path.startsWith("content:")) {
            Log.w(TAG, "Torrents need a folder with a path: $path")
            return false
        }
        val p = File(path).absolutePath
        val grant = storage.safFolderFor(p) != null
        if (refused) {
            // Refused by path (a file of an earlier install, the permission revoked): the grant is the other way.
            if (!grant || TorrentFs.isRouted(p) || !TorrentFs.route(p)) {
                storage.markRefused(p)
                return false
            }
            storage.switchToSaf(p)
            return true
        }
        if (storage.isSafOnly(p) || (!storage.pathWritable(p) && grant)) return TorrentFs.route(p)
        if (storage.pathWritable(p)) return true
        storage.markRefused(p)
        return false
    }

    private companion object {
        const val TAG = "XdmDownloads"
    }
}

/** Content URIs the media scanner gave finished files, so Open works without a file provider. */
object MediaUris {
    private val uris = ConcurrentHashMap<String, Uri>()

    fun remember(path: String, uri: Uri) {
        uris[path] = uri
    }

    fun get(path: String): Uri? = uris[path]
}
