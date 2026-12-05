// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.ui

import android.content.res.ColorStateList
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.GravityCompat
import androidx.core.widget.NestedScrollView
import androidx.drawerlayout.widget.DrawerLayout
import com.mwmods.wardtube.R
import com.mwmods.wardtube.player.SleepTimer

/**
 * The side menu of the "Side menu" display mode ([com.mwmods.wardtube.Prefs.sideMenu]): the six buttons of the bottom
 * bar as rows of a drawer that opens from the start edge (the right in Arabic). The bottom bar is gone in that mode
 * and a button in a slim bar at the top opens this drawer; so does a sideways swipe over the page or the Subscriptions
 * screen (MainActivity.openSideMenuBySwipe), and dragging from the edge.
 *
 * The rows do exactly what the bar's buttons do: they call [MenuController.perform] with the same ids, so nothing is
 * done twice in code. The two buttons that change with the state of the app follow it through
 * [MenuController.onSlotsChanged]: the first row is the voice search microphone, or the minimize arrow while a video
 * is full screen; the download row is dimmed (still tappable, as in the bar) while there is nothing to download. The
 * last row, "More", does not open the three-dots sheet over the whole screen: it turns the drawer itself to a second
 * page with the same quick actions and settings ([MenuController.showEmbedded]), where the mode is switched back. The
 * back row of that page, the back button and closing the drawer all bring the first page back ([back]). The sheet is
 * only for the normal mode, whose bottom bar has the three-dots button.
 *
 * [setActive] switches the whole drawer on or off. While it is off the drawer is not even in the layout and cannot be
 * pulled out by dragging from the edge.
 */
class SideMenu(
    private val activity: AppCompatActivity,
    private val drawerLayout: DrawerLayout,
    private val drawer: View,
    private val menu: MenuController,
) {

    /** A row of the drawer, with what it shows now: it is updated by [refresh]. */
    private class Entry(val id: Int, val row: View, val icon: ImageView, val title: TextView)

    private val entries = ArrayList<Entry>()

    /** The two pages of the drawer: the rows, and the "More" page with the settings. */
    private val mainPage = drawer.findViewById<View>(R.id.sideMainPage)
    private val morePage = drawer.findViewById<View>(R.id.sideMorePage)

    /**
     * The sleep timer card under the banner of the first page: only there while a timer runs or is paused, so the time left is
     * seen as soon as the drawer opens, without going to "More". It is the same row as the timer's row of the "More" page.
     */
    private val sleepCard = drawer.findViewById<View>(R.id.sideSleepCard)
    private val sleepRow = drawer.findViewById<View>(R.id.sideSleepRow)
    private val sleepValue = sleepRow.findViewById<TextView>(R.id.menuRowValue)
    private val sleepAccent = ContextCompat.getColor(activity, R.color.menuAccentPurple)

    /** The row's own background (the press effect), which the running look lies over; kept to be given back. */
    private val sleepBase = sleepRow.background

    /** What the card shows now (one of the SLEEP_ values); its look is only switched when this changes. */
    private var sleepState = SLEEP_NONE

    init {
        val list = drawer.findViewById<LinearLayout>(R.id.sideDrawerList)
        mainPage.findViewById<TextView>(R.id.menuHeaderVersion).apply {
            val version = menu.appVersionLabel()
            if (version != null) {
                text = version
                visibility = View.VISIBLE
            }
        }
        setUpSleepCard()
        // The same six slots, in the same order as the bar.
        addEntry(list, R.id.action_minimize, R.color.menuAccentRed)
        addEntry(list, R.id.action_home, R.color.menuAccentTeal)
        addEntry(list, R.id.action_browser, R.color.menuAccentBlue)
        addEntry(list, R.id.action_download, R.color.menuAccentPurple)
        addEntry(list, R.id.action_library, R.color.menuAccentAmber)
        addEntry(list, R.id.action_more, R.color.menuAccentGray)
        refresh()
        menu.onSlotsChanged = { refresh() }

        drawer.findViewById<View>(R.id.sideMoreBack).setOnClickListener { showMain() }
        menu.closeEmbedded = { close(animate = false) }
        // However the drawer closes (a tap on the page, a swipe, a row that acts), it comes back on its first page.
        drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerClosed(drawerView: View) {
                showMain()
            }

            // A drag or the opening starts: the timer card is brought up to date before it shows.
            override fun onDrawerStateChanged(newState: Int) {
                if (newState != DrawerLayout.STATE_IDLE) refreshSleep()
            }
        })
    }

    /** The timer card's row: the moon, the name, the time left in a pill, and an arrow. A tap opens the timer's dialog (the drawer stays, so the change is seen at once). */
    private fun setUpSleepCard() {
        sleepRow.findViewById<TextView>(R.id.menuRowTitle).setText(R.string.sleepTimer)
        sleepRow.findViewById<ImageView>(R.id.menuRowIcon).setImageResource(R.drawable.ic_menu_moon)
        sleepRow.findViewById<View>(R.id.menuRowChevron).visibility = View.VISIBLE
        menu.styleValueChip(sleepValue, sleepAccent)
        // Digits always left to right and all the same width, so the pill does not twitch every second.
        sleepValue.textDirection = View.TEXT_DIRECTION_LTR
        sleepValue.fontFeatureSettings = "tnum"
        sleepValue.visibility = View.VISIBLE
        sleepRow.setOnClickListener { menu.showSleepTimerDialog() }
    }

    /**
     * Shows or hides the timer card and keeps its time right: [MainActivity] calls it every second while the app is in front,
     * and the drawer calls it when it starts to open. Cheap when nothing changed.
     */
    fun refreshSleep() {
        val label = SleepTimer.remainingLabel
        val paused = label != null && SleepTimer.isPaused
        val state = when {
            label == null -> SLEEP_NONE
            paused -> SLEEP_PAUSED
            else -> SLEEP_RUNNING
        }
        if (state != sleepState) {
            sleepState = state
            sleepCard.visibility = if (label != null) View.VISIBLE else View.GONE
            menu.paintSleepRow(sleepRow, sleepAccent, sleepBase, label, paused)
        }
        if (label != null && sleepValue.text.toString() != label) sleepValue.text = label
    }

    /** The "More" page is showing instead of the rows. */
    private fun isMoreShowing(): Boolean = morePage.visibility == View.VISIBLE

    /** Turns the drawer to its "More" page: the quick actions and the settings, built now so they are up to date. */
    private fun showMore() {
        menu.showEmbedded(morePage) { close() }
        drawer.findViewById<NestedScrollView>(R.id.sideMoreScroll).scrollTo(0, 0)
        mainPage.visibility = View.GONE
        morePage.visibility = View.VISIBLE
        morePage.animate().cancel()
        morePage.alpha = 0f
        morePage.animate().alpha(1f).setDuration(MORE_FADE_MS).start()
    }

    /** Turns the drawer back to its rows (the drawer stays as it is, open or closed). */
    private fun showMain() {
        if (!isMoreShowing()) return
        morePage.animate().cancel()
        morePage.alpha = 1f
        menu.hideEmbedded()
        morePage.visibility = View.GONE
        mainPage.visibility = View.VISIBLE
        drawer.findViewById<LinearLayout>(R.id.menuList).removeAllViews()
    }

    /**
     * The back button: from the "More" page it goes back to the rows, from the rows it closes the drawer. Only
     * meant for when the drawer is open ([isOpen]).
     */
    fun back() {
        if (isMoreShowing()) showMain() else close()
    }

    /** Turns the drawer on (side menu mode) or off. Off: closed at once, out of the layout, and locked. */
    fun setActive(active: Boolean) {
        if (!active) close(animate = false)
        drawer.visibility = if (active) View.VISIBLE else View.GONE
        drawerLayout.setDrawerLockMode(
            if (active) DrawerLayout.LOCK_MODE_UNLOCKED else DrawerLayout.LOCK_MODE_LOCKED_CLOSED,
            GravityCompat.START
        )
    }

    fun isOpen(): Boolean = drawerLayout.isDrawerOpen(GravityCompat.START)

    fun open() {
        drawerLayout.openDrawer(GravityCompat.START)
    }

    fun close(animate: Boolean = true) {
        if (isOpen()) drawerLayout.closeDrawer(GravityCompat.START, animate)
    }

    private fun addEntry(list: LinearLayout, id: Int, @ColorRes accent: Int) {
        val row = activity.layoutInflater.inflate(R.layout.item_menu_row, list, false)
        val icon = row.findViewById<ImageView>(R.id.menuRowIcon)
        val color = ContextCompat.getColor(activity, accent)
        icon.backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(color, TILE_ALPHA))
        icon.imageTintList = ColorStateList.valueOf(color)
        if (id == R.id.action_more) {
            // "More" opens the settings inside this drawer, with an arrow that says there is a page behind the row.
            row.findViewById<View>(R.id.menuRowChevron).visibility = View.VISIBLE
            row.setOnClickListener { showMore() }
        } else {
            row.setOnClickListener {
                // The drawer closes first; the action (a screen, a sheet, a message) follows.
                close()
                menu.perform(id)
            }
        }
        // A thin line between two rows, starting where the text starts, as in the cards of the settings.
        if (list.childCount > 0) list.addView(activity.layoutInflater.inflate(R.layout.item_menu_divider, list, false))
        list.addView(row)
        entries += Entry(id, row, icon, row.findViewById(R.id.menuRowTitle))
    }

    /** Puts each row's icon, title and strength in line with the app's state. */
    private fun refresh() {
        for (entry in entries) {
            val title: Int
            val icon: Int
            when (entry.id) {
                R.id.action_minimize -> if (menu.isVideoFullScreen) {
                    title = R.string.minimizePlayer
                    icon = R.drawable.ic_expand_more_white_24dp
                } else {
                    title = R.string.voiceSearch
                    icon = R.drawable.ic_mic_white_24dp
                }
                R.id.action_home -> {
                    title = R.string.home
                    icon = R.drawable.ic_home_white_24dp
                }
                R.id.action_browser -> {
                    title = R.string.browser
                    icon = R.drawable.ic_globe_white_24dp
                }
                R.id.action_download -> {
                    title = R.string.download
                    icon = R.drawable.ic_download_24dp
                }
                R.id.action_library -> {
                    title = R.string.library
                    icon = R.drawable.ic_library_white_24dp
                }
                else -> {
                    title = R.string.menuMore
                    icon = R.drawable.ic_dots_vertical_white_24dp
                }
            }
            entry.title.setText(title)
            entry.icon.setImageResource(icon)
            // As in the bar: nothing to download dims the button, but it can still be tapped (it explains what to do).
            entry.row.alpha = if (entry.id == R.id.action_download && !menu.isDownloadAvailable) DIMMED_ROW_ALPHA else 1f
        }
    }

    private companion object {
        /** The same soft fill behind a row's icon as in the three-dots sheet (about 18 percent of the accent). */
        const val TILE_ALPHA = 0x2E

        const val DIMMED_ROW_ALPHA = 0.45f

        /** How long the "More" page takes to fade in. */
        const val MORE_FADE_MS = 160L

        /** What the timer card shows: no timer (the card is gone), a running one, a paused one. */
        const val SLEEP_NONE = 0
        const val SLEEP_RUNNING = 1
        const val SLEEP_PAUSED = 2
    }
}
