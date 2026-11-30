(function() {
    'use strict';

    if (window.__liteTube) return;

    var nativePlayFn = window.HTMLMediaElement ? HTMLMediaElement.prototype.play : null;
    var nativePauseFn = window.HTMLMediaElement ? HTMLMediaElement.prototype.pause : null;

    var initialSettings = Object.assign({
        adblock: true,
        backgroundPlay: true,
        autoPip: true,
        preloadCache: true
    }, window.__liteTubeInitialSettings || {});

    var state = {
        settings: initialSettings,
        mode: 'FOREGROUND',
        userPaused: false,
        protectPlayUntil: 0,
        allowPauseUntil: 0,
        playPendingUntil: 0,
        lastUserTouchAt: 0
    };

    var lastSyncSignature = '';
    var lastSyncAt = 0;

    function getPlayer() {
        return document.getElementById('movie_player') || document.querySelector('.html5-video-player');
    }

    function getMainVideo() {
        var videos = document.querySelectorAll('video');
        var len = videos.length;
        if (len === 0) return null;
        if (len === 1) return videos[0];

        var best = null;
        var bestScore = -1;
        var bestPlaying = null;
        var bestPlayingScore = -1;
        for (var i = 0; i < len; i++) {
            var v = videos[i];
            var score = (v.videoWidth * v.videoHeight) || (v.offsetWidth * v.offsetHeight);
            if (!v.paused && !v.ended) {
                if (score > bestPlayingScore) {
                    bestPlaying = v;
                    bestPlayingScore = score;
                }
            }
            if (score > bestScore) {
                best = v;
                bestScore = score;
            }
        }
        return bestPlaying || best;
    }

    function nativePlay(video) {
        if (!video) return null;
        var fn = nativePlayFn || video.play;
        if (!fn) return null;
        try {
            var p = fn.call(video);
            if (p && typeof p.catch === 'function') {
                p.catch(function() {
                    try {
                        var player = getPlayer();
                        if (player && typeof player.playVideo === 'function') player.playVideo();
                    } catch (e) {}
                });
            }
            return p;
        } catch (e) {
            return null;
        }
    }

    function nativePause(video) {
        if (!video) return;
        var fn = nativePauseFn || video.pause;
        if (fn) {
            try { fn.call(video); } catch (e) {}
        }
    }

    function extractVideoId() {
        try {
            var u = new URL(window.location.href);
            var v = u.searchParams.get('v');
            if (v) return v;
            var m = window.location.pathname.match(/\/shorts\/([a-zA-Z0-9_-]{6,})/);
            if (m && m[1]) return m[1];
        } catch (e) {}
        try {
            var p = getPlayer();
            if (p && typeof p.getVideoData === 'function') {
                var vd = p.getVideoData();
                if (vd && vd.video_id) return String(vd.video_id);
            }
        } catch (e2) {}
        try {
            var pr = window.ytInitialPlayerResponse;
            if (pr && pr.videoDetails && pr.videoDetails.videoId) {
                return String(pr.videoDetails.videoId);
            }
        } catch (e3) {}
        return '';
    }

    function extractMetadata() {
        var videoId = extractVideoId();
        var title = '';
        var channel = '';
        try {
            var p = getPlayer();
            if (p && typeof p.getVideoData === 'function') {
                var vd = p.getVideoData();
                if (vd && (!videoId || !vd.video_id || vd.video_id === videoId)) {
                    if (vd.title) title = String(vd.title).trim();
                    if (vd.author) channel = String(vd.author).trim();
                }
            }
        } catch (e) {}

        if (!title) {
            var titleEl = document.querySelector(
                'h1.slim-video-metadata-title, .ytm-slim-video-metadata-renderer-title, .media-item-headline, .ytp-title-link'
            );
            var rawTitle = titleEl && titleEl.textContent ? titleEl.textContent.trim() : '';
            var docTitle = document.title ? document.title.replace(/\s*-\s*YouTube$/i, '').trim() : '';
            title = rawTitle || docTitle || 'LiteTube';
        }

        if (!channel) {
            var channelEl = document.querySelector(
                '.ytm-channel-thumbnail-with-profile-name, .slim-owner-channel-name, .subhead, .ytd-channel-name'
            );
            channel = channelEl && channelEl.textContent ? channelEl.textContent.trim() : '';
        }
        return { videoId: videoId, title: title, channel: channel };
    }

    function syncMediaState(force) {
        if (!window.AndroidBridge || typeof window.AndroidBridge.onMediaState !== 'function') return;

        var now = Date.now();
        if (!force && (now - lastSyncAt) < 950) return;

        var video = getMainVideo();
        var isPlaying = !!(video && !video.paused && !video.ended);
        if (!isPlaying && state.playPendingUntil > now) return;
        if (isPlaying) state.userPaused = false;

        var meta = extractMetadata();
        var posMs = video && isFinite(video.currentTime) ? Math.round(video.currentTime * 1000) : 0;
        var durMs = video && isFinite(video.duration) && video.duration > 0 ? Math.round(video.duration * 1000) : -1;
        var vw = video ? (video.videoWidth || 0) : 0;
        var vh = video ? (video.videoHeight || 0) : 0;

        var signature = [isPlaying ? 1 : 0, meta.videoId, meta.title, meta.channel, durMs, vw, vh].join('|');
        if (signature === lastSyncSignature) {
            if (!force && !isPlaying) return;
            if (force && (now - lastSyncAt) < 80) return;
        }
        lastSyncSignature = signature;
        lastSyncAt = now;

        try {
            window.AndroidBridge.onMediaState(
                isPlaying,
                meta.videoId || '',
                meta.title,
                meta.channel,
                posMs,
                durMs,
                vw,
                vh
            );
        } catch (e) {}
    }

    function applySettings(settingsObj) {
        if (settingsObj && typeof settingsObj === 'object') {
            state.settings = Object.assign({}, state.settings, settingsObj);
        }
        return JSON.stringify(state.settings);
    }

    function setMode(newMode) {
        state.mode = newMode || 'FOREGROUND';
        if (state.mode === 'BACKGROUND_AUDIO') {
            if (state.settings.backgroundPlay !== false) {
                var v = getMainVideo();
                if (v && !v.paused && !v.ended) {
                    state.protectPlayUntil = Math.max(state.protectPlayUntil, Date.now() + 1800);
                }
            }
        } else if (state.mode === 'FOREGROUND') {
            state.protectPlayUntil = 0;
            state.playPendingUntil = 0;
            state.allowPauseUntil = 0;
        }
        return state.mode;
    }

    function measureVideoRect() {
        try {
            var el = getPlayer();
            var v = getMainVideo();
            var r = el ? el.getBoundingClientRect() : null;
            if ((!r || r.width < 20 || r.height < 20) && v) {
                r = v.getBoundingClientRect();
            }
            if (!r) return '';
            return [r.left, r.top, r.width, r.height, window.innerWidth || 0].join(',');
        } catch (e) {
            return '';
        }
    }

    function getBottomBarHeight() {
        try {
            var bar = document.querySelector('ytm-pivot-bar-renderer, [role="tablist"]');
            if (!bar) return 0;
            var st = window.getComputedStyle(bar);
            if (!st || st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') {
                return 0;
            }
            var r = bar.getBoundingClientRect();
            if (!r || r.height <= 0 || r.top >= (window.innerHeight || 0)) return 0;
            return Math.round(r.height);
        } catch (e) {
            return 48;
        }
    }

    function wakePlayerControls() {
        try {
            var player = getPlayer();
            if (player) {
                if (typeof player.wakeUpControls === 'function') player.wakeUpControls();
                if (typeof player.updateDimensions === 'function') player.updateDimensions();
            }
        } catch (e) {}
        try { window.dispatchEvent(new Event('resize')); } catch (e2) {}
    }

    var lastPlayerHeight = 0;
    var playerResizeObserver = null;
    var observedPlayerContainer = null;
    var watchLayoutRaf = 0;

    function runWatchLayoutSync() {
        watchLayoutRaf = 0;
        if (window.__liteTubeIsBrowse) return;
        if (document.documentElement.hasAttribute('data-brave-pip-mode')) return;

        try {
            var pc = document.getElementById('player-container-id') ||
                document.querySelector('.player-container.sticky-player');
            var h = lastPlayerHeight;
            if (pc) {
                if (window.ResizeObserver && pc !== observedPlayerContainer) {
                    if (playerResizeObserver) playerResizeObserver.disconnect();
                    observedPlayerContainer = pc;
                    playerResizeObserver = new ResizeObserver(function() {
                        syncWatchLayout();
                    });
                    playerResizeObserver.observe(pc);
                }

                var rect = pc.getBoundingClientRect();
                var measured = Math.round(rect.height);
                if (measured > 40) {
                    h = measured;
                    if (h !== lastPlayerHeight) {
                        lastPlayerHeight = h;
                        document.documentElement.style.setProperty('--lt-player-h', h + 'px');
                    }
                }
            }

            // Strip only the residual 48px header offset from ytm-watch without doubling player height
            var watch = document.querySelector('ytm-watch');
            if (watch && h > 40 && !watch.hasAttribute('data-lt-watch-pt-fixed')) {
                var rawPt = parseFloat(window.getComputedStyle(watch).paddingTop) || 0;
                if (rawPt > 0 && rawPt <= 64) {
                    watch.style.setProperty('padding-top', '0px', 'important');
                    watch.setAttribute('data-lt-watch-pt-fixed', '1');
                } else if (rawPt >= h + 40) {
                    watch.style.setProperty('padding-top', h + 'px', 'important');
                    watch.setAttribute('data-lt-watch-pt-fixed', '1');
                }
            }

            // Pin only visible fixed/sticky chip-bar hosts and neutralize YouTube's -48px scroll transform
            var chips = document.querySelectorAll(
                '.related-chips-slot-wrapper, ytm-related-chip-cloud-renderer, .YtmChipCloudRendererHost.chip-bar, ytm-feed-filter-chip-bar-renderer'
            );
            for (var i = 0; i < chips.length; i++) {
                var el = chips[i];
                var isClosedSlot = el.classList.contains('related-chips-slot-wrapper') &&
                    !el.classList.contains('slot-open');
                if (isClosedSlot) {
                    if (el.hasAttribute('data-lt-chip-pinned')) el.removeAttribute('data-lt-chip-pinned');
                    continue;
                }
                var st = window.getComputedStyle(el);
                if (st.position === 'fixed' || st.position === 'sticky') {
                    var parentPinned = el.parentElement && el.parentElement.closest &&
                        el.parentElement.closest('[data-lt-chip-pinned="1"]');
                    if (parentPinned) {
                        if (el.hasAttribute('data-lt-chip-pinned')) el.removeAttribute('data-lt-chip-pinned');
                    } else {
                        if (el.getAttribute('data-lt-chip-pinned') !== '1') {
                            el.setAttribute('data-lt-chip-pinned', '1');
                        }
                        if (h > 40) {
                            var chipTop = Math.round(el.getBoundingClientRect().top);
                            if (chipTop >= h - 64 && chipTop < h - 4) {
                                var p = el.parentElement;
                                for (var depth = 0; p && depth < 3; depth++, p = p.parentElement) {
                                    var pTrans = window.getComputedStyle(p).transform;
                                    if (pTrans && pTrans !== 'none') {
                                        p.style.setProperty('transform', 'none', 'important');
                                        break;
                                    }
                                }
                            }
                        }
                    }
                } else if (el.hasAttribute('data-lt-chip-pinned')) {
                    el.removeAttribute('data-lt-chip-pinned');
                }
            }
        } catch (e) {}
    }

    function syncWatchLayout() {
        if (window.__liteTubeIsBrowse || watchLayoutRaf) return;
        if (typeof window.requestAnimationFrame === 'function') {
            watchLayoutRaf = window.requestAnimationFrame(runWatchLayoutSync);
        } else {
            runWatchLayoutSync();
        }
    }

    if (!window.__liteTubeIsBrowse) {
        var onReady = function() {
            syncWatchLayout();
            setTimeout(syncWatchLayout, 300);
        };
        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', onReady, { once: true });
        } else {
            onReady();
        }
        window.addEventListener('resize', syncWatchLayout, { passive: true });
        window.addEventListener('yt-navigate-finish', function() {
            var watch = document.querySelector('ytm-watch');
            if (watch) watch.removeAttribute('data-lt-watch-pt-fixed');
            syncWatchLayout();
            setTimeout(syncWatchLayout, 350);
            window.addEventListener('scroll', syncWatchLayout, { passive: true, once: true });
        }, true);
        window.addEventListener('scroll', syncWatchLayout, { passive: true, once: true });
    }

    window.__liteTube = {
        state: state,
        nativePlayFn: nativePlayFn,
        nativePauseFn: nativePauseFn,
        nativePlay: nativePlay,
        nativePause: nativePause,
        getPlayer: getPlayer,
        getMainVideo: getMainVideo,
        extractVideoId: extractVideoId,
        extractMetadata: extractMetadata,
        syncMediaState: syncMediaState,
        syncWatchLayout: syncWatchLayout,
        applySettings: applySettings,
        setMode: setMode,
        measureVideoRect: measureVideoRect,
        getBottomBarHeight: getBottomBarHeight,
        wakePlayerControls: wakePlayerControls
    };
})();
