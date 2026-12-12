// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.capture

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xdm.core.*
import xdm.core.downloaders.DashDownloadTaskInfo
import xdm.core.downloaders.HlsDownloadTaskInfo
import xdm.core.downloaders.SubtitleTrack
import xdm.core.downloaders.HttpDownloadTaskInfo
import xdm.core.downloaders.web.streaming.manifest.dash.DashSegment
import xdm.core.downloaders.web.streaming.manifest.dash.MpdEntry
import xdm.core.downloaders.web.streaming.manifest.dash.Representation
import xdm.core.downloaders.web.streaming.manifest.dash.XlinkResolver
import xdm.core.downloaders.web.streaming.manifest.dash.parseMpdManifest
import xdm.core.downloaders.web.streaming.manifest.hls.HlsMasterPlaylist
import xdm.core.downloaders.web.streaming.manifest.hls.HlsParser
import xdm.core.downloaders.web.streaming.manifest.hls.HlsPlaylist
import xdm.core.downloaders.web.streaming.manifest.hls.getInfoString
import xdm.core.downloaders.web.streaming.manifest.hls.singleFileHttpUrl
import xdm.core.media.Mp4InitProbe
import xdm.core.media.preview.Mp4PreviewReader
import xdm.core.media.muxer.MuxContainer
import xdm.core.network.http.*
import xdm.core.network.http.impl.*
import xdm.core.util.*
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.*
import java.security.MessageDigest
import java.util.*
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean


object VideoHelper {
    /** Everything the manifest client is built from; a change to any part rebuilds it. */
    private data class ClientKey(
        val proxy: java.net.Proxy?,
        val certTrust: CertTrust?,
        val proxyUser: String,
        val proxyPass: String,
    )

    private var cachedClient: PoolingHttpClient? = null
    private var cachedClientKey: ClientKey? = null

    /**
     * Manifest client, rebuilt when the proxy or certificate-check settings change so edits in
     * Settings apply without a restart. A replaced client is not closed (that would cancel in-flight
     * manifest fetches); OkHttp releases its idle threads and connections on its own.
     */
    private val httpClient: PoolingHttpClient
        @Synchronized get() {
            val config = CaptureContext.host.config
            val key = ClientKey(config.toProxy(), CaptureContext.host.insecureTrust(), config.proxyUser, config.proxyPass)
            cachedClient?.takeIf { key == cachedClientKey }?.let { return it }
            return HttpClientImpl(
                5, key.proxy, key.certTrust,
                proxyUser = key.proxyUser, proxyPassword = key.proxyPass,
                // Proxy only: a manifest fetched in the background must not pop up a server login.
                auth = CaptureContext.host.httpAuth,
            ).also {
                cachedClient = it
                cachedClientKey = key
            }
        }
    private val hslExt = listOf("mpegurl", ".m3u8", "m3u8")

    /** Path extensions taken as a plain media file when the Content-Type does not say what it is. */
    private val plainMediaExts = setOf(
        "mp4", "m4v", "m4a", "mkv", "mov", "3gp", "avi", "divx", "wmv", "mpg", "mpeg", "flv",
        "ogv", "ogg", "oga", "opus", "mp3", "aac", "wav", "flac"
    )

    /**
     * What has been seen recently. These used to be plain sets that only ever grew: a tab that once
     * showed an m3u8 suppressed plain videos in it forever, even after navigating elsewhere, and the
     * fragment and referer sets held every URL of the session. They are now bounded, least-recently-
     * used maps, and the tab map remembers which page the manifest was on, so a tab that navigates
     * starts fresh.
     */
    private const val MAX_TRACKED_TABS = 64
    private const val MAX_TRACKED_URLS = 512

    /** Media playlists loaded for exact sizes of a byte-range master, besides the first. */
    private const val MAX_SIZED_VARIANTS = 12

    /** Tab id -> the page URL that was showing an HLS/DASH manifest ("" when the page URL is unknown). */
    private val m3u8MpdTabs = lruMap<String, String>(MAX_TRACKED_TABS)
    private val suspectedMp4Fragments = lruMap<String, Boolean>(MAX_TRACKED_URLS)
    private val referersToSkip = lruMap<Long, Boolean>(MAX_TRACKED_URLS)

    /**
     * A player re-requests the same manifest (retries, live playlist refreshes), and each request
     * makes XDM fetch it again. Against CDNs that rate-limit or use-limit a signed URL, those
     * replays are what earns the 410, so the user can opt in to fetching each one only once per
     * window. Only the key and a timestamp are kept, never the manifest body.
     */
    private const val MANIFEST_REFETCH_WINDOW_MS = 30_000L

    /** (tab id, manifest URL) -> when XDM last fetched it for that tab. */
    private val recentManifests = lruMap<Pair<String?, String>, Long>(MAX_TRACKED_URLS)

    /** Media playlist text the browser sent with a capture, for the download to use instead of a fetch. */
    private val playlistTexts = PlaylistTextCache()

    /**
     * The captured text of each of [urls] (media playlists of a stream found in tab [tabId]) that the
     * browser sent, keyed by the URL as given. A download uses it when the playlist link works only once.
     */
    fun capturedPlaylists(tabId: String?, urls: Collection<String>): Map<String, ByteArray> =
        playlistTexts.get(tabId, urls)

    /** Access-ordered map that drops its least recently used entry past [max]. */
    private fun <K, V> lruMap(max: Int): MutableMap<K, V> = Collections.synchronizedMap(
        object : LinkedHashMap<K, V>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>): Boolean = size > max
        }
    )

    /**
     * Manifest fetching and parsing. Every media message used to start its own thread, so a page
     * full of streams could start an unbounded number of them; this is a small pool with a bounded
     * queue that drops work rather than piling it up. Idle threads go away on their own.
     */
    private val mediaExecutor = ThreadPoolExecutor(
        2, 2, 30L, TimeUnit.SECONDS, LinkedBlockingQueue(64),
        { r -> Thread(r, "media-detect").apply { isDaemon = true } },
        RejectedExecutionHandler { _, _ -> Logger.info("XDM", "Media detection is busy, ignoring manifest") }
    ).apply { allowCoreThreadTimeOut(true) }

    /** What [loadHls] / [loadDash] found: the choices the stream-download dialog offers. */
    sealed interface LoadedManifest {
        val url: String

        /**
         * An HLS master playlist: every (variant, audio rendition) pair, as the browser path gets them.
         * [media] holds the variants' media playlists that were loaded for their duration and size.
         */
        data class HlsMaster(
            override val url: String, val entries: List<HlsMasterPlaylist>, val media: Map<String, HlsMediaInfo> = emptyMap(),
        ) : LoadedManifest

        /** An HLS media playlist, downloaded as it is. */
        data class HlsMedia(override val url: String, val playlist: HlsPlaylist) : LoadedManifest

        /** A DASH manifest: every (video, audio) pair, or the single streams. */
        data class Dash(override val url: String, val entries: List<MpdEntry>) : LoadedManifest
    }

    /** Why a playlist the user entered could not be loaded, in words for the dialog's status line. */
    class ManifestLoadException(message: String) : Exception(message)

    /**
     * Fetches and parses an HLS playlist the user entered (Stream download dialog), with the same
     * client and parser as captured streams. Blocking; throws [ManifestLoadException].
     * Headless mode passes its own [client], since it has no app config to build this one from.
     */
    fun loadHls(
        url: String, headers: HeaderMap, cookie: String?, cancelled: AtomicBoolean, client: PoolingHttpClient = httpClient,
    ): LoadedManifest {
        val lines = fetchManifest(client, url, withAccept(headers), cookie, cancelled).toString(Charsets.UTF_8).lines()
        if (HlsParser.isMasterPlaylist(lines.iterator())) {
            val entries = HlsParser.parseMasterPlaylist(lines.iterator(), url).getOrNull()
            if (entries.isNullOrEmpty()) throw ManifestLoadException("No playable variant in the master playlist")
            return LoadedManifest.HlsMaster(url, entries, loadVariantInfo(client, entries, headers, cookie, cancelled))
        }
        val playlist = HlsParser.parseMediaSegments(lines.iterator(), url).getOrNull()
        if (playlist == null || playlist.mediaSegments.isEmpty()) throw ManifestLoadException("Not an HLS playlist")
        return LoadedManifest.HlsMedia(url, playlist)
    }

    /**
     * The media playlists a master's sizes need, with no player around to load them: the first
     * variant's gives every variant its duration. Only when it is sized by byte ranges throughout are
     * the others loaded too (at most [MAX_SIZED_VARIANTS]), each for its exact size. A playlist that
     * fails to load just leaves its sizes unknown.
     */
    private fun loadVariantInfo(
        client: PoolingHttpClient, entries: List<HlsMasterPlaylist>, headers: HeaderMap, cookie: String?, cancelled: AtomicBoolean,
    ): Map<String, HlsMediaInfo> {
        val urls = entries.flatMapTo(LinkedHashSet()) { listOfNotNull(it.videoPlaylist?.toString(), it.audioPlaylist?.toString()) }
        val result = LinkedHashMap<String, HlsMediaInfo>()
        fun load(url: String): HlsMediaInfo? = runCatching {
            val lines = fetchManifest(client, url, withAccept(headers), cookie, cancelled).toString(Charsets.UTF_8).lines()
            HlsParser.parseMediaSegments(lines.iterator(), url).getOrNull()?.let { HlsMediaInfo.of(it) }
        }.onFailure { Logger.info("XDM", "Variant playlist for the size not loaded: $url (${it.message})") }.getOrNull()
        val first = urls.firstOrNull() ?: return result
        val info = load(first) ?: return result
        result[first] = info
        if (info.exactBytes != null && !info.live) {
            for (url in urls.drop(1).take(MAX_SIZED_VARIANTS)) {
                if (cancelled.get()) break
                load(url)?.let { result[url] = it }
            }
        }
        return result
    }

    /** Like [loadHls], for a DASH manifest. */
    fun loadDash(
        url: String, headers: HeaderMap, cookie: String?, cancelled: AtomicBoolean, client: PoolingHttpClient = httpClient,
    ): LoadedManifest.Dash {
        val withAccept = withAccept(headers)
        val bytes = fetchManifest(client, url, withAccept, cookie, cancelled)
        val entries = try {
            parseDash(url, bytes, withAccept, cookie, client)
        } catch (e: Exception) {
            throw ManifestLoadException("Not a DASH manifest (${e.message ?: e.javaClass.simpleName})")
        }
        if (entries.none { it.video != null || it.audio != null }) {
            throw ManifestLoadException("No playable stream in the manifest")
        }
        return LoadedManifest.Dash(url, entries)
    }

    private fun fetchManifest(
        client: PoolingHttpClient, url: String, headers: HeaderMap, cookie: String?, cancelled: AtomicBoolean,
    ): ByteArray {
        var failure: String? = null
        return ManifestUtils.downloadManifestBytes(
            client, url, headers, cookie, cancelled,
            onError = { failure = it.message ?: it.javaClass.simpleName },
            onHttpError = { failure = "HTTP $it" },
        ) ?: throw ManifestLoadException(failure ?: "No response")
    }

    /** Playlist requests carry an Accept header, as a browser's do; some CDNs refuse requests without one. */
    private fun withAccept(headers: HeaderMap): HeaderMap =
        if (headers.keys.any { it.equals("accept", ignoreCase = true) }) headers else headers + (ACCEPT to listOf("*/*"))

    /** Parses an MPD, resolving xlink remote elements (e.g. ad-insertion Periods) with the same headers and cookie. */
    private fun parseDash(
        url: String, bytes: ByteArray, headers: HeaderMap, cookie: String?, client: PoolingHttpClient = httpClient,
    ): List<MpdEntry> {
        val xlinkResolver = XlinkResolver { xlinkUrl ->
            ManifestUtils.downloadManifestBytes(client, xlinkUrl, headers, cookie, AtomicBoolean(false))
                ?.toString(Charsets.UTF_8)
        }
        return ByteArrayInputStream(bytes).use { parseMpdManifest(it, url, xlinkResolver) }
    }

    private fun isHLS(contentType: String?): Boolean = hslExt.any { StringUtils.containsIgnoreCase(contentType, it) }

    /** The URL of the folder [url] is in; null when it does not parse. */
    private fun folderOf(url: String): String? = url.toHttpUrlOrNull()?.resolve(".")?.toString()

    /**
     * What the request itself says, before any size or URL guessing: false for a declared segment
     * type (`video/iso.segment`, sent with fMP4 fragments), true when a media element loaded a
     * video itself ([resourceType] "media"), which is a whole file played progressively, however
     * short. Null when it says neither: an XHR/fetch feeding MediaSource, an older extension that
     * sends no type, or audio (a page's `new Audio("ding.mp3")` is "media" too) is left to the size
     * and URL heuristics.
     */
    internal fun requestVerdict(url: String, resourceType: String?, contentType: String?): Boolean? = when {
        StringUtils.containsIgnoreCase(contentType, "iso.segment") -> false
        !"media".equals(resourceType, ignoreCase = true) -> null
        isAudio(url, contentType) -> null
        else -> true
    }

    private fun isAudio(url: String, contentType: String?): Boolean =
        if (contentType != null) contentType.trimStart().startsWith("audio/", ignoreCase = true)
        else plainMediaExt(url) in audioExts

    private val audioExts = setOf("m4a", "oga", "opus", "mp3", "aac", "wav", "flac")

    private fun isHttpVideo(
        url: String, contentType: String?, size: Long?, tabId: String?, tabUrl: String?, resourceType: String?,
    ): Boolean {
        when (requestVerdict(url, resourceType, contentType)) {
            false -> return false
            true -> return !isExcludedHttpVideo(url, contentType)
            null -> {}
        }
        size?.let {
            if (size > 0 && size < CaptureContext.host.config.minVideoSize * 1024) {
                return false
            }
        }
        tabId?.let {
            // Only while the tab is still on the page the manifest came from.
            if (m3u8MpdTabs[it] == (tabUrl ?: "")) {
                return false
            }
        }
        if (StringUtils.containsIgnoreCase(url, "init.mp4")) {
            folderOf(url)?.let { suspectedMp4Fragments[it] = true }
            return false
        }
        if (folderOf(url)?.let { suspectedMp4Fragments.containsKey(it) } == true) {
            return false
        }
        return !isExcludedHttpVideo(url, contentType)
    }

    /** URLs and types never offered as a plain HTTP video: XDM's own ports, Facebook CDN, HDS/m4s fragments. */
    private fun isExcludedHttpVideo(url: String, contentType: String?): Boolean =
        (StringUtils.containsIgnoreCase(url, "http://127.0.0.1:9614") || StringUtils.containsIgnoreCase(
            url,
            "http://127.0.0.1:8597"
        ) || StringUtils.containsIgnoreCase(url, "fbcdn") || StringUtils.containsIgnoreCase(
            url,
            "abst"
        ) || StringUtils.containsIgnoreCase(url, "f4x") || StringUtils.containsIgnoreCase(
            contentType,
            "m4s"
        ) || StringUtils.containsIgnoreCase(contentType, "f4f"))

    /**
     * Forgets what was captured for a tab that has just started loading a new document. Without
     * this the tab stays marked as "a manifest came from here", so plain HTTP videos on the
     * reloaded/next page would keep being suppressed by [isHttpVideo].
     */
    fun onTabNavigated(tabId: String) {
        m3u8MpdTabs.remove(tabId)
        splitTracks.onTabNavigated(tabId)
        subtitles.onTabNavigated(tabId)
        // The tab's detected videos were just cleared, so a reload must be allowed to find them again.
        synchronized(recentManifests) { recentManifests.keys.removeIf { it.first == tabId } }
        synchronized(hlsMasters) { hlsMasters.keys.removeIf { it.first == tabId } }
        synchronized(recentHlsMedia) { recentHlsMedia.keys.removeIf { it.first == tabId } }
    }

    /**
     * True if this manifest should be fetched now; false if it was fetched for this tab moments ago.
     * Always true unless "Skip repeated playlist requests" is on in Advanced settings.
     */
    private fun claimManifestFetch(url: String, tabId: String?): Boolean {
        if (!CaptureContext.host.config.skipDuplicateManifests) {
            return true
        }
        val now = System.currentTimeMillis()
        synchronized(recentManifests) {
            val key = tabId to url
            val last = recentManifests[key]
            if (last != null && now - last < MANIFEST_REFETCH_WINDOW_MS) {
                return false
            }
            recentManifests[key] = now
            return true
        }
    }

    private fun isHLSUrl(url: String?): Boolean = StringUtils.containsIgnoreCase(url, "m3u8")

    private fun isDash(contentType: String?): Boolean = StringUtils.containsIgnoreCase(contentType, "dash")

    private fun isDashUrl(url: String?): Boolean = StringUtils.containsIgnoreCase(url, ".mpd")

    private fun plainMediaExt(url: String): String? =
        url.toHttpUrlOrNull()?.pathSegments?.last()
            ?.substringAfterLast('.', "")
            ?.lowercase()
            ?.takeIf { it in plainMediaExts }

    /**
     * Whether a response with no Content-Type is still worth a look: a manifest by its URL, or a
     * plain media file by its path extension whose Content-Length says it is at least [minBytes].
     * With neither a type nor a size (range probes, segments) there is too little to go on.
     */
    internal fun isUntypedMedia(url: String, contentLength: Long?, minBytes: Long): Boolean =
        isHLSUrl(url) || isDashUrl(url)
            || (plainMediaExt(url) != null && contentLength != null && contentLength >= minBytes)

    /**
     * Looks at one captured request. [manifestBody] is the HLS/DASH manifest text when the sender
     * already read it from the player's own response (the Android page script); it is then parsed
     * as is, so a manifest with a short-lived token is not fetched a second time. Without it the
     * manifest is fetched here, as for the desktop extension.
     */
    fun processMediaMessage(msg: ExtensionMessage, manifestBody: String? = null) {
        val responseHeaders =
            msg.responseHeaders?.map { entry -> entry.key to entry.value.map { it.value } }?.associate { it }
        val contentType = getHeader(CONTENT_TYPE, responseHeaders)
        // The whole file's size, also for a range request. A malformed value must not abort the message.
        val contentLength = getFileSize(responseHeaders)
        msg.url ?: return
        // A stand-alone subtitle file: its own entry in the list (see SubtitleDetector), never a video.
        if (MediaFilter.isSubtitle(msg.url, contentType)) {
            if (CaptureContext.host.config.detectSubtitles) subtitles.onMediaMessage(msg, manifestBody)
            return
        }
        // Facebook/Instagram/bilibili tracks: paired from their CDN requests (see SplitTrackDetector).
        if (splitTracks.onMediaMessage(msg, CoreUtils::uniqueId)) {
            return
        }
        // A file a media element loaded itself needs no minimum size; the path extension still has to say media.
        val untypedMin = if (requestVerdict(msg.url, msg.resourceType, null) == true) 0L else CaptureContext.host.config.minVideoSize * 1024
        if (contentType == null && !isUntypedMedia(msg.url, contentLength, untypedMin)) {
            return
        }
        val dash = isDash(contentType) || isDashUrl(msg.url)
        if ((dash || isHLS(contentType) || isHLSUrl(msg.url)) && !claimManifestFetch(msg.url, msg.tabId)) {
            Logger.info("Manifest fetched moments ago, skipping: ${msg.url}")
            return
        }
        when {
            dash -> mediaExecutor.execute { processDashVideo(msg, manifestBody) }
            isHLS(contentType) || isHLSUrl(msg.url) -> mediaExecutor.execute { processHLSVideo(msg, manifestBody) }
            isHttpVideo(msg.url, contentType, contentLength, msg.tabId, msg.tabUrl, msg.resourceType) -> processHttpVideo(
                msg,
                contentType,
                contentLength ?: -1L
            )
        }
    }

    private val splitTracks = SplitTrackDetector(object : SplitTrackDetector.Env {
        override fun execute(task: () -> Unit) = mediaExecutor.execute(task)

        override fun probe(url: String, msg: ExtensionMessage): SplitTrackDetector.Probe? =
            probeHead(httpClient, url, msg.requestHeaders, msg.cookie)

        override fun offer(offer: SplitTrackDetector.Offer) = submitSplitTracks(offer)
    })

    private val subtitles = SubtitleDetector(object : SubtitleDetector.Env {
        override fun execute(task: () -> Unit) = mediaExecutor.execute(task)

        override fun fetch(url: String, msg: ExtensionMessage, maxBytes: Int): ByteArray? {
            val response = httpClient.getResponse(url, withAccept(msg.requestHeaders ?: emptyMap()), msg.cookie, null)
                .getOrNull() ?: return null
            response.use {
                if (response.statusCode !in 200..299) {
                    Logger.info("XDM", "Subtitle fetch got HTTP ${response.statusCode}: $url")
                    return null
                }
                return response.inputStream.use { it.readUpTo(maxBytes + 1) }
            }
        }

        override fun offer(subtitle: CapturedSubtitle) = CaptureContext.tracker.addSubtitle(subtitle)

        override fun relabel(tabId: String?, url: String, change: (CapturedSubtitle) -> CapturedSubtitle) =
            CaptureContext.tracker.relabelSubtitle(tabId, url, change)

        override fun saveText(text: String): java.io.File? {
            val dir = CaptureContext.host.capturedTextDir() ?: return null
            return runCatching {
                dir.mkdirs()
                java.io.File(dir, "${CoreUtils.uniqueId()}.txt").also { it.writeText(text, Charsets.UTF_8) }
            }.onFailure { Logger.error("XDM", "Couldn't keep a page subtitle in $dir", it) }.getOrNull()
        }
    })

    /** The subtitle tracks of a page's player (the extension's `/track`); see [SubtitleDetector.onPageTracks]. */
    fun processPageTracks(msg: PageTrackMessage) {
        if (CaptureContext.host.config.detectSubtitles) subtitles.onPageTracks(msg)
    }

    /** Head bytes read first; a `moov`/`sidx` reaching past them is fetched again in full, up to [MAX_HEAD_BYTES]. */
    private const val HEAD_PROBE_BYTES = 16 * 1024L
    private const val MAX_HEAD_BYTES = 2 * 1024 * 1024L
    /** Longest head a probe keeps for previews (see [SplitTrackDetector.Probe.head]). */
    private const val MAX_KEPT_HEAD_BYTES = 64 * 1024L
    private val CONTENT_RANGE_TOTAL = Regex("""/(\d+)\s*$""")

    /** Reads the head of a single-file fMP4 track: what it holds, how long and how big it is, and its sidx. */
    internal fun probeHead(
        client: PoolingHttpClient, url: String, headers: HeaderMap?, cookie: String?,
    ): SplitTrackDetector.Probe? {
        var want = HEAD_PROBE_BYTES
        for (attempt in 0..1) {
            val response = client.getResponse(url, headers, cookie, Range(0, want - 1)).getOrNull() ?: return null
            response.use {
                val total = when (response.statusCode) {
                    206 -> response.getHeader("Content-Range")
                        ?.let { CONTENT_RANGE_TOTAL.find(it)?.groupValues?.get(1)?.toLongOrNull() }
                    200 -> response.contentLength
                    else -> {
                        Logger.info("XDM", "Track probe got HTTP ${response.statusCode}: $url")
                        return null
                    }
                }
                val bytes = response.inputStream.use { it.readUpTo(want.toInt()) }
                val info = Mp4InitProbe.parse(bytes) ?: return null
                if (attempt == 0 && info.needBytes > want && info.needBytes <= MAX_HEAD_BYTES) {
                    want = info.needBytes
                } else {
                    // Keep the head up to the first fragment for previews; it is a few KB in these files.
                    val head = info.sidx?.firstOffset
                        ?.takeIf { it <= bytes.size && it <= MAX_KEPT_HEAD_BYTES }
                        ?.let { bytes.copyOf(it.toInt()) }
                    return SplitTrackDetector.Probe(info, total ?: info.sidx?.endOffset ?: return null, head)
                }
            }
        }
        return null
    }

    /**
     * Keyframes of a captured MP4 file at [url], progressive or fragmented with a `sidx`, for the
     * extension's preview. Read with the manifest client one range at a time (see [Mp4PreviewReader]),
     * never in parallel and never the whole file. A split track's head is already known from its
     * capture probe and its first keyframe follows it, so one frame of it takes a single read. Blocking; throws [IOException] (often
     * [Mp4PreviewReader.UnavailableException]).
     */
    fun loadPreview(url: String, headers: HeaderMap?, cookie: String?, frames: Int, timeoutMs: Long): Mp4PreviewReader.Preview {
        val client = httpClient
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        return Mp4PreviewReader(head = splitTracks.headOf(url)) { offset, length ->
            readRange(client, url, headers, cookie, offset, length)
        }.load(frames) { System.nanoTime() > deadline }
    }

    /** `[offset, offset + length)` of [url]; fewer bytes at the end of the file, none past it. */
    private fun readRange(
        client: PoolingHttpClient, url: String, headers: HeaderMap?, cookie: String?, offset: Long, length: Int,
    ): ByteArray {
        val response = client.getResponse(url, headers, cookie, Range(offset, offset + length - 1))
            .getOrElse { throw IOException(it.message ?: it.javaClass.simpleName, it) }
        response.use {
            when (response.statusCode) {
                206 -> {}
                // A server ignoring Range sends the whole file from the start: right for the head read,
                // wrong anywhere else. Closing the response drops the rest of the body.
                200 -> if (offset != 0L) throw Mp4PreviewReader.UnavailableException("the server does not serve byte ranges")
                416 -> return ByteArray(0)
                else -> throw IOException("HTTP ${response.statusCode}")
            }
            return response.inputStream.use { it.readUpTo(length) }
        }
    }

    /** What a 1-byte probe found: the type and the whole file's size, either possibly unknown. */
    class RangeProbe(val contentType: String?, val totalSize: Long?)

    /**
     * Asks for the first byte of [url] with the page's headers and cookie, for a file whose response
     * headers the caller could not see (a media element's own load in the Android browser). A 206
     * gives the size in `Content-Range`; a server that ignores `Range` answers 200 with the whole
     * file, whose `Content-Length` is read before the body is dropped. Null on an error status or a
     * network failure. Blocking.
     */
    fun probeRange(url: String, headers: HeaderMap?, cookie: String?): RangeProbe? {
        val response = httpClient.getResponse(url, headers, cookie, Range(0, 0)).getOrNull() ?: return null
        response.use {
            val total = when (response.statusCode) {
                206 -> response.getHeader("Content-Range")
                    ?.let { CONTENT_RANGE_TOTAL.find(it)?.groupValues?.get(1)?.toLongOrNull() }
                200 -> response.contentLength?.takeIf { it >= 0 }
                else -> {
                    Logger.info("XDM", "Range probe got HTTP ${response.statusCode}: $url")
                    return null
                }
            }
            return RangeProbe(response.getHeader("Content-Type"), total)
        }
    }

    /** Publishes a split-track pair as a DASH capture; the same [SplitTrackDetector.Offer.id] replaces an earlier one. */
    private fun submitSplitTracks(offer: SplitTrackDetector.Offer) {
        val msg = offer.msg
        val name = fileNameWithExt(msg, "mp4")
        val origin = msg.tabUrl ?: getHeader(REFERER, msg.requestHeaders)
        val dest = CaptureContext.host.destination(name, offer.video.url, origin)
        val info = splitTrackTask(
            offer.id, offer.video, offer.audio, name, origin, msg.requestHeaders, msg.cookie, dest.first, dest.second,
        ) ?: return
        val video = offer.video.probe
        val size = video.totalSize + offer.audio.probe.totalSize
        val quality = listOfNotNull(splitTrackQuality(offer.video), FormatHelper.formatSize(size.toDouble()))
            .joinToString(" ")
        CaptureContext.tracker.addVideoDash(
            listOf(
                Pair(
                    info, StreamingVideoDisplayInfo(
                        quality = quality,
                        size = size,
                        duration = video.info.durationSeconds.toLong(),
                        tabId = msg.tabId ?: "0",
                        tabUrl = msg.tabUrl,
                    )
                )
            )
        )
    }

    /**
     * A DASH download of a split-track pair, each track cut at its sidx (or whole without one). Null if
     * a URL does not parse. Used for captures and for the batch dialog's one-download-per-link mode.
     */
    fun splitTrackTask(
        id: Long, video: SplitTrackDetector.Track, audio: SplitTrackDetector.Track, fileName: String,
        origin: String?, headers: HeaderMap?, cookie: String?, categoryId: String?, targetFolder: String,
    ): DashDownloadTaskInfo? = DashDownloadTaskInfo(
        id = id,
        fileName = fileName,
        tempDir = CaptureContext.host.config.tempFolder,
        respectFileName = true,
        cookie = cookie,
        headers = headers,
        origin = origin,
        categoryId = categoryId,
        targetFolder = targetFolder,
        maxPiece = CaptureContext.host.config.maxSegments,
        authInfo = null,
        url = video.url,
        audioSegments = splitTrackSegments(audio) ?: return null,
        videoSegments = splitTrackSegments(video) ?: return null,
        audioMime = "audio/mp4",
        videoMime = "video/mp4",
    )

    /** "1080p VP9" for a video track, or null when it says neither. */
    fun splitTrackQuality(video: SplitTrackDetector.Track): String? = listOfNotNull(
        video.probe.info.height.takeIf { it > 0 }?.let { "${it}p" },
        codecName(video.probe.info.codec),
    ).joinToString(" ").ifEmpty { null }

    /** Reads the head of a split track for the batch dialog, with that batch's headers and cookie. */
    fun probeSplitTrack(url: String, headers: HeaderMap?, cookie: String?): SplitTrackDetector.Probe? =
        runCatching { probeHead(httpClient, url, headers, cookie) }
            .onFailure { Logger.error("XDM", "Track probe failed: $url", it) }.getOrNull()

    /** What the capture side knows of these tracks' videos: see [SplitTrackDetector.lookup]. */
    fun knownSplitTracks(trackKeys: Set<String>): Map<String, List<SplitTrackDetector.KnownTrack>> =
        splitTracks.lookup(trackKeys)

    /** The track as byte-range segments cut at its sidx, or as one whole-file segment without one. */
    private fun splitTrackSegments(track: SplitTrackDetector.Track): List<DashSegment>? {
        val uri = track.url.toHttpUrlOrNull() ?: return null
        val ranges = Mp4InitProbe.segmentRanges(track.probe.info, track.probe.totalSize)
            ?: return listOf(DashSegment(uri))
        return ranges.map { DashSegment(uri, it) }
    }

    private fun codecName(codec: String?): String? = when (codec) {
        "avc1", "avc3" -> "H.264"
        "hvc1", "hev1" -> "HEVC"
        "vp09" -> "VP9"
        "av01" -> "AV1"
        else -> codec
    }

    private fun processHttpVideo(msg: ExtensionMessage, type: String?, len: Long) {
        // A media element's own file is not a segment even when its page also loaded a manifest
        // (players offering HLS, DASH and progressive sources share the page as Referer).
        val wholeFile = requestVerdict(msg.url!!, msg.resourceType, type) == true
        processHttpVideo(msg, type, len, msg.url, wholeFile)
    }

    private fun processHttpVideo(
        msg: ExtensionMessage,
        type: String?,
        len: Long,
        url: String,
        ignoreFragment: Boolean
    ) {
        if (!ignoreFragment && isFragment(getHeader(REFERER, msg.requestHeaders))) {
            Logger.info("$url is fragment, ignoring")
            return
        }
        val pathExt = plainMediaExt(url)
        val ext = when {
            StringUtils.containsIgnoreCase(type, "video/mp4") -> "mp4"
            StringUtils.containsIgnoreCase(type, "video/x-flv") -> "flv"
            StringUtils.containsIgnoreCase(type, "video/webm") -> "mkv"
            StringUtils.containsIgnoreCase(type, "matroska") || StringUtils.containsIgnoreCase(type, "mkv") -> "mkv"
            type == "audio/mpeg" || StringUtils.containsIgnoreCase(type, "audio/mp3") -> "mp3"
            StringUtils.containsIgnoreCase(type, "audio/aac") || StringUtils.containsIgnoreCase(type, "audio/x-aac") -> "aac"
            StringUtils.containsIgnoreCase(type, "audio/mp4") -> "m4a"
            StringUtils.containsIgnoreCase(type, "audio/x-m4a") -> "m4a"
            StringUtils.containsIgnoreCase(type, "video/x-m4v") -> "m4v"
            StringUtils.containsIgnoreCase(type, "video/quicktime") -> "mov"
            StringUtils.containsIgnoreCase(type, "video/3gpp") -> "3gp"
            StringUtils.containsIgnoreCase(type, "video/x-msvideo") || StringUtils.containsIgnoreCase(type, "video/avi") -> "avi"
            StringUtils.containsIgnoreCase(type, "video/x-ms-wmv") -> "wmv"
            StringUtils.containsIgnoreCase(type, "divx") -> "divx"
            StringUtils.containsIgnoreCase(type, "video/mpeg") -> "mpg"
            StringUtils.containsIgnoreCase(type, "video/ogg") -> "ogv"
            StringUtils.containsIgnoreCase(type, "audio/ogg") -> "ogg"
            StringUtils.containsIgnoreCase(type, "audio/opus") -> "opus"
            StringUtils.containsIgnoreCase(type, "audio/webm") -> "webm"
            StringUtils.containsIgnoreCase(type, "flac") -> "flac"
            StringUtils.containsIgnoreCase(type, "audio/") && StringUtils.containsIgnoreCase(type, "wav") -> "wav"
            // Servers that send application/octet-stream (or nothing useful): trust the path's extension.
            pathExt != null -> pathExt
            StringUtils.containsIgnoreCase(url, ".mp4") -> "mp4"
            StringUtils.containsIgnoreCase(url, ".mkv") -> "mkv"
            StringUtils.containsIgnoreCase(url, ".ts") -> "ts"
            else -> {
                return
            }
        }
        submitHttpDownload(msg, url, ext, len)
    }

    /**
     * Registers a plain HTTP video download with the given output [ext]. Used both by the
     * content-type-guessing [processHttpVideo] and by the single-file HLS/DASH fast paths, which
     * pass a native container extension (via [plainDownloadExt]) because nothing is transmuxed.
     */
    private fun submitHttpDownload(msg: ExtensionMessage, url: String, ext: String, len: Long) {
        val respHeaders =
            msg.responseHeaders?.map { entry -> entry.key to entry.value.map { it.value } }?.associate { it }
        val name = fileNameWithExt(msg, ext)
        val dest = CaptureContext.host.destination(name, url, getHeader("Referer", msg.requestHeaders) ?: msg.tabUrl)
        val http = HttpDownloadTaskInfo(
            id = CoreUtils.uniqueId(),
            url = url,
            fileName = name,
            respectFileName = true,
            cookie = msg.cookie,
            headers = msg.requestHeaders,
            origin = getHeader("Referer", msg.requestHeaders),
            categoryId = dest.first,
            targetFolder = dest.second,
            maxPiece = CaptureContext.host.config.maxSegments,
            authInfo = null,
            knownFileSize = msg.fileSize ?: getFileSize(respHeaders)
        )

        CaptureContext.tracker.addVideoHttp(
            listOf(
                Pair(
                    http, StreamingVideoDisplayInfo(
                        quality = "[$ext] " + (if (len > 0) FormatHelper.formatSize(len.toDouble()) else ""),
                        size = len,
                        tabId = msg.tabId,
                        tabUrl = msg.tabUrl,
                    )
                )
            )
        )
    }

    private fun isFragment(referer: String?): Boolean {
        referer?.let {
            val hash = generate64BitHash(referer)
            if (referersToSkip.containsKey(hash)) {
                return true
            }
        }
        return false
    }

    private fun getFileName(msg: ExtensionMessage): String {
        // Ignore blank/whitespace-only candidates so an empty tab title does not
        // collapse into a hidden ".<ext>" file once the extension is appended.
        val candidate = listOf(msg.filename, msg.file, msg.tabTitle)
            .firstOrNull { !it.isNullOrBlank() }
            ?.trim()
            ?: FileUtils.getFileName(msg.url)
        return FileUtils.sanitizeFileName(candidate)!!
    }

    // Build "<name>.<ext>" without duplicating an extension the name already carries
    // (e.g. a tab title of "clip.mp4" would otherwise become "clip.mp4.mp4").
    private fun fileNameWithExt(msg: ExtensionMessage, ext: String): String {
        val name = getFileName(msg)
        return if (name.endsWith(".$ext", ignoreCase = true)) name else "$name.$ext"
    }

    private fun processDashVideo(msg: ExtensionMessage, manifestBody: String?) {
        Logger.info("Processing DASH manifest:  ${msg.url}")
        msg.url ?: return
        msg.tabId?.let { m3u8MpdTabs[it] = msg.tabUrl ?: "" }
        val headers = msg.requestHeaders ?: HashMap<String, List<String>>()
        getHeader(REFERER, headers)?.let { referersToSkip[generate64BitHash(it)] = true }
        val acceptHeaderAdded = headers.keys.any { StringUtils.equalsIgnoreCase(it, "accept") }
        if (!acceptHeaderAdded) {
            headers[ACCEPT] = mutableListOf("*/*")
        }
        val bytes = manifestBody?.toByteArray(Charsets.UTF_8) ?: ManifestUtils.downloadManifestBytes(
            httpClient, msg.url, headers, msg.cookie, AtomicBoolean(false)
        ) ?: return
        parseDashManifest(msg, msg.url, bytes, headers)
    }

    private fun parseDashManifest(
        msg: ExtensionMessage,
        url: String,
        bytes: ByteArray,
        headers: MutableMap<String, List<String>>,
    ) {
        val entries = parseDash(url, bytes, headers, msg.cookie)
        if (entries.isEmpty()) {
            Logger.info("Unable to parse manifest")
            return
        }
        for (plc in entries) {
            val video = plc.video
            val audio = plc.audio
            if (video != null && audio != null) {
                val fileExt = MuxContainer.forStreams(video.mimeType, audio.mimeType, codecs = listOf(video.codec, audio.codec))
                val name = fileNameWithExt(msg, fileExt)
                val dest = CaptureContext.host.destination(name, url, msg.tabUrl ?: getHeader(REFERER, msg.requestHeaders))
                val dashDownloadTaskInfo = DashDownloadTaskInfo(
                    id = CoreUtils.uniqueId(),
                    fileName = name,
                    tempDir = CaptureContext.host.config.tempFolder,
                    respectFileName = true,
                    cookie = msg.cookie,
                    headers = msg.requestHeaders,
                    // The page the manifest was found on, so "Refresh link" has somewhere to go.
                    origin = msg.tabUrl ?: getHeader(REFERER, msg.requestHeaders),
                    categoryId = dest.first,
                    targetFolder = dest.second,
                    maxPiece = CaptureContext.host.config.maxSegments,
                    authInfo = null,
                    url = url,
                    audioSegments = audio.segments,
                    videoSegments = video.segments,
                    audioMime = audio.mimeType,
                    videoMime = video.mimeType,
                    subtitles = plc.subtitles,
                )

                CaptureContext.tracker.addVideoDash(
                    listOf(
                        Pair(
                            dashDownloadTaskInfo, StreamingVideoDisplayInfo(
                                quality = withSubtitles(getDashDisplayInfo(video, audio), plc.subtitles),
                                tabId = msg.tabId ?: "0",
                                tabUrl = msg.tabUrl,
                                height = video.height.takeIf { it > 0 },
                                streamSize = StreamSizes.dash(video, audio),
                                duration = (video.duration / 1000).takeIf { it > 0 },
                            )
                        )
                    )
                )
            } else {
                // A period with neither stream used to throw on the !! below.
                val single = video ?: audio ?: continue
                val mimeType = single.mimeType
                val segments = single.segments
                if (segments.isNotEmpty()) {
                    // Single-stream representation, downloaded whole with no mux: keep the native
                    // container from the MIME type (video/webm -> .webm, audio/mp4 -> .m4a, ...).
                    val segUrl = segments[0].toString()
                    submitHttpDownload(msg, segUrl, plainDownloadExt(mimeType, segUrl), -1)
                }
            }
        }
    }

    /**
     * Adds "· CC: English, English [CC]" to a quality line when the stream has subtitles, which the
     * download window offers. Past [MAX_LISTED_SUBTITLES] names the rest are counted: "… +4".
     */
    internal fun withSubtitles(quality: String?, tracks: List<SubtitleTrack>): String? {
        if (tracks.isEmpty()) return quality
        val names = tracks.map { subtitleTrackName(it) }.distinct()
        val shown = names.take(MAX_LISTED_SUBTITLES).joinToString(", ")
        val more = names.size - MAX_LISTED_SUBTITLES
        val cc = "CC: " + if (more > 0) "$shown +$more" else shown
        val base = quality?.trim().orEmpty()
        return if (base.isEmpty()) cc else "$base · $cc"
    }

    /**
     * The manifest's name for a subtitle track, else its language's name (in the JVM's language, as
     * the download window's list shows it), else the language tag itself.
     */
    internal fun subtitleTrackName(track: SubtitleTrack): String =
        track.name.trim().ifEmpty {
            val tag = track.language.trim()
            if (tag.isEmpty()) "?" else Locale.forLanguageTag(tag).displayName.ifBlank { tag }
        }

    /** Subtitle names a quality line lists before it only counts the rest. */
    private const val MAX_LISTED_SUBTITLES = 3

    private fun getDashDisplayInfo(video: Representation, audio: Representation): String {
        val res = if (video.height > 0) "${video.height}p" else ""
        val lng = if (audio.language != "und") audio.language else ""
        val bw = (video.bandwidth + audio.bandwidth) / 1024
        val bwStr = if (bw > 0) "$bw kbps" else ""
        return "$res $bwStr $lng"
    }

    private fun processHLSVideo(msg: ExtensionMessage, manifestBody: String?) {
        Logger.info("Downloading HLS manifest:  ${msg.url}")
        msg.url ?: return
        msg.tabId?.let { m3u8MpdTabs[it] = msg.tabUrl ?: "" }
        val headers = msg.requestHeaders ?: HashMap<String, List<String>>()
        getHeader(REFERER, headers)?.let { referersToSkip[generate64BitHash(it)] = true }
        val acceptHeaderAdded = headers.keys.any { StringUtils.equalsIgnoreCase(it, "accept") }
        if (!acceptHeaderAdded) {
            headers[ACCEPT] = mutableListOf("*/*")
        }
        // Read whole, once: the old `Files.lines` iterators over a temp file were never closed, which
        // leaked a file handle per parse and, on Windows, blocked the delete.
        val lines = (manifestBody ?: ManifestUtils.downloadManifestBytes(
            httpClient, msg.url, headers, msg.cookie, AtomicBoolean(false)
        )?.toString(Charsets.UTF_8))?.lines() ?: return
        if (HlsParser.isMasterPlaylist(lines.iterator())) {
            Logger.info("Master playlist found")
            val playlists: List<HlsMasterPlaylist> =
                HlsParser.parseMasterPlaylist(lines.iterator(), msg.url).getOrNull() ?: return
            Logger.info("Items in playlist: ${playlists.size}")
            val tab = msg.tabId ?: "0"
            val group = HlsMasterGroup()
            val items = ArrayList<Pair<HlsDownloadTaskInfo, StreamingVideoDisplayInfo>>()
            for (playlist in playlists) {
                val videoUrl = playlist.videoPlaylist?.toString()
                val audioUrl = playlist.audioPlaylist?.toString()
                if (videoUrl == null && audioUrl == null) {
                    Logger.info("Both audio video url missing")
                    continue
                }
                val audioOnly = videoUrl == null
                val primaryUrl = videoUrl ?: audioUrl!!
                val secondaryUrl = if (audioOnly) null else audioUrl
                val hlsSource = toHlsSource(
                    msg, secondaryUrl, primaryUrl, audioOnly, playlist.independent, playlist.subtitles
                )
                group.entries.add(HlsMasterGroup.Entry(hlsSource.id, playlist.attributes, primaryUrl, secondaryUrl))
                items.add(
                    Pair(
                        hlsSource, StreamingVideoDisplayInfo(
                            quality = withSubtitles(playlist.getInfoString(), playlist.subtitles),
                            tabId = tab,
                            tabUrl = msg.tabUrl,
                            height = playlist.attributes["RESOLUTION"]
                                ?.substringAfter('x', "")?.trim()?.toIntOrNull()?.takeIf { it > 0 },
                        )
                    )
                )
            }
            // A media playlist the player loaded before this master (rare) still counts.
            for (url in group.urls()) {
                recentHlsMedia[tab to url]?.let { group.loaded[url] = it }
            }
            val sizes = group.sizes()
            for ((source, display) in items) {
                sizes[source.id]?.let { (size, seconds) ->
                    display.streamSize = size
                    display.duration = seconds
                }
            }
            for (url in group.urls()) hlsMasters[tab to url] = group
            CaptureContext.tracker.addVideoHls(items)
        } else {
            Logger.info("Processing normal hls playlist")
            val playlist = HlsParser.parseMediaSegments(lines.iterator(), msg.url).getOrNull() ?: return
            if (playlist.mediaSegments.isEmpty()) {
                return
            }
            val tab = msg.tabId ?: "0"
            // The text, for the download: the link may not give it a second time.
            manifestBody?.let { playlistTexts.put(tab, msg.url, it) }
            val media = HlsMediaInfo.of(playlist)
            val mediaUrl = msg.url.toHttpUrlOrNull()?.toString() ?: msg.url
            recentHlsMedia[tab to mediaUrl] = media
            // The player loading a variant of a master captured in this tab: that gives the master's
            // entries their duration and size, and the variant is not listed a second time on its own.
            val sizedMaster = hlsMasters[tab to mediaUrl]?.let { sizeMasterEntries(it, mediaUrl, media) } ?: false
            // A single self-contained file addressed purely by byte ranges is just a plain media
            // file: fetch it whole with the (multi-connection, resumable) HTTP downloader instead of
            // pulling each range and transmuxing.
            playlist.singleFileHttpUrl()?.let { fileUrl ->
                // No mux happens, so keep the native container (MPEG-TS -> .ts, fMP4 -> .mp4, etc.).
                val ext = plainDownloadExt(null, fileUrl)
                Logger.info("Single-file byte-range HLS; downloading as plain HTTP ($ext): $fileUrl")
                submitHttpDownload(msg, fileUrl, ext, -1)
                return
            }
            if (sizedMaster) {
                Logger.info("Media playlist of a captured master, sized its entries: ${msg.url}")
                return
            }
            val hlsSource = toHlsSource(msg, null, msg.url, false, playlist.independent)
            CaptureContext.tracker.addVideoHls(
                listOf(
                    Pair(
                        hlsSource, StreamingVideoDisplayInfo(
                            tabId = tab,
                            tabUrl = msg.tabUrl,
                            streamSize = StreamSizes.hlsMedia(media),
                            duration = media.duration.toLong().takeIf { !media.live && it > 0 },
                        )
                    )
                )
            )
        }
    }


    /**
     * One captured master playlist's entries. A master has no duration of its own; its variants'
     * media playlists do, and the player loads one or more of them right after the master. Each one
     * that arrives is kept in [loaded], and the entries' sizes are worked out again from it.
     */
    private class HlsMasterGroup {
        /** [video] is the entry's (or an audio-only entry's only) media playlist, [audio] a separate rendition. */
        class Entry(val id: Long, val attrs: Map<String, String>, val video: String, val audio: String?)

        val entries = ArrayList<Entry>()

        /** Media playlists of this master loaded so far, by URL. Guarded by this group. */
        val loaded = HashMap<String, HlsMediaInfo>()

        fun urls(): Set<String> = entries.flatMapTo(LinkedHashSet()) { listOfNotNull(it.video, it.audio) }

        /**
         * Each entry's size and duration (seconds) from what is loaded; entries with neither are left
         * out. Variants share one timeline, so any finished playlist's duration serves them all.
         */
        fun sizes(): Map<Long, Pair<StreamSize?, Long?>> {
            val live = loaded.values.any { it.live }
            val duration = loaded.values.firstOrNull { !it.live && it.duration > 0 }?.duration
            val result = HashMap<Long, Pair<StreamSize?, Long?>>()
            for (e in entries) {
                val size = if (live) StreamSize.LIVE else StreamSizes.hlsVariant(
                    e.attrs, loaded[e.video], e.audio?.let { loaded[it] }, separateAudio = e.audio != null, duration,
                )
                val seconds = duration?.toLong()?.takeIf { !live && it > 0 }
                if (size != null || seconds != null) result[e.id] = size to seconds
            }
            return result
        }
    }

    /** (tab id, media playlist URL) -> the captured master it belongs to. */
    private val hlsMasters = lruMap<Pair<String, String>, HlsMasterGroup>(MAX_TRACKED_URLS)

    /** (tab id, media playlist URL) -> what it said, for a master that turns up after its variant. */
    private val recentHlsMedia = lruMap<Pair<String, String>, HlsMediaInfo>(MAX_TRACKED_URLS)

    /**
     * For the video dialog: a captured HLS master entry still without a size (the player never
     * loaded one of its variants) gets its media playlist loaded once, with the capture's headers
     * and cookie, and the separate audio's too when the video is sized by byte ranges. [done] gets
     * the updated display info on a background thread; it is not called when there is nothing to do.
     */
    fun sizeCapturedStream(videoId: Long, done: (StreamingVideoDisplayInfo) -> Unit) {
        val tracker = CaptureContext.tracker
        val task = tracker.getHlsVideo(videoId) ?: return
        val display = tracker.getDisplayInfo(videoId) ?: return
        if (display.streamSize != null) return
        val tab = display.tabId ?: "0"
        val group = hlsMasters[tab to task.url] ?: return
        mediaExecutor.execute {
            fun load(url: String): HlsMediaInfo? = runCatching {
                val bytes = ManifestUtils.downloadManifestBytes(
                    httpClient, url, withAccept(task.headers ?: HashMap()), task.cookie, AtomicBoolean(false)
                ) ?: return@runCatching null
                HlsParser.parseMediaSegments(bytes.toString(Charsets.UTF_8).lines().iterator(), url).getOrNull()
                    ?.let { HlsMediaInfo.of(it) }
            }.getOrNull()
            val video = load(task.url) ?: return@execute
            recentHlsMedia[tab to task.url] = video
            sizeMasterEntries(group, task.url, video)
            val audioUrl = task.audioUrl
            if (audioUrl != null && video.exactBytes != null) {
                load(audioUrl)?.let {
                    recentHlsMedia[tab to audioUrl] = it
                    sizeMasterEntries(group, audioUrl, it)
                }
            }
            tracker.getDisplayInfo(videoId)?.let(done)
        }
    }

    /** Records [media] for [group] and updates its entries. False when they are no longer captured. */
    private fun sizeMasterEntries(group: HlsMasterGroup, url: String, media: HlsMediaInfo): Boolean {
        val sizes = synchronized(group) {
            group.loaded[url] = media
            group.sizes()
        }
        val ids = group.entries.map { it.id }
        return CaptureContext.tracker.updateDisplay(ids) { id, display ->
            sizes[id]?.let { (size, seconds) ->
                display.streamSize = size
                display.duration = seconds
            }
        }
    }

    private fun generate64BitHash(input: String): Long {
        val md = MessageDigest.getInstance("SHA-1")
        val sha1HashBytes = md.digest(input.toByteArray())

        // Take the first 8 bytes (64 bits) of the SHA-1 hash
        // and convert them into a long.
        val buffer: ByteBuffer = ByteBuffer.wrap(sha1HashBytes)
        return buffer.getLong()
    }

    private fun toHlsSource(
        msg: ExtensionMessage,
        audioUrl: String?,
        videoUrl: String,
        audioOnly: Boolean,
        independent: Boolean,
        subtitles: List<SubtitleTrack> = emptyList(),
    ): HlsDownloadTaskInfo {
        val name = fileNameWithExt(msg, "mp4")
        val dest = CaptureContext.host.destination(name, videoUrl, msg.tabUrl ?: getHeader(REFERER, msg.requestHeaders))
        return HlsDownloadTaskInfo(
            id = CoreUtils.uniqueId(),
            fileName = name,
            tempDir = CaptureContext.host.config.tempFolder,
            respectFileName = true,
            cookie = msg.cookie,
            headers = msg.requestHeaders,
            // The page the manifest was found on, so "Refresh link" has somewhere to go.
            origin = msg.tabUrl ?: getHeader(REFERER, msg.requestHeaders),
            categoryId = dest.first,
            targetFolder = dest.second,
            maxPiece = CaptureContext.host.config.maxSegments,
            authInfo = null,
            url = videoUrl,
            audioUrl = audioUrl,
            audioOnly = audioOnly,
            independent,
            subtitles = subtitles,
        )
    }
}

/** Up to [max] bytes, fewer at the end of the stream. `InputStream.readNBytes` is Android 13+ only. */
private fun java.io.InputStream.readUpTo(max: Int): ByteArray {
    val buf = ByteArray(max)
    var n = 0
    while (n < max) {
        val r = read(buf, n, max - n)
        if (r < 0) break
        n += r
    }
    return if (n == max) buf else buf.copyOf(n)
}
