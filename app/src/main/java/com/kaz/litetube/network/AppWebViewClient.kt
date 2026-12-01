package com.kaz.litetube.network

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.kaz.litetube.settings.AppSettings
import java.io.ByteArrayInputStream

class AppWebViewClient(
    context: Context,
    val isBrowseMode: Boolean = false
) : WebViewClient() {

    companion object {
        private const val TAG = "AppWebViewClient"
        private val EMPTY_BYTES = ByteArray(0)
        private val BLOCKED_HEADERS = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "no-store"
        )
        private val YOUTUBE_SCRIPT_ORIGINS = setOf(
            "https://*.youtube.com",
            "https://youtube.com",
            "https://youtu.be"
        )
    }

    private val appContext: Context = context.applicationContext
    private val scriptHandlers = mutableListOf<ScriptHandler>()
    private var settingsBootstrapHandler: ScriptHandler? = null
    private var documentStartInstalled = false
    private var lastSyncedSettingsJson: String? = null
    private var lastSyncedAdBlock: Boolean? = null

    var onPageFinishedCallback: ((url: String?) -> Unit)? = null
    var onInterceptWatchUrl: ((url: String) -> Boolean)? = null

    init {
        WebResourceCacheManager.init(appContext)
        WebAssetRepository.init(appContext)
    }

    fun installDocumentStartScripts(webView: WebView) {
        clearDocumentStartScripts()
        try {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                documentStartInstalled = false
                return
            }

            registerSettingsBootstrap(webView)

            val scripts = buildList {
                if (WebAssetRepository.coreBridgeJs.isNotEmpty()) add(WebAssetRepository.coreBridgeJs)
                if (WebAssetRepository.pipControllerJs.isNotEmpty()) add(WebAssetRepository.pipControllerJs)
                if (WebAssetRepository.youtubeDefuserJs.isNotEmpty()) add(WebAssetRepository.youtubeDefuserJs)
                if (WebAssetRepository.browseInterceptorJs.isNotEmpty()) add(WebAssetRepository.browseInterceptorJs)
                if (WebAssetRepository.sponsorBlockJs.isNotEmpty()) add(WebAssetRepository.sponsorBlockJs)
                if (WebAssetRepository.returnDislikeJs.isNotEmpty()) add(WebAssetRepository.returnDislikeJs)
                if (WebAssetRepository.downloadButtonJs.isNotEmpty()) add(WebAssetRepository.downloadButtonJs)
                if (WebAssetRepository.injectBaseUxCssJs.isNotEmpty()) add(WebAssetRepository.injectBaseUxCssJs)
                if (WebAssetRepository.injectCosmeticCssJs.isNotEmpty()) add(WebAssetRepository.injectCosmeticCssJs)
                if (!isBrowseMode && WebAssetRepository.injectPlayerUiCssJs.isNotEmpty()) {
                    add(WebAssetRepository.injectPlayerUiCssJs)
                }
            }
            for (script in scripts) {
                scriptHandlers.add(
                    WebViewCompat.addDocumentStartJavaScript(webView, script, YOUTUBE_SCRIPT_ORIGINS)
                )
            }
            documentStartInstalled = true
        } catch (e: Exception) {
            documentStartInstalled = false
            Log.e(TAG, "Failed to register document-start scripts: ${e.message}")
        }
    }

    fun updateSettingsBootstrap(webView: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        // Re-register the full ordered list so bootstrap globals always execute BEFORE all scriptlets
        installDocumentStartScripts(webView)
    }

    private fun registerSettingsBootstrap(webView: WebView) {
        try {
            settingsBootstrapHandler?.remove()
            val settingsJson = AppSettings.toJson(appContext)
            lastSyncedSettingsJson = settingsJson
            lastSyncedAdBlock = AdBlockEngine.isEnabled
            val bootstrapJs = "window.__liteTubeIsBrowse = $isBrowseMode; window.__liteTubeInitialSettings = $settingsJson;"
            settingsBootstrapHandler = WebViewCompat.addDocumentStartJavaScript(
                webView,
                bootstrapJs,
                YOUTUBE_SCRIPT_ORIGINS
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register bootstrap settings: ${e.message}")
        }
    }

    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
        if (request == null || !request.isForMainFrame) return false
        val rawUrl = request.url?.toString() ?: return false
        return handleNavigation(rawUrl)
    }

    @Deprecated("Deprecated in Java")
    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
        if (url == null) return false
        return handleNavigation(url)
    }

    private fun handleNavigation(rawUrl: String): Boolean {
        if (rawUrl.isBlank()) return false

        if (!rawUrl.startsWith("https://", ignoreCase = true) &&
            !rawUrl.startsWith("http://", ignoreCase = true)
        ) {
            return rawUrl != "about:blank"
        }

        UrlUtils.unwrapYouTubeRedirect(rawUrl)?.let { externalUrl ->
            openExternalBrowser(externalUrl)
            return true
        }

        if (isBrowseMode) {
            val normalizedWatch = UrlUtils.normalizeWatchUrl(rawUrl)
            if (normalizedWatch != null && onInterceptWatchUrl?.invoke(normalizedWatch) == true) {
                return true
            }
        }

        val parsed = UrlUtils.parseHttpUrl(rawUrl) ?: return true
        if (!UrlUtils.isAllowedInAppHost(parsed.host)) {
            openExternalBrowser(rawUrl)
            return true
        }

        return false
    }

    private fun openExternalBrowser(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open external browser for $url: ${e.message}")
        }
    }

    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?
    ): WebResourceResponse? {
        val url = request?.url?.toString() ?: return null

        if (url.contains("/recaptcha/", ignoreCase = true) ||
            url.contains("recaptcha.net", ignoreCase = true) ||
            url.contains("accounts.google.", ignoreCase = true)
        ) {
            return super.shouldInterceptRequest(view, request)
        }

        if (AdBlockEngine.isBlocked(url)) {
            return WebResourceResponse(
                "text/plain",
                "UTF-8",
                200,
                "OK",
                BLOCKED_HEADERS,
                ByteArrayInputStream(EMPTY_BYTES)
            )
        }

        // Delegate static assets to Chromium native cache to preserve HTTP/3, Brotli, and V8 CodeCache
        return super.shouldInterceptRequest(view, request)
    }

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        if (!documentStartInstalled) {
            injectFallbackScripts(view, url)
        }
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        if (!documentStartInstalled) {
            injectFallbackScripts(view, url)
        } else {
            syncRuntimeSettingsAndStyles(view, url, force = false)
        }
        notifySelectSiteIfNeeded(view, url)
        onPageFinishedCallback?.invoke(url)
    }

    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
        super.doUpdateVisitedHistory(view, url, isReload)
        if (!documentStartInstalled) {
            syncRuntimeSettingsAndStyles(view, url, force = true)
        } else {
            syncRuntimeSettingsAndStyles(view, url, force = false)
        }
        notifySelectSiteIfNeeded(view, url)
    }

    private fun notifySelectSiteIfNeeded(view: WebView?, url: String?) {
        if (!isBrowseMode || view == null || url.isNullOrBlank()) return
        if (url.contains("select_site", ignoreCase = true)) {
            view.evaluateJavascript(
                "if(window.__liteTubeEnsureSelectSite)window.__liteTubeEnsureSelectSite();",
                null
            )
        }
    }

    fun syncRuntimeSettingsAndStyles(
        webView: WebView?,
        currentUrl: String? = webView?.url,
        force: Boolean = true
    ) {
        webView ?: return
        val parsed = UrlUtils.parseHttpUrl(currentUrl) ?: return
        if (!UrlUtils.isYouTubeHost(parsed.host)) return

        val settingsJson = AppSettings.toJson(appContext)
        val adBlockNow = AdBlockEngine.isEnabled
        val settingsChanged = settingsJson != lastSyncedSettingsJson
        val adBlockChanged = adBlockNow != lastSyncedAdBlock

        if (!force && documentStartInstalled && !settingsChanged && !adBlockChanged) {
            return
        }

        lastSyncedSettingsJson = settingsJson
        lastSyncedAdBlock = adBlockNow

        if (force || settingsChanged || !documentStartInstalled) {
            webView.evaluateJavascript(
                "if(window.__liteTube)window.__liteTube.applySettings($settingsJson);",
                null
            )
        }

        if (!documentStartInstalled) {
            if (WebAssetRepository.injectBaseUxCssJs.isNotEmpty()) {
                webView.evaluateJavascript(WebAssetRepository.injectBaseUxCssJs, null)
            }
            if (!isBrowseMode && WebAssetRepository.injectPlayerUiCssJs.isNotEmpty()) {
                webView.evaluateJavascript(WebAssetRepository.injectPlayerUiCssJs, null)
            }
            if (adBlockNow && WebAssetRepository.injectCosmeticCssJs.isNotEmpty()) {
                webView.evaluateJavascript(WebAssetRepository.injectCosmeticCssJs, null)
            } else if (!adBlockNow) {
                webView.evaluateJavascript(WebAssetRepository.REMOVE_COSMETIC_CSS_JS, null)
            }
        } else if (force || adBlockChanged) {
            if (adBlockNow && WebAssetRepository.injectCosmeticCssJs.isNotEmpty()) {
                webView.evaluateJavascript(WebAssetRepository.injectCosmeticCssJs, null)
            } else if (!adBlockNow) {
                webView.evaluateJavascript(WebAssetRepository.REMOVE_COSMETIC_CSS_JS, null)
            }
        }
    }

    private fun injectFallbackScripts(webView: WebView?, url: String?) {
        webView ?: return
        val parsed = UrlUtils.parseHttpUrl(url) ?: return
        if (!UrlUtils.isYouTubeHost(parsed.host)) return

        val settingsJson = AppSettings.toJson(appContext)
        webView.evaluateJavascript(
            "window.__liteTubeIsBrowse = $isBrowseMode; window.__liteTubeInitialSettings = $settingsJson;",
            null
        )
        if (WebAssetRepository.coreBridgeJs.isNotEmpty()) {
            webView.evaluateJavascript(WebAssetRepository.coreBridgeJs, null)
        }
        if (WebAssetRepository.pipControllerJs.isNotEmpty()) {
            webView.evaluateJavascript(WebAssetRepository.pipControllerJs, null)
        }
        if (WebAssetRepository.youtubeDefuserJs.isNotEmpty()) {
            webView.evaluateJavascript(WebAssetRepository.youtubeDefuserJs, null)
        }
        if (WebAssetRepository.browseInterceptorJs.isNotEmpty()) {
            webView.evaluateJavascript(WebAssetRepository.browseInterceptorJs, null)
        }
        if (WebAssetRepository.sponsorBlockJs.isNotEmpty()) {
            webView.evaluateJavascript(WebAssetRepository.sponsorBlockJs, null)
        }
        if (WebAssetRepository.returnDislikeJs.isNotEmpty()) {
            webView.evaluateJavascript(WebAssetRepository.returnDislikeJs, null)
        }
        if (WebAssetRepository.downloadButtonJs.isNotEmpty()) {
            webView.evaluateJavascript(WebAssetRepository.downloadButtonJs, null)
        }
        syncRuntimeSettingsAndStyles(webView, url, force = true)
    }

    private fun clearDocumentStartScripts() {
        try {
            settingsBootstrapHandler?.remove()
            settingsBootstrapHandler = null
            scriptHandlers.forEach { it.remove() }
            scriptHandlers.clear()
        } catch (_: Exception) {}
    }

    fun release() {
        onPageFinishedCallback = null
        onInterceptWatchUrl = null
        clearDocumentStartScripts()
    }
}
