// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.manager

import xdm.core.CoreConfig

/**
 * The config one download's task sees: [base] with the speed limit replaced by the download's own when it has
 * one ([limit]: null follows [base], 0 is no limit, more is KB/s). Read on every use, so a change made while the
 * download runs applies from its next block of data. Setting the limit through here changes [base].
 */
class DownloadSpeedConfig(private val base: CoreConfig, private val limit: () -> Int?) : CoreConfig by base {
    override var speedLimiterEnabled: Boolean
        get() = limit()?.let { it > 0 } ?: base.speedLimiterEnabled
        set(value) { base.speedLimiterEnabled = value }

    override var speedLimit: Int
        get() = limit()?.takeIf { it > 0 } ?: base.speedLimit
        set(value) { base.speedLimit = value }
}
