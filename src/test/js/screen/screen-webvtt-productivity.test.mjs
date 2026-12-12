import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const FormatterCore = require('../../../main/resources/static/js/screen/screen-webvtt-formatter-core.js');
const EditingCore = require('../../../main/resources/static/js/screen/screen-webvtt-editing-core.js');
const DraftStoreMod = require('../../../main/resources/static/js/screen/screen-webvtt-draft-store.js');
const PresetStoreMod = require('../../../main/resources/static/js/screen/screen-webvtt-preset-store.js');
const FormatterUi = require('../../../main/resources/static/js/screen/screen-admin-subtitle-formatter.js');

// ============================================================================
// Minimal Spec-Accurate Fake IndexedDB (Supports Separate Draft & Preset DBs)
// ============================================================================

function createFakeIndexedDB(options = {}) {
    const databases = new Map();
    const stats = { opens: 0, gets: 0, puts: 0, deletes: 0 };
    const faults = {
        openError: options.openError || null,
        putError: options.putError || null,
        txError: options.txError || null
    };

    function getDbState(name) {
        if (!databases.has(name)) {
            databases.set(name, { version: 0, stores: new Map() });
        }
        return databases.get(name);
    }

    function open(dbName, version = 1) {
        stats.opens++;
        const req = { result: null, error: null, onsuccess: null, onerror: null, onupgradeneeded: null, onblocked: null };
        queueMicrotask(() => {
            if (faults.openError) {
                req.error = faults.openError;
                if (typeof req.onerror === 'function') req.onerror({ target: req });
                return;
            }
            const dbState = getDbState(dbName);
            function wrapStoreDef(st) {
                return {
                    indexNames: { contains(idx) { return st.indexes.has(idx); } },
                    createIndex(name, keyPath) { st.indexes.set(name, { name, keyPath }); }
                };
            }
            const dbHandle = {
                name: dbName,
                version: Math.max(dbState.version, version),
                onversionchange: null,
                objectStoreNames: { contains(name) { return dbState.stores.has(name); } },
                createObjectStore(name, opts = {}) {
                    const st = { name, keyPath: opts.keyPath || 'key', rows: new Map(), indexes: new Map() };
                    dbState.stores.set(name, st);
                    return wrapStoreDef(st);
                },
                close() {},
                transaction(storeName, mode = 'readonly') {
                    const st = dbState.stores.get(storeName);
                    if (!st) throw new Error('ObjectStore not found: ' + storeName);
                    let pendingOps = 0;
                    let aborted = false;
                    let finished = false;
                    const staged = [];
                    const tx = {
                        mode,
                        error: null,
                        oncomplete: null,
                        onerror: null,
                        onabort: null,
                        abort() {
                            if (finished) return;
                            aborted = true;
                            finished = true;
                            queueMicrotask(() => { if (typeof tx.onabort === 'function') tx.onabort({ target: tx }); });
                        },
                        objectStore(name) {
                            const target = dbState.stores.get(name);
                            return {
                                get(key) {
                                    stats.gets++;
                                    pendingOps++;
                                    const r = { result: undefined, error: null, onsuccess: null, onerror: null };
                                    queueMicrotask(() => {
                                        if (aborted) return;
                                        const found = target.rows.get(key);
                                        r.result = found !== undefined ? structuredClone(found) : undefined;
                                        if (typeof r.onsuccess === 'function') r.onsuccess({ target: r });
                                        pendingOps--;
                                        maybeFinish();
                                    });
                                    return r;
                                },
                                getAll() {
                                    stats.gets++;
                                    pendingOps++;
                                    const r = { result: [], error: null, onsuccess: null, onerror: null };
                                    queueMicrotask(() => {
                                        if (aborted) return;
                                        r.result = Array.from(target.rows.values()).map((v) => structuredClone(v));
                                        if (typeof r.onsuccess === 'function') r.onsuccess({ target: r });
                                        pendingOps--;
                                        maybeFinish();
                                    });
                                    return r;
                                },
                                put(value) {
                                    stats.puts++;
                                    pendingOps++;
                                    const r = { result: null, error: null, onsuccess: null, onerror: null };
                                    if (faults.putError) {
                                        queueMicrotask(() => {
                                            if (aborted) return;
                                            r.error = faults.putError;
                                            tx.error = faults.putError;
                                            aborted = true;
                                            finished = true;
                                            if (typeof r.onerror === 'function') r.onerror({ target: r });
                                            if (typeof tx.onerror === 'function') tx.onerror({ target: tx });
                                        });
                                        return r;
                                    }
                                    staged.push({ kind: 'put', store: target, key: value[target.keyPath], value: structuredClone(value) });
                                    queueMicrotask(() => {
                                        if (aborted) return;
                                        r.result = value[target.keyPath];
                                        if (typeof r.onsuccess === 'function') r.onsuccess({ target: r });
                                        pendingOps--;
                                        maybeFinish();
                                    });
                                    return r;
                                },
                                delete(key) {
                                    stats.deletes++;
                                    pendingOps++;
                                    const r = { result: undefined, error: null, onsuccess: null, onerror: null };
                                    staged.push({ kind: 'delete', store: target, key });
                                    queueMicrotask(() => {
                                        if (aborted) return;
                                        if (typeof r.onsuccess === 'function') r.onsuccess({ target: r });
                                        pendingOps--;
                                        maybeFinish();
                                    });
                                    return r;
                                },
                                index(idxName) {
                                    const idxDef = target.indexes.get(idxName);
                                    if (!idxDef) throw new Error('Index not found: ' + idxName);
                                    return {
                                        getAll(queryKey) {
                                            stats.gets++;
                                            pendingOps++;
                                            const r = { result: [], error: null, onsuccess: null, onerror: null };
                                            queueMicrotask(() => {
                                                if (aborted) return;
                                                const out = [];
                                                for (const row of target.rows.values()) {
                                                    if (queryKey === undefined || row[idxDef.keyPath] === queryKey) {
                                                        out.push(structuredClone(row));
                                                    }
                                                }
                                                r.result = out;
                                                if (typeof r.onsuccess === 'function') r.onsuccess({ target: r });
                                                pendingOps--;
                                                maybeFinish();
                                            });
                                            return r;
                                        }
                                    };
                                }
                            };
                        }
                    };
                    function maybeFinish() {
                        if (finished || aborted || pendingOps > 0) return;
                        finished = true;
                        queueMicrotask(() => {
                            if (aborted) return;
                            if (faults.txError) {
                                tx.error = faults.txError;
                                if (typeof tx.onerror === 'function') tx.onerror({ target: tx });
                                return;
                            }
                            for (const op of staged) {
                                if (op.kind === 'put') op.store.rows.set(op.key, structuredClone(op.value));
                                else if (op.kind === 'delete') op.store.rows.delete(op.key);
                            }
                            if (typeof tx.oncomplete === 'function') tx.oncomplete({ target: tx });
                        });
                    }
                    return tx;
                }
            };
            req.result = dbHandle;
            if (dbState.version < version) {
                dbState.version = version;
                if (typeof req.onupgradeneeded === 'function') {
                    req.onupgradeneeded({
                        target: {
                            result: dbHandle,
                            transaction: { objectStore(name) { return wrapStoreDef(dbState.stores.get(name)); } }
                        }
                    });
                }
            }
            if (typeof req.onsuccess === 'function') req.onsuccess({ target: req });
        });
        return req;
    }

    return { open, stats, faults, databases };
}

// ============================================================================
// Lightweight DOM Fixture Including All H4 + H5 + H6 Controls
// ============================================================================

function makeEl(tag, id = '') {
    const listeners = {};
    const attrs = {};
    const classes = new Set();
    let scrollCalls = 0;
    const el = {
        tagName: tag.toUpperCase(),
        id,
        type: tag === 'input' ? 'text' : '',
        style: {},
        hidden: false,
        disabled: false,
        checked: false,
        indeterminate: false,
        value: '',
        textContent: '',
        title: '',
        children: [],
        parentNode: null,
        files: [],
        currentTime: 0,
        duration: 3600,
        paused: true,
        muted: false,
        scrollTop: 0,
        clientHeight: 200,
        offsetTop: 0,
        offsetHeight: 40,
        _listeners: listeners,
        get _scrollCalls() { return scrollCalls; },
        get className() { return Array.from(classes).join(' '); },
        set className(val) {
            classes.clear();
            String(val || '').trim().split(/\s+/).forEach((c) => { if (c) classes.add(c); });
        },
        classList: {
            add(c) { classes.add(c); },
            remove(c) { classes.delete(c); },
            contains(c) { return classes.has(c); },
            toggle(c, force) {
                if (force === undefined) {
                    if (classes.has(c)) classes.delete(c); else classes.add(c);
                } else if (force) classes.add(c);
                else classes.delete(c);
            }
        },
        setAttribute(k, v) { attrs[k] = String(v); },
        getAttribute(k) { return Object.prototype.hasOwnProperty.call(attrs, k) ? attrs[k] : null; },
        removeAttribute(k) { delete attrs[k]; },
        appendChild(child) {
            child.parentNode = el;
            el.children.push(child);
            return child;
        },
        insertBefore(child, refNode) {
            child.parentNode = el;
            const idx = el.children.indexOf(refNode);
            if (idx >= 0) el.children.splice(idx, 0, child);
            else el.children.push(child);
            return child;
        },
        removeChild(child) {
            const idx = el.children.indexOf(child);
            if (idx >= 0) el.children.splice(idx, 1);
            child.parentNode = null;
            return child;
        },
        replaceChildren() {
            for (const c of el.children) c.parentNode = null;
            el.children = [];
        },
        addEventListener(evt, fn) {
            if (!listeners[evt]) listeners[evt] = [];
            listeners[evt].push(fn);
        },
        removeEventListener(evt, fn) {
            if (!listeners[evt]) return;
            listeners[evt] = listeners[evt].filter((f) => f !== fn);
        },
        dispatchEvent(evt) {
            const name = typeof evt === 'string' ? evt : evt.type;
            const payload = typeof evt === 'string'
                ? { type: name, target: el, preventDefault() {}, stopPropagation() {} }
                : Object.assign({ target: el, preventDefault() {}, stopPropagation() {} }, evt);
            for (const fn of (listeners[name] || []).slice()) fn(payload);
        },
        click(extra) {
            el.dispatchEvent(Object.assign({ type: 'click' }, extra || {}));
        },
        focus() {
            el._focused = true;
            el.dispatchEvent('focus');
        },
        blur() {
            el._focused = false;
            el.dispatchEvent('blur');
        },
        scrollIntoView() { scrollCalls++; },
        pause() { el.paused = true; },
        play() { el.paused = false; return Promise.resolve(); },
        load() {},
        querySelectorAll(sel) {
            const out = [];
            function walk(node) {
                for (const c of node.children || []) {
                    if (sel === '[data-preset-id]' && c.getAttribute('data-preset-id') !== null) out.push(c);
                    else if (sel.startsWith('.') && c.classList.contains(sel.slice(1))) out.push(c);
                    else if (sel === 'input' && c.tagName === 'INPUT') out.push(c);
                    walk(c);
                }
            }
            walk(el);
            return out;
        }
    };
    return el;
}

function createH6ModalHarness(opts = {}) {
    const ids = [
        'subtitleFormatterModal', 'vttFmtTitle', 'vttFmtBadges', 'vttFmtDraftStatus', 'vttFmtAlert',
        'vttFmtConflictBox', 'vttFmtConflictReloadBtn',
        'vttFmtDraftRecoveryBox', 'vttFmtDraftRecoveryTitle', 'vttFmtDraftRecoveryMsg',
        'vttFmtDraftSelectWrap', 'vttFmtDraftSelect',
        'vttFmtDraftRestoreBtn', 'vttFmtDraftForkBtn', 'vttFmtDraftTakeoverBtn',
        'vttFmtDraftBackupStoredBtn', 'vttFmtDraftDiscardBtn', 'vttFmtDraftDismissBtn',
        'vttFmtNewMetaBar', 'vttFmtNewLangInput', 'vttFmtNewLabelInput', 'vttFmtNewAccessSelect',
        'vttFmtNewOrderInput', 'vttFmtNewDefaultCheckbox',
        'vttFmtCloseBtn', 'vttFmtCancelBtn', 'vttFmtUndoBtn', 'vttFmtRedoBtn',
        'vttFmtPreviewStageBox', 'vttFmtVideoViewport', 'vttFmtPreviewControls',
        'vttFmtPlayPauseBtn', 'vttFmtSeekSlider', 'vttFmtTimeDisplay', 'vttFmtMuteBtn',
        'vttFmtPipBtn', 'vttFmtFullscreenBtn', 'vttFmtPreviewVideo', 'vttFmtPreviewStatus',
        'vttFmtSeekBackBtn', 'vttFmtSeekFwdBtn', 'vttFmtSeekSelectedCueBtn',
        'vttFmtCueCount', 'vttFmtOverlapSummaryBadge',
        'vttFmtAddCueBeforeBtn', 'vttFmtAddCueAfterBtn', 'vttFmtAddCueAtPlayheadBtn', 'vttFmtDeleteCueBtn',
        'vttFmtFollowPlaybackToggle', 'vttFmtFollowStatusBadge', 'vttFmtResumeFollowBtn',
        'vttFmtSelectionCountBadge', 'vttFmtSelectAllCuesBtn', 'vttFmtClearSelectionBtn',
        'vttFmtCueNavBar', 'vttFmtCuePagePrevBtn', 'vttFmtCuePageNextBtn', 'vttFmtCueWindowInfo',
        'vttFmtCueJumpInput', 'vttFmtCueJumpBtn', 'vttFmtCueList',
        'vttFmtScopeTrack', 'vttFmtScopeCue', 'vttFmtScopeCueLabel', 'vttFmtScopeBatch', 'vttFmtScopeBatchLabel',
        'vttFmtBatchSummaryBar', 'vttFmtBatchSummaryText', 'vttFmtBatchResetFormattingBtn',
        'vttFmtPresets', 'vttFmtUserPresetsGroup',
        'vttFmtPresetExportBtn', 'vttFmtPresetImportBtn', 'vttFmtPresetImportInput',
        'vttFmtUserPresetNameInput', 'vttFmtUserPresetCaptureSource',
        'vttFmtSaveNewPresetBtn', 'vttFmtUpdatePresetBtn', 'vttFmtCancelEditPresetBtn',
        'vttFmtUserPresetStatus', 'vttFmtUserPresetList',
        'vttFmtFontFamily', 'vttFmtFontSize', 'vttFmtFontSizeValue',
        'vttFmtBold', 'vttFmtItalic', 'vttFmtUnderline',
        'vttFmtColor', 'vttFmtColorMixedTag', 'vttFmtBgColor', 'vttFmtBgColorMixedTag',
        'vttFmtBgOpacity', 'vttFmtBgOpacityValue', 'vttFmtShadowMode',
        'vttFmtPlacementPreset', 'vttFmtLine', 'vttFmtLineValue', 'vttFmtLineAlign',
        'vttFmtPosition', 'vttFmtPositionValue', 'vttFmtWidth', 'vttFmtWidthValue', 'vttFmtAlign',
        'vttFmtSelectedCueBox', 'vttFmtSelectedCueTiming', 'vttFmtSelectedCueOverlapWarn',
        'vttFmtCueStartInput', 'vttFmtCueEndInput',
        'vttFmtCueStartMinusBtn', 'vttFmtCueStartPlusBtn', 'vttFmtCueEndMinusBtn', 'vttFmtCueEndPlusBtn',
        'vttFmtSetStartFromPlayheadBtn', 'vttFmtSetEndFromPlayheadBtn', 'vttFmtApplyTimingBtn',
        'vttFmtCueTimingError', 'vttFmtCueLineBreakInput', 'vttFmtCueLineBreakError',
        'vttFmtApplyCueTextBtn', 'vttFmtApplyLineBreakBtn', 'vttFmtSoftWrapBtn',
        'vttFmtResetLineBreakBtn', 'vttFmtClearCueOverrideBtn',
        'vttFmtImportBtn', 'vttFmtImportFileInput', 'vttFmtExportBtn',
        'vttFmtBackupExportBtn', 'vttFmtBackupImportBtn', 'vttFmtBackupImportInput',
        'vttFmtResetDefaultBtn', 'vttFmtRestoreOriginalBtn', 'vttFmtSaveBtn'
    ];

    const byId = {};
    for (const id of ids) {
        const tag = id.includes('LineBreakInput')
            ? 'textarea'
            : (id.includes('Select') || id.includes('FontFamily') || id.includes('ShadowMode') || id.includes('Align') || id.includes('CaptureSource')
                ? 'select'
                : (id.includes('Btn')
                    ? 'button'
                    : (id.includes('Input') || id.includes('Range') || id.includes('Slider') || id.includes('Checkbox') || id.includes('Toggle') || id.includes('Scope') || id === 'vttFmtBold' || id === 'vttFmtItalic' || id === 'vttFmtUnderline' || id === 'vttFmtColor' || id === 'vttFmtBgColor' || id === 'vttFmtFontSize' || id === 'vttFmtBgOpacity' || id === 'vttFmtLine' || id === 'vttFmtPosition' || id === 'vttFmtWidth'
                        ? 'input'
                        : 'div')));
        byId[id] = makeEl(tag, id);
    }
    byId.vttFmtPreviewVideo = makeEl('video', 'vttFmtPreviewVideo');
    byId.vttFmtFollowPlaybackToggle.checked = true;
    byId.vttFmtUserPresetCaptureSource.value = 'primary';

    // Populate static select options used in tests
    for (const val of ['none', 'soft', 'outline']) {
        const o = makeEl('option'); o.value = val; o.textContent = val; byId.vttFmtShadowMode.appendChild(o);
    }
    for (const val of ['default', 'bottom', 'aboveHardsub', 'middle', 'top', 'custom']) {
        const o = makeEl('option'); o.value = val; o.textContent = val; byId.vttFmtPlacementPreset.appendChild(o);
    }
    for (const val of ['', 'end', 'center', 'start']) {
        const o = makeEl('option'); o.value = val; o.textContent = val; byId.vttFmtLineAlign.appendChild(o);
    }
    for (const val of ['center', 'start', 'end']) {
        const o = makeEl('option'); o.value = val; o.textContent = val; byId.vttFmtAlign.appendChild(o);
    }

    const docListeners = {};
    const winListeners = {};
    const downloads = [];
    const blobStore = new Map();
    let blobSeq = 0;

    const doc = {
        hidden: false,
        activeElement: null,
        body: makeEl('body'),
        _listeners: docListeners,
        getElementById(id) { return byId[id] || null; },
        createElement(tag) {
            const el = makeEl(tag);
            if (tag === 'a') {
                el.click = function () {
                    downloads.push({ filename: el.download, href: el.href, blob: blobStore.get(el.href) || null });
                };
            }
            return el;
        },
        addEventListener(evt, fn) {
            if (!docListeners[evt]) docListeners[evt] = [];
            docListeners[evt].push(fn);
        },
        removeEventListener(evt, fn) {
            if (!docListeners[evt]) return;
            docListeners[evt] = docListeners[evt].filter((f) => f !== fn);
        },
        dispatchEvent(evt) {
            const name = typeof evt === 'string' ? evt : evt.type;
            const payload = typeof evt === 'string'
                ? { type: name, preventDefault() {} }
                : Object.assign({ preventDefault() {} }, evt);
            for (const fn of (docListeners[name] || []).slice()) fn(payload);
        }
    };

    const confirmCalls = [];
    const win = {
        confirm: opts.confirmFn || ((msg) => { confirmCalls.push(msg); return true; }),
        prompt: opts.promptFn || (() => null),
        _listeners: winListeners,
        addEventListener(evt, fn) {
            if (!winListeners[evt]) winListeners[evt] = [];
            winListeners[evt].push(fn);
        },
        removeEventListener(evt, fn) {
            if (!winListeners[evt]) return;
            winListeners[evt] = winListeners[evt].filter((f) => f !== fn);
        },
        dispatchEvent(evt) {
            const name = typeof evt === 'string' ? evt : evt.type;
            for (const fn of (winListeners[name] || []).slice()) fn(evt);
        }
    };

    const urlApi = {
        createObjectURL(blob) {
            const url = 'blob:h6-test-' + (++blobSeq);
            blobStore.set(url, blob);
            return url;
        },
        revokeObjectURL(url) { blobStore.delete(url); }
    };

    const fetchCalls = [];
    const fetchFn = opts.fetchFn || (async (url, init) => {
        fetchCalls.push({ url, method: (init && init.method) || 'GET' });
        if (url.endsWith('/preview-playback')) {
            return { ok: true, status: 200, json: async () => ({ available: false, reason: 'test-no-video' }) };
        }
        if (url.endsWith('/content')) {
            return { ok: true, status: 200, text: async () => opts.serverVtt || MULTI_CUE_VTT };
        }
        return { ok: true, status: 200, json: async () => ({ ok: true }) };
    });

    const modal = FormatterUi.initSubtitleFormatterModal({
        doc,
        win,
        tracksApi: opts.tracksApi || '/admin/screen/titles/t1/entries/e1/tracks',
        titleId: Object.prototype.hasOwnProperty.call(opts, 'titleId') ? opts.titleId : 'title-1',
        entryId: Object.prototype.hasOwnProperty.call(opts, 'entryId') ? opts.entryId : 'entry-1',
        accountId: Object.prototype.hasOwnProperty.call(opts, 'accountId') ? opts.accountId : 'acct-owner-1',
        draftStore: opts.draftStore,
        presetStore: opts.presetStore,
        autosaveDebounceMs: opts.autosaveDebounceMs !== undefined ? opts.autosaveDebounceMs : 25,
        autosaveMaxWaitMs: opts.autosaveMaxWaitMs !== undefined ? opts.autosaveMaxWaitMs : 80,
        fetchFn,
        urlApi,
        getCsrfHeaders: () => ({ 'X-CSRF-TOKEN': 'tok-h6' })
    });

    return { modal, byId, doc, win, downloads, confirmCalls, fetchCalls };
}

const MULTI_CUE_VTT = [
    'WEBVTT',
    '',
    '00:00:01.000 --> 00:00:04.000',
    'Câu 1: Trần Bình An bước vào trấn Ly Châu.',
    '',
    '00:00:02.000 --> 00:00:05.000',
    'Câu 2 (chú thích song song): Trần Bình An — thiếu niên hẻm Nê Bình.',
    '',
    '00:00:06.000 --> 00:00:09.000',
    'Câu 3: Ninh Diêu đứng trên tường thành.',
    '',
    '00:00:10.000 --> 00:00:13.000',
    'Câu 4: Kiếm khí dài ba vạn dặm.'
].join('\n');

function buildLongVtt(count) {
    const lines = ['WEBVTT', ''];
    for (let i = 0; i < count; i++) {
        const s = i * 2000;
        const e = s + 1500;
        lines.push(EditingCore.formatTimestampMs(s) + ' --> ' + EditingCore.formatTimestampMs(e));
        lines.push('Câu thoại tập dài #' + (i + 1) + ' — Kiếm Lai.');
        lines.push('');
    }
    return lines.join('\n');
}

function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }

// ============================================================================
// A. MULTI-SELECTION TESTS (H6-01 .. H6-03)
// ============================================================================

test('H6-01: Checkbox, Ctrl/Meta toggle, Shift range, valid non-nested HTML, and no unintended seek/primary-cue/history/draft side effects', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const h = createH6ModalHarness({ draftStore, presetStore });

    try {
        await h.modal.openForSubtitle({ id: 'sub-ms-1', languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'a1' }, { mode: 'format' });
        const putsBefore = fakeIdb.stats.puts;
        h.byId.vttFmtPreviewVideo.currentTime = 0.5;

        // Verify valid HTML: NO <input> nested inside any <button class="vtt-fmt-cue-item">!
        const cueButtons = h.byId.vttFmtCueList.querySelectorAll('.vtt-fmt-cue-item');
        assert.equal(cueButtons.length, 4);
        for (const btn of cueButtons) {
            assert.equal(btn.querySelectorAll('input').length, 0, 'Checkbox must NEVER be nested inside cue button');
        }

        const primaryBefore = h.modal.getSession().selectedCueKey;
        const revBefore = h.modal.getSession().studio.getState().revisionId;
        const checkboxes = h.byId.vttFmtCueList.querySelectorAll('.vtt-fmt-cue-checkbox');
        assert.equal(checkboxes.length, 4);

        // Checkbox click on cue #3 -> selects cue #3 without seeking video or replacing primary cue #1!
        checkboxes[2].click();
        assert.equal(h.modal.getSession().selectedCueKey, primaryBefore, 'Checkbox must NOT replace primary editor cue');
        assert.equal(h.byId.vttFmtPreviewVideo.currentTime, 0.5, 'Checkbox must NOT seek preview video');
        assert.equal(h.modal.getSession().studio.getState().selectedCueCount, 1);
        assert.equal(h.modal.getSession().studio.getState().undoCount, 0, 'Selection must NOT create Undo entry');
        assert.equal(h.modal.getSession().studio.getState().revisionId, revBefore, 'Selection must NOT dirty revision');
        assert.equal(h.byId.vttFmtSelectionCountBadge.textContent, 'Đã chọn 1 câu');

        // Ctrl/Meta click on cue #1 toggles it into multi-selection without seeking
        const btnsAfter1 = h.byId.vttFmtCueList.querySelectorAll('.vtt-fmt-cue-item');
        btnsAfter1[0].click({ ctrlKey: true });
        assert.equal(h.modal.getSession().studio.getState().selectedCueCount, 2);

        // Shift+Click on cue #4 selects contiguous range from anchor (#1) to #4 -> all 4 cues!
        const btnsAfter2 = h.byId.vttFmtCueList.querySelectorAll('.vtt-fmt-cue-item');
        btnsAfter2[3].click({ shiftKey: true });
        assert.equal(h.modal.getSession().studio.getState().selectedCueCount, 4);
        assert.equal(h.byId.vttFmtSelectionCountBadge.textContent, 'Đã chọn 4 câu');

        // Clear selection
        h.byId.vttFmtClearSelectionBtn.click();
        assert.equal(h.modal.getSession().studio.getState().selectedCueCount, 0);
        await sleep(50);
        assert.equal(fakeIdb.stats.puts, putsBefore, 'Multi-selection alone must produce ZERO draft writes');
    } finally {
        h.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});

test('H6-02: Select all across 1,500-cue document, Shift range across windows, and Ctrl+A keyboard/IME safety', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const longVtt = buildLongVtt(1500);
    const h = createH6ModalHarness({ draftStore, presetStore, serverVtt: longVtt });

    try {
        await h.modal.openForSubtitle({ id: 'sub-1500-sel', languageCode: 'vi', displayLabel: '1500', subtitleMediaAssetId: 'a1500' }, { mode: 'format' });
        assert.equal(h.byId.vttFmtCueList.children.length, 150, 'DOM stays bounded to 150 cues');

        // Select All selects ALL 1,500 cues in document, not just 150 visible DOM nodes!
        h.byId.vttFmtSelectAllCuesBtn.click();
        assert.equal(h.modal.getSession().studio.getState().selectedCueCount, 1500);
        assert.equal(h.byId.vttFmtSelectionCountBadge.textContent, 'Đã chọn 1500 câu');

        // Clear selection, then Shift-select across rendering windows (cue #10 -> page next -> cue #200)
        h.byId.vttFmtClearSelectionBtn.click();
        const cbsPage1 = h.byId.vttFmtCueList.querySelectorAll('.vtt-fmt-cue-checkbox');
        cbsPage1[9].click(); // cue #10 (index 9)
        h.byId.vttFmtCuePageNextBtn.click(); // window 151..300
        const cbsPage2 = h.byId.vttFmtCueList.querySelectorAll('.vtt-fmt-cue-checkbox');
        cbsPage2[49].click({ shiftKey: true }); // cue #200 (index 199)
        assert.equal(h.modal.getSession().studio.getState().selectedCueCount, 191, 'Range 10..200 inclusive across windows = 191 cues');

        // Ctrl+A while focused inside dialogue textarea MUST NOT intercept native text selection!
        h.byId.vttFmtClearSelectionBtn.click();
        h.doc.activeElement = h.byId.vttFmtCueLineBreakInput;
        let prevented = false;
        h.doc.dispatchEvent({ type: 'keydown', key: 'a', ctrlKey: true, target: h.byId.vttFmtCueLineBreakInput, preventDefault() { prevented = true; } });
        assert.equal(prevented, false, 'Ctrl+A inside textarea must preserve native text selection');
        assert.equal(h.modal.getSession().studio.getState().selectedCueCount, 0);

        // Ctrl+A during IME composition MUST NOT trigger select-all!
        h.doc.activeElement = h.byId.vttFmtCueList;
        h.doc.dispatchEvent({ type: 'keydown', key: 'a', ctrlKey: true, isComposing: true, target: h.byId.vttFmtCueList, preventDefault() { prevented = true; } });
        assert.equal(h.modal.getSession().studio.getState().selectedCueCount, 0);

        // Ctrl+A outside text inputs selects ALL 1,500 cues!
        h.doc.dispatchEvent({ type: 'keydown', key: 'a', ctrlKey: true, target: h.byId.vttFmtCueList, preventDefault() { prevented = true; } });
        assert.equal(prevented, true);
        assert.equal(h.modal.getSession().studio.getState().selectedCueCount, 1500);
    } finally {
        h.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});

test('H6-03: Stable cueKey multi-selection survives insertion, timestamp reordering, deletion cleanup, and Undo/Redo', () => {
    const studio = EditingCore.createStudioDocumentController(FormatterCore.parseWebVtt(MULTI_CUE_VTT));
    const cues0 = studio.getState().cues;
    const k1 = cues0[0].cueKey;
    const k2 = cues0[1].cueKey;
    const k4 = cues0[3].cueKey;

    studio.setCueSelection([k2, k4]);
    assert.deepEqual(studio.getState().selectedCueKeys, [k2, k4]);

    // Insert a new cue before k1 -> shifts array indices, but selected keys remain strictly [k2, k4]!
    studio.addCueBefore(k1, { text: 'Mở đầu mới', startMs: 0, endMs: 500 });
    assert.deepEqual(studio.getState().selectedCueKeys, [k2, k4]);

    // Reorder k4 to timestamp 00:00:00.600 -> moves before k1 & k2, selection follows k4 cleanly!
    studio.editCueTiming(k4, '00:00:00.600', '00:00:00.900');
    assert.deepEqual(studio.getState().selectedCueKeys, [k4, k2]);

    // Delete k2 -> stale k2 is removed automatically, k4 stays selected!
    studio.deleteCue(k2);
    assert.deepEqual(studio.getState().selectedCueKeys, [k4]);

    // Undo deletion -> k4 remains selected (no spurious transfer to unrelated cue)
    studio.undo();
    assert.deepEqual(studio.getState().selectedCueKeys, [k4]);
});

// ============================================================================
// B. BATCH FORMATTING & MIXED-VALUE SEMANTICS (H6-04 .. H6-07)
// ============================================================================

test('H6-04: Batch formatting changes ONLY modified attribute, preserves heterogeneous properties, and displays truthful mixed values', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const h = createH6ModalHarness({ draftStore, presetStore });

    try {
        await h.modal.openForSubtitle({ id: 'sub-batch-mix', languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'a1' }, { mode: 'format' });
        const studio = h.modal.getSession().studio;
        const [c1, c2, c3] = studio.getState().cues;

        // Give c1 and c2 completely different fonts, sizes, bold, colors, and positions
        studio.batchApplyStylePreset([c1.cueKey], {
            style: { fontFamilyId: 'serif-cinema', fontSizePercent: 120, bold: true, color: '#ff0000' },
            placement: { preset: 'top', line: 12, lineAlign: 'start', position: 25, align: 'start', size: 60 }
        });
        studio.batchApplyStylePreset([c2.cueKey], {
            style: { fontFamilyId: 'monospace-sub', fontSizePercent: 90, bold: false, color: '#00ff00' },
            placement: { preset: 'bottom', line: 88, lineAlign: 'end', position: 75, align: 'end', size: 80 }
        });

        // Multi-select c1 and c2 (leave c3 untouched!)
        studio.setCueSelection([c1.cueKey, c2.cueKey]);
        studio.setScope('batch');
        h.modal.getSession().scope = 'batch';
        // Trigger UI sync via scope radio change
        h.byId.vttFmtScopeBatch.checked = true;
        h.byId.vttFmtScopeBatch.dispatchEvent('change');

        // Verify truthful mixed-value indicators in UI (NEVER fabricating shared values!)
        assert.equal(h.byId.vttFmtFontFamily.value, '__mixed__');
        assert.equal(h.byId.vttFmtFontSizeValue.textContent, 'Nhiều giá trị');
        assert.equal(h.byId.vttFmtBold.indeterminate, true);
        assert.equal(h.byId.vttFmtColorMixedTag.style.display, 'inline-block');
        assert.equal(h.byId.vttFmtLineValue.textContent, 'Nhiều giá trị');
        assert.equal(h.byId.vttFmtAlign.value, '__mixed__');

        // Change ONLY foreground color to #ffe600 across [c1, c2]
        h.byId.vttFmtColor.value = '#ffe600';
        h.byId.vttFmtColor.dispatchEvent('input');
        h.byId.vttFmtColor.dispatchEvent('change');

        const ovs = studio.getState().formattingState.cueOverridesByKey;
        assert.equal(ovs[c1.cueKey].style.color, '#ffe600');
        assert.equal(ovs[c2.cueKey].style.color, '#ffe600');
        // Unrelated heterogeneous properties MUST be 100% preserved!
        assert.equal(ovs[c1.cueKey].style.fontFamilyId, 'serif-cinema');
        assert.equal(ovs[c1.cueKey].style.fontSizePercent, 120);
        assert.equal(ovs[c1.cueKey].style.bold, true);
        assert.equal(ovs[c1.cueKey].placement.line, 12);
        assert.equal(ovs[c2.cueKey].style.fontFamilyId, 'monospace-sub');
        assert.equal(ovs[c2.cueKey].style.fontSizePercent, 90);
        assert.equal(ovs[c2.cueKey].style.bold, false);
        assert.equal(ovs[c2.cueKey].placement.line, 88);
        // Untouched c3 remains untouched!
        assert.equal(ovs[c3.cueKey], undefined);
        // Color mixed tag clears now that both share #ffe600, while font stays __mixed__!
        assert.equal(h.byId.vttFmtColorMixedTag.style.display, 'none');
        assert.equal(h.byId.vttFmtFontFamily.value, '__mixed__');
    } finally {
        h.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});

test('H6-05: One batch = one Undo/Redo transaction, coalesced 50-cue slider gesture = one Undo, and atomic rejection of invalid batch ops', () => {
    const studio = EditingCore.createStudioDocumentController(FormatterCore.parseWebVtt(buildLongVtt(60)));
    const first50 = studio.getState().cues.slice(0, 50).map((c) => c.cueKey);

    // Drag font-size slider 5 times over 50 selected cues (transient) + commit -> MUST be 1 Undo entry!
    for (const sz of [104, 108, 112, 116, 124]) {
        const r = studio.batchUpdateStyleFields(first50, { fontSizePercent: sz }, { transient: true, gestureKey: 'batch-style:fontSizePercent' });
        assert.equal(r.ok, true);
    }
    studio.commitPendingGesture();
    assert.equal(studio.getState().undoCount, 1, '50-cue slider drag must produce exactly ONE Undo entry');
    assert.equal(studio.getState().formattingState.cueOverridesByKey[first50[49]].style.fontSizePercent, 124);

    // Single Undo reverts all 50 cues at once!
    studio.undo();
    assert.equal(studio.getState().formattingState.cueOverridesByKey[first50[0]], undefined);
    assert.equal(studio.getState().formattingState.cueOverridesByKey[first50[49]], undefined);
    assert.equal(studio.getState().canRedo, true);

    // Single Redo restores all 50 cues at once!
    studio.redo();
    assert.equal(studio.getState().formattingState.cueOverridesByKey[first50[49]].style.fontSizePercent, 124);

    // Atomic rejection: invalid cue key or invalid attribute rejects cleanly with ZERO partial mutation!
    const badKeyRes = studio.batchUpdateStyleFields([first50[0], 'cue-nonexistent'], { color: '#112233' });
    assert.equal(badKeyRes.ok, false);
    assert.equal(studio.getState().formattingState.cueOverridesByKey[first50[0]].style.color, undefined);

    const badAttrRes = studio.batchUpdateStyleFields(first50, { color: 'javascript:alert(1)' });
    assert.equal(badAttrRes.ok, false);
    assert.equal(studio.getState().formattingState.cueOverridesByKey[first50[0]].style.color, undefined);
});

test('H6-06 & H6-07: Batch formatting reset preserves dialogue & manual line breaks, preserves H4 pending/invalid inputs, and serializes cleanly to WebVTT', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const h = createH6ModalHarness({ draftStore, presetStore });

    try {
        await h.modal.openForSubtitle({ id: 'sub-reset-lb', languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'a1' }, { mode: 'format' });
        const studio = h.modal.getSession().studio;
        const [c1, c2] = studio.getState().cues;

        // Apply manual line break + color + top placement to c1, and style to c2
        studio.editCueText(c1.cueKey, 'Câu 1: Trần Bình An\nbước vào trấn Ly Châu.', { lineBreakOnly: true });
        studio.batchApplyStylePreset([c1.cueKey, c2.cueKey], {
            style: { color: '#ffd700', bold: true },
            placement: { preset: 'top', line: 12, lineAlign: 'start', position: 50, align: 'center', size: 88 }
        });

        // Verify WebVTT serialization preserves intended cues, dialogue, timing, and per-cue formatting
        const vttOut = studio.serialize().vttText;
        assert.match(vttOut, /line:12%,start/);
        assert.match(vttOut, /Câu 1: Trần Bình An\nbước vào trấn Ly Châu\./);

        // Leave an INVALID pending dialogue draft in cue #1 textarea (H4-B01/B02 test!)
        h.byId.vttFmtCueLineBreakInput.value = 'Lời thoại đang lỗi\n\ndòng trống';
        h.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        h.byId.vttFmtCueLineBreakInput.blur();
        assert.equal(h.modal.getSession().hasInvalidTextDraft, true);

        // Select c1 & c2 and click Batch Reset Formatting -> must clear style/placement, KEEP manual line break AND keep pending invalid text draft!
        studio.setCueSelection([c1.cueKey, c2.cueKey]);
        studio.setScope('batch');
        h.byId.vttFmtScopeBatch.checked = true;
        h.byId.vttFmtScopeBatch.dispatchEvent('change');
        h.byId.vttFmtBatchResetFormattingBtn.click();

        const ov1 = studio.getState().formattingState.cueOverridesByKey[c1.cueKey];
        assert.ok(ov1 && Array.isArray(ov1.lines), 'Manual line break MUST be preserved after batch formatting reset');
        assert.deepEqual(ov1.lines, ['Câu 1: Trần Bình An', 'bước vào trấn Ly Châu.']);
        assert.equal(ov1.style, undefined);
        assert.equal(ov1.placement, undefined);
        assert.equal(studio.getState().formattingState.cueOverridesByKey[c2.cueKey], undefined);
        assert.equal(h.byId.vttFmtCueLineBreakInput.value, 'Lời thoại đang lỗi\n\ndòng trống', 'H4 pending invalid dialogue must NOT be discarded by batch reset');
        assert.equal(h.modal.getSession().hasInvalidTextDraft, true);
    } finally {
        h.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});

// ============================================================================
// C. FOLLOW PLAYBACK & AUTOMATIC SCROLLING (H6-08 .. H6-09)
// ============================================================================

test('H6-08 & H6-09: Follow playback highlights overlapping cues, pages across 150-cue windows, suspends during editing/manual-nav, resumes, never steals focus/writes drafts, and cleans listeners', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const longVtt = buildLongVtt(400) + '\n00:00:00.200 --> 00:00:01.400\nChú thích song song trùng giờ câu 1.\n';
    const h = createH6ModalHarness({ draftStore, presetStore, serverVtt: longVtt });

    try {
        await h.modal.openForSubtitle({ id: 'sub-follow', languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'a1' }, { mode: 'format' });
        const putsBefore = fakeIdb.stats.puts;
        const primaryBefore = h.modal.getSession().selectedCueKey;
        const undoBefore = h.modal.getSession().studio.getState().undoCount;

        // 1. Overlapping cues at t=0.5s -> BOTH cue #1 and overlapping annotation highlighted!
        h.byId.vttFmtPreviewVideo.currentTime = 0.5;
        h.byId.vttFmtPreviewVideo.dispatchEvent('timeupdate');
        assert.equal(h.modal.getSession().playbackFollow.activeCueKeys.length, 2, 'Both overlapping active cues must be highlighted');
        const playingRows = h.byId.vttFmtCueList.querySelectorAll('.is-playing');
        assert.ok(playingRows.length >= 2);

        // 2. Seek to cue #250 (t = 249 * 2 + 0.5 = 498.5s) -> auto-pages window from 0..149 to 150..299!
        h.byId.vttFmtPreviewVideo.currentTime = 498.5;
        h.byId.vttFmtPreviewVideo.dispatchEvent('seeked');
        assert.equal(h.modal.getSession().cueListWindowStart, 150, 'Follow playback must switch window to active cue');
        assert.equal(h.modal.getSession().selectedCueKey, primaryBefore, 'Playback MUST NOT replace primary editor cue');
        assert.equal(h.modal.getSession().studio.getState().undoCount, undoBefore, 'Playback MUST NOT create Undo entry');
        await sleep(50);
        assert.equal(fakeIdb.stats.puts, putsBefore, 'Playback MUST NOT trigger H5 autosave');

        // 3. Focusing dialogue textarea suspends auto-follow; seeking to cue #350 must NOT rip window away or steal focus!
        h.doc.activeElement = h.byId.vttFmtCueLineBreakInput;
        h.byId.vttFmtCueLineBreakInput.focus();
        assert.equal(h.modal.getSession().playbackFollow.suspended, true);
        assert.equal(h.byId.vttFmtResumeFollowBtn.style.display, 'inline-flex');

        h.byId.vttFmtPreviewVideo.currentTime = 698.5; // cue #350 -> window 300..449
        h.byId.vttFmtPreviewVideo.dispatchEvent('timeupdate');
        assert.equal(h.modal.getSession().cueListWindowStart, 150, 'Suspended auto-follow must NOT change window while editing');
        assert.equal(h.doc.activeElement, h.byId.vttFmtCueLineBreakInput, 'Playback must NOT steal keyboard focus');

        // 4. Clicking Resume immediately jumps window to active cue #350 (clamped to maxStart 251 for 401 cues -> window 252..401)!
        h.byId.vttFmtResumeFollowBtn.click();
        assert.equal(h.modal.getSession().playbackFollow.suspended, false);
        assert.equal(h.modal.getSession().cueListWindowStart, 251);
        assert.ok(h.byId.vttFmtCueList.children.some((row) => row.getAttribute('data-cue-index') === '350'), 'Cue #350 must be rendered in active window');

        // 5. Manual pagination suspends auto-follow too
        h.byId.vttFmtCuePagePrevBtn.click();
        assert.equal(h.modal.getSession().playbackFollow.suspended, true);
        assert.equal(h.modal.getSession().playbackFollow.suspendReason, 'manual-nav');
    } finally {
        h.modal.destroy();
        // Verify ALL document/video/list listeners were cleaned up on destroy!
        assert.equal((h.doc._listeners.keydown || []).length, 0, 'keydown listener must be removed on destroy');
        assert.equal((h.doc._listeners.visibilitychange || []).length, 0, 'visibilitychange listener must be removed on destroy');
        assert.equal((h.byId.vttFmtPreviewVideo._listeners.timeupdate || []).length, 0, 'timeupdate listener must be removed on destroy');
        assert.equal((h.byId.vttFmtPreviewVideo._listeners.seeked || []).length, 0, 'seeked listener must be removed on destroy');
        await draftStore.close();
        await presetStore.close();
    }
});

// ============================================================================
// D. REUSABLE NAMED STYLE PRESETS (H6-10 .. H6-11)
// ============================================================================

test('H6-10: Preset CRUD, cross-episode reuse, account isolation, snapshot-copy (no retroactive edits), and independence from draft cleanup', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });

    // Episode 1 (Account A)
    const ep1 = createH6ModalHarness({ draftStore, presetStore, accountId: 'acct-A', titleId: 't1', entryId: 'ep-1' });
    // Episode 2 (Account A — DIFFERENT episode!)
    const ep2 = createH6ModalHarness({ draftStore, presetStore, accountId: 'acct-A', titleId: 't1', entryId: 'ep-2' });
    // Episode 1 (Account B — DIFFERENT account!)
    const acctB = createH6ModalHarness({ draftStore, presetStore, accountId: 'acct-B', titleId: 't1', entryId: 'ep-1' });

    try {
        await ep1.modal.openForSubtitle({ id: 'sub-ep1', languageCode: 'vi', displayLabel: 'Tập 1', subtitleMediaAssetId: 'a1' }, { mode: 'format' });
        const studio1 = ep1.modal.getSession().studio;
        const [c1, c2] = studio1.getState().cues;

        // Configure "Tên nhân vật" formatting on cue #1 (middle-left gold outline)
        studio1.setScope('cue');
        studio1.batchApplyStylePreset([c1.cueKey], {
            style: { fontFamilyId: 'serif-cinema', fontSizePercent: 112, bold: true, color: '#ffd54f', backgroundOpacity: 0, shadowMode: 'outline' },
            placement: { preset: 'custom', line: 50, lineAlign: 'center', position: 22, align: 'start', size: 42 }
        });
        const undoBeforePresetCrud = studio1.getState().undoCount;

        // Create preset "Tên nhân vật"
        ep1.modal.getSession().scope = 'cue';
        const createRes = await ep1.modal.handleSaveNewUserPreset('Tên nhân vật', 'Chú thích tên nhân vật bên trái');
        assert.equal(createRes.ok, true);
        assert.equal(studio1.getState().undoCount, undoBeforePresetCrud, 'Preset CRUD must NOT pollute document Undo history');

        // Duplicate, Rename, and Edit
        const dupRes = await ep1.modal.handleDuplicateUserPreset(createRes.preset.presetId);
        assert.equal(dupRes.ok, true);
        assert.match(dupRes.preset.name, /bản sao/);

        const renRes = await ep1.modal.handleRenameUserPreset(dupRes.preset.presetId, 'Thơ');
        assert.equal(renRes.ok, true);
        assert.equal(renRes.preset.name, 'Thơ');

        // Apply "Tên nhân vật" to [c1, c2] in Episode 1
        studio1.setCueSelection([c1.cueKey, c2.cueKey]);
        studio1.setScope('batch');
        ep1.modal.getSession().scope = 'batch';
        const applyRes = ep1.modal.handleApplyUserPreset(createRes.preset);
        assert.equal(applyRes.ok, true);
        assert.equal(studio1.getState().formattingState.cueOverridesByKey[c2.cueKey].style.color, '#ffd54f');

        // Edit "Tên nhân vật" to blue (#00ccff) and then delete "Thơ" -> MUST NOT retroactively change c2!
        studio1.updateStyleField('cue', c1.cueKey, 'color', '#00ccff');
        ep1.modal.getSession().scope = 'cue';
        const updRes = await ep1.modal.handleUpdateUserPreset(createRes.preset.presetId, 'Tên nhân vật');
        assert.equal(updRes.ok, true);
        assert.equal(updRes.preset.style.color, '#00ccff');
        assert.equal(studio1.getState().formattingState.cueOverridesByKey[c2.cueKey].style.color, '#ffd54f', 'Editing a preset MUST NOT retroactively alter previously formatted cues');

        // Delete draft in Episode 1 -> MUST NOT delete presets!
        await ep1.modal.flushDraftAutosaveNow();
        await draftStore.deleteDraft(ep1.modal.getSession().draft.draftKey);

        // Open Episode 2 (same Account A) -> presets persist across episodes!
        await ep2.modal.openForSubtitle({ id: 'sub-ep2', languageCode: 'vi', displayLabel: 'Tập 2', subtitleMediaAssetId: 'a2' }, { mode: 'format' });
        await ep2.modal.refreshUserPresets();
        assert.equal(ep2.modal.getSession().presets.items.length, 2);
        const reused = ep2.modal.getSession().presets.items.find((p) => p.name === 'Tên nhân vật');
        assert.ok(reused);
        assert.equal(reused.style.color, '#00ccff');

        // Delete preset "Thơ" in Episode 2
        const delRes = await ep2.modal.handleDeleteUserPreset(renRes.preset.presetId);
        assert.equal(delRes.ok, true);
        assert.equal(ep2.modal.getSession().presets.items.length, 1);

        // Open Episode 1 as Account B -> strict account isolation (0 presets visible!)
        await acctB.modal.openForSubtitle({ id: 'sub-ep1', languageCode: 'vi', displayLabel: 'Tập 1', subtitleMediaAssetId: 'a1' }, { mode: 'format' });
        await acctB.modal.refreshUserPresets();
        assert.equal(acctB.modal.getSession().presets.items.length, 0, 'Account B must NOT see Account A presets');
    } finally {
        ep1.modal.destroy();
        ep2.modal.destroy();
        acctB.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});

test('H6-11: Preset JSON backup export/import, conflict protection, untrusted validation rejection, mixed-source capture, and storage failure handling', async () => {
    const fakeIdb = createFakeIndexedDB();
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const h = createH6ModalHarness({ draftStore, presetStore });

    try {
        await h.modal.openForSubtitle({ id: 'sub-p-io', languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'a1' }, { mode: 'format' });
        const studio = h.modal.getSession().studio;
        const [c1, c2] = studio.getState().cues;

        // Mixed values across c1 & c2 -> uniform capture captures ONLY shared fields (never ambiguous mixed ones!)
        studio.batchApplyStylePreset([c1.cueKey], { style: { fontFamilyId: 'serif-cinema', color: '#ff0000', bold: true } });
        studio.batchApplyStylePreset([c2.cueKey], { style: { fontFamilyId: 'monospace-sub', color: '#00ff00', bold: true } });
        studio.setCueSelection([c1.cueKey, c2.cueKey]);
        studio.setScope('batch');
        h.byId.vttFmtScopeBatch.checked = true;
        h.byId.vttFmtScopeBatch.dispatchEvent('change');
        assert.equal(h.byId.vttFmtUserPresetCaptureSource.style.display, 'block', 'Mixed-value capture source choice must be visible');
        h.byId.vttFmtUserPresetCaptureSource.value = 'uniform';
        const savedUniform = await h.modal.handleSaveNewUserPreset('Thư pháp');
        assert.equal(savedUniform.ok, true);
        assert.equal(savedUniform.preset.style.bold, true);
        assert.equal(savedUniform.preset.style.color, undefined, 'Mixed color must NOT be silently captured in uniform mode');

        // Export JSON backup
        const exported = h.modal.handleExportUserPresets();
        assert.equal(exported.ok, true);
        assert.equal(h.downloads.length, 1);

        // Reject malformed, oversized, unsupported version, XSS/unsafe, extra-field, and prototype-pollution backups without touching existing presets!
        assert.equal((await presetStore.importPresetBackup('acct-owner-1', '{bad json')).ok, false);
        assert.equal((await presetStore.importPresetBackup('acct-owner-1', 'x'.repeat(PresetStoreMod.MAX_PRESET_BACKUP_BYTES + 10))).ok, false);
        assert.equal((await presetStore.importPresetBackup('acct-owner-1', JSON.stringify({ format: PresetStoreMod.PRESET_BACKUP_FORMAT, schemaVersion: 99, presets: [] }))).ok, false);
        assert.equal((await presetStore.importPresetBackup('acct-owner-1', JSON.stringify({
            format: PresetStoreMod.PRESET_BACKUP_FORMAT, schemaVersion: 1,
            presets: [{ presetId: 'p_xss', name: '<script>alert(1)</script>', style: { bold: true } }]
        }))).ok, false);
        assert.equal((await presetStore.importPresetBackup('acct-owner-1', JSON.stringify({
            format: PresetStoreMod.PRESET_BACKUP_FORMAT, schemaVersion: 1,
            presets: [{ presetId: 'p_secret', name: 'Leak', style: { bold: true }, dialogue: 'forbidden', csrfToken: 'secret' }]
        }))).ok, false);
        assert.equal((await presetStore.importPresetBackup('acct-owner-1', '{"format":"kiemlai.subtitle.style.presets","schemaVersion":1,"presets":[{"presetId":"p_proto","name":"Proto","style":{"__proto__":{"polluted":true},"bold":true}}]}')).ok, false);

        // Duplicate ID/name conflict NEVER silently overwrites (reject by default; duplicate creates new name!)
        const conflictRes = await presetStore.importPresetBackup('acct-owner-1', exported.jsonText, { conflictStrategy: 'reject' });
        assert.equal(conflictRes.ok, false);
        assert.equal(conflictRes.code, 'PRESET_CONFLICT');

        const dupImportRes = await presetStore.importPresetBackup('acct-owner-1', exported.jsonText, { conflictStrategy: 'duplicate' });
        assert.equal(dupImportRes.ok, true);
        assert.equal(dupImportRes.duplicatedCount, 1);
        const afterList = await presetStore.listPresets('acct-owner-1');
        assert.equal(afterList.presets.length, 2);

        // Storage failure (QuotaExceededError) reports truthful error
        const failingIdb = createFakeIndexedDB({ putError: { name: 'QuotaExceededError', message: 'Full' } });
        const failStore = PresetStoreMod.createPresetStore({ indexedDB: failingIdb });
        const failSave = await failStore.savePreset('acct-owner-1', { name: 'Địa danh', style: { bold: true } });
        assert.equal(failSave.ok, false);
        assert.equal(failSave.code, 'QUOTA_EXCEEDED');
        await failStore.close();
    } finally {
        h.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});

// ============================================================================
// E. H4/H5 REGRESSION & 1,500-CUE PERFORMANCE (H6-12 .. H6-13)
// ============================================================================

test('H6-12 & H6-13: Batch edits survive H5 autosave/recovery, JSON draft backup & VTT export; 1,500-cue batch ops stay fast with bounded writes and 0 POSTs', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const longVtt = buildLongVtt(1500);

    const h1 = createH6ModalHarness({ draftStore, presetStore, serverVtt: longVtt, autosaveDebounceMs: 30, autosaveMaxWaitMs: 120 });
    const h2 = createH6ModalHarness({ draftStore, presetStore, serverVtt: longVtt });

    try {
        await h1.modal.openForSubtitle({ id: 'sub-1500-h6', languageCode: 'vi', displayLabel: 'Tập dài 1500', subtitleMediaAssetId: 'a1500' }, { mode: 'format' });
        const studio1 = h1.modal.getSession().studio;
        const target200 = studio1.getState().cues.slice(0, 200).map((c) => c.cueKey);

        const putsBefore = fakeIdb.stats.puts;
        const t0 = performance.now();
        studio1.setCueSelection(target200);
        studio1.setScope('batch');
        h1.byId.vttFmtScopeBatch.checked = true;
        h1.byId.vttFmtScopeBatch.dispatchEvent('change');

        // Apply batch color + batch bold across 200 cues -> debounces into ONE storage write!
        h1.byId.vttFmtColor.value = '#ffea00';
        h1.byId.vttFmtColor.dispatchEvent('input');
        h1.byId.vttFmtColor.dispatchEvent('change');
        h1.byId.vttFmtBold.checked = true;
        h1.byId.vttFmtBold.dispatchEvent('change');
        const batchMs = performance.now() - t0;

        await sleep(80);
        await h1.modal.waitForDraftQueue();
        assert.equal(fakeIdb.stats.puts - putsBefore, 1, 'Batch edits must coalesce into 1 bounded H5 draft write (never 200 per-cue writes)');
        assert.equal(h1.fetchCalls.filter((c) => c.method === 'POST').length, 0, 'Zero server POSTs during batch editing');
        assert.ok(batchMs < 1500, '200-cue batch on 1,500-cue document must stay fast (' + batchMs.toFixed(1) + 'ms)');

        // Export H5 draft JSON backup AND .vtt export
        h1.byId.vttFmtBackupExportBtn.click();
        h1.byId.vttFmtExportBtn.click();
        assert.equal(h1.downloads.length, 2);
        const exportedVtt = await h1.downloads[1].blob.text();
        assert.match(exportedVtt, /#ffea00/i);

        // Simulated reload: open h2 and restore H5 draft -> all 200 batch-formatted cues survive, selection is transient (0), primary cue coherent!
        await h2.modal.openForSubtitle({ id: 'sub-1500-h6', languageCode: 'vi', displayLabel: 'Tập dài 1500', subtitleMediaAssetId: 'a1500' }, { mode: 'format' });
        assert.equal(h2.modal.getSession().draft.recoveryMode, 'recovery');
        h2.byId.vttFmtDraftRestoreBtn.click();

        const st2 = h2.modal.getSession().studio.getState();
        assert.equal(st2.cueCount, 1500);
        assert.equal(st2.selectedCueCount, 0, 'Multi-selection is transient across reload');
        assert.ok(st2.selectedCueKey, 'Primary cue remains coherent after restore');
        assert.equal(st2.formattingState.cueOverridesByKey[target200[0]].style.color, '#ffea00');
        assert.equal(st2.formattingState.cueOverridesByKey[target200[199]].style.bold, true);
        assert.equal(st2.dirty, true);
    } finally {
        h1.modal.destroy();
        h2.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});

// ============================================================================
// F. CORRECTIVE01 REGRESSIONS — H6-B01 & H6-B02
// ============================================================================

test('H6-B01-1: Mixed placement summary resolves imported WebVTT cue settings, track placement, and per-cue overrides without mutating cue settings', () => {
    const importedVtt = [
        'WEBVTT',
        '',
        '00:00:01.000 --> 00:00:03.000 line:20%,start position:15% align:start size:45%',
        'A',
        '',
        '00:00:04.000 --> 00:00:06.000 line:80%,end position:85% align:end size:50%',
        'B',
        '',
        '00:00:07.000 --> 00:00:09.000 line:-1 position:105%',
        'C (unsupported negative line & out-of-range position)',
        '',
        '00:00:10.000 --> 00:00:12.000',
        'D (default player placement)'
    ].join('\n');

    const doc = FormatterCore.parseWebVtt(importedVtt);
    const studio = EditingCore.createStudioDocumentController(doc);
    const [cA, cB, cC, cD] = studio.getState().cues;
    const origASettings = JSON.stringify(cA.settingsMap);
    const origBSettings = JSON.stringify(cB.settingsMap);

    // 1. Exact reproduction: two cues with distinct imported WebVTT placement settings
    const sAB = studio.computeSelectionFormattingSummary([cA.cueKey, cB.cueKey]);
    assert.equal(sAB.placement.position.mixed, true, 'position must be mixed');
    assert.equal(sAB.placement.line.mixed, true, 'line must be mixed');
    assert.equal(sAB.placement.lineAlign.mixed, true, 'lineAlign must be mixed');
    assert.equal(sAB.placement.size.mixed, true, 'size must be mixed');
    assert.equal(sAB.placement.align.mixed, true, 'align must be mixed');
    assert.equal(sAB.hasAnyMixed, true);

    // Original settingsMap must NEVER be mutated by computing the summary
    assert.equal(JSON.stringify(studio.getState().cues[0].settingsMap), origASettings);
    assert.equal(JSON.stringify(studio.getState().cues[1].settingsMap), origBSettings);

    // 2. Single cue with imported WebVTT settings reports exact resolved supported values
    const sA = studio.computeSelectionFormattingSummary([cA.cueKey]);
    assert.equal(sA.hasAnyMixed, false);
    assert.equal(sA.placement.line.value, 20);
    assert.equal(sA.placement.lineAlign.value, 'start');
    assert.equal(sA.placement.position.value, 15);
    assert.equal(sA.placement.align.value, 'start');
    assert.equal(sA.placement.size.value, 45);

    // 3. Unsupported vs default placement distinction is preserved without fabricating coordinates
    const sCD = studio.computeSelectionFormattingSummary([cC.cueKey, cD.cueKey]);
    assert.equal(sCD.placement.line.mixed, true, 'Unsupported line:-1 must differ from default null line');
    assert.equal(sCD.placement.position.mixed, true, 'Out-of-range position:105% must differ from default null position');
    const sC = studio.computeSelectionFormattingSummary([cC.cueKey]);
    assert.equal(sC.placement.line.value, null, 'Unsupported line:-1 must NOT fabricate a slider coordinate');
    assert.equal(sC.placement.position.value, null, 'Out-of-range position:105% must NOT fabricate a clamped coordinate');

    // 4. Track placement overrides imported settings in serialization precedence (original -> track -> per-cue)
    studio.updatePlacement('track', null, (p) => {
        p.preset = 'aboveHardsub';
        p.line = 74;
        p.lineAlign = 'end';
        p.position = 50;
        p.align = 'center';
        p.size = 88;
    });
    const sABAfterTrack = studio.computeSelectionFormattingSummary([cA.cueKey, cB.cueKey]);
    assert.equal(sABAfterTrack.placement.line.mixed, false);
    assert.equal(sABAfterTrack.placement.line.value, 74);
    assert.equal(sABAfterTrack.placement.lineAlign.value, 'end');
    assert.equal(sABAfterTrack.placement.position.value, 50);
    assert.equal(sABAfterTrack.placement.align.value, 'center');
    assert.equal(sABAfterTrack.placement.size.value, 88);

    // 5. Per-cue override takes highest precedence over both imported settings and track placement
    studio.updatePlacement('cue', cA.cueKey, (p) => {
        p.preset = 'custom';
        p.position = 22;
        p.align = 'start';
    });
    const sABAfterCueOv = studio.computeSelectionFormattingSummary([cA.cueKey, cB.cueKey]);
    assert.equal(sABAfterCueOv.placement.line.mixed, false);
    assert.equal(sABAfterCueOv.placement.line.value, 74);
    assert.equal(sABAfterCueOv.placement.position.mixed, true, 'Per-cue override position 22 vs track 50 must be mixed');
    assert.equal(sABAfterCueOv.placement.align.mixed, true, 'Per-cue override align start vs track center must be mixed');
});

test('H6-B01-2: User preset capture from single cue and mixed-batch primary cue captures resolved imported WebVTT placement truthfully', async () => {
    const importedVtt = [
        'WEBVTT',
        '',
        '00:00:01.000 --> 00:00:03.000 line:20%,start position:15% align:start size:45%',
        'Chú thích góc trên trái',
        '',
        '00:00:04.000 --> 00:00:06.000 line:80%,end position:85% align:end size:50%',
        'Chú thích góc dưới phải'
    ].join('\n');

    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const h = createH6ModalHarness({ draftStore, presetStore, serverVtt: importedVtt });

    try {
        await h.modal.openForSubtitle({ id: 'sub-imported-pos', languageCode: 'vi', displayLabel: 'Nhập có vị trí', subtitleMediaAssetId: 'a-pos' }, { mode: 'format' });
        const studio = h.modal.getSession().studio;
        const [c1, c2] = studio.getState().cues;

        // 1. Single-cue capture on cue #1 captures imported placement settings without needing manual re-entry
        studio.selectCueByKey(c1.cueKey);
        studio.setScope('cue');
        h.modal.getSession().scope = 'cue';
        const resCue = await h.modal.handleSaveNewUserPreset('Vị trí gốc câu 1');
        assert.equal(resCue.ok, true);
        assert.deepEqual(resCue.preset.placement, {
            preset: 'custom',
            line: 20,
            lineAlign: 'start',
            position: 15,
            positionAlign: null,
            align: 'start',
            size: 45
        });

        // 2. Mixed batch selection: UI shows mixed placement controls and primary-cue capture captures cue #1's resolved imported placement
        studio.setCueSelection([c1.cueKey, c2.cueKey]);
        studio.setScope('batch');
        h.modal.getSession().scope = 'batch';
        h.byId.vttFmtScopeBatch.checked = true;
        h.byId.vttFmtScopeBatch.dispatchEvent('change');
        assert.equal(h.byId.vttFmtAlign.value, '__mixed__', 'Align dropdown must show mixed for distinct imported cue alignments');
        assert.equal(h.byId.vttFmtLineAlign.value, '__mixed__', 'Line-align dropdown must show mixed for distinct imported cue lineAligns');
        assert.equal(h.byId.vttFmtPositionValue.textContent, 'Nhiều giá trị');
        assert.equal(h.byId.vttFmtLineValue.textContent, 'Nhiều giá trị');
        assert.equal(h.byId.vttFmtWidthValue.textContent, 'Nhiều giá trị');

        h.byId.vttFmtUserPresetCaptureSource.value = 'primary';
        const resPrimary = await h.modal.handleSaveNewUserPreset('Từ câu chính hỗn hợp');
        assert.equal(resPrimary.ok, true);
        assert.deepEqual(resPrimary.preset.placement, {
            preset: 'custom',
            line: 20,
            lineAlign: 'start',
            position: 15,
            positionAlign: null,
            align: 'start',
            size: 45
        });

        // Applying captured preset to cue #2 exports exact imported coordinates of cue #1
        const applyRes = studio.batchApplyStylePreset([c2.cueKey], { placement: resPrimary.preset.placement });
        assert.equal(applyRes.ok, true);
        const exported = studio.serialize().vttText;
        assert.match(exported, /00:00:04\.000 --> 00:00:06\.000 line:20%,start position:15% size:45% align:start/);
    } finally {
        h.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});

test('H6-B02-1: Partial backgroundColor and backgroundOpacity presets preserve inherited track and heterogeneous per-cue background attributes', () => {
    const doc = FormatterCore.parseWebVtt([
        'WEBVTT',
        '',
        '00:00:01.000 --> 00:00:03.000',
        'Câu một',
        '',
        '00:00:04.000 --> 00:00:06.000',
        'Câu hai',
        '',
        '00:00:07.000 --> 00:00:09.000',
        'Câu ba'
    ].join('\n'));
    const studio = EditingCore.createStudioDocumentController(doc);
    const [c1, c2, c3] = studio.getState().cues;

    // Exact H6-B02 reproduction: track sets #ff0000 @ 20%
    studio.applyTrackStylePreset({
        style: {
            backgroundColor: '#ff0000',
            backgroundOpacity: 20
        }
    });
    // Cue #3 has heterogeneous per-cue background (#00ff00 @ 80%)
    studio.batchApplyStylePreset([c3.cueKey], {
        style: {
            backgroundColor: '#00ff00',
            backgroundOpacity: 80
        }
    });

    const undoBeforeBgColor = studio.getState().undoCount;
    // Apply partial backgroundColor preset (#0000ff) to c1 (inherits 20%), c2 (inherits 20%), c3 (has 80%)
    const res1 = studio.batchApplyStylePreset([c1.cueKey, c2.cueKey, c3.cueKey], {
        style: { backgroundColor: '#0000ff' }
    });
    assert.equal(res1.ok, true);
    assert.equal(studio.getState().undoCount, undoBeforeBgColor + 1, 'One partial preset application must be ONE Undo transaction');

    const vtt1 = studio.serialize().vttText;
    assert.match(vtt1, /::cue\(\.kl-c0\)\s*\{\s*background-color:\s*rgba\(0, 0, 255, 0\.2\);/, 'c1 must preserve inherited track opacity 0.2');
    assert.match(vtt1, /::cue\(\.kl-c1\)\s*\{\s*background-color:\s*rgba\(0, 0, 255, 0\.2\);/, 'c2 must preserve inherited track opacity 0.2');
    assert.match(vtt1, /::cue\(\.kl-c2\)\s*\{\s*background-color:\s*rgba\(0, 0, 255, 0\.8\);/, 'c3 must preserve heterogeneous per-cue opacity 0.8');

    const summary1 = studio.computeSelectionFormattingSummary([c1.cueKey, c2.cueKey]);
    assert.equal(summary1.style.backgroundColor.value, '#0000ff');
    assert.equal(summary1.style.backgroundOpacity.value, 20);
    const summaryAll1 = studio.computeSelectionFormattingSummary([c1.cueKey, c2.cueKey, c3.cueKey]);
    assert.equal(summaryAll1.style.backgroundColor.mixed, false);
    assert.equal(summaryAll1.style.backgroundOpacity.mixed, true, 'c1/c2=20 vs c3=80 must stay mixed');

    // Undo reverts all 3 cues cleanly in one step, Redo restores exact RGBA values
    studio.undo();
    const vttAfterUndo = studio.serialize().vttText;
    assert.doesNotMatch(vttAfterUndo, /rgba\(0, 0, 255,/);
    assert.match(vttAfterUndo, /::cue\(\.kl-c2\)\s*\{\s*background-color:\s*rgba\(0, 255, 0, 0\.8\);/);
    studio.redo();
    assert.match(studio.serialize().vttText, /::cue\(\.kl-c0\)\s*\{\s*background-color:\s*rgba\(0, 0, 255, 0\.2\);/);

    // Reset back to pre-color state and test partial backgroundOpacity preset!
    studio.undo();
    const undoBeforeBgOp = studio.getState().undoCount;
    const res2 = studio.batchApplyStylePreset([c1.cueKey, c3.cueKey], {
        style: { backgroundOpacity: 35 }
    });
    assert.equal(res2.ok, true);
    assert.equal(studio.getState().undoCount, undoBeforeBgOp + 1, 'One partial opacity preset must be ONE Undo transaction');

    const vtt2 = studio.serialize().vttText;
    assert.match(vtt2, /::cue\(\.kl-c0\)\s*\{\s*background-color:\s*rgba\(255, 0, 0, 0\.35\);/, 'c1 must preserve inherited track color #ff0000');
    assert.match(vtt2, /::cue\(\.kl-c2\)\s*\{\s*background-color:\s*rgba\(0, 255, 0, 0\.35\);/, 'c3 must preserve heterogeneous per-cue color #00ff00');
    const summary2 = studio.computeSelectionFormattingSummary([c1.cueKey, c3.cueKey]);
    assert.equal(summary2.style.backgroundOpacity.mixed, false);
    assert.equal(summary2.style.backgroundOpacity.value, 35);
    assert.equal(summary2.style.backgroundColor.mixed, true);
});

test('H6-B02-2: Single-cue and multi-cue modal preset apply, H5 snapshot recovery, and serialized WebVTT stay consistent for partial background presets', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const h1 = createH6ModalHarness({ draftStore, presetStore, autosaveDebounceMs: 20, autosaveMaxWaitMs: 60 });
    const h2 = createH6ModalHarness({ draftStore, presetStore });

    try {
        await h1.modal.openForSubtitle({ id: 'sub-bg-partial', languageCode: 'vi', displayLabel: 'Partial BG', subtitleMediaAssetId: 'a-bg' }, { mode: 'format' });
        const studio1 = h1.modal.getSession().studio;
        const [c1, c2] = studio1.getState().cues;

        // Track background: #ff0000 @ 20%
        studio1.applyTrackStylePreset({
            style: { backgroundColor: '#ff0000', backgroundOpacity: 20 }
        });

        // Single-cue user preset apply with partial backgroundColor (#0000ff)
        studio1.selectCueByKey(c1.cueKey);
        studio1.setScope('cue');
        h1.modal.getSession().scope = 'cue';
        const singleRes = h1.modal.handleApplyUserPreset({
            presetId: 'partial-blue',
            name: 'Nền xanh giữ độ mờ',
            style: { backgroundColor: '#0000ff' },
            placement: null
        });
        assert.equal(singleRes.ok, true);

        // Multi-cue user preset apply with partial backgroundOpacity (40) on c2
        studio1.setCueSelection([c2.cueKey]);
        studio1.setScope('batch');
        h1.modal.getSession().scope = 'batch';
        const batchRes = h1.modal.handleApplyUserPreset({
            presetId: 'partial-op40',
            name: 'Độ mờ 40 giữ màu',
            style: { backgroundOpacity: 40 },
            placement: null
        });
        assert.equal(batchRes.ok, true);

        const exportedBefore = studio1.serialize().vttText;
        assert.match(exportedBefore, /::cue\(\.kl-c0\)\s*\{\s*background-color:\s*rgba\(0, 0, 255, 0\.2\);/);
        assert.match(exportedBefore, /::cue\(\.kl-c1\)\s*\{\s*background-color:\s*rgba\(255, 0, 0, 0\.4\);/);

        // Wait for H5 autosave, then restore into fresh modal h2 -> serialized VTT & summary must match identically!
        await sleep(80);
        await h1.modal.waitForDraftQueue();

        await h2.modal.openForSubtitle({ id: 'sub-bg-partial', languageCode: 'vi', displayLabel: 'Partial BG', subtitleMediaAssetId: 'a-bg' }, { mode: 'format' });
        assert.equal(h2.modal.getSession().draft.recoveryMode, 'recovery');
        h2.byId.vttFmtDraftRestoreBtn.click();

        const studio2 = h2.modal.getSession().studio;
        const exportedAfter = studio2.serialize().vttText;
        assert.match(exportedAfter, /::cue\(\.kl-c0\)\s*\{\s*background-color:\s*rgba\(0, 0, 255, 0\.2\);/);
        assert.match(exportedAfter, /::cue\(\.kl-c1\)\s*\{\s*background-color:\s*rgba\(255, 0, 0, 0\.4\);/);
        const sAfter = studio2.computeSelectionFormattingSummary([c1.cueKey, c2.cueKey]);
        assert.equal(sAfter.style.backgroundColor.mixed, true);
        assert.equal(sAfter.style.backgroundOpacity.mixed, true);
    } finally {
        h1.modal.destroy();
        h2.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});

// ============================================================================
// G. CORRECTIVE02 REGRESSIONS — H6-B03 FOLLOW-PLAYBACK SCROLL GEOMETRY
// ============================================================================

test('H6-B03-1: Follow playback uses cueListEl container DOMRect coordinates (never skewed by modal offset), scrolls forward/backward, and programmatic scroll never suspends follow', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const vtt400 = buildLongVtt(400);
    const h = createH6ModalHarness({ draftStore, presetStore, serverVtt: vtt400 });

    // Simulate realistic modal geometry where cueListEl starts 540px below the modal top,
    // each row is 44px tall, and cueListEl viewport height is 220px (5 visible rows at a time).
    const LIST_TOP_IN_VIEWPORT = 540;
    const ROW_HEIGHT = 44;
    const LIST_HEIGHT = 220;
    h.byId.vttFmtCueList.clientHeight = LIST_HEIGHT;
    h.byId.vttFmtCueList.offsetTop = LIST_TOP_IN_VIEWPORT;
    h.byId.vttFmtCueList.getBoundingClientRect = () => ({
        top: LIST_TOP_IN_VIEWPORT,
        bottom: LIST_TOP_IN_VIEWPORT + LIST_HEIGHT,
        height: LIST_HEIGHT
    });
    const attachRowRects = () => {
        const rows = h.byId.vttFmtCueList.children;
        h.byId.vttFmtCueList.scrollHeight = rows.length * ROW_HEIGHT;
        rows.forEach((row, localIdx) => {
            // Deliberately simulate static-positioned container offsetTop (skewed by +540px!)
            row.offsetTop = LIST_TOP_IN_VIEWPORT + localIdx * ROW_HEIGHT;
            row.offsetHeight = ROW_HEIGHT;
            row.getBoundingClientRect = () => {
                const top = LIST_TOP_IN_VIEWPORT + localIdx * ROW_HEIGHT - h.byId.vttFmtCueList.scrollTop;
                return { top, bottom: top + ROW_HEIGHT, height: ROW_HEIGHT };
            };
        });
    };

    try {
        await h.modal.openForSubtitle({ id: 'sub-h6-b03', languageCode: 'vi', displayLabel: 'Tập 1', subtitleMediaAssetId: 'a-b03' }, { mode: 'format' });
        attachRowRects();

        const studio = h.modal.getSession().studio;
        const primaryBefore = h.modal.getSession().selectedCueKey;
        const c1 = studio.getState().cues[0];
        const c2 = studio.getState().cues[1];
        studio.setCueSelection([c1.cueKey, c2.cueKey]);

        // 1. Forward playback within window 0..149 -> cue #30 (localIdx 30, top=1320px inside scroll container)
        h.byId.vttFmtPreviewVideo.currentTime = 30 * 2 + 0.5;
        h.byId.vttFmtPreviewVideo.dispatchEvent('timeupdate');
        const row30Rect = h.byId.vttFmtCueList.children[30].getBoundingClientRect();
        assert.ok(h.byId.vttFmtCueList.scrollTop > 1000 && h.byId.vttFmtCueList.scrollTop < 1400,
            'scrollTop must target container-relative row #30 (~1232px), not modal-skewed offsetTop (got ' + h.byId.vttFmtCueList.scrollTop + ')');
        assert.ok(row30Rect.top >= LIST_TOP_IN_VIEWPORT && row30Rect.bottom <= LIST_TOP_IN_VIEWPORT + LIST_HEIGHT,
            'Active cue #30 must be fully visible inside cueListEl viewport');

        // 2. Async browser scroll event fired immediately AND delayed (>400ms later at programmatic target) MUST NOT suspend follow!
        h.byId.vttFmtCueList.dispatchEvent('scroll');
        assert.equal(h.modal.getSession().playbackFollow.suspended, false, 'Immediate programmatic scroll event must NOT suspend follow');
        h.modal.getSession().playbackFollow.programmaticScrollUntil = Date.now() - 10;
        h.byId.vttFmtCueList.dispatchEvent('scroll');
        assert.equal(h.modal.getSession().playbackFollow.suspended, false, 'Delayed programmatic scroll event matching target must NOT suspend follow');

        // 3. Backward seek within same window -> cue #2 (localIdx 2, top=88px)
        h.byId.vttFmtPreviewVideo.currentTime = 2 * 2 + 0.5;
        h.byId.vttFmtPreviewVideo.dispatchEvent('seeked');
        const row2Rect = h.byId.vttFmtCueList.children[2].getBoundingClientRect();
        assert.equal(h.byId.vttFmtCueList.scrollTop, 0, 'Backward seek to cue #2 must scroll back to top (0)');
        assert.ok(row2Rect.top >= LIST_TOP_IN_VIEWPORT && row2Rect.bottom <= LIST_TOP_IN_VIEWPORT + LIST_HEIGHT,
            'Active cue #2 must be visible after backward seek');

        // 4. Forward seek across page window -> cue #210 (window 150..299, localIdx 60)
        h.byId.vttFmtPreviewVideo.currentTime = 210 * 2 + 0.5;
        // Re-attach row rects when window transitions by hooking replaceChildren
        const origReplace = h.byId.vttFmtCueList.replaceChildren.bind(h.byId.vttFmtCueList);
        h.byId.vttFmtCueList.replaceChildren = () => { origReplace(); };
        const origAppend = h.byId.vttFmtCueList.appendChild.bind(h.byId.vttFmtCueList);
        h.byId.vttFmtCueList.appendChild = (child) => {
            const out = origAppend(child);
            const idx = h.byId.vttFmtCueList.children.length - 1;
            h.byId.vttFmtCueList.scrollHeight = h.byId.vttFmtCueList.children.length * ROW_HEIGHT;
            child.offsetTop = LIST_TOP_IN_VIEWPORT + idx * ROW_HEIGHT;
            child.offsetHeight = ROW_HEIGHT;
            child.getBoundingClientRect = () => {
                const top = LIST_TOP_IN_VIEWPORT + idx * ROW_HEIGHT - h.byId.vttFmtCueList.scrollTop;
                return { top, bottom: top + ROW_HEIGHT, height: ROW_HEIGHT };
            };
            return out;
        };
        h.byId.vttFmtPreviewVideo.dispatchEvent('seeked');
        assert.equal(h.modal.getSession().cueListWindowStart, 150);
        const row210Rect = h.byId.vttFmtCueList.children[60].getBoundingClientRect();
        assert.ok(row210Rect.top >= LIST_TOP_IN_VIEWPORT && row210Rect.bottom <= LIST_TOP_IN_VIEWPORT + LIST_HEIGHT,
            'Active cue #210 must be visible inside cueListEl after cross-window forward seek');
        assert.equal(h.modal.getSession().playbackFollow.suspended, false);

        // 5. Backward seek across page window -> cue #5 (window 0..149)
        h.byId.vttFmtPreviewVideo.currentTime = 5 * 2 + 0.5;
        h.byId.vttFmtPreviewVideo.dispatchEvent('seeked');
        assert.equal(h.modal.getSession().cueListWindowStart, 0);
        const row5Rect = h.byId.vttFmtCueList.children[5].getBoundingClientRect();
        assert.ok(row5Rect.top >= LIST_TOP_IN_VIEWPORT && row5Rect.bottom <= LIST_TOP_IN_VIEWPORT + LIST_HEIGHT,
            'Active cue #5 must be visible inside cueListEl after cross-window backward seek');

        // 6. Manual wheel scroll suspends follow, then Resume immediately scrolls back to active cue without mutating primary cue or selection
        h.byId.vttFmtCueList.scrollTop = 2500;
        h.byId.vttFmtCueList.dispatchEvent('wheel');
        assert.equal(h.modal.getSession().playbackFollow.suspended, true);
        h.byId.vttFmtResumeFollowBtn.click();
        assert.equal(h.modal.getSession().playbackFollow.suspended, false);
        const row5AfterResume = h.byId.vttFmtCueList.children[5].getBoundingClientRect();
        assert.ok(row5AfterResume.top >= LIST_TOP_IN_VIEWPORT && row5AfterResume.bottom <= LIST_TOP_IN_VIEWPORT + LIST_HEIGHT,
            'Resume-follow must immediately scroll cueListEl back to reveal active cue #5');
        assert.equal(h.modal.getSession().selectedCueKey, primaryBefore, 'Follow-scroll must NOT replace primary cue');
        assert.deepEqual(studio.getState().selectedCueKeys, [c1.cueKey, c2.cueKey], 'Follow-scroll must NOT mutate batch selection');
    } finally {
        h.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});
