// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xdm.core.downloaders.DashDownloadTaskInfo
import xdm.core.downloaders.ExtractorSource
import xdm.core.downloaders.HlsDownloadTaskInfo
import xdm.core.downloaders.HttpDownloadTaskInfo
import xdm.core.downloaders.SubtitleTrack
import xdm.core.downloaders.TaskInfoDB
import xdm.core.downloaders.TorrentDownloadTaskInfo
import xdm.core.downloaders.web.http.Chunk
import xdm.core.downloaders.web.http.ChunkStatus
import xdm.core.downloaders.web.http.HttpDownloaderTask
import xdm.core.downloaders.web.http.HttpTaskContext
import xdm.core.downloaders.web.loadHlsState
import xdm.core.downloaders.web.loadState
import xdm.core.downloaders.web.saveState
import xdm.core.downloaders.web.streaming.downloader.HlsTaskContext
import xdm.core.downloaders.web.streaming.downloader.StreamingChunk
import xdm.core.downloaders.web.streaming.manifest.dash.DashSegment
import xdm.core.network.http.HeaderMap
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression for CODE_REVIEW B3 and the 64 KB `writeUTF` limit (B21) in download persistence.
 *
 * - `TaskInfoDB` must persist cookie, headers, origin and the user-selected folder for HTTP, HLS and
 *   DASH, so queued / "download later" tasks (built from `task-<id>.info` with no `.state` yet) keep
 *   their auth, and load-modify-save paths such as "Refresh link" do not wipe them.
 * - Strings in `.info` and `.state` files must survive values larger than 64 KB (big cookies,
 *   long signed URLs); `DataOutputStream.writeUTF` throws above that.
 */
class TestTaskInfoDB : HttpDownloadTestBase() {

    private val headers: HeaderMap = mapOf(
        "Referer" to listOf("https://example.com/watch?v=1"),
        "X-Token" to listOf("abc", "def"),
    )

    /** A string whose modified-UTF-8 encoding is well over 64 KB (includes multi-byte chars). */
    private fun big(prefix: String) = prefix + "é".repeat(40_000) + "x".repeat(10_000)

    private fun db() = TaskInfoDB(work.absolutePath)

    private fun httpTask(id: Long, url: String = "https://example.com/file.bin") = HttpDownloadTaskInfo(
        id = id, url = url, fileName = "file.bin", respectFileName = true,
        cookie = "session=s3cr3t; theme=dark", headers = headers, origin = "https://example.com/page",
        categoryId = "CAT_VIDEOS", targetFolder = "/downloads",
        maxPiece = 4, authInfo = null, knownFileSize = 1234L
    )

    @Test
    fun http_roundTripKeepsCookieHeadersOriginAndFolder() {
        val task = httpTask(1)
        db().saveHttpTask(task)
        assertEquals(task, db().getHttpTask(1))
    }

    @Test
    fun http_roundTripKeepsSourceLink() {
        val task = httpTask(4).copy(sourceUrl = "https://site.example/get?id=7", sourceCookie = "session=abc")
        db().saveHttpTask(task)
        val loaded = db().getHttpTask(4)!!
        assertEquals("https://site.example/get?id=7", loaded.sourceUrl, "source link survives a restart")
        assertEquals("session=abc", loaded.sourceCookie, "source cookies survive a restart")
        db().saveHttpTask(httpTask(5))
        assertEquals(null, db().getHttpTask(5)!!.sourceUrl, "no source link when there was no redirect")
    }

    @Test
    fun http_roundTripKeepsConvertToSrt() {
        val task = httpTask(2).copy(convertToSrt = true)
        db().saveHttpTask(task)
        assertEquals(true, db().getHttpTask(2)!!.convertToSrt, "Save as SRT survives a restart")
        db().saveHttpTask(httpTask(3))
        assertEquals(false, db().getHttpTask(3)!!.convertToSrt)
    }

    @Test
    fun http_roundTripKeepsSavedFromText() {
        db().saveHttpTask(httpTask(4).copy(savedFromText = true))
        assertEquals(true, db().getHttpTask(4)!!.savedFromText, "a subtitle saved from text stays unrestartable")
        db().saveHttpTask(httpTask(5))
        assertEquals(false, db().getHttpTask(5)!!.savedFromText)
    }

    @Test
    fun http_roundTripKeepsDownloadInOrder() {
        db().saveHttpTask(httpTask(6).copy(downloadInOrder = true))
        assertEquals(true, db().getHttpTask(6)!!.downloadInOrder)
        db().saveHttpTask(httpTask(7))
        assertEquals(false, db().getHttpTask(7)!!.downloadInOrder)
    }

    @Test
    fun hls_roundTripKeepsCookieHeadersOriginAndFolder() {
        val task = HlsDownloadTaskInfo(
            id = 2, fileName = "v.mp4", tempDir = "/tmp/v", respectFileName = false,
            cookie = "cf=1", headers = headers, origin = "https://example.com/hls",
            categoryId = "CAT_VIDEOS", targetFolder = "/downloads",
            maxPiece = 0, authInfo = null, url = "https://cdn.example.com/master.m3u8",
            audioUrl = "https://cdn.example.com/audio.m3u8", audioOnly = false, independent = true,
            subtitles = listOf(
                SubtitleTrack("English", "en", playlistUrl = "https://cdn.example.com/en.m3u8", isDefault = true),
            ),
        )
        db().saveHlsTask(task)
        assertEquals(task, db().getHlsTask(2))
    }

    @Test
    fun hls_keepOriginalFormatIsSavedAndOffByDefault() {
        val task = HlsDownloadTaskInfo(
            id = 4, fileName = "t.ts", tempDir = "/tmp/t", respectFileName = false, cookie = null, headers = null,
            origin = null, categoryId = null, targetFolder = "/downloads", maxPiece = 0, authInfo = null,
            url = "https://cdn.example.com/v.m3u8", audioUrl = null, independent = false,
        )
        db().saveHlsTask(task)
        assertEquals(false, db().getHlsTask(4)!!.keepOriginalFormat, "off unless chosen")
        db().saveHlsTask(task.copy(keepOriginalFormat = true))
        assertEquals(true, db().getHlsTask(4)!!.keepOriginalFormat, "kept as chosen")
    }

    @Test
    fun dash_roundTripKeepsCookieHeadersOriginAndFolder() {
        val task = DashDownloadTaskInfo(
            id = 3, fileName = "d.mp4", tempDir = "/tmp/d", respectFileName = false,
            cookie = "cf=2", headers = headers, origin = "https://example.com/dash",
            categoryId = null, targetFolder = "/downloads",            maxPiece = 0, authInfo = null,
            videoSegments = listOf(
                DashSegment("https://cdn.example.com/init.mp4".toHttpUrl(), null, init = true),
                DashSegment("https://cdn.example.com/v1.m4s".toHttpUrl(), Pair(0L, 99L), duration = 2.002),
            ),
            audioSegments = listOf(DashSegment("https://cdn.example.com/a1.m4s".toHttpUrl(), null)),
            url = "https://cdn.example.com/manifest.mpd", audioMime = "audio/mp4", videoMime = "video/mp4",
            subtitles = listOf(
                SubtitleTrack(
                    "", "de", segments = listOf(DashSegment("https://cdn.example.com/de.vtt".toHttpUrl(), null)), forced = true
                ),
            ),
        )
        db().saveDashTask(task)
        assertEquals(task, db().getDashTask(3))
    }

    @Test
    fun extractorSource_roundTripsForEveryType() {
        val source = ExtractorSource("yt-dlp", "https://video.example/watch?v=1", listOf("137", "140"), "mp4")
        db().saveHttpTask(httpTask(20).copy(extractor = source.copy(formatIds = listOf("18"), container = null)))
        assertEquals(source.copy(formatIds = listOf("18"), container = null), db().getHttpTask(20)!!.extractor)
        val dash = DashDownloadTaskInfo(
            id = 21, fileName = "d.mp4", tempDir = "/tmp/d", respectFileName = true, cookie = null, headers = null,
            origin = null, categoryId = null, targetFolder = "/downloads", maxPiece = 8, authInfo = null,
            videoSegments = listOf(DashSegment("https://cdn.example.com/v".toHttpUrl(), Pair(0L, 10L))),
            audioSegments = emptyList(), url = "https://cdn.example.com/v", audioMime = "", videoMime = "video/mp4",
            extractor = source,
        )
        db().saveDashTask(dash)
        assertEquals(dash, db().getDashTask(21))
        // A record without the field reads back without one.
        db().saveHttpTask(httpTask(22))
        assertNull(db().getHttpTask(22)!!.extractor)
    }

    @Test
    fun loadModifySave_keepsFieldsItDidNotTouch() {
        db().saveHttpTask(httpTask(4))
        // Same pattern as DownloadManager.updateDownloadInfo ("Refresh link").
        val loaded = db().getHttpTask(4)!!
        loaded.url = "https://example.com/refreshed.bin"
        db().saveHttpTask(loaded)

        val again = db().getHttpTask(4)!!
        assertEquals("https://example.com/refreshed.bin", again.url)
        assertEquals("session=s3cr3t; theme=dark", again.cookie)
        assertEquals(headers, again.headers)
        assertEquals("https://example.com/page", again.origin)
        assertEquals("CAT_VIDEOS", again.categoryId)
    }

    @Test
    fun getterForAnotherType_returnsNull() {
        db().saveHttpTask(httpTask(8))
        // DownloadManager.moveTo tries the HLS getter first to tell the types apart.
        assertNull(db().getHlsTask(8), "HTTP task read as HLS")
        assertNull(db().getDashTask(8), "HTTP task read as DASH")
        assertNull(db().getBatchTask(8), "HTTP task read as batch")
        assertNotNull(db().getHttpTask(8), "HTTP task")
    }

    @Test
    fun taskInfo_valuesOver64KbRoundTrip() {
        val task = httpTask(5, url = big("https://example.com/signed?sig=")).apply {
            cookie = big("session=")
            headers = mapOf("X-Big" to listOf(big("v")))
        }
        db().saveHttpTask(task)
        assertEquals(task, db().getHttpTask(5))
    }

    @Test
    fun httpState_valuesOver64KbRoundTrip() {
        val host = host()
        val ctx = HttpTaskContext(
            id = 6, chunks = ConcurrentHashMap<Long, Chunk>().apply {
                put(1L, Chunk(1L, 0, AtomicLong(10), AtomicLong(5), AtomicReference(ChunkStatus.Downloading),
                    AtomicReference(null), AtomicLong(0)))
            },
            init = AtomicBoolean(true), totalSize = 10, downloaded = AtomicLong(5),
            url = big("https://example.com/f?sig="), contentType = "application/octet-stream",
            headers = mapOf("X-Big" to listOf(big("v"))), cookie = big("session="),
            stopFlag = AtomicBoolean(false), completed = AtomicBoolean(false), tempFileName = "t.tmp",
            tempFileCreated = AtomicBoolean(true), diskError = AtomicBoolean(false),
            downloadHost = host, tempFolder = tmpDir.absolutePath,
        )
        saveState(ctx, work.absolutePath)

        val loaded = loadState(6, work.absolutePath, CountingHttpClient(), host, tmpDir.absolutePath, "t.tmp")
        assertTrue(loaded.isSuccess, "state with >64KB values did not load: ${loaded.exceptionOrNull()}")
        val c = loaded.getOrThrow()
        assertEquals(ctx.url, c.url)
        assertEquals(ctx.cookie, c.cookie)
        assertEquals(ctx.headers, c.headers)
        assertEquals(5L, c.chunks[1L]!!.downloaded.get())
    }

    @Test
    fun hlsState_segmentUrlOver64KbRoundTrips() {
        val host = host()
        val longUrl = big("https://cdn.example.com/seg0.ts?token=")
        val ctx = HlsTaskContext(
            id = 7,
            chunks = arrayListOf(
                StreamingChunk(
                    id = 1, sequence = 0, status = AtomicReference(ChunkStatus.Ready),
                    error = AtomicReference(null), url = longUrl, byteRange = null,
                    keyUrl = big("https://cdn.example.com/key?token="), iv = "0x01", tag = "video",
                    fileHandle = AtomicReference(null), encrypted = true,
                )
            ),
            cookie = big("cf="), httpClient = CountingHttpClient(), downloadHost = host,
            tempFileName = "h.tmp", tempFolder = tmpDir.absolutePath,
            url = big("https://cdn.example.com/index.m3u8?token="), audioUrl = null,
            independent = false, encrypted = true,
        )
        saveState(ctx, work.absolutePath)

        val loaded = loadHlsState(7, work.absolutePath, CountingHttpClient(), host)
        assertTrue(loaded.isSuccess, "HLS state with >64KB values did not load: ${loaded.exceptionOrNull()}")
        val c = loaded.getOrThrow()
        assertEquals(ctx.url, c.url)
        assertEquals(ctx.cookie, c.cookie)
        assertEquals(longUrl, c.chunks[0].url)
        assertEquals(ctx.chunks[0].keyUrl, c.chunks[0].keyUrl)
    }

    @Test
    fun hlsState_keepsTheMuxedContainer() {
        val host = host()
        fun ctx(container: String?) = HlsTaskContext(
            id = 8, chunks = arrayListOf(), httpClient = CountingHttpClient(), downloadHost = host,
            tempFileName = "h.tmp", tempFolder = tmpDir.absolutePath, url = "https://cdn.example.com/i.m3u8",
            audioUrl = null, independent = false, encrypted = false, muxedContainer = container,
        )
        for (container in listOf("mkv", null)) {
            saveState(ctx(container), work.absolutePath)
            val c = loadHlsState(8, work.absolutePath, CountingHttpClient(), host).getOrThrow()
            assertEquals(container, c.muxedContainer, "a commit retried after a restart names the file after it")
        }
    }

    @Test
    fun queuedHttpTask_sendsPersistedCookieAndHeaders() {
        val bytes = randomData(64 * 1024, seed = 60)
        val ep = server.register("/auth", Endpoint(bytes))
        db().saveHttpTask(
            httpTask(60, url = server.url("/auth")).copy(
                targetFolder = tmpDir.absolutePath,
                knownFileSize = null,
                maxPiece = 0,
            )
        )

        // DownloadManager.processNextQueue -> startHttpTask(id): the task comes only from the DB.
        val fromDb = db().getHttpTask(60)
        assertNotNull(fromDb)
        val host = host()
        HttpDownloaderTask(fromDb!!, host, CountingHttpClient(), work.absolutePath, TestConfig(maxSegments = 1)).start()
        awaitSuccess(host)
        assertDownloaded(host, bytes)

        val first = ep.requests.first().headers
        assertTrue(first["cookie"].orEmpty().any { "session=s3cr3t" in it }, "Cookie not sent: ${first["cookie"]}")
        assertEquals(listOf("abc", "def"), first["x-token"]?.flatMap { it.split(",").map(String::trim) })
    }

    @org.junit.jupiter.api.Test
    fun `torrent task round-trips and is not read as another type`() {
        val task = TorrentDownloadTaskInfo(
            id = 70, key = "b17fc5bc7c813b248811c4fce49c9b766fb8d097", name = "pack",
            folder = "/downloads/torrents", magnet = "magnet:?xt=urn:btih:b17fc5bc7c813b248811c4fce49c9b766fb8d097",
            categoryId = "CAT_OTHER", filePriorities = byteArrayOf(0, 4, 7, 1), sequential = true,
            origin = "https://example.com/page",
        )
        assertTrue(db().saveTorrentTask(task), "saved")
        assertEquals(task, db().getTorrentTask(70), "every field read back")
        assertNull(db().getHttpTask(70), "not an HTTP task")

        val minimal = TorrentDownloadTaskInfo(71, "a".repeat(40), "x", "/d", null, null)
        db().saveTorrentTask(minimal)
        assertEquals(minimal, db().getTorrentTask(71), "optional fields stay empty")
        db().saveHttpTask(httpTask(72))
        assertNull(db().getTorrentTask(72), "an HTTP task is not a torrent")
    }
}
