package com.kaz.litetube.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MuxTimestampNormalizerTest {

    @Test
    fun preservesOutOfOrderBFramePyramidPtsForMp4Video() {
        val normalizer = MuxTimestampNormalizer(isWebm = false)
        normalizer.initSharedShift(initialVideoPtsUs = 0L, initialAudioPtsUs = 0L)

        // Typical YouTube 30fps H.264 High Profile 3-B-frame pyramid in decoding order:
        // I0, P4, B2, B1, B3, P8, B6, B5, B7
        val rawPtsSequence = listOf(
            0L,
            133_333L,
            66_667L,
            33_333L,
            100_000L,
            266_667L,
            200_000L,
            166_667L,
            233_333L
        )

        val output = rawPtsSequence.map { normalizer.normalizeVideoPts(it) }

        // Every single B-frame timestamp MUST remain intact (never clamped to 133_333 or 266_667!)
        assertEquals(rawPtsSequence, output)
        assertEquals(266_667L, normalizer.maxVideoPtsUs)
    }

    @Test
    fun preservesTwoBFrameGopPtsFor60FpsMp4Video() {
        val normalizer = MuxTimestampNormalizer(isWebm = false)
        normalizer.initSharedShift(initialVideoPtsUs = 0L, initialAudioPtsUs = 0L)

        // 60fps (~16667us/frame) with 2 B-frames: I0, P3, B1, B2, P6, B4, B5
        val rawPtsSequence = listOf(0L, 50_000L, 16_667L, 33_333L, 100_000L, 66_667L, 83_333L)
        val output = rawPtsSequence.map { normalizer.normalizeVideoPts(it) }
        assertEquals(rawPtsSequence, output)
    }

    @Test
    fun shiftsNegativeEditListPrimingPtsEquallyAcrossVideoAndAudio() {
        val normalizer = MuxTimestampNormalizer(isWebm = false)
        // AAC encoder delay (-21333 us) and video edit-list lead-in (-33333 us)
        normalizer.initSharedShift(initialVideoPtsUs = -33_333L, initialAudioPtsUs = -21_333L)

        assertEquals(33_333L, normalizer.baseShiftUs)
        assertEquals(0L, normalizer.normalizeVideoPts(-33_333L))
        assertEquals(12_000L, normalizer.normalizeAudioPts(-21_333L))
        // Subsequent B-frames preserve relative delta accurately
        assertEquals(100_000L, normalizer.normalizeVideoPts(66_667L))
        assertEquals(33_333L, normalizer.normalizeVideoPts(0L))
        assertEquals(66_666L, normalizer.normalizeVideoPts(33_333L))
    }

    @Test
    fun enforcesStrictMonotonicityOnAudioTrack() {
        val normalizer = MuxTimestampNormalizer(isWebm = false)
        normalizer.initSharedShift(initialVideoPtsUs = 0L, initialAudioPtsUs = 0L)

        assertEquals(0L, normalizer.normalizeAudioPts(0L))
        assertEquals(23_219L, normalizer.normalizeAudioPts(23_219L))
        // Duplicate or slight backward jitter gets nudged strictly forward by +1us
        assertEquals(23_220L, normalizer.normalizeAudioPts(23_219L))
        assertEquals(23_221L, normalizer.normalizeAudioPts(20_000L))
        assertEquals(46_439L, normalizer.normalizeAudioPts(46_439L))
    }

    @Test
    fun enforcesNonDecreasingVideoPtsForWebmWriter() {
        val normalizer = MuxTimestampNormalizer(isWebm = true)
        normalizer.initSharedShift(initialVideoPtsUs = 0L, initialAudioPtsUs = 0L)

        assertEquals(0L, normalizer.normalizeVideoPts(0L))
        assertEquals(33_333L, normalizer.normalizeVideoPts(33_333L))
        assertEquals(33_333L, normalizer.normalizeVideoPts(30_000L))
        assertEquals(66_667L, normalizer.normalizeVideoPts(66_667L))
    }

    @Test
    fun interleavesTracksAndReportsMonotonicProgressAcrossBFrames() {
        val normalizer = MuxTimestampNormalizer(isWebm = false)
        normalizer.initSharedShift(initialVideoPtsUs = 0L, initialAudioPtsUs = 0L)

        assertTrue(normalizer.shouldPickVideo(videoEos = false, audioEos = false, nextVideoRawPtsUs = 0L, nextAudioRawPtsUs = 0L))
        assertFalse(normalizer.shouldPickVideo(videoEos = false, audioEos = false, nextVideoRawPtsUs = 133_333L, nextAudioRawPtsUs = 23_219L))
        assertTrue(normalizer.shouldPickVideo(videoEos = false, audioEos = true, nextVideoRawPtsUs = 500_000L, nextAudioRawPtsUs = 0L))
        assertFalse(normalizer.shouldPickVideo(videoEos = true, audioEos = false, nextVideoRawPtsUs = 0L, nextAudioRawPtsUs = 500_000L))

        val durationUs = 1_000_000L
        normalizer.normalizeVideoPts(500_000L) // P-frame at 50%
        assertEquals(50, normalizer.currentProgressPercent(durationUs))
        normalizer.normalizeVideoPts(400_000L) // B-frame behind P-frame
        // Progress uses high-water mark so UI never regresses backward on B-frames
        assertEquals(50, normalizer.currentProgressPercent(durationUs))
    }
}
