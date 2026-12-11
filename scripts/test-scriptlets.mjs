import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';

const ROOT = path.resolve(path.dirname(new URL(import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, '$1')), '..');
const SCRIPTLETS_DIR = path.join(ROOT, 'app', 'src', 'main', 'assets', 'scriptlets');
const FILTERS_DIR = path.join(ROOT, 'app', 'src', 'main', 'assets', 'filters');

const SCRIPT_ORDER = [
    'yt_core_bridge.js',
    'pip_controller.js',
    'youtube_defuser.js',
    'browse_interceptor.js',
    'sponsorblock.js',
    'return_dislike.js',
    'download_button.js'
];

function readScript(name) {
    return fs.readFileSync(path.join(SCRIPTLETS_DIR, name), 'utf8');
}

function readCss(name) {
    return fs.readFileSync(path.join(FILTERS_DIR, name), 'utf8');
}

// --- Lightweight DOM / EventTarget harness for Node VM ---
class MockClassList {
    constructor(el) {
        this.el = el;
        this.set = new Set();
    }
    add(...cls) { cls.forEach(c => this.set.add(c)); this.el._attrs.set('class', [...this.set].join(' ')); }
    remove(...cls) { cls.forEach(c => this.set.delete(c)); this.el._attrs.set('class', [...this.set].join(' ')); }
    contains(c) { return this.set.has(c); }
}

class MockStyle {
    constructor() { this._props = new Map(); this.cssText = ''; }
    setProperty(k, v) { this._props.set(k, String(v)); }
    getPropertyValue(k) { return this._props.get(k) || ''; }
    removeProperty(k) { this._props.delete(k); }
}

class MockEvent {
    constructor(type, opts = {}) {
        this.type = type;
        this.bubbles = !!opts.bubbles;
        this.cancelable = opts.cancelable !== false;
        this.detail = opts.detail;
        this.defaultPrevented = false;
        this.propagationStopped = false;
        this.immediateStopped = false;
        this.isTrusted = opts.isTrusted !== undefined ? opts.isTrusted : true;
        this.target = opts.target || null;
    }
    preventDefault() { if (this.cancelable) this.defaultPrevented = true; }
    stopPropagation() { this.propagationStopped = true; }
    stopImmediatePropagation() { this.propagationStopped = true; this.immediateStopped = true; }
}

class MockNode {
    constructor(tagName = 'DIV') {
        this.tagName = tagName.toUpperCase();
        this.children = [];
        this.parentNode = null;
        this._attrs = new Map();
        this._listeners = [];
        this.style = new MockStyle();
        this.classList = new MockClassList(this);
        this.textContent = '';
        this.hidden = false;
        this.offsetWidth = 100;
        this.offsetHeight = 40;
    }
    get parentElement() { return this.parentNode && this.parentNode.tagName ? this.parentNode : null; }
    get firstChild() { return this.children[0] || null; }
    get lastElementChild() { return this.children[this.children.length - 1] || null; }
    get nextSibling() {
        if (!this.parentNode) return null;
        const idx = this.parentNode.children.indexOf(this);
        return idx >= 0 ? (this.parentNode.children[idx + 1] || null) : null;
    }
    get isConnected() {
        let cur = this;
        while (cur) {
            if (cur._isRoot) return true;
            cur = cur.parentNode;
        }
        return false;
    }
    get id() { return this._attrs.get('id') || ''; }
    set id(v) { this._attrs.set('id', String(v)); }
    get className() { return this._attrs.get('class') || ''; }
    set className(v) {
        this._attrs.set('class', String(v));
        this.classList.set = new Set(String(v).split(/\s+/).filter(Boolean));
    }
    get href() { return this._attrs.get('href') || ''; }
    set href(v) { this._attrs.set('href', String(v)); }
    setAttribute(k, v) {
        this._attrs.set(k, String(v));
        if (k === 'class') this.className = v;
        if (k === 'hidden') this.hidden = true;
    }
    getAttribute(k) { return this._attrs.has(k) ? this._attrs.get(k) : null; }
    hasAttribute(k) { return this._attrs.has(k); }
    removeAttribute(k) {
        this._attrs.delete(k);
        if (k === 'hidden') this.hidden = false;
    }
    appendChild(child) {
        if (child.parentNode) child.parentNode.removeChild(child);
        child.parentNode = this;
        this.children.push(child);
        return child;
    }
    insertBefore(child, ref) {
        if (child.parentNode) child.parentNode.removeChild(child);
        child.parentNode = this;
        const idx = this.children.indexOf(ref);
        if (idx === -1) this.children.push(child);
        else this.children.splice(idx, 0, child);
        return child;
    }
    removeChild(child) {
        const idx = this.children.indexOf(child);
        if (idx !== -1) this.children.splice(idx, 1);
        child.parentNode = null;
        return child;
    }
    contains(other) {
        let cur = other;
        while (cur) {
            if (cur === this) return true;
            cur = cur.parentNode;
        }
        return false;
    }
    getBoundingClientRect() {
        return { left: 0, top: 0, width: this.offsetWidth, height: this.offsetHeight, right: this.offsetWidth, bottom: this.offsetHeight };
    }
    addEventListener(type, fn, opts) {
        const capture = typeof opts === 'boolean' ? opts : !!(opts && opts.capture);
        const passive = typeof opts === 'object' && opts ? !!opts.passive : false;
        const once = typeof opts === 'object' && opts ? !!opts.once : false;
        this._listeners.push({ type, fn, capture, passive, once });
    }
    removeEventListener(type, fn, opts) {
        const capture = typeof opts === 'boolean' ? opts : !!(opts && opts.capture);
        this._listeners = this._listeners.filter(l => !(l.type === type && l.fn === fn && l.capture === capture));
    }
    matchesSimple(sel) {
        sel = sel.trim();
        if (!sel) return false;
        // Handle compound "a b"
        if (sel.includes(' ')) {
            const parts = sel.split(/\s+/);
            const last = parts.pop();
            if (!this.matchesSimple(last)) return false;
            const ancestorSel = parts.join(' ');
            let p = this.parentNode;
            while (p) {
                if (p.matchesSimple && p.matchesSimple(ancestorSel)) return true;
                p = p.parentNode;
            }
            return false;
        }
        // Simple token parsing: tag, #id, .class, [attr], [attr="val"], [attr*="val"]
        let rem = sel;
        const notMatch = rem.match(/:not\(([^)]+)\)/);
        if (notMatch) {
            if (this.matchesSimple(notMatch[1])) return false;
            rem = rem.replace(notMatch[0], '');
        }
        const attrRegex = /\[([^\]]+)\]/g;
        let m;
        while ((m = attrRegex.exec(rem)) !== null) {
            const expr = m[1];
            const star = expr.match(/^([^=*]+)\*="([^"]+)"(?:\s*i)?$/);
            const eq = expr.match(/^([^=]+)="([^"]+)"$/);
            if (star) {
                const v = (this.getAttribute(star[1].trim()) || '').toLowerCase();
                if (!v.includes(star[2].toLowerCase())) return false;
            } else if (eq) {
                if (this.getAttribute(eq[1].trim()) !== eq[2]) return false;
            } else {
                if (!this.hasAttribute(expr.trim())) return false;
            }
        }
        rem = rem.replace(attrRegex, '');
        const idMatch = rem.match(/#([a-zA-Z0-9_-]+)/);
        if (idMatch) {
            if (this.id !== idMatch[1]) return false;
            rem = rem.replace(idMatch[0], '');
        }
        const clsRegex = /\.([a-zA-Z0-9_-]+)/g;
        while ((m = clsRegex.exec(rem)) !== null) {
            if (!this.classList.contains(m[1])) return false;
        }
        rem = rem.replace(clsRegex, '');
        if (rem && rem !== '*' && this.tagName !== rem.toUpperCase()) return false;
        return true;
    }
    matches(selectorList) {
        return selectorList.split(',').some(s => this.matchesSimple(s));
    }
    closest(selectorList) {
        let cur = this;
        while (cur) {
            if (cur.matches && cur.matches(selectorList)) return cur;
            cur = cur.parentNode;
        }
        return null;
    }
    querySelectorAll(selectorList) {
        const res = [];
        const walk = (node) => {
            for (const c of node.children) {
                if (c.matches(selectorList)) res.push(c);
                walk(c);
            }
        };
        walk(this);
        return res;
    }
    querySelector(selectorList) {
        return this.querySelectorAll(selectorList)[0] || null;
    }
    getElementsByTagName(tag) {
        const upper = tag.toUpperCase();
        const res = [];
        const walk = (node) => {
            for (const c of node.children) {
                if (upper === '*' || c.tagName === upper) res.push(c);
                walk(c);
            }
        };
        walk(this);
        return res;
    }
    click() {
        const ev = new MockEvent('click', { bubbles: true, cancelable: true, target: this });
        this.dispatchEvent(ev);
    }
    dispatchEvent(ev) {
        if (!ev.target) ev.target = this;
        const pathNodes = [];
        let cur = this;
        while (cur) {
            pathNodes.push(cur);
            cur = cur.parentNode;
        }
        if (this._ownerWindow && pathNodes[pathNodes.length - 1] !== this._ownerWindow) {
            pathNodes.push(this._ownerWindow);
        }
        // Capture phase: top -> target
        for (let i = pathNodes.length - 1; i >= 0; i--) {
            const node = pathNodes[i];
            for (const l of [...(node._listeners || [])]) {
                if (l.type === ev.type && l.capture) {
                    if (l.once) node.removeEventListener(l.type, l.fn, true);
                    l.fn.call(node, ev);
                    if (ev.immediateStopped) return !ev.defaultPrevented;
                }
            }
            if (ev.propagationStopped) return !ev.defaultPrevented;
        }
        // Bubble phase: target -> top
        for (let i = 0; i < pathNodes.length; i++) {
            const node = pathNodes[i];
            if (i > 0 && !ev.bubbles) break;
            for (const l of [...(node._listeners || [])]) {
                if (l.type === ev.type && !l.capture) {
                    if (l.once) node.removeEventListener(l.type, l.fn, false);
                    l.fn.call(node, ev);
                    if (ev.immediateStopped) return !ev.defaultPrevented;
                }
            }
            if (ev.propagationStopped) return !ev.defaultPrevented;
        }
        return !ev.defaultPrevented;
    }
}

function createEnv(opts = {}) {
    const observers = [];
    class MockMutationObserver {
        constructor(cb) {
            this.cb = cb;
            this.observations = [];
            this.disconnected = false;
            observers.push(this);
        }
        observe(target, config) {
            this.disconnected = false;
            this.observations.push({ target, config });
        }
        disconnect() {
            this.disconnected = true;
            this.observations = [];
        }
        trigger(records = []) {
            if (!this.disconnected) this.cb(records, this);
        }
    }

    const doc = new MockNode('#document');
    doc._isRoot = true;
    const html = new MockNode('HTML');
    const head = new MockNode('HEAD');
    const body = new MockNode('BODY');
    html.appendChild(head);
    html.appendChild(body);
    doc.appendChild(html);

    let currentTimeMs = opts.nowMs || 1_700_000_000_000;
    const timers = [];
    let nextTimerId = 1;

    const location = {
        href: opts.href || 'https://m.youtube.com/watch?v=dQw4w9WgXcQ',
        origin: 'https://m.youtube.com',
        pathname: opts.pathname || '/watch',
        search: opts.search !== undefined ? opts.search : '?v=dQw4w9WgXcQ'
    };

    function HTMLMediaElement() {}
    HTMLMediaElement.prototype.play = function() { this.paused = false; return Promise.resolve(); };
    HTMLMediaElement.prototype.pause = function() { this.paused = true; };

    const win = new MockNode('#window');
    win._isRoot = true;
    doc.parentNode = win;
    doc._ownerWindow = win;

    const recordedDocListeners = [];
    const origDocAdd = doc.addEventListener.bind(doc);
    doc.addEventListener = (type, fn, o) => {
        const capture = typeof o === 'boolean' ? o : !!(o && o.capture);
        const passive = typeof o === 'object' && o ? !!o.passive : false;
        recordedDocListeners.push({ type, capture, passive });
        return origDocAdd(type, fn, o);
    };

    doc.documentElement = html;
    doc.head = head;
    doc.body = body;
    doc.readyState = 'complete';
    doc.title = opts.title || 'Test Video - YouTube';
    doc.fullscreenElement = null;
    doc.getElementById = (id) => doc.querySelector('#' + id);
    doc.createElement = (tag) => {
        const el = new MockNode(tag);
        el._ownerWindow = win;
        if (tag.toUpperCase() === 'VIDEO') {
            el.paused = true;
            el.ended = false;
            el.muted = false;
            el.volume = 1.0;
            el.currentTime = 0;
            el.duration = 120;
            el.videoWidth = 1280;
            el.videoHeight = 720;
            el.playbackRate = 1.0;
            el.readyState = 4;
            el.play = function() { return HTMLMediaElement.prototype.play.apply(this, arguments); };
            el.pause = function() { return HTMLMediaElement.prototype.pause.apply(this, arguments); };
        }
        return el;
    };
    doc.createElementNS = (_ns, tag) => doc.createElement(tag);

    const sandbox = {
        window: win,
        self: win,
        top: opts.isSubframe ? {} : win,
        document: doc,
        location,
        navigator: { language: opts.lang || 'en-US' },
        history: {
            length: 1,
            pushState(_s, _t, u) { if (u) location.href = u; },
            replaceState(_s, _t, u) { if (u) location.href = u; },
            back() {}
        },
        HTMLMediaElement,
        MutationObserver: MockMutationObserver,
        Event: MockEvent,
        MouseEvent: MockEvent,
        CustomEvent: MockEvent,
        KeyboardEvent: MockEvent,
        DOMException,
        Error,
        Promise,
        Response: function Response() {},
        Date: { now: () => currentTimeMs },
        Math,
        Number,
        String,
        Boolean,
        Array,
        Object,
        JSON: { parse: JSON.parse.bind(JSON), stringify: JSON.stringify.bind(JSON) },
        isFinite,
        setTimeout: (fn, ms) => {
            const id = nextTimerId++;
            timers.push({ id, fn, ms });
            return id;
        },
        clearTimeout: (id) => {
            const idx = timers.findIndex(t => t.id === id);
            if (idx !== -1) timers.splice(idx, 1);
        },
        setInterval: (fn, ms) => {
            const id = nextTimerId++;
            timers.push({ id, fn, ms, interval: true });
            return id;
        },
        clearInterval: (id) => {
            const idx = timers.findIndex(t => t.id === id);
            if (idx !== -1) timers.splice(idx, 1);
        },
        requestAnimationFrame: (fn) => {
            const id = nextTimerId++;
            timers.push({ id, fn, ms: 16 });
            return id;
        },
        cancelAnimationFrame: (id) => {
            const idx = timers.findIndex(t => t.id === id);
            if (idx !== -1) timers.splice(idx, 1);
        },
        console
    };
    sandbox.Response.prototype.json = function() { return Promise.resolve(this._body || {}); };

    // Bind window properties to sandbox
    Object.assign(win, {
        location,
        document: doc,
        history: sandbox.history,
        navigator: sandbox.navigator,
        HTMLMediaElement,
        MutationObserver: MockMutationObserver,
        Response: sandbox.Response,
        requestAnimationFrame: sandbox.requestAnimationFrame,
        cancelAnimationFrame: sandbox.cancelAnimationFrame,
        innerWidth: 412,
        innerHeight: 915,
        scrollX: 0,
        scrollY: 0,
        scrollTo(x, y) { win.scrollX = x; win.scrollY = y; },
        getComputedStyle(el) {
            return {
                display: el.hidden ? 'none' : 'block',
                visibility: 'visible',
                opacity: '1',
                position: el.style.position || 'static',
                backgroundColor: 'rgb(15, 15, 15)'
            };
        },
        __liteTubeIsBrowse: !!opts.isBrowse,
        __liteTubeInitialSettings: opts.settings || {}
    });
    win.window = win;
    win.top = sandbox.top;

    if (opts.webMessageListener) {
        win.__ltNative = opts.webMessageListener;
    }
    if (opts.androidBridge) {
        win.AndroidBridge = opts.androidBridge;
    }

    const ctx = vm.createContext(sandbox);

    return {
        win,
        doc,
        body,
        html,
        location,
        observers,
        recordedDocListeners,
        timers,
        sandbox,
        evalInContext(code) { return vm.runInContext(code, ctx); },
        advanceTime(ms) { currentTimeMs += ms; },
        runScript(name) { vm.runInContext(readScript(name), ctx, { filename: name }); },
        runAllScripts() { SCRIPT_ORDER.forEach(s => vm.runInContext(readScript(s), ctx, { filename: s })); },
        runBundle(isBrowse) {
            const bundle = '(function(){\n"use strict";\nif(window!==window.top)return;\n' +
                `window.__liteTubeIsBrowse=${!!isBrowse};\n` +
                SCRIPT_ORDER.map(readScript).join('\n;\n') +
                '\n})();';
            vm.runInContext(bundle, ctx, { filename: 'document_start_bundle.js' });
        }
    };
}

let passed = 0;
async function test(name, fn) {
    await fn();
    passed++;
    console.log(`PASS: ${name}`);
}

// 1. Static Security & CSS Invariants
await test('CSS invariants: no :has(), no tagless [class*=...], no .ad-showing hide, ambient/mini rules present', () => {
    const playerCss = readCss('player_ui.css');
    const cosmeticCss = readCss('cosmetic_rules.css');
    const baseCss = readCss('base_ux.css');

    for (const [label, css] of [['player_ui.css', playerCss], ['cosmetic_rules.css', cosmeticCss], ['base_ux.css', baseCss]]) {
        assert.ok(!css.includes(':has('), `${label} must not use :has()`);
        assert.ok(!/(^|[,\s])\[class\*=/m.test(css), `${label} must not use tagless [class*=...]`);
    }
    assert.ok(!/^\s*\.ad-showing\b/m.test(cosmeticCss), 'cosmetic_rules.css must never hide .ad-showing');
    assert.ok(playerCss.includes('data-litetube-ambient="off"'), 'player_ui.css must support data-litetube-ambient="off"');
    assert.ok(playerCss.includes('data-litetube-mini="1"'), 'player_ui.css must support data-litetube-mini="1"');
});

await test('JS Trusted Types CSP & bundle syntax: zero innerHTML/eval across all 7 scriptlets', () => {
    for (const name of SCRIPT_ORDER) {
        const src = readScript(name);
        assert.ok(!/\.innerHTML\b|\.outerHTML\b|insertAdjacentHTML|document\.write|\beval\s*\(|new Function\b/.test(src),
            `${name} violates Trusted Types CSP`);
        new vm.Script(src, { filename: name });
    }
    const combined = '(function(){if(window!==window.top)return;\n' + SCRIPT_ORDER.map(readScript).join('\n;\n') + '\n})();';
    new vm.Script(combined, { filename: 'combined_bundle.js' });
});

// 2. Subframe guard
await test('Subframe guard: window !== window.top installs nothing', () => {
    const env = createEnv({ isSubframe: true });
    env.runAllScripts();
    assert.equal(env.win.__liteTube, undefined);
    assert.equal(env.win.__bravePip, undefined);
    assert.equal(env.win.__liteTubeDefuserActive, undefined);
    assert.equal(env.win.__liteTubeBrowseInstalled, undefined);
});

// 3. Bridge routing (__ltNative primary + AndroidBridge fallback)
await test('core.bridge routes to window.__ltNative with exact JSON schema & falls back to AndroidBridge', () => {
    const posted = [];
    const env1 = createEnv({
        webMessageListener: { postMessage: (msg) => posted.push(JSON.parse(msg)) }
    });
    env1.runBundle(false);
    // Startup on /watch auto-fetches SponsorBlock & RYD via __ltNative
    assert.deepEqual(posted.map(p => p.type), ['fetchSponsorSegments', 'fetchDislikeCount']);
    posted.length = 0;

    const b = env1.win.__liteTube.bridge;
    assert.equal(b.openWatchLayer('https://m.youtube.com/watch?v=abc12345678'), true);
    assert.equal(b.minimizePlayer(), true);
    assert.equal(b.openSettings(), true);
    assert.equal(b.fetchSponsorSegments('abc12345678'), true);
    assert.equal(b.fetchDislikeCount('abc12345678'), true);
    assert.equal(b.requestDownload('abc12345678', 'My Title', 'My Channel'), true);
    assert.equal(b.onMediaState(true, 'abc12345678', 'My Title', 'My Channel', 1200, 60000, 1280, 720), true);

    assert.deepEqual(posted.map(p => p.type), [
        'openWatchLayer', 'minimizePlayer', 'openSettings',
        'fetchSponsorSegments', 'fetchDislikeCount', 'requestDownload', 'onMediaState'
    ]);
    assert.equal(posted[5].title, 'My Title');
    assert.equal(posted[6].videoWidth, 1280);
    assert.equal(posted[6].durMs, 60000);

    // Fallback when __ltNative is absent
    const legacyCalls = [];
    const env2 = createEnv({
        androidBridge: {
            openWatchLayer: (u) => legacyCalls.push(['openWatchLayer', u]),
            fetchSponsorSegments: (id) => legacyCalls.push(['fetchSponsorSegments', id])
        }
    });
    env2.runAllScripts();
    assert.equal(legacyCalls.length, 1);
    assert.equal(legacyCalls[0][0], 'fetchSponsorSegments');
    legacyCalls.length = 0;

    env2.win.__liteTube.bridge.openWatchLayer('https://m.youtube.com/watch?v=xyz98765432');
    env2.win.__liteTube.bridge.fetchSponsorSegments('xyz98765432');
    assert.equal(legacyCalls.length, 2);
    assert.equal(legacyCalls[0][0], 'openWatchLayer');
});

// 4. Ambient & Mini mode attributes
await test('Ambient blur 0 sets data-litetube-ambient="off" and setMiniMode toggles data-litetube-mini', () => {
    const env = createEnv({ settings: { ambientBlur: 0 } });
    env.runBundle(false);
    assert.equal(env.html.getAttribute('data-litetube-ambient'), 'off');

    env.win.__liteTube.applySettings({ ambientBlur: 25 });
    assert.equal(env.html.hasAttribute('data-litetube-ambient'), false);
    assert.equal(env.html.style.getPropertyValue('--lt-ambient-blur'), '25px');

    env.win.__liteTube.setMiniMode(true);
    assert.equal(env.html.getAttribute('data-litetube-mini'), '1');
    env.win.__liteTube.setMiniMode(false);
    assert.equal(env.html.hasAttribute('data-litetube-mini'), false);
});

// 5. SPA navigateWatch & stopAndReleaseMedia
await test('navigateWatch dispatches SPA anchor click inside ytm-app and falls back cleanly', () => {
    const env = createEnv();
    const ytmApp = env.doc.createElement('ytm-app');
    const video = env.doc.createElement('video');
    video.paused = false;
    ytmApp.appendChild(video);
    env.body.appendChild(ytmApp);
    env.runBundle(false);

    // Without YT SPA listener -> spa:fallback
    assert.equal(env.win.__liteTube.navigateWatch('/watch?v=newVideo1234'), 'spa:fallback');
    assert.equal(video.paused, true);

    // Invalid path -> spa:fallback
    assert.equal(env.win.__liteTube.navigateWatch('https://evil.com/watch?v=abc'), 'spa:fallback');

    // With YT SPA click router calling preventDefault() -> spa:ok
    let clickedHref = '';
    ytmApp.addEventListener('click', (ev) => {
        if (ev.target && ev.target.tagName === 'A') {
            clickedHref = ev.target.getAttribute('href');
            ev.preventDefault();
        }
    });
    assert.equal(env.win.__liteTube.navigateWatch('/watch?v=nextVid12345&t=30s'), 'spa:ok');
    assert.equal(clickedHref, '/watch?v=nextVid12345&t=30s');

    // stopAndReleaseMedia pauses & sets userPaused
    video.paused = false;
    assert.equal(env.win.__liteTube.stopAndReleaseMedia(), 'stopped');
    assert.equal(video.paused, true);
    assert.equal(env.win.__liteTube.state.userPaused, true);
});

// 6. syncMediaState deduplication (no 1Hz IPC storm)
await test('syncMediaState suppresses 1Hz Binder IPC storm during steady playback but syncs on seek/pause', () => {
    const posted = [];
    const env = createEnv({
        webMessageListener: {
            postMessage: (m) => {
                const parsed = JSON.parse(m);
                if (parsed.type === 'onMediaState') posted.push(parsed);
            }
        }
    });
    const video = env.doc.createElement('video');
    video.paused = false;
    video.currentTime = 10;
    env.body.appendChild(video);
    env.runBundle(false);

    env.win.__liteTube.syncMediaState(true);
    assert.equal(posted.length, 1);

    // 1 second later, normal playback advance (10s -> 11s): should NOT emit IPC!
    env.advanceTime(1000);
    video.currentTime = 11;
    env.win.__liteTube.syncMediaState(false);
    assert.equal(posted.length, 1);

    // 5 seconds later, normal playback advance (11s -> 16s): still within 3.5s drift & <15s!
    env.advanceTime(5000);
    video.currentTime = 16;
    env.win.__liteTube.syncMediaState(false);
    assert.equal(posted.length, 1);

    // Seek jump (16s -> 45s): drift > 3.5s -> MUST emit immediately!
    env.advanceTime(1000);
    video.currentTime = 45;
    env.win.__liteTube.syncMediaState(false);
    assert.equal(posted.length, 2);
    assert.equal(posted[1].posMs, 45000);

    // 15s heartbeat: MUST emit!
    env.advanceTime(15000);
    video.currentTime = 60;
    env.win.__liteTube.syncMediaState(false);
    assert.equal(posted.length, 3);
});

// 7. browse_interceptor non-hijack
await test('browse_interceptor opens watch links but does NOT hijack channel links, 3-dot buttons, or section siblings', () => {
    const opened = [];
    const env = createEnv({
        isBrowse: true,
        href: 'https://m.youtube.com/',
        pathname: '/',
        search: '',
        webMessageListener: {
            postMessage: (m) => {
                const parsed = JSON.parse(m);
                if (parsed.type === 'openWatchLayer') opened.push(parsed.url);
            }
        }
    });
    env.runBundle(true);

    const section = env.doc.createElement('ytm-item-section-renderer');
    const card = env.doc.createElement('ytm-video-with-context-renderer');
    const watchLink = env.doc.createElement('a');
    watchLink.setAttribute('href', '/watch?v=goodVid12345');
    const channelLink = env.doc.createElement('a');
    channelLink.setAttribute('href', '/@somechannel');
    const menuBtn = env.doc.createElement('button');
    const thumbSpan = env.doc.createElement('span');

    card.appendChild(watchLink);
    card.appendChild(channelLink);
    card.appendChild(menuBtn);
    card.appendChild(thumbSpan);
    section.appendChild(card);

    const emptySectionDiv = env.doc.createElement('div');
    section.appendChild(emptySectionDiv);
    env.body.appendChild(section);

    // Clicking channel link -> MUST NOT hijack
    channelLink.click();
    assert.equal(opened.length, 0);

    // Clicking 3-dot menu button -> MUST NOT hijack
    menuBtn.click();
    assert.equal(opened.length, 0);

    // Clicking empty div inside ytm-item-section-renderer -> MUST NOT hijack
    emptySectionDiv.click();
    assert.equal(opened.length, 0);

    // Clicking video card title/thumb -> opens watch layer
    thumbSpan.click();
    assert.equal(opened.length, 1);
    assert.equal(opened[0], 'https://m.youtube.com/watch?v=goodVid12345');

    // Clicking watch link directly -> opens watch layer
    watchLink.click();
    assert.equal(opened.length, 2);
});

// 8. youtube_defuser ad sanitize, programmatic pause bug fix, non-main video pause
await test('youtube_defuser sanitizes ad fields, fixes programmatic pause isTrusted bug, and scopes pause guard to main video', async () => {
    const env = createEnv();
    const player = env.doc.createElement('div');
    player.id = 'movie_player';
    const mainVideo = env.doc.createElement('video');
    mainVideo.paused = false;
    mainVideo.videoWidth = 1280;
    mainVideo.videoHeight = 720;
    const secondaryVideo = env.doc.createElement('video');
    secondaryVideo.paused = false;
    secondaryVideo.videoWidth = 0;
    secondaryVideo.videoHeight = 0;
    player.appendChild(mainVideo);
    env.body.appendChild(player);
    env.body.appendChild(secondaryVideo);
    env.runBundle(false);

    // JSON.parse ad field stripping inside VM
    const sanitized = env.evalInContext('JSON.parse(\'{"adPlacements":[1],"adSlots":[2],"playerAds":[3],"adBreakHeartbeatParams":"x","ok":true}\')');
    assert.equal(sanitized.ok, true);
    assert.equal(sanitized.adPlacements, undefined);
    assert.equal(sanitized.adSlots, undefined);
    assert.equal(sanitized.playerAds, undefined);
    assert.equal(sanitized.adBreakHeartbeatParams, undefined);

    // Response.prototype.json sanitization on /youtubei/v1/player
    const respSanitized = await env.evalInContext('(function(){ var r = new Response(); r.url = "https://m.youtube.com/youtubei/v1/player"; r._body = { adPlacements: [1], playerResponse: { playerAds: [2], videoDetails: { videoId: "abc" } } }; return r.json(); })()');
    assert.equal(respSanitized.adPlacements, undefined);
    assert.equal(respSanitized.playerResponse.playerAds, undefined);
    assert.equal(respSanitized.playerResponse.videoDetails.videoId, 'abc');

    // Programmatic pause event (isTrusted=true, no recent touch, no allowPauseUntil) MUST NOT set userPaused=true
    mainVideo.dispatchEvent(new MockEvent('pause', { bubbles: true, isTrusted: true }));
    assert.equal(env.win.__liteTube.state.userPaused, false);

    // Touch on player + pause event -> MUST set userPaused=true
    player.dispatchEvent(new MockEvent('pointerdown', { bubbles: true }));
    mainVideo.dispatchEvent(new MockEvent('pause', { bubbles: true, isTrusted: true }));
    assert.equal(env.win.__liteTube.state.userPaused, true);

    // Background mode blocks main video pause, but allows secondary video pause!
    env.win.__liteTube.state.userPaused = false;
    env.win.__liteTube.state.allowPauseUntil = 0;
    env.win.__liteTube.setMode('BACKGROUND_AUDIO');
    mainVideo.paused = false;
    mainVideo.pause();
    assert.equal(mainVideo.paused, false, 'main video pause must be blocked in BACKGROUND_AUDIO');

    secondaryVideo.paused = false;
    secondaryVideo.pause();
    assert.equal(secondaryVideo.paused, true, 'secondary video must still be pausable in BACKGROUND_AUDIO');

    // PiP pause() followed by exit() keeps userPaused=true and preserves allowPauseUntil
    env.win.__bravePip.enter();
    env.win.__bravePip.pause();
    env.win.__bravePip.exit();
    assert.equal(env.win.__liteTube.state.userPaused, true);
    assert.ok(env.win.__liteTube.state.allowPauseUntil > 0, 'allowPauseUntil must stay armed after pause()+exit()');
});

// 9. sponsorblock null-proto safety & skip/undo
await test('sponsorblock uses null-proto maps, skips sponsor segment, and supports Undo', () => {
    const env = createEnv({ href: 'https://m.youtube.com/watch?v=sbTestVid11', search: '?v=sbTestVid11' });
    const video = env.doc.createElement('video');
    video.paused = false;
    video.currentTime = 15;
    video.duration = 120;
    env.body.appendChild(video);
    env.runBundle(false);

    // Inject segment with prototype-colliding UUID "__proto__" and "constructor"
    env.win.__liteTubeSponsor.onSegments('sbTestVid11', [
        { uuid: 'constructor', category: 'sponsor', start: 10, end: 30 }
    ]);
    assert.equal(video.currentTime, 30, 'should skip constructor-UUID segment cleanly');

    // Click Undo button on toast
    const toast = env.doc.getElementById('__lt_sb_toast');
    assert.ok(toast, 'skip toast should be mounted');
    const undoBtn = toast.querySelector('button');
    assert.ok(undoBtn, 'undo button should exist');
    undoBtn.click();
    assert.equal(video.currentTime, 10, 'undo should seek back to segment start');

    // Subsequent timeupdate inside undone segment must NOT re-skip
    video.currentTime = 15;
    video.dispatchEvent(new MockEvent('timeupdate', { bubbles: true }));
    assert.equal(video.currentTime, 15, 'undone segment should not re-skip');
});

// 10. return_dislike injection & null error unlock
await test('return_dislike unlocks requestedVideoId on null failure and injects count + ratio bar on success', () => {
    const requested = [];
    const env = createEnv({
        href: 'https://m.youtube.com/watch?v=rydTestVid1',
        search: '?v=rydTestVid1',
        webMessageListener: {
            postMessage: (m) => {
                const msg = JSON.parse(m);
                if (msg.type === 'fetchDislikeCount') requested.push(msg.videoId);
            }
        }
    });
    const segWrap = env.doc.createElement('segmented-like-dislike-button-view-model');
    const dModel = env.doc.createElement('dislike-button-view-model');
    const dBtn = env.doc.createElement('button');
    dModel.appendChild(dBtn);
    segWrap.appendChild(dModel);
    env.body.appendChild(segWrap);
    env.runBundle(false);

    assert.equal(requested.length, 1);

    // Native reports network failure (null) -> unlocks retry!
    env.win.__liteTubeRyd.onVotes('rydTestVid1', null);
    env.win.dispatchEvent(new MockEvent('popstate'));
    assert.equal(requested.length, 2, 'null failure must unlock requestedVideoId for retry');

    // Native delivers votes -> injects span + ratio bar
    env.win.__liteTubeRyd.onVotes('rydTestVid1', { likes: 900, dislikes: 100 });
    const countSpan = dBtn.querySelector('[data-lt-ryd-count="1"]');
    assert.ok(countSpan, 'dislike count span should be injected');
    assert.equal(countSpan.textContent, '100');
    assert.ok(env.doc.getElementById('__lt_ryd_ratio_bar'), 'ratio bar should be rendered');
});

// 11. download_button passive listeners & no observer storm on non-action-bar buttons
await test('download_button uses zero non-passive touchstart and never observes class/style on body', () => {
    const downloads = [];
    const env = createEnv({
        href: 'https://m.youtube.com/watch?v=dlTestVid11',
        search: '?v=dlTestVid11',
        webMessageListener: {
            postMessage: (m) => {
                const msg = JSON.parse(m);
                if (msg.type === 'requestDownload') downloads.push(msg);
            }
        }
    });
    const subscribeBtn = env.doc.createElement('button');
    const subWrap = env.doc.createElement('ytm-subscribe-button-renderer');
    subWrap.appendChild(subscribeBtn);
    env.body.appendChild(subWrap);

    const nativeDlRenderer = env.doc.createElement('ytm-download-button-renderer');
    const nativeDlBtn = env.doc.createElement('button');
    nativeDlRenderer.appendChild(nativeDlBtn);
    env.body.appendChild(nativeDlRenderer);

    const actionBar = env.doc.createElement('ytm-slim-video-action-bar-renderer');
    const moreBtn = env.doc.createElement('button');
    moreBtn.setAttribute('aria-label', 'More actions');
    actionBar.appendChild(moreBtn);
    env.body.appendChild(actionBar);

    env.runBundle(false);

    // No touchstart listener on document at all!
    const touchStarts = env.recordedDocListeners.filter(l => l.type === 'touchstart');
    assert.equal(touchStarts.length, 0, 'download_button must not register touchstart');

    // Every pointerdown listener on document must be passive
    const nonPassivePointer = env.recordedDocListeners.filter(l => l.type === 'pointerdown' && !l.passive);
    assert.equal(nonPassivePointer.length, 0, 'pointerdown listener on document must be passive');

    // Tapping Subscribe button must NOT start any MutationObserver
    const obsCountBefore = env.observers.length;
    subscribeBtn.dispatchEvent(new MockEvent('pointerdown', { bubbles: true }));
    subscribeBtn.click();
    assert.equal(env.observers.length, obsCountBefore, 'Subscribe tap must not arm MutationObserver');

    // Tapping More actions arms MutationObserver WITHOUT class or style in attributeFilter!
    moreBtn.dispatchEvent(new MockEvent('pointerdown', { bubbles: true }));
    assert.equal(env.observers.length, obsCountBefore + 1);
    const obsCfg = env.observers[env.observers.length - 1].observations[0].config;
    assert.ok(!obsCfg.attributeFilter.includes('class'), 'menuObserver must not watch class');
    assert.ok(!obsCfg.attributeFilter.includes('style'), 'menuObserver must not watch style');

    // Clicking native download button triggers core.bridge.requestDownload
    nativeDlBtn.click();
    assert.equal(downloads.length, 1);
    assert.equal(downloads[0].videoId, 'dlTestVid11');
});

// 12. Watch action bar (Compactify Vietnamese + wrappers): icon-only Download strictly between Share and Gemini
await test('download_button places frameless icon-only button strictly between Share and Gemini (Vietnamese + wrappers)', () => {
    const downloads = [];
    const env = createEnv({
        href: 'https://m.youtube.com/watch?v=compactVi11',
        search: '?v=compactVi11',
        webMessageListener: {
            postMessage: (m) => {
                const msg = JSON.parse(m);
                if (msg.type === 'requestDownload') downloads.push(msg);
            }
        }
    });

    const host = env.doc.createElement('yt-compactify-video-action-bar-view-model');
    host.className = 'ytCompactifyVideoActionBarViewModelHost';

    const channelBar = env.doc.createElement('div');
    channelBar.className = 'ytCompactifyVideoActionBarViewModelChannelBarContainer';
    const subBtn = env.doc.createElement('button');
    subBtn.setAttribute('aria-label', 'Đăng ký');
    channelBar.appendChild(subBtn);
    host.appendChild(channelBar);

    const bar = env.doc.createElement('div');
    bar.className = 'ytCompactifyVideoActionBarViewModelActionButtons';

    const likeSeg = env.doc.createElement('segmented-like-dislike-button-view-model');
    const likeModel = env.doc.createElement('like-button-view-model');
    const likeBtn = env.doc.createElement('button');
    likeBtn.setAttribute('aria-label', 'Thích');
    likeModel.appendChild(likeBtn);
    const dislikeModel = env.doc.createElement('dislike-button-view-model');
    const dislikeBtn = env.doc.createElement('button');
    dislikeBtn.setAttribute('aria-label', 'Không thích');
    dislikeModel.appendChild(dislikeBtn);
    likeSeg.appendChild(likeModel);
    likeSeg.appendChild(dislikeModel);

    const shareWrap = env.doc.createElement('button-view-model');
    const shareBtn = env.doc.createElement('button');
    shareBtn.setAttribute('aria-label', 'Chia sẻ');
    shareWrap.appendChild(shareBtn);

    const geminiWrap = env.doc.createElement('yt-button-view-model');
    const geminiBtn = env.doc.createElement('button');
    geminiBtn.setAttribute('aria-label', 'Hỏi');
    geminiWrap.appendChild(geminiBtn);

    const moreWrap = env.doc.createElement('button-view-model');
    const moreBtn = env.doc.createElement('button');
    moreBtn.setAttribute('aria-label', 'Thao tác khác');
    moreWrap.appendChild(moreBtn);

    bar.appendChild(likeSeg);
    bar.appendChild(shareWrap);
    bar.appendChild(geminiWrap);
    bar.appendChild(moreWrap);
    host.appendChild(bar);
    env.body.appendChild(host);

    env.runBundle(false);

    const dlBtn = env.doc.getElementById('__lt_watch_download_btn');
    assert.ok(dlBtn, 'watch download button must be mounted');
    assert.equal(dlBtn.parentNode, bar, 'download button must be a direct child of compact action bar');
    assert.deepEqual(
        bar.children,
        [likeSeg, shareWrap, dlBtn, geminiWrap, moreWrap],
        'download button must sit strictly between Share and Gemini'
    );
    assert.equal(dlBtn.textContent, '', 'download button must be icon-only (no text label)');
    assert.ok(dlBtn.querySelector('svg'), 'download button must render an SVG icon');
    assert.ok(dlBtn.style.cssText.includes('background:transparent'), 'compact button must be frameless/transparent');

    // Clicking triggers requestDownload ONCE and does NOT arm overflow MutationObserver
    const obsBefore = env.observers.length;
    dlBtn.dispatchEvent(new MockEvent('pointerdown', { bubbles: true }));
    dlBtn.click();
    assert.equal(downloads.length, 1);
    assert.equal(downloads[0].videoId, 'compactVi11');
    assert.equal(env.observers.length, obsBefore, 'clicking download button must not arm overflow observer');

    // Idempotency across re-mount & SPA nav
    env.win.__liteTubeDownloadBtn.ensureMounted();
    env.win.dispatchEvent(new MockEvent('yt-navigate-finish'));
    assert.equal(bar.querySelectorAll('#__lt_watch_download_btn').length, 1, 'must never duplicate watch download button');
    assert.deepEqual(bar.children, [likeSeg, shareWrap, dlBtn, geminiWrap, moreWrap]);
});

// 13. English labels inside nested wrapper + late Gemini hydration re-positioning
await test('download_button handles English Share/Ask in nested group and re-positions after late Gemini hydration', () => {
    const env = createEnv({ href: 'https://m.youtube.com/watch?v=compactEn11', search: '?v=compactEn11' });
    const bar = env.doc.createElement('div');
    bar.className = 'ytCompactifyVideoActionBarViewModelActionButtons';

    const likeSeg = env.doc.createElement('segmented-like-dislike-button-view-model');
    const likeBtn = env.doc.createElement('button');
    likeBtn.setAttribute('aria-label', 'Like');
    likeSeg.appendChild(likeBtn);

    const group = env.doc.createElement('div');
    const shareWrap = env.doc.createElement('yt-button-view-model');
    const shareBtn = env.doc.createElement('button');
    shareBtn.setAttribute('aria-label', 'Share');
    shareWrap.appendChild(shareBtn);

    const moreWrap = env.doc.createElement('yt-button-view-model');
    const moreBtn = env.doc.createElement('button');
    moreBtn.setAttribute('aria-label', 'More actions');
    moreWrap.appendChild(moreBtn);

    group.appendChild(shareWrap);
    group.appendChild(moreWrap);
    bar.appendChild(likeSeg);
    bar.appendChild(group);
    env.body.appendChild(bar);

    env.runBundle(false);

    // Initially no Gemini -> right after Share, before More
    const dlBtn = env.doc.getElementById('__lt_watch_download_btn');
    assert.ok(dlBtn);
    assert.deepEqual(group.children, [shareWrap, dlBtn, moreWrap], 'without Gemini: placed right after Share, before More');

    // Re-running ensureMounted before Gemini arrives MUST hit alreadyInPlace (zero redundant insertBefore/style rewrite)
    let insertCalls = 0;
    const origInsertBefore = group.insertBefore.bind(group);
    group.insertBefore = (c, ref) => { insertCalls++; return origInsertBefore(c, ref); };
    dlBtn.style.cssText = 'sentinel:unchanged;';
    env.win.__liteTubeDownloadBtn.ensureMounted();
    assert.equal(insertCalls, 0, 'alreadyInPlace must skip redundant DOM move when Gemini is absent');
    assert.equal(dlBtn.style.cssText, 'sentinel:unchanged;', 'alreadyInPlace must skip redundant style rewrite');
    group.insertBefore = origInsertBefore;

    // Simulate late Gemini/Ask hydration inserted before Download ([Share, Ask, Download, More])
    const askWrap = env.doc.createElement('yt-button-view-model');
    const askBtn = env.doc.createElement('button');
    askBtn.setAttribute('aria-label', 'Ask');
    askWrap.appendChild(askBtn);
    group.insertBefore(askWrap, dlBtn);
    assert.deepEqual(group.children, [shareWrap, askWrap, dlBtn, moreWrap]);

    // Re-run mount -> must move existing button strictly between Share and Ask with zero duplicates
    env.win.__liteTubeDownloadBtn.ensureMounted();
    assert.equal(group.querySelectorAll('#__lt_watch_download_btn').length, 1);
    assert.deepEqual(group.children, [shareWrap, dlBtn, askWrap, moreWrap], 'must re-position strictly between Share and Ask');
});

// 14. Classic ytm-slim-video-action-bar-renderer layout
await test('download_button mounts cleanly in classic ytm-slim-video-action-bar-renderer layout', () => {
    const downloads = [];
    const env = createEnv({
        href: 'https://m.youtube.com/watch?v=classicVid1',
        search: '?v=classicVid1',
        webMessageListener: {
            postMessage: (m) => {
                const msg = JSON.parse(m);
                if (msg.type === 'requestDownload') downloads.push(msg);
            }
        }
    });

    const slimBar = env.doc.createElement('ytm-slim-video-action-bar-renderer');
    const actions = env.doc.createElement('div');
    actions.className = 'slim-video-action-bar-actions';

    const likeWrap = env.doc.createElement('ytm-segmented-like-dislike-button-renderer');
    const likeBtn = env.doc.createElement('button');
    likeBtn.setAttribute('aria-label', 'Like');
    likeWrap.appendChild(likeBtn);

    const shareWrap = env.doc.createElement('ytm-button-renderer');
    const shareBtn = env.doc.createElement('button');
    shareBtn.setAttribute('aria-label', 'Share');
    shareWrap.appendChild(shareBtn);

    const saveWrap = env.doc.createElement('ytm-button-renderer');
    const saveBtn = env.doc.createElement('button');
    saveBtn.setAttribute('aria-label', 'Save');
    saveWrap.appendChild(saveBtn);

    actions.appendChild(likeWrap);
    actions.appendChild(shareWrap);
    actions.appendChild(saveWrap);
    slimBar.appendChild(actions);
    env.body.appendChild(slimBar);

    env.runBundle(false);

    const dlBtn = env.doc.getElementById('__lt_watch_download_btn');
    assert.ok(dlBtn, 'classic bar download button must mount');
    assert.deepEqual(actions.children, [likeWrap, shareWrap, dlBtn, saveWrap], 'classic bar places Download right after Share');

    dlBtn.click();
    assert.equal(downloads.length, 1);
    assert.equal(downloads[0].videoId, 'classicVid1');
});

// 15. Unknown locale positional fallback in compact bar ([Like, Share, Gemini, More])
await test('download_button falls back positionally between Share and Gemini for unrecognized locales', () => {
    const env = createEnv({ href: 'https://m.youtube.com/watch?v=localeVid11', search: '?v=localeVid11' });
    const bar = env.doc.createElement('div');
    bar.className = 'ytCompactifyVideoActionBarViewModelActionButtons';

    const likeSeg = env.doc.createElement('segmented-like-dislike-button-view-model');
    likeSeg.appendChild(env.doc.createElement('button'));

    const btn0Wrap = env.doc.createElement('button-view-model');
    const btn0 = env.doc.createElement('button');
    btn0.setAttribute('aria-label', '共有'); // Japanese Share
    btn0Wrap.appendChild(btn0);

    const btn1Wrap = env.doc.createElement('button-view-model');
    const btn1 = env.doc.createElement('button');
    btn1.setAttribute('aria-label', '質問'); // Japanese Ask
    btn1Wrap.appendChild(btn1);

    const btn2Wrap = env.doc.createElement('button-view-model');
    const btn2 = env.doc.createElement('button');
    btn2.setAttribute('aria-label', 'その他'); // Japanese More
    btn2Wrap.appendChild(btn2);

    bar.appendChild(likeSeg);
    bar.appendChild(btn0Wrap);
    bar.appendChild(btn1Wrap);
    bar.appendChild(btn2Wrap);
    env.body.appendChild(bar);

    env.runBundle(false);

    const dlBtn = env.doc.getElementById('__lt_watch_download_btn');
    assert.ok(dlBtn);
    assert.deepEqual(bar.children, [likeSeg, btn0Wrap, dlBtn, btn1Wrap, btn2Wrap]);
});

// 16. Tier 2 narrow-wrapper guard: Like/Dislike isolated in own div inside compact host
await test('download_button Tier 2 host fallback does not trap inside narrow Like/Dislike wrapper', () => {
    const env = createEnv({ href: 'https://m.youtube.com/watch?v=narrowWrap1', search: '?v=narrowWrap1' });
    const host = env.doc.createElement('yt-compactify-video-action-bar-view-model');

    const likeWrapper = env.doc.createElement('div');
    const likeSeg = env.doc.createElement('segmented-like-dislike-button-view-model');
    const likeBtn = env.doc.createElement('button');
    likeBtn.setAttribute('aria-label', 'Like');
    const dislikeBtn = env.doc.createElement('button');
    dislikeBtn.setAttribute('aria-label', 'Dislike');
    likeSeg.appendChild(likeBtn);
    likeSeg.appendChild(dislikeBtn);
    likeWrapper.appendChild(likeSeg);

    const actionsGroup = env.doc.createElement('div');
    const shareWrap = env.doc.createElement('button-view-model');
    const shareBtn = env.doc.createElement('button');
    shareBtn.setAttribute('aria-label', 'Chia sẻ');
    shareWrap.appendChild(shareBtn);

    const geminiWrap = env.doc.createElement('button-view-model');
    const geminiBtn = env.doc.createElement('button');
    geminiBtn.setAttribute('aria-label', 'Hỏi');
    geminiWrap.appendChild(geminiBtn);

    actionsGroup.appendChild(shareWrap);
    actionsGroup.appendChild(geminiWrap);
    host.appendChild(likeWrapper);
    host.appendChild(actionsGroup);
    env.body.appendChild(host);

    env.runBundle(false);

    const dlBtn = env.doc.getElementById('__lt_watch_download_btn');
    assert.ok(dlBtn, 'download button must mount in host actions group');
    assert.deepEqual(actionsGroup.children, [shareWrap, dlBtn, geminiWrap], 'must not be trapped in likeWrapper');
});

// 17. Browse Home inline preview autoplay blocking when player is active
await test('setBrowseAutoplayBlocked(true) blocks Home preview play(), pauses active previews, and preserves card click', async () => {
    const opened = [];
    const env = createEnv({
        isBrowse: true,
        href: 'https://m.youtube.com/',
        pathname: '/',
        search: '',
        webMessageListener: {
            postMessage: (m) => {
                const msg = JSON.parse(m);
                if (msg.type === 'openWatchLayer') opened.push(msg.url);
            }
        }
    });

    const card = env.doc.createElement('ytm-video-with-context-renderer');
    const link = env.doc.createElement('a');
    link.setAttribute('href', '/watch?v=homeCard123');
    const previewVideo = env.doc.createElement('video');
    previewVideo.paused = false;
    previewVideo.autoplay = true;
    previewVideo.preload = 'auto';
    card.appendChild(link);
    card.appendChild(previewVideo);
    env.body.appendChild(card);

    env.runBundle(true);

    // Even if youtube_defuser has protectPlayUntil / BACKGROUND_AUDIO armed, blocking must pause immediately
    env.win.__liteTube.setMode('BACKGROUND_AUDIO');
    env.win.__liteTube.state.protectPlayUntil = Date.now() + 5000;
    const res = env.win.__liteTube.setBrowseAutoplayBlocked(true);
    assert.equal(res, 'browse-autoplay:blocked');
    assert.equal(previewVideo.paused, true, 'already-playing Home preview must be paused immediately');
    assert.equal(previewVideo.autoplay, false);
    assert.equal(previewVideo.preload, 'none');

    // Subsequent video.play() must reject with NotAllowedError and stay paused
    let rejectedErr = null;
    try {
        await previewVideo.play();
    } catch (err) {
        rejectedErr = err;
    }
    assert.ok(rejectedErr, 'previewVideo.play() must reject when blocked');
    assert.equal(rejectedErr.name, 'NotAllowedError');
    assert.equal(previewVideo.paused, true);

    // Belt-and-suspenders: native play/playing event pauses video immediately
    previewVideo.paused = false;
    previewVideo.dispatchEvent(new MockEvent('play', { bubbles: true }));
    assert.equal(previewVideo.paused, true, 'play event guard must immediately re-pause Home preview');

    // Clicking the video card must still open the watch layer cleanly
    link.click();
    assert.equal(opened.length, 1);
    assert.equal(opened[0], 'https://m.youtube.com/watch?v=homeCard123');

    // Disabling block restores normal Home video.play()
    assert.equal(env.win.__liteTube.setBrowseAutoplayBlocked(false), 'browse-autoplay:allowed');
    await previewVideo.play();
    assert.equal(previewVideo.paused, false, 'video.play() must succeed once unblocked');
});

// 18. Shorts in Browse and Watch routes are NEVER blocked even when setBrowseAutoplayBlocked(true)
await test('setBrowseAutoplayBlocked(true) never blocks /shorts/ in Browse or /watch in Player', async () => {
    // Shorts inside browseWebView
    const shortsEnv = createEnv({
        isBrowse: true,
        href: 'https://m.youtube.com/shorts/abc12345678',
        pathname: '/shorts/abc12345678',
        search: ''
    });
    const shortsVideo = shortsEnv.doc.createElement('video');
    shortsVideo.paused = true;
    shortsEnv.body.appendChild(shortsVideo);
    shortsEnv.runBundle(true);

    shortsEnv.win.__liteTube.setBrowseAutoplayBlocked(true);
    await shortsVideo.play();
    assert.equal(shortsVideo.paused, false, 'Shorts in Browse must NOT be blocked');

    // Watch route inside browseWebView
    const browseWatchEnv = createEnv({
        isBrowse: true,
        href: 'https://m.youtube.com/watch?v=abc12345678',
        pathname: '/watch',
        search: '?v=abc12345678'
    });
    const browseWatchVideo = browseWatchEnv.doc.createElement('video');
    browseWatchVideo.paused = true;
    browseWatchEnv.body.appendChild(browseWatchVideo);
    browseWatchEnv.runBundle(true);

    browseWatchEnv.win.__liteTube.setBrowseAutoplayBlocked(true);
    await browseWatchVideo.play();
    assert.equal(browseWatchVideo.paused, false, '/watch must NOT be blocked');

    // Watch route inside playerWebView (isBrowse = false)
    const playerEnv = createEnv({
        isBrowse: false,
        href: 'https://m.youtube.com/watch?v=abc12345678',
        pathname: '/watch',
        search: '?v=abc12345678'
    });
    const playerVideo = playerEnv.doc.createElement('video');
    playerVideo.paused = true;
    playerEnv.body.appendChild(playerVideo);
    playerEnv.runBundle(false);

    playerEnv.win.__liteTube.setBrowseAutoplayBlocked(true);
    await playerVideo.play();
    assert.equal(playerVideo.paused, false, 'playerWebView watch video must NOT be blocked');
});

console.log(`\nALL ${passed} SCRIPTLET & CSS TESTS PASSED!`);
