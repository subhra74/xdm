// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Matches requests against compiled filter lists and builds element hiding CSS.
 *
 * Lookup: rules that are just `||host^` live in hash sets (host lists); every other rule
 * is filed under its rarest token, so a request only checks the rules whose token occurs in its
 * URL. Immutable and thread-safe once built.
 */
class FilterEngine private constructor(
    private val blockHosts: HashSet<String>,
    private val allowHosts: HashSet<String>,
    private val important: TokenIndex,
    private val block: TokenIndex,
    private val allow: TokenIndex,
    private val pageExceptions: List<NetworkFilter>,
    private val cosmetic: CosmeticIndex,
    private val scriptlets: ScriptletIndex,
    private val redirects: TokenIndex,
    private val compiled: Compiled,
) {
    /** The stand-in resource named by a `$redirect` / `$redirect-rule` rule for [request], if any. */
    fun redirectFor(request: Request): String? = redirects.find(request)?.redirect

    /** The rule that blocks [request], or null if it may load. */
    fun shouldBlock(request: Request): NetworkFilter? {
        important.find(request)?.let { return it }
        // Plain `||host^` rules come from host (DNS) lists: a listed host is blocked for every
        // request, whole pages and popups included.
        val hostRule = request.type and RequestType.ALL != 0
        val blocked = (if (hostRule) hostMatch(blockHosts, request.host)?.let(::hostFilter) else null) ?: block.find(request) ?: return null
        if (hostRule && hostMatch(allowHosts, request.host) != null) return null
        if (allow.find(request) != null) return null
        return blocked
    }

    /**
     * Exceptions that switch features off for a whole page: a bit set of [PAGE_DISABLED]
     * (`$document`), [PAGE_NO_ELEMHIDE] and [PAGE_NO_GENERIC_ELEMHIDE].
     */
    fun pageSwitches(pageUrl: String): Int {
        val page = Request(pageUrl, RequestType.DOCUMENT, pageUrl)
        var switches = 0
        for (filter in pageExceptions) {
            if (!filter.matches(page)) continue
            if (filter.flags and NetworkFilter.PAGE_DOCUMENT != 0) switches = switches or PAGE_DISABLED
            if (filter.flags and NetworkFilter.PAGE_ELEMHIDE != 0) switches = switches or PAGE_NO_ELEMHIDE
            if (filter.flags and NetworkFilter.PAGE_GENERICHIDE != 0) switches = switches or PAGE_NO_GENERIC_ELEMHIDE
        }
        return switches
    }

    /** Element hiding CSS for a page on [host]; [generic] adds the rules that apply to every site. */
    fun elementHidingCss(host: String, generic: Boolean): String = cosmetic.css(host.lowercase(), generic)

    /** The scriptlets to run in a frame on [host]: each rule's args start with the scriptlet's name. */
    fun scriptletRules(host: String): List<ScriptletFilter> = scriptlets.rules(host.lowercase())

    val networkRuleCount: Int get() = compiled.network.size + compiled.blockHosts.size + compiled.allowHosts.size
    val cosmeticRuleCount: Int get() = compiled.cosmetic.size

    /** Writes the compiled lists, which [read] loads back without parsing any filter text. */
    fun write(output: OutputStream) = compiled.write(output)

    /** Plain host rules are kept as strings; this rebuilds one for the caller to report. */
    private fun hostFilter(host: String) =
        NetworkFilter("||$host^", "$host^", NetworkFilter.HOST_ANCHOR, RequestType.DEFAULT, null, null)

    private fun hostMatch(hosts: HashSet<String>, host: String): String? {
        if (hosts.isEmpty() || host.isEmpty()) return null
        Domains.forEachSuffix(host) { if (it in hosts) return it }
        return null
    }

    class Builder {
        private val network = ArrayList<NetworkFilter>()
        private val cosmetic = ArrayList<CosmeticFilter>()
        private val scriptlets = ArrayList<ScriptletFilter>()
        private val badFilters = HashSet<String>()

        /**
         * Adds a list; [scriptletsOnly] keeps just its scriptlet rules, [trusted] lets them use
         * `trusted-*` scriptlets. Hosts-file lines count as `||host^`.
         */
        fun addList(lines: Sequence<String>, scriptletsOnly: Boolean = false, trusted: Boolean = false): Builder {
            for (raw in Preprocessor.filter(lines)) {
                if (scriptletsOnly && !raw.contains("#+js(") && !raw.contains("#%#//scriptlet(")) continue
                val line = FilterParser.hostsLine(raw) ?: raw
                when (val rule = FilterParser.parse(line, trusted)) {
                    is NetworkFilter -> if (rule.text.startsWith(BadFilterMarker.PREFIX)) {
                        badFilters += rule.text.substring(BadFilterMarker.PREFIX.length)
                    } else {
                        network += rule
                    }
                    is CosmeticFilter -> cosmetic += rule
                    is ScriptletFilter -> scriptlets += rule
                }
            }
            return this
        }

        fun build(): FilterEngine {
            val blockHosts = HashSet<String>()
            val allowHosts = HashSet<String>()
            val rest = ArrayList<NetworkFilter>()
            for (filter in network) {
                if (filter.text in badFilters) continue
                val host = pureHost(filter)
                when {
                    host == null -> rest += filter
                    filter.isException -> allowHosts += host
                    else -> blockHosts += host
                }
            }
            val tokens = chooseTokens(rest)
            return from(Compiled(blockHosts, allowHosts, rest, tokens, cosmetic, scriptlets))
        }

        /** The host of a plain `||host^` rule with no options, or null. */
        private fun pureHost(filter: NetworkFilter): String? {
            if (filter.flags and NetworkFilter.EXCEPTION.inv() != NetworkFilter.HOST_ANCHOR) return null
            if (filter.types != RequestType.DEFAULT || filter.includeDomains != null || filter.excludeDomains != null || filter.redirect != null) return null
            val p = filter.pattern
            if (p.length < 3 || p.last() != '^') return null
            for (i in 0 until p.length - 1) {
                val c = p[i]
                if (!(c in 'a'..'z' || c in '0'..'9' || c == '.' || c == '-')) return null
            }
            return p.substring(0, p.length - 1)
        }

        /** Each filter's index key: its rarest token that must appear whole in a matching URL. */
        private fun chooseTokens(filters: List<NetworkFilter>): Array<String?> {
            val candidates = filters.map { candidateTokens(it) }
            val frequency = HashMap<String, Int>()
            candidates.forEach { list -> list.forEach { frequency[it] = (frequency[it] ?: 0) + 1 } }
            return Array(filters.size) { i -> candidates[i].minByOrNull { frequency[it] ?: 0 } }
        }

        private fun candidateTokens(filter: NetworkFilter): List<String> {
            val p = filter.pattern
            val anchoredStart = filter.flags and (NetworkFilter.HOST_ANCHOR or NetworkFilter.START_ANCHOR) != 0
            val anchoredEnd = filter.flags and NetworkFilter.END_ANCHOR != 0
            val out = ArrayList<String>(4)
            var i = 0
            while (i < p.length) {
                if (!Tokens.isTokenChar(p[i])) {
                    i++
                    continue
                }
                val start = i
                while (i < p.length && Tokens.isTokenChar(p[i])) i++
                // A token next to `*` or an open end may be part of a longer run in the URL.
                val startOk = if (start == 0) anchoredStart else p[start - 1] != '*'
                val endOk = if (i == p.length) anchoredEnd else p[i] != '*'
                if (startOk && endOk && i - start >= 2) out += p.substring(start, i).lowercase()
            }
            return out
        }
    }

    /** What gets written to disk: the filters after `$badfilter`, with their chosen tokens. */
    private class Compiled(
        val blockHosts: Collection<String>,
        val allowHosts: Collection<String>,
        val network: List<NetworkFilter>,
        val tokens: Array<String?>,
        val cosmetic: List<CosmeticFilter>,
        val scriptlets: List<ScriptletFilter>,
    ) {
        fun write(output: OutputStream) {
            val out = DataOutputStream(output.buffered())
            out.writeInt(MAGIC)
            out.writeInt(FORMAT)
            out.writeInt(blockHosts.size)
            blockHosts.forEach { out.writeUTF(it) }
            out.writeInt(allowHosts.size)
            allowHosts.forEach { out.writeUTF(it) }
            out.writeInt(network.size)
            // The rule text is only needed while building (for $badfilter), so it isn't stored.
            network.forEachIndexed { i, f ->
                out.writeString(f.pattern)
                out.writeInt(f.flags)
                out.writeInt(f.types)
                out.writeStrings(f.includeDomains)
                out.writeStrings(f.excludeDomains)
                out.writeString(tokens[i] ?: "")
                out.writeString(f.redirect ?: "")
            }
            out.writeInt(cosmetic.size)
            cosmetic.forEach { c ->
                out.writeString(c.selector)
                out.writeStrings(c.includeDomains)
                out.writeStrings(c.excludeDomains)
                out.writeBoolean(c.isException)
            }
            out.writeInt(scriptlets.size)
            scriptlets.forEach { sc ->
                out.writeStrings(sc.args.toTypedArray())
                out.writeStrings(sc.includeDomains)
                out.writeStrings(sc.excludeDomains)
                out.writeBoolean(sc.isException)
                out.writeBoolean(sc.trusted)
            }
            out.flush()
        }
    }

    companion object {
        const val PAGE_DISABLED = 1
        const val PAGE_NO_ELEMHIDE = 2
        const val PAGE_NO_GENERIC_ELEMHIDE = 4

        private const val MAGIC = 0x58414442 // "XADB"
        private const val FORMAT = 5

        /** Loads what [write] wrote. Throws [IOException] for a file of another format. */
        fun read(input: InputStream): FilterEngine {
            val din = DataInputStream(input.buffered())
            if (din.readInt() != MAGIC || din.readInt() != FORMAT) throw IOException("Not a compiled filter file of this version")
            val blockHosts = List(din.readInt()) { din.readUTF() }
            val allowHosts = List(din.readInt()) { din.readUTF() }
            val count = din.readInt()
            val network = ArrayList<NetworkFilter>(count)
            val tokens = arrayOfNulls<String>(count)
            for (i in 0 until count) {
                val pattern = din.readString()
                val flags = din.readInt()
                val types = din.readInt()
                val include = din.readStrings()
                val exclude = din.readStrings()
                tokens[i] = din.readString().ifEmpty { null }
                network += NetworkFilter(pattern, pattern, flags, types, include, exclude, din.readString().ifEmpty { null })
            }
            val cosmetic = List(din.readInt()) {
                CosmeticFilter(din.readString(), din.readStrings(), din.readStrings(), din.readBoolean())
            }
            val scriptlets = List(din.readInt()) {
                ScriptletFilter(din.readStrings()!!.toList(), din.readStrings(), din.readStrings(), din.readBoolean(), din.readBoolean())
            }
            return from(Compiled(blockHosts, allowHosts, network, tokens, cosmetic, scriptlets))
        }

        private fun DataInputStream.readString(): String {
            val bytes = ByteArray(readInt())
            readFully(bytes)
            return String(bytes, Charsets.UTF_8)
        }

        private fun DataInputStream.readStrings(): Array<String>? {
            val size = readInt()
            return if (size < 0) null else Array(size) { readString() }
        }

        private fun from(compiled: Compiled): FilterEngine {
            val important = ArrayList<Pair<String?, NetworkFilter>>()
            val block = ArrayList<Pair<String?, NetworkFilter>>()
            val allow = ArrayList<Pair<String?, NetworkFilter>>()
            val page = ArrayList<NetworkFilter>()
            val redirects = ArrayList<Pair<String?, NetworkFilter>>()
            compiled.network.forEachIndexed { i, f ->
                val entry = compiled.tokens[i] to f
                if (f.redirect != null) redirects += entry
                when {
                    f.flags and NetworkFilter.REDIRECT_ONLY != 0 -> Unit
                    f.flags and NetworkFilter.PAGE_MASK != 0 -> page += f
                    f.isException -> allow += entry
                    f.isImportant -> important += entry
                    else -> block += entry
                }
            }
            return FilterEngine(
                HashSet(compiled.blockHosts),
                HashSet(compiled.allowHosts),
                TokenIndex.of(important),
                TokenIndex.of(block),
                TokenIndex.of(allow),
                page,
                CosmeticIndex(compiled.cosmetic),
                ScriptletIndex(compiled.scriptlets),
                TokenIndex.of(redirects),
                compiled,
            )
        }

        private fun DataOutputStream.writeString(s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            writeInt(bytes.size)
            write(bytes)
        }

        private fun DataOutputStream.writeStrings(values: Array<String>?) {
            if (values == null) {
                writeInt(-1)
                return
            }
            writeInt(values.size)
            values.forEach { writeString(it) }
        }
    }
}

/** Filters filed under one token each; filters without a usable token are always checked. */
internal class TokenIndex private constructor(
    private val buckets: HashMap<String, Array<NetworkFilter>>,
    private val untokenized: Array<NetworkFilter>,
) {
    fun find(request: Request): NetworkFilter? {
        if (buckets.isNotEmpty()) {
            for (token in request.tokens) {
                val bucket = buckets[token] ?: continue
                for (filter in bucket) if (filter.matches(request)) return filter
            }
        }
        for (filter in untokenized) if (filter.matches(request)) return filter
        return null
    }

    companion object {
        fun of(entries: List<Pair<String?, NetworkFilter>>): TokenIndex {
            val lists = HashMap<String, ArrayList<NetworkFilter>>()
            val none = ArrayList<NetworkFilter>()
            for ((token, filter) in entries) {
                if (token.isNullOrEmpty()) none += filter else lists.getOrPut(token) { ArrayList(2) } += filter
            }
            val buckets = HashMap<String, Array<NetworkFilter>>(lists.size * 2)
            lists.forEach { (token, list) -> buckets[token] = list.toTypedArray() }
            return TokenIndex(buckets, none.toTypedArray())
        }
    }
}
