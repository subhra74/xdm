package xdm.app

import java.awt.GraphicsEnvironment
import java.io.File
import xdm.app.media.FFmpegMuxer
import xdm.app.preview.Previews
import xdm.app.ui.screens.ShutdownCountdownWindow
import xdm.app.utils.AppDirs
import xdm.app.utils.KeepAwake
import xdm.app.utils.SoundPlayer
import xdm.app.utils.TorrentLibrary
import xdm.app.utils.WorkingSetTrim
import xdm.app.ytdlp.YtDlp
import xdm.app.ytdlp.YtDlpMuxer
import xdm.app.ytdlp.YtDlpRefresh
import xdm.core.downloaders.AssemblyNote
import xdm.core.downloaders.DownloadError
import xdm.core.downloaders.DownloadType
import xdm.core.downloaders.ExtractorSource
import xdm.core.downloaders.TaskInfoDB
import xdm.core.downloaders.web.SegmentProgress
import xdm.core.downloaders.web.SlotProgress
import xdm.core.media.muxer.Muxer
import xdm.core.network.http.CertTrust
import xdm.core.network.http.HttpAuth
import xdm.core.util.Logger
import xdm.core.util.MovePhase
import xdm.manager.BatchFileCounts
import xdm.manager.DownloadSource
import xdm.manager.EngineConfig
import xdm.manager.EngineHost
import xdm.manager.PlatformHooks
import xdm.manager.UiSink

/** The download lifecycle on the desktop: the app's config, the Swing UI and the OS layers. */
object DesktopEngineHost : EngineHost {
    override val config: EngineConfig
        get() = AppContext.config

    override val taskInfoDB: TaskInfoDB
        get() = AppContext.taskInfoDB

    override val ui: UiSink = DesktopUiSink

    override val hooks: PlatformHooks = DesktopPlatformHooks
}

/** Forwards to [IAppInstance], which marshals to the EDT itself. */
object DesktopUiSink : UiSink {
    private val app get() = AppContext.app

    override fun downloadAdded(id: Long) = app.addDownloadInView(id)

    override fun downloadUpdated(id: Long) = app.updateDownloadInView(id)

    override fun downloadRemoved(id: Long, position: Int) = app.deleteDownloadInView(position)

    override fun downloadsRemoved() = app.downloadsRemovedInView()

    /** A download session starts: the last one's bar and table are not shown again. */
    override fun showProgress(id: Long, fileName: String) {
        app.forgetProgress(id)
        app.showProgressWindow(id, fileName)
    }

    /**
     * The session ended (finished, paused or stopped); closing the window (or Cancel) goes to the app directly and keeps them.
     * A window paused by its own Pause button stays open with Resume ([IAppInstance.progressSessionEnded]).
     */
    override fun hideProgress(id: Long) {
        app.forgetProgress(id)
        app.progressSessionEnded(id)
    }

    override fun progress(
        id: Long, fileName: String?, downloaded: Long, size: Long, speed: Float, eta: Long, progress: Int,
        segments: Collection<SegmentProgress>, slots: List<SlotProgress>, files: BatchFileCounts?,
    ) = app.updateProgressWindow(id, fileName, downloaded, size, speed, eta, progress, segments, slots, files)

    override fun moveProgress(id: Long, phase: MovePhase, progress: Int) = app.updateMoveProgress(id, phase, progress)

    override fun seedingFailed(id: Long) {
        val name = AppContext.db.getById(id)?.fileName ?: return
        xdm.app.ui.components.MessageBox.show(
            xdm.app.utils.mainWindowOnScreen(), I8N.text("TORRENT_SEEDING"),
            String.format(I8N.text("TORRENT_SEEDING_STOPPED"), name), javax.swing.JOptionPane.WARNING_MESSAGE,
        )
    }

    override fun downloadFailed(id: Long, error: DownloadError) {
        // A Video download whose links expired gets new ones from yt-dlp and resumes; the error is
        // shown only if that fails.
        if (YtDlpRefresh.tryHandle(id, error) { app.showProgressError(id, it) }) return
        app.showProgressError(id, error)
    }

    override fun spaceWarning(folder: String, needed: Long, free: Long, isTempFolder: Boolean) =
        app.showSpaceWarning(folder, needed, free, isTempFolder)

    override fun downloadCompleteDialog(id: Long, folder: String, fileName: String, fileSize: Long) =
        app.showDownloadCompleteWindow(id, folder, fileName, fileSize)

    override fun downloadCompleteDialog(id: Long, folder: String, fileName: String, fileSize: Long, note: AssemblyNote?, noteDetail: String?) =
        app.showDownloadCompleteWindow(id, folder, fileName, fileSize, note?.let { noteText(it, noteDetail) })

    /** The one line the download-complete window shows for a download saved another way than the usual remux. */
    private fun noteText(note: AssemblyNote, detail: String?): String = when (note) {
        AssemblyNote.TS_FALLBACK -> I8N.text("CD_NOTE_TS")
        AssemblyNote.AS_IS -> I8N.text("CD_NOTE_AS_IS")
        AssemblyNote.PLAYLIST_FOLDER -> I8N.text("CD_NOTE_PLAYLIST")
        AssemblyNote.SEPARATE_FILES -> I8N.text("CD_NOTE_SEPARATE").format(detail.orEmpty())
    }

    override fun downloadCompleteNotification(folder: String, fileName: String) =
        app.showDownloadCompleteNotification(folder, fileName)
}

object DesktopPlatformHooks : PlatformHooks {
    override val httpAuth: HttpAuth
        get() = AppContext.httpAuth

    /** No checks at all while the user has "Ignore certificate errors" on. */
    override fun insecureTrust(): CertTrust? = InsecureTrust.ifEnabled(AppContext.config.ignoreCertErrors)

    override fun keepAwake(on: Boolean) = if (on) KeepAwake.acquire() else KeepAwake.release()

    override fun usableSpace(folder: String): Long? = File(folder).usableSpace

    /**
     * ffmpeg for every merge when "Use ffmpeg for muxing" is on (Settings > Advanced); else the built-in
     * transmuxer, which Video download (yt-dlp) gets through [YtDlpMuxer] for its container and pieces.
     */
    override fun muxerFor(source: ExtractorSource?): Muxer? = when {
        AppContext.config.useFfmpegMuxer -> FFmpegMuxer(source?.container)
        source?.extractor == YtDlp.EXTRACTOR_ID -> YtDlpMuxer(source, AppDirs.root.path)
        else -> null
    }

    override fun markDownloadedFile(file: File, source: DownloadSource): Boolean =
        AppContext.platform.markDownloadedFile(file, source)

    override fun downloadFinished(path: String, type: DownloadType) {
        SoundPlayer.playIfEnabled(SoundPlayer.Sound.COMPLETE)
        if (AppContext.config.runVirusScan) {
            AppContext.platform.runVirusScan(path)
        }
        // The per-extension rules run even with the catch-all switched off.
        AppContext.platform.runCustomCommand(path, type)
    }

    override fun downloadFailed(id: Long) = SoundPlayer.playIfEnabled(SoundPlayer.Sound.FAILED)

    override fun allDownloadsDone() {
        WorkingSetTrim.request("all downloads finished")
        if (AppContext.config.haltAfterDownload) {
            if (GraphicsEnvironment.isHeadless()) {
                Logger.info("Attempting shutdown after all downloads")
                AppContext.platform.shutdownPC()
            } else {
                Logger.info("All downloads finished; starting the shutdown countdown")
                ShutdownCountdownWindow.start()
            }
        }
    }

    override fun releaseReaders(id: Long) = Previews.close(id)

    override fun loadTorrentLibrary(): Boolean = TorrentLibrary.load()

    override fun downloadDeleted(id: Long) {
        if (AppContext.hasScheduler && AppContext.scheduler.contains(id)) {
            AppContext.scheduler.removeEntry(id)
        }
    }
}
