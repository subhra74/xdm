// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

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
        val bytes = ByteArrayOutputStream().also { e.write(it) }.toByteArray()
        assertEquals("noopmp4-1s", FilterEngine.read(ByteArrayInputStream(bytes)).redirectFor(mp4), "kept in the compiled file")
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
    fun elementHidingCss() {
        val e = engine("##.ad-banner", "news.example.org##.sponsored", "~news.example.org##.promo", "news.example.org#@#.ad-banner", "google.*##.g-ad")
        val news = e.elementHidingCss("news.example.org", generic = true)
        assertTrue(news.contains(".sponsored"))
        assertFalse(news.contains(".ad-banner"), "cancelled for this site")
        assertFalse(news.contains(".promo"), "excluded for this site")
        val other = e.elementHidingCss("blog.example.com", generic = true)
        assertTrue(other.contains(".ad-banner") && other.contains(".promo"))
        assertFalse(other.contains(".sponsored"))
        assertEquals("", e.elementHidingCss("blog.example.com", generic = false))
        assertTrue(e.elementHidingCss("www.google.co.uk", generic = false).contains(".g-ad"), "entity rule")
        assertTrue(other.startsWith(":is("))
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
    fun compiledFormRoundTrips() {
        val e = engine("||ads.example^", "@@||ads.example/ok^", "/banner/*\$image,domain=x.org", "x.org##.ad", "##.generic-ad")
        val bytes = ByteArrayOutputStream().also { e.write(it) }.toByteArray()
        val loaded = FilterEngine.read(ByteArrayInputStream(bytes))
        assertEquals(e.networkRuleCount, loaded.networkRuleCount)
        assertTrue(blocked(loaded, "https://ads.example/a.js"))
        assertFalse(blocked(loaded, "https://ads.example/ok/"))
        assertNotNull(loaded.shouldBlock(Request("https://cdn.y/banner/1.png", RequestType.IMAGE, "https://x.org/")))
        assertNull(loaded.shouldBlock(Request("https://cdn.y/banner/1.png", RequestType.IMAGE, "https://z.org/")))
        assertEquals(e.elementHidingCss("x.org", true), loaded.elementHidingCss("x.org", true))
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
        val bytes = ByteArrayOutputStream().also { e.write(it) }.toByteArray()
        val read = FilterEngine.read(ByteArrayInputStream(bytes))
        assertEquals(args("news.example"), read.scriptletRules("news.example").map { it.args })
        assertTrue(read.scriptletRules("trusted.example").single().trusted, "trust kept in the compiled file")
    }
}
