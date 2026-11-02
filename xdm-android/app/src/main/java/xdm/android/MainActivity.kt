// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import xdm.android.browser.BrowserScreen
import xdm.android.browser.TabManager

/**
 * Hosts the three tabs (Browser, Downloads, Files). Each tab keeps its own view hierarchy and
 * switching only swaps visibility, so scroll state and the browser's page survive.
 */
class MainActivity : Activity() {
    private lateinit var tabs: List<Tab>
    private lateinit var tabButtons: List<TextView>
    private lateinit var bars: BarsController
    private lateinit var browser: BrowserScreen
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
        tabs = listOf(
            Tab(browserRoot, tabButtons[0]),
            Tab(findViewById(R.id.tab_downloads_content), tabButtons[1]),
            Tab(findViewById(R.id.tab_files_content), tabButtons[2]),
        )
        tabs.forEachIndexed { index, tab -> tab.button.setOnClickListener { select(index) } }
        select(savedInstanceState?.getInt(STATE_TAB) ?: 0)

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
        select(0)
        return true
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        Log.d(TabManager.TAG, "MainActivity ${System.identityHashCode(this)} configuration changed, not recreated")
        bars.applySizing()
        val textSize = resources.getDimension(R.dimen.tab_bar_text_size)
        tabButtons.forEach { it.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize) }
        browser.applySizing()
    }

    override fun onStart() {
        super.onStart()
        AppServices.tabs.resumeTimers()
    }

    override fun onResume() {
        super.onResume()
        browser.setVisible(current == 0)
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
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= 33) backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        browser.destroy()
        AppServices.tabs.detach(this)
        super.onDestroy()
    }

    private fun select(index: Int) {
        val wasBrowser = current == 0
        current = index
        tabs.forEachIndexed { i, tab ->
            tab.content.visibility = if (i == index) View.VISIBLE else View.GONE
            tab.button.isSelected = i == index
        }
        bars.enabled = index == 0
        if (wasBrowser != (index == 0)) browser.setVisible(index == 0)
    }

    private class Tab(val content: View, val button: View)

    private companion object {
        const val STATE_TAB = "tab"
    }
}
