# Danh Sách Tính Năng & Trạng Thái Triển Khai (Features)

Tài liệu này tổng hợp toàn bộ các tính năng đã được triển khai trong ứng dụng **LiteTube**, trạng thái hiện tại, các file phụ trách và lưu ý kỹ thuật quan trọng khi bảo trì.

---

## 1. Ma Trận Tính Năng Tổng Quát

| Tên Tính Năng | Mô Tả Ngắn Gọn | Trạng Thái | File Liên Quan |
| :--- | :--- | :--- | :--- |
| **1. Khởi Động Nền & Lazy Player WebView** | `LiteTubeApp` làm ấm cài đặt/AdBlock/scriptlets ở nền; `playerWebView` tạo lười tại `playerPanel` index 0, trì hoãn nạp Home khi mở từ Watch Deep Link. | **Đã triển khai** | `LiteTubeApp.kt`<br>`MainActivity.kt`<br>`activity_main.xml` |
| **2. In-App MiniPlayer 2 Tầng + SPA Watch Reuse** | Lớp phát trượt nổi độc lập, chuyển video SPA nội bộ kèm watchdog 600ms, warm-keep 30s/90s sau khi đóng, tạm dừng `browseWebView` khi `EXPANDED` và đánh thức ngay tại `ACTION_DOWN`. | **Đã triển khai** | `PlayerSheetController.kt`<br>`DraggablePlayerLayout.kt`<br>`KeepAliveWebView.kt`<br>`yt_core_bridge.js` |
| **3. Bắt Chặn SPA Watch Router** | Bắt click Capture Phase & hook `pushState`/`replaceState` để mở video trên tầng Player mà không reload Browse, không cướp click link kênh/nút 3 chấm/Shorts. | **Đã triển khai** | `browse_interceptor.js`<br>`AppWebViewClient.kt`<br>`UrlUtils.kt` |
| **4. Chặn Quảng Cáo Tầng Mạng (Zero-Alloc `Uri`)** | Chặn domain/path quảng cáo & telemetry bằng `AdBlockEngine.isBlocked(uri)` `O(k)`, fast-path `/videoplayback` & CDN tĩnh, trả JSON `{}` cho `/youtubei/v1/log_event`. | **Đã triển khai** | `AdBlockEngine.kt`<br>`AppWebViewClient.kt`<br>`filters/blocked_domains.txt` |
| **5. Gọt InnerTube & Khắc Chế SSAI** | Tẩy `adPlacements`/`adSlots`/`playerAds`, phát hiện SSAI bằng fast-path class observer + tua 16x/Mute/Auto-skip, sửa lỗi chặn nút Pause thật (`isTrusted`), scope theo video chính. | **Đã triển khai** | `youtube_defuser.js`<br>`WebAssetRepository.kt` |
| **6. Cosmetic & UX CSS (WebView Cũ & Mini-Mode)** | Ẩn banner/upsell, bỏ toàn bộ `:has()` & wildcard selector, tiêm 1 gói qua `JSONObject.quote` + `style.textContent`, ẩn feed dưới player ở chế độ MiniPlayer. | **Đã triển khai** | `cosmetic_rules.css`<br>`player_ui.css`<br>`base_ux.css`<br>`WebAssetRepository.kt` |
| **7. Điều Khiển MediaSession Toàn Diện** | Điều khiển Play/Pause/Next/Prev/Seek từ Lockscreen, Notification, Bluetooth; `LruCache` ảnh thu nhỏ `RGB_565` (`mqdefault`/`hqdefault`), xử lý `onTaskRemoved` & `ACTION_NOTIF_DISMISS`. | **Đã triển khai** | `MediaService.kt`<br>`PlaybackCoordinator.kt` |
| **8. Picture-in-Picture (PiP) 3 Nút & Chống DoS** | Cửa sổ nổi tự co giãn tỷ lệ kẹp `[1/2.39, 2.39]`, 3 nút `[Headphones \| Play/Pause \| Next]`, cache `RemoteAction` + state-diff, khóa `EXTRA_PIP_TOKEN` + `try/catch`, hỗ trợ `onPictureInPictureRequested`. | **Đã triển khai** | `PipController.kt`<br>`pip_controller.js`<br>`PlaybackCoordinator.kt` |
| **9. Phát Âm Thanh Nền Android 8–15** | Giữ âm thanh liên tục khi khóa màn hình/chuyển app qua `KeepAliveWebView`, `onActivityPaused()` pre-start FGS và WakeLock tối đa 3 giờ (không gọi `AudioManager.requestAudioFocus()`). | **Đã triển khai** | `KeepAliveWebView.kt`<br>`MediaService.kt`<br>`PlaybackCoordinator.kt`<br>`AndroidManifest.xml` |
| **10. Kéo Để Tải Lại (Swipe-to-Refresh)** | Kéo từ trên xuống để làm mới trang chủ mượt mà trên tầng Browse. | **Đã triển khai** | `MainActivity.kt`<br>`activity_main.xml` |
| **11. Menu Cài Đặt Native Trong `select_site`** | Chèn mục *"Cài đặt LiteTube"* vào `m.youtube.com/select_site` (không gây reflow) mở `SettingsBottomSheet` có single-dialog guard & Xóa bộ nhớ đệm an toàn. | **Đã triển khai** | `SettingsBottomSheet.kt`<br>`AppSettings.kt`<br>`browse_interceptor.js`<br>`dialog_settings.xml` |
| **12. Tùy Chỉnh Độ Mờ Ambient Mode Thích Ứng** | Thanh trượt `0–120 px` áp dụng tức thì qua `--lt-ambient-blur` và `data-litetube-ambient="off"`; mặc định thích ứng `0 px` trên máy RAM thấp (`<= 4.5 GiB`) và `25 px` trên máy thường. | **Đã triển khai** | `AppSettings.kt`<br>`SettingsBottomSheet.kt`<br>`yt_core_bridge.js`<br>`player_ui.css` |
| **13. Bộ Nhớ Đệm Chromium Gốc & Dọn Cache An Toàn** | Sử dụng trực tiếp Chromium HTTP Disk Cache (ngưng intercept `WebResourceCacheManager`), tự dọn legacy `yt_static_cache/` sau 5s; nút Xóa Cache không đụng `cacheDir/WebView` hay `dl_tmp`. | **Đã triển khai** | `LiteTubeApp.kt`<br>`AppSettings.kt`<br>`WebResourceCacheManager.kt` |
| **14. Toàn Màn Hình Hiện Đại (`WindowInsetsControllerCompat`)** | Tự động xoay LANDSCAPE, ẩn thanh hệ thống bằng `WindowInsetsControllerCompat` + `LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES`, dọn sạch tài nguyên trong `release()`. | **Đã triển khai** | `FullscreenController.kt`<br>`MainActivity.kt` |
| **15. Bảo Mật Origin IPC, URL, Backup & Tự Phục Hồi** | Cầu nối `WebMessageListener` (`__ltNative`), `UrlUtils` chặn backslash/userinfo/control-char, tự tạo lại WebView khi `onRenderProcessGone`, `onTrimMemory`, selective `backup_rules.xml`. | **Đã triển khai** | `WebBridge.kt`<br>`UrlUtils.kt`<br>`MainActivity.kt`<br>`res/xml/backup_rules.xml`<br>`res/xml/data_extraction_rules.xml` |
| **16. Tích Hợp SponsorBlock (K-Anonymity)** | Tra cứu qua tiền tố SHA-256 4 ký tự bằng streaming `JsonReader` + `BoundedInputStream` + `429 Retry-After` backoff, null-proto maps, tự tua phân đoạn + vạch màu + Hoàn tác (hiển thị được cả khi Fullscreen). | **Đã triển khai** | `SponsorBlockClient.kt`<br>`sponsorblock.js`<br>`WebBridge.kt` |
| **17. Hiện Lại Số Dislike (Return YouTube Dislike)** | Khôi phục số Dislike (Watch & Shorts) + thanh tỷ lệ Like/Dislike, mở khóa retry khi lỗi `null`, xác thực `id` trả về qua `UrlUtils.isValidVideoId`, 404/429/5xx backoff. | **Đã triển khai** | `ReturnDislikeClient.kt`<br>`return_dislike.js`<br>`WebBridge.kt` |
| **18. Tải Video & Âm Thanh Chuẩn B-frame PTS (HW-Aware)** | `NewPipeExtractor v0.27.1` + xếp hạng giải mã phần cứng `MediaCodecList` (tránh SW AV1), 8 MB Keep-Alive + kiểm tra `Content-Range` + tự refresh HTTP 403, `MuxTimestampNormalizer` bảo toàn PTS B-frame (hộp MP4 `ctts`), lưu tạm `noBackupFilesDir/dl_tmp` (đỉnh đĩa 2x), xuất `Downloads/LiteTube`. | **Đã triển khai** | `MuxTimestampNormalizer.kt`<br>`MediaMuxerHelper.kt`<br>`VideoStreamExtractor.kt`<br>`VideoDownloadService.kt`<br>`DownloadStorageHelper.kt`<br>`DownloadModels.kt`<br>`DownloadBottomSheet.kt`<br>`download_button.js` |

---

## 2. Chi Tiết Một Số Tính Năng & Cơ Chế Nổi Bật

### A. In-App MiniPlayer 2 Tầng, Chuyển Video SPA & Warm-Keep
- **Tạo lười (`ensurePlayerWebView`):** `activity_main.xml` không còn khai báo tĩnh `playerWebView`; WebView phát chỉ được khởi tạo và chèn vào `playerPanel` tại chỉ số `0` (sau `miniPlayerBar`) khi người dùng mở video lần đầu hoặc vào từ Watch Deep Link.
- **Chuyển video nhanh không reload trang:** Khi `playerWebView` đã ở trên `m.youtube.com`, `PlayerSheetController` ưu tiên gọi `window.__liteTube.navigateWatch(relPath)` để SPA router của YouTube đổi video ngay trong trang; nếu sau **600ms** URL chưa thay đổi, watchdog tự fallback sang `loadUrl()`.
- **Tiết kiệm GPU & RAM:** Khi `EXPANDED`, `browseWebView` gọi `pauseRendering()` và tự gọi `resumeRendering()` ngay tại `ACTION_DOWN` trên khung video. Khi `COLLAPSED`, `core.setMiniMode(true)` ẩn phần bình luận/gợi ý bên dưới video. Khi bấm `[✕]`, `playerWebView` giải phóng media và giữ ấm **30s** (máy RAM thấp) / **90s** (máy thường) trước khi nạp `about:blank` (hoặc xả ngay khi hệ thống gọi `onTrimMemory`).

### B. Tải Video Mượt Chuẩn FPS (`MuxTimestampNormalizer` + HW Codec Ranking)
- **Bảo toàn B-frame PTS:** Thay vì ép `rawPts < lastPts -> lastPts` (vốn làm mất hộp `ctts` trong container MP4 và khiến video H.264 bị giật/rớt còn ~15–20 FPS), `MuxTimestampNormalizer` giữ nguyên PTS có thứ tự hiển thị ngoài thứ tự giải mã cho track video MP4, dịch cùng một `baseShiftUs` chung cho cả hai track nếu có edit-list âm, và chỉ ép đơn điệu cho audio/WebM.
- **Chọn codec ưu tiên giải mã phần cứng:** `VideoStreamExtractor` truy vấn `MediaCodecList` để ưu tiên `H.264 > HW-VP9 > HW-HEVC > HW-AV1 > SW-VP9 > SW-HEVC > SW-AV1`, tránh chọn luồng AV1 giải mã phần mềm trên máy Android 14/15 phổ thông (như Samsung A05, Honor X7d).
- **Truyền tải & Lưu trữ bền bỉ:** Tải từng đoạn **8 MB** dùng HTTP/1.1 Keep-Alive, xác thực chặt `Content-Range` chống ghép lệch byte hoặc cắt cụt file, tự làm mới URL đúng `itag` 1 lần khi gặp HTTP 403, kiểm tra dung lượng `StatFs` trước khi tải/sau khi mux, đặt tệp tạm ở `noBackupFilesDir/dl_tmp` và xóa tệp tạm video/audio ngay sau khi `mux()` xong để giảm đỉnh dung lượng đĩa từ 3x xuống 2x.

### C. Cầu Nối `__ltNative`, PiP 3 Nút & Tự Phục Hồi WebView
- Kênh IPC chính sử dụng `WebViewCompat.addWebMessageListener` (`__ltNative`) chỉ mở cho các origin YouTube chính thức, tự fallback sang `AndroidBridge` (có kiểm tra `@Volatile currentPageUrl`) trên WebView cũ.
- Cửa sổ PiP hiển thị tối đa 3 nút `[Headphones | Play/Pause | Next]`: bấm **Headphones** chuyển hẳn sang chỉ nghe âm thanh nền, bấm **[✕]** trên PiP gọi `dismissAndStop()` để dừng hẳn phát thay vì tiếp tục phát ngầm.
- Khi tiến trình WebView renderer bị Android OOM killer chấm dứt (`onRenderProcessGone`), `MainActivity` tự động tái tạo WebView sạch sẽ (tối đa 2 lần trong 30 giây để tránh vòng lặp crash).
