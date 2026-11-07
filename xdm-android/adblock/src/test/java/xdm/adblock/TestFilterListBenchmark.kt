// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.ByteBuffer

/** Compiles the default built-in lists, loads them and measures matching; prints the numbers. */
class TestFilterListBenchmark {
    // XDM_ADBLOCK_LISTS points the benchmark at another folder of lists (to size up new ones).
    private val dir = (System.getenv("XDM_ADBLOCK_LISTS") ?: System.getProperty("xdm.adblock.lists"))?.let(::File)

    @Test
    fun bundledListsCompileLoadAndMatchQuickly() {
        val ids = BuiltInLists.ALL.filter { it.defaultOn }
        assumeTrue(dir != null && ids.all { File(dir, "${it.id}.txt").isFile }, "no lists found")

        var t = System.nanoTime()
        val compilers = ids.map { list -> File(dir, "${list.id}.txt").bufferedReader().useLines { ListCompiler(list.trusted).add(it) } }
        val cancelled = compilers.flatMapTo(HashSet()) { it.badFilters }
        val files = compilers.map { it.toBytes(cancelled = cancelled) }
        val compileMs = (System.nanoTime() - t) / 1e6

        t = System.nanoTime()
        val loaded = FilterEngine(files.map { CompiledList(ByteBuffer.wrap(it)) })
        val loadMs = (System.nanoTime() - t) / 1e6

        val urls = sampleUrls()
        val page = "https://www.news-site.example/article/1"
        // Let the JIT compile the matching code first (some 10k calls), then take the best of a
        // few runs: the machine may be busy (an emulator, a parallel build).
        repeat(1000) { urls.forEach { (url, type) -> loaded.shouldBlock(Request(url, type, page)) } }
        val rounds = 200
        var hits = 0
        val perRequestUs = (1..5).minOf {
            hits = 0
            t = System.nanoTime()
            repeat(rounds) {
                urls.forEach { (url, type) -> if (loaded.shouldBlock(Request(url, type, page)) != null) hits++ }
            }
            (System.nanoTime() - t) / 1e3 / (rounds * urls.size)
        }

        println(
            "adblock: ${loaded.networkRuleCount} network + ${loaded.cosmeticRuleCount} hiding rules in ${ids.size} lists; " +
                "compile %.0f ms, compiled %d KB, load %.1f ms, %.1f µs/request (%d of %d sample URLs blocked)"
                    .format(compileMs, files.sumOf { it.size } / 1024, loadMs, perRequestUs, hits / rounds, urls.size),
        )
        assertTrue(perRequestUs < 250, "matching must stay well under a millisecond per request")

        // Spot checks against well-known ad and tracker hosts and ordinary content.
        val home = "https://www.news-site.example/"
        assertTrue(loaded.shouldBlock(Request("https://securepubads.g.doubleclick.net/tag/js/gpt.js", RequestType.SCRIPT, home)) != null)
        assertTrue(loaded.shouldBlock(Request("https://www.google-analytics.com/analytics.js", RequestType.SCRIPT, home)) != null)
        assertFalse(loaded.shouldBlock(Request("https://www.news-site.example/static/app.js", RequestType.SCRIPT, home)) != null)
        assertFalse(loaded.shouldBlock(Request("https://upload.wikimedia.org/wikipedia/commons/a/a9/Example.jpg", RequestType.IMAGE, home)) != null)
    }

    private fun sampleUrls(): List<Pair<String, Int>> {
        val content = listOf(
            "https://www.news-site.example/static/js/app.4f3a2.js" to RequestType.SCRIPT,
            "https://www.news-site.example/static/css/main.css" to RequestType.STYLESHEET,
            "https://images.news-site.example/2026/11/02/photo-1200x800.jpg" to RequestType.IMAGE,
            "https://fonts.gstatic.com/s/roboto/v30/KFOmCnqEu92Fr1Mu4mxK.woff2" to RequestType.FONT,
            "https://api.news-site.example/v2/comments?article=12345&page=2" to RequestType.XHR,
            "https://cdn.jsdelivr.net/npm/hls.js@1.5.0/dist/hls.min.js" to RequestType.SCRIPT,
            "https://video.news-site.example/hls/stream_720p/segment_00042.ts" to RequestType.MEDIA,
            "https://www.news-site.example/article/2/related?utm_source=home" to RequestType.XHR,
        )
        val ads = listOf(
            "https://securepubads.g.doubleclick.net/tag/js/gpt.js" to RequestType.SCRIPT,
            "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js" to RequestType.SCRIPT,
            "https://www.google-analytics.com/g/collect?v=2&tid=G-XXXX" to RequestType.PING,
            "https://connect.facebook.net/en_US/fbevents.js" to RequestType.SCRIPT,
            "https://static.ads-twitter.com/uwt.js" to RequestType.SCRIPT,
            "https://cdn.taboola.com/libtrc/news-site/loader.js" to RequestType.SCRIPT,
            "https://www.news-site.example/ads/banner_728x90.gif" to RequestType.IMAGE,
            "https://tracking.example-analytics.io/pixel.gif?uid=1" to RequestType.IMAGE,
        )
        return content + ads
    }
}
