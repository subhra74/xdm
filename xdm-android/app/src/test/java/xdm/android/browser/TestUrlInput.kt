// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TestUrlInput {
    private val search = UrlInput.GOOGLE_SEARCH

    @Test
    fun keepsWebUrls() {
        assertEquals("https://example.com/a?b=1", UrlInput.toUrl("  https://example.com/a?b=1 "))
        assertEquals("HTTP://Example.com", UrlInput.toUrl("HTTP://Example.com"))
        assertEquals("about:blank", UrlInput.toUrl("about:blank"))
    }

    @Test
    fun addsHttpsToHosts() {
        assertEquals("https://example.com", UrlInput.toUrl("example.com"))
        assertEquals("https://sub.example.co.uk/path#x", UrlInput.toUrl("sub.example.co.uk/path#x"))
        assertEquals("https://example.com:8443/x", UrlInput.toUrl("example.com:8443/x"))
        assertEquals("https://xn--bcher-kva.example", UrlInput.toUrl("xn--bcher-kva.example"))
    }

    @Test
    fun usesHttpForLocalHosts() {
        assertEquals("http://localhost:8080/", UrlInput.toUrl("localhost:8080/"))
        assertEquals("http://192.168.1.10", UrlInput.toUrl("192.168.1.10"))
        assertEquals("http://[::1]:8597/sync", UrlInput.toUrl("[::1]:8597/sync"))
    }

    @Test
    fun searchesEverythingElse() {
        assertEquals(search + "video+downloader", UrlInput.toUrl("video downloader"))
        assertEquals(search + "kotlin", UrlInput.toUrl("kotlin"))
        assertEquals(search + "readme.txt+example", UrlInput.toUrl("readme.txt example"), "spaces always mean a search")
        assertEquals(search + "example.c0m", UrlInput.toUrl("example.c0m"), "a TLD has no digits")
        assertEquals(search + "javascript%3Aalert%281%29", UrlInput.toUrl("javascript:alert(1)"))
        assertEquals(search + "file%3A%2F%2F%2Fsdcard", UrlInput.toUrl("file:///sdcard"))
        assertEquals(search + "user%40example.com", UrlInput.toUrl("user@example.com"))
        assertEquals(search + "example.com%3Aport", UrlInput.toUrl("example.com:port"))
        assertEquals("", UrlInput.toUrl("   "))
    }

    @Test
    fun showsHostOnly() {
        assertEquals("example.com", UrlInput.display("https://www.example.com/watch?v=1"))
        assertEquals("videos.example.org:8080", UrlInput.display("http://user@videos.example.org:8080/x"))
        assertEquals("about:blank", UrlInput.display("about:blank"))
        assertTrue(UrlInput.isSecure("HTTPS://a.b"))
        assertFalse(UrlInput.isSecure("http://a.b"))
    }

    @Test
    fun desktopUserAgentKeepsChromeVersion() {
        val mobile = "Mozilla/5.0 (Linux; Android 16; sdk_gphone64_arm64 Build/BP22; wv) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Version/4.0 Chrome/141.0.7390.122 Mobile Safari/537.36"
        assertEquals(
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.7390.122 Safari/537.36",
            UserAgents.desktop(mobile),
        )
    }
}
