# Báo Cáo Nợ Kỹ Thuật & Trạng Thái Nâng Cấp (Tech Debt)

Tài liệu này tổng hợp các hạng mục nợ kỹ thuật đã được giải quyết triệt để qua các đợt tái cấu trúc, tối ưu hiệu năng, sửa lỗi FPS tải video và tăng cường bảo mật cho **LiteTube**, cùng định hướng mở rộng dài hạn.

---

## 1. Các Hạng Mục Nợ Kỹ Thuật Đã Giải Quyết Triệt Để

| Hạng mục trước đây | Trạng thái | Kết quả sau tái cấu trúc & nâng cấp |
| :--- | :---: | :--- |
| **`MainActivity.kt` God Activity (`1.473` dòng)** | **Đã hoàn tất** | Tách kiến trúc rõ ràng bằng `ViewBinding` thành các lớp chuyên biệt (`LiteTubeApp`, `PlayerSheetController`, `PipController`, `FullscreenController`, `PlaybackCoordinator`, `SettingsBottomSheet`, `DownloadBottomSheet`). |
| **Video tải xuống giật/rớt FPS (~15–20 FPS) & chọn nhầm SW AV1** | **Đã hoàn tất** | Bổ sung `MuxTimestampNormalizer` bảo toàn out-of-order B-frame PTS (khôi phục MP4 `ctts`), đưa `muxer.stop()` vào `try`, dynamic `ByteBuffer` tới 16 MB, `MediaCodecList` HW codec ranking (ưu tiên H.264/HW-VP9/HW-HEVC tránh SW AV1), tải 8 MB Keep-Alive có kiểm tra `Content-Range` + refresh HTTP 403, chuyển tệp tạm sang `noBackupFilesDir/dl_tmp` (giảm đỉnh đĩa 3x $\rightarrow$ 2x) và cài `onTimeout(Int)`. |
| **Khởi động nặng, 21 `ScriptHandler` & tốn GPU trên máy RAM thấp** | **Đã hoàn tất** | Thêm `LiteTubeApp` warmup nền, tạo lười `playerWebView` tại `playerPanel` index 0, gộp còn **1 `Document-Start` bundle / WebView** dùng `JSONObject.quote` (bỏ Base64/atob/TextDecoder), SPA `navigateWatch` + warm-keep 30s/90s, tạm dừng `browseWebView` khi `EXPANDED`, bỏ `:has()`/wildcard CSS, mặc định Ambient Blur `0 px` trên máy `<= 4.5 GiB`, ngưng double-caching của `WebResourceCacheManager` để dùng Chromium HTTP Disk Cache và fast-path `AdBlockEngine.isBlocked(uri)`. |
| **Rủi ro bảo mật IPC, URL, PiP, Clear Cache & Backup** | **Đã hoàn tất** | Chuyển sang `WebViewCompat.addWebMessageListener` (`__ltNative`) giới hạn origin + fallback có kiểm tra `@Volatile currentPageUrl`; cứng hóa `UrlUtils` (chặn `\`, userinfo, control-char, bỏ `googleusercontent.com`/`gvt1.com`); bọc `try/catch` chống `BadParcelableException` ở `PipController`; thêm `onRenderProcessGone` recovery, `onTrimMemory`, selective `backup_rules.xml`/`data_extraction_rules.xml`, khóa JitPack theo group `com.github.TeamNewPipe`, tắt V1 signing, hỗ trợ `-PstrictReleaseSigning=true` và lược bỏ `Log.v`/`Log.d` bằng ProGuard. |
| **Lỗi scriptlets, bão IPC 1Hz & độ bền Android 8–15** | **Đã hoàn tất** | Chặn bão `syncMediaState` 1Hz, sửa lỗi `browse_interceptor` cướp click nhầm, bỏ `touchstart` không passive ở `download_button`, sửa lỗi `youtube_defuser` chặn pause thật, null-proto maps cho `sponsorblock`, mở khóa retry lỗi `null` & kiểm tra `id` ở `ReturnDislikeClient`, streaming `JsonReader` + `429 Retry-After` backoff, `MediaService` pre-start trong `onActivityPaused()` + `LruCache RGB_565` + `onTaskRemoved()`, chuyển `FullscreenController` sang `WindowInsetsControllerCompat`. |
| **Độ phủ kiểm thử tự động còn mỏng** | **Đã hoàn tất** | Mở rộng lên **7 bộ JVM Unit Test** (`DownloadHelpersTest`, `MuxTimestampNormalizerTest`, `DownloadRangeValidatorTest`, `AdBlockEngineTest`, `UrlAndCacheValidationTest`, `SponsorBlockClientTest`, `ReturnDislikeClientTest`) và bổ sung bộ **12 bài kiểm thử hành vi JS/CSS** trong `scripts/test-scriptlets.mjs`. |

---

## 2. Đề Xuất Mở Rộng Tương Lai (Tùy Chọn)

1. **Tích hợp `node scripts/test-scriptlets.mjs` vào `.github/workflows/build-apk.yml`:** Hiện CI đã chạy `node --check` và `./gradlew testDebugUnitTest assembleRelease`; có thể thêm một bước chạy `node scripts/test-scriptlets.mjs` ngay trên CI để bảo vệ tự động 12 bất biến JS/CSS trên mọi PR.
2. **Cập nhật bộ lọc từ xa có chữ ký (Remote Filter Update):** Cho phép tải danh sách `blocked_domains.txt` và `cosmetic_rules.css` mới mà không cần phát hành lại APK khi YouTube đổi DOM.
3. **Engine lọc nâng cao (Tùy chọn):** Đóng gói engine lọc cú pháp uBlock Origin/EasyList đầy đủ qua JNI nếu nhu cầu lọc vượt xa tập luật host/path hiện tại.
