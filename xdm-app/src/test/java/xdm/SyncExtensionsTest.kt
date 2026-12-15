package xdm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xdm.capture.MediaFilter
import xdm.integration.requestFileExts
import java.util.Locale

/** The `requestFileExts` list `/sync` gives the browser extension. */
class SyncExtensionsTest {
    /** The extension's rule (request-watcher.js `isMatchingRequest`): `"." + ext` at the path's end. */
    private fun extensionMatches(exts: List<String>, path: String): Boolean {
        val upath = path.uppercase(Locale.ROOT)
        return exts.any { upath.endsWith("." + it.uppercase(Locale.ROOT)) }
    }

    @Test
    fun subtitleExtensionsGoOutWithoutADot() {
        val exts = requestFileExts(listOf("MP4", "M3U8"), detectSubtitles = true)
        assertTrue(exts.none { it.startsWith(".") }, "no entry may carry a dot: $exts")
        assertTrue(exts.containsAll(MediaFilter.SUBTITLE_EXTENSIONS), "subtitle extensions are sent: $exts")
    }

    @Test
    fun extensionMatchesSubtitlePathsButNotWordEndings() {
        val exts = requestFileExts(listOf("MP4"), detectSubtitles = true)
        assertTrue(extensionMatches(exts, "/anime/x/subtitles/track_0_eng.vtt"), ".vtt path matches")
        assertTrue(extensionMatches(exts, "/subs/Movie.SRT"), ".SRT path matches in any case")
        assertFalse(extensionMatches(exts, "/api/insert"), "a path merely ending in 'srt' must not match")
    }

    @Test
    fun noSubtitleExtensionsWhileDetectionIsOff() {
        assertEquals(listOf("MP4"), requestFileExts(listOf("MP4"), detectSubtitles = false), "only the video extensions")
    }
}
