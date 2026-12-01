package com.kaz.litetube.network

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReturnDislikeClientTest {

    @Test
    fun parsesValidVotesPayloadAndSerializesBack() {
        val raw = """
            {
              "id": "dQw4w9WgXcQ",
              "likes": 19524999,
              "dislikes": 522443,
              "rating": 4.89,
              "viewCount": 1600000000,
              "deleted": false
            }
        """.trimIndent()

        val stats = ReturnDislikeClient.parseVotesJson("dQw4w9WgXcQ", raw)
        assertNotNull(stats)
        assertEquals("dQw4w9WgXcQ", stats!!.videoId)
        assertEquals(19524999L, stats.likes)
        assertEquals(522443L, stats.dislikes)
        assertEquals(4.89, stats.rating, 0.001)
        assertEquals(1600000000L, stats.viewCount)
        assertFalse(stats.deleted)

        val serialized = JSONObject(ReturnDislikeClient.toJsonString(stats))
        assertEquals("dQw4w9WgXcQ", serialized.getString("videoId"))
        assertEquals(522443L, serialized.getLong("dislikes"))
        assertEquals(19524999L, serialized.getLong("likes"))
    }

    @Test
    fun rejectsMalformedOrMissingDislikeResponses() {
        assertNull(ReturnDislikeClient.parseVotesJson("dQw4w9WgXcQ", ""))
        assertNull(ReturnDislikeClient.parseVotesJson("dQw4w9WgXcQ", "invalid-json"))
        assertNull(ReturnDislikeClient.parseVotesJson("dQw4w9WgXcQ", """{"likes":100}"""))
        assertNull(ReturnDislikeClient.parseVotesJson("dQw4w9WgXcQ", """{"likes":100,"dislikes":-5}"""))
    }

    @Test
    fun validatesVideoIdsStrictly() {
        assertTrue(ReturnDislikeClient.isValidVideoId("dQw4w9WgXcQ"))
        assertFalse(ReturnDislikeClient.isValidVideoId(""))
        assertFalse(ReturnDislikeClient.isValidVideoId("abc?inject=1"))
        assertFalse(ReturnDislikeClient.isValidVideoId("http://evil.com"))
    }
}
