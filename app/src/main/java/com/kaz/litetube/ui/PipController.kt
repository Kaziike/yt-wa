package com.kaz.litetube.ui

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import com.kaz.litetube.R
import com.kaz.litetube.playback.PlaybackCoordinator
import com.kaz.litetube.settings.AppSettings
import java.util.UUID

class PipController(
    private val activity: AppCompatActivity,
    private val playerSheet: PlayerSheetController,
    private val fullscreenController: FullscreenController,
    private val playback: PlaybackCoordinator
) {

    companion object {
        private const val TAG = "PipController"
        private const val ACTION_PIP_HEADPHONES = "com.kaz.litetube.PIP_HEADPHONES"
        private const val ACTION_PIP_PLAY = "com.kaz.litetube.PIP_PLAY"
        private const val ACTION_PIP_PAUSE = "com.kaz.litetube.PIP_PAUSE"
        private const val ACTION_PIP_NEXT = "com.kaz.litetube.PIP_NEXT"
        private const val EXTRA_PIP_TOKEN = "EXTRA_PIP_TOKEN"

        private const val REQ_PLAY = 1001
        private const val REQ_PAUSE = 1002
        private const val REQ_HEADPHONES = 1003
        private const val REQ_NEXT = 1004
    }

    private data class PipParamsSnapshot(
        val aspectRatio: Rational,
        val isPlaying: Boolean,
        val autoEnterEnabled: Boolean
    )

    private val pipAuthToken: String = UUID.randomUUID().toString()
    private var receiverRegistered = false
    private var wasInPipMode = false
    private var isInPipLayout = false
    private var hidingPipToAudioAtMs = 0L
    private var lastAppliedParamsSnapshot: PipParamsSnapshot? = null

    private val maxPipActions: Int by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            activity.maxNumPictureInPictureActions
        } else {
            0
        }
    }

    private val headphonesAction: RemoteAction by lazy {
        buildProtectedAction(
            actionName = ACTION_PIP_HEADPHONES,
            requestCode = REQ_HEADPHONES,
            iconRes = R.drawable.ic_pip_headphones,
            title = "Nghe nền",
            description = "Ẩn cửa sổ nổi, giữ âm thanh nền"
        )
    }

    private val playAction: RemoteAction by lazy {
        buildProtectedAction(
            actionName = ACTION_PIP_PLAY,
            requestCode = REQ_PLAY,
            iconRes = android.R.drawable.ic_media_play,
            title = "Phát",
            description = "Phát"
        )
    }

    private val pauseAction: RemoteAction by lazy {
        buildProtectedAction(
            actionName = ACTION_PIP_PAUSE,
            requestCode = REQ_PAUSE,
            iconRes = android.R.drawable.ic_media_pause,
            title = "Tạm dừng",
            description = "Tạm dừng"
        )
    }

    private val nextAction: RemoteAction by lazy {
        buildProtectedAction(
            actionName = ACTION_PIP_NEXT,
            requestCode = REQ_NEXT,
            iconRes = android.R.drawable.ic_media_next,
            title = "Tiếp theo",
            description = "Phát video tiếp theo"
        )
    }

    val isSwitchingToAudioOnly: Boolean
        get() = hidingPipToAudioAtMs > 0L && (SystemClock.elapsedRealtime() - hidingPipToAudioAtMs) < 6000L

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = try {
                if (intent == null) return
                intent.setExtrasClassLoader(activity.classLoader)
                if (intent.getStringExtra(EXTRA_PIP_TOKEN) != pipAuthToken) return
                intent.action
            } catch (e: Exception) {
                Log.w(TAG, "Ignored malformed PiP broadcast: ${e.message}")
                return
            }

            when (action) {
                ACTION_PIP_HEADPHONES -> handleHeadphonesAction()
                ACTION_PIP_PLAY -> {
                    playback.play()
                    updateParams()
                }
                ACTION_PIP_PAUSE -> {
                    playback.pause()
                    updateParams()
                }
                ACTION_PIP_NEXT -> playback.runPipCommand("next()")
            }
        }
    }

    fun register() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_PIP_HEADPHONES)
            addAction(ACTION_PIP_PLAY)
            addAction(ACTION_PIP_PAUSE)
            addAction(ACTION_PIP_NEXT)
        }
        ContextCompat.registerReceiver(
            activity,
            pipActionReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
        receiverRegistered = true
    }

    fun unregister() {
        if (!receiverRegistered) return
        try {
            activity.unregisterReceiver(pipActionReceiver)
        } catch (_: Exception) {}
        receiverRegistered = false
    }

    fun isInPipMode(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && activity.isInPictureInPictureMode

    private fun clampedAspectRatio(): Rational {
        val aspect = playback.state.aspectRatio
        val ratio = aspect.toFloat()
        if (ratio.isNaN() || ratio <= 0f) return Rational(16, 9)
        val maxRatio = 2.39f
        val minRatio = 1f / 2.39f
        return when {
            ratio > maxRatio -> Rational(239, 100)
            ratio < minRatio -> Rational(100, 239)
            else -> aspect
        }
    }

    private fun buildProtectedAction(
        actionName: String,
        requestCode: Int,
        iconRes: Int,
        title: String,
        description: String
    ): RemoteAction {
        val intent = Intent(actionName).apply {
            setPackage(activity.packageName)
            putExtra(EXTRA_PIP_TOKEN, pipAuthToken)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            activity,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return RemoteAction(
            Icon.createWithResource(activity, iconRes),
            title,
            description,
            pendingIntent
        )
    }

    private fun currentParamsSnapshot(): PipParamsSnapshot {
        val isPlaying = playback.state.isPlaying
        val autoEnter = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (isPlaying || fullscreenController.isFullscreen) &&
            AppSettings.isAutoPipEnabled(activity)
        return PipParamsSnapshot(
            aspectRatio = clampedAspectRatio(),
            isPlaying = isPlaying,
            autoEnterEnabled = autoEnter
        )
    }

    private fun buildParamsFromSnapshot(snapshot: PipParamsSnapshot): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val builder = PictureInPictureParams.Builder()

        try {
            builder.setAspectRatio(snapshot.aspectRatio)
        } catch (_: Exception) {}

        val playPauseAction = if (snapshot.isPlaying) pauseAction else playAction
        val actions = when {
            maxPipActions >= 3 -> listOf(headphonesAction, playPauseAction, nextAction)
            maxPipActions == 2 -> listOf(headphonesAction, playPauseAction)
            else -> listOf(playPauseAction)
        }
        builder.setActions(actions)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(snapshot.autoEnterEnabled)
            builder.setSeamlessResizeEnabled(false)
        }
        return builder.build()
    }

    fun buildParams(): PictureInPictureParams? =
        buildParamsFromSnapshot(currentParamsSnapshot())

    fun updateParams() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (activity.isFinishing || activity.isDestroyed) return
        val snapshot = currentParamsSnapshot()
        if (snapshot == lastAppliedParamsSnapshot) return
        try {
            val params = buildParamsFromSnapshot(snapshot) ?: return
            activity.setPictureInPictureParams(params)
            lastAppliedParamsSnapshot = snapshot
        } catch (_: Exception) {}
    }

    private fun ensurePreparedForPip() {
        isInPipLayout = true
        playerSheet.prepareForPip(
            onPipViewportChanged = {
                if (isInPipMode()) {
                    playback.runPipCommand("syncViewport()")
                }
            }
        )
    }

    fun onPipConfigurationChanged() {
        if (isInPipMode()) {
            ensurePreparedForPip()
            playback.runPipCommand("syncViewport()")
        }
    }

    fun onPictureInPictureRequested(): Boolean {
        val autoPip = AppSettings.isAutoPipEnabled(activity)
        if (!(playback.state.isPlaying || fullscreenController.isFullscreen) || !autoPip) {
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.isInPictureInPictureMode) {
            return false
        }
        ensurePreparedForPip()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && lastAppliedParamsSnapshot?.autoEnterEnabled == true) {
            // Auto-enter is already armed on API 31+; layout is prepared without double-calling enterPictureInPictureMode
            return false
        }
        return try {
            val params = buildParams() ?: return false
            activity.enterPictureInPictureMode(params)
            true
        } catch (e: Exception) {
            Log.e(TAG, "onPictureInPictureRequested failed: ${e.message}")
            isInPipLayout = false
            playerSheet.restoreFromPip(
                restoreMiniIfWasCollapsed = true,
                isFullscreen = fullscreenController.isFullscreen
            )
            false
        }
    }

    fun onUserLeaveHint() {
        val autoPip = AppSettings.isAutoPipEnabled(activity)
        if ((playback.state.isPlaying || fullscreenController.isFullscreen) && autoPip) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // API 31+: setAutoEnterEnabled(true) enters PiP smoothly without double-calling enterPictureInPictureMode;
                // prepare layout here so the transition snapshot shows clean video instead of miniplayer chrome.
                if (!activity.isInPictureInPictureMode) {
                    ensurePreparedForPip()
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.isInPictureInPictureMode) {
                ensurePreparedForPip()
                try {
                    buildParams()?.let { activity.enterPictureInPictureMode(it) }
                } catch (e: Exception) {
                    Log.e(TAG, "enterPictureInPictureMode failed: ${e.message}")
                    isInPipLayout = false
                    playerSheet.restoreFromPip(
                        restoreMiniIfWasCollapsed = true,
                        isFullscreen = fullscreenController.isFullscreen
                    )
                }
            }
        }
    }

    fun onPictureInPictureModeChanged(inPip: Boolean) {
        if (inPip) {
            wasInPipMode = true
            hidingPipToAudioAtMs = 0L
            ensurePreparedForPip()
            playback.onPipEntered()
            updateParams()
        } else {
            isInPipLayout = false
            when {
                isSwitchingToAudioOnly -> {
                    playerSheet.restoreFromPip(
                        restoreMiniIfWasCollapsed = false,
                        isFullscreen = fullscreenController.isFullscreen
                    )
                }
                activity.lifecycle.currentState == Lifecycle.State.CREATED -> {
                    wasInPipMode = false
                    dismissPipAndStopPlayback()
                }
                else -> {
                    playback.onPipExitedToApp()
                    playerSheet.restoreFromPip(
                        restoreMiniIfWasCollapsed = true,
                        isFullscreen = fullscreenController.isFullscreen
                    )
                }
            }
        }
    }

    fun onActivityResumed() {
        if (!isInPipMode()) {
            wasInPipMode = false
            hidingPipToAudioAtMs = 0L
            if (isInPipLayout) {
                isInPipLayout = false
                playerSheet.restoreFromPip(
                    restoreMiniIfWasCollapsed = true,
                    isFullscreen = fullscreenController.isFullscreen
                )
            }
            playback.onForegroundEntered()
        }
    }

    fun onActivityStopped() {
        if (isInPipMode()) {
            playback.onBackgroundEntered(keepAudioAlive = AppSettings.isBackgroundPlayEnabled(activity))
            return
        }

        if (wasInPipMode) {
            wasInPipMode = false
            if (isSwitchingToAudioOnly) {
                hidingPipToAudioAtMs = 0L
                playback.onBackgroundEntered(keepAudioAlive = true)
            } else {
                hidingPipToAudioAtMs = 0L
                dismissPipAndStopPlayback()
            }
            return
        }

        if (isInPipLayout) {
            isInPipLayout = false
            playerSheet.restoreFromPip(
                restoreMiniIfWasCollapsed = true,
                isFullscreen = fullscreenController.isFullscreen
            )
        }

        playback.onBackgroundEntered(keepAudioAlive = AppSettings.isBackgroundPlayEnabled(activity))
    }

    private fun handleHeadphonesAction() {
        hidingPipToAudioAtMs = SystemClock.elapsedRealtime()
        isInPipLayout = false
        playback.onPipSwitchedToAudioOnly()
        try {
            activity.moveTaskToBack(true)
        } catch (_: Exception) {}
    }

    private fun dismissPipAndStopPlayback() {
        if (fullscreenController.isFullscreen) {
            fullscreenController.exit()
        }
        playerSheet.restoreFromPip(restoreMiniIfWasCollapsed = false, isFullscreen = false)
        playback.onPipDismissedAndStop()
        updateParams()
    }
}
