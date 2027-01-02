// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TestSearchEngines {
    @Test
    fun defaultIsGoogle() {
        assertEquals("google", SearchEngines.DEFAULT.id, "the default before anything is picked")
        assertEquals(SearchEngines.DEFAULT, SearchEngines.byId(null), "nothing saved")
        assertEquals(SearchEngines.DEFAULT, SearchEngines.byId("altavista"), "an id no longer in the list")
    }

    @Test
    fun findsEachEngineById() {
        SearchEngines.ALL.forEach { assertEquals(it, SearchEngines.byId(it.id), it.id) }
        assertEquals(SearchEngines.ALL.size, SearchEngines.ALL.map { it.id }.toSet().size, "ids are unique")
    }

    @Test
    fun searchesGoToTheChosenEngine() {
        val expected = mapOf(
            "google" to "https://www.google.com/search?q=",
            "duckduckgo" to "https://duckduckgo.com/?q=",
            "bing" to "https://www.bing.com/search?q=",
            "brave" to "https://search.brave.com/search?q=",
            "startpage" to "https://www.startpage.com/do/search?q=",
            "ecosia" to "https://www.ecosia.org/search?q=",
        )
        assertEquals(expected.keys, SearchEngines.ALL.map { it.id }.toSet(), "the engines offered")
        SearchEngines.ALL.forEach { engine ->
            assertEquals(expected[engine.id] + "a%26b+c%3Dd", UrlInput.toUrl("a&b c=d", engine.searchUrl), engine.id)
            assertTrue(engine.searchUrl.startsWith("https://"), "${engine.id} over HTTPS")
        }
    }

    @Test
    fun newTabsOpenTheEnginesOwnPage() {
        SearchEngines.ALL.forEach { engine ->
            val home = java.net.URI(engine.homeUrl)
            assertEquals("https", home.scheme, engine.id)
            assertEquals(java.net.URI(engine.searchUrl).host, home.host, "${engine.id}: the page its searches go to")
            assertEquals("/", home.path, "${engine.id}: the front page")
        }
        assertEquals("https://www.google.com/", SearchEngines.DEFAULT.homeUrl, "the default new tab")
    }

    @Test
    fun addressesStillOpenAsPages() {
        val ddg = SearchEngines.byId("duckduckgo").searchUrl
        assertEquals("https://example.com", UrlInput.toUrl("example.com", ddg), "a host is not searched for")
    }
}
