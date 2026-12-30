// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.download

import java.util.UUID
import com.yausername.youtubedl_android.YoutubeDL
import android.widget.AbsListView
import android.annotation.SuppressLint
import com.mwmods.wardtube.ui.StyledDialogs
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.snackbar.Snackbar
import com.mwmods.wardtube.Prefs
import com.mwmods.wardtube.ui.DownloadNoticeSheet
import com.mwmods.wardtube.ui.DownloadFolderPrompt
import com.mwmods.wardtube.R
import com.mwmods.wardtube.ui.LibraryActivity
import com.mwmods.wardtube.ui.RemoteThumbnails
import com.mwmods.wardtube.util.PlaylistLinks
import com.mwmods.wardtube.util.UrlUtils
import java.util.Locale
import kotlin.math.sign
import kotlin.concurrent.thread

/** Entry point for downloads: asks for the format, then hands the job to [DownloadService] (which queues it). */
object Downloader {

    private val VIDEO_HEIGHTS = intArrayOf(0, 2160, 1440, 1080, 720, 480, 360, 240, 144)
    private val AUDIO_KBPS = intArrayOf(0, 320, 256, 192, 128, 96, 64)

    /** How strong the tint behind the play card's icon is (0-255): the same as the three-dots menu's icons. */
    private const val PLAY_TILE_ALPHA = 0x2E

    /**
     * [title] (the page title) names the job in the Library while it waits in the queue.
     *
     * A link can be one video or a list of them (a playlist, a Mix, a channel, a SoundCloud set...). A link that is known
     * to be a list, and any site this app knows nothing about, is read by yt-dlp right away, while the "Download as"
     * window is open, so that the answer is usually ready by the time the person taps Download. A list then shows its
     * videos to pick from, and every picked video becomes a download of its own.
     *
     * [onClosed] runs once the whole flow is over: cancelled, nothing to download, or queued and its message gone.
     * The share screen uses it to close itself; the browser screen has nothing to do and leaves it out.
     *
     * [direct]: [videoUrl] is a media file or stream the browser found (see [RequestHeaders]), not a page.
     */
    fun chooseAndStart(
        activity: AppCompatActivity,
        videoUrl: String,
        snackbarAnchor: android.view.View,
        title: String? = null,
        direct: Boolean = false,
        /** True once the person has accepted the warning about a plain http link (the flow then goes on as usual). */
        insecureAccepted: Boolean = false,
        /**
         * When set, the window shows a "Play in Ward Tube" card above the download choices; tapping it runs this and
         * closes the window instead of downloading (a video plays in the player, a list or channel opens as a page).
         * The share screen sets it for YouTube links.
         */
        onOpenInApp: (() -> Unit)? = null,
        // Keep this one last: callers pass it as a trailing lambda.
        onClosed: () -> Unit = {},
    ) {
        // A plain http link: nothing about it is encrypted. The person is told first and chooses to go on or cancel.
        // (Nothing is requested from the server for this, since a signed address may answer only once.)
        if (!insecureAccepted && UrlUtils.isInsecureWeb(videoUrl)) {
            val warning = StyledDialogs.builder(activity, StyledDialogs.header(activity, activity.getString(R.string.browserInsecureTitle), R.drawable.ic_lock_24dp))
                .setMessage(activity.getString(R.string.insecureDownloadMessage, RequestHeaders.display(videoUrl).take(300)))
                .setPositiveButton(R.string.browserInsecureProceed) { _, _ ->
                    chooseAndStart(
                        activity, videoUrl, snackbarAnchor, title, direct,
                        insecureAccepted = true, onOpenInApp = onOpenInApp, onClosed = onClosed,
                    )
                }
                .setNegativeButton(android.R.string.cancel) { _, _ -> onClosed() }
                .setOnCancelListener { onClosed() }
                .create()
            StyledDialogs.show(warning)
            return
        }
        val prefs = Prefs(activity)
        // A file or stream the browser found is one video by definition: nothing is read from its server before the
        // person chooses (a signed address may answer only once), and it is never offered as a list.
        val analysis = if (direct) PlaylistLinks.Analysis(PlaylistLinks.Kind.SINGLE, videoUrl) else PlaylistLinks.analyze(videoUrl)
        var probe: ListProbe? = when (analysis.kind) {
            PlaylistLinks.Kind.LIST -> ListProbe(activity, analysis.listUrl ?: analysis.videoUrl, mustBeList = true).start()
            PlaylistLinks.Kind.UNKNOWN -> ListProbe(activity, analysis.videoUrl, mustBeList = false).start()
            else -> null
        }
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_download_options, null)
        val ui = OptionsUi(
            activity, view, DownloadOptions.fromJson(prefs.downloadOptionsJson),
            showScope = analysis.kind == PlaylistLinks.Kind.VIDEO_IN_LIST,
        )
        val heading = activity.getString(when {
            onOpenInApp != null -> R.string.shareChooseTitle
            analysis.kind == PlaylistLinks.Kind.LIST -> R.string.downloadChooseList
            else -> R.string.downloadChoose
        })
        val dialog = StyledDialogs.builder(activity, StyledDialogs.header(activity, heading))
            .setView(view)
            .setPositiveButton(R.string.download) { _, _ ->
                val options = ui.read()
                prefs.downloadOptionsJson = options.copy(langs = "").toJson()
                // A video that was opened from a playlist: the person chose to download the whole list.
                if (analysis.kind == PlaylistLinks.Kind.VIDEO_IN_LIST && ui.wantsList) {
                    probe = ListProbe(activity, analysis.listUrl ?: analysis.videoUrl, mustBeList = true).start()
                }
                val reading = probe
                if (reading == null) {
                    startSingle(activity, singleUrl(analysis, videoUrl), options, snackbarAnchor, title, onClosed)
                } else {
                    val mustBeList = analysis.kind != PlaylistLinks.Kind.UNKNOWN
                    awaitList(activity, reading, mustBeList, singleUrl(analysis, videoUrl), options, snackbarAnchor, title, onClosed)
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                probe?.cancel()
                onClosed()
            }
            // The Back button closes the window too, and does what Cancel does.
            .setOnCancelListener {
                probe?.cancel()
                onClosed()
            }
            .create()
        if (onOpenInApp != null) {
            showPlayCard(activity, view, isList = analysis.kind == PlaylistLinks.Kind.LIST) {
                dialog.dismiss()
                probe?.cancel()
                onOpenInApp()
                onClosed()
            }
        }
        StyledDialogs.show(dialog)
    }

    /**
     * The "Play in Ward Tube" card at the top of the share window: a tinted icon, what it does, and an arrow, in the
     * style of the three-dots menu. A tap runs [onClick]. A list or channel says "Open" and shows the list icon.
     */
    private fun showPlayCard(activity: AppCompatActivity, root: android.view.View, isList: Boolean, onClick: () -> Unit) {
        root.findViewById<android.view.View>(R.id.sectionPlay).isVisible = true
        val row = root.findViewById<android.view.View>(R.id.playRow)
        row.findViewById<TextView>(R.id.menuRowTitle).setText(if (isList) R.string.openInApp else R.string.playInApp)
        row.findViewById<TextView>(R.id.menuRowSubtitle).apply {
            setText(if (isList) R.string.openInAppHint else R.string.playInAppHint)
            isVisible = true
        }
        val accent = ContextCompat.getColor(activity, R.color.menuAccentRed)
        row.findViewById<ImageView>(R.id.menuRowIcon).apply {
            setImageResource(if (isList) R.drawable.ic_list_24dp else R.drawable.ic_play_white_24dp)
            backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(accent, PLAY_TILE_ALPHA))
            imageTintList = ColorStateList.valueOf(accent)
        }
        row.findViewById<android.view.View>(R.id.menuRowChevron).isVisible = true
        row.setOnClickListener { onClick() }
    }

    /**
     * The link of one video. YouTube's playback position (&t=) and the playlist a video was opened from are not part of
     * the video. Other sites keep their address as it is: for them `t` may be part of what identifies the video.
     */
    private fun singleUrl(analysis: PlaylistLinks.Analysis, videoUrl: String): String = when {
        analysis.kind == PlaylistLinks.Kind.VIDEO_IN_LIST -> analysis.videoUrl
        UrlUtils.isYouTubeUrl(videoUrl) -> UrlUtils.withoutTime(videoUrl)
        else -> videoUrl
    }

    /** One video: its subtitle languages are asked first when subtitles were requested, then it joins the queue. */
    private fun startSingle(
        activity: AppCompatActivity,
        url: String,
        options: DownloadOptions,
        snackbarAnchor: android.view.View,
        title: String?,
        onClosed: () -> Unit,
    ) {
        val targets = listOf(DownloadTarget(url, title))
        if (options.wantsSubs) {
            chooseSubtitles(activity, targets, options, snackbarAnchor, onClosed)
        } else {
            enqueue(activity, targets, options, snackbarAnchor, onClosed = onClosed)
        }
    }

    // ---- Lists of videos ----

    /** Waits for what yt-dlp says about the link (a "reading" window only if it is not ready yet) and acts on it. */
    private fun awaitList(
        activity: AppCompatActivity,
        probe: ListProbe,
        mustBeList: Boolean,
        singleUrl: String,
        options: DownloadOptions,
        snackbarAnchor: android.view.View,
        title: String?,
        onClosed: () -> Unit,
    ) {
        val loading = if (probe.ready == null) {
            showLoading(activity, R.string.listLoading) {
                probe.cancel()
                onClosed()
            }
        } else {
            null
        }
        probe.whenReady { result ->
            loading?.dismiss()
            if (activity.isDestroyed) return@whenReady
            when (result) {
                is ProbeResult.Playlist -> chooseEntries(activity, result.info, options, snackbarAnchor, onClosed)
                // A link that is known to be a list but has no video in it: say so instead of starting a job that
                // would make yt-dlp download the whole page as one file.
                ProbeResult.Single ->
                    if (mustBeList) {
                        Snackbar.make(snackbarAnchor, R.string.listEmpty, Snackbar.LENGTH_LONG).thenClose(onClosed).show()
                    } else {
                        startSingle(activity, singleUrl, options, snackbarAnchor, title, onClosed)
                    }
                is ProbeResult.Failed ->
                    Snackbar.make(snackbarAnchor, R.string.listFetchFailed, Snackbar.LENGTH_LONG).thenClose(onClosed).show()
            }
        }
    }

    /**
     * The videos of a list, one row each (picture with its length, title, channel, tick box), none ticked at first. Rows
     * appear a page at a time as the person scrolls; "Select all" ticks the whole list, also the rows not shown yet. The list is the dialog's own ListView, which reuses its rows.
     */
    private fun chooseEntries(
        activity: AppCompatActivity,
        info: PlaylistInfo,
        options: DownloadOptions,
        snackbarAnchor: android.view.View,
        onClosed: () -> Unit,
    ) {
        val app = activity.applicationContext
        val entries = ArrayList(info.entries)
        var checked = BooleanArray(entries.size)
        // Whether the list has videos that were not read yet.
        var partial = info.truncated
        var readingId: String? = null
        // "Select all" is waiting for the whole list: Download waits too, so it cannot take only a part.
        var selectingAll = false
        var closed = false
        // What waits for the read of the whole list.
        val afterRead = ArrayList<() -> Unit>()
        val adapter = EntryAdapter(activity, entries, { checked }, minOf(entries.size, PlaylistLister.PAGE_SIZE))

        val name = info.title.ifBlank { activity.getString(R.string.listChoose) }
        val header = StyledDialogs.header(activity, name, R.drawable.ic_list_24dp)
        // The title, and under it a line that always says how much of the list is on screen.
        val statusRow = LayoutInflater.from(activity).inflate(R.layout.view_list_status, null)
        val statusText = statusRow.findViewById<TextView>(R.id.tvListStatus)
        val statusBar = statusRow.findViewById<ProgressBar>(R.id.pbListStatus)
        val top = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(header)
            addView(statusRow)
        }
        val select = header.findViewById<Button>(R.id.btnDownloadSelect).apply {
            isVisible = true
            setText(R.string.listSelectAll)
        }
        val clear = header.findViewById<Button>(R.id.btnDownloadClear).apply {
            isVisible = true
            setText(R.string.listClearAll)
        }
        fun close() {
            closed = true
            readingId?.let { id -> runCatching { YoutubeDL.getInstance().destroyProcessById(id) } }
            onClosed()
        }
        val dialog = StyledDialogs.builder(activity, top)
            // No click listener here: a dialog closes after a click on an item when it is given one.
            .setAdapter(adapter, null)
            .setPositiveButton(R.string.download) { _, _ ->
                val chosen = entries.filterIndexed { i, _ -> checked[i] }
                closed = true
                readingId?.let { id -> runCatching { YoutubeDL.getInstance().destroyProcessById(id) } }
                if (chosen.isEmpty()) {
                    Snackbar.make(snackbarAnchor, R.string.listPickOne, Snackbar.LENGTH_LONG).thenClose(onClosed).show()
                } else {
                    val targets = chosen.map { DownloadTarget(it.url, it.title.ifBlank { null }, it.item) }
                    if (options.wantsSubs) {
                        chooseSubtitles(activity, targets, options, snackbarAnchor, onClosed)
                    } else {
                        enqueue(activity, targets, options, snackbarAnchor, onClosed = onClosed)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> close() }
            .setOnCancelListener { close() }
            .create()

        fun refresh() {
            val count = checked.count { it }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                text = activity.getString(R.string.listDownloadCount, count)
                isEnabled = count > 0 && !selectingAll
            }
            val shown = adapter.count
            val total = if (partial) info.total else entries.size
            statusText.text = when {
                readingId != null -> activity.getString(R.string.listStatusReading, shown)
                !partial && shown >= entries.size -> activity.getString(R.string.listStatusAll, shown)
                total > 0 -> activity.getString(R.string.listShownOf, shown, maxOf(total, shown))
                else -> activity.getString(R.string.listShownMore, shown)
            }
            // Runs while the list is being read; otherwise shows how much of it is on screen.
            statusBar.isIndeterminate = readingId != null
            statusBar.isVisible = readingId != null || total > 0
            statusBar.max = maxOf(total, shown, 1)
            statusBar.progress = shown
            select.isEnabled = partial || count < checked.size
            select.alpha = if (select.isEnabled) 1f else 0.4f
            clear.isEnabled = count > 0
            clear.alpha = if (clear.isEnabled) 1f else 0.4f
        }
        // Reads the whole list once, keeping the ticks, then runs [then].
        fun readAll(then: () -> Unit) {
            if (!partial) {
                then()
                return
            }
            afterRead += then
            if (readingId != null) return
            val id = UUID.randomUUID().toString()
            readingId = id
            refresh()
            thread(name = "wardtube-list-all") {
                val result = runCatching {
                    PlaylistLister.fetch(app, info.url, id, PlaylistLister.fullLimit(info.url))
                }.getOrNull()
                activity.runOnUiThread {
                    if (closed || activity.isDestroyed) return@runOnUiThread
                    readingId = null
                    val full = (result as? ProbeResult.Playlist)?.info
                    if (full == null) {
                        afterRead.clear()
                        selectingAll = false
                        Toast.makeText(activity, R.string.listFetchFailed, Toast.LENGTH_LONG).show()
                        refresh()
                        return@runOnUiThread
                    }
                    val ticked = entries.filterIndexed { i, _ -> checked[i] }.map { it.url to it.item }.toHashSet()
                    entries.clear()
                    entries.addAll(full.entries)
                    checked = BooleanArray(entries.size) { (entries[it].url to entries[it].item) in ticked }
                    partial = false
                    adapter.shown = minOf(adapter.shown, entries.size)
                    adapter.notifyDataSetChanged()
                    if (full.truncated) {
                        Toast.makeText(activity, activity.getString(R.string.listTruncated, entries.size), Toast.LENGTH_LONG).show()
                    }
                    val waiting = afterRead.toList()
                    afterRead.clear()
                    waiting.forEach { it() }
                    refresh()
                }
            }
        }

        fun showMore() {
            val next = minOf(entries.size, adapter.shown + PlaylistLister.PAGE_SIZE)
            if (next == adapter.shown) return
            adapter.shown = next
            adapter.notifyDataSetChanged()
            refresh()
        }

        // "Select all" before the whole list is on screen: ask which videos are meant.
        fun askSelectAll() {
            val shown = adapter.count
            if (!partial && shown >= entries.size) {
                checked.fill(true)
                adapter.notifyDataSetChanged()
                refresh()
                return
            }
            val total = if (partial) info.total else entries.size
            val body = LayoutInflater.from(activity).inflate(R.layout.dialog_select_all, null)
            val question = StyledDialogs.builder(activity, StyledDialogs.header(activity, activity.getString(R.string.listSelectAll), R.drawable.ic_list_24dp))
                .setView(body)
                .create()
            body.findViewById<TextView>(R.id.tvSelectMessage).text = activity.getString(R.string.listNotLoaded, shown)
            fun tick(limit: Int) {
                for (i in 0 until minOf(limit, checked.size)) checked[i] = true
                adapter.notifyDataSetChanged()
                refresh()
            }
            body.findViewById<Button>(R.id.btnSelectShown).apply {
                text = activity.getString(R.string.listSelectShown, shown)
                setOnClickListener {
                    question.dismiss()
                    tick(shown)
                }
            }
            body.findViewById<Button>(R.id.btnSelectEverything).apply {
                text = if (total > shown) {
                    activity.getString(R.string.listSelectEverythingCount, total)
                } else {
                    activity.getString(R.string.listSelectEverything)
                }
                setOnClickListener {
                    question.dismiss()
                    selectingAll = true
                    // Every row is put on screen and ticked, with no scrolling needed.
                    readAll {
                        if (selectingAll) {
                            selectingAll = false
                            adapter.shown = entries.size
                            tick(entries.size)
                        }
                    }
                }
            }
            body.findViewById<Button>(R.id.btnSelectCancel).setOnClickListener { question.dismiss() }
            StyledDialogs.show(question)
        }

        dialog.setOnShowListener {
            dialog.listView.divider = null
            dialog.listView.setOnItemClickListener { _, _, position, _ ->
                checked[position] = !checked[position]
                adapter.notifyDataSetChanged()
                refresh()
            }
            fun tickAll(value: Boolean) {
                checked.fill(value)
                adapter.notifyDataSetChanged()
                refresh()
            }
            select.setOnClickListener { askSelectAll() }
            clear.setOnClickListener {
                selectingAll = false
                tickAll(false)
            }
            dialog.listView.setOnScrollListener(object : AbsListView.OnScrollListener {
                // Set by a finger only, so a failed read is not asked again by a redraw of the list.
                private var moved = false
                override fun onScrollStateChanged(view: AbsListView, state: Int) {
                    if (state != AbsListView.OnScrollListener.SCROLL_STATE_IDLE) moved = true
                }
                override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) {
                    if (visible == 0 || first + visible < total - 3) return
                    if (partial) {
                        if (moved && readingId == null) {
                            moved = false
                            readAll { view.post { showMore() } }
                        }
                    } else if (adapter.shown < entries.size) {
                        view.post { showMore() }
                    }
                }
            })
            DragSelect(dialog.listView, { checked }) {
                // Only the ticks on screen are repainted: binding the rows again, pictures and all, made dragging stutter.
                val list = dialog.listView
                for (i in 0 until list.childCount) {
                    val position = list.firstVisiblePosition + i
                    if (position in checked.indices) paintTick(list.getChildAt(i), checked[position])
                }
                refresh()
            }.attach()
            refresh()
        }
        StyledDialogs.show(dialog)
    }

    /**
     * Many rows with one finger: a long press on a row ticks it (or unticks a ticked one), and moving the finger on,
     * without lifting it, does the same to every row up to the one under it. Moving back gives the rows left behind
     * what they had. Near the top or the bottom edge the list scrolls by itself.
     */
    private class DragSelect(
        private val list: ListView,
        private val ticks: () -> BooleanArray,
        private val changed: () -> Unit,
    ) : Runnable {
        // Read each time: the array is replaced when the whole list arrives.
        private val checked: BooleanArray get() = ticks()
        private var anchor = -1
        private var value = false
        private var before = BooleanArray(0)
        private var x = 0
        private var y = 0
        private var lastFrame = 0L
        private var pending = 0f

        @SuppressLint("ClickableViewAccessibility")
        fun attach() {
            list.setOnItemLongClickListener { _, _, position, _ ->
                anchor = position
                value = !checked[position]
                before = checked.copyOf()
                list.parent?.requestDisallowInterceptTouchEvent(true)
                extendTo(position)
                list.removeCallbacks(this)
                lastFrame = 0L
                pending = 0f
                list.postOnAnimation(this)
                true
            }
            list.setOnTouchListener { _, event ->
                x = event.x.toInt()
                y = event.y.toInt()
                if (anchor < 0) return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_MOVE -> extendUnderFinger()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        anchor = -1
                        list.removeCallbacks(this)
                        list.isPressed = false
                        for (i in 0 until list.childCount) list.getChildAt(i).isPressed = false
                    }
                }
                true
            }
        }

        /**
         * Scrolls while the finger is held near an edge, once per screen frame. The nearer the edge the faster, and the
         * distance follows the time that passed, so a late frame does not slow the scrolling down.
         */
        override fun run() {
            if (anchor < 0 || !list.isAttachedToWindow) return
            val now = AnimationUtils.currentAnimationTimeMillis()
            val elapsed = if (lastFrame == 0L) 0L else (now - lastFrame).coerceAtMost(50L)
            lastFrame = now
            val edge = (list.height / 5f).coerceAtLeast(1f)
            val depth = when {
                y < edge -> -((edge - y) / edge).coerceAtMost(1f)
                y > list.height - edge -> ((y - (list.height - edge)) / edge).coerceAtMost(1f)
                else -> 0f
            }
            if (depth == 0f) {
                pending = 0f
            } else {
                // From about 60 dp a second at the inner side of the edge zone to 900 dp a second at the very edge.
                val speed = (60f + 840f * depth * depth) * list.resources.displayMetrics.density
                pending += sign(depth) * speed * elapsed / 1000f
                val pixels = pending.toInt() // whole pixels now, the rest with the next frame
                if (pixels != 0) {
                    pending -= pixels
                    list.scrollListBy(pixels)
                    extendUnderFinger()
                }
            }
            list.postOnAnimation(this)
        }

        private fun extendUnderFinger() {
            val position = list.pointToPosition(x.coerceIn(1, maxOf(1, list.width - 1)), y.coerceIn(1, maxOf(1, list.height - 1)))
            if (position != ListView.INVALID_POSITION) extendTo(position)
        }

        private fun extendTo(position: Int) {
            val range = minOf(anchor, position)..maxOf(anchor, position)
            var differs = false
            for (i in checked.indices) {
                val next = if (i in range) value else before.getOrElse(i) { checked[i] }
                if (checked[i] != next) {
                    checked[i] = next
                    differs = true
                }
            }
            if (differs) changed()
        }
    }

    /** A row for each video of a list. [checked] is shared with the dialog, which flips it and asks for a redraw. */
    private class EntryAdapter(
        private val context: Context,
        private val entries: List<PlaylistEntry>,
        private val ticks: () -> BooleanArray,
        var shown: Int,
    ) : BaseAdapter() {

        override fun getCount(): Int = shown
        override fun getItem(position: Int): Any = entries[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: android.view.View?, parent: ViewGroup): android.view.View {
            val row = convertView ?: LayoutInflater.from(context).inflate(R.layout.item_playlist_entry, parent, false)
            val entry = entries[position]
            val ticked = ticks()[position]

            paintTick(row, ticked)
            row.findViewById<TextView>(R.id.tvEntryTitle).text = entry.title.ifBlank { entry.url }
            row.findViewById<TextView>(R.id.tvEntryMeta).apply {
                text = entry.uploader
                isVisible = entry.uploader.isNotBlank()
            }
            row.findViewById<TextView>(R.id.tvEntryDuration).apply {
                text = formatDuration(entry.durationSec)
                isVisible = entry.durationSec > 0
            }

            // The play icon shows until the picture arrives, and stays when the video has none.
            val thumb = row.findViewById<ImageView>(R.id.ivThumb)
            val icon = row.findViewById<android.view.View>(R.id.ivEntryIcon)
            RemoteThumbnails.load(entry.thumbnail, thumb) { shown ->
                thumb.isVisible = shown
                icon.isVisible = !shown
            }
            return row
        }
    }

    /** A row's tick. A video that is not ticked fades, so what will be downloaded stands out. */
    private fun paintTick(row: android.view.View, ticked: Boolean) {
        row.findViewById<CheckBox>(R.id.cbEntry).isChecked = ticked
        row.alpha = if (ticked) 1f else 0.5f
        row.isActivated = ticked
    }

    private fun formatDuration(seconds: Int): String {
        val h = seconds / 3600
        val m = seconds % 3600 / 60
        val s = seconds % 60
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s) else String.format(Locale.ROOT, "%d:%02d", m, s)
    }

    /** A window with a turning ring and [text], closed only by Cancel: a stray tap or the Back button must not throw the work away. */
    private fun showLoading(activity: AppCompatActivity, @StringRes text: Int, onCancel: () -> Unit): AlertDialog {
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_download_loading, null)
        view.findViewById<TextView>(R.id.tvDownloadLoading).setText(text)
        // The ring stops when the screen goes off and does not start again by itself: hiding it and showing it does that.
        val ring = view.findViewById<android.view.View>(R.id.ringDownloadLoading)
        view.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
            if (focused) {
                ring.visibility = android.view.View.INVISIBLE
                ring.visibility = android.view.View.VISIBLE
            }
        }
        val dialog = StyledDialogs.builder(activity)
            .setView(view)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> onCancel() }
            .create()
        StyledDialogs.show(dialog)
        return dialog
    }

    /** The "Download" dialog: type, then only the settings that matter for that type. */
    private class OptionsUi(
        private val activity: AppCompatActivity,
        root: android.view.View,
        initial: DownloadOptions,
        showScope: Boolean = false,
    ) {
        private val chipScope = root.findViewById<ChipGroup>(R.id.chipScope)
        private val chipKind = root.findViewById<RadioGroup>(R.id.chipKind)
        private val chipContainer = root.findViewById<ChipGroup>(R.id.chipContainer)
        private val chipCodec = root.findViewById<ChipGroup>(R.id.chipCodec)
        private val chipAudio = root.findViewById<ChipGroup>(R.id.chipAudioFormat)
        private val chipSub = root.findViewById<ChipGroup>(R.id.chipSubFormat)
        private val spVideo = root.findViewById<Spinner>(R.id.spVideoQuality)
        private val spAudio = root.findViewById<Spinner>(R.id.spAudioQuality)
        private val cbSubs = root.findViewById<CompoundButton>(R.id.cbWithSubs)

        private val sectionVideo = root.findViewById<android.view.View>(R.id.sectionVideo)
        private val sectionCodec = root.findViewById<android.view.View>(R.id.sectionCodec)
        private val sectionAudio = root.findViewById<android.view.View>(R.id.sectionAudio)
        private val sectionAudioQuality = root.findViewById<android.view.View>(R.id.sectionAudioQuality)
        private val lossless = root.findViewById<android.view.View>(R.id.tvLossless)
        private val sectionSubFormat = root.findViewById<android.view.View>(R.id.sectionSubFormat)

        // A plain file is not something to choose in this window.
        private val kinds = MediaKind.entries.filter { it != MediaKind.FILE }
        private val containers = VideoContainer.entries
        private val audioCodecs = AudioCodec.entries
        private val subFormats = listOf("srt", "lrc")

        /** The video was opened from a playlist and the person picked the whole playlist instead of the one video. */
        val wantsList: Boolean get() = scopeShown && selectedIndex(chipScope) == 1
        private val scopeShown = showScope

        init {
            root.findViewById<android.view.View>(R.id.sectionScope).isVisible = showScope
            fill(chipScope, listOf(
                activity.getString(R.string.optScopeVideo),
                activity.getString(R.string.optScopeList),
            ), 0)
            fillKinds(kinds.indexOf(initial.kind))
            fill(chipContainer, containers.map { it.label }, containers.indexOf(initial.container))
            fill(chipCodec, listOf(
                activity.getString(R.string.optCodecCompatible),
                activity.getString(R.string.optCodecBest),
            ), if (initial.compatibleCodec) 0 else 1)
            fill(chipAudio, audioCodecs.map { it.label }, audioCodecs.indexOf(initial.audioCodec))
            evenColumns(chipAudio, 4)
            evenColumns(chipContainer, containers.size)
            fill(chipSub, subFormats.map { it.uppercase() }, subFormats.indexOf(initial.subFormat).coerceAtLeast(0))

            spVideo.adapter = spinnerAdapter(spVideo, VIDEO_HEIGHTS.map {
                if (it == 0) activity.getString(R.string.optBest) else "${it}p"
            })
            spVideo.setSelection(VIDEO_HEIGHTS.indexOf(initial.maxHeight).takeIf { it >= 0 } ?: 4)
            spAudio.adapter = spinnerAdapter(spAudio, AUDIO_KBPS.map {
                if (it == 0) activity.getString(R.string.optBest) else "$it kbps"
            })
            spAudio.setSelection(AUDIO_KBPS.indexOf(initial.audioKbps).coerceAtLeast(0))
            cbSubs.isChecked = initial.withSubs

            val refresh = { updateVisibility() }
            chipKind.setOnCheckedChangeListener { _, _ -> refresh() }
            chipContainer.setOnCheckedStateChangeListener { _, _ -> refresh() }
            chipAudio.setOnCheckedStateChangeListener { _, _ -> refresh() }
            cbSubs.setOnCheckedChangeListener { _, _ -> refresh() }
            updateVisibility()
        }

        /** The quality field and its list: rounded rows, the picked one tinted and ticked. */
        private fun spinnerAdapter(spinner: Spinner, items: List<String>) =
            object : ArrayAdapter<String>(activity, R.layout.item_dl_quality_selected, items) {
                override fun getDropDownView(position: Int, convertView: android.view.View?, parent: ViewGroup): android.view.View {
                    val row = (convertView
                        ?: LayoutInflater.from(activity).inflate(R.layout.item_dl_quality, parent, false)) as TextView
                    val picked = position == spinner.selectedItemPosition
                    row.text = items[position]
                    row.isActivated = picked
                    row.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, if (picked) R.drawable.ic_check_24dp else 0, 0)
                    return row
                }
            }

        private fun fill(group: ChipGroup, labels: List<String>, selected: Int) {
            labels.forEachIndexed { index, label ->
                val chip = LayoutInflater.from(activity).inflate(R.layout.chip_download, group, false) as Chip
                chip.id = android.view.View.generateViewId()
                chip.text = label
                chip.tag = index
                group.addView(chip)
                if (index == selected) group.check(chip.id)
            }
        }

        /** The type switch: three equal parts, each with its picture. */
        private fun fillKinds(selected: Int) {
            kinds.forEachIndexed { index, kind ->
                val part = LayoutInflater.from(activity).inflate(R.layout.item_dl_kind, chipKind, false) as RadioButton
                part.id = android.view.View.generateViewId()
                part.tag = index
                part.setText(when (kind) {
                    MediaKind.AUDIO -> R.string.optKindAudio
                    MediaKind.SUBS -> R.string.optKindSubs
                    else -> R.string.optKindVideo
                })
                part.setCompoundDrawablesRelativeWithIntrinsicBounds(0, when (kind) {
                    MediaKind.AUDIO -> R.drawable.ic_music_note_24dp
                    MediaKind.SUBS -> R.drawable.ic_subtitles_24dp
                    else -> R.drawable.ic_videocam_24dp
                }, 0, 0)
                chipKind.addView(part)
                if (index == selected) chipKind.check(part.id)
            }
        }

        /** Gives the chips of [group] one width, [columns] to a line, so they stand in a straight grid. */
        private fun evenColumns(group: ChipGroup, columns: Int) {
            group.doOnLayout {
                val width = (group.width - group.chipSpacingHorizontal * (columns - 1)) / columns
                group.post {
                    for (i in 0 until group.childCount) {
                        val chip = group.getChildAt(i)
                        chip.layoutParams = chip.layoutParams.apply { this.width = width }
                    }
                }
            }
        }

        private fun selectedIndex(group: RadioGroup): Int =
            (group.findViewById<RadioButton>(group.checkedRadioButtonId)?.tag as? Int) ?: 0

        private fun selectedIndex(group: ChipGroup): Int =
            (group.findViewById<Chip>(group.checkedChipId)?.tag as? Int) ?: 0

        private fun updateVisibility() {
            val kind = kinds[selectedIndex(chipKind)]
            val video = kind == MediaKind.VIDEO
            val audio = kind == MediaKind.AUDIO
            sectionVideo.isVisible = video
            // WebM fixes its own codecs, so the codec choice only matters for MP4 / MKV.
            sectionCodec.isVisible = video && containers[selectedIndex(chipContainer)] != VideoContainer.WEBM
            sectionAudio.isVisible = audio
            val lossy = audioCodecs[selectedIndex(chipAudio)].lossy
            sectionAudioQuality.isVisible = audio && lossy
            lossless.isVisible = audio && !lossy
            // For "subtitles only" the checkbox is pointless: the format is always asked.
            cbSubs.isVisible = kind != MediaKind.SUBS
            sectionSubFormat.isVisible = kind == MediaKind.SUBS || cbSubs.isChecked
        }

        fun read(): DownloadOptions = DownloadOptions(
            kind = kinds[selectedIndex(chipKind)],
            maxHeight = VIDEO_HEIGHTS[spVideo.selectedItemPosition.coerceIn(0, VIDEO_HEIGHTS.size - 1)],
            container = containers[selectedIndex(chipContainer)],
            compatibleCodec = selectedIndex(chipCodec) == 0,
            audioCodec = audioCodecs[selectedIndex(chipAudio)],
            audioKbps = AUDIO_KBPS[spAudio.selectedItemPosition.coerceIn(0, AUDIO_KBPS.size - 1)],
            subFormat = subFormats[selectedIndex(chipSub)],
            withSubs = cbSubs.isChecked,
        )
    }

    private fun enqueue(
        activity: AppCompatActivity,
        targets: List<DownloadTarget>,
        options: DownloadOptions,
        snackbarAnchor: android.view.View,
        message: Int = R.string.downloadQueued,
        onClosed: () -> Unit = {},
    ) {
        // Until "Don't show again" is pressed, the person is told first why a download can fail. The download joins the
        // queue only when they go on; Cancel or Back drops it.
        DownloadNoticeSheet.showIfNeeded(activity, onCancel = onClosed) {
            DownloadFolderPrompt.ensureChosen(activity, onCancel = onClosed) {
                addToQueue(activity, targets, options, snackbarAnchor, message, onClosed)
            }
        }
    }

    private fun addToQueue(
        activity: AppCompatActivity,
        targets: List<DownloadTarget>,
        options: DownloadOptions,
        snackbarAnchor: android.view.View,
        message: Int,
        onClosed: () -> Unit,
    ) {
        val text = if (targets.size > 1) {
            DownloadService.startMany(activity, targets, options)
            activity.getString(R.string.downloadQueuedMany, targets.size)
        } else {
            val target = targets[0]
            DownloadService.start(activity, target.url, options, target.title, target.item)
            activity.getString(message)
        }
        Snackbar.make(snackbarAnchor, text, Snackbar.LENGTH_LONG)
            .setAction(R.string.library) { activity.startActivity(Intent(activity, LibraryActivity::class.java)) }
            .thenClose(onClosed)
            .show()
    }

    /** Runs [onClosed] when this message disappears (timeout, swipe, its action, or another message replacing it). */
    private fun Snackbar.thenClose(onClosed: () -> Unit): Snackbar = addCallback(object : Snackbar.Callback() {
        override fun onDismissed(transientBottomBar: Snackbar?, event: Int) = onClosed()
    })

    /**
     * Second step for subtitles: reads which languages the video has, then lets the user tick the ones they want.
     * For several videos (a playlist) the languages of the first one are offered and apply to all of them.
     */
    private fun chooseSubtitles(
        activity: AppCompatActivity,
        targets: List<DownloadTarget>,
        options: DownloadOptions,
        snackbarAnchor: android.view.View,
        onClosed: () -> Unit,
    ) {
        var cancelled = false
        val loading = showLoading(activity, R.string.subsLoading) {
            cancelled = true
            onClosed()
        }

        val app = activity.applicationContext
        val first = targets[0]
        thread(name = "wardtube-subtitle-list") {
            val fetched = runCatching { SubtitleLister.fetch(app, first.url, first.item) }
            activity.runOnUiThread {
                if (cancelled || activity.isDestroyed) return@runOnUiThread
                loading.dismiss()
                val list = fetched.getOrNull()
                val withoutSubs = options.copy(withSubs = false, langs = "")
                when {
                    // Subtitles only: with no subtitles there is nothing to download, so say why.
                    list == null && options.isSubsOnly ->
                        Snackbar.make(snackbarAnchor, R.string.subsFetchFailed, Snackbar.LENGTH_LONG)
                            .thenClose(onClosed).show()
                    list != null && list.isEmpty() && options.isSubsOnly ->
                        Snackbar.make(snackbarAnchor, R.string.subsNotAvailable, Snackbar.LENGTH_LONG)
                            .thenClose(onClosed).show()
                    // A video / audio download with "also download subtitles": the subtitles are a bonus, so the
                    // download goes on without them instead of being dropped.
                    list == null -> enqueue(activity, targets, withoutSubs, snackbarAnchor, R.string.subsFetchFailedContinue, onClosed)
                    list.isEmpty() -> enqueue(activity, targets, withoutSubs, snackbarAnchor, R.string.subsNoneContinue, onClosed)
                    else -> showSubtitleChoices(activity, targets, options, snackbarAnchor, list, onClosed)
                }
            }
        }
    }

    private fun showSubtitleChoices(
        activity: AppCompatActivity,
        targets: List<DownloadTarget>,
        options: DownloadOptions,
        snackbarAnchor: android.view.View,
        tracks: List<SubtitleOption>,
        onClosed: () -> Unit,
    ) {
        // Pre-tick the first track so one tap on "Download" is enough for the common case.
        val checked = BooleanArray(tracks.size).also { it[0] = true }
        val adapter = SubtitleAdapter(activity, tracks, checked)
        val dialog = StyledDialogs.builder(activity, StyledDialogs.header(activity, activity.getString(R.string.subsChoose), R.drawable.ic_subtitles_24dp))
            // No click listener here: a dialog closes after a click on an item when it is given one.
            .setAdapter(adapter, null)
            .setPositiveButton(R.string.download) { _, _ ->
                val langs = tracks.filterIndexed { i, _ -> checked[i] }.joinToString(",") { it.code }
                if (langs.isEmpty() && options.isSubsOnly) {
                    Snackbar.make(snackbarAnchor, R.string.subsPickOne, Snackbar.LENGTH_LONG)
                        .thenClose(onClosed).show()
                } else if (langs.isEmpty()) {
                    // Video / audio with no language ticked: download it without subtitles.
                    enqueue(
                        activity, targets, options.copy(withSubs = false, langs = ""), snackbarAnchor,
                        R.string.subsSkipped, onClosed
                    )
                } else {
                    enqueue(activity, targets, options.copy(langs = langs), snackbarAnchor, onClosed = onClosed)
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> onClosed() }
            .setOnCancelListener { onClosed() }
            .create()
        dialog.setOnShowListener {
            dialog.listView.divider = null
            dialog.listView.setOnItemClickListener { _, _, position, _ ->
                checked[position] = !checked[position]
                adapter.notifyDataSetChanged()
            }
        }
        StyledDialogs.show(dialog)
    }

    /** A row for each subtitle language. [checked] is shared with the dialog, which flips it and asks for a redraw. */
    private class SubtitleAdapter(
        private val context: Context,
        private val tracks: List<SubtitleOption>,
        private val checked: BooleanArray,
    ) : BaseAdapter() {

        override fun getCount(): Int = tracks.size
        override fun getItem(position: Int): Any = tracks[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: android.view.View?, parent: ViewGroup): android.view.View {
            val row = convertView ?: LayoutInflater.from(context).inflate(R.layout.item_dl_sub, parent, false)
            val track = tracks[position]
            val ticked = checked[position]
            row.findViewById<TextView>(R.id.tvSubName).text = track.languageName
            row.findViewById<TextView>(R.id.tvSubKind).setText(when (track.kind) {
                SubtitleOption.Kind.MANUAL -> R.string.subsManual
                SubtitleOption.Kind.AUTO -> R.string.subsAuto
                SubtitleOption.Kind.AUTO_TRANSLATED -> R.string.subsAutoTranslated
            })
            row.findViewById<ImageView>(R.id.ivSubTick).visibility =
                if (ticked) android.view.View.VISIBLE else android.view.View.INVISIBLE
            row.isActivated = ticked
            row.isSelected = ticked
            return row
        }
    }

    /** Manual engine update (menu). Reports the result in a snackbar. */
    fun updateEngine(activity: AppCompatActivity, snackbarAnchor: android.view.View) {
        Snackbar.make(snackbarAnchor, R.string.engineUpdating, Snackbar.LENGTH_SHORT).show()
        val app = activity.applicationContext
        thread(name = "wardtube-engine-update") {
            val ok = YtDlpEngine.update(app)
            activity.runOnUiThread {
                if (activity.isDestroyed) return@runOnUiThread
                val message = if (ok) R.string.engineUpdated else R.string.engineUpdateFailed
                Snackbar.make(snackbarAnchor, message, Snackbar.LENGTH_LONG).show()
            }
        }
    }
}
