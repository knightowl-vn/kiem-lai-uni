import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);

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

test('UD-12 / ODC-01: Mini-player completely removed across template, CSS, and JS while preserving PiP and Fullscreen', () => {
    const screenPlayerJsPath = path.join(REPO_ROOT, 'src', 'main', 'resources', 'static', 'js', 'screen', 'screen-player.js');
    const screenPlayerJs = fs.readFileSync(screenPlayerJsPath, 'utf8');

    assert.doesNotMatch(watchHtml, /id="screenPlayerMiniBtn"/, 'watch.html must not render removed Mini-player button');
    assert.doesNotMatch(watchHtml, /screen-player-mini-btn/, 'watch.html must not contain Mini-player button class');
    assert.match(watchHtml, /id="screenPlayerPipBtn"/, 'watch.html must retain the single Picture-in-Picture button');
    assert.match(watchHtml, /id="screenPlayerFullscreenBtn"/, 'watch.html must retain the separate Fullscreen button');

    assert.doesNotMatch(screenCss, /\.is-mini-player\b/, 'screen.css must not retain obsolete .is-mini-player rules');
    assert.doesNotMatch(screenCss, /\.screen-player-mini-placeholder\b/, 'screen.css must not retain obsolete mini-player placeholder');
    assert.match(screenCss, /\.screen-player-pip-placeholder\b/, 'screen.css must preserve Document PiP placeholder');
    assert.match(screenCss, /\.screen-watch-player-wrap\.is-doc-pip\b/, 'screen.css must preserve Document PiP stage geometry');

    assert.doesNotMatch(screenPlayerJs, /\bsetMiniPlayerActive\b|\btoggleMiniPlayer\b|\bisMiniPlayer\b|screenPlayerMiniBtn/,
        'screen-player.js must not retain obsolete Mini-player state, toggle, or shortcut code');
    assert.match(screenPlayerJs, /\btogglePip\b/, 'screen-player.js must preserve PiP toggle');
    assert.match(screenPlayerJs, /\btoggleFullscreen\b/, 'screen-player.js must preserve Fullscreen toggle');
});

test('CORRECTIVE01 + VISUAL-FIDELITY: Stage04.4 player-wrap excludes fullscreen/doc-pip without !important and bridges shared discussion tokens', () => {
    const marker = 'UIUX-STAGE04.4 — PUBLIC SCREEN CINEMATIC PREMIUM DESIGN SYSTEM OVERLAY';
    const commentStart = screenCss.lastIndexOf('/*', screenCss.indexOf(marker));
    const stage044Decls = screenCss.slice(commentStart).replace(/\/\*[\s\S]*?\*\//g, '');

    assert.doesNotMatch(stage044Decls, /!important/i, 'Stage04.4 CSS must not rely on blanket !important overrides');
    assert.match(
        stage044Decls,
        /html\[data-module="screen"\]\s+\.screen-watch-player-wrap:not\(\.is-fullscreen\):not\(:fullscreen\):not\(\.is-doc-pip\)/,
        'Normal inline player max-height rule must explicitly exclude fullscreen and doc-pip states'
    );
    assert.doesNotMatch(
        stage044Decls,
        /html\[data-module="screen"\]\s+\.screen-watch-player-wrap\s*,\s*html\[data-module="screen"\]\s+\.screen-watch-stage-unavailable/,
        'Unscoped html[data-module="screen"] .screen-watch-player-wrap rule must not exist'
    );
    assert.match(
        stage044Decls,
        /@media\s*\(max-width:\s*440px\)[\s\S]*?\.screen-watch-player-wrap:not\(\.is-doc-pip\):not\(\.is-fullscreen\):not\(:fullscreen\)\s+\.screen-player-settings-menu:not\(\[hidden\]\)/,
        'Portrait settings bottom sheet must exclude doc-pip and fullscreen'
    );
    assert.match(
        stage044Decls,
        /@media\s*\(max-height:\s*500px\)\s+and\s+\(orientation:\s*landscape\)[\s\S]*?\.screen-watch-player-wrap\.is-fullscreen:not\(\.is-doc-pip\)/,
        'Landscape settings side drawer must not hijack desktop fine-pointer short windows'
    );
    assert.match(stage044Decls, /--reader-surface:\s*var\(--kl-bg-surface\)/, 'Must bridge shared comments.css --reader-surface token');
    assert.match(stage044Decls, /\.kl-reaction-trigger\.has-reaction/, 'Must style actual .has-reaction state set by interaction-reactions.js');
    assert.match(stage044Decls, /\.screen-thread-replies:empty\s*\{\s*display:\s*none;/, 'Must suppress empty reply container gap');
    assert.match(stage044Decls, /grid-template-areas:[\s\S]*?"primary rail"[\s\S]*?"discussion rail"/, 'Desktop Watch lower band uses named grid areas for rail alignment');
    assert.ok(
        watchHtml.indexOf('/css/shared/comments.css') < watchHtml.indexOf('/css/screen/screen.css'),
        'watch.html must load screen.css after shared comments.css so Screen overrides take effect cleanly'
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

test('OWNER-UAT-CORRECTIVE01: Title Detail and Watch character grids use borderless circular avatars with centered names', () => {
    const marker = 'UIUX-STAGE04.4 — PUBLIC SCREEN CINEMATIC PREMIUM DESIGN SYSTEM OVERLAY';
    const commentStart = screenCss.lastIndexOf('/*', screenCss.indexOf(marker));
    const stage044Decls = screenCss.slice(commentStart).replace(/\/\*[\s\S]*?\*\//g, '');

    assert.match(stage044Decls, /html\[data-module="screen"\]\s+\.screen-character-card\s*\{[\s\S]*?flex-direction:\s*column;[\s\S]*?text-align:\s*center;[\s\S]*?background:\s*transparent;/,
        'Title Detail character items must be vertical borderless transparent items');
    assert.match(stage044Decls, /html\[data-module="screen"\]\s+\.screen-character-avatar\s*\{[\s\S]*?width:\s*64px;[\s\S]*?height:\s*64px;[\s\S]*?border-radius:\s*999px;/,
        'Title Detail desktop avatars must be 64px circles');
    assert.match(stage044Decls, /html\[data-module="screen"\]\s+\.screen-character-card-name\s*\{[\s\S]*?text-align:\s*center;/,
        'Title Detail character names must be centered underneath circular avatars');
    assert.match(stage044Decls, /@media\s*\(max-width:\s*767\.98px\)[\s\S]*?html\[data-module="screen"\]\s+\.screen-character-avatar\s*\{[\s\S]*?width:\s*52px;[\s\S]*?height:\s*52px;/,
        'Title Detail mobile avatars must scale cleanly to 52px circles');
    assert.match(stage044Decls, /html\[data-module="screen"\]\s+\.screen-watch-lower-rail\s+\.screen-character-avatar\s*\{[\s\S]*?width:\s*48px;[\s\S]*?height:\s*48px;/,
        'Watch desktop character avatars must be 48px circles');
    assert.match(stage044Decls, /@media\s*\(max-width:\s*767\.98px\)[\s\S]*?html\[data-module="screen"\]\s+\.screen-watch-lower-rail\s+\.screen-character-avatar\s*\{[\s\S]*?width:\s*44px;[\s\S]*?height:\s*44px;/,
        'Watch mobile character strip avatars must be 44px circles');
});

test('OWNER-UAT-CORRECTIVE01: Watch template renders complete movie overview, mobile peer disclosures, and 5-row hierarchical Player Settings Hub', () => {
    assert.match(watchHtml, /id="screenWatchTitleOverview"/);
    assert.match(watchHtml, /titleAiringStatusDisplayName/);
    assert.match(watchHtml, /watchView\.titleSynopsis/);
    assert.match(watchHtml, /watchView\.entrySynopsis/);
    assert.match(watchHtml, /id="screenWatchMobileDisclosures"/);
    assert.match(watchHtml, /id="screenWatchMobileInfoTab"/);
    assert.match(watchHtml, /id="screenWatchMobileCharactersTab"/);
    assert.match(watchHtml, /data-mobile-watch-panel="none"/);
    assert.doesNotMatch(watchHtml, /screenWatchFranchise|franchise-selector/i, 'Must not fabricate future franchise selector');

    const qPos = watchHtml.indexOf('id="screenPlayerSettingsRowQuality"');
    const aPos = watchHtml.indexOf('id="screenPlayerSettingsRowAudio"');
    const sPos = watchHtml.indexOf('id="screenPlayerSettingsRowSubtitles"');
    const spPos = watchHtml.indexOf('id="screenPlayerSettingsRowSpeed"');
    const stPos = watchHtml.indexOf('id="screenPlayerSettingsRowSubtitleStyle"');
    assert.ok(qPos > 0 && aPos > qPos && sPos > aPos && spPos > sPos && stPos > spPos,
        'Settings Hub rows must be in exact Figma order: Chất lượng -> Âm thanh -> Phụ đề -> Tốc độ phát -> Kiểu phụ đề');
    assert.match(watchHtml, /id="screenPlayerSettingsCloseBtn"/);
    assert.match(watchHtml, /id="screenPlayerSpeedSubmenu"/);
    assert.match(watchHtml, /id="screenPlayerQualitySingleNote"/);

    // Guard against percentage max-height collapsing settings menu inside 34px settings-wrap
    assert.doesNotMatch(screenCss, /\.screen-player-settings-menu\s*\{[^}]*max-height:\s*[^;]*100%/,
        'Desktop settings popover must use viewport-relative max-height, never % of its 34px trigger wrapper');
});

test('OWNER-UAT-CORRECTIVE01 Runtime: Hierarchical Player Settings navigation, Escape two-step, Back focus, capability sync & Subtitle Style state', () => {
    const ScreenPlayer = require(path.join(REPO_ROOT, 'src', 'main', 'resources', 'static', 'js', 'screen', 'screen-player.js'));
    const ScreenPlayerHls = require(path.join(REPO_ROOT, 'src', 'main', 'resources', 'static', 'js', 'screen', 'screen-player-hls.js'));

    let focusedElement = null;
    function createEl(tag, attrs = {}, text = '') {
        const listeners = {};
        const attributes = { ...attrs };
        const classSet = new Set((attrs.class || '').split(/\s+/).filter(Boolean));
        const children = [];
        const el = {
            tagName: tag.toUpperCase(),
            id: attrs.id || '',
            style: {},
            children,
            parentNode: null,
            hidden: 'hidden' in attributes,
            disabled: 'disabled' in attributes,
            textContent: text,
            classList: {
                add: (c) => classSet.add(c),
                remove: (c) => classSet.delete(c),
                contains: (c) => classSet.has(c),
                toggle: (c, force) => {
                    if (force === undefined) {
                        if (classSet.has(c)) { classSet.delete(c); return false; }
                        classSet.add(c); return true;
                    }
                    if (force) { classSet.add(c); return true; }
                    classSet.delete(c); return false;
                }
            },
            get className() { return Array.from(classSet).join(' '); },
            set className(v) {
                classSet.clear();
                String(v || '').split(/\s+/).filter(Boolean).forEach(c => classSet.add(c));
            },
            getAttribute: (k) => (k in attributes ? attributes[k] : null),
            setAttribute: (k, v) => {
                attributes[k] = String(v);
                if (k === 'id') el.id = String(v);
                if (k === 'hidden') el.hidden = true;
            },
            removeAttribute: (k) => {
                delete attributes[k];
                if (k === 'hidden') el.hidden = false;
            },
            hasAttribute: (k) => k in attributes,
            appendChild: (child) => {
                child.parentNode = el;
                children.push(child);
                return child;
            },
            replaceChildren: (...nodes) => {
                children.length = 0;
                for (const n of nodes) {
                    n.parentNode = el;
                    children.push(n);
                }
            },
            contains: (other) => {
                let cur = other;
                while (cur) {
                    if (cur === el) return true;
                    cur = cur.parentNode;
                }
                return false;
            },
            closest: (sel) => {
                let cur = el;
                while (cur) {
                    if (matches(cur, sel)) return cur;
                    cur = cur.parentNode;
                }
                return null;
            },
            querySelector: (sel) => {
                const all = el.querySelectorAll(sel);
                return all.length ? all[0] : null;
            },
            querySelectorAll: (sel) => {
                const res = [];
                (function walk(node) {
                    for (const c of node.children) {
                        if (matches(c, sel)) res.push(c);
                        walk(c);
                    }
                })(el);
                return res;
            },
            addEventListener: (type, fn) => {
                listeners[type] = listeners[type] || [];
                listeners[type].push(fn);
            },
            removeEventListener: (type, fn) => {
                if (listeners[type]) listeners[type] = listeners[type].filter(h => h !== fn);
            },
            dispatchEvent: (evt) => {
                const e = typeof evt === 'string' ? { type: evt } : evt;
                e.target = e.target || el;
                e.currentTarget = el;
                e.preventDefault = e.preventDefault || (() => { e.defaultPrevented = true; });
                e.stopPropagation = e.stopPropagation || (() => { e.propagationStopped = true; });
                let cur = el;
                while (cur && !e.propagationStopped) {
                    const hs = cur._listeners[e.type] ? [...cur._listeners[e.type]] : [];
                    for (const h of hs) h(e);
                    cur = cur.parentNode;
                }
            },
            focus: () => { focusedElement = el; },
            _listeners: listeners
        };
        return el;
    }

    function matches(el, selector) {
        for (const rawPart of selector.split(',')) {
            const sel = rawPart.trim();
            if (!sel) continue;
            if (sel.startsWith('#') && el.id === sel.slice(1)) return true;
            if (sel.startsWith('.') && el.classList.contains(sel.slice(1))) return true;
            if (/^[a-zA-Z0-9]+$/.test(sel) && el.tagName === sel.toUpperCase()) return true;
            const attrMatch = sel.match(/^\[([a-zA-Z0-9_-]+)(?:="([^"]*)")?\]$/);
            if (attrMatch) {
                const val = el.getAttribute(attrMatch[1]);
                if (attrMatch[2] === undefined ? val !== null : val === attrMatch[2]) return true;
            }
            const tagAttr = sel.match(/^([a-zA-Z0-9_-]+)\[([a-zA-Z0-9_-]+)="([^"]*)"\]$/);
            if (tagAttr && el.tagName === tagAttr[1].toUpperCase() && el.getAttribute(tagAttr[2]) === tagAttr[3]) return true;
            const classAttr = sel.match(/^\.([a-zA-Z0-9_-]+)\[([a-zA-Z0-9_-]+)(?:="([^"]*)")?\]$/);
            if (classAttr && el.classList.contains(classAttr[1])) {
                const v = el.getAttribute(classAttr[2]);
                if (classAttr[3] === undefined ? v !== null : v === classAttr[3]) return true;
            }
            if (sel === 'button:not([disabled])' && el.tagName === 'BUTTON' && !el.disabled) return true;
            if (sel === 'button.is-active' && el.tagName === 'BUTTON' && el.classList.contains('is-active')) return true;
            if (sel === '.screen-player-speed-option.is-active' && el.classList.contains('screen-player-speed-option') && el.classList.contains('is-active')) return true;
            if (sel === '.screen-player-option.is-active' && el.classList.contains('screen-player-option') && el.classList.contains('is-active')) return true;
        }
        return false;
    }

    const byId = {};
    function reg(el) { if (el.id) byId[el.id] = el; return el; }

    const wrap = reg(createEl('div', { id: 'screenPlayerWrap', class: 'screen-watch-player-wrap', 'data-entry-id': 'ep-1' }));
    const video = reg(createEl('video', { id: 'screenWatchVideo', class: 'screen-watch-video' }));
    video.playbackRate = 1;
    video.paused = true;
    video.duration = 1200;
    video.currentTime = 0;
    video.play = () => Promise.resolve();
    video.pause = () => {};
    video.load = () => {};
    video.textTracks = [];
    const errorBox = reg(createEl('div', { id: 'screenPlayerError', class: 'screen-watch-player-error', hidden: '' }));
    const errorMsg = reg(createEl('p', { id: 'screenPlayerErrorMessage' }));
    const retryBtn = reg(createEl('button', { id: 'screenPlayerRetryBtn' }));
    const controls = reg(createEl('div', { id: 'screenPlayerControls', class: 'screen-player-controls' }));
    const settingsWrap = reg(createEl('div', { id: 'screenPlayerSettingsWrap' }));
    const settingsBtn = reg(createEl('button', { id: 'screenPlayerSettingsBtn', 'aria-expanded': 'false' }));
    const settingsMenu = reg(createEl('div', {
        id: 'screenPlayerSettingsMenu',
        class: 'screen-player-settings-menu',
        hidden: '',
        'data-active-view': 'hub'
    }));
    const closeBtn = reg(createEl('button', { id: 'screenPlayerSettingsCloseBtn' }));
    const hub = reg(createEl('div', { id: 'screenPlayerSettingsHub', class: 'screen-player-settings-hub', 'data-settings-view': 'hub' }));

    const hubQualityRow = reg(createEl('button', { id: 'screenPlayerSettingsRowQuality', 'data-settings-nav': 'quality', hidden: '' }));
    const hubQualityVal = reg(createEl('span', { id: 'screenPlayerSettingsValueQuality' }, 'Tự động'));
    hubQualityRow.appendChild(hubQualityVal);

    const hubAudioRow = reg(createEl('button', { id: 'screenPlayerSettingsRowAudio', 'data-settings-nav': 'audio', hidden: '' }));
    const hubAudioVal = reg(createEl('span', { id: 'screenPlayerSettingsValueAudio' }, 'Mặc định'));
    hubAudioRow.appendChild(hubAudioVal);

    const hubSubRow = reg(createEl('button', { id: 'screenPlayerSettingsRowSubtitles', 'data-settings-nav': 'subtitles', hidden: '' }));
    const hubSubVal = reg(createEl('span', { id: 'screenPlayerSettingsValueSubtitles' }, 'Tắt'));
    hubSubRow.appendChild(hubSubVal);

    const hubSpeedRow = reg(createEl('button', { id: 'screenPlayerSettingsRowSpeed', 'data-settings-nav': 'speed' }));
    const speedBadge = reg(createEl('span', { id: 'screenPlayerSettingsSpeedBadge' }, '1x'));
    hubSpeedRow.appendChild(speedBadge);

    const hubStyleRow = reg(createEl('button', { id: 'screenPlayerSettingsRowSubtitleStyle', 'data-settings-nav': 'subtitle-style' }));
    const hubStyleVal = reg(createEl('span', { id: 'screenPlayerSettingsValueSubtitleStyle' }, 'Mặc định'));
    hubStyleRow.appendChild(hubStyleVal);

    hub.appendChild(hubQualityRow);
    hub.appendChild(hubAudioRow);
    hub.appendChild(hubSubRow);
    hub.appendChild(hubSpeedRow);
    hub.appendChild(hubStyleRow);

    const speedSubmenu = reg(createEl('div', { id: 'screenPlayerSpeedSubmenu', 'data-settings-panel': 'speed', hidden: '' }));
    const speedBackBtn = reg(createEl('button', { 'data-settings-back': 'hub' }, 'Tốc độ phát'));
    const speedOptList = reg(createEl('div', { class: 'screen-player-settings-speed-options' }));
    const speedOpt1 = reg(createEl('button', { class: 'screen-player-speed-option is-active', 'data-speed': '1' }, '1×'));
    const speedOpt15 = reg(createEl('button', { class: 'screen-player-speed-option', 'data-speed': '1.5' }, '1.5×'));
    speedOptList.appendChild(speedOpt1);
    speedOptList.appendChild(speedOpt15);
    speedSubmenu.appendChild(speedBackBtn);
    speedSubmenu.appendChild(speedOptList);

    const subSubmenu = reg(createEl('div', { id: 'screenPlayerSubtitleSettings', 'data-settings-panel': 'subtitles', hidden: '' }));
    const subBackBtn = reg(createEl('button', { 'data-settings-back': 'hub' }, 'Phụ đề'));
    const subOptions = reg(createEl('div', { id: 'screenPlayerSubtitleOptions' }));
    subSubmenu.appendChild(subBackBtn);
    subSubmenu.appendChild(subOptions);

    const styleSubmenu = reg(createEl('div', { id: 'screenPlayerSubtitleStyleSettings', 'data-settings-panel': 'subtitle-style', hidden: '' }));
    const styleBackBtn = reg(createEl('button', { 'data-settings-back': 'hub' }, 'Kiểu phụ đề'));
    const styleSizeLarge = reg(createEl('button', { 'data-sub-size': 'large' }, 'Lớn'));
    const styleResetBtn = reg(createEl('button', { id: 'screenPlayerSubtitleStyleResetBtn' }, 'Khôi phục mặc định phim'));
    styleSubmenu.appendChild(styleBackBtn);
    styleSubmenu.appendChild(styleSizeLarge);
    styleSubmenu.appendChild(styleResetBtn);

    const hybridWrap = reg(createEl('div', { id: 'screenPlayerHybridSettings', hidden: '' }));
    const qualitySection = reg(createEl('div', { id: 'screenPlayerQualitySection', 'data-settings-panel': 'quality', hidden: '' }));
    const qualityBackBtn = reg(createEl('button', { 'data-settings-back': 'hub' }, 'Chất lượng'));
    const qualityOptions = reg(createEl('div', { id: 'screenPlayerQualityOptions' }));
    const qualitySingleNote = reg(createEl('div', { id: 'screenPlayerQualitySingleNote', hidden: '' }));
    qualitySection.appendChild(qualityBackBtn);
    qualitySection.appendChild(qualityOptions);
    qualitySection.appendChild(qualitySingleNote);

    const audioSection = reg(createEl('div', { id: 'screenPlayerAudioSection', 'data-settings-panel': 'audio', hidden: '' }));
    const audioBackBtn = reg(createEl('button', { 'data-settings-back': 'hub' }, 'Âm thanh'));
    const audioOptions = reg(createEl('div', { id: 'screenPlayerAudioOptions' }));
    audioSection.appendChild(audioBackBtn);
    audioSection.appendChild(audioOptions);

    hybridWrap.appendChild(qualitySection);
    hybridWrap.appendChild(audioSection);

    settingsMenu.appendChild(closeBtn);
    settingsMenu.appendChild(hub);
    settingsMenu.appendChild(speedSubmenu);
    settingsMenu.appendChild(subSubmenu);
    settingsMenu.appendChild(styleSubmenu);
    settingsMenu.appendChild(hybridWrap);

    settingsWrap.appendChild(settingsBtn);
    settingsWrap.appendChild(settingsMenu);
    controls.appendChild(settingsWrap);
    wrap.appendChild(video);
    wrap.appendChild(controls);
    wrap.appendChild(errorBox);
    errorBox.appendChild(errorMsg);
    errorBox.appendChild(retryBtn);

    const docListeners = {};
    const mockDoc = {
        getElementById: (id) => byId[id] || null,
        querySelector: (sel) => wrap.querySelector(sel),
        querySelectorAll: (sel) => wrap.querySelectorAll(sel),
        createElement: (t) => createEl(t),
        addEventListener: (type, fn) => {
            docListeners[type] = docListeners[type] || [];
            docListeners[type].push(fn);
        },
        removeEventListener: (type, fn) => {
            if (docListeners[type]) docListeners[type] = docListeners[type].filter(h => h !== fn);
        },
        dispatchDocEvent: (evt) => {
            const hs = docListeners[evt.type] ? [...docListeners[evt.type]] : [];
            for (const h of hs) h(evt);
        },
        body: createEl('body')
    };

    const instance = ScreenPlayer.init(mockDoc);
    assert.ok(instance, 'ScreenPlayer must initialize hierarchical settings fixture');

    // 1. Default state: closed, hub active, unavailable dynamic rows hidden
    assert.equal(settingsMenu.hidden, true);
    assert.equal(hubQualityRow.hidden, true, 'Empty Quality row hidden');
    assert.equal(hubAudioRow.hidden, true, 'Empty Audio row hidden');
    assert.equal(hubSubRow.hidden, true, 'Empty Subtitles row hidden');
    assert.equal(hubSpeedRow.hidden, false, 'Speed row visible');
    assert.equal(hubStyleRow.hidden, false, 'Subtitle Style row visible');

    // 2. Open settings -> starts at Hub with all submenus marked aria-hidden="true"
    settingsBtn.dispatchEvent({ type: 'click' });
    assert.equal(settingsMenu.hidden, false);
    assert.equal(settingsMenu.getAttribute('data-active-view'), 'hub');
    assert.equal(instance.getSettingsView(), 'hub');
    assert.equal(hub.getAttribute('aria-hidden'), 'false');
    assert.equal(speedSubmenu.getAttribute('aria-hidden'), 'true');
    assert.equal(styleSubmenu.getAttribute('aria-hidden'), 'true');

    // 3. Navigate Hub -> Speed -> select 1.5x (keeps menu open, syncs hub badge)
    hubSpeedRow.dispatchEvent({ type: 'click' });
    assert.equal(settingsMenu.getAttribute('data-active-view'), 'speed');
    assert.equal(hub.getAttribute('aria-hidden'), 'true');
    assert.equal(speedSubmenu.getAttribute('aria-hidden'), 'false');
    speedOpt15.dispatchEvent({ type: 'click' });
    assert.equal(video.playbackRate, 1.5);
    assert.equal(speedBadge.textContent, '1.5x');
    assert.equal(settingsMenu.hidden, false, 'Hierarchical settings stay open after speed selection');

    // 4. Two-step Escape: submenu -> hub (open), then hub -> closed + restores trigger focus
    speedOpt15.dispatchEvent({ type: 'keydown', key: 'Escape', target: speedOpt15, preventDefault() {} });
    assert.equal(settingsMenu.hidden, false, 'First Escape returns from submenu to hub');
    assert.equal(settingsMenu.getAttribute('data-active-view'), 'hub');
    assert.equal(focusedElement, hubSpeedRow, 'Returning to hub restores focus to originating hub row');

    hubSpeedRow.dispatchEvent({ type: 'keydown', key: 'Escape', target: hubSpeedRow, preventDefault() {} });
    assert.equal(settingsMenu.hidden, true, 'Second Escape closes settings menu');
    assert.equal(focusedElement, settingsBtn, 'Closing settings menu restores focus to trigger button');

    // 5. Populate Quality (multi-tier), Audio, and Subtitles via syncSettingsCapabilities (HLS bridge contract)
    instance.syncSettingsCapabilities({
        quality: { available: true, label: 'Tự động (1080p)' },
        audio: { available: true, label: 'Tiếng Việt' },
        subtitles: { available: true, label: 'Tiếng Việt' }
    });

    settingsBtn.dispatchEvent({ type: 'click' });
    assert.equal(hubQualityRow.hidden, false, 'Multi-tier Quality row shown');
    assert.equal(hubQualityVal.textContent, 'Tự động (1080p)');
    assert.equal(hubAudioRow.hidden, false, 'Audio row shown');
    assert.equal(hubAudioVal.textContent, 'Tiếng Việt');
    assert.equal(hubSubRow.hidden, false, 'Subtitles row shown');
    assert.equal(hubSubVal.textContent, 'Tiếng Việt');

    // Navigate Hub -> Quality, then Back restores hubQualityRow focus
    hubQualityRow.dispatchEvent({ type: 'click' });
    assert.equal(settingsMenu.getAttribute('data-active-view'), 'quality');
    assert.equal(qualitySection.getAttribute('aria-hidden'), 'false');
    assert.equal(audioSection.getAttribute('aria-hidden'), 'true');
    qualityBackBtn.dispatchEvent({ type: 'click' });
    assert.equal(settingsMenu.getAttribute('data-active-view'), 'hub');
    assert.equal(focusedElement, hubQualityRow);

    // 6. Capability loss while in 'quality' falls back cleanly to 'hub'
    hubQualityRow.dispatchEvent({ type: 'click' });
    assert.equal(settingsMenu.getAttribute('data-active-view'), 'quality');
    instance.syncSettingsCapabilities({
        quality: { available: false, label: 'Tự động' }
    });
    assert.equal(settingsMenu.getAttribute('data-active-view'), 'hub');
    assert.equal(hubQualityRow.hidden, true);

    // 7. Mobile sheet close button closes cleanly and restores trigger focus
    closeBtn.dispatchEvent({ type: 'click' });
    assert.equal(settingsMenu.hidden, true);
    assert.equal(focusedElement, settingsBtn);

    // 8. Rapid open/close/reopen always opens cleanly at 'hub'
    for (let i = 0; i < 4; i++) {
        settingsBtn.dispatchEvent({ type: 'click' });
        assert.equal(settingsMenu.hidden, false);
        assert.equal(settingsMenu.getAttribute('data-active-view'), 'hub');
        settingsBtn.dispatchEvent({ type: 'click' });
        assert.equal(settingsMenu.hidden, true);
    }

    assert.equal(typeof ScreenPlayerHls.init, 'function', 'ScreenPlayerHls exports intact');
    instance.destroy();
});
