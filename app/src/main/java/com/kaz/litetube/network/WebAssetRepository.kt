package com.kaz.litetube.network

import android.content.Context
import android.util.Base64
import android.util.Log

object WebAssetRepository {
    private const val TAG = "WebAssetRepository"

    @Volatile
    private var loaded = false

    var coreBridgeJs: String = ""
        private set
    var pipControllerJs: String = ""
        private set
    var youtubeDefuserJs: String = ""
        private set
    var browseInterceptorJs: String = ""
        private set
    var sponsorBlockJs: String = ""
        private set
    var returnDislikeJs: String = ""
        private set
    var downloadButtonJs: String = ""
        private set
    var injectBaseUxCssJs: String = ""
        private set
    var injectCosmeticCssJs: String = ""
        private set
    var injectPlayerUiCssJs: String = ""
        private set

    const val REMOVE_COSMETIC_CSS_JS =
        "(function(){var s=document.getElementById('__brave_cosmetic_style');if(s&&s.parentNode)s.parentNode.removeChild(s);})();"

    fun init(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val app = context.applicationContext
            coreBridgeJs = readAssetText(app, "scriptlets/yt_core_bridge.js")
            pipControllerJs = readAssetText(app, "scriptlets/pip_controller.js")
            youtubeDefuserJs = readAssetText(app, "scriptlets/youtube_defuser.js")
            browseInterceptorJs = readAssetText(app, "scriptlets/browse_interceptor.js")
            sponsorBlockJs = readAssetText(app, "scriptlets/sponsorblock.js")
            returnDislikeJs = readAssetText(app, "scriptlets/return_dislike.js")
            downloadButtonJs = readAssetText(app, "scriptlets/download_button.js")

            val baseUxCss = readAssetText(app, "filters/base_ux.css")
            if (baseUxCss.isNotEmpty()) {
                injectBaseUxCssJs = buildTrustedCssInjector("__brave_base_ux_style", baseUxCss, conditionalAdblock = false)
            }

            val cosmeticCss = readAssetText(app, "filters/cosmetic_rules.css")
            if (cosmeticCss.isNotEmpty()) {
                injectCosmeticCssJs = buildTrustedCssInjector("__brave_cosmetic_style", cosmeticCss, conditionalAdblock = true)
            }

            val playerUiCss = readAssetText(app, "filters/player_ui.css")
            if (playerUiCss.isNotEmpty()) {
                injectPlayerUiCssJs = buildTrustedCssInjector("__brave_player_ui_style", playerUiCss, conditionalAdblock = false)
            }

            loaded = true
        }
    }

    private fun readAssetText(context: Context, path: String): String {
        return try {
            context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read asset $path: ${e.message}")
            ""
        }
    }

    private fun buildTrustedCssInjector(
        styleId: String,
        rawCss: String,
        conditionalAdblock: Boolean
    ): String {
        val encoded = Base64.encodeToString(rawCss.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val guard = if (conditionalAdblock) {
            "if(window.__liteTube && window.__liteTube.state.settings.adblock === false) return true;"
        } else {
            ""
        }
        return """
            (function() {
                var decodedCss = null;
                function getCssText() {
                    if (decodedCss !== null) return decodedCss;
                    var bin = window.atob('$encoded');
                    var bytes = new Uint8Array(bin.length);
                    for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
                    decodedCss = (window.TextDecoder ? new TextDecoder('utf-8').decode(bytes) : bin);
                    return decodedCss;
                }
                function mountStyle(moveToEnd) {
                    try {
                        $guard
                        var target = document.head || document.documentElement;
                        if (!target) return false;
                        var style = document.getElementById('$styleId');
                        if (!style) {
                            style = document.createElement('style');
                            style.id = '$styleId';
                            style.type = 'text/css';
                            style.textContent = getCssText();
                        }
                        if (style.parentNode !== target || (moveToEnd && style !== target.lastElementChild)) {
                            target.appendChild(style);
                        }
                        return true;
                    } catch (e) {
                        return false;
                    }
                }
                var mounted = mountStyle(!!document.head);
                var obs = null;
                if (!document.head && window.MutationObserver) {
                    obs = new MutationObserver(function() {
                        if (document.head) {
                            obs.disconnect();
                            obs = null;
                            mountStyle(true);
                        } else if (!mounted && document.documentElement) {
                            mounted = mountStyle(false);
                            obs.disconnect();
                            obs.observe(document.documentElement, { childList: true });
                        }
                    });
                    obs.observe(document.documentElement || document, { childList: true });
                }
                if (document.readyState === 'loading') {
                    document.addEventListener('DOMContentLoaded', function() {
                        if (obs) {
                            obs.disconnect();
                            obs = null;
                        }
                        mountStyle(true);
                    }, { once: true });
                }
            })();
        """.trimIndent()
    }
}
