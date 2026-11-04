// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import xdm.android.BottomSheet
import xdm.android.MainActivity
import xdm.android.R

/**
 * "Keep XDM running": battery optimisation can stop XDM with the screen off, and some phone makers add
 * their own app killers on top. This opens Android's battery-optimisation list, where the user exempts
 * XDM; asking with the direct "allow" dialog would need a permission Play restricts. For makers known to
 * kill apps it also links to dontkillmyapp.com's page for them.
 */
object KeepRunning {
    fun allowed(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    /** [prompt]: the one-time offer when a download starts, with Not now. */
    fun show(activity: MainActivity, prompt: Boolean = false) {
        val sheet = BottomSheet(activity, activity.getString(if (prompt) R.string.keep_running_prompt_title else R.string.setting_keep_running))
            .message(activity.getString(R.string.keep_running_body))
        brandPage()?.let { (brand, url) ->
            sheet.item(activity.getString(R.string.keep_running_brand, brand)) { activity.openUrl(url) }
        }
        sheet.buttons(R.string.keep_running_open, if (prompt) R.string.action_not_now else android.R.string.cancel) {
            openSettings(activity)
            true
        }
        sheet.show()
    }

    /**
     * Offers [show] once, the first time a download runs while XDM is still optimised. Main thread.
     */
    fun promptOnce(activity: MainActivity) {
        val settings = xdm.android.download.Downloads.instance.settings
        if (settings.keepRunningPrompted || allowed(activity)) return
        settings.keepRunningPrompted = true
        show(activity, prompt = true)
    }

    private fun openSettings(context: Context) {
        try {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (e: ActivityNotFoundException) {
            // Some makers remove that screen; their battery settings are under the app's own page.
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", context.packageName, null)))
        }
    }

    /** The maker's name and its dontkillmyapp.com page, for makers known to stop apps; null otherwise. */
    private fun brandPage(): Pair<String, String>? {
        val slug = when (Build.MANUFACTURER.lowercase()) {
            "xiaomi", "redmi", "poco" -> "xiaomi"
            "huawei", "honor" -> "huawei"
            "oppo" -> "oppo"
            "vivo" -> "vivo"
            "realme" -> "realme"
            "samsung" -> "samsung"
            "oneplus" -> "oneplus"
            else -> return null
        }
        return Build.MANUFACTURER.replaceFirstChar { it.uppercase() } to "https://dontkillmyapp.com/$slug"
    }
}
