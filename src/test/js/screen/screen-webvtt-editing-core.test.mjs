import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const Core = require('../../../main/resources/static/js/screen/screen-webvtt-formatter-core.js');
const EditingCore = require('../../../main/resources/static/js/screen/screen-webvtt-editing-core.js');
const FormatterUi = require('../../../main/resources/static/js/screen/screen-admin-subtitle-formatter.js');

const RICH_SAMPLE_VTT = [
    'WEBVTT - Kiếm Lai Tập 1',
    'Kind: captions',
    'Language: vi',
    '',
    'REGION',
    'id:top-note',
    'width:80%',
    '',
    'STYLE',
    '::cue(.author-note) {',
    '  color: #cccccc;',
    '}',
    '',
    'NOTE Bản dịch tiếng Việt tập 1.',
    '',
    'dup-id',
    '00:00:01.000 --> 00:00:04.000',
    'Trần Bình An bước vào ngõ Nê Bình.',
    '',
    'dup-id',
    '00:00:05.000 --> 00:00:08.500',
    'Tuyết rơi trắng xóa khắp trấn nhỏ.',
    '',
    '00:00:09.000 --> 00:00:12.250',
    'Một thanh kiếm gỗ đeo ngang lưng.'
].join('\n');

function createStudioModalHarness() {
    const byId = new Map();
    const docListeners = {};
    const makeEl = (id, tag = 'DIV', type = '') => {
        const listeners = {};
        const attrs = {};
        const classes = new Set();
        const children = [];
        const el = {
            id,
            tagName: tag.toUpperCase(),
            type: type || (tag.toUpperCase() === 'INPUT' ? 'text' : ''),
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
            duration: 600,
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
                if (sel === '.vtt-fmt-cue-item') return children.filter((c) => c.classList && c.classList.contains('vtt-fmt-cue-item'));
                return [];
            },
            addEventListener: (ev, fn) => { (listeners[ev] = listeners[ev] || []).push(fn); },
            removeEventListener: (ev, fn) => { if (listeners[ev]) listeners[ev] = listeners[ev].filter((h) => h !== fn); },
            dispatch: (ev, payload = {}) => {
                const evt = Object.assign({ target: el, preventDefault() { this.defaultPrevented = true; }, defaultPrevented: false }, payload);
                (listeners[ev] || []).slice().forEach((fn) => fn(evt));
                return evt;
            },
            click() { this.dispatch('click'); },
            focus() { doc.activeElement = el; },
            blur() { if (doc.activeElement === el) doc.activeElement = null; this.dispatch('blur'); },
            pause() {},
            load() {},
            canPlayType() { return ''; }
        };
        if (id) byId.set(id, el);
        return el;
    };

    const defs = [
        ['subtitleFormatterModal', 'DIV'], ['vttFmtTitle', 'H3'], ['vttFmtBadges', 'DIV'],
        ['vttFmtAlert', 'DIV'], ['vttFmtConflictBox', 'DIV'], ['vttFmtConflictReloadBtn', 'BUTTON'],
        ['vttFmtNewMetaBar', 'DIV'], ['vttFmtNewLangInput', 'INPUT', 'text'], ['vttFmtNewLabelInput', 'INPUT', 'text'],
        ['vttFmtNewAccessSelect', 'SELECT'], ['vttFmtNewOrderInput', 'INPUT', 'number'], ['vttFmtNewDefaultCheckbox', 'INPUT', 'checkbox'],
        ['vttFmtCloseBtn', 'BUTTON'], ['vttFmtCancelBtn', 'BUTTON'],
        ['vttFmtUndoBtn', 'BUTTON'], ['vttFmtRedoBtn', 'BUTTON'],
        ['vttFmtPreviewVideo', 'VIDEO'], ['vttFmtPreviewStatus', 'DIV'],
        ['vttFmtSeekBackBtn', 'BUTTON'], ['vttFmtSeekFwdBtn', 'BUTTON'], ['vttFmtSeekSelectedCueBtn', 'BUTTON'],
        ['vttFmtCueCount', 'SPAN'], ['vttFmtOverlapSummaryBadge', 'SPAN'],
        ['vttFmtAddCueBeforeBtn', 'BUTTON'], ['vttFmtAddCueAfterBtn', 'BUTTON'],
        ['vttFmtAddCueAtPlayheadBtn', 'BUTTON'], ['vttFmtDeleteCueBtn', 'BUTTON'],
        ['vttFmtCueNavBar', 'DIV'], ['vttFmtCuePagePrevBtn', 'BUTTON'], ['vttFmtCuePageNextBtn', 'BUTTON'],
        ['vttFmtCueWindowInfo', 'SPAN'], ['vttFmtCueJumpInput', 'INPUT', 'number'], ['vttFmtCueJumpBtn', 'BUTTON'],
        ['vttFmtCueList', 'DIV'],
        ['vttFmtScopeTrack', 'INPUT', 'radio'], ['vttFmtScopeCue', 'INPUT', 'radio'], ['vttFmtScopeCueLabel', 'SPAN'],
        ['vttFmtPresets', 'DIV'], ['vttFmtFontFamily', 'SELECT'], ['vttFmtFontSize', 'INPUT', 'range'],
        ['vttFmtFontSizeValue', 'STRONG'], ['vttFmtBold', 'INPUT', 'checkbox'], ['vttFmtItalic', 'INPUT', 'checkbox'],
        ['vttFmtUnderline', 'INPUT', 'checkbox'], ['vttFmtColor', 'INPUT', 'color'], ['vttFmtBgColor', 'INPUT', 'color'],
        ['vttFmtBgOpacity', 'INPUT', 'range'], ['vttFmtBgOpacityValue', 'STRONG'], ['vttFmtShadowMode', 'SELECT'],
        ['vttFmtPlacementPreset', 'SELECT'], ['vttFmtLine', 'INPUT', 'range'], ['vttFmtLineValue', 'STRONG'],
        ['vttFmtLineAlign', 'SELECT'],
        ['vttFmtPosition', 'INPUT', 'range'], ['vttFmtPositionValue', 'STRONG'], ['vttFmtWidth', 'INPUT', 'range'],
        ['vttFmtWidthValue', 'STRONG'], ['vttFmtAlign', 'SELECT'], ['vttFmtSelectedCueBox', 'DIV'],
        ['vttFmtSelectedCueTiming', 'DIV'], ['vttFmtSelectedCueOverlapWarn', 'DIV'],
        ['vttFmtCueStartInput', 'INPUT', 'text'], ['vttFmtCueEndInput', 'INPUT', 'text'],
        ['vttFmtCueStartMinusBtn', 'BUTTON'], ['vttFmtCueStartPlusBtn', 'BUTTON'],
        ['vttFmtCueEndMinusBtn', 'BUTTON'], ['vttFmtCueEndPlusBtn', 'BUTTON'],
        ['vttFmtSetStartFromPlayheadBtn', 'BUTTON'], ['vttFmtSetEndFromPlayheadBtn', 'BUTTON'],
        ['vttFmtApplyTimingBtn', 'BUTTON'], ['vttFmtCueTimingError', 'DIV'],
        ['vttFmtCueLineBreakInput', 'TEXTAREA'], ['vttFmtCueLineBreakError', 'DIV'],
        ['vttFmtApplyCueTextBtn', 'BUTTON'], ['vttFmtApplyLineBreakBtn', 'BUTTON'],
        ['vttFmtSoftWrapBtn', 'BUTTON'], ['vttFmtResetLineBreakBtn', 'BUTTON'],
        ['vttFmtClearCueOverrideBtn', 'BUTTON'], ['vttFmtImportBtn', 'BUTTON'], ['vttFmtImportFileInput', 'INPUT', 'file'],
        ['vttFmtExportBtn', 'BUTTON'], ['vttFmtResetDefaultBtn', 'BUTTON'], ['vttFmtRestoreOriginalBtn', 'BUTTON'],
        ['vttFmtSaveBtn', 'BUTTON']
    ];
    for (const [id, tag, type] of defs) makeEl(id, tag, type);

    const body = makeEl('', 'BODY');
    const doc = {
        body,
        activeElement: null,
        getElementById: (id) => byId.get(id) || null,
        createElement: (tag) => makeEl('', tag),
        addEventListener: (ev, fn) => { (docListeners[ev] = docListeners[ev] || []).push(fn); },
        dispatchKeydown: (evtPayload) => {
            const evt = Object.assign({
                target: doc.activeElement || body,
                ctrlKey: false,
                metaKey: false,
                shiftKey: false,
                altKey: false,
                isComposing: false,
                keyCode: 0,
                key: '',
                preventDefault() { this.defaultPrevented = true; },
                defaultPrevented: false
            }, evtPayload);
            (docListeners.keydown || []).slice().forEach((fn) => fn(evt));
            return evt;
        }
    };
    const confirmCalls = [];
    let confirmReturn = true;
    const win = {
        confirm: (msg) => { confirmCalls.push(msg); return confirmReturn; },
        setConfirmReturn: (v) => { confirmReturn = v; },
        addEventListener() {},
        removeEventListener() {}
    };
    const blobs = [];
    const revoked = [];
    const urlApi = {
        createObjectURL: (b) => { const u = 'blob:h4-' + (blobs.length + 1); blobs.push({ u, b }); return u; },
        revokeObjectURL: (u) => { revoked.push(u); }
    };
    return { doc, win, byId, blobs, revoked, urlApi, confirmCalls };
}

test('H4-01: Stable internal cue identity works with missing and duplicated imported WebVTT cue IDs', () => {
    const parsed = Core.parseWebVtt(RICH_SAMPLE_VTT);
    const studio = EditingCore.createStudioDocumentController(parsed);
    const st0 = studio.getState();

    assert.equal(st0.cueCount, 3);
    // Two cues share identical imported ID 'dup-id' and third has null ID — internal cueKeys must all be unique!
    assert.equal(st0.cues[0].id, 'dup-id');
    assert.equal(st0.cues[1].id, 'dup-id');
    assert.equal(st0.cues[2].id, null);
    const keys = new Set(st0.cues.map((c) => c.cueKey));
    assert.equal(keys.size, 3);

    const k0 = st0.cues[0].cueKey;
    const k1 = st0.cues[1].cueKey;
    const k2 = st0.cues[2].cueKey;

    // Style second 'dup-id' cue only
    studio.updateStyleField('cue', k1, 'color', '#ffd700');
    // Insert cue before first cue, then edit k1 timing so it moves past k2
    studio.addCueBefore(k0, { text: 'Câu chèn đầu tiên' });
    const moveRes = studio.editCueTiming(k1, '00:00:15.000', '00:00:18.000');
    assert.equal(moveRes.ok, true);
    assert.equal(moveRes.reordered, true);

    const stAfter = studio.getState();
    assert.equal(stAfter.selectedCueKey, k1, 'Edited cue remains selected after reordering');
    assert.equal(stAfter.cues[3].cueKey, k1, 'Moved cue is now at last slot with same stable cueKey');
    assert.equal(stAfter.cues[3].id, 'dup-id');
    assert.deepEqual(stAfter.formattingState.cueOverridesByKey[k1].style, { color: '#ffd700' });
    assert.equal(stAfter.formattingState.cueOverridesByKey[k0], undefined);
    assert.equal(stAfter.formattingState.cueOverridesByKey[k2], undefined);

    const out = studio.serialize();
    assert.match(out.vttText, /::cue\(\.kl-c3\) \{\n  color: #ffd700;\n\}/);
    assert.match(out.vttText, /<c\.kl-c3>Tuyết rơi trắng xóa khắp trấn nhỏ\.<\/c>/);
    assert.doesNotMatch(out.vttText, /<c\.kl-c1>/);
});

test('H4-02: Cue insertion before, after, and at playhead preserves untouched cues and metadata', () => {
    const parsed = Core.parseWebVtt(RICH_SAMPLE_VTT);
    const studio = EditingCore.createStudioDocumentController(parsed);
    const [c0, c1, c2] = studio.getState().cues;

    // Insert before c0
    const beforeRes = studio.addCueBefore(c0.cueKey, { text: 'Mở đầu tập phim' });
    assert.equal(beforeRes.ok, true);
    assert.equal(studio.getState().cueCount, 4);
    assert.equal(studio.getState().cues[0].cueKey, beforeRes.cueKey);
    assert.equal(studio.getState().cues[0].startMs, 0);
    assert.equal(studio.getState().cues[0].endMs, 1000);

    // Insert after c1
    const afterRes = studio.addCueAfter(c1.cueKey, { text: 'Câu nối tiếp sau câu 2' });
    assert.equal(afterRes.ok, true);
    assert.equal(studio.getState().cueCount, 5);
    assert.equal(afterRes.cue.startMs, 8500);
    assert.equal(afterRes.cue.endMs, 9000);

    // Insert at playhead 00:04:18.000 (Episode 1 representative annotation timestamp)
    const playheadRes = studio.addCueAtTime(258.0, { text: 'Trần Bình An — Thiếu niên ngõ Nê Bình' });
    assert.equal(playheadRes.ok, true);
    assert.equal(playheadRes.cue.startText, '00:04:18.000');
    assert.equal(playheadRes.cue.endText, '00:04:20.000');
    assert.equal(studio.getState().cueCount, 6);
    assert.equal(studio.getState().cues[5].cueKey, playheadRes.cueKey);

    // Verify metadata and untouched cues preserved verbatim through serialization
    const serialized = studio.serialize();
    assert.match(serialized.vttText, /^WEBVTT - Kiếm Lai Tập 1/m);
    assert.match(serialized.vttText, /Kind: captions\nLanguage: vi/);
    assert.match(serialized.vttText, /REGION\nid:top-note/);
    assert.match(serialized.vttText, /::cue\(\.author-note\)/);
    assert.match(serialized.vttText, /NOTE Bản dịch tiếng Việt tập 1\./);
    assert.ok(serialized.vttText.includes('00:04:18.000 --> 00:04:20.000\nTrần Bình An — Thiếu niên ngõ Nê Bình'));
    assert.ok(serialized.vttText.includes('00:00:09.000 --> 00:00:12.250\nMột thanh kiếm gỗ đeo ngang lưng.'));
});

test('H4-03: Vietnamese multiline dialogue editing, manual line breaks, and reversible soft wrap', () => {
    const parsed = Core.parseWebVtt(RICH_SAMPLE_VTT);
    const studio = EditingCore.createStudioDocumentController(parsed);
    const k0 = studio.getState().cues[0].cueKey;

    // Direct multiline Vietnamese + Unicode + allowed inline tags
    const editRes = studio.editCueText(
        k0,
        '<b>Trần Bình An</b> ngẩng đầu nhìn trời tuyết,\nmiệng khẽ đọc: 「Kiếm Lai — 剑来」.'
    );
    assert.equal(editRes.ok, true);
    assert.equal(editRes.mode, 'dialogue');
    assert.deepEqual(studio.getState().cues[0].originalPlainLines, [
        '<b>Trần Bình An</b> ngẩng đầu nhìn trời tuyết,',
        'miệng khẽ đọc: 「Kiếm Lai — 剑来」.'
    ]);

    // Reversible soft wrap on edited Vietnamese dialogue
    const wrapRes = studio.applySoftWrap(k0, 28);
    assert.equal(wrapRes.ok, true);
    assert.ok(studio.getState().formattingState.cueOverridesByKey[k0].lines.length >= 3);

    // Reset line breaks restores pre-wrap edited dialogue (NOT reverting the dialogue edit!)
    const resetRes = studio.resetCueLineBreaks(k0);
    assert.equal(resetRes.ok, true);
    assert.equal(studio.getState().formattingState.cueOverridesByKey[k0], undefined);
    assert.equal(studio.getState().cues[0].originalPlainLines.length, 2);

    // Strict manual line-break mode still blocks word tampering
    const badLb = studio.editCueText(k0, 'Lời thoại hoàn toàn khác.', { lineBreakOnly: true });
    assert.equal(badLb.ok, false);
    assert.match(badLb.error, /lời thoại gốc/);

    // Valid manual line-break-only edit succeeds and stays reversible
    const goodLb = studio.editCueText(
        k0,
        '<b>Trần Bình An</b> ngẩng đầu\nnhìn trời tuyết,\nmiệng khẽ đọc: 「Kiếm Lai — 剑来」.',
        { lineBreakOnly: true }
    );
    assert.equal(goodLb.ok, true);
    assert.equal(studio.getState().formattingState.cueOverridesByKey[k0].lines.length, 3);
});

test('H4-04: Timestamp parsing, millisecond precision, nudges, playhead, invalid rejection, and deterministic equal-start ordering', () => {
    // Parsing valid formats
    assert.equal(EditingCore.parseEditableTimestamp('00:04:18.250').ms, 258250);
    assert.equal(EditingCore.parseEditableTimestamp('04:18.005').ms, 258005);
    assert.equal(EditingCore.parseEditableTimestamp('04:18.005').canonicalText, '00:04:18.005');
    assert.equal(EditingCore.parseEditableTimestamp('100:59:59.999').valid, true);
    assert.equal(EditingCore.parseEditableTimestamp('00:00:00.000').ms, 0);

    // Rejecting invalid formats with Vietnamese feedback
    assert.equal(EditingCore.parseEditableTimestamp('').valid, false);
    assert.equal(EditingCore.parseEditableTimestamp('-00:00:01.000').valid, false);
    assert.match(EditingCore.parseEditableTimestamp('00:00:01,250').error, /SRT/);
    assert.equal(EditingCore.parseEditableTimestamp('00:60:00.000').valid, false);
    assert.equal(EditingCore.parseEditableTimestamp('00:00:60.000').valid, false);
    assert.equal(EditingCore.parseEditableTimestamp('00:00:01.5').valid, false);
    assert.equal(EditingCore.parseEditableTimestamp(NaN).valid, false);
    assert.equal(EditingCore.parseEditableTimestamp(Infinity).valid, false);
    assert.equal(EditingCore.parseEditableTimestamp(-1).valid, false);

    // Range checks
    assert.equal(EditingCore.validateTimestampRange('00:00:02.000', '00:00:02.000').valid, false);
    assert.equal(EditingCore.validateTimestampRange('00:00:02.500', '00:00:02.499').valid, false);
    assert.equal(EditingCore.validateTimestampRange('00:00:02.500', '00:00:02.501').valid, true);

    const parsed = Core.parseWebVtt(RICH_SAMPLE_VTT);
    const studio = EditingCore.createStudioDocumentController(parsed);
    const [c0, c1, c2] = studio.getState().cues;
    const beforeVtt = studio.serialize().vttText;

    // Invalid edits do NOT corrupt document or push history
    const badRange = studio.editCueTiming(c0.cueKey, '00:00:05.000', '00:00:04.000');
    assert.equal(badRange.ok, false);
    assert.equal(studio.getState().undoCount, 0);
    assert.equal(studio.serialize().vttText, beforeVtt);

    const badNudge = studio.nudgeCueTiming(c0.cueKey, 'start', -2000); // would become -1000ms
    assert.equal(badNudge.ok, false);
    assert.equal(studio.getState().cues[0].startMs, 1000);

    // Valid millisecond edit + nudge + set from playhead
    assert.equal(studio.editCueTiming(c0.cueKey, '00:00:01.001', '00:00:04.002').ok, true);
    assert.equal(studio.nudgeCueTiming(c0.cueKey, 'end', 100).ok, true);
    assert.equal(studio.getState().cues[0].endText, '00:00:04.102');

    assert.equal(studio.setCueEdgeFromPlayhead(c0.cueKey, 'start', 2.345).ok, true);
    assert.equal(studio.getState().cues[0].startText, '00:00:02.345');

    // Equal-start cues are deterministically preserved without dropping or merging
    assert.equal(studio.editCueTiming(c2.cueKey, '00:00:05.000', '00:00:07.000').ok, true);
    const cuesAfterEqualStart = studio.getState().cues;
    assert.equal(cuesAfterEqualStart.length, 3);
    assert.equal(cuesAfterEqualStart[1].cueKey, c1.cueKey);
    assert.equal(cuesAfterEqualStart[2].cueKey, c2.cueKey);
    assert.equal(cuesAfterEqualStart[1].startMs, 5000);
    assert.equal(cuesAfterEqualStart[2].startMs, 5000);
});

test('H4-05: Simultaneous overlapping cues warn cleanly without blocking and support independent formatting & positioning (Episode 1 00:04:18 case)', () => {
    const ep1Vtt = [
        'WEBVTT - Kiếm Lai Tập 1',
        '',
        '00:04:17.500 --> 00:04:21.000',
        'Ngươi là ai mà dám xông vào Ly Châu Động Thiên?',
        '',
        '00:04:21.000 --> 00:04:24.000',
        'Tại hạ chỉ là một thiếu niên đốt lò gốm.'
    ].join('\n');

    const studio = EditingCore.createStudioDocumentController(Core.parseWebVtt(ep1Vtt));
    // Touching boundary (04:21.000 === 04:21.000) is NOT an overlap
    assert.equal(studio.getOverlaps().hasOverlaps, false);

    const dialogueKey = studio.getState().cues[0].cueKey;

    // Add simultaneous character-name annotation at 00:04:18.000 (258s)
    const addRes = studio.addCueAtTime(258.0, {
        durationMs: 2500,
        text: 'Tề Tĩnh Xuân\nSơn Nhai Thư Viện'
    });
    assert.equal(addRes.ok, true);
    const annotationKey = addRes.cueKey;

    // Overlap is warned, NOT prohibited
    const overlaps = studio.getOverlaps();
    assert.equal(overlaps.hasOverlaps, true);
    assert.equal(overlaps.overlapPairCount, 1);
    assert.equal(overlaps.overlappingCueCount, 2);
    assert.equal(overlaps.overlappingKeys[dialogueKey], true);
    assert.equal(overlaps.overlappingKeys[annotationKey], true);

    // Give dialogue bottom placement and annotation middle-left placement + gold bold style independently
    studio.updatePlacement('cue', dialogueKey, (p) => {
        p.preset = 'bottom';
        p.line = 88;
        p.lineAlign = 'end';
        p.position = 50;
        p.align = 'center';
        p.size = 88;
    });
    studio.updatePlacement('cue', annotationKey, (p) => {
        p.preset = 'custom';
        p.line = 50;
        p.lineAlign = 'center';
        p.position = 18;
        p.align = 'start';
        p.size = 44;
    });
    studio.updateStyleField('cue', annotationKey, 'color', '#ffd700');
    studio.updateStyleField('cue', annotationKey, 'bold', true);

    const serialized = studio.serialize();
    assert.equal(serialized.cueCount, 3);
    assert.match(serialized.vttText, /00:04:17\.500 --> 00:04:21\.000 line:88%,end position:50% size:88% align:center/);
    assert.match(serialized.vttText, /00:04:18\.000 --> 00:04:20\.500 line:50%,center position:18% size:44% align:start/);
    assert.match(serialized.vttText, /::cue\(\.kl-c1\) \{[^}]*font-weight: 700;[^}]*color: #ffd700;/s);
    assert.match(serialized.vttText, /<c\.kl-c1>Tề Tĩnh Xuân\nSơn Nhai Thư Viện<\/c>/);

    // Round-trip re-parse keeps both simultaneous cues & styles intact
    const reparsed = Core.parseWebVtt(serialized.vttText);
    assert.equal(reparsed.cues.length, 3);
    assert.equal(reparsed.cues[0].settingsMap.line, '88%,end');
    assert.equal(reparsed.cues[1].settingsMap.line, '50%,center');
    assert.equal(reparsed.cues[1].settingsMap.position, '18%');
});

test('H4-06 & H4-07: Deleting first, middle, last, and only cue + adding cue to header-only WebVTT', () => {
    // 1. Delete first, middle, last, and only cue
    const studio = EditingCore.createStudioDocumentController(Core.parseWebVtt(RICH_SAMPLE_VTT));
    const [c0, c1, c2] = studio.getState().cues;

    // Delete middle (c1)
    assert.equal(studio.deleteCue(c1.cueKey).ok, true);
    assert.deepEqual(studio.getState().cues.map((c) => c.cueKey), [c0.cueKey, c2.cueKey]);
    assert.equal(studio.getState().selectedCueKey, c2.cueKey);

    // Delete first (c0)
    assert.equal(studio.deleteCue(c0.cueKey).ok, true);
    assert.deepEqual(studio.getState().cues.map((c) => c.cueKey), [c2.cueKey]);
    assert.equal(studio.getState().selectedCueKey, c2.cueKey);

    // Delete only remaining cue (c2)
    studio.setScope('cue');
    assert.equal(studio.deleteCue(c2.cueKey).ok, true);
    assert.equal(studio.getState().cueCount, 0);
    assert.equal(studio.getState().selectedCueKey, null);
    assert.equal(studio.getState().scope, 'track');

    // Empty serialized output still preserves header, REGION, foreign STYLE, and NOTE!
    const emptyOut = studio.serialize();
    assert.equal(emptyOut.cueCount, 0);
    assert.match(emptyOut.vttText, /^WEBVTT - Kiếm Lai Tập 1/m);
    assert.match(emptyOut.vttText, /REGION\nid:top-note/);
    assert.match(emptyOut.vttText, /NOTE Bản dịch tiếng Việt tập 1\./);

    // Undo restores all 3 deleted cues in reverse order
    assert.equal(studio.undo().ok, true);
    assert.equal(studio.getState().cueCount, 1);
    assert.equal(studio.undo().ok, true);
    assert.equal(studio.getState().cueCount, 2);
    assert.equal(studio.undo().ok, true);
    assert.equal(studio.getState().cueCount, 3);
    assert.deepEqual(studio.getState().cues.map((c) => c.cueKey), [c0.cueKey, c1.cueKey, c2.cueKey]);

    // Delete last cue (c2) -> selects previous cue (c1)
    assert.equal(studio.deleteCue(c2.cueKey).ok, true);
    assert.equal(studio.getState().selectedCueKey, c1.cueKey);

    // 2. Header-only initially empty WebVTT document
    const headerOnly = Core.parseWebVtt('WEBVTT - Trống\n\n');
    const emptyStudio = EditingCore.createStudioDocumentController(headerOnly);
    assert.equal(emptyStudio.getState().cueCount, 0);
    assert.equal(emptyStudio.getState().selectedCueKey, null);

    const added = emptyStudio.addCueAtTime(12.5, { text: 'Câu đầu tiên trong tệp trống' });
    assert.equal(added.ok, true);
    assert.equal(emptyStudio.getState().cueCount, 1);
    assert.equal(emptyStudio.getState().selectedCueKey, added.cueKey);
    const out = emptyStudio.serialize();
    assert.match(out.vttText, /00:00:12\.500 --> 00:00:14\.500\nCâu đầu tiên trong tệp trống/);

    // Undo back to 0 cues, Redo back to 1 cue
    assert.equal(emptyStudio.undo().ok, true);
    assert.equal(emptyStudio.getState().cueCount, 0);
    assert.equal(emptyStudio.redo().ok, true);
    assert.equal(emptyStudio.getState().cueCount, 1);
});

test('H4-08: Insertion and deletion preserve unaffected per-cue formatting, placement, line breaks, and managed CSS class associations', () => {
    const parsed = Core.parseWebVtt(RICH_SAMPLE_VTT);
    const studio = EditingCore.createStudioDocumentController(parsed);
    const [c0, c1, c2] = studio.getState().cues;

    // Attach distinct overrides to c1 and c2
    studio.updateStyleField('cue', c1.cueKey, 'color', '#00ffaa');
    studio.updatePlacement('cue', c1.cueKey, (p) => { p.preset = 'top'; p.line = 12; p.lineAlign = 'start'; });
    studio.editCueText(c1.cueKey, 'Tuyết rơi trắng xóa\nkhắp trấn nhỏ.', { lineBreakOnly: true });
    studio.updateStyleField('cue', c2.cueKey, 'color', '#ff8800');

    // Insert new cue before c0 -> c1 shifts from index 1 -> 2, c2 shifts from index 2 -> 3
    studio.addCueBefore(c0.cueKey, { text: 'Mở đầu mới' });
    const outAfterInsert = studio.serialize().vttText;
    assert.match(outAfterInsert, /::cue\(\.kl-c2\) \{\n  color: #00ffaa;\n\}/);
    assert.match(outAfterInsert, /::cue\(\.kl-c3\) \{\n  color: #ff8800;\n\}/);
    assert.doesNotMatch(outAfterInsert, /::cue\(\.kl-c0\)/);
    assert.doesNotMatch(outAfterInsert, /::cue\(\.kl-c1\)/);
    assert.match(outAfterInsert, /<c\.kl-c2>Tuyết rơi trắng xóa\nkhắp trấn nhỏ\.<\/c>/);
    assert.match(outAfterInsert, /<c\.kl-c3>Một thanh kiếm gỗ đeo ngang lưng\.<\/c>/);

    // Delete c0 -> c1 shifts from index 2 -> 1, c2 shifts from index 3 -> 2
    studio.deleteCue(c0.cueKey);
    const outAfterDelete = studio.serialize().vttText;
    assert.match(outAfterDelete, /::cue\(\.kl-c1\) \{\n  color: #00ffaa;\n\}/);
    assert.match(outAfterDelete, /::cue\(\.kl-c2\) \{\n  color: #ff8800;\n\}/);
    assert.match(outAfterDelete, /00:00:05\.000 --> 00:00:08\.500 line:12%,start\n<c\.kl-c1>Tuyết rơi trắng xóa\nkhắp trấn nhỏ\.<\/c>/);

    // Round-trip re-parse verifies managed style associations stay bound to exact cues
    const reparsed = Core.parseWebVtt(outAfterDelete);
    const studio2 = EditingCore.createStudioDocumentController(reparsed);
    const st2 = studio2.getState();
    assert.equal(st2.formattingState.cueOverridesByKey[st2.cues[0].cueKey], undefined);
    assert.deepEqual(st2.formattingState.cueOverridesByKey[st2.cues[1].cueKey].style, { color: '#00ffaa' });
    assert.deepEqual(st2.formattingState.cueOverridesByKey[st2.cues[2].cueKey].style, { color: '#ff8800' });
});

test('H4-09, H4-10, H4-11: Unified Undo/Redo across edits & formatting, redo invalidation, bounded history, gesture coalescing, and keyboard/IME safety', () => {
    const parsed = Core.parseWebVtt(RICH_SAMPLE_VTT);
    const studio = EditingCore.createStudioDocumentController(parsed, { maxHistory: 5 });
    const k0 = studio.getState().cues[0].cueKey;

    // 1. Coalesced transient slider updates = ONE history entry
    studio.updateStyleField('track', null, 'fontSizePercent', 104, { transient: true });
    studio.updateStyleField('track', null, 'fontSizePercent', 110, { transient: true });
    studio.updateStyleField('track', null, 'fontSizePercent', 120, { transient: true });
    assert.equal(studio.getState().undoCount, 0, 'Transient drag does not push per-move history entries');
    studio.commitPendingGesture();
    assert.equal(studio.getState().undoCount, 1, 'Committed drag records exactly ONE history entry');
    assert.equal(studio.getState().formattingState.trackStyle.fontSizePercent, 120);

    // 2. Mix document & formatting edits + custom H6/H7 batch transaction
    studio.editCueText(k0, 'Lời thoại mới 1');
    studio.editCueTiming(k0, '00:00:01.100', '00:00:04.200');
    studio.applyPreset('dark-box');
    studio.commitCustomTransaction('future-batch-format', (draft) => {
        draft.formattingState.cueOverridesByKey[k0] = { style: { color: '#ff00ff' } };
    });
    assert.equal(studio.getState().undoCount, 5);

    // 3. Undo & Redo branch invalidation
    assert.equal(studio.undo().ok, true);
    assert.equal(studio.getState().canRedo, true);
    assert.equal(studio.getState().redoCount, 1);
    assert.equal(studio.getState().formattingState.cueOverridesByKey[k0], undefined);

    // New edit after Undo invalidates obsolete Redo branch!
    studio.editCueText(k0, 'Nhánh chỉnh sửa mới');
    assert.equal(studio.getState().canRedo, false);
    assert.equal(studio.getState().redoCount, 0);
    assert.equal(studio.redo().ok, false);

    // 4. Bounded history: push 10 more edits with maxHistory=5 -> undoCount stays capped at 5
    for (let i = 1; i <= 10; i++) {
        studio.editCueText(k0, 'Bản chỉnh #' + i);
    }
    assert.equal(studio.getState().undoCount, 5);

    // 5. Keyboard & IME shortcut classifier
    const textareaEl = { tagName: 'TEXTAREA' };
    const textInputEl = { tagName: 'INPUT', type: 'text' };
    const rangeInputEl = { tagName: 'INPUT', type: 'range' };
    const buttonEl = { tagName: 'BUTTON' };
    const contentEditableEl = { tagName: 'DIV', isContentEditable: true };

    assert.equal(EditingCore.classifyHistoryShortcut({ ctrlKey: true, key: 'z', target: buttonEl }, buttonEl), 'undo');
    assert.equal(EditingCore.classifyHistoryShortcut({ metaKey: true, key: 'z', target: buttonEl }, buttonEl), 'undo');
    assert.equal(EditingCore.classifyHistoryShortcut({ ctrlKey: true, shiftKey: true, key: 'Z', target: buttonEl }, buttonEl), 'redo');
    assert.equal(EditingCore.classifyHistoryShortcut({ ctrlKey: true, key: 'y', target: buttonEl }, buttonEl), 'redo');
    assert.equal(EditingCore.classifyHistoryShortcut({ ctrlKey: true, key: 'z', target: rangeInputEl }, rangeInputEl), 'undo');

    // Must NOT intercept inside native text inputs, AltGr, or Vietnamese IME composition!
    assert.equal(EditingCore.classifyHistoryShortcut({ ctrlKey: true, key: 'z', target: textareaEl }, textareaEl), null);
    assert.equal(EditingCore.classifyHistoryShortcut({ ctrlKey: true, key: 'y', target: textInputEl }, textInputEl), null);
    assert.equal(EditingCore.classifyHistoryShortcut({ ctrlKey: true, key: 'z', target: contentEditableEl }, contentEditableEl), null);
    assert.equal(EditingCore.classifyHistoryShortcut({ ctrlKey: true, key: 'z', isComposing: true, target: buttonEl }, buttonEl), null);
    assert.equal(EditingCore.classifyHistoryShortcut({ ctrlKey: true, key: 'z', keyCode: 229, target: buttonEl }, buttonEl), null);
    assert.equal(EditingCore.classifyHistoryShortcut({ ctrlKey: true, altKey: true, key: 'z', target: buttonEl }, buttonEl), null);
});

test('H4-12 & H4-13: Intentional edits pass verification while semantic drift, unsafe HTML, unsupported tags, and >2 MiB remain strictly blocked', () => {
    const sourceDoc = Core.parseWebVtt(RICH_SAMPLE_VTT);
    const studio = EditingCore.createStudioDocumentController(sourceDoc);
    const k0 = studio.getState().cues[0].cueKey;

    studio.editCueText(k0, 'Lời thoại đã chỉnh sửa có chủ đích.');
    const intendedDoc = studio.getIntendedDoc();
    const serialized = studio.serialize();

    // Immutable sourceDoc was NEVER mutated
    assert.equal(sourceDoc.cues[0].originalPlainLines[0], 'Trần Bình An bước vào ngõ Nê Bình.');
    // Verification passes against intendedDoc
    assert.equal(Core.verifySemanticPreservation(intendedDoc, serialized.vttText).preserved, true);
    // Verification STILL blocks accidental semantic drift if serialized output differs from intendedDoc!
    const driftedDialogue = serialized.vttText.replace('Tuyết rơi trắng xóa', 'Mưa rơi lất phất');
    assert.throws(() => Core.verifySemanticPreservation(intendedDoc, driftedDialogue), /SEMANTIC_DRIFT_BLOCKED/);
    const droppedNote = serialized.vttText.replace('NOTE Bản dịch tiếng Việt tập 1.\n\n', '');
    assert.throws(() => Core.verifySemanticPreservation(intendedDoc, droppedNote), /SEMANTIC_DRIFT_BLOCKED/);
    const droppedForeignStyle = serialized.vttText.replace(/STYLE\n::cue\(\.author-note\)[\s\S]*?\}\n\n/, '');
    assert.throws(() => Core.verifySemanticPreservation(intendedDoc, droppedForeignStyle), /SEMANTIC_DRIFT_BLOCKED/);

    // Unsafe payloads & unsupported tags rejected on edit and insert
    assert.equal(studio.editCueText(k0, '<script>alert(1)</script>').ok, false);
    assert.equal(studio.editCueText(k0, '<img src=x onerror=alert(1)>').ok, false);
    assert.equal(studio.editCueText(k0, 'Dòng 1 --> Dòng 2').ok, false);
    assert.equal(studio.editCueText(k0, 'Dòng 1\n\nDòng 2').ok, false);
    assert.equal(studio.editCueText(k0, '   \n  ').ok, false);
    assert.equal(studio.editCueText(k0, 'Có ký tự\0NUL').ok, false);
    assert.equal(studio.editCueText(k0, '<v Speaker>Xin chào</v>').ok, false);
    assert.equal(studio.editCueText(k0, 'Xin <00:00:02.500>chào').ok, false);
    assert.equal(studio.addCueAtTime(20, { text: '<iframe src="x"></iframe>' }).ok, false);

    // Unsupported imported document stays locked against mutations
    const karaokeVtt = 'WEBVTT\n\n00:00:01.000 --> 00:00:05.000\n<v Speaker>Xin <00:00:02.500>chào</v>\n';
    const lockedStudio = EditingCore.createStudioDocumentController(Core.parseWebVtt(karaokeVtt));
    assert.equal(lockedStudio.addCueAtTime(6, { text: 'Test' }).ok, false);
    assert.equal(lockedStudio.editCueText(lockedStudio.getState().cues[0].cueKey, 'Clean').ok, false);
    assert.throws(() => lockedStudio.serialize(), /không được hỗ trợ/);

    // 2 MiB output limit still enforced cleanly
    const hugeLine = 'A'.repeat(1024 * 600);
    const bigStudio = EditingCore.createStudioDocumentController(Core.parseWebVtt('WEBVTT\n\n'));
    bigStudio.addCueAtTime(0, { text: hugeLine });
    bigStudio.addCueAtTime(3, { text: hugeLine });
    bigStudio.addCueAtTime(6, { text: hugeLine });
    bigStudio.addCueAtTime(9, { text: hugeLine });
    assert.throws(() => bigStudio.serialize(), /2 MiB/);
});

test('H4-14 & H4-15: Modal end-to-end editing, undo/redo, preview/export/save consistency, zero per-edit writes, dirty/conflict/stale-session safety', async () => {
    const h = createStudioModalHarness();
    const fetchCalls = [];
    let replaceMode = 'ok';
    let savedUploadedText = '';

    const fetchFn = async (url, init = {}) => {
        fetchCalls.push({ method: init.method || 'GET', url });
        if (url.endsWith('/preview-playback')) {
            return { ok: true, status: 200, json: async () => ({ available: false, mode: 'UNAVAILABLE' }) };
        }
        if (url.endsWith('/subtitles/sub-1/content')) {
            return { ok: true, status: 200, text: async () => RICH_SAMPLE_VTT };
        }
        if (url.endsWith('/subtitles/sub-1/replace') && init.method === 'POST') {
            if (replaceMode === '409') {
                return { ok: false, status: 409, json: async () => ({ message: 'Conflict detected' }) };
            }
            const fileBlob = init.body.get('file');
            savedUploadedText = await fileBlob.text();
            return {
                ok: true,
                status: 200,
                json: async () => ({
                    id: 'sub-1',
                    subtitleMediaAssetId: 'asset-v2',
                    languageCode: 'vi',
                    displayLabel: 'Tiếng Việt',
                    publicationStatus: 'DRAFT'
                })
            };
        }
        throw new Error('Unexpected fetch: ' + url);
    };

    const modal = FormatterUi.initSubtitleFormatterModal({
        doc: h.doc,
        win: h.win,
        tracksApi: '/admin/screen/titles/t1/entries/e1/tracks',
        getCsrfHeaders: () => ({ 'X-CSRF-TOKEN': 'csrf-h4' }),
        fetchFn,
        urlApi: h.urlApi
    });

    await modal.openForSubtitle({
        id: 'sub-1',
        subtitleMediaAssetId: 'asset-v1',
        languageCode: 'vi',
        displayLabel: 'Tiếng Việt',
        publicationStatus: 'DRAFT'
    });
    assert.equal(modal.getSession().dirty, false);
    assert.equal(modal.getSession().parsedDoc.cues.length, 3);

    // 1. Add cue at video playhead 00:04:18.000
    h.byId.get('vttFmtPreviewVideo').currentTime = 258.0;
    h.byId.get('vttFmtAddCueAtPlayheadBtn').click();
    assert.equal(modal.getSession().parsedDoc.cues.length, 4);
    assert.equal(modal.getSession().dirty, true);

    // 2. Edit dialogue directly in textarea (unfinished valid edit committed cleanly on export!)
    const textarea = h.byId.get('vttFmtCueLineBreakInput');
    textarea.value = 'Tề Tĩnh Xuân\nChú thích nhân vật';
    textarea.dispatch('input');
    // Export without blurring first -> unfinished valid edit MUST NOT be lost!
    h.byId.get('vttFmtExportBtn').click();
    const exportedBlob = h.blobs[h.blobs.length - 1].b;
    const exportedText = await exportedBlob.text();
    assert.match(exportedText, /00:04:18\.000 --> 00:04:20\.000\nTề Tĩnh Xuân\nChú thích nhân vật/);

    // 3. Invalid timestamp rejected without corrupting last valid document or allowing corrupt export
    h.byId.get('vttFmtCueStartInput').value = '00:05:00.000';
    h.byId.get('vttFmtCueStartInput').dispatch('input');
    h.byId.get('vttFmtApplyTimingBtn').click();
    assert.equal(h.byId.get('vttFmtCueTimingError').style.display, 'block');
    assert.equal(modal.getSession().hasInvalidTimingDraft, true);
    const blobsBeforeBlockedExport = h.blobs.length;
    h.byId.get('vttFmtExportBtn').click();
    assert.equal(h.blobs.length, blobsBeforeBlockedExport, 'Export is blocked while invalid timing draft exists');

    // Undo button discards invalid timing draft cleanly
    h.byId.get('vttFmtUndoBtn').click();
    assert.equal(modal.getSession().hasInvalidTimingDraft, false);
    assert.equal(h.byId.get('vttFmtCueStartInput').value, '00:04:18.000');

    // 4. Keyboard shortcuts respect textarea focus vs non-text focus
    textarea.focus();
    const insideEvt = h.doc.dispatchKeydown({ ctrlKey: true, key: 'z', target: textarea });
    assert.equal(insideEvt.defaultPrevented, false, 'Ctrl+Z inside textarea must be left to native input undo');

    h.byId.get('vttFmtUndoBtn').focus();
    const outsideUndo = h.doc.dispatchKeydown({ ctrlKey: true, key: 'z', target: h.byId.get('vttFmtUndoBtn') });
    assert.equal(outsideUndo.defaultPrevented, true);
    assert.equal(modal.getSession().parsedDoc.cues[3].originalPlainLines[0], EditingCore.DEFAULT_NEW_CUE_TEXT);

    const outsideRedo = h.doc.dispatchKeydown({ ctrlKey: true, shiftKey: true, key: 'Z', target: h.byId.get('vttFmtUndoBtn') });
    assert.equal(outsideRedo.defaultPrevented, true);
    assert.equal(modal.getSession().parsedDoc.cues[3].originalPlainLines[0], 'Tề Tĩnh Xuân');

    // 5. ZERO POST requests happened during all edits, preview refreshes, undo/redo, and export!
    assert.equal(fetchCalls.filter((c) => c.method === 'POST').length, 0);

    // 6. 409 Conflict preserves edited cues and shows conflict banner
    replaceMode = '409';
    h.byId.get('vttFmtSaveBtn').click();
    await new Promise((r) => setTimeout(r, 25));
    assert.equal(h.byId.get('vttFmtConflictBox').style.display, 'flex');
    assert.equal(modal.getSession().parsedDoc.cues.length, 4);
    assert.equal(modal.getSession().dirty, true);

    // 7. Explicit Save succeeds with edited VTT and clears dirty flag
    replaceMode = 'ok';
    h.byId.get('vttFmtSaveBtn').click();
    await new Promise((r) => setTimeout(r, 25));
    assert.equal(modal.getSession().dirty, false);
    assert.equal(modal.getSession().loadedMediaAssetId, 'asset-v2');
    assert.match(savedUploadedText, /00:04:18\.000 --> 00:04:20\.000\nTề Tĩnh Xuân\nChú thích nhân vật/);

    // 8. Undo back to clean state clears dirty in format mode
    h.byId.get('vttFmtDeleteCueBtn').click();
    assert.equal(modal.getSession().dirty, true);
    h.byId.get('vttFmtUndoBtn').click();
    assert.equal(modal.getSession().dirty, false);
});

test('H4-16: Representative 1,500-cue long-document editing performance, bounded history, and full cue reachability beyond rendering window', () => {
    const blocks = ['WEBVTT - Tập dài 1500 câu', ''];
    for (let i = 0; i < 1500; i++) {
        const startMs = i * 2000;
        const endMs = startMs + 1600;
        blocks.push(`${i + 1}\n${EditingCore.formatTimestampMs(startMs)} --> ${EditingCore.formatTimestampMs(endMs)}\nCâu thoại tiếng Việt thứ ${i + 1} trong tập phim Kiếm Lai.`);
    }
    const bigVtt = blocks.join('\n\n') + '\n';

    const t0 = performance.now();
    const parsed = Core.parseWebVtt(bigVtt);
    const studio = EditingCore.createStudioDocumentController(parsed);
    const tParse = performance.now() - t0;

    // Perform 50 mixed edits (inserts, text edits, timing edits, deletes) + 25 undos + 25 redos
    const tEditStart = performance.now();
    const cue1499Key = studio.getState().cues[1499].cueKey;
    studio.editCueText(cue1499Key, 'Câu cuối cùng tập phim đã được chỉnh sửa.');
    studio.addCueAfter(cue1499Key, { text: 'Câu bổ sung thứ 1501' });
    for (let j = 0; j < 48; j++) {
        const targetKey = studio.getState().cues[j * 10].cueKey;
        studio.editCueText(targetKey, `Đã biên tập câu #${j * 10 + 1}`);
    }
    for (let u = 0; u < 25; u++) studio.undo();
    for (let r = 0; r < 25; r++) studio.redo();
    const tEditMs = performance.now() - tEditStart;

    const tSerStart = performance.now();
    const serialized = studio.serialize();
    const tSerMs = performance.now() - tSerStart;

    assert.equal(serialized.cueCount, 1501);
    assert.equal(studio.getState().undoCount, 50);
    assert.ok(tParse < 500, `Expected 1,500-cue parse < 500ms, got ${tParse.toFixed(1)}ms`);
    assert.ok(tEditMs < 500, `Expected 50 edits + 50 undo/redo on 1,500 cues < 500ms, got ${tEditMs.toFixed(1)}ms`);
    assert.ok(tSerMs < 500, `Expected 1,500-cue serialize+verify < 500ms, got ${tSerMs.toFixed(1)}ms`);

    // Verify UI reachability for cue #1,500 (well beyond 150-cue rendering window!)
    const h = createStudioModalHarness();
    const modal = FormatterUi.initSubtitleFormatterModal({
        doc: h.doc,
        win: h.win,
        tracksApi: '/admin/screen/titles/t1/entries/e1/tracks',
        getCsrfHeaders: () => ({}),
        fetchFn: async () => ({ ok: true, status: 200, json: async () => ({ available: false, mode: 'UNAVAILABLE' }) }),
        urlApi: h.urlApi
    });
    modal.openForNewSubtitle({
        rawVtt: bigVtt,
        filename: 'ep01-1500.vtt',
        languageCode: 'vi',
        displayLabel: 'Tiếng Việt'
    });

    // Window navigation bar is visible and rendered DOM nodes stay bounded at CUE_LIST_WINDOW_SIZE (150)
    assert.equal(h.byId.get('vttFmtCueNavBar').style.display, 'flex');
    assert.equal(h.byId.get('vttFmtCueList').children.length, EditingCore.CUE_LIST_WINDOW_SIZE);
    assert.equal(h.byId.get('vttFmtCueWindowInfo').textContent, '1–150 / 1500');

    // Page next advances window cleanly
    h.byId.get('vttFmtCuePageNextBtn').click();
    assert.equal(h.byId.get('vttFmtCueWindowInfo').textContent, '151–300 / 1500');

    // Direct jump to cue #1500 reaches & selects cue #1500!
    h.byId.get('vttFmtCueJumpInput').value = '1500';
    h.byId.get('vttFmtCueJumpBtn').click();
    assert.equal(modal.getSession().selectedCueIndex, 1499);
    assert.match(h.byId.get('vttFmtSelectedCueTiming').textContent, /^#1500\b/);
    assert.ok(
        h.byId.get('vttFmtCueList').children.some((el) => el.getAttribute('data-cue-index') === '1499' && el.classList.contains('is-selected')),
        'Cue #1500 must be rendered and selected in cue list window'
    );
});

// =========================================================================
// MS08-H4-SUBTITLE-EDITING-CORE01-CORRECTIVE01: H4-B01 Cross-field pending input protection
// =========================================================================

async function openH4B01ModalFixture() {
    const h = createStudioModalHarness();
    const postCalls = [];
    let savedUploadedText = '';

    const fetchFn = async (url, init = {}) => {
        if ((init.method || 'GET') === 'POST') {
            postCalls.push({ url, method: init.method });
            if (init.body && typeof init.body.get === 'function') {
                const f = init.body.get('file');
                if (f && typeof f.text === 'function') {
                    savedUploadedText = await f.text();
                }
            }
            return {
                ok: true,
                status: 200,
                json: async () => ({
                    id: 'sub-b01',
                    subtitleMediaAssetId: 'asset-b01-v2',
                    languageCode: 'vi',
                    displayLabel: 'Tiếng Việt B01',
                    publicationStatus: 'DRAFT'
                })
            };
        }
        if (url.endsWith('/preview-playback')) {
            return { ok: true, status: 200, json: async () => ({ available: false, mode: 'UNAVAILABLE' }) };
        }
        if (url.endsWith('/subtitles/sub-b01/content')) {
            return { ok: true, status: 200, text: async () => RICH_SAMPLE_VTT };
        }
        throw new Error('Unexpected fetch: ' + url);
    };

    const modal = FormatterUi.initSubtitleFormatterModal({
        doc: h.doc,
        win: h.win,
        tracksApi: '/admin/screen/titles/t1/entries/e1/tracks',
        getCsrfHeaders: () => ({ 'X-CSRF-TOKEN': 'csrf-b01' }),
        fetchFn,
        urlApi: h.urlApi
    });

    await modal.openForSubtitle({
        id: 'sub-b01',
        subtitleMediaAssetId: 'asset-b01-v1',
        languageCode: 'vi',
        displayLabel: 'Tiếng Việt B01',
        publicationStatus: 'DRAFT'
    });

    return { h, modal, postCalls, getSavedText: () => savedUploadedText };
}

test('H4-B01-1 (Scenario A): Invalid dialogue -> valid timing commit/nudge/playhead/formatting -> dialogue draft retained and Export/Save blocked', async () => {
    const { h, modal, postCalls } = await openH4B01ModalFixture();
    const textarea = h.byId.get('vttFmtCueLineBreakInput');
    const startInput = h.byId.get('vttFmtCueStartInput');

    // 1. Enter invalid dialogue with internal blank line and blur
    textarea.focus();
    textarea.value = 'Bản dịch mới\n\nDòng thứ hai';
    textarea.dispatch('input');
    textarea.blur();
    assert.equal(modal.getSession().hasInvalidTextDraft, true);
    assert.equal(modal.getSession().pendingTextDirty, true);
    assert.equal(h.byId.get('vttFmtCueLineBreakError').style.display, 'block');

    // 2. Commit valid start timestamp change (00:00:01.000 -> 00:00:01.100)
    startInput.focus();
    startInput.value = '00:00:01.100';
    startInput.dispatch('input');
    startInput.blur();

    // Timing committed cleanly, while invalid dialogue draft & error are strictly preserved!
    assert.equal(modal.getSession().parsedDoc.cues[0].startText, '00:00:01.100');
    assert.equal(textarea.value, 'Bản dịch mới\n\nDòng thứ hai');
    assert.equal(modal.getSession().hasInvalidTextDraft, true);
    assert.equal(modal.getSession().pendingTextDirty, true);
    assert.equal(h.byId.get('vttFmtCueLineBreakError').style.display, 'block');

    // 3. Timing nudge, playhead capture, and formatting toggle also preserve the invalid dialogue draft!
    h.byId.get('vttFmtCueStartPlusBtn').click();
    assert.equal(modal.getSession().parsedDoc.cues[0].startText, '00:00:01.200');
    assert.equal(textarea.value, 'Bản dịch mới\n\nDòng thứ hai');

    h.byId.get('vttFmtPreviewVideo').currentTime = 1.5;
    h.byId.get('vttFmtSetStartFromPlayheadBtn').click();
    assert.equal(modal.getSession().parsedDoc.cues[0].startText, '00:00:01.500');
    assert.equal(textarea.value, 'Bản dịch mới\n\nDòng thứ hai');

    h.byId.get('vttFmtBold').checked = true;
    h.byId.get('vttFmtBold').dispatch('change');
    assert.equal(textarea.value, 'Bản dịch mới\n\nDòng thứ hai');
    assert.equal(modal.getSession().hasInvalidTextDraft, true);

    // 4. Export and Save MUST remain blocked (zero blobs created for export, zero POST requests)!
    const blobsBeforeExport = h.blobs.length;
    h.byId.get('vttFmtExportBtn').click();
    assert.equal(h.blobs.length, blobsBeforeExport, 'Export must remain blocked while invalid dialogue draft exists');
    assert.equal(modal.getSession().hasInvalidTextDraft, true);

    h.byId.get('vttFmtSaveBtn').click();
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(postCalls.length, 0, 'Save must NOT send any POST while invalid dialogue draft exists');
});

test('H4-B01-2 (Scenario B): Invalid timing -> valid dialogue commit/soft-wrap/reset/clear/formatting -> timing draft retained and Export/Save blocked', async () => {
    const { h, modal, postCalls } = await openH4B01ModalFixture();
    const startInput = h.byId.get('vttFmtCueStartInput');
    const textarea = h.byId.get('vttFmtCueLineBreakInput');

    // 1. Enter invalid start timestamp (>= end 00:00:04.000) and blur
    startInput.focus();
    startInput.value = '00:00:10.000';
    startInput.dispatch('input');
    startInput.blur();
    assert.equal(modal.getSession().hasInvalidTimingDraft, true);
    assert.equal(modal.getSession().pendingTimingDirty, true);
    assert.equal(h.byId.get('vttFmtCueTimingError').style.display, 'block');
    assert.equal(modal.getSession().parsedDoc.cues[0].startText, '00:00:01.000');

    // 2. Edit dialogue to 'Bản dịch mới' and commit
    textarea.focus();
    textarea.value = 'Bản dịch mới';
    textarea.dispatch('input');
    textarea.blur();

    // Dialogue committed cleanly, while invalid timing draft & error are strictly preserved!
    assert.equal(modal.getSession().parsedDoc.cues[0].originalPlainLines[0], 'Bản dịch mới');
    assert.equal(startInput.value, '00:00:10.000');
    assert.equal(modal.getSession().hasInvalidTimingDraft, true);
    assert.equal(modal.getSession().pendingTimingDirty, true);
    assert.equal(h.byId.get('vttFmtCueTimingError').style.display, 'block');

    // 3. Soft wrap, line-break reset, per-cue override clear, and formatting toggle also preserve invalid timing draft!
    h.byId.get('vttFmtSoftWrapBtn').click();
    assert.equal(startInput.value, '00:00:10.000');
    assert.equal(modal.getSession().hasInvalidTimingDraft, true);

    h.byId.get('vttFmtResetLineBreakBtn').click();
    assert.equal(startInput.value, '00:00:10.000');
    assert.equal(modal.getSession().hasInvalidTimingDraft, true);

    h.byId.get('vttFmtScopeCue').checked = true;
    h.byId.get('vttFmtScopeCue').dispatch('change');
    h.byId.get('vttFmtColor').value = '#ffd700';
    h.byId.get('vttFmtColor').dispatch('input');
    h.byId.get('vttFmtColor').dispatch('change');
    assert.equal(startInput.value, '00:00:10.000');

    h.byId.get('vttFmtClearCueOverrideBtn').click();
    assert.equal(startInput.value, '00:00:10.000');
    assert.equal(modal.getSession().hasInvalidTimingDraft, true);

    // 4. Export and Save MUST remain blocked!
    const blobsBeforeExport = h.blobs.length;
    h.byId.get('vttFmtExportBtn').click();
    assert.equal(h.blobs.length, blobsBeforeExport, 'Export must remain blocked while invalid timing draft exists');

    h.byId.get('vttFmtSaveBtn').click();
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(postCalls.length, 0, 'Save must NOT send any POST while invalid timing draft exists');
});

test('H4-B01-3: Both timing and dialogue have valid pending changes -> Export flushes and preserves BOTH', async () => {
    const { h, modal } = await openH4B01ModalFixture();
    const startInput = h.byId.get('vttFmtCueStartInput');
    const endInput = h.byId.get('vttFmtCueEndInput');
    const textarea = h.byId.get('vttFmtCueLineBreakInput');

    // Edit BOTH fields without blurring either one
    startInput.value = '00:00:01.250';
    startInput.dispatch('input');
    endInput.value = '00:00:04.500';
    endInput.dispatch('input');
    textarea.value = 'Dòng thoại mới thứ nhất\nDòng thoại mới thứ hai';
    textarea.dispatch('input');

    // Click Export directly -> flush commits timing WITHOUT wiping pending textarea, then commits textarea!
    h.byId.get('vttFmtExportBtn').click();
    const exportedText = await h.blobs[h.blobs.length - 1].b.text();
    assert.match(exportedText, /00:00:01\.250 --> 00:00:04\.500\nDòng thoại mới thứ nhất\nDòng thoại mới thứ hai/);
    assert.equal(modal.getSession().pendingTimingDirty, false);
    assert.equal(modal.getSession().pendingTextDirty, false);
});

test('H4-B01-4 & H4-B01-5: Correcting an invalid draft restores valid Export/Save behavior and invalid drafts never trigger Save POST', async () => {
    const { h, modal, postCalls, getSavedText } = await openH4B01ModalFixture();
    const startInput = h.byId.get('vttFmtCueStartInput');
    const textarea = h.byId.get('vttFmtCueLineBreakInput');

    // Create invalid dialogue AND invalid timing, then fix one at a time
    textarea.value = 'Bản dịch\n\nSai cấu trúc';
    textarea.dispatch('input');
    textarea.blur();
    startInput.value = '00:00:10.000';
    startInput.dispatch('input');
    startInput.blur();

    assert.equal(modal.getSession().hasInvalidTextDraft, true);
    assert.equal(modal.getSession().hasInvalidTimingDraft, true);

    // Fix ONLY timing -> Save is STILL blocked because dialogue is still invalid!
    startInput.value = '00:00:01.300';
    startInput.dispatch('input');
    startInput.blur();
    assert.equal(modal.getSession().hasInvalidTimingDraft, false);
    assert.equal(modal.getSession().hasInvalidTextDraft, true);
    assert.equal(textarea.value, 'Bản dịch\n\nSai cấu trúc');

    h.byId.get('vttFmtSaveBtn').click();
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(postCalls.length, 0, 'Save must stay blocked while dialogue draft is still invalid');

    // Now fix dialogue -> Export and Save both succeed with BOTH updated values!
    textarea.value = 'Bản dịch đã sửa hợp lệ\nDòng thứ hai';
    textarea.dispatch('input');
    textarea.blur();
    assert.equal(modal.getSession().hasInvalidTextDraft, false);
    assert.equal(h.byId.get('vttFmtCueLineBreakError').style.display, 'none');
    assert.equal(h.byId.get('vttFmtCueTimingError').style.display, 'none');

    const blobsBefore = h.blobs.length;
    h.byId.get('vttFmtExportBtn').click();
    assert.ok(h.blobs.length > blobsBefore, 'Export succeeds once all drafts are valid');
    const exported = await h.blobs[h.blobs.length - 1].b.text();
    assert.match(exported, /00:00:01\.300 --> 00:00:04\.000\nBản dịch đã sửa hợp lệ\nDòng thứ hai/);

    h.byId.get('vttFmtSaveBtn').click();
    await new Promise((r) => setTimeout(r, 25));
    assert.equal(postCalls.length, 1, 'Exactly one Save POST sent once all drafts are valid');
    assert.match(getSavedText(), /00:00:01\.300 --> 00:00:04\.000\nBản dịch đã sửa hợp lệ\nDòng thứ hai/);
});

// =========================================================================
// MS08-H4-SUBTITLE-EDITING-CORE01-CORRECTIVE02: H4-B02 Same-field helper draft protection
// =========================================================================

test('H4-B02-A: Invalid dialogue draft is preserved and blocks soft wrap, reset line breaks, and clear cue override (when line override exists) until corrected', async () => {
    const { h, modal, postCalls } = await openH4B01ModalFixture();
    const textarea = h.byId.get('vttFmtCueLineBreakInput');

    // First create a valid soft-wrap line override on cue #1 so resetLineBreaks and clearCueOverride are active
    textarea.focus();
    textarea.value = 'Trần Bình An bước vào ngõ Nê Bình giữa một đêm mùa đông tuyết rơi dày đặc khắp trấn nhỏ.';
    textarea.dispatch('input');
    textarea.blur();
    h.byId.get('vttFmtSoftWrapBtn').click();
    assert.ok(modal.getSession().formattingState.cueOverridesByKey[modal.getSession().selectedCueKey].lines.length >= 2);

    // 1. Reproduce H4-B02-A: enter invalid dialogue draft and blur
    textarea.focus();
    textarea.value = 'Bản dịch mới\n\nDòng hai';
    textarea.dispatch('input');
    textarea.blur();
    assert.equal(modal.getSession().hasInvalidTextDraft, true);
    assert.equal(modal.getSession().pendingTextDirty, true);
    assert.equal(h.byId.get('vttFmtCueLineBreakError').style.display, 'block');

    // 2. Click soft wrap -> MUST block and preserve invalid dialogue draft & error
    h.byId.get('vttFmtSoftWrapBtn').click();
    assert.equal(textarea.value, 'Bản dịch mới\n\nDòng hai');
    assert.equal(modal.getSession().hasInvalidTextDraft, true);
    assert.equal(modal.getSession().pendingTextDirty, true);
    assert.equal(h.byId.get('vttFmtCueLineBreakError').style.display, 'block');

    // 3. Click reset line breaks -> MUST block and preserve invalid dialogue draft & error
    h.byId.get('vttFmtResetLineBreakBtn').click();
    assert.equal(textarea.value, 'Bản dịch mới\n\nDòng hai');
    assert.equal(modal.getSession().hasInvalidTextDraft, true);
    assert.equal(h.byId.get('vttFmtCueLineBreakError').style.display, 'block');

    // 4. Click clear cue override (with active line override) -> MUST block and preserve invalid dialogue draft & error
    h.byId.get('vttFmtClearCueOverrideBtn').click();
    assert.equal(textarea.value, 'Bản dịch mới\n\nDòng hai');
    assert.equal(modal.getSession().hasInvalidTextDraft, true);
    assert.equal(h.byId.get('vttFmtCueLineBreakError').style.display, 'block');

    // 5. Export & Save remain blocked
    const blobsBefore = h.blobs.length;
    h.byId.get('vttFmtExportBtn').click();
    assert.equal(h.blobs.length, blobsBefore);
    h.byId.get('vttFmtSaveBtn').click();
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(postCalls.length, 0);

    // 6. Valid pending dialogue (unblurred) BEFORE soft wrap is committed first and then wrapped!
    textarea.value = 'Một câu thoại tiếng Việt mới rất dài được chỉnh trực tiếp trước khi nhấn tự ngắt dòng tự động.';
    textarea.dispatch('input');
    h.byId.get('vttFmtSoftWrapBtn').click();
    assert.equal(modal.getSession().hasInvalidTextDraft, false);
    assert.equal(modal.getSession().pendingTextDirty, false);
    assert.equal(h.byId.get('vttFmtCueLineBreakError').style.display, 'none');
    assert.match(textarea.value, /Một câu thoại tiếng Việt mới/);
    assert.ok(textarea.value.includes('\n'), 'Soft wrap should wrap the newly committed valid pending dialogue');
    assert.equal(
        modal.getSession().parsedDoc.cues[0].originalPlainLines[0],
        'Một câu thoại tiếng Việt mới rất dài được chỉnh trực tiếp trước khi nhấn tự ngắt dòng tự động.'
    );
});

test('H4-B02-B: Invalid timing draft is preserved and blocks timing nudges and playhead edge helpers; valid pending timing is preserved before nudge/playhead', async () => {
    const { h, modal, postCalls } = await openH4B01ModalFixture();
    const startInput = h.byId.get('vttFmtCueStartInput');
    const endInput = h.byId.get('vttFmtCueEndInput');

    // 1. Reproduce H4-B02-B: enter invalid start 00:00:10.000 while end is 00:00:04.000 and blur
    startInput.focus();
    startInput.value = '00:00:10.000';
    startInput.dispatch('input');
    startInput.blur();
    assert.equal(modal.getSession().hasInvalidTimingDraft, true);
    assert.equal(modal.getSession().pendingTimingDirty, true);
    assert.equal(h.byId.get('vttFmtCueTimingError').style.display, 'block');

    // 2. Click vttFmtCueEndPlusBtn -> MUST block and preserve invalid start 00:00:10.000 & end 00:00:04.000
    h.byId.get('vttFmtCueEndPlusBtn').click();
    assert.equal(startInput.value, '00:00:10.000');
    assert.equal(endInput.value, '00:00:04.000');
    assert.equal(modal.getSession().parsedDoc.cues[0].startText, '00:00:01.000');
    assert.equal(modal.getSession().parsedDoc.cues[0].endText, '00:00:04.000');
    assert.equal(modal.getSession().hasInvalidTimingDraft, true);
    assert.equal(h.byId.get('vttFmtCueTimingError').style.display, 'block');

    // 3. Other nudges and playhead edge helpers also block without discarding user input!
    h.byId.get('vttFmtCueStartMinusBtn').click();
    assert.equal(startInput.value, '00:00:10.000');
    assert.equal(modal.getSession().hasInvalidTimingDraft, true);

    h.byId.get('vttFmtPreviewVideo').currentTime = 3.0;
    h.byId.get('vttFmtSetEndFromPlayheadBtn').click();
    assert.equal(startInput.value, '00:00:10.000');
    assert.equal(endInput.value, '00:00:04.000');
    assert.equal(modal.getSession().hasInvalidTimingDraft, true);

    // 4. Export & Save remain blocked
    const blobsBefore = h.blobs.length;
    h.byId.get('vttFmtExportBtn').click();
    assert.equal(h.blobs.length, blobsBefore);
    h.byId.get('vttFmtSaveBtn').click();
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(postCalls.length, 0);

    // 5. Correcting start to a valid pending edit (00:00:01.500, unblurred) and clicking end +100ms preserves BOTH!
    startInput.value = '00:00:01.500';
    startInput.dispatch('input');
    h.byId.get('vttFmtCueEndPlusBtn').click();
    assert.equal(modal.getSession().hasInvalidTimingDraft, false);
    assert.equal(modal.getSession().pendingTimingDirty, false);
    assert.equal(h.byId.get('vttFmtCueTimingError').style.display, 'none');
    assert.equal(startInput.value, '00:00:01.500');
    assert.equal(endInput.value, '00:00:04.100');
    assert.equal(modal.getSession().parsedDoc.cues[0].startText, '00:00:01.500');
    assert.equal(modal.getSession().parsedDoc.cues[0].endText, '00:00:04.100');

    // 6. Valid pending start (00:00:01.750, unblurred) + set end from playhead (3.5s) preserves pending start too!
    startInput.value = '00:00:01.750';
    startInput.dispatch('input');
    h.byId.get('vttFmtPreviewVideo').currentTime = 3.5;
    h.byId.get('vttFmtSetEndFromPlayheadBtn').click();
    assert.equal(modal.getSession().parsedDoc.cues[0].startText, '00:00:01.750');
    assert.equal(modal.getSession().parsedDoc.cues[0].endText, '00:00:03.500');

    // 7. Export succeeds cleanly after recovery
    h.byId.get('vttFmtExportBtn').click();
    assert.ok(h.blobs.length > blobsBefore);
    const exportedText = await h.blobs[h.blobs.length - 1].b.text();
    assert.match(exportedText, /00:00:01\.750 --> 00:00:03\.500/);
});
