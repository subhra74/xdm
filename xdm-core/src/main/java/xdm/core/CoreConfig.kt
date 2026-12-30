// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core

import java.net.Proxy

interface CoreConfig {
    var speedLimit: Int
    var speedLimiterEnabled: Boolean
    var maxSegments: Int
    var maxRetries: Int
    var useProxy: Boolean
    var socksProxy: Boolean
    var proxyHost: String
    var proxyPort: Int
    var proxyUser: String
    var proxyPass: String

    /** Seconds a connection may go without receiving data before the read times out and is retried. */
    val readTimeoutSeconds: Int get() = DEFAULT_READ_TIMEOUT_SECONDS

    /** Give a finished file the server's Last-Modified time instead of the time it was downloaded. */
    val getServerTime: Boolean get() = false

    fun toProxy(): Proxy?

    companion object {
        const val DEFAULT_READ_TIMEOUT_SECONDS = 60

        /** Upper bound for [maxSegments] and a download's own segment count; the HTTP client pool is sized to it. */
        const val MAX_SEGMENTS = 256
    }
}