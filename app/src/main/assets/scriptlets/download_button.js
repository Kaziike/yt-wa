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

    function isNativeDownloadElement(el) {
        if (!el || !el.closest) return false;
        if (el.closest('#' + BTN_ID) || el.closest('#' + SHORTS_BTN_ID)) return false;

        var renderer = el.closest('ytm-download-button-renderer, ytm-menu-service-item-download-renderer');
        if (renderer) return true;

        var btn = el.closest('button, [role="button"]');
        if (!btn) return false;
        if (!btn.closest('ytm-slim-video-action-bar-renderer, .slim-video-action-bar-actions, ytm-slim-video-metadata-section-renderer, reel-action-bar-view-model')) {
            return false;
        }

        var label = ((btn.getAttribute('aria-label') || '') + ' ' + (btn.textContent || '')).trim().toLowerCase();
        if (!label) return false;
        return label.indexOf('tải xuống') !== -1 ||
            label.indexOf('download') !== -1 ||
            label.indexOf('ngoại tuyến') !== -1;
    }

    function hasVisibleNativeDownloadButton(actionBar) {
        if (!actionBar) return false;
        var nativeRenderer = actionBar.querySelector('ytm-download-button-renderer');
        if (nativeRenderer && nativeRenderer.offsetWidth > 0 && nativeRenderer.offsetHeight > 0) {
            return true;
        }
        var buttons = actionBar.querySelectorAll('button');
        for (var i = 0; i < buttons.length; i++) {
            var b = buttons[i];
            if (b.id === BTN_ID) continue;
            if (b.offsetWidth <= 0 && b.offsetHeight <= 0) continue;
            var lbl = ((b.getAttribute('aria-label') || '') + ' ' + (b.textContent || '')).toLowerCase();
            if (lbl.indexOf('tải xuống') !== -1 || lbl.indexOf('download') !== -1) {
                return true;
            }
        }
        return false;
    }

    function injectWatchDownloadButton() {
        var bar = document.querySelector(
            'ytm-slim-video-action-bar-renderer .slim-video-action-bar-actions, ytm-slim-video-action-bar-renderer'
        );
        if (!bar) return false;

        if (document.getElementById(BTN_ID)) return true;
        if (hasVisibleNativeDownloadButton(bar)) return true;

        var light = isLightTheme();
        var fg = light ? '#0f0f0f' : '#f1f1f1';
        var bg = light ? 'rgba(0,0,0,0.06)' : 'rgba(255,255,255,0.10)';

        var btn = document.createElement('button');
        btn.id = BTN_ID;
        btn.type = 'button';
        btn.setAttribute('aria-label', 'Tải video xuống');
        btn.style.cssText =
            'display:inline-flex;align-items:center;justify-content:center;gap:6px;' +
            'height:36px;padding:0 14px;margin:0 0 0 8px;border:none;border-radius:18px;' +
            'background:' + bg + ';color:' + fg + ';' +
            'font-family:Roboto,Arial,sans-serif;font-size:13px;font-weight:500;' +
            'line-height:36px;white-space:nowrap;flex-shrink:0;cursor:pointer;' +
            'box-sizing:border-box;-webkit-tap-highlight-color:transparent;';

        btn.appendChild(createDownloadSvg(20, fg));

        var txt = document.createElement('span');
        txt.textContent = 'Tải xuống';
        btn.appendChild(txt);

        btn.addEventListener('click', function(e) {
            e.preventDefault();
            e.stopPropagation();
            triggerNativeDownload();
        }, false);

        var likeBlock = bar.querySelector(
            'segmented-like-dislike-button-view-model, ytm-segmented-like-dislike-button-renderer'
        );
        if (likeBlock && likeBlock.parentNode === bar) {
            if (likeBlock.nextSibling) {
                bar.insertBefore(btn, likeBlock.nextSibling);
            } else {
                bar.appendChild(btn);
            }
        } else {
            bar.appendChild(btn);
        }
        return true;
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

        var label = document.createElement('span');
        label.style.cssText =
            'margin-top:4px;font-size:12px;font-weight:500;color:#fff;' +
            'text-shadow:0 1px 2px rgba(0,0,0,0.65);font-family:Roboto,Arial,sans-serif;';
        label.textContent = 'Tải';

        wrapper.appendChild(circle);
        wrapper.appendChild(label);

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
