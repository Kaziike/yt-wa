package com.kaz.litetube.download

/**
 * Pure-Kotlin presentation timestamp (PTS) normalizer & interleaving helper for [MediaMuxerHelper].
 *
 * Key invariants:
 * 1. MP4 video tracks (H.264/HEVC/AV1) commonly contain hierarchical B-frames whose MediaExtractor
 *    samples arrive in decoding order (DTS) with out-of-order presentation timestamps (PTS).
 *    Those video PTS values MUST NOT be clamped monotonically; preserving raw out-of-order PTS
 *    allows Android's MPEG4Writer to generate the MP4 `ctts` box and accurate `stts` durations.
 * 2. Audio tracks (AAC/Opus) and WebM video tracks (VP9/VP8 via WebmWriter) do not use MP4 `ctts`
 *    reordering and require monotonically non-decreasing timestamps.
 * 3. Edit lists / priming samples (e.g. AAC encoder delay `-21333 us` or B-frame lead-in) can yield
 *    negative initial PTS values. Applying a single shared positive [baseShiftUs] to BOTH tracks
 *    keeps timestamps non-negative (required by MediaMuxer on API 26-29) while preserving exact
 *    A/V synchronization.
 */
class MuxTimestampNormalizer(private val isWebm: Boolean) {

    var baseShiftUs: Long = 0L
        private set

    var maxVideoPtsUs: Long = -1L
        private set

    var lastVideoPtsUs: Long = -1L
        private set

    var lastAudioPtsUs: Long = -1L
        private set

    fun initSharedShift(initialVideoPtsUs: Long?, initialAudioPtsUs: Long?) {
        var minInitial = 0L
        if (initialVideoPtsUs != null && initialVideoPtsUs < minInitial) {
            minInitial = initialVideoPtsUs
        }
        if (initialAudioPtsUs != null && initialAudioPtsUs < minInitial) {
            minInitial = initialAudioPtsUs
        }
        baseShiftUs = if (minInitial < 0L) -minInitial else 0L
    }

    fun normalizeVideoPts(rawPtsUs: Long): Long {
        val shifted = safeShiftNonNegative(rawPtsUs)
        val normalized = if (isWebm) {
            // WebmWriter requires non-decreasing video timestamps (VP9 does not use MP4 ctts)
            if (lastVideoPtsUs >= 0L && shifted < lastVideoPtsUs) lastVideoPtsUs else shifted
        } else {
            // MP4 (H.264 / HEVC / AV1): preserve out-of-order B-frame PTS verbatim!
            shifted
        }
        lastVideoPtsUs = normalized
        if (normalized > maxVideoPtsUs) {
            maxVideoPtsUs = normalized
        }
        return normalized
    }

    fun normalizeAudioPts(rawPtsUs: Long): Long {
        val shifted = safeShiftNonNegative(rawPtsUs)
        // Audio has no B-frames; MPEG4Writer/WebmWriter require strictly increasing audio timestamps.
        val normalized = if (lastAudioPtsUs >= 0L && shifted <= lastAudioPtsUs) {
            lastAudioPtsUs + 1L
        } else {
            shifted
        }
        lastAudioPtsUs = normalized
        return normalized
    }

    fun shouldPickVideo(
        videoEos: Boolean,
        audioEos: Boolean,
        nextVideoRawPtsUs: Long,
        nextAudioRawPtsUs: Long
    ): Boolean {
        if (videoEos) return false
        if (audioEos) return true
        val videoShifted = safeShiftNonNegative(nextVideoRawPtsUs)
        val audioShifted = safeShiftNonNegative(nextAudioRawPtsUs)
        return videoShifted <= audioShifted
    }

    fun currentProgressPercent(durationUs: Long): Int {
        if (durationUs <= 0L) return 0
        val currentUs = maxOf(
            maxVideoPtsUs.coerceAtLeast(0L),
            lastAudioPtsUs.coerceAtLeast(0L)
        )
        return ((currentUs * 100L) / durationUs).toInt().coerceIn(0, 100)
    }

    private fun safeShiftNonNegative(rawPtsUs: Long): Long {
        if (rawPtsUs <= Long.MIN_VALUE + baseShiftUs) return 0L
        val shifted = rawPtsUs + baseShiftUs
        return if (shifted < 0L) 0L else shifted
    }
}
