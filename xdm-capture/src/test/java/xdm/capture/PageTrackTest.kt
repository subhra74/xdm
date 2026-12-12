package xdm.capture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xdm.core.downloaders.SubtitleTrack
import java.io.File

/** The player's `<track>`s (`/track`): labels for captured subtitles, and page-built text. */
class PageTrackTest {
    @TempDir
    lateinit var dir: File

    private val fetched = ArrayList<String>()
    private val bodies = HashMap<String, String>()
    private lateinit var tracker: CapturedVideoTracker

    private val detector = SubtitleDetector(object : SubtitleDetector.Env {
        override fun execute(task: () -> Unit) = task()

        override fun fetch(url: String, msg: ExtensionMessage, maxBytes: Int): ByteArray? {
            fetched.add(url)
            return bodies[url]?.toByteArray()
        }

        override fun offer(subtitle: CapturedSubtitle) = tracker.addSubtitle(subtitle)

        override fun relabel(tabId: String?, url: String, change: (CapturedSubtitle) -> CapturedSubtitle) =
            tracker.relabelSubtitle(tabId, url, change)

        override fun saveText(text: String): File = File(dir, "${fetched.size}-${text.hashCode()}.txt").apply { writeText(text) }
    })

    private val file = "WEBVTT\n\n00:00:01.000 --> 00:42:10.000\nHello\n"
    private val srt = "1\n00:00:06,119 --> 00:00:09,792\nLook\n"
    private val opaque = "https://cdnx.example/uwu/v1.FuVKDycOKxSMSk"

    private fun media(url: String) =
        ExtensionMessage(url = url, tabId = "7", tabUrl = "https://site.example/watch", tabTitle = "Show Ep 1")

    private fun tracks(vararg t: PageTrack) = PageTrackMessage(
        tabId = "7", tabUrl = "https://site.example/watch", tabTitle = "Show Ep 1",
        frameUrl = "https://player.example/e/1", tracks = t.toList(),
    )

    private fun only() = tracker.videoList.single { it.subtitle }.let { tracker.getSubtitle(it.id)!! }

    @BeforeEach
    fun setup() {
        tracker = CapturedVideoTracker()
        FakeCaptureHost.install(tracker)
    }

    @Test
    fun labelAfterTheCapture_namesTheCapturedSubtitle() {
        bodies[opaque] = file
        detector.onMediaMessage(media(opaque))
        assertEquals("Show Ep 1.vtt", only().task.fileName)
        detector.onPageTracks(tracks(PageTrack(url = opaque, label = "English (Forced)", language = "english (forced)", kind = "captions")))
        val s = only()
        assertEquals("Show Ep 1.English (Forced).vtt", s.task.fileName, "srclang is no tag, so the label names it")
        assertEquals("[VTT] English (Forced) 00:42:10", s.display.descriptionText)
        assertNull(s.language)
        assertEquals(listOf(opaque), fetched, "already captured: not fetched again")
    }

    @Test
    fun trackNotLoaded_isNeverFetched_andItsLabelWaitsForTheBrowsersRequest() {
        bodies[opaque] = file
        detector.onPageTracks(tracks(PageTrack(url = opaque, label = "Arabic", language = "ar", kind = "subtitles")))
        assertTrue(fetched.isEmpty(), "XDM never requests a track the player listed")
        assertEquals(0, tracker.videoList.size, "nothing to offer until the browser loads it")
        // The user picks it in the player: the browser's own request comes in.
        detector.onMediaMessage(media(opaque))
        val s = only()
        assertEquals("Show Ep 1.ar.vtt", s.task.fileName)
        assertEquals("ar", s.language)
        assertEquals("[VTT] Arabic 00:42:10", s.display.descriptionText)
        assertEquals(listOf(opaque), fetched, "fetched once, from the browser's request")
        assertNull(s.textFile)
    }

    @Test
    fun loadedTrackServedAsPlainText_isOfferedFromItsCues_withoutAFetch() {
        // The server sent it as text/plain, so the browser's request never looked like a subtitle.
        detector.onPageTracks(tracks(PageTrack(url = opaque, label = "English", language = "en", kind = "captions", body = file)))
        val s = only()
        assertTrue(fetched.isEmpty(), "the page's copy is used, nothing is requested")
        assertEquals(opaque, s.task.url, "listed under the track's real URL")
        assertEquals("Show Ep 1.en.vtt", s.task.fileName)
        assertEquals(file, s.textFile!!.readText())
    }

    @Test
    fun sameUrl_theFirstCaptureStays() {
        bodies[opaque] = file
        detector.onMediaMessage(media(opaque))
        detector.onPageTracks(tracks(PageTrack(url = opaque, label = "English", language = "en", body = file)))
        val s = only()
        assertNull(s.textFile, "the browser's file came first and stays")
        assertEquals("Show Ep 1.en.vtt", s.task.fileName, "the label still applies")

        val other = "$opaque-2"
        bodies[other] = file
        detector.onPageTracks(tracks(PageTrack(url = other, label = "French", language = "fr", body = file)))
        detector.onMediaMessage(media(other))
        assertEquals(listOf(opaque), fetched, "the page's copy came first: the browser's request is not fetched")
        assertEquals(2, tracker.videoList.count { it.subtitle })
    }

    @Test
    fun failedFetch_doesNotBlockALaterRequest() {
        detector.onMediaMessage(media(opaque))
        assertEquals(0, tracker.videoList.size, "refused: nothing offered")
        bodies[opaque] = file
        detector.onMediaMessage(media(opaque))
        assertEquals(listOf(opaque, opaque), fetched, "looked at again")
        assertEquals("Show Ep 1.vtt", only().task.fileName)
    }

    @Test
    fun srclangTag_overridesALanguageGuessedFromTheUrl() {
        val url = "https://c.example/s/movie_en.vtt"
        bodies[url] = file
        detector.onMediaMessage(media(url))
        detector.onPageTracks(tracks(PageTrack(url = url, label = "Deutsch", language = "de")))
        assertEquals("Show Ep 1.de.vtt", only().task.fileName)
    }

    @Test
    fun pageBuiltTrack_isOfferedFromItsTextAndKeptInAFile() {
        val blob = "blob:https://player.example/0b8f"
        detector.onPageTracks(tracks(PageTrack(url = blob, label = "English", language = "en", kind = "captions", body = srt)))
        val s = only()
        assertEquals("Show Ep 1.en.srt", s.task.fileName)
        assertEquals(blob, s.task.url)
        assertNotNull(s.textFile)
        val text = s.textFile!!
        assertEquals(srt, text.readText())
        assertTrue(fetched.isEmpty(), "a blob: URL is never fetched")
        tracker.clearTab("7")
        assertFalse(text.exists(), "the file goes with its tab")
    }

    @Test
    fun pageBuiltTrackWithoutText_isSkipped() {
        detector.onPageTracks(tracks(PageTrack(url = "blob:https://player.example/1", label = "English")))
        assertEquals(0, tracker.videoList.size)
    }

    @Test
    fun metadataAndChapterTracks_areIgnored() {
        bodies[opaque] = file
        detector.onPageTracks(tracks(PageTrack(url = opaque, kind = "metadata"), PageTrack(url = opaque, kind = "chapters")))
        assertTrue(fetched.isEmpty())
        assertEquals(0, tracker.videoList.size)
    }

    @Test
    fun streamSubtitles_areListedByName() {
        val tracks = listOf(
            SubtitleTrack(name = "English", language = "eng"),
            SubtitleTrack(name = "English [CC]", language = "eng"),
        )
        assertEquals("720p · CC: English, English [CC]", VideoHelper.withSubtitles("720p", tracks))
        assertEquals("CC: English", VideoHelper.withSubtitles(" ", tracks.take(1)))
        val many = (1..5).map { SubtitleTrack(name = "L$it", language = "") }
        assertEquals("720p · CC: L1, L2, L3 +2", VideoHelper.withSubtitles("720p", many))
        assertEquals("720p", VideoHelper.withSubtitles("720p", emptyList()))
        assertEquals("?", VideoHelper.subtitleTrackName(SubtitleTrack(name = "", language = "")))
        assertEquals(
            java.util.Locale.forLanguageTag("en").displayName,
            VideoHelper.subtitleTrackName(SubtitleTrack(name = "", language = "en")),
            "no name: the language's name",
        )
    }
}
