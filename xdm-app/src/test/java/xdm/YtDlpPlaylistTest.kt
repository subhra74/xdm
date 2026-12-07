package xdm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xdm.app.ytdlp.PlaylistPick
import xdm.app.ytdlp.PlaylistWant
import xdm.app.ytdlp.YtDlp
import xdm.app.ytdlp.YtDlpChoices
import xdm.app.ytdlp.YtPlaylistEntry

/** Video download playlists: reading `--flat-playlist` output and picking one format per video. */
class YtDlpPlaylistTest {
    private fun fmt(id: String, vcodec: String, acodec: String, ext: String, height: Int? = null, width: Int? = null,
                    tbr: Double = 100.0, fps: Int = 30, abr: Double? = null) =
        """{"format_id":"$id","protocol":"https","url":"https://cdn.example/v?id=$id","ext":"$ext",
        "vcodec":"$vcodec","acodec":"$acodec",${height?.let { "\"height\":$it," } ?: ""}${width?.let { "\"width\":$it," } ?: ""}
        "fps":$fps,"tbr":$tbr,${abr?.let { "\"abr\":$it," } ?: ""}"filesize":1000}"""

    private fun info(vararg formats: String) =
        YtDlp.parse("""{"title":"t","webpage_url":"https://p","formats":[${formats.joinToString(",")}]}""")

    private val m4a = fmt("140", "none", "mp4a.40.2", "m4a", tbr = 129.0, abr = 129.0)
    private val opus = fmt("251", "none", "opus", "webm", tbr = 140.0, abr = 140.0)
    private val opusLow = fmt("250", "none", "opus", "webm", tbr = 70.0, abr = 70.0)

    private fun video(maxHeight: Int?, container: String? = "mp4") = PlaylistWant(false, container, maxHeight, null)

    @Test
    fun readsFlatPlaylist() {
        val body = """{"_type":"playlist","id":"PL1","title":"Uploads","webpage_url":"https://p/list","entries":[
            {"_type":"url","id":"aaaa1","url":"https://p/watch?v=aaaa1","title":"One","duration":55},
            {"_type":"url","id":"bbbb2","url":"https://p/watch?v=bbbb2","title":"Two","availability":"subscriber_only"},
            {"_type":"url","id":"cccc3","url":"cccc3","title":"No link"},
            {"_type":"playlist","id":"tab","title":"Shorts","entries":[]},
            {"_type":"url","id":"dddd4","url":"https://p/watch?v=dddd4","title":"Live","live_status":"is_upcoming"}
        ]}"""
        val list = YtDlp.parsePlaylist(body)!!
        assertEquals("Uploads", list.title)
        assertEquals(listOf(1, 2, 3, 4, 5), list.entries.map { it.index })
        assertEquals(55.0, list.entries[0].duration)
        assertEquals(
            listOf(null, YtPlaylistEntry.Unavailable.RESTRICTED, YtPlaylistEntry.Unavailable.NO_LINK,
                YtPlaylistEntry.Unavailable.PLAYLIST, YtPlaylistEntry.Unavailable.LIVE),
            list.entries.map { it.unavailable },
        )
        assertEquals("aaaa1", list.entryNamedBy("https://p/watch?v=aaaa1&list=PL1")?.id, "a video link inside the list")
        assertNull(list.entryNamedBy("https://p/playlist?list=PL1"), "a plain list link names no entry")
        assertNull(YtDlp.parsePlaylist("""{"title":"t","formats":[]}"""), "a single video is not a playlist")
    }

    @Test
    fun picksHighestAtOrBelowInContainer() {
        val i = info(
            fmt("137", "avc1.640028", "none", "mp4", 1080), fmt("248", "vp9", "none", "webm", 1080),
            fmt("136", "avc1.4d401f", "none", "mp4", 720), fmt("313", "vp9", "none", "webm", 2160), m4a, opus,
        )
        assertEquals(listOf("137", "140"), YtDlpChoices.pick(i, video(1080))!!.choice.formatIds)
        assertNull(YtDlpChoices.pick(i, video(1080))!!.note)
        assertEquals(listOf("136", "140"), YtDlpChoices.pick(i, video(900))!!.choice.formatIds, "nearest lower")
        assertEquals(PlaylistPick.Note.LOWER, YtDlpChoices.pick(i, video(900))!!.note)
        assertEquals("313", YtDlpChoices.pick(i, video(null, null))!!.choice.formatIds[0], "Best, any container")
        val mkv = YtDlpChoices.pick(i, video(1080, "mkv"))!!
        assertEquals(listOf("248", "251"), mkv.choice.formatIds)
        assertEquals("mkv", mkv.choice.container)
    }

    @Test
    fun fallsBackToOtherContainerThenHigher() {
        val webmOnly = info(fmt("248", "vp9", "none", "webm", 1080), fmt("247", "vp9", "none", "webm", 720), opus)
        val p = YtDlpChoices.pick(webmOnly, video(1080))!!
        assertEquals(listOf("248", "251"), p.choice.formatIds)
        assertEquals(PlaylistPick.Note.OTHER_CONTAINER, p.note)

        val high = info(fmt("137", "avc1", "none", "mp4", 1080), fmt("136", "avc1", "none", "mp4", 720), m4a)
        val low = YtDlpChoices.pick(high, video(360))!!
        assertEquals(listOf("136", "140"), low.choice.formatIds, "all above: the lowest")
        assertEquals(PlaylistPick.Note.HIGHER, low.note)
    }

    @Test
    fun portraitUsesShortSideAndTiesPreferH264() {
        val i = info(
            fmt("vp", "vp9", "none", "mp4", height = 1920, width = 1080),
            fmt("av", "avc1", "none", "mp4", height = 1920, width = 1080),
            fmt("sd", "avc1", "none", "mp4", height = 1280, width = 720), m4a,
        )
        assertEquals("av", YtDlpChoices.pick(i, video(1080))!!.choice.formatIds[0], "1080x1920 is 1080p; H.264 first")
        assertEquals("sd", YtDlpChoices.pick(i, video(720))!!.choice.formatIds[0])
    }

    @Test
    fun audioPicksByBitrateAndContainer() {
        val i = info(fmt("137", "avc1", "none", "mp4", 1080), m4a, opus, opusLow)
        fun audio(container: String?, kbps: Int?) = YtDlpChoices.pick(i, PlaylistWant(true, container, null, kbps))!!
        assertEquals(listOf("251"), audio(null, null).choice.formatIds, "best of any")
        assertEquals(listOf("140"), audio("m4a", null).choice.formatIds)
        assertEquals(listOf("250"), audio("opus", 128).choice.formatIds, "Opus at or below 128 kbps")
        assertTrue(audio(null, 64).note == PlaylistPick.Note.HIGHER, "all above 64 kbps: the lowest")
        assertNull(YtDlpChoices.pick(info(fmt("18", "avc1", "mp4a", "mp4", 360)), PlaylistWant(true, null, null, null)),
            "no audio-only format")
    }

    @Test
    fun videoWantOnAudioOnlyPageGivesAudio() {
        val p = YtDlpChoices.pick(info(m4a), video(1080))!!
        assertEquals(listOf("140"), p.choice.formatIds)
    }
}
