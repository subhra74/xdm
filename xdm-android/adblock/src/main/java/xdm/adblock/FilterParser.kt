// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

/**
 * A scriptlet rule, `domains##+js(name, args...)` (or `#@#+js(...)` to cancel one). Only
 * `nowoif` is supported: the page's `window.open` refuses URLs matching its first argument.
 */
class ScriptletFilter internal constructor(
    val args: List<String>,
    val includeDomains: Array<String>?,
    val excludeDomains: Array<String>?,
    val isException: Boolean,
)

/** An element hiding rule: `domains##selector`, or `domains#@#selector` to cancel one. */
class CosmeticFilter internal constructor(
    val selector: String,
    val includeDomains: Array<String>?,
    val excludeDomains: Array<String>?,
    val isException: Boolean,
)

/**
 * Reads Adblock Plus / uBlock Origin list lines. Rules this engine can't honour are skipped
 * rather than approximated in a way that could block more than the author meant: regex rules,
 * scriptlets and procedural cosmetic filters, and options such as `$csp` or `$removeparam`.
 */
object FilterParser {
    /** Options that change what a rule does beyond block/allow; such rules are skipped. */
    private val UNSUPPORTED_OPTIONS = setOf(
        "csp", "removeparam", "queryprune", "rewrite", "replace", "header", "permissions", "urltransform",
        "uritransform", "redirect-rule", "cookie", "hls", "jsonprune", "inline-script", "inline-font",
        "to", "denyallow", "method", "webrtc", "genericblock", "popunder", "empty", "mp4", "urlskip",
        "network", "app", "stealth", "content", "extension", "jsinject", "specifichide", "shide",
    )

    /** Procedural or action pseudo-classes no browser understands in a style sheet. */
    private val PROCEDURAL = listOf(
        ":-abp-", ":has-text(", ":xpath(", ":matches-css", ":upward(", ":remove(", ":style(", ":min-text-length(",
        ":watch-attr(", ":matches-path(", ":others(", ":if(", ":if-not(", ":nth-ancestor(", ":contains(",
        ":matches-attr(", ":matches-prop(", ":remove-attr(", ":remove-class(", ":matches-media(", ":shadow(",
    )

    /** A parsed line: a [NetworkFilter], a [CosmeticFilter], or null for comments and skipped rules. */
    fun parse(rawLine: String): Any? {
        val line = rawLine.trim()
        if (line.isEmpty() || line[0] == '!' || line[0] == '[') return null
        val hash = cosmeticSeparator(line)
        if (hash >= 0) return parseCosmetic(line, hash)
        return parseNetwork(line)
    }

    /** Index of the `#` that starts a cosmetic separator (`##`, `#@#`, `#?#`, ...), or -1. */
    private fun cosmeticSeparator(line: String): Int {
        var i = line.indexOf('#')
        while (i >= 0 && i + 1 < line.length) {
            val next = line[i + 1]
            if (next == '#' || ((next == '@' || next == '?' || next == '$' || next == '%') && line.indexOf('#', i + 1) in i + 2..i + 3)) {
                return i
            }
            i = line.indexOf('#', i + 1)
        }
        return -1
    }

    /** Names uBO and AdGuard lists use for the window.open scriptlet. */
    private val NOWOIF = setOf("nowoif", "no-window-open-if", "prevent-window-open", "window.open-defuser")

    private fun parseCosmetic(line: String, hash: Int): Any? {
        val marker = line.substring(hash, line.indexOf('#', hash + 1) + 1)
        val exception = when (marker) {
            "##" -> false
            "#@#" -> true
            else -> return null // #?#, #$#, #%#: procedural, CSS injection or scripts
        }
        val selector = line.substring(hash + marker.length).trim()
        if (selector.startsWith("+js(") && selector.endsWith(")")) return parseScriptlet(line.substring(0, hash), selector, exception)
        if (selector.isEmpty() || selector[0] == '+' || selector[0] == '^') return null // other scriptlets, ##^ HTML filters
        if (PROCEDURAL.any { selector.contains(it) }) return null
        if (selector.contains('{') || selector.contains('}')) return null
        val (include, exclude) = domains(line.substring(0, hash), ',')
        return CosmeticFilter(selector, include, exclude, exception)
    }

    private fun parseScriptlet(domainSpec: String, selector: String, exception: Boolean): ScriptletFilter? {
        val parts = splitArgs(selector.substring(4, selector.length - 1))
        val (include, exclude) = domains(domainSpec, ',')
        // `site#@#+js()` cancels every scriptlet on the site.
        if (parts.isEmpty() || parts[0].isEmpty()) return if (exception) ScriptletFilter(emptyList(), include, exclude, true) else null
        if (parts[0].removeSuffix(".js") !in NOWOIF) return null
        // Rules for every site must be exceptions; a list can't run a scriptlet everywhere.
        if (include == null && !exception) return null
        return ScriptletFilter(parts.drop(1), include, exclude, exception)
    }

    /** Arguments separated by commas; `\,` is a literal comma, and surrounding quotes go. */
    private fun splitArgs(text: String): List<String> {
        val out = ArrayList<String>()
        val current = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length && text[i + 1] == ',') {
                current.append(',')
                i += 2
                continue
            }
            if (c == ',') {
                out += unquote(current.toString().trim())
                current.setLength(0)
            } else {
                current.append(c)
            }
            i++
        }
        if (current.isNotBlank() || out.isNotEmpty()) out += unquote(current.toString().trim())
        return out
    }

    private fun unquote(s: String): String =
        if (s.length >= 2 && (s[0] == '"' || s[0] == '\'' || s[0] == '`') && s.last() == s[0]) s.substring(1, s.length - 1) else s

    private fun parseNetwork(line: String): NetworkFilter? {
        var flags = 0
        var body = line
        if (body.startsWith("@@")) {
            flags = flags or NetworkFilter.EXCEPTION
            body = body.substring(2)
        }
        var types = 0
        var notTypes = 0
        var include: Array<String>? = null
        var exclude: Array<String>? = null
        val dollar = optionsStart(body)
        if (dollar >= 0) {
            for (raw in body.substring(dollar + 1).split(',')) {
                val option = raw.trim()
                if (option.isEmpty()) continue
                val negated = option.startsWith('~')
                val name = option.removePrefix("~").substringBefore('=').lowercase()
                val value = option.substringAfter('=', "")
                when (name) {
                    "third-party", "3p" -> flags = flags or (if (negated) NetworkFilter.FIRST_PARTY else NetworkFilter.THIRD_PARTY)
                    "first-party", "1p", "strict1p" -> flags = flags or (if (negated) NetworkFilter.THIRD_PARTY else NetworkFilter.FIRST_PARTY)
                    "strict3p" -> flags = flags or NetworkFilter.THIRD_PARTY
                    "domain", "from" -> domains(value, '|').let { include = it.first; exclude = it.second }
                    "important" -> flags = flags or NetworkFilter.IMPORTANT
                    "match-case" -> flags = flags or NetworkFilter.MATCH_CASE
                    "badfilter" -> return BadFilterMarker.wrap(line, body.substring(0, dollar), option)
                    "redirect" -> Unit // blocks; the replacement resource isn't served
                    "elemhide", "ehide" -> flags = flags or NetworkFilter.PAGE_ELEMHIDE
                    "generichide", "ghide" -> flags = flags or NetworkFilter.PAGE_GENERICHIDE
                    else -> {
                        if (name in UNSUPPORTED_OPTIONS) return null
                        val type = RequestType.fromOption(name)
                        if (type == 0) return null
                        if (negated) notTypes = notTypes or type else types = types or type
                        if (type == RequestType.DOCUMENT && !negated) flags = flags or NetworkFilter.PAGE_DOCUMENT
                    }
                }
            }
            body = body.substring(0, dollar)
        }
        val exception = flags and NetworkFilter.EXCEPTION != 0
        // Page switches only mean something on exceptions (@@||site^$generichide); $document on a
        // block rule just means "block the page itself".
        if (!exception && flags and (NetworkFilter.PAGE_ELEMHIDE or NetworkFilter.PAGE_GENERICHIDE) != 0) return null
        if (!exception) flags = flags and NetworkFilter.PAGE_DOCUMENT.inv()
        var typeMask = if (types == 0) RequestType.DEFAULT else types
        if (notTypes != 0) typeMask = typeMask and notTypes.inv()
        // Page switches are checked against the page's own URL, whatever its other types say.
        if (flags and NetworkFilter.PAGE_MASK != 0) typeMask = RequestType.ALL
        if (typeMask == 0) return null

        if (body.length >= 2 && body[0] == '/' && body.last() == '/') return null // regex rules
        if (body.startsWith("||")) {
            flags = flags or NetworkFilter.HOST_ANCHOR
            body = body.substring(2)
        } else if (body.startsWith("|")) {
            flags = flags or NetworkFilter.START_ANCHOR
            body = body.substring(1)
        }
        if (body.endsWith("|") && !body.endsWith("\\|")) {
            flags = flags or NetworkFilter.END_ANCHOR
            body = body.substring(0, body.length - 1)
        }
        // Leading or trailing wildcards add nothing to a substring match.
        if (flags and (NetworkFilter.HOST_ANCHOR or NetworkFilter.START_ANCHOR) == 0) body = body.trimStart('*')
        if (flags and NetworkFilter.END_ANCHOR == 0) body = body.trimEnd('*')
        if (body.isEmpty() && include == null && flags and NetworkFilter.PAGE_MASK == 0) return null
        if (flags and NetworkFilter.MATCH_CASE == 0) body = body.lowercase()
        return NetworkFilter(line, body, flags, typeMask, include, exclude)
    }

    /** Index of the `$` that starts the options, or -1. A `$` inside a URL path isn't one. */
    private fun optionsStart(body: String): Int {
        val dollar = body.lastIndexOf('$')
        if (dollar <= 0) return if (dollar == 0 && body.length > 1) 0 else -1
        val options = body.substring(dollar + 1)
        return if (options.isNotEmpty() && options.none { it == '/' || it == '^' || it == '*' && !options.contains('=') }) dollar else -1
    }

    /** "a.com,~b.a.com" into included and excluded domains (null when empty). */
    private fun domains(spec: String, separator: Char): Pair<Array<String>?, Array<String>?> {
        if (spec.isBlank()) return null to null
        val include = ArrayList<String>()
        val exclude = ArrayList<String>()
        for (raw in spec.split(separator)) {
            val d = raw.trim().lowercase()
            if (d.isEmpty()) continue
            if (d.startsWith('~')) exclude += d.substring(1) else include += d
        }
        return include.takeIf { it.isNotEmpty() }?.toTypedArray() to exclude.takeIf { it.isNotEmpty() }?.toTypedArray()
    }
}

/**
 * A `$badfilter` rule cancels the rule with the same text minus that option; the parser hands
 * it back as a filter whose text is the cancelled rule's, flagged so the engine drops both.
 */
internal object BadFilterMarker {
    const val PREFIX = "\u0000badfilter:"

    fun wrap(line: String, body: String, option: String): NetworkFilter {
        val options = line.substringAfterLast('$').split(',').filter { it.trim() != option }
        val target = if (options.isEmpty()) line.substringBeforeLast('$') else line.substringBeforeLast('$') + "$" + options.joinToString(",")
        return NetworkFilter(PREFIX + target, body, 0, 0, null, null)
    }
}
