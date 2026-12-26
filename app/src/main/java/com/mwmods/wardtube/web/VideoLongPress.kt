// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.web

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.HapticFeedbackConstants
import android.view.View
import android.webkit.WebView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.mwmods.wardtube.R
import com.mwmods.wardtube.ui.StyledDialogs
import com.mwmods.wardtube.ui.VideoSheet
import com.mwmods.wardtube.util.PlaylistLinks
import com.mwmods.wardtube.util.ShareLinks
import com.mwmods.wardtube.util.VideoLinks
import org.json.JSONObject
import org.json.JSONTokener

/**
 * What a long press on a link or a picture does, in every page of the app. The WebView's own behaviour (the link floating
 * under the finger, or being copied) is turned off, and the link is read instead:
 *  - a YouTube video: its sheet with the "Download video" button ([VideoSheet]);
 *  - a playlist or a channel: a window that asks whether to download it;
 *  - a link of another site: a window that asks whether to download what is there (yt-dlp finds out what it is);
 *  - anything else (a YouTube page that is not a video, a bare home page, a picture): nothing.
 * A long press on plain text or in a text field is left to the system.
 *
 * Android's own hit test of the WebView says which link is under the finger, whatever the page is made of. A WebView is
 * given to [attach] before it loads its first page.
 */
class VideoLongPress(
    private val activity: AppCompatActivity,
    snackbarAnchor: View,
    /** False when the sheet must not open for [WebView] now (it is out of sight, full screen, in the small window ...). */
    private val canOpen: (WebView) -> Boolean,
    /** [url] is the address the download flow starts from; [title] is the card's, or null. */
    private val onDownload: (url: String, title: String?) -> Unit,
    /** [link] is the address to share. */
    private val onShare: (link: String, title: String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val sheet = VideoSheet(activity, snackbarAnchor)

    /** Counts the long presses: the answer of an older one (the link of a picture, the card's title) is dropped. */
    private var press = 0

    /** The open question about a list or another site's link. */
    private var question: AlertDialog? = null

    /** Takes over long presses on [view], and stops its pages from letting a link or picture be dragged. */
    fun attach(view: WebView) {
        view.setOnLongClickListener { onLongPress(view) }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching { WebViewCompat.addDocumentStartJavaScript(view, NO_DRAG_JS, setOf("*")) }
        }
    }

    /** True when the press was on a link or a picture: it is then used up, and the WebView does nothing with it. */
    private fun onLongPress(view: WebView): Boolean {
        val result = view.hitTestResult
        val type = result.type
        if (type != WebView.HitTestResult.SRC_ANCHOR_TYPE && type != WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
            return type == WebView.HitTestResult.IMAGE_TYPE
        }
        if (activity.isDestroyed || sheet.isShowing || question?.isShowing == true || !canOpen(view)) return true
        val current = ++press
        if (type == WebView.HitTestResult.SRC_ANCHOR_TYPE) {
            result.extra?.let { open(view, it, null, current) }
        } else {
            // The address of the link around a picture comes a moment later (the extra of this type is the picture's).
            val answer = Message.obtain(Handler(Looper.getMainLooper()) { message ->
                val link = message.data?.getString("url")
                if (link != null) open(view, link, message.data?.getString("title"), current)
                true
            })
            view.requestFocusNodeHref(answer)
        }
        return true
    }

    private fun showSheet(view: WebView, video: VideoLinks.Video, title: String?) {
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        sheet.show(
            video,
            title,
            onDownload = { onDownload(video.downloadUrl, title) },
            onShare = { onShare(video.shareUrl, title.orEmpty()) },
        )
    }

    /** A playlist, a channel or another site's link: the person is asked first. */
    private fun ask(view: WebView, link: ShareLinks.Link) {
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val isList = PlaylistLinks.analyze(link.url).kind == PlaylistLinks.Kind.LIST
        val heading = activity.getString(if (isList) R.string.longPressListTitle else R.string.longPressLinkTitle)
        val dialog = StyledDialogs.builder(activity, StyledDialogs.header(activity, heading))
            .setMessage(link.url.take(MAX_SHOWN_LINK))
            .setPositiveButton(R.string.download) { _, _ -> onDownload(link.url, null) }
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.omniboxCopy) { _, _ ->
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                runCatching { clipboard?.setPrimaryClip(ClipData.newPlainText("link", link.url)) }
            }
            .create()
        question = dialog
        StyledDialogs.show(dialog)
    }

    private fun open(view: WebView, link: String, focusedTitle: String?, current: Int) {
        if (current != press || activity.isDestroyed || !canOpen(view)) return
        val video = VideoLinks.parse(link)
        if (video == null) {
            ShareLinks.classify(link)?.let { ask(view, it) }
            return
        }
        var opened = false
        fun show(title: String?) {
            if (opened || current != press || activity.isDestroyed || sheet.isShowing || !canOpen(view)) return
            opened = true
            showSheet(view, video, title)
        }
        // The card's heading names the video best. The title the hit test gives is often only the picture's badge
        // (its length, or LIVE), so it is the second choice. A page that is slow to answer does not hold the sheet back.
        view.evaluateJavascript("($TITLE_JS)(${JSONObject.quote(link)})") { raw ->
            show(usable(stringOf(raw)) ?: usable(focusedTitle))
        }
        main.postDelayed({ show(usable(focusedTitle)) }, TITLE_WAIT_MS)
    }

    /** The string that [WebView.evaluateJavascript] answered (JSON text: a quoted string, or `null`). */
    private fun stringOf(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        return runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
    }

    /** A title worth showing: not empty, and not just the length or LIVE badge of a picture. */
    private fun usable(text: String?): String? {
        val title = text?.trim()?.take(MAX_TITLE) ?: return null
        return title.takeUnless { it.isEmpty() || BADGE.matches(it) }
    }

    private companion object {
        const val TITLE_WAIT_MS = 350L
        const val MAX_SHOWN_LINK = 300

        /** Links and pictures cannot be dragged, selected or raise the browser's own callout. Text stays as it is. */
        const val NO_DRAG_JS = "(function(){try{" +
            "window.addEventListener('dragstart',function(e){var t=e.target;t=t&&t.nodeType===3?t.parentNode:t;" +
            "if(t&&t.closest&&t.closest('a,img,video'))e.preventDefault();},true);" +
            "var add=function(){var s=document.createElement('style');" +
            "s.textContent='a,a *,img{-webkit-user-drag:none!important;-webkit-user-select:none!important;" +
            "-webkit-touch-callout:none!important}';(document.head||document.documentElement).appendChild(s);};" +
            "if(document.documentElement)add();else document.addEventListener('DOMContentLoaded',add);" +
            "}catch(e){}})()"
        const val MAX_TITLE = 200
        val BADGE = Regex("^(?:\\d+:)*\\d+\$|^live\$", RegexOption.IGNORE_CASE)

        /**
         * A function (self-contained: it needs nothing of the page script) that is given a video link and answers the
         * title of that video's card on the page, or an empty string. It is NouTube's `getVideoLinkTitle`: the video is
         * found by its id among the page's links (so a relative link, a playlist or tracking parameters do not matter),
         * and the heading of the card that holds one of those links is the title.
         */
        const val TITLE_JS = "function(href){try{" +
            "var CARD='ytm-media-item,ytm-compact-video-renderer,ytm-video-card-renderer,ytm-playlist-video-renderer," +
            "ytm-rich-item-renderer,ytm-video-with-context-renderer,ytm-grid-video-renderer,ytm-reel-item-renderer," +
            "ytm-shorts-lockup-view-model,ytm-shorts-lockup-view-model-v2,yt-lockup-view-model," +
            "ytd-video-renderer,ytd-grid-video-renderer,ytd-compact-video-renderer,ytd-playlist-video-renderer';" +
            "var HEAD='h3,h4,#video-title,.media-item-headline,.yt-lockup-metadata-view-model__title,.title';" +
            "function idOf(h){try{var u=new URL(h,location.href),host=u.hostname;" +
            "if(host==='youtu.be')return u.pathname.slice(1);" +
            "if(host!=='youtube.com'&&host.slice(-12)!=='.youtube.com')return '';" +
            "if(u.pathname==='/watch')return u.searchParams.get('v')||'';" +
            "var m=/^\\/(?:shorts|embed|live|v)\\/([^\\/]+)/.exec(u.pathname);return m?m[1]:'';}catch(e){return '';}}" +
            "var want=idOf(href);if(!want)return '';" +
            "var all=document.querySelectorAll('a[href]'),mine=[],i;" +
            "for(i=0;i<all.length;i++){if(idOf(all[i].getAttribute('href')||'')===want)mine.push(all[i]);}" +
            "for(i=0;i<mine.length;i++){var card=mine[i].closest(CARD);" +
            "var head=card&&card.querySelector(HEAD);var t=head&&head.textContent&&head.textContent.trim();if(t)return t;}" +
            "for(i=0;i<mine.length;i++){var t2=(mine[i].getAttribute('title')||mine[i].getAttribute('aria-label')||" +
            "mine[i].textContent||'').trim();if(t2&&!/^(?:\\d+:)*\\d+\$|^live\$/i.test(t2))return t2;}" +
            "}catch(e){}return '';}"
    }
}
