// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

/**
 * A network rule in Adblock Plus / uBlock Origin syntax: a URL pattern with `*` (anything) and
 * `^` (a separator or the end), optional anchors (`||` domain, `|` start or end), and options.
 */
class NetworkFilter internal constructor(
    /** The rule as written, for `$badfilter` and diagnostics. */
    val text: String,
    internal val pattern: String,
    internal val flags: Int,
    internal val types: Int,
    internal val includeDomains: Array<String>?,
    internal val excludeDomains: Array<String>?,
    /** `$redirect=` / `$redirect-rule=`: the stand-in resource a blocked request gets instead. */
    internal val redirect: String? = null,
) {
    val isException: Boolean get() = flags and EXCEPTION != 0
    val isImportant: Boolean get() = flags and IMPORTANT != 0

    fun matches(request: Request): Boolean {
        if (types and request.type == 0) return false
        if (flags and THIRD_PARTY != 0 && !request.thirdParty) return false
        if (flags and FIRST_PARTY != 0 && request.thirdParty) return false
        if (!domainsAllow(request.pageHost ?: request.host)) return false
        return patternMatches(request)
    }

    internal fun domainsAllow(pageHost: String): Boolean {
        excludeDomains?.let { excluded -> if (excluded.any { Domains.matches(pageHost, it) }) return false }
        val included = includeDomains ?: return true
        return included.any { Domains.matches(pageHost, it) }
    }

    internal fun patternMatches(request: Request): Boolean = patternMatches(pattern, flags, request)

    override fun toString() = text

    internal companion object {
        const val HOST_ANCHOR = 1
        const val START_ANCHOR = 2
        const val END_ANCHOR = 4
        const val EXCEPTION = 8
        const val IMPORTANT = 16
        const val MATCH_CASE = 32
        const val THIRD_PARTY = 64
        const val FIRST_PARTY = 128

        /** Exception-only page switches: no blocking, no element hiding, no generic element hiding. */
        const val PAGE_DOCUMENT = 256
        const val PAGE_ELEMHIDE = 512
        const val PAGE_GENERICHIDE = 1024
        const val PAGE_MASK = PAGE_DOCUMENT or PAGE_ELEMHIDE or PAGE_GENERICHIDE

        /** `$redirect-rule=`: names a stand-in for requests something else blocks; doesn't block itself. */
        const val REDIRECT_ONLY = 2048

        /** `^`: anything but a letter, digit or one of `_-.%`. The end of the URL is handled by [match]. */
        fun isSeparator(c: Char) = !(c in 'a'..'z' || c in '0'..'9' || c in 'A'..'Z' || c == '_' || c == '-' || c == '.' || c == '%')

        /**
         * Whether a rule's [pattern] (with its anchor [flags]) matches the request's URL. Takes any
         * [CharSequence], so compiled lists can match a pattern straight from their buffer.
         */
        fun patternMatches(pattern: CharSequence, flags: Int, request: Request): Boolean {
            val url = if (flags and MATCH_CASE != 0) request.originalUrl else request.url
            val endAnchor = flags and END_ANCHOR != 0
            when {
                flags and HOST_ANCHOR != 0 -> {
                    if (request.hostEnd <= request.hostStart) return false
                    var i = request.hostStart
                    while (i < request.hostEnd) {
                        if ((i == request.hostStart || url[i - 1] == '.') && match(pattern, url, i, endAnchor)) return true
                        i++
                    }
                    return false
                }
                flags and START_ANCHOR != 0 -> return match(pattern, url, 0, endAnchor)
                else -> {
                    // Jump between occurrences of the pattern's leading literal instead of trying every offset.
                    var literalEnd = 0
                    while (literalEnd < pattern.length && pattern[literalEnd] != '*' && pattern[literalEnd] != '^') literalEnd++
                    if (literalEnd == 0) {
                        for (start in 0..url.length) if (match(pattern, url, start, endAnchor)) return true
                        return false
                    }
                    var start = indexOf(url, pattern, literalEnd, 0)
                    while (start >= 0) {
                        if (match(pattern, url, start, endAnchor)) return true
                        start = indexOf(url, pattern, literalEnd, start + 1)
                    }
                    return false
                }
            }
        }

        /** Where the first [length] chars of [pattern] occur in [text] from [from], or -1. */
        private fun indexOf(text: String, pattern: CharSequence, length: Int, from: Int): Int {
            val first = pattern[0]
            var i = text.indexOf(first, from)
            val last = text.length - length
            while (i in 0..last) {
                var k = 1
                while (k < length && text[i + k] == pattern[k]) k++
                if (k == length) return i
                i = text.indexOf(first, i + 1)
            }
            return -1
        }

        /** Glob match of [pattern] against [text] from [start]; prefix match unless [endAnchor]. */
        fun match(pattern: CharSequence, text: String, start: Int, endAnchor: Boolean): Boolean {
            var p = 0
            var t = start
            var starP = -1
            var starT = -1
            while (t < text.length) {
                if (p < pattern.length) {
                    val c = pattern[p]
                    if (c == '*') {
                        starP = p++
                        starT = t
                        continue
                    }
                    if (if (c == '^') isSeparator(text[t]) else c == text[t]) {
                        p++
                        t++
                        continue
                    }
                } else if (!endAnchor) {
                    return true
                }
                if (starP < 0) return false
                p = starP + 1
                t = ++starT
            }
            // At the end of the text only `*` and `^` (which matches the end) may remain.
            while (p < pattern.length && (pattern[p] == '*' || pattern[p] == '^')) p++
            return p == pattern.length
        }
    }
}
