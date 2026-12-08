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
    fun enforcesUtf8ByteLimitAndPreservesSurrogatePairs() {
        // Vietnamese multi-byte characters (3 bytes each in UTF-8)
        val vietnameseTitle = "Hướng dẫn tối ưu hiệu năng ứng dụng điện thoại siêu mượt mà không giật lag ".repeat(4)
        val safeVn = DownloadFormatUtils.sanitizeFileName(vietnameseTitle, "1080p 60fps", "mp4")
        assertTrue(
            "Expected UTF-8 byte length <= 200, was ${safeVn.toByteArray(Charsets.UTF_8).size}",
            safeVn.toByteArray(Charsets.UTF_8).size <= 200
        )
        assertTrue(safeVn.endsWith("_1080p_60fps.mp4"))

        // Emoji surrogate pairs (4 bytes each in UTF-8, 2 UTF-16 chars each)
        val emojiTitle = "🔥🎬🎵".repeat(40)
        val safeEmoji = DownloadFormatUtils.sanitizeFileName(emojiTitle, "1080p", "mp4")
        assertTrue(safeEmoji.toByteArray(Charsets.UTF_8).size <= 200)
        // Ensure zero unpaired UTF-16 surrogates remain after truncation
        for (i in safeEmoji.indices) {
            val ch = safeEmoji[i]
            if (Character.isHighSurrogate(ch)) {
                assertTrue("Unpaired high surrogate at $i", i + 1 < safeEmoji.length && Character.isLowSurrogate(safeEmoji[i + 1]))
            } else if (Character.isLowSurrogate(ch)) {
                assertTrue("Unpaired low surrogate at $i", i > 0 && Character.isHighSurrogate(safeEmoji[i - 1]))
            }
        }

        // Extension allowlist & reserved DOS names
        val badExt = DownloadFormatUtils.sanitizeFileName("CON", "720p", "../sh")
        assertEquals("CON_Video_720p.mp4", badExt)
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
            mime: String,
            codecRank: Int = 0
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
            fileExtension = if (mime == "video/mp4") "mp4" else "webm",
            codecRank = codecRank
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

    @Test
    fun hardwareAwareCodecRankingPrefersH264AndHwVp9OverSoftwareAv1() {
        // Budget phone (Samsung A05 / Honor X7d): no HW AV1, has HW VP9
        val h264Rank = VideoStreamExtractor.computeCodecRank(
            mimeType = "video/mp4",
            codecLower = "avc1.640028",
            hasHwAv1 = false,
            hasHwHevc = true,
            hasHwVp9 = true
        )
        val swAv1Rank = VideoStreamExtractor.computeCodecRank(
            mimeType = "video/mp4",
            codecLower = "av01.0.08m.08",
            hasHwAv1 = false,
            hasHwHevc = true,
            hasHwVp9 = true
        )
        val hwVp9Rank = VideoStreamExtractor.computeCodecRank(
            mimeType = "video/webm",
            codecLower = "vp09.00.41.08",
            hasHwAv1 = false,
            hasHwHevc = true,
            hasHwVp9 = true
        )
        val swVp9Rank = VideoStreamExtractor.computeCodecRank(
            mimeType = "video/webm",
            codecLower = "vp09.00.41.08",
            hasHwAv1 = false,
            hasHwHevc = false,
            hasHwVp9 = false
        )

        assertTrue(h264Rank > hwVp9Rank)
        assertTrue(hwVp9Rank > swVp9Rank)
        assertTrue(swVp9Rank > swAv1Rank)

        // Even if SW AV1 has a higher bitrate than H.264, H.264 must win deduplication
        fun opt(id: String, height: Int, bitrate: Int, mime: String, rank: Int) = DownloadOption(
            id = id,
            kind = DownloadMediaKind.VIDEO_ADAPTIVE,
            qualityLabel = "${height}p",
            containerLabel = if (mime == "video/mp4") "MP4" else "WebM",
            detailLabel = "",
            height = height,
            fps = 30,
            bitrate = bitrate,
            estimatedBytes = -1L,
            videoUrl = "https://example.com/$id",
            audioUrl = "https://example.com/audio",
            videoContentLength = -1L,
            audioContentLength = -1L,
            mimeType = mime,
            fileExtension = if (mime == "video/mp4") "mp4" else "webm",
            codecRank = rank
        )

        val deduped = DownloadFormatUtils.deduplicateAndSortVideoOptions(
            listOf(
                opt("1080_av1_sw", 1080, 5_000_000, "video/mp4", swAv1Rank),
                opt("1080_h264", 1080, 2_200_000, "video/mp4", h264Rank),
                opt("1440_av1_sw", 1440, 8_000_000, "video/mp4", swAv1Rank),
                opt("1440_vp9_hw", 1440, 7_000_000, "video/webm", hwVp9Rank)
            )
        )
        assertEquals(listOf("1440_vp9_hw", "1080_h264"), deduped.map { it.id })
    }

    @Test
    fun resolvesFpsFallbacksAndFiltersIncompatibleAudio() {
        assertEquals(60, VideoStreamExtractor.resolveFpsValue(60, -1, "1080p", 137))
        assertEquals(60, VideoStreamExtractor.resolveFpsValue(-1, 60, "1080p", 137))
        assertEquals(60, VideoStreamExtractor.resolveFpsValue(0, 0, "1080p60", 137))
        assertEquals(50, VideoStreamExtractor.resolveFpsValue(-1, -1, "720p50", 136))
        assertEquals(60, VideoStreamExtractor.resolveFpsValue(-1, -1, "1080p", 299))
        assertEquals(0, VideoStreamExtractor.resolveFpsValue(-1, -1, "1080p", 137))

        assertTrue(VideoStreamExtractor.isIncompatibleAudioCodec("ec-3"))
        assertTrue(VideoStreamExtractor.isIncompatibleAudioCodec("ac-3"))
        assertFalse(VideoStreamExtractor.isIncompatibleAudioCodec("mp4a.40.2"))
        assertTrue(VideoStreamExtractor.isSurroundAudioItag(258))
        assertFalse(VideoStreamExtractor.isSurroundAudioItag(140))

        assertTrue(VideoStreamExtractor.isSoftwareCodecName("c2.android.av1.decoder"))
        assertTrue(VideoStreamExtractor.isSoftwareCodecName("OMX.google.vp9.decoder"))
        assertFalse(VideoStreamExtractor.isSoftwareCodecName("c2.mtk.avc.decoder"))
    }
}
