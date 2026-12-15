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
    assert.equal(host.ioInstances.every((io) => io.disconnected === true), true);
  });
});
