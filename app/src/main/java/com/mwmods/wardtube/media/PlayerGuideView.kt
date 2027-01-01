// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.media

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.View
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.mwmods.wardtube.R

/**
 * The guide to the player's gestures, drawn over the player the first time: up / down arrows at the two edges (brightness on
 * the left, volume on the right), a sideways arrow with a hand in the middle (the position), the X at the top right and a
 * line about the double tap. Everything is placed by the screen's sides, never by the reading direction, as the gestures are.
 */
class PlayerGuideView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE6FFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        textSize = 24f * density
    }

    private val hintPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 15f * density
    }

    private var hint: StaticLayout? = null

    /** The guide over YouTube's full-screen video: no sideways swipe there, so the middle shows the double tap's pause. */
    var overPage = false

    init {
        isClickable = true
        setBackgroundColor(0xB3000000.toInt())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val text = context.getString(R.string.playerGuideHint)
        val width = (w - 48f * density).toInt().coerceAtLeast(1)
        hint = StaticLayout.Builder.obtain(text, 0, text.length, hintPaint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .build()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val d = density
        val cx = w / 2f
        val cy = h / 2f

        // The two edges: how far up and down to swipe, with what it changes beside it.
        val left = 36f * d
        val right = w - left
        verticalArrow(canvas, left, h * 0.22f, h * 0.78f)
        verticalArrow(canvas, right, h * 0.22f, h * 0.78f)
        icon(canvas, R.drawable.ic_player_brightness, left + 44f * d, cy, 52f * d)
        icon(canvas, R.drawable.ic_player_volume, right - 44f * d, cy, 52f * d)

        // The middle: the position, or over YouTube's video the pause of a double tap.
        val y = cy + 38f * d
        if (overPage) {
            icon(canvas, R.drawable.ic_player_pause, cx, cy - 20f * d, 72f * d)
        } else {
            icon(canvas, R.drawable.ic_player_forward, cx, cy - 56f * d, 72f * d)
            canvas.drawText("2:05 / 10:35", cx, cy + 14f * d, timePaint)
            val half = minOf(w * 0.2f, 130f * d)
            canvas.drawLine(cx - half, y, cx + half, y, line)
            head(canvas, cx - half, y, 1f, 0f)
            head(canvas, cx + half, y, -1f, 0f)
            icon(canvas, R.drawable.ic_player_hand, cx, y + 34f * d, 58f * d)
        }

        icon(canvas, R.drawable.ic_close_24dp, w - 44f * d, 52f * d, 40f * d)

        hint?.let {
            canvas.save()
            canvas.translate(24f * d, minOf(y + 76f * d, h - it.height - 16f * d))
            it.draw(canvas)
            canvas.restore()
        }
    }

    private fun verticalArrow(canvas: Canvas, x: Float, top: Float, bottom: Float) {
        canvas.drawLine(x, top, x, bottom, line)
        head(canvas, x, top, 0f, 1f)
        head(canvas, x, bottom, 0f, -1f)
    }

    /** The two short strokes of an arrow's head at ([x], [y]); ([dx], [dy]) points from the head back along the arrow. */
    private fun head(canvas: Canvas, x: Float, y: Float, dx: Float, dy: Float) {
        val s = 11f * density
        canvas.drawLine(x, y, x + dx * s - dy * s * 0.7f, y + dy * s - dx * s * 0.7f, line)
        canvas.drawLine(x, y, x + dx * s + dy * s * 0.7f, y + dy * s + dx * s * 0.7f, line)
    }

    private fun icon(canvas: Canvas, @DrawableRes res: Int, x: Float, y: Float, size: Float) {
        val drawable = ContextCompat.getDrawable(context, res) ?: return
        val half = size / 2f
        drawable.setBounds((x - half).toInt(), (y - half).toInt(), (x + half).toInt(), (y + half).toInt())
        drawable.draw(canvas)
    }
}
