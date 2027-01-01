// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.media

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.DashPathEffect
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.View
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.mwmods.wardtube.R

/**
 * The guide to the player's gestures, drawn over the player. The screen is shown as the three parts the gestures see, with a
 * dashed line between them and words under each picture: brightness on the left, volume on the right, and in the middle the
 * double tap (pause / play) and the swipe down that leaves full screen. The sides also name their 10-second double tap.
 * Everything is placed by the screen's sides, never by the reading direction, as the gestures are.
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

    private val divider = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(8f * density, 8f * density), 0f)
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 13f * density
    }

    /** The guide over YouTube's full-screen video: no sideways swipe there. */
    var overPage = false

    init {
        isClickable = true
        setBackgroundColor(0xCC000000.toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val d = density
        val cx = w / 2f
        val third = w / 3f

        canvas.drawLine(third, h * 0.08f, third, h * 0.94f, divider)
        canvas.drawLine(third * 2f, h * 0.08f, third * 2f, h * 0.94f, divider)

        // The sides: how far up and down to swipe, with what it changes beside it.
        val edge = 20f * d
        val sideWidth = third - edge - 16f * d
        val leftMid = edge + 12f * d + sideWidth / 2f
        val rightMid = w - leftMid
        verticalArrow(canvas, edge, h * 0.22f, h * 0.78f)
        verticalArrow(canvas, w - edge, h * 0.22f, h * 0.78f)
        icon(canvas, R.drawable.ic_player_brightness, leftMid, h * 0.32f, 44f * d)
        icon(canvas, R.drawable.ic_player_volume, rightMid, h * 0.32f, 44f * d)
        words(canvas, R.string.guideBrightness, leftMid, h * 0.32f + 28f * d, sideWidth)
        words(canvas, R.string.guideVolume, rightMid, h * 0.32f + 28f * d, sideWidth)
        words(canvas, R.string.guideBack, leftMid, h * 0.66f, sideWidth)
        words(canvas, R.string.guideForward, rightMid, h * 0.66f, sideWidth)

        // The middle, from the top: the double tap, the sideways swipe (the Library's player only), the swipe down.
        val middleWidth = third - 12f * d
        icon(canvas, R.drawable.ic_player_play, cx - 20f * d, h * 0.18f, 36f * d)
        icon(canvas, R.drawable.ic_player_pause, cx + 20f * d, h * 0.18f, 36f * d)
        words(canvas, R.string.guidePause, cx, h * 0.18f + 22f * d, middleWidth)

        if (!overPage) {
            val y = h * 0.46f
            val half = minOf(third * 0.35f, 90f * d)
            canvas.drawLine(cx - half, y, cx + half, y, line)
            head(canvas, cx - half, y, 1f, 0f)
            head(canvas, cx + half, y, -1f, 0f)
            words(canvas, R.string.guideSeek, cx, y + 10f * d, middleWidth)
        }

        val from = h * 0.62f
        val to = h * 0.77f
        canvas.drawLine(cx, from, cx, to, line)
        head(canvas, cx, to, 0f, -1f)
        words(canvas, if (overPage) R.string.guideExit else R.string.guideExitVideo, cx, to + 8f * d, middleWidth)

        icon(canvas, R.drawable.ic_close_24dp, w - 44f * d, 44f * d, 36f * d)
    }

    /** [text], centred on [x], its top at [top], wrapped to [maxWidth]. */
    private fun words(canvas: Canvas, @StringRes text: Int, x: Float, top: Float, maxWidth: Float) {
        val value = context.getString(text)
        val width = maxWidth.toInt().coerceAtLeast(1)
        val layout = StaticLayout.Builder.obtain(value, 0, value.length, textPaint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .build()
        canvas.save()
        canvas.translate(x - width / 2f, minOf(top, height - layout.height - 4f * density))
        layout.draw(canvas)
        canvas.restore()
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
