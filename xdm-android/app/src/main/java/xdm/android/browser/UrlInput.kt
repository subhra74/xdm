// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import java.net.URLEncoder

/** Turns what the user typed in the address bar into a URL, and a URL into what the bar shows. */
object UrlInput {
    const val GOOGLE_SEARCH = "https://www.google.com/search?q="

    /** Schemes the address bar loads as typed; anything else (javascript:, file:, intent:, ...) is searched for. */
    private val TYPED_SCHEMES = setOf("http", "https", "about", "data")
    private val SCHEME = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):")
    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val LABEL = Regex("^[a-zA-Z0-9]([a-zA-Z0-9-]*[a-zA-Z0-9])?$")
    private val TLD = Regex("^([a-zA-Z]{2,63}|xn--[a-zA-Z0-9-]{1,59})$")

    /** The URL to load for [input], or "" for blank input. Search goes to [searchUrl] + the query. */
    fun toUrl(input: String, searchUrl: String = GOOGLE_SEARCH): String {
        val text = input.trim()
        if (text.isEmpty()) return ""
        SCHEME.find(text)?.let { match ->
            if (match.groupValues[1].lowercase() in TYPED_SCHEMES) return text
        }
        hostOf(text)?.let { host ->
            val local = host == "localhost" || IPV4.matches(host) || host.startsWith("[")
            return (if (local) "http://" else "https://") + text
        }
        return searchUrl + URLEncoder.encode(text, "UTF-8")
    }

    /** The host part of [text] when it reads as host[:port][/path], else null. */
    internal fun hostOf(text: String): String? {
        if (text.any { it.isWhitespace() }) return null
        var host = text.substringBefore('/').substringBefore('?').substringBefore('#')
        if (host.contains('@')) return null
        if (host.startsWith("[")) return if (host.contains("]")) host.substringBefore(']') + "]" else null
        val colon = host.lastIndexOf(':')
        if (colon >= 0) {
            val port = host.substring(colon + 1)
            if (port.isEmpty() || port.length > 5 || !port.all { it.isDigit() }) return null
            host = host.substring(0, colon)
        }
        if (host.equals("localhost", ignoreCase = true)) return "localhost"
        if (IPV4.matches(host)) return host
        val labels = host.split('.')
        if (labels.size < 2) return null
        if (!labels.all { LABEL.matches(it) }) return null
        if (!TLD.matches(labels.last())) return null
        return host.lowercase()
    }

    /** What the address bar shows while it isn't being edited: just the host for web pages. */
    fun display(url: String): String {
        val scheme = SCHEME.find(url)?.groupValues?.get(1)?.lowercase()
        if (scheme != "http" && scheme != "https") return url
        val rest = url.substringAfter("://")
        val host = rest.substringBefore('/').substringBefore('?').substringBefore('#').substringAfter('@')
        return host.removePrefix("www.").ifEmpty { url }
    }

    fun isSecure(url: String): Boolean = url.startsWith("https://", ignoreCase = true)

    fun isWeb(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)
}

object UserAgents {
    private val CHROME = Regex("Chrome/[\\d.]+")

    /**
     * A desktop Chrome user agent built from the WebView's own, so sites that sniff for phones
     * serve their desktop pages. The Chrome version is kept so feature checks stay honest.
     */
    fun desktop(mobile: String): String {
        val chrome = CHROME.find(mobile)?.value ?: "Chrome/120.0.0.0"
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) $chrome Safari/537.36"
    }
}
