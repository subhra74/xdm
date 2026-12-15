// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

/** The search engines the address bar can send a search to (Settings → Browser → Search engine). */
object SearchEngines {
    /**
     * [searchUrl] ends where the URL-encoded query goes; [homeUrl] is the engine's own page, which new tabs open
     * unless Settings → Browser → New tab page says otherwise. [name] is a product name: never translated.
     */
    class Engine(val id: String, val name: String, val searchUrl: String, val homeUrl: String)

    val ALL = listOf(
        Engine("google", "Google", "https://www.google.com/search?q=", "https://www.google.com/"),
        Engine("duckduckgo", "DuckDuckGo", "https://duckduckgo.com/?q=", "https://duckduckgo.com/"),
        Engine("bing", "Bing", "https://www.bing.com/search?q=", "https://www.bing.com/"),
        Engine("brave", "Brave Search", "https://search.brave.com/search?q=", "https://search.brave.com/"),
        Engine("startpage", "Startpage", "https://www.startpage.com/do/search?q=", "https://www.startpage.com/"),
        Engine("ecosia", "Ecosia", "https://www.ecosia.org/search?q=", "https://www.ecosia.org/"),
    )

    val DEFAULT = ALL.first()

    /** The engine saved as [id]; the default when nothing is saved or the id is no longer in the list. */
    fun byId(id: String?): Engine = ALL.firstOrNull { it.id == id } ?: DEFAULT
}
