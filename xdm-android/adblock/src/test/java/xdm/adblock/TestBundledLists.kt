// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

/** Checks against the list snapshots the app bundles (app/src/main/assets/adblock). */
class TestBundledLists {
    private val dir = File("../app/src/main/assets/adblock")

    private fun list(id: String) = File(dir, "$id.txt").also { assumeTrue(it.isFile, "no bundled $id") }

    @Test
    fun bundledListsBuildAndBlockKnownAdHosts() {
        val b = FilterEngine.Builder()
        listOf("hagezi-light", "hagezi-popupads", "easylist-site-block", "easylist-adult-block", "ubo-quick-fixes").forEach { id ->
            list(id).bufferedReader().useLines { b.addList(it, trusted = id.startsWith("ubo-")) }
        }
        list("ubo-scriptlets").bufferedReader().useLines { b.addList(it, scriptletsOnly = true, trusted = true) }
        val e = b.build()
        val page = "https://news.example/a"
        assertNotNull(e.shouldBlock(Request("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", RequestType.SCRIPT, page)))
        // A first-party pre-roll endpoint only EasyList's adult section knows.
        assertNotNull(e.shouldBlock(Request("https://www.pornhub.com/_xa/ads?zone_id=1&preroll_type=json", RequestType.XHR, "https://www.pornhub.com/view_video.php")))
        assertTrue(e.scriptletRules("doods.to").isNotEmpty(), "video hosts get uBO's detector fixes")
        assertTrue(e.scriptletRules("www.youtube.com").all { it.trusted }, "uBO's own lists are trusted")
    }

    @Test
    fun adGuardMobileScriptletsUseAdGuardSyntax() {
        val b = FilterEngine.Builder()
        list("adguard-mobile").bufferedReader().useLines { b.addList(it, trusted = true) }
        val rules = b.build().scriptletRules("www.dailymotion.com")
        assertTrue(rules.any { it.args.first() == FilterParser.ADGUARD + "set-constant" }, "AdGuard rules: $rules")
    }
}
