package com.kaz.litetube.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

object MediaMuxerHelper {

    private const val MIN_BUFFER_BYTES = 512 * 1024
    private const val INITIAL_MAX_BUFFER_BYTES = 4 * 1024 * 1024
    private const val HARD_MAX_BUFFER_BYTES = 16 * 1024 * 1024

    @Throws(IOException::class)
    fun mux(
        videoFile: File,
        audioFile: File,
        outputFile: File,
        isWebm: Boolean,
        isCancelled: () -> Boolean,
        onProgress: ((Int) -> Unit)? = null
    ) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var muxerStopped = false
        var succeeded = false

        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            val videoSrcIndex = findTrackIndex(videoExtractor, "video/")
                ?: throw IOException("Không tìm thấy track hình ảnh trong luồng video")
            val audioSrcIndex = findTrackIndex(audioExtractor, "audio/")
                ?: throw IOException("Không tìm thấy track âm thanh trong luồng audio")

            videoExtractor.selectTrack(videoSrcIndex)
            audioExtractor.selectTrack(audioSrcIndex)

            val videoFormat = videoExtractor.getTrackFormat(videoSrcIndex)
            val audioFormat = audioExtractor.getTrackFormat(audioSrcIndex)

            val outputFormat = if (isWebm) {
                MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
            } else {
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            }

            muxer = MediaMuxer(outputFile.absolutePath, outputFormat)
            val rotation = readRotationDegrees(videoFormat)
            if (rotation != null) {
                try {
                    muxer.setOrientationHint(rotation)
                } catch (_: Exception) {}
            }

            val muxVideoTrack = muxer.addTrack(videoFormat)
            val muxAudioTrack = muxer.addTrack(audioFormat)
            muxer.start()
            muxerStarted = true

            val initialCapacity = maxOf(
                MIN_BUFFER_BYTES,
                readMaxInputSize(videoFormat),
                readMaxInputSize(audioFormat),
                estimateInitialVideoBuffer(videoFormat)
            ).coerceAtMost(INITIAL_MAX_BUFFER_BYTES)

            val totalDurationUs = maxOf(
                readDurationUs(videoFormat),
                readDurationUs(audioFormat)
            )

            interleaveSamples(
                videoExtractor = videoExtractor,
                audioExtractor = audioExtractor,
                muxer = muxer,
                muxVideoTrack = muxVideoTrack,
                muxAudioTrack = muxAudioTrack,
                initialBufferCapacity = initialCapacity,
                isWebm = isWebm,
                totalDurationUs = totalDurationUs,
                isCancelled = isCancelled,
                onProgress = onProgress
            )

            // Finalize container (writes MP4 moov / WebM Cues). Never swallow stop() errors!
            // Do NOT send a 0-byte BUFFER_FLAG_END_OF_STREAM sample: Android 8-10 OEM Stagefright
            // builds reject 0-byte writes with IllegalArgumentException.
            muxer.stop()
            muxerStopped = true

            if (!outputFile.exists() || outputFile.length() <= 0L) {
                throw IOException("Tệp sau khi ghép luồng bị rỗng")
            }
            succeeded = true
        } catch (e: Exception) {
            if (e is IOException) throw e
            throw IOException("Lỗi ghép luồng video & âm thanh: ${e.message}", e)
        } finally {
            try { videoExtractor.release() } catch (_: Exception) {}
            try { audioExtractor.release() } catch (_: Exception) {}
            if (muxer != null) {
                if (muxerStarted && !muxerStopped) {
                    // Best-effort clean release without masking the primary error
                    try { muxer.release() } catch (_: Exception) {}
                } else {
                    try { muxer.release() } catch (_: Exception) {}
                }
            }
            // Delete partial/corrupt output ONLY AFTER native muxer FD is closed by release()
            if (!succeeded && outputFile.exists()) {
                try { outputFile.delete() } catch (_: Exception) {}
            }
        }
    }

    private fun interleaveSamples(
        videoExtractor: MediaExtractor,
        audioExtractor: MediaExtractor,
        muxer: MediaMuxer,
        muxVideoTrack: Int,
        muxAudioTrack: Int,
        initialBufferCapacity: Int,
        isWebm: Boolean,
        totalDurationUs: Long,
        isCancelled: () -> Boolean,
        onProgress: ((Int) -> Unit)?
    ) {
        val normalizer = MuxTimestampNormalizer(isWebm = isWebm)
        var videoEos = videoExtractor.sampleTrackIndex < 0
        var audioEos = audioExtractor.sampleTrackIndex < 0

        val initialVideoPts = if (!videoEos) videoExtractor.sampleTime else null
        val initialAudioPts = if (!audioEos) audioExtractor.sampleTime else null
        normalizer.initSharedShift(initialVideoPts, initialAudioPts)

        var buffer = ByteBuffer.allocateDirect(initialBufferCapacity)
        val bufferInfo = MediaCodec.BufferInfo()
        var videoSamplesWritten = 0
        var audioSamplesWritten = 0
        var sampleCount = 0
        var lastReportedPercent = -1

        while (!videoEos || !audioEos) {
            if ((sampleCount and 63) == 0 && isCancelled()) {
                throw IOException("Đã hủy tác vụ ghép luồng")
            }

            if (!videoEos && videoExtractor.sampleTrackIndex < 0) {
                videoEos = true
            }
            if (!audioEos && audioExtractor.sampleTrackIndex < 0) {
                audioEos = true
            }
            if (videoEos && audioEos) break

            val videoRawPts = if (!videoEos) videoExtractor.sampleTime else Long.MAX_VALUE
            val audioRawPts = if (!audioEos) audioExtractor.sampleTime else Long.MAX_VALUE

            val pickVideo = normalizer.shouldPickVideo(
                videoEos = videoEos,
                audioEos = audioEos,
                nextVideoRawPtsUs = videoRawPts,
                nextAudioRawPtsUs = audioRawPts
            )

            val extractor = if (pickVideo) videoExtractor else audioExtractor
            val muxTrack = if (pickVideo) muxVideoTrack else muxAudioTrack

            val readResult = readSampleWithDynamicBuffer(extractor, buffer)
            buffer = readResult.first
            val sampleSize = readResult.second
            if (sampleSize < 0) {
                if (pickVideo) videoEos = true else audioEos = true
                continue
            }

            val rawPts = extractor.sampleTime
            val safePts = if (pickVideo) {
                normalizer.normalizeVideoPts(rawPts)
            } else {
                normalizer.normalizeAudioPts(rawPts)
            }

            bufferInfo.offset = 0
            bufferInfo.size = sampleSize
            bufferInfo.presentationTimeUs = safePts
            bufferInfo.flags = mapExtractorFlags(extractor.sampleFlags)

            buffer.position(0)
            buffer.limit(sampleSize)
            muxer.writeSampleData(muxTrack, buffer, bufferInfo)

            if (pickVideo) videoSamplesWritten++ else audioSamplesWritten++
            sampleCount++

            if (onProgress != null && totalDurationUs > 0L && (sampleCount and 255) == 0) {
                val pct = normalizer.currentProgressPercent(totalDurationUs)
                if (pct > lastReportedPercent) {
                    lastReportedPercent = pct
                    onProgress(pct)
                }
            }

            if (!extractor.advance()) {
                if (pickVideo) videoEos = true else audioEos = true
            }
        }

        if (videoSamplesWritten <= 0 || audioSamplesWritten <= 0) {
            throw IOException("Luồng video hoặc âm thanh không có dữ liệu hợp lệ để ghép")
        }
        onProgress?.invoke(100)
    }

    private fun readSampleWithDynamicBuffer(
        extractor: MediaExtractor,
        currentBuffer: ByteBuffer
    ): Pair<ByteBuffer, Int> {
        var buf = currentBuffer

        // On API 28+, query exact sample size upfront to avoid throwing on large 1080p60/4K keyframes
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val needed = extractor.sampleSize
            if (needed > buf.capacity().toLong()) {
                if (needed > HARD_MAX_BUFFER_BYTES.toLong()) {
                    throw IOException("Khung hình vượt giới hạn bộ nhớ cho phép ($needed bytes)")
                }
                val newCap = maxOf(needed.toInt(), buf.capacity() * 2)
                    .coerceAtMost(HARD_MAX_BUFFER_BYTES)
                buf = ByteBuffer.allocateDirect(newCap)
            }
        }

        // Retry loop handles API 26-27 (and API 28+ streams where sampleSize returns -1)
        while (true) {
            buf.clear()
            try {
                val sampleSize = extractor.readSampleData(buf, 0)
                return buf to sampleSize
            } catch (e: IllegalArgumentException) {
                if (buf.capacity() >= HARD_MAX_BUFFER_BYTES) {
                    throw IOException("Bộ đệm ghép luồng không đủ cho khung hình hiện tại", e)
                }
                val doubled = (buf.capacity() * 2).coerceAtMost(HARD_MAX_BUFFER_BYTES)
                buf = ByteBuffer.allocateDirect(doubled)
            }
        }
    }

    private fun mapExtractorFlags(sampleFlags: Int): Int {
        var codecFlags = 0
        if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
        }
        return codecFlags
    }

    private fun findTrackIndex(extractor: MediaExtractor, mimePrefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return null
    }

    private fun readMaxInputSize(format: MediaFormat): Int {
        return try {
            if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(MIN_BUFFER_BYTES)
            } else {
                MIN_BUFFER_BYTES
            }
        } catch (_: Exception) {
            MIN_BUFFER_BYTES
        }
    }

    private fun estimateInitialVideoBuffer(format: MediaFormat): Int {
        return try {
            val w = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
            val h = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
            val pixels = w.toLong() * h.toLong()
            when {
                pixels >= 3840L * 2160L -> 2 * 1024 * 1024
                pixels >= 1920L * 1080L -> 1024 * 1024
                else -> MIN_BUFFER_BYTES
            }
        } catch (_: Exception) {
            MIN_BUFFER_BYTES
        }
    }

    private fun readRotationDegrees(format: MediaFormat): Int? {
        return try {
            if (!format.containsKey(MediaFormat.KEY_ROTATION)) return null
            val deg = format.getInteger(MediaFormat.KEY_ROTATION)
            when (deg) {
                0, 90, 180, 270 -> deg
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readDurationUs(format: MediaFormat): Long {
        return try {
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(0L)
            } else {
                0L
            }
        } catch (_: Exception) {
            0L
        }
    }
}
