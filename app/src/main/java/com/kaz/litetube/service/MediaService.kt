package com.kaz.litetube.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.util.LruCache
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.kaz.litetube.MainActivity
import com.kaz.litetube.R
import com.kaz.litetube.network.UrlUtils
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import kotlin.math.abs

class MediaService : Service() {

    interface CommandListener {
        fun onMediaPlay()
        fun onMediaPause()
        fun onMediaNext()
        fun onMediaPrevious()
        fun onMediaSeekTo(positionMs: Long)
    }

    companion object {
        private const val TAG = "MediaService"

        const val ACTION_START = "com.kaz.litetube.service.START"
        const val ACTION_UPDATE = "com.kaz.litetube.service.UPDATE"
        const val ACTION_STOP = "com.kaz.litetube.service.STOP"

        const val ACTION_NOTIF_PLAY = "com.kaz.litetube.service.NOTIF_PLAY"
        const val ACTION_NOTIF_PAUSE = "com.kaz.litetube.service.NOTIF_PAUSE"
        const val ACTION_NOTIF_NEXT = "com.kaz.litetube.service.NOTIF_NEXT"
        const val ACTION_NOTIF_PREV = "com.kaz.litetube.service.NOTIF_PREV"
        const val ACTION_NOTIF_DISMISS = "com.kaz.litetube.service.NOTIF_DISMISS"

        const val EXTRA_TITLE = "EXTRA_TITLE"
        const val EXTRA_CHANNEL = "EXTRA_CHANNEL"
        const val EXTRA_IS_PLAYING = "EXTRA_IS_PLAYING"
        const val EXTRA_POSITION_MS = "EXTRA_POSITION_MS"
        const val EXTRA_DURATION_MS = "EXTRA_DURATION_MS"
        const val EXTRA_VIDEO_ID = "EXTRA_VIDEO_ID"

        private const val CHANNEL_ID = "youtube_playback_channel"
        private const val NOTIFICATION_ID = 2024
        private const val REQUEST_CODE_PREV = 2001
        private const val REQUEST_CODE_PAUSE = 2002
        private const val REQUEST_CODE_NEXT = 2003
        private const val REQUEST_CODE_PLAY = 2004
        private const val REQUEST_CODE_DISMISS = 2005
        private const val WAKELOCK_TIMEOUT_MS = 3 * 60 * 60 * 1000L

        // mqdefault (320x180 16:9, ~15KB, zero 404s) first -> hqdefault fallback
        private val THUMBNAIL_NAMES = listOf("mqdefault", "hqdefault")
        private const val THUMBNAIL_MAX_WIDTH = 480
        private const val THUMBNAIL_MAX_BYTES = 512 * 1024
        private const val ART_CACHE_ENTRIES = 8
        private const val STATE_POS_DRIFT_MS = 3000L
        private const val STATE_HEARTBEAT_MS = 15_000L

        @Volatile
        private var commandListenerRef: WeakReference<CommandListener>? = null

        var commandListener: CommandListener?
            get() = commandListenerRef?.get()
            set(value) {
                commandListenerRef = if (value != null) WeakReference(value) else null
            }
    }

    private lateinit var mediaSession: MediaSessionCompat
    private var wakeLock: PowerManager.WakeLock? = null
    private var isForeground = false
    private var isSessionReleased = true
    private var noisyReceiverRegistered = false

    private var currentTitle = "LiteTube"
    private var currentChannel = "Đang phát trong nền"
    private var isPlaying = true
    private var positionMs = 0L
    private var durationMs = -1L

    private var lastMetaTitle: String? = null
    private var lastMetaChannel: String? = null
    private var lastMetaDurationMs: Long = Long.MIN_VALUE
    private var lastMetaArt: Bitmap? = null

    private var lastNotifTitle: String? = null
    private var lastNotifChannel: String? = null
    private var lastNotifPlaying: Boolean? = null
    private var lastNotifArt: Bitmap? = null

    private var lastStatePlaying: Boolean? = null
    private var lastStatePosMs: Long = 0L
    private var lastStateUpdateElapsedMs: Long = 0L

    @Volatile
    private var currentVideoId: String? = null
    private var artBitmap: Bitmap? = null
    private var artVideoId: String? = null
    private var loadingArtVideoId: String? = null
    private var currentArtFuture: Future<*>? = null
    private val artCache = LruCache<String, Bitmap>(ART_CACHE_ENTRIES)
    private val artExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LiteTube-MediaArt").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && isPlaying) {
                commandListener?.onMediaPause()
                applyLocalPlayState(false)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "LiteTube:PlaybackWakeLock"
        ).apply {
            setReferenceCounted(false)
        }
        ensureMediaSession()
    }

    private fun ensureMediaSession() {
        if (!isSessionReleased && ::mediaSession.isInitialized) return
        mediaSession = MediaSessionCompat(this, "LiteTubeMediaSession").apply {
            isActive = true
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    commandListener?.onMediaPlay()
                    applyLocalPlayState(true)
                }

                override fun onPause() {
                    commandListener?.onMediaPause()
                    applyLocalPlayState(false)
                }

                override fun onSkipToNext() {
                    commandListener?.onMediaNext()
                }

                override fun onSkipToPrevious() {
                    commandListener?.onMediaPrevious()
                }

                override fun onSeekTo(pos: Long) {
                    positionMs = pos.coerceAtLeast(0L)
                    commandListener?.onMediaSeekTo(positionMs)
                    updatePlaybackState(force = true)
                }

                override fun onStop() {
                    commandListener?.onMediaPause()
                    stopPlayback()
                }
            })
        }
        isSessionReleased = false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                ensureMediaSession()
                handlePlaybackIntent(intent, forceEnsureForeground = true)
            }
            ACTION_UPDATE -> {
                if (!isForeground) return START_NOT_STICKY
                ensureMediaSession()
                handlePlaybackIntent(intent, forceEnsureForeground = false)
            }
            ACTION_STOP -> {
                stopPlayback()
            }
            ACTION_NOTIF_DISMISS -> {
                commandListener?.onMediaPause()
                stopPlayback()
            }
            ACTION_NOTIF_PLAY -> {
                if (!isForeground) return START_NOT_STICKY
                val listener = commandListener
                if (listener == null) {
                    stopPlayback()
                    return START_NOT_STICKY
                }
                listener.onMediaPlay()
                applyLocalPlayState(true)
            }
            ACTION_NOTIF_PAUSE -> {
                if (!isForeground) return START_NOT_STICKY
                val listener = commandListener
                if (listener == null) {
                    stopPlayback()
                    return START_NOT_STICKY
                }
                listener.onMediaPause()
                applyLocalPlayState(false)
            }
            ACTION_NOTIF_NEXT -> {
                if (!isForeground) return START_NOT_STICKY
                val listener = commandListener
                if (listener == null) {
                    stopPlayback()
                    return START_NOT_STICKY
                }
                listener.onMediaNext()
            }
            ACTION_NOTIF_PREV -> {
                if (!isForeground) return START_NOT_STICKY
                val listener = commandListener
                if (listener == null) {
                    stopPlayback()
                    return START_NOT_STICKY
                }
                listener.onMediaPrevious()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        commandListener?.onMediaPause()
        stopPlayback()
        super.onTaskRemoved(rootIntent)
    }

    private fun applyLocalPlayState(playing: Boolean) {
        isPlaying = playing
        syncWakeLockAndNoisyReceiver()
        updatePlaybackState(force = true)
        updateNotification(forceForeground = false, forceNotify = true)
    }

    private fun handlePlaybackIntent(intent: Intent, forceEnsureForeground: Boolean) {
        val prevPlaying = isPlaying
        intent.getStringExtra(EXTRA_TITLE)?.let {
            if (it.isNotEmpty()) currentTitle = it
        }
        intent.getStringExtra(EXTRA_CHANNEL)?.let {
            if (it.isNotEmpty()) currentChannel = it
        }
        if (intent.hasExtra(EXTRA_IS_PLAYING)) {
            isPlaying = intent.getBooleanExtra(EXTRA_IS_PLAYING, isPlaying)
        } else if (forceEnsureForeground) {
            isPlaying = true
        }
        if (intent.hasExtra(EXTRA_POSITION_MS)) {
            positionMs = intent.getLongExtra(EXTRA_POSITION_MS, positionMs).coerceAtLeast(0L)
        }
        if (intent.hasExtra(EXTRA_DURATION_MS)) {
            durationMs = intent.getLongExtra(EXTRA_DURATION_MS, durationMs)
        }

        var videoChanged = false
        val rawVideoId = intent.getStringExtra(EXTRA_VIDEO_ID)?.trim()
        if (!rawVideoId.isNullOrEmpty() && UrlUtils.isValidVideoId(rawVideoId) && rawVideoId != currentVideoId) {
            currentVideoId = rawVideoId
            videoChanged = true
            loadArtwork(rawVideoId)
            if (isPlaying) refreshWakeLock()
        }

        syncWakeLockAndNoisyReceiver()
        updateMetadata()
        updatePlaybackState(force = forceEnsureForeground || videoChanged || isPlaying != prevPlaying)
        updateNotification(forceForeground = forceEnsureForeground, forceNotify = false)
    }

    private fun syncWakeLockAndNoisyReceiver() {
        if (isPlaying) {
            acquireWakeLock()
            registerNoisyReceiver()
        } else {
            releaseWakeLock()
            unregisterNoisyReceiver()
        }
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered) return
        try {
            ContextCompat.registerReceiver(
                this,
                becomingNoisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            noisyReceiverRegistered = true
        } catch (_: Exception) {}
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) return
        try {
            unregisterReceiver(becomingNoisyReceiver)
        } catch (_: Exception) {}
        noisyReceiverRegistered = false
    }

    private fun currentArt(): Bitmap? {
        val bmp = artBitmap
        return if (bmp != null && !bmp.isRecycled && artVideoId != null && artVideoId == currentVideoId) {
            bmp
        } else {
            null
        }
    }

    private fun loadArtwork(videoId: String) {
        if (!UrlUtils.isValidVideoId(videoId)) return
        if (videoId == artVideoId && artBitmap != null && artBitmap?.isRecycled == false) return

        val cached = artCache.get(videoId)
        if (cached != null && !cached.isRecycled) {
            artBitmap = cached
            artVideoId = videoId
            loadingArtVideoId = null
            currentArtFuture?.cancel(true)
            currentArtFuture = null
            return
        }

        if (videoId == loadingArtVideoId) return
        currentArtFuture?.cancel(true)
        loadingArtVideoId = videoId
        currentArtFuture = try {
            artExecutor.submit {
                if (videoId != currentVideoId || Thread.currentThread().isInterrupted) return@submit
                val bitmap = fetchThumbnail(videoId)
                mainHandler.post {
                    if (loadingArtVideoId == videoId) loadingArtVideoId = null
                    if (bitmap == null || isSessionReleased) return@post
                    artCache.put(videoId, bitmap)
                    if (videoId != currentVideoId) return@post
                    artBitmap = bitmap
                    artVideoId = videoId
                    updateMetadata()
                    updateNotification(forceForeground = false, forceNotify = true)
                }
            }
        } catch (_: RejectedExecutionException) {
            loadingArtVideoId = null
            null
        }
    }

    private fun fetchThumbnail(videoId: String): Bitmap? {
        for (name in THUMBNAIL_NAMES) {
            if (videoId != currentVideoId || Thread.currentThread().isInterrupted) return null
            var conn: HttpURLConnection? = null
            var shouldDisconnect = false
            try {
                conn = (URL("https://i.ytimg.com/vi/$videoId/$name.jpg").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4000
                    readTimeout = 5000
                    instanceFollowRedirects = true
                }
                if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                    drainErrorStream(conn)
                    continue
                }
                val bytes = conn.inputStream.use { readBoundedBytes(it, THUMBNAIL_MAX_BYTES) }
                if (bytes == null || bytes.isEmpty() || videoId != currentVideoId || Thread.currentThread().isInterrupted) {
                    if (bytes == null) shouldDisconnect = true
                    return null
                }

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 120 || bounds.outHeight <= 0) continue

                var sampleSize = 1
                while ((bounds.outWidth / sampleSize) > THUMBNAIL_MAX_WIDTH * 2) {
                    sampleSize *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                    inSampleSize = sampleSize
                }
                val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: continue
                return if (decoded.width > THUMBNAIL_MAX_WIDTH) {
                    val h = (decoded.height * THUMBNAIL_MAX_WIDTH.toFloat() / decoded.width).toInt().coerceAtLeast(1)
                    val scaled = Bitmap.createScaledBitmap(decoded, THUMBNAIL_MAX_WIDTH, h, true)
                    if (scaled !== decoded) decoded.recycle()
                    scaled
                } else {
                    decoded
                }
            } catch (_: Exception) {
                shouldDisconnect = true
            } finally {
                if (shouldDisconnect) conn?.disconnect()
            }
        }
        return null
    }

    private fun readBoundedBytes(input: java.io.InputStream, maxBytes: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun drainErrorStream(conn: HttpURLConnection) {
        try {
            val err = conn.errorStream ?: return
            err.use { input ->
                val buf = ByteArray(1024)
                var drained = 0
                while (drained < 8 * 1024) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    drained += n
                }
            }
        } catch (_: Exception) {}
    }

    private fun updateMetadata() {
        if (isSessionReleased) return
        val subtitle = currentChannel.ifEmpty { "LiteTube" }
        val dur = if (durationMs > 0) durationMs else -1L
        val art = currentArt()
        if (currentTitle == lastMetaTitle && subtitle == lastMetaChannel && dur == lastMetaDurationMs && art === lastMetaArt) {
            return
        }
        lastMetaTitle = currentTitle
        lastMetaChannel = subtitle
        lastMetaDurationMs = dur
        lastMetaArt = art

        val builder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, currentTitle)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, subtitle)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, currentTitle)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, subtitle)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, dur)
        art?.let {
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it)
        }
        mediaSession.setMetadata(builder.build())
    }

    private fun updatePlaybackState(force: Boolean = false) {
        if (isSessionReleased) return
        val now = SystemClock.elapsedRealtime()
        if (!force && lastStatePlaying == isPlaying) {
            if (!isPlaying) return
            val elapsed = (now - lastStateUpdateElapsedMs).coerceAtLeast(0L)
            val expectedPos = lastStatePosMs + elapsed
            if (elapsed < STATE_HEARTBEAT_MS && abs(positionMs - expectedPos) < STATE_POS_DRIFT_MS) {
                return
            }
        }
        lastStatePlaying = isPlaying
        lastStatePosMs = positionMs
        lastStateUpdateElapsedMs = now

        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_SEEK_TO or
            PlaybackStateCompat.ACTION_STOP

        val state = if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        val speed = if (isPlaying) 1.0f else 0.0f

        val playbackState = PlaybackStateCompat.Builder()
            .setActions(actions)
            .setState(state, positionMs, speed)
            .build()

        mediaSession.setPlaybackState(playbackState)
    }

    private fun buildServiceActionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, MediaService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val prevAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_media_previous,
            "Trước",
            buildServiceActionPendingIntent(ACTION_NOTIF_PREV, REQUEST_CODE_PREV)
        ).build()

        val playPauseAction = NotificationCompat.Action.Builder(
            if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            if (isPlaying) "Tạm dừng" else "Phát",
            buildServiceActionPendingIntent(
                if (isPlaying) ACTION_NOTIF_PAUSE else ACTION_NOTIF_PLAY,
                if (isPlaying) REQUEST_CODE_PAUSE else REQUEST_CODE_PLAY
            )
        ).build()

        val nextAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_media_next,
            "Tiếp theo",
            buildServiceActionPendingIntent(ACTION_NOTIF_NEXT, REQUEST_CODE_NEXT)
        ).build()

        val style = androidx.media.app.NotificationCompat.MediaStyle()
            .setMediaSession(mediaSession.sessionToken)
            .setShowActionsInCompactView(0, 1, 2)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_litetube)
            .setContentTitle(currentTitle)
            .setContentText(currentChannel.ifEmpty { "LiteTube" })
            .setContentIntent(contentPendingIntent)
            .setDeleteIntent(buildServiceActionPendingIntent(ACTION_NOTIF_DISMISS, REQUEST_CODE_DISMISS))
            .setOngoing(isPlaying)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .addAction(prevAction)
            .addAction(playPauseAction)
            .addAction(nextAction)
            .setStyle(style)
        currentArt()?.let { builder.setLargeIcon(it) }
        return builder.build()
    }

    private fun updateNotification(forceForeground: Boolean, forceNotify: Boolean) {
        if (isSessionReleased && !forceForeground) return
        val subtitle = currentChannel.ifEmpty { "LiteTube" }
        val art = currentArt()
        val changed = currentTitle != lastNotifTitle ||
            subtitle != lastNotifChannel ||
            isPlaying != lastNotifPlaying ||
            art !== lastNotifArt

        if (isForeground && !forceForeground && !forceNotify && !changed) return

        lastNotifTitle = currentTitle
        lastNotifChannel = subtitle
        lastNotifPlaying = isPlaying
        lastNotifArt = art

        try {
            ensureMediaSession()
            val notification = buildNotification()
            if (!isForeground || forceForeground) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                isForeground = true
            } else {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.w(TAG, "startForeground/notify failed: ${e.message}")
            if (!isForeground || forceForeground) {
                stopPlayback()
            }
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld != true) wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
        } catch (_: Exception) {}
    }

    private fun refreshWakeLock() {
        try {
            wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
    }

    private fun releaseMediaSession() {
        if (!isSessionReleased) {
            try {
                if (::mediaSession.isInitialized) {
                    mediaSession.isActive = false
                    mediaSession.release()
                }
            } catch (_: Exception) {}
            isSessionReleased = true
        }
    }

    private fun stopPlayback() {
        try {
            currentArtFuture?.cancel(true)
            currentArtFuture = null
            unregisterNoisyReceiver()
            releaseWakeLock()
            if (isForeground) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                isForeground = false
            }
            releaseMediaSession()
            lastMetaTitle = null
            lastMetaChannel = null
            lastMetaDurationMs = Long.MIN_VALUE
            lastMetaArt = null
            lastNotifTitle = null
            lastNotifChannel = null
            lastNotifPlaying = null
            lastNotifArt = null
            lastStatePlaying = null
            lastStatePosMs = 0L
            lastStateUpdateElapsedMs = 0L
            artBitmap = null
            artVideoId = null
            currentVideoId = null
            loadingArtVideoId = null
            stopSelf()
        } catch (_: Exception) {}
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val chan = NotificationChannel(
                CHANNEL_ID,
                "Phát nhạc nền LiteTube",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Duy trì âm thanh LiteTube khi khóa màn hình hoặc ở chế độ PiP"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(chan)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        stopPlayback()
        artCache.evictAll()
        artExecutor.shutdownNow()
        super.onDestroy()
    }
}
