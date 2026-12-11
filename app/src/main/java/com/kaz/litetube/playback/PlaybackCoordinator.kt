package com.kaz.litetube.playback

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import com.kaz.litetube.network.UrlUtils
import com.kaz.litetube.network.WebAssetRepository
import com.kaz.litetube.service.MediaService
import com.kaz.litetube.settings.AppSettings
import com.kaz.litetube.view.KeepAliveWebView
import kotlin.math.abs

class PlaybackCoordinator(
    context: Context,
    private val browseWebViewProvider: () -> KeepAliveWebView?,
    private val playerWebViewProvider: () -> KeepAliveWebView?,
    private val isPlayerLayerActive: () -> Boolean,
    private val isInPipMode: () -> Boolean,
    private val onStateChanged: (PlaybackState, Boolean) -> Unit
) : MediaService.CommandListener {

    companion object {
        private const val TAG = "PlaybackCoordinator"
        private const val COMMAND_LOCK_MS = 1400L
        private const val VIDEO_FENCE_MS = 2500L
        private const val SERVICE_POS_DRIFT_MS = 3500L
        private const val SERVICE_HEARTBEAT_MS = 15_000L
    }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    var state: PlaybackState = PlaybackState()
        private set

    private var isMediaServiceActive = false
    private var isAppInBackground = false
    private var lastBrowseAutoplayBlocked: Boolean? = null
    private var commandLockUntilMs = 0L
    private var commandTargetPlaying = false

    private var previousFencedVideoId = ""
    private var fencingTargetVideoId = ""
    private var fenceUntilMs = 0L

    private var lastServicePushElapsedMs = 0L
    private var lastServicePlaying: Boolean? = null
    private var lastServiceVideoId: String? = null
    private var lastServiceTitle: String? = null
    private var lastServiceChannel: String? = null
    private var lastServiceDurationMs: Long = Long.MIN_VALUE
    private var lastServicePositionMs: Long = 0L

    init {
        MediaService.commandListener = this
    }

    private fun activeWebView(): KeepAliveWebView? =
        if (isPlayerLayerActive()) playerWebViewProvider() else browseWebViewProvider()

    fun resetForNewVideo(watchUrl: String) {
        silenceBrowseWebView()
        val vid = UrlUtils.extractVideoId(watchUrl)
        if (vid.isNotEmpty() && vid == state.videoId && isPlayerLayerActive()) {
            return
        }
        val oldVid = state.videoId
        if (oldVid.isNotEmpty() && oldVid != vid) {
            previousFencedVideoId = oldVid
            fencingTargetVideoId = vid
            fenceUntilMs = SystemClock.elapsedRealtime() + VIDEO_FENCE_MS
        } else {
            clearVideoFence()
        }

        commandLockUntilMs = 0L
        val prevRatio = state.aspectRatio
        state = PlaybackState(
            isPlaying = false,
            videoId = vid,
            title = "LiteTube",
            channel = "",
            positionMs = 0L,
            durationMs = -1L,
            aspectRatio = prevRatio
        )
        syncWebViewKeepAlive()
        onStateChanged(state, true)
        if (isMediaServiceActive) {
            updateMediaService(force = true)
        }
    }

    fun onPlayerNavigated(url: String?) {
        val navVid = UrlUtils.extractVideoId(url)
        if (navVid.isEmpty()) return

        if (fencingTargetVideoId.isNotEmpty() && navVid == fencingTargetVideoId) {
            clearVideoFence()
            return
        }

        if (navVid != state.videoId) {
            if (state.videoId.isNotEmpty()) {
                previousFencedVideoId = state.videoId
                fencingTargetVideoId = navVid
                fenceUntilMs = SystemClock.elapsedRealtime() + VIDEO_FENCE_MS
            }
            commandLockUntilMs = 0L
            state = state.copy(
                videoId = navVid,
                title = "LiteTube",
                channel = "",
                positionMs = 0L,
                durationMs = -1L
            )
            onStateChanged(state, false)
            if (isMediaServiceActive) {
                updateMediaService(force = true)
            }
        }
    }

    fun resetOnPlayerClosed() {
        val wasPlaying = state.isPlaying
        clearVideoFence()
        commandLockUntilMs = 0L
        state = PlaybackState()
        stopMediaService()
        syncWebViewKeepAlive()
        onStateChanged(state, wasPlaying)
    }

    fun silenceBrowseWebView() {
        val browse = browseWebViewProvider() ?: return
        if (!UrlUtils.isYouTubeUrl(browse.url)) return
        browse.evaluateJavascript(
            "(function(){try{if(window.__bravePip)window.__bravePip.pause();" +
                "else document.querySelectorAll('video').forEach(function(v){v.pause();});}catch(e){}})();",
            null
        )
    }

    fun runPipCommand(callExpr: String, onResult: ((String?) -> Unit)? = null) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { runPipCommand(callExpr, onResult) }
            return
        }
        val target = activeWebView()
        if (target == null) {
            onResult?.invoke("pip:no-view")
            return
        }
        if (!UrlUtils.isYouTubeUrl(target.url)) {
            onResult?.invoke("pip:non-youtube")
            return
        }

        val fastScript = "(function(){try{return window.__bravePip?String(window.__bravePip.$callExpr):'pip:missing';}catch(e){return 'pip:error:'+e;}})();"
        target.evaluateJavascript(fastScript) { result ->
            val unquoted = result?.trim()?.trim('"') ?: ""
            if (unquoted == "pip:missing") {
                if (!UrlUtils.isYouTubeUrl(target.url)) {
                    onResult?.invoke("pip:non-youtube")
                    return@evaluateJavascript
                }
                val recoveryScript = buildString {
                    append(WebAssetRepository.coreBridgeJs)
                    append('\n')
                    append(WebAssetRepository.pipControllerJs)
                    append("\n;(function(){try{return window.__bravePip?String(window.__bravePip.")
                    append(callExpr)
                    append("):'pip:missing';}catch(e){return 'pip:error:'+e;}})();")
                }
                target.evaluateJavascript(recoveryScript) { retryRes ->
                    onResult?.invoke(retryRes)
                }
            } else {
                onResult?.invoke(result)
            }
        }
    }

    fun handleMediaStateFromWeb(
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
        val accept = if (isPlayerLayerActive()) fromPlayer else !fromPlayer
        if (!accept) return

        val now = SystemClock.elapsedRealtime()
        val trimmedVid = videoId.trim()
        val validatedIncomingVid = if (UrlUtils.isValidVideoId(trimmedVid)) trimmedVid else ""
        val cleanVid = validatedIncomingVid.ifEmpty {
            if (fromPlayer) UrlUtils.extractVideoId(playerWebViewProvider()?.url) else state.videoId
        }

        // Fence out stale onMediaState events still arriving from the previous video during transitions
        if (now < fenceUntilMs &&
            previousFencedVideoId.isNotEmpty() &&
            cleanVid == previousFencedVideoId &&
            cleanVid != fencingTargetVideoId
        ) {
            return
        }
        if (fencingTargetVideoId.isNotEmpty() && cleanVid == fencingTargetVideoId) {
            clearVideoFence()
        }

        val locked = now < commandLockUntilMs
        val effectivePlaying = if (locked && playing != commandTargetPlaying) {
            commandTargetPlaying
        } else {
            if (locked && playing == commandTargetPlaying) {
                commandLockUntilMs = 0L
            }
            playing
        }

        val prev = state
        val videoChanged = cleanVid.isNotEmpty() && cleanVid != prev.videoId
        val playingChanged = effectivePlaying != prev.isPlaying

        val cleanTitle = title.trim().let {
            if (it.isNotEmpty() && it != "LiteTube" && it != "YouTube") {
                it
            } else if (videoChanged) {
                "LiteTube"
            } else {
                prev.title
            }
        }
        val cleanChannel = channel.trim().ifEmpty { if (videoChanged) "" else prev.channel }
        val newPos = if (posMs >= 0L) posMs else if (videoChanged) 0L else prev.positionMs
        val newDur = if (durMs > 0L) durMs else if (videoChanged) -1L else prev.durationMs
        val newRatio = if (videoWidth > 0 && videoHeight > 0) {
            Rational(videoWidth, videoHeight)
        } else {
            prev.aspectRatio
        }
        val ratioChanged = newRatio != prev.aspectRatio

        state = PlaybackState(
            isPlaying = effectivePlaying,
            videoId = cleanVid,
            title = cleanTitle,
            channel = cleanChannel,
            positionMs = newPos,
            durationMs = newDur,
            aspectRatio = newRatio
        )

        if (playingChanged) {
            syncWebViewKeepAlive()
        }
        onStateChanged(state, playingChanged || ratioChanged)

        if (!isMediaServiceActive && isInPipMode() && (effectivePlaying || isPlayerLayerActive())) {
            startMediaService()
        } else if (isMediaServiceActive) {
            updateMediaService(force = playingChanged || videoChanged)
        }
    }

    fun onActivityPaused() {
        // Pre-start MediaService while Activity is still foreground-eligible on Android 12-15 / MagicOS
        if (isInPipMode()) return
        val bgEnabled = AppSettings.isBackgroundPlayEnabled(appContext)
        if (bgEnabled && state.isPlaying && !isMediaServiceActive) {
            startMediaService()
            syncWebViewKeepAlive()
        }
    }

    fun onForegroundEntered() {
        if (!isAppInBackground && !isMediaServiceActive) return
        isAppInBackground = false
        runPipCommand("setBackground(false)")
        if (!isInPipMode()) {
            stopMediaService()
        }
        syncWebViewKeepAlive()
    }

    fun onBackgroundEntered(keepAudioAlive: Boolean) {
        isAppInBackground = true
        runPipCommand("setBackground(true)")
        if (keepAudioAlive && state.isPlaying) {
            if (!isMediaServiceActive) {
                startMediaService()
            } else {
                updateMediaService(force = true)
            }
        } else if (!keepAudioAlive) {
            stopMediaService()
        }
        syncWebViewKeepAlive()
    }

    fun onPipEntered() {
        runPipCommand("enter()")
        if (!isMediaServiceActive && (state.isPlaying || isPlayerLayerActive())) {
            startMediaService()
        } else if (isMediaServiceActive) {
            updateMediaService(force = true)
        }
        syncWebViewKeepAlive()
    }

    fun onPipExitedToApp() {
        runPipCommand("exit()")
        syncWebViewKeepAlive()
    }

    fun onPipSwitchedToAudioOnly() {
        isAppInBackground = true
        commandTargetPlaying = true
        commandLockUntilMs = SystemClock.elapsedRealtime() + COMMAND_LOCK_MS
        runPipCommand("enterAudioOnlyFromPip()")
        state = state.copy(isPlaying = true)
        startMediaService()
        syncWebViewKeepAlive()
        onStateChanged(state, true)
    }

    fun onPipDismissedAndStop() {
        commandTargetPlaying = false
        commandLockUntilMs = SystemClock.elapsedRealtime() + COMMAND_LOCK_MS
        runPipCommand("dismissAndStop()")
        val changed = state.isPlaying
        state = state.copy(isPlaying = false)
        stopMediaService()
        syncWebViewKeepAlive()
        onStateChanged(state, changed)
    }

    fun play() {
        commandTargetPlaying = true
        commandLockUntilMs = SystemClock.elapsedRealtime() + COMMAND_LOCK_MS
        val changed = !state.isPlaying
        state = state.copy(isPlaying = true)
        runPipCommand("play()")
        syncWebViewKeepAlive()
        onStateChanged(state, changed)
        updateMediaService(force = true)
    }

    fun pause() {
        commandTargetPlaying = false
        commandLockUntilMs = SystemClock.elapsedRealtime() + COMMAND_LOCK_MS
        val changed = state.isPlaying
        state = state.copy(isPlaying = false)
        runPipCommand("pause()")
        syncWebViewKeepAlive()
        onStateChanged(state, changed)
        updateMediaService(force = true)
    }

    fun togglePlayPause() {
        if (state.isPlaying) pause() else play()
    }

    fun syncWebViewKeepAlive() {
        val bgEnabled = AppSettings.isBackgroundPlayEnabled(appContext)
        val pip = isInPipMode()
        val playerActive = isPlayerLayerActive()

        val keepPlayerAlive = playerActive && (pip || (bgEnabled && state.isPlaying))
        val keepBrowseAlive = !playerActive && (pip || (bgEnabled && state.isPlaying))

        playerWebViewProvider()?.updateKeepAlive(keepPlayerAlive)
        browseWebViewProvider()?.updateKeepAlive(keepBrowseAlive)
        syncBrowseAutoplayBlock()
    }

    fun syncBrowseAutoplayBlock(force: Boolean = false) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { syncBrowseAutoplayBlock(force) }
            return
        }
        val shouldBlock = isPlayerLayerActive() && state.isPlaying
        if (!force && lastBrowseAutoplayBlocked == shouldBlock) return
        val browse = browseWebViewProvider() ?: return
        if (!UrlUtils.isYouTubeUrl(browse.url)) return
        lastBrowseAutoplayBlocked = shouldBlock
        browse.evaluateJavascript(
            "if(window.__liteTube&&window.__liteTube.setBrowseAutoplayBlocked)window.__liteTube.setBrowseAutoplayBlocked($shouldBlock);",
            null
        )
    }

    fun startMediaService() {
        try {
            val vid = state.videoId.ifEmpty { UrlUtils.extractVideoId(playerWebViewProvider()?.url) }
            if (vid.isNotEmpty() && vid != state.videoId) {
                state = state.copy(videoId = vid)
            }
            val intent = Intent(appContext, MediaService::class.java).apply {
                action = MediaService.ACTION_START
                putExtra(MediaService.EXTRA_TITLE, state.title)
                putExtra(MediaService.EXTRA_CHANNEL, state.channel)
                putExtra(MediaService.EXTRA_IS_PLAYING, state.isPlaying)
                putExtra(MediaService.EXTRA_POSITION_MS, state.positionMs)
                putExtra(MediaService.EXTRA_DURATION_MS, state.durationMs)
                putExtra(MediaService.EXTRA_VIDEO_ID, state.videoId)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(intent)
            } else {
                appContext.startService(intent)
            }
            isMediaServiceActive = true
            recordLastServicePush(SystemClock.elapsedRealtime())
        } catch (e: Exception) {
            isMediaServiceActive = false
            Log.w(TAG, "Failed to start MediaService: ${e.message}")
        }
    }

    fun updateMediaService(force: Boolean = false) {
        if (!isMediaServiceActive) return
        val now = SystemClock.elapsedRealtime()
        if (!force && !shouldPushMediaServiceUpdate(now)) return
        try {
            val intent = Intent(appContext, MediaService::class.java).apply {
                action = MediaService.ACTION_UPDATE
                putExtra(MediaService.EXTRA_TITLE, state.title)
                putExtra(MediaService.EXTRA_CHANNEL, state.channel)
                putExtra(MediaService.EXTRA_IS_PLAYING, state.isPlaying)
                putExtra(MediaService.EXTRA_POSITION_MS, state.positionMs)
                putExtra(MediaService.EXTRA_DURATION_MS, state.durationMs)
                putExtra(MediaService.EXTRA_VIDEO_ID, state.videoId)
            }
            appContext.startService(intent)
            recordLastServicePush(now)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update MediaService: ${e.message}")
        }
    }

    fun stopMediaService() {
        if (!isMediaServiceActive) return
        try {
            // stopService() is always permitted from background on Android 8-15 (unlike startService)
            appContext.stopService(Intent(appContext, MediaService::class.java))
        } catch (_: Exception) {}
        isMediaServiceActive = false
        resetLastServicePush()
    }

    private fun shouldPushMediaServiceUpdate(nowElapsedMs: Long): Boolean {
        if (state.isPlaying != lastServicePlaying ||
            state.videoId != lastServiceVideoId ||
            state.title != lastServiceTitle ||
            state.channel != lastServiceChannel ||
            state.durationMs != lastServiceDurationMs
        ) {
            return true
        }
        if (!state.isPlaying) return false
        val elapsed = (nowElapsedMs - lastServicePushElapsedMs).coerceAtLeast(0L)
        if (elapsed >= SERVICE_HEARTBEAT_MS) return true
        val expectedPos = lastServicePositionMs + elapsed
        return abs(state.positionMs - expectedPos) >= SERVICE_POS_DRIFT_MS
    }

    private fun recordLastServicePush(nowElapsedMs: Long) {
        lastServicePushElapsedMs = nowElapsedMs
        lastServicePlaying = state.isPlaying
        lastServiceVideoId = state.videoId
        lastServiceTitle = state.title
        lastServiceChannel = state.channel
        lastServiceDurationMs = state.durationMs
        lastServicePositionMs = state.positionMs
    }

    private fun resetLastServicePush() {
        lastServicePushElapsedMs = 0L
        lastServicePlaying = null
        lastServiceVideoId = null
        lastServiceTitle = null
        lastServiceChannel = null
        lastServiceDurationMs = Long.MIN_VALUE
        lastServicePositionMs = 0L
    }

    private fun clearVideoFence() {
        previousFencedVideoId = ""
        fencingTargetVideoId = ""
        fenceUntilMs = 0L
    }

    override fun onMediaPlay() {
        mainHandler.post { play() }
    }

    override fun onMediaPause() {
        mainHandler.post { pause() }
    }

    override fun onMediaNext() {
        mainHandler.post { runPipCommand("next()") }
    }

    override fun onMediaPrevious() {
        mainHandler.post { runPipCommand("previous()") }
    }

    override fun onMediaSeekTo(positionMs: Long) {
        mainHandler.post {
            val safePos = positionMs.coerceAtLeast(0L).let { pos ->
                if (state.durationMs > 0L) pos.coerceAtMost(state.durationMs) else pos
            }
            state = state.copy(positionMs = safePos)
            runPipCommand("seekTo($safePos)")
            updateMediaService(force = true)
        }
    }

    fun release() {
        if (MediaService.commandListener === this) {
            MediaService.commandListener = null
        }
        mainHandler.removeCallbacksAndMessages(null)
        stopMediaService()
    }
}
