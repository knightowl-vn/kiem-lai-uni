/**
 * Lightweight browser-based WebVTT Presentation Formatter Core (MS08-HI-CLOSURE-AND-WEBVTT-FORMATTER01).
 *
 * Strictly handles presentation formatting (typography, color, backdrop, outline/shadow,
 * placement, manual/soft line breaks, track-wide & per-cue overrides, 4 built-in presets)
 * while guaranteeing 100% preservation of cue timestamps, cue count, cue order, cue IDs,
 * and dialogue words.
 *
 * Hard non-goals enforced by design:
 * - No timestamp editing, cue create/delete/split/merge, or dialogue rewriting.
 * - Zero external dependencies, zero network calls, UMD-compatible for browser & Node.js tests.
 */
(function (root, factory) {
    if (typeof module === 'object' && module.exports) {
        module.exports = factory();
    } else {
        root.ScreenWebVttFormatterCore = factory();
    }
}(typeof globalThis !== 'undefined' ? globalThis : (typeof window !== 'undefined' ? window : this), function () {
    'use strict';

    var MAX_WEBVTT_BYTES = 2 * 1024 * 1024; // 2 MiB
    var MANAGED_STYLE_MARKER = '/* kiemlai-vtt-formatter-v1 */';

    var FONT_STACKS = [
        {
            id: 'system-sans',
            label: 'Mặc định hệ thống (Việt/Hoa)',
            css: '"Be Vietnam Pro", "Segoe UI", "Noto Sans", Arial, sans-serif'
        },
        {
            id: 'vietnamese-clean',
            label: 'Không chân tiếng Việt rõ nét',
            css: '"Noto Sans", "Segoe UI", Roboto, "Helvetica Neue", Arial, sans-serif'
        },
        {
            id: 'cjk-blend',
            label: 'Việt – Hoa song ngữ (Noto / YaHei)',
            css: '"Noto Sans", "PingFang SC", "Microsoft YaHei", "Segoe UI", sans-serif'
        },
        {
            id: 'serif-cinema',
            label: 'Có chân điện ảnh (Serif)',
            css: '"Noto Serif", Georgia, "Times New Roman", serif'
        },
        {
            id: 'monospace-sub',
            label: 'Đều khoảng cách (Monospace)',
            css: '"JetBrains Mono", Consolas, "Courier New", monospace'
        }
    ];

    var SHADOW_MODES = {
        none: {
            id: 'none',
            label: 'Không viền / bóng',
            css: 'none'
        },
        soft: {
            id: 'soft',
            label: 'Bóng đổ nhẹ',
            css: '0 2px 6px rgba(0, 0, 0, 0.85)'
        },
        outline: {
            id: 'outline',
            label: 'Viền đen rõ nét',
            css: '-1px -1px 0 #000000, 1px -1px 0 #000000, -1px 1px 0 #000000, 1px 1px 0 #000000, 0 2px 4px rgba(0, 0, 0, 0.9)'
        }
    };

    var PLACEMENT_BOUNDS = Object.freeze({
        lineMin: 0,
        lineMax: 100,
        positionMin: 0,
        positionMax: 100,
        sizeMin: 1,
        sizeMax: 100,
        decimalPlaces: 1
    });

    var LINE_ALIGN_MODES = {
        end: {
            id: 'end',
            label: 'Neo cạnh dưới (mọc lên trên)'
        },
        center: {
            id: 'center',
            label: 'Neo giữa'
        },
        start: {
            id: 'start',
            label: 'Neo cạnh trên (mọc xuống dưới)'
        }
    };

    var POSITION_ALIGN_MODES = {
        'line-left': {
            id: 'line-left',
            label: 'Neo trái (line-left)'
        },
        center: {
            id: 'center',
            label: 'Neo giữa (center)'
        },
        'line-right': {
            id: 'line-right',
            label: 'Neo phải (line-right)'
        }
    };

    var PLACEMENT_PRESETS = {
        default: { id: 'default', label: 'Mặc định trình phát', line: null, lineAlign: null, position: null, positionAlign: null, align: null, size: null },
        bottom: { id: 'bottom', label: 'Đáy màn hình (88%)', line: 88, lineAlign: 'end', position: 50, positionAlign: null, align: 'center', size: 88 },
        aboveHardsub: { id: 'aboveHardsub', label: 'Trên chữ cứng (74%)', line: 74, lineAlign: 'end', position: 50, positionAlign: null, align: 'center', size: 88 },
        middle: { id: 'middle', label: 'Giữa khung hình (50%)', line: 50, lineAlign: 'center', position: 50, positionAlign: null, align: 'center', size: 88 },
        top: { id: 'top', label: 'Phía trên (12%)', line: 12, lineAlign: 'start', position: 50, positionAlign: null, align: 'center', size: 88 }
    };

    var QUICK_ANCHOR_PRESETS = {
        'top-left': { id: 'top-left', label: 'Trên – Trái', line: 0, lineAlign: 'start', position: 0, positionAlign: 'line-left', align: 'start' },
        'top-center': { id: 'top-center', label: 'Trên – Giữa', line: 0, lineAlign: 'start', position: 50, positionAlign: 'center', align: 'center' },
        'top-right': { id: 'top-right', label: 'Trên – Phải', line: 0, lineAlign: 'start', position: 100, positionAlign: 'line-right', align: 'end' },
        'middle-left': { id: 'middle-left', label: 'Giữa – Trái', line: 50, lineAlign: 'center', position: 0, positionAlign: 'line-left', align: 'start' },
        center: { id: 'center', label: 'Chính giữa', line: 50, lineAlign: 'center', position: 50, positionAlign: 'center', align: 'center' },
        'middle-right': { id: 'middle-right', label: 'Giữa – Phải', line: 50, lineAlign: 'center', position: 100, positionAlign: 'line-right', align: 'end' },
        'bottom-left': { id: 'bottom-left', label: 'Dưới – Trái', line: 100, lineAlign: 'end', position: 0, positionAlign: 'line-left', align: 'start' },
        'bottom-center': { id: 'bottom-center', label: 'Dưới – Giữa', line: 100, lineAlign: 'end', position: 50, positionAlign: 'center', align: 'center' },
        'bottom-right': { id: 'bottom-right', label: 'Dưới – Phải', line: 100, lineAlign: 'end', position: 100, positionAlign: 'line-right', align: 'end' }
    };

    var BUILT_IN_PRESETS = [
        {
            id: 'default',
            label: 'Mặc định',
            description: 'Chữ trắng, bóng nhẹ, nền tối mờ vừa phải',
            style: {
                fontFamilyId: 'system-sans',
                fontSizePercent: 100,
                bold: false,
                italic: false,
                underline: false,
                color: '#ffffff',
                backgroundColor: '#000000',
                backgroundOpacity: 55,
                shadowMode: 'soft'
            },
            placement: {
                preset: 'default',
                line: null,
                lineAlign: null,
                position: null,
                positionAlign: null,
                align: null,
                size: null
            }
        },
        {
            id: 'white-outline',
            label: 'Chữ trắng viền tối',
            description: 'Không hộp nền, chữ đậm viền đen sắc nét',
            style: {
                fontFamilyId: 'vietnamese-clean',
                fontSizePercent: 106,
                bold: true,
                italic: false,
                underline: false,
                color: '#ffffff',
                backgroundColor: '#000000',
                backgroundOpacity: 0,
                shadowMode: 'outline'
            },
            placement: {
                preset: 'bottom',
                line: 88,
                lineAlign: 'end',
                position: 50,
                align: 'center',
                size: 88
            }
        },
        {
            id: 'dark-box',
            label: 'Nền tối bán trong suốt',
            description: 'Hộp nền tối 82% giúp nổi bật trên cảnh sáng',
            style: {
                fontFamilyId: 'cjk-blend',
                fontSizePercent: 100,
                bold: false,
                italic: false,
                underline: false,
                color: '#ffffff',
                backgroundColor: '#0b0e14',
                backgroundOpacity: 82,
                shadowMode: 'soft'
            },
            placement: {
                preset: 'aboveHardsub',
                line: 74,
                lineAlign: 'end',
                position: 50,
                align: 'center',
                size: 88
            }
        },
        {
            id: 'top-subtitle',
            label: 'Phụ đề phía trên',
            description: 'Đặt phụ đề phía trên tránh đè chữ Trung Quốc ở đáy',
            style: {
                fontFamilyId: 'cjk-blend',
                fontSizePercent: 102,
                bold: true,
                italic: false,
                underline: false,
                color: '#fff9db',
                backgroundColor: '#000000',
                backgroundOpacity: 75,
                shadowMode: 'outline'
            },
            placement: {
                preset: 'top',
                line: 12,
                lineAlign: 'start',
                position: 50,
                align: 'center',
                size: 90
            }
        }
    ];

    var SRT_TIMING_RE = /^\d{1,2}:\d{2}:\d{2},\d{3}\s+-->\s+\d{1,2}:\d{2}:\d{2},\d{3}.*$/;
    var VTT_TIMING_RE = /^((?:\d{2,}:)?\d{2}:\d{2}\.\d{3})[ \t]+-->[ \t]+((?:\d{2,}:)?\d{2}:\d{2}\.\d{3})(?:[ \t]+(.*))?$/;
    var UNSAFE_STYLE_RE = /(?:javascript\s*:|vbscript\s*:|expression\s*\(|@import\b|url\s*\(|-moz-binding|behavior\s*:|<\s*\/?\s*(?:script|style)\b)/i;
    var UNSAFE_PAYLOAD_RE = /(?:<\s*\/?\s*(?:script|iframe|object|embed|style)\b|javascript\s*:|<[^>]*\bon[a-z]+\s*=)/i;
    var UNSUPPORTED_INLINE_TAG_RE = /<(?:(?:\d{2,}:)?\d{2}:\d{2}\.\d{3}|ruby\b|rt\b|v\b|lang\b)/i;
    var HEX_COLOR_RE = /^#[0-9a-fA-F]{6}$/;

    function clonePlain(obj) {
        return JSON.parse(JSON.stringify(obj));
    }

    function clampNumber(value, min, max, fallback) {
        var num = Number(value);
        if (!Number.isFinite(num)) return fallback;
        if (num < min) return min;
        if (num > max) return max;
        return Math.round(num);
    }

    function normalizeDecimalPercent(value, min, max, fallback) {
        var num = Number(value);
        if (!Number.isFinite(num)) return fallback;
        if (num < min) num = min;
        if (num > max) num = max;
        var rounded = Math.round(num * 10) / 10;
        return rounded === 0 ? 0 : rounded;
    }

    function formatPercentNumber(num) {
        var rounded = Math.round(Number(num) * 10) / 10;
        if (rounded === 0) return '0';
        return String(rounded);
    }

    function normalizeHexColor(value, fallback) {
        if (typeof value !== 'string') return fallback;
        var trimmed = value.trim();
        if (HEX_COLOR_RE.test(trimmed)) return trimmed.toLowerCase();
        var shortMatch = /^#([0-9a-fA-F]{3})$/.exec(trimmed);
        if (shortMatch) {
            var c = shortMatch[1].toLowerCase();
            return '#' + c[0] + c[0] + c[1] + c[1] + c[2] + c[2];
        }
        return fallback;
    }

    function hexToRgba(hexColor, opacityPercent) {
        var hex = normalizeHexColor(hexColor, '#000000');
        var alpha = clampNumber(opacityPercent, 0, 100, 55) / 100;
        if (alpha <= 0) {
            return 'transparent';
        }
        var r = parseInt(hex.slice(1, 3), 16);
        var g = parseInt(hex.slice(3, 5), 16);
        var b = parseInt(hex.slice(5, 7), 16);
        var alphaStr = alpha === 1 ? '1' : String(Number(alpha.toFixed(2)));
        return 'rgba(' + r + ', ' + g + ', ' + b + ', ' + alphaStr + ')';
    }

    function parseRgbaOrHexColor(cssValue) {
        if (!cssValue || typeof cssValue !== 'string') return null;
        var v = cssValue.trim().toLowerCase();
        if (v === 'transparent') {
            return { color: '#000000', opacity: 0 };
        }
        if (HEX_COLOR_RE.test(v)) {
            return { color: v, opacity: 100 };
        }
        var rgbaMatch = /^rgba?\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})(?:\s*,\s*([0-9.]+))?\s*\)$/.exec(v);
        if (rgbaMatch) {
            var r = clampNumber(rgbaMatch[1], 0, 255, 0);
            var g = clampNumber(rgbaMatch[2], 0, 255, 0);
            var b = clampNumber(rgbaMatch[3], 0, 255, 0);
            var a = rgbaMatch[4] !== undefined ? Math.round(Math.max(0, Math.min(1, parseFloat(rgbaMatch[4]))) * 100) : 100;
            var hex = '#' + ((1 << 24) + (r << 16) + (g << 8) + b).toString(16).slice(1);
            return { color: hex, opacity: a };
        }
        return null;
    }

    function getFontStackById(id) {
        for (var i = 0; i < FONT_STACKS.length; i++) {
            if (FONT_STACKS[i].id === id) return FONT_STACKS[i];
        }
        return FONT_STACKS[0];
    }

    function findFontStackIdByCss(cssValue) {
        if (!cssValue) return FONT_STACKS[0].id;
        var norm = cssValue.trim().replace(/\s+/g, ' ');
        for (var i = 0; i < FONT_STACKS.length; i++) {
            if (FONT_STACKS[i].css.replace(/\s+/g, ' ') === norm) {
                return FONT_STACKS[i].id;
            }
        }
        return FONT_STACKS[0].id;
    }

    function findShadowModeByCss(cssValue) {
        if (!cssValue) return 'soft';
        var norm = cssValue.trim().replace(/\s+/g, ' ');
        var keys = Object.keys(SHADOW_MODES);
        for (var i = 0; i < keys.length; i++) {
            if (SHADOW_MODES[keys[i]].css.replace(/\s+/g, ' ') === norm) {
                return keys[i];
            }
        }
        if (norm === 'none') return 'none';
        return norm.indexOf('-1px') >= 0 ? 'outline' : 'soft';
    }

    function createDefaultStyle() {
        return clonePlain(BUILT_IN_PRESETS[0].style);
    }

    function createDefaultPlacement() {
        return clonePlain(BUILT_IN_PRESETS[0].placement);
    }

    function createDefaultFormattingState() {
        return {
            presetId: 'none',
            trackStyleActive: false,
            trackStyle: createDefaultStyle(),
            trackPlacement: createDefaultPlacement(),
            cueOverrides: {} // keyed by cue.index (0-based): { style?: PartialStyle, placement?: PartialPlacement, lines?: string[] }
        };
    }

    function formatTimestampMs(ms) {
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
        var hStr = hours < 10 ? '0' + hours : String(hours);
        var mStr = mins < 10 ? '0' + mins : String(mins);
        var sStr = secs < 10 ? '0' + secs : String(secs);
        var msStr = millis < 10 ? '00' + millis : (millis < 100 ? '0' + millis : String(millis));
        return hStr + ':' + mStr + ':' + sStr + '.' + msStr;
    }

    function parseTimestampMs(ts, lineNumber) {
        var dot = ts.indexOf('.');
        var hms = ts.slice(0, dot);
        var ms = parseInt(ts.slice(dot + 1), 10);
        var parts = hms.split(':');
        var h = 0, m = 0, s = 0;
        if (parts.length === 3) {
            h = parseInt(parts[0], 10);
            m = parseInt(parts[1], 10);
            s = parseInt(parts[2], 10);
        } else if (parts.length === 2) {
            m = parseInt(parts[0], 10);
            s = parseInt(parts[1], 10);
        } else {
            throw new Error('Mốc thời gian WebVTT không hợp lệ tại dòng ' + lineNumber + ': ' + ts);
        }
        if (m > 59 || s > 59) {
            throw new Error('Phút/giây WebVTT vượt quá giới hạn 00..59 tại dòng ' + lineNumber + ': ' + ts);
        }
        return (((h * 60) + m) * 60 + s) * 1000 + ms;
    }

    function parseCueSettings(rawSettings) {
        var map = {};
        if (!rawSettings || !rawSettings.trim()) {
            return map;
        }
        var tokens = rawSettings.trim().split(/[ \t]+/);
        for (var i = 0; i < tokens.length; i++) {
            var token = tokens[i];
            if (!token) continue;
            var colonIdx = token.indexOf(':');
            if (colonIdx <= 0 || colonIdx === token.length - 1) {
                throw new Error('Thuộc tính vị trí WebVTT không hợp lệ: "' + token + '".');
            }
            var key = token.slice(0, colonIdx);
            var val = token.slice(colonIdx + 1);
            if (!/^(?:vertical|line|position|size|align|region)$/.test(key)) {
                throw new Error('Thuộc tính vị trí WebVTT không được hỗ trợ: "' + token + '".');
            }
            map[key] = val;
        }
        return map;
    }

    function stripManagedCueWrapper(rawLines, cueIndex) {
        var joined = rawLines.join('\n');
        var exactClassTag = 'kl-c' + cueIndex;
        var exactRe = new RegExp('^<c\\.' + exactClassTag + '>([\\s\\S]*)<\\/c>$');
        var exactMatch = exactRe.exec(joined);
        if (exactMatch) {
            return { lines: exactMatch[1].split('\n'), managedClassIndex: cueIndex };
        }
        var anyManagedRe = /^<c\.kl-c(\d+)>([\s\S]*)<\/c>$/;
        var anyMatch = anyManagedRe.exec(joined);
        if (anyMatch) {
            return { lines: anyMatch[2].split('\n'), managedClassIndex: parseInt(anyMatch[1], 10) };
        }
        return { lines: rawLines.slice(), managedClassIndex: null };
    }

    function stripStyleTagsForDialogueComparison(text) {
        // Removes ONLY our managed outer per-cue wrapper (<c.kl-cN>...</c>) and normalizes whitespace.
        // Preserves supported inline WebVTT tags (<b>, <i>, <u>, <c.foreign>) verbatim so neither
        // dialogue words nor existing inline markup can be silently lost or altered.
        var str = String(text || '');
        var outerManaged = /^<c\.kl-c\d+>([\s\S]*)<\/c>$/.exec(str.trim());
        if (outerManaged) {
            str = outerManaged[1];
        }
        return str
            .replace(/\s+/g, ' ')
            .trim();
    }

    function parseCssDeclarations(body) {
        var decls = {};
        var parts = String(body || '').split(';');
        for (var i = 0; i < parts.length; i++) {
            var part = parts[i].trim();
            if (!part) continue;
            var colon = part.indexOf(':');
            if (colon <= 0) continue;
            var prop = part.slice(0, colon).trim().toLowerCase();
            var val = part.slice(colon + 1).trim();
            decls[prop] = val;
        }
        return decls;
    }

    function extractStyleFromDeclarations(decls, fallbackStyle) {
        var base = fallbackStyle ? clonePlain(fallbackStyle) : createDefaultStyle();
        if (decls['font-family']) {
            base.fontFamilyId = findFontStackIdByCss(decls['font-family']);
        }
        if (decls['font-size']) {
            var pctMatch = /^(\d+(?:\.\d+)?)%$/.exec(decls['font-size']);
            if (pctMatch) {
                base.fontSizePercent = clampNumber(parseFloat(pctMatch[1]), 70, 160, 100);
            }
        }
        if (decls['font-weight']) {
            base.bold = decls['font-weight'] === '700' || decls['font-weight'] === 'bold';
        }
        if (decls['font-style']) {
            base.italic = decls['font-style'] === 'italic';
        }
        if (decls['text-decoration']) {
            base.underline = decls['text-decoration'].indexOf('underline') >= 0;
        }
        if (decls['color']) {
            var parsedColor = parseRgbaOrHexColor(decls['color']);
            if (parsedColor) base.color = parsedColor.color;
        }
        if (decls['background-color']) {
            var parsedBg = parseRgbaOrHexColor(decls['background-color']);
            if (parsedBg) {
                base.backgroundColor = parsedBg.color;
                base.backgroundOpacity = parsedBg.opacity;
            }
        }
        if (decls['text-shadow']) {
            base.shadowMode = findShadowModeByCss(decls['text-shadow']);
        }
        return base;
    }

    function extractPartialStyleFromDeclarations(decls) {
        var partial = {};
        if (decls['font-family']) {
            partial.fontFamilyId = findFontStackIdByCss(decls['font-family']);
        }
        if (decls['font-size']) {
            var pctMatch = /^(\d+(?:\.\d+)?)%$/.exec(decls['font-size']);
            if (pctMatch) {
                partial.fontSizePercent = clampNumber(parseFloat(pctMatch[1]), 70, 160, 100);
            }
        }
        if (decls['font-weight']) {
            partial.bold = decls['font-weight'] === '700' || decls['font-weight'] === 'bold';
        }
        if (decls['font-style']) {
            partial.italic = decls['font-style'] === 'italic';
        }
        if (decls['text-decoration']) {
            partial.underline = decls['text-decoration'].indexOf('underline') >= 0;
        }
        if (decls['color']) {
            var parsedColor = parseRgbaOrHexColor(decls['color']);
            if (parsedColor) partial.color = parsedColor.color;
        }
        if (decls['background-color']) {
            var parsedBg = parseRgbaOrHexColor(decls['background-color']);
            if (parsedBg) {
                partial.backgroundColor = parsedBg.color;
                partial.backgroundOpacity = parsedBg.opacity;
            }
        }
        if (decls['text-shadow']) {
            partial.shadowMode = findShadowModeByCss(decls['text-shadow']);
        }
        return partial;
    }

    function extractManagedStyleBlock(styleLines) {
        var text = styleLines.join('\n');
        var result = {
            trackStyle: null,
            cueStyles: {}
        };
        var ruleRe = /::cue(?:\(\.kl-c(\d+)\))?\s*\{([^}]*)\}/g;
        var match;
        while ((match = ruleRe.exec(text)) !== null) {
            var cueIdxStr = match[1];
            var decls = parseCssDeclarations(match[2]);
            if (cueIdxStr === undefined) {
                result.trackStyle = extractStyleFromDeclarations(decls, createDefaultStyle());
            } else {
                var idx = parseInt(cueIdxStr, 10);
                result.cueStyles[idx] = extractPartialStyleFromDeclarations(decls);
            }
        }
        return result;
    }

    function parseWebVtt(rawText) {
        if (typeof rawText !== 'string') {
            throw new Error('Nội dung tệp WebVTT không hợp lệ.');
        }
        if (rawText.indexOf('\0') >= 0) {
            throw new Error('Tệp WebVTT chứa ký tự NUL không hợp lệ.');
        }

        var hasBom = rawText.charCodeAt(0) === 0xFEFF;
        var text = hasBom ? rawText.slice(1) : rawText;
        var lineEnding = text.indexOf('\r\n') >= 0 ? '\r\n' : '\n';
        var lines = text.split(/\r\n|\n|\r/);
        var firstLine = lines.length > 0 ? lines[0] : '';

        if (!(firstLine === 'WEBVTT' || firstLine.indexOf('WEBVTT ') === 0 || firstLine.indexOf('WEBVTT\t') === 0)) {
            throw new Error('Tệp phụ đề không hợp lệ: dòng đầu tiên phải bắt đầu bằng "WEBVTT" (không hỗ trợ SRT).');
        }

        var headerMetaLines = [];
        var idx = 1;
        while (idx < lines.length && lines[idx].trim() !== '') {
            var metaLine = lines[idx];
            if (SRT_TIMING_RE.test(metaLine.trim())) {
                throw new Error('Phát hiện định dạng mốc thời gian SRT (dấu phẩy). Vui lòng chuyển sang WebVTT.');
            }
            if (metaLine.indexOf('-->') >= 0) {
                throw new Error('Thiếu dòng trống ngăn cách giữa phần đầu WEBVTT và câu phụ đề đầu tiên.');
            }
            headerMetaLines.push(metaLine);
            idx++;
        }

        var blocks = [];
        var cues = [];
        var unsupportedConstructs = [];
        var parsedManagedStyle = null;

        while (idx < lines.length) {
            while (idx < lines.length && lines[idx].trim() === '') {
                idx++;
            }
            if (idx >= lines.length) break;

            var blockStart = idx;
            while (idx < lines.length && lines[idx].trim() !== '') {
                idx++;
            }
            var blockLines = lines.slice(blockStart, idx);
            var headTrim = blockLines[0].trim();

            if (headTrim === 'NOTE' || headTrim.indexOf('NOTE ') === 0 || headTrim.indexOf('NOTE\t') === 0) {
                blocks.push({ kind: 'NOTE', lines: blockLines });
                continue;
            }
            if (headTrim === 'REGION' || headTrim.indexOf('REGION ') === 0 || headTrim.indexOf('REGION\t') === 0) {
                for (var r = 1; r < blockLines.length; r++) {
                    if (blockLines[r].indexOf('-->') >= 0 || UNSAFE_STYLE_RE.test(blockLines[r])) {
                        throw new Error('Khối REGION chứa nội dung không hợp lệ tại dòng ' + (blockStart + r + 1) + '.');
                    }
                }
                blocks.push({ kind: 'REGION', lines: blockLines });
                continue;
            }
            if (headTrim === 'STYLE' || headTrim.indexOf('STYLE ') === 0 || headTrim.indexOf('STYLE\t') === 0) {
                for (var s = 1; s < blockLines.length; s++) {
                    if (blockLines[s].indexOf('-->') >= 0) {
                        throw new Error('Khối STYLE không được chứa dấu thời gian "-->".');
                    }
                    if (UNSAFE_STYLE_RE.test(blockLines[s])) {
                        throw new Error('Khối STYLE chứa chỉ thị CSS không an toàn (url(), @import, expression() hoặc javascript:).');
                    }
                }
                var isManaged = blockLines.join('\n').indexOf(MANAGED_STYLE_MARKER) >= 0;
                if (isManaged) {
                    parsedManagedStyle = extractManagedStyleBlock(blockLines.slice(1));
                }
                blocks.push({ kind: 'STYLE', lines: blockLines, managed: isManaged });
                continue;
            }

            // Cue block
            var cueId = null;
            var timingOffset = 0;
            if (blockLines[0].indexOf('-->') < 0) {
                if (blockLines.length < 2 || blockLines[1].indexOf('-->') < 0) {
                    throw new Error('Cấu trúc câu phụ đề WebVTT không hợp lệ tại dòng ' + (blockStart + 1) + '.');
                }
                cueId = blockLines[0];
                timingOffset = 1;
            }

            var timingLine = blockLines[timingOffset].trim();
            if (SRT_TIMING_RE.test(timingLine)) {
                throw new Error('Phát hiện mốc thời gian kiểu SRT (dấu phẩy) tại dòng ' + (blockStart + timingOffset + 1) + '.');
            }
            var match = VTT_TIMING_RE.exec(timingLine);
            if (!match) {
                throw new Error('Cú pháp mốc thời gian WebVTT không hợp lệ tại dòng ' + (blockStart + timingOffset + 1) + '.');
            }

            var startText = match[1];
            var endText = match[2];
            var startMs = parseTimestampMs(startText, blockStart + timingOffset + 1);
            var endMs = parseTimestampMs(endText, blockStart + timingOffset + 1);
            if (endMs <= startMs) {
                throw new Error('Mốc kết thúc phải lớn hơn mốc bắt đầu tại dòng ' + (blockStart + timingOffset + 1) + '.');
            }

            var settingsRaw = match[3] ? match[3].trim() : '';
            var settingsMap = parseCueSettings(settingsRaw);
            var rawPayloadLines = blockLines.slice(timingOffset + 1);

            for (var p = 0; p < rawPayloadLines.length; p++) {
                var pLine = rawPayloadLines[p];
                if (pLine.indexOf('-->') >= 0) {
                    throw new Error('Nội dung câu phụ đề chứa ký tự "-->" không hợp lệ tại dòng ' + (blockStart + timingOffset + 1 + p + 1) + '.');
                }
                if (UNSAFE_PAYLOAD_RE.test(pLine)) {
                    throw new Error('Nội dung câu phụ đề chứa mã HTML/script không an toàn tại dòng ' + (blockStart + timingOffset + 1 + p + 1) + '.');
                }
            }

            var cueIndex = cues.length;
            var cueKey = 'cue-k-' + (cueIndex + 1);
            var stripped = stripManagedCueWrapper(rawPayloadLines, cueIndex);
            var plainLines = stripped.lines;
            var payloadJoined = plainLines.join('\n');
            if (UNSUPPORTED_INLINE_TAG_RE.test(payloadJoined)) {
                unsupportedConstructs.push({
                    cueIndex: cueIndex,
                    cueKey: cueKey,
                    startText: startText,
                    reason: 'Câu #' + (cueIndex + 1) + ' chứa thẻ nâng cao WebVTT (như <v>, <ruby>, <lang> hoặc mốc karaoke nội tuyến).'
                });
            }

            var cue = {
                cueKey: cueKey,
                index: cueIndex,
                id: cueId,
                startText: startText,
                endText: endText,
                startMs: startMs,
                endMs: endMs,
                originalSettingsRaw: settingsRaw,
                settingsMap: settingsMap,
                rawPayloadLines: rawPayloadLines,
                originalPlainLines: plainLines,
                managedClassIndex: stripped.managedClassIndex
            };
            cues.push(cue);
            blocks.push({ kind: 'CUE', cueIndex: cueIndex, cueKey: cueKey });
        }

        return {
            hasBom: hasBom,
            lineEnding: lineEnding,
            headerLine: firstLine,
            headerMetaLines: headerMetaLines,
            blocks: blocks,
            cues: cues,
            nextCueKeySeq: cues.length + 1,
            unsupportedConstructs: unsupportedConstructs,
            hasUnsupportedConstructs: unsupportedConstructs.length > 0,
            parsedManagedStyle: parsedManagedStyle,
            rawText: rawText
        };
    }

    function deriveInitialFormattingState(parsedDoc) {
        var state = createDefaultFormattingState();
        if (!parsedDoc) return state;

        if (parsedDoc.parsedManagedStyle) {
            if (parsedDoc.parsedManagedStyle.trackStyle) {
                state.trackStyleActive = true;
                state.trackStyle = clonePlain(parsedDoc.parsedManagedStyle.trackStyle);
                state.presetId = 'custom';
            }
            var cueStyles = parsedDoc.parsedManagedStyle.cueStyles || {};
            var cues = Array.isArray(parsedDoc.cues) ? parsedDoc.cues : [];
            var assignedIndices = {};
            for (var i = 0; i < cues.length; i++) {
                var cue = cues[i];
                var classIdx = cue.managedClassIndex != null ? cue.managedClassIndex : cue.index;
                if (cueStyles[classIdx] && Object.keys(cueStyles[classIdx]).length > 0) {
                    state.cueOverrides[cue.index] = state.cueOverrides[cue.index] || {};
                    state.cueOverrides[cue.index].style = clonePlain(cueStyles[classIdx]);
                    assignedIndices[classIdx] = true;
                }
            }
            Object.keys(cueStyles).forEach(function (k) {
                var idx = parseInt(k, 10);
                if (!Number.isNaN(idx) && !assignedIndices[idx] && cueStyles[k] && Object.keys(cueStyles[k]).length > 0) {
                    state.cueOverrides[idx] = state.cueOverrides[idx] || {};
                    state.cueOverrides[idx].style = clonePlain(cueStyles[k]);
                }
            });
        }

        // Preserve any existing placement settings on cues without overwriting unless user explicitly edits them
        return state;
    }

    function buildCssDeclarationLines(styleObj) {
        var s = styleObj || createDefaultStyle();
        var stack = getFontStackById(s.fontFamilyId);
        var sizePct = clampNumber(s.fontSizePercent, 70, 160, 100);
        var color = normalizeHexColor(s.color, '#ffffff');
        var bgCss = hexToRgba(s.backgroundColor, s.backgroundOpacity);
        var shadow = SHADOW_MODES[s.shadowMode] ? SHADOW_MODES[s.shadowMode].css : SHADOW_MODES.soft.css;

        return [
            '  font-family: ' + stack.css + ';',
            '  font-size: ' + sizePct + '%;',
            '  font-weight: ' + (s.bold ? '700' : '400') + ';',
            '  font-style: ' + (s.italic ? 'italic' : 'normal') + ';',
            '  text-decoration: ' + (s.underline ? 'underline' : 'none') + ';',
            '  color: ' + color + ';',
            '  background-color: ' + bgCss + ';',
            '  text-shadow: ' + shadow + ';'
        ];
    }

    function buildPartialCssDeclarationLines(partialStyle) {
        var s = partialStyle || {};
        var lines = [];
        if (s.fontFamilyId !== undefined) {
            lines.push('  font-family: ' + getFontStackById(s.fontFamilyId).css + ';');
        }
        if (s.fontSizePercent !== undefined) {
            lines.push('  font-size: ' + clampNumber(s.fontSizePercent, 70, 160, 100) + '%;');
        }
        if (s.bold !== undefined) {
            lines.push('  font-weight: ' + (s.bold ? '700' : '400') + ';');
        }
        if (s.italic !== undefined) {
            lines.push('  font-style: ' + (s.italic ? 'italic' : 'normal') + ';');
        }
        if (s.underline !== undefined) {
            lines.push('  text-decoration: ' + (s.underline ? 'underline' : 'none') + ';');
        }
        if (s.color !== undefined) {
            lines.push('  color: ' + normalizeHexColor(s.color, '#ffffff') + ';');
        }
        if (s.backgroundColor !== undefined || s.backgroundOpacity !== undefined) {
            lines.push('  background-color: ' + hexToRgba(s.backgroundColor || '#000000', s.backgroundOpacity != null ? s.backgroundOpacity : 55) + ';');
        }
        if (s.shadowMode !== undefined) {
            var shadow = SHADOW_MODES[s.shadowMode] ? SHADOW_MODES[s.shadowMode].css : SHADOW_MODES.soft.css;
            lines.push('  text-shadow: ' + shadow + ';');
        }
        return lines;
    }

    function resolveCueOverride(formattingState, cue, outIndex) {
        if (!formattingState || !cue) return null;
        if (formattingState.cueOverridesByKey && typeof formattingState.cueOverridesByKey === 'object') {
            return (cue.cueKey && formattingState.cueOverridesByKey[cue.cueKey]) || null;
        }
        var overrides = formattingState.cueOverrides || {};
        if (cue.cueKey && overrides[cue.cueKey]) {
            return overrides[cue.cueKey];
        }
        if (cue.index !== undefined && overrides[cue.index]) {
            return overrides[cue.index];
        }
        if (outIndex !== undefined && overrides[outIndex]) {
            return overrides[outIndex];
        }
        return null;
    }

    function buildManagedStyleBlockLines(formattingState, cuesOrCount) {
        var emitTrack = !!(formattingState && formattingState.trackStyleActive);
        var cueRules = [];
        if (Array.isArray(cuesOrCount)) {
            for (var idx = 0; idx < cuesOrCount.length; idx++) {
                var ov = resolveCueOverride(formattingState, cuesOrCount[idx], idx);
                if (ov && ov.style && Object.keys(ov.style).length > 0) {
                    var ovDecls = buildPartialCssDeclarationLines(ov.style);
                    if (ovDecls.length > 0) {
                        cueRules.push({ idx: idx, decls: ovDecls });
                    }
                }
            }
        } else {
            var overrides = (formattingState && formattingState.cueOverrides) || {};
            for (var i2 = 0; i2 < cuesOrCount; i2++) {
                var ov2 = overrides[i2];
                if (ov2 && ov2.style && Object.keys(ov2.style).length > 0) {
                    var ovDecls2 = buildPartialCssDeclarationLines(ov2.style);
                    if (ovDecls2.length > 0) {
                        cueRules.push({ idx: i2, decls: ovDecls2 });
                    }
                }
            }
        }
        // R5: Never emit a fabricated managed STYLE block when opening/saving a document without
        // explicit track-wide or per-cue style edits (preserves original appearance & foreign STYLE).
        if (!emitTrack && cueRules.length === 0) {
            return null;
        }
        var lines = ['STYLE', MANAGED_STYLE_MARKER];
        if (emitTrack) {
            lines.push('::cue {');
            var trackDecls = buildCssDeclarationLines(formattingState.trackStyle);
            for (var i = 0; i < trackDecls.length; i++) {
                lines.push(trackDecls[i]);
            }
            lines.push('}');
        }
        for (var c = 0; c < cueRules.length; c++) {
            lines.push('::cue(.kl-c' + cueRules[c].idx + ') {');
            for (var j = 0; j < cueRules[c].decls.length; j++) {
                lines.push(cueRules[c].decls[j]);
            }
            lines.push('}');
        }
        return lines;
    }

    function normalizeLineAlign(rawAlign) {
        if (typeof rawAlign !== 'string') return null;
        var norm = rawAlign.trim().toLowerCase();
        if (norm === 'end' || norm === 'center' || norm === 'start') {
            return norm;
        }
        return null;
    }

    function normalizePositionAlign(rawAlign) {
        if (typeof rawAlign !== 'string') return null;
        var norm = rawAlign.trim().toLowerCase();
        if (norm === 'line-left' || norm === 'center' || norm === 'line-right') {
            return norm;
        }
        return null;
    }

    function parseCueLineSetting(rawLineValue) {
        if (typeof rawLineValue !== 'string') {
            return { raw: '', value: '', percent: null, lineAlign: null };
        }
        var trimmed = rawLineValue.trim();
        if (!trimmed) {
            return { raw: '', value: '', percent: null, lineAlign: null };
        }
        var commaIdx = trimmed.indexOf(',');
        var valuePart = commaIdx >= 0 ? trimmed.slice(0, commaIdx).trim() : trimmed;
        var alignPart = commaIdx >= 0 ? normalizeLineAlign(trimmed.slice(commaIdx + 1)) : null;
        var pctMatch = /^(\d+(?:\.\d+)?)%$/.exec(valuePart);
        var percent = pctMatch ? parseFloat(pctMatch[1]) : null;
        return {
            raw: trimmed,
            value: valuePart,
            percent: Number.isFinite(percent) ? percent : null,
            lineAlign: alignPart
        };
    }

    function parseCuePositionSetting(rawPosValue) {
        if (typeof rawPosValue !== 'string') {
            return { raw: '', value: '', percent: null, positionAlign: null, rawAlign: '' };
        }
        var trimmed = rawPosValue.trim();
        if (!trimmed) {
            return { raw: '', value: '', percent: null, positionAlign: null, rawAlign: '' };
        }
        var commaIdx = trimmed.indexOf(',');
        var valuePart = commaIdx >= 0 ? trimmed.slice(0, commaIdx).trim() : trimmed;
        var rawAlignPart = commaIdx >= 0 ? trimmed.slice(commaIdx + 1).trim() : '';
        var alignPart = rawAlignPart ? normalizePositionAlign(rawAlignPart) : null;
        var pctMatch = /^(\d+(?:\.\d+)?)%$/.exec(valuePart);
        var percent = pctMatch ? parseFloat(pctMatch[1]) : null;
        return {
            raw: trimmed,
            value: valuePart,
            percent: Number.isFinite(percent) ? percent : null,
            positionAlign: alignPart,
            rawAlign: rawAlignPart
        };
    }

    function mergePlacementIntoSettings(originalSettingsMap, trackPlacement, cuePlacementOverride) {
        var merged = {};
        Object.keys(originalSettingsMap || {}).forEach(function (k) {
            merged[k] = originalSettingsMap[k];
        });

        function applyPlacement(p) {
            if (!p) return;
            var explicitLineAlign = normalizeLineAlign(p.lineAlign);
            var explicitPositionAlign = normalizePositionAlign(p.positionAlign);
            if (p.preset === 'default' && p.line == null && explicitLineAlign == null
                && p.position == null && explicitPositionAlign == null
                && p.align == null && p.size == null) {
                return;
            }
            if (p.line !== null && p.line !== undefined && p.line !== '') {
                var clampedLine = normalizeDecimalPercent(p.line, PLACEMENT_BOUNDS.lineMin, PLACEMENT_BOUNDS.lineMax, 88);
                var effectiveLineAlign = explicitLineAlign;
                if (!effectiveLineAlign) {
                    if (p.preset === 'top') {
                        effectiveLineAlign = 'start';
                    } else if (p.preset === 'middle') {
                        effectiveLineAlign = 'center';
                    } else {
                        // Bottom-anchor ordinary lower/middle subtitles so multiline cues grow upward
                        // from a fixed lower anchor instead of spilling downward into hardsubs.
                        effectiveLineAlign = 'end';
                    }
                }
                merged.line = formatPercentNumber(clampedLine) + '%,' + effectiveLineAlign;
            } else if (explicitLineAlign && merged.line !== undefined && merged.line !== null && merged.line !== '') {
                var parsedLine = parseCueLineSetting(String(merged.line));
                if (parsedLine.value && parsedLine.value !== 'auto') {
                    merged.line = parsedLine.value + ',' + explicitLineAlign;
                }
            }
            if (p.position !== null && p.position !== undefined && p.position !== '') {
                var clampedPos = normalizeDecimalPercent(p.position, PLACEMENT_BOUNDS.positionMin, PLACEMENT_BOUNDS.positionMax, 50);
                var posAlignToEmit = explicitPositionAlign;
                if (!posAlignToEmit && p.positionAlign === undefined && merged.position !== undefined && merged.position !== null && merged.position !== '') {
                    // Preserve existing horizontal anchor when only X coordinate is updated
                    var existingParsedPos = parseCuePositionSetting(String(merged.position));
                    if (existingParsedPos.positionAlign) {
                        posAlignToEmit = existingParsedPos.positionAlign;
                    }
                }
                merged.position = formatPercentNumber(clampedPos) + '%' + (posAlignToEmit ? (',' + posAlignToEmit) : '');
            } else if (explicitPositionAlign && merged.position !== undefined && merged.position !== null && merged.position !== '') {
                var parsedPos = parseCuePositionSetting(String(merged.position));
                if (parsedPos.value) {
                    merged.position = parsedPos.value + ',' + explicitPositionAlign;
                }
            }
            if (p.size !== null && p.size !== undefined && p.size !== '') {
                var clampedSize = normalizeDecimalPercent(p.size, PLACEMENT_BOUNDS.sizeMin, PLACEMENT_BOUNDS.sizeMax, 88);
                merged.size = formatPercentNumber(clampedSize) + '%';
            }
            if (p.align && /^(?:start|center|end|left|right)$/.test(p.align)) {
                merged.align = p.align;
            }
        }

        applyPlacement(trackPlacement);
        applyPlacement(cuePlacementOverride);

        var order = ['vertical', 'line', 'position', 'size', 'align', 'region'];
        var tokens = [];
        for (var i = 0; i < order.length; i++) {
            var key = order[i];
            if (merged[key] !== undefined && merged[key] !== null && merged[key] !== '') {
                tokens.push(key + ':' + merged[key]);
            }
        }
        return tokens.join(' ');
    }

    function validateManualLineBreakEdit(originalPlainLines, editedText) {
        if (typeof editedText !== 'string') {
            return { valid: false, error: 'Nội dung ngắt dòng không hợp lệ.' };
        }
        var rawLines = editedText.replace(/\r\n/g, '\n').replace(/\r/g, '\n').split('\n');
        for (var i = 0; i < rawLines.length; i++) {
            if (rawLines[i].trim() === '') {
                return {
                    valid: false,
                    error: 'Không được chứa dòng trống bên trong một câu phụ đề (dòng trống sẽ làm hỏng cấu trúc WebVTT).'
                };
            }
            if (rawLines[i].indexOf('-->') >= 0) {
                return { valid: false, error: 'Nội dung phụ đề không được chứa ký tự "-->".' };
            }
            if (UNSAFE_PAYLOAD_RE.test(rawLines[i])) {
                return { valid: false, error: 'Nội dung phụ đề chứa thẻ HTML/script không được phép.' };
            }
        }

        var origNormalized = stripStyleTagsForDialogueComparison((originalPlainLines || []).join('\n'));
        var nextNormalized = stripStyleTagsForDialogueComparison(rawLines.join('\n'));
        if (origNormalized !== nextNormalized) {
            return {
                valid: false,
                error: 'Trình định dạng chỉ cho phép chỉnh ngắt dòng; không được thêm, xóa hoặc sửa lời thoại gốc.'
            };
        }

        return {
            valid: true,
            lines: rawLines.map(function (l) { return l.trim(); })
        };
    }

    function applyReversibleSoftWrap(originalPlainLines, maxCharsPerLine) {
        var limit = clampNumber(maxCharsPerLine, 20, 80, 42);
        var flat = (originalPlainLines || []).join(' ').replace(/\s+/g, ' ').trim();
        if (!flat) return originalPlainLines ? originalPlainLines.slice() : [];

        var words = flat.split(' ');
        var out = [];
        var current = '';
        for (var i = 0; i < words.length; i++) {
            var word = words[i];
            if (!current) {
                current = word;
            } else if ((current.length + 1 + word.length) <= limit) {
                current += ' ' + word;
            } else {
                out.push(current);
                current = word;
            }
        }
        if (current) out.push(current);
        return out;
    }

    function computeUtf8ByteLength(str) {
        if (typeof TextEncoder !== 'undefined') {
            return new TextEncoder().encode(str).length;
        }
        if (typeof Buffer !== 'undefined') {
            return Buffer.byteLength(str, 'utf8');
        }
        return unescape(encodeURIComponent(str)).length;
    }

    function collectNonCueBlockTexts(blocks, kind, excludeManagedStyle) {
        var out = [];
        var list = Array.isArray(blocks) ? blocks : [];
        for (var i = 0; i < list.length; i++) {
            var blk = list[i];
            if (!blk || blk.kind !== kind) continue;
            if (excludeManagedStyle && blk.managed) continue;
            out.push((blk.lines || []).join('\n'));
        }
        return out;
    }

    function verifySemanticPreservation(expectedDoc, formattedText) {
        if (!expectedDoc || !Array.isArray(expectedDoc.cues)) {
            throw new Error('SEMANTIC_DRIFT_BLOCKED: Tài liệu phụ đề đích không hợp lệ.');
        }
        var reparsed = parseWebVtt(formattedText);
        if (expectedDoc.headerLine && reparsed.headerLine !== expectedDoc.headerLine) {
            throw new Error('SEMANTIC_DRIFT_BLOCKED: Dòng tiêu đề WEBVTT bị thay đổi.');
        }
        if (Array.isArray(expectedDoc.headerMetaLines)) {
            if (reparsed.headerMetaLines.length !== expectedDoc.headerMetaLines.length
                || reparsed.headerMetaLines.join('\n') !== expectedDoc.headerMetaLines.join('\n')) {
                throw new Error('SEMANTIC_DRIFT_BLOCKED: Siêu dữ liệu phần đầu WEBVTT bị thay đổi.');
            }
        }
        if (Array.isArray(expectedDoc.blocks)) {
            var origRegions = collectNonCueBlockTexts(expectedDoc.blocks, 'REGION', false);
            var nextRegions = collectNonCueBlockTexts(reparsed.blocks, 'REGION', false);
            if (origRegions.join('\n\n') !== nextRegions.join('\n\n')) {
                throw new Error('SEMANTIC_DRIFT_BLOCKED: Khối REGION bị mất hoặc thay đổi.');
            }
            var origForeignStyles = collectNonCueBlockTexts(expectedDoc.blocks, 'STYLE', true);
            var nextForeignStyles = collectNonCueBlockTexts(reparsed.blocks, 'STYLE', true);
            if (origForeignStyles.join('\n\n') !== nextForeignStyles.join('\n\n')) {
                throw new Error('SEMANTIC_DRIFT_BLOCKED: Khối STYLE ngoài bị mất hoặc thay đổi.');
            }
            var origNotes = collectNonCueBlockTexts(expectedDoc.blocks, 'NOTE', false);
            var nextNotes = collectNonCueBlockTexts(reparsed.blocks, 'NOTE', false);
            if (origNotes.join('\n\n') !== nextNotes.join('\n\n')) {
                throw new Error('SEMANTIC_DRIFT_BLOCKED: Khối NOTE bị mất hoặc thay đổi.');
            }
        }
        if (reparsed.cues.length !== expectedDoc.cues.length) {
            throw new Error(
                'SEMANTIC_DRIFT_BLOCKED: Số lượng câu phụ đề bị thay đổi ('
                + expectedDoc.cues.length + ' -> ' + reparsed.cues.length + ').'
            );
        }
        for (var i = 0; i < expectedDoc.cues.length; i++) {
            var orig = expectedDoc.cues[i];
            var next = reparsed.cues[i];
            if ((orig.id || '') !== (next.id || '')) {
                throw new Error('SEMANTIC_DRIFT_BLOCKED: Mã định danh câu #' + (i + 1) + ' bị thay đổi.');
            }
            if (orig.startText !== next.startText || orig.endText !== next.endText
                || orig.startMs !== next.startMs || orig.endMs !== next.endMs) {
                throw new Error('SEMANTIC_DRIFT_BLOCKED: Mốc thời gian câu #' + (i + 1) + ' bị thay đổi.');
            }
            var origDialogue = stripStyleTagsForDialogueComparison(orig.originalPlainLines.join('\n'));
            var nextDialogue = stripStyleTagsForDialogueComparison(next.originalPlainLines.join('\n'));
            if (origDialogue !== nextDialogue) {
                throw new Error('SEMANTIC_DRIFT_BLOCKED: Lời thoại câu #' + (i + 1) + ' bị thay đổi.');
            }
        }
        return {
            preserved: true,
            cueCount: reparsed.cues.length
        };
    }

    function serializeWebVtt(parsedDoc, formattingState) {
        if (!parsedDoc) {
            throw new Error('Chưa nạp tệp WebVTT để xuất định dạng.');
        }
        if (parsedDoc.hasUnsupportedConstructs) {
            throw new Error(
                'Tệp phụ đề chứa thẻ WebVTT nâng cao không được hỗ trợ chỉnh định dạng tự động. Bản gốc được giữ nguyên an toàn.'
            );
        }

        var state = formattingState || createDefaultFormattingState();
        var nl = '\n';
        var sections = [];

        // Build lookup map by stable cueKey for resilient key-addressed serialization
        var cueByKey = {};
        for (var ck = 0; ck < parsedDoc.cues.length; ck++) {
            var cItem = parsedDoc.cues[ck];
            if (cItem && cItem.cueKey) {
                cueByKey[cItem.cueKey] = cItem;
            }
        }

        // Resolve ordered cue list matching actual serialized block output order
        var orderedCues = [];
        for (var ob = 0; ob < parsedDoc.blocks.length; ob++) {
            var blk0 = parsedDoc.blocks[ob];
            if (blk0.kind !== 'CUE') continue;
            var resolvedCue = (blk0.cueKey && cueByKey[blk0.cueKey]) || parsedDoc.cues[blk0.cueIndex];
            if (resolvedCue) {
                orderedCues.push(resolvedCue);
            }
        }

        // 1. Header + metadata
        var headerLines = [parsedDoc.headerLine];
        for (var h = 0; h < parsedDoc.headerMetaLines.length; h++) {
            headerLines.push(parsedDoc.headerMetaLines[h]);
        }
        sections.push(headerLines.join(nl));

        // 2. Preserved REGION and foreign STYLE blocks before managed STYLE
        for (var b = 0; b < parsedDoc.blocks.length; b++) {
            var blk = parsedDoc.blocks[b];
            if (blk.kind === 'REGION' || (blk.kind === 'STYLE' && !blk.managed)) {
                sections.push(blk.lines.join(nl));
            }
        }

        // 3. Managed STYLE block (emitted ONLY when track-wide style or per-cue style overrides are active)
        var managedStyleLines = buildManagedStyleBlockLines(state, orderedCues);
        if (managedStyleLines && managedStyleLines.length > 0) {
            sections.push(managedStyleLines.join(nl));
        }

        // 4. Preserved NOTE blocks & CUE blocks in exact document order
        var overriddenCueCount = 0;
        var outCueIndex = 0;
        for (var j = 0; j < parsedDoc.blocks.length; j++) {
            var block = parsedDoc.blocks[j];
            if (block.kind === 'NOTE') {
                sections.push(block.lines.join(nl));
                continue;
            }
            if (block.kind !== 'CUE') {
                continue;
            }

            var cue = (block.cueKey && cueByKey[block.cueKey]) || parsedDoc.cues[block.cueIndex];
            if (!cue) {
                continue;
            }
            var currentOutIdx = outCueIndex++;
            var ov = resolveCueOverride(state, cue, currentOutIdx);
            if (ov && (ov.style || ov.placement || ov.lines)) {
                overriddenCueCount++;
            }

            var cueLines = [];
            if (cue.id !== null && cue.id !== undefined) {
                cueLines.push(cue.id);
            }

            var settingsStr = mergePlacementIntoSettings(
                cue.settingsMap,
                state.trackPlacement,
                ov ? ov.placement : null
            );
            var timingLine = cue.startText + ' --> ' + cue.endText + (settingsStr ? ' ' + settingsStr : '');
            cueLines.push(timingLine);

            var payloadLines = (ov && Array.isArray(ov.lines) && ov.lines.length > 0)
                ? ov.lines
                : cue.originalPlainLines;

            if (ov && ov.style && Object.keys(ov.style).length > 0 && payloadLines.length > 0) {
                var wrapped = '<c.kl-c' + currentOutIdx + '>' + payloadLines.join(nl) + '</c>';
                cueLines.push(wrapped);
            } else {
                for (var p = 0; p < payloadLines.length; p++) {
                    cueLines.push(payloadLines[p]);
                }
            }

            sections.push(cueLines.join(nl));
        }

        var vttText = sections.join(nl + nl) + nl;
        var byteLength = computeUtf8ByteLength(vttText);
        if (byteLength > MAX_WEBVTT_BYTES) {
            throw new Error('Tệp WebVTT sau khi định dạng vượt quá giới hạn tối đa 2 MiB.');
        }

        // Mandatory semantic & timing preservation gate against the intended document before returning output
        verifySemanticPreservation(parsedDoc, vttText);

        return {
            vttText: vttText,
            byteLength: byteLength,
            cueCount: orderedCues.length,
            overriddenCueCount: overriddenCueCount
        };
    }

    function applyPresetToState(formattingState, presetId) {
        var next = formattingState ? clonePlain(formattingState) : createDefaultFormattingState();
        var preset = null;
        for (var i = 0; i < BUILT_IN_PRESETS.length; i++) {
            if (BUILT_IN_PRESETS[i].id === presetId) {
                preset = BUILT_IN_PRESETS[i];
                break;
            }
        }
        if (!preset) return next;
        next.presetId = preset.id;
        next.trackStyleActive = true;
        next.trackStyle = clonePlain(preset.style);
        next.trackPlacement = clonePlain(preset.placement);
        return next;
    }

    function findActiveCueIndexAtTime(cues, timeSeconds) {
        if (!Array.isArray(cues) || cues.length === 0 || !Number.isFinite(timeSeconds)) {
            return -1;
        }
        var tMs = timeSeconds * 1000;
        for (var i = 0; i < cues.length; i++) {
            if (tMs >= cues[i].startMs && tMs <= cues[i].endMs) {
                return i;
            }
        }
        return -1;
    }

    return {
        MAX_WEBVTT_BYTES: MAX_WEBVTT_BYTES,
        MANAGED_STYLE_MARKER: MANAGED_STYLE_MARKER,
        FONT_STACKS: FONT_STACKS,
        SHADOW_MODES: SHADOW_MODES,
        PLACEMENT_BOUNDS: PLACEMENT_BOUNDS,
        LINE_ALIGN_MODES: LINE_ALIGN_MODES,
        POSITION_ALIGN_MODES: POSITION_ALIGN_MODES,
        PLACEMENT_PRESETS: PLACEMENT_PRESETS,
        QUICK_ANCHOR_PRESETS: QUICK_ANCHOR_PRESETS,
        BUILT_IN_PRESETS: BUILT_IN_PRESETS,
        createDefaultStyle: createDefaultStyle,
        createDefaultPlacement: createDefaultPlacement,
        createDefaultFormattingState: createDefaultFormattingState,
        normalizeDecimalPercent: normalizeDecimalPercent,
        formatPercentNumber: formatPercentNumber,
        parseCueLineSetting: parseCueLineSetting,
        parseCuePositionSetting: parseCuePositionSetting,
        formatTimestampMs: formatTimestampMs,
        stripStyleTagsForDialogueComparison: stripStyleTagsForDialogueComparison,
        UNSAFE_PAYLOAD_RE: UNSAFE_PAYLOAD_RE,
        UNSUPPORTED_INLINE_TAG_RE: UNSUPPORTED_INLINE_TAG_RE,
        parseWebVtt: parseWebVtt,
        deriveInitialFormattingState: deriveInitialFormattingState,
        serializeWebVtt: serializeWebVtt,
        verifySemanticPreservation: verifySemanticPreservation,
        validateManualLineBreakEdit: validateManualLineBreakEdit,
        applyReversibleSoftWrap: applyReversibleSoftWrap,
        applyPresetToState: applyPresetToState,
        findActiveCueIndexAtTime: findActiveCueIndexAtTime,
        hexToRgba: hexToRgba,
        computeUtf8ByteLength: computeUtf8ByteLength
    };
}));
