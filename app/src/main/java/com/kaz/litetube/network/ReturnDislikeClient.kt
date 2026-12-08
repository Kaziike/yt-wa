package com.kaz.litetube.network

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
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
        val stats: VoteStats?,
        val expiresAtMs: Long
    )

    private data class FetchOutcome(
        val stats: VoteStats?,
        val cacheTtlMs: Long
    )

    private const val API_BASE = "https://returnyoutubedislikeapi.com/votes?videoId="
    private const val CONNECT_TIMEOUT_MS = 4000
    private const val READ_TIMEOUT_MS = 5000
    private const val CACHE_TTL_MS = 15 * 60 * 1000L
    private const val NEGATIVE_CACHE_TTL_MS = 5 * 60 * 1000L
    private const val ERROR_COOLDOWN_MS = 10_000L
    private const val RATE_LIMIT_BACKOFF_MS = 30_000L
    private const val MAX_CACHE_ENTRIES = 160
    private const val MAX_RESPONSE_BYTES = 256 * 1024

    private val workQueue = LinkedBlockingQueue<Runnable>()
    private val executor = ThreadPoolExecutor(
        2,
        2,
        45L,
        TimeUnit.SECONDS,
        workQueue
    ) { runnable ->
        Thread(runnable, "LiteTube-RYD").apply { isDaemon = true }
    }.apply {
        allowCoreThreadTimeOut(true)
    }

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }
    private val inFlight = HashMap<String, MutableList<(VoteStats?) -> Unit>>()

    @Volatile
    private var globalBackoffUntilMs: Long = 0L

    @Volatile
    private var latestRequestedVideoId: String? = null

    internal var clockMs: () -> Long = { System.currentTimeMillis() }

    fun isValidVideoId(videoId: String?): Boolean {
        return UrlUtils.isValidVideoId(videoId)
    }

    fun fetchVotesAsync(videoId: String, onResult: (VoteStats?) -> Unit) {
        val cleanId = videoId.trim()
        if (!isValidVideoId(cleanId)) {
            onResult(null)
            return
        }

        latestRequestedVideoId = cleanId
        val now = clockMs()
        var hasCachedEntry = false
        var cachedStats: VoteStats? = null
        var inGlobalBackoff = false

        synchronized(cacheLock) {
            val cached = cache[cleanId]
            if (cached != null && cached.expiresAtMs > now) {
                hasCachedEntry = true
                cachedStats = cached.stats
            } else if (now < globalBackoffUntilMs) {
                inGlobalBackoff = true
            } else {
                val pending = inFlight[cleanId]
                if (pending != null) {
                    pending.add(onResult)
                    return
                }
                inFlight[cleanId] = mutableListOf(onResult)
            }
        }

        // Invoke callbacks OUTSIDE cacheLock
        if (hasCachedEntry) {
            onResult(cachedStats)
            return
        }
        if (inGlobalBackoff) {
            onResult(null)
            return
        }

        executor.execute {
            val isStaleBacklog = cleanId != latestRequestedVideoId && workQueue.isNotEmpty()
            val outcome = if (isStaleBacklog) {
                FetchOutcome(stats = null, cacheTtlMs = 0L)
            } else {
                fetchFromNetwork(cleanId)
            }
            val completedAt = clockMs()

            val callbacks = synchronized(cacheLock) {
                if (outcome.cacheTtlMs > 0L) {
                    cache[cleanId] = CacheEntry(outcome.stats, completedAt + outcome.cacheTtlMs)
                }
                inFlight.remove(cleanId) ?: emptyList()
            }
            for (cb in callbacks) {
                try {
                    cb(outcome.stats)
                } catch (_: Exception) {}
            }
        }
    }

    private fun fetchFromNetwork(videoId: String): FetchOutcome {
        var conn: HttpURLConnection? = null
        var shouldDisconnect = false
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

            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_OK -> {
                    val isGzip = conn.contentEncoding.equals("gzip", ignoreCase = true)
                    val stream = if (isGzip) {
                        GZIPInputStream(BufferedInputStream(conn.inputStream))
                    } else {
                        BufferedInputStream(conn.inputStream)
                    }
                    var truncated = false
                    val body = stream.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(4096)
                        var total = 0
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            total += read
                            if (total > MAX_RESPONSE_BYTES) {
                                truncated = true
                                break
                            }
                            out.write(buf, 0, read)
                        }
                        out.toString("UTF-8")
                    }
                    if (truncated) {
                        shouldDisconnect = true
                        FetchOutcome(stats = null, cacheTtlMs = ERROR_COOLDOWN_MS)
                    } else {
                        val parsed = parseVotesJson(videoId, body)
                        if (parsed != null) {
                            FetchOutcome(stats = parsed, cacheTtlMs = CACHE_TTL_MS)
                        } else {
                            FetchOutcome(stats = null, cacheTtlMs = ERROR_COOLDOWN_MS)
                        }
                    }
                }
                HttpURLConnection.HTTP_NOT_FOUND -> {
                    drainErrorStream(conn)
                    FetchOutcome(stats = null, cacheTtlMs = NEGATIVE_CACHE_TTL_MS)
                }
                429 -> {
                    drainErrorStream(conn)
                    val retryMs = parseRetryAfterMs(conn.getHeaderField("Retry-After")) ?: RATE_LIMIT_BACKOFF_MS
                    globalBackoffUntilMs = clockMs() + retryMs
                    FetchOutcome(stats = null, cacheTtlMs = 0L)
                }
                else -> {
                    drainErrorStream(conn)
                    val ttl = if (code in 400..499) NEGATIVE_CACHE_TTL_MS else ERROR_COOLDOWN_MS
                    FetchOutcome(stats = null, cacheTtlMs = ttl)
                }
            }
        } catch (_: Exception) {
            shouldDisconnect = true
            FetchOutcome(stats = null, cacheTtlMs = ERROR_COOLDOWN_MS)
        } finally {
            if (shouldDisconnect) conn?.disconnect()
        }
    }

    private fun drainErrorStream(conn: HttpURLConnection) {
        try {
            val err = conn.errorStream ?: return
            err.use { input ->
                val buf = ByteArray(1024)
                var drained = 0
                while (drained < 16 * 1024) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    drained += n
                }
            }
        } catch (_: Exception) {}
    }

    internal fun parseRetryAfterMs(headerValue: String?): Long? {
        val sec = headerValue?.trim()?.toLongOrNull() ?: return null
        if (sec <= 0L) return null
        return (sec.coerceAtMost(60L)) * 1000L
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
            val rawId = obj.optString("id", "").trim()
            val id = if (UrlUtils.isValidVideoId(rawId)) rawId else fallbackVideoId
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
        globalBackoffUntilMs = 0L
    }
}
