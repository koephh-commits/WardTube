// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.ui

import android.net.Uri
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.mwmods.wardtube.R
import com.mwmods.wardtube.util.DownloadFolder

/** The "where to save" question, asked once, before the first download. */
object DownloadFolderPrompt {

    /** The system's folder picker is open: the share screen must not close itself for being covered by it. */
    var picking = false
        private set

    fun ensureChosen(activity: AppCompatActivity, onCancel: () -> Unit = {}, proceed: () -> Unit) {
        if (DownloadFolder.isDecided(activity)) {
            proceed()
            return
        }
        val header = StyledDialogs.header(activity, activity.getString(R.string.folderAskTitle))
        val dialog = StyledDialogs.builder(activity, header)
            .setMessage(R.string.folderAskMessage)
            .setNegativeButton(R.string.folderDefault) { _, _ ->
                runCatching { DownloadFolder.useDefault(activity) }
                proceed()
            }
            .setPositiveButton(R.string.folderPick) { _, _ ->
                pick(activity) { chosen ->
                    // Left the picker without a folder: the question comes back.
                    if (chosen) proceed() else ensureChosen(activity, onCancel, proceed)
                }
            }
            .setOnCancelListener { onCancel() }
            .create()
        StyledDialogs.show(dialog)
    }

    private fun pick(activity: AppCompatActivity, done: (Boolean) -> Unit) {
        lateinit var launcher: ActivityResultLauncher<Uri?>
        launcher = activity.activityResultRegistry.register(
            "wt.downloadFolder." + System.nanoTime(), ActivityResultContracts.OpenDocumentTree(),
        ) { tree ->
            picking = false
            launcher.unregister()
            done(tree != null && DownloadFolder.use(activity, tree))
        }
        picking = true
        try {
            launcher.launch(null)
        } catch (e: Exception) {
            picking = false
            launcher.unregister()
            Toast.makeText(activity, R.string.folderFailed, Toast.LENGTH_LONG).show()
            done(false)
        }
    }
}
