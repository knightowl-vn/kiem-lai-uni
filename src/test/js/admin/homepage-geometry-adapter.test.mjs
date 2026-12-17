import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const geom = require('../../../main/resources/static/js/admin/homepage-geometry-adapter.js');

test('ADM-F07 / ADM-F09: exact logical viewport dimensions match Contract v1.2', () => {
    assert.deepEqual(
        { w: geom.LOGICAL_VIEWPORTS['desktop-16-10'].width, h: geom.LOGICAL_VIEWPORTS['desktop-16-10'].height },
        { w: 1280, h: 800 }
    );
    assert.deepEqual(
        { w: geom.LOGICAL_VIEWPORTS['desktop-16-9'].width, h: geom.LOGICAL_VIEWPORTS['desktop-16-9'].height },
        { w: 1280, h: 720 }
    );
    assert.deepEqual(
        { w: geom.LOGICAL_VIEWPORTS['tablet'].width, h: geom.LOGICAL_VIEWPORTS['tablet'].height },
        { w: 834, h: 1024 }
    );
    assert.deepEqual(
        { w: geom.LOGICAL_VIEWPORTS['mobile-390'].width, h: geom.LOGICAL_VIEWPORTS['mobile-390'].height },
        { w: 390, h: 844 }
    );
    assert.deepEqual(
        { w: geom.LOGICAL_VIEWPORTS['mobile-375'].width, h: geom.LOGICAL_VIEWPORTS['mobile-375'].height },
        { w: 375, h: 667 }
    );
});

test('ADM-F07: symmetric Desktop 10%/10% (>=118px) and Mobile 5%/5% (>=16px + max notch) safe insets', () => {
    // 1440x900 Desktop
    const d1440 = geom.getSafeBounds(1440, 900, 'desktop', { sceneId: 'sceneNovel' });
    assert.equal(d1440.safeLeft, 144);
    assert.equal(d1440.safeRight, 144);
    assert.equal(d1440.safeW, 1152);
    assert.equal(d1440.safeTop, 54);
    assert.equal(d1440.safeBottom, 72);
    assert.equal(d1440.horizontalSymmetric, true);

    // 1024x768 Wide tablet (Desktop tier >= 900px) -> symmetric 118px rail clearance
    const d1024 = geom.getSafeBounds(1024, 768, 'desktop', { sceneId: 'sceneHero' });
    assert.equal(d1024.safeLeft, 118);
    assert.equal(d1024.safeRight, 118);
    assert.equal(d1024.safeW, 788);
    assert.ok(d1024.safeBottom >= 120, 'Desktop Hero cue reserve must be >= 120px');

    // 390x844 Mobile with asymmetric notch insets -> mirrored symmetrically
    const m390 = geom.getSafeBounds(390, 844, 'mobile', { sceneId: 'sceneHero', safeAreaLeft: 44, safeAreaRight: 0 });
    assert.equal(m390.safeLeft, 60);
    assert.equal(m390.safeRight, 60);
    assert.ok(m390.safeBottom >= 96, 'Mobile Hero cue reserve must be >= 96px');
});

test('ADM-F07: logical scaling + unscaled pointer delta round-trip and true horizontal center = 50', () => {
    const bounds = geom.getSafeBounds(1280, 800, 'desktop', { sceneId: 'sceneNovel' });
    const boxW = 420;
    const boxH = 220;

    // True horizontal center is exact 50 under symmetric safe margins
    assert.equal(geom.computeTrueCenterCoord(bounds, boxW, 'x', 0), 50);
    const centerPlacement = geom.normalizedToRenderedPosition(bounds, boxW, boxH, 50, 50);
    const boxCenterX = centerPlacement.left + boxW / 2;
    assert.ok(Math.abs(boxCenterX - 640) <= 1, `Expected box center within 1px of 640, got ${boxCenterX}`);

    // Scaling 1280x800 down into a 512x320 editor clip -> scale = 0.4
    const scale = geom.computeVisualScale(1280, 800, 512, 320);
    assert.equal(scale, 0.4);

    // Dragging +100 displayed px at 0.4 scale equals +250 logical px
    const logicalDelta = geom.unscalePointerDelta(100, scale);
    assert.equal(logicalDelta, 250);

    const moved = geom.renderedPositionToNormalized(bounds, boxW, boxH, bounds.safeLeft + logicalDelta, bounds.safeTop, { x: 0, y: 0 });
    const back = geom.normalizedToRenderedPosition(bounds, boxW, boxH, moved.x, moved.y);
    assert.ok(Math.abs(back.left - (bounds.safeLeft + logicalDelta)) <= 4);
});

test('ADM-F07 / ADM-F09: zero-travel axis preservation and live overflow detection', () => {
    const bounds = geom.getSafeBounds(375, 667, 'mobile', { sceneId: 'sceneNovel' });
    // Box fills full usable width -> zeroTravelX === true -> preserves previous X=37!
    const moved = geom.renderedPositionToNormalized(bounds, bounds.safeW, 180, 0, bounds.safeTop + 20, { x: 37, y: 10 });
    assert.equal(moved.zeroTravelX, true);
    assert.equal(moved.x, 37);

    // Quick-align on zero-travel axis also preserves previous X=37
    assert.equal(geom.computeSafeEdgeCoord('center-x', bounds, bounds.safeW, 37), 37);

    // Oversized height triggers overflow detection
    const overflow = geom.detectContentOverflow(bounds, 300, bounds.safeH + 40);
    assert.equal(overflow.overflows, true);
    assert.equal(overflow.overflowY, true);
});

test('ADM-F09 / INT-F04: verified self-hosted WOFF2 weight mapping and real shared Public runtime delegation with zero duplicate fallback', async () => {
    const fs = await import('node:fs');
    const adapterSrc = fs.readFileSync(new URL('../../../main/resources/static/js/admin/homepage-geometry-adapter.js', import.meta.url), 'utf8');
    assert.equal(adapterSrc.includes('TEMPORARY_PRE_INT_V12_RUNTIME'), false, 'Temporary duplicate geometry runtime must be removed after integration');

    // Adapter delegates directly to real Public KiemLaiHomeVisualRuntime without any fake injection
    assert.equal(geom.isUsingSharedPublicRuntime(), true);
    assert.equal(geom.resolveWoff2HeadingWeight('SOURCE_SERIF_4', 'MEDIUM'), 600);
    assert.equal(geom.resolveWoff2HeadingWeight(null, 'MEDIUM'), 600);
    assert.equal(geom.resolveWoff2HeadingWeight('BE_VIETNAM_PRO', 'MEDIUM'), 500);
    assert.equal(geom.resolveWoff2HeadingWeight('BE_VIETNAM_PRO', 'BOLD'), 700);

    // Explicit injection override still works when supplied
    let delegated = false;
    const fakeSharedRuntime = {
        getSafeBounds(w, h) {
            delegated = true;
            return { width: w, height: h, safeLeft: 128, safeRight: 128, safeTop: 48, safeBottom: 64, safeW: w - 256, safeH: h - 112, maxGroupWidth: 510, horizontalSymmetric: true };
        }
    };
    assert.equal(geom.isUsingSharedPublicRuntime(fakeSharedRuntime), true);
    geom.getSafeBounds(1280, 800, 'desktop', {}, fakeSharedRuntime);
    assert.equal(delegated, true);
});
