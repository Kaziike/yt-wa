# Hướng Dẫn Scriptlets & Bộ Lọc Web (Scriptlets & Filters Guide)

Tài liệu này mô tả cơ chế hoạt động của 7 file JavaScript Scriptlets, 3 file CSS, danh sách `blocked_domains.txt` và cách đóng gói `DOCUMENT_START` trong **LiteTube**.

---

## 1. Cơ Chế Đóng Gói `DOCUMENT_START` & Quy Tắc Chung

Toàn bộ scriptlets và CSS không còn được đăng ký rời rạc qua 21 lần gọi `addDocumentStartJavaScript`. Thay vào đó, `WebAssetRepository.buildDocumentStartBundle(isBrowseMode, settingsJson)` kết hợp chúng thành **1 gói JavaScript duy nhất mỗi WebView**:
1. **Subframe Guard toàn cục:** Toàn bộ gói (và từng scriptlet khi chạy độc lập) kiểm tra `if (window !== window.top) return;` để không bao giờ can thiệp vào iframe OAuth, reCAPTCHA hoặc nhúng ngoài.
2. **Tiêm CSS không dùng Base64, tuân thủ Trusted Types CSP:** `WebAssetRepository.quoteJsString()` thoát chuỗi CSS bằng `JSONObject.quote()` + escape `U+2028`/`U+2029` rồi gắn vào một phần tử `<style>` chung qua `style.textContent` (tuyệt đối không dùng `innerHTML`, `eval`, `atob` hay `TextDecoder`).
3. **Đường dự phòng WebView `< 89`:** Được bọc bởi điều kiện `if(!window.__liteTube){...}` tránh tiêm lặp hai lần.
4. **Kiểm thử tự động trên Node.js:** Toàn bộ 7 scriptlets và 3 CSS được xác minh bởi `node --check` và 12 bài kiểm thử hành vi trong `scripts/test-scriptlets.mjs`.

---

## 2. 7 Scriptlets Trong `app/src/main/assets/scriptlets/`

### A. `yt_core_bridge.js` (Lõi State Machine, Cầu Nối IPC & Điều Khiển SPA)
- **`core.bridge`:** Định tuyến thống nhất mọi lời gọi web $\rightarrow$ native sang `window.__ltNative.postMessage(JSON.stringify(...))` (theo đúng 7 lược đồ JSON của `WebBridge`) và tự động fallback sang `window.AndroidBridge` nếu WebView không có `WebMessageListener`.
- **Chuyển video & Quản lý tài nguyên Player:**
  - `core.navigateWatch(relPath)`: kích hoạt chuyển video SPA bên trong `ytm-app` (`'spa:ok' | 'spa:fallback'`).
  - `core.stopAndReleaseMedia()`: tạm dừng và xả bộ đệm `<video>` sạch sẽ khi đóng MiniPlayer (phục vụ chế độ warm-keep).
  - `core.setMiniMode(isMini)`: bật/tắt thuộc tính `html[data-litetube-mini="1"]` giúp `player_ui.css` ẩn danh sách đề xuất bên dưới trình phát khi đang thu nhỏ.
  - Quản lý Ambient Blur: khi `ambientBlur <= 0`, gắn `html[data-litetube-ambient="off"]` để tắt hoàn toàn lớp blur/canvas.
- **Tối ưu hiệu năng & chống bão IPC:** Cache `getMainVideo()` bằng `getElementsByTagName`, trích xuất `videoId` bằng regex (không cấp phát `new URL()`), triệt tiêu bão đồng bộ 1Hz từ `syncMediaState` (chỉ gửi khi đổi trạng thái, lệch vị trí `>= 3.5s` hoặc heartbeat `15s`), tiết lưu sự kiện `resize` trong `wakePlayerControls()`, và bảo toàn `allowPauseUntil` khi chuyển `setMode('FOREGROUND')` lúc người dùng đang chủ động tạm dừng.

### B. `youtube_defuser.js` (Gọt InnerTube API, Vượt SSAI & Bảo Vệ Phát)
- **Tẩy sạch JSON InnerTube:** Làm sạch các trường `adPlacements`, `adSlots`, `playerAds`, `adBreakHeartbeatParams` trên `JSON.parse`, `window.ytInitialPlayerResponse` và `window.fetch` (`/youtubei/v1/player`).
- **Khắc chế SSAI theo hướng sự kiện (Fast-path):** Ngắt `playerClassObserver` cũ trước khi gắn lại để chống rò rỉ; chỉ kích hoạt tua nhanh 16x + Mute + click skip (tìm cục bộ trong `#movie_player`) khi phát hiện lớp quảng cáo thực sự (`.ad-showing` / `.ad-interrupting`), bỏ qua hoàn toàn các thay đổi class autohide/buffering thông thường; tự đặt lại trạng thái khi `yt-navigate-start`.
- **Sửa lỗi chặn nút Pause thật:** Không còn dùng `e.isTrusted` dễ nhầm lẫn với lệnh tạm dừng theo chương trình (từ PiP/Notification/nút web); sử dụng cửa sổ chạm gần nhất (`passive pointerdown`) kết hợp `allowPauseUntil` và giới hạn ghi đè `HTMLMediaElement.prototype.pause` duy nhất trên thẻ `<video>` chính.

### C. `pip_controller.js` (Cô Lập DOM PiP & Đồng Bộ Trạng Thái)
- Cô lập tuyệt đối thẻ `<video>` bằng `html[data-brave-pip-mode="on"]` và chuỗi `[data-brave-pip-role="ancestor" | "video"]`.
- Xử lý sự kiện `resize` bằng listener `passive` tiết lưu theo `requestAnimationFrame`.
- Bổ sung `dismissAndStop()` (gọi khi người dùng bấm `[✕]` trên cửa sổ PiP để dừng hẳn thay vì chuyển sang nghe nền), dọn sạch hẹn giờ cũ trong `previous()`, cắt gọn danh sách timer đã chạy và giảm các lệnh `wakePlayerControls()` dư thừa lúc thoát PiP.

### D. `browse_interceptor.js` (Chặn SPA `/watch`, Preconnect & Mục `select_site`)
- Chỉ chạy trên tầng Browse (`isBrowseMode = true`).
- **Chặn `/watch` không cướp click nhầm:** Bắt click Capture Phase và hook `history.pushState`/`replaceState`; loại bỏ hoàn toàn bộ chọn rộng `ytm-item-section-renderer`, **không bao giờ** chặn liên kết không phải `/watch`, `<button>`, nút menu 3 chấm (`...`) hay thẻ Shorts.
- Chỉ chèn 3 thẻ preconnect CDN khi cờ `__liteTubeIsBrowse` bật.
- Khi ở trang `m.youtube.com/select_site`, chèn mục *"Cài đặt LiteTube"* gọi `core.bridge.openSettings()` và loại bỏ phép đọc `offsetHeight` gây forced synchronous layout trong `selectSiteObserver`, kèm debounce hẹn giờ điều hướng.

### E. `sponsorblock.js` (Tự Động Tua Phân Đoạn Tài Trợ)
- Dùng bản đồ không prototype `Object.create(null)` cho `skippedAt` và `undoneUuids` (chống prototype pollution).
- Gọi `core.bridge.fetchSponsorSegments(videoId)`; đặt đường thoát nhanh (`fast-path`) cho `timeupdate` và các trang không có media trên tầng Browse; đặt lại sạch trên `yt-navigate-start`.
- So sánh khóa thay đổi (`lastMarkersKey`) trước khi vẽ lại vạch màu tiến trình (`renderMarkers()`); gắn thông báo nổi kèm nút **Hoàn tác** vào đúng `document.fullscreenElement` khi đang xem toàn màn hình.

### F. `return_dislike.js` (Hiện Lại Số Dislike & Thanh Tỷ Lệ)
- Gọi `core.bridge.fetchDislikeCount(videoId)` và nhận kết quả qua `window.__liteTubeRyd.onVotes(videoId, stats)`.
- **Mở khóa khi lỗi mạng:** Khi native trả `null`, mở khóa ngay `requestedVideoId` để lần kiểm tra sau có thể thử lại thay vì kẹt vĩnh viễn.
- Tiết lưu `MutationObserver` ở mức 150ms, giới hạn phạm vi trong gốc watch/app với trần 8 giây, bổ sung kiểm tra hydration 400ms/1200ms, reset trên `yt-navigate-start` và cache kết quả nhận diện ngôn ngữ (Việt/Anh).

### G. `download_button.js` (Tích Hợp Nút Tải Video Xuống)
- Loại bỏ hoàn toàn listener `touchstart` không `passive` (tránh làm khựng cuộn trang); dùng `pointerdown` với `{ passive: true }` có khử trùng lặp.
- Chặn click vào nút Download mặc định của YouTube (Premium prompt) và chuyển sang `core.bridge.requestDownload(videoId, title, channel)`.
- Chỉ kích hoạt theo dõi mở menu overflow đối với nút trên thanh thao tác video (không bao giờ theo dõi nút Đăng ký, Bình luận hay Chip lọc); loại bỏ `class`/`style` khỏi `attributeFilter` của `menuObserver` (tự dừng sau 2 giây và dọn dẹp khi chuyển trang) và không dùng `innerHTML`.

---

## 3. Bộ Lọc CSS & Danh Sách Đen (`app/src/main/assets/filters/`)

- **`player_ui.css`:** Loại bỏ hoàn toàn bộ chọn `:has()` và wildcard `[class*="..."]` (tương thích WebView `< 105`); hạ giá trị blur dự phòng xuống `25px`; bổ sung quy tắc `html[data-litetube-ambient="off"]` (tắt canvas/blur) và `html[data-litetube-mini="1"]` (ẩn danh sách phía dưới trình phát bằng `content-visibility: hidden` & `visibility: hidden` để giảm tải GPU khi đang ở MiniPlayer).
- **`cosmetic_rules.css`:** Loại bỏ các bộ chọn rộng tốn kém như `[class*="open-app-button" i]` và `div[class*="ad-display"]`; giới hạn quy tắc `aria-label` promo trong header/topbar/pivot; tắt `backdrop-filter` trên các lớp bottom sheet nặng (`.ytSpecBottomSheetLayoutContentWrapper`, `bottom-sheet-container`, `yt-sheet-view-model`, `.ytSpecBottomSheetLayoutScrim`). **Bất biến quan trọng:** Tuyệt đối không ẩn `.ad-showing` hay `.ad-interrupting`.
- **`base_ux.css`:** Thay thế bộ chọn 9 thẻ cho `-webkit-tap-highlight-color` bằng quy tắc kế thừa trên `html`; thu hẹp quy tắc lớp phủ unmute vào đúng `#movie_player` và `#player-container-id`.
- **`blocked_domains.txt`:** Chứa danh sách domain và quy tắc `domain/path` quảng cáo/telemetry được `AdBlockEngine` nạp 1 lần vào `RuleSnapshot` bất biến.
