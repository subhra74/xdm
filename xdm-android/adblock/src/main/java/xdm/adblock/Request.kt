// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

/** Request types as bit flags, so a filter's allowed types are one int. */
object RequestType {
    const val DOCUMENT = 1
    const val SUBDOCUMENT = 2
    const val SCRIPT = 4
    const val STYLESHEET = 8
    const val IMAGE = 16
    const val MEDIA = 32
    const val FONT = 64
    const val XHR = 128
    const val WEBSOCKET = 256
    const val PING = 512
    const val OTHER = 1024
    const val POPUP = 2048

    const val ALL = 4095

    /** Filters without type options apply to everything except whole pages and popups. */
    const val DEFAULT = ALL and DOCUMENT.inv() and POPUP.inv()

    /** What a request may be when nothing tells its type (a fetch to an extension-less URL). */
    const val UNKNOWN = SCRIPT or XHR or OTHER or PING

    internal fun fromOption(name: String): Int = when (name) {
        "document", "doc" -> DOCUMENT
        "subdocument", "frame" -> SUBDOCUMENT
        "script" -> SCRIPT
        "stylesheet", "css" -> STYLESHEET
        "image" -> IMAGE
        "media" -> MEDIA
        "font" -> FONT
        "xmlhttprequest", "xhr" -> XHR
        "websocket" -> WEBSOCKET
        "ping", "beacon" -> PING
        "other", "object", "object-subrequest" -> OTHER
        "popup" -> POPUP
        "all" -> ALL
        else -> 0
    }
}

/** One request to check: the URL, its type and the page (top document) that made it. */
class Request(url: String, val type: Int, pageUrl: String?) {
    val url: String = url.lowercase()
    val originalUrl: String = url
    internal val hostStart: Int
    internal val hostEnd: Int
    val host: String
    val pageHost: String?
    val thirdParty: Boolean

    init {
        val hostRange = hostRange(this.url)
        hostStart = hostRange.first
        hostEnd = hostRange.last + 1
        host = if (hostEnd > hostStart) this.url.substring(hostStart, hostEnd) else ""
        pageHost = pageUrl?.lowercase()?.let { page -> hostRange(page).let { if (it.isEmpty()) null else page.substring(it.first, it.last + 1) } }
        thirdParty = pageHost != null && Domains.base(host) != Domains.base(pageHost)
    }

    /** [Hash64] of each distinct alphanumeric run of the URL (two chars or more), the keys of compiled token tables. */
    internal val tokenHashes: LongArray by lazy(LazyThreadSafetyMode.NONE) {
        val text = this.url
        var out = LongArray(24)
        var n = 0
        var i = 0
        while (i < text.length) {
            if (!Tokens.isTokenChar(text[i])) {
                i++
                continue
            }
            val start = i
            while (i < text.length && Tokens.isTokenChar(text[i])) i++
            if (i - start < 2) continue
            val h = Hash64.of(text, start, i)
            var seen = false
            for (k in 0 until n) if (out[k] == h) {
                seen = true
                break
            }
            if (seen) continue
            if (n == out.size) out = out.copyOf(n * 2)
            out[n++] = h
        }
        out.copyOf(n)
    }

    /** [Hash64] of the host and each parent domain, longest first. */
    internal val hostHashes: LongArray by lazy(LazyThreadSafetyMode.NONE) { Hash64.suffixes(host) }

    /** [Hash64] of the page's host, its parent domains and its `name.*` entity form. */
    internal val pageHostHashes: LongArray by lazy(LazyThreadSafetyMode.NONE) {
        // `$domain=` checks the page, or the request's own host when there is no page.
        val page = pageHost ?: host
        val suffixes = Hash64.suffixes(page)
        val out = suffixes.copyOf(suffixes.size + 1)
        out[suffixes.size] = Hash64.of(Domains.base(page).substringBefore('.') + ".*")
        out
    }

    /** The [i]th entry of [hostHashes] as text. */
    internal fun hostSuffix(i: Int): String {
        var start = 0
        repeat(i) { start = host.indexOf('.', start) + 1 }
        return host.substring(start)
    }

    private companion object {
        fun hostRange(url: String): IntRange {
            val scheme = url.indexOf("://")
            if (scheme < 0) return IntRange.EMPTY
            var start = scheme + 3
            var end = start
            while (end < url.length && url[end] != '/' && url[end] != '?' && url[end] != '#') end++
            val at = url.lastIndexOf('@', end - 1)
            if (at >= start) start = at + 1
            if (start < end && url[start] == '[') {
                val close = url.indexOf(']', start)
                if (close in start until end) return start..close
            }
            val colon = url.indexOf(':', start)
            if (colon in start until end) end = colon
            return start until end
        }
    }
}

internal object Tokens {
    fun isTokenChar(c: Char) = c in 'a'..'z' || c in '0'..'9' || c == '%' || c in 'A'..'Z'
}

object Domains {
    /** Second-level labels under country domains that are registries, not sites (co.uk, com.au, ...). */
    private val REGISTRY_LABELS = setOf(
        "co", "com", "net", "org", "gov", "edu", "ac", "or", "ne", "go", "gob", "gouv", "mil", "nic",
        "ltd", "plc", "sch", "nhs", "gen", "ind", "firm", "biz", "info", "nom", "web", "med", "res",
    )

    /**
     * The registrable part of [host] ("news.example.co.uk" -> "example.co.uk"), close enough to
     * tell first- from third-party requests without the full public suffix list.
     */
    fun base(host: String): String {
        if (host.isEmpty() || host[0] == '[' || host.last().isDigit()) return host
        val last = host.lastIndexOf('.')
        if (last <= 0) return host
        val second = host.lastIndexOf('.', last - 1)
        if (second < 0) return host
        val sld = host.substring(second + 1, last)
        val tld = host.length - last - 1
        if (tld == 2 && sld in REGISTRY_LABELS) {
            val third = host.lastIndexOf('.', second - 1)
            return if (third < 0) host else host.substring(third + 1)
        }
        return host.substring(second + 1)
    }

    /** [host] itself and every parent domain: a.b.example.com, b.example.com, example.com, com. */
    inline fun forEachSuffix(host: String, action: (String) -> Unit) {
        var start = 0
        while (true) {
            action(if (start == 0) host else host.substring(start))
            val dot = host.indexOf('.', start)
            if (dot < 0) return
            start = dot + 1
        }
    }

    private val regexes = java.util.concurrent.ConcurrentHashMap<String, Regex>()

    /** A `/regex/` domain entry as a regex (cached); one that doesn't compile matches nothing. */
    fun regex(domain: String): Regex = regexes.getOrPut(domain) {
        try {
            Regex(domain.substring(1, domain.length - 1))
        } catch (e: Exception) {
            Regex("(?!)")
        }
    }

    fun isRegex(domain: String) = domain.length > 2 && domain[0] == '/' && domain.last() == '/'

    /** Whether [host] is [domain] or a subdomain of it; "name.*" matches any public suffix, "/re/" is a regex. */
    fun matches(host: String, domain: String): Boolean {
        if (isRegex(domain)) return regex(domain).containsMatchIn(host)
        if (domain.endsWith(".*")) return base(host).startsWith(domain.substring(0, domain.length - 1))
        return host == domain || (host.length > domain.length && host.endsWith(domain) && host[host.length - domain.length - 1] == '.')
    }
}
