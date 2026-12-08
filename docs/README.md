# Tài Liệu Kỹ Thuật LiteTube (Brave Shields Architecture)

Chào mừng bạn đến với hệ thống tài liệu kỹ thuật toàn diện của dự án **LiteTube**. Tài liệu này được biên soạn cho các kỹ sư phần mềm, kiến trúc sư Android và AI Agent nhằm hiểu rõ toàn bộ kiến trúc, luồng hoạt động, logic mã nguồn và quy trình bảo trì ứng dụng mà không cần phải phân tích lại từ đầu.

---

## 📌 Bản Đồ Tài Liệu (Document Map)

| Tài liệu | Mô tả nội dung chính |
| :--- | :--- |
| **[PROJECT_OVERVIEW.md](./PROJECT_OVERVIEW.md)** | Giới thiệu dự án, mục tiêu kiến trúc Brave Shields 3 tầng, In-App MiniPlayer 2 tầng, công nghệ sử dụng, cấu hình build/ký APK và trạng thái phát triển. |
| **[ARCHITECTURE.md](./ARCHITECTURE.md)** | Kiến trúc tổng thể, khởi động nền `LiteTubeApp`, mô hình 2 tầng View (Browse + lazy Player Layer), phòng thủ 3 lớp, bảo mật/ổn định và sơ đồ Mermaid. |
| **[FILE_STRUCTURE.md](./FILE_STRUCTURE.md)** | Bản đồ cây thư mục chi tiết, giải thích vai trò từng file Kotlin, scriptlets, filters, XML backup/layout, kịch bản kiểm thử JS và 7 bộ Unit Test JVM. |
| **[FEATURES.md](./FEATURES.md)** | Bảng tổng hợp tính năng chi tiết: MiniPlayer 2 tầng + SPA watch reuse, MediaSession, PiP 3 nút, SponsorBlock, RYD, tải video HW-aware + B-frame PTS, Ambient Blur thích ứng và lưu ý kỹ thuật. |
| **[DATA_FLOW.md](./DATA_FLOW.md)** | Các luồng dữ liệu quan trọng: Mở video & chuyển SPA, thu nhỏ/warm-keep MiniPlayer, MediaSession & Android 12–15 FGS, cầu nối `__ltNative` / fallback, SponsorBlock/RYD và luồng tải video Range + `MuxTimestampNormalizer`. |
| **[KOTLIN_ANDROID_GUIDE.md](./KOTLIN_ANDROID_GUIDE.md)** | Phân tích chi tiết tầng Kotlin Native: `LiteTubeApp`, `MainActivity`, `PlayerSheetController`, `PipController`, `FullscreenController`, `AppWebViewClient`, `WebAssetRepository`, `AdBlockEngine`, `UrlUtils`, `WebBridge`, `PlaybackCoordinator`, `MediaService`, `AppSettings`, `SponsorBlockClient`, `ReturnDislikeClient` và gói `download/`. |
| **[SCRIPTLETS_AND_FILTERS_GUIDE.md](./SCRIPTLETS_AND_FILTERS_GUIDE.md)** | Phân tích chi tiết 7 Scriptlet (`yt_core_bridge.js`, `youtube_defuser.js`, `pip_controller.js`, `browse_interceptor.js`, `sponsorblock.js`, `return_dislike.js`, `download_button.js`), bộ lọc CSS (`base_ux.css`, `cosmetic_rules.css`, `player_ui.css`), `blocked_domains.txt` và bundle `DOCUMENT_START`. |
| **[API_AND_STORAGE.md](./API_AND_STORAGE.md)** | Giao thức IPC origin-scoped `WebMessageListener` (`__ltNative`) & fallback `AndroidBridge`, kiểm soát `MediaService`, khóa `EXTRA_PIP_TOKEN`, selective backup XML và lưu trữ `Downloads/LiteTube` / `noBackupFilesDir/dl_tmp`. |
| **[DEVELOPMENT_GUIDE.md](./DEVELOPMENT_GUIDE.md)** | Hướng dẫn môi trường, quy trình chạy kiểm thử (`node --check`, `scripts/test-scriptlets.mjs`, `./gradlew testDebugUnitTest`), build & ký Release APK (`-PstrictReleaseSigning=true`), CI/CD và debug `chrome://inspect`. |
| **[TROUBLESHOOTING.md](./TROUBLESHOOTING.md)** | Tổng hợp các lỗi thực tế đã gặp và khắc phục (video tải xuống giật/rớt FPS do B-frame PTS & SW AV1, AAPT, PiP màn hình đen/`BadParcelableException`, Android 14 `RECEIVER_EXPORTED`, `onRenderProcessGone`, Trusted Types CSP, lỗi xóa nhầm WebView/dl_tmp). |
| **[TECH_DEBT.md](./TECH_DEBT.md)** | Báo cáo nợ kỹ thuật đã giải quyết qua các đợt kiểm toán & nâng cấp hiệu năng/tải video/bảo mật, cùng các đề xuất mở rộng dài hạn. |
| **[DOCUMENTATION_RULES.md](./DOCUMENTATION_RULES.md)** | Quy tắc cập nhật tài liệu khi có thay đổi mã nguồn trong tương lai để tránh tài liệu bị lỗi thời. |

---

## ⚡ Hướng Dẫn Nhanh Cho Lập Trình Viên Mới

1. **Hiểu Kiến Trúc Nhanh**: Đọc [PROJECT_OVERVIEW.md](./PROJECT_OVERVIEW.md) $\rightarrow$ [ARCHITECTURE.md](./ARCHITECTURE.md).
2. **Khám Phá Mã Nguồn**:
   - Tầng Native Android: Xem [KOTLIN_ANDROID_GUIDE.md](./KOTLIN_ANDROID_GUIDE.md).
   - Tầng Web Shields, Scriptlets & PiP: Xem [SCRIPTLETS_AND_FILTERS_GUIDE.md](./SCRIPTLETS_AND_FILTERS_GUIDE.md).
3. **Kiểm Thử, Debug & Đóng Gói**: Xem [DEVELOPMENT_GUIDE.md](./DEVELOPMENT_GUIDE.md).

---

## 🔒 Quy Định Bảo Vệ Toàn Vẹn Mã Nguồn
- Tài liệu này luôn được đồng bộ trực tiếp với mã nguồn thực tế.
- Không tự ý chỉnh sửa mã nguồn ứng dụng khi chỉ thực hiện tác vụ tài liệu hóa.
- Mọi đóng góp và cập nhật tuân theo [DOCUMENTATION_RULES.md](./DOCUMENTATION_RULES.md).
