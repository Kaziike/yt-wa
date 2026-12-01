# Hướng Dẫn Chi Tiết Tầng Native Android (Kotlin)

Tài liệu này phân tích chi tiết logic lập trình, kiến trúc hướng đối tượng và các kỹ thuật chuyên sâu được áp dụng trong tầng mã nguồn Native Kotlin của ứng dụng **LiteTube**.

---

## 1. `MainActivity.kt` - Trình Điều Phối 2 Tầng View & In-App MiniPlayer

`MainActivity` là lớp trung tâm điều phối toàn bộ vòng đời, quản lý 2 tầng View độc lập, điều khiển chuyển động của MiniPlayer, xử lý Picture-in-Picture (PiP) và các kết nối IPC giữa JavaScript và Native.

### A. Quản Lý Trạng Thái Panel (`PanelState`)
```kotlin
enum class PanelState {
    HIDDEN,     // Chưa mở video nào, playerPanel ẩn hoàn toàn (GONE)
    EXPANDED,   // Đang xem video toàn màn hình, che kín tầng dưới
    COLLAPSED   // Đang thu nhỏ thành MiniPlayer Bar (cao 64dp) ở sát đáy
}
```

### B. Logic Chuyển Đổi Trạng Thái MiniPlayer
1. **`openVideoPlayer(url: String)`:**
   - Kích hoạt khi người dùng bấm vào một video trên Browse View (thông qua `AndroidBridge.openWatchLayer(url)`).
   - Thiết lập `playerPanel.layoutParams.height = MATCH_PARENT` và `gravity = Gravity.TOP`.
   - Hiển thị `playerPanel.visibility = View.VISIBLE`, reset translation Y về 0f.
   - Ẩn `miniPlayerBar`, hiện `btnMinimizePlayer` và `playerDragArea`.
   - Gọi `playerWebView.loadUrl(fullUrl)`.
   - Đặt `panelState = PanelState.EXPANDED`.

2. **`collapsePlayer()`:**
   - Kích hoạt khi bấm nút mũi tên xuống (`btnMinimizePlayer`), vuốt xuống trên `playerDragArea` hoặc bấm nút Back khi đang xem toàn màn hình.
   - Tính toán khoảng cách trượt: `targetY = (mainContainer.height - dpToPx(64f)).coerceAtLeast(0f)`.
   - Animate `playerPanel` trượt xuống `targetY` trong 260ms bằng `DecelerateInterpolator`.
   - **Kỹ thuật giải phóng cảm ứng:** Trong `withEndAction`, thay đổi `layoutParams.height = dpToPx(64f).toInt()` và `gravity = Gravity.BOTTOM`, đồng thời đặt `translationY = 0f` và `setBackgroundColor(Color.TRANSPARENT)`. Nhờ đó, toàn bộ diện tích màn hình phía trên hoàn toàn thuộc về `webView` (Browse View), người dùng lướt trang chủ mà không bị nuốt touch.
   - Animate `playerWebView` co tỉ lệ (`scaleX`, `scaleY`) và dịch chuyển `(translationX = 4dp, translationY = 3dp)` để hình ảnh video lọt vừa khít vào khoảng trống 104dp bên trái của `miniPlayerBar`.

3. **`expandPlayer()`:**
   - Kích hoạt khi chạm vào `miniPlayerBar` hoặc vuốt lên từ thanh MiniPlayer.
   - Trước khi animate, khôi phục `layoutParams.height = MATCH_PARENT`, `gravity = Gravity.TOP`, nhưng gán `translationY = targetY` (vị trí đáy).
   - Animate `playerPanel` trượt ngược lên `0f` và animate `playerWebView` bung to về `scale = 1f`.

4. **`closePlayer()`:**
   - Kích hoạt khi nhấn nút [X] (`btnMiniPlayerClose`) trên thanh MiniPlayer.
   - Animate trượt hẳn xuống dưới mép màn hình, ẩn `playerPanel`, nạp `about:blank` vào `playerWebView`, giải phóng tài nguyên và dừng `MediaService`.

---

## 2. `network/AppWebViewClient.kt` - Tích Hợp Lưới Chặn Mạng & SPA Router

Lớp kế thừa `WebViewClient` chịu trách nhiệm chặn các truy vấn mạng và tiêm các scriptlet phòng thủ.

### A. Phân Tách Hai Chế Độ (`isBrowseMode`)
- `isBrowseMode = true` (Dành cho `webView` - Browse View):
  - Tiêm `browseWatchInterceptorJs` để bắt link video và pushState SPA.
  - Ngăn Browse View tự chuyển trang sang `/watch`.
- `isBrowseMode = false` (Dành cho `playerWebView` - Player View):
  - Không chặn URL `/watch` để cho phép người dùng chuyển tiếp video gợi ý bên dưới trình phát.

### B. Logic Tại `shouldInterceptRequest`
```kotlin
override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
    val url = request?.url.toString()

    // 1. Kiểm tra bộ lọc quảng cáo native O(1)
    if (AdBlockEngine.isBlocked(url)) {
        return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
    }

    // 2. Kiểm tra bộ nhớ đệm tài nguyên tĩnh
    val cachedResponse = WebResourceCacheManager.intercept(request)
    if (cachedResponse != null) {
        return cachedResponse
    }

    return super.shouldInterceptRequest(view, request)
}
```

---

## 3. `network/WebResourceCacheManager.kt` - Quản Lý Bộ Nhớ Đệm Tĩnh

Quản lý việc lưu trữ và nạp các tài nguyên tĩnh của YouTube để giảm thời gian tải lặp lại:
- **Tài nguyên hỗ trợ:** Các file `.js` (Polymer, MWeb bundle), `.css`, `.woff2` (Roboto fonts), `.svg` và icon tĩnh.
- **Lưu trữ:** Lưu 2 tầng gồm Memory `LruCache` (12MB) và thư mục `cacheDir/yt_static_cache/` (50MB) với tên file là mã băm `SHA-256` của URL chuẩn hóa, sử dụng khóa `Single-Flight` và nén `gzip`.
- **Độ tin cậy:** Kiểm tra MIME Type thực tế (chống lỗi Captive Portal trả trang HTML đăng nhập), trả về `WebResourceResponse` với mã HTTP 200.
- **Tiện ích hệ thống:** Phối hợp cùng `AppSettings.computeFormattedCacheSizeAsync` và `AppSettings.clearAppCacheAsync` để tính toán và dọn dẹp trên luồng nền không chặn UI.

---

## 4. `service/MediaService.kt` - Quản Lý MediaSession & Background Audio

Đảm bảo âm thanh phát liên tục khi tắt màn hình điện thoại và kết nối với các thiết bị ngoại vi:
- **Loại Service:** `android:foregroundServiceType="mediaPlayback"`.
- **MediaSessionCompat:**
  - Khởi tạo session token và đăng ký `MediaSessionCompat.Callback()`.
  - Hỗ trợ đầy đủ các lệnh: `onPlay()`, `onPause()`, `onSkipToNext()`, `onSkipToPrevious()`, `onSeekTo(pos)`.
  - Bắn Broadcast Intent tương ứng (`ACTION_MEDIA_PLAY`, `ACTION_MEDIA_PAUSE`, `ACTION_MEDIA_SEEK`...) về `MainActivity` để điều khiển `playerWebView`.
- **NotificationCompat.MediaStyle:**
  - Hiển thị giao diện thông báo chuẩn Android với nút Play/Pause, Next, Previous và thanh tua thời gian thực.
  - Tự động ghim trên màn hình khóa (Lockscreen).
- **PowerManager WakeLock:** Giữ `PARTIAL_WAKE_LOCK` tối đa 2 giờ, ngăn CPU đi vào chế độ ngủ sâu làm nghẽn luồng giải mã âm thanh của WebView.

---

## 5. `settings/AppSettings.kt` - Quản Lý Cấu Hình Ứng Dụng

Đóng gói việc truy xuất `SharedPreferences` cho các tùy chọn:
- `isAdBlockEnabled` (Mặc định: `true`)
- `isSponsorBlockEnabled` (Mặc định: `true`)
- `isReturnDislikeEnabled` (Mặc định: `true`)
- `getAmbientBlurPx` / `setAmbientBlurPx` (`0..120`, mặc định: `50`)
- `isBackgroundPlayEnabled` (Mặc định: `true`)
- `isAutoPipEnabled` (Mặc định: `true`)
- `isPreloadCacheEnabled` (Mặc định: `true`)
- **Đồng bộ xuống Web:** Hàm `toJson(context)` đóng gói cài đặt dạng JSON để truyền xuống `window.__liteTubeInitialSettings` và `window.__liteTube.applySettings(...)`.

---

## 6. `network/SponsorBlockClient.kt` & `network/ReturnDislikeClient.kt`

Thực thi toàn bộ cuộc gọi HTTP bên thứ ba ở tầng Native Kotlin trên luồng nền (không bị chặn bởi CSP `connect-src` của `m.youtube.com`):
- **`SponsorBlockClient`:** Tính mã băm `SHA-256` của `videoId`, chỉ gửi 4 ký tự đầu (`https://sponsor.ajay.app/api/skipSegments/{prefix}`) để bảo vệ quyền riêng tư K-Anonymity, giải nén gzip, lọc cục bộ đúng `videoID` và lưu cache LRU trong RAM 30 phút (kèm gộp request trùng).
- **`ReturnDislikeClient`:** Gọi `https://returnyoutubedislikeapi.com/votes?videoId={id}`, giải nén gzip, cache LRU 15 phút và gộp request trùng.

---

## 7. Gói `download/` & `ui/DownloadBottomSheet.kt` - Tải Video & Ghép Luồng Native

- **`NewPipeHttpDownloader` + `VideoStreamExtractor`:** Khởi tạo `NewPipeExtractor v0.27.1` dùng `HttpURLConnection`, phân tách và xếp hạng luồng Video (ưu tiên MP4 progressive, MP4 H.264 + M4A ghép bằng `MediaMuxer`, dự phòng WebM VP9 + Opus cho 2K/4K) và luồng Chỉ âm thanh (M4A/WebM).
- **`MediaMuxerHelper`:** Dùng `android.media.MediaExtractor` + `android.media.MediaMuxer` tích hợp sẵn của Android để ghép hình ảnh & âm thanh thành `.mp4`/`.webm` không cần FFmpeg.
- **`VideoDownloadService` (`foregroundServiceType="dataSync"`):** Hàng đợi tải nền bằng yêu cầu chia đoạn `Range` (4 MB/chunk, thử lại tối đa 3 lần), cập nhật thông báo tiến trình, hỗ trợ nút Hủy và lưu kết quả qua `DownloadStorageHelper` vào `Downloads/LiteTube` (`MediaStore.Downloads` trên Android 10+, `WRITE_EXTERNAL_STORAGE` + `MediaScannerConnection` trên Android 8–9).
