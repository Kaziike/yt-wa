# Tổng Quan Dự Án (Project Overview)

## 1. Giới Thiệu Dự Án

**LiteTube** là ứng dụng Android chuyên dụng mang lại trải nghiệm xem YouTube siêu nhẹ, mượt mà, tối ưu riêng cho thiết bị phổ thông/RAM thấp (Android 8–15) và không bị làm phiền bởi quảng cáo. Thay vì dựa vào ứng dụng chính thức cồng kềnh hoặc bản mod phức tạp, LiteTube sử dụng Android WebView phần cứng kết hợp **Kiến trúc Brave Shields 3 tầng**, mô hình **Native In-App MiniPlayer 2 tầng (Lazy Player + SPA Reuse)** và **Trình tải video/âm thanh Native chuẩn hóa B-frame PTS**.

### Mục Tiêu Cốt Lõi
1. **Siêu nhẹ & Khởi động tức thì (Ultra Lightweight & Fast Startup):**
   - `LiteTubeApp` khởi động làm ấm `AppSettings`, `AdBlockEngine` và `WebAssetRepository` trên luồng nền daemon ngay khi tiến trình mở.
   - `playerWebView` được khởi tạo lười (lazy-created tại chỉ số `0` của `playerPanel`) chỉ khi người dùng mở video đầu tiên, kết hợp giữ ấm (`warm-keep` 30s trên máy RAM thấp / 90s máy thường) và chuyển video SPA nội bộ không cần tải lại toàn trang.
   - Hợp nhất toàn bộ scriptlets + CSS thành **1 gói `DOCUMENT_START` duy nhất** mỗi WebView (`JSONObject.quote` cho CSS, không dùng Base64/atob/TextDecoder) và dùng trực tiếp Chromium HTTP Disk Cache (ngưng `WebResourceCacheManager` trên luồng intercept).
2. **Triệt tiêu quảng cáo toàn diện (Brave Shields Architecture):**
   - Chặn domain/endpoint quảng cáo và telemetry từ tầng mạng native bằng `AdBlockEngine.isBlocked(uri)` không cấp phát chuỗi thừa (fast-path cho `/videoplayback` và CDN tĩnh).
   - Vô hiệu hóa quảng cáo InnerTube API và quảng cáo ghép luồng SSAI (tua tốc độ 16x + Mute + Auto-skip) không gây ảnh hưởng nút Play/Pause thật.
   - Làm sạch giao diện (`cosmetic_rules.css`, `player_ui.css`, `base_ux.css`) an toàn WebView cũ (không `:has()`, không wildcard selector tốn hiệu năng, hỗ trợ tắt Ambient blur và ẩn feed dưới trình phát ở chế độ MiniPlayer).
3. **Trải nghiệm Native & Tải Video Mượt Chuẩn:**
   - **In-App MiniPlayer 2 Tầng (Sliding Sheet):** Xem video thu nhỏ ở đáy màn hình trong khi duyệt trang chủ, tìm kiếm, Shorts mà không mất vị trí cuộn; tự tạm dừng `browseWebView` khi player đang `EXPANDED` và đánh thức tức thì ngay tại `ACTION_DOWN`.
   - **MediaSession & Background Audio ổn định Android 8–15:** Điều khiển từ Màn hình khóa, Notification, tai nghe Bluetooth, tự xử lý `onActivityPaused()` pre-start FGS, `onTaskRemoved()`, `LruCache` ảnh thu nhỏ `RGB_565` (`mqdefault`/`hqdefault`), giữ WakeLock tối đa 3 giờ và tuyệt đối không gọi `AudioManager.requestAudioFocus()`.
   - **Picture-in-Picture (PiP) phần cứng an toàn:** Tự thích ứng tỷ lệ khung hình có kẹp biên `[1/2.39, 2.39]`, 3 nút `[Headphones | Play/Pause | Next]`, tách biệt đóng `[X]` vs chỉ nghe nền, bảo vệ chống `BadParcelableException` và cache `RemoteAction` chống spam IPC.
   - **Tải Video & Âm Thanh Native không giật FPS:** Sử dụng `NewPipeExtractor v0.27.1` kết hợp chấm điểm phần cứng `MediaCodecList` (tránh giải mã phần mềm AV1 trên máy phổ thông), tải 8 MB Keep-Alive có kiểm tra `Content-Range` + tự làm mới URL khi gặp HTTP 403, ghép luồng qua `MediaMuxerHelper` + `MuxTimestampNormalizer` bảo toàn nguyên vẹn PTS B-frame (tạo hộp MP4 `ctts`), lưu tạm trong `noBackupFilesDir/dl_tmp` (giảm đỉnh đĩa từ 3x xuống 2x) và xuất ra `Downloads/LiteTube`.
   - **Tiện ích cộng đồng & Bảo mật chặt chẽ:** SponsorBlock (K-Anonymity SHA-256), Return YouTube Dislike, cầu nối IPC giới hạn origin `WebViewCompat.addWebMessageListener` (`__ltNative`), tự phục hồi khi WebView renderer crash (`onRenderProcessGone`), selective backup rules và cấu hình `uiMode|density`.

---

## 2. Công Nghệ & Thư Viện Sử Dụng

### A. Môi Trường Phát Triển & Công Cụ Build
- **Hệ điều hành hỗ trợ:** Android 8.0 (API Level 26) đến Android 14/15 (`compileSdk = 34`, `targetSdk = 34`).
- **Ngôn ngữ lập trình chính:** Kotlin `1.9.23`, Java `17`.
- **Android Gradle Plugin (AGP):** `8.3.2`.
- **Gradle Version:** `8.4` (phân phối qua Gradle Wrapper).
- **Cấu hình Module (`app/build.gradle.kts`):**
  - `applicationId`: `"com.kaz.litetube"` (bản debug dùng hậu tố `.debug`)
  - `compileSdk`: `34`, `targetSdk`: `34`, `minSdk`: `26`
  - `versionCode`: `2`, `versionName`: `"1.1.0"`
  - Ký số Release: `enableV1Signing = false`, `enableV2Signing = true`, `enableV3Signing = true`; mặc định fallback debug keystore khi chưa có keystore cấu hình, ép fail nghiêm ngặt khi truyền `-PstrictReleaseSigning=true`.
  - Kho lưu trữ (`settings.gradle.kts`): `jitpack.io` được giới hạn chặt trong nhóm `com.github.TeamNewPipe`.

### B. Danh Sách Thư Viện (Dependencies)
Dự án giữ tối giản, chỉ phụ thuộc các thư viện AndroidX chuẩn và `NewPipeExtractor`:

| Tên thư viện | Phiên bản | Vai trò & Mục đích sử dụng |
| :--- | :--- | :--- |
| `androidx.core:core-ktx` | `1.12.0` | Extension Kotlin cho Android Core APIs và `WindowInsetsControllerCompat`. |
| `androidx.appcompat:appcompat` | `1.6.1` | Hỗ trợ `AppCompatActivity` và theme tương thích từ API 26. |
| `com.google.android.material:material` | `1.11.0` | `BottomSheetDialog`, `MaterialButton`, `SwitchMaterial` cho Cài đặt & Tải xuống. |
| `androidx.swiperefreshlayout:swiperefreshlayout` | `1.1.0` | Cử chỉ kéo từ trên xuống để làm mới bảng tin trang chủ. |
| `androidx.media:media` | `1.7.0` | Quản lý `MediaSessionCompat` và `NotificationCompat.MediaStyle`. |
| `androidx.webkit:webkit` | `1.10.0` | **Thành phần cốt lõi:** `WebViewCompat.addDocumentStartJavaScript` (1 gói/WebView), `WebViewCompat.addWebMessageListener` (`__ltNative`) giới hạn origin YouTube. |
| `com.github.TeamNewPipe:NewPipeExtractor` | `v0.27.1` | Trích xuất luồng video/âm thanh YouTube trực tiếp (từ JitPack, giới hạn group `com.github.TeamNewPipe`). |
| `com.android.tools:desugar_jdk_libs_nio` *(desugaring)* | `2.1.5` | Core library desugaring hỗ trợ API Java 17/NIO trên `minSdk 26`. |
| `junit:junit` *(test)* | `4.13.2` | Kiểm thử đơn vị JVM cho 7 bộ test (AdBlock, UrlUtils/WebBridge/Cache, SponsorBlock, RYD, DownloadHelpers, MuxTimestampNormalizer, DownloadRangeValidator). |
| `org.json:json` *(test)* | `20240303` | Hiện thực `org.json` chuẩn khi chạy Unit Test JVM cục bộ. |

---

## 3. Cách Khởi Chạy & Đóng Gói Ứng Dụng

### Cách 1: Đóng gói tự động qua CI/CD GitHub Actions
Pipeline `.github/workflows/build-apk.yml` chạy trên Ubuntu runner khi `push` lên `main` / `master` / `test`, mở PR lên `main` / `master` hoặc chạy tay (`workflow_dispatch`):
1. Kiểm tra cú pháp toàn bộ JavaScript Scriptlets bằng `node --check` và thiết lập Java 17 Temurin.
2. Khôi phục Release Keystore từ GitHub Secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) nếu có, hoặc fallback debug keystore.
3. Chạy `./gradlew testDebugUnitTest assembleRelease --stacktrace`.
4. Xuất file APK vào **Artifacts** (`LiteTube-Release-APK`, lưu 30 ngày).

### Cách 2: Kiểm thử & Biên dịch qua dòng lệnh (Local CLI)
Yêu cầu Node.js (cho kiểm thử scriptlet) và JDK 17 + `ANDROID_HOME` (SDK 34) cho Gradle:
```powershell
# Kiểm tra cú pháp và bộ test hành vi JS/CSS (12 test cases):
Get-ChildItem app\src\main\assets\scriptlets\*.js | ForEach-Object { node --check $_.FullName }
node scripts/test-scriptlets.mjs

# Chạy Unit Test JVM & đóng gói APK (Windows):
.\gradlew.bat testDebugUnitTest assembleRelease

# Đóng gói bản phát hành yêu cầu bắt buộc Release Keystore thật:
.\gradlew.bat assembleRelease -PstrictReleaseSigning=true
```
File APK đầu ra nằm tại `app/build/outputs/apk/release/app-release.apk` (hoặc `app/build/outputs/apk/debug/app-debug.apk`).

### Cách 3: Mở bằng Android Studio
Mở thư mục gốc dự án bằng Android Studio, đồng bộ Gradle (Sync Project with Gradle Files) và bấm **Run** (`Shift + F10`).

---

## 4. Trạng Thái Hiện Tại Của Dự Án

- **Nhánh hoạt động chính:** `main`.
- **Trạng thái mã nguồn:** Đã hoàn tất nâng cấp toàn diện 4 mảng: (A) Pipeline tải video & chuẩn hóa B-frame PTS, (B) Scriptlets/CSS/Playback/MediaService/Community clients, (C) Khởi động nhanh & hiệu năng 2-layer WebView, (D) Bảo mật origin/URL/IPC/backup & ổn định thiết bị Android 8–15.
- **Trạng thái kiểm thử tự động:**
  - `node --check` toàn bộ 7 file scriptlets: **PASS 7/7**.
  - `node scripts/test-scriptlets.mjs`: **PASS 12/12** (kiểm tra cú pháp gói gộp, Trusted Types CSP, CSS invariants, subframe guard, `__ltNative` + `AndroidBridge` fallback, SPA `navigateWatch`, chống bão IPC 1Hz, không cướp click trên Browse, defuser SSAI & pause guard, SponsorBlock, RYD, Download button).
  - 7 bộ JVM Unit Test trong `app/src/test/` sẵn sàng chạy trên CI (`./gradlew testDebugUnitTest`).
