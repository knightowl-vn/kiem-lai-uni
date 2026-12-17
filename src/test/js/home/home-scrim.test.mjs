import test from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const homeScrim = require(path.resolve('src/main/resources/static/js/home/home-scrim.js'));

test('home-scrim: exact mathematical parity with Java PublicHomepageScrimDTO.toCssBackground()', () => {
    // Hero->Novel Mobile TOP scrim reported in CLOSE07 ISSUE-04 (#0C1018, 55%, TOP, 60%, 100%, 0%)
    const topCss = homeScrim.buildScrimCssBackground({
        enabled: true,
        color: '#0c1018',
        opacityPercent: 55,
        anchor: 'TOP',
        heightPercent: 60,
        softnessPercent: 100,
        offsetPercent: 0
    });
    assert.equal(
        topCss,
        'linear-gradient(180deg, rgba(12,16,24,0.550) 0%, rgba(12,16,24,0.550) 0.0%, rgba(12,16,24,0.209) 33.0%, rgba(12,16,24,0) 60.0%, rgba(12,16,24,0) 100%)'
    );

    // BOTTOM scrim with offset > 0 (#3A245B, 65%, BOTTOM, 45%, 80%, 10%)
    const offsetCss = homeScrim.buildScrimCssBackground({
        enabled: true,
        color: '#3A245B',
        opacityPercent: 65,
        anchor: 'BOTTOM',
        heightPercent: 45,
        softnessPercent: 80,
        offsetPercent: 10
    });
    assert.equal(
        offsetCss,
        'linear-gradient(0deg, rgba(58,36,91,0) 0%, rgba(58,36,91,0) 8.0%, rgba(58,36,91,0.650) 10%, rgba(58,36,91,0.650) 19.0%, rgba(58,36,91,0.247) 38.8%, rgba(58,36,91,0) 55.0%, rgba(58,36,91,0) 100%)'
    );

    // Disabled or 0% opacity yields 'none'
    assert.equal(homeScrim.buildScrimCssBackground({ enabled: false, color: '#0C1018', opacityPercent: 55 }), 'none');
    assert.equal(homeScrim.buildScrimCssBackground({ enabled: true, color: '#0C1018', opacityPercent: 0 }), 'none');
    assert.equal(homeScrim.buildScrimCssBackground(null), 'none');
});

test('home-scrim CLOSE08C/CLOSE08D UAT-F01: all 4 directional anchors (TOP/BOTTOM/LEFT/RIGHT) with ZERO cross-axis mask', () => {
    assert.equal(homeScrim.normalizeAnchor('left'), 'LEFT');
    assert.equal(homeScrim.normalizeAnchor('RIGHT'), 'RIGHT');
    assert.equal(homeScrim.normalizeAnchor('top'), 'TOP');
    assert.equal(homeScrim.normalizeAnchor('bottom'), 'BOTTOM');
    assert.equal(homeScrim.normalizeAnchor('diagonal'), 'BOTTOM');

    // Cross-axis mask builders removed in CLOSE08D UAT-F01
    assert.equal(homeScrim.buildScrimCssMaskImage, undefined);
    assert.equal(homeScrim.resolveEffectiveScrimMaskCss, undefined);

    const topBg = homeScrim.buildScrimCssBackground({
        enabled: true, color: '#0C1018', opacityPercent: 50, anchor: 'TOP', heightPercent: 45, softnessPercent: 67, offsetPercent: 0
    });
    assert.match(topBg, /^linear-gradient\(180deg, rgba\(12,16,24,0\.500\) 0%,/);

    const bottomBg = homeScrim.buildScrimCssBackground({
        enabled: true, color: '#0C1018', opacityPercent: 40, anchor: 'BOTTOM', heightPercent: 41, softnessPercent: 67, offsetPercent: 0
    });
    assert.match(bottomBg, /^linear-gradient\(0deg, rgba\(12,16,24,0\.400\) 0%,/);

    const leftBg = homeScrim.buildScrimCssBackground({
        enabled: true, color: '#0C1018', opacityPercent: 50, anchor: 'LEFT', heightPercent: 45, softnessPercent: 67, offsetPercent: 0
    });
    assert.match(leftBg, /^linear-gradient\(90deg, rgba\(12,16,24,0\.500\) 0%,/);

    const rightBg = homeScrim.buildScrimCssBackground({
        enabled: true, color: '#0C1018', opacityPercent: 50, anchor: 'RIGHT', heightPercent: 45, softnessPercent: 100, offsetPercent: 15
    });
    assert.match(rightBg, /^linear-gradient\(270deg, rgba\(12,16,24,0\) 0%, rgba\(12,16,24,0\) 13\.0%, rgba\(12,16,24,0\.500\) 15%/);

    // CLOSE08A rectangular text backdrop mask remains intact and completely separate from scene Scrim
    assert.equal(typeof homeScrim.buildRectangularFeatherMask, 'function');
    assert.match(homeScrim.buildRectangularFeatherMask(90), /^linear-gradient\(90deg,.*linear-gradient\(180deg,/);
});

test('home-scrim: safely normalizes null/blank/out-of-range/CSS-injection inputs while preserving explicit 0', () => {
    const norm = homeScrim.normalizeScrim({
        enabled: true,
        color: 'red; background-image: url(evil)',
        opacityPercent: 0,
        anchor: 'sideways',
        heightPercent: '',
        softnessPercent: null,
        offsetPercent: 0
    });
    assert.equal(norm.color, '#0C1018');
    assert.equal(norm.opacityPercent, 0);
    assert.equal(norm.anchor, 'BOTTOM');
    assert.equal(norm.heightPercent, 38);
    assert.equal(norm.softnessPercent, 70);
    assert.equal(norm.offsetPercent, 0);

    const clamped = homeScrim.normalizeScrim({
        enabled: true,
        color: '#abcdef',
        opacityPercent: 250,
        anchor: 'top',
        heightPercent: 5,
        softnessPercent: -10,
        offsetPercent: 99
    });
    assert.equal(clamped.color, '#ABCDEF');
    assert.equal(clamped.opacityPercent, 100);
    assert.equal(clamped.anchor, 'TOP');
    assert.equal(clamped.heightPercent, 10);
    assert.equal(clamped.softnessPercent, 0);
    assert.equal(clamped.offsetPercent, 30);
});

test('home-scrim: authoritative Public visual palette parity across Light/Dark & Desktop/Mobile', () => {
    // NOVEL Light Mode: dark ink text & solid dark CTA matching home-cinema.css
    const novelLight = homeScrim.resolveSceneVisualPalette('NOVEL', false, 'light');
    assert.equal(novelLight.titleColor, '#1D1C1A');
    assert.equal(novelLight.descColor, '#433F39');
    assert.equal(novelLight.ctaBg, '#1F1E1C');
    assert.equal(novelLight.ctaColor, '#FAF9F6');

    // NOVEL Dark Mode: warm parchment text & gold-bordered dark CTA
    const novelDark = homeScrim.resolveSceneVisualPalette('NOVEL', false, 'dark');
    assert.equal(novelDark.titleColor, '#EFECE6');
    assert.equal(novelDark.ctaBorder, '#C4A482');
    assert.equal(novelDark.ctaBg, 'rgba(20, 19, 18, 0.74)');

    // HERO Desktop vs Mobile parity
    const heroDesk = homeScrim.resolveSceneVisualPalette('HERO', false, 'light');
    const heroMob = homeScrim.resolveSceneVisualPalette('HERO', true, 'light');
    assert.equal(heroDesk.titleColor, '#0D161B');
    assert.equal(heroMob.titleColor, '#FAF7F0');

    // SCREEN / WIKI / COMMUNITY / CUSTOM accents
    assert.equal(homeScrim.resolveSceneVisualPalette('SCREEN', false, 'light').ruleColor, '#D4A14B');
    assert.equal(homeScrim.resolveSceneVisualPalette('WIKI', false, 'light').ruleColor, '#83AB9B');
    assert.equal(homeScrim.resolveSceneVisualPalette('COMMUNITY', false, 'light').ruleColor, '#D6B98C');
    assert.equal(homeScrim.resolveSceneVisualPalette('CUSTOM_ABCDEF12', false, 'light').ruleColor, '#D6B98C');

    // Default scrims match theme-aware NOVEL & FOOTER=none
    assert.match(homeScrim.resolveDefaultScrimCss('NOVEL', true, 'light'), /rgba\(244, 241, 236, 0\.78\)/);
    assert.match(homeScrim.resolveDefaultScrimCss('NOVEL', true, 'dark'), /rgba\(18, 17, 16, 0\.80\)/);
    assert.equal(homeScrim.resolveDefaultScrimCss('FOOTER', false, 'light'), 'none');
});

test('home-scrim CLOSE08A: rectangular text backdrop exact parity with Java PublicHomepageTextBackdropDTO (square corners, zero radial-gradient)', () => {
    // 1. Custom softness=100% backdrop: rectangular fill + two-axis linear feather mask, square 0px corners, NEVER elliptical
    const soft100 = homeScrim.buildTextBackdropCss({
        enabled: true, color: '#f4f1ec', opacityPercent: 88, softnessPercent: 100, extentPercent: 40
    }, false);
    assert.equal(soft100.active, true);
    assert.equal(soft100.background, 'linear-gradient(0deg, rgba(244,241,236,0.880), rgba(244,241,236,0.880))');
    assert.equal(
        soft100.maskImage,
        'linear-gradient(90deg, rgba(0,0,0,0) 0%, rgba(0,0,0,0.42) 14.4%, rgba(0,0,0,1) 32.0%, rgba(0,0,0,1) 68.0%, rgba(0,0,0,0.42) 85.6%, rgba(0,0,0,0) 100%), '
        + 'linear-gradient(180deg, rgba(0,0,0,0) 0%, rgba(0,0,0,0.42) 14.4%, rgba(0,0,0,1) 32.0%, rgba(0,0,0,1) 68.0%, rgba(0,0,0,0.42) 85.6%, rgba(0,0,0,0) 100%)'
    );
    assert.equal(soft100.inset, '-72px -86px');
    assert.equal(soft100.borderRadius, '0px');
    assert.doesNotMatch(soft100.background, /radial-gradient/);
    assert.doesNotMatch(soft100.maskImage, /radial-gradient/);

    // 1b. Progressive rectangular feathering at 10% and 50% softness
    const soft10 = homeScrim.buildTextBackdropCss({
        enabled: true, color: '#F4F1EC', opacityPercent: 85, softnessPercent: 10, extentPercent: 28
    }, false);
    assert.match(soft10.maskImage, /rgba\(0,0,0,1\) 3\.2%, rgba\(0,0,0,1\) 96\.8%/);
    assert.equal(soft10.borderRadius, '0px');

    const soft50 = homeScrim.buildTextBackdropCss({
        enabled: true, color: '#10141C', opacityPercent: 82, softnessPercent: 50, extentPercent: 60
    }, false);
    assert.match(soft50.maskImage, /rgba\(0,0,0,1\) 16\.0%, rgba\(0,0,0,1\) 84\.0%/);
    assert.equal(soft50.inset, '-100px -118px');
    assert.equal(soft50.borderRadius, '0px');

    // 2. Crisp softness=0% backdrop: square 0px corners (NO 14px rounding), maskImage='none', explicit 0 extent preserved
    const crisp = homeScrim.buildTextBackdropCss({
        enabled: true, color: '#10141C', opacityPercent: 70, softnessPercent: 0, extentPercent: 0
    }, true);
    assert.equal(crisp.active, true);
    assert.equal(crisp.background, 'linear-gradient(0deg, rgba(16,20,28,0.700), rgba(16,20,28,0.700))');
    assert.equal(crisp.maskImage, 'none');
    assert.equal(crisp.inset, '-12px -16px');
    assert.equal(crisp.borderRadius, '0px');

    // 3. Explicit 0% opacity & disabled (enabled: false) produce inactive 'none' for both background and maskImage
    const zeroOp = homeScrim.buildTextBackdropCss({ enabled: true, color: '#0C1018', opacityPercent: 0, softnessPercent: 90, extentPercent: 35 }, false);
    assert.equal(zeroOp.active, false);
    assert.equal(zeroOp.background, 'none');
    assert.equal(zeroOp.maskImage, 'none');
    const disabled = homeScrim.buildTextBackdropCss({ enabled: false, color: '#0C1018', opacityPercent: 80, softnessPercent: 90, extentPercent: 35 }, false);
    assert.equal(disabled.active, false);
    assert.equal(disabled.background, 'none');
    assert.equal(disabled.maskImage, 'none');

    // 4. CSS injection resistance & range clamping while preserving explicit 0
    const safe = homeScrim.normalizeTextBackdrop({
        enabled: true,
        color: 'url(javascript:alert(1))',
        opacityPercent: 0,
        softnessPercent: 180,
        extentPercent: 99
    });
    assert.equal(safe.color, '#0C1018');
    assert.equal(safe.opacityPercent, 0);
    assert.equal(safe.softnessPercent, 100);
    assert.equal(safe.extentPercent, 60);

    // 5. Inherited Mặc định: inactive on native default position, rectangular feathered (softness=45%) on custom position; FOOTER always off
    assert.equal(homeScrim.resolveEffectiveTextBackdropCss('NOVEL', false, 'light', false, null).active, false);
    const inheritedNovelLight = homeScrim.resolveEffectiveTextBackdropCss('NOVEL', false, 'light', true, null);
    assert.equal(inheritedNovelLight.active, true);
    assert.equal(inheritedNovelLight.background, 'linear-gradient(0deg, rgba(244,241,236,0.780), rgba(244,241,236,0.780))');
    assert.match(inheritedNovelLight.maskImage, /rgba\(0,0,0,1\) 14\.4%, rgba\(0,0,0,1\) 85\.6%/);
    assert.equal(inheritedNovelLight.inset, '-44px -48px');
    assert.equal(inheritedNovelLight.borderRadius, '0px');
    assert.doesNotMatch(inheritedNovelLight.background, /radial-gradient/);
    const inheritedNovelDark = homeScrim.resolveEffectiveTextBackdropCss('NOVEL', false, 'dark', true, null);
    assert.equal(inheritedNovelDark.background, 'linear-gradient(0deg, rgba(20,19,18,0.720), rgba(20,19,18,0.720))');
    // Custom works even on native default position AND preserves owner's explicit color across Light/Dark themes
    const customOnDefault = homeScrim.resolveEffectiveTextBackdropCss('NOVEL', false, 'dark', false, {
        enabled: true, color: '#F4F1EC', opacityPercent: 75, softnessPercent: 50, extentPercent: 30
    });
    assert.equal(customOnDefault.active, true);
    assert.equal(customOnDefault.background, 'linear-gradient(0deg, rgba(244,241,236,0.750), rgba(244,241,236,0.750))');
    assert.equal(customOnDefault.borderRadius, '0px');
    assert.equal(homeScrim.resolveEffectiveTextBackdropCss('FOOTER', false, 'light', true, {
        enabled: true, color: '#0C1018', opacityPercent: 80, softnessPercent: 90, extentPercent: 30
    }).active, false);
});
