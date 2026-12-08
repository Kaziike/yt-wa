package com.kaz.litetube.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadRangeValidatorTest {

    @Test
    fun parsesValidContentRangeHeaders() {
        val full = DownloadRangeValidator.parseContentRange("bytes 0-8388607/25000000")
        assertNotNull(full)
        assertEquals(0L, full!!.start)
        assertEquals(8_388_607L, full.end)
        assertEquals(25_000_000L, full.total)

        val wildcard = DownloadRangeValidator.parseContentRange("BYTES 1024-2047/*")
        assertNotNull(wildcard)
        assertEquals(1024L, wildcard!!.start)
        assertEquals(2047L, wildcard.end)
        assertEquals(-1L, wildcard.total)
    }

    @Test
    fun rejectsMalformedOrOutOfBoundsContentRangeHeaders() {
        assertNull(DownloadRangeValidator.parseContentRange(null))
        assertNull(DownloadRangeValidator.parseContentRange(""))
        assertNull(DownloadRangeValidator.parseContentRange("items 0-10/20"))
        assertNull(DownloadRangeValidator.parseContentRange("bytes 500-400/1000"))
        assertNull(DownloadRangeValidator.parseContentRange("bytes 0-1000/1000")) // end >= total
        assertNull(DownloadRangeValidator.parseContentRange("bytes */1000"))
    }

    @Test
    fun validatesPartialRangeStartOffsetExactly() {
        val ok = DownloadRangeValidator.validatePartialRange("bytes 4096-8191/16384", expectedStart = 4096L)
        assertNotNull(ok)
        assertEquals(16384L, ok!!.total)

        // Proxy/CDN silently restarted from byte 0 -> MUST reject to avoid file corruption
        val mismatch = DownloadRangeValidator.validatePartialRange("bytes 0-4095/16384", expectedStart = 4096L)
        assertNull(mismatch)
    }

    @Test
    fun detectsPrematureTruncationAndComputesRangeBounds() {
        assertTrue(DownloadRangeValidator.isTransferComplete(downloadedBytes = 10_000L, expectedTotalBytes = 10_000L))
        assertFalse(DownloadRangeValidator.isTransferComplete(downloadedBytes = 9_999L, expectedTotalBytes = 10_000L))
        assertFalse(DownloadRangeValidator.isTransferComplete(downloadedBytes = 0L, expectedTotalBytes = 10_000L))
        assertFalse(DownloadRangeValidator.isTransferComplete(downloadedBytes = 0L, expectedTotalBytes = -1L))
        assertTrue(DownloadRangeValidator.isTransferComplete(downloadedBytes = 4096L, expectedTotalBytes = -1L))

        val chunk = 8L * 1024L * 1024L
        assertEquals(chunk - 1L, DownloadRangeValidator.nextRangeEnd(0L, 20_000_000L, chunk))
        assertEquals(19_999_999L, DownloadRangeValidator.nextRangeEnd(16_777_216L, 20_000_000L, chunk))
        assertEquals(chunk - 1L, DownloadRangeValidator.nextRangeEnd(0L, -1L, chunk))
    }
}
