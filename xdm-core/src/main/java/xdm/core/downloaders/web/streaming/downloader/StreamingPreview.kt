// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core.downloaders.web.streaming.downloader

import xdm.core.downloaders.SegmentPreview
import xdm.core.downloaders.web.http.ChunkStatus
import xdm.core.media.muxer.impl.SegmentProbe
import xdm.core.media.muxer.impl.SegmentProbe.Container
import xdm.core.util.Logger
import xdm.core.util.getFileExtFromUrl
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

/**
 * HLS playlists over a running download's segments: each rendition lists its finished segments from the start up to
 * the first one that isn't finished, as an `EVENT` playlist without an end, so a player reloads it for more.
 * Encrypted segments are listed as they are stored, with their key and IV: the player decrypts.
 *
 * Players take a playlist without an end for a live broadcast and start a few segments before its end, each rendition
 * by itself. So both renditions are listed up to the same time, or a player finds no picture to go with the sound;
 * and each time a player opens the entry playlist, the first copy of the media playlists it leads to holds only the
 * beginning ([FIRST_SECONDS]), so that playback starts there. The next reload lists the rest.
 *
 * [file] gives a segment's file, [keys] the AES-128 keys by URL.
 */
internal class StreamingPreview(
    private val chunks: List<StreamingChunk>,
    private val file: (StreamingChunk) -> File,
    private val keys: () -> Map<String, ByteArray>,
    private val isEnded: () -> Boolean,
) : SegmentPreview {

    /** Null [offset]: something no HLS playlist can carry. */
    private class Media(val extension: String, val offset: Long?)

    private val video = chunks.filter { it.tag == "VIDEO" }
    private val audio = chunks.filter { it.tag == "AUDIO" }
    private val byName = chunks.associateBy { idOf(it) }
    private val keyUrls = chunks.filter { it.encrypted }.mapNotNull { it.keyUrl }.distinct()

    /** Media playlists named in an entry playlist and not asked for yet; the oldest are forgotten. */
    private val unopened = object : LinkedHashMap<String, Unit>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Unit>) = size > MAX_UNOPENED
    }

    /** What each finished segment holds, looked at once. */
    private val probed = ConcurrentHashMap<Long, Media>()

    override val ended: Boolean get() = isEnded()

    /**
     * Whether the segments can be listed: every one needs a duration, which plain byte ranges of one file and some
     * manifests don't give, and those finished so far must be TS, fMP4 or packed audio.
     */
    val supported: Boolean
        get() {
            val media = video + audio
            if (media.none { !it.init } || media.any { !it.init && it.duration <= 0 }) return false
            return listOf(video, audio).all { track ->
                track.firstOrNull { !it.init && it.isFinished }?.let { mediaOf(it).offset != null } ?: true
            }
        }

    override fun playlist(name: String): String? {
        if (name == SegmentPreview.ENTRY) return master()
        val track = when {
            !name.endsWith(".m3u8") -> null
            name.startsWith("video") -> video
            name.startsWith("audio") -> audio
            else -> null
        } ?: return null
        val end = commonEnd()
        val first = synchronized(unopened) { name in unopened }
        val text = media(track, if (first) minOf(end, firstEnd()) else end) ?: return null
        if (first) synchronized(unopened) { unopened.remove(name) }
        return text
    }

    /** The time up to which every rendition can be played; one that is complete does not hold the others back. */
    private fun commonEnd(): Double = listOf(video, audio).filter { track -> track.any { !it.isFinished } }
        .minOfOrNull { track -> track.takeWhile { it.isFinished }.sumOf { it.duration } } ?: Double.MAX_VALUE

    /** The end of the last whole segment within [FIRST_SECONDS], at least one segment. */
    private fun firstEnd(): Double {
        var end = 0.0
        for (chunk in video.ifEmpty { audio }) {
            if (end > 0 && end + chunk.duration > FIRST_SECONDS) break
            end += chunk.duration
        }
        return end
    }

    override fun segment(name: String): SegmentPreview.SegmentFile? {
        val chunk = byName[name.substringBefore('.')]?.takeIf { it.isFinished } ?: return null
        val offset = mediaOf(chunk).offset ?: return null
        return SegmentPreview.SegmentFile(file(chunk).path, offset)
    }

    override fun key(index: Int): ByteArray? = keyUrls.getOrNull(index)?.let { keys()[it] }

    /** Both renditions must have something to play: a player gives up on an empty one. */
    private fun master(): String? {
        val tracks = listOf(video, audio).filter { it.isNotEmpty() }
        val end = commonEnd()
        if (tracks.isEmpty() || tracks.any { ready(it, end) == null }) return null
        // Its own names for each opening, so the first reading of each can be told.
        val opening = UUID.randomUUID().toString().substringBefore('-')
        val videoName = "video-$opening.m3u8"
        val audioName = "audio-$opening.m3u8"
        synchronized(unopened) {
            unopened[videoName] = Unit
            unopened[audioName] = Unit
        }
        val done = (video + audio).filter { it.isFinished }
        val seconds = tracks[0].filter { it.isFinished }.sumOf { it.duration }.coerceAtLeast(1.0)
        val bandwidth = (done.sumOf { file(it).length() } * 8 / seconds).toLong().coerceAtLeast(1)
        val head = "#EXTM3U\n#EXT-X-VERSION:7\n"
        if (tracks.size == 1) {
            return "$head#EXT-X-STREAM-INF:BANDWIDTH=$bandwidth\n${if (video.isEmpty()) audioName else videoName}\n"
        }
        return head +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"audio\",DEFAULT=YES,AUTOSELECT=YES,URI=\"$audioName\"\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=$bandwidth,AUDIO=\"audio\"\n$videoName\n"
    }

    /**
     * The finished segments of [track] from its start up to about [end] seconds, or null while no media is among them.
     * Segments of two renditions seldom end together: one reaching past [end] is listed if most of it is before.
     */
    private fun ready(track: List<StreamingChunk>, end: Double): List<StreamingChunk>? {
        var time = 0.0
        return track.takeWhile { chunk ->
            val middle = time + chunk.duration / 2
            time += chunk.duration
            chunk.isFinished && middle <= end
        }.takeIf { list -> list.any { !it.init } }
    }

    private fun media(track: List<StreamingChunk>, end: Double): String? {
        val ready = ready(track, end) ?: return null
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n")
        // Of the whole track: a player may not see it change between reloads.
        sb.append("#EXT-X-TARGETDURATION:").append(ceil(track.maxOf { it.duration }).toLong().coerceAtLeast(1)).append('\n')
        sb.append("#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:EVENT\n")
        var section = ready.first().discontinuity
        var key: Pair<String?, String?>? = null
        for (chunk in ready) {
            if (chunk.discontinuity != section) {
                sb.append("#EXT-X-DISCONTINUITY\n")
                section = chunk.discontinuity
            }
            val chunkKey = if (chunk.encrypted) chunk.keyUrl to chunk.iv else null
            if (chunkKey != key) {
                sb.append(keyTag(chunk)).append('\n')
                key = chunkKey
            }
            val uri = "seg/${idOf(chunk)}.${mediaOf(chunk).extension}"
            if (chunk.init) sb.append("#EXT-X-MAP:URI=\"").append(uri).append("\"\n")
            else sb.append(String.format(Locale.ROOT, "#EXTINF:%.3f,\n", chunk.duration)).append(uri).append('\n')
        }
        return sb.toString()
    }

    private fun keyTag(chunk: StreamingChunk): String {
        if (!chunk.encrypted) return "#EXT-X-KEY:METHOD=NONE"
        val iv = chunk.iv?.let { iv -> ",IV=0x" + ivBytes(iv).joinToString("") { "%02x".format(Locale.ROOT, it) } }.orEmpty()
        return "#EXT-X-KEY:METHOD=AES-128,URI=\"key/${keyUrls.indexOf(chunk.keyUrl)}\"$iv"
    }

    /**
     * A segment's extension, which some players check against its content, and where its media starts: some sites put
     * a picture in front of it. An encrypted segment can't be looked into, so its URL and the playlist decide.
     */
    private fun mediaOf(chunk: StreamingChunk): Media {
        probed[chunk.id]?.let { return it }
        val media = if (chunk.encrypted) Media(encryptedExtension(chunk), 0) else try {
            val located = SegmentProbe.locate(file(chunk).path)
            when (located?.container) {
                Container.TS -> Media("ts", located.offset)
                Container.MP4 -> Media(if (chunk.init) "mp4" else "m4s", located.offset)
                Container.PACKED_AUDIO -> Media(urlExtension(chunk)?.takeIf { it in PACKED_EXTENSIONS } ?: "aac", located.offset)
                else -> Media("bin", null)
            }
        } catch (e: IOException) {
            Logger.info("XDM", "Preview: can't read segment ${chunk.id}: ${e.message}")
            return Media("bin", null)
        }
        probed[chunk.id] = media
        return media
    }

    private fun encryptedExtension(chunk: StreamingChunk): String = when {
        chunk.init -> "mp4"
        chunks.any { it.init && it.tag == chunk.tag } -> "m4s"
        else -> urlExtension(chunk)?.takeIf { it in PACKED_EXTENSIONS } ?: "ts"
    }

    private fun urlExtension(chunk: StreamingChunk): String? =
        getFileExtFromUrl(chunk.url)?.trimStart('.')?.lowercase(Locale.ROOT)

    private fun idOf(chunk: StreamingChunk) = chunk.id.toULong().toString(16)

    private val StreamingChunk.isFinished: Boolean get() = status.get() == ChunkStatus.Finished

    private companion object {
        /** Less than how far from the end of a live playlist players start (VLC: about 20 s, others 3 segments). */
        const val FIRST_SECONDS = 12.0
        const val MAX_UNOPENED = 64

        val PACKED_EXTENSIONS = setOf("aac", "ac3", "ec3", "mp3")
    }
}

/**
 * The order segments are fetched in: by their place in the playback, so video and audio grow together and what is
 * downloaded so far can be watched. Placed by the durations before them; a track without them by the share of
 * its segments before each. Subtitles come last. Segments of a track keep their order.
 */
internal fun interleaveByTime(chunks: List<StreamingChunk>): List<StreamingChunk> {
    val (subtitles, media) = chunks.partition { it.tag == SUBS_TAG }
    val tracks = media.groupBy { it.tag }.values
    if (tracks.size < 2) return media + subtitles
    val timed = tracks.all { track -> track.all { it.init || it.duration > 0 } }
    val place = HashMap<Long, Double>()
    for (track in tracks) {
        var time = 0.0
        track.forEachIndexed { i, chunk ->
            place[chunk.id] = if (timed) time else i.toDouble() / track.size
            time += chunk.duration
        }
    }
    return media.sortedBy { place.getValue(it.id) } + subtitles
}

/** The 16 bytes of an HLS IV written as hex, with or without `0x`. */
internal fun ivBytes(iv: String): ByteArray {
    val hex = if (iv.startsWith("0x", ignoreCase = true)) iv.substring(2) else iv
    val bytes = BigInteger(hex, 16).toByteArray()
    val out = ByteArray(16)
    val from = maxOf(bytes.size - 16, 0)
    System.arraycopy(bytes, from, out, 16 - (bytes.size - from), bytes.size - from)
    return out
}
