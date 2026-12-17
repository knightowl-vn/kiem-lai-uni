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

describe('HomeMobileCinema — UIUX-POLISH01B-S1 One-Scene Touch Engine, iPad Coverage, Non-Gesture Nav & Media', () => {
  function makeTouchEvent(touches, { cancelable = true, target = {} } = {}) {
    let prevented = false;
    return {
      touches,
      cancelable,
      target,
      preventDefault() { prevented = true; },
      get defaultPrevented() { return prevented; }
    };
  }

  function makeMobileTestHost({ width = 390, height = 844, reduced = false, overlayOpen = false } = {}) {
    const host = makeDesktopTestHost({ reduced, overlayOpen });
    const styleStore = {};
    host.doc.documentElement.style = styleStore;
    host.win.innerWidth = width;
    host.win.innerHeight = height;

    const navH = width >= 768 ? 60 : 56;
    host.scenes[0]._top = navH; host.scenes[0].offsetHeight = height - navH;
    host.scenes[1]._top = height; host.scenes[1].offsetHeight = height;
    host.scenes[2]._top = height * 2; host.scenes[2].offsetHeight = height;
    host.scenes[3]._top = height * 3; host.scenes[3].offsetHeight = height;
    host.scenes[4]._top = height * 4; host.scenes[4].offsetHeight = height;
    host.scenes[5]._top = height * 5; host.scenes[5].offsetHeight = height - 60;
    host.scenes[5].classList.add('kl-scene--footer');
    host.scenes.forEach((s) => {
      s.getBoundingClientRect = function () {
        return {
          top: this._top - this._scrollRef.y,
          bottom: this._top + this.offsetHeight - this._scrollRef.y,
          width,
          height: this.offsetHeight
        };
      };
    });
    host.doc.documentElement.scrollHeight = height * 6 - 60;

    // Scoped gesture root (#mainContent) & mobile non-gesture controls
    const mainListeners = {};
    const mainEl = {
      id: 'mainContent',
      addEventListener: (t, fn) => { (mainListeners[t] = mainListeners[t] || []).push(fn); },
      removeEventListener: (t, fn) => {
        if (mainListeners[t]) mainListeners[t] = mainListeners[t].filter((f) => f !== fn);
      }
    };

    const navListeners = {};
    const makeBtn = (id) => {
      const attrs = {};
      let focusCount = 0;
      return {
        id,
        disabled: false,
        setAttribute: (k, v) => { attrs[k] = String(v); },
        getAttribute: (k) => (k in attrs ? attrs[k] : null),
        addEventListener: (t, fn) => { (navListeners[id + ':' + t] = navListeners[id + ':' + t] || []).push(fn); },
        contains: () => false,
        focus: () => { focusCount++; },
        getFocusCount: () => focusCount
      };
    };

    const touchNavPrev = makeBtn('klTouchScenePrev');
    const touchNavNext = makeBtn('klTouchSceneNext');
    const touchNavTrigger = makeBtn('klTouchSceneTrigger');
    const touchNavLabel = { textContent: 'Khởi đầu' };
    const sceneLabels = ['Khởi đầu', 'Đọc truyện', 'Hoạt hình', 'Bách khoa', 'Cộng đồng', 'Kết'];
    const touchNavOpts = host.scenes.map((sc, i) => {
      const attrs = { 'data-scene-nav-target': sc.id, 'data-scroll-to': sc.id };
      return {
        textContent: sceneLabels[i] || sc.id,
        setAttribute: (k, v) => { attrs[k] = String(v); },
        getAttribute: (k) => (k in attrs ? attrs[k] : null),
        removeAttribute: (k) => { delete attrs[k]; },
        addEventListener: (t, fn) => { (navListeners['opt:' + sc.id + ':' + t] = navListeners['opt:' + sc.id + ':' + t] || []).push(fn); }
      };
    });
    const touchNavMenu = {
      hidden: true,
      setAttribute(k) { if (k === 'hidden') this.hidden = true; },
      removeAttribute(k) { if (k === 'hidden') this.hidden = false; },
      hasAttribute(k) { return k === 'hidden' && this.hidden; },
      contains: () => false,
      querySelectorAll: () => touchNavOpts
    };

    const railLinks = host.scenes.map((sc) => {
      const attrs = { 'data-rail-target': sc.id, 'data-scroll-to': sc.id };
      return {
        setAttribute: (k, v) => { attrs[k] = String(v); },
        getAttribute: (k) => (k in attrs ? attrs[k] : null),
        removeAttribute: (k) => { delete attrs[k]; },
        addEventListener: () => {}
      };
    });
    host.rail.querySelectorAll = () => railLinks;

    const origGetById = host.doc.getElementById;
    host.doc.getElementById = (id) => {
      if (id === 'mainContent') return mainEl;
      if (id === 'klTouchScenePrev') return touchNavPrev;
      if (id === 'klTouchSceneNext') return touchNavNext;
      if (id === 'klTouchSceneTrigger') return touchNavTrigger;
      if (id === 'klTouchSceneLabel') return touchNavLabel;
      if (id === 'klTouchSceneMenu') return touchNavMenu;
      return origGetById(id);
    };

    const origQuerySel = host.doc.querySelector;
    let openSelector = null;
    host.doc.querySelector = (sel) => {
      if (openSelector && sel === openSelector) return { hidden: false, hasAttribute: () => false };
      if (sel === '#klTouchSceneMenu:not([hidden])' && !touchNavMenu.hidden) return touchNavMenu;
      return origQuerySel(sel);
    };

    const origQueryAll = host.doc.querySelectorAll;
    host.doc.querySelectorAll = (sel) => {
      if (sel === '[data-scroll-to]') return touchNavOpts;
      return origQueryAll(sel);
    };

    const docDispatched = [];
    host.doc.dispatchEvent = (ev) => {
      docDispatched.push(ev);
      (host.docListeners[ev.type] || []).forEach((fn) => fn(ev));
    };

    let fakeNow = 1000;
    let rafQueue = [];
    host.win.performance = { now: () => fakeNow };
    host.win.requestAnimationFrame = (cb) => {
      const id = rafQueue.length + 1;
      rafQueue.push({ id, cb, active: true });
      return id;
    };
    host.win.cancelAnimationFrame = (id) => {
      const entry = rafQueue.find((r) => r.id === id);
      if (entry) entry.active = false;
    };
    const origScrollTo = host.win.scrollTo;
    host.win.scrollTo = (a, b) => origScrollTo(0, typeof a === 'object' ? a.top : b);

    return {
      ...host,
      mainEl,
      mainListeners,
      navListeners,
      touchNavPrev,
      touchNavNext,
      touchNavTrigger,
      touchNavLabel,
      touchNavMenu,
      touchNavOpts,
      railLinks,
      docDispatched,
      styleStore,
      setOpenSelector(sel) { openSelector = sel; },
      advanceTime(ms) { fakeNow += ms; },
      stepRaf(dtMs) {
        fakeNow += dtMs;
        const batch = rafQueue.splice(0);
        batch.forEach((r) => { if (r.active) r.cb(fakeNow); });
      },
      flushRaf(steps = 8, stepMs = 100) {
        for (let i = 0; i < steps && rafQueue.length > 0; i++) {
          this.stepRaf(stepMs);
        }
      },
      getPendingRafCount: () => rafQueue.filter((r) => r.active).length
    };
  }

  test('Hero/Wiki/Community transfer 0 B video; portrait < 900px selects mobile video; wide tablet >= 900px selects desktop video for eligible slots', () => {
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

  test('Enforces <= 1 playing decorative video, detaches offscreen src >= 2 scenes away, pauses on background tab & cleans up', () => {
    const host = makeMobileTestHost({ width: 390, height: 844 });
    const ctrl = MobileEngine.mountMobileCinema({ doc: host.doc, win: host.win });

    assert.equal(ctrl.getState().scrollVariant, 'controlled-one-scene');
    assert.equal(ctrl.getState().oneSceneActive, true);
    assert.equal(ctrl.getState().timelineMs, 680);

    // Media IO (3rd observer created) reports Novel and Screen both visible -> only 1 plays
    const mediaIO = host.ioInstances[2];
    mediaIO.trigger([
      { target: host.scenes[0], intersectionRatio: 0 },
      { target: host.scenes[1], intersectionRatio: 0.75 },
      { target: host.scenes[2], intersectionRatio: 0.40 }
    ]);
    assert.equal(ctrl.getState().playingVideos, 1);
    assert.equal(ctrl.getState().activeVideoId, 'sceneNovel');
    assert.equal(host.scenes[1].video.getAttribute('src'), '/synthetic/novel-mob.mp4');

    // Move to Wiki (index 3, distance 2 from Novel index 1) -> Novel src detached to release decoder memory
    mediaIO.trigger([
      { target: host.scenes[0], intersectionRatio: 0 },
      { target: host.scenes[1], intersectionRatio: 0 },
      { target: host.scenes[2], intersectionRatio: 0 },
      { target: host.scenes[3], intersectionRatio: 0.90 }
    ]);
    assert.equal(ctrl.getState().playingVideos, 0);
    assert.equal(host.scenes[1].video.getAttribute('src'), null);

    // Switch back to Screen -> plays 1 video; then background tab pauses all
    mediaIO.trigger([
      { target: host.scenes[2], intersectionRatio: 0.80 },
      { target: host.scenes[3], intersectionRatio: 0 }
    ]);
    assert.equal(ctrl.getState().playingVideos, 1);
    host.doc.hidden = true;
    host.docListeners.visibilitychange[0]();
    assert.equal(ctrl.getState().playingVideos, 0);

    ctrl.destroy();
    assert.equal(host.doc.documentElement.getAttribute('data-scroll-variant'), null);
    assert.equal(host.doc.documentElement.getAttribute('data-touch-active'), null);
    assert.equal(host.ioInstances.every((io) => io.disconnected === true), true);
  });

  test('resolveTouchGestureTarget: enforces ONE GESTURE = AT MOST ONE SCENE across 10/18/40/140/400px, thumb-roll, reversal, rapid swipes, touchcancel, tall scenes & Footer', () => {
    const metrics = [
      { id: 'sceneHero', top: 56, snapTop: 0, bottom: 844, height: 788, isHero: true, isFooter: false, isTall: false },
      { id: 'sceneNovel', top: 844, snapTop: 844, bottom: 1688, height: 844, isHero: false, isFooter: false, isTall: false },
      { id: 'sceneScreen', top: 1688, snapTop: 1688, bottom: 2532, height: 844, isHero: false, isFooter: false, isTall: false },
      { id: 'sceneWiki', top: 2532, snapTop: 2532, bottom: 3376, height: 844, isHero: false, isFooter: false, isTall: false },
      { id: 'sceneFooter', top: 3376, snapTop: 3376, bottom: 4500, height: 1124, isHero: false, isFooter: true, isTall: false }
    ];

    // 1. 10px accidental jitter NEVER changes scenes (even with velocity spike)
    const jitter10 = MobileEngine.resolveTouchGestureTarget({
      metrics, baseIndex: 0, currentY: 5, viewportHeight: 844, netDy: 10, peakPosY: 10, releaseVelocity: 0.9
    });
    assert.notEqual(jitter10.action, 'navigate');
    assert.equal(jitter10.targetIndex, 0);
    assert.equal(jitter10.reason, 'jitter');

    // 2. Deliberate 18px, 40px, 140px, 400px swipes ALL advance STRICTLY +1 scene (never skip!)
    for (const dy of [18, 40, 140, 400]) {
      const res = MobileEngine.resolveTouchGestureTarget({
        metrics, baseIndex: 0, currentY: 20, viewportHeight: 844, netDy: dy, peakPosY: dy, releaseVelocity: dy >= 140 ? 2.8 : 0.0
      });
      assert.equal(res.action, 'navigate', `dy=${dy}px must navigate`);
      assert.equal(res.targetIndex, 1, `dy=${dy}px must strictly land on sceneNovel (index 1), never skip`);
    }

    // 3. Fast short flick (14px with >= 0.28 px/ms velocity) advances +1; slow 14px drag settles back
    const fastShort = MobileEngine.resolveTouchGestureTarget({
      metrics, baseIndex: 0, currentY: 8, viewportHeight: 844, netDy: 14, peakPosY: 14, releaseVelocity: 0.35
    });
    assert.equal(fastShort.action, 'navigate');
    assert.equal(fastShort.targetIndex, 1);

    const slowShort = MobileEngine.resolveTouchGestureTarget({
      metrics, baseIndex: 0, currentY: 8, viewportHeight: 844, netDy: 14, peakPosY: 14, releaseVelocity: 0.05
    });
    assert.equal(slowShort.action, 'settle-back');
    assert.equal(slowShort.targetIndex, 0);

    // 4. Anti-thumb-roll: 70px upward swipe + 7-12px downward thumb-roll on finger lift still advances +1!
    const thumbRoll7 = MobileEngine.resolveTouchGestureTarget({
      metrics, baseIndex: 0, currentY: 32, viewportHeight: 844, netDy: 63, peakPosY: 70, releaseVelocity: -0.15
    });
    assert.equal(thumbRoll7.action, 'navigate');
    assert.equal(thumbRoll7.targetIndex, 1);

    const thumbRoll12 = MobileEngine.resolveTouchGestureTarget({
      metrics, baseIndex: 0, currentY: 30, viewportHeight: 844, netDy: 58, peakPosY: 70, releaseVelocity: -0.20
    });
    assert.equal(thumbRoll12.action, 'navigate');
    assert.equal(thumbRoll12.targetIndex, 1);

    // 5. True direction reversal: 120px up -> 60px pullback -> settles back cleanly to base scene
    const trueRev = MobileEngine.resolveTouchGestureTarget({
      metrics, baseIndex: 0, currentY: 30, viewportHeight: 844, netDy: 60, peakPosY: 120, releaseVelocity: -0.35
    });
    assert.equal(trueRev.action, 'settle-back');
    assert.equal(trueRev.targetIndex, 0);
    assert.equal(trueRev.reason, 'reversed');

    // 6. Rapid double swipe mid-flight (>= 110ms -> advances to interruptedTargetIndex + 1; < 110ms -> completes target without double-skip)
    const rapidValid = MobileEngine.resolveTouchGestureTarget({
      metrics, baseIndex: 1, currentY: 420, viewportHeight: 844, netDy: 60, peakPosY: 60,
      interrupted: true, interruptedDir: 1, interruptedElapsedMs: 220, interruptedTargetIndex: 1
    });
    assert.equal(rapidValid.action, 'navigate');
    assert.equal(rapidValid.targetIndex, 2);
    assert.equal(rapidValid.reason, 'rapid-next');

    const rapidDebounce = MobileEngine.resolveTouchGestureTarget({
      metrics, baseIndex: 1, currentY: 180, viewportHeight: 844, netDy: 40, peakPosY: 40,
      interrupted: true, interruptedDir: 1, interruptedElapsedMs: 60, interruptedTargetIndex: 1
    });
    assert.equal(rapidDebounce.action, 'navigate');
    assert.equal(rapidDebounce.targetIndex, 1);
    assert.equal(rapidDebounce.reason, 'rapid-debounced-complete');

    // 7. Mid-flight opposite-direction reversal (Hero -> Novel reversed back to Hero)
    const midRev = MobileEngine.resolveTouchGestureTarget({
      metrics, baseIndex: 1, currentY: 420, viewportHeight: 844, netDy: -45, peakNegY: 45,
      interrupted: true, interruptedDir: 1, interruptedElapsedMs: 200, interruptedTargetIndex: 1
    });
    assert.equal(midRev.action, 'navigate');
    assert.equal(midRev.targetIndex, 0);
    assert.equal(midRev.reason, 'mid-flight-reverse');

    // 8. touchcancel & horizontal swipe NEVER advance scenes
    const canceled = MobileEngine.resolveTouchGestureTarget({
      metrics, baseIndex: 0, currentY: 25, viewportHeight: 844, netDy: 90, peakPosY: 90, wasCanceled: true
    });
    assert.equal(canceled.action, 'settle-back');
    assert.equal(canceled.targetIndex, 0);

    const horiz = MobileEngine.resolveTouchGestureTarget({
      metrics, baseIndex: 0, currentY: 0, viewportHeight: 844, netDy: 24, peakPosY: 24, maxAbsX: 80
    });
    assert.notEqual(horiz.action, 'navigate');

    // 9. Tall scene & Footer interior protection + jitter at tall bottom settles back to startScrollY (never jumps to top!)
    const tallMetrics = [
      metrics[0],
      { id: 'sceneNovel', top: 844, snapTop: 844, bottom: 2444, height: 1600, isHero: false, isFooter: false, isTall: true },
      { id: 'sceneScreen', top: 2444, snapTop: 2444, bottom: 3288, height: 844, isHero: false, isFooter: false, isTall: false }
    ];
    const tallInterior = MobileEngine.resolveTouchGestureTarget({
      metrics: tallMetrics, baseIndex: 1, currentY: 1100, startScrollY: 1100, viewportHeight: 844, netDy: 80, peakPosY: 80
    });
    assert.equal(tallInterior.action, 'none');
    assert.equal(tallInterior.reason, 'tall-interior-down');

    const tallBottomExit = MobileEngine.resolveTouchGestureTarget({
      metrics: tallMetrics, baseIndex: 1, currentY: 1600, startScrollY: 1600, viewportHeight: 844, netDy: 50, peakPosY: 50
    });
    assert.equal(tallBottomExit.action, 'navigate');
    assert.equal(tallBottomExit.targetIndex, 2);

    const tallBottomJitter = MobileEngine.resolveTouchGestureTarget({
      metrics: tallMetrics, baseIndex: 1, currentY: 1605, startScrollY: 1600, viewportHeight: 844, netDy: 8, peakPosY: 8
    });
    assert.equal(tallBottomJitter.action, 'settle-back');
    assert.equal(tallBottomJitter.targetScrollY, 1600);

    // Footer top upward return to Wiki
    const footerReturn = MobileEngine.resolveTouchGestureTarget({
      metrics, baseIndex: 4, currentY: 3376, startScrollY: 3376, viewportHeight: 844, netDy: -40, peakNegY: 40
    });
    assert.equal(footerReturn.action, 'navigate');
    assert.equal(footerReturn.targetIndex, 3);
  });

  test('State machine lifecycle: 18px..400px one-scene, zero overflowY lock, rapid triple swipe, touchcancel, cancelable=false fallback, PTR, pinch, horizontal, overlays, tall & iPad >= 900px', () => {
    // 1. Verify coarse-pointer iPad widths (820px, 1024px, 1180px, 1366px) all activate one-scene engine
    for (const [w, h] of [[820, 1180], [1024, 1366], [1180, 820], [1366, 1024]]) {
      const iHost = makeMobileTestHost({ width: w, height: h });
      const iCtrl = MobileEngine.mountMobileCinema({ doc: iHost.doc, win: iHost.win });
      assert.equal(iCtrl.getState().oneSceneActive, true, `iPad ${w}x${h} must run controlled one-scene engine`);
      assert.equal(iCtrl.getState().scrollVariant, 'controlled-one-scene');
      assert.equal(iHost.styleStore.overflowY, undefined, `iPad ${w}x${h} must NEVER mutate documentElement.style.overflowY`);
      iCtrl.destroy();
    }

    // 2. Full state machine interactions on iPhone 390x844
    const host = makeMobileTestHost({ width: 390, height: 844 });
    const ctrl = MobileEngine.mountMobileCinema({ doc: host.doc, win: host.win });

    // Helper to perform a single vertical swipe on #mainContent
    const swipe = (y0, y1, { x0 = 200, x1 = 202, dtMs = 40, cancelable = true, cancel = false } = {}) => {
      const ts = makeTouchEvent([{ clientX: x0, clientY: y0 }], { cancelable });
      host.mainListeners.touchstart[0](ts);
      host.advanceTime(Math.max(10, Math.round(dtMs / 2)));
      const midY = y0 + (y1 - y0) * 0.5;
      const midX = x0 + (x1 - x0) * 0.5;
      const tm1 = makeTouchEvent([{ clientX: midX, clientY: midY }], { cancelable });
      host.mainListeners.touchmove[0](tm1);
      host.advanceTime(Math.max(10, Math.round(dtMs / 2)));
      const tm2 = makeTouchEvent([{ clientX: x1, clientY: y1 }], { cancelable });
      host.mainListeners.touchmove[0](tm2);
      if (cancel) {
        host.mainListeners.touchcancel[0](makeTouchEvent([]));
      } else {
        host.mainListeners.touchend[0](makeTouchEvent([]));
      }
      return { tm1, tm2 };
    };

    // 2a. Hero top Pull-to-Refresh (swipe DOWN at scrollY=0) yields to NATIVE_PASSTHROUGH without preventDefault
    const ptr = swipe(300, 380);
    assert.equal(ptr.tm1.defaultPrevented, false, 'Pull-to-Refresh at Hero top must NOT call preventDefault()');
    assert.equal(ptr.tm2.defaultPrevented, false);
    assert.equal(ctrl.getState().activeSceneId, 'sceneHero');
    assert.equal(ctrl.getState().gestureState, 'IDLE');

    // 2b. 10px jitter never changes scene
    swipe(500, 490);
    host.flushRaf();
    assert.equal(ctrl.getState().activeSceneId, 'sceneHero');
    assert.equal(host.win.scrollY, 0);

    // 2c. 400px fast flick advances STRICTLY 1 scene (Hero -> Novel) and never touches overflowY
    const flick400 = swipe(700, 300, { dtMs: 36 });
    assert.equal(flick400.tm1.defaultPrevented, true, 'Owned vertical swipe must prevent native fling');
    assert.equal(ctrl.getState().gestureState, 'ANIMATING');
    assert.equal(ctrl.getState().animTargetId, 'sceneNovel');
    assert.equal(host.styleStore.overflowY, undefined, 'Must NEVER set documentElement.style.overflowY');
    // Proactive mid-glide entrance triggers before landing
    host.stepRaf(220);
    assert.equal(host.scenes[1].classList.contains('is-animating'), true, 'Target scene entrance must trigger mid-glide');
    host.flushRaf();
    assert.equal(ctrl.getState().activeSceneId, 'sceneNovel');
    assert.equal(host.win.scrollY, 844);
    assert.equal(ctrl.getState().gestureState, 'IDLE');

    // 2d. Rapid double & triple gestures (Novel -> Screen -> Wiki -> Community)
    swipe(550, 460); // Novel -> Screen
    host.stepRaf(180); // mid-flight >= 110ms
    swipe(550, 460); // rapid 2nd -> Wiki
    assert.equal(ctrl.getState().animTargetId, 'sceneWiki');
    host.stepRaf(180); // mid-flight >= 110ms
    swipe(550, 460); // rapid 3rd -> Community
    assert.equal(ctrl.getState().animTargetId, 'sceneCommunity');
    host.flushRaf();
    assert.equal(ctrl.getState().activeSceneId, 'sceneCommunity');
    assert.equal(host.win.scrollY, 844 * 4);

    // 2e. Mid-flight opposite-direction reversal (Community -> Wiki, reversed back to Community)
    swipe(400, 500); // Community -> Wiki
    assert.equal(ctrl.getState().animTargetId, 'sceneWiki');
    host.stepRaf(180);
    swipe(550, 460); // opposite -> Community
    assert.equal(ctrl.getState().animTargetId, 'sceneCommunity');
    host.flushRaf();
    assert.equal(ctrl.getState().activeSceneId, 'sceneCommunity');

    // 2f. touchcancel never advances scenes
    swipe(400, 520, { cancel: true });
    host.flushRaf();
    assert.equal(ctrl.getState().activeSceneId, 'sceneCommunity');

    // 2g. ev.cancelable === false degrades safely to NATIVE_ABORTED without throwing or locking
    const nonCancelable = swipe(400, 520, { cancelable: false });
    assert.equal(nonCancelable.tm1.defaultPrevented, false);
    assert.equal(ctrl.getState().gestureState, 'IDLE');

    // 2h. Horizontal swipe & pinch-zoom yield to NATIVE_PASSTHROUGH
    const horiz = swipe(500, 480, { x0: 300, x1: 180 });
    assert.equal(horiz.tm1.defaultPrevented, false);
    assert.equal(ctrl.getState().activeSceneId, 'sceneCommunity');

    host.mainListeners.touchstart[0](makeTouchEvent([{ clientX: 150, clientY: 500 }]));
    const pinchMove = makeTouchEvent([{ clientX: 150, clientY: 450 }, { clientX: 250, clientY: 550 }]);
    host.mainListeners.touchmove[0](pinchMove);
    host.mainListeners.touchend[0](makeTouchEvent([]));
    assert.equal(pinchMove.defaultPrevented, false);
    assert.equal(ctrl.getState().activeSceneId, 'sceneCommunity');

    // 2i. Open Stage04 overlays (drawer, notifications, media menu, scene menu) block vertical hijack
    for (const overlayCheck of [
      () => host.doc.body.classList.add('kl-mobile-nav-open'),
      () => host.setOpenSelector('#klMobileNavDrawer:not([hidden])'),
      () => host.setOpenSelector('#navbarNotificationsPanel:not([hidden])'),
      () => host.setOpenSelector('#klMediaModeMenu:not([hidden])')
    ]) {
      host.doc.body.classList.remove('kl-mobile-nav-open');
      host.setOpenSelector(null);
      overlayCheck();
      const blocked = swipe(400, 520);
      assert.equal(blocked.tm1.defaultPrevented, false);
      assert.equal(ctrl.getState().activeSceneId, 'sceneCommunity');
    }
    host.doc.body.classList.remove('kl-mobile-nav-open');
    host.setOpenSelector(null);

    ctrl.destroy();
  });

  test('Mobile non-gesture navigation (#klTouchSceneDock, #klDocRail, keyboard), orientation re-alignment & Reduced Motion', async () => {
    const host = makeMobileTestHost({ width: 390, height: 844 });
    const ctrl = MobileEngine.mountMobileCinema({ doc: host.doc, win: host.win });

    // 1. Mobile Scene Navigator compact index pill, menu steppers & overlay mutual exclusion
    assert.equal(host.touchNavLabel.textContent, '1/6');
    assert.ok(host.touchNavTrigger.getAttribute('aria-label').includes('Khởi đầu'));
    assert.equal(host.touchNavPrev.disabled, true);
    host.navListeners['klTouchSceneNext:click'][0]();
    host.flushRaf();
    assert.equal(ctrl.getState().activeSceneId, 'sceneNovel');
    assert.equal(host.touchNavLabel.textContent, '2/6');
    assert.ok(host.touchNavTrigger.getAttribute('aria-label').includes('Đọc truyện'));
    assert.equal(host.touchNavPrev.disabled, false);

    // Open scene menu -> emits kl:overlay-open, sibling overlay closes it
    host.navListeners['klTouchSceneTrigger:click'][0]({ stopPropagation: () => {} });
    assert.equal(host.touchNavMenu.hidden, false);
    assert.equal(host.docDispatched.some((e) => e.type === 'kl:overlay-open' && e.detail.source === 'home-scene-nav'), true);

    host.doc.dispatchEvent({ type: 'kl:overlay-open', detail: { source: 'home-media' } });
    assert.equal(host.touchNavMenu.hidden, true);

    // Reopen and jump directly to Footer via option click
    host.navListeners['klTouchSceneTrigger:click'][0]({ stopPropagation: () => {} });
    host.navListeners['opt:sceneFooter:click'][0]({ preventDefault: () => {} });
    host.flushRaf();
    assert.equal(ctrl.getState().activeSceneId, 'sceneFooter');
    assert.equal(host.touchNavMenu.hidden, true);
    assert.equal(host.touchNavNext.disabled, true);

    // 2. Keyboard navigation (Home, ArrowDown, PageDown, ArrowUp, End)
    let keyPrevented = false;
    host.winListeners.keydown[0]({ key: 'Home', target: { tagName: 'BODY' }, preventDefault: () => { keyPrevented = true; } });
    host.flushRaf();
    assert.equal(keyPrevented, true);
    assert.equal(ctrl.getState().activeSceneId, 'sceneHero');

    host.winListeners.keydown[0]({ key: 'ArrowDown', target: { tagName: 'BODY' }, preventDefault: () => {} });
    host.flushRaf();
    assert.equal(ctrl.getState().activeSceneId, 'sceneNovel');

    // Rail tone reflects adaptive Novel scene (light theme -> light rail tone)
    assert.equal(host.rail.getAttribute('data-tone'), 'light');

    // 3. Orientation change (width changes 390 -> 844) re-aligns active scene cleanly
    host.win.scrollTo({ top: 910 }); // slight drift
    host.win.innerWidth = 844;
    host.win.innerHeight = 390;
    host.scenes[1]._top = 390; host.scenes[1].offsetHeight = 390;
    host.winListeners.orientationchange[0]();
    await new Promise((r) => setTimeout(r, 175));
    assert.equal(host.win.scrollY, 390);
    ctrl.destroy();

    // 4. Reduced Motion: deliberate 24px swipe navigates +1 scene instantly with 0 rAF animation loops
    const rmHost = makeMobileTestHost({ width: 390, height: 844, reduced: true });
    let rmRafCalls = 0;
    rmHost.win.requestAnimationFrame = () => { rmRafCalls++; return 1; };
    const rmCtrl = MobileEngine.mountMobileCinema({ doc: rmHost.doc, win: rmHost.win });

    rmHost.mainListeners.touchstart[0](makeTouchEvent([{ clientX: 200, clientY: 600 }]));
    rmHost.mainListeners.touchmove[0](makeTouchEvent([{ clientX: 200, clientY: 576 }]));
    rmHost.mainListeners.touchend[0](makeTouchEvent([]));

    assert.equal(rmCtrl.getState().animating, false);
    assert.equal(rmRafCalls, 0, 'Reduced Motion must navigate without running an rAF animation loop');
    assert.equal(rmHost.win.scrollY, 844);
    assert.equal(rmCtrl.getState().activeSceneId, 'sceneNovel');
    rmCtrl.destroy();

    // 5. UIUX-POLISH01B-S2: Sticky mobile navbar (48px) subtracts sticky navOffset so scenes land flush below bar
    const stickyHost = makeMobileTestHost({ width: 390, height: 844 });
    const stageH = 844 - 48; // 796px below sticky 48px bar
    stickyHost.scenes[0]._top = 48; stickyHost.scenes[0].offsetHeight = stageH;
    stickyHost.scenes[1]._top = 48 + stageH; stickyHost.scenes[1].offsetHeight = stageH;
    stickyHost.scenes[2]._top = 48 + stageH * 2; stickyHost.scenes[2].offsetHeight = stageH;
    stickyHost.doc.documentElement.scrollHeight = 48 + stageH * 6;
    const stickyNav = { offsetHeight: 48, getBoundingClientRect: () => ({ height: 48, top: 0, bottom: 48 }) };
    const origStickyQS = stickyHost.doc.querySelector;
    stickyHost.doc.querySelector = (sel) => (sel === '.main-navbar.kl-navbar' ? stickyNav : origStickyQS(sel));
    stickyHost.win.getComputedStyle = () => ({ position: 'sticky' });

    const stickyCtrl = MobileEngine.mountMobileCinema({ doc: stickyHost.doc, win: stickyHost.win });
    stickyCtrl.navigateToSceneIndex(1);
    stickyHost.flushRaf();
    assert.equal(stickyHost.win.scrollY, stageH, 'Scene 1 must land flush beneath 48px sticky navbar (top 844 - 48 = 796)');
    assert.equal(stickyCtrl.getState().activeSceneId, 'sceneNovel');
    stickyCtrl.destroy();
  });
});
