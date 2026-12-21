const { describe, test } = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');

const REPO_ROOT = path.resolve(__dirname, '../../../..');
const SHELL_HTML = fs.readFileSync(
    path.join(REPO_ROOT, 'src/main/resources/templates/identity/fragments/auth-shell.html'),
    'utf8'
);
const AUTH_CSS = fs.readFileSync(
    path.join(REPO_ROOT, 'src/main/resources/static/css/identity/auth.css'),
    'utf8'
);

describe('AUTH-PROD-LAYOUT-R5 Three-Anchor Layout Geometry Contract Tests', () => {
    test('1. Corner header contains ONLY Back and Theme controls; Brand is grouped with Auth Card inside .auth-workspace-pane', () => {
        const headerMatch = SHELL_HTML.match(/<header\b[\s\S]*?<\/header>/);
        assert.ok(headerMatch, 'Expected <header> in auth-shell.html');
        const headerHtml = headerMatch[0];
        assert.ok(headerHtml.includes('id="headerBackBtn"'), 'Header must contain Back corner control');
        assert.ok(headerHtml.includes('id="authThemeToggle"'), 'Header must contain Theme corner control');
        assert.ok(!headerHtml.includes('id="authBrandHeader"'), 'Brand must NOT reside inside corner <header>');
        assert.ok(!SHELL_HTML.includes('id="authTopbarBrandGrid"'), 'Stale #authTopbarBrandGrid must be removed');

        const workspaceMatch = SHELL_HTML.match(/<section class="auth-workspace-pane"[\s\S]*?<\/section>/);
        assert.ok(workspaceMatch, 'Expected .auth-workspace-pane section');
        const workspaceHtml = workspaceMatch[0];
        const brandIdx = workspaceHtml.indexOf('id="authBrandHeader"');
        const cardIdx = workspaceHtml.indexOf('id="authCardUnified"');
        assert.ok(brandIdx > 0 && cardIdx > brandIdx, 'Brand must sit directly before #authCardUnified inside .auth-workspace-pane');
    });

    test('2. Artwork stage optical offset derives strictly from the 960x900 lamp+book union bounds', () => {
        const lampMatch = AUTH_CSS.match(/\.layer-lamp-stack\s*\{[\s\S]*?top:\s*([\d.]+)%;[\s\S]*?height:\s*([\d.]+)%;/);
        const bookMatch = AUTH_CSS.match(/\.layer-book-stack\s*\{[\s\S]*?top:\s*([\d.]+)%;[\s\S]*?height:\s*([\d.]+)%;/);
        assert.ok(lampMatch && bookMatch, 'Expected Desktop .layer-lamp-stack and .layer-book-stack bounds');

        const lampTop = parseFloat(lampMatch[1]);
        const lampBottom = lampTop + parseFloat(lampMatch[2]);
        const bookTop = parseFloat(bookMatch[1]);
        const bookBottom = bookTop + parseFloat(bookMatch[2]);
        const artUnionCenterPct = (Math.min(lampTop, bookTop) + Math.max(lampBottom, bookBottom)) / 2;
        const expectedOffsetPct = 50 - artUnionCenterPct; // -10.4665%

        const stageMatch = AUTH_CSS.match(/\.still-life-stage\s*\{[\s\S]*?\}/);
        assert.ok(stageMatch, 'Expected Desktop .still-life-stage rule');
        const stageBlock = stageMatch[0];
        const translateMatch = stageBlock.match(/transform:\s*translateY\(([-\d.]+)%\)/);
        assert.ok(translateMatch, 'Expected derived internal translateY(%) on .still-life-stage');

        const actualOffsetPct = parseFloat(translateMatch[1]);
        assert.ok(
            Math.abs(actualOffsetPct - expectedOffsetPct) < 0.05,
            `Optical offset ${actualOffsetPct}% must match derived 50 - ${artUnionCenterPct.toFixed(4)} = ${expectedOffsetPct.toFixed(4)}%`
        );
        assert.ok(!stageBlock.includes('margin-top: calc(var(--stage-w)'), 'Must not use width-coupled negative margin-top on .still-life-stage');
    });

    test('3. Three-anchor separation: dedicated 100dvh art pane, symmetric 1fr-auto-1fr Card centering, and preserved R3 scale', () => {
        const paneMatch = AUTH_CSS.match(/\.still-life-pane\s*\{[\s\S]*?\}/);
        assert.ok(paneMatch && paneMatch[0].includes('height: 100dvh') && paneMatch[0].includes('align-self: start'),
            '.still-life-pane must anchor to dedicated 100dvh height so Login/Register and alerts cause 0px art drift');

        const workspaceMatch = AUTH_CSS.match(/\.auth-workspace-pane\s*\{[\s\S]*?\}/);
        assert.ok(
            workspaceMatch &&
            workspaceMatch[0].includes('min-height: 100dvh') &&
            workspaceMatch[0].includes('grid-template-rows: 1fr auto minmax(24px, 1fr)'),
            '.auth-workspace-pane must center #authCardUnified via symmetric 1fr auto minmax(24px, 1fr) grid'
        );

        assert.ok(
            AUTH_CSS.includes('--stage-w: min(129%, calc(133dvh * 960 / 900));'),
            'Must preserve accepted R3/HOTFIX01 fluid still-life scale without arbitrary zoom-out pixel cap'
        );
        assert.ok(
            AUTH_CSS.includes('--auth-gutter-x: max(24px, 3.8vw);') &&
            AUTH_CSS.includes('--auth-col-gap: max(20px, 3vw);'),
            'Must avoid desktop upper pixel ceilings on outer gutter and column gap that shift artwork horizontally at 50%/33%/25% native zoom'
        );
        assert.ok(
            AUTH_CSS.includes('max-width: clamp(416px, 23vw + 85px, 780px);'),
            'Must preserve accepted R3/HOTFIX01 fluid Auth Card scale'
        );
        assert.ok(!AUTH_CSS.includes('max-width: 1440px'), 'Must not reintroduce rejected R4 1440px shell cap');
        assert.ok(!AUTH_CSS.includes('max-width: 840px'), 'Must not reintroduce rejected R4 840px stage cap');
    });

    test('4. Horizontal & relative still-life geometry stays continuous across 100%-25% native Chrome zoom (no 2680px/96px/84px cliffs)', () => {
        const shellMatch = AUTH_CSS.match(/\.auth-shell\s*\{[\s\S]*?\}/);
        const stageMatch = AUTH_CSS.match(/\.still-life-stage\s*\{[\s\S]*?\}/);
        const lampMatch = AUTH_CSS.match(/\.layer-lamp-stack\s*\{[\s\S]*?\}/);
        const bookMatch = AUTH_CSS.match(/\.layer-book-stack\s*\{[\s\S]*?\}/);
        assert.ok(shellMatch && stageMatch && lampMatch && bookMatch, 'Expected desktop shell, stage, lamp, and book rules');

        // Confirm no hard upper pixel cap on stage-w, outer gutter, or column gap
        assert.ok(!stageMatch[0].includes('2680px'), 'Must not cap --stage-w at 2680px (causes -19.3% shrink & +78px lamp jump at 25%/33% zoom)');
        assert.ok(!shellMatch[0].includes('clamp(24px, 3.8vw, 96px)'), 'Must not cap --auth-gutter-x at 96px (shifts left column at 50%/33%/25% zoom)');
        assert.ok(!shellMatch[0].includes('clamp(20px, 3vw, 84px)'), 'Must not cap --auth-col-gap at 84px (shifts columns between 50% and 33% zoom)');

        // Confirm lamp & book horizontal coordinates and relative spacing are strictly stage-percentage coupled
        const lampLeft = parseFloat(lampMatch[0].match(/left:\s*([\d.]+)%/)[1]);
        const lampWidth = parseFloat(lampMatch[0].match(/width:\s*([\d.]+)%/)[1]);
        const bookLeft = parseFloat(bookMatch[0].match(/left:\s*([\d.]+)%/)[1]);
        const bookWidth = parseFloat(bookMatch[0].match(/width:\s*([\d.]+)%/)[1]);

        const lampCxPct = lampLeft + lampWidth / 2;
        const bookCxPct = bookLeft + bookWidth / 2;
        const spacingPct = +(bookCxPct - lampCxPct).toFixed(4);
        assert.ok(Math.abs(spacingPct - 25.6495) < 0.05, `Expected invariant lamp-book center spacing 25.6495% of stage width, got ${spacingPct}%`);

        // Analytical continuity check across 100%, 80%, 67%, 50%, 33%, 25% on a 1920x878 physical desktop (150% DPI base 1280x585)
        const zoomStops = [1.0, 0.8, 0.67, 0.5, 0.33, 0.25];
        const baseVw = 1280;
        const baseVh = 585;
        const baseDpr = 1.5;
        const results = zoomStops.map((z) => {
            const vw = baseVw / z;
            const vh = baseVh / z;
            const dpr = baseDpr * z;
            const gutter = Math.max(24, 0.038 * vw);
            const gap = Math.max(20, 0.03 * vw);
            const leftCol = (vw - 2 * gutter - gap) * (1.24 / 2.20);
            const paneCx = gutter + leftCol / 2;
            const stageW = Math.min(1.29 * leftCol, 1.33 * vh * (960 / 900));
            const stageLeft = paneCx - stageW / 2;
            const lampLeftPhys = (stageLeft + (lampLeft / 100) * stageW) * dpr;
            const bookLeftPhys = (stageLeft + (bookLeft / 100) * stageW) * dpr;
            const stageWPhys = stageW * dpr;
            const dxLBPhys = ((spacingPct / 100) * stageW) * dpr;
            return { z, lampLeftPhys, bookLeftPhys, stageWPhys, dxLBPhys };
        });

        const base = results[0];
        for (const r of results) {
            assert.ok(Math.abs(r.stageWPhys - base.stageWPhys) < 1.0, `Stage width drifted at zoom ${r.z}: ${r.stageWPhys} vs ${base.stageWPhys}`);
            assert.ok(Math.abs(r.lampLeftPhys - base.lampLeftPhys) < 1.0, `Lamp left drifted horizontally at zoom ${r.z}: ${r.lampLeftPhys} vs ${base.lampLeftPhys}`);
            assert.ok(Math.abs(r.bookLeftPhys - base.bookLeftPhys) < 1.0, `Book left drifted horizontally at zoom ${r.z}: ${r.bookLeftPhys} vs ${base.bookLeftPhys}`);
            assert.ok(Math.abs(r.dxLBPhys - base.dxLBPhys) < 1.0, `Lamp-book relative spacing drifted at zoom ${r.z}: ${r.dxLBPhys} vs ${base.dxLBPhys}`);
        }
    });
});
