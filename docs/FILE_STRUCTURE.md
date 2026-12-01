# Cấu Trúc Thư Mục & Phân Tích File (File Structure)

## 1. Sơ Đồ Cây Thư Mục Toàn Dự Án

```
LiteTube/
├── .github/
│   └── workflows/
│       └── build-apk.yml                         # CI/CD kiểm tra cú pháp JS, chạy Unit Test & build APK
├── app/
│   ├── build.gradle.kts                          # Cấu hình module Android (SDK 34, ViewBinding, JUnit)
│   ├── proguard-rules.pro                        # Luật R8 giữ gọn riêng WebBridge (@JavascriptInterface)
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml               # Khai báo singleTask MainActivity, Deep Links & MediaService
│       │   ├── assets/
│       │   │   ├── filters/
│       │   │   │   ├── base_ux.css               # CSS nền tảng tối ưu trải nghiệm duyệt web
│       │   │   │   ├── blocked_domains.txt       # Danh sách domain và đường dẫn quảng cáo/telemetry
│       │   │   │   ├── cosmetic_rules.css        # Luật CSS ẩn quảng cáo banner & hộp thoại làm phiền
│       │   │   │   └── player_ui.css             # Luật CSS ẩn thanh header web trên tầng Player
│       │   │   └── scriptlets/
│       │   │       ├── yt_core_bridge.js         # State Machine trung tâm, đo khung video, lắng nghe cài đặt & IPC
│       │   │       ├── youtube_defuser.js        # Lọc JSON InnerTube, vượt SSAI event-driven, Auto-Unmute
│       │   │       ├── pip_controller.js         # Cô lập DOM PiP & điều khiển phát/chuyển bài/resync
│       │   │       ├── browse_interceptor.js     # Preconnect, chèn mục Cài đặt select_site & chặn SPA /watch
│       │   │       ├── sponsorblock.js           # Tự động tua phân đoạn tài trợ, vạch màu thanh tiến trình & Hoàn tác
│       │   │       ├── return_dislike.js         # Hiển thị lại số Dislike (Watch & Shorts) + thanh tỷ lệ Like/Dislike
│       │   │       └── download_button.js        # Chèn nút Tải xuống & chặn nút Download Premium mặc định
│       │   ├── java/com/kaz/litetube/
│       │   │   ├── MainActivity.kt               # Điều phối vòng đời Activity, Deep Link, Bridge & quyền lưu trữ
│       │   │   ├── download/
│       │   │   │   ├── DownloadModels.kt         # Mô hình chất lượng tải & tiện ích làm sạch tên file, sắp xếp luồng
│       │   │   │   ├── NewPipeHttpDownloader.kt  # HTTP Downloader (HttpURLConnection + Gzip) cho NewPipeExtractor
│       │   │   │   ├── VideoStreamExtractor.kt   # Trích xuất luồng MP4/WebM/M4A qua NewPipeExtractor v0.27.1
│       │   │   │   ├── MediaMuxerHelper.kt       # Ghép luồng video + audio thành MP4/WebM bằng MediaMuxer native
│       │   │   │   ├── DownloadStorageHelper.kt  # Lưu file vào Downloads/LiteTube (MediaStore API 29+ & Legacy)
│       │   │   │   └── VideoDownloadService.kt   # Foreground Service (dataSync) tải chunked Range, tiến trình & Hủy
│       │   │   ├── network/
│       │   │   │   ├── UrlUtils.kt               # Phân tích URL, kiểm tra origin YouTube & giải mã /redirect
│       │   │   │   ├── AdBlockEngine.kt          # Đối chiếu domain + path O(k) với RuleSnapshot bất biến
│       │   │   │   ├── SponsorBlockClient.kt     # Client native gọi SponsorBlock SHA-256 prefix kèm cache LRU
│       │   │   │   ├── ReturnDislikeClient.kt    # Client native gọi Return YouTube Dislike API kèm cache LRU
│       │   │   │   ├── WebAssetRepository.kt     # Nạp 1 lần các file JS/CSS từ assets vào bộ nhớ dùng chung
│       │   │   │   ├── WebResourceCacheManager.kt# Cache tĩnh 2 tầng (LRU + Disk), Gzip, Single-flight, MIME guard
│       │   │   │   └── AppWebViewClient.kt       # Lọc origin an toàn, quản lý ScriptHandler & chặn quảng cáo
│       │   │   ├── playback/
│       │   │   │   ├── PlaybackState.kt          # Data class bất biến lưu trạng thái phát hiện tại
│       │   │   │   ├── WebBridge.kt              # Cầu nối JavascriptInterface độc lập chống rò rỉ Activity
│       │   │   │   └── PlaybackCoordinator.kt    # Điều phối Browse/Player WebView, KeepAlive & MediaService
│       │   │   ├── service/
│       │   │   │   └── MediaService.kt           # Foreground Service, MediaSession, Thumbnail & AudioNoisy
│       │   │   ├── settings/
│       │   │   │   └── AppSettings.kt            # Lưu trữ SharedPreferences & dọn cache bất đồng bộ an toàn
│       │   │   ├── ui/
│       │   │   │   ├── PlayerSheetController.kt  # Quản lý Sliding Sheet, MiniPlayer gestures & xoay màn hình
│       │   │   │   ├── PipController.kt          # Quản lý PiP 3 nút kèm khóa xác thực EXTRA_PIP_TOKEN
│       │   │   │   ├── FullscreenController.kt   # Quản lý toàn màn hình video cho cả 2 tầng WebView
│       │   │   │   ├── SettingsBottomSheet.kt    # Hộp thoại cài đặt Material sử dụng ViewBinding
│       │   │   │   └── DownloadBottomSheet.kt    # BottomSheet chọn chất lượng tải video/âm thanh
│       │   │   └── view/
│       │   │       ├── DraggablePlayerLayout.kt  # FrameLayout bắt cử chỉ kéo xuống trên toàn bộ khung video
│       │   │       └── KeepAliveWebView.kt       # WebView giữ sống nền theo ngữ cảnh & hủy sạch chống leak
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
│       │       │   ├── activity_main.xml         # Bố cục 2 tầng (SwipeRefresh Browse + Sliding Player Sheet)
│       │       │   ├── dialog_settings.xml       # Giao diện BottomSheet Cài đặt
│       │       │   ├── dialog_download.xml       # Giao diện BottomSheet Tải video
│       │       │   └── item_download_option.xml  # Dòng lựa chọn chất lượng video/âm thanh
│       │       └── values/
│       │           ├── colors.xml
│       │           ├── strings.xml
│       │           └── themes.xml
│       └── test/java/com/kaz/litetube/
│           ├── download/
│           │   └── DownloadHelpersTest.kt        # Unit Test làm sạch tên file, định dạng dung lượng & lọc luồng
│           └── network/
│               ├── AdBlockEngineTest.kt          # Unit Test kiểm tra chặn domain, subdomain và domain/path
│               ├── ReturnDislikeClientTest.kt    # Unit Test phân tích JSON & kiểm tra videoId của RYD
│               ├── SponsorBlockClientTest.kt     # Unit Test SHA-256 prefix K-Anonymity & lọc phân đoạn
│               └── UrlAndCacheValidationTest.kt  # Unit Test chuẩn hóa URL, chống XSS/Captive Portal
├── docs/                                         # Hệ thống tài liệu kỹ thuật dự án
├── scripts/
│   └── generate-keystore.sh                      # Script tạo Release Keystore PKCS12 & hướng dẫn GitHub Secrets
├── keystore.properties.example                   # Mẫu cấu hình khóa ký Release ở local
├── plan.md                                       # Báo cáo kiểm toán mã nguồn & kế hoạch tái cấu trúc
├── build.gradle.kts
├── settings.gradle.kts
└── gradle.properties
```
