// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract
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
import xdm.android.download.DownloadListScreen
import xdm.android.download.Notifications
import xdm.android.storage.DocIds
import kotlin.concurrent.thread

/**
 * Hosts the three tabs (Browser, Downloads, Files). Each tab keeps its own view hierarchy and
 * switching only swaps visibility, so scroll state and the browser's page survive.
 */
class MainActivity : Activity() {
    private lateinit var tabs: List<Tab>
    private lateinit var tabButtons: List<View>
    private lateinit var tabLabels: List<TextView>
    private lateinit var bars: BarsController
    private lateinit var browser: BrowserScreen
    private lateinit var downloadList: DownloadListScreen
    private lateinit var fileList: DownloadListScreen
    private var folderCallback: ((Uri?) -> Unit)? = null
    private var current = 0
    private var backCallback: OnBackInvokedCallback? = null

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
        select(savedInstanceState?.getInt(STATE_TAB) ?: 0)

        AppServices.downloads
        downloadList = DownloadListScreen(this, tabs[1].content, finished = false)
        fileList = DownloadListScreen(this, tabs[2].content, finished = true)
        requestPermissions()
        if (savedInstanceState == null) handleIntent(intent)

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
        AppServices.tabs.resumeTimers()
    }

    override fun onResume() {
        super.onResume()
        browser.setVisible(current == 0)
        // A card may have been swapped, or a grant lost, while XDM was away.
        AppServices.downloads.storage.refresh()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** Taps on XDM's notifications ([Notifications.EXTRA_ACTION]). */
    private fun handleIntent(intent: Intent?) {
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
            Notifications.ACTION_GRANT_FOLDER -> {
                select(1)
                grantFolderFor(id)
            }
        }
    }

    /** Storage on Android 7–10 (paths into Download/XDM), notifications on 13+. Asked once each. */
    private fun requestPermissions() {
        val wanted = ArrayList<String>()
        if (Build.VERSION.SDK_INT <= 29) wanted.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
    }

    /**
     * Opens the system folder picker, at [initialDocId] on the external storage provider where Android
     * supports it (8.0+); [callback] gets the tree URI, or null when the user backed out.
     */
    fun pickFolder(initialDocId: String?, callback: (Uri?) -> Unit) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        )
        if (initialDocId != null && Build.VERSION.SDK_INT >= 26) {
            intent.putExtra(
                DocumentsContract.EXTRA_INITIAL_URI,
                DocumentsContract.buildDocumentUri(DocIds.EXTERNAL_STORAGE_AUTHORITY, initialDocId),
            )
        }
        folderCallback = callback
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_FOLDER)
        } catch (e: android.content.ActivityNotFoundException) {
            folderCallback = null
            callback(null)
        }
    }

    /**
     * XDM can't write download [id]'s folder (refused, or files left by an earlier install): asks the user to
     * pick it in the system picker, then resumes the download through that grant.
     */
    fun grantFolderFor(id: Long) {
        val downloads = AppServices.downloads
        val folder = downloads.targetFolderOf(id) ?: return
        val docId = if (folder.startsWith("content:")) null else DocIds.forPath(downloads.storage.volumes(), folder)
        Toast.makeText(this, R.string.folder_pick_hint, Toast.LENGTH_LONG).show()
        pickFolder(docId) { uri ->
            if (uri == null) return@pickFolder
            downloads.storage.grants.take(uri)
            if (!downloads.storage.needsGrant(folder)) {
                Notifications.cancel(this, id)
                downloads.manager.resumeDownload(id)
            } else {
                Toast.makeText(this, R.string.folder_not_usable, Toast.LENGTH_LONG).show()
            }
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
        // Timers are global to all WebViews; stop them only while XDM is in the background.
        AppServices.tabs.pauseTimers()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, current)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == BrowserScreen.REQUEST_FILE) browser.onFileChosen(resultCode, data)
        if (requestCode == REQUEST_FOLDER) {
            val callback = folderCallback
            folderCallback = null
            callback?.invoke(if (resultCode == RESULT_OK) data?.data else null)
        }
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= 33) backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        browser.destroy()
        downloadList.destroy()
        fileList.destroy()
        AppServices.tabs.detach(this)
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
        if (wasBrowser != (index == 0)) browser.setVisible(index == 0)
    }

    private class Tab(val content: View, val button: View)

    private companion object {
        val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        const val STATE_TAB = "tab"
        const val REQUEST_FOLDER = 7101
        const val REQUEST_PERMISSIONS = 7102
    }
}
