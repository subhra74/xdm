// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android

import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.widget.TextView

/**
 * Menu rows with a checkbox at the end. The Material box has two colours of its own (the accent fill and
 * the mark on it), so it can't go through the row's `drawableTint`, which paints a drawable in one colour:
 * the row's tint is dropped. Dropping it clears every compound drawable's tint, the start icon's too, so
 * that icon gets the row-icon colour as a colour filter, which the tint reset leaves alone.
 */
object Checks {
    fun bind(row: TextView, icon: Int, on: Boolean) {
        val context = row.context
        val start = if (icon == 0) null else context.getDrawable(icon)?.mutate()?.apply {
            colorFilter = PorterDuffColorFilter(context.getColor(R.color.text_secondary), PorterDuff.Mode.SRC_IN)
        }
        row.compoundDrawableTintList = null
        row.setCompoundDrawablesRelativeWithIntrinsicBounds(start, null, context.getDrawable(if (on) R.drawable.ic_check_on else R.drawable.ic_check_off), null)
    }
}
