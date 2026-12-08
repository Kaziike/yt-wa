package com.kaz.litetube.network

import android.content.Context
import android.net.Uri
import android.util.Log
import java.util.Locale

object AdBlockEngine {
    private const val TAG = "AdBlockEngine"
    private const val GOOGLEVIDEO_SUFFIX = ".googlevideo.com"
    private const val VIDEO_AD_STATS_HOST = "video-ad-stats.googlevideo.com"

    data class RuleSnapshot(
        val blockedDomains: Set<String>,
        val hostPathRules: Map<String, List<String>>,
        val globalPathPatterns: List<String>
    )

    private val DEFAULT_GLOBAL_PATHS = listOf(
        "/api/stats/ads",
        "/pagead/",
        "/youtubei/v1/log_event"
    )

    @Volatile
    var isEnabled: Boolean = true

    @Volatile
    private var snapshot: RuleSnapshot = RuleSnapshot(
        blockedDomains = emptySet(),
        hostPathRules = emptyMap(),
        globalPathPatterns = DEFAULT_GLOBAL_PATHS
    )

    @Volatile
    private var initialized: Boolean = false

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            try {
                val parsed = context.assets.open("filters/blocked_domains.txt")
                    .bufferedReader(Charsets.UTF_8)
                    .useLines { lines -> parseRules(lines) }
                snapshot = parsed
                initialized = true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load adblock rules: ${e.message}")
            }
        }
    }

    internal fun parseRules(lines: Sequence<String>): RuleSnapshot {
        val domains = HashSet<String>()
        val hostPaths = HashMap<String, MutableList<String>>()

        for (rawLine in lines) {
            var cleaned = rawLine.substringBefore('#').trim().lowercase(Locale.ROOT)
            if (cleaned.isEmpty()) continue

            cleaned = cleaned.removePrefix("||")
                .removePrefix("https://")
                .removePrefix("http://")
                .trimEnd('^')
                .trim()

            if (cleaned.isEmpty()) continue

            val slashIdx = cleaned.indexOf('/')
            if (slashIdx < 0) {
                val domain = cleaned.trimStart('.').trimEnd('.')
                if (domain.isNotEmpty()) domains.add(domain)
            } else {
                val domain = cleaned.substring(0, slashIdx).trimStart('.').trimEnd('.')
                val pathPattern = cleaned.substring(slashIdx)
                if (domain.isNotEmpty() && pathPattern.length > 1) {
                    hostPaths.getOrPut(domain) { ArrayList() }.add(pathPattern)
                }
            }
        }

        val immutableHostPaths = hostPaths.mapValues { (_, list) -> list.toList() }
        return RuleSnapshot(
            blockedDomains = domains.toSet(),
            hostPathRules = immutableHostPaths,
            globalPathPatterns = DEFAULT_GLOBAL_PATHS
        )
    }

    internal fun setSnapshotForTesting(customSnapshot: RuleSnapshot) {
        snapshot = customSnapshot
        initialized = true
    }

    fun isBlocked(uri: Uri?): Boolean {
        if (!isEnabled || uri == null) return false
        val scheme = uri.scheme ?: return false
        if (!scheme.equals("https", ignoreCase = true) && !scheme.equals("http", ignoreCase = true)) {
            return false
        }
        return isBlockedHostAndPath(uri.host, uri.path)
    }

    fun isBlocked(url: String): Boolean {
        if (!isEnabled || url.isEmpty()) return false
        val parsed = UrlUtils.parseHttpUrl(url) ?: return false
        return isBlockedHostAndPath(parsed.host, parsed.path)
    }

    internal fun isBlockedHostAndPath(rawHost: String?, rawPath: String?): Boolean {
        if (!isEnabled || rawHost.isNullOrEmpty()) return false
        val host = normalizeHostFast(rawHost) ?: return false
        val path = if (rawPath.isNullOrEmpty()) "/" else rawPath
        val snap = snapshot

        // Zero-allocation fast-path for high-frequency media stream chunks on *.googlevideo.com
        if (path == "/videoplayback" &&
            host.endsWith(GOOGLEVIDEO_SUFFIX) &&
            host != VIDEO_AD_STATS_HOST
        ) {
            if (!snap.blockedDomains.contains(host) &&
                !snap.blockedDomains.contains("googlevideo.com") &&
                snap.hostPathRules[host] == null &&
                snap.hostPathRules["googlevideo.com"] == null
            ) {
                return false
            }
        }

        // Fast-path for common static/thumbnail CDNs (still respects explicit snapshot rules)
        if ((host == "i.ytimg.com" || host == "s.ytimg.com" || host == "fonts.gstatic.com") &&
            !snap.blockedDomains.contains(host) &&
            snap.hostPathRules[host] == null &&
            (path.startsWith("/vi/") || path.startsWith("/s/") || path.startsWith("/yts/"))
        ) {
            val parent = host.substring(host.indexOf('.') + 1)
            if (!snap.blockedDomains.contains(parent) && snap.hostPathRules[parent] == null) {
                return false
            }
        }

        var cursor = host
        while (cursor.isNotEmpty()) {
            if (snap.blockedDomains.contains(cursor)) return true
            val pathRules = snap.hostPathRules[cursor]
            if (pathRules != null) {
                for (i in pathRules.indices) {
                    if (path.contains(pathRules[i], ignoreCase = true)) return true
                }
            }
            val dotIdx = cursor.indexOf('.')
            if (dotIdx < 0 || dotIdx + 1 >= cursor.length) break
            cursor = cursor.substring(dotIdx + 1)
        }

        val globalPatterns = snap.globalPathPatterns
        for (i in globalPatterns.indices) {
            if (path.contains(globalPatterns[i], ignoreCase = true)) return true
        }

        return false
    }

    private fun normalizeHostFast(rawHost: String): String? {
        var end = rawHost.length
        while (end > 0 && rawHost[end - 1] == '.') {
            end--
        }
        if (end <= 0) return null

        var hasUpper = false
        for (i in 0 until end) {
            val c = rawHost[i]
            if (c in 'A'..'Z') {
                hasUpper = true
                break
            }
        }
        return when {
            !hasUpper && end == rawHost.length -> rawHost
            !hasUpper -> rawHost.substring(0, end)
            else -> rawHost.substring(0, end).lowercase(Locale.ROOT)
        }
    }
}
