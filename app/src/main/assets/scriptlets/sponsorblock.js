(function() {
    'use strict';

    if (window !== window.top) return;
    if (window.__liteTubeSponsor) return;

    var core = window.__liteTube;
    if (!core) return;

    var CATEGORY_LABELS = {
        sponsor: 'Tài trợ',
        selfpromo: 'Tự quảng bá',
        interaction: 'Nhắc đăng ký / tương tác',
        intro: 'Intro',
        outro: 'Outro',
        preview: 'Tóm tắt / Xem trước',
        music_offtopic: 'Ngoài phần nhạc',
        filler: 'Nội dung phụ'
    };

    var CATEGORY_COLORS = {
        sponsor: '#00d400',
        selfpromo: '#ffff00',
        interaction: '#cc00ff',
        intro: '#00ffff',
        outro: '#0202ed',
        preview: '#008fd6',
        music_offtopic: '#ff9900',
        filler: '#7300ff'
    };

    var currentVideoId = '';
    var requestedVideoId = '';
    var segments = [];
    var skippedAt = Object.create(null);
    var undoneUuids = Object.create(null);
    var lastMarkersKey = '';
    var toastTimer = null;

    function isEnabled() {
        return core.state.settings.sponsorBlock !== false;
    }

    function isBrowseNonMediaRoute() {
        if (!window.__liteTubeIsBrowse) return false;
        var path = window.location.pathname || '';
        return path.indexOf('/shorts/') === -1 && path.indexOf('/watch') !== 0;
    }

    function isInPipMode() {
        return document.documentElement.hasAttribute('data-brave-pip-mode') ||
            core.state.mode === 'PIP';
    }

    function isAdPlaying() {
        var player = core.getPlayer();
        if (!player) return false;
        return player.classList.contains('ad-showing') ||
            player.classList.contains('ad-interrupting');
    }

    function removeElementById(id) {
        try {
            var el = document.getElementById(id);
            if (el && el.parentNode) el.parentNode.removeChild(el);
        } catch (e) {}
    }

    function clearMarkers() {
        lastMarkersKey = '';
        removeElementById('__lt_sb_markers');
    }

    function hideToast() {
        if (toastTimer !== null) {
            clearTimeout(toastTimer);
            toastTimer = null;
        }
        removeElementById('__lt_sb_toast');
    }

    function resetForVideoChange(newVid) {
        currentVideoId = newVid || '';
        requestedVideoId = '';
        segments = [];
        skippedAt = Object.create(null);
        undoneUuids = Object.create(null);
        clearMarkers();
        hideToast();
    }

    function showSkipToast(seg) {
        if (isInPipMode()) return;
        hideToast();

        try {
            var fsEl = document.fullscreenElement || document.webkitFullscreenElement || null;
            var host = fsEl || document.body || document.getElementById('player-container-id') || core.getPlayer();
            if (!host) return;

            var toast = document.createElement('div');
            toast.id = '__lt_sb_toast';
            toast.style.cssText =
                'position:fixed;left:12px;bottom:76px;z-index:2147483640;' +
                'display:inline-flex;align-items:center;gap:8px;' +
                'padding:8px 12px;border-radius:20px;' +
                'background:rgba(18,18,18,0.92);color:#fff;' +
                'border:1px solid rgba(255,255,255,0.16);' +
                'font-family:Roboto,Arial,sans-serif;font-size:12px;line-height:16px;' +
                'box-shadow:0 4px 12px rgba(0,0,0,0.45);pointer-events:auto;' +
                'max-width:calc(100vw - 24px);box-sizing:border-box;';

            var dot = document.createElement('span');
            dot.style.cssText =
                'width:8px;height:8px;border-radius:50%;flex-shrink:0;' +
                'background:' + (CATEGORY_COLORS[seg.category] || '#00d400') + ';';

            var label = document.createElement('span');
            label.style.cssText = 'white-space:nowrap;overflow:hidden;text-overflow:ellipsis;';
            label.textContent = 'Đã bỏ qua: ' + (CATEGORY_LABELS[seg.category] || seg.category);

            var divider = document.createElement('span');
            divider.style.cssText = 'width:1px;height:14px;background:rgba(255,255,255,0.22);flex-shrink:0;';

            var undoBtn = document.createElement('button');
            undoBtn.type = 'button';
            undoBtn.style.cssText =
                'background:transparent;border:none;padding:2px 4px;margin:0;' +
                'color:#3ea6ff;font-size:12px;font-weight:600;cursor:pointer;' +
                'white-space:nowrap;flex-shrink:0;';
            undoBtn.textContent = 'Hoàn tác';
            undoBtn.addEventListener('click', function(ev) {
                ev.preventDefault();
                ev.stopPropagation();
                undoneUuids[seg.uuid] = true;
                var video = core.getMainVideo();
                if (video) {
                    try {
                        video.currentTime = Math.max(0, seg.start);
                        if (video.paused) core.nativePlay(video);
                    } catch (err) {}
                }
                hideToast();
            }, false);

            toast.appendChild(dot);
            toast.appendChild(label);
            toast.appendChild(divider);
            toast.appendChild(undoBtn);

            host.appendChild(toast);
            toastTimer = setTimeout(hideToast, 4500);
        } catch (e) {}
    }

    function renderMarkers() {
        if (!isEnabled() || segments.length === 0 || isInPipMode()) {
            clearMarkers();
            return;
        }
        var video = core.getMainVideo();
        if (!video || !isFinite(video.duration) || video.duration <= 0) return;

        var bar = document.querySelector(
            '.ytProgressBarLineProgressBarLine, .progress-bar-line, .ytp-progress-list, ytm-progress-bar .progress-bar-background'
        );
        if (!bar) return;

        var dur = video.duration;
        var key = currentVideoId + '|' + Math.round(dur) + '|' + segments.length;
        var existingWrap = document.getElementById('__lt_sb_markers');
        if (existingWrap && existingWrap.parentNode === bar && key === lastMarkersKey) {
            return;
        }

        try {
            if (!bar.style.position) {
                var computed = window.getComputedStyle(bar);
                if (computed && computed.position === 'static') {
                    bar.style.position = 'relative';
                }
            }

            var wrap = existingWrap;
            if (!wrap) {
                wrap = document.createElement('div');
                wrap.id = '__lt_sb_markers';
                wrap.style.cssText =
                    'position:absolute;top:0;left:0;right:0;bottom:0;' +
                    'pointer-events:none;z-index:25;overflow:hidden;border-radius:inherit;';
            }
            if (wrap.parentNode !== bar) {
                bar.appendChild(wrap);
            }

            while (wrap.firstChild) {
                wrap.removeChild(wrap.firstChild);
            }

            for (var i = 0; i < segments.length; i++) {
                var seg = segments[i];
                var leftPct = Math.max(0, Math.min(100, (seg.start / dur) * 100));
                var rightPct = Math.max(leftPct, Math.min(100, (seg.end / dur) * 100));
                var widthPct = Math.max(0.6, rightPct - leftPct);

                var marker = document.createElement('div');
                marker.style.cssText =
                    'position:absolute;top:0;bottom:0;opacity:0.88;' +
                    'left:' + leftPct.toFixed(3) + '%;' +
                    'width:' + widthPct.toFixed(3) + '%;' +
                    'background:' + (CATEGORY_COLORS[seg.category] || '#00d400') + ';';
                wrap.appendChild(marker);
            }
            lastMarkersKey = key;
        } catch (e) {}
    }

    function checkAndSkip(video) {
        if (!isEnabled() || segments.length === 0 || !video) return;
        if (video.paused || video.ended || !isFinite(video.currentTime)) return;
        if (isAdPlaying()) return;

        var now = Date.now();
        var t = video.currentTime;
        var dur = isFinite(video.duration) && video.duration > 0 ? video.duration : 0;

        for (var i = 0; i < segments.length; i++) {
            var seg = segments[i];
            if (t >= seg.start && t < seg.end - 0.35) {
                if (undoneUuids[seg.uuid]) return;
                if (skippedAt[seg.uuid] && (now - skippedAt[seg.uuid]) < 2000) return;

                skippedAt[seg.uuid] = now;
                var target = seg.end;
                if (dur > 0 && target >= dur - 0.35) {
                    target = Math.max(0, dur - 0.15);
                }
                try {
                    video.currentTime = target;
                    showSkipToast(seg);
                    core.syncMediaState(true);
                } catch (e) {}
                return;
            }
        }
    }

    function requestSegmentsForCurrentVideo(force) {
        if (isBrowseNonMediaRoute()) {
            if (currentVideoId) resetForVideoChange('');
            return;
        }

        var vid = core.extractVideoId();
        if (!vid) {
            if (currentVideoId) resetForVideoChange('');
            return;
        }

        if (vid !== currentVideoId) {
            resetForVideoChange(vid);
        }

        if (!isEnabled()) return;
        if (!force && requestedVideoId === vid) return;

        requestedVideoId = vid;
        var sent = false;
        if (core.bridge) {
            sent = core.bridge.fetchSponsorSegments(vid);
        } else if (window.AndroidBridge && typeof window.AndroidBridge.fetchSponsorSegments === 'function') {
            try {
                window.AndroidBridge.fetchSponsorSegments(vid);
                sent = true;
            } catch (e) {}
        }
        if (!sent) {
            requestedVideoId = '';
        }
    }

    function onSegments(videoId, incomingSegments) {
        if (!videoId || videoId !== currentVideoId) return;
        if (!isEnabled()) {
            segments = [];
            clearMarkers();
            return;
        }

        var parsed = [];
        if (Array.isArray(incomingSegments)) {
            for (var i = 0; i < incomingSegments.length; i++) {
                var item = incomingSegments[i];
                if (!item || typeof item !== 'object') continue;
                var start = Number(item.start);
                var end = Number(item.end);
                if (!isFinite(start) || !isFinite(end) || end <= start) continue;
                parsed.push({
                    uuid: String(item.uuid || (item.category + ':' + start + ':' + end)),
                    category: String(item.category || 'sponsor'),
                    start: start,
                    end: end
                });
            }
        }
        segments = parsed;
        lastMarkersKey = '';
        renderMarkers();
        checkAndSkip(core.getMainVideo());
    }

    core.onSettingsChange(function() {
        if (!isEnabled()) {
            clearMarkers();
            hideToast();
        } else {
            if (segments.length > 0) {
                renderMarkers();
            } else {
                requestSegmentsForCurrentVideo(true);
            }
        }
    });

    ['loadstart', 'loadedmetadata', 'durationchange', 'play', 'playing'].forEach(function(evt) {
        document.addEventListener(evt, function(e) {
            if (e.target && e.target.tagName === 'VIDEO') {
                if (isBrowseNonMediaRoute()) return;
                requestSegmentsForCurrentVideo(false);
                if (segments.length > 0) {
                    renderMarkers();
                    if (evt === 'playing' || evt === 'play') {
                        checkAndSkip(e.target);
                    }
                }
            }
        }, true);
    });

    document.addEventListener('timeupdate', function(e) {
        if (!isEnabled() || isBrowseNonMediaRoute()) return;
        var v = e.target;
        if (!v || v.tagName !== 'VIDEO' || v.paused) return;
        var activeVid = core.extractVideoId();
        if (activeVid && activeVid !== currentVideoId) {
            requestSegmentsForCurrentVideo(false);
            return;
        }
        if (segments.length === 0) return;
        if (v !== core.getMainVideo()) return;
        checkAndSkip(v);
    }, true);

    window.addEventListener('pointerdown', function(e) {
        if (!isEnabled() || segments.length === 0 || isBrowseNonMediaRoute()) return;
        var t = e.target;
        if (t && t.closest && t.closest('#movie_player, #player-container-id, .html5-video-player, ytm-player')) {
            setTimeout(renderMarkers, 80);
        }
    }, { capture: true, passive: true });

    window.addEventListener('yt-navigate-start', function() {
        resetForVideoChange('');
    }, true);

    window.addEventListener('yt-navigate-finish', function() {
        requestSegmentsForCurrentVideo(false);
    }, true);

    window.addEventListener('popstate', function() {
        requestSegmentsForCurrentVideo(false);
    }, true);

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', function() {
            requestSegmentsForCurrentVideo(false);
        }, { once: true });
    } else {
        requestSegmentsForCurrentVideo(false);
    }

    window.__liteTubeSponsor = {
        onSegments: onSegments,
        refresh: function() { requestSegmentsForCurrentVideo(true); },
        clear: function() {
            segments = [];
            clearMarkers();
            hideToast();
        }
    };
})();
