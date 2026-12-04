// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import com.mwmods.wardtube.R
import com.mwmods.wardtube.media.MediaPlayerService
import java.util.Locale

/**
 * Stops playback after a chosen number of minutes. It lives for as long as the app process does
 * (the playback services keep the process alive while something plays in the background).
 *
 * One timer for every player of the app: when the time is up it stops the video of the YouTube / browser page
 * ([PlaybackService]) and pauses the Library's built-in player ([MediaPlayerService]), whichever of them plays. The main
 * screen's menu and the Library both start, show and turn it off through this object (the choice dialog is
 * `SleepTimerDialog`), so there is never a second timer.
 *
 * One clock only: the end time is kept in elapsedRealtime (it keeps counting while the phone sleeps),
 * and both the display and the stop use it. The timer re-checks itself every few seconds and whenever
 * the app asks through [checkExpired], so it cannot drift from what is shown on screen.
 */
object SleepTimer {

    const val MAX_MINUTES = 24 * 60

    private val handler = Handler(Looper.getMainLooper())
    private var endsAt = 0L
    private var app: Context? = null

    private val poll = object : Runnable {
        override fun run() {
            checkExpired()
            if (isActive) handler.postDelayed(this, remainingMs.coerceIn(250L, 15_000L))
        }
    }

    val isActive: Boolean get() = endsAt != 0L

    private val remainingMs: Long
        get() = if (endsAt == 0L) 0L else (endsAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    /** Whole minutes left, rounded up; 0 when no timer is running. */
    val remainingMinutes: Int get() = ((remainingMs + 59_999L) / 60_000L).toInt()

    /** Seconds left, rounded up; 0 when no timer is running. */
    val remainingSeconds: Int get() = ((remainingMs + 999L) / 1000L).toInt()

    /** The time left as "12:34" (or "1:02:03" from one hour up); null when no timer is running. */
    val remainingLabel: String?
        get() {
            val left = remainingSeconds
            if (!isActive || left <= 0) return null
            val h = left / 3600
            val m = (left % 3600) / 60
            val s = left % 60
            return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
            else String.format(Locale.US, "%02d:%02d", m, s)
        }

    /** Starts (or restarts) the timer for 1..[MAX_MINUTES] minutes. */
    fun start(context: Context, minutes: Int) {
        cancel()
        app = context.applicationContext
        endsAt = SystemClock.elapsedRealtime() + minutes.coerceIn(1, MAX_MINUTES) * 60_000L
        handler.postDelayed(poll, 1000L)
    }

    /** Stops playback if the time is up. Safe to call as often as needed. Main thread only. */
    fun checkExpired() {
        if (endsAt == 0L || SystemClock.elapsedRealtime() < endsAt) return
        val context = app
        cancel()
        // The Library's built-in player lives in its own service and is not the page's video: pause it too.
        val libraryWasPlaying = runCatching { MediaPlayerService.pauseForSleepTimer() }.getOrDefault(false)
        // Only say "playback stopped" if something was really playing.
        PlayerController.queryState { state ->
            PlayerController.pause()
            if (context != null) {
                PlaybackService.stop(context)
                if (libraryWasPlaying || state?.playing == true) {
                    Toast.makeText(context, R.string.sleepTimerDone, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun cancel() {
        handler.removeCallbacks(poll)
        endsAt = 0L
    }

    /**
     * Turns the timer off, unless the Library's built-in player is playing. For the places where the page's video went
     * away (the app was closed, its playback was stopped, it stayed paused for long): the timer had nothing left to stop
     * there, but it still has when the Library's music goes on in its own service. Main thread only.
     */
    fun cancelIfIdle() {
        if (!MediaPlayerService.isPlaying) cancel()
    }
}
