package com.kaz.litetube.view

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView

class KeepAliveWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : WebView(context, attrs, defStyleAttr) {

    var keepAliveInBackground: Boolean = false
        private set

    fun updateKeepAlive(enabled: Boolean) {
        if (keepAliveInBackground == enabled) return
        keepAliveInBackground = enabled
        val currentWinVis = windowVisibility
        if (!enabled && currentWinVis != View.VISIBLE) {
            super.dispatchWindowVisibilityChanged(currentWinVis)
            super.onWindowVisibilityChanged(currentWinVis)
        } else if (enabled) {
            super.dispatchWindowVisibilityChanged(View.VISIBLE)
            super.onWindowVisibilityChanged(View.VISIBLE)
        }
    }

    override fun dispatchWindowVisibilityChanged(visibility: Int) {
        super.dispatchWindowVisibilityChanged(if (keepAliveInBackground) View.VISIBLE else visibility)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(if (keepAliveInBackground) View.VISIBLE else visibility)
    }

    fun safeDestroy(bridgeName: String) {
        try {
            keepAliveInBackground = false
            (parent as? ViewGroup)?.removeView(this)
            stopLoading()
            removeJavascriptInterface(bridgeName)
            webChromeClient = null
            loadUrl("about:blank")
            clearHistory()
            destroy()
        } catch (_: Exception) {}
    }
}
