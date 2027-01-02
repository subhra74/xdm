// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * A pill with a ring along its edge that empties as [fraction] goes from 1 to 0: the popup
 * badge's background, showing how long the held items stay before they're dropped.
 * The ring starts at the top centre and runs clockwise.
 */
internal class CountdownBadgeDrawable(fill: Int, track: Int, progress: Int, private val stroke: Float) : Drawable() {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        color = track
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        strokeCap = Paint.Cap.ROUND
        color = progress
    }
    private val outer = RectF()
    private val edge = RectF()
    private val outline = Path()
    private val arc = Path()
    private val measure = PathMeasure()
    private var length = 0f

    var fraction = 0f
        set(value) {
            val v = value.coerceIn(0f, 1f)
            if (v == field) return
            field = v
            invalidateSelf()
        }

    override fun onBoundsChange(bounds: Rect) {
        outer.set(bounds)
        edge.set(bounds)
        edge.inset(stroke / 2, stroke / 2)
        val r = minOf(edge.width(), edge.height()) / 2
        outline.reset()
        outline.moveTo(edge.centerX(), edge.top)
        outline.lineTo(edge.right - r, edge.top)
        outline.arcTo(edge.right - 2 * r, edge.top, edge.right, edge.bottom, -90f, 180f, false)
        outline.lineTo(edge.left + r, edge.bottom)
        outline.arcTo(edge.left, edge.top, edge.left + 2 * r, edge.bottom, 90f, 180f, false)
        outline.close()
        measure.setPath(outline, false)
        length = measure.length
    }

    override fun draw(canvas: Canvas) {
        val r = minOf(outer.width(), outer.height()) / 2
        canvas.drawRoundRect(outer, r, r, fillPaint)
        canvas.drawPath(outline, trackPaint)
        if (fraction <= 0f || length <= 0f) return
        arc.reset()
        measure.getSegment(0f, length * fraction, arc, true)
        canvas.drawPath(arc, progressPaint)
    }

    override fun setAlpha(alpha: Int) {
        listOf(fillPaint, trackPaint, progressPaint).forEach { it.alpha = alpha }
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        listOf(fillPaint, trackPaint, progressPaint).forEach { it.colorFilter = colorFilter }
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
