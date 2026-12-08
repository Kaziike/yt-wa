package com.kaz.litetube.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.kaz.litetube.databinding.ActivityMainBinding
import com.kaz.litetube.view.KeepAliveWebView

class FullscreenController(
    private val activity: Activity,
    private val binding: ActivityMainBinding,
    private val browseWebViewProvider: () -> KeepAliveWebView?,
    private val isPlayerPanelVisible: () -> Boolean,
    private val isInPipMode: () -> Boolean,
    private val onFullscreenChanged: () -> Unit
) {

    var isFullscreen: Boolean = false
        private set

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var previousCutoutMode: Int? = null

    fun enter(view: View?, callback: WebChromeClient.CustomViewCallback?) {
        if (view == null || activity.isFinishing || activity.isDestroyed) return
        if (customView != null) exit()

        customView = view
        customViewCallback = callback
        isFullscreen = true
        binding.swipeRefreshLayout.isEnabled = false

        browseWebViewProvider()?.visibility = View.GONE
        binding.playerPanel.visibility = View.GONE
        binding.customViewContainer.visibility = View.VISIBLE
        binding.customViewContainer.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        applyImmersiveFullscreen(enable = true)
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        onFullscreenChanged()
    }

    fun exit() {
        val current = customView ?: return
        isFullscreen = false
        binding.customViewContainer.removeView(current)
        customView = null
        try {
            customViewCallback?.onCustomViewHidden()
        } catch (_: Exception) {}
        customViewCallback = null

        binding.customViewContainer.visibility = View.GONE
        browseWebViewProvider()?.visibility = View.VISIBLE
        if (isPlayerPanelVisible()) {
            binding.playerPanel.visibility = View.VISIBLE
        }
        if (!isInPipMode()) {
            binding.swipeRefreshLayout.isEnabled = true
        }

        applyImmersiveFullscreen(enable = false)
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        onFullscreenChanged()
    }

    fun release() {
        val current = customView ?: return
        isFullscreen = false
        try {
            binding.customViewContainer.removeView(current)
        } catch (_: Exception) {}
        customView = null
        try {
            customViewCallback?.onCustomViewHidden()
        } catch (_: Exception) {}
        customViewCallback = null
        previousCutoutMode = null
    }

    private fun applyImmersiveFullscreen(enable: Boolean) {
        try {
            val window = activity.window ?: return
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            if (enable) {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val attrs = window.attributes
                    if (previousCutoutMode == null) {
                        previousCutoutMode = attrs.layoutInDisplayCutoutMode
                    }
                    attrs.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    window.attributes = attrs
                }
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    previousCutoutMode?.let { prev ->
                        val attrs = window.attributes
                        attrs.layoutInDisplayCutoutMode = prev
                        window.attributes = attrs
                    }
                    previousCutoutMode = null
                }
            }
        } catch (_: Exception) {}
    }
}
