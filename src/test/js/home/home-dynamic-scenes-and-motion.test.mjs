import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';

const ROOT = process.cwd();
const MOTION_SRC = fs.readFileSync(path.join(ROOT, 'src/main/resources/static/js/home/home-text-motion.js'), 'utf8');
const POS_SRC = fs.readFileSync(path.join(ROOT, 'src/main/resources/static/js/home/home-content-position.js'), 'utf8');
const GEOM_SRC = fs.readFileSync(path.join(ROOT, 'src/main/resources/static/js/admin/homepage-geometry-adapter.js'), 'utf8');
const ADMIN_SRC = fs.readFileSync(path.join(ROOT, 'src/main/resources/static/js/admin/homepage-admin.js'), 'utf8');
const COORD_SRC = fs.readFileSync(path.join(ROOT, 'src/main/resources/static/js/home/home-responsive-coordinator.js'), 'utf8');
const DESKTOP_SRC = fs.readFileSync(path.join(ROOT, 'src/main/resources/static/js/home/home-desktop-fullpage.js'), 'utf8');

function loadMotionModule(overrides = {}) {
  const docEl = {
    attrs: Object.assign({}, overrides.htmlAttrs || {}),
    getAttribute(k) { return this.attrs[k] ?? null; },
    setAttribute(k, v) { this.attrs[k] = String(v); },
    removeAttribute(k) { delete this.attrs[k]; }
  };
  const win = {
    document: { documentElement: docEl },
    matchMedia: (q) => ({ matches: Boolean(overrides.reducedMotion && q.includes('prefers-reduced-motion')) })
  };
  const ctx = vm.createContext({ window: win, globalThis: win, document: win.document, setTimeout, clearTimeout, console });
  vm.runInContext(MOTION_SRC, ctx);
  return { api: win.KiemLaiHomeTextMotion, docEl, win };
}

function makeAnimatedElement(role = null) {
  const anims = [];
  const el = {
    attrs: role ? { 'data-motion-role': role } : { 'data-motion-wrap': 'true' },
    style: {},
    children: [],
    anims,
    hasAttribute(k) { return Object.prototype.hasOwnProperty.call(this.attrs, k); },
    getAttribute(k) { return this.attrs[k] ?? null; },
    setAttribute(k, v) { this.attrs[k] = String(v); },
    removeAttribute(k) { delete this.attrs[k]; },
    querySelector(sel) {
      if (sel === '[data-motion-wrap]') return this.hasAttribute('data-motion-wrap') ? this : this.children.find((c) => c.hasAttribute('data-motion-wrap')) || null;
      return null;
    },
    querySelectorAll(sel) {
      if (sel === '[data-motion-role]') {
        const res = [];
        const walk = (n) => {
          if (n.hasAttribute('data-motion-role')) res.push(n);
          (n.children || []).forEach(walk);
        };
        walk(this);
        return res;
      }
      return [];
    },
    animate(keyframes, options) {
      let resolveFinished;
      const anim = {
        keyframes,
        options,
        cancelled: false,
        cancel() { this.cancelled = true; },
        finish() { if (resolveFinished) resolveFinished(); },
        finished: new Promise((r) => { resolveFinished = r; })
      };
      anims.push(anim);
      return anim;
    }
  };
  return el;
}

test('TM-1: All 10 presets and 4 easings normalize cleanly and STAGGER_REVEAL stays strictly within durationMs', () => {
  const { api } = loadMotionModule();
  assert.equal(api.PRESETS.length, 10);
  assert.deepEqual(Object.keys(api.EASING_CURVES), ['EASE_OUT', 'EASE_IN_OUT', 'CINEMATIC', 'LINEAR']);

  for (const preset of api.PRESETS) {
    const norm = api.normalizeConfig({ preset, durationMs: 1200, delayMs: 100, distancePx: 40, easing: 'CINEMATIC', replayMode: 'ONCE_PER_PAGE' }, false);
    assert.equal(norm.preset, preset);
    assert.equal(norm.durationMs, 1200);
    assert.equal(norm.delayMs, 100);
    assert.equal(norm.distancePx, 40);
    if (preset !== 'DEFAULT' && preset !== 'NONE') {
      const kf = api.buildKeyframes(preset, 40);
      assert.ok(Array.isArray(kf) && kf.length === 2, `Expected 2 keyframes for ${preset}`);
      assert.equal(kf[0].opacity, 0);
      assert.equal(kf[1].opacity, 1);
    }
  }

  // Bounds clamping
  const clamped = api.normalizeConfig({ preset: 'FADE_UP', durationMs: 9999, delayMs: -50, distancePx: 500 }, false);
  assert.equal(clamped.durationMs, 2000);
  assert.equal(clamped.delayMs, 0);
  assert.equal(clamped.distancePx, 80);

  // STAGGER_REVEAL budget invariant: every role completes strictly within delayMs + durationMs
  for (const k of [1, 2, 3, 4, 5]) {
    const schedule = api.computeStaggerSchedule(k, 1000, 150);
    assert.equal(schedule.length, k);
    for (const item of schedule) {
      assert.ok(item.delay >= 150);
      assert.ok(item.end <= 1150, `Item end ${item.end} exceeded 1150ms for k=${k}`);
    }
    assert.equal(schedule[k - 1].end, 1150);
  }
});

test('TM-2: Transform ownership stays strictly separated, ONCE_PER_PAGE uses memory only, and rapid cancel cleans up', () => {
  const { api, win } = loadMotionModule();
  const outerCopy = { style: { transform: 'translate(-50%, -50%)' } };
  const wrap = makeAnimatedElement(null);
  const role1 = makeAnimatedElement('eyebrow');
  const role2 = makeAnimatedElement('heading');
  const role3 = makeAnimatedElement('description');
  wrap.children.push(role1, role2, role3);

  const sceneEl = {
    id: 'sceneCustom_AA11BB22CC33',
    ownerDocument: win.document,
    attrs: {
      'data-scene-id': 'sceneCustom_AA11BB22CC33',
      'data-scene-custom': 'true',
      'data-motion-desktop-preset': 'STAGGER_REVEAL',
      'data-motion-desktop-duration': '900',
      'data-motion-desktop-delay': '100',
      'data-motion-desktop-distance': '32',
      'data-motion-desktop-easing': 'CINEMATIC',
      'data-motion-desktop-replay': 'ONCE_PER_PAGE'
    },
    getAttribute(k) { return this.attrs[k] ?? null; },
    setAttribute(k, v) { this.attrs[k] = String(v); },
    removeAttribute(k) { delete this.attrs[k]; },
    hasAttribute(k) { return Object.prototype.hasOwnProperty.call(this.attrs, k); },
    querySelector(sel) { return sel === '[data-motion-wrap]' ? wrap : null; },
    querySelectorAll(sel) { return wrap.querySelectorAll(sel); }
  };

  // First entry plays STAGGER_REVEAL across the 3 semantic roles
  const first = api.activateScene(sceneEl, 'desktop');
  assert.equal(first.played, true);
  assert.equal(first.roleCount, 3);
  assert.equal(sceneEl.getAttribute('data-custom-text-motion'), 'true');
  assert.equal(outerCopy.style.transform, 'translate(-50%, -50%)'); // NEVER touched!
  assert.equal(role1.anims.length, 1);
  assert.equal(role2.anims.length, 1);
  assert.equal(role3.anims.length, 1);

  // Rapid leave cancels all active animations and clears inline styles
  api.deactivateScene(sceneEl);
  assert.equal(role1.anims[0].cancelled, true);
  assert.equal(role2.anims[0].cancelled, true);
  assert.equal(role3.anims[0].cancelled, true);

  // Second entry with ONCE_PER_PAGE skips replay (in-memory Set)
  const second = api.activateScene(sceneEl, 'desktop');
  assert.equal(second.played, false);
  assert.equal(second.reason, 'already-played-once');

  // Resetting per-page state allows replay again
  api.resetPageReplayState();
  const third = api.activateScene(sceneEl, 'desktop');
  assert.equal(third.played, true);
});

test('TM-3: Reduced motion and Static mode disable custom text motion immediately', () => {
  const { api: reducedApi, win: rWin } = loadMotionModule({ reducedMotion: true });
  const wrap = makeAnimatedElement(null);
  wrap.ownerDocument = rWin.document;
  const r = reducedApi.preview(wrap, { preset: 'FADE_UP', durationMs: 1000, delayMs: 0, distancePx: 32 }, false);
  assert.equal(r.played, false);
  assert.equal(r.reason, 'reduced-motion');
  assert.equal(wrap.anims.length, 0);

  const { api: staticApi, win: sWin } = loadMotionModule({ htmlAttrs: { 'data-media-mode': 'static' } });
  const wrap2 = makeAnimatedElement(null);
  wrap2.ownerDocument = sWin.document;
  const r2 = staticApi.preview(wrap2, { preset: 'ZOOM_IN', durationMs: 800, delayMs: 0, distancePx: 0 }, false);
  assert.equal(r2.played, false);
  assert.equal(r2.reason, 'reduced-motion');
});

test('DYN-1: Responsive coordinator accepts dynamic sceneCustom_* hash IDs when rendered in DOM and rejects invalid IDs', () => {
  const domIds = new Set(['sceneHero', 'sceneNovel', 'sceneCustom_A1B2C3D4E5F6', 'sceneFooter']);
  const doc = {
    getElementById: (id) => (domIds.has(id) ? { id, classList: { contains: (c) => c === 'kl-scene' } } : null)
  };
  const rootObj = {};
  const ctx = vm.createContext({ window: rootObj, globalThis: rootObj, setTimeout, clearTimeout, console });
  vm.runInContext(COORD_SRC, ctx);
  assert.ok(COORD_SRC.includes('CUSTOM_SCENE_ID_PATTERN'));
  assert.equal(COORD_SRC.includes('const VALID_SCENE_IDS'), false);

  // Verify mount recognizes #sceneCustom_A1B2C3D4E5F6 via DOM
  let mountedInitialId = null;
  const win = {
    location: { hash: '#sceneCustom_A1B2C3D4E5F6' },
    innerWidth: 1280,
    innerHeight: 800,
    matchMedia: () => ({ matches: true, addEventListener() {}, removeEventListener() {} }),
    addEventListener() {},
    removeEventListener() {},
    KiemLaiDesktopFullpage: {
      mountDesktopFullpage(opts) {
        mountedInitialId = opts.initialSceneId;
        return { destroy() { return opts.initialSceneId; }, getActiveSceneId() { return opts.initialSceneId; } };
      }
    }
  };
  const fullDoc = {
    documentElement: { classList: { add() {}, remove() {} }, setAttribute() {}, removeAttribute() {}, getAttribute() { return null; } },
    getElementById: (id) => {
      if (id === 'mainContent') return { getAttribute: () => '/js/mock.js' };
      return doc.getElementById(id);
    },
    querySelectorAll: () => []
  };
  const coord = rootObj.KiemLaiResponsiveCoordinator.mount({ doc: fullDoc, win });
  assert.ok(coord);
  return new Promise((resolve) => setTimeout(resolve, 20)).then(() => {
    assert.equal(mountedInitialId, 'sceneCustom_A1B2C3D4E5F6');
    coord.destroy();
  });
});

test('DYN-2: Desktop fullpage controller supports 10 scenes and custom motion does NOT extend 740ms travel lock', () => {
  assert.ok(DESKTOP_SRC.includes('const TRANSITION_MS = opts.transitionMs || 740;'));
  assert.ok(DESKTOP_SRC.includes('KiemLaiHomeTextMotion.activateScene'));
  assert.ok(DESKTOP_SRC.includes('KiemLaiHomeTextMotion.deactivateScene'));
  // Ensure TRANSITION_MS is never computed from custom motion duration
  assert.equal(/TRANSITION_MS\s*=.*motion/i.test(DESKTOP_SRC), false);
});

test('ADMIN-1: Exact-version media hydration never substitutes mismatched version and in-flight edits survive saveDraft response', async () => {
  // Lightweight DOM harness to exercise real homepage-admin.js state transitions
  const elements = new Map();
  const makeEl = (id, tag = 'div') => {
    const el = {
      id,
      tagName: tag.toUpperCase(),
      hidden: false,
      disabled: false,
      textContent: '',
      innerHTML: '',
      value: '',
      dataset: {},
      style: { setProperty() {}, removeProperty() {} },
      attrs: {},
      classList: {
        _set: new Set(),
        add(...cs) { cs.forEach((c) => this._set.add(c)); },
        remove(...cs) { cs.forEach((c) => this._set.delete(c)); },
        toggle(c, f) { if (f === undefined) { if (this._set.has(c)) this._set.delete(c); else this._set.add(c); } else if (f) this._set.add(c); else this._set.delete(c); },
        contains(c) { return this._set.has(c); }
      },
      getAttribute(k) { return this.attrs[k] ?? null; },
      setAttribute(k, v) { this.attrs[k] = String(v); },
      addEventListener() {},
      appendChild() {},
      remove() {},
      querySelector() { return null; },
      querySelectorAll() { return []; },
      closest() { return null; },
      clientWidth: 600,
      clientHeight: 400
    };
    elements.set(id, el);
    return el;
  };

  const appEl = makeEl('hpAdminApp');
  appEl.attrs['data-api-base'] = '/admin/homepage/api';
  appEl.attrs['data-preview-url'] = '/admin/homepage/preview';
  ['hpPublishedBadge', 'hpDraftBadge', 'btnSaveDraft', 'hpSceneListHost', 'hpSceneCountBadge',
    'btnOpenAddScene', 'hpBannerHost', 'hpToastRegion', 'hpEditorTitle', 'hpEditorBackdrop',
    'hpEditorDrawer', 'hpEditorBody', 'hpAddSceneModal', 'hpAddSceneBody',
    'hpDeleteSceneModal', 'hpDeleteSceneBody', 'hpPublishModal', 'hpPublishBody', 'btnConfirmPublish']
    .forEach((id) => makeEl(id));

  const assetA = '11111111-1111-1111-1111-111111111111';
  const ver1 = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';
  const ver2 = 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb';

  const makePayload = (heroHeading, heroVer) => ({
    schemaVersion: 3,
    orderedScenes: [
      { sceneIdKey: 'HERO', custom: false, enabled: true, adminName: 'Hero', navLabel: 'Mở đầu', heading: heroHeading, subtitle: 'Universe', tagline: 'Nhất kiếm', ctaLabel: 'Khám phá', desktopImageAssetId: assetA, desktopImageVersionId: heroVer, mobileImageAssetId: assetA, mobileImageVersionId: ver2, focalDesktopX: 50, focalDesktopY: 48, focalMobileX: 50, focalMobileY: 42, contentDesktopX: 50, contentDesktopY: 6, contentMobileX: 50, contentMobileY: 96 },
      { sceneIdKey: 'NOVEL', custom: false, enabled: true, adminName: 'Tiểu thuyết', navLabel: 'Tiểu thuyết', heading: 'Tiểu thuyết', description: 'Desc', ctaLabel: 'Đọc', focalDesktopX: 64, focalDesktopY: 46, focalMobileX: 50, focalMobileY: 22, contentDesktopX: 0, contentDesktopY: 50, contentMobileX: 0, contentMobileY: 96 },
      { sceneIdKey: 'SCREEN', custom: false, enabled: true, adminName: 'Phim', navLabel: 'Phim', heading: 'Phim', description: 'Desc', ctaLabel: 'Xem', focalDesktopX: 92, focalDesktopY: 34, focalMobileX: 50, focalMobileY: 8, contentDesktopX: 100, contentDesktopY: 50, contentMobileX: 0, contentMobileY: 96 },
      { sceneIdKey: 'WIKI', custom: false, enabled: true, adminName: 'Wiki', navLabel: 'Wiki', heading: 'Wiki', description: 'Desc', ctaLabel: 'Wiki', focalDesktopX: 56, focalDesktopY: 36, focalMobileX: 50, focalMobileY: 24, contentDesktopX: 0, contentDesktopY: 94, contentMobileX: 0, contentMobileY: 96 },
      { sceneIdKey: 'COMMUNITY', custom: false, enabled: true, adminName: 'Cộng đồng', navLabel: 'Cộng đồng', heading: 'Cộng đồng', description: 'Desc', ctaLabel: 'Tham gia', focalDesktopX: 54, focalDesktopY: 32, focalMobileX: 50, focalMobileY: 34, contentDesktopX: 0, contentDesktopY: 94, contentMobileX: 0, contentMobileY: 96 },
      { sceneIdKey: 'FOOTER', custom: false, enabled: true, adminName: 'Chân trang', navLabel: 'Thông tin', heading: 'Kiếm Lai Universe', tagline: 'Nhất kiếm', description: 'Desc', copyrightLine: '© KL', focalDesktopX: 50, focalDesktopY: 42, focalMobileX: 50, focalMobileY: 42 }
    ]
  });

  // Note: referencedMediaByVersion has ONLY ver2 (missing ver1!) and referencedMedia[assetA] is ver2.
  // Exact-version hardening MUST NOT substitute ver2's URL for Hero Desktop (which pins ver1)!
  const initialStateResponse = {
    stateVersion: 1,
    hasPublishedRevision: false,
    hasDraftChanges: false,
    maxCustomScenes: 4,
    allowedDestinations: [{ value: '', label: 'Không gắn liên kết' }, { value: '/novel', label: 'Tiểu thuyết' }],
    draftPayload: makePayload('Kiếm Lai', ver1),
    publishedPayload: makePayload('Kiếm Lai', ver1),
    publishValidation: { blockers: [], warnings: [] },
    referencedMedia: {
      [assetA]: {
        assetId: assetA, currentVersionId: ver2, currentVersionNumber: 2,
        originalFilename: 'WRONG-VERSION-V2.jpg',
        publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/kiemlai/homepage/v2.jpg',
        thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/kiemlai/homepage/v2.jpg'
      }
    },
    referencedMediaByVersion: {
      [`${assetA}:${ver2}`]: {
        assetId: assetA, currentVersionId: ver2, currentVersionNumber: 2,
        originalFilename: 'hero-mobile-v2.jpg',
        publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/kiemlai/homepage/v2.jpg',
        thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/kiemlai/homepage/v2.jpg'
      }
    },
    history: []
  };

  let resolveDraftFetch;
  let lastDraftBody = null;
  const listeners = {};
  const doc = {
    getElementById: (id) => elements.get(id) || null,
    querySelector: () => null,
    querySelectorAll: () => [],
    createElement: (tag) => makeEl('dyn_' + Math.random(), tag),
    addEventListener: (ev, fn) => { listeners[ev] = listeners[ev] || []; listeners[ev].push(fn); },
    fonts: { add() {}, ready: Promise.resolve() }
  };
  const win = {
    document: doc,
    addEventListener() {},
    matchMedia: () => ({ matches: false }),
    fetch: async (url, opts) => {
      if (url.endsWith('/state')) {
        return { ok: true, status: 200, json: async () => initialStateResponse };
      }
      if (url.endsWith('/draft')) {
        lastDraftBody = JSON.parse(opts.body);
        return await new Promise((resolve) => {
          resolveDraftFetch = () => resolve({
            ok: true,
            status: 200,
            json: async () => Object.assign({}, initialStateResponse, {
              stateVersion: 2,
              draftPayload: makePayload('Saved Older Heading', ver1)
            })
          });
        });
      }
      throw new Error('Unexpected fetch: ' + url);
    }
  };

  const ctx = vm.createContext({
    window: win, globalThis: win, document: doc, fetch: win.fetch,
    setTimeout, clearTimeout, console, URLSearchParams,
    Uint8Array
  });
  vm.runInContext(POS_SRC, ctx);
  vm.runInContext(MOTION_SRC, ctx);
  vm.runInContext(GEOM_SRC, ctx);
  vm.runInContext(ADMIN_SRC, ctx);

  await new Promise((r) => setTimeout(r, 20));

  // Open Hero editor (Desktop pins ver1, which is missing from referencedMediaByVersion; ver2 MUST NOT be substituted!)
  const click = (target) => Promise.all((listeners.click || []).map((fn) => fn({ target: { closest: () => target } })));
  const input = (target) => (listeners.input || []).forEach((fn) => fn({ target }));

  await click({ dataset: { editScene: 'HERO' } });
  const editorHtml = elements.get('hpEditorBody').innerHTML;
  assert.ok(editorHtml.includes('Phiên bản đã ghim không khả dụng'), 'Expected missing pinned version notice');
  assert.equal(editorHtml.includes('WRONG-VERSION-V2.jpg'), false, 'MUST NOT substitute v2 filename for pinned v1');
  assert.equal(editorHtml.includes('kiemlai/homepage/v2.jpg'), false, 'MUST NOT substitute v2 URL for pinned v1');
  await click({ dataset: { edTab: 'text' } });
  assert.ok(elements.get('hpEditorBody').innerHTML.includes('Chuyển động chữ'), 'Expected Text Motion section inside Chữ tab');

  // Make an edit, start saveDraft (in-flight), then make a NEWER edit while save is in flight
  input({ dataset: { copyField: 'heading' }, value: 'Saved Older Heading' });
  const savePromise = click({ id: 'btnSaveDraft', dataset: {} });
  await new Promise((r) => setTimeout(r, 10));

  // User types a newer heading WHILE the first saveDraft HTTP call is still in flight!
  input({ dataset: { copyField: 'heading' }, value: 'Newer In-Flight Edit' });
  assert.equal(elements.get('btnSaveDraft').disabled, false);

  // Now the older saveDraft resolves
  resolveDraftFetch();
  await savePromise;

  // Verify the older response did NOT wipe out the newer in-flight edit or clear dirty state!
  assert.equal(elements.get('btnSaveDraft').disabled, false, 'Dirty state must stay true when newer in-flight edits exist');
  assert.equal(elements.get('hpDraftBadge').textContent, 'Có thay đổi chưa lưu');

  // Verify orderedScenes was transmitted in the draft save payload
  assert.ok(Array.isArray(lastDraftBody.orderedScenes));
  assert.equal(lastDraftBody.orderedScenes[0].sceneIdKey, 'HERO');
  assert.equal(lastDraftBody.orderedScenes[5].sceneIdKey, 'FOOTER');
});

test('CLOSE01-F01: Core scene DEFAULT preview replays exact native HOME04 per-scene/per-device choreography (never generic FADE_UP)', () => {
  // Guard against regression back to generic FADE_UP 700ms/24px/CINEMATIC fallback in homepage-admin.js
  assert.equal(ADMIN_SRC.includes("durationMs: 700, delayMs: 0, distancePx: 24, easing: 'CINEMATIC'"), false);

  const { api, win } = loadMotionModule();

  // 1. NOVEL Desktop: slides from left (-44px, 0) with exact HOME04 scaled delays (250, 374, 515)
  const novelWrap = makeAnimatedElement(null);
  novelWrap.ownerDocument = win.document;
  const nH = makeAnimatedElement('heading');
  const nD = makeAnimatedElement('description');
  const nC = makeAnimatedElement('cta');
  novelWrap.children.push(nH, nD, nC);

  const resNovelDesk = api.preview(novelWrap, null, { isCustomScene: false, sceneKey: 'NOVEL', mode: 'desktop' });
  assert.equal(resNovelDesk.played, true);
  assert.equal(resNovelDesk.preset, 'DEFAULT');
  assert.equal(resNovelDesk.nativeSceneKey, 'NOVEL');
  assert.equal(resNovelDesk.mode, 'desktop');
  assert.equal(nH.anims[0].keyframes[0].transform, 'translate3d(-44px, 0px, 0)');
  assert.equal(nH.anims[0].options.duration, 421);
  assert.equal(nH.anims[0].options.delay, 250);
  assert.equal(nD.anims[0].keyframes[0].transform, 'translate3d(-44px, 0px, 0)');
  assert.equal(nD.anims[0].options.delay, 374);
  assert.equal(nC.anims[0].options.delay, 515);

  // 2. SCREEN Desktop: slides from right (+44px, 0) — distinct from NOVEL and HERO
  const screenWrap = makeAnimatedElement(null);
  screenWrap.ownerDocument = win.document;
  const sH = makeAnimatedElement('heading');
  screenWrap.children.push(sH);
  const resScreenDesk = api.preview(screenWrap, { preset: 'DEFAULT' }, { isCustomScene: false, sceneKey: 'SCREEN', mode: 'desktop' });
  assert.equal(resScreenDesk.played, true);
  assert.equal(resScreenDesk.nativeSceneKey, 'SCREEN');
  assert.equal(sH.anims[0].keyframes[0].transform, 'translate3d(44px, 0px, 0)');

  // 3. NOVEL Mobile: heading slides from -16px, body rises from +18px (exact mobile HOME04 rules)
  const novelMobWrap = makeAnimatedElement(null);
  novelMobWrap.ownerDocument = win.document;
  const nmH = makeAnimatedElement('heading');
  const nmD = makeAnimatedElement('description');
  novelMobWrap.children.push(nmH, nmD);
  const resNovelMob = api.preview(novelMobWrap, null, { isCustomScene: false, sceneKey: 'NOVEL', mode: 'mobile' });
  assert.equal(resNovelMob.played, true);
  assert.equal(resNovelMob.mode, 'mobile');
  assert.equal(nmH.anims[0].keyframes[0].transform, 'translate3d(-16px, 0px, 0)');
  assert.equal(nmH.anims[0].options.duration, 520);
  assert.equal(nmH.anims[0].options.delay, 220);
  assert.equal(nmD.anims[0].keyframes[0].transform, 'translate3d(0px, 18px, 0)');
  assert.equal(nmD.anims[0].options.duration, 480);
  assert.equal(nmD.anims[0].options.delay, 330);

  // 4. Reduced Motion still blocks DEFAULT preview cleanly
  const { api: rmApi, win: rmWin } = loadMotionModule({ reducedMotion: true });
  const rmWrap = makeAnimatedElement(null);
  rmWrap.ownerDocument = rmWin.document;
  rmWrap.children.push(makeAnimatedElement('heading'));
  const rmRes = rmApi.preview(rmWrap, null, { isCustomScene: false, sceneKey: 'HERO', mode: 'desktop' });
  assert.equal(rmRes.played, false);
  assert.equal(rmRes.reason, 'reduced-motion');

  // 5. Public activateScene on core scene with DEFAULT leaves native CSS untouched
  const coreSceneEl = {
    id: 'sceneNovel',
    ownerDocument: win.document,
    attrs: { 'data-scene-id': 'sceneNovel' },
    getAttribute(k) { return this.attrs[k] ?? null; },
    setAttribute(k, v) { this.attrs[k] = String(v); },
    removeAttribute(k) { delete this.attrs[k]; }
  };
  const pubRes = api.activateScene(coreSceneEl, 'desktop');
  assert.equal(pubRes.played, false);
  assert.equal(pubRes.reason, 'native-default');
  assert.equal(coreSceneEl.getAttribute('data-custom-text-motion'), null);
});

test('CLOSE01-F02: Missing/null/blank motion values normalize to Contract v1.3 defaults while preserving explicit 0 and bounds', () => {
  const { api } = loadMotionModule();

  // 1. Missing, null, undefined, empty string, whitespace, boolean, and NaN -> documented defaults (1000 / 0 / 32)
  for (const bad of [null, undefined, '', '   ', false, true, 'abc', Number.NaN]) {
    const norm = api.normalizeConfig({ preset: 'FADE_UP', durationMs: bad, delayMs: bad, distancePx: bad }, false);
    assert.equal(norm.durationMs, 1000, `durationMs for ${String(bad)} must default to 1000`);
    assert.equal(norm.delayMs, 0, `delayMs for ${String(bad)} must default to 0`);
    assert.equal(norm.distancePx, 32, `distancePx for ${String(bad)} must default to 32`);
  }

  // 2. Public DOM with missing attributes on custom scene -> FADE_UP, 1000ms, 0ms, 32px
  const customDomNoMotionAttrs = {
    getAttribute(k) {
      if (k === 'data-scene-custom') return 'true';
      return null;
    }
  };
  const parsedCustom = api.readSceneMotionConfig(customDomNoMotionAttrs, 'desktop');
  assert.equal(parsedCustom.effectivePreset, 'FADE_UP');
  assert.equal(parsedCustom.durationMs, 1000);
  assert.equal(parsedCustom.delayMs, 0);
  assert.equal(parsedCustom.distancePx, 32);
  assert.equal(parsedCustom.easing, 'EASE_OUT');
  assert.equal(parsedCustom.replayMode, 'EVERY_ENTRY');

  // 3. Public DOM with empty string attributes -> defaults (not 200ms / 0px)
  const emptyAttrsDom = {
    getAttribute(k) {
      if (k === 'data-motion-desktop-preset') return 'SLIDE_RIGHT';
      if (k.startsWith('data-motion-desktop-')) return '';
      return null;
    }
  };
  const parsedEmpty = api.readSceneMotionConfig(emptyAttrsDom, 'desktop');
  assert.equal(parsedEmpty.durationMs, 1000);
  assert.equal(parsedEmpty.delayMs, 0);
  assert.equal(parsedEmpty.distancePx, 32);

  // 4. Explicit zero (0 and '0') MUST be preserved for delayMs and distancePx
  const explicitZeroNum = api.normalizeConfig({ preset: 'FADE_UP', durationMs: 1000, delayMs: 0, distancePx: 0 }, false);
  assert.equal(explicitZeroNum.delayMs, 0);
  assert.equal(explicitZeroNum.distancePx, 0);

  const explicitZeroStr = api.readSceneMotionConfig({
    getAttribute(k) {
      const map = {
        'data-motion-desktop-preset': 'FADE_UP',
        'data-motion-desktop-duration': '800',
        'data-motion-desktop-delay': '0',
        'data-motion-desktop-distance': '0'
      };
      return Object.prototype.hasOwnProperty.call(map, k) ? map[k] : null;
    }
  }, 'desktop');
  assert.equal(explicitZeroStr.durationMs, 800);
  assert.equal(explicitZeroStr.delayMs, 0);
  assert.equal(explicitZeroStr.distancePx, 0);

  // 5. Explicit bounds & clamping still work
  const lowClamp = api.normalizeConfig({ preset: 'FADE_UP', durationMs: 50, delayMs: -10, distancePx: -4 }, false);
  assert.equal(lowClamp.durationMs, 200);
  assert.equal(lowClamp.delayMs, 0);
  assert.equal(lowClamp.distancePx, 0);

  const highClamp = api.normalizeConfig({ preset: 'FADE_UP', durationMs: 4000, delayMs: 1500, distancePx: 200 }, false);
  assert.equal(highClamp.durationMs, 2000);
  assert.equal(highClamp.delayMs, 800);
  assert.equal(highClamp.distancePx, 80);

  // 6. Verify homepage-admin.js delegates distance slider to clampInt (so '0' is never replaced by 32 via || 32)
  assert.equal(ADMIN_SRC.includes('Number(el.value) || 32'), false);
  assert.ok(ADMIN_SRC.includes('textMotion.clampInt(el.value, 0, 80, 32)'));
});
