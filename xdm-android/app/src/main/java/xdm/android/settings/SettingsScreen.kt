// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.settings

import android.app.Dialog
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import xdm.android.AppServices
import xdm.android.BottomSheet
import xdm.android.MainActivity
import xdm.android.R
import xdm.android.adblock.FilterListsScreen
import xdm.android.download.AndroidSettings
import xdm.android.download.Downloads
import xdm.android.download.LocationLabels
import xdm.android.download.StorageDialog
import xdm.core.network.http.CertExceptions

/**
 * Settings, full screen over the app: Downloads, Browser (with Certificate exceptions), Appearance, Running in
 * the background and About.
 * Values save as they change. Rows whose value is set elsewhere (storage, battery optimisation) refresh
 * when the screen gets the focus back.
 */
class SettingsScreen(private val activity: MainActivity) {
    private val dialog = Dialog(activity, R.style.Theme_Xdm)
    private val content = LayoutInflater.from(activity).inflate(R.layout.settings_screen, null)
    private val rows: LinearLayout = content.findViewById(R.id.settings_rows)
    private val settings: AndroidSettings get() = Downloads.instance.settings

    /** Re-reads each row's value; run when the screen gets the focus back. */
    private val refreshers = ArrayList<() -> Unit>()

    init {
        dialog.setContentView(content)
        content.findViewById<View>(R.id.settings_back).setOnClickListener { dialog.dismiss() }
        content.viewTreeObserver.addOnWindowFocusChangeListener { focused -> if (focused) refreshers.forEach { it() } }
        build()
    }

    fun show() = dialog.show()

    private fun build() {
        heading(R.string.settings_downloads)
        val parallel = (1..6).toList()
        choice(R.string.setting_parallel, null, parallel.map { it.toString() }, { parallel.indexOf(settings.maxParallelDownloads) }) {
            settings.maxParallelDownloads = parallel[it]
        }
        val segments = listOf(1, 2, 4, 8, 16, 32)
        choice(R.string.setting_segments, R.string.setting_segments_hint, segments.map { it.toString() }, { segments.indexOf(settings.maxSegments) }) {
            settings.maxSegments = segments[it]
        }
        choice(R.string.setting_speed_limit, null, SPEEDS.map { speedLabel(it) }, { SPEEDS.indexOf(settings.speedLimit) }) {
            settings.speedLimit = SPEEDS[it]
        }
        check(R.string.setting_wifi_only, R.string.setting_wifi_only_hint, { settings.wifiOnly }) {
            settings.wifiOnly = it
            AppServices.networkWatcher.check()
        }
        check(R.string.setting_notify_complete, null, { settings.notifyComplete }) { settings.notifyComplete = it }
        check(R.string.setting_ask_shared, R.string.setting_ask_shared_hint, { settings.askForSharedLinks }) { settings.askForSharedLinks = it }
        link(R.string.setting_storage, { LocationLabels.of(activity, settings.baseFolder) }) { StorageDialog.show(activity) }

        heading(R.string.settings_browser)
        check(R.string.setting_block_ads, R.string.setting_block_ads_hint, { AppServices.adBlocker.enabled }) { AppServices.adBlocker.enabled = it }
        link(R.string.adblock_lists, null) { FilterListsScreen(activity, AppServices.adBlocker).show() }
        check(R.string.setting_subtitles, null, { settings.detectSubtitles }) { settings.detectSubtitles = it }
        check(R.string.setting_clipboard, R.string.setting_clipboard_hint, { settings.offerClipboard }) { settings.offerClipboard = it }
        link(R.string.cert_exceptions, {
            val count = CertExceptions.list().size
            if (count == 0) activity.getString(R.string.cert_exceptions_none) else activity.getString(R.string.cert_exceptions_count, count)
        }) { CertExceptionsScreen(activity) { refreshers.forEach { it() } }.show() }

        heading(R.string.settings_appearance)
        val themes = listOf(AndroidSettings.THEME_SYSTEM, AndroidSettings.THEME_LIGHT, AndroidSettings.THEME_DARK)
        choice(
            R.string.setting_theme, null, listOf(R.string.theme_system, R.string.theme_light, R.string.theme_dark).map { activity.getString(it) },
            { themes.indexOf(settings.theme) },
        ) {
            if (settings.theme == themes[it]) return@choice
            settings.theme = themes[it]
            dialog.dismiss()
            // The activity is rebuilt in the new theme (the pages survive it) and Settings opens again.
            activity.recreateWithSettings()
        }
        check(R.string.setting_browser_icon, R.string.setting_browser_icon_hint, { BrowserLauncher.enabled(activity) }) {
            BrowserLauncher.setEnabled(activity, it)
        }

        heading(R.string.settings_background)
        link(R.string.setting_keep_running, {
            activity.getString(if (KeepRunning.allowed(activity)) R.string.keep_running_on else R.string.keep_running_off)
        }) { KeepRunning.show(activity) }

        heading(R.string.settings_about)
        link(R.string.about_xdm, { activity.getString(R.string.about_version, version()) }) { showAbout() }
    }

    private fun heading(label: Int) {
        rows.addView(TextView(activity).apply {
            setText(label)
            setTextColor(activity.getColor(R.color.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = MEDIUM
            val dp = resources.displayMetrics.density
            setPadding((16 * dp).toInt(), (20 * dp).toInt(), (16 * dp).toInt(), (4 * dp).toInt())
        })
    }

    private fun row(title: Int): View =
        LayoutInflater.from(activity).inflate(R.layout.setting_row, rows, false).also {
            it.findViewById<TextView>(R.id.setting_title).setText(title)
            it.findViewById<View>(R.id.setting_check).visibility = View.GONE
            rows.addView(it)
        }

    private fun subtitle(row: View, text: CharSequence?) = row.findViewById<TextView>(R.id.setting_subtitle).apply {
        visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        this.text = text
        // The hint may need two lines.
        isSingleLine = false
        maxLines = 3
    }

    /** A row showing its value under the title; a tap opens [labels] to pick from. */
    private fun choice(title: Int, hint: Int?, labels: List<String>, current: () -> Int, onPick: (Int) -> Unit) {
        val row = row(title)
        fun refresh() {
            val value = labels.getOrNull(current())
            subtitle(row, listOfNotNull(value, hint?.let { activity.getString(it) }).joinToString("\n"))
        }
        refresh()
        refreshers.add(::refresh)
        row.setOnClickListener {
            BottomSheet(activity, activity.getString(title)).choices(labels, current()) {
                onPick(it)
                refresh()
            }.show()
        }
    }

    /** A row with a checkbox; a tap anywhere on it switches it. */
    private fun check(title: Int, hint: Int?, get: () -> Boolean, set: (Boolean) -> Unit) {
        val row = row(title)
        subtitle(row, hint?.let { activity.getString(it) })
        val box = row.findViewById<CheckBox>(R.id.setting_check).apply { visibility = View.VISIBLE }
        val refresh = { box.isChecked = get() }
        refresh()
        refreshers.add(refresh)
        row.setOnClickListener {
            box.isChecked = !box.isChecked
            set(box.isChecked)
        }
        row.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = CheckBox::class.java.name
                info.isCheckable = true
                info.isChecked = box.isChecked
            }
        }
    }

    /** A row that opens another screen or sheet, with an optional live value under the title. */
    private fun link(title: Int, value: (() -> String)?, onClick: () -> Unit) {
        val row = row(title)
        val refresh = { subtitle(row, value?.invoke()) }
        refresh()
        refreshers.add { refresh() }
        row.setOnClickListener { onClick() }
    }

    private fun speedLabel(kb: Int): String = when {
        kb <= 0 -> activity.getString(R.string.setting_speed_off)
        kb < 1024 -> activity.getString(R.string.setting_speed_kb, kb)
        else -> activity.getString(R.string.setting_speed_mb, kb / 1024)
    }

    private fun version(): String =
        activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()

    private fun showAbout() {
        BottomSheet(activity, activity.getString(R.string.about_xdm))
            .message(activity.getString(R.string.about_version, version()))
            .item(R.string.about_website) { open(WEBSITE) }
            .item(R.string.about_source) { open(SOURCE) }
            .item(R.string.about_licenses) {
                BottomSheet(activity, activity.getString(R.string.about_licenses))
                    .message(activity.getString(R.string.about_licenses_body))
                    .button(R.string.action_close) { true }
                    .show()
            }
            .show()
    }

    /** Opens [url] in XDM's browser, leaving Settings. */
    private fun open(url: String) {
        dialog.dismiss()
        activity.openUrl(url)
    }

    private companion object {
        /** Speed limits offered, in KB/s; 0 is no limit. */
        val SPEEDS = listOf(0, 256, 512, 1024, 2048, 5120, 10240)
        const val WEBSITE = "https://xtremedownloadmanager.com"
        const val SOURCE = "https://github.com/subhra74/xdm"
        val MEDIUM: android.graphics.Typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }
}

/**
 * The optional "XDM Browser" home-screen icon: an activity alias of `MainActivity` that opens the Browser
 * tab, disabled in the manifest until the user switches it on.
 */
object BrowserLauncher {
    const val ALIAS = "xdm.android.BrowserLauncher"

    private fun component(context: Context) = ComponentName(context.packageName, ALIAS)

    fun enabled(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(component(context)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    fun setEnabled(context: Context, on: Boolean) {
        val state = if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        context.packageManager.setComponentEnabledSetting(component(context), state, PackageManager.DONT_KILL_APP)
    }
}
