# Hướng Dẫn Phát Triển, Kiểm Thử & Đóng Gói (Development Guide)

Tài liệu này hướng dẫn thiết lập môi trường, chạy đầy đủ các bộ kiểm thử (JS/CSS & JVM Unit Tests), biên dịch/ký APK và gỡ lỗi trên thiết bị thật cho **LiteTube**.

---

## 1. Yêu Cầu Môi Trường (Prerequisites)

- **Hệ điều hành:** Windows 10/11, macOS hoặc Linux.
- **Node.js:** Khuyên dùng Node.js 20+ (dùng để chạy `node --check` và `scripts/test-scriptlets.mjs`).
- **Java Development Kit (JDK):** **JDK 17** (khuyên dùng Eclipse Temurin 17 LTS — lưu ý AGP 8.3.2 yêu cầu Java 11+, còn Gradle 8.4 không tương thích JDK 25).
- **Android SDK:** `Android SDK Platform 34` và `Android SDK Build-Tools 34.0.0` (`compileSdk = 34`, `minSdk = 26`).
- **IDE khuyên dùng:** Android Studio Hedgehog / Iguana / Jellyfish trở lên.

---

## 2. Chạy Bộ Kiểm Thử Tự Động (Test Suite)

### A. Kiểm Thử Scriptlets & CSS Trên Node.js (Không Cần Android SDK)
```powershell
# 1. Kiểm tra cú pháp toàn bộ 7 file JS scriptlets (Windows PowerShell):
Get-ChildItem app\src\main\assets\scriptlets\*.js | ForEach-Object { node --check $_.FullName }

# 2. Chạy 12 bài kiểm thử hành vi, Trusted Types CSP, CSS invariants & bundle syntax:
node scripts/test-scriptlets.mjs
```
Trên macOS/Linux:
```bash
for f in app/src/main/assets/scriptlets/*.js; do node --check "$f"; done
node scripts/test-scriptlets.mjs
```

### B. Kiểm Thử Đơn Vị Kotlin JVM (7 Bộ Unit Test)
Yêu cầu JDK 17 + Android SDK 34:
```powershell
# Windows:
.\gradlew.bat testDebugUnitTest

# macOS / Linux:
./gradlew testDebugUnitTest
```
Danh sách 7 file Unit Test trong `app/src/test/java/com/kaz/litetube/`:
1. `download/DownloadHelpersTest.kt` — làm sạch tên file UTF-8/emoji/DOS, codec ranking HW, FPS fallbacks, lọc audio.
2. `download/MuxTimestampNormalizerTest.kt` — bảo toàn PTS B-frame (2/3-B-frame pyramid), dịch âm chung edit-list, đơn điệu audio/WebM, progress không thụt lùi.
3. `download/DownloadRangeValidatorTest.kt` — phân tích `Content-Range`, kiểm tra lệch offset, phát hiện cắt cụt & biên chunk.
4. `network/AdBlockEngineTest.kt` — domain/subdomain/path, fast-path `/videoplayback`, `video-ad-stats.googlevideo.com`, override tường minh.
5. `network/UrlAndCacheValidationTest.kt` — chống giả mạo backslash/userinfo/control-char, chuẩn hóa URL, `WebBridge` `__ltNative` & legacy guard, `WebResourceCacheManager`.
6. `network/SponsorBlockClientTest.kt` — SHA-256 prefix K-Anonymity, lọc phân đoạn, `Retry-After` & `clearCache`.
7. `network/ReturnDislikeClientTest.kt` — phân tích JSON RYD, chặn `id` độc hại fallback về `fallbackVideoId`, `Retry-After` & `clearCache`.

---

## 3. Quy Trình Biên Dịch & Đóng Gói (Build & Signing)

### A. Bản Debug (`com.kaz.litetube.debug`)
```powershell
.\gradlew.bat assembleDebug
# Đầu ra: app/build/outputs/apk/debug/app-debug.apk
```

### B. Ký & Biên Dịch Bản Release (`com.kaz.litetube`)
Bản Release bật R8 tối ưu hóa mã và co gọn tài nguyên (`isMinifyEnabled = true`, `isShrinkResources = true`), lược bỏ `Log.v` / `Log.d` qua `proguard-rules.pro`, và dùng chữ ký **V2 + V3** (`enableV1Signing = false`, phù hợp `minSdk = 26`).

1. **Tạo Release Keystore (chỉ thực hiện 1 lần):**
   ```bash
   chmod +x scripts/generate-keystore.sh
   ./scripts/generate-keystore.sh
   ```
   Script sinh `litetube-release.jks`, `keystore.properties` và `litetube-release.jks.b64` (đều nằm trong `.gitignore`).
2. **Đóng gói Release APK:**
   ```powershell
   # Mặc định (tự fallback sang debug keystore nếu chưa cấu hình keystore):
   .\gradlew.bat assembleRelease

   # Chế độ nghiêm ngặt (ép fail ngay nếu thiếu Release Keystore thật):
   .\gradlew.bat assembleRelease -PstrictReleaseSigning=true
   ```
   Đầu ra nằm tại `app/build/outputs/apk/release/app-release.apk`.

### C. Đóng Gói Tự Động Bằng GitHub Actions
Pipeline `.github/workflows/build-apk.yml` chạy `node --check`, cài Java 17 Temurin, giải mã Release Keystore từ GitHub Secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) nếu có, sau đó chạy `./gradlew testDebugUnitTest assembleRelease --stacktrace` và tải APK lên Artifacts (`LiteTube-Release-APK`, lưu 30 ngày).

---

## 4. Gỡ Lỗi Qua `chrome://inspect` & Kiểm Tra Trên Thiết Bị Thật

### A. Remote Debugging WebView
1. Bật **USB debugging** trên điện thoại và cắm cáp USB vào máy tính.
2. Mở Chrome/Brave tại địa chỉ `chrome://inspect/#devices`, bật **Discover USB devices** và bấm **inspect** ở mục `LiteTube` (có thể kiểm tra riêng cả `browseWebView` lẫn `playerWebView`).

### B. Danh Mục Kiểm Tra Thực Tế Trên Thiết Bị Phổ Thông (Android 14/15)
1. **Khởi động & Chuyển video SPA:** Mở app $\rightarrow$ cuộn Trang chủ $\rightarrow$ mở liên tiếp 5 video khác nhau (xác minh không reload toàn trang, không kẹt `playerProgressBar`).
2. **Tải video dài & Kiểm tra FPS:** Tải video 1080p dài 30+ phút $\rightarrow$ kiểm tra phát mượt trong `Downloads/LiteTube`, chọn codec HW (không dùng SW AV1) và kiểm tra bằng `ffprobe` thấy hộp `ctts` / B-frame PTS không bị bẹp.
3. **Clear Cache giữa lúc tải:** Vào Cài đặt $\rightarrow$ Xóa bộ nhớ đệm khi đang tải dở video $\rightarrow$ tiến trình tải trong `noBackupFilesDir/dl_tmp` vẫn hoàn tất bình thường.
4. **PiP & Phát nền:** Kiểm tra đủ 3 nút `[Headphones | Play/Pause | Next]`, bấm `[✕]` trên PiP phải dừng phát, bấm Headphones tiếp tục nghe nền khi tắt màn hình.
5. **Đăng nhập Google OAuth & Shorts:** Đăng nhập tài khoản Google/reCAPTCHA thành công; xem Shorts ngay trong Browse WebView, kiểm tra SponsorBlock + Hoàn tác, RYD và nút Tải xuống.

---

## 5. Quy Tắc Bảo Vệ Bất Biến Khi Mở Rộng

1. **Giữ `KeepAliveWebView` & KHÔNG gọi `AudioManager.requestAudioFocus()` trong `MediaService`:** Tránh làm mất phát nền hoặc tranh chấp audio focus với Chromium.
2. **Luôn giữ `setLayerType(View.LAYER_TYPE_NONE, null)` trên cả 2 WebView:** Tránh màn hình đen khi thu nhỏ PiP.
3. **Giữ `RECEIVER_EXPORTED` + `EXTRA_PIP_TOKEN` + `try/catch` trong `PipController`:** Bảo đảm nút PiP hoạt động trên Android 13/14/15 mà vẫn an toàn trước `BadParcelableException`.
4. **Tuân thủ Trusted Types CSP & Không ẩn `.ad-showing`/`.ad-interrupting`:** Tuyệt đối không dùng `innerHTML`/`eval` trong scriptlets, không thêm `:has()` vào CSS và không che `#movie_player` khi có class quảng cáo SSAI.
5. **Thêm rule mạng/CSS:** Bổ sung domain/path vào `app/src/main/assets/filters/blocked_domains.txt` và luật giao diện vào `cosmetic_rules.css`, sau đó luôn chạy `node scripts/test-scriptlets.mjs` để kiểm chứng bất biến.
