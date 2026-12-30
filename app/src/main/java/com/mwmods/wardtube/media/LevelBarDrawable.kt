// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.media

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable

/** The small slider under the number of a brightness / volume swipe: a line, the filled part and a dot at [level] (0..1). */
class LevelBarDrawable(private val level: Float, private val density: Float) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 3f * density
    }

    override fun getIntrinsicWidth() = (112 * density).toInt()

    override fun getIntrinsicHeight() = (14 * density).toInt()

    override fun draw(canvas: Canvas) {
        val radius = 6f * density
        val from = bounds.left + radius
        val to = bounds.right - radius
        val y = bounds.exactCenterY()
        val x = from + (to - from) * level.coerceIn(0f, 1f)
        paint.color = 0x66FFFFFF
        canvas.drawLine(from, y, to, y, paint)
        paint.color = -1
        canvas.drawLine(from, y, x, y, paint)
        canvas.drawCircle(x, y, radius, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
