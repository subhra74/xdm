package xdm

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xdm.app.preview.ByteRange
import xdm.app.preview.PreviewServer
import xdm.app.preview.Previews
import xdm.core.downloaders.FilePreview
import xdm.core.downloaders.PreviewStatus
import xdm.core.downloaders.SegmentPreview
import xdm.integration.BrowserIntegration
import xdm.integration.HttpServer
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.random.Random

/** The `/play` route a player reads a running download from, behind the integration server's own request checks. */
class PreviewServerTest {
    @TempDir
    lateinit var dir: File

    // Not an id a real download has: closing a preview deletes the playlist file named after it.
    private val id = Random.nextLong(Long.MIN_VALUE, -1)
    private val data = Random(5).nextBytes(300_000)
    private val ready = AtomicLong(data.size.toLong())

    @Volatile
    private var ended = false

    @Volatile
    private var status: PreviewStatus = PreviewStatus.NotReady
    private lateinit var server: HttpServer
    private var port = 0
    private val sockets = ArrayList<Socket>()

    @BeforeEach
    fun setup() {
        val file = File(dir, "movie.part").apply { writeBytes(data) }
        status = PreviewStatus.Ready(object : FilePreview {
            override val path = file.path
            override val size = data.size.toLong()
            override val ended get() = this@PreviewServerTest.ended
            override fun readyBytes() = ready.get()
        })
        val listening = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        port = listening.localPort
        server = HttpServer(listening, BrowserIntegration.RequestFilter(port)) { ctx -> PreviewServer.handle(ctx) { status } }
        server.start()
    }

    @AfterEach
    fun tearDown() {
        ended = true
        Previews.close(id)
        sockets.forEach { runCatching { it.close() } }
        server.stop()
    }

    private class Reply(val head: List<String>, val body: InputStream) {
        val code = head.first().split(' ')[1].toInt()
        fun header(name: String) = head.firstOrNull { it.startsWith("$name:", ignoreCase = true) }?.substringAfter(':')?.trim()
    }

    private fun request(path: String, vararg headers: String, method: String = "GET"): Reply {
        val socket = Socket("127.0.0.1", port).apply { soTimeout = 10_000 }.also { sockets += it }
        val lines = listOf("$method $path HTTP/1.1", "Host: 127.0.0.1:$port", *headers)
        socket.getOutputStream().apply { write((lines.joinToString("\r\n") + "\r\n\r\n").toByteArray()); flush() }
        val input = socket.getInputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { check(it != -1) { "closed: $head" } }.toChar())
        return Reply(head.toString().trim().split("\r\n"), input)
    }

    private fun link(name: String = "movie.mp4") = "/play/${Previews.open(id).token}/$name"

    @Test
    fun `ranges are parsed as players send them`() {
        assertEquals(ByteRange.Part(0, 99), ByteRange.parse("bytes=0-", 100))
        assertEquals(ByteRange.Part(10, 20), ByteRange.parse("Bytes=10-20", 100))
        assertEquals(ByteRange.Part(10, 99), ByteRange.parse("bytes=10-5000", 100), "cut to the file")
        assertEquals(ByteRange.Unsatisfiable, ByteRange.parse("bytes=100-", 100))
        for (whole in listOf(null, "", "bytes=-5", "bytes=0-1,5-6", "items=0-1", "bytes=20-10", "bytes=99999999999999999999-")) {
            assertEquals(ByteRange.Whole, ByteRange.parse(whole, 100), "$whole")
        }
    }

    @Test
    fun `whole file and ranges`() {
        val whole = request(link())
        assertEquals(200, whole.code)
        assertEquals("video/mp4", whole.header("Content-Type"))
        assertEquals("bytes", whole.header("Accept-Ranges"))
        assertArrayEquals(data, whole.body.readAllBytes())

        val part = request(link(), "Range: bytes=1000-1999")
        assertEquals(206, part.code)
        assertEquals("bytes 1000-1999/${data.size}", part.header("Content-Range"))
        assertArrayEquals(data.copyOfRange(1000, 2000), part.body.readAllBytes())

        assertEquals(416, request(link(), "Range: bytes=${data.size}-").code)
        val head = request(link(), method = "HEAD")
        assertEquals("${data.size}", head.header("Content-Length"))
        assertEquals(0, head.body.readAllBytes().size)
    }

    @Test
    fun `a reply waits for bytes that are still to come and never sends others`() {
        ready.set(1000)
        val reply = request(link(), "Range: bytes=500-")
        assertEquals("${data.size - 500}", reply.header("Content-Length"), "the full length is announced")
        assertArrayEquals(data.copyOfRange(500, 1000), reply.body.readNBytes(500))
        Thread.sleep(500)
        assertEquals(0, reply.body.available(), "nothing past what is ready")
        ready.set(data.size.toLong())
        assertArrayEquals(data.copyOfRange(1000, data.size), reply.body.readAllBytes())
    }

    @Test
    fun `a reply is cut when the download ends`() {
        ready.set(1000)
        val reply = request(link())
        reply.body.readNBytes(1000)
        ended = true
        assertEquals(-1, reply.body.read())
    }

    @Test
    fun `closing cuts replies, frees the file and refuses the link`() {
        ready.set(1000)
        val path = link()
        val reply = request(path)
        reply.body.readNBytes(1000)
        var told = false
        Previews.open(id).whenClosed { told = true }

        val before = System.nanoTime()
        Previews.close(id)
        assertTrue((System.nanoTime() - before) / 1_000_000 < 1500, "the reply was still open after the wait")
        assertTrue(told, "the dialog is told")
        assertTrue(runCatching { reply.body.read() }.getOrDefault(-1) == -1)
        assertEquals(404, request(path).code, "the old link is dead")
        assertNotEquals(path, link(), "a new preview has another token")
    }

    @Test
    fun `closing while requests keep coming leaves none reading`() {
        val entry = Previews.open(id)
        val path = link()
        val workers = List(4) { thread { repeat(20) { runCatching { request(path).body.readAllBytes() } } } }
        Thread.sleep(30)
        Previews.close(id)
        assertNull(entry.open(), "nothing can start reading after close returned")
        workers.forEach { it.join(20_000) }
        assertFalse(workers.any { it.isAlive })
        assertNull(Previews.find(entry.token))
    }

    @Test
    fun `a web page can't use it`() {
        val path = link()
        assertEquals(403, request(path, "Origin: https://evil.example").code)
        assertEquals(403, request(path, "Origin: chrome-extension://abc").code)
        assertEquals(405, request(path, "Content-Length: 0", method = "POST").code)
        assertEquals(404, request("/play/${"0".repeat(32)}/movie.mp4").code)
        assertEquals(404, request("/play/$id/movie.mp4").code, "the id is no token")
    }

    @Test
    fun `not more than eight replies at once`() {
        ready.set(10)
        val path = link()
        val held = List(8) { request(path).also { it.body.readNBytes(10) } }
        assertTrue(held.all { it.code == 200 })
        assertEquals(503, request(path).code)
    }

    @Test
    fun `segments, keys and the playlist`() {
        val segment = File(dir, "s1").apply { writeBytes(data) }
        val key = ByteArray(16) { it.toByte() }
        var playlist: String? = null
        status = PreviewStatus.Ready(object : SegmentPreview {
            override val ended get() = this@PreviewServerTest.ended
            override fun playlist(name: String) = if (name == SegmentPreview.ENTRY) playlist else null
            override fun segment(name: String) = if (name == "1.ts") SegmentPreview.SegmentFile(segment.path, 100) else null
            override fun key(index: Int) = key.takeIf { index == 0 }
        })
        val media = request(link("seg/1.ts"))
        assertEquals("video/mp2t", media.header("Content-Type"))
        assertArrayEquals(data.copyOfRange(100, data.size), media.body.readAllBytes(), "without what precedes the media")
        assertArrayEquals(key, request(link("key/0")).body.readAllBytes())
        for (missing in listOf("seg/2.ts", "key/1", "key/x", "other")) assertEquals(404, request(link(missing)).code, missing)

        thread { Thread.sleep(600); playlist = "#EXTM3U\n" }
        val reply = request(link("index.m3u8"))
        assertEquals(200, reply.code, "waits for the first segment")
        assertEquals("application/vnd.apple.mpegurl", reply.header("Content-Type"))
        assertEquals("#EXTM3U\n", String(reply.body.readAllBytes()))
    }

    @Test
    fun `media is told by its extension`() {
        assertTrue(Previews.isMedia("a.b.MP4"))
        assertTrue(Previews.isMedia("song.flac"))
        for (name in listOf(null, "", "mp4", "x.zip", "x.mp4.part")) assertFalse(Previews.isMedia(name), "$name")
    }
}
