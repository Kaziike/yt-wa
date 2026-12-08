(function() {
    'use strict';

    if (window !== window.top) return;
    if (window.__liteTubeBrowseInstalled) return;
    window.__liteTubeBrowseInstalled = true;

    if (!window.__liteTubeIsBrowse) return;

    var core = window.__liteTube;

    function installPreconnectHints() {
        try {
            if (core && core.state.settings.preloadCache === false) return;
            var target = document.head || document.documentElement;
            if (!target) return;
            var domains = [
                'https://i.ytimg.com',
                'https://s.ytimg.com',
                'https://yt3.ggpht.com'
            ];
            for (var i = 0; i < domains.length; i++) {
                var lPre = document.createElement('link');
                lPre.rel = 'preconnect';
                lPre.href = domains[i];
                lPre.crossOrigin = 'anonymous';
                target.appendChild(lPre);
            }
        } catch (e) {}
    }

    if (document.head) {
        installPreconnectHints();
    } else if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', installPreconnectHints, { once: true });
    } else {
        installPreconnectHints();
    }

    var ITEM_ID = 'ytlite-select-site-item';
    var selectSiteObserver = null;
    var selectSiteRaf = 0;
    var routeCheckTimers = [];

    function isSelectSiteUrl() {
        try {
            return window.location.href.indexOf('select_site') !== -1 ||
                window.location.pathname.indexOf('/select_site') === 0;
        } catch (e) {
            return false;
        }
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

    function stopSelectSiteObserver() {
        if (selectSiteObserver) {
            selectSiteObserver.disconnect();
            selectSiteObserver = null;
        }
        if (selectSiteRaf && typeof window.cancelAnimationFrame === 'function') {
            window.cancelAnimationFrame(selectSiteRaf);
            selectSiteRaf = 0;
        }
    }

    function clearRouteCheckTimers() {
        while (routeCheckTimers.length > 0) {
            clearTimeout(routeCheckTimers.pop());
        }
    }

    function removeSelectSiteItem() {
        try {
            var existing = document.getElementById(ITEM_ID);
            if (existing && existing.parentNode) {
                existing.parentNode.removeChild(existing);
            }
        } catch (e) {}
    }

    function findVisibleSelectSiteContainer() {
        var selectors = [
            'ytm-settings-options',
            'ytm-settings ytm-item-section-renderer',
            'ytm-browse[page-subtype="settings"] ytm-item-section-renderer',
            'ytm-browse:not([hidden]) ytm-item-section-renderer',
            'ytm-section-list-renderer ytm-item-section-renderer',
            'ytm-item-section-renderer',
            '#contents',
            '.item-section-renderer-contents',
            'div[role="navigation"]'
        ];

        for (var i = 0; i < selectors.length; i++) {
            var nodes = document.querySelectorAll(selectors[i]);
            for (var j = 0; j < nodes.length; j++) {
                if (isVisibleElement(nodes[j])) {
                    return nodes[j];
                }
            }
        }

        var rowSelectors = 'ytm-compact-link-renderer, ytm-settings-compact-link-renderer, div.menu-item, [role="button"]';
        var rows = document.querySelectorAll(rowSelectors);
        for (var k = 0; k < rows.length; k++) {
            if (rows[k].id !== ITEM_ID && isVisibleElement(rows[k]) && rows[k].parentNode && isVisibleElement(rows[k].parentNode)) {
                return rows[k].parentNode;
            }
        }
        return null;
    }

    function openNativeSettings() {
        if (core && core.bridge) {
            core.bridge.openSettings();
            return;
        }
        if (window.AndroidBridge && typeof window.AndroidBridge.openSettings === 'function') {
            window.AndroidBridge.openSettings();
        }
    }

    function createSelectSiteRow() {
        var row = document.createElement('div');
        row.id = ITEM_ID;
        row.setAttribute('role', 'button');
        row.setAttribute('tabindex', '0');
        row.style.cssText =
            'display:flex;align-items:center;padding:14px 16px;cursor:pointer;' +
            'background:transparent;border-bottom:1px solid rgba(255,255,255,0.08);' +
            '-webkit-tap-highlight-color:rgba(255,255,255,0.1);user-select:none;box-sizing:border-box;';

        var svgNs = 'http://www.w3.org/2000/svg';
        var svgIcon = document.createElementNS(svgNs, 'svg');
        svgIcon.setAttribute('viewBox', '0 0 24 24');
        svgIcon.setAttribute('width', '24');
        svgIcon.setAttribute('height', '24');
        svgIcon.style.cssText = 'fill:#fff;margin-right:16px;flex-shrink:0;';
        var path = document.createElementNS(svgNs, 'path');
        path.setAttribute('d', 'M19.14 12.94c.04-.3.06-.61.06-.94 0-.32-.02-.64-.07-.94l2.03-1.58c.18-.14.23-.41.12-.61l-1.92-3.32c-.12-.22-.37-.29-.59-.22l-2.39.96c-.5-.38-1.03-.7-1.62-.94l-.36-2.54c-.04-.24-.24-.41-.48-.41h-3.84c-.24 0-.43.17-.47.41l-.36 2.54c-.59.24-1.13.57-1.62.94l-2.39-.96c-.22-.08-.47 0-.59.22L2.74 8.87c-.12.21-.08.47.12.61l2.03 1.58c-.05.3-.09.63-.09.94s.02.64.07.94l-2.03 1.58c-.18.14-.23.41-.12.61l1.92 3.32c.12.22.37.29.59.22l2.39-.96c.5.38 1.03.7 1.62.94l.36 2.54c.05.24.24.41.48.41h3.84c.24 0 .44-.17.47-.41l.36-2.54c.59-.24 1.13-.56 1.62-.94l2.39.96c.22.08.47 0 .59-.22l1.92-3.32c.12-.22.07-.47-.12-.61l-2.01-1.58zM12 15.6c-1.98 0-3.6-1.62-3.6-3.6s1.62-3.6 3.6-3.6 3.6 1.62 3.6 3.6-1.62 3.6-3.6 3.6z');
        svgIcon.appendChild(path);

        var content = document.createElement('div');
        content.style.cssText = 'flex:1;min-width:0;';

        var title = document.createElement('div');
        title.style.cssText = 'font-size:15px;color:#fff;font-weight:500;line-height:20px;';
        title.textContent = 'Cài đặt LiteTube';

        var subtitle = document.createElement('div');
        subtitle.style.cssText = 'font-size:12px;color:#aaa;line-height:16px;margin-top:2px;';
        subtitle.textContent = 'Chặn QC, SponsorBlock, Dislike, độ mờ nền, tải video...';

        content.appendChild(title);
        content.appendChild(subtitle);

        var chevron = document.createElementNS(svgNs, 'svg');
        chevron.setAttribute('viewBox', '0 0 24 24');
        chevron.setAttribute('width', '20');
        chevron.setAttribute('height', '20');
        chevron.style.cssText = 'fill:#aaa;flex-shrink:0;';
        var chevronPath = document.createElementNS(svgNs, 'path');
        chevronPath.setAttribute('d', 'M8.59 16.59L13.17 12 8.59 7.41 10 6l6 6-6 6-1.41-1.41z');
        chevron.appendChild(chevronPath);

        row.appendChild(svgIcon);
        row.appendChild(content);
        row.appendChild(chevron);

        row.onclick = function(e) {
            e.preventDefault();
            e.stopPropagation();
            openNativeSettings();
        };
        return row;
    }

    function injectSelectSiteItem() {
        try {
            if (!isSelectSiteUrl()) {
                stopSelectSiteObserver();
                removeSelectSiteItem();
                return false;
            }

            var existing = document.getElementById(ITEM_ID);
            if (existing && isVisibleElement(existing)) {
                return true;
            }

            var container = findVisibleSelectSiteContainer();
            if (!container) return false;

            var row = existing || createSelectSiteRow();
            if (row.parentNode !== container || row !== container.firstChild) {
                if (container.firstChild) {
                    container.insertBefore(row, container.firstChild);
                } else {
                    container.appendChild(row);
                }
            }
            return isVisibleElement(row);
        } catch (e) {
            return false;
        }
    }

    function scheduleSelectSiteInject() {
        if (selectSiteRaf) return;
        if (typeof window.requestAnimationFrame === 'function') {
            selectSiteRaf = window.requestAnimationFrame(function() {
                selectSiteRaf = 0;
                injectSelectSiteItem();
            });
        } else {
            injectSelectSiteItem();
        }
    }

    function checkRouteForSelectSite() {
        if (!isSelectSiteUrl()) {
            clearRouteCheckTimers();
            stopSelectSiteObserver();
            removeSelectSiteItem();
            return;
        }

        injectSelectSiteItem();

        if (!selectSiteObserver && window.MutationObserver) {
            var root = document.body || document.documentElement;
            if (root) {
                selectSiteObserver = new MutationObserver(function() {
                    if (!isSelectSiteUrl()) {
                        stopSelectSiteObserver();
                        removeSelectSiteItem();
                        return;
                    }
                    var existing = document.getElementById(ITEM_ID);
                    if (existing && existing.isConnected && !existing.closest('[hidden]')) {
                        return;
                    }
                    scheduleSelectSiteInject();
                });
                selectSiteObserver.observe(root, {
                    childList: true,
                    subtree: true,
                    attributes: true,
                    attributeFilter: ['hidden']
                });
            }
        }
    }

    function scheduleRouteChecks() {
        clearRouteCheckTimers();
        if (!isSelectSiteUrl()) {
            stopSelectSiteObserver();
            removeSelectSiteItem();
            return;
        }
        checkRouteForSelectSite();
        routeCheckTimers.push(setTimeout(checkRouteForSelectSite, 80));
        routeCheckTimers.push(setTimeout(checkRouteForSelectSite, 300));
        routeCheckTimers.push(setTimeout(checkRouteForSelectSite, 750));
    }

    window.__liteTubeEnsureSelectSite = scheduleRouteChecks;

    window.addEventListener('yt-navigate-finish', scheduleRouteChecks, true);
    window.addEventListener('yt-page-data-updated', scheduleRouteChecks, true);
    window.addEventListener('popstate', scheduleRouteChecks, true);
    window.addEventListener('hashchange', scheduleRouteChecks, true);
    try {
        if (window.navigation && typeof window.navigation.addEventListener === 'function') {
            window.navigation.addEventListener('navigatesuccess', scheduleRouteChecks);
        }
    } catch (e) {}

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', scheduleRouteChecks, { once: true });
    } else {
        scheduleRouteChecks();
    }

    function isWatchUrl(url) {
        if (!url || typeof url !== 'string') return false;
        return url.indexOf('/watch') !== -1 && url.indexOf('/shorts/') === -1;
    }

    function dispatchWatchUrl(url) {
        if (!url || typeof url !== 'string') return false;
        var fullUrl = url;
        if (fullUrl.indexOf('http') !== 0) {
            var origin = window.location.origin || 'https://m.youtube.com';
            fullUrl = origin + (fullUrl.indexOf('/') === 0 ? '' : '/') + fullUrl;
        }
        if (!isWatchUrl(fullUrl)) return false;
        if (core && core.bridge && core.bridge.openWatchLayer(fullUrl)) {
            return true;
        }
        if (window.AndroidBridge && typeof window.AndroidBridge.openWatchLayer === 'function') {
            window.AndroidBridge.openWatchLayer(fullUrl);
            return true;
        }
        return false;
    }

    try {
        var origPushState = history.pushState;
        history.pushState = function(stateObj, title, url) {
            if (url) {
                var s = String(url);
                if (isWatchUrl(s) && dispatchWatchUrl(s)) return;
            }
            var ret = origPushState.apply(history, arguments);
            scheduleRouteChecks();
            return ret;
        };

        var origReplaceState = history.replaceState;
        history.replaceState = function(stateObj, title, url) {
            if (url) {
                var s = String(url);
                if (isWatchUrl(s) && dispatchWatchUrl(s)) return;
            }
            var ret = origReplaceState.apply(history, arguments);
            scheduleRouteChecks();
            return ret;
        };
    } catch (e) {}

    var NON_WATCH_INTERACTIVE_SELECTOR =
        'button, [role="button"], ytm-menu-renderer, .media-item-menu, ' +
        'ytm-subscribe-button-renderer, ytm-channel-thumbnail-with-link-renderer, ' +
        'ytm-compact-channel-renderer, ytm-reel-item-renderer, ytm-shorts-lockup-view-model';

    document.addEventListener('click', function(e) {
        try {
            var el = e.target;
            if (!el || !el.closest) return;

            if (el.closest(NON_WATCH_INTERACTIVE_SELECTOR)) return;

            var anchor = el.closest('a');
            if (anchor) {
                var anchorHref = anchor.getAttribute('href') || anchor.href || '';
                if (anchorHref && isWatchUrl(anchorHref)) {
                    e.preventDefault();
                    e.stopPropagation();
                    e.stopImmediatePropagation();
                    dispatchWatchUrl(anchor.href || anchorHref);
                }
                // Never hijack clicks on non-watch anchors (channel, shorts, playlist, etc.)
                return;
            }

            // Only match single video cards — never broad section containers like ytm-item-section-renderer
            var videoCard = el.closest(
                'ytm-compact-video-renderer, ytm-video-with-context-renderer, ytm-rich-item-renderer, ytm-media-item'
            );
            if (videoCard) {
                var firstLink = videoCard.querySelector('a[href]');
                var firstHref = firstLink ? (firstLink.getAttribute('href') || firstLink.href || '') : '';
                if (firstLink && isWatchUrl(firstHref)) {
                    e.preventDefault();
                    e.stopPropagation();
                    e.stopImmediatePropagation();
                    dispatchWatchUrl(firstLink.href || firstHref);
                }
            }
        } catch (err) {}
    }, true);

    window.addEventListener('yt-navigate', function(e) {
        try {
            if (e && e.detail && e.detail.url && isWatchUrl(e.detail.url)) {
                e.preventDefault();
                e.stopPropagation();
                dispatchWatchUrl(e.detail.url);
            }
        } catch (err) {}
    }, true);
})();
