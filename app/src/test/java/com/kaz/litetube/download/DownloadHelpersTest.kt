package com.kaz.litetube.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadHelpersTest {

    @Test
    fun sanitizesFilenamesSafelyAcrossFilesystems() {
        val result = DownloadFormatUtils.sanitizeFileName(
            rawTitle = "  Demo: Video / Test * <2026> | \"HD\"?  ",
            suffix = "1080p 60fps",
            extension = ".MP4"
        )
        assertEquals("Demo Video Test 2026 HD_1080p_60fps.mp4", result)

        val fallback = DownloadFormatUtils.sanitizeFileName("///:::***", "720p", "mp4")
        assertEquals("LiteTube_Video_720p.mp4", fallback)

        val longTitle = "A".repeat(200)
        val trimmed = DownloadFormatUtils.sanitizeFileName(longTitle, "1080p", "mp4")
        assertTrue(trimmed.length <= 100)
        assertTrue(trimmed.endsWith("_1080p.mp4"))
    }

    @Test
    fun formatsBytesAndDurationsCleanly() {
        assertEquals("", DownloadFormatUtils.formatBytes(0L))
        assertEquals("", DownloadFormatUtils.formatBytes(-50L))
        assertEquals("512 B", DownloadFormatUtils.formatBytes(512L))
        assertEquals("256 KB", DownloadFormatUtils.formatBytes(256L * 1024L))
        assertEquals("12.5 MB", DownloadFormatUtils.formatBytes((12.5 * 1024 * 1024).toLong()))
        assertEquals("~1.50 GB", DownloadFormatUtils.formatBytes((1.5 * 1024 * 1024 * 1024).toLong(), approximate = true))

        assertEquals("", DownloadFormatUtils.formatDuration(0L))
        assertEquals("04:05", DownloadFormatUtils.formatDuration(245L))
        assertEquals("1:02:09", DownloadFormatUtils.formatDuration(3729L))
    }

    @Test
    fun estimatesStreamBytesUsingContentLengthOrBitrateFallback() {
        val (exact, exactApprox) = DownloadFormatUtils.estimateStreamBytes(10_000_000L, 1_000_000, 100L)
        assertEquals(10_000_000L, exact)
        assertFalse(exactApprox)

        val (estimated, estApprox) = DownloadFormatUtils.estimateStreamBytes(-1L, 800_000, 60L)
        assertEquals(6_000_000L, estimated)
        assertTrue(estApprox)
    }

    @Test
    fun deduplicatesAndSortsVideoOptionsPreferringMp4AndHigherResolutions() {
        fun sampleOption(
            id: String,
            kind: DownloadMediaKind,
            height: Int,
            fps: Int,
            bitrate: Int,
            mime: String
        ) = DownloadOption(
            id = id,
            kind = kind,
            qualityLabel = "${height}p",
            containerLabel = if (mime == "video/mp4") "MP4" else "WebM",
            detailLabel = "",
            height = height,
            fps = fps,
            bitrate = bitrate,
            estimatedBytes = -1L,
            videoUrl = "https://example.com/$id",
            audioUrl = if (kind == DownloadMediaKind.VIDEO_ADAPTIVE) "https://example.com/audio" else null,
            videoContentLength = -1L,
            audioContentLength = -1L,
            mimeType = mime,
            fileExtension = if (mime == "video/mp4") "mp4" else "webm"
        )

        val input = listOf(
            sampleOption("360_adaptive", DownloadMediaKind.VIDEO_ADAPTIVE, 360, 30, 500_000, "video/mp4"),
            sampleOption("360_muxed", DownloadMediaKind.VIDEO_MUXED, 360, 30, 450_000, "video/mp4"),
            sampleOption("1080_webm", DownloadMediaKind.VIDEO_ADAPTIVE, 1080, 30, 3_000_000, "video/webm"),
            sampleOption("1080_mp4", DownloadMediaKind.VIDEO_ADAPTIVE, 1080, 30, 2_500_000, "video/mp4"),
            sampleOption("1080_60_mp4", DownloadMediaKind.VIDEO_ADAPTIVE, 1080, 60, 4_000_000, "video/mp4"),
            sampleOption("1440_webm", DownloadMediaKind.VIDEO_ADAPTIVE, 1440, 60, 8_000_000, "video/webm")
        )

        val sorted = DownloadFormatUtils.deduplicateAndSortVideoOptions(input)
        assertEquals(listOf("1440_webm", "1080_60_mp4", "1080_mp4", "360_muxed"), sorted.map { it.id })
    }
}
