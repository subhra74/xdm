// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.adblock

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import xdm.adblock.BuiltInLists
import xdm.adblock.CompiledList
import xdm.adblock.FilterEngine
import xdm.adblock.ListCompiler
import xdm.adblock.RequestType
import xdm.android.R
import xdm.android.browser.SiteSettings
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The browser's ad blocker: owns the filter lists and answers the WebView's request hook, element
 * hiding script and per-site scriptlets.
 *
 * The built-in lists are compiled when the APK is built (`assets/adblock/<id>.xab`, see
 * :adblock-tools) and memory-mapped straight from the APK: nothing is parsed on the phone and
 * they change only with an app release. Lists the user adds are downloaded and compiled on the
 * phone into `filesDir/adblock/<id>.xab`, then mapped the same way. Until the engine is ready, a
 * request waits up to [READY_WAIT_MS] so the first page after a cold start isn't left unfiltered.
 */
class AdBlocker(private val context: Context, private val sites: SiteSettings) {
    /** A filter list: built in (compiled into the APK) or [custom] (added by the user, compiled here). */
    class FilterList(
        val id: String,
        val title: String,
        val url: String,
        val enabled: Boolean,
        val custom: Boolean,
    )

    @Volatile
    private var engine: FilterEngine? = null
    private val ready = CountDownLatch(1)
    private val dir = File(context.filesDir, "adblock").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("adblock", Context.MODE_PRIVATE)

    /** Mapped lists by id (custom ones by id and file date), kept while the process lives. */
    private val mapped = ConcurrentHashMap<String, CompiledList>()

    @Volatile
    var enabled: Boolean = prefs.getBoolean(KEY_ENABLED, true)
        set(value) {
            field = value
            prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        }

    /** Maps the enabled lists on a background thread (milliseconds; nothing is compiled). */
    fun start() {
        thread(name = "adblock-load", priority = Thread.NORM_PRIORITY - 1) {
            try {
                migrate()
                // Compiled copies of lists that were removed (or of an older format's ids).
                val custom = lists().filter { it.custom }.mapTo(HashSet()) { "${it.id}.xab" }
                dir.listFiles()?.forEach { if (it.name.endsWith(".xab") && it.name !in custom) it.delete() }
                reload()
                // Map the scriptlet table now, not on the main thread as the first page starts.
                scriptlets
            } catch (e: Exception) {
                Log.e(TAG, "Couldn't load filter lists", e)
            } finally {
                ready.countDown()
            }
        }
    }

    private fun engineOrWait(): FilterEngine? {
        engine?.let { return it }
        ready.await(READY_WAIT_MS, TimeUnit.MILLISECONDS)
        return engine
    }

    fun siteEnabled(pageUrl: String): Boolean = enabled && sites.adBlockEnabled(Uri.parse(pageUrl).host.orEmpty())

    /**
     * The response that replaces a blocked request, or null to let it load. Runs on a WebView IO
     * thread for every request; [pageUrl] is the tab's top-level page.
     */
    fun intercept(request: WebResourceRequest, pageUrl: String): WebResourceResponse? {
        if (!enabled) return null
        val url = request.url
        val scheme = url.scheme
        if (scheme != "http" && scheme != "https" && scheme != "ws" && scheme != "wss") return null
        val page = if (request.isForMainFrame) url.toString() else pageUrl
        if (!sites.adBlockEnabled(Uri.parse(page).host.orEmpty())) return null
        val engine = engineOrWait() ?: return null
        if (pageSwitches(engine, page) and FilterEngine.PAGE_DISABLED != 0) return null
        val type = typeOf(request)
        if (type == RequestType.DOCUMENT && url.toString() in allowedPages) return null
        val shim = if (type == RequestType.DOCUMENT) null else Shims.find(url.toString())
        // Ad-block detector scripts are swapped for a stand-in even when no list blocks them.
        if (shim != null && shim.always) return shimResponse(request, shim)
        val req = xdm.adblock.Request(url.toString(), type, page)
        engine.shouldBlock(req) ?: return null
        val strict = strictBlocking
        // A list rule naming a stand-in ($redirect / $redirect-rule) comes first. Strict blocking
        // keeps only the ones written for named sites: generic ones would answer most trackers.
        if (type != RequestType.DOCUMENT) {
            engine.redirectFor(req, siteOnly = strict)?.let(Shims::resourceFile)?.let { return resourceResponse(request, it) }
        }
        if (shim != null && !strict) return shimResponse(request, shim)
        return when {
            type == RequestType.DOCUMENT -> blockedPage(url.toString())
            strict -> strictResponse(request, type)
            else -> blockedResponse(request, type)
        }
    }

    private val shimCache = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    /** A blocked ad library answered with its stand-in, so pages that check for it keep working. */
    private fun shimResponse(request: WebResourceRequest, shim: Shims.Shim): WebResourceResponse = resourceResponse(request, shim.file)

    private fun resourceResponse(request: WebResourceRequest, file: String): WebResourceResponse {
        val body = shimCache.getOrPut(file) { context.assets.open("adblock/shims/$file").use { it.readBytes() } }
        return WebResourceResponse(Shims.mimeOf(file), "utf-8", 200, "OK", corsHeaders(request), ByteArrayInputStream(body))
    }

    /** Pages the user chose to open anyway from the blocked page, for this session. */
    private val allowedPages: MutableSet<String> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    fun allowPage(url: String) {
        allowedPages += url
    }

    /** The page a "continue anyway" link on the blocked page points to, or null. */
    fun continueTarget(link: Uri): String? =
        if (link.scheme == CONTINUE_SCHEME) Uri.decode(link.toString().substringAfter("?u=", "")).ifEmpty { null } else null

    /** What a page blocked by a `$document` rule shows instead, with a way to open it anyway. */
    private fun blockedPage(url: String): WebResourceResponse {
        val continueUrl = "$CONTINUE_SCHEME:continue?u=" + Uri.encode(url)
        val html = """<!doctype html><html><head><meta charset="utf-8">
            |<meta name="viewport" content="width=device-width,initial-scale=1">
            |<title>${TextUtils.htmlEncode(context.getString(R.string.adblock_page_blocked_title))}</title>
            |<style>body{font-family:sans-serif;margin:18vh 24px 0;color:#333;line-height:1.5}
            |a{color:#2f6fde}.u{color:#777;word-break:break-all;font-size:14px}
            |@media (prefers-color-scheme:dark){body{background:#121316;color:#ddd}a{color:#7aa7f5}}</style></head>
            |<body><h2>${TextUtils.htmlEncode(context.getString(R.string.adblock_page_blocked_title))}</h2>
            |<p>${TextUtils.htmlEncode(context.getString(R.string.adblock_page_blocked_body))}</p>
            |<p class="u">${TextUtils.htmlEncode(url)}</p>
            |<p><a href="${TextUtils.htmlEncode(continueUrl)}">${TextUtils.htmlEncode(context.getString(R.string.adblock_page_continue))}</a></p>
            |</body></html>""".trimMargin()
        return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(html.toByteArray()))
    }

    /** Whether a popup to [url] opened by [pageUrl] matches a `$popup` rule. */
    fun isBlockedPopup(url: String, pageUrl: String): Boolean {
        if (!siteEnabled(pageUrl)) return false
        val engine = engine ?: return false
        return engine.shouldBlock(xdm.adblock.Request(url, RequestType.POPUP, pageUrl)) != null
    }

    /** Bumped whenever the rules change, so per-site scripts registered from older rules are redone. */
    @Volatile
    var generation = 0
        private set

    /**
     * The scriptlets for a frame on [frameHost] in [pageUrl] (short name, then arguments), or
     * null while the engine is still loading. Never waits: asked as a page starts loading.
     */
    fun scriptletRules(pageUrl: String, frameHost: String): List<xdm.adblock.ScriptletFilter>? {
        if (!siteEnabled(pageUrl)) return emptyList()
        val engine = engine ?: return null
        if (pageSwitches(engine, pageUrl) and FilterEngine.PAGE_DISABLED != 0) return emptyList()
        return engine.scriptletRules(frameHost)
    }

    /** The scriptlet code the rules switch on (uBO's and AdGuard's libraries). */
    val scriptlets: ScriptletLibrary by lazy { ScriptletLibrary(context) }

    /**
     * Element hiding CSS for a frame of [pageUrl]. Only rules written for the site: generic ones
     * would add ~200 KB to every page and hide the bait boxes ad-block detectors look for.
     */
    fun elementHidingCss(pageUrl: String, frameHost: String, mainFrame: Boolean): String {
        if (!siteEnabled(pageUrl)) return ""
        val engine = engineOrWait() ?: return ""
        val switches = pageSwitches(engine, pageUrl)
        if (switches and (FilterEngine.PAGE_DISABLED or FilterEngine.PAGE_NO_ELEMHIDE) != 0) return ""
        val css = engine.elementHidingCss(frameHost)
        if (!strictBlocking || switches and FilterEngine.PAGE_NO_GENERIC_ELEMHIDE != 0) return css
        return if (css.isEmpty()) STRICT_CSS else css + "\n" + STRICT_CSS
    }

    // One page's switches are asked for on every request it makes; remember the last few.
    private val switchCache = object : LinkedHashMap<String, Int>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > 16
    }

    private fun pageSwitches(engine: FilterEngine, pageUrl: String): Int {
        synchronized(switchCache) { switchCache[pageUrl]?.let { return it } }
        val switches = engine.pageSwitches(pageUrl)
        synchronized(switchCache) { switchCache[pageUrl] = switches }
        return switches
    }

    // region Kinds of rules

    /** Network rules: requests to ads and trackers are blocked. */
    var blockRequests: Boolean
        get() = prefs.getBoolean(KEY_KIND_NETWORK, true)
        set(value) = setKind(KEY_KIND_NETWORK, value)

    /** Element hiding written for named sites. */
    var tidyPages: Boolean
        get() = prefs.getBoolean(KEY_KIND_HIDING, true)
        set(value) = setKind(KEY_KIND_HIDING, value)

    /** Scriptlets: small scripts that defeat ad-block detectors and stuck video ads on named sites. */
    var siteFixes: Boolean
        get() = prefs.getBoolean(KEY_KIND_SCRIPTLETS, true)
        set(value) = setKind(KEY_KIND_SCRIPTLETS, value)

    /**
     * Strict blocking, off by default: a blocked request fails as a network error (no empty
     * answer, no built-in stand-in) and AdSense slots are hidden. Pages see the blocking the way
     * a desktop ad blocker shows it, which ad-block testers score as blocked but ad-block walls
     * also notice more often. Takes effect from the next request; the engine stays as it is.
     */
    @Volatile
    var strictBlocking: Boolean = prefs.getBoolean(KEY_STRICT, false)
        set(value) {
            field = value
            prefs.edit().putBoolean(KEY_STRICT, value).apply()
        }

    private fun setKind(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
        engine?.let { setEngine(it.withKinds(blockRequests, tidyPages, siteFixes)) }
    }

    // endregion

    // region Lists

    fun lists(): List<FilterList> {
        val disabled = prefs.getStringSet(KEY_DISABLED, emptySet())!!
        val enabled = prefs.getStringSet(KEY_ENABLED_LISTS, emptySet())!!
        val builtIn = BuiltInLists.ALL.map {
            val on = if (it.defaultOn) it.id !in disabled else it.id in enabled
            FilterList(it.id, it.title, it.url, on, custom = false)
        }
        val custom = JSONArray(prefs.getString(KEY_CUSTOM, "[]")).let { array ->
            (0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                FilterList(o.getString("id"), o.getString("url"), o.getString("url"), o.getString("id") !in disabled, custom = true)
            }
        }
        return builtIn + custom
    }

    fun setListEnabled(id: String, on: Boolean) {
        val disabled = HashSet(prefs.getStringSet(KEY_DISABLED, emptySet())!!)
        val enabled = HashSet(prefs.getStringSet(KEY_ENABLED_LISTS, emptySet())!!)
        if (on) {
            disabled.remove(id)
            enabled.add(id)
        } else {
            disabled.add(id)
            enabled.remove(id)
        }
        prefs.edit().putStringSet(KEY_DISABLED, disabled).putStringSet(KEY_ENABLED_LISTS, enabled).apply()
    }

    fun addList(url: String) {
        val array = JSONArray(prefs.getString(KEY_CUSTOM, "[]"))
        array.put(JSONObject().put("id", CUSTOM_PREFIX + Integer.toHexString(url.hashCode())).put("url", url))
        prefs.edit().putString(KEY_CUSTOM, array.toString()).apply()
    }

    /** Removes a list the user added, with its compiled copy; [reload] afterwards. */
    fun removeList(id: String) {
        val array = JSONArray(prefs.getString(KEY_CUSTOM, "[]"))
        val kept = JSONArray()
        for (i in 0 until array.length()) array.getJSONObject(i).let { if (it.getString("id") != id) kept.put(it) }
        val disabled = HashSet(prefs.getStringSet(KEY_DISABLED, emptySet())!!).apply { remove(id) }
        val enabled = HashSet(prefs.getStringSet(KEY_ENABLED_LISTS, emptySet())!!).apply { remove(id) }
        prefs.edit().putString(KEY_CUSTOM, kept.toString()).putStringSet(KEY_DISABLED, disabled).putStringSet(KEY_ENABLED_LISTS, enabled).apply()
        compiledFile(id).delete()
    }

    /** Whether [list] has a copy to use: built-in lists always do, added ones once downloaded. */
    fun isAvailable(list: FilterList): Boolean = !list.custom || compiledFile(list.id).isFile

    /**
     * When [list]'s copy was fetched: for a built-in list, when its snapshot was taken for the app
     * build; for an added one, when it was last downloaded. Null when there is no copy yet.
     */
    fun updatedAt(list: FilterList): Long? =
        if (list.custom) compiledFile(list.id).takeIf { it.isFile }?.lastModified() else open(list)?.sourceDate?.takeIf { it > 0 }

    /** Whether the user added lists; only those are downloaded (the built-in ones change with app updates). */
    fun hasCustomLists(): Boolean = lists().any { it.custom }

    /** Whether an added list is switched on but hasn't been downloaded yet. */
    fun needsDownload(): Boolean = lists().any { it.custom && it.enabled && !compiledFile(it.id).isFile }

    /** Whether the added lists are old enough for the daily job to download them again. */
    fun isUpdateDue(): Boolean =
        hasCustomLists() && System.currentTimeMillis() - prefs.getLong(KEY_UPDATED, 0) > TimeUnit.HOURS.toMillis(20)

    /**
     * Downloads the lists the user added ([missingOnly]: just those not here yet), compiles each,
     * and reloads. Blocking; call off the main thread. A list that fails keeps its previous copy.
     * Returns the number of lists updated.
     */
    fun update(missingOnly: Boolean = false): Int {
        val client = OkHttpClient.Builder().callTimeout(60, TimeUnit.SECONDS).build()
        var updated = 0
        val wanted = lists().filter { it.custom && it.enabled && !(missingOnly && compiledFile(it.id).isFile) }
        for (list in wanted) {
            try {
                val text = withIncludes(client, list.url, download(client, list.url), depth = 0)
                compileCustom(list.id, text.lineSequence())
                updated++
            } catch (e: Exception) {
                Log.w(TAG, "Updating ${list.url} failed: $e")
            }
        }
        client.connectionPool.evictAll()
        if (updated > 0 && !missingOnly) prefs.edit().putLong(KEY_UPDATED, System.currentTimeMillis()).apply()
        reload()
        return updated
    }

    /** Compiles an added list (never trusted with `trusted-*` scriptlets) into its file. */
    private fun compileCustom(id: String, lines: Sequence<String>) {
        val compiler = ListCompiler(trusted = false).add(lines)
        val tmp = File(dir, "$id.xab.tmp")
        tmp.outputStream().use { compiler.write(it, System.currentTimeMillis()) }
        if (!tmp.renameTo(compiledFile(id))) throw IOException("Couldn't save $id")
    }

    private fun compiledFile(id: String) = File(dir, "$id.xab")

    private fun download(client: OkHttpClient, url: String): String =
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} for $url")
            response.body.string()
        }

    /**
     * Splices `!#include file` lines with the named file from the list's own folder, as uBO's
     * lists expect (their main file is mostly includes). Includes can't leave that folder.
     */
    private fun withIncludes(client: OkHttpClient, url: String, text: String, depth: Int): String {
        if (!text.contains("!#include ")) return text
        val base = url.substringBeforeLast('/') + "/"
        val out = StringBuilder(text.length * 2)
        text.lineSequence().forEach { line ->
            val name = line.trim().takeIf { it.startsWith("!#include ") }?.substringAfter("!#include ")?.trim()
            if (name != null && depth < 2 && !name.contains("..") && !name.contains("://") && !name.startsWith("/")) {
                out.append(withIncludes(client, base + name, download(client, base + name), depth + 1))
            } else {
                out.append(line)
            }
            out.append('\n')
        }
        return out.toString()
    }

    /** Rebuilds the engine from the enabled lists (after a list is switched, added or updated). Cheap: lists stay mapped. */
    fun reload() {
        val lists = lists().filter { it.enabled }.mapNotNull(::open)
        setEngine(FilterEngine(lists, blockRequests, tidyPages, siteFixes))
    }

    private fun setEngine(e: FilterEngine) {
        engine = e
        generation++
        synchronized(switchCache) { switchCache.clear() }
    }

    /** [list] mapped: from the APK's assets, or the compiled file of an added list. Null if there is none (yet). */
    private fun open(list: FilterList): CompiledList? {
        val key = if (list.custom) list.id + "@" + compiledFile(list.id).lastModified() else list.id
        mapped[key]?.let { return it }
        return try {
            val buffer = if (list.custom) {
                val file = compiledFile(list.id)
                if (!file.isFile) return null
                RandomAccessFile(file, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()) }
            } else {
                MappedAssets.map(context, "adblock/${list.id}.xab")
            }
            CompiledList(buffer).also {
                if (list.custom) mapped.keys.removeAll { k -> k.startsWith(list.id + "@") }
                mapped[key] = it
            }
        } catch (e: IOException) {
            Log.w(TAG, "Couldn't open filter list ${list.id}: $e")
            null
        }
    }

    /**
     * Earlier versions compiled every list here from bundled or downloaded text into one
     * `filters.bin`. Drops those files; an added list's downloaded text is compiled once into
     * the new form so it keeps working without a download.
     */
    private fun migrate() {
        if (prefs.getInt(KEY_LAYOUT, 0) >= LAYOUT) return
        for (list in lists().filter { it.custom }) {
            val text = File(dir, "${list.id}.txt")
            if (text.isFile && !compiledFile(list.id).isFile) {
                try {
                    text.bufferedReader().useLines { compileCustom(list.id, it) }
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't compile ${list.id}: $e")
                }
            }
        }
        dir.listFiles()?.forEach { if (!it.name.endsWith(".xab")) it.delete() }
        prefs.edit().remove("compiled_stamp").remove("hagezi_fallback").putInt(KEY_LAYOUT, LAYOUT).apply()
    }

    // endregion

    companion object {
        /** Links on the blocked page use this scheme; the WebView client handles them. */
        const val CONTINUE_SCHEME = "xdm-adblock"
        private const val TAG = "XDM.adblock"
        private const val READY_WAIT_MS = 1000L
        private const val KEY_ENABLED = "enabled"
        private const val KEY_DISABLED = "disabled_lists"
        private const val KEY_ENABLED_LISTS = "enabled_lists"
        private const val KEY_CUSTOM = "custom_lists"
        private const val KEY_UPDATED = "lists_updated"
        private const val KEY_KIND_NETWORK = "kind_network"
        private const val KEY_KIND_HIDING = "kind_hiding"
        private const val KEY_KIND_SCRIPTLETS = "kind_scriptlets"
        private const val KEY_STRICT = "strict"

        /** Strict blocking's one generic hiding rule: AdSense slots, which stand-ins can't fill anyway. */
        private const val STRICT_CSS = "ins.adsbygoogle{display:none!important}"

        /** What's on disk in filesDir/adblock: 1 = compiled lists only (no list text, no filters.bin). */
        private const val KEY_LAYOUT = "layout"
        private const val LAYOUT = 1

        /** Ids of lists the user added. */
        const val CUSTOM_PREFIX = "custom-"

        private val IMAGE = Regex("\\.(png|jpe?g|gif|webp|svg|ico|avif|bmp)$")
        private val FONT = Regex("\\.(woff2?|ttf|otf|eot)$")
        private val MEDIA = Regex("\\.(mp4|webm|m4[av]|mp3|aac|ogg|oga|ts|m3u8|mpd|flac|wav)$")

        /** 1×1 transparent GIF, so a blocked image doesn't show a broken-image icon. */
        private val PIXEL = android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", 0)

        /**
         * The request's type from what the WebView tells us: the frame, the Accept header and
         * the URL's extension. Anything else is [RequestType.UNKNOWN].
         */
        fun typeOf(request: WebResourceRequest): Int {
            if (request.isForMainFrame) return RequestType.DOCUMENT
            val url = request.url
            if (url.scheme == "ws" || url.scheme == "wss") return RequestType.WEBSOCKET
            val accept = request.requestHeaders?.entries?.firstOrNull { it.key.equals("Accept", true) }?.value.orEmpty()
            val path = url.path.orEmpty().lowercase()
            return when {
                accept.startsWith("text/css") || path.endsWith(".css") -> RequestType.STYLESHEET
                accept.startsWith("image/") || IMAGE.containsMatchIn(path) -> RequestType.IMAGE
                accept.startsWith("text/html") -> RequestType.SUBDOCUMENT
                path.endsWith(".js") || path.endsWith(".mjs") -> RequestType.SCRIPT
                FONT.containsMatchIn(path) -> RequestType.FONT
                MEDIA.containsMatchIn(path) -> RequestType.MEDIA
                request.requestHeaders?.keys?.any { it.equals("Range", true) } == true -> RequestType.MEDIA
                else -> RequestType.UNKNOWN
            }
        }

        /**
         * A blocked request gets an empty 200 that the page may read (CORS headers included), so
         * a page's fetch() to a tracker fails quietly instead of throwing.
         */
        /** Ad-description requests of video players: VAST/VMAP documents, Google's ad server. */
        private val AD_XML = Regex("vast|vmap|/gampad/ads|preroll", RegexOption.IGNORE_CASE)

        /** Valid documents that say "no ads", so a player skips straight to the video (as uBO's noop-vast). */
        private const val EMPTY_VAST = "<VAST version=\"4.0\"></VAST>"
        private const val EMPTY_VMAP = "<vmap:VMAP xmlns:vmap=\"http://www.iab.net/videosuite/vmap\" version=\"1.0\"></vmap:VMAP>"

        private fun blockedResponse(request: WebResourceRequest, type: Int): WebResourceResponse {
            val headers = corsHeaders(request)
            // A video player asking what ad to play gets "none"; an empty 200 can leave it waiting
            // at the ad's countdown forever.
            noAdsResponse(request, type, headers)?.let { return it }
            // The ad's video or audio fails outright, so the player's error handling skips the ad.
            if (type == RequestType.MEDIA) {
                return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers, ByteArrayInputStream(ByteArray(0)))
            }
            val (mime, body) = when (type) {
                RequestType.IMAGE -> "image/gif" to PIXEL
                RequestType.SUBDOCUMENT -> "text/html" to ByteArray(0)
                RequestType.SCRIPT -> "text/javascript" to ByteArray(0)
                RequestType.STYLESHEET -> "text/css" to ByteArray(0)
                else -> "text/plain" to ByteArray(0)
            }
            return WebResourceResponse(mime, "utf-8", 200, "OK", headers, ByteArrayInputStream(body))
        }

        /** An empty VAST/VMAP document for a video player's ad request, else null. */
        private fun noAdsResponse(request: WebResourceRequest, type: Int, headers: Map<String, String>): WebResourceResponse? {
            val url = request.url.toString()
            if (type and (RequestType.XHR or RequestType.OTHER or RequestType.UNKNOWN) == 0 || !AD_XML.containsMatchIn(url)) return null
            val doc = if (url.contains("vmap", ignoreCase = true)) EMPTY_VMAP else EMPTY_VAST
            return WebResourceResponse("application/xml", "utf-8", 200, "OK", headers, ByteArrayInputStream(doc.toByteArray()))
        }

        /**
         * Strict blocking's answer: the request fails as a network error, so a script or image
         * fires `onerror` and `fetch()` rejects. Video players' ad requests still get "no ads".
         */
        private fun strictResponse(request: WebResourceRequest, type: Int): WebResourceResponse =
            noAdsResponse(request, type, corsHeaders(request))
                ?: WebResourceResponse("text/plain", "utf-8", FailingStream())

        /**
         * A body that can't be read. The WebView asks for its size before sending any headers;
         * the IOException there fails the whole request.
         */
        private class FailingStream : java.io.InputStream() {
            override fun available(): Int = throw IOException("blocked")
            override fun read(): Int = throw IOException("blocked")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("blocked")
        }

        private fun corsHeaders(request: WebResourceRequest): HashMap<String, String> {
            val origin = request.requestHeaders?.entries?.firstOrNull { it.key.equals("Origin", true) }?.value
            val headers = HashMap<String, String>()
            if (!TextUtils.isEmpty(origin)) {
                headers["Access-Control-Allow-Origin"] = origin!!
                headers["Access-Control-Allow-Credentials"] = "true"
            } else {
                headers["Access-Control-Allow-Origin"] = "*"
            }
            headers["Cache-Control"] = "no-store"
            return headers
        }
    }
}
