// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core

import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import xdm.core.network.http.impl.describeSentRequest

/** The log line for a refused request says what was asked (Range, User-Agent) but never a credential. */
class TestSentRequestLog {
    private val secrets = listOf("session=abc123", "Bearer tok-xyz", "https://example.com/watch?token=999")

    @Test
    fun `shows Range and User-Agent, only names the rest`() {
        val request = Request.Builder().url("https://cdn.example.com/v.mp4")
            .header("Range", "bytes=0-1023")
            .header("User-Agent", "Mozilla/5.0 Test")
            .header("Cookie", secrets[0])
            .header("Authorization", secrets[1])
            .header("Referer", secrets[2])
            .header("Origin", "https://example.com")
            .build()

        val line = describeSentRequest(request)

        assertEquals(
            "Sent GET, Range: bytes=0-1023, User-Agent: Mozilla/5.0 Test, other headers: Authorization, Cookie, Origin, Referer",
            line,
            "the line lists the sent values and header names",
        )
        secrets.forEach { assertFalse(line.contains(it), "a header value leaked into the log: $it") }
    }

    @Test
    fun `says when no Range was sent`() {
        val line = describeSentRequest(Request.Builder().url("https://cdn.example.com/v.mp4").build())

        assertEquals("Sent GET, Range: <none>, User-Agent: <none>, other headers: <none>", line, "missing headers are named")
    }
}
