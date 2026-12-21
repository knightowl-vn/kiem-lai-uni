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
            AUTH_CSS.includes('--stage-w: min(129%, calc(133dvh * 960 / 900), 2680px);'),
            'Must preserve accepted R3/HOTFIX01 fluid still-life scale'
        );
        assert.ok(
            AUTH_CSS.includes('max-width: clamp(416px, 23vw + 85px, 780px);'),
            'Must preserve accepted R3/HOTFIX01 fluid Auth Card scale'
        );
        assert.ok(!AUTH_CSS.includes('max-width: 1440px'), 'Must not reintroduce rejected R4 1440px shell cap');
        assert.ok(!AUTH_CSS.includes('max-width: 840px'), 'Must not reintroduce rejected R4 840px stage cap');
    });
});
