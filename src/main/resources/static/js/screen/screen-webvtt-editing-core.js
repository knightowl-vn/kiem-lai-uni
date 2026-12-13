/**
 * Pure WebVTT Subtitle Studio Editing Core, Stable Cue Identity & Bounded Undo/Redo Engine
 * (MS08-H4-SUBTITLE-EDITING-CORE01).
 *
 * Extends ScreenWebVttFormatterCore without duplicating parser/serializer logic:
 * - Stable internal cue identity (cueKey) independent of array index, optional/duplicate WebVTT IDs,
 *   timestamps, and dialogue text.
 * - Strict separation between immutable source document, current intentionally edited document,
 *   and serialized/verified WebVTT output.
 * - Central edit transaction & bounded history model reusable by future H5 (draft snapshots),
 *   H6 (multi-selection & batch formatting), and H7 (drag positioning).
 * - Structural sharing of immutable cue objects for memory-efficient 1,500+ cue editing.
 * - Zero DOM dependencies, zero network calls, UMD-compatible for browser & Node.js tests.
 */
(function (root, factory) {
    if (typeof module === 'object' && module.exports) {
        module.exports = factory(require('./screen-webvtt-formatter-core.js'));
    } else {
        root.ScreenWebVttEditingCore = factory(root.ScreenWebVttFormatterCore);
    }
}(typeof globalThis !== 'undefined' ? globalThis : (typeof window !== 'undefined' ? window : this), function (Core) {
    'use strict';

    var DEFAULT_NEW_CUE_DURATION_MS = 2000;
    var DEFAULT_NEW_CUE_TEXT = 'Nội dung phụ đề mới';
    var DEFAULT_MAX_HISTORY = 100;
    var CUE_LIST_WINDOW_SIZE = 150;
    var SNAPSHOT_SCHEMA_VERSION = 1;
    var MAX_SNAPSHOT_CUES = 25000;
    var MAX_SNAPSHOT_BLOCKS = 35000;
    var MAX_SNAPSHOT_HEADER_META_LINES = 64;
    var MAX_CUE_TEXT_LINES = 50;
    var MAX_CUE_LINE_LENGTH = 4000;
    var MAX_NON_CUE_BLOCK_LINES = 500;
    var SAFE_CUE_KEY_RE = /^[a-zA-Z0-9._:-]{1,128}$/;
    var SAFE_SETTING_KEY_RE = /^[a-zA-Z0-9_-]{1,32}$/;
    var HEX_COLOR_RE = /^#[0-9a-fA-F]{6}$/;
    var UNSAFE_STYLE_BLOCK_RE = /(?:javascript\s*:|vbscript\s*:|expression\s*\(|@import\b|url\s*\(|-moz-binding|behavior\s*:|<\s*\/?\s*(?:script|style)\b)/i;
    var VALID_BLOCK_KINDS = { CUE: true, REGION: true, STYLE: true, NOTE: true };
    var VALID_PRESET_IDS = { none: true, default: true, 'white-outline': true, 'dark-box': true, 'top-subtitle': true, custom: true };
    var VALID_PLACEMENT_PRESETS = { default: true, bottom: true, aboveHardsub: true, middle: true, top: true, custom: true };
    var VALID_LINE_ALIGN = { start: true, center: true, end: true };
    var VALID_POSITION_ALIGN = { 'line-left': true, center: true, 'line-right': true };
    var VALID_TEXT_ALIGN = { start: true, center: true, end: true, left: true, right: true };
    var VALID_SHADOW_MODES = { none: true, soft: true, outline: true };
    var DANGEROUS_KEYS = { __proto__: true, constructor: true, prototype: true };

    var EDITABLE_TS_RE = /^(?:(\d{2,}):)?(\d{2}):(\d{2})\.(\d{3})$/;
    var SRT_TS_RE = /^\d{1,2}:\d{2}:\d{2},\d{3}$/;
    var MAX_SAFE_TIMESTAMP_MS = 3599999999; // 999:59:59.999

    function clonePlain(obj) {
        return JSON.parse(JSON.stringify(obj));
    }

    function formatTimestampMs(ms) {
        if (Core && typeof Core.formatTimestampMs === 'function') {
            return Core.formatTimestampMs(ms);
        }
        if (typeof ms !== 'number' || !Number.isFinite(ms) || ms < 0) {
            throw new Error('Mốc thời gian mili-giây không hợp lệ.');
        }
        var totalMs = Math.round(ms);
        var millis = totalMs % 1000;
        var totalSec = Math.floor(totalMs / 1000);
        var secs = totalSec % 60;
        var totalMin = Math.floor(totalSec / 60);
        var mins = totalMin % 60;
        var hours = Math.floor(totalMin / 60);
        return (hours < 10 ? '0' + hours : String(hours))
            + ':' + (mins < 10 ? '0' + mins : String(mins))
            + ':' + (secs < 10 ? '0' + secs : String(secs))
            + '.' + (millis < 10 ? '00' + millis : (millis < 100 ? '0' + millis : String(millis)));
    }

    function parseEditableTimestamp(rawInput) {
        if (typeof rawInput === 'number') {
            if (!Number.isFinite(rawInput) || rawInput < 0 || rawInput > MAX_SAFE_TIMESTAMP_MS) {
                return {
                    valid: false,
                    error: 'Mốc thời gian phải là số hữu hạn không âm (tối đa 999:59:59.999).'
                };
            }
            var rounded = Math.round(rawInput);
            return {
                valid: true,
                ms: rounded,
                canonicalText: formatTimestampMs(rounded)
            };
        }

        if (typeof rawInput !== 'string') {
            return {
                valid: false,
                error: 'Mốc thời gian không hợp lệ. Định dạng chuẩn: HH:MM:SS.mmm (vd: 00:04:18.250).'
            };
        }

        var trimmed = rawInput.trim();
        if (!trimmed) {
            return {
                valid: false,
                error: 'Mốc thời gian không được để trống (định dạng: HH:MM:SS.mmm).'
            };
        }
        if (trimmed.charAt(0) === '-') {
            return {
                valid: false,
                error: 'Mốc thời gian không được là số âm.'
            };
        }
        if (SRT_TS_RE.test(trimmed) || trimmed.indexOf(',') >= 0) {
            return {
                valid: false,
                error: 'Vui lòng dùng dấu chấm (.) cho mili-giây theo chuẩn WebVTT, không dùng dấu phẩy (,) của SRT.'
            };
        }

        var match = EDITABLE_TS_RE.exec(trimmed);
        if (!match) {
            return {
                valid: false,
                error: 'Cú pháp mốc thời gian không hợp lệ. Hãy nhập dạng HH:MM:SS.mmm hoặc MM:SS.mmm (vd: 00:04:18.250).'
            };
        }

        var h = match[1] !== undefined ? parseInt(match[1], 10) : 0;
        var m = parseInt(match[2], 10);
        var s = parseInt(match[3], 10);
        var ms = parseInt(match[4], 10);

        if (!Number.isFinite(h) || !Number.isFinite(m) || !Number.isFinite(s) || !Number.isFinite(ms)) {
            return {
                valid: false,
                error: 'Mốc thời gian chứa giá trị số không hợp lệ.'
            };
        }
        if (m > 59 || s > 59) {
            return {
                valid: false,
                error: 'Phút và giây phải nằm trong khoảng 00..59.'
            };
        }

        var totalMs = (((h * 60) + m) * 60 + s) * 1000 + ms;
        if (!Number.isFinite(totalMs) || totalMs < 0 || totalMs > MAX_SAFE_TIMESTAMP_MS) {
            return {
                valid: false,
                error: 'Mốc thời gian vượt quá giới hạn cho phép (999:59:59.999).'
            };
        }

        return {
            valid: true,
            ms: totalMs,
            canonicalText: formatTimestampMs(totalMs)
        };
    }

    function validateTimestampRange(startInput, endInput) {
        var parsedStart = parseEditableTimestamp(startInput);
        if (!parsedStart.valid) {
            return { valid: false, field: 'start', error: 'Mốc bắt đầu: ' + parsedStart.error };
        }
        var parsedEnd = parseEditableTimestamp(endInput);
        if (!parsedEnd.valid) {
            return { valid: false, field: 'end', error: 'Mốc kết thúc: ' + parsedEnd.error };
        }
        if (parsedEnd.ms <= parsedStart.ms) {
            return {
                valid: false,
                field: 'range',
                error: 'Mốc kết thúc phải lớn hơn mốc bắt đầu ít nhất 1 mili-giây ('
                    + parsedStart.canonicalText + ' → ' + parsedEnd.canonicalText + ').'
            };
        }
        return {
            valid: true,
            startMs: parsedStart.ms,
            endMs: parsedEnd.ms,
            startText: parsedStart.canonicalText,
            endText: parsedEnd.canonicalText
        };
    }

    function validateCueTextEdit(rawText) {
        if (typeof rawText !== 'string') {
            return { valid: false, error: 'Nội dung lời thoại không hợp lệ.' };
        }
        if (rawText.indexOf('\0') >= 0) {
            return { valid: false, error: 'Nội dung lời thoại chứa ký tự NUL không hợp lệ.' };
        }

        var normalized = rawText.replace(/\r\n/g, '\n').replace(/\r/g, '\n');
        var rawLines = normalized.split('\n');

        // Trim only trailing single newline if user ended input with nothing? No, preserve user's lines
        // strictly so internal blank lines are caught explicitly rather than silently swallowed.
        if (normalized.trim() === '') {
            return { valid: false, error: 'Lời thoại câu phụ đề không được để trống.' };
        }

        var cleanedLines = [];
        for (var i = 0; i < rawLines.length; i++) {
            var line = rawLines[i];
            if (line.trim() === '') {
                return {
                    valid: false,
                    error: 'Không được chứa dòng trống bên trong một câu phụ đề (dòng trống sẽ phá vỡ cấu trúc WebVTT).'
                };
            }
            if (line.indexOf('-->') >= 0) {
                return { valid: false, error: 'Lời thoại phụ đề không được chứa ký tự "-->".' };
            }
            if (Core.UNSAFE_PAYLOAD_RE && Core.UNSAFE_PAYLOAD_RE.test(line)) {
                return { valid: false, error: 'Lời thoại phụ đề chứa thẻ HTML/script không an toàn.' };
            }
            cleanedLines.push(line.replace(/[ \t]+$/g, ''));
        }

        var joined = cleanedLines.join('\n');
        if (Core.UNSUPPORTED_INLINE_TAG_RE && Core.UNSUPPORTED_INLINE_TAG_RE.test(joined)) {
            return {
                valid: false,
                error: 'Lời thoại chứa thẻ nâng cao WebVTT chưa được hỗ trợ (<v>, <ruby>, <lang> hoặc mốc karaoke nội tuyến).'
            };
        }

        return {
            valid: true,
            lines: cleanedLines
        };
    }

    /**
     * Detects overlapping cues using an O(N log N + K) sweep-line scan.
     * Two cues overlap iff a.startMs < b.endMs && b.startMs < a.endMs.
     * Touching boundaries (a.endMs === b.startMs) are NOT overlaps.
     * Overlaps are strictly informational warnings and NEVER prohibit legitimate simultaneous cues.
     */
    function detectCueOverlaps(cues) {
        var list = Array.isArray(cues) ? cues : [];
        var overlappingKeys = {};
        var overlapsByKey = {};
        var overlapPairCount = 0;

        if (list.length < 2) {
            return {
                hasOverlaps: false,
                overlapPairCount: 0,
                overlappingCueCount: 0,
                overlappingKeys: overlappingKeys,
                overlapsByKey: overlapsByKey
            };
        }

        var indexed = new Array(list.length);
        for (var i = 0; i < list.length; i++) {
            indexed[i] = {
                cue: list[i],
                displayNumber: i + 1
            };
        }
        indexed.sort(function (a, b) {
            if (a.cue.startMs !== b.cue.startMs) return a.cue.startMs - b.cue.startMs;
            return a.displayNumber - b.displayNumber;
        });

        var active = [];
        for (var k = 0; k < indexed.length; k++) {
            var cur = indexed[k];
            var nextActive = [];
            for (var a = 0; a < active.length; a++) {
                var prev = active[a];
                if (prev.cue.endMs > cur.cue.startMs) {
                    nextActive.push(prev);
                    // Overlap detected between prev and cur
                    overlapPairCount++;
                    var pk = prev.cue.cueKey;
                    var ck = cur.cue.cueKey;
                    overlappingKeys[pk] = true;
                    overlappingKeys[ck] = true;
                    if (!overlapsByKey[pk]) overlapsByKey[pk] = [];
                    if (!overlapsByKey[ck]) overlapsByKey[ck] = [];
                    if (overlapsByKey[pk].length < 8) {
                        overlapsByKey[pk].push({
                            cueKey: ck,
                            displayNumber: cur.displayNumber,
                            startText: cur.cue.startText,
                            endText: cur.cue.endText,
                            startMs: cur.cue.startMs,
                            endMs: cur.cue.endMs
                        });
                    }
                    if (overlapsByKey[ck].length < 8) {
                        overlapsByKey[ck].push({
                            cueKey: pk,
                            displayNumber: prev.displayNumber,
                            startText: prev.cue.startText,
                            endText: prev.cue.endText,
                            startMs: prev.cue.startMs,
                            endMs: prev.cue.endMs
                        });
                    }
                }
            }
            nextActive.push(cur);
            active = nextActive;
        }

        return {
            hasOverlaps: overlapPairCount > 0,
            overlapPairCount: overlapPairCount,
            overlappingCueCount: Object.keys(overlappingKeys).length,
            overlappingKeys: overlappingKeys,
            overlapsByKey: overlapsByKey
        };
    }

    function isNativeTextEditingElement(el) {
        if (!el) return false;
        if (el.isContentEditable) return true;
        var tag = el.tagName ? String(el.tagName).toUpperCase() : '';
        if (tag === 'TEXTAREA') return true;
        if (tag === 'INPUT') {
            var type = String(el.type || (typeof el.getAttribute === 'function' ? el.getAttribute('type') : '') || 'text').toLowerCase();
            if (type === 'range' || type === 'checkbox' || type === 'radio' || type === 'color'
                || type === 'button' || type === 'submit' || type === 'reset' || type === 'file') {
                return false;
            }
            return true;
        }
        return false;
    }

    /**
     * Classifies keyboard shortcuts for Undo/Redo while strictly respecting IME composition
     * (e.g., Vietnamese Telex/VNI) and native text-input undo/redo inside text fields.
     */
    function classifyHistoryShortcut(event, activeElement) {
        if (!event) return null;
        if (event.isComposing || event.keyCode === 229) return null;
        if (event.altKey) return null;
        if (!(event.ctrlKey || event.metaKey)) return null;

        var targetEl = event.target || activeElement || null;
        if (isNativeTextEditingElement(targetEl) || isNativeTextEditingElement(activeElement)) {
            return null;
        }

        var key = typeof event.key === 'string' ? event.key.toLowerCase() : '';
        if (key === 'z') {
            return event.shiftKey ? 'redo' : 'undo';
        }
        if (key === 'y' && !event.shiftKey) {
            return 'redo';
        }
        return null;
    }

    /**
     * Classifies Studio keyboard shortcuts (Undo/Redo + Select All) while strictly
     * respecting IME composition and native text-input selection/editing shortcuts.
     */
    function classifyStudioShortcut(event, activeElement) {
        var hist = classifyHistoryShortcut(event, activeElement);
        if (hist) return hist;
        if (!event) return null;
        if (event.isComposing || event.keyCode === 229) return null;
        if (event.altKey || event.shiftKey) return null;
        if (!(event.ctrlKey || event.metaKey)) return null;

        var targetEl = event.target || activeElement || null;
        if (isNativeTextEditingElement(targetEl) || isNativeTextEditingElement(activeElement)) {
            return null;
        }
        var key = typeof event.key === 'string' ? event.key.toLowerCase() : '';
        if (key === 'a') {
            return 'select-all';
        }
        return null;
    }

    /**
     * Finds ALL active cues at the given video time (in seconds), supporting multiple
     * simultaneous overlapping cues deterministically in document order.
     */
    function findActiveCuesAtTime(cues, timeSeconds) {
        if (!Array.isArray(cues) || cues.length === 0 || typeof timeSeconds !== 'number' || !Number.isFinite(timeSeconds) || timeSeconds < 0) {
            return [];
        }
        var tMs = timeSeconds * 1000;
        var active = [];
        for (var i = 0; i < cues.length; i++) {
            var c = cues[i];
            if (tMs >= c.startMs && tMs <= c.endMs) {
                active.push({ index: i, cueKey: c.cueKey, cue: c });
            }
        }
        return active;
    }

    function isPlainObject(val) {
        if (!val || typeof val !== 'object' || Array.isArray(val)) return false;
        var proto = Object.getPrototypeOf(val);
        return proto === Object.prototype || proto === null;
    }

    function hasOwn(obj, key) {
        return Object.prototype.hasOwnProperty.call(obj, key);
    }

    function isKnownFontFamilyId(id) {
        if (typeof id !== 'string') return false;
        var stacks = Core && Array.isArray(Core.FONT_STACKS) ? Core.FONT_STACKS : [];
        for (var i = 0; i < stacks.length; i++) {
            if (stacks[i].id === id) return true;
        }
        return false;
    }

    function validateStyleFields(rawStyle, partial) {
        if (!isPlainObject(rawStyle)) {
            return { valid: false, error: 'Định dạng kiểu chữ trong bản nháp không hợp lệ.' };
        }
        var out = {};
        var allowedKeys = {
            fontFamilyId: true,
            fontSizePercent: true,
            lineHeight: true,
            bold: true,
            italic: true,
            underline: true,
            color: true,
            backgroundColor: true,
            backgroundOpacity: true,
            shadowMode: true,
            authorLock: true
        };
        var rawKeys = Object.keys(rawStyle);
        for (var k = 0; k < rawKeys.length; k++) {
            var key = rawKeys[k];
            if (DANGEROUS_KEYS[key] || !allowedKeys[key]) {
                return { valid: false, error: 'Định dạng kiểu chữ chứa thuộc tính không được hỗ trợ (' + key + ').' };
            }
        }

        if (!partial || hasOwn(rawStyle, 'fontFamilyId')) {
            if (!isKnownFontFamilyId(rawStyle.fontFamilyId)) {
                return { valid: false, error: 'Phông chữ trong bản nháp không nằm trong danh sách được hỗ trợ.' };
            }
            out.fontFamilyId = rawStyle.fontFamilyId;
        }
        if (!partial || hasOwn(rawStyle, 'fontSizePercent')) {
            if (typeof rawStyle.fontSizePercent !== 'number' || !Number.isFinite(rawStyle.fontSizePercent)
                || rawStyle.fontSizePercent < 50 || rawStyle.fontSizePercent > 200) {
                return { valid: false, error: 'Cỡ chữ trong bản nháp vượt ngoài giới hạn hợp lệ (50%–200%).' };
            }
            out.fontSizePercent = Math.round(rawStyle.fontSizePercent);
        }
        if (hasOwn(rawStyle, 'lineHeight')) {
            if (rawStyle.lineHeight === null || rawStyle.lineHeight === undefined) {
                out.lineHeight = null;
            } else if (typeof rawStyle.lineHeight === 'number' && Number.isFinite(rawStyle.lineHeight)
                && rawStyle.lineHeight >= 0.9 && rawStyle.lineHeight <= 2.0) {
                out.lineHeight = Math.round(rawStyle.lineHeight * 100) / 100;
            } else {
                return { valid: false, error: 'Giãn cách dòng (lineHeight) phải nằm trong khoảng 0.9–2.0 hoặc để mặc định.' };
            }
        } else if (!partial) {
            out.lineHeight = null;
        }
        var boolKeys = ['bold', 'italic', 'underline'];
        for (var b = 0; b < boolKeys.length; b++) {
            var bk = boolKeys[b];
            if (!partial || hasOwn(rawStyle, bk)) {
                if (typeof rawStyle[bk] !== 'boolean') {
                    return { valid: false, error: 'Thuộc tính kiểu chữ "' + bk + '" không hợp lệ.' };
                }
                out[bk] = rawStyle[bk];
            }
        }
        var colorKeys = ['color', 'backgroundColor'];
        for (var c = 0; c < colorKeys.length; c++) {
            var ck = colorKeys[c];
            if (!partial || hasOwn(rawStyle, ck)) {
                if (typeof rawStyle[ck] !== 'string' || !HEX_COLOR_RE.test(rawStyle[ck].trim())) {
                    return { valid: false, error: 'Mã màu "' + ck + '" trong bản nháp không hợp lệ.' };
                }
                out[ck] = rawStyle[ck].trim().toLowerCase();
            }
        }
        if (!partial || hasOwn(rawStyle, 'backgroundOpacity')) {
            if (typeof rawStyle.backgroundOpacity !== 'number' || !Number.isFinite(rawStyle.backgroundOpacity)
                || rawStyle.backgroundOpacity < 0 || rawStyle.backgroundOpacity > 100) {
                return { valid: false, error: 'Độ mờ hộp nền trong bản nháp không hợp lệ (0–100).' };
            }
            out.backgroundOpacity = Math.round(rawStyle.backgroundOpacity);
        }
        if (!partial || hasOwn(rawStyle, 'shadowMode')) {
            if (typeof rawStyle.shadowMode !== 'string' || !VALID_SHADOW_MODES[rawStyle.shadowMode]) {
                return { valid: false, error: 'Chế độ viền/bóng trong bản nháp không hợp lệ.' };
            }
            out.shadowMode = rawStyle.shadowMode;
        }
        if (hasOwn(rawStyle, 'authorLock')) {
            if (typeof rawStyle.authorLock !== 'boolean') {
                return { valid: false, error: 'Trạng thái khóa định dạng (authorLock) phải là giá trị đúng/sai.' };
            }
            out.authorLock = rawStyle.authorLock;
        } else if (!partial) {
            out.authorLock = false;
        }
        return { valid: true, value: out };
    }

    function normalizePlacementDecimal(num) {
        var rounded = Math.round(num * 10) / 10;
        return rounded === 0 ? 0 : rounded;
    }

    function validatePlacementFields(rawPlacement, partial) {
        if (!isPlainObject(rawPlacement)) {
            return { valid: false, error: 'Định dạng vị trí trong bản nháp không hợp lệ.' };
        }
        var out = {};
        var allowedKeys = { preset: true, line: true, lineAlign: true, position: true, positionAlign: true, align: true, size: true };
        var rawKeys = Object.keys(rawPlacement);
        for (var k = 0; k < rawKeys.length; k++) {
            var key = rawKeys[k];
            if (DANGEROUS_KEYS[key] || !allowedKeys[key]) {
                return { valid: false, error: 'Định dạng vị trí chứa thuộc tính không được hỗ trợ (' + key + ').' };
            }
        }
        if (!partial || hasOwn(rawPlacement, 'preset')) {
            if (rawPlacement.preset !== undefined && rawPlacement.preset !== null) {
                if (typeof rawPlacement.preset !== 'string' || !VALID_PLACEMENT_PRESETS[rawPlacement.preset]) {
                    return { valid: false, error: 'Mẫu vị trí trong bản nháp không hợp lệ.' };
                }
                out.preset = rawPlacement.preset;
            } else if (!partial) {
                out.preset = 'default';
            }
        }
        if (!partial || hasOwn(rawPlacement, 'line')) {
            if (rawPlacement.line === null || rawPlacement.line === undefined) {
                out.line = null;
            } else if (typeof rawPlacement.line === 'number' && Number.isFinite(rawPlacement.line)
                && rawPlacement.line >= 0 && rawPlacement.line <= 100) {
                out.line = normalizePlacementDecimal(rawPlacement.line);
            } else {
                return { valid: false, error: 'Giá trị vị trí dọc (line) phải nằm trong khoảng 0–100%.' };
            }
        }
        if (!partial || hasOwn(rawPlacement, 'lineAlign')) {
            if (rawPlacement.lineAlign === null || rawPlacement.lineAlign === undefined) {
                out.lineAlign = null;
            } else if (typeof rawPlacement.lineAlign === 'string' && VALID_LINE_ALIGN[rawPlacement.lineAlign]) {
                out.lineAlign = rawPlacement.lineAlign;
            } else {
                return { valid: false, error: 'Chế độ neo dòng (lineAlign) trong bản nháp không hợp lệ.' };
            }
        }
        if (!partial || hasOwn(rawPlacement, 'position')) {
            if (rawPlacement.position === null || rawPlacement.position === undefined) {
                out.position = null;
            } else if (typeof rawPlacement.position === 'number' && Number.isFinite(rawPlacement.position)
                && rawPlacement.position >= 0 && rawPlacement.position <= 100) {
                out.position = normalizePlacementDecimal(rawPlacement.position);
            } else {
                return { valid: false, error: 'Giá trị vị trí ngang (position) phải nằm trong khoảng 0–100%.' };
            }
        }
        if (!partial || hasOwn(rawPlacement, 'positionAlign')) {
            if (rawPlacement.positionAlign === null || rawPlacement.positionAlign === undefined) {
                out.positionAlign = null;
            } else if (typeof rawPlacement.positionAlign === 'string' && VALID_POSITION_ALIGN[rawPlacement.positionAlign]) {
                out.positionAlign = rawPlacement.positionAlign;
            } else {
                return { valid: false, error: 'Chế độ neo ngang (positionAlign) trong bản nháp không hợp lệ.' };
            }
        }
        if (!partial || hasOwn(rawPlacement, 'align')) {
            if (rawPlacement.align === null || rawPlacement.align === undefined) {
                out.align = null;
            } else if (typeof rawPlacement.align === 'string' && VALID_TEXT_ALIGN[rawPlacement.align]) {
                out.align = rawPlacement.align;
            } else {
                return { valid: false, error: 'Căn lề phụ đề (align) trong bản nháp không hợp lệ.' };
            }
        }
        if (!partial || hasOwn(rawPlacement, 'size')) {
            if (rawPlacement.size === null || rawPlacement.size === undefined) {
                out.size = null;
            } else if (typeof rawPlacement.size === 'number' && Number.isFinite(rawPlacement.size)
                && rawPlacement.size >= 1 && rawPlacement.size <= 100) {
                out.size = normalizePlacementDecimal(rawPlacement.size);
            } else {
                return { valid: false, error: 'Độ rộng khung phụ đề (size) phải nằm trong khoảng 1–100%.' };
            }
        }
        return { valid: true, value: out };
    }

    function validateEffectFields(rawEffect, partial) {
        if (!isPlainObject(rawEffect)) {
            return { valid: false, error: 'Cấu hình hiệu ứng phụ đề không hợp lệ.' };
        }
        var out = {};
        var allowedKeys = { fadeInMs: true, fadeOutMs: true };
        var rawKeys = Object.keys(rawEffect);
        for (var k = 0; k < rawKeys.length; k++) {
            var key = rawKeys[k];
            if (DANGEROUS_KEYS[key] || !allowedKeys[key]) {
                return { valid: false, error: 'Cấu hình hiệu ứng chứa thuộc tính không được hỗ trợ (' + key + ').' };
            }
        }
        var minMs = (Core && Core.EFFECT_BOUNDS) ? Core.EFFECT_BOUNDS.minMs : 0;
        var maxMs = (Core && Core.EFFECT_BOUNDS) ? Core.EFFECT_BOUNDS.maxMs : 2000;
        var fields = ['fadeInMs', 'fadeOutMs'];
        for (var i = 0; i < fields.length; i++) {
            var f = fields[i];
            if (hasOwn(rawEffect, f)) {
                var val = rawEffect[f];
                if (typeof val !== 'number' || !Number.isFinite(val) || !Number.isInteger(val)
                    || val < minMs || val > maxMs) {
                    return {
                        valid: false,
                        error: 'Thời lượng hiệu ứng (' + f + ') phải là số nguyên từ ' + minMs + ' đến ' + maxMs + ' ms.'
                    };
                }
                out[f] = val;
            } else if (!partial) {
                out[f] = 0;
            }
        }
        return { valid: true, value: out };
    }

    function validateSingleLineSafe(text, label, maxLen) {
        if (typeof text !== 'string') {
            return { valid: false, error: label + ' phải là chuỗi văn bản hợp lệ.' };
        }
        if (text.length > (maxLen || 256)) {
            return { valid: false, error: label + ' vượt quá độ dài cho phép.' };
        }
        if (/[\r\n\0]/.test(text) || text.indexOf('-->') >= 0) {
            return { valid: false, error: label + ' chứa ký tự điều khiển hoặc chuỗi "-->" không hợp lệ.' };
        }
        if (Core.UNSAFE_PAYLOAD_RE && Core.UNSAFE_PAYLOAD_RE.test(text)) {
            return { valid: false, error: label + ' chứa mã HTML/script không an toàn.' };
        }
        return { valid: true, value: text };
    }

    /**
     * Strictly validates and sanitizes an untrusted editing snapshot (from IndexedDB or
     * imported JSON backup) before it may ever enter the Subtitle Studio controller.
     *
     * Rejects:
     * - Unsupported schema versions or non-object payloads
     * - Duplicate or unsafe cueKeys, prototype pollution keys
     * - Invalid timestamps, empty/multiline-blank/unsafe/unsupported cue text
     * - Mismatched or broken block references (enforces 1-to-1 CUE bijection)
     * - Invalid formatting values or tampered manual line-break overrides
     * - Snapshots that fail WebVTT serialization or exceed MAX_WEBVTT_BYTES
     */
    function validateStudioSnapshot(rawSnapshot) {
        if (!isPlainObject(rawSnapshot)) {
            return { valid: false, error: 'Cấu trúc bản chụp biên tập không hợp lệ.' };
        }
        if (rawSnapshot.version !== SNAPSHOT_SCHEMA_VERSION) {
            return {
                valid: false,
                error: 'Phiên bản cấu trúc bản nháp không được hỗ trợ (nhận được: '
                    + String(rawSnapshot.version) + ', hỗ trợ: ' + SNAPSHOT_SCHEMA_VERSION + ').'
            };
        }

        // Header line & metadata
        var headerCheck = validateSingleLineSafe(rawSnapshot.headerLine, 'Dòng tiêu đề WebVTT', 256);
        if (!headerCheck.valid || !/^WEBVTT(?:$|[ \t])/.test(headerCheck.value)) {
            return { valid: false, error: 'Dòng tiêu đề WebVTT trong bản nháp không hợp lệ.' };
        }
        var headerMetaLines = [];
        if (rawSnapshot.headerMetaLines !== undefined) {
            if (!Array.isArray(rawSnapshot.headerMetaLines)
                || rawSnapshot.headerMetaLines.length > MAX_SNAPSHOT_HEADER_META_LINES) {
                return { valid: false, error: 'Danh sách siêu dữ liệu đầu tệp trong bản nháp không hợp lệ.' };
            }
            for (var hm = 0; hm < rawSnapshot.headerMetaLines.length; hm++) {
                var hmCheck = validateSingleLineSafe(rawSnapshot.headerMetaLines[hm], 'Siêu dữ liệu đầu tệp', 512);
                if (!hmCheck.valid) return { valid: false, error: hmCheck.error };
                headerMetaLines.push(hmCheck.value);
            }
        }

        // Cues validation
        if (!Array.isArray(rawSnapshot.cues)) {
            return { valid: false, error: 'Danh sách câu phụ đề trong bản nháp không hợp lệ.' };
        }
        if (rawSnapshot.cues.length > MAX_SNAPSHOT_CUES) {
            return {
                valid: false,
                error: 'Số lượng câu phụ đề vượt quá giới hạn an toàn (' + MAX_SNAPSHOT_CUES + ' câu).'
            };
        }

        var cleanCues = new Array(rawSnapshot.cues.length);
        var cueByKey = Object.create(null);
        var maxNumericCueKey = 0;

        for (var i = 0; i < rawSnapshot.cues.length; i++) {
            var rc = rawSnapshot.cues[i];
            if (!isPlainObject(rc)) {
                return { valid: false, error: 'Câu phụ đề #' + (i + 1) + ' trong bản nháp bị hỏng.' };
            }
            if (typeof rc.cueKey !== 'string' || !SAFE_CUE_KEY_RE.test(rc.cueKey) || DANGEROUS_KEYS[rc.cueKey]) {
                return { valid: false, error: 'Mã định danh nội bộ của câu phụ đề #' + (i + 1) + ' không hợp lệ.' };
            }
            if (cueByKey[rc.cueKey]) {
                return { valid: false, error: 'Bản nháp chứa mã định danh câu phụ đề bị trùng lặp (' + rc.cueKey + ').' };
            }
            var seqMatch = /^cue-k-(\d+)$/.exec(rc.cueKey);
            if (seqMatch) {
                var parsedSeq = parseInt(seqMatch[1], 10);
                if (Number.isFinite(parsedSeq) && parsedSeq > maxNumericCueKey) {
                    maxNumericCueKey = parsedSeq;
                }
            }

            var cueId = null;
            if (rc.id !== null && rc.id !== undefined) {
                var idCheck = validateSingleLineSafe(String(rc.id), 'Định danh câu #' + (i + 1), 256);
                if (!idCheck.valid) return { valid: false, error: idCheck.error };
                cueId = idCheck.value.trim() !== '' ? idCheck.value : null;
            }

            var range = validateTimestampRange(rc.startMs, rc.endMs);
            if (!range.valid) {
                return { valid: false, error: 'Câu phụ đề #' + (i + 1) + ': ' + range.error };
            }

            if (!Array.isArray(rc.originalPlainLines) || rc.originalPlainLines.length === 0
                || rc.originalPlainLines.length > MAX_CUE_TEXT_LINES) {
                return { valid: false, error: 'Lời thoại câu phụ đề #' + (i + 1) + ' trong bản nháp không hợp lệ.' };
            }
            for (var pl = 0; pl < rc.originalPlainLines.length; pl++) {
                if (typeof rc.originalPlainLines[pl] !== 'string' || rc.originalPlainLines[pl].length > MAX_CUE_LINE_LENGTH) {
                    return { valid: false, error: 'Dòng lời thoại câu phụ đề #' + (i + 1) + ' không hợp lệ hoặc quá dài.' };
                }
            }
            var plainCheck = validateCueTextEdit(rc.originalPlainLines.join('\n'));
            if (!plainCheck.valid) {
                return { valid: false, error: 'Câu phụ đề #' + (i + 1) + ': ' + plainCheck.error };
            }

            var cleanRawLines = plainCheck.lines.slice();
            if (rc.rawPayloadLines !== undefined) {
                if (!Array.isArray(rc.rawPayloadLines) || rc.rawPayloadLines.length === 0
                    || rc.rawPayloadLines.length > MAX_CUE_TEXT_LINES) {
                    return { valid: false, error: 'Nội dung thô của câu phụ đề #' + (i + 1) + ' không hợp lệ.' };
                }
                for (var rl = 0; rl < rc.rawPayloadLines.length; rl++) {
                    if (typeof rc.rawPayloadLines[rl] !== 'string' || rc.rawPayloadLines[rl].length > MAX_CUE_LINE_LENGTH) {
                        return { valid: false, error: 'Dòng nội dung thô câu #' + (i + 1) + ' không hợp lệ.' };
                    }
                }
                var rawCheck = validateCueTextEdit(rc.rawPayloadLines.join('\n'));
                if (!rawCheck.valid) {
                    return { valid: false, error: 'Câu phụ đề #' + (i + 1) + ': ' + rawCheck.error };
                }
                cleanRawLines = rawCheck.lines;
            }

            var cleanSettingsMap = {};
            if (rc.settingsMap !== undefined) {
                if (!isPlainObject(rc.settingsMap)) {
                    return { valid: false, error: 'Thiết lập cue settings của câu #' + (i + 1) + ' không hợp lệ.' };
                }
                var sKeys = Object.keys(rc.settingsMap);
                if (sKeys.length > 32) {
                    return { valid: false, error: 'Câu #' + (i + 1) + ' chứa quá nhiều cue settings.' };
                }
                for (var sk = 0; sk < sKeys.length; sk++) {
                    var sKey = sKeys[sk];
                    if (DANGEROUS_KEYS[sKey] || !SAFE_SETTING_KEY_RE.test(sKey)) {
                        return { valid: false, error: 'Tên cue setting không hợp lệ ở câu #' + (i + 1) + '.' };
                    }
                    var sVal = rc.settingsMap[sKey];
                    if (typeof sVal !== 'string' || sVal.length === 0 || sVal.length > 128
                        || /[\s\r\n\0]/.test(sVal) || sVal.indexOf('-->') >= 0
                        || (Core.UNSAFE_PAYLOAD_RE && Core.UNSAFE_PAYLOAD_RE.test(sVal))) {
                        return { valid: false, error: 'Giá trị cue setting không hợp lệ ở câu #' + (i + 1) + '.' };
                    }
                    cleanSettingsMap[sKey] = sVal;
                }
            }

            var originalSettingsRaw = '';
            if (rc.originalSettingsRaw !== undefined && rc.originalSettingsRaw !== null) {
                var rawSetCheck = validateSingleLineSafe(String(rc.originalSettingsRaw), 'Cue settings gốc câu #' + (i + 1), 512);
                if (!rawSetCheck.valid) return { valid: false, error: rawSetCheck.error };
                originalSettingsRaw = rawSetCheck.value;
            }

            var managedClassIndex = null;
            if (rc.managedClassIndex !== null && rc.managedClassIndex !== undefined) {
                if (!Number.isInteger(rc.managedClassIndex) || rc.managedClassIndex < 0) {
                    return { valid: false, error: 'Chỉ số lớp định dạng ở câu #' + (i + 1) + ' không hợp lệ.' };
                }
                managedClassIndex = rc.managedClassIndex;
            }

            var cleanCue = {
                cueKey: rc.cueKey,
                index: i,
                id: cueId,
                startText: range.startText,
                endText: range.endText,
                startMs: range.startMs,
                endMs: range.endMs,
                originalSettingsRaw: originalSettingsRaw,
                settingsMap: cleanSettingsMap,
                rawPayloadLines: cleanRawLines,
                originalPlainLines: plainCheck.lines,
                managedClassIndex: managedClassIndex
            };
            cleanCues[i] = cleanCue;
            cueByKey[cleanCue.cueKey] = cleanCue;
        }

        // Blocks validation (strict 1-to-1 CUE bijection and safe non-CUE blocks)
        if (!Array.isArray(rawSnapshot.blocks) || rawSnapshot.blocks.length > MAX_SNAPSHOT_BLOCKS) {
            return { valid: false, error: 'Danh sách khối WebVTT trong bản nháp không hợp lệ.' };
        }
        var cleanBlocks = new Array(rawSnapshot.blocks.length);
        var seenCueBlockKeys = Object.create(null);
        var cueBlockOrderIdx = 0;

        for (var bi = 0; bi < rawSnapshot.blocks.length; bi++) {
            var rb = rawSnapshot.blocks[bi];
            if (!isPlainObject(rb) || typeof rb.kind !== 'string' || !VALID_BLOCK_KINDS[rb.kind]) {
                return { valid: false, error: 'Khối WebVTT #' + (bi + 1) + ' trong bản nháp không được hỗ trợ.' };
            }
            if (rb.kind === 'CUE') {
                if (typeof rb.cueKey !== 'string' || !cueByKey[rb.cueKey]) {
                    return { valid: false, error: 'Khối CUE #' + (bi + 1) + ' tham chiếu câu phụ đề không tồn tại.' };
                }
                if (seenCueBlockKeys[rb.cueKey]) {
                    return { valid: false, error: 'Khối CUE tham chiếu trùng lặp mã câu "' + rb.cueKey + '".' };
                }
                if (cueBlockOrderIdx >= cleanCues.length || cleanCues[cueBlockOrderIdx].cueKey !== rb.cueKey) {
                    return { valid: false, error: 'Thứ tự khối CUE không khớp với danh sách câu phụ đề trong bản nháp.' };
                }
                seenCueBlockKeys[rb.cueKey] = true;
                cueBlockOrderIdx++;
                cleanBlocks[bi] = { kind: 'CUE', cueKey: rb.cueKey };
            } else {
                if (!Array.isArray(rb.lines) || rb.lines.length > MAX_NON_CUE_BLOCK_LINES) {
                    return { valid: false, error: 'Nội dung khối ' + rb.kind + ' trong bản nháp không hợp lệ.' };
                }
                var cleanBlockLines = new Array(rb.lines.length);
                for (var bl = 0; bl < rb.lines.length; bl++) {
                    if (typeof rb.lines[bl] !== 'string' || rb.lines[bl].length > MAX_CUE_LINE_LENGTH
                        || /[\r\n\0]/.test(rb.lines[bl]) || rb.lines[bl].indexOf('-->') >= 0) {
                        return { valid: false, error: 'Dòng trong khối ' + rb.kind + ' chứa ký tự không hợp lệ.' };
                    }
                    if (rb.kind === 'STYLE' && UNSAFE_STYLE_BLOCK_RE.test(rb.lines[bl])) {
                        return { valid: false, error: 'Khối STYLE trong bản nháp chứa quy tắc CSS không an toàn.' };
                    }
                    if (rb.kind !== 'STYLE' && Core.UNSAFE_PAYLOAD_RE && Core.UNSAFE_PAYLOAD_RE.test(rb.lines[bl])) {
                        return { valid: false, error: 'Khối ' + rb.kind + ' trong bản nháp chứa nội dung không an toàn.' };
                    }
                    cleanBlockLines[bl] = rb.lines[bl];
                }
                cleanBlocks[bi] = {
                    kind: rb.kind,
                    lines: cleanBlockLines,
                    managed: !!rb.managed,
                    managedLayerIntent: !!rb.managedLayerIntent,
                    managedEffects: !!rb.managedEffects
                };
            }
        }
        if (cueBlockOrderIdx !== cleanCues.length) {
            return { valid: false, error: 'Số lượng khối CUE không khớp với danh sách câu phụ đề trong bản nháp.' };
        }

        // Formatting state validation
        var rfs = rawSnapshot.formattingState;
        if (!isPlainObject(rfs)) {
            return { valid: false, error: 'Trạng thái định dạng trong bản nháp không hợp lệ.' };
        }
        if (typeof rfs.presetId !== 'string' || !VALID_PRESET_IDS[rfs.presetId]) {
            return { valid: false, error: 'Tên preset định dạng trong bản nháp không hợp lệ.' };
        }
        if (typeof rfs.trackStyleActive !== 'boolean') {
            return { valid: false, error: 'Trạng thái kích hoạt kiểu toàn track không hợp lệ.' };
        }
        var tsCheck = validateStyleFields(rfs.trackStyle, false);
        if (!tsCheck.valid) return { valid: false, error: tsCheck.error };
        var tpCheck = validatePlacementFields(rfs.trackPlacement, false);
        if (!tpCheck.valid) return { valid: false, error: tpCheck.error };
        var teValue = Core.createDefaultEffect();
        if (hasOwn(rfs, 'trackEffect') && rfs.trackEffect !== undefined && rfs.trackEffect !== null) {
            var teCheck = validateEffectFields(rfs.trackEffect, false);
            if (!teCheck.valid) return { valid: false, error: teCheck.error };
            teValue = teCheck.value;
        }

        var cleanOverrides = {};
        if (rfs.cueOverridesByKey !== undefined) {
            if (!isPlainObject(rfs.cueOverridesByKey)) {
                return { valid: false, error: 'Danh sách định dạng riêng theo từng câu không hợp lệ.' };
            }
            var ovKeys = Object.keys(rfs.cueOverridesByKey);
            for (var oi = 0; oi < ovKeys.length; oi++) {
                var ovKey = ovKeys[oi];
                if (DANGEROUS_KEYS[ovKey] || !cueByKey[ovKey]) {
                    return { valid: false, error: 'Định dạng riêng tham chiếu câu phụ đề không tồn tại (' + ovKey + ').' };
                }
                var rawBucket = rfs.cueOverridesByKey[ovKey];
                if (!isPlainObject(rawBucket)) {
                    return { valid: false, error: 'Định dạng riêng của câu "' + ovKey + '" không hợp lệ.' };
                }
                var bucketKeys = Object.keys(rawBucket);
                for (var bk2 = 0; bk2 < bucketKeys.length; bk2++) {
                    var bKey = bucketKeys[bk2];
                    if (DANGEROUS_KEYS[bKey] || (bKey !== 'style' && bKey !== 'placement' && bKey !== 'effect' && bKey !== 'lines')) {
                        return { valid: false, error: 'Định dạng riêng chứa trường không được hỗ trợ (' + bKey + ').' };
                    }
                }
                var cleanBucket = {};
                if (hasOwn(rawBucket, 'style') && rawBucket.style !== undefined && rawBucket.style !== null) {
                    var csCheck = validateStyleFields(rawBucket.style, true);
                    if (!csCheck.valid) return { valid: false, error: 'Câu "' + ovKey + '": ' + csCheck.error };
                    if (Object.keys(csCheck.value).length > 0) cleanBucket.style = csCheck.value;
                }
                if (hasOwn(rawBucket, 'placement') && rawBucket.placement !== undefined && rawBucket.placement !== null) {
                    var cpCheck = validatePlacementFields(rawBucket.placement, true);
                    if (!cpCheck.valid) return { valid: false, error: 'Câu "' + ovKey + '": ' + cpCheck.error };
                    if (Object.keys(cpCheck.value).length > 0) cleanBucket.placement = cpCheck.value;
                }
                if (hasOwn(rawBucket, 'effect') && rawBucket.effect !== undefined && rawBucket.effect !== null) {
                    var ceCheck = validateEffectFields(rawBucket.effect, true);
                    if (!ceCheck.valid) return { valid: false, error: 'Câu "' + ovKey + '": ' + ceCheck.error };
                    if (Object.keys(ceCheck.value).length > 0) cleanBucket.effect = ceCheck.value;
                }
                if (hasOwn(rawBucket, 'lines') && rawBucket.lines !== undefined && rawBucket.lines !== null) {
                    if (!Array.isArray(rawBucket.lines) || rawBucket.lines.length === 0
                        || rawBucket.lines.length > MAX_CUE_TEXT_LINES) {
                        return { valid: false, error: 'Ngắt dòng thủ công của câu "' + ovKey + '" không hợp lệ.' };
                    }
                    for (var li = 0; li < rawBucket.lines.length; li++) {
                        if (typeof rawBucket.lines[li] !== 'string' || rawBucket.lines[li].length > MAX_CUE_LINE_LENGTH) {
                            return { valid: false, error: 'Dòng ngắt dòng thủ công của câu "' + ovKey + '" không hợp lệ.' };
                        }
                    }
                    var lbCheck = Core.validateManualLineBreakEdit(cueByKey[ovKey].originalPlainLines, rawBucket.lines.join('\n'));
                    if (!lbCheck.valid) {
                        return { valid: false, error: 'Ngắt dòng câu "' + ovKey + '": ' + lbCheck.error };
                    }
                    cleanBucket.lines = lbCheck.lines;
                }
                if (cleanBucket.style || cleanBucket.placement || cleanBucket.effect || cleanBucket.lines) {
                    cleanOverrides[ovKey] = cleanBucket;
                }
            }
        }

        var cleanFormattingState = {
            presetId: rfs.presetId,
            trackStyleActive: rfs.trackStyleActive,
            trackStyle: tsCheck.value,
            trackPlacement: tpCheck.value,
            trackEffect: teValue,
            cueOverridesByKey: cleanOverrides
        };

        // Selection, scope & key sequence validation
        var cleanSelectedKey = null;
        if (rawSnapshot.selectedCueKey !== null && rawSnapshot.selectedCueKey !== undefined) {
            if (typeof rawSnapshot.selectedCueKey !== 'string' || !cueByKey[rawSnapshot.selectedCueKey]) {
                return { valid: false, error: 'Câu phụ đề đang chọn trong bản nháp không tồn tại.' };
            }
            cleanSelectedKey = rawSnapshot.selectedCueKey;
        } else if (cleanCues.length > 0) {
            cleanSelectedKey = cleanCues[0].cueKey;
        }

        var cleanScope = 'track';
        if (rawSnapshot.scope !== undefined) {
            if (rawSnapshot.scope !== 'track' && rawSnapshot.scope !== 'cue') {
                return { valid: false, error: 'Phạm vi định dạng (scope) trong bản nháp không hợp lệ.' };
            }
            cleanScope = (rawSnapshot.scope === 'cue' && cleanCues.length > 0) ? 'cue' : 'track';
        }

        var minNextSeq = Math.max(maxNumericCueKey + 1, cleanCues.length + 1);
        var cleanNextCueKeySeq = minNextSeq;
        if (rawSnapshot.nextCueKeySeq !== undefined) {
            if (!Number.isInteger(rawSnapshot.nextCueKeySeq) || rawSnapshot.nextCueKeySeq < 1
                || rawSnapshot.nextCueKeySeq > 1000000000) {
                return { valid: false, error: 'Bộ đếm mã câu phụ đề (nextCueKeySeq) trong bản nháp không hợp lệ.' };
            }
            cleanNextCueKeySeq = Math.max(rawSnapshot.nextCueKeySeq, minNextSeq);
        }

        // Verify the sanitized snapshot serializes cleanly under the actual WebVTT contract & byte limit
        try {
            var testDoc = {
                hasBom: false,
                lineEnding: '\n',
                headerLine: headerCheck.value,
                headerMetaLines: headerMetaLines,
                blocks: cleanBlocks,
                cues: cleanCues,
                nextCueKeySeq: cleanNextCueKeySeq,
                unsupportedConstructs: [],
                hasUnsupportedConstructs: false,
                parsedManagedStyle: null,
                rawText: ''
            };
            Core.serializeWebVtt(testDoc, cleanFormattingState);
        } catch (serErr) {
            return {
                valid: false,
                error: (serErr && serErr.message)
                    ? ('Bản nháp không vượt qua kiểm tra hợp lệ WebVTT: ' + serErr.message)
                    : 'Bản nháp không thể tuần tự hóa thành WebVTT hợp lệ.'
            };
        }

        return {
            valid: true,
            snapshot: {
                version: SNAPSHOT_SCHEMA_VERSION,
                headerLine: headerCheck.value,
                headerMetaLines: headerMetaLines,
                cues: cleanCues,
                blocks: cleanBlocks,
                formattingState: cleanFormattingState,
                selectedCueKey: cleanSelectedKey,
                scope: cleanScope,
                nextCueKeySeq: cleanNextCueKeySeq
            }
        };
    }

    function cloneCueObject(cue, newIndex) {
        return {
            cueKey: cue.cueKey,
            index: newIndex !== undefined ? newIndex : cue.index,
            id: cue.id !== undefined ? cue.id : null,
            startText: cue.startText,
            endText: cue.endText,
            startMs: cue.startMs,
            endMs: cue.endMs,
            originalSettingsRaw: cue.originalSettingsRaw || '',
            settingsMap: clonePlain(cue.settingsMap || {}),
            rawPayloadLines: Array.isArray(cue.rawPayloadLines) ? cue.rawPayloadLines.slice() : [],
            originalPlainLines: Array.isArray(cue.originalPlainLines) ? cue.originalPlainLines.slice() : [],
            managedClassIndex: cue.managedClassIndex !== undefined ? cue.managedClassIndex : null
        };
    }

    function cloneFormattingStateForSnapshot(fs) {
        var overridesCopy = {};
        var srcMap = (fs && fs.cueOverridesByKey) || {};
        var keys = Object.keys(srcMap);
        for (var i = 0; i < keys.length; i++) {
            overridesCopy[keys[i]] = srcMap[keys[i]]; // Structural sharing of per-cue override buckets
        }
        return {
            presetId: fs.presetId || 'none',
            trackStyleActive: !!fs.trackStyleActive,
            trackStyle: clonePlain(fs.trackStyle || Core.createDefaultStyle()),
            trackPlacement: clonePlain(fs.trackPlacement || Core.createDefaultPlacement()),
            trackEffect: clonePlain(fs.trackEffect || Core.createDefaultEffect()),
            cueOverridesByKey: overridesCopy
        };
    }

    function cloneOverrideBucket(bucket) {
        if (!bucket) return {};
        var out = {};
        if (bucket.style) out.style = clonePlain(bucket.style);
        if (bucket.placement) out.placement = clonePlain(bucket.placement);
        if (bucket.effect) out.effect = clonePlain(bucket.effect);
        if (Array.isArray(bucket.lines)) out.lines = bucket.lines.slice();
        return out;
    }

    function isOverrideBucketEmpty(bucket) {
        if (!bucket) return true;
        var hasStyle = !!(bucket.style && Object.keys(bucket.style).length > 0);
        var hasPlacement = !!(bucket.placement && Object.keys(bucket.placement).length > 0);
        var hasEffect = !!(bucket.effect && Object.keys(bucket.effect).length > 0);
        var hasLines = !!(Array.isArray(bucket.lines) && bucket.lines.length > 0);
        return !hasStyle && !hasPlacement && !hasEffect && !hasLines;
    }

    function deriveKeyedFormattingState(parsedDoc) {
        var legacy = Core.deriveInitialFormattingState(parsedDoc);
        var byKey = {};
        var cues = (parsedDoc && Array.isArray(parsedDoc.cues)) ? parsedDoc.cues : [];
        for (var i = 0; i < cues.length; i++) {
            var cue = cues[i];
            var ov = legacy.cueOverrides[cue.index];
            if (ov && !isOverrideBucketEmpty(ov)) {
                byKey[cue.cueKey] = cloneOverrideBucket(ov);
            }
        }
        return {
            presetId: legacy.presetId,
            trackStyleActive: legacy.trackStyleActive,
            trackStyle: legacy.trackStyle,
            trackPlacement: legacy.trackPlacement,
            trackEffect: legacy.trackEffect ? clonePlain(legacy.trackEffect) : Core.createDefaultEffect(),
            cueOverridesByKey: byKey
        };
    }

    function cloneBlocksArray(blocks) {
        var src = Array.isArray(blocks) ? blocks : [];
        var out = new Array(src.length);
        for (var i = 0; i < src.length; i++) {
            var blk = src[i];
            if (blk.kind === 'CUE') {
                out[i] = { kind: 'CUE', cueKey: blk.cueKey };
            } else {
                // Non-cue blocks (REGION, STYLE, NOTE) are immutable; reuse lines reference safely
                out[i] = blk;
            }
        }
        return out;
    }

    function findCueIndexByKey(cues, cueKey) {
        if (!cueKey || !Array.isArray(cues)) return -1;
        for (var i = 0; i < cues.length; i++) {
            if (cues[i].cueKey === cueKey) return i;
        }
        return -1;
    }

    function findBlockIndexByCueKey(blocks, cueKey) {
        if (!cueKey || !Array.isArray(blocks)) return -1;
        for (var i = 0; i < blocks.length; i++) {
            if (blocks[i].kind === 'CUE' && blocks[i].cueKey === cueKey) return i;
        }
        return -1;
    }

    function insertCueBlockAtCueIndex(blocks, cuesAfterInsert, insertedIdx, newCueKey) {
        var nextBlocks = blocks.slice();
        var newBlock = { kind: 'CUE', cueKey: newCueKey };
        if (insertedIdx + 1 < cuesAfterInsert.length) {
            var nextCueKey = cuesAfterInsert[insertedIdx + 1].cueKey;
            var nextBlockIdx = findBlockIndexByCueKey(nextBlocks, nextCueKey);
            if (nextBlockIdx >= 0) {
                nextBlocks.splice(nextBlockIdx, 0, newBlock);
                return nextBlocks;
            }
        }
        if (insertedIdx - 1 >= 0) {
            var prevCueKey = cuesAfterInsert[insertedIdx - 1].cueKey;
            var prevBlockIdx = findBlockIndexByCueKey(nextBlocks, prevCueKey);
            if (prevBlockIdx >= 0) {
                nextBlocks.splice(prevBlockIdx + 1, 0, newBlock);
                return nextBlocks;
            }
        }
        nextBlocks.push(newBlock);
        return nextBlocks;
    }

    function removeCueBlockByKey(blocks, cueKey) {
        var out = [];
        for (var i = 0; i < blocks.length; i++) {
            if (blocks[i].kind === 'CUE' && blocks[i].cueKey === cueKey) continue;
            out.push(blocks[i]);
        }
        return out;
    }

    /**
     * Reorders a single cue into deterministic ascending-startMs order while preserving
     * relative order of equal-start cues and all non-cue blocks (REGION, STYLE, NOTE).
     */
    function repositionCueDeterministically(cues, blocks, cueKey) {
        var oldIdx = findCueIndexByKey(cues, cueKey);
        if (oldIdx < 0) return { cues: cues, blocks: blocks, moved: false };
        var target = cues[oldIdx];
        var without = cues.slice(0, oldIdx).concat(cues.slice(oldIdx + 1));

        // Find deterministic target slot:
        // Move only when target violates ascending startMs relative to its current neighbors
        var prevCue = oldIdx > 0 ? cues[oldIdx - 1] : null;
        var nextCue = oldIdx + 1 < cues.length ? cues[oldIdx + 1] : null;
        var violatesLeft = !!(prevCue && target.startMs < prevCue.startMs);
        var violatesRight = !!(nextCue && target.startMs > nextCue.startMs);

        if (!violatesLeft && !violatesRight) {
            return { cues: cues, blocks: blocks, moved: false };
        }

        var insertIdx = 0;
        if (violatesLeft) {
            // Place before the first cue with strictly greater startMs (keeping earlier equal-start cues ahead)
            while (insertIdx < without.length && without[insertIdx].startMs <= target.startMs) {
                insertIdx++;
            }
        } else {
            // violatesRight: advance past all cues with startMs <= target.startMs
            while (insertIdx < without.length && without[insertIdx].startMs <= target.startMs) {
                insertIdx++;
            }
        }

        var nextCues = without.slice(0, insertIdx).concat([target], without.slice(insertIdx));
        var blocksWithout = removeCueBlockByKey(blocks, cueKey);
        var nextBlocks = insertCueBlockAtCueIndex(blocksWithout, nextCues, insertIdx, cueKey);
        return { cues: nextCues, blocks: nextBlocks, moved: insertIdx !== oldIdx };
    }

    function computeDefaultTimingBefore(cues, targetIndex) {
        if (!cues || cues.length === 0) {
            return { startMs: 0, endMs: DEFAULT_NEW_CUE_DURATION_MS };
        }
        var target = cues[targetIndex];
        var prev = targetIndex > 0 ? cues[targetIndex - 1] : null;
        if (target.startMs === 0) {
            return {
                startMs: 0,
                endMs: Math.max(1, Math.min(DEFAULT_NEW_CUE_DURATION_MS, target.endMs))
            };
        }
        var endMs = target.startMs;
        var minStart = (prev && prev.endMs < endMs) ? prev.endMs : 0;
        var startMs = Math.max(minStart, endMs - DEFAULT_NEW_CUE_DURATION_MS);
        if (startMs >= endMs) {
            startMs = Math.max(0, endMs - Math.min(DEFAULT_NEW_CUE_DURATION_MS, endMs));
        }
        if (startMs >= endMs) {
            startMs = 0;
            endMs = Math.max(1, endMs);
        }
        return { startMs: startMs, endMs: endMs };
    }

    function computeDefaultTimingAfter(cues, targetIndex) {
        if (!cues || cues.length === 0) {
            return { startMs: 0, endMs: DEFAULT_NEW_CUE_DURATION_MS };
        }
        var target = cues[targetIndex];
        var next = targetIndex + 1 < cues.length ? cues[targetIndex + 1] : null;
        var startMs = target.endMs;
        var endMs = startMs + DEFAULT_NEW_CUE_DURATION_MS;
        if (next && next.startMs > startMs) {
            endMs = Math.min(endMs, next.startMs);
        }
        if (endMs <= startMs) {
            endMs = startMs + DEFAULT_NEW_CUE_DURATION_MS;
        }
        return { startMs: startMs, endMs: endMs };
    }

    /**
     * Creates a stateful Subtitle Studio document & bounded history controller
     * around an immutable parsed source WebVTT document.
     */
    function createStudioDocumentController(sourceParsedDoc, options) {
        if (!sourceParsedDoc) {
            throw new Error('Cần tài liệu WebVTT đã phân tích để khởi tạo phiên biên tập.');
        }
        var opts = options || {};
        var maxHistory = (typeof opts.maxHistory === 'number' && opts.maxHistory >= 1)
            ? Math.floor(opts.maxHistory)
            : DEFAULT_MAX_HISTORY;
        var startDirty = !!opts.startDirty;

        // Immutable source document snapshot (never mutated)
        var sourceDoc = sourceParsedDoc;
        var nextCueKeySeq = Math.max(
            (sourceDoc.nextCueKeySeq || 1),
            (sourceDoc.cues ? sourceDoc.cues.length + 1 : 1)
        );

        var initialCues = (sourceDoc.cues || []).map(function (c, idx) {
            var key = c.cueKey || ('cue-k-' + (idx + 1));
            return cloneCueObject(Object.assign({}, c, { cueKey: key }), idx);
        });
        // Omit recognized managed effects NOTE blocks from initialBlocks: formattingState is the
        // canonical authoring store, and serializeWebVtt() always regenerates bounded NOTE kiemlai-effects-v1
        // blocks from formattingState. This also lets pre-corrective legacy H7C1 files with >500-line or
        // >4000-char managed effects NOTE blocks reopen and persist cleanly without weakening H5 limits.
        var initialBlocks = [];
        var rawSourceBlocks = sourceDoc.blocks || [];
        for (var ib = 0; ib < rawSourceBlocks.length; ib++) {
            var blk = rawSourceBlocks[ib];
            if (blk.kind === 'CUE') {
                var resolved = initialCues[blk.cueIndex];
                initialBlocks.push({ kind: 'CUE', cueKey: blk.cueKey || (resolved ? resolved.cueKey : null) });
                continue;
            }
            if (blk.kind === 'NOTE' && blk.managed && blk.managedEffects) {
                continue;
            }
            initialBlocks.push({
                kind: blk.kind,
                lines: Array.isArray(blk.lines) ? blk.lines.slice() : [],
                managed: !!blk.managed,
                managedLayerIntent: !!blk.managedLayerIntent,
                managedEffects: !!blk.managedEffects
            });
        }
        var initialFormattingState = deriveKeyedFormattingState(sourceDoc);
        var initialSelectedKey = initialCues.length > 0 ? initialCues[0].cueKey : null;

        var revisionSeq = 1;
        var cleanRevisionIds = {};
        if (!startDirty) {
            cleanRevisionIds[revisionSeq] = true;
        }
        var restoreBaselineRevision = 1;

        var current = {
            revisionId: revisionSeq,
            cues: initialCues,
            blocks: initialBlocks,
            formattingState: initialFormattingState,
            selectedCueKey: initialSelectedKey,
            scope: 'track'
        };

        var undoStack = [];
        var redoStack = [];
        var activeGesture = null; // { label, preSnapshot }
        var cachedOverlaps = null;
        var cachedOverlapsRev = -1;

        // H6 transient multi-selection state (keyed strictly by stable internal cueKey;
        // never creates Undo/Redo history entries or triggers draft dirty state)
        var batchSelectedMap = Object.create(null);
        var selectionAnchorKey = initialSelectedKey;

        function getSelectedCueKeys() {
            var ordered = [];
            for (var i = 0; i < current.cues.length; i++) {
                var ck = current.cues[i].cueKey;
                if (batchSelectedMap[ck]) {
                    ordered.push(ck);
                }
            }
            return ordered;
        }

        function reconcileBatchSelection(stateObj) {
            var existing = Object.create(null);
            for (var i = 0; i < stateObj.cues.length; i++) {
                existing[stateObj.cues[i].cueKey] = true;
            }
            var nextMap = Object.create(null);
            var count = 0;
            var keys = Object.keys(batchSelectedMap);
            for (var k = 0; k < keys.length; k++) {
                if (existing[keys[k]]) {
                    nextMap[keys[k]] = true;
                    count++;
                }
            }
            batchSelectedMap = nextMap;
            if (selectionAnchorKey && !existing[selectionAnchorKey]) {
                selectionAnchorKey = stateObj.selectedCueKey || null;
            }
            if (stateObj.scope === 'batch' && count === 0) {
                stateObj.scope = stateObj.cues.length > 0 ? 'track' : 'track';
            }
        }

        function mintCueKey() {
            return 'cue-k-' + (nextCueKeySeq++);
        }

        function snapshotForHistory(stateObj) {
            return {
                revisionId: stateObj.revisionId,
                cues: stateObj.cues.slice(), // Shallow copy; individual cue objects are immutable
                blocks: cloneBlocksArray(stateObj.blocks),
                formattingState: cloneFormattingStateForSnapshot(stateObj.formattingState),
                selectedCueKey: stateObj.selectedCueKey,
                scope: stateObj.scope
            };
        }

        function pushUndoSnapshot(snap) {
            undoStack.push(snap);
            if (undoStack.length > maxHistory) {
                undoStack.splice(0, undoStack.length - maxHistory);
            }
            redoStack.length = 0;
        }

        function ensureSelectedCoherent(stateObj) {
            if (stateObj.cues.length === 0) {
                stateObj.selectedCueKey = null;
                stateObj.scope = 'track';
                batchSelectedMap = Object.create(null);
                selectionAnchorKey = null;
                return;
            }
            if (!stateObj.selectedCueKey || findCueIndexByKey(stateObj.cues, stateObj.selectedCueKey) < 0) {
                stateObj.selectedCueKey = stateObj.cues[0].cueKey;
            }
            reconcileBatchSelection(stateObj);
        }

        function commitPendingGesture() {
            if (!activeGesture) return false;
            var pre = activeGesture.preSnapshot;
            activeGesture = null;
            if (pre.revisionId === current.revisionId) {
                return false;
            }
            pushUndoSnapshot(pre);
            return true;
        }

        function applyCommittedMutation(label, mutatorFn) {
            if (sourceDoc.hasUnsupportedConstructs) {
                return {
                    ok: false,
                    error: 'Tệp chứa thẻ WebVTT nâng cao không được hỗ trợ biên tập tự động.'
                };
            }
            commitPendingGesture();
            var preSnapshot = snapshotForHistory(current);
            var draft = {
                cues: current.cues.slice(),
                blocks: cloneBlocksArray(current.blocks),
                formattingState: cloneFormattingStateForSnapshot(current.formattingState),
                selectedCueKey: current.selectedCueKey,
                scope: current.scope
            };
            var outcome = mutatorFn(draft);
            if (outcome && outcome.ok === false) {
                return outcome;
            }
            if (outcome && outcome.changed === false) {
                return Object.assign({ ok: true, changed: false }, outcome);
            }
            ensureSelectedCoherent(draft);
            revisionSeq++;
            current = {
                revisionId: revisionSeq,
                cues: draft.cues,
                blocks: draft.blocks,
                formattingState: draft.formattingState,
                selectedCueKey: draft.selectedCueKey,
                scope: draft.scope
            };
            pushUndoSnapshot(preSnapshot);
            return Object.assign({ ok: true, changed: true, label: label }, outcome || {});
        }

        function applyTransientMutation(gestureKey, mutatorFn) {
            if (sourceDoc.hasUnsupportedConstructs) {
                return { ok: false, error: 'Tệp chứa thẻ WebVTT nâng cao không được hỗ trợ biên tập tự động.' };
            }
            if (activeGesture && activeGesture.gestureKey !== gestureKey) {
                commitPendingGesture();
            }
            if (!activeGesture) {
                activeGesture = {
                    gestureKey: gestureKey,
                    preSnapshot: snapshotForHistory(current)
                };
            }
            var draft = {
                cues: current.cues.slice(),
                blocks: cloneBlocksArray(current.blocks),
                formattingState: cloneFormattingStateForSnapshot(current.formattingState),
                selectedCueKey: current.selectedCueKey,
                scope: current.scope
            };
            var outcome = mutatorFn(draft);
            if (outcome && outcome.ok === false) {
                return outcome;
            }
            if (outcome && outcome.changed === false) {
                return Object.assign({ ok: true, changed: false, transient: true }, outcome);
            }
            ensureSelectedCoherent(draft);
            revisionSeq++;
            current = {
                revisionId: revisionSeq,
                cues: draft.cues,
                blocks: draft.blocks,
                formattingState: draft.formattingState,
                selectedCueKey: draft.selectedCueKey,
                scope: draft.scope
            };
            return Object.assign({ ok: true, changed: true, transient: true }, outcome || {});
        }

        function getOverlaps() {
            if (cachedOverlaps && cachedOverlapsRev === current.revisionId) {
                return cachedOverlaps;
            }
            cachedOverlaps = detectCueOverlaps(current.cues);
            cachedOverlapsRev = current.revisionId;
            return cachedOverlaps;
        }

        function getIntendedDoc() {
            var cuesWithSyncedIndex = new Array(current.cues.length);
            for (var i = 0; i < current.cues.length; i++) {
                var c = current.cues[i];
                if (c.index === i) {
                    cuesWithSyncedIndex[i] = c;
                } else {
                    cuesWithSyncedIndex[i] = Object.assign({}, c, { index: i });
                }
            }
            return {
                hasBom: sourceDoc.hasBom,
                lineEnding: sourceDoc.lineEnding,
                headerLine: sourceDoc.headerLine,
                headerMetaLines: sourceDoc.headerMetaLines,
                blocks: current.blocks,
                cues: cuesWithSyncedIndex,
                nextCueKeySeq: nextCueKeySeq,
                unsupportedConstructs: sourceDoc.unsupportedConstructs,
                hasUnsupportedConstructs: sourceDoc.hasUnsupportedConstructs,
                parsedManagedStyle: sourceDoc.parsedManagedStyle,
                parsedManagedEffects: sourceDoc.parsedManagedEffects || null,
                hasManagedLayerIntent: Boolean(sourceDoc.hasManagedLayerIntent),
                rawText: sourceDoc.rawText
            };
        }

        function getState() {
            var selectedIdx = current.selectedCueKey ? findCueIndexByKey(current.cues, current.selectedCueKey) : -1;
            var selectedCue = selectedIdx >= 0 ? current.cues[selectedIdx] : null;
            var dirty = !cleanRevisionIds[current.revisionId];
            var selectedCueKeys = getSelectedCueKeys();
            var selectedCueKeySet = Object.create(null);
            for (var si = 0; si < selectedCueKeys.length; si++) {
                selectedCueKeySet[selectedCueKeys[si]] = true;
            }
            return {
                revisionId: current.revisionId,
                cues: current.cues,
                cueCount: current.cues.length,
                blocks: current.blocks,
                formattingState: current.formattingState,
                selectedCueKey: selectedCue ? selectedCue.cueKey : null,
                selectedCueIndex: selectedIdx,
                selectedCue: selectedCue,
                selectedCueKeys: selectedCueKeys,
                selectedCueKeySet: selectedCueKeySet,
                selectedCueCount: selectedCueKeys.length,
                selectionAnchorKey: selectionAnchorKey,
                scope: current.scope,
                canUndo: undoStack.length > 0 || (activeGesture !== null && activeGesture.preSnapshot.revisionId !== current.revisionId),
                canRedo: redoStack.length > 0,
                undoCount: undoStack.length,
                redoCount: redoStack.length,
                maxHistory: maxHistory,
                dirty: dirty,
                overlaps: getOverlaps(),
                hasUnsupportedConstructs: !!sourceDoc.hasUnsupportedConstructs,
                sourceDoc: sourceDoc
            };
        }

        function selectCueByKey(cueKey) {
            var idx = findCueIndexByKey(current.cues, cueKey);
            if (idx < 0) return false;
            current.selectedCueKey = cueKey;
            selectionAnchorKey = cueKey;
            return true;
        }

        function selectCueByIndex(idx) {
            if (!Number.isInteger(idx) || idx < 0 || idx >= current.cues.length) return false;
            current.selectedCueKey = current.cues[idx].cueKey;
            selectionAnchorKey = current.selectedCueKey;
            return true;
        }

        function toggleCueSelection(cueKey) {
            var idx = findCueIndexByKey(current.cues, cueKey);
            if (idx < 0) return { ok: false, selectedCount: getSelectedCueKeys().length };
            if (batchSelectedMap[cueKey]) {
                delete batchSelectedMap[cueKey];
            } else {
                batchSelectedMap[cueKey] = true;
            }
            selectionAnchorKey = cueKey;
            var selectedKeys = getSelectedCueKeys();
            if (selectedKeys.length === 0 && current.scope === 'batch') {
                current.scope = 'track';
            }
            return {
                ok: true,
                selected: !!batchSelectedMap[cueKey],
                selectedCueKeys: selectedKeys,
                selectedCount: selectedKeys.length
            };
        }

        function selectCueRange(targetCueKey, rangeOpts) {
            rangeOpts = rangeOpts || {};
            var targetIdx = findCueIndexByKey(current.cues, targetCueKey);
            if (targetIdx < 0) return { ok: false, selectedCount: getSelectedCueKeys().length };
            var anchorKey = selectionAnchorKey || current.selectedCueKey || (current.cues[0] ? current.cues[0].cueKey : null);
            var anchorIdx = anchorKey ? findCueIndexByKey(current.cues, anchorKey) : targetIdx;
            if (anchorIdx < 0) anchorIdx = targetIdx;

            var startIdx = Math.min(anchorIdx, targetIdx);
            var endIdx = Math.max(anchorIdx, targetIdx);
            if (!rangeOpts.additive) {
                batchSelectedMap = Object.create(null);
            }
            for (var i = startIdx; i <= endIdx; i++) {
                batchSelectedMap[current.cues[i].cueKey] = true;
            }
            if (!selectionAnchorKey) {
                selectionAnchorKey = current.cues[anchorIdx].cueKey;
            }
            var selectedKeys = getSelectedCueKeys();
            return {
                ok: true,
                selectedCueKeys: selectedKeys,
                selectedCount: selectedKeys.length,
                rangeStartIndex: startIdx,
                rangeEndIndex: endIdx
            };
        }

        function selectAllCues() {
            batchSelectedMap = Object.create(null);
            for (var i = 0; i < current.cues.length; i++) {
                batchSelectedMap[current.cues[i].cueKey] = true;
            }
            if (current.cues.length > 0 && !selectionAnchorKey) {
                selectionAnchorKey = current.selectedCueKey || current.cues[0].cueKey;
            }
            var selectedKeys = getSelectedCueKeys();
            return { ok: true, selectedCueKeys: selectedKeys, selectedCount: selectedKeys.length };
        }

        function clearCueSelection() {
            batchSelectedMap = Object.create(null);
            selectionAnchorKey = current.selectedCueKey || null;
            if (current.scope === 'batch') {
                current.scope = 'track';
            }
            return { ok: true, selectedCueKeys: [], selectedCount: 0 };
        }

        function setCueSelection(cueKeys) {
            if (!Array.isArray(cueKeys)) {
                return { ok: false, error: 'Danh sách câu chọn không hợp lệ.' };
            }
            var nextMap = Object.create(null);
            for (var i = 0; i < cueKeys.length; i++) {
                var ck = cueKeys[i];
                if (typeof ck === 'string' && findCueIndexByKey(current.cues, ck) >= 0) {
                    nextMap[ck] = true;
                }
            }
            batchSelectedMap = nextMap;
            var selectedKeys = getSelectedCueKeys();
            if (selectedKeys.length === 0 && current.scope === 'batch') {
                current.scope = 'track';
            }
            return { ok: true, selectedCueKeys: selectedKeys, selectedCount: selectedKeys.length };
        }

        function setScope(nextScope) {
            if (nextScope === 'batch' && getSelectedCueKeys().length > 0) {
                current.scope = 'batch';
            } else if (nextScope === 'cue' && current.cues.length > 0) {
                current.scope = 'cue';
            } else {
                current.scope = 'track';
            }
            return current.scope;
        }

        function validateTargetCueKeys(cueKeys, cuesArray) {
            if (!Array.isArray(cueKeys) || cueKeys.length === 0) {
                return { valid: false, error: 'Cần chọn ít nhất một câu phụ đề để định dạng hàng loạt.' };
            }
            var indexMap = Object.create(null);
            for (var i = 0; i < cuesArray.length; i++) {
                indexMap[cuesArray[i].cueKey] = true;
            }
            var seen = Object.create(null);
            var clean = [];
            for (var k = 0; k < cueKeys.length; k++) {
                var key = cueKeys[k];
                if (typeof key !== 'string' || !indexMap[key]) {
                    return { valid: false, error: 'Danh sách chọn chứa câu phụ đề không còn tồn tại (' + String(key) + ').' };
                }
                if (!seen[key]) {
                    seen[key] = true;
                    clean.push(key);
                }
            }
            return { valid: true, keys: clean };
        }

        function ensurePairedBackgroundFields(styleBucket, trackStyle) {
            if (!styleBucket || typeof styleBucket !== 'object') return;
            var fallback = trackStyle || Core.createDefaultStyle();
            var hasBgColor = styleBucket.backgroundColor !== undefined;
            var hasBgOpacity = styleBucket.backgroundOpacity !== undefined;
            if (hasBgColor && !hasBgOpacity) {
                styleBucket.backgroundOpacity = fallback.backgroundOpacity;
            } else if (hasBgOpacity && !hasBgColor) {
                styleBucket.backgroundColor = fallback.backgroundColor;
            }
        }

        function normalizeSupportedLineAlign(rawAlign) {
            if (typeof rawAlign !== 'string') return null;
            var norm = rawAlign.trim().toLowerCase();
            if (norm === 'start' || norm === 'center' || norm === 'end') return norm;
            return null;
        }

        function normalizeSupportedPositionAlign(rawAlign) {
            if (typeof rawAlign !== 'string') return null;
            var norm = rawAlign.trim().toLowerCase();
            if (norm === 'line-left' || norm === 'center' || norm === 'line-right') return norm;
            return null;
        }

        function clampPlacementNumber(val, min, max, fallback) {
            var n = Number(val);
            if (!Number.isFinite(n)) return fallback;
            if (n < min) n = min;
            if (n > max) n = max;
            return normalizePlacementDecimal(n);
        }

        /**
         * Delegates to ScreenWebVttFormatterCore.resolveEffectiveCuePlacement so EditingCore,
         * Admin Studio, and ScreenSubtitleLayerRenderer share one authoritative placement contract.
         */
        function resolveEffectiveCuePlacement(cue, trackPlacement, cuePlacementOverride) {
            return Core.resolveEffectiveCuePlacement(cue, trackPlacement, cuePlacementOverride);
        }

        function normalizeBaseStyle(rawBase) {
            var def = Core.createDefaultStyle();
            var merged = Object.assign({}, def, rawBase ? clonePlain(rawBase) : {});
            merged.lineHeight = (merged.lineHeight !== undefined) ? merged.lineHeight : null;
            merged.authorLock = Boolean(merged.authorLock);
            return merged;
        }

        function getEffectiveCueStyle(cueKey) {
            var baseStyle = normalizeBaseStyle(current.formattingState.trackStyle);
            if (!cueKey) return baseStyle;
            var ov = (current.formattingState.cueOverridesByKey && current.formattingState.cueOverridesByKey[cueKey]) || null;
            var merged = (ov && ov.style) ? Object.assign({}, baseStyle, clonePlain(ov.style)) : baseStyle;
            merged.lineHeight = (merged.lineHeight !== undefined) ? merged.lineHeight : null;
            merged.authorLock = Boolean(merged.authorLock);
            return merged;
        }

        function getEffectiveCuePlacement(cueKey) {
            var basePlacement = current.formattingState.trackPlacement || Core.createDefaultPlacement();
            if (!cueKey) return clonePlain(basePlacement);
            var idx = findCueIndexByKey(current.cues, cueKey);
            var cue = idx >= 0 ? current.cues[idx] : null;
            var ov = (current.formattingState.cueOverridesByKey && current.formattingState.cueOverridesByKey[cueKey]) || null;
            return resolveEffectiveCuePlacement(cue, basePlacement, ov ? ov.placement : null).placement;
        }

        function getEffectiveCueEffect(cueKey) {
            if (!cueKey) {
                return Core.resolveEffectiveCueEffect(current.formattingState, null, -1);
            }
            var idx = findCueIndexByKey(current.cues, cueKey);
            var cue = idx >= 0 ? current.cues[idx] : null;
            return Core.resolveEffectiveCueEffect(current.formattingState, cue, idx);
        }

        /**
         * Computes truthful per-attribute effective formatting summary across a collection of cue keys.
         * Never normalizes or fabricates shared values when selected cues differ.
         */
        function computeSelectionFormattingSummary(targetCueKeys) {
            var keys = Array.isArray(targetCueKeys) ? targetCueKeys : getSelectedCueKeys();
            var baseStyle = normalizeBaseStyle(current.formattingState.trackStyle);
            var basePlacement = current.formattingState.trackPlacement || Core.createDefaultPlacement();
            var baseEffect = Core.resolveEffectiveCueEffect(current.formattingState, null, -1);
            var overrides = current.formattingState.cueOverridesByKey || {};
            var styleKeys = ['fontFamilyId', 'fontSizePercent', 'lineHeight', 'bold', 'italic', 'underline', 'color', 'backgroundColor', 'backgroundOpacity', 'shadowMode', 'authorLock'];
            var placementKeys = ['preset', 'line', 'lineAlign', 'position', 'positionAlign', 'align', 'size'];
            var effectKeys = ['mode', 'fadeInMs', 'fadeOutMs'];

            var validCues = [];
            for (var k = 0; k < keys.length; k++) {
                var foundIdx = findCueIndexByKey(current.cues, keys[k]);
                if (foundIdx >= 0) {
                    validCues.push(current.cues[foundIdx]);
                }
            }

            var styleSummary = {};
            var placementSummary = {};
            var effectSummary = {};
            var uniformStyle = {};
            var uniformPlacement = {};
            var uniformEffect = {};
            var mixedFields = [];
            var hasAnyFormattingOverride = false;
            var hasAnyEffectOverride = false;

            if (validCues.length === 0) {
                for (var s0 = 0; s0 < styleKeys.length; s0++) {
                    styleSummary[styleKeys[s0]] = { mixed: false, value: baseStyle[styleKeys[s0]] };
                    uniformStyle[styleKeys[s0]] = baseStyle[styleKeys[s0]];
                }
                for (var p0 = 0; p0 < placementKeys.length; p0++) {
                    placementSummary[placementKeys[p0]] = { mixed: false, value: basePlacement[placementKeys[p0]] };
                    uniformPlacement[placementKeys[p0]] = basePlacement[placementKeys[p0]];
                }
                for (var e0 = 0; e0 < effectKeys.length; e0++) {
                    var ef0 = effectKeys[e0];
                    effectSummary[ef0] = { mixed: false, value: baseEffect[ef0] };
                    if (ef0 !== 'mode') uniformEffect[ef0] = baseEffect[ef0];
                }
                return {
                    count: 0,
                    style: styleSummary,
                    placement: placementSummary,
                    effect: effectSummary,
                    uniformStyle: uniformStyle,
                    uniformPlacement: uniformPlacement,
                    uniformEffect: uniformEffect,
                    hasAnyMixed: false,
                    mixedFields: mixedFields,
                    hasAnyFormattingOverride: false,
                    hasAnyEffectOverride: false
                };
            }

            var effStyles = new Array(validCues.length);
            var effPlacements = new Array(validCues.length);
            var cmpPlacements = new Array(validCues.length);
            var effEffects = new Array(validCues.length);
            for (var i = 0; i < validCues.length; i++) {
                var cueItem = validCues[i];
                var ov = overrides[cueItem.cueKey] || null;
                var hasOvEffect = Boolean(ov && ov.effect && Object.keys(ov.effect).length > 0);
                if (hasOvEffect) {
                    hasAnyEffectOverride = true;
                }
                if (ov && ((ov.style && Object.keys(ov.style).length > 0) || (ov.placement && Object.keys(ov.placement).length > 0) || hasOvEffect)) {
                    hasAnyFormattingOverride = true;
                }
                effStyles[i] = (ov && ov.style) ? Object.assign({}, baseStyle, ov.style) : baseStyle;
                var resolvedP = resolveEffectiveCuePlacement(cueItem, basePlacement, ov ? ov.placement : null);
                effPlacements[i] = resolvedP.placement;
                cmpPlacements[i] = resolvedP.compare;
                effEffects[i] = Core.resolveEffectiveCueEffect(current.formattingState, cueItem, i);
            }

            for (var si = 0; si < styleKeys.length; si++) {
                var sf = styleKeys[si];
                var firstVal = effStyles[0][sf];
                var isMixed = false;
                for (var j = 1; j < effStyles.length; j++) {
                    if (effStyles[j][sf] !== firstVal) {
                        isMixed = true;
                        break;
                    }
                }
                styleSummary[sf] = isMixed ? { mixed: true, value: undefined } : { mixed: false, value: firstVal };
                if (isMixed) {
                    mixedFields.push('style.' + sf);
                } else {
                    uniformStyle[sf] = firstVal;
                }
            }

            for (var pi = 0; pi < placementKeys.length; pi++) {
                var pf = placementKeys[pi];
                var firstCmpVal = cmpPlacements[0][pf];
                var firstEffVal = effPlacements[0][pf];
                var isPMixed = false;
                for (var j2 = 1; j2 < cmpPlacements.length; j2++) {
                    if (cmpPlacements[j2][pf] !== firstCmpVal) {
                        isPMixed = true;
                        break;
                    }
                }
                placementSummary[pf] = isPMixed ? { mixed: true, value: undefined } : { mixed: false, value: firstEffVal };
                if (isPMixed) {
                    mixedFields.push('placement.' + pf);
                } else {
                    uniformPlacement[pf] = firstEffVal;
                }
            }

            for (var ei = 0; ei < effectKeys.length; ei++) {
                var ef = effectKeys[ei];
                var firstEVal = effEffects[0][ef];
                var isEMixed = false;
                for (var j3 = 1; j3 < effEffects.length; j3++) {
                    if (effEffects[j3][ef] !== firstEVal) {
                        isEMixed = true;
                        break;
                    }
                }
                effectSummary[ef] = isEMixed ? { mixed: true, value: undefined } : { mixed: false, value: firstEVal };
                if (isEMixed) {
                    mixedFields.push('effect.' + ef);
                } else if (ef !== 'mode') {
                    uniformEffect[ef] = firstEVal;
                }
            }

            return {
                count: validCues.length,
                style: styleSummary,
                placement: placementSummary,
                effect: effectSummary,
                uniformStyle: uniformStyle,
                uniformPlacement: uniformPlacement,
                uniformEffect: uniformEffect,
                hasAnyMixed: mixedFields.length > 0,
                mixedFields: mixedFields,
                hasAnyFormattingOverride: hasAnyFormattingOverride,
                hasAnyEffectOverride: hasAnyEffectOverride
            };
        }

        function batchUpdateStyleFields(cueKeys, partialStyle, updateOpts) {
            updateOpts = updateOpts || {};
            var keyCheck = validateTargetCueKeys(cueKeys, current.cues);
            if (!keyCheck.valid) return { ok: false, error: keyCheck.error };

            var styleCheck = validateStyleFields(partialStyle, true);
            if (!styleCheck.valid) return { ok: false, error: styleCheck.error };
            var fields = Object.keys(styleCheck.value);
            if (fields.length === 0) {
                return { ok: false, error: 'Chưa có thuộc tính kiểu chữ nào được chỉ định để áp dụng.' };
            }

            var gestureName = updateOpts.gestureKey || ('batch-style:' + fields.join(','));
            var runner = updateOpts.transient
                ? function (fn) { return applyTransientMutation(gestureName, fn); }
                : function (fn) { return applyCommittedMutation('batch-style:' + fields.join(','), fn); };

            return runner(function (draft) {
                var innerCheck = validateTargetCueKeys(keyCheck.keys, draft.cues);
                if (!innerCheck.valid) return { ok: false, error: innerCheck.error };
                var changedCount = 0;
                for (var i = 0; i < innerCheck.keys.length; i++) {
                    var ck = innerCheck.keys[i];
                    var existingOv = draft.formattingState.cueOverridesByKey[ck];
                    var bucket = cloneOverrideBucket(existingOv);
                    if (!bucket.style) bucket.style = {};
                    var cueChanged = false;
                    for (var f = 0; f < fields.length; f++) {
                        var field = fields[f];
                        var nextVal = styleCheck.value[field];
                        if (bucket.style[field] !== nextVal) {
                            bucket.style[field] = nextVal;
                            cueChanged = true;
                        }
                    }
                    ensurePairedBackgroundFields(bucket.style, draft.formattingState.trackStyle);
                    if (cueChanged) {
                        draft.formattingState.cueOverridesByKey[ck] = bucket;
                        changedCount++;
                    }
                }
                if (changedCount === 0) return { changed: false, affectedCount: 0 };
                return { affectedCount: changedCount, targetCount: innerCheck.keys.length };
            });
        }

        function batchUpdatePlacement(cueKeys, partialOrMutator, updateOpts) {
            updateOpts = updateOpts || {};
            var keyCheck = validateTargetCueKeys(cueKeys, current.cues);
            if (!keyCheck.valid) return { ok: false, error: keyCheck.error };

            var isMutator = typeof partialOrMutator === 'function';
            var validatedPartial = null;
            if (!isMutator) {
                var pCheck = validatePlacementFields(partialOrMutator, true);
                if (!pCheck.valid) return { ok: false, error: pCheck.error };
                if (Object.keys(pCheck.value).length === 0) {
                    return { ok: false, error: 'Chưa có thuộc tính vị trí nào được chỉ định để áp dụng.' };
                }
                validatedPartial = pCheck.value;
            }

            var gestureName = updateOpts.gestureKey || 'batch-placement';
            var runner = updateOpts.transient
                ? function (fn) { return applyTransientMutation(gestureName, fn); }
                : function (fn) { return applyCommittedMutation('batch-placement', fn); };

            return runner(function (draft) {
                var innerCheck = validateTargetCueKeys(keyCheck.keys, draft.cues);
                if (!innerCheck.valid) return { ok: false, error: innerCheck.error };

                var changedCount = 0;
                for (var i = 0; i < innerCheck.keys.length; i++) {
                    var ck = innerCheck.keys[i];
                    var existingOv = draft.formattingState.cueOverridesByKey[ck];
                    var bucket = cloneOverrideBucket(existingOv);
                    var prevPlacement = bucket.placement ? clonePlain(bucket.placement) : {};
                    if (!bucket.placement) bucket.placement = {};

                    if (isMutator) {
                        partialOrMutator(bucket.placement, draft, ck);
                        var mutCheck = validatePlacementFields(bucket.placement, true);
                        if (!mutCheck.valid) {
                            return { ok: false, error: mutCheck.error };
                        }
                        bucket.placement = mutCheck.value;
                    } else {
                        var pKeys = Object.keys(validatedPartial);
                        for (var pk = 0; pk < pKeys.length; pk++) {
                            bucket.placement[pKeys[pk]] = validatedPartial[pKeys[pk]];
                        }
                    }

                    if (JSON.stringify(prevPlacement) !== JSON.stringify(bucket.placement)) {
                        draft.formattingState.cueOverridesByKey[ck] = bucket;
                        changedCount++;
                    }
                }
                if (changedCount === 0) return { changed: false, affectedCount: 0 };
                return { affectedCount: changedCount, targetCount: innerCheck.keys.length };
            });
        }

        /**
         * Atomically copies a snapshot of style/placement attributes from a preset into all
         * target cues in ONE Undo transaction. Never overwrites dialogue or manual line breaks,
         * and never retains a live reference to the preset.
         */
        function batchApplyStylePreset(cueKeys, presetSnapshot) {
            var keyCheck = validateTargetCueKeys(cueKeys, current.cues);
            if (!keyCheck.valid) return { ok: false, error: keyCheck.error };
            if (!isPlainObject(presetSnapshot)) {
                return { ok: false, error: 'Dữ liệu mẫu định dạng không hợp lệ.' };
            }

            var cleanStyle = null;
            var cleanPlacement = null;
            var cleanEffect = null;
            if (presetSnapshot.style !== undefined && presetSnapshot.style !== null) {
                var sCheck = validateStyleFields(presetSnapshot.style, true);
                if (!sCheck.valid) return { ok: false, error: sCheck.error };
                if (Object.keys(sCheck.value).length > 0) cleanStyle = sCheck.value;
            }
            if (presetSnapshot.placement !== undefined && presetSnapshot.placement !== null) {
                var pCheck = validatePlacementFields(presetSnapshot.placement, true);
                if (!pCheck.valid) return { ok: false, error: pCheck.error };
                if (Object.keys(pCheck.value).length > 0) cleanPlacement = pCheck.value;
            }
            if (presetSnapshot.effect !== undefined && presetSnapshot.effect !== null) {
                var eCheck = validateEffectFields(presetSnapshot.effect, true);
                if (!eCheck.valid) return { ok: false, error: eCheck.error };
                if (Object.keys(eCheck.value).length > 0) cleanEffect = eCheck.value;
            }
            if (!cleanStyle && !cleanPlacement && !cleanEffect) {
                return { ok: false, error: 'Mẫu định dạng không chứa thuộc tính kiểu chữ, vị trí hoặc hiệu ứng hợp lệ.' };
            }

            return applyCommittedMutation('batch-apply-preset', function (draft) {
                var innerCheck = validateTargetCueKeys(keyCheck.keys, draft.cues);
                if (!innerCheck.valid) return { ok: false, error: innerCheck.error };
                var changedCount = 0;

                for (var i = 0; i < innerCheck.keys.length; i++) {
                    var ck = innerCheck.keys[i];
                    var prevBucket = draft.formattingState.cueOverridesByKey[ck] || null;
                    var nextBucket = cloneOverrideBucket(prevBucket);
                    if (cleanStyle) {
                        nextBucket.style = Object.assign({}, nextBucket.style || {}, clonePlain(cleanStyle));
                        ensurePairedBackgroundFields(nextBucket.style, draft.formattingState.trackStyle);
                    }
                    if (cleanPlacement) {
                        nextBucket.placement = Object.assign({}, nextBucket.placement || {}, clonePlain(cleanPlacement));
                    }
                    if (cleanEffect) {
                        nextBucket.effect = Object.assign({}, nextBucket.effect || {}, clonePlain(cleanEffect));
                    }
                    if (JSON.stringify(prevBucket || {}) !== JSON.stringify(nextBucket)) {
                        draft.formattingState.cueOverridesByKey[ck] = nextBucket;
                        changedCount++;
                    }
                }
                if (changedCount === 0) return { changed: false, affectedCount: 0 };
                return { affectedCount: changedCount, targetCount: innerCheck.keys.length };
            });
        }

        /**
         * Atomically clears style, placement, and effect overrides on selected cues in ONE Undo transaction
         * while strictly preserving manual line breaks (`lines`), dialogue, and timestamps.
         */
        function applyTrackStylePreset(presetSnapshot) {
            if (!isPlainObject(presetSnapshot)) {
                return { ok: false, error: 'Dữ liệu mẫu định dạng không hợp lệ.' };
            }
            var cleanStyle = null;
            var cleanPlacement = null;
            var cleanEffect = null;
            if (presetSnapshot.style !== undefined && presetSnapshot.style !== null) {
                var sCheck = validateStyleFields(presetSnapshot.style, true);
                if (!sCheck.valid) return { ok: false, error: sCheck.error };
                if (Object.keys(sCheck.value).length > 0) cleanStyle = sCheck.value;
            }
            if (presetSnapshot.placement !== undefined && presetSnapshot.placement !== null) {
                var pCheck = validatePlacementFields(presetSnapshot.placement, true);
                if (!pCheck.valid) return { ok: false, error: pCheck.error };
                if (Object.keys(pCheck.value).length > 0) cleanPlacement = pCheck.value;
            }
            if (presetSnapshot.effect !== undefined && presetSnapshot.effect !== null) {
                var eCheck = validateEffectFields(presetSnapshot.effect, true);
                if (!eCheck.valid) return { ok: false, error: eCheck.error };
                if (Object.keys(eCheck.value).length > 0) cleanEffect = eCheck.value;
            }
            if (!cleanStyle && !cleanPlacement && !cleanEffect) {
                return { ok: false, error: 'Mẫu định dạng không chứa thuộc tính kiểu chữ, vị trí hoặc hiệu ứng hợp lệ.' };
            }
            return applyCommittedMutation('apply-user-preset-track', function (draft) {
                if (cleanStyle || cleanPlacement) {
                    draft.formattingState.presetId = 'custom';
                }
                if (cleanStyle) {
                    var onlyLockChange = Object.keys(cleanStyle).length === 1 && hasOwn(cleanStyle, 'authorLock');
                    if (!onlyLockChange) {
                        draft.formattingState.trackStyleActive = true;
                    }
                    draft.formattingState.trackStyle = Object.assign({}, normalizeBaseStyle(draft.formattingState.trackStyle), clonePlain(cleanStyle));
                }
                if (cleanPlacement) {
                    draft.formattingState.trackPlacement = Object.assign({}, draft.formattingState.trackPlacement, clonePlain(cleanPlacement));
                }
                if (cleanEffect) {
                    draft.formattingState.trackEffect = Object.assign({}, Core.createDefaultEffect(), draft.formattingState.trackEffect || {}, clonePlain(cleanEffect));
                }
                draft.scope = 'track';
                return { scope: 'track' };
            });
        }

        function batchResetFormatting(cueKeys) {
            var keyCheck = validateTargetCueKeys(cueKeys, current.cues);
            if (!keyCheck.valid) return { ok: false, error: keyCheck.error };

            return applyCommittedMutation('batch-reset-formatting', function (draft) {
                var innerCheck = validateTargetCueKeys(keyCheck.keys, draft.cues);
                if (!innerCheck.valid) return { ok: false, error: innerCheck.error };
                var changedCount = 0;

                for (var i = 0; i < innerCheck.keys.length; i++) {
                    var ck = innerCheck.keys[i];
                    var existingOv = draft.formattingState.cueOverridesByKey[ck];
                    if (!existingOv || (!existingOv.style && !existingOv.placement && !existingOv.effect)) {
                        continue;
                    }
                    var nextBucket = cloneOverrideBucket(existingOv);
                    delete nextBucket.style;
                    delete nextBucket.placement;
                    delete nextBucket.effect;
                    if (isOverrideBucketEmpty(nextBucket)) {
                        delete draft.formattingState.cueOverridesByKey[ck];
                    } else {
                        draft.formattingState.cueOverridesByKey[ck] = nextBucket;
                    }
                    changedCount++;
                }
                if (changedCount === 0) return { changed: false, affectedCount: 0 };
                return { affectedCount: changedCount, targetCount: innerCheck.keys.length };
            });
        }

        function updateEffectFields(scope, cueKey, partialEffect, updateOpts) {
            updateOpts = updateOpts || {};
            if (scope === 'cue') {
                if (!cueKey || findCueIndexByKey(current.cues, cueKey) < 0) {
                    return { ok: false, error: 'Không tìm thấy câu phụ đề mục tiêu để cập nhật hiệu ứng.' };
                }
            } else if (scope !== 'track') {
                return { ok: false, error: 'Phạm vi cập nhật hiệu ứng không hợp lệ.' };
            }
            var effCheck = validateEffectFields(partialEffect, true);
            if (!effCheck.valid) {
                return { ok: false, error: effCheck.error };
            }
            var fields = Object.keys(effCheck.value);
            if (fields.length === 0) {
                return { ok: false, error: 'Chưa có thuộc tính hiệu ứng nào được chỉ định.' };
            }
            var gestureName = updateOpts.gestureKey || ('effect:' + scope + ':' + (cueKey || 'track') + ':' + fields.join(','));
            var runner = updateOpts.transient
                ? function (fn) { return applyTransientMutation(gestureName, fn); }
                : function (fn) { return applyCommittedMutation('update-effect:' + fields.join(','), fn); };

            return runner(function (draft) {
                if (scope === 'cue') {
                    if (!cueKey || findCueIndexByKey(draft.cues, cueKey) < 0) {
                        return { ok: false, error: 'Không tìm thấy câu phụ đề mục tiêu để cập nhật hiệu ứng.' };
                    }
                    var bucket = cloneOverrideBucket(draft.formattingState.cueOverridesByKey[cueKey]);
                    if (!bucket.effect) bucket.effect = {};
                    var cueChanged = false;
                    for (var i = 0; i < fields.length; i++) {
                        var f = fields[i];
                        if (bucket.effect[f] !== effCheck.value[f]) {
                            bucket.effect[f] = effCheck.value[f];
                            cueChanged = true;
                        }
                    }
                    if (!cueChanged) {
                        return { changed: false, scope: scope };
                    }
                    draft.formattingState.cueOverridesByKey[cueKey] = bucket;
                    return { fields: fields, scope: scope };
                }

                var trackEff = Object.assign({}, Core.createDefaultEffect(), draft.formattingState.trackEffect || {});
                var trackChanged = false;
                for (var t = 0; t < fields.length; t++) {
                    var tf = fields[t];
                    if (trackEff[tf] !== effCheck.value[tf]) {
                        trackEff[tf] = effCheck.value[tf];
                        trackChanged = true;
                    }
                }
                if (!trackChanged) {
                    return { changed: false, scope: scope };
                }
                draft.formattingState.trackEffect = trackEff;
                return { fields: fields, scope: scope };
            });
        }

        function batchUpdateEffectFields(cueKeys, partialEffect, updateOpts) {
            updateOpts = updateOpts || {};
            var keyCheck = validateTargetCueKeys(cueKeys, current.cues);
            if (!keyCheck.valid) return { ok: false, error: keyCheck.error };

            var effCheck = validateEffectFields(partialEffect, true);
            if (!effCheck.valid) return { ok: false, error: effCheck.error };
            var fields = Object.keys(effCheck.value);
            if (fields.length === 0) {
                return { ok: false, error: 'Chưa có thuộc tính hiệu ứng nào được chỉ định để áp dụng.' };
            }

            var gestureName = updateOpts.gestureKey || ('batch-effect:' + fields.join(','));
            var runner = updateOpts.transient
                ? function (fn) { return applyTransientMutation(gestureName, fn); }
                : function (fn) { return applyCommittedMutation('batch-effect:' + fields.join(','), fn); };

            return runner(function (draft) {
                var innerCheck = validateTargetCueKeys(keyCheck.keys, draft.cues);
                if (!innerCheck.valid) return { ok: false, error: innerCheck.error };
                var changedCount = 0;
                for (var i = 0; i < innerCheck.keys.length; i++) {
                    var ck = innerCheck.keys[i];
                    var existingOv = draft.formattingState.cueOverridesByKey[ck];
                    var bucket = cloneOverrideBucket(existingOv);
                    if (!bucket.effect) bucket.effect = {};
                    var cueChanged = false;
                    for (var f = 0; f < fields.length; f++) {
                        var field = fields[f];
                        if (bucket.effect[field] !== effCheck.value[field]) {
                            bucket.effect[field] = effCheck.value[field];
                            cueChanged = true;
                        }
                    }
                    if (cueChanged) {
                        draft.formattingState.cueOverridesByKey[ck] = bucket;
                        changedCount++;
                    }
                }
                if (changedCount === 0) return { changed: false, affectedCount: 0 };
                return { affectedCount: changedCount, targetCount: innerCheck.keys.length };
            });
        }

        function resetEffectOverride(scope, cueKeyOrKeys) {
            if (scope === 'track') {
                return applyCommittedMutation('reset-track-effect', function (draft) {
                    var prev = Object.assign({}, Core.createDefaultEffect(), draft.formattingState.trackEffect || {});
                    if (prev.fadeInMs === 0 && prev.fadeOutMs === 0) {
                        return { changed: false, scope: 'track' };
                    }
                    draft.formattingState.trackEffect = Core.createDefaultEffect();
                    return { scope: 'track' };
                });
            }
            if (scope === 'cue') {
                var targetKey = (typeof cueKeyOrKeys === 'string' && cueKeyOrKeys) ? cueKeyOrKeys : current.selectedCueKey;
                if (!targetKey || findCueIndexByKey(current.cues, targetKey) < 0) {
                    return { ok: false, error: 'Không tìm thấy câu phụ đề mục tiêu để xóa ghi đè hiệu ứng.' };
                }
                return applyCommittedMutation('reset-cue-effect', function (draft) {
                    var existingOv = draft.formattingState.cueOverridesByKey[targetKey];
                    if (!existingOv || !existingOv.effect) {
                        return { changed: false, scope: 'cue' };
                    }
                    var nextBucket = cloneOverrideBucket(existingOv);
                    delete nextBucket.effect;
                    if (isOverrideBucketEmpty(nextBucket)) {
                        delete draft.formattingState.cueOverridesByKey[targetKey];
                    } else {
                        draft.formattingState.cueOverridesByKey[targetKey] = nextBucket;
                    }
                    return { scope: 'cue', cueKey: targetKey };
                });
            }
            if (scope === 'batch') {
                var keys = Array.isArray(cueKeyOrKeys) ? cueKeyOrKeys : getSelectedCueKeys();
                var keyCheck = validateTargetCueKeys(keys, current.cues);
                if (!keyCheck.valid) return { ok: false, error: keyCheck.error };
                return applyCommittedMutation('batch-reset-effect', function (draft) {
                    var innerCheck = validateTargetCueKeys(keyCheck.keys, draft.cues);
                    if (!innerCheck.valid) return { ok: false, error: innerCheck.error };
                    var changedCount = 0;
                    for (var i = 0; i < innerCheck.keys.length; i++) {
                        var ck = innerCheck.keys[i];
                        var existingOv = draft.formattingState.cueOverridesByKey[ck];
                        if (!existingOv || !existingOv.effect) continue;
                        var nextBucket = cloneOverrideBucket(existingOv);
                        delete nextBucket.effect;
                        if (isOverrideBucketEmpty(nextBucket)) {
                            delete draft.formattingState.cueOverridesByKey[ck];
                        } else {
                            draft.formattingState.cueOverridesByKey[ck] = nextBucket;
                        }
                        changedCount++;
                    }
                    if (changedCount === 0) return { changed: false, affectedCount: 0 };
                    return { affectedCount: changedCount, targetCount: innerCheck.keys.length, scope: 'batch' };
                });
            }
            return { ok: false, error: 'Phạm vi đặt lại hiệu ứng không hợp lệ.' };
        }

        function buildNewCue(startMs, endMs, textLines, cueId) {
            var startText = formatTimestampMs(startMs);
            var endText = formatTimestampMs(endMs);
            return {
                cueKey: mintCueKey(),
                index: -1,
                id: (cueId !== undefined && cueId !== null && String(cueId).trim() !== '') ? String(cueId).trim() : null,
                startText: startText,
                endText: endText,
                startMs: startMs,
                endMs: endMs,
                originalSettingsRaw: '',
                settingsMap: {},
                rawPayloadLines: textLines.slice(),
                originalPlainLines: textLines.slice(),
                managedClassIndex: null
            };
        }

        function addCueBefore(targetCueKey, addOpts) {
            addOpts = addOpts || {};
            var textCheck = validateCueTextEdit(addOpts.text !== undefined ? addOpts.text : DEFAULT_NEW_CUE_TEXT);
            if (!textCheck.valid) return { ok: false, error: textCheck.error };

            return applyCommittedMutation('add-cue-before', function (draft) {
                var targetIdx = targetCueKey ? findCueIndexByKey(draft.cues, targetCueKey) : -1;
                if (targetIdx < 0 && draft.cues.length > 0) {
                    targetIdx = draft.selectedCueKey ? findCueIndexByKey(draft.cues, draft.selectedCueKey) : 0;
                    if (targetIdx < 0) targetIdx = 0;
                }

                var range;
                if (addOpts.startMs !== undefined || addOpts.endMs !== undefined) {
                    range = validateTimestampRange(addOpts.startMs, addOpts.endMs);
                    if (!range.valid) return { ok: false, error: range.error, field: range.field };
                } else {
                    var defaults = computeDefaultTimingBefore(draft.cues, targetIdx >= 0 ? targetIdx : 0);
                    range = validateTimestampRange(defaults.startMs, defaults.endMs);
                    if (!range.valid) return { ok: false, error: range.error, field: range.field };
                }

                var newCue = buildNewCue(range.startMs, range.endMs, textCheck.lines, addOpts.id);
                var insertIdx = targetIdx >= 0 ? targetIdx : 0;
                draft.cues.splice(insertIdx, 0, newCue);
                draft.blocks = insertCueBlockAtCueIndex(draft.blocks, draft.cues, insertIdx, newCue.cueKey);

                var reordered = repositionCueDeterministically(draft.cues, draft.blocks, newCue.cueKey);
                draft.cues = reordered.cues;
                draft.blocks = reordered.blocks;
                draft.selectedCueKey = newCue.cueKey;

                return { cueKey: newCue.cueKey, cue: newCue };
            });
        }

        function addCueAfter(targetCueKey, addOpts) {
            addOpts = addOpts || {};
            var textCheck = validateCueTextEdit(addOpts.text !== undefined ? addOpts.text : DEFAULT_NEW_CUE_TEXT);
            if (!textCheck.valid) return { ok: false, error: textCheck.error };

            return applyCommittedMutation('add-cue-after', function (draft) {
                var targetIdx = targetCueKey ? findCueIndexByKey(draft.cues, targetCueKey) : -1;
                if (targetIdx < 0 && draft.cues.length > 0) {
                    targetIdx = draft.selectedCueKey ? findCueIndexByKey(draft.cues, draft.selectedCueKey) : draft.cues.length - 1;
                    if (targetIdx < 0) targetIdx = draft.cues.length - 1;
                }

                var range;
                if (addOpts.startMs !== undefined || addOpts.endMs !== undefined) {
                    range = validateTimestampRange(addOpts.startMs, addOpts.endMs);
                    if (!range.valid) return { ok: false, error: range.error, field: range.field };
                } else {
                    var defaults = computeDefaultTimingAfter(draft.cues, targetIdx >= 0 ? targetIdx : 0);
                    range = validateTimestampRange(defaults.startMs, defaults.endMs);
                    if (!range.valid) return { ok: false, error: range.error, field: range.field };
                }

                var newCue = buildNewCue(range.startMs, range.endMs, textCheck.lines, addOpts.id);
                var insertIdx = targetIdx >= 0 ? targetIdx + 1 : 0;
                draft.cues.splice(insertIdx, 0, newCue);
                draft.blocks = insertCueBlockAtCueIndex(draft.blocks, draft.cues, insertIdx, newCue.cueKey);

                var reordered = repositionCueDeterministically(draft.cues, draft.blocks, newCue.cueKey);
                draft.cues = reordered.cues;
                draft.blocks = reordered.blocks;
                draft.selectedCueKey = newCue.cueKey;

                return { cueKey: newCue.cueKey, cue: newCue };
            });
        }

        function addCueAtTime(timeSeconds, addOpts) {
            addOpts = addOpts || {};
            var safeSeconds = (typeof timeSeconds === 'number' && Number.isFinite(timeSeconds) && timeSeconds >= 0)
                ? timeSeconds
                : 0;
            var startMs = Math.round(safeSeconds * 1000);
            var durationMs = (typeof addOpts.durationMs === 'number' && Number.isFinite(addOpts.durationMs) && addOpts.durationMs >= 1)
                ? Math.round(addOpts.durationMs)
                : DEFAULT_NEW_CUE_DURATION_MS;
            var endMs = startMs + durationMs;

            var range = validateTimestampRange(startMs, endMs);
            if (!range.valid) return { ok: false, error: range.error, field: range.field };

            var textCheck = validateCueTextEdit(addOpts.text !== undefined ? addOpts.text : DEFAULT_NEW_CUE_TEXT);
            if (!textCheck.valid) return { ok: false, error: textCheck.error };

            return applyCommittedMutation('add-cue-at-time', function (draft) {
                var newCue = buildNewCue(range.startMs, range.endMs, textCheck.lines, addOpts.id);
                // Deterministic chronological insertion: after all cues with startMs <= newCue.startMs
                var insertIdx = 0;
                while (insertIdx < draft.cues.length && draft.cues[insertIdx].startMs <= newCue.startMs) {
                    insertIdx++;
                }
                draft.cues.splice(insertIdx, 0, newCue);
                draft.blocks = insertCueBlockAtCueIndex(draft.blocks, draft.cues, insertIdx, newCue.cueKey);
                draft.selectedCueKey = newCue.cueKey;

                return { cueKey: newCue.cueKey, cue: newCue };
            });
        }

        function editCueText(cueKey, rawText, editOpts) {
            editOpts = editOpts || {};
            var idx0 = findCueIndexByKey(current.cues, cueKey);
            if (idx0 < 0) {
                return { ok: false, error: 'Không tìm thấy câu phụ đề cần chỉnh sửa.' };
            }
            var existingCue = current.cues[idx0];

            if (editOpts.lineBreakOnly) {
                var lbCheck = Core.validateManualLineBreakEdit(existingCue.originalPlainLines, rawText);
                if (!lbCheck.valid) {
                    return { ok: false, error: lbCheck.error };
                }
                return applyCommittedMutation('edit-line-break', function (draft) {
                    var idx = findCueIndexByKey(draft.cues, cueKey);
                    if (idx < 0) return { ok: false, error: 'Không tìm thấy câu phụ đề.' };
                    var cue = draft.cues[idx];
                    var existingOv = draft.formattingState.cueOverridesByKey[cueKey];
                    var curDisplayed = (existingOv && Array.isArray(existingOv.lines)) ? existingOv.lines : cue.originalPlainLines;
                    if (curDisplayed.join('\n') === lbCheck.lines.join('\n')) {
                        return { changed: false };
                    }
                    var nextBucket = cloneOverrideBucket(existingOv);
                    if (lbCheck.lines.join('\n') === cue.originalPlainLines.join('\n')) {
                        delete nextBucket.lines;
                    } else {
                        nextBucket.lines = lbCheck.lines;
                    }
                    if (isOverrideBucketEmpty(nextBucket)) {
                        delete draft.formattingState.cueOverridesByKey[cueKey];
                    } else {
                        draft.formattingState.cueOverridesByKey[cueKey] = nextBucket;
                    }
                    draft.selectedCueKey = cueKey;
                    return { cueKey: cueKey, mode: 'line-break' };
                });
            }

            var textCheck = validateCueTextEdit(rawText);
            if (!textCheck.valid) {
                return { ok: false, error: textCheck.error };
            }

            return applyCommittedMutation('edit-cue-text', function (draft) {
                var idx = findCueIndexByKey(draft.cues, cueKey);
                if (idx < 0) return { ok: false, error: 'Không tìm thấy câu phụ đề.' };
                var cue = draft.cues[idx];
                var existingOv = draft.formattingState.cueOverridesByKey[cueKey];
                var curDisplayed = (existingOv && Array.isArray(existingOv.lines)) ? existingOv.lines : cue.originalPlainLines;
                if (curDisplayed.join('\n') === textCheck.lines.join('\n')) {
                    return { changed: false };
                }

                // Check whether dialogue words are identical (line-break-only edit -> keep reversible!)
                var origWords = Core.stripStyleTagsForDialogueComparison(cue.originalPlainLines.join('\n'));
                var nextWords = Core.stripStyleTagsForDialogueComparison(textCheck.lines.join('\n'));
                if (origWords === nextWords) {
                    var nextBucket = cloneOverrideBucket(existingOv);
                    if (textCheck.lines.join('\n') === cue.originalPlainLines.join('\n')) {
                        delete nextBucket.lines;
                    } else {
                        nextBucket.lines = textCheck.lines;
                    }
                    if (isOverrideBucketEmpty(nextBucket)) {
                        delete draft.formattingState.cueOverridesByKey[cueKey];
                    } else {
                        draft.formattingState.cueOverridesByKey[cueKey] = nextBucket;
                    }
                    draft.selectedCueKey = cueKey;
                    return { cueKey: cueKey, mode: 'line-break' };
                }

                // Dialogue words changed -> update cue's authoritative dialogue lines,
                // clear stale line-break override, preserve style & placement overrides!
                var updatedCue = cloneCueObject(cue);
                updatedCue.originalPlainLines = textCheck.lines.slice();
                updatedCue.rawPayloadLines = textCheck.lines.slice();
                draft.cues[idx] = updatedCue;

                if (existingOv && existingOv.lines) {
                    var preservedBucket = cloneOverrideBucket(existingOv);
                    delete preservedBucket.lines;
                    if (isOverrideBucketEmpty(preservedBucket)) {
                        delete draft.formattingState.cueOverridesByKey[cueKey];
                    } else {
                        draft.formattingState.cueOverridesByKey[cueKey] = preservedBucket;
                    }
                }
                draft.selectedCueKey = cueKey;
                return { cueKey: cueKey, mode: 'dialogue' };
            });
        }

        function editCueTiming(cueKey, startInput, endInput) {
            var idx0 = findCueIndexByKey(current.cues, cueKey);
            if (idx0 < 0) {
                return { ok: false, error: 'Không tìm thấy câu phụ đề cần chỉnh mốc thời gian.' };
            }
            var range = validateTimestampRange(startInput, endInput);
            if (!range.valid) {
                return { ok: false, field: range.field, error: range.error };
            }

            return applyCommittedMutation('edit-cue-timing', function (draft) {
                var idx = findCueIndexByKey(draft.cues, cueKey);
                if (idx < 0) return { ok: false, error: 'Không tìm thấy câu phụ đề.' };
                var cue = draft.cues[idx];
                if (cue.startMs === range.startMs && cue.endMs === range.endMs) {
                    return { changed: false };
                }
                var updatedCue = cloneCueObject(cue);
                updatedCue.startMs = range.startMs;
                updatedCue.endMs = range.endMs;
                updatedCue.startText = range.startText;
                updatedCue.endText = range.endText;
                draft.cues[idx] = updatedCue;

                var reordered = repositionCueDeterministically(draft.cues, draft.blocks, cueKey);
                draft.cues = reordered.cues;
                draft.blocks = reordered.blocks;
                draft.selectedCueKey = cueKey;
                return { cueKey: cueKey, reordered: reordered.moved };
            });
        }

        function nudgeCueTiming(cueKey, edge, deltaMs) {
            var idx = findCueIndexByKey(current.cues, cueKey);
            if (idx < 0) return { ok: false, error: 'Không tìm thấy câu phụ đề.' };
            if (typeof deltaMs !== 'number' || !Number.isFinite(deltaMs)) {
                return { ok: false, error: 'Giá trị dịch thời gian không hợp lệ.' };
            }
            var cue = current.cues[idx];
            var nextStart = edge === 'start' ? cue.startMs + Math.round(deltaMs) : cue.startMs;
            var nextEnd = edge === 'end' ? cue.endMs + Math.round(deltaMs) : cue.endMs;
            return editCueTiming(cueKey, nextStart, nextEnd);
        }

        function setCueEdgeFromPlayhead(cueKey, edge, timeSeconds) {
            var idx = findCueIndexByKey(current.cues, cueKey);
            if (idx < 0) return { ok: false, error: 'Không tìm thấy câu phụ đề.' };
            if (typeof timeSeconds !== 'number' || !Number.isFinite(timeSeconds) || timeSeconds < 0) {
                return { ok: false, error: 'Thời điểm hiện tại của video không hợp lệ.' };
            }
            var playheadMs = Math.round(timeSeconds * 1000);
            var cue = current.cues[idx];
            var nextStart = edge === 'start' ? playheadMs : cue.startMs;
            var nextEnd = edge === 'end' ? playheadMs : cue.endMs;
            return editCueTiming(cueKey, nextStart, nextEnd);
        }

        function deleteCue(cueKey) {
            var idx0 = findCueIndexByKey(current.cues, cueKey);
            if (idx0 < 0) {
                return { ok: false, error: 'Không tìm thấy câu phụ đề cần xóa.' };
            }

            return applyCommittedMutation('delete-cue', function (draft) {
                var idx = findCueIndexByKey(draft.cues, cueKey);
                if (idx < 0) return { ok: false, error: 'Không tìm thấy câu phụ đề cần xóa.' };
                var removedCue = draft.cues[idx];
                draft.cues.splice(idx, 1);
                draft.blocks = removeCueBlockByKey(draft.blocks, cueKey);
                delete draft.formattingState.cueOverridesByKey[cueKey];

                if (draft.cues.length === 0) {
                    draft.selectedCueKey = null;
                    draft.scope = 'track';
                } else {
                    var nextIdx = Math.min(idx, draft.cues.length - 1);
                    draft.selectedCueKey = draft.cues[nextIdx].cueKey;
                }
                return { deletedCueKey: cueKey, deletedCue: removedCue, remainingCount: draft.cues.length };
            });
        }

        function applyPreset(presetId) {
            return applyCommittedMutation('apply-preset', function (draft) {
                var applied = Core.applyPresetToState({
                    presetId: draft.formattingState.presetId,
                    trackStyleActive: draft.formattingState.trackStyleActive,
                    trackStyle: draft.formattingState.trackStyle,
                    trackPlacement: draft.formattingState.trackPlacement,
                    cueOverrides: {}
                }, presetId);
                draft.formattingState.presetId = applied.presetId;
                draft.formattingState.trackStyleActive = applied.trackStyleActive;
                draft.formattingState.trackStyle = applied.trackStyle;
                draft.formattingState.trackPlacement = applied.trackPlacement;
                draft.scope = 'track';
                return { presetId: applied.presetId };
            });
        }

        function updateStyleFields(scope, cueKey, partialStyle, updateOpts) {
            updateOpts = updateOpts || {};
            if (scope === 'cue') {
                if (!cueKey || findCueIndexByKey(current.cues, cueKey) < 0) {
                    return { ok: false, error: 'Không tìm thấy câu phụ đề mục tiêu để cập nhật kiểu chữ.' };
                }
            } else if (scope !== 'track') {
                return { ok: false, error: 'Phạm vi cập nhật kiểu chữ không hợp lệ.' };
            }
            var styleCheck = validateStyleFields(partialStyle, true);
            if (!styleCheck.valid) {
                return { ok: false, error: styleCheck.error };
            }
            var fields = Object.keys(styleCheck.value);
            if (fields.length === 0) {
                return { ok: false, error: 'Chưa có thuộc tính kiểu chữ nào được chỉ định để cập nhật.' };
            }
            var gestureName = updateOpts.gestureKey || ('style:' + scope + ':' + (cueKey || 'track') + ':' + fields.join(','));
            var runner = updateOpts.transient
                ? function (fn) { return applyTransientMutation(gestureName, fn); }
                : function (fn) { return applyCommittedMutation('update-style:' + fields.join(','), fn); };

            return runner(function (draft) {
                if (scope === 'cue') {
                    if (!cueKey || findCueIndexByKey(draft.cues, cueKey) < 0) {
                        return { ok: false, error: 'Không tìm thấy câu phụ đề mục tiêu để cập nhật kiểu chữ.' };
                    }
                    var bucket = cloneOverrideBucket(draft.formattingState.cueOverridesByKey[cueKey]);
                    if (!bucket.style) bucket.style = {};
                    var cueChanged = false;
                    for (var i = 0; i < fields.length; i++) {
                        var f = fields[i];
                        if (bucket.style[f] !== styleCheck.value[f]) {
                            bucket.style[f] = styleCheck.value[f];
                            cueChanged = true;
                        }
                    }
                    if (!cueChanged) {
                        return { changed: false };
                    }
                    ensurePairedBackgroundFields(bucket.style, draft.formattingState.trackStyle);
                    draft.formattingState.cueOverridesByKey[cueKey] = bucket;
                    return { fields: fields, scope: scope };
                }

                var trackStyle = normalizeBaseStyle(draft.formattingState.trackStyle);
                var onlyAuthorLock = fields.length === 1 && fields[0] === 'authorLock';
                var trackChanged = false;
                for (var t = 0; t < fields.length; t++) {
                    var tf = fields[t];
                    if (trackStyle[tf] !== styleCheck.value[tf]) {
                        trackStyle[tf] = styleCheck.value[tf];
                        trackChanged = true;
                    }
                }
                if (!onlyAuthorLock && !draft.formattingState.trackStyleActive) {
                    trackChanged = true;
                }
                if (!trackChanged) {
                    return { changed: false };
                }
                draft.formattingState.trackStyle = trackStyle;
                if (!onlyAuthorLock) {
                    draft.formattingState.presetId = 'custom';
                    draft.formattingState.trackStyleActive = true;
                }
                return { fields: fields, scope: scope };
            });
        }

        function updateStyleField(scope, cueKey, field, value, updateOpts) {
            var patch = {};
            patch[field] = value;
            return updateStyleFields(scope, cueKey, patch, updateOpts);
        }

        /**
         * Explicit font selection action: when selecting a newly introduced artistic/decorative font,
         * enables authorLock=true for the affected target in ONE atomic Undo/Redo transaction.
         * Selecting a standard font leaves existing lock state independent/untouched.
         */
        function selectFontFamily(scope, cueKeyOrKeys, fontFamilyId, selectOpts) {
            selectOpts = selectOpts || {};
            if (!isKnownFontFamilyId(fontFamilyId)) {
                return { ok: false, error: 'Phông chữ được chọn không nằm trong danh sách được hỗ trợ.' };
            }
            var shouldAutoLock = selectOpts.autoLockArtistic !== false
                && Core
                && typeof Core.isArtisticFontId === 'function'
                && Core.isArtisticFontId(fontFamilyId);
            var patch = shouldAutoLock
                ? { fontFamilyId: fontFamilyId, authorLock: true }
                : { fontFamilyId: fontFamilyId };

            if (scope === 'batch') {
                var keys = Array.isArray(cueKeyOrKeys) ? cueKeyOrKeys : getSelectedCueKeys();
                return batchUpdateStyleFields(keys, patch, { gestureKey: 'select-font:' + fontFamilyId });
            }
            var targetKey = scope === 'cue'
                ? ((typeof cueKeyOrKeys === 'string' && cueKeyOrKeys) ? cueKeyOrKeys : current.selectedCueKey)
                : null;
            return updateStyleFields(scope, targetKey, patch, { gestureKey: 'select-font:' + fontFamilyId });
        }

        function updatePlacement(scope, cueKey, mutatorFn, updateOpts) {
            updateOpts = updateOpts || {};
            if (scope === 'cue') {
                if (!cueKey || findCueIndexByKey(current.cues, cueKey) < 0) {
                    return {
                        ok: false,
                        error: 'Không tìm thấy câu phụ đề mục tiêu để cập nhật vị trí.'
                    };
                }
            } else if (scope !== 'track') {
                return {
                    ok: false,
                    error: 'Phạm vi cập nhật vị trí phụ đề không hợp lệ.'
                };
            }
            var gestureName = updateOpts.gestureKey || ('placement:' + scope + ':' + (cueKey || 'track'));
            var runner = updateOpts.transient
                ? function (fn) { return applyTransientMutation(gestureName, fn); }
                : function (fn) { return applyCommittedMutation('update-placement', fn); };

            return runner(function (draft) {
                if (scope === 'cue') {
                    if (!cueKey || findCueIndexByKey(draft.cues, cueKey) < 0) {
                        return {
                            ok: false,
                            error: 'Không tìm thấy câu phụ đề mục tiêu để cập nhật vị trí.'
                        };
                    }
                    var existingOv = draft.formattingState.cueOverridesByKey[cueKey];
                    var bucket = cloneOverrideBucket(existingOv);
                    var prevPlacement = bucket.placement ? clonePlain(bucket.placement) : {};
                    if (!bucket.placement) bucket.placement = {};
                    mutatorFn(bucket.placement, draft, cueKey);
                    var cueCheck = validatePlacementFields(bucket.placement, true);
                    if (!cueCheck.valid) {
                        return { ok: false, error: cueCheck.error };
                    }
                    bucket.placement = cueCheck.value;
                    if (JSON.stringify(prevPlacement) === JSON.stringify(bucket.placement)) {
                        return { changed: false, scope: scope };
                    }
                    draft.formattingState.cueOverridesByKey[cueKey] = bucket;
                } else {
                    var prevTrackP = clonePlain(draft.formattingState.trackPlacement);
                    var nextTrackP = clonePlain(draft.formattingState.trackPlacement);
                    mutatorFn(nextTrackP, draft, null);
                    var trackCheck = validatePlacementFields(nextTrackP, false);
                    if (!trackCheck.valid) {
                        return { ok: false, error: trackCheck.error };
                    }
                    if (JSON.stringify(prevTrackP) === JSON.stringify(trackCheck.value)) {
                        return { changed: false, scope: scope };
                    }
                    draft.formattingState.presetId = 'custom';
                    draft.formattingState.trackPlacement = trackCheck.value;
                }
                return { scope: scope };
            });
        }

        function applyQuickAnchorPreset(scope, cueKeyOrKeys, anchorId) {
            var presets = (Core && Core.QUICK_ANCHOR_PRESETS) || {};
            var anchor = (typeof anchorId === 'string' && Object.prototype.hasOwnProperty.call(presets, anchorId))
                ? presets[anchorId]
                : null;
            if (!anchor) {
                return { ok: false, error: 'Điểm neo vị trí nhanh không hợp lệ.' };
            }
            var patch = {
                preset: 'custom',
                line: anchor.line,
                lineAlign: anchor.lineAlign,
                position: anchor.position,
                positionAlign: anchor.positionAlign,
                align: anchor.align
            };
            if (scope === 'batch') {
                var keys = Array.isArray(cueKeyOrKeys) ? cueKeyOrKeys : getSelectedCueKeys();
                return batchUpdatePlacement(keys, patch, { gestureKey: 'quick-anchor:' + anchorId });
            }
            if (scope === 'cue') {
                var targetKey = (typeof cueKeyOrKeys === 'string' && cueKeyOrKeys) ? cueKeyOrKeys : current.selectedCueKey;
                if (!targetKey || findCueIndexByKey(current.cues, targetKey) < 0) {
                    return { ok: false, error: 'Chưa có câu phụ đề đang chọn để áp dụng điểm neo nhanh.' };
                }
                return updatePlacement('cue', targetKey, function (p) {
                    p.preset = patch.preset;
                    p.line = patch.line;
                    p.lineAlign = patch.lineAlign;
                    p.position = patch.position;
                    p.positionAlign = patch.positionAlign;
                    p.align = patch.align;
                });
            }
            return updatePlacement('track', null, function (p) {
                p.preset = patch.preset;
                p.line = patch.line;
                p.lineAlign = patch.lineAlign;
                p.position = patch.position;
                p.positionAlign = patch.positionAlign;
                p.align = patch.align;
            });
        }

        function applySoftWrap(cueKey, maxCharsPerLine) {
            return applyCommittedMutation('soft-wrap', function (draft) {
                var idx = findCueIndexByKey(draft.cues, cueKey);
                if (idx < 0) return { ok: false, error: 'Không tìm thấy câu phụ đề.' };
                var cue = draft.cues[idx];
                var wrapped = Core.applyReversibleSoftWrap(cue.originalPlainLines, maxCharsPerLine || 42);
                var existingOv = draft.formattingState.cueOverridesByKey[cueKey];
                var curDisplayed = (existingOv && Array.isArray(existingOv.lines)) ? existingOv.lines : cue.originalPlainLines;
                if (curDisplayed.join('\n') === wrapped.join('\n')) {
                    return { changed: false, lines: wrapped };
                }
                var bucket = cloneOverrideBucket(existingOv);
                bucket.lines = wrapped;
                draft.formattingState.cueOverridesByKey[cueKey] = bucket;
                draft.selectedCueKey = cueKey;
                return { cueKey: cueKey, lines: wrapped };
            });
        }

        function resetCueLineBreaks(cueKey) {
            return applyCommittedMutation('reset-line-breaks', function (draft) {
                var idx = findCueIndexByKey(draft.cues, cueKey);
                if (idx < 0) return { ok: false, error: 'Không tìm thấy câu phụ đề.' };
                var existingOv = draft.formattingState.cueOverridesByKey[cueKey];
                if (!existingOv || !existingOv.lines) {
                    return { changed: false };
                }
                var bucket = cloneOverrideBucket(existingOv);
                delete bucket.lines;
                if (isOverrideBucketEmpty(bucket)) {
                    delete draft.formattingState.cueOverridesByKey[cueKey];
                } else {
                    draft.formattingState.cueOverridesByKey[cueKey] = bucket;
                }
                draft.selectedCueKey = cueKey;
                return { cueKey: cueKey };
            });
        }

        function clearCueOverride(cueKey) {
            return applyCommittedMutation('clear-cue-override', function (draft) {
                if (!draft.formattingState.cueOverridesByKey[cueKey]) {
                    return { changed: false };
                }
                delete draft.formattingState.cueOverridesByKey[cueKey];
                return { cueKey: cueKey };
            });
        }

        function resetFormattingDefaults() {
            return applyCommittedMutation('reset-formatting-defaults', function (draft) {
                var def = Core.createDefaultFormattingState();
                draft.formattingState = {
                    presetId: def.presetId,
                    trackStyleActive: def.trackStyleActive,
                    trackStyle: def.trackStyle,
                    trackPlacement: def.trackPlacement,
                    trackEffect: def.trackEffect || Core.createDefaultEffect(),
                    cueOverridesByKey: {}
                };
                draft.scope = 'track';
                return {};
            });
        }

        function restoreOriginalSource() {
            var res = applyCommittedMutation('restore-original-source', function (draft) {
                draft.cues = initialCues.slice();
                draft.blocks = cloneBlocksArray(initialBlocks);
                draft.formattingState = cloneFormattingStateForSnapshot(initialFormattingState);
                draft.selectedCueKey = initialSelectedKey;
                draft.scope = 'track';
                return {};
            });
            if (res && res.ok && res.changed && cleanRevisionIds[restoreBaselineRevision]) {
                cleanRevisionIds[current.revisionId] = true;
            }
            return res;
        }

        /**
         * Generic transaction API designed for H5/H6/H7 batch formatting and drag positioning:
         * executes arbitrary validated draft edits as ONE logical history entry.
         */
        function commitCustomTransaction(label, mutatorFn) {
            return applyCommittedMutation(label || 'custom-transaction', mutatorFn);
        }

        function undo() {
            commitPendingGesture();
            if (undoStack.length === 0) {
                return { ok: false, changed: false };
            }
            var prev = undoStack.pop();
            redoStack.push(snapshotForHistory(current));
            current = {
                revisionId: prev.revisionId,
                cues: prev.cues.slice(),
                blocks: cloneBlocksArray(prev.blocks),
                formattingState: cloneFormattingStateForSnapshot(prev.formattingState),
                selectedCueKey: prev.selectedCueKey,
                scope: prev.scope
            };
            ensureSelectedCoherent(current);
            return { ok: true, changed: true, state: getState() };
        }

        function redo() {
            if (redoStack.length === 0) {
                return { ok: false, changed: false };
            }
            var next = redoStack.pop();
            undoStack.push(snapshotForHistory(current));
            if (undoStack.length > maxHistory) {
                undoStack.splice(0, undoStack.length - maxHistory);
            }
            current = {
                revisionId: next.revisionId,
                cues: next.cues.slice(),
                blocks: cloneBlocksArray(next.blocks),
                formattingState: cloneFormattingStateForSnapshot(next.formattingState),
                selectedCueKey: next.selectedCueKey,
                scope: next.scope
            };
            ensureSelectedCoherent(current);
            return { ok: true, changed: true, state: getState() };
        }

        function serialize() {
            commitPendingGesture();
            var intendedDoc = getIntendedDoc();
            return Core.serializeWebVtt(intendedDoc, current.formattingState);
        }

        function markSaved() {
            commitPendingGesture();
            cleanRevisionIds = {};
            cleanRevisionIds[current.revisionId] = true;
            restoreBaselineRevision = current.revisionId;
            initialCues = current.cues.slice();
            initialBlocks = cloneBlocksArray(current.blocks);
            initialFormattingState = cloneFormattingStateForSnapshot(current.formattingState);
            initialSelectedKey = current.selectedCueKey;
        }

        /**
         * Side-effect-free snapshot capture for local autosave (H5).
         * Does NOT commit pending formatting gestures, does NOT touch Undo/Redo stacks,
         * and does NOT mutate editing state or revision counters.
         */
        function captureSnapshot() {
            // Multi-selection is transient across reloads; persist H5 schema-v1 compatible scope ('track' | 'cue')
            var snapshotScope = (current.scope === 'cue' && current.cues.length > 0) ? 'cue' : 'track';
            var canonicalBlocks = [];
            for (var bi = 0; bi < current.blocks.length; bi++) {
                var b = current.blocks[bi];
                if (b && b.kind === 'NOTE' && b.managed && b.managedEffects) {
                    continue;
                }
                canonicalBlocks.push(b);
            }
            return clonePlain({
                version: SNAPSHOT_SCHEMA_VERSION,
                headerLine: sourceDoc.headerLine,
                headerMetaLines: sourceDoc.headerMetaLines,
                cues: current.cues,
                blocks: canonicalBlocks,
                formattingState: current.formattingState,
                selectedCueKey: current.selectedCueKey,
                scope: snapshotScope,
                nextCueKeySeq: nextCueKeySeq
            });
        }

        function exportSnapshot() {
            commitPendingGesture();
            return captureSnapshot();
        }

        /**
         * Validates and restores a previously captured snapshot without redefining the
         * immutable server source baseline (`sourceDoc`, `initialCues`, `initialBlocks`,
         * `initialFormattingState`). Rejects invalid/corrupted snapshots without altering
         * the active document.
         */
        function restoreFromSnapshot(rawSnapshot, restoreOpts) {
            restoreOpts = restoreOpts || {};
            if (sourceDoc.hasUnsupportedConstructs) {
                return {
                    ok: false,
                    error: 'Tệp gốc chứa thẻ WebVTT nâng cao không được hỗ trợ khôi phục biên tập.'
                };
            }
            var checked = validateStudioSnapshot(rawSnapshot);
            if (!checked.valid) {
                return { ok: false, error: checked.error };
            }
            var snap = checked.snapshot;
            var resetHistory = restoreOpts.resetHistory !== false;
            var markDirty = restoreOpts.markDirty !== false;

            if (resetHistory) {
                undoStack.length = 0;
                redoStack.length = 0;
                activeGesture = null;
            } else {
                commitPendingGesture();
                pushUndoSnapshot(snapshotForHistory(current));
            }

            nextCueKeySeq = Math.max(nextCueKeySeq, snap.nextCueKeySeq);
            revisionSeq++;
            var nextCues = snap.cues.map(function (c, idx) {
                return cloneCueObject(c, idx);
            });
            var nextBlocks = cloneBlocksArray(snap.blocks);
            var nextFormatting = cloneFormattingStateForSnapshot(snap.formattingState);

            current = {
                revisionId: revisionSeq,
                cues: nextCues,
                blocks: nextBlocks,
                formattingState: nextFormatting,
                selectedCueKey: snap.selectedCueKey,
                scope: snap.scope
            };
            batchSelectedMap = Object.create(null);
            selectionAnchorKey = snap.selectedCueKey || null;
            ensureSelectedCoherent(current);

            if (!markDirty) {
                cleanRevisionIds[current.revisionId] = true;
            } else {
                delete cleanRevisionIds[current.revisionId];
            }

            return { ok: true, changed: true, state: getState() };
        }

        return {
            getState: getState,
            getIntendedDoc: getIntendedDoc,
            getOverlaps: getOverlaps,
            selectCueByKey: selectCueByKey,
            selectCueByIndex: selectCueByIndex,
            toggleCueSelection: toggleCueSelection,
            selectCueRange: selectCueRange,
            selectAllCues: selectAllCues,
            clearCueSelection: clearCueSelection,
            setCueSelection: setCueSelection,
            setScope: setScope,
            getEffectiveCueStyle: getEffectiveCueStyle,
            getEffectiveCuePlacement: getEffectiveCuePlacement,
            getEffectiveCueEffect: getEffectiveCueEffect,
            computeSelectionFormattingSummary: computeSelectionFormattingSummary,
            addCueBefore: addCueBefore,
            addCueAfter: addCueAfter,
            addCueAtTime: addCueAtTime,
            editCueText: editCueText,
            editCueTiming: editCueTiming,
            nudgeCueTiming: nudgeCueTiming,
            setCueEdgeFromPlayhead: setCueEdgeFromPlayhead,
            deleteCue: deleteCue,
            applyPreset: applyPreset,
            updateStyleField: updateStyleField,
            updateStyleFields: updateStyleFields,
            selectFontFamily: selectFontFamily,
            updatePlacement: updatePlacement,
            applyQuickAnchorPreset: applyQuickAnchorPreset,
            updateEffectFields: updateEffectFields,
            batchUpdateStyleFields: batchUpdateStyleFields,
            batchUpdatePlacement: batchUpdatePlacement,
            batchUpdateEffectFields: batchUpdateEffectFields,
            resetEffectOverride: resetEffectOverride,
            batchApplyStylePreset: batchApplyStylePreset,
            applyTrackStylePreset: applyTrackStylePreset,
            batchResetFormatting: batchResetFormatting,
            commitPendingGesture: commitPendingGesture,
            applySoftWrap: applySoftWrap,
            resetCueLineBreaks: resetCueLineBreaks,
            clearCueOverride: clearCueOverride,
            resetFormattingDefaults: resetFormattingDefaults,
            restoreOriginalSource: restoreOriginalSource,
            commitCustomTransaction: commitCustomTransaction,
            undo: undo,
            redo: redo,
            serialize: serialize,
            markSaved: markSaved,
            captureSnapshot: captureSnapshot,
            exportSnapshot: exportSnapshot,
            restoreFromSnapshot: restoreFromSnapshot
        };
    }

    return {
        DEFAULT_NEW_CUE_DURATION_MS: DEFAULT_NEW_CUE_DURATION_MS,
        DEFAULT_NEW_CUE_TEXT: DEFAULT_NEW_CUE_TEXT,
        DEFAULT_MAX_HISTORY: DEFAULT_MAX_HISTORY,
        CUE_LIST_WINDOW_SIZE: CUE_LIST_WINDOW_SIZE,
        SNAPSHOT_SCHEMA_VERSION: SNAPSHOT_SCHEMA_VERSION,
        MAX_SNAPSHOT_CUES: MAX_SNAPSHOT_CUES,
        MAX_SNAPSHOT_BLOCKS: MAX_SNAPSHOT_BLOCKS,
        formatTimestampMs: formatTimestampMs,
        parseEditableTimestamp: parseEditableTimestamp,
        validateTimestampRange: validateTimestampRange,
        validateCueTextEdit: validateCueTextEdit,
        validateStyleFields: validateStyleFields,
        validatePlacementFields: validatePlacementFields,
        validateEffectFields: validateEffectFields,
        validateStudioSnapshot: validateStudioSnapshot,
        detectCueOverlaps: detectCueOverlaps,
        findActiveCuesAtTime: findActiveCuesAtTime,
        isNativeTextEditingElement: isNativeTextEditingElement,
        classifyHistoryShortcut: classifyHistoryShortcut,
        classifyStudioShortcut: classifyStudioShortcut,
        createStudioDocumentController: createStudioDocumentController
    };
}));
