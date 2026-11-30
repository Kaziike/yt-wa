package com.kaz.litetube.playback

import android.util.Rational

data class PlaybackState(
    val isPlaying: Boolean = false,
    val videoId: String = "",
    val title: String = "LiteTube",
    val channel: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = -1L,
    val aspectRatio: Rational = Rational(16, 9)
)
