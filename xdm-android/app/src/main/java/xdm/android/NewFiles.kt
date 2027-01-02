// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android

import android.content.Context
import xdm.manager.RecordStatus

/**
 * The Finished badge: files finished since the Finished tab was last shown. Kept as the set of finished
 * ids already seen, so files that finish while no screen is open count too. Main thread.
 */
object NewFiles {
    private const val KEY = "seen_finished"

    private fun prefs(context: Context) = context.getSharedPreferences("lists", Context.MODE_PRIVATE)

    private fun finishedIds(): Set<String> =
        AppServices.downloads.store.filter { it.status == RecordStatus.FINISHED }.mapTo(HashSet()) { it.id.toString() }

    /** On the first run everything already finished counts as seen. */
    fun init(context: Context) {
        if (!prefs(context).contains(KEY)) markAllSeen(context)
    }

    fun count(context: Context): Int {
        val seen = prefs(context).getStringSet(KEY, emptySet())!!
        return finishedIds().count { it !in seen }
    }

    /** Also drops deleted downloads from the set. */
    fun markAllSeen(context: Context) {
        val ids = finishedIds()
        if (prefs(context).getStringSet(KEY, null) != ids) prefs(context).edit().putStringSet(KEY, ids).apply()
    }
}
