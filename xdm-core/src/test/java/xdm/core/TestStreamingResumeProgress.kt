// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import xdm.core.downloaders.DownloadError
import xdm.core.downloaders.web.http.ChunkStatus
import xdm.core.downloaders.web.streaming.downloader.StreamingChunk
import xdm.core.downloaders.web.streaming.downloader.StreamingChunkRetriever
import xdm.core.network.http.impl.HttpClientImpl
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * A segment that resumes must end up with its *total* length, not the remaining bytes the 206
 * reports. Getting that wrong made the per-segment progress read as more than 100% after a resume.
 */
class TestStreamingResumeProgress {
    private lateinit var root: File
    private lateinit var server: FileServer
    private lateinit var client: HttpClientImpl

    private val total = 64 * 1024
    private val alreadyOnDisk = 20 * 1024

    @BeforeEach
    fun setup() {
        root = java.nio.file.Files.createTempDirectory("xdm-resume-progress").toFile()
        server = FileServer(root)
        client = HttpClientImpl(4)
    }

    @AfterEach
    fun tearDown() {
        client.close()
        server.stop()
        root.deleteRecursively()
    }

    private fun chunk(url: String, downloaded: Long) = StreamingChunk(
        id = 1,
        sequence = 0,
        downloaded = AtomicLong(downloaded),
        length = AtomicLong(0),
        status = AtomicReference(ChunkStatus.Ready),
        error = AtomicReference<DownloadError?>(null),
        url = url,
        byteRange = null,
        keyUrl = null,
        tag = "v",
        fileHandle = AtomicReference<RandomAccessFile?>(null),
        encrypted = false,
    )

    private fun run(piece: StreamingChunk, tempFile: File) {
        StreamingChunkRetriever(
            piece = piece,
            httpClient = client,
            stopFlag = AtomicBoolean(false),
            headers = null,
            cookie = null,
            tempDir = root.absolutePath,
            progressCallback = { _, _ -> },
            fileNameCallback = { tempFile.absolutePath },
            maxRetries = 1,
            completionCallback = { },
        ).run()
    }

    @Test
    fun `resumed segment reports the total length`() {
        val body = ByteArray(total) { (it % 251).toByte() }
        File(root, "seg.ts").writeBytes(body)

        // Half-downloaded segment, as a pause would leave it.
        val tempFile = File(root, "seg.part")
        tempFile.writeBytes(body.copyOf(alreadyOnDisk))

        val piece = chunk(server.url("seg.ts"), alreadyOnDisk.toLong())
        run(piece, tempFile)

        assertEquals(ChunkStatus.Finished, piece.status.get(), "segment must finish")
        assertEquals(total.toLong(), piece.length.get(), "length must be the whole segment")
        assertEquals(total.toLong(), piece.downloaded.get(), "downloaded must be the whole segment")
        assertEquals(body.toList(), tempFile.readBytes().toList(), "the resumed file must match the source")
    }

    @Test
    fun `fresh segment reports the total length`() {
        val body = ByteArray(total) { (it % 251).toByte() }
        File(root, "seg.ts").writeBytes(body)
        val tempFile = File(root, "fresh.part")

        val piece = chunk(server.url("seg.ts"), 0)
        run(piece, tempFile)

        assertEquals(ChunkStatus.Finished, piece.status.get())
        assertEquals(total.toLong(), piece.length.get())
    }

    /** Serves [body] at /seg, answering 416 to any request with a Range header; records each request's Range. */
    private fun rangeDenyingServer(body: ByteArray, ranges: MutableList<String?>): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/seg") { ex ->
                val range = ex.requestHeaders.getFirst("Range")
                synchronized(ranges) { ranges.add(range) }
                if (range != null) {
                    ex.responseHeaders.add("X-Vod-Deny", "range")
                    ex.sendResponseHeaders(416, -1)
                } else {
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                ex.close()
            }
            start()
        }

    @Test
    fun `fresh segment is asked for without a Range header`() {
        val body = ByteArray(total) { (it % 251).toByte() }
        val ranges = mutableListOf<String?>()
        val srv = rangeDenyingServer(body, ranges)
        try {
            val tempFile = File(root, "deny-fresh.part")
            val piece = chunk("http://127.0.0.1:${srv.address.port}/seg", 0)
            run(piece, tempFile)

            assertEquals(listOf<String?>(null), ranges, "a fresh whole segment must send no Range")
            assertEquals(ChunkStatus.Finished, piece.status.get(), "segment must finish")
            assertEquals(body.toList(), tempFile.readBytes().toList(), "the file must match the source")
        } finally {
            srv.stop(0)
        }
    }

    @Test
    fun `resumed segment starts over without Range when the server refuses ranges`() {
        val body = ByteArray(total) { (it % 251).toByte() }
        val ranges = mutableListOf<String?>()
        val srv = rangeDenyingServer(body, ranges)
        try {
            val tempFile = File(root, "deny-resume.part")
            tempFile.writeBytes(body.copyOf(alreadyOnDisk))
            val piece = chunk("http://127.0.0.1:${srv.address.port}/seg", alreadyOnDisk.toLong())
            run(piece, tempFile)

            assertEquals(listOf("bytes=$alreadyOnDisk-", null), ranges, "resume, then the whole segment without Range")
            assertEquals(ChunkStatus.Finished, piece.status.get(), "segment must finish")
            assertEquals(total.toLong(), piece.downloaded.get(), "downloaded must be the whole segment")
            assertEquals(body.toList(), tempFile.readBytes().toList(), "the file must match the source")
        } finally {
            srv.stop(0)
        }
    }
}
