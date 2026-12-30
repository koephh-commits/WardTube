// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.browser

import com.mwmods.wardtube.ui.DownloadFolderPrompt
import com.mwmods.wardtube.ui.StyledDialogs
import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.Transition
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.mwmods.wardtube.Prefs
import com.mwmods.wardtube.R
import com.mwmods.wardtube.adblock.AdBlocker
import com.mwmods.wardtube.download.DownloadService
import com.mwmods.wardtube.download.Downloader
import com.mwmods.wardtube.download.RequestHeaders
import com.mwmods.wardtube.ui.LibraryActivity
import com.mwmods.wardtube.util.CookieHelper
import com.mwmods.wardtube.util.Permissions
import com.mwmods.wardtube.util.ShareLinks
import com.mwmods.wardtube.util.UrlUtils
import com.mwmods.wardtube.web.VideoLongPress
import com.mwmods.wardtube.web.WebMedia
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.hypot
import org.json.JSONObject

/**
 * The browser screen: paste (or type) the link of a video from any site and download it, or open the page in a small
 * browser and download from there.
 *
 * - Globe button in the field (or Go on the keyboard): a link is looked at first (see [onSearch]). A direct link to a
 *   file goes to the file's confirmation window; a link of YouTube, TikTok or another video site goes to the same
 *   "Download as" dialog and queue that sharing a link to the app uses (yt-dlp); any other link is an ordinary page and
 *   is opened here, where the floating button finds its videos and files. Text that is not a link is searched in a
 *   WebView, with the search engine chosen at the end of the link field (see [SearchEngines]).
 * - A file the page offers for download (zip, pdf, apk, an audio link...) is downloaded by the app itself (see
 *   [FileDownloader]), through the same queue as the videos, into Download/WardTube, so its progress and Retry show in
 *   the Library too. The phone's download manager is not used.
 * - The app's ad blocker (the same rules and the same on/off switch as the YouTube screen) filters every request of
 *   the page.
 * - A floating download button, there only while a page is open, is dimmed until the page offers a video or a file (see
 *   [MediaSniffer]); then it lists what was found (see [DetectedSheet]) and downloads the choice. It can be dragged
 *   anywhere on the screen.
 * - The button beside the link field shows the search engine in use and opens the picker ([SearchEngineSheet]); the
 *   choice is remembered ([Prefs.searchEngine]).
 * - The Paste button is on the main screen only: it is hidden while a page is open.
 * - The main screen also shows, under the link field, the quick sites, the last pages opened and a hint about the floating
 *   button (see [BrowserHome]); they are hidden while a page is open.
 * - The link field is a single pill: the globe at its start, then the text, the x and, at its end, the search engine button.
 * - The arrow at the top leaves the browser screen; going back through the pages is the phone's back button.
 * - The title sits in the top row, next to the back, Library and History buttons, and the link field right under it.
 *   While a page is open the title gives way to four buttons at the end of the row: previous page, next page, Reload
 *   (reloads the page) and Home (back to the main screen, where the WebView is released and the field is emptied).
 * - Every page opened is written to the browsing history ([BrowserHistory]); the History button opens its screen
 *   ([HistoryActivity]) and a page tapped there is opened here.
 * - The globe at the start of the link field starts the search; an x at its end clears it. The x shows whenever the
 *   field has text (typed, pasted with the Paste button, or the address of the open page), focused or not.
 * - A page is written to the history only once it has settled: redirects and address changes made while it loads
 *   (a search page often changes its address twice) count as one visit (see [scheduleRecord]).
 *
 * - Tapping the link field opens the suggestions page, like Chrome's address bar ([OmniboxPanel]): the top row goes away,
 *   the field widens and its globe becomes a back arrow, and under it come the open page's card (edit / copy / share), the
 *   recent searches ([SearchHistory]) and, while typing, what the chosen engine suggests ([SearchSuggest]) and the
 *   matching pages of the history. Back (or the arrow) closes it. The field, the page under it and the top row move as one
 *   (see [layoutHeader]), and the suggestions glide in behind them ([OmniboxPanel.show]).
 * - While a page is open the header is slim (the top row 40dp, the field 48dp, no search engine button until the field is
 *   used), so the page gets more of the screen; the main screen keeps the roomy one (see [layoutHeader]).
 *
 * The WebView exists only while a page is open: the plain paste screen costs no browser memory.
 */
class BrowserActivity : AppCompatActivity(), WebMedia.Host {

    private lateinit var prefs: Prefs
    private lateinit var root: View
    private lateinit var title: TextView
    private lateinit var fieldPill: View
    private lateinit var column: LinearLayout
    private lateinit var topRow: View

    /** The seven buttons of the top row: they shrink with the row while a page is open (see [layoutHeader]). */
    private lateinit var topRowButtons: List<ImageButton>
    private lateinit var goButton: ImageButton
    private lateinit var omnibox: OmniboxPanel

    /** The suggestions page's view: its top follows the field (see [layoutHeader]); [omnibox] animates it. */
    private lateinit var omniboxView: View
    private lateinit var homeScroll: View

    /** True while the field's first button shows the back arrow (the suggestions are open) instead of the globe. */
    private var goIsBack = false

    /** Fast at the start, soft at the end: the curve of everything that moves in the header. */
    private val headerInterpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
    private lateinit var clearButton: ImageButton
    private lateinit var linkField: TextInputEditText

    /** True while the keyboard is up (from the window insets). The x of the link field shows only then. */
    private var keyboardVisible = false

    /** The main screen's content under the field: quick sites, recent pages, the hint (see [BrowserHome]). */
    private lateinit var home: BrowserHome
    private lateinit var engineButton: View
    private lateinit var engineBadge: TextView
    private lateinit var webContainer: FrameLayout
    private lateinit var progress: ProgressBar
    private var webView: WebView? = null
    private lateinit var detectButton: FloatingActionButton
    private lateinit var homeButtons: View
    private lateinit var reloadButton: ImageButton
    private lateinit var homeButton: ImageButton
    private lateinit var prevButton: ImageButton
    private lateinit var nextButton: ImageButton

    /** True while the open page offers something; only changes how the floating button looks (it is always tappable). */
    private var detectFound = false

    /** Where the floating button was left, as fractions of the area it moves in (-1: still in its own corner). */
    private var detectX = -1f
    private var detectY = -1f
    private var detectDragging = false

    /** The pages opened here, newest first (shown by [HistoryActivity]). */
    private val history by lazy { BrowserHistory.get(this) }

    /** The words searched here, newest first (listed by the link field's suggestions). */
    private val searches by lazy { SearchHistory.get(this) }

    /** The app's single ad blocker, shared with the YouTube screen: the filter lists are loaded only once. */
    private val adBlocker by lazy { AdBlocker.shared(this, prefs) }

    /** Finds the videos and files the open page offers; the floating button follows what it finds. */
    private val sniffer = MediaSniffer(pageUrl = { webView?.url }, onChanged = { showDetected(it) })

    private val handler = Handler(Looper.getMainLooper())

    /** Sites whose plain-http pages the person agreed to open during this visit: they are not asked about again. */
    private val insecureHosts = HashSet<String>()

    /** The "site is not secure" window is open: another one is not stacked on it (a page can redirect several times). */
    private var insecureWarningOpen = false

    /** True between the start and the end of a page load. */
    private var pageLoading = false

    /** True once the open WebView has shown a page (a link that was a file never does: see the download listener). */
    private var pageShown = false

    /** A page waits to be written to the history (see [scheduleRecord]). */
    private var recordPending = false
    private val recordRunnable = Runnable { recordPage(force = false) }

    /** The page (without its #fragment) the sniffer's list belongs to. */
    private var sniffedPage: String? = null

    /** What to run once the permission being asked for is answered. */
    private var afterPermission: (() -> Unit)? = null

    private val storagePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val action = afterPermission
            afterPermission = null
            if (!granted) {
                snack(R.string.storagePermissionDenied)
            } else if (action != null) {
                withPermissions(action)
            }
        }

    // Only asked once; downloads work without it, the progress notification is just hidden.
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            val action = afterPermission
            afterPermission = null
            action?.invoke()
        }

    // A page tapped in the history screen is opened here.
    private val historyScreen =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val url = result.data?.getStringExtra(HistoryActivity.EXTRA_URL)
            if (result.resultCode == RESULT_OK && !url.isNullOrEmpty()) openPage(url)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        WebMedia.register(this)
        setContentView(R.layout.activity_browser)
        prefs = Prefs(this)

        root = findViewById(R.id.browserRoot)
        title = findViewById(R.id.browserTitle)
        fieldPill = findViewById(R.id.browserFieldPill)
        column = findViewById(R.id.browserColumn)
        topRow = findViewById(R.id.browserTopRow)
        goButton = findViewById(R.id.browserGo)
        clearButton = findViewById(R.id.browserClear)
        linkField = findViewById(R.id.browserField)
        engineButton = findViewById(R.id.browserEngineButton)
        engineBadge = findViewById(R.id.browserEngineBadge)
        webContainer = findViewById(R.id.browserWebContainer)
        progress = findViewById(R.id.browserProgress)
        detectButton = findViewById(R.id.browserDetect)
        homeButtons = findViewById(R.id.browserHomeButtons)
        reloadButton = findViewById(R.id.browserReload)
        homeButton = findViewById(R.id.browserHome)
        prevButton = findViewById(R.id.browserPrev)
        nextButton = findViewById(R.id.browserNext)
        homeScroll = findViewById(R.id.browserHomeScroll)
        omniboxView = findViewById(R.id.browserOmnibox)
        topRowButtons = listOf(
            findViewById<ImageButton>(R.id.browserBack),
            findViewById<ImageButton>(R.id.browserLibrary),
            findViewById<ImageButton>(R.id.browserHistory),
            prevButton,
            nextButton,
            reloadButton,
            homeButton,
        )
        reloadButton.setOnClickListener { webView?.reload() }
        homeButton.setOnClickListener { goHome() }
        prevButton.setOnClickListener { webView?.takeIf { it.canGoBack() }?.goBack() }
        nextButton.setOnClickListener { webView?.takeIf { it.canGoForward() }?.goForward() }
        findViewById<ImageButton>(R.id.browserHistory).setOnClickListener { openHistory() }
        home = BrowserHome(this, prefs, history, openPage = { openPage(it) }, openHistory = { openHistory() })
        omnibox = OmniboxPanel(this, history, searches, engine = { currentEngine() }, actions = omniboxActions)
        detectButton.setOnClickListener { onDetectClicked() }
        detectX = prefs.detectButtonX
        detectY = prefs.detectButtonY
        makeDraggable(detectButton)
        // Keeps the dragged button where it was left when the screen changes (keyboard, rotation) or it reappears.
        val keepPlace = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyDetectPosition() }
        root.addOnLayoutChangeListener(keepPlace)
        detectButton.addOnLayoutChangeListener(keepPlace)
        // This screen can be the first one a restored app opens: make sure the filter lists are loading.
        adBlocker.start()

        // The keyboard lifts the buttons too (adjustResize in the manifest makes this work before Android 11).
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            // Before Android 11 the keyboard is not always reported as "visible": its height above the bars says it too.
            val imeShown = insets.isVisible(WindowInsetsCompat.Type.ime()) || keyboard.bottom > bars.bottom
            if (imeShown != keyboardVisible) {
                keyboardVisible = imeShown
                updateClearButton()
            }
            view.updatePadding(
                left = bars.left,
                top = bars.top,
                right = bars.right,
                bottom = maxOf(bars.bottom, keyboard.bottom),
            )
            insets
        }

        // The arrow leaves the browser; the phone's own back button goes back through the pages (see below).
        findViewById<ImageButton>(R.id.browserBack).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.browserLibrary).setOnClickListener {
            startActivity(Intent(this, LibraryActivity::class.java))
        }
        findViewById<FloatingActionButton>(R.id.browserPaste).setOnClickListener { pasteFromClipboard() }
        // The globe starts the search; while the suggestions are open it is the back arrow that closes them.
        goButton.setOnClickListener { if (omnibox.isOpen) closeOmnibox() else onSearch() }
        showEngine()
        engineButton.setOnClickListener { chooseEngine() }
        // The pill is outlined in light green while the text has the focus, and the focus opens the suggestions.
        linkField.setOnFocusChangeListener { _, focused ->
            fieldPill.isActivated = focused
            if (focused) openOmnibox()
            updateClearButton()
        }
        // A tap on a field that still has the focus (the suggestions were closed with the keyboard up) opens them again.
        linkField.setOnClickListener { openOmnibox() }
        // The x: there only while the field is being used (the suggestions are open, the field has the focus and the
        // keyboard is up) and has text; it empties the field and brings the keyboard up for the next text.
        updateClearButton()
        linkField.doAfterTextChanged {
            updateClearButton()
            if (omnibox.isOpen) omnibox.update(it?.toString().orEmpty())
        }
        clearButton.setOnClickListener {
            linkField.setText("")
            linkField.requestFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(linkField, 0)
        }
        linkField.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_GO || enter) {
                onSearch()
                true
            } else {
                false
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val web = webView
                when {
                    omnibox.isOpen -> closeOmnibox()
                    web != null && web.canGoBack() -> web.goBack()
                    web != null -> closePage()
                    else -> finish()
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        webView?.onResume()
        adBlocker.refreshIfStale()
        // A page opened meanwhile (or deleted in the history screen) shows in the recent pages.
        if (webView == null) home.refresh()
    }

    override fun onPause() {
        recordPage(force = true)
        webView?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        WebMedia.unregister(this)
        omnibox.destroy()
        closePage()
        super.onDestroy()
    }

    /**
     * The Library's built-in player started to play: the video of the open page (and of the frames inside it) that plays with sound
     * pauses instead of going on under it. Does nothing when no page is open.
     */
    override fun pauseWebMedia() {
        webView?.evaluateJavascript(WebMedia.PAUSE_SCRIPT, null)
    }

    // ---- The link field ----

    /**
     * The x of the link field shows only while the field is in use: the suggestions are open, the field has the focus and the
     * keyboard is up, and there is text to clear. On the main screen and on an open page (the address bar at rest) it is
     * hidden, even though the field holds the page's address.
     */
    private fun updateClearButton() {
        val show = keyboardVisible && omnibox.isOpen && linkField.hasFocus() && !linkField.text.isNullOrEmpty()
        clearButton.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun pasteFromClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip
        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(this)?.toString()?.trim() else null
        if (text.isNullOrEmpty()) {
            snack(R.string.browserClipboardEmpty)
            return
        }
        // A copied text is rarely a bare link ("Look at this! https://..."): keep only the link when there is one.
        val link = (ShareLinks.find(text) as? ShareLinks.Result.Found)?.link?.url
        linkField.setText(link ?: text)
        linkField.setSelection(linkField.text?.length ?: 0)
    }

    /** The text as an address: a link as it is, or a bare "site.com/page" completed with https. Null for anything else. */
    private fun asUrl(text: String): String? {
        val t = text.trim()
        if (t.isEmpty() || t.any { it.isWhitespace() }) return null
        if (t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)) return t
        return if ('.' in t) "https://$t" else null
    }

    /** Permissions first (Android 9 storage, Android 13 notifications), then [action]. */
    private fun withPermissions(action: () -> Unit) {
        if (!Permissions.hasLegacyWrite(this)) {
            afterPermission = action
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        if (shouldAskForNotifications()) {
            prefs.notificationPermissionAsked = true
            afterPermission = action
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        action()
    }

    private fun shouldAskForNotifications(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || prefs.notificationPermissionAsked) return false
        return ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
    }

    // ---- The suggestions under the link field ----

    /** What the suggestions page asks of this screen. */
    private val omniboxActions = object : OmniboxPanel.Actions {
        override fun pick(text: String) {
            closeOmnibox()
            linkField.setText(text)
            onSearch()
        }

        override fun openPage(url: String) {
            closeOmnibox()
            linkField.setText(url)
            this@BrowserActivity.openPage(url)
        }

        override fun fill(text: String) {
            linkField.setText(text)
            linkField.setSelection(linkField.text?.length ?: 0)
        }

        override fun editAddress(url: String) {
            // The field is filled with the page's address even when it was emptied (the x, or the selected address
            // deleted): the pencil used to only bring the keyboard up and left an empty field empty.
            if (linkField.text?.toString() != url) linkField.setText(url)
            linkField.requestFocus()
            linkField.setSelection(linkField.text?.length ?: 0)
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(linkField, 0)
        }

        override fun copyAddress(url: String) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(url, url))
            snack(getString(R.string.omniboxCopied), Snackbar.LENGTH_SHORT)
        }

        override fun shareAddress(url: String) {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
            runCatching { startActivity(Intent.createChooser(send, getString(R.string.share_with))) }
        }

        override fun listDragged() = hideKeyboard()
    }

    /** The widening of the field: the top row goes away, the field goes up and takes the whole width, its globe becomes a back arrow. */
    private fun openOmnibox() {
        if (omnibox.isOpen) return
        val web = webView
        // A page is open but the field is empty: it shows the page's address (as it does when it is not being used).
        val address = web?.url?.takeIf { it.isNotBlank() && it != "about:blank" }
        if (address != null && linkField.text.isNullOrBlank()) linkField.setText(address)
        omnibox.show(web?.url, web?.title)
        layoutHeader(animate = true)
        // The address of the open page is selected as a whole, so that typing replaces it (and a tap puts the cursor in it).
        linkField.selectAll()
        omnibox.update(linkField.text?.toString().orEmpty())
        updateClearButton()
    }

    /**
     * Closes the suggestions: the field gets back its size, the keyboard goes and the focus leaves the field (to the
     * screen's own view, so that it does not come back to the field). A page that is open shows its address again.
     */
    private fun closeOmnibox() {
        if (!omnibox.isOpen) return
        omnibox.hide()
        layoutHeader(animate = true)
        hideKeyboard()
        root.requestFocus()
        webView?.url?.let { showAddress(it) }
        updateClearButton()
    }

    /**
     * Sizes the header (the top row, the link field and the room under it) for what the screen shows:
     *  - main screen: roomy, as it always was;
     *  - a page open: slim, so the page gets more of the screen. The row is 40dp instead of 64dp, the field 48dp instead of
     *    56dp, the gaps are smaller, and the search engine button waits (it comes back as soon as the field is used);
     *  - the suggestions open: the top row is gone and the field sits at the top of the screen, as wide as the screen.
     * [animate]: the change plays as one movement (see [headerTransition]). Opening and closing a page does not animate: the
     * whole screen changes then.
     */
    private fun layoutHeader(animate: Boolean) {
        if (animate) TransitionManager.beginDelayedTransition(column, headerTransition())
        val page = webView != null
        val expanded = omnibox.isOpen

        topRow.visibility = if (expanded) View.GONE else View.VISIBLE
        setHeight(topRow, dp(if (page) PAGE_ROW_DP else ROW_DP))
        val buttonHeight = dp(if (page) PAGE_BUTTON_DP else BUTTON_DP)
        topRowButtons.forEach { setHeight(it, buttonHeight) }

        val fieldHeight = dp(if (page) PAGE_FIELD_DP else FIELD_DP)
        val side = dp(if (page || expanded) 12 else 16)
        fieldPill.layoutParams = (fieldPill.layoutParams as LinearLayout.LayoutParams).apply {
            height = fieldHeight
            marginStart = side
            marginEnd = side
            topMargin = dp(if (expanded) 8 else if (page) 2 else 12)
        }
        engineButton.visibility = if (page && !expanded) View.GONE else View.VISIBLE
        webContainer.layoutParams = (webContainer.layoutParams as LinearLayout.LayoutParams).apply {
            topMargin = dp(if (page) 4 else 8)
        }
        // The suggestions page starts right under the field when it is at the top: 8dp + the field + 8dp.
        omniboxView.layoutParams = (omniboxView.layoutParams as FrameLayout.LayoutParams).apply {
            topMargin = dp(8) + fieldHeight + dp(8)
        }
        showGoIcon(back = expanded, animate = animate)
    }

    /**
     * One movement for the whole header: the field, and the page or the main screen under it, glide to their new places
     * together; the top row fades away in the first part of it and comes back at the end; the engine button fades in.
     */
    private fun headerTransition(): Transition {
        val move = ChangeBounds().apply {
            addTarget(fieldPill)
            addTarget(webContainer)
            addTarget(homeScroll)
            duration = HEADER_MOVE_MS
            interpolator = headerInterpolator
        }
        val rowOut = Fade(Fade.OUT).apply {
            addTarget(topRow)
            duration = ROW_OUT_MS
        }
        val rowIn = Fade(Fade.IN).apply {
            addTarget(topRow)
            addTarget(engineButton)
            startDelay = ROW_IN_DELAY_MS
            duration = ROW_IN_MS
        }
        return TransitionSet().apply {
            ordering = TransitionSet.ORDERING_TOGETHER
            addTransition(move)
            addTransition(rowOut)
            addTransition(rowIn)
        }
    }

    /** The globe is the back arrow while the suggestions are open: the new icon grows in instead of changing at once. */
    private fun showGoIcon(back: Boolean, animate: Boolean) {
        if (back == goIsBack) return
        goIsBack = back
        goButton.setImageResource(if (back) R.drawable.ic_arrow_back_white_24dp else R.drawable.ic_globe_white_24dp)
        goButton.contentDescription = getString(if (back) R.string.browserBack else R.string.browserOpen)
        goButton.animate().cancel()
        if (animate) {
            goButton.alpha = 0f
            goButton.scaleX = GO_ICON_FROM_SCALE
            goButton.scaleY = GO_ICON_FROM_SCALE
            goButton.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setStartDelay(0)
                .setDuration(GO_ICON_MS)
                .setInterpolator(headerInterpolator)
                .start()
        } else {
            goButton.alpha = 1f
            goButton.scaleX = 1f
            goButton.scaleY = 1f
        }
    }

    private fun setHeight(view: View, height: Int) {
        val params = view.layoutParams
        if (params.height == height) return
        params.height = height
        view.layoutParams = params
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    // ---- The search engine ----

    private fun currentEngine(): SearchEngine = SearchEngines.byId(prefs.searchEngine)

    /** The button beside the field shows the engine a search will use. */
    private fun showEngine() {
        val engine = currentEngine()
        engine.paintBadge(engineBadge)
        engineButton.contentDescription = getString(R.string.browserEngineButton, engine.name)
    }

    private fun chooseEngine() {
        hideKeyboard()
        SearchEngineSheet.show(this, currentEngine()) { engine ->
            prefs.searchEngine = engine.id
            showEngine()
            // The suggestions come from the engine in use: ask the new one for the text being typed.
            if (omnibox.isOpen) omnibox.update(linkField.text?.toString().orEmpty())
            snack(getString(R.string.browserEngineButton, engine.name), Snackbar.LENGTH_SHORT)
        }
    }

    // ---- The page ----

    /**
     * The globe button and Go on the keyboard. What a link is decides what happens:
     *  - the address is itself a file, a video / audio file or a streamed video: the file's confirmation window;
     *  - a link of YouTube, TikTok or another site known for its videos ([ShareLinks.isMediaSite]): the "Download as"
     *    window (a page of those sites that is not a video says so and offers to open the site);
     *  - any other link is an ordinary site: it is opened here. If it turns out to be a file (an address with no
     *    extension that the server answers with a download), the WebView's download listener asks about it; if it is a
     *    page, the floating button finds the videos and files inside it, frames included.
     * Text that is not a link is searched in the browser with the chosen search engine ([currentEngine]).
     */
    private fun onSearch() {
        val text = linkField.text?.toString().orEmpty().trim()
        if (text.isEmpty()) {
            snack(R.string.browserNothingToDownload)
            return
        }
        hideKeyboard()
        closeOmnibox()
        val address = asUrl(text) ?: ShareLinks.firstUrl(text)
        if (address == null) {
            searches.record(text)
            openPage(currentEngine().urlFor(text))
            return
        }
        val file = sniffer.directFile(address)
        if (file != null) {
            startDetected(file)
            return
        }
        when (val result = ShareLinks.find(address)) {
            is ShareLinks.Result.Found ->
                if (ShareLinks.isMediaSite(result.link.url)) {
                    withPermissions { Downloader.chooseAndStart(this, result.link.url, root, null) }
                } else {
                    openPage(address)
                }
            // A YouTube / TikTok page that is not a video says so; any other site's home page is simply opened.
            else -> if (ShareLinks.isMediaSite(address)) notFound(address) else openPage(address)
        }
    }

    /** Nothing to download at [address]: says so, and offers to open the site anyway. */
    private fun notFound(address: String) {
        Snackbar.make(root, R.string.browserNothingFound, NOT_FOUND_MS)
            .setAction(R.string.browserOpenSite) { openPage(address) }
            .show()
    }

    private fun openPage(url: String) {
        hideKeyboard()
        closeOmnibox()
        if (needsInsecureWarning(url)) {
            confirmInsecureSite(url)
            return
        }
        loadPage(url)
    }

    private fun loadPage(url: String) {
        val web = webView ?: createWebView()
        web.loadUrl(url)
        web.requestFocus()
    }

    /** True for a plain http page of a site the person has not yet agreed to open (see [confirmInsecureSite]). */
    private fun needsInsecureWarning(url: String): Boolean {
        if (!UrlUtils.isInsecureWeb(url)) return false
        return Uri.parse(url).host?.lowercase().orEmpty() !in insecureHosts
    }

    /**
     * The address starts with http: nothing on the page is encrypted. The person opens it anyway (the site is then not
     * asked about again while this screen lives), tries the https version, or cancels, and nothing is loaded.
     */
    private fun confirmInsecureSite(url: String) {
        if (insecureWarningOpen) return
        insecureWarningOpen = true
        val host = Uri.parse(url).host?.lowercase().orEmpty()
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.insecureSiteTitle)
            .setMessage(getString(R.string.insecureSiteMessage, url.take(300)))
            .setPositiveButton(R.string.insecureSiteProceed) { _, _ ->
                insecureHosts.add(host)
                loadPage(url)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { insecureWarningOpen = false }
        val secure = UrlUtils.toHttps(url)
        if (secure != null) builder.setNeutralButton(R.string.insecureSiteTryHttps) { _, _ -> loadPage(secure) }
        builder.show()
    }

    private fun hideKeyboard() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(linkField.windowToken, 0)
    }

    /** The History button (and "See all" on the main screen): the page being browsed is written to it first. */
    private fun openHistory() {
        hideKeyboard()
        recordPage(force = true)
        historyScreen.launch(Intent(this, HistoryActivity::class.java))
    }

    /** A long press on a link: asks to download it (see [VideoLongPress]). Made on first use, once [root] is there. */
    private val longPress by lazy {
        VideoLongPress(
            activity = this,
            snackbarAnchor = root,
            canOpen = { it.isShown },
            onDownload = { url, title -> withPermissions { Downloader.chooseAndStart(this, url, root, title) } },
            onShare = { link, title ->
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, title)
                    .putExtra(Intent.EXTRA_TEXT, link)
                startActivity(Intent.createChooser(send, getString(R.string.share_with)))
            },
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        val web = WebView(this)
        longPress.attach(web)
        web.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        web.setBackgroundColor(Color.WHITE)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
            // No pop-up windows: they are how most download sites throw ads at the visitor.
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        CookieHelper.setAccepting(web, prefs.cookies)
        // The page's script tells what it offers through this (see MediaSniffer: every call is checked there).
        web.addJavascriptInterface(sniffer.bridge, MediaSniffer.BRIDGE_NAME)
        // Runs before the page's own scripts, in every frame: tells the sniffer what the server's answers to the page's
        // own downloads are (a stream playlist whose address has no .m3u8 in it, say). Older WebViews simply skip it.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching { WebViewCompat.addDocumentStartJavaScript(web, MediaSniffer.NET_SCRIPT, setOf("*")) }
            // Each iframe looks at its own <video> / <audio> (the page cannot reach into them) and reports them.
            runCatching { WebViewCompat.addDocumentStartJavaScript(web, MediaSniffer.FRAME_SCRIPT, setOf("*")) }
        }

        web.webViewClient = object : WebViewClient() {
            // Blocked requests get an empty answer; what is let through is looked at for videos and files.
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                if (request == null) return null
                if (adBlocker.shouldBlock(request, view)) return adBlocker.emptyResponse()
                sniffer.inspect(request)
                return null
            }

            // http(s) pages stay here; anything else (intent:, market:, tel:...) is dropped. A link or a redirect that
            // leads this page to a plain http address is held back until the person has been warned.
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                if (request == null) return false
                val uri = request.url
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme != "http" && scheme != "https") return true
                if (request.isForMainFrame && needsInsecureWarning(uri.toString())) {
                    confirmInsecureSite(uri.toString())
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                pageLoading = true
                showAddress(url)
                pageChanged(url, newDocument = true)
            }

            // The page is visible / loaded: its script looks for videos and files (a second run only looks again).
            override fun onPageCommitVisible(view: WebView?, url: String?) {
                pageShown = true
                view?.evaluateJavascript(MediaSniffer.SCRIPT, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                view?.evaluateJavascript(MediaSniffer.SCRIPT, null)
                pageLoading = false
                history.setTitle(view?.url, view?.title)
                updateNavButtons()
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                showAddress(url)
                pageChanged(url, newDocument = false)
                if (!isReload) scheduleRecord()
                updateNavButtons()
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true) snack(R.string.browserLoadError)
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            // The title of the page being opened goes to its entry in the browsing history.
            override fun onReceivedTitle(view: WebView?, title: String?) {
                history.setTitle(view?.url, title)
            }
        }
        web.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            offerFileDownload(url, userAgent, contentDisposition, mimeType)
            // The link that was just opened was itself a file: there is no page to look at behind the window.
            if (!pageShown) handler.post { if (!pageShown) closePage() }
        }

        // Under the progress bar (index 0).
        webContainer.addView(web, 0)
        webContainer.visibility = View.VISIBLE
        // The title gives way to Reload / Home but keeps its room, so that the two buttons stay at the end of the row.
        title.visibility = View.INVISIBLE
        prevButton.visibility = View.VISIBLE
        nextButton.visibility = View.VISIBLE
        reloadButton.visibility = View.VISIBLE
        homeButton.visibility = View.VISIBLE
        // Paste and the main screen's content (quick sites, recent pages, the hint) belong to the main screen only.
        homeButtons.visibility = View.GONE
        home.setVisible(false)
        // Dimmed until the page offers something (see showDetected).
        detectButton.visibility = View.VISIBLE
        webView = web
        // The header gets slim, to leave the page more of the screen.
        layoutHeader(animate = false)
        updateNavButtons()
        return web
    }

    /** The address bar follows the page, unless the person is typing in it. */
    private fun showAddress(url: String?) {
        if (url.isNullOrEmpty() || url == "about:blank" || linkField.hasFocus()) return
        linkField.setText(url)
    }

    /** Back to the plain paste screen: the WebView is released. */
    private fun closePage() {
        recordPage(force = true)
        val web = webView ?: return
        webView = null
        webContainer.removeView(web)
        web.stopLoading()
        web.destroy()
        sniffedPage = null
        pageLoading = false
        pageShown = false
        sniffer.clear()
        detectButton.visibility = View.GONE
        prevButton.visibility = View.GONE
        nextButton.visibility = View.GONE
        reloadButton.visibility = View.GONE
        homeButton.visibility = View.GONE
        homeButtons.visibility = View.VISIBLE
        if (!isFinishing) home.setVisible(true)
        webContainer.visibility = View.GONE
        progress.visibility = View.GONE
        if (!isFinishing) title.visibility = View.VISIBLE
        // The main screen's roomy header again.
        layoutHeader(animate = false)
    }

    /** The previous / next page buttons are dimmed (and do nothing) when the page has no page before / after it. */
    private fun updateNavButtons() {
        val web = webView
        setNavEnabled(prevButton, web != null && web.canGoBack())
        setNavEnabled(nextButton, web != null && web.canGoForward())
    }

    private fun setNavEnabled(button: ImageButton, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else NAV_DISABLED_ALPHA
    }

    /**
     * An address change of the open page: it is written to the browsing history once it has settled, not at once.
     * A page often changes its address while it loads (a search page: the typed address, then a redirect, then one
     * more parameter), and each of those would be a history entry of its own; a short wait that every new change
     * restarts, and that lasts while the page is still loading, leaves one entry: the page that stayed.
     */
    private fun scheduleRecord() {
        recordPending = true
        handler.removeCallbacks(recordRunnable)
        handler.postDelayed(recordRunnable, RECORD_DELAY_MS)
    }

    /** Writes the open page to the history. [force]: now, even while it still loads (the screen is being left). */
    private fun recordPage(force: Boolean) {
        handler.removeCallbacks(recordRunnable)
        if (!recordPending) return
        if (!force && pageLoading) {
            handler.postDelayed(recordRunnable, RECORD_DELAY_MS)
            return
        }
        recordPending = false
        val web = webView ?: return
        val url = web.url
        if (url.isNullOrEmpty()) return
        // Web pages only.
        val scheme = Uri.parse(url).scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return
        // While the page still loads its title can be the previous page's: it comes later, through onReceivedTitle.
        history.record(url, if (pageLoading) null else web.title)
    }

    /** The Home button: leaves the open page and shows the main screen again, with an empty field. */
    private fun goHome() {
        hideKeyboard()
        closeOmnibox()
        linkField.clearFocus()
        closePage()
        linkField.setText("")
    }

    // ---- Files offered by a page ----

    private fun offerFileDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        /** The name the page gave the file, when it is known; otherwise it is worked out from the address. */
        knownName: String? = null,
    ) {
        val scheme = Uri.parse(url).scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            // blob: and data: links only exist inside the page; nothing outside it can fetch them.
            snack(R.string.browserFileUnsupported)
            return
        }
        val name = knownName?.takeIf { it.isNotBlank() } ?: URLUtil.guessFileName(url, contentDisposition, mimeType)
        val referer = webView?.url
        val dialog = StyledDialogs.builder(this, StyledDialogs.header(this, getString(R.string.browserFileTitle), R.drawable.ic_file_24dp))
            .setMessage(name)
            .setPositiveButton(R.string.download) { _, _ ->
                withPermissions { startFileDownload(url, userAgent, name, referer) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        StyledDialogs.show(dialog)
    }

    /**
     * An https address goes straight to the queue. A plain http one is first tried over https (checked in the
     * background): if the site answers there, the file is downloaded from the https address; if not, the person is
     * warned that the link is not secure and decides whether to go on.
     */
    private fun startFileDownload(url: String, userAgent: String?, name: String, referer: String?) {
        if (!url.startsWith("http://", ignoreCase = true)) {
            enqueueFile(url, userAgent, name, referer)
            return
        }
        val secureUrl = try {
            val plain = URL(url)
            URL("https", plain.host, if (plain.port == 80) -1 else plain.port, plain.file)
        } catch (e: Exception) {
            snack(R.string.browserFileFailed)
            return
        }
        snack(R.string.browserFileChecking)
        Thread {
            val httpsWorks = httpsAnswers(secureUrl, userAgent)
            handler.post {
                if (isFinishing || isDestroyed) return@post
                if (httpsWorks) {
                    enqueueFile(secureUrl.toString(), userAgent, name, referer, upgradedToHttps = true)
                } else {
                    confirmInsecure(url, userAgent, name, referer)
                }
            }
        }.start()
    }

    /** True when the site answers over https at all (any HTTP answer counts; the download itself reports its errors). */
    private fun httpsAnswers(secureUrl: URL, userAgent: String?): Boolean {
        return try {
            val conn = secureUrl.openConnection() as HttpURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = HTTPS_CHECK_TIMEOUT_MS
                conn.readTimeout = HTTPS_CHECK_TIMEOUT_MS
                conn.requestMethod = "HEAD"
                userAgent?.takeIf { it.isNotBlank() }?.let { conn.setRequestProperty("User-Agent", it) }
                conn.responseCode > 0
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            false
        }
    }

    /** The site has no https version of the link: the person is told it is not secure and chooses to go on or cancel. */
    private fun confirmInsecure(url: String, userAgent: String?, name: String, referer: String?) {
        val dialog = StyledDialogs.builder(this, StyledDialogs.header(this, getString(R.string.browserInsecureTitle), R.drawable.ic_lock_24dp))
            .setMessage(getString(R.string.browserInsecureMessage, name))
            .setPositiveButton(R.string.browserInsecureProceed) { _, _ ->
                enqueueFile(url, userAgent, name, referer, allowInsecure = true)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        StyledDialogs.show(dialog)
    }

    /**
     * Hands the file to the app's own download queue ([FileDownloader] inside [DownloadService]), which saves it in a
     * sub-folder of Download/WardTube. It is sent what the page sent (the page as referer, the WebView's user agent and
     * the cookies of the file's host: see [RequestHeaders]), so a download that needs the visit still works. Its
     * progress, waiting list and Retry show in the Library, like the videos'.
     */
    private fun enqueueFile(
        url: String,
        userAgent: String?,
        name: String,
        referer: String?,
        allowInsecure: Boolean = false,
        /** The link was plain http and its https version answered: the message says so, with no window to confirm. */
        upgradedToHttps: Boolean = false,
    ) {
        DownloadFolderPrompt.ensureChosen(this) {
            val safeName = name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().ifEmpty { "download" }
            try {
                val address = RequestHeaders.attach(
                    url, referer = referer, userAgent = userAgent, cookie = CookieManager.getInstance().getCookie(url), name = null,
                    allowInsecure = allowInsecure,
                )
                DownloadService.startFile(this, address, safeName)
                val started = if (upgradedToHttps) R.string.browserFileStartedHttps else R.string.browserFileStarted
                Snackbar.make(root, getString(started, safeName), Snackbar.LENGTH_LONG)
                    .setAction(R.string.library) { startActivity(Intent(this, LibraryActivity::class.java)) }
                    .show()
            } catch (e: Exception) {
                snack(R.string.browserFileFailed)
            }
        }
    }

    // ---- The floating download button ----

    /**
     * The sniffer's list belongs to one page: when the page changes, what the old one offered is dropped.
     * [newDocument]: a page load started (a reload counts); otherwise the same document went to another address
     * (a single-page site), and its script is asked to look again.
     */
    private fun pageChanged(url: String?, newDocument: Boolean) {
        val page = url?.substringBefore('#')
        if (page.isNullOrEmpty() || page == "about:blank") return
        if (!newDocument && page == sniffedPage) return
        sniffedPage = page
        sniffer.clear()
        if (!newDocument) webView?.evaluateJavascript(MediaSniffer.RESET_CALL, null)
        // The address can itself be a media file (a video link opened directly).
        sniffer.inspectPage(page)
    }

    /**
     * Full color while the open page offers something to download, dimmed otherwise (a tap then says nothing was found
     * yet); hidden together with the page. It stays enabled so that it can be dragged in both states.
     */
    private fun showDetected(items: List<Detected>) {
        val found = webView != null && items.isNotEmpty()
        val wasFound = detectFound
        detectFound = found
        detectButton.alpha = if (found) 1f else DISABLED_ALPHA
        detectButton.contentDescription = if (found) {
            getString(R.string.browserDetectFound, items.size)
        } else {
            getString(R.string.browserDetectNone)
        }
        if (found && !wasFound) {
            // A short pulse: the button has just come alive.
            detectButton.animate().cancel()
            detectButton.animate().scaleX(PULSE_SCALE).scaleY(PULSE_SCALE).setDuration(PULSE_MS).withEndAction {
                detectButton.animate().scaleX(1f).scaleY(1f).setDuration(PULSE_MS).start()
            }.start()
        }
    }

    private fun onDetectClicked() {
        val items = sniffer.snapshot()
        when {
            items.isEmpty() -> snack(R.string.browserDetectNone)
            // Only a player's frame so far: the video file it loads is caught once the video plays. Opening the
            // "Download as" window now would let the person choose a format and wait, only for yt-dlp to fail.
            items.all { it.kind == Detected.Kind.FRAME } -> askToPlayFirst(items)
            items.size == 1 -> startDetected(items[0])
            else -> chooseDetected(items)
        }
    }

    private fun chooseDetected(items: List<Detected>) {
        DetectedSheet.show(this, webView?.title, webView?.url, items) { startDetected(it) }
    }

    /**
     * Tells the person to play the video first. The player itself is still there for them to try: some players
     * (YouTube's embed, for one) are exactly what yt-dlp understands, and only yt-dlp can tell.
     */
    private fun askToPlayFirst(frames: List<Detected>) {
        val dialog = StyledDialogs.builder(this, StyledDialogs.header(this, getString(R.string.browserPlayFirstTitle), R.drawable.ic_play_white_24dp))
            .setMessage(R.string.browserPlayFirstMessage)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.browserPlayFirstTry) { _, _ ->
                if (frames.size == 1) startDetected(frames[0]) else chooseDetected(frames)
            }
            .create()
        StyledDialogs.show(dialog)
    }

    private fun startDetected(item: Detected) {
        when (item.kind) {
            // A video that lives inside the page: yt-dlp's job.
            Detected.Kind.PAGE -> downloadPageVideo()
            // A player in an iframe: yt-dlp is given the frame's page, told that the open page embeds it.
            Detected.Kind.FRAME -> withPermissions {
                Downloader.chooseAndStart(this, withReferer(item.url, webView?.url), root, webView?.title)
            }
            // A video file or a stream (m3u8 / mpd) the page loaded: the app's own queue (yt-dlp), so its progress shows
            // in the Library. It is sent what the page sent (see [withIdentity]), as plain files are.
            Detected.Kind.VIDEO, Detected.Kind.STREAM -> {
                val scheme = Uri.parse(item.url).scheme?.lowercase()
                if (scheme != "http" && scheme != "https") {
                    // blob: and data: addresses only exist inside the page; nothing outside it can fetch them.
                    snack(R.string.browserFileUnsupported)
                } else {
                    withPermissions {
                        Downloader.chooseAndStart(this, withIdentity(item.url), root, webView?.title, direct = true)
                    }
                }
            }
            // Audio and other files: the app's own file downloader, after a confirmation that shows the name.
            else -> offerFileDownload(
                item.url, webView?.settings?.userAgentString, null, item.mimeType.ifEmpty { null }, item.name,
            )
        }
    }

    /**
     * A player in a frame often answers only when the page that embeds it is the referer. yt-dlp reads a referer that
     * is smuggled into the address (the part after `#__youtubedl_smuggle=`, which it removes before using the link).
     * YouTube's own embeds and addresses without an open page are given as they are.
     */
    private fun withReferer(frameUrl: String, page: String?): String {
        val referer = page?.substringBefore('#')
            ?.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            ?: return frameUrl
        val host = Uri.parse(frameUrl).host?.lowercase().orEmpty()
        if (host.isEmpty() || UrlUtils.isInternalHost(host)) return frameUrl
        val data = JSONObject().put("referer", referer).toString()
        return frameUrl.substringBefore('#') + "#__youtubedl_smuggle=" + Uri.encode(data)
    }

    /**
     * A media address with what the open page would send for it: the page as referer, the WebView's user agent and the
     * cookies of the address's host. The video servers of many sites refuse a request that lacks them.
     * The file is named after the page's title, because its own name is often the same for every episode.
     */
    private fun withIdentity(fileUrl: String): String = RequestHeaders.attach(
        fileUrl,
        referer = webView?.url,
        userAgent = webView?.settings?.userAgentString,
        cookie = CookieManager.getInstance().getCookie(fileUrl),
        name = webView?.title,
    )

    private fun downloadPageVideo() {
        when (val result = ShareLinks.find(webView?.url.orEmpty())) {
            is ShareLinks.Result.Found -> withPermissions {
                Downloader.chooseAndStart(this, result.link.url, root, webView?.title)
            }
            ShareLinks.Result.NotVideo -> snack(R.string.shareNotVideo)
            ShareLinks.Result.NoLink -> snack(R.string.shareNoLink)
        }
    }

    // ---- Moving the floating download button ----

    /**
     * A finger that moves the button drags it (it stays inside the screen and its place is remembered); a touch that
     * does not move is still a tap.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun makeDraggable(button: View) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startTx = 0f
        var startTy = 0f
        button.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startTx = v.translationX
                    startTy = v.translationY
                    detectDragging = false
                    v.isPressed = true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!detectDragging && hypot(dx, dy) > slop) {
                        detectDragging = true
                        v.isPressed = false
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (detectDragging) moveDetectButton(startTx + dx, startTy + dy)
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    if (detectDragging) {
                        detectDragging = false
                        rememberDetectPosition()
                    } else {
                        v.performClick()
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    if (detectDragging) {
                        detectDragging = false
                        rememberDetectPosition()
                    }
                }
            }
            true
        }
    }

    /** Where the button's top-left corner can be, in the root's own coordinates; null before the first layout. */
    private fun detectRange(): RectF? {
        val button = detectButton
        if (button.width == 0 || root.width == 0) return null
        val edge = EDGE_DP * resources.displayMetrics.density
        val range = RectF(
            root.paddingLeft + edge,
            root.paddingTop + edge,
            root.width - root.paddingRight - button.width - edge,
            root.height - root.paddingBottom - button.height - edge,
        )
        return if (range.right > range.left && range.bottom > range.top) range else null
    }

    /** [translationX] / [translationY] are relative to the button's own corner of the layout. */
    private fun moveDetectButton(translationX: Float, translationY: Float) {
        val range = detectRange() ?: return
        val button = detectButton
        button.translationX = (button.left + translationX).coerceIn(range.left, range.right) - button.left
        button.translationY = (button.top + translationY).coerceIn(range.top, range.bottom) - button.top
    }

    private fun rememberDetectPosition() {
        val range = detectRange() ?: return
        val button = detectButton
        detectX = ((button.left + button.translationX - range.left) / (range.right - range.left)).coerceIn(0f, 1f)
        detectY = ((button.top + button.translationY - range.top) / (range.bottom - range.top)).coerceIn(0f, 1f)
        prefs.detectButtonX = detectX
        prefs.detectButtonY = detectY
    }

    /** Puts the button where it was left (nothing to do while it was never moved). */
    private fun applyDetectPosition() {
        if (detectDragging || detectX < 0f || detectY < 0f) return
        val range = detectRange() ?: return
        val button = detectButton
        button.translationX = range.left + detectX * (range.right - range.left) - button.left
        button.translationY = range.top + detectY * (range.bottom - range.top) - button.top
    }

    private fun snack(message: Int) = Snackbar.make(root, message, Snackbar.LENGTH_LONG).show()

    private fun snack(message: String, duration: Int) = Snackbar.make(root, message, duration).show()

    private companion object {
        /** How long the "nothing found" message stays, so there is time to press its button. */
        const val NOT_FOUND_MS = 8000

        /** The closest the floating download button can get to the edge of the screen. */
        const val EDGE_DP = 8

        /** The header's sizes in dp: the main screen's, and the slimmer ones while a page is open (see [layoutHeader]). */
        const val ROW_DP = 64
        const val BUTTON_DP = 48
        const val FIELD_DP = 56
        const val PAGE_ROW_DP = 40
        const val PAGE_BUTTON_DP = 40
        const val PAGE_FIELD_DP = 48

        /**
         * The movement of the header when the suggestions open and close: the field and the page glide together; the top
         * row fades away in the first half and comes back (after a short wait) at the end; the globe's new icon grows in.
         */
        const val HEADER_MOVE_MS = 240L
        const val ROW_OUT_MS = 110L
        const val ROW_IN_MS = 160L
        const val ROW_IN_DELAY_MS = 80L
        const val GO_ICON_MS = 200L
        const val GO_ICON_FROM_SCALE = 0.6f

        /** How long an address stays unchanged before the page is written to the history. */
        const val RECORD_DELAY_MS = 2000L

        /** The previous / next page buttons when there is no page to go to. */
        const val NAV_DISABLED_ALPHA = 0.38f

        /** The floating download button while the page offers nothing. */
        const val DISABLED_ALPHA = 0.4f
        const val PULSE_SCALE = 1.25f
        const val PULSE_MS = 150L

        /** How long to wait for a site to answer over https before it is taken to have no https version. */
        const val HTTPS_CHECK_TIMEOUT_MS = 8000
    }
}
