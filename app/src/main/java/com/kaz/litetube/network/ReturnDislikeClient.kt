package com.kaz.litetube.network

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

object ReturnDislikeClient {

    data class VoteStats(
        val videoId: String,
        val likes: Long,
        val dislikes: Long,
        val rating: Double,
        val viewCount: Long,
        val deleted: Boolean
    )

    private data class CacheEntry(
        val stats: VoteStats,
        val expiresAtMs: Long
    )

    private const val API_BASE = "https://returnyoutubedislikeapi.com/votes?videoId="
    private const val CONNECT_TIMEOUT_MS = 6000
    private const val READ_TIMEOUT_MS = 8000
    private const val CACHE_TTL_MS = 15 * 60 * 1000L
    private const val MAX_CACHE_ENTRIES = 160
    private const val MAX_RESPONSE_BYTES = 256 * 1024

    private val VIDEO_ID_REGEX = Regex("^[a-zA-Z0-9_-]{6,32}$")

    private val executor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "LiteTube-RYD").apply { isDaemon = true }
    }

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }
    private val inFlight = HashMap<String, MutableList<(VoteStats?) -> Unit>>()

    fun isValidVideoId(videoId: String?): Boolean {
        return !videoId.isNullOrBlank() && VIDEO_ID_REGEX.matches(videoId.trim())
    }

    fun fetchVotesAsync(videoId: String, onResult: (VoteStats?) -> Unit) {
        val cleanId = videoId.trim()
        if (!isValidVideoId(cleanId)) {
            onResult(null)
            return
        }

        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val cached = cache[cleanId]
            if (cached != null && cached.expiresAtMs > now) {
                onResult(cached.stats)
                return
            }
            val pending = inFlight[cleanId]
            if (pending != null) {
                pending.add(onResult)
                return
            }
            inFlight[cleanId] = mutableListOf(onResult)
        }

        executor.execute {
            val result = fetchFromNetwork(cleanId)
            val callbacks = synchronized(cacheLock) {
                if (result != null) {
                    cache[cleanId] = CacheEntry(result, System.currentTimeMillis() + CACHE_TTL_MS)
                }
                inFlight.remove(cleanId) ?: emptyList()
            }
            for (cb in callbacks) {
                try {
                    cb(result)
                } catch (_: Exception) {}
            }
        }
    }

    private fun fetchFromNetwork(videoId: String): VoteStats? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("$API_BASE$videoId")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Encoding", "gzip")
                setRequestProperty("User-Agent", "LiteTube/1.0 (Android)")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val isGzip = conn.contentEncoding.equals("gzip", ignoreCase = true)
            val stream = if (isGzip) GZIPInputStream(BufferedInputStream(conn.inputStream)) else BufferedInputStream(conn.inputStream)
            val body = stream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_RESPONSE_BYTES) break
                    out.write(buf, 0, read)
                }
                out.toString("UTF-8")
            }
            parseVotesJson(videoId, body)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun parseVotesJson(fallbackVideoId: String, rawJson: String): VoteStats? {
        if (rawJson.isBlank()) return null
        return try {
            val obj = JSONObject(rawJson)
            val dislikes = obj.optLong("dislikes", -1L)
            if (dislikes < 0L) return null
            val likes = obj.optLong("likes", 0L).coerceAtLeast(0L)
            val rating = obj.optDouble("rating", 0.0).let { if (it.isFinite()) it else 0.0 }
            val viewCount = obj.optLong("viewCount", 0L).coerceAtLeast(0L)
            val deleted = obj.optBoolean("deleted", false)
            val id = obj.optString("id", fallbackVideoId).ifBlank { fallbackVideoId }
            VoteStats(
                videoId = id,
                likes = likes,
                dislikes = dislikes,
                rating = rating,
                viewCount = viewCount,
                deleted = deleted
            )
        } catch (_: Exception) {
            null
        }
    }

    fun toJsonString(stats: VoteStats): String {
        return JSONObject().apply {
            put("videoId", stats.videoId)
            put("likes", stats.likes)
            put("dislikes", stats.dislikes)
            put("rating", stats.rating)
            put("viewCount", stats.viewCount)
            put("deleted", stats.deleted)
        }.toString()
    }

    fun clearCache() {
        synchronized(cacheLock) {
            cache.clear()
        }
    }
}
