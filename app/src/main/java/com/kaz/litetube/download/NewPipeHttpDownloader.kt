package com.kaz.litetube.download

import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

class NewPipeHttpDownloader private constructor() : Downloader() {

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

        private const val CONNECT_TIMEOUT_MS = 12000
        private const val READ_TIMEOUT_MS = 20000
        private const val MAX_RESPONSE_BODY_BYTES = 10 * 1024 * 1024

        @Volatile
        private var initialized = false

        val instance: NewPipeHttpDownloader by lazy { NewPipeHttpDownloader() }

        fun ensureInitialized() {
            if (initialized) return
            synchronized(this) {
                if (initialized) return
                NewPipe.init(instance)
                initialized = true
            }
        }
    }

    @Throws(IOException::class, ReCaptchaException::class)
    override fun execute(request: Request): Response {
        val httpMethod = request.httpMethod()
        val url = request.url()
        val headers = request.headers()
        val dataToSend = request.dataToSend()

        var conn: HttpURLConnection? = null
        var drainedCleanly = false
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = httpMethod
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept-Encoding", "gzip")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            }

            for ((headerName, values) in headers) {
                if (headerName.isNullOrBlank() || values.isNullOrEmpty()) continue
                // Keep Accept-Encoding pinned to gzip so we never receive unhandled encodings (br/zstd)
                if (headerName.equals("Accept-Encoding", ignoreCase = true)) continue
                conn.setRequestProperty(headerName, values[0])
                for (i in 1 until values.size) {
                    conn.addRequestProperty(headerName, values[i])
                }
            }

            if (dataToSend != null && (dataToSend.isNotEmpty() || httpMethod.equals("POST", ignoreCase = true))) {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(dataToSend.size)
                conn.outputStream.use { out ->
                    out.write(dataToSend)
                    out.flush()
                }
            }

            val code = conn.responseCode
            if (code == 429) {
                try { conn.errorStream?.close() } catch (_: Exception) {}
                throw ReCaptchaException("reCaptcha Challenge requested", url)
            }

            val responseMessage = conn.responseMessage ?: ""
            val latestUrl = conn.url?.toString() ?: url
            val responseHeaders = LinkedHashMap<String, List<String>>()
            conn.headerFields?.forEach { (key, value) ->
                if (key != null && value != null) {
                    responseHeaders[key] = value
                }
            }

            val rawStream = if (code in 200..399) {
                conn.inputStream
            } else {
                conn.errorStream
            }

            val body = if (rawStream != null) {
                val isGzip = conn.contentEncoding.equals("gzip", ignoreCase = true)
                val decodedStream = if (isGzip) {
                    GZIPInputStream(BufferedInputStream(rawStream))
                } else {
                    BufferedInputStream(rawStream)
                }
                decodedStream.use { input ->
                    val baos = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var totalRead = 0
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        totalRead += read
                        if (totalRead > MAX_RESPONSE_BODY_BYTES) {
                            throw IOException("Phản hồi máy chủ vượt quá giới hạn cho phép ($MAX_RESPONSE_BODY_BYTES bytes)")
                        }
                        baos.write(buf, 0, read)
                    }
                    baos.toString("UTF-8")
                }
            } else {
                ""
            }

            // Closing the fully drained stream returns the socket to Android's HTTP/1.1 Keep-Alive pool.
            drainedCleanly = true
            return Response(code, responseMessage, responseHeaders, body, latestUrl)
        } finally {
            if (!drainedCleanly) {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
    }
}
