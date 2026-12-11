(function() {
    'use strict';

    if (window !== window.top) return;
    if (window.__liteTube) return;

    var nativePlayFn = window.HTMLMediaElement ? HTMLMediaElement.prototype.play : null;
    var nativePauseFn = window.HTMLMediaElement ? HTMLMediaElement.prototype.pause : null;

    var initialSettings = Object.assign({
        adblock: true,
        sponsorBlock: true,
        returnDislike: true,
        ambientBlur: 25,
        backgroundPlay: true,
        autoPip: true,
        preloadCache: true
    }, window.__liteTubeInitialSettings || {});

    var settingsListeners = [];

    var state = {
        settings: initialSettings,
        mode: 'FOREGROUND',
        userPaused: false,
        browseAutoplayBlocked: false,
        protectPlayUntil: 0,
        allowPauseUntil: 0,
        playPendingUntil: 0,
        lastUserTouchAt: 0
    };

    var lastSyncSignature = '';
    var lastSyncAt = 0;
    var lastSyncedPosMs = 0;
    var lastWakeResizeAt = 0;

    var cachedVideo = null;
    var cachedVideoIdHref = '';
    var cachedVideoIdVal = '';

    function postNative(payload, legacyMethod, legacyArgs) {
        try {
            if (window.__ltNative && typeof window.__ltNative.postMessage === 'function') {
                window.__ltNative.postMessage(JSON.stringify(payload));
                return true;
            }
        } catch (e) {}
        try {
            if (window.AndroidBridge && typeof window.AndroidBridge[legacyMethod] === 'function') {
                window.AndroidBridge[legacyMethod].apply(window.AndroidBridge, legacyArgs || []);
                return true;
            }
        } catch (e2) {}
        return false;
    }

    var bridge = {
        isAvailable: function() {
            return !!((window.__ltNative && typeof window.__ltNative.postMessage === 'function') ||
                window.AndroidBridge);
        },
        openWatchLayer: function(url) {
            var s = String(url || '');
            if (!s) return false;
            return postNative({ type: 'openWatchLayer', url: s }, 'openWatchLayer', [s]);
        },
        minimizePlayer: function() {
            return postNative({ type: 'minimizePlayer' }, 'minimizePlayer', []);
        },
        openSettings: function() {
            return postNative({ type: 'openSettings' }, 'openSettings', []);
        },
        fetchSponsorSegments: function(videoId) {
            var id = String(videoId || '');
            if (!id) return false;
            return postNative({ type: 'fetchSponsorSegments', videoId: id }, 'fetchSponsorSegments', [id]);
        },
        fetchDislikeCount: function(videoId) {
            var id = String(videoId || '');
            if (!id) return false;
            return postNative({ type: 'fetchDislikeCount', videoId: id }, 'fetchDislikeCount', [id]);
        },
        requestDownload: function(videoId, title, channel) {
            var id = String(videoId || '');
            var t = String(title || '');
            var c = String(channel || '');
            if (!id) return false;
            return postNative(
                { type: 'requestDownload', videoId: id, title: t, channel: c },
                'requestDownload',
                [id, t, c]
            );
        },
        onMediaState: function(playing, videoId, title, channel, posMs, durMs, videoWidth, videoHeight) {
            var p = !!playing;
            var id = String(videoId || '');
            var t = String(title || '');
            var c = String(channel || '');
            var pos = Number(posMs) || 0;
            var dur = Number(durMs);
            if (!isFinite(dur)) dur = -1;
            var vw = Number(videoWidth) || 0;
            var vh = Number(videoHeight) || 0;
            return postNative(
                {
                    type: 'onMediaState',
                    playing: p,
                    videoId: id,
                    title: t,
                    channel: c,
                    posMs: pos,
                    durMs: dur,
                    videoWidth: vw,
                    videoHeight: vh
                },
                'onMediaState',
                [p, id, t, c, pos, dur, vw, vh]
            );
        }
    };

    function getPlayer() {
        return document.getElementById('movie_player') || document.querySelector('.html5-video-player');
    }

    function getMainVideo() {
        var videos = document.getElementsByTagName ? document.getElementsByTagName('video') : document.querySelectorAll('video');
        var len = videos.length;
        if (len === 0) {
            cachedVideo = null;
            return null;
        }
        if (len === 1) {
            cachedVideo = videos[0];
            return cachedVideo;
        }
        if (cachedVideo && cachedVideo.isConnected && !cachedVideo.paused && !cachedVideo.ended && cachedVideo.videoWidth > 0) {
            return cachedVideo;
        }

        var best = null;
        var bestScore = -1;
        var bestPlaying = null;
        var bestPlayingScore = -1;
        for (var i = 0; i < len; i++) {
            var v = videos[i];
            var score = (v.videoWidth * v.videoHeight) || (v.readyState > 0 ? 1 : 0);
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
        cachedVideo = bestPlaying || best;
        return cachedVideo;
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

    function isBrowseFeedRoute() {
        if (!window.__liteTubeIsBrowse) return false;
        try {
            var pathname = window.location.pathname || '/';
            return pathname.indexOf('/watch') !== 0 && pathname.indexOf('/shorts/') === -1;
        } catch (e) {
            return false;
        }
    }

    function shouldBlockBrowseAutoplay() {
        return !!(state.browseAutoplayBlocked && isBrowseFeedRoute());
    }

    function stopBrowsePreviewVideo(video) {
        if (!video) return;
        try { video.autoplay = false; } catch (e) {}
        try { video.preload = 'none'; } catch (e2) {}
        nativePause(video);
    }

    function pauseAllBrowsePreviews() {
        if (!shouldBlockBrowseAutoplay()) return;
        var videos = document.getElementsByTagName ? document.getElementsByTagName('video') : document.querySelectorAll('video');
        for (var i = 0; i < videos.length; i++) {
            stopBrowsePreviewVideo(videos[i]);
        }
    }

    function setBrowseAutoplayBlocked(blocked) {
        var next = !!blocked;
        state.browseAutoplayBlocked = next;
        if (next && isBrowseFeedRoute()) {
            pauseAllBrowsePreviews();
        }
        return next ? 'browse-autoplay:blocked' : 'browse-autoplay:allowed';
    }

    if (window.__liteTubeIsBrowse && window.HTMLMediaElement && nativePlayFn) {
        HTMLMediaElement.prototype.play = function() {
            if (shouldBlockBrowseAutoplay()) {
                stopBrowsePreviewVideo(this);
                var err;
                try {
                    err = new DOMException('Browse autoplay blocked while player is active', 'NotAllowedError');
                } catch (e) {
                    err = new Error('Browse autoplay blocked while player is active');
                    err.name = 'NotAllowedError';
                }
                return typeof Promise !== 'undefined' ? Promise.reject(err) : undefined;
            }
            return nativePlayFn.apply(this, arguments);
        };
    }

    if (window.__liteTubeIsBrowse) {
        ['play', 'playing'].forEach(function(evt) {
            document.addEventListener(evt, function(e) {
                if (e.target && e.target.tagName === 'VIDEO' && shouldBlockBrowseAutoplay()) {
                    stopBrowsePreviewVideo(e.target);
                    e.stopImmediatePropagation();
                }
            }, true);
        });
        window.addEventListener('yt-navigate-finish', function() {
            if (shouldBlockBrowseAutoplay()) pauseAllBrowsePreviews();
        }, true);
        window.addEventListener('popstate', function() {
            if (shouldBlockBrowseAutoplay()) pauseAllBrowsePreviews();
        }, true);
    }

    function parseVideoIdFromLocation() {
        try {
            var search = window.location.search || '';
            if (search) {
                var mQuery = search.match(/[?&]v=([a-zA-Z0-9_-]{6,32})/);
                if (mQuery && mQuery[1]) return mQuery[1];
            }
            var pathname = window.location.pathname || '';
            if (pathname.indexOf('/shorts/') !== -1) {
                var mShorts = pathname.match(/\/shorts\/([a-zA-Z0-9_-]{6,32})/);
                if (mShorts && mShorts[1]) return mShorts[1];
            }
            if (pathname.indexOf('/live/') !== -1) {
                var mLive = pathname.match(/\/live\/([a-zA-Z0-9_-]{6,32})/);
                if (mLive && mLive[1]) return mLive[1];
            }
        } catch (e) {}
        return '';
    }

    function extractVideoId() {
        var href = '';
        try { href = window.location.href || ''; } catch (e) {}
        if (href && href === cachedVideoIdHref && cachedVideoIdVal) {
            return cachedVideoIdVal;
        }

        var fromUrl = parseVideoIdFromLocation();
        if (fromUrl) {
            cachedVideoIdHref = href;
            cachedVideoIdVal = fromUrl;
            return fromUrl;
        }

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
        if (!bridge.isAvailable()) return;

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
        var rate = (video && isFinite(video.playbackRate) && video.playbackRate > 0) ? video.playbackRate : 1.0;

        var signature = [isPlaying ? 1 : 0, meta.videoId, meta.title, meta.channel, durMs, vw, vh, rate.toFixed(2)].join('|');
        if (signature === lastSyncSignature) {
            if (!force) {
                if (!isPlaying) return;
                var elapsed = now - lastSyncAt;
                var expectedPosMs = lastSyncedPosMs + elapsed * rate;
                var driftMs = Math.abs(posMs - expectedPosMs);
                if (driftMs < 3500 && elapsed < 15000) return;
            } else if ((now - lastSyncAt) < 80 && Math.abs(posMs - lastSyncedPosMs) < 1000) {
                return;
            }
        }
        lastSyncSignature = signature;
        lastSyncAt = now;
        lastSyncedPosMs = posMs;

        bridge.onMediaState(
            isPlaying,
            meta.videoId || '',
            meta.title,
            meta.channel,
            posMs,
            durMs,
            vw,
            vh
        );
    }

    function onSettingsChange(listener) {
        if (typeof listener === 'function' && settingsListeners.indexOf(listener) === -1) {
            settingsListeners.push(listener);
        }
    }

    function applyAmbientBlur() {
        try {
            var raw = Number(state.settings.ambientBlur);
            var blurPx = isFinite(raw) ? Math.max(0, Math.min(120, Math.round(raw))) : 25;
            var root = document.documentElement;
            if (root && root.style) {
                if (blurPx <= 0) {
                    root.setAttribute('data-litetube-ambient', 'off');
                    root.style.setProperty('--lt-ambient-blur', '0px');
                    root.style.setProperty('--CinematicBlurRadius', '0px');
                } else {
                    root.removeAttribute('data-litetube-ambient');
                    root.style.setProperty('--lt-ambient-blur', blurPx + 'px');
                    root.style.setProperty('--CinematicBlurRadius', blurPx + 'px');
                }
            }
        } catch (e) {}
    }

    function setMiniMode(isMini) {
        try {
            var root = document.documentElement;
            if (!root) return false;
            if (isMini) {
                root.setAttribute('data-litetube-mini', '1');
            } else {
                root.removeAttribute('data-litetube-mini');
            }
            return !!isMini;
        } catch (e) {
            return false;
        }
    }

    function applySettings(settingsObj) {
        if (settingsObj && typeof settingsObj === 'object') {
            state.settings = Object.assign({}, state.settings, settingsObj);
            applyAmbientBlur();
            for (var i = 0; i < settingsListeners.length; i++) {
                try { settingsListeners[i](state.settings); } catch (e) {}
            }
        }
        return JSON.stringify(state.settings);
    }

    applyAmbientBlur();
    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', applyAmbientBlur, { once: true });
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
            if (!state.userPaused) {
                state.allowPauseUntil = 0;
            }
        }
        return state.mode;
    }

    function normalizeRelativeWatchPath(input) {
        if (!input || typeof input !== 'string') return '';
        var trimmed = input.trim();
        if (trimmed.indexOf('/watch') === 0) return trimmed;
        var idx = trimmed.indexOf('/watch?');
        if (idx !== -1 && (trimmed.indexOf('https://m.youtube.com/watch?') === 0 ||
            trimmed.indexOf('https://www.youtube.com/watch?') === 0 ||
            trimmed.indexOf('https://youtube.com/watch?') === 0)) {
            return trimmed.substring(idx);
        }
        return '';
    }

    function navigateWatch(relPath) {
        try {
            var path = normalizeRelativeWatchPath(relPath);
            if (!path) return 'spa:fallback';

            var appRoot = document.querySelector('ytm-app');
            var hasShell = !!(appRoot || getPlayer() || window.ytcfg);
            if (!hasShell) return 'spa:fallback';

            var videos = document.getElementsByTagName ? document.getElementsByTagName('video') : document.querySelectorAll('video');
            for (var i = 0; i < videos.length; i++) {
                nativePause(videos[i]);
            }

            state.userPaused = false;
            state.protectPlayUntil = Date.now() + 2500;
            state.allowPauseUntil = 0;
            state.playPendingUntil = Date.now() + 1200;
            lastSyncSignature = '';
            lastSyncAt = 0;
            lastSyncedPosMs = 0;
            cachedVideo = null;
            cachedVideoIdHref = '';
            cachedVideoIdVal = '';

            try { window.scrollTo(0, 0); } catch (eScroll) {}

            var host = appRoot || document.body;
            if (!host) return 'spa:fallback';

            var anchor = document.createElement('a');
            anchor.setAttribute('href', path);
            anchor.style.cssText = 'position:fixed;left:-9999px;top:-9999px;width:1px;height:1px;opacity:0;pointer-events:none;';

            var handledBySpa = false;
            var sentinel = function(ev) {
                if (ev.target !== anchor) return;
                if (ev.defaultPrevented) {
                    handledBySpa = true;
                } else {
                    ev.preventDefault();
                }
            };

            window.addEventListener('click', sentinel, false);
            host.appendChild(anchor);
            try {
                var clickEv = new MouseEvent('click', {
                    bubbles: true,
                    cancelable: true,
                    view: window
                });
                anchor.dispatchEvent(clickEv);
            } finally {
                window.removeEventListener('click', sentinel, false);
                if (anchor.parentNode) anchor.parentNode.removeChild(anchor);
            }

            if (handledBySpa) {
                return 'spa:ok';
            }

            // Secondary SPA hook: dispatch YouTube mobile's internal yt-navigate event
            var vidMatch = path.match(/[?&]v=([a-zA-Z0-9_-]{6,32})/);
            if (vidMatch && vidMatch[1] && typeof CustomEvent === 'function') {
                var watchEndpoint = { videoId: vidMatch[1] };
                var listMatch = path.match(/[?&]list=([a-zA-Z0-9_-]+)/);
                if (listMatch && listMatch[1]) watchEndpoint.playlistId = listMatch[1];

                var navStarted = false;
                var prevHref = window.location.href;
                var onNavStart = function() { navStarted = true; };
                window.addEventListener('yt-navigate-start', onNavStart, true);
                try {
                    var navEv = new CustomEvent('yt-navigate', {
                        bubbles: true,
                        cancelable: true,
                        detail: {
                            url: path,
                            endpoint: {
                                watchEndpoint: watchEndpoint,
                                commandMetadata: {
                                    webCommandMetadata: {
                                        url: path,
                                        webPageType: 'WEB_PAGE_TYPE_WATCH',
                                        rootVe: 3832
                                    }
                                }
                            }
                        }
                    });
                    (appRoot || window).dispatchEvent(navEv);
                } finally {
                    window.removeEventListener('yt-navigate-start', onNavStart, true);
                }
                if (navStarted || window.location.href !== prevHref) {
                    return 'spa:ok';
                }
            }

            return 'spa:fallback';
        } catch (e) {
            return 'spa:fallback';
        }
    }

    function stopAndReleaseMedia() {
        try {
            state.userPaused = true;
            state.protectPlayUntil = 0;
            state.playPendingUntil = 0;
            state.allowPauseUntil = Date.now() + 2500;
            lastSyncSignature = '';
            lastSyncAt = 0;
            lastSyncedPosMs = 0;

            try {
                var player = getPlayer();
                if (player) {
                    if (typeof player.pauseVideo === 'function') player.pauseVideo();
                    if (typeof player.stopVideo === 'function') player.stopVideo();
                }
            } catch (ePl) {}

            var videos = document.getElementsByTagName ? document.getElementsByTagName('video') : document.querySelectorAll('video');
            for (var i = 0; i < videos.length; i++) {
                nativePause(videos[i]);
            }
            return 'stopped';
        } catch (e) {
            return 'stop:error';
        }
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
        var now = Date.now();
        if (now - lastWakeResizeAt >= 300) {
            lastWakeResizeAt = now;
            try { window.dispatchEvent(new Event('resize')); } catch (e2) {}
        }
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
            if (!pc) return;

            if (window.ResizeObserver && pc !== observedPlayerContainer) {
                if (playerResizeObserver) playerResizeObserver.disconnect();
                observedPlayerContainer = pc;
                playerResizeObserver = new ResizeObserver(function() {
                    syncWatchLayout();
                });
                playerResizeObserver.observe(pc);
            }

            var h = Math.round(pc.getBoundingClientRect().height);
            if (h > 40 && h !== lastPlayerHeight) {
                lastPlayerHeight = h;
                document.documentElement.style.setProperty('--lt-player-h', h + 'px');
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
            cachedVideo = null;
            cachedVideoIdHref = '';
            cachedVideoIdVal = '';
            syncWatchLayout();
            setTimeout(syncWatchLayout, 300);
        }, true);
    }

    window.__liteTube = {
        state: state,
        bridge: bridge,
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
        onSettingsChange: onSettingsChange,
        setMode: setMode,
        setMiniMode: setMiniMode,
        setBrowseAutoplayBlocked: setBrowseAutoplayBlocked,
        shouldBlockBrowseAutoplay: shouldBlockBrowseAutoplay,
        navigateWatch: navigateWatch,
        stopAndReleaseMedia: stopAndReleaseMedia,
        measureVideoRect: measureVideoRect,
        getBottomBarHeight: getBottomBarHeight,
        wakePlayerControls: wakePlayerControls
    };
})();
