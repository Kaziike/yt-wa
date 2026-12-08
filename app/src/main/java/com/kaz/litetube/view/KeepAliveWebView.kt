package com.kaz.litetube.view

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

class KeepAliveWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : WebView(context, attrs, defStyleAttr) {

    var keepAliveInBackground: Boolean = false
        private set

    private var isRenderingPaused: Boolean = false

    fun updateKeepAlive(enabled: Boolean) {
        if (keepAliveInBackground == enabled) return
        keepAliveInBackground = enabled
        val currentWinVis = windowVisibility
        // dispatchWindowVisibilityChanged internally invokes onWindowVisibilityChanged
        if (!enabled && currentWinVis != View.VISIBLE) {
            super.dispatchWindowVisibilityChanged(currentWinVis)
        } else if (enabled) {
            super.dispatchWindowVisibilityChanged(View.VISIBLE)
        }
    }

    fun pauseRendering() {
        if (isRenderingPaused) return
        isRenderingPaused = true
        try {
            onPause()
        } catch (_: Exception) {}
    }

    fun resumeRendering() {
        if (!isRenderingPaused) return
        isRenderingPaused = false
        try {
            onResume()
        } catch (_: Exception) {}
    }

    override fun dispatchWindowVisibilityChanged(visibility: Int) {
        super.dispatchWindowVisibilityChanged(if (keepAliveInBackground) View.VISIBLE else visibility)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(if (keepAliveInBackground) View.VISIBLE else visibility)
    }

    fun safeDestroy(legacyBridgeName: String? = null, webMessageObjectName: String? = null) {
        keepAliveInBackground = false
        isRenderingPaused = true
        try { stopLoading() } catch (_: Exception) {}
        try { onPause() } catch (_: Exception) {}
        if (!legacyBridgeName.isNullOrEmpty()) {
            try { removeJavascriptInterface(legacyBridgeName) } catch (_: Exception) {}
        }
        if (!webMessageObjectName.isNullOrEmpty()) {
            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                    WebViewCompat.removeWebMessageListener(this, webMessageObjectName)
                }
            } catch (_: Exception) {}
        }
        try { webChromeClient = null } catch (_: Exception) {}
        try { webViewClient = WebViewClient() } catch (_: Exception) {}
        try { (parent as? ViewGroup)?.removeView(this) } catch (_: Exception) {}
        try { removeAllViews() } catch (_: Exception) {}
        try { destroy() } catch (_: Exception) {}
    }
}
