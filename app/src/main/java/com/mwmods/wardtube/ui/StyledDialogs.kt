package com.mwmods.wardtube.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mwmods.wardtube.R

/** The shared look of the windows about downloading: the download flow, the browser's, and the Library's. */
object StyledDialogs {

    /** The head of a window: a tinted badge with [icon], and [title]. */
    fun header(context: Context, title: CharSequence, @DrawableRes icon: Int = R.drawable.ic_download_24dp): View {
        val header = LayoutInflater.from(context).inflate(R.layout.dialog_download_title, null)
        header.findViewById<TextView>(R.id.tvDownloadTitle).text = title
        header.findViewById<ImageView>(R.id.ivDownloadBadge).setImageResource(icon)
        return header
    }

    fun builder(context: Context, header: View? = null): MaterialAlertDialogBuilder =
        MaterialAlertDialogBuilder(context, R.style.DownloadDialog)
            .setCustomTitle(header)
            .setBackground(ContextCompat.getDrawable(context, R.drawable.bg_dl_dialog))

    /**
     * Shows a window. It closes by its buttons or the Back button, never by a tap outside, which must not drop the
     * choices being made. (Not setCancelable(false): that would turn Back off too.)
     */
    fun show(dialog: AlertDialog) {
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        stretchButtons(dialog)
    }

    /** The buttons of a window share its width equally. */
    private fun stretchButtons(dialog: AlertDialog) {
        val bar = dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.parent as? LinearLayout ?: return
        for (i in 0 until bar.childCount) {
            val child = bar.getChildAt(i)
            if (child !is Button) {
                // The empty space would take a part of the width.
                child.isVisible = false
            } else if (child.isVisible) {
                child.layoutParams = (child.layoutParams as LinearLayout.LayoutParams).apply {
                    width = 0
                    weight = 1f
                }
            }
        }
    }
}
