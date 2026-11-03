// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import xdm.android.R
import kotlin.math.ceil

/**
 * The desktop's segment panel as a row bar: each connection's part of the file, filled as far as it has
 * downloaded, so splits and slow connections are visible. Without segment data (a paused download after a
 * restart, a stream that hasn't started) it fills to the overall [progress]; [indeterminate] shows a
 * moving block while the size is unknown.
 */
class SegmentBar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.field_background) }
    private val fill = Paint().apply { color = context.getColor(R.color.accent) }
    private val clip = Path()
    private val bounds = RectF()

    /** Start, length, downloaded per segment, flattened; empty for none. */
    private var segments = LongArray(0)
    private var progress = 0
    private var indeterminate = false
    private var phase = 0f

    /** [failed] fills in the danger colour, so a failed download's parts stand out from paused ones. */
    fun set(segments: LongArray?, progress: Int, indeterminate: Boolean, active: Boolean, failed: Boolean = false) {
        this.segments = segments ?: LongArray(0)
        this.progress = progress.coerceIn(0, 100)
        this.indeterminate = indeterminate
        fill.color = context.getColor(if (failed) R.color.danger else if (active) R.color.accent else R.color.text_hint)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        bounds.set(0f, 0f, w.toFloat(), h.toFloat())
        clip.reset()
        clip.addRoundRect(bounds, h / 2f, h / 2f, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.save()
        canvas.clipPath(clip)
        canvas.drawRect(bounds, track)
        when {
            indeterminate -> {
                val block = w / 4
                val x = phase * (w + block) - block
                canvas.drawRect(x, 0f, x + block, h, fill)
                phase = (phase + 0.02f) % 1f
                postInvalidateOnAnimation()
            }
            segments.isNotEmpty() -> drawSegments(canvas, w, h)
            else -> canvas.drawRect(0f, 0f, w * progress / 100f, h, fill)
        }
        canvas.restore()
    }

    /**
     * Pixel edges come from absolute offsets so neighbouring segments meet without gaps; an untouched
     * segment draws nothing (a stream has hundreds of them), as on the desktop.
     */
    private fun drawSegments(canvas: Canvas, w: Float, h: Float) {
        var total = 0L
        for (i in segments.indices step 3) total += segments[i + 1]
        if (total <= 0) return
        val r = w / total
        for (i in segments.indices step 3) {
            val downloaded = segments[i + 2].coerceAtMost(segments[i + 1])
            if (downloaded <= 0) continue
            val x0 = (segments[i] * r).toInt().toFloat()
            val x1 = ceil((segments[i] + downloaded) * r)
            canvas.drawRect(x0, 0f, maxOf(x0 + 1, x1), h, fill)
        }
    }
}
