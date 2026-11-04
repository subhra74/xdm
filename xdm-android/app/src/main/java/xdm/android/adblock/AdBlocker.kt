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
import xdm.adblock.FilterEngine
import xdm.adblock.RequestType
import xdm.android.R
import xdm.android.browser.SiteSettings
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The browser's ad blocker: owns the filter lists, keeps a compiled [FilterEngine] on disk, and
 * answers the WebView's request hook and element hiding script.
 *
 * Lists are compiled once (bundled snapshot on first run, downloads after an update) and loaded
 * from the compiled file on later starts. Until the engine is ready, a request waits up to
 * [READY_WAIT_MS] so the first page after a cold start isn't left unfiltered.
 */
class AdBlocker(private val context: Context, private val sites: SiteSettings) {
    /**
     * A filter list. [bundled] lists ship in the APK as a snapshot; the others are downloaded
     * when switched on. [defaultOn] is the state until the user changes it.
     */
    class FilterList(
        val id: String,
        val title: String,
        val url: String,
        val enabled: Boolean,
        val bundled: Boolean,
        val defaultOn: Boolean = true,
        /** Only the list's scriptlet rules are used (uBO filters: its fixes for ad-block detectors). */
        val scriptletsOnly: Boolean = false,
        /** Switched on and off by the app (the HaGeZi fallback), so not offered to the user. */
        val automatic: Boolean = false,
    )

    @Volatile
    private var engine: FilterEngine? = null
    private val ready = CountDownLatch(1)
    private val dir = File(context.filesDir, "adblock").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("adblock", Context.MODE_PRIVATE)

    @Volatile
    var enabled: Boolean = prefs.getBoolean(KEY_ENABLED, true)
        set(value) {
            field = value
            prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        }

    /** Loads (or first compiles) the engine on a background thread. */
    fun start() {
        thread(name = "adblock-load", priority = Thread.NORM_PRIORITY - 1) {
            try {
                engine = loadCompiled() ?: compile()
                generation++
                // Parse the scriptlet libraries now, not on the main thread as the first page starts.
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

    val ruleCount: Int get() = engine?.networkRuleCount ?: 0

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
        // A list rule naming a stand-in ($redirect / $redirect-rule) comes first.
        if (type != RequestType.DOCUMENT) {
            engine.redirectFor(req)?.let(Shims::resourceFile)?.let { return resourceResponse(request, it) }
        }
        if (shim != null) return shimResponse(request, shim)
        return if (type == RequestType.DOCUMENT) blockedPage(url.toString()) else blockedResponse(request, type)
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

    /** uBO's and AdGuard's own lists may use `trusted-*` scriptlets; others (EasyList, custom) may not. */
    private fun trustedList(list: FilterList) = list.id.startsWith("ubo-") || list.id.startsWith("adguard-")

    /**
     * Element hiding CSS for a frame of [pageUrl]. Only rules written for the site: generic ones
     * would add ~200 KB to every page and hide the bait boxes ad-block detectors look for.
     */
    fun elementHidingCss(pageUrl: String, frameHost: String, mainFrame: Boolean): String {
        if (!siteEnabled(pageUrl)) return ""
        val engine = engineOrWait() ?: return ""
        val switches = pageSwitches(engine, pageUrl)
        if (switches and (FilterEngine.PAGE_DISABLED or FilterEngine.PAGE_NO_ELEMHIDE) != 0) return ""
        return engine.elementHidingCss(frameHost, generic = false)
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

    // region Lists

    fun lists(): List<FilterList> {
        val disabled = prefs.getStringSet(KEY_DISABLED, emptySet())!!
        val enabled = prefs.getStringSet(KEY_ENABLED_LISTS, emptySet())!!
        fun on(list: FilterList) = if (list.defaultOn) list.id !in disabled else list.id in enabled
        val fallback = prefs.getBoolean(KEY_FALLBACK, false)
        val known = KNOWN.map {
            val enabled = if (it.id == FALLBACK_LIST) fallback else on(it)
            FilterList(it.id, it.title, it.url, enabled, it.bundled, it.defaultOn, it.scriptletsOnly, it.automatic)
        }
        val custom = JSONArray(prefs.getString(KEY_CUSTOM, "[]")).let { array ->
            (0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                FilterList(o.getString("id"), o.getString("url"), o.getString("url"), o.getString("id") !in disabled, false)
            }
        }
        return known + custom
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
        array.put(JSONObject().put("id", "custom-" + Integer.toHexString(url.hashCode())).put("url", url))
        prefs.edit().putString(KEY_CUSTOM, array.toString()).apply()
    }

    /** Removes a list the user added, with its downloaded copy; [recompile] afterwards. */
    fun removeList(id: String) {
        val array = JSONArray(prefs.getString(KEY_CUSTOM, "[]"))
        val kept = JSONArray()
        for (i in 0 until array.length()) array.getJSONObject(i).let { if (it.getString("id") != id) kept.put(it) }
        val disabled = HashSet(prefs.getStringSet(KEY_DISABLED, emptySet())!!).apply { remove(id) }
        val enabled = HashSet(prefs.getStringSet(KEY_ENABLED_LISTS, emptySet())!!).apply { remove(id) }
        prefs.edit().putString(KEY_CUSTOM, kept.toString()).putStringSet(KEY_DISABLED, disabled).putStringSet(KEY_ENABLED_LISTS, enabled).apply()
        File(dir, "$id.txt").delete()
    }

    /** Whether [list] has a copy to use: in the APK, or downloaded. */
    fun isAvailable(list: FilterList): Boolean = list.bundled || File(dir, "${list.id}.txt").isFile

    /**
     * When [id]'s copy was last changed: the date in its header, else when it was downloaded; null when
     * there is no copy yet. Reads a file; call off the main thread.
     */
    fun updatedAt(id: String): Long? = lastModified(id) ?: File(dir, "$id.txt").takeIf { it.isFile }?.lastModified()

    /** Whether a list is switched on that isn't in the APK and hasn't been downloaded yet. */
    fun needsDownload(): Boolean = lists().any { it.enabled && !it.bundled && !File(dir, "${it.id}.txt").isFile }

    /** Whether the lists are old enough for the daily job to download them again. */
    fun isUpdateDue(): Boolean =
        System.currentTimeMillis() - prefs.getLong(KEY_UPDATED, 0) > TimeUnit.HOURS.toMillis(20)

    /**
     * Downloads the enabled lists ([missingOnly]: just those not on disk yet) and recompiles.
     * Blocking; call off the main thread. A list that fails to download keeps its previous copy.
     * Returns the number of lists updated.
     */
    fun update(missingOnly: Boolean = false): Int {
        val client = OkHttpClient.Builder().callTimeout(60, TimeUnit.SECONDS).build()
        var updated = 0
        val wanted = lists().filter { it.enabled && !(missingOnly && (it.bundled || File(dir, "${it.id}.txt").isFile)) }
        for (list in wanted) {
            try {
                val text = withIncludes(client, list.url, download(client, list.url), depth = 0)
                val tmp = File(dir, "${list.id}.download")
                tmp.writeText(text)
                if (!tmp.renameTo(File(dir, "${list.id}.txt"))) throw IOException("Couldn't save ${list.id}")
                updated++
            } catch (e: Exception) {
                Log.w(TAG, "Updating ${list.url} failed: $e")
            }
        }
        if (!missingOnly) updated += checkFallback(client)
        client.connectionPool.evictAll()
        if (updated > 0 && !missingOnly) prefs.edit().putLong(KEY_UPDATED, System.currentTimeMillis()).apply()
        recompile()
        return updated
    }

    /**
     * HaGeZi is one person's project. If its lists stop changing (the project ended, the URL
     * moved), switch on a long-running host list in their place; switch it off again once
     * HaGeZi is fresh. Returns 1 if the fallback list was downloaded.
     */
    private fun checkFallback(client: OkHttpClient): Int {
        val newest = HAGEZI_LISTS.mapNotNull { id -> lastModified(id) }.maxOrNull()
        val stale = newest == null || System.currentTimeMillis() - newest > TimeUnit.DAYS.toMillis(STALE_DAYS)
        prefs.edit().putBoolean(KEY_FALLBACK, stale).apply()
        if (!stale) return 0
        Log.w(TAG, "HaGeZi lists look stale; using $FALLBACK_LIST too")
        return try {
            val list = KNOWN.first { it.id == FALLBACK_LIST }
            val tmp = File(dir, "${list.id}.download")
            tmp.writeText(download(client, list.url))
            if (tmp.renameTo(File(dir, "${list.id}.txt"))) 1 else 0
        } catch (e: Exception) {
            Log.w(TAG, "Fallback list download failed: $e")
            0
        }
    }

    /** The "! Last modified:" date in a list's header (downloaded copy, else the bundled one). */
    private fun lastModified(id: String): Long? {
        val file = File(dir, "$id.txt")
        val header = try {
            (if (file.isFile) file.inputStream() else context.assets.open("adblock/$id.txt")).bufferedReader().useLines { lines ->
                lines.take(30).firstOrNull { it.startsWith("! Last modified:") }
            }
        } catch (e: IOException) {
            null
        } ?: return null
        val text = header.substringAfter(":").trim()
        return try {
            java.text.SimpleDateFormat("dd MMM yyyy HH:mm z", java.util.Locale.US).parse(text)?.time
        } catch (e: Exception) {
            null
        }
    }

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

    /** Rebuilds the engine from the current lists (after an update or a list switched on or off). */
    fun recompile() {
        engine = compile()
        generation++
        synchronized(switchCache) { switchCache.clear() }
    }

    private val compileLock = Any()

    private fun compile(): FilterEngine = synchronized(compileLock) {
        // The bundled snapshot counts as fresh, so the weekly job doesn't download it right away.
        if (!prefs.contains(KEY_UPDATED)) prefs.edit().putLong(KEY_UPDATED, System.currentTimeMillis()).apply()
        val t = SystemClock.elapsedRealtime()
        val builder = FilterEngine.Builder()
        for (list in lists().filter { it.enabled }) {
            val downloaded = File(dir, "${list.id}.txt")
            when {
                downloaded.isFile -> downloaded.bufferedReader().useLines { builder.addList(it, list.scriptletsOnly, trustedList(list)) }
                list.bundled -> context.assets.open("adblock/${list.id}.txt").bufferedReader().useLines { builder.addList(it, list.scriptletsOnly, trustedList(list)) }
            }
        }
        val built = builder.build()
        val tmp = File(dir, "filters.bin.tmp")
        tmp.outputStream().use { built.write(it) }
        tmp.renameTo(File(dir, COMPILED))
        prefs.edit().putString(KEY_STAMP, stamp()).apply()
        Log.i(TAG, "Compiled ${built.networkRuleCount} rules in ${SystemClock.elapsedRealtime() - t} ms")
        built
    }

    private fun loadCompiled(): FilterEngine? {
        val file = File(dir, COMPILED)
        if (!file.isFile || prefs.getString(KEY_STAMP, null) != stamp()) return null
        val t = SystemClock.elapsedRealtime()
        return try {
            file.inputStream().use { FilterEngine.read(it) }.also {
                Log.i(TAG, "Loaded ${it.networkRuleCount} rules in ${SystemClock.elapsedRealtime() - t} ms")
            }
        } catch (e: IOException) {
            null
        }
    }

    /** What the compiled file was built from; a new app version or other lists means rebuild. */
    private fun stamp(): String {
        val version = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        val lists = lists().filter { it.enabled }.joinToString(",") { "${it.id}:${File(dir, "${it.id}.txt").lastModified()}" }
        return "$version|$lists"
    }

    // endregion

    companion object {
        /** Links on the blocked page use this scheme; the WebView client handles them. */
        const val CONTINUE_SCHEME = "xdm-adblock"
        private const val TAG = "XDM.adblock"
        private const val READY_WAIT_MS = 1000L
        private const val COMPILED = "filters.bin"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_DISABLED = "disabled_lists"
        private const val KEY_ENABLED_LISTS = "enabled_lists"
        private const val KEY_CUSTOM = "custom_lists"
        private const val KEY_STAMP = "compiled_stamp"
        private const val KEY_UPDATED = "lists_updated"
        private const val KEY_FALLBACK = "hagezi_fallback"
        private const val STALE_DAYS = 7L
        private val HAGEZI_LISTS = listOf("hagezi-light", "hagezi-popupads")

        /** Used instead when HaGeZi goes stale: maintained since 2012, MIT, hosts-file format. */
        private const val FALLBACK_LIST = "stevenblack"

        private const val UBO = "https://ublockorigin.github.io/uAssets/filters/"

        /**
         * The lists XDM offers. The bundled ones are on by default; AdGuard Base already contains
         * EasyList and doubles the matching cost, so it is offered but off until switched on.
         */
        /** AdGuard's lists in their own syntax ("chromium" flavour), so AdGuard's scriptlets run. */
        private const val ADGUARD = "https://filters.adtidy.org/extension/chromium/filters/"
        private const val EASYLIST = "https://raw.githubusercontent.com/easylist/easylist/master/"
        private const val HAGEZI = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/adblock/"

        /**
         * The lists XDM offers: HaGeZi host lists for blocking; uBO's quick fixes and the
         * scriptlet rules of uBO filters against ad-block detectors and broken players;
         * EasyList's site-specific sections for ad paths and tidying pages; AdGuard Mobile Ads.
         * StevenBlack only stands in when HaGeZi goes stale (see [checkFallback]).
         */
        private val KNOWN = listOf(
            FilterList("hagezi-light", "HaGeZi Multi Light", HAGEZI + "light.txt", true, bundled = true),
            FilterList("hagezi-popupads", "HaGeZi Pop-Up Ads", HAGEZI + "popupads.txt", true, bundled = true),
            FilterList("ubo-quick-fixes", "uBlock filters – Quick fixes", UBO + "quick-fixes.txt", true, bundled = true),
            FilterList("ubo-scriptlets", "uBlock filters – detector fixes", UBO + "filters.txt", true, bundled = true, scriptletsOnly = true),
            FilterList(
                "easylist-site-hide", "EasyList – site tidy-up",
                EASYLIST + "easylist/easylist_specific_hide.txt", true, bundled = true,
            ),
            FilterList("easylist-site-block", "EasyList – site ad paths", EASYLIST + "easylist/easylist_specific_block.txt", true, bundled = true),
            FilterList("easylist-adult-block", "EasyList – adult site ad paths", EASYLIST + "easylist_adult/adult_specific_block.txt", true, bundled = true),
            FilterList("easylist-adult-hide", "EasyList – adult site tidy-up", EASYLIST + "easylist_adult/adult_specific_hide.txt", true, bundled = true),
            FilterList("adguard-mobile", "AdGuard Mobile Ads", ADGUARD + "11_optimized.txt", true, bundled = true),
            FilterList("adguard-base", "AdGuard Base", ADGUARD + "2_optimized.txt", false, bundled = false, defaultOn = false),
            FilterList("hagezi-pro-mini", "HaGeZi Multi Pro mini", HAGEZI + "pro.mini.txt", false, bundled = false, defaultOn = false),
            FilterList("hagezi-pro-plus-mini", "HaGeZi Multi Pro++ mini", HAGEZI + "pro.plus.mini.txt", false, bundled = false, defaultOn = false),
            FilterList(FALLBACK_LIST, "StevenBlack hosts (fallback)", "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts", false, bundled = false, defaultOn = false, automatic = true),
        )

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
            val url = request.url.toString()
            // A video player asking what ad to play gets "none"; an empty 200 can leave it waiting
            // at the ad's countdown forever.
            if (type and (RequestType.XHR or RequestType.OTHER or RequestType.UNKNOWN) != 0 && AD_XML.containsMatchIn(url)) {
                val doc = if (url.contains("vmap", ignoreCase = true)) EMPTY_VMAP else EMPTY_VAST
                return WebResourceResponse("application/xml", "utf-8", 200, "OK", headers, ByteArrayInputStream(doc.toByteArray()))
            }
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
