(function() {
    'use strict';

    if (window !== window.top) return;
    if (window.__liteTubeRyd) return;

    var core = window.__liteTube;
    if (!core) return;

    var currentVideoId = '';
    var requestedVideoId = '';
    var currentStats = null;
    var userDelta = 0;
    var domObserver = null;
    var observerTimeout = null;
    var applyThrottleTimer = null;
    var applyRaf = 0;
    var navRetryTimers = [];
    var cachedLangRaw = null;
    var cachedIsVi = false;

    function isEnabled() {
        return core.state.settings.returnDislike !== false;
    }

    function isShortsRoute() {
        return window.location.pathname.indexOf('/shorts/') !== -1;
    }

    function isBrowseNonMediaRoute() {
        if (!window.__liteTubeIsBrowse) return false;
        var path = window.location.pathname || '';
        return path.indexOf('/shorts/') === -1 && path.indexOf('/watch') !== 0;
    }

    function isVietnameseLocale() {
        var lang = (document.documentElement && document.documentElement.lang) || navigator.language || '';
        if (lang !== cachedLangRaw) {
            cachedLangRaw = lang;
            cachedIsVi = lang.toLowerCase().indexOf('vi') === 0;
        }
        return cachedIsVi;
    }

    function formatCompactCount(count) {
        var n = Math.max(0, Math.round(Number(count) || 0));
        var vi = isVietnameseLocale();
        var numStr;
        if (n < 1000) {
            return String(n);
        }
        if (n < 1000000) {
            var k = n / 1000;
            numStr = k >= 10 ? String(Math.floor(k)) : k.toFixed(1).replace(/\.0$/, '');
            return vi ? (numStr.replace('.', ',') + ' N') : (numStr + 'K');
        }
        if (n < 1000000000) {
            var m = n / 1000000;
            numStr = m >= 10 ? String(Math.floor(m)) : m.toFixed(1).replace(/\.0$/, '');
            return vi ? (numStr.replace('.', ',') + ' Tr') : (numStr + 'M');
        }
        var b = n / 1000000000;
        numStr = b >= 10 ? String(Math.floor(b)) : b.toFixed(1).replace(/\.0$/, '');
        return vi ? (numStr.replace('.', ',') + ' T') : (numStr + 'B');
    }

    function clearNavRetryTimers() {
        while (navRetryTimers.length > 0) {
            clearTimeout(navRetryTimers.pop());
        }
    }

    function stopObserver() {
        if (domObserver) {
            domObserver.disconnect();
            domObserver = null;
        }
        if (observerTimeout !== null) {
            clearTimeout(observerTimeout);
            observerTimeout = null;
        }
        if (applyThrottleTimer !== null) {
            clearTimeout(applyThrottleTimer);
            applyThrottleTimer = null;
        }
        if (applyRaf && typeof window.cancelAnimationFrame === 'function') {
            window.cancelAnimationFrame(applyRaf);
            applyRaf = 0;
        }
    }

    function removeAllInjections() {
        try {
            var counts = document.querySelectorAll('[data-lt-ryd-count]');
            for (var i = 0; i < counts.length; i++) {
                var c = counts[i];
                if (c.parentNode) c.parentNode.removeChild(c);
            }

            var modifiedButtons = document.querySelectorAll('[data-lt-ryd-styled]');
            for (var j = 0; j < modifiedButtons.length; j++) {
                var btn = modifiedButtons[j];
                btn.style.width = '';
                btn.style.minWidth = '';
                btn.style.paddingLeft = '';
                btn.style.paddingRight = '';
                btn.removeAttribute('data-lt-ryd-styled');
            }

            var origLabels = document.querySelectorAll('[data-lt-ryd-orig]');
            for (var k = 0; k < origLabels.length; k++) {
                var lbl = origLabels[k];
                lbl.textContent = lbl.getAttribute('data-lt-ryd-orig') || '';
                lbl.removeAttribute('data-lt-ryd-orig');
            }

            var bar = document.getElementById('__lt_ryd_ratio_bar');
            if (bar && bar.parentNode) bar.parentNode.removeChild(bar);
        } catch (e) {}
    }

    function resetForVideoChange(newVid) {
        clearNavRetryTimers();
        currentVideoId = newVid || '';
        requestedVideoId = '';
        currentStats = null;
        userDelta = 0;
        stopObserver();
        removeAllInjections();
    }

    function findActiveShortsContainer() {
        var active = document.querySelector(
            'ytm-reel-video-renderer[is-active], .reel-video-in-sequence[is-active], ytd-reel-video-renderer[is-active]'
        );
        if (active) return active;

        var reels = document.querySelectorAll('ytm-reel-video-renderer, .reel-video-in-sequence');
        var midY = (window.innerHeight || 640) / 2;
        for (var i = 0; i < reels.length; i++) {
            var r = reels[i].getBoundingClientRect();
            if (r.height > 100 && r.top <= midY && r.bottom >= midY) {
                return reels[i];
            }
        }
        return null;
    }

    function isDislikeButtonElement(el) {
        if (!el) return false;
        var label = (el.getAttribute('aria-label') || '').toLowerCase();
        if (!label) return false;
        return label.indexOf('dislike') !== -1 || label.indexOf('không thích') !== -1;
    }

    function findWatchDislikeButton() {
        var selectors = [
            'segmented-like-dislike-button-view-model dislike-button-view-model button',
            'ytm-segmented-like-dislike-button-renderer dislike-button-view-model button',
            'dislike-button-view-model toggle-button-view-model button',
            'dislike-button-view-model button',
            'ytm-slim-video-action-bar-renderer ytm-segmented-like-dislike-button-renderer button.yt-spec-button-shape-next--segmented-end',
            'ytm-slim-video-action-bar-renderer button.yt-spec-button-shape-next--segmented-end',
            'button.yt-spec-button-shape-next--segmented-end'
        ];
        for (var i = 0; i < selectors.length; i++) {
            var candidate = document.querySelector(selectors[i]);
            if (candidate) return candidate;
        }

        var actionBar = document.querySelector('ytm-slim-video-action-bar-renderer, .slim-video-action-bar-actions');
        if (actionBar) {
            var buttons = actionBar.querySelectorAll('button[aria-label]');
            for (var j = 0; j < buttons.length; j++) {
                if (isDislikeButtonElement(buttons[j])) return buttons[j];
            }
        }
        return null;
    }

    function bindOptimisticClick(button) {
        if (!button || button.getAttribute('data-lt-ryd-bound') === '1') return;
        button.setAttribute('data-lt-ryd-bound', '1');
        button.addEventListener('click', function() {
            setTimeout(function() {
                if (!isEnabled() || !currentStats) return;
                var pressed = button.getAttribute('aria-pressed') === 'true';
                userDelta = pressed ? 1 : 0;
                applyStatsToDom();
            }, 60);
        }, false);
    }

    function renderRatioBar(dislikeButton, likes, dislikes) {
        try {
            var total = likes + dislikes;
            if (total <= 0) return;

            var container = dislikeButton.closest(
                'segmented-like-dislike-button-view-model, ytm-segmented-like-dislike-button-renderer, .ytSegmentedLikeDislikeButtonViewModelSegmentedButtonsWrapper'
            );
            if (!container) return;

            if (!container.style.position) {
                var st = window.getComputedStyle(container);
                if (st && st.position === 'static') {
                    container.style.position = 'relative';
                }
            }

            var bar = document.getElementById('__lt_ryd_ratio_bar');
            if (!bar) {
                bar = document.createElement('div');
                bar.id = '__lt_ryd_ratio_bar';
                bar.style.cssText =
                    'position:absolute;left:12px;right:12px;bottom:0;height:2px;' +
                    'border-radius:2px;background:rgba(255,255,255,0.22);' +
                    'overflow:hidden;pointer-events:none;z-index:2;';
                var fill = document.createElement('div');
                fill.id = '__lt_ryd_ratio_fill';
                fill.style.cssText =
                    'height:100%;background:rgba(255,255,255,0.88);' +
                    'transition:width 0.25s ease;';
                bar.appendChild(fill);
            }
            if (bar.parentNode !== container) {
                container.appendChild(bar);
            }

            var fillEl = document.getElementById('__lt_ryd_ratio_fill');
            if (fillEl) {
                var pct = Math.max(0, Math.min(100, (likes / total) * 100));
                fillEl.style.width = pct.toFixed(1) + '%';
            }
        } catch (e) {}
    }

    function applyToShorts(formattedCount) {
        var reel = findActiveShortsContainer();
        if (!reel) return false;

        var dislikeModel = reel.querySelector('dislike-button-view-model, ytm-dislike-button-renderer');
        var button = dislikeModel ? dislikeModel.querySelector('button') : null;
        if (!button) {
            var allBtns = reel.querySelectorAll('button[aria-label]');
            for (var i = 0; i < allBtns.length; i++) {
                if (isDislikeButtonElement(allBtns[i])) {
                    button = allBtns[i];
                    break;
                }
            }
        }
        if (!button) return false;

        var labelRoot = button.closest('label, toggle-button-view-model, button-view-model, dislike-button-view-model') || button.parentNode;
        var labelSpan = labelRoot ? labelRoot.querySelector(
            '.yt-spec-button-shape-with-label__label span, .yt-spec-button-shape-with-label__label, .button-renderer-text'
        ) : null;
        if (!labelSpan) return false;

        if (!labelSpan.hasAttribute('data-lt-ryd-orig')) {
            labelSpan.setAttribute('data-lt-ryd-orig', labelSpan.textContent || '');
        }
        labelSpan.textContent = formattedCount;
        bindOptimisticClick(button);
        return true;
    }

    function applyToWatch(formattedCount) {
        var btn = findWatchDislikeButton();
        if (!btn) return false;

        var span = btn.querySelector('[data-lt-ryd-count="1"]');
        if (!span) {
            span = document.createElement('span');
            span.setAttribute('data-lt-ryd-count', '1');
            span.className = 'yt-spec-button-shape-next__button-text-content';
            span.style.cssText =
                'margin-left:6px;font-size:13px;font-weight:500;' +
                'line-height:normal;white-space:nowrap;display:inline-flex;align-items:center;';

            btn.style.width = 'auto';
            btn.style.minWidth = 'auto';
            btn.style.paddingLeft = '12px';
            btn.style.paddingRight = '14px';
            btn.setAttribute('data-lt-ryd-styled', '1');

            var iconWrap = btn.querySelector('.yt-spec-button-shape-next__icon, c3-icon, yt-icon');
            if (iconWrap && iconWrap.parentNode === btn && iconWrap.nextSibling) {
                btn.insertBefore(span, iconWrap.nextSibling);
            } else {
                btn.appendChild(span);
            }
        }

        span.textContent = formattedCount;
        bindOptimisticClick(btn);

        if (currentStats) {
            renderRatioBar(btn, currentStats.likes, Math.max(0, currentStats.dislikes + userDelta));
        }
        return true;
    }

    function applyStatsToDom() {
        applyRaf = 0;
        if (!isEnabled() || !currentStats) return false;
        if (currentStats.videoId !== currentVideoId) return false;

        var displayCount = Math.max(0, (currentStats.dislikes || 0) + userDelta);
        var formatted = formatCompactCount(displayCount);

        var applied = isShortsRoute() ? applyToShorts(formatted) : applyToWatch(formatted);
        if (applied) {
            stopObserver();
        }
        return applied;
    }

    function scheduleDomApply() {
        if (applyThrottleTimer !== null || applyRaf) return;
        applyThrottleTimer = setTimeout(function() {
            applyThrottleTimer = null;
            if (typeof window.requestAnimationFrame === 'function') {
                applyRaf = window.requestAnimationFrame(applyStatsToDom);
            } else {
                applyStatsToDom();
            }
        }, 150);
    }

    function startBoundedObserver() {
        if (!isEnabled() || !currentStats || domObserver || !window.MutationObserver) return;
        var root = document.querySelector('ytm-watch, #app, ytm-app') || document.body || document.documentElement;
        if (!root) return;

        domObserver = new MutationObserver(function() {
            scheduleDomApply();
        });
        domObserver.observe(root, { childList: true, subtree: true });
        observerTimeout = setTimeout(stopObserver, 8000);
    }

    function requestVotesForCurrentVideo(force) {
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
            sent = core.bridge.fetchDislikeCount(vid);
        } else if (window.AndroidBridge && typeof window.AndroidBridge.fetchDislikeCount === 'function') {
            try {
                window.AndroidBridge.fetchDislikeCount(vid);
                sent = true;
            } catch (e) {}
        }
        if (!sent) {
            requestedVideoId = '';
        }
    }

    function onVotes(videoId, statsObj) {
        if (!videoId || videoId !== currentVideoId) return;

        // Native passes null on network/API failure so JS unlocks retry instead of staying permanently stuck
        if (!statsObj || typeof statsObj !== 'object') {
            if (requestedVideoId === videoId) {
                requestedVideoId = '';
            }
            return;
        }

        if (!isEnabled()) return;

        var dislikes = Number(statsObj.dislikes);
        if (!isFinite(dislikes) || dislikes < 0) {
            if (requestedVideoId === videoId) {
                requestedVideoId = '';
            }
            return;
        }

        currentStats = {
            videoId: videoId,
            likes: Math.max(0, Number(statsObj.likes) || 0),
            dislikes: dislikes
        };
        userDelta = 0;

        if (!applyStatsToDom()) {
            startBoundedObserver();
        }
    }

    core.onSettingsChange(function() {
        if (!isEnabled()) {
            stopObserver();
            removeAllInjections();
        } else if (currentStats && currentStats.videoId === currentVideoId) {
            if (!applyStatsToDom()) {
                startBoundedObserver();
            }
        } else {
            requestVotesForCurrentVideo(true);
        }
    });

    ['loadedmetadata', 'playing'].forEach(function(evt) {
        document.addEventListener(evt, function(e) {
            if (e.target && e.target.tagName === 'VIDEO' && !isBrowseNonMediaRoute()) {
                requestVotesForCurrentVideo(false);
            }
        }, true);
    });

    window.addEventListener('yt-navigate-start', function() {
        resetForVideoChange('');
    }, true);

    window.addEventListener('yt-navigate-finish', function() {
        clearNavRetryTimers();
        requestVotesForCurrentVideo(false);
        if (!isBrowseNonMediaRoute()) {
            navRetryTimers.push(setTimeout(function() {
                if (currentStats && currentStats.videoId === currentVideoId) {
                    applyStatsToDom();
                }
            }, 400));
            navRetryTimers.push(setTimeout(function() {
                if (currentStats && currentStats.videoId === currentVideoId && !document.querySelector('[data-lt-ryd-count="1"]')) {
                    applyStatsToDom();
                }
            }, 1200));
        }
    }, true);

    window.addEventListener('popstate', function() {
        requestVotesForCurrentVideo(false);
    }, true);

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', function() {
            requestVotesForCurrentVideo(false);
        }, { once: true });
    } else {
        requestVotesForCurrentVideo(false);
    }

    window.__liteTubeRyd = {
        onVotes: onVotes,
        refresh: function() { requestVotesForCurrentVideo(true); }
    };
})();
