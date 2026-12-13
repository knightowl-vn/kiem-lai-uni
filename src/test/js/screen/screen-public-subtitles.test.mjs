import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const Core = require('../../../main/resources/static/js/screen/screen-webvtt-formatter-core.js');
const EditingCore = require('../../../main/resources/static/js/screen/screen-webvtt-editing-core.js');
const LayerRenderer = require('../../../main/resources/static/js/screen/screen-subtitle-layer-renderer.js');
const SubtitlePrefs = require('../../../main/resources/static/js/screen/screen-subtitle-preferences.js');
const StageApi = require('../../../main/resources/static/js/screen/screen-video-subtitle-stage.js');
const PublicSubtitles = require('../../../main/resources/static/js/screen/screen-public-subtitles.js');
const ScreenPlayer = require('../../../main/resources/static/js/screen/screen-player.js');
const ScreenPlayerHls = require('../../../main/resources/static/js/screen/screen-player-hls.js');

function createClassList(node) {
    const read = () => new Set(String(node.className || '').split(/\s+/).filter(Boolean));
    const write = (set) => { node.className = Array.from(set).join(' '); };
    return {
        add(...cls) { const s = read(); cls.forEach((c) => s.add(c)); write(s); },
        remove(...cls) { const s = read(); cls.forEach((c) => s.delete(c)); write(s); },
        toggle(c, force) {
            const s = read();
            const on = force !== undefined ? Boolean(force) : !s.has(c);
            if (on) s.add(c); else s.delete(c);
            write(s);
            return on;
        },
        contains(c) { return read().has(c); }
    };
}

function createFakeNode(tagName, id = '', ownerDocument = null) {
    const listeners = {};
    const attrs = {};
    const node = {
        tagName: String(tagName || 'div').toUpperCase(),
        id,
        className: '',
        hidden: false,
        disabled: false,
        textContent: '',
        style: {
            setProperty(k, v) { this[k] = v; },
            getPropertyValue(k) { return this[k] || ''; }
        },
        children: [],
        parentNode: null,
        ownerDocument,
        _listeners: listeners,
        _attrs: attrs,
        get firstChild() { return this.children[0] || null; },
        get nextSibling() {
            if (!this.parentNode) return null;
            const idx = this.parentNode.children.indexOf(this);
            return idx >= 0 ? (this.parentNode.children[idx + 1] || null) : null;
        },
        appendChild(child) {
            if (!child) return child;
            if (child.tagName === '#FRAGMENT') {
                for (const c of child.children.slice()) this.appendChild(c);
                child.children.length = 0;
                return child;
            }
            if (child.parentNode && child.parentNode !== this) {
                child.parentNode.removeChild(child);
            }
            child.parentNode = this;
            if (this.ownerDocument) {
                propagateOwnerDoc(child, this.ownerDocument);
            }
            this.children.push(child);
            return child;
        },
        insertBefore(child, ref) {
            if (!child) return child;
            if (child.parentNode) child.parentNode.removeChild(child);
            child.parentNode = this;
            if (this.ownerDocument) propagateOwnerDoc(child, this.ownerDocument);
            const idx = ref ? this.children.indexOf(ref) : -1;
            if (idx >= 0) this.children.splice(idx, 0, child);
            else this.children.push(child);
            return child;
        },
        removeChild(child) {
            const idx = this.children.indexOf(child);
            if (idx >= 0) this.children.splice(idx, 1);
            if (child) child.parentNode = null;
            return child;
        },
        replaceChildren(...items) {
            for (const c of this.children) c.parentNode = null;
            this.children.length = 0;
            for (const it of items) this.appendChild(it);
        },
        setAttribute(k, v) {
            attrs[k] = String(v);
            if (k === 'id') this.id = String(v);
            if (k === 'hidden') this.hidden = true;
            if (k === 'src') this.src = String(v);
            if (k === 'default') this.default = true;
        },
        getAttribute(k) { return Object.prototype.hasOwnProperty.call(attrs, k) ? attrs[k] : null; },
        hasAttribute(k) { return Object.prototype.hasOwnProperty.call(attrs, k); },
        removeAttribute(k) {
            delete attrs[k];
            if (k === 'hidden') this.hidden = false;
            if (k === 'default') this.default = false;
        },
        addEventListener(type, fn) {
            (listeners[type] = listeners[type] || []).push(fn);
        },
        removeEventListener(type, fn) {
            if (!listeners[type]) return;
            listeners[type] = listeners[type].filter((f) => f !== fn);
        },
        dispatchEvent(ev) {
            const list = (listeners[ev.type] || []).slice();
            for (const fn of list) fn(ev);
        },
        querySelector(sel) {
            return this.querySelectorAll(sel)[0] || null;
        },
        querySelectorAll(sel) {
            const out = [];
            const walk = (el) => {
                for (const c of el.children || []) {
                    if (matchesSelector(c, sel)) out.push(c);
                    walk(c);
                }
            };
            walk(this);
            return out;
        },
        getBoundingClientRect() {
            return {
                left: parseFloat(this.style.left) || 0,
                top: parseFloat(this.style.top) || 0,
                width: parseFloat(this.style.width) || this.clientWidth || 640,
                height: parseFloat(this.style.height) || this.clientHeight || 360
            };
        }
    };
    node.classList = createClassList(node);
    return node;
}

function propagateOwnerDoc(node, doc) {
    node.ownerDocument = doc;
    for (const c of node.children || []) propagateOwnerDoc(c, doc);
}

function matchesSelector(el, sel) {
    if (!el || !sel) return false;
    if (sel.startsWith('#')) return el.id === sel.slice(1);
    if (sel.startsWith('.')) return el.classList && el.classList.contains(sel.slice(1));
    if (sel.startsWith('[') && sel.endsWith(']')) {
        const inner = sel.slice(1, -1);
        const eq = inner.indexOf('=');
        if (eq < 0) return el.hasAttribute(inner);
        const k = inner.slice(0, eq);
        const v = inner.slice(eq + 1).replace(/^["']|["']$/g, '');
        return el.getAttribute(k) === v;
    }
    if (sel.includes('[')) {
        const idx = sel.indexOf('[');
        return matchesSelector(el, sel.slice(0, idx)) && matchesSelector(el, sel.slice(idx));
    }
    return el.tagName === sel.toUpperCase();
}

function createFakeDoc(name = 'main') {
    const listeners = {};
    const doc = {
        _name: name,
        head: null,
        body: null,
        fullscreenElement: null,
        pictureInPictureEnabled: true,
        pictureInPictureElement: null,
        createElement(tag) { return createFakeNode(tag, '', doc); },
        createTextNode(val) { return { tagName: '#TEXT', nodeType: 3, textContent: String(val), parentNode: null, ownerDocument: doc }; },
        createDocumentFragment() { return createFakeNode('#FRAGMENT', '', doc); },
        getElementById(id) { return this.querySelector('#' + id); },
        querySelector(sel) { return this.querySelectorAll(sel)[0] || null; },
        querySelectorAll(sel) {
            const out = [];
            const walk = (el) => {
                if (!el) return;
                for (const c of el.children || []) {
                    if (matchesSelector(c, sel)) out.push(c);
                    walk(c);
                }
            };
            walk(this.head);
            walk(this.body);
            return out;
        },
        addEventListener(type, fn) { (listeners[type] = listeners[type] || []).push(fn); },
        removeEventListener(type, fn) { if (listeners[type]) listeners[type] = listeners[type].filter((f) => f !== fn); },
        dispatchEvent(ev) { for (const fn of (listeners[ev.type] || []).slice()) fn(ev); }
    };
    doc.head = createFakeNode('head', '', doc);
    doc.body = createFakeNode('body', '', doc);
    return doc;
}

function createFakeTextTracks(trackSpecs, doc, videoEl) {
    const listeners = {};
    const list = [];
    trackSpecs.forEach((spec) => {
        const tt = {
            kind: spec.kind || 'subtitles',
            label: spec.label || '',
            language: spec.language || '',
            mode: spec.initialMode || (spec.isDefault ? 'showing' : 'disabled'),
            cues: spec.cues || [],
            addEventListener() {},
            removeEventListener() {}
        };
        const el = doc.createElement('track');
        el.setAttribute('kind', tt.kind);
        if (spec.src) el.setAttribute('src', spec.src);
        if (spec.language) el.setAttribute('srclang', spec.language);
        if (spec.label) el.setAttribute('label', spec.label);
        if (spec.isDefault) el.setAttribute('default', 'default');
        el.track = tt;
        videoEl.appendChild(el);
        list.push(tt);
    });
    list.addEventListener = (type, fn) => { (listeners[type] = listeners[type] || []).push(fn); };
    list.removeEventListener = (type, fn) => { if (listeners[type]) listeners[type] = listeners[type].filter((f) => f !== fn); };
    list.dispatchEvent = (ev) => { for (const fn of (listeners[ev.type] || []).slice()) fn(ev); };
    list._listeners = listeners;
    return list;
}

function collectPlainText(node) {
    if (!node) return '';
    if (node.nodeType === 3) return node.textContent || '';
    if (node.tagName === 'BR') return '\n';
    return (node.children || []).map(collectPlainText).join('');
}

const AUTHORED_EP1_OVERLAP_VTT = [
    'WEBVTT',
    '',
    'STYLE',
    '/* kiemlai-vtt-formatter-v1; track-style=0; cue-lock=0-1 */',
    '::cue(.kl-c0) { font-family: "Charm", "Noto Serif", Georgia, cursive; color: #fef08a; background-color: transparent; line-height: 1.05; }',
    '::cue(.kl-c1) { font-family: "Philosopher", "Noto Serif", Georgia, serif; color: #7dd3fc; background-color: rgba(15, 23, 42, 0.72); line-height: normal; }',
    '',
    'NOTE kiemlai-independent-layers-v1',
    '',
    '00:00:00.500 --> 00:00:04.500 line:24%,start position:18%,line-left align:start size:32%',
    '<c.kl-c0.kl-lock>Trần',
    'Bình',
    'An</c>',
    '',
    '00:00:00.500 --> 00:00:04.500 line:24%,start position:18%,line-left align:start size:34%',
    '<c.kl-c1.kl-lock>Thiếu',
    'niên',
    'tiểu',
    'trấn</c>',
    '',
    '00:00:00.500 --> 00:00:04.500 line:88%,end position:50% align:center size:88%',
    '<c.kl-ul>Kiếm khí dài ba vạn dặm.</c>',
    ''
].join('\n');

const LEGACY_UNMANAGED_VTT = 'WEBVTT\n\n00:00:01.000 --> 00:00:04.000\nPhụ đề cũ chưa chỉnh sửa.\n';
const FOREIGN_STYLE_VTT = 'WEBVTT\n\nNOTE kiemlai-independent-layers-v1\n\nSTYLE\n::cue { color: red; }\n\n00:00:01.000 --> 00:00:04.000\nForeign style\n';
const SNAP_TO_LINES_VTT = 'WEBVTT\n\nNOTE kiemlai-independent-layers-v1\n\n00:00:01.000 --> 00:00:04.000 line:-1\nSnap line\n';
const RUBY_VTT = 'WEBVTT\n\nNOTE kiemlai-independent-layers-v1\n\n00:00:01.000 --> 00:00:04.000\n<ruby>Kiếm<rt>Jian</rt></ruby>\n';

test('H7C0B-01: Placement-only authored tracks emit backward-compatible intent marker for Public conservative eligibility while legacy and unsupported tracks stay native', () => {
    // 1. Unmodified legacy document -> NO intent marker emitted, conservative policy opts out safely
    const plainRaw = 'WEBVTT\n\n00:00:01.000 --> 00:00:04.000\nTrần\nBình\nAn\n\n00:00:01.000 --> 00:00:04.000\nThiếu\nniên\n';
    const plainParsed = Core.parseWebVtt(plainRaw);
    assert.equal(plainParsed.hasManagedLayerIntent, false);
    const unmodifiedSer = Core.serializeWebVtt(plainParsed, Core.createDefaultFormattingState());
    assert.equal(unmodifiedSer.vttText.includes(Core.MANAGED_LAYER_INTENT_MARKER), false,
        'Unmodified legacy track must NOT be silently opted into independent rendering');
    const legacyElig = LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(unmodifiedSer.vttText), { policy: 'conservative' });
    assert.equal(legacyElig.eligible, false);
    assert.ok(legacyElig.reasons.includes('UNMANAGED_LEGACY_TRACK_OPT_OUT'));

    // 2. Placement-only edit (no font/color/authorLock changes, so NO managed STYLE block!)
    const studio = EditingCore.createStudioDocumentController(plainParsed);
    const [cA, cB] = studio.getState().cues;
    studio.updatePlacement('cue', cA.cueKey, (p) => Object.assign(p, { preset: 'custom', position: 18, line: 24, positionAlign: 'line-left', lineAlign: 'start', align: 'start', size: 32 }));
    studio.updatePlacement('cue', cB.cueKey, (p) => Object.assign(p, { preset: 'custom', position: 18, line: 24, positionAlign: 'line-left', lineAlign: 'start', align: 'start', size: 32 }));
    const exported = studio.serialize();
    assert.equal(exported.vttText.includes('STYLE'), false, 'Placement-only edit emits no unnecessary STYLE block');
    assert.equal(exported.vttText.includes('NOTE kiemlai-independent-layers-v1'), true, 'Placement-only edit emits backward-compatible NOTE intent marker');

    // Re-parse & conservative eligibility check (Public Watch contract)
    const reparsed = Core.parseWebVtt(exported.vttText);
    assert.equal(reparsed.hasManagedLayerIntent, true);
    const pubElig = LayerRenderer.evaluateTrackLayerEligibility(reparsed, { policy: 'conservative' });
    assert.equal(pubElig.eligible, true);
    assert.equal(pubElig.mode, 'independent');
    assert.equal(pubElig.hasManagedLayerIntent, true);
    assert.deepEqual(pubElig.reasons, []);

    // Re-serializing preserves exactly ONE marker (no duplicate NOTE blocks)
    const reExported = Core.serializeWebVtt(reparsed, Core.deriveInitialFormattingState(reparsed));
    assert.equal(reExported.vttText.split('NOTE kiemlai-independent-layers-v1').length - 1, 1);

    // 3. Zero bypass: marker NEVER bypasses foreign STYLE, snap-to-lines, or <ruby>
    assert.equal(LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(FOREIGN_STYLE_VTT), { policy: 'conservative' }).eligible, false);
    assert.equal(LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(SNAP_TO_LINES_VTT), { policy: 'conservative' }).eligible, false);
    assert.equal(LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(RUBY_VTT), { policy: 'conservative' }).eligible, false);
});

test('H7C0B-02: Eligible authored track activates independent mode, suppresses native duplicates, fetches lazily, and reuses bounded cache on Track A -> B -> A', async () => {
    const doc = createFakeDoc();
    const video = doc.createElement('video');
    video.currentTime = 2.0;
    video.paused = true;
    const stageEl = doc.createElement('div');
    stageEl.id = 'screenWatchSubtitleLayerStage';
    doc.body.appendChild(video);
    doc.body.appendChild(stageEl);

    const ttList = createFakeTextTracks([
        { src: '/media/assets/sub-vi/content', language: 'vi', label: 'Tiếng Việt', isDefault: true },
        { src: '/media/assets/sub-en/content', language: 'en', label: 'English', isDefault: false }
    ], doc, video);
    video.textTracks = ttList;

    const fetchedUrls = [];
    const vttByUrl = {
        '/media/assets/sub-vi/content': AUTHORED_EP1_OVERLAP_VTT,
        '/media/assets/sub-en/content': LEGACY_UNMANAGED_VTT
    };

    const ctrl = PublicSubtitles.createPublicSubtitleController({
        videoEl: video,
        stageEl,
        doc,
        FormatterCore: Core,
        LayerRenderer,
        SubtitlePreferences: SubtitlePrefs,
        getGeometry: () => ({ left: 0, top: 0, width: 640, height: 360 }),
        fetchFn: async (url) => {
            fetchedUrls.push(url);
            return { ok: true, status: 200, text: async () => vttByUrl[url] };
        }
    });

    // Initial refresh selects ONLY default Vietnamese track (does NOT eagerly fetch English!)
    const st1 = await ctrl.refreshTracks();
    assert.equal(st1.mode, 'independent');
    assert.equal(st1.selectedIndex, 0);
    assert.deepEqual(fetchedUrls, ['/media/assets/sub-vi/content'], 'Must fetch only the selected track on demand');
    assert.equal(ttList[0].mode, 'disabled', 'Native track MUST be disabled while independent mode is active');
    assert.equal(ttList[1].mode, 'disabled');
    assert.equal(stageEl.hidden, false);
    assert.equal(stageEl.children.length, 3, 'All 3 simultaneous cues rendered as independent layers');

    // Identical X/Y overlap with zero collision avoidance & deterministic stacking 10 < 11 < 12
    const [layerA, layerB, layerC] = stageEl.children;
    assert.equal(layerA.style.left, '18%');
    assert.equal(layerA.style.top, '24%');
    assert.equal(layerB.style.left, '18%');
    assert.equal(layerB.style.top, '24%');
    assert.equal(layerA.style.zIndex, '10');
    assert.equal(layerB.style.zIndex, '11');
    assert.equal(layerC.style.zIndex, '12');

    // Switch Track A (eligible) -> Track B (legacy unmanaged) => native-fallback, custom cleared, native track 1 showing
    const st2 = await ctrl.selectTrack(1);
    assert.equal(st2.mode, 'native-fallback');
    assert.equal(st2.selectedIndex, 1);
    assert.deepEqual(fetchedUrls, ['/media/assets/sub-vi/content', '/media/assets/sub-en/content']);
    assert.equal(stageEl.hidden, true);
    assert.equal(stageEl.children.length, 0);
    assert.equal(ttList[0].mode, 'disabled');
    assert.equal(ttList[1].mode, 'showing');

    // Switch back Track B -> Track A => CACHE HIT (0 extra network requests!)
    const st3 = await ctrl.selectTrack(0);
    assert.equal(st3.mode, 'independent');
    assert.equal(st3.cacheHitCount, 1);
    assert.equal(fetchedUrls.length, 2, 'Returning to Track A must reuse cached parsed document with 0 extra fetches');
    assert.equal(ttList[0].mode, 'disabled');
    assert.equal(ttList[1].mode, 'disabled');
    assert.equal(stageEl.children.length, 3);

    // Switch Track A -> Off => stage cleared & hidden, all native tracks disabled
    const st4 = await ctrl.selectTrack(-1);
    assert.equal(st4.mode, 'off');
    assert.equal(st4.selectedIndex, -1);
    assert.equal(stageEl.hidden, true);
    assert.equal(stageEl.children.length, 0);
    assert.equal(ttList[0].mode, 'disabled');
    assert.equal(ttList[1].mode, 'disabled');

    ctrl.destroy();
});

test('H7C0B-03: Foreign STYLE, numeric snap-to-lines, and <ruby> tracks fail closed to native-fallback with exclusive native ownership', async () => {
    const cases = [
        { url: '/sub/foreign.vtt', vtt: FOREIGN_STYLE_VTT, expectedReason: 'FOREIGN_STYLE_BLOCK' },
        { url: '/sub/snap.vtt', vtt: SNAP_TO_LINES_VTT, expectedReason: 'UNSUPPORTED_SNAP_TO_LINES' },
        { url: '/sub/ruby.vtt', vtt: RUBY_VTT, expectedReason: 'UNSUPPORTED_INLINE_CONSTRUCTS' }
    ];

    for (const tc of cases) {
        const doc = createFakeDoc();
        const video = doc.createElement('video');
        video.currentTime = 2.0;
        const stageEl = doc.createElement('div');
        doc.body.appendChild(video);
        doc.body.appendChild(stageEl);

        const ttList = createFakeTextTracks([
            { src: tc.url, language: 'vi', label: 'Test', isDefault: true }
        ], doc, video);
        video.textTracks = ttList;

        let nativeFallbackSynced = false;
        const ctrl = PublicSubtitles.createPublicSubtitleController({
            videoEl: video,
            stageEl,
            doc,
            FormatterCore: Core,
            LayerRenderer,
            SubtitlePreferences: SubtitlePrefs,
            getGeometry: () => ({ left: 0, top: 0, width: 640, height: 360 }),
            onNativeFallbackSync: (active) => { if (active) nativeFallbackSynced = true; },
            fetchFn: async () => ({ ok: true, status: 200, text: async () => tc.vtt })
        });

        const st = await ctrl.refreshTracks();
        assert.equal(st.mode, 'native-fallback', `Expected native-fallback for ${tc.url}`);
        assert.ok(st.eligibility.reasons.includes(tc.expectedReason));
        assert.equal(stageEl.hidden, true);
        assert.equal(stageEl.children.length, 0);
        assert.equal(ttList[0].mode, 'showing', 'Selected native track must be showing on fallback');
        assert.equal(nativeFallbackSynced, true);
        ctrl.destroy();
    }
});

test('H7C0B-04: Rapid track switching aborts in-flight requests, fences delayed stale responses, and recovers cleanly from HTTP/parse errors', async () => {
    const doc = createFakeDoc();
    const video = doc.createElement('video');
    video.currentTime = 2.0;
    const stageEl = doc.createElement('div');
    doc.body.appendChild(video);
    doc.body.appendChild(stageEl);

    const ttList = createFakeTextTracks([
        { src: '/sub/slow-a.vtt', language: 'vi', label: 'Slow A', isDefault: false },
        { src: '/sub/fast-b.vtt', language: 'en', label: 'Fast B', isDefault: false },
        { src: '/sub/broken-c.vtt', language: 'ja', label: 'Broken C', isDefault: false },
        { src: '/sub/malformed-d.vtt', language: 'ko', label: 'Malformed D', isDefault: false }
    ], doc, video);
    video.textTracks = ttList;

    const deferredByUrl = {};
    const abortedSignals = [];
    const ctrl = PublicSubtitles.createPublicSubtitleController({
        videoEl: video,
        stageEl,
        doc,
        FormatterCore: Core,
        LayerRenderer,
        SubtitlePreferences: SubtitlePrefs,
        getGeometry: () => ({ left: 0, top: 0, width: 640, height: 360 }),
        fetchFn: (url, opts) => {
            if (opts && opts.signal) {
                opts.signal.addEventListener('abort', () => abortedSignals.push(url));
            }
            return new Promise((resolve, reject) => {
                deferredByUrl[url] = { resolve, reject };
            });
        }
    });
    await ctrl.refreshTracks();

    // Start Track A (slow), then immediately switch to Track B before A resolves
    const pA = ctrl.selectTrack(0);
    assert.equal(ctrl.getMode(), 'loading');
    const pB = ctrl.selectTrack(1);
    assert.ok(abortedSignals.includes('/sub/slow-a.vtt'), 'Switching tracks must abort previous in-flight fetch');

    // Resolve Track B first (eligible)
    deferredByUrl['/sub/fast-b.vtt'].resolve({ ok: true, status: 200, text: async () => AUTHORED_EP1_OVERLAP_VTT });
    const stB = await pB;
    assert.equal(stB.mode, 'independent');
    assert.equal(stB.selectedIndex, 1);

    // Now delayed Track A response arrives late -> MUST be ignored without overwriting Track B!
    deferredByUrl['/sub/slow-a.vtt'].resolve({ ok: true, status: 200, text: async () => LEGACY_UNMANAGED_VTT });
    await pA;
    assert.equal(ctrl.getMode(), 'independent');
    assert.equal(ctrl.getSelectedIndex(), 1);
    assert.ok(ctrl.getState().staleIgnoredCount >= 1);

    // Switch to Track C (HTTP 500 failure) -> graceful native fallback, zero crash
    const pC = ctrl.selectTrack(2);
    deferredByUrl['/sub/broken-c.vtt'].resolve({ ok: false, status: 500, text: async () => 'error' });
    const stC = await pC;
    assert.equal(stC.mode, 'native-fallback');
    assert.equal(stC.fallbackReason, 'HTTP_ERROR');
    assert.equal(ttList[2].mode, 'showing');

    // Switch to Track D (malformed non-WebVTT) -> graceful native fallback
    const pD = ctrl.selectTrack(3);
    deferredByUrl['/sub/malformed-d.vtt'].resolve({ ok: true, status: 200, text: async () => 'NOT A VALID VTT FILE' });
    const stD = await pD;
    assert.equal(stD.mode, 'native-fallback');
    assert.equal(stD.fallbackReason, 'PARSE_ERROR');
    assert.equal(ttList[3].mode, 'showing');

    // Start Track A again, then destroy mid-flight -> aborts and clears cleanly
    const pA2 = ctrl.selectTrack(0);
    ctrl.destroy();
    assert.equal(ctrl.getState().destroyed, true);
    deferredByUrl['/sub/slow-a.vtt'].resolve({ ok: true, status: 200, text: async () => AUTHORED_EP1_OVERLAP_VTT });
    await pA2;
    assert.equal(stageEl.children.length, 0);
});

test('H7C0B-05: Viewer preferences honor Author Style Lock, scale both locked and unlocked cues proportionally (80%/100%/130%), and incur 0 re-fetches', async () => {
    const doc = createFakeDoc();
    const video = doc.createElement('video');
    video.currentTime = 2.0;
    const stageEl = doc.createElement('div');
    doc.body.appendChild(video);
    doc.body.appendChild(stageEl);

    video.textTracks = createFakeTextTracks([
        { src: '/sub/ep1.vtt', language: 'vi', label: 'Tiếng Việt', isDefault: true }
    ], doc, video);

    let fetchCount = 0;
    const ctrl = PublicSubtitles.createPublicSubtitleController({
        videoEl: video,
        stageEl,
        doc,
        FormatterCore: Core,
        LayerRenderer,
        SubtitlePreferences: SubtitlePrefs,
        getGeometry: () => ({ left: 0, top: 0, width: 640, height: 360 }),
        fetchFn: async () => {
            fetchCount++;
            return { ok: true, status: 200, text: async () => AUTHORED_EP1_OVERLAP_VTT };
        }
    });

    try {
        await ctrl.refreshTracks();
        assert.equal(fetchCount, 1);

        // Baseline 100% size on 360px height => 18px
        const [layerA, layerB, layerC] = stageEl.children;
        assert.equal(parseFloat(layerA.style.fontSize), 18);
        assert.equal(parseFloat(layerC.style.fontSize), 18);
        assert.equal(layerB.style.lineHeight, 'normal', 'Explicit default line-height reset preserved');
        assert.equal(layerA.style.lineHeight, '1.05', 'Explicit authored line-height preserved');

        // Apply viewer serif + yellow-dark-bg + large (130%) -> 0 re-fetches!
        ctrl.setViewerPreferences({ size: 'large', font: 'serif', appearance: 'yellow-dark-bg' });
        assert.equal(fetchCount, 1, 'Viewer preference updates must NEVER re-fetch the VTT');
        assert.ok(layerA.style.fontFamily.includes('Charm'), 'Locked Cue A keeps authored Charm font');
        assert.equal(layerA.style.color, '#fef08a', 'Locked Cue A keeps authored gold color');
        assert.equal(layerA.children[0].style.backgroundColor, 'transparent', 'Locked Cue A keeps transparent bg');
        assert.ok(layerC.style.fontFamily.includes('Noto Serif'), 'Unlocked Cue C receives viewer serif font');
        assert.equal(layerC.style.color, '#fde047', 'Unlocked Cue C receives viewer yellow-dark-bg color');
        assert.equal(parseFloat(layerA.style.fontSize), 23.4, 'Locked Cue A scales proportionally to 130%');
        assert.equal(parseFloat(layerC.style.fontSize), 23.4, 'Unlocked Cue C scales proportionally to 130%');
        // Coordinates preserved untouched when viewer preferences change
        assert.equal(layerA.style.left, '18%');
        assert.equal(layerB.style.left, '18%');

        // Apply small (80%) -> 14.4px for both locked and unlocked
        ctrl.setViewerPreferences({ size: 'small', font: 'default', appearance: 'default' });
        assert.equal(parseFloat(layerA.style.fontSize), 14.4);
        assert.equal(parseFloat(layerC.style.fontSize), 14.4);
        assert.equal(fetchCount, 1);
    } finally {
        ctrl.destroy();
    }
});

test('H7C0B-06 & H7C0B-07: ScreenPlayer integration handles Fullscreen, Native Video Fullscreen, Document PiP, Native PiP, and Settings menu sync with zero leaks', async () => {
    const doc = createFakeDoc('main');
    // Stylesheets in head so Document PiP copies them
    for (const href of ['/css/screen/screen.css', '/css/screen/screen-subtitle-fonts.css', '/css/screen/screen-subtitle-layers.css']) {
        const l = doc.createElement('link');
        l.setAttribute('rel', 'stylesheet');
        l.setAttribute('href', href);
        l.href = href;
        doc.head.appendChild(l);
    }

    const wrap = doc.createElement('div');
    wrap.id = 'screenPlayerWrap';
    wrap.className = 'screen-watch-player-wrap';
    wrap.setAttribute('data-entry-id', 'ep1');
    wrap.style.width = '800px';
    wrap.style.height = '450px';
    wrap.clientWidth = 800;
    wrap.clientHeight = 450;

    const video = doc.createElement('video');
    video.id = 'screenWatchVideo';
    video.className = 'screen-watch-video';
    video.videoWidth = 1920;
    video.videoHeight = 1080;
    video.currentTime = 2.0;
    video.paused = true;
    video.requestPictureInPicture = async () => {
        doc.pictureInPictureElement = video;
        video.dispatchEvent({ type: 'enterpictureinpicture' });
    };
    doc.exitPictureInPicture = async () => {
        doc.pictureInPictureElement = null;
        video.dispatchEvent({ type: 'leavepictureinpicture' });
    };

    const ttList = createFakeTextTracks([
        { src: '/media/assets/ep1-vi/content', language: 'vi', label: 'Tiếng Việt', isDefault: true },
        { src: '/media/assets/ep1-en/content', language: 'en', label: 'English', isDefault: false }
    ], doc, video);
    video.textTracks = ttList;

    const stageEl = doc.createElement('div');
    stageEl.id = 'screenWatchSubtitleLayerStage';
    stageEl.className = 'kl-sub-layer-stage screen-watch-subtitle-layer-stage';
    stageEl.hidden = true;

    const errorEl = doc.createElement('div');
    errorEl.id = 'screenPlayerError';
    const pipBtn = doc.createElement('button');
    pipBtn.id = 'screenPlayerPipBtn';
    const fsBtn = doc.createElement('button');
    fsBtn.id = 'screenPlayerFullscreenBtn';
    const subSection = doc.createElement('div');
    subSection.id = 'screenPlayerSubtitleSettings';
    const subOpts = doc.createElement('div');
    subOpts.id = 'screenPlayerSubtitleOptions';

    wrap.appendChild(video);
    wrap.appendChild(stageEl);
    wrap.appendChild(errorEl);
    wrap.appendChild(pipBtn);
    wrap.appendChild(fsBtn);
    wrap.appendChild(subSection);
    wrap.appendChild(subOpts);
    doc.body.appendChild(wrap);

    let fetchCount = 0;
    const player = ScreenPlayer.init(doc, {
        videoSubtitleStage: StageApi,
        subtitlePreferences: SubtitlePrefs,
        publicSubtitles: PublicSubtitles,
        formatterCore: Core,
        layerRenderer: LayerRenderer,
        relativeSizeSupported: false, // Even on browsers without ::-webkit-media-text-track-display!
        subtitleFetchFn: async (url) => {
            fetchCount++;
            return {
                ok: true,
                status: 200,
                text: async () => url.includes('ep1-vi') ? AUTHORED_EP1_OVERLAP_VTT : LEGACY_UNMANAGED_VTT
            };
        }
    });

    // Wait for initial async subtitle fetch
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(player.getSubtitleState().mode, 'independent');
    assert.equal(player.isSubtitleRelativeSizeSupported(), true,
        'Relative size scaling must be enabled in independent mode even when native ::-webkit-media-text-track-display is unsupported');
    assert.equal(ttList[0].mode, 'disabled');
    assert.equal(stageEl.children.length, 3);

    // Settings menu sync: Vietnamese track highlighted as active even though native ttList[0].mode === 'disabled'
    ScreenPlayerHls.renderSubtitleOptions(doc, subSection, subOpts, video, player);
    const activeButtons = subOpts.children.filter((b) => b.classList.contains('is-active'));
    assert.equal(activeButtons.length, 1);
    assert.equal(activeButtons[0].textContent, 'Tiếng Việt');

    // Container fullscreen (doc.fullscreenElement === wrap) keeps independent mode active!
    doc.fullscreenElement = wrap;
    doc.dispatchEvent({ type: 'fullscreenchange' });
    assert.equal(player.getSubtitleState().mode, 'independent');
    assert.equal(player.getSubtitleState().surfaceOverride, null);

    // Native video-element fullscreen (e.g. Safari/iOS webkitDisplayingFullscreen) falls back to native <track>
    doc.fullscreenElement = null;
    video.webkitDisplayingFullscreen = true;
    video.dispatchEvent({ type: 'webkitbeginfullscreen' });
    assert.equal(player.getSubtitleState().mode, 'native-fallback');
    assert.equal(player.getSubtitleState().surfaceOverride, 'native-fullscreen');
    assert.equal(ttList[0].mode, 'showing');
    assert.equal(stageEl.children.length, 0);

    // Exit native video fullscreen -> restores independent mode from cache with 0 extra fetches!
    video.webkitDisplayingFullscreen = false;
    video.dispatchEvent({ type: 'webkitendfullscreen' });
    assert.equal(player.getSubtitleState().mode, 'independent');
    assert.equal(ttList[0].mode, 'disabled');
    assert.equal(stageEl.children.length, 3);
    assert.equal(fetchCount, 1);

    // Native Video PiP enter -> switches cleanly to native fallback; exit -> restores independent from cache
    video.dispatchEvent({ type: 'enterpictureinpicture' });
    assert.equal(player.getSubtitleState().mode, 'native-fallback');
    assert.equal(player.getSubtitleState().surfaceOverride, 'native-pip');
    assert.equal(ttList[0].mode, 'showing');
    assert.equal(stageEl.hidden, true);

    video.dispatchEvent({ type: 'leavepictureinpicture' });
    assert.equal(player.getSubtitleState().mode, 'independent');
    assert.equal(player.getSubtitleState().surfaceOverride, null);
    assert.equal(ttList[0].mode, 'disabled');
    assert.equal(stageEl.children.length, 3);
    assert.equal(fetchCount, 1, 'PiP and fullscreen transitions must incur 0 redundant subtitle fetches');

    // Document PiP reparenting check via StageApi.createDocumentPipController
    const pipDoc = createFakeDoc('pip');
    const pipListeners = {};
    const fakePipWin = {
        document: pipDoc,
        closed: false,
        addEventListener(t, fn) { (pipListeners[t] = pipListeners[t] || []).push(fn); },
        removeEventListener(t, fn) { if (pipListeners[t]) pipListeners[t] = pipListeners[t].filter((f) => f !== fn); },
        close() { this.closed = true; for (const fn of (pipListeners.pagehide || []).slice()) fn(); }
    };
    const fakeMainWin = {
        documentPictureInPicture: { requestWindow: async () => fakePipWin },
        addEventListener() {},
        removeEventListener() {}
    };
    const docPipCtrl = StageApi.createDocumentPipController({
        stageHostEl: wrap,
        videoEl: video,
        stageController: { rebindWindow() {}, scheduleUpdate() {} },
        win: fakeMainWin,
        doc
    });
    const entered = await docPipCtrl.enter();
    assert.equal(entered.mode, 'DOCUMENT_PIP');
    assert.equal(stageEl.ownerDocument, pipDoc, 'Independent subtitle stage reparents cleanly into Document PiP');
    const copiedHrefs = pipDoc.head.children.map((c) => c.href);
    assert.ok(copiedHrefs.includes('/css/screen/screen-subtitle-layers.css'), 'Document PiP copies screen-subtitle-layers.css');
    assert.ok(copiedHrefs.includes('/css/screen/screen-subtitle-fonts.css'), 'Document PiP copies screen-subtitle-fonts.css');
    // Re-rendering inside Document PiP creates nodes owned by pipDoc cleanly
    player.setSubtitlePreferences({ size: 'large' }, false);
    assert.equal(stageEl.children.length, 3);
    assert.equal(stageEl.children[0].ownerDocument, pipDoc);
    await docPipCtrl.exit();
    assert.equal(stageEl.ownerDocument, doc, 'Exiting Document PiP restores stage to main document');
    docPipCtrl.destroy();

    player.destroy();
    assert.equal(stageEl.children.length, 0);
    assert.equal(player.getSubtitleState(), null);
});

test('H7C0B-08: 1,500-cue overlapping episode handles seeks, buffering/stalled/playing, playbackRate, and clean teardown', async () => {
    const lines = [
        'WEBVTT',
        '',
        'NOTE kiemlai-independent-layers-v1',
        '',
        '00:00:00.000 --> 00:45:00.000 line:10%,start position:8%,line-left align:start size:35%',
        'Ghi chú xuyên tập 1500 câu',
        ''
    ];
    for (let i = 1; i < 1500; i++) {
        const sMs = i * 1500;
        const eMs = sMs + 1300;
        const fmt = (ms) => {
            const h = String(Math.floor(ms / 3600000)).padStart(2, '0');
            const m = String(Math.floor((ms % 3600000) / 60000)).padStart(2, '0');
            const s = String(Math.floor((ms % 60000) / 1000)).padStart(2, '0');
            const r = String(ms % 1000).padStart(3, '0');
            return `${h}:${m}:${s}.${r}`;
        };
        lines.push(`${fmt(sMs)} --> ${fmt(eMs)} line:88%,end position:50% align:center size:88%`, `Lời thoại #${i}`, '');
    }
    const bigVtt = lines.join('\n');

    const doc = createFakeDoc();
    const video = doc.createElement('video');
    video.currentTime = 1.0;
    video.paused = false;
    video.ended = false;
    video.playbackRate = 1.5;
    const stageEl = doc.createElement('div');
    doc.body.appendChild(video);
    doc.body.appendChild(stageEl);
    video.textTracks = createFakeTextTracks([
        { src: '/sub/1500.vtt', language: 'vi', label: '1500 cues', isDefault: true }
    ], doc, video);

    const t0 = performance.now();
    const ctrl = PublicSubtitles.createPublicSubtitleController({
        videoEl: video,
        stageEl,
        doc,
        FormatterCore: Core,
        LayerRenderer,
        SubtitlePreferences: SubtitlePrefs,
        getGeometry: () => ({ left: 0, top: 0, width: 640, height: 360 }),
        fetchFn: async () => ({ ok: true, status: 200, text: async () => bigVtt })
    });
    try {
        const st = await ctrl.refreshTracks();
        assert.equal(st.mode, 'independent');

        // 40 seeks across full 45-minute episode (forward & backward)
        for (let k = 0; k < 40; k++) {
            video.currentTime = ((k * 73) % 2200) + 0.2;
            video.dispatchEvent({ type: 'seeked' });
        }
        const elapsedMs = performance.now() - t0;
        assert.ok(elapsedMs < 600, `1,500-cue load + 40 seeks must stay fast (got ${elapsedMs.toFixed(1)}ms)`);
        assert.ok(stageEl.children.length >= 1 && stageEl.children.length <= 3, `Bounded active DOM expected (got ${stageEl.children.length})`);
        assert.equal(ctrl.getState().boundaryTimerActive, true);

        // Buffering / waiting pauses boundary timer; playing re-arms it
        video.dispatchEvent({ type: 'waiting' });
        assert.equal(ctrl.getState().boundaryTimerActive, false, 'Buffering waiting event must pause boundary timer');
        video.dispatchEvent({ type: 'playing' });
        assert.equal(ctrl.getState().boundaryTimerActive, true, 'Playing event must re-arm boundary timer');
    } finally {
        ctrl.destroy();
    }
    assert.equal(ctrl.getState().boundaryTimerActive, false);
    assert.equal(ctrl.getState().cacheSize, 0);
    assert.equal(stageEl.children.length, 0);
    assert.equal((video._listeners.timeupdate || []).length, 0);
});

test('H7C0B-B01: External reactivation of the same selected native TextTrack enforces single-path exclusivity without loops or extra fetches', async () => {
    const doc = createFakeDoc();
    const video = doc.createElement('video');
    video.currentTime = 2.0;
    video.paused = true;
    const stageEl = doc.createElement('div');
    stageEl.id = 'screenWatchSubtitleLayerStage';
    doc.body.appendChild(video);
    doc.body.appendChild(stageEl);

    const ttList = createFakeTextTracks([
        { src: '/media/assets/sub-vi/content', language: 'vi', label: 'Tiếng Việt', isDefault: true },
        { src: '/media/assets/sub-en/content', language: 'en', label: 'English', isDefault: false }
    ], doc, video);
    video.textTracks = ttList;

    let fetchCount = 0;
    const ctrl = PublicSubtitles.createPublicSubtitleController({
        videoEl: video,
        stageEl,
        doc,
        FormatterCore: Core,
        LayerRenderer,
        SubtitlePreferences: SubtitlePrefs,
        getGeometry: () => ({ left: 0, top: 0, width: 640, height: 360 }),
        fetchFn: async (url) => {
            fetchCount++;
            return {
                ok: true,
                status: 200,
                text: async () => url.includes('sub-vi') ? AUTHORED_EP1_OVERLAP_VTT : LEGACY_UNMANAGED_VTT
            };
        }
    });

    try {
        await ctrl.refreshTracks();
        assert.equal(ctrl.getMode(), 'independent');
        assert.equal(stageEl.children.length, 3);
        assert.equal(stageEl.hidden, false);
        assert.equal(ttList[0].mode, 'disabled');
        assert.equal(fetchCount, 1);

        // Exact reproduced scenario: external code/browser sets selected native track back to 'showing' and dispatches 'change'
        ttList[0].mode = 'showing';
        ttList.dispatchEvent({ type: 'change' });

        assert.equal(ctrl.getMode(), 'independent', 'Independent mode stays active');
        assert.equal(ttList[0].mode, 'disabled', 'Selected native TextTrack MUST be re-disabled so native and custom layers never both show');
        assert.equal(stageEl.hidden, false);
        assert.equal(stageEl.children.length, 3);
        assert.equal(fetchCount, 1, 'Reconciling same-track native reactivation must incur 0 extra fetches');

        // Simulated browser async 'change' echo after disabling -> no feedback loop or Off transition
        ttList.dispatchEvent({ type: 'change' });
        assert.equal(ctrl.getMode(), 'independent');
        assert.equal(ttList[0].mode, 'disabled');
        assert.equal(stageEl.children.length, 3);

        // External selection of a DIFFERENT track still switches cleanly
        ttList[1].mode = 'showing';
        ttList.dispatchEvent({ type: 'change' });
        await new Promise((r) => setTimeout(r, 20));
        assert.equal(ctrl.getSelectedIndex(), 1);
        assert.equal(ctrl.getMode(), 'native-fallback');
        assert.equal(ttList[1].mode, 'showing');
        assert.equal(stageEl.hidden, true);
        assert.equal(stageEl.children.length, 0);

        // Native surface override still permits selected native TextTrack to remain 'showing'
        await ctrl.selectTrack(0);
        assert.equal(ctrl.getMode(), 'independent');
        assert.equal(ttList[0].mode, 'disabled');
        ctrl.setSurfaceOverride('native-pip');
        assert.equal(ctrl.getMode(), 'native-fallback');
        assert.equal(ttList[0].mode, 'showing');
        ttList.dispatchEvent({ type: 'change' });
        assert.equal(ttList[0].mode, 'showing', 'Legitimate native-pip surface override keeps native track showing');
        assert.equal(stageEl.hidden, true);
    } finally {
        ctrl.destroy();
    }
});

test('H7C0B-B02: Removing or replacing a track while fetch or response body is pending fences stale responses and never resurrects layers', async () => {
    // Part 1: Exact reproduced final-track removal while fetch is pending (even when fetch ignores AbortSignal)
    const doc = createFakeDoc();
    const video = doc.createElement('video');
    video.currentTime = 2.0;
    video.paused = true;
    const stageEl = doc.createElement('div');
    stageEl.id = 'screenWatchSubtitleLayerStage';
    doc.body.appendChild(video);
    doc.body.appendChild(stageEl);

    const ttList = createFakeTextTracks([
        { src: '/media/assets/track-a/content', language: 'vi', label: 'Track A', isDefault: true }
    ], doc, video);
    video.textTracks = ttList;

    let resolveFetchA;
    let abortedA = false;
    const ctrl = PublicSubtitles.createPublicSubtitleController({
        videoEl: video,
        stageEl,
        doc,
        FormatterCore: Core,
        LayerRenderer,
        SubtitlePreferences: SubtitlePrefs,
        getGeometry: () => ({ left: 0, top: 0, width: 640, height: 360 }),
        fetchFn: (_url, opts) => {
            if (opts && opts.signal) {
                opts.signal.addEventListener('abort', () => { abortedA = true; });
            }
            // Deliberately resolve even after abort to verify token fencing independent of AbortController
            return new Promise((resolve) => { resolveFetchA = resolve; });
        }
    });

    try {
        const pendingRefresh = ctrl.refreshTracks();
        assert.equal(ctrl.getMode(), 'loading');

        // Remove the <track> element and TextTrack from video, then dispatch removetrack
        while (video.children.length > 0) video.removeChild(video.children[0]);
        ttList.length = 0;
        ttList.dispatchEvent({ type: 'removetrack' });

        assert.equal(abortedA, true, 'Removing active loading track must abort its pending fetch');
        assert.equal(ctrl.getMode(), 'off');
        assert.equal(ctrl.getSelectedIndex(), -1);
        assert.equal(stageEl.hidden, true);
        assert.equal(stageEl.children.length, 0);

        // Now resolve the stale deferred response with valid authored WebVTT -> MUST NOT resurrect layers!
        resolveFetchA({ ok: true, status: 200, text: async () => AUTHORED_EP1_OVERLAP_VTT });
        await pendingRefresh;

        assert.equal(ctrl.getMode(), 'off', 'Stale response after final track removal must keep mode=off');
        assert.equal(ctrl.getSelectedIndex(), -1);
        assert.equal(stageEl.hidden, true, 'Stage must remain hidden after stale response');
        assert.equal(stageEl.children.length, 0, 'Zero stale layers may resurrect after track removal');
        assert.ok(ctrl.getState().staleIgnoredCount >= 1);
    } finally {
        ctrl.destroy();
    }

    // Part 2: Delayed resp.text() body completion fenced after track removal & track replacement at same index 0
    const doc2 = createFakeDoc();
    const video2 = doc2.createElement('video');
    video2.currentTime = 2.0;
    const stageEl2 = doc2.createElement('div');
    doc2.body.appendChild(video2);
    doc2.body.appendChild(stageEl2);

    const ttList2 = createFakeTextTracks([
        { src: '/media/assets/asset-v1/content', language: 'vi', label: 'Tiếng Việt', isDefault: true }
    ], doc2, video2);
    video2.textTracks = ttList2;

    let resolveBodyV1;
    let bodyFetchCalls = [];
    const ctrl2 = PublicSubtitles.createPublicSubtitleController({
        videoEl: video2,
        stageEl: stageEl2,
        doc: doc2,
        FormatterCore: Core,
        LayerRenderer,
        SubtitlePreferences: SubtitlePrefs,
        getGeometry: () => ({ left: 0, top: 0, width: 640, height: 360 }),
        fetchFn: async (url) => {
            bodyFetchCalls.push(url);
            if (url.includes('asset-v1')) {
                return {
                    ok: true,
                    status: 200,
                    text: () => new Promise((resolve) => { resolveBodyV1 = resolve; })
                };
            }
            return { ok: true, status: 200, text: async () => LEGACY_UNMANAGED_VTT };
        }
    });

    try {
        const pV1 = ctrl2.refreshTracks();
        await new Promise((r) => setTimeout(r, 10)); // wait for response headers to resolve, body still pending

        // Replace track at index 0 with a DIFFERENT asset URL (asset-v2, legacy unmanaged)
        while (video2.children.length > 0) video2.removeChild(video2.children[0]);
        ttList2.length = 0;
        const replacedTracks = createFakeTextTracks([
            { src: '/media/assets/asset-v2/content', language: 'vi', label: 'Tiếng Việt', isDefault: true }
        ], doc2, video2);
        ttList2.push(replacedTracks[0]);
        ttList2.dispatchEvent({ type: 'addtrack' });
        await new Promise((r) => setTimeout(r, 20));

        // Now resolve delayed v1 body -> MUST be fenced and MUST NOT overwrite replaced v2!
        resolveBodyV1(AUTHORED_EP1_OVERLAP_VTT);
        await pV1;

        assert.equal(ctrl2.getMode(), 'native-fallback', 'Replaced asset-v2 (legacy) must NOT be overwritten by stale asset-v1 body');
        assert.equal(ctrl2.getSelectedIndex(), 0);
        assert.equal(ctrl2.getState().selectedTrack.src, '/media/assets/asset-v2/content');
        assert.equal(stageEl2.hidden, true);
        assert.equal(stageEl2.children.length, 0);
        assert.deepEqual(bodyFetchCalls, ['/media/assets/asset-v1/content', '/media/assets/asset-v2/content']);
    } finally {
        ctrl2.destroy();
    }

    // Part 3: Reordering tracks preserves selected track identity by src with 0 extra fetches
    const doc3 = createFakeDoc();
    const video3 = doc3.createElement('video');
    video3.currentTime = 2.0;
    const stageEl3 = doc3.createElement('div');
    doc3.body.appendChild(video3);
    doc3.body.appendChild(stageEl3);

    const ttList3 = createFakeTextTracks([
        { src: '/media/assets/reorder-vi/content', language: 'vi', label: 'Tiếng Việt', isDefault: true },
        { src: '/media/assets/reorder-en/content', language: 'en', label: 'English', isDefault: false }
    ], doc3, video3);
    video3.textTracks = ttList3;

    let reorderFetches = 0;
    const ctrl3 = PublicSubtitles.createPublicSubtitleController({
        videoEl: video3,
        stageEl: stageEl3,
        doc: doc3,
        FormatterCore: Core,
        LayerRenderer,
        SubtitlePreferences: SubtitlePrefs,
        getGeometry: () => ({ left: 0, top: 0, width: 640, height: 360 }),
        fetchFn: async () => {
            reorderFetches++;
            return { ok: true, status: 200, text: async () => AUTHORED_EP1_OVERLAP_VTT };
        }
    });

    try {
        await ctrl3.refreshTracks();
        assert.equal(ctrl3.getSelectedIndex(), 0);
        assert.equal(ctrl3.getMode(), 'independent');
        assert.equal(reorderFetches, 1);

        // Reorder track list: English at index 0, Vietnamese at index 1
        while (video3.children.length > 0) video3.removeChild(video3.children[0]);
        ttList3.length = 0;
        const reordered = createFakeTextTracks([
            { src: '/media/assets/reorder-en/content', language: 'en', label: 'English', isDefault: false },
            { src: '/media/assets/reorder-vi/content', language: 'vi', label: 'Tiếng Việt', isDefault: true }
        ], doc3, video3);
        reordered.forEach((t) => ttList3.push(t));
        await ctrl3.refreshTracks({ preserveOff: true });

        assert.equal(ctrl3.getSelectedIndex(), 1, 'Reordering must follow selected track by asset src, not old index 0');
        assert.equal(ctrl3.getMode(), 'independent');
        assert.equal(reorderFetches, 1, 'Reordering existing active track must incur 0 extra fetches');
    } finally {
        ctrl3.destroy();
    }
});
