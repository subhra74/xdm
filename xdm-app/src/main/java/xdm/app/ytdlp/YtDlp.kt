package xdm.app.ytdlp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import xdm.app.AppContext
import xdm.app.PostDownloadCommand
import xdm.core.util.Logger
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * One fragment of a `http_dash_segments` format: an absolute [url], or a [path] under the base URL;
 * [duration] in seconds when yt-dlp gives one (the init segment has none).
 */
data class YtFragment(val url: String?, val path: String?, val duration: Double? = null)

/** The fields of one yt-dlp format that a download needs. */
data class YtFormat(
    val id: String,
    val protocol: String,
    val url: String?,
    val manifestUrl: String?,
    val fragmentBaseUrl: String?,
    val fragments: List<YtFragment>,
    val headers: Map<String, String>,
    /** yt-dlp's own cookies for [url] (`name=value; Domain=…; Path=…`), not the browser's. */
    val cookies: String?,
    val fileSize: Long?,
    val fileSizeApprox: Long?,
    val vcodec: String?,
    val acodec: String?,
    val width: Int?,
    val height: Int?,
    val fps: Double?,
    val tbr: Double?,
    val abr: Double?,
    val ext: String?,
    val hasDrm: Boolean,
    /** `downloader_options.http_chunk_size`: the largest request the site serves at full speed. */
    val chunkSize: Long?,
    val formatNote: String?,
) {
    /** A missing codec is unknown, not absent: a plain file without codec info counts as both. */
    val hasVideo: Boolean get() = vcodec != "none"
    val hasAudio: Boolean get() = acodec != "none"
    val size: Long? get() = fileSize ?: fileSizeApprox
    val sizeExact: Boolean get() = fileSize != null

    /** Downloaded by XDM's engine: plain files, HLS media playlists and DASH fragments. */
    val supported: Boolean
        get() = !hasDrm && when (protocol) {
            "https", "http" -> url != null
            "m3u8_native", "m3u8" -> url != null
            "http_dash_segments" -> fragments.isNotEmpty()
            else -> false
        }

    val kind: Kind
        get() = when (protocol) {
            "m3u8_native", "m3u8" -> Kind.HLS
            "http_dash_segments" -> Kind.FRAGMENTS
            else -> Kind.FILE
        }

    enum class Kind { FILE, HLS, FRAGMENTS }

    /** The Cookie header for [url] from [cookies]: the name=value pairs, without their attributes. */
    val cookieHeader: String? get() = cookies?.let { cookieHeaderOf(it) }
}

data class YtInfo(
    val title: String,
    val webpageUrl: String,
    val extractor: String?,
    val duration: Double?,
    val isLive: Boolean,
    val formats: List<YtFormat>,
    /** Uploaded subtitles first, then automatic ones, each in yt-dlp's order. */
    val subtitles: List<YtSubtitle> = emptyList(),
    /** This read as yt-dlp wrote it (`-J`), kept on disk when asked for: a subtitle is saved from it. */
    val rawFile: File? = null,
)

/**
 * A subtitle yt-dlp lists for a video: [key] is its language key as yt-dlp names it (`en`, `en-orig`,
 * `pt-BR`), [name] the site's name for it (`English (Original)`), [auto] made by the site from speech,
 * [exts] the formats offered (`vtt`, `srt`, `json3`, ...).
 */
data class YtSubtitle(val key: String, val name: String?, val auto: Boolean, val exts: List<String>) {
    /** An automatic subtitle in the video's own language (`-orig`), not a machine translation. */
    val original: Boolean get() = auto && key.endsWith("-orig")
}

/**
 * One entry of a playlist read with `--flat-playlist`: only what the list itself says, no formats.
 * [index] is the 1-based position in the playlist. [unavailable] is why it cannot be downloaded
 * (a nested playlist, members only, live), or null when it may be: the lookup can still fail.
 */
data class YtPlaylistEntry(
    val index: Int,
    val id: String?,
    val url: String?,
    val title: String,
    val duration: Double?,
    val unavailable: Unavailable?,
) {
    enum class Unavailable { NO_LINK, PLAYLIST, RESTRICTED, LIVE }
}

data class YtPlaylist(val title: String, val webpageUrl: String, val entries: List<YtPlaylistEntry>) {
    /**
     * The entry the pasted [pageUrl] names, when it is a link to one video inside the playlist: an
     * entry whose id is a whole part (path segment or query value) of the link. Null otherwise.
     */
    fun entryNamedBy(pageUrl: String): YtPlaylistEntry? {
        val parts = pageUrl.split('/', '?', '&', '=', '#').toSet()
        return entries.firstOrNull { e -> e.unavailable == null && e.id != null && e.id.length >= 4 && e.id in parts }
    }
}

/** What a page link turned out to be. */
sealed class YtProbe {
    data class Video(val info: YtInfo) : YtProbe()
    data class Playlist(val playlist: YtPlaylist) : YtProbe()
}

class YtDlpException(message: String, val stderr: String = "") : IOException(message) {
    /** yt-dlp's own words for the failure: its last `ERROR:` line. */
    val reason: String
        get() = stderr.lines().lastOrNull { it.startsWith("ERROR:") }?.removePrefix("ERROR:")?.trim()
            ?: message ?: "yt-dlp failed"

    /** A site change an older yt-dlp cannot handle: updating it is the fix, when a newer one exists. */
    val looksOutdated: Boolean
        get() = Regex("(?i)unable to extract|please report this issue|update to the latest|" +
            "nsig extraction failed|signature extraction failed|requested format is not available")
            .containsMatchIn(stderr)

    /**
     * No extractor took the URL and the generic one found no media on the page: the site is not one
     * yt-dlp knows. yt-dlp has no cheaper way to ask this (its generic extractor accepts any URL, and
     * the binary does not expose the per-site URL patterns), so its error is the check.
     */
    val unsupportedUrl: Boolean
        get() = stderr.lineSequence().any { it.startsWith("ERROR: Unsupported URL", ignoreCase = true) }
}

/**
 * Runs yt-dlp to resolve a page into formats (`-J`): nothing is downloaded by yt-dlp. XDM downloads the
 * formats with its own engine. No browser cookies are passed and the user's yt-dlp config is ignored,
 * so the output depends only on the page and the extra arguments set in the Video download dialog.
 */
object YtDlp {
    const val EXTRACTOR_ID = "yt-dlp"
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * [flat]: a playlist is listed (`--flat-playlist`, no formats per entry), and a link to a video
     * inside a playlist gives the playlist. Otherwise only the one video is read (`--no-playlist`).
     */
    fun command(
        ytDlp: String, deno: String?, extraArgs: String, pageUrl: String, formatIds: List<String> = emptyList(),
        flat: Boolean = false,
    ): List<String> {
        val cmd = arrayListOf(ytDlp, "-J")
        if (flat) cmd.addAll(listOf("--flat-playlist", "--yes-playlist")) else cmd.add("--no-playlist")
        cmd.addAll(listOf("--ignore-config", "--no-progress"))
        // The deno from XDM's tools folder is not on PATH: name it. A system one is found by yt-dlp itself.
        deno?.let { cmd.add("--js-runtimes"); cmd.add("deno:$it") }
        if (formatIds.isNotEmpty()) {
            cmd.add("-f"); cmd.add(formatIds.joinToString("+"))
        }
        cmd.addAll(PostDownloadCommand.tokenize(extraArgs))
        // A pasted "URL" starting with '-' must not be read as an option.
        cmd.add("--")
        cmd.add(pageUrl)
        return cmd
    }

    /**
     * Resolves [pageUrl]. Blocking; [cancelled] or [processRef] stops it. Throws [YtDlpException] with
     * yt-dlp's error text on failure.
     */
    /**
     * Resolves [pageUrl]. Blocking; [cancelled] or [processRef] stops it. Throws [YtDlpException] with
     * yt-dlp's error text on failure. [playlistFirst]: a playlist answer gives its first entry (the
     * main dialog), otherwise it is an error (a playlist entry that is itself a playlist).
     */
    fun resolve(
        pageUrl: String, cancelled: AtomicBoolean, formatIds: List<String> = emptyList(),
        processRef: AtomicReference<Process?> = AtomicReference(), playlistFirst: Boolean = true, spool: File? = null,
    ): YtInfo {
        val body = runYtDlp(pageUrl, cancelled, processRef, formatIds, flat = false)
        return parse(body, playlistFirst).withRaw(body, spool)
    }

    /**
     * Reads [pageUrl] as a playlist or as one video: one yt-dlp run with `--flat-playlist`, which
     * lists a playlist without looking its entries up and reads a single video in full.
     */
    fun probe(
        pageUrl: String, cancelled: AtomicBoolean, processRef: AtomicReference<Process?> = AtomicReference(), spool: File? = null,
    ): YtProbe {
        val body = runYtDlp(pageUrl, cancelled, processRef, emptyList(), flat = true)
        return parsePlaylist(body)?.let { YtProbe.Playlist(it) } ?: YtProbe.Video(parse(body).withRaw(body, spool))
    }

    /** Writes [body] to [spool] for [YtInfo.rawFile], when it is a video's read; a failed write only loses the subtitles. */
    private fun YtInfo.withRaw(body: String, spool: File?): YtInfo {
        if (spool == null || subtitles.isEmpty()) return this
        return try {
            spool.parentFile?.mkdirs()
            spool.writeText(body)
            copy(rawFile = spool)
        } catch (e: Exception) {
            Logger.error("ytdlp", "Couldn't keep the read in $spool", e)
            this
        }
    }

    /**
     * Saves one subtitle with yt-dlp into [outDir] (empty, its own): from the stored read [infoJson]
     * when there is one (no new page read; its links may have expired), then once from [pageUrl] if
     * that gives nothing. Returns the file yt-dlp wrote. Blocking; [cancelled] stops it.
     */
    fun saveSubtitle(
        infoJson: File?, pageUrl: String, key: String, auto: Boolean, format: String, outDir: File,
        cancelled: AtomicBoolean, processRef: AtomicReference<Process?> = AtomicReference(),
    ): File {
        val ytDlp = ExternalTools.find(ExternalTool.YT_DLP) ?: throw YtDlpException("yt-dlp not found")
        val deno = ExternalTools.find(ExternalTool.DENO)?.takeIf { it.origin != ToolOrigin.SYSTEM }?.path
        val extra = AppContext.config.ytDlpExtraArgs
        // The stored read first, then the page: null stands for the page.
        val sources: List<File?> = listOfNotNull(infoJson?.takeIf { it.isFile }) + listOf(null)
        var failure: YtDlpException? = null
        for (info in sources) {
            if (cancelled.get()) throw YtDlpException("cancelled")
            outDir.listFiles()?.forEach { it.deleteRecursively() }
            val cmd = subtitleCommand(ytDlp.path, deno, extra, info, pageUrl, key, auto, format, outDir)
            Logger.info("ytdlp", "Saving subtitle $key${if (auto) " (auto)" else ""} ${if (info != null) "from the stored read" else "from the page"}")
            val lock = ToolInstaller.inUse.readLock()
            lock.lock()
            try {
                run(cmd, cancelled, processRef, TIMEOUT_MS)
                subtitleFile(outDir)?.let { return it }
                failure = YtDlpException("yt-dlp saved no subtitle $key")
            } catch (e: YtDlpException) {
                if (cancelled.get()) throw e
                failure = e
            } finally {
                lock.unlock()
            }
        }
        throw failure ?: YtDlpException("yt-dlp saved no subtitle $key")
    }

    /** The one file a subtitle run wrote, ignoring yt-dlp's leftovers (`.part`, `.ytdl`). */
    internal fun subtitleFile(outDir: File): File? = outDir.listFiles()
        ?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
        ?.maxByOrNull { it.length() }

    /**
     * yt-dlp writing one subtitle and nothing else: [key] matched exactly (`--sub-langs` takes regular
     * expressions), [auto] picks the automatic list, [format] the wanted formats (`srt/vtt/best`). From
     * [infoJson] (`--load-info-json`) when given, otherwise from [pageUrl].
     */
    fun subtitleCommand(
        ytDlp: String, deno: String?, extraArgs: String, infoJson: File?, pageUrl: String, key: String, auto: Boolean,
        format: String, outDir: File,
    ): List<String> {
        val cmd = arrayListOf(ytDlp, "--ignore-config", "--no-progress", "--no-playlist")
        deno?.let { cmd.add("--js-runtimes"); cmd.add("deno:$it") }
        cmd.add("--skip-download")
        if (auto) cmd.addAll(listOf("--write-auto-subs", "--no-write-subs")) else cmd.addAll(listOf("--write-subs", "--no-write-auto-subs"))
        cmd.addAll(listOf("--sub-langs", subLangPattern(key), "--sub-format", format))
        cmd.addAll(listOf("-P", outDir.absolutePath, "-o", "sub.%(ext)s"))
        cmd.addAll(PostDownloadCommand.tokenize(extraArgs))
        if (infoJson != null) {
            cmd.add("--load-info-json"); cmd.add(infoJson.absolutePath)
        } else {
            cmd.add("--")
            cmd.add(pageUrl)
        }
        return cmd
    }

    /** [key] as a `--sub-langs` pattern matching only itself (and never `all` or a `-` exclusion). */
    internal fun subLangPattern(key: String): String = buildString {
        key.forEach { if (it in SUB_LANG_SPECIAL) append('\\'); append(it) }
    }.let { if (it == "all") "[a]ll" else it }

    private const val SUB_LANG_SPECIAL = "\\.^$*+?()[]{}|-,"

    private fun runYtDlp(
        pageUrl: String, cancelled: AtomicBoolean, processRef: AtomicReference<Process?>, formatIds: List<String>, flat: Boolean,
    ): String {
        val ytDlp = ExternalTools.find(ExternalTool.YT_DLP) ?: throw YtDlpException("yt-dlp not found")
        val deno = ExternalTools.find(ExternalTool.DENO)?.takeIf { it.origin != ToolOrigin.SYSTEM }?.path
        val cmd = command(ytDlp.path, deno, AppContext.config.ytDlpExtraArgs, pageUrl, formatIds, flat)
        Logger.info("ytdlp", "Running ${cmd.dropLast(1)} <url>")
        val lock = ToolInstaller.inUse.readLock()
        lock.lock()
        try {
            // Listing a long playlist (thousands of entries) takes longer than reading one video.
            return run(cmd, cancelled, processRef, if (flat) FLAT_TIMEOUT_MS else TIMEOUT_MS)
        } finally {
            lock.unlock()
        }
    }

    private fun run(cmd: List<String>, cancelled: AtomicBoolean, processRef: AtomicReference<Process?>, timeoutMs: Long): String {
        val process = ProcessBuilder(cmd).start()
        processRef.set(process)
        process.outputStream.close()
        val stderr = StringBuilder()
        val errReader = Thread({
            runCatching { process.errorStream.bufferedReader().forEachLine { synchronized(stderr) { stderr.appendLine(it) } } }
        }, "yt-dlp-stderr").apply { isDaemon = true; start() }
        val stdout = AtomicReference<String>("")
        val outReader = Thread({
            runCatching { stdout.set(process.inputStream.bufferedReader().readText()) }
        }, "yt-dlp-stdout").apply { isDaemon = true; start() }
        val deadline = System.currentTimeMillis() + timeoutMs
        try {
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                if (cancelled.get()) throw YtDlpException("cancelled")
                if (System.currentTimeMillis() > deadline) throw YtDlpException("yt-dlp took too long")
            }
            outReader.join(5000)
            errReader.join(2000)
        } finally {
            if (process.isAlive) process.destroyForcibly()
            processRef.set(null)
        }
        val err = synchronized(stderr) { stderr.toString() }
        if (process.exitValue() != 0) {
            Logger.info("ytdlp", "yt-dlp exited ${process.exitValue()}: ${err.trim().take(2000)}")
            throw YtDlpException("yt-dlp exited ${process.exitValue()}", err)
        }
        return stdout.get()
    }

    private const val TIMEOUT_MS = 120_000L
    private const val FLAT_TIMEOUT_MS = 300_000L

    private fun root(body: String): JsonObject = runCatching { json.parseToJsonElement(body) as JsonObject }
        .getOrElse { throw YtDlpException("yt-dlp gave no usable output") }

    /**
     * `yt-dlp -J` output. A playlist (`--no-playlist` should prevent it) uses its first entry when
     * [playlistFirst], and is an error otherwise.
     */
    fun parse(body: String, playlistFirst: Boolean = true): YtInfo {
        val root = root(body)
        val o = if (root.str("_type") == "playlist") {
            if (!playlistFirst) throw YtDlpException("This entry is a playlist")
            (root["entries"] as? JsonArray)?.firstOrNull() as? JsonObject ?: throw YtDlpException("The playlist is empty")
        } else root
        val formats = (o["formats"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(::format) }
            // A page with one file has no formats list: the info itself is the format.
            ?: listOfNotNull(format(o))
        return YtInfo(
            title = o.str("title") ?: o.str("id") ?: "video",
            webpageUrl = o.str("webpage_url") ?: o.str("original_url") ?: "",
            extractor = o.str("extractor_key") ?: o.str("extractor"),
            duration = o.dbl("duration"),
            // Live streams (and ones about to start, or just ended and still being processed) are not
            // supported: they have no fixed length to download in pieces.
            isLive = o.bool("is_live") == true || o.str("live_status") in LIVE,
            formats = formats,
            subtitles = subtitles(o["subtitles"], auto = false) + subtitles(o["automatic_captions"], auto = true),
        )
    }

    /**
     * `yt-dlp -J --flat-playlist` output as a playlist, or null when it is a single video. Entries
     * keep the playlist's order; an entry that is itself a playlist (a channel's tabs) is listed but
     * not downloadable here.
     */
    fun parsePlaylist(body: String): YtPlaylist? {
        val root = root(body)
        if (root.str("_type") != "playlist") return null
        val entries = (root["entries"] as? JsonArray).orEmpty().mapIndexedNotNull { i, e ->
            val o = e as? JsonObject ?: return@mapIndexedNotNull null
            val url = listOfNotNull(o.str("url"), o.str("webpage_url"), o.str("original_url"))
                .firstOrNull { it.startsWith("http://", true) || it.startsWith("https://", true) }
            val unavailable = when {
                o.str("_type") == "playlist" || o["entries"] != null -> YtPlaylistEntry.Unavailable.PLAYLIST
                url == null -> YtPlaylistEntry.Unavailable.NO_LINK
                o.str("availability") in RESTRICTED -> YtPlaylistEntry.Unavailable.RESTRICTED
                o.bool("is_live") == true || o.str("live_status") in LIVE -> YtPlaylistEntry.Unavailable.LIVE
                else -> null
            }
            YtPlaylistEntry(
                index = i + 1,
                id = o.str("id"),
                url = url,
                title = o.str("title") ?: o.str("id") ?: url ?: "video",
                duration = o.dbl("duration"),
                unavailable = unavailable,
            )
        }
        return YtPlaylist(
            title = root.str("title") ?: root.str("id") ?: "playlist",
            webpageUrl = root.str("webpage_url") ?: root.str("original_url") ?: "",
            entries = entries,
        )
    }

    /** `subtitles` / `automatic_captions`: language key to its formats. Live chat replays are not subtitles. */
    private fun subtitles(e: kotlinx.serialization.json.JsonElement?, auto: Boolean): List<YtSubtitle> {
        val map = e as? JsonObject ?: return emptyList()
        return map.mapNotNull { (key, value) ->
            if (key == "live_chat" || key.isBlank()) return@mapNotNull null
            val formats = (value as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
            val exts = formats.mapNotNull { it.str("ext") }.distinct()
            if (exts.isEmpty()) return@mapNotNull null
            YtSubtitle(key, formats.firstNotNullOfOrNull { it.str("name") }, auto, exts)
        }
    }

    private val RESTRICTED = setOf("subscriber_only", "premium_only", "needs_auth")
    private val LIVE = setOf("is_live", "is_upcoming", "post_live")

    private fun format(f: JsonObject): YtFormat? {
        val id = f.str("format_id") ?: return null
        val headers = (f["http_headers"] as? JsonObject)?.mapNotNull { (k, v) ->
            (v as? JsonPrimitive)?.contentOrNull?.let { k to it }
        }?.toMap().orEmpty()
        val fragments = (f["fragments"] as? JsonArray)?.mapNotNull { e ->
            val fo = e as? JsonObject ?: return@mapNotNull null
            YtFragment(fo.str("url"), fo.str("path"), fo.dbl("duration")).takeIf { it.url != null || it.path != null }
        }.orEmpty()
        return YtFormat(
            id = id,
            protocol = f.str("protocol") ?: "https",
            url = f.str("url"),
            manifestUrl = f.str("manifest_url"),
            fragmentBaseUrl = f.str("fragment_base_url"),
            fragments = fragments,
            headers = headers,
            cookies = f.str("cookies"),
            fileSize = f.lng("filesize"),
            fileSizeApprox = f.lng("filesize_approx"),
            vcodec = f.str("vcodec"),
            acodec = f.str("acodec"),
            width = f.lng("width")?.toInt(),
            height = f.lng("height")?.toInt(),
            fps = f.dbl("fps"),
            tbr = f.dbl("tbr"),
            abr = f.dbl("abr"),
            ext = f.str("ext"),
            hasDrm = f.bool("has_drm") == true,
            chunkSize = (f["downloader_options"] as? JsonObject)?.lng("http_chunk_size"),
            formatNote = f.str("format_note"),
        )
    }

    private fun JsonObject.prim(key: String): JsonPrimitive? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }
    private fun JsonObject.str(key: String): String? = prim(key)?.contentOrNull
    private fun JsonObject.lng(key: String): Long? = prim(key)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }
    private fun JsonObject.dbl(key: String): Double? = prim(key)?.doubleOrNull
    private fun JsonObject.bool(key: String): Boolean? = prim(key)?.booleanOrNull
}

private val cookieAttributes = setOf("domain", "path", "secure", "expires", "version", "max-age", "httponly", "samesite")

/**
 * yt-dlp's `cookies` field is a Set-Cookie-like list already limited to the format's URL:
 * `a=1; Domain=.x.com; Path=/; Secure; b=2; …`. The Cookie header is the name=value pairs alone.
 */
internal fun cookieHeaderOf(cookies: String): String? = cookies.split(';')
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .filter { part ->
        val name = part.substringBefore('=').trim().lowercase()
        part.contains('=') && name !in cookieAttributes
    }
    .joinToString("; ")
    .ifEmpty { null }
