// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.manager

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import xdm.core.CoreConfig
import java.net.Proxy

class DownloadSpeedConfigTest {
    private class Global(override var speedLimit: Int, override var speedLimiterEnabled: Boolean) : CoreConfig {
        override var maxSegments: Int = 8
        override var maxRetries: Int = 5
        override var useProxy: Boolean = false
        override var socksProxy: Boolean = false
        override var proxyHost: String = ""
        override var proxyPort: Int = 0
        override var proxyUser: String = ""
        override var proxyPass: String = ""
        override fun toProxy(): Proxy? = null
    }

    @Test
    fun noOwnLimit_followsTheGlobalOne() {
        val global = Global(300, true)
        val c = DownloadSpeedConfig(global) { null }
        assertEquals(true, c.speedLimiterEnabled, "enabled")
        assertEquals(300, c.speedLimit, "limit")
        global.speedLimiterEnabled = false
        assertEquals(false, c.speedLimiterEnabled, "global turned off")
        assertEquals(8, c.maxSegments, "other settings")
    }

    @Test
    fun ownLimit_overridesTheGlobalOne() {
        val c = DownloadSpeedConfig(Global(300, false)) { 50 }
        assertEquals(true, c.speedLimiterEnabled, "enabled")
        assertEquals(50, c.speedLimit, "limit")
    }

    @Test
    fun zero_isNoLimitEvenUnderAGlobalOne() {
        val c = DownloadSpeedConfig(Global(300, true)) { 0 }
        assertEquals(false, c.speedLimiterEnabled, "enabled")
    }

    @Test
    fun aChangeAppliesAtOnce() {
        var own: Int? = null
        val c = DownloadSpeedConfig(Global(300, true)) { own }
        assertEquals(300, c.speedLimit, "before")
        own = 20
        assertEquals(20, c.speedLimit, "after")
    }
}
