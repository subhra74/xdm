// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TestFilterEngine {
    private fun engine(vararg rules: String) = FilterEngine.Builder().addList(rules.asSequence()).build()

    private fun blocked(engine: FilterEngine, url: String, type: Int = RequestType.SCRIPT, page: String = "https://news.example.org/a") =
        engine.shouldBlock(Request(url, type, page)) != null

    @Test
    fun hostAnchorMatchesDomainAndSubdomainsOnly() {
        val e = engine("||ads.example.com^")
        assertTrue(blocked(e, "https://ads.example.com/x.js"))
        assertTrue(blocked(e, "https://cdn.ads.example.com/x.js"), "subdomain")
        assertFalse(blocked(e, "https://badads.example.com/x.js"), "label boundary")
        assertFalse(blocked(e, "https://ads.example.com.evil.org/x.js"), "^ needs a separator")
        assertFalse(blocked(e, "https://example.com/?u=ads.example.com"), "|| anchors to the host")
    }

    @Test
    fun wildcardsSeparatorsAndAnchors() {
        val e = engine("/banner/*/img^", "|https://track.", "swf|", "||cdn.example.net/ad/*.gif")
        assertTrue(blocked(e, "https://x.org/banner/big/img?x=1"))
        assertTrue(blocked(e, "https://x.org/banner/big/img"), "^ matches the end")
        assertFalse(blocked(e, "https://x.org/banner/big/imgs"))
        assertTrue(blocked(e, "https://track.example.com/p"))
        assertFalse(blocked(e, "http://x.org/https://track.example.com/"), "| anchors at the start")
        assertTrue(blocked(e, "https://x.org/movie.swf"))
        assertFalse(blocked(e, "https://x.org/movie.swf?x"), "| anchors at the end")
        assertTrue(blocked(e, "https://cdn.example.net/ad/2026/banner.gif"))
    }

    @Test
    fun exceptionsAndImportant() {
        val e = engine("||tracker.example^", "@@||tracker.example/allowed.js", "||cdn.example^\$important", "@@||cdn.example^")
        assertTrue(blocked(e, "https://tracker.example/t.js"))
        assertFalse(blocked(e, "https://tracker.example/allowed.js"))
        assertTrue(blocked(e, "https://cdn.example/a.js"), "\$important beats exceptions")
    }

    @Test
    fun partyTypeAndDomainOptions() {
        val e = engine(
            "||widgets.example^\$third-party",
            "/pixel.\$image",
            "||video.example^\$domain=news.example.org|~sports.news.example.org",
            "||self.example^\$~third-party,script",
        )
        assertTrue(blocked(e, "https://widgets.example/w.js"))
        assertFalse(blocked(e, "https://widgets.example/w.js", page = "https://www.widgets.example/"), "first-party")
        assertTrue(blocked(e, "https://x.org/pixel.gif", RequestType.IMAGE))
        assertFalse(blocked(e, "https://x.org/pixel.gif", RequestType.SCRIPT))
        assertTrue(blocked(e, "https://video.example/v.mp4", RequestType.MEDIA))
        assertFalse(blocked(e, "https://video.example/v.mp4", RequestType.MEDIA, "https://sports.news.example.org/"))
        assertFalse(blocked(e, "https://video.example/v.mp4", RequestType.MEDIA, "https://other.example.com/"))
        assertTrue(blocked(e, "https://self.example/a.js", page = "https://self.example/"))
        assertFalse(blocked(e, "https://self.example/a.js"), "third-party page")
    }

    @Test
    fun documentAndPopupRulesOnlyApplyToTheirTypes() {
        val e = engine("||malware.example^\$document", "||ads.example/pages/*", "||popads.example^\$popup")
        assertTrue(blocked(e, "https://malware.example/", RequestType.DOCUMENT, "https://malware.example/"))
        assertFalse(blocked(e, "https://ads.example/pages/1", RequestType.DOCUMENT, "https://ads.example/"), "pattern rules don't block pages")
        assertTrue(blocked(e, "https://popads.example/lp", RequestType.POPUP))
        assertFalse(blocked(e, "https://popads.example/lp.js"))
    }

    @Test
    fun plainHostRulesBlockEverythingOnTheHost() {
        // Host (DNS) lists mean "nothing from this host": pages and popups included.
        val e = engine("||ads.example^", "0.0.0.0 tracker.example", "@@||ok.ads.example^")
        assertTrue(blocked(e, "https://ads.example/", RequestType.DOCUMENT, "https://ads.example/"))
        assertTrue(blocked(e, "https://cdn.ads.example/lp", RequestType.POPUP))
        assertTrue(blocked(e, "https://tracker.example/p.gif", RequestType.IMAGE), "hosts-file line")
        assertFalse(blocked(e, "https://ok.ads.example/a.js"), "allowed host")
    }

    @Test
    fun redirectRules() {
        val e = engine(
            "||ads.example^\$script,redirect=noopjs",
            "*\$media,redirect-rule=noopmp4-1s:5,domain=video.example",
            "||cdn.example^\$media",
            "@@||ads.example^\$redirect=noopjs",
            "||none.example^\$redirect=none",
        )
        val js = Request("https://ads.example/a.js", RequestType.SCRIPT, "https://site.example/")
        assertNotNull(e.shouldBlock(js))
        assertEquals("noopjs", e.redirectFor(js))
        val mp4 = Request("https://cdn.example/ad.mp4", RequestType.MEDIA, "https://video.example/watch")
        assertNotNull(e.shouldBlock(mp4))
        assertEquals("noopmp4-1s", e.redirectFor(mp4), "redirect-rule names a stand-in for what another rule blocks")
        assertNull(e.shouldBlock(Request("https://other.example/x.mp4", RequestType.MEDIA, "https://video.example/watch")), "redirect-rule alone doesn't block")
        assertNull(e.shouldBlock(Request("https://none.example/x.js", RequestType.SCRIPT, "https://site.example/")), "redirect=none is dropped")
    }

    @Test
    fun siteOnlyRedirects() {
        val e = engine(
            "||ads.example^\$xhr,redirect=noop.txt",
            "||ads.example^\$xhr,redirect=noopjs,domain=walled.example",
        )
        val elsewhere = Request("https://ads.example/x", RequestType.XHR, "https://site.example/")
        assertEquals("noop.txt", e.redirectFor(elsewhere))
        assertNull(e.redirectFor(elsewhere, siteOnly = true), "a generic redirect is skipped")
        val walled = Request("https://ads.example/x", RequestType.XHR, "https://walled.example/")
        assertEquals("noopjs", e.redirectFor(walled, siteOnly = true), "a redirect written for the site is kept")
    }

    @Test
    fun badFilterCancelsTheRule() {
        val e = engine("||cdn.example^\$third-party", "||cdn.example^\$third-party,badfilter")
        assertFalse(blocked(e, "https://cdn.example/a.js"))
    }

    @Test
    fun skipsRulesItCannotHonour() {
        val e = engine("/ad[0-9]+\\.js/", "||x.example^\$csp=script-src 'none'", "example.com##+js(nobab)", "example.com#?#div:has-text(Ad)")
        assertEquals(0, e.networkRuleCount)
        assertEquals(0, e.cosmeticRuleCount)
    }

    @Test
    fun pageSwitches() {
        val e = engine("@@||trusted.example^\$document", "@@||video.example^\$generichide", "@@||shop.example^\$elemhide")
        assertEquals(FilterEngine.PAGE_DISABLED, e.pageSwitches("https://www.trusted.example/x"))
        assertEquals(FilterEngine.PAGE_NO_GENERIC_ELEMHIDE, e.pageSwitches("https://video.example/watch"))
        assertEquals(FilterEngine.PAGE_NO_ELEMHIDE, e.pageSwitches("https://shop.example/"))
        assertEquals(0, e.pageSwitches("https://other.example/"))
    }

    @Test
    fun elementHidingCssOnlyForNamedSites() {
        val e = engine(
            "##.ad-banner", "news.example.org##.sponsored", "news.example.org##.ad-banner", "~news.example.org##.promo",
            "www.news.example.org#@#.ad-banner", "google.*##.g-ad",
        )
        val news = e.elementHidingCss("news.example.org")
        assertTrue(news.contains(".sponsored") && news.contains(".ad-banner"), news)
        assertTrue(news.startsWith(":is("))
        assertFalse(news.contains(".promo"), "rules for every site aren't compiled")
        val www = e.elementHidingCss("www.news.example.org")
        assertTrue(www.contains(".sponsored"), "parent domain's rules")
        assertFalse(www.contains(".ad-banner"), "cancelled for this site")
        assertEquals("", e.elementHidingCss("blog.example.com"))
        assertTrue(e.elementHidingCss("www.google.co.uk").contains(".g-ad"), "entity rule")
    }

    @Test
    fun thirdPartyUsesRegistrableDomain() {
        assertEquals("example.co.uk", Domains.base("news.example.co.uk"))
        assertEquals("zdf.de", Domains.base("www.zdf.de"))
        assertEquals("example.com", Domains.base("a.b.example.com"))
        assertFalse(Request("https://cdn.bbc.co.uk/x", RequestType.SCRIPT, "https://www.bbc.co.uk/").thirdParty)
        assertTrue(Request("https://cdn.other.co.uk/x", RequestType.SCRIPT, "https://www.bbc.co.uk/").thirdParty)
    }

    @Test
    fun mappedFileMatchesLikeTheList() {
        val compiler = ListCompiler().add(sequenceOf("||ads.example^", "@@||ads.example/ok^", "/banner/*\$image,domain=x.org", "x.org##.ad", "||cdn.example^\$third-party"))
        val file = java.io.File.createTempFile("list", ".xab").apply { deleteOnExit() }
        file.outputStream().use { compiler.write(it, sourceDate = 1234L) }
        val mapped = java.io.RandomAccessFile(file, "r").use { it.channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, it.length()) }
        val list = CompiledList(mapped)
        assertEquals(1234L, list.sourceDate)
        assertEquals(4, list.networkRuleCount)
        val e = FilterEngine(listOf(list))
        assertTrue(blocked(e, "https://ads.example/a.js"))
        assertTrue(blocked(e, "https://sub.ads.example/a.js"))
        assertFalse(blocked(e, "https://ads.example/ok/"))
        assertTrue(blocked(e, "https://cdn.example/a.js"), "host rule with options")
        assertFalse(blocked(e, "https://cdn.example/a.js", page = "https://www.cdn.example/"), "first-party")
        assertNotNull(e.shouldBlock(Request("https://cdn.y/banner/1.png", RequestType.IMAGE, "https://x.org/")))
        assertNull(e.shouldBlock(Request("https://cdn.y/banner/1.png", RequestType.IMAGE, "https://z.org/")))
        assertTrue(e.elementHidingCss("x.org").contains(".ad"))
        assertEquals("||ads.example^", e.shouldBlock(Request("https://a.b.ads.example/x", RequestType.SCRIPT, "https://n.example/"))?.text, "reports the listed host")
    }

    @Test
    fun rejectsOtherFiles() {
        assertThrows(java.io.IOException::class.java) { CompiledList(java.nio.ByteBuffer.wrap(ByteArray(100))) }
    }

    @Test
    fun badFilterInOneListCancelsRulesInAnother() {
        val e = FilterEngine.Builder()
            .addList(sequenceOf("||tracker.example^", "||cdn.example^\$third-party", "0.0.0.0 hosts.example"))
            .addList(sequenceOf("||tracker.example^\$badfilter", "||cdn.example^\$third-party,badfilter", "||hosts.example^\$badfilter"))
            .build()
        assertFalse(blocked(e, "https://tracker.example/a.js"), "plain host rule")
        assertFalse(blocked(e, "https://cdn.example/a.js"), "host rule with options")
        assertFalse(blocked(e, "https://hosts.example/a.js"), "hosts-file line")
    }

    @Test
    fun rulesFromSeveralListsCombine() {
        val e = FilterEngine.Builder()
            .addList(sequenceOf("||ads.example^", "||important.example^\$important"))
            .addList(sequenceOf("@@||ads.example/ok.js", "@@||important.example^"))
            .addList(sequenceOf("@@||free.ads.example^"))
            .build()
        assertTrue(blocked(e, "https://ads.example/a.js"))
        assertFalse(blocked(e, "https://ads.example/ok.js"), "exception from another list")
        assertFalse(blocked(e, "https://free.ads.example/a.js"), "allowed host from another list")
        assertTrue(blocked(e, "https://important.example/a.js"), "\$important from another list")
    }

    @Test
    fun kindsSwitchOff() {
        val e = FilterEngine.Builder().addList(sequenceOf("||ads.example^", "x.org##.ad", "x.org##+js(nowoif)", "@@||trusted.example^\$document")).build()
        val none = e.withKinds(network = false, hiding = false, scriptlets = false)
        assertFalse(blocked(none, "https://ads.example/a.js"))
        assertEquals("", none.elementHidingCss("x.org"))
        assertTrue(none.scriptletRules("x.org").isEmpty())
        assertEquals(FilterEngine.PAGE_DISABLED, none.pageSwitches("https://trusted.example/"), "page switches always apply")
        val scripts = e.withKinds(network = true, hiding = true, scriptlets = false)
        assertTrue(blocked(scripts, "https://ads.example/a.js"))
        assertTrue(scripts.elementHidingCss("x.org").isNotEmpty())
        assertTrue(scripts.scriptletRules("x.org").isEmpty())
    }

    @Test
    fun preprocessorKeepsMobileChromiumBranches() {
        val lines = listOf(
            "||always.example^",
            "!#if env_firefox", "||firefox-only.example^", "!#else", "||not-firefox.example^", "!#endif",
            "!#if env_mobile && !env_safari", "||mobile.example^", "!#endif",
            "!#if (env_safari || env_firefox)", "||apple-or-fox.example^", "!#if env_mobile", "||nested.example^", "!#endif", "!#endif",
        )
        val e = FilterEngine.Builder().addList(lines.asSequence()).build()
        assertTrue(blocked(e, "https://always.example/a.js"))
        assertFalse(blocked(e, "https://firefox-only.example/a.js"))
        assertTrue(blocked(e, "https://not-firefox.example/a.js"))
        assertTrue(blocked(e, "https://mobile.example/a.js"))
        assertFalse(blocked(e, "https://apple-or-fox.example/a.js"))
        assertFalse(blocked(e, "https://nested.example/a.js"), "inside a false block")
    }

    @Test
    fun scriptletRules() {
        val e = FilterEngine.Builder()
            .addList(
                sequenceOf(
                    "videos.example,~safe.videos.example##+js(nowoif)",
                    "news.example##+js(nowoif, /casino|bet/, 10)",
                    "shop.example##+js(prevent-window-open, !shop.example)",
                    "*##+js(nowoif)",
                    "news.example##+js(set-constant.js, foo, true)",
                    "other.example##+js(nowoif.js, ads\\, more)",
                    "other.example#@#+js()",
                    "/^filemoon-[a-z0-9-]+\\.com\$/,film.example##+js(acs, Math.random, x)",
                    "adg.example#%#//scriptlet('set-constant', 'y', 'false')",
                    "adg.example#%#//scriptlet-not-a-scriptlet",
                ),
            )
            .addList(sequenceOf("trusted.example##+js(trusted-set, x, 1)"), trusted = true)
            .build()
        fun args(host: String) = e.scriptletRules(host).map { it.args }
        assertEquals(listOf(listOf("nowoif")), args("www.videos.example"))
        assertEquals(emptyList<List<String>>(), args("safe.videos.example"), "excluded subdomain")
        assertEquals(listOf(listOf("nowoif", "/casino|bet/", "10"), listOf("set-constant", "foo", "true")), args("news.example"))
        assertEquals(listOf(listOf("prevent-window-open", "!shop.example")), args("shop.example"))
        assertEquals(emptyList<List<String>>(), args("unrelated.example"), "no rule runs on every site")
        assertEquals(emptyList<List<String>>(), args("other.example"), "#@#+js() switches all off")
        assertEquals(listOf(listOf("acs", "Math.random", "x")), args("filemoon-abc-1.com"), "regex site")
        assertEquals(listOf(listOf(FilterParser.ADGUARD + "set-constant", "y", "false")), args("adg.example"), "AdGuard syntax")
        assertTrue(e.scriptletRules("trusted.example").single().trusted)
        assertFalse(e.scriptletRules("news.example").first().trusted)
    }
}
