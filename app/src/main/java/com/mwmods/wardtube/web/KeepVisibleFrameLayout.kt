// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.web

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout

/**
 * The container of the system full-screen video (the view WebView hands to onShowCustomView), made to stay "visible" to
 * Chromium while the app is in the background, the way [BackgroundWebView] does for the page itself.
 *
 * When a video goes full screen, WebView moves the page's drawing into its own internal full-screen view and leaves the original
 * WebView behind with every callback turned off. From then on [BackgroundWebView.onWindowVisibilityChanged] is never called, so
 * turning the screen off told Chromium that the page was hidden and it paused the video. This container sits between the window
 * and that full-screen view: while [keepVisible] is true the window's visibility change is passed down as "visible" instead.
 */
class KeepVisibleFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    var keepVisible: Boolean = false

    /** While a video is full screen: takes each touch first and decides what of it reaches the video. */
    var touchFilter: ((MotionEvent) -> Boolean)? = null

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean = touchFilter?.invoke(ev) ?: passTouch(ev)

    /** The dispatch without the filter. */
    fun passTouch(ev: MotionEvent): Boolean = super.dispatchTouchEvent(ev)

    override fun dispatchWindowVisibilityChanged(visibility: Int) {
        super.dispatchWindowVisibilityChanged(if (keepVisible) View.VISIBLE else visibility)
    }
}
