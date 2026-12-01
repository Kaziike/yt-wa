package com.kaz.litetube.playback

import android.webkit.JavascriptInterface

class WebBridge(
    private val fromPlayer: Boolean,
    listener: Listener
) {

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

    @JavascriptInterface
    fun openWatchLayer(url: String) {
        if (url.isNotBlank()) listener?.onOpenWatchLayer(url)
    }

    @JavascriptInterface
    fun minimizePlayer() {
        listener?.onMinimizePlayer()
    }

    @JavascriptInterface
    fun openSettings() {
        listener?.onOpenSettings()
    }

    @JavascriptInterface
    fun fetchSponsorSegments(videoId: String) {
        if (videoId.isNotBlank()) {
            listener?.onFetchSponsorSegments(fromPlayer = fromPlayer, videoId = videoId)
        }
    }

    @JavascriptInterface
    fun fetchDislikeCount(videoId: String) {
        if (videoId.isNotBlank()) {
            listener?.onFetchDislikeCount(fromPlayer = fromPlayer, videoId = videoId)
        }
    }

    @JavascriptInterface
    fun requestDownload(videoId: String, title: String, channel: String) {
        listener?.onRequestDownload(videoId = videoId, title = title, channel = channel)
    }

    @JavascriptInterface
    fun onMediaState(
        playing: Boolean,
        videoId: String,
        title: String,
        channel: String,
        posMs: Long,
        durMs: Long,
        videoWidth: Int,
        videoHeight: Int
    ) {
        listener?.onMediaStateReceived(
            fromPlayer = fromPlayer,
            playing = playing,
            videoId = videoId,
            title = title,
            channel = channel,
            posMs = posMs,
            durMs = durMs,
            videoWidth = videoWidth,
            videoHeight = videoHeight
        )
    }
}
