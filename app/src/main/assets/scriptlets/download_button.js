(function() {
    'use strict';

    if (window.__liteTubeDownloadBtn) return;

    var core = window.__liteTube;
    if (!core) return;

    var BTN_ID = '__lt_download_btn';
    var SHORTS_BTN_ID = '__lt_shorts_download_btn';
    var domObserver = null;
    var observerTimer = null;
    var injectRaf = 0;

    function isShortsRoute() {
        return window.location.pathname.indexOf('/shorts/') !== -1;
    }

    function isWatchRoute() {
        return window.location.pathname.indexOf('/watch') === 0 || !window.__liteTubeIsBrowse;
    }

    function triggerNativeDownload() {
        if (!window.AndroidBridge || typeof window.AndroidBridge.requestDownload !== 'function') return;
        var meta = core.extractMetadata();
        var videoId = meta && meta.videoId ? meta.videoId : core.extractVideoId();
        if (!videoId) return;
        try {
            window.AndroidBridge.requestDownload(
                String(videoId),
                String((meta && meta.title) || ''),
                String((meta && meta.channel) || '')
            );
        } catch (e) {}
    }

    function isLightTheme() {
        try {
            var bg = window.getComputedStyle(document.body || document.documentElement).backgroundColor || '';
            var m = bg.match(/rgba?\((\d+),\s*(\d+),\s*(\d+)/);
            if (m) {
                var lum = (Number(m[1]) * 299 + Number(m[2]) * 587 + Number(m[3]) * 114) / 1000;
                return lum > 160;
            }
        } catch (e) {}
        return false;
    }

    function createDownloadSvg(sizePx, fillColor) {
        var ns = 'http://www.w3.org/2000/svg';
        var svg = document.createElementNS(ns, 'svg');
        svg.setAttribute('viewBox', '0 0 24 24');
        svg.setAttribute('width', String(sizePx));
        svg.setAttribute('height', String(sizePx));
        svg.style.cssText = 'fill:' + fillColor + ';flex-shrink:0;display:block;';
        var path = document.createElementNS(ns, 'path');
        path.setAttribute('d', 'M17 18v1H6v-1h11zm-.5-6.6-.7-.7-3.8 3.7V4h-1v10.4l-3.8-3.8-.7.7 5 5 5-4.9z');
        svg.appendChild(path);
        return svg;
    }

    function isVisibleElement(el) {
        if (!el || !el.isConnected) return false;
        if (el.closest && el.closest('[hidden]')) return false;
        try {
            var cs = window.getComputedStyle(el);
            if (cs && (cs.display === 'none' || cs.visibility === 'hidden')) return false;
            var r = el.getBoundingClientRect();
            return r.width > 0 && r.height > 0;
        } catch (e) {
            return el.offsetWidth > 0 && el.offsetHeight > 0;
        }
    }

    function isNativeDownloadElement(el) {
        if (!el || !el.closest) return false;
        if (el.closest('#' + BTN_ID) || el.closest('.' + SHORTS_BTN_ID)) return false;

        var renderer = el.closest('ytm-download-button-renderer, ytm-menu-service-item-download-renderer');
        if (renderer) return true;

        var btn = el.closest('button, [role="button"]');
        if (!btn) return false;
        if (!btn.closest(
            '.ytCompactifyVideoActionBarViewModelActionButtons, ' +
            'ytm-slim-video-action-bar-renderer, .slim-video-action-bar-actions, ' +
            'ytm-slim-video-metadata-section-renderer, reel-action-bar-view-model'
        )) {
            return false;
        }

        var label = ((btn.getAttribute('aria-label') || '') + ' ' + (btn.textContent || '')).trim().toLowerCase();
        if (!label) return false;
        return label.indexOf('tải xuống') !== -1 ||
            label.indexOf('download') !== -1 ||
            label.indexOf('ngoại tuyến') !== -1;
    }

    function findTargetWatchActionBar() {
        var compactBars = document.querySelectorAll('.ytCompactifyVideoActionBarViewModelActionButtons');
        for (var i = 0; i < compactBars.length; i++) {
            if (isVisibleElement(compactBars[i])) {
                return { bar: compactBars[i], isCompact: true };
            }
        }
        var legacyBars = document.querySelectorAll(
            'ytm-slim-video-action-bar-renderer .slim-video-action-bar-actions, ytm-slim-video-action-bar-renderer'
        );
        for (var j = 0; j < legacyBars.length; j++) {
            if (isVisibleElement(legacyBars[j])) {
                return { bar: legacyBars[j], isCompact: false };
            }
        }
        return null;
    }

    function findLikeDirectChild(bar) {
        if (!bar) return null;
        var likeNode = bar.querySelector(
            'segmented-like-dislike-button-view-model, ytm-segmented-like-dislike-button-renderer, like-button-view-model, dislike-button-view-model'
        );
        if (!likeNode) return null;
        var cur = likeNode;
        while (cur && cur.parentNode && cur.parentNode !== bar) {
            cur = cur.parentNode;
        }
        return (cur && cur.parentNode === bar) ? cur : null;
    }

    function containerHasGap(bar) {
        try {
            var cs = window.getComputedStyle(bar);
            if (!cs) return false;
            var colGap = parseFloat(cs.columnGap || cs.gap || '0');
            return isFinite(colGap) && colGap > 0;
        } catch (e) {
            return false;
        }
    }

    function hideDuplicateNativeDownloadInBar(bar) {
        try {
            var nativeDl = bar.querySelectorAll('ytm-download-button-renderer');
            for (var i = 0; i < nativeDl.length; i++) {
                nativeDl[i].style.display = 'none';
            }
        } catch (e) {}
    }

    function injectWatchDownloadButton() {
        var target = findTargetWatchActionBar();
        if (!target || !target.bar) return false;
        var bar = target.bar;

        var existing = document.getElementById(BTN_ID);
        if (existing && existing.parentNode === bar && isVisibleElement(existing)) {
            return true;
        }

        var light = isLightTheme();
        var fg = light ? '#0f0f0f' : '#f1f1f1';
        var bg = light ? 'rgba(0,0,0,0.06)' : 'rgba(255,255,255,0.10)';
        var hasGap = containerHasGap(bar);
        var marginRule = hasGap ? 'margin:0;' : 'margin:0 0 0 8px;';

        var btn = existing;
        if (!btn) {
            btn = document.createElement('button');
            btn.id = BTN_ID;
            btn.type = 'button';
            btn.setAttribute('aria-label', 'Tải video xuống');
            btn.setAttribute('title', 'Tải xuống');
            btn.appendChild(createDownloadSvg(20, fg));
            btn.addEventListener('click', function(e) {
                e.preventDefault();
                e.stopPropagation();
                triggerNativeDownload();
            }, false);
        }

        // Icon-only compact circular button matching YouTube Mobile action bar height (36px)
        btn.style.cssText =
            'display:inline-flex;align-items:center;justify-content:center;' +
            'width:36px;height:36px;min-width:36px;padding:0;' + marginRule +
            'border:none;border-radius:50%;' +
            'background:' + bg + ';color:' + fg + ';' +
            'flex-shrink:0;cursor:pointer;' +
            'box-sizing:border-box;-webkit-tap-highlight-color:transparent;';

        hideDuplicateNativeDownloadInBar(bar);

        var likeChild = findLikeDirectChild(bar);
        if (likeChild) {
            if (likeChild.nextSibling) {
                bar.insertBefore(btn, likeChild.nextSibling);
            } else {
                bar.appendChild(btn);
            }
        } else {
            bar.appendChild(btn);
        }

        // If we mounted into a fallback container before compact bar rendered, keep watching briefly
        return target.isCompact;
    }

    function findActiveShortsReel() {
        var active = document.querySelector(
            'ytm-reel-video-renderer[is-active], .reel-video-in-sequence[is-active]'
        );
        if (active) return active;
        var reels = document.querySelectorAll('ytm-reel-video-renderer, .reel-video-in-sequence');
        var midY = (window.innerHeight || 640) / 2;
        for (var i = 0; i < reels.length; i++) {
            var r = reels[i].getBoundingClientRect();
            if (r.height > 100 && r.top <= midY && r.bottom >= midY) return reels[i];
        }
        return null;
    }

    function injectShortsDownloadButton() {
        var reel = findActiveShortsReel();
        if (!reel) return false;

        var actionBar = reel.querySelector(
            'reel-action-bar-view-model, .reel-player-overlay-actions, ytm-reel-player-overlay-renderer .button-container'
        );
        if (!actionBar) return false;
        if (actionBar.querySelector('.' + SHORTS_BTN_ID)) return true;

        var wrapper = document.createElement('div');
        wrapper.className = SHORTS_BTN_ID;
        wrapper.style.cssText =
            'display:flex;flex-direction:column;align-items:center;' +
            'margin-top:12px;cursor:pointer;pointer-events:auto;';

        var circle = document.createElement('button');
        circle.type = 'button';
        circle.setAttribute('aria-label', 'Tải video Shorts xuống');
        circle.style.cssText =
            'width:48px;height:48px;border-radius:50%;border:none;' +
            'background:rgba(0,0,0,0.45);color:#fff;' +
            'display:flex;align-items:center;justify-content:center;' +
            'cursor:pointer;padding:0;-webkit-tap-highlight-color:transparent;';
        circle.appendChild(createDownloadSvg(24, '#ffffff'));

        wrapper.appendChild(circle);

        wrapper.addEventListener('click', function(e) {
            e.preventDefault();
            e.stopPropagation();
            triggerNativeDownload();
        }, false);

        actionBar.appendChild(wrapper);
        return true;
    }

    function stopObserver() {
        if (domObserver) {
            domObserver.disconnect();
            domObserver = null;
        }
        if (observerTimer !== null) {
            clearTimeout(observerTimer);
            observerTimer = null;
        }
    }

    function tryInject() {
        injectRaf = 0;
        var vid = core.extractVideoId();
        if (!vid) return false;

        var ok = false;
        if (isShortsRoute()) {
            ok = injectShortsDownloadButton();
        } else if (isWatchRoute()) {
            ok = injectWatchDownloadButton();
        }
        if (ok) stopObserver();
        return ok;
    }

    function scheduleInject() {
        if (injectRaf) return;
        if (typeof window.requestAnimationFrame === 'function') {
            injectRaf = window.requestAnimationFrame(tryInject);
        } else {
            tryInject();
        }
    }

    function ensureButtonMounted() {
        if (tryInject()) return;
        if (domObserver || !window.MutationObserver) return;
        var root = document.body || document.documentElement;
        if (!root) return;
        domObserver = new MutationObserver(function() {
            scheduleInject();
        });
        domObserver.observe(root, { childList: true, subtree: true });
        observerTimer = setTimeout(stopObserver, 10000);
    }

    // Intercept clicks on YouTube's built-in "Download / Tải xuống" button to open LiteTube downloader
    document.addEventListener('click', function(e) {
        try {
            if (isNativeDownloadElement(e.target)) {
                e.preventDefault();
                e.stopPropagation();
                e.stopImmediatePropagation();
                triggerNativeDownload();
            }
        } catch (err) {}
    }, true);

    ['loadedmetadata', 'playing'].forEach(function(evt) {
        document.addEventListener(evt, function(e) {
            if (e.target && e.target.tagName === 'VIDEO') {
                ensureButtonMounted();
            }
        }, true);
    });

    window.addEventListener('yt-navigate-finish', function() {
        stopObserver();
        setTimeout(ensureButtonMounted, 200);
    }, true);

    window.addEventListener('popstate', function() {
        stopObserver();
        setTimeout(ensureButtonMounted, 200);
    }, true);

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', ensureButtonMounted, { once: true });
    } else {
        ensureButtonMounted();
    }

    window.__liteTubeDownloadBtn = {
        trigger: triggerNativeDownload,
        ensureMounted: ensureButtonMounted
    };
})();
