# Kiến Trúc Hệ Thống (System Architecture)

## 1. Sơ Đồ Kiến Trúc Tổng Thể

LiteTube được thiết kế theo mô hình lai (Hybrid Native-Web Architecture) kết hợp **Khởi động nền `LiteTubeApp`**, kiến trúc **2 Tầng View Độc Lập với Lazy Player**, lưới phòng thủ **Brave Shields 3 tầng**, kênh IPC giới hạn origin **`WebMessageListener` (`__ltNative`)**, và **Pipeline tải video Native bảo toàn B-frame PTS**:

```mermaid
graph TD
    subgraph OS["HE DIEU HANH ANDROID (API 26-34+)"]
        SystemUI["Android SystemUI<br>(PiP 3-Button RemoteAction, Notification)"]
        MediaCtl["MediaSession & LockScreen<br>(Bluetooth, Smartwatch, Lockscreen)"]
        PowerMgr["PowerManager<br>(PARTIAL_WAKE_LOCK)"]
        AudioSubs["Chromium Audio Subsystem<br>(Khong goi AudioManager.requestAudioFocus)"]
        ChromiumCache["Chromium HTTP Disk Cache<br>(Native WebView Cache)"]
    end

    subgraph NATIVE["TANG NATIVE ANDROID (Kotlin)"]
        AppClass["LiteTubeApp (Application)<br>- Warmup AppSettings, AdBlockEngine, WebAssetRepository<br>- Don legacy yt_static_cache sau 5s"]
        MainActivity["MainActivity<br>- Vong doi Activity, Deep Link, onTrimMemory<br>- onRenderProcessGone tu phuc hoi WebView<br>- Dieu phoi 5 Controller chuyen biet"]

        subgraph LAYER1["TANG 1: BROWSE VIEW (Duyet noi dung & Shorts)"]
            SwipeRefresh["SwipeRefreshLayout"]
            BrowseWebView["webView (KeepAliveWebView)<br>- Duyet Trang chu, Kenh, Tim kiem, Shorts<br>- Tam dung khi Player EXPANDED, bat lai tai ACTION_DOWN"]
            BrowseClient["AppWebViewClient (isBrowseMode=true)<br>- 1 Document-Start Bundle + 1 ScriptHandler<br>- WebMessageListener __ltNative + fallback"]
        end

        subgraph LAYER2["TANG 2: PLAYER LAYER (Lazy-Created & Warm-Keep)"]
            PlayerPanel["playerPanel (DraggablePlayerLayout)<br>- Truot de len / Thu nho 64dp o day"]
            PlayerWebView["playerWebView (KeepAliveWebView, lazy index 0)<br>- Chuyen video SPA 600ms watchdog<br>- Warm-keep 30s low-mem / 90s thuong sau khi dong"]
            ProgressBar["playerProgressBar (3dp)"]
            MiniPlayerBar["miniPlayerBar (64dp)<br>- Video 16:9 ben trai + Tieu de, Play/Pause, Close"]
            PlayerClient["AppWebViewClient (isBrowseMode=false)<br>- 1 Document-Start Bundle + 1 ScriptHandler<br>- onRenderProcessGone recovery"]
        end

        subgraph CONTROLLERS["CONTROLLERS, SERVICES & CLIENTS"]
            SheetCtrl["PlayerSheetController & FullscreenController<br>- Sliding Sheet, WindowInsetsControllerCompat"]
            PipCtrl["PipController<br>- Cache RemoteAction, state-diff, EXTRA_PIP_TOKEN<br>- try/catch chong BadParcelableException"]
            Coordinator["PlaybackCoordinator & WebBridge<br>- onActivityPaused pre-start FGS, videoId fence<br>- __ltNative JSON dispatcher + legacy guard"]
            MediaSvc["MediaService (mediaPlayback FGS)<br>- MediaSessionCompat, LruCache RGB_565 artwork<br>- WakeLock 3h, onTaskRemoved, ACTION_NOTIF_DISMISS"]
            DownloadSvc["VideoDownloadService + Extractor + MediaMuxerHelper<br>- NewPipeExtractor v0.27.1 + MediaCodecList HW rank<br>- 8MB Keep-Alive Range + MuxTimestampNormalizer<br>- noBackupFilesDir/dl_tmp -> Downloads/LiteTube"]
            CommunityClients["SponsorBlockClient & ReturnDislikeClient<br>- Native HTTP + JsonReader + SHA-256 K-Anonymity<br>- 429 Retry-After backoff & LRU Cache"]
            AdEngine["AdBlockEngine + UrlUtils + AppSettings<br>- Uri zero-alloc O(k) fast-path<br>- Adaptive Ambient Blur & safe Clear Cache"]
        end
    end

    subgraph WEB["TANG WEB SHIELDS (1 Bundled Document-Start Script)"]
        DocStart["WebAssetRepository.buildDocumentStartBundle()<br>- Subframe guard (window === window.top)<br>- CSS nhung bang JSONObject.quote + style.textContent"]
        CoreBridge["yt_core_bridge.js<br>- core.bridge (__ltNative / AndroidBridge)<br>- navigateWatch, stopAndReleaseMedia, setMiniMode"]
        Defuser["youtube_defuser.js<br>- Got InnerTube JSON & SSAI 16x<br>- Pause guard chong isTrusted false-positive"]
        PiPJs["pip_controller.js<br>- Co lap DOM PiP, dismissAndStop, rAF resize"]
        BrowseJs["browse_interceptor.js<br>- Chan SPA /watch khong cuop click kenh/menu/Shorts"]
        CommunityJs["sponsorblock.js, return_dislike.js, download_button.js<br>- Null-proto maps, passive pointerdown, khong innerHTML"]
        FiltersCSS["base_ux.css, cosmetic_rules.css, player_ui.css<br>- Khong :has(), ho tro data-litetube-ambient/mini"]
    end

    AppClass --> AdEngine
    AppClass --> DocStart
    SystemUI <-->|EXTRA_PIP_TOKEN| PipCtrl
    MediaCtl <-->|MediaSessionCompat| MediaSvc
    Coordinator <-->|CommandListener| MediaSvc
    MediaSvc --> PowerMgr

    MainActivity --> SheetCtrl
    MainActivity --> PipCtrl
    MainActivity --> Coordinator
    BrowseWebView --> BrowseClient
    BrowseClient --> AdEngine
    BrowseClient --> ChromiumCache
    BrowseClient --> DocStart

    PlayerWebView --> PlayerClient
    PlayerClient --> AdEngine
    PlayerClient --> ChromiumCache
    PlayerClient --> DocStart

    DocStart --> CoreBridge
    DocStart --> Defuser
    DocStart --> PiPJs
    DocStart --> BrowseJs
    DocStart --> CommunityJs
    DocStart --> FiltersCSS

    CoreBridge <-->|__ltNative / fallback| Coordinator
    Coordinator -->|Download / SB / RYD| DownloadSvc
    Coordinator -->|SB / RYD| CommunityClients
    PlayerWebView --> AudioSubs
```

---

## 2. Khởi Động Nền & Kiến Trúc 2 Tầng View (Lazy Player + SPA Reuse)

### A. Khởi động sớm qua `LiteTubeApp`
- Đăng ký `android:name=".LiteTubeApp"` trong `AndroidManifest.xml`.
- Khi tiến trình ứng dụng khởi tạo, `LiteTubeApp` chạy luồng nền mức ưu tiên thấp để làm ấm trước `AppSettings.warmup()`, `AdBlockEngine.init()` và `WebAssetRepository.init()`, đồng thời đặt lịch sau 5 giây dọn sạch thư mục bộ nhớ đệm cũ `cacheDir/yt_static_cache` (`WebResourceCacheManager.clearLegacyDiskCache()`).
- Khi mở trực tiếp từ Watch Deep Link (`https://youtu.be/...` hoặc `m.youtube.com/watch?v=...`), `MainActivity` tạo và nạp `playerWebView` ngay lập tức, trì hoãn nạp `HOME_URL` trên `browseWebView` cho đến khi người dùng thu nhỏ hoặc đóng trình phát.

### B. Mô Hình 2 Tầng View Độc Lập (Dual-Layer Native Sliding Sheet)

```
┌────────────────────────────────────────────────────────┐
│  MÀN HÌNH CHÍNH (MainActivity)                         │
│                                                        │
│  ┌──────────────────────────────────────────────────┐  │
│  │ TẦNG TRÊN: playerPanel (DraggablePlayerLayout)   │  │
│  │  • playerWebView tạo lười tại index 0            │  │
│  │  • playerProgressBar (3dp) phía trên miniBar     │  │
│  │                                                  │  │
│  │ [EXPANDED]: Toàn màn hình, tạm dừng browseWebView│  │
│  │ [COLLAPSED]: MiniPlayer 64dp ở đáy + setMiniMode │  │
│  │  ┌──────────┬──────────────────────┬───┬───┐    │  │
│  │  │ Video    │ Tiêu đề video & kênh │ ▶ │ ✕ │    │  │
│  │  └──────────┴──────────────────────┴───┴───┘    │  │
│  └──────────────────────────────────────────────────┘  │
│                                                        │
│  ┌──────────────────────────────────────────────────┐  │
│  │ TẦNG DƯỚI: SwipeRefreshLayout + webView (Browse) │  │
│  │  • Duyệt Trang chủ, Đăng ký, Tìm kiếm & Shorts   │  │
│  │  • Tự đánh thức ngay tại ACTION_DOWN / collapse  │  │
│  │  • 100% nhận cảm ứng phía trên thanh 64dp        │  │
│  └──────────────────────────────────────────────────┘  │
└────────────────────────────────────────────────────────┘
```

1. **Chuyển video SPA nội bộ & Warm-Keep:**
   - Khi mở video mới trên `playerWebView` đã sẵn sàng, `PlayerSheetController` gọi `window.__liteTube.navigateWatch(relPath)` để kích hoạt router SPA của `ytm-app` thay vì nạp lại toàn bộ tài liệu HTML; kèm **watchdog 600ms** tự fallback sang `loadUrl()` nếu URL chưa đổi.
   - Khi nhấn nút `[✕]` đóng MiniPlayer, thay vì `loadUrl("about:blank")` lập tức gây tốn CPU khởi tạo lại lần sau, `PlayerSheetController` gọi `stopAndReleaseMedia()` + `pauseRendering()` và giữ ấm WebView trong **30 giây** (máy RAM thấp) hoặc **90 giây** (máy thường) trước khi giải phóng về `about:blank` (hoặc xả ngay khi hệ thống báo `onTrimMemory`).
2. **Tiết kiệm GPU/CPU cho máy phổ thông:**
   - Khi `playerPanel` ở trạng thái `EXPANDED`, `browseWebView.pauseRendering()` được gọi để tránh WebView ẩn phía dưới tiêu tốn GPU; `DraggablePlayerLayout` kích hoạt callback `onVideoZoneTouchDown` để `browseWebView.resumeRendering()` ngay tại sự kiện `ACTION_DOWN` trước khi thao tác vuốt xuống bắt đầu.
   - Khi ở trạng thái `COLLAPSED`, `core.setMiniMode(true)` gắn `html[data-litetube-mini="1"]` giúp `player_ui.css` tắt hiệu ứng blur và ẩn phần đề xuất/bình luận bên dưới khung phát (`content-visibility: hidden`).

---

## 3. Mô Hình Phòng Thủ 3 Tầng (Brave Shields 3-Tier Model)

```mermaid
flowchart LR
    Request["Request Mang tu YouTube"] --> Tier1{"TANG 1: Native Network Filter<br>(AdBlockEngine.isBlocked Uri)"}
    Tier1 -->|Fast-path CDN & /videoplayback| Pass["Chromium HTTP Disk Cache / Mang"]
    Tier1 -->|Trung Domain/Path quang cao| Drop{"Loai Endpoint"}
    Drop -->|/youtubei/v1/log_event| EmptyJson["200 application/json {}"]
    Drop -->|Quang cao / Telemetry khac| EmptyRes["200 text/plain rong"]

    Pass --> Tier2{"TANG 2: 1 Bundled Doc-Start Script<br>(yt_core_bridge + youtube_defuser)"}
    Tier2 -->|InnerTube Player API| Sanitize["Got adPlacements, adSlots, playerAds"]
    Tier2 -->|SSAI Ghep luong| Speedup["Tua 16x + Mute + Auto-skip"]
    Tier2 -->|visibilitychange / pause gia| BlockPause["Chan auto-pause ngam"]

    Tier2 --> Tier3{"TANG 3: Cosmetic & UX CSS<br>(JSONObject.quote -> style.textContent)"}
    Tier3 --> Clean["An Banner, Upsell, toi uu Ambient/Mini"]
```

### Tầng 1: Native Network Filtering (`AdBlockEngine.kt`)
- Chặn trực tiếp trong `AppWebViewClient.shouldInterceptRequest` bằng `AdBlockEngine.isBlocked(uri)` không cấp phát chuỗi URL toàn phần hay `lowercase()`.
- Fast-path bỏ qua nhanh `/videoplayback` trên các host `*.googlevideo.com` hợp lệ (vẫn kiểm tra `video-ad-stats.googlevideo.com` và rule tường minh) cùng CDN tĩnh (`i.ytimg.com`, `s.ytimg.com`, `fonts.gstatic.com`).
- Trả về `200 application/json "{}"` đối với `/youtubei/v1/log_event` bị chặn để tránh YouTube retry liên tục; các domain/path quảng cáo khác trả về phản hồi rỗng.
- Tài nguyên tĩnh JS/CSS/Font do **Chromium HTTP Disk Cache** gốc xử lý trực tiếp (không còn double-fetch hay nghẽn `WebResourceCacheManager` tại `shouldInterceptRequest`).

### Tầng 2: Hợp Nhất Scriptlets `DOCUMENT_START` (`WebAssetRepository.kt`)
- Toàn bộ JS và CSS được đóng gói thành **1 lần đăng ký `WebViewCompat.addDocumentStartJavaScript` (1 `ScriptHandler`)** cho mỗi WebView, giới hạn chặt trong `AppWebViewClient.YOUTUBE_SCRIPT_ORIGINS`.
- Toàn bộ gói được bọc bởi kiểm tra subframe `(function(){ if (window !== window.top) return; ... })();` để không bao giờ chạy trong iframe quảng cáo, OAuth hay reCAPTCHA.
- Với WebView Chromium < 89 không hỗ trợ `DOCUMENT_START_SCRIPT`, có đường dự phòng chạy 1 lần được bảo vệ bằng `if(!window.__liteTube){...}` chống tiêm trùng lặp.

### Tầng 3: Cosmetic & UX CSS Tuân Thủ Trusted Types CSP
- `WebAssetRepository.quoteJsString()` dùng `JSONObject.quote()` kết hợp thoát ký tự `U+2028`/`U+2029` để nhúng thẳng CSS vào gói JS, sau đó gắn qua một `<style>` chung bằng `style.textContent` (loại bỏ hoàn toàn Base64, `atob`, `TextDecoder` và không chèn lại DOM ở `DOMContentLoaded`).
- Tuyệt đối không dùng bộ chọn `:has()` hay wildcard không thẻ kiểu `[class*="..."]`, và **không bao giờ** ẩn `.ad-showing`/`.ad-interrupting`.

---

## 4. Kiến Trúc Bảo Mật & Ổn Định Đa Thiết Bị

1. **Cầu nối IPC giới hạn Origin (`__ltNative`):** Sử dụng `WebViewCompat.addWebMessageListener` giới hạn theo `YOUTUBE_SCRIPT_ORIGINS`, kiểm tra bắt buộc `isMainFrame`, scheme `https`, `UrlUtils.isYouTubeHost` và kiểu chuỗi JSON. Đường dự phòng `@JavascriptInterface` (`AndroidBridge`) xác thực nguồn bằng `@Volatile currentPageUrl` của `AppWebViewClient` (tuyệt đối không truy cập `WebView.url` trên luồng `JavaBridge`).
2. **Tự phục hồi tiến trình Renderer (`onRenderProcessGone`):** Khi Chromium renderer bị OOM killer thu hồi trên máy RAM thấp, `MainActivity` hủy sạch WebView hỏng, khởi tạo lại WebView mới gắn lại đầy đủ bridge/client/listener, kèm giới hạn tối đa 2 lần khôi phục trong 30 giây chống vòng lặp crash.
3. **Bảo vệ dữ liệu sao lưu & Bộ nhớ đệm:** Cấu hình selective backup qua `res/xml/backup_rules.xml` và `res/xml/data_extraction_rules.xml` chỉ sao lưu `sharedpref/youtube_lite_prefs.xml` (loại trừ cookie đăng nhập `app_webview`, `database`, `file`, `external`). Chức năng Xóa bộ nhớ đệm chỉ gọi `WebView.clearCache(true)` một lần và bỏ qua `cacheDir/WebView` cùng `noBackupFilesDir/dl_tmp`.
4. **Hành vi bền bỉ trên Android 8–15:** Xử lý `uiMode|density` trong `configChanges`, chuyển fullscreen sang `WindowInsetsControllerCompat` + `LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES`, cài đặt `onPictureInPictureRequested()` trên API 30+, và `VideoDownloadService.onTimeout(startId)` tương thích API 34/35.
