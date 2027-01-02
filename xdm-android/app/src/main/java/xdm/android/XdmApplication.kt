// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android

import android.app.Application
import xdm.android.adblock.AdBlocker
import xdm.android.adblock.ElementHiding
import xdm.android.adblock.FilterUpdateJob
import xdm.android.browser.BrowserDb
import xdm.android.browser.BrowserLibrary
import xdm.android.browser.ObservedRequests
import xdm.android.browser.SiteSettings
import xdm.android.browser.TabManager
import xdm.android.browser.TabStore
import xdm.android.capture.AndroidCaptureHost
import xdm.android.capture.MediaCapture
import xdm.android.capture.VideoPreviews
import xdm.android.download.Downloads
import xdm.android.storage.AndroidFileOps
import xdm.capture.CaptureContext
import xdm.capture.CapturedVideoTracker
import xdm.core.network.http.CertExceptions
import xdm.core.storage.PlatformFiles
import xdm.core.util.Gc

class XdmApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Before any xdm-core call: Android 7 has no java.nio.file.
        PlatformFiles.install(AndroidFileOps)
        // ART sizes its heap itself; xdm-core's explicit GCs only cost CPU here.
        Gc.install {}
        // Certificates the user chose to trust, for downloads and the browser; in the downloads' data folder.
        CertExceptions.init(java.io.File(filesDir, "xdm").apply { mkdirs() }.path)
        AppServices.init(this)
    }
}

/** Process-wide services, created on first use so a start without the browser doesn't pay for it. */
object AppServices {
    private lateinit var app: XdmApplication

    fun init(application: XdmApplication) {
        app = application
    }

    /** The download engine; created with the capture host, since both share its settings. */
    val downloads: Downloads by lazy { Downloads.init(app) }

    val observedRequests by lazy { ObservedRequests() }

    /** The capture module's host; creating it sets up [CaptureContext] for the whole process. */
    val captureHost: AndroidCaptureHost by lazy {
        AndroidCaptureHost(downloads).also {
            CaptureContext.host = it
            CaptureContext.tracker = CapturedVideoTracker()
        }
    }

    /** Video picker thumbnails, kept for the process like the extension keeps them per session. */
    val videoPreviews by lazy { VideoPreviews(app) }

    val mediaCapture: MediaCapture by lazy {
        captureHost
        MediaCapture(observedRequests)
    }

    val browserDb by lazy { BrowserDb(app) }

    val siteSettings by lazy { SiteSettings(browserDb) }

    val library by lazy { BrowserLibrary(browserDb) }

    val adBlocker: AdBlocker by lazy {
        AdBlocker(app, siteSettings).also {
            it.start()
            FilterUpdateJob.schedule(app)
        }
    }

    /** "Download on Wi-Fi only"; started with the first screen. */
    val networkWatcher by lazy { xdm.android.download.NetworkWatcher(app, downloads) }

    /** Whether [tabs] was created in this process (the browser ran, so WebViews may remember things). */
    @Volatile
    var tabsCreated = false
        private set

    val tabs: TabManager by lazy {
        tabsCreated = true
        TabManager(app).also {
            it.events = mediaCapture
            it.adBlocker = adBlocker
            it.elementHiding = ElementHiding(adBlocker)
            it.sites = siteSettings
            it.library = library
            it.restore(TabStore(browserDb))
        }
    }
}
