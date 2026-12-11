package com.kaz.litetube

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.kaz.litetube.databinding.ActivityMainBinding
import com.kaz.litetube.download.DownloadOption
import com.kaz.litetube.download.VideoDownloadService
import com.kaz.litetube.network.AdBlockEngine
import com.kaz.litetube.network.AppWebViewClient
import com.kaz.litetube.network.ReturnDislikeClient
import com.kaz.litetube.network.SponsorBlockClient
import com.kaz.litetube.network.UrlUtils
import com.kaz.litetube.network.WebAssetRepository
import com.kaz.litetube.network.WebResourceCacheManager
import com.kaz.litetube.playback.PlaybackCoordinator
import com.kaz.litetube.playback.WebBridge
import com.kaz.litetube.settings.AppSettings
import com.kaz.litetube.ui.DownloadBottomSheet
import com.kaz.litetube.ui.FullscreenController
import com.kaz.litetube.ui.PipController
import com.kaz.litetube.ui.PlayerSheetController
import com.kaz.litetube.ui.SettingsBottomSheet
import com.kaz.litetube.view.KeepAliveWebView
import org.json.JSONObject
import java.lang.ref.WeakReference

class MainActivity : AppCompatActivity(), WebBridge.Listener {

    companion object {
        private const val TAG = "MainActivity"
        private const val HOME_URL = "https://m.youtube.com"
        private const val REQ_POST_NOTIFICATIONS = 101
        private const val REQ_WRITE_EXTERNAL_STORAGE = 102
        private const val CRASH_WINDOW_MS = 30_000L
        private const val MAX_CRASH_RECOVERIES_PER_WINDOW = 2
        private const val DEFERRED_NOTIF_PROMPT_DELAY_MS = 2500L
    }

    private lateinit var binding: ActivityMainBinding
    private var browseWebView: KeepAliveWebView? = null
    private var playerWebView: KeepAliveWebView? = null
    private var browseClient: AppWebViewClient? = null
    private var playerClient: AppWebViewClient? = null
    private var browseBridge: WebBridge? = null
    private var playerBridge: WebBridge? = null

    private lateinit var playerSheet: PlayerSheetController
    private lateinit var fullscreenController: FullscreenController
    private lateinit var playbackCoordinator: PlaybackCoordinator
    private lateinit var pipController: PipController

    private var webViewUnavailable = false
    private var browseHomeLoaded = false
    private var deferredBrowseLoad = false
    private var notificationPermissionRequested = false
    private var pendingDownload: Pair<String, DownloadOption>? = null

    private val browseCrashTimestamps = ArrayDeque<Long>()
    private val playerCrashTimestamps = ArrayDeque<Long>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        try {
            binding = ActivityMainBinding.inflate(layoutInflater)
            setContentView(binding.root)
        } catch (e: Throwable) {
            webViewUnavailable = true
            Log.e(TAG, "Failed to initialize WebView layout: ${e.message}")
            Toast.makeText(
                this,
                "Android System WebView is unavailable or updating. Please retry.",
                Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }

        AdBlockEngine.isEnabled = AppSettings.isAdBlockEnabled(this)
        WebResourceCacheManager.isEnabled = AppSettings.isPreloadCacheEnabled(this)
        AdBlockEngine.init(applicationContext)
        WebAssetRepository.init(applicationContext)

        browseWebView = binding.webView
        setupControllers()
        setupSwipeRefresh()
        setupBrowseWebView(binding.webView)
        setupBackNavigation()

        handleIncomingIntent(intent, isInitialLaunch = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!webViewUnavailable) {
            handleIncomingIntent(intent, isInitialLaunch = false)
        }
    }

    private fun setupControllers() {
        playerSheet = PlayerSheetController(
            binding = binding,
            resources = resources,
            browseWebViewProvider = { browseWebView },
            playerWebViewProvider = { playerWebView },
            ensurePlayerWebView = { ensurePlayerWebView() },
            isLowMemoryDevice = { AppSettings.isLowMemoryDevice(applicationContext) },
            onBrowseLayerRevealed = { ensureBrowseHomeLoadedIfDeferred() },
            onPlayerStateVisibilityChanged = { panelState ->
                playbackCoordinator.syncWebViewKeepAlive()
                if (panelState == PlayerSheetController.PanelState.COLLAPSED) {
                    playbackCoordinator.syncBrowseAutoplayBlock(force = true)
                }
                updateRendererPriorities()
            },
            onRequestTogglePlayPause = { playbackCoordinator.togglePlayPause() },
            onRequestResync = { playbackCoordinator.runPipCommand("resync()") },
            onPlayerClosed = {
                playbackCoordinator.resetOnPlayerClosed()
                pipController.updateParams()
                updateRendererPriorities()
            }
        )

        fullscreenController = FullscreenController(
            activity = this,
            binding = binding,
            browseWebViewProvider = { browseWebView },
            isPlayerPanelVisible = { playerSheet.isVisible },
            isInPipMode = { pipController.isInPipMode() },
            onFullscreenChanged = { pipController.updateParams() }
        )

        playbackCoordinator = PlaybackCoordinator(
            context = this,
            browseWebViewProvider = { browseWebView },
            playerWebViewProvider = { playerWebView },
            isPlayerLayerActive = { playerSheet.isVisible },
            isInPipMode = { pipController.isInPipMode() },
            onStateChanged = { state, shouldUpdatePip ->
                playerSheet.applyPlaybackState(state)
                if (shouldUpdatePip) {
                    pipController.updateParams()
                }
                updateRendererPriorities()
            }
        )

        pipController = PipController(
            activity = this,
            playerSheet = playerSheet,
            fullscreenController = fullscreenController,
            playback = playbackCoordinator
        )
        pipController.register()
    }

    private fun setupSwipeRefresh() {
        binding.swipeRefreshLayout.setProgressBackgroundColorSchemeColor(Color.parseColor("#212121"))
        binding.swipeRefreshLayout.setColorSchemeColors(
            Color.parseColor("#FF0000"),
            Color.parseColor("#FF5722")
        )
        binding.swipeRefreshLayout.setOnRefreshListener { browseWebView?.reload() }
        binding.swipeRefreshLayout.setOnChildScrollUpCallback { _, _ -> (browseWebView?.scrollY ?: 0) > 0 }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebSettings(view: WebView) {
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
            cacheMode = if (AppSettings.isPreloadCacheEnabled(this@MainActivity)) {
                WebSettings.LOAD_DEFAULT
            } else {
                WebSettings.LOAD_NO_CACHE
            }
            mediaPlaybackRequiresUserGesture = false
            offscreenPreRaster = false
            userAgentString = userAgentString.replace("; wv", "")
        }
        try {
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(view, true)
        } catch (_: Exception) {}

        view.setBackgroundColor(Color.BLACK)
        view.setLayerType(View.LAYER_TYPE_NONE, null)
        view.isFocusable = true
        view.isFocusableInTouchMode = true
    }

    private fun attachBridge(webView: WebView, bridge: WebBridge) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(
                webView,
                WebBridge.WEB_MESSAGE_OBJECT_NAME,
                AppWebViewClient.YOUTUBE_SCRIPT_ORIGINS,
                bridge.createWebMessageListener()
            )
        } else {
            webView.addJavascriptInterface(bridge, WebBridge.LEGACY_BRIDGE_NAME)
        }
    }

    private fun setupBrowseWebView(webView: KeepAliveWebView) {
        configureWebSettings(webView)
        val client = AppWebViewClient(applicationContext, isBrowseMode = true).apply {
            onInterceptWatchUrl = { normalizedWatchUrl ->
                openWatchVideo(normalizedWatchUrl)
                true
            }
            onUrlNavigatedCallback = {
                runOnUiThread {
                    if (isFinishing || isDestroyed || webViewUnavailable) return@runOnUiThread
                    playbackCoordinator.syncBrowseAutoplayBlock(force = true)
                }
            }
            onPageFinishedCallback = {
                runOnUiThread {
                    binding.swipeRefreshLayout.isRefreshing = false
                    scheduleDeferredNotificationPermission()
                }
            }
            onRenderProcessGoneCallback = { deadView, didCrash ->
                handleRenderProcessGone(isBrowse = true, deadView = deadView, didCrash = didCrash)
            }
        }
        browseClient = client

        val bridge = WebBridge(fromPlayer = false, listener = this) { client.currentPageUrl }
        browseBridge = bridge
        attachBridge(webView, bridge)

        client.installDocumentStartScripts(webView)
        webView.webViewClient = client

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress < 100 && !pipController.isInPipMode()) {
                    binding.progressBar.visibility = View.VISIBLE
                    binding.progressBar.progress = newProgress
                } else {
                    binding.progressBar.visibility = View.GONE
                    binding.swipeRefreshLayout.isRefreshing = false
                }
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                try { request?.deny() } catch (_: Exception) {}
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                fullscreenController.enter(view, callback)
            }

            override fun onHideCustomView() {
                fullscreenController.exit()
            }
        }
        updateRendererPriorities()
    }

    private fun ensurePlayerWebView(): KeepAliveWebView? {
        playerWebView?.let { return it }
        if (isFinishing || isDestroyed || webViewUnavailable) return null
        return try {
            val wv = KeepAliveWebView(this)
            // Insert at index 0 so miniPlayerBar and playerProgressBar remain above the video surface
            binding.playerPanel.addView(
                wv,
                0,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            playerWebView = wv
            setupPlayerWebView(wv)
            wv
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to lazily create playerWebView: ${e.message}")
            null
        }
    }

    private fun setupPlayerWebView(webView: KeepAliveWebView) {
        configureWebSettings(webView)
        val client = AppWebViewClient(applicationContext, isBrowseMode = false).apply {
            onUrlNavigatedCallback = { url ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    playerSheet.onPlayerUrlNavigated(url)
                    playbackCoordinator.onPlayerNavigated(url)
                }
            }
            onRenderProcessGoneCallback = { deadView, didCrash ->
                handleRenderProcessGone(isBrowse = false, deadView = deadView, didCrash = didCrash)
            }
        }
        playerClient = client

        val bridge = WebBridge(fromPlayer = true, listener = this) { client.currentPageUrl }
        playerBridge = bridge
        attachBridge(webView, bridge)

        client.installDocumentStartScripts(webView)
        webView.webViewClient = client

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress < 100 &&
                    playerSheet.state == PlayerSheetController.PanelState.EXPANDED &&
                    !pipController.isInPipMode()
                ) {
                    binding.playerProgressBar.visibility = View.VISIBLE
                    binding.playerProgressBar.progress = newProgress
                } else {
                    binding.playerProgressBar.visibility = View.GONE
                }
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                try { request?.deny() } catch (_: Exception) {}
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                fullscreenController.enter(view, callback)
            }

            override fun onHideCustomView() {
                fullscreenController.exit()
            }
        }
        updateRendererPriorities()
    }

    private fun handleRenderProcessGone(isBrowse: Boolean, deadView: WebView, didCrash: Boolean) {
        runOnUiThread {
            if (isFinishing || isDestroyed || webViewUnavailable) return@runOnUiThread
            val expectedView = if (isBrowse) browseWebView else playerWebView
            if (expectedView !== deadView) return@runOnUiThread

            Log.w(TAG, "Recovering WebView renderer (isBrowse=$isBrowse, didCrash=$didCrash)")

            val lastUrl = if (isBrowse) browseClient?.currentPageUrl else playerClient?.currentPageUrl
            if (isBrowse) {
                browseBridge?.detach()
                browseBridge = null
                browseClient?.release()
                browseClient = null
                browseWebView = null
            } else {
                playerBridge?.detach()
                playerBridge = null
                playerClient?.release()
                playerClient = null
                playerWebView = null
            }

            (deadView as? KeepAliveWebView)?.safeDestroy(
                WebBridge.LEGACY_BRIDGE_NAME,
                WebBridge.WEB_MESSAGE_OBJECT_NAME
            ) ?: run {
                try {
                    (deadView.parent as? ViewGroup)?.removeView(deadView)
                    deadView.destroy()
                } catch (_: Exception) {}
            }

            val history = if (isBrowse) browseCrashTimestamps else playerCrashTimestamps
            if (!allowRendererRecovery(history)) {
                Log.e(TAG, "WebView renderer crash-loop detected (isBrowse=$isBrowse); aborting auto-reload")
                if (!isBrowse && playerSheet.isVisible) {
                    playerSheet.close()
                }
                return@runOnUiThread
            }

            if (isBrowse) {
                try {
                    val fresh = KeepAliveWebView(this)
                    binding.swipeRefreshLayout.addView(
                        fresh,
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                    browseWebView = fresh
                    setupBrowseWebView(fresh)
                    if (playerSheet.state == PlayerSheetController.PanelState.EXPANDED) {
                        browseHomeLoaded = false
                        deferredBrowseLoad = true
                        fresh.pauseRendering()
                    } else if (browseHomeLoaded) {
                        val reloadUrl = UrlUtils.normalizeInAppUrl(lastUrl) ?: HOME_URL
                        fresh.loadUrl(reloadUrl)
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, "Failed to recreate browseWebView: ${e.message}")
                }
            } else if (playerSheet.isVisible) {
                val fresh = ensurePlayerWebView()
                val reloadUrl = UrlUtils.normalizeWatchUrl(lastUrl)
                    ?: playbackCoordinator.state.videoId
                        .takeIf { UrlUtils.isValidVideoId(it) }
                        ?.let { "https://m.youtube.com/watch?v=$it" }
                if (reloadUrl != null) {
                    fresh?.loadUrl(reloadUrl)
                }
            }

            playbackCoordinator.syncWebViewKeepAlive()
            if (isBrowse) {
                playbackCoordinator.syncBrowseAutoplayBlock(force = true)
            }
            updateRendererPriorities()
        }
    }

    private fun allowRendererRecovery(history: ArrayDeque<Long>): Boolean {
        val now = SystemClock.elapsedRealtime()
        while (history.isNotEmpty() && now - history.first() > CRASH_WINDOW_MS) {
            history.removeFirst()
        }
        if (history.size >= MAX_CRASH_RECOVERIES_PER_WINDOW) {
            return false
        }
        history.addLast(now)
        return true
    }

    private fun updateRendererPriorities() {
        if (webViewUnavailable) return
        val playerVisible = playerSheet.isVisible
        val keepBgAlive = AppSettings.isBackgroundPlayEnabled(applicationContext) && playbackCoordinator.state.isPlaying
        val inPip = pipController.isInPipMode()

        try {
            playerWebView?.let { pwv ->
                if (playerVisible) {
                    pwv.setRendererPriorityPolicy(
                        WebView.RENDERER_PRIORITY_IMPORTANT,
                        !(keepBgAlive || inPip)
                    )
                } else {
                    pwv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
                }
            }
        } catch (_: Exception) {}

        try {
            browseWebView?.let { bwv ->
                val browseActive = !playerVisible || playerSheet.state == PlayerSheetController.PanelState.COLLAPSED
                if (browseActive) {
                    bwv.setRendererPriorityPolicy(
                        WebView.RENDERER_PRIORITY_IMPORTANT,
                        !(keepBgAlive && !playerVisible)
                    )
                } else {
                    bwv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
                }
            }
        } catch (_: Exception) {}
    }

    private fun ensureBrowseHomeLoadedIfDeferred() {
        if (deferredBrowseLoad && !browseHomeLoaded) {
            deferredBrowseLoad = false
            browseHomeLoaded = true
            browseWebView?.loadUrl(HOME_URL)
        }
    }

    private fun handleIncomingIntent(incomingIntent: Intent?, isInitialLaunch: Boolean) {
        val rawUrl = incomingIntent?.dataString
        val watchUrl = UrlUtils.normalizeWatchUrl(rawUrl)

        if (watchUrl != null) {
            // Prioritize the deep-linked video first; defer loading Browse home until revealed
            if (!browseHomeLoaded) {
                deferredBrowseLoad = true
            }
            openWatchVideo(watchUrl)
            return
        }

        val safeInAppUrl = UrlUtils.normalizeInAppUrl(rawUrl)
        val parsed = UrlUtils.parseHttpUrl(safeInAppUrl)
        if (safeInAppUrl != null && parsed != null && UrlUtils.isYouTubeHost(parsed.host)) {
            browseHomeLoaded = true
            deferredBrowseLoad = false
            if (playerSheet.state == PlayerSheetController.PanelState.EXPANDED) {
                playerSheet.collapse()
            }
            browseWebView?.loadUrl(safeInAppUrl)
        } else if (isInitialLaunch && !browseHomeLoaded) {
            browseHomeLoaded = true
            deferredBrowseLoad = false
            browseWebView?.loadUrl(HOME_URL)
        }
    }

    private fun openWatchVideo(rawOrNormalizedUrl: String) {
        val safeWatchUrl = UrlUtils.normalizeWatchUrl(rawOrNormalizedUrl) ?: return
        runOnUiThread {
            if (isFinishing || isDestroyed || webViewUnavailable) return@runOnUiThread
            if (fullscreenController.isFullscreen) {
                fullscreenController.exit()
            }
            playbackCoordinator.resetForNewVideo(safeWatchUrl)
            playerSheet.open(safeWatchUrl)
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    fullscreenController.isFullscreen -> fullscreenController.exit()
                    playerSheet.state == PlayerSheetController.PanelState.EXPANDED -> playerSheet.collapse()
                    playerSheet.state == PlayerSheetController.PanelState.COLLAPSED -> playerSheet.close()
                    browseWebView?.canGoBack() == true -> browseWebView?.goBack()
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun syncAllSettingsToWeb() {
        val cacheMode = if (AppSettings.isPreloadCacheEnabled(this)) {
            WebSettings.LOAD_DEFAULT
        } else {
            WebSettings.LOAD_NO_CACHE
        }
        browseWebView?.let { bwv ->
            bwv.settings.cacheMode = cacheMode
            browseClient?.updateSettingsBootstrap(bwv)
            browseClient?.syncRuntimeSettingsAndStyles(bwv, force = true)
        }
        playerWebView?.let { pwv ->
            pwv.settings.cacheMode = cacheMode
            playerClient?.updateSettingsBootstrap(pwv)
            playerClient?.syncRuntimeSettingsAndStyles(pwv, force = true)
        }
        playbackCoordinator.syncWebViewKeepAlive()
        pipController.updateParams()
        updateRendererPriorities()
    }

    private fun scheduleDeferredNotificationPermission() {
        if (notificationPermissionRequested || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            == PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionRequested = true
            return
        }
        notificationPermissionRequested = true
        binding.mainContainer.postDelayed({
            if (!isFinishing && !isDestroyed && !pipController.isInPipMode()) {
                requestNotificationPermissionNow()
            }
        }, DEFERRED_NOTIF_PROMPT_DELAY_MS)
    }

    private fun requestNotificationPermissionNow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionRequested = true
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQ_POST_NOTIFICATIONS
                )
            }
        }
    }

    override fun onOpenWatchLayer(rawUrl: String) {
        openWatchVideo(rawUrl)
    }

    override fun onMinimizePlayer() {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) playerSheet.collapse()
        }
    }

    override fun onOpenSettings() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val activeState = playbackCoordinator.state
            val downloadCallback: (() -> Unit)? = if (activeState.videoId.isNotBlank()) {
                {
                    onRequestDownload(
                        videoId = activeState.videoId,
                        title = activeState.title,
                        channel = activeState.channel
                    )
                }
            } else {
                null
            }

            SettingsBottomSheet.show(
                activity = this,
                onSettingsChanged = { syncAllSettingsToWeb() },
                onClearWebViewsCache = {
                    // Chromium shares one HTTP disk cache across WebViews; invoke once
                    (browseWebView ?: playerWebView)?.clearCache(true)
                    SponsorBlockClient.clearCache()
                    ReturnDislikeClient.clearCache()
                },
                onReloadActiveWebView = {
                    if (playerSheet.isVisible) playerWebView?.reload() else browseWebView?.reload()
                },
                onDownloadCurrentVideo = downloadCallback
            )
        }
    }

    override fun onFetchSponsorSegments(fromPlayer: Boolean, videoId: String) {
        if (!AppSettings.isSponsorBlockEnabled(applicationContext)) return
        val cleanId = videoId.trim()
        if (!SponsorBlockClient.isValidVideoId(cleanId)) return

        val activityRef = WeakReference(this)
        SponsorBlockClient.fetchSegmentsAsync(cleanId) { segments ->
            val act = activityRef.get() ?: return@fetchSegmentsAsync
            act.runOnUiThread {
                if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                val targetWebView = (if (fromPlayer) act.playerWebView else act.browseWebView) ?: return@runOnUiThread
                if (!UrlUtils.isYouTubeUrl(targetWebView.url)) return@runOnUiThread
                val quotedId = JSONObject.quote(cleanId)
                val quotedPayload = JSONObject.quote(SponsorBlockClient.toJsonString(segments))
                targetWebView.evaluateJavascript(
                    "if(window.__liteTubeSponsor)window.__liteTubeSponsor.onSegments($quotedId,JSON.parse($quotedPayload));",
                    null
                )
            }
        }
    }

    override fun onFetchDislikeCount(fromPlayer: Boolean, videoId: String) {
        if (!AppSettings.isReturnDislikeEnabled(applicationContext)) return
        val cleanId = videoId.trim()
        if (!ReturnDislikeClient.isValidVideoId(cleanId)) return

        val activityRef = WeakReference(this)
        ReturnDislikeClient.fetchVotesAsync(cleanId) { stats ->
            val act = activityRef.get() ?: return@fetchVotesAsync
            act.runOnUiThread {
                if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                val targetWebView = (if (fromPlayer) act.playerWebView else act.browseWebView) ?: return@runOnUiThread
                if (!UrlUtils.isYouTubeUrl(targetWebView.url)) return@runOnUiThread
                val quotedId = JSONObject.quote(cleanId)
                val jsPayload = if (stats != null) {
                    "JSON.parse(${JSONObject.quote(ReturnDislikeClient.toJsonString(stats))})"
                } else {
                    "null"
                }
                targetWebView.evaluateJavascript(
                    "if(window.__liteTubeRyd)window.__liteTubeRyd.onVotes($quotedId,$jsPayload);",
                    null
                )
            }
        }
    }

    override fun onRequestDownload(videoId: String, title: String, channel: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val activeState = playbackCoordinator.state
            val resolvedId = videoId.trim().ifBlank {
                activeState.videoId.ifBlank {
                    val activeUrl = if (playerSheet.isVisible) playerWebView?.url else browseWebView?.url
                    UrlUtils.extractVideoId(activeUrl)
                }
            }
            if (resolvedId.isBlank()) return@runOnUiThread

            val resolvedTitle = title.trim().ifBlank { activeState.title }
            val resolvedChannel = channel.trim().ifBlank { activeState.channel }

            DownloadBottomSheet.show(
                activity = this,
                videoId = resolvedId,
                initialTitle = resolvedTitle,
                initialChannel = resolvedChannel,
                onSelectDownload = { selectedTitle, option ->
                    startVideoDownload(selectedTitle, option)
                }
            )
        }
    }

    private fun startVideoDownload(title: String, option: DownloadOption) {
        requestNotificationPermissionNow()

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownload = title to option
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                REQ_WRITE_EXTERNAL_STORAGE
            )
            return
        }

        VideoDownloadService.enqueue(this, title, option)
        DownloadBottomSheet.showStartedToast(this, title, option)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_WRITE_EXTERNAL_STORAGE) {
            val pending = pendingDownload
            pendingDownload = null
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (pending != null) {
                    VideoDownloadService.enqueue(this, pending.first, pending.second)
                    DownloadBottomSheet.showStartedToast(this, pending.first, pending.second)
                }
            } else {
                Toast.makeText(
                    this,
                    getString(R.string.download_storage_permission_required),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onMediaStateReceived(
        fromPlayer: Boolean,
        playing: Boolean,
        videoId: String,
        title: String,
        channel: String,
        posMs: Long,
        durMs: Long,
        videoWidth: Int,
        videoHeight: Int
    ) {
        runOnUiThread {
            if (isFinishing || isDestroyed || webViewUnavailable) return@runOnUiThread
            playbackCoordinator.handleMediaStateFromWeb(
                fromPlayer = fromPlayer,
                playing = playing,
                videoId = videoId,
                title = title,
                channel = channel,
                posMs = posMs,
                durMs = durMs,
                videoWidth = videoWidth,
                videoHeight = videoHeight
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (webViewUnavailable) return
        if (pipController.isInPipMode()) {
            pipController.onPipConfigurationChanged()
        } else {
            playerSheet.onConfigurationChanged()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!webViewUnavailable) {
            pipController.onUserLeaveHint()
        }
    }

    override fun onPictureInPictureRequested(): Boolean {
        if (!webViewUnavailable && pipController.onPictureInPictureRequested()) {
            return true
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            super.onPictureInPictureRequested()
        } else {
            false
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (!webViewUnavailable) {
            pipController.onPictureInPictureModeChanged(isInPictureInPictureMode)
            updateRendererPriorities()
        }
    }

    override fun onStart() {
        super.onStart()
        if (webViewUnavailable) return
        if (!pipController.isInPipMode() && !pipController.isSwitchingToAudioOnly) {
            playbackCoordinator.onForegroundEntered()
        }
    }

    override fun onResume() {
        super.onResume()
        if (webViewUnavailable) return
        pipController.onActivityResumed()
        if (!pipController.isInPipMode() &&
            playerSheet.state != PlayerSheetController.PanelState.EXPANDED
        ) {
            browseWebView?.resumeRendering()
        }
        if (playerSheet.isVisible) {
            playerWebView?.resumeRendering()
        }
        updateRendererPriorities()
    }

    override fun onPause() {
        super.onPause()
        if (!webViewUnavailable && !pipController.isInPipMode()) {
            playbackCoordinator.onActivityPaused()
        }
    }

    override fun onStop() {
        super.onStop()
        if (webViewUnavailable) return
        try { CookieManager.getInstance().flush() } catch (_: Exception) {}
        pipController.onActivityStopped()

        val inPip = pipController.isInPipMode()
        if (!inPip && browseWebView?.keepAliveInBackground != true) {
            browseWebView?.pauseRendering()
        }
        if (!inPip && playerWebView?.keepAliveInBackground != true) {
            playerWebView?.pauseRendering()
        }
        updateRendererPriorities()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (webViewUnavailable) return
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            SponsorBlockClient.clearCache()
            ReturnDislikeClient.clearCache()
            if (playerSheet.state == PlayerSheetController.PanelState.HIDDEN) {
                playerSheet.unloadIdlePlayerNow(clearRamCache = true)
            }
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            if (playerSheet.state == PlayerSheetController.PanelState.EXPANDED) {
                try { browseWebView?.clearCache(false) } catch (_: Exception) {}
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
    }

    override fun onDestroy() {
        if (webViewUnavailable) {
            super.onDestroy()
            return
        }
        fullscreenController.release()
        pipController.unregister()
        playerSheet.release()
        playbackCoordinator.release()
        browseBridge?.detach()
        browseBridge = null
        playerBridge?.detach()
        playerBridge = null
        browseClient?.release()
        browseClient = null
        playerClient?.release()
        playerClient = null
        browseWebView?.safeDestroy(
            WebBridge.LEGACY_BRIDGE_NAME,
            WebBridge.WEB_MESSAGE_OBJECT_NAME
        )
        playerWebView?.safeDestroy(
            WebBridge.LEGACY_BRIDGE_NAME,
            WebBridge.WEB_MESSAGE_OBJECT_NAME
        )
        browseWebView = null
        playerWebView = null
        super.onDestroy()
    }
}
