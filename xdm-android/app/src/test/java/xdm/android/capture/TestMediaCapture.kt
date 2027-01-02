// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.capture

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TestMediaCapture {
    @Test
    fun manifestsAreKnownByTheirPath() {
        assertTrue(MediaCapture.isManifestUrl("https://cdn.example.com/hls/master.m3u8"), "HLS")
        assertTrue(MediaCapture.isManifestUrl("https://cdn.example.com/v/stream.MPD?token=abc#t=1"), "DASH, query and fragment")
        assertFalse(MediaCapture.isManifestUrl("https://cdn.example.com/player?src=master.m3u8"), "only in the query")
        assertFalse(MediaCapture.isManifestUrl("https://cdn.example.com/m3u8/clip.mp4"), "only in a folder name")
    }

    @Test
    fun mediaElementLoadsStartAtByteZero() {
        assertTrue(MediaCapture.startsAtZero(mapOf("Range" to "bytes=0-")), "first load")
        assertTrue(MediaCapture.startsAtZero(mapOf("range" to " bytes=0- ")), "header case and spaces")
        assertFalse(MediaCapture.startsAtZero(mapOf("Range" to "bytes=0-1023")), "a bounded range is a player's fetch")
        assertFalse(MediaCapture.startsAtZero(mapOf("Range" to "bytes=5000-")), "a seek")
        assertFalse(MediaCapture.startsAtZero(emptyMap()), "no range")
        assertFalse(MediaCapture.startsAtZero(null), "no headers")
    }

    @Test
    fun splitTrackCdnsAreRecognised() {
        assertTrue(
            MediaCapture.isSplitTrack("https://upos-sz-mirror.bilivideo.com/upgcxcode/12/34/567/567-1-30080.m4s?e=x"),
            "bilibili track",
        )
        assertFalse(MediaCapture.isSplitTrack("https://cdn.example.com/clip.mp4"), "plain file")
    }
}
