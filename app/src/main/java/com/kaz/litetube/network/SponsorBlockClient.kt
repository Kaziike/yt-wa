package com.kaz.litetube.network

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

object SponsorBlockClient {

    data class Segment(
        val uuid: String,
        val category: String,
        val startSec: Double,
        val endSec: Double,
        val actionType: String = "skip"
    )

    private data class CacheEntry(
        val segments: List<Segment>,
        val expiresAtMs: Long
    )

    private const val API_BASE = "https://sponsor.ajay.app/api/skipSegments"
    private const val QUERY_PARAMS =
        "?categories=%5B%22sponsor%22%2C%22selfpromo%22%2C%22interaction%22%2C%22intro%22%2C%22outro%22%2C%22preview%22%2C%22music_offtopic%22%5D&actionTypes=%5B%22skip%22%5D"
    private const val CONNECT_TIMEOUT_MS = 6000
    private const val READ_TIMEOUT_MS = 8000
    private const val CACHE_TTL_MS = 30 * 60 * 1000L
    private const val MAX_CACHE_ENTRIES = 120
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

    private val VIDEO_ID_REGEX = Regex("^[a-zA-Z0-9_-]{6,32}$")

    private val executor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "LiteTube-SponsorBlock").apply { isDaemon = true }
    }

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }
    private val inFlight = HashMap<String, MutableList<(List<Segment>) -> Unit>>()

    fun isValidVideoId(videoId: String?): Boolean {
        return !videoId.isNullOrBlank() && VIDEO_ID_REGEX.matches(videoId.trim())
    }

    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(Locale.US, "%02x", b))
        }
        return sb.toString()
    }

    fun hashPrefix(videoId: String): String = sha256Hex(videoId).substring(0, 4)

    fun buildPrivacyRequestUrl(videoId: String): String {
        val prefix = hashPrefix(videoId)
        return "$API_BASE/$prefix$QUERY_PARAMS"
    }

    fun fetchSegmentsAsync(videoId: String, onResult: (List<Segment>) -> Unit) {
        val cleanId = videoId.trim()
        if (!isValidVideoId(cleanId)) {
            onResult(emptyList())
            return
        }

        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val cached = cache[cleanId]
            if (cached != null && cached.expiresAtMs > now) {
                onResult(cached.segments)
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
            val delivered = result ?: emptyList()
            for (cb in callbacks) {
                try {
                    cb(delivered)
                } catch (_: Exception) {}
            }
        }
    }

    private fun fetchFromNetwork(videoId: String): List<Segment>? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(buildPrivacyRequestUrl(videoId))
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
                HttpURLConnection.HTTP_NOT_FOUND -> emptyList()
                HttpURLConnection.HTTP_OK -> {
                    val isGzip = conn.contentEncoding.equals("gzip", ignoreCase = true)
                    val stream = if (isGzip) GZIPInputStream(BufferedInputStream(conn.inputStream)) else BufferedInputStream(conn.inputStream)
                    val body = stream.use { input ->
                        readBoundedUtf8(input, MAX_RESPONSE_BYTES)
                    }
                    parseSegmentsResponse(videoId, body)
                }
                else -> {
                    if (code in 400..499) emptyList() else null
                }
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun readBoundedUtf8(input: java.io.InputStream, maxBytes: Int): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) break
            out.write(buf, 0, read)
        }
        return out.toString("UTF-8")
    }

    fun parseSegmentsResponse(targetVideoId: String, rawJson: String): List<Segment> {
        if (rawJson.isBlank()) return emptyList()
        return try {
            val root = JSONArray(rawJson)
            val matched = mutableListOf<Segment>()
            for (i in 0 until root.length()) {
                val item = root.optJSONObject(i) ?: continue
                if (item.optString("videoID", "") != targetVideoId) continue
                val segArr = item.optJSONArray("segments") ?: continue
                for (j in 0 until segArr.length()) {
                    val segObj = segArr.optJSONObject(j) ?: continue
                    val actionType = segObj.optString("actionType", "skip")
                    if (actionType != "skip") continue
                    val bounds = segObj.optJSONArray("segment") ?: continue
                    if (bounds.length() < 2) continue
                    val start = bounds.optDouble(0, Double.NaN)
                    val end = bounds.optDouble(1, Double.NaN)
                    if (!start.isFinite() || !end.isFinite() || start < 0.0 || end <= start) continue
                    val category = segObj.optString("category", "sponsor")
                    val uuid = segObj.optString("UUID", "$category:$start:$end")
                    matched.add(
                        Segment(
                            uuid = uuid,
                            category = category,
                            startSec = start,
                            endSec = end,
                            actionType = actionType
                        )
                    )
                }
            }
            matched.sortBy { it.startSec }
            matched
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun toJsonString(segments: List<Segment>): String {
        val arr = JSONArray()
        for (seg in segments) {
            arr.put(
                JSONObject().apply {
                    put("uuid", seg.uuid)
                    put("category", seg.category)
                    put("start", seg.startSec)
                    put("end", seg.endSec)
                    put("actionType", seg.actionType)
                }
            )
        }
        return arr.toString()
    }

    fun clearCache() {
        synchronized(cacheLock) {
            cache.clear()
        }
    }
}
