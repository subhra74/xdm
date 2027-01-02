// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import xdm.android.download.AndroidSettings

/**
 * The theme picked in Settings. "System default" leaves the activity alone (on Android 9 and older that is
 * light, since those have no system dark mode); Light and Dark override the night bit of its
 * configuration, so the `values-night` resources follow on every version.
 */
object Themes {
    /** From the activity's `attachBaseContext`, after `super`, before anything reads its resources. */
    fun apply(activity: Activity, base: Context) {
        val night = when (AndroidSettings.theme(base)) {
            AndroidSettings.THEME_LIGHT -> Configuration.UI_MODE_NIGHT_NO
            AndroidSettings.THEME_DARK -> Configuration.UI_MODE_NIGHT_YES
            else -> return
        }
        val uiMode = base.resources.configuration.uiMode
        activity.applyOverrideConfiguration(Configuration().apply {
            this.uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
        })
    }
}
