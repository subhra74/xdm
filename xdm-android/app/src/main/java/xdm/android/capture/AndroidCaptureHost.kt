// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.capture

import android.os.Handler
import android.os.Looper
import xdm.android.download.Downloads
import xdm.capture.CaptureConfig
import xdm.capture.CaptureHost
import xdm.core.network.http.HttpAuth
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The capture module's view of the Android app: the download engine's settings, and its category rules
 * for where a capture goes. Listeners hear about changes on the main thread.
 */
class AndroidCaptureHost(private val downloads: Downloads) : CaptureHost {
    interface Listener {
        /** The captured video list changed; read it again from the tracker. */
        fun onVideosChanged() {}

        /** The user picked captured video [videoId]. */
        fun onVideoOffered(videoId: Long, fileName: String, size: Long, contentType: String?) {}
    }

    override val config: CaptureConfig get() = downloads.settings

    /** The engine's: no credential prompt yet, so a manifest behind a server login is skipped. */
    override val httpAuth: HttpAuth get() = downloads.httpAuth

    private val main = Handler(Looper.getMainLooper())
    private val listeners = ArrayList<Listener>()
    private val changePosted = AtomicBoolean()

    /** Main thread. */
    fun addListener(listener: Listener) = listeners.add(listener)

    /** Main thread. */
    fun removeListener(listener: Listener) = listeners.remove(listener)

    override fun destination(fileName: String?, url: String?, pageUrl: String?): Pair<String?, String> =
        downloads.destination(fileName, url, pageUrl)

    /** Coalesced: a burst of captures (a master playlist's variants) is one update per frame. */
    override fun videoListChanged() {
        if (changePosted.compareAndSet(false, true)) {
            main.post {
                changePosted.set(false)
                listeners.toList().forEach { it.onVideosChanged() }
            }
        }
    }

    override fun offerVideo(videoId: Long, fileName: String, size: Long, contentType: String?) {
        main.post { listeners.toList().forEach { it.onVideoOffered(videoId, fileName, size, contentType) } }
    }
}
