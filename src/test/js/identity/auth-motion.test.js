const { describe, test } = require('node:test');
const assert = require('node:assert');
const AuthMotion = require('../../../main/resources/static/js/identity/auth-motion.js');

describe('AUTH-PROD-MOTION01 Living Authentication Scene Engine Unit Tests', () => {
    test('1. Dark ignition progresses ember -> ignition -> resting S1 and settles immediately under reduced motion', () => {
        const ember = AuthMotion.computeIgnitionState(0.3, false);
        assert.strictEqual(ember.wickPhase, 'ember');
        assert.strictEqual(ember.flameBirth, 0);
        assert.ok(ember.ambientBrightness < 0.05);

        const igniting = AuthMotion.computeIgnitionState(1.2, false);
        assert.strictEqual(igniting.wickPhase, 'ignition');
        assert.ok(igniting.flameBirth > 0.3 && igniting.flameBirth < 1.0);

        const resting = AuthMotion.computeIgnitionState(3.0, false);
        assert.strictEqual(resting.wickPhase, 'lit');
        assert.strictEqual(resting.flameBirth, 1.0);
        assert.strictEqual(resting.ambientBrightness, AuthMotion.IGNITION_CONFIG.restingBrightness);

        const reduced = AuthMotion.computeIgnitionState(0.0, true);
        assert.strictEqual(reduced.wickPhase, 'lit');
        assert.strictEqual(reduced.flameBirth, 1.0);
        assert.strictEqual(reduced.ambientBrightness, AuthMotion.IGNITION_CONFIG.restingBrightness);
    });

    test('2. Email progression reaches full S2 (Dark) and full morning reveal (Light) at 10 non-space chars', () => {
        assert.strictEqual(AuthMotion.computeEmailBrightness(0, false), 0);
        assert.strictEqual(AuthMotion.computeEmailBrightness(0, true), 0.64);
        assert.ok(AuthMotion.computeEmailBrightness(5, true) > 0.8);
        assert.strictEqual(AuthMotion.computeEmailBrightness(10, true), 1.0);

        const lightIdle = AuthMotion.computeDaylightTargets(0, false, false);
        assert.strictEqual(lightIdle.daylightTarget, 0);
        const lightFocus = AuthMotion.computeDaylightTargets(0, true, false);
        assert.strictEqual(lightFocus.daylightTarget, 0.24);
        const lightMid = AuthMotion.computeDaylightTargets(5, true, false);
        assert.ok(lightMid.daylightTarget > 0.5 && lightMid.daylightTarget < 0.9);
        const lightFull = AuthMotion.computeDaylightTargets(10, true, false);
        assert.strictEqual(lightFull.daylightTarget, 1.0);
        const lightGoogle = AuthMotion.computeDaylightTargets(0, false, true);
        assert.strictEqual(lightGoogle.daylightTarget, 1.0);
        assert.strictEqual(lightGoogle.lifeResponseTarget, 1.0);
    });

    test('3. Page-turn eligibility enforces >0.50 lit wick in Dark and wickless daylight layers in Light', () => {
        assert.strictEqual(
            AuthMotion.isPageTurnEligible({
                theme: 'dark',
                reduced: false,
                paused: false,
                tabHidden: false,
                wickPhase: 'ember',
                flameBirth: 0,
                currentLight: 0.04,
                bookLayersReady: true
            }),
            false
        );

        assert.strictEqual(
            AuthMotion.isPageTurnEligible({
                theme: 'dark',
                reduced: false,
                paused: false,
                tabHidden: false,
                wickPhase: 'lit',
                flameBirth: 1.0,
                currentLight: 0.50,
                bookLayersReady: true
            }),
            false
        );

        assert.strictEqual(
            AuthMotion.isPageTurnEligible({
                theme: 'dark',
                reduced: false,
                paused: false,
                tabHidden: false,
                wickPhase: 'lit',
                flameBirth: 1.0,
                currentLight: 0.57,
                bookLayersReady: true
            }),
            true
        );

        assert.strictEqual(
            AuthMotion.isPageTurnEligible({
                theme: 'light',
                reduced: false,
                paused: false,
                tabHidden: false,
                wickPhase: 'extinguished',
                flameBirth: 0,
                currentLight: 0,
                dayBookLayersReady: true
            }),
            true
        );

        assert.strictEqual(
            AuthMotion.isPageTurnEligible({
                theme: 'light',
                reduced: true,
                paused: false,
                tabHidden: false,
                dayBookLayersReady: true
            }),
            false
        );
    });

    test('4. Active-theme asset lists are strictly segregated and Light locks exclusively to Variant B', () => {
        const darkUrls = AuthMotion.buildThemeAssetList('dark', true);
        assert.strictEqual(darkUrls.length, 39);
        assert.ok(darkUrls.every((u) => u.startsWith('/images/auth/dark/')));
        assert.ok(!darkUrls.some((u) => u.includes('/light/')));

        const lightUrls = AuthMotion.buildThemeAssetList('light', true);
        assert.strictEqual(lightUrls.length, 28);
        assert.ok(lightUrls.every((u) => u.startsWith('/images/auth/light/')));
        assert.ok(!lightUrls.some((u) => u.includes('/dark/')));
        assert.ok(lightUrls.includes('/images/auth/light/daylight-lamp-relight-b-ambient.png'));
        assert.ok(lightUrls.includes('/images/auth/light/daylight-lamp-relight-b-reveal.png'));
        assert.ok(!lightUrls.some((u) => u.includes('relight-a')));
        assert.ok(!lightUrls.some((u) => u.endsWith('/daylight-lamp-ambient.png') || u.endsWith('/daylight-lamp-reveal.png')));
    });

    test('5. Stacked breakpoint matches auth.css (1024px) and oil-to-stage projection lands inside lamp bounds', () => {
        assert.strictEqual(AuthMotion.STACKED_BREAKPOINT_PX, 1024);

        const desktopOilCenter = AuthMotion.oilToStageCoords(AuthMotion.OIL_POOL.cx, AuthMotion.OIL_POOL.cy, false);
        // Desktop lamp box: x in [160.0, 424.0], y in [382.0, 569.0]
        assert.ok(desktopOilCenter.x > 160 && desktopOilCenter.x < 424);
        assert.ok(desktopOilCenter.y > 382 && desktopOilCenter.y < 569);

        const stackedOilCenter = AuthMotion.oilToStageCoords(AuthMotion.OIL_POOL.cx, AuthMotion.OIL_POOL.cy, true);
        // Stacked lamp box: x in [64.0, 393.8], y in [357.1, 696.4]
        assert.ok(stackedOilCenter.x > 64 && stackedOilCenter.x < 394);
        assert.ok(stackedOilCenter.y > 357 && stackedOilCenter.y < 697);
    });

    test('6. Light Theme morning sun rays are visibly active at ambient, strengthen with Email, and peak on Google hover', () => {
        const ambient = AuthMotion.computeMorningRayStrength(0, false);
        const midEmail = AuthMotion.computeMorningRayStrength(0.5, false);
        const fullEmail = AuthMotion.computeMorningRayStrength(1.0, false);
        const googleHero = AuthMotion.computeMorningRayStrength(0.0, true);

        assert.ok(ambient >= 0.50 && ambient <= 0.65);
        assert.ok(midEmail > ambient && midEmail < fullEmail);
        assert.ok(fullEmail >= 0.85 && fullEmail < googleHero);
        assert.strictEqual(googleHero, 1.0);
    });

    test('7. Sunbeam field touches both lamp and book and fades to 0 outside the shafts for dust coupling', () => {
        const atLamp = AuthMotion.sampleSunbeamField(292, 475, false);
        const atBook = AuthMotion.sampleSunbeamField(538, 594, false);
        const farOutside = AuthMotion.sampleSunbeamField(890, 120, false);

        assert.ok(atLamp > 0.35, `Expected sunlight at lamp > 0.35, got ${atLamp}`);
        assert.ok(atBook > 0.35, `Expected sunlight at book > 0.35, got ${atBook}`);
        assert.strictEqual(farOutside, 0);

        const mobileLamp = AuthMotion.sampleSunbeamField(228, 526, true);
        const mobileBook = AuthMotion.sampleSunbeamField(630, 657, true);
        assert.ok(mobileLamp > 0.35);
        assert.ok(mobileBook > 0.35);
    });
});

// =============================================================================
// CINEMATIC-TRANSITION-IMPL01 — Deterministic State Machine & Lifecycle Tests
// =============================================================================

function createMockAuthDomEnv(opts = {}) {
    const initialTheme = opts.initialTheme || 'dark';
    let reducedMotion = Boolean(opts.reducedMotion);
    let visibilityState = 'visible';
    const imageRequests = [];
    const createdImages = [];
    const dispatchedEvents = [];
    const passwordInputListeners = [];
    let nextRafId = 1;
    let rafQueue = new Map();
    let maxConcurrentRaf = 0;
    let nowMs = 0;
    let nextTimerId = 1;
    const timers = new Map();
    const reducedListeners = [];
    const docListeners = new Map();
    const winListeners = new Map();

    const makeStyle = () => {
        const props = new Map();
        return new Proxy(
            {
                setProperty(k, v) { props.set(k, String(v)); },
                removeProperty(k) { props.delete(k); },
                getPropertyValue(k) { return props.get(k) || ''; },
                _props: props
            },
            {
                get(target, prop) {
                    if (prop in target) return target[prop];
                    return props.get(String(prop)) || '';
                },
                set(target, prop, value) {
                    if (prop in target) target[prop] = value;
                    else props.set(String(prop), String(value));
                    return true;
                }
            }
        );
    };

    const makeCtx = () => {
        const noop = () => {};
        const grad = { addColorStop: noop };
        return {
            save: noop, restore: noop, clearRect: noop, fillRect: noop, strokeRect: noop,
            beginPath: noop, closePath: noop, moveTo: noop, lineTo: noop, bezierCurveTo: noop, quadraticCurveTo: noop,
            arc: noop, ellipse: noop, clip: noop, fill: noop, stroke: noop, translate: noop,
            rotate: noop, scale: noop, transform: noop, drawImage: noop, setLineDash: noop,
            createLinearGradient: () => grad,
            createRadialGradient: () => grad,
            globalAlpha: 1, globalCompositeOperation: 'source-over', fillStyle: '', strokeStyle: '',
            lineWidth: 1, lineCap: 'butt', lineJoin: 'miter', shadowColor: '', shadowBlur: 0
        };
    };

    const makeElement = (tag, id = '', className = '') => {
        const attrs = new Map();
        const classes = new Set(className ? className.split(/\s+/).filter(Boolean) : []);
        const listeners = new Map();
        const el = {
            tagName: tag.toUpperCase(),
            id,
            className,
            dataset: {},
            style: makeStyle(),
            parentNode: null,
            children: [],
            value: '',
            hidden: false,
            width: 0,
            height: 0,
            complete: false,
            naturalWidth: 0,
            decoding: 'async',
            classList: {
                add(c) { classes.add(c); },
                remove(c) { classes.delete(c); },
                contains(c) { return classes.has(c); },
                toggle(c, f) { if (f === undefined ? !classes.has(c) : f) classes.add(c); else classes.delete(c); }
            },
            getAttribute(k) { return attrs.has(k) ? attrs.get(k) : null; },
            setAttribute(k, v) { attrs.set(k, String(v)); },
            removeAttribute(k) { attrs.delete(k); },
            hasAttribute(k) { return attrs.has(k); },
            addEventListener(type, fn) {
                if (!listeners.has(type)) listeners.set(type, []);
                listeners.get(type).push(fn);
                if ((id === 'loginPassword' || id === 'registerPassword') && type === 'input') {
                    passwordInputListeners.push({ id, fn });
                }
            },
            removeEventListener(type, fn) {
                if (!listeners.has(type)) return;
                listeners.set(type, listeners.get(type).filter((f) => f !== fn));
            },
            dispatch(type, evt = {}) {
                (listeners.get(type) || []).slice().forEach((fn) => fn(evt));
            },
            appendChild(child) {
                if (child.parentNode) child.parentNode.removeChild(child);
                child.parentNode = el;
                el.children.push(child);
                return child;
            },
            insertBefore(child, ref) {
                if (child.parentNode) child.parentNode.removeChild(child);
                child.parentNode = el;
                const idx = el.children.indexOf(ref);
                if (idx >= 0) el.children.splice(idx, 0, child);
                else el.children.push(child);
                return child;
            },
            removeChild(child) {
                const idx = el.children.indexOf(child);
                if (idx >= 0) el.children.splice(idx, 1);
                child.parentNode = null;
                return child;
            },
            get nextSibling() {
                if (!el.parentNode) return null;
                const i = el.parentNode.children.indexOf(el);
                return i >= 0 && i + 1 < el.parentNode.children.length ? el.parentNode.children[i + 1] : null;
            },
            get firstChild() {
                return el.children[0] || null;
            },
            querySelector(sel) {
                const cls = sel.startsWith('.') ? sel.slice(1) : null;
                const find = (node) => {
                    for (const c of node.children) {
                        if (cls && (c.classList.contains(cls) || (c.className || '').split(/\s+/).includes(cls))) return c;
                        const deeper = find(c);
                        if (deeper) return deeper;
                    }
                    return null;
                };
                return find(el);
            },
            querySelectorAll(sel) {
                const cls = sel.startsWith('.') ? sel.slice(1) : null;
                const res = [];
                const walk = (node) => {
                    for (const c of node.children) {
                        if (cls && (c.classList.contains(cls) || (c.className || '').split(/\s+/).includes(cls))) res.push(c);
                        walk(c);
                    }
                };
                walk(el);
                return res;
            },
            getContext: tag === 'canvas' ? () => makeCtx() : undefined
        };

        if (tag === 'img') {
            let _src = '';
            Object.defineProperty(el, 'src', {
                get() { return _src; },
                set(v) {
                    _src = String(v);
                    attrs.set('src', _src);
                    imageRequests.push(_src);
                    createdImages.push(el);
                    if (typeof opts.onImageSrc === 'function') {
                        opts.onImageSrc(el, _src);
                    } else if (opts.autoLoadImages !== false) {
                        el.complete = true;
                        el.naturalWidth = 512;
                        el.width = 512;
                        el.height = 362;
                        if (typeof el.onload === 'function') el.onload();
                        el.dispatch('load');
                    }
                }
            });
            el.decode = () => {
                if (typeof opts.onImageDecode === 'function') return opts.onImageDecode(el, el.src);
                return el.naturalWidth > 0 ? Promise.resolve() : Promise.reject(new Error('decode-failed'));
            };
        }

        return el;
    };

    const rootEl = makeElement('html');
    rootEl.setAttribute('data-theme', initialTheme);
    rootEl.setAttribute('data-bs-theme', initialTheme);
    const bodyEl = makeElement('body');
    const shell = makeElement('div', 'authShell', 'auth-shell');
    const shellAtmo = makeElement('div', 'shellAtmosphere', 'shell-atmosphere');
    const stage = makeElement('div', 'stillLifeStage', 'still-life-stage');
    const lampStack = makeElement('div', 'lampStack', 'layer-lamp-stack');
    const bookStack = makeElement('div', 'bookStack', 'layer-book-stack');
    const bookCastGroup = makeElement('g', 'bookCastGroup');
    const authBrandHeader = makeElement('div', 'authBrandHeader', 'auth-brand-header');
    const authBrandMark = makeElement('span', 'authBrandMark', 'auth-brand-mark');
    const authBrandName = makeElement('span', 'authBrandName', 'auth-brand-name');

    const staticLamp = makeElement('img', 'staticLampPlate', 'auth-static-plate');
    staticLamp.setAttribute('data-dark-src', AuthMotion.ASSET_PATHS.dark.lampS1);
    staticLamp.setAttribute('data-light-src', AuthMotion.ASSET_PATHS.light.lampAmbient);
    const staticBook = makeElement('img', 'staticBookPlate', 'auth-static-plate');
    staticBook.setAttribute('data-dark-src', AuthMotion.ASSET_PATHS.dark.bookS1);
    staticBook.setAttribute('data-light-src', AuthMotion.ASSET_PATHS.light.bookAmbient);
    lampStack.appendChild(staticLamp);
    bookStack.appendChild(staticBook);

    [
        'layer-morning-wash', 'layer-morning-sun', 'layer-tabletop-emergence',
        'layer-tabletop-rear', 'layer-radiance', 'layer-pool-outer', 'layer-pool-beam',
        'layer-lamp-shadows', 'layer-lamp-shadows-day', 'layer-edge-dissolve-mobile'
    ].forEach((c) => stage.appendChild(makeElement('div', '', c)));
    stage.appendChild(lampStack);
    stage.appendChild(bookStack);
    shell.appendChild(shellAtmo);
    shell.appendChild(stage);

    const emailInput = makeElement('input', 'username', 'field-input');
    const registerEmailInput = makeElement('input', 'registerEmail', 'field-input');
    const loginPassword = makeElement('input', 'loginPassword', 'field-input');
    const registerPassword = makeElement('input', 'registerPassword', 'field-input');
    const registerPanel = makeElement('div', 'registerFormPanel');
    registerPanel.hidden = true;
    const googleBtn = makeElement('a', 'googleLoginLink', 'oauth-btn');
    shell.appendChild(emailInput);
    shell.appendChild(registerEmailInput);
    shell.appendChild(loginPassword);
    shell.appendChild(registerPassword);
    shell.appendChild(registerPanel);
    shell.appendChild(googleBtn);

    const byId = {
        authShell: shell, stillLifeStage: stage, lampStack, bookStack,
        shellAtmosphere: shellAtmo, bookCastGroup, authBrandHeader, authBrandMark, authBrandName,
        staticLampPlate: staticLamp, staticBookPlate: staticBook,
        username: emailInput, registerEmail: registerEmailInput,
        loginPassword, registerPassword, registerFormPanel: registerPanel, googleLoginLink: googleBtn
    };

    const doc = {
        documentElement: rootEl,
        body: bodyEl,
        get visibilityState() { return visibilityState; },
        activeElement: null,
        getElementById: (id) => byId[id] || null,
        createElement: (tag) => makeElement(tag),
        querySelectorAll: (sel) => (sel === '.auth-static-plate' ? [staticLamp, staticBook] : []),
        addEventListener(type, fn) {
            if (!docListeners.has(type)) docListeners.set(type, []);
            docListeners.get(type).push(fn);
        },
        removeEventListener(type, fn) {
            if (!docListeners.has(type)) return;
            docListeners.set(type, docListeners.get(type).filter((f) => f !== fn));
        }
    };

    function MockImage() {
        return makeElement('img');
    }

    const storageMap = new Map([['kiemlai-theme', initialTheme]]);
    let storageWrites = 0;

    const win = {
        innerWidth: opts.innerWidth || 1440,
        innerHeight: opts.innerHeight || 900,
        navigator: { connection: { saveData: Boolean(opts.saveData) } },
        Image: MockImage,
        CustomEvent: function CustomEvent(type, init) {
            this.type = type;
            this.detail = init ? init.detail : null;
        },
        localStorage: {
            getItem: (k) => (storageMap.has(k) ? storageMap.get(k) : null),
            setItem: (k, v) => { storageWrites += 1; storageMap.set(k, String(v)); }
        },
        matchMedia: () => ({
            get matches() { return reducedMotion; },
            addEventListener(type, fn) { if (type === 'change') reducedListeners.push(fn); },
            removeEventListener(type, fn) {
                const i = reducedListeners.indexOf(fn);
                if (i >= 0) reducedListeners.splice(i, 1);
            }
        }),
        requestAnimationFrame(cb) {
            const id = nextRafId++;
            rafQueue.set(id, cb);
            if (rafQueue.size > maxConcurrentRaf) maxConcurrentRaf = rafQueue.size;
            return id;
        },
        cancelAnimationFrame(id) {
            rafQueue.delete(id);
        },
        setTimeout(fn, ms) {
            const id = nextTimerId++;
            timers.set(id, { fn, at: nowMs + (ms || 0) });
            return id;
        },
        clearTimeout(id) {
            timers.delete(id);
        },
        addEventListener(type, fn) {
            if (!winListeners.has(type)) winListeners.set(type, []);
            winListeners.get(type).push(fn);
        },
        removeEventListener(type, fn) {
            if (!winListeners.has(type)) return;
            winListeners.set(type, winListeners.get(type).filter((f) => f !== fn));
        },
        dispatchEvent(evt) {
            dispatchedEvents.push(evt);
            (winListeners.get(evt.type) || []).slice().forEach((fn) => fn(evt));
        }
    };

    function stepFrames(count, stepMs = 40) {
        for (let i = 0; i < count; i++) {
            nowMs += stepMs;
            // Flush due timers
            for (const [tid, t] of Array.from(timers.entries())) {
                if (t.at <= nowMs) {
                    timers.delete(tid);
                    t.fn();
                }
            }
            const pending = Array.from(rafQueue.entries());
            rafQueue.clear();
            for (const [, cb] of pending) {
                cb(nowMs);
            }
        }
    }

    function setVisibility(stateStr) {
        visibilityState = stateStr;
        (docListeners.get('visibilitychange') || []).slice().forEach((fn) => fn());
    }

    function setReducedMotion(val) {
        reducedMotion = Boolean(val);
        reducedListeners.slice().forEach((fn) => fn({ matches: reducedMotion }));
    }

    function flushMicrotasks() {
        return new Promise((resolve) => setImmediate(resolve));
    }

    return {
        doc, win, rootEl, bodyEl, stage, emailInput, loginPassword, registerPassword, googleBtn,
        staticLamp, staticBook, imageRequests, createdImages, dispatchedEvents, passwordInputListeners,
        getMaxConcurrentRaf: () => maxConcurrentRaf,
        getPendingRafCount: () => rafQueue.size,
        getStorageWrites: () => storageWrites,
        stepFrames, setVisibility, setReducedMotion, flushMicrotasks,
        advanceClockOnly(ms) { nowMs += ms; },
        flushDueTimers() {
            for (const [tid, t] of Array.from(timers.entries())) {
                if (t.at <= nowMs) {
                    timers.delete(tid);
                    t.fn();
                }
            }
        }
    };
}

describe('CINEMATIC-TRANSITION-IMPL01 State Machine, Asset Readiness & Continuity Tests', () => {
    test('8. Initial load downloads ONLY active theme (0 opposite-theme URLs) and first toggle prepares only destination base plates before playback', async () => {
        const env = createMockAuthDomEnv({ initialTheme: 'dark' });
        const ctrl = AuthMotion.initAuthMotion(env.doc, env.win);

        // Strictly zero Light downloads on initial Dark load
        assert.ok(env.imageRequests.length > 0);
        assert.ok(env.imageRequests.every((u) => u.startsWith('/images/auth/dark/')), 'Initial Dark load must fetch ZERO Light assets');
        assert.strictEqual(ctrl.getSnapshot().transitionState, 'STABLE_DARK');
        assert.strictEqual(env.getMaxConcurrentRaf(), 1);

        // First toggle to Light: prepares ONLY the 4 Light base plates before entering TRANSITION_DARK_TO_LIGHT
        const reqBefore = env.imageRequests.length;
        ctrl.requestThemeTransition('light');
        assert.strictEqual(ctrl.getSnapshot().transitionState, 'PREPARING_DARK_TO_LIGHT');
        const prepRequests = env.imageRequests.slice(reqBefore);
        assert.strictEqual(prepRequests.length, 4, 'Must request ONLY 4 Light base plates during prepare (no eager 24 book-layers)');
        assert.ok(prepRequests.every((u) => !u.includes('/book-layers/')));

        await env.flushMicrotasks();
        assert.strictEqual(ctrl.getSnapshot().transitionState, 'TRANSITION_DARK_TO_LIGHT');
        assert.strictEqual(env.rootEl.getAttribute('data-auth-transition'), 'dark-to-light');

        ctrl.destroy();
    });

    test('9. Complete Dark -> Light and Light -> Dark storyboards execute all states, lead leaf precedes ambient bamboo, ember precedes flame, and attributes clean up on settle', async () => {
        const env = createMockAuthDomEnv({ initialTheme: 'dark' });
        const ctrl = AuthMotion.initAuthMotion(env.doc, env.win);

        // Settle Dark initial ignition (~3.0s)
        env.stepFrames(80, 40);
        assert.strictEqual(ctrl.getSnapshot().wickPhase, 'lit');

        // Start Dark -> Light
        ctrl.requestThemeTransition('light');
        await env.flushMicrotasks();
        assert.strictEqual(ctrl.getSnapshot().transitionState, 'TRANSITION_DARK_TO_LIGHT');

        // Sample early Phase 1 (t ~ 0.36s): flame shrinking, morning barely starting, no ambient bamboo yet
        env.stepFrames(9, 40);
        const sEarly = ctrl.getSnapshot();
        assert.ok(sEarly.transitionWeights.flameScale < 0.85 && sEarly.transitionWeights.flameScale > 0.15);
        assert.strictEqual(sEarly.leadLeafLaunched, false);
        assert.strictEqual(sEarly.transitionWeights.ambientBamboo, 0);

        // Sample Phase 3 (t ~ 1.04s): flame extinguished, lead bamboo leaf launched BEFORE ambient bamboo appears
        env.stepFrames(17, 40);
        const sLead = ctrl.getSnapshot();
        assert.strictEqual(sLead.transitionWeights.flameScale, 0);
        assert.strictEqual(sLead.leadLeafLaunched, true, 'Lead bamboo leaf must launch in Phase 3');
        assert.strictEqual(sLead.oilLeafPhase, 'falling');
        assert.strictEqual(sLead.transitionWeights.ambientBamboo, 0, 'Lead leaf must precede ambient bamboo leaves');
        assert.ok(sLead.transitionWeights.sunShafts > 0.25, 'Morning sunbeams must be entering');

        // Advance through touchdown & settle (~2.8s total)
        env.stepFrames(50, 40);
        const sLight = ctrl.getSnapshot();
        assert.strictEqual(sLight.transitionState, 'STABLE_LIGHT');
        assert.strictEqual(sLight.theme, 'light');
        assert.strictEqual(sLight.transitionCleanupComplete, true);
        assert.strictEqual(env.rootEl.getAttribute('data-auth-transition'), null, 'data-auth-transition must be removed on settle');
        assert.strictEqual(env.rootEl.getAttribute('data-auth-theme-target'), null);
        assert.strictEqual(env.rootEl.getAttribute('data-auth-theme'), 'light');
        assert.strictEqual(env.rootEl.getAttribute('data-theme'), 'dark', 'Global data-theme must NEVER mutate');
        assert.strictEqual(env.getStorageWrites(), 0, 'localStorage must NEVER mutate');
        assert.ok(sLight.oilLeafTouchCount >= 1, 'Lead bamboo leaf must reach oil surface');
        assert.ok(sLight.totalRipplesSpawned >= 3, 'Oil landing must spawn 2-3 viscous ripples');

        // Now run complete Light -> Dark (Dark base already decoded -> fast path directly to TRANSITION_LIGHT_TO_DARK)
        ctrl.requestThemeTransition('dark');
        assert.strictEqual(ctrl.getSnapshot().transitionState, 'TRANSITION_LIGHT_TO_DARK');

        // Phase 1-2 (t ~ 0.6s): bamboo/oil calming, flame still 0
        env.stepFrames(15, 40);
        const ldEarly = ctrl.getSnapshot();
        assert.strictEqual(ldEarly.transitionWeights.flameScale, 0);
        assert.ok(ldEarly.transitionWeights.ambientBamboo < 0.35);

        // Phase 3 (t ~ 1.36s, p ~ 0.53): wick ember awakens BEFORE flame grows!
        env.stepFrames(19, 40);
        const ldEmber = ctrl.getSnapshot();
        assert.ok(ldEmber.transitionWeights.wickEmber > 0.25, 'Wick ember must awaken in Phase 3');
        assert.strictEqual(ldEmber.transitionWeights.flameScale, 0, 'Flame must not jump immediately before Phase 4');

        // Phase 4 (t ~ 1.96s, p ~ 0.77): flame igniting and warm glow spreading
        env.stepFrames(15, 40);
        const ldIgnite = ctrl.getSnapshot();
        assert.ok(ldIgnite.transitionWeights.flameScale > 0.35 && ldIgnite.transitionWeights.flameScale < 1.0);
        assert.ok(ldIgnite.transitionWeights.darkGlow > 0.25);

        // Settle in STABLE_DARK
        env.stepFrames(25, 40);
        const sDark = ctrl.getSnapshot();
        assert.strictEqual(sDark.transitionState, 'STABLE_DARK');
        assert.strictEqual(sDark.theme, 'dark');
        assert.strictEqual(sDark.wickPhase, 'lit');
        assert.strictEqual(sDark.flameBirth, 1);
        assert.strictEqual(env.rootEl.getAttribute('data-auth-transition'), null);
        assert.strictEqual(env.getMaxConcurrentRaf(), 1, 'Single-rAF invariant must never be exceeded');

        ctrl.destroy();
    });

    test('10. CRITICAL FAILURE RULE: Asset load error and decode timeout cancel prepare, preserve source scene, reconcile UI, and allow clean retry', async () => {
        let shouldFail = true;
        let shouldHang = false;
        const env = createMockAuthDomEnv({
            initialTheme: 'dark',
            autoLoadImages: false,
            onImageSrc(img, src) {
                if (src.includes('/dark/')) {
                    img.complete = true;
                    img.naturalWidth = 512;
                    img.width = 512;
                    img.height = 362;
                    if (typeof img.onload === 'function') img.onload();
                    img.dispatch('load');
                    return;
                }
                if (shouldHang) return; // Never fire load or error -> triggers prepare timeout
                if (shouldFail) {
                    img.complete = true;
                    img.naturalWidth = 0;
                    img.dispatch('error');
                    return;
                }
                img.complete = true;
                img.naturalWidth = 512;
                img.width = 512;
                img.height = 362;
                if (typeof img.onload === 'function') img.onload();
                img.dispatch('load');
            }
        });

        const ctrl = AuthMotion.initAuthMotion(env.doc, env.win, { prepareTimeoutMs: 120 });

        // 1) Asset load error -> MUST preserve Dark scene & reconcile toggle
        ctrl.requestThemeTransition('light');
        await env.flushMicrotasks();
        let snap = ctrl.getSnapshot();
        assert.strictEqual(snap.transitionState, 'STABLE_DARK');
        assert.strictEqual(snap.theme, 'dark');
        assert.strictEqual(snap.prepareFailureCount, 1);
        assert.strictEqual(snap.lastTransitionError, 'asset-load-error');
        assert.strictEqual(env.rootEl.getAttribute('data-auth-transition'), null);
        assert.strictEqual(env.rootEl.getAttribute('data-auth-theme-target'), null);
        assert.ok(env.dispatchedEvents.some((e) => e.type === 'kl:auth-theme-reconcile' && e.detail.theme === 'dark'));

        // 2) Prepare timeout -> MUST NOT enter broken half-loaded scene!
        shouldFail = false;
        shouldHang = true;
        ctrl.requestThemeTransition('light');
        assert.strictEqual(ctrl.getSnapshot().transitionState, 'PREPARING_DARK_TO_LIGHT');
        env.advanceClockOnly(200);
        env.flushDueTimers();
        await env.flushMicrotasks();
        snap = ctrl.getSnapshot();
        assert.strictEqual(snap.transitionState, 'STABLE_DARK', 'Timeout MUST cancel prepare and preserve source');
        assert.strictEqual(snap.lastTransitionError, 'prepare-timeout');
        assert.strictEqual(snap.prepareFailureCount, 2);
        assert.strictEqual(env.rootEl.getAttribute('data-auth-transition'), null);

        // 3) Subsequent retry succeeds cleanly when network recovers
        shouldHang = false;
        ctrl.requestThemeTransition('light');
        await env.flushMicrotasks();
        assert.strictEqual(ctrl.getSnapshot().transitionState, 'TRANSITION_DARK_TO_LIGHT');
        assert.strictEqual(ctrl.getSnapshot().lastTransitionError, null);
        env.stepFrames(80, 40);
        assert.strictEqual(ctrl.getSnapshot().transitionState, 'STABLE_LIGHT');

        ctrl.destroy();
    });

    test('11. Rapid clicks & mid-flight reversals (20%/50%/80%, 5x, 10x, during prepare) preserve exact frame-0 continuity, single rAF, and final intended theme', async () => {
        const pendingLightImgs = [];
        const env = createMockAuthDomEnv({
            initialTheme: 'dark',
            autoLoadImages: false,
            onImageSrc(img, src) {
                if (src.includes('/dark/')) {
                    img.complete = true;
                    img.naturalWidth = 512;
                    img.width = 512;
                    img.height = 362;
                    if (typeof img.onload === 'function') img.onload();
                    img.dispatch('load');
                } else {
                    pendingLightImgs.push(img);
                }
            }
        });
        const ctrl = AuthMotion.initAuthMotion(env.doc, env.win);

        // A. Click back to Dark while Light is still PREPARING -> stale promise invalidated by token
        ctrl.requestThemeTransition('light');
        assert.strictEqual(ctrl.getSnapshot().transitionState, 'PREPARING_DARK_TO_LIGHT');
        ctrl.requestThemeTransition('dark');
        assert.strictEqual(ctrl.getSnapshot().transitionState, 'STABLE_DARK');
        // Resolve stale Light loads now -> MUST remain STABLE_DARK!
        pendingLightImgs.forEach((im) => { im.complete = true; im.naturalWidth = 512; im.dispatch('load'); });
        await env.flushMicrotasks();
        assert.strictEqual(ctrl.getSnapshot().transitionState, 'STABLE_DARK');

        // B. Mid-flight reversals at ~20%, ~50%, ~80% -> Frame-0 weights match identically (zero snap!)
        for (const frac of [0.20, 0.50, 0.80]) {
            ctrl.requestThemeTransition('light');
            await env.flushMicrotasks();
            assert.strictEqual(ctrl.getSnapshot().transitionState, 'TRANSITION_DARK_TO_LIGHT');
            const framesToFrac = Math.max(1, Math.round((2.65 * frac) / 0.04));
            env.stepFrames(framesToFrac, 40);
            const beforeRev = ctrl.getSnapshot().transitionWeights;

            ctrl.requestThemeTransition('dark');
            const afterRevImmediate = ctrl.getSnapshot().transitionWeights;
            for (const key of Object.keys(beforeRev)) {
                assert.ok(
                    Math.abs(afterRevImmediate[key] - beforeRev[key]) < 1e-6,
                    `Weight ${key} snapped on reversal at ${Math.round(frac * 100)}%: ${beforeRev[key]} -> ${afterRevImmediate[key]}`
                );
            }
            env.stepFrames(75, 40);
            assert.strictEqual(ctrl.getSnapshot().transitionState, 'STABLE_DARK');
        }

        // C. 5 rapid clicks (odd -> settles Light) and 10 rapid clicks (even -> settles Light again)
        let target = 'dark';
        for (let i = 0; i < 5; i++) {
            target = target === 'dark' ? 'light' : 'dark';
            ctrl.requestThemeTransition(target);
            env.stepFrames(2, 40);
        }
        assert.strictEqual(target, 'light');
        env.stepFrames(80, 40);
        assert.strictEqual(ctrl.getSnapshot().transitionState, 'STABLE_LIGHT');
        assert.strictEqual(env.getMaxConcurrentRaf(), 1);

        for (let i = 0; i < 10; i++) {
            target = target === 'dark' ? 'light' : 'dark';
            ctrl.requestThemeTransition(target);
            env.stepFrames(1, 40);
        }
        assert.strictEqual(target, 'light');
        env.stepFrames(80, 40);
        assert.strictEqual(ctrl.getSnapshot().transitionState, 'STABLE_LIGHT');
        assert.strictEqual(env.rootEl.getAttribute('data-auth-transition'), null);
        assert.strictEqual(env.getMaxConcurrentRaf(), 1);

        ctrl.destroy();
    });

    test('12. Reduced Motion bypasses 2-3s playback, loads only 2 static plates (0 rAF), and safely aborts mid-transition if toggled on', async () => {
        // A. Starts in reduced motion -> 0 rAF, coherent static swap
        const envR = createMockAuthDomEnv({ initialTheme: 'dark', reducedMotion: true });
        const ctrlR = AuthMotion.initAuthMotion(envR.doc, envR.win);
        assert.strictEqual(envR.getPendingRafCount(), 0);
        const beforeCount = envR.imageRequests.length;
        ctrlR.requestThemeTransition('light');
        await envR.flushMicrotasks();
        const addedUrls = envR.imageRequests.slice(beforeCount);
        assert.strictEqual(addedUrls.length, 2, 'Reduced motion must preload ONLY 2 static plates (no bulk book-layers)');
        assert.ok(addedUrls.every((u) => !u.includes('/book-layers/')));
        assert.strictEqual(ctrlR.getSnapshot().transitionState, 'STABLE_LIGHT');
        assert.strictEqual(envR.getPendingRafCount(), 0);
        assert.strictEqual(envR.staticLamp.getAttribute('src'), AuthMotion.ASSET_PATHS.light.lampAmbient);
        ctrlR.destroy();

        // B. Normal motion -> enable reduced motion mid-transition -> immediate clean settle
        const envMid = createMockAuthDomEnv({ initialTheme: 'dark', reducedMotion: false });
        const ctrlMid = AuthMotion.initAuthMotion(envMid.doc, envMid.win);
        ctrlMid.requestThemeTransition('light');
        await envMid.flushMicrotasks();
        envMid.stepFrames(15, 40);
        assert.strictEqual(ctrlMid.getSnapshot().transitionState, 'TRANSITION_DARK_TO_LIGHT');

        envMid.setReducedMotion(true);
        assert.strictEqual(ctrlMid.getSnapshot().transitionState, 'STABLE_LIGHT');
        assert.strictEqual(envMid.rootEl.getAttribute('data-auth-transition'), null);
        assert.strictEqual(envMid.getPendingRafCount(), 0);
        ctrlMid.destroy();
    });

    test('13. Hidden tab freezes cinematic timeline with zero catch-up burst on return', async () => {
        const env = createMockAuthDomEnv({ initialTheme: 'dark' });
        const ctrl = AuthMotion.initAuthMotion(env.doc, env.win);
        ctrl.requestThemeTransition('light');
        await env.flushMicrotasks();

        env.stepFrames(15, 40); // ~0.60s elapsed
        const beforeHide = ctrl.getSnapshot();
        assert.strictEqual(beforeHide.transitionState, 'TRANSITION_DARK_TO_LIGHT');
        assert.ok(beforeHide.transitionProgress > 0.15 && beforeHide.transitionProgress < 0.35);

        // Hide tab & advance wall clock by 15 seconds
        env.setVisibility('hidden');
        assert.strictEqual(env.getPendingRafCount(), 0, 'Hidden tab must cancel rAF');
        env.advanceClockOnly(15000);

        // Return to tab & tick 1 frame -> must resume smoothly from frozen progress (NOT jump to 1.0!)
        env.setVisibility('visible');
        env.stepFrames(1, 40);
        const afterReturn = ctrl.getSnapshot();
        assert.strictEqual(afterReturn.transitionState, 'TRANSITION_DARK_TO_LIGHT');
        assert.ok(
            afterReturn.transitionProgress - beforeHide.transitionProgress < 0.05,
            `Tab return jumped progress: ${beforeHide.transitionProgress} -> ${afterReturn.transitionProgress}`
        );

        ctrl.destroy();
    });

    test('14. Email & Google hover interact smoothly during transition while Password retains strictly ZERO input listeners', async () => {
        const env = createMockAuthDomEnv({ initialTheme: 'dark' });
        const ctrl = AuthMotion.initAuthMotion(env.doc, env.win);

        // Privacy invariant: zero input listeners ever registered on password fields
        assert.strictEqual(env.passwordInputListeners.length, 0, 'Password fields MUST have zero input listeners');

        // Start Dark -> Light, enter full email and hover Google mid-transition
        ctrl.requestThemeTransition('light');
        await env.flushMicrotasks();
        env.stepFrames(10, 40);
        env.emailInput.value = 'tranbinhan@kiemlai.vn';
        env.emailInput.dispatch('focus');
        env.emailInput.dispatch('input');
        env.googleBtn.dispatch('mouseenter');
        env.stepFrames(70, 40);

        const settledLight = ctrl.getSnapshot();
        assert.strictEqual(settledLight.transitionState, 'STABLE_LIGHT');
        assert.strictEqual(settledLight.daylightTarget, 1.0);
        assert.ok(settledLight.daylightReveal > 0.95, 'Light destination must converge smoothly to active Email/Google reveal');

        // Transition back to Dark while Email + Google remain active -> lands directly on S2 without snap
        ctrl.requestThemeTransition('dark');
        env.stepFrames(75, 40);
        const settledDark = ctrl.getSnapshot();
        assert.strictEqual(settledDark.transitionState, 'STABLE_DARK');
        assert.strictEqual(settledDark.effectiveTargetBrightness, 1.0);
        assert.ok(settledDark.currentLight > 0.95, 'Dark destination must converge cleanly to active S2 brightness');

        ctrl.destroy();
    });

    test('15. Book continuity preserves nonzero pageIndex across transitions and finishes mid-page-turn smoothly without jumping to spread 0', async () => {
        const env = createMockAuthDomEnv({ initialTheme: 'dark' });
        const ctrl = AuthMotion.initAuthMotion(env.doc, env.win);

        // Advance past Dark ignition (2.65s) + first 5s interval + 1s page turn -> pageIndex becomes 1
        env.stepFrames(240, 40);
        assert.ok(ctrl.getSnapshot().pageIndex >= 1, 'Expected book to advance to nonzero spread');
        const spreadBefore = ctrl.getSnapshot().pageIndex;

        // Toggle Dark -> Light while resting on nonzero spread -> must preserve exact spread index!
        ctrl.requestThemeTransition('light');
        await env.flushMicrotasks();
        assert.strictEqual(ctrl.getSnapshot().pageTurnEligible, false, 'New page turns must suspend during transition');
        env.stepFrames(80, 40);
        assert.strictEqual(ctrl.getSnapshot().transitionState, 'STABLE_LIGHT');
        assert.strictEqual(ctrl.getSnapshot().pageIndex, spreadBefore, 'Must preserve nonzero spread without resetting to 0');

        // Wait until a Light page turn starts (pageTurnState === "turning"), then toggle Light -> Dark mid-turn!
        let guard = 0;
        while (ctrl.getSnapshot().pageTurnState !== 'turning' && guard < 200) {
            env.stepFrames(1, 40);
            guard++;
        }
        assert.strictEqual(ctrl.getSnapshot().pageTurnState, 'turning', 'Expected active page turn in Light');
        const expectedNextSpread = (ctrl.getSnapshot().pageIndex + 1) % AuthMotion.PAGE_TURN_CONFIG.totalSpreads;

        ctrl.requestThemeTransition('dark');
        await env.flushMicrotasks();
        env.stepFrames(80, 40);
        assert.strictEqual(ctrl.getSnapshot().transitionState, 'STABLE_DARK');
        assert.strictEqual(ctrl.getSnapshot().pageTurnState, 'idle');
        assert.strictEqual(ctrl.getSnapshot().pageIndex, expectedNextSpread, 'Mid-turn toggle must finish turn cleanly onto next spread');

        ctrl.destroy();
    });
});
