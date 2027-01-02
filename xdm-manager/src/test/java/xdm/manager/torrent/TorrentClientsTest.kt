// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.manager.torrent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** The client identities offered in Settings (peer id prefix and user agent). */
class TorrentClientsTest {
    @Test
    fun `client identities use libtorrent's peer id format and default to libtorrent`() {
        assertEquals("-XD9090-", TorrentClients.prefix("XD", "9.0.9"), "one character per number")
        assertEquals("-qB5A30-", TorrentClients.prefix("qB", "5.10.3"), "10 is A")
        val lt = TorrentClients.byId("libtorrent", "9.0.9")
        assertNull(lt.peerIdPrefix, "libtorrent keeps its own")
        assertEquals("libtorrent", TorrentClients.byId("gone", "9.0.9").id, "unknown falls back")
        assertEquals("XDM/9.0.9", TorrentClients.byId("xdm", "9.0.9").userAgent, "XDM")
    }
}
