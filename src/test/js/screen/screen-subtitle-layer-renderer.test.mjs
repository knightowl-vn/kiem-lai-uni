import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const Core = require('../../../main/resources/static/js/screen/screen-webvtt-formatter-core.js');
const EditingCore = require('../../../main/resources/static/js/screen/screen-webvtt-editing-core.js');
const LayerRenderer = require('../../../main/resources/static/js/screen/screen-subtitle-layer-renderer.js');
const Prefs = require('../../../main/resources/static/js/screen/screen-subtitle-preferences.js');
const StageApi = require('../../../main/resources/static/js/screen/screen-video-subtitle-stage.js');
const AdminFormatter = require('../../../main/resources/static/js/screen/screen-admin-subtitle-formatter.js');

const EP1_THREE_CUE_VTT = [
    'WEBVTT',
    '',
    '00:04:17.000 --> 00:04:19.500 line:24%,start position:12%,line-left align:start size:34%',
    'Trần',
    '<b>Bình</b>',
    'An',
    '',
    '00:04:17.000 --> 00:04:19.500 line:48%,start position:12%,line-left align:start size:38%',
    'Thiếu',
    'niên',
    'tiểu',
    'trấn',
    '',
    '00:04:17.000 --> 00:04:19.500 line:88%,end position:50% align:center size:88%',
    'Kiếm khí dài ba vạn dặm &amp; <i>Ninh Diêu</i> nhìn về phương xa.',
    ''
].join('\n');

function createFakeClassList(el) {
    function readSet() {
        return new Set(String(el.className || '').split(/\s+/).filter(Boolean));
    }
    return {
        add(...names) { const s = readSet(); names.forEach((n) => n && s.add(n)); el.className = Array.from(s).join(' '); },
        remove(...names) { const s = readSet(); names.forEach((n) => s.delete(n)); el.className = Array.from(s).join(' '); },
        contains(n) { return readSet().has(n); },
        toggle(n, force) {
            const s = readSet();
            if (force === undefined) {
                if (s.has(n)) { s.delete(n); el.className = Array.from(s).join(' '); return false; }
                s.add(n); el.className = Array.from(s).join(' '); return true;
            }
            if (force) s.add(n); else s.delete(n);
            el.className = Array.from(s).join(' ');
            return !!force;
        }
    };
}

function createFakeNode(tagName, id = '') {
    const el = {
        tagName: String(tagName || 'div').toUpperCase(),
        nodeType: tagName === '#text' ? 3 : (tagName === '#fragment' ? 11 : 1),
        id,
        value: '',
        checked: false,
        indeterminate: false,
        disabled: false,
        hidden: false,
        className: '',
        textContent: '',
        nodeValue: '',
        style: {},
        attrs: {},
        children: [],
        parentNode: null,
        _listeners: {},
        setAttribute(k, v) {
            this.attrs[k] = String(v);
            if (k === 'id') this.id = String(v);
            if (k === 'class') this.className = String(v);
        },
        getAttribute(k) { return Object.prototype.hasOwnProperty.call(this.attrs, k) ? this.attrs[k] : null; },
        removeAttribute(k) { delete this.attrs[k]; },
        appendChild(child) {
            if (!child) return child;
            if (child.nodeType === 11) {
                const moved = child.children.slice();
                child.children.length = 0;
                for (const m of moved) this.appendChild(m);
                return child;
            }
            if (child.parentNode && child.parentNode !== this && typeof child.parentNode.removeChild === 'function') {
                child.parentNode.removeChild(child);
            }
            child.parentNode = this;
            this.children.push(child);
            return child;
        },
        removeChild(child) {
            const idx = this.children.indexOf(child);
            if (idx >= 0) {
                this.children.splice(idx, 1);
                child.parentNode = null;
            }
            return child;
        },
        replaceChildren(...nodes) {
            for (const c of this.children) c.parentNode = null;
            this.children.length = 0;
            for (const n of nodes) this.appendChild(n);
        },
        addEventListener(type, fn) {
            if (!this._listeners[type]) this._listeners[type] = [];
            this._listeners[type].push(fn);
        },
        removeEventListener(type, fn) {
            if (!this._listeners[type]) return;
            this._listeners[type] = this._listeners[type].filter((f) => f !== fn);
        },
        dispatchEvent(ev) {
            const e = Object.assign({ preventDefault() {}, stopPropagation() {}, target: this }, ev);
            for (const fn of (this._listeners[e.type] || []).slice()) fn(e);
        },
        querySelectorAll(sel) {
            const out = [];
            const walk = (node) => {
                for (const c of (node.children || [])) {
                    if (sel === 'track' && c.tagName === 'TRACK') out.push(c);
                    else if (sel.startsWith('[data-') && c.getAttribute(sel.slice(1, -1)) !== null) out.push(c);
                    else if (sel.startsWith('.') && String(c.className || '').split(/\s+/).includes(sel.slice(1))) out.push(c);
                    walk(c);
                }
            };
            walk(this);
            return out;
        },
        contains(other) {
            let cur = other;
            while (cur) {
                if (cur === this) return true;
                cur = cur.parentNode;
            }
            return false;
        },
        focus() {},
        setPointerCapture() {},
        releasePointerCapture() {},
        getBoundingClientRect() {
            // Compute deterministic layout rect from CSS percentage/pixel styles relative to parent stage
            if (this.className && this.className.includes('kl-sub-layer') && !this.className.includes('kl-sub-layer-stage')) {
                const parentRect = this.parentNode && typeof this.parentNode.getBoundingClientRect === 'function'
                    ? this.parentNode.getBoundingClientRect()
                    : { left: 0, top: 0, width: 640, height: 360 };
                const leftPct = parseFloat(this.style.left);
                const topPct = parseFloat(this.style.top);
                const ax = parentRect.left + (Number.isFinite(leftPct) ? (leftPct / 100) * parentRect.width : 0);
                const ay = parentRect.top + (Number.isFinite(topPct) ? (topPct / 100) * parentRect.height : 0);
                const w = 84;
                const h = 48;
                const hAnchor = this.getAttribute('data-h-anchor') || 'center';
                const vAnchor = this.getAttribute('data-v-anchor') || 'end';
                const l = hAnchor === 'line-left' ? ax : (hAnchor === 'line-right' ? ax - w : ax - w / 2);
                const t = vAnchor === 'start' ? ay : (vAnchor === 'center' ? ay - h / 2 : ay - h);
                return { left: l, top: t, width: w, height: h, right: l + w, bottom: t + h };
            }
            const l = parseFloat(this.style.left) || 0;
            const t = parseFloat(this.style.top) || 0;
            const w = parseFloat(this.style.width) || 640;
            const h = parseFloat(this.style.height) || 360;
            return { left: l, top: t, width: w, height: h, right: l + w, bottom: t + h };
        }
    };
    el.classList = createFakeClassList(el);
    return el;
}

function createFakeDoc() {
    const byId = new Map();
    const doc = {
        hidden: false,
        activeElement: null,
        body: createFakeNode('body'),
        _listeners: {},
        createElement(tag) { return createFakeNode(tag); },
        createTextNode(text) {
            const n = createFakeNode('#text');
            n.nodeValue = String(text);
            n.textContent = String(text);
            return n;
        },
        createDocumentFragment() { return createFakeNode('#fragment'); },
        getElementById(id) { return byId.get(id) || null; },
        addEventListener(type, fn) {
            if (!this._listeners[type]) this._listeners[type] = [];
            this._listeners[type].push(fn);
        },
        removeEventListener(type, fn) {
            if (!this._listeners[type]) return;
            this._listeners[type] = this._listeners[type].filter((f) => f !== fn);
        },
        register(tag, id) {
            const el = createFakeNode(tag, id);
            byId.set(id, el);
            return el;
        },
        byId
    };
    return doc;
}

function collectPlainText(node) {
    if (!node) return '';
    if (node.nodeType === 3) return node.nodeValue || '';
    if (node.tagName === 'BR') return '\n';
    return (node.children || []).map(collectPlainText).join('');
}

function collectElementTags(node, out = []) {
    if (!node) return out;
    if (node.nodeType === 1) out.push(node.tagName);
    for (const c of (node.children || [])) collectElementTags(c, out);
    return out;
}

function createAdminLayerHarness(vttText = EP1_THREE_CUE_VTT) {
    const doc = createFakeDoc();
    const ids = [
        ['div', 'subtitleFormatterModal'],
        ['div', 'hybridTracksSection'],
        ['h2', 'vttFmtTitle'],
        ['div', 'vttFmtBadges'],
        ['span', 'vttFmtDraftStatus'],
        ['div', 'vttFmtAlert'],
        ['div', 'vttFmtConflictBox'],
        ['button', 'vttFmtConflictReloadBtn'],
        ['div', 'vttFmtDraftRecoveryBox'],
        ['strong', 'vttFmtDraftRecoveryTitle'],
        ['div', 'vttFmtDraftRecoveryMsg'],
        ['div', 'vttFmtDraftSelectWrap'],
        ['select', 'vttFmtDraftSelect'],
        ['button', 'vttFmtDraftRestoreBtn'],
        ['button', 'vttFmtDraftForkBtn'],
        ['button', 'vttFmtDraftTakeoverBtn'],
        ['button', 'vttFmtDraftBackupStoredBtn'],
        ['button', 'vttFmtDraftDiscardBtn'],
        ['button', 'vttFmtDraftDismissBtn'],
        ['div', 'vttFmtNewMetaBar'],
        ['input', 'vttFmtNewLangInput'],
        ['input', 'vttFmtNewLabelInput'],
        ['select', 'vttFmtNewAccessSelect'],
        ['input', 'vttFmtNewOrderInput'],
        ['input', 'vttFmtNewDefaultCheckbox'],
        ['button', 'vttFmtCloseBtn'],
        ['button', 'vttFmtCancelBtn'],
        ['button', 'vttFmtUndoBtn'],
        ['button', 'vttFmtRedoBtn'],
        ['div', 'vttFmtPreviewStageBox'],
        ['div', 'vttFmtVideoViewport'],
        ['div', 'vttFmtPreviewControls'],
        ['button', 'vttFmtPlayPauseBtn'],
        ['input', 'vttFmtSeekSlider'],
        ['span', 'vttFmtTimeDisplay'],
        ['button', 'vttFmtMuteBtn'],
        ['button', 'vttFmtPipBtn'],
        ['button', 'vttFmtFullscreenBtn'],
        ['video', 'vttFmtPreviewVideo'],
        ['div', 'vttFmtSubtitleLayerStage'],
        ['div', 'vttFmtPreviewStatus'],
        ['button', 'vttFmtSeekBackBtn'],
        ['button', 'vttFmtSeekFwdBtn'],
        ['button', 'vttFmtSeekSelectedCueBtn'],
        ['button', 'vttFmtVisualPosToggle'],
        ['div', 'vttFmtVisualPosBar'],
        ['span', 'vttFmtVisualPosTarget'],
        ['span', 'vttFmtVisualPosReadout'],
        ['input', 'vttFmtPosSnapToggle'],
        ['button', 'vttFmtVisualPosSeekCueBtn'],
        ['button', 'vttFmtVisualPosCycleLayerBtn'],
        ['span', 'vttFmtVisualPosWarn'],
        ['div', 'vttFmtPositionOverlay'],
        ['div', 'vttFmtPosFrame'],
        ['div', 'vttFmtPosGuides'],
        ['div', 'vttFmtPosPeerLayer'],
        ['div', 'vttFmtPosHandle'],
        ['span', 'vttFmtPosHandleTag'],
        ['span', 'vttFmtPosHandleDot'],
        ['span', 'vttFmtCueCount'],
        ['span', 'vttFmtOverlapSummaryBadge'],
        ['button', 'vttFmtAddCueBeforeBtn'],
        ['button', 'vttFmtAddCueAfterBtn'],
        ['button', 'vttFmtAddCueAtPlayheadBtn'],
        ['button', 'vttFmtDeleteCueBtn'],
        ['input', 'vttFmtFollowPlaybackToggle'],
        ['span', 'vttFmtFollowStatusBadge'],
        ['button', 'vttFmtResumeFollowBtn'],
        ['span', 'vttFmtSelectionCountBadge'],
        ['button', 'vttFmtSelectAllCuesBtn'],
        ['button', 'vttFmtClearSelectionBtn'],
        ['div', 'vttFmtCueNavBar'],
        ['button', 'vttFmtCuePagePrevBtn'],
        ['button', 'vttFmtCuePageNextBtn'],
        ['span', 'vttFmtCueWindowInfo'],
        ['input', 'vttFmtCueJumpInput'],
        ['button', 'vttFmtCueJumpBtn'],
        ['div', 'vttFmtCueList'],
        ['input', 'vttFmtScopeTrack'],
        ['input', 'vttFmtScopeCue'],
        ['span', 'vttFmtScopeCueLabel'],
        ['input', 'vttFmtScopeBatch'],
        ['span', 'vttFmtScopeBatchLabel'],
        ['div', 'vttFmtBatchSummaryBar'],
        ['span', 'vttFmtBatchSummaryText'],
        ['button', 'vttFmtBatchResetFormattingBtn'],
        ['div', 'vttFmtPresets'],
        ['select', 'vttFmtFontFamily'],
        ['div', 'vttFmtFontPreview'],
        ['div', 'vttFmtFontPreviewText'],
        ['input', 'vttFmtLineHeight'],
        ['span', 'vttFmtLineHeightValue'],
        ['button', 'vttFmtLineHeightResetBtn'],
        ['input', 'vttFmtFontSize'],
        ['span', 'vttFmtFontSizeValue'],
        ['input', 'vttFmtBold'],
        ['input', 'vttFmtItalic'],
        ['input', 'vttFmtUnderline'],
        ['input', 'vttFmtAuthorLock'],
        ['span', 'vttFmtAuthorLockMixedTag'],
        ['input', 'vttFmtColor'],
        ['span', 'vttFmtColorMixedTag'],
        ['input', 'vttFmtBgColor'],
        ['span', 'vttFmtBgColorMixedTag'],
        ['input', 'vttFmtBgOpacity'],
        ['span', 'vttFmtBgOpacityValue'],
        ['select', 'vttFmtShadowMode'],
        ['select', 'vttFmtPlacementPreset'],
        ['input', 'vttFmtLine'],
        ['input', 'vttFmtLineNum'],
        ['span', 'vttFmtLineValue'],
        ['select', 'vttFmtLineAlign'],
        ['input', 'vttFmtPosition'],
        ['input', 'vttFmtPositionNum'],
        ['span', 'vttFmtPositionValue'],
        ['select', 'vttFmtPositionAlign'],
        ['input', 'vttFmtWidth'],
        ['input', 'vttFmtWidthNum'],
        ['span', 'vttFmtWidthValue'],
        ['select', 'vttFmtAlign'],
        ['div', 'vttFmtQuickAnchors'],
        ['div', 'vttFmtPlacementError'],
        ['div', 'vttFmtSelectedCueBox'],
        ['span', 'vttFmtSelectedCueTiming'],
        ['span', 'vttFmtSelectedCueOverlapWarn'],
        ['input', 'vttFmtCueStartInput'],
        ['input', 'vttFmtCueEndInput'],
        ['button', 'vttFmtCueStartMinusBtn'],
        ['button', 'vttFmtCueStartPlusBtn'],
        ['button', 'vttFmtCueEndMinusBtn'],
        ['button', 'vttFmtCueEndPlusBtn'],
        ['button', 'vttFmtSetStartFromPlayheadBtn'],
        ['button', 'vttFmtSetEndFromPlayheadBtn'],
        ['button', 'vttFmtApplyTimingBtn'],
        ['div', 'vttFmtCueTimingError'],
        ['textarea', 'vttFmtCueLineBreakInput'],
        ['div', 'vttFmtCueLineBreakError'],
        ['button', 'vttFmtApplyCueTextBtn'],
        ['button', 'vttFmtApplyLineBreakBtn'],
        ['button', 'vttFmtSoftWrapBtn'],
        ['button', 'vttFmtResetLineBreakBtn'],
        ['button', 'vttFmtClearCueOverrideBtn'],
        ['button', 'vttFmtImportBtn'],
        ['input', 'vttFmtImportFileInput'],
        ['button', 'vttFmtExportBtn'],
        ['button', 'vttFmtBackupExportBtn'],
        ['button', 'vttFmtBackupImportBtn'],
        ['input', 'vttFmtBackupImportInput'],
        ['button', 'vttFmtResetDefaultBtn'],
        ['button', 'vttFmtRestoreOriginalBtn'],
        ['button', 'vttFmtSaveBtn']
    ];
    for (const [tag, id] of ids) doc.register(tag, id);

    const viewport = doc.getElementById('vttFmtVideoViewport');
    const video = doc.getElementById('vttFmtPreviewVideo');
    const layerStage = doc.getElementById('vttFmtSubtitleLayerStage');
    const posOverlay = doc.getElementById('vttFmtPositionOverlay');
    const posFrame = doc.getElementById('vttFmtPosFrame');
    const posHandle = doc.getElementById('vttFmtPosHandle');
    const posHandleTag = doc.getElementById('vttFmtPosHandleTag');
    const posHandleDot = doc.getElementById('vttFmtPosHandleDot');
    const posPeerLayer = doc.getElementById('vttFmtPosPeerLayer');
    const posGuides = doc.getElementById('vttFmtPosGuides');

    viewport.style.width = '640px';
    viewport.style.height = '360px';
    viewport.clientWidth = 640;
    viewport.clientHeight = 360;
    video.videoWidth = 1920;
    video.videoHeight = 1080;
    video.currentTime = 257.5; // 00:04:17.500 (inside Episode 1 scene)
    video.duration = 1200;
    video.paused = true;
    video.ended = false;
    video.playbackRate = 1;
    video.pause = () => { video.paused = true; };
    video.play = () => { video.paused = false; return Promise.resolve(); };
    video.load = () => {};

    posHandle.appendChild(posHandleTag);
    posHandle.appendChild(posHandleDot);
    posFrame.appendChild(posGuides);
    posFrame.appendChild(posPeerLayer);
    posFrame.appendChild(posHandle);
    posOverlay.appendChild(posFrame);
    viewport.appendChild(video);
    viewport.appendChild(layerStage);
    viewport.appendChild(posOverlay);

    let postCount = 0;
    let draftWrites = 0;
    const fakeDraftStore = {
        getDraft: async () => ({ ok: true, found: false }),
        listEntryDrafts: async () => ({ ok: true, drafts: [] }),
        putDraft: async () => { draftWrites++; return { ok: true, saved: true }; },
        deleteDraft: async () => ({ ok: true, deleted: true }),
        close: () => {}
    };
    const fakePresetStore = {
        listPresets: async () => ({ ok: true, presets: [] }),
        close: () => {}
    };

    const win = {
        confirm: () => true,
        addEventListener() {},
        removeEventListener() {},
        getComputedStyle: () => ({ borderLeftWidth: '0', borderRightWidth: '0', borderTopWidth: '0', borderBottomWidth: '0', paddingLeft: '0', paddingRight: '0', paddingTop: '0', paddingBottom: '0', objectPosition: '50% 50%' }),
        requestAnimationFrame: (fn) => { fn(); return 1; },
        cancelAnimationFrame: () => {}
    };

    const controller = AdminFormatter.initSubtitleFormatterModal({
        doc,
        win,
        tracksApi: '/admin/api/tracks',
        titleId: 'title-1',
        entryId: 'entry-1',
        accountId: 'admin-1',
        autosaveDebounceMs: 10,
        autosaveMaxWaitMs: 25,
        draftStore: fakeDraftStore,
        presetStore: fakePresetStore,
        LayerRenderer,
        getCsrfHeaders: () => ({}),
        fetchFn: async (url, opts) => {
            if (opts && opts.method === 'POST') postCount++;
            if (String(url).includes('/preview-playback')) {
                return { ok: true, status: 200, json: async () => ({ available: true, mode: 'MP4', mp4Url: '/video.mp4' }) };
            }
            return { ok: true, status: 200, text: async () => vttText };
        }
    });

    return {
        doc,
        win,
        video,
        viewport,
        layerStage,
        posFrame,
        posHandle,
        controller,
        getPostCount: () => postCount,
        getDraftWrites: () => draftWrites
    };
}

test('H7C0A-01: Track eligibility contract distinguishes Studio vs conservative Public Watch policies and rejects unsupported constructs', () => {
    const managedVtt = 'WEBVTT\n\nSTYLE\n/* kiemlai-vtt-formatter-v1 */\n::cue { color: #ffffff; }\n\n00:00:01.000 --> 00:00:03.000\nXin chào\n';
    const plainLegacyVtt = 'WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nDiễn thoại cũ\n';
    const foreignStyleVtt = 'WEBVTT\n\nSTYLE\n::cue(.custom) { color: red; }\n\n00:00:01.000 --> 00:00:03.000\n<c.custom>Cũ</c>\n';
    const regionVtt = 'WEBVTT\n\nREGION\nid:r1\nwidth:40%\n\n00:00:01.000 --> 00:00:03.000 region:r1\nVùng\n';
    const verticalVtt = 'WEBVTT\n\n00:00:01.000 --> 00:00:03.000 vertical:rl\nChữ dọc\n';
    const rubyVtt = 'WEBVTT\n\n00:00:01.000 --> 00:00:03.000\n<ruby>Kiếm<rt>Jian</rt></ruby>\n';

    // Conservative Public Watch policy: managed tracks eligible; unmanaged legacy & foreign STYLE opt out safely
    assert.equal(LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(managedVtt), { policy: 'conservative' }).eligible, true);
    const legacyCons = LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(plainLegacyVtt), { policy: 'conservative' });
    assert.equal(legacyCons.eligible, false);
    assert.ok(legacyCons.reasons.includes('UNMANAGED_LEGACY_TRACK_OPT_OUT'));
    const foreignCons = LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(foreignStyleVtt), { policy: 'conservative' });
    assert.equal(foreignCons.eligible, false);
    assert.ok(foreignCons.reasons.includes('FOREIGN_STYLE_BLOCK'));

    // Studio policy: both plain editable VTT and managed VTT eligible; REGION, vertical, ruby fail closed to native-fallback
    assert.equal(LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(plainLegacyVtt), { policy: 'studio' }).eligible, true);
    assert.equal(LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(regionVtt), { policy: 'studio' }).eligible, false);
    assert.equal(LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(verticalVtt), { policy: 'studio' }).eligible, false);
    assert.equal(LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(rubyVtt), { policy: 'studio' }).eligible, false);
});

test('H7C0A-02: Safe allowlisted DOM builder preserves b/i/u/c, decodes WebVTT entities single-pass, and neutralizes unsafe HTML/attributes', () => {
    const doc = createFakeDoc();
    // Single-pass entity decoding: &amp;lt; must decode to "&lt;", never "<"
    assert.equal(LayerRenderer.decodeWebVttEntities('A &amp; B &lt;3&gt; &nbsp;&lrm;&rlm; &amp;lt;script&amp;gt;'),
        'A & B <3> \u00A0\u200E\u200F &lt;script&gt;');

    const frag = LayerRenderer.renderSafeCueLinesToFragment(doc, [
        'Trần <b>Bình</b> <i>An</i> <u>&amp;</u> <c.note.gold>tiểu trấn</c>',
        '<img src=x onerror=alert(1)> <script>evil()</script> &lt;b&gt;literal&lt;/b&gt;'
    ]);
    const tags = collectElementTags(frag);
    assert.deepEqual(tags, ['B', 'I', 'U', 'SPAN', 'BR']);
    assert.equal(tags.includes('SCRIPT'), false);
    assert.equal(tags.includes('IMG'), false);
    const spanEl = frag.children.find((c) => c.tagName === 'SPAN');
    assert.equal(spanEl.className, 'kl-sub-inline kl-sub-c-note kl-sub-c-gold');
    const plain = collectPlainText(frag);
    assert.ok(plain.includes('Trần Bình An & tiểu trấn'));
    assert.ok(plain.includes('<img src=x onerror=alert(1)>'));
    assert.ok(plain.includes('<b>literal</b>'));
});

test('H7C0A-03: Prefix-max interval index handles long-running overlapping cues, forward/backward seeks, and exact boundary transitions', () => {
    const cues = [
        { cueKey: 'long-bg', startMs: 0, endMs: 2700000 },         // 00:00:00 -> 00:45:00 long-running annotation!
        { cueKey: 'early', startMs: 1000, endMs: 4000 },
        { cueKey: 'ep1-a', startMs: 257000, endMs: 259500 },
        { cueKey: 'ep1-b', startMs: 257000, endMs: 259500 },
        { cueKey: 'late', startMs: 2400000, endMs: 2403000 }       // 00:40:00 -> 00:40:03
    ];
    const index = LayerRenderer.buildCueIntervalIndex(cues);

    // At 00:40:01 (2,401,000 ms), BOTH long-bg (started at 0ms!) and late MUST be returned in docOrder!
    const atLate = LayerRenderer.queryActiveCuesAtTimeMs(index, 2401000);
    assert.deepEqual(atLate.map((e) => e.cueKey), ['long-bg', 'late']);

    // Backward seek to exact start boundary 257,000 ms
    const atStartBoundary = LayerRenderer.queryActiveCuesAtTimeMs(index, 257000);
    assert.deepEqual(atStartBoundary.map((e) => e.cueKey), ['long-bg', 'ep1-a', 'ep1-b']);

    // Exact end boundary 259,500 ms still inclusive; 259,501 ms leaves only long-bg
    assert.deepEqual(LayerRenderer.queryActiveCuesAtTimeMs(index, 259500).map((e) => e.cueKey), ['long-bg', 'ep1-a', 'ep1-b']);
    assert.deepEqual(LayerRenderer.queryActiveCuesAtTimeMs(index, 259501).map((e) => e.cueKey), ['long-bg']);

    // Next boundary computation from 257,500 ms -> 259,500 ms (end of ep1-a/b)
    assert.equal(LayerRenderer.findNextBoundaryTimeMs(index, 257500), 259500);
    // From 259,500 ms -> 2,400,000 ms (start of late)
    assert.equal(LayerRenderer.findNextBoundaryTimeMs(index, 259500), 2400000);
    // After all cues end -> null
    assert.equal(LayerRenderer.findNextBoundaryTimeMs(index, 2700001), null);
});

test('H7C0A-04 & H7C0A-05: Identical X/Y overlap has zero collision avoidance, deterministic stacking, extensible layer order hook, and shared Author Style Lock + viewer scaling', () => {
    const doc = createFakeDoc();
    const stageEl = createFakeNode('div', 'stage');
    const studio = EditingCore.createStudioDocumentController(Core.parseWebVtt(EP1_THREE_CUE_VTT));
    const [cueA, cueB, cueC] = studio.getState().cues;

    // Style Cue A (locked Charm calligraphy, transparent bg, lineHeight 1.1) and Cue B (locked Philosopher) at EXACT identical X=18.5%, Y=32.5%
    studio.selectFontFamily('cue', cueA.cueKey, 'calligraphy-vn');
    studio.updateStyleFields('cue', cueA.cueKey, { color: '#fef08a', backgroundOpacity: 0, lineHeight: 1.1 });
    studio.updatePlacement('cue', cueA.cueKey, (p) => Object.assign(p, { preset: 'custom', position: 18.5, line: 32.5, positionAlign: 'line-left', lineAlign: 'start', align: 'start', size: 35 }));

    studio.selectFontFamily('cue', cueB.cueKey, 'classical-east');
    studio.updateStyleFields('cue', cueB.cueKey, { color: '#7dd3fc', backgroundOpacity: 70 });
    studio.updatePlacement('cue', cueB.cueKey, (p) => Object.assign(p, { preset: 'custom', position: 18.5, line: 32.5, positionAlign: 'line-left', lineAlign: 'start', align: 'start', size: 35 }));
    // Cue C stays unlocked ordinary dialogue

    const renderer = LayerRenderer.createSubtitleLayerRenderer({
        stageEl,
        doc,
        FormatterCore: Core,
        SubtitlePreferences: Prefs,
        viewerPreferences: { size: 'large', font: 'serif', appearance: 'yellow-dark-bg' }
    });
    renderer.setGeometry({ left: 0, top: 45, width: 640, height: 270 });
    renderer.setStudioSource(studio);
    renderer.renderAtTime(257.5, true);

    const layers = stageEl.children.filter((c) => c.className.includes('kl-sub-layer'));
    assert.equal(layers.length, 3);
    const layerA = layers.find((l) => l.getAttribute('data-cue-key') === cueA.cueKey);
    const layerB = layers.find((l) => l.getAttribute('data-cue-key') === cueB.cueKey);
    const layerC = layers.find((l) => l.getAttribute('data-cue-key') === cueC.cueKey);

    // Zero collision avoidance: Cue A and Cue B share IDENTICAL left/top/transform!
    assert.equal(layerA.style.left, '18.5%');
    assert.equal(layerA.style.top, '32.5%');
    assert.equal(layerB.style.left, '18.5%');
    assert.equal(layerB.style.top, '32.5%');
    assert.equal(layerA.style.transform, 'translate(0%, 0%)');
    assert.equal(layerB.style.transform, 'translate(0%, 0%)');

    // Deterministic document-order stacking (10, 11, 12)
    assert.equal(layerA.style.zIndex, '10');
    assert.equal(layerB.style.zIndex, '11');
    assert.equal(layerC.style.zIndex, '12');

    // Author Style Lock + viewer customization + relative 130% size scaling
    assert.ok(layerA.style.fontFamily.includes('Charm'), 'Locked Cue A keeps Charm font despite viewer serif');
    assert.equal(layerA.style.color, '#fef08a');
    assert.equal(layerA.children[0].style.backgroundColor, 'transparent');
    assert.equal(layerA.style.lineHeight, '1.1');
    assert.ok(layerC.style.fontFamily.includes('Noto Serif'), 'Unlocked Cue C receives viewer serif font');
    assert.equal(layerC.style.color, '#fde047', 'Unlocked Cue C receives viewer yellow-dark-bg color');

    // Relative 130% accessibility scaling scales BOTH locked Cue A and unlocked Cue C proportionally
    const baseAt270 = 270 * 0.05; // 13.5px
    const expectedScaledPx = Number((baseAt270 * 1.3).toFixed(2));
    assert.equal(parseFloat(layerA.style.fontSize), expectedScaledPx);
    assert.equal(parseFloat(layerC.style.fontSize), expectedScaledPx);

    // Extensible layer-order hook works without implementing H7C1 UI
    assert.equal(LayerRenderer.resolveLayerZIndex(cueA, 0, (_c, idx) => 500 + idx), 500);
    renderer.destroy();
});

test('H7C0A-06: Bounded active-layer cap keeps DOM bounded without silently omitting excess simultaneous cues', () => {
    const doc = createFakeDoc();
    const stageEl = createFakeNode('div', 'stage');
    const cues = [];
    for (let i = 0; i < 40; i++) {
        cues.push({
            cueKey: 'cue-k-' + (i + 1),
            index: i,
            startMs: 1000,
            endMs: 5000,
            originalPlainLines: ['Câu đồng thời #' + (i + 1)],
            settingsMap: {}
        });
    }
    let overflowInfo = null;
    const renderer = LayerRenderer.createSubtitleLayerRenderer({
        stageEl,
        doc,
        FormatterCore: Core,
        maxActiveLayers: 24,
        onOverflow: (info) => { overflowInfo = info; }
    });
    renderer.setGeometry({ left: 0, top: 0, width: 640, height: 360 });
    renderer.setParsedDocument({ cues }, Core.createDefaultFormattingState());
    renderer.renderAtTime(2.0, true);

    const individualLayers = stageEl.children.filter((c) => c.className.includes('kl-sub-layer') && !c.className.includes('overflow'));
    const overflowLayer = stageEl.children.find((c) => c.getAttribute('data-kl-sub-overflow') === 'true');
    assert.equal(individualLayers.length, 24);
    assert.ok(overflowLayer, 'Overflow container must be rendered when active cues exceed maxActiveLayers');
    const overflowText = collectPlainText(overflowLayer);
    assert.ok(overflowText.includes('Câu đồng thời #25'), 'Excess cue #25 must NOT be silently omitted');
    assert.ok(overflowText.includes('Câu đồng thời #40'), 'Excess cue #40 must NOT be silently omitted');
    assert.deepEqual(overflowInfo, { limit: 24, overflowCount: 16, totalActiveCount: 40 });
    assert.equal(renderer.getStats().overflowCount, 16);
    renderer.destroy();
});

test('H7C0A-07: Admin Studio independent-layer integration supports identical-X/Y dragging, real rendered bounds, overlapped cycling without z-order change, Escape cancel, and unsupported fallback', async () => {
    const h = createAdminLayerHarness(EP1_THREE_CUE_VTT);
    await h.controller.openForSubtitle({
        id: 'sub-ep1',
        languageCode: 'vi',
        displayLabel: 'Tiếng Việt',
        subtitleMediaAssetId: 'asset-ep1'
    });

    const sess = h.controller.getSession();
    assert.equal(sess.layerMode, 'independent');
    assert.equal(sess.previewController.activeTrackEl, null, 'Duplicate native <track> must be disabled in independent-layer mode');

    const [cueA, cueB, cueC] = sess.studio.getState().cues;
    // Lock Cue A with artistic font and place BOTH Cue A & Cue B at EXACT identical X=20%, Y=30%
    sess.studio.selectFontFamily('cue', cueA.cueKey, 'calligraphy-vn');
    sess.studio.updatePlacement('cue', cueA.cueKey, (p) => Object.assign(p, { preset: 'custom', position: 20, line: 30, positionAlign: 'line-left', lineAlign: 'start', align: 'start', size: 35 }));
    sess.studio.updatePlacement('cue', cueB.cueKey, (p) => Object.assign(p, { preset: 'custom', position: 20, line: 30, positionAlign: 'line-left', lineAlign: 'start', align: 'start', size: 35 }));
    sess.studio.selectCueByKey(cueA.cueKey);
    h.controller.setVisualPositioningEnabled(true);
    sess.layerRenderer.setStudioSource(sess.studio);
    h.controller.syncVisualPositionOverlay();

    // Real rendered layer bounds used for selection handle
    assert.equal(sess.visualPositioning.handleBoundsSource, 'rendered-layer');
    assert.ok(sess.visualPositioning.renderedBounds && sess.visualPositioning.renderedBounds.width === 84);

    // Cycle button visible because Cue A and Cue B overlap identically; selecting Cue B must NOT change text z-index!
    const cycleBtn = h.doc.getElementById('vttFmtVisualPosCycleLayerBtn');
    assert.equal(cycleBtn.style.display, 'inline-flex');
    const getZByKey = (k) => h.layerStage.children.find((el) => el.getAttribute('data-cue-key') === k)?.style.zIndex;
    assert.equal(getZByKey(cueA.cueKey), '10');
    assert.equal(getZByKey(cueB.cueKey), '11');
    assert.equal(getZByKey(cueC.cueKey), '12');

    // Cycle via button -> selects Cue B while text z-index stays 10 < 11 < 12!
    cycleBtn.dispatchEvent({ type: 'click' });
    assert.equal(sess.studio.getState().selectedCueKey, cueB.cueKey);
    assert.equal(getZByKey(cueA.cueKey), '10', 'Selection must NEVER alter Cue A text stacking z-index');
    assert.equal(getZByKey(cueB.cueKey), '11', 'Selection must NEVER alter Cue B text stacking z-index');

    // Alt+Click cycles back to Cue A (even though Cue A is Author Style Locked, Admin can still select & drag it!)
    h.posFrame.dispatchEvent({ type: 'pointerdown', button: 0, altKey: true, clientX: 150, clientY: 120, target: h.posHandle });
    assert.equal(sess.studio.getState().selectedCueKey, cueA.cueKey);

    // Drag Cue A across 20 pointermoves -> live layer preview moves ONLY Cue A, 0 Undo / 0 draft writes during move, 1 Undo on drop
    const undoBefore = sess.studio.getState().undoCount;
    const writesBefore = h.getDraftWrites();
    const layerAEl = h.layerStage.children.find((el) => el.getAttribute('data-cue-key') === cueA.cueKey);
    const layerBEl = h.layerStage.children.find((el) => el.getAttribute('data-cue-key') === cueB.cueKey);

    h.posFrame.dispatchEvent({ type: 'pointerdown', pointerId: 1, button: 0, clientX: 140, clientY: 120, target: h.posHandle });
    for (let step = 1; step <= 20; step++) {
        h.posFrame.dispatchEvent({ type: 'pointermove', pointerId: 1, clientX: 140 + step * 6, clientY: 120 + step * 3 });
    }
    assert.equal(sess.studio.getState().undoCount, undoBefore, 'Dragging must not commit Undo entries during pointermove');
    assert.equal(h.getDraftWrites(), writesBefore, 'Dragging must not write IndexedDB drafts during pointermove');
    assert.notEqual(layerAEl.style.left, '20%', 'Actual rendered Cue A layer must preview live during drag');
    assert.equal(layerBEl.style.left, '20%', 'Dragging Cue A must NEVER move Cue B');

    // Escape cancels drag and snaps Cue A back to 20% with 0 mutations
    h.posHandle.dispatchEvent({ type: 'keydown', key: 'Escape' });
    assert.equal(sess.studio.getState().undoCount, undoBefore);
    assert.equal(layerAEl.style.left, '20%', 'Cancelled drag must restore Cue A layer to committed coordinates');

    // Now perform a real committed drag on locked Cue A -> 1 Undo transaction, Cue B unaffected
    h.posFrame.dispatchEvent({ type: 'pointerdown', pointerId: 2, button: 0, clientX: 140, clientY: 120, target: h.posHandle });
    h.posFrame.dispatchEvent({ type: 'pointermove', pointerId: 2, clientX: 268, clientY: 192 });
    h.posFrame.dispatchEvent({ type: 'pointerup', pointerId: 2, clientX: 268, clientY: 192 });
    assert.equal(sess.studio.getState().undoCount, undoBefore + 1, 'Completed drag must produce exactly 1 Undo transaction');
    assert.equal(sess.studio.getEffectiveCuePlacement(cueB.cueKey).position, 20, 'Cue B X must remain completely unchanged');
    assert.equal(sess.studio.getEffectiveCuePlacement(cueB.cueKey).line, 30, 'Cue B Y must remain completely unchanged');
    assert.ok(sess.studio.getEffectiveCuePlacement(cueA.cueKey).position > 35, 'Locked Cue A must remain draggable by Admin');

    // Undo restores Cue A back to identical X=20%, Y=30%
    sess.studio.undo();
    assert.equal(sess.studio.getEffectiveCuePlacement(cueA.cueKey).position, 20);
    assert.equal(sess.studio.getEffectiveCuePlacement(cueA.cueKey).line, 30);

    // Export -> re-import preserves exact identical coordinates
    const reimported = EditingCore.createStudioDocumentController(Core.parseWebVtt(sess.studio.serialize().vttText));
    const [ra, rb] = reimported.getState().cues;
    assert.equal(reimported.getEffectiveCuePlacement(ra.cueKey).position, 20);
    assert.equal(reimported.getEffectiveCuePlacement(rb.cueKey).position, 20);
    assert.equal(reimported.getEffectiveCuePlacement(ra.cueKey).line, 30);
    assert.equal(reimported.getEffectiveCuePlacement(rb.cueKey).line, 30);

    assert.equal(h.getPostCount(), 0);
    h.controller.destroy();
    assert.equal(h.layerStage.children.length, 0, 'Destroy must clear all rendered subtitle layers');
    assert.equal((h.video._listeners.timeupdate || []).length, 0, 'Destroy must remove all video timeupdate listeners');

    // Unsupported track (<ruby>) falls back cleanly to native-fallback mode
    const hUnsup = createAdminLayerHarness('WEBVTT\n\n00:00:01.000 --> 00:00:03.000\n<ruby>Kiếm<rt>Jian</rt></ruby>\n');
    await hUnsup.controller.openForSubtitle({ id: 'sub-ruby', languageCode: 'vi', displayLabel: 'Ruby', subtitleMediaAssetId: 'a2' });
    assert.equal(hUnsup.controller.getSession().layerMode, 'native-fallback');
    assert.equal(hUnsup.layerStage.hidden, true);
    hUnsup.controller.destroy();
});

test('H7C0A-08: 1,500-cue episode with long-running overlap renders fast with bounded active DOM and zero leaked timers', () => {
    const doc = createFakeDoc();
    const stageEl = createFakeNode('div', 'stage');
    const videoEl = createFakeNode('video', 'v');
    videoEl.currentTime = 0;
    videoEl.paused = false;
    videoEl.ended = false;
    videoEl.playbackRate = 1;

    const cues = [{ cueKey: 'cue-long', index: 0, startMs: 0, endMs: 3000000, originalPlainLines: ['Ghi chú dài'], settingsMap: { line: '8%,start', position: '8%,line-left', size: '30%' } }];
    for (let i = 1; i < 1500; i++) {
        cues.push({
            cueKey: 'cue-k-' + i,
            index: i,
            startMs: i * 1500,
            endMs: i * 1500 + 1300,
            originalPlainLines: ['Câu #' + i + ': Trần Bình An bước qua tiểu trấn.'],
            settingsMap: {}
        });
    }

    const renderer = LayerRenderer.createSubtitleLayerRenderer({
        stageEl,
        videoEl,
        doc,
        FormatterCore: Core
    });
    renderer.setGeometry({ left: 0, top: 0, width: 640, height: 360 });

    const t0 = performance.now();
    renderer.setParsedDocument({ cues }, Core.createDefaultFormattingState());
    for (let probe = 0; probe < 50; probe++) {
        renderer.renderAtTime(probe * 35.1, false);
    }
    const elapsedMs = performance.now() - t0;

    assert.ok(elapsedMs < 250, `1,500-cue index build + 50 seeks must be fast (was ${elapsedMs.toFixed(1)}ms)`);
    assert.ok(stageEl.children.length <= 3, `Active DOM must stay bounded (got ${stageEl.children.length} layers)`);
    assert.equal(renderer.getStats().boundaryTimerActive, true, 'Playing video schedules single boundary timer');

    // Pausing cancels boundary timer immediately (zero idle timer/rAF leak)
    videoEl.paused = true;
    videoEl.dispatchEvent({ type: 'pause' });
    assert.equal(renderer.getStats().boundaryTimerActive, false);

    renderer.destroy();
    assert.equal(renderer.getStats().destroyed, true);
    assert.equal((videoEl._listeners.timeupdate || []).length, 0);
});

test('H7C0A-B01: Foreign STYLE blocks fail closed to native-fallback under both Studio and conservative policies without silent loss or bypass', async () => {
    const foreignStyleVtt = [
        'WEBVTT',
        '',
        'STYLE',
        '::cue { color: red; }',
        '',
        '00:00:01.000 --> 00:00:04.000',
        'Test',
        ''
    ].join('\n');

    const managedH7bVtt = [
        'WEBVTT',
        '',
        'STYLE',
        '/* kiemlai-vtt-formatter-v1 */',
        '::cue { color: #ffffff; }',
        '::cue(.kl-c1) { font-family: "Charm", "Noto Serif", Georgia, cursive; }',
        '',
        '00:00:01.000 --> 00:00:04.000 line:20%,start position:15%,line-left align:start size:35%',
        '<c.kl-c1.kl-lock>Trần Bình An</c>',
        ''
    ].join('\n');

    const ordinaryVtt = [
        'WEBVTT',
        '',
        '00:00:01.000 --> 00:00:04.000 line:88%,end position:50% align:center size:88%',
        'Lời thoại thông thường',
        ''
    ].join('\n');

    const parsedForeign = Core.parseWebVtt(foreignStyleVtt);
    const studioForeign = LayerRenderer.evaluateTrackLayerEligibility(parsedForeign, { policy: 'studio' });
    assert.equal(studioForeign.eligible, false, 'Studio policy must reject unsupported foreign STYLE');
    assert.equal(studioForeign.mode, 'native-fallback');
    assert.equal(studioForeign.hasForeignStyle, true);
    assert.ok(studioForeign.reasons.includes('FOREIGN_STYLE_BLOCK'));

    const consForeign = LayerRenderer.evaluateTrackLayerEligibility(parsedForeign, { policy: 'conservative' });
    assert.equal(consForeign.eligible, false);
    assert.equal(consForeign.mode, 'native-fallback');
    assert.ok(consForeign.reasons.includes('FOREIGN_STYLE_BLOCK'));

    // No bypass flag may force foreign STYLE into independent-layer mode
    const bypassAttempt = LayerRenderer.evaluateTrackLayerEligibility(parsedForeign, {
        policy: 'conservative',
        allowForeignStyle: true,
        allowUnmanagedStandard: true
    });
    assert.equal(bypassAttempt.eligible, false, 'Foreign STYLE must not have an eligibility bypass');
    assert.ok(bypassAttempt.reasons.includes('FOREIGN_STYLE_BLOCK'));

    // Positive controls: ordinary editable VTT & managed H7B/H7C0A document remain eligible
    const studioManaged = LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(managedH7bVtt), { policy: 'studio' });
    assert.equal(studioManaged.eligible, true);
    assert.equal(studioManaged.mode, 'independent');
    assert.deepEqual(studioManaged.reasons, []);

    const consManaged = LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(managedH7bVtt), { policy: 'conservative' });
    assert.equal(consManaged.eligible, true);
    assert.equal(consManaged.mode, 'independent');

    const studioOrdinary = LayerRenderer.evaluateTrackLayerEligibility(Core.parseWebVtt(ordinaryVtt), { policy: 'studio' });
    assert.equal(studioOrdinary.eligible, true);
    assert.equal(studioOrdinary.mode, 'independent');

    // Admin Studio modal integration: native-fallback active, native <track> preserved, stage hidden,
    // original foreign STYLE preserved untouched, truthful Vietnamese banner displayed
    const h = createAdminLayerHarness(foreignStyleVtt);
    await h.controller.openForSubtitle({
        id: 'sub-foreign-style',
        languageCode: 'vi',
        displayLabel: 'Foreign STYLE',
        subtitleMediaAssetId: 'asset-fs'
    });
    const sess = h.controller.getSession();
    assert.equal(sess.layerMode, 'native-fallback');
    assert.equal(sess.layerEligibility.eligible, false);
    assert.ok(sess.layerEligibility.reasons.includes('FOREIGN_STYLE_BLOCK'));
    assert.equal(h.layerStage.hidden, true, 'Independent-layer stage must stay hidden on foreign STYLE');
    assert.equal(h.layerStage.children.length, 0, 'No independent DOM layers may render on foreign STYLE');
    assert.ok(sess.previewController.activeTrackEl !== null, 'Native <track> preview must remain preserved');
    assert.equal(sess.dirty, false, 'Opening foreign STYLE track must not dirty or mutate source');
    assert.ok(sess.originalRawVtt.includes('::cue { color: red; }'));
    assert.ok(sess.studio.serialize().vttText.includes('::cue { color: red; }'), 'Foreign STYLE must be preserved without silent loss');
    const bannerEl = h.doc.getElementById('vttFmtAlert');
    assert.equal(bannerEl.style.display, 'block', 'Admin must display truthful Vietnamese fallback feedback for foreign STYLE');
    assert.ok(/STYLE/i.test(bannerEl.textContent) && /WebVTT gốc/i.test(bannerEl.textContent),
        `Expected truthful Vietnamese foreign-STYLE fallback message, got: "${bannerEl.textContent}"`);
    assert.equal(h.getPostCount(), 0);
    h.controller.destroy();
});

test('H7C0A-B02: Unsupported numeric snap-to-lines placement fails closed under both policies while preserving percentage and default/auto positioning', async () => {
    const snapCases = [
        'line:-1',
        'line:-2,end',
        'line:0',
        'line:0,start',
        'line:1',
        'line:5,center'
    ];
    for (const setting of snapCases) {
        const vtt = `WEBVTT\n\n00:00:01.000 --> 00:00:04.000 ${setting}\nTest\n`;
        const parsed = Core.parseWebVtt(vtt);

        const studioElig = LayerRenderer.evaluateTrackLayerEligibility(parsed, { policy: 'studio' });
        assert.equal(studioElig.eligible, false, `Studio policy must reject snap-to-lines "${setting}"`);
        assert.equal(studioElig.mode, 'native-fallback');
        assert.equal(studioElig.hasSnapToLines, true);
        assert.ok(studioElig.reasons.includes('UNSUPPORTED_SNAP_TO_LINES'), `Expected UNSUPPORTED_SNAP_TO_LINES for "${setting}"`);

        const consElig = LayerRenderer.evaluateTrackLayerEligibility(parsed, {
            policy: 'conservative',
            allowUnmanagedStandard: true
        });
        assert.equal(consElig.eligible, false, `Conservative policy (even with allowUnmanagedStandard) must reject "${setting}"`);
        assert.equal(consElig.mode, 'native-fallback');
        assert.ok(consElig.reasons.includes('UNSUPPORTED_SNAP_TO_LINES'));
    }

    // Positive controls: percentage (0%, 100%, decimal precision) and default/auto remain eligible
    const supportedCases = [
        '',
        'line:auto',
        'line:auto,end',
        'line:0%',
        'line:0%,start',
        'line:100%',
        'line:100%,end',
        'line:12.5%,start position:8.25%,line-left align:start size:32%',
        'line:88.7%,end position:50% align:center size:88%'
    ];
    for (const setting of supportedCases) {
        const vtt = `WEBVTT\n\n00:00:01.000 --> 00:00:04.000${setting ? ' ' + setting : ''}\nSupported\n`;
        const parsed = Core.parseWebVtt(vtt);

        const studioElig = LayerRenderer.evaluateTrackLayerEligibility(parsed, { policy: 'studio' });
        assert.equal(studioElig.eligible, true, `Studio policy must accept supported setting "${setting}"`);
        assert.equal(studioElig.mode, 'independent');
        assert.deepEqual(studioElig.reasons, []);

        const consElig = LayerRenderer.evaluateTrackLayerEligibility(parsed, {
            policy: 'conservative',
            allowUnmanagedStandard: true
        });
        assert.equal(consElig.eligible, true, `Conservative policy with allowUnmanagedStandard must accept "${setting}"`);
        assert.equal(consElig.mode, 'independent');
    }

    // Admin Studio modal integration for exact reproduced line:-1 track
    const snapVtt = 'WEBVTT\n\n00:00:01.000 --> 00:00:04.000 line:-1\nTest\n';
    const h = createAdminLayerHarness(snapVtt);
    await h.controller.openForSubtitle({
        id: 'sub-snap-line',
        languageCode: 'vi',
        displayLabel: 'Snap Line',
        subtitleMediaAssetId: 'asset-sl'
    });
    const sess = h.controller.getSession();
    assert.equal(sess.layerMode, 'native-fallback');
    assert.equal(sess.layerEligibility.eligible, false);
    assert.ok(sess.layerEligibility.reasons.includes('UNSUPPORTED_SNAP_TO_LINES'));
    assert.equal(h.layerStage.hidden, true, 'Independent-layer stage must stay hidden on snap-to-lines');
    assert.equal(h.layerStage.children.length, 0);
    assert.ok(sess.previewController.activeTrackEl !== null, 'Native <track> preview must remain preserved on snap-to-lines');
    assert.equal(sess.dirty, false, 'Opening snap-to-lines track must not mutate source');
    assert.ok(sess.studio.serialize().vttText.includes('line:-1'), 'Original line:-1 must remain intact without silent percentage substitution');
    const bannerEl = h.doc.getElementById('vttFmtAlert');
    assert.equal(bannerEl.style.display, 'block', 'Admin must display truthful Vietnamese fallback feedback for snap-to-lines');
    assert.ok(/line/i.test(bannerEl.textContent) && /WebVTT gốc/i.test(bannerEl.textContent),
        `Expected truthful Vietnamese snap-to-lines fallback message, got: "${bannerEl.textContent}"`);
    assert.equal(h.getPostCount(), 0);
    h.controller.destroy();
});
