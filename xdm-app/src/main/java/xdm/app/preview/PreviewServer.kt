package xdm.app.preview

import xdm.app.AppContext
import xdm.core.downloaders.FilePreview
import xdm.core.downloaders.PreviewSource
import xdm.core.downloaders.PreviewStatus
import xdm.core.downloaders.SegmentPreview
import xdm.core.util.Logger
import xdm.integration.RequestContext
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.Semaphore

/**
 * Serves running downloads to the user's player at `/play/<token>/...` ([Previews]). A player asking for bytes that
 * aren't downloaded yet gets the length it asked for and waits for them: it never sees an early end of file.
 */
object PreviewServer {
    const val PATH = "/play/"

    /** Replies at once, for all previews: the integration server's connections are shared with the extension. */
    private const val MAX_REPLIES = 8

    private const val POLL_MS = 300
    private const val STALL_MS = 60_000L
    private const val FIRST_SEGMENT_WAIT_MS = 30_000L
    private const val PLAYLIST_TYPE = "application/vnd.apple.mpegurl"

    private val permits = Semaphore(MAX_REPLIES)

    fun handle(context: RequestContext, sourceOf: (Long) -> PreviewStatus = { AppContext.downloader.preview(it) }) {
        context.keepAlive = false
        val path = context.requestPath.substringBefore('?').removePrefix(PATH)
        val entry = Previews.find(path.substringBefore('/')) ?: return context.refuse(404, "Not Found")
        if (!permits.tryAcquire()) return context.refuse(503, "Service Unavailable")
        try {
            val reply = entry.open() ?: return context.refuse(404, "Not Found")
            reply.use {
                it.hold(Closeable { context.closeConnection() })
                // Asked after the reply is registered: a download being finished is refused here or closed by Previews.
                val source = (sourceOf(entry.id) as? PreviewStatus.Ready)?.source ?: return context.refuse(404, "Not Found")
                when (source) {
                    is FilePreview -> sendFile(context, it, source)
                    is SegmentPreview -> sendSegments(context, it, source, path.substringAfter('/', ""))
                }
            }
        } catch (e: IOException) {
            // The player went away, or the preview was closed.
            Logger.info("PREVIEW", "Reply for ${entry.id} ended: ${e.message}")
        } finally {
            permits.release()
        }
    }

    private fun sendFile(context: RequestContext, reply: Previews.Entry.Reply, source: FilePreview) =
        send(context, reply, source, File(source.path), 0, source.size, contentType(source.path, context.requestPath), source::readyBytes)

    private fun sendSegments(context: RequestContext, reply: Previews.Entry.Reply, source: SegmentPreview, name: String) {
        when {
            name.startsWith("seg/") -> {
                val segment = source.segment(name.removePrefix("seg/")) ?: return context.refuse(404, "Not Found")
                val file = File(segment.path)
                val length = file.length()
                send(context, reply, source, file, segment.offset, length - segment.offset, contentType(name, name)) { length }
            }
            name.startsWith("key/") -> {
                val key = name.removePrefix("key/").toIntOrNull()?.let { source.key(it) } ?: return context.refuse(404, "Not Found")
                context.sendWhole(key, "application/octet-stream")
            }
            else -> {
                val playlist = awaitPlaylist(context, source, name) ?: return context.refuse(404, "Not Found")
                context.sendWhole(playlist.toByteArray(Charsets.UTF_8), PLAYLIST_TYPE)
            }
        }
    }

    /** A playlist without a segment makes players give up, so the first one is waited for. */
    private fun awaitPlaylist(context: RequestContext, source: SegmentPreview, name: String): String? {
        if (!name.endsWith(".m3u8")) return null
        val deadline = System.nanoTime() + FIRST_SEGMENT_WAIT_MS * 1_000_000
        while (true) {
            source.playlist(name)?.let { return it }
            if (source.ended || System.nanoTime() > deadline || !context.clientWaits(POLL_MS)) return null
        }
    }

    /**
     * Sends the range asked for of the [size] bytes at [start] in [file]. [ready] is how far into the file it can be read;
     * past it the reply waits, until the download ends, nothing arrives for [STALL_MS], or the player hangs up.
     */
    private fun send(
        context: RequestContext, reply: Previews.Entry.Reply, source: PreviewSource, file: File, start: Long, size: Long,
        contentType: String, ready: () -> Long,
    ) {
        val range = ByteRange.parse(context.getRequestHeader("Range"), size)
        if (range == ByteRange.Unsatisfiable) {
            context.addResponseHeader("Content-Range", "bytes */$size")
            return context.refuse(416, "Range Not Satisfiable")
        }
        val part = range as? ByteRange.Part
        if (part != null) {
            context.statusCode = 206
            context.statusMessage = "Partial Content"
            context.addResponseHeader("Content-Range", "bytes ${part.first}-${part.last}/$size")
        }
        context.addResponseHeader("Content-Type", contentType)
        context.addResponseHeader("Accept-Ranges", "bytes")
        context.addResponseHeader("Cache-Control", "no-store")
        var position = start + (part?.first ?: 0)
        val end = start + (part?.last ?: (size - 1)) + 1
        val out = context.sendHead(end - position)
        if (context.requestMethod == "HEAD") return

        var channel: FileChannel? = null
        val buffer = ByteBuffer.allocate(64 * 1024)
        var lastReady = -1L
        var lastProgress = System.nanoTime()
        while (position < end) {
            val until = minOf(ready(), end)
            if (position < until) {
                // Opened here, not up front: the part file is only created with the first bytes.
                val from = channel ?: reply.hold(FileChannel.open(file.toPath(), StandardOpenOption.READ)).also { channel = it }
                position = copy(from, position, until, buffer, out)
                lastProgress = System.nanoTime()
                continue
            }
            if (source.ended) return
            if (until != lastReady) {
                lastReady = until
                lastProgress = System.nanoTime()
            }
            if (System.nanoTime() - lastProgress > STALL_MS * 1_000_000) return
            if (!context.clientWaits(POLL_MS)) return
        }
    }

    private fun copy(from: FileChannel, start: Long, end: Long, buffer: ByteBuffer, out: OutputStream): Long {
        var position = start
        while (position < end) {
            buffer.clear().limit(minOf(buffer.capacity().toLong(), end - position).toInt())
            val n = from.read(buffer, position)
            if (n <= 0) throw IOException("The file is shorter than expected")
            out.write(buffer.array(), 0, n)
            position += n
        }
        return position
    }

    private fun RequestContext.sendWhole(bytes: ByteArray, contentType: String) {
        addResponseHeader("Content-Type", contentType)
        addResponseHeader("Cache-Control", "no-store")
        val out = sendHead(bytes.size.toLong())
        if (requestMethod != "HEAD") out.write(bytes)
        out.flush()
    }

    private fun RequestContext.refuse(code: Int, message: String) {
        statusCode = code
        statusMessage = message
        sendResponse()
    }

    /** By the extension of [path], or of [link] when that has none (a part file). */
    private fun contentType(path: String, link: String): String {
        val extension = listOf(link.substringBefore('?'), path).map { it.substringAfterLast('/').substringAfterLast('.', "") }
            .firstOrNull { it.isNotEmpty() }?.lowercase()
        return when (extension) {
            "mp4", "m4v", "m4s" -> "video/mp4"
            "m4a" -> "audio/mp4"
            "ts", "m2ts", "mts" -> "video/mp2t"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "flv" -> "video/x-flv"
            "wmv" -> "video/x-ms-wmv"
            "mpg", "mpeg" -> "video/mpeg"
            "mp3" -> "audio/mpeg"
            "aac" -> "audio/aac"
            "ogg", "oga", "opus" -> "audio/ogg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            else -> "application/octet-stream"
        }
    }
}

/** A `Range` header, as far as players need it: one range with a start. */
sealed interface ByteRange {
    /** The whole file: no header, or a form that isn't supported, which HTTP allows to be ignored. */
    data object Whole : ByteRange

    /** Starts at or after the end of the file. */
    data object Unsatisfiable : ByteRange

    /** Both ends included. */
    data class Part(val first: Long, val last: Long) : ByteRange

    companion object {
        private val FORM = Regex("bytes=(\\d+)-(\\d*)", RegexOption.IGNORE_CASE)

        fun parse(header: String?, size: Long): ByteRange {
            val match = header?.let { FORM.matchEntire(it.trim()) } ?: return Whole
            val first = match.groupValues[1].toLongOrNull() ?: return Whole
            val last = match.groupValues[2].let { if (it.isEmpty()) size - 1 else it.toLongOrNull() ?: return Whole }
            return when {
                first >= size -> Unsatisfiable
                last < first -> Whole
                else -> Part(first, minOf(last, size - 1))
            }
        }
    }
}
