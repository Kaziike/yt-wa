package com.kaz.litetube.network

import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

object UrlUtils {

    data class ParsedHttpUrl(
        val scheme: String,
        val host: String,
        val path: String,
        val query: String?
    )

    private val VIDEO_ID_REGEX = Regex("^[a-zA-Z0-9_-]{6,32}$")
    private val TIMESTAMP_PARAM_REGEX = Regex("^[0-9]{1,9}s?$")

    private val ALLOWED_IN_APP_DOMAINS = listOf(
        "youtube.com",
        "youtu.be",
        "youtube-nocookie.com",
        "google.com",
        "gstatic.com",
        "ggpht.com",
        "ytimg.com",
        "recaptcha.net"
    )

    private val GOOGLE_REGIONAL_DOMAIN_REGEX =
        Regex("^(?:[a-z0-9-]+\\.)*google\\.(?:com|[a-z]{2}|com\\.[a-z]{2}|co\\.[a-z]{2})$")

    fun parseHttpUrl(rawUrl: String?): ParsedHttpUrl? {
        if (rawUrl.isNullOrBlank()) return null
        val trimmed = rawUrl.trim()
        if (containsControlChar(trimmed)) return null

        val schemeIdx = trimmed.indexOf("://")
        if (schemeIdx <= 0) return null

        val scheme = trimmed.substring(0, schemeIdx).lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null

        val authorityStart = schemeIdx + 3
        if (authorityStart >= trimmed.length) return null

        var authorityEnd = trimmed.length
        for (i in authorityStart until trimmed.length) {
            val c = trimmed[i]
            // Reject backslashes and spaces inside authority to prevent WHATWG authority confusion
            if (c == '\\' || c == ' ') return null
            if (c == '/' || c == '?' || c == '#') {
                authorityEnd = i
                break
            }
        }

        val authority = trimmed.substring(authorityStart, authorityEnd)
        // Reject userinfo (@) in authority to prevent host-spoofing bypasses
        if (authority.isEmpty() || authority.contains('@')) return null

        val rawHost = if (authority.startsWith("[")) {
            val closeBracket = authority.indexOf(']')
            if (closeBracket <= 1) return null
            val afterBracket = authority.substring(closeBracket + 1)
            if (afterBracket.isNotEmpty()) {
                if (!afterBracket.startsWith(":") || !isValidPort(afterBracket.substring(1))) return null
            }
            authority.substring(0, closeBracket + 1)
        } else {
            val colonIdx = authority.indexOf(':')
            if (colonIdx >= 0) {
                if (authority.indexOf(':', colonIdx + 1) >= 0) return null
                if (!isValidPort(authority.substring(colonIdx + 1))) return null
                authority.substring(0, colonIdx)
            } else {
                authority
            }
        }

        val host = rawHost.trimEnd('.').lowercase(Locale.ROOT)
        if (!isValidHost(host)) return null

        var path = "/"
        var query: String? = null
        if (authorityEnd < trimmed.length) {
            val rest = trimmed.substring(authorityEnd).substringBefore('#')
            val qIdx = rest.indexOf('?')
            if (qIdx >= 0) {
                val rawPath = rest.substring(0, qIdx)
                path = if (rawPath.isEmpty()) "/" else rawPath
                query = rest.substring(qIdx + 1)
            } else if (rest.isNotEmpty()) {
                path = rest
            }
        }

        return ParsedHttpUrl(scheme = scheme, host = host, path = path, query = query)
    }

    private fun containsControlChar(value: String): Boolean {
        for (i in 0 until value.length) {
            val c = value[i]
            if (c <= '\u001F' || c == '\u007F') return true
        }
        return false
    }

    private fun isValidPort(portStr: String): Boolean {
        if (portStr.isEmpty() || portStr.length > 5) return false
        for (i in 0 until portStr.length) {
            if (portStr[i] !in '0'..'9') return false
        }
        val port = portStr.toIntOrNull() ?: return false
        return port in 1..65535
    }

    private fun isValidHost(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (host.startsWith("[") && host.endsWith("]")) {
            val inner = host.substring(1, host.length - 1)
            return inner.isNotEmpty() && inner.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' }
        }
        if (host.startsWith('.') || host.contains("..")) return false
        val labels = host.split('.')
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return false
            if (label.startsWith('-') || label.endsWith('-')) return false
            for (i in 0 until label.length) {
                val c = label[i]
                val valid = (c in 'a'..'z') || (c in '0'..'9') || c == '-'
                if (!valid) return false
            }
        }
        return true
    }

    fun isValidVideoId(videoId: String?): Boolean {
        if (videoId.isNullOrBlank()) return false
        return VIDEO_ID_REGEX.matches(videoId.trim())
    }

    fun isYouTubeHost(host: String): Boolean {
        val h = host.lowercase(Locale.ROOT)
        return h == "youtube.com" || h.endsWith(".youtube.com") || h == "youtu.be"
    }

    fun isYouTubeUrl(rawUrl: String?): Boolean {
        val parsed = parseHttpUrl(rawUrl) ?: return false
        return parsed.scheme == "https" && isYouTubeHost(parsed.host)
    }

    fun isAllowedInAppHost(host: String): Boolean {
        val h = host.lowercase(Locale.ROOT)
        if (ALLOWED_IN_APP_DOMAINS.any { domain -> h == domain || h.endsWith(".$domain") }) {
            return true
        }
        return GOOGLE_REGIONAL_DOMAIN_REGEX.matches(h)
    }

    fun normalizeInAppUrl(rawUrl: String?): String? {
        val parsed = parseHttpUrl(rawUrl) ?: return null
        if (!isAllowedInAppHost(parsed.host)) return null
        if (isYouTubeHost(parsed.host) && parsed.path.equals("/redirect", ignoreCase = true)) {
            return null
        }
        if (parsed.path.contains('\\')) return null
        val safePath = if (parsed.path.startsWith("/")) parsed.path else "/${parsed.path}"
        val querySuffix = if (!parsed.query.isNullOrEmpty()) "?${parsed.query}" else ""
        return "https://${parsed.host}$safePath$querySuffix"
    }

    fun getQueryParameter(query: String?, key: String): String? {
        if (query.isNullOrEmpty()) return null
        val prefix = "$key="
        for (pair in query.split('&')) {
            if (pair.startsWith(prefix)) {
                val encoded = pair.substring(prefix.length)
                return try {
                    URLDecoder.decode(encoded, "UTF-8")
                } catch (_: Exception) {
                    encoded
                }
            }
        }
        return null
    }

    fun unwrapYouTubeRedirect(rawUrl: String?): String? {
        val parsed = parseHttpUrl(rawUrl) ?: return null
        if (!isYouTubeHost(parsed.host)) return null
        if (!parsed.path.equals("/redirect", ignoreCase = true)) return null
        val target = getQueryParameter(parsed.query, "q") ?: return null
        val targetParsed = parseHttpUrl(target) ?: return null
        // Avoid self-redirect loop back into LiteTube if redirect target is itself a YouTube host
        if (isYouTubeHost(targetParsed.host)) return null
        return if (targetParsed.scheme == "http" || targetParsed.scheme == "https") target.trim() else null
    }

    fun isYouTubeWatchUrl(rawUrl: String?): Boolean = normalizeWatchUrl(rawUrl) != null

    fun normalizeWatchUrl(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        val trimmed = rawUrl.trim()
        if (trimmed.startsWith("//") || containsControlChar(trimmed)) return null
        val candidate = if (trimmed.startsWith("/")) "https://m.youtube.com$trimmed" else trimmed

        val parsed = parseHttpUrl(candidate) ?: return null
        if (!isYouTubeHost(parsed.host)) return null

        val lowerPath = parsed.path.lowercase(Locale.ROOT)
        if (lowerPath.contains("/shorts/")) return null

        if (parsed.host == "youtu.be") {
            val id = parsed.path.trim('/').substringBefore('/')
            if (!isValidVideoId(id)) return null
            val listParam = getQueryParameter(parsed.query, "list")?.trim()
            val listSuffix = if (!listParam.isNullOrBlank()) {
                "&list=${URLEncoder.encode(listParam, "UTF-8")}"
            } else {
                ""
            }
            val timeParam = getQueryParameter(parsed.query, "t")?.trim()
            val timeSuffix = if (!timeParam.isNullOrBlank() && TIMESTAMP_PARAM_REGEX.matches(timeParam)) {
                "&t=$timeParam"
            } else {
                ""
            }
            return "https://m.youtube.com/watch?v=$id$listSuffix$timeSuffix"
        }

        if (lowerPath == "/watch" || lowerPath.startsWith("/watch/")) {
            val v = getQueryParameter(parsed.query, "v")?.trim()
            if (!isValidVideoId(v)) return null
            val querySuffix = if (!parsed.query.isNullOrBlank()) "?${parsed.query}" else ""
            return "https://m.youtube.com${parsed.path}$querySuffix"
        }

        return null
    }

    fun extractVideoId(rawUrl: String?): String {
        val parsed = parseHttpUrl(rawUrl) ?: return ""
        if (!isYouTubeHost(parsed.host)) return ""

        val v = getQueryParameter(parsed.query, "v")?.trim()
        if (isValidVideoId(v)) return v!!

        val segments = parsed.path.trim('/').split('/').filter { it.isNotEmpty() }
        val shortsIdx = segments.indexOfFirst { it.equals("shorts", ignoreCase = true) }
        if (shortsIdx >= 0 && shortsIdx + 1 < segments.size) {
            val candidate = segments[shortsIdx + 1].trim()
            if (isValidVideoId(candidate)) return candidate
        }

        if (parsed.host == "youtu.be" && segments.isNotEmpty()) {
            val candidate = segments[0].trim()
            if (isValidVideoId(candidate)) return candidate
        }
        return ""
    }
}
