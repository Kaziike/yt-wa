package com.kaz.litetube.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

object MediaMuxerHelper {

    private const val MIN_BUFFER_BYTES = 512 * 1024
    private const val MAX_BUFFER_BYTES = 4 * 1024 * 1024

    @Throws(IOException::class)
    fun mux(
        videoFile: File,
        audioFile: File,
        outputFile: File,
        isWebm: Boolean,
        isCancelled: () -> Boolean
    ) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false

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
            val muxVideoTrack = muxer.addTrack(videoFormat)
            val muxAudioTrack = muxer.addTrack(audioFormat)
            muxer.start()
            muxerStarted = true

            val bufferCapacity = maxOf(
                MIN_BUFFER_BYTES,
                readMaxInputSize(videoFormat),
                readMaxInputSize(audioFormat)
            ).coerceAtMost(MAX_BUFFER_BYTES)
            val buffer = ByteBuffer.allocateDirect(bufferCapacity)
            val bufferInfo = MediaCodec.BufferInfo()

            // Interleave video and audio samples chronologically to avoid WebmWriter RAM buffering & improve MP4 seeking
            interleaveSamples(
                videoExtractor = videoExtractor,
                audioExtractor = audioExtractor,
                muxer = muxer,
                muxVideoTrack = muxVideoTrack,
                muxAudioTrack = muxAudioTrack,
                buffer = buffer,
                bufferInfo = bufferInfo,
                isCancelled = isCancelled
            )
        } catch (e: Exception) {
            if (outputFile.exists()) {
                outputFile.delete()
            }
            if (e is IOException) throw e
            throw IOException("Lỗi ghép luồng video & âm thanh: ${e.message}", e)
        } finally {
            try { videoExtractor.release() } catch (_: Exception) {}
            try { audioExtractor.release() } catch (_: Exception) {}
            if (muxer != null) {
                if (muxerStarted) {
                    try { muxer.stop() } catch (_: Exception) {}
                }
                try { muxer.release() } catch (_: Exception) {}
            }
        }
    }

    private fun interleaveSamples(
        videoExtractor: MediaExtractor,
        audioExtractor: MediaExtractor,
        muxer: MediaMuxer,
        muxVideoTrack: Int,
        muxAudioTrack: Int,
        buffer: ByteBuffer,
        bufferInfo: MediaCodec.BufferInfo,
        isCancelled: () -> Boolean
    ) {
        var videoEos = false
        var audioEos = false
        var lastVideoPtsUs = -1L
        var lastAudioPtsUs = -1L
        var sampleCount = 0

        while (!videoEos || !audioEos) {
            if ((sampleCount and 63) == 0 && isCancelled()) {
                throw IOException("Đã hủy tác vụ ghép luồng")
            }

            val videoTime = if (!videoEos) videoExtractor.sampleTime else Long.MAX_VALUE
            val audioTime = if (!audioEos) audioExtractor.sampleTime else Long.MAX_VALUE

            if (!videoEos && videoTime < 0L) {
                videoEos = true
                continue
            }
            if (!audioEos && audioTime < 0L) {
                audioEos = true
                continue
            }
            if (videoEos && audioEos) break

            val pickVideo = !videoEos && (audioEos || videoTime <= audioTime)
            val extractor = if (pickVideo) videoExtractor else audioExtractor
            val muxTrack = if (pickVideo) muxVideoTrack else muxAudioTrack
            val lastPts = if (pickVideo) lastVideoPtsUs else lastAudioPtsUs

            buffer.clear()
            val sampleSize = extractor.readSampleData(buffer, 0)
            if (sampleSize < 0) {
                if (pickVideo) videoEos = true else audioEos = true
                continue
            }

            val rawPts = extractor.sampleTime
            val safePts = when {
                rawPts < 0L -> if (lastPts >= 0L) lastPts else 0L
                lastPts >= 0L && rawPts < lastPts -> lastPts
                else -> rawPts
            }
            if (pickVideo) lastVideoPtsUs = safePts else lastAudioPtsUs = safePts

            bufferInfo.offset = 0
            bufferInfo.size = sampleSize
            bufferInfo.presentationTimeUs = safePts
            bufferInfo.flags = mapExtractorFlags(extractor.sampleFlags)

            buffer.limit(sampleSize)
            muxer.writeSampleData(muxTrack, buffer, bufferInfo)
            extractor.advance()
            sampleCount++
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
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else {
                MIN_BUFFER_BYTES
            }
        } catch (_: Exception) {
            MIN_BUFFER_BYTES
        }
    }
}
