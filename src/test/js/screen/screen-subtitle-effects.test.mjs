import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const Core = require('../../../main/resources/static/js/screen/screen-webvtt-formatter-core.js');
const EditingCore = require('../../../main/resources/static/js/screen/screen-webvtt-editing-core.js');
const DraftStore = require('../../../main/resources/static/js/screen/screen-webvtt-draft-store.js');
const PresetStore = require('../../../main/resources/static/js/screen/screen-webvtt-preset-store.js');
const LayerRenderer = require('../../../main/resources/static/js/screen/screen-subtitle-layer-renderer.js');
const PublicSubtitles = require('../../../main/resources/static/js/screen/screen-public-subtitles.js');
const AdminFormatter = require('../../../main/resources/static/js/screen/screen-admin-subtitle-formatter.js');

// =========================================================================
// Lightweight Deterministic DOM, IndexedDB, Video & Animation Harness
// =========================================================================

function createFakeClassList() {
    const set = new Set();
    return {
        add: (...cls) => cls.forEach((c) => c && set.add(c)),
        remove: (...cls) => cls.forEach((c) => set.delete(c)),
        toggle: (c, force) => {
            if (force === undefined) {
                if (set.has(c)) { set.delete(c); return false; }
                set.add(c); return true;
            }
            if (force) set.add(c); else set.delete(c);
            return Boolean(force);
        },
        contains: (c) => set.has(c),
        toArray: () => Array.from(set)
    };
}

function createFakeElement(tagName, ownerDoc, id = '') {
    const attrs = new Map();
    const listeners = new Map();
    const children = [];
    const el = {
        tagName: String(tagName || 'DIV').toUpperCase(),
        nodeType: 1,
        ownerDocument: ownerDoc,
        id,
        value: '',
        checked: false,
        indeterminate: false,
        disabled: false,
        hidden: false,
        placeholder: '',
        title: '',
        className: '',
        style: {},
        classList: createFakeClassList(),
        children,
        parentNode: null,
        get textContent() {
            if (children.length === 0) return this._text || '';
            return children.map((c) => c.textContent || '').join('');
        },
        set textContent(v) {
            children.length = 0;
            this._text = String(v == null ? '' : v);
        },
        appendChild(child) {
            if (!child) return child;
            if (child.nodeType === 11) {
                const list = child.children.slice();
                child.children.length = 0;
                for (const c of list) this.appendChild(c);
                return child;
            }
            if (child.parentNode && child.parentNode !== this && typeof child.parentNode.removeChild === 'function') {
                child.parentNode.removeChild(child);
            }
            child.parentNode = this;
            children.push(child);
            return child;
        },
        insertBefore(child, ref) {
            if (!ref) return this.appendChild(child);
            const idx = children.indexOf(ref);
            if (idx < 0) return this.appendChild(child);
            child.parentNode = this;
            children.splice(idx, 0, child);
            return child;
        },
        removeChild(child) {
            const idx = children.indexOf(child);
            if (idx >= 0) {
                children.splice(idx, 1);
                child.parentNode = null;
            }
            return child;
        },
        replaceChildren(...nodes) {
            for (const c of children) c.parentNode = null;
            children.length = 0;
            this._text = '';
            for (const n of nodes) this.appendChild(n);
        },
        setAttribute(k, v) {
            attrs.set(k, String(v));
            if (k === 'id') this.id = String(v);
        },
        getAttribute(k) {
            return attrs.has(k) ? attrs.get(k) : null;
        },
        hasAttribute(k) {
            return attrs.has(k);
        },
        removeAttribute(k) {
            attrs.delete(k);
        },
        addEventListener(type, fn) {
            if (!listeners.has(type)) listeners.set(type, new Set());
            listeners.get(type).add(fn);
        },
        removeEventListener(type, fn) {
            const s = listeners.get(type);
            if (s) s.delete(fn);
        },
        dispatchEvent(ev) {
            const evt = Object.assign({ target: el, currentTarget: el, preventDefault() {}, stopPropagation() {} }, ev);
            const s = listeners.get(evt.type);
            if (s) {
                for (const fn of Array.from(s)) fn(evt);
            }
            return true;
        },
        listenerCount(type) {
            if (type) return listeners.has(type) ? listeners.get(type).size : 0;
            let total = 0;
            for (const s of listeners.values()) total += s.size;
            return total;
        },
        querySelectorAll(sel) {
            const out = [];
            const walk = (node) => {
                for (const c of node.children || []) {
                    if (c.nodeType !== 1) continue;
                    let matched = false;
                    if (sel.startsWith('.')) {
                        const cls = sel.slice(1);
                        matched = c.classList.contains(cls) || String(c.className || '').split(/\s+/).includes(cls);
                    } else if (sel.startsWith('[')) {
                        const m = /^\[([^=\]]+)(?:="([^"]*)")?\]$/.exec(sel);
                        if (m) {
                            const val = c.getAttribute(m[1]);
                            matched = m[2] !== undefined ? val === m[2] : val !== null;
                        }
                    } else {
                        matched = c.tagName === sel.toUpperCase();
                    }
                    if (matched) out.push(c);
                    walk(c);
                }
            };
            walk(this);
            return out;
        },
        querySelector(sel) {
            return this.querySelectorAll(sel)[0] || null;
        },
        focus() {
            ownerDoc.activeElement = el;
        },
        getBoundingClientRect() {
            return { left: 0, top: 0, width: 960, height: 540, right: 960, bottom: 540 };
        }
    };
    return el;
}

function createFakeDocAndWin(opts = {}) {
    const byId = new Map();
    const docListeners = new Map();
    const rafQueue = new Map();
    let rafSeq = 0;
    const mqlListeners = new Set();
    let reducedMotionMatches = Boolean(opts.reducedMotion);

    const doc = {
        hidden: false,
        activeElement: null,
        body: null,
        head: null,
        createElement(tag) {
            return createFakeElement(tag, doc);
        },
        createTextNode(text) {
            return { nodeType: 3, textContent: String(text == null ? '' : text), parentNode: null };
        },
        createDocumentFragment() {
            const frag = {
                nodeType: 11,
                children: [],
                appendChild(c) {
                    if (c) { c.parentNode = frag; frag.children.push(c); }
                    return c;
                }
            };
            return frag;
        },
        getElementById(id) {
            return byId.get(id) || null;
        },
        registerElement(id, tag = 'div') {
            const el = createFakeElement(tag, doc, id);
            byId.set(id, el);
            return el;
        },
        addEventListener(type, fn) {
            if (!docListeners.has(type)) docListeners.set(type, new Set());
            docListeners.get(type).add(fn);
        },
        removeEventListener(type, fn) {
            const s = docListeners.get(type);
            if (s) s.delete(fn);
        },
        dispatchEvent(ev) {
            const s = docListeners.get(ev.type);
            if (s) for (const fn of Array.from(s)) fn(ev);
        },
        listenerCount(type) {
            if (type) return docListeners.has(type) ? docListeners.get(type).size : 0;
            let total = 0;
            for (const s of docListeners.values()) total += s.size;
            return total;
        }
    };
    doc.body = createFakeElement('body', doc);
    doc.head = createFakeElement('head', doc);

    const mql = {
        get matches() { return reducedMotionMatches; },
        addEventListener(type, fn) { if (type === 'change') mqlListeners.add(fn); },
        removeEventListener(type, fn) { if (type === 'change') mqlListeners.delete(fn); },
        triggerChange(next) {
            reducedMotionMatches = Boolean(next);
            for (const fn of Array.from(mqlListeners)) fn({ matches: reducedMotionMatches });
        },
        listenerCount: () => mqlListeners.size
    };

    const win = {
        document: doc,
        confirm: () => true,
        prompt: () => null,
        addEventListener() {},
        removeEventListener() {},
        matchMedia(query) {
            if (String(query).includes('prefers-reduced-motion')) return mql;
            return { matches: false, addEventListener() {}, removeEventListener() {} };
        },
        requestAnimationFrame(cb) {
            const id = ++rafSeq;
            rafQueue.set(id, cb);
            return id;
        },
        cancelAnimationFrame(id) {
            rafQueue.delete(id);
        },
        flushRaf(timestamp = 16) {
            const entries = Array.from(rafQueue.entries());
            rafQueue.clear();
            for (const [, cb] of entries) cb(timestamp);
            return entries.length;
        },
        pendingRafCount: () => rafQueue.size,
        mql
    };
    doc.defaultView = win;
    return { doc, win };
}

function createFakeVideo(doc, opts = {}) {
    const video = createFakeElement('video', doc, 'testVideo');
    video.currentTime = opts.currentTime || 0;
    video.paused = opts.paused !== false;
    video.ended = false;
    video.playbackRate = opts.playbackRate || 1;
    video.videoWidth = 1280;
    video.videoHeight = 720;
    video.readyState = 4;
    video.duration = 120;

    const rvfcQueue = new Map();
    let rvfcSeq = 0;
    if (opts.supportRvfc !== false) {
        video.requestVideoFrameCallback = (cb) => {
            const id = ++rvfcSeq;
            rvfcQueue.set(id, cb);
            return id;
        };
        video.cancelVideoFrameCallback = (id) => {
            rvfcQueue.delete(id);
        };
    }
    video.flushRvfc = (mediaTimeSec) => {
        if (typeof mediaTimeSec === 'number') video.currentTime = mediaTimeSec;
        const entries = Array.from(rvfcQueue.entries());
        rvfcQueue.clear();
        for (const [, cb] of entries) cb(performance.now(), { mediaTime: video.currentTime });
        return entries.length;
    };
    video.pendingRvfcCount = () => rvfcQueue.size;

    const ttListeners = new Map();
    const ttList = [];
    ttList.addEventListener = (type, fn) => {
        if (!ttListeners.has(type)) ttListeners.set(type, new Set());
        ttListeners.get(type).add(fn);
    };
    ttList.removeEventListener = (type, fn) => {
        const s = ttListeners.get(type);
        if (s) s.delete(fn);
    };
    ttList.dispatchEvent = (ev) => {
        const s = ttListeners.get(ev.type);
        if (s) for (const fn of Array.from(s)) fn(ev);
    };
    video.textTracks = ttList;
    return video;
}

function createFakeIndexedDB() {
    const dbs = new Map();
    return {
        open(dbName) {
            const req = { result: null, error: null, onupgradeneeded: null, onsuccess: null, onerror: null, onblocked: null };
            queueMicrotask(() => {
                let dbData = dbs.get(dbName);
                const isNew = !dbData;
                if (!dbData) {
                    dbData = { stores: new Map() };
                    dbs.set(dbName, dbData);
                }
                const db = {
                    objectStoreNames: { contains: (name) => dbData.stores.has(name) },
                    createObjectStore(name, opts = {}) {
                        const s = { keyPath: opts.keyPath, rows: new Map(), indexes: new Map() };
                        dbData.stores.set(name, s);
                        return {
                            indexNames: { contains: (idxName) => s.indexes.has(idxName) },
                            createIndex(idxName, field) { s.indexes.set(idxName, field); }
                        };
                    },
                    transaction(storeName) {
                        const s = dbData.stores.get(storeName);
                        const tx = {
                            oncomplete: null,
                            onerror: null,
                            onabort: null,
                            aborted: false,
                            abort() {
                                this.aborted = true;
                                queueMicrotask(() => { if (this.onabort) this.onabort(); });
                            },
                            objectStore() {
                                return {
                                    get(key) {
                                        const r = { result: undefined, onsuccess: null, onerror: null };
                                        queueMicrotask(() => {
                                            r.result = s.rows.has(key) ? JSON.parse(JSON.stringify(s.rows.get(key))) : undefined;
                                            if (r.onsuccess) r.onsuccess();
                                        });
                                        return r;
                                    },
                                    put(val) {
                                        const copy = JSON.parse(JSON.stringify(val));
                                        s.rows.set(copy[s.keyPath], copy);
                                        const r = { result: copy[s.keyPath], onsuccess: null, onerror: null };
                                        queueMicrotask(() => { if (r.onsuccess) r.onsuccess(); });
                                        return r;
                                    },
                                    delete(key) {
                                        s.rows.delete(key);
                                        const r = { result: undefined, onsuccess: null, onerror: null };
                                        queueMicrotask(() => { if (r.onsuccess) r.onsuccess(); });
                                        return r;
                                    },
                                    index(idxName) {
                                        const field = s.indexes.get(idxName);
                                        return {
                                            getAll(matchVal) {
                                                const r = { result: [], onsuccess: null, onerror: null };
                                                queueMicrotask(() => {
                                                    const list = [];
                                                    for (const row of s.rows.values()) {
                                                        if (matchVal === undefined || row[field] === matchVal) {
                                                            list.push(JSON.parse(JSON.stringify(row)));
                                                        }
                                                    }
                                                    r.result = list;
                                                    if (r.onsuccess) r.onsuccess();
                                                });
                                                return r;
                                            }
                                        };
                                    }
                                };
                            }
                        };
                        setTimeout(() => {
                            if (!tx.aborted && tx.oncomplete) tx.oncomplete();
                        }, 2);
                        return tx;
                    },
                    close() {}
                };
                req.result = db;
                if (isNew && req.onupgradeneeded) {
                    req.onupgradeneeded({ target: { result: db, transaction: { objectStore: () => ({ indexNames: { contains: () => true }, createIndex() {} }) } } });
                }
                if (req.onsuccess) req.onsuccess();
            });
            return req;
        }
    };
}

// =========================================================================
// H7C1-01: Pure Effect Model & Exact Media-Time Opacity Boundary Evaluator
// =========================================================================

test('H7C1-01: pure media-time opacity evaluator covers all 4 modes, exact boundaries, short-cue normalization, zero/invalid safety, and reduced motion', () => {
    // 1. Canonical mode derivation from durations only
    assert.equal(Core.deriveEffectMode(0, 0), 'none');
    assert.equal(Core.deriveEffectMode(300, 0), 'fade-in');
    assert.equal(Core.deriveEffectMode(0, 450), 'fade-out');
    assert.equal(Core.deriveEffectMode(300, 300), 'fade-in-out');

    // 2. Legacy no-effect: opacity 1 inside [startMs, endMs], 0 outside
    assert.equal(LayerRenderer.computeCueEffectOpacity(999, 1000, 5000, 0, 0).active, false);
    assert.equal(LayerRenderer.computeCueEffectOpacity(999, 1000, 5000, 0, 0).opacity, 0);
    assert.equal(LayerRenderer.computeCueEffectOpacity(1000, 1000, 5000, 0, 0).opacity, 1);
    assert.equal(LayerRenderer.computeCueEffectOpacity(3000, 1000, 5000, 0, 0).phase, 'static');
    assert.equal(LayerRenderer.computeCueEffectOpacity(5000, 1000, 5000, 0, 0).opacity, 1);
    assert.equal(LayerRenderer.computeCueEffectOpacity(5001, 1000, 5000, 0, 0).active, false);

    // 3. Exact 4-second cue with 600ms Fade In + 600ms Fade Out
    const eStart = LayerRenderer.computeCueEffectOpacity(1000, 1000, 5000, 600, 600);
    assert.equal(eStart.opacity, 0);
    assert.equal(eStart.phase, 'fade-in');
    assert.equal(eStart.inTransition, true);

    const eMidIn = LayerRenderer.computeCueEffectOpacity(1300, 1000, 5000, 600, 600);
    assert.ok(Math.abs(eMidIn.opacity - 0.5) < 1e-9, `Expected 0.5, got ${eMidIn.opacity}`);
    assert.equal(eMidIn.phase, 'fade-in');
    assert.equal(eMidIn.nextTransitionMs, 1600);

    const eSteady = LayerRenderer.computeCueEffectOpacity(1600, 1000, 5000, 600, 600);
    assert.equal(eSteady.opacity, 1);
    assert.equal(eSteady.phase, 'steady');
    assert.equal(eSteady.inTransition, false);
    assert.equal(eSteady.nextTransitionMs, 4400);

    const eMidOut = LayerRenderer.computeCueEffectOpacity(4700, 1000, 5000, 600, 600);
    assert.ok(Math.abs(eMidOut.opacity - 0.5) < 1e-9, `Expected 0.5, got ${eMidOut.opacity}`);
    assert.equal(eMidOut.phase, 'fade-out');
    assert.equal(eMidOut.inTransition, true);

    const eEnd = LayerRenderer.computeCueEffectOpacity(5000, 1000, 5000, 600, 600);
    assert.equal(eEnd.opacity, 0);
    assert.equal(eEnd.phase, 'fade-out');
    assert.equal(eEnd.inTransition, false);

    // 4. Short-cue proportional scaling: 500ms cue with 400ms Fade In + 400ms Fade Out -> 250ms each!
    const shortMidIn = LayerRenderer.computeCueEffectOpacity(1125, 1000, 1500, 400, 400);
    assert.equal(shortMidIn.effectiveFadeInMs, 250);
    assert.equal(shortMidIn.effectiveFadeOutMs, 250);
    assert.ok(Math.abs(shortMidIn.opacity - 0.5) < 1e-9);

    const shortPeak = LayerRenderer.computeCueEffectOpacity(1250, 1000, 1500, 400, 400);
    assert.ok(Math.abs(shortPeak.opacity - 1.0) < 1e-9);

    const shortMidOut = LayerRenderer.computeCueEffectOpacity(1375, 1000, 1500, 400, 400);
    assert.ok(Math.abs(shortMidOut.opacity - 0.5) < 1e-9);

    // Asymmetric short cue: 600ms cue with 900ms in + 300ms out -> 450ms in, 150ms out
    const asym = LayerRenderer.computeCueEffectOpacity(1225, 1000, 1600, 900, 300);
    assert.equal(asym.effectiveFadeInMs, 450);
    assert.equal(asym.effectiveFadeOutMs, 150);
    assert.ok(Math.abs(asym.opacity - 0.5) < 1e-9);

    // 5. Fade-in only & fade-out only (zero-duration edge never produces NaN)
    const inOnlyEnd = LayerRenderer.computeCueEffectOpacity(5000, 1000, 5000, 500, 0);
    assert.equal(inOnlyEnd.opacity, 1);
    assert.equal(inOnlyEnd.phase, 'steady');
    assert.equal(inOnlyEnd.nextTransitionMs, null);

    const outOnlyStart = LayerRenderer.computeCueEffectOpacity(1000, 1000, 5000, 0, 500);
    assert.equal(outOnlyStart.opacity, 1);
    assert.equal(outOnlyStart.phase, 'steady');
    assert.equal(outOnlyStart.nextTransitionMs, 4500);

    // 6. Invalid/non-finite/negative/out-of-range inputs never return NaN or out-of-bounds
    const badInputs = LayerRenderer.computeCueEffectOpacity(2000, 1000, 5000, -500, NaN);
    assert.equal(badInputs.opacity, 1);
    assert.equal(Number.isNaN(badInputs.opacity), false);

    const badTime = LayerRenderer.computeCueEffectOpacity(NaN, 1000, 5000, 300, 300);
    assert.equal(badTime.active, false);
    assert.equal(badTime.opacity, 0);

    // 7. Reduced motion returns static opacity 1 without mutating authored config
    const rm = LayerRenderer.computeCueEffectOpacity({
        timeMs: 1100, startMs: 1000, endMs: 5000, fadeInMs: 600, fadeOutMs: 600, reducedMotion: true
    });
    assert.equal(rm.opacity, 1);
    assert.equal(rm.phase, 'static');
    assert.equal(rm.inTransition, false);
});

// =========================================================================
// H7C1-02: WebVTT NOTE kiemlai-effects-v1 Serialization, Round-Trip & Safety
// =========================================================================

test('H7C1-02: WebVTT NOTE kiemlai-effects-v1 round-trips cleanly across add/delete/reorder, duplicate/missing cue IDs, unrelated blocks, and malformed/unsupported metadata', () => {
    const legacyVtt = [
        'WEBVTT',
        '',
        'NOTE Translator note: keep verbatim',
        '',
        'dup-id',
        '00:00:01.000 --> 00:00:05.000 line:24%,start position:18%,line-left align:start size:32%',
        'Trần',
        'Bình',
        'An',
        '',
        'dup-id',
        '00:00:02.000 --> 00:00:06.000',
        'Thiếu niên tiểu trấn',
        '',
        '00:00:07.000 --> 00:00:10.000',
        'Kiếm khí dài ba vạn dặm.',
        ''
    ].join('\n');

    // Legacy without effects emits NO effects NOTE and NO layer intent NOTE
    const parsedLegacy = Core.parseWebVtt(legacyVtt);
    const legacySerialized = Core.serializeWebVtt(parsedLegacy, Core.deriveInitialFormattingState(parsedLegacy)).vttText;
    assert.equal(legacySerialized.includes('NOTE kiemlai-effects-v1'), false);
    assert.equal(legacySerialized.includes('NOTE kiemlai-independent-layers-v1'), false);

    // Effect-only track: track fade 300/300, cue 0 explicit fade-in 600/0, cue 1 explicit None 0/0, cue 2 inherits track
    const studio = EditingCore.createStudioDocumentController(parsedLegacy);
    const [k0, k1, k2] = studio.getState().cues.map((c) => c.cueKey);
    assert.equal(studio.updateEffectFields('track', null, { fadeInMs: 300, fadeOutMs: 300 }).ok, true);
    assert.equal(studio.updateEffectFields('cue', k0, { fadeInMs: 600, fadeOutMs: 0 }).ok, true);
    assert.equal(studio.updateEffectFields('cue', k1, { fadeInMs: 0, fadeOutMs: 0 }).ok, true);

    const exported1 = studio.serialize().vttText;
    assert.equal(exported1.includes('NOTE kiemlai-independent-layers-v1'), true);
    assert.equal(exported1.includes('NOTE kiemlai-effects-v1'), true);
    assert.equal(exported1.includes('NOTE Translator note: keep verbatim'), true);
    assert.equal(exported1.includes('\nSTYLE\n'), false, 'Effect-only track must not fabricate a STYLE block');

    // Conservative Public Watch eligibility accepts effect-only authored tracks
    const reparsed1 = Core.parseWebVtt(exported1);
    const elig1 = LayerRenderer.evaluateTrackLayerEligibility(reparsed1, { policy: 'conservative' });
    assert.equal(elig1.eligible, true);
    assert.equal(elig1.hasManagedEffects, true);

    // Re-imported studio preserves exact inheritance and overrides
    const studio2 = EditingCore.createStudioDocumentController(reparsed1);
    const [rk0, rk1, rk2] = studio2.getState().cues.map((c) => c.cueKey);
    assert.deepEqual(studio2.getEffectiveCueEffect(rk0), { fadeInMs: 600, fadeOutMs: 0, mode: 'fade-in', hasOverride: true });
    assert.deepEqual(studio2.getEffectiveCueEffect(rk1), { fadeInMs: 0, fadeOutMs: 0, mode: 'none', hasOverride: true });
    assert.deepEqual(studio2.getEffectiveCueEffect(rk2), { fadeInMs: 300, fadeOutMs: 300, mode: 'fade-in-out', hasOverride: false });

    // Reorder by changing cue 2 start time earlier than cue 0 + insert new cue + delete cue 1
    assert.equal(studio2.editCueTiming(rk2, '00:00:00.200', '00:00:00.900').ok, true);
    const added = studio2.addCueAtTime(12.0, { text: 'Câu mới cuối cùng' });
    assert.equal(added.ok, true);
    assert.equal(studio2.updateEffectFields('cue', added.cueKey, { fadeOutMs: 500 }).ok, true); // partial edge override!
    assert.equal(studio2.deleteCue(rk1).ok, true);

    const exported2 = studio2.serialize().vttText;
    const reparsed2 = Core.parseWebVtt(exported2);
    const studio3 = EditingCore.createStudioDocumentController(reparsed2);
    const cues3 = studio3.getState().cues;
    assert.equal(cues3.length, 3);
    // Slot 0: moved cue 2 (inherits track 300/300)
    assert.equal(cues3[0].originalPlainLines[0], 'Kiếm khí dài ba vạn dặm.');
    assert.deepEqual(studio3.getEffectiveCueEffect(cues3[0].cueKey), { fadeInMs: 300, fadeOutMs: 300, mode: 'fade-in-out', hasOverride: false });
    // Slot 1: original cue 0 (still 600/0 even with duplicate/shifted index!)
    assert.equal(cues3[1].originalPlainLines[0], 'Trần');
    assert.deepEqual(studio3.getEffectiveCueEffect(cues3[1].cueKey), { fadeInMs: 600, fadeOutMs: 0, mode: 'fade-in', hasOverride: true });
    // Slot 2: newly added cue (partial override fadeOutMs=500 inherits track fadeInMs=300!)
    assert.equal(cues3[2].originalPlainLines[0], 'Câu mới cuối cùng');
    assert.deepEqual(studio3.getEffectiveCueEffect(cues3[2].cueKey), { fadeInMs: 300, fadeOutMs: 500, mode: 'fade-in-out', hasOverride: true });

    // 5 repeated parse/serialize round-trips never accumulate duplicate NOTE blocks
    let rolling = exported2;
    for (let r = 0; r < 5; r++) {
        const p = Core.parseWebVtt(rolling);
        rolling = Core.serializeWebVtt(p, Core.deriveInitialFormattingState(p)).vttText;
    }
    assert.equal((rolling.match(/NOTE kiemlai-effects-v1/g) || []).length, 1);
    assert.equal((rolling.match(/NOTE kiemlai-independent-layers-v1/g) || []).length, 1);
    assert.equal((rolling.match(/NOTE Translator note: keep verbatim/g) || []).length, 1);

    // Malformed, duplicate, out-of-range, XSS, and unsupported-version NOTE handling (deterministic & safe)
    const hostileVtt = [
        'WEBVTT',
        '',
        'NOTE kiemlai-effects-v99',
        'track fadeIn=500',
        '',
        'NOTE kiemlai-effects-v1',
        'track fadeIn=200 fadeOut=200',
        'track fadeIn=-50',
        'track fadeIn=9999',
        'cue 0 fadeIn=<script>alert(1)</script>',
        'cue 0 fadeIn=400',
        'unknown directive foo=bar',
        'cue 999 fadeIn=300',
        '',
        'NOTE kiemlai-effects-v1',
        'track fadeIn=450',
        '',
        '00:00:01.000 --> 00:00:04.000',
        'Xin chào',
        ''
    ].join('\n');
    const parsedHostile = Core.parseWebVtt(hostileVtt);
    assert.ok(parsedHostile.managedEffectsWarnings.length >= 4);
    assert.ok(parsedHostile.managedEffectsWarnings.some((w) => w.code === 'UNSUPPORTED_EFFECTS_VERSION'));
    const fsHostile = Core.deriveInitialFormattingState(parsedHostile);
    // Duplicate v1 blocks: last valid track directive updates fadeInMs=450 while keeping valid fadeOutMs=200
    assert.deepEqual(fsHostile.trackEffect, { fadeInMs: 450, fadeOutMs: 200 });
    assert.deepEqual(fsHostile.cueOverrides[0].effect, { fadeInMs: 400 });
    assert.equal(fsHostile.cueOverrides[999], undefined, 'Out-of-range cue index must be ignored');

    // Foreign STYLE or snap-to-lines with NOTE kiemlai-effects-v1 MUST still fail closed to native-fallback!
    const foreignWithEffects = [
        'WEBVTT',
        '',
        'STYLE',
        '::cue { color: red; }',
        '',
        'NOTE kiemlai-independent-layers-v1',
        '',
        'NOTE kiemlai-effects-v1',
        'track fadeIn=300',
        '',
        '00:00:01.000 --> 00:00:04.000',
        'Test',
        ''
    ].join('\n');
    const eligForeign = LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(foreignWithEffects), { policy: 'conservative' });
    assert.equal(eligForeign.eligible, false);
    assert.ok(eligForeign.reasons.includes('FOREIGN_STYLE_BLOCK'));

    const snapWithEffects = [
        'WEBVTT',
        '',
        'NOTE kiemlai-effects-v1',
        'track fadeIn=300',
        '',
        '00:00:01.000 --> 00:00:04.000 line:-1',
        'Test',
        ''
    ].join('\n');
    const eligSnap = LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(snapWithEffects), { policy: 'studio' });
    assert.equal(eligSnap.eligible, false);
    assert.ok(eligSnap.reasons.includes('UNSUPPORTED_SNAP_TO_LINES'));
});

// =========================================================================
// H7C1-03: Editing Core Scopes, Mixed Batch, Undo/Redo, Reset & Validation
// =========================================================================

test('H7C1-03: EditingCore supports track/cue/batch effects, mixed summary, 1-Undo slider coalescing, inheritance reset, and preserves unrelated formatting', () => {
    const vtt = [
        'WEBVTT',
        '',
        '00:00:01.000 --> 00:00:04.000',
        'Trần Bình An',
        '',
        '00:00:05.000 --> 00:00:08.000',
        'Thiếu niên tiểu trấn',
        '',
        '00:00:09.000 --> 00:00:12.000',
        'Ninh Diêu',
        ''
    ].join('\n');

    const studio = EditingCore.createStudioDocumentController(Core.parseWebVtt(vtt));
    const [k0, k1, k2] = studio.getState().cues.map((c) => c.cueKey);

    // Author typography + Author Style Lock + placement on k0
    studio.selectFontFamily('cue', k0, 'calligraphy-vn');
    studio.updatePlacement('cue', k0, (p) => Object.assign(p, { preset: 'custom', position: 18, line: 24, positionAlign: 'line-left', lineAlign: 'start' }));

    // Track fade 300/300
    assert.equal(studio.updateEffectFields('track', null, { fadeInMs: 300, fadeOutMs: 300 }).ok, true);
    // Cue k0 explicit None (0/0) overrides track
    assert.equal(studio.updateEffectFields('cue', k0, { fadeInMs: 0, fadeOutMs: 0 }).ok, true);
    assert.deepEqual(studio.getEffectiveCueEffect(k0), { fadeInMs: 0, fadeOutMs: 0, mode: 'none', hasOverride: true });
    // Unselected k1 and k2 inherit track
    assert.deepEqual(studio.getEffectiveCueEffect(k1), { fadeInMs: 300, fadeOutMs: 300, mode: 'fade-in-out', hasOverride: false });

    // Mixed batch summary on [k0, k1]
    const mixedSummary = studio.computeSelectionFormattingSummary([k0, k1]);
    assert.equal(mixedSummary.effect.mode.mixed, true);
    assert.equal(mixedSummary.effect.fadeInMs.mixed, true);
    assert.equal(mixedSummary.effect.fadeOutMs.mixed, true);
    assert.equal(mixedSummary.hasAnyEffectOverride, true);

    // Coalesced batch slider drag = 1 Undo entry; k2 remains untouched!
    const undoBefore = studio.getState().undoCount;
    for (let ms = 100; ms <= 500; ms += 100) {
        const tr = studio.batchUpdateEffectFields([k0, k1], { fadeInMs: ms }, { transient: true, gestureKey: 'batch-fade-in' });
        assert.equal(tr.ok, true);
    }
    studio.commitPendingGesture();
    assert.equal(studio.getState().undoCount, undoBefore + 1);
    assert.equal(studio.getEffectiveCueEffect(k0).fadeInMs, 500);
    assert.equal(studio.getEffectiveCueEffect(k0).fadeOutMs, 0); // preserved!
    assert.equal(studio.getEffectiveCueEffect(k1).fadeInMs, 500);
    assert.equal(studio.getEffectiveCueEffect(k1).fadeOutMs, 300); // inherited track!
    assert.equal(studio.getEffectiveCueEffect(k2).fadeInMs, 300); // untouched!

    // Undo restores exact prior state in one step, Redo reapplies
    assert.equal(studio.undo().ok, true);
    assert.equal(studio.getEffectiveCueEffect(k0).fadeInMs, 0);
    assert.equal(studio.getEffectiveCueEffect(k1).fadeInMs, 300);
    assert.equal(studio.redo().ok, true);
    assert.equal(studio.getEffectiveCueEffect(k0).fadeInMs, 500);

    // Resetting k0 effect override restores track inheritance (300/300), NOT disabling!
    assert.equal(studio.resetEffectOverride('cue', k0).ok, true);
    assert.deepEqual(studio.getEffectiveCueEffect(k0), { fadeInMs: 300, fadeOutMs: 300, mode: 'fade-in-out', hasOverride: false });
    // Preserved Author Style Lock, calligraphy font, and placement on k0!
    assert.equal(studio.getEffectiveCueStyle(k0).fontFamilyId, 'calligraphy-vn');
    assert.equal(studio.getEffectiveCueStyle(k0).authorLock, true);
    assert.equal(studio.getEffectiveCuePlacement(k0).position, 18);

    // Validation rejects negative, >2000, float, string, unknown keys without corrupting state
    assert.equal(studio.updateEffectFields('track', null, { fadeInMs: -50 }).ok, false);
    assert.equal(studio.updateEffectFields('track', null, { fadeInMs: 2500 }).ok, false);
    assert.equal(studio.updateEffectFields('track', null, { fadeInMs: 123.4 }).ok, false);
    assert.equal(studio.updateEffectFields('track', null, { fadeInMs: '300' }).ok, false);
    assert.equal(studio.updateEffectFields('track', null, { animation: 'fade 1s' }).ok, false);
    assert.deepEqual(studio.getEffectiveCueEffect(k0), { fadeInMs: 300, fadeOutMs: 300, mode: 'fade-in-out', hasOverride: false });
});

// =========================================================================
// H7C1-04: Admin Studio Modal UI, Pending Inputs, H5 Drafts & H6 Presets
// =========================================================================

test('H7C1-04: Admin Studio Hiệu ứng phụ đề UI integrates with pending-input safety, H5 draft recovery/backup, legacy drafts, and H6 user presets', async () => {
    const { doc, win } = createFakeDocAndWin();
    const fakeIdb = createFakeIndexedDB();

    const modal = doc.registerElement('subtitleFormatterModal', 'div');
    const stageBox = doc.registerElement('vttFmtVideoStage', 'div');
    const viewport = doc.registerElement('vttFmtVideoViewport', 'div');
    const videoEl = createFakeVideo(doc);
    doc.registerElement('vttFmtSubtitleLayerStage', 'div');
    const layerStageEl = doc.getElementById('vttFmtSubtitleLayerStage');
    // Register videoEl under vttFmtPreviewVideo
    videoEl.id = 'vttFmtPreviewVideo';
    const origGetById = doc.getElementById.bind(doc);
    doc.getElementById = (id) => (id === 'vttFmtPreviewVideo' ? videoEl : origGetById(id));

    const ids = [
        ['vttFmtModalTitle', 'h3'], ['vttFmtStatusBadges', 'div'], ['vttFmtAlertBanner', 'div'],
        ['vttFmtConflictBanner', 'div'], ['vttFmtConflictReloadBtn', 'button'], ['vttFmtCloseBtn', 'button'],
        ['vttFmtCancelBtn', 'button'], ['vttFmtSaveBtn', 'button'], ['vttFmtUndoBtn', 'button'],
        ['vttFmtRedoBtn', 'button'], ['vttFmtCueList', 'div'], ['vttFmtCueCount', 'span'],
        ['vttFmtScopeTrack', 'input'], ['vttFmtScopeCue', 'input'], ['vttFmtScopeCueLabel', 'span'],
        ['vttFmtScopeBatch', 'input'], ['vttFmtScopeBatchLabel', 'span'], ['vttFmtSelectedCueBox', 'div'],
        ['vttFmtCueStartInput', 'input'], ['vttFmtCueEndInput', 'input'], ['vttFmtCueTimingError', 'div'],
        ['vttFmtCueLineBreakInput', 'textarea'], ['vttFmtCueLineBreakError', 'div'],
        ['vttFmtEffectMode', 'select'], ['vttFmtEffectResetBtn', 'button'],
        ['vttFmtFadeInField', 'div'], ['vttFmtFadeIn', 'input'], ['vttFmtFadeInNum', 'input'], ['vttFmtFadeInValue', 'strong'],
        ['vttFmtFadeOutField', 'div'], ['vttFmtFadeOut', 'input'], ['vttFmtFadeOutNum', 'input'], ['vttFmtFadeOutValue', 'strong'],
        ['vttFmtEffectHint', 'div'], ['vttFmtEffectError', 'div'],
        ['vttFmtUserPresetNameInput', 'input'], ['vttFmtUserPresetList', 'div'], ['vttFmtUserPresetStatus', 'div']
    ];
    for (const [id, tag] of ids) doc.registerElement(id, tag);

    const effectModeSelect = doc.getElementById('vttFmtEffectMode');
    for (const [val, txt] of [['none', 'Không hiệu ứng'], ['fade-in', 'Hiện dần'], ['fade-out', 'Mờ dần'], ['fade-in-out', 'Hiện dần và mờ dần']]) {
        const o = doc.createElement('option');
        o.value = val;
        o.textContent = txt;
        effectModeSelect.appendChild(o);
    }

    const vtt = [
        'WEBVTT',
        '',
        '00:00:01.000 --> 00:00:05.000',
        'Trần Bình An',
        '',
        '00:00:06.000 --> 00:00:10.000',
        'Thiếu niên tiểu trấn',
        ''
    ].join('\n');

    const ctrl = AdminFormatter.initSubtitleFormatterModal({
        modal: modal,
        doc,
        win,
        tracksApi: '/admin/api/tracks',
        accountId: 'acc-1',
        titleId: 'title-1',
        entryId: 'entry-1',
        draftStore: DraftStore.createDraftStore({ indexedDB: fakeIdb }),
        presetStore: PresetStore.createPresetStore({ indexedDB: fakeIdb }),
        autosaveDebounceMs: 10,
        autosaveMaxWaitMs: 30,
        fetchFn: async (url) => {
            if (url.endsWith('/preview-playback')) return { ok: true, json: async () => ({ available: false }) };
            return { ok: true, text: async () => vtt };
        }
    });

    try {
        await ctrl.openForSubtitle({ id: 'sub-1', languageCode: 'vi', displayLabel: 'Tiếng Việt', subtitleMediaAssetId: 'asset-1' }, { mode: 'format' });
        const fadeInRange = doc.getElementById('vttFmtFadeIn');
        const fadeInNum = doc.getElementById('vttFmtFadeInNum');
        const fadeOutRange = doc.getElementById('vttFmtFadeOut');
        const fadeOutNum = doc.getElementById('vttFmtFadeOutNum');
        const effectResetBtn = doc.getElementById('vttFmtEffectResetBtn');
        const effectErrorEl = doc.getElementById('vttFmtEffectError');

        // Initially none -> both duration controls disabled
        assert.equal(effectModeSelect.value, 'none');
        assert.equal(fadeInRange.disabled, true);
        assert.equal(fadeOutRange.disabled, true);

        // Enable Fade In -> defaults to 300ms, enables Fade In, keeps Fade Out disabled
        effectModeSelect.value = 'fade-in';
        effectModeSelect.dispatchEvent({ type: 'change' });
        assert.equal(fadeInRange.disabled, false);
        assert.equal(fadeInRange.value, '300');
        assert.equal(fadeOutRange.disabled, true);

        // Invalid numeric entry rejected without corrupting state
        fadeInNum.value = '2500';
        fadeInNum.dispatchEvent({ type: 'change' });
        assert.equal(effectErrorEl.style.display, 'block');
        assert.equal(ctrl.getSession().studio.getEffectiveCueEffect(ctrl.getSession().selectedCueKey).fadeInMs, 300);

        // Valid numeric entry accepted and clears error
        fadeInNum.value = '600';
        fadeInNum.dispatchEvent({ type: 'change' });
        assert.equal(effectErrorEl.style.display, 'none');
        assert.equal(ctrl.getSession().studio.getEffectiveCueEffect(ctrl.getSession().selectedCueKey).fadeInMs, 600);

        // Switch to cue scope, set Fade In + Fade Out (600 / 300), confirm H4 pending invalid dialogue is NOT wiped!
        const textInput = doc.getElementById('vttFmtCueLineBreakInput');
        textInput.value = 'Dòng 1\n\nDòng trống sai';
        textInput.dispatchEvent({ type: 'input' });
        textInput.dispatchEvent({ type: 'blur' });
        assert.equal(ctrl.getSession().hasInvalidTextDraft, true);

        const scopeCue = doc.getElementById('vttFmtScopeCue');
        scopeCue.checked = true;
        scopeCue.dispatchEvent({ type: 'change' });
        effectModeSelect.value = 'fade-in-out';
        effectModeSelect.dispatchEvent({ type: 'change' });
        assert.equal(ctrl.getSession().hasInvalidTextDraft, true, 'Effect change must preserve H4 invalid pending dialogue');
        assert.equal(textInput.value, 'Dòng 1\n\nDòng trống sai');
        assert.equal(fadeOutRange.disabled, false);
        assert.equal(fadeOutRange.value, '300');

        // Fix pending dialogue so snapshot is clean
        textInput.value = 'Trần Bình An';
        textInput.dispatchEvent({ type: 'input' });
        textInput.dispatchEvent({ type: 'blur' });
        assert.equal(ctrl.getSession().hasInvalidTextDraft, false);

        // H5 Draft backup round-trip preserves track + per-cue effects!
        const draftSnap = ctrl.getSession().studio.captureSnapshot();
        const validatedSnap = EditingCore.validateStudioSnapshot(draftSnap);
        assert.equal(validatedSnap.valid, true);
        assert.deepEqual(validatedSnap.snapshot.formattingState.trackEffect, { fadeInMs: 600, fadeOutMs: 0 });
        const selKey = ctrl.getSession().selectedCueKey;
        assert.deepEqual(validatedSnap.snapshot.formattingState.cueOverridesByKey[selKey].effect, { fadeInMs: 600, fadeOutMs: 300 });

        // Legacy H5 draft snapshot WITHOUT trackEffect / effect remains 100% readable!
        const legacySnap = JSON.parse(JSON.stringify(draftSnap));
        delete legacySnap.formattingState.trackEffect;
        delete legacySnap.formattingState.cueOverridesByKey[selKey].effect;
        const legacyValidated = EditingCore.validateStudioSnapshot(legacySnap);
        assert.equal(legacyValidated.valid, true);
        assert.deepEqual(legacyValidated.snapshot.formattingState.trackEffect, { fadeInMs: 0, fadeOutMs: 0 });

        // H6 User Preset capture, duplicate, JSON backup round-trip, and non-retroactive application!
        const presetStore = PresetStore.createPresetStore({ indexedDB: fakeIdb });
        const saveRes = await ctrl.handleSaveNewUserPreset('Nhân vật hiện dần');
        assert.equal(saveRes.ok, true);
        assert.deepEqual(saveRes.preset.effect, { fadeInMs: 600, fadeOutMs: 300 });

        const dupRes = await presetStore.duplicatePreset('acc-1', saveRes.preset.presetId);
        assert.equal(dupRes.ok, true);
        assert.deepEqual(dupRes.preset.effect, { fadeInMs: 600, fadeOutMs: 300 });

        const backupBuilt = PresetStore.buildPresetBackupEnvelope([saveRes.preset]);
        assert.equal(backupBuilt.ok, true);
        const parsedBackup = PresetStore.parseAndValidatePresetBackupJson(backupBuilt.jsonText);
        assert.equal(parsedBackup.ok, true);
        assert.deepEqual(parsedBackup.presets[0].effect, { fadeInMs: 600, fadeOutMs: 300 });

        // Legacy H6 preset without effect field validates and does NOT overwrite cue effect when applied
        const legacyPresetCheck = PresetStore.validatePresetDefinition({
            presetId: 'old_p1',
            name: 'Mẫu cũ không có hiệu ứng',
            style: { color: '#fef08a' }
        }, { forStorage: false });
        assert.equal(legacyPresetCheck.valid, true);
        assert.equal(legacyPresetCheck.preset.effect, undefined);

        // Reset cue effect override button restores track inheritance (600 / 0)
        effectResetBtn.dispatchEvent({ type: 'click' });
        assert.deepEqual(ctrl.getSession().studio.getEffectiveCueEffect(selKey), { fadeInMs: 600, fadeOutMs: 0, mode: 'fade-in', hasOverride: false });
        await presetStore.close();
    } finally {
        ctrl.close(true);
        ctrl.destroy();
    }
});

// =========================================================================
// H7C1-05: Runtime Frame Loop, Simultaneous Cues, Seek/Pause/Rate, Reduced Motion & H7C0B-B01/B02
// =========================================================================

test('H7C1-05: Shared renderer & PublicSubtitleController run bounded rVFC/rAF fades, stop when idle/paused/hidden/reduced-motion/destroyed, and preserve H7C0B-B01/B02', async () => {
    const { doc, win } = createFakeDocAndWin();
    const stageEl = doc.createElement('div');
    const videoEl = createFakeVideo(doc, { currentTime: 1.0, paused: false, supportRvfc: true });

    // Author real VTT through EditingCore so we test true Admin serialization -> Public playback parity!
    const rawBaseVtt = [
        'WEBVTT',
        '',
        '00:00:01.000 --> 00:00:05.000 line:24%,start position:18%,line-left align:start size:32%',
        'Trần Bình An',
        '',
        '00:00:01.000 --> 00:00:05.000 line:88%,end position:50% align:center size:88%',
        'Kiếm khí dài ba vạn dặm.',
        ''
    ].join('\n');
    const authStudio = EditingCore.createStudioDocumentController(Core.parseWebVtt(rawBaseVtt));
    const [ak0, ak1] = authStudio.getState().cues.map((c) => c.cueKey);
    authStudio.selectFontFamily('cue', ak0, 'calligraphy-vn');
    authStudio.updateStyleFields('cue', ak0, { color: '#fef08a', backgroundColor: '#0f172a', backgroundOpacity: 72, authorLock: true });
    authStudio.updateEffectFields('cue', ak0, { fadeInMs: 600, fadeOutMs: 600 });
    authStudio.updateEffectFields('cue', ak1, { fadeInMs: 0, fadeOutMs: 400 });
    const authoredVtt = authStudio.serialize().vttText;

    const trackEl = doc.createElement('track');
    trackEl.setAttribute('kind', 'subtitles');
    trackEl.setAttribute('srclang', 'vi');
    trackEl.setAttribute('label', 'Tiếng Việt');
    trackEl.setAttribute('src', '/media/assets/sub-eff-1/content');
    trackEl.setAttribute('default', '');
    const tt = { kind: 'subtitles', language: 'vi', label: 'Tiếng Việt', mode: 'showing' };
    trackEl.track = tt;
    videoEl.appendChild(trackEl);
    videoEl.textTracks.push(tt);

    let fetchCount = 0;
    const pubCtrl = PublicSubtitles.createPublicSubtitleController({
        videoEl,
        stageEl,
        doc,
        win,
        getGeometry: () => ({ left: 0, top: 0, width: 960, height: 540 }),
        fetchFn: async () => {
            fetchCount++;
            return { ok: true, text: async () => authoredVtt };
        }
    });

    try {
        await pubCtrl.refreshTracks();
        const renderer = pubCtrl.getLayerRenderer();
        assert.equal(pubCtrl.getMode(), 'independent');
        assert.equal(tt.mode, 'disabled');
        assert.equal(fetchCount, 1);

        // At 1.0s: Cue 0 is at start of Fade In (opacity 0), Cue 1 has no Fade In (opacity 1)
        let states = renderer.getActiveCueStates();
        assert.equal(states.length, 2);
        assert.equal(states[0].opacity, 0);
        assert.equal(states[0].fadePhase, 'fade-in');
        assert.equal(states[1].opacity, 1);
        assert.equal(states[1].fadePhase, 'steady');
        // Background opacity stays independent of layer fade opacity!
        const layer0El = stageEl.querySelectorAll('.kl-sub-layer')[0];
        assert.equal(layer0El.style.opacity, '0');
        assert.equal(layer0El.querySelector('.kl-sub-layer-content').style.backgroundColor, 'rgba(15, 23, 42, 0.72)');
        assert.equal(renderer.getStats().fadeLoopActive, true);
        assert.equal(renderer.getStats().fadeLoopKind, 'rvfc');
        assert.equal(videoEl.pendingRvfcCount(), 1);

        // Advance frame to 1.3s (halfway through Cue 0 Fade In) -> opacity 0.5, zero DOM recreation!
        const nodesBefore = renderer.getStats().domNodeCreateCount;
        const reconBefore = renderer.getStats().reconcileCount;
        videoEl.flushRvfc(1.3);
        states = renderer.getActiveCueStates();
        assert.ok(Math.abs(states[0].opacity - 0.5) < 1e-6);
        assert.equal(states[1].opacity, 1);
        assert.equal(renderer.getStats().domNodeCreateCount, nodesBefore);
        assert.equal(renderer.getStats().reconcileCount, reconBefore);

        // Advance frame to 1.65s (steady plateau for BOTH cues) -> opacity 1, frame loop STOPS immediately!
        videoEl.flushRvfc(1.65);
        assert.equal(renderer.getActiveCueStates()[0].opacity, 1);
        assert.equal(renderer.getActiveCueStates()[0].fadePhase, 'steady');
        assert.equal(renderer.getStats().fadeLoopActive, false);
        assert.equal(videoEl.pendingRvfcCount(), 0);

        // Viewer preference update during playback preserves authored fades with 0 extra fetches!
        pubCtrl.setViewerPreferences({ size: 'large', font: 'serif', appearance: 'yellow-dark-bg' });
        assert.equal(fetchCount, 1);
        assert.equal(renderer.getActiveCueStates()[0].effect.fadeInMs, 600);

        // Direct seek into Fade Out (4.7s): Cue 0 (fadeOut 600ms -> 0.5), Cue 1 (fadeOut 400ms -> 0.75)
        videoEl.currentTime = 4.7;
        videoEl.dispatchEvent({ type: 'seeked' });
        states = renderer.getActiveCueStates();
        assert.ok(Math.abs(states[0].opacity - 0.5) < 1e-6);
        assert.ok(Math.abs(states[1].opacity - 0.75) < 1e-6);
        assert.equal(renderer.getStats().fadeLoopActive, true);

        // Pause freezes opacity and stops frame loop
        videoEl.paused = true;
        videoEl.dispatchEvent({ type: 'pause' });
        assert.equal(renderer.getStats().fadeLoopActive, false);
        assert.equal(videoEl.pendingRvfcCount(), 0);
        assert.ok(Math.abs(renderer.getActiveCueStates()[0].opacity - 0.5) < 1e-6);

        // Resume playback + playbackRate change
        videoEl.paused = false;
        videoEl.playbackRate = 2.0;
        videoEl.dispatchEvent({ type: 'play' });
        videoEl.dispatchEvent({ type: 'ratechange' });
        assert.equal(renderer.getStats().fadeLoopActive, true);

        // Document hidden stops frame loop; visible resumes cleanly
        doc.hidden = true;
        doc.dispatchEvent({ type: 'visibilitychange' });
        assert.equal(renderer.getStats().fadeLoopActive, false);
        doc.hidden = false;
        doc.dispatchEvent({ type: 'visibilitychange' });
        assert.equal(renderer.getStats().fadeLoopActive, true);

        // H7C0B-B01 regression during active fade: external reactivation of same native track immediately re-disabled
        tt.mode = 'showing';
        videoEl.textTracks.dispatchEvent({ type: 'change' });
        assert.equal(tt.mode, 'disabled');
        assert.equal(pubCtrl.getMode(), 'independent');
        assert.equal(fetchCount, 1);

        // prefers-reduced-motion: static opacity 1, loop stopped, authored effect config untouched!
        win.mql.triggerChange(true);
        assert.equal(renderer.getStats().reducedMotionActive, true);
        assert.equal(renderer.getStats().fadeLoopActive, false);
        assert.equal(renderer.getActiveCueStates()[0].opacity, 1);
        assert.equal(renderer.getActiveCueStates()[0].effect.fadeOutMs, 600);
        win.mql.triggerChange(false);
        assert.ok(Math.abs(renderer.getActiveCueStates()[0].opacity - 0.5) < 1e-6);

        // Native PiP fallback stops fade loop and hands ownership to native track; exit restores from cache (0 extra fetch)
        pubCtrl.setSurfaceOverride('native-pip');
        assert.equal(pubCtrl.getMode(), 'native-fallback');
        assert.equal(tt.mode, 'showing');
        assert.equal(renderer.getStats().fadeLoopActive, false);
        pubCtrl.setSurfaceOverride(null);
        assert.equal(pubCtrl.getMode(), 'independent');
        assert.equal(tt.mode, 'disabled');
        assert.equal(fetchCount, 1);

        // Destroy during active fade cancels callbacks cleanly and ignores stale callbacks
        assert.equal(renderer.getStats().fadeLoopActive, true);
    } finally {
        pubCtrl.destroy();
    }
    assert.equal(videoEl.pendingRvfcCount(), 0);
    assert.equal(doc.listenerCount('visibilitychange'), 0);
    assert.equal(win.mql.listenerCount(), 0);
    assert.equal(stageEl.querySelectorAll('.kl-sub-layer').length, 0);

    // rAF fallback verification when requestVideoFrameCallback is unavailable
    const { doc: doc2, win: win2 } = createFakeDocAndWin();
    const stage2 = doc2.createElement('div');
    const video2 = createFakeVideo(doc2, { currentTime: 1.15, paused: false, supportRvfc: false });
    const r2 = LayerRenderer.createSubtitleLayerRenderer({
        stageEl: stage2,
        videoEl: video2,
        doc: doc2,
        win: win2,
        getGeometry: () => ({ left: 0, top: 0, width: 960, height: 540 })
    });
    const parsed2 = Core.parseWebVtt(authoredVtt);
    r2.setParsedDocument(parsed2, Core.deriveInitialFormattingState(parsed2));
    assert.equal(r2.getStats().fadeLoopKind, 'raf');
    assert.equal(win2.pendingRafCount(), 1);
    video2.currentTime = 1.3;
    win2.flushRaf(32);
    assert.ok(Math.abs(r2.getActiveCueStates()[0].opacity - 0.5) < 1e-6);
    r2.destroy();
    assert.equal(win2.pendingRafCount(), 0);

    // H7C0B-B02 regression: track removed during pending fetch never resurrects faded layers
    const { doc: doc3, win: win3 } = createFakeDocAndWin();
    const stage3 = doc3.createElement('div');
    const video3 = createFakeVideo(doc3, { currentTime: 1.3, paused: true });
    const tEl3 = doc3.createElement('track');
    tEl3.setAttribute('kind', 'subtitles');
    tEl3.setAttribute('src', '/media/assets/sub-b02/content');
    tEl3.setAttribute('default', '');
    const tt3 = { kind: 'subtitles', language: 'vi', label: 'Vi', mode: 'showing' };
    tEl3.track = tt3;
    video3.appendChild(tEl3);
    video3.textTracks.push(tt3);
    let resolveDelayed = null;
    const ctrl3 = PublicSubtitles.createPublicSubtitleController({
        videoEl: video3,
        stageEl: stage3,
        doc: doc3,
        win: win3,
        getGeometry: () => ({ left: 0, top: 0, width: 960, height: 540 }),
        fetchFn: () => new Promise((res) => { resolveDelayed = () => res({ ok: true, text: async () => authoredVtt }); })
    });
    const pendingRefresh = ctrl3.refreshTracks();
    video3.removeChild(tEl3);
    video3.textTracks.length = 0;
    video3.textTracks.dispatchEvent({ type: 'removetrack' });
    assert.equal(ctrl3.getMode(), 'off');
    resolveDelayed();
    await pendingRefresh;
    assert.equal(ctrl3.getMode(), 'off');
    assert.equal(stage3.querySelectorAll('.kl-sub-layer').length, 0);
    ctrl3.destroy();
});

// =========================================================================
// H7C1-06: 1,500-Cue Performance & Bounded Per-Frame Update Verification
// =========================================================================

test('H7C1-06: 1,500-cue document stays bounded with zero idle callbacks, zero per-frame DOM churn, fast seeks, and clean teardown', () => {
    const lines = ['WEBVTT', '', 'NOTE kiemlai-independent-layers-v1', '', 'NOTE kiemlai-effects-v1', 'cue 0-99 fadeIn=400 fadeOut=400', ''];
    for (let i = 0; i < 1500; i++) {
        const startSec = i * 2;
        const endSec = startSec + 1.8;
        lines.push(`${Core.formatTimestampMs(startSec * 1000)} --> ${Core.formatTimestampMs(endSec * 1000)}`);
        lines.push(`Câu phụ đề số ${i + 1} — Trần Bình An`);
        lines.push('');
    }
    const vtt1500 = lines.join('\n');
    const parsed = Core.parseWebVtt(vtt1500);
    const fs = Core.deriveInitialFormattingState(parsed);
    assert.equal(parsed.cues.length, 1500);

    const { doc, win } = createFakeDocAndWin();
    const stageEl = doc.createElement('div');
    const videoEl = createFakeVideo(doc, { currentTime: 500.5, paused: false, supportRvfc: true });
    const renderer = LayerRenderer.createSubtitleLayerRenderer({
        stageEl,
        videoEl,
        doc,
        win,
        getGeometry: () => ({ left: 0, top: 0, width: 1280, height: 720 })
    });
    renderer.setParsedDocument(parsed, fs);

    // 1. Non-fading cue (index 250 at 500.5s): 0 fade frames, loop idle!
    assert.equal(renderer.getStats().renderedLayerCount, 1);
    assert.equal(renderer.getStats().fadeLoopActive, false);
    assert.equal(renderer.getStats().fadeFrameCount, 0);

    // 2. Seek into fading cue (index 10 at 20.0s..21.8s) and drive 20 frames across Fade In
    videoEl.currentTime = 20.02;
    videoEl.dispatchEvent({ type: 'seeked' });
    assert.equal(renderer.getStats().fadeLoopActive, true);
    const domBeforeFade = renderer.getStats().domNodeCreateCount;
    const reconBeforeFade = renderer.getStats().reconcileCount;

    const frameStart = performance.now();
    for (let f = 1; f <= 20; f++) {
        videoEl.flushRvfc(20.02 + f * 0.016);
    }
    const frameTotalMs = performance.now() - frameStart;
    const stAfterFade = renderer.getStats();
    assert.equal(stAfterFade.fadeFrameCount, 20);
    assert.equal(stAfterFade.domNodeCreateCount, domBeforeFade, 'Zero DOM nodes created during active fade frames');
    assert.equal(stAfterFade.reconcileCount, reconBeforeFade, 'Zero full reconciles during active fade frames');
    assert.ok(frameTotalMs < 100, `20 fade frames should complete rapidly (actual: ${frameTotalMs.toFixed(2)}ms)`);

    // 3. 40 random seeks across 1,500 cues stay fast
    const seekStart = performance.now();
    for (let s = 0; s < 40; s++) {
        videoEl.currentTime = (s * 73) % 2990 + 0.15;
        videoEl.dispatchEvent({ type: 'seeked' });
    }
    const seekMs = performance.now() - seekStart;
    assert.ok(seekMs < 250, `40 seeks on 1,500-cue document should be fast (actual: ${seekMs.toFixed(2)}ms)`);

    // 4. Teardown clears all callbacks, timers, and DOM nodes
    renderer.destroy();
    assert.equal(renderer.getStats().fadeLoopActive, false);
    assert.equal(renderer.getStats().boundaryTimerActive, false);
    assert.equal(renderer.getStats().renderedLayerCount, 0);
    assert.equal(videoEl.pendingRvfcCount(), 0);
});

// =========================================================================
// H7C1-B01: Bounded Managed Effects NOTE & H5 Draft Snapshot Compatibility
// =========================================================================

function buildNumberedCuesVtt(count, extraHeaderBlocks = []) {
    const lines = ['WEBVTT', ''];
    for (const blk of extraHeaderBlocks) {
        lines.push(...blk, '');
    }
    for (let i = 0; i < count; i++) {
        const startMs = i * 1000;
        const endMs = startMs + 800;
        lines.push(`${Core.formatTimestampMs(startMs)} --> ${Core.formatTimestampMs(endMs)}`);
        lines.push(`Câu #${i}`);
        lines.push('');
    }
    return lines.join('\n');
}

async function assertFullDraftAndBackupRoundTrip({ studio, rawSourceVtt, accountId, subtitleId, expectedEffectsByIndex }) {
    const snap = studio.captureSnapshot();
    const snapCheck = EditingCore.validateStudioSnapshot(snap);
    assert.equal(snapCheck.valid, true, `Expected valid snapshot, got: ${snapCheck.error}`);

    const fakeIdb = createFakeIndexedDB();
    const store = DraftStore.createDraftStore({ indexedDB: fakeIdb });
    try {
        const draftKey = DraftStore.buildExistingDraftKey({
            accountId,
            titleId: 'title-b01',
            entryId: 'entry-b01',
            subtitleId
        });
        const record = {
            schemaVersion: DraftStore.DRAFT_SCHEMA_VERSION,
            draftKey,
            entryAccountScope: DraftStore.buildEntryAccountScope(accountId, 'title-b01', 'entry-b01'),
            accountId,
            titleId: 'title-b01',
            entryId: 'entry-b01',
            mode: 'format',
            subtitleId,
            localDraftId: null,
            language: 'vi',
            displayLabel: 'Tiếng Việt',
            draftRevision: 1,
            savedAt: Date.now(),
            writerTabId: DraftStore.generateTabId(),
            sourceContext: {
                sourceMediaAssetId: 'asset-' + subtitleId,
                sourceUpdatedAt: null,
                sourceContentHash: DraftStore.computeContentFingerprint(rawSourceVtt),
                sourceFilename: subtitleId + '.vtt',
                originalRawVtt: rawSourceVtt
            },
            createMeta: null,
            snapshot: snap,
            pendingInputs: null
        };

        const payloadBytes = DraftStore.computeUtf8ByteLength(JSON.stringify(record));
        assert.ok(payloadBytes < DraftStore.MAX_DRAFT_PAYLOAD_BYTES, `Draft record (${payloadBytes}B) must stay within ${DraftStore.MAX_DRAFT_PAYLOAD_BYTES}B budget`);

        const saveRes = await store.saveDraftAtomic(record, { expectedRevision: 0 });
        assert.equal(saveRes.ok, true, `saveDraftAtomic failed: ${JSON.stringify(saveRes)}`);

        const loaded = await store.getDraft(draftKey);
        assert.equal(loaded.ok, true);
        assert.equal(loaded.found, true);

        // JSON backup export & import round-trip
        const backup = DraftStore.buildBackupEnvelope(loaded.record);
        assert.equal(backup.ok, true, `buildBackupEnvelope failed: ${backup.error}`);
        const parsedBackup = DraftStore.parseAndValidateBackupJson(backup.jsonText);
        assert.equal(parsedBackup.ok, true, `parseAndValidateBackupJson failed: ${parsedBackup.error}`);

        // Restore into a fresh Studio controller and verify EVERY cue effect
        const restoredStudio = EditingCore.createStudioDocumentController(Core.parseWebVtt(rawSourceVtt));
        const restoreRes = restoredStudio.restoreFromSnapshot(parsedBackup.draft.snapshot);
        assert.equal(restoreRes.ok, true, `restoreFromSnapshot failed: ${restoreRes.error}`);

        const restoredCues = restoredStudio.getState().cues;
        assert.equal(restoredCues.length, expectedEffectsByIndex.length);
        for (let i = 0; i < restoredCues.length; i++) {
            const eff = restoredStudio.getEffectiveCueEffect(restoredCues[i].cueKey);
            assert.equal(eff.fadeInMs, expectedEffectsByIndex[i].fadeInMs, `Mismatch fadeInMs at cue ${i}`);
            assert.equal(eff.fadeOutMs, expectedEffectsByIndex[i].fadeOutMs, `Mismatch fadeOutMs at cue ${i}`);
            assert.equal(eff.hasOverride, expectedEffectsByIndex[i].hasOverride, `Mismatch hasOverride at cue ${i}`);
        }
        return { payloadBytes, restoredStudio };
    } finally {
        store.close();
    }
}

test('H7C1-B01-A: 600 cues with distinct effects serialize within NOTE block line limits, survive re-import, snapshot validation, draft-store + JSON backup recovery, and idempotent re-serialization', async () => {
    const baseVtt = buildNumberedCuesVtt(600, [['NOTE User commentary preserved']]);
    const studio = EditingCore.createStudioDocumentController(Core.parseWebVtt(baseVtt));
    studio.updateEffectFields('track', null, { fadeInMs: 150, fadeOutMs: 150 });

    const cues = studio.getState().cues;
    const expected = [];
    for (let i = 0; i < cues.length; i++) {
        const fadeInMs = (i % 41) * 50;
        const fadeOutMs = Math.floor(i / 41) * 50;
        studio.updateEffectFields('cue', cues[i].cueKey, { fadeInMs, fadeOutMs });
        expected.push({ fadeInMs, fadeOutMs, hasOverride: true });
    }

    const ser1 = studio.serialize().vttText;
    const reparsed = Core.parseWebVtt(ser1);
    assert.equal(reparsed.cues.length, 600);
    assert.equal(reparsed.managedEffectsWarnings.length, 0);

    // Every emitted managed effects NOTE block must stay within H5 block line & line-length bounds
    const managedEffectBlocks = reparsed.blocks.filter((b) => b.kind === 'NOTE' && b.managedEffects);
    assert.ok(managedEffectBlocks.length >= 2, 'Expected chunked managed effects NOTE blocks for 600 distinct specs');
    for (const blk of managedEffectBlocks) {
        assert.ok(blk.lines.length <= 500, `Managed effects NOTE block has ${blk.lines.length} lines (> 500)`);
        for (const ln of blk.lines) {
            assert.ok(ln.length <= 4000, `Managed effects NOTE line length ${ln.length} (> 4000)`);
        }
    }
    // Unrelated user NOTE block preserved
    assert.ok(reparsed.blocks.some((b) => b.kind === 'NOTE' && !b.managed && b.lines[0] === 'NOTE User commentary preserved'));

    // Reopen into Studio controller, validate snapshot, save/recover through DraftStore + JSON backup
    const reopened = EditingCore.createStudioDocumentController(reparsed);
    const reopenedSnapCheck = EditingCore.validateStudioSnapshot(reopened.captureSnapshot());
    assert.equal(reopenedSnapCheck.valid, true, `Reopened snapshot failed: ${reopenedSnapCheck.error}`);

    const { restoredStudio } = await assertFullDraftAndBackupRoundTrip({
        studio: reopened,
        rawSourceVtt: ser1,
        accountId: 'acc-b01a',
        subtitleId: 'sub-b01a',
        expectedEffectsByIndex: expected
    });

    // Repeated serialization is deterministic and does NOT accumulate NOTE blocks
    const ser2 = reopened.serialize().vttText;
    const ser3 = restoredStudio.serialize().vttText;
    assert.equal(ser2, ser1);
    assert.equal(ser3, ser1);
    const reparsed3 = Core.parseWebVtt(ser3);
    assert.equal(reparsed3.blocks.filter((b) => b.kind === 'NOTE' && b.managedEffects).length, managedEffectBlocks.length);
});

test('H7C1-B01-B: 2,500 cues with alternating even-cue effects serialize within line-length limits, survive re-import, snapshot validation, draft-store + JSON backup recovery, and idempotent re-serialization', async () => {
    const baseVtt = buildNumberedCuesVtt(2500);
    const studio = EditingCore.createStudioDocumentController(Core.parseWebVtt(baseVtt));
    const cues = studio.getState().cues;

    const evenKeys = [];
    const expected = [];
    for (let i = 0; i < cues.length; i++) {
        if (i % 2 === 0) {
            evenKeys.push(cues[i].cueKey);
            expected.push({ fadeInMs: 300, fadeOutMs: 0, hasOverride: true });
        } else {
            expected.push({ fadeInMs: 0, fadeOutMs: 0, hasOverride: false });
        }
    }
    const batchRes = studio.batchUpdateEffectFields(evenKeys, { fadeInMs: 300, fadeOutMs: 0 });
    assert.equal(batchRes.ok, true);

    const ser1 = studio.serialize().vttText;
    const reparsed = Core.parseWebVtt(ser1);
    assert.equal(reparsed.cues.length, 2500);
    assert.equal(reparsed.managedEffectsWarnings.length, 0);

    const managedEffectBlocks = reparsed.blocks.filter((b) => b.kind === 'NOTE' && b.managedEffects);
    assert.ok(managedEffectBlocks.length >= 1);
    for (const blk of managedEffectBlocks) {
        assert.ok(blk.lines.length <= 500, `Managed effects NOTE block has ${blk.lines.length} lines (> 500)`);
        for (const ln of blk.lines) {
            assert.ok(ln.length <= 4000, `Managed effects NOTE line length ${ln.length} (> 4000)`);
        }
    }

    const reopened = EditingCore.createStudioDocumentController(reparsed);
    const reopenedSnapCheck = EditingCore.validateStudioSnapshot(reopened.captureSnapshot());
    assert.equal(reopenedSnapCheck.valid, true, `Reopened snapshot failed: ${reopenedSnapCheck.error}`);

    const { restoredStudio } = await assertFullDraftAndBackupRoundTrip({
        studio: reopened,
        rawSourceVtt: ser1,
        accountId: 'acc-b01b',
        subtitleId: 'sub-b01b',
        expectedEffectsByIndex: expected
    });

    const ser2 = reopened.serialize().vttText;
    const ser3 = restoredStudio.serialize().vttText;
    assert.equal(ser2, ser1);
    assert.equal(ser3, ser1);
});

test('H7C1-B01-Legacy & Safety: pre-corrective oversized H7C1 NOTE blocks reopen and persist cleanly while oversized foreign/untrusted NOTE blocks remain strictly rejected', async () => {
    // 1. Legacy pre-corrective H7C1-B01-A file: single 601-line NOTE kiemlai-effects-v1 block
    const legacyLinesA = ['NOTE kiemlai-effects-v1'];
    const expectedA = [];
    for (let i = 0; i < 600; i++) {
        const fadeInMs = (i % 41) * 50;
        const fadeOutMs = Math.floor(i / 41) * 50;
        legacyLinesA.push(`cue ${i} fadeIn=${fadeInMs} fadeOut=${fadeOutMs}`);
        expectedA.push({ fadeInMs, fadeOutMs, hasOverride: true });
    }
    const legacyVttA = buildNumberedCuesVtt(600, [['NOTE kiemlai-independent-layers-v1'], legacyLinesA]);
    const parsedLegacyA = Core.parseWebVtt(legacyVttA);
    const studioLegacyA = EditingCore.createStudioDocumentController(parsedLegacyA);
    const snapLegacyA = EditingCore.validateStudioSnapshot(studioLegacyA.captureSnapshot());
    assert.equal(snapLegacyA.valid, true, `Legacy 601-line H7C1 file snapshot failed: ${snapLegacyA.error}`);
    await assertFullDraftAndBackupRoundTrip({
        studio: studioLegacyA,
        rawSourceVtt: legacyVttA,
        accountId: 'acc-leg-a',
        subtitleId: 'sub-leg-a',
        expectedEffectsByIndex: expectedA
    });
    // Re-serializing upgrades it cleanly into bounded blocks
    const upgradedA = Core.parseWebVtt(studioLegacyA.serialize().vttText);
    for (const blk of upgradedA.blocks.filter((b) => b.kind === 'NOTE' && b.managedEffects)) {
        assert.ok(blk.lines.length <= 500);
        for (const ln of blk.lines) assert.ok(ln.length <= 4000);
    }

    // 2. Legacy pre-corrective H7C1-B01-B file: single 5,719-char directive line
    const evenIndices = [];
    const expectedB = [];
    for (let i = 0; i < 2500; i++) {
        if (i % 2 === 0) {
            evenIndices.push(String(i));
            expectedB.push({ fadeInMs: 300, fadeOutMs: 0, hasOverride: true });
        } else {
            expectedB.push({ fadeInMs: 0, fadeOutMs: 0, hasOverride: false });
        }
    }
    const legacyLongLine = `cue ${evenIndices.join(',')} fadeIn=300 fadeOut=0`;
    assert.ok(legacyLongLine.length > 4000, 'Fixture must genuinely exceed 4000 chars');
    const legacyVttB = buildNumberedCuesVtt(2500, [['NOTE kiemlai-independent-layers-v1'], ['NOTE kiemlai-effects-v1', legacyLongLine]]);
    const parsedLegacyB = Core.parseWebVtt(legacyVttB);
    const studioLegacyB = EditingCore.createStudioDocumentController(parsedLegacyB);
    const snapLegacyB = EditingCore.validateStudioSnapshot(studioLegacyB.captureSnapshot());
    assert.equal(snapLegacyB.valid, true, `Legacy 5719-char H7C1 file snapshot failed: ${snapLegacyB.error}`);
    await assertFullDraftAndBackupRoundTrip({
        studio: studioLegacyB,
        rawSourceVtt: legacyVttB,
        accountId: 'acc-leg-b',
        subtitleId: 'sub-leg-b',
        expectedEffectsByIndex: expectedB
    });

    // 3. Safety check: oversized FOREIGN NOTE blocks (both > 500 lines and > 4,000 chars) MUST remain rejected!
    const foreignLines = ['NOTE Foreign oversized note'];
    for (let i = 0; i < 520; i++) foreignLines.push(`line ${i}`);
    const foreignTooManyVtt = buildNumberedCuesVtt(2, [foreignLines]);
    const studioForeignLines = EditingCore.createStudioDocumentController(Core.parseWebVtt(foreignTooManyVtt));
    const checkForeignLines = EditingCore.validateStudioSnapshot(studioForeignLines.captureSnapshot());
    assert.equal(checkForeignLines.valid, false, 'Oversized foreign NOTE (>500 lines) must remain rejected');

    const foreignLongLineVtt = buildNumberedCuesVtt(2, [['NOTE Foreign long', 'x'.repeat(4100)]]);
    const studioForeignLong = EditingCore.createStudioDocumentController(Core.parseWebVtt(foreignLongLineVtt));
    const checkForeignLong = EditingCore.validateStudioSnapshot(studioForeignLong.captureSnapshot());
    assert.equal(checkForeignLong.valid, false, 'Oversized foreign NOTE line (>4000 chars) must remain rejected');

    // 4. Safety check: untrusted snapshot manually injecting oversized managedEffects NOTE block MUST remain rejected!
    const smallStudio = EditingCore.createStudioDocumentController(Core.parseWebVtt(buildNumberedCuesVtt(2)));
    const hostileSnap = smallStudio.captureSnapshot();
    hostileSnap.blocks.unshift({
        kind: 'NOTE',
        managed: true,
        managedEffects: true,
        lines: ['NOTE kiemlai-effects-v1', 'cue ' + '0,'.repeat(2500) + '1 fadeIn=300']
    });
    const checkHostileSnap = EditingCore.validateStudioSnapshot(hostileSnap);
    assert.equal(checkHostileSnap.valid, false, 'Untrusted snapshot with >4000-char NOTE line must remain rejected');
});
