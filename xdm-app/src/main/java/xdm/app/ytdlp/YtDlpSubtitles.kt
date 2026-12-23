package xdm.app.ytdlp

import xdm.app.AppContext
import xdm.core.downloaders.HttpDownloadTaskInfo
import xdm.core.util.CoreUtils
import xdm.core.util.Logger
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Subtitles of a video yt-dlp read, saved while the Video download dialog waits: yt-dlp writes each
 * one into a work folder ([save]), as a site may serve its subtitles in ways XDM can't fetch itself
 * (YouTube's automatic ones need a token from its player). Once the dialog's run is over, each file
 * is listed as a finished entry ([list]); a cancelled run lists nothing and its work folder goes.
 */
object YtDlpSubtitles {
    /** At most this many yt-dlp runs of one dialog at once. */
    const val MAX_RUNNING = 2
    private const val MAX_BYTES = 16L shl 20
    private val EXTENSIONS = setOf("srt", "vtt", "ttml")

    /**
     * The formats asked of yt-dlp, best first. With Save as SRT the site's own SRT comes first: an
     * automatic subtitle's VTT repeats each line in the next cue (rolling captions), which a
     * cue-by-cue conversion keeps.
     */
    fun formatFor(srt: Boolean): String = if (srt) "srt/vtt/ttml/best" else "vtt/srt/ttml/best"

    /** The folder the dialog's reads and each run's work folders go under; cleared at startup. */
    val workRoot: File get() = File(AppContext.config.tempFolder, "ytdlp-subs")

    /** Where a dialog keeps one video's read ([YtDlp.resolve]'s `spool`); the dialog deletes it on close. */
    fun spoolFile(): File = File(workRoot, "read-${CoreUtils.uniqueId()}.json")

    /** A new work folder for one dialog run; the run deletes it when it ends. */
    fun runFolder(): File = File(workRoot, "run-${CoreUtils.uniqueId()}")

    /** Deletes what a previous run left: reads of dialogs that never closed, work folders of runs cut off. */
    fun cleanUp() {
        workRoot.takeIf { it.exists() }?.let { Logger.info("ytdlp", "Clearing $it: ${it.deleteRecursively()}") }
    }

    /**
     * Has yt-dlp write [sub] of the video [info] into [outDir] (emptied first) and returns the file:
     * from the video's stored read while its links last, else from the page. [srt]: Save as SRT.
     * Blocking; gives up soon after [cancelled] is set. Throws [YtDlpException] on failure.
     */
    fun save(
        info: YtInfo, sub: YtSubtitle, srt: Boolean, outDir: File, cancelled: AtomicBoolean,
        processRef: AtomicReference<Process?> = AtomicReference(),
    ): File {
        outDir.mkdirs()
        val file = YtDlp.saveSubtitle(
            info.rawFile, info.webpageUrl, sub.key, sub.auto, formatFor(srt), outDir, cancelled, processRef,
        )
        val length = file.length()
        if (length > MAX_BYTES) throw YtDlpException("subtitle of $length bytes")
        return file
    }

    /**
     * [fileName] with the extension of the file yt-dlp wrote ([saved]), when it wrote another format
     * than the one asked for first. Only a subtitle extension is replaced: "Song.en" ends in its language.
     */
    fun nameFor(fileName: String, saved: File): String {
        val ext = saved.extension.lowercase().takeIf { it.isNotEmpty() } ?: return fileName
        val dot = fileName.lastIndexOf('.')
        val current = if (dot > 0) fileName.substring(dot + 1).lowercase() else ""
        if (current == ext) return fileName
        return (if (current in EXTENSIONS) fileName.substring(0, dot) else fileName) + "." + ext
    }

    /**
     * Lists [saved] (a file [save] wrote) as a finished entry named [fileName] in [targetFolder]; its
     * text is read before this returns, so the work folder may go right after. Returns its id, or null
     * when it couldn't be read.
     */
    fun list(
        saved: File, fileName: String, pageUrl: String, targetFolder: String, categoryId: String?, srt: Boolean,
    ): Long? {
        val task = HttpDownloadTaskInfo(
            id = CoreUtils.uniqueId(),
            url = pageUrl,
            fileName = nameFor(fileName, saved),
            respectFileName = true,
            cookie = null,
            headers = null,
            origin = pageUrl,
            categoryId = categoryId,
            targetFolder = targetFolder,
            maxPiece = 1,
            authInfo = null,
            knownFileSize = null,
            convertToSrt = srt,
        )
        return AppContext.downloader.saveText(task, saved)
    }
}
