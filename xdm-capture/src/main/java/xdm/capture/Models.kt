// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.capture

import xdm.core.util.FormatHelper

data class DetectedVideoInfo(
    val id: Long,
    val name: String,
    val description: String,
    /** When it was captured, epoch milliseconds. */
    val date: Long,
    val tabId: String?,
    /** One MP4 file the extension can show keyframes of (`/preview`): a plain capture or a split track. */
    val previewable: Boolean = false,
)

data class StreamingVideoDisplayInfo(
    var quality: String? = null,
    var size: Long? = null,
    var duration: Long? = null,
    /** When it was captured, epoch milliseconds. */
    var dateTime: Long = System.currentTimeMillis(),
    var tabUrl: String? = null,
    var tabId: String? = null,
    /** Video height in pixels for HLS/DASH, shown as e.g. 720p where the size is unknown; null if not given. */
    var height: Int? = null,
) {
    val descriptionText: String
        get() {
            return StringBuilder().apply {
                quality?.let { append(it) }
                duration?.let {
                    if (it > 0) {
                        quality?.let { append(" ") }
                        append(FormatHelper.hms(it.toInt()))
                    }
                }
            }.toString()
        }
}