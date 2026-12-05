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
 *
 * A running timer can be paused ([pause]) and continued ([resume]): while it is paused there is no end time, only the time
 * that was left, so the countdown stands still and nothing is stopped. [cancel] turns the timer off, running or paused.
 */
object SleepTimer {

    const val MAX_MINUTES = 24 * 60

    private const val NOT_PAUSED = -1L

    private val handler = Handler(Looper.getMainLooper())

    /** When the running timer ends (elapsedRealtime); 0 when no timer runs, or while it is paused. */
    private var endsAt = 0L

    /** While the timer is paused: the time that was left, in milliseconds; [NOT_PAUSED] otherwise. */
    private var pausedLeftMs = NOT_PAUSED

    /** How long the running timer was set for, in milliseconds (0 when none runs): what [fractionLeft] is measured against. */
    private var totalMs = 0L
    private var app: Context? = null

    private val poll = object : Runnable {
        override fun run() {
            checkExpired()
            if (endsAt != 0L) handler.postDelayed(this, remainingMs.coerceIn(250L, 15_000L))
        }
    }

    /** A timer is set: it runs, or it is paused. */
    val isActive: Boolean get() = endsAt != 0L || isPaused

    /** The timer is set but its countdown is stopped for now. */
    val isPaused: Boolean get() = pausedLeftMs != NOT_PAUSED

    private val remainingMs: Long
        get() = when {
            isPaused -> pausedLeftMs
            endsAt == 0L -> 0L
            else -> (endsAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        }

    /** Whole minutes left, rounded up; 0 when no timer is running. */
    val remainingMinutes: Int get() = ((remainingMs + 59_999L) / 60_000L).toInt()

    /** Seconds left, rounded up; 0 when no timer is running. */
    val remainingSeconds: Int get() = ((remainingMs + 999L) / 1000L).toInt()

    /** How much of the set time is left, from 1 (just started) down to 0; 0 when no timer is running. Drives the ring of the button. */
    val fractionLeft: Float
        get() = if (!isActive || totalMs <= 0L) 0f else (remainingMs.toFloat() / totalMs).coerceIn(0f, 1f)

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
        totalMs = minutes.coerceIn(1, MAX_MINUTES) * 60_000L
        endsAt = SystemClock.elapsedRealtime() + totalMs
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

    /**
     * Stops the countdown where it is and keeps the time that was left; nothing will be stopped until [resume]. Only for a
     * timer that runs: with none, or one that is paused already, it does nothing. Main thread only.
     */
    fun pause() {
        checkExpired() // a timer whose time is up is over, not paused
        if (endsAt == 0L) return
        handler.removeCallbacks(poll)
        pausedLeftMs = remainingMs.coerceAtLeast(1000L)
        endsAt = 0L
    }

    /** Goes on from the time that was left when [pause] was called. Does nothing unless the timer is paused. */
    fun resume() {
        if (!isPaused) return
        endsAt = SystemClock.elapsedRealtime() + pausedLeftMs
        pausedLeftMs = NOT_PAUSED
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, 1000L)
    }

    /** Turns the timer off, whether it runs or is paused. */
    fun cancel() {
        handler.removeCallbacks(poll)
        endsAt = 0L
        pausedLeftMs = NOT_PAUSED
        totalMs = 0L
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
