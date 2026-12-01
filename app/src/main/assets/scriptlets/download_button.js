(function() {
    'use strict';

    if (window.__liteTubeDownloadBtn) return;

    var core = window.__liteTube;
    if (!core) return;

    var MENU_ITEM_ID = '__lt_menu_download_item';
    var SHORTS_BTN_ID = '__lt_shorts_download_btn';

    var actionBarMenuUntil = 0;
    var heuristicMenuUntil = 0;
    var menuObserver = null;
    var menuObserverTimer = null;
    var menuInjectRaf = 0;

    var shortsObserver = null;
    var shortsObserverTimer = null;
    var shortsInjectRaf = 0;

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

    function isLightTheme(refEl) {
        try {
            var target = refEl || document.body || document.documentElement;
            var bg = window.getComputedStyle(target).backgroundColor || '';
            var m = bg.match(/rgba?\((\d+),\s*(\d+),\s*(\d+)(?:,\s*([\d.]+))?/);
            if (m && (m[4] === undefined || Number(m[4]) > 0.1)) {
                var lum = (Number(m[1]) * 299 + Number(m[2]) * 587 + Number(m[3]) * 114) / 1000;
                return lum > 160;
            }
            if (refEl && refEl !== document.body) {
                return isLightTheme(document.body);
            }
        } catch (e) {}
        return false;
    }

    function isVisibleElement(el) {
        if (!el || !el.isConnected) return false;
        if (el.closest && el.closest('[hidden], [aria-hidden="true"]')) return false;
        try {
            var cs = window.getComputedStyle(el);
            if (cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.opacity === '0')) {
                return false;
            }
            var r = el.getBoundingClientRect();
            return r.width > 0 && r.height > 0;
        } catch (e) {
            return el.offsetWidth > 0 && el.offsetHeight > 0;
        }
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

    function dismissYouTubeSheet() {
        try {
            var openDialog = document.querySelector('dialog[open]');
            if (openDialog && typeof openDialog.close === 'function') {
                openDialog.close();
            }
        } catch (e) {}

        try {
            var backdrop = document.querySelector(
                '.ytSpecBottomSheetLayoutScrim, [class*="BottomSheetLayoutScrim"], ' +
                '.bottom-sheet-overlay, c3-overlay, .modal-overlay, ' +
                '[class*="scrim" i], [class*="backdrop" i], ' +
                'ytm-bottom-sheet-renderer button[aria-label*="Đóng" i], ' +
                'ytm-bottom-sheet-renderer button[aria-label*="Close" i]'
            );
            if (backdrop && typeof backdrop.click === 'function') {
                backdrop.click();
            }
        } catch (e2) {}

        try {
            document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', keyCode: 27, bubbles: true }));
        } catch (e3) {}
    }

    function isWatchActionBarOverflowTrigger(el) {
        if (!el || !el.closest) return false;
        var btn = el.closest('button, [role="button"], button-view-model');
        if (!btn) return false;

        // Ignore Like / Dislike / Subscribe buttons
        if (btn.closest(
            'like-button-view-model, dislike-button-view-model, ' +
            'segmented-like-dislike-button-view-model, ytm-segmented-like-dislike-button-renderer, ' +
            'ytm-subscribe-button-renderer, .ytCompactifyVideoActionBarViewModelChannelBarContainer'
        )) {
            return false;
        }

        // Exclude recommended video cards and comments
        if (btn.closest(
            'ytm-compact-video-renderer, ytm-video-with-context-renderer, ' +
            'ytm-rich-item-renderer, ytm-comment-thread-renderer, ytm-comment-renderer, ' +
            'ytm-engagement-panel'
        )) {
            return false;
        }

        var actionBar = btn.closest(
            '.ytCompactifyVideoActionBarViewModelActionButtons, ' +
            '.ytCompactifyVideoActionBarViewModelHost, ' +
            'yt-compactify-video-action-bar-view-model, ' +
            'ytm-slim-video-action-bar-renderer, ' +
            '.slim-video-action-bar-actions, ' +
            'ytm-slim-video-metadata-section-renderer'
        );
        if (!actionBar) return false;

        var label = ((btn.getAttribute('aria-label') || '') + ' ' + (btn.textContent || '')).trim().toLowerCase();
        if (label.indexOf('thao tác khác') !== -1 ||
            label.indexOf('tác vụ khác') !== -1 ||
            label.indexOf('tùy chọn khác') !== -1 ||
            label.indexOf('tùy chọn') !== -1 ||
            label.indexOf('xem thêm') !== -1 ||
            label === 'thêm' ||
            label.indexOf('more actions') !== -1 ||
            label.indexOf('more') !== -1 ||
            label.indexOf('overflow') !== -1 ||
            label.indexOf('menu') !== -1 ||
            label === '...') {
            return true;
        }

        // Fallback: last visible button in the compact action buttons row is the '...' button
        var compactButtons = actionBar.classList && actionBar.classList.contains('ytCompactifyVideoActionBarViewModelActionButtons')
            ? actionBar
            : actionBar.querySelector('.ytCompactifyVideoActionBarViewModelActionButtons');
        if (compactButtons) {
            var allBtns = compactButtons.querySelectorAll('button, [role="button"]');
            var lastVisible = null;
            for (var i = 0; i < allBtns.length; i++) {
                if (isVisibleElement(allBtns[i])) lastVisible = allBtns[i];
            }
            if (lastVisible && (lastVisible === btn || lastVisible.contains(btn))) {
                return true;
            }
        }
        return false;
    }

    function isNativeDownloadElement(el) {
        if (!el || !el.closest) return false;
        if (el.closest('#' + MENU_ITEM_ID) || el.closest('.' + SHORTS_BTN_ID)) return false;

        var renderer = el.closest('ytm-download-button-renderer, ytm-menu-service-item-download-renderer');
        if (renderer) return true;

        var btn = el.closest('button, [role="button"], [role="menuitem"], yt-list-item-view-model, ytm-menu-service-item-renderer, ytm-menu-item');
        if (!btn) return false;

        var inActionOrSheet = btn.closest(
            '.ytSpecBottomSheetLayoutContentWrapper, [class*="BottomSheetLayoutContentWrapper"], ' +
            '.ytCompactifyVideoActionBarViewModelActionButtons, ' +
            'ytm-slim-video-action-bar-renderer, .slim-video-action-bar-actions, ' +
            'ytm-slim-video-metadata-section-renderer, reel-action-bar-view-model, ' +
            'ytm-bottom-sheet-renderer, bottom-sheet-container, yt-sheet-view-model, ' +
            'yt-list-view-model, tp-yt-iron-dropdown, dialog, [role="dialog"], [role="menu"]'
        );
        if (!inActionOrSheet) return false;

        var label = ((btn.getAttribute('aria-label') || '') + ' ' + (btn.textContent || '')).trim().toLowerCase();
        if (!label) return false;
        return label.indexOf('tải xuống') !== -1 ||
            label.indexOf('download') !== -1 ||
            label.indexOf('ngoại tuyến') !== -1;
    }

    function looksLikeWatchOverflowSheet(container) {
        if (!container) return false;
        var text = (container.textContent || '').toLowerCase();
        if (!text) return false;

        // Exclude video player settings sheet & recommended video item sheets
        if (text.indexOf('chất lượng') !== -1 ||
            text.indexOf('quality') !== -1 ||
            text.indexOf('tốc độ phát') !== -1 ||
            text.indexOf('playback speed') !== -1 ||
            text.indexOf('không quan tâm') !== -1 ||
            text.indexOf('not interested') !== -1 ||
            text.indexOf('không đề xuất kênh') !== -1 ||
            text.indexOf('don\'t recommend channel') !== -1) {
            return false;
        }

        var hasSave = text.indexOf('lưu') !== -1 || text.indexOf('save') !== -1;
        var hasReport = text.indexOf('báo vi phạm') !== -1 || text.indexOf('report') !== -1;
        return hasSave && hasReport;
    }

    function resolveListInsideSheet(root) {
        if (!root) return null;
        var itemSelectors = [
            'yt-list-item-view-model',
            'ytm-menu-service-item-renderer',
            'ytm-menu-navigation-item-renderer',
            'ytm-menu-item',
            '.bottom-sheet-media-menu-item',
            '[role="menuitem"]',
            'button.menu-item-button',
            'yt-list-view-model > *'
        ];
        for (var s = 0; s < itemSelectors.length; s++) {
            var items = root.querySelectorAll(itemSelectors[s]);
            for (var k = 0; k < items.length; k++) {
                var item = items[k];
                if (item.id === MENU_ITEM_ID) continue;
                if (isVisibleElement(item) && item.parentNode && isVisibleElement(item.parentNode)) {
                    return item.parentNode;
                }
            }
        }

        var listEl = root.querySelector(
            'yt-list-view-model, .menu-content, [role="menu"], [role="list"]'
        );
        if (listEl && isVisibleElement(listEl)) {
            return listEl;
        }

        return root;
    }

    function findOpenBottomSheetListContainer(strictTrigger) {
        var sheetRoots = document.querySelectorAll(
            '.ytSpecBottomSheetLayoutContentWrapper, [class*="BottomSheetLayoutContentWrapper"], ' +
            'bottom-sheet-container, .bottom-sheet-container, .bottom-sheet-layout, ' +
            'ytm-bottom-sheet-renderer, yt-sheet-view-model, ' +
            'tp-yt-iron-dropdown[opened], dialog[open], [role="dialog"], [role="menu"]'
        );

        // Iterate from newest (last in DOM) to oldest so the active top-most bottom sheet wins
        for (var i = sheetRoots.length - 1; i >= 0; i--) {
            var root = sheetRoots[i];
            if (!isVisibleElement(root)) continue;
            if (root.closest && root.closest('ytm-engagement-panel')) continue;

            // When using fallback heuristic mode (tap wasn't explicitly matched on action bar),
            // require the sheet content to match the Watch '...' menu (Save + Report)
            if (!strictTrigger && !looksLikeWatchOverflowSheet(root)) {
                continue;
            }

            var list = resolveListInsideSheet(root);
            if (list && isVisibleElement(list)) {
                return { list: list, sheetRoot: root };
            }
        }
        return null;
    }

    function hasVisibleNativeDownloadInSheet(list) {
        if (!list) return false;
        var items = list.querySelectorAll(
            'yt-list-item-view-model, ytm-menu-service-item-renderer, ytm-menu-service-item-download-renderer, ' +
            'ytm-menu-item, .bottom-sheet-media-menu-item, button, [role="menuitem"], [role="button"]'
        );
        for (var i = 0; i < items.length; i++) {
            var it = items[i];
            if (it.id === MENU_ITEM_ID || !isVisibleElement(it)) continue;
            var txt = ((it.getAttribute('aria-label') || '') + ' ' + (it.textContent || '')).toLowerCase();
            if (txt.indexOf('tải xuống') !== -1 || txt.indexOf('download') !== -1 || txt.indexOf('ngoại tuyến') !== -1) {
                return true;
            }
        }
        return false;
    }

    function stopMenuObserver() {
        if (menuObserver) {
            menuObserver.disconnect();
            menuObserver = null;
        }
        if (menuObserverTimer !== null) {
            clearTimeout(menuObserverTimer);
            menuObserverTimer = null;
        }
    }

    function injectDownloadMenuItem() {
        menuInjectRaf = 0;
        var now = Date.now();
        var strictActive = now <= actionBarMenuUntil;
        var heuristicActive = now <= heuristicMenuUntil;

        if (!strictActive && !heuristicActive) {
            stopMenuObserver();
            return false;
        }
        if (!core.extractVideoId()) return false;

        var target = findOpenBottomSheetListContainer(strictActive);
        if (!target || !target.list) return false;

        var list = target.list;
        var existing = document.getElementById(MENU_ITEM_ID);
        if (existing && existing.parentNode === list && isVisibleElement(existing)) {
            stopMenuObserver();
            return true;
        }

        // If YouTube's sheet already has a native Download item, our click interceptor handles it
        if (hasVisibleNativeDownloadInSheet(list)) {
            stopMenuObserver();
            return true;
        }

        var light = isLightTheme(target.sheetRoot);
        var fg = light ? '#0f0f0f' : '#f1f1f1';

        var row = existing;
        if (!row) {
            row = document.createElement('div');
            row.id = MENU_ITEM_ID;
            row.setAttribute('role', 'menuitem');
            row.setAttribute('tabindex', '0');
            row.setAttribute('aria-label', 'Tải xuống');

            var iconWrap = document.createElement('span');
            iconWrap.style.cssText =
                'display:inline-flex;align-items:center;justify-content:center;' +
                'width:24px;height:24px;margin-right:16px;flex-shrink:0;';
            iconWrap.appendChild(createDownloadSvg(24, fg));

            var label = document.createElement('span');
            label.style.cssText =
                'font-family:Roboto,Arial,sans-serif;font-size:15px;font-weight:500;' +
                'line-height:20px;color:' + fg + ';white-space:nowrap;overflow:hidden;text-overflow:ellipsis;';
            label.textContent = 'Tải xuống';

            row.appendChild(iconWrap);
            row.appendChild(label);

            row.addEventListener('click', function(ev) {
                ev.preventDefault();
                ev.stopPropagation();
                ev.stopImmediatePropagation();
                dismissYouTubeSheet();
                triggerNativeDownload();
            }, false);
        }

        row.style.cssText =
            'display:flex;align-items:center;width:100%;min-height:48px;' +
            'padding:12px 16px;box-sizing:border-box;cursor:pointer;' +
            'background:transparent;color:' + fg + ';' +
            '-webkit-tap-highlight-color:rgba(255,255,255,0.12);user-select:none;';

        if (list.firstChild) {
            list.insertBefore(row, list.firstChild);
        } else {
            list.appendChild(row);
        }

        stopMenuObserver();
        return true;
    }

    function scheduleMenuInject() {
        if (menuInjectRaf) return;
        if (typeof window.requestAnimationFrame === 'function') {
            menuInjectRaf = window.requestAnimationFrame(injectDownloadMenuItem);
        } else {
            injectDownloadMenuItem();
        }
    }

    function armOverflowMenuInjection(strict) {
        if (!isWatchRoute() || !core.extractVideoId()) return;
        var until = Date.now() + 3500;
        if (strict) {
            actionBarMenuUntil = Math.max(actionBarMenuUntil, until);
        } else {
            heuristicMenuUntil = Math.max(heuristicMenuUntil, until);
        }

        setTimeout(injectDownloadMenuItem, 60);
        setTimeout(injectDownloadMenuItem, 220);
        setTimeout(injectDownloadMenuItem, 500);

        if (!menuObserver && window.MutationObserver) {
            var root = document.body || document.documentElement;
            if (root) {
                menuObserver = new MutationObserver(function() {
                    scheduleMenuInject();
                });
                menuObserver.observe(root, {
                    childList: true,
                    subtree: true,
                    attributes: true,
                    attributeFilter: ['open', 'opened', 'hidden', 'class', 'style']
                });
                menuObserverTimer = setTimeout(stopMenuObserver, 3500);
            }
        }
    }

    // --- Shorts download button (for /shorts/ routes) ---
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

    function stopShortsObserver() {
        if (shortsObserver) {
            shortsObserver.disconnect();
            shortsObserver = null;
        }
        if (shortsObserverTimer !== null) {
            clearTimeout(shortsObserverTimer);
            shortsObserverTimer = null;
        }
    }

    function injectShortsDownloadButton() {
        shortsInjectRaf = 0;
        if (!isShortsRoute() || !core.extractVideoId()) return false;

        var reel = findActiveShortsReel();
        if (!reel) return false;

        var actionBar = reel.querySelector(
            'reel-action-bar-view-model, .reel-player-overlay-actions, ytm-reel-player-overlay-renderer .button-container'
        );
        if (!actionBar) return false;
        if (actionBar.querySelector('.' + SHORTS_BTN_ID)) {
            stopShortsObserver();
            return true;
        }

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
        stopShortsObserver();
        return true;
    }

    function scheduleShortsInject() {
        if (shortsInjectRaf) return;
        if (typeof window.requestAnimationFrame === 'function') {
            shortsInjectRaf = window.requestAnimationFrame(injectShortsDownloadButton);
        } else {
            injectShortsDownloadButton();
        }
    }

    function ensureShortsButtonMounted() {
        if (!isShortsRoute()) {
            stopShortsObserver();
            return;
        }
        if (injectShortsDownloadButton()) return;
        if (shortsObserver || !window.MutationObserver) return;
        var root = document.body || document.documentElement;
        if (!root) return;
        shortsObserver = new MutationObserver(function() {
            scheduleShortsInject();
        });
        shortsObserver.observe(root, { childList: true, subtree: true });
        shortsObserverTimer = setTimeout(stopShortsObserver, 10000);
    }

    function handleInteractionForOverflowMenu(target) {
        if (!isWatchRoute() || !target || !target.closest) return;
        if (target.closest('#' + MENU_ITEM_ID)) return;

        if (isWatchActionBarOverflowTrigger(target)) {
            armOverflowMenuInjection(true);
            return;
        }

        // Safety net: if user tapped a button outside the video player (in case YouTube changes '...' classes),
        // arm heuristic mode which ONLY injects into sheets matching Watch '...' (Save + Report)
        var btn = target.closest('button, [role="button"], button-view-model');
        if (btn && !btn.closest('#movie_player, .html5-video-player, #player-container-id, .ytSpecBottomSheetLayoutContentWrapper')) {
            armOverflowMenuInjection(false);
        }
    }

    ['pointerdown', 'touchstart'].forEach(function(evt) {
        document.addEventListener(evt, function(e) {
            try {
                handleInteractionForOverflowMenu(e.target);
            } catch (err) {}
        }, true);
    });

    // Intercept clicks on YouTube's built-in "Download / Tải xuống" button (both action bar and '...' menu)
    document.addEventListener('click', function(e) {
        try {
            if (isNativeDownloadElement(e.target)) {
                e.preventDefault();
                e.stopPropagation();
                e.stopImmediatePropagation();
                dismissYouTubeSheet();
                triggerNativeDownload();
                return;
            }
            handleInteractionForOverflowMenu(e.target);
        } catch (err) {}
    }, true);

    ['loadedmetadata', 'playing'].forEach(function(evt) {
        document.addEventListener(evt, function(e) {
            if (e.target && e.target.tagName === 'VIDEO') {
                ensureShortsButtonMounted();
            }
        }, true);
    });

    window.addEventListener('yt-navigate-finish', function() {
        stopShortsObserver();
        setTimeout(ensureShortsButtonMounted, 200);
    }, true);

    window.addEventListener('popstate', function() {
        stopShortsObserver();
        setTimeout(ensureShortsButtonMounted, 200);
    }, true);

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', ensureShortsButtonMounted, { once: true });
    } else {
        ensureShortsButtonMounted();
    }

    window.__liteTubeDownloadBtn = {
        trigger: triggerNativeDownload,
        armOverflowMenu: function() { armOverflowMenuInjection(true); },
        ensureMounted: ensureShortsButtonMounted
    };
})();
