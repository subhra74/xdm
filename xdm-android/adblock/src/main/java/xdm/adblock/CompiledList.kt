// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

import java.io.IOException
import java.nio.ByteBuffer

/**
 * One compiled filter list ([ListCompiler]), read in place: lookups binary-search sorted arrays
 * in [buf] (usually memory-mapped straight from the APK), and a rule is decoded into an object
 * only when a lookup lands on it. Nothing is parsed at load beyond a few small lists.
 *
 * Layout (big-endian): header (magic, format, source date, rule counts per kind, section
 * offsets), then the sections: block hosts and allow hosts as sorted 64-bit hashes; four rule
 * tables (important, block, allow, redirect), each keyed by host hash, by token hash, by the
 * page's domain (rules without a usable token that name sites), plus rules always checked; page
 * switches; element hiding and scriptlets keyed by site hash; then the
 * rule records. Element hiding holds only rules for named sites: generic hiding costs ~200 KB per
 * page and hides the bait boxes ad-block detectors look for.
 *
 * Immutable and safe to read from any thread.
 */
class CompiledList(private val buf: ByteBuffer) {
    /** When the list text was fetched (ms since 1970), 0 if unknown. */
    val sourceDate: Long
    val networkRuleCount: Int
    val cosmeticRuleCount: Int
    val scriptletRuleCount: Int

    private val recordsBase: Int
    private val blockHosts: Hashes
    private val allowHosts: Hashes
    private val important: Table
    private val block: Table
    private val allow: Table
    private val redirects: Table
    internal val pageFilters: List<NetworkFilter>
    private val hiding: Keys
    private val scriptlets: Keys
    private val alwaysScriptlets: List<ScriptletFilter>

    init {
        if (buf.capacity() < ListCompiler.HEADER_SIZE || buf.getInt(0) != ListCompiler.MAGIC || buf.getInt(4) != FORMAT) {
            throw IOException("Not a compiled filter list of format $FORMAT")
        }
        sourceDate = buf.getLong(8)
        networkRuleCount = buf.getInt(16)
        cosmeticRuleCount = buf.getInt(20)
        scriptletRuleCount = buf.getInt(24)
        fun section(i: Int) = buf.getInt(28 + 4 * i)
        recordsBase = section(ListCompiler.S_RECORDS)
        blockHosts = Hashes(section(ListCompiler.S_BLOCK_HOSTS))
        allowHosts = Hashes(section(ListCompiler.S_ALLOW_HOSTS))
        important = Table(section(ListCompiler.S_IMPORTANT))
        block = Table(section(ListCompiler.S_BLOCK))
        allow = Table(section(ListCompiler.S_ALLOW))
        redirects = Table(section(ListCompiler.S_REDIRECT))
        pageFilters = ints(section(ListCompiler.S_PAGES)).map(::network)
        hiding = Keys(section(ListCompiler.S_HIDING))
        scriptlets = Keys(section(ListCompiler.S_SCRIPTLETS))
        alwaysScriptlets = ints(scriptlets.end).map(::scriptlet)
    }

    /** The suffix of the request's host this list blocks outright, or null. */
    internal fun blockedHost(request: Request): String? {
        val hashes = request.hostHashes
        for (i in hashes.indices) if (blockHosts.contains(hashes[i])) return request.hostSuffix(i)
        return null
    }

    internal fun allowsHost(request: Request): Boolean = request.hostHashes.any(allowHosts::contains)

    internal fun findImportant(request: Request) = important.find(request)

    internal fun findBlock(request: Request) = block.find(request)

    internal fun findAllow(request: Request) = allow.find(request)

    /** [siteOnly]: only rules limited to named sites (`domain=` / `from=`), as strict blocking wants. */
    internal fun findRedirect(request: Request, siteOnly: Boolean = false) =
        if (siteOnly) redirects.find(request) { it.includeDomains != null } else redirects.find(request)

    /** Element hiding rules (and their exceptions) written for [host] or its parent domains. */
    internal fun hidingRules(host: String): List<CosmeticFilter> = siteRecords(hiding, host).map(::cosmetic)

    /** Scriptlet rules that may apply on [host]: those for its domains, `/regex/` sites and generic exceptions. */
    internal fun scriptletRules(host: String): List<ScriptletFilter> = siteRecords(scriptlets, host).map(::scriptlet) + alwaysScriptlets

    private fun siteRecords(keys: Keys, host: String): Collection<Int> {
        if (keys.size == 0) return emptyList()
        val offsets = LinkedHashSet<Int>()
        for (h in Hash64.suffixes(host)) keys.forEach(h) { offsets += it }
        keys.forEach(Hash64.of(Domains.base(host).substringBefore('.') + ".*")) { offsets += it }
        return offsets
    }

    // region Sections

    private inner class Hashes(pos: Int) {
        private val size = buf.getInt(pos)
        private val base = pos + 4

        fun contains(hash: Long): Boolean {
            var lo = 0
            var hi = size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val v = buf.getLong(base + 8 * mid)
                when {
                    v < hash -> lo = mid + 1
                    v > hash -> hi = mid - 1
                    else -> return true
                }
            }
            return false
        }
    }

    /** Sorted (hash, record offset) pairs. */
    private inner class Keys(pos: Int) {
        val size = buf.getInt(pos)
        private val hashes = pos + 4
        private val values = hashes + 8 * size
        val end = values + 4 * size

        inline fun forEach(hash: Long, action: (Int) -> Unit) {
            var lo = 0
            var hi = size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (buf.getLong(hashes + 8 * mid) < hash) lo = mid + 1 else hi = mid
            }
            var i = lo
            while (i < size && buf.getLong(hashes + 8 * i) == hash) action(recordsBase + buf.getInt(values + 4 * i++))
        }
    }

    private inner class Table(pos: Int) {
        private val hosts = Keys(pos)
        private val tokens = Keys(hosts.end)
        private val pages = Keys(tokens.end)
        private val untokenized: Array<NetworkFilter> = ints(pages.end).map(::network).toTypedArray()

        fun find(request: Request): NetworkFilter? {
            if (hosts.size > 0) {
                for (h in request.hostHashes) hosts.forEach(h) { match(it, request)?.let { f -> return f } }
            }
            if (tokens.size > 0) {
                for (t in request.tokenHashes) tokens.forEach(t) { match(it, request)?.let { f -> return f } }
            }
            if (pages.size > 0) {
                for (p in request.pageHostHashes) pages.forEach(p) { match(it, request)?.let { f -> return f } }
            }
            for (f in untokenized) if (f.matches(request)) return f
            return null
        }

        /** The first matching rule that [accept] takes; [find] stays separate as the hot path. */
        fun find(request: Request, accept: (NetworkFilter) -> Boolean): NetworkFilter? {
            if (hosts.size > 0) {
                for (h in request.hostHashes) hosts.forEach(h) { match(it, request)?.takeIf(accept)?.let { f -> return f } }
            }
            if (tokens.size > 0) {
                for (t in request.tokenHashes) tokens.forEach(t) { match(it, request)?.takeIf(accept)?.let { f -> return f } }
            }
            if (pages.size > 0) {
                for (p in request.pageHostHashes) pages.forEach(p) { match(it, request)?.takeIf(accept)?.let { f -> return f } }
            }
            for (f in untokenized) if (f.matches(request) && accept(f)) return f
            return null
        }
    }

    /** A count-prefixed int array at [pos], as record positions. */
    private fun ints(pos: Int): List<Int> = List(buf.getInt(pos)) { recordsBase + buf.getInt(pos + 4 + 4 * it) }

    // endregion

    // region Records

    private class Cursor(var pos: Int)

    // A network record: flags, types, pattern, redirect, include domains, exclude domains.

    private fun network(pos: Int): NetworkFilter {
        val c = Cursor(pos)
        val flags = int(c)
        val types = int(c)
        val pattern = str(c)!!
        val redirect = str(c)
        return NetworkFilter(pattern, pattern, flags, types, strs(c), strs(c), redirect)
    }

    /**
     * The rule at [pos] if it matches [request]. Checks the cheap parts first, straight from the
     * buffer (type, party, then the pattern), and decodes the domain lists, which can name
     * hundreds of sites, only for a rule that matched so far.
     */
    private fun match(pos: Int, request: Request): NetworkFilter? {
        val flags = buf.getInt(pos)
        val types = buf.getInt(pos + 4)
        if (types and request.type == 0) return null
        if (flags and NetworkFilter.THIRD_PARTY != 0 && !request.thirdParty) return null
        if (flags and NetworkFilter.FIRST_PARTY != 0 && request.thirdParty) return null
        val length = buf.getInt(pos + 8)
        val chars = BufferChars(pos + 12, length)
        // Patterns are almost always ASCII; others are decoded so multi-byte chars compare right.
        val pattern: CharSequence = if (chars.isAscii()) chars else chars.decode()
        if (!NetworkFilter.patternMatches(pattern, flags, request)) return null
        val c = Cursor(pos + 12 + length)
        val redirect = str(c)
        val include = strs(c)
        val exclude = strs(c)
        val text = pattern.toString()
        val filter = NetworkFilter(text, text, flags, types, include, exclude, redirect)
        return if (filter.domainsAllow(request.pageHost ?: request.host)) filter else null
    }

    /** UTF-8 bytes in [buf] read as chars, one per byte: right for ASCII only (see [isAscii]). */
    private inner class BufferChars(private val start: Int, override val length: Int) : CharSequence {
        override fun get(index: Int): Char = (buf.get(start + index).toInt() and 0xff).toChar()

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = BufferChars(start + startIndex, endIndex - startIndex)

        override fun toString(): String = decode()

        fun isAscii(): Boolean {
            for (i in 0 until length) if (buf.get(start + i) < 0) return false
            return true
        }

        fun decode(): String = str(Cursor(start - 4))!!
    }

    private fun cosmetic(pos: Int): CosmeticFilter {
        val c = Cursor(pos)
        return CosmeticFilter(str(c)!!, strs(c), strs(c), bool(c))
    }

    private fun scriptlet(pos: Int): ScriptletFilter {
        val c = Cursor(pos)
        val args = strs(c)!!.toList()
        return ScriptletFilter(args, strs(c), strs(c), bool(c), bool(c))
    }

    private fun int(c: Cursor): Int = buf.getInt(c.pos).also { c.pos += 4 }

    private fun bool(c: Cursor): Boolean = (buf.get(c.pos) != 0.toByte()).also { c.pos += 1 }

    private fun str(c: Cursor): String? {
        val len = int(c)
        if (len < 0) return null
        val bytes = ByteArray(len)
        val d = buf.duplicate()
        d.position(c.pos)
        d.get(bytes)
        c.pos += len
        return String(bytes, Charsets.UTF_8)
    }

    private fun strs(c: Cursor): Array<String>? {
        val n = int(c)
        if (n < 0) return null
        return Array(n) { str(c)!! }
    }

    // endregion

    companion object {
        /** Bump with any change to the layout or to [Hash64]; the app then needs newly compiled files. */
        const val FORMAT = 6
    }
}
