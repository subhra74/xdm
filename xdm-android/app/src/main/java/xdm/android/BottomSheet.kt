// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android

import android.app.Dialog
import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * A sheet that slides up from the bottom of the screen, the way the video picker opens: a title, then
 * either menu rows ([item]) or free content ([add]), then optional buttons ([buttons]). Framework
 * `Dialog` only; the same window setup as the picker (bottom gravity, full width, the input method's
 * slide animation), and it resizes above the keyboard so text fields stay visible.
 */
class BottomSheet(context: Context, title: CharSequence?) : Dialog(context) {
    private val density = context.resources.displayMetrics.density
    private val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val buttonBar = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END
        visibility = View.GONE
        setPadding(dp(8), 0, dp(8), dp(4))
    }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(context.getColor(R.color.popup_background))
            setPadding(0, 0, 0, dp(8))
        }
        if (title != null) {
            root.addView(TextView(context).apply {
                text = title
                setTextColor(context.getColor(R.color.text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                paint.isFakeBoldText = true
                maxLines = 2
                setPadding(dp(16), dp(14), dp(16), dp(8))
            })
            root.addView(View(context).apply { setBackgroundColor(context.getColor(R.color.divider)) },
                ViewGroup.LayoutParams.MATCH_PARENT, 1)
        }
        // Long content (a big menu, a short screen) scrolls inside the sheet.
        root.addView(ScrollView(context).apply { addView(body) }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(buttonBar)
        setContentView(root)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(0))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setWindowAnimations(android.R.style.Animation_InputMethod)
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    private fun dp(v: Int) = (v * density).toInt()

    /** A menu row: tapping it closes the sheet, then runs [action]. */
    fun item(label: CharSequence, action: () -> Unit): BottomSheet {
        body.addView(TextView(context, null, 0, R.style.Xdm_MenuRow_Wrapping).apply {
            text = label
            isClickable = true
            setOnClickListener {
                dismiss()
                action()
            }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        return this
    }

    fun item(label: Int, action: () -> Unit) = item(context.getString(label), action)

    /** Free content, padded like the title. */
    fun add(view: View): BottomSheet {
        body.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
        })
        return this
    }

    /** Content that brings its own padding (full-width rows). */
    fun addFull(view: View): BottomSheet {
        body.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        return this
    }

    /** A paragraph of text under the title. */
    fun message(text: CharSequence): BottomSheet = add(TextView(context).apply {
        this.text = text
        setTextColor(context.getColor(R.color.text_primary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(0, dp(12), 0, dp(8))
    })

    /** One-of-many rows, the [checked] one ticked; tapping a row closes the sheet and reports it. */
    fun choices(labels: List<CharSequence>, checked: Int, onPick: (Int) -> Unit): BottomSheet {
        labels.forEachIndexed { i, label ->
            item(label) { onPick(i) }
            if (i == checked) tick(body.getChildAt(body.childCount - 1) as TextView, true)
        }
        return this
    }

    /** Rows that each switch on and off in place; [onToggle] hears every change. */
    fun toggles(labels: List<CharSequence>, checked: BooleanArray, onToggle: (Int, Boolean) -> Unit): BottomSheet {
        labels.forEachIndexed { i, label ->
            body.addView(TextView(context, null, 0, R.style.Xdm_MenuRow_Wrapping).apply {
                text = label
                isClickable = true
                tick(this, checked[i], showOff = true)
                setOnClickListener {
                    checked[i] = !checked[i]
                    tick(this, checked[i], showOff = true)
                    onToggle(i, checked[i])
                }
            }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        return this
    }

    private fun tick(row: TextView, on: Boolean, showOff: Boolean = false) {
        val icon = if (on) R.drawable.ic_check_on else if (showOff) R.drawable.ic_check_off else 0
        row.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, icon, 0)
    }

    /**
     * Buttons at the bottom right: [negative] closes the sheet; [positive] runs [onPositive], and the sheet
     * closes only when it returns true (so a form can keep itself open to show an error).
     */
    fun buttons(positive: Int, negative: Int? = android.R.string.cancel, onPositive: () -> Boolean): BottomSheet {
        if (negative != null) button(negative) { true }
        return button(positive, onPositive)
    }

    /** A button on the right, after any added before; the sheet closes when [action] returns true. */
    fun button(label: Int, action: () -> Boolean): BottomSheet {
        buttonView(label, action)
        return this
    }

    /** [button], returning the button itself so its label can change while the sheet is open. */
    fun buttonView(label: Int, action: () -> Boolean): Button {
        buttonBar.visibility = View.VISIBLE
        return textButton(label) { if (action()) dismiss() }.also { buttonBar.addView(it) }
    }

    /** A button on the left, apart from the others (a third choice such as "Add list"). */
    fun neutral(label: Int, action: () -> Boolean): BottomSheet {
        neutralView(label, action)
        return this
    }

    /** [neutral], returning the button itself so its label can change while the sheet is open. */
    fun neutralView(label: Int, action: () -> Boolean): Button {
        buttonBar.visibility = View.VISIBLE
        val button = textButton(label) { if (action()) dismiss() }
        buttonBar.addView(button, 0)
        buttonBar.addView(View(context), 1, LinearLayout.LayoutParams(0, 0, 1f))
        return button
    }

    private fun textButton(label: Int, onClick: () -> Unit) =
        Button(context, null, android.R.attr.borderlessButtonStyle).apply {
            setText(label)
            setTextColor(context.getColor(R.color.accent))
            setOnClickListener { onClick() }
        }
}
