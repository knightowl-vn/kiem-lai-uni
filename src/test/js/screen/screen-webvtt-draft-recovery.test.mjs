import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const FormatterCore = require('../../../main/resources/static/js/screen/screen-webvtt-formatter-core.js');
const EditingCore = require('../../../main/resources/static/js/screen/screen-webvtt-editing-core.js');
const DraftStoreMod = require('../../../main/resources/static/js/screen/screen-webvtt-draft-store.js');
const FormatterUi = require('../../../main/resources/static/js/screen/screen-admin-subtitle-formatter.js');

// ============================================================================
// Deterministic Fake IndexedDB & BroadcastChannel for Node.js Testing
// (Real browser IndexedDB across actual page reload is tested separately in Chromium!)
// ============================================================================

function createFakeIndexedDB(options = {}) {
    const databases = new Map();
    const stats = { opens: 0, gets: 0, puts: 0, deletes: 0, transactions: 0 };
    const faults = {
        openError: options.openError || null,
        putError: options.putError || null,
        txError: options.txError || null,
        getDelayMs: options.getDelayMs || 0,
        putDelayMs: options.putDelayMs || 0
    };

    function schedule(delayMs, fn) {
        if (delayMs > 0) {
            setTimeout(fn, delayMs);
        } else {
            queueMicrotask(fn);
        }
    }

    function createStoreState(dbName) {
        if (!databases.has(dbName)) {
            databases.set(dbName, {
                version: 0,
                stores: new Map()
            });
        }
        return databases.get(dbName);
    }

    function open(dbName, version = 1) {
        stats.opens++;
        const req = {
            result: null,
            error: null,
            onsuccess: null,
            onerror: null,
            onupgradeneeded: null,
            onblocked: null
        };
        schedule(0, () => {
            if (faults.openError) {
                req.error = faults.openError;
                if (typeof req.onerror === 'function') req.onerror({ target: req });
                return;
            }
            const dbState = createStoreState(dbName);
            const dbHandle = {
                name: dbName,
                version: Math.max(dbState.version, version),
                onversionchange: null,
                objectStoreNames: {
                    contains(name) { return dbState.stores.has(name); }
                },
                createObjectStore(name, opts = {}) {
                    const st = {
                        name,
                        keyPath: opts.keyPath || 'draftKey',
                        rows: new Map(),
                        indexes: new Map()
                    };
                    dbState.stores.set(name, st);
                    return wrapStoreDef(st);
                },
                close() {},
                transaction(storeName, mode = 'readonly') {
                    stats.transactions++;
                    const st = dbState.stores.get(storeName);
                    if (!st) throw new Error('ObjectStore not found: ' + storeName);
                    let pendingOps = 0;
                    let aborted = false;
                    let finished = false;
                    const stagedOps = [];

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
                            schedule(0, () => {
                                if (typeof tx.onabort === 'function') tx.onabort({ target: tx });
                            });
                        },
                        objectStore(name) {
                            const target = dbState.stores.get(name);
                            return makeStoreHandle(target);
                        }
                    };

                    function maybeFinish() {
                        if (finished || aborted || pendingOps > 0) return;
                        finished = true;
                        schedule(0, () => {
                            if (aborted) return;
                            if (faults.txError) {
                                tx.error = faults.txError;
                                if (typeof tx.onerror === 'function') tx.onerror({ target: tx });
                                return;
                            }
                            for (const op of stagedOps) {
                                if (op.kind === 'put') {
                                    op.store.rows.set(op.key, structuredClone(op.value));
                                } else if (op.kind === 'delete') {
                                    op.store.rows.delete(op.key);
                                }
                            }
                            if (typeof tx.oncomplete === 'function') tx.oncomplete({ target: tx });
                        });
                    }

                    function makeStoreHandle(targetStore) {
                        return {
                            get(key) {
                                stats.gets++;
                                pendingOps++;
                                const r = { result: undefined, error: null, onsuccess: null, onerror: null };
                                schedule(faults.getDelayMs, () => {
                                    if (aborted) return;
                                    const found = targetStore.rows.get(key);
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
                                schedule(faults.getDelayMs, () => {
                                    if (aborted) return;
                                    r.result = Array.from(targetStore.rows.values()).map((v) => structuredClone(v));
                                    if (typeof r.onsuccess === 'function') r.onsuccess({ target: r });
                                    pendingOps--;
                                    maybeFinish();
                                });
                                return r;
                            },
                            put(value) {
                                if (mode !== 'readwrite') throw new Error('Readonly transaction');
                                stats.puts++;
                                pendingOps++;
                                const r = { result: null, error: null, onsuccess: null, onerror: null };
                                if (faults.putError) {
                                    const err = faults.putError;
                                    if (err.syncThrow) {
                                        pendingOps--;
                                        throw err;
                                    }
                                    schedule(faults.putDelayMs, () => {
                                        if (aborted) return;
                                        r.error = err;
                                        tx.error = err;
                                        aborted = true;
                                        finished = true;
                                        if (typeof r.onerror === 'function') r.onerror({ target: r });
                                        if (typeof tx.onerror === 'function') tx.onerror({ target: tx });
                                    });
                                    return r;
                                }
                                const key = value[targetStore.keyPath];
                                stagedOps.push({ kind: 'put', store: targetStore, key, value: structuredClone(value) });
                                schedule(faults.putDelayMs, () => {
                                    if (aborted) return;
                                    r.result = key;
                                    if (typeof r.onsuccess === 'function') r.onsuccess({ target: r });
                                    pendingOps--;
                                    maybeFinish();
                                });
                                return r;
                            },
                            delete(key) {
                                if (mode !== 'readwrite') throw new Error('Readonly transaction');
                                stats.deletes++;
                                pendingOps++;
                                const r = { result: undefined, error: null, onsuccess: null, onerror: null };
                                stagedOps.push({ kind: 'delete', store: targetStore, key });
                                schedule(0, () => {
                                    if (aborted) return;
                                    if (typeof r.onsuccess === 'function') r.onsuccess({ target: r });
                                    pendingOps--;
                                    maybeFinish();
                                });
                                return r;
                            },
                            index(indexName) {
                                const idxDef = targetStore.indexes.get(indexName);
                                if (!idxDef) throw new Error('Index not found: ' + indexName);
                                return {
                                    getAll(queryKey) {
                                        stats.gets++;
                                        pendingOps++;
                                        const r = { result: [], error: null, onsuccess: null, onerror: null };
                                        schedule(faults.getDelayMs, () => {
                                            if (aborted) return;
                                            const out = [];
                                            for (const row of targetStore.rows.values()) {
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

                    return tx;
                }
            };

            function wrapStoreDef(st) {
                return {
                    indexNames: {
                        contains(idx) { return st.indexes.has(idx); }
                    },
                    createIndex(name, keyPath) {
                        st.indexes.set(name, { name, keyPath });
                    }
                };
            }

            req.result = dbHandle;
            if (dbState.version < version) {
                dbState.version = version;
                if (typeof req.onupgradeneeded === 'function') {
                    req.onupgradeneeded({
                        target: {
                            result: dbHandle,
                            transaction: {
                                objectStore(name) { return wrapStoreDef(dbState.stores.get(name)); }
                            }
                        }
                    });
                }
            }
            if (typeof req.onsuccess === 'function') req.onsuccess({ target: req });
        });
        return req;
    }

    function putRawCorruptedRow(dbName, storeName, key, rawObj) {
        const dbState = createStoreState(dbName);
        if (!dbState.stores.has(storeName)) {
            const st = { name: storeName, keyPath: 'draftKey', rows: new Map(), indexes: new Map() };
            st.indexes.set('by_entry_account', { name: 'by_entry_account', keyPath: 'entryAccountScope' });
            st.indexes.set('by_account_savedAt', { name: 'by_account_savedAt', keyPath: ['accountId', 'savedAt'] });
            dbState.stores.set(storeName, st);
            dbState.version = 1;
        }
        dbState.stores.get(storeName).rows.set(key, rawObj);
    }

    function getRawRowCount(dbName = DraftStoreMod.DB_NAME, storeName = DraftStoreMod.STORE_NAME) {
        const dbState = databases.get(dbName);
        if (!dbState || !dbState.stores.has(storeName)) return 0;
        return dbState.stores.get(storeName).rows.size;
    }

    return { open, stats, faults, putRawCorruptedRow, getRawRowCount, databases };
}

function createFakeBroadcastChannelBus() {
    const channels = new Set();
    class FakeBroadcastChannel {
        constructor(name) {
            this.name = name;
            this.onmessage = null;
            this.closed = false;
            channels.add(this);
        }
        postMessage(data) {
            if (this.closed) return;
            for (const ch of channels) {
                if (ch !== this && !ch.closed && ch.name === this.name && typeof ch.onmessage === 'function') {
                    queueMicrotask(() => {
                        if (!ch.closed && typeof ch.onmessage === 'function') {
                            ch.onmessage({ data: structuredClone(data) });
                        }
                    });
                }
            }
        }
        close() {
            this.closed = true;
            channels.delete(this);
        }
    }
    return {
        BroadcastChannel: FakeBroadcastChannel,
        getOpenCount: () => channels.size
    };
}

// ============================================================================
// Lightweight DOM Fixture for Modal Integration Tests (Includes H5 Controls)
// ============================================================================

function makeEl(tag, id = '') {
    const listeners = {};
    const attrs = {};
    const classes = new Set();
    const el = {
        tagName: tag.toUpperCase(),
        id,
        type: tag === 'input' ? 'text' : '',
        style: {},
        hidden: false,
        disabled: false,
        checked: false,
        value: '',
        textContent: '',
        title: '',
        children: [],
        parentNode: null,
        files: [],
        currentTime: 0,
        duration: 120,
        paused: true,
        muted: false,
        dataset: {},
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
            const payload = typeof evt === 'string' ? { type: name, target: el, preventDefault() {} } : Object.assign({ target: el, preventDefault() {} }, evt);
            for (const fn of (listeners[name] || []).slice()) {
                fn(payload);
            }
        },
        click() { el.dispatchEvent('click'); },
        focus() { el._focused = true; },
        blur() { el.dispatchEvent('blur'); },
        pause() { el.paused = true; },
        play() { el.paused = false; return Promise.resolve(); },
        load() {},
        querySelectorAll(sel) {
            const out = [];
            function walk(node) {
                for (const c of node.children || []) {
                    if (sel === '[data-preset-id]' && c.getAttribute('data-preset-id') !== null) out.push(c);
                    else if (sel === '.vtt-fmt-cue-item' && c.classList.contains('vtt-fmt-cue-item')) out.push(c);
                    walk(c);
                }
            }
            walk(el);
            return out;
        }
    };
    return el;
}

function createH5ModalHarness(opts = {}) {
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
        'vttFmtCueNavBar', 'vttFmtCuePagePrevBtn', 'vttFmtCuePageNextBtn', 'vttFmtCueWindowInfo',
        'vttFmtCueJumpInput', 'vttFmtCueJumpBtn', 'vttFmtCueList',
        'vttFmtScopeTrack', 'vttFmtScopeCue', 'vttFmtScopeCueLabel', 'vttFmtPresets',
        'vttFmtFontFamily', 'vttFmtFontSize', 'vttFmtFontSizeValue',
        'vttFmtBold', 'vttFmtItalic', 'vttFmtUnderline', 'vttFmtColor', 'vttFmtBgColor',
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
        const tag = id.includes('Input') || id.includes('Range') || id.includes('Slider') || id.includes('Checkbox') || id.includes('Scope')
            ? (id.includes('LineBreakInput') ? 'textarea' : 'input')
            : (id.includes('Select') || id.includes('FontFamily') || id.includes('ShadowMode') || id.includes('Align') ? 'select' : (id.includes('Btn') ? 'button' : 'div'));
        byId[id] = makeEl(tag, id);
    }
    byId.vttFmtPreviewVideo = makeEl('video', 'vttFmtPreviewVideo');
    byId.vttFmtNewAccessSelect.value = 'PUBLIC';

    const docListeners = {};
    const winListeners = {};
    const downloads = [];
    const blobStore = new Map();
    let blobSeq = 0;

    const doc = {
        hidden: false,
        activeElement: null,
        body: makeEl('body'),
        getElementById(id) { return byId[id] || null; },
        createElement(tag) {
            const el = makeEl(tag);
            if (tag === 'a') {
                el.click = function () {
                    downloads.push({
                        filename: el.download,
                        href: el.href,
                        blob: blobStore.get(el.href) || null
                    });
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
            for (const fn of (docListeners[name] || []).slice()) fn(evt);
        }
    };

    const confirmCalls = [];
    const win = {
        confirm: opts.confirmFn || ((msg) => { confirmCalls.push(msg); return true; }),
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
            const url = 'blob:h5-test-' + (++blobSeq);
            blobStore.set(url, blob);
            return url;
        },
        revokeObjectURL(url) {
            blobStore.delete(url);
        }
    };

    const fetchCalls = [];
    const fetchFn = opts.fetchFn || (async (url, init) => {
        fetchCalls.push({ url, method: (init && init.method) || 'GET', body: init && init.body });
        if (url.endsWith('/preview-playback')) {
            return { ok: true, status: 200, json: async () => ({ available: false, reason: 'test-no-video' }) };
        }
        if (url.endsWith('/content')) {
            return { ok: true, status: 200, text: async () => opts.serverVtt || SAMPLE_VTT };
        }
        return { ok: true, status: 200, json: async () => ({ ok: true }) };
    });

    class MockFileReader {
        readAsText(file) {
            queueMicrotask(() => {
                if (this._aborted) return;
                this.result = typeof file.text === 'string' ? file.text : '';
                if (typeof this.onload === 'function') this.onload();
            });
        }
        abort() { this._aborted = true; }
    }

    const modal = FormatterUi.initSubtitleFormatterModal({
        doc,
        win,
        tracksApi: '/admin/screen/titles/t1/entries/e1/tracks',
        titleId: Object.prototype.hasOwnProperty.call(opts, 'titleId') ? opts.titleId : 'title-1',
        entryId: Object.prototype.hasOwnProperty.call(opts, 'entryId') ? opts.entryId : 'entry-1',
        accountId: Object.prototype.hasOwnProperty.call(opts, 'accountId') ? opts.accountId : 'acct-owner-1',
        draftStore: opts.draftStore,
        autosaveDebounceMs: opts.autosaveDebounceMs !== undefined ? opts.autosaveDebounceMs : 20,
        autosaveMaxWaitMs: opts.autosaveMaxWaitMs !== undefined ? opts.autosaveMaxWaitMs : 80,
        fetchFn,
        FileReaderCtor: MockFileReader,
        urlApi,
        getCsrfHeaders: () => ({ 'X-CSRF-TOKEN': 'tok-1' }),
        onSaved: opts.onSaved || (() => {}),
        onLocalDraftsChanged: opts.onLocalDraftsChanged || (() => {})
    });

    return { modal, byId, doc, win, downloads, confirmCalls, fetchCalls, urlApi };
}

const SAMPLE_VTT = [
    'WEBVTT',
    'Kind: captions',
    '',
    'NOTE Ghi chú gốc cần giữ nguyên',
    '',
    'cue-alpha',
    '00:00:01.000 --> 00:00:04.000',
    'Trần Bình An bước vào hẻm Nê Bình.',
    '',
    'cue-beta',
    '00:00:05.000 --> 00:00:08.500',
    'Ninh Diêu ngẩng đầu nhìn kiếm ý.'
].join('\n');

function sleep(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
}

// ============================================================================
// 1. SIDE-EFFECT-FREE CAPTURE, SNAPSHOT VALIDATION & ROUND-TRIP
// ============================================================================

test('H5-01: captureSnapshot is strictly side-effect-free and restoreFromSnapshot preserves source baseline and dirty state', () => {
    const parsed = FormatterCore.parseWebVtt(SAMPLE_VTT);
    const studio = EditingCore.createStudioDocumentController(parsed);

    // Start an unfinished transient slider gesture
    const k1 = studio.getState().cues[0].cueKey;
    studio.updateStyleField('track', null, 'fontSizePercent', 112, { transient: true });
    studio.updateStyleField('track', null, 'fontSizePercent', 120, { transient: true });

    const beforeUndoCount = studio.getState().undoCount;
    assert.equal(beforeUndoCount, 0, 'Transient slider gesture should not yet be committed to undoStack');

    // Side-effect-free capture MUST NOT commit the gesture or mutate undoStack!
    const snap = studio.captureSnapshot();
    assert.equal(studio.getState().undoCount, 0, 'captureSnapshot must NOT commit unfinished formatting gesture');
    assert.equal(snap.formattingState.trackStyle.fontSizePercent, 120);

    // Now commit gesture and make structural + per-cue edits
    studio.commitPendingGesture();
    assert.equal(studio.getState().undoCount, 1);

    studio.editCueText(k1, 'Trần Bình An\nbước chậm vào hẻm Nê Bình.');
    studio.editCueTiming(k1, '00:00:01.250', '00:00:04.500');
    studio.updateStyleField('cue', k1, 'color', '#ffee00');
    studio.updatePlacement('cue', k1, (p) => { p.preset = 'custom'; p.line = 50; p.lineAlign = 'center'; p.position = 20; p.align = 'start'; p.size = 40; });
    const added = studio.addCueAfter(k1, { text: 'Chú thích: Trần Bình An', startMs: 2000, endMs: 3500 });
    assert.equal(added.ok, true);

    const editedSnap = studio.captureSnapshot();
    const validation = EditingCore.validateStudioSnapshot(editedSnap);
    assert.equal(validation.valid, true, validation.error);

    // Restore into a FRESH controller created from original server source
    const restoredStudio = EditingCore.createStudioDocumentController(FormatterCore.parseWebVtt(SAMPLE_VTT));
    const restoreRes = restoredStudio.restoreFromSnapshot(editedSnap, { resetHistory: true, markDirty: true });
    assert.equal(restoreRes.ok, true);

    const st = restoredStudio.getState();
    assert.equal(st.dirty, true, 'Recovered unsaved work MUST remain dirty relative to server baseline');
    assert.equal(st.cues.length, 3);
    assert.equal(st.cues[0].cueKey, k1);
    assert.equal(st.cues[0].startText, '00:00:01.250');
    assert.deepEqual(st.cues[0].originalPlainLines, ['Trần Bình An', 'bước chậm vào hẻm Nê Bình.']);
    assert.equal(st.formattingState.cueOverridesByKey[k1].style.color, '#ffee00');
    assert.equal(st.formattingState.cueOverridesByKey[k1].placement.position, 20);
    assert.equal(st.selectedCueKey, added.cueKey);

    // Original source baseline MUST still be preserved separately (Restore Original recovers original 2 cues!)
    restoredStudio.restoreOriginalSource();
    const afterOrig = restoredStudio.getState();
    assert.equal(afterOrig.cues.length, 2);
    assert.equal(afterOrig.cues[0].originalPlainLines[0], 'Trần Bình An bước vào hẻm Nê Bình.');
    assert.equal(afterOrig.dirty, false);
});

test('H5-02: validateStudioSnapshot rejects corrupted, unsupported, tampered, XSS, and prototype-pollution payloads without harming active doc', () => {
    const parsed = FormatterCore.parseWebVtt(SAMPLE_VTT);
    const studio = EditingCore.createStudioDocumentController(parsed);
    const validSnap = studio.captureSnapshot();

    // 1. Unsupported version
    assert.equal(EditingCore.validateStudioSnapshot(Object.assign({}, validSnap, { version: 99 })).valid, false);

    // 2. Duplicate cueKey
    const dupCueSnap = structuredClone(validSnap);
    dupCueSnap.cues[1].cueKey = dupCueSnap.cues[0].cueKey;
    assert.equal(EditingCore.validateStudioSnapshot(dupCueSnap).valid, false);

    // 3. Missing CUE block reference (broken 1-to-1 bijection)
    const badBlockSnap = structuredClone(validSnap);
    badBlockSnap.blocks = badBlockSnap.blocks.filter((b) => b.kind !== 'CUE');
    assert.equal(EditingCore.validateStudioSnapshot(badBlockSnap).valid, false);

    // 4. Unsafe XSS script inside cue dialogue
    const xssSnap = structuredClone(validSnap);
    xssSnap.cues[0].originalPlainLines = ['<script>alert(1)</script>'];
    xssSnap.cues[0].rawPayloadLines = ['<script>alert(1)</script>'];
    assert.equal(EditingCore.validateStudioSnapshot(xssSnap).valid, false);

    // 5. Tampered manual line-break override changing words
    const tamperedLbSnap = structuredClone(validSnap);
    tamperedLbSnap.formattingState.cueOverridesByKey[validSnap.cues[0].cueKey] = {
        lines: ['Nội dung bị sửa lén trong line break']
    };
    assert.equal(EditingCore.validateStudioSnapshot(tamperedLbSnap).valid, false);

    // 6. Unsafe STYLE block CSS injection
    const badStyleSnap = structuredClone(validSnap);
    badStyleSnap.blocks.unshift({ kind: 'STYLE', lines: ['STYLE', '::cue { background: url(javascript:alert(1)); }'], managed: false });
    assert.equal(EditingCore.validateStudioSnapshot(badStyleSnap).valid, false);

    // 7. Prototype pollution key inside cueOverridesByKey
    const protoSnap = JSON.parse(JSON.stringify(validSnap));
    Object.defineProperty(protoSnap.formattingState.cueOverridesByKey, '__proto__', {
        value: { style: { bold: true } },
        enumerable: true
    });
    assert.equal(EditingCore.validateStudioSnapshot(protoSnap).valid, false);

    // Active studio remains untouched after failed restore
    const failRestore = studio.restoreFromSnapshot(xssSnap);
    assert.equal(failRestore.ok, false);
    assert.equal(studio.getState().cues[0].originalPlainLines[0], 'Trần Bình An bước vào hẻm Nê Bình.');
});

// ============================================================================
// 2. ACCOUNT, ENTRY, TRACK, LANGUAGE ISOLATION & CREATE-MODE DISCOVERY
// ============================================================================

test('H5-03: Strict account, entry, track, language isolation and refusal of shared anonymous namespace', async () => {
    const fakeIdb = createFakeIndexedDB();
    const store = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });

    // Missing accountId MUST NOT generate a shared anonymous draft key!
    assert.equal(DraftStoreMod.buildExistingDraftKey({ accountId: '', titleId: 't1', entryId: 'e1', subtitleId: 's1' }), null);
    assert.equal(DraftStoreMod.buildCreateDraftKey({ accountId: null, titleId: 't1', entryId: 'e1', localDraftId: 'ld1' }), null);

    // Account A edits Track 1 in Entry 1
    const hA = createH5ModalHarness({ draftStore: store, accountId: 'acct-A', titleId: 't1', entryId: 'e1' });
    // Account B opens the SAME Track 1 in Entry 1
    const hB = createH5ModalHarness({ draftStore: store, accountId: 'acct-B', titleId: 't1', entryId: 'e1' });
    // Account A opens Entry 2
    const hE2 = createH5ModalHarness({ draftStore: store, accountId: 'acct-A', titleId: 't1', entryId: 'e2' });
    // Unauthenticated (missing accountId)
    const hAnon = createH5ModalHarness({ draftStore: store, accountId: '', titleId: 't1', entryId: 'e1' });

    try {
        await hA.modal.openForSubtitle({ id: 'sub-1', languageCode: 'vi', displayLabel: 'Tiếng Việt', subtitleMediaAssetId: 'asset-1' }, { mode: 'format' });
        hA.byId.vttFmtCueLineBreakInput.value = 'Bản dịch riêng của Tài khoản A';
        hA.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        hA.byId.vttFmtCueLineBreakInput.blur();
        const saveRes = await hA.modal.flushDraftAutosaveNow();
        assert.equal(saveRes.ok, true);

        // Account B MUST NOT see Account A's draft!
        await hB.modal.openForSubtitle({ id: 'sub-1', languageCode: 'vi', displayLabel: 'Tiếng Việt', subtitleMediaAssetId: 'asset-1' }, { mode: 'format' });
        assert.equal(hB.modal.getSession().draft.recoveryMode, 'none');

        // Account A on Entry 2 MUST NOT see Entry 1's draft!
        await hE2.modal.openForSubtitle({ id: 'sub-1', languageCode: 'vi', displayLabel: 'Tiếng Việt', subtitleMediaAssetId: 'asset-1' }, { mode: 'format' });
        assert.equal(hE2.modal.getSession().draft.recoveryMode, 'none');

        // Unauthenticated session refuses IDB persistence, shows truthful status, yet JSON backup STILL works!
        await hAnon.modal.openForSubtitle({ id: 'sub-1', languageCode: 'vi', displayLabel: 'Tiếng Việt', subtitleMediaAssetId: 'asset-1' }, { mode: 'format' });
        const anonFlush = await hAnon.modal.flushDraftAutosaveNow();
        assert.equal(anonFlush.ok, false);
        assert.equal(anonFlush.code, 'NO_AUTHENTICATED_SCOPE');
        assert.equal(hAnon.byId.vttFmtDraftStatus.textContent, 'Không thể lưu bản nháp');
        assert.equal(hAnon.modal.handleBackupExport(null), true);
        assert.equal(hAnon.downloads.length, 1);
    } finally {
        hA.modal.destroy();
        hB.modal.destroy();
        hE2.modal.destroy();
        hAnon.modal.destroy();
        await store.close();
    }
});

test('H5-04: Create-mode draft recovers without reselecting original file and two same-language/filename drafts never overwrite each other', async () => {
    const fakeIdb = createFakeIndexedDB();
    const store = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });

    const h1 = createH5ModalHarness({ draftStore: store });
    const h2 = createH5ModalHarness({ draftStore: store });
    const hRecover = createH5ModalHarness({ draftStore: store });

    try {
        // Draft 1: vi, episode1.vtt
        await h1.modal.openForNewSubtitle({ rawVtt: SAMPLE_VTT, filename: 'episode1.vtt', languageCode: 'vi', displayLabel: 'Tiếng Việt bản 1' });
        h1.byId.vttFmtCueLineBreakInput.value = 'Lời thoại bản nháp tạo mới 1';
        h1.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        h1.byId.vttFmtCueLineBreakInput.blur();
        const r1 = await h1.modal.flushDraftAutosaveNow();
        assert.equal(r1.ok, true);
        assert.equal(h1.fetchCalls.filter((c) => c.method === 'POST').length, 0, 'Create-mode autosave MUST perform ZERO server POSTs');

        // Draft 2: SAME language 'vi' & SAME filename 'episode1.vtt' -> distinct localDraftId!
        await h2.modal.openForNewSubtitle({ rawVtt: SAMPLE_VTT, filename: 'episode1.vtt', languageCode: 'vi', displayLabel: 'Tiếng Việt bản 2' });
        h2.byId.vttFmtCueLineBreakInput.value = 'Lời thoại bản nháp tạo mới 2';
        h2.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        h2.byId.vttFmtCueLineBreakInput.blur();
        const r2 = await h2.modal.flushDraftAutosaveNow();
        assert.equal(r2.ok, true);
        assert.notEqual(r1.draftKey, r2.draftKey, 'Two local create drafts with same lang/filename must NEVER collide');

        // Simulated reload: open create mode WITHOUT reselecting any file (`rawVtt: ''`)!
        await hRecover.modal.openForNewSubtitle({ rawVtt: '', filename: '', languageCode: 'vi', displayLabel: '' });
        const recSess = hRecover.modal.getSession();
        assert.equal(recSess.draft.recoveryMode, 'recovery');
        assert.equal(recSess.draft.pendingRecoveryList.length, 2);

        // Select Draft 1 explicitly and click Restore
        hRecover.byId.vttFmtDraftSelect.value = r1.draftKey;
        hRecover.byId.vttFmtDraftSelect.dispatchEvent('change');
        hRecover.byId.vttFmtDraftRestoreBtn.click();

        const restoredState = hRecover.modal.getSession().studio.getState();
        assert.equal(restoredState.cues[0].originalPlainLines[0], 'Lời thoại bản nháp tạo mới 1');
        assert.equal(hRecover.modal.getSession().newDraftMeta.displayLabel, 'Tiếng Việt bản 1');
        assert.equal(hRecover.modal.getSession().dirty, true);
    } finally {
        h1.modal.destroy();
        h2.modal.destroy();
        hRecover.modal.destroy();
        await store.close();
    }
});

// ============================================================================
// 3. PENDING & INVALID EDITOR INPUT PRESERVATION (H5 MANDATORY + H4-B01/B02)
// ============================================================================

test('H5-05: Invalid dialogue, invalid timing, and dual valid pending inputs survive autosave & restore; invalid inputs keep blocking Export/Save until fixed', async () => {
    const fakeIdb = createFakeIndexedDB();
    const store = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });

    const sub = { id: 'sub-pending', languageCode: 'vi', displayLabel: 'Tiếng Việt', subtitleMediaAssetId: 'asset-1' };

    // --- Example A: Invalid dialogue ("Bản dịch mới\n\nDòng thứ hai") ---
    const hA1 = createH5ModalHarness({ draftStore: store });
    const hA2 = createH5ModalHarness({ draftStore: store });
    try {
        await hA1.modal.openForSubtitle(sub, { mode: 'format' });
        hA1.byId.vttFmtCueLineBreakInput.value = 'Bản dịch mới\n\nDòng thứ hai';
        hA1.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        hA1.byId.vttFmtCueLineBreakInput.blur();
        assert.equal(hA1.modal.getSession().hasInvalidTextDraft, true);
        await hA1.modal.flushDraftAutosaveNow();

        // Reload & restore
        await hA2.modal.openForSubtitle(sub, { mode: 'format' });
        assert.equal(hA2.modal.getSession().draft.recoveryMode, 'recovery');
        // Server content must NOT be silently overwritten before clicking Restore!
        assert.equal(hA2.byId.vttFmtCueLineBreakInput.value, 'Trần Bình An bước vào hẻm Nê Bình.');

        hA2.byId.vttFmtDraftRestoreBtn.click();
        assert.equal(hA2.byId.vttFmtCueLineBreakInput.value, 'Bản dịch mới\n\nDòng thứ hai');
        assert.equal(hA2.modal.getSession().hasInvalidTextDraft, true);
        assert.ok(hA2.byId.vttFmtCueLineBreakError.textContent.length > 0);

        // VTT Export and Server Save MUST remain blocked!
        hA2.byId.vttFmtExportBtn.click();
        assert.equal(hA2.downloads.length, 0, 'Export MUST remain blocked while restored invalid dialogue exists');
        hA2.byId.vttFmtSaveBtn.click();
        assert.equal(hA2.fetchCalls.filter((c) => c.method === 'POST').length, 0, 'Save POST MUST remain blocked');

        // JSON Backup Export MUST STILL SUCCEED even with invalid pending dialogue!
        hA2.byId.vttFmtBackupExportBtn.click();
        assert.equal(hA2.downloads.length, 1);

        // Correcting the invalid dialogue restores normal Export behavior
        hA2.byId.vttFmtCueLineBreakInput.value = 'Bản dịch mới\nDòng thứ hai';
        hA2.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        hA2.byId.vttFmtCueLineBreakInput.blur();
        assert.equal(hA2.modal.getSession().hasInvalidTextDraft, false);
        hA2.byId.vttFmtExportBtn.click();
        assert.equal(hA2.downloads.length, 2);
    } finally {
        hA1.modal.destroy();
        hA2.modal.destroy();
    }

    // --- Example B: Invalid timing (start 00:00:10.000 > end 00:00:04.000) ---
    const subB = { id: 'sub-pending-b', languageCode: 'vi', displayLabel: 'Tiếng Việt', subtitleMediaAssetId: 'asset-1' };
    const hB1 = createH5ModalHarness({ draftStore: store });
    const hB2 = createH5ModalHarness({ draftStore: store });
    try {
        await hB1.modal.openForSubtitle(subB, { mode: 'format' });
        hB1.byId.vttFmtCueStartInput.value = '00:00:10.000';
        hB1.byId.vttFmtCueStartInput.dispatchEvent('input');
        hB1.byId.vttFmtCueStartInput.blur();
        assert.equal(hB1.modal.getSession().hasInvalidTimingDraft, true);
        await hB1.modal.flushDraftAutosaveNow();

        await hB2.modal.openForSubtitle(subB, { mode: 'format' });
        hB2.byId.vttFmtDraftRestoreBtn.click();
        assert.equal(hB2.byId.vttFmtCueStartInput.value, '00:00:10.000');
        assert.equal(hB2.byId.vttFmtCueEndInput.value, '00:00:04.000');
        assert.equal(hB2.modal.getSession().hasInvalidTimingDraft, true);
        assert.ok(hB2.byId.vttFmtCueTimingError.textContent.length > 0);
        hB2.byId.vttFmtExportBtn.click();
        assert.equal(hB2.downloads.length, 0);
    } finally {
        hB1.modal.destroy();
        hB2.modal.destroy();
    }

    // --- Example C: Both valid uncommitted pending dialogue AND timing survive recovery ---
    const subC = { id: 'sub-pending-c', languageCode: 'vi', displayLabel: 'Tiếng Việt', subtitleMediaAssetId: 'asset-1' };
    const hC1 = createH5ModalHarness({ draftStore: store });
    const hC2 = createH5ModalHarness({ draftStore: store });
    try {
        await hC1.modal.openForSubtitle(subC, { mode: 'format' });
        // Type into BOTH fields WITHOUT blurring (uncommitted valid pending edits!)
        hC1.byId.vttFmtCueStartInput.value = '00:00:01.250';
        hC1.byId.vttFmtCueStartInput.dispatchEvent('input');
        hC1.byId.vttFmtCueLineBreakInput.value = 'Cả hai trường chưa blur đều phải sống sót';
        hC1.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        await hC1.modal.flushDraftAutosaveNow();

        await hC2.modal.openForSubtitle(subC, { mode: 'format' });
        hC2.byId.vttFmtDraftRestoreBtn.click();
        assert.equal(hC2.byId.vttFmtCueStartInput.value, '00:00:01.250');
        assert.equal(hC2.byId.vttFmtCueLineBreakInput.value, 'Cả hai trường chưa blur đều phải sống sót');
        assert.equal(hC2.modal.getSession().pendingTimingDirty, true);
        assert.equal(hC2.modal.getSession().pendingTextDirty, true);

        // Clicking Export flushes and preserves BOTH valid pending edits!
        hC2.byId.vttFmtExportBtn.click();
        assert.equal(hC2.downloads.length, 1);
        const exportedText = await hC2.downloads[0].blob.text();
        assert.match(exportedText, /00:00:01\.250 --> 00:00:04\.000/);
        assert.match(exportedText, /Cả hai trường chưa blur đều phải sống sót/);
    } finally {
        hC1.modal.destroy();
        hC2.modal.destroy();
        await store.close();
    }
});

// ============================================================================
// 4. SOURCE-VERSION CONFLICTS & CONCURRENT-TAB ATOMIC PROTECTION
// ============================================================================

test('H5-06: Stale source version warns, never auto-restores, allows backup, and preserves stale expectedCurrentMediaAssetId (no 409 bypass)', async () => {
    const fakeIdb = createFakeIndexedDB();
    const store = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });

    const hOld = createH5ModalHarness({ draftStore: store, serverVtt: SAMPLE_VTT });
    let capturedExpectedAssetId = null;
    const hNew = createH5ModalHarness({
        draftStore: store,
        serverVtt: SAMPLE_VTT.replace('hẻm Nê Bình.', 'hẻm Nê Bình (bản mới trên máy chủ).'),
        fetchFn: async (url, init) => {
            if (url.endsWith('/preview-playback')) return { ok: true, status: 200, json: async () => ({ available: false }) };
            if (url.endsWith('/content')) return { ok: true, status: 200, text: async () => SAMPLE_VTT.replace('hẻm Nê Bình.', 'hẻm Nê Bình (bản mới trên máy chủ).') };
            if (url.endsWith('/replace')) {
                capturedExpectedAssetId = init.body.get('expectedCurrentMediaAssetId');
                return { ok: false, status: 409, json: async () => ({ code: 'CONCURRENT_STATE_MISMATCH', message: 'Server version changed' }) };
            }
            return { ok: true, status: 200, json: async () => ({}) };
        }
    });

    try {
        await hOld.modal.openForSubtitle({ id: 'sub-stale', languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'asset-v1' }, { mode: 'format' });
        hOld.byId.vttFmtCueLineBreakInput.value = 'Bản sửa cục bộ dựa trên v1';
        hOld.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        hOld.byId.vttFmtCueLineBreakInput.blur();
        await hOld.modal.flushDraftAutosaveNow();

        // Server now serves asset-v2
        await hNew.modal.openForSubtitle({ id: 'sub-stale', languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'asset-v2' }, { mode: 'format' });
        assert.equal(hNew.modal.getSession().draft.recoveryMode, 'stale-source');
        // Must NOT auto-restore over newer server content!
        assert.equal(hNew.byId.vttFmtCueLineBreakInput.value, 'Trần Bình An bước vào hẻm Nê Bình (bản mới trên máy chủ).');

        // Exporting stored stale draft backup works without overwriting current view
        hNew.byId.vttFmtDraftBackupStoredBtn.click();
        assert.equal(hNew.downloads.length, 1);

        // Explicitly restoring stale draft keeps asset-v1 so server 409 protection is NEVER bypassed!
        hNew.byId.vttFmtDraftRestoreBtn.click();
        assert.equal(hNew.modal.getSession().loadedMediaAssetId, 'asset-v1');
        assert.equal(hNew.byId.vttFmtConflictBox.style.display, 'flex');

        hNew.byId.vttFmtSaveBtn.click();
        await sleep(30);
        assert.equal(capturedExpectedAssetId, 'asset-v1', 'Must send stale asset-v1, NEVER newer asset-v2');
        // Draft MUST still be retained after 409!
        const storedAfter409 = await store.getDraft(hNew.modal.getSession().draft.draftKey);
        assert.equal(storedAfter409.found, true);
    } finally {
        hOld.modal.destroy();
        hNew.modal.destroy();
        await store.close();
    }
});

test('H5-07: Concurrent two tabs detect atomic revision conflict (even without BroadcastChannel), support Fork & Takeover, and BroadcastChannel stays leak-free', async () => {
    const fakeIdb = createFakeIndexedDB();
    const bus = createFakeBroadcastChannelBus();

    // First test pure atomic IDB conflict WITHOUT BroadcastChannel (sole correctness mechanism is IDB CAS!)
    const storeNoBc = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const sub = { id: 'sub-tabs', languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'asset-1' };
    const tab1 = createH5ModalHarness({ draftStore: storeNoBc });
    const tab2 = createH5ModalHarness({ draftStore: storeNoBc });

    try {
        await tab1.modal.openForSubtitle(sub, { mode: 'format' });
        await tab2.modal.openForSubtitle(sub, { mode: 'format' });

        // Tab 1 saves rev 1
        tab1.byId.vttFmtCueLineBreakInput.value = 'Chỉnh sửa của Tab 1';
        tab1.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        tab1.byId.vttFmtCueLineBreakInput.blur();
        const r1 = await tab1.modal.flushDraftAutosaveNow();
        assert.equal(r1.ok, true);
        assert.equal(r1.draftRevision, 1);

        // Tab 2 (still at savedRevision 0) tries to save -> atomic CAS MUST reject with CONCURRENT_TAB_CONFLICT!
        tab2.byId.vttFmtCueLineBreakInput.value = 'Chỉnh sửa độc lập của Tab 2';
        tab2.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        tab2.byId.vttFmtCueLineBreakInput.blur();
        const r2 = await tab2.modal.flushDraftAutosaveNow();
        assert.equal(r2.ok, false);
        assert.equal(r2.code, 'CONCURRENT_TAB_CONFLICT');
        assert.equal(tab2.modal.getSession().draft.autosavePausedByConflict, true);
        assert.equal(tab2.modal.getSession().draft.recoveryMode, 'concurrent-conflict');

        // Tab 2 clicks Fork -> saves Tab 2's work as separate local create draft while preserving Tab 1's draft!
        tab2.byId.vttFmtDraftForkBtn.click();
        await tab2.modal.waitForDraftQueue();
        assert.equal(tab2.modal.getSession().mode, 'create');

        const tab1Check = await storeNoBc.getDraft(r1.draftKey);
        assert.equal(tab1Check.record.snapshot.cues[0].originalPlainLines[0], 'Chỉnh sửa của Tab 1');
        const tab2Check = await storeNoBc.getDraft(tab2.modal.getSession().draft.draftKey);
        assert.equal(tab2Check.record.snapshot.cues[0].originalPlainLines[0], 'Chỉnh sửa độc lập của Tab 2');
    } finally {
        tab1.modal.destroy();
        tab2.modal.destroy();
        await storeNoBc.close();
    }

    // Second: test BroadcastChannel live notification + Takeover + zero leaked channels after close!
    const storeBc = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: bus.BroadcastChannel });
    const sub2 = { id: 'sub-tabs-bc', languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'asset-1' };
    const tA = createH5ModalHarness({ draftStore: storeBc });
    const tB = createH5ModalHarness({ draftStore: storeBc });
    assert.equal(bus.getOpenCount(), 0, 'Closed/idle modals must hold ZERO open BroadcastChannels');

    try {
        await tA.modal.openForSubtitle(sub2, { mode: 'format' });
        await tB.modal.openForSubtitle(sub2, { mode: 'format' });
        assert.equal(bus.getOpenCount(), 2);

        tA.byId.vttFmtCueLineBreakInput.value = 'Tab A cập nhật';
        tA.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        tA.byId.vttFmtCueLineBreakInput.blur();
        await tA.modal.flushDraftAutosaveNow();
        await sleep(15);

        assert.equal(tB.modal.getSession().draft.autosavePausedByConflict, true);
        assert.equal(tB.modal.getSession().draft.recoveryMode, 'concurrent-conflict');

        // Tab B explicitly clicks Takeover
        tB.byId.vttFmtCueLineBreakInput.value = 'Tab B tiếp quản có chủ đích';
        tB.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        tB.byId.vttFmtCueLineBreakInput.blur();
        tB.byId.vttFmtDraftTakeoverBtn.click();
        await tB.modal.waitForDraftQueue();
        assert.equal(tB.modal.getSession().draft.autosavePausedByConflict, false);
        assert.equal(tB.modal.getSession().draft.savedRevision, 2);
    } finally {
        tA.modal.close();
        tB.modal.close();
        assert.equal(bus.getOpenCount(), 0, 'Closing modals MUST release ALL BroadcastChannel handles immediately');
        tA.modal.destroy();
        tB.modal.destroy();
        await storeBc.close();
    }
});

// ============================================================================
// 5. ASYNC ORDERING, LATE CALLBACKS, DISCARD, SERVER SAVE CLEANUP & FAILURES
// ============================================================================

test('H5-08: Ordered writes, discard while write pending (no resurrection), dismiss preserves draft, and late track-switch callbacks are fenced', async () => {
    const fakeIdb = createFakeIndexedDB({ putDelayMs: 15, getDelayMs: 15 });
    const store = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const sub1 = { id: 'sub-async-1', languageCode: 'vi', displayLabel: 'VI 1', subtitleMediaAssetId: 'a1' };
    const sub2 = { id: 'sub-async-2', languageCode: 'en', displayLabel: 'EN 2', subtitleMediaAssetId: 'a2' };

    const h = createH5ModalHarness({ draftStore: store });
    try {
        await h.modal.openForSubtitle(sub1, { mode: 'format' });
        const key1 = h.modal.getSession().draft.draftKey;

        // Queue Write 1 ("V1") then immediately queue Write 2 ("V2") while Write 1 is delayed in IDB
        h.byId.vttFmtCueLineBreakInput.value = 'Phiên bản viết 1';
        h.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        h.byId.vttFmtCueLineBreakInput.blur();
        const p1 = h.modal.flushDraftAutosaveNow();

        h.byId.vttFmtCueLineBreakInput.value = 'Phiên bản viết 2 mới nhất';
        h.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        h.byId.vttFmtCueLineBreakInput.blur();
        const p2 = h.modal.flushDraftAutosaveNow();

        await Promise.all([p1, p2]);
        const afterOrdered = await store.getDraft(key1);
        assert.equal(afterOrdered.record.snapshot.cues[0].originalPlainLines[0], 'Phiên bản viết 2 mới nhất');
        assert.equal(afterOrdered.record.draftRevision, 2);

        // Switch tracks rapidly while discovery of sub1 is delayed -> sub2 must NEVER receive sub1's recovery banner!
        const slowOpenSub1 = h.modal.openForSubtitle(sub1, { mode: 'format' });
        const openSub2 = h.modal.openForSubtitle(sub2, { mode: 'format' });
        await Promise.all([slowOpenSub1, openSub2]);
        assert.equal(h.modal.getSession().subtitle.id, 'sub-async-2');
        assert.equal(h.modal.getSession().draft.recoveryMode, 'none');

        // Reopen sub1 -> click Dismiss ("Để sau") -> banner hides WITHOUT deleting stored draft!
        await h.modal.openForSubtitle(sub1, { mode: 'format' });
        assert.equal(h.modal.getSession().draft.recoveryMode, 'recovery');
        h.byId.vttFmtDraftDismissBtn.click();
        assert.equal(h.modal.getSession().draft.recoveryMode, 'none');
        assert.equal((await store.getDraft(key1)).found, true, 'Dismiss must NOT delete stored draft');

        // Reopen sub1 -> trigger write + immediate Discard ("Xóa bản nháp") -> draft must stay deleted (no resurrection!)
        await h.modal.openForSubtitle(sub1, { mode: 'format' });
        h.byId.vttFmtDraftRestoreBtn.click();
        h.byId.vttFmtCueLineBreakInput.value = 'Đang viết ngay trước khi xóa';
        h.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        h.byId.vttFmtCueLineBreakInput.blur();
        const inFlightWrite = h.modal.flushDraftAutosaveNow();
        // Force discard via banner while write is in flight
        h.modal.getSession().draft.recoveryMode = 'recovery';
        h.modal.getSession().draft.pendingRecoveryList = [{ draftKey: key1 }];
        h.byId.vttFmtDraftDiscardBtn.click();
        await inFlightWrite;
        await h.modal.waitForDraftQueue();
        assert.equal((await store.getDraft(key1)).found, false, 'Discarded draft must NEVER resurrect after in-flight write completes');
    } finally {
        h.modal.destroy();
        await store.close();
    }
});

test('H5-09: Server Save cleans up exact saved draft, preserves in-flight newer edits, transitions create->format, retains on failure, and VTT Export never clears draft', async () => {
    const fakeIdb = createFakeIndexedDB();
    const store = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });

    // --- Part A: VTT Export never removes draft; confirmed Save with zero newer edits cleans up exact draft ---
    let serverMode = 'ok';
    const h1 = createH5ModalHarness({
        draftStore: store,
        fetchFn: async (url, init) => {
            if (url.endsWith('/preview-playback')) return { ok: true, status: 200, json: async () => ({ available: false }) };
            if (url.endsWith('/content')) return { ok: true, status: 200, text: async () => SAMPLE_VTT };
            if (url.endsWith('/replace') || url.endsWith('/upload')) {
                if (serverMode === 'network-fail') throw new Error('Network down');
                if (serverMode === '500') return { ok: false, status: 500, json: async () => ({ message: 'Server error' }) };
                return {
                    ok: true,
                    status: 200,
                    json: async () => ({
                        id: url.endsWith('/upload') ? 'sub-created-99' : 'sub-save-1',
                        languageCode: 'vi',
                        displayLabel: 'Tiếng Việt',
                        publicationStatus: 'DRAFT',
                        subtitleMediaAssetId: 'asset-saved-v2'
                    })
                };
            }
            return { ok: true, status: 200, json: async () => ({}) };
        }
    });

    try {
        await h1.modal.openForSubtitle({ id: 'sub-save-1', languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'asset-v1' }, { mode: 'format' });
        const key1 = h1.modal.getSession().draft.draftKey;
        h1.byId.vttFmtCueLineBreakInput.value = 'Bản sửa chuẩn bị lưu máy chủ';
        h1.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        h1.byId.vttFmtCueLineBreakInput.blur();
        await h1.modal.flushDraftAutosaveNow();

        // Normal .vtt Export MUST NOT clear the local draft!
        h1.byId.vttFmtExportBtn.click();
        await h1.modal.waitForDraftQueue();
        assert.equal((await store.getDraft(key1)).found, true, 'VTT Export must NOT delete local draft');

        // Network failure retains local draft
        serverMode = 'network-fail';
        h1.byId.vttFmtSaveBtn.click();
        await sleep(25);
        assert.equal((await store.getDraft(key1)).found, true, 'Network failure must retain local draft');

        // HTTP 500 retains local draft
        serverMode = '500';
        h1.byId.vttFmtSaveBtn.click();
        await sleep(25);
        assert.equal((await store.getDraft(key1)).found, true, 'HTTP 500 must retain local draft');

        // Confirmed Save with NO newer edits deletes exact local draft
        serverMode = 'ok';
        h1.byId.vttFmtSaveBtn.click();
        await sleep(25);
        await h1.modal.waitForDraftQueue();
        assert.equal((await store.getDraft(key1)).found, false, 'Confirmed Save with zero newer edits must delete exact saved draft');
        assert.equal(h1.modal.getSession().dirty, false);
    } finally {
        h1.modal.destroy();
    }

    // --- Part B: Create-mode Save WITH newer edits arriving while Save POST is in flight ---
    let resolveSavePost = null;
    const h2 = createH5ModalHarness({
        draftStore: store,
        fetchFn: async (url) => {
            if (url.endsWith('/preview-playback')) return { ok: true, status: 200, json: async () => ({ available: false }) };
            if (url.endsWith('/upload')) {
                return new Promise((resolve) => {
                    resolveSavePost = () => resolve({
                        ok: true,
                        status: 200,
                        json: async () => ({
                            id: 'sub-created-in-flight',
                            languageCode: 'vi',
                            displayLabel: 'Tập 1 VI',
                            publicationStatus: 'DRAFT',
                            subtitleMediaAssetId: 'asset-new-1'
                        })
                    });
                });
            }
            return { ok: true, status: 200, json: async () => ({}) };
        }
    });

    try {
        await h2.modal.openForNewSubtitle({ rawVtt: SAMPLE_VTT, filename: 'ep1.vtt', languageCode: 'vi', displayLabel: 'Tập 1 VI' });
        const createKey = h2.modal.getSession().draft.draftKey;
        h2.byId.vttFmtCueLineBreakInput.value = 'Bản gửi lên máy chủ';
        h2.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        h2.byId.vttFmtCueLineBreakInput.blur();
        await h2.modal.flushDraftAutosaveNow();

        // Start create upload POST
        h2.byId.vttFmtSaveBtn.click();
        await sleep(10);
        assert.equal(h2.modal.getSession().saving, true);

        // Simulate newer edit arriving while POST is in flight
        h2.modal.getSession().studio.editCueText(h2.modal.getSession().selectedCueKey, 'Chỉnh sửa mới hơn trong lúc đang tải lên');
        h2.modal.getSession().editRevision++;

        resolveSavePost();
        await sleep(30);
        await h2.modal.flushDraftAutosaveNow();
        await h2.modal.waitForDraftQueue();

        // Old create draft cleaned up, newer edit migrated to real track draft key!
        assert.equal((await store.getDraft(createKey)).found, false);
        const migratedKey = DraftStoreMod.buildExistingDraftKey({
            accountId: 'acct-owner-1',
            titleId: 'title-1',
            entryId: 'entry-1',
            subtitleId: 'sub-created-in-flight'
        });
        const migrated = await store.getDraft(migratedKey);
        assert.equal(migrated.found, true, 'Newer in-flight edits must survive and migrate to new track draft key');
        assert.equal(migrated.record.snapshot.cues[0].originalPlainLines[0], 'Chỉnh sửa mới hơn trong lúc đang tải lên');
    } finally {
        h2.modal.destroy();
        await store.close();
    }
});

// ============================================================================
// 6. STORAGE FAILURES, JSON BACKUP EXPORT/IMPORT & 1,500-CUE PERFORMANCE
// ============================================================================

test('H5-10: Storage denial, quota exhaustion, and transaction failure report truthful status while keeping editor & JSON backup functional', async () => {
    const cases = [
        { name: 'SecurityError', fault: { openError: { name: 'SecurityError', message: 'Denied' } }, expectedCode: 'STORAGE_UNAVAILABLE' },
        { name: 'QuotaExceededError', fault: { putError: { name: 'QuotaExceededError', message: 'Disk full' } }, expectedCode: 'QUOTA_EXCEEDED' },
        { name: 'AbortError', fault: { txError: { name: 'AbortError', message: 'Aborted' } }, expectedCode: 'TRANSACTION_ERROR' }
    ];

    for (const tc of cases) {
        const fakeIdb = createFakeIndexedDB(tc.fault);
        const store = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
        const h = createH5ModalHarness({ draftStore: store });
        try {
            await h.modal.openForSubtitle({ id: 'sub-err-' + tc.name, languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'a1' }, { mode: 'format' });
            h.byId.vttFmtCueLineBreakInput.value = 'Dữ liệu cần sao lưu khi lỗi bộ nhớ';
            h.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
            h.byId.vttFmtCueLineBreakInput.blur();
            const res = await h.modal.flushDraftAutosaveNow();
            assert.equal(res.ok, false);
            assert.equal(res.code, tc.expectedCode);
            assert.equal(h.byId.vttFmtDraftStatus.textContent, 'Không thể lưu bản nháp');

            // JSON backup MUST remain available!
            h.byId.vttFmtBackupExportBtn.click();
            assert.equal(h.downloads.length, 1, 'JSON backup must remain available on ' + tc.name);
        } finally {
            h.modal.destroy();
            await store.close();
        }
    }
});

test('H5-11: JSON backup export/import supports invalid pending inputs, rejects malformed/oversized/incompatible files, and requires confirmation on mismatch', async () => {
    const fakeIdb = createFakeIndexedDB();
    const store = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });

    const hSrc = createH5ModalHarness({ draftStore: store, titleId: 't1', entryId: 'e1' });
    let allowConfirm = false;
    const hDst = createH5ModalHarness({
        draftStore: store,
        titleId: 't2',
        entryId: 'e2',
        confirmFn: (msg) => {
            hDst.confirmCalls.push(msg);
            return allowConfirm;
        }
    });

    try {
        await hSrc.modal.openForSubtitle({ id: 'sub-1', languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'a1' }, { mode: 'format' });
        hSrc.byId.vttFmtCueLineBreakInput.value = 'Dòng một\n\nDòng hai lỗi';
        hSrc.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        hSrc.byId.vttFmtCueLineBreakInput.blur();
        hSrc.byId.vttFmtBackupExportBtn.click();
        assert.equal(hSrc.downloads.length, 1);
        const backupJson = await hSrc.downloads[0].blob.text();

        // Reject malformed, wrong-format, unsupported version, and oversized backups without harming open document
        await hDst.modal.openForSubtitle({ id: 'sub-2', languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'a2' }, { mode: 'format' });
        assert.equal(hDst.modal.handleBackupImportText('{not valid json', 'bad.json'), false);
        assert.equal(hDst.modal.handleBackupImportText(JSON.stringify({ format: 'wrong', schemaVersion: 1, draft: {} }), 'wrong.json'), false);
        assert.equal(hDst.modal.handleBackupImportText(JSON.stringify({ format: DraftStoreMod.BACKUP_FORMAT, schemaVersion: 99, draft: {} }), 'v99.json'), false);
        const oversizedCheck = DraftStoreMod.parseAndValidateBackupJson('x'.repeat(DraftStoreMod.MAX_DRAFT_PAYLOAD_BYTES + 10));
        assert.equal(oversizedCheck.ok, false);

        // Mismatched entry/track prompts explicit confirmation; cancelling preserves current document!
        allowConfirm = false;
        assert.equal(hDst.modal.handleBackupImportText(backupJson, 'backup.json'), false);
        assert.equal(hDst.confirmCalls.length, 1);
        assert.equal(hDst.byId.vttFmtCueLineBreakInput.value, 'Trần Bình An bước vào hẻm Nê Bình.');

        // Confirming restores snapshot AND invalid pending dialogue verbatim!
        allowConfirm = true;
        assert.equal(hDst.modal.handleBackupImportText(backupJson, 'backup.json'), true);
        assert.equal(hDst.byId.vttFmtCueLineBreakInput.value, 'Dòng một\n\nDòng hai lỗi');
        assert.equal(hDst.modal.getSession().hasInvalidTextDraft, true);
    } finally {
        hSrc.modal.destroy();
        hDst.modal.destroy();
        await store.close();
    }
});

test('H5-12: Representative 1,500-cue document has bounded debounced writes, bounded payload size, fast timings, and zero server POSTs', async () => {
    const lines = ['WEBVTT', ''];
    for (let i = 0; i < 1500; i++) {
        const startMs = i * 2000;
        const endMs = startMs + 1500;
        lines.push(EditingCore.formatTimestampMs(startMs) + ' --> ' + EditingCore.formatTimestampMs(endMs));
        lines.push('Câu thoại tiếng Việt số ' + (i + 1) + ' trong tập phim Kiếm Lai.');
        lines.push('');
    }
    const longVtt = lines.join('\n');

    const fakeIdb = createFakeIndexedDB();
    const store = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const h = createH5ModalHarness({
        draftStore: store,
        serverVtt: longVtt,
        autosaveDebounceMs: 40,
        autosaveMaxWaitMs: 200
    });
    const hRestore = createH5ModalHarness({ draftStore: store, serverVtt: longVtt });

    try {
        await h.modal.openForSubtitle({ id: 'sub-1500', languageCode: 'vi', displayLabel: 'Tập dài 1500 câu', subtitleMediaAssetId: 'asset-1500' }, { mode: 'format' });
        const putsBefore = fakeIdb.stats.puts;

        // Simulate 25 rapid consecutive keystrokes -> MUST coalesce into ONE debounced write!
        const tCaptureStart = performance.now();
        for (let k = 1; k <= 25; k++) {
            h.byId.vttFmtCueLineBreakInput.value = 'Đang gõ liên tục bước ' + k;
            h.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        }
        await sleep(90);
        await h.modal.waitForDraftQueue();
        const totalDebounceMs = performance.now() - tCaptureStart;

        const putsAfter = fakeIdb.stats.puts;
        assert.equal(putsAfter - putsBefore, 1, '25 rapid keystrokes must coalesce into 1 bounded storage write');
        assert.ok(h.modal.getSession().draft.lastPayloadBytes > 0);
        assert.ok(h.modal.getSession().draft.lastPayloadBytes < DraftStoreMod.MAX_DRAFT_PAYLOAD_BYTES);
        assert.equal(h.fetchCalls.filter((c) => c.method === 'POST').length, 0, 'Autosave must issue ZERO server POSTs');

        // Measure 1,500-cue restore timing
        const tRestoreStart = performance.now();
        await hRestore.modal.openForSubtitle({ id: 'sub-1500', languageCode: 'vi', displayLabel: 'Tập dài 1500 câu', subtitleMediaAssetId: 'asset-1500' }, { mode: 'format' });
        hRestore.byId.vttFmtDraftRestoreBtn.click();
        const restoreMs = performance.now() - tRestoreStart;

        assert.equal(hRestore.modal.getSession().studio.getState().cueCount, 1500);
        assert.equal(hRestore.byId.vttFmtCueLineBreakInput.value, 'Đang gõ liên tục bước 25');
        assert.ok(restoreMs < 2000, '1,500-cue recovery should complete quickly (was ' + restoreMs.toFixed(1) + 'ms)');
        assert.ok(totalDebounceMs < 2000);
    } finally {
        h.modal.destroy();
        hRestore.modal.destroy();
        await store.close();
    }
});

test('H5-13: Corrupted IndexedDB record never crashes or harms active document, can be discarded, and per-account retention stays bounded', async () => {
    const fakeIdb = createFakeIndexedDB();
    const store = DraftStoreMod.createDraftStore({
        indexedDB: fakeIdb,
        BroadcastChannel: null,
        maxDraftsPerAccount: 3
    });

    const corruptKey = DraftStoreMod.buildExistingDraftKey({
        accountId: 'acct-owner-1',
        titleId: 'title-1',
        entryId: 'entry-1',
        subtitleId: 'sub-corrupt'
    });
    fakeIdb.putRawCorruptedRow(DraftStoreMod.DB_NAME, DraftStoreMod.STORE_NAME, corruptKey, {
        schemaVersion: 999,
        draftKey: corruptKey,
        entryAccountScope: DraftStoreMod.buildEntryAccountScope('acct-owner-1', 'title-1', 'entry-1'),
        accountId: 'acct-owner-1',
        snapshot: { broken: true }
    });

    const h = createH5ModalHarness({ draftStore: store });
    try {
        await h.modal.openForSubtitle({ id: 'sub-corrupt', languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'a1' }, { mode: 'format' });
        assert.equal(h.modal.getSession().draft.recoveryMode, 'corrupted');
        assert.equal(h.modal.getSession().studio.getState().cues[0].originalPlainLines[0], 'Trần Bình An bước vào hẻm Nê Bình.');

        // Explicit discard cleans corrupted row
        h.byId.vttFmtDraftDiscardBtn.click();
        await h.modal.waitForDraftQueue();
        assert.equal(h.modal.getSession().draft.recoveryMode, 'none');
        assert.equal(fakeIdb.getRawRowCount(), 0);

        // Per-account retention pruning keeps at most maxDraftsPerAccount (3) drafts
        for (let i = 1; i <= 5; i++) {
            await h.modal.openForSubtitle({ id: 'sub-prune-' + i, languageCode: 'vi', displayLabel: 'VI ' + i, subtitleMediaAssetId: 'a' + i }, { mode: 'format' });
            h.byId.vttFmtCueLineBreakInput.value = 'Bản nháp giữ lại #' + i;
            h.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
            h.byId.vttFmtCueLineBreakInput.blur();
            const r = await h.modal.flushDraftAutosaveNow();
            assert.equal(r.ok, true);
            await sleep(5);
        }
        await sleep(25);
        assert.ok(fakeIdb.getRawRowCount() <= 3, 'Per-account retention must cap stored drafts at maxDraftsPerAccount (got ' + fakeIdb.getRawRowCount() + ')');
    } finally {
        h.modal.destroy();
        await store.close();
    }
});

test('H5-14: Playback timeupdate never triggers storage writes and autosave during transient slider drag does not pollute Undo history', async () => {
    const fakeIdb = createFakeIndexedDB();
    const store = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const h = createH5ModalHarness({ draftStore: store, autosaveDebounceMs: 20, autosaveMaxWaitMs: 60 });

    try {
        await h.modal.openForSubtitle({ id: 'sub-play', languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'a1' }, { mode: 'format' });
        const putsBefore = fakeIdb.stats.puts;

        // Fire 20 playback timeupdate events -> MUST cause ZERO storage writes!
        for (let t = 0; t < 20; t++) {
            h.byId.vttFmtPreviewVideo.currentTime = t * 0.5;
            h.byId.vttFmtPreviewVideo.dispatchEvent('timeupdate');
        }
        await sleep(80);
        await h.modal.waitForDraftQueue();
        assert.equal(fakeIdb.stats.puts, putsBefore, 'Playback timeupdate must NEVER write to local draft storage');

        // Start a transient font-size slider drag and trigger autosave mid-drag
        h.byId.vttFmtFontSize.value = '118';
        h.byId.vttFmtFontSize.dispatchEvent('input');
        h.byId.vttFmtFontSize.value = '126';
        h.byId.vttFmtFontSize.dispatchEvent('input');
        await h.modal.flushDraftAutosaveNow();

        // Autosave MUST NOT have committed the unfinished slider gesture into undoStack!
        assert.equal(h.modal.getSession().studio.getState().undoCount, 0, 'Autosave must not prematurely commit active slider gesture');

        // Releasing the slider commits exactly ONE undo entry
        h.byId.vttFmtFontSize.dispatchEvent('change');
        assert.equal(h.modal.getSession().studio.getState().undoCount, 1);
    } finally {
        h.modal.destroy();
        await store.close();
    }
});

// ============================================================================
// 7. CORRECTIVE01 REGRESSION TESTS (H5-B01 & H5-B02)
// ============================================================================

test('H5-B01-1 & H5-B01-3: PRIVATE accessMode and nonzero displayOrder survive autosave/restore and reach explicit server Save FormData', async () => {
    const fakeIdb = createFakeIndexedDB();
    const store = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });

    let capturedFormData = null;
    const h1 = createH5ModalHarness({ draftStore: store });
    const h2 = createH5ModalHarness({
        draftStore: store,
        fetchFn: async (url, init) => {
            if (url.endsWith('/preview-playback')) return { ok: true, status: 200, json: async () => ({ available: false }) };
            if (url.endsWith('/subtitles/upload')) {
                capturedFormData = init.body;
                return {
                    ok: true,
                    status: 201,
                    json: async () => ({
                        id: 'sub-private-17',
                        languageCode: 'vi',
                        displayLabel: 'Phụ đề nội bộ tập 1',
                        accessMode: 'PRIVATE',
                        isDefault: false,
                        displayOrder: 17,
                        publicationStatus: 'DRAFT',
                        subtitleMediaAssetId: 'asset-priv-1'
                    })
                };
            }
            return { ok: true, status: 200, json: async () => ({}) };
        }
    });

    try {
        await h1.modal.openForNewSubtitle({
            rawVtt: SAMPLE_VTT,
            filename: 'ep1-internal.vtt',
            languageCode: 'vi',
            displayLabel: 'Phụ đề nội bộ tập 1',
            accessMode: 'PRIVATE',
            isDefault: true, // PRIVATE/default-track invariant MUST clamp isDefault -> false
            displayOrder: 17
        });
        assert.equal(h1.modal.getSession().newDraftMeta.accessMode, 'PRIVATE');
        assert.equal(h1.modal.getSession().newDraftMeta.isDefault, false);
        assert.equal(h1.modal.getSession().newDraftMeta.displayOrder, 17);

        h1.byId.vttFmtCueLineBreakInput.value = 'Lời thoại bản dịch nội bộ PRIVATE';
        h1.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        h1.byId.vttFmtCueLineBreakInput.blur();
        const saveDraftRes = await h1.modal.flushDraftAutosaveNow();
        assert.equal(saveDraftRes.ok, true);

        // Open fresh create-mode modal (defaulting to PUBLIC, order 0) and restore the saved draft
        await h2.modal.openForNewSubtitle({
            rawVtt: '',
            filename: '',
            languageCode: 'vi',
            displayLabel: '',
            accessMode: 'PUBLIC',
            isDefault: false,
            displayOrder: 0
        });
        assert.equal(h2.modal.getSession().draft.recoveryMode, 'recovery');
        h2.byId.vttFmtDraftRestoreBtn.click();

        const restoredMeta = h2.modal.getSession().newDraftMeta;
        assert.equal(restoredMeta.accessMode, 'PRIVATE', 'Restored accessMode must remain PRIVATE');
        assert.equal(restoredMeta.displayOrder, 17, 'Restored displayOrder must remain 17');
        assert.equal(restoredMeta.isDefault, false, 'PRIVATE track must never become default');
        assert.equal(h2.byId.vttFmtNewAccessSelect.value, 'PRIVATE');
        assert.equal(h2.byId.vttFmtNewOrderInput.value, '17');
        assert.equal(h2.byId.vttFmtNewDefaultCheckbox.checked, false);
        assert.equal(h2.byId.vttFmtNewDefaultCheckbox.disabled, true);

        // Explicit server Save MUST transmit restored PRIVATE + displayOrder=17 + isDefault=false in FormData
        h2.byId.vttFmtSaveBtn.click();
        await sleep(30);
        await h2.modal.waitForDraftQueue();
        assert.ok(capturedFormData, 'Expected explicit upload FormData');
        assert.equal(capturedFormData.get('accessMode'), 'PRIVATE');
        assert.equal(capturedFormData.get('displayOrder'), '17');
        assert.equal(capturedFormData.get('isDefault'), 'false');
    } finally {
        h1.modal.destroy();
        h2.modal.destroy();
        await store.close();
    }
});

test('H5-B01-2: Create metadata (PRIVATE + displayOrder) survives JSON backup export and import', async () => {
    const fakeIdb = createFakeIndexedDB();
    const store = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });

    const hSrc = createH5ModalHarness({ draftStore: store });
    const hDst = createH5ModalHarness({ draftStore: store });

    try {
        await hSrc.modal.openForNewSubtitle({
            rawVtt: SAMPLE_VTT,
            filename: 'ep1-private.vtt',
            languageCode: 'vi',
            displayLabel: 'Bản dịch riêng tư',
            accessMode: 'PRIVATE',
            isDefault: false,
            displayOrder: 42
        });
        hSrc.byId.vttFmtBackupExportBtn.click();
        assert.equal(hSrc.downloads.length, 1);
        const backupJson = await hSrc.downloads[0].blob.text();
        const parsedEnv = JSON.parse(backupJson);
        assert.equal(parsedEnv.draft.createMeta.accessMode, 'PRIVATE');
        assert.equal(parsedEnv.draft.createMeta.displayOrder, 42);

        await hDst.modal.openForNewSubtitle({
            rawVtt: '',
            filename: '',
            languageCode: 'vi',
            displayLabel: '',
            accessMode: 'PUBLIC',
            isDefault: true,
            displayOrder: 0
        });
        assert.equal(hDst.modal.handleBackupImportText(backupJson, 'private-backup.json'), true);
        assert.equal(hDst.modal.getSession().newDraftMeta.accessMode, 'PRIVATE');
        assert.equal(hDst.modal.getSession().newDraftMeta.displayOrder, 42);
        assert.equal(hDst.modal.getSession().newDraftMeta.isDefault, false);
        assert.equal(hDst.byId.vttFmtNewAccessSelect.value, 'PRIVATE');
        assert.equal(hDst.byId.vttFmtNewOrderInput.value, '42');
    } finally {
        hSrc.modal.destroy();
        hDst.modal.destroy();
        await store.close();
    }
});

test('H5-B01-4: Legacy create drafts missing accessMode/displayOrder never silently infer PUBLIC, and invalid createMeta values are rejected', async () => {
    const fakeIdb = createFakeIndexedDB();
    const store = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const parsed = FormatterCore.parseWebVtt(SAMPLE_VTT);
    const studio = EditingCore.createStudioDocumentController(parsed);
    const snap = studio.captureSnapshot();

    const baseLegacyDraft = {
        schemaVersion: 1,
        draftKey: DraftStoreMod.buildCreateDraftKey({ accountId: 'acct-owner-1', titleId: 'title-1', entryId: 'entry-1', localDraftId: 'ld_legacy_1' }),
        entryAccountScope: DraftStoreMod.buildEntryAccountScope('acct-owner-1', 'title-1', 'entry-1'),
        accountId: 'acct-owner-1',
        titleId: 'title-1',
        entryId: 'entry-1',
        mode: 'create',
        subtitleId: null,
        localDraftId: 'ld_legacy_1',
        language: 'vi',
        displayLabel: 'Bản nháp cũ',
        draftRevision: 1,
        savedAt: Date.now(),
        writerTabId: 'tab_legacy',
        sourceContext: {
            sourceMediaAssetId: null,
            sourceUpdatedAt: null,
            sourceContentHash: DraftStoreMod.computeContentFingerprint(SAMPLE_VTT),
            sourceFilename: 'legacy.vtt',
            originalRawVtt: SAMPLE_VTT
        },
        createMeta: {
            language: 'vi',
            label: 'Bản nháp cũ',
            isDefault: true,
            filename: 'legacy.vtt'
            // Intentionally omitting accessMode and displayOrder (older H5 payload)
        },
        snapshot: snap,
        pendingInputs: null
    };

    // 1. Validation accepts legacy payload without silently inferring PUBLIC!
    const legacyCheck = DraftStoreMod.validateDraftRecord(baseLegacyDraft, { forBackup: false });
    assert.equal(legacyCheck.valid, true, legacyCheck.error);
    assert.equal(legacyCheck.record.createMeta.accessMode, null, 'Missing accessMode must stay null (unknown), NEVER silently inferred as PUBLIC');
    assert.equal(legacyCheck.record.createMeta.isDefault, false, 'Unknown accessMode must not claim isDefault=true');
    assert.equal(legacyCheck.record.createMeta.displayOrder, null);

    // 2. Invalid accessMode and out-of-range / non-integer displayOrder are rejected
    const badAccess = structuredClone(baseLegacyDraft);
    badAccess.createMeta.accessMode = 'UNLISTED';
    assert.equal(DraftStoreMod.validateDraftRecord(badAccess, { forBackup: false }).valid, false);

    const badOrderNeg = structuredClone(baseLegacyDraft);
    badOrderNeg.createMeta.accessMode = 'PRIVATE';
    badOrderNeg.createMeta.displayOrder = -1;
    assert.equal(DraftStoreMod.validateDraftRecord(badOrderNeg, { forBackup: false }).valid, false);

    const badOrderHuge = structuredClone(baseLegacyDraft);
    badOrderHuge.createMeta.accessMode = 'PUBLIC';
    badOrderHuge.createMeta.displayOrder = 1000;
    assert.equal(DraftStoreMod.validateDraftRecord(badOrderHuge, { forBackup: false }).valid, false);

    const badOrderFloat = structuredClone(baseLegacyDraft);
    badOrderFloat.createMeta.accessMode = 'PUBLIC';
    badOrderFloat.createMeta.displayOrder = 2.5;
    assert.equal(DraftStoreMod.validateDraftRecord(badOrderFloat, { forBackup: false }).valid, false);

    // 3. Restoring legacy draft with unknown accessMode fails closed to PRIVATE (never PUBLIC) and preserves owner's displayOrder
    const putLegacy = await store.saveDraftAtomic(baseLegacyDraft, { expectedRevision: 0, allowTakeover: true });
    assert.equal(putLegacy.ok, true);

    const h = createH5ModalHarness({ draftStore: store });
    try {
        await h.modal.openForNewSubtitle({
            rawVtt: '',
            filename: '',
            languageCode: 'vi',
            displayLabel: '',
            accessMode: 'PUBLIC',
            isDefault: true,
            displayOrder: 9
        });
        h.byId.vttFmtDraftRestoreBtn.click();
        assert.equal(h.modal.getSession().newDraftMeta.accessMode, 'PRIVATE', 'Unknown original accessMode must fail closed to PRIVATE, never PUBLIC');
        assert.equal(h.modal.getSession().newDraftMeta.isDefault, false);
        assert.equal(h.modal.getSession().newDraftMeta.displayOrder, 9, 'Missing displayOrder in legacy draft preserves owner current displayOrder');
        assert.match(h.byId.vttFmtAlert.textContent, /PRIVATE|Riêng tư/i);
    } finally {
        h.modal.destroy();
        await store.close();
    }
});

test('H5-B02-1: Tab A revision 2 survives Tab B clicking Discard on previously observed revision 1 (BroadcastChannel disabled)', async () => {
    const fakeIdb = createFakeIndexedDB();
    const store = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const sub = { id: 'sub-stale-discard', languageCode: 'vi', displayLabel: 'VI', subtitleMediaAssetId: 'asset-1' };

    const tabA = createH5ModalHarness({ draftStore: store });
    const tabB = createH5ModalHarness({ draftStore: store });

    try {
        // 1. Tab A saves revision 1
        await tabA.modal.openForSubtitle(sub, { mode: 'format' });
        tabA.byId.vttFmtCueLineBreakInput.value = 'Tab A bản nháp phiên bản 1';
        tabA.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        tabA.byId.vttFmtCueLineBreakInput.blur();
        const r1 = await tabA.modal.flushDraftAutosaveNow();
        assert.equal(r1.ok, true);
        assert.equal(r1.draftRevision, 1);

        // 2. Tab B opens and discovers revision 1
        await tabB.modal.openForSubtitle(sub, { mode: 'format' });
        assert.equal(tabB.modal.getSession().draft.recoveryMode, 'recovery');
        assert.equal(tabB.modal.getSession().draft.pendingRecoveryList[0].draftRevision, 1);

        // 3. Tab A saves revision 2 with newer dialogue (BroadcastChannel is disabled!)
        tabA.byId.vttFmtCueLineBreakInput.value = 'Tab A bản nháp phiên bản 2 mới nhất';
        tabA.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        tabA.byId.vttFmtCueLineBreakInput.blur();
        const r2 = await tabA.modal.flushDraftAutosaveNow();
        assert.equal(r2.ok, true);
        assert.equal(r2.draftRevision, 2);

        // 4. Tab B clicks Discard on the previously observed revision 1
        tabB.byId.vttFmtDraftDiscardBtn.click();
        await tabB.modal.waitForDraftQueue();

        // 5. Revision 2 MUST SURVIVE in IndexedDB, and Tab B MUST show truthful conflict feedback (NOT "Đã xóa")!
        const check = await store.getDraft(r1.draftKey);
        assert.equal(check.found, true, 'Tab A revision 2 MUST survive stale Discard from Tab B');
        assert.equal(check.record.draftRevision, 2);
        assert.equal(check.record.snapshot.cues[0].originalPlainLines[0], 'Tab A bản nháp phiên bản 2 mới nhất');
        assert.equal(tabB.modal.getSession().draft.recoveryMode, 'concurrent-conflict');
        assert.doesNotMatch(tabB.byId.vttFmtAlert.textContent, /Đã xóa bản nháp cục bộ khỏi trình duyệt/);
    } finally {
        tabA.modal.destroy();
        tabB.modal.destroy();
        await store.close();
    }
});

test('H5-B02-2 & H5-B02-3: Intended-revision discard succeeds, storage deletion failure reports truthful error, and stale delete callbacks are fenced', async () => {
    const fakeIdb = createFakeIndexedDB();
    const store = DraftStoreMod.createDraftStore({ indexedDB: fakeIdb, BroadcastChannel: null });
    const sub1 = { id: 'sub-discard-ok', languageCode: 'vi', displayLabel: 'VI 1', subtitleMediaAssetId: 'a1' };
    const sub2 = { id: 'sub-discard-fail', languageCode: 'vi', displayLabel: 'VI 2', subtitleMediaAssetId: 'a2' };

    const h1 = createH5ModalHarness({ draftStore: store });
    const h2 = createH5ModalHarness({ draftStore: store });

    try {
        // 1. Intended revision discard succeeds cleanly
        await h1.modal.openForSubtitle(sub1, { mode: 'format' });
        h1.byId.vttFmtCueLineBreakInput.value = 'Bản nháp sẽ xóa đúng phiên bản';
        h1.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        h1.byId.vttFmtCueLineBreakInput.blur();
        const saved1 = await h1.modal.flushDraftAutosaveNow();
        assert.equal(saved1.draftRevision, 1);

        await h2.modal.openForSubtitle(sub1, { mode: 'format' });
        assert.equal(h2.modal.getSession().draft.recoveryMode, 'recovery');
        h2.byId.vttFmtDraftDiscardBtn.click();
        await h2.modal.waitForDraftQueue();
        assert.equal((await store.getDraft(saved1.draftKey)).found, false);
        assert.equal(h2.modal.getSession().draft.recoveryMode, 'none');
        assert.match(h2.byId.vttFmtAlert.textContent, /Đã xóa bản nháp/);

        // 2. Storage deletion failure reports truthful error and does NOT claim deletion succeeded
        await h1.modal.openForSubtitle(sub2, { mode: 'format' });
        h1.byId.vttFmtCueLineBreakInput.value = 'Bản nháp khi xóa gặp lỗi bộ nhớ';
        h1.byId.vttFmtCueLineBreakInput.dispatchEvent('input');
        h1.byId.vttFmtCueLineBreakInput.blur();
        const saved2 = await h1.modal.flushDraftAutosaveNow();
        assert.equal(saved2.ok, true);

        await h2.modal.openForSubtitle(sub2, { mode: 'format' });
        assert.equal(h2.modal.getSession().draft.recoveryMode, 'recovery');
        fakeIdb.faults.txError = { name: 'AbortError', message: 'Simulated delete failure' };
        h2.byId.vttFmtDraftDiscardBtn.click();
        await h2.modal.waitForDraftQueue();
        fakeIdb.faults.txError = null;

        assert.equal((await store.getDraft(saved2.draftKey)).found, true, 'Draft still exists after failed delete');
        assert.equal(h2.modal.getSession().draft.status, 'error');
        assert.doesNotMatch(h2.byId.vttFmtAlert.textContent, /Đã xóa bản nháp/);

        // 3. Stale delete callback after closing/switching modal does NOT mutate active modal state
        fakeIdb.faults.getDelayMs = 25;
        h2.byId.vttFmtDraftDiscardBtn.click();
        await h2.modal.openForSubtitle(sub1, { mode: 'format' });
        await sleep(50);
        await h2.modal.waitForDraftQueue();
        fakeIdb.faults.getDelayMs = 0;
        assert.equal(h2.modal.getSession().subtitle.id, 'sub-discard-ok');
        assert.doesNotMatch(h2.byId.vttFmtAlert.textContent, /Đã xóa bản nháp/);
    } finally {
        h1.modal.destroy();
        h2.modal.destroy();
        await store.close();
    }
});
