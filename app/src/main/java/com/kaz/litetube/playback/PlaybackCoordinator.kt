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

class PlaybackCoordinator(
    context: Context,
    private val browseWebView: KeepAliveWebView,
    private val playerWebView: KeepAliveWebView,
    private val isPlayerLayerActive: () -> Boolean,
    private val isInPipMode: () -> Boolean,
    private val onStateChanged: (PlaybackState, Boolean) -> Unit
) : MediaService.CommandListener {

    companion object {
        private const val TAG = "PlaybackCoordinator"
        private const val COMMAND_LOCK_MS = 1400L
    }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    var state: PlaybackState = PlaybackState()
        private set

    private var isMediaServiceActive = false
    private var isAppInBackground = false
    private var commandLockUntilMs = 0L
    private var commandTargetPlaying = false

    init {
        MediaService.commandListener = this
    }

    private fun activeWebView(): KeepAliveWebView =
        if (isPlayerLayerActive()) playerWebView else browseWebView

    fun resetForNewVideo(watchUrl: String) {
        silenceBrowseWebView()
        val vid = UrlUtils.extractVideoId(watchUrl)
        if (vid.isNotEmpty() && vid == state.videoId && isPlayerLayerActive()) {
            return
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
    }

    fun resetOnPlayerClosed() {
        val wasPlaying = state.isPlaying
        commandLockUntilMs = 0L
        state = PlaybackState()
        stopMediaService()
        syncWebViewKeepAlive()
        onStateChanged(state, wasPlaying)
    }

    fun silenceBrowseWebView() {
        browseWebView.evaluateJavascript(
            "(function(){try{if(window.__bravePip)window.__bravePip.pause();" +
                "else document.querySelectorAll('video').forEach(function(v){v.pause();});}catch(e){}})();",
            null
        )
    }

    fun runPipCommand(callExpr: String, onResult: ((String?) -> Unit)? = null) {
        val target = activeWebView()
        val fastScript = "(function(){try{return window.__bravePip?String(window.__bravePip.$callExpr):'pip:missing';}catch(e){return 'pip:error:'+e;}})();"
        target.evaluateJavascript(fastScript) { result ->
            val unquoted = result?.trim()?.trim('"') ?: ""
            if (unquoted == "pip:missing") {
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
        val playingChanged = effectivePlaying != prev.isPlaying

        val cleanVid = videoId.trim().ifEmpty {
            if (fromPlayer) UrlUtils.extractVideoId(playerWebView.url) else prev.videoId
        }
        val cleanTitle = title.trim().let {
            if (it.isNotEmpty() && it != "LiteTube" && it != "YouTube") it else prev.title
        }
        val cleanChannel = channel.trim().ifEmpty { prev.channel }
        val newPos = if (posMs >= 0L) posMs else prev.positionMs
        val newDur = if (durMs > 0L) durMs else prev.durationMs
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
            updateMediaService()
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
            startMediaService()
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
            updateMediaService()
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
        runPipCommand("pause()")
        runPipCommand("exit()")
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
        updateMediaService()
    }

    fun pause() {
        commandTargetPlaying = false
        commandLockUntilMs = SystemClock.elapsedRealtime() + COMMAND_LOCK_MS
        val changed = state.isPlaying
        state = state.copy(isPlaying = false)
        runPipCommand("pause()")
        syncWebViewKeepAlive()
        onStateChanged(state, changed)
        updateMediaService()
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

        playerWebView.updateKeepAlive(keepPlayerAlive)
        browseWebView.updateKeepAlive(keepBrowseAlive)
    }

    fun startMediaService() {
        try {
            val vid = state.videoId.ifEmpty { UrlUtils.extractVideoId(playerWebView.url) }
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
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start MediaService: ${e.message}")
        }
    }

    fun updateMediaService() {
        if (!isMediaServiceActive) return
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
        } catch (_: Exception) {}
    }

    fun stopMediaService() {
        if (!isMediaServiceActive) return
        try {
            val intent = Intent(appContext, MediaService::class.java).apply {
                action = MediaService.ACTION_STOP
            }
            appContext.startService(intent)
        } catch (_: Exception) {}
        isMediaServiceActive = false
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
            state = state.copy(positionMs = positionMs)
            runPipCommand("seekTo($positionMs)")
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
