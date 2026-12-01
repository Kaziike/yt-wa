package com.kaz.litetube

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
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
import org.json.JSONObject

class MainActivity : AppCompatActivity(), WebBridge.Listener {

    companion object {
        private const val HOME_URL = "https://m.youtube.com"
        private const val BRIDGE_NAME = "AndroidBridge"
        private const val REQ_POST_NOTIFICATIONS = 101
        private const val REQ_WRITE_EXTERNAL_STORAGE = 102
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var browseClient: AppWebViewClient
    private lateinit var playerClient: AppWebViewClient
    private lateinit var browseBridge: WebBridge
    private lateinit var playerBridge: WebBridge

    private lateinit var playerSheet: PlayerSheetController
    private lateinit var fullscreenController: FullscreenController
    private lateinit var playbackCoordinator: PlaybackCoordinator
    private lateinit var pipController: PipController

    private var browseHomeLoaded = false
    private var pendingDownload: Pair<String, DownloadOption>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        AdBlockEngine.isEnabled = AppSettings.isAdBlockEnabled(this)
        WebResourceCacheManager.isEnabled = AppSettings.isPreloadCacheEnabled(this)
        AdBlockEngine.init(applicationContext)
        WebAssetRepository.init(applicationContext)
        WebResourceCacheManager.init(applicationContext)

        requestNotificationPermission()
        setupControllers()
        setupSwipeRefresh()
        setupBrowseWebView()
        setupPlayerWebView()
        setupBackNavigation()

        handleIncomingIntent(intent, isInitialLaunch = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent, isInitialLaunch = false)
    }

    private fun setupControllers() {
        playerSheet = PlayerSheetController(
            binding = binding,
            resources = resources,
            onRequestTogglePlayPause = { playbackCoordinator.togglePlayPause() },
            onRequestResync = { playbackCoordinator.runPipCommand("resync()") },
            onPlayerClosed = {
                playbackCoordinator.resetOnPlayerClosed()
                pipController.updateParams()
            }
        )

        fullscreenController = FullscreenController(
            activity = this,
            binding = binding,
            isPlayerPanelVisible = { playerSheet.isVisible },
            isInPipMode = { pipController.isInPipMode() },
            onFullscreenChanged = { pipController.updateParams() }
        )

        playbackCoordinator = PlaybackCoordinator(
            context = this,
            browseWebView = binding.webView,
            playerWebView = binding.playerWebView,
            isPlayerLayerActive = { playerSheet.isVisible },
            isInPipMode = { pipController.isInPipMode() },
            onStateChanged = { state, shouldUpdatePip ->
                playerSheet.applyPlaybackState(state)
                if (shouldUpdatePip) {
                    pipController.updateParams()
                }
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
        binding.swipeRefreshLayout.setOnRefreshListener { binding.webView.reload() }
        binding.swipeRefreshLayout.setOnChildScrollUpCallback { _, _ -> binding.webView.scrollY > 0 }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebSettings(view: WebView) {
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = if (WebResourceCacheManager.isEnabled) WebSettings.LOAD_DEFAULT else WebSettings.LOAD_NO_CACHE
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

    private fun setupBrowseWebView() {
        configureWebSettings(binding.webView)
        browseBridge = WebBridge(fromPlayer = false, listener = this)
        binding.webView.addJavascriptInterface(browseBridge, BRIDGE_NAME)

        browseClient = AppWebViewClient(applicationContext, isBrowseMode = true).apply {
            onInterceptWatchUrl = { normalizedWatchUrl ->
                openWatchVideo(normalizedWatchUrl)
                true
            }
            onPageFinishedCallback = {
                runOnUiThread { binding.swipeRefreshLayout.isRefreshing = false }
            }
        }
        browseClient.installDocumentStartScripts(binding.webView)
        binding.webView.webViewClient = browseClient

        binding.webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress < 100 && !pipController.isInPipMode()) {
                    binding.progressBar.visibility = View.VISIBLE
                    binding.progressBar.progress = newProgress
                } else {
                    binding.progressBar.visibility = View.GONE
                    binding.swipeRefreshLayout.isRefreshing = false
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                fullscreenController.enter(view, callback)
            }

            override fun onHideCustomView() {
                fullscreenController.exit()
            }
        }
    }

    private fun setupPlayerWebView() {
        configureWebSettings(binding.playerWebView)
        playerBridge = WebBridge(fromPlayer = true, listener = this)
        binding.playerWebView.addJavascriptInterface(playerBridge, BRIDGE_NAME)

        playerClient = AppWebViewClient(applicationContext, isBrowseMode = false)
        playerClient.installDocumentStartScripts(binding.playerWebView)
        binding.playerWebView.webViewClient = playerClient

        binding.playerWebView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                fullscreenController.enter(view, callback)
            }

            override fun onHideCustomView() {
                fullscreenController.exit()
            }
        }
    }

    private fun handleIncomingIntent(incomingIntent: Intent?, isInitialLaunch: Boolean) {
        val rawUrl = incomingIntent?.dataString
        val watchUrl = UrlUtils.normalizeWatchUrl(rawUrl)

        if (watchUrl != null) {
            if (!browseHomeLoaded) {
                browseHomeLoaded = true
                binding.webView.loadUrl(HOME_URL)
            }
            openWatchVideo(watchUrl)
            return
        }

        val parsed = UrlUtils.parseHttpUrl(rawUrl)
        if (parsed != null && UrlUtils.isYouTubeHost(parsed.host)) {
            browseHomeLoaded = true
            if (playerSheet.state == PlayerSheetController.PanelState.EXPANDED) {
                playerSheet.collapse()
            }
            binding.webView.loadUrl(rawUrl!!)
        } else if (isInitialLaunch && !browseHomeLoaded) {
            browseHomeLoaded = true
            binding.webView.loadUrl(HOME_URL)
        }
    }

    private fun openWatchVideo(rawOrNormalizedUrl: String) {
        val safeWatchUrl = UrlUtils.normalizeWatchUrl(rawOrNormalizedUrl) ?: return
        runOnUiThread {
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
                    binding.webView.canGoBack() -> binding.webView.goBack()
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun syncAllSettingsToWeb() {
        val cacheMode = if (WebResourceCacheManager.isEnabled) WebSettings.LOAD_DEFAULT else WebSettings.LOAD_NO_CACHE
        binding.webView.settings.cacheMode = cacheMode
        binding.playerWebView.settings.cacheMode = cacheMode
        browseClient.updateSettingsBootstrap(binding.webView)
        playerClient.updateSettingsBootstrap(binding.playerWebView)
        browseClient.syncRuntimeSettingsAndStyles(binding.webView, force = true)
        playerClient.syncRuntimeSettingsAndStyles(binding.playerWebView, force = true)
        playbackCoordinator.syncWebViewKeepAlive()
        pipController.updateParams()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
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
        runOnUiThread { playerSheet.collapse() }
    }

    override fun onOpenSettings() {
        runOnUiThread {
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
                    binding.webView.clearCache(true)
                    binding.playerWebView.clearCache(true)
                    SponsorBlockClient.clearCache()
                    ReturnDislikeClient.clearCache()
                },
                onReloadActiveWebView = {
                    if (playerSheet.isVisible) binding.playerWebView.reload() else binding.webView.reload()
                },
                onDownloadCurrentVideo = downloadCallback
            )
        }
    }

    override fun onFetchSponsorSegments(fromPlayer: Boolean, videoId: String) {
        if (!AppSettings.isSponsorBlockEnabled(applicationContext)) return
        val cleanId = videoId.trim()
        if (!SponsorBlockClient.isValidVideoId(cleanId)) return

        SponsorBlockClient.fetchSegmentsAsync(cleanId) { segments ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val targetWebView = if (fromPlayer) binding.playerWebView else binding.webView
                val quotedId = JSONObject.quote(cleanId)
                val payloadJson = SponsorBlockClient.toJsonString(segments)
                targetWebView.evaluateJavascript(
                    "if(window.__liteTubeSponsor)window.__liteTubeSponsor.onSegments($quotedId,$payloadJson);",
                    null
                )
            }
        }
    }

    override fun onFetchDislikeCount(fromPlayer: Boolean, videoId: String) {
        if (!AppSettings.isReturnDislikeEnabled(applicationContext)) return
        val cleanId = videoId.trim()
        if (!ReturnDislikeClient.isValidVideoId(cleanId)) return

        ReturnDislikeClient.fetchVotesAsync(cleanId) { stats ->
            if (stats == null) return@fetchVotesAsync
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val targetWebView = if (fromPlayer) binding.playerWebView else binding.webView
                val quotedId = JSONObject.quote(cleanId)
                val payloadJson = ReturnDislikeClient.toJsonString(stats)
                targetWebView.evaluateJavascript(
                    "if(window.__liteTubeRyd)window.__liteTubeRyd.onVotes($quotedId,$payloadJson);",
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
                    val activeUrl = if (playerSheet.isVisible) binding.playerWebView.url else binding.webView.url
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
        if (pipController.isInPipMode()) {
            pipController.onPipConfigurationChanged()
        } else {
            playerSheet.onConfigurationChanged()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        pipController.onUserLeaveHint()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pipController.onPictureInPictureModeChanged(isInPictureInPictureMode)
    }

    override fun onStart() {
        super.onStart()
        if (!pipController.isInPipMode() && !pipController.isSwitchingToAudioOnly) {
            playbackCoordinator.onForegroundEntered()
        }
    }

    override fun onResume() {
        super.onResume()
        pipController.onActivityResumed()
    }

    override fun onStop() {
        super.onStop()
        try { CookieManager.getInstance().flush() } catch (_: Exception) {}
        pipController.onActivityStopped()
    }

    override fun onDestroy() {
        pipController.unregister()
        playerSheet.release()
        playbackCoordinator.release()
        browseBridge.detach()
        playerBridge.detach()
        browseClient.release()
        playerClient.release()
        binding.webView.safeDestroy(BRIDGE_NAME)
        binding.playerWebView.safeDestroy(BRIDGE_NAME)
        super.onDestroy()
    }
}
