package com.kaz.litetube.network

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import android.webkit.RenderProcessGoneDetail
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
        private val EMPTY_JSON_BYTES = "{}".toByteArray(Charsets.UTF_8)
        private val BLOCKED_HEADERS = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "no-store"
        )
        val YOUTUBE_SCRIPT_ORIGINS = setOf(
            "https://*.youtube.com",
            "https://youtube.com",
            "https://youtu.be"
        )
    }

    private val appContext: Context = context.applicationContext
    private var bundleScriptHandler: ScriptHandler? = null
    private var documentStartInstalled = false
    private var lastSyncedSettingsJson: String? = null
    private var lastSyncedAdBlock: Boolean? = null

    @Volatile
    var currentPageUrl: String? = null

    var onPageFinishedCallback: ((url: String?) -> Unit)? = null
    var onInterceptWatchUrl: ((url: String) -> Boolean)? = null
    var onRenderProcessGoneCallback: ((WebView, Boolean) -> Unit)? = null
    var onUrlNavigatedCallback: ((String?) -> Unit)? = null

    init {
        WebAssetRepository.init(appContext)
    }

    fun installDocumentStartScripts(webView: WebView) {
        clearDocumentStartScripts()
        try {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                documentStartInstalled = false
                return
            }

            WebAssetRepository.init(appContext)
            val settingsJson = AppSettings.toJson(appContext)
            lastSyncedSettingsJson = settingsJson
            lastSyncedAdBlock = AdBlockEngine.isEnabled

            val bundleJs = WebAssetRepository.buildDocumentStartBundle(isBrowseMode, settingsJson)
            if (bundleJs.isNotEmpty()) {
                bundleScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    bundleJs,
                    YOUTUBE_SCRIPT_ORIGINS
                )
            }
            documentStartInstalled = true
        } catch (e: Exception) {
            documentStartInstalled = false
            Log.e(TAG, "Failed to register document-start bundle: ${e.message}")
        }
    }

    fun updateSettingsBootstrap(webView: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        val settingsJson = AppSettings.toJson(appContext)
        if (documentStartInstalled && bundleScriptHandler != null && settingsJson == lastSyncedSettingsJson) {
            return
        }
        // Single ScriptHandler swap (1 remove + 1 add) keeps bootstrap globals ahead of all scriptlets
        installDocumentStartScripts(webView)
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

        val parsed = UrlUtils.parseHttpUrl(rawUrl) ?: return true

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

        if (!UrlUtils.isAllowedInAppHost(parsed.host)) {
            openExternalBrowser(rawUrl)
            return true
        }

        return false
    }

    private fun openExternalBrowser(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open external browser: ${e.message}")
        }
    }

    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?
    ): WebResourceResponse? {
        val uri = request?.url ?: return null
        val host = uri.host
        val path = uri.path

        if (host != null && (
                host.equals("recaptcha.net", ignoreCase = true) ||
                host.endsWith(".recaptcha.net", ignoreCase = true) ||
                host.startsWith("accounts.google.", ignoreCase = true)
            )
        ) {
            return super.shouldInterceptRequest(view, request)
        }

        if (path != null && path.contains("/recaptcha/", ignoreCase = true)) {
            return super.shouldInterceptRequest(view, request)
        }

        if (AdBlockEngine.isBlocked(uri)) {
            val isLogEvent = path != null && path.contains("/youtubei/v1/log_event", ignoreCase = true)
            return if (isLogEvent) {
                WebResourceResponse(
                    "application/json",
                    "UTF-8",
                    200,
                    "OK",
                    BLOCKED_HEADERS,
                    ByteArrayInputStream(EMPTY_JSON_BYTES)
                )
            } else {
                WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    200,
                    "OK",
                    BLOCKED_HEADERS,
                    ByteArrayInputStream(EMPTY_BYTES)
                )
            }
        }

        // Delegate static assets to Chromium native cache to preserve HTTP/3, Brotli, and V8 CodeCache
        return super.shouldInterceptRequest(view, request)
    }

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        currentPageUrl = url
        if (!documentStartInstalled) {
            injectFallbackBundleIfMissing(view, url)
        }
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        if (!url.isNullOrBlank()) {
            currentPageUrl = url
        }
        onUrlNavigatedCallback?.invoke(url)
        if (!documentStartInstalled) {
            injectFallbackBundleIfMissing(view, url)
            syncRuntimeSettingsAndStyles(view, url, force = false)
        } else {
            syncRuntimeSettingsAndStyles(view, url, force = false)
        }
        notifySelectSiteIfNeeded(view, url)
        onPageFinishedCallback?.invoke(url)
    }

    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
        super.doUpdateVisitedHistory(view, url, isReload)
        currentPageUrl = url
        onUrlNavigatedCallback?.invoke(url)
        if (!documentStartInstalled) {
            injectFallbackBundleIfMissing(view, url)
        }
        syncRuntimeSettingsAndStyles(view, url, force = false)
        notifySelectSiteIfNeeded(view, url)
    }

    override fun onRenderProcessGone(
        view: WebView?,
        detail: RenderProcessGoneDetail?
    ): Boolean {
        val didCrash = detail?.didCrash() ?: false
        Log.w(TAG, "WebView renderer gone (isBrowse=$isBrowseMode, didCrash=$didCrash)")
        if (view != null) {
            onRenderProcessGoneCallback?.invoke(view, didCrash)
        }
        return true
    }

    private fun notifySelectSiteIfNeeded(view: WebView?, url: String?) {
        if (!isBrowseMode || view == null || !UrlUtils.isYouTubeUrl(url)) return
        if (url!!.contains("select_site", ignoreCase = true)) {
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
        if (!UrlUtils.isYouTubeUrl(currentUrl)) return

        val settingsJson = AppSettings.toJson(appContext)
        val adBlockNow = AdBlockEngine.isEnabled
        val settingsChanged = settingsJson != lastSyncedSettingsJson
        val adBlockChanged = adBlockNow != lastSyncedAdBlock

        if (!force && !settingsChanged && !adBlockChanged) {
            return
        }

        lastSyncedSettingsJson = settingsJson
        lastSyncedAdBlock = adBlockNow

        if (force || settingsChanged) {
            webView.evaluateJavascript(
                "if(window.__liteTube)window.__liteTube.applySettings($settingsJson);",
                null
            )
        }

        if (force || adBlockChanged) {
            if (adBlockNow && WebAssetRepository.injectCosmeticCssJs.isNotEmpty()) {
                webView.evaluateJavascript(WebAssetRepository.injectCosmeticCssJs, null)
            } else if (!adBlockNow) {
                webView.evaluateJavascript(WebAssetRepository.REMOVE_COSMETIC_CSS_JS, null)
            }
        }
    }

    private fun injectFallbackBundleIfMissing(webView: WebView?, url: String?) {
        webView ?: return
        if (!UrlUtils.isYouTubeUrl(url)) return

        val settingsJson = AppSettings.toJson(appContext)
        lastSyncedSettingsJson = settingsJson
        lastSyncedAdBlock = AdBlockEngine.isEnabled
        val bundle = WebAssetRepository.buildDocumentStartBundle(isBrowseMode, settingsJson)
        if (bundle.isEmpty()) return

        // Guarded single-bundle fallback prevents double-injection between onPageStarted and onPageFinished
        webView.evaluateJavascript("if(!window.__liteTube){$bundle}", null)
    }

    private fun clearDocumentStartScripts() {
        try {
            bundleScriptHandler?.remove()
            bundleScriptHandler = null
        } catch (_: Exception) {}
    }

    fun release() {
        onPageFinishedCallback = null
        onInterceptWatchUrl = null
        onRenderProcessGoneCallback = null
        onUrlNavigatedCallback = null
        clearDocumentStartScripts()
    }
}
