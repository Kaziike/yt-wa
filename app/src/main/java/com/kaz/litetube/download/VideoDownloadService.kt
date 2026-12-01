package com.kaz.litetube.download

import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.kaz.litetube.MainActivity
import com.kaz.litetube.R
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VideoDownloadService : Service() {

    private data class DownloadJob(
        val taskId: Int,
        val title: String,
        val qualityLabel: String,
        val kind: DownloadMediaKind,
        val videoUrl: String?,
        val audioUrl: String?,
        val videoContentLength: Long,
        val audioContentLength: Long,
        val mimeType: String,
        val fileExtension: String
    )

    private class DownloadCancelledException : IOException("Download cancelled")

    companion object {
        private const val TAG = "VideoDownloadService"

        const val ACTION_ENQUEUE = "com.kaz.litetube.download.ENQUEUE"
        const val ACTION_CANCEL = "com.kaz.litetube.download.CANCEL"

        private const val EXTRA_TITLE = "EXTRA_TITLE"
        private const val EXTRA_QUALITY = "EXTRA_QUALITY"
        private const val EXTRA_KIND = "EXTRA_KIND"
        private const val EXTRA_VIDEO_URL = "EXTRA_VIDEO_URL"
        private const val EXTRA_AUDIO_URL = "EXTRA_AUDIO_URL"
        private const val EXTRA_VIDEO_LENGTH = "EXTRA_VIDEO_LENGTH"
        private const val EXTRA_AUDIO_LENGTH = "EXTRA_AUDIO_LENGTH"
        private const val EXTRA_MIME_TYPE = "EXTRA_MIME_TYPE"
        private const val EXTRA_FILE_EXT = "EXTRA_FILE_EXT"
        private const val EXTRA_TASK_ID = "EXTRA_TASK_ID"

        private const val CHANNEL_ID = "litetube_downloads_channel"
        private const val FOREGROUND_NOTIFICATION_ID = 3001
        private const val RESULT_NOTIFICATION_BASE_ID = 3100

        private const val CHUNK_SIZE_BYTES = 4L * 1024L * 1024L
        private const val IO_BUFFER_SIZE = 32 * 1024
        private const val CONNECT_TIMEOUT_MS = 15000
        private const val READ_TIMEOUT_MS = 25000
        private const val MAX_CHUNK_RETRIES = 3
        private const val PROGRESS_NOTIFY_INTERVAL_MS = 400L

        private val nextTaskId = AtomicInteger(1)

        fun enqueue(context: Context, title: String, option: DownloadOption) {
            val intent = Intent(context.applicationContext, VideoDownloadService::class.java).apply {
                action = ACTION_ENQUEUE
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_QUALITY, option.qualityLabel)
                putExtra(EXTRA_KIND, option.kind.name)
                putExtra(EXTRA_VIDEO_URL, option.videoUrl)
                putExtra(EXTRA_AUDIO_URL, option.audioUrl)
                putExtra(EXTRA_VIDEO_LENGTH, option.videoContentLength)
                putExtra(EXTRA_AUDIO_LENGTH, option.audioContentLength)
                putExtra(EXTRA_MIME_TYPE, option.mimeType)
                putExtra(EXTRA_FILE_EXT, option.fileExtension)
            }
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }
    }

    private val workerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LiteTube-Downloader").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingJobs = AtomicInteger(0)
    private val cancelFlags = ConcurrentHashMap<Int, AtomicBoolean>()

    private var isForeground = false
    private var lastStartId = 0

    private lateinit var notificationManager: NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
        cleanupStaleTempFiles()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_ENQUEUE -> {
                val job = parseJob(intent)
                if (job == null) {
                    if (!isForeground) {
                        ensureForeground(buildMinimalPreparingNotification())
                    }
                    if (pendingJobs.get() <= 0) {
                        stopForegroundCompat()
                        stopSelfResult(startId)
                    }
                    return START_NOT_STICKY
                }
                val cancelFlag = AtomicBoolean(false)
                cancelFlags[job.taskId] = cancelFlag
                pendingJobs.incrementAndGet()

                ensureForeground(
                    buildProgressNotification(
                        job = job,
                        statusText = getString(R.string.download_notif_preparing),
                        progress = 0,
                        indeterminate = true
                    )
                )

                workerExecutor.execute {
                    executeJob(job, cancelFlag)
                }
            }
            ACTION_CANCEL -> {
                val taskId = intent.getIntExtra(EXTRA_TASK_ID, -1)
                if (taskId > 0) {
                    cancelFlags[taskId]?.set(true)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun parseJob(intent: Intent): DownloadJob? {
        val title = intent.getStringExtra(EXTRA_TITLE)?.trim().orEmpty().ifEmpty { "LiteTube Video" }
        val quality = intent.getStringExtra(EXTRA_QUALITY)?.trim().orEmpty()
        val kindName = intent.getStringExtra(EXTRA_KIND) ?: return null
        val kind = try {
            DownloadMediaKind.valueOf(kindName)
        } catch (_: Exception) {
            return null
        }
        val videoUrl = intent.getStringExtra(EXTRA_VIDEO_URL)?.takeIf { it.isNotBlank() }
        val audioUrl = intent.getStringExtra(EXTRA_AUDIO_URL)?.takeIf { it.isNotBlank() }
        val videoLen = intent.getLongExtra(EXTRA_VIDEO_LENGTH, -1L)
        val audioLen = intent.getLongExtra(EXTRA_AUDIO_LENGTH, -1L)
        val mimeType = intent.getStringExtra(EXTRA_MIME_TYPE)?.ifBlank { "video/mp4" } ?: "video/mp4"
        val ext = intent.getStringExtra(EXTRA_FILE_EXT)?.ifBlank { "mp4" } ?: "mp4"

        when (kind) {
            DownloadMediaKind.VIDEO_MUXED -> if (videoUrl == null) return null
            DownloadMediaKind.VIDEO_ADAPTIVE -> if (videoUrl == null || audioUrl == null) return null
            DownloadMediaKind.AUDIO_ONLY -> if (audioUrl == null) return null
        }

        return DownloadJob(
            taskId = nextTaskId.getAndIncrement(),
            title = title,
            qualityLabel = quality,
            kind = kind,
            videoUrl = videoUrl,
            audioUrl = audioUrl,
            videoContentLength = videoLen,
            audioContentLength = audioLen,
            mimeType = mimeType,
            fileExtension = ext
        )
    }

    private fun executeJob(job: DownloadJob, cancelFlag: AtomicBoolean) {
        val tempDir = File(cacheDir, "dl_tmp").apply { mkdirs() }
        val videoTemp = File(tempDir, "dl_${job.taskId}_video.tmp")
        val audioTemp = File(tempDir, "dl_${job.taskId}_audio.tmp")
        val muxedTemp = File(tempDir, "dl_${job.taskId}_out.${job.fileExtension}")
        var lastNotifyMs = 0L

        fun reportProgress(percent: Int, indeterminate: Boolean = false, statusOverride: String? = null, force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (!force && (now - lastNotifyMs) < PROGRESS_NOTIFY_INTERVAL_MS) return
            lastNotifyMs = now
            val text = statusOverride ?: getString(R.string.download_notif_downloading, percent.coerceIn(0, 100))
            val notif = buildProgressNotification(job, text, percent.coerceIn(0, 100), indeterminate)
            notificationManager.notify(FOREGROUND_NOTIFICATION_ID, notif)
        }

        try {
            if (cancelFlag.get()) throw DownloadCancelledException()

            val finalSourceFile: File = when (job.kind) {
                DownloadMediaKind.VIDEO_MUXED -> {
                    reportProgress(0, indeterminate = true, force = true)
                    downloadStreamToFile(
                        url = job.videoUrl!!,
                        expectedLength = job.videoContentLength,
                        destFile = videoTemp,
                        cancelFlag = cancelFlag
                    ) { pct -> reportProgress((pct * 0.96f).toInt()) }
                    videoTemp
                }

                DownloadMediaKind.AUDIO_ONLY -> {
                    reportProgress(0, indeterminate = true, force = true)
                    downloadStreamToFile(
                        url = job.audioUrl!!,
                        expectedLength = job.audioContentLength,
                        destFile = audioTemp,
                        cancelFlag = cancelFlag
                    ) { pct -> reportProgress((pct * 0.96f).toInt()) }
                    audioTemp
                }

                DownloadMediaKind.VIDEO_ADAPTIVE -> {
                    reportProgress(0, indeterminate = true, force = true)
                    downloadStreamToFile(
                        url = job.videoUrl!!,
                        expectedLength = job.videoContentLength,
                        destFile = videoTemp,
                        cancelFlag = cancelFlag
                    ) { pct -> reportProgress((pct * 0.78f).toInt()) }

                    if (cancelFlag.get()) throw DownloadCancelledException()

                    downloadStreamToFile(
                        url = job.audioUrl!!,
                        expectedLength = job.audioContentLength,
                        destFile = audioTemp,
                        cancelFlag = cancelFlag
                    ) { pct -> reportProgress(78 + (pct * 0.16f).toInt()) }

                    if (cancelFlag.get()) throw DownloadCancelledException()

                    reportProgress(
                        percent = 95,
                        indeterminate = true,
                        statusOverride = getString(R.string.download_notif_muxing),
                        force = true
                    )
                    MediaMuxerHelper.mux(
                        videoFile = videoTemp,
                        audioFile = audioTemp,
                        outputFile = muxedTemp,
                        isWebm = job.mimeType.equals("video/webm", ignoreCase = true),
                        isCancelled = { cancelFlag.get() }
                    )
                    muxedTemp
                }
            }

            if (cancelFlag.get()) throw DownloadCancelledException()

            reportProgress(
                percent = 98,
                indeterminate = true,
                statusOverride = getString(R.string.download_notif_saving),
                force = true
            )

            val fileName = DownloadFormatUtils.sanitizeFileName(
                rawTitle = job.title,
                suffix = job.qualityLabel,
                extension = job.fileExtension
            )
            val saved = DownloadStorageHelper.saveToDownloads(
                context = applicationContext,
                sourceFile = finalSourceFile,
                displayName = fileName,
                mimeType = job.mimeType
            )
            postCompletionNotification(job, saved)
        } catch (_: DownloadCancelledException) {
            postFailureNotification(job, getString(R.string.download_notif_cancelled))
        } catch (e: Exception) {
            Log.e(TAG, "Download failed for ${job.title}: ${e.message}", e)
            postFailureNotification(job, getString(R.string.download_notif_failed))
        } finally {
            cancelFlags.remove(job.taskId)
            safeDelete(videoTemp)
            safeDelete(audioTemp)
            safeDelete(muxedTemp)

            if (pendingJobs.decrementAndGet() <= 0) {
                mainHandler.post {
                    if (pendingJobs.get() <= 0) {
                        stopForegroundCompat()
                        stopSelfResult(lastStartId)
                    }
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun downloadStreamToFile(
        url: String,
        expectedLength: Long,
        destFile: File,
        cancelFlag: AtomicBoolean,
        onPercent: (Int) -> Unit
    ) {
        var totalLength = expectedLength
        var downloaded = 0L

        FileOutputStream(destFile).use { output ->
            var singleStreamDone = false
            while (!singleStreamDone) {
                if (cancelFlag.get()) throw DownloadCancelledException()

                val rangeEnd = if (totalLength > 0L) {
                    minOf(downloaded + CHUNK_SIZE_BYTES - 1L, totalLength - 1L)
                } else {
                    downloaded + CHUNK_SIZE_BYTES - 1L
                }

                var chunkWritten = false
                var lastError: IOException? = null

                for (attempt in 1..MAX_CHUNK_RETRIES) {
                    if (cancelFlag.get()) throw DownloadCancelledException()
                    var conn: HttpURLConnection? = null
                    try {
                        conn = (URL(url).openConnection() as HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = CONNECT_TIMEOUT_MS
                            readTimeout = READ_TIMEOUT_MS
                            instanceFollowRedirects = true
                            setRequestProperty("User-Agent", NewPipeHttpDownloader.USER_AGENT)
                            setRequestProperty("Accept", "*/*")
                            setRequestProperty("Range", "bytes=$downloaded-$rangeEnd")
                        }

                        val code = conn.responseCode
                        if (code == HttpURLConnection.HTTP_OK) {
                            // Server ignored Range and returned the full stream from byte 0
                            if (downloaded > 0L) {
                                throw IOException("Server restarted stream without Range support")
                            }
                            val contentLen = conn.contentLengthLong
                            if (contentLen > 0L) totalLength = contentLen

                            BufferedInputStream(conn.inputStream, IO_BUFFER_SIZE).use { input ->
                                val buf = ByteArray(IO_BUFFER_SIZE)
                                while (true) {
                                    if (cancelFlag.get()) throw DownloadCancelledException()
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    output.write(buf, 0, read)
                                    downloaded += read
                                    if (totalLength > 0L) {
                                        onPercent(((downloaded * 100L) / totalLength).toInt().coerceIn(0, 100))
                                    }
                                }
                            }
                            chunkWritten = true
                            singleStreamDone = true
                            break
                        } else if (code == HttpURLConnection.HTTP_PARTIAL) {
                            val parsedTotal = parseTotalFromContentRange(conn.getHeaderField("Content-Range"))
                            if (parsedTotal > 0L) {
                                totalLength = parsedTotal
                            }

                            var bytesInThisChunk = 0L
                            BufferedInputStream(conn.inputStream, IO_BUFFER_SIZE).use { input ->
                                val buf = ByteArray(IO_BUFFER_SIZE)
                                while (true) {
                                    if (cancelFlag.get()) throw DownloadCancelledException()
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    output.write(buf, 0, read)
                                    downloaded += read
                                    bytesInThisChunk += read
                                    if (totalLength > 0L) {
                                        onPercent(((downloaded * 100L) / totalLength).toInt().coerceIn(0, 100))
                                    }
                                }
                            }
                            chunkWritten = true
                            if (totalLength > 0L && downloaded >= totalLength) {
                                singleStreamDone = true
                            } else if (bytesInThisChunk <= 0L) {
                                singleStreamDone = true
                            }
                            break
                        } else if (code == 416 && downloaded > 0L) {
                            // Requested range not satisfiable -> reached EOF
                            chunkWritten = true
                            singleStreamDone = true
                            break
                        } else {
                            throw IOException("HTTP $code khi tải luồng media")
                        }
                    } catch (e: DownloadCancelledException) {
                        throw e
                    } catch (e: IOException) {
                        lastError = e
                        if (attempt < MAX_CHUNK_RETRIES) {
                            try {
                                Thread.sleep(500L * attempt)
                            } catch (_: InterruptedException) {
                                throw DownloadCancelledException()
                            }
                        }
                    } finally {
                        conn?.disconnect()
                    }
                }

                if (!chunkWritten) {
                    throw lastError ?: IOException("Không thể tải luồng media sau $MAX_CHUNK_RETRIES lần thử")
                }
            }
            output.flush()
        }

        if (downloaded <= 0L) {
            throw IOException("Luồng tải xuống rỗng")
        }
    }

    private fun parseTotalFromContentRange(header: String?): Long {
        if (header.isNullOrBlank()) return -1L
        val slashIdx = header.lastIndexOf('/')
        if (slashIdx < 0 || slashIdx + 1 >= header.length) return -1L
        return header.substring(slashIdx + 1).trim().toLongOrNull() ?: -1L
    }

    private fun ensureForeground(notification: Notification) {
        try {
            if (!isForeground) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        FOREGROUND_NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                } else {
                    startForeground(FOREGROUND_NOTIFICATION_ID, notification)
                }
                isForeground = true
            } else {
                notificationManager.notify(FOREGROUND_NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enter foreground for download: ${e.message}")
        }
    }

    private fun stopForegroundCompat() {
        if (!isForeground) return
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        isForeground = false
    }

    private fun buildMinimalPreparingNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_litetube)
            .setContentTitle(getString(R.string.download_sheet_title))
            .setContentText(getString(R.string.download_notif_preparing))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun buildProgressNotification(
        job: DownloadJob,
        statusText: String,
        progress: Int,
        indeterminate: Boolean
    ): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            job.taskId,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, VideoDownloadService::class.java).apply {
            action = ACTION_CANCEL
            putExtra(EXTRA_TASK_ID, job.taskId)
        }
        val cancelPi = PendingIntent.getService(
            this,
            5000 + job.taskId,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val titleLine = if (job.qualityLabel.isNotEmpty()) {
            "${job.title} (${job.qualityLabel})"
        } else {
            job.title
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_litetube)
            .setContentTitle(titleLine)
            .setContentText(statusText)
            .setContentIntent(contentPi)
            .setProgress(100, progress, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.download_action_cancel),
                cancelPi
            )
            .build()
    }

    private fun postCompletionNotification(job: DownloadJob, saved: DownloadStorageHelper.SavedDownload) {
        val openIntent = if (saved.contentUri != null) {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(saved.contentUri, saved.mimeType)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        val contentPi = PendingIntent.getActivity(
            this,
            RESULT_NOTIFICATION_BASE_ID + job.taskId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_litetube)
            .setContentTitle(saved.displayName)
            .setContentText(getString(R.string.download_notif_completed))
            .setContentIntent(contentPi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        notificationManager.notify(RESULT_NOTIFICATION_BASE_ID + (job.taskId % 500), notif)
    }

    private fun postFailureNotification(job: DownloadJob, message: String) {
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_litetube)
            .setContentTitle(job.title)
            .setContentText(message)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        notificationManager.notify(RESULT_NOTIFICATION_BASE_ID + (job.taskId % 500), notif)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.download_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.download_notif_channel_desc)
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun cleanupStaleTempFiles() {
        val tempDir = File(cacheDir, "dl_tmp")
        if (!tempDir.exists()) return
        val cutoff = System.currentTimeMillis() - 6L * 60L * 60L * 1000L
        tempDir.listFiles()?.forEach { f ->
            if (f.lastModified() < cutoff) {
                safeDelete(f)
            }
        }
    }

    private fun safeDelete(file: File) {
        try {
            if (file.exists()) file.delete()
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        cancelFlags.values.forEach { it.set(true) }
        workerExecutor.shutdownNow()
        stopForegroundCompat()
        super.onDestroy()
    }
}
