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
