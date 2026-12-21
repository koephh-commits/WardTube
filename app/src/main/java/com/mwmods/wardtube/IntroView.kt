package com.mwmods.wardtube

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import kotlin.math.pow
import kotlin.random.Random

/** The opening animation: the app icon arrives as scattered bricks that click together, then the app shows. */
@SuppressLint("ViewConstructor")
class IntroView private constructor(activity: Activity) : View(activity) {

    private class Brick(
        val src: Rect, val col: Int, val row: Int, val solid: Boolean,
        val fromX: Float, val fromY: Float, val spin: Float, val delay: Float,
    )

    private val size = (168 * resources.displayMetrics.density).toInt()
    private val icon = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
        val d = ContextCompat.getDrawable(activity, R.mipmap.ic_launcher)!!
        d.setBounds(0, 0, size, size)
        d.draw(Canvas(it))
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val stud = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dst = RectF()
    private var bricks = emptyList<Brick>()
    private var time = 0f // 0..1 over the whole assembly

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1500
        interpolator = LinearInterpolator()
        addUpdateListener { time = it.animatedValue as Float; invalidate() }
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) = leave()
        })
    }

    init {
        setBackgroundColor(ContextCompat.getColor(activity, R.color.splashBg))
        isClickable = true // touches must not reach the app under the intro
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w == 0 || h == 0 || bricks.isNotEmpty()) return
        val list = ArrayList<Brick>()
        for (row in 0 until GRID) for (col in 0 until GRID) {
            val src = Rect(col * size / GRID, row * size / GRID, (col + 1) * size / GRID, (row + 1) * size / GRID)
            // Look at a few points: empty bricks are dropped, and only full ones get a stud.
            val alphas = listOf(0.2f, 0.5f, 0.8f).flatMap { fx ->
                listOf(0.2f, 0.5f, 0.8f).map { fy ->
                    Color.alpha(icon.getPixel(src.left + (src.width() * fx).toInt(), src.top + (src.height() * fy).toInt()))
                }
            }
            if (alphas.all { it == 0 }) continue
            list.add(
                Brick(
                    src, col, row, alphas.all { it > 200 },
                    fromX = Random.nextFloat() * (w - src.width()),
                    fromY = Random.nextFloat() * (h - src.height()),
                    spin = Random.nextFloat() * 360f - 180f,
                    // Built from the bottom up, like real bricks.
                    delay = (GRID - 1 - row) * 0.07f + Random.nextFloat() * 0.1f,
                )
            )
        }
        bricks = list
        animator.start()
    }

    override fun onDraw(canvas: Canvas) {
        val left = (width - size) / 2f
        val top = (height - size) / 2f
        if (time >= 1f) { // the finished icon, drawn whole so no seams show
            canvas.drawBitmap(icon, left, top, null)
            return
        }
        for (b in bricks) {
            val t = ((time - b.delay) / (1f - MAX_DELAY)).coerceIn(0f, 1f)
            val u = t - 1f
            val move = 1f + 2.4f * u.pow(3) + 1.4f * u.pow(2) // goes a little past, then clicks back
            val loose = (1f - t).coerceIn(0f, 1f)
            val x = b.fromX + (left + b.src.left - b.fromX) * move
            val y = b.fromY + (top + b.src.top - b.fromY) * move
            val gap = b.src.width() * 0.06f * loose
            dst.set(x + gap, y + gap, x + b.src.width() - gap, y + b.src.height() - gap)
            canvas.save()
            canvas.rotate(b.spin * loose, dst.centerX(), dst.centerY())
            paint.alpha = (255 * (time * 6f).coerceAtMost(1f)).toInt()
            canvas.drawBitmap(icon, b.src, dst, paint)
            if (b.solid && loose > 0f) {
                val radius = dst.width() * 0.28f
                stud.color = Color.argb((60 * loose).toInt(), 0, 0, 0)
                canvas.drawCircle(dst.centerX(), dst.centerY() + radius * 0.18f, radius, stud)
                stud.color = Color.argb((90 * loose).toInt(), 255, 255, 255)
                canvas.drawCircle(dst.centerX(), dst.centerY(), radius, stud)
            }
            canvas.restore()
        }
    }

    /** A short look at the whole icon, then fade into the app. */
    private fun leave() {
        time = 1f
        invalidate()
        animate().alpha(0f).setStartDelay(450).setDuration(250)
            .withEndAction { (parent as? ViewGroup)?.removeView(this) }
            .start()
    }

    override fun onDetachedFromWindow() {
        animator.removeAllListeners()
        animator.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val GRID = 6
        private const val MAX_DELAY = (GRID - 1) * 0.07f + 0.1f

        fun show(activity: Activity) {
            activity.addContentView(
                IntroView(activity),
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
        }
    }
}
