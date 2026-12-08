# Giao Diện Giao Tiếp & Lưu Trữ (API & Storage)

Tài liệu này mô tả giao thức giao tiếp hai chiều giữa JavaScript và Kotlin Native, cơ chế điều khiển `MediaService` nội bộ, bảo mật `RemoteAction` của cửa sổ PiP và cấu trúc lưu trữ/sao lưu dữ liệu trong **LiteTube**.

---

## 1. Giao Tiếp Hai Chiều JavaScript ↔ Kotlin Native

### A. Kênh Chính Giới Hạn Origin: `WebViewCompat.addWebMessageListener` (`window.__ltNative`)
`com.kaz.litetube.playback.WebBridge` cung cấp kênh chính an toàn thông qua `WebBridge.createWebMessageListener()`, được `MainActivity` gắn duy nhất trên tập origin `AppWebViewClient.YOUTUBE_SCRIPT_ORIGINS` (`https://m.youtube.com`, `https://www.youtube.com`, `https://youtube.com`, `https://music.youtube.com`):
- **Ràng buộc bảo mật tại tầng Native:** Bắt buộc `isMainFrame == true`, scheme `https`, `UrlUtils.isYouTubeHost(sourceOrigin.host)` và payload dạng `TYPE_STRING` (giới hạn kích thước, độ dài trường, kiểm tra `UrlUtils.isValidVideoId` / `UrlUtils.normalizeWatchUrl`).
- **7 lược đồ JSON chuẩn (`WebBridge.dispatchMessageJson`):**

| `type` | Các trường JSON | Chức năng |
| :--- | :--- | :--- |
| `openWatchLayer` | `url` | Xác thực qua `UrlUtils.normalizeWatchUrl()` trước khi mở trên `PlayerSheetController`. |
| `minimizePlayer` | *(không có)* | Thu gọn tầng Player xuống MiniPlayer (`playerSheet.collapse()`). |
| `openSettings` | *(không có)* | Mở `SettingsBottomSheet` khi chọn mục *"Cài đặt LiteTube"* tại `m.youtube.com/select_site`. |
| `fetchSponsorSegments` | `videoId` | Gọi `SponsorBlockClient` (tiền tố SHA-256 4 ký tự) và trả kết quả về `window.__liteTubeSponsor.onSegments(...)`. |
| `fetchDislikeCount` | `videoId` | Gọi `ReturnDislikeClient` và trả kết quả (hoặc `null` khi lỗi) về `window.__liteTubeRyd.onVotes(...)`. |
| `requestDownload` | `videoId`, `title`, `channel` | Mở `DownloadBottomSheet` để trích xuất luồng và đưa vào hàng đợi `VideoDownloadService`. |
| `onMediaState` | `playing`, `videoId`, `title`, `channel`, `posMs`, `durMs`, `videoWidth`, `videoHeight` | Cổng đồng bộ trạng thái duy nhất (đã chống bão 1Hz tại `yt_core_bridge.js`), cập nhật `PlaybackState`, MiniPlayer, tỷ lệ PiP và `MediaService`. |

### B. Kênh Dự Phòng Cho WebView Cũ: `@JavascriptInterface` (`window.AndroidBridge`)
Khi thiết bị không hỗ trợ `WebViewFeature.WEB_MESSAGE_LISTENER`, `yt_core_bridge.js` (`core.bridge`) tự động chuyển sang gọi 7 phương thức `@JavascriptInterface` tương ứng trên `window.AndroidBridge`:
- Toàn bộ tham số đều nhận `String?` an toàn trước giá trị `null`/`undefined` từ JS.
- Mỗi lệnh đều xác thực nguồn qua `UrlUtils.isYouTubeUrl(currentUrlProvider())`, đọc từ `@Volatile AppWebViewClient.currentPageUrl` (tuyệt đối không gọi `WebView.url` từ luồng `JavaBridge`).

### C. Chiều Android → Web: Lệnh Điều Khiển & Callback Kết Quả
- **`PlaybackCoordinator.runPipCommand`** kiểm tra `UrlUtils.isYouTubeUrl` trước khi gọi `window.__bravePip` (`enter`, `exit`, `enterAudioOnlyFromPip`, `dismissAndStop`, `play`, `pause`, `toggle`, `next`, `previous`, `seekTo(ms)`, `setBackground(bool)`, `resync`).
- **`PlayerSheetController`** gọi `window.__liteTube.navigateWatch(relPath)`, `window.__liteTube.stopAndReleaseMedia()` và `window.__liteTube.setMiniMode(bool)`.
- **`AppWebViewClient.syncRuntimeSettingsAndStyles`** đồng bộ cài đặt tức thì qua `window.__liteTube.applySettings(settingsJson)` và chỉ thay thế `ScriptHandler` khi chuỗi JSON cài đặt thực sự thay đổi.
- **`MainActivity`** phản hồi kết quả bất đồng bộ qua `WeakReference` + kiểm tra `UrlUtils.isYouTubeUrl`, truyền JSON an toàn bằng `JSON.parse(JSONObject.quote(...))`.

---

## 2. Cơ Chế Điều Khiển Media & Bảo Mật PiP Actions

### A. Giao Tiếp Nội Bộ `PlaybackCoordinator` ↔ `MediaService`
- Không dùng global broadcast cho điều khiển media.
- Các nút Notification (`ACTION_NOTIF_PREV`, `ACTION_NOTIF_PLAY`, `ACTION_NOTIF_PAUSE`, `ACTION_NOTIF_NEXT`, `ACTION_NOTIF_DISMISS`) dùng `PendingIntent.getService(...)` gọi trực tiếp `MediaService` (`android:exported="false"`).
- `MediaService` giữ `commandListener` bằng `WeakReference<CommandListener>`, chuyển lệnh trong cùng tiến trình, tự dừng khi rút tai nghe (`ACTION_AUDIO_BECOMING_NOISY`) hoặc khi bị vuốt tắt task (`onTaskRemoved`), và **không gọi `AudioManager.requestAudioFocus()`** để tránh tranh chấp với Chromium audio focus.

### B. Khóa Phiên & Chống DoS Cho PiP (`PipController`)
Do các `RemoteAction` của PiP được gọi từ `com.android.systemui`, `PipController` đăng ký `BroadcastReceiver` với `RECEIVER_EXPORTED` kèm 2 lớp phòng vệ:
1. Sinh khóa phiên ngẫu nhiên `pipAuthToken = UUID.randomUUID().toString()` đính kèm vào `EXTRA_PIP_TOKEN` cho 4 action (`PIP_HEADPHONES`, `PIP_PLAY`, `PIP_PAUSE`, `PIP_NEXT`); từ chối mọi broadcast sai token.
2. Đặt `intent.setExtrasClassLoader(activity.classLoader)` và bọc toàn bộ `onReceive()` trong `try/catch` để chống lỗi `BadParcelableException` từ Intent giả mạo.

---

## 3. Cơ Chế Lưu Trữ, Bộ Nhớ Đệm & Sao Lưu (Storage & Backup)

### A. Cấu Hình Ứng Dụng (`SharedPreferences` + Selective Backup)
- **Tên bảng:** `youtube_lite_prefs` (có cache snapshot trong RAM tại `AppSettings` và tự phục hồi nếu gặp `ClassCastException`).
- **Các khóa cấu hình:**
  - `adblock_enabled` (`Boolean`, mặc định `true`) $\rightarrow$ JSON `adblock`
  - `sponsorblock_enabled` (`Boolean`, mặc định `true`) $\rightarrow$ JSON `sponsorBlock`
  - `return_dislike_enabled` (`Boolean`, mặc định `true`) $\rightarrow$ JSON `returnDislike`
  - `ambient_blur_px` (`Int`, `0..120`, mặc định thích ứng: `0` trên máy RAM thấp `<= 4.5 GiB` / `isLowRamDevice`, `25` trên máy thường) $\rightarrow$ JSON `ambientBlur`
  - `background_play_enabled` (`Boolean`, mặc định `true`) $\rightarrow$ JSON `backgroundPlay`
  - `auto_pip_enabled` (`Boolean`, mặc định `true`) $\rightarrow$ JSON `autoPip`
  - `preload_cache_enabled` (`Boolean`, mặc định `true`, giữ lại vì tương thích tùy chọn) $\rightarrow$ JSON `preloadCache`
- **Quy tắc sao lưu chọn lọc (`res/xml/backup_rules.xml` & `res/xml/data_extraction_rules.xml`):** Chỉ cho phép sao lưu `sharedpref/youtube_lite_prefs.xml`; loại trừ hoàn toàn `root/app_webview` (cookie/phiên Google), `database`, `file` và `external`.

### B. Bộ Nhớ Đệm Trình Duyệt & Dọn Dẹp An Toàn
- Lưu đệm tài nguyên web do **Chromium HTTP Disk Cache** đảm nhiệm trực tiếp; `WebResourceCacheManager` đã ngưng chạy tại `shouldInterceptRequest` và chỉ còn giữ vai trò dọn thư mục cũ `cacheDir/yt_static_cache/` (chạy nền sau 5s từ `LiteTubeApp` hoặc khi bấm Xóa bộ nhớ đệm).
- `AppSettings.clearAppCacheAsync()` **tuyệt đối không xóa `cacheDir/WebView` và không đụng `noBackupFilesDir/dl_tmp`**; việc dọn cache Chromium được thực hiện đúng chuẩn qua một lệnh `WebView.clearCache(true)`.

### C. Lưu Trữ Video Tải Xuống (`DownloadStorageHelper` & `VideoDownloadService`)
- **Thư mục tạm an toàn:** `context.noBackupFilesDir/dl_tmp/` (tách khỏi `cacheDir` để OS/Clear Cache không xóa giữa chừng khi đang tải; dọn tự động file mồ côi khi khởi động dịch vụ cùng legacy `cacheDir/dl_tmp`).
- **Tối ưu dung lượng đỉnh (3x $\rightarrow$ 2x):** Sau khi `MediaMuxerHelper.mux()` hoàn tất, `videoTemp` và `audioTemp` được xóa ngay trước khi sao chép tệp đích (bộ đệm 256 KB + `fd.sync()`).
- **Thư mục đích:** `Downloads/LiteTube/` (`MediaStore.Downloads` với `IS_PENDING` trên Android 10–14+; ghi nguyên tử `.lt_<uuid>.part` + kiểm tra `canonicalPath` + `renameTo` + `MediaScannerConnection` trên Android 8–9).
