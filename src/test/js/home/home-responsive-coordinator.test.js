const { describe, test } = require('node:test');
const assert = require('node:assert/strict');

const Coordinator = require('../../../main/resources/static/js/home/home-responsive-coordinator.js');
const VisualRuntime = require('../../../main/resources/static/js/home/home-content-position.js');

function createMockClassList(initial = []) {
  const set = new Set(initial);
  return {
    add: (...cls) => cls.forEach((c) => set.add(c)),
    remove: (...cls) => cls.forEach((c) => set.delete(c)),
    contains: (c) => set.has(c),
    toggle: (c, f) => { const n = typeof f === 'boolean' ? f : !set.has(c); if (n) set.add(c); else set.delete(c); return n; }
  };
}

function createMockElement(tag, id = '', classes = [], attrs = {}) {
  const attrMap = { ...attrs };
  const styles = {};
  const listeners = {};
  const children = [];
  const datasetStore = {};
  const el = {
    tagName: tag.toUpperCase(),
    id,
    classList: createMockClassList(classes),
    get dataset() { return datasetStore; },
    hidden: false,
    parentNode: null,
    children,
    clientWidth: 1440,
    clientHeight: 900,
    offsetWidth: 420,
    offsetHeight: 200,
    style: {
      setProperty: (k, v) => { styles[k] = String(v); },
      getPropertyValue: (k) => styles[k] || '',
      removeProperty: (k) => { delete styles[k]; }
    },
    getAttribute: (k) => (Object.prototype.hasOwnProperty.call(attrMap, k) ? attrMap[k] : null),
    setAttribute: (k, v) => { attrMap[k] = String(v); },
    removeAttribute: (k) => { delete attrMap[k]; },
    hasAttribute: (k) => Object.prototype.hasOwnProperty.call(attrMap, k),
    appendChild(child) {
      child.parentNode = el;
      children.push(child);
      if (el._onAppend) el._onAppend(child);
      return child;
    },
    removeChild(child) {
      const idx = children.indexOf(child);
      if (idx >= 0) children.splice(idx, 1);
      child.parentNode = null;
      return child;
    },
    addEventListener(type, fn) { (listeners[type] = listeners[type] || []).push(fn); },
    removeEventListener(type, fn) {
      if (!listeners[type]) return;
      listeners[type] = listeners[type].filter((f) => f !== fn);
    },
    getBoundingClientRect: () => ({ top: 0, bottom: 900, left: 0, right: 1440, width: 1440, height: 900 }),
    querySelector: () => null,
    querySelectorAll: () => []
  };
  return el;
}

function createMockEnv({ width = 1440, height = 900, finePointer = true, hover = true, hash = '' } = {}) {
  const head = createMockElement('head');
  const htmlEl = createMockElement('html', '', ['kl-home-page']);
  const bodyEl = createMockElement('body', '', ['kl-home-body']);
  const mainEl = createMockElement('main', 'mainContent', ['kl-flow'], {
    'data-script-desktop': '/js/home/home-desktop-fullpage.js',
    'data-script-mobile': '/js/home/home-mobile-cinema.js',
    'data-script-webgl': '/js/home/home-webgl-ink-seam.js'
  });

  const sceneIds = ['sceneHero', 'sceneNovel', 'sceneScreen', 'sceneWiki', 'sceneCommunity', 'sceneFooter'];
  const scenes = sceneIds.map((id, i) => {
    const sc = createMockElement('section', id, ['kl-scene'], { 'data-scene-id': id });
    sc.getBoundingClientRect = () => ({ top: i * height, bottom: (i + 1) * height, width, height });
    return sc;
  });

  const winListeners = {};
  const doc = {
    documentElement: htmlEl,
    head,
    body: bodyEl,
    createElement: (tag) => createMockElement(tag),
    getElementById: (id) => {
      if (id === 'mainContent') return mainEl;
      return scenes.find((s) => s.id === id) || null;
    },
    querySelector: (sel) => {
      const m = sel.match(/^script\[src="([^"]+)"\]$/);
      if (m) return head.children.find((c) => c.tagName === 'SCRIPT' && c.src === m[1]) || null;
      return null;
    },
    querySelectorAll: (sel) => (sel.includes('.kl-scene') ? scenes : [])
  };

  let curWidth = width;
  let curHeight = height;
  let curFine = finePointer;
  let curHover = hover;

  const win = {
    get innerWidth() { return curWidth; },
    set innerWidth(v) { curWidth = v; },
    get innerHeight() { return curHeight; },
    set innerHeight(v) { curHeight = v; },
    location: { hash },
    KiemLaiHomeVisualRuntime: VisualRuntime,
    matchMedia: (q) => {
      const isDesk = curWidth >= 900 && curFine && curHover;
      let matches = false;
      if (q === Coordinator.DESKTOP_ELIGIBLE_QUERY) matches = isDesk;
      else if (q === '(min-width: 900px)') matches = curWidth >= 900;
      else if (q === '(pointer: fine)') matches = curFine;
      else if (q === '(hover: hover)') matches = curHover;
      return { matches, addEventListener: () => {}, removeEventListener: () => {} };
    },
    addEventListener: (type, fn) => { (winListeners[type] = winListeners[type] || []).push(fn); },
    removeEventListener: () => {},
    dispatchEvent: () => {},
    setEligibility(w, h, fine, hov) { curWidth = w; curHeight = h; curFine = fine; curHover = hov; }
  };

  return { doc, win, head, htmlEl, scenes, mainEl };
}

describe('HomeResponsiveCoordinator — Risk A, Risk B, Exclusivity & Tablet Decoupling', () => {
  test('Risk A: removes failed <script> node, evicts cache, retries boundedly, and recovers when retry registers engine', async () => {
    const { doc, win, head } = createMockEnv({ width: 1440, finePointer: true, hover: true });
    let attempts = 0;

    head._onAppend = (scriptNode) => {
      attempts++;
      queueMicrotask(() => {
        if (attempts === 1) {
          scriptNode.onerror();
        } else {
          win.KiemLaiDesktopFullpage = {
            mountDesktopFullpage: (o) => ({ mode: 'desktop', getActiveSceneId: () => o.initialSceneId, destroy: () => {} })
          };
          scriptNode.onload();
        }
      });
    };

    const coord = Coordinator.mount({ doc, win });
    await coord.bootPromise;

    assert.equal(attempts, 2);
    assert.equal(head.children.filter((c) => c.src === '/js/home/home-desktop-fullpage.js').length, 1);
    assert.equal(head.children[0].dataset.klLoaded, 'true');
    assert.equal(coord.getState().activeMode, 'desktop');
    assert.equal(coord.getState().activeControllers, 1);
    coord.destroy();
  });

  test('Risk A: unrecoverable desktop script failure NEVER mounts Mobile engine in Desktop mode and restores static visibility', async () => {
    const { doc, win, head, htmlEl, scenes } = createMockEnv({ width: 1440, finePointer: true, hover: true });
    let mobileMounted = false;
    win.KiemLaiMobileCinema = {
      mountMobileCinema: () => { mobileMounted = true; return { mode: 'mobile', destroy: () => {} }; }
    };
    scenes[1].classList.add('is-waiting');

    head._onAppend = (scriptNode) => {
      queueMicrotask(() => scriptNode.onerror());
    };

    const coord = Coordinator.mount({ doc, win });
    await coord.bootPromise;

    assert.equal(mobileMounted, false, 'Must NEVER mount Mobile engine when Desktop load fails');
    assert.equal(head.children.length, 0, 'Failed <script> nodes must be removed from DOM');
    assert.equal(htmlEl.classList.contains('kl-js-enhanced'), false, 'Must strip kl-js-enhanced on unrecoverable failure');
    assert.equal(htmlEl.getAttribute('data-home-mode'), null);
    assert.equal(scenes[1].classList.contains('is-waiting'), false, 'All scenes must remain visible');
    assert.equal(coord.getState().activeControllers, 0);
    coord.destroy();
  });

  test('Risk B: overlapping rapid desktop -> mobile -> desktop switches preserve active scene and fence stale async completions', async () => {
    const { doc, win, head, scenes } = createMockEnv({ width: 1440, height: 900, finePointer: true, hover: true });
    let deskMounts = [];
    let mobMounts = [];
    let deskDestroys = 0;

    // Make sceneWiki the currently visible scene
    scenes.forEach((sc) => {
      sc.getBoundingClientRect = () => (sc.id === 'sceneWiki'
        ? { top: 0, bottom: 900, width: 1440, height: 900 }
        : { top: -2000, bottom: -1100, width: 1440, height: 900 });
    });

    win.KiemLaiDesktopFullpage = {
      mountDesktopFullpage: (o) => {
        deskMounts.push(o.initialSceneId);
        return { mode: 'desktop', getActiveSceneId: () => 'sceneWiki', destroy: () => { deskDestroys++; } };
      }
    };

    // Hold mobile script resolution so we can switch back to desktop mid-flight
    let resolveMobileScript;
    head._onAppend = (scriptNode) => {
      if (scriptNode.src.includes('home-mobile-cinema.js')) {
        resolveMobileScript = () => {
          win.KiemLaiMobileCinema = {
            mountMobileCinema: (o) => {
              mobMounts.push(o.initialSceneId);
              return { mode: 'mobile', getActiveSceneId: () => o.initialSceneId, destroy: () => {} };
            }
          };
          scriptNode.onload();
        };
      }
    };

    const coord = Coordinator.mount({ doc, win, initialSceneId: 'sceneWiki' });
    await coord.bootPromise;
    assert.deepEqual(deskMounts, ['sceneWiki']);

    // Rapid switch 1: desktop -> mobile (async load in flight, desktop controller destroyed)
    win.setEligibility(390, 844, false, false);
    const pMobile = coord.activateMode('mobile', true);
    assert.equal(deskDestroys, 1);

    // Rapid switch 2 BEFORE mobile script resolves: mobile -> desktop
    win.setEligibility(1440, 900, true, true);
    const pDesktopBack = coord.activateMode('desktop', true);
    await pDesktopBack;

    // Now stale mobile script finishes loading late
    resolveMobileScript();
    await pMobile;

    assert.deepEqual(mobMounts, [], 'Stale mobile async completion must be fenced off');
    assert.deepEqual(deskMounts, ['sceneWiki', 'sceneWiki'], 'Active scene must stay sceneWiki, never reset to sceneHero');
    assert.equal(coord.getState().activeMode, 'desktop');
    assert.equal(coord.getState().activeControllers, 1);
    coord.destroy();
  });

  test('Decouples layout tier from pointer eligibility: 1024px coarse-pointer tablet gets desktop layout + mobile touch engine', async () => {
    const { doc, win, htmlEl } = createMockEnv({ width: 1024, height: 768, finePointer: false, hover: false });
    win.KiemLaiMobileCinema = {
      mountMobileCinema: (o) => ({ mode: 'mobile', getActiveSceneId: () => o.initialSceneId, destroy: () => {} })
    };

    const coord = Coordinator.mount({ doc, win });
    await coord.bootPromise;

    assert.equal(coord.getState().activeMode, 'mobile');
    assert.equal(coord.getState().layoutTier, 'desktop');
    assert.equal(htmlEl.getAttribute('data-home-mode'), 'mobile');
    assert.equal(htmlEl.getAttribute('data-home-layout'), 'desktop');
    coord.destroy();
  });

  test('Respects initial validated location.hash scene on boot', async () => {
    const { doc, win } = createMockEnv({ width: 1440, finePointer: true, hover: true, hash: '#sceneCommunity' });
    let capturedInitial = null;
    win.KiemLaiDesktopFullpage = {
      mountDesktopFullpage: (o) => {
        capturedInitial = o.initialSceneId;
        return { mode: 'desktop', getActiveSceneId: () => o.initialSceneId, destroy: () => {} };
      }
    };

    const coord = Coordinator.mount({ doc, win });
    await coord.bootPromise;

    assert.equal(capturedInitial, 'sceneCommunity');
    coord.destroy();
  });
});
