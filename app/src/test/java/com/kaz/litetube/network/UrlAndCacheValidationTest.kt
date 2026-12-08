package com.kaz.litetube.network

import com.kaz.litetube.playback.WebBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlAndCacheValidationTest {

    @Test
    fun normalizesValidWatchAndShortUrlsAndRejectsMaliciousTargets() {
        assertEquals(
            "https://m.youtube.com/watch?v=abc123XYZ",
            UrlUtils.normalizeWatchUrl("/watch?v=abc123XYZ")
        )
        assertEquals(
            "https://m.youtube.com/watch?v=abc123XYZ&list=PL999",
            UrlUtils.normalizeWatchUrl("https://youtu.be/abc123XYZ?list=PL999&si=tracking")
        )
        assertEquals(
            "https://m.youtube.com/watch?v=abc123XYZ",
            UrlUtils.normalizeWatchUrl("https://www.youtube.com/watch?v=abc123XYZ")
        )

        // Shorts giữ nguyên ở tầng Browse, không mở bằng Player Sheet
        assertNull(UrlUtils.normalizeWatchUrl("https://m.youtube.com/shorts/shortId123"))

        // Chặn tuyệt đối các scheme độc hại hoặc domain giả mạo
        assertNull(UrlUtils.normalizeWatchUrl("javascript:alert(1)"))
        assertNull(UrlUtils.normalizeWatchUrl("file:///data/data/com.kaz.litetube/prefs.xml"))
        assertNull(UrlUtils.normalizeWatchUrl("https://evil-phishing.com/watch?v=abc123XYZ"))
        assertNull(UrlUtils.normalizeWatchUrl("//evil.example/watch?v=abc123XYZ"))
    }

    @Test
    fun rejectsBackslashUserinfoAndControlCharHostSpoofing() {
        assertNull(UrlUtils.parseHttpUrl("https://attacker.example\\@m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(UrlUtils.parseHttpUrl("https://attacker.example\\m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(UrlUtils.parseHttpUrl("https://attacker.example@m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(UrlUtils.parseHttpUrl("https://m.youtube.com@attacker.example/watch?v=dQw4w9WgXcQ"))
        assertNull(UrlUtils.parseHttpUrl("https://m.youtube.com\n/watch?v=dQw4w9WgXcQ"))
        assertNull(UrlUtils.parseHttpUrl("https://m.youtube.com\t/watch?v=dQw4w9WgXcQ"))
        assertNull(UrlUtils.parseHttpUrl("https://m.youtube.com:99999/watch?v=dQw4w9WgXcQ"))
        assertNull(UrlUtils.parseHttpUrl("https://m.youtube.com:abc/watch?v=dQw4w9WgXcQ"))

        assertNull(UrlUtils.normalizeWatchUrl("https://attacker.example\\@m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(UrlUtils.normalizeInAppUrl("https://attacker.example\\@m.youtube.com/feed/subscriptions"))
        assertFalse(UrlUtils.isYouTubeUrl("https://attacker.example\\@m.youtube.com/watch?v=dQw4w9WgXcQ"))

        // Verify list parameter from youtu.be is URL-encoded so extra params cannot be injected
        assertEquals(
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ&list=PL123%26evil%3D1",
            UrlUtils.normalizeWatchUrl("https://youtu.be/dQw4w9WgXcQ?list=PL123%26evil%3D1")
        )
    }

    @Test
    fun normalizesInAppUrlsAndValidatesYouTubeUrlsAndVideoIds() {
        assertEquals(
            "https://m.youtube.com/channel/UC123?tab=videos",
            UrlUtils.normalizeInAppUrl("http://m.youtube.com/channel/UC123?tab=videos")
        )
        assertEquals(
            "https://m.youtube.com/shorts/dQw4w9WgXcQ",
            UrlUtils.normalizeInAppUrl("https://m.youtube.com/shorts/dQw4w9WgXcQ")
        )
        assertNull(UrlUtils.normalizeInAppUrl("https://m.youtube.com/redirect?q=https%3A%2F%2Fexample.com"))
        assertNull(UrlUtils.normalizeInAppUrl("https://evil.example/watch?v=dQw4w9WgXcQ"))
        assertNull(UrlUtils.normalizeInAppUrl("javascript:alert(1)"))

        assertTrue(UrlUtils.isYouTubeUrl("https://m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertTrue(UrlUtils.isYouTubeUrl("https://youtu.be/dQw4w9WgXcQ"))
        assertFalse(UrlUtils.isYouTubeUrl("http://m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertFalse(UrlUtils.isYouTubeUrl("https://accounts.google.com/signin"))
        assertFalse(UrlUtils.isYouTubeUrl(null))

        assertTrue(UrlUtils.isValidVideoId("dQw4w9WgXcQ"))
        assertTrue(UrlUtils.isValidVideoId("abc123XYZ"))
        assertTrue(UrlUtils.isValidVideoId("abc_123-XYZ"))
        assertFalse(UrlUtils.isValidVideoId(""))
        assertFalse(UrlUtils.isValidVideoId("short"))
        assertFalse(UrlUtils.isValidVideoId("../etc/passwd"))
        assertFalse(UrlUtils.isValidVideoId("dQw4w9WgXcQ/extra"))
        assertFalse(UrlUtils.isValidVideoId("dQw4w9WgXcQ&evil=1"))
    }

    @Test
    fun unwrapsYouTubeRedirectSafely() {
        val redirectUrl = "https://m.youtube.com/redirect?event=video_description&q=https%3A%2F%2Fgithub.com%2FKaziike%2Fyt-wa"
        assertEquals("https://github.com/Kaziike/yt-wa", UrlUtils.unwrapYouTubeRedirect(redirectUrl))

        val maliciousRedirect = "https://m.youtube.com/redirect?q=javascript%3Aalert(1)"
        assertNull(UrlUtils.unwrapYouTubeRedirect(maliciousRedirect))

        val selfLoopRedirect = "https://m.youtube.com/redirect?q=https%3A%2F%2Fm.youtube.com%2Fwatch%3Fv%3DdQw4w9WgXcQ"
        assertNull(UrlUtils.unwrapYouTubeRedirect(selfLoopRedirect))
    }

    @Test
    fun preventsCaptivePortalHtmlFromPoisoningStaticCache() {
        val jsUrl = "https://m.youtube.com/s/player/123456/player-plasma-ias-phone-vi_VN.vflset/base.js"
        val fontUrl = "https://fonts.gstatic.com/s/roboto/v30/KFOmCnqEu92Fr1Mu4mxK.woff2"

        assertTrue(WebResourceCacheManager.isCompatibleMimeType(jsUrl, "application/javascript"))
        assertTrue(WebResourceCacheManager.isCompatibleMimeType(jsUrl, "text/javascript"))
        assertFalse(WebResourceCacheManager.isCompatibleMimeType(jsUrl, "text/html"))

        assertTrue(WebResourceCacheManager.isCompatibleMimeType(fontUrl, "font/woff2"))
        assertFalse(WebResourceCacheManager.isCompatibleMimeType(fontUrl, "text/html; charset=UTF-8"))
    }

    @Test
    fun normalizesImmutableStaticAssetCacheKeys() {
        val k1 = WebResourceCacheManager.getCacheKey("https://s.ytimg.com/yts/jsbin/s/mobile/app.js?v=1")
        val k2 = WebResourceCacheManager.getCacheKey("https://s.ytimg.com/yts/jsbin/s/mobile/app.js?v=2")
        assertEquals(k1, k2)
    }

    @Test
    fun allowsGoogleSignInAndRecaptchaDomainsAndSkipsStaticCacheInterception() {
        assertTrue(UrlUtils.isAllowedInAppHost("accounts.google.com"))
        assertTrue(UrlUtils.isAllowedInAppHost("accounts.google.com.vn"))
        assertTrue(UrlUtils.isAllowedInAppHost("www.google.com.vn"))
        assertTrue(UrlUtils.isAllowedInAppHost("www.recaptcha.net"))
        assertFalse(UrlUtils.isAllowedInAppHost("evil-google.com"))
        assertFalse(UrlUtils.isAllowedInAppHost("googleusercontent.com"))
        assertFalse(UrlUtils.isAllowedInAppHost("lh3.googleusercontent.com"))
        assertFalse(UrlUtils.isAllowedInAppHost("gvt1.com"))
        assertFalse(UrlUtils.isAllowedInAppHost("r1.gvt1.com"))

        // Tuyệt đối không cache script xác minh reCAPTCHA để giữ nguyên CORS/SRI gốc của trình duyệt
        assertFalse(
            WebResourceCacheManager.isCacheableStaticUrl(
                "https://www.gstatic.com/recaptcha/releases/v1/recaptcha__vi.js"
            )
        )
    }

    @Test
    fun dispatchesValidWebBridgeJsonMessagesAndRejectsMalformedOrUnsafePayloads() {
        val events = mutableListOf<String>()
        val listener = object : WebBridge.Listener {
            override fun onOpenWatchLayer(rawUrl: String) {
                events.add("openWatch:$rawUrl")
            }
            override fun onMinimizePlayer() {
                events.add("minimize")
            }
            override fun onOpenSettings() {
                events.add("settings")
            }
            override fun onFetchSponsorSegments(fromPlayer: Boolean, videoId: String) {
                events.add("sb:$fromPlayer:$videoId")
            }
            override fun onFetchDislikeCount(fromPlayer: Boolean, videoId: String) {
                events.add("ryd:$fromPlayer:$videoId")
            }
            override fun onRequestDownload(videoId: String, title: String, channel: String) {
                events.add("dl:$videoId:$title:$channel")
            }
            override fun onMediaStateReceived(
                fromPlayer: Boolean,
                playing: Boolean,
                videoId: String,
                title: String,
                channel: String,
                posMs: Long,
                durMs: Long,
                videoWidth: Int,
                videoHeight: Int
            ) {
                events.add("media:$fromPlayer:$playing:$videoId:$posMs:$durMs:${videoWidth}x$videoHeight")
            }
        }

        var activeOrigin: String? = "https://accounts.google.com/signin"
        val bridge = WebBridge(fromPlayer = true, listener = listener) { activeOrigin }

        // Valid JSON bridge messages
        assertTrue(bridge.dispatchMessageJson("""{"type":"openWatchLayer","url":"/watch?v=dQw4w9WgXcQ"}"""))
        assertTrue(bridge.dispatchMessageJson("""{"type":"minimizePlayer"}"""))
        assertTrue(bridge.dispatchMessageJson("""{"type":"openSettings"}"""))
        assertTrue(bridge.dispatchMessageJson("""{"type":"fetchSponsorSegments","videoId":"dQw4w9WgXcQ"}"""))
        assertTrue(bridge.dispatchMessageJson("""{"type":"fetchDislikeCount","videoId":"dQw4w9WgXcQ"}"""))
        assertTrue(bridge.dispatchMessageJson("""{"type":"requestDownload","videoId":"dQw4w9WgXcQ","title":"Demo","channel":"Chan"}"""))
        assertTrue(
            bridge.dispatchMessageJson(
                """{"type":"onMediaState","playing":true,"videoId":"../../bad","title":"T","channel":"C","posMs":-50,"durMs":12000,"videoWidth":1920,"videoHeight":1080}"""
            )
        )

        assertEquals(
            listOf(
                "openWatch:https://m.youtube.com/watch?v=dQw4w9WgXcQ",
                "minimize",
                "settings",
                "sb:true:dQw4w9WgXcQ",
                "ryd:true:dQw4w9WgXcQ",
                "dl:dQw4w9WgXcQ:Demo:Chan",
                "media:true:true::0:12000:1920x1080"
            ),
            events
        )

        // Rejected JSON payloads
        val countBeforeRejected = events.size
        assertFalse(bridge.dispatchMessageJson("not-json"))
        assertFalse(bridge.dispatchMessageJson("""{"type":"unknown"}"""))
        assertFalse(bridge.dispatchMessageJson("""{"type":"openWatchLayer","url":"javascript:alert(1)"}"""))
        assertFalse(bridge.dispatchMessageJson("""{"type":"openWatchLayer","url":"https://evil.example\\@m.youtube.com/watch?v=dQw4w9WgXcQ"}"""))
        assertFalse(bridge.dispatchMessageJson("""{"type":"fetchSponsorSegments","videoId":"../passwd"}"""))
        assertFalse(bridge.dispatchMessageJson("""{"type":"fetchDislikeCount","videoId":"short"}"""))
        assertFalse(bridge.dispatchMessageJson("""{"type":"requestDownload","videoId":"bad/id","title":"x","channel":"y"}"""))
        assertEquals(countBeforeRejected, events.size)

        // Legacy @JavascriptInterface origin check blocks non-YouTube origins (e.g. accounts.google.com)
        bridge.openSettings()
        bridge.openWatchLayer("https://m.youtube.com/watch?v=dQw4w9WgXcQ")
        bridge.fetchSponsorSegments("dQw4w9WgXcQ")
        bridge.onMediaState(true, null, null, null, 0L, 0L, 0, 0)
        assertEquals(countBeforeRejected, events.size)

        // Allowed once current page URL is an HTTPS YouTube origin
        activeOrigin = "https://m.youtube.com/watch?v=dQw4w9WgXcQ"
        bridge.openSettings()
        bridge.openWatchLayer(null)
        assertEquals(countBeforeRejected + 1, events.size)
        assertEquals("settings", events.last())
    }
}
