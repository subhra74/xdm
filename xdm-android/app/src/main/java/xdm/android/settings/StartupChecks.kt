// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.settings

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import xdm.android.BottomSheet
import xdm.android.MainActivity
import xdm.android.R

/**
 * The sheet shown each time XDM starts while notifications are off or battery optimisation still applies:
 * one row per missing item, each opening the system screen that fixes it. It comes back on every start
 * until both are fixed. The notification permission itself is asked first (MainActivity), so here a row
 * only has to open XDM's notification settings.
 */
object StartupChecks {
    private var sheet: BottomSheet? = null

    /** True while the sheet is open, so other offers (KeepRunning.promptOnce) don't stack on it. */
    val showing: Boolean get() = sheet?.isShowing == true

    fun notificationsAllowed(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    /** Shows the sheet if anything is missing. Main thread. */
    fun show(activity: MainActivity) {
        if (activity.isFinishing || showing) return
        val notifications = notificationsAllowed(activity)
        val battery = KeepRunning.allowed(activity)
        if (notifications && battery) return
        val s = BottomSheet(activity, activity.getString(R.string.startup_checks_title))
        // With battery optimisation on, its steps are the main content and the sheet's main button opens
        // the battery page; notifications, if also off, stay a row above them.
        if (battery) s.message(activity.getString(R.string.startup_checks_body))
        if (!notifications) {
            s.option(R.drawable.ic_notifications, activity.getString(R.string.startup_notifications_title),
                activity.getString(R.string.startup_notifications_hint), action = true) { openNotificationSettings(activity) }
        }
        if (!battery) KeepRunning.addInstructions(activity, s, heading = activity.getString(R.string.startup_battery_title))
        s.button(R.string.action_not_now, filled = false) { true }
        if (!battery) s.button(R.string.keep_running_open) {
            KeepRunning.openSettings(activity)
            true
        }
        s.setOnDismissListener { if (sheet === s) sheet = null }
        sheet = s
        s.show()
    }

    /** The activity is going away: closes the sheet with it. */
    fun dismiss() {
        sheet?.dismiss()
        sheet = null
    }

    private fun openNotificationSettings(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= 26) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        }
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
        }
    }
}
