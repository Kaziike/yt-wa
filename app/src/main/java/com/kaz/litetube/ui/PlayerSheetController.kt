package com.kaz.litetube.ui

import android.annotation.SuppressLint
import android.content.res.Resources
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import com.kaz.litetube.databinding.ActivityMainBinding
import com.kaz.litetube.network.UrlUtils
import com.kaz.litetube.playback.PlaybackState
import com.kaz.litetube.view.KeepAliveWebView
import org.json.JSONObject
import java.lang.ref.WeakReference
import kotlin.math.abs

class PlayerSheetController(
    private val binding: ActivityMainBinding,
    private val resources: Resources,
    private val browseWebViewProvider: () -> KeepAliveWebView?,
    private val playerWebViewProvider: () -> KeepAliveWebView?,
    private val ensurePlayerWebView: () -> KeepAliveWebView?,
    private val isLowMemoryDevice: () -> Boolean,
    private val onBrowseLayerRevealed: () -> Unit,
    private val onPlayerStateVisibilityChanged: (PanelState) -> Unit,
    private val onRequestTogglePlayPause: () -> Unit,
    private val onRequestResync: () -> Unit,
    private val onPlayerClosed: () -> Unit
) {

    companion object {
        private const val SPA_FALLBACK_TIMEOUT_MS = 600L
        private const val COLLAPSE_MEASURE_TIMEOUT_MS = 120L
        private const val PIP_RESTORE_LAYOUT_TIMEOUT_MS = 600L
        private const val WARM_KEEP_LOW_MEM_MS = 30_000L
        private const val WARM_KEEP_NORMAL_MS = 90_000L
    }

    enum class PanelState {
        HIDDEN, EXPANDED, COLLAPSED
    }

    var state: PanelState = PanelState.HIDDEN
        private set

    var isInPipMode: Boolean = false
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private var released = false
    private var wasCollapsedBeforePip = false
    private var lastMiniIconPlaying: Boolean? = null
    private var lastBottomNavPx: Int = dpToPx(48f).toInt()
    private var measuredVideoBottomPx: Float = 0f
    private var pendingLayoutListener: View.OnLayoutChangeListener? = null
    private var pipViewportListener: View.OnLayoutChangeListener? = null
    private var pipViewportTargetRef: WeakReference<View>? = null
    private var pipRestoreTimeoutRunnable: Runnable? = null

    private var pendingSpaTargetVideoId: String? = null
    private var spaFallbackRunnable: Runnable? = null
    private var warmUnloadRunnable: Runnable? = null
    private var collapseSeq: Int = 0

    init {
        setupGestures()
    }

    val isVisible: Boolean
        get() = state != PanelState.HIDDEN

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        binding.playerPanel.canDragDown = {
            state == PanelState.EXPANDED && !isInPipMode
        }
        binding.playerPanel.videoZoneBottomProvider = {
            val w = binding.playerPanel.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            maxOf(w * 9f / 16f, measuredVideoBottomPx)
        }
        binding.playerPanel.onVideoZoneTouchDown = {
            if (state == PanelState.EXPANDED && !isInPipMode) {
                browseWebViewProvider()?.resumeRendering()
                onBrowseLayerRevealed()
            }
        }
        binding.playerPanel.onDragOffset = { deltaY ->
            if (state == PanelState.EXPANDED && !isInPipMode) {
                if (deltaY > 0f && binding.swipeRefreshLayout.visibility != View.VISIBLE) {
                    binding.swipeRefreshLayout.visibility = View.VISIBLE
                    browseWebViewProvider()?.resumeRendering()
                    onBrowseLayerRevealed()
                }
                binding.playerPanel.translationY = deltaY
            }
        }
        binding.playerPanel.onDragFinished = { shouldCollapse ->
            if (state == PanelState.EXPANDED && !isInPipMode) {
                if (shouldCollapse) collapse() else expand(fromDragSnapBack = true)
            }
        }

        var miniStartX = 0f
        var miniStartY = 0f
        var miniSwipedUp = false
        binding.miniPlayerBar.setOnTouchListener { _, event ->
            if (state != PanelState.COLLAPSED || isInPipMode) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    miniStartX = event.rawX
                    miniStartY = event.rawY
                    miniSwipedUp = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - miniStartY
                    if (!miniSwipedUp && dy < -dpToPx(20f)) {
                        miniSwipedUp = true
                        expand()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!miniSwipedUp) {
                        val dx = abs(event.rawX - miniStartX)
                        val dy = abs(event.rawY - miniStartY)
                        if (dx < dpToPx(14f) && dy < dpToPx(14f)) {
                            expand()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    miniSwipedUp = false
                    false
                }
                else -> false
            }
        }

        binding.btnMiniPlayerPlayPause.setOnClickListener { onRequestTogglePlayPause() }
        binding.btnMiniPlayerClose.setOnClickListener { close() }
    }

    fun open(watchUrl: String) {
        if (released) return
        cancelWarmUnload()
        cancelSpaFallback()

        val wv = ensurePlayerWebView() ?: return
        wv.resumeRendering()

        val targetId = UrlUtils.extractVideoId(watchUrl)
        val currentUrl = wv.url
        val currentId = UrlUtils.extractVideoId(currentUrl)
        if (state != PanelState.HIDDEN && targetId.isNotEmpty() && targetId == currentId) {
            if (state == PanelState.COLLAPSED) expand()
            return
        }

        clearPendingLayoutListener()
        clearPipViewportListener()
        isInPipMode = false
        state = PanelState.EXPANDED
        wasCollapsedBeforePip = false
        measuredVideoBottomPx = 0f

        binding.swipeRefreshLayout.visibility = View.INVISIBLE
        browseWebViewProvider()?.pauseRendering()

        applyExpandedPanelLayoutIfNeeded()
        binding.playerPanel.setBackgroundColor(Color.BLACK)
        binding.playerPanel.animate().withEndAction(null).cancel()
        binding.playerPanel.visibility = View.VISIBLE
        binding.playerPanel.translationY = 0f

        resetPlayerWebViewTransform()
        unlockPlayerWebViewSize()
        setPlayerMiniMode(false)

        binding.tvMiniPlayerTitle.text = "LiteTube"
        binding.tvMiniPlayerChannel.text = ""
        binding.miniPlayerBar.visibility = View.GONE

        onPlayerStateVisibilityChanged(PanelState.EXPANDED)

        val currentParsed = UrlUtils.parseHttpUrl(currentUrl)
        val isWarmMobileYt = currentParsed != null && currentParsed.host == "m.youtube.com"
        val targetParsed = UrlUtils.parseHttpUrl(watchUrl)
        val relPath = if (targetParsed != null) {
            targetParsed.path + if (!targetParsed.query.isNullOrBlank()) "?${targetParsed.query}" else ""
        } else {
            null
        }

        // Reuse warm m.youtube.com SPA for consecutive switches to a different video
        if (isWarmMobileYt && targetId.isNotEmpty() && targetId != currentId && !relPath.isNullOrBlank()) {
            binding.playerProgressBar.visibility = View.VISIBLE
            binding.playerProgressBar.progress = 20
            pendingSpaTargetVideoId = targetId

            val fallback = Runnable {
                spaFallbackRunnable = null
                if (released || state == PanelState.HIDDEN) return@Runnable
                if (pendingSpaTargetVideoId != targetId) return@Runnable
                val activeWv = playerWebViewProvider()
                val nowId = UrlUtils.extractVideoId(activeWv?.url)
                if (nowId != targetId) {
                    pendingSpaTargetVideoId = null
                    activeWv?.loadUrl(watchUrl)
                }
            }
            spaFallbackRunnable = fallback
            mainHandler.postDelayed(fallback, SPA_FALLBACK_TIMEOUT_MS)

            val quotedRelPath = JSONObject.quote(relPath)
            wv.evaluateJavascript(
                "(function(){try{return (window.__liteTube&&typeof window.__liteTube.navigateWatch==='function')?window.__liteTube.navigateWatch($quotedRelPath):'spa:fallback';}catch(e){return 'spa:fallback';}})();"
            ) { result ->
                if (released || pendingSpaTargetVideoId != targetId) return@evaluateJavascript
                val clean = result?.trim()?.trim('"') ?: ""
                if (clean != "spa:ok") {
                    cancelSpaFallback()
                    playerWebViewProvider()?.loadUrl(watchUrl)
                }
            }
        } else {
            binding.playerProgressBar.visibility = View.VISIBLE
            binding.playerProgressBar.progress = 15
            wv.loadUrl(watchUrl)
        }
    }

    fun onPlayerUrlNavigated(url: String?) {
        val targetId = pendingSpaTargetVideoId ?: return
        if (UrlUtils.extractVideoId(url) == targetId) {
            cancelSpaFallback()
            binding.playerProgressBar.visibility = View.GONE
        }
    }

    fun collapse() {
        if (released || isInPipMode || state == PanelState.COLLAPSED || state == PanelState.HIDDEN) return
        clearPendingLayoutListener()
        state = PanelState.COLLAPSED
        binding.swipeRefreshLayout.visibility = View.VISIBLE
        binding.playerProgressBar.visibility = View.GONE
        browseWebViewProvider()?.resumeRendering()
        onBrowseLayerRevealed()
        setPlayerMiniMode(true)
        onPlayerStateVisibilityChanged(PanelState.COLLAPSED)

        val fullW = binding.mainContainer.width
        val fullH = binding.mainContainer.height
        lockPlayerWebViewSize(fullW, fullH)

        binding.miniPlayerBar.visibility = View.VISIBLE
        binding.miniPlayerBar.alpha = 1f

        val token = ++collapseSeq
        var gotNav = false
        var gotRect = false
        var navPx = lastBottomNavPx.toFloat()
        var parsedRect: FloatArray? = null
        var animated = false

        fun finishCollapseMeasure() {
            if (animated || released || token != collapseSeq || isInPipMode || state != PanelState.COLLAPSED) return
            animated = true
            animateToMini(fullW, fullH, navPx, parsedRect, animate = true)
        }

        val browseWv = browseWebViewProvider()
        val playerWv = playerWebViewProvider()

        if (browseWv != null && UrlUtils.isYouTubeUrl(browseWv.url)) {
            browseWv.evaluateJavascript(
                "(function(){return window.__liteTube?String(window.__liteTube.getBottomBarHeight()):'48';})()"
            ) { navHeightRes ->
                if (released || token != collapseSeq) return@evaluateJavascript
                val navCssPx = navHeightRes?.trim()?.trim('"')?.toFloatOrNull() ?: 48f
                lastBottomNavPx = (navCssPx * resources.displayMetrics.density)
                    .coerceIn(0f, dpToPx(64f))
                    .toInt()
                navPx = lastBottomNavPx.toFloat()
                gotNav = true
                if (gotRect) finishCollapseMeasure()
            }
        } else {
            gotNav = true
        }

        if (playerWv != null && UrlUtils.isYouTubeUrl(playerWv.url)) {
            playerWv.evaluateJavascript(
                "(function(){return window.__liteTube?window.__liteTube.measureVideoRect():'';})()"
            ) { rectRes ->
                if (released || token != collapseSeq) return@evaluateJavascript
                parsedRect = parseVideoRect(rectRes)
                updateMeasuredVideoBottom(fullW, parsedRect)
                gotRect = true
                if (gotNav) finishCollapseMeasure()
            }
        } else {
            gotRect = true
        }

        if (gotNav && gotRect) {
            finishCollapseMeasure()
        } else {
            mainHandler.postDelayed({ finishCollapseMeasure() }, COLLAPSE_MEASURE_TIMEOUT_MS)
        }
    }

    fun expand(fromDragSnapBack: Boolean = false) {
        if (released || state == PanelState.HIDDEN || isInPipMode) return
        if (state == PanelState.EXPANDED && !fromDragSnapBack) return
        clearPendingLayoutListener()
        val wasCollapsed = state == PanelState.COLLAPSED
        state = PanelState.EXPANDED
        setPlayerMiniMode(false)

        val fullW = binding.mainContainer.width
        val fullH = binding.mainContainer.height
        val miniH = dpToPx(64f)

        if (wasCollapsed) {
            lockPlayerWebViewSize(fullW, fullH)
            val startTransY = (fullH - lastBottomNavPx - miniH).coerceAtLeast(0f)
            binding.playerPanel.animate().withEndAction(null).cancel()
            applyExpandedPanelLayoutIfNeeded()
            binding.playerPanel.translationY = startTransY
            binding.playerPanel.setBackgroundColor(Color.BLACK)
        }

        binding.miniPlayerBar.visibility = View.GONE

        binding.playerPanel.animate()
            .translationY(0f)
            .setDuration(250)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (released || state != PanelState.EXPANDED || isInPipMode) return@withEndAction
                binding.swipeRefreshLayout.visibility = View.INVISIBLE
                browseWebViewProvider()?.pauseRendering()
                unlockPlayerWebViewSize()
                onRequestResync()
                refreshMeasuredVideoBounds()
                onPlayerStateVisibilityChanged(PanelState.EXPANDED)
            }
            .start()

        playerWebViewProvider()?.let { wv ->
            wv.pivotX = 0f
            wv.pivotY = 0f
            wv.animate()
                .scaleX(1f)
                .scaleY(1f)
                .translationX(0f)
                .translationY(0f)
                .setDuration(250)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    fun close() {
        if (released || state == PanelState.HIDDEN) return
        cancelSpaFallback()
        cancelWarmUnload()
        clearPendingLayoutListener()
        clearPipViewportListener()
        isInPipMode = false
        state = PanelState.HIDDEN
        wasCollapsedBeforePip = false
        lastMiniIconPlaying = null
        measuredVideoBottomPx = 0f

        binding.swipeRefreshLayout.visibility = View.VISIBLE
        binding.playerProgressBar.visibility = View.GONE
        browseWebViewProvider()?.resumeRendering()
        onBrowseLayerRevealed()

        // Immediately silence & release media buffers while keeping SPA shell warm briefly
        stopAndReleasePlayerMedia()

        val targetY = binding.mainContainer.height.toFloat()
        binding.playerPanel.animate().withEndAction(null).cancel()
        binding.playerPanel.animate()
            .translationY(targetY)
            .setDuration(200)
            .withEndAction {
                if (released || state != PanelState.HIDDEN) return@withEndAction
                binding.playerPanel.visibility = View.GONE
                applyExpandedPanelLayoutIfNeeded()
                binding.playerPanel.translationY = 0f
                binding.playerPanel.setBackgroundColor(Color.BLACK)

                resetPlayerWebViewTransform()
                unlockPlayerWebViewSize()
                setPlayerMiniMode(false)
                playerWebViewProvider()?.pauseRendering()
                scheduleWarmUnload()
                onPlayerStateVisibilityChanged(PanelState.HIDDEN)
                onPlayerClosed()
            }
            .start()
    }

    fun unloadIdlePlayerNow(clearRamCache: Boolean = false) {
        cancelWarmUnload()
        if (released || state != PanelState.HIDDEN) return
        cancelSpaFallback()
        val wv = playerWebViewProvider() ?: return
        try {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            if (clearRamCache) {
                wv.clearCache(false)
            }
            wv.pauseRendering()
        } catch (_: Exception) {}
    }

    fun applyPlaybackState(playback: PlaybackState) {
        if (released) return
        if (binding.tvMiniPlayerTitle.text.toString() != playback.title) {
            binding.tvMiniPlayerTitle.text = playback.title
        }
        if (binding.tvMiniPlayerChannel.text.toString() != playback.channel) {
            binding.tvMiniPlayerChannel.text = playback.channel
        }
        if (lastMiniIconPlaying != playback.isPlaying) {
            lastMiniIconPlaying = playback.isPlaying
            binding.btnMiniPlayerPlayPause.setImageResource(
                if (playback.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
            )
            if (playback.isPlaying) {
                binding.playerProgressBar.visibility = View.GONE
                if (state == PanelState.EXPANDED && !isInPipMode) {
                    refreshMeasuredVideoBounds()
                }
            }
        }
    }

    private fun refreshMeasuredVideoBounds() {
        val w = binding.mainContainer.width
        val wv = playerWebViewProvider()
        if (released || w <= 0 || wv == null || !UrlUtils.isYouTubeUrl(wv.url)) return
        wv.evaluateJavascript(
            "(function(){return window.__liteTube?window.__liteTube.measureVideoRect():'';})()"
        ) { rectRes ->
            if (!released) {
                updateMeasuredVideoBottom(w, parseVideoRect(rectRes))
            }
        }
    }

    private fun updateMeasuredVideoBottom(fullW: Int, rect: FloatArray?) {
        if (rect == null || fullW <= 0) return
        val ratio = if (rect[4] > 0f) fullW / rect[4] else resources.displayMetrics.density
        val bottomPx = (rect[1] + rect[3]) * ratio
        if (bottomPx > dpToPx(80f)) {
            measuredVideoBottomPx = bottomPx
        }
    }

    fun prepareForPip(onPipViewportChanged: (() -> Unit)? = null) {
        if (released) return
        clearPendingLayoutListener()
        isInPipMode = true
        binding.progressBar.visibility = View.GONE
        binding.playerProgressBar.visibility = View.GONE
        binding.swipeRefreshLayout.isEnabled = false

        if (state == PanelState.HIDDEN) return

        if (state == PanelState.COLLAPSED) {
            wasCollapsedBeforePip = true
            state = PanelState.EXPANDED
        }

        binding.swipeRefreshLayout.visibility = View.GONE
        browseWebViewProvider()?.pauseRendering()
        setPlayerMiniMode(false)

        binding.playerPanel.animate().withEndAction(null).cancel()
        binding.playerPanel.clearAnimation()
        applyExpandedPanelLayoutIfNeeded()
        binding.playerPanel.translationX = 0f
        binding.playerPanel.translationY = 0f
        binding.playerPanel.setBackgroundColor(Color.BLACK)
        binding.playerPanel.visibility = View.VISIBLE

        binding.miniPlayerBar.visibility = View.GONE

        resetPlayerWebViewTransform()
        val wv = playerWebViewProvider()
        wv?.scrollTo(0, 0)
        unlockPlayerWebViewSize()
        binding.playerPanel.requestLayout()
        wv?.requestLayout()

        if (onPipViewportChanged != null && pipViewportListener == null && wv != null) {
            val listener = View.OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if (released || !isInPipMode) return@OnLayoutChangeListener
                val newW = right - left
                val newH = bottom - top
                if (newW > 0 && newH > 0 && (newW != (oldRight - oldLeft) || newH != (oldBottom - oldTop))) {
                    onPipViewportChanged()
                }
            }
            pipViewportListener = listener
            pipViewportTargetRef = WeakReference(wv)
            wv.addOnLayoutChangeListener(listener)
        }
    }

    fun restoreFromPip(restoreMiniIfWasCollapsed: Boolean, isFullscreen: Boolean) {
        if (released) return
        clearPendingLayoutListener()
        clearPipViewportListener()
        isInPipMode = false
        val hideBrowseBehindPlayer = state == PanelState.EXPANDED && !wasCollapsedBeforePip && !isFullscreen
        binding.swipeRefreshLayout.visibility = if (hideBrowseBehindPlayer) View.INVISIBLE else View.VISIBLE
        if (hideBrowseBehindPlayer) {
            browseWebViewProvider()?.pauseRendering()
        } else {
            browseWebViewProvider()?.resumeRendering()
            onBrowseLayerRevealed()
        }
        if (!isFullscreen) {
            binding.swipeRefreshLayout.isEnabled = true
        }

        if (wasCollapsedBeforePip) {
            wasCollapsedBeforePip = false
            state = PanelState.EXPANDED

            if (restoreMiniIfWasCollapsed && !isFullscreen) {
                waitForFullWindowThen {
                    if (!released && !isInPipMode && state == PanelState.EXPANDED) {
                        collapse()
                    }
                }
            }
        }
        onPlayerStateVisibilityChanged(state)
    }

    fun onConfigurationChanged() {
        if (released || isInPipMode || state != PanelState.COLLAPSED) return
        clearPendingLayoutListener()
        val listener = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View?,
                left: Int,
                top: Int,
                right: Int,
                bottom: Int,
                oldLeft: Int,
                oldTop: Int,
                oldRight: Int,
                oldBottom: Int
            ) {
                if (released || isInPipMode || state != PanelState.COLLAPSED) {
                    binding.mainContainer.removeOnLayoutChangeListener(this)
                    if (pendingLayoutListener === this) pendingLayoutListener = null
                    return
                }
                val newW = right - left
                val newH = bottom - top
                if (newW <= 0 || newH <= 0) return
                if (newW == (oldRight - oldLeft) && newH == (oldBottom - oldTop)) return
                binding.mainContainer.removeOnLayoutChangeListener(this)
                if (pendingLayoutListener === this) pendingLayoutListener = null
                lockPlayerWebViewSize(newW, newH)
                val wv = playerWebViewProvider()
                if (wv != null && UrlUtils.isYouTubeUrl(wv.url)) {
                    wv.evaluateJavascript(
                        "(function(){return window.__liteTube?window.__liteTube.measureVideoRect():'';})()"
                    ) { rectRes ->
                        if (!released && !isInPipMode && state == PanelState.COLLAPSED) {
                            animateToMini(newW, newH, lastBottomNavPx.toFloat(), parseVideoRect(rectRes), animate = false)
                        }
                    }
                } else {
                    animateToMini(newW, newH, lastBottomNavPx.toFloat(), null, animate = false)
                }
            }
        }
        pendingLayoutListener = listener
        binding.mainContainer.addOnLayoutChangeListener(listener)
    }

    private fun waitForFullWindowThen(action: () -> Unit) {
        val dm = resources.displayMetrics
        val minFullWindowSide = (minOf(dm.widthPixels, dm.heightPixels) * 0.75f).toInt()
        val minExpandedHeightPx = maxOf(dpToPx(320f).toInt(), minFullWindowSide)

        if (binding.mainContainer.height >= minExpandedHeightPx) {
            binding.mainContainer.post { if (!released) action() }
            return
        }

        var dispatched = false
        fun runOnce() {
            if (dispatched || released) return
            dispatched = true
            clearPendingLayoutListener()
            binding.mainContainer.post { if (!released) action() }
        }

        val listener = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View?,
                left: Int,
                top: Int,
                right: Int,
                bottom: Int,
                oldLeft: Int,
                oldTop: Int,
                oldRight: Int,
                oldBottom: Int
            ) {
                if (bottom - top >= minExpandedHeightPx) {
                    runOnce()
                }
            }
        }
        pendingLayoutListener = listener
        binding.mainContainer.addOnLayoutChangeListener(listener)

        // Multi-window / floating-window fallback so restore never hangs forever
        val timeout = Runnable { runOnce() }
        pipRestoreTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, PIP_RESTORE_LAYOUT_TIMEOUT_MS)
    }

    private fun clearPendingLayoutListener() {
        pendingLayoutListener?.let { binding.mainContainer.removeOnLayoutChangeListener(it) }
        pendingLayoutListener = null
        pipRestoreTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pipRestoreTimeoutRunnable = null
    }

    private fun clearPipViewportListener() {
        val listener = pipViewportListener
        if (listener != null) {
            pipViewportTargetRef?.get()?.removeOnLayoutChangeListener(listener)
            playerWebViewProvider()?.removeOnLayoutChangeListener(listener)
        }
        pipViewportListener = null
        pipViewportTargetRef = null
    }

    private fun animateToMini(
        fullW: Int,
        fullH: Int,
        bottomNavH: Float,
        rect: FloatArray?,
        animate: Boolean
    ) {
        if (released || isInPipMode || state != PanelState.COLLAPSED) return

        val miniH = dpToPx(64f)
        val boxW = dpToPx(104f)
        val boxH = dpToPx(58f)
        val boxLeft = dpToPx(3f)
        val targetY = (fullH - bottomNavH - miniH).coerceAtLeast(0f)

        var vLeft = 0f
        var vTop = 0f
        var vW = fullW.toFloat().coerceAtLeast(1f)
        var vH = vW * 9f / 16f
        if (rect != null) {
            val ratio = if (rect[4] > 0f) fullW / rect[4] else resources.displayMetrics.density
            vLeft = rect[0] * ratio
            vTop = rect[1] * ratio
            vW = (rect[2] * ratio).coerceAtLeast(1f)
            vH = (rect[3] * ratio).coerceAtLeast(1f)
        }

        val scale = minOf(boxW / vW, boxH / vH)
        val tx = boxLeft + (boxW - vW * scale) / 2f - vLeft * scale
        val ty = (miniH - vH * scale) / 2f - vTop * scale

        val applyCollapsedBounds = {
            if (!released && !isInPipMode && state == PanelState.COLLAPSED) {
                val params = binding.playerPanel.layoutParams as FrameLayout.LayoutParams
                params.height = miniH.toInt()
                params.gravity = Gravity.BOTTOM
                params.bottomMargin = bottomNavH.toInt()
                binding.playerPanel.layoutParams = params
                binding.playerPanel.translationY = 0f
                binding.playerPanel.setBackgroundColor(Color.parseColor("#212121"))
            }
        }

        val wv = playerWebViewProvider()
        wv?.pivotX = 0f
        wv?.pivotY = 0f

        if (animate) {
            binding.playerPanel.animate()
                .translationY(targetY)
                .setDuration(250)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction { applyCollapsedBounds() }
                .start()

            wv?.animate()
                ?.scaleX(scale)
                ?.scaleY(scale)
                ?.translationX(tx)
                ?.translationY(ty)
                ?.setDuration(250)
                ?.setInterpolator(DecelerateInterpolator())
                ?.start()
        } else {
            applyCollapsedBounds()
            wv?.scaleX = scale
            wv?.scaleY = scale
            wv?.translationX = tx
            wv?.translationY = ty
        }
    }

    private fun applyExpandedPanelLayoutIfNeeded() {
        val params = binding.playerPanel.layoutParams as FrameLayout.LayoutParams
        if (params.width != ViewGroup.LayoutParams.MATCH_PARENT ||
            params.height != ViewGroup.LayoutParams.MATCH_PARENT ||
            params.gravity != Gravity.TOP ||
            params.topMargin != 0 ||
            params.bottomMargin != 0
        ) {
            params.width = ViewGroup.LayoutParams.MATCH_PARENT
            params.height = ViewGroup.LayoutParams.MATCH_PARENT
            params.gravity = Gravity.TOP
            params.topMargin = 0
            params.bottomMargin = 0
            binding.playerPanel.layoutParams = params
        }
    }

    private fun setPlayerMiniMode(isMini: Boolean) {
        val wv = playerWebViewProvider() ?: return
        if (!UrlUtils.isYouTubeUrl(wv.url)) return
        wv.evaluateJavascript(
            "if(window.__liteTube&&typeof window.__liteTube.setMiniMode==='function')window.__liteTube.setMiniMode($isMini);",
            null
        )
    }

    private fun stopAndReleasePlayerMedia() {
        val wv = playerWebViewProvider() ?: return
        if (!UrlUtils.isYouTubeUrl(wv.url)) return
        wv.evaluateJavascript(
            "(function(){try{if(window.__liteTube&&typeof window.__liteTube.stopAndReleaseMedia==='function'){window.__liteTube.stopAndReleaseMedia();}else{document.querySelectorAll('video').forEach(function(v){try{v.pause();v.removeAttribute('src');v.load();}catch(e){}});}}catch(e){}})();",
            null
        )
    }

    private fun scheduleWarmUnload() {
        cancelWarmUnload()
        val delayMs = if (isLowMemoryDevice()) WARM_KEEP_LOW_MEM_MS else WARM_KEEP_NORMAL_MS
        val runnable = Runnable {
            warmUnloadRunnable = null
            if (!released && state == PanelState.HIDDEN) {
                unloadIdlePlayerNow(clearRamCache = false)
            }
        }
        warmUnloadRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelWarmUnload() {
        warmUnloadRunnable?.let { mainHandler.removeCallbacks(it) }
        warmUnloadRunnable = null
    }

    private fun cancelSpaFallback() {
        spaFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        spaFallbackRunnable = null
        pendingSpaTargetVideoId = null
    }

    private fun parseVideoRect(result: String?): FloatArray? {
        return try {
            val raw = result?.trim()?.trim('"') ?: return null
            if (raw.isEmpty() || raw == "null") return null
            val parts = raw.split(",").map { it.trim().toFloat() }
            if (parts.size < 5 || parts[2] < 20f || parts[3] < 20f) null else parts.toFloatArray()
        } catch (_: Exception) {
            null
        }
    }

    private fun lockPlayerWebViewSize(w: Int, h: Int) {
        val wv = playerWebViewProvider() ?: return
        if (w <= 0 || h <= 0) return
        val lp = wv.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            wv.layoutParams = lp
        }
    }

    private fun unlockPlayerWebViewSize() {
        val wv = playerWebViewProvider() ?: return
        val lp = wv.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != ViewGroup.LayoutParams.MATCH_PARENT || lp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            wv.layoutParams = lp
        }
    }

    private fun resetPlayerWebViewTransform() {
        val wv = playerWebViewProvider() ?: return
        wv.animate().withEndAction(null).cancel()
        wv.clearAnimation()
        wv.pivotX = 0f
        wv.pivotY = 0f
        wv.scaleX = 1f
        wv.scaleY = 1f
        wv.translationX = 0f
        wv.translationY = 0f
    }

    private fun dpToPx(dp: Float): Float = dp * resources.displayMetrics.density

    fun release() {
        released = true
        cancelSpaFallback()
        cancelWarmUnload()
        clearPendingLayoutListener()
        clearPipViewportListener()
        mainHandler.removeCallbacksAndMessages(null)
        binding.playerPanel.canDragDown = null
        binding.playerPanel.videoZoneBottomProvider = null
        binding.playerPanel.onVideoZoneTouchDown = null
        binding.playerPanel.onDragOffset = null
        binding.playerPanel.onDragFinished = null
        binding.playerPanel.animate().withEndAction(null).cancel()
        playerWebViewProvider()?.animate()?.withEndAction(null)?.cancel()
    }
}
