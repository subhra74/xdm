package xdm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xdm.app.torrent.TorrentLaunch

/** Magnet links and .torrent files the OS opens XDM with. */
class TorrentLaunchTest {
    private val exists: (String) -> Boolean = { it == "/t/a.torrent" }

    @Test
    fun `the first magnet link or existing torrent file is taken`() {
        assertEquals("magnet:?xt=urn:btih:abc", TorrentLaunch.sourceIn(listOf("--minimized", "magnet:?xt=urn:btih:abc"), exists), "magnet")
        assertEquals("/t/a.torrent", TorrentLaunch.sourceIn(listOf("/t/a.torrent"), exists), "path")
        assertEquals("/t/a.torrent", TorrentLaunch.sourceIn(listOf("file:///t/a.torrent"), exists), "file URI")
        assertNull(TorrentLaunch.sourceIn(listOf("/t/missing.torrent", "xdm-app://show", "--minimized"), exists), "nothing")
    }
}
