package xdm.app.ytdlp

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xdm.app.AppContext
import xdm.core.downloaders.DashDownloadTaskInfo
import xdm.core.downloaders.ExtractorSource
import xdm.core.downloaders.HlsDownloadTaskInfo
import xdm.core.downloaders.HttpDownloadTaskInfo
import xdm.core.downloaders.web.streaming.manifest.dash.DashSegment
import xdm.core.media.muxer.MuxContainer
import xdm.core.network.http.HeaderMap
import xdm.core.network.http.Range
import xdm.core.network.http.impl.HttpClientImpl
import xdm.core.util.CoreUtils
import xdm.core.util.FileUtils
import xdm.core.util.FormatHelper
import xdm.core.util.Logger
import java.util.Locale

/** A row of the Video download quality list. */
sealed class VideoChoice {
    abstract val formats: List<YtFormat>

    /**
     * The container the file is saved as (`mp4`, `mkv`, `m4a`, `mka`, or a plain file's own
     * extension): yt-dlp's pick, except that a merge is never WebM. The muxer may still change it.
     */
    abstract val container: String
    val formatIds: List<String> get() = formats.map { it.id }
    val audioOnly: Boolean get() = formats.none { it.hasVideo }

    /** Total size; null when a format has none. [sizeExact] is false when one is yt-dlp's estimate. */
    val size: Long? get() = formats.map { it.size }.takeIf { s -> s.all { it != null } }?.sumOf { it!! }
    val sizeExact: Boolean get() = formats.all { it.sizeExact }

    /** A video-only and an audio-only track, merged after the download. */
    data class Pair(val video: YtFormat, val audio: YtFormat, override val container: String) : VideoChoice() {
        override val formats get() = listOf(video, audio)
    }

    /** One format: video with audio, or audio alone. */
    data class Single(val format: YtFormat, override val container: String) : VideoChoice() {
        override val formats get() = listOf(format)
    }

    val label: String
        get() {
            val v = formats.firstOrNull { it.hasVideo }
            val a = when (this) {
                is Pair -> audio
                is Single -> format.takeIf { it.hasAudio }
            }
            val parts = ArrayList<String>()
            if (audioOnly) {
                val f = formats[0]
                parts.add((f.abr ?: f.tbr)?.let { "${it.toInt()} kbps" } ?: f.formatNote ?: f.id)
                codecName(f.acodec)?.let { parts.add(it) }
            } else {
                val f = v ?: formats[0]
                parts.add(resolution(f))
                listOfNotNull(codecName(f.vcodec), codecName(a?.acodec)).takeIf { it.isNotEmpty() }
                    ?.let { parts.add(it.joinToString(" + ")) }
            }
            parts.add(container)
            return parts.joinToString(" · ")
        }
}

object YtDlpChoices {
    /** 10 MiB, the request size yt-dlp uses where the site throttles longer ones. */
    const val DEFAULT_PIECE = 10L * 1024 * 1024

    /**
     * The quality list: merged video+audio pairs, highest first, one per resolution, frame rate and
     * video codec; then files that hold both; then the best audio of each kind.
     */
    fun of(info: YtInfo): List<VideoChoice> {
        // Live streams are not supported.
        if (info.isLive) return emptyList()
        val formats = info.formats.filter { it.supported }
        val videoOnly = formats.filter { it.hasVideo && !it.hasAudio }
        val audioOnly = formats.filter { !it.hasVideo && it.hasAudio }
        val muxed = formats.filter { it.hasVideo && it.hasAudio }

        val pairs = videoOnly
            .groupBy { Triple(it.height ?: 0, highFps(it), codecName(it.vcodec)) }
            // A plain file before an HLS copy of the same video: it has a size and downloads in pieces.
            .values.mapNotNull { group ->
                group.maxWithOrNull(compareBy<YtFormat> { it.kind == YtFormat.Kind.FILE }.thenBy { it.tbr ?: 0.0 })
            }
            .mapNotNull { v ->
                val sameKind = audioOnly.filter { it.kind == v.kind }
                val audio = sameKind.filter { family(it.ext) == family(v.ext) }.maxByOrNull { bitrate(it) }
                    ?: sameKind.maxByOrNull { bitrate(it) }
                    ?: return@mapNotNull null
                VideoChoice.Pair(v, audio, pairContainer(v, audio))
            }
            .sortedWith(compareByDescending<VideoChoice.Pair> { it.video.height ?: 0 }
                .thenByDescending { highFps(it.video) }
                .thenBy { codecRank(it.video.vcodec) })

        val singles = muxed
            .sortedWith(compareByDescending<YtFormat> { it.height ?: 0 }.thenByDescending { it.tbr ?: 0.0 })
            .map { VideoChoice.Single(it, singleContainer(it)) }

        val audio = audioOnly.groupBy { family(it.ext) to it.kind }.values
            .mapNotNull { g -> g.maxByOrNull { bitrate(it) } }
            .sortedByDescending { bitrate(it) }
            .map { VideoChoice.Single(it, singleContainer(it)) }

        return pairs + singles + audio
    }

    /**
     * yt-dlp's merge rule, but a merge is never WebM ([MuxContainer]): mp4 video with m4a audio stays
     * mp4, anything else (webm with webm included) is mkv.
     */
    internal fun pairContainer(v: YtFormat, a: YtFormat): String = when {
        v.ext == "mp4" && (a.ext == "m4a" || a.ext == "mp4") -> "mp4"
        else -> "mkv"
    }

    /**
     * HLS (TS) is saved as mp4, like yt-dlp does. Fragments are muxed too, so WebM fragments become
     * mkv (mka for audio); a plain file keeps its extension. Opus audio alone (YouTube's WebM audio)
     * is saved as Ogg Opus (`.opus`): its packets are moved into Ogg, not re-encoded.
     */
    internal fun singleContainer(f: YtFormat): String {
        val ext = f.ext?.takeIf { it.isNotBlank() && it != "unknown_video" }
        return when {
            !f.hasVideo && codecName(f.acodec) == "Opus" && f.kind != YtFormat.Kind.HLS -> "opus"
            f.kind == YtFormat.Kind.HLS -> if (f.hasVideo) "mp4" else "m4a"
            f.kind == YtFormat.Kind.FRAGMENTS && ext != null && MuxContainer.isMatroska(ext) -> if (f.hasVideo) "mkv" else "mka"
            else -> ext ?: if (f.hasVideo) "mp4" else "m4a"
        }
    }

    private fun family(ext: String?) = when (ext) {
        "mp4", "m4a", "m4v", "mov" -> "mp4"
        "webm", "weba" -> "webm"
        else -> ext ?: ""
    }

    private fun bitrate(f: YtFormat) = f.abr ?: f.tbr ?: 0.0
    private fun highFps(f: YtFormat) = (f.fps ?: 0.0) > 30.5

    /** H.264 first: it plays everywhere. */
    private fun codecRank(codec: String?) = when (codecName(codec)) {
        "H.264" -> 0; "VP9" -> 1; "H.265" -> 2; "AV1" -> 3; else -> 4
    }

    /**
     * The choice a playlist's settings ([want]) give for one video, from the same list the single
     * video page shows ([of]); null when the video has nothing of that kind (no audio-only format).
     *
     * Video: the highest at or below [PlaylistWant.maxHeight] in the wanted container; else the
     * highest at or below it in any container; else (all are higher) the lowest, in the wanted
     * container when there is one. Ties as [of] orders them: higher frame rate, then H.264 first.
     * A page with no video at all gives its audio. Audio: the same by bitrate.
     */
    fun pick(info: YtInfo, want: PlaylistWant): PlaylistPick? {
        if (info.isLive) return null
        val all = of(info)
        // Every audio format, not only the best of each kind that [of] lists, so a lower bitrate can be had.
        val audio = info.formats.filter { it.supported && !it.hasVideo && it.hasAudio }
            .map { VideoChoice.Single(it, singleContainer(it)) }
        val candidates = if (want.audioOnly) audio
        else all.filter { !it.audioOnly }.ifEmpty { audio }
        if (candidates.isEmpty()) return null
        val ordered = if (want.audioOnly || candidates.all { it.audioOnly }) {
            candidates.sortedByDescending { bitrate(it.formats[0]) }
        } else {
            // Stable: a merged pair stays before a single file of the same height, as in [of].
            candidates.sortedWith(compareByDescending<VideoChoice> { shortSide(it) }
                .thenByDescending { c -> c.formats.any { it.hasVideo && highFps(it) } }
                .thenBy { c -> codecRank(c.formats.firstOrNull { it.hasVideo }?.vcodec) })
        }
        val limit = if (want.audioOnly) want.maxKbps else want.maxHeight
        fun level(c: VideoChoice): Int = if (want.audioOnly) bitrate(c.formats[0]).toInt() else shortSide(c)
        // Unknown height or bitrate (0) is taken as within the limit.
        fun within(c: VideoChoice) = limit == null || level(c) <= limit
        fun inContainer(c: VideoChoice) = want.container == null || c.container == want.container

        ordered.firstOrNull { inContainer(it) && within(it) }?.let {
            return PlaylistPick(it, if (limit != null && level(it) in 1 until limit) PlaylistPick.Note.LOWER else null)
        }
        ordered.firstOrNull { within(it) }?.let { return PlaylistPick(it, PlaylistPick.Note.OTHER_CONTAINER) }
        val lowest = ordered.lastOrNull { inContainer(it) } ?: ordered.last()
        return PlaylistPick(lowest, if (inContainer(lowest)) PlaylistPick.Note.HIGHER else PlaylistPick.Note.OTHER_CONTAINER)
    }

    // ---- a playlist entry's own format (the details screen) ---------------------------------

    /**
     * The video streams a playlist entry's own format can use, highest first: video-only formats
     * grouped as [of] groups them (one per resolution, frame rate and codec, a plain file before an
     * HLS copy), each only when an audio format of its kind exists to merge with; then the files
     * that hold both, which need no audio.
     */
    fun videos(info: YtInfo): List<YtFormat> {
        if (info.isLive) return emptyList()
        val formats = info.formats.filter { it.supported }
        val audioKinds = formats.filter { !it.hasVideo && it.hasAudio }.map { it.kind }.toSet()
        val videoOnly = formats.filter { it.hasVideo && !it.hasAudio && it.kind in audioKinds }
            .groupBy { Triple(it.height ?: 0, highFps(it), codecName(it.vcodec)) }
            .values.mapNotNull { g -> g.maxWithOrNull(compareBy<YtFormat> { it.kind == YtFormat.Kind.FILE }.thenBy { it.tbr ?: 0.0 }) }
        val muxed = formats.filter { it.hasVideo && it.hasAudio }
        return (videoOnly + muxed).sortedWith(compareByDescending<YtFormat> { it.height ?: 0 }
            .thenByDescending { highFps(it) }
            .thenBy { it.hasAudio }
            .thenBy { codecRank(it.vcodec) }
            .thenByDescending { it.tbr ?: 0.0 })
    }

    /**
     * The audio streams that go with [video], highest bitrate first: every audio-only format of its
     * kind (a merge takes two of one kind), or every one when [video] is null (audio only). Empty
     * for a [video] that holds its own audio.
     */
    fun audios(info: YtInfo, video: YtFormat?): List<YtFormat> {
        if (video != null && video.hasAudio) return emptyList()
        return info.formats.filter { it.supported && !it.hasVideo && it.hasAudio && (video == null || it.kind == video.kind) }
            .sortedByDescending { bitrate(it) }
    }

    /** The audio [of] would merge with [video]: the best of its family (WebM with WebM), else the best. */
    fun defaultAudio(video: YtFormat, audios: List<YtFormat>): YtFormat? =
        audios.filter { family(it.ext) == family(video.ext) }.maxByOrNull { bitrate(it) } ?: audios.maxByOrNull { bitrate(it) }

    /**
     * The containers [video] and [audio] can be saved in, the usual one first: a merge is MP4 only
     * when both tracks are MP4-family ([pairContainer]; Matroska is never turned into MP4), and
     * always Matroska; one stream keeps the container [singleContainer] gives it.
     */
    fun containers(video: YtFormat?, audio: YtFormat?): List<String> = when {
        video != null && audio != null -> if (pairContainer(video, audio) == "mp4") listOf("mp4", "mkv") else listOf("mkv")
        video != null -> listOf(singleContainer(video))
        audio != null -> listOf(singleContainer(audio))
        else -> emptyList()
    }

    /** The choice made of [video] and [audio] in [container]; null when there is nothing to download. */
    fun compose(video: YtFormat?, audio: YtFormat?, container: String): VideoChoice? = when {
        video != null && audio != null && !video.hasAudio -> VideoChoice.Pair(video, audio, container)
        video != null -> VideoChoice.Single(video, container)
        audio != null -> VideoChoice.Single(audio, container)
        else -> null
    }

    /** [choice] taken apart for the details screen: video (null for audio only), audio (null when in the video). */
    fun parts(choice: VideoChoice): Triple<YtFormat?, YtFormat?, String> = when (choice) {
        is VideoChoice.Pair -> Triple(choice.video, choice.audio, choice.container)
        is VideoChoice.Single ->
            if (choice.format.hasVideo) Triple(choice.format, null, choice.container) else Triple(null, choice.format, choice.container)
    }

    /** A video stream's row: `720p · VP9 · 18.4 MB`, `360p · H.264 + AAC · 9.1 MB` for one with its audio. */
    fun videoLabel(f: YtFormat): String {
        val codecs = listOfNotNull(codecName(f.vcodec), if (f.hasAudio) codecName(f.acodec) else null).joinToString(" + ")
        return listOfNotNull(resolution(f), codecs.ifEmpty { null }, sizeText(f)).joinToString(" · ")
    }

    /** An audio stream's row: `Opus · 140 kbps · English original · 2.6 MB`. */
    fun audioLabel(f: YtFormat): String {
        val kbps = bitrate(f).toInt().takeIf { it > 0 }?.let { "$it kbps" }
        return listOfNotNull(codecName(f.acodec) ?: f.ext, kbps, f.formatNote?.takeIf { it.isNotBlank() }, sizeText(f))
            .joinToString(" · ")
    }

    private fun sizeText(f: YtFormat): String? =
        f.size?.let { (if (f.sizeExact) "" else "~") + FormatHelper.formatSize(it.toDouble()) }

    /** A playlist tile's short format text: `1080p · MP4`, or [audio] (`Audio`) `· 129 kbps · M4A`. */
    fun shortLabel(choice: VideoChoice, audio: String): String {
        val container = choice.container.uppercase(Locale.ROOT)
        if (choice.audioOnly) {
            val kbps = bitrate(choice.formats[0]).toInt().takeIf { it > 0 }?.let { "$it kbps" }
            return listOfNotNull(audio, kbps, container).joinToString(" · ")
        }
        return resolution(choice.formats.first { it.hasVideo }) + " · " + container
    }

    /** The resolution a ladder step means: the short side, so a portrait 1080x1920 video is 1080p. */
    private fun shortSide(c: VideoChoice): Int {
        val v = c.formats.firstOrNull { it.hasVideo } ?: return 0
        val h = v.height ?: return 0
        return v.width?.takeIf { it > 0 }?.let { minOf(it, h) } ?: h
    }

    /** The name of the file a choice is saved as: the page title with the container's extension. */
    fun fileName(info: YtInfo, choice: VideoChoice): String =
        FileUtils.sanitizeFileName("${info.title.take(150).trim()}.${choice.container}") ?: "video.${choice.container}"
}

internal fun resolution(f: YtFormat): String {
    val h = f.height ?: return f.formatNote ?: f.id
    val fps = f.fps?.takeIf { it > 30.5 }?.let { String.format(Locale.ROOT, "%.0f", it) } ?: ""
    return "${h}p$fps"
}

internal fun codecName(codec: String?): String? {
    val c = codec?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() && it != "none" } ?: return null
    return when {
        c.startsWith("avc") || c.startsWith("h264") -> "H.264"
        c.startsWith("hev") || c.startsWith("hvc") || c.startsWith("h265") -> "H.265"
        c.startsWith("vp9") || c.startsWith("vp09") -> "VP9"
        c.startsWith("vp8") -> "VP8"
        c.startsWith("av01") || c.startsWith("av1") -> "AV1"
        c.startsWith("mp4a") || c == "aac" -> "AAC"
        c.startsWith("opus") -> "Opus"
        c.startsWith("vorbis") -> "Vorbis"
        c.startsWith("mp3") || c == "mp4a.40.34" -> "MP3"
        c.startsWith("ac-3") || c == "ac3" -> "AC-3"
        c.startsWith("ec-3") || c == "eac3" -> "E-AC-3"
        c.startsWith("flac") -> "FLAC"
        else -> codec.substringBefore('.')
    }
}

/**
 * A playlist's settings: video or audio, the container wanted (`mp4`, `mkv`, `m4a`, `opus`; null for
 * any) and the highest quality wanted (null for the best there is).
 */
data class PlaylistWant(val audioOnly: Boolean, val container: String?, val maxHeight: Int?, val maxKbps: Int?)

/** What [YtDlpChoices.pick] chose, and [note] when it is not exactly what was asked for. */
data class PlaylistPick(val choice: VideoChoice, val note: Note?) {
    enum class Note {
        /** Nothing at the wanted quality: the nearest lower one. */
        LOWER,
        /** Everything is above the wanted quality: the lowest there is. */
        HIGHER,
        /** Nothing in the wanted container: saved in another one. */
        OTHER_CONTAINER,
    }
}

/** The download a choice becomes; started through the download manager. */
sealed class YtDlpTask {
    data class Http(val task: HttpDownloadTaskInfo) : YtDlpTask()
    data class Hls(val task: HlsDownloadTaskInfo) : YtDlpTask()
    data class Dash(val task: DashDownloadTaskInfo) : YtDlpTask()
}

/** Where and how a choice is saved, as picked in the dialog. */
data class SaveAs(val fileName: String, val targetFolder: String, val categoryId: String?, val maxPiece: Int, val tempDir: String)

object YtDlpTasks {
    /**
     * Turns [choice] into a download. Plain files are cut into byte-range pieces, each its own request,
     * when the site limits request size or when tracks are merged; [sizes] gives a track's exact size
     * when yt-dlp had none (probed), as pieces need it. Merging is the app's muxer's ([YtDlpMuxer], or
     * ffmpeg when set in Settings).
     */
    fun build(info: YtInfo, choice: VideoChoice, save: SaveAs, sizes: Map<String, Long> = emptyMap()): YtDlpTask {
        val source = ExtractorSource(YtDlp.EXTRACTOR_ID, info.webpageUrl, choice.formatIds, choice.container)
        val first = choice.formats[0]
        val headers = headerMap(first.headers)
        val cookie = choice.formats.mapNotNull { it.cookieHeader }.distinct().joinToString("; ").ifEmpty { null }
        val origin = info.webpageUrl.ifEmpty { null }
        val video = (choice as? VideoChoice.Pair)?.video ?: choice.formats.firstOrNull { it.hasVideo }
        val audio = (choice as? VideoChoice.Pair)?.audio ?: choice.formats.firstOrNull { !it.hasVideo }

        when (first.kind) {
            YtFormat.Kind.HLS -> return YtDlpTask.Hls(
                HlsDownloadTaskInfo(
                    id = CoreUtils.uniqueId(), fileName = save.fileName, tempDir = save.tempDir, respectFileName = true,
                    cookie = cookie, headers = headers, origin = origin, categoryId = save.categoryId,
                    targetFolder = save.targetFolder, maxPiece = save.maxPiece, authInfo = null,
                    url = (video ?: first).url!!,
                    audioUrl = if (choice is VideoChoice.Pair) choice.audio.url else null,
                    audioOnly = choice.audioOnly, independent = false, extractor = source,
                )
            )

            YtFormat.Kind.FRAGMENTS -> return dash(save, source, headers, cookie, origin, video, audio, ::fragments)

            YtFormat.Kind.FILE -> {
                // One plain file that the site serves at full speed and that is saved as it is: the
                // HTTP downloader's own pieces, and no merge. A file saved in another container
                // (WebM Opus as .opus) goes through the muxer as one piece.
                if (choice is VideoChoice.Single && first.chunkSize == null && !remuxed(choice)) {
                    return YtDlpTask.Http(
                        HttpDownloadTaskInfo(
                            id = CoreUtils.uniqueId(), url = first.url!!, fileName = save.fileName, respectFileName = true,
                            cookie = cookie, headers = headers, origin = origin, categoryId = save.categoryId,
                            targetFolder = save.targetFolder, maxPiece = save.maxPiece, authInfo = null,
                            knownFileSize = first.fileSize ?: sizes[first.id], extractor = source,
                        )
                    )
                }
                return dash(save, source.copy(pieces = true), headers, cookie, origin, video, audio) {
                    pieces(it, sizes[it.id])
                }
            }
        }
    }

    /** The total size from a one-byte range request (`Content-Range: bytes 0-0/<total>`). */
    fun probeSize(f: YtFormat): Long? {
        val c = AppContext.config
        val client = HttpClientImpl(1, c.toProxy(), readTimeoutSeconds = 20, proxyUser = c.proxyUser, proxyPassword = c.proxyPass)
        return try {
            client.getResponse(f.url!!, headerMap(f.headers), f.cookieHeader, Range(0, 0)).getOrNull()?.use { r ->
                r.getHeader("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
                    ?: r.contentLength?.takeIf { r.statusCode == 200 && it > 0 }
            }
        } catch (e: Exception) {
            Logger.info("ytdlp", "Size probe failed for format ${f.id}: $e")
            null
        } finally {
            client.close()
        }
    }

    /** Adds [task] to the download list and starts it (or queues it, as the queue settings say). */
    fun start(task: YtDlpTask) {
        val downloader = AppContext.downloader
        when (task) {
            is YtDlpTask.Http -> downloader.startHttpDownload(task.task)
            is YtDlpTask.Hls -> downloader.startHlsDownload(task.task)
            is YtDlpTask.Dash -> downloader.startDashDownload(task.task)
        }
    }

    /** A single file saved in a container other than its own, so the muxer rewrites it. */
    internal fun remuxed(choice: VideoChoice): Boolean = choice.container == "opus"

    private fun dash(
        save: SaveAs, source: ExtractorSource, headers: HeaderMap, cookie: String?, origin: String?,
        video: YtFormat?, audio: YtFormat?, segments: (YtFormat) -> List<DashSegment>,
    ): YtDlpTask.Dash = YtDlpTask.Dash(
        DashDownloadTaskInfo(
            id = CoreUtils.uniqueId(), fileName = save.fileName, tempDir = save.tempDir, respectFileName = true,
            cookie = cookie, headers = headers, origin = origin, categoryId = save.categoryId,
            targetFolder = save.targetFolder, maxPiece = save.maxPiece, authInfo = null,
            videoSegments = video?.let(segments).orEmpty(),
            audioSegments = audio?.let(segments).orEmpty(),
            url = (video ?: audio)?.url ?: source.pageUrl,
            audioMime = audio?.let { mime("audio", it.ext) } ?: "",
            videoMime = video?.let { mime("video", it.ext) } ?: "",
            extractor = source,
        )
    )

    /**
     * A plain file as consecutive byte ranges of at most the site's request size (10 MiB when it has
     * none). The pieces need not line up with anything in the file: the muxer joins them first.
     * With no known size the file is one piece.
     */
    internal fun pieces(f: YtFormat, probedSize: Long?): List<DashSegment> {
        val url = f.url!!.toHttpUrlOrNull() ?: throw IllegalArgumentException("Bad URL for format ${f.id}")
        val size = f.fileSize ?: probedSize ?: return listOf(DashSegment(url))
        val piece = (f.chunkSize ?: YtDlpChoices.DEFAULT_PIECE).coerceAtLeast(64 * 1024)
        val list = ArrayList<DashSegment>()
        var offset = 0L
        while (offset < size) {
            val len = minOf(piece, size - offset)
            // (offset, length), as the DASH parsers give byte ranges.
            list.add(DashSegment(url, offset to len))
            offset += len
        }
        return list
    }

    internal fun fragments(f: YtFormat): List<DashSegment> {
        val base = f.fragmentBaseUrl?.toHttpUrlOrNull()
        return f.fragments.map { fr ->
            val u = fr.url?.toHttpUrlOrNull() ?: base?.resolve(fr.path ?: "")
                ?: throw IllegalArgumentException("Bad fragment in format ${f.id}")
            // The duration places a fragment on the playlist timeline when the muxer can't (playlist fallback).
            DashSegment(u, duration = fr.duration?.takeIf { it > 0 } ?: 0.0)
        }
    }

    private fun mime(kind: String, ext: String?) = when (ext) {
        "m4a" -> "$kind/mp4"
        null -> "$kind/mp4"
        else -> "$kind/$ext"
    }

    /** yt-dlp's headers for the format; the downloader adds Range and Cookie itself. */
    internal fun headerMap(h: Map<String, String>): HeaderMap =
        h.filterKeys { !it.equals("Cookie", true) && !it.equals("Range", true) && !it.equals("Accept-Encoding", true) }
            .mapValues { listOf(it.value) }
}
