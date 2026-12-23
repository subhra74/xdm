// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xdm.core.downloaders.web.http.ChunkStatus
import xdm.core.downloaders.web.streaming.downloader.SUBS_TAG
import xdm.core.downloaders.web.streaming.downloader.StreamingChunk
import xdm.core.downloaders.web.streaming.downloader.StreamingPreview
import xdm.core.downloaders.web.streaming.downloader.interleaveByTime
import xdm.core.downloaders.web.streaming.downloader.ivBytes
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** The playlists [StreamingPreview] makes of a running download's segments, and the order segments are fetched in. */
class TestStreamingPreview {
    @TempDir
    lateinit var dir: File

    private var nextId = 1L

    private fun chunk(
        tag: String = "VIDEO", duration: Double = 4.0, done: Boolean = false, init: Boolean = false, key: String? = null,
        iv: String? = null, section: Int = 0, url: String = "https://cdn.example.com/s.ts",
    ) = StreamingChunk(
        id = nextId++, sequence = 0, status = AtomicReference(if (done) ChunkStatus.Finished else ChunkStatus.Ready),
        error = AtomicReference(null), url = url, byteRange = null, keyUrl = key, iv = iv, tag = tag,
        fileHandle = AtomicReference(null), encrypted = key != null, duration = duration, discontinuity = section, init = init,
    )

    private fun fileOf(c: StreamingChunk) = File(dir, "${c.id}")

    private fun preview(chunks: List<StreamingChunk>, keys: Map<String, ByteArray> = emptyMap()) =
        StreamingPreview(chunks, ::fileOf, { keys }, { false })

    /** Enough of a TS file for its sync bytes to be found. */
    private fun ts() = ByteArray(188 * 20).also { for (i in it.indices step 188) it[i] = 0x47 }

    private fun mp4() = byteArrayOf(0, 0, 0, 16) + "ftypiso5".toByteArray() + ByteArray(4)
    private fun webm() = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + ByteArray(64)

    private fun StreamingChunk.finish(content: ByteArray) = apply {
        fileOf(this).writeBytes(content)
        status.set(ChunkStatus.Finished)
    }

    @Test
    fun playlist_listsTheFinishedSegmentsUpToTheFirstMissingOne() {
        val chunks = List(4) { chunk(duration = 3.5 + it) }
        val p = preview(chunks)
        assertTrue(p.supported)
        assertNull(p.playlist("index.m3u8"), "nothing to play yet")

        chunks[0].finish(ts()); chunks[1].finish(ts()); chunks[3].finish(ts())
        assertEquals(
            "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:7\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:EVENT\n" +
                "#EXTINF:3.500,\nseg/1.ts\n#EXTINF:4.500,\nseg/2.ts\n",
            p.playlist("video.m3u8"), "no end tag, so the player asks again",
        )
        assertEquals(fileOf(chunks[1]).path, p.segment("2.ts")!!.path)
        assertNull(p.segment("3.ts"), "not finished")
        assertNull(p.segment("../1.ts"), "names are looked up, never used as a path")
        assertNull(p.playlist("other.m3u8"))
    }

    @Test
    fun separateAudio_getsAMasterOnceBothHaveMedia() {
        val v = chunk(); val a = chunk(tag = "AUDIO")
        val p = preview(listOf(v, a))
        v.finish(ts())
        assertNull(p.playlist("index.m3u8"), "a player gives up on an empty audio playlist")
        a.finish(ts())
        val master = p.playlist("index.m3u8")!!
        val (videoName, audioName) = namesIn(master)
        assertTrue("#EXT-X-MEDIA:TYPE=AUDIO" in master, master)
        assertTrue("seg/1.ts" in p.playlist(videoName!!)!!)
        assertTrue("seg/2.ts" in p.playlist(audioName!!)!!)
    }

    /** The video and audio playlist an entry playlist refers to. */
    private fun namesIn(master: String): Pair<String?, String?> =
        Regex("video-\\w+\\.m3u8").find(master)?.value to Regex("audio-\\w+\\.m3u8").find(master)?.value

    private fun String.segments() = lines().count { it.startsWith("seg/") }

    @Test
    fun aPlayerOpeningLate_startsAtTheBeginning_andGetsTheRestOnReload() {
        val v = List(20) { chunk().finish(ts()) } + chunk()
        val a = List(40) { chunk(tag = "AUDIO", duration = 2.0).finish(ts()) } + chunk(tag = "AUDIO", duration = 2.0)
        val p = preview(v + a)
        repeat(2) {
            val (video, audio) = namesIn(p.playlist("index.m3u8")!!)
            assertEquals(3, p.playlist(video!!)!!.segments(), "12 seconds: players start 3 segments or more before the end")
            assertEquals(6, p.playlist(audio!!)!!.segments(), "the same 12 seconds")
            assertEquals(20, p.playlist(video)!!.segments())
            assertEquals(40, p.playlist(audio)!!.segments())
        }
        assertEquals(20, p.playlist("video-0badf00d.m3u8")!!.segments(), "a player from before a pause gets it all at once")
    }

    @Test
    fun aTrackThatIsAhead_isListedOnlyAsFarAsTheOther() {
        val v = List(12) { chunk(duration = 4.0) }
        val a = List(12) { chunk(tag = "AUDIO", duration = 3.99) }
        val p = preview(v + a)
        v.take(10).forEach { it.finish(ts()) }; a.take(4).forEach { it.finish(ts()) }
        assertEquals(4, p.playlist("video.m3u8")!!.segments(), "else a live player starts them 24 seconds apart")
        assertEquals(4, p.playlist("audio.m3u8")!!.segments())
        a.forEach { it.finish(ts()) }
        assertEquals(10, p.playlist("video.m3u8")!!.segments(), "complete audio holds nothing back")
        v.forEach { it.finish(ts()) }
        assertEquals(12, p.playlist("video.m3u8")!!.segments())
    }

    @Test
    fun longSegments_startWithOne_alsoWithoutSeparateAudio() {
        val v = List(5) { chunk(duration = 15.0).finish(ts()) } + chunk(duration = 15.0)
        val p = preview(v)
        val (video, audio) = namesIn(p.playlist("index.m3u8")!!)
        assertNull(audio)
        assertEquals(1, p.playlist(video!!)!!.segments())
        assertEquals(5, p.playlist(video)!!.segments())
    }

    @Test
    fun encryptedSegments_carryTheirLocalKeyAndIv() {
        val chunks = listOf(
            chunk(key = "https://k/1", iv = "0x1"), chunk(key = "https://k/1", iv = "0x1"),
            chunk(key = "https://k/2", iv = "0xff"), chunk(),
        )
        val key = ByteArray(16) { it.toByte() }
        val p = preview(chunks, mapOf("https://k/2" to key))
        chunks.forEach { it.finish(ts()) }
        val text = p.playlist("video.m3u8")!!
        assertEquals(
            listOf(
                "#EXT-X-KEY:METHOD=AES-128,URI=\"key/0\",IV=0x" + "0".repeat(31) + "1",
                "#EXT-X-KEY:METHOD=AES-128,URI=\"key/1\",IV=0x" + "0".repeat(30) + "ff",
                "#EXT-X-KEY:METHOD=NONE",
            ),
            text.lines().filter { it.startsWith("#EXT-X-KEY") },
        )
        assertFalse("https://" in text, "no address of the site in it")
        assertArrayEquals(key, p.key(1))
        assertNull(p.key(0), "unknown key"); assertNull(p.key(9)); assertNull(p.key(-1))
    }

    @Test
    fun fmp4_getsAMapAndDiscontinuities() {
        val chunks = listOf(
            chunk(init = true, duration = 0.0), chunk(), chunk(init = true, duration = 0.0, section = 1), chunk(section = 1),
        )
        chunks[0].finish(mp4())
        val p = preview(chunks)
        assertNull(p.playlist("index.m3u8"), "an init segment alone is nothing to play")
        chunks.drop(1).forEach { it.finish(mp4()) }
        assertEquals(
            listOf(
                "#EXT-X-MAP:URI=\"seg/1.mp4\"", "#EXTINF:4.000,", "seg/2.m4s", "#EXT-X-DISCONTINUITY",
                "#EXT-X-MAP:URI=\"seg/3.mp4\"", "#EXTINF:4.000,", "seg/4.m4s",
            ),
            p.playlist("video.m3u8")!!.trim().lines().drop(5),
        )
    }

    @Test
    fun unsupported_withoutDurationsOrWithWebm() {
        assertFalse(preview(listOf(chunk(duration = 0.0))).supported, "a segment without a length can't be listed")
        assertFalse(preview(emptyList()).supported)
        val webm = chunk()
        val p = preview(listOf(webm))
        assertTrue(p.supported, "nothing says otherwise yet")
        webm.finish(webm())
        assertFalse(p.supported)
        assertNull(p.segment("${webm.id}.bin"))
    }

    @Test
    fun interleave_fetchesVideoAndAudioOfTheSameTimeTogether() {
        val v = List(3) { chunk(duration = 6.0) }
        val a = List(6) { chunk(tag = "AUDIO", duration = 3.0) }
        val s = chunk(tag = SUBS_TAG, duration = 0.0)
        val order = interleaveByTime(listOf(s) + v + a)
        assertEquals(listOf(v[0], a[0], a[1], v[1], a[2], a[3], v[2], a[4], a[5], s).map { it.id }, order.map { it.id })
    }

    @Test
    fun interleave_withoutDurations_goesByShare_andOneTrackIsLeftAlone() {
        val v = List(2) { chunk(duration = 0.0) }
        val a = List(4) { chunk(tag = "AUDIO", duration = 0.0) }
        assertEquals(listOf(v[0], a[0], a[1], v[1], a[2], a[3]).map { it.id }, interleaveByTime(v + a).map { it.id })
        assertEquals(v, interleaveByTime(v))
    }

    @Test
    fun iv_isPaddedAndCutTo16Bytes() {
        assertArrayEquals(ByteArray(15) + byteArrayOf(0x0a), ivBytes("0xA"))
        // Top bit set: BigInteger puts a sign byte in front.
        assertArrayEquals(ByteArray(16) { 0xFF.toByte() }, ivBytes("f".repeat(32)))
    }
}
