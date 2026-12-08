# Hướng Dẫn Chi Tiết Tầng Native Android (Kotlin)

Tài liệu này phân tích chi tiết các lớp Kotlin Native trong **LiteTube**, phản ánh đầy đủ kiến trúc sau đợt tối ưu khởi động, tải video chuẩn PTS, bảo mật và ổn định Android 8–15.

---

## 1. `LiteTubeApp.kt` & `MainActivity.kt` - Khởi Động, Vòng Đời & Phục Hồi WebView

### A. `LiteTubeApp.kt` (`Application`)
- Khởi chạy luồng nền daemon ngay tại `onCreate()` để làm ấm đồng thời `AppSettings.warmup()`, `AdBlockEngine.init()` và `WebAssetRepository.init()`.
- Lên lịch sau **5 giây** (ưu tiên nền thấp) gọi `WebResourceCacheManager.clearLegacyDiskCache()` để dọn dẹp sạch bộ đệm tĩnh cũ của phiên bản trước mà không làm chậm khung hình đầu tiên.

### B. `MainActivity.kt`
- **Chống crash thiếu WebView:** Bọc `ActivityMainBinding.inflate` để bắt `MissingWebViewPackageException` hiển thị thông báo thân thiện.
- **Lazy `playerWebView` (`ensurePlayerWebView`):** Chỉ khởi tạo `KeepAliveWebView` tầng Player và chèn vào `binding.playerPanel` tại chỉ số `0` khi mở video đầu tiên; gắn thanh tiến trình 3dp `playerProgressBar`.
- **Watch Deep Link ưu tiên tức thì:** Chuẩn hóa URL qua `UrlUtils.normalizeInAppUrl()`; nếu là link `/watch`, nạp trực tiếp trên `playerWebView` và trì hoãn nạp `HOME_URL` trên `browseWebView` cho đến khi tầng Browse lộ diện.
- **Bảo mật WebSettings & Bridge:**
  - Gắn `WebViewCompat.addWebMessageListener` (`WebBridge.WEB_MESSAGE_OBJECT_NAME = "__ltNative"`, `AppWebViewClient.YOUTUBE_SCRIPT_ORIGINS`) cùng fallback `addJavascriptInterface` (`AndroidBridge`) cấp nguồn qua `@Volatile currentPageUrl`.
  - Tắt `geolocationEnabled`, `javaScriptCanOpenWindowsAutomatically`, bỏ `databaseEnabled` đã lỗi thời, đặt `MIXED_CONTENT_NEVER_ALLOW`, bật `safeBrowsingEnabled = true` (API 26+) và từ chối `onPermissionRequest`.
- **Phục hồi tiến trình Renderer & Quản lý RAM:**
  - `onRenderProcessGone`: hủy sạch WebView hỏng, dựng lại WebView mới kèm đầy đủ client/bridge/listener, chặn vòng lặp crash (tối đa 2 lần trong 30s) và trì hoãn tải lại Browse nếu Player đang `EXPANDED`.
  - `setRendererPriorityPolicy`, `onTrimMemory` / `onLowMemory` (xả `playerWebView` đang ở trạng thái warm-keep nếu hệ thống thiếu RAM), chỉ gọi `clearCache(true)` 1 lần duy nhất, gọi `playbackCoordinator.onActivityPaused()` trong `onPause()`, hỗ trợ `onPictureInPictureRequested()` (API 30+), và dọn `fullscreenController.release()` trong `onDestroy()`.

---

## 2. Gói `ui/` & `view/` - Sliding Sheet, PiP, Fullscreen & Touch

### A. `ui/PlayerSheetController.kt` & `view/DraggablePlayerLayout.kt`
- **Trạng thái `PanelState` (`HIDDEN`, `EXPANDED`, `COLLAPSED`):**
  - **SPA Video Switching:** Khi `playerWebView` đã ở trên YouTube và không mở lại đúng video vừa đóng, gọi `window.__liteTube.navigateWatch(relPath)` kèm **watchdog 600ms** (tự hủy khi `onPlayerUrlNavigated()` báo URL đổi; fallback `loadUrl()` nếu quá hạn).
  - **Warm-Keep sau `close()`:** Gọi `window.__liteTube.stopAndReleaseMedia()` + `pauseRendering()`, giữ ấm **30 giây** (máy RAM thấp) hoặc **90 giây** (máy thường) trước khi nạp `about:blank`; cung cấp `unloadIdlePlayerNow()` cho `onTrimMemory`.
  - **Tối ưu render & cảm ứng:** Gọi `browseWebView.pauseRendering()` khi `EXPANDED`; `DraggablePlayerLayout` kích hoạt `onVideoZoneTouchDown` để `browseWebView.resumeRendering()` tức thì tại `ACTION_DOWN` trước khi vuốt xuống. Khi `COLLAPSED`, gọi `core.setMiniMode(true)` và thu gọn `playerPanel` về đúng 64dp `Gravity.BOTTOM`.
  - **Ổn định UI:** Ẩn `playerProgressBar` (`View.GONE`) ngay khi `playback.isPlaying` chuyển `true` (lưới an toàn cho chuyển SPA), song song hóa phép đo `collapse()` với timeout 120ms, tránh gán lại `layoutParams` thừa, sửa `waitForFullWindowThen()` cho đa cửa sổ và bảo vệ toàn bộ callback bất đồng bộ bằng cờ `released`.
- `DraggablePlayerLayout` cập nhật `density` & `touchSlop` trong `onConfigurationChanged` và giải phóng `VelocityTracker` trong `onDetachedFromWindow()`.

### B. `view/KeepAliveWebView.kt`
- Loại bỏ lời gọi trùng `super.onWindowVisibilityChanged`; cung cấp cặp `pauseRendering()` / `resumeRendering()` cân bằng.
- `safeDestroy(legacyBridgeName, webMessageObjectName)` gỡ sạch `WebMessageListener`, `JavascriptInterface`, đặt lại `webViewClient` và bỏ qua `loadUrl("about:blank")` dư thừa trước `destroy()`.

### C. `ui/PipController.kt` & `ui/FullscreenController.kt`
- **`PipController`:**
  - Giữ `RECEIVER_EXPORTED` + khóa phiên ngẫu nhiên `EXTRA_PIP_TOKEN`; bọc `onReceive()` trong `try/catch` + `setExtrasClassLoader(activity.classLoader)` chống `BadParcelableException`.
  - Cache `RemoteAction` (`Icon` + `PendingIntent`) và `maxPipActions`, chỉ gọi `setPictureInPictureParams()` khi trạng thái thực sự đổi (state-diffing).
  - Hỗ trợ `onPictureInPictureRequested(): Boolean` và tránh gọi trùng `enterPictureInPictureMode()` trong `onUserLeaveHint()` trên API 31+ (vẫn chuẩn bị layout và khôi phục sạch trong `onActivityStopped()` nếu PiP không kích hoạt).
- **`FullscreenController`:** Chuyển từ `FLAG_FULLSCREEN` sang `WindowInsetsControllerCompat` (`BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`) + lưu/khôi phục `LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES` (API 28+), hỗ trợ cả 2 tầng WebView và `release()`.

### D. `ui/SettingsBottomSheet.kt` & `ui/DownloadBottomSheet.kt`
- Cả hai đều áp dụng `WeakReference` single-dialog guard (chặn mở đè nhiều hộp thoại) và kiểm tra `isShowing && !isFinishing && !isDestroyed` trên mọi callback bất đồng bộ.
- `SettingsBottomSheet` hiển thị nhãn mặc định Ambient Blur thích ứng theo `AppSettings.getDefaultAmbientBlurPx(activity)`.
- `DownloadBottomSheet` hủy `Future` trích xuất (`Future.cancel(true)`) khi đóng hoặc bấm Thử lại, đồng thời phân biệt thông báo lỗi mạng vs lỗi giới hạn tần suất 429/ReCaptcha.

---

## 3. Gói `network/` - Lọc Mạng, Tài Nguyên, URL & API Cộng Đồng

### A. `network/WebAssetRepository.kt` & `network/AppWebViewClient.kt`
- `WebAssetRepository.buildDocumentStartBundle(isBrowseMode, settingsJson)` gộp toàn bộ CSS (thoát chuỗi bằng `quoteJsString()` dùng `JSONObject.quote` + escape `U+2028`/`U+2029`, tiêm qua 1 thẻ `<style>` dùng `style.textContent`) và các scriptlets thành một khối IIFE duy nhất có subframe guard `(function(){ if(window!==window.top) return; ... })();`.
- `AppWebViewClient` chỉ đăng ký **1 `ScriptHandler` trên mỗi WebView** cho `YOUTUBE_SCRIPT_ORIGINS` (giảm từ 21 đăng ký xuống 1; chỉ thay thế khi JSON cài đặt thực sự đổi), có đường dự phòng WebView `< 89` bảo vệ bởi `if(!window.__liteTube){...}`.
- Duy trì `@Volatile var currentPageUrl`, kích hoạt `onRenderProcessGoneCallback` (trả về `true`), `onUrlNavigatedCallback`, và thêm `Intent.CATEGORY_BROWSABLE` khi mở trình duyệt ngoài (`openExternalBrowser`).
- Trong `shouldInterceptRequest`: kiểm tra miễn trừ cho `recaptcha.net`, gọi `AdBlockEngine.isBlocked(uri)` (trả `200 application/json "{}"` cho `/youtubei/v1/log_event`, phản hồi rỗng cho quảng cáo khác) và giao phần còn lại cho Chromium HTTP Disk Cache gốc.

### B. `network/AdBlockEngine.kt` & `network/UrlUtils.kt`
- **`AdBlockEngine`:** Bổ sung `isBlocked(uri: Uri?)` và `internal isBlockedHostAndPath()` đối chiếu không cấp phát chuỗi: fast-path cho `/videoplayback` trên `*.googlevideo.com` không phải ad-host và CDN tĩnh (`i.ytimg.com`, `s.ytimg.com`, `fonts.gstatic.com`), khớp path không phân biệt hoa/thường mà không gọi `lowercase()`, tôn trọng tuyệt đối `RuleSnapshot` tường minh.
- **`UrlUtils`:** `parseHttpUrl()` từ chối `\`, ký tự điều khiển (`\u0000..\u001F`, `\u007F`), khoảng trắng, `@` userinfo, cổng/hostname không hợp lệ; loại bỏ `googleusercontent.com` và `gvt1.com` khỏi `ALLOWED_IN_APP_DOMAINS`; bổ sung `isValidVideoId()`, `isYouTubeUrl()`, `normalizeInAppUrl()`, mã hóa tham số `list` & kiểm tra `t` trong `normalizeWatchUrl()`, và chặn vòng lặp tự chuyển hướng trong `unwrapYouTubeRedirect()`.

### C. `network/SponsorBlockClient.kt` & `network/ReturnDislikeClient.kt`
- Đều sử dụng `UrlUtils.isValidVideoId`, daemon `ThreadPoolExecutor` có `allowCoreThreadTimeOut(true)`, bỏ backlog cũ khi người dùng chuyển video liên tục, xả `errorStream` để giữ TLS keep-alive, chạy callback ngoài `synchronized(cacheLock)`, hỗ trợ backoff `429 Retry-After` (kẹp tối đa 60s), error cooldown và `clearCache()`.
- **`SponsorBlockClient`:** Dùng streaming `android.util.JsonReader` (tự fallback `org.json.JSONArray` trong JVM Unit Test), `BoundedInputStream` phát hiện dữ liệu cắt cụt (tuyệt đối không lưu cache rỗng nếu bị cắt), và bảng tra cứu `sha256Hex`/`hashPrefix` tốc độ cao.
- **`ReturnDislikeClient`:** Xác thực trường `"id"` trả về từ API bằng `UrlUtils.isValidVideoId(rawId)` (fallback về `fallbackVideoId` nếu sai lệch/độc hại) và lưu negative cache cho HTTP 404.

### D. `network/WebResourceCacheManager.kt` & `settings/AppSettings.kt`
- `WebResourceCacheManager` dùng `ioExecutor` lazy daemon, không còn làm tác vụ ổ đĩa/DNS khi khởi động (`init()` nhẹ), cung cấp `@Synchronized clearLegacyDiskCache()` để dọn thư mục cũ `yt_static_cache/`.
- `AppSettings` bổ sung `warmup()`, phát hiện `isLowMemoryDevice()` (`isLowRamDevice` hoặc tổng RAM `<= 4.5 GiB`, tính mặc định Ambient Blur `0 px` vs `25 px`), cache snapshot cài đặt & chuỗi JSON trong RAM, tự phục hồi `ClassCastException` SharedPreferences, và bảo đảm `clearAppCacheAsync()` **không bao giờ** xóa `cacheDir/WebView` hay `noBackupFilesDir/dl_tmp`.

---

## 4. Gói `playback/` & `service/` - Điều Phối Phát & MediaService

### A. `playback/WebBridge.kt` & `playback/PlaybackCoordinator.kt`
- **`WebBridge`:** Cung cấp `createWebMessageListener()` (xác thực `isMainFrame`, `https`, `isYouTubeHost`, `TYPE_STRING`) + `internal dispatchMessageJson()` cho 7 lược đồ JSON, song song các phương thức `@JavascriptInterface` bảo vệ bằng `UrlUtils.isYouTubeUrl(currentUrlProvider())`.
- **`PlaybackCoordinator`:** Nhận lazy provider cho cả 2 WebView; bổ sung `onActivityPaused()` (pre-start `MediaService` khi vẫn trong cửa sổ foreground để tránh lỗi `ForegroundServiceStartNotAllowedException` trên Android 12–15), `onPlayerNavigated(url)`, hàng rào chặn `videoId` cũ trong **2.500 ms** khi chuyển bài, dùng `stopService()` thay vì `startService(ACTION_STOP)`, chống gửi trùng lặp cập nhật tới `MediaService`, gọi `dismissAndStop()` nguyên tử khi đóng PiP và kẹp biên `onMediaSeekTo`.

### B. `service/MediaService.kt`
- Lưu `commandListener` bằng `WeakReference<CommandListener>`; **tuyệt đối không gọi `AudioManager.requestAudioFocus()`**.
- Bổ sung `onTaskRemoved()`, `setDeleteIntent(ACTION_NOTIF_DISMISS)`, phục hồi sạch nếu `startForeground()` ném ngoại lệ (`stopPlayback()`), chống cập nhật trùng lặp `updatePlaybackState()`, giữ `PARTIAL_WAKE_LOCK` tối đa **3 giờ**.
- Tải ảnh thu nhỏ ưu tiên `mqdefault` $\rightarrow$ `hqdefault` giới hạn `480px` / `512KB`, giải mã `Bitmap.Config.RGB_565` kết hợp `LruCache` 8 mục, kiểm tra `UrlUtils.isValidVideoId`, hủy tải cũ bằng `Future.cancel(true)` khi đổi bài và xả `errorStream`.

---

## 5. Gói `download/` - Pipeline Tải Video & Ghép Luồng Native

- **`MuxTimestampNormalizer.kt`:** Lớp thuần Kotlin chuẩn hóa timestamp khi mux: bảo toàn nguyên vẹn out-of-order B-frame PTS cho video MP4 (giúp `MediaMuxer` sinh hộp `ctts` đầy đủ, triệt tiêu lỗi video giật/rớt FPS), tính chung mức dịch `baseShiftUs` cho cả hai track nếu nguồn có priming/edit-list âm, ép đơn điệu nghiêm ngặt cho audio (`<= last -> last + 1`) và không giảm cho video WebM, đồng thời theo dõi tiến trình high-water-mark không tụt lùi.
- **`MediaMuxerHelper.kt`:** Tích hợp `MuxTimestampNormalizer`, phát hiện kết thúc luồng chính xác qua `sampleTrackIndex < 0` (không dùng `sampleTime < 0L`), **không bao giờ** ghi gói 0-byte `BUFFER_FLAG_END_OF_STREAM` (tránh crash API 26–28), đưa `muxer.stop()` vào bên trong khối `try`, chỉ xóa `outputFile` lỗi sau khi gọi `muxer.release()`, tự mở rộng `ByteBuffer` động (dùng `extractor.sampleSize` trên API 28+ và nhân đôi khi gặp `IllegalArgumentException` tối đa 16 MB trên API 26–27), áp dụng `KEY_ROTATION` $\rightarrow$ `muxer.setOrientationHint()`.
- **`DownloadModels.kt` & `VideoStreamExtractor.kt`:**
  - `VideoStreamExtractor` dùng `MediaCodecList` (API 29+ `isHardwareAccelerated && !isSoftwareOnly`; API 26–28 kiểm tra tên decoder phần mềm) xếp hạng `CodecPreferenceRank` (`H.264 > HW-VP9 > HW-HEVC > HW-AV1 > SW-VP9 > SW-HEVC > SW-AV1`) thay cho mẹo cộng bitrate cũ, bổ sung `resolveFps`, lọc codec Dolby/EC-3 không tương thích, ưu tiên stereo AAC hơn 5.1, trả về `Future<*>` hủy được từ `extractAsync` và cung cấp `refreshStreamUrl()` khớp đúng `targetItag` khi gặp HTTP 403.
  - `DownloadModels` bổ sung `DownloadRangeValidator` và `sanitizeFileName` cắt chuẩn UTF-8 `<= 200 byte` không rách surrogate pair emoji, kiểm tra allowlist phần mở rộng và chặn tên dành riêng DOS.
- **`NewPipeHttpDownloader.kt`, `VideoDownloadService.kt` & `DownloadStorageHelper.kt`:**
  - `NewPipeHttpDownloader` giữ HTTP/1.1 Keep-Alive (chỉ ngắt khi lỗi/chưa đọc hết), ghim `Accept-Encoding: gzip`, giới hạn body 10 MB.
  - `VideoDownloadService` đặt thư mục tạm ở `noBackupFilesDir/dl_tmp` (dọn nền tệp mồ côi & legacy `cacheDir/dl_tmp`), kiểm tra `StatFs` trước khi tải & sau khi mux, tải từng chunk **8 MB** Keep-Alive có xác thực `Content-Range` + phát hiện cắt cụt + tự refresh URL 1 lần khi HTTP 403 + ngắt sớm 404/410 + đóng socket bất đồng bộ khi bấm Hủy, xóa ngay tệp tạm video/audio sau khi `mux()` xong trước khi sao chép (đỉnh đĩa 2x), giữ `PARTIAL_WAKE_LOCK` có giới hạn, cài đặt `override fun onTimeout(startId: Int)` (1 tham số, tương thích `compileSdk = 34` và Android 14/15), sửa lỗi thoát khi Hủy lúc rảnh và hiển thị hàng đợi `(+N đang chờ)`.
  - `DownloadStorageHelper` dùng bộ đệm sao chép **256 KB** + kiểm tra `isCancelled` + kiểm tra đủ byte + `fd.sync()`, ghi nguyên tử `.lt_<uuid>.part` + kiểm tra `canonicalPath` + `renameTo` trên API 26–28.
