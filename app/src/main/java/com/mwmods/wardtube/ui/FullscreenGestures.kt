// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.ui

import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.mwmods.wardtube.R
import com.mwmods.wardtube.media.LevelBarDrawable
import com.mwmods.wardtube.media.PlayerGestures
import com.mwmods.wardtube.media.PlayerGuideView
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * The Library player's gestures over YouTube's full-screen video: an up / down swipe changes the brightness (left third) or
 * the volume (right third), a swipe down in the middle third leaves full screen, and a double tap in the middle pauses /
 * plays. Every other touch goes to the page as before, so
 * its buttons, its time bar and its own double tap at the sides (10 seconds) keep working.
 *
 * A tap in the middle is held for the double-tap time before the page gets it: otherwise the first tap would bring up the
 * page's controls and the second would press its play button, undoing the pause.
 *
 * A swipe or a tap over one of the page's sheets or menus (quality, speed, comments) is left to the page.
 *
 * A tap shows a padlock at the right. While locked no touch reaches the page or the gestures; a swipe, a double tap or
 * Back shows a short message at the top that says how to unlock.
 */
internal class FullscreenGestures(
    private val container: FrameLayout,
    private val window: Window,
    private val page: () -> WebView?,
    /** Gives a touch event to the full-screen video (the container's own dispatch). */
    private val send: (MotionEvent) -> Boolean,
    /** A swipe down in the middle third: leave full screen. */
    private val onExit: () -> Unit,
    /** The guide to the gestures has not been closed yet: it is drawn over the video. */
    showGuide: Boolean,
    private val onGuideClosed: () -> Unit,
) {

    private enum class State {
        /** The page has the whole touch. */
        PAGE,

        /** The page has the touch, but it may still turn out to be a swipe. */
        WATCHING,

        /** A touch in the middle the page has not been given yet. */
        HELD,

        /** A swipe for brightness / volume. */
        LEVEL,

        /** A swipe down in the middle, on its way to leaving full screen. */
        EXIT,

        /** The second tap of a double tap: nothing is left to do with it. */
        DONE,
    }

    private val context = container.context
    private val density = context.resources.displayMetrics.density
    private val config = ViewConfiguration.get(context)
    private val handler = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)

    private var state = State.PAGE
    private var downX = 0f
    private var downY = 0f
    private var held: MotionEvent? = null

    /** Null until the page has said whether the finger is on a sheet; true when it is not. */
    private var free: Boolean? = null
    private var touch = 0

    /** A tap in the middle that waits to see whether a second one follows. */
    private var waiting: Pair<MotionEvent, MotionEvent>? = null
    private val deliverWaiting = Runnable { deliverTap() }
    private val longPress = Runnable { if (state == State.HELD) release() }

    private var brightnessSide = false
    private var levelStart = 0f
    private var brightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

    private var levelHud: TextView? = null
    private var playHud: ImageView? = null
    private val hideHud = Runnable {
        levelHud?.visibility = View.GONE
        playHud?.visibility = View.GONE
    }

    private var guide: PlayerGuideView? = null

    // ---- The lock ----

    private var locked = false
    private var lockButton: ImageButton? = null
    private var lockHint: TextView? = null

    /** The touch that started on the padlock belongs to it until the finger is lifted. */
    private var onButton = false
    private var lockedSwipe = false
    private var lastTapUp = 0L
    private val hideLockButton = Runnable { fadeOut(lockButton) }
    private val hideLockHint = Runnable { fadeOut(lockHint) }

    init {
        if (showGuide) {
            val view = PlayerGuideView(context).apply {
                overPage = true
                contentDescription = context.getString(R.string.playerGuideHint)
                setOnClickListener { closeGuide() }
            }
            container.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            guide = view
        }
    }

    /** True when the guide was showing and is now closed (Back closes it first). */
    fun closeGuide(): Boolean {
        val view = guide ?: return false
        guide = null
        container.removeView(view)
        onGuideClosed()
        return true
    }

    fun onTouch(ev: MotionEvent): Boolean {
        // The guide lies over the video and takes the touch itself.
        if (guide != null && ev.actionMasked == MotionEvent.ACTION_DOWN) state = State.PAGE
        if (guide != null) return send(ev)
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            onButton = isOnLockButton(ev)
            if (onButton) {
                handler.removeCallbacks(hideLockButton)
                deliverTap()
            }
        }
        if (onButton) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                handler.postDelayed(hideLockButton, LOCK_BUTTON_MS)
            }
            return send(ev)
        }
        if (locked) return onLockedTouch(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP &&
            hypot(ev.x - downX, ev.y - downY) <= config.scaledTouchSlop
        ) {
            lastTapUp = ev.eventTime
            showLockButton()
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> return onDown(ev)
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (state == State.HELD) release()
                if (state == State.WATCHING) state = State.PAGE
                if (state == State.EXIT) state = State.DONE // two fingers: not a swipe to leave
            }
            MotionEvent.ACTION_MOVE -> when (state) {
                State.HELD, State.WATCHING -> onMove(ev)
                State.LEVEL -> moveLevel(ev.y)
                else -> Unit
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPress)
                if (state == State.LEVEL) {
                    hideHudLater()
                    return true
                }
                if (state == State.EXIT) {
                    val far = ev.y - downY >= PlayerGestures.EXIT_SWIPE_DP * density
                    // Posted: leaving removes the video's view, which must not happen inside its own touch.
                    if (far && ev.actionMasked == MotionEvent.ACTION_UP) handler.post { onExit() }
                    return true
                }
                if (state == State.HELD) {
                    val down = held
                    val still = down != null && hypot(ev.x - downX, ev.y - downY) <= config.scaledTouchSlop
                    if (still && ev.actionMasked == MotionEvent.ACTION_UP) {
                        held = null
                        waiting = down!! to MotionEvent.obtain(ev)
                        state = State.PAGE
                        handler.postDelayed(deliverWaiting, ViewConfiguration.getDoubleTapTimeout().toLong())
                        return true
                    }
                    release()
                }
            }
        }
        return if (state == State.PAGE || state == State.WATCHING) send(ev) else true
    }

    /** Locked: every touch stops here. */
    private fun onLockedTouch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                lockedSwipe = false
                showLockButton()
            }
            MotionEvent.ACTION_MOVE ->
                if (!lockedSwipe && hypot(ev.x - downX, ev.y - downY) > config.scaledTouchSlop) {
                    lockedSwipe = true
                    showLockedHint()
                }
            MotionEvent.ACTION_UP -> if (!lockedSwipe) {
                if (ev.eventTime - lastTapUp <= ViewConfiguration.getDoubleTapTimeout()) showLockedHint()
                lastTapUp = ev.eventTime
            }
        }
        return true
    }

    private fun isOnLockButton(ev: MotionEvent): Boolean {
        val button = lockButton ?: return false
        if (button.visibility != View.VISIBLE) return false
        // A quick second tap on the right side is YouTube's "forward 10 seconds", not a press of the padlock.
        if (!locked && ev.eventTime - lastTapUp <= ViewConfiguration.getDoubleTapTimeout()) return false
        return ev.x >= button.left && ev.x <= button.right && ev.y >= button.top && ev.y <= button.bottom
    }

    private fun showLockButton() {
        val button = lockButton ?: ImageButton(context).apply {
            setBackgroundResource(R.drawable.bg_player_circle)
            val pad = (12 * density).roundToInt()
            setPadding(pad, pad, pad, pad)
            val size = (48 * density).roundToInt()
            val margin = (24 * density).roundToInt()
            layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER_VERTICAL or Gravity.RIGHT).apply {
                leftMargin = margin
                rightMargin = margin
            }
            setOnClickListener { setLocked(!locked) }
            visibility = View.GONE
            lockButton = this
        }
        button.setImageResource(if (locked) R.drawable.ic_lock_24dp else R.drawable.ic_player_lock_open)
        button.contentDescription = context.getString(if (locked) R.string.playerUnlock else R.string.fullscreenLock)
        if (button.parent == null) container.addView(button)
        button.bringToFront()
        button.animate().cancel()
        if (button.visibility != View.VISIBLE) {
            button.alpha = 0f
            button.visibility = View.VISIBLE
        }
        button.animate().alpha(1f).setDuration(FADE_MS).withEndAction(null).start()
        handler.removeCallbacks(hideLockButton)
        handler.postDelayed(hideLockButton, LOCK_BUTTON_MS)
    }

    private fun setLocked(on: Boolean) {
        locked = on
        dropWaiting()
        lastTapUp = 0L
        handler.removeCallbacks(hideLockHint)
        fadeOut(lockHint)
        showLockButton()
        if (on) showLockedHint()
    }

    /** True when locked: the message is shown (Back does this instead of leaving full screen). */
    fun showLockedHint(): Boolean {
        if (!locked) return false
        showLockButton()
        val hint = lockHint ?: TextView(context).apply {
            setBackgroundResource(R.drawable.bg_player_gesture_label)
            val side = (20 * density).roundToInt()
            val top = (10 * density).roundToInt()
            setPadding(side, top, side, top)
            compoundDrawablePadding = (10 * density).roundToInt()
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_lock_24dp, 0, 0, 0)
            gravity = Gravity.CENTER
            setTextColor(-1)
            textSize = 14f
            setText(R.string.fullscreenLockedHint)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply { setMargins(side, side, side, 0) }
            visibility = View.GONE
            lockHint = this
        }
        if (hint.parent == null) container.addView(hint)
        hint.bringToFront()
        hint.animate().cancel()
        if (hint.visibility != View.VISIBLE) {
            hint.alpha = 0f
            hint.translationY = -24 * density
            hint.visibility = View.VISIBLE
        }
        hint.animate().alpha(1f).translationY(0f).setDuration(FADE_MS)
            .setInterpolator(DecelerateInterpolator()).withEndAction(null).start()
        handler.removeCallbacks(hideLockHint)
        handler.postDelayed(hideLockHint, LOCK_HINT_MS)
        return true
    }

    private fun fadeOut(view: View?) {
        if (view == null || view.visibility != View.VISIBLE) return
        view.animate().cancel()
        view.animate().alpha(0f).setDuration(FADE_MS).withEndAction { view.visibility = View.GONE }.start()
    }

    /** The small window has room for the video only. */
    fun hideLockViews() {
        handler.removeCallbacks(hideLockButton)
        handler.removeCallbacks(hideLockHint)
        for (view in listOfNotNull(lockButton, lockHint)) {
            view.animate().cancel()
            view.visibility = View.GONE
        }
    }

    private fun onDown(ev: MotionEvent): Boolean {
        touch++
        free = null
        downX = ev.x
        downY = ev.y
        held?.recycle()
        held = null
        val middle = isMiddle(ev.x, ev.y)
        val first = waiting
        if (first != null) {
            if (middle && hypot(ev.x - first.first.x, ev.y - first.first.y) <= config.scaledDoubleTapSlop) {
                dropWaiting()
                state = State.DONE
                togglePlay()
                return true
            }
            deliverTap()
        }
        val edge = EDGE_GUARD_DP * density
        if (ev.y < edge || ev.y > container.height - edge) {
            state = State.PAGE
            return send(ev)
        }
        askPage(ev.x, ev.y)
        if (middle) {
            state = State.HELD
            held = MotionEvent.obtain(ev)
            handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
            return true
        }
        state = State.WATCHING
        return send(ev)
    }

    private fun onMove(ev: MotionEvent) {
        val dx = abs(ev.x - downX)
        val dy = abs(ev.y - downY)
        if (dx <= config.scaledTouchSlop && dy <= config.scaledTouchSlop) return
        handler.removeCallbacks(longPress)
        // Sideways, or a sheet under the finger: the page's own.
        if (dx >= dy || free == false) {
            if (state == State.HELD) release() else state = State.PAGE
            return
        }
        if (free == null) return // the page has not answered yet: a later move decides
        val third = container.width / 3f
        val inMiddle = downX >= third && downX <= third * 2f
        // Up in the middle is not a gesture of the app: the page's own.
        if (inMiddle && ev.y < downY) {
            if (state == State.HELD) release() else state = State.PAGE
            return
        }
        if (state == State.WATCHING) {
            val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
            send(cancel)
            cancel.recycle()
        } else {
            held?.recycle()
            held = null
        }
        if (inMiddle) {
            state = State.EXIT
            return
        }
        state = State.LEVEL
        brightnessSide = downX < container.width / 2f
        levelStart = if (brightnessSide) currentBrightness() else currentVolume()
        moveLevel(ev.y)
    }

    /** Gives the page the start of a touch that was held back; the rest of it then follows. */
    private fun release() {
        handler.removeCallbacks(longPress)
        held?.let {
            send(it)
            it.recycle()
        }
        held = null
        state = State.PAGE
    }

    /** No second tap came: the page gets the tap, timed as if it was made now. */
    private fun deliverTap() {
        val (down, up) = waiting ?: return
        handler.removeCallbacks(deliverWaiting)
        waiting = null
        val now = SystemClock.uptimeMillis()
        val start = now - (up.eventTime - down.eventTime)
        for ((action, time) in listOf(MotionEvent.ACTION_DOWN to start, MotionEvent.ACTION_UP to now)) {
            val event = MotionEvent.obtain(start, time, action, down.x, down.y, 0)
            send(event)
            event.recycle()
        }
        down.recycle()
        up.recycle()
    }

    private fun dropWaiting() {
        handler.removeCallbacks(deliverWaiting)
        waiting?.let {
            it.first.recycle()
            it.second.recycle()
        }
        waiting = null
    }

    private fun isMiddle(x: Float, y: Float): Boolean {
        val w = container.width
        val h = container.height
        return x >= w / 3f && x <= w * 2f / 3f && y >= h * 0.2f && y <= h * 0.8f
    }

    // ---- The page ----

    private fun askPage(x: Float, y: Float) {
        val view = page() ?: return
        val asked = touch
        val fx = x / container.width.coerceAtLeast(1)
        val fy = y / container.height.coerceAtLeast(1)
        view.evaluateJavascript("($ON_SHEET)($fx,$fy)") { answer ->
            if (asked != touch) return@evaluateJavascript
            free = answer != "1"
            if (free == false) {
                if (state == State.HELD) release() else if (state == State.WATCHING) state = State.PAGE
            }
        }
    }

    private fun togglePlay() {
        page()?.evaluateJavascript(TOGGLE) { answer ->
            if (answer != "0" && answer != "1") return@evaluateJavascript
            val hud = playHud ?: ImageView(context).apply {
                setBackgroundResource(R.drawable.bg_player_circle)
                val pad = (20 * density).roundToInt()
                setPadding(pad, pad, pad, pad)
                scaleType = ImageView.ScaleType.FIT_CENTER
                val size = (88 * density).roundToInt()
                layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
                playHud = this
            }
            hud.setImageResource(if (answer == "1") R.drawable.ic_player_play else R.drawable.ic_player_pause)
            show(hud)
            hideHudLater()
        }
    }

    // ---- Brightness and volume ----

    private fun moveLevel(y: Float) {
        val range = container.height.coerceAtLeast(1) * FULL_RANGE_PART
        val level = (levelStart + (downY - y) / range).coerceIn(0f, 1f)
        if (brightnessSide) {
            brightness = level.coerceAtLeast(MIN_BRIGHTNESS)
            applyBrightness(brightness)
            showLevel(R.drawable.ic_player_brightness, level)
        } else {
            val shown = setVolume(level)
            showLevel(if (shown == 0f) R.drawable.ic_player_volume_off else R.drawable.ic_player_volume, shown)
        }
    }

    private fun currentBrightness(): Float =
        if (brightness >= 0f) brightness
        else Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128).coerceIn(0, 255) / 255f

    /** Only this window: the phone's setting is not touched. */
    private fun applyBrightness(value: Float) {
        window.attributes = window.attributes.also { it.screenBrightness = value }
    }

    private fun maxVolume() = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

    private fun currentVolume(): Float = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVolume()

    private fun setVolume(level: Float): Float {
        try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, (level * maxVolume()).roundToInt(), 0)
        } catch (e: SecurityException) {
            // Do Not Disturb refuses: the volume stays, and the number shows that.
        }
        return currentVolume()
    }

    // ---- The icons ----

    private fun showLevel(icon: Int, level: Float) {
        val hud = levelHud ?: TextView(context).apply {
            setBackgroundResource(R.drawable.bg_player_gesture_label)
            val pad = (20 * density).roundToInt()
            setPadding(pad, pad, pad, pad)
            compoundDrawablePadding = (6 * density).roundToInt()
            gravity = Gravity.CENTER
            minWidth = (128 * density).roundToInt()
            setTextColor(-1)
            textSize = 24f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            textDirection = View.TEXT_DIRECTION_LTR
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
            )
            levelHud = this
        }
        hud.setCompoundDrawablesWithIntrinsicBounds(
            null, ContextCompat.getDrawable(context, icon), null, LevelBarDrawable(level, density),
        )
        hud.text = "${(level * 100f).roundToInt()}%"
        show(hud)
    }

    private fun show(hud: View) {
        handler.removeCallbacks(hideHud)
        hideHud.run()
        if (hud.parent == null) container.addView(hud)
        hud.bringToFront()
        hud.visibility = View.VISIBLE
    }

    private fun hideHudLater() {
        handler.removeCallbacks(hideHud)
        handler.postDelayed(hideHud, HUD_MS)
    }

    /** Full screen is over: nothing waits any more, and the screen's brightness is the phone's again. */
    fun stop() {
        touch++
        handler.removeCallbacksAndMessages(null)
        dropWaiting()
        held?.recycle()
        held = null
        guide?.let { container.removeView(it) }
        guide = null
        levelHud?.let { container.removeView(it) }
        playHud?.let { container.removeView(it) }
        hideLockViews()
        lockButton?.let { container.removeView(it) }
        lockHint?.let { container.removeView(it) }
        locked = false
        if (brightness >= 0f) applyBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        state = State.PAGE
    }

    private companion object {
        const val EDGE_GUARD_DP = 40f
        const val FULL_RANGE_PART = 0.7f
        const val MIN_BRIGHTNESS = 0.01f
        const val HUD_MS = 650L
        const val FADE_MS = 200L
        const val LOCK_BUTTON_MS = 3000L
        const val LOCK_HINT_MS = 2500L

        /** 1 when a sheet or menu of the page is open, or the point (shares of the screen) is on one. */
        val ON_SHEET = """
            function (x, y) {
              var sel = 'ytm-bottom-sheet-renderer,bottom-sheet-container,ytm-engagement-panel,ytm-comments-sheet,' +
                'ytm-menu-popup-renderer,tp-yt-iron-dropdown,.ytp-popup,[role="dialog"],[role="menu"],[role="listbox"]';
              var w = window.innerWidth, h = window.innerHeight, list = document.querySelectorAll(sel);
              for (var i = 0; i < list.length; i++) {
                var r = list[i].getBoundingClientRect(), cs = getComputedStyle(list[i]);
                if (r.height >= h * 0.25 && r.width >= 100 && r.bottom > 0 && r.top < h &&
                    r.height < h * 1.5 && cs.display !== 'none' && cs.visibility !== 'hidden' && cs.opacity !== '0') return 1;
              }
              var e = document.elementFromPoint(x * w, y * h);
              return e && e.closest(sel) ? 1 : 0;
            }
        """.trimIndent()

        /** Pauses or plays the video on view; answers 1 when it now plays, 0 when it is paused. */
        val TOGGLE = """
            (function () {
              var v = (window.__wardtube && window.__wardtube.video && window.__wardtube.video()) ||
                document.querySelector('video.html5-main-video') || document.querySelector('video');
              if (!v) return -1;
              if (v.paused) { v.play(); return 1; }
              v.pause();
              return 0;
            })()
        """.trimIndent()
    }
}
