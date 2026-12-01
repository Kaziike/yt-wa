package com.kaz.litetube.download

import android.os.Build
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream
import java.util.Locale
import java.util.concurrent.Executors

object VideoStreamExtractor {

    class LiveStreamNotSupportedException : Exception("Live streams cannot be downloaded directly")
    class NoDownloadableStreamsException : Exception("No compatible streams found")

    private val VIDEO_ID_REGEX = Regex("^[a-zA-Z0-9_-]{6,32}$")
    private val executor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "LiteTube-Extractor").apply { isDaemon = true }
    }

    fun extractAsync(
        videoId: String,
        fallbackTitle: String = "",
        fallbackChannel: String = "",
        onResult: (Result<ExtractedVideoInfo>) -> Unit
    ) {
        val cleanId = videoId.trim()
        if (!VIDEO_ID_REGEX.matches(cleanId)) {
            onResult(Result.failure(IllegalArgumentException("Invalid videoId")))
            return
        }

        executor.execute {
            val outcome = runCatching {
                extractBlocking(cleanId, fallbackTitle, fallbackChannel)
            }
            onResult(outcome)
        }
    }

    fun extractBlocking(
        videoId: String,
        fallbackTitle: String = "",
        fallbackChannel: String = ""
    ): ExtractedVideoInfo {
        NewPipeHttpDownloader.ensureInitialized()

        val watchUrl = "https://www.youtube.com/watch?v=$videoId"
        val streamInfo = StreamInfo.getInfo(ServiceList.YouTube, watchUrl)

        if (streamInfo.streamType == StreamType.LIVE_STREAM ||
            streamInfo.streamType == StreamType.AUDIO_LIVE_STREAM
        ) {
            throw LiveStreamNotSupportedException()
        }

        val durationSec = streamInfo.duration.coerceAtLeast(0L)
        val title = streamInfo.name?.trim().orEmpty().ifEmpty { fallbackTitle.ifEmpty { "LiteTube Video" } }
        val channel = streamInfo.uploaderName?.trim().orEmpty().ifEmpty { fallbackChannel }

        val validAudioStreams = streamInfo.audioStreams
            .orEmpty()
            .filter { isDirectHttpStream(it.isUrl, it.deliveryMethod, it.content) }

        val bestM4aAudio = selectBestAudio(validAudioStreams, setOf(MediaFormat.M4A))
        val bestWebmAudio = selectBestAudio(
            validAudioStreams,
            setOf(MediaFormat.WEBMA_OPUS, MediaFormat.WEBMA, MediaFormat.OPUS)
        )

        val videoCandidates = mutableListOf<DownloadOption>()

        // 1. Progressive muxed MP4 streams (instant direct download, no muxing needed)
        for (stream in streamInfo.videoStreams.orEmpty()) {
            if (!isDirectHttpStream(stream.isUrl, stream.deliveryMethod, stream.content)) continue
            if (stream.format != MediaFormat.MPEG_4) continue
            val height = resolveHeight(stream)
            if (height <= 0) continue
            val fps = stream.fps.coerceAtLeast(0)
            val contentLength = stream.itagItem?.contentLength ?: -1L
            val (estBytes, approx) = DownloadFormatUtils.estimateStreamBytes(contentLength, stream.bitrate, durationSec)
            val qualityLabel = buildVideoQualityLabel(height, fps)
            val detailParts = buildList {
                add("MP4")
                if (fps >= 50) add("${fps}fps")
                DownloadFormatUtils.formatBytes(estBytes, approx).takeIf { it.isNotEmpty() }?.let { add(it) }
            }
            videoCandidates.add(
                DownloadOption(
                    id = "muxed_${stream.itag}_${height}_${fps}",
                    kind = DownloadMediaKind.VIDEO_MUXED,
                    qualityLabel = qualityLabel,
                    containerLabel = "MP4",
                    detailLabel = detailParts.joinToString(" • "),
                    height = height,
                    fps = fps,
                    bitrate = stream.bitrate,
                    estimatedBytes = estBytes,
                    videoUrl = stream.content,
                    audioUrl = null,
                    videoContentLength = contentLength,
                    audioContentLength = -1L,
                    mimeType = "video/mp4",
                    fileExtension = "mp4"
                )
            )
        }

        // 2. Adaptive video-only streams paired with compatible audio for local MediaMuxer muxing
        for (stream in streamInfo.videoOnlyStreams.orEmpty()) {
            if (!isDirectHttpStream(stream.isUrl, stream.deliveryMethod, stream.content)) continue
            val height = resolveHeight(stream)
            if (height <= 0) continue
            val fps = stream.fps.coerceAtLeast(0)
            val codecLower = (stream.codec ?: stream.itagItem?.codec ?: "").lowercase(Locale.ROOT)
            val format = stream.format

            val mp4CodecSupported = when {
                codecLower.isEmpty() || codecLower.startsWith("avc") || codecLower.startsWith("mp4v") -> true
                codecLower.startsWith("hev") || codecLower.startsWith("hvc") -> true
                codecLower.startsWith("av01") -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                else -> false
            }

            val webmMuxSupported = bestWebmAudio != null &&
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
                    (bestWebmAudio.format != MediaFormat.WEBMA_OPUS &&
                        bestWebmAudio.format != MediaFormat.OPUS &&
                        !(bestWebmAudio.codec ?: "").contains("opus", ignoreCase = true)))

            val pairedOption = when {
                // Universal H.264 MP4 + M4A AAC (supported on Android 8..14); AV1 MP4 only on Android 14+ (API 34)
                format == MediaFormat.MPEG_4 && bestM4aAudio != null && mp4CodecSupported -> {
                    // Strongly prefer H.264 (avc1) over HEVC/AV1 for universal Android hardware compatibility
                    val codecBonus = if (codecLower.startsWith("avc")) 1_000_000 else 0
                    buildAdaptiveVideoOption(
                        stream = stream,
                        audio = bestM4aAudio,
                        height = height,
                        fps = fps,
                        durationSec = durationSec,
                        containerLabel = "MP4",
                        mimeType = "video/mp4",
                        fileExtension = "mp4",
                        rankingBitrate = stream.bitrate + codecBonus
                    )
                }
                // WebM VP9 + Opus (Android 10+ API 29+ MediaMuxer Opus support; great for 1440p / 4K)
                format == MediaFormat.WEBM && webmMuxSupported &&
                    (codecLower.isEmpty() || codecLower.startsWith("vp")) -> {
                    buildAdaptiveVideoOption(
                        stream = stream,
                        audio = bestWebmAudio!!,
                        height = height,
                        fps = fps,
                        durationSec = durationSec,
                        containerLabel = "WebM",
                        mimeType = "video/webm",
                        fileExtension = "webm",
                        rankingBitrate = stream.bitrate
                    )
                }
                else -> null
            }
            if (pairedOption != null) {
                videoCandidates.add(pairedOption)
            }
        }

        val sortedVideos = DownloadFormatUtils.deduplicateAndSortVideoOptions(videoCandidates)

        // 3. Audio-only download options
        val audioOptions = mutableListOf<DownloadOption>()
        bestM4aAudio?.let { audio ->
            audioOptions.add(buildAudioOption(audio, durationSec, "M4A", "audio/mp4", "m4a"))
        }
        if (bestWebmAudio != null && (bestM4aAudio == null || bestWebmAudio.averageBitrate > bestM4aAudio.averageBitrate)) {
            audioOptions.add(buildAudioOption(bestWebmAudio, durationSec, "WebM", "audio/webm", "webm"))
        }

        val allOptions = sortedVideos + audioOptions
        if (allOptions.isEmpty()) {
            throw NoDownloadableStreamsException()
        }

        return ExtractedVideoInfo(
            videoId = videoId,
            title = title,
            channel = channel,
            durationSec = durationSec,
            options = allOptions
        )
    }

    private fun buildAdaptiveVideoOption(
        stream: VideoStream,
        audio: AudioStream,
        height: Int,
        fps: Int,
        durationSec: Long,
        containerLabel: String,
        mimeType: String,
        fileExtension: String,
        rankingBitrate: Int
    ): DownloadOption {
        val vLen = stream.itagItem?.contentLength ?: -1L
        val aLen = audio.itagItem?.contentLength ?: -1L
        val (vBytes, vApprox) = DownloadFormatUtils.estimateStreamBytes(vLen, stream.bitrate, durationSec)
        val (aBytes, aApprox) = DownloadFormatUtils.estimateStreamBytes(aLen, audio.bitrate, durationSec)
        val totalBytes = when {
            vBytes > 0L && aBytes > 0L -> vBytes + aBytes
            vBytes > 0L -> vBytes
            else -> -1L
        }
        val approx = vApprox || aApprox
        val qualityLabel = buildVideoQualityLabel(height, fps)
        val detailParts = buildList {
            add(containerLabel)
            if (fps >= 50) add("${fps}fps")
            DownloadFormatUtils.formatBytes(totalBytes, approx).takeIf { it.isNotEmpty() }?.let { add(it) }
        }
        return DownloadOption(
            id = "adaptive_${stream.itag}_${audio.itag}_${height}_${fps}",
            kind = DownloadMediaKind.VIDEO_ADAPTIVE,
            qualityLabel = qualityLabel,
            containerLabel = containerLabel,
            detailLabel = detailParts.joinToString(" • "),
            height = height,
            fps = fps,
            bitrate = rankingBitrate,
            estimatedBytes = totalBytes,
            videoUrl = stream.content,
            audioUrl = audio.content,
            videoContentLength = vLen,
            audioContentLength = aLen,
            mimeType = mimeType,
            fileExtension = fileExtension
        )
    }

    private fun buildAudioOption(
        audio: AudioStream,
        durationSec: Long,
        containerLabel: String,
        mimeType: String,
        fileExtension: String
    ): DownloadOption {
        val aLen = audio.itagItem?.contentLength ?: -1L
        val kbps = when {
            audio.averageBitrate > 0 -> audio.averageBitrate
            audio.bitrate > 0 -> audio.bitrate / 1000
            else -> 128
        }
        val effectiveBitrateBps = if (audio.bitrate > 0) audio.bitrate else kbps * 1000
        val (estBytes, approx) = DownloadFormatUtils.estimateStreamBytes(aLen, effectiveBitrateBps, durationSec)
        val qualityLabel = "${kbps} kbps"
        val detailParts = buildList {
            add("Âm thanh $containerLabel")
            DownloadFormatUtils.formatBytes(estBytes, approx).takeIf { it.isNotEmpty() }?.let { add(it) }
        }
        return DownloadOption(
            id = "audio_${audio.itag}_$fileExtension",
            kind = DownloadMediaKind.AUDIO_ONLY,
            qualityLabel = qualityLabel,
            containerLabel = containerLabel,
            detailLabel = detailParts.joinToString(" • "),
            height = 0,
            fps = 0,
            bitrate = effectiveBitrateBps,
            estimatedBytes = estBytes,
            videoUrl = null,
            audioUrl = audio.content,
            videoContentLength = -1L,
            audioContentLength = aLen,
            mimeType = mimeType,
            fileExtension = fileExtension
        )
    }

    private fun selectBestAudio(streams: List<AudioStream>, formats: Set<MediaFormat>): AudioStream? {
        val matching = streams.filter { it.format in formats }
        if (matching.isEmpty()) return null
        val preferredTrack = matching.filter {
            it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL
        }.ifEmpty { matching }
        return preferredTrack.maxByOrNull { maxOf(it.averageBitrate * 1000, it.bitrate) }
    }

    private fun isDirectHttpStream(isUrl: Boolean, deliveryMethod: DeliveryMethod?, content: String?): Boolean {
        if (!isUrl || content.isNullOrBlank()) return false
        if (deliveryMethod != DeliveryMethod.PROGRESSIVE_HTTP) return false
        return content.startsWith("https://", ignoreCase = true) ||
            content.startsWith("http://", ignoreCase = true)
    }

    private fun resolveHeight(stream: VideoStream): Int {
        if (stream.height > 0) return stream.height
        val digits = Regex("(\\d{3,4})p").find(stream.getResolution())?.groupValues?.getOrNull(1)
        return digits?.toIntOrNull() ?: 0
    }

    private fun buildVideoQualityLabel(height: Int, fps: Int): String {
        val base = when {
            height >= 2160 -> "2160p (4K)"
            height >= 1440 -> "1440p (2K)"
            else -> "${height}p"
        }
        return if (fps >= 50) "$base ${fps}fps" else base
    }
}
