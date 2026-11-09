// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import xdm.android.BottomSheet
import xdm.android.MainActivity
import xdm.android.R

/**
 * "Keep XDM running": battery optimisation can stop XDM with the screen off, and some phone makers add
 * their own app killers on top. This opens XDM's battery page (Android 12+) or the battery-optimisation
 * list, with numbered steps for what to tap there, so the user exempts XDM; asking with the direct
 * "allow" dialog would need a permission Play restricts. For makers known to kill apps it also links to
 * dontkillmyapp.com's page for them.
 */
object KeepRunning {
    fun allowed(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    /** [prompt]: the one-time offer when a download starts, with Not now. */
    fun show(activity: MainActivity, prompt: Boolean = false) {
        val sheet = BottomSheet(activity, activity.getString(if (prompt) R.string.keep_running_prompt_title else R.string.setting_keep_running))
        addInstructions(activity, sheet, heading = null)
        sheet.buttons(R.string.keep_running_open, if (prompt) R.string.action_not_now else android.R.string.cancel) {
            openSettings(activity)
            true
        }
        sheet.show()
    }

    /**
     * What to do on the screen [openSettings] opens, as the main content of a sheet: an optional [heading],
     * why it matters, numbered steps in large text, and the maker's tips page where there is one. Makes the
     * sheet tall; the caller adds the Open battery settings button.
     */
    fun addInstructions(activity: MainActivity, sheet: BottomSheet, heading: CharSequence?) {
        sheet.minHeight(0.5f)
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        if (heading != null) sheet.add(TextView(activity).apply {
            text = heading
            setTextColor(activity.getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = MEDIUM
            setPadding(0, dp(16), 0, 0)
        })
        sheet.add(TextView(activity).apply {
            text = activity.getString(R.string.keep_running_body)
            setTextColor(activity.getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(if (heading != null) 4 else 8), 0, dp(8))
        })
        steps().forEachIndexed { i, (step, note) ->
            sheet.add(stepRow(activity, i + 1, activity.getString(step), note?.let { activity.getString(it) }))
        }
        brandPage()?.let { (brand, url) ->
            sheet.item(activity.getString(R.string.keep_running_brand, brand)) { activity.openUrl(url) }
        }
    }

    /**
     * The steps on the screen [openSettings] opens, each with an optional smaller note. Android 15+ hides
     * Unrestricted behind the "Allow background usage" row, whose switch is already on (meaning Optimised);
     * 12–14 list Unrestricted on the app's battery page; older versions open the "Don't optimise" list,
     * which starts filtered to the apps not optimised.
     */
    private fun steps(): List<Pair<Int, Int?>> = when {
        Build.VERSION.SDK_INT >= 35 -> listOf(
            R.string.battery_step_background to R.string.battery_step_background_note,
            R.string.battery_step_unrestricted to null,
        )
        Build.VERSION.SDK_INT >= 31 -> listOf(R.string.battery_step_unrestricted to null)
        else -> listOf(
            R.string.battery_step_all_apps to null,
            R.string.battery_step_dont_optimise to null,
        )
    }

    /** A step: its [number] in an accent circle, the [step] in large text, an optional [note] under it. */
    private fun stepRow(context: Context, number: Int, step: String, note: String?): View {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(10))
            addView(TextView(context).apply {
                text = number.toString()
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = MEDIUM
                setTextColor(context.getColor(R.color.fab_icon))
                setBackgroundResource(R.drawable.row_icon_bg)
                backgroundTintList = context.getColorStateList(R.color.accent)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(30), dp(30)).apply { topMargin = dp(1) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = step
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    setTextColor(context.getColor(R.color.text_primary))
                })
                if (note != null) addView(TextView(context).apply {
                    text = note
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(context.getColor(R.color.text_secondary))
                    setPadding(0, dp(2), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(14) })
        }
    }

    private val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    /**
     * Offers [show] once, the first time a download runs while XDM is still optimised. Main thread.
     */
    fun promptOnce(activity: MainActivity) {
        val settings = xdm.android.download.Downloads.instance.settings
        if (settings.keepRunningPrompted || allowed(activity)) return
        settings.keepRunningPrompted = true
        show(activity, prompt = true)
    }

    /**
     * Android 12+ has a battery page per app (Optimised / Unrestricted, behind "Allow background usage" on
     * newer versions), and from 14 the list screen below is a plain app list with no "Don't optimise"
     * filter, so open XDM's own page there. Its action has no public constant but the screen is exported.
     * Falls back to the list, then to the app's details page where makers removed both.
     */
    fun openSettings(context: Context) {
        val pkg = android.net.Uri.fromParts("package", context.packageName, null)
        val intents = buildList {
            if (Build.VERSION.SDK_INT >= 31) add(Intent(ACTION_APP_BATTERY_DETAIL, pkg))
            add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
        }
        for (intent in intents) {
            try {
                context.startActivity(intent)
                return
            } catch (e: ActivityNotFoundException) {
            } catch (e: SecurityException) {
            }
        }
    }

    private const val ACTION_APP_BATTERY_DETAIL = "android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL"

    /** The maker's name and its dontkillmyapp.com page, for makers known to stop apps; null otherwise. */
    fun brandPage(): Pair<String, String>? {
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
