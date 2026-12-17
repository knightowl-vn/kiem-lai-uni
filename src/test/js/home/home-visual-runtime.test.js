const { describe, test } = require('node:test');
const assert = require('node:assert/strict');

const VisualRuntime = require('../../../main/resources/static/js/home/home-content-position.js');

function createMockScene(sceneId, width, height, groupW, groupH, attrs = {}, cueBottomGap = 86, previewScale = 1) {
  const attrMap = { 'data-scene-id': sceneId, ...attrs };
  const styles = {};
  const classes = new Set(['kl-scene']);
  const group = {
    offsetWidth: groupW,
    offsetHeight: groupH,
    getBoundingClientRect: () => ({ width: groupW * previewScale, height: groupH * previewScale })
  };
  const cueWrap = sceneId === 'sceneHero' ? {
    getBoundingClientRect: () => ({
      top: (height - cueBottomGap) * previewScale,
      bottom: (height - 46) * previewScale,
      height: Math.max(36, cueBottomGap - 46) * previewScale
    })
  } : null;

  return {
    id: sceneId,
    clientWidth: width,
    clientHeight: height,
    classList: {
      add: (...c) => c.forEach((x) => classes.add(x)),
      remove: (...c) => c.forEach((x) => classes.delete(x)),
      contains: (c) => classes.has(c)
    },
    style: {
      setProperty: (k, v) => { styles[k] = String(v); },
      getPropertyValue: (k) => styles[k] || '',
      removeProperty: (k) => { delete styles[k]; }
    },
    getAttribute: (k) => (k in attrMap ? attrMap[k] : null),
    setAttribute: (k, v) => { attrMap[k] = String(v); },
    removeAttribute: (k) => { delete attrMap[k]; },
    getBoundingClientRect: () => ({
      top: 0,
      bottom: height * previewScale,
      left: 0,
      right: width * previewScale,
      width: width * previewScale,
      height: height * previewScale
    }),
    querySelector: (sel) => {
      if (sel === '.kl-hero-brand' && sceneId === 'sceneHero') return group;
      if (sel === '.kl-scene__copy' && sceneId !== 'sceneHero') return group;
      if (sel === '.kl-hero-cue-wrap') return cueWrap;
      return null;
    },
    _group: group,
    _styles: styles
  };
}

describe('HomeVisualRuntime — Content Positioning, Hero Cue Clearance & Overflow Fallback', () => {
  test('Default fast path: scenes without data-content-pos-* remain CSS-native with zero custom classes/vars', () => {
    const hero = createMockScene('sceneHero', 1440, 840, 520, 180);
    const res = VisualRuntime.applyScenePosition(hero, 'desktop');

    assert.equal(res.active, false);
    assert.equal(hero.classList.contains('kl-scene--custom-pos-desktop'), false);
    assert.equal(hero._styles['--kl-pos-left'], undefined);
  });

  test('PUB-F03: Hero reserves detached scroll-cue clearance so y=100 never collides with Khám phá cue on Desktop 1280x720 or Mobile 390x844', () => {
    // Compact laptop 1280x720 (Hero height = 660px beneath 60px navbar)
    const heroDesk = createMockScene('sceneHero', 1280, 660, 480, 160, {
      'data-content-pos-desktop': '50,100'
    }, 90);
    const rDesk = VisualRuntime.applyScenePosition(heroDesk, 'desktop');
    assert.equal(rDesk.active, true);
    assert.equal(rDesk.fallback, false);
    assert.ok(rDesk.bounds.safeBottom >= 120, 'Desktop Hero must reserve >= 120px cue clearance');
    assert.ok(rDesk.placement.top + 160 <= 660 - 120, 'Positioned Hero brand must stay strictly above detached cue');

    // Mobile 390x844 (Hero height = 788px beneath 56px navbar)
    const heroMob = createMockScene('sceneHero', 390, 788, 260, 170, {
      'data-content-pos-mobile': '50,100'
    }, 68);
    const rMob = VisualRuntime.applyScenePosition(heroMob, 'mobile');
    assert.equal(rMob.active, true);
    assert.equal(rMob.fallback, false);
    assert.ok(rMob.bounds.safeBottom >= 96, 'Mobile Hero must reserve >= 96px cue clearance');
    assert.ok(rMob.placement.top + 170 <= 788 - 96, 'Mobile Hero brand must stay strictly above bottom cue');
  });

  test('PUB-F02: Zero-travel axis preserves saved coordinate and oversized content triggers accessible flow fallback', () => {
    const bounds = VisualRuntime.getSafeBounds(320, 568, 'mobile', { sceneId: 'sceneNovel' });
    // Narrow 320px box fills safeW -> travelX === 0
    const zeroX = VisualRuntime.computeContentPlacement(bounds, bounds.safeW, 200, 80, 50);
    assert.equal(zeroX.zeroTravelX, true);
    assert.equal(zeroX.overflows, false);
    assert.equal(VisualRuntime.computeTrueCenterCoord(bounds, bounds.safeW, 'x', 73), 73, 'Must preserve saved coordinate when travel <= 1');

    // Oversized tall Vietnamese copy + large scale exceeds safeH -> triggers accessible flow fallback
    const narrowNovel = createMockScene('sceneNovel', 320, 420, 288, 460, {
      'data-content-pos-mobile': '50,50'
    });
    const res = VisualRuntime.applyScenePosition(narrowNovel, 'mobile');
    assert.equal(res.fallback, true);
    assert.equal(narrowNovel.classList.contains('kl-scene--pos-overflow-fallback'), true);
    assert.equal(narrowNovel.getAttribute('data-pos-fallback'), 'flow');
  });

  test('PUB-F06: Symmetric Desktop & Mobile effective horizontal insets (including minimum-pixel clearance & notched safe areas)', () => {
    // Desktop percentage-bound viewports (10% >= 118px)
    const d1440 = VisualRuntime.getSafeBounds(1440, 900, 'desktop', { sceneId: 'sceneNovel' });
    assert.equal(d1440.safeLeft, 144);
    assert.equal(d1440.safeRight, 144);
    assert.equal(d1440.safeW, 1152);
    assert.equal(d1440.horizontalSymmetric, true);
    assert.equal(d1440.geometryVersion, 'symmetric-d10-m5-v12');

    const d1280 = VisualRuntime.getSafeBounds(1280, 720, 'desktop', { sceneId: 'sceneNovel' });
    assert.equal(d1280.safeLeft, 128);
    assert.equal(d1280.safeRight, 128);
    assert.equal(d1280.safeW, 1024);

    // Desktop minimum-pixel-bound viewports (10% < 118px -> 118px applied symmetrically to BOTH sides)
    const d1024 = VisualRuntime.getSafeBounds(1024, 768, 'desktop', { sceneId: 'sceneNovel' });
    assert.equal(d1024.safeLeft, 118);
    assert.equal(d1024.safeRight, 118);
    assert.equal(d1024.safeW, 788);

    const d900 = VisualRuntime.getSafeBounds(900, 720, 'desktop', { sceneId: 'sceneHero' });
    assert.equal(d900.safeLeft, 118);
    assert.equal(d900.safeRight, 118);
    assert.equal(d900.safeW, 664);

    // Mobile viewports (5% or 16px + max(safeAreaLeft, safeAreaRight) symmetrically)
    const m820 = VisualRuntime.getSafeBounds(820, 1180, 'mobile', { sceneId: 'sceneNovel' });
    assert.equal(m820.safeLeft, 41);
    assert.equal(m820.safeRight, 41);

    const m390 = VisualRuntime.getSafeBounds(390, 844, 'mobile', { sceneId: 'sceneNovel' });
    assert.equal(m390.safeLeft, 19.5);
    assert.equal(m390.safeRight, 19.5);

    const m320 = VisualRuntime.getSafeBounds(320, 568, 'mobile', { sceneId: 'sceneNovel' });
    assert.equal(m320.safeLeft, 16);
    assert.equal(m320.safeRight, 16);

    // Asymmetric hardware notch must still produce strictly symmetric effective horizontal insets
    const mNotch = VisualRuntime.computeEffectiveSafeInsets(390, 844, 'mobile', {
      sceneId: 'sceneNovel',
      safeAreaLeft: 44,
      safeAreaRight: 0
    });
    assert.equal(mNotch.safeLeft, 60);
    assert.equal(mNotch.safeRight, 60);
    assert.equal(mNotch.horizontalSymmetric, true);

    // Tiny viewport never produces negative usable width/height
    const tiny = VisualRuntime.getSafeBounds(180, 120, 'desktop', { sceneId: 'sceneHero' });
    assert.equal(tiny.safeW, 0);
    assert.equal(tiny.safeH, 0);
    assert.equal(VisualRuntime.detectContentOverflow(tiny, 100, 50).overflows, true);
  });

  test('PUB-F06: X=50 centers content box at true scene center; X=0 and X=100 produce symmetric safe-edge alignment', () => {
    const cases = [
      { w: 1440, h: 900, tier: 'desktop', boxW: 480, boxH: 220 },
      { w: 1280, h: 720, tier: 'desktop', boxW: 420, boxH: 200 },
      { w: 1024, h: 768, tier: 'desktop', boxW: 416, boxH: 210 },
      { w: 820, h: 1180, tier: 'mobile', boxW: 420, boxH: 220 },
      { w: 390, h: 844, tier: 'mobile', boxW: 240, boxH: 180 },
      { w: 320, h: 568, tier: 'mobile', boxW: 200, boxH: 160 }
    ];

    for (const c of cases) {
      const bounds = VisualRuntime.getSafeBounds(c.w, c.h, c.tier, { sceneId: 'sceneNovel' });

      // True center coordinate is deterministically 50 on symmetric horizontal bounds
      assert.equal(VisualRuntime.computeTrueCenterCoord(bounds, c.boxW, 'x', 20), 50);
      assert.equal(VisualRuntime.computeSafeEdgeCoord('center-x', bounds, c.boxW, 20), 50);
      assert.equal(VisualRuntime.computeSafeEdgeCoord('left', bounds, c.boxW, 50), 0);
      assert.equal(VisualRuntime.computeSafeEdgeCoord('right', bounds, c.boxW, 50), 100);

      // X = 50 centers actual bounding box within <= 1px of true scene center W / 2
      const centered = VisualRuntime.normalizedToRenderedPosition(bounds, c.boxW, c.boxH, 50, 50);
      const boxCenterX = centered.left + c.boxW / 2;
      assert.ok(Math.abs(boxCenterX - c.w / 2) <= 1, `${c.w}px: expected center near ${c.w / 2}, got ${boxCenterX}`);

      // X = 0 and X = 100 produce strictly symmetric left/right edge margins (within <= 1px rounding)
      const leftEdge = VisualRuntime.normalizedToRenderedPosition(bounds, c.boxW, c.boxH, 0, 50);
      const rightEdge = VisualRuntime.normalizedToRenderedPosition(bounds, c.boxW, c.boxH, 100, 50);
      const leftMargin = leftEdge.left;
      const rightMargin = c.w - (rightEdge.left + c.boxW);
      assert.ok(Math.abs(leftMargin - rightMargin) <= 1, `${c.w}px: leftMargin=${leftMargin}, rightMargin=${rightMargin}`);
      assert.ok(Math.abs(leftMargin - bounds.safeLeft) <= 1);
      assert.ok(Math.abs(rightMargin - bounds.safeRight) <= 1);
    }
  });

  test('Logical viewport invariance under Admin CSS preview scaling & coordinate round-trip within documented tolerance', () => {
    // 1. Admin preview scales 1280x660 Hero visually by 0.45x via CSS transform; geometry MUST still use logical 1280x660
    const unscaledHero = createMockScene('sceneHero', 1280, 660, 480, 160, { 'data-content-pos-desktop': '50,100' }, 90, 1);
    const scaledHero = createMockScene('sceneHero', 1280, 660, 480, 160, { 'data-content-pos-desktop': '50,100' }, 90, 0.45);
    const r1 = VisualRuntime.applyScenePosition(unscaledHero, 'desktop');
    const r2 = VisualRuntime.applyScenePosition(scaledHero, 'desktop');

    assert.equal(r1.bounds.safeLeft, r2.bounds.safeLeft);
    assert.equal(r1.bounds.safeRight, r2.bounds.safeRight);
    assert.equal(r1.bounds.safeBottom, r2.bounds.safeBottom);
    assert.equal(r1.placement.left, r2.placement.left);
    assert.equal(r1.placement.top, r2.placement.top);

    // 2. Coordinate round-trip: normalized -> rendered -> normalized -> rendered stays within ceil(travel/200) + 1 px
    const bounds = VisualRuntime.getSafeBounds(1440, 900, 'desktop', { sceneId: 'sceneNovel' });
    const boxW = 460;
    const boxH = 240;
    const travel = VisualRuntime.computeAvailableTravel(bounds, boxW, boxH);
    const maxTolX = Math.ceil(travel.travelX / 200) + 1;
    const maxTolY = Math.ceil(travel.travelY / 200) + 1;

    for (const [cx, cy] of [[0, 0], [17, 33], [50, 50], [73, 88], [100, 100]]) {
      const p1 = VisualRuntime.normalizedToRenderedPosition(bounds, boxW, boxH, cx, cy);
      const back = VisualRuntime.renderedPositionToNormalized(bounds, boxW, boxH, p1.left, p1.top, { x: 10, y: 10 });
      const p2 = VisualRuntime.normalizedToRenderedPosition(bounds, boxW, boxH, back.x, back.y);
      assert.ok(Math.abs(p2.left - p1.left) <= maxTolX, `X round-trip exceeded ${maxTolX}px: ${p1.left} vs ${p2.left}`);
      assert.ok(Math.abs(p2.top - p1.top) <= maxTolY, `Y round-trip exceeded ${maxTolY}px: ${p1.top} vs ${p2.top}`);
    }

    // 3. Zero-travel inverse conversion preserves previously saved coordinates
    const mobBounds = VisualRuntime.getSafeBounds(320, 568, 'mobile', { sceneId: 'sceneNovel' });
    const preserved = VisualRuntime.renderedPositionToNormalized(mobBounds, mobBounds.safeW, 180, 0, 100, { x: 77, y: 22 });
    assert.equal(preserved.zeroTravelX, true);
    assert.equal(preserved.x, 77);
    assert.equal(VisualRuntime.computeSafeEdgeCoord('right', mobBounds, mobBounds.safeW, 77), 77);
  });

  test('Typography changes trigger accurate geometry recalculation without altering intended normalized anchor', () => {
    const novel = createMockScene('sceneNovel', 1280, 720, 400, 180, {
      'data-content-pos-desktop': '50,50'
    });
    const before = VisualRuntime.applyScenePosition(novel, 'desktop');
    assert.equal(before.placement.left, 440); // (1280 - 400) / 2 = 440

    // Simulate typography headingScale=140 enlarging measured box to 500x260
    novel.setAttribute('data-typo-desktop-heading-scale', '140');
    novel._group.offsetWidth = 500;
    novel._group.offsetHeight = 260;
    VisualRuntime.applySceneTypography(novel, 'desktop');
    const after = VisualRuntime.applyScenePosition(novel, 'desktop');

    assert.equal(after.fallback, false);
    assert.equal(after.placement.left, 390); // (1280 - 500) / 2 = 390 — stays centered at X=50!
    assert.ok(Math.abs((after.placement.left + 250) - 640) <= 1);
  });

  test('Footer strictly ignores content positioning and typography overrides', () => {
    const footer = createMockScene('sceneFooter', 1440, 900, 1200, 400, {
      'data-content-pos-desktop': '20,20',
      'data-typo-desktop-font': 'BE_VIETNAM_PRO',
      'data-typo-desktop-heading-scale': '140'
    });
    assert.equal(VisualRuntime.applySceneTypography(footer, 'desktop'), null);
    assert.equal(VisualRuntime.applyScenePosition(footer, 'desktop').active, false);
    assert.equal(footer.getAttribute('data-typo-font'), null);
  });
});

describe('HomeVisualRuntime — Shared Contract v1.1 Typography Allowlist, Bounds & WOFF2 Weights', () => {
  test('Maps verified self-hosted WOFF2 weights accurately (Source Serif 4 MEDIUM=600; Be Vietnam Pro MEDIUM=500)', () => {
    assert.equal(VisualRuntime.resolveWoff2Weight('SOURCE_SERIF_4', 'REGULAR'), 400);
    assert.equal(VisualRuntime.resolveWoff2Weight('SOURCE_SERIF_4', 'MEDIUM'), 600);
    assert.equal(VisualRuntime.resolveWoff2Weight('SOURCE_SERIF_4', 'BOLD'), 700);
    assert.equal(VisualRuntime.resolveWoff2Weight(null, 'MEDIUM'), 600);
    assert.equal(VisualRuntime.resolveWoff2Weight('BE_VIETNAM_PRO', 'REGULAR'), 400);
    assert.equal(VisualRuntime.resolveWoff2Weight('BE_VIETNAM_PRO', 'MEDIUM'), 500);
    assert.equal(VisualRuntime.resolveWoff2Weight('BE_VIETNAM_PRO', 'BOLD'), 700);
    assert.equal(VisualRuntime.resolveWoff2Weight('BE_VIETNAM_PRO', 'BLACK'), null);
  });

  test('Enforces Hero subtitleScale vs non-Hero descriptionScale, Desktop vs Mobile bounds, and rejects CSS injection', () => {
    const heroValid = VisualRuntime.normalizeTypographyConfig({
      fontFamily: 'BE_VIETNAM_PRO',
      headingScale: 130,
      subtitleScale: 120,
      descriptionScale: 130, // must be stripped on Hero
      fontWeight: 'MEDIUM',
      textColor: '#f4f1ec',
      textAlign: 'LEFT'
    }, 'sceneHero', 'desktop');

    assert.equal(heroValid.fontFamily, 'BE_VIETNAM_PRO');
    assert.equal(heroValid.headingScale, 130);
    assert.equal(heroValid.subtitleScale, 120);
    assert.equal(heroValid.descriptionScale, null);
    assert.equal(heroValid.numericWeight, 500);
    assert.equal(heroValid.textColor, '#F4F1EC');
    assert.equal(heroValid.textAlign, 'LEFT');

    // Out-of-range mobile scale (140 > 125) and CSS injection strings are cleanly rejected
    const mobInjected = VisualRuntime.normalizeTypographyConfig({
      fontFamily: 'Comic Sans; background: url(javascript:alert(1))',
      headingScale: 140,
      subtitleScale: 110, // must be stripped on non-Hero
      descriptionScale: 115,
      fontWeight: '900',
      textColor: 'red; expression(1)',
      textAlign: 'JUSTIFY'
    }, 'sceneNovel', 'mobile');

    assert.equal(mobInjected.fontFamily, null);
    assert.equal(mobInjected.headingScale, null);
    assert.equal(mobInjected.subtitleScale, null);
    assert.equal(mobInjected.descriptionScale, 115);
    assert.equal(mobInjected.fontWeight, null);
    assert.equal(mobInjected.textColor, null);
    assert.equal(mobInjected.textAlign, null);

    // All-default (100 / null) returns null -> zero attributes emitted
    assert.equal(VisualRuntime.normalizeTypographyConfig({ headingScale: 100, descriptionScale: 100 }, 'sceneNovel', 'desktop'), null);
  });

  test('HOME04_DEFAULTS restoration matrix matches Shared Contract v1.1', () => {
    assert.deepEqual(VisualRuntime.HOME04_DEFAULTS.sceneHero.contentDesktop, { x: 50, y: 6 });
    assert.deepEqual(VisualRuntime.HOME04_DEFAULTS.sceneHero.contentMobile, { x: 50, y: 96 });
    assert.deepEqual(VisualRuntime.HOME04_DEFAULTS.sceneScreen.focalDesktop, { x: 92, y: 34 });
    assert.deepEqual(VisualRuntime.HOME04_DEFAULTS.sceneScreen.contentDesktop, { x: 100, y: 50 });
    assert.equal(VisualRuntime.HOME04_DEFAULTS.sceneFooter.contentDesktop, null);
    assert.equal(VisualRuntime.HOME04_DEFAULTS.sceneFooter.contentMobile, null);
  });

  test('UIUX-POLISH01B-S1: mountVisualRuntime skips height-only URL-bar resize jitter during active touch gestures and recalculates on width change', () => {
    let applyCount = 0;
    const htmlAttrs = { 'data-touch-active': 'true' };
    const scene = createMockScene('sceneNovel', 390, 844, 240, 180, {
      'data-content-pos-mobile': '50,50'
    });
    const origSetProp = scene.style.setProperty;
    scene.style.setProperty = (k, v) => {
      if (k === '--kl-pos-left') applyCount++;
      origSetProp(k, v);
    };

    const winListeners = {};
    const doc = {
      documentElement: {
        getAttribute: (k) => (k in htmlAttrs ? htmlAttrs[k] : null),
        setAttribute: (k, v) => { htmlAttrs[k] = String(v); }
      },
      querySelectorAll: () => [scene]
    };
    const win = {
      innerWidth: 390,
      innerHeight: 844,
      requestAnimationFrame: (cb) => { cb(); return 1; },
      cancelAnimationFrame: () => {},
      addEventListener: (t, fn) => { (winListeners[t] = winListeners[t] || []).push(fn); },
      removeEventListener: () => {}
    };

    const handle = VisualRuntime.mountVisualRuntime(doc, win);
    const afterBootCount = applyCount;
    assert.ok(afterBootCount >= 1);

    // Simulate dynamic Safari URL bar resize (76px height-only change while data-touch-active="true") -> skipped
    win.innerHeight = 768;
    winListeners.resize[0]();
    assert.equal(applyCount, afterBootCount, 'Height-only URL-bar jitter during active touch must not trigger layout recalculation');

    // Simulate orientation/width change (390 -> 844) -> recalculates cleanly
    win.innerWidth = 844;
    win.innerHeight = 390;
    winListeners.resize[0]();
    assert.ok(applyCount > afterBootCount, 'Width change must trigger layout recalculation');

    handle.destroy();
  });
});
