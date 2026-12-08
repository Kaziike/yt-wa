package com.kaz.litetube.network

import android.content.Context
import android.util.Log
import org.json.JSONObject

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

    private var quotedBaseUxCss: String = "\"\""
    private var quotedCosmeticCss: String = "\"\""
    private var quotedPlayerUiCss: String = "\"\""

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
                quotedBaseUxCss = quoteJsString(baseUxCss)
                injectBaseUxCssJs = buildTrustedCssInjector("__brave_base_ux_style", quotedBaseUxCss, conditionalAdblock = false)
            }

            val cosmeticCss = readAssetText(app, "filters/cosmetic_rules.css")
            if (cosmeticCss.isNotEmpty()) {
                quotedCosmeticCss = quoteJsString(cosmeticCss)
                injectCosmeticCssJs = buildTrustedCssInjector("__brave_cosmetic_style", quotedCosmeticCss, conditionalAdblock = true)
            }

            val playerUiCss = readAssetText(app, "filters/player_ui.css")
            if (playerUiCss.isNotEmpty()) {
                quotedPlayerUiCss = quoteJsString(playerUiCss)
                injectPlayerUiCssJs = buildTrustedCssInjector("__brave_player_ui_style", quotedPlayerUiCss, conditionalAdblock = false)
            }

            loaded = true
        }
    }

    /**
     * Builds a single top-frame-only document-start bundle combining bootstrap settings,
     * shared Trusted-Types-safe CSS injection, and all modular scriptlets.
     */
    fun buildDocumentStartBundle(isBrowseMode: Boolean, settingsJson: String): String {
        val safeSettingsJson = settingsJson.ifBlank { "{}" }
        return buildString(131072) {
            append("(function(){\n")
            append("if(window!==window.top)return;\n")
            append("window.__liteTubeIsBrowse=").append(isBrowseMode).append(";\n")
            append("window.__liteTubeInitialSettings=").append(safeSettingsJson).append(";\n")

            if (coreBridgeJs.isNotEmpty()) {
                append(coreBridgeJs).append("\n;\n")
            }

            appendSharedCssMounter(this, isBrowseMode)
            append("\n;\n")

            if (pipControllerJs.isNotEmpty()) {
                append(pipControllerJs).append("\n;\n")
            }
            if (youtubeDefuserJs.isNotEmpty()) {
                append(youtubeDefuserJs).append("\n;\n")
            }
            if (browseInterceptorJs.isNotEmpty()) {
                append(browseInterceptorJs).append("\n;\n")
            }
            if (sponsorBlockJs.isNotEmpty()) {
                append(sponsorBlockJs).append("\n;\n")
            }
            if (returnDislikeJs.isNotEmpty()) {
                append(returnDislikeJs).append("\n;\n")
            }
            if (downloadButtonJs.isNotEmpty()) {
                append(downloadButtonJs).append("\n;\n")
            }

            append("})();")
        }
    }

    private fun appendSharedCssMounter(sb: StringBuilder, isBrowseMode: Boolean) {
        sb.append("(function(){")
        sb.append("var sheets=[")
        var hasAny = false
        if (injectBaseUxCssJs.isNotEmpty()) {
            sb.append("{id:'__brave_base_ux_style',css:").append(quotedBaseUxCss).append(",ad:false}")
            hasAny = true
        }
        if (injectCosmeticCssJs.isNotEmpty()) {
            if (hasAny) sb.append(',')
            sb.append("{id:'__brave_cosmetic_style',css:").append(quotedCosmeticCss).append(",ad:true}")
            hasAny = true
        }
        if (!isBrowseMode && injectPlayerUiCssJs.isNotEmpty()) {
            if (hasAny) sb.append(',')
            sb.append("{id:'__brave_player_ui_style',css:").append(quotedPlayerUiCss).append(",ad:false}")
        }
        sb.append("];")
        sb.append(
            "function mountAll(){" +
                "try{" +
                "var target=document.head||document.documentElement;" +
                "if(!target)return false;" +
                "var adOn=!(window.__liteTube&&window.__liteTube.state&&window.__liteTube.state.settings&&window.__liteTube.state.settings.adblock===false);" +
                "for(var i=0;i<sheets.length;i++){" +
                "var s=sheets[i];" +
                "if(!s.css||(s.ad&&!adOn))continue;" +
                "var el=document.getElementById(s.id);" +
                "if(!el){" +
                "el=document.createElement('style');" +
                "el.id=s.id;" +
                "el.type='text/css';" +
                "el.textContent=s.css;" +
                "target.appendChild(el);" +
                "}else if(document.head&&el.parentNode!==document.head){" +
                "document.head.appendChild(el);" +
                "}" +
                "}" +
                "return !!document.head;" +
                "}catch(e){return false;}" +
                "}" +
                "if(!mountAll()&&window.MutationObserver){" +
                "var root=document.documentElement||document;" +
                "var obs=new MutationObserver(function(){" +
                "if(document.head){obs.disconnect();mountAll();}" +
                "else if(document.documentElement){mountAll();}" +
                "});" +
                "obs.observe(root,{childList:true});" +
                "}" +
                "})();"
        )
    }

    private fun readAssetText(context: Context, path: String): String {
        return try {
            context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read asset $path: ${e.message}")
            ""
        }
    }

    internal fun quoteJsString(raw: String): String {
        return JSONObject.quote(raw)
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
    }

    private fun buildTrustedCssInjector(
        styleId: String,
        quotedCss: String,
        conditionalAdblock: Boolean
    ): String {
        val guard = if (conditionalAdblock) {
            "if(window.__liteTube&&window.__liteTube.state&&window.__liteTube.state.settings&&window.__liteTube.state.settings.adblock===false)return true;"
        } else {
            ""
        }
        return "(function(){" +
            "var css=$quotedCss;" +
            "function mountStyle(){" +
            "try{" +
            guard +
            "var target=document.head||document.documentElement;" +
            "if(!target)return false;" +
            "var style=document.getElementById('$styleId');" +
            "if(!style){" +
            "style=document.createElement('style');" +
            "style.id='$styleId';" +
            "style.type='text/css';" +
            "style.textContent=css;" +
            "target.appendChild(style);" +
            "}else if(document.head&&style.parentNode!==document.head){" +
            "document.head.appendChild(style);" +
            "}" +
            "return !!document.head;" +
            "}catch(e){return false;}" +
            "}" +
            "if(!mountStyle()&&window.MutationObserver){" +
            "var root=document.documentElement||document;" +
            "var obs=new MutationObserver(function(){" +
            "if(document.head){obs.disconnect();mountStyle();}" +
            "else if(document.documentElement){mountStyle();}" +
            "});" +
            "obs.observe(root,{childList:true});" +
            "}" +
            "})();"
    }
}
