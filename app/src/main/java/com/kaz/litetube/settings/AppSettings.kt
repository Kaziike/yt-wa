package com.kaz.litetube.settings

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import com.kaz.litetube.network.WebResourceCacheManager
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

object AppSettings {
    private const val PREFS_NAME = "youtube_lite_prefs"

    private const val KEY_ADBLOCK = "adblock_enabled"
    private const val KEY_SPONSORBLOCK = "sponsorblock_enabled"
    private const val KEY_RETURN_DISLIKE = "return_dislike_enabled"
    private const val KEY_AMBIENT_BLUR = "ambient_blur_px"
    private const val KEY_BACKGROUND_PLAY = "background_play_enabled"
    private const val KEY_AUTO_PIP = "auto_pip_enabled"
    private const val KEY_PRELOAD_CACHE = "preload_cache_enabled"

    const val MIN_AMBIENT_BLUR_PX = 0
    const val MAX_AMBIENT_BLUR_PX = 120
    const val DEFAULT_AMBIENT_BLUR_PX = 25

    // 4.5 GiB threshold cleanly covers 4 GB budget devices (e.g. Samsung A05, Honor X7d)
    private const val LOW_MEMORY_THRESHOLD_BYTES = 4_831_838_208L
    private const val MAX_FOLDER_TRAVERSAL_DEPTH = 16
    private const val PROTECTED_DOWNLOAD_TMP_DIR = "dl_tmp"

    private data class Snapshot(
        val adblock: Boolean,
        val sponsorBlock: Boolean,
        val returnDislike: Boolean,
        val ambientBlur: Int,
        val backgroundPlay: Boolean,
        val autoPip: Boolean,
        val preloadCache: Boolean,
        val json: String
    )

    private val diskExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LiteTube-SettingsDisk").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()

    @Volatile
    private var cachedSnapshot: Snapshot? = null

    @Volatile
    private var cachedLowMemoryDevice: Boolean? = null

    private fun getPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun warmup(context: Context) {
        val app = context.applicationContext
        isLowMemoryDevice(app)
        getSnapshot(app)
    }

    fun isLowMemoryDevice(context: Context): Boolean {
        cachedLowMemoryDevice?.let { return it }
        val detected = try {
            val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am == null) {
                false
            } else if (am.isLowRamDevice) {
                true
            } else {
                val memInfo = ActivityManager.MemoryInfo()
                am.getMemoryInfo(memInfo)
                memInfo.totalMem in 1L..LOW_MEMORY_THRESHOLD_BYTES
            }
        } catch (_: Exception) {
            false
        }
        cachedLowMemoryDevice = detected
        return detected
    }

    fun getDefaultAmbientBlurPx(context: Context): Int =
        if (isLowMemoryDevice(context)) 0 else DEFAULT_AMBIENT_BLUR_PX

    private fun getSnapshot(context: Context): Snapshot {
        cachedSnapshot?.let { return it }
        synchronized(stateLock) {
            cachedSnapshot?.let { return it }
            val app = context.applicationContext
            val prefs = getPrefs(app)
            val adblock = safeGetBoolean(prefs, KEY_ADBLOCK, true)
            val sponsorBlock = safeGetBoolean(prefs, KEY_SPONSORBLOCK, true)
            val returnDislike = safeGetBoolean(prefs, KEY_RETURN_DISLIKE, true)
            val defaultBlur = getDefaultAmbientBlurPx(app)
            val ambientBlur = safeGetInt(prefs, KEY_AMBIENT_BLUR, defaultBlur)
                .coerceIn(MIN_AMBIENT_BLUR_PX, MAX_AMBIENT_BLUR_PX)
            val backgroundPlay = safeGetBoolean(prefs, KEY_BACKGROUND_PLAY, true)
            val autoPip = safeGetBoolean(prefs, KEY_AUTO_PIP, true)
            val preloadCache = safeGetBoolean(prefs, KEY_PRELOAD_CACHE, true)
            return buildSnapshot(
                adblock = adblock,
                sponsorBlock = sponsorBlock,
                returnDislike = returnDislike,
                ambientBlur = ambientBlur,
                backgroundPlay = backgroundPlay,
                autoPip = autoPip,
                preloadCache = preloadCache
            ).also { cachedSnapshot = it }
        }
    }

    private fun buildSnapshot(
        adblock: Boolean,
        sponsorBlock: Boolean,
        returnDislike: Boolean,
        ambientBlur: Int,
        backgroundPlay: Boolean,
        autoPip: Boolean,
        preloadCache: Boolean
    ): Snapshot {
        val json = JSONObject().apply {
            put("adblock", adblock)
            put("sponsorBlock", sponsorBlock)
            put("returnDislike", returnDislike)
            put("ambientBlur", ambientBlur)
            put("backgroundPlay", backgroundPlay)
            put("autoPip", autoPip)
            put("preloadCache", preloadCache)
        }.toString()
        return Snapshot(
            adblock = adblock,
            sponsorBlock = sponsorBlock,
            returnDislike = returnDislike,
            ambientBlur = ambientBlur,
            backgroundPlay = backgroundPlay,
            autoPip = autoPip,
            preloadCache = preloadCache,
            json = json
        )
    }

    private fun updateSnapshot(context: Context, transform: (Snapshot) -> Snapshot) {
        synchronized(stateLock) {
            val current = getSnapshot(context)
            val updated = transform(current)
            cachedSnapshot = buildSnapshot(
                adblock = updated.adblock,
                sponsorBlock = updated.sponsorBlock,
                returnDislike = updated.returnDislike,
                ambientBlur = updated.ambientBlur,
                backgroundPlay = updated.backgroundPlay,
                autoPip = updated.autoPip,
                preloadCache = updated.preloadCache
            )
        }
    }

    private fun safeGetBoolean(prefs: SharedPreferences, key: String, default: Boolean): Boolean {
        return try {
            if (!prefs.contains(key)) return default
            prefs.getBoolean(key, default)
        } catch (_: ClassCastException) {
            try { prefs.edit().remove(key).apply() } catch (_: Exception) {}
            default
        } catch (_: Exception) {
            default
        }
    }

    private fun safeGetInt(prefs: SharedPreferences, key: String, default: Int): Int {
        return try {
            if (!prefs.contains(key)) return default
            prefs.getInt(key, default)
        } catch (_: ClassCastException) {
            try { prefs.edit().remove(key).apply() } catch (_: Exception) {}
            default
        } catch (_: Exception) {
            default
        }
    }

    fun isAdBlockEnabled(context: Context): Boolean = getSnapshot(context).adblock

    fun setAdBlockEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_ADBLOCK, enabled).apply()
        updateSnapshot(context) { it.copy(adblock = enabled) }
    }

    fun isSponsorBlockEnabled(context: Context): Boolean = getSnapshot(context).sponsorBlock

    fun setSponsorBlockEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_SPONSORBLOCK, enabled).apply()
        updateSnapshot(context) { it.copy(sponsorBlock = enabled) }
    }

    fun isReturnDislikeEnabled(context: Context): Boolean = getSnapshot(context).returnDislike

    fun setReturnDislikeEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_RETURN_DISLIKE, enabled).apply()
        updateSnapshot(context) { it.copy(returnDislike = enabled) }
    }

    fun getAmbientBlurPx(context: Context): Int = getSnapshot(context).ambientBlur

    fun setAmbientBlurPx(context: Context, blurPx: Int) {
        val safe = blurPx.coerceIn(MIN_AMBIENT_BLUR_PX, MAX_AMBIENT_BLUR_PX)
        getPrefs(context).edit().putInt(KEY_AMBIENT_BLUR, safe).apply()
        updateSnapshot(context) { it.copy(ambientBlur = safe) }
    }

    fun isBackgroundPlayEnabled(context: Context): Boolean = getSnapshot(context).backgroundPlay

    fun setBackgroundPlayEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_BACKGROUND_PLAY, enabled).apply()
        updateSnapshot(context) { it.copy(backgroundPlay = enabled) }
    }

    fun isAutoPipEnabled(context: Context): Boolean = getSnapshot(context).autoPip

    fun setAutoPipEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_AUTO_PIP, enabled).apply()
        updateSnapshot(context) { it.copy(autoPip = enabled) }
    }

    fun isPreloadCacheEnabled(context: Context): Boolean = getSnapshot(context).preloadCache

    fun setPreloadCacheEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_PRELOAD_CACHE, enabled).apply()
        updateSnapshot(context) { it.copy(preloadCache = enabled) }
    }

    fun toJson(context: Context): String = getSnapshot(context).json

    fun getTotalCacheSizeBytes(context: Context): Long {
        val app = context.applicationContext
        var size = 0L
        try {
            app.cacheDir?.let { size += calculateFolderSize(it, depth = 0, skipTopLevelDownloadTmp = true) }
            app.externalCacheDir?.let { size += calculateFolderSize(it, depth = 0, skipTopLevelDownloadTmp = false) }
        } catch (_: Exception) {}
        return size
    }

    fun formatBytesToMb(bytes: Long): String {
        val mb = bytes.coerceAtLeast(0L).toDouble() / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB", mb)
    }

    fun computeFormattedCacheSizeAsync(context: Context, onResult: (String) -> Unit) {
        val app = context.applicationContext
        diskExecutor.execute {
            val formatted = formatBytesToMb(getTotalCacheSizeBytes(app))
            mainHandler.post { onResult(formatted) }
        }
    }

    fun clearAppCacheAsync(context: Context, onCleared: (String) -> Unit) {
        val app = context.applicationContext
        diskExecutor.execute {
            try {
                // Only remove LiteTube's legacy static cache directory; NEVER manually delete
                // Chromium's live cacheDir/WebView (cleared safely via webView.clearCache(true))
                // or download temp directories (dl_tmp).
                WebResourceCacheManager.clearLegacyDiskCache(app)
            } catch (_: Exception) {}
            val formatted = formatBytesToMb(getTotalCacheSizeBytes(app))
            mainHandler.post { onCleared(formatted) }
        }
    }

    private fun calculateFolderSize(dir: File, depth: Int, skipTopLevelDownloadTmp: Boolean): Long {
        if (depth > MAX_FOLDER_TRAVERSAL_DEPTH || !dir.exists()) return 0L
        var total = 0L
        val children = dir.listFiles() ?: return 0L
        for (child in children) {
            if (skipTopLevelDownloadTmp && depth == 0 && child.name == PROTECTED_DOWNLOAD_TMP_DIR) {
                continue
            }
            if (isSymlink(child)) continue
            total += if (child.isDirectory) {
                calculateFolderSize(child, depth + 1, skipTopLevelDownloadTmp = false)
            } else {
                child.length().coerceAtLeast(0L)
            }
        }
        return total
    }

    private fun isSymlink(file: File): Boolean {
        return try {
            val parentCanonical = file.parentFile?.canonicalFile ?: return false
            val fileInCanonicalParent = File(parentCanonical, file.name)
            fileInCanonicalParent.canonicalFile != fileInCanonicalParent.absoluteFile
        } catch (_: Exception) {
            true
        }
    }
}
