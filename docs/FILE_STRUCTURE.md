# Cấu Trúc Thư Mục & Phân Tích File (File Structure)

## 1. Sơ Đồ Cây Thư Mục Toàn Dự Án

```text
LiteTube/
├── .github/
│   └── workflows/
│       └── build-apk.yml                         # CI/CD: node --check scriptlets, testDebugUnitTest & assembleRelease
├── app/
│   ├── build.gradle.kts                          # SDK 34/minSdk 26, ViewBinding, desugaring, enableV1Signing=false, -PstrictReleaseSigning
│   ├── proguard-rules.pro                        # Luật R8 giữ WebBridge/Rhino/NewPipe & lược bỏ Log.v/Log.d
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml               # Khai báo LiteTubeApp, backup_rules, uiMode|density, Deep Links, Media & Download FGS
│       │   ├── assets/
│       │   │   ├── filters/
│       │   │   │   ├── base_ux.css               # CSS nền tảng tối ưu cảm ứng & nút bật tiếng scoped trong #movie_player
│       │   │   │   ├── blocked_domains.txt       # Danh sách domain và đường dẫn quảng cáo/telemetry
│       │   │   │   ├── cosmetic_rules.css        # Luật CSS ẩn banner/upsell & tắt backdrop-filter trên bottom sheet
│       │   │   │   └── player_ui.css             # CSS tầng Player (không :has()), hỗ trợ data-litetube-ambient="off" & mini="1"
│       │   │   └── scriptlets/
│       │   │       ├── yt_core_bridge.js         # State Machine, core.bridge (__ltNative/fallback), navigateWatch, setMiniMode, lọc bão IPC
│       │   │       ├── youtube_defuser.js        # Gọt JSON InnerTube, vượt SSAI fast-path, sửa lỗi pause isTrusted & Auto-Unmute
│       │   │       ├── pip_controller.js         # Cô lập DOM PiP, rAF resize, dismissAndStop & resyncPlayerState
│       │   │       ├── browse_interceptor.js     # Preconnect Browse, chèn mục select_site & chặn SPA /watch không cướp click
│       │   │       ├── sponsorblock.js           # Null-proto maps, tự tua phân đoạn tài trợ, vạch tiến trình diff-checked & Hoàn tác
│       │   │       ├── return_dislike.js         # Hiện Dislike (Watch & Shorts), mở khóa lỗi null, thanh tỷ lệ Like/Dislike
│       │   │       └── download_button.js        # Chèn mục Tải xuống bằng passive pointerdown (không touchstart chặn cuộn)
│       │   ├── java/com/kaz/litetube/
│       │   │   ├── LiteTubeApp.kt                # Application warmup nền (AppSettings, AdBlockEngine, WebAssetRepository) & dọn legacy cache
│       │   │   ├── MainActivity.kt               # Vòng đời Activity, lazy playerWebView, __ltNative, onRenderProcessGone, onTrimMemory
│       │   │   ├── download/
│       │   │   │   ├── DownloadModels.kt         # DownloadOption, CodecPreferenceRank, DownloadRangeValidator, sanitizeFileName UTF-8 <=200B
│       │   │   │   ├── MuxTimestampNormalizer.kt # Chuẩn hóa PTS bảo toàn B-frame MP4 (ctts), dịch âm chung & đơn điệu cho audio/WebM
│       │   │   │   ├── NewPipeHttpDownloader.kt  # HTTP/1.1 Keep-Alive Downloader, ép Accept-Encoding: gzip, giới hạn body 10MB
│       │   │   │   ├── VideoStreamExtractor.kt   # NewPipeExtractor v0.27.1 + MediaCodecList HW rank, resolveFps, refreshStreamUrl (403)
│       │   │   │   ├── MediaMuxerHelper.kt       # MediaMuxer + MuxTimestampNormalizer, dynamic ByteBuffer tới 16MB, orientationHint, stop() trong try
│       │   │   │   ├── DownloadStorageHelper.kt  # StatFs kiểm tra dung lượng, copy 256KB + fsync, MediaStore API 29+ & atomic rename API 26–28
│       │   │   │   └── VideoDownloadService.kt   # FGS dataSync, noBackupFilesDir/dl_tmp, 8MB Keep-Alive Range, Content-Range check, onTimeout(Int)
│       │   │   ├── network/
│       │   │   │   ├── UrlUtils.kt               # Xác thực URL nghiêm ngặt (chặn \, userinfo, control char), isValidVideoId, normalizeInAppUrl
│       │   │   │   ├── AdBlockEngine.kt          # Đối chiếu Uri zero-alloc O(k) với fast-path /videoplayback & CDN tĩnh
│       │   │   │   ├── SponsorBlockClient.kt     # Native HTTP + streaming JsonReader + BoundedInputStream + SHA-256 K-Anonymity + 429 backoff
│       │   │   │   ├── ReturnDislikeClient.kt    # Native HTTP + xác thực id + 404/429/5xx backoff + daemon executor + LRU cache
│       │   │   │   ├── WebAssetRepository.kt     # Nạp 1 lần JS/CSS & buildDocumentStartBundle() dùng JSONObject.quote + style.textContent
│       │   │   │   ├── WebResourceCacheManager.kt# Lớp dọn legacy yt_static_cache/ & helper kiểm thử (đã ngưng intercept trên luồng WebView)
│       │   │   │   └── AppWebViewClient.kt       # YOUTUBE_SCRIPT_ORIGINS, 1 ScriptHandler/WebView, currentPageUrl, onRenderProcessGone, CATEGORY_BROWSABLE
│       │   │   ├── playback/
│       │   │   │   ├── PlaybackState.kt          # Data class bất biến lưu trạng thái phát hiện tại
│       │   │   │   ├── WebBridge.kt              # __ltNative WebMessageListener (7 JSON schemas) + legacy @JavascriptInterface xác thực nguồn
│       │   │   │   └── PlaybackCoordinator.kt    # Lazy providers, onActivityPaused pre-start FGS, videoId fence 2.5s, stopService(), atomic dismiss
│       │   │   ├── service/
│       │   │   │   └── MediaService.kt           # FGS mediaPlayback, WeakReference listener, LruCache RGB_565 artwork, onTaskRemoved, WakeLock 3h
│       │   │   ├── settings/
│       │   │   │   └── AppSettings.kt            # In-memory cache, isLowMemoryDevice (blur 0px/25px), an toàn Clear Cache (không đụng WebView/dl_tmp)
│       │   │   ├── ui/
│       │   │   │   ├── PlayerSheetController.kt  # Sliding Sheet, SPA navigateWatch 600ms watchdog, warm-keep 30s/90s, pause/resume Browse
│       │   │   │   ├── PipController.kt          # PiP 3 nút, EXTRA_PIP_TOKEN, try/catch BadParcelableException, cache RemoteAction & state-diff
│       │   │   │   ├── FullscreenController.kt   # WindowInsetsControllerCompat + display cutout shortEdges & release()
│       │   │   │   ├── SettingsBottomSheet.kt    # WeakReference single-dialog guard, hiển thị độ mờ Ambient mặc định thích ứng
│       │   │   │   └── DownloadBottomSheet.kt    # WeakReference single-dialog guard, hủy Future khi đóng & phân loại lỗi mạng/429
│       │   │   └── view/
│       │   │       ├── DraggablePlayerLayout.kt  # Kéo xuống khung video, onVideoZoneTouchDown đánh thức Browse, cleanup VelocityTracker
│       │   │       └── KeepAliveWebView.kt       # Giữ sống nền, pauseRendering/resumeRendering cân bằng & safeDestroy gỡ WebMessageListener
│       │   └── res/
│       │       ├── drawable/
│       │       │   ├── bg_bottom_sheet_handle.xml    # Thanh kéo cho BottomSheet
│       │       │   ├── bg_cache_card.xml             # Nền khung thẻ tùy chọn & bộ nhớ đệm
│       │       │   ├── bg_miniplayer_video_mask.xml  # Khung viền che gọn ô video thu nhỏ trên MiniPlayer
│       │       │   ├── bg_quality_badge.xml          # Nhãn định dạng (MP4/WebM/M4A) trong bảng tải xuống
│       │       │   ├── ic_download.xml               # Biểu tượng mũi tên tải xuống
│       │       │   ├── ic_pip_headphones.xml         # Nút chuyển từ PiP sang chỉ nghe âm thanh nền
│       │       │   ├── ic_stat_litetube.xml          # Icon đơn sắc trên thanh trạng thái cho Notification
│       │       │   └── ic_launcher_*.xml             # Adaptive icon của ứng dụng
│       │       ├── layout/
│       │       │   ├── activity_main.xml         # SwipeRefresh Browse + Sliding Player Sheet + playerProgressBar 3dp (không có static playerWebView)
│       │       │   ├── dialog_settings.xml       # Giao diện BottomSheet Cài đặt
│       │       │   ├── dialog_download.xml       # Giao diện BottomSheet Tải video
│       │       │   └── item_download_option.xml  # Dòng lựa chọn chất lượng video/âm thanh
│       │       ├── values/
│       │       │   ├── colors.xml
│       │       │   ├── strings.xml               # 53 chuỗi bản địa hóa (gồm lỗi mạng/429, tiến trình mux, thiếu dung lượng, hàng đợi)
│       │       │   └── themes.xml
│       │       └── xml/
│       │           ├── backup_rules.xml          # Selective Auto Backup API <= 30: chỉ sao lưu youtube_lite_prefs.xml
│       │           └── data_extraction_rules.xml # Selective Cloud/Device Transfer API 31+: loại trừ app_webview/database/file
│       └── test/java/com/kaz/litetube/
│           ├── download/
│           │   ├── DownloadHelpersTest.kt        # Unit Test làm sạch tên file UTF-8/emoji/DOS, codec ranking HW, FPS & bộ lọc audio
│           │   ├── DownloadRangeValidatorTest.kt # Unit Test phân tích Content-Range, kiểm tra offset/truncation & biên chunk
│           │   └── MuxTimestampNormalizerTest.kt # Unit Test bảo toàn B-frame PTS, dịch edit-list âm, đơn điệu audio/WebM & progress
│           └── network/
│               ├── AdBlockEngineTest.kt          # Unit Test chặn domain/path, fast-path /videoplayback, video-ad-stats & override
│               ├── ReturnDislikeClientTest.kt    # Unit Test JSON RYD, chặn id độc hại, Retry-After & clearCache
│               ├── SponsorBlockClientTest.kt     # Unit Test SHA-256 prefix K-Anonymity, lọc phân đoạn, Retry-After & clearCache
│               └── UrlAndCacheValidationTest.kt  # Unit Test chống giả mạo host/userinfo/control char, WebBridge __ltNative & legacy guard
├── docs/                                         # Hệ thống tài liệu kỹ thuật dự án
├── scripts/
│   ├── generate-keystore.sh                      # Script tạo Release Keystore PKCS12 & hướng dẫn GitHub Secrets
│   └── test-scriptlets.mjs                       # Bộ 12 bài kiểm thử hành vi JS/CSS, CSP Trusted Types & cú pháp bundle trên Node.js
├── keystore.properties.example                   # Mẫu cấu hình khóa ký Release ở local
├── build.gradle.kts
├── settings.gradle.kts                           # Khai báo repo; giới hạn jitpack.io trong group com.github.TeamNewPipe
└── gradle.properties
```
