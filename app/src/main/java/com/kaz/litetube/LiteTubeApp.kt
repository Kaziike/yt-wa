package com.kaz.litetube

import android.app.Application
import android.os.Handler
import android.os.Looper
import com.kaz.litetube.network.AdBlockEngine
import com.kaz.litetube.network.WebAssetRepository
import com.kaz.litetube.network.WebResourceCacheManager
import com.kaz.litetube.settings.AppSettings

class LiteTubeApp : Application() {

    companion object {
        private const val LEGACY_CACHE_CLEANUP_DELAY_MS = 5000L
    }

    override fun onCreate() {
        super.onCreate()
        val appContext = applicationContext

        // Warm settings, adblock rules, and scriptlet/CSS assets off the cold-start UI thread
        Thread({
            try {
                AppSettings.warmup(appContext)
                AdBlockEngine.isEnabled = AppSettings.isAdBlockEnabled(appContext)
                WebResourceCacheManager.isEnabled = AppSettings.isPreloadCacheEnabled(appContext)
                AdBlockEngine.init(appContext)
                WebAssetRepository.init(appContext)
            } catch (_: Throwable) {}
        }, "LiteTube-Warmup").apply {
            isDaemon = true
            start()
        }

        // One-time deferred cleanup of legacy yt_static_cache/ directory after startup settles
        Handler(Looper.getMainLooper()).postDelayed({
            Thread({
                try {
                    WebResourceCacheManager.clearLegacyDiskCache(appContext)
                } catch (_: Throwable) {}
            }, "LiteTube-LegacyCacheClean").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
                start()
            }
        }, LEGACY_CACHE_CLEANUP_DELAY_MS)
    }
}
