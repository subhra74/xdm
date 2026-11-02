// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android

import android.view.View
import android.view.ViewGroup
import kotlin.math.abs

/**
 * Slides the browser toolbar and the tab bar away while the page scrolls down, on screens where
 * the `hide_bars_on_scroll` resource says so (short phones, landscape), and back on scroll up.
 *
 * The page area is resized once per hide or show, never during the slide: on hide it grows to
 * the full height first (translated so nothing moves) and then slides up with the bars; on show
 * it slides down and shrinks back when the bars are in place. That keeps the WebView from
 * re-laying out the page on every frame.
 */
class BarsController(
    private val toolbar: View,
    private val tabBar: View,
    private val webArea: View,
    private val content: View,
) {
    private var hidden = false
    private var travel = 0
    private var allowed = false
    private var toolbarHeight = 0
    private var tabBarHeight = 0
    private val threshold = (24 * toolbar.resources.displayMetrics.density).toInt()

    /** Re-reads the sizes and whether hiding applies; call after a configuration change. */
    fun applySizing() {
        val res = toolbar.resources
        toolbarHeight = res.getDimensionPixelSize(R.dimen.toolbar_height)
        tabBarHeight = res.getDimensionPixelSize(R.dimen.tab_bar_height)
        toolbar.layoutParams = toolbar.layoutParams.apply { height = toolbarHeight }
        tabBar.layoutParams = tabBar.layoutParams.apply { height = tabBarHeight }
        allowed = res.getBoolean(R.bool.hide_bars_on_scroll)
        show(animate = false)
    }

    /** False while something needs the bars (another tab, fullscreen video, find in page). */
    var enabled = true
        set(value) {
            field = value
            if (!value) show(animate = false)
        }

    fun onScroll(dy: Int, scrollY: Int) {
        if (!allowed || !enabled) return
        if (scrollY <= 0) {
            show()
            return
        }
        travel = if ((dy > 0) == (travel > 0)) travel + dy else dy
        if (abs(travel) < threshold) return
        if (travel > 0 && scrollY > toolbarHeight) hide() else if (travel < 0) show()
    }

    fun hide() {
        if (hidden || !allowed || !enabled) return
        hidden = true
        travel = 0
        setMargins(0, 0)
        webArea.translationY = toolbarHeight.toFloat()
        toolbar.animate().translationY(-toolbarHeight.toFloat()).setDuration(DURATION).start()
        tabBar.animate().translationY(tabBarHeight.toFloat()).setDuration(DURATION).start()
        webArea.animate().translationY(0f).setDuration(DURATION).start()
    }

    fun show(animate: Boolean = true) {
        travel = 0
        if (!hidden) {
            if (!animate) setMargins(toolbarHeight, tabBarHeight)
            return
        }
        hidden = false
        if (!animate) {
            listOf(toolbar, tabBar, webArea).forEach { it.animate().cancel(); it.translationY = 0f }
            setMargins(toolbarHeight, tabBarHeight)
            return
        }
        toolbar.animate().translationY(0f).setDuration(DURATION).start()
        tabBar.animate().translationY(0f).setDuration(DURATION).start()
        webArea.animate().translationY(toolbarHeight.toFloat()).setDuration(DURATION).withEndAction {
            if (!hidden) {
                webArea.translationY = 0f
                setMargins(toolbarHeight, tabBarHeight)
            }
        }.start()
    }

    private fun setMargins(top: Int, bottom: Int) {
        (webArea.layoutParams as ViewGroup.MarginLayoutParams).let {
            if (it.topMargin != top) {
                it.topMargin = top
                webArea.layoutParams = it
            }
        }
        (content.layoutParams as ViewGroup.MarginLayoutParams).let {
            if (it.bottomMargin != bottom) {
                it.bottomMargin = bottom
                content.layoutParams = it
            }
        }
    }

    private companion object {
        const val DURATION = 180L
    }
}
