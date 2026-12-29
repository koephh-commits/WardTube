// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import androidx.annotation.ColorRes
import androidx.annotation.IdRes
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.switchmaterial.SwitchMaterial
import com.mwmods.wardtube.Prefs
import com.mwmods.wardtube.R

/**
 * Shown before a download joins the queue: why it can fail (an old download engine, the connection, the video itself) and
 * what to do then. It comes with every new download until "Don't show again" is pressed ([Prefs.downloadNoticeHidden]).
 * The switch turns on the automatic engine update ([Prefs.autoUpdateEngine]), which this same download already uses.
 *
 * A tap outside or a swipe does not close it; Cancel and Back drop the download.
 */
object DownloadNoticeSheet {

    /** How strong the tint behind a tile is (the same as the menu's tiles). */
    private const val TILE_ALPHA = 0x2E

    fun showIfNeeded(activity: Activity, onCancel: () -> Unit, onContinue: () -> Unit) {
        val prefs = Prefs(activity)
        if (prefs.downloadNoticeHidden || activity.isFinishing || activity.isDestroyed) {
            onContinue()
            return
        }
        val content = LayoutInflater.from(activity).inflate(R.layout.dialog_download_notice, null)

        fun tint(@IdRes id: Int, @ColorRes accentRes: Int) {
            val tile = content.findViewById<ImageView>(id)
            val accent = ContextCompat.getColor(activity, accentRes)
            tile.backgroundTintList = ColorStateList.valueOf((accent and 0x00FFFFFF) or (TILE_ALPHA shl 24))
            tile.imageTintList = ColorStateList.valueOf(accent)
        }
        tint(R.id.noticeHeroTile, R.color.menuAccentAmber)
        tint(R.id.noticeEngineTile, R.color.menuAccentRed)
        tint(R.id.noticeRetryTile, R.color.menuAccentBlue)
        tint(R.id.noticeVideoTile, R.color.menuAccentPurple)

        val autoUpdate = content.findViewById<SwitchMaterial>(R.id.noticeAutoUpdate)
        autoUpdate.isChecked = prefs.autoUpdateEngine
        autoUpdate.setOnCheckedChangeListener { _, on -> prefs.autoUpdateEngine = on }

        val sheet = BottomSheetDialog(activity, R.style.MenuSheetDialog)
        sheet.setContentView(content)
        sheet.setCanceledOnTouchOutside(false)
        sheet.behavior.isDraggable = false
        sheet.behavior.skipCollapsed = true
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED

        fun proceed() {
            sheet.dismiss()
            onContinue()
        }

        fun cancel() {
            sheet.dismiss()
            onCancel()
        }
        content.findViewById<View>(R.id.noticeContinue).setOnClickListener { proceed() }
        content.findViewById<View>(R.id.noticeDontShow).setOnClickListener {
            prefs.downloadNoticeHidden = true
            proceed()
        }
        content.findViewById<View>(R.id.noticeCancel).setOnClickListener { cancel() }
        sheet.setOnCancelListener { onCancel() }
        sheet.show()
    }
}
