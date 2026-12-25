// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import xdm.core.util.parseHttpDate

class TestHttpDate {
    @Test
    fun readsAnHttpDate() {
        assertEquals(1738049138000L, parseHttpDate("Tue, 28 Jan 2025 07:25:38 GMT"))
    }

    @Test
    fun absentOrUnreadableIsNull() {
        assertNull(parseHttpDate(null))
        assertNull(parseHttpDate(""))
        assertNull(parseHttpDate("yesterday"))
    }
}
