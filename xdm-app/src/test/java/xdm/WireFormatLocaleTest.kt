package xdm

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import xdm.app.I8N
import xdm.core.downloaders.web.streaming.manifest.dash.parseMpdManifest
import xdm.core.media.subtitle.WebVtt
import xdm.core.network.http.Range
import xdm.core.network.http.impl.HttpClientImpl
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Collections
import java.util.Locale

/**
 * Persian (and Nepali) number formatting uses its own digits. Selecting the language sets the format
 * locale, so what goes to a server or into a file must not follow it; what the user reads still does.
 */
class WireFormatLocaleTest {

    private lateinit var previousFormatLocale: Locale

    @BeforeEach
    fun selectPersian() {
        previousFormatLocale = Locale.getDefault(Locale.Category.FORMAT)
        assertTrue(I8N.loadTexts("fa"))
        assertEquals("۱۰۲۴", String.format("%d", 1024), "Persian is the format locale, so %d gives Persian digits")
    }

    @AfterEach
    fun reset() {
        I8N.loadTexts(I8N.BASE)
        Locale.setDefault(Locale.Category.FORMAT, previousFormatLocale)
    }

    @Test
    fun rangeHeaderStaysAscii() {
        val ranges = Collections.synchronizedList(mutableListOf<String?>())
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { ex ->
                ranges += ex.requestHeaders.getFirst("Range")
                ex.sendResponseHeaders(206, -1)
                ex.close()
            }
            start()
        }
        val client = HttpClientImpl(1)
        try {
            val url = "http://127.0.0.1:${server.address.port}/file.bin"
            client.getResponse(url, null, null, Range(1024)).getOrThrow().close()
            client.getResponse(url, null, null, Range(1024, 2047)).getOrThrow().close()
        } finally {
            client.close()
            server.stop(0)
        }
        assertEquals(listOf("bytes=1024-", "bytes=1024-2047"), ranges.toList())
    }

    @Test
    fun dashSegmentUrlStaysAscii() {
        val mpd = """
            <MPD type="static" mediaPresentationDuration="PT2S" xmlns="urn:mpeg:dash:schema:mpd:2011">
              <Period><AdaptationSet mimeType="video/mp4">
                <Representation id="v" bandwidth="1000" codecs="avc1.42c00d">
                  <SegmentTemplate media="seg-${'$'}Number%05d${'$'}.m4s" duration="1" timescale="1"/>
                </Representation>
              </AdaptationSet></Period>
            </MPD>
        """.trimIndent()
        val video = mpd.byteInputStream().use { parseMpdManifest(it, "https://example.com/v.mpd", null) }.first().video!!
        assertEquals("https://example.com/seg-00001.m4s", video.segments[0].url.toString())
    }

    @Test
    fun srtTimestampsStayAscii() {
        val srt = WebVtt.formatSrt(listOf(WebVtt.Cue(3_723_004, 3_725_000, "hi")))
        assertTrue(srt.startsWith("1\r\n01:02:03,004 --> 01:02:05,000\r\n"), srt)
    }
}
