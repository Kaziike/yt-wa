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
import android.os.PowerManager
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
        val fileExtension: String,
        val videoId: String,
        val videoItag: Int,
        val audioItag: Int
    )

    private class DownloadCancelledException : IOException("Download cancelled")
    private class LowStorageException(message: String) : IOException(message)
    private class HttpStatusException(val code: Int, message: String) : IOException(message)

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
        private const val EXTRA_VIDEO_ID = "EXTRA_VIDEO_ID"
        private const val EXTRA_VIDEO_ITAG = "EXTRA_VIDEO_ITAG"
        private const val EXTRA_AUDIO_ITAG = "EXTRA_AUDIO_ITAG"
        private const val EXTRA_TASK_ID = "EXTRA_TASK_ID"

        private const val CHANNEL_ID = "litetube_downloads_channel"
        private const val FOREGROUND_NOTIFICATION_ID = 3001
        private const val RESULT_NOTIFICATION_BASE_ID = 3100

        private const val CHUNK_SIZE_BYTES = 8L * 1024L * 1024L
        private const val IO_BUFFER_SIZE = 64 * 1024
        private const val CONNECT_TIMEOUT_MS = 15000
        private const val READ_TIMEOUT_MS = 25000
        private const val MAX_CHUNK_RETRIES = 3
        private const val PROGRESS_NOTIFY_INTERVAL_MS = 400L
        private const val DISK_SAFETY_MARGIN_BYTES = 50L * 1024L * 1024L
        private const val WAKELOCK_TIMEOUT_MS = 30L * 60L * 1000L

        private val nextTaskId = AtomicInteger(
            ((System.currentTimeMillis() / 1000L) % 10000L).toInt().coerceAtLeast(1)
        )

        fun enqueue(context: Context, title: String, option: DownloadOption) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, VideoDownloadService::class.java).apply {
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
                putExtra(EXTRA_VIDEO_ID, option.videoId)
                putExtra(EXTRA_VIDEO_ITAG, option.videoItag)
                putExtra(EXTRA_AUDIO_ITAG, option.audioItag)
            }
            try {
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to start download foreground service: ${e.message}")
            }
        }
    }

    private val workerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LiteTube-Downloader").apply { isDaemon = true }
    }
    private val cancelDisconnectExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LiteTube-DlCancel").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingJobs = AtomicInteger(0)
    private val cancelFlags = ConcurrentHashMap<Int, AtomicBoolean>()
    private val activeConnections = ConcurrentHashMap<Int, HttpURLConnection>()
    private val wakeLockGuard = Any()

    @Volatile
    private var activeTaskId: Int = -1
    @Volatile
    private var isForeground: Boolean = false
    @Volatile
    private var lastStartId: Int = 0

    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var notificationManager: NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
        // Run orphan cleanup off main thread on the single-threaded FIFO worker so it always
        // finishes BEFORE the first enqueued download job checks free disk space.
        workerExecutor.execute {
            cleanupOrphanTempDirs()
        }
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
                val totalQueued = pendingJobs.incrementAndGet()

                if (!isForeground) {
                    val started = ensureForeground(
                        buildProgressNotification(
                            job = job,
                            statusText = getString(R.string.download_notif_preparing),
                            progress = 0,
                            indeterminate = true
                        )
                    )
                    if (!started) {
                        cancelFlags.remove(job.taskId)
                        pendingJobs.decrementAndGet()
                        postFailureNotification(job, getString(R.string.download_notif_failed))
                        if (pendingJobs.get() <= 0) {
                            stopSelfResult(startId)
                        }
                        return START_NOT_STICKY
                    }
                } else if (totalQueued > 1 && activeTaskId > 0) {
                    // Do not overwrite the currently running job's progress notification or Cancel button;
                    // the active job's next progress tick will append "(+N đang chờ)".
                }

                workerExecutor.execute {
                    executeJob(job, cancelFlag)
                }
            }
            ACTION_CANCEL -> {
                val taskId = intent.getIntExtra(EXTRA_TASK_ID, -1)
                if (taskId > 0) {
                    cancelFlags[taskId]?.set(true)
                    val conn = activeConnections.remove(taskId)
                    if (conn != null) {
                        cancelDisconnectExecutor.execute {
                            try { conn.disconnect() } catch (_: Exception) {}
                        }
                    }
                }
                if (pendingJobs.get() <= 0) {
                    stopForegroundCompat()
                    stopSelfResult(startId)
                }
            }
            else -> {
                if (pendingJobs.get() <= 0) {
                    stopForegroundCompat()
                    stopSelfResult(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    // API 34+ 1-arg timeout callback (compiles cleanly under compileSdk = 34)
    override fun onTimeout(startId: Int) {
        Log.w(TAG, "Foreground service timeout reached; cancelling active downloads")
        cancelFlags.values.forEach { it.set(true) }
        disconnectAllActiveConnectionsAsync()
        releaseWakeLock()
        stopForegroundCompat()
        stopSelf()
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
        val ext = DownloadFormatUtils.sanitizeExtension(
            intent.getStringExtra(EXTRA_FILE_EXT)?.ifBlank { "mp4" } ?: "mp4"
        )
        val videoId = intent.getStringExtra(EXTRA_VIDEO_ID)?.trim().orEmpty()
        val videoItag = intent.getIntExtra(EXTRA_VIDEO_ITAG, -1)
        val audioItag = intent.getIntExtra(EXTRA_AUDIO_ITAG, -1)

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
            fileExtension = ext,
            videoId = videoId,
            videoItag = videoItag,
            audioItag = audioItag
        )
    }

    private fun getTempDir(): File {
        return File(noBackupFilesDir, "dl_tmp").apply { mkdirs() }
    }

    private fun executeJob(job: DownloadJob, cancelFlag: AtomicBoolean) {
        val tempDir = getTempDir()
        val videoTemp = File(tempDir, "dl_${job.taskId}_video.tmp")
        val audioTemp = File(tempDir, "dl_${job.taskId}_audio.tmp")
        val muxedTemp = File(tempDir, "dl_${job.taskId}_out.${job.fileExtension}")
        var lastNotifyMs = 0L

        activeTaskId = job.taskId
        acquireWakeLock()

        fun reportProgress(
            percent: Int,
            indeterminate: Boolean = false,
            statusOverride: String? = null,
            force: Boolean = false
        ) {
            val now = System.currentTimeMillis()
            if (!force && (now - lastNotifyMs) < PROGRESS_NOTIFY_INTERVAL_MS) return
            lastNotifyMs = now
            val baseText = statusOverride ?: getString(R.string.download_notif_downloading, percent.coerceIn(0, 100))
            val queuedAhead = (pendingJobs.get() - 1).coerceAtLeast(0)
            val fullText = if (queuedAhead > 0) {
                baseText + getString(R.string.download_notif_queued_suffix, queuedAhead)
            } else {
                baseText
            }
            val notif = buildProgressNotification(job, fullText, percent.coerceIn(0, 100), indeterminate)
            notificationManager.notify(FOREGROUND_NOTIFICATION_ID, notif)
        }

        try {
            if (cancelFlag.get()) throw DownloadCancelledException()

            verifyDiskSpace(tempDir, job)

            val finalSourceFile: File = when (job.kind) {
                DownloadMediaKind.VIDEO_MUXED -> {
                    reportProgress(0, indeterminate = true, force = true)
                    downloadStreamToFile(
                        job = job,
                        initialUrl = job.videoUrl!!,
                        expectedLength = job.videoContentLength,
                        targetItag = job.videoItag,
                        isAudio = false,
                        destFile = videoTemp,
                        cancelFlag = cancelFlag
                    ) { pct -> reportProgress((pct * 0.95f).toInt()) }
                    videoTemp
                }

                DownloadMediaKind.AUDIO_ONLY -> {
                    reportProgress(0, indeterminate = true, force = true)
                    downloadStreamToFile(
                        job = job,
                        initialUrl = job.audioUrl!!,
                        expectedLength = job.audioContentLength,
                        targetItag = job.audioItag,
                        isAudio = true,
                        destFile = audioTemp,
                        cancelFlag = cancelFlag
                    ) { pct -> reportProgress((pct * 0.95f).toInt()) }
                    audioTemp
                }

                DownloadMediaKind.VIDEO_ADAPTIVE -> {
                    reportProgress(0, indeterminate = true, force = true)
                    downloadStreamToFile(
                        job = job,
                        initialUrl = job.videoUrl!!,
                        expectedLength = job.videoContentLength,
                        targetItag = job.videoItag,
                        isAudio = false,
                        destFile = videoTemp,
                        cancelFlag = cancelFlag
                    ) { pct -> reportProgress((pct * 0.72f).toInt()) }

                    if (cancelFlag.get()) throw DownloadCancelledException()

                    downloadStreamToFile(
                        job = job,
                        initialUrl = job.audioUrl!!,
                        expectedLength = job.audioContentLength,
                        targetItag = job.audioItag,
                        isAudio = true,
                        destFile = audioTemp,
                        cancelFlag = cancelFlag
                    ) { pct -> reportProgress(72 + (pct * 0.14f).toInt()) }

                    if (cancelFlag.get()) throw DownloadCancelledException()

                    reportProgress(
                        percent = 86,
                        indeterminate = false,
                        statusOverride = getString(R.string.download_notif_muxing),
                        force = true
                    )
                    MediaMuxerHelper.mux(
                        videoFile = videoTemp,
                        audioFile = audioTemp,
                        outputFile = muxedTemp,
                        isWebm = job.mimeType.equals("video/webm", ignoreCase = true),
                        isCancelled = { cancelFlag.get() },
                        onProgress = { muxPct ->
                            val overall = 86 + (muxPct * 0.10f).toInt()
                            reportProgress(
                                percent = overall,
                                indeterminate = false,
                                statusOverride = getString(R.string.download_notif_muxing_progress, muxPct)
                            )
                        }
                    )

                    // Free source streams IMMEDIATELY after muxing succeeds before MediaStore copy
                    // to cut peak storage usage from 3x down to 2x on budget phones.
                    safeDelete(videoTemp)
                    safeDelete(audioTemp)

                    muxedTemp
                }
            }

            if (cancelFlag.get()) throw DownloadCancelledException()

            // Re-check disk space for final copy (needed when source Content-Length was unknown upfront)
            val neededForFinalCopy = finalSourceFile.length() + (16L * 1024L * 1024L)
            if (!DownloadStorageHelper.hasEnoughDiskSpace(tempDir, neededForFinalCopy)) {
                throw LowStorageException("Không đủ dung lượng bộ nhớ để lưu tệp tải xuống")
            }

            reportProgress(
                percent = 97,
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
                mimeType = job.mimeType,
                isCancelled = { cancelFlag.get() }
            )
            postCompletionNotification(job, saved)
        } catch (_: DownloadCancelledException) {
            postFailureNotification(job, getString(R.string.download_notif_cancelled))
        } catch (_: LowStorageException) {
            postFailureNotification(job, getString(R.string.download_notif_low_storage))
        } catch (e: Exception) {
            if (cancelFlag.get()) {
                postFailureNotification(job, getString(R.string.download_notif_cancelled))
            } else {
                Log.e(TAG, "Download failed for task ${job.taskId}: ${e.message}", e)
                postFailureNotification(job, getString(R.string.download_notif_failed))
            }
        } finally {
            if (activeTaskId == job.taskId) {
                activeTaskId = -1
            }
            activeConnections.remove(job.taskId)
            cancelFlags.remove(job.taskId)
            safeDelete(videoTemp)
            safeDelete(audioTemp)
            safeDelete(muxedTemp)

            if (pendingJobs.decrementAndGet() <= 0) {
                releaseWakeLock()
                mainHandler.post {
                    if (pendingJobs.get() <= 0) {
                        stopForegroundCompat()
                        stopSelfResult(lastStartId)
                    }
                }
            }
        }
    }

    private fun verifyDiskSpace(tempDir: File, job: DownloadJob) {
        val estimatedMediaBytes = when (job.kind) {
            DownloadMediaKind.VIDEO_ADAPTIVE -> {
                val v = job.videoContentLength.coerceAtLeast(0L)
                val a = job.audioContentLength.coerceAtLeast(0L)
                v + a
            }
            DownloadMediaKind.VIDEO_MUXED -> job.videoContentLength.coerceAtLeast(0L)
            DownloadMediaKind.AUDIO_ONLY -> job.audioContentLength.coerceAtLeast(0L)
        }
        // Peak disk usage is 2x media size (sources + muxed output, or temp + Downloads copy) + safety margin.
        val requiredBytes = if (estimatedMediaBytes > 0L) {
            (estimatedMediaBytes * 2L) + DISK_SAFETY_MARGIN_BYTES
        } else {
            DISK_SAFETY_MARGIN_BYTES
        }
        if (!DownloadStorageHelper.hasEnoughDiskSpace(tempDir, requiredBytes)) {
            throw LowStorageException("Không đủ dung lượng bộ nhớ trống")
        }
    }

    @Throws(IOException::class)
    private fun downloadStreamToFile(
        job: DownloadJob,
        initialUrl: String,
        expectedLength: Long,
        targetItag: Int,
        isAudio: Boolean,
        destFile: File,
        cancelFlag: AtomicBoolean,
        onPercent: (Int) -> Unit
    ) {
        var currentUrl = initialUrl
        var totalLength = expectedLength
        var downloaded = 0L
        var urlRefreshedOnce = false

        FileOutputStream(destFile).use { output ->
            var singleStreamDone = false
            while (!singleStreamDone) {
                if (cancelFlag.get()) throw DownloadCancelledException()

                var chunkWritten = false
                var lastError: IOException? = null
                var attempt = 1

                while (attempt <= MAX_CHUNK_RETRIES) {
                    if (cancelFlag.get()) throw DownloadCancelledException()
                    var conn: HttpURLConnection? = null
                    var drainedCleanly = false
                    try {
                        val requestStart = downloaded
                        val requestEnd = DownloadRangeValidator.nextRangeEnd(
                            downloadedBytes = requestStart,
                            totalLength = totalLength,
                            chunkSizeBytes = CHUNK_SIZE_BYTES
                        )

                        conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = CONNECT_TIMEOUT_MS
                            readTimeout = READ_TIMEOUT_MS
                            instanceFollowRedirects = true
                            setRequestProperty("User-Agent", NewPipeHttpDownloader.USER_AGENT)
                            setRequestProperty("Accept", "*/*")
                            setRequestProperty("Range", "bytes=$requestStart-$requestEnd")
                        }
                        activeConnections[job.taskId] = conn

                        val code = conn.responseCode
                        if (code == HttpURLConnection.HTTP_OK) {
                            // Server ignored Range and returned the full stream from byte 0
                            if (downloaded > 0L) {
                                throw IOException("Máy chủ không hỗ trợ tiếp tục tải theo Range")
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
                            drainedCleanly = true
                            if (totalLength > 0L && downloaded < totalLength) {
                                // Clean TCP FIN mid-stream -> treat as truncated I/O and retry via Range
                                throw IOException("Kết nối đóng sớm khi tải luồng ($downloaded/$totalLength)")
                            }
                            chunkWritten = true
                            singleStreamDone = true
                            break
                        } else if (code == HttpURLConnection.HTTP_PARTIAL) {
                            val contentRangeHeader = conn.getHeaderField("Content-Range")
                            if (!contentRangeHeader.isNullOrBlank()) {
                                val rangeInfo = DownloadRangeValidator.validatePartialRange(
                                    header = contentRangeHeader,
                                    expectedStart = requestStart
                                ) ?: throw IOException("Content-Range không khớp vị trí yêu cầu: $contentRangeHeader")
                                if (rangeInfo.total > 0L) {
                                    totalLength = rangeInfo.total
                                }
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
                            drainedCleanly = true

                            if (bytesInThisChunk <= 0L) {
                                if (totalLength > 0L && downloaded < totalLength) {
                                    throw IOException("Phân đoạn tải rỗng khi chưa hoàn tất ($downloaded/$totalLength)")
                                }
                                chunkWritten = true
                                singleStreamDone = true
                                break
                            }

                            chunkWritten = true
                            if (totalLength > 0L && downloaded >= totalLength) {
                                singleStreamDone = true
                            }
                            break
                        } else if (code == 416 && downloaded > 0L) {
                            try { conn.errorStream?.close() } catch (_: Exception) {}
                            drainedCleanly = true
                            if (totalLength > 0L && downloaded < totalLength) {
                                throw IOException("HTTP 416 sớm trước khi đủ dung lượng ($downloaded/$totalLength)")
                            }
                            chunkWritten = true
                            singleStreamDone = true
                            break
                        } else {
                            try { conn.errorStream?.close() } catch (_: Exception) {}
                            throw HttpStatusException(code, "HTTP $code khi tải luồng media")
                        }
                    } catch (e: DownloadCancelledException) {
                        throw e
                    } catch (e: HttpStatusException) {
                        lastError = e
                        if (e.code == 403 && !urlRefreshedOnce && job.videoId.isNotBlank() && targetItag > 0) {
                            urlRefreshedOnce = true
                            val refreshed = VideoStreamExtractor.refreshStreamUrl(
                                videoId = job.videoId,
                                kind = job.kind,
                                targetItag = targetItag,
                                isAudio = isAudio
                            )
                            if (refreshed != null) {
                                currentUrl = refreshed.url
                                if (totalLength <= 0L && refreshed.contentLength > 0L) {
                                    totalLength = refreshed.contentLength
                                }
                                continue
                            }
                            throw e
                        }
                        if (e.code == 403 || e.code == 404 || e.code == 410) {
                            throw e
                        }
                        if (attempt < MAX_CHUNK_RETRIES) {
                            sleepBeforeRetry(attempt)
                        }
                        attempt++
                    } catch (e: IOException) {
                        if (cancelFlag.get()) throw DownloadCancelledException()
                        lastError = e
                        if (attempt < MAX_CHUNK_RETRIES) {
                            sleepBeforeRetry(attempt)
                        }
                        attempt++
                    } finally {
                        if (conn != null) {
                            activeConnections.remove(job.taskId, conn)
                            // Preserve HTTP/1.1 Keep-Alive pool on healthy drained responses;
                            // disconnect only on error/cancel/undrained connections.
                            if (!drainedCleanly) {
                                try { conn.disconnect() } catch (_: Exception) {}
                            }
                        }
                    }
                }

                if (!chunkWritten) {
                    throw lastError ?: IOException("Không thể tải luồng media sau $MAX_CHUNK_RETRIES lần thử")
                }
            }
            output.flush()
        }

        if (!DownloadRangeValidator.isTransferComplete(downloaded, totalLength)) {
            throw IOException("Luồng tải xuống không hoàn chỉnh ($downloaded/$totalLength)")
        }
    }

    private fun sleepBeforeRetry(attempt: Int) {
        try {
            Thread.sleep(500L * attempt)
        } catch (_: InterruptedException) {
            throw DownloadCancelledException()
        }
    }

    private fun acquireWakeLock() {
        synchronized(wakeLockGuard) {
            try {
                if (wakeLock == null) {
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                    wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiteTube:VideoDownload")?.apply {
                        setReferenceCounted(false)
                    }
                }
                wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to acquire download WakeLock: ${e.message}")
            }
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockGuard) {
            try {
                wakeLock?.let { wl ->
                    if (wl.isHeld) wl.release()
                }
            } catch (_: Exception) {}
        }
    }

    private fun disconnectAllActiveConnectionsAsync() {
        val snapshot = activeConnections.values.toList()
        activeConnections.clear()
        if (snapshot.isEmpty()) return
        cancelDisconnectExecutor.execute {
            for (conn in snapshot) {
                try { conn.disconnect() } catch (_: Exception) {}
            }
        }
    }

    private fun ensureForeground(notification: Notification): Boolean {
        return try {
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
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enter foreground for download: ${e.message}")
            false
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
            5000 + (job.taskId % 10000),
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
            RESULT_NOTIFICATION_BASE_ID + (job.taskId % 500),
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

    private fun cleanupOrphanTempDirs() {
        // When service starts fresh with 0 pending jobs, all files in dl_tmp are orphans from a killed run.
        deleteDirContents(File(noBackupFilesDir, "dl_tmp"))
        // One-time cleanup of legacy cacheDir/dl_tmp from previous app versions
        val legacyDir = File(cacheDir, "dl_tmp")
        if (legacyDir.exists()) {
            try { legacyDir.deleteRecursively() } catch (_: Exception) {}
        }
    }

    private fun deleteDirContents(dir: File) {
        if (!dir.exists()) return
        dir.listFiles()?.forEach { f ->
            safeDelete(f)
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
        disconnectAllActiveConnectionsAsync()
        workerExecutor.shutdownNow()
        cancelDisconnectExecutor.shutdown()
        releaseWakeLock()
        stopForegroundCompat()
        super.onDestroy()
    }
}
