import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';

const REPO_ROOT = path.resolve(import.meta.dirname, '..', '..', '..', '..');
const TEMPLATES_DIR = path.join(REPO_ROOT, 'src', 'main', 'resources', 'templates', 'screen');
const SCREEN_CSS_PATH = path.join(REPO_ROOT, 'src', 'main', 'resources', 'static', 'css', 'screen', 'screen.css');
const SCREEN_COMMENTS_JS_PATH = path.join(REPO_ROOT, 'src', 'main', 'resources', 'static', 'js', 'screen', 'screen-comments.js');

const catalogHtml = fs.readFileSync(path.join(TEMPLATES_DIR, 'catalog.html'), 'utf8');
const detailHtml = fs.readFileSync(path.join(TEMPLATES_DIR, 'detail.html'), 'utf8');
const watchHtml = fs.readFileSync(path.join(TEMPLATES_DIR, 'watch.html'), 'utf8');
const notFoundHtml = fs.readFileSync(path.join(TEMPLATES_DIR, 'not-found.html'), 'utf8');
const screenCss = fs.readFileSync(SCREEN_CSS_PATH, 'utf8');
const screenCommentsJs = fs.readFileSync(SCREEN_COMMENTS_JS_PATH, 'utf8');

test('All four public Screen templates activate data-module="screen" and preserve shared foundation', () => {
    const templates = [
        ['catalog.html', catalogHtml],
        ['detail.html', detailHtml],
        ['watch.html', watchHtml],
        ['not-found.html', notFoundHtml],
    ];
    for (const [name, html] of templates) {
        assert.match(html, /<html\b[^>]*data-module="screen"/, `${name} must declare data-module="screen"`);
        assert.match(html, /fragments\/head-theme\s*::\s*themeBootstrap/, `${name} must include shared themeBootstrap`);
        assert.match(html, /\/css\/screen\/screen\.css/, `${name} must load screen.css`);
    }
});

test('04.4A catalog.html matches Figma 90:42 minimal header without explanatory subtitle', () => {
    assert.match(catalogHtml, /<h1 class="screen-catalog-title">Danh mục phim<\/h1>/);
    assert.doesNotMatch(catalogHtml, /screen-catalog-subtitle/, 'catalog.html should omit explanatory subtitle per Convention 3');
    assert.match(catalogHtml, /screen-catalog-grid/);
    assert.match(catalogHtml, /screen-card-episode-badge/);
});

test('04.4B detail.html implements Direction B hero, mobile disclosure, and unified discussion hooks', () => {
    assert.match(detailHtml, /class="screen-detail-title-row"/);
    assert.match(detailHtml, /id="screenDetailDisclosure"/);
    assert.match(detailHtml, /id="screenDetailInfoToggle"/);
    assert.match(detailHtml, /aria-controls="screenDetailInfoBody"/);
    assert.match(detailHtml, /aria-expanded="true"/, 'Mobile disclosure starts expanded for safe progressive enhancement');
    assert.match(detailHtml, /screen-action-btn--disabled/, 'Preserves disabled Theo dõi button');
    assert.match(detailHtml, /placeholder="Viết bình luận…"/, 'Uses unified Convention 12 discussion placeholder');
    assert.match(detailHtml, /\/js\/shared\/ephemeral-draft-store\.js/, 'Loads shared ephemeral draft store');
});

test('04.4C watch.html implements W1 header bar, adaptive lower layout with character rail, and preserves player/subtitle DOM order', () => {
    assert.match(watchHtml, /class="screen-watch-header-bar"/);
    assert.match(watchHtml, /screen-watch-lower-layout/);
    assert.match(watchHtml, /has-watch-characters/);
    assert.match(watchHtml, /class="screen-watch-lower-rail"/);
    assert.match(watchHtml, /id="screenWatchCharacters"/);
    assert.match(watchHtml, /placeholder="Viết bình luận…"/, 'Uses unified Convention 12 discussion placeholder');
    assert.match(watchHtml, /\/js\/shared\/ephemeral-draft-store\.js/, 'Loads shared ephemeral draft store');

    const substylePos = watchHtml.indexOf('id="screenPlayerSubtitleStyleSettings"');
    const hybridPos = watchHtml.indexOf('id="screenPlayerHybridSettings"');
    assert.ok(substylePos > 0 && hybridPos > substylePos, 'VSP-15: subtitle style settings must precede hybrid settings');
});

test('Stage04.4 screen.css layer is strictly scoped, bridges --page-bg, eliminates legacy blue leaks, and avoids overflow-x hacks', () => {
    const marker = 'UIUX-STAGE04.4 — PUBLIC SCREEN CINEMATIC PREMIUM DESIGN SYSTEM OVERLAY';
    const markerIdx = screenCss.indexOf(marker);
    assert.ok(markerIdx > 0, 'screen.css must contain the Stage04.4 design system layer');

    const commentStart = screenCss.lastIndexOf('/*', markerIdx);
    const stage044Css = screenCss.slice(commentStart >= 0 ? commentStart : markerIdx);
    const stage044Decls = stage044Css.replace(/\/\*[\s\S]*?\*\//g, '');

    assert.match(stage044Decls, /html\[data-module="screen"\]\[data-theme="dark"\][\s\S]*?--page-bg:\s*var\(--kl-bg-page\)/,
        'Must bridge --page-bg onto --kl-bg-page for both Light and Dark modes');
    assert.doesNotMatch(stage044Decls, /#1a73e8/i, 'Stage04.4 declarations must not reintroduce legacy #1a73e8 blue');
    assert.doesNotMatch(stage044Decls, /--kl-shell-/, 'Screen CSS must not override isolated Global Navbar --kl-shell-* tokens');
    assert.doesNotMatch(stage044Decls, /overflow-x:\s*hidden/i, 'Stage04.4 declarations must not mask layout overflow with overflow-x: hidden');
    assert.match(stage044Decls, /@media\s*\(prefers-reduced-motion:\s*reduce\)/, 'Must respect prefers-reduced-motion');
    assert.doesNotMatch(screenCss, /\.screen-watch-player-wrap:not\(\.is-enhanced\)[^{]*\.screen-player-poster/,
        'UXF1-10: never hide pre-play poster for unenhanced player wrapper');
});

test('screen-comments.js uses Vietnamese contextLabel="bình luận" and handles 409 Conflict delete-with-replies', () => {
    assert.doesNotMatch(screenCommentsJs, /contextLabel:\s*['"]screen['"]/, 'Must not leak English module key "screen" into report modal copy');
    assert.match(screenCommentsJs, /contextLabel:\s*['"]bình luận['"]/, 'Must pass Vietnamese contextLabel="bình luận" to CommentReportModal');
    assert.match(screenCommentsJs, /res\.status\s*===\s*409/, 'Must explicitly handle 409 Conflict during comment deletion');
    assert.match(screenCommentsJs, /Không thể xóa bình luận đã có phản hồi\./, 'Must expose clear Vietnamese fallback copy for 409 Conflict');
});

test('screen-comments.js runtime verify: 409 Conflict surfaces server message or Vietnamese fallback', async () => {
    const deleteBranchMatch = screenCommentsJs.match(/else if \(res && res\.status === 409\) \{[\s\S]*?showDiscussionError\(conflictMsg, d\);\s*\}/);
    assert.ok(deleteBranchMatch, '409 Conflict branch must exist');

    async function runBranch(res) {
        let captured = null;
        const fn = vm.runInNewContext(`(async function(res, showDiscussionError, d) {
            if (false) {}
            ${deleteBranchMatch[0]}
        })`);
        await fn(res, (msg) => { captured = msg; }, {});
        return captured;
    }

    const withServerMessage = await runBranch({
        status: 409,
        json: async () => ({ message: 'Bình luận đã có phản hồi nên không thể xóa.' }),
    });
    assert.equal(withServerMessage, 'Bình luận đã có phản hồi nên không thể xóa.');

    const withFallback = await runBranch({
        status: 409,
        json: async () => { throw new Error('no json'); },
    });
    assert.equal(withFallback, 'Không thể xóa bình luận đã có phản hồi.');
});

test('CORRECTIVE01: Stage04.4 player-wrap max-height excludes mini-player, fullscreen, and doc-pip without !important', () => {
    const marker = 'UIUX-STAGE04.4 — PUBLIC SCREEN CINEMATIC PREMIUM DESIGN SYSTEM OVERLAY';
    const commentStart = screenCss.lastIndexOf('/*', screenCss.indexOf(marker));
    const stage044Decls = screenCss.slice(commentStart).replace(/\/\*[\s\S]*?\*\//g, '');

    assert.doesNotMatch(stage044Decls, /!important/i, 'Stage04.4 CSS must not rely on blanket !important overrides');
    assert.match(
        stage044Decls,
        /html\[data-module="screen"\]\s+\.screen-watch-player-wrap:not\(\.is-mini-player\):not\(\.is-fullscreen\):not\(:fullscreen\):not\(\.is-doc-pip\)/,
        'Normal inline player max-height rule must explicitly exclude mini-player, fullscreen, and doc-pip states'
    );
    assert.doesNotMatch(
        stage044Decls,
        /html\[data-module="screen"\]\s+\.screen-watch-player-wrap\s*,\s*html\[data-module="screen"\]\s+\.screen-watch-stage-unavailable/,
        'Unscoped html[data-module="screen"] .screen-watch-player-wrap rule must not exist'
    );
    assert.match(
        stage044Decls,
        /@media\s*\(max-width:\s*440px\)[\s\S]*?\.screen-watch-player-wrap:not\(\.is-mini-player\):not\(\.is-doc-pip\):not\(\.is-fullscreen\):not\(:fullscreen\)\s+\.screen-player-settings-menu:not\(\[hidden\]\)/,
        'Portrait settings bottom sheet must exclude mini-player, doc-pip, and fullscreen'
    );
    assert.match(
        stage044Decls,
        /@media\s*\(max-height:\s*500px\)\s+and\s+\(orientation:\s*landscape\)[\s\S]*?\.screen-watch-player-wrap\.is-fullscreen:not\(\.is-mini-player\):not\(\.is-doc-pip\)/,
        'Landscape settings side drawer must not hijack desktop fine-pointer short windows or mini-player'
    );
});

test('CORRECTIVE01: Title Detail Direction B full-bleed backdrop & Watch Mobile compact single-row header', () => {
    const marker = 'UIUX-STAGE04.4 — PUBLIC SCREEN CINEMATIC PREMIUM DESIGN SYSTEM OVERLAY';
    const commentStart = screenCss.lastIndexOf('/*', screenCss.indexOf(marker));
    const stage044Decls = screenCss.slice(commentStart).replace(/\/\*[\s\S]*?\*\//g, '');

    assert.match(
        stage044Decls,
        /\.screen-detail-container:has\(\.screen-detail-hero\.has-backdrop\)\s*>\s*\.screen-detail-breadcrumb/,
        'Breadcrumb floats over flush backdrop only when .has-backdrop exists (preserving no-backdrop flow)'
    );
    assert.match(
        stage044Decls,
        /\.screen-detail-backdrop-wrap[\s\S]*?height:\s*480px;[\s\S]*?border-radius:\s*0;/,
        'Desktop Direction B backdrop spans full bleed (0px radius, 480px height)'
    );
    assert.match(
        stage044Decls,
        /@media\s*\(max-width:\s*767\.98px\)[\s\S]*?\.screen-watch-header-bar\s*\{[\s\S]*?flex-wrap:\s*nowrap;[\s\S]*?min-height:\s*44px;/,
        'Mobile Watch header uses compact single-row layout with 44px touch height'
    );
});
