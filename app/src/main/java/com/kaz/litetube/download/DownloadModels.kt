package com.kaz.litetube.download

import java.util.Locale

enum class DownloadMediaKind {
    VIDEO_MUXED,
    VIDEO_ADAPTIVE,
    AUDIO_ONLY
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
    val fileExtension: String
)

data class ExtractedVideoInfo(
    val videoId: String,
    val title: String,
    val channel: String,
    val durationSec: Long,
    val options: List<DownloadOption>
)

object DownloadFormatUtils {

    private val ILLEGAL_FILE_CHARS = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+")
    private val MULTI_SPACE = Regex("\\s+")
    private const val MAX_BASE_NAME_LENGTH = 84

    fun sanitizeFileName(rawTitle: String, suffix: String, extension: String): String {
        val cleaned = rawTitle
            .replace(ILLEGAL_FILE_CHARS, " ")
            .replace(MULTI_SPACE, " ")
            .trim()
            .trim('.')
            .take(MAX_BASE_NAME_LENGTH)
            .trim()
            .ifEmpty { "LiteTube_Video" }

        val cleanSuffix = suffix
            .replace(ILLEGAL_FILE_CHARS, "")
            .replace(MULTI_SPACE, "_")
            .trim('_')

        val cleanExt = extension.lowercase(Locale.ROOT).trimStart('.')
        return if (cleanSuffix.isNotEmpty()) {
            "${cleaned}_${cleanSuffix}.$cleanExt"
        } else {
            "$cleaned.$cleanExt"
        }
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
                .thenBy { if (it.mimeType == "video/mp4") 0 else 1 }
                .thenByDescending { it.bitrate }
        )
    }

    private fun isPreferredVideoOption(candidate: DownloadOption, existing: DownloadOption): Boolean {
        val candRank = videoPreferenceRank(candidate)
        val existRank = videoPreferenceRank(existing)
        if (candRank != existRank) return candRank > existRank
        return candidate.bitrate > existing.bitrate
    }

    private fun videoPreferenceRank(option: DownloadOption): Int {
        return when {
            option.kind == DownloadMediaKind.VIDEO_MUXED && option.mimeType == "video/mp4" -> 4
            option.kind == DownloadMediaKind.VIDEO_ADAPTIVE && option.mimeType == "video/mp4" -> 3
            option.kind == DownloadMediaKind.VIDEO_ADAPTIVE && option.mimeType == "video/webm" -> 2
            else -> 1
        }
    }
}
