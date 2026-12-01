package com.kaz.litetube.network

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SponsorBlockClientTest {

    @Test
    fun computesPrivacyHashPrefixWithoutLeakingVideoId() {
        val videoId = "dQw4w9WgXcQ"
        val hash = SponsorBlockClient.sha256Hex(videoId)
        assertEquals(64, hash.length)
        val prefix = SponsorBlockClient.hashPrefix(videoId)
        assertEquals(4, prefix.length)
        assertEquals(hash.substring(0, 4), prefix)

        val url = SponsorBlockClient.buildPrivacyRequestUrl(videoId)
        assertTrue(url.startsWith("https://sponsor.ajay.app/api/skipSegments/$prefix?"))
        assertFalse(url.contains(videoId))
    }

    @Test
    fun validatesVideoIdsStrictly() {
        assertTrue(SponsorBlockClient.isValidVideoId("dQw4w9WgXcQ"))
        assertTrue(SponsorBlockClient.isValidVideoId("abc_123-XYZ"))

        assertFalse(SponsorBlockClient.isValidVideoId(""))
        assertFalse(SponsorBlockClient.isValidVideoId("   "))
        assertFalse(SponsorBlockClient.isValidVideoId("short"))
        assertFalse(SponsorBlockClient.isValidVideoId("../etc/passwd"))
        assertFalse(SponsorBlockClient.isValidVideoId("dQw4w9WgXcQ&evil=1"))
        assertFalse(SponsorBlockClient.isValidVideoId("dQw4w9WgXcQ/extra"))
    }

    @Test
    fun parsesFiltersAndSortsSkipSegmentsForTargetVideoOnly() {
        val sampleJson = """
            [
              {
                "videoID": "otherVideo1",
                "segments": [
                  { "category": "sponsor", "actionType": "skip", "segment": [5.0, 20.0], "UUID": "other-1" }
                ]
              },
              {
                "videoID": "targetVid11",
                "segments": [
                  { "category": "outro", "actionType": "skip", "segment": [180.0, 200.0], "UUID": "u-outro" },
                  { "category": "poi_highlight", "actionType": "poi", "segment": [45.0, 45.0], "UUID": "u-poi" },
                  { "category": "sponsor", "actionType": "skip", "segment": [30.5, 65.25], "UUID": "u-sponsor" },
                  { "category": "intro", "actionType": "skip", "segment": [10.0, 5.0], "UUID": "u-invalid-order" },
                  { "category": "selfpromo", "actionType": "skip", "segment": [-2.0, 5.0], "UUID": "u-negative" }
                ]
              }
            ]
        """.trimIndent()

        val parsed = SponsorBlockClient.parseSegmentsResponse("targetVid11", sampleJson)
        assertEquals(2, parsed.size)
        assertEquals("u-sponsor", parsed[0].uuid)
        assertEquals("sponsor", parsed[0].category)
        assertEquals(30.5, parsed[0].startSec, 0.001)
        assertEquals(65.25, parsed[0].endSec, 0.001)

        assertEquals("u-outro", parsed[1].uuid)
        assertEquals("outro", parsed[1].category)
        assertEquals(180.0, parsed[1].startSec, 0.001)
        assertEquals(200.0, parsed[1].endSec, 0.001)

        val serialized = JSONArray(SponsorBlockClient.toJsonString(parsed))
        assertEquals(2, serialized.length())
        assertEquals("u-sponsor", serialized.getJSONObject(0).getString("uuid"))
        assertEquals(65.25, serialized.getJSONObject(0).getDouble("end"), 0.001)
    }

    @Test
    fun handlesMalformedOrEmptyResponsesGracefully() {
        assertTrue(SponsorBlockClient.parseSegmentsResponse("dQw4w9WgXcQ", "").isEmpty())
        assertTrue(SponsorBlockClient.parseSegmentsResponse("dQw4w9WgXcQ", "not-json").isEmpty())
        assertTrue(SponsorBlockClient.parseSegmentsResponse("dQw4w9WgXcQ", "[]").isEmpty())
    }
}
