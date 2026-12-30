package xdm.integration


import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import xdm.app.AppContext
import xdm.app.GuiDownloadCli
import xdm.app.GuiDownloadUsageException
import xdm.app.I8N
import xdm.app.torrent.TorrentLaunch
import xdm.app.BatchRequest
import xdm.app.BatchRequestItem
import xdm.app.preview.PreviewServer
import xdm.app.update.UpdateChecker
import xdm.app.utils.Browser
import xdm.app.utils.GcScheduler
import xdm.capture.CaptureContext
import xdm.capture.CaptureHandler
import xdm.capture.ExtensionMessage
import xdm.capture.MediaFilter
import xdm.capture.PageTrackMessage
import xdm.core.util.*
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.*
import java.util.concurrent.ConcurrentHashMap

object BrowserIntegration {
    /** The port the extension talks to, and the process-wide lock on "being XDM" (see [acquire]). */
    const val PORT = 8597

    private const val LOOPBACK = "127.0.0.1"

    /** Loopback only, so these are generous. */
    private const val PROBE_CONNECT_TIMEOUT_MS = 500
    private const val PROBE_READ_TIMEOUT_MS = 1500

    /** Body limit for `/batch`; every other path gets [HttpParser.DEFAULT_MAX_BODY_BYTES]. */
    const val MAX_BATCH_BODY_BYTES = 64L * 1024 * 1024

    /**
     * Longest playlist text taken from a `/media` message; the extension sends at most 256K. A longer
     * one is ignored and the playlist fetched as before.
     */
    private const val MAX_MANIFEST_BODY_CHARS = 1024 * 1024

    private lateinit var server: HttpServer
    private var serverSocket: ServerSocket? = null
    /**
     * The one Json for the extension protocol. [ignoreUnknownKeys] so a newer extension may add
     * fields without breaking an older app, and [encodeDefaults] because the extension reads fields
     * whose Kotlin-side value happens to be the default (`bye`, `version`) - omitting those makes a
     * protocol message unreadable on the other side.
     */
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** This build's version, sent with every sync so the extension can ask for a newer XDM. */
    private val appVersion: String by lazy { UpdateChecker.loadConfig()?.currentVersion ?: "" }

    /** Browsers whose outdated extension this run has already told the user about. */
    private val reportedOutdatedExtensions: MutableSet<Browser> = Collections.newSetFromMap(ConcurrentHashMap())

    private val extensionOriginSchemes = listOf(
        "chrome-extension://",
        "moz-extension://",
        "extension://",
        "safari-web-extension://"
    )
    private val stateChangingPaths =
        setOf("/download", "/media", "/track", "/vid", "/batch", "/clear", "/clear-tab", "/tab-update", "/show", "/poll", "/preview")

    /** What [acquire] found when it tried to take ownership of [PORT]. */
    sealed interface Acquired {
        /** This process owns the port: it is the one XDM. Carry on starting up, then call [serve]. */
        object Primary : Acquired

        /** Another XDM already owns it and has been asked to show itself. This process should exit. */
        object AnotherInstance : Acquired

        /** Something that is not XDM holds the port. XDM cannot run; tell the user and exit. */
        object PortTaken : Acquired
    }

    /**
     * Takes ownership of the local port, which doubles as XDM's single-instance lock.
     *
     * The port is the lock because it is the one the OS releases on a crash - there is no stale
     * lock file to reason about - and because it is already the channel for handing work to the
     * instance that holds it. A second launch therefore does not fight for the port: it asks the
     * running XDM to show its window ([postShow]) and exits.
     *
     * A busy port is not assumed to be XDM: an unrelated process can be sitting on it, and in that
     * case XDM must say so rather than silently exit and look broken.
     */
    fun acquire(args: Array<String>, port: Int = PORT): Acquired {
        bind(port)?.let {
            serverSocket = it
            return Acquired.Primary
        }
        if (!looksLikeXdm(port)) {
            Logger.error("INTEGRATION", "Port $port is held by something that is not XDM")
            return Acquired.PortTaken
        }
        if (postShow(args, port)) {
            return Acquired.AnotherInstance
        }
        // The instance we just probed went away between the probe and the request, so the port may
        // be free again: one more try before giving up, otherwise this launch ends with no XDM at
        // all even though the user asked for one.
        Logger.info("INTEGRATION", "The running instance did not answer; retrying the bind")
        bind(port)?.let {
            serverSocket = it
            return Acquired.Primary
        }
        return if (looksLikeXdm(port)) Acquired.AnotherInstance else Acquired.PortTaken
    }

    /** Starts serving the socket taken by [acquire]. Call once the app's services are up. */
    fun serve() {
        val socket = serverSocket ?: throw IllegalStateException("serve() without a successful acquire()")
        server = HttpServer(socket, RequestFilter(socket.localPort), requestListener = ::handleRequest)
        server.start()
        // Release parked polls on the way out (quit, SIGTERM, exitProcess) so the extension is told
        // XDM is going away instead of having to infer it from the dropped connection.
        // EventChannel is loaded here, not first in the hook: if the jar was replaced while XDM ran
        // (a package upgrade), the hook could no longer load it and the polls stayed parked.
        val events = EventChannel
        Runtime.getRuntime().addShutdownHook(Thread {
            events.shutdown()
            server.stop()
        })
    }

    /** Binds the port, or returns null if someone else already holds it. */
    private fun bind(port: Int): ServerSocket? = runCatching {
        ServerSocket().apply { bind(InetSocketAddress(LOOPBACK, port)) }
    }.getOrNull()

    /**
     * Asks whoever holds the port whether they are XDM. Deliberately lenient about which fields it
     * finds: during an upgrade a new binary can meet a running older one whose `/sync` predates
     * some of them.
     */
    private fun looksLikeXdm(port: Int): Boolean = runCatching {
        val body = open("http://$LOOPBACK:$port/sync", port).run {
            requestMethod = "GET"
            if (responseCode != 200) return false
            inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        }
        listOf("\"instanceId\"", "\"enabled\"", "\"fileExts\"").any { it in body }
    }.getOrDefault(false)

    /**
     * Tells the running instance to come to the front. The arguments this launch was given travel
     * with it: a magnet link or .torrent file the OS opened XDM with arrives this way.
     */
    private fun postShow(args: Array<String>, port: Int): Boolean = runCatching {
        val payload = json.encodeToString(ShowRequest(args.toList())).toByteArray(StandardCharsets.UTF_8)
        open("http://$LOOPBACK:$port/show", port).run {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            outputStream.use { it.write(payload) }
            val code = responseCode
            runCatching { inputStream.use { it.readBytes() } }
            code == 200
        }
    }.getOrElse {
        Logger.info("INTEGRATION", "Could not reach the running instance: ${it.message}")
        false
    }

    /**
     * A connection to the running instance. [Proxy.NO_PROXY] matters: the user's configured proxy
     * must never be consulted for a loopback handoff between two XDM processes.
     */
    private fun open(url: String, port: Int): HttpURLConnection =
        (URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            connectTimeout = PROBE_CONNECT_TIMEOUT_MS
            readTimeout = PROBE_READ_TIMEOUT_MS
            useCaches = false
        }

    private fun handleRequest(context: RequestContext) {
        if (context.requestPath.startsWith(PreviewServer.PATH)) {
            PreviewServer.handle(context)
            return
        }
        // Every reply but the long poll's is the last one on its connection: the handler thread ends
        // with the response instead of parking in the keep-alive loop. The poll re-connects each time.
        // Requests refused by RequestFilter never get here: the server answers them before their body.
        context.keepAlive = false
        GcScheduler.noteIntegrationRequest()
        checkExtensionVersion(context)
        if (context.requestPath == "/poll") {
            onPollMessage(context)
            return
        }
        if (context.requestPath == "/preview") {
            onPreviewMessage(context)
            return
        }
        // A message that fails must still be answered: the extension takes a request without a reply
        // for XDM having gone away, and stops capturing until it finds XDM again.
        try {
            when (context.requestPath) {
                "/download" -> onDownloadMessage(context)
                "/batch" -> onBatchMessage(context)
                "/media" -> onMediaMessage(context)
                "/track" -> decodeBody<PageTrackMessage>(context)?.let { CaptureHandler.onPageTracks(it) }
                "/vid" -> onVideoDownloadMessage(context)
                "/clear" -> CaptureContext.tracker.clear()
                "/clear-tab" -> onClearTabMessage(context)
                "/tab-update" -> onTabUpdateMessage(context)
                "/show" -> onShowMessage(context)
            }
        } catch (e: Exception) {
            Logger.error("INTEGRATION", "Failed to handle ${context.requestPath}", e)
        }
        onSyncMessage(context)
    }

    /**
     * Asks the user, once per browser and run, to update an extension older than XDM expects.
     * Judged on `/sync` and `/poll` only: every extension version sends those, and current ones
     * always name themselves there. Other requests may come from extension pages that don't send
     * the version header (the popup's `/preview` in Chrome 3.5 / Firefox 1.1), and would make a
     * current extension look old.
     */
    private fun checkExtensionVersion(context: RequestContext) {
        if (context.requestPath != "/sync" && context.requestPath != "/poll") return
        val headers = context.requestHeaders
        val browser = ExtensionVersionCheck.outdatedBrowser(
            headers[ExtensionVersionCheck.HEADER]?.firstOrNull(),
            headers["Origin"]?.firstOrNull(),
            headers["User-Agent"]?.firstOrNull(),
        ) ?: return
        if (reportedOutdatedExtensions.add(browser)) {
            Logger.info("INTEGRATION", "Outdated ${browser.displayName} extension: ${headers[ExtensionVersionCheck.HEADER]?.firstOrNull() ?: "no version"}")
            AppContext.app.showExtensionUpdate(browser)
        }
    }

    /**
     * Blocks requests made by web pages, which share the extension's loopback address.
     *
     * - A page's requests carry its own `Origin` (`http(s)://...`, or `null` from sandboxed frames),
     *   so any `Origin` that isn't a browser-extension scheme is refused. Requests with no `Origin`
     *   (the extension's GET /sync, local tools) are allowed.
     * - Pages can send simple GETs without an `Origin` (e.g. `<img src>`), so paths that change
     *   state only accept POST.
     * - A page that resolves its own host name to 127.0.0.1 (DNS rebinding) makes same-origin
     *   requests, which carry no `Origin` on GET, so it could read `/sync`. Its requests carry its
     *   host name in `Host`, though, so only the loopback names XDM is reached by are accepted.
     *
     * It runs on the request's head, before the body is read, and also sets the body size limits.
     */
    internal class RequestFilter(port: Int) : RequestPolicy {
        private val allowedHosts = setOf("$LOOPBACK:$port", "localhost:$port")

        override fun reject(head: HttpParser.RequestHead): Pair<Int, String>? = rejection(head)?.also { (code, message) ->
            Logger.info(
                "INTEGRATION",
                "Rejected ${head.method} ${if (head.route.startsWith(PreviewServer.PATH)) PreviewServer.PATH else head.route} from host=${head.header("Host")} origin=${head.header("Origin")}: $code $message"
            )
        }

        private fun rejection(head: HttpParser.RequestHead): Pair<Int, String>? {
            val host = head.header("Host")
            if (host == null || allowedHosts.none { it.equals(host, ignoreCase = true) }) {
                return Pair(403, "Forbidden")
            }
            val origin = head.header("Origin")
            if (head.route.startsWith(PreviewServer.PATH)) {
                // For players, which send no Origin: not even the extension has business here.
                if (origin != null) return Pair(403, "Forbidden")
                if (head.method != "GET" && head.method != "HEAD") return Pair(405, "Method Not Allowed")
                return null
            }
            if (origin != null && extensionOriginSchemes.none { origin.startsWith(it, ignoreCase = true) }) {
                return Pair(403, "Forbidden")
            }
            if (head.route in stateChangingPaths && head.method != "POST") {
                return Pair(405, "Method Not Allowed")
            }
            return null
        }

        /**
         * A batch holds up to the extension's 5000 links (cookies sent once per group), so it gets a
         * larger limit; every other message is one link with its headers, a few kilobytes.
         */
        override fun maxBodyBytes(head: HttpParser.RequestHead): Long =
            if (head.route == "/batch") MAX_BATCH_BODY_BYTES else HttpParser.DEFAULT_MAX_BODY_BYTES
    }

    /**
     * Decodes the request body straight off the connection, without buffering it first; null when
     * the request has none. [json] is immutable and safe to share, so no lock is held: one with a
     * slow body would otherwise hold up every other request.
     */
    @OptIn(ExperimentalSerializationApi::class)
    private inline fun <reified T> decodeBody(context: RequestContext): T? =
        context.requestBodyStream?.let { json.decodeFromStream<T>(it) }

    /**
     * The long poll. Parks the request until something the extension cares about changes, the wait
     * times out, or XDM exits; the reply body is the same [ConfigDto] `/sync` returns, so the
     * extension applies it through one code path.
     */
    private fun onPollMessage(context: RequestContext) {
        val request = runCatching { decodeBody<PollRequest>(context) }.getOrNull() ?: PollRequest()

        when (EventChannel.await(request.clientId ?: "default", request.version)) {
            EventChannel.Outcome.CHANGED -> onSyncMessage(context)
            EventChannel.Outcome.BYE -> context.apply {
                statusCode = 200
                statusMessage = "OK"
                addResponseHeader("Content-Type", "application/json")
                responseBody = json.encodeToString(ByeDto()).toByteArray(StandardCharsets.UTF_8)
            }.sendResponse()
            // Nothing to report (or this poll was replaced / turned away): the extension polls again.
            else -> context.apply {
                statusCode = 204
                statusMessage = "No Content"
                responseBody = ByteArray(0)
            }.sendResponse()
        }
    }

    /**
     * Keyframes of a captured MP4 for the popup's preview; the popup decodes them with WebCodecs.
     * Answers with its own body, not the sync: the popup calls it directly, outside the connector,
     * so a slow or failed preview never looks like XDM going away. The capture is looked up by id,
     * never by a URL in the request, so this only reads what XDM has already captured.
     */
    private fun onPreviewMessage(context: RequestContext) {
        val reply = try {
            val vid = decodeBody<PreviewRequest>(context)?.vid?.toLongOrNull()
            val preview = vid?.let { CaptureHandler.loadPreview(it) }
            if (preview == null) {
                PreviewDto(error = "Not a captured MP4 file")
            } else {
                val base64 = Base64.getEncoder()
                PreviewDto(
                    codec = preview.codec,
                    description = preview.description?.let { base64.encodeToString(it) },
                    width = preview.width,
                    height = preview.height,
                    durationUs = preview.durationUs,
                    frames = preview.frames.map { PreviewFrame(it.timeUs, base64.encodeToString(it.data)) },
                )
            }
        } catch (e: Exception) {
            Logger.info("INTEGRATION", "No preview: ${e.message}")
            PreviewDto(error = e.message ?: e.javaClass.simpleName)
        }
        context.apply {
            statusCode = 200
            statusMessage = "OK"
            addResponseHeader("Content-Type", "application/json")
            addResponseHeader("Cache-Control", "no-store")
            responseBody = json.encodeToString(reply).toByteArray(StandardCharsets.UTF_8)
        }.sendResponse()
    }

    /**
     * A second launch handing over its arguments: raise the window, open the GUI download dialog,
     * or open Add torrent. Reachable only by a local process - it is POST-only and every request
     * carrying a web page's `Origin` is refused before this point.
     */
    private fun onShowMessage(context: RequestContext) {
        Logger.info("INTEGRATION", "Another launch asked this instance to show itself")
        val args = runCatching { decodeBody<ShowRequest>(context) }.getOrNull()?.args.orEmpty()
        Logger.info("INTEGRATION", "Launch arguments: $args")
        val guiDownload = try {
            GuiDownloadCli.parse(args.toTypedArray())
        } catch (e: GuiDownloadUsageException) {
            Logger.info("INTEGRATION", "Invalid GUI download launch: ${e.message}")
            null
        }
        // Opened a magnet link or a .torrent file with XDM while it was running: Add torrent, else just show.
        val torrent = if (guiDownload == null) TorrentLaunch.sourceIn(args) else null
        when {
            guiDownload != null -> AppContext.app.showGuiDownload(guiDownload)
            torrent != null -> AppContext.app.openTorrent(torrent)
            else -> AppContext.app.showAppWindow()
        }
    }

    private fun onClearTabMessage(context: RequestContext) {
        Logger.info("Received clear-tab message..")
        decodeBody<ExtensionMessage>(context)?.let { CaptureHandler.onTabNavigated(it) }
    }

    private fun onTabUpdateMessage(context: RequestContext) {
        Logger.info("Received tab update message..")
        decodeBody<ExtensionMessage>(context)?.let { CaptureHandler.onTabUpdated(it) }
    }

    private fun onVideoDownloadMessage(context: RequestContext) {
        Logger.info("Received video download message..")
        decodeBody<ExtensionMessage>(context)?.let { CaptureHandler.onVideoPicked(it) }
    }

    private fun onMediaMessage(context: RequestContext) {
        Logger.info("Received media message..")
        decodeBody<ExtensionMessage>(context)?.let { msg ->
            // Used once, for parsing; the message itself may be kept longer (split tracks, subtitles),
            // so it does not carry the text along.
            val body = msg.manifestBody?.takeIf { it.length <= MAX_MANIFEST_BODY_CHARS }
            CaptureHandler.onMedia(if (msg.manifestBody == null) msg else msg.copy(manifestBody = null), body)
        }
    }

    private fun onDownloadMessage(context: RequestContext) {
        Logger.info("Received download message..")
        decodeBody<ExtensionMessage>(context)?.let { CaptureHandler.toDownload(it) }?.let { AppContext.app.addDownload(it) }
    }

    /** The extension's "Download all": opens the batch dialog. Replies at once, with the usual sync. */
    private fun onBatchMessage(context: RequestContext) {
        val msg = runCatching { decodeBody<BatchMessage>(context) }.onFailure { Logger.error("INTEGRATION", "Invalid batch message", it) }.getOrNull() ?: return
        val request = toBatchRequest(msg) ?: return
        // Counts only: never log cookies or the links themselves.
        Logger.info(
            "INTEGRATION",
            "Batch of ${request.items.size} links, ${request.cookies.size} cookie groups, from ${msg.tabUrl}"
        )
        AppContext.app.showBatchDialog(request)
    }

    private fun onSyncMessage(context: RequestContext) {
        val data = ConfigDto(
            enabled = true,
            fileExts = AppContext.config.fileExtensions,
            blockedHosts = AppContext.config.blockedHosts,
            requestFileExts = requestFileExts(AppContext.config.videoExtensions, AppContext.config.detectSubtitles),
            mediaTypes = MediaFilter.MEDIA_TYPES +
                (if (AppContext.config.detectSubtitles) MediaFilter.SUBTITLE_TYPES else emptyList()),
            matchingHosts = emptyList(),
            version = EventChannel.currentVersion,
            instanceId = EventChannel.instanceId,
            appVersion = appVersion,
            videoList = CaptureContext.tracker.videoList.map {
                VideoItem(
                    id = "${it.id}",
                    text = it.name,
                    info = it.description,
                    tabId = it.tabId,
                    previewable = it.previewable,
                    subtitle = it.subtitle,
                    badge = if (it.subtitle) I8N.text("ND_SUBTITLE_BADGE") else null,
                    playlistCaptured = it.playlistCaptured,
                    playlistHint = if (it.playlistCaptured) I8N.text("ND_PLAYLIST_CAPTURED_HINT") else null,
                )
            },
        )
        context.apply {
            statusCode = 200
            statusMessage = "OK"
            addResponseHeader("Content-Type", "application/json")
            addResponseHeader("Cache-Control", "max-age=0, no-cache, must-revalidate")
            responseBody = json.encodeToString(data).toByteArray(StandardCharsets.UTF_8)
        }.sendResponse()
    }
}

@Serializable
data class ConfigDto(
    val enabled: Boolean,
    val fileExts: List<String>,
    val blockedHosts: List<String>,
    val requestFileExts: List<String>,
    val mediaTypes: List<String>,
    val matchingHosts: List<String>,
    val videoList: List<VideoItem>,
    /**
     * State version this snapshot was taken at. A poll reply and a piggybacked `/sync` reply travel
     * on different connections, so the extension uses this to drop one that arrives out of order.
     */
    val version: Long = 0,
    /**
     * Which run of XDM [version] belongs to. Versions from different runs are not comparable, so the
     * extension starts over whenever this changes.
     */
    val instanceId: String = "",
    /**
     * XDM's own version (`app-version.json`). Missing before 9.0.9, which the extension treats as too
     * old: it warns below its minimum version.
     */
    val appVersion: String = "",
)

/** Body of a `/poll` request: who is asking, and what they have already seen. */
@Serializable
data class PollRequest(val clientId: String? = null, val version: Long = 0)

/**
 * Body of a `/show` request: the command line of the launch that handed over to this instance. A magnet
 * link or a .torrent path in it opens Add torrent ([xdm.app.torrent.TorrentLaunch]).
 */
@Serializable
data class ShowRequest(val args: List<String> = emptyList())

/** Sent to parked polls when XDM is shutting down. */
@Serializable
data class ByeDto(val bye: Boolean = true)

@Serializable
data class VideoItem(
    val id: String,
    val text: String,
    val info: String,
    val tabId: String? = null,
    /** The popup offers a preview (`/preview`) for this item. */
    val previewable: Boolean = false,
    /** A subtitle file, not a video: the popup shows a caption icon instead of the play badge. */
    val subtitle: Boolean = false,
    /**
     * A translated badge the popup shows before the format badge ("Subtitle" for a subtitle file);
     * null for none. Sent from here because the extension has no translations of its own.
     */
    val badge: String? = null,
    /**
     * XDM has the text of this HLS stream's playlists from the page, so it downloads even where the site
     * allows the playlist link only once: the popup shows a tick on the thumbnail.
     */
    val playlistCaptured: Boolean = false,
    /** The tick's translated hover text; null when there is no tick. */
    val playlistHint: String? = null,
)

/** Body of a `/preview` request: the captured video, by its [VideoItem.id]. */
@Serializable
data class PreviewRequest(val vid: String? = null)

/**
 * Reply to `/preview`: what WebCodecs needs to decode [frames] (base64 keyframes, in time order), or
 * [error] when there is no preview. [description] is the base64 `avcC`/`hvcC`/`av1C` body.
 */
@Serializable
data class PreviewDto(
    val codec: String? = null,
    val description: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val durationUs: Long = 0,
    val frames: List<PreviewFrame> = emptyList(),
    val error: String? = null,
)

@Serializable
data class PreviewFrame(val timeUs: Long, val data: String)

/** `POST /batch` body: see docs/bulk-download.md. */
@Serializable
data class BatchMessage(
    val tabUrl: String? = null,
    val tabTitle: String? = null,
    val userAgent: String? = null,
    val referer: String? = null,
    val groups: List<BatchMessageGroup> = emptyList(),
)

@Serializable
data class BatchMessageGroup(
    val cookie: String? = null,
    val items: List<BatchMessageItem> = emptyList(),
)

@Serializable
data class BatchMessageItem(
    val url: String,
    val filename: String? = null,
    val mimeType: String? = null,
    val fileSize: Long? = null,
)

/** The most links one batch takes, as the extension also enforces. */
const val MAX_BATCH_ITEMS = 5000

/**
 * The path extensions `/sync` sends as `requestFileExts`: the user's video extensions, plus the
 * subtitle ones while [detectSubtitles] is on. All go out without a dot: every extension version
 * matches them as `"." + ext` against the path's end (request-watcher.js), so "SRT" still cannot
 * match a path like "/insert", and a dotted ".SRT" would never match at all.
 */
fun requestFileExts(videoExtensions: List<String>, detectSubtitles: Boolean): List<String> =
    videoExtensions + (if (detectSubtitles) MediaFilter.SUBTITLE_EXTENSIONS else emptyList())

/**
 * The dialog's view of a [BatchMessage], checked again rather than trusting the sender: http(s) links
 * only, each once, at most [MAX_BATCH_ITEMS]. Identical cookie strings share one entry. Null when no
 * link is left.
 */
fun toBatchRequest(msg: BatchMessage): BatchRequest? {
    val cookies = ArrayList<String>()
    val cookieIndex = HashMap<String, Int>()
    val seen = HashSet<String>()
    val items = ArrayList<BatchRequestItem>()
    loop@ for (group in msg.groups) {
        val cookie = group.cookie?.takeIf { it.isNotBlank() }
        for (item in group.items) {
            if (items.size >= MAX_BATCH_ITEMS) break@loop
            val url = item.url.trim()
            if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) continue
            if (!seen.add(url)) continue
            val cookieGroup = cookie?.let { c -> cookieIndex.getOrPut(c) { cookies.add(c); cookies.size - 1 } } ?: -1
            items.add(
                BatchRequestItem(
                    url = url,
                    fileName = item.filename?.takeIf { it.isNotBlank() },
                    cookieGroup = cookieGroup,
                    knownSize = item.fileSize?.takeIf { it > 0 },
                )
            )
        }
    }
    if (items.isEmpty()) return null
    val headers = buildMap<String, List<String>> {
        msg.userAgent?.takeIf { it.isNotBlank() }?.let { put("User-Agent", listOf(it)) }
        msg.referer?.takeIf { it.isNotBlank() }?.let { put("Referer", listOf(it)) }
    }
    return BatchRequest(
        items = items,
        fromBrowser = true,
        pageUrl = msg.tabUrl?.takeIf { it.isNotBlank() },
        pageTitle = msg.tabTitle,
        headers = headers.ifEmpty { null },
        cookies = cookies,
    )
}
