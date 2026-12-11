import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const Core = require('../../../main/resources/static/js/screen/screen-webvtt-formatter-core.js');
const FormatterUi = require('../../../main/resources/static/js/screen/screen-admin-subtitle-formatter.js');

const SAMPLE_VTT = [
    'WEBVTT - Kiếm Lai Tập 1',
    'Kind: captions',
    'Language: vi',
    '',
    'REGION',
    'id:top-note',
    'width:80%',
    '',
    'NOTE Bản dịch tiếng Việt chính thức từ Subtitle Edit.',
    '',
    'cue-01',
    '00:00:01.250 --> 00:00:04.750 vertical:lr',
    'Trần Bình An bước vào Ly Châu Động Thiên.',
    '',
    '00:00:03.500 --> 00:00:07.100',
    'Ngoài kia tuyết rơi trắng xóa khắp con ngõ nhỏ trong trấn.',
    'Một thanh kiếm gỗ đeo ngang lưng.'
].join('\n');

test('FMT-01..FMT-03: Lossless WebVTT parser preserves header metadata, BOM, REGION, NOTE, cue IDs, exact timings, overlapping cues, and header-only VTT', () => {
    const doc = Core.parseWebVtt('\uFEFF' + SAMPLE_VTT);
    assert.equal(doc.hasBom, true);
    assert.equal(doc.headerLine, 'WEBVTT - Kiếm Lai Tập 1');
    assert.deepEqual(doc.headerMetaLines, ['Kind: captions', 'Language: vi']);
    assert.equal(doc.cues.length, 2);
    assert.equal(doc.hasUnsupportedConstructs, false);

    assert.equal(doc.cues[0].id, 'cue-01');
    assert.equal(doc.cues[0].startText, '00:00:01.250');
    assert.equal(doc.cues[0].endText, '00:00:04.750');
    assert.equal(doc.cues[0].startMs, 1250);
    assert.equal(doc.cues[0].endMs, 4750);
    assert.equal(doc.cues[0].settingsMap.vertical, 'lr');

    // Overlapping cue 2 starts at 3500ms before cue 1 ends at 4750ms
    assert.equal(doc.cues[1].id, null);
    assert.equal(doc.cues[1].startMs, 3500);
    assert.equal(doc.cues[1].endMs, 7100);
    assert.equal(doc.cues[1].originalPlainLines.length, 2);

    // Header-only WebVTT (0 cues) is valid
    const emptyDoc = Core.parseWebVtt('WEBVTT\n\n');
    assert.equal(emptyDoc.cues.length, 0);
    const emptySerialized = Core.serializeWebVtt(emptyDoc, Core.createDefaultFormattingState());
    assert.equal(emptySerialized.cueCount, 0);
    assert.match(emptySerialized.vttText, /^WEBVTT/);
});

test('FMT-05..FMT-12: Track-wide styling, placement above Chinese hardsubs, 4 built-in presets, per-cue overrides, and lossless round-trip', () => {
    const doc = Core.parseWebVtt(SAMPLE_VTT);
    let state = Core.createDefaultFormattingState();

    // Verify all 4 built-in presets exist and produce valid output
    assert.equal(Core.BUILT_IN_PRESETS.length, 4);
    for (const preset of Core.BUILT_IN_PRESETS) {
        const presetState = Core.applyPresetToState(state, preset.id);
        const out = Core.serializeWebVtt(doc, presetState);
        assert.equal(out.cueCount, 2);
        assert.match(out.vttText, /::cue \{/);
    }

    // Apply dark-box preset (line:74% above hardsub) + custom Vietnamese/Chinese font + per-cue override on cue 1
    state = Core.applyPresetToState(state, 'dark-box');
    state.trackStyle.fontFamilyId = 'cjk-blend';
    state.trackStyle.fontSizePercent = 112;
    state.trackStyle.bold = true;
    state.trackStyle.italic = true;
    state.trackStyle.underline = true;
    state.trackStyle.color = '#fff8dc';
    state.trackStyle.backgroundColor = '#10141c';
    state.trackStyle.backgroundOpacity = 75;
    state.trackStyle.shadowMode = 'outline';

    state.cueOverrides[1] = {
        style: {
            ...state.trackStyle,
            color: '#ffd700',
            backgroundOpacity: 0,
            shadowMode: 'outline'
        },
        placement: {
            preset: 'top',
            line: 12,
            position: 50,
            align: 'center',
            size: 90
        }
    };

    const firstPass = Core.serializeWebVtt(doc, state);
    assert.equal(firstPass.cueCount, 2);
    assert.equal(firstPass.overriddenCueCount, 1);

    // Preserved blocks & untouched cue settings (bottom-anchored line:74%,end for aboveHardsub)
    assert.match(firstPass.vttText, /REGION\nid:top-note/);
    assert.match(firstPass.vttText, /NOTE Bản dịch tiếng Việt chính thức/);
    assert.match(firstPass.vttText, /cue-01\n00:00:01\.250 --> 00:00:04\.750 vertical:lr line:74%,end position:50% size:88% align:center/);
    // Per-cue top override uses line:12%,start and <c.kl-c1> wrapper + ::cue(.kl-c1) rule
    assert.match(firstPass.vttText, /00:00:03\.500 --> 00:00:07\.100 line:12%,start position:50% size:90% align:center/);
    assert.match(firstPass.vttText, /::cue\(\.kl-c1\) \{/);
    assert.match(firstPass.vttText, /<c\.kl-c1>/);

    // Round-trip re-parsing extracts managed style cleanly and does NOT duplicate STYLE blocks!
    const reparsed = Core.parseWebVtt(firstPass.vttText);
    const derived = Core.deriveInitialFormattingState(reparsed);
    assert.equal(derived.trackStyle.fontFamilyId, 'cjk-blend');
    assert.equal(derived.trackStyle.fontSizePercent, 112);
    assert.equal(derived.trackStyle.bold, true);
    assert.equal(derived.trackStyle.italic, true);
    assert.equal(derived.trackStyle.underline, true);
    assert.equal(derived.trackStyle.color, '#fff8dc');
    assert.equal(derived.trackStyle.backgroundOpacity, 75);
    assert.equal(derived.trackStyle.shadowMode, 'outline');
    assert.equal(derived.cueOverrides[1].style.color, '#ffd700');
    assert.equal(derived.cueOverrides[1].style.backgroundOpacity, 0);

    const secondPass = Core.serializeWebVtt(reparsed, derived);
    const styleBlockCount = (secondPass.vttText.match(/^STYLE$/gm) || []).length;
    assert.equal(styleBlockCount, 1, 'Managed STYLE block must update in place without duplication');
});

test('FMT-09, FMT-10, FMT-20, FMT-21: Manual line-break editing & reversible soft wrap preserve exact dialogue words and block tampering', () => {
    const originalLines = ['Trần Bình An bước vào Ly Châu Động Thiên trong đêm đông.'];

    // Valid manual line break (same words, only \n inserted)
    const okEdit = Core.validateManualLineBreakEdit(
        originalLines,
        'Trần Bình An bước vào\nLy Châu Động Thiên trong đêm đông.'
    );
    assert.equal(okEdit.valid, true);
    assert.equal(okEdit.lines.length, 2);

    // Blank line inside cue is rejected (would corrupt WebVTT block structure)
    const blankLineEdit = Core.validateManualLineBreakEdit(
        originalLines,
        'Trần Bình An bước vào\n\nLy Châu Động Thiên trong đêm đông.'
    );
    assert.equal(blankLineEdit.valid, false);
    assert.match(blankLineEdit.error, /dòng trống/);

    // Modifying or deleting dialogue words is rejected!
    const alteredWordEdit = Core.validateManualLineBreakEdit(
        originalLines,
        'Trần Bình An rời khỏi\nLy Châu Động Thiên trong đêm đông.'
    );
    assert.equal(alteredWordEdit.valid, false);
    assert.match(alteredWordEdit.error, /lời thoại gốc/);

    // Reversible soft wrap keeps exact wording
    const wrapped = Core.applyReversibleSoftWrap(originalLines, 28);
    assert.ok(wrapped.length >= 2);
    assert.equal(Core.validateManualLineBreakEdit(originalLines, wrapped.join('\n')).valid, true);

    // Mandatory semantic preservation gate rejects tampered timestamps, cue count, cue ID, or dialogue
    const doc = Core.parseWebVtt(SAMPLE_VTT);
    const validOut = Core.serializeWebVtt(doc, Core.createDefaultFormattingState()).vttText;
    assert.equal(Core.verifySemanticPreservation(doc, validOut).preserved, true);

    const tamperedTiming = validOut.replace('00:00:01.250', '00:00:01.251');
    assert.throws(() => Core.verifySemanticPreservation(doc, tamperedTiming), /SEMANTIC_DRIFT_BLOCKED/);

    const tamperedDialogue = validOut.replace('Ly Châu', 'Lạc Phách');
    assert.throws(() => Core.verifySemanticPreservation(doc, tamperedDialogue), /SEMANTIC_DRIFT_BLOCKED/);

    const tamperedId = validOut.replace('cue-01', 'cue-99');
    assert.throws(() => Core.verifySemanticPreservation(doc, tamperedId), /SEMANTIC_DRIFT_BLOCKED/);
});

test('FMT-19: Unsafe constructs are rejected and unsupported inline WebVTT tags block destructive save while preserving original', () => {
    // Reject SRT, unsafe STYLE, and <script> payload
    assert.throws(() => Core.parseWebVtt('1\n00:00:01,000 --> 00:00:02,000\nSRT\n'), /WEBVTT/);
    assert.throws(() => Core.parseWebVtt('WEBVTT\n\nSTYLE\n::cue { background: url(https://x); }\n'), /STYLE/);
    assert.throws(() => Core.parseWebVtt('WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n<script>alert(1)</script>\n'), /không an toàn/);

    // Unsupported complex inline tags (<v>, <ruby>, karaoke timestamps) parse safely into read-only warning mode
    const karaokeVtt = 'WEBVTT\n\n00:00:01.000 --> 00:00:05.000\n<v Speaker>Xin <00:00:02.500>chào</v>\n';
    const doc = Core.parseWebVtt(karaokeVtt);
    assert.equal(doc.hasUnsupportedConstructs, true);
    assert.equal(doc.rawText, karaokeVtt);
    assert.throws(() => Core.serializeWebVtt(doc, Core.createDefaultFormattingState()), /không được hỗ trợ/);
});

test('FMT-26: Movie-length WebVTT performance (1,500 cues) parses, formats, serializes, and verifies under 500ms', () => {
    const blocks = ['WEBVTT', ''];
    for (let i = 0; i < 1500; i++) {
        const startSec = i * 2;
        const endSec = startSec + 1;
        const fmt = (s) => {
            const hh = String(Math.floor(s / 3600)).padStart(2, '0');
            const mm = String(Math.floor((s % 3600) / 60)).padStart(2, '0');
            const ss = String(s % 60).padStart(2, '0');
            return `${hh}:${mm}:${ss}.000`;
        };
        blocks.push(`${i + 1}\n${fmt(startSec)} --> ${fmt(endSec)}\nCâu thoại thứ ${i + 1} của bộ phim Kiếm Lai.`);
    }
    const bigVtt = blocks.join('\n\n') + '\n';

    const t0 = performance.now();
    const doc = Core.parseWebVtt(bigVtt);
    const state = Core.applyPresetToState(Core.createDefaultFormattingState(), 'top-subtitle');
    const serialized = Core.serializeWebVtt(doc, state);
    const elapsedMs = performance.now() - t0;

    assert.equal(doc.cues.length, 1500);
    assert.equal(serialized.cueCount, 1500);
    assert.ok(serialized.byteLength < Core.MAX_WEBVTT_BYTES);
    assert.ok(elapsedMs < 500, `Expected < 500ms for 1,500 cues, took ${elapsedMs.toFixed(1)}ms`);
});

test('IMP-01 & FMT-14/FMT-24/FMT-25: AdminVideoPreviewController supports HLS & MP4, debounces subtitle Blob URL without recreating HLS, and cleans up on destroy', async () => {
    const createdBlobs = [];
    const revokedBlobs = [];
    let blobSeq = 0;
    const fakeUrlApi = {
        createObjectURL(blob) {
            const url = `blob:preview-${++blobSeq}`;
            createdBlobs.push({ url, blob });
            return url;
        },
        revokeObjectURL(url) {
            revokedBlobs.push(url);
        }
    };

    const tracks = [];
    const videoEl = {
        src: '',
        currentTime: 0,
        duration: 120,
        paused: false,
        textTracks: [],
        canPlayType: () => '',
        pause() { this.paused = true; },
        removeAttribute(name) { if (name === 'src') this.src = ''; },
        load() {},
        appendChild(el) {
            el.parentNode = this;
            tracks.push(el);
        },
        removeChild(el) {
            const idx = tracks.indexOf(el);
            if (idx >= 0) tracks.splice(idx, 1);
            el.parentNode = null;
        }
    };
    const statusEl = { style: {}, className: '', textContent: '' };
    const fakeDoc = {
        createElement(tag) {
            return {
                tagName: tag.toUpperCase(),
                attrs: {},
                track: { mode: 'hidden' },
                setAttribute(k, v) { this.attrs[k] = v; },
                addEventListener() {}
            };
        }
    };

    const hlsEvents = [];
    class FakeHls {
        static isSupported() { return true; }
        static Events = { ERROR: 'hlsError' };
        constructor() { this.destroyed = false; }
        on() {}
        loadSource(url) { hlsEvents.push('loadSource:' + url); }
        attachMedia() { hlsEvents.push('attachMedia'); }
        stopLoad() { hlsEvents.push('stopLoad'); }
        detachMedia() { hlsEvents.push('detachMedia'); }
        destroy() { this.destroyed = true; hlsEvents.push('destroy'); }
    }

    const pagehideListeners = [];
    const fakeWin = {
        addEventListener(ev, fn) { if (ev === 'pagehide') pagehideListeners.push(fn); },
        removeEventListener(ev, fn) {
            const idx = pagehideListeners.indexOf(fn);
            if (idx >= 0) pagehideListeners.splice(idx, 1);
        }
    };

    const controller = new FormatterUi.AdminVideoPreviewController({
        videoEl,
        statusEl,
        tracksApi: '/admin/screen/titles/t1/entries/e1/tracks',
        fetchFn: async () => ({
            ok: true,
            status: 200,
            json: async () => ({
                available: true,
                mode: 'HLS',
                manifestUrl: '/admin/screen/titles/t1/entries/e1/tracks/preview-manifest.m3u8'
            })
        }),
        win: fakeWin,
        doc: fakeDoc,
        urlApi: fakeUrlApi,
        hlsLoader: async () => FakeHls
    });

    const loaded = await controller.loadVideo();
    assert.equal(loaded.mode, 'HLS');
    assert.deepEqual(hlsEvents, [
        'loadSource:/admin/screen/titles/t1/entries/e1/tracks/preview-manifest.m3u8',
        'attachMedia'
    ]);

    // First immediate subtitle preview attaches Blob track without recreating HLS
    controller.updateSubtitlePreview(SAMPLE_VTT, { languageCode: 'vi', displayLabel: 'Tiếng Việt' }, true);
    assert.equal(tracks.length, 1);
    assert.equal(createdBlobs.length, 1);
    assert.equal(revokedBlobs.length, 0);

    // Second immediate preview revokes previous Blob URL and keeps single HLS instance
    controller.updateSubtitlePreview(SAMPLE_VTT + '\n', { languageCode: 'vi', displayLabel: 'Tiếng Việt' }, true);
    assert.equal(tracks.length, 1);
    assert.equal(createdBlobs.length, 2);
    assert.deepEqual(revokedBlobs, ['blob:preview-1']);
    assert.equal(hlsEvents.filter((e) => e.startsWith('loadSource:')).length, 1);

    // Seek clamps cleanly
    controller.seekToSeconds(12.5);
    assert.equal(videoEl.currentTime, 12.5);

    // Destroy cleans up HLS, tracks, Blob URLs, and pagehide listener
    controller.destroy();
    assert.equal(tracks.length, 0);
    assert.deepEqual(revokedBlobs, ['blob:preview-1', 'blob:preview-2']);
    assert.ok(hlsEvents.includes('destroy'));
    assert.equal(pagehideListeners.length, 0);
});

// =========================================================================
// CORRECTIVE01: R5 Lossless Fidelity, R1 Format-Before-Upload (FMT-31), R4 Async Session Ownership
// =========================================================================

function createFormatterModalHarness() {
    const byId = new Map();
    const docListeners = {};
    const makeEl = (id, tag = 'DIV') => {
        const listeners = {};
        const attrs = {};
        const classes = new Set();
        const children = [];
        const el = {
            id,
            tagName: tag.toUpperCase(),
            value: '',
            checked: false,
            disabled: false,
            hidden: false,
            textContent: '',
            style: {},
            children,
            parentNode: null,
            textTracks: [],
            currentTime: 0,
            duration: 60,
            classList: {
                add: (c) => classes.add(c),
                remove: (c) => classes.delete(c),
                toggle: (c, f) => (f === undefined ? (classes.has(c) ? classes.delete(c) : classes.add(c)) : (f ? classes.add(c) : classes.delete(c))),
                contains: (c) => classes.has(c)
            },
            setAttribute: (k, v) => { attrs[k] = String(v); },
            getAttribute: (k) => (k in attrs ? attrs[k] : null),
            removeAttribute: (k) => { delete attrs[k]; },
            appendChild: (c) => { c.parentNode = el; children.push(c); return c; },
            removeChild: (c) => { const i = children.indexOf(c); if (i >= 0) children.splice(i, 1); c.parentNode = null; },
            replaceChildren: (...args) => { children.splice(0, children.length, ...args); },
            querySelectorAll: (sel) => {
                if (sel === '[data-preset-id]') return children.filter((c) => c.getAttribute && c.getAttribute('data-preset-id'));
                return [];
            },
            addEventListener: (ev, fn) => { (listeners[ev] = listeners[ev] || []).push(fn); },
            removeEventListener: (ev, fn) => { if (listeners[ev]) listeners[ev] = listeners[ev].filter((h) => h !== fn); },
            dispatch: (ev, payload = {}) => { (listeners[ev] || []).slice().forEach((fn) => fn(Object.assign({ target: el, preventDefault() {} }, payload))); },
            click() { this.dispatch('click'); },
            focus() {},
            pause() {},
            load() {},
            canPlayType() { return ''; }
        };
        if (id) byId.set(id, el);
        return el;
    };

    const ids = [
        ['subtitleFormatterModal', 'DIV'], ['vttFmtTitle', 'H3'], ['vttFmtBadges', 'DIV'],
        ['vttFmtAlert', 'DIV'], ['vttFmtConflictBox', 'DIV'], ['vttFmtConflictReloadBtn', 'BUTTON'],
        ['vttFmtNewMetaBar', 'DIV'], ['vttFmtNewLangInput', 'INPUT'], ['vttFmtNewLabelInput', 'INPUT'],
        ['vttFmtNewAccessSelect', 'SELECT'], ['vttFmtNewOrderInput', 'INPUT'], ['vttFmtNewDefaultCheckbox', 'INPUT'],
        ['vttFmtCloseBtn', 'BUTTON'], ['vttFmtCancelBtn', 'BUTTON'], ['vttFmtPreviewVideo', 'VIDEO'],
        ['vttFmtPreviewStatus', 'DIV'], ['vttFmtSeekBackBtn', 'BUTTON'], ['vttFmtSeekFwdBtn', 'BUTTON'],
        ['vttFmtSeekSelectedCueBtn', 'BUTTON'], ['vttFmtCueCount', 'SPAN'], ['vttFmtCueList', 'DIV'],
        ['vttFmtScopeTrack', 'INPUT'], ['vttFmtScopeCue', 'INPUT'], ['vttFmtScopeCueLabel', 'SPAN'],
        ['vttFmtPresets', 'DIV'], ['vttFmtFontFamily', 'SELECT'], ['vttFmtFontSize', 'INPUT'],
        ['vttFmtFontSizeValue', 'STRONG'], ['vttFmtBold', 'INPUT'], ['vttFmtItalic', 'INPUT'],
        ['vttFmtUnderline', 'INPUT'], ['vttFmtColor', 'INPUT'], ['vttFmtBgColor', 'INPUT'],
        ['vttFmtBgOpacity', 'INPUT'], ['vttFmtBgOpacityValue', 'STRONG'], ['vttFmtShadowMode', 'SELECT'],
        ['vttFmtPlacementPreset', 'SELECT'], ['vttFmtLine', 'INPUT'], ['vttFmtLineValue', 'STRONG'],
        ['vttFmtPosition', 'INPUT'], ['vttFmtPositionValue', 'STRONG'], ['vttFmtWidth', 'INPUT'],
        ['vttFmtWidthValue', 'STRONG'], ['vttFmtAlign', 'SELECT'], ['vttFmtSelectedCueBox', 'DIV'],
        ['vttFmtSelectedCueTiming', 'DIV'], ['vttFmtCueLineBreakInput', 'TEXTAREA'], ['vttFmtCueLineBreakError', 'DIV'],
        ['vttFmtApplyLineBreakBtn', 'BUTTON'], ['vttFmtSoftWrapBtn', 'BUTTON'], ['vttFmtResetLineBreakBtn', 'BUTTON'],
        ['vttFmtClearCueOverrideBtn', 'BUTTON'], ['vttFmtImportBtn', 'BUTTON'], ['vttFmtImportFileInput', 'INPUT'],
        ['vttFmtExportBtn', 'BUTTON'], ['vttFmtResetDefaultBtn', 'BUTTON'], ['vttFmtRestoreOriginalBtn', 'BUTTON'],
        ['vttFmtSaveBtn', 'BUTTON']
    ];
    for (const [id, tag] of ids) makeEl(id, tag);

    const body = makeEl('', 'BODY');
    const doc = {
        body,
        activeElement: null,
        getElementById: (id) => byId.get(id) || null,
        createElement: (tag) => makeEl('', tag),
        addEventListener: (ev, fn) => { (docListeners[ev] = docListeners[ev] || []).push(fn); }
    };
    const win = {
        confirm: () => true,
        addEventListener() {},
        removeEventListener() {}
    };
    const blobs = [];
    const revoked = [];
    const urlApi = {
        createObjectURL: (b) => { const u = 'blob:t-' + (blobs.length + 1); blobs.push({ u, b }); return u; },
        revokeObjectURL: (u) => { revoked.push(u); }
    };
    return { doc, win, byId, blobs, revoked, urlApi };
}

test('R5: Opening untouched WebVTT emits ZERO managed STYLE, preserves foreign STYLE + inline <b>/<i>/<u>, and sparse per-cue overrides survive track-wide edits', () => {
    const externalVtt = [
        'WEBVTT',
        '',
        'STYLE',
        '::cue(.author-note) {',
        '  color: #cccccc;',
        '}',
        '',
        '00:00:01.000 --> 00:00:04.000',
        '<b>Trần Bình An</b> <i>bước vào</i> <u>Ly Châu</u>.',
        '',
        '00:00:05.000 --> 00:00:08.000',
        'Một câu thoại bình thường.'
    ].join('\n');

    const doc = Core.parseWebVtt(externalVtt);
    const initialState = Core.deriveInitialFormattingState(doc);
    assert.equal(initialState.trackStyleActive, false);

    // 1. Serializing untouched document does NOT inject a fabricated managed STYLE block!
    const untouchedOut = Core.serializeWebVtt(doc, initialState);
    assert.doesNotMatch(untouchedOut.vttText, /kiemlai-vtt-formatter-v1/);
    assert.match(untouchedOut.vttText, /::cue\(\.author-note\)/);
    assert.match(untouchedOut.vttText, /<b>Trần Bình An<\/b> <i>bước vào<\/i> <u>Ly Châu<\/u>\./);

    // 2. Sparse per-cue override (only color on cue 1) survives track-wide fontSize edit without clobbering!
    const edited = Core.deriveInitialFormattingState(doc);
    edited.cueOverrides[1] = { style: { color: '#ffd700' } };
    edited.trackStyleActive = true;
    edited.trackStyle.fontSizePercent = 124;

    const pass1 = Core.serializeWebVtt(doc, edited);
    assert.match(pass1.vttText, /::cue\(\.author-note\)/);
    assert.match(pass1.vttText, /font-size: 124%;/);
    assert.match(pass1.vttText, /::cue\(\.kl-c1\) \{\n  color: #ffd700;\n\}/);

    // Round-trip reload preserves sparse per-cue color AND track-wide size without accumulating STYLE blocks
    const reparsed = Core.parseWebVtt(pass1.vttText);
    const reloaded = Core.deriveInitialFormattingState(reparsed);
    assert.equal(reloaded.trackStyleActive, true);
    assert.equal(reloaded.trackStyle.fontSizePercent, 124);
    assert.deepEqual(reloaded.cueOverrides[1].style, { color: '#ffd700' });

    // Changing another track-wide property keeps cue 1's sparse color untouched
    reloaded.trackStyle.bold = true;
    const pass2 = Core.serializeWebVtt(reparsed, reloaded);
    const managedCount = (pass2.vttText.match(/kiemlai-vtt-formatter-v1/g) || []).length;
    assert.equal(managedCount, 1);
    assert.match(pass2.vttText, /::cue\(\.kl-c1\) \{\n  color: #ffd700;\n\}/);
});

test('R1 (FMT-31): Format local WebVTT BEFORE initial upload performs ZERO server writes until single final DRAFT save', async () => {
    const h = createFormatterModalHarness();
    const calls = [];
    const savedCallbacks = [];

    const fetchFn = async (url, init = {}) => {
        calls.push({ method: init.method || 'GET', url, body: init.body });
        if (url.endsWith('/preview-playback')) {
            return { ok: true, status: 200, json: async () => ({ available: false, mode: 'UNAVAILABLE', reason: 'No video' }) };
        }
        if (url.endsWith('/subtitles/upload') && init.method === 'POST') {
            return {
                ok: true,
                status: 201,
                json: async () => ({
                    id: 'sub-new-1',
                    subtitleMediaAssetId: 'asset-new-1',
                    languageCode: 'vi',
                    displayLabel: 'Tiếng Việt Chuẩn',
                    publicationStatus: 'DRAFT',
                    accessMode: 'PUBLIC',
                    isDefault: true
                })
            };
        }
        throw new Error('Unexpected fetch: ' + url);
    };

    const modal = FormatterUi.initSubtitleFormatterModal({
        doc: h.doc,
        win: h.win,
        tracksApi: '/admin/screen/titles/t1/entries/e1/tracks',
        getCsrfHeaders: () => ({ 'X-CSRF-TOKEN': 'tok-1' }),
        onSaved: (data, meta) => savedCallbacks.push({ data, meta }),
        fetchFn,
        urlApi: h.urlApi
    });

    // Open new local .vtt -> format -> export: ZERO POST uploads!
    modal.openForNewSubtitle({
        rawVtt: SAMPLE_VTT,
        filename: 'ep01-vi.vtt',
        languageCode: 'vi',
        displayLabel: 'Tiếng Việt Chuẩn',
        accessMode: 'PUBLIC',
        isDefault: true,
        displayOrder: 0
    });
    await new Promise((r) => setTimeout(r, 20));

    h.byId.get('vttFmtLine').value = '74';
    h.byId.get('vttFmtLine').dispatch('input');
    h.byId.get('vttFmtExportBtn').click();

    const postsBeforeSave = calls.filter((c) => c.method === 'POST');
    assert.equal(postsBeforeSave.length, 0, 'Formatting & exporting unsaved subtitle must perform ZERO uploads');
    assert.equal(h.byId.get('vttFmtSaveBtn').textContent, 'Lưu thành phụ đề Bản nháp');

    // Single final save -> exactly ONE POST to /subtitles/upload returning DRAFT!
    h.byId.get('vttFmtSaveBtn').click();
    await new Promise((r) => setTimeout(r, 30));

    const postsAfterSave = calls.filter((c) => c.method === 'POST');
    assert.equal(postsAfterSave.length, 1);
    assert.equal(postsAfterSave[0].url, '/admin/screen/titles/t1/entries/e1/tracks/subtitles/upload');
    assert.equal(modal.getSession().mode, 'format');
    assert.equal(modal.getSession().subtitle.id, 'sub-new-1');
    assert.equal(modal.getSession().subtitle.publicationStatus, 'DRAFT');
    assert.equal(modal.getSession().loadedMediaAssetId, 'asset-new-1');
    assert.equal(savedCallbacks.length, 1);
    assert.equal(savedCallbacks[0].meta.created, true);
});

test('R4: Stale async callbacks (delayed content load, FileReader import, Save, and conflict reload) from closed/previous session never mutate active session', async () => {
    const h = createFormatterModalHarness();
    const deferred = {};
    const makeDeferred = (key) => new Promise((resolve) => { deferred[key] = resolve; });

    const VTT_A = 'WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nSubtitle A Content\n';
    const VTT_B = 'WEBVTT\n\n00:00:05.000 --> 00:00:07.000\nSubtitle B Authoritative\n';

    let pendingReaders = [];
    class ControlledFileReader {
        readAsText() { pendingReaders.push(this); }
        abort() { this.aborted = true; }
    }

    const fetchFn = (url, init = {}) => {
        if (url.endsWith('/preview-playback')) {
            return Promise.resolve({ ok: true, status: 200, json: async () => ({ available: false, mode: 'UNAVAILABLE' }) });
        }
        if (url.endsWith('/subtitles/sub-A/content')) {
            return makeDeferred('contentA').then(() => ({ ok: true, status: 200, text: async () => VTT_A }));
        }
        if (url.endsWith('/subtitles/sub-B/content')) {
            return Promise.resolve({ ok: true, status: 200, text: async () => VTT_B });
        }
        if (url.endsWith('/subtitles/sub-A/replace') && init.method === 'POST') {
            return makeDeferred('saveA').then(() => ({
                ok: true,
                status: 200,
                json: async () => ({ id: 'sub-A', subtitleMediaAssetId: 'asset-A-v2', languageCode: 'vi', displayLabel: 'A', publicationStatus: 'DRAFT' })
            }));
        }
        if (url.endsWith('/subtitles/sub-B/replace') && init.method === 'POST') {
            return makeDeferred('saveB').then(() => ({
                ok: true,
                status: 200,
                json: async () => ({ id: 'sub-B', subtitleMediaAssetId: 'asset-B-v2', languageCode: 'en', displayLabel: 'B', publicationStatus: 'DRAFT' })
            }));
        }
        throw new Error('Unexpected fetch: ' + url);
    };

    const modal = FormatterUi.initSubtitleFormatterModal({
        doc: h.doc,
        win: h.win,
        tracksApi: '/admin/screen/titles/t1/entries/e1/tracks',
        getCsrfHeaders: () => ({ 'X-CSRF-TOKEN': 'tok-r4' }),
        fetchFn,
        FileReaderCtor: ControlledFileReader,
        urlApi: h.urlApi
    });

    // 1. Open A -> close A BEFORE contentA resolves -> open B -> resolve contentA late
    modal.openForSubtitle({ id: 'sub-A', subtitleMediaAssetId: 'asset-A-v1', languageCode: 'vi', displayLabel: 'Sub A', publicationStatus: 'DRAFT' });
    const previewA = modal.getSession().previewController;
    modal.close();
    assert.equal(previewA.destroyed, true, 'Closing A must destroy preview controller immediately');

    await modal.openForSubtitle({ id: 'sub-B', subtitleMediaAssetId: 'asset-B-v1', languageCode: 'en', displayLabel: 'Sub B', publicationStatus: 'DRAFT' });
    // Now resolve A's delayed content fetch!
    deferred.contentA();
    await new Promise((r) => setTimeout(r, 20));

    assert.equal(modal.getSession().subtitle.id, 'sub-B');
    assert.equal(modal.getSession().loadedMediaAssetId, 'asset-B-v1');
    assert.equal(modal.getSession().parsedDoc.cues[0].originalPlainLines[0], 'Subtitle B Authoritative');

    // 2. Delayed FileReader import from previous session is aborted & ignored
    modal.handleLocalImportFile({ name: 'late.vtt', size: 100 });
    const staleReader = pendingReaders[0];
    modal.close();
    assert.equal(staleReader.aborted, true);
    await modal.openForSubtitle({ id: 'sub-B', subtitleMediaAssetId: 'asset-B-v1', languageCode: 'en', displayLabel: 'Sub B', publicationStatus: 'DRAFT' });
    staleReader.result = VTT_A;
    staleReader.onload();
    assert.equal(modal.getSession().parsedDoc.cues[0].originalPlainLines[0], 'Subtitle B Authoritative');

    // 3. Editing while Save is in flight in same session NEVER silently clears dirty flag!
    h.byId.get('vttFmtSaveBtn').click();
    // Simulate a newer edit arriving before saveB resolves
    h.byId.get('vttFmtBold').checked = true;
    h.byId.get('vttFmtBold').dispatch('change');
    deferred.saveB();
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(modal.getSession().loadedMediaAssetId, 'asset-B-v2');
    assert.equal(modal.getSession().dirty, true, 'Newer edits made during in-flight save must NOT be discarded');
});

test('HLS-CORS-FIX01: AdminVideoPreviewController does not force cross-origin withCredentials on hls.js while keeping same-origin auth and native HLS fallback', async () => {
    const capturedConfigs = [];
    const fetchCalls = [];
    const hlsEvents = [];

    class InspectableFakeHls {
        static isSupported() { return true; }
        static Events = { ERROR: 'hlsError' };
        constructor(config) {
            capturedConfigs.push(config);
        }
        on() {}
        loadSource(url) { hlsEvents.push('loadSource:' + url); }
        attachMedia() { hlsEvents.push('attachMedia'); }
        stopLoad() { hlsEvents.push('stopLoad'); }
        detachMedia() { hlsEvents.push('detachMedia'); }
        destroy() { hlsEvents.push('destroy'); }
    }

    const videoEl = {
        paused: false,
        currentTime: 0,
        duration: 60,
        src: '',
        textTracks: [],
        canPlayType: () => '',
        pause() { this.paused = true; },
        removeAttribute(name) { if (name === 'src') this.src = ''; },
        load() {},
        appendChild() {}
    };
    const statusEl = { style: {}, className: '', textContent: '' };

    const controller = new FormatterUi.AdminVideoPreviewController({
        videoEl,
        statusEl,
        tracksApi: '/admin/screen/titles/t1/entries/e1/tracks',
        fetchFn: async (url, init) => {
            fetchCalls.push({ url, init });
            return {
                ok: true,
                status: 200,
                json: async () => ({
                    available: true,
                    mode: 'HLS',
                    manifestUrl: '/admin/screen/titles/t1/entries/e1/tracks/preview-manifest.m3u8'
                })
            };
        },
        win: { addEventListener() {}, removeEventListener() {} },
        doc: { createElement: () => ({}) },
        urlApi: { createObjectURL: () => 'blob:x', revokeObjectURL() {} },
        hlsLoader: async () => InspectableFakeHls
    });

    const loaded = await controller.loadVideo();
    assert.equal(loaded.mode, 'HLS');
    assert.equal(fetchCalls.length, 1);
    assert.equal(fetchCalls[0].init.credentials, 'same-origin');
    assert.equal(capturedConfigs.length, 1);
    assert.equal(capturedConfigs[0].enableWorker, true);
    assert.equal(capturedConfigs[0].lowLatencyMode, false);
    assert.equal(capturedConfigs[0].startLevel, -1);
    assert.equal(
        capturedConfigs[0].xhrSetup,
        undefined,
        'Admin HLS preview must NOT attach unconditional xhrSetup forcing withCredentials=true on public cross-origin CDN requests'
    );
    assert.deepEqual(hlsEvents, [
        'loadSource:/admin/screen/titles/t1/entries/e1/tracks/preview-manifest.m3u8',
        'attachMedia'
    ]);

    controller.destroy();
    assert.ok(hlsEvents.includes('stopLoad'));
    assert.ok(hlsEvents.includes('detachMedia'));
    assert.ok(hlsEvents.includes('destroy'));

    // Native HLS fallback remains functional when hls.js is unsupported
    const nativeVideoEl = {
        src: '',
        canPlayType: (mime) => (mime === 'application/vnd.apple.mpegurl' ? 'maybe' : ''),
        pause() {},
        removeAttribute(name) { if (name === 'src') this.src = ''; },
        load() {}
    };
    const nativeController = new FormatterUi.AdminVideoPreviewController({
        videoEl: nativeVideoEl,
        statusEl,
        tracksApi: '/admin/screen/titles/t1/entries/e1/tracks',
        fetchFn: async () => ({
            ok: true,
            status: 200,
            json: async () => ({
                available: true,
                mode: 'HLS',
                manifestUrl: '/admin/screen/titles/t1/entries/e1/tracks/preview-manifest.m3u8'
            })
        }),
        win: { addEventListener() {}, removeEventListener() {} },
        doc: { createElement: () => ({}) },
        urlApi: { createObjectURL: () => 'blob:y', revokeObjectURL() {} },
        hlsLoader: async () => ({ isSupported: () => false })
    });

    await nativeController.loadVideo();
    assert.equal(nativeController.mode, 'HLS_NATIVE');
    assert.equal(nativeVideoEl.src, '/admin/screen/titles/t1/entries/e1/tracks/preview-manifest.m3u8');
    nativeController.destroy();
    assert.equal(nativeVideoEl.src, '');
});

test('BAS-01..BAS-10: Bottom-anchored multiline WebVTT serialization, top/middle anchors, untouched import preservation, legacy line upgrade, and export/reimport round-trip', () => {
    const sampleVtt = [
        'WEBVTT',
        '',
        '00:00:01.000 --> 00:00:04.000',
        'Một dòng phụ đề ngắn.',
        '',
        '00:00:05.000 --> 00:00:09.000',
        'Dòng đầu tiên dài hơn để kiểm tra.',
        'Dòng thứ hai mở rộng lên trên.',
        '',
        '00:00:10.000 --> 00:00:14.000 line:80%',
        'Câu đã có line:80% sẵn từ tệp nhập.'
    ].join('\n');

    const parsed = Core.parseWebVtt(sampleVtt);

    // 1. BAS-08: Untouched imported cues retain exact original line settings verbatim
    const untouchedState = Core.deriveInitialFormattingState(parsed);
    const untouchedOut = Core.serializeWebVtt(parsed, untouchedState).vttText;
    assert.ok(untouchedOut.includes('00:00:01.000 --> 00:00:04.000\n'), 'Untouched cue without line stays untouched');
    assert.ok(untouchedOut.includes('00:00:10.000 --> 00:00:14.000 line:80%\n'), 'Untouched cue with line:80% stays verbatim without forcing ,end');

    // 2. BAS-01..BAS-03: Ordinary lower placement defaults to bottom-anchored line:<N>%,end
    const bottomState = Core.deriveInitialFormattingState(parsed);
    bottomState.trackPlacement = { preset: 'custom', line: 83, lineAlign: null, position: 50, align: 'center', size: 88 };
    const bottomOut = Core.serializeWebVtt(parsed, bottomState).vttText;
    assert.ok(bottomOut.includes('00:00:01.000 --> 00:00:04.000 line:83%,end position:50% size:88% align:center'));
    assert.ok(bottomOut.includes('00:00:05.000 --> 00:00:09.000 line:83%,end position:50% size:88% align:center'));

    // 3. Built-in presets & PLACEMENT_PRESETS anchor semantics: bottom/aboveHardsub -> end, middle -> center, top -> start
    assert.equal(Core.PLACEMENT_PRESETS.bottom.lineAlign, 'end');
    assert.equal(Core.PLACEMENT_PRESETS.aboveHardsub.lineAlign, 'end');
    assert.equal(Core.PLACEMENT_PRESETS.middle.lineAlign, 'center');
    assert.equal(Core.PLACEMENT_PRESETS.top.lineAlign, 'start');

    const aboveOut = Core.serializeWebVtt(parsed, Core.applyPresetToState(Core.createDefaultFormattingState(), 'dark-box')).vttText;
    assert.ok(aboveOut.includes('line:74%,end'), 'aboveHardsub / dark-box preset emits line:74%,end');

    const topOut = Core.serializeWebVtt(parsed, Core.applyPresetToState(Core.createDefaultFormattingState(), 'top-subtitle')).vttText;
    assert.ok(topOut.includes('line:12%,start'), 'BAS-07: top preset emits line:12%,start');

    const midState = Core.deriveInitialFormattingState(parsed);
    midState.trackPlacement = Object.assign({}, Core.PLACEMENT_PRESETS.middle);
    const midOut = Core.serializeWebVtt(parsed, midState).vttText;
    assert.ok(midOut.includes('line:50%,center'), 'middle preset emits line:50%,center');

    // 4. BAS-06: Per-cue vertical anchor override works independently of track placement
    const perCueState = Core.deriveInitialFormattingState(parsed);
    perCueState.trackPlacement = { preset: 'aboveHardsub', line: 74, lineAlign: 'end', position: 50, align: 'center', size: 88 };
    perCueState.cueOverrides[0] = { placement: { preset: 'top', line: 12, lineAlign: 'start' } };
    const perCueOut = Core.serializeWebVtt(parsed, perCueState).vttText;
    assert.ok(perCueOut.includes('00:00:01.000 --> 00:00:04.000 line:12%,start'));
    assert.ok(perCueOut.includes('00:00:05.000 --> 00:00:09.000 line:74%,end'));

    // 5. Upgrading legacy imported line:80% via explicit lineAlign='end' preserves 80% -> line:80%,end
    const upgradeState = Core.deriveInitialFormattingState(parsed);
    upgradeState.trackPlacement = { preset: 'custom', line: null, lineAlign: 'end', position: null, align: null, size: null };
    const upgradeOut = Core.serializeWebVtt(parsed, upgradeState).vttText;
    assert.ok(upgradeOut.includes('00:00:10.000 --> 00:00:14.000 line:80%,end\n'), 'Existing line:80% upgrades cleanly to line:80%,end');
    assert.ok(upgradeOut.includes('00:00:01.000 --> 00:00:04.000\n'), 'Cue without line is not fabricated when only lineAlign is set in core');

    // 6. BAS-09 & BAS-10: Export/reimport round-trip preserves exact line alignment, timestamps, cue count & dialogue
    const reparsed = Core.parseWebVtt(bottomOut);
    assert.equal(reparsed.cues.length, 3);
    assert.equal(reparsed.cues[0].settingsMap.line, '83%,end');
    assert.deepEqual(Core.parseCueLineSetting(reparsed.cues[0].settingsMap.line), {
        raw: '83%,end',
        value: '83%',
        percent: 83,
        lineAlign: 'end'
    });
    const roundTripped = Core.serializeWebVtt(reparsed, Core.deriveInitialFormattingState(reparsed)).vttText;
    assert.ok(roundTripped.includes('line:83%,end'));
    assert.equal(Core.verifySemanticPreservation(parsed, roundTripped).preserved, true);
});
