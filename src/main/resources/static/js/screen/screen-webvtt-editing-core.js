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
            cueOverridesByKey: overridesCopy
        };
    }

    function cloneOverrideBucket(bucket) {
        if (!bucket) return {};
        var out = {};
        if (bucket.style) out.style = clonePlain(bucket.style);
        if (bucket.placement) out.placement = clonePlain(bucket.placement);
        if (Array.isArray(bucket.lines)) out.lines = bucket.lines.slice();
        return out;
    }

    function isOverrideBucketEmpty(bucket) {
        if (!bucket) return true;
        var hasStyle = !!(bucket.style && Object.keys(bucket.style).length > 0);
        var hasPlacement = !!(bucket.placement && Object.keys(bucket.placement).length > 0);
        var hasLines = !!(Array.isArray(bucket.lines) && bucket.lines.length > 0);
        return !hasStyle && !hasPlacement && !hasLines;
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
        var initialBlocks = (sourceDoc.blocks || []).map(function (blk) {
            if (blk.kind === 'CUE') {
                var resolved = initialCues[blk.cueIndex];
                return { kind: 'CUE', cueKey: blk.cueKey || (resolved ? resolved.cueKey : null) };
            }
            return {
                kind: blk.kind,
                lines: Array.isArray(blk.lines) ? blk.lines.slice() : [],
                managed: !!blk.managed
            };
        });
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
                return;
            }
            if (!stateObj.selectedCueKey || findCueIndexByKey(stateObj.cues, stateObj.selectedCueKey) < 0) {
                stateObj.selectedCueKey = stateObj.cues[0].cueKey;
            }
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
                rawText: sourceDoc.rawText
            };
        }

        function getState() {
            var selectedIdx = current.selectedCueKey ? findCueIndexByKey(current.cues, current.selectedCueKey) : -1;
            var selectedCue = selectedIdx >= 0 ? current.cues[selectedIdx] : null;
            var dirty = !cleanRevisionIds[current.revisionId];
            return {
                revisionId: current.revisionId,
                cues: current.cues,
                cueCount: current.cues.length,
                blocks: current.blocks,
                formattingState: current.formattingState,
                selectedCueKey: selectedCue ? selectedCue.cueKey : null,
                selectedCueIndex: selectedIdx,
                selectedCue: selectedCue,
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
            return true;
        }

        function selectCueByIndex(idx) {
            if (!Number.isInteger(idx) || idx < 0 || idx >= current.cues.length) return false;
            current.selectedCueKey = current.cues[idx].cueKey;
            return true;
        }

        function setScope(nextScope) {
            if (nextScope === 'cue' && current.cues.length > 0) {
                current.scope = 'cue';
            } else {
                current.scope = 'track';
            }
            return current.scope;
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

        function updateStyleField(scope, cueKey, field, value, updateOpts) {
            updateOpts = updateOpts || {};
            var runner = updateOpts.transient
                ? function (fn) { return applyTransientMutation('style:' + scope + ':' + (cueKey || 'track') + ':' + field, fn); }
                : function (fn) { return applyCommittedMutation('update-style:' + field, fn); };

            return runner(function (draft) {
                if (scope === 'cue' && cueKey && findCueIndexByKey(draft.cues, cueKey) >= 0) {
                    var bucket = cloneOverrideBucket(draft.formattingState.cueOverridesByKey[cueKey]);
                    if (!bucket.style) bucket.style = {};
                    if (bucket.style[field] === value) {
                        return { changed: false };
                    }
                    bucket.style[field] = value;
                    if (field === 'backgroundOpacity' && bucket.style.backgroundColor === undefined) {
                        bucket.style.backgroundColor = draft.formattingState.trackStyle.backgroundColor;
                    } else if (field === 'backgroundColor' && bucket.style.backgroundOpacity === undefined) {
                        bucket.style.backgroundOpacity = draft.formattingState.trackStyle.backgroundOpacity;
                    }
                    draft.formattingState.cueOverridesByKey[cueKey] = bucket;
                } else {
                    if (draft.formattingState.trackStyleActive && draft.formattingState.trackStyle[field] === value) {
                        return { changed: false };
                    }
                    draft.formattingState.presetId = 'custom';
                    draft.formattingState.trackStyleActive = true;
                    draft.formattingState.trackStyle[field] = value;
                }
                return { field: field, scope: scope };
            });
        }

        function updatePlacement(scope, cueKey, mutatorFn, updateOpts) {
            updateOpts = updateOpts || {};
            var gestureName = updateOpts.gestureKey || ('placement:' + scope + ':' + (cueKey || 'track'));
            var runner = updateOpts.transient
                ? function (fn) { return applyTransientMutation(gestureName, fn); }
                : function (fn) { return applyCommittedMutation('update-placement', fn); };

            return runner(function (draft) {
                if (scope === 'cue' && cueKey && findCueIndexByKey(draft.cues, cueKey) >= 0) {
                    var bucket = cloneOverrideBucket(draft.formattingState.cueOverridesByKey[cueKey]);
                    if (!bucket.placement) bucket.placement = {};
                    mutatorFn(bucket.placement, draft);
                    draft.formattingState.cueOverridesByKey[cueKey] = bucket;
                } else {
                    draft.formattingState.presetId = 'custom';
                    mutatorFn(draft.formattingState.trackPlacement, draft);
                }
                return { scope: scope };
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

        function exportSnapshot() {
            commitPendingGesture();
            return clonePlain({
                version: 1,
                headerLine: sourceDoc.headerLine,
                headerMetaLines: sourceDoc.headerMetaLines,
                cues: current.cues,
                blocks: current.blocks,
                formattingState: current.formattingState,
                selectedCueKey: current.selectedCueKey,
                scope: current.scope,
                nextCueKeySeq: nextCueKeySeq
            });
        }

        return {
            getState: getState,
            getIntendedDoc: getIntendedDoc,
            getOverlaps: getOverlaps,
            selectCueByKey: selectCueByKey,
            selectCueByIndex: selectCueByIndex,
            setScope: setScope,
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
            updatePlacement: updatePlacement,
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
            exportSnapshot: exportSnapshot
        };
    }

    return {
        DEFAULT_NEW_CUE_DURATION_MS: DEFAULT_NEW_CUE_DURATION_MS,
        DEFAULT_NEW_CUE_TEXT: DEFAULT_NEW_CUE_TEXT,
        DEFAULT_MAX_HISTORY: DEFAULT_MAX_HISTORY,
        CUE_LIST_WINDOW_SIZE: CUE_LIST_WINDOW_SIZE,
        formatTimestampMs: formatTimestampMs,
        parseEditableTimestamp: parseEditableTimestamp,
        validateTimestampRange: validateTimestampRange,
        validateCueTextEdit: validateCueTextEdit,
        detectCueOverlaps: detectCueOverlaps,
        isNativeTextEditingElement: isNativeTextEditingElement,
        classifyHistoryShortcut: classifyHistoryShortcut,
        createStudioDocumentController: createStudioDocumentController
    };
}));
