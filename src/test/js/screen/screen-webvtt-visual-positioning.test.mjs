import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const FormatterCore = require('../../../main/resources/static/js/screen/screen-webvtt-formatter-core.js');
const EditingCore = require('../../../main/resources/static/js/screen/screen-webvtt-editing-core.js');
const DraftStoreMod = require('../../../main/resources/static/js/screen/screen-webvtt-draft-store.js');
const PresetStoreMod = require('../../../main/resources/static/js/screen/screen-webvtt-preset-store.js');
const StageApi = require('../../../main/resources/static/js/screen/screen-video-subtitle-stage.js');
const FormatterUi = require('../../../main/resources/static/js/screen/screen-admin-subtitle-formatter.js');

// ============================================================================
// Minimal Spec-Accurate Fake IndexedDB + Synthetic Modal DOM Harness
// ============================================================================

function createFakeIndexedDB() {
    const databases = new Map();
    const stats = { opens: 0, gets: 0, puts: 0, deletes: 0 };

    function getDbState(name) {
        if (!databases.has(name)) {
            databases.set(name, { version: 0, stores: new Map() });
        }
        return databases.get(name);
    }

    return {
        stats,
        databases,
        open(name, version = 1) {
            stats.opens++;
            const req = { result: null, error: null, onupgradeneeded: null, onsuccess: null, onerror: null };
            const dbState = getDbState(name);
            const dbHandle = {
                name,
                version,
                objectStoreNames: { contains: (s) => dbState.stores.has(s) },
                createObjectStore(sName, opts) {
                    const st = { keyPath: (opts && opts.keyPath) || 'id', rows: new Map(), indexes: new Map() };
                    dbState.stores.set(sName, st);
                    return {
                        createIndex(idxName, keyPath) { st.indexes.set(idxName, { keyPath }); },
                        indexNames: { contains: (idx) => st.indexes.has(idx) }
                    };
                },
                close() {},
                transaction(storeNames) {
                    const names = Array.isArray(storeNames) ? storeNames : [storeNames];
                    const staged = [];
                    let aborted = false;
                    let finished = false;
                    let pendingOps = 0;
                    const tx = {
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
                        objectStore(sName) {
                            const target = dbState.stores.get(sName);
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
                                put(value) {
                                    stats.puts++;
                                    pendingOps++;
                                    const r = { result: null, error: null, onsuccess: null, onerror: null };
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
                            for (const op of staged) {
                                if (op.kind === 'put') op.store.rows.set(op.key, op.value);
                                else if (op.kind === 'delete') op.store.rows.delete(op.key);
                            }
                            if (typeof tx.oncomplete === 'function') tx.oncomplete({ target: tx });
                        });
                    }
                    void names;
                    return tx;
                }
            };
            queueMicrotask(() => {
                req.result = dbHandle;
                if (dbState.version < version) {
                    dbState.version = version;
                    if (typeof req.onupgradeneeded === 'function') {
                        req.onupgradeneeded({
                            target: {
                                result: dbHandle,
                                transaction: {
                                    objectStore(sName) {
                                        const st = dbState.stores.get(sName);
                                        return {
                                            createIndex(idxName, keyPath) { st.indexes.set(idxName, { keyPath }); },
                                            indexNames: { contains: (idx) => st.indexes.has(idx) }
                                        };
                                    }
                                }
                            }
                        });
                    }
                }
                if (typeof req.onsuccess === 'function') req.onsuccess({ target: req });
            });
            return req;
        }
    };
}

function makeEl(tag = 'div', id = '') {
    const attrs = {};
    const classes = new Set();
    const listeners = {};
    const styleProps = {};
    const capturedPointers = new Set();
    const el = {
        tagName: tag.toUpperCase(),
        id,
        hidden: false,
        disabled: false,
        checked: false,
        indeterminate: false,
        value: '',
        placeholder: '',
        textContent: '',
        title: '',
        children: [],
        parentNode: null,
        files: [],
        currentTime: 0,
        duration: 3600,
        videoWidth: 1920,
        videoHeight: 1080,
        clientWidth: 640,
        clientHeight: 360,
        paused: true,
        muted: false,
        scrollTop: 0,
        _listeners: listeners,
        _capturedPointers: capturedPointers,
        style: Object.assign(styleProps, {
            setProperty(k, v) { styleProps[k] = String(v); },
            getPropertyValue(k) { return styleProps[k] || ''; }
        }),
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
        contains(node) {
            if (node === el) return true;
            for (const c of el.children) {
                if (typeof c.contains === 'function' && c.contains(node)) return true;
            }
            return false;
        },
        setPointerCapture(pid) { capturedPointers.add(pid); },
        releasePointerCapture(pid) { capturedPointers.delete(pid); },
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
        click(extra) { el.dispatchEvent(Object.assign({ type: 'click' }, extra || {})); },
        focus() { el._focused = true; el.dispatchEvent('focus'); },
        blur() { el._focused = false; el.dispatchEvent('blur'); },
        pause() { el.paused = true; },
        play() { el.paused = false; return Promise.resolve(); },
        load() {},
        querySelectorAll(sel) {
            const out = [];
            const walk = (node) => {
                for (const c of node.children || []) {
                    if (sel.startsWith('[') && sel.endsWith(']')) {
                        const attrName = sel.slice(1, -1);
                        if (c.getAttribute(attrName) !== null) out.push(c);
                    } else if (sel.startsWith('.')) {
                        if (c.classList.contains(sel.slice(1))) out.push(c);
                    }
                    walk(c);
                }
            };
            walk(el);
            return out;
        },
        querySelector(sel) { return el.querySelectorAll(sel)[0] || null; }
    };
    return el;
}

const CINEMATIC_3_CUES_VTT = [
    'WEBVTT',
    '',
    '00:04:17.000 --> 00:04:19.500 line:88%,end position:50% size:88% align:center',
    'Ta chỉ là một thiếu niên bình thường',
    'sống ở hẻm Nê Bình mà thôi.',
    '',
    '00:04:17.200 --> 00:04:19.200',
    'Trần Bình An',
    '',
    '00:04:17.200 --> 00:04:19.200',
    'Thiếu niên tiểu trấn'
].join('\n');

function buildLongVtt(count) {
    const lines = ['WEBVTT', ''];
    for (let i = 0; i < count; i++) {
        const s = FormatterCore.formatTimestampMs(i * 2000);
        const e = FormatterCore.formatTimestampMs(i * 2000 + 1600);
        lines.push(s + ' --> ' + e);
        lines.push('Câu thoại số ' + (i + 1) + ' trong tập phim.');
        lines.push('');
    }
    return lines.join('\n');
}

function createH7AModalHarness(options = {}) {
    const byId = {};
    const ids = [
        'subtitleFormatterModal', 'vttFmtTitle', 'vttFmtBadges', 'vttFmtCloseBtn', 'vttFmtCancelBtn',
        'vttFmtUndoBtn', 'vttFmtRedoBtn', 'vttFmtDraftStatus', 'vttFmtDraftRecoveryBox',
        'vttFmtDraftRecoveryTitle', 'vttFmtDraftRecoveryMsg', 'vttFmtDraftSelectWrap', 'vttFmtDraftSelect',
        'vttFmtDraftRestoreBtn', 'vttFmtDraftForkBtn', 'vttFmtDraftTakeoverBtn',
        'vttFmtDraftBackupStoredBtn', 'vttFmtDraftDiscardBtn', 'vttFmtDraftDismissBtn',
        'vttFmtNewMetaBar', 'vttFmtNewLangInput', 'vttFmtNewLabelInput', 'vttFmtNewAccessSelect',
        'vttFmtNewOrderInput', 'vttFmtNewDefaultCheckbox', 'vttFmtAlert', 'vttFmtConflictBox',
        'vttFmtConflictReloadBtn', 'vttFmtPreviewStageBox', 'vttFmtVideoViewport',
        'vttFmtPreviewControls', 'vttFmtPlayPauseBtn', 'vttFmtSeekSlider', 'vttFmtTimeDisplay',
        'vttFmtMuteBtn', 'vttFmtPipBtn', 'vttFmtFullscreenBtn', 'vttFmtPreviewVideo',
        'vttFmtPreviewStatus', 'vttFmtSeekBackBtn', 'vttFmtSeekFwdBtn', 'vttFmtSeekSelectedCueBtn',
        'vttFmtVisualPosToggle', 'vttFmtVisualPosBar', 'vttFmtVisualPosTarget', 'vttFmtVisualPosReadout',
        'vttFmtPosSnapToggle', 'vttFmtVisualPosSeekCueBtn', 'vttFmtVisualPosWarn',
        'vttFmtPositionOverlay', 'vttFmtPosFrame', 'vttFmtPosGuides', 'vttFmtPosPeerLayer',
        'vttFmtPosHandle', 'vttFmtPosHandleTag', 'vttFmtPosHandleDot',
        'vttFmtCueCount', 'vttFmtOverlapSummaryBadge', 'vttFmtAddCueBeforeBtn',
        'vttFmtAddCueAfterBtn', 'vttFmtAddCueAtPlayheadBtn', 'vttFmtDeleteCueBtn',
        'vttFmtFollowPlaybackToggle', 'vttFmtFollowStatusBadge', 'vttFmtResumeFollowBtn',
        'vttFmtSelectionCountBadge', 'vttFmtSelectAllCuesBtn', 'vttFmtClearSelectionBtn',
        'vttFmtCueNavBar', 'vttFmtCuePagePrevBtn', 'vttFmtCuePageNextBtn', 'vttFmtCueWindowInfo',
        'vttFmtCueJumpInput', 'vttFmtCueJumpBtn', 'vttFmtCueList',
        'vttFmtScopeTrack', 'vttFmtScopeCue', 'vttFmtScopeCueLabel', 'vttFmtScopeBatch', 'vttFmtScopeBatchLabel',
        'vttFmtBatchSummaryBar', 'vttFmtBatchSummaryText', 'vttFmtBatchResetFormattingBtn',
        'vttFmtPresets', 'vttFmtUserPresetsGroup', 'vttFmtPresetExportBtn', 'vttFmtPresetImportBtn',
        'vttFmtPresetImportInput', 'vttFmtUserPresetNameInput', 'vttFmtUserPresetCaptureSource',
        'vttFmtSaveNewPresetBtn', 'vttFmtUpdatePresetBtn', 'vttFmtCancelEditPresetBtn',
        'vttFmtUserPresetStatus', 'vttFmtUserPresetList',
        'vttFmtFontFamily', 'vttFmtFontSize', 'vttFmtFontSizeValue', 'vttFmtBold', 'vttFmtItalic',
        'vttFmtUnderline', 'vttFmtColor', 'vttFmtColorMixedTag', 'vttFmtBgColor', 'vttFmtBgColorMixedTag',
        'vttFmtBgOpacity', 'vttFmtBgOpacityValue', 'vttFmtShadowMode',
        'vttFmtPlacementPreset', 'vttFmtLine', 'vttFmtLineNum', 'vttFmtLineValue', 'vttFmtLineAlign',
        'vttFmtPosition', 'vttFmtPositionNum', 'vttFmtPositionValue', 'vttFmtPositionAlign',
        'vttFmtWidth', 'vttFmtWidthNum', 'vttFmtWidthValue', 'vttFmtAlign',
        'vttFmtQuickAnchors', 'vttFmtPlacementError',
        'vttFmtSelectedCueBox', 'vttFmtSelectedCueTiming', 'vttFmtSelectedCueOverlapWarn',
        'vttFmtCueStartInput', 'vttFmtCueEndInput', 'vttFmtCueStartMinusBtn', 'vttFmtCueStartPlusBtn',
        'vttFmtCueEndMinusBtn', 'vttFmtCueEndPlusBtn', 'vttFmtSetStartFromPlayheadBtn',
        'vttFmtSetEndFromPlayheadBtn', 'vttFmtApplyTimingBtn', 'vttFmtCueTimingError',
        'vttFmtCueLineBreakInput', 'vttFmtCueLineBreakError', 'vttFmtApplyCueTextBtn',
        'vttFmtApplyLineBreakBtn', 'vttFmtSoftWrapBtn', 'vttFmtResetLineBreakBtn', 'vttFmtClearCueOverrideBtn',
        'vttFmtImportBtn', 'vttFmtImportFileInput', 'vttFmtExportBtn', 'vttFmtBackupExportBtn',
        'vttFmtBackupImportBtn', 'vttFmtBackupImportInput', 'vttFmtResetDefaultBtn',
        'vttFmtRestoreOriginalBtn', 'vttFmtSaveBtn'
    ];
    for (const id of ids) {
        const tag = id.endsWith('Input') || id.endsWith('Num') ? 'input'
            : (id.endsWith('Select') || id === 'vttFmtFontFamily' || id === 'vttFmtShadowMode'
                || id === 'vttFmtPlacementPreset' || id === 'vttFmtLineAlign'
                || id === 'vttFmtPositionAlign' || id === 'vttFmtAlign' ? 'select' : 'div');
        byId[id] = makeEl(tag, id);
    }

    // Wire overlay hierarchy & quick-anchor buttons
    byId.vttFmtPositionOverlay.hidden = true;
    byId.vttFmtPosGuides.hidden = true;
    byId.vttFmtPosFrame.appendChild(byId.vttFmtPosGuides);
    byId.vttFmtPosFrame.appendChild(byId.vttFmtPosPeerLayer);
    byId.vttFmtPosHandle.appendChild(byId.vttFmtPosHandleTag);
    byId.vttFmtPosHandle.appendChild(byId.vttFmtPosHandleDot);
    byId.vttFmtPosFrame.appendChild(byId.vttFmtPosHandle);
    byId.vttFmtPositionOverlay.appendChild(byId.vttFmtPosFrame);
    byId.vttFmtVideoViewport.appendChild(byId.vttFmtPreviewVideo);
    byId.vttFmtVideoViewport.appendChild(byId.vttFmtPositionOverlay);

    // Default 16:9 viewport (640x360) and configurable intrinsic video resolution
    const vpWidth = options.viewportWidth || 640;
    const vpHeight = options.viewportHeight || 360;
    byId.vttFmtVideoViewport.clientWidth = vpWidth;
    byId.vttFmtVideoViewport.clientHeight = vpHeight;
    byId.vttFmtVideoViewport.getBoundingClientRect = () => {
        const w = byId.vttFmtVideoViewport.clientWidth;
        const h = byId.vttFmtVideoViewport.clientHeight;
        return { left: 100, top: 80, width: w, height: h, right: 100 + w, bottom: 80 + h };
    };
    byId.vttFmtPreviewVideo.videoWidth = options.videoWidth !== undefined ? options.videoWidth : 1920;
    byId.vttFmtPreviewVideo.videoHeight = options.videoHeight !== undefined ? options.videoHeight : 1080;
    byId.vttFmtPosFrame.getBoundingClientRect = () => {
        const l = parseFloat(byId.vttFmtPosFrame.style.left) || 0;
        const t = parseFloat(byId.vttFmtPosFrame.style.top) || 0;
        const w = parseFloat(byId.vttFmtPosFrame.style.width) || 0;
        const h = parseFloat(byId.vttFmtPosFrame.style.height) || 0;
        return { left: 100 + l, top: 80 + t, width: w, height: h, right: 100 + l + w, bottom: 80 + t + h };
    };

    for (const anchorId of Object.keys(FormatterCore.QUICK_ANCHOR_PRESETS)) {
        const btn = makeEl('button');
        btn.setAttribute('data-quick-anchor', anchorId);
        byId.vttFmtQuickAnchors.appendChild(btn);
    }

    for (const opt of ['default', 'bottom', 'aboveHardsub', 'middle', 'top', 'custom']) {
        const o = makeEl('option'); o.value = opt; byId.vttFmtPlacementPreset.appendChild(o);
    }
    for (const opt of ['', 'start', 'center', 'end']) {
        const o = makeEl('option'); o.value = opt; byId.vttFmtLineAlign.appendChild(o);
    }
    for (const opt of ['', 'line-left', 'center', 'line-right']) {
        const o = makeEl('option'); o.value = opt; byId.vttFmtPositionAlign.appendChild(o);
    }
    for (const opt of ['center', 'start', 'end']) {
        const o = makeEl('option'); o.value = opt; byId.vttFmtAlign.appendChild(o);
    }

    const docListeners = {};
    const body = makeEl('body');
    const doc = {
        hidden: false,
        activeElement: null,
        body,
        getElementById: (id) => byId[id] || null,
        createElement: (tag) => makeEl(tag),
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
                ? { type: name, preventDefault() {}, stopPropagation() {} }
                : Object.assign({ preventDefault() {}, stopPropagation() {} }, evt);
            for (const fn of (docListeners[name] || []).slice()) fn(payload);
        },
        _listeners: docListeners
    };

    const downloads = [];
    const blobStore = new Map();
    let blobSeq = 0;
    const urlApi = {
        createObjectURL(blob) {
            const u = 'blob:h7a-' + (++blobSeq);
            blobStore.set(u, blob);
            return u;
        },
        revokeObjectURL(u) { blobStore.delete(u); }
    };
    const origAppend = body.appendChild.bind(body);
    body.appendChild = (node) => {
        if (node.tagName === 'A') {
            node.click = () => downloads.push({ download: node.download, blob: blobStore.get(node.href) });
        }
        return origAppend(node);
    };

    const fetchCalls = [];
    const serverVtt = options.serverVtt || CINEMATIC_3_CUES_VTT;
    const fetchFn = async (url, init = {}) => {
        const method = (init.method || 'GET').toUpperCase();
        fetchCalls.push({ url, method });
        if (url.endsWith('/playback-preview')) {
            return { ok: true, status: 200, async json() { return { mode: 'NONE' }; } };
        }
        if (url.includes('/content')) {
            return { ok: true, status: 200, async text() { return serverVtt; } };
        }
        return { ok: true, status: 200, async json() { return {}; } };
    };

    const win = {
        confirm: () => true,
        prompt: () => '',
        addEventListener() {},
        removeEventListener() {}
    };

    const modal = FormatterUi.initSubtitleFormatterModal({
        doc,
        win,
        tracksApi: '/admin/screen/titles/t1/entries/e1/tracks',
        titleId: options.titleId || 't1',
        entryId: options.entryId || 'e1',
        accountId: options.accountId || 'acct-h7a',
        draftStore: options.draftStore,
        presetStore: options.presetStore,
        fetchFn,
        urlApi,
        autosaveDebounceMs: options.autosaveDebounceMs !== undefined ? options.autosaveDebounceMs : 25,
        autosaveMaxWaitMs: options.autosaveMaxWaitMs !== undefined ? options.autosaveMaxWaitMs : 80,
        getCsrfHeaders: () => ({ 'X-CSRF-TOKEN': 'tok' })
    });

    return { modal, byId, doc, win, fetchCalls, downloads };
}

function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }

// ============================================================================
// A. EXPANDED PLACEMENT RANGES & DECIMAL PRECISION (H7A-01 .. H7A-06)
// ============================================================================

test('H7A-01..H7A-06: Full-frame 0-100% X/Y, 1-100% width, 0.1% decimals, explicit zero vs null, invalid rejection, and untouched cue preservation', () => {
    const baseDoc = FormatterCore.parseWebVtt([
        'WEBVTT',
        '',
        '00:00:01.000 --> 00:00:03.000 line:2.5%,start position:3.5%,line-left size:22.5% align:start',
        'Câu nhập sẵn gần mép khung hình',
        '',
        '00:00:04.000 --> 00:00:06.000',
        'Câu bình thường chưa chỉnh'
    ].join('\n'));
    const studio = EditingCore.createStudioDocumentController(baseDoc);
    const [cImported, cUntouched] = studio.getState().cues;

    // H7A-06: Imported valid placement outside legacy limits (line 2.5%, position 3.5%, size 22.5%) is recognized truthfully without rewriting untouched cues
    const effImported = studio.getEffectiveCuePlacement(cImported.cueKey);
    assert.deepEqual(effImported, {
        preset: 'custom',
        line: 2.5,
        lineAlign: 'start',
        position: 3.5,
        positionAlign: 'line-left',
        align: 'start',
        size: 22.5
    });
    const rawSerial = studio.serialize().vttText;
    assert.match(rawSerial, /00:00:01\.000 --> 00:00:03\.000 line:2\.5%,start position:3\.5%,line-left size:22\.5% align:start/);
    assert.match(rawSerial, /00:00:04\.000 --> 00:00:06\.000\nCâu bình thường chưa chỉnh/);

    // H7A-01: X boundary values (0, 1, 5, 50, 95, 99, 100) + decimal 12.5
    for (const xVal of [0, 1, 5, 12.5, 50, 95, 99, 100]) {
        const res = studio.updatePlacement('cue', cUntouched.cueKey, (p) => {
            p.preset = 'custom';
            p.position = xVal;
            p.positionAlign = xVal === 0 ? 'line-left' : (xVal === 100 ? 'line-right' : 'center');
        });
        assert.equal(res.ok, true, 'X=' + xVal + ' must be accepted');
        const out = studio.serialize().vttText;
        const reparsed = FormatterCore.parseWebVtt(out);
        assert.ok(reparsed.cues[1].settingsMap.position.startsWith(xVal + '%'), 'Serialized & reparsed X=' + xVal + ' must survive without legacy clamping');
    }

    // H7A-02: Y boundary values (0, 1, 5, 50, 95, 99, 100) + decimal 87.3
    for (const yVal of [0, 1, 5, 50, 87.3, 95, 99, 100]) {
        const res = studio.updatePlacement('cue', cUntouched.cueKey, (p) => {
            p.preset = 'custom';
            p.line = yVal;
            p.lineAlign = yVal === 0 ? 'start' : (yVal === 100 ? 'end' : 'center');
        });
        assert.equal(res.ok, true, 'Y=' + yVal + ' must be accepted');
        const out = studio.serialize().vttText;
        const reparsed = FormatterCore.parseWebVtt(out);
        assert.ok(reparsed.cues[1].settingsMap.line.startsWith(yVal + '%'), 'Serialized & reparsed Y=' + yVal + ' must survive without legacy clamping');
    }

    // H7A-03: Width boundary values (1, 10, 25, 39, 40, 100) + decimal 24.6
    for (const wVal of [1, 10, 24.6, 25, 39, 40, 100]) {
        const res = studio.updatePlacement('cue', cUntouched.cueKey, (p) => {
            p.preset = 'custom';
            p.size = wVal;
        });
        assert.equal(res.ok, true, 'Width=' + wVal + ' must be accepted');
        const out = studio.serialize().vttText;
        const reparsed = FormatterCore.parseWebVtt(out);
        assert.equal(reparsed.cues[1].settingsMap.size, wVal + '%', 'Serialized & reparsed size=' + wVal + '% must survive without legacy clamping');
    }

    // H7A-04: Explicit 0 vs null distinction & invalid rejection (NaN, Infinity, negative, >100, width < 1)
    const zeroCheck = EditingCore.validatePlacementFields({ line: 0, position: 0, size: 1, positionAlign: 'line-left', lineAlign: 'start' }, true);
    assert.equal(zeroCheck.valid, true);
    assert.equal(zeroCheck.value.line, 0);
    assert.equal(zeroCheck.value.position, 0);
    assert.equal(zeroCheck.value.size, 1);

    const nullCheck = EditingCore.validatePlacementFields({ line: null, position: null, size: null, positionAlign: null }, true);
    assert.equal(nullCheck.valid, true);
    assert.equal(nullCheck.value.line, null);
    assert.equal(nullCheck.value.position, null);

    for (const bad of [
        { position: -0.1 },
        { position: 100.1 },
        { position: Number.NaN },
        { position: Infinity },
        { line: -1 },
        { line: 101 },
        { size: 0 },
        { size: 0.9 },
        { size: 100.1 },
        { positionAlign: 'bad-align' }
    ]) {
        const badRes = EditingCore.validatePlacementFields(bad, true);
        assert.equal(badRes.valid, false, 'Invalid placement must be rejected: ' + JSON.stringify(bad));
    }

    // Rejecting invalid mutation inside updatePlacement must NOT corrupt last valid document
    const beforeBad = studio.serialize().vttText;
    const rejected = studio.updatePlacement('cue', cUntouched.cueKey, (p) => { p.size = 0; });
    assert.equal(rejected.ok, false);
    assert.equal(studio.serialize().vttText, beforeBad);
});

// ============================================================================
// B. ACTUAL VIDEO-CONTENT RECTANGLE & VISUAL DRAG LIFECYCLE (H7A-07 .. H7A-14)
// ============================================================================

test('H7A-07..H7A-14: Actual video-content rect (2.39:1 letterbox, 9:16 pillarbox, 16:9), mouse/touch/keyboard drag, 9 quick anchors, cancel/no-op safety, and invalid geometry guard', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });

    // 2.39:1 ultrawide video (2560x1072) inside 640x360 viewport -> letterbox top/bottom bars!
    const h = createH7AModalHarness({
        draftStore,
        presetStore,
        viewportWidth: 640,
        viewportHeight: 360,
        videoWidth: 2560,
        videoHeight: 1072
    });

    try {
        await h.modal.openForSubtitle({ id: 'sub-239', languageCode: 'vi', displayLabel: 'Ultrawide', subtitleMediaAssetId: 'a-239' }, { mode: 'format' });
        const studio = h.modal.getSession().studio;
        const [cDialogue, cName, cSub] = studio.getState().cues;

        // Toggling visual positioning mode MUST NOT dirty document or create history entries!
        assert.equal(studio.getState().dirty, false);
        assert.equal(studio.getState().undoCount, 0);
        h.byId.vttFmtVisualPosToggle.click();
        assert.equal(h.modal.getSession().visualPositioning.enabled, true);
        assert.equal(h.byId.vttFmtPositionOverlay.hidden, false);
        assert.equal(studio.getState().dirty, false, 'Entering visual positioning mode must NOT dirty document');
        assert.equal(studio.getState().undoCount, 0, 'Entering visual positioning mode must NOT create Undo history');

        // Verify exact 2.39:1 fitted video-content geometry excludes top/bottom letterbox bars!
        const geom239 = h.modal.getSession().visualPositioning.lastGeometry;
        assert.equal(geom239.fitMode, 'LETTERBOX');
        assert.ok(geom239.top > 40 && geom239.height < 280, '2.39:1 video inside 640x360 must exclude letterbox bars');
        const frameRect = h.byId.vttFmtPosFrame.getBoundingClientRect();
        assert.equal(Math.round(frameRect.top), Math.round(80 + geom239.top));
        assert.equal(Math.round(frameRect.height), Math.round(geom239.height));

        // Select character-name cue #2 in single-cue scope and seek video to 00:04:18 (all 3 simultaneous cues active -> 2 peer markers rendered!)
        studio.selectCueByKey(cName.cueKey);
        h.byId.vttFmtScopeCue.checked = true;
        h.byId.vttFmtScopeCue.dispatchEvent('change');
        h.byId.vttFmtPreviewVideo.currentTime = 258; // 00:04:18
        h.byId.vttFmtPreviewVideo.dispatchEvent('seeked');
        h.modal.syncVisualPositionOverlay();
        assert.equal(h.byId.vttFmtPosPeerLayer.children.length, 2, 'Two simultaneous peer cue markers must be shown distinctly');

        // Drag #2 with 25 pointermoves to top-left extreme edge (X=0%, Y=0%) inside actual video rect
        const putsBefore = fakeIdb.stats.puts;
        const undoBefore = studio.getState().undoCount;
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerdown', pointerId: 7, button: 0, clientX: frameRect.left + frameRect.width * 0.5, clientY: frameRect.top + frameRect.height * 0.5, target: h.byId.vttFmtPosFrame });
        for (let step = 1; step <= 25; step++) {
            h.byId.vttFmtPosFrame.dispatchEvent({
                type: 'pointermove',
                pointerId: 7,
                clientX: frameRect.left + frameRect.width * (0.5 * (1 - step / 25)),
                clientY: frameRect.top + frameRect.height * (0.5 * (1 - step / 25))
            });
        }
        // During pointermove: ZERO Undo entries and ZERO IndexedDB writes!
        assert.equal(studio.getState().undoCount, undoBefore, 'Zero Undo entries during pointermove');
        assert.equal(fakeIdb.stats.puts, putsBefore, 'Zero IndexedDB writes during pointermove');

        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 7 });
        assert.equal(studio.getState().undoCount, undoBefore + 1, 'One completed drag = exactly ONE Undo entry');
        const pAfterDrag = studio.getEffectiveCuePlacement(cName.cueKey);
        assert.equal(pAfterDrag.position, 0);
        assert.equal(pAfterDrag.line, 0);
        assert.equal(h.byId.vttFmtPositionNum.value, '0');
        assert.equal(h.byId.vttFmtLineNum.value, '0');

        // Cancelled drag via Escape -> ZERO Undo entry, coordinates preserved!
        const undoBeforeCancel = studio.getState().undoCount;
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerdown', pointerId: 8, button: 0, clientX: frameRect.left + frameRect.width * 0.8, clientY: frameRect.top + frameRect.height * 0.8, target: h.byId.vttFmtPosFrame });
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointermove', pointerId: 8, clientX: frameRect.left + frameRect.width * 0.9, clientY: frameRect.top + frameRect.height * 0.9 });
        h.doc.dispatchEvent({ type: 'keydown', key: 'Escape' });
        assert.equal(h.modal.getSession().visualPositioning.dragging, false);
        assert.equal(h.modal.getSession().open, true, 'Escape while dragging cancels drag WITHOUT closing modal');
        assert.equal(studio.getState().undoCount, undoBeforeCancel, 'Cancelled drag creates ZERO Undo entries');
        assert.equal(studio.getEffectiveCuePlacement(cName.cueKey).position, 0);

        // Cancelled drag via pointercancel -> ZERO Undo entry!
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerdown', pointerId: 9, button: 0, clientX: frameRect.left + 10, clientY: frameRect.top + 10, target: h.byId.vttFmtPosHandle });
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointermove', pointerId: 9, clientX: frameRect.left + 150, clientY: frameRect.top + 80 });
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointercancel', pointerId: 9 });
        assert.equal(studio.getState().undoCount, undoBeforeCancel);

        // No-op drag (pointerdown on handle + immediate pointerup without moving) -> ZERO Undo entry!
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerdown', pointerId: 10, button: 0, clientX: frameRect.left, clientY: frameRect.top, target: h.byId.vttFmtPosHandle });
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 10 });
        assert.equal(studio.getState().undoCount, undoBeforeCancel, 'No-op drag creates ZERO Undo entries');

        // Accessible keyboard positioning on handle (ArrowRight +1%, Shift+ArrowDown +5%, Alt+ArrowRight +0.5%)
        h.byId.vttFmtPosHandle.dispatchEvent({ type: 'keydown', key: 'ArrowRight' });
        assert.equal(studio.getEffectiveCuePlacement(cName.cueKey).position, 1);
        h.byId.vttFmtPosHandle.dispatchEvent({ type: 'keydown', key: 'ArrowDown', shiftKey: true });
        assert.equal(studio.getEffectiveCuePlacement(cName.cueKey).line, 5);
        h.byId.vttFmtPosHandle.dispatchEvent({ type: 'keydown', key: 'ArrowRight', altKey: true });
        assert.equal(studio.getEffectiveCuePlacement(cName.cueKey).position, 1.5);

        // Numeric input bidirectional sync + invalid numeric input rejection
        h.byId.vttFmtScopeCue.checked = true;
        h.byId.vttFmtScopeCue.dispatchEvent('change');
        h.byId.vttFmtPositionNum.value = '97.5';
        h.byId.vttFmtPositionNum.dispatchEvent('change');
        assert.equal(studio.getEffectiveCuePlacement(cName.cueKey).position, 97.5);
        h.byId.vttFmtWidthNum.value = '24.5';
        h.byId.vttFmtWidthNum.dispatchEvent('change');
        assert.equal(studio.getEffectiveCuePlacement(cName.cueKey).size, 24.5);

        // Invalid numeric input rejected without corrupting last valid placement
        h.byId.vttFmtPositionNum.value = '150';
        h.byId.vttFmtPositionNum.dispatchEvent('change');
        assert.equal(h.byId.vttFmtPlacementError.style.display, 'block');
        assert.equal(studio.getEffectiveCuePlacement(cName.cueKey).position, 97.5);

        // H7A-11: All 9 quick-anchor shortcuts work, each = 1 Undo entry, preserving size/dialogue/style!
        studio.updateStyleField('cue', cName.cueKey, 'color', '#ffd54f');
        for (const [anchorId, spec] of Object.entries(FormatterCore.QUICK_ANCHOR_PRESETS)) {
            const uBefore = studio.getState().undoCount;
            const qaBtn = h.byId.vttFmtQuickAnchors.querySelectorAll('[data-quick-anchor]')
                .find((b) => b.getAttribute('data-quick-anchor') === anchorId);
            qaBtn.click();
            assert.equal(studio.getState().undoCount, uBefore + 1, 'Quick anchor ' + anchorId + ' = 1 Undo entry');
            const p = studio.getEffectiveCuePlacement(cName.cueKey);
            assert.equal(p.line, spec.line);
            assert.equal(p.lineAlign, spec.lineAlign);
            assert.equal(p.position, spec.position);
            assert.equal(p.positionAlign, spec.positionAlign);
            assert.equal(p.align, spec.align);
            assert.equal(p.size, 24.5, 'Quick anchor must preserve custom width');
            assert.equal(studio.getEffectiveCueStyle(cName.cueKey).color, '#ffd54f', 'Quick anchor must preserve cue style');
        }

        // Verify 9:16 portrait pillarbox geometry via computeContainedVideoRect & unknown dimensions disable drag safely!
        const geom916 = StageApi.computeContainedVideoRect(640, 360, 1080, 1920);
        assert.equal(geom916.fitMode, 'PILLARBOX');
        assert.ok(geom916.left > 200 && geom916.width < 220, '9:16 video must exclude left/right pillarbox bars');

        h.byId.vttFmtPreviewVideo.videoWidth = 0;
        h.byId.vttFmtPreviewVideo.videoHeight = 0;
        h.byId.vttFmtPreviewVideo.dispatchEvent('resize');
        h.modal.syncVisualPositionOverlay();
        assert.equal(h.modal.getSession().visualPositioning.geometryValid, false, 'Unknown video dimensions must disable drag safely');
        assert.equal(h.byId.vttFmtPosFrame.classList.contains('is-disabled'), true);
        void cDialogue;
        void cSub;
    } finally {
        h.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});

// ============================================================================
// C. REPRESENTATIVE CINEMATIC 3 SIMULTANEOUS CUES + SCOPE SAFETY (H7A-15 .. H7A-19)
// ============================================================================

test('H7A-15..H7A-19: Independent simultaneous cues (character name, secondary annotation, bottom multiline dialogue) never interfere even when scope is track or batch', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const h = createH7AModalHarness({ draftStore, presetStore });

    try {
        await h.modal.openForSubtitle({ id: 'sub-ep1-cine', languageCode: 'vi', displayLabel: 'Tập 1', subtitleMediaAssetId: 'a-cine' }, { mode: 'format' });
        const studio = h.modal.getSession().studio;
        const [cDialogue, cName, cSub] = studio.getState().cues;

        // Place secondary annotation on far left middle (X: 2%, Y: 58%, line-left, center, size 30%)
        studio.updatePlacement('cue', cSub.cueKey, (p) => {
            p.preset = 'custom';
            p.position = 2;
            p.positionAlign = 'line-left';
            p.line = 58;
            p.lineAlign = 'center';
            p.align = 'start';
            p.size = 30;
        });

        // Put editor into BATCH scope selecting [cDialogue, cSub] — then visually drag ONLY primary cue cName!
        studio.setCueSelection([cDialogue.cueKey, cSub.cueKey]);
        studio.selectCueByKey(cName.cueKey);
        studio.setScope('batch');
        h.byId.vttFmtScopeBatch.checked = true;
        h.byId.vttFmtScopeBatch.dispatchEvent('change');

        h.byId.vttFmtVisualPosToggle.click();
        const frameRect = h.byId.vttFmtPosFrame.getBoundingClientRect();
        // Drag cName to far left upper-middle (X=4%, Y=42%) to avoid right-side Chinese hardsub
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerdown', pointerId: 1, button: 0, clientX: frameRect.left + frameRect.width * 0.04, clientY: frameRect.top + frameRect.height * 0.42, target: h.byId.vttFmtPosFrame });
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 1 });

        // Verify ONLY cName moved; cDialogue (bottom multiline upward growth) and cSub and batch selection are 100% untouched!
        assert.equal(studio.getEffectiveCuePlacement(cName.cueKey).position, 4);
        assert.equal(studio.getEffectiveCuePlacement(cName.cueKey).line, 42);
        assert.equal(studio.getEffectiveCuePlacement(cSub.cueKey).position, 2);
        assert.equal(studio.getEffectiveCuePlacement(cSub.cueKey).line, 58);
        assert.equal(studio.getEffectiveCuePlacement(cDialogue.cueKey).line, 88);
        assert.equal(studio.getEffectiveCuePlacement(cDialogue.cueKey).lineAlign, 'end');
        assert.deepEqual(studio.getState().selectedCueKeys, [cDialogue.cueKey, cSub.cueKey], 'Visual drag must preserve existing batch selection');

        const exported = studio.serialize().vttText;
        assert.match(exported, /00:04:17\.000 --> 00:04:19\.500 line:88%,end position:50% size:88% align:center\nTa chỉ là một thiếu niên bình thường\nsống ở hẻm Nê Bình mà thôi\./);
        assert.match(exported, /00:04:17\.200 --> 00:04:19\.200 line:42%,end position:4%\nTrần Bình An/);
        assert.match(exported, /00:04:17\.200 --> 00:04:19\.200 line:58%,center position:2%,line-left size:30% align:start\nThiếu niên tiểu trấn/);
    } finally {
        h.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});

// ============================================================================
// D. AUTOSAVE, PRESETS, OLD-RECORD COMPATIBILITY & PENDING-INPUT SAFETY (H7A-20 .. H7A-26)
// ============================================================================

test('H7A-20..H7A-26: Full-frame placement survives H5 autosave/reload/backup, H6 presets, older H5/H6 records without positionAlign, and preserves H4 invalid pending drafts', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const h1 = createH7AModalHarness({ draftStore, presetStore });
    const h2 = createH7AModalHarness({ draftStore, presetStore });

    try {
        await h1.modal.openForSubtitle({ id: 'sub-h7a-persist', languageCode: 'vi', displayLabel: 'Tập 1', subtitleMediaAssetId: 'a-p1' }, { mode: 'format' });
        const studio1 = h1.modal.getSession().studio;
        const [cDialogue, cName] = studio1.getState().cues;

        // Place cName at extreme right edge (X: 98.5%, Y: 1.5%, line-right, start, size 22.5%)
        studio1.selectCueByKey(cName.cueKey);
        studio1.setScope('cue');
        h1.byId.vttFmtScopeCue.checked = true;
        h1.byId.vttFmtScopeCue.dispatchEvent('change');
        h1.byId.vttFmtPositionNum.value = '98.5';
        h1.byId.vttFmtPositionNum.dispatchEvent('change');
        h1.byId.vttFmtPositionAlign.value = 'line-right';
        h1.byId.vttFmtPositionAlign.dispatchEvent('change');
        h1.byId.vttFmtLineNum.value = '1.5';
        h1.byId.vttFmtLineNum.dispatchEvent('change');
        h1.byId.vttFmtWidthNum.value = '22.5';
        h1.byId.vttFmtWidthNum.dispatchEvent('change');

        // H7A-23: Save H6 user preset with expanded coordinates & horizontal anchor -> export/import JSON backup
        const savePresetRes = await h1.modal.handleSaveNewUserPreset('Tên góc phải trên');
        assert.equal(savePresetRes.ok, true);
        assert.equal(savePresetRes.preset.placement.position, 98.5);
        assert.equal(savePresetRes.preset.placement.positionAlign, 'line-right');
        assert.equal(savePresetRes.preset.placement.line, 1.5);
        assert.equal(savePresetRes.preset.placement.size, 22.5);
        const expPreset = PresetStoreMod.buildPresetBackupEnvelope([savePresetRes.preset]);
        assert.equal(expPreset.ok, true);
        const impPreset = PresetStoreMod.parseAndValidatePresetBackupJson(expPreset.jsonText);
        assert.equal(impPreset.ok, true);
        assert.equal(impPreset.presets[0].placement.positionAlign, 'line-right');
        assert.equal(impPreset.presets[0].placement.size, 22.5);

        // H7A-24: Older H6 preset WITHOUT positionAlign validates cleanly!
        const legacyPresetCheck = PresetStoreMod.validatePresetDefinition({
            schemaVersion: 1,
            presetId: 'legacy-h6-preset',
            name: 'Mẫu H6 cũ',
            description: '',
            style: { color: '#ffd54f' },
            placement: { preset: 'bottom', line: 88, lineAlign: 'end', position: 50, align: 'center', size: 88 }
        }, { forStorage: false });
        assert.equal(legacyPresetCheck.valid, true, 'Legacy H6 preset without positionAlign must stay valid');

        // H7A-24: Older H5 snapshot WITHOUT positionAlign validates cleanly!
        const legacySnap = studio1.captureSnapshot();
        delete legacySnap.formattingState.trackPlacement.positionAlign;
        const legacySnapCheck = EditingCore.validateStudioSnapshot(legacySnap);
        assert.equal(legacySnapCheck.valid, true, 'Legacy H5 snapshot without positionAlign must stay valid');
        assert.equal(legacySnapCheck.snapshot.formattingState.trackPlacement.positionAlign, null);

        // H7A-26: Enter invalid pending dialogue draft -> drag positioning must NOT silently discard invalid dialogue & Export stays blocked!
        h1.byId.vttFmtCueLineBreakInput.value = 'Trần Bình An\n\nDòng trống sai';
        h1.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        h1.byId.vttFmtCueLineBreakInput.dispatchEvent('blur');
        assert.equal(h1.modal.getSession().hasInvalidTextDraft, true);

        h1.byId.vttFmtVisualPosToggle.click();
        const fRect = h1.byId.vttFmtPosFrame.getBoundingClientRect();
        h1.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerdown', pointerId: 3, button: 0, clientX: fRect.left + fRect.width * 0.1, clientY: fRect.top + fRect.height * 0.2, target: h1.byId.vttFmtPosFrame });
        h1.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 3 });
        assert.equal(h1.modal.getSession().hasInvalidTextDraft, true, 'Visual drag must preserve invalid dialogue draft');
        assert.equal(h1.byId.vttFmtCueLineBreakInput.value, 'Trần Bình An\n\nDòng trống sai');

        // Wait for H5 autosave -> reload in h2 -> verify expanded coordinates, anchor, AND invalid pending text survive!
        await sleep(90);
        await h1.modal.waitForDraftQueue();

        await h2.modal.openForSubtitle({ id: 'sub-h7a-persist', languageCode: 'vi', displayLabel: 'Tập 1', subtitleMediaAssetId: 'a-p1' }, { mode: 'format' });
        assert.equal(h2.modal.getSession().draft.recoveryMode, 'recovery');
        h2.byId.vttFmtDraftRestoreBtn.click();

        const studio2 = h2.modal.getSession().studio;
        const restoredP = studio2.getEffectiveCuePlacement(cName.cueKey);
        assert.equal(restoredP.position, 10);
        assert.equal(restoredP.positionAlign, 'line-right');
        assert.equal(restoredP.line, 20);
        assert.equal(restoredP.size, 22.5);
        assert.equal(h2.modal.getSession().hasInvalidTextDraft, true);

        // H7A-25: Mixed-value summary distinguishes positionAlign & expanded coordinates
        const summary = studio2.computeSelectionFormattingSummary([cDialogue.cueKey, cName.cueKey]);
        assert.equal(summary.placement.position.mixed, true);
        assert.equal(summary.placement.positionAlign.mixed, true);
        assert.equal(summary.placement.size.mixed, true);
    } finally {
        h1.modal.destroy();
        h2.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});

// ============================================================================
// E. 1,500-CUE PERFORMANCE, BOUNDED WRITES & CLEAN TEARDOWN (H7A-27 .. H7A-30)
// ============================================================================

test('H7A-27..H7A-30: 1,500-cue visual drag stays responsive with 0 POSTs, 0 writes per pointermove, 1 debounced write on drop, and clean listener teardown', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const h = createH7AModalHarness({ draftStore, presetStore, serverVtt: buildLongVtt(1500) });

    try {
        await h.modal.openForSubtitle({ id: 'sub-1500-h7a', languageCode: 'vi', displayLabel: '1500 câu', subtitleMediaAssetId: 'a-1500' }, { mode: 'format' });
        const studio = h.modal.getSession().studio;
        assert.equal(studio.getState().cueCount, 1500);
        assert.equal(h.byId.vttFmtCueList.children.length, 150, 'Cue list DOM stays bounded to 150 rows');

        h.byId.vttFmtVisualPosToggle.click();
        const fRect = h.byId.vttFmtPosFrame.getBoundingClientRect();
        const putsBefore = fakeIdb.stats.puts;
        const t0 = performance.now();

        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerdown', pointerId: 11, button: 0, clientX: fRect.left + fRect.width * 0.5, clientY: fRect.top + fRect.height * 0.8, target: h.byId.vttFmtPosFrame });
        for (let i = 1; i <= 30; i++) {
            h.byId.vttFmtPosFrame.dispatchEvent({
                type: 'pointermove',
                pointerId: 11,
                clientX: fRect.left + fRect.width * (0.05 + i * 0.03),
                clientY: fRect.top + fRect.height * (0.1 + i * 0.02)
            });
        }
        assert.equal(fakeIdb.stats.puts, putsBefore, 'Zero IndexedDB writes during 30 pointermoves');
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 11 });
        const dragMs = performance.now() - t0;

        await sleep(90);
        await h.modal.waitForDraftQueue();
        assert.equal(fakeIdb.stats.puts - putsBefore, 1, 'Exactly 1 debounced IndexedDB write after completed drag');
        assert.equal(h.fetchCalls.filter((c) => c.method === 'POST').length, 0, 'Zero server POSTs during visual positioning');
        assert.ok(dragMs < 500, '30-move drag + commit on 1,500-cue document must stay fast (' + dragMs.toFixed(1) + 'ms)');
    } finally {
        h.modal.destroy();
        assert.equal((h.byId.vttFmtPosFrame._listeners.pointerdown || []).length, 0, 'pointerdown listener cleaned on destroy');
        assert.equal((h.byId.vttFmtPosFrame._listeners.pointermove || []).length, 0, 'pointermove listener cleaned on destroy');
        assert.equal((h.byId.vttFmtPosFrame._listeners.pointerup || []).length, 0, 'pointerup listener cleaned on destroy');
        assert.equal((h.byId.vttFmtPosHandle._listeners.keydown || []).length, 0, 'posHandle keydown listener cleaned on destroy');
        assert.equal((h.byId.vttFmtPreviewVideo._listeners.loadedmetadata || []).length, 0, 'video loadedmetadata listener cleaned on destroy');
        await draftStore.close();
        await presetStore.close();
    }
});

// ============================================================================
// F. CORRECTIVE01 REGRESSIONS (H7A-B01, H7A-B02, H7A-B03)
// ============================================================================

test('H7A-B01: Stale cue-scope placement fails closed and deleting/undoing/replacing target mid-drag never mutates track placement', async () => {
    // 1. Direct EditingCore fail-closed guard
    const doc = FormatterCore.parseWebVtt([
        'WEBVTT',
        '',
        '00:00:01.000 --> 00:00:03.000',
        'Câu một',
        '',
        '00:00:04.000 --> 00:00:06.000',
        'Câu hai'
    ].join('\n'));
    const directStudio = EditingCore.createStudioDocumentController(doc);
    const revBefore = directStudio.getState().revisionId;
    const staleRes1 = directStudio.updatePlacement('cue', 'cue-k-missing', (p) => {
        p.preset = 'custom';
        p.position = 80;
        p.line = 70;
    });
    assert.equal(staleRes1.ok, false, 'Missing cueKey in cue scope must fail closed');
    const staleRes2 = directStudio.updatePlacement('cue', null, (p) => {
        p.preset = 'custom';
        p.position = 80;
        p.line = 70;
    });
    assert.equal(staleRes2.ok, false, 'Null cueKey in cue scope must fail closed');
    assert.equal(directStudio.getState().formattingState.trackPlacement.preset, 'default', 'trackPlacement must NOT be mutated');
    assert.equal(directStudio.getState().formattingState.trackPlacement.position, null);
    assert.equal(directStudio.getState().formattingState.trackPlacement.line, null);
    assert.equal(directStudio.getState().undoCount, 0);
    assert.equal(directStudio.getState().dirty, false);
    assert.equal(directStudio.getState().revisionId, revBefore);

    // Ordinary intentional track & batch placement operations still succeed
    const okTrack = directStudio.updatePlacement('track', null, (p) => {
        p.preset = 'custom';
        p.position = 45;
        p.line = 86;
    });
    assert.equal(okTrack.ok, true);
    assert.equal(directStudio.getState().formattingState.trackPlacement.position, 45);
    directStudio.undo();
    const okBatch = directStudio.batchUpdatePlacement(directStudio.getState().cues.map((c) => c.cueKey), { position: 25 });
    assert.equal(okBatch.ok, true);
    assert.equal(okBatch.affectedCount, 2);

    // 2. Modal reproduction: delete target cue before pointerup
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const h = createH7AModalHarness({
        draftStore,
        presetStore,
        serverVtt: [
            'WEBVTT',
            '',
            '00:00:01.000 --> 00:00:03.000',
            'Câu một',
            '',
            '00:00:04.000 --> 00:00:06.000',
            'Câu hai'
        ].join('\n')
    });

    try {
        await h.modal.openForSubtitle({ id: 'sub-b01', languageCode: 'vi', displayLabel: 'B01', subtitleMediaAssetId: 'a-b01' }, { mode: 'format' });
        const studio = h.modal.getSession().studio;
        const c1Key = studio.getState().cues[0].cueKey;
        studio.selectCueByKey(c1Key);
        h.byId.vttFmtVisualPosToggle.click();

        const fRect = h.byId.vttFmtPosFrame.getBoundingClientRect();
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointerdown',
            pointerId: 41,
            button: 0,
            clientX: fRect.left + fRect.width * 0.5,
            clientY: fRect.top + fRect.height * 0.88,
            target: h.byId.vttFmtPosFrame
        });
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointermove',
            pointerId: 41,
            clientX: fRect.left + fRect.width * 0.8,
            clientY: fRect.top + fRect.height * 0.7
        });

        // Delete target cue before pointerup
        h.byId.vttFmtDeleteCueBtn.click();
        await sleep(90);
        await h.modal.waitForDraftQueue();
        const undoAfterDelete = studio.getState().undoCount;
        const editRevAfterDelete = h.modal.getSession().editRevision;
        const putsAfterDelete = fakeIdb.stats.puts;
        const vttAfterDelete = studio.serialize().vttText;

        // Dispatch stale pointerup from original drag
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 41 });
        await sleep(90);
        await h.modal.waitForDraftQueue();

        assert.equal(studio.getState().formattingState.trackPlacement.preset, 'default', 'Stale drag pointerup must NEVER mutate trackPlacement');
        assert.equal(studio.getState().formattingState.trackPlacement.position, null);
        assert.equal(studio.getState().formattingState.trackPlacement.line, null);
        assert.equal(studio.getState().undoCount, undoAfterDelete, 'Stale drag pointerup must create 0 Undo entries');
        assert.equal(h.modal.getSession().editRevision, editRevAfterDelete, 'Stale drag pointerup must not bump editRevision');
        assert.equal(fakeIdb.stats.puts, putsAfterDelete, 'Stale drag pointerup must trigger 0 extra IndexedDB writes');
        assert.equal(studio.serialize().vttText, vttAfterDelete, 'Serialized WebVTT must remain completely unchanged');

        // 3. Undo removing a newly added target cue mid-drag cancels the drag cleanly
        h.byId.vttFmtAddCueAfterBtn.click();
        const addedKey = studio.getState().selectedCueKey;
        assert.ok(addedKey);
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointerdown',
            pointerId: 42,
            button: 0,
            clientX: fRect.left + fRect.width * 0.5,
            clientY: fRect.top + fRect.height * 0.88,
            target: h.byId.vttFmtPosFrame
        });
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointermove',
            pointerId: 42,
            clientX: fRect.left + fRect.width * 0.2,
            clientY: fRect.top + fRect.height * 0.3
        });
        // Undo removes the newly added cue
        h.byId.vttFmtUndoBtn.click();
        assert.equal(h.modal.getSession().visualPositioning.dragging, false, 'Undo must cancel active drag');
        const undoAfterUndo = studio.getState().undoCount;
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 42 });
        assert.equal(studio.getState().undoCount, undoAfterUndo);
        assert.equal(studio.getState().formattingState.trackPlacement.preset, 'default');

        // 4. Session replacement mid-drag cancels and never mutates the newly opened session
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointerdown',
            pointerId: 43,
            button: 0,
            clientX: fRect.left + fRect.width * 0.5,
            clientY: fRect.top + fRect.height * 0.88,
            target: h.byId.vttFmtPosFrame
        });
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointermove',
            pointerId: 43,
            clientX: fRect.left + fRect.width * 0.9,
            clientY: fRect.top + fRect.height * 0.1
        });
        await h.modal.openForSubtitle({ id: 'sub-b01-next', languageCode: 'vi', displayLabel: 'B01 Next', subtitleMediaAssetId: 'a-b01-next' }, { mode: 'format' });
        assert.equal(h.modal.getSession().visualPositioning.dragging, false, 'Reopening session must cancel previous drag');
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 43 });
        assert.equal(h.modal.getSession().studio.getState().undoCount, 0);
        assert.equal(h.modal.getSession().studio.getState().formattingState.trackPlacement.preset, 'default');
        assert.equal(h.fetchCalls.filter((c) => c.method === 'POST').length, 0);
    } finally {
        h.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});

test('H7A-B02: Visual drag and keyboard nudging preserve imported, inherited, and per-cue effective vertical & horizontal anchors', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const h = createH7AModalHarness({
        draftStore,
        presetStore,
        serverVtt: [
            'WEBVTT',
            '',
            '00:00:01.000 --> 00:00:05.000 line:88%,end',
            'Dòng một lời thoại đáy',
            'Dòng hai mọc ngược lên trên',
            '',
            '00:00:06.000 --> 00:00:09.000 line:15%,start position:10%,line-left size:35% align:start',
            'Chú thích góc trên trái',
            '',
            '00:00:10.000 --> 00:00:13.000',
            'Câu kế thừa neo từ track'
        ].join('\n')
    });

    try {
        await h.modal.openForSubtitle({ id: 'sub-b02', languageCode: 'vi', displayLabel: 'B02', subtitleMediaAssetId: 'a-b02' }, { mode: 'format' });
        const studio = h.modal.getSession().studio;
        const [cImportedBottom, cImportedTopLeft, cInherited] = studio.getState().cues;

        // 1. Confirmed reproduction: imported line:88%,end with NO managed override -> drag to X=30%, Y=20%
        studio.selectCueByKey(cImportedBottom.cueKey);
        h.byId.vttFmtScopeCue.checked = true;
        h.byId.vttFmtScopeCue.dispatchEvent({ type: 'change' });
        h.byId.vttFmtVisualPosToggle.click();

        const fRect = h.byId.vttFmtPosFrame.getBoundingClientRect();
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointerdown',
            pointerId: 51,
            button: 0,
            clientX: fRect.left + fRect.width * 0.3,
            clientY: fRect.top + fRect.height * 0.2,
            target: h.byId.vttFmtPosFrame
        });
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 51 });

        const eff1 = studio.getEffectiveCuePlacement(cImportedBottom.cueKey);
        assert.equal(eff1.position, 30);
        assert.equal(eff1.line, 20);
        assert.equal(eff1.lineAlign, 'end', 'Imported line:88%,end must preserve lineAlign="end" even when dragged to Y=20%');
        assert.match(studio.serialize().vttText, /00:00:01\.000 --> 00:00:05\.000 line:20%,end position:30%/);

        // Keyboard arrow nudging upward into Y < 25% also preserves lineAlign="end"
        h.byId.vttFmtPosHandle.dispatchEvent({ type: 'keydown', key: 'ArrowUp', shiftKey: true });
        const eff1Key = studio.getEffectiveCuePlacement(cImportedBottom.cueKey);
        assert.equal(eff1Key.line, 15);
        assert.equal(eff1Key.lineAlign, 'end', 'Keyboard nudge must preserve effective lineAlign="end"');

        // 2. Imported line:15%,start position:10%,line-left size:35% align:start -> drag to X=85%, Y=85%
        studio.selectCueByKey(cImportedTopLeft.cueKey);
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointerdown',
            pointerId: 52,
            button: 0,
            clientX: fRect.left + fRect.width * 0.85,
            clientY: fRect.top + fRect.height * 0.85,
            target: h.byId.vttFmtPosFrame
        });
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 52 });

        const eff2 = studio.getEffectiveCuePlacement(cImportedTopLeft.cueKey);
        assert.equal(eff2.position, 85);
        assert.equal(eff2.line, 85);
        assert.equal(eff2.lineAlign, 'start', 'Imported lineAlign="start" must survive drag to Y=85%');
        assert.equal(eff2.positionAlign, 'line-left', 'Imported positionAlign="line-left" must survive drag to X=85%');
        assert.equal(eff2.size, 35, 'Imported width must be preserved');
        assert.equal(eff2.align, 'start', 'Independent text align must be preserved');
        assert.match(studio.serialize().vttText, /00:00:06\.000 --> 00:00:09\.000 line:85%,start position:85%,line-left size:35% align:start/);

        // 3. Track-inherited anchors (lineAlign='center', positionAlign='line-right') survive drag & keyboard nudge
        studio.updatePlacement('track', null, (p) => {
            p.preset = 'custom';
            p.line = 50;
            p.lineAlign = 'center';
            p.position = 90;
            p.positionAlign = 'line-right';
        });
        studio.selectCueByKey(cInherited.cueKey);
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointerdown',
            pointerId: 53,
            button: 0,
            clientX: fRect.left + fRect.width * 0.2,
            clientY: fRect.top + fRect.height * 0.1,
            target: h.byId.vttFmtPosFrame
        });
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 53 });

        const eff3 = studio.getEffectiveCuePlacement(cInherited.cueKey);
        assert.equal(eff3.position, 20);
        assert.equal(eff3.line, 10);
        assert.equal(eff3.lineAlign, 'center', 'Track-inherited lineAlign="center" must survive drag to Y=10%');
        assert.equal(eff3.positionAlign, 'line-right', 'Track-inherited positionAlign="line-right" must survive drag to X=20%');

        // Keyboard nudge on inherited cue preserves both anchors
        h.byId.vttFmtPosHandle.dispatchEvent({ type: 'keydown', key: 'ArrowRight', shiftKey: true });
        const eff3Key = studio.getEffectiveCuePlacement(cInherited.cueKey);
        assert.equal(eff3Key.position, 25);
        assert.equal(eff3Key.lineAlign, 'center');
        assert.equal(eff3Key.positionAlign, 'line-right');

        // 4. Per-cue explicit override (multiline bottom-anchor) dragged up to Y=15% preserves lineAlign='end' & positionAlign='center'
        studio.updatePlacement('cue', cInherited.cueKey, (p) => {
            p.preset = 'custom';
            p.line = 90;
            p.lineAlign = 'end';
            p.position = 50;
            p.positionAlign = 'center';
        });
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointerdown',
            pointerId: 54,
            button: 0,
            clientX: fRect.left + fRect.width * 0.4,
            clientY: fRect.top + fRect.height * 0.15,
            target: h.byId.vttFmtPosFrame
        });
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 54 });
        const effPerCue = studio.getEffectiveCuePlacement(cInherited.cueKey);
        assert.equal(effPerCue.position, 40);
        assert.equal(effPerCue.line, 15);
        assert.equal(effPerCue.lineAlign, 'end', 'Per-cue explicit lineAlign="end" must survive drag to Y=15%');
        assert.equal(effPerCue.positionAlign, 'center', 'Per-cue explicit positionAlign="center" must survive drag to X=40%');

        // 5. Explicit anchor controls & quick-anchor shortcuts still intentionally change anchors
        h.byId.vttFmtLineAlign.value = 'start';
        h.byId.vttFmtLineAlign.dispatchEvent({ type: 'change' });
        assert.equal(studio.getEffectiveCuePlacement(cInherited.cueKey).lineAlign, 'start');
        h.byId.vttFmtPositionAlign.value = 'line-left';
        h.byId.vttFmtPositionAlign.dispatchEvent({ type: 'change' });
        assert.equal(studio.getEffectiveCuePlacement(cInherited.cueKey).positionAlign, 'line-left');

        const qaBottomRight = h.byId.vttFmtQuickAnchors.querySelectorAll('[data-quick-anchor]')
            .find((b) => b.getAttribute('data-quick-anchor') === 'bottom-right');
        qaBottomRight.click();
        const effQuick = studio.getEffectiveCuePlacement(cInherited.cueKey);
        assert.equal(effQuick.lineAlign, 'end');
        assert.equal(effQuick.positionAlign, 'line-right');
    } finally {
        h.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});

test('H7A-B03: Invalid or incompatible geometry before pointerup cancels drag with zero mutations, zero Undo entries, and zero autosave writes', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const h = createH7AModalHarness({
        draftStore,
        presetStore,
        serverVtt: [
            'WEBVTT',
            '',
            '00:00:01.000 --> 00:00:04.000 line:88%,end position:50% size:88%',
            'Lời thoại thử nghiệm hình học'
        ].join('\n')
    });

    try {
        await h.modal.openForSubtitle({ id: 'sub-b03', languageCode: 'vi', displayLabel: 'B03', subtitleMediaAssetId: 'a-b03' }, { mode: 'format' });
        const studio = h.modal.getSession().studio;
        const cKey = studio.getState().cues[0].cueKey;
        h.byId.vttFmtVisualPosToggle.click();

        const fRect = h.byId.vttFmtPosFrame.getBoundingClientRect();
        const undoBefore = studio.getState().undoCount;
        const putsBefore = fakeIdb.stats.puts;
        const beforePlacement = studio.getEffectiveCuePlacement(cKey);

        // 1. Confirmed reproduction: start drag -> move -> set videoWidth/videoHeight=0 -> resize -> pointerup
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointerdown',
            pointerId: 61,
            button: 0,
            clientX: fRect.left + fRect.width * 0.5,
            clientY: fRect.top + fRect.height * 0.88,
            target: h.byId.vttFmtPosFrame
        });
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointermove',
            pointerId: 61,
            clientX: fRect.left + fRect.width * 0.25,
            clientY: fRect.top + fRect.height * 0.35
        });
        assert.equal(h.modal.getSession().visualPositioning.dragging, true);

        h.byId.vttFmtPreviewVideo.videoWidth = 0;
        h.byId.vttFmtPreviewVideo.videoHeight = 0;
        h.byId.vttFmtPreviewVideo.dispatchEvent({ type: 'resize' });
        assert.equal(h.modal.getSession().visualPositioning.geometryValid, false, 'Geometry must become invalid when videoWidth/videoHeight=0');
        assert.equal(h.modal.getSession().visualPositioning.dragging, false, 'Invalid geometry transition must immediately cancel active drag');

        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 61 });
        await sleep(90);
        await h.modal.waitForDraftQueue();

        assert.deepEqual(studio.getEffectiveCuePlacement(cKey), beforePlacement, 'Cancelled drag must not mutate placement');
        assert.equal(studio.getState().undoCount, undoBefore, 'Cancelled drag must create 0 Undo entries');
        assert.equal(fakeIdb.stats.puts, putsBefore, 'Cancelled drag must trigger 0 IndexedDB writes');

        // 2. Live geometry check on pointerup even if video dimensions dropped to 0 without a prior resize event
        h.byId.vttFmtPreviewVideo.videoWidth = 1920;
        h.byId.vttFmtPreviewVideo.videoHeight = 800;
        h.byId.vttFmtPreviewVideo.dispatchEvent({ type: 'resize' });
        assert.equal(h.modal.getSession().visualPositioning.geometryValid, true);

        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointerdown',
            pointerId: 62,
            button: 0,
            clientX: fRect.left + fRect.width * 0.5,
            clientY: fRect.top + fRect.height * 0.88,
            target: h.byId.vttFmtPosFrame
        });
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointermove',
            pointerId: 62,
            clientX: fRect.left + fRect.width * 0.75,
            clientY: fRect.top + fRect.height * 0.25
        });
        // Zero dimensions WITHOUT firing resize event -> pointerup live guard must still refuse commit!
        h.byId.vttFmtPreviewVideo.videoWidth = 0;
        h.byId.vttFmtPreviewVideo.videoHeight = 0;
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 62 });
        await sleep(90);
        await h.modal.waitForDraftQueue();

        assert.deepEqual(studio.getEffectiveCuePlacement(cKey), beforePlacement, 'pointerup must refuse commit when live video dimensions are 0');
        assert.equal(studio.getState().undoCount, undoBefore);
        assert.equal(fakeIdb.stats.puts, putsBefore);

        // 3. Incompatible aspect-ratio/geometry transition mid-drag cancels instead of committing stale coordinates
        h.byId.vttFmtPreviewVideo.videoWidth = 1920;
        h.byId.vttFmtPreviewVideo.videoHeight = 800;
        h.byId.vttFmtPreviewVideo.dispatchEvent({ type: 'resize' });
        const fRect2 = h.byId.vttFmtPosFrame.getBoundingClientRect();

        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointerdown',
            pointerId: 63,
            button: 0,
            clientX: fRect2.left + fRect2.width * 0.5,
            clientY: fRect2.top + fRect2.height * 0.88,
            target: h.byId.vttFmtPosFrame
        });
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointermove',
            pointerId: 63,
            clientX: fRect2.left + fRect2.width * 0.15,
            clientY: fRect2.top + fRect2.height * 0.4
        });
        // Switch video aspect ratio mid-drag (e.g. 2.39:1 -> 9:16 portrait)
        h.byId.vttFmtPreviewVideo.videoWidth = 720;
        h.byId.vttFmtPreviewVideo.videoHeight = 1280;
        h.byId.vttFmtPreviewVideo.dispatchEvent({ type: 'resize' });
        assert.equal(h.modal.getSession().visualPositioning.dragging, false, 'Incompatible aspect-ratio geometry shift mid-drag must cancel gesture');
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 63 });
        assert.deepEqual(studio.getEffectiveCuePlacement(cKey), beforePlacement);
        assert.equal(studio.getState().undoCount, undoBefore);

        // 4. Fullscreen transition mid-drag cancels cleanly
        h.byId.vttFmtPreviewVideo.videoWidth = 1920;
        h.byId.vttFmtPreviewVideo.videoHeight = 800;
        h.byId.vttFmtPreviewVideo.dispatchEvent({ type: 'resize' });
        const fRect3 = h.byId.vttFmtPosFrame.getBoundingClientRect();
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointerdown',
            pointerId: 64,
            button: 0,
            clientX: fRect3.left + fRect3.width * 0.5,
            clientY: fRect3.top + fRect3.height * 0.88,
            target: h.byId.vttFmtPosFrame
        });
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointermove',
            pointerId: 64,
            clientX: fRect3.left + fRect3.width * 0.35,
            clientY: fRect3.top + fRect3.height * 0.45
        });
        h.doc.dispatchEvent({ type: 'fullscreenchange' });
        assert.equal(h.modal.getSession().visualPositioning.dragging, false, 'fullscreenchange mid-drag must cancel gesture');
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 64 });
        assert.deepEqual(studio.getEffectiveCuePlacement(cKey), beforePlacement);
        assert.equal(studio.getState().undoCount, undoBefore);

        // 5. After geometry is valid again, a normal completed drag produces exactly 1 Undo entry and 1 debounced write
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointerdown',
            pointerId: 65,
            button: 0,
            clientX: fRect3.left + fRect3.width * 0.2,
            clientY: fRect3.top + fRect3.height * 0.4,
            target: h.byId.vttFmtPosFrame
        });
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 65 });
        await sleep(90);
        await h.modal.waitForDraftQueue();
        assert.equal(studio.getEffectiveCuePlacement(cKey).position, 20);
        assert.equal(studio.getEffectiveCuePlacement(cKey).line, 40);
        assert.equal(studio.getState().undoCount, undoBefore + 1);
        assert.equal(fakeIdb.stats.puts, putsBefore + 1);
    } finally {
        h.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});

// ============================================================================
// G. CORRECTIVE02 REGRESSION (H7A-B04 — CONTENT-FITTING POSITIONING HANDLE)
// ============================================================================

test('H7A-B04: Positioning handle fits visible multiline text, typography, wrapping & video geometry without mutating authored size or re-measuring on pointermove', async () => {
    const fakeIdb = createFakeIndexedDB();
    const draftStore = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const presetStore = PresetStoreMod.createPresetStore({ indexedDB: fakeIdb });
    const h = createH7AModalHarness({
        draftStore,
        presetStore,
        serverVtt: [
            'WEBVTT',
            '',
            '00:00:01.000 --> 00:00:06.000 line:50%,center position:12%,line-left size:88% align:start',
            'Trần',
            'Bình',
            'An',
            '',
            '00:00:01.000 --> 00:00:06.000 line:88%,end position:50% size:88% align:center',
            'Ta chỉ là một thiếu niên bình thường ở hẻm Nê Bình mà thôi, nhưng vẫn luôn giữ lòng ngay thẳng trước mọi sóng gió.',
            '',
            '00:00:07.000 --> 00:00:10.000 line:50%,center position:50% size:88% align:center',
            'An'
        ].join('\n')
    });

    try {
        await h.modal.openForSubtitle({ id: 'sub-b04', languageCode: 'vi', displayLabel: 'B04', subtitleMediaAssetId: 'a-b04' }, { mode: 'format' });
        const studio = h.modal.getSession().studio;
        const [cThreeLine, cLongWrapped, cSingleShort] = studio.getState().cues;

        // Enable visual positioning on the 3-line short name ("Trần\nBình\nAn") with authored size: 88%
        studio.selectCueByKey(cThreeLine.cueKey);
        h.byId.vttFmtScopeCue.checked = true;
        h.byId.vttFmtScopeCue.dispatchEvent({ type: 'change' });
        h.byId.vttFmtVisualPosToggle.click();

        const vp = h.modal.getSession().visualPositioning;
        const fRect = h.byId.vttFmtPosFrame.getBoundingClientRect();
        const mThree = vp.handleMetrics;
        assert.ok(mThree && typeof mThree.widthPx === 'number' && typeof mThree.heightPx === 'number', 'handleMetrics must expose measured px dimensions');
        assert.equal(mThree.lineCount, 3, 'Three manual lines must measure as 3 visual lines');
        assert.ok(mThree.widthPx < fRect.width * 0.25, '3-line short cue handle width (' + mThree.widthPx + 'px) must NOT span 88% of frame (' + fRect.width + 'px)');
        assert.equal(h.byId.vttFmtPosHandle.style.width, Math.round(mThree.widthPx) + 'px', 'Handle CSS width must apply measured px width');
        assert.equal(h.byId.vttFmtPosHandle.style.height, Math.round(mThree.heightPx) + 'px', 'Handle CSS height must apply measured multiline px height');
        assert.equal(studio.getEffectiveCuePlacement(cThreeLine.cueKey).size, 88, 'Authored WebVTT size must remain completely untouched');

        // Compare against single-line short cue ("An")
        studio.selectCueByKey(cSingleShort.cueKey);
        h.modal.getSession().previewController.stageController.updateNow();
        h.byId.vttFmtPreviewVideo.dispatchEvent({ type: 'resize' });
        const mSingle = vp.handleMetrics;
        assert.equal(mSingle.lineCount, 1);
        assert.ok(mThree.heightPx > mSingle.heightPx * 1.6, '3-line handle height (' + mThree.heightPx + 'px) must be clearly taller than 1-line (' + mSingle.heightPx + 'px)');

        // Font size increase (100% -> 150%) + bold must recalculate larger handle dimensions
        studio.selectCueByKey(cThreeLine.cueKey);
        h.byId.vttFmtPreviewVideo.dispatchEvent({ type: 'resize' });
        const beforeFont = Object.assign({}, vp.handleMetrics);
        studio.updateStyleField('cue', cThreeLine.cueKey, 'fontSizePercent', 150);
        studio.updateStyleField('cue', cThreeLine.cueKey, 'bold', true);
        h.byId.vttFmtPreviewVideo.dispatchEvent({ type: 'resize' });
        const afterFont = vp.handleMetrics;
        assert.ok(afterFont.widthPx > beforeFont.widthPx, 'Larger bold font must expand handle width');
        assert.ok(afterFont.heightPx > beforeFont.heightPx, 'Larger font must expand handle height');
        assert.equal(studio.getEffectiveCuePlacement(cThreeLine.cueKey).size, 88, 'Typography change must not alter authored size');

        // Long dialogue wrapping: narrower authored size (35%) causes more wrapped visual lines & caps handle width <= 35% + padding
        studio.selectCueByKey(cLongWrapped.cueKey);
        h.byId.vttFmtPreviewVideo.dispatchEvent({ type: 'resize' });
        const mLongWide = Object.assign({}, vp.handleMetrics);
        studio.updatePlacement('cue', cLongWrapped.cueKey, (p) => {
            p.preset = 'custom';
            p.size = 35;
        });
        h.byId.vttFmtPreviewVideo.dispatchEvent({ type: 'resize' });
        const mLongNarrow = vp.handleMetrics;
        assert.ok(mLongNarrow.widthPx < mLongWide.widthPx, 'Narrower wrapping box (35%) must produce a narrower wrapped handle');
        assert.ok(mLongNarrow.lineCount > mLongWide.lineCount || mLongNarrow.heightPx >= mLongWide.heightPx, 'Narrower wrapping box must wrap long text into additional lines');
        assert.equal(studio.getEffectiveCuePlacement(cLongWrapped.cueKey).size, 35);

        // Dialogue text edit recalculates handle dimensions immediately
        studio.editCueText(cSingleShort.cueKey, 'Một câu thoại dài hơn nhiều so với một từ ngắn');
        studio.selectCueByKey(cSingleShort.cueKey);
        h.byId.vttFmtPreviewVideo.dispatchEvent({ type: 'resize' });
        assert.ok(vp.handleMetrics.widthPx > mSingle.widthPx * 2, 'Longer edited dialogue must widen the handle');

        // Video geometry resize recalculates handle proportionally
        studio.selectCueByKey(cThreeLine.cueKey);
        h.byId.vttFmtPreviewVideo.dispatchEvent({ type: 'resize' });
        const beforeResize = Object.assign({}, vp.handleMetrics);
        h.byId.vttFmtVideoViewport.clientWidth = 1280;
        h.byId.vttFmtVideoViewport.clientHeight = 720;
        h.byId.vttFmtPreviewVideo.dispatchEvent({ type: 'resize' });
        const afterResize = vp.handleMetrics;
        assert.ok(afterResize.widthPx > beforeResize.widthPx && afterResize.heightPx > beforeResize.heightPx, 'Doubling video frame size must scale video-relative handle dimensions');

        // Extreme edges (center-anchored at X=0%, end-anchored at Y=0%, X=100%, Y=100%) stay inside video frame (never spill into letterbox/pillarbox)
        const bigRect = h.byId.vttFmtPosFrame.getBoundingClientRect();
        for (const [edgeX, edgeY] of [[0, 0], [100, 0], [0, 100], [100, 100]]) {
            studio.updatePlacement('cue', cThreeLine.cueKey, (p) => {
                p.preset = 'custom';
                p.position = edgeX;
                p.line = edgeY;
                p.positionAlign = 'center';
                p.lineAlign = 'end';
            });
            h.byId.vttFmtPreviewVideo.dispatchEvent({ type: 'resize' });
            const boxLeft = parseFloat(h.byId.vttFmtPosHandle.style.left);
            const boxTop = parseFloat(h.byId.vttFmtPosHandle.style.top);
            const boxW = parseFloat(h.byId.vttFmtPosHandle.style.width);
            const boxH = parseFloat(h.byId.vttFmtPosHandle.style.height);
            assert.ok(boxLeft >= -0.5 && boxLeft + boxW <= bigRect.width + 0.5, 'Handle X must stay inside video content rect at edge (' + edgeX + ',' + edgeY + ')');
            assert.ok(boxTop >= -0.5 && boxTop + boxH <= bigRect.height + 0.5, 'Handle Y must stay inside video content rect at edge (' + edgeX + ',' + edgeY + ')');
            assert.equal(studio.getEffectiveCuePlacement(cThreeLine.cueKey).position, edgeX, 'Authored edge X=' + edgeX + ' must not be clamped');
            assert.equal(studio.getEffectiveCuePlacement(cThreeLine.cueKey).line, edgeY, 'Authored edge Y=' + edgeY + ' must not be clamped');
        }

        // Performance: 30 pointermoves perform ZERO text measurements & ZERO IndexedDB writes; drag still commits accurately
        const fRect2 = h.byId.vttFmtPosFrame.getBoundingClientRect();
        const putsBefore = fakeIdb.stats.puts;
        h.byId.vttFmtPosFrame.dispatchEvent({
            type: 'pointerdown',
            pointerId: 81,
            button: 0,
            clientX: fRect2.left + fRect2.width * 0.5,
            clientY: fRect2.top + fRect2.height * 0.5,
            target: h.byId.vttFmtPosFrame
        });
        const measureBeforeMove = vp.measureComputeCount;
        for (let i = 1; i <= 30; i++) {
            h.byId.vttFmtPosFrame.dispatchEvent({
                type: 'pointermove',
                pointerId: 81,
                clientX: fRect2.left + fRect2.width * (0.1 + i * 0.02),
                clientY: fRect2.top + fRect2.height * (0.2 + i * 0.015)
            });
        }
        assert.equal(vp.measureComputeCount, measureBeforeMove, 'Zero text measurements allowed during 30 pointermove events');
        assert.equal(fakeIdb.stats.puts, putsBefore, 'Zero IndexedDB writes during 30 pointermove events');
        h.byId.vttFmtPosFrame.dispatchEvent({ type: 'pointerup', pointerId: 81 });
        assert.equal(studio.getEffectiveCuePlacement(cThreeLine.cueKey).position, 70);
        assert.equal(studio.getEffectiveCuePlacement(cThreeLine.cueKey).line, 65);
        assert.equal(studio.getEffectiveCuePlacement(cThreeLine.cueKey).size, 88, 'Dragging must never modify authored WebVTT size');
        assert.equal(h.fetchCalls.filter((c) => c.method === 'POST').length, 0);
    } finally {
        h.modal.destroy();
        await draftStore.close();
        await presetStore.close();
    }
});
