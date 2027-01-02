// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock.tools

import xdm.adblock.BuiltInLists
import xdm.adblock.ListCompiler
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.TimeZone
import kotlin.system.exitProcess

/**
 * Refreshes the snapshots of the built-in lists in `adblock/lists` (`<id>.txt`), records when
 * each was fetched (`dates.properties`, shown in the app) and writes `SOURCES.md`. A release
 * step, run by hand: `./gradlew :adblock-tools:fetchLists`.
 *
 * uBO's `!#include` lines are replaced by the included file from the list's own folder. A list
 * that now compiles to under 70% of its previous rules keeps its old snapshot (an upstream
 * breakage, a moved URL) unless `--force` is given.
 */
object FetchLists {
    private const val MIN_SHARE = 0.7

    @JvmStatic
    fun main(args: Array<String>) {
        val dir = File(args.getOrNull(0) ?: error("usage: FetchLists <lists dir> [--force]"))
        val force = "--force" in args
        dir.mkdirs()
        val datesFile = File(dir, "dates.properties")
        val dates = Properties().apply { if (datesFile.isFile) datesFile.inputStream().use { load(it) } }
        var failed = 0
        for (list in BuiltInLists.ALL) {
            val file = File(dir, "${list.id}.txt")
            val text = try {
                withIncludes(list.url, download(list.url), depth = 0)
            } catch (e: Exception) {
                System.err.println("${list.id}: download failed, keeping the old snapshot: $e")
                failed++
                continue
            }
            val newRules = rules(text.lineSequence())
            val oldRules = if (file.isFile) file.bufferedReader().useLines { rules(it) } else 0
            if (!force && oldRules > 0 && newRules < oldRules * MIN_SHARE) {
                System.err.println("${list.id}: $newRules rules, was $oldRules; keeping the old snapshot (use -Pforce to take it)")
                failed++
                continue
            }
            file.writeText(text)
            dates[list.id] = System.currentTimeMillis().toString()
            println("${list.id}: $newRules rules (was $oldRules), ${text.length / 1024} KB")
        }
        datesFile.outputStream().use { dates.store(it, "When each list snapshot was fetched (ms since 1970); written by FetchLists") }
        writeSources(dir, dates)
        if (failed > 0) exitProcess(1)
    }

    private fun rules(lines: Sequence<String>): Int = ListCompiler().add(lines).ruleCounts.sum()

    private fun download(url: String): String {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 30_000
        connection.readTimeout = 60_000
        connection.setRequestProperty("User-Agent", "XDM filter list build")
        try {
            if (connection.responseCode != 200) throw IOException("HTTP ${connection.responseCode} for $url")
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    /** Splices `!#include file` with the file from the list's own folder (two levels, never outside it). */
    private fun withIncludes(url: String, text: String, depth: Int): String {
        if (!text.contains("!#include ")) return text
        val base = url.substringBeforeLast('/') + "/"
        val out = StringBuilder(text.length * 2)
        text.lineSequence().forEach { line ->
            val name = line.trim().takeIf { it.startsWith("!#include ") }?.substringAfter("!#include ")?.trim()
            if (name != null && depth < 2 && !name.contains("..") && !name.contains("://") && !name.startsWith("/")) {
                out.append(withIncludes(base + name, download(base + name), depth + 1))
            } else {
                out.append(line)
            }
            out.append('\n')
        }
        return out.toString()
    }

    private fun writeSources(dir: File, dates: Properties) {
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm 'UTC'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val text = StringBuilder()
        text.append("# Filter list snapshots\n\n")
        text.append("Compiled into the APK by `:adblock-tools` (CompileAssets). Refresh with\n")
        text.append("`./gradlew :adblock-tools:fetchLists` as a release step. Licences: assets/adblock/THIRD-PARTY.md.\n\n")
        text.append("| id | Title | Source | Fetched |\n|---|---|---|---|\n")
        for (list in BuiltInLists.ALL) {
            val date = (dates[list.id] as String?)?.toLongOrNull()?.let { format.format(Date(it)) } ?: "—"
            text.append("| `${list.id}` | ${list.title} | ${list.url} | $date |\n")
        }
        File(dir, "SOURCES.md").writeText(text.toString())
    }
}
