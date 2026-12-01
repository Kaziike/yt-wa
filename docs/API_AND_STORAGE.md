# Giao Diện Giao Tiếp & Lưu Trữ (API & Storage)

Tài liệu này mô tả giao thức giao tiếp giữa JavaScript và Kotlin Native, cơ chế điều khiển `MediaService` nội bộ, bảo mật `RemoteAction` của cửa sổ PiP và cấu trúc lưu trữ dữ liệu trong **LiteTube**.

---

## 1. Giao Tiếp Hai Chiều JavaScript ↔ Kotlin Native

### A. Chiều Web → Android: `WebBridge` (`window.AndroidBridge`)
Lớp `com.kaz.litetube.playback.WebBridge` được tách độc lập khỏi `MainActivity` (có phương thức `detach()` gỡ tham chiếu khi hủy) với **7 phương thức `@JavascriptInterface`**:

| Phương thức | Tham số | Chức năng |
| :--- | :--- | :--- |
| `openWatchLayer(url)` | `url: String` | Nhận URL video từ tầng Browse, xác thực domain YouTube qua `UrlUtils.normalizeWatchUrl()` trước khi mở trên `PlayerSheetController`. |
| `minimizePlayer()` | *(Không có)* | Thu gọn tầng Player xuống MiniPlayer (`playerSheet.collapse()`). |
| `openSettings()` | *(Không có)* | Mở `SettingsBottomSheet` khi người dùng chọn mục *"Cài đặt LiteTube"* tại `m.youtube.com/select_site`. |
| `fetchSponsorSegments(videoId)` | `videoId: String` | Gọi `SponsorBlockClient` ở tầng native (qua tiền tố SHA-256 4 ký tự, vượt qua CSP `connect-src`) và trả kết quả về `window.__liteTubeSponsor.onSegments(...)`. |
| `fetchDislikeCount(videoId)` | `videoId: String` | Gọi `ReturnDislikeClient` ở tầng native và trả kết quả về `window.__liteTubeRyd.onVotes(...)`. |
| `requestDownload(videoId, title, channel)` | `videoId: String`, `title: String`, `channel: String` | Mở `DownloadBottomSheet` để trích xuất luồng video/âm thanh và tải xuống qua `VideoDownloadService`. |
| `onMediaState(...)` | `playing: Boolean`, `videoId: String`, `title: String`, `channel: String`, `posMs: Long`, `durMs: Long`, `videoWidth: Int`, `videoHeight: Int` | Cổng đồng bộ duy nhất (đã chống trùng lặp và tiết lưu `>= 950ms` ở `yt_core_bridge.js`), cập nhật đồng thời `PlaybackState`, MiniPlayer, tỷ lệ PiP và `MediaService`. |

### B. Chiều Android → Web: Lệnh Điều Khiển & Callback Kết Quả
- **`PlaybackCoordinator.runPipCommand`** gửi biểu thức gọn nhẹ tới `window.__bravePip` (`enter`, `exit`, `enterAudioOnlyFromPip`, `play`, `pause`, `toggle`, `next`, `previous`, `seekTo(ms)`, `setBackground(bool)`, `resync`).
- **`AppWebViewClient.syncRuntimeSettingsAndStyles`** đồng bộ cài đặt trực tiếp qua `window.__liteTube.applySettings(settingsJson)` (kích hoạt ngay listener trên `sponsorblock.js` và `return_dislike.js`).
- **`MainActivity`** phản hồi kết quả API bất đồng bộ về đúng WebView yêu cầu qua `window.__liteTubeSponsor.onSegments(videoId, segmentsJson)` và `window.__liteTubeRyd.onVotes(videoId, statsJson)`.

---

## 2. Cơ Chế Điều Khiển Media & Bảo Mật PiP Actions

### A. Giao tiếp nội bộ `PlaybackCoordinator` ↔ `MediaService`
- Không sử dụng global broadcast `RECEIVER_EXPORTED` cho điều khiển media.
- Các nút trên Notification (`ACTION_NOTIF_PREV`, `ACTION_NOTIF_PLAY`, `ACTION_NOTIF_PAUSE`, `ACTION_NOTIF_NEXT`) sử dụng `PendingIntent.getService(...)` gửi trực tiếp vào `MediaService` (`android:exported="false"`).
- `MediaService` chuyển lệnh về `PlaybackCoordinator` qua `MediaService.CommandListener` trong cùng tiến trình và tự động lắng nghe `AudioManager.ACTION_AUDIO_BECOMING_NOISY` để tạm dừng khi rút tai nghe.

### B. Khóa Phiên Cho Nút Điều Khiển PiP (`PipController`)
Do các `RemoteAction` của cửa sổ PiP được gọi bởi `com.android.systemui`, `PipController` sinh một khóa ngẫu nhiên `pipAuthToken = UUID.randomUUID().toString()` trong bộ nhớ cho mỗi phiên chạy và đính kèm vào `EXTRA_PIP_TOKEN` của 4 action:
- `com.kaz.litetube.PIP_HEADPHONES`
- `com.kaz.litetube.PIP_PLAY`
- `com.kaz.litetube.PIP_PAUSE`
- `com.kaz.litetube.PIP_NEXT`

Mọi Intent không mang đúng `EXTRA_PIP_TOKEN` đều bị từ chối ngay lập tức.

---

## 3. Cơ Chế Lưu Trữ Dữ Liệu (Storage)

### A. Cấu Hình Ứng Dụng (`SharedPreferences`)
- **Tên bảng lưu trữ:** `youtube_lite_prefs`.
- **Các khóa cấu hình:**
  - `adblock_enabled` (`Boolean`, mặc định `true`) -> JSON key `adblock`
  - `sponsorblock_enabled` (`Boolean`, mặc định `true`) -> JSON key `sponsorBlock`
  - `return_dislike_enabled` (`Boolean`, mặc định `true`) -> JSON key `returnDislike`
  - `ambient_blur_px` (`Int`, phạm vi `0..120`, mặc định `50`) -> JSON key `ambientBlur`
  - `background_play_enabled` (`Boolean`, mặc định `true`) -> JSON key `backgroundPlay`
  - `auto_pip_enabled` (`Boolean`, mặc định `true`) -> JSON key `autoPip`
  - `preload_cache_enabled` (`Boolean`, mặc định `true`) -> JSON key `preloadCache`

### C. Lưu Trữ Video Tải Xuống (`DownloadStorageHelper`)
- **Thư mục đích:** `Downloads/LiteTube/` (trên Android 10+ API 29–34 ghi trực tiếp qua `MediaStore.Downloads.EXTERNAL_CONTENT_URI` với `IS_PENDING`, không cần quyền bộ nhớ; trên Android 8–9 API 26–28 lưu vào `Environment.DIRECTORY_DOWNLOADS/LiteTube` và quét `MediaScannerConnection`).
- **Tệp tạm:** Lưu tạm trong `cacheDir/dl_tmp/` khi tải và ghép luồng `MediaMuxer`, tự động xóa sạch trong khối `finally` ngay sau khi hoàn tất/hủy/lỗi.

### B. Bộ Nhớ Đệm Tài Nguyên Tĩnh (`WebResourceCacheManager`)
- **Tầng RAM:** `LruCache` tối đa `12 MB`.
- **Tầng Đĩa:** `context.cacheDir/yt_static_cache/` (tối đa `50 MB`, cắt tỉa LRU về `40 MB`, thời hạn TTL `7 ngày`).
- **Định danh khóa:** Mã băm `SHA-256` của URL đã chuẩn hóa (`<key>.bin` và `<key>.meta`), ghi an toàn qua file tạm theo từng luồng kèm khóa Single-flight và kiểm tra MIME chống lỗi Captive Portal.
