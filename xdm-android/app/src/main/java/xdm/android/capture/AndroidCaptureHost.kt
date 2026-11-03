// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.capture

import android.content.Context
import android.os.Environment
import android.os.Handler
import android.os.Looper
import xdm.capture.CaptureConfig
import xdm.capture.CaptureHost
import xdm.capture.MediaFilter
import xdm.core.network.http.CredentialPrompt
import xdm.core.network.http.HttpAuth
import java.io.File
import java.net.Proxy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Media detection settings on Android. Fixed defaults (the desktop's) until the settings screen
 * exists; the proxy fields stay off.
 */
class AndroidCaptureConfig(context: Context) : CaptureConfig {
    override val tempFolder: String = File(context.cacheDir, "media").absolutePath
    override val minVideoSize = 1024L
    override val ignoreCertErrors = false
    override val skipDuplicateManifests = false
    override val videoExtensions = MediaFilter.DEFAULT_VIDEO_EXTENSIONS
    override val blockedHosts = MediaFilter.DEFAULT_BLOCKED_HOSTS
    override var speedLimit = 0
    override var speedLimiterEnabled = false
    override var maxSegments = 8
    override var maxRetries = 10
    override var useProxy = false
    override var socksProxy = false
    override var proxyHost = ""
    override var proxyPort = 0
    override var proxyUser = ""
    override var proxyPass = ""
    override fun toProxy(): Proxy? = null
}

/**
 * The capture module's view of the Android app. Captures go to `Download/XDM` (by path, see the
 * storage design); categories come with the download manager. Listeners hear about changes on the
 * main thread.
 */
class AndroidCaptureHost(context: Context) : CaptureHost {
    interface Listener {
        /** The captured video list changed; read it again from the tracker. */
        fun onVideosChanged() {}

        /** The user picked captured video [videoId]. */
        fun onVideoOffered(videoId: Long, fileName: String, size: Long, contentType: String?) {}
    }

    override val config: CaptureConfig = AndroidCaptureConfig(context)

    /**
     * No credential prompt yet: a manifest behind a server login is skipped. Proxy logins are off
     * with the proxy.
     */
    override val httpAuth = HttpAuth(CredentialPrompt { _, _ -> null })

    private val folder: String by lazy {
        @Suppress("DEPRECATION")
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "XDM").absolutePath
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = ArrayList<Listener>()
    private val changePosted = AtomicBoolean()

    /** Main thread. */
    fun addListener(listener: Listener) = listeners.add(listener)

    /** Main thread. */
    fun removeListener(listener: Listener) = listeners.remove(listener)

    override fun destination(fileName: String?, url: String?, pageUrl: String?): Pair<String?, String> = null to folder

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
