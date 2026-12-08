package com.kaz.litetube.playback

import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import com.kaz.litetube.network.UrlUtils
import org.json.JSONObject
import java.util.Locale

class WebBridge(
    private val fromPlayer: Boolean,
    listener: Listener,
    private val currentUrlProvider: () -> String? = { null }
) {

    companion object {
        const val WEB_MESSAGE_OBJECT_NAME = "__ltNative"
        const val LEGACY_BRIDGE_NAME = "AndroidBridge"

        private const val MAX_MESSAGE_CHARS = 16_384
        private const val MAX_TEXT_FIELD_LEN = 512
        private const val MAX_VIDEO_DIMENSION = 16_384
    }

    interface Listener {
        fun onOpenWatchLayer(rawUrl: String)
        fun onMinimizePlayer()
        fun onOpenSettings()
        fun onFetchSponsorSegments(fromPlayer: Boolean, videoId: String)
        fun onFetchDislikeCount(fromPlayer: Boolean, videoId: String)
        fun onRequestDownload(videoId: String, title: String, channel: String)
        fun onMediaStateReceived(
            fromPlayer: Boolean,
            playing: Boolean,
            videoId: String,
            title: String,
            channel: String,
            posMs: Long,
            durMs: Long,
            videoWidth: Int,
            videoHeight: Int
        )
    }

    @Volatile
    private var listener: Listener? = listener

    fun detach() {
        listener = null
    }

    fun createWebMessageListener(): WebViewCompat.WebMessageListener {
        return WebViewCompat.WebMessageListener { _: WebView, message: WebMessageCompat, sourceOrigin: Uri, isMainFrame: Boolean, _: JavaScriptReplyProxy ->
            if (!isMainFrame) return@WebMessageListener
            val scheme = sourceOrigin.scheme?.lowercase(Locale.ROOT)
            val host = sourceOrigin.host
            if (scheme != "https" || host.isNullOrBlank() || !UrlUtils.isYouTubeHost(host)) {
                return@WebMessageListener
            }
            if (message.type != WebMessageCompat.TYPE_STRING) return@WebMessageListener
            val raw = message.data ?: return@WebMessageListener
            dispatchMessageJson(raw)
        }
    }

    internal fun dispatchMessageJson(rawJson: String): Boolean {
        val activeListener = listener ?: return false
        if (rawJson.isBlank() || rawJson.length > MAX_MESSAGE_CHARS) return false

        val obj = try {
            JSONObject(rawJson)
        } catch (_: Exception) {
            return false
        }

        return when (obj.safeString("type")) {
            "openWatchLayer" -> {
                val safeUrl = UrlUtils.normalizeWatchUrl(obj.safeString("url")) ?: return false
                activeListener.onOpenWatchLayer(safeUrl)
                true
            }
            "minimizePlayer" -> {
                activeListener.onMinimizePlayer()
                true
            }
            "openSettings" -> {
                activeListener.onOpenSettings()
                true
            }
            "fetchSponsorSegments" -> {
                val cleanId = obj.safeString("videoId").trim()
                if (!UrlUtils.isValidVideoId(cleanId)) return false
                activeListener.onFetchSponsorSegments(fromPlayer = fromPlayer, videoId = cleanId)
                true
            }
            "fetchDislikeCount" -> {
                val cleanId = obj.safeString("videoId").trim()
                if (!UrlUtils.isValidVideoId(cleanId)) return false
                activeListener.onFetchDislikeCount(fromPlayer = fromPlayer, videoId = cleanId)
                true
            }
            "requestDownload" -> {
                val rawId = obj.safeString("videoId").trim()
                if (rawId.isNotEmpty() && !UrlUtils.isValidVideoId(rawId)) return false
                val safeTitle = obj.safeString("title").trim().take(MAX_TEXT_FIELD_LEN)
                val safeChannel = obj.safeString("channel").trim().take(MAX_TEXT_FIELD_LEN)
                activeListener.onRequestDownload(videoId = rawId, title = safeTitle, channel = safeChannel)
                true
            }
            "onMediaState" -> {
                val playing = obj.optBoolean("playing", false)
                val rawId = obj.safeString("videoId").trim()
                val safeId = if (UrlUtils.isValidVideoId(rawId)) rawId else ""
                val safeTitle = obj.safeString("title").trim().take(MAX_TEXT_FIELD_LEN)
                val safeChannel = obj.safeString("channel").trim().take(MAX_TEXT_FIELD_LEN)
                val posMs = obj.optLong("posMs", 0L).coerceAtLeast(0L)
                val durMs = obj.optLong("durMs", -1L).let { if (it < 0L) -1L else it }
                val videoWidth = obj.optInt("videoWidth", 0).coerceIn(0, MAX_VIDEO_DIMENSION)
                val videoHeight = obj.optInt("videoHeight", 0).coerceIn(0, MAX_VIDEO_DIMENSION)
                activeListener.onMediaStateReceived(
                    fromPlayer = fromPlayer,
                    playing = playing,
                    videoId = safeId,
                    title = safeTitle,
                    channel = safeChannel,
                    posMs = posMs,
                    durMs = durMs,
                    videoWidth = videoWidth,
                    videoHeight = videoHeight
                )
                true
            }
            else -> false
        }
    }

    private fun isTrustedLegacyOrigin(): Boolean {
        return UrlUtils.isYouTubeUrl(currentUrlProvider())
    }

    private fun JSONObject.safeString(key: String): String {
        if (isNull(key)) return ""
        return optString(key, "")
    }

    @JavascriptInterface
    fun openWatchLayer(url: String?) {
        if (!isTrustedLegacyOrigin()) return
        val safeUrl = UrlUtils.normalizeWatchUrl(url) ?: return
        listener?.onOpenWatchLayer(safeUrl)
    }

    @JavascriptInterface
    fun minimizePlayer() {
        if (!isTrustedLegacyOrigin()) return
        listener?.onMinimizePlayer()
    }

    @JavascriptInterface
    fun openSettings() {
        if (!isTrustedLegacyOrigin()) return
        listener?.onOpenSettings()
    }

    @JavascriptInterface
    fun fetchSponsorSegments(videoId: String?) {
        if (!isTrustedLegacyOrigin()) return
        val cleanId = videoId?.trim().orEmpty()
        if (UrlUtils.isValidVideoId(cleanId)) {
            listener?.onFetchSponsorSegments(fromPlayer = fromPlayer, videoId = cleanId)
        }
    }

    @JavascriptInterface
    fun fetchDislikeCount(videoId: String?) {
        if (!isTrustedLegacyOrigin()) return
        val cleanId = videoId?.trim().orEmpty()
        if (UrlUtils.isValidVideoId(cleanId)) {
            listener?.onFetchDislikeCount(fromPlayer = fromPlayer, videoId = cleanId)
        }
    }

    @JavascriptInterface
    fun requestDownload(videoId: String?, title: String?, channel: String?) {
        if (!isTrustedLegacyOrigin()) return
        val rawId = videoId?.trim().orEmpty()
        if (rawId.isNotEmpty() && !UrlUtils.isValidVideoId(rawId)) return
        listener?.onRequestDownload(
            videoId = rawId,
            title = title?.trim().orEmpty().take(MAX_TEXT_FIELD_LEN),
            channel = channel?.trim().orEmpty().take(MAX_TEXT_FIELD_LEN)
        )
    }

    @JavascriptInterface
    fun onMediaState(
        playing: Boolean,
        videoId: String?,
        title: String?,
        channel: String?,
        posMs: Long,
        durMs: Long,
        videoWidth: Int,
        videoHeight: Int
    ) {
        if (!isTrustedLegacyOrigin()) return
        val rawId = videoId?.trim().orEmpty()
        val safeId = if (UrlUtils.isValidVideoId(rawId)) rawId else ""
        listener?.onMediaStateReceived(
            fromPlayer = fromPlayer,
            playing = playing,
            videoId = safeId,
            title = title?.trim().orEmpty().take(MAX_TEXT_FIELD_LEN),
            channel = channel?.trim().orEmpty().take(MAX_TEXT_FIELD_LEN),
            posMs = posMs.coerceAtLeast(0L),
            durMs = if (durMs < 0L) -1L else durMs,
            videoWidth = videoWidth.coerceIn(0, MAX_VIDEO_DIMENSION),
            videoHeight = videoHeight.coerceIn(0, MAX_VIDEO_DIMENSION)
        )
    }
}
