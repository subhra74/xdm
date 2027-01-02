// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * Compiles one filter list into the form [CompiledList] reads in place (the layout is described
 * there). Runs at build time for the lists in the APK, and on the phone for lists the user adds.
 *
 * Plain host rules (`||host^`, hosts-file lines), the bulk of host lists, go straight into a
 * growing array of hashes without becoming filter objects. Everything else is parsed into rule
 * objects until [write].
 */
class ListCompiler(private val trusted: Boolean = false) {
    private var blockHosts = LongArray(1024)
    private var blockHostCount = 0
    private val network = ArrayList<NetworkFilter>()
    private val cosmetic = ArrayList<CosmeticFilter>()
    private val scriptlets = ArrayList<ScriptletFilter>()

    /** The rules this list cancels with `$badfilter`, as the cancelled rules' text. */
    val badFilters = HashSet<String>()

    /** Adds a list's lines; [scriptletsOnly] keeps just its scriptlet rules. */
    fun add(lines: Sequence<String>, scriptletsOnly: Boolean = false): ListCompiler {
        for (raw in Preprocessor.filter(lines)) {
            if (scriptletsOnly && !raw.contains("#+js(") && !raw.contains("#%#//scriptlet(")) continue
            val line = FilterParser.hostsLine(raw) ?: raw.trim()
            if (plainHost(line) != null) {
                addBlockHost(Hash64.of(line, 2, line.length - 1))
                continue
            }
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

    private fun addBlockHost(hash: Long) {
        if (blockHostCount == blockHosts.size) blockHosts = blockHosts.copyOf(blockHostCount * 2)
        blockHosts[blockHostCount++] = hash
    }

    /**
     * Writes the compiled list. [cancelled]: rule texts cancelled by `$badfilter` in this or other
     * lists compiled together (defaults to this list's own). [sourceDate]: when the list text was
     * fetched, shown in the app.
     */
    fun write(output: OutputStream, sourceDate: Long, cancelled: Set<String> = badFilters) {
        val cancelledHosts = HashSet<Long>()
        for (text in cancelled) plainHost(text)?.let { cancelledHosts += Hash64.of(text, 2, text.length - 1) }
        val hosts = sortedUnique(blockHosts, blockHostCount, cancelledHosts)

        val records = Records()
        val allowHosts = LongList()
        val important = TableBuilder()
        val block = TableBuilder()
        val allow = TableBuilder()
        val redirect = TableBuilder()
        val pages = ArrayList<Int>()
        val kept = network.filter { it.text !in cancelled }
        val frequency = HashMap<String, Int>()
        val candidates = kept.map { f -> candidateTokens(f).also { list -> list.forEach { frequency[it] = (frequency[it] ?: 0) + 1 } } }
        val networkCount = hosts.size + kept.size
        kept.forEachIndexed { i, f ->
            val host = pureHost(f)
            // `@@||host^` with no options: the host is allowed for everything, pages included.
            if (host != null && f.flags == (NetworkFilter.HOST_ANCHOR or NetworkFilter.EXCEPTION) &&
                f.types == RequestType.DEFAULT && f.includeDomains == null && f.excludeDomains == null && f.redirect == null
            ) {
                allowHosts.add(Hash64.of(host))
                return@forEachIndexed
            }
            val offset = records.network(f)
            if (f.redirect != null) redirect.add(f, host, candidates[i], frequency, offset)
            when {
                f.flags and NetworkFilter.REDIRECT_ONLY != 0 -> Unit
                f.flags and NetworkFilter.PAGE_MASK != 0 -> pages += offset
                f.isException -> allow.add(f, host, candidates[i], frequency, offset)
                f.isImportant -> important.add(f, host, candidates[i], frequency, offset)
                else -> block.add(f, host, candidates[i], frequency, offset)
            }
        }

        // Element hiding: only rules for named sites (generic hiding isn't used; see CompiledList).
        val hiding = KeyTable()
        var cosmeticCount = 0
        for (c in cosmetic) {
            val domains = c.includeDomains ?: continue
            val offset = records.cosmetic(c)
            cosmeticCount++
            for (d in domains) if (!Domains.isRegex(d)) hiding.add(Hash64.of(d), offset)
        }

        val scripts = KeyTable()
        val always = ArrayList<Int>()
        for (s in scriptlets) {
            val offset = records.scriptlet(s)
            val domains = s.includeDomains
            if (domains == null) {
                always += offset // exceptions for every site
                continue
            }
            var regex = false
            for (d in domains) if (Domains.isRegex(d)) regex = true else scripts.add(Hash64.of(d), offset)
            if (regex) always += offset
        }

        val out = DataOutputStream(output.buffered())
        val sections = ByteArrayOutputStream()
        val s = DataOutputStream(sections)
        val offsets = IntArray(SECTIONS)
        fun mark(i: Int) {
            s.flush()
            offsets[i] = HEADER_SIZE + sections.size()
        }
        mark(S_BLOCK_HOSTS); s.writeLongs(hosts)
        mark(S_ALLOW_HOSTS); s.writeLongs(sortedUnique(allowHosts.values, allowHosts.size, emptySet()))
        mark(S_IMPORTANT); important.write(s)
        mark(S_BLOCK); block.write(s)
        mark(S_ALLOW); allow.write(s)
        mark(S_REDIRECT); redirect.write(s)
        mark(S_PAGES); s.writeInts(pages.toIntArray())
        mark(S_HIDING); hiding.write(s)
        mark(S_SCRIPTLETS); scripts.write(s); s.writeInts(always.toIntArray())
        mark(S_RECORDS)
        s.flush()

        out.writeInt(MAGIC)
        out.writeInt(CompiledList.FORMAT)
        out.writeLong(sourceDate)
        out.writeInt(networkCount)
        out.writeInt(cosmeticCount)
        out.writeInt(scriptlets.size)
        offsets.forEach { out.writeInt(it) }
        sections.writeTo(out)
        records.bytes.writeTo(out)
        out.flush()
    }

    /** The compiled list as bytes (tests, small lists). */
    fun toBytes(sourceDate: Long = 0, cancelled: Set<String> = badFilters): ByteArray =
        ByteArrayOutputStream().also { write(it, sourceDate, cancelled) }.toByteArray()

    /** The compiled list, read back in place. */
    fun build(sourceDate: Long = 0, cancelled: Set<String> = badFilters): CompiledList =
        CompiledList(ByteBuffer.wrap(toBytes(sourceDate, cancelled)))

    /** Rules of each kind so far (before `$badfilter`): network (hosts included), element hiding, scriptlets. */
    val ruleCounts: IntArray get() = intArrayOf(blockHostCount + network.size, cosmetic.size, scriptlets.size)

    /**
     * Lookups keyed by host hash (rules of one host), by token hash, by the page's domain (rules
     * with no usable token that only apply on named sites), and rules always checked.
     */
    private class TableBuilder {
        val hosts = KeyTable()
        val tokens = KeyTable()
        val pages = KeyTable()
        val untokenized = ArrayList<Int>()

        fun add(f: NetworkFilter, host: String?, candidates: List<String>, frequency: Map<String, Int>, offset: Int) {
            if (host != null) {
                hosts.add(Hash64.of(host), offset)
                return
            }
            // Tokens every other URL has would make big buckets checked on most requests.
            val token = candidates.minByOrNull { (frequency[it] ?: 0) + if (it in COMMON_TOKENS) 1_000_000 else 0 }
            if (token != null) {
                tokens.add(Hash64.of(token), offset)
                return
            }
            val domains = f.includeDomains
            if (domains != null && domains.none(Domains::isRegex)) {
                domains.forEach { pages.add(Hash64.of(it), offset) }
                return
            }
            untokenized += offset
        }

        fun write(out: DataOutputStream) {
            hosts.write(out)
            tokens.write(out)
            pages.write(out)
            out.writeInts(untokenized.toIntArray())
        }
    }

    /** (hash, record offset) pairs, written sorted by hash. */
    private class KeyTable {
        private var hashes = LongArray(64)
        private var values = IntArray(64)
        private var size = 0

        fun add(hash: Long, value: Int) {
            if (size == hashes.size) {
                hashes = hashes.copyOf(size * 2)
                values = values.copyOf(size * 2)
            }
            hashes[size] = hash
            values[size++] = value
        }

        fun write(out: DataOutputStream) {
            val order = (0 until size).sortedWith(compareBy<Int> { hashes[it] }.thenBy { values[it] })
            out.writeInt(size)
            order.forEach { out.writeLong(hashes[it]) }
            order.forEach { out.writeInt(values[it]) }
        }
    }

    private class LongList {
        var values = LongArray(64)
        var size = 0

        fun add(v: Long) {
            if (size == values.size) values = values.copyOf(size * 2)
            values[size++] = v
        }
    }

    /** Rule records, addressed by their offset from the start of the records section. */
    private class Records {
        val bytes = ByteArrayOutputStream()
        private val out = DataOutputStream(bytes)

        fun network(f: NetworkFilter): Int = record {
            writeInt(f.flags)
            writeInt(f.types)
            writeStr(f.pattern)
            writeStr(f.redirect)
            writeStrs(f.includeDomains)
            writeStrs(f.excludeDomains)
        }

        fun cosmetic(c: CosmeticFilter): Int = record {
            writeStr(c.selector)
            writeStrs(c.includeDomains)
            writeStrs(c.excludeDomains)
            writeBoolean(c.isException)
        }

        fun scriptlet(s: ScriptletFilter): Int = record {
            writeStrs(s.args.toTypedArray())
            writeStrs(s.includeDomains)
            writeStrs(s.excludeDomains)
            writeBoolean(s.isException)
            writeBoolean(s.trusted)
        }

        private inline fun record(write: DataOutputStream.() -> Unit): Int {
            out.flush()
            val offset = bytes.size()
            out.write()
            out.flush()
            return offset
        }
    }

    companion object {
        internal const val MAGIC = 0x58414236 // "XAB6"
        internal const val HEADER_SIZE = 4 + 4 + 8 + 4 * 3 + 4 * 10
        internal const val SECTIONS = 10
        internal const val S_BLOCK_HOSTS = 0
        internal const val S_ALLOW_HOSTS = 1
        internal const val S_IMPORTANT = 2
        internal const val S_BLOCK = 3
        internal const val S_ALLOW = 4
        internal const val S_REDIRECT = 5
        internal const val S_PAGES = 6
        internal const val S_HIDING = 7
        internal const val S_SCRIPTLETS = 8
        internal const val S_RECORDS = 9

        /** Tokens found in a large share of URLs; a rule is filed under another of its tokens when it has one. */
        private val COMMON_TOKENS = setOf(
            "http", "https", "www", "com", "net", "org", "js", "css", "html", "htm", "php", "jpg", "jpeg", "png", "gif",
            "webp", "svg", "json", "static", "assets", "cdn", "img", "images", "api", "v1", "v2", "min", "index",
        )

        /** The host of a `||host^` line with no options, path or wildcard, or null. */
        internal fun plainHost(line: String): String? {
            if (line.length < 4 || !line.startsWith("||") || line[line.length - 1] != '^') return null
            for (i in 2 until line.length - 1) {
                val c = line[i]
                if (!(c in 'a'..'z' || c in '0'..'9' || c == '.' || c == '-' || c == '_')) return null
            }
            return line.substring(2, line.length - 1)
        }

        /** The host of a `||host^` rule with options but no path or wildcard (`||host^$third-party`), or null. */
        internal fun pureHost(f: NetworkFilter): String? {
            if (f.flags and NetworkFilter.HOST_ANCHOR == 0 || f.flags and NetworkFilter.PAGE_MASK != 0) return null
            val p = f.pattern
            val end = p.length - 1
            if (end < 1 || p[end] != '^') return null
            for (i in 0 until end) {
                val c = p[i]
                if (!(c in 'a'..'z' || c in '0'..'9' || c == '.' || c == '-' || c == '_')) return null
            }
            return p.substring(0, end)
        }

        /** Whole tokens of the rule's pattern that any URL it matches must contain. */
        internal fun candidateTokens(filter: NetworkFilter): List<String> {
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

        private fun sortedUnique(values: LongArray, size: Int, drop: Set<Long>): LongArray {
            val sorted = values.copyOf(size)
            sorted.sort()
            var n = 0
            for (i in sorted.indices) {
                val v = sorted[i]
                if ((n > 0 && sorted[n - 1] == v) || v in drop) continue
                sorted[n++] = v
            }
            return sorted.copyOf(n)
        }

        private fun DataOutputStream.writeLongs(values: LongArray) {
            writeInt(values.size)
            values.forEach { writeLong(it) }
        }

        private fun DataOutputStream.writeInts(values: IntArray) {
            writeInt(values.size)
            values.forEach { writeInt(it) }
        }

        internal fun DataOutputStream.writeStr(s: String?) {
            if (s == null) {
                writeInt(-1)
                return
            }
            val bytes = s.toByteArray(Charsets.UTF_8)
            writeInt(bytes.size)
            write(bytes)
        }

        internal fun DataOutputStream.writeStrs(values: Array<String>?) {
            if (values == null) {
                writeInt(-1)
                return
            }
            writeInt(values.size)
            values.forEach { writeStr(it) }
        }
    }
}
