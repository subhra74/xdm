// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/** Builds the bundled EasyList + EasyPrivacy snapshot and measures it; prints the numbers. */
class TestFilterListBenchmark {
    // XDM_ADBLOCK_LISTS points the benchmark at another folder of lists (to size up new ones).
    private val dir = (System.getenv("XDM_ADBLOCK_LISTS") ?: System.getProperty("xdm.adblock.lists"))?.let(::File)

    @Test
    fun bundledListsBuildLoadAndMatchQuickly() {
        assumeTrue(dir != null && dir.listFiles { f -> f.name.endsWith(".txt") }?.isNotEmpty() == true, "no lists found")
        val lists = dir!!.listFiles { f -> f.name.endsWith(".txt") }!!.sortedBy { it.name }

        var t = System.nanoTime()
        val builder = FilterEngine.Builder()
        lists.forEach { file -> file.bufferedReader().useLines { builder.addList(it) } }
        val engine = builder.build()
        val buildMs = (System.nanoTime() - t) / 1e6

        val bytes = ByteArrayOutputStream().also { engine.write(it) }.toByteArray()
        t = System.nanoTime()
        val loaded = FilterEngine.read(ByteArrayInputStream(bytes))
        val loadMs = (System.nanoTime() - t) / 1e6

        val urls = sampleUrls()
        // Let the JIT settle first; the machine may be busy (an emulator, a parallel build).
        repeat(30) { urls.forEach { (url, type) -> loaded.shouldBlock(Request(url, type, "https://www.news-site.example/article/1")) } }
        val rounds = 20
        t = System.nanoTime()
        var hits = 0
        repeat(rounds) {
            urls.forEach { (url, type) -> if (loaded.shouldBlock(Request(url, type, "https://www.news-site.example/article/1")) != null) hits++ }
        }
        val perRequestUs = (System.nanoTime() - t) / 1e3 / (rounds * urls.size)

        val css = loaded.elementHidingCss("www.news-site.example", generic = true)
        println(
            "adblock: ${engine.networkRuleCount} network + ${engine.cosmeticRuleCount} cosmetic rules; " +
                "build %.0f ms, compiled %d KB, load %.0f ms, %.1f µs/request (%d of %d sample URLs blocked), generic CSS %d KB"
                    .format(buildMs, bytes.size / 1024, loadMs, perRequestUs, hits / rounds, urls.size, css.length / 1024),
        )
        assertTrue(perRequestUs < 250, "matching must stay well under a millisecond per request")

        // Spot checks against well-known ad and tracker hosts and ordinary content.
        val page = "https://www.news-site.example/"
        assertTrue(loaded.shouldBlock(Request("https://securepubads.g.doubleclick.net/tag/js/gpt.js", RequestType.SCRIPT, page)) != null)
        assertTrue(loaded.shouldBlock(Request("https://www.google-analytics.com/analytics.js", RequestType.SCRIPT, page)) != null)
        assertFalse(loaded.shouldBlock(Request("https://www.news-site.example/static/app.js", RequestType.SCRIPT, page)) != null)
        assertFalse(loaded.shouldBlock(Request("https://upload.wikimedia.org/wikipedia/commons/a/a9/Example.jpg", RequestType.IMAGE, page)) != null)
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
