const { describe, test } = require('node:test');
const assert = require('node:assert/strict');

const MediaPolicyFactory = require('../../../main/resources/static/js/home/home-media-policy.js');
const DesktopEngine = require('../../../main/resources/static/js/home/home-desktop-fullpage.js');
const MobileEngine = require('../../../main/resources/static/js/home/home-mobile-cinema.js');
const InkSeam = require('../../../main/resources/static/js/home/home-webgl-ink-seam.js');

function createClassList(init = []) {
  const s = new Set(init);
  return {
    add: (...c) => c.forEach((x) => s.add(x)),
    remove: (...c) => c.forEach((x) => s.delete(x)),
    contains: (c) => s.has(c),
    toggle: (c, f) => { const n = typeof f === 'boolean' ? f : !s.has(c); if (n) s.add(c); else s.delete(c); return n; }
  };
}

function makeVideoMock() {
  const attrs = {};
  return {
    paused: true,
    ended: false,
    readyState: 4,
    playCalls: 0,
    pauseCalls: 0,
    getAttribute: (k) => (k in attrs ? attrs[k] : null),
    setAttribute: (k, v) => { attrs[k] = String(v); },
    removeAttribute: (k) => { delete attrs[k]; },
    play() { this.paused = false; this.playCalls++; return Promise.resolve(); },
    pause() { this.paused = true; this.pauseCalls++; },
    load() {}
  };
}

function makeScene(id, tone, top, height, extraAttrs = {}) {
  const attrs = { 'data-scene-id': id, 'data-tone': tone, ...extraAttrs };
  const video = makeVideoMock();
  const media = { style: { transform: '' } };
  return {
    id,
    video,
    media,
    offsetWidth: 1440,
    offsetHeight: height,
    classList: createClassList(['kl-scene']),
    getAttribute: (k) => (k in attrs ? attrs[k] : null),
    setAttribute: (k, v) => { attrs[k] = String(v); },
    removeAttribute: (k) => { delete attrs[k]; },
    querySelector: (sel) => {
      if (sel.includes('video')) return video;
      if (sel === '.kl-scene__media') return media;
      return null;
    },
    addEventListener: () => {},
    contains: () => false,
    _top: top,
    getBoundingClientRect() {
      return { top: this._top - this._scrollRef.y, bottom: this._top + height - this._scrollRef.y, width: 1440, height };
    }
  };
}

function makeDesktopTestHost({ reduced = false, overlayOpen = false } = {}) {
  const scrollRef = { y: 0 };
  const scenes = [
    makeScene('sceneHero', 'dark', 60, 840, { 'data-video-desktop': '/synthetic/hero-desk.mp4' }),
    makeScene('sceneNovel', 'novel-adaptive', 900, 900, { 'data-video-desktop': '/synthetic/novel-desk.mp4', 'data-video-mobile': '/synthetic/novel-mob.mp4' }),
    makeScene('sceneScreen', 'dark', 1800, 900, { 'data-video-desktop': '/synthetic/screen-desk.mp4', 'data-video-mobile': '/synthetic/screen-mob.mp4' }),
    makeScene('sceneWiki', 'dark', 2700, 900, { 'data-video-desktop': '/synthetic/wiki-desk.mp4' }),
    makeScene('sceneCommunity', 'dark', 3600, 900),
    makeScene('sceneFooter', 'theme', 4500, 900)
  ];
  scenes.forEach((s) => { s._scrollRef = scrollRef; });

  const railAttrs = { 'data-tone': 'dark' };
  const rail = {
    setAttribute: (k, v) => { railAttrs[k] = String(v); },
    getAttribute: (k) => railAttrs[k] || null,
    querySelectorAll: () => []
  };

  const htmlAttrs = { 'data-theme': 'light', 'data-reduced-motion': reduced ? 'true' : 'false' };
  const docListeners = {};
  const winListeners = {};
  const ioInstances = [];

  class FakeIO {
    constructor(cb) { this.cb = cb; this.observed = []; ioInstances.push(this); }
    observe(el) { this.observed.push(el); }
    disconnect() { this.disconnected = true; }
    trigger(entries) { this.cb(entries); }
  }

  let isOverlayOpen = overlayOpen;
  const doc = {
    hidden: false,
    activeElement: null,
    documentElement: {
      scrollHeight: 5400,
      getAttribute: (k) => (k in htmlAttrs ? htmlAttrs[k] : null),
      setAttribute: (k, v) => { htmlAttrs[k] = String(v); },
      removeAttribute: (k) => { delete htmlAttrs[k]; }
    },
    body: { classList: createClassList() },
    getElementById: (id) => {
      if (id === 'klDocRail') return rail;
      return scenes.find((s) => s.id === id) || null;
    },
    querySelector: (sel) => {
      if (isOverlayOpen && sel === '#navbarNotificationsPanel:not([hidden])') {
        return { hidden: false, hasAttribute: () => false };
      }
      return null;
    },
    querySelectorAll: (sel) => (sel.includes('.kl-scene') ? scenes : []),
    addEventListener: (t, fn) => { (docListeners[t] = docListeners[t] || []).push(fn); },
    removeEventListener: (t, fn) => {
      if (docListeners[t]) docListeners[t] = docListeners[t].filter((f) => f !== fn);
    }
  };

  let fakeNow = 1000;
  const win = {
    innerWidth: 1440,
    innerHeight: 900,
    get scrollY() { return scrollRef.y; },
    scrollTo: (_x, y) => { scrollRef.y = y; },
    performance: { now: () => fakeNow },
    IntersectionObserver: FakeIO,
    requestAnimationFrame: (cb) => {
      fakeNow += 800; // complete transition deterministically in unit test
      cb(fakeNow);
      return 1;
    },
    cancelAnimationFrame: () => {},
    addEventListener: (t, fn) => { (winListeners[t] = winListeners[t] || []).push(fn); },
    removeEventListener: () => {},
    dispatchEvent: () => {},
    matchMedia: () => ({ matches: reduced, addEventListener: () => {}, removeEventListener: () => {} })
  };

  return {
    doc, win, scenes, rail, ioInstances, winListeners, docListeners,
    setOverlayOpen(v) { isOverlayOpen = v; },
    setTheme(t) { htmlAttrs['data-theme'] = t; }
  };
}

describe('HomeMediaPolicy — Precedence & Stage04 Overlay Coordination', () => {
  test('Enforces OS reduced-motion > Save-Data > constrained 3g / low CPU > enhanced default', () => {
    const makeDoc = () => {
      const attrs = {};
      const listeners = {};
      const menu = {
        hidden: true,
        setAttribute(k) { if (k === 'hidden') this.hidden = true; },
        removeAttribute(k) { if (k === 'hidden') this.hidden = false; },
        hasAttribute(k) { return k === 'hidden' && this.hidden; },
        contains: () => false
      };
      const triggerAttrs = {};
      let triggerFocused = 0;
      const trigger = {
        setAttribute: (k, v) => { triggerAttrs[k] = String(v); },
        getAttribute: (k) => triggerAttrs[k] || null,
        addEventListener: (t, fn) => { (listeners['trigger:' + t] = listeners['trigger:' + t] || []).push(fn); },
        contains: () => false,
        focus: () => { triggerFocused++; }
      };
      return {
        hidden: false,
        readyState: 'complete',
        documentElement: {
          getAttribute: (k) => attrs[k] || null,
          setAttribute: (k, v) => { attrs[k] = String(v); }
        },
        getElementById: (id) => (id === 'klMediaModeMenu' ? menu : id === 'klMediaModeTrigger' ? trigger : null),
        querySelectorAll: () => [],
        addEventListener: (t, fn) => { (listeners[t] = listeners[t] || []).push(fn); },
        dispatchEvent: (ev) => { (listeners[ev.type] || []).forEach((fn) => fn(ev)); },
        _menu: menu, _trigger: trigger, _listeners: listeners,
        getTriggerFocusCount: () => triggerFocused
      };
    };

    // 1. OS Reduced Motion wins over everything
    const d1 = makeDoc();
    const p1 = MediaPolicyFactory.createMediaPolicy(d1, {
      navigator: { connection: { saveData: false, effectiveType: '4g' }, hardwareConcurrency: 8 },
      matchMedia: () => ({ matches: true, addEventListener: () => {} })
    });
    assert.equal(p1.getEffectiveMode(), 'static');
    assert.equal(p1.canPlayVideo(), false);
    assert.equal(p1.setMode('enhanced', false, { allowSaveDataOverride: true }), 'static');
    p1.destroy();

    // 2. Save-Data forces static until explicit user override
    const d2 = makeDoc();
    const p2 = MediaPolicyFactory.createMediaPolicy(d2, {
      navigator: { connection: { saveData: true, effectiveType: '4g' }, hardwareConcurrency: 8 },
      matchMedia: () => ({ matches: false, addEventListener: () => {} })
    });
    assert.equal(p2.getEffectiveMode(), 'static');
    assert.equal(p2.setMode('enhanced', false), 'static');
    assert.equal(p2.setMode('enhanced', false, { allowSaveDataOverride: true }), 'enhanced');
    p2.destroy();

    // 3. Constrained 3g -> standard (0 video); capable -> enhanced
    const d3 = makeDoc();
    const p3 = MediaPolicyFactory.createMediaPolicy(d3, {
      navigator: { connection: { saveData: false, effectiveType: '3g' }, hardwareConcurrency: 8 },
      matchMedia: () => ({ matches: false, addEventListener: () => {} })
    });
    assert.equal(p3.getEffectiveMode(), 'standard');
    assert.equal(p3.canPlayVideo(), false);
    p3.destroy();

    // 4. Overlay coordination: opening media menu emits kl:overlay-open, sibling overlay closes it, Escape restores focus
    const d4 = makeDoc();
    const emitted = [];
    const origDispatch = d4.dispatchEvent;
    d4.dispatchEvent = (ev) => { emitted.push(ev); origDispatch(ev); };
    const p4 = MediaPolicyFactory.createMediaPolicy(d4, {
      navigator: { connection: { saveData: false, effectiveType: '4g' }, hardwareConcurrency: 8 },
      matchMedia: () => ({ matches: false, addEventListener: () => {} })
    });
    assert.equal(p4.getEffectiveMode(), 'enhanced');
    d4._listeners['trigger:click'][0]({ stopPropagation: () => {} });
    assert.equal(d4._menu.hidden, false);
    assert.equal(emitted.some((e) => e.type === 'kl:overlay-open' && e.detail.source === 'home-media'), true);

    // Sibling navbar overlay closes media menu
    d4.dispatchEvent({ type: 'kl:overlay-open', detail: { source: 'notifications' } });
    assert.equal(d4._menu.hidden, true);

    // Reopen and press Escape -> closes and restores focus
    d4._listeners['trigger:click'][0]({ stopPropagation: () => {} });
    assert.equal(d4._menu.hidden, false);
    d4._listeners['keydown'][0]({ key: 'Escape' });
    assert.equal(d4._menu.hidden, true);
    assert.equal(d4.getTriggerFocusCount(), 1);
    p4.destroy();

    // 5. I2 Admin preview poster-first default & zero localStorage mutation
    const d5 = makeDoc();
    d5.documentElement.setAttribute('data-admin-preview', 'true');
    d5.documentElement.setAttribute('data-preview-poster-first', 'true');
    const storageMap = new Map([['kiemlai-home-media-mode', 'enhanced']]);
    const p5 = MediaPolicyFactory.createMediaPolicy(d5, {
      navigator: { connection: { saveData: false, effectiveType: '4g' }, hardwareConcurrency: 8 },
      matchMedia: () => ({ matches: false, addEventListener: () => {} }),
      localStorage: {
        getItem: (k) => storageMap.get(k) || null,
        setItem: (k, v) => storageMap.set(k, v)
      }
    });
    assert.equal(p5.getEffectiveMode(), 'standard');
    assert.equal(p5.canPlayVideo(), false);
    assert.equal(p5.setMode('enhanced', true), 'enhanced');
    assert.equal(p5.canPlayVideo(), true);
    assert.equal(p5.setMode('static', true), 'static');
    assert.equal(storageMap.get('kiemlai-home-media-mode'), 'enhanced');
    p5.destroy();
  });
});

describe('HomeDesktopFullpage — Replay, Overlay Isolation, Theme Sync & WebGL Safety', () => {
  test('Replays adjacent scenes repeatedly in both directions (10+ forward & reverse) and preserves config', () => {
    const host = makeDesktopTestHost();
    const ctrl = DesktopEngine.mountDesktopFullpage({ doc: host.doc, win: host.win });

    assert.equal(ctrl.getState().config.TRANSITION_MS, 740);
    assert.equal(ctrl.getState().config.WHEEL_COOLDOWN_MS, 520);
    assert.equal(ctrl.getState().config.REVERSE_THRESHOLD_MS, 105);
    assert.equal(ctrl.getState().config.ENTRANCE_MS, 1020);

    for (let i = 0; i < 10; i++) {
      ctrl.scrollToScene(1); // Hero -> Novel
      ctrl.scrollToScene(0); // Novel -> Hero
    }

    const st = ctrl.getState();
    assert.ok(st.replayCounts.sceneNovel >= 10, 'sceneNovel should replay >= 10 times');
    assert.ok(st.replayCounts.sceneHero >= 11, 'sceneHero should replay >= 10 return transitions + initial');
    ctrl.destroy();
    assert.equal(host.doc.documentElement.getAttribute('data-scroll-variant'), null);
    assert.equal(host.ioInstances.every((io) => io.disconnected === true), true);
  });

  test('Suspends wheel & keyboard interception when Stage04 overlay or input is active', () => {
    const host = makeDesktopTestHost({ overlayOpen: true });
    const ctrl = DesktopEngine.mountDesktopFullpage({ doc: host.doc, win: host.win });

    let wheelPrevented = false;
    host.winListeners.wheel[0]({ deltaY: 120, ctrlKey: false, target: {}, preventDefault: () => { wheelPrevented = true; } });
    assert.equal(wheelPrevented, false, 'Must NOT preventDefault wheel while notifications panel is open');

    let keyPrevented = false;
    host.winListeners.keydown[0]({ key: 'ArrowDown', target: {}, preventDefault: () => { keyPrevented = true; } });
    assert.equal(keyPrevented, false, 'Must NOT intercept ArrowDown while Stage04 overlay is open');

    // Close overlay, focus <input> -> still must NOT intercept
    host.setOverlayOpen(false);
    host.winListeners.keydown[0]({ key: 'ArrowDown', target: { tagName: 'INPUT' }, preventDefault: () => { keyPrevented = true; } });
    assert.equal(keyPrevented, false, 'Must NOT intercept ArrowDown inside <input>');

    // With no overlay and non-input target -> intercepts ArrowDown
    host.winListeners.keydown[0]({ key: 'ArrowDown', target: { tagName: 'BODY' }, preventDefault: () => { keyPrevented = true; } });
    assert.equal(keyPrevented, true);
    assert.equal(ctrl.getActiveSceneId(), 'sceneNovel');

    // Theme toggle syncs rail tone on Novel (light paper -> dark ink)
    assert.equal(host.rail.getAttribute('data-tone'), 'light');
    host.setTheme('dark');
    ctrl.simulateThemeChangeForTest();
    assert.equal(host.rail.getAttribute('data-tone'), 'dark');

    ctrl.destroy();
    assert.equal(host.doc.documentElement.getAttribute('data-scroll-variant'), null);
    assert.equal(host.ioInstances.every((io) => io.disconnected === true), true);
  });

  test('WebGL2 ink seam safely returns unsupported handle on missing WebGL2 or shader compile failure', () => {
    const noGlCanvas = { getContext: () => null };
    const h1 = InkSeam.createInkSeamStrip(noGlCanvas);
    assert.equal(h1.supported, false);

    const brokenShaderCanvas = {
      getContext: () => ({
        VERTEX_SHADER: 1, FRAGMENT_SHADER: 2, COMPILE_STATUS: 3,
        createShader: () => ({}),
        shaderSource: () => {},
        compileShader: () => {},
        getShaderParameter: () => false,
        getShaderInfoLog: () => 'syntax error',
        deleteShader: () => {}
      })
    };
    const h2 = InkSeam.createInkSeamStrip(brokenShaderCanvas);
    assert.equal(h2.supported, false);
  });
});

describe('HomeMobileCinema — Native Scroll, Single-Active Video & Touch Video Selection', () => {
  test('Hero transfers 0 B video; portrait < 900px selects mobile video; wide tablet >= 900px selects desktop video for eligible scenes only', () => {
    const hero = makeScene('sceneHero', 'dark', 0, 800, { 'data-video-desktop': '/desk-hero.mp4' });
    const novel = makeScene('sceneNovel', 'novel-adaptive', 800, 800, {
      'data-video-desktop': '/desk-novel.mp4',
      'data-video-mobile': '/mob-novel.mp4'
    });
    const wiki = makeScene('sceneWiki', 'dark', 1600, 800, { 'data-video-desktop': '/desk-wiki.mp4' });

    assert.equal(MobileEngine.resolveTouchVideoSrc(hero, 390), null);
    assert.equal(MobileEngine.resolveTouchVideoSrc(hero, 1024), null);
    assert.equal(MobileEngine.resolveTouchVideoSrc(wiki, 390), null);
    assert.equal(MobileEngine.resolveTouchVideoSrc(novel, 390), '/mob-novel.mp4');
    assert.equal(MobileEngine.resolveTouchVideoSrc(novel, 1024), '/desk-novel.mp4');
  });

  test('Enforces <= 1 playing decorative video and pauses on background tab visibilitychange', () => {
    const host = makeDesktopTestHost();
    host.win.innerWidth = 390;
    host.win.innerHeight = 844;
    const ctrl = MobileEngine.mountMobileCinema({ doc: host.doc, win: host.win });

    assert.equal(ctrl.getState().scrollVariant, 'native');
    assert.equal(ctrl.getState().timelineMs, 1000);

    // Media IO (3rd observer created) reports Novel and Screen both visible -> only 1 plays
    const mediaIO = host.ioInstances[2];
    mediaIO.trigger([
      { target: host.scenes[1], intersectionRatio: 0.75 },
      { target: host.scenes[2], intersectionRatio: 0.40 }
    ]);
    assert.equal(ctrl.getState().playingVideos, 1);
    assert.equal(ctrl.getState().activeVideoId, 'sceneNovel');

    // Background tab pauses all decorative videos
    host.doc.hidden = true;
    host.docListeners.visibilitychange[0]();
    assert.equal(ctrl.getState().playingVideos, 0);

    ctrl.destroy();
    assert.equal(host.doc.documentElement.getAttribute('data-scroll-variant'), null);
    assert.equal(host.doc.documentElement.getAttribute('data-mobile-snap'), null);
    assert.equal(host.ioInstances.every((io) => io.disconnected === true), true);
  });

  test('CLOSE08D Addition 01: Mobile snap eligibility (< 900px), wide touch tablet exclusion (>= 900px), tall-scene exception, Footer natural scrolling & cleanup', () => {
    // 1. Mobile 393x852 with ordinary viewport-sized scenes (852px), one tall scene (sceneNovel = 1480px), and tall Footer (1100px)
    const host = makeDesktopTestHost();
    host.win.innerWidth = 393;
    host.win.innerHeight = 852;
    host.scenes.forEach((s) => { s.offsetHeight = 852; });
    host.scenes[0].offsetHeight = 796; // Hero = 852 - 56px navbar
    host.scenes[1].offsetHeight = 1480; // Tall Novel scene (> 852 + 24)
    host.scenes[5].classList.add('kl-scene--footer');
    host.scenes[5].offsetHeight = 1100; // Tall Footer — must NEVER be flagged as tall-snap override

    const ctrl = MobileEngine.mountMobileCinema({ doc: host.doc, win: host.win });
    const st = ctrl.getState();
    assert.equal(st.scrollVariant, 'native');
    assert.equal(st.mobileSnapEligible, true);
    assert.equal(host.doc.documentElement.getAttribute('data-mobile-snap'), 'true');
    assert.deepEqual(st.tallSceneIds, ['sceneNovel']);
    assert.equal(host.scenes[1].getAttribute('data-scene-tall'), 'true');
    assert.equal(host.scenes[5].getAttribute('data-scene-tall'), null);

    // 2. Clean lifecycle teardown removes data-mobile-snap and data-scene-tall
    ctrl.destroy();
    assert.equal(host.doc.documentElement.getAttribute('data-mobile-snap'), null);
    assert.equal(host.scenes[1].getAttribute('data-scene-tall'), null);

    // 3. Wide coarse-pointer tablet (>= 900px) -> excluded from Mobile snap
    const tabletHost = makeDesktopTestHost();
    tabletHost.win.innerWidth = 1024;
    tabletHost.win.innerHeight = 768;
    const tabletCtrl = MobileEngine.mountMobileCinema({ doc: tabletHost.doc, win: tabletHost.win });
    assert.equal(tabletCtrl.getState().mobileSnapEligible, false);
    assert.equal(tabletHost.doc.documentElement.getAttribute('data-mobile-snap'), 'false');
    assert.deepEqual(tabletCtrl.getState().tallSceneIds, []);
    tabletCtrl.destroy();
    assert.equal(tabletHost.doc.documentElement.getAttribute('data-mobile-snap'), null);
  });

  test('CLOSE08D.2: resolveMobileSnapTarget handles micro-swipes (20-40px), 0-8px jitter, horizontal swipes, reversals, wheel bursts, tall scenes, and Footer deterministically', () => {
    const metrics = [
      { id: 'sceneHero', top: 56, snapTop: 0, bottom: 852, height: 796, isHero: true, isFooter: false, isTall: false },
      { id: 'sceneNovel', top: 852, snapTop: 852, bottom: 1704, height: 852, isHero: false, isFooter: false, isTall: false },
      { id: 'sceneScreen', top: 1704, snapTop: 1704, bottom: 2556, height: 852, isHero: false, isFooter: false, isTall: false },
      { id: 'sceneFooter', top: 2556, snapTop: 2490, bottom: 3342, height: 786, isHero: false, isFooter: true, isTall: false }
    ];

    // 1. Accidental 0-8px jitter -> stays on sceneHero (never advances)
    const jitterZero = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 0, startY: 0, fingerDeltaY: 6, fingerDeltaX: 1, viewportHeight: 852, maxScrollY: 2490, velocityPxPerMs: 0.02, lastMoveDeltaPx: 1, source: 'touch'
    });
    assert.equal(jitterZero, null);
    const jitterDrifted = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 8, startY: 0, fingerDeltaY: 8, fingerDeltaX: 1, viewportHeight: 852, maxScrollY: 2490, velocityPxPerMs: 0.02, lastMoveDeltaPx: 1, source: 'touch'
    });
    assert.equal(jitterDrifted.id, 'sceneHero');

    // 2. Intentional 20px, 30px, 40px slow upward micro-swipes (even when touch-slop leaves scrollY at 0!) -> advance exactly 1 scene
    const micro20TouchSlop = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 0, startY: 0, fingerDeltaY: 20, fingerDeltaX: 2, peakPosY: 20, viewportHeight: 852, maxScrollY: 2490, velocityPxPerMs: 0.04, lastMoveDeltaPx: 2, source: 'touch'
    });
    assert.equal(micro20TouchSlop.id, 'sceneNovel');

    const micro30Slow = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 14, startY: 0, fingerDeltaY: 30, fingerDeltaX: 2, peakPosY: 30, viewportHeight: 852, maxScrollY: 2490, velocityPxPerMs: 0.05, lastMoveDeltaPx: 2, source: 'touch'
    });
    assert.equal(micro30Slow.id, 'sceneNovel');

    // 40px slow swipe with brief pause before release (velocity decayed to 0) -> still advances cleanly to sceneNovel
    const micro40Paused = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 40, startY: 0, fingerDeltaY: 40, fingerDeltaX: 1, peakPosY: 40, viewportHeight: 852, maxScrollY: 2490, velocityPxPerMs: 0, lastMoveDeltaPx: 1, source: 'touch'
    });
    assert.equal(micro40Paused.id, 'sceneNovel');

    // 3. Intentional 30px downward micro-swipe from Novel -> returns exactly 1 scene to Hero (snapTop = 0)
    const back30 = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 840, startY: 852, fingerDeltaY: -30, fingerDeltaX: 1, peakNegY: 30, viewportHeight: 852, maxScrollY: 2490, velocityPxPerMs: -0.05, lastMoveDeltaPx: -2, source: 'touch'
    });
    assert.equal(back30.id, 'sceneHero');
    assert.equal(back30.snapTop, 0);

    // 4. Horizontal 80px swipe -> NEVER triggers vertical scene advancement
    const horiz = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 0, startY: 0, fingerDeltaY: 22, fingerDeltaX: 80, maxAbsX: 80, viewportHeight: 852, maxScrollY: 2490, velocityPxPerMs: 0.04, lastMoveDeltaPx: 2, source: 'touch'
    });
    assert.equal(horiz, null);

    // 5. Reversal mid-gesture (dragged up then pulled back downward before release) -> stays on sceneHero
    const rev = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 200, startY: 0, fingerDeltaY: 200, peakPosY: 240, viewportHeight: 852, maxScrollY: 2490, velocityPxPerMs: -0.2, lastMoveDeltaPx: -12, source: 'touch'
    });
    assert.equal(rev.id, 'sceneHero');

    const revBackToZero = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 12, startY: 0, fingerDeltaY: 8, peakPosY: 45, viewportHeight: 852, maxScrollY: 2490, velocityPxPerMs: -0.1, lastMoveDeltaPx: -8, source: 'touch'
    });
    assert.equal(revBackToZero.id, 'sceneHero');

    // 6. Mid-transition interruption between Hero (0) and Novel (852): upward step lands on Novel (never skips to Screen!)
    const midUp = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 520, startY: 480, fingerDeltaY: 40, peakPosY: 40, viewportHeight: 852, maxScrollY: 2490, velocityPxPerMs: 0.1, lastMoveDeltaPx: 4, source: 'touch'
    });
    assert.equal(midUp.id, 'sceneNovel');
    const midDown = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 440, startY: 480, fingerDeltaY: -40, peakNegY: 40, viewportHeight: 852, maxScrollY: 2490, velocityPxPerMs: -0.1, lastMoveDeltaPx: -4, source: 'touch'
    });
    assert.equal(midDown.id, 'sceneHero');

    // 7. Bounded wheel bursts (3x35px = 105px, 2x25px = 50px, reverse 3x-35px = -105px) -> advance/return 1 scene cleanly
    const wheel105 = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 105, startY: 0, wheelBurstDeltaY: 105, viewportHeight: 852, maxScrollY: 2490, source: 'wheel-burst'
    });
    assert.equal(wheel105.id, 'sceneNovel');
    const wheel50 = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 50, startY: 0, wheelBurstDeltaY: 50, viewportHeight: 852, maxScrollY: 2490, source: 'wheel-burst'
    });
    assert.equal(wheel50.id, 'sceneNovel');
    const wheelRev = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 747, startY: 852, wheelBurstDeltaY: -105, viewportHeight: 852, maxScrollY: 2490, source: 'wheel-burst'
    });
    assert.equal(wheelRev.id, 'sceneHero');

    // 8. Tall scene exception: micro-swipe from top OR reading inside tall Novel (height 1800px) NEVER skips or traps!
    const tallMetrics = [
      metrics[0],
      { id: 'sceneNovel', top: 852, snapTop: 852, bottom: 2652, height: 1800, isHero: false, isFooter: false, isTall: true },
      { id: 'sceneScreen', top: 2652, snapTop: 2652, bottom: 3504, height: 852, isHero: false, isFooter: false, isTall: false }
    ];
    const tallTopMicro = MobileEngine.resolveMobileSnapTarget({
      metrics: tallMetrics, currentY: 852, startY: 852, fingerDeltaY: 35, peakPosY: 35, viewportHeight: 852, maxScrollY: 2652, velocityPxPerMs: 0.1, lastMoveDeltaPx: 4, source: 'touch'
    });
    assert.equal(tallTopMicro, null);
    const insideTall = MobileEngine.resolveMobileSnapTarget({
      metrics: tallMetrics, currentY: 1320, startY: 852, fingerDeltaY: 468, viewportHeight: 852, maxScrollY: 2652, velocityPxPerMs: 0.2, lastMoveDeltaPx: 8, source: 'touch'
    });
    assert.equal(insideTall, null);
    // Crossing past tall scene's bottom resumes snapping cleanly to sceneScreen
    const exitTall = MobileEngine.resolveMobileSnapTarget({
      metrics: tallMetrics, currentY: 1860, startY: 1650, fingerDeltaY: 210, viewportHeight: 852, maxScrollY: 2652, velocityPxPerMs: 0.3, lastMoveDeltaPx: 10, source: 'touch'
    });
    assert.equal(exitTall.id, 'sceneScreen');

    // 9. Footer natural scrolling: inside Footer returns null; intentional downward micro-swipe from Footer top returns to sceneScreen
    const inFooter = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 2490, startY: 2490, fingerDeltaY: 30, viewportHeight: 852, maxScrollY: 2490, velocityPxPerMs: 0.1, lastMoveDeltaPx: 4, source: 'touch'
    });
    assert.equal(inFooter, null);
    const exitFooterUp = MobileEngine.resolveMobileSnapTarget({
      metrics, currentY: 2490, startY: 2490, fingerDeltaY: -35, peakNegY: 35, viewportHeight: 852, maxScrollY: 2490, velocityPxPerMs: -0.05, lastMoveDeltaPx: -3, source: 'touch'
    });
    assert.equal(exitFooterUp.id, 'sceneScreen');

    // 10. Bounded snap duration stays strictly within 145-205ms (fast, decisive, smooth)
    assert.ok(MobileEngine.computeSnapDurationMs(426, 852) >= 145 && MobileEngine.computeSnapDurationMs(426, 852) <= 205);
    assert.ok(MobileEngine.computeSnapDurationMs(852, 852) <= 205);
  });

  test('CLOSE08D.2: touch micro-swipe, touchcancel/multi-touch/horizontal isolation, wheel burst without preventDefault, interruption, and Reduced Motion', async () => {
    const host = makeDesktopTestHost();
    host.win.innerWidth = 393;
    host.win.innerHeight = 852;
    host.scenes[0]._top = 56; host.scenes[0].offsetHeight = 796;
    host.scenes[1]._top = 852; host.scenes[1].offsetHeight = 852;
    host.scenes[2]._top = 1704; host.scenes[2].offsetHeight = 852;
    host.scenes[3]._top = 2556; host.scenes[3].offsetHeight = 852;
    host.scenes[4]._top = 3408; host.scenes[4].offsetHeight = 852;
    host.scenes[5]._top = 4260; host.scenes[5].offsetHeight = 780; host.scenes[5].classList.add('kl-scene--footer');
    host.doc.documentElement.scrollHeight = 5040;

    let pendingRaf = null;
    host.win.requestAnimationFrame = (cb) => { pendingRaf = cb; return 42; };
    host.win.cancelAnimationFrame = () => { pendingRaf = null; };
    const origScrollTo = host.win.scrollTo;
    host.win.scrollTo = (a, b) => origScrollTo(0, typeof a === 'object' ? a.top : b);

    const ctrl = MobileEngine.mountMobileCinema({ doc: host.doc, win: host.win });

    // 1. Short 25px slow upward touch (even with scrollY still at 0 due to touch-slop) immediately targets sceneNovel
    host.winListeners.touchstart[0]({ touches: [{ clientX: 200, clientY: 500 }] });
    host.winListeners.touchmove[0]({ touches: [{ clientX: 202, clientY: 475 }] });
    host.winListeners.touchend[0]({ touches: [] });

    assert.equal(ctrl.getState().snapAnimating, true);
    assert.equal(ctrl.getState().snapTargetId, 'sceneNovel');

    // 2. Immediate user touchstart cancels active snap animation cleanly
    host.winListeners.touchstart[0]({ touches: [{ clientX: 200, clientY: 400 }] });
    assert.equal(ctrl.getState().snapAnimating, false);
    assert.equal(ctrl.getState().snapTargetId, null);

    // 3. touchcancel MUST NOT trigger forward navigation!
    host.winListeners.touchmove[0]({ touches: [{ clientX: 200, clientY: 350 }] });
    host.winListeners.touchcancel[0]();
    assert.equal(ctrl.getState().snapAnimating, false);
    assert.equal(ctrl.getState().snapTargetId, null);

    // 4. Multi-touch gesture (pinch/zoom) MUST NOT trigger scene navigation on finger lift
    host.winListeners.touchstart[0]({ touches: [{ clientX: 180, clientY: 500 }] });
    host.winListeners.touchmove[0]({ touches: [{ clientX: 180, clientY: 450 }, { clientX: 220, clientY: 550 }] });
    host.winListeners.touchend[0]({ touches: [] });
    assert.equal(ctrl.getState().snapAnimating, false);

    // 5. Horizontal 80px swipe MUST NOT trigger vertical scene navigation
    host.winListeners.touchstart[0]({ touches: [{ clientX: 300, clientY: 500 }] });
    host.winListeners.touchmove[0]({ touches: [{ clientX: 220, clientY: 482 }] });
    host.winListeners.touchend[0]({ touches: [] });
    assert.equal(ctrl.getState().snapAnimating, false);

    // 6. Small bounded wheel burst (2x25px = 50px) NEVER calls preventDefault() and advances 1 scene cleanly without duplicate skip
    let wheelPrevented = false;
    host.winListeners.wheel[0]({ deltaY: 25, preventDefault: () => { wheelPrevented = true; } });
    host.win.scrollTo({ top: 25 });
    host.winListeners.wheel[0]({ deltaY: 25, preventDefault: () => { wheelPrevented = true; } });
    host.win.scrollTo({ top: 50 });
    assert.equal(wheelPrevented, false);

    await new Promise((r) => setTimeout(r, 95));
    assert.equal(ctrl.getState().snapAnimating, true);
    assert.equal(ctrl.getState().snapTargetId, 'sceneNovel');

    // Trailing same-direction trackpad inertia tick during active wheel-burst snap does NOT double-advance to sceneScreen!
    host.winListeners.wheel[0]({ deltaY: 35, preventDefault: () => { wheelPrevented = true; } });
    assert.equal(wheelPrevented, false);
    assert.equal(ctrl.getState().snapTargetId, 'sceneNovel');

    ctrl.destroy();
    assert.equal(host.doc.documentElement.getAttribute('data-mobile-snap'), null);

    // 7. Reduced Motion: 30px micro-swipe aligns immediately on release with ZERO rAF animation loop
    const rmHost = makeDesktopTestHost({ reduced: true });
    rmHost.win.innerWidth = 393;
    rmHost.win.innerHeight = 852;
    rmHost.scenes[0]._top = 56; rmHost.scenes[0].offsetHeight = 796;
    rmHost.scenes[1]._top = 852; rmHost.scenes[1].offsetHeight = 852;
    rmHost.doc.documentElement.scrollHeight = 5040;
    let rmRafCalls = 0;
    rmHost.win.requestAnimationFrame = () => { rmRafCalls++; return 1; };
    const rmOrigScrollTo = rmHost.win.scrollTo;
    rmHost.win.scrollTo = (a, b) => rmOrigScrollTo(0, typeof a === 'object' ? a.top : b);

    const rmCtrl = MobileEngine.mountMobileCinema({ doc: rmHost.doc, win: rmHost.win });
    rmHost.winListeners.touchstart[0]({ touches: [{ clientX: 200, clientY: 600 }] });
    rmHost.winListeners.touchmove[0]({ touches: [{ clientX: 200, clientY: 570 }] });
    rmHost.winListeners.touchend[0]({ touches: [] });

    assert.equal(rmCtrl.getState().snapAnimating, false);
    assert.ok(rmRafCalls <= 1, 'Reduced Motion must never run a multi-frame animation loop');
    assert.equal(rmHost.win.scrollY, 852);
    rmCtrl.destroy();
  });
});
