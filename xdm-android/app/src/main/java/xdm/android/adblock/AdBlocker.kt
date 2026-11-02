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
    class FilterList(val id: String, val title: String, val url: String, val enabled: Boolean, val bundled: Boolean, val defaultOn: Boolean = true)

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
        engine.shouldBlock(xdm.adblock.Request(url.toString(), type, page)) ?: return null
        return if (type == RequestType.DOCUMENT) blockedPage(url.toString()) else blockedResponse(request, type)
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

    /**
     * The `nowoif` rules for a frame on [frameHost] in [pageUrl]. Never waits for the engine:
     * this is asked on the main thread as each frame starts, and a late answer only means the
     * page's first window.open calls go through the popup holding instead.
     */
    fun windowOpenRules(pageUrl: String, frameHost: String): List<List<String>> {
        if (!siteEnabled(pageUrl)) return emptyList()
        val engine = engine ?: return emptyList()
        if (pageSwitches(engine, pageUrl) and FilterEngine.PAGE_DISABLED != 0) return emptyList()
        return engine.windowOpenRules(frameHost)
    }

    /** Element hiding CSS for a frame of [pageUrl]; generic rules go to the top frame only. */
    fun elementHidingCss(pageUrl: String, frameHost: String, mainFrame: Boolean): String {
        if (!siteEnabled(pageUrl)) return ""
        val engine = engineOrWait() ?: return ""
        val switches = pageSwitches(engine, pageUrl)
        if (switches and (FilterEngine.PAGE_DISABLED or FilterEngine.PAGE_NO_ELEMHIDE) != 0) return ""
        val generic = mainFrame && switches and FilterEngine.PAGE_NO_GENERIC_ELEMHIDE == 0
        return engine.elementHidingCss(frameHost, generic)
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
        val known = KNOWN.map { FilterList(it.id, it.title, it.url, on(it), it.bundled, it.defaultOn) }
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

    /** Whether a list is switched on that isn't in the APK and hasn't been downloaded yet. */
    fun needsDownload(): Boolean = lists().any { it.enabled && !it.bundled && !File(dir, "${it.id}.txt").isFile }

    /** Whether the lists are old enough for the weekly job to download them again. */
    fun isUpdateDue(): Boolean =
        System.currentTimeMillis() - prefs.getLong(KEY_UPDATED, 0) > TimeUnit.DAYS.toMillis(6)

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
        client.connectionPool.evictAll()
        if (updated > 0 && !missingOnly) prefs.edit().putLong(KEY_UPDATED, System.currentTimeMillis()).apply()
        recompile()
        return updated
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
                downloaded.isFile -> downloaded.bufferedReader().useLines { builder.addList(it) }
                list.bundled -> context.assets.open("adblock/${list.id}.txt").bufferedReader().useLines { builder.addList(it) }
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

        private const val UBO = "https://ublockorigin.github.io/uAssets/filters/"

        /**
         * The lists XDM offers. The bundled ones are on by default; AdGuard Base already contains
         * EasyList and doubles the matching cost, so it is offered but off until switched on.
         */
        private val KNOWN = listOf(
            FilterList("easylist", "EasyList", "https://easylist.to/easylist/easylist.txt", true, bundled = true),
            FilterList("easyprivacy", "EasyPrivacy", "https://easylist.to/easylist/easyprivacy.txt", true, bundled = true),
            FilterList("ubo-filters", "uBlock filters", UBO + "filters.txt", true, bundled = true),
            FilterList("ubo-badware", "uBlock filters – Badware risks", UBO + "badware.txt", true, bundled = true),
            FilterList("ubo-privacy", "uBlock filters – Privacy", UBO + "privacy.txt", true, bundled = true),
            FilterList("adguard-base", "AdGuard Base", "https://filters.adtidy.org/extension/ublock/filters/2.txt", false, bundled = false, defaultOn = false),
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
        private fun blockedResponse(request: WebResourceRequest, type: Int): WebResourceResponse {
            val origin = request.requestHeaders?.entries?.firstOrNull { it.key.equals("Origin", true) }?.value
            val headers = HashMap<String, String>()
            if (!TextUtils.isEmpty(origin)) {
                headers["Access-Control-Allow-Origin"] = origin!!
                headers["Access-Control-Allow-Credentials"] = "true"
            } else {
                headers["Access-Control-Allow-Origin"] = "*"
            }
            headers["Cache-Control"] = "no-store"
            val (mime, body) = when (type) {
                RequestType.IMAGE -> "image/gif" to PIXEL
                RequestType.SUBDOCUMENT -> "text/html" to ByteArray(0)
                RequestType.SCRIPT -> "text/javascript" to ByteArray(0)
                RequestType.STYLESHEET -> "text/css" to ByteArray(0)
                else -> "text/plain" to ByteArray(0)
            }
            return WebResourceResponse(mime, "utf-8", 200, "OK", headers, ByteArrayInputStream(body))
        }
    }
}
