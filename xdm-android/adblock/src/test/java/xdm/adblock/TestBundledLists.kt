// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.File

/** Checks against the list snapshots the APK build compiles (adblock/lists), with the default lists on. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TestBundledLists {
    private val dir = File(System.getProperty("xdm.adblock.lists") ?: "lists")
    private lateinit var engine: FilterEngine

    @BeforeAll
    fun compile() {
        val lists = BuiltInLists.ALL.filter { it.defaultOn }
        assumeTrue(lists.all { File(dir, "${it.id}.txt").isFile }, "no list snapshots in $dir")
        val compilers = lists.map { list -> File(dir, "${list.id}.txt").bufferedReader().useLines { ListCompiler(list.trusted).add(it) } }
        val cancelled = compilers.flatMapTo(HashSet()) { it.badFilters }
        engine = FilterEngine(compilers.map { it.build(cancelled = cancelled) })
    }

    private fun blocked(url: String, type: Int, page: String) = engine.shouldBlock(Request(url, type, page)) != null

    @Test
    fun blocksKnownAdsAndTrackers() {
        val page = "https://news.example/a"
        assertTrue(blocked("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", RequestType.SCRIPT, page), "host list")
        assertTrue(blocked("https://www.google-analytics.com/analytics.js", RequestType.SCRIPT, page), "EasyPrivacy")
        assertTrue(blocked("https://news.example/static/js/prebid.js", RequestType.SCRIPT, page), "EasyList generic path rule")
        assertTrue(blocked("https://www.pornhub.com/_xa/ads?zone_id=1&preroll_type=json", RequestType.XHR, "https://www.pornhub.com/view_video.php"), "site ad path")
        assertFalse(blocked("https://news.example/static/js/app.js", RequestType.SCRIPT, page))
        assertFalse(blocked("https://upload.wikimedia.org/wikipedia/commons/a/a9/Example.jpg", RequestType.IMAGE, page))
    }

    @Test
    fun siteFixesAndHiding() {
        assertTrue(engine.scriptletRules("doods.to").isNotEmpty(), "video hosts get uBO's detector fixes")
        assertTrue(engine.scriptletRules("www.youtube.com").all { it.trusted }, "uBO's and AdGuard's lists are trusted")
        assertTrue(engine.scriptletRules("www.dailymotion.com").any { it.args.first().startsWith(FilterParser.ADGUARD) }, "AdGuard syntax")
        assertTrue(engine.elementHidingCss("www.reddit.com").isNotEmpty(), "site-specific hiding")
    }

    @Test
    fun scriptletsCanBeSwitchedOff() {
        val off = engine.withKinds(network = true, hiding = true, scriptlets = false)
        assertTrue(off.scriptletRules("doods.to").isEmpty())
        assertNotNull(off.shouldBlock(Request("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", RequestType.SCRIPT, "https://news.example/")))
        assertNull(off.withKinds(network = false, hiding = false, scriptlets = false).shouldBlock(Request("https://pagead2.googlesyndication.com/x.js", RequestType.SCRIPT, "https://news.example/")))
    }
}
