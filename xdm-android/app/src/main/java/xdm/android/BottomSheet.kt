// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android

import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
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
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        visibility = View.GONE
        setPadding(dp(16), dp(8), dp(16), dp(8))
    }

    /** The space that keeps the [neutral] button on the left, apart from the others. */
    private var neutralSpacer: View? = null

    /** The buttons on the right, in order; the last filled one is the main action. */
    private val rightButtons = mutableListOf<Button>()

    private val root: LinearLayout

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.sheet_bg)
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(handle(context))
        if (title != null) {
            root.addView(TextView(context).apply {
                text = title
                setTextColor(context.getColor(R.color.text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = MEDIUM
                maxLines = 2
                setPadding(dp(16), dp(8), dp(16), dp(8))
            })
        }
        // Long content (a big menu, a short screen) scrolls inside the sheet.
        // Weighted so that a [minHeight] sheet puts its spare room under the content, keeping the buttons at the bottom.
        root.addView(ScrollView(context).apply { addView(body) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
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

    companion object {
        private val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

        /** A text field for a sheet's content: outlined and rounded, the outline in the accent while focused. */
        fun textField(context: Context): EditText = EditText(context).apply {
            val density = context.resources.displayMetrics.density
            setBackgroundResource(R.drawable.field_outline)
            setPadding((14 * density).toInt(), (12 * density).toInt(), (14 * density).toInt(), (12 * density).toInt())
            minHeight = (48 * density).toInt()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        }

        /** The drag handle at the top of a sheet; the video picker draws the same one in its layout. */
        private fun handle(context: Context): View = View(context).apply {
            setBackgroundResource(R.drawable.sheet_handle)
            val density = context.resources.displayMetrics.density
            layoutParams = LinearLayout.LayoutParams((32 * density).toInt(), (4 * density).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = (12 * density).toInt()
                bottomMargin = (8 * density).toInt()
            }
        }
    }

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

    /** A small heading over a group of [option] rows. */
    fun section(label: CharSequence): BottomSheet {
        body.addView(TextView(context).apply {
            text = label
            setTextColor(context.getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = MEDIUM
            setPadding(dp(16), dp(12), dp(16), dp(4))
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        return this
    }

    /** A hairline between groups of rows. */
    fun divider(): BottomSheet {
        body.addView(View(context).apply { setBackgroundColor(context.getColor(R.color.divider)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
                topMargin = dp(6)
                bottomMargin = dp(6)
            })
        return this
    }

    /**
     * A row with [icon] in a circle, [title] and an optional second line. A [selected] row is shaded and
     * ticked; an [action] row (a choice that opens something else) has an outlined circle and an accent
     * title. Tapping it closes the sheet, then runs [onPick].
     */
    fun option(
        icon: Int, title: CharSequence, subtitle: CharSequence?, selected: Boolean = false, action: Boolean = false,
        onPick: () -> Unit,
    ): BottomSheet {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(8), dp(6), dp(12), dp(6))
            setBackgroundResource(if (selected) R.drawable.option_selected_bg else R.drawable.option_bg)
            isClickable = true
            setOnClickListener {
                dismiss()
                onPick()
            }
        }
        row.addView(ImageView(context).apply {
            setImageResource(icon)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            when {
                action -> setBackgroundResource(R.drawable.option_icon_outline)
                else -> {
                    setBackgroundResource(R.drawable.row_icon_bg)
                    backgroundTintList = context.getColorStateList(if (selected) R.color.accent else R.color.field_background)
                }
            }
            imageTintList = context.getColorStateList(
                when {
                    selected -> R.color.fab_icon
                    action -> R.color.accent
                    else -> R.color.text_secondary
                }
            )
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, dp(36), dp(36))
        row.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(context.getColor(if (selected || action) R.color.accent else R.color.text_primary))
                if (selected || action) typeface = MEDIUM
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            })
            if (subtitle != null) addView(TextView(context).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(context.getColor(R.color.text_secondary))
                // Plain rows show paths and names: one line, cut in the middle. An action row's second line is
                // an instruction (e.g. which Settings control to use), so it wraps.
                if (!action) {
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                }
            })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(14) })
        if (selected) row.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_check)
            imageTintList = context.getColorStateList(R.color.accent)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, dp(22), dp(22))
        body.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
        })
        return this
    }

    /** At least [fraction] of the screen's height, for a sheet whose content is the point rather than a menu. */
    fun minHeight(fraction: Float): BottomSheet {
        root.minimumHeight = (context.resources.displayMetrics.heightPixels * fraction).toInt()
        return this
    }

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
            if (i == checked) (body.getChildAt(body.childCount - 1) as TextView).apply {
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_check, 0)
                compoundDrawableTintList = context.getColorStateList(R.color.accent)
                setTextColor(context.getColor(R.color.accent))
            }
        }
        return this
    }

    /** Rows that each switch on and off in place; [onToggle] hears every change. */
    fun toggles(labels: List<CharSequence>, checked: BooleanArray, onToggle: (Int, Boolean) -> Unit): BottomSheet {
        labels.forEachIndexed { i, label ->
            body.addView(TextView(context, null, 0, R.style.Xdm_MenuRow_Wrapping).apply {
                text = label
                isClickable = true
                Checks.bind(this, 0, checked[i])
                setOnClickListener {
                    checked[i] = !checked[i]
                    Checks.bind(this, 0, checked[i])
                    onToggle(i, checked[i])
                }
            }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        return this
    }

    /**
     * Buttons at the bottom right: [negative] closes the sheet; [positive] runs [onPositive], and the sheet
     * closes only when it returns true (so a form can keep itself open to show an error).
     */
    fun buttons(positive: Int, negative: Int? = android.R.string.cancel, onPositive: () -> Boolean): BottomSheet {
        if (negative != null) button(negative) { true }
        return button(positive, action = onPositive)
    }

    /**
     * A button on the right, after any added before; the sheet closes when [action] returns true. A [filled]
     * button is the main action and turns the one before it outlined; [filled] false keeps it outlined even
     * when it is the only one (a dismissal such as Not now).
     */
    fun button(label: Int, filled: Boolean = true, action: () -> Boolean): BottomSheet {
        buttonView(label, filled, action)
        return this
    }

    /** [button], returning the button itself so its label can change while the sheet is open. */
    fun buttonView(label: Int, filled: Boolean = true, action: () -> Boolean): Button {
        buttonBar.visibility = View.VISIBLE
        return textButton(label) { if (action()) dismiss() }.also {
            buttonBar.addView(it, buttonParams())
            if (filled) rightButtons.lastOrNull()?.let { previous -> style(previous, filled = false) }
            rightButtons.add(it)
            style(it, filled)
        }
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
        buttonBar.addView(button, 0, buttonParams(start = 0))
        neutralSpacer = View(context).also { buttonBar.addView(it, 1, LinearLayout.LayoutParams(0, 0, 1f)) }
        return button
    }

    /**
     * An icon-only button at the far left of the button row, before a [neutral] one; the sheet closes when
     * [action] returns true. [description] is read out and shown on a long press.
     */
    fun leadingIconView(icon: Int, description: CharSequence, action: () -> Boolean): ImageButton {
        buttonBar.visibility = View.VISIBLE
        val size = context.resources.getDimensionPixelSize(R.dimen.toolbar_button)
        return ImageButton(context, null, 0, R.style.Xdm_ToolbarButton).apply {
            setImageResource(icon)
            imageTintList = context.getColorStateList(R.color.accent)
            contentDescription = description
            if (android.os.Build.VERSION.SDK_INT >= 26) tooltipText = description
            setOnClickListener { if (action()) dismiss() }
        }.also { buttonBar.addView(it, 0, LinearLayout.LayoutParams(size, size).apply { marginStart = -dp(8) }) }
    }

    /** False puts the [neutral] button on the right with the others, first in the row. */
    fun setNeutralApart(apart: Boolean) {
        val spacer = neutralSpacer ?: return
        spacer.visibility = if (apart) View.VISIBLE else View.GONE
    }

    /** A Material-style button: sentence case, medium weight, a 40dp pill; outlined until [style]d. */
    private fun textButton(label: Int, onClick: () -> Unit) =
        Button(context, null, 0, 0).apply {
            setText(label)
            isAllCaps = false
            typeface = MEDIUM
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            minWidth = 0
            minimumWidth = 0
            stateListAnimator = null
            style(this, filled = false)
            setOnClickListener { onClick() }
        }

    /** The main action is filled; the others are outlined pills. */
    private fun style(button: Button, filled: Boolean) {
        button.setBackgroundResource(if (filled) R.drawable.button_filled_bg else R.drawable.button_outlined_bg)
        button.setTextColor(context.getColor(if (filled) R.color.fab_icon else R.color.accent))
        val side = dp(if (filled) 24 else 16)
        button.setPadding(side, 0, side, 0)
    }

    private fun buttonParams(start: Int = 8) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginStart = dp(start) }
}
