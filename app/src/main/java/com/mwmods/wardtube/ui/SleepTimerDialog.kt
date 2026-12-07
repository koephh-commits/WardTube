// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.ui

import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.button.MaterialButton
import com.mwmods.wardtube.R
import com.mwmods.wardtube.player.SleepTimer

/**
 * The sleep timer's dialog: the one place where the person sees and controls the timer. The three-dots menu of the main screen,
 * the side menu's timer card and the Library all open it, so there is one dialog for one timer ([SleepTimer]) and the screens
 * always show and change the same thing.
 *
 * With no timer it offers the ready times (15 ... 120 minutes) and a custom time in hours and minutes. While a timer is set it
 * opens with a card on top that counts the time left down every second (a ring that empties, the digits, and whether it runs
 * or is paused), and two buttons under it:
 *  - **Pause** (it becomes **Resume** while paused): the countdown stands still and nothing is stopped until it goes on;
 *  - **Cancel timer**: the timer is turned off, running or paused.
 * The ready times stay below, to set a new time instead.
 *
 * The dialog does not know how its screen tells the person things (the main screen has a snackbar, the Library uses toasts),
 * nor what to redraw afterwards: both are given by the caller.
 */
object SleepTimerDialog {

    private val PRESET_MINUTES = intArrayOf(15, 30, 45, 60, 90, 120)

    /** How many ready times are in a row. */
    private const val PER_ROW = 3

    /** The soft fill behind a button or badge (about 20 percent of its color), and the fainter look of what is paused. */
    private const val FILL_ALPHA = 0x33
    private const val TILE_ALPHA = 0x2E
    private const val PAUSED_ALPHA = 0.55f
    private const val PAUSED_ARC_ALPHA = 0x8C

    /** What the dialog shows now (see [Panel.render]). */
    private const val SHOWN_NOTHING = 0
    private const val SHOWN_IDLE = 1
    private const val SHOWN_RUNNING = 2
    private const val SHOWN_PAUSED = 3

    /**
     * Shows the dialog.
     *
     * @param notify tells the person what was done ("Playback will stop in 30 minutes", "Sleep timer canceled").
     * @param onChanged the timer was started, paused, resumed or turned off: the screen redraws whatever shows its time.
     */
    fun show(activity: AppCompatActivity, notify: (String) -> Unit, onChanged: () -> Unit) {
        val content = activity.layoutInflater.inflate(R.layout.dialog_sleep_timer, null)
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.sleepTimer)
            .setView(content)
            .setNegativeButton(R.string.close, null)
            .create()
        // Closed only by its Close button or the Back button: a tap outside must not drop it (like the download window).
        // (Not setCancelable(false): that would turn Back off too.)
        dialog.setCanceledOnTouchOutside(false)
        val panel = Panel(activity, content, dialog, notify, onChanged)
        panel.render()
        dialog.setOnDismissListener { panel.stopTicking() }
        dialog.show()
        panel.startTicking()
    }

    /**
     * What is inside the dialog: the card with the time left, the two buttons, the ready times and the custom row. It keeps
     * itself right while the dialog is open: [render] runs every second (the time counts down; a timer that ends turns the
     * dialog to its choices) and after each button.
     */
    private class Panel(
        private val activity: AppCompatActivity,
        private val content: View,
        private val dialog: AlertDialog,
        private val notify: (String) -> Unit,
        private val onChanged: () -> Unit,
    ) {
        private val accent = ContextCompat.getColor(activity, R.color.menuAccentPurple)
        private val danger = ContextCompat.getColor(activity, R.color.menuAccentRed)

        private val runningBlock = content.findViewById<View>(R.id.sleepRunning)
        private val ring = content.findViewById<SleepRingView>(R.id.sleepRing)
        private val timeLeft = content.findViewById<TextView>(R.id.sleepTimeLeft)
        private val stateLine = content.findViewById<TextView>(R.id.sleepStateLine)
        private val pauseButton = content.findViewById<MaterialButton>(R.id.sleepPause)
        private val cancelButton = content.findViewById<MaterialButton>(R.id.sleepCancel)
        private val pickTitle = content.findViewById<TextView>(R.id.sleepPickTitle)

        private val handler = Handler(Looper.getMainLooper())
        private val tick = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                render()
                handler.postDelayed(this, 1000L)
            }
        }

        /** What the dialog shows now (one of the SHOWN_ values); the look is only switched when this changes. */
        private var shown = SHOWN_NOTHING

        init {
            ring.thicknessDp = 5f
            ring.trackColor = ColorUtils.setAlphaComponent(accent, FILL_ALPHA)
            ring.arcColor = accent
            content.findViewById<ImageView>(R.id.sleepMoon).imageTintList = ColorStateList.valueOf(accent)
            styleButton(pauseButton, accent)
            styleButton(cancelButton, danger)
            pauseButton.setOnClickListener { togglePause() }
            cancelButton.setOnClickListener { cancelTimer() }
            buildPresets()
            setUpCustomRow()
        }

        /** The dialog is open: bring it up to date every second. */
        fun startTicking() {
            handler.removeCallbacks(tick)
            handler.postDelayed(tick, 1000L)
        }

        fun stopTicking() = handler.removeCallbacks(tick)

        /** Brings the card and the buttons up to date with the timer. */
        fun render() {
            SleepTimer.checkExpired()
            val label = SleepTimer.remainingLabel
            val state = when {
                label == null -> SHOWN_IDLE
                SleepTimer.isPaused -> SHOWN_PAUSED
                else -> SHOWN_RUNNING
            }
            if (state != shown) {
                shown = state
                applyLook(state)
            }
            if (label != null) {
                if (timeLeft.text.toString() != label) timeLeft.text = label
                ring.fraction = SleepTimer.fractionLeft
            }
        }

        /** Switches what the dialog looks like: with no timer only the choices, with one the card and the buttons too. */
        private fun applyLook(state: Int) {
            val on = state != SHOWN_IDLE
            val paused = state == SHOWN_PAUSED
            runningBlock.visibility = if (on) View.VISIBLE else View.GONE
            pickTitle.setText(if (on) R.string.sleepPickNew else R.string.sleepPickIdle)
            if (!on) return
            stateLine.setText(if (paused) R.string.sleepStatePaused else R.string.sleepStateRunning)
            timeLeft.alpha = if (paused) PAUSED_ALPHA else 1f
            ring.arcColor = if (paused) ColorUtils.setAlphaComponent(accent, PAUSED_ARC_ALPHA) else accent
            pauseButton.setText(if (paused) R.string.sleepResume else R.string.sleepPause)
            pauseButton.setIconResource(if (paused) R.drawable.ic_play_white_24dp else R.drawable.ic_pause_24dp)
        }

        /** The countdown stands still, or goes on from where it stood. The dialog stays open so the new state is seen. */
        private fun togglePause() {
            if (SleepTimer.isPaused) SleepTimer.resume() else SleepTimer.pause()
            onChanged()
            render()
        }

        /** Turns the timer off (running or paused) and closes the dialog. */
        private fun cancelTimer() {
            SleepTimer.cancel()
            dialog.dismiss()
            onChanged()
            notify(activity.getString(R.string.sleepTimerCanceled))
        }

        /** The ready times: [PER_ROW] to a row, all the same width, with a small gap between them. */
        private fun buildPresets() {
            val container = content.findViewById<LinearLayout>(R.id.sleepPresets)
            PRESET_MINUTES.toList().chunked(PER_ROW).forEachIndexed { rowIndex, minutesOfRow ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { if (rowIndex > 0) topMargin = dp(8) }
                }
                minutesOfRow.forEachIndexed { index, minutes ->
                    val chip = activity.layoutInflater.inflate(R.layout.item_sleep_chip, row, false)
                    chip.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = if (index == 0) 0 else dp(4)
                        marginEnd = if (index == minutesOfRow.lastIndex) 0 else dp(4)
                    }
                    chip.findViewById<TextView>(R.id.sleepChipValue).text = minutes.toString()
                    chip.contentDescription = activity.getString(R.string.sleepTimerMinutes, minutes)
                    chip.setOnClickListener {
                        dialog.dismiss()
                        start(activity, minutes, notify, onChanged)
                    }
                    row.addView(chip)
                }
                container.addView(row)
            }
        }

        /** "Set a custom time": the row of the menu's style, a pencil in a soft badge and an arrow. */
        private fun setUpCustomRow() {
            val row = content.findViewById<View>(R.id.sleepCustomRow)
            row.findViewById<TextView>(R.id.menuRowTitle).setText(R.string.sleepCustom)
            val tile = row.findViewById<ImageView>(R.id.menuRowIcon)
            tile.setImageResource(R.drawable.ic_edit_24dp)
            tile.backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(accent, TILE_ALPHA))
            tile.imageTintList = ColorStateList.valueOf(accent)
            row.findViewById<View>(R.id.menuRowChevron).visibility = View.VISIBLE
            row.setOnClickListener {
                dialog.dismiss()
                showCustom(activity, notify, onChanged)
            }
        }

        /** A button in the soft style of the menu: [color] for the text and the icon, on a faint fill of it. */
        private fun styleButton(button: MaterialButton, color: Int) {
            button.backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(color, FILL_ALPHA))
            button.setTextColor(color)
            button.iconTint = ColorStateList.valueOf(color)
            button.rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(color, FILL_ALPHA))
        }

        private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()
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
        // Same as the timer's window: a tap outside must not drop the hours and minutes being typed; Back still closes it.
        dialog.setCanceledOnTouchOutside(false)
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
