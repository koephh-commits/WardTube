// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.ui

import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.mwmods.wardtube.R
import com.mwmods.wardtube.player.SleepTimer

/**
 * Runs one sleep timer button (`view_sleep_button.xml`): a tap opens the shared [SleepTimerDialog]. Idle it is only a moon.
 * While a timer runs and the screen is visible it changes look: a faint pill, the moon in lavender inside a ring that
 * empties as the time goes (see [SleepRingView]), and the time that is left beside it, counting down every second. It owns
 * no timer: it only shows and changes [SleepTimer], so the Library, the player screen and the main menu always agree.
 *
 * The screen calls [start] when it becomes visible and [stop] when it is left. Each tick also lets the timer notice that its
 * time is up ([SleepTimer.checkExpired]), so the label goes away at the moment the playback stops.
 *
 * @param notify how the screen tells the person what was done (a toast).
 */
class SleepTimerButton(
    private val activity: AppCompatActivity,
    private val root: View,
    private val notify: (String) -> Unit,
) {

    private val time = root.findViewById<TextView>(R.id.sleepTime)
    private val pill = root.findViewById<View>(R.id.sleepPill)
    private val moon = root.findViewById<ImageView>(R.id.sleepMoon)
    private val ring = root.findViewById<SleepRingView>(R.id.sleepRing)
    private val activeTint = ColorStateList.valueOf(ContextCompat.getColor(activity, R.color.sleepActive))

    /** Whether the button shows the running look now; null until the first [update]. The look is only switched when this changes. */
    private var running: Boolean? = null
    private val handler = Handler(Looper.getMainLooper())

    /** What the button says to a screen reader now, so it is only set again when it changes (once a minute). */
    private var description: String? = null

    /** Whether the button shows the paused look (its parts fainter); the look is only switched when this changes. */
    private var pausedLook = false

    private val tick = object : Runnable {
        override fun run() {
            update()
            handler.postDelayed(this, TICK_MS)
        }
    }

    init {
        root.setOnClickListener { SleepTimerDialog.show(activity, notify) { update() } }
    }

    /** The screen is visible: show the time now and keep it right. */
    fun start() {
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    /** The screen was left: nothing to redraw. (The timer itself goes on.) */
    fun stop() = handler.removeCallbacks(tick)

    /** Brings the button up to date with the timer. */
    fun update() {
        SleepTimer.checkExpired()
        val label = SleepTimer.remainingLabel
        val on = label != null
        if (on != running) {
            running = on
            pill.setBackgroundResource(if (on) R.drawable.bg_sleep_pill else 0)
            moon.imageTintList = if (on) activeTint else null
            ring.visibility = if (on) View.VISIBLE else View.GONE
            time.visibility = if (on) View.VISIBLE else View.GONE
        }
        if (label != null) {
            if (time.text.toString() != label) time.text = label
            ring.fraction = SleepTimer.fractionLeft
        }
        // A paused timer stands still: the ring, the moon and the time go fainter until it goes on or is turned off.
        val paused = on && SleepTimer.isPaused
        if (paused != pausedLook) {
            pausedLook = paused
            val alpha = if (paused) PAUSED_ALPHA else 1f
            moon.alpha = alpha
            ring.alpha = alpha
            time.alpha = alpha
        }
        val said = when {
            label == null -> activity.getString(R.string.sleepTimer)
            paused -> activity.getString(R.string.sleepTimerLeftPaused, SleepTimer.remainingMinutes)
            else -> activity.getString(R.string.sleepTimerLeft, SleepTimer.remainingMinutes)
        }
        if (said != description) {
            description = said
            root.contentDescription = said
        }
    }

    private companion object {
        const val TICK_MS = 1000L

        /** How faint the button's parts are while the timer is paused (0-1). */
        const val PAUSED_ALPHA = 0.55f
    }
}
