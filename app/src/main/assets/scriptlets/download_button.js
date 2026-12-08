(function() {
    'use strict';

    if (window !== window.top) return;
    if (window.__liteTubeDownloadBtn) return;

    var core = window.__liteTube;
    if (!core) return;

    var WATCH_BTN_ID = '__lt_watch_download_btn';
    var MENU_ITEM_ID = '__lt_menu_download_item';
    var SHORTS_BTN_ID = '__lt_shorts_download_btn';

    var actionBarMenuUntil = 0;
    var heuristicMenuUntil = 0;
    var lastArmAt = 0;
    var menuObserver = null;
    var menuObserverTimer = null;
    var menuRetryTimers = [];
    var menuInjectRaf = 0;

    var watchBarObserver = null;
    var watchBarObserverTimer = null;
    var watchBarThrottleTimer = null;
    var watchBarInjectRaf = 0;
    var watchNavTimers = [];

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
        var meta = core.extractMetadata();
        var videoId = meta && meta.videoId ? meta.videoId : core.extractVideoId();
        if (!videoId) return;
        if (core.bridge) {
            core.bridge.requestDownload(
                String(videoId),
                String((meta && meta.title) || ''),
                String((meta && meta.channel) || '')
            );
            return;
        }
        if (window.AndroidBridge && typeof window.AndroidBridge.requestDownload === 'function') {
            try {
                window.AndroidBridge.requestDownload(
                    String(videoId),
                    String((meta && meta.title) || ''),
                    String((meta && meta.channel) || '')
                );
            } catch (e) {}
        }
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

    function createWatchOutlineDownloadSvg(sizePx) {
        var ns = 'http://www.w3.org/2000/svg';
        var svg = document.createElementNS(ns, 'svg');
        svg.setAttribute('viewBox', '0 0 24 24');
        svg.setAttribute('width', String(sizePx));
        svg.setAttribute('height', String(sizePx));
        svg.setAttribute('fill', 'none');
        svg.setAttribute('aria-hidden', 'true');
        svg.style.cssText = 'display:block;flex-shrink:0;pointer-events:none;';

        var path = document.createElementNS(ns, 'path');
        path.setAttribute('d', 'M12 4v11.5M7.5 11.5 12 16l4.5-4.5M5.5 19.5h13');
        path.setAttribute('stroke', 'currentColor');
        path.setAttribute('stroke-width', '1.85');
        path.setAttribute('stroke-linecap', 'round');
        path.setAttribute('stroke-linejoin', 'round');
        path.setAttribute('fill', 'none');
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
                '.ytSpecBottomSheetLayoutScrim, .bottom-sheet-overlay, c3-overlay, .modal-overlay, ' +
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

    var WATCH_ACTION_BAR_SELECTOR =
        '.ytCompactifyVideoActionBarViewModelActionButtons, ' +
        '.ytCompactifyVideoActionBarViewModelHost, ' +
        'yt-compactify-video-action-bar-view-model, ' +
        'ytm-slim-video-action-bar-renderer, ' +
        '.slim-video-action-bar-actions, ' +
        'ytm-slim-video-metadata-section-renderer';

    var IGNORED_ACTION_ANCESTOR_SELECTOR =
        'like-button-view-model, dislike-button-view-model, ' +
        'segmented-like-dislike-button-view-model, ytm-segmented-like-dislike-button-renderer, ' +
        'ytm-subscribe-button-renderer, .ytCompactifyVideoActionBarViewModelChannelBarContainer';

    function getButtonNormalizedLabel(btn) {
        if (!btn) return '';
        var aria = btn.getAttribute('aria-label') || '';
        if (!aria && btn.parentNode && typeof btn.parentNode.getAttribute === 'function') {
            aria = btn.parentNode.getAttribute('aria-label') || '';
        }
        var title = btn.getAttribute('title') || '';
        var text = btn.textContent || '';
        return (aria + ' ' + title + ' ' + text).replace(/\s+/g, ' ').trim().toLowerCase();
    }

    function isWordMatch(text, word) {
        if (!text || !word) return false;
        if (text === word) return true;
        var idx = text.indexOf(word);
        while (idx !== -1) {
            var before = idx > 0 ? text.charAt(idx - 1) : ' ';
            var after = (idx + word.length < text.length) ? text.charAt(idx + word.length) : ' ';
            var beforeOk = before === ' ' || before === ',' || before === '.' || before === ':' || before === '-' || before === '(';
            var afterOk = after === ' ' || after === ',' || after === '.' || after === ':' || after === '-' || after === ')' || after === '!' || after === '?';
            if (beforeOk && afterOk) return true;
            idx = text.indexOf(word, idx + 1);
        }
        return false;
    }

    function isShareActionButton(btn) {
        if (!btn || !btn.closest) return false;
        if (btn.closest('yt-share-button-view-model, ytm-share-button-renderer')) return true;
        var cls = (btn.className || '') + ' ' + ((btn.parentNode && btn.parentNode.className) || '');
        if (/share[-_]?button|shareButton/i.test(cls)) return true;
        var label = getButtonNormalizedLabel(btn);
        if (!label) return false;
        return label.indexOf('chia sẻ') !== -1 ||
            label.indexOf('chia se') !== -1 ||
            isWordMatch(label, 'share');
    }

    function isGeminiAskActionButton(btn) {
        if (!btn || !btn.closest) return false;
        if (btn.closest('yt-ask-button-view-model, ytm-ask-button-renderer')) return true;
        var targetId = ((btn.getAttribute('data-target-id') || '') + ' ' + (btn.className || '') + ' ' +
            ((btn.parentNode && btn.parentNode.className) || '')).toLowerCase();
        if (targetId.indexOf('gemini') !== -1 || targetId.indexOf('askbutton') !== -1 ||
            targetId.indexOf('ask-button') !== -1 || targetId.indexOf('sparkle') !== -1) {
            return true;
        }
        var label = getButtonNormalizedLabel(btn);
        if (!label) return false;
        return label.indexOf('gemini') !== -1 ||
            label.indexOf('hỏi về') !== -1 ||
            label.indexOf('ask about') !== -1 ||
            label.indexOf('trợ lý') !== -1 ||
            isWordMatch(label, 'hỏi') ||
            isWordMatch(label, 'ask');
    }

    function isOverflowLabel(label) {
        if (!label) return false;
        return label.indexOf('thao tác khác') !== -1 ||
            label.indexOf('tác vụ khác') !== -1 ||
            label.indexOf('tùy chọn khác') !== -1 ||
            label.indexOf('tùy chọn') !== -1 ||
            label.indexOf('xem thêm') !== -1 ||
            label === 'thêm' ||
            label.indexOf('more actions') !== -1 ||
            label.indexOf('more') !== -1 ||
            label.indexOf('overflow') !== -1 ||
            label.indexOf('menu') !== -1 ||
            label === '...';
    }

    function isLikeDislikeSubscribeButton(btn) {
        if (!btn || !btn.closest) return false;
        if (btn.closest(IGNORED_ACTION_ANCESTOR_SELECTOR)) return true;
        var label = getButtonNormalizedLabel(btn);
        return label.indexOf('không thích') !== -1 ||
            label.indexOf('dislike') !== -1 ||
            label.indexOf('đăng ký') !== -1 ||
            label.indexOf('subscribe') !== -1 ||
            isWordMatch(label, 'thích') ||
            isWordMatch(label, 'like');
    }

    function isSiblingBefore(a, b) {
        if (!a || !b || a === b || a.parentNode !== b.parentNode) return false;
        var cur = a.nextSibling;
        while (cur) {
            if (cur === b) return true;
            cur = cur.nextSibling;
        }
        return false;
    }

    function isNodeImmediatelyBefore(a, b) {
        if (!a || !b || a.parentNode !== b.parentNode) return false;
        var cur = a.nextSibling;
        while (cur && cur.nodeType === 3) {
            cur = cur.nextSibling;
        }
        return cur === b;
    }

    function nextNonSelfSibling(node) {
        var cur = node ? node.nextSibling : null;
        while (cur && (cur.nodeType === 3 || cur.id === WATCH_BTN_ID)) {
            cur = cur.nextSibling;
        }
        return cur || null;
    }

    function getDirectChildInContainer(container, node) {
        if (!container || !node) return null;
        var cur = node;
        while (cur && cur.parentNode && cur.parentNode !== container) {
            cur = cur.parentNode;
        }
        return (cur && cur.parentNode === container) ? cur : null;
    }

    function findSiblingPair(elA, elB, boundary) {
        if (!elA || !elB || !boundary) return null;
        var a = elA;
        while (a && a !== boundary) {
            var parent = a.parentNode;
            if (parent && parent.contains && parent.contains(elB)) {
                var b = getDirectChildInContainer(parent, elB);
                if (b && b !== a) {
                    return { parent: parent, nodeA: a, nodeB: b };
                }
            }
            a = parent;
        }
        return null;
    }

    function getButtonSlotInBar(bar, btn) {
        if (!bar || !btn) return null;
        var wrapper = btn.closest('yt-button-view-model, button-view-model, ytm-button-renderer, yt-share-button-view-model, ytm-share-button-renderer, yt-ask-button-view-model, ytm-ask-button-renderer');
        if (wrapper && wrapper !== bar && bar.contains && bar.contains(wrapper)) {
            return wrapper;
        }
        return getDirectChildInContainer(bar, btn) || btn;
    }

    function findTargetWatchActionBar() {
        var compactBars = document.querySelectorAll('.ytCompactifyVideoActionBarViewModelActionButtons');
        for (var i = 0; i < compactBars.length; i++) {
            var cb = compactBars[i];
            if (!cb.closest('ytm-engagement-panel, ytm-comment-thread-renderer') && isVisibleElement(cb)) {
                return { bar: cb, isCompact: true };
            }
        }

        var compactHosts = document.querySelectorAll('yt-compactify-video-action-bar-view-model, .ytCompactifyVideoActionBarViewModelHost');
        for (var h = 0; h < compactHosts.length; h++) {
            var host = compactHosts[h];
            if (!isVisibleElement(host)) continue;
            var anchor = host.querySelector('segmented-like-dislike-button-view-model, ytm-segmented-like-dislike-button-renderer, dislike-button-view-model, like-button-view-model');
            if (anchor && anchor.parentNode && anchor.parentNode !== host &&
                isVisibleElement(anchor.parentNode) &&
                anchor.parentNode.querySelectorAll('button, [role="button"]').length >= 3) {
                return { bar: anchor.parentNode, isCompact: true };
            }
            return { bar: host, isCompact: true };
        }

        var legacyBars = document.querySelectorAll(
            'ytm-slim-video-action-bar-renderer .slim-video-action-bar-actions, .slim-video-action-bar-actions, ytm-slim-video-action-bar-renderer'
        );
        for (var j = 0; j < legacyBars.length; j++) {
            var lb = legacyBars[j];
            if (!lb.closest('ytm-engagement-panel, ytm-comment-thread-renderer') && isVisibleElement(lb)) {
                return { bar: lb, isCompact: false };
            }
        }

        // Anchor-based fallback via watch dislike/like button (resilient to YouTube class renames)
        var watchLike = document.querySelector(
            'segmented-like-dislike-button-view-model, ytm-segmented-like-dislike-button-renderer, dislike-button-view-model'
        );
        if (watchLike && !watchLike.closest('ytm-reel-video-renderer, .reel-video-in-sequence, ytm-engagement-panel, ytm-comment-thread-renderer')) {
            var cur = watchLike.parentNode;
            for (var depth = 0; depth < 3 && cur && cur !== document.body; depth++) {
                if (isVisibleElement(cur)) {
                    var btns = cur.querySelectorAll('button, [role="button"]');
                    if (btns.length >= 3) {
                        var compactLike = !!(cur.closest && cur.closest('yt-compactify-video-action-bar-view-model, .ytCompactifyVideoActionBarViewModelHost'));
                        return { bar: cur, isCompact: compactLike };
                    }
                }
                cur = cur.parentNode;
            }
        }

        return null;
    }

    function containerHasGap(el) {
        try {
            var cs = window.getComputedStyle(el);
            if (!cs) return false;
            var colGap = parseFloat(cs.columnGap || cs.gap || '0');
            return isFinite(colGap) && colGap > 0;
        } catch (e) {
            return false;
        }
    }

    function resolveIconColor(refBtn, bar) {
        try {
            var sample = refBtn || bar;
            if (sample) {
                var color = window.getComputedStyle(sample).color || '';
                if (color && color !== 'rgba(0, 0, 0, 0)' && color !== 'transparent') {
                    return color;
                }
            }
        } catch (e) {}
        return isLightTheme(bar) ? '#0f0f0f' : '#f1f1f1';
    }

    function hideDuplicateNativeDownloadInBar(bar) {
        try {
            var nativeDl = bar.querySelectorAll('ytm-download-button-renderer');
            for (var i = 0; i < nativeDl.length; i++) {
                if (nativeDl[i].id !== WATCH_BTN_ID) {
                    nativeDl[i].style.display = 'none';
                }
            }
        } catch (e) {}
    }

    function computeWatchInsertionPlan(bar, isCompact) {
        var rawBtns = bar.querySelectorAll('button, [role="button"]');
        var actionButtons = [];
        var shareBtn = null;
        var geminiBtn = null;
        var moreBtn = null;

        for (var i = 0; i < rawBtns.length; i++) {
            var b = rawBtns[i];
            if (b.id === WATCH_BTN_ID || (b.closest && b.closest('#' + WATCH_BTN_ID))) continue;
            if (!isVisibleElement(b)) continue;
            if (isLikeDislikeSubscribeButton(b)) continue;

            actionButtons.push(b);
            if (!shareBtn && isShareActionButton(b)) {
                shareBtn = b;
            } else if (!geminiBtn && isGeminiAskActionButton(b)) {
                geminiBtn = b;
            } else if (isOverflowLabel(getButtonNormalizedLabel(b))) {
                moreBtn = b;
            }
        }

        if (!moreBtn && isCompact && actionButtons.length >= 2) {
            var last = actionButtons[actionButtons.length - 1];
            if (last !== shareBtn && last !== geminiBtn) {
                moreBtn = last;
            }
        }

        // Priority 1: Strictly between Share and Gemini/Ask
        if (shareBtn && geminiBtn) {
            var sgPair = findSiblingPair(shareBtn, geminiBtn, bar);
            if (sgPair) {
                var refBefore = isSiblingBefore(sgPair.nodeA, sgPair.nodeB)
                    ? sgPair.nodeB
                    : nextNonSelfSibling(sgPair.nodeA);
                return { parent: sgPair.parent, refNode: refBefore, refBtn: shareBtn, hasGemini: true };
            }
        }

        // Priority 2: Share exists, Gemini absent -> right after Share (before Overflow if present)
        if (shareBtn) {
            if (moreBtn) {
                var smPair = findSiblingPair(shareBtn, moreBtn, bar);
                if (smPair) {
                    return { parent: smPair.parent, refNode: nextNonSelfSibling(smPair.nodeA), refBtn: shareBtn, hasGemini: false };
                }
            }
            var shareSlot = getButtonSlotInBar(bar, shareBtn);
            if (shareSlot && shareSlot.parentNode) {
                return { parent: shareSlot.parentNode, refNode: nextNonSelfSibling(shareSlot), refBtn: shareBtn, hasGemini: false };
            }
        }

        // Priority 3: Gemini exists, Share label unrecognized -> right before Gemini
        if (geminiBtn) {
            var geminiSlot = getButtonSlotInBar(bar, geminiBtn);
            if (geminiSlot && geminiSlot.parentNode) {
                return { parent: geminiSlot.parentNode, refNode: geminiSlot, refBtn: geminiBtn, hasGemini: true };
            }
        }

        // Priority 4: Unknown locale positional fallback in compact bar: [Share, Gemini/More, ...] -> between 0 and 1
        if (isCompact && actionButtons.length >= 2) {
            var posPair = findSiblingPair(actionButtons[0], actionButtons[1], bar);
            if (posPair) {
                return { parent: posPair.parent, refNode: posPair.nodeB, refBtn: actionButtons[0], hasGemini: actionButtons.length >= 3 };
            }
        }

        // Priority 5: Before Overflow '...' button
        if (moreBtn) {
            var moreSlot = getButtonSlotInBar(bar, moreBtn);
            if (moreSlot && moreSlot.parentNode) {
                return { parent: moreSlot.parentNode, refNode: moreSlot, refBtn: moreBtn, hasGemini: false };
            }
        }

        // Priority 6: After Like/Dislike slot or end of bar
        var likeNode = bar.querySelector(
            'segmented-like-dislike-button-view-model, ytm-segmented-like-dislike-button-renderer, dislike-button-view-model, like-button-view-model'
        );
        if (likeNode) {
            var likeSlot = getDirectChildInContainer(bar, likeNode);
            if (likeSlot && likeSlot.parentNode) {
                return { parent: likeSlot.parentNode, refNode: nextNonSelfSibling(likeSlot), refBtn: null, hasGemini: false };
            }
        }

        return { parent: bar, refNode: null, refBtn: null, hasGemini: false };
    }

    function stopWatchBarObserver() {
        if (watchBarObserver) {
            watchBarObserver.disconnect();
            watchBarObserver = null;
        }
        if (watchBarObserverTimer !== null) {
            clearTimeout(watchBarObserverTimer);
            watchBarObserverTimer = null;
        }
        if (watchBarThrottleTimer !== null) {
            clearTimeout(watchBarThrottleTimer);
            watchBarThrottleTimer = null;
        }
        if (watchBarInjectRaf && typeof window.cancelAnimationFrame === 'function') {
            window.cancelAnimationFrame(watchBarInjectRaf);
            watchBarInjectRaf = 0;
        }
    }

    function clearWatchNavTimers() {
        while (watchNavTimers.length > 0) {
            clearTimeout(watchNavTimers.pop());
        }
    }

    function injectWatchDownloadButton() {
        watchBarInjectRaf = 0;
        if (!isWatchRoute() || isShortsRoute() || !core.extractVideoId()) return false;

        var target = findTargetWatchActionBar();
        if (!target || !target.bar) return false;
        var bar = target.bar;
        var isCompact = target.isCompact;

        var plan = computeWatchInsertionPlan(bar, isCompact);
        if (!plan || !plan.parent) return false;

        var existing = document.getElementById(WATCH_BTN_ID);
        var alreadyInPlace = !!(existing &&
            existing.parentNode === plan.parent &&
            (plan.refNode ? isNodeImmediatelyBefore(existing, plan.refNode) : existing === plan.parent.lastElementChild));

        if (alreadyInPlace && isVisibleElement(existing)) {
            stopWatchBarObserver();
            return true;
        }

        var fg = resolveIconColor(plan.refBtn, bar);
        var light = isLightTheme(bar);
        var hasGap = containerHasGap(plan.parent);

        var btn = existing;
        if (!btn) {
            btn = document.createElement('button');
            btn.id = WATCH_BTN_ID;
            btn.type = 'button';
            btn.setAttribute('aria-label', 'Tải video xuống');
            btn.setAttribute('title', 'Tải xuống');
            btn.appendChild(createWatchOutlineDownloadSvg(22));
            btn.addEventListener('click', function(e) {
                e.preventDefault();
                e.stopPropagation();
                e.stopImmediatePropagation();
                triggerNativeDownload();
            }, false);
        }

        if (isCompact) {
            // Frameless icon-only button matching neighboring Share & Gemini outline icons
            btn.style.cssText =
                'display:inline-flex;align-items:center;justify-content:center;' +
                'width:34px;height:36px;min-width:32px;padding:0;margin:0;' +
                'border:none;border-radius:50%;background:transparent;color:' + fg + ';' +
                'flex-shrink:0;cursor:pointer;box-sizing:border-box;' +
                '-webkit-tap-highlight-color:rgba(255,255,255,0.12);user-select:none;';
        } else {
            var bg = light ? 'rgba(0,0,0,0.06)' : 'rgba(255,255,255,0.10)';
            var marginRule = hasGap ? 'margin:0;' : 'margin:0 4px;';
            btn.style.cssText =
                'display:inline-flex;align-items:center;justify-content:center;' +
                'width:36px;height:36px;min-width:36px;padding:0;' + marginRule +
                'border:none;border-radius:50%;background:' + bg + ';color:' + fg + ';' +
                'flex-shrink:0;cursor:pointer;box-sizing:border-box;' +
                '-webkit-tap-highlight-color:rgba(255,255,255,0.12);user-select:none;';
        }

        hideDuplicateNativeDownloadInBar(bar);

        if (plan.refNode && plan.refNode.parentNode === plan.parent) {
            if (plan.refNode !== btn) {
                plan.parent.insertBefore(btn, plan.refNode);
            }
        } else {
            plan.parent.appendChild(btn);
        }

        stopWatchBarObserver();
        if (isCompact && !plan.hasGemini && watchNavTimers.length === 0) {
            // Re-check once after late Gemini/Ask hydration without keeping a live observer open
            watchNavTimers.push(setTimeout(injectWatchDownloadButton, 950));
        }
        return true;
    }

    function scheduleWatchBarInject() {
        if (watchBarThrottleTimer !== null || watchBarInjectRaf) return;
        watchBarThrottleTimer = setTimeout(function() {
            watchBarThrottleTimer = null;
            if (typeof window.requestAnimationFrame === 'function') {
                watchBarInjectRaf = window.requestAnimationFrame(injectWatchDownloadButton);
            } else {
                injectWatchDownloadButton();
            }
        }, 150);
    }

    function ensureWatchButtonMounted() {
        if (!isWatchRoute() || isShortsRoute()) {
            stopWatchBarObserver();
            return false;
        }
        if (injectWatchDownloadButton()) return true;
        if (watchBarObserver || !window.MutationObserver) return false;
        var root = document.querySelector('ytm-watch, #app, ytm-app') || document.body || document.documentElement;
        if (!root) return false;
        watchBarObserver = new MutationObserver(function() {
            scheduleWatchBarInject();
        });
        watchBarObserver.observe(root, { childList: true, subtree: true });
        watchBarObserverTimer = setTimeout(stopWatchBarObserver, 8000);
        return false;
    }

    function isWatchActionBarOverflowTrigger(el) {
        if (!el || !el.closest) return false;
        if (el.closest('#' + WATCH_BTN_ID)) return false;
        var btn = el.closest('button, [role="button"], button-view-model');
        if (!btn) return false;

        if (btn.closest(IGNORED_ACTION_ANCESTOR_SELECTOR)) {
            return false;
        }

        if (btn.closest(
            'ytm-compact-video-renderer, ytm-video-with-context-renderer, ' +
            'ytm-rich-item-renderer, ytm-comment-thread-renderer, ytm-comment-renderer, ' +
            'ytm-engagement-panel'
        )) {
            return false;
        }

        var actionBar = btn.closest(WATCH_ACTION_BAR_SELECTOR);
        if (!actionBar) return false;

        var label = getButtonNormalizedLabel(btn);
        if (isOverflowLabel(label)) {
            return true;
        }

        // Lightweight check for last non-hidden button in compact action buttons row (no sync reflow)
        var compactButtons = actionBar.classList && actionBar.classList.contains('ytCompactifyVideoActionBarViewModelActionButtons')
            ? actionBar
            : actionBar.querySelector('.ytCompactifyVideoActionBarViewModelActionButtons');
        if (compactButtons) {
            var allBtns = compactButtons.querySelectorAll('button, [role="button"]');
            var lastCandidate = null;
            for (var i = 0; i < allBtns.length; i++) {
                var b = allBtns[i];
                if (b.id === WATCH_BTN_ID) continue;
                if (!b.hidden && b.getAttribute('aria-hidden') !== 'true') {
                    lastCandidate = b;
                }
            }
            if (lastCandidate && (lastCandidate === btn || lastCandidate.contains(btn))) {
                return true;
            }
        }
        return false;
    }

    function isNativeDownloadElement(el) {
        if (!el || !el.closest) return false;
        if (el.closest('#' + WATCH_BTN_ID) || el.closest('#' + MENU_ITEM_ID) || el.closest('.' + SHORTS_BTN_ID)) return false;

        var renderer = el.closest('ytm-download-button-renderer, ytm-menu-service-item-download-renderer');
        if (renderer) return true;

        var btn = el.closest('button, [role="button"], [role="menuitem"], yt-list-item-view-model, ytm-menu-service-item-renderer, ytm-menu-item');
        if (!btn) return false;

        var inActionOrSheet = btn.closest(
            '.ytSpecBottomSheetLayoutContentWrapper, ' +
            '.ytCompactifyVideoActionBarViewModelActionButtons, ' +
            'ytm-slim-video-action-bar-renderer, .slim-video-action-bar-actions, ' +
            'ytm-slim-video-metadata-section-renderer, reel-action-bar-view-model, ' +
            'ytm-bottom-sheet-renderer, bottom-sheet-container, yt-sheet-view-model, ' +
            'yt-list-view-model, tp-yt-iron-dropdown, dialog, [role="dialog"], [role="menu"]'
        );
        if (!inActionOrSheet) return false;

        var label = getButtonNormalizedLabel(btn);
        if (!label) return false;
        return label.indexOf('tải xuống') !== -1 ||
            label.indexOf('download') !== -1 ||
            label.indexOf('ngoại tuyến') !== -1;
    }

    function looksLikeWatchOverflowSheet(container) {
        if (!container) return false;
        var text = (container.textContent || '').toLowerCase();
        if (!text) return false;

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
            '.ytSpecBottomSheetLayoutContentWrapper, ' +
            'bottom-sheet-container, .bottom-sheet-container, .bottom-sheet-layout, ' +
            'ytm-bottom-sheet-renderer, yt-sheet-view-model, ' +
            'tp-yt-iron-dropdown[opened], dialog[open], [role="dialog"], [role="menu"]'
        );

        for (var i = sheetRoots.length - 1; i >= 0; i--) {
            var root = sheetRoots[i];
            if (!isVisibleElement(root)) continue;
            if (root.closest && root.closest('ytm-engagement-panel')) continue;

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
            var txt = getButtonNormalizedLabel(it);
            if (txt.indexOf('tải xuống') !== -1 || txt.indexOf('download') !== -1 || txt.indexOf('ngoại tuyến') !== -1) {
                return true;
            }
        }
        return false;
    }

    function clearMenuRetryTimers() {
        while (menuRetryTimers.length > 0) {
            clearTimeout(menuRetryTimers.pop());
        }
    }

    function stopMenuObserver() {
        clearMenuRetryTimers();
        if (menuObserver) {
            menuObserver.disconnect();
            menuObserver = null;
        }
        if (menuObserverTimer !== null) {
            clearTimeout(menuObserverTimer);
            menuObserverTimer = null;
        }
        if (menuInjectRaf && typeof window.cancelAnimationFrame === 'function') {
            window.cancelAnimationFrame(menuInjectRaf);
            menuInjectRaf = 0;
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
        var now = Date.now();
        if (!strict && (now - lastArmAt) < 250) return;
        lastArmAt = now;

        var until = now + 2000;
        if (strict) {
            actionBarMenuUntil = Math.max(actionBarMenuUntil, until);
        } else {
            heuristicMenuUntil = Math.max(heuristicMenuUntil, until);
        }

        clearMenuRetryTimers();
        menuRetryTimers.push(setTimeout(injectDownloadMenuItem, 80));
        menuRetryTimers.push(setTimeout(injectDownloadMenuItem, 260));
        menuRetryTimers.push(setTimeout(injectDownloadMenuItem, 600));

        if (menuObserverTimer !== null) {
            clearTimeout(menuObserverTimer);
        }
        menuObserverTimer = setTimeout(stopMenuObserver, 2000);

        if (!menuObserver && window.MutationObserver) {
            var root = document.body || document.documentElement;
            if (root) {
                menuObserver = new MutationObserver(function() {
                    scheduleMenuInject();
                });
                // Observe structural/open changes only — NEVER class/style across document.body
                menuObserver.observe(root, {
                    childList: true,
                    subtree: true,
                    attributes: true,
                    attributeFilter: ['open', 'opened', 'hidden']
                });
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
        if (shortsInjectRaf && typeof window.cancelAnimationFrame === 'function') {
            window.cancelAnimationFrame(shortsInjectRaf);
            shortsInjectRaf = 0;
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
            return false;
        }
        if (injectShortsDownloadButton()) return true;
        if (shortsObserver || !window.MutationObserver) return false;
        var root = document.body || document.documentElement;
        if (!root) return false;
        shortsObserver = new MutationObserver(function() {
            scheduleShortsInject();
        });
        shortsObserver.observe(root, { childList: true, subtree: true });
        shortsObserverTimer = setTimeout(stopShortsObserver, 8000);
        return false;
    }

    function ensureButtonsMounted() {
        if (isShortsRoute()) {
            stopWatchBarObserver();
            return ensureShortsButtonMounted();
        }
        if (isWatchRoute()) {
            stopShortsObserver();
            return ensureWatchButtonMounted();
        }
        stopWatchBarObserver();
        stopShortsObserver();
        return false;
    }

    function handleInteractionForOverflowMenu(target) {
        if (!isWatchRoute() || !target || !target.closest) return;
        if (target.closest('#' + MENU_ITEM_ID) || target.closest('#' + WATCH_BTN_ID)) return;

        if (isWatchActionBarOverflowTrigger(target)) {
            armOverflowMenuInjection(true);
            return;
        }

        // Heuristic mode scoped strictly to watch action-bar buttons (never Subscribe/Comments/Chips)
        var btn = target.closest('button, [role="button"], button-view-model');
        if (btn &&
            btn.closest(WATCH_ACTION_BAR_SELECTOR) &&
            !btn.closest(IGNORED_ACTION_ANCESTOR_SELECTOR) &&
            !isShareActionButton(btn) &&
            !isGeminiAskActionButton(btn)) {
            armOverflowMenuInjection(false);
        }
    }

    // Passive pointerdown only (never non-passive touchstart!)
    document.addEventListener('pointerdown', function(e) {
        try {
            handleInteractionForOverflowMenu(e.target);
        } catch (err) {}
    }, { capture: true, passive: true });

    document.addEventListener('click', function(e) {
        try {
            if (!isWatchRoute() && !isShortsRoute()) return;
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
                if (isShortsRoute()) {
                    ensureShortsButtonMounted();
                } else if (isWatchRoute()) {
                    ensureWatchButtonMounted();
                }
            }
        }, true);
    });

    function onRouteReset() {
        clearWatchNavTimers();
        stopMenuObserver();
        stopWatchBarObserver();
        stopShortsObserver();
        if (isShortsRoute()) {
            watchNavTimers.push(setTimeout(ensureShortsButtonMounted, 200));
        } else if (isWatchRoute()) {
            ensureWatchButtonMounted();
            watchNavTimers.push(setTimeout(injectWatchDownloadButton, 250));
            watchNavTimers.push(setTimeout(injectWatchDownloadButton, 950));
        }
    }

    window.addEventListener('yt-navigate-start', function() {
        clearWatchNavTimers();
        stopMenuObserver();
        stopWatchBarObserver();
        stopShortsObserver();
    }, true);
    window.addEventListener('yt-navigate-finish', onRouteReset, true);
    window.addEventListener('popstate', onRouteReset, true);

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', ensureButtonsMounted, { once: true });
    } else {
        ensureButtonsMounted();
    }

    window.__liteTubeDownloadBtn = {
        trigger: triggerNativeDownload,
        armOverflowMenu: function() { armOverflowMenuInjection(true); },
        ensureMounted: ensureButtonsMounted
    };
})();
