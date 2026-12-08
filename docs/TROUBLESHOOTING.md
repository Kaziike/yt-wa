# Xử Lý Sự Cố & Lỗi Thực Tế (Troubleshooting)

Tài liệu này tổng hợp các sự cố kỹ thuật thực tế đã được phát hiện, điều tra và khắc phục triệt để trong quá trình phát triển và tối ưu **LiteTube**.

---

## 1. Video Tải Xuống Bị Giật, Rớt FPS (~15–20 FPS) Hoặc Mất Tiếng Trên Máy Phổ Thông

### Hiện tượng
Video 1080p/60fps tải xuống phát bị khựng hình rõ rệt dù file gốc trên YouTube rất mượt; trên một số máy Android 14/15 phổ thông (như Samsung A05, Honor X7d), video tải về còn gây nóng máy và rớt khung hình.

### Nguyên nhân đã xác minh
1. `MediaMuxerHelper` trước đây ép `if (rawPts < lastPts) rawPts = lastPts` đối với mọi frame, vô tình phá hủy thứ tự hiển thị B-frame của luồng H.264 và khiến `MediaMuxer` không sinh bảng `ctts` trong container MP4.
2. Logic chọn luồng cũ dùng mẹo cộng bitrate khiến máy Android 14+ đôi khi chọn luồng **AV1 giải mã phần mềm** thay vì H.264/VP9 giải mã phần cứng; ngoài ra việc ghi gói 0-byte `BUFFER_FLAG_END_OF_STREAM` có thể gây crash trên OEM API 26–28.

### Cách khắc phục
- Đưa vào `MuxTimestampNormalizer`: giữ nguyên vẹn PTS B-frame ngoài thứ tự cho video MP4, dịch chung một mức `baseShiftUs` nếu có edit-list âm, chỉ ép đơn điệu cho audio và video WebM.
- Bỏ hoàn toàn 0-byte EOS write, đưa `muxer.stop()` vào khối `try` (không nuốt lỗi file hỏng), và mở rộng `ByteBuffer` động tới 16 MB.
- `VideoStreamExtractor` truy vấn `MediaCodecList` để ưu tiên codec có bộ giải mã phần cứng (`H.264 > HW-VP9 > HW-HEVC > HW-AV1 > SW-*`).

---

## 2. Xóa Bộ Nhớ Đệm Làm Hỏng WebView Hoặc Hủy Nhầm Video Đang Tải

### Nguyên nhân & Cách khắc phục
- Trước đây việc xóa đệ quy `cacheDir` vừa có nguy cơ chạm vào thư mục nội bộ `cacheDir/WebView` của Chromium, vừa xóa mất `cacheDir/dl_tmp` đang chứa video tải dở.
- **Khắc phục:** Chuyển tệp tạm tải xuống sang `context.noBackupFilesDir/dl_tmp`, ngưng intercept của `WebResourceCacheManager` (dùng trực tiếp Chromium HTTP Disk Cache), và sửa `AppSettings.clearAppCacheAsync()` bỏ qua hoàn toàn `cacheDir/WebView` cùng `dl_tmp`, chỉ dọn Chromium cache qua một lần gọi chuẩn `WebView.clearCache(true)`.

---

## 3. Lỗi AAPT: `attribute android:layoutHeight not found`

### Nguyên nhân & Cách khắc phục
Trong file XML layout Android, thuộc tính kích thước bắt buộc viết theo chuẩn **snake_case** (`android:layout_width`, `android:layout_height`) thay vì camelCase.

---

## 4. PiP Bị Màn Hình Đen Nhưng Vẫn Có Tiếng (Black Screen on PiP)

### Nguyên nhân & Cách khắc phục
Đặt `LAYER_TYPE_HARDWARE` trên `WebView` tạo offscreen buffer xung đột khi cửa sổ co đột ngột về khung PiP (trong khi Activity đã bật `android:hardwareAccelerated="true"`). Khắc phục bằng cách luôn giữ `view.setLayerType(View.LAYER_TYPE_NONE, null)` trên cả 2 WebView.

---

## 5. Nút PiP, `RECEIVER_EXPORTED`, `BadParcelableException` & Tỷ Lệ Khung Hình

### Hiện tượng & Rủi ro
- `RemoteAction` của cửa sổ PiP được gọi từ `com.android.systemui` nên `RECEIVER_NOT_EXPORTED` sẽ làm liệt nút; ngược lại receiver exported cần chống lệnh giả mạo và chống Intent mang `Parcelable` lạ gây crash `BadParcelableException`.
- Video quá dọc hoặc quá rộng vượt đoạn `[1/2.39, 2.39]` gây `IllegalArgumentException` khi gọi `setAspectRatio`.

### Cách khắc phục
1. Điều khiển `MediaService` đi nội bộ trong tiến trình qua `WeakReference<CommandListener>` + `PendingIntent.getService` (`android:exported="false"`).
2. `PipController` giữ `RECEIVER_EXPORTED` kèm khóa phiên `EXTRA_PIP_TOKEN` (`UUID` sinh ngẫu nhiên mỗi phiên), gán `setExtrasClassLoader(activity.classLoader)` và bọc toàn bộ `onReceive()` trong `try/catch`.
3. Kẹp tỷ lệ qua `PipController.clampedAspectRatio()`, cache `RemoteAction` + state-diff tránh spam IPC, và hỗ trợ `onPictureInPictureRequested()` trên API 30+.

---

## 6. Crash Tiến Trình Renderer WebView (`onRenderProcessGone`) Trên Máy RAM Thấp

### Hiện tượng
Trên máy 3–4 GB RAM khi mở nhiều ứng dụng hoặc xem lâu, Android OOM killer có thể kết thúc tiến trình Chromium renderer, khiến ứng dụng bị văng trắng nếu Activity không xử lý `onRenderProcessGone`.

### Cách khắc phục
`AppWebViewClient.onRenderProcessGone()` trả về `true` và ủy quyền về `MainActivity` để `safeDestroy()` WebView hỏng, khởi tạo lại WebView mới gắn lại toàn bộ bridge/client/listener, kèm giới hạn tối đa 2 lần phục hồi trong 30 giây tránh vòng lặp crash; kết hợp `onTrimMemory()` tự xả `playerWebView` đang ở trạng thái warm-keep.

---

## 7. Vi Phạm Chính Sách Trusted Types CSP Khi Tiêm CSS Trên `m.youtube.com`

### Nguyên nhân & Cách khắc phục
YouTube Mobile chặn tuyệt đối việc gán `innerHTML` hay thực thi chuỗi không đáng tin. `WebAssetRepository.buildDocumentStartBundle()` thoát chuỗi CSS bằng `JSONObject.quote()` (+ escape `U+2028`/`U+2029`) và gán trực tiếp vào `style.textContent` của một phần tử `<style>` duy nhất — vừa tuân thủ 100% Trusted Types CSP, vừa loại bỏ hoàn toàn chi phí giải mã Base64/`TextDecoder`.

---

## 8. Tự Tua Mất Video Chính, Ẩn Mất Trình Phát Hoặc Bị Chặn Nút Pause Khi Có Quảng Cáo SSAI

### Nguyên nhân & Cách khắc phục
- Không bao giờ thêm `.ad-showing` hay `.ad-interrupting` vào `cosmetic_rules.css` (vì hai class này nằm trực tiếp trên `#movie_player`).
- `youtube_defuser.js` chỉ kích hoạt tua nhanh SSAI khi phát hiện lớp quảng cáo thực sự hiển thị (tránh khớp thẻ `.video-ads` rỗng và tránh xử lý lại trên mutation autohide/buffering), khôi phục đúng `savedPlaybackRate`, và thay kiểm tra `e.isTrusted` (vốn hay chặn nhầm lệnh `pause()` hợp lệ từ PiP/Notification) bằng kiểm tra thao tác chạm gần nhất + `allowPauseUntil` giới hạn trên thẻ `<video>` chính.

---

## 9. Quy Tắc `domain/path` Không Khớp Hoặc Chặn Nhầm `/videoplayback`

### Nguyên nhân & Cách khắc phục
`uri.host` không chứa phần đường dẫn `/path` (như `play.google.com/log` hay `youtube.com/api/stats/qoe`). `AdBlockEngine` tách riêng `blockedDomains` và `hostPathRules` trong `RuleSnapshot` bất biến, dùng `isBlocked(uri)` đối chiếu không cấp phát chuỗi kèm fast-path cho `/videoplayback` trên `*.googlevideo.com` không phải ad-host (vẫn chặn `video-ad-stats.googlevideo.com` và các rule tường minh).

---

## 10. Lỗi `ForegroundServiceStartNotAllowedException` Khi Tắt Màn Hình Trên Android 12–15

### Nguyên nhân & Cách khắc phục
Bắt đầu Foreground Service sau khi Activity đã hoàn toàn xuống nền có thể bị Android 12+ chặn. `MainActivity.onPause()` gọi `playbackCoordinator.onActivityPaused()` để pre-start `MediaService` ngay trong cửa sổ foreground khi video đang phát; đồng thời `MediaService` bọc `startForeground()` an toàn, xử lý `onTaskRemoved()` và `VideoDownloadService` cài đặt `onTimeout(startId: Int)` tránh bị hệ thống ném ngoại lệ hết hạn `dataSync` FGS.
