import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const Core = require('../../../main/resources/static/js/screen/screen-webvtt-formatter-core.js');
const EditingCore = require('../../../main/resources/static/js/screen/screen-webvtt-editing-core.js');
const DraftStore = require('../../../main/resources/static/js/screen/screen-webvtt-draft-store.js');
const PresetStore = require('../../../main/resources/static/js/screen/screen-webvtt-preset-store.js');
const StageApi = require('../../../main/resources/static/js/screen/screen-video-subtitle-stage.js');
const Prefs = require('../../../main/resources/static/js/screen/screen-subtitle-preferences.js');
const AdminFormatter = require('../../../main/resources/static/js/screen/screen-admin-subtitle-formatter.js');

const STATIC_FONTS_DIR = path.resolve(process.cwd(), 'src/main/resources/static/css/screen/fonts');
const SUBTITLE_FONTS_CSS = path.resolve(process.cwd(), 'src/main/resources/static/css/screen/screen-subtitle-fonts.css');

const SAMPLE_EP1_VTT = [
    'WEBVTT',
    '',
    'NOTE Episode 1 representative multi-cue fixture',
    '',
    '00:04:17.000 --> 00:04:19.500 line:25%,start position:8%,line-left align:start size:40%',
    'Trần',
    '<b>Bình</b>',
    'An',
    '',
    '00:04:17.000 --> 00:04:19.500 line:52%,center position:8%,line-left align:start size:45%',
    'Thiếu niên <c.note>tiểu trấn</c>',
    '',
    '00:04:17.000 --> 00:04:19.500 line:88%,end position:50% align:center size:88%',
    'Kiếm khí dài ba vạn dặm, <i>Ninh Diêu</i> nhìn về phương xa.',
    ''
].join('\n');

function createFakeIndexedDb() {
    const dbs = new Map();
    return {
        open(name) {
            const req = { result: null, error: null, onupgradeneeded: null, onsuccess: null, onerror: null, onblocked: null };
            queueMicrotask(() => {
                let stores = dbs.get(name);
                const needsUpgrade = !stores;
                if (!stores) {
                    stores = new Map();
                    dbs.set(name, stores);
                }
                const db = {
                    objectStoreNames: { contains: (s) => stores.has(s) },
                    createObjectStore(storeName, opts) {
                        const meta = { keyPath: opts.keyPath, rows: new Map(), indexes: new Map() };
                        stores.set(storeName, meta);
                        return {
                            indexNames: { contains: (n) => meta.indexes.has(n) },
                            createIndex(idxName, idxKey) { meta.indexes.set(idxName, idxKey); }
                        };
                    },
                    transaction(storeName) {
                        const tx = { oncomplete: null, onerror: null, onabort: null, error: null, aborted: false };
                        const meta = stores.get(storeName);
                        const scheduleDone = () => queueMicrotask(() => {
                            if (tx.aborted) { if (tx.onabort) tx.onabort(); }
                            else if (tx.oncomplete) tx.oncomplete();
                        });
                        tx.abort = () => { tx.aborted = true; };
                        tx.objectStore = () => ({
                            get(key) {
                                const r = { result: undefined, onsuccess: null, onerror: null };
                                queueMicrotask(() => {
                                    r.result = meta.rows.has(key) ? JSON.parse(JSON.stringify(meta.rows.get(key))) : undefined;
                                    if (r.onsuccess) r.onsuccess();
                                    scheduleDone();
                                });
                                return r;
                            },
                            put(val) {
                                meta.rows.set(val[meta.keyPath], JSON.parse(JSON.stringify(val)));
                                return { onsuccess: null, onerror: null };
                            },
                            delete(key) {
                                meta.rows.delete(key);
                                return { onsuccess: null, onerror: null };
                            },
                            index(idxName) {
                                const idxKey = meta.indexes.get(idxName);
                                return {
                                    getAll(filterVal) {
                                        const r = { result: [], onsuccess: null, onerror: null };
                                        queueMicrotask(() => {
                                            const matched = [];
                                            for (const v of meta.rows.values()) {
                                                if (filterVal === undefined || v[idxKey] === filterVal) {
                                                    matched.push(JSON.parse(JSON.stringify(v)));
                                                }
                                            }
                                            r.result = matched;
                                            if (r.onsuccess) r.onsuccess();
                                            scheduleDone();
                                        });
                                        return r;
                                    }
                                };
                            }
                        });
                        return tx;
                    },
                    close() {}
                };
                req.result = db;
                if (needsUpgrade && typeof req.onupgradeneeded === 'function') {
                    req.onupgradeneeded({ target: { result: db, transaction: { objectStore: (s) => db.createObjectStore(s, { keyPath: 'storageKey' }) } } });
                }
                if (typeof req.onsuccess === 'function') req.onsuccess();
            });
            return req;
        }
    };
}

function createFakeEl(tagName, id = '') {
    const attrs = new Map();
    const classes = new Set();
    const listeners = new Map();
    const children = [];
    const el = {
        tagName: String(tagName || 'DIV').toUpperCase(),
        id,
        value: '',
        checked: false,
        indeterminate: false,
        disabled: false,
        hidden: false,
        textContent: '',
        title: '',
        placeholder: '',
        style: {
            display: '',
            setProperty(k, v) { this[k] = v; }
        },
        dataset: {},
        children,
        parentNode: null,
        clientWidth: 640,
        clientHeight: 360,
        classList: {
            add(c) { classes.add(c); },
            remove(c) { classes.delete(c); },
            toggle(c, force) {
                if (force === undefined) {
                    if (classes.has(c)) classes.delete(c); else classes.add(c);
                } else if (force) classes.add(c); else classes.delete(c);
            },
            contains(c) { return classes.has(c); }
        },
        setAttribute(k, v) { attrs.set(k, String(v)); if (k === 'id') el.id = String(v); },
        getAttribute(k) { return attrs.has(k) ? attrs.get(k) : null; },
        removeAttribute(k) { attrs.delete(k); },
        addEventListener(ev, fn) {
            if (!listeners.has(ev)) listeners.set(ev, []);
            listeners.get(ev).push(fn);
        },
        removeEventListener(ev, fn) {
            const arr = listeners.get(ev);
            if (!arr) return;
            const i = arr.indexOf(fn);
            if (i >= 0) arr.splice(i, 1);
        },
        dispatchEvent(evt) {
            const arr = (listeners.get(evt.type) || []).slice();
            for (const fn of arr) fn({ target: el, currentTarget: el, preventDefault() {}, stopPropagation() {}, ...evt });
        },
        appendChild(ch) {
            ch.parentNode = el;
            children.push(ch);
            return ch;
        },
        insertBefore(ch, ref) {
            ch.parentNode = el;
            const idx = ref ? children.indexOf(ref) : -1;
            if (idx < 0) children.push(ch);
            else children.splice(idx, 0, ch);
            return ch;
        },
        removeChild(ch) {
            const idx = children.indexOf(ch);
            if (idx >= 0) { children.splice(idx, 1); ch.parentNode = null; }
            return ch;
        },
        replaceChildren(...nodes) {
            children.length = 0;
            for (const n of nodes) el.appendChild(n);
        },
        querySelectorAll() { return []; },
        querySelector() { return null; },
        getBoundingClientRect() {
            return { left: 0, top: 0, width: el.clientWidth, height: el.clientHeight, right: el.clientWidth, bottom: el.clientHeight };
        },
        focus() {}
    };
    return el;
}

function createAdminStudioHarness({ initialVtt = SAMPLE_EP1_VTT, fontLoadDelay = false } = {}) {
    const byId = new Map();
    const reg = (tag, id) => {
        const el = createFakeEl(tag, id);
        byId.set(id, el);
        return el;
    };

    const modal = reg('div', 'subtitleFormatterModal');
    const rootSec = reg('div', 'hybridTracksSection');
    rootSec.setAttribute('data-title-id', 'title-1');
    rootSec.setAttribute('data-entry-id', 'entry-1');
    rootSec.setAttribute('data-account-id', 'acct-admin-1');

    const videoEl = reg('video', 'vttFmtPreviewVideo');
    videoEl.videoWidth = 1920;
    videoEl.videoHeight = 1080;
    videoEl.duration = 600;
    videoEl.currentTime = 258; // 00:04:18
    videoEl.paused = true;
    videoEl.pause = () => { videoEl.paused = true; };
    videoEl.play = () => { videoEl.paused = false; return Promise.resolve(); };
    videoEl.load = () => {};
    videoEl.textTracks = [];

    const vp = reg('div', 'vttFmtVideoViewport');
    vp.clientWidth = 640;
    vp.clientHeight = 360;
    reg('div', 'vttFmtPreviewStageBox');
    reg('div', 'vttFmtPositionOverlay');
    const posFrame = reg('div', 'vttFmtPosFrame');
    posFrame.clientWidth = 640;
    posFrame.clientHeight = 360;
    posFrame.setPointerCapture = () => {};
    posFrame.releasePointerCapture = () => {};
    reg('div', 'vttFmtPosGuides');
    reg('div', 'vttFmtPosPeerLayer');
    const posHandle = reg('div', 'vttFmtPosHandle');
    reg('span', 'vttFmtPosHandleTag');
    reg('span', 'vttFmtPosHandleDot');
    reg('button', 'vttFmtVisualPosToggle');
    reg('div', 'vttFmtVisualPosBar');
    reg('span', 'vttFmtVisualPosTarget');
    reg('span', 'vttFmtVisualPosReadout');
    reg('input', 'vttFmtPosSnapToggle');
    reg('button', 'vttFmtVisualPosSeekCueBtn');
    reg('span', 'vttFmtVisualPosWarn');

    reg('select', 'vttFmtFontFamily');
    reg('div', 'vttFmtFontPreview');
    reg('span', 'vttFmtFontPreviewText');
    reg('input', 'vttFmtLineHeight');
    reg('strong', 'vttFmtLineHeightValue');
    reg('button', 'vttFmtLineHeightResetBtn');
    reg('input', 'vttFmtFontSize');
    reg('strong', 'vttFmtFontSizeValue');
    reg('input', 'vttFmtBold');
    reg('input', 'vttFmtItalic');
    reg('input', 'vttFmtUnderline');
    reg('input', 'vttFmtAuthorLock');
    reg('span', 'vttFmtAuthorLockMixedTag');
    reg('input', 'vttFmtColor');
    reg('span', 'vttFmtColorMixedTag');
    reg('input', 'vttFmtBgColor');
    reg('span', 'vttFmtBgColorMixedTag');
    reg('input', 'vttFmtBgOpacity');
    reg('strong', 'vttFmtBgOpacityValue');
    reg('select', 'vttFmtShadowMode');

    reg('input', 'vttFmtScopeTrack');
    reg('input', 'vttFmtScopeCue');
    reg('span', 'vttFmtScopeCueLabel');
    reg('input', 'vttFmtScopeBatch');
    reg('span', 'vttFmtScopeBatchLabel');
    reg('div', 'vttFmtBatchSummaryBar');
    reg('span', 'vttFmtBatchSummaryText');
    reg('button', 'vttFmtBatchResetFormattingBtn');
    reg('div', 'vttFmtCueList');
    reg('span', 'vttFmtCueCount');
    reg('button', 'vttFmtUndoBtn');
    reg('button', 'vttFmtRedoBtn');
    reg('button', 'vttFmtCloseBtn');
    reg('button', 'vttFmtSaveBtn');
    reg('div', 'vttFmtAlert');

    const fontListeners = new Map();
    const fontLoadCalls = [];
    let resolvePendingFontLoad = null;
    const docFonts = {
        load(spec, sample) {
            fontLoadCalls.push({ spec, sample });
            if (fontLoadDelay) {
                return new Promise((r) => { resolvePendingFontLoad = r; });
            }
            return Promise.resolve([]);
        },
        addEventListener(ev, fn) {
            if (!fontListeners.has(ev)) fontListeners.set(ev, []);
            fontListeners.get(ev).push(fn);
        },
        removeEventListener(ev, fn) {
            const arr = fontListeners.get(ev);
            if (!arr) return;
            const i = arr.indexOf(fn);
            if (i >= 0) arr.splice(i, 1);
        },
        dispatchLoadingDone() {
            for (const fn of (fontListeners.get('loadingdone') || []).slice()) fn();
        }
    };

    const doc = {
        body: createFakeEl('body'),
        head: createFakeEl('head'),
        activeElement: null,
        fonts: docFonts,
        getElementById: (id) => byId.get(id) || null,
        createElement: (tag) => createFakeEl(tag),
        querySelector: () => null,
        querySelectorAll: () => [],
        addEventListener() {},
        removeEventListener() {}
    };

    const idb = createFakeIndexedDb();
    let postRequests = 0;
    const fetchFn = async (url, init = {}) => {
        if (init && String(init.method || 'GET').toUpperCase() === 'POST') {
            postRequests++;
        }
        if (String(url).includes('/preview-playback')) {
            return { ok: true, status: 200, json: async () => ({ available: false, mode: 'UNAVAILABLE' }) };
        }
        if (String(url).includes('/content')) {
            return { ok: true, status: 200, text: async () => initialVtt, headers: { get: () => 'text/vtt' } };
        }
        return { ok: true, status: 200, json: async () => ({}) };
    };

    const win = {
        indexedDB: idb,
        addEventListener() {},
        removeEventListener() {},
        getComputedStyle: () => ({ borderLeftWidth: '0px', borderRightWidth: '0px', borderTopWidth: '0px', borderBottomWidth: '0px', paddingLeft: '0px', paddingRight: '0px', paddingTop: '0px', paddingBottom: '0px', objectPosition: '50% 50%' }),
        confirm: () => true,
        prompt: () => null
    };

    const controller = AdminFormatter.initSubtitleFormatterModal({
        doc,
        win,
        tracksApi: '/admin/screen/titles/title-1/entries/entry-1/tracks',
        getCsrfHeaders: () => ({}),
        fetchFn,
        urlApi: { createObjectURL: () => 'blob:test-vtt', revokeObjectURL: () => {} },
        autosaveDebounceMs: 10,
        autosaveMaxWaitMs: 30
    });

    return {
        controller,
        byId,
        doc,
        docFonts,
        fontLoadCalls,
        resolveFontLoad: () => { if (resolvePendingFontLoad) resolvePendingFontLoad([]); },
        getPostRequests: () => postRequests,
        idb,
        modal,
        videoEl,
        posFrame,
        posHandle
    };
}

test('H7B-01: Font catalog preserves all 5 legacy IDs, adds 4 self-hosted OFL Vietnamese artistic fonts on disk, and strictly rejects invalid font IDs/CSS/URLs', () => {
    const ids = Core.FONT_STACKS.map((s) => s.id);
    assert.deepEqual(ids.slice(0, 5), [
        'system-sans',
        'vietnamese-clean',
        'cjk-blend',
        'serif-cinema',
        'monospace-sub'
    ]);
    assert.deepEqual(ids.slice(5), [
        'calligraphy-vn',
        'classical-east',
        'handwriting-vn',
        'poetry-serif'
    ]);

    for (const legacyId of ids.slice(0, 5)) {
        assert.equal(Core.isArtisticFontId(legacyId), false);
    }
    for (const artId of ids.slice(5)) {
        assert.equal(Core.isArtisticFontId(artId), true);
        const stack = Core.getFontStackById(artId);
        assert.ok(stack.fontFaceFamily && stack.css.includes(stack.fontFaceFamily));
    }

    // Verify self-hosted stylesheet & WOFF2/OFL files exist on disk with zero third-party CDN URLs
    const cssText = fs.readFileSync(SUBTITLE_FONTS_CSS, 'utf8');
    assert.ok(!/https?:\/\//i.test(cssText), 'Subtitle fonts CSS must not depend on external CDN URLs');
    const urlMatches = [...cssText.matchAll(/url\('([^']+)'\)/g)].map((m) => m[1]);
    assert.ok(urlMatches.length >= 16, 'Expected vietnamese + latin WOFF2 subsets across all 4 artistic families');
    for (const rel of urlMatches) {
        const abs = path.resolve(path.dirname(SUBTITLE_FONTS_CSS), rel);
        assert.ok(fs.existsSync(abs), `Bundled WOFF2 asset must exist: ${rel}`);
        assert.ok(fs.statSync(abs).size > 2000, `Bundled WOFF2 asset must be non-empty: ${rel}`);
    }
    for (const lic of ['LICENSES.txt', 'charm-OFL.txt', 'philosopher-OFL.txt', 'mali-OFL.txt', 'cormorant-garamond-OFL.txt']) {
        assert.ok(fs.existsSync(path.join(STATIC_FONTS_DIR, lic)), `Required OFL license file must exist: ${lic}`);
    }

    // Strict validation rejects unknown/malicious font IDs, invalid lineHeight, non-boolean authorLock
    assert.equal(EditingCore.validateStyleFields({ fontFamilyId: 'url(https://evil.test/x.woff2)' }, true).valid, false);
    assert.equal(EditingCore.validateStyleFields({ fontFamilyId: 'comic-sans' }, true).valid, false);
    assert.equal(EditingCore.validateStyleFields({ lineHeight: 0.5 }, true).valid, false);
    assert.equal(EditingCore.validateStyleFields({ lineHeight: 2.5 }, true).valid, false);
    assert.equal(EditingCore.validateStyleFields({ lineHeight: Number.NaN }, true).valid, false);
    assert.equal(EditingCore.validateStyleFields({ lineHeight: '1.5' }, true).valid, false);
    assert.equal(EditingCore.validateStyleFields({ authorLock: 'true' }, true).valid, false);
    assert.equal(EditingCore.validateStyleFields({ authorLock: 1 }, true).valid, false);
    assert.equal(EditingCore.validateStyleFields({ customCss: 'color:red' }, true).valid, false);

    // Valid values pass cleanly
    const ok = EditingCore.validateStyleFields({ fontFamilyId: 'calligraphy-vn', lineHeight: 1.05, authorLock: true }, true);
    assert.equal(ok.valid, true);
    assert.deepEqual(ok.value, { fontFamilyId: 'calligraphy-vn', lineHeight: 1.05, authorLock: true });
    const nullLh = EditingCore.validateStyleFields({ lineHeight: null }, true);
    assert.equal(nullLh.valid, true);
    assert.equal(nullLh.value.lineHeight, null);
});

test('H7B-02..H7B-05: Artistic font auto-locks in 1 Undo transaction, ordinary dialogue stays unlocked, explicit unlock/inheritance & WebVTT round-trip preserve nested inline markup and foreign blocks', () => {
    const parsed = Core.parseWebVtt(SAMPLE_EP1_VTT);
    const studio = EditingCore.createStudioDocumentController(parsed);
    const [cue0, cue1, cue2] = studio.getState().cues;

    // 1. Ordinary document opens completely unlocked (never auto-locks on open/import)
    assert.equal(studio.getEffectiveCueStyle(cue0.cueKey).authorLock, false);
    assert.equal(studio.getEffectiveCueStyle(cue1.cueKey).authorLock, false);
    assert.equal(studio.getEffectiveCueStyle(cue2.cueKey).authorLock, false);

    // 2. Explicit artistic font selection on cue0 enables authorLock=true in ONE Undo transaction
    const selRes = studio.selectFontFamily('cue', cue0.cueKey, 'calligraphy-vn');
    assert.equal(selRes.ok, true);
    assert.equal(studio.getEffectiveCueStyle(cue0.cueKey).fontFamilyId, 'calligraphy-vn');
    assert.equal(studio.getEffectiveCueStyle(cue0.cueKey).authorLock, true);
    assert.equal(studio.getEffectiveCueStyle(cue1.cueKey).authorLock, false);
    assert.equal(studio.getEffectiveCueStyle(cue2.cueKey).authorLock, false);
    assert.equal(studio.getState().undoCount, 1, 'Artistic font selection + auto-lock must be ONE logical Undo entry');

    // Undo restores BOTH original font AND unlocked state in one step; Redo restores both
    studio.undo();
    assert.equal(studio.getEffectiveCueStyle(cue0.cueKey).fontFamilyId, 'system-sans');
    assert.equal(studio.getEffectiveCueStyle(cue0.cueKey).authorLock, false);
    studio.redo();
    assert.equal(studio.getEffectiveCueStyle(cue0.cueKey).fontFamilyId, 'calligraphy-vn');
    assert.equal(studio.getEffectiveCueStyle(cue0.cueKey).authorLock, true);

    // 3. Set transparent background + tight line-height on cue0; set classical font + lock on cue1
    studio.updateStyleFields('cue', cue0.cueKey, { color: '#fef08a', backgroundOpacity: 0, lineHeight: 1.05 });
    studio.selectFontFamily('cue', cue1.cueKey, 'classical-east');
    studio.updateStyleFields('cue', cue1.cueKey, { color: '#7dd3fc', lineHeight: 1.45 });

    // 4. Serialize to WebVTT and verify managed representation
    const exported = studio.serialize();
    assert.ok(exported.vttText.includes('::cue {\n  background-color: transparent;'));
    assert.ok(exported.vttText.includes('::cue(.kl-ul) {'));
    assert.ok(exported.vttText.includes('::cue(.kl-lock) {'));
    assert.ok(exported.vttText.includes('"Charm", "Noto Serif", Georgia, cursive'));
    assert.ok(exported.vttText.includes('line-height: 1.05;'));
    assert.ok(exported.vttText.includes('<c.kl-c0.kl-lock>Trần\n<b>Bình</b>\nAn</c>'));
    assert.ok(exported.vttText.includes('<c.kl-c1.kl-lock>Thiếu niên <c.note>tiểu trấn</c></c>'));
    assert.ok(exported.vttText.includes('<c.kl-ul>Kiếm khí dài ba vạn dặm, <i>Ninh Diêu</i> nhìn về phương xa.</c>'));
    assert.ok(exported.vttText.includes('NOTE Episode 1 representative multi-cue fixture'));

    // 5. Re-import exported WebVTT: exact typography, lineHeight, lock state, and nested markup survive round-trip
    const reparsed = Core.parseWebVtt(exported.vttText);
    const studio2 = EditingCore.createStudioDocumentController(reparsed);
    const [r0, r1, r2] = studio2.getState().cues;
    assert.equal(studio2.getEffectiveCueStyle(r0.cueKey).fontFamilyId, 'calligraphy-vn');
    assert.equal(studio2.getEffectiveCueStyle(r0.cueKey).authorLock, true);
    assert.equal(studio2.getEffectiveCueStyle(r0.cueKey).lineHeight, 1.05);
    assert.equal(studio2.getEffectiveCueStyle(r0.cueKey).backgroundOpacity, 0);
    assert.equal(studio2.getEffectiveCueStyle(r1.cueKey).fontFamilyId, 'classical-east');
    assert.equal(studio2.getEffectiveCueStyle(r1.cueKey).authorLock, true);
    assert.equal(studio2.getEffectiveCueStyle(r1.cueKey).lineHeight, 1.45);
    assert.equal(studio2.getEffectiveCueStyle(r2.cueKey).authorLock, false);
    assert.deepEqual(r0.originalPlainLines, ['Trần', '<b>Bình</b>', 'An']);
    assert.deepEqual(r1.originalPlainLines, ['Thiếu niên <c.note>tiểu trấn</c>']);

    // 6. Explicit unlock of an artistic font keeps the font independent and survives round-trip
    studio2.updateStyleField('cue', r0.cueKey, 'authorLock', false);
    assert.equal(studio2.getEffectiveCueStyle(r0.cueKey).fontFamilyId, 'calligraphy-vn');
    assert.equal(studio2.getEffectiveCueStyle(r0.cueKey).authorLock, false);
    const reparsedAfterUnlock = Core.parseWebVtt(studio2.serialize().vttText);
    const studio3 = EditingCore.createStudioDocumentController(reparsedAfterUnlock);
    assert.equal(studio3.getEffectiveCueStyle(studio3.getState().cues[0].cueKey).fontFamilyId, 'calligraphy-vn');
    assert.equal(studio3.getEffectiveCueStyle(studio3.getState().cues[0].cueKey).authorLock, false);
    assert.equal(studio3.getEffectiveCueStyle(studio3.getState().cues[1].cueKey).authorLock, true);

    // 7. Track-wide lock + explicit per-cue unlock/inheritance precedence survives round-trip (including H7B-B02)
    studio3.updateStyleField('track', null, 'authorLock', true);
    assert.equal(studio3.getEffectiveCueStyle(studio3.getState().cues[0].cueKey).authorLock, false,
        'Explicitly unlocked cue0 must remain unlocked after round-trip and track-wide lock');
    assert.equal(studio3.getEffectiveCueStyle(studio3.getState().cues[1].cueKey).authorLock, true);
    assert.equal(studio3.getEffectiveCueStyle(studio3.getState().cues[2].cueKey).authorLock, true,
        'Inherited cue2 must follow track-wide lock');

    studio3.updateStyleField('cue', studio3.getState().cues[2].cueKey, 'authorLock', false);
    const trackLockVtt = studio3.serialize().vttText;
    assert.ok(trackLockVtt.includes('track-lock=1'));
    const studio4 = EditingCore.createStudioDocumentController(Core.parseWebVtt(trackLockVtt));
    const [t0, t1, t2] = studio4.getState().cues;
    assert.equal(studio4.getState().formattingState.trackStyle.authorLock, true);
    assert.equal(studio4.getEffectiveCueStyle(t0.cueKey).authorLock, false, 'Explicit per-cue unlock on cue0 survives round-trip');
    assert.equal(studio4.getEffectiveCueStyle(t1.cueKey).authorLock, true);
    assert.equal(studio4.getEffectiveCueStyle(t2.cueKey).authorLock, false, 'Explicit per-cue unlock inside locked track must persist');
});

test('H7B-06 & H7B-10: Mixed batch lock/lineHeight summary never normalizes on unrelated edits, atomic batch lock = 1 Undo, and lock survives cue insertion/deletion/reordering', () => {
    const parsed = Core.parseWebVtt(SAMPLE_EP1_VTT);
    const studio = EditingCore.createStudioDocumentController(parsed);
    const [c0, c1, c2] = studio.getState().cues;

    studio.selectFontFamily('cue', c0.cueKey, 'calligraphy-vn'); // locked=true
    studio.updateStyleField('cue', c0.cueKey, 'lineHeight', 1.0);
    studio.updateStyleField('cue', c1.cueKey, 'lineHeight', 1.6); // locked=false

    // Mixed summary across c0 & c1
    const summary = studio.computeSelectionFormattingSummary([c0.cueKey, c1.cueKey]);
    assert.equal(summary.style.authorLock.mixed, true);
    assert.equal(summary.style.lineHeight.mixed, true);
    assert.equal(summary.style.fontFamilyId.mixed, true);

    // Changing unrelated color in batch MUST NOT normalize mixed authorLock or mixed lineHeight
    studio.batchUpdateStyleFields([c0.cueKey, c1.cueKey], { color: '#ffdd57' });
    assert.equal(studio.getEffectiveCueStyle(c0.cueKey).authorLock, true);
    assert.equal(studio.getEffectiveCueStyle(c1.cueKey).authorLock, false);
    assert.equal(studio.getEffectiveCueStyle(c0.cueKey).lineHeight, 1.0);
    assert.equal(studio.getEffectiveCueStyle(c1.cueKey).lineHeight, 1.6);

    // Atomic batch lock of all 3 cues = 1 Undo entry
    const undoBefore = studio.getState().undoCount;
    studio.batchUpdateStyleFields([c0.cueKey, c1.cueKey, c2.cueKey], { authorLock: true });
    assert.equal(studio.getState().undoCount, undoBefore + 1);
    assert.equal(studio.getEffectiveCueStyle(c2.cueKey).authorLock, true);
    studio.undo();
    assert.equal(studio.getEffectiveCueStyle(c0.cueKey).authorLock, true);
    assert.equal(studio.getEffectiveCueStyle(c1.cueKey).authorLock, false);
    assert.equal(studio.getEffectiveCueStyle(c2.cueKey).authorLock, false);

    // Cue insertion before c0, reordering c0 after c2, and deleting c1 preserve c0's exact lock/font/lineHeight
    studio.addCueBefore(c0.cueKey, { text: 'Câu mới chèn trước', startMs: 1000, endMs: 2000 });
    studio.editCueTiming(c0.cueKey, 300000, 303000); // Moves c0 to end
    studio.deleteCue(c1.cueKey);

    assert.equal(studio.getEffectiveCueStyle(c0.cueKey).fontFamilyId, 'calligraphy-vn');
    assert.equal(studio.getEffectiveCueStyle(c0.cueKey).authorLock, true);
    assert.equal(studio.getEffectiveCueStyle(c0.cueKey).lineHeight, 1.0);

    const vtt = studio.serialize().vttText;
    const finalStudio = EditingCore.createStudioDocumentController(Core.parseWebVtt(vtt));
    const finalCues = finalStudio.getState().cues;
    assert.equal(finalCues.length, 3);
    assert.equal(finalStudio.getEffectiveCueStyle(finalCues[0].cueKey).authorLock, false);
    assert.equal(finalStudio.getEffectiveCueStyle(finalCues[1].cueKey).authorLock, false);
    assert.equal(finalStudio.getEffectiveCueStyle(finalCues[2].cueKey).authorLock, true);
    assert.equal(finalStudio.getEffectiveCueStyle(finalCues[2].cueKey).fontFamilyId, 'calligraphy-vn');
});

test('H7B-08 & H7B-09: H5 local draft recovery, legacy H5 snapshots, H6 reusable presets (with partial/legacy compatibility and snapshot isolation)', async () => {
    const parsed = Core.parseWebVtt(SAMPLE_EP1_VTT);
    const studio = EditingCore.createStudioDocumentController(parsed);
    const [c0, c1, c2] = studio.getState().cues;

    // Author artistic calligraphy + lock + lineHeight on c0
    studio.selectFontFamily('cue', c0.cueKey, 'poetry-serif');
    studio.updateStyleFields('cue', c0.cueKey, { color: '#fde68a', backgroundOpacity: 0, lineHeight: 1.55 });

    // 1. H5 snapshot round-trip via DraftStore backup envelope
    const snap = studio.captureSnapshot();
    const checked = EditingCore.validateStudioSnapshot(snap);
    assert.equal(checked.valid, true);
    const recoveredStudio = EditingCore.createStudioDocumentController(parsed);
    const restoreRes = recoveredStudio.restoreFromSnapshot(snap);
    assert.equal(restoreRes.ok, true);
    assert.equal(recoveredStudio.getEffectiveCueStyle(c0.cueKey).fontFamilyId, 'poetry-serif');
    assert.equal(recoveredStudio.getEffectiveCueStyle(c0.cueKey).authorLock, true);
    assert.equal(recoveredStudio.getEffectiveCueStyle(c0.cueKey).lineHeight, 1.55);
    assert.equal(recoveredStudio.getEffectiveCueStyle(c2.cueKey).authorLock, false);

    // 2. Legacy H5 snapshot missing `lineHeight` and `authorLock` still validates and restores safely as unlocked/default
    const legacySnap = JSON.parse(JSON.stringify(snap));
    delete legacySnap.formattingState.trackStyle.lineHeight;
    delete legacySnap.formattingState.trackStyle.authorLock;
    delete legacySnap.formattingState.cueOverridesByKey[c0.cueKey].style.lineHeight;
    delete legacySnap.formattingState.cueOverridesByKey[c0.cueKey].style.authorLock;
    const legacyCheck = EditingCore.validateStudioSnapshot(legacySnap);
    assert.equal(legacyCheck.valid, true);
    assert.equal(legacyCheck.snapshot.formattingState.trackStyle.authorLock, false);
    assert.equal(legacyCheck.snapshot.formattingState.trackStyle.lineHeight, null);

    // 3. H6 PresetStore saves, exports, imports, and applies presets with artistic font + lineHeight + authorLock
    const idb = createFakeIndexedDb();
    const store = PresetStore.createPresetStore({ indexedDB: idb });
    const savedPreset = await store.savePreset('acct-1', {
        name: 'Tên nhân vật thư pháp',
        style: {
            fontFamilyId: 'calligraphy-vn',
            fontSizePercent: 128,
            lineHeight: 1.05,
            color: '#fef08a',
            backgroundColor: '#000000',
            backgroundOpacity: 0,
            shadowMode: 'outline',
            authorLock: true
        },
        placement: { preset: 'custom', line: 22, lineAlign: 'start', position: 8, positionAlign: 'line-left', align: 'start', size: 40 }
    });
    assert.equal(savedPreset.ok, true);

    // Partial preset WITHOUT authorLock must NOT change existing lock values
    const colorOnlyPreset = await store.savePreset('acct-1', {
        name: 'Chỉ đổi màu chữ',
        style: { color: '#38bdf8' }
    });
    assert.equal(colorOnlyPreset.ok, true);

    // Backup export + import into clean account
    const backup = PresetStore.buildPresetBackupEnvelope([savedPreset.preset, colorOnlyPreset.preset]);
    assert.equal(backup.ok, true);
    const imported = await store.importPresetBackup('acct-2', backup.jsonText);
    assert.equal(imported.ok, true);
    assert.equal(imported.importedCount, 2);

    // Apply locked preset to c1, then apply partial color-only preset to [c1, c2]: c1 stays locked, c2 stays unlocked!
    studio.batchApplyStylePreset([c1.cueKey], { style: savedPreset.preset.style, placement: savedPreset.preset.placement });
    assert.equal(studio.getEffectiveCueStyle(c1.cueKey).authorLock, true);
    assert.equal(studio.getEffectiveCueStyle(c1.cueKey).lineHeight, 1.05);
    assert.equal(studio.getEffectiveCueStyle(c2.cueKey).authorLock, false);

    studio.batchApplyStylePreset([c1.cueKey, c2.cueKey], { style: colorOnlyPreset.preset.style });
    assert.equal(studio.getEffectiveCueStyle(c1.cueKey).color, '#38bdf8');
    assert.equal(studio.getEffectiveCueStyle(c2.cueKey).color, '#38bdf8');
    assert.equal(studio.getEffectiveCueStyle(c1.cueKey).authorLock, true, 'Partial preset without authorLock must preserve locked cue');
    assert.equal(studio.getEffectiveCueStyle(c2.cueKey).authorLock, false, 'Partial preset without authorLock must preserve unlocked cue');

    // Editing or deleting preset afterwards NEVER retroactively changes already formatted cues
    await store.deletePreset('acct-1', savedPreset.preset.presetId);
    assert.equal(studio.getEffectiveCueStyle(c1.cueKey).fontFamilyId, 'calligraphy-vn');
    assert.equal(studio.getEffectiveCueStyle(c1.cueKey).authorLock, true);

    // Reject malicious preset backup with arbitrary CSS/font URL
    const badJson = JSON.stringify({
        format: 'kiemlai.subtitle.style.presets',
        schemaVersion: 1,
        presets: [{ presetId: 'bad1', name: 'Bad', style: { fontFamilyId: 'url(http://evil/f.woff2)' } }]
    });
    assert.equal(PresetStore.parseAndValidatePresetBackupJson(badJson).ok, false);

    await store.close();
});

test('H7B-11: Public Watch locked-track observer toggles .kl-has-locked-cues on track load & switch and cleans up listeners', () => {
    const trackListeners = new Map();
    const lockedTrack = {
        kind: 'subtitles',
        mode: 'showing',
        cues: [
            { text: '<c.kl-c0.kl-lock>Trần Bình An</c>' },
            { text: '<c.kl-ul>Lời thoại thường</c>' }
        ],
        addEventListener(ev, fn) { trackListeners.set(ev, fn); },
        removeEventListener(ev) { trackListeners.delete(ev); }
    };
    const unlockedTrack = {
        kind: 'subtitles',
        mode: 'disabled',
        cues: [{ text: 'Ordinary English dialogue' }],
        addEventListener() {},
        removeEventListener() {}
    };

    const ttListeners = new Map();
    const textTracks = [lockedTrack, unlockedTrack];
    textTracks.addEventListener = (ev, fn) => ttListeners.set(ev, fn);
    textTracks.removeEventListener = (ev) => ttListeners.delete(ev);

    const videoEl = createFakeEl('video');
    videoEl.textTracks = textTracks;

    const obs = Prefs.attachLockedTrackObserver(videoEl);
    assert.equal(videoEl.classList.contains(Prefs.LOCKED_TRACK_CLASS), true);

    // Switch to unlocked track -> class removed so standard ::cue rule applies cleanly
    lockedTrack.mode = 'disabled';
    unlockedTrack.mode = 'showing';
    ttListeners.get('change')();
    assert.equal(videoEl.classList.contains(Prefs.LOCKED_TRACK_CLASS), false);

    // Switch back to locked track -> class re-applied
    lockedTrack.mode = 'showing';
    unlockedTrack.mode = 'disabled';
    ttListeners.get('change')();
    assert.equal(videoEl.classList.contains(Prefs.LOCKED_TRACK_CLASS), true);

    // Destroy cleans up all listeners and removes class
    obs.destroy();
    assert.equal(ttListeners.size, 0);
    assert.equal(trackListeners.size, 0);
    assert.equal(videoEl.classList.contains(Prefs.LOCKED_TRACK_CLASS), false);
});

test('H7B-13 & H7B-14: Admin modal wires font preview, auto-lock checkbox, lineHeight slider/reset, font-load handle recalculation, and zero per-pointermove measurements or POSTs', async () => {
    const h = createAdminStudioHarness({ fontLoadDelay: true });
    await h.controller.openForSubtitle({
        id: 'sub-1',
        languageCode: 'vi',
        displayLabel: 'Tiếng Việt',
        mediaAssetId: 'asset-1',
        contentUrl: '/admin/content/sub-1.vtt'
    }, 'format');

    const fontSelect = h.byId.get('vttFmtFontFamily');
    const authorLock = h.byId.get('vttFmtAuthorLock');
    const lineHeightRange = h.byId.get('vttFmtLineHeight');
    const lineHeightVal = h.byId.get('vttFmtLineHeightValue');
    const lineHeightReset = h.byId.get('vttFmtLineHeightResetBtn');
    const fontPreview = h.byId.get('vttFmtFontPreview');
    const scopeCue = h.byId.get('vttFmtScopeCue');

    // Switch to cue scope on cue0 ("Trần\n<b>Bình</b>\nAn")
    scopeCue.checked = true;
    scopeCue.dispatchEvent({ type: 'change' });

    // Enable visual positioning handle
    h.controller.setVisualPositioningEnabled(true);
    const initialMetrics = h.controller.getSession().visualPositioning.handleMetrics;
    assert.ok(initialMetrics && initialMetrics.lineCount === 3);

    // Select artistic calligraphy font via UI -> auto-locks in 1 Undo, updates font preview, triggers document.fonts.load
    fontSelect.value = 'calligraphy-vn';
    fontSelect.dispatchEvent({ type: 'change' });
    assert.equal(authorLock.checked, true);
    assert.ok(fontPreview.style.fontFamily.includes('Charm'));
    assert.ok(h.fontLoadCalls.some((c) => c.spec.includes('Charm')));

    // Increase line-height from default (1.32) to 1.85 -> handle height MUST grow without mutating authored size!
    lineHeightRange.value = '1.85';
    lineHeightRange.dispatchEvent({ type: 'input' });
    lineHeightRange.dispatchEvent({ type: 'change' });
    assert.equal(lineHeightVal.textContent, '1.85×');
    const tallMetrics = h.controller.getSession().visualPositioning.handleMetrics;
    assert.ok(tallMetrics.heightPx > initialMetrics.heightPx + 15, `Expected handle height to grow with lineHeight 1.85 (${tallMetrics.heightPx} > ${initialMetrics.heightPx})`);
    assert.equal(h.controller.getSession().studio.getEffectiveCuePlacement(h.controller.getSession().selectedCueKey).size, 40, 'Authored size must stay untouched');

    // Font loading completion invalidates cache and re-measures handle when NOT dragging
    const countBeforeFontDone = h.controller.getSession().visualPositioning.measureComputeCount;
    h.resolveFontLoad();
    await new Promise((r) => setTimeout(r, 15));
    h.docFonts.dispatchLoadingDone();
    assert.ok(h.controller.getSession().visualPositioning.measureComputeCount > countBeforeFontDone, 'Font load completion must invalidate measurement cache and recalculate handle');

    // Reset line-height back to default (null)
    lineHeightReset.dispatchEvent({ type: 'click' });
    assert.equal(lineHeightVal.textContent, 'Mặc định');
    const resetMetrics = h.controller.getSession().visualPositioning.handleMetrics;
    assert.equal(resetMetrics.heightPx, initialMetrics.heightPx);

    // Dragging must perform ZERO text measurements during pointermove (and reuses cache at drag start!)
    const countBeforeDrag = h.controller.getSession().visualPositioning.measureComputeCount;
    const dragsBefore = h.controller.getSession().visualPositioning.committedDragCount;
    h.posFrame.dispatchEvent({ type: 'pointerdown', pointerId: 1, button: 0, clientX: 80, clientY: 95, target: h.posHandle });
    const countAfterDown = h.controller.getSession().visualPositioning.measureComputeCount;
    for (let i = 0; i < 15; i++) {
        h.posFrame.dispatchEvent({ type: 'pointermove', pointerId: 1, clientX: 80 + i * 5, clientY: 95 + i * 2 });
    }
    const countDuringDrag = h.controller.getSession().visualPositioning.measureComputeCount;
    h.posFrame.dispatchEvent({ type: 'pointerup', pointerId: 1, clientX: 150, clientY: 125 });
    assert.equal(countDuringDrag, countAfterDown, 'Handle must perform ZERO text measurements during pointermove');
    assert.equal(countAfterDown, countBeforeDrag, 'Cached handle measurement must be reused at drag start');
    assert.equal(h.controller.getSession().visualPositioning.committedDragCount, dragsBefore + 1);

    assert.equal(h.getPostRequests(), 0, 'Editing, font loading, lock toggling, and dragging must issue zero POST requests');
    h.controller.destroy();
});

test('H7B-17: 1,500-cue batch artistic font + authorLock + lineHeight + WebVTT serialization stays fast and bounded', () => {
    const lines = ['WEBVTT', ''];
    for (let i = 0; i < 1500; i++) {
        const start = Core.formatTimestampMs(i * 1500);
        const end = Core.formatTimestampMs(i * 1500 + 1200);
        lines.push(`${start} --> ${end}`);
        lines.push(`Câu phụ đề số ${i + 1}: Trần Bình An bước qua tiểu trấn.`);
        lines.push('');
    }
    const parsed = Core.parseWebVtt(lines.join('\n'));
    const studio = EditingCore.createStudioDocumentController(parsed);
    const allKeys = studio.getState().cues.map((c) => c.cueKey);
    const first200 = allKeys.slice(0, 200);

    const t0 = performance.now();
    const r1 = studio.selectFontFamily('batch', first200, 'calligraphy-vn');
    const r2 = studio.batchUpdateStyleFields(first200, { lineHeight: 1.15, color: '#fef08a', backgroundOpacity: 0 });
    const serialized = studio.serialize();
    const elapsedMs = performance.now() - t0;

    assert.equal(r1.ok, true);
    assert.equal(r2.ok, true);
    assert.equal(serialized.cueCount, 1500);
    assert.ok(serialized.vttText.includes('<c.kl-c0.kl-lock>'));
    assert.ok(serialized.vttText.includes('<c.kl-ul>Câu phụ đề số 201:'));
    assert.ok(elapsedMs < 1500, `1,500-cue batch lock + typography + serialize should be fast (was ${elapsedMs.toFixed(1)}ms)`);
});

test('H7B-B01: Explicit per-cue default line-height (null) over non-default track lineHeight survives serialization, re-import, locked/unlocked tracks, and mixed batch operations', async () => {
    const parsed = Core.parseWebVtt(SAMPLE_EP1_VTT);
    const studio = EditingCore.createStudioDocumentController(parsed);
    const [c0, c1, c2] = studio.getState().cues;

    // Confirmed H7B-B01 reproduction on unlocked track
    assert.equal(studio.updateStyleField('track', null, 'lineHeight', 1.85).ok, true);
    assert.equal(studio.updateStyleField('cue', c0.cueKey, 'lineHeight', null).ok, true);
    assert.equal(studio.getEffectiveCueStyle(c0.cueKey).lineHeight, null);
    assert.equal(studio.getEffectiveCueStyle(c1.cueKey).lineHeight, 1.85);

    // Mixed batch summary distinguishes explicit null vs inherited 1.85
    const mixedSum = studio.computeSelectionFormattingSummary([c0.cueKey, c1.cueKey]);
    assert.equal(mixedSum.style.lineHeight.mixed, true);

    const exported = studio.serialize().vttText;
    assert.ok(exported.includes('line-height: normal;'), 'Exported WebVTT must emit explicit line-height: normal for per-cue default reset');
    assert.ok(exported.includes('line-height: 1.85;'), 'Exported WebVTT must preserve track line-height: 1.85');
    // Unlocked track with per-cue reset must NOT trigger locked-track classification
    assert.equal(Prefs.hasManagedLockedCuesInTrack({ cues: [{ text: exported }] }), false);

    // Re-import must agree with original state for both explicit default and inherited cues
    const reopened = EditingCore.createStudioDocumentController(Core.parseWebVtt(exported));
    const [r0, r1, r2] = reopened.getState().cues;
    assert.equal(reopened.getState().formattingState.trackStyle.lineHeight, 1.85);
    assert.equal(reopened.getEffectiveCueStyle(r0.cueKey).lineHeight, null, 'Re-imported cue0 must preserve explicit default lineHeight=null');
    assert.equal(reopened.getState().formattingState.cueOverridesByKey[r0.cueKey]?.style?.lineHeight, null);
    assert.equal(reopened.getEffectiveCueStyle(r1.cueKey).lineHeight, 1.85, 'Re-imported cue1 must still inherit track lineHeight=1.85');
    assert.equal(reopened.getState().formattingState.cueOverridesByKey[r1.cueKey]?.style?.lineHeight, undefined);
    assert.equal(reopened.getEffectiveCueStyle(r2.cueKey).lineHeight, 1.85);

    // Changing track line-height after re-import updates inherited cue1 but keeps cue0 at explicit default
    assert.equal(reopened.updateStyleField('track', null, 'lineHeight', 1.6).ok, true);
    assert.equal(reopened.getEffectiveCueStyle(r0.cueKey).lineHeight, null);
    assert.equal(reopened.getEffectiveCueStyle(r1.cueKey).lineHeight, 1.6);

    // Locked track with track lineHeight=1.85, cue0 explicit default (locked), cue1 inherited 1.85 (locked), cue2 compact 0.95 (unlocked)
    assert.equal(studio.updateStyleField('track', null, 'authorLock', true).ok, true);
    assert.equal(studio.updateStyleFields('cue', c2.cueKey, { authorLock: false, lineHeight: 0.95 }).ok, true);
    const lockedExported = studio.serialize().vttText;
    assert.ok(lockedExported.includes('line-height: normal;'));
    assert.ok(lockedExported.includes('line-height: 1.85;'));
    assert.ok(lockedExported.includes('line-height: 0.95;'));

    const lockedReopened = EditingCore.createStudioDocumentController(Core.parseWebVtt(lockedExported));
    const [lr0, lr1, lr2] = lockedReopened.getState().cues;
    assert.equal(lockedReopened.getState().formattingState.trackStyle.lineHeight, 1.85);
    assert.equal(lockedReopened.getState().formattingState.trackStyle.authorLock, true);
    assert.equal(lockedReopened.getEffectiveCueStyle(lr0.cueKey).lineHeight, null);
    assert.equal(lockedReopened.getEffectiveCueStyle(lr0.cueKey).authorLock, true);
    assert.equal(lockedReopened.getEffectiveCueStyle(lr1.cueKey).lineHeight, 1.85);
    assert.equal(lockedReopened.getEffectiveCueStyle(lr1.cueKey).authorLock, true);
    assert.equal(lockedReopened.getEffectiveCueStyle(lr2.cueKey).lineHeight, 0.95);
    assert.equal(lockedReopened.getEffectiveCueStyle(lr2.cueKey).authorLock, false);

    // Batch reset to explicit default (null) produces 1 Undo transaction and preserves unrelated styles
    const undoBefore = lockedReopened.getState().undoCount;
    assert.equal(lockedReopened.batchUpdateStyleFields([lr1.cueKey, lr2.cueKey], { lineHeight: null }).ok, true);
    assert.equal(lockedReopened.getState().undoCount, undoBefore + 1);
    assert.equal(lockedReopened.getEffectiveCueStyle(lr1.cueKey).lineHeight, null);
    assert.equal(lockedReopened.getEffectiveCueStyle(lr2.cueKey).lineHeight, null);
    assert.equal(lockedReopened.getEffectiveCueStyle(lr2.cueKey).authorLock, false, 'Field-scoped batch lineHeight reset must preserve authorLock');
    lockedReopened.undo();
    assert.equal(lockedReopened.getEffectiveCueStyle(lr1.cueKey).lineHeight, 1.85);
    assert.equal(lockedReopened.getEffectiveCueStyle(lr2.cueKey).lineHeight, 0.95);

    // Compact per-cue lineHeight (0.95) on unstyled unlocked track must NOT fabricate trackStyleActive=true on re-import
    const compactStudio = EditingCore.createStudioDocumentController(Core.parseWebVtt(SAMPLE_EP1_VTT));
    const [cc0, cc1] = compactStudio.getState().cues;
    assert.equal(compactStudio.updateStyleField('cue', cc0.cueKey, 'lineHeight', 0.95).ok, true);
    const compactVtt = compactStudio.serialize().vttText;
    assert.ok(compactVtt.includes('::cue {\n  line-height: 0.9;\n}'));
    assert.ok(compactVtt.includes('::cue(.kl-tr) {\n  line-height: normal;\n}'));
    const compactReopened = EditingCore.createStudioDocumentController(Core.parseWebVtt(compactVtt));
    const [cr0, cr1] = compactReopened.getState().cues;
    assert.equal(compactReopened.getState().formattingState.trackStyleActive, false);
    assert.equal(compactReopened.getState().formattingState.trackStyle.lineHeight, null);
    assert.equal(compactReopened.getEffectiveCueStyle(cr0.cueKey).lineHeight, 0.95);
    assert.equal(compactReopened.getEffectiveCueStyle(cr1.cueKey).lineHeight, null);

    // H5 snapshot recovery preserves explicit null lineHeight over track 1.85
    const snap = lockedReopened.captureSnapshot();
    const restored = EditingCore.createStudioDocumentController(Core.parseWebVtt(SAMPLE_EP1_VTT));
    assert.equal(restored.restoreFromSnapshot(snap).ok, true);
    assert.equal(restored.getEffectiveCueStyle(lr0.cueKey).lineHeight, null);
    assert.equal(restored.getEffectiveCueStyle(lr1.cueKey).lineHeight, 1.85);
});

test('H7B-B02: Explicit per-cue authorLock=false and authorLock=true intent survives round-trip and subsequent track-level lock changes', () => {
    // 1. Confirmed H7B-B02 reproduction: explicit unlock on an unlocked track
    const studio = EditingCore.createStudioDocumentController(Core.parseWebVtt(SAMPLE_EP1_VTT));
    const [c0, c1, c2] = studio.getState().cues;

    assert.equal(studio.updateStyleField('cue', c0.cueKey, 'authorLock', false).ok, true);
    assert.deepEqual(studio.getState().formattingState.cueOverridesByKey[c0.cueKey]?.style, { authorLock: false });
    assert.equal(studio.getState().formattingState.cueOverridesByKey[c1.cueKey], undefined);

    const exported = studio.serialize().vttText;
    // Explicit unlock on otherwise unlocked track MUST NOT emit kl-lock or trigger locked-track classification
    assert.equal(exported.includes('kl-lock'), false, 'Unlocked track with explicit unlock intent must not emit kl-lock');
    assert.equal(Prefs.hasManagedLockedCuesInTrack({ cues: [{ text: exported }] }), false);

    const reopened = EditingCore.createStudioDocumentController(Core.parseWebVtt(exported));
    const [r0, r1, r2] = reopened.getState().cues;
    assert.deepEqual(reopened.getState().formattingState.cueOverridesByKey[r0.cueKey]?.style, { authorLock: false },
        'Re-imported cue0 must retain explicit authorLock: false override');
    assert.equal(reopened.getState().formattingState.cueOverridesByKey[r1.cueKey], undefined,
        'Re-imported cue1 must remain inherited (no override)');

    // Now enable track-wide lock on BOTH original and reopened documents
    studio.updateStyleField('track', null, 'authorLock', true);
    reopened.updateStyleField('track', null, 'authorLock', true);

    assert.equal(studio.getEffectiveCueStyle(c0.cueKey).authorLock, false);
    assert.equal(reopened.getEffectiveCueStyle(r0.cueKey).authorLock, false,
        'Explicitly unlocked cue0 must remain unlocked after reopening and enabling track lock');
    assert.equal(studio.getEffectiveCueStyle(c1.cueKey).authorLock, true);
    assert.equal(reopened.getEffectiveCueStyle(r1.cueKey).authorLock, true,
        'Inherited cue1 must follow subsequent track-wide lock');
    assert.equal(reopened.getEffectiveCueStyle(r2.cueKey).authorLock, true);

    // 2. Symmetric case: explicitly locked cue inside an already locked track survives reopening + unlocking track
    const symStudio = EditingCore.createStudioDocumentController(Core.parseWebVtt(SAMPLE_EP1_VTT));
    const [s0, s1, s2] = symStudio.getState().cues;
    symStudio.updateStyleField('track', null, 'authorLock', true);
    symStudio.updateStyleField('cue', s0.cueKey, 'authorLock', true);   // explicit lock inside locked track
    symStudio.updateStyleField('cue', s2.cueKey, 'authorLock', false);  // explicit unlock inside locked track
    // s1 has NO override -> inherits track lock

    const symExported = symStudio.serialize().vttText;
    const symReopened = EditingCore.createStudioDocumentController(Core.parseWebVtt(symExported));
    const [sr0, sr1, sr2] = symReopened.getState().cues;
    assert.equal(symReopened.getState().formattingState.trackStyle.authorLock, true);
    assert.equal(symReopened.getState().formattingState.cueOverridesByKey[sr0.cueKey]?.style?.authorLock, true,
        'Explicitly locked cue0 inside locked track must preserve explicit authorLock: true');
    assert.equal(symReopened.getState().formattingState.cueOverridesByKey[sr1.cueKey]?.style?.authorLock, undefined,
        'Inherited cue1 inside locked track must not fabricate an explicit override');
    assert.equal(symReopened.getState().formattingState.cueOverridesByKey[sr2.cueKey]?.style?.authorLock, false,
        'Explicitly unlocked cue2 inside locked track must preserve explicit authorLock: false');

    // Now disable track-wide lock on BOTH original and reopened
    symStudio.updateStyleField('track', null, 'authorLock', false);
    symReopened.updateStyleField('track', null, 'authorLock', false);

    assert.equal(symStudio.getEffectiveCueStyle(s0.cueKey).authorLock, true);
    assert.equal(symReopened.getEffectiveCueStyle(sr0.cueKey).authorLock, true,
        'Explicitly locked cue0 must stay locked after reopening and unlocking the track');
    assert.equal(symStudio.getEffectiveCueStyle(s1.cueKey).authorLock, false);
    assert.equal(symReopened.getEffectiveCueStyle(sr1.cueKey).authorLock, false,
        'Inherited cue1 must become unlocked when track lock is disabled');
    assert.equal(symStudio.getEffectiveCueStyle(s2.cueKey).authorLock, false);
    assert.equal(symReopened.getEffectiveCueStyle(sr2.cueKey).authorLock, false,
        'Explicitly unlocked cue2 must remain unlocked');

    // 3. Backward compatibility: pre-Corrective01 managed VTT (no cue-lock/cue-ul header flags) still restores differing cue lock states
    const preCorrVtt = [
        'WEBVTT',
        '',
        'STYLE',
        '/* kiemlai-vtt-formatter-v1; track-lock=1 */',
        '::cue {',
        '  background-color: transparent;',
        '}',
        '::cue(.kl-ul) {',
        '  background-color: rgba(0, 0, 0, 0.8);',
        '}',
        '::cue(.kl-lock) {',
        '  color: #ffffff;',
        '}',
        '',
        '00:00:01.000 --> 00:00:03.000',
        '<c.kl-lock>Câu khóa</c>',
        '',
        '00:00:04.000 --> 00:00:06.000',
        '<c.kl-ul>Câu mở</c>',
        ''
    ].join('\n');
    const legacyReopened = EditingCore.createStudioDocumentController(Core.parseWebVtt(preCorrVtt));
    const [lc0, lc1] = legacyReopened.getState().cues;
    assert.equal(legacyReopened.getEffectiveCueStyle(lc0.cueKey).authorLock, true);
    assert.equal(legacyReopened.getEffectiveCueStyle(lc1.cueKey).authorLock, false);

    // 4. Unmodified legacy WebVTT without edits emits zero fabricated STYLE block
    const untouched = EditingCore.createStudioDocumentController(Core.parseWebVtt(SAMPLE_EP1_VTT));
    assert.equal(untouched.serialize().vttText.includes('STYLE'), false);
});
