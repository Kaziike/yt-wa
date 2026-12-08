package com.kaz.litetube.network

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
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

    internal class BoundedInputStream(
        private val delegate: InputStream,
        private val maxBytes: Int
    ) : InputStream() {
        var bytesRead: Int = 0
            private set
        var truncated: Boolean = false
            private set

        override fun read(): Int {
            if (bytesRead >= maxBytes) {
                if (delegate.read() != -1) truncated = true
                return -1
            }
            val b = delegate.read()
            if (b != -1) bytesRead++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len <= 0) return 0
            val remaining = maxBytes - bytesRead
            if (remaining <= 0) {
                if (delegate.read() != -1) truncated = true
                return -1
            }
            val count = delegate.read(b, off, minOf(len, remaining))
            if (count > 0) bytesRead += count
            return count
        }

        override fun close() {
            delegate.close()
        }
    }

    private const val API_BASE = "https://sponsor.ajay.app/api/skipSegments"
    private const val QUERY_PARAMS =
        "?categories=%5B%22sponsor%22%2C%22selfpromo%22%2C%22interaction%22%2C%22intro%22%2C%22outro%22%2C%22preview%22%2C%22music_offtopic%22%5D&actionTypes=%5B%22skip%22%5D"
    private const val CONNECT_TIMEOUT_MS = 4000
    private const val READ_TIMEOUT_MS = 5000
    private const val CACHE_TTL_MS = 30 * 60 * 1000L
    private const val ERROR_COOLDOWN_MS = 5_000L
    private const val RATE_LIMIT_BACKOFF_MS = 20_000L
    private const val MAX_CACHE_ENTRIES = 120
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
    private const val HEX_CHARS = "0123456789abcdef"

    private val workQueue = LinkedBlockingQueue<Runnable>()
    private val executor = ThreadPoolExecutor(
        2,
        2,
        45L,
        TimeUnit.SECONDS,
        workQueue
    ) { runnable ->
        Thread(runnable, "LiteTube-SponsorBlock").apply { isDaemon = true }
    }.apply {
        allowCoreThreadTimeOut(true)
    }

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }
    private val errorCooldownUntil = object : LinkedHashMap<String, Long>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
            return size > 64
        }
    }
    private val inFlight = HashMap<String, MutableList<(List<Segment>) -> Unit>>()

    @Volatile
    private var globalBackoffUntilMs: Long = 0L

    @Volatile
    private var latestRequestedVideoId: String? = null

    internal var clockMs: () -> Long = { System.currentTimeMillis() }

    private val hasRealJsonReader: Boolean by lazy {
        try {
            val r = JsonReader(StringReader("[]"))
            val ok = r.peek() == JsonToken.BEGIN_ARRAY
            r.close()
            ok
        } catch (_: Throwable) {
            false
        }
    }

    fun isValidVideoId(videoId: String?): Boolean {
        return UrlUtils.isValidVideoId(videoId)
    }

    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    fun hashPrefix(videoId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(videoId.toByteArray(Charsets.UTF_8))
        val out = CharArray(4)
        val b0 = digest[0].toInt() and 0xFF
        val b1 = digest[1].toInt() and 0xFF
        out[0] = HEX_CHARS[b0 ushr 4]
        out[1] = HEX_CHARS[b0 and 0x0F]
        out[2] = HEX_CHARS[b1 ushr 4]
        out[3] = HEX_CHARS[b1 and 0x0F]
        return String(out)
    }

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

        latestRequestedVideoId = cleanId
        val now = clockMs()
        var cachedSegments: List<Segment>? = null
        var inCooldown = false

        synchronized(cacheLock) {
            val cached = cache[cleanId]
            if (cached != null && cached.expiresAtMs > now) {
                cachedSegments = cached.segments
            } else if (now < globalBackoffUntilMs || (errorCooldownUntil[cleanId] ?: 0L) > now) {
                inCooldown = true
            } else {
                val pending = inFlight[cleanId]
                if (pending != null) {
                    pending.add(onResult)
                    return
                }
                inFlight[cleanId] = mutableListOf(onResult)
            }
        }

        // Invoke cached/cooldown callbacks OUTSIDE cacheLock to avoid lock contention or re-entrancy
        cachedSegments?.let {
            onResult(it)
            return
        }
        if (inCooldown) {
            onResult(emptyList())
            return
        }

        executor.execute {
            // Drop stale queued tasks immediately during rapid video/Shorts switching
            val isStaleBacklog = cleanId != latestRequestedVideoId && workQueue.isNotEmpty()
            val result = if (isStaleBacklog) null else fetchFromNetwork(cleanId)
            val completedAt = clockMs()

            val callbacks = synchronized(cacheLock) {
                if (result != null) {
                    cache[cleanId] = CacheEntry(result, completedAt + CACHE_TTL_MS)
                    errorCooldownUntil.remove(cleanId)
                } else if (!isStaleBacklog) {
                    errorCooldownUntil[cleanId] = completedAt + ERROR_COOLDOWN_MS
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
        var shouldDisconnect = false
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
                HttpURLConnection.HTTP_NOT_FOUND -> {
                    drainErrorStream(conn)
                    emptyList()
                }
                HttpURLConnection.HTTP_OK -> {
                    val isGzip = conn.contentEncoding.equals("gzip", ignoreCase = true)
                    val rawStream: InputStream = if (isGzip) {
                        GZIPInputStream(BufferedInputStream(conn.inputStream))
                    } else {
                        BufferedInputStream(conn.inputStream)
                    }
                    val bounded = BoundedInputStream(rawStream, MAX_RESPONSE_BYTES)
                    val parsed = bounded.use { input ->
                        if (hasRealJsonReader) {
                            parseSegmentsFromJsonReader(videoId, InputStreamReader(input, Charsets.UTF_8))
                        } else {
                            val body = readAllUtf8(input)
                            parseSegmentsWithOrgJson(videoId, body)
                        }
                    }
                    if (bounded.truncated) {
                        shouldDisconnect = true
                        null
                    } else {
                        parsed
                    }
                }
                429 -> {
                    drainErrorStream(conn)
                    val retryMs = parseRetryAfterMs(conn.getHeaderField("Retry-After")) ?: RATE_LIMIT_BACKOFF_MS
                    globalBackoffUntilMs = clockMs() + retryMs
                    null
                }
                else -> {
                    drainErrorStream(conn)
                    if (code in 400..499) emptyList() else null
                }
            }
        } catch (_: Exception) {
            shouldDisconnect = true
            null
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

    private fun readAllUtf8(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            out.write(buf, 0, read)
        }
        return out.toString("UTF-8")
    }

    fun parseSegmentsResponse(targetVideoId: String, rawJson: String): List<Segment> {
        if (rawJson.isBlank()) return emptyList()
        return if (hasRealJsonReader) {
            try {
                parseSegmentsFromJsonReader(targetVideoId, StringReader(rawJson))
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            parseSegmentsWithOrgJson(targetVideoId, rawJson)
        }
    }

    private fun parseSegmentsFromJsonReader(targetVideoId: String, reader: Reader): List<Segment> {
        val matched = mutableListOf<Segment>()
        JsonReader(reader).use { jr ->
            if (jr.peek() != JsonToken.BEGIN_ARRAY) return emptyList()
            jr.beginArray()
            while (jr.hasNext()) {
                if (jr.peek() != JsonToken.BEGIN_OBJECT) {
                    jr.skipValue()
                    continue
                }
                jr.beginObject()
                var videoId: String? = null
                var candidateSegments: MutableList<Segment>? = null
                while (jr.hasNext()) {
                    when (jr.nextName()) {
                        "videoID" -> videoId = nextStringOrNull(jr)
                        "segments" -> {
                            if (videoId != null && videoId != targetVideoId) {
                                jr.skipValue()
                            } else if (jr.peek() == JsonToken.BEGIN_ARRAY) {
                                candidateSegments = parseSegmentArray(jr)
                            } else {
                                jr.skipValue()
                            }
                        }
                        else -> jr.skipValue()
                    }
                }
                jr.endObject()
                if (videoId == targetVideoId && candidateSegments != null) {
                    matched.addAll(candidateSegments)
                }
            }
            jr.endArray()
        }
        matched.sortBy { it.startSec }
        return matched
    }

    private fun parseSegmentArray(jr: JsonReader): MutableList<Segment> {
        val list = mutableListOf<Segment>()
        jr.beginArray()
        while (jr.hasNext()) {
            if (jr.peek() != JsonToken.BEGIN_OBJECT) {
                jr.skipValue()
                continue
            }
            jr.beginObject()
            var actionType = "skip"
            var category = "sponsor"
            var uuid: String? = null
            var start = Double.NaN
            var end = Double.NaN
            while (jr.hasNext()) {
                when (jr.nextName()) {
                    "actionType" -> actionType = nextStringOrDefault(jr, "skip")
                    "category" -> category = nextStringOrDefault(jr, "sponsor")
                    "UUID" -> uuid = nextStringOrNull(jr)
                    "segment" -> {
                        if (jr.peek() == JsonToken.BEGIN_ARRAY) {
                            jr.beginArray()
                            var idx = 0
                            while (jr.hasNext()) {
                                if (jr.peek() == JsonToken.NUMBER) {
                                    val d = jr.nextDouble()
                                    if (idx == 0) start = d else if (idx == 1) end = d
                                } else {
                                    jr.skipValue()
                                }
                                idx++
                            }
                            jr.endArray()
                        } else {
                            jr.skipValue()
                        }
                    }
                    else -> jr.skipValue()
                }
            }
            jr.endObject()
            if (actionType == "skip" && start.isFinite() && end.isFinite() && start >= 0.0 && end > start) {
                val resolvedUuid = if (!uuid.isNullOrEmpty()) uuid else "$category:$start:$end"
                list.add(
                    Segment(
                        uuid = resolvedUuid,
                        category = category,
                        startSec = start,
                        endSec = end,
                        actionType = actionType
                    )
                )
            }
        }
        jr.endArray()
        return list
    }

    private fun nextStringOrNull(jr: JsonReader): String? {
        return if (jr.peek() == JsonToken.STRING) {
            jr.nextString()
        } else {
            jr.skipValue()
            null
        }
    }

    private fun nextStringOrDefault(jr: JsonReader, default: String): String {
        return nextStringOrNull(jr) ?: default
    }

    private fun parseSegmentsWithOrgJson(targetVideoId: String, rawJson: String): List<Segment> {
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
            errorCooldownUntil.clear()
        }
        globalBackoffUntilMs = 0L
    }
}
