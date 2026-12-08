package com.kaz.litetube.download

import android.media.MediaCodecInfo
import android.media.MediaCodecList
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
import java.util.concurrent.Future

object VideoStreamExtractor {

    class LiveStreamNotSupportedException : Exception("Live streams cannot be downloaded directly")
    class NoDownloadableStreamsException : Exception("No compatible streams found")

    data class RefreshedStream(
        val url: String,
        val contentLength: Long
    )

    private val VIDEO_ID_REGEX = Regex("^[a-zA-Z0-9_-]{6,32}$")
    private val RESOLUTION_FPS_REGEX = Regex("\\d{3,4}p(\\d{2,3})", RegexOption.IGNORE_CASE)

    // Well-known YouTube 60fps adaptive video itags (fallback when extractor reports fps <= 0)
    private val KNOWN_HIGH_FPS_ITAGS = setOf(
        298, 299, 302, 303, 308, 315,
        330, 331, 332, 333, 334, 335, 336, 337,
        398, 399, 400, 401, 571
    )

    // Known YouTube 5.1 / surround / Dolby audio itags that break MediaMuxer or budget phone speakers
    private val SURROUND_AUDIO_ITAGS = setOf(256, 258, 327, 328, 380)

    private val executor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "LiteTube-Extractor").apply { isDaemon = true }
    }

    private data class HwCodecProbe(
        val hwAv1MaxHeight: Int,
        val hwHevcMaxHeight: Int,
        val hwVp9MaxHeight: Int
    ) {
        fun supportsHwAv1(height: Int): Boolean = hwAv1MaxHeight >= height && hwAv1MaxHeight > 0
        fun supportsHwHevc(height: Int): Boolean = hwHevcMaxHeight >= height && hwHevcMaxHeight > 0
        fun supportsHwVp9(height: Int): Boolean = hwVp9MaxHeight >= height && hwVp9MaxHeight > 0
    }

    private val hwProbe: HwCodecProbe by lazy { probeHardwareDecoders() }

    fun extractAsync(
        videoId: String,
        fallbackTitle: String = "",
        fallbackChannel: String = "",
        onResult: (Result<ExtractedVideoInfo>) -> Unit
    ): Future<*>? {
        val cleanId = videoId.trim()
        if (!VIDEO_ID_REGEX.matches(cleanId)) {
            onResult(Result.failure(IllegalArgumentException("Invalid videoId")))
            return null
        }

        return executor.submit {
            val outcome = runCatching {
                extractBlocking(cleanId, fallbackTitle, fallbackChannel)
            }
            if (!Thread.currentThread().isInterrupted) {
                onResult(outcome)
            }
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
            val fps = resolveFps(stream)
            val contentLength = stream.itagItem?.contentLength ?: -1L
            val (estBytes, approx) = DownloadFormatUtils.estimateStreamBytes(contentLength, stream.bitrate, durationSec)
            val qualityLabel = buildVideoQualityLabel(height, fps)
            val detailParts = buildList {
                add("MP4 (H.264)")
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
                    fileExtension = "mp4",
                    videoId = videoId,
                    videoItag = stream.itag,
                    audioItag = -1,
                    codecRank = CodecPreferenceRank.RANK_MUXED_MP4
                )
            )
        }

        val probe = hwProbe

        // 2. Adaptive video-only streams paired with compatible audio for local MediaMuxer muxing
        for (stream in streamInfo.videoOnlyStreams.orEmpty()) {
            if (!isDirectHttpStream(stream.isUrl, stream.deliveryMethod, stream.content)) continue
            val height = resolveHeight(stream)
            if (height <= 0) continue
            val fps = resolveFps(stream)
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
                // MP4 + M4A AAC (H.264 always prioritized; HEVC/AV1 ranked by actual HW decoder capability)
                format == MediaFormat.MPEG_4 && bestM4aAudio != null && mp4CodecSupported -> {
                    val rank = computeCodecRank(
                        mimeType = "video/mp4",
                        codecLower = codecLower,
                        hasHwAv1 = probe.supportsHwAv1(height),
                        hasHwHevc = probe.supportsHwHevc(height),
                        hasHwVp9 = probe.supportsHwVp9(height)
                    )
                    buildAdaptiveVideoOption(
                        videoId = videoId,
                        stream = stream,
                        audio = bestM4aAudio,
                        height = height,
                        fps = fps,
                        durationSec = durationSec,
                        containerLabel = "MP4",
                        codecDisplayLabel = formatCodecDisplayLabel("MP4", codecLower),
                        mimeType = "video/mp4",
                        fileExtension = "mp4",
                        codecRank = rank
                    )
                }
                // WebM VP9 + Opus (Android 10+ API 29+ MediaMuxer Opus support; great for 1440p / 4K)
                format == MediaFormat.WEBM && webmMuxSupported &&
                    (codecLower.isEmpty() || codecLower.startsWith("vp")) -> {
                    val rank = computeCodecRank(
                        mimeType = "video/webm",
                        codecLower = codecLower,
                        hasHwAv1 = probe.supportsHwAv1(height),
                        hasHwHevc = probe.supportsHwHevc(height),
                        hasHwVp9 = probe.supportsHwVp9(height)
                    )
                    buildAdaptiveVideoOption(
                        videoId = videoId,
                        stream = stream,
                        audio = bestWebmAudio!!,
                        height = height,
                        fps = fps,
                        durationSec = durationSec,
                        containerLabel = "WebM",
                        codecDisplayLabel = formatCodecDisplayLabel("WebM", codecLower),
                        mimeType = "video/webm",
                        fileExtension = "webm",
                        codecRank = rank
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
            audioOptions.add(buildAudioOption(videoId, audio, durationSec, "M4A", "audio/mp4", "m4a"))
        }
        if (bestWebmAudio != null && (bestM4aAudio == null || bestWebmAudio.averageBitrate > bestM4aAudio.averageBitrate)) {
            audioOptions.add(buildAudioOption(videoId, bestWebmAudio, durationSec, "WebM", "audio/webm", "webm"))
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

    /**
     * Re-extracts a fresh signed stream URL for an exact [targetItag] after an HTTP 403 expiry
     * during a long or queued download. Never substitutes a different itag so byte-offset resume
     * remains bit-exact.
     */
    fun refreshStreamUrl(
        videoId: String,
        kind: DownloadMediaKind,
        targetItag: Int,
        isAudio: Boolean
    ): RefreshedStream? {
        val cleanId = videoId.trim()
        if (!VIDEO_ID_REGEX.matches(cleanId) || targetItag <= 0) return null

        return try {
            NewPipeHttpDownloader.ensureInitialized()
            val watchUrl = "https://www.youtube.com/watch?v=$cleanId"
            val streamInfo = StreamInfo.getInfo(ServiceList.YouTube, watchUrl)

            if (isAudio || kind == DownloadMediaKind.AUDIO_ONLY) {
                val match = streamInfo.audioStreams.orEmpty().firstOrNull {
                    it.itag == targetItag && isDirectHttpStream(it.isUrl, it.deliveryMethod, it.content)
                } ?: return null
                RefreshedStream(
                    url = match.content,
                    contentLength = match.itagItem?.contentLength ?: -1L
                )
            } else if (kind == DownloadMediaKind.VIDEO_MUXED) {
                val match = streamInfo.videoStreams.orEmpty().firstOrNull {
                    it.itag == targetItag && isDirectHttpStream(it.isUrl, it.deliveryMethod, it.content)
                } ?: return null
                RefreshedStream(
                    url = match.content,
                    contentLength = match.itagItem?.contentLength ?: -1L
                )
            } else {
                val match = streamInfo.videoOnlyStreams.orEmpty().firstOrNull {
                    it.itag == targetItag && isDirectHttpStream(it.isUrl, it.deliveryMethod, it.content)
                } ?: return null
                RefreshedStream(
                    url = match.content,
                    contentLength = match.itagItem?.contentLength ?: -1L
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun computeCodecRank(
        mimeType: String,
        codecLower: String,
        hasHwAv1: Boolean,
        hasHwHevc: Boolean,
        hasHwVp9: Boolean
    ): Int {
        return when {
            mimeType == "video/mp4" -> when {
                codecLower.isEmpty() || codecLower.startsWith("avc") || codecLower.startsWith("mp4v") ->
                    CodecPreferenceRank.RANK_H264_MP4
                codecLower.startsWith("hev") || codecLower.startsWith("hvc") ->
                    if (hasHwHevc) CodecPreferenceRank.RANK_HW_HEVC_MP4 else CodecPreferenceRank.RANK_SW_HEVC_MP4
                codecLower.startsWith("av01") ->
                    if (hasHwAv1) CodecPreferenceRank.RANK_HW_AV1_MP4 else CodecPreferenceRank.RANK_SW_AV1_MP4
                else -> CodecPreferenceRank.RANK_OTHER
            }
            mimeType == "video/webm" -> {
                if (hasHwVp9) CodecPreferenceRank.RANK_HW_VP9_WEBM else CodecPreferenceRank.RANK_SW_VP9_WEBM
            }
            else -> CodecPreferenceRank.RANK_OTHER
        }
    }

    internal fun resolveFpsValue(
        streamFps: Int,
        itagFps: Int,
        resolutionLabel: String?,
        itag: Int = -1
    ): Int {
        if (streamFps > 0) return streamFps
        if (itagFps > 0) return itagFps
        if (!resolutionLabel.isNullOrBlank()) {
            val parsed = RESOLUTION_FPS_REGEX.find(resolutionLabel)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (parsed != null && parsed > 0) return parsed
        }
        if (itag in KNOWN_HIGH_FPS_ITAGS) return 60
        return 0
    }

    internal fun isIncompatibleAudioCodec(codecLower: String): Boolean {
        return codecLower.startsWith("ec-3") ||
            codecLower.startsWith("ac-3") ||
            codecLower.startsWith("ac-4") ||
            codecLower.startsWith("dtsc") ||
            codecLower.startsWith("mp4a.a5") ||
            codecLower.startsWith("mp4a.a6")
    }

    internal fun isSurroundAudioItag(itag: Int): Boolean = itag in SURROUND_AUDIO_ITAGS

    internal fun isSoftwareCodecName(codecName: String): Boolean {
        val lower = codecName.lowercase(Locale.ROOT)
        return lower.startsWith("omx.google.") ||
            lower.startsWith("c2.android.") ||
            lower.startsWith("omx.ffmpeg.") ||
            lower.contains(".sw.") ||
            lower.contains("software")
    }

    private fun probeHardwareDecoders(): HwCodecProbe {
        return try {
            val codecInfos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            HwCodecProbe(
                hwAv1MaxHeight = findMaxHardwareHeight(codecInfos, "video/av01"),
                hwHevcMaxHeight = findMaxHardwareHeight(codecInfos, "video/hevc"),
                hwVp9MaxHeight = findMaxHardwareHeight(codecInfos, "video/x-vnd.on2.vp9")
            )
        } catch (_: Exception) {
            // Safe conservative fallback (prefer H.264 / VP9, never blindly force SW AV1)
            HwCodecProbe(hwAv1MaxHeight = 0, hwHevcMaxHeight = 0, hwVp9MaxHeight = 0)
        }
    }

    private fun findMaxHardwareHeight(codecInfos: Array<MediaCodecInfo>, targetMime: String): Int {
        var maxHeight = 0
        for (info in codecInfos) {
            if (info.isEncoder) continue
            val isHardware = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated && !info.isSoftwareOnly
            } else {
                !isSoftwareCodecName(info.name)
            }
            if (!isHardware) continue

            val matchesMime = info.supportedTypes.any { it.equals(targetMime, ignoreCase = true) }
            if (!matchesMime) continue

            val upperHeight = try {
                info.getCapabilitiesForType(targetMime)?.videoCapabilities?.supportedHeights?.upper ?: 1080
            } catch (_: Exception) {
                1080
            }
            if (upperHeight > maxHeight) {
                maxHeight = upperHeight
            }
        }
        return maxHeight
    }

    private fun formatCodecDisplayLabel(containerLabel: String, codecLower: String): String {
        val shortCodec = when {
            codecLower.startsWith("avc") || codecLower.startsWith("mp4v") -> "H.264"
            codecLower.startsWith("hev") || codecLower.startsWith("hvc") -> "HEVC"
            codecLower.startsWith("av01") -> "AV1"
            codecLower.startsWith("vp09") || codecLower.startsWith("vp9") -> "VP9"
            codecLower.startsWith("vp08") || codecLower.startsWith("vp8") -> "VP8"
            else -> ""
        }
        return if (shortCodec.isNotEmpty()) "$containerLabel ($shortCodec)" else containerLabel
    }

    private fun buildAdaptiveVideoOption(
        videoId: String,
        stream: VideoStream,
        audio: AudioStream,
        height: Int,
        fps: Int,
        durationSec: Long,
        containerLabel: String,
        codecDisplayLabel: String,
        mimeType: String,
        fileExtension: String,
        codecRank: Int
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
            add(codecDisplayLabel)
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
            bitrate = stream.bitrate,
            estimatedBytes = totalBytes,
            videoUrl = stream.content,
            audioUrl = audio.content,
            videoContentLength = vLen,
            audioContentLength = aLen,
            mimeType = mimeType,
            fileExtension = fileExtension,
            videoId = videoId,
            videoItag = stream.itag,
            audioItag = audio.itag,
            codecRank = codecRank
        )
    }

    private fun buildAudioOption(
        videoId: String,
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
            fileExtension = fileExtension,
            videoId = videoId,
            videoItag = -1,
            audioItag = audio.itag,
            codecRank = 0
        )
    }

    private fun selectBestAudio(streams: List<AudioStream>, formats: Set<MediaFormat>): AudioStream? {
        val matching = streams.filter { stream ->
            if (stream.format !in formats) return@filter false
            val codecLower = (stream.codec ?: stream.itagItem?.codec ?: "").lowercase(Locale.ROOT)
            !isIncompatibleAudioCodec(codecLower)
        }
        if (matching.isEmpty()) return null

        val preferredTrack = matching.filter {
            it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL
        }.ifEmpty { matching }

        // Prefer standard stereo streams over 5.1 surround streams (itag 256/258/327/328/380)
        // for universal MediaMuxer & mobile hardware player compatibility.
        val stereoPreferred = preferredTrack.filter {
            !isSurroundAudioItag(it.itag)
        }.ifEmpty { preferredTrack }

        return stereoPreferred.maxByOrNull { maxOf(it.averageBitrate * 1000, it.bitrate) }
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

    private fun resolveFps(stream: VideoStream): Int {
        return resolveFpsValue(
            streamFps = stream.fps,
            itagFps = stream.itagItem?.fps ?: -1,
            resolutionLabel = stream.getResolution(),
            itag = stream.itag
        )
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
