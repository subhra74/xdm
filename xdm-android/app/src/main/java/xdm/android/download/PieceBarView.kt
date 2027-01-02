// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import xdm.android.R
import xdm.manager.torrent.PieceBar
import xdm.manager.torrent.PieceMap

/**
 * A torrent's pieces as a bar, as the desktop's `PieceBarView`: libtorrent's piece bitfield squeezed into the bar's
 * width ([PieceBar.columns]), each column as dark as the share of its pieces downloaded; full once finished, empty
 * when unknown. Rounded ends like the segment bar.
 */
class PieceBarView(context: Context) : View(context) {
    var pieces: PieceMap? = null
        set(value) {
            field = value
            invalidate()
        }
    var complete = false
        set(value) {
            field = value
            invalidate()
        }

    private val trackColor = context.getColor(R.color.field_background)
    private val fillColor = context.getColor(R.color.accent)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bounds = RectF()
    private val clip = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height.toFloat()
        if (w <= 0 || h <= 0f) return
        bounds.set(0f, 0f, w.toFloat(), h)
        clip.reset()
        clip.addRoundRect(bounds, h / 2, h / 2, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        canvas.drawColor(trackColor)
        val p = pieces
        if (p == null) {
            if (complete) canvas.drawColor(fillColor)
        } else {
            val cols = PieceBar.columns(p, w)
            for (x in cols.indices) {
                val t = cols[x]
                if (t <= 0f) continue
                paint.color = blend(trackColor, fillColor, t)
                canvas.drawRect(x.toFloat(), 0f, x + 1f, h, paint)
            }
        }
        canvas.restore()
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(shift: Int) = (((a shr shift) and 0xff) + (((b shr shift) and 0xff) - ((a shr shift) and 0xff)) * t).toInt()
        return (0xff shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }
}
