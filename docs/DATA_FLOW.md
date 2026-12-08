# Luồng Dữ Liệu & Quy Trình Tương Tác (Data Flow)

Tài liệu này mô tả chi tiết các chuỗi sự kiện, luồng xử lý dữ liệu và giao thức IPC giữa người dùng, hệ điều hành Android, tầng Native Kotlin và Web Engine trong **LiteTube**.

---

## 1. Luồng 1: Bấm Xem Video, Lazy Player & Chuyển Video SPA

Quy trình khi người dùng chạm vào một video trên trang chủ (`browseWebView`) và mở hoặc chuyển video trên tầng phát (`playerWebView`) mà vẫn giữ nguyên feed trang chủ:

```mermaid
sequenceDiagram
    autonumber
    actor User as Nguoi Dung
    participant BrowseWeb as webView (Browse)
    participant Interceptor as browse_interceptor.js
    participant Bridge as WebBridge (__ltNative)
    participant Main as MainActivity
    participant Sheet as PlayerSheetController
    participant PlayerWeb as playerWebView (Lazy)

    User->>BrowseWeb: Cham vao video (/watch?v=...)
    BrowseWeb->>Interceptor: Bat click Capture Phase (bo qua kenh, nut 3 cham, Shorts)
    Interceptor->>BrowseWeb: e.preventDefault() & stopImmediatePropagation()
    Interceptor->>Bridge: __ltNative.postMessage({type:"openWatchLayer", url})
    Bridge->>Main: UrlUtils.normalizeWatchUrl(url) -> openVideoPlayer(url)
    Main->>Main: ensurePlayerWebView() (tao luoi tai playerPanel index 0)
    Main->>Sheet: openVideo(url)
    Sheet->>BrowseWeb: pauseRendering() (tiet kiem GPU khi EXPANDED)
    alt playerWebView dang o trang m.youtube.com
        Sheet->>PlayerWeb: __liteTube.navigateWatch(relPath) + watchdog 600ms
        Note over PlayerWeb: Chuyen SPA trong ytm-app khong reload tai lieu!
        PlayerWeb-->>Sheet: onPlayerUrlNavigated() huy watchdog
    else Lan dau mo / fallback het 600ms
        Sheet->>PlayerWeb: loadUrl(fullUrl)
    end
```

---

## 2. Luồng 2: Thu Nhỏ MiniPlayer, Đánh Thức Browse & Warm-Keep

```mermaid
sequenceDiagram
    autonumber
    actor User as Nguoi Dung
    participant Drag as DraggablePlayerLayout
    participant Sheet as PlayerSheetController
    participant PlayerWeb as playerWebView
    participant BrowseWeb as webView (Browse)
    participant Coord as PlaybackCoordinator

    rect rgb(30, 30, 45)
    note right of User: Giai doan 1: Vuot xuong / Thu nho (Collapse)
    User->>Drag: Cham ACTION_DOWN tren vung video
    Drag->>BrowseWeb: onVideoZoneTouchDown -> resumeRendering() tuc thi
    User->>Sheet: Hoan tat vuot xuong hoac bam nut thu nho
    Sheet->>PlayerWeb: __liteTube.setMiniMode(true) (an feed duoi player)
    Sheet->>Sheet: Animate playerPanel -> 64dp Gravity.BOTTOM (giai phong touch phia tren)
    end

    rect rgb(30, 45, 30)
    note right of User: Giai doan 2: Bung to lai (Expand)
    User->>Sheet: Cham thanh MiniPlayer hoac vuot len
    Sheet->>PlayerWeb: __liteTube.setMiniMode(false)
    Sheet->>Sheet: Animate playerPanel -> MATCH_PARENT
    Sheet->>BrowseWeb: pauseRendering()
    end

    rect rgb(45, 30, 30)
    note right of User: Giai doan 3: Dong han (Close + Warm-Keep)
    User->>Sheet: Bam nut [X]
    Sheet->>PlayerWeb: __liteTube.stopAndReleaseMedia() + pauseRendering()
    Sheet->>Coord: stopMediaService() (stopService)
    Note over Sheet: Giu am playerWebView 30s (low-mem) / 90s (thuong)<br>hoac xa ngay ve about:blank khi onTrimMemory
    end
```

---

## 3. Luồng 3: MediaSession, Background Audio & Android 12–15 FGS

```mermaid
sequenceDiagram
    autonumber
    actor User as Nguoi Dung
    participant SystemUI as Lockscreen / Notification / Bluetooth
    participant Main as MainActivity
    participant Coord as PlaybackCoordinator
    participant MediaSvc as MediaService (FGS mediaPlayback)
    participant PiPJs as yt_core_bridge + pip_controller

    Note over Main,MediaSvc: Khi roi ung dung (onPause) luc video dang phat:
    Main->>Coord: onActivityPaused()
    Coord->>MediaSvc: Pre-start Foreground Service trong cua so foreground (an toan Android 12-15)
    User->>SystemUI: Nhan Play / Pause / Next / Prev / Seek / Vuot tat thong bao
    SystemUI->>MediaSvc: MediaSessionCompat.Callback hoac PendingIntent.getService
    MediaSvc->>Coord: CommandListener (WeakReference trong cung tien trinh)
    Coord->>PiPJs: runPipCommand("play" / "pause" / "seekTo(clampedMs)" / ...)
    PiPJs-->>Coord: __ltNative onMediaState (chong bao 1Hz: drift 3.5s / heartbeat 15s)
    Coord->>MediaSvc: Cap nhat trang thai co dedupe + anh bia LruCache RGB_565
```

---

## 4. Luồng 4: Lọc Mạng, SponsorBlock, Return YouTube Dislike & Tải Video Native

```mermaid
sequenceDiagram
    autonumber
    actor User as Nguoi Dung
    participant Web as Scriptlets<br>(sponsorblock / return_dislike / download_button)
    participant Bridge as WebBridge (__ltNative)
    participant Main as MainActivity
    participant Clients as SponsorBlockClient / ReturnDislikeClient
    participant DL as DownloadBottomSheet + VideoStreamExtractor
    participant Svc as VideoDownloadService + MediaMuxerHelper
    participant Store as DownloadStorageHelper

    rect rgb(28, 38, 28)
    note right of Web: SponsorBlock & RYD (Native HTTP vuot CSP connect-src)
    Web->>Bridge: fetchSponsorSegments(videoId) / fetchDislikeCount(videoId)
    Bridge->>Main: Xac thuc isValidVideoId & origin YouTube
    Main->>Clients: Native HTTP (SHA-256 4-char prefix + JsonReader / 429 backoff + LRU)
    Clients-->>Main: JSON ket qua (hoac null khi loi de mo khoa retry)
    Main-->>Web: evaluateJavascript (JSON.parse(JSONObject.quote(...)) + WeakReference)
    end

    rect rgb(38, 28, 28)
    note right of User: Tai Video & Am Thanh (HW-Aware + B-frame PTS)
    User->>Web: Cham muc "Tai xuong" trong menu (...) hoac nut Shorts
    Web->>Bridge: requestDownload(videoId, title, channel)
    Bridge->>DL: Mo DownloadBottomSheet + extractAsync (Future co the huy)
    DL->>DL: NewPipeExtractor v0.27.1 + MediaCodecList HW rank (tranh SW AV1)
    User->>DL: Chon chat luong (MP4 / WebM / M4A)
    DL->>Svc: VideoDownloadService.enqueue(title, option)
    Svc->>Store: StatFs pre-flight check -> tai 8MB Keep-Alive vao noBackupFilesDir/dl_tmp
    Note over Svc: Kiem tra Content-Range + tu refresh URL 1 lan khi HTTP 403
    Svc->>Svc: MediaMuxerHelper + MuxTimestampNormalizer (bao toan B-frame PTS -> MP4 ctts)
    Svc->>Svc: Xoa ngay videoTemp & audioTemp sau mux (giam dinh dia 3x -> 2x)
    Svc->>Store: Copy 256KB + fsync vao Downloads/LiteTube (MediaStore / atomic rename)
    end
```
