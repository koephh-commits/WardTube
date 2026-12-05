// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.mwmods.wardtube.R

/**
 * The thin ring around the moon of the sleep timer's button (`view_sleep_button.xml`): a faint full circle, and over it an
 * arc that starts at the top and covers [fraction] of the circle. It is the time that is left, so the arc gets shorter as
 * the timer runs down. [SleepTimerButton] sets [fraction] every second from [com.mwmods.wardtube.player.SleepTimer.fractionLeft].
 * The sleep timer's dialog draws a bigger one with its own colors and a bolder line ([thicknessDp], [trackColor], [arcColor]),
 * since the button's pale track is made for the dark bar.
 */
class SleepRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var stroke = 2f * resources.displayMetrics.density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        color = TRACK_COLOR
    }

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        strokeCap = Paint.Cap.ROUND
        color = ContextCompat.getColor(context, R.color.sleepActive)
    }

    private val box = RectF()

    /** The line's width in dp (the button's ring is 2). */
    var thicknessDp: Float = 2f
        set(value) {
            field = value
            stroke = value * resources.displayMetrics.density
            trackPaint.strokeWidth = stroke
            arcPaint.strokeWidth = stroke
            invalidate()
        }

    /** The color of the empty part of the ring. */
    var trackColor: Int = TRACK_COLOR
        set(value) {
            field = value
            trackPaint.color = value
            invalidate()
        }

    /** The color of the arc, the time that is left. */
    var arcColor: Int = ContextCompat.getColor(context, R.color.sleepActive)
        set(value) {
            field = value
            arcPaint.color = value
            invalidate()
        }

    /** How much of the circle the arc covers, 0 (none) to 1 (all of it). */
    var fraction: Float = 0f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (clamped == field) return
            field = clamped
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val half = stroke / 2f
        box.set(
            paddingLeft + half,
            paddingTop + half,
            width - paddingRight - half,
            height - paddingBottom - half,
        )
        canvas.drawOval(box, trackPaint)
        if (fraction > 0f) canvas.drawArc(box, -90f, 360f * fraction, false, arcPaint)
    }

    private companion object {
        /** A white that is mostly see-through: the empty part of the ring on the dark bar. */
        const val TRACK_COLOR = 0x33FFFFFF
    }
}
