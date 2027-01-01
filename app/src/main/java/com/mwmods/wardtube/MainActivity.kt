// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognizerIntent
import android.content.pm.ActivityInfo
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.MotionEvent
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.ViewGroup
import kotlin.math.roundToInt
import android.webkit.PermissionRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ProgressBar
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.ActionMenuView
import androidx.drawerlayout.widget.DrawerLayout
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.snackbar.Snackbar
import com.mwmods.wardtube.adblock.AdBlocker
import com.mwmods.wardtube.browser.BrowserActivity
import com.mwmods.wardtube.download.Downloader
import com.mwmods.wardtube.player.BecomingNoisyReceiver
import com.mwmods.wardtube.player.PlaybackService
import com.mwmods.wardtube.player.PlayerController
import com.mwmods.wardtube.player.PlayerHost
import com.mwmods.wardtube.player.SleepTimer
import com.mwmods.wardtube.subs.SubsController
import com.mwmods.wardtube.ui.FullscreenGestures
import com.mwmods.wardtube.ui.DownloadGuideDialog
import com.mwmods.wardtube.ui.MenuController
import com.mwmods.wardtube.ui.PullRefreshLayout
import com.mwmods.wardtube.ui.SideMenu
import com.mwmods.wardtube.util.CookieHelper
import com.mwmods.wardtube.util.Permissions
import com.mwmods.wardtube.util.PlaylistLinks
import com.mwmods.wardtube.util.UrlUtils
import com.mwmods.wardtube.util.VideoLinks
import com.mwmods.wardtube.web.BackgroundWebView
import com.mwmods.wardtube.web.ErrorKind
import com.mwmods.wardtube.web.KeepVisibleFrameLayout
import com.mwmods.wardtube.web.NativeBridge
import com.mwmods.wardtube.web.PageEvents
import com.mwmods.wardtube.web.PageScripts
import com.mwmods.wardtube.web.VideoLongPress
import com.mwmods.wardtube.web.WardTubeChromeClient
import com.mwmods.wardtube.web.WardTubeWebViewClient
import com.mwmods.wardtube.web.WebMedia
import com.mwmods.wardtube.web.WebTargets

class MainActivity : AppCompatActivity(), PageEvents, WardTubeChromeClient.MicrophoneListener, WebMedia.Host {

    private lateinit var prefs: Prefs
    private lateinit var webView: BackgroundWebView
    private lateinit var appWindow: View
    private lateinit var statusBarSpace: View
    private lateinit var bottomBar: View
    private lateinit var navBarSpace: View

    /** Side menu mode (see [applyBarMode]): the bar at the top with the three-bars button, the drawer, and the page's progress line. */
    private lateinit var topBar: View
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var sideDrawer: View
    private lateinit var progressBar: ProgressBar
    private lateinit var sideMenu: SideMenu

    // Videos play in a second WebView (the player) that is full screen or a small floating box (the mini player),
    // so the page being browsed stays untouched behind it.
    private lateinit var webArea: FrameLayout

    /** Pull down at the top of the browsing page to load it again (see [setUpPullRefresh]). */
    private lateinit var pullRefresh: PullRefreshLayout

    /** True when the page was found scrolled inside the list under the finger (see [probePullTop]): no pull then. */
    private var pullListScrolled = false
    private val stopPullSpinner = Runnable { if (::pullRefresh.isInitialized) pullRefresh.isRefreshing = false }
    private lateinit var playerHost: PlayerHost
    private lateinit var playerScripts: PageScripts
    private var playerChrome: WardTubeChromeClient? = null
    private var browseLoaded = false
    private var redirectedUrl: String? = null
    private var playerNavigatedAwayFrom: String? = null
    private var rendererGone = false

    private val targets = object : WebTargets {
        override val browse: WebView get() = webView
        override val current: WebView
            get() = if (playerHost.mode == PlayerHost.Mode.EXPANDED) playerHost.webView ?: webView else webView
        override val video: WebView? get() = playerHost.webView
        override val all: List<WebView> get() = listOfNotNull(webView, playerHost.webView)
        override fun openUrl(url: String) = this@MainActivity.openUrl(url)
    }

    private lateinit var adBlocker: AdBlocker

    /** The ad blocker is shared with the browser screen and outlives this activity: the listener is removed in onDestroy. */
    private val filtersListener: () -> Unit = {
        if (!isDestroyed) {
            scripts.install(webView)
            scripts.refreshCss(webView)
            playerHost.webView?.let {
                playerScripts.install(it)
                playerScripts.refreshCss(it)
            }
        }
    }
    private lateinit var scripts: PageScripts
    /** A long press on a video's picture or title opens its sheet with the "Download video" button (see [VideoLongPress]). */
    private lateinit var videoLongPress: VideoLongPress
    private lateinit var chromeClient: WardTubeChromeClient
    private lateinit var menuController: MenuController
    private lateinit var subs: SubsController

    private val noisyReceiver = BecomingNoisyReceiver()
    private var errorSnackbar: Snackbar? = null

    // Dark mode: the theme this activity was built with, and whether it is visible right now.
    private var createdNight = false
    private var resumed = false
    private var recreating = false

    private val sleepHandler = Handler(Looper.getMainLooper())
    private val sleepTick = object : Runnable {
        override fun run() {
            if (!resumed) return
            updateSleepButton()
            sleepHandler.postDelayed(this, 1000)
        }
    }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* nothing to do */ }

    // Voice search: the microphone permission is requested at runtime, either for YouTube's own mic button
    // (a pending WebView request) or for the voice search button of this app.
    private var pendingMicRequest: PermissionRequest? = null
    private var voiceSearchPending = false

    private val microphonePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val request = pendingMicRequest
            pendingMicRequest = null
            if (request != null) {
                if (granted) request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) else request.deny()
            }
            val voiceSearch = voiceSearchPending
            voiceSearchPending = false
            if (granted) {
                if (voiceSearch) launchSpeechRecognizer()
            } else if (voiceSearch || request != null) {
                showMicDeniedMessage()
            }
        }

    // Downloads: Android 9 and older need WRITE_EXTERNAL_STORAGE before a file can be saved.
    private var pendingDownloadUrl: String? = null
    private var pendingDownloadTitle: String? = null

    private val storagePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val url = pendingDownloadUrl
            val title = pendingDownloadTitle
            pendingDownloadUrl = null
            pendingDownloadTitle = null
            if (granted && url != null) {
                Downloader.chooseAndStart(this, url, appWindow, title)
            } else if (!granted) {
                Snackbar.make(appWindow, R.string.storagePermissionDenied, Snackbar.LENGTH_LONG).show()
            }
        }

    private val speechRecognizer =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!text.isNullOrBlank()) {
                showBrowse()
                loadBrowse(SEARCH_URL + Uri.encode(text.trim()))
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before anything touches the window (enableEdgeToEdge does): it switches to AppTheme.
        installSplashScreen()
        // After an update the guides and notices are shown once more (they are read further down).
        Prefs(this).showMessagesAgainAfterUpdate(this)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        WebMedia.register(this)
        createdNight = isNight()
        setContentView(R.layout.activity_main)
        // The assembling-icon intro, only when the app is opened from its icon (links open right away).
        if (savedInstanceState == null && intent?.action == android.content.Intent.ACTION_MAIN) IntroView.show(this)

        prefs = Prefs(this)
        webView = findViewById(R.id.webView)
        pullRefresh = findViewById(R.id.pullRefresh)
        webArea = findViewById(R.id.webArea)
        appWindow = findViewById(R.id.appWindow)
        statusBarSpace = findViewById(R.id.statusBarSpace)
        bottomBar = findViewById(R.id.bottomBar)
        navBarSpace = findViewById(R.id.navBarSpace)
        topBar = findViewById(R.id.topBar)
        drawerLayout = findViewById(R.id.drawerLayout)
        sideDrawer = findViewById(R.id.sideDrawer)
        progressBar = findViewById(R.id.progress)

        applyWindowInsets()

        adBlocker = AdBlocker.shared(this, prefs)
        scripts = PageScripts(this, prefs, adBlocker, route = "browse")
        playerScripts = PageScripts(this, prefs, adBlocker, route = "player")

        configureWebView(webView)

        chromeClient = WardTubeChromeClient(
            findViewById<ProgressBar>(R.id.progress),
            findViewById<FrameLayout>(R.id.customViewContainer),
            FullscreenHandler { webView },
            this
        )
        webView.webChromeClient = chromeClient
        webView.webViewClient = WardTubeWebViewClient(adBlocker, scripts, this)
        webView.addJavascriptInterface(createBridge(webView), BRIDGE_NAME)
        // Download from any card: a long press on a video's picture or title opens its sheet. The browsing page gets it
        // here, the player's page (the list under the video) with each player (see createPlayerWebView).
        videoLongPress = VideoLongPress(
            activity = this,
            snackbarAnchor = appWindow,
            canOpen = { canOpenVideoSheet(it) },
            onDownload = { url, title -> if (!isDestroyed) startMenuDownload(url, title) },
            onShare = { link, title -> if (!isDestroyed) shareLink(link, title) },
        )
        videoLongPress.attach(webView)
        scripts.install(webView)
        watchScrollDirection(webView)
        setUpPullRefresh()

        playerHost = PlayerHost(
            area = webArea,
            container = findViewById(R.id.playerContainer),
            overlay = findViewById(R.id.miniOverlay),
            playPauseButton = findViewById<ImageButton>(R.id.miniPlayPause),
            closeButton = findViewById<ImageButton>(R.id.miniClose),
            createWebView = { createPlayerWebView() },
            releaseWebView = { releasePlayerWebView(it) },
            onModeChanged = { onPlayerModeChanged(it) },
            onSideSwipe = { view, x, y, dx, stray, ms ->
                (view as? WebView)?.let { openSideMenuBySwipe(x, y, dx, stray, ms, it, fromPlayer = true) }
            },
        )
        updateBarColors()

        // The Subscriptions tab: the app's own screen over YouTube's page (see SubsController).
        subs = SubsController(
            activity = this,
            area = webArea,
            browse = { webView },
            night = createdNight,
            enabled = { prefs.nativeSubs },
            openUrl = { openUrl(it) },
            onScrollDirection = { onPageScrolled(it) },
            openSideMenu = { openSideMenuFromSwipe() },
            onDownload = { url, title -> if (!isDestroyed) startMenuDownload(url, title) },
            onShare = { link, title -> if (!isDestroyed) shareLink(link, title) },
        )

        menuController = MenuController(
            activity = this,
            targets = targets,
            prefs = prefs,
            adBlocker = adBlocker,
            applyScriptSettings = { applyScriptSettings() },
            snackbarAnchor = appWindow,
            openBrowser = { startActivity(Intent(this, BrowserActivity::class.java)) },
            onThemeChanged = { recreateOnce() },
            onVoiceSearch = { startVoiceSearch() },
            onDownload = { startDownloadFlow(it) },
            onSleepTimerChanged = { updateSleepButton(force = true) },
            onMinimize = { playerHost.minimize() },
            onAutoHideBarChanged = { if (!prefs.autoHideBar) setBarHidden(false) },
            onSideMenuChanged = { applyBarMode() },
            pipAvailable = pipSupported,
            onPipChanged = { updatePipParams() },
            onNativeSubsChanged = { subs.onPage(webView.url) },
        )
        menuController.setUp(findViewById<ActionMenuView>(R.id.menu_main))
        sideMenu = SideMenu(this, drawerLayout, sideDrawer, menuController)
        findViewById<View>(R.id.btnSideMenu).setOnClickListener { sideMenu.open() }
        applyBarMode()

        // EasyList / Liste AR load in the background; pages opened from now on get their rules.
        adBlocker.addOnFiltersChanged(filtersListener)
        adBlocker.start()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    sideMenu.isOpen() -> sideMenu.back()
                    isFullscreen -> if (fullscreenGestures?.closeGuide() != true &&
                        fullscreenGestures?.showLockedHint() != true
                    ) exitFullscreen()
                    playerHost.mode == PlayerHost.Mode.EXPANDED -> playerHost.minimize()
                    // The Subscriptions screen's list of every channel is open: back closes it (the page stays).
                    ::subs.isInitialized && subs.onBack() -> Unit
                    webView.canGoBack() -> webView.goBack()
                    else -> finish()
                }
            }
        })

        val restored = savedInstanceState?.getString(STATE_URL)
        val restoredPlayer = savedInstanceState?.getString(STATE_PLAYER_URL)
        when {
            restored != null || restoredPlayer != null -> {
                loadBrowse(restored?.takeUnless { UrlUtils.isVideoUrl(it) } ?: browseHomepage())
                if (restoredPlayer != null) {
                    playerHost.play(restoredPlayer)
                    if (savedInstanceState?.getBoolean(STATE_PLAYER_MINI) == true) playerHost.minimize()
                }
            }
            !loadUrlFromIntent(intent) -> openUrl(prefs.homepage)
        }

        // The message about the ways to download a video: each time the app is opened, until "Don't show again" is pressed.
        // Not when the activity is only rebuilt (savedInstanceState is set then), so it does not come back by itself.
        if (savedInstanceState == null && !prefs.downloadGuideHidden) {
            appWindow.post { if (!isFinishing && !isDestroyed) DownloadGuideDialog.show(this, prefs) }
        }
    }

    // ---- Opening pages and videos ----

    /** True while a video is in the system's full-screen mode (in either WebView). */
    private val isFullscreen: Boolean
        get() = chromeClient.isFullscreen || playerChrome?.isFullscreen == true

    private fun exitFullscreen() {
        chromeClient.exitFullscreen()
        playerChrome?.exitFullscreen()
    }

    /** The start page of the browsing WebView (a video saved as the home page plays in the player instead). */
    private fun browseHomepage(): String =
        if (UrlUtils.isVideoUrl(prefs.homepage)) Prefs.DEFAULT_HOMEPAGE else prefs.homepage

    /**
     * A Short starts by itself, with its sound, when the app opens it (from the Subscriptions screen, a link, the
     * player): the page is loaded without any tap inside it, and WebView's default rule keeps the sound off until the
     * person taps the screen. The rule is lifted while a Short's page is the one on view (the player's WebView has it
     * lifted for the same reason) and put back on every other page of the browsing WebView, so no other page starts to
     * play by itself.
     */
    private fun allowAutoplayFor(url: String?) {
        webView.settings.mediaPlaybackRequiresUserGesture = !UrlUtils.isShortsPage(url)
    }

    private fun loadBrowse(url: String) {
        setBarHidden(false)
        browseLoaded = true
        allowAutoplayFor(url)
        if (::playerHost.isInitialized) {
            playerHost.miniHidden = UrlUtils.isShortsPage(url)
            updateShortTarget(url)
        }
        webView.loadUrl(url)
    }

    /** Opens a link: a video plays in the player, any other page loads in the browsing WebView. */
    private fun openUrl(url: String) {
        if (UrlUtils.isVideoUrl(url)) {
            openVideo(url)
        } else {
            showBrowse()
            loadBrowse(url)
        }
    }

    private fun openVideo(url: String) {
        if (!browseLoaded) loadBrowse(browseHomepage()) // something to browse behind the mini player
        errorSnackbar?.dismiss()
        errorSnackbar = null
        // NOT "true, because a video starts by itself": that armed the little window while the page was still loading, so
        // leaving the app at once opened a window with nothing to show (a black one). The window is armed only once the page
        // reports a picture that really plays (onPageVideoReport, or the poll for a video that is already open), as NouTube does;
        // leaving before that simply goes to the background, and with background play on the video plays as sound.
        videoPlaying = false
        updatePipParams()
        playerHost.play(url)
    }

    /** Hides a full-screen video behind the browsing page; it goes on playing in the mini player. */
    private fun showBrowse() {
        if (playerHost.mode == PlayerHost.Mode.EXPANDED) playerHost.minimize()
    }

    /** A link to another YouTube page was tapped in the player: show that page and leave the video playing. */
    private fun openPageFromPlayer(url: String) {
        if (isDestroyed) return
        if (UrlUtils.isShortsPage(url)) pausePlayerVideo() // Shorts play on their own
        showBrowse()
        loadBrowse(url)
    }

    /**
     * The Library's built-in player started to play: the YouTube video (the player's) pauses, and so does any video with sound of the
     * page being browsed (a Short, a preview that was unmuted), instead of going on under the Library's sound.
     */
    override fun pauseWebMedia() {
        PlayerController.pause()
        if (::webView.isInitialized) webView.evaluateJavascript(WebMedia.PAUSE_SCRIPT, null)
    }

    private fun pauseVideo() {
        PlayerController.pause()
        videoPlaying = false
        if (::playerHost.isInitialized) playerHost.setPlaying(false)
    }

    /**
     * Pauses the video of the player (the long one), never a Short of the browsing page: a Short that was opened is the thing
     * that plays, and the player's video waits behind it. Used when a Short is opened and on every change of Short.
     */
    private fun pausePlayerVideo() {
        PlayerController.pausePlayer()
        if (::playerHost.isInitialized) playerHost.setPlaying(false)
        if (!PlayerController.onShort) videoPlaying = false
    }

    private fun applyScriptSettings() {
        scripts.applySettings(webView)
        playerHost.webView?.let { playerScripts.applySettings(it) }
    }

    /** The bridge of [page], the WebView it is added to: the page's own requests that need to know which page asked (the sheet of a video) go back to it. */
    private fun createBridge(page: WebView) = NativeBridge(
        onOpenVideo = { url -> if (!isDestroyed) openVideo(url) },
        onOpenPage = { url -> openPageFromPlayer(url) },
        isMiniNow = { ::playerHost.isInitialized && playerHost.miniWanted },
        // The browsing page's answer is the shape of the window while a Short is in it (see enterShortPipUi), the player's its own.
        pipAspectNow = { if (page === webView) shortPipAspect else if (::playerHost.isInitialized) playerHost.pipAspect else 0f },
        onPipVideo = { width, height -> onPageVideoReport(width, height, fromBrowse = page === webView) },
        // A call (ringing or on) paused the video: it is not started again behind the person's back.
        canAutoResumeNow = {
            runCatching {
                (getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager).mode ==
                    android.media.AudioManager.MODE_NORMAL
            }.getOrDefault(true)
        },
        // The button on the player's page (wardtube.js, "Picture in picture: a button in the player").
        onEnterPip = { enterPipFromButton() },
        // The new video of next / previous plays in the window (wardtube.js, pipRedrawAsk): the window draws the page again.
        onPipRedraw = { if (!isDestroyed && ::playerHost.isInitialized) playerHost.redrawPip() },
        pipSupportedNow = { pipSupported },
        // The "Download video" row of the menu of a card's three dots (menu-download.js): the usual download flow, straight away.
        onMenuRowDownload = { url, title -> if (!isDestroyed) startMenuDownload(url, title) },
        // The same row, or the button beside the like / share buttons, under the video of a watch page: the video that page shows.
        onMenuRowDownloadCurrent = { url -> if (!isDestroyed) startDownloadFlow(url) },
        // The last way the page moves a Short on (wardtube.js, moveShort): a real swipe on the browsing page, only while a Short is on view.
        onSwipeShort = { dir -> if (!isDestroyed && page === webView && PlayerController.onShort) PlayerController.swipeShort(dir) },
    )

    // ---- The video player ----

    @SuppressLint("SetJavaScriptEnabled")
    private fun createPlayerWebView(): BackgroundWebView {
        val view = BackgroundWebView(this)
        configureWebView(view)
        // The video starts by itself when it opens: there is no tap inside this page to count as a user gesture.
        view.settings.mediaPlaybackRequiresUserGesture = false
        val chrome = WardTubeChromeClient(
            findViewById<ProgressBar>(R.id.progress),
            findViewById<FrameLayout>(R.id.customViewContainer),
            FullscreenHandler { view },
            this
        )
        playerChrome = chrome
        view.webChromeClient = chrome
        view.webViewClient = WardTubeWebViewClient(adBlocker, playerScripts, PlayerPageEvents())
        view.addJavascriptInterface(createBridge(view), BRIDGE_NAME)
        // A long press on a video of the list under the player's video opens the same sheet as on the browsing page.
        videoLongPress.attach(view)
        view.keepVisible = prefs.backgroundPlay
        playerNavigatedAwayFrom = null
        playerScripts.install(view)
        return view
    }

    private fun releasePlayerWebView(view: BackgroundWebView) {
        playerScripts.forget()
        playerChrome?.exitFullscreen()
        playerChrome = null
        view.stopLoading()
        view.destroy()
    }

    private fun onPlayerModeChanged(mode: PlayerHost.Mode) {
        // Full screen puts the player's video in front of a Short that may be on the browsing page, and the small box gives it back.
        updateShortTarget()
        // A long video in front of a Short of the browsing page: the Short stops instead of playing on behind it, unseen.
        if (mode == PlayerHost.Mode.EXPANDED && UrlUtils.isShortsPage(webView.url)) webView.evaluateJavascript(WebMedia.PAUSE_SCRIPT, null)
        if (mode == PlayerHost.Mode.EXPANDED) setBarHidden(false)
        updateBarColors()
        updateBackgroundPlayback()
        if (::menuController.isInitialized) menuController.setVideoFullScreen(mode == PlayerHost.Mode.EXPANDED)
        updateDownloadButton()
        if (mode != PlayerHost.Mode.NONE && prefs.backgroundPlay) askForNotificationPermission()
        if (mode == PlayerHost.Mode.NONE) videoPlaying = false
        updatePipParams()
    }

    /**
     * The download button of the bottom bar is only at full strength (otherwise dimmed, never hidden, so the other
     * buttons do not move) while there is something to download: a video open in the player (full screen or in the
     * mini player), a Short on the browsing page, or a playlist / channel page (downloaded as a list). The video of a
     * card is downloaded by a long press on it or by the row of its three-dots menu (see [VideoLongPress]).
     * [browseUrl] is the page of the browsing WebView.
     */
    private fun updateDownloadButton(browseUrl: String? = webView.url) {
        if (!::menuController.isInitialized || !::playerHost.isInitialized) return
        val somethingToDownload = playerHost.isActive ||
            UrlUtils.isShortsPage(browseUrl) ||
            (browseUrl != null && isListPage(browseUrl))
        menuController.setDownloadVisible(somethingToDownload)
    }

    /** The bars are dark while a video is full screen, in the app's colour while browsing. */
    private fun updateBarColors() {
        val watching = playerHost.mode == PlayerHost.Mode.EXPANDED
        val color = ContextCompat.getColor(this, if (watching) R.color.barWatch else R.color.barBrowse)
        statusBarSpace.setBackgroundColor(color)
        topBar.setBackgroundColor(color)
        bottomBar.setBackgroundColor(color)
        navBarSpace.setBackgroundColor(color)
    }

    /**
     * The player's page was left for another YouTube page (a search or a tap that the page script could not catch). YouTube drops the
     * video when it does that, and going back in the page's history made it start again from its first second. The same video is
     * loaded again instead, at the second the page last reported (wardtube.js, lastTime), and plays on behind the page that is shown.
     */
    private fun putVideoBack(player: WebView) {
        val videoUrl = playerHost.lastVideoUrl
        if (videoUrl == null) {
            if (player.canGoBack()) player.goBack()
            return
        }
        player.evaluateJavascript("(window.__wardtube&&window.__wardtube.lastTime&&window.__wardtube.lastTime())||0") { value ->
            if (isDestroyed || playerHost.webView !== player) return@evaluateJavascript
            val seconds = value?.trim('"')?.toDoubleOrNull()?.toInt() ?: 0
            playerHost.reopen(UrlUtils.withStartTime(videoUrl, seconds))
        }
    }

    /** What the player's WebView reports back. */
    private inner class PlayerPageEvents : PageEvents {

        override fun onPageChanged(url: String?) {
            if (url == null || !UrlUtils.isYouTubeUrl(url)) return
            if (UrlUtils.isVideoUrl(url)) {
                playerNavigatedAwayFrom = null
                playerHost.noteUrl(url)
                playerHost.remeasureSoon()
                return
            }
            // YouTube moved the player's page to something that is not a video without loading it (a tap the page
            // script could not catch): put the video back and show that page in the browsing WebView instead.
            if (url == playerNavigatedAwayFrom) return
            playerNavigatedAwayFrom = url
            val player = playerHost.webView ?: return
            putVideoBack(player)
            openPageFromPlayer(url)
        }

        override fun onInternalNavigation(url: String): Boolean {
            if (UrlUtils.isVideoUrl(url)) return false
            webArea.post { openPageFromPlayer(url) }
            return true
        }

        override fun onLoadError(kind: ErrorKind, description: String) {
            showLoadError(kind, description) { playerHost.webView?.reload() }
        }

        override fun onRenderProcessGone() = handleRendererGone()
    }

    /** Tells the activity when one of the two WebViews goes full screen or back. */
    private inner class FullscreenHandler(private val target: () -> WebView?) :
        WardTubeChromeClient.FullscreenListener {
        override fun onFullscreenChanged(fullscreen: Boolean) = handleFullscreen(fullscreen, target())

        // In the little window the page is not let into full screen (YouTube asks for it again when the window's shape
        // changes, which put the landscape lock and the app's bars back inside the window). The same while the window is being
        // left: Android says it is over before it has grown back, the page then sees small in-between sizes, and a full-screen
        // request made for one of them attached the video to a window that was not ready (the picture went black, the sound
        // went on). NouTube refuses it for the same reason (content/player.ts: "Entering fullscreen while backgrounded ...").
        override fun canEnterFullscreen(): Boolean =
            !pipUiOn && !isInPictureInPictureMode && !leavingForPip() && !playerExitHeld()
    }

    // ---- Setup ----

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            statusBarSpace.updateLayoutParams { height = bars.top }
            bottomBar.updatePadding(bottom = bars.bottom)
            appWindow.updatePadding(left = bars.left, right = bars.right)
            // The side menu reaches under the system bars like the page does, and keeps its rows clear of them.
            sideDrawer.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            navigationInset = bars.bottom
            updateNavBarSpace()
            insets
        }
    }

    // ---- Bottom bar or side menu ----

    /**
     * Puts the screen in the mode the "Side menu" switch of the three-dots menu says ([Prefs.sideMenu]), now and at start.
     *
     * Normal: the bottom bar, the page's progress line on its top edge, no top bar, the drawer off.
     * Side menu: the bottom bar is gone for good, a slim bar at the top holds the three-bars button that opens the
     * drawer (it slides away while scrolling down, like the bottom bar does, see [slideTopBar]), and the progress line
     * moves to that bar's lower edge, which is the top edge of the page. A swipe on the page opens the drawer too.
     */
    private fun applyBarMode() {
        val side = prefs.sideMenu
        bottomBar.animate().cancel()
        bottomBar.translationY = 0f
        // Whichever bar was away is back when the mode changes.
        barHidden = false
        resetTopBarSlide()
        // While the little picture-in-picture window is up every bar is hidden; showChrome(true) brings the right ones back.
        if (!pipUiOn) {
            topBar.visibility = if (side) View.VISIBLE else View.GONE
            bottomBar.visibility = if (side) View.GONE else View.VISIBLE
        }
        moveProgress(if (side) topBar as ViewGroup else bottomBar as ViewGroup, if (side) Gravity.BOTTOM else Gravity.TOP)
        sideMenu.setActive(side)
        updateNavBarSpace()
    }

    /** The page's progress line sits on the edge of whichever bar is on screen. */
    private fun moveProgress(to: ViewGroup, gravity: Int) {
        if (progressBar.parent === to) return
        (progressBar.parent as? ViewGroup)?.removeView(progressBar)
        val height = (PROGRESS_HEIGHT_DP * resources.displayMetrics.density).toInt()
        to.addView(progressBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height, gravity))
    }

    /** The notices (load error, tip) sit above the bottom bar; with the side menu there is none, so they sit at the bottom of the page. */
    private fun snackbarAnchorView(): View? = if (prefs.sideMenu) null else bottomBar

    // ---- Hiding the bar (the bottom bar, or the top bar of the side menu mode) while scrolling ----

    /** True while the bar of the current mode is slid away: the bottom bar, or the top bar in the side menu mode. */
    private var barHidden = false
    private var barHeight = 0
    private var navigationInset = 0

    /**
     * While the bar is hidden (or in the side menu mode, where there is no bottom bar), the page keeps clear of the
     * system navigation bar through this space instead.
     */
    private fun updateNavBarSpace() {
        val height = if (barHidden || prefs.sideMenu) navigationInset else 0
        if (navBarSpace.layoutParams.height != height) navBarSpace.updateLayoutParams { this.height = height }
    }

    /**
     * Slides the bar away ([hidden] = true), freeing its space for the page, or brings it back. It is the bottom bar,
     * or the slim top bar in the side menu mode.
     */
    private fun setBarHidden(hidden: Boolean) {
        if (!::bottomBar.isInitialized || hidden == barHidden) return
        barHidden = hidden
        if (prefs.sideMenu) {
            slideTopBar(hidden)
            return
        }
        bottomBar.animate().cancel()
        if (hidden) {
            barHeight = bottomBar.height
            bottomBar.animate()
                .translationY(barHeight.toFloat())
                .setDuration(BAR_ANIMATION_MS)
                .withEndAction {
                    if (barHidden) {
                        bottomBar.visibility = View.GONE
                        bottomBar.translationY = 0f
                        updateNavBarSpace()
                    }
                }
                .start()
        } else {
            updateNavBarSpace()
            if (bottomBar.visibility != View.VISIBLE) {
                bottomBar.visibility = View.VISIBLE
                bottomBar.translationY = barHeight.toFloat()
            }
            // Still sliding out? Then it simply turns around from where it is.
            bottomBar.animate().translationY(0f).setDuration(BAR_ANIMATION_MS).start()
        }
    }

    /**
     * The top bar of the side menu mode slides up and away together with the page under it, so the page keeps its
     * picture while it moves; once both are out, the bar leaves the layout and the page grows into its place (one resize
     * at the end, not one per frame). Coming back, the bar re-enters the layout first and both slide down again.
     * The bar fades as it goes, so its button does not glide across the status bar.
     */
    private fun slideTopBar(hidden: Boolean) {
        val distance = -topBar.layoutParams.height.toFloat()
        topBar.animate().cancel()
        webArea.animate().cancel()
        if (hidden) {
            topBar.animate().translationY(distance).alpha(0f).setDuration(BAR_ANIMATION_MS).start()
            webArea.animate().translationY(distance).setDuration(BAR_ANIMATION_MS)
                .withEndAction {
                    if (barHidden && prefs.sideMenu) {
                        topBar.visibility = View.GONE
                        resetTopBarSlide()
                    }
                }
                .start()
        } else {
            if (topBar.visibility != View.VISIBLE) {
                // The layout puts the page below the bar at once; the slide offset keeps it where it was on screen.
                topBar.visibility = View.VISIBLE
                topBar.translationY = distance
                topBar.alpha = 0f
                webArea.translationY = distance
            }
            // Still sliding out? Then it simply turns around from where it is.
            topBar.animate().translationY(0f).alpha(1f).setDuration(BAR_ANIMATION_MS).start()
            webArea.animate().translationY(0f).setDuration(BAR_ANIMATION_MS).start()
        }
    }

    /** Stops any slide of the top bar and puts it and the page back at the place the layout gives them. */
    private fun resetTopBarSlide() {
        topBar.animate().cancel()
        webArea.animate().cancel()
        topBar.translationY = 0f
        topBar.alpha = 1f
        webArea.translationY = 0f
    }

    /**
     * Follows the finger on the browsing page: dragging up (scrolling down) hides the bar (the bottom bar, or the top
     * bar of the side menu mode), dragging down (scrolling up) shows it again. It also notices a sideways swipe that
     * opens the side menu (see [openSideMenuBySwipe]). Touches are only watched, never consumed, so the page scrolls
     * as usual.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun watchScrollDirection(view: WebView) {
        val density = resources.displayMetrics.density
        val threshold = BAR_SCROLL_THRESHOLD_DP * density
        var lastX = 0f
        var lastY = 0f
        var travelled = 0f
        var resync = false
        // For the sideways swipe: where the touch began (in the page's own pixels, for the question to the page, and on the
        // screen, to measure by), how far it strayed up or down, and whether it is still a one-finger swipe.
        var downX = 0f
        var downY = 0f
        var screenDownX = 0f
        var screenDownY = 0f
        var strayY = 0f
        var swipe = false
        // The finger is followed in screen coordinates (rawX/rawY): the top bar's slide moves the page itself, which would
        // otherwise read as the finger moving the other way and turn the bar around while it is still going.
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.rawX
                    lastY = event.rawY
                    travelled = 0f
                    resync = false
                    downX = event.x
                    downY = event.y
                    screenDownX = event.rawX
                    screenDownY = event.rawY
                    strayY = 0f
                    swipe = true
                }
                // A finger was added or lifted (pinch zoom): the position kept so far no longer belongs to
                // the finger that is left, so measure again from where it is instead of counting a jump.
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                    resync = true
                    swipe = false
                }
                MotionEvent.ACTION_UP -> {
                    if (swipe) {
                        openSideMenuBySwipe(downX, downY, event.rawX - screenDownX, strayY, event.eventTime - event.downTime)
                    }
                    swipe = false
                }
                MotionEvent.ACTION_CANCEL -> swipe = false
                MotionEvent.ACTION_MOVE -> if (event.pointerCount == 1) {
                    strayY = kotlin.math.max(strayY, kotlin.math.abs(event.rawY - screenDownY))
                    if (resync) {
                        lastX = event.rawX
                        lastY = event.rawY
                        travelled = 0f
                        resync = false
                    } else {
                        val dx = event.rawX - lastX
                        val dy = event.rawY - lastY
                        lastX = event.rawX
                        lastY = event.rawY
                        if (kotlin.math.abs(dy) > kotlin.math.abs(dx)) {
                            // Distance in one direction; it starts over when the finger turns around.
                            travelled = if (travelled * dy < 0f) dy else travelled + dy
                            if (travelled <= -threshold) onPageScrolled(down = true)
                            else if (travelled >= threshold) onPageScrolled(down = false)
                        }
                    }
                }
            }
            false
        }
    }

    /**
     * A quick sideways swipe across the browsing page (or the open video's page, below the video itself: see
     * [PLAYER_SWIPE_PROBE_JS]), toward the middle of the screen from the side where the drawer
     * is (to the left in Arabic, where the drawer is on the right), opens the side menu: the same drawer as the
     * three-bars button, without reaching for the button or for the screen's edge (where the system's own Back
     * gesture sits). [dx] is how far the finger went sideways (the sign tells which way), [stray] the most it went up
     * or down, and [duration] how long the touch lasted.
     *
     * Only a clearly sideways, long and quick swipe counts, so scrolling the page (even with a drift) and slow drags
     * never open it. A row inside the page that scrolls sideways (YouTube's chips, the Shorts shelf), or a slider,
     * keeps its own swipe: the page is asked what is under the place where the touch began ([SWIPE_PROBE_JS]) and the
     * menu opens only when it is not one of those.
     */
    private fun openSideMenuBySwipe(
        startX: Float, startY: Float, dx: Float, stray: Float, duration: Long,
        view: WebView = webView, fromPlayer: Boolean = false,
    ) {
        if (!sideMenuMayOpenBySwipe(fromPlayer)) return
        val towardMiddle = if (drawerLayout.layoutDirection == View.LAYOUT_DIRECTION_RTL) -dx else dx
        val density = resources.displayMetrics.density
        if (towardMiddle < SIDE_SWIPE_MIN_DP * density) return
        if (stray > towardMiddle * SIDE_SWIPE_MAX_SLANT || duration > SIDE_SWIPE_MAX_MS) return
        // The player's page is asked in the view's own pixels (with the view's width, so it finds its own scale); a swipe
        // that begins on the video (its seek bar included) is the video's own and never opens the menu.
        val js = if (fromPlayer) {
            "$PLAYER_SWIPE_PROBE_JS(${startX.toInt()},${startY.toInt()},${view.width})"
        } else {
            "$SWIPE_PROBE_JS(${(startX / density).toInt()},${(startY / density).toInt()})"
        }
        view.evaluateJavascript(js) { insideScroller ->
            // "false" only: a page that cannot answer (still loading, an error page) does not open the menu.
            if (insideScroller == "false") openSideMenuFromSwipe(fromPlayer)
        }
    }

    /**
     * A swipe opens the side menu only in that mode, when it is not open yet, and not over a full screen (landscape)
     * video, picture in picture or the little window. The browsing page and the Subscriptions screen ask with
     * [fromPlayer] false (they are under the player while it is open, so they only count while it is not); the open
     * player's page asks with it true and counts only while the player is the screen.
     */
    private fun sideMenuMayOpenBySwipe(fromPlayer: Boolean = false): Boolean =
        !isDestroyed && prefs.sideMenu && ::sideMenu.isInitialized && !sideMenu.isOpen() &&
            !isFullscreen && !pipUiOn &&
            (playerHost.mode == PlayerHost.Mode.EXPANDED) == fromPlayer

    /** Opens the side menu for a swipe (also the one on the Subscriptions screen), if it may open now. */
    private fun openSideMenuFromSwipe(fromPlayer: Boolean = false) {
        if (sideMenuMayOpenBySwipe(fromPlayer)) sideMenu.open()
    }

    private fun onPageScrolled(down: Boolean) {
        if (!prefs.autoHideBar || isFullscreen) return
        if (playerHost.mode == PlayerHost.Mode.EXPANDED) return
        // The load-error notice (with Refresh) is anchored to the bottom bar: while it is up the bar must not slide away,
        // or a drag on the error page would take the Refresh button with it. (With the side menu it sits on the page.)
        if (down && !prefs.sideMenu && errorSnackbar?.isShownOrQueued == true) return
        // Shorts swipe up and down all the time: keep the bar where it is reachable and do not resize the page.
        if (UrlUtils.isShortsPage(webView.url)) {
            setBarHidden(false)
            return
        }
        setBarHidden(down)
    }

    // ---- Pull down to refresh ----

    /**
     * Pulling the browsing page down from its top loads it again, like YouTube's own app (the Subscriptions screen
     * does the same for its own list). The layer only takes the pull when [canPullRefresh] says the page is at its top.
     */
    private fun setUpPullRefresh() {
        val night = createdNight
        pullRefresh.setColorSchemeColors(if (night) 0xFF3EA6FF.toInt() else 0xFF065FD4.toInt())
        pullRefresh.setProgressBackgroundColorSchemeColor(if (night) 0xFF272727.toInt() else 0xFFF2F2F2.toInt())
        // The callback answers "can the page still scroll up?": yes means the pull is left to the page.
        pullRefresh.setOnChildScrollUpCallback { _, _ -> !canPullRefresh() }
        pullRefresh.setOnRefreshListener { refreshBrowse() }
        pullRefresh.onTouchStart = { x, y -> probePullTop(x, y) }
    }

    /**
     * True when a pull may start: the page is a plain page of YouTube (not a Short, which moves up and down by itself, not
     * a video, not a sign-in page), nothing covers it, and it is at its top.
     */
    private fun canPullRefresh(): Boolean =
        pullPageEligible() && !pullListScrolled && webView.scrollY <= 0 && !webView.canScrollVertically(-1)

    /** The page on view is one that a pull may refresh (whatever its scroll position is). */
    private fun pullPageEligible(): Boolean {
        if (isFullscreen) return false
        if (::playerHost.isInitialized && playerHost.mode == PlayerHost.Mode.EXPANDED) return false
        val url = webView.url ?: return false
        if (!UrlUtils.isYouTubeUrl(url) || UrlUtils.isShortsPage(url) || UrlUtils.isVideoUrl(url)) return false
        return !Uri.parse(url).host.orEmpty().startsWith("accounts.")
    }

    /**
     * A finger went down on the page: finds out whether a list inside the page, under the finger, is scrolled. YouTube's
     * pages scroll as a whole (the WebView knows that: [canPullRefresh] asks it), but a list that scrolls inside the page
     * would look like the top to the WebView, so the page itself is asked, once per touch. The layer has to say yes
     * to a touch when it starts (it cannot begin a pull later), so a pull is allowed until the page answers, which takes
     * a few milliseconds, far less than a pull needs to begin. Only an answer of "false" blocks: a page that cannot answer
     * (still loading, or an error page) is let through, and the WebView's own position decides.
     */
    private fun probePullTop(x: Float, y: Float) {
        pullListScrolled = false
        if (webView.scrollY > 0 || !pullPageEligible()) return
        val density = resources.displayMetrics.density
        webView.evaluateJavascript("$PULL_PROBE_JS(${(x / density).toInt()},${(y / density).toInt()})") { result ->
            pullListScrolled = result == "false"
        }
    }

    /** The pull was let go: the page loads again, and the spinner stays until it has (see [endPullRefresh]). */
    private fun refreshBrowse() {
        errorSnackbar?.dismiss()
        errorSnackbar = null
        val url = webView.url
        if (url.isNullOrEmpty() || url == "about:blank") loadBrowse(browseHomepage()) else webView.reload()
        // The spinner stops when the page has loaded; this is only for a load that never ends.
        pullRefresh.removeCallbacks(stopPullSpinner)
        pullRefresh.postDelayed(stopPullSpinner, PULL_REFRESH_MAX_MS)
    }

    private fun endPullRefresh() {
        if (!::pullRefresh.isInitialized || !pullRefresh.isRefreshing) return
        pullRefresh.removeCallbacks(stopPullSpinner)
        pullRefresh.isRefreshing = false
    }

    /** Settings shared by the browsing WebView and the player. */
    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(view: WebView) {
        CookieHelper.setAccepting(view, prefs.cookies)

        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        view.settings.apply {
            javaScriptEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            allowFileAccess = false
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        view.apply {
            isHorizontalScrollBarEnabled = false
            isScrollbarFadingEnabled = true
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.webBackground))
            // No setNetworkAvailable(true) here (it was, until 2.6.201): that call switches off the WebView's own watching of the
            // phone's connection and leaves it as it was at that moment, so an app opened offline stayed "offline"
            // (net::ERR_INTERNET_DISCONNECTED) after the connection came back, and "Refresh" could not help.
        }
        applyWebViewDarkMode(view)
    }

    private fun isNight(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /**
     * In dark mode the WebView shows YouTube's own dark theme, and darkens pages that have none.
     * The app theme (DayNight) decides whether the WebView treats the app as dark.
     */
    @Suppress("DEPRECATION")
    private fun applyWebViewDarkMode(view: WebView) {
        val night = isNight()
        when {
            WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING) ->
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(view.settings, night)
            WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK) -> {
                WebSettingsCompat.setForceDark(
                    view.settings,
                    if (night) WebSettingsCompat.FORCE_DARK_ON else WebSettingsCompat.FORCE_DARK_OFF
                )
                if (night && WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK_STRATEGY)) {
                    WebSettingsCompat.setForceDarkStrategy(
                        view.settings,
                        WebSettingsCompat.DARK_STRATEGY_PREFER_WEB_THEME_OVER_USER_AGENT_DARKENING
                    )
                }
            }
        }
    }

    /** Rebuilds the activity with the new theme. The saved URL is restored by onCreate(). */
    private fun recreateOnce() {
        if (recreating) return
        recreating = true
        recreate()
    }

    // ---- Picture in picture ----
    //
    // Leaving the app while a video plays shrinks the whole window into the system's small floating window (Android 8+).
    // The window then shows only the video, the way the mini player shows it (see PlayerHost.enterPip), and has the
    // system's own buttons plus previous, play/pause and next. Closing the window pauses the video; tapping it brings the app back.

    /** Android 8 or newer, on a phone that has the feature (some makers switch it off). */
    private val pipSupported: Boolean by lazy {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    }

    /** The app's bars are hidden and the player fills the window. */
    private var pipUiOn = false

    /** When enterPictureInPictureMode was asked for: onPause must not pause the video that is about to be shown there. */
    private var pipAskedAt = 0L

    /**
     * What was true at the moment the user left the app (Home / Recents), before the window starts to shrink: the player's
     * video was in the system's full screen, and it was playing. While the window shrinks, the page can leave full screen
     * by itself (its viewport turns upright) BEFORE [onPictureInPictureModeChanged] arrives. [isFullscreen] is false by then,
     * and the window used to be set up like one that came from the normal watch page: the box measured in full screen was
     * kept, the page was not laid out again and a video the page paused was not started again. Whether that happened
     * depended on the timing, so the window came out right only some of the times. It is remembered here, at the one
     * moment that is certain.
     */
    private var playerFullscreenAtLeave = false
    private var playingAtLeave = false
    private var leftAppAt = 0L

    /** Android 12+: the system enters picture in picture by itself when the user goes Home (set through the params). */
    private var pipArmed = false

    /** What was last handed to setPictureInPictureParams, so it is only sent again when it changes. */
    private var pipParamsKey = ""

    /**
     * The shape last handed to Android for the little window (setPictureInPictureParams / enterPictureInPictureMode): the
     * window comes out in it, so it is the best answer to "what shape is the window?" at the moment it appears.
     */
    private var pipRatioInEffect: Rational? = null

    /**
     * The shape of the little window while it is on screen. The player's box in it is the app's own (PlayerHost.enterPip),
     * so the shape is decided once, when the window appears, and kept: what the page reports about its player's box while
     * the window is up is the box this shape made, and must not feed back into the window's shape.
     */
    private var pipWindowRatio: Rational? = null

    /** Until when a "user leaves" signal is really the app opening one of its own screens or a permission dialog. */
    private var ownLaunchUntil = 0L

    /** From the player's last report (and what the app itself did since): playing now, and the two shapes it has. */
    private var videoPlaying = false
    private var videoAspect = 0f
    private var boxAspect = 0f

    /** When the window's play / pause button was last pressed: a poll just after it can still report the old state. */
    private var pipToggledAt = 0L

    private var pipReceiverOn = false

    /** The buttons of the little window: previous, play/pause and next. */
    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_PIP_TOGGLE -> {
                    PlayerController.toggle()
                    pipToggledAt = SystemClock.uptimeMillis()
                    videoPlaying = !videoPlaying // the polls say what really happened once the page has reacted
                    updatePipParams()
                }
                // Same behaviour as the notification's buttons (see PlaybackService.skip and wardtube.js).
                ACTION_PIP_PREVIOUS -> PlayerController.previous()
                ACTION_PIP_NEXT -> PlayerController.next()
            }
        }
    }

    /** Android calls onUserLeaveHint for the app's own startActivity and permission dialogs too: those are marked. */
    private fun markOwnLaunch() {
        ownLaunchUntil = SystemClock.uptimeMillis() + OWN_LAUNCH_MS
    }

    /** Called as the user leaves the app: remembers what the window is about to be made from (see [playerFullscreenAtLeave]). */
    private fun rememberStateAtLeave() {
        playerFullscreenAtLeave = playerChrome?.isFullscreen == true
        playingAtLeave = videoPlaying
        leftAppAt = SystemClock.uptimeMillis()
    }

    private fun forgetStateAtLeave() {
        playerFullscreenAtLeave = false
        playingAtLeave = false
        leftAppAt = 0L
    }

    /**
     * The app was just left and the little window has not come yet: the page may not go back into full screen now (it asks
     * again when the window's shape changes), which would put the landscape lock and the app's bars inside the window.
     */
    private fun leavingForPip(): Boolean {
        if (!pipSupported) return false
        // Asked for by the button on the player: the window is coming whether or not the Home switch of the menu is on.
        if (SystemClock.uptimeMillis() - pipAskedAt < PIP_ASK_WINDOW_MS) return true
        return !resumed && prefs.pipAuto && SystemClock.uptimeMillis() - leftAppAt < PIP_LEAVE_MEMORY_MS
    }

    private fun canEnterPip(): Boolean =
        pipSupported && ::playerHost.isInitialized && (playerHost.canPip || PlayerController.onShort)

    /** The little window was just left and the player still shows its picture until the window has its size back (see PlayerHost.exitHolding). */
    private fun playerExitHeld(): Boolean = ::playerHost.isInitialized && playerHost.exitHolding

    /** True in the little window, and for a moment before it (asked for, or Android 12+ is about to do it by itself). */
    private fun isPipActiveOrComing(): Boolean = pipSupported &&
        (isInPictureInPictureMode || pipArmed || SystemClock.uptimeMillis() - pipAskedAt < PIP_ASK_WINDOW_MS)

    /**
     * The player's page said what plays, at once (NativeBridge.setPipVideo; "Picture in picture: what the page tells the app" in
     * wardtube.js): a picture of [width] x [height] is playing, or 0 x 0 when nothing that the window could show is. This arms the
     * window the moment a video starts and disarms it the moment the video pauses, where [onVideoState] only knows at the
     * next poll (up to 3 seconds later while the video is full screen): leaving the app inside that time found the window not
     * armed, or armed for a video that had just been paused. Same grace after the window's own button as the poll has.
     */
    private fun onPageVideoReport(width: Int, height: Int, fromBrowse: Boolean = false) {
        if (isDestroyed || !::playerHost.isInitialized) return
        // Only the page the controls act on is listened to: a Short of the browsing page, or else the player's video. The
        // pause of the player's video behind a Short, or a preview of the home page, must not turn the window off.
        if (fromBrowse != PlayerController.onShort) return
        val playing = width > 0 && height > 0
        if (playing) videoAspect = width.toFloat() / height
        if (SystemClock.uptimeMillis() - pipToggledAt > PIP_TOGGLE_GRACE_MS) videoPlaying = playing
        updatePipParams()
    }

    /** The player's report (every second or three): keeps the window's shape and play/pause button up to date. */
    private fun onVideoState(state: PlayerController.State?) {
        if (isDestroyed || !::playerHost.isInitialized) return
        if (SystemClock.uptimeMillis() - pipToggledAt > PIP_TOGGLE_GRACE_MS) videoPlaying = state?.playing == true
        if (state != null) {
            if (state.videoWidth > 0 && state.videoHeight > 0) videoAspect = state.videoWidth.toFloat() / state.videoHeight
            if (state.boxWidth > 0 && state.boxHeight > 0) boxAspect = state.boxWidth.toFloat() / state.boxHeight
        }
        updatePipParams()
    }

    /**
     * The window's shape: the picture's own while the video is in the system's full screen, the page's player box
     * otherwise (that is what the window shows), 16:9 until either is known. Android refuses shapes beyond 2.39:1.
     */
    private fun pipRatio(): Rational {
        pipWindowRatio?.let { return it } // the window is up: its shape is fixed (see [pipWindowRatio])
        val aspect = when {
            // A Short fills the window with its own picture (vertical, as a rule): the player's box is not what is shown.
            PlayerController.onShort -> if (videoAspect > 0f) videoAspect else SHORT_DEFAULT_ASPECT
            isFullscreen && videoAspect > 0f -> videoAspect
            boxAspect > 0f -> boxAspect
            videoAspect > 0f -> videoAspect
            else -> 16f / 9f
        }.coerceIn(PIP_MIN_ASPECT, PIP_MAX_ASPECT)
        return Rational((aspect * 1000f).roundToInt(), 1000)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun pipAction(iconRes: Int, labelRes: Int, action: String, requestCode: Int): RemoteAction {
        val icon = Icon.createWithResource(this, iconRes)
        val label = getString(labelRes)
        val intent = PendingIntent.getBroadcast(
            this, requestCode, Intent(action).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return RemoteAction(icon, label, label, intent)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun pipPlayPauseAction(): RemoteAction =
        // Each state has its own label and request code: the system window did not redraw a button that differed only by its icon.
        if (videoPlaying) pipAction(R.drawable.ic_pause_white_24dp, R.string.pipPause, ACTION_PIP_TOGGLE, PIP_REQUEST_PAUSE)
        else pipAction(R.drawable.ic_play_white_24dp, R.string.pipPlay, ACTION_PIP_TOGGLE, PIP_REQUEST_PLAY)

    /**
     * Previous, play/pause, next. Android shows only as many buttons as the phone allows (three on almost every
     * phone); on one that allows fewer, play/pause alone is kept.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    private fun pipActions(): List<RemoteAction> {
        val playPause = pipPlayPauseAction()
        if (maxNumPictureInPictureActions < 3) return listOf(playPause)
        val previous = pipAction(R.drawable.ic_skip_previous_white_24dp, R.string.previousVideo, ACTION_PIP_PREVIOUS, PIP_REQUEST_PREVIOUS)
        val next = pipAction(R.drawable.ic_skip_next_white_24dp, R.string.nextVideo, ACTION_PIP_NEXT, PIP_REQUEST_NEXT)
        // The window is drawn by the system, so it follows the phone's language, not the app's: on a right-to-left phone
        // it puts the first button on the right, which would show "previous" on the right with an arrow pointing left.
        val rtl = Resources.getSystem().configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        return if (rtl) listOf(next, playPause, previous) else listOf(previous, playPause, next)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun buildPipParams(ratio: Rational, sourceRect: Rect?): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(ratio)
            .setActions(pipActions())
        if (sourceRect != null) builder.setSourceRectHint(sourceRect)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(pipArmed)
            builder.setSeamlessResizeEnabled(false) // for video, the system's smooth resize looks worse than a crisp one
        }
        return builder.build()
    }

    /**
     * Tells Android what the little window should look like and, from Android 12 on, whether it may enter it by itself
     * when the user goes Home (only while a video that can be shown plays and the menu switch is on). Cheap to call:
     * nothing is sent unless something changed.
     */
    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !pipSupported) return
        if (isDestroyed || isFinishing || !::playerHost.isInitialized) return
        pipArmed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && prefs.pipAuto && videoPlaying &&
            (playerHost.canPip || PlayerController.onShort)
        val ratio = pipRatio()
        val sourceRect = pipSourceRect(ratio)
        val key = "$ratio|$videoPlaying|$pipArmed|$sourceRect"
        if (key == pipParamsKey) return
        pipParamsKey = key
        try {
            setPictureInPictureParams(buildPipParams(ratio, sourceRect))
            pipRatioInEffect = ratio
        } catch (e: Exception) {
            // The system refused the params (the feature was switched off meanwhile): the app works without them.
        }
    }

    /**
     * Where the video is now, for the system's shrinking animation. None while the video is in the system's full screen:
     * the player's own box is hidden behind it then, and its old place would crop the window to the wrong part.
     */
    private fun pipSourceRect(ratio: Rational): Rect? =
        if (isFullscreen || PlayerController.onShort) null else playerHost.pipSourceRect(ratio.toFloat())

    /** Asks Android to shrink the app into the little window now. Returns false when that is not possible. */
    private fun enterPip(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !canEnterPip() || isInPictureInPictureMode) return false
        return try {
            pipAskedAt = SystemClock.uptimeMillis()
            menuController.dismissSheet()
            val ratio = pipRatio()
            val entered = enterPictureInPictureMode(buildPipParams(ratio, pipSourceRect(ratio)))
            if (entered) pipRatioInEffect = ratio else pipAskedAt = 0L
            entered
        } catch (e: Exception) {
            pipAskedAt = 0L
            false
        }
    }

    /**
     * The picture-in-picture button on the player's page was pressed (NativeBridge.enterPip): the same little window that opens
     * when the person leaves with Home, asked for by hand. It works whether or not the menu's switch for leaving with Home is on:
     * that switch is only about the window coming by itself.
     *
     * What the window is made from is remembered first, at the one moment that is certain, exactly as when the person leaves
     * (see [rememberStateAtLeave]): from the system's full screen the page can leave full screen by itself before the window
     * is announced. [onResume] forgets it again, and [enterPipUi] uses it only for a few seconds ([PIP_LEAVE_MEMORY_MS]).
     */
    private fun enterPipFromButton() {
        if (isDestroyed || isFinishing || !resumed || isInPictureInPictureMode || pipUiOn) return
        if (!pipSupported) {
            Snackbar.make(appWindow, R.string.playerPipUnavailable, Snackbar.LENGTH_LONG).show()
            return
        }
        if (!canEnterPip()) return // no video in the player (it was closed meanwhile), or the box is tucked away
        rememberStateAtLeave()
        if (!enterPip()) {
            forgetStateAtLeave()
            // The phone refused: most often picture in picture was switched off for this app in the phone's settings.
            Snackbar.make(appWindow, R.string.playerPipUnavailable, Snackbar.LENGTH_LONG).show()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pipAskedAt = 0L
        if (isInPictureInPictureMode) enterPipUi() else leavePipUi()
    }

    /** The window is now the small one: only the video is left in it, filling it. */
    private fun enterPipUi() {
        if (pipUiOn || !::playerHost.isInitialized) return
        registerPipReceiver()
        fullscreenGestures?.hideLockViews()
        // The upkeep (screen on, play/pause state of the window's button) goes on while the activity is paused.
        keepAwakeHandler.removeCallbacks(keepAwakePoll)
        keepAwakeHandler.post(keepAwakePoll)
        val fullscreen = isFullscreen
        // The player's video is in the system's full screen (landscape): it is taken out of it and the player fills the
        // window, the way it does from the normal watch page. Left in full screen, the window kept the landscape lock and
        // the old full-screen size: the picture came out wrong, and the page's own full-screen changes stopped the video.
        // The page may already have left full screen by itself while the window was coming (see
        // [playerFullscreenAtLeave]): what was true when the user left decides, not only what is true now.
        val leftRecently = SystemClock.uptimeMillis() - leftAppAt < PIP_LEAVE_MEMORY_MS
        val playerWasFullscreen = playerChrome?.isFullscreen == true || (leftRecently && playerFullscreenAtLeave)
        val playedAtLeave = leftRecently && playingAtLeave
        forgetStateAtLeave()
        // A Short of the browsing page (not in the system's full screen): the page itself shows only the video in the window.
        if (!fullscreen && PlayerController.onShort) {
            enterShortPipUi(wasPlaying = videoPlaying || playedAtLeave)
            return
        }
        val takeOver = playerWasFullscreen && playerHost.canPip
        // Nothing to show (no video, or a Short is on the page): the window is left as the app is.
        if (!fullscreen && !playerHost.canPip) return
        val wasPlaying = videoPlaying || playedAtLeave
        pipUiOn = true
        menuController.dismissSheet()
        errorSnackbar?.dismiss()
        errorSnackbar = null
        if (takeOver) {
            exitFullscreen() // also gives the screen's rotation back (see handleFullscreen)
            boxAspect = 0f // measured in full screen it is the screen's shape, not the player box's
        }
        showChrome(false)
        // A video of the browsing page in the system's full screen (a Short) already fills the window by itself;
        // otherwise the player takes it over.
        if (takeOver || !fullscreen) {
            val screen = pipLayoutSize()
            // The window's shape is what Android was last given (the window came out in it), not what the page says now:
            // after full screen the page is still leaving it, and what it says about its player's box depends on the
            // moment. The player pins its box to this shape and the page is made to fit it (see PlayerHost.enterPip).
            val ratio = pipRatioInEffect ?: pipRatio()
            pipWindowRatio = ratio
            playerHost.enterPip(screen.x, screen.y, ratio.toFloat())
        }
        // From the normal watch page too, not only after full screen: the page can pause the video when the window shrinks.
        if (wasPlaying) guardPipPlayback()
    }

    // ---- Shorts: the little window, and play in the background ----
    //
    // A Short plays in the browsing WebView (the player's own WebView is for long videos), so the machinery that makes the window and
    // the notification for the player has to be pointed at it:
    //  - [updateShortTarget] tells [PlayerController] when a Short is the thing on view (notification, window buttons, screen-on poll),
    //    keeps the browsing page "visible" to Chromium and starts the playback service: the Short plays in the background and has
    //    the same notification (cover, previous / next, seek bar) as a long video;
    //  - the window shows only the Short's video: the page hides the rest of itself ([enterShortPipUi], and "Picture in picture for
    //    a Short" in wardtube.js) and the app's own bars are hidden.

    /** The shape of the window while a Short is in it, 0 when none is. Asked by the browsing page (NativeBridge.pipAspect), hence @Volatile. */
    @Volatile
    private var shortPipAspect = 0f

    /** The window is up and a Short of the browsing page is what it shows. */
    private var shortPipUi = false

    /**
     * Decides what the app's play controls act on: a Short of the browsing page ([url] is its address) as long as the player's
     * video is not in front of it (full screen), else the player's video. Called whenever the page or the player's mode changes.
     */
    private fun updateShortTarget(url: String? = webView.url) {
        if (!::playerHost.isInitialized || !::webView.isInitialized) return
        val short = UrlUtils.isShortsPage(url) && playerHost.mode != PlayerHost.Mode.EXPANDED
        val was = PlayerController.onShort
        if (short) PlayerController.attachShort(webView) else PlayerController.detachShort()
        if (was != short) {
            // What was known about the other video (playing, its shape) is not about this one: the page's next report says.
            videoPlaying = false
            videoAspect = 0f
            boxAspect = 0f
            updateBackgroundPlayback() // (a start refused from the background is caught in PlaybackService.start)
            if (short && prefs.backgroundPlay) askForNotificationPermission()
        }
        updatePipParams()
    }

    /** The window came up with a Short in it: the app's bars go and the page shows only the video (wardtube.js: setShortPip). */
    private fun enterShortPipUi(wasPlaying: Boolean) {
        pipUiOn = true
        shortPipUi = true
        menuController.dismissSheet()
        errorSnackbar?.dismiss()
        errorSnackbar = null
        // The shape the window came out in is fixed while it is up, as for the player (see [pipWindowRatio]).
        val ratio = pipRatioInEffect ?: pipRatio()
        pipWindowRatio = ratio
        shortPipAspect = ratio.toFloat()
        showChrome(false)
        // The page asks (NativeBridge.pipAspect) on every tick; this is the same thing said at once.
        webView.evaluateJavascript("window.__wardtube&&window.__wardtube.setShortPip&&window.__wardtube.setShortPip($shortPipAspect)", null)
        if (wasPlaying) guardPipPlayback()
    }

    /** The window is the app again (or it was closed): the page shows itself in full again. */
    private fun leaveShortPipUi() {
        shortPipUi = false
        shortPipAspect = 0f
        if (::webView.isInitialized) {
            webView.evaluateJavascript("window.__wardtube&&window.__wardtube.setShortPip&&window.__wardtube.setShortPip(0)", null)
        }
    }

    /**
     * The page is laid out upright (the narrow side as the width) while it is in the little window, whatever way the
     * screen was turned when the window came: laid out sideways, YouTube's page treats it as landscape and goes full screen.
     */
    private fun pipLayoutSize(): Point {
        val screen = realDisplaySize()
        return Point(minOf(screen.x, screen.y), maxOf(screen.x, screen.y))
    }

    /**
     * Leaving full screen can stop the video (the page reacts to the change). The video was playing when the window
     * came, so for a few seconds it is started again if it reports paused, unless the person pressed the window's button.
     */
    private fun guardPipPlayback() {
        val enteredAt = SystemClock.uptimeMillis()
        for (delay in PIP_RESUME_CHECKS_MS) {
            keepAwakeHandler.postDelayed({
                if (isDestroyed || !isInPictureInPictureMode || pipToggledAt >= enteredAt) return@postDelayed
                PlayerController.queryState { state ->
                    if (isDestroyed || !isInPictureInPictureMode || pipToggledAt >= enteredAt) return@queryState
                    if (state != null && state.hasVideo && !state.playing) {
                        PlayerController.play()
                        videoPlaying = true
                        updatePipParams()
                    }
                }
            }, delay)
        }
    }

    /** The window is the app again (the person tapped it) or it was closed (the video stops). */
    private fun leavePipUi() {
        unregisterPipReceiver()
        pipWindowRatio = null // the shape is free to follow the page again (see [pipWindowRatio])
        if (!pipUiOn) return
        pipUiOn = false
        showChrome(true)
        if (shortPipUi) leaveShortPipUi()
        playerHost.exitPip()
        // Closed with its X: the activity is already stopped by now. The video stops too, but stays in the player.
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) pauseVideo()
        updatePipParams()
    }

    /** Hides ([show] = false) or brings back the status bar space, the bottom bar and the navigation space. */
    private fun showChrome(show: Boolean) {
        bottomBar.animate().cancel()
        resetTopBarSlide()
        if (show) {
            statusBarSpace.visibility = View.VISIBLE
            bottomBar.translationY = 0f
            bottomBar.visibility = if (barHidden || prefs.sideMenu) View.GONE else View.VISIBLE
            topBar.visibility = if (prefs.sideMenu && !barHidden) View.VISIBLE else View.GONE
            navBarSpace.visibility = View.VISIBLE
            updateNavBarSpace()
        } else {
            sideMenu.close(animate = false)
            statusBarSpace.visibility = View.GONE
            bottomBar.visibility = View.GONE
            topBar.visibility = View.GONE
            navBarSpace.visibility = View.GONE
        }
    }

    /** The screen's size in its current rotation, whatever size the window has (the little window is not the screen). */
    @Suppress("DEPRECATION")
    private fun realDisplaySize(): Point {
        val size = Point()
        windowManager.defaultDisplay.getRealSize(size)
        if (size.x <= 0 || size.y <= 0) size.set(webArea.width.coerceAtLeast(1), webArea.height.coerceAtLeast(1))
        return size
    }

    private fun registerPipReceiver() {
        if (pipReceiverOn) return
        val filter = IntentFilter().apply {
            addAction(ACTION_PIP_TOGGLE)
            addAction(ACTION_PIP_PREVIOUS)
            addAction(ACTION_PIP_NEXT)
        }
        ContextCompat.registerReceiver(this, pipReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        pipReceiverOn = true
    }

    private fun unregisterPipReceiver() {
        if (!pipReceiverOn) return
        pipReceiverOn = false
        try {
            unregisterReceiver(pipReceiver)
        } catch (e: IllegalArgumentException) {
            // Not registered after all.
        }
    }

    // ---- Keep screen on while a video plays ----

    private val keepAwakeHandler = Handler(Looper.getMainLooper())
    private val keepAwakePoll = object : Runnable {
        override fun run() {
            // The small picture-in-picture window is visible but paused (not resumed): it needs the same upkeep.
            if (!resumed && !isInPictureInPictureMode) return
            PlayerController.queryState { state ->
                // Awake only while the video really plays: a paused video (full screen or not) lets the screen time out.
                setKeepScreenOn(state?.playing == true)
                if (state != null && playerHost.mode == PlayerHost.Mode.MINI && !PlayerController.onShort) {
                    playerHost.onPlaybackState(state.playing)
                }
                onVideoState(state)
            }
            val fast = playerHost.mode == PlayerHost.Mode.MINI || isInPictureInPictureMode
            keepAwakeHandler.postDelayed(this, if (fast) 1000L else 3000L)
        }
    }

    /** Asks the player now (not at the next poll) and sets the screen flag from the answer. */
    private fun refreshKeepAwake() {
        if (!resumed && !isInPictureInPictureMode) return
        PlayerController.queryState { state ->
            // The answer may come after the activity left the screen: it must not set the flag again then.
            if (resumed || isInPictureInPictureMode) setKeepScreenOn(state?.playing == true)
        }
    }

    private fun setKeepScreenOn(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ---- Sleep timer: the button shows the remaining time ----

    private var lastSleepUpdate = 0L

    /**
     * Refreshes the timer entry in the three-dots menu. Every second while that menu is open; otherwise
     * only now and then, so the menu is not rebuilt for nothing. Also notices when the time is up.
     */
    private fun updateSleepButton(force: Boolean = false) {
        SleepTimer.checkExpired()
        if (!::menuController.isInitialized) return
        // The timer card on the side menu's first page counts every second (it only changes anything while a timer is set).
        if (::sideMenu.isInitialized) sideMenu.refreshSleep()
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && SleepTimer.isActive && !menuController.isOverflowShowing() && now - lastSleepUpdate < 10_000L) return
        lastSleepUpdate = now
        menuController.setSleepLabel(SleepTimer.remainingLabel, SleepTimer.isPaused)
    }

    // ---- Lifecycle ----

    override fun onResume() {
        super.onResume()
        resumed = true
        forgetStateAtLeave()
        com.mwmods.wardtube.util.CrashLog.showIfAny(this)
        // The system theme changed while the app was in the background (see onConfigurationChanged).
        if (isNight() != createdNight) {
            recreateOnce()
            return
        }
        // The playback service keeps running while a video page is open (it was started in the foreground,
        // which newer Android versions require); it is only stopped when the user leaves the video page.
        if (!playerHost.isActive && !PlayerController.onShort) PlaybackService.stop(this)
        // Automatic ad-filter update: every four days, checked each time the app comes to the foreground.
        adBlocker.refreshIfStale()
        sleepHandler.removeCallbacks(sleepTick)
        sleepHandler.post(sleepTick)
        // Not unregistered when the app went into the picture-in-picture window (see onPause): never registered twice.
        noisyReceiver.unregister(this)
        noisyReceiver.register(this)
        keepAwakeHandler.removeCallbacks(keepAwakePoll)
        keepAwakeHandler.post(keepAwakePoll)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // uiMode is listed in the manifest's configChanges, so the system does not rebuild the activity when
        // the theme flips. Do it here, but only while visible: rebuilding in the background would stop
        // background playback. onResume() picks the change up later.
        if (resumed && isNight() != createdNight) recreateOnce()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        sleepHandler.removeCallbacks(sleepTick)
        // Turning into the small picture-in-picture window (or about to): the video stays in view and goes on playing,
        // so nothing is paused and the screen, the poll and the headphone receiver keep going.
        val toPip = isPipActiveOrComing()
        if (!toPip) {
            keepAwakeHandler.removeCallbacks(keepAwakePoll)
            setKeepScreenOn(false)
            noisyReceiver.unregister(this)
        }
        if (recreating) return // being rebuilt for a theme change: no background service needed
        if (prefs.backgroundPlay) {
            // Normally already running (started while the page was visible); this is only a fallback.
            if (playerHost.isActive || PlayerController.onShort) PlaybackService.start(this)
        } else if (!toPip) {
            PlayerController.pause()
        }
    }

    override fun onStop() {
        super.onStop()
        // onPause left the video playing because the picture-in-picture window was expected; if the activity is really
        // out of sight now (the window did not come, was closed, or the screen went off) and background play is off,
        // nothing may go on playing.
        if (!recreating && !prefs.backgroundPlay && ::playerHost.isInitialized &&
            (playerHost.isActive || PlayerController.onShort)
        ) {
            PlayerController.pause()
        }
    }

    /**
     * Called when the user leaves the app (Home, Recents). Android 12+ enters picture in picture by itself when the
     * params say so ([updatePipParams]); before that this is where it is asked for.
     */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Before the early returns below: Android 12+ enters the window by itself and never reaches enterPip().
        if (pipSupported && !isInPictureInPictureMode && SystemClock.uptimeMillis() >= ownLaunchUntil) rememberStateAtLeave()
        if (!pipSupported || !prefs.pipAuto || isInPictureInPictureMode) return
        // Android also calls this when the app opens one of its own screens or a permission dialog: not leaving.
        if (SystemClock.uptimeMillis() < ownLaunchUntil) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && pipArmed) return
        if (videoPlaying) enterPip()
    }

    override fun startActivity(intent: Intent?, options: Bundle?) {
        markOwnLaunch()
        super.startActivity(intent, options)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.url?.let { outState.putString(STATE_URL, it) }
        if (playerHost.isActive) {
            playerHost.currentUrl?.let { outState.putString(STATE_PLAYER_URL, it) }
            outState.putBoolean(STATE_PLAYER_MINI, playerHost.mode == PlayerHost.Mode.MINI)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        loadUrlFromIntent(intent)
    }

    override fun onDestroy() {
        WebMedia.unregister(this)
        unregisterPipReceiver()
        // Leaving the app for real (not a rebuild for a theme change) cancels the timer, unless the Library's player
        // goes on in the background: the timer is still needed to stop it.
        if (isFinishing && !recreating) SleepTimer.cancelIfIdle()
        if (::adBlocker.isInitialized) adBlocker.removeOnFiltersChanged(filtersListener)
        if (::playerHost.isInitialized) playerHost.close()
        if (::subs.isInitialized) subs.release()
        PlaybackService.stop(this)
        PlayerController.detach(webView)
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }

    private fun loadUrlFromIntent(intent: Intent): Boolean {
        val uri = intent.data
        if (intent.action != Intent.ACTION_VIEW || uri == null) return false
        // Only web links: never let another app load file:, javascript: or similar into the WebView.
        if (uri.scheme != "http" && uri.scheme != "https") return false
        val url = uri.toString()
        if (UrlUtils.isVideoUrl(url) || url != webView.url) openUrl(url)
        return true
    }

    // ---- PageEvents ----

    override fun onPageStarted(url: String?) {
        errorSnackbar?.dismiss()
        errorSnackbar = null
        allowAutoplayFor(url) // a Short reached by a tap on a link of YouTube's page loads as a new page too
        updateShortTarget(url)
    }

    override fun onPageCommitVisible(url: String?) {
        if (::subs.isInitialized) subs.onPageShown(url)
    }

    override fun onPageFinished(url: String?) {
        endPullRefresh()
    }

    override fun onPageChanged(url: String?) {
        allowAutoplayFor(url ?: webView.url)
        if (::subs.isInitialized) subs.onPage(url ?: webView.url)
        if (::menuController.isInitialized) menuController.updateAdBlockTitle()
        updateDownloadButton(url ?: webView.url)
        val video = url?.takeIf { UrlUtils.isVideoUrl(it) }
        if (video != null) {
            // YouTube went to a video page without a load (a tap its page script could not catch). Videos play in
            // the player: stop this page's video, go back to the page that was being browsed and play it there.
            if (video != redirectedUrl) {
                redirectedUrl = video
                webView.evaluateJavascript("document.querySelectorAll('video').forEach(function(v){v.pause()})", null)
                if (webView.canGoBack()) webView.goBack() else loadBrowse(browseHomepage())
                openVideo(video)
            }
        } else {
            redirectedUrl = null
            if (url != null && ::playerHost.isInitialized) {
                // A Short plays by itself: do not let it talk over a video in the mini player, and keep the
                // (paused) mini player out of its way until the Short is left.
                val onShorts = UrlUtils.isShortsPage(url)
                if (onShorts && playerHost.isActive) pausePlayerVideo()
                playerHost.miniHidden = onShorts
                updateShortTarget(url)
                // A Short opened from the feed (YouTube changes the page without a load) arrives with the bar still
                // hidden by the scrolling that came before it. On Shorts the bar must always be there, not only
                // after the first swipe (onPageScrolled brings it back for that).
                if (onShorts) setBarHidden(false)
            }
        }
    }

    override fun onInternalNavigation(url: String): Boolean {
        if (!UrlUtils.isVideoUrl(url)) return false
        webArea.post { openVideo(url) }
        return true
    }

    /**
     * Background play needs a foreground service that is started while the app is still visible:
     * Android 12+ refuses to start one from the background, and Android 14+ is stricter still.
     * It runs while the player has a video, full screen or in the mini player.
     */
    fun updateBackgroundPlayback() {
        val short = PlayerController.onShort
        val active = (playerHost.isActive || short) && prefs.backgroundPlay
        playerHost.webView?.keepVisible = playerHost.isActive && prefs.backgroundPlay
        // The browsing page stays "visible" to Chromium only while a Short plays in it (the same way the player's page does).
        if (::webView.isInitialized) webView.keepVisible = short && prefs.backgroundPlay
        // The same for the system full-screen video: WebView draws it in a view of its own, which BackgroundWebView does not reach.
        findViewById<KeepVisibleFrameLayout>(R.id.customViewContainer)?.keepVisible = active
        if (active) PlaybackService.start(this) else PlaybackService.stop(this)
    }

    override fun onLoadError(kind: ErrorKind, description: String) {
        endPullRefresh()
        showLoadError(kind, description) { retry() }
    }

    private fun showLoadError(kind: ErrorKind, description: String, onRetry: () -> Unit) {
        val message = when (kind) {
            ErrorKind.NETWORK_CHANGED -> {
                onRetry()
                return
            }
            ErrorKind.OFFLINE -> getString(R.string.errorNoInternet)
            ErrorKind.OTHER -> getString(R.string.error) + " " + description
        }
        setBarHidden(false) // the notice is anchored to the bar
        // Sits above the bottom bar so Library/Downloads stay reachable. It stays (for every kind of failure,
        // offline included) until Refresh is tapped or another page starts loading, so the button never vanishes.
        errorSnackbar = Snackbar.make(appWindow, message, Snackbar.LENGTH_INDEFINITE)
            .setAnchorView(snackbarAnchorView())
            .setAction(R.string.refresh) { onRetry() }
            .also { it.show() }
    }

    override fun onRenderProcessGone() = handleRendererGone()

    /** Both WebViews share one renderer, so they die together; the saved URLs are restored by onCreate() after the rebuild. */
    private fun handleRendererGone() {
        if (rendererGone || isFinishing || isDestroyed) return
        rendererGone = true
        recreate()
    }

    private fun retry() {
        loadBrowse(webView.url ?: browseHomepage())
    }

    // ---- Fullscreen video ----

    /** Brightness / volume swipes and the middle double tap over the full-screen video (see FullscreenGestures). */
    private var fullscreenGestures: FullscreenGestures? = null

    private fun setUpFullscreenGestures(fullscreen: Boolean, target: WebView?) {
        val container = findViewById<KeepVisibleFrameLayout>(R.id.customViewContainer) ?: return
        fullscreenGestures?.stop()
        fullscreenGestures = null
        container.touchFilter = null
        if (!fullscreen) return
        val gestures = FullscreenGestures(
            container, window, { target }, container::passTouch, onExit = ::exitFullscreen,
            showGuide = !prefs.fullscreenGuideShown,
        ) { prefs.fullscreenGuideShown = true }
        fullscreenGestures = gestures
        container.touchFilter = gestures::onTouch
    }

    private fun handleFullscreen(fullscreen: Boolean, target: WebView?) {
        setUpFullscreenGestures(fullscreen, target)
        if (fullscreen && ::sideMenu.isInitialized) sideMenu.close(animate = false) // the drawer is not inside appWindow
        appWindow.visibility = if (fullscreen) View.GONE else View.VISIBLE
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        refreshKeepAwake() // full screen no longer keeps the screen on by itself: only a playing video does
        useRotateAnimation()
        if (fullscreen) {
            lockFullscreenOrientation(target)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            target?.evaluateJavascript("document.body.style.overflowX='hidden';window.scrollTo(0,0);", null)
            // The window's shape and arming were set for the page the video was on (the player box, its place on the
            // screen): from here on the picture's own shape counts and the old place is wrong. Until the next report of
            // the player (up to a few seconds) a Home press would have used the old ones.
            updatePipParams()
        } else {
            fullscreenOrientationToken++ // a wait for the picture's shape that is still open must not lock the phone after this
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            controller.show(WindowInsetsCompat.Type.systemBars())
            target?.evaluateJavascript("window.scrollTo(0,0);document.body.style.overflowX='';", null)
        }
    }

    /** Counts the waits for a picture's shape (see [lockFullscreenOrientation]): a newer one, or leaving full screen, cancels the older. */
    private var fullscreenOrientationToken = 0

    /**
     * From LiTube (PlayerWindowHost.applyImmersive): full screen turns the phone to the picture's own shape, sideways for
     * a normal video and upright for one that is taller than wide. It flips between the two sides of that shape with the
     * sensor (even when the system auto-rotate toggle is off), like the YouTube app, and holding the phone the other way
     * does not turn it back. The player's page is asked for the picture's size first so the phone turns once, to the right
     * way; a page that does not answer in time, or a page that is not the player (a Short), gets the sideways lock.
     */
    private fun lockFullscreenOrientation(target: WebView?) {
        val token = ++fullscreenOrientationToken
        fun lock(upright: Boolean) {
            if (token != fullscreenOrientationToken || isDestroyed || !isFullscreen) return
            fullscreenOrientationToken++ // locked once: the other of the two (answer or timeout) is out of date now
            requestedOrientation = if (upright) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        if (!::playerHost.isInitialized || target == null || target !== playerHost.webView) {
            lock(false)
            return
        }
        PlayerController.queryState { state ->
            lock(state != null && state.videoWidth > 0 && state.videoHeight > state.videoWidth)
        }
        webArea.postDelayed({ lock(false) }, FULLSCREEN_ORIENTATION_WAIT_MS)
    }

    /**
     * From LiTube: the system turns the screen with its own rotation animation instead of fading a picture of the old
     * orientation, which in full screen shows the app's bars for a moment.
     */
    private fun useRotateAnimation() {
        val attributes = window.attributes
        if (attributes.rotationAnimation == WindowManager.LayoutParams.ROTATION_ANIMATION_ROTATE) return
        attributes.rotationAnimation = WindowManager.LayoutParams.ROTATION_ANIMATION_ROTATE
        window.attributes = attributes
    }

    /**
     * From LiTube (PlayerWindowEffects): a dialog, the share sheet or the notification shade drawn over the full-screen video
     * can leave the system bars showing when the window gets its focus back. They are hidden again then.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::chromeClient.isInitialized && isFullscreen && !isInPictureInPictureMode) {
            WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    /**
     * May the sheet of a video open for a long press in [view]? Only in the page that can really be touched: the
     * browsing page lies under the full-screen player and under the Subscriptions screen, and the player's page is
     * only touched while it is full screen (the small box is dragged, not pressed).
     */
    private fun canOpenVideoSheet(view: WebView): Boolean {
        if (isDestroyed || isFullscreen || pipUiOn || isInPictureInPictureMode || !view.isShown) return false
        if (!::playerHost.isInitialized) return false
        val expanded = playerHost.mode == PlayerHost.Mode.EXPANDED
        return when {
            view === playerHost.webView -> expanded
            view === webView -> !expanded && !(::subs.isInitialized && subs.isCovering)
            else -> false
        }
    }

    // ---- Downloads ----

    private fun startDownloadFlow(url: String) {
        // A Short is never live (and the player may be holding a different video, even a live one). A playlist or
        // channel page is not a video at all: it is read as a list, whatever the player holds.
        if (UrlUtils.isShortsPage(url) || isListPage(url)) {
            beginDownload(url)
            return
        }
        // A live stream has no end to save: ask YouTube's player first and say so instead of starting a download
        // that cannot work. If the player cannot tell (no video on the page yet), the download goes on as usual.
        PlayerController.queryState { state ->
            if (isDestroyed) return@queryState
            if (state?.isLive == true) {
                Snackbar.make(appWindow, R.string.liveNotDownloadable, Snackbar.LENGTH_LONG).show()
            } else {
                withPlaylist(url) { beginDownload(it) }
            }
        }
    }

    /**
     * Adds the playlist of the player's video to [url], so the download window offers "this video or the whole
     * playlist". The address may not carry it (the in-page button sends the video id only), so the page is asked too.
     */
    private fun withPlaylist(url: String, done: (String) -> Unit) {
        val player = playerHost.webView
        val id = UrlUtils.videoId(url)
        if (player == null || id == null || id != UrlUtils.videoId(player.url)) {
            done(url)
            return
        }
        val fromAddress = VideoLinks.listId(url) ?: VideoLinks.listId(player.url)
        player.evaluateJavascript("(window.__wardtube&&window.__wardtube.listId&&window.__wardtube.listId())||''") { raw ->
            if (isDestroyed) return@evaluateJavascript
            val fromPage = raw?.trim('"')?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{2,}")) }
            done(VideoLinks.withList(url, fromAddress ?: fromPage))
        }
    }

    /** A YouTube playlist or channel page (a list of videos), as opposed to a video. */
    private fun isListPage(url: String): Boolean =
        UrlUtils.isYouTubeUrl(url) && PlaylistLinks.analyze(url).kind == PlaylistLinks.Kind.LIST

    /**
     * A video picked from a card (the sheet of a long press, or the Subscriptions screen's menu). It belongs to a card
     * of the browsing page (or of the list under the video in the player), so the player (which may hold another video,
     * even a live one) is not asked about it, and the page's own title is not its name: the card's title is used when
     * there is one.
     */
    private fun startMenuDownload(url: String, title: String?) {
        beginDownload(url, knownTitle = title, fromBrowse = true)
    }

    /** The phone's share sheet with a video's link (the "Share" row of the Subscriptions screen's menu). */
    private fun shareLink(link: String, title: String) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, title)
            .putExtra(Intent.EXTRA_TEXT, link)
        markOwnLaunch() // the share sheet is the app's own launch: it must not send the playing video to picture in picture
        startActivity(Intent.createChooser(send, getString(R.string.share_with)))
    }

    private fun beginDownload(url: String, knownTitle: String? = null, fromBrowse: Boolean = false) {
        // The page title names the download in the Library while it waits in the queue.
        // A Short and a list page are on the browsing page, whatever the player may be holding.
        val source = if (fromBrowse || UrlUtils.isShortsPage(url) || isListPage(url)) webView else playerHost.webView ?: webView
        val title = knownTitle?.trim()?.takeUnless { it.isEmpty() }
            ?: if (fromBrowse) null else source.title.orEmpty()
                .removeSuffix(" - YouTube")
                .replace(Regex("^\\(\\d+\\)\\s*"), "") // YouTube prefixes "(3) " when there are notifications
                .trim()
                .takeUnless { it.isEmpty() || it.equals("YouTube", ignoreCase = true) }
        if (Permissions.hasLegacyWrite(this)) {
            Downloader.chooseAndStart(this, url, appWindow, title)
        } else {
            pendingDownloadUrl = url
            pendingDownloadTitle = title
            markOwnLaunch()
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    // ---- Voice search ----

    override fun onMicrophoneRequested(request: PermissionRequest) {
        if (Permissions.hasMicrophone(this)) {
            request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            return
        }
        pendingMicRequest?.deny() // a newer request replaces an unanswered one
        pendingMicRequest = request
        markOwnLaunch()
        microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    override fun onMicrophoneRequestCanceled(request: PermissionRequest) {
        if (pendingMicRequest == request) pendingMicRequest = null
    }

    private fun startVoiceSearch() {
        if (Permissions.hasMicrophone(this)) {
            launchSpeechRecognizer()
        } else {
            voiceSearchPending = true
            markOwnLaunch()
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /** Android's speech recognizer; the spoken text is searched on YouTube. */
    private fun launchSpeechRecognizer() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.voiceSearchPrompt))
        try {
            markOwnLaunch()
            speechRecognizer.launch(intent)
        } catch (e: ActivityNotFoundException) {
            Snackbar.make(appWindow, R.string.voiceNotAvailable, Snackbar.LENGTH_LONG).show()
        }
    }

    /** After a permanent refusal the system dialog no longer appears, so offer the app settings. */
    private fun showMicDeniedMessage() {
        Snackbar.make(appWindow, R.string.micPermissionDenied, Snackbar.LENGTH_LONG)
            .setAction(R.string.openSettings) {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                )
            }
            .show()
    }

    // ---- Notification permission (Android 13+), asked once when background play is first useful ----

    private fun askForNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || prefs.notificationPermissionAsked) return
        prefs.notificationPermissionAsked = true
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            markOwnLaunch()
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private companion object {
        const val STATE_URL = "url"
        const val STATE_PLAYER_URL = "playerUrl"
        const val STATE_PLAYER_MINI = "playerMini"
        const val BRIDGE_NAME = "WardTubeNative"
        const val SEARCH_URL = "https://m.youtube.com/results?search_query="
        const val BAR_ANIMATION_MS = 150L
        const val BAR_SCROLL_THRESHOLD_DP = 24f

        /** The height of the page's progress line, on the bottom bar or (side menu mode) on the top bar. */
        const val PROGRESS_HEIGHT_DP = 3f

        // Pull down to refresh: the longest the spinner stays when the page never reports that it has loaded, and the
        // script that asks the page whether it (or the list under the finger) is scrolled away from its top. It is a
        // function; the finger's place is passed to it in CSS pixels. True: nothing is scrolled.
        const val PULL_REFRESH_MAX_MS = 12_000L
        const val PULL_PROBE_JS =
            "(function(x,y){try{" +
                "var s=document.scrollingElement||document.documentElement;" +
                "if((window.pageYOffset||0)>0||(s&&s.scrollTop>0))return false;" +
                "var e=document.elementFromPoint(x,y);" +
                "while(e&&e!==document.body&&e!==document.documentElement){" +
                "if(e.scrollTop>0){var o=getComputedStyle(e).overflowY;" +
                "if(o==='auto'||o==='scroll'||o==='overlay')return false;}" +
                "e=e.parentElement;}" +
                "return true;}catch(err){return true;}})"

        /**
         * Called with the place of the finger (x, y in the page's pixels): true when something under it scrolls sideways
         * (a row of chips, the Shorts shelf) or is a slider, which would take a sideways swipe for itself; false when
         * the swipe is free to open the side menu. An error answers true, so a page that fails never opens it by mistake.
         */
        const val SWIPE_PROBE_JS =
            "(function(x,y){try{" +
                "var e=document.elementFromPoint(x,y);" +
                "while(e&&e!==document.body&&e!==document.documentElement){" +
                "if(e.tagName==='INPUT'&&e.type==='range')return true;" +
                "if(e.scrollWidth>e.clientWidth+1){var o=getComputedStyle(e).overflowX;" +
                "if(o==='auto'||o==='scroll'||o==='overlay')return true;}" +
                "e=e.parentElement;}" +
                "return false;}catch(err){return true;}})"

        /**
         * Like [SWIPE_PROBE_JS], for the player's page: it takes the touch in the view's pixels and the view's width, and
         * also answers true for a touch on the video's box (plus a little below it, where the seek bar sits).
         */
        const val PLAYER_SWIPE_PROBE_JS =
            "(function(px,py,w){try{" +
                "var k=w>0?window.innerWidth/w:1;var x=px*k,y=py*k;" +
                "var v=document.querySelector('video');" +
                "if(v){var r=v.getBoundingClientRect();" +
                "if(x>=r.left&&x<=r.right&&y>=r.top&&y<=r.bottom+28)return true;}" +
                "var e=document.elementFromPoint(x,y);" +
                "while(e&&e!==document.body&&e!==document.documentElement){" +
                "if(e.tagName==='INPUT'&&e.type==='range')return true;" +
                "if(e.scrollWidth>e.clientWidth+1){var o=getComputedStyle(e).overflowX;" +
                "if(o==='auto'||o==='scroll'||o==='overlay')return true;}" +
                "e=e.parentElement;}" +
                "return false;}catch(err){return true;}})"

        /** A swipe that opens the side menu: at least this long (dp), no slower than this, and not more slanted than this (up/down per sideways). */
        const val SIDE_SWIPE_MIN_DP = 72f
        const val SIDE_SWIPE_MAX_MS = 700L
        const val SIDE_SWIPE_MAX_SLANT = 0.5f

        // Picture in picture. Android accepts window shapes between 1:2.39 and 2.39:1.
        const val ACTION_PIP_TOGGLE = "com.mwmods.wardtube.PIP_TOGGLE"
        const val ACTION_PIP_PREVIOUS = "com.mwmods.wardtube.PIP_PREVIOUS"
        const val ACTION_PIP_NEXT = "com.mwmods.wardtube.PIP_NEXT"
        const val PIP_REQUEST_PAUSE = 1
        const val PIP_REQUEST_PREVIOUS = 2
        const val PIP_REQUEST_NEXT = 3
        const val PIP_REQUEST_PLAY = 4
        const val PIP_TOGGLE_GRACE_MS = 1500L
        /** The window's shape for a Short whose picture size is not known yet: the usual vertical 9:16. */
        const val SHORT_DEFAULT_ASPECT = 9f / 16f
        const val PIP_MIN_ASPECT = 0.45f
        const val PIP_MAX_ASPECT = 2.35f
        const val PIP_ASK_WINDOW_MS = 1500L
        const val PIP_LEAVE_MEMORY_MS = 8000L

        /** How long full screen waits for the page to say the picture's shape before it locks sideways (see lockFullscreenOrientation). */
        const val FULLSCREEN_ORIENTATION_WAIT_MS = 350L
        val PIP_RESUME_CHECKS_MS = longArrayOf(600L, 1500L, 3000L, 5000L, 8000L)
        const val OWN_LAUNCH_MS = 1500L
    }
}
