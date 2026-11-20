// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.content.res.Configuration
import android.os.Build
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import xdm.android.browser.BrowserScreen
import xdm.android.browser.TabManager
import xdm.android.download.AndroidUiSink
import xdm.android.download.DownloadListScreen
import xdm.android.download.LocationLabels
import xdm.android.download.Notifications
import xdm.android.download.StorageAccess
import xdm.android.download.isActive
import xdm.android.settings.BrowserLauncher
import xdm.android.settings.KeepRunning
import xdm.android.settings.SettingsScreen
import xdm.android.settings.StartupChecks
import xdm.manager.RecordStatus
import xdm.android.storage.DocIds
import xdm.android.storage.FolderPicker
import xdm.android.storage.FolderPickerHost
import kotlin.concurrent.thread

/**
 * Hosts the three tabs (Browser, Downloads, Files). Each tab keeps its own view hierarchy and
 * switching only swaps visibility, so scroll state and the browser's page survive. The Downloading and
 * Finished buttons carry badges: active downloads, and files finished since Finished was last shown.
 */
class MainActivity : Activity(), AndroidUiSink.Listener, FolderPickerHost {
    private lateinit var tabs: List<Tab>
    private lateinit var tabButtons: List<View>
    private lateinit var tabLabels: List<TextView>
    private lateinit var bars: BarsController
    private lateinit var browser: BrowserScreen
    private lateinit var downloadList: DownloadListScreen
    private lateinit var fileList: DownloadListScreen
    private val folderPicker = FolderPicker(this)
    private var current = 0
    private var backCallback: OnBackInvokedCallback? = null
    private lateinit var downloadsBadge: TextView
    private lateinit var filesBadge: TextView

    /** The startup sheet waits for the permission dialog to close ([onRequestPermissionsResult]). */
    private var startupChecksPending = false

    /** Set by [recreateWithSettings]: Settings opens again in the rebuilt activity. */
    private var reopenSettings = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        Themes.apply(this, newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(TabManager.TAG, "MainActivity ${System.identityHashCode(this)} created")
        setContentView(R.layout.activity_main)

        val browserRoot = findViewById<View>(R.id.tab_browser_content)
        val tabBar = findViewById<View>(R.id.tab_bar)
        bars = BarsController(browserRoot.findViewById(R.id.toolbar), tabBar, browserRoot.findViewById(R.id.web_area), findViewById(R.id.content))
        bars.applySizing()

        val tabManager = AppServices.tabs
        tabManager.attach(this)
        browser = BrowserScreen(this, browserRoot, tabManager, bars) { select(1) }

        tabButtons = listOf(findViewById(R.id.tab_browser), findViewById(R.id.tab_downloads), findViewById(R.id.tab_files))
        tabLabels = listOf(findViewById(R.id.tab_browser_label), findViewById(R.id.tab_downloads_label), findViewById(R.id.tab_files_label))
        tabs = listOf(
            Tab(browserRoot, tabButtons[0]),
            Tab(findViewById(R.id.tab_downloads_content), tabButtons[1]),
            Tab(findViewById(R.id.tab_files_content), tabButtons[2]),
        )
        tabs.forEachIndexed { index, tab -> tab.button.setOnClickListener { select(index) } }
        downloadsBadge = findViewById(R.id.tab_downloads_badge)
        filesBadge = findViewById(R.id.tab_files_badge)
        select(savedInstanceState?.getInt(STATE_TAB) ?: 0)

        val downloads = AppServices.downloads
        downloadList = DownloadListScreen(this, tabs[1].content, finished = false)
        fileList = DownloadListScreen(this, tabs[2].content, finished = true)
        downloads.host.ui.addListener(this)
        AppServices.networkWatcher.start()
        NewFiles.init(this)
        updateBadges()
        // A fresh start (not a rebuild) shows the notifications/battery sheet, after the permission dialog if any.
        val asked = requestPermissions()
        if (savedInstanceState == null) {
            if (asked) startupChecksPending = true else StartupChecks.show(this)
            handleIntent(intent)
        }
        if (savedInstanceState?.getBoolean(STATE_SETTINGS) == true) showSettings()

        if (Build.VERSION.SDK_INT >= 33) {
            // Apps targeting Android 16 no longer get onBackPressed; back arrives here instead.
            backCallback = OnBackInvokedCallback { if (!handleBack()) finish() }.also {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, it)
            }
        }
    }

    // Only reached below Android 13; 13+ uses the OnBackInvokedCallback registered in onCreate.
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!handleBack()) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    /** Opens Settings (from the ⋮ menus). */
    fun showSettings() = SettingsScreen(this).show()

    /** The theme changed: rebuild in it, with Settings open again. */
    fun recreateWithSettings() {
        reopenSettings = true
        recreate()
    }

    /** Opens [url] in a new browser tab and shows the Browser tab; [fromApp]: another app sent it. */
    fun openUrl(url: String, fromApp: Boolean = false) {
        select(0)
        browser.openInNewTab(url, fromApp)
    }

    // Badges, and the one-time Keep XDM running offer when a download first runs.
    override fun onListChanged() = updateBadges()

    override fun onUpdated(id: Long) {
        val rec = AppServices.downloads.store.getById(id)
        if (rec?.status == RecordStatus.DOWNLOADING && !isFinishing && !StartupChecks.showing) KeepRunning.promptOnce(this)
        updateBadges()
    }

    private fun updateBadges() {
        val store = AppServices.downloads.store
        val active = store.filter { it.status.isActive }.size
        // Finished while the Finished tab is open: seen at once.
        if (current == 2) NewFiles.markAllSeen(this)
        val fresh = NewFiles.count(this)
        badge(downloadsBadge, active)
        badge(filesBadge, fresh)
        tabButtons[1].contentDescription = if (active > 0) resources.getQuantityString(R.plurals.tab_downloads_count, active, active) else null
        tabButtons[2].contentDescription = if (fresh > 0) resources.getQuantityString(R.plurals.tab_files_count, fresh, fresh) else null
    }

    private fun badge(view: TextView, count: Int) {
        view.visibility = if (count > 0) View.VISIBLE else View.GONE
        view.text = if (count > 99) "99+" else count.toString()
    }

    /** Back inside the app: the browser first, then back to the Browser tab from the others. */
    private fun handleBack(): Boolean {
        if (current == 0) return browser.handleBack()
        // Back first ends selecting rows in Downloads or Files.
        if ((if (current == 1) downloadList else fileList).handleBack()) return true
        select(0)
        return true
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        Log.d(TabManager.TAG, "MainActivity ${System.identityHashCode(this)} configuration changed, not recreated")
        bars.applySizing()
        val textSize = resources.getDimension(R.dimen.tab_bar_text_size)
        tabLabels.forEach { it.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize) }
        browser.applySizing()
    }

    override fun onStart() {
        super.onStart()
        ClipboardOffer.onStart()
        AppServices.tabs.resumeTimers()
    }

    override fun onResume() {
        super.onResume()
        browser.setVisible(current == 0)
        // A card may have been swapped, or a grant lost, while XDM was away.
        AppServices.downloads.storage.refresh()
        // The storage permission may have been changed in Settings meanwhile.
        downloadList.refreshFolderBanner()
        // Where XDM may write, its folders exist before any download (and show in the system picker).
        AppServices.downloads.prepareFolders()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Android 10+ lets an app read the clipboard only while it has the focus.
        if (hasFocus) ClipboardOffer.check(this)
    }

    /**
     * Web links from other apps (XDM as a browser) open in a new tab; the "XDM Browser" icon opens the
     * Browser tab; taps on XDM's notifications ([Notifications.EXTRA_ACTION]) open their tab.
     */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            val url = intent.dataString
            if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) openUrl(url, fromApp = true)
            return
        }
        if (intent?.component?.className == BrowserLauncher.ALIAS) select(0)
        val action = intent?.getStringExtra(Notifications.EXTRA_ACTION) ?: return
        val id = intent.getLongExtra(Notifications.EXTRA_ID, 0)
        intent.removeExtra(Notifications.EXTRA_ACTION)
        val downloads = AppServices.downloads
        when (action) {
            Notifications.ACTION_SHOW_DOWNLOADS -> select(1)
            Notifications.ACTION_RESUME_TIMED_OUT -> {
                select(1)
                thread(name = "resume-timed-out") { downloads.resumeTimedOut() }
            }
            Notifications.ACTION_OPEN_FILE -> {
                select(2)
                downloads.store.getById(id)?.let { xdm.android.download.FileActions.open(this, it) }
            }
            Notifications.ACTION_SHOW_DOWNLOAD -> showDownload(id)
            Notifications.ACTION_GRANT_FOLDER -> {
                select(1)
                grantFolderFor(id)
            }
        }
    }

    /**
     * Storage on Android 7–10 (paths into Download/XDM), notifications on 13+. Asked once each (the system
     * stops showing the dialog after a second refusal). True when a dialog was asked for.
     */
    private fun requestPermissions(): Boolean {
        val wanted = ArrayList<String>()
        // Both: Android 7–10 gives the writable view of shared storage only when reading is allowed too.
        if (Build.VERSION.SDK_INT <= 29) {
            wanted.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            wanted.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return false
        requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
        return true
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (StorageAccess.onRequestPermissionsResult(this, requestCode, permissions, grantResults)) {
            downloadList.refreshFolderBanner()
            return
        }
        if (requestCode == REQUEST_PERMISSIONS && startupChecksPending) {
            startupChecksPending = false
            StartupChecks.show(this)
        }
    }

    override fun pickFolder(initialDocId: String?, callback: (Uri?) -> Unit) = folderPicker.pick(initialDocId, callback)

    /** XDM can't write download [id]'s folder: makes it writable ([fixFolder]), then resumes the download. */
    fun grantFolderFor(id: Long) {
        val downloads = AppServices.downloads
        val folder = downloads.targetFolderOf(id) ?: return
        fixFolder(folder) {
            Notifications.cancel(this, id)
            xdm.android.download.MobileData.resume(this, listOf(id)) { downloads.manager.resumeDownload(it) }
        }
    }

    /**
     * Makes [folder] writable for XDM, then runs [onFixed]. On Android 7–10 in the phone's storage that is
     * the storage permission ([StorageAccess]: Allow, or Open settings once refused for good). The folder
     * picker is only for what the permission can't open: SD cards and USB drives, Android 11+ outside
     * Download/ and Documents/, and files left by an earlier install. Used for a failed download and for
     * the Downloading tab's "can't save here" banner.
     */
    fun fixFolder(folder: String, onFixed: () -> Unit) {
        if (AppServices.downloads.storage.needsPermission(folder)) {
            StorageAccess.ensure(this, folder) {
                onFixed()
                downloadList.refreshFolderBanner()
            }
            return
        }
        pickFolderFor(folder, onFixed)
    }

    /**
     * The system picker, opened at [folder]. A pick that doesn't cover [folder] is given back (unless it
     * was granted before) and the user is told which folder was picked and which is needed.
     */
    private fun pickFolderFor(folder: String, onFixed: () -> Unit) {
        val storage = AppServices.downloads.storage
        val docId = if (folder.startsWith("content:")) null else DocIds.forPath(storage.volumes(), folder)
        Toast.makeText(this, R.string.folder_pick_hint, Toast.LENGTH_LONG).show()
        pickFolder(docId) { uri ->
            if (uri == null) return@pickFolder
            val hadIt = storage.grants.trees().any { it.uri == uri }
            storage.grants.take(uri)
            if (!storage.needsGrant(folder)) {
                AppServices.downloads.prepareFolders()
                onFixed()
                downloadList.refreshFolderBanner()
                return@pickFolder
            }
            // Another folder: keep no grant XDM can't use, and say what's needed.
            if (!hadIt) storage.grants.release(uri)
            BottomSheet(this, getString(R.string.folder_wrong_title))
                .message(getString(R.string.folder_wrong_body, LocationLabels.name(this, uri.toString()), LocationLabels.name(this, folder)))
                .buttons(R.string.folder_choose_again) {
                    pickFolderFor(folder, onFixed)
                    true
                }
                .show()
        }
    }

    /** Switches to the Downloads tab (Files once it finished), scrolled to download [id]. */
    fun showDownload(id: Long) {
        val finished = AppServices.downloads.store.getById(id)?.status == xdm.manager.RecordStatus.FINISHED
        select(if (finished) 2 else 1)
        (if (finished) fileList else downloadList).reveal(id)
    }

    override fun onPause() {
        super.onPause()
        browser.setVisible(false)
    }

    override fun onStop() {
        super.onStop()
        ClipboardOffer.onStop()
        // Timers are global to all WebViews; stop them only while XDM is in the background.
        AppServices.tabs.pauseTimers()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, current)
        outState.putBoolean(STATE_SETTINGS, reopenSettings)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == BrowserScreen.REQUEST_FILE) browser.onFileChosen(resultCode, data)
        folderPicker.onActivityResult(requestCode, resultCode, data)
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= 33) backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        browser.destroy()
        downloadList.destroy()
        fileList.destroy()
        AppServices.downloads.host.ui.removeListener(this)
        AppServices.tabs.detach(this)
        StartupChecks.dismiss()
        super.onDestroy()
    }

    private fun select(index: Int) {
        val wasBrowser = current == 0
        current = index
        tabs.forEachIndexed { i, tab ->
            tab.content.visibility = if (i == index) View.VISIBLE else View.GONE
            tab.button.isSelected = i == index
            tabLabels[i].typeface = if (i == index) MEDIUM else Typeface.DEFAULT
        }
        bars.enabled = index == 0
        if (index == 2 && ::filesBadge.isInitialized) updateBadges()
        if (wasBrowser != (index == 0)) browser.setVisible(index == 0)
    }

    private class Tab(val content: View, val button: View)

    private companion object {
        val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        const val STATE_TAB = "tab"
        const val STATE_SETTINGS = "settings"
        const val REQUEST_PERMISSIONS = 7102
    }
}
