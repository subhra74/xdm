// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import xdm.android.R
import kotlin.math.abs

/**
 * The tab switcher: a grid of cards over the whole window, each with the tab's title and a picture
 * of its page ([TabThumbnails]). Tap a card to show it, swipe it sideways or tap ✕ to close it.
 * Back, Home, New tab and Incognito sit at the bottom.
 */
internal class TabSwitcher(
    private val activity: Activity,
    private val parent: FrameLayout,
    private val tabs: TabManager,
    private val actions: Actions,
) {
    interface Actions {
        fun goBack()
        fun goHome()
        fun newTab(incognito: Boolean)
    }

    private val content = LayoutInflater.from(activity).inflate(R.layout.tab_switcher, parent, false)
    private val grid = content.findViewById<GridView>(R.id.tab_grid)
    private val label = content.findViewById<TextView>(R.id.tab_list_label)
    private val back = content.findViewById<TextView>(R.id.action_back)
    private val adapter = Adapter()

    init {
        // Each action runs before the switcher closes: a tab change while it still covers the page
        // must not take a picture of the switcher as the old tab's.
        grid.adapter = adapter
        content.findViewById<View>(R.id.switcher_done).setOnClickListener { dismiss() }
        back.setOnClickListener {
            actions.goBack()
            dismiss()
        }
        content.findViewById<View>(R.id.action_home).setOnClickListener {
            actions.goHome()
            dismiss()
        }
        content.findViewById<View>(R.id.action_new_tab).setOnClickListener {
            actions.newTab(incognito = false)
            dismiss()
        }
        content.findViewById<View>(R.id.action_incognito).setOnClickListener {
            actions.newTab(incognito = true)
            dismiss()
        }
        content.findViewById<View>(R.id.close_all_tabs).setOnClickListener {
            tabs.closeAll()
            dismiss()
        }
        tabs.thumbnails.onChanged = { id -> if (isShowing) refreshCard(id) }
    }

    val isShowing: Boolean get() = content.parent != null

    fun show() {
        applySizing()
        refresh()
        if (!isShowing) {
            parent.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            content.alpha = 0f
            content.animate().alpha(1f).setDuration(150).start()
        }
        grid.setSelection(tabs.tabs.indexOf(tabs.current).coerceAtLeast(0))
    }

    fun dismiss() {
        if (!isShowing) return
        content.animate().cancel()
        parent.removeView(content)
    }

    /** Re-reads the tabs, for example after one was closed. */
    fun refresh() {
        back.isEnabled = tabs.current.canGoBack
        back.alpha = if (back.isEnabled) 1f else 0.38f
        label.text = activity.resources.getQuantityString(R.plurals.tab_count, tabs.tabs.size, tabs.tabs.size)
        adapter.notifyDataSetChanged()
    }

    /** Columns follow the window width (rotation, split screen). */
    fun applySizing() {
        grid.numColumns = activity.resources.getInteger(R.integer.tab_columns)
    }

    private fun refreshCard(tabId: Long) {
        val first = grid.firstVisiblePosition
        for (i in 0 until grid.childCount) {
            val position = first + i
            if (position < tabs.tabs.size && tabs.tabs[position].id == tabId) bindThumb(grid.getChildAt(i), tabs.tabs[position])
        }
    }

    private fun bindThumb(card: View, tab: BrowserTab) {
        val thumb = card.findViewById<ThumbView>(R.id.tab_thumb)
        val bitmap = if (tab.showingHome) null else tabs.thumbnails.get(tab)
        thumb.setThumb(bitmap, if (tab.incognito) R.drawable.ic_incognito else R.drawable.ic_globe)
    }

    private fun close(tab: BrowserTab) {
        tabs.close(tab)
        if (isShowing) refresh()
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = tabs.tabs.size

        override fun getItem(position: Int) = tabs.tabs[position]

        override fun getItemId(position: Int) = tabs.tabs[position].id

        override fun hasStableIds() = true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val card = (convertView ?: LayoutInflater.from(activity).inflate(R.layout.tab_card, parent, false)) as SwipeCard
            val tab = tabs.tabs[position]
            card.reset()
            card.isActivated = tab === tabs.current
            card.contentDescription = tabTitle(activity, tab)
            card.findViewById<ImageView>(R.id.tab_icon).setImageResource(if (tab.incognito) R.drawable.ic_incognito else R.drawable.ic_globe)
            card.findViewById<TextView>(R.id.tab_title).text = tabTitle(activity, tab)
            card.findViewById<ImageButton>(R.id.tab_close).setOnClickListener { close(tab) }
            card.setOnClickListener {
                tabs.select(tab)
                dismiss()
            }
            card.onDismiss = { close(tab) }
            bindThumb(card, tab)
            return card
        }
    }
}

/**
 * A switcher card that can be swiped sideways to close. It takes the touch itself (the grid only
 * scrolls), so a tap is its own click; a horizontal drag stops the grid from stealing it.
 */
class SwipeCard @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
    var onDismiss: (() -> Unit)? = null

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    init {
        clipToOutline = true
        isClickable = true
    }

    /** Puts a recycled card back in place. */
    fun reset() {
        animate().cancel()
        translationX = 0f
        alpha = 1f
        dragging = false
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> if (startDrag(ev)) return true
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                dragging = false
                return super.onTouchEvent(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && startDrag(ev)) {
                    // Drop the pressed state so the drag doesn't end in a click.
                    cancelPress(ev)
                }
                if (dragging) {
                    val dx = ev.rawX - downX
                    translationX = dx
                    alpha = (1f - abs(dx) / width).coerceIn(0.2f, 1f)
                    return true
                }
            }
            MotionEvent.ACTION_UP -> if (dragging) {
                dragging = false
                val dx = ev.rawX - downX
                if (abs(dx) > width / 3f) fling(dx) else settle()
                return true
            }
            MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                settle()
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun startDrag(ev: MotionEvent): Boolean {
        val dx = ev.rawX - downX
        val dy = ev.rawY - downY
        if (abs(dx) > slop && abs(dx) > abs(dy) * 1.5f) {
            dragging = true
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
        return false
    }

    private fun cancelPress(ev: MotionEvent) {
        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
        super.onTouchEvent(cancel)
        cancel.recycle()
    }

    private fun settle() = animate().translationX(0f).alpha(1f).setDuration(150).setListener(null).start()

    private fun fling(dx: Float) {
        animate().translationX(if (dx > 0) width.toFloat() else -width.toFloat()).alpha(0f).setDuration(150)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    animate().setListener(null)
                    onDismiss?.invoke()
                }
            }).start()
    }
}

/**
 * A tab's picture, as tall as [TabThumbnails.RATIO] times its width, filled from the top of the
 * page (a short landscape picture keeps its top and leaves the rest blank). Without a picture it
 * shows [placeholder] in the middle.
 */
class ThumbView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ImageView(context, attrs) {
    private var hasThumb = false

    fun setThumb(bitmap: Bitmap?, placeholder: Int) {
        hasThumb = bitmap != null
        if (bitmap != null) {
            imageTintList = null
            scaleType = ScaleType.MATRIX
            setImageBitmap(bitmap)
            updateMatrix()
        } else {
            scaleType = ScaleType.CENTER
            imageTintList = context.getColorStateList(R.color.text_hint)
            setImageResource(placeholder)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(width, (width * TabThumbnails.RATIO).toInt())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateMatrix()
    }

    private fun updateMatrix() {
        val d = drawable ?: return
        if (!hasThumb || width == 0 || d.intrinsicWidth <= 0) return
        val scale = width.toFloat() / d.intrinsicWidth
        imageMatrix = Matrix().apply { setScale(scale, scale) }
    }
}
