// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.ui

import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.mwmods.wardtube.R
import com.mwmods.wardtube.player.SleepTimer

/**
 * The sleep timer's dialog: the one place where the person picks a time (a few ready choices, a custom time in hours and
 * minutes, or "turn off" while a timer runs). The three-dots menu of the main screen and the Library both open it, so there
 * is one dialog for one timer ([SleepTimer]) and the two screens always show and change the same thing.
 *
 * The dialog does not know how its screen tells the person things (the main screen has a snackbar, the Library uses toasts),
 * nor what to redraw afterwards: both are given by the caller.
 */
object SleepTimerDialog {

    private val PRESET_MINUTES = intArrayOf(15, 30, 45, 60, 90, 120)

    /**
     * Shows the choices.
     *
     * @param notify tells the person what was done ("Playback will stop in 30 minutes", "Sleep timer turned off").
     * @param onChanged the timer was started or turned off: the screen redraws whatever shows its time.
     */
    fun show(activity: AppCompatActivity, notify: (String) -> Unit, onChanged: () -> Unit) {
        val labels = mutableListOf<String>()
        val active = SleepTimer.isActive
        if (active) labels += activity.getString(R.string.sleepTimerOff)
        PRESET_MINUTES.forEach { labels += activity.getString(R.string.sleepTimerMinutes, it) }
        labels += activity.getString(R.string.sleepCustom)
        val title = if (active) activity.getString(R.string.sleepTimerLeft, SleepTimer.remainingMinutes)
        else activity.getString(R.string.sleepTimer)
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, which ->
                val index = if (active) which - 1 else which
                when {
                    index < 0 -> {
                        SleepTimer.cancel()
                        onChanged()
                        notify(activity.getString(R.string.sleepTimerCanceled))
                    }
                    index < PRESET_MINUTES.size -> start(activity, PRESET_MINUTES[index], notify, onChanged)
                    else -> showCustom(activity, notify, onChanged)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun start(
        activity: AppCompatActivity,
        totalMinutes: Int,
        notify: (String) -> Unit,
        onChanged: () -> Unit,
    ) {
        SleepTimer.start(activity, totalMinutes)
        onChanged()
        notify(activity.getString(R.string.sleepTimerSet, totalMinutes))
    }

    /** Lets the user type any time, in hours and minutes. */
    private fun showCustom(activity: AppCompatActivity, notify: (String) -> Unit, onChanged: () -> Unit) {
        val density = activity.resources.displayMetrics.density
        fun field(@StringRes hintRes: Int) = EditText(activity).apply {
            setHint(hintRes)
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(3))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = (6 * density).toInt(); marginEnd = (6 * density).toInt() }
        }
        val hours = field(R.string.sleepHours)
        val mins = field(R.string.sleepMinutesField)
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            val pad = (20 * density).toInt()
            setPadding(pad, (8 * density).toInt(), pad, 0)
            addView(hours)
            addView(mins)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.sleepCustomTitle)
            .setView(row)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val h = hours.text.toString().toIntOrNull() ?: 0
                val m = mins.text.toString().toIntOrNull() ?: 0
                val total = h * 60 + m
                if (total < 1 || total > SleepTimer.MAX_MINUTES) {
                    notify(activity.getString(R.string.sleepInvalid))
                } else {
                    dialog.dismiss()
                    start(activity, total, notify, onChanged)
                }
            }
            hours.requestFocus()
        }
        dialog.show()
    }
}
