// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.ui

import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.mwmods.wardtube.R
import com.mwmods.wardtube.player.SleepTimer

/**
 * Runs one sleep timer button (`view_sleep_button.xml`): a tap opens the shared [SleepTimerDialog], and while the screen is
 * visible the button shows the time that is left beside its moon, counting down every second. It owns no timer: it only
 * shows and changes [SleepTimer], so the Library, the player screen and the main menu always agree.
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
    private val handler = Handler(Looper.getMainLooper())

    /** What the button says to a screen reader now, so it is only set again when it changes (once a minute). */
    private var description: String? = null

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
        if (label == null) {
            if (time.visibility != View.GONE) time.visibility = View.GONE
        } else {
            if (time.text.toString() != label) time.text = label
            if (time.visibility != View.VISIBLE) time.visibility = View.VISIBLE
        }
        val said = if (label == null) activity.getString(R.string.sleepTimer)
        else activity.getString(R.string.sleepTimerLeft, SleepTimer.remainingMinutes)
        if (said != description) {
            description = said
            root.contentDescription = said
        }
    }

    private companion object {
        const val TICK_MS = 1000L
    }
}
