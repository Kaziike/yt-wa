(function() {
    'use strict';

    if (window.__liteTubeDefuserActive) return;
    window.__liteTubeDefuserActive = true;

    var core = window.__liteTube;
    if (!core) return;

    function isAdblockEnabled() {
        return core.state.settings.adblock !== false;
    }

    function isBgPlayEnabled() {
        return core.state.settings.backgroundPlay !== false;
    }

    function isPipMode() {
        return core.state.mode === 'PIP' ||
            !!(window.__bravePip && typeof window.__bravePip.isActive === 'function' && window.__bravePip.isActive());
    }

    function clearAdFields(target) {
        if (!target || typeof target !== 'object') return;
        if (target.adPlacements !== undefined) delete target.adPlacements;
        if (target.adSlots !== undefined) delete target.adSlots;
        if (target.playerAds !== undefined) delete target.playerAds;
        if (target.adBreakHeartbeatParams !== undefined) delete target.adBreakHeartbeatParams;
    }

    function sanitizePlayerObj(obj) {
        if (!obj || typeof obj !== 'object' || !isAdblockEnabled()) return obj;
        if (Array.isArray(obj)) {
            if (obj.length > 16) return obj;
            for (var i = 0; i < obj.length; i++) {
                var item = obj[i];
                if (item && typeof item === 'object') {
                    clearAdFields(item);
                    if (item.playerResponse && typeof item.playerResponse === 'object') {
                        clearAdFields(item.playerResponse);
                    }
                }
            }
            return obj;
        }
        clearAdFields(obj);
        if (obj.playerResponse && typeof obj.playerResponse === 'object') {
            clearAdFields(obj.playerResponse);
        }
        return obj;
    }

    var originalJSONParse = JSON.parse;
    JSON.parse = function() {
        var result = originalJSONParse.apply(this, arguments);
        try {
            return sanitizePlayerObj(result);
        } catch (e) {
            return result;
        }
    };

    try {
        var initialPlayerResponseVal = sanitizePlayerObj(window.ytInitialPlayerResponse);
        Object.defineProperty(window, 'ytInitialPlayerResponse', {
            get: function() { return initialPlayerResponseVal; },
            set: function(val) { initialPlayerResponseVal = sanitizePlayerObj(val); },
            configurable: true
        });
    } catch (e) {
        try { sanitizePlayerObj(window.ytInitialPlayerResponse); } catch (e2) {}
    }

    if (window.Response && Response.prototype && Response.prototype.json) {
        var originalResponseJson = Response.prototype.json;
        Response.prototype.json = function() {
            var url = '';
            try { url = this && this.url ? this.url : ''; } catch (e) {}
            var promise = originalResponseJson.apply(this, arguments);
            if (!isAdblockEnabled() ||
                (url.indexOf('/youtubei/v1/player') === -1 && url.indexOf('/youtubei/v1/watch') === -1)
            ) {
                return promise;
            }
            return promise.then(function(data) {
                try { return sanitizePlayerObj(data); } catch (e) { return data; }
            });
        };
    }

    var isAdPlaying = false;
    var savedVolume = 1.0;
    var savedPlaybackRate = 1.0;
    var adFastForwardTimer = null;
    var userMutedVideo = false;
    var lastAutoUnmuteKey = '';
    var autoUnmuteWindowUntil = 0;

    function isElementVisible(el) {
        if (!el) return false;
        try {
            if (el.offsetWidth <= 0 && el.offsetHeight <= 0) return false;
            var st = window.getComputedStyle(el);
            return st.display !== 'none' && st.visibility !== 'hidden' && st.opacity !== '0';
        } catch (e) {
            return false;
        }
    }

    function isAdShowingNow(deepCheck) {
        var player = core.getPlayer();
        if (player) {
            if (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting')) {
                return true;
            }
            if (!deepCheck) return false;
        }
        var skipBtn = document.querySelector(
            '.ytp-ad-skip-button, .ytp-ad-skip-button-modern, .videoAdUiSkipButton, .ytp-skip-ad-button'
        );
        if (isElementVisible(skipBtn)) return true;
        var overlay = document.querySelector('.ytp-ad-player-overlay, .ytp-ad-player-overlay-layout');
        return isElementVisible(overlay);
    }

    function stopAdTimer() {
        if (adFastForwardTimer !== null) {
            clearInterval(adFastForwardTimer);
            adFastForwardTimer = null;
        }
    }

    function restoreAfterAd(video) {
        if (!isAdPlaying) return;
        isAdPlaying = false;
        stopAdTimer();
        if (video) {
            try {
                video.playbackRate = (savedPlaybackRate > 0 && savedPlaybackRate < 8) ? savedPlaybackRate : 1.0;
                if (!userMutedVideo) {
                    video.muted = false;
                    video.volume = savedVolume;
                }
            } catch (e) {}
        }
    }

    function handleAdTick() {
        if (!isAdblockEnabled()) {
            restoreAfterAd(core.getMainVideo());
            return;
        }

        var video = core.getMainVideo();
        if (isAdShowingNow(true) && video) {
            if (!isAdPlaying) {
                isAdPlaying = true;
                savedVolume = isFinite(video.volume) && video.volume > 0 ? video.volume : 1.0;
                savedPlaybackRate = (isFinite(video.playbackRate) && video.playbackRate > 0 && video.playbackRate < 8)
                    ? video.playbackRate
                    : 1.0;
            }

            try {
                video.muted = true;
                video.playbackRate = 16.0;
                if (isFinite(video.duration) && video.duration > 0 && video.duration <= 300) {
                    video.currentTime = Math.max(0, video.duration - 0.1);
                }
            } catch (e) {}

            var skipButtons = document.querySelectorAll(
                '.ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-skip-ad-button, .videoAdUiSkipButton, button[class*="ad-skip-button"]'
            );
            for (var i = 0; i < skipButtons.length; i++) {
                try { skipButtons[i].click(); } catch (err) {}
            }

            if (adFastForwardTimer === null) {
                adFastForwardTimer = setInterval(handleAdTick, 150);
            }
        } else {
            restoreAfterAd(video);
        }
    }

    var observedPlayer = null;
    var playerClassObserver = window.MutationObserver ? new MutationObserver(function() {
        handleAdTick();
    }) : null;

    function attachPlayerObserver() {
        if (!playerClassObserver) return;
        var player = core.getPlayer();
        if (player && player !== observedPlayer) {
            observedPlayer = player;
            playerClassObserver.observe(player, {
                attributes: true,
                attributeFilter: ['class']
            });
            handleAdTick();
        }
    }

    ['visibilitychange', 'webkitvisibilitychange', 'pagehide'].forEach(function(eventType) {
        window.addEventListener(eventType, function(e) {
            if (isBgPlayEnabled() || isPipMode()) {
                e.stopImmediatePropagation();
            }
        }, true);
        document.addEventListener(eventType, function(e) {
            if (isBgPlayEnabled() || isPipMode()) {
                e.stopImmediatePropagation();
            }
        }, true);
    });

    try {
        Object.defineProperty(document, 'hidden', {
            get: function() {
                if (isBgPlayEnabled() || isPipMode()) return false;
                return core.state.mode === 'BACKGROUND_AUDIO';
            },
            configurable: true
        });
        Object.defineProperty(document, 'visibilityState', {
            get: function() {
                if (isBgPlayEnabled() || isPipMode()) return 'visible';
                return core.state.mode === 'BACKGROUND_AUDIO' ? 'hidden' : 'visible';
            },
            configurable: true
        });
    } catch (e) {}

    if (window.HTMLMediaElement && core.nativePauseFn) {
        HTMLMediaElement.prototype.pause = function() {
            var st = core.state;
            var now = Date.now();

            if (st.userPaused === true || (st.allowPauseUntil > 0 && now < st.allowPauseUntil)) {
                st.protectPlayUntil = 0;
                return core.nativePauseFn.apply(this, arguments);
            }

            if (st.protectPlayUntil > 0 && now < st.protectPlayUntil) {
                return;
            }

            var inPip = isPipMode();
            var inBg = st.mode === 'BACKGROUND_AUDIO';

            if (!inPip && !inBg) {
                return core.nativePauseFn.apply(this, arguments);
            }

            if (inBg && !inPip && !isBgPlayEnabled()) {
                return core.nativePauseFn.apply(this, arguments);
            }
        };
    }

    window.addEventListener('pointerdown', function(e) {
        if (isPipMode()) return;
        var t = e.target;
        if (!t || !t.closest) return;

        if (t.closest('.ytp-mute-button')) {
            var v = core.getMainVideo();
            if (v) {
                userMutedVideo = !v.muted;
                if (userMutedVideo) {
                    document.documentElement.setAttribute('data-litetube-user-muted', '1');
                } else {
                    document.documentElement.removeAttribute('data-litetube-user-muted');
                }
            }
        }

        if (t.closest('#movie_player, .html5-video-player, #player-container-id, #player, .player-container, ytm-player, .player-controls-content, .player-controls-background-container')) {
            core.state.lastUserTouchAt = Date.now();
            core.state.protectPlayUntil = 0;
            core.state.playPendingUntil = 0;
            core.state.allowPauseUntil = Date.now() + 1500;
        }
    }, true);

    function tryAutoUnmute() {
        try {
            if (isAdPlaying || isAdShowingNow(false)) return;

            var video = core.getMainVideo();
            if (!video) return;

            var curVid = core.extractVideoId();
            var key = (curVid || (location.pathname + location.search)) + '|' + (video.currentSrc || '');
            if (key && key !== lastAutoUnmuteKey) {
                lastAutoUnmuteKey = key;
                autoUnmuteWindowUntil = Date.now() + 6000;
                userMutedVideo = false;
                document.documentElement.removeAttribute('data-litetube-user-muted');
            }

            if (userMutedVideo) return;

            var player = core.getPlayer();
            var playerMuted = false;
            try {
                playerMuted = !!(player && typeof player.isMuted === 'function' && player.isMuted());
            } catch (eM) {}

            if (!video.muted && video.volume > 0 && !playerMuted) {
                if (video.currentTime > 1.0 && !video.paused) {
                    autoUnmuteWindowUntil = 0;
                }
                return;
            }

            var unmuteBtn = document.querySelector(
                '.ytp-unmute:not(.ytp-mute-button), button.ytp-unmute:not(.ytp-mute-button), ' +
                '.ytm-unmute-button:not(.ytp-mute-button), ytm-sound-off-button-renderer, ' +
                'button[aria-label*="Tap to unmute" i]:not(.ytp-mute-button), ' +
                'button[aria-label*="Nhấn để bật tiếng" i]:not(.ytp-mute-button), ' +
                'button[aria-label*="Ấn để bật tiếng" i]:not(.ytp-mute-button), ' +
                'button[aria-label*="Bật tiếng" i]:not(.ytp-mute-button)'
            );

            if (!unmuteBtn && Date.now() >= autoUnmuteWindowUntil) return;

            if (video.muted) video.muted = false;
            if (video.volume === 0) video.volume = 1.0;

            if (player) {
                try {
                    if (playerMuted && typeof player.unMute === 'function') {
                        player.unMute();
                    }
                    if (typeof player.getVolume === 'function' && player.getVolume() === 0 && typeof player.setVolume === 'function') {
                        player.setVolume(100);
                    }
                } catch (ePl) {}
            }

            if (unmuteBtn && (video.muted || playerMuted)) {
                try { unmuteBtn.click(); } catch (eClick) {}
                if (video.muted) video.muted = false;
            }
        } catch (e) {}
    }

    ['loadstart', 'loadeddata', 'canplay'].forEach(function(eventType) {
        document.addEventListener(eventType, function(e) {
            if (e.target && e.target.tagName === 'VIDEO') {
                tryAutoUnmute();
            }
        }, true);
    });

    ['play', 'playing'].forEach(function(eventType) {
        document.addEventListener(eventType, function(e) {
            if (e.target && e.target.tagName === 'VIDEO') {
                core.state.userPaused = false;
                attachPlayerObserver();
                handleAdTick();
                tryAutoUnmute();
                core.syncMediaState(true);
            }
        }, true);
    });

    ['loadedmetadata', 'durationchange', 'seeked', 'resize'].forEach(function(eventType) {
        document.addEventListener(eventType, function(e) {
            if (e.target && e.target.tagName === 'VIDEO') {
                attachPlayerObserver();
                handleAdTick();
                tryAutoUnmute();
                core.syncWatchLayout();
                core.syncMediaState(true);
            }
        }, true);
    });

    document.addEventListener('timeupdate', function(e) {
        if (e.target && e.target.tagName === 'VIDEO' && !e.target.paused) {
            if (autoUnmuteWindowUntil > 0 && Date.now() < autoUnmuteWindowUntil && !userMutedVideo) {
                tryAutoUnmute();
            }
            core.syncMediaState(false);
        }
    }, true);

    document.addEventListener('volumechange', function(e) {
        if (e.target && e.target.tagName === 'VIDEO' && autoUnmuteWindowUntil > 0 && Date.now() < autoUnmuteWindowUntil && !userMutedVideo) {
            tryAutoUnmute();
        }
    }, true);

    document.addEventListener('pause', function(e) {
        if (e.target && e.target.tagName === 'VIDEO') {
            var inProtect = core.state.protectPlayUntil > Date.now();
            if (!inProtect && !e.target.ended && e.isTrusted) {
                core.state.userPaused = true;
            }
            setTimeout(function() { core.syncMediaState(true); }, 120);
        }
    }, true);

    document.addEventListener('ended', function(e) {
        if (e.target && e.target.tagName === 'VIDEO') {
            core.syncMediaState(true);
        }
    }, true);

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', attachPlayerObserver, { once: true });
    } else {
        attachPlayerObserver();
    }
})();
