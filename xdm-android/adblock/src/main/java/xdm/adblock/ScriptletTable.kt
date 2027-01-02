// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

import xdm.adblock.ListCompiler.Companion.writeStr
import xdm.adblock.ListCompiler.Companion.writeStrs
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * The scriptlet code filter rules run, compiled at build time from uBO's and AdGuard's libraries
 * and read in place (usually memory-mapped from the APK), so nothing is parsed at startup: a
 * function's code is decoded only when a page needs it.
 *
 * Layout (big-endian): magic, format, AdGuard's version, then three sorted (name hash, record
 * offset) tables: uBO scriptlets and helpers by name, uBO aliases (pointing at the scriptlet's
 * record), AdGuard scriptlets by each of their names; then the records. A uBO record is its name,
 * function name, code, trust flag and dependencies; an AdGuard record is the code. Names are
 * stored and checked, so a hash collision can't run the wrong code.
 */
class ScriptletTable(private val buf: ByteBuffer) {
    /** A uBO scriptlet or helper: its function, called by [fnName], and the helpers it needs. */
    class UboEntry(val name: String, val fnName: String, val code: String, val requiresTrust: Boolean, val dependencies: List<String>)

    val adguardVersion: String
    private val uboTable: Int
    private val aliasTable: Int
    private val adguardTable: Int

    init {
        if (buf.capacity() < 12 || buf.getInt(0) != MAGIC || buf.getInt(4) != FORMAT) throw IOException("Not a scriptlet table of format $FORMAT")
        val c = intArrayOf(8)
        adguardVersion = str(c)
        uboTable = c[0]
        aliasTable = tableEnd(uboTable)
        adguardTable = tableEnd(aliasTable)
    }

    /** The uBO scriptlet or helper named [name] (`set-constant.js`, `safe-self.fn`), or null. */
    fun ubo(name: String): UboEntry? = lookup(uboTable, name)?.let(::uboEntry)

    /** The uBO scriptlet an alias such as `aopr.js` stands for, or null. */
    fun uboAlias(name: String): UboEntry? = lookup(aliasTable, name)?.let(::uboEntry)

    /** The AdGuard scriptlet named [name] (`set-constant`, `ubo-nowoif.js`, ...): a `function(source, args)`, or null. */
    fun adguard(name: String): String? = lookup(adguardTable, name)?.let { str(intArrayOf(it)) }

    /** The record of the entry named [name] in the table at [pos], checking the stored name. */
    private fun lookup(pos: Int, name: String): Int? {
        val size = buf.getInt(pos)
        val hashes = pos + 4
        val values = hashes + 8 * size
        val hash = Hash64.of(name)
        var lo = 0
        var hi = size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (buf.getLong(hashes + 8 * mid) < hash) lo = mid + 1 else hi = mid
        }
        var i = lo
        while (i < size && buf.getLong(hashes + 8 * i) == hash) {
            // Each key record is the key's name, then the offset of the entry it names.
            val c = intArrayOf(buf.getInt(values + 4 * i))
            if (str(c) == name) return buf.getInt(c[0])
            i++
        }
        return null
    }

    private fun tableEnd(pos: Int) = pos + 4 + 12 * buf.getInt(pos)

    private fun uboEntry(pos: Int): UboEntry {
        val c = intArrayOf(pos)
        val name = str(c)
        val fn = str(c)
        val code = str(c)
        val trust = buf.get(c[0]) != 0.toByte()
        c[0]++
        val deps = List(buf.getInt(c[0]).also { c[0] += 4 }) { str(c) }
        return UboEntry(name, fn, code, trust, deps)
    }

    private fun str(c: IntArray): String {
        val len = buf.getInt(c[0])
        val bytes = ByteArray(len)
        val d = buf.duplicate()
        d.position(c[0] + 4)
        d.get(bytes)
        c[0] += 4 + len
        return String(bytes, Charsets.UTF_8)
    }

    /** Builds a table; offsets are absolute, so the records follow the tables in one pass. */
    class Writer(private val adguardVersion: String) {
        private class Ubo(val entry: UboEntry, val aliases: List<String>)

        private val ubo = ArrayList<Ubo>()
        private val adguard = ArrayList<Pair<List<String>, String>>()

        fun addUbo(entry: UboEntry, aliases: List<String>) {
            ubo += Ubo(entry, aliases)
        }

        fun addAdGuard(names: List<String>, code: String) {
            adguard += names to code
        }

        fun write(output: OutputStream) {
            // Records first, at offsets relative to the record area; fixed up once its start is known.
            val records = ByteArrayOutputStream()
            val r = DataOutputStream(records)
            fun mark(): Int {
                r.flush()
                return records.size()
            }
            val uboAt = ubo.map { u ->
                val at = mark()
                r.writeStr(u.entry.name)
                r.writeStr(u.entry.fnName)
                r.writeStr(u.entry.code)
                r.writeBoolean(u.entry.requiresTrust)
                r.writeStrs(u.entry.dependencies.toTypedArray())
                at
            }
            val adgAt = adguard.map { (_, code) ->
                val at = mark()
                r.writeStr(code)
                at
            }
            // Key records: (name, target record) for each table entry.
            // A name listed twice keeps its first entry.
            val uboKeys = ubo.mapIndexed { i, u -> u.entry.name to uboAt[i] }.distinctBy { it.first }
            val aliasKeys = ubo.flatMapIndexed { i, u -> u.aliases.map { it to uboAt[i] } }.distinctBy { it.first }
            val adgKeys = adguard.flatMapIndexed { i, (names, _) -> names.map { it to adgAt[i] } }.distinctBy { it.first }

            val headerStr = ByteArrayOutputStream().also { DataOutputStream(it).apply { writeStr(adguardVersion); flush() } }.toByteArray()
            val tablesSize = listOf(uboKeys, aliasKeys, adgKeys).sumOf { 4 + 12 * it.size }
            val recordsBase = 8 + headerStr.size + tablesSize
            // Key records go after the entry records.
            r.flush()
            val keyBase = recordsBase + records.size()
            val keyRecords = ByteArrayOutputStream()
            val k = DataOutputStream(keyRecords)
            fun keyRecord(name: String, target: Int): Int {
                k.flush()
                val at = keyBase + keyRecords.size()
                k.writeStr(name)
                k.writeInt(recordsBase + target)
                return at
            }

            val out = DataOutputStream(output.buffered())
            out.writeInt(MAGIC)
            out.writeInt(FORMAT)
            out.write(headerStr)
            for (keys in listOf(uboKeys, aliasKeys, adgKeys)) {
                val sorted = keys.sortedBy { Hash64.of(it.first) }
                val offsets = sorted.map { (name, target) -> keyRecord(name, target) }
                out.writeInt(sorted.size)
                sorted.forEach { out.writeLong(Hash64.of(it.first)) }
                offsets.forEach { out.writeInt(it) }
            }
            records.writeTo(out)
            k.flush()
            keyRecords.writeTo(out)
            out.flush()
        }
    }

    companion object {
        private const val MAGIC = 0x58534c31 // "XSL1"

        /** Bump with any change to the layout or to [Hash64]. */
        const val FORMAT = 1

        /** Reads a table from bytes (tests, tools). */
        fun of(bytes: ByteArray) = ScriptletTable(ByteBuffer.wrap(bytes))
    }
}
