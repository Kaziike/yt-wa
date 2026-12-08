package com.kaz.litetube.download

import java.util.Locale

enum class DownloadMediaKind {
    VIDEO_MUXED,
    VIDEO_ADAPTIVE,
    AUDIO_ONLY
}

object CodecPreferenceRank {
    const val RANK_MUXED_MP4 = 60
    const val RANK_H264_MP4 = 50
    const val RANK_HW_VP9_WEBM = 40
    const val RANK_HW_HEVC_MP4 = 38
    const val RANK_HW_AV1_MP4 = 35
    const val RANK_SW_VP9_WEBM = 20
    const val RANK_SW_HEVC_MP4 = 15
    const val RANK_SW_AV1_MP4 = 10
    const val RANK_OTHER = 5
}

data class DownloadOption(
    val id: String,
    val kind: DownloadMediaKind,
    val qualityLabel: String,
    val containerLabel: String,
    val detailLabel: String,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    val estimatedBytes: Long,
    val videoUrl: String?,
    val audioUrl: String?,
    val videoContentLength: Long,
    val audioContentLength: Long,
    val mimeType: String,
    val fileExtension: String,
    val videoId: String = "",
    val videoItag: Int = -1,
    val audioItag: Int = -1,
    val codecRank: Int = 0
)

data class ExtractedVideoInfo(
    val videoId: String,
    val title: String,
    val channel: String,
    val durationSec: Long,
    val options: List<DownloadOption>
)

data class ContentRangeInfo(
    val start: Long,
    val end: Long,
    val total: Long
)

object DownloadRangeValidator {

    private val CONTENT_RANGE_REGEX = Regex(
        "^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$",
        RegexOption.IGNORE_CASE
    )

    fun parseContentRange(header: String?): ContentRangeInfo? {
        if (header.isNullOrBlank()) return null
        val match = CONTENT_RANGE_REGEX.matchEntire(header.trim()) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val totalToken = match.groupValues[3]
        val total = if (totalToken == "*") -1L else (totalToken.toLongOrNull() ?: return null)
        if (start < 0L || end < start) return null
        if (total >= 0L && end >= total) return null
        return ContentRangeInfo(start = start, end = end, total = total)
    }

    /**
     * Validates that a 206 Partial Content `Content-Range` header starts at [expectedStart].
     * Returns null if the header is malformed or starts at an unexpected offset.
     */
    fun validatePartialRange(header: String?, expectedStart: Long): ContentRangeInfo? {
        val info = parseContentRange(header) ?: return null
        return if (info.start == expectedStart) info else null
    }

    fun isTransferComplete(downloadedBytes: Long, expectedTotalBytes: Long): Boolean {
        if (downloadedBytes <= 0L) return false
        return if (expectedTotalBytes > 0L) {
            downloadedBytes == expectedTotalBytes
        } else {
            true
        }
    }

    fun nextRangeEnd(downloadedBytes: Long, totalLength: Long, chunkSizeBytes: Long): Long {
        val safeChunk = chunkSizeBytes.coerceAtLeast(1L)
        val candidateEnd = downloadedBytes + safeChunk - 1L
        return if (totalLength > 0L) {
            minOf(candidateEnd, totalLength - 1L)
        } else {
            candidateEnd
        }
    }
}

object DownloadFormatUtils {

    private val ILLEGAL_FILE_CHARS = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+")
    private val MULTI_SPACE = Regex("\\s+")
    private const val MAX_BASE_NAME_CHARS = 84
    private const val MAX_FILENAME_UTF8_BYTES = 200

    private val ALLOWED_EXTENSIONS = setOf("mp4", "webm", "m4a", "mkv", "mp3", "opus")
    private val RESERVED_DOS_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    )

    fun sanitizeExtension(extension: String): String {
        val normalized = extension
            .lowercase(Locale.ROOT)
            .trim()
            .trimStart('.')
            .replace(Regex("[^a-z0-9]"), "")
        return if (normalized in ALLOWED_EXTENSIONS) normalized else "mp4"
    }

    fun sanitizeFileName(rawTitle: String, suffix: String, extension: String): String {
        val cleanSuffix = suffix
            .replace(ILLEGAL_FILE_CHARS, "")
            .replace(MULTI_SPACE, "_")
            .trim('_', '.')

        val cleanExt = sanitizeExtension(extension)
        val tail = if (cleanSuffix.isNotEmpty()) "_$cleanSuffix.$cleanExt" else ".$cleanExt"
        val tailUtf8Bytes = tail.toByteArray(Charsets.UTF_8).size
        val maxBaseUtf8Bytes = (MAX_FILENAME_UTF8_BYTES - tailUtf8Bytes).coerceAtLeast(16)

        val collapsed = rawTitle
            .replace(ILLEGAL_FILE_CHARS, " ")
            .replace(MULTI_SPACE, " ")
            .trim()
            .trim('.')

        var cleaned = truncateCodePointSafe(collapsed, MAX_BASE_NAME_CHARS, maxBaseUtf8Bytes)
            .trim()
            .trim('.')
            .ifEmpty { "LiteTube_Video" }

        if (cleaned.uppercase(Locale.ROOT) in RESERVED_DOS_NAMES) {
            cleaned = "${cleaned}_Video"
        }

        return "$cleaned$tail"
    }

    private fun truncateCodePointSafe(text: String, maxChars: Int, maxUtf8Bytes: Int): String {
        if (text.isEmpty()) return ""
        val sb = StringBuilder(minOf(text.length, maxChars))
        var utf8Bytes = 0
        var idx = 0
        while (idx < text.length) {
            val cp = text.codePointAt(idx)
            val charCount = Character.charCount(cp)
            val cpUtf8Bytes = when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (sb.length + charCount > maxChars || utf8Bytes + cpUtf8Bytes > maxUtf8Bytes) {
                break
            }
            sb.appendCodePoint(cp)
            utf8Bytes += cpUtf8Bytes
            idx += charCount
        }
        return sb.toString()
    }

    fun formatBytes(bytes: Long, approximate: Boolean = false): String {
        if (bytes <= 0L) return ""
        val prefix = if (approximate) "~" else ""
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%s%.2f GB", prefix, bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%s%.1f MB", prefix, bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%s%.0f KB", prefix, bytes / kb)
            else -> "$prefix$bytes B"
        }
    }

    fun formatDuration(durationSec: Long): String {
        if (durationSec <= 0L) return ""
        val hours = durationSec / 3600L
        val minutes = (durationSec % 3600L) / 60L
        val seconds = durationSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun estimateStreamBytes(contentLength: Long, bitrateBps: Int, durationSec: Long): Pair<Long, Boolean> {
        if (contentLength > 0L) return contentLength to false
        if (bitrateBps > 0 && durationSec > 0L) {
            val approx = (bitrateBps.toLong() * durationSec) / 8L
            if (approx > 0L) return approx to true
        }
        return -1L to true
    }

    fun deduplicateAndSortVideoOptions(candidates: List<DownloadOption>): List<DownloadOption> {
        val grouped = LinkedHashMap<String, DownloadOption>()
        for (option in candidates) {
            val fpsTier = if (option.fps >= 50) 60 else 30
            val key = "${option.height}_${fpsTier}"
            val existing = grouped[key]
            if (existing == null || isPreferredVideoOption(option, existing)) {
                grouped[key] = option
            }
        }
        return grouped.values.sortedWith(
            compareByDescending<DownloadOption> { it.height }
                .thenByDescending { it.fps }
                .thenByDescending { videoPreferenceRank(it) }
                .thenByDescending { it.bitrate }
        )
    }

    private fun isPreferredVideoOption(candidate: DownloadOption, existing: DownloadOption): Boolean {
        val candRank = videoPreferenceRank(candidate)
        val existRank = videoPreferenceRank(existing)
        if (candRank != existRank) return candRank > existRank
        return candidate.bitrate > existing.bitrate
    }

    fun videoPreferenceRank(option: DownloadOption): Int {
        if (option.codecRank > 0) return option.codecRank
        return when {
            option.kind == DownloadMediaKind.VIDEO_MUXED && option.mimeType == "video/mp4" ->
                CodecPreferenceRank.RANK_MUXED_MP4
            option.kind == DownloadMediaKind.VIDEO_ADAPTIVE && option.mimeType == "video/mp4" ->
                CodecPreferenceRank.RANK_H264_MP4
            option.kind == DownloadMediaKind.VIDEO_ADAPTIVE && option.mimeType == "video/webm" ->
                CodecPreferenceRank.RANK_HW_VP9_WEBM
            else -> CodecPreferenceRank.RANK_OTHER
        }
    }
}
