// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.view.HapticFeedbackConstants
import android.view.MenuItem
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.webkit.WebView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.widget.ActionMenuView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.switchmaterial.SwitchMaterial
import com.mwmods.wardtube.Prefs
import com.mwmods.wardtube.R
import com.mwmods.wardtube.adblock.AdBlocker
import com.mwmods.wardtube.util.CookieHelper
import com.mwmods.wardtube.util.PlaylistLinks
import com.mwmods.wardtube.download.Downloader
import com.mwmods.wardtube.util.UrlUtils
import com.mwmods.wardtube.web.WebTargets

/**
 * The bottom action bar and the three-dots menu.
 *
 * The bar only holds the buttons that are always there (home, browser, library), the download button (dimmed while
 * there is nothing to download), one slot that is the minimize arrow while a video is full screen and the voice
 * search microphone the rest of the time (never an empty gap), and the three-dots button. All six slots stay in
 * the bar at all times so the buttons never jump sideways. The last button opens a
 * sheet: the app's
 * banner (badge and version), a row of quick actions (refresh, share, voice search), then the settings in titled groups
 * (downloads, playback, display, browsing, ads), each group one rounded card whose rows have a tinted icon in the
 * group's color, and "About" at the end. See [showMenuSheet].
 *
 * The "Side menu" switch (Display) swaps the bottom bar for a side menu ([SideMenu]) opened from a button at the top;
 * the bar's actions are then done through [perform] by the side menu's rows, and while it is on the "Hide bar while
 * scrolling" row is dimmed and does nothing (the bar is not there to hide).
 */
class MenuController(
    private val activity: AppCompatActivity,
    private val targets: WebTargets,
    private val prefs: Prefs,
    private val adBlocker: AdBlocker,
    private val applyScriptSettings: () -> Unit,
    private val snackbarAnchor: View,
    private val openBrowser: () -> Unit,
    private val onThemeChanged: () -> Unit,
    private val onVoiceSearch: () -> Unit,
    private val onDownload: (String) -> Unit,
    private val onSleepTimerChanged: () -> Unit,
    private val onMinimize: () -> Unit,
    private val onAutoHideBarChanged: () -> Unit,
    /** The "Side menu" switch was flipped ([Prefs.sideMenu] already holds the new value): the screen changes at once. */
    private val onSideMenuChanged: () -> Unit = {},
    /** Picture in picture is possible on this phone (Android 8+ with the feature): only then the menu has its switch. */
    private val pipAvailable: Boolean = false,
    private val onPipChanged: () -> Unit = {},
    private val onNativeSubsChanged: () -> Unit = {},
) : ActionMenuView.OnMenuItemClickListener {

    private lateinit var actionMenu: ActionMenuView

    /** The three-dots sheet while it is open. */
    private var sheet: BottomSheetDialog? = null

    /** The remaining sleep time ("12:34"), or null when no timer runs. Kept here so a sheet opened later shows it. */
    private var sleepLabel: String? = null

    /** The sleep timer is paused (its countdown stands still); only meaningful while [sleepLabel] is not null. */
    private var sleepPaused = false

    /** The lines of the open sheet that change while it is open. */
    private var sleepValue: TextView? = null

    /** The sleep timer row's group color, and the row's own background, kept to paint it when a timer starts and to give it back. */
    private var sleepAccent = 0
    private var sleepRowBase: Drawable? = null
    private var adBlockValue: TextView? = null

    /** The last state given to each of the two changing slots; null until [setUp] gives the first one. */
    private var videoFullScreen: Boolean? = null
    private var downloadAvailable: Boolean? = null

    /** The current state of the two changing slots, for the side menu's rows (which show the same things). */
    val isVideoFullScreen: Boolean
        get() = videoFullScreen == true
    val isDownloadAvailable: Boolean
        get() = downloadAvailable == true

    /** Called after either of the two slots changed, so the side menu can follow. */
    var onSlotsChanged: (() -> Unit)? = null

    fun setUp(menuView: ActionMenuView) {
        actionMenu = menuView
        activity.menuInflater.inflate(R.menu.menu_main, menuView.menu)
        menuView.setOnMenuItemClickListener(this)
        // Both slots are in the bar from the start; they only change how they look.
        setVideoFullScreen(false)
        setDownloadVisible(false)
    }

    /**
     * The first slot of the bar is never empty. While a video is full screen it is the minimize arrow (hide the
     * player behind the page); the rest of the time (browsing, with or without the mini player) it is the
     * voice search microphone, so voice search is one tap away instead of inside the three-dots sheet. The slot
     * itself is always in the bar and always enabled: a hidden item makes ActionMenuView spread the other buttons
     * over the width again, and they would move sideways under the finger.
     */
    fun setVideoFullScreen(fullScreen: Boolean) {
        if (!::actionMenu.isInitialized || fullScreen == videoFullScreen) return
        videoFullScreen = fullScreen
        val item = actionMenu.menu.findItem(R.id.action_minimize) ?: return
        item.isEnabled = true
        item.setIcon(
            slotIcon(
                if (fullScreen) R.drawable.ic_expand_more_white_24dp else R.drawable.ic_mic_white_24dp,
                FULL_ALPHA
            )
        )
        item.setTitle(if (fullScreen) R.string.minimizePlayer else R.string.voiceSearch)
        onSlotsChanged?.invoke()
    }

    /**
     * The download button is full strength while there is something to download (a video, a Short, a playlist or
     * channel) and dimmed otherwise. It stays in the bar and still reacts to a tap: it then explains that a video has
     * to be chosen first (see [withWatchUrl]).
     */
    fun setDownloadVisible(visible: Boolean) {
        if (!::actionMenu.isInitialized || visible == downloadAvailable) return
        downloadAvailable = visible
        applyDownloadIcon()
        onSlotsChanged?.invoke()
    }

    private fun applyDownloadIcon() {
        val item = actionMenu.menu.findItem(R.id.action_download) ?: return
        item.setIcon(slotIcon(R.drawable.ic_download_24dp, if (downloadAvailable == true) FULL_ALPHA else DIMMED_ALPHA))
    }

    /** A private copy of an icon (so the other users of the drawable keep their look) drawn at [alpha] (0-255). */
    private fun slotIcon(@DrawableRes res: Int, alpha: Int): Drawable? =
        AppCompatResources.getDrawable(activity, res)?.mutate()?.also { it.alpha = alpha }

    /** True while the three-dots menu is open, as the sheet or as the side menu's "More" page (the sleep time is then refreshed every second). */
    fun isOverflowShowing(): Boolean = sheet?.isShowing == true || embedded

    /** Closes the three-dots menu if it is open (the app is turning into the small picture-in-picture window). */
    fun dismissSheet() {
        sheet?.dismiss()
        if (embedded) closeEmbedded?.invoke()
    }

    /**
     * The sleep timer line of the menu shows the remaining time under its name while a timer runs or is paused ([paused]: the
     * countdown stands still, and the row says so).
     */
    fun setSleepLabel(label: String?, paused: Boolean = false) {
        if (label == sleepLabel && paused == sleepPaused) return
        // Only when a timer starts, ends, is paused or goes on does the row change its look; the ticks of the countdown just change the text.
        val lookChanged = (label != null) != (sleepLabel != null) || paused != sleepPaused
        sleepLabel = label
        sleepPaused = paused
        sleepValue?.let {
            showValue(it, label)
            if (lookChanged) paintSleepRow(it)
        }
    }

    private fun paintSleepRow(value: TextView) {
        val row = value.parent as? View ?: return
        paintSleepRow(row, sleepAccent, sleepRowBase, sleepLabel, sleepPaused)
    }

    /**
     * A sleep timer row (the one of the "More" page / the sheet, and the timer card on the side menu's first page) while a
     * timer runs: its moon badge filled with the [accent] color, the time left in a solid pill of it, a line under the name that
     * says what a tap does, and a faint wash of the color over the row, so it is plain at a glance. A paused timer looks the
     * same, with the pill dimmed and the line saying it is paused. Without a timer ([label] is null) it is a row like the
     * others. [base] is the row's own background, which is put back. The text of the time is the caller's: only the look is set here.
     * Called when the row is built and when a timer starts, ends, is paused or goes on.
     */
    fun paintSleepRow(row: View, accent: Int, base: Drawable?, label: String?, paused: Boolean) {
        val tile = row.findViewById<ImageView>(R.id.menuRowIcon)
        val value = row.findViewById<TextView>(R.id.menuRowValue)
        val subtitle = row.findViewById<TextView>(R.id.menuRowSubtitle)
        if (label != null) {
            val onAccent = ContextCompat.getColor(activity, R.color.menuOnAccent)
            tile.backgroundTintList = ColorStateList.valueOf(accent)
            tile.imageTintList = ColorStateList.valueOf(onAccent)
            value.setTextColor(onAccent)
            value.backgroundTintList = ColorStateList.valueOf(accent)
            value.alpha = if (paused) PAUSED_ALPHA else 1f
            subtitle.setTextColor(accent)
            showValue(subtitle, activity.getString(if (paused) R.string.sleepRowPaused else R.string.sleepRowRunning))
            val wash = ColorDrawable(ColorUtils.setAlphaComponent(accent, WASH_ALPHA))
            if (base != null) row.background = LayerDrawable(arrayOf(wash, base))
        } else {
            paintTile(tile, accent)
            value.alpha = 1f
            showValue(subtitle, null)
            if (base != null) row.background = base
        }
    }

    /** Shows how many requests were blocked so far. */
    fun updateAdBlockTitle() {
        adBlockValue?.let { showValue(it, adBlockSubtitle()) }
    }

    override fun onMenuItemClick(item: MenuItem): Boolean = perform(item.itemId)

    /**
     * What a button of the bar does, by its id from menu_main.xml. The bottom bar calls it, and so do the rows of the
     * side menu (the same six actions). False for an id that is not one of them.
     */
    fun perform(itemId: Int): Boolean {
        when (itemId) {
            R.id.action_minimize -> if (videoFullScreen == true) onMinimize() else onVoiceSearch()
            R.id.action_home -> {
                showHomepageTutorial()
                targets.openUrl(prefs.homepage)
            }
            R.id.action_browser -> openBrowser()
            R.id.action_download -> withDownloadUrl { onDownload(it) }
            R.id.action_library -> activity.startActivity(Intent(activity, LibraryActivity::class.java))
            R.id.action_more -> showMenuSheet()
            else -> return false
        }
        return true
    }

    // ---- The three-dots sheet ----

    /** The card the next rows go into, the accent color of its group, and how many rows it holds so far. */
    private var group: LinearLayout? = null
    private var groupAccent = 0
    private var groupRows = 0

    /** What a row does first, to close the sheet or the side menu that shows it (set by [fillContent]). */
    private var closeMenu: () -> Unit = {}

    /** The parts of the open sheet that slide in one after the other when it opens. */
    private val entrance = ArrayList<View>()

    /**
     * The banner on top, quick actions, then the settings by purpose, one card per group. Every row closes the sheet
     * before it acts (a dialog, a message or another screen follows), except the switches, which stay open so the
     * change is seen at once. This is the menu of the normal mode (the bottom bar's three-dots button); in the side
     * menu mode the same content is shown inside the drawer, see [showEmbedded].
     */
    private fun showMenuSheet() {
        if (sheet?.isShowing == true) return
        // The remaining sleep time is only refreshed now and then while the menu is closed; bring it up to date.
        onSleepTimerChanged()
        entrance.clear()

        val content = activity.layoutInflater.inflate(R.layout.bottom_sheet_menu, null)
        val list = content.findViewById<LinearLayout>(R.id.menuList)
        val dialog = BottomSheetDialog(activity, R.style.MenuSheetDialog)
        dialog.setContentView(content)
        dialog.behavior.skipCollapsed = true
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.setOnDismissListener {
            if (sheet === dialog) {
                sheet = null
                sleepValue = null
                adBlockValue = null
            }
        }
        sheet = dialog

        entrance += content.findViewById<View>(R.id.menuHeader)
        entrance += content.findViewById<View>(R.id.menuQuickRow)
        showValue(content.findViewById<TextView>(R.id.menuHeaderVersion), appVersionLabel())

        fillContent(content, list) { sheet?.dismiss() }

        playEntrance(dialog)
        dialog.show()
    }

    /** True while the settings are shown inside the side menu's "More" page (see [showEmbedded]). */
    private var embedded = false

    /** Closes the side menu at once; given by [SideMenu], used when the app turns into the picture-in-picture window. */
    var closeEmbedded: (() -> Unit)? = null

    /**
     * The side menu mode's "More" page: the same quick actions and groups of settings as the sheet, built into the
     * drawer's own page [page] (it holds the quick actions row and the list, see activity_main.xml) instead of a sheet
     * that opens over the whole screen. [close] closes the drawer; a row calls it before it acts, as the sheet's rows
     * close the sheet. Built again every time the page is opened, so it shows the settings as they are now.
     */
    fun showEmbedded(page: View, close: () -> Unit) {
        onSleepTimerChanged()
        val list = page.findViewById<LinearLayout>(R.id.menuList)
        list.removeAllViews()
        fillContent(page, list, close)
        entrance.clear() // only the sheet animates its parts in
        embedded = true
    }

    /** The "More" page of the side menu was left (back, or the drawer closed): its changing lines are let go. */
    fun hideEmbedded() {
        if (!embedded) return
        embedded = false
        sleepValue = null
        adBlockValue = null
    }

    /**
     * Fills [list] with the groups of settings and sets up the quick actions found in [content] (the sheet's or the
     * side menu's page). [close] is what a row does first to close whatever shows the menu.
     */
    private fun fillContent(content: View, list: LinearLayout, close: () -> Unit) {
        group = null
        groupRows = 0
        closeMenu = close

        setUpQuickAction(content, R.id.quickRefresh, R.id.quickRefreshIcon, R.color.menuAccentTeal) {
            targets.current.reload()
        }
        setUpQuickAction(content, R.id.quickShare, R.id.quickShareIcon, R.color.menuAccentBlue) {
            shareVideo()
        }
        setUpQuickAction(content, R.id.quickVoice, R.id.quickVoiceIcon, R.color.menuAccentPurple) {
            onVoiceSearch()
        }

        addSection(list, R.string.menuSectionDownloads, R.color.menuAccentBlue)
        addRow(R.string.updateEngine, R.drawable.ic_menu_engine) { Downloader.updateEngine(activity, snackbarAnchor) }
        addSwitchRow(
            R.string.autoUpdateEngine, R.drawable.ic_menu_autorenew, prefs.autoUpdateEngine,
            subtitle = { on ->
                activity.getString(if (on) R.string.autoUpdateEngineOn else R.string.autoUpdateEngineOff)
            }
        ) { on -> prefs.autoUpdateEngine = on }

        addSection(list, R.string.menuSectionPlayback, R.color.menuAccentPurple)
        addSwitchRow(R.string.playInBackground, R.drawable.ic_menu_headphones, prefs.backgroundPlay) { on ->
            prefs.backgroundPlay = on
            applyScriptSettings()
            (activity as? com.mwmods.wardtube.MainActivity)?.updateBackgroundPlayback()
        }
        if (pipAvailable) {
            addSwitchRow(
                R.string.pictureInPicture, R.drawable.ic_menu_pip, prefs.pipAuto,
                subtitle = { on ->
                    activity.getString(if (on) R.string.pictureInPictureOn else R.string.pictureInPictureOff)
                }
            ) { on ->
                prefs.pipAuto = on
                onPipChanged()
            }
        }
        addSwitchRow(
            R.string.preferH264, R.drawable.ic_menu_battery, prefs.preferH264,
            subtitle = { on -> activity.getString(if (on) R.string.preferH264On else R.string.preferH264Off) }
        ) { on ->
            prefs.preferH264 = on
            // The page script reads it when a page starts: registered again for the next pages of both WebViews, and the
            // browsing page is reloaded to follow it now. The video that plays keeps its format until the next one opens.
            applyScriptSettings()
            targets.current.reload()
        }
        sleepValue = addRow(R.string.sleepTimer, R.drawable.ic_menu_moon, value = sleepLabel, chevron = true) {
            showSleepTimerDialog()
        }
        sleepValue?.let {
            sleepAccent = groupAccent
            sleepRowBase = (it.parent as? View)?.background
            paintSleepRow(it)
        }

        addSection(list, R.string.menuSectionDisplay, R.color.menuAccentAmber)
        addRow(
            R.string.theme, R.drawable.ic_menu_theme,
            value = themeLabels()[prefs.theme.coerceIn(0, 2)], chevron = true
        ) {
            showThemeDialog()
        }
        addSwitchRow(
            R.string.sideMenu, R.drawable.ic_hamburger_white_24dp, prefs.sideMenu,
            subtitle = { on -> activity.getString(if (on) R.string.sideMenuOn else R.string.sideMenuOff) }
        ) { on ->
            prefs.sideMenu = on
            onSideMenuChanged()
        }
        // With the bottom bar it is that bar that slides away; with the side menu, the slim bar at the top.
        addSwitchRow(R.string.hideBarOnScroll, R.drawable.ic_menu_swap_vert, prefs.autoHideBar) { on ->
            prefs.autoHideBar = on
            onAutoHideBarChanged()
        }
        addSwitchRow(
            R.string.subsNative, R.drawable.ic_list_24dp, prefs.nativeSubs,
            subtitle = { on ->
                activity.getString(if (on) R.string.subsNativeOn else R.string.subsNativeOff)
            }
        ) { on ->
            prefs.nativeSubs = on
            onNativeSubsChanged()
        }

        addSection(list, R.string.menuSectionBrowsing, R.color.menuAccentTeal)
        addRow(R.string.set_as_home, R.drawable.ic_home_white_24dp) {
            targets.current.url?.let {
                prefs.homepage = it
                Snackbar.make(snackbarAnchor, R.string.homePageSet, Snackbar.LENGTH_LONG).show()
            }
        }
        addSwitchRow(R.string.acceptCookies, R.drawable.ic_menu_cookie, prefs.cookies) { on ->
            prefs.cookies = on
            targets.all.forEach { CookieHelper.setAccepting(it, on) }
            if (!on) CookieHelper.clear()
        }

        addSection(list, R.string.menuSectionAds, R.color.menuAccentRed)
        adBlockValue = addSwitchRow(
            R.string.blockAds, R.drawable.ic_menu_shield, prefs.adBlock,
            subtitle = { adBlockSubtitle() }
        ) { on ->
            prefs.adBlock = on
            applyScriptSettings()
            targets.current.reload()
        }
        addRow(R.string.updateFilters, R.drawable.ic_menu_filter) { updateFilters() }

        addSection(list, null, R.color.menuAccentGray)
        addRow(R.string.about, R.drawable.ic_menu_info, chevron = true) { AboutSheet.show(activity) }
    }

    /** One of the quick actions on top: its badge takes the [accent] color, a tap closes the sheet and runs [onClick]. */
    private fun setUpQuickAction(
        content: View,
        @androidx.annotation.IdRes tileId: Int,
        @androidx.annotation.IdRes iconId: Int,
        @ColorRes accent: Int,
        onClick: () -> Unit,
    ) {
        paintTile(content.findViewById<ImageView>(iconId), ContextCompat.getColor(activity, accent))
        content.findViewById<View>(tileId).setOnClickListener {
            closeMenu()
            onClick()
        }
    }

    /** The badge, quick actions and groups rise and fade in one after the other, a short moment after the sheet shows. */
    private fun playEntrance(dialog: BottomSheetDialog) {
        val rise = 16 * activity.resources.displayMetrics.density
        val parts = entrance.toList()
        parts.forEach {
            it.alpha = 0f
            it.translationY = rise
        }
        dialog.setOnShowListener {
            parts.forEachIndexed { index, part ->
                part.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setStartDelay(40L + index * 30L)
                    .setDuration(260L)
                    .setInterpolator(DecelerateInterpolator(1.6f))
                    .start()
            }
        }
    }

    /**
     * Starts a group: its title (in the group's [accent] color; none when [title] is null) and the rounded card that
     * the rows added next go into.
     */
    private fun addSection(list: LinearLayout, @StringRes title: Int?, @ColorRes accent: Int) {
        groupAccent = ContextCompat.getColor(activity, accent)
        groupRows = 0
        if (title != null) {
            val text = activity.layoutInflater.inflate(R.layout.item_menu_section, list, false) as TextView
            text.setText(title)
            text.setTextColor(groupAccent)
            AppCompatResources.getDrawable(activity, R.drawable.bg_menu_dot)?.mutate()?.let { dot ->
                dot.setTint(groupAccent)
                text.setCompoundDrawablesRelativeWithIntrinsicBounds(dot, null, null, null)
            }
            list.addView(text)
            entrance += text
        }
        val card = activity.layoutInflater.inflate(R.layout.item_menu_card, list, false)
        if (title == null) {
            (card.layoutParams as LinearLayout.LayoutParams).topMargin =
                (20 * activity.resources.displayMetrics.density).toInt()
        }
        group = card.findViewById<LinearLayout>(R.id.menuCardContent)
        list.addView(card)
        entrance += card
    }

    /** A row in the open group: a thin line above it when it is not the first, its title, and its tinted icon. */
    private fun inflateRow(@StringRes title: Int, @DrawableRes icon: Int): View {
        val card = checkNotNull(group) { "addSection comes first" }
        if (groupRows > 0) card.addView(activity.layoutInflater.inflate(R.layout.item_menu_divider, card, false))
        val row = activity.layoutInflater.inflate(R.layout.item_menu_row, card, false)
        row.findViewById<TextView>(R.id.menuRowTitle).setText(title)
        val tile = row.findViewById<ImageView>(R.id.menuRowIcon)
        tile.setImageResource(icon)
        paintTile(tile, groupAccent)
        card.addView(row)
        groupRows++
        return row
    }

    /**
     * A row that does something: the sheet closes, then [onClick] runs. [value] (when there is one) is shown at the
     * end in the group's color, before the arrow if [chevron]. Returns that value line; it shows only if it has text.
     */
    private fun addRow(
        @StringRes title: Int,
        @DrawableRes icon: Int,
        value: String? = null,
        chevron: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        val row = inflateRow(title, icon)
        val valueView = row.findViewById<TextView>(R.id.menuRowValue)
        styleValueChip(valueView)
        showValue(valueView, value)
        if (chevron) row.findViewById<View>(R.id.menuRowChevron).visibility = View.VISIBLE
        row.setOnClickListener {
            closeMenu()
            onClick()
        }
        return valueView
    }

    /**
     * A row with a switch: a tap anywhere on it flips the switch and calls [onChanged]; the sheet stays open.
     * [subtitle] gives the second line for the switch's state (null for none). Returns that line.
     */
    private fun addSwitchRow(
        @StringRes title: Int,
        @DrawableRes icon: Int,
        checked: Boolean,
        subtitle: (Boolean) -> String? = { null },
        onChanged: (Boolean) -> Unit,
    ): TextView {
        val row = inflateRow(title, icon)
        val second = row.findViewById<TextView>(R.id.menuRowSubtitle)
        val switch = row.findViewById<SwitchMaterial>(R.id.menuRowSwitch)
        tintSwitch(switch)
        switch.visibility = View.VISIBLE
        switch.isChecked = checked
        showValue(second, subtitle(checked))
        row.setOnClickListener {
            val on = !switch.isChecked
            switch.isChecked = on
            showValue(second, subtitle(on))
            row.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onChanged(on)
        }
        return second
    }

    /**
     * The value of a row (the chosen theme, the sleep time left) as a small pill: the [accent] (the open group's, unless
     * the side menu's timer card gives its own) on a soft fill of it.
     */
    fun styleValueChip(view: TextView, accent: Int = groupAccent) {
        view.setTextColor(accent)
        view.textSize = 13f
        view.setBackgroundResource(R.drawable.bg_menu_value)
        view.backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(accent, TILE_ALPHA))
        val across = dp(10)
        val down = dp(4)
        view.setPadding(across, down, across, down)
    }

    /** A switch in the group's accent when it is on (thumb and track), a quiet gray when it is off. */
    private fun tintSwitch(switch: SwitchMaterial) {
        val on = intArrayOf(android.R.attr.state_checked)
        val states = arrayOf(on, intArrayOf())
        switch.thumbTintList = ColorStateList(
            states,
            intArrayOf(groupAccent, ContextCompat.getColor(activity, R.color.menuSwitchThumbOff))
        )
        switch.trackTintList = ColorStateList(
            states,
            intArrayOf(groupAccent, ContextCompat.getColor(activity, R.color.menuSwitchTrackOff))
        )
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    /** Tints a row's or quick action's badge: a soft fill of [color] behind the icon, which is [color] itself. */
    private fun paintTile(icon: ImageView, color: Int) {
        icon.backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(color, TILE_ALPHA))
        icon.imageTintList = ColorStateList.valueOf(color)
    }

    private fun showValue(view: TextView, text: String?) {
        view.text = text.orEmpty()
        view.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /** "Version 2.6.45" for the top of the sheet, or null if the version cannot be read. */
    @Suppress("DEPRECATION")
    fun appVersionLabel(): String? = try {
        val name = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName
        if (name.isNullOrEmpty()) null else activity.getString(R.string.version, name)
    } catch (e: Exception) {
        null
    }

    private fun adBlockSubtitle(): String? {
        val count = adBlocker.blockedCount
        return if (count > 0) activity.getString(R.string.adsBlockedCount, count) else null
    }

    private fun themeLabels() = arrayOf(
        activity.getString(R.string.themeSystem),
        activity.getString(R.string.themeLight),
        activity.getString(R.string.themeDark),
    )

    private fun shareVideo() = withWatchUrl { url ->
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
        activity.startActivity(Intent.createChooser(send, activity.getString(R.string.share_with)))
    }

    private fun updateFilters() {
        Snackbar.make(snackbarAnchor, R.string.filtersUpdating, Snackbar.LENGTH_SHORT).show()
        adBlocker.updateNow { ok, count ->
            if (activity.isDestroyed) return@updateNow
            val message = if (ok) activity.getString(R.string.filtersUpdated, count)
            else activity.getString(R.string.filtersUpdateFailed)
            Snackbar.make(snackbarAnchor, message, Snackbar.LENGTH_LONG).show()
        }
    }

    /** The sleep timer's dialog is shared with the Library (see [SleepTimerDialog]); here its messages go to the snackbar. */
    fun showSleepTimerDialog() = SleepTimerDialog.show(
        activity,
        notify = { message -> Snackbar.make(snackbarAnchor, message, Snackbar.LENGTH_SHORT).show() },
        onChanged = onSleepTimerChanged,
    )

    private fun showThemeDialog() {
        val labels = themeLabels()
        AlertDialog.Builder(activity)
            .setTitle(R.string.theme)
            .setSingleChoiceItems(labels, prefs.theme) { dialog, which ->
                dialog.dismiss()
                if (which != prefs.theme) {
                    prefs.theme = which
                    ThemeHelper.apply(prefs)
                    onThemeChanged()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showHomepageTutorial() {
        if (prefs.homepageTutorialSeen) return
        AlertDialog.Builder(activity)
            .setTitle(R.string.home)
            .setMessage(R.string.homePageHelp)
            .setCancelable(false)
            .setPositiveButton("OK") { dialog, _ ->
                dialog.dismiss()
                prefs.homepageTutorialSeen = true
            }
            .show()
    }

    /**
     * Download: a playlist or channel page that is open is downloaded as a list (the person picks the videos);
     * otherwise it is the video being looked at, as for [withWatchUrl].
     */
    private fun withDownloadUrl(action: (String) -> Unit) {
        val page = targets.current.url
        if (page != null && UrlUtils.isYouTubeUrl(page) &&
            PlaylistLinks.analyze(page).kind == PlaylistLinks.Kind.LIST
        ) {
            // A playlist / channel page is on screen. If a video is also playing in the mini player, which of the two
            // is meant is not clear, so ask; with no video playing the list is the only thing there is to download.
            val player = targets.video?.takeIf { it !== targets.current }
            val playingUrl = player?.url?.takeIf { UrlUtils.isWatchPage(it) }
            if (player != null && playingUrl != null) {
                askWhatToDownload(player, playingUrl, page, action)
            } else {
                action(page)
            }
        } else {
            // Nothing is open: say where a video of a list is downloaded from (a long press on it), not only "select one".
            withWatchUrl(R.string.error_select_video_to_download, action)
        }
    }

    /**
     * The choice between the video playing in the mini player and the list on the page: two rows in one card, in the
     * style of the three-dots menu, each saying what it is. Like the other download dialogs it closes through
     * its own button or Back, not by tapping outside.
     */
    private fun askWhatToDownload(player: WebView, videoUrl: String, listUrl: String, action: (String) -> Unit) {
        val title = player.title.orEmpty()
            .removeSuffix(" - YouTube")
            .replace(Regex("^\\(\\d+\\)\\s*"), "") // YouTube prefixes "(3) " when there are notifications
            .trim()
            .take(70)
        val content = activity.layoutInflater.inflate(R.layout.dialog_download_choice, null)
        val dialog = StyledDialogs.builder(activity, StyledDialogs.header(activity, activity.getString(R.string.downloadChoiceTitle)))
            .setView(content)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        fillChoiceRow(
            content.findViewById(R.id.choicePlaying),
            R.string.downloadChoicePlaying,
            title.ifEmpty { null },
            R.drawable.ic_videocam_24dp,
            R.color.menuAccentRed,
        ) {
            dialog.dismiss()
            action(videoUrl)
        }
        fillChoiceRow(
            content.findViewById(R.id.choiceList),
            R.string.downloadChoiceList,
            activity.getString(R.string.downloadChoiceListHint),
            R.drawable.ic_list_24dp,
            R.color.menuAccentBlue,
        ) {
            dialog.dismiss()
            action(listUrl)
        }
        StyledDialogs.show(dialog)
    }

    /** One row of the choice dialog: its tinted icon, [title], the line under it ([subtitle], none when null) and an arrow. */
    private fun fillChoiceRow(
        row: View,
        @StringRes title: Int,
        subtitle: String?,
        @DrawableRes icon: Int,
        @ColorRes accent: Int,
        onClick: () -> Unit,
    ) {
        row.findViewById<TextView>(R.id.menuRowTitle).setText(title)
        val second = row.findViewById<TextView>(R.id.menuRowSubtitle)
        second.maxLines = 2
        second.ellipsize = TextUtils.TruncateAt.END
        showValue(second, subtitle)
        val tile = row.findViewById<ImageView>(R.id.menuRowIcon)
        tile.setImageResource(icon)
        paintTile(tile, ContextCompat.getColor(activity, accent))
        row.findViewById<View>(R.id.menuRowChevron).visibility = View.VISIBLE
        row.setOnClickListener { onClick() }
    }

    /**
     * Runs [action] with the URL of the video being looked at; otherwise explains what to do. A Short plays in the
     * browsing page, not in the player, so while one is on screen its address (which follows the swipes) is the one.
     * [noVideoMessage] is what the dialog says when there is none.
     */
    private fun withWatchUrl(
        @StringRes noVideoMessage: Int = R.string.error_select_video_and_retry,
        action: (String) -> Unit,
    ) {
        val shortUrl = targets.current.url?.takeIf { UrlUtils.isShortsPage(it) }
        val url = shortUrl ?: targets.video?.url
        if (url != null && (shortUrl != null || UrlUtils.isWatchPage(url))) {
            action(url)
        } else {
            val dialog = StyledDialogs.builder(
                activity,
                StyledDialogs.header(activity, activity.getString(R.string.error_no_video), R.drawable.ic_error_24dp),
            )
                .setMessage(noVideoMessage)
                .setPositiveButton(android.R.string.ok, null)
                .create()
            StyledDialogs.show(dialog)
        }
    }

    private companion object {
        /** How strong the tint behind a badge is (0-255): about 18 percent of the accent color. */
        const val TILE_ALPHA = 0x2E

        /** The faint wash of the group color over the sleep timer row while a timer runs (about 8 percent). */
        const val WASH_ALPHA = 0x14

        /** How faint the time's pill is while the sleep timer is paused (0-1): it stands still, so it is quieter. */
        const val PAUSED_ALPHA = 0.55f

        /** The alpha (0-255) of a bar icon: normal, or dimmed (download with nothing to download). */
        const val FULL_ALPHA = 255
        const val DIMMED_ALPHA = 90
    }
}
