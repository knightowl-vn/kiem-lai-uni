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
    var MANAGED_STYLE_MARKER_PREFIX = '/* kiemlai-vtt-formatter-v1';
    var MANAGED_LAYER_INTENT_MARKER = 'NOTE kiemlai-independent-layers-v1';
    var MANAGED_EFFECTS_NOTE_HEADER = 'NOTE kiemlai-effects-v1';
    var MANAGED_EFFECTS_HEADER_RE = /^NOTE[ \t]+kiemlai-effects-v(\d+)(?:[ \t]*)$/;
    var MAX_MANAGED_EFFECTS_LINE_CHARS = 1000;
    var MAX_MANAGED_EFFECTS_BLOCK_LINES = 400;

    var EFFECT_BOUNDS = Object.freeze({
        minMs: 0,
        maxMs: 2000,
        stepMs: 50,
        defaultDurationMs: 300
    });

    var EFFECT_MODES = Object.freeze({
        NONE: 'none',
        FADE_IN: 'fade-in',
        FADE_OUT: 'fade-out',
        FADE_IN_OUT: 'fade-in-out'
    });

    var LINE_HEIGHT_BOUNDS = Object.freeze({
        min: 0.9,
        max: 2.0,
        step: 0.05,
        defaultBaseline: 1.32
    });

    var FONT_STACKS = [
        {
            id: 'system-sans',
            label: 'Mặc định hệ thống (Việt/Hoa)',
            css: '"Be Vietnam Pro", "Segoe UI", "Noto Sans", Arial, sans-serif',
            category: 'standard',
            artistic: false
        },
        {
            id: 'vietnamese-clean',
            label: 'Không chân tiếng Việt rõ nét',
            css: '"Noto Sans", "Segoe UI", Roboto, "Helvetica Neue", Arial, sans-serif',
            category: 'standard',
            artistic: false
        },
        {
            id: 'cjk-blend',
            label: 'Việt – Hoa song ngữ (Noto / YaHei)',
            css: '"Noto Sans", "PingFang SC", "Microsoft YaHei", "Segoe UI", sans-serif',
            category: 'standard',
            artistic: false
        },
        {
            id: 'serif-cinema',
            label: 'Có chân điện ảnh (Serif)',
            css: '"Noto Serif", Georgia, "Times New Roman", serif',
            category: 'standard',
            artistic: false
        },
        {
            id: 'monospace-sub',
            label: 'Đều khoảng cách (Monospace)',
            css: '"JetBrains Mono", Consolas, "Courier New", monospace',
            category: 'standard',
            artistic: false
        },
        {
            id: 'calligraphy-vn',
            label: 'Thư pháp Việt (Charm)',
            css: '"Charm", "Noto Serif", Georgia, cursive',
            fontFaceFamily: 'Charm',
            category: 'calligraphy',
            artistic: true
        },
        {
            id: 'classical-east',
            label: 'Cổ trang điện ảnh (Philosopher)',
            css: '"Philosopher", "Noto Serif", Georgia, serif',
            fontFaceFamily: 'Philosopher',
            category: 'classical',
            artistic: true
        },
        {
            id: 'handwriting-vn',
            label: 'Viết tay tiếng Việt (Mali)',
            css: '"Mali", "Segoe UI", "Noto Sans", cursive',
            fontFaceFamily: 'Mali',
            category: 'handwriting',
            artistic: true
        },
        {
            id: 'poetry-serif',
            label: 'Thơ ca cổ điển (Cormorant Garamond)',
            css: '"Cormorant Garamond", "Noto Serif", Georgia, serif',
            fontFaceFamily: 'Cormorant Garamond',
            category: 'poetry',
            artistic: true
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
                lineHeight: null,
                bold: false,
                italic: false,
                underline: false,
                color: '#ffffff',
                backgroundColor: '#000000',
                backgroundOpacity: 55,
                shadowMode: 'soft',
                authorLock: false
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
                lineHeight: null,
                bold: true,
                italic: false,
                underline: false,
                color: '#ffffff',
                backgroundColor: '#000000',
                backgroundOpacity: 0,
                shadowMode: 'outline',
                authorLock: false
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
                lineHeight: null,
                bold: false,
                italic: false,
                underline: false,
                color: '#ffffff',
                backgroundColor: '#0b0e14',
                backgroundOpacity: 82,
                shadowMode: 'soft',
                authorLock: false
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
                lineHeight: null,
                bold: true,
                italic: false,
                underline: false,
                color: '#fff9db',
                backgroundColor: '#000000',
                backgroundOpacity: 75,
                shadowMode: 'outline',
                authorLock: false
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

    function normalizeLineHeight(value) {
        if (value === null || value === undefined || value === '') return null;
        var num = Number(value);
        if (!Number.isFinite(num)) return null;
        if (num < LINE_HEIGHT_BOUNDS.min) num = LINE_HEIGHT_BOUNDS.min;
        if (num > LINE_HEIGHT_BOUNDS.max) num = LINE_HEIGHT_BOUNDS.max;
        return Math.round(num * 100) / 100;
    }

    function formatLineHeightNumber(num) {
        var norm = normalizeLineHeight(num);
        if (norm === null) return '';
        return String(Number(norm.toFixed(2)));
    }

    function getFontStackById(id) {
        for (var i = 0; i < FONT_STACKS.length; i++) {
            if (FONT_STACKS[i].id === id) return FONT_STACKS[i];
        }
        return FONT_STACKS[0];
    }

    function isArtisticFontId(id) {
        if (typeof id !== 'string') return false;
        for (var i = 0; i < FONT_STACKS.length; i++) {
            if (FONT_STACKS[i].id === id) {
                return FONT_STACKS[i].artistic === true;
            }
        }
        return false;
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

    function normalizeEffectDurationMs(value) {
        if (typeof value !== 'number' || !Number.isFinite(value)) return null;
        if (!Number.isInteger(value)) return null;
        if (value < EFFECT_BOUNDS.minMs || value > EFFECT_BOUNDS.maxMs) return null;
        return value;
    }

    function createDefaultEffect() {
        return {
            fadeInMs: 0,
            fadeOutMs: 0
        };
    }

    function deriveEffectMode(fadeInMs, fadeOutMs) {
        var fi = (typeof fadeInMs === 'number' && Number.isFinite(fadeInMs) && fadeInMs > 0) ? Math.round(fadeInMs) : 0;
        var fo = (typeof fadeOutMs === 'number' && Number.isFinite(fadeOutMs) && fadeOutMs > 0) ? Math.round(fadeOutMs) : 0;
        if (fi > 0 && fo > 0) return EFFECT_MODES.FADE_IN_OUT;
        if (fi > 0) return EFFECT_MODES.FADE_IN;
        if (fo > 0) return EFFECT_MODES.FADE_OUT;
        return EFFECT_MODES.NONE;
    }

    function createDefaultFormattingState() {
        return {
            presetId: 'none',
            trackStyleActive: false,
            trackStyle: createDefaultStyle(),
            trackPlacement: createDefaultPlacement(),
            trackEffect: createDefaultEffect(),
            cueOverrides: {} // keyed by cue.index (0-based): { style?: PartialStyle, placement?: PartialPlacement, effect?: PartialEffect, lines?: string[] }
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
        if (joined.indexOf('<c.kl-') !== 0) {
            return { lines: rawLines.slice(), managedClassIndex: null, managedLockState: null };
        }
        var exactClassTag = 'kl-c' + cueIndex;
        var exactRe = new RegExp('^<c\\.' + exactClassTag + '(?:\\.(kl-lock|kl-ul|kl-tr))?>([\\s\\S]*)<\\/c>$');
        var exactMatch = exactRe.exec(joined);
        if (exactMatch) {
            return {
                lines: exactMatch[2].split('\n'),
                managedClassIndex: cueIndex,
                managedLockState: exactMatch[1] === 'kl-lock' ? 'locked' : (exactMatch[1] === 'kl-ul' ? 'unlocked' : null)
            };
        }
        var anyManagedRe = /^<c\.kl-c(\d+)(?:\.(kl-lock|kl-ul|kl-tr))?>([\s\S]*)<\/c>$/;
        var anyMatch = anyManagedRe.exec(joined);
        if (anyMatch) {
            return {
                lines: anyMatch[3].split('\n'),
                managedClassIndex: parseInt(anyMatch[1], 10),
                managedLockState: anyMatch[2] === 'kl-lock' ? 'locked' : (anyMatch[2] === 'kl-ul' ? 'unlocked' : null)
            };
        }
        var roleOnlyRe = /^<c\.(kl-lock|kl-ul|kl-tr)>([\s\S]*)<\/c>$/;
        var roleOnlyMatch = roleOnlyRe.exec(joined);
        if (roleOnlyMatch) {
            return {
                lines: roleOnlyMatch[2].split('\n'),
                managedClassIndex: null,
                managedLockState: roleOnlyMatch[1] === 'kl-lock' ? 'locked' : (roleOnlyMatch[1] === 'kl-ul' ? 'unlocked' : null)
            };
        }
        return { lines: rawLines.slice(), managedClassIndex: null, managedLockState: null };
    }

    function stripStyleTagsForDialogueComparison(text) {
        // Removes ONLY our managed outer per-cue wrapper (<c.kl-cN>, <c.kl-cN.kl-lock>,
        // <c.kl-cN.kl-ul>, <c.kl-cN.kl-tr>, <c.kl-lock>, <c.kl-ul>, <c.kl-tr>) and normalizes whitespace.
        // Preserves supported inline WebVTT tags (<b>, <i>, <u>, <c.foreign>) verbatim so neither
        // dialogue words nor existing inline markup can be silently lost or altered.
        var str = String(text || '');
        var trimmed = str.trim();
        if (trimmed.indexOf('<c.kl-') === 0) {
            var outerManaged = /^<c\.(?:kl-c\d+(?:\.(?:kl-lock|kl-ul|kl-tr))?|kl-lock|kl-ul|kl-tr)>([\s\S]*)<\/c>$/.exec(trimmed);
            if (outerManaged) {
                str = outerManaged[1];
            }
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
        if (decls['line-height']) {
            var lhRawFull = String(decls['line-height']).trim().toLowerCase();
            if (lhRawFull === 'normal') {
                base.lineHeight = null;
            } else {
                var lhMatch = /^(\d+(?:\.\d+)?)$/.exec(lhRawFull);
                if (lhMatch) {
                    var parsedLh = parseFloat(lhMatch[1]);
                    if (Number.isFinite(parsedLh) && parsedLh >= LINE_HEIGHT_BOUNDS.min && parsedLh <= LINE_HEIGHT_BOUNDS.max) {
                        base.lineHeight = normalizeLineHeight(parsedLh);
                    }
                }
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
        if (decls['line-height']) {
            var lhRawPartial = String(decls['line-height']).trim().toLowerCase();
            if (lhRawPartial === 'normal') {
                partial.lineHeight = null;
            } else {
                var lhMatch = /^(\d+(?:\.\d+)?)$/.exec(lhRawPartial);
                if (lhMatch) {
                    var parsedLh = parseFloat(lhMatch[1]);
                    if (Number.isFinite(parsedLh) && parsedLh >= LINE_HEIGHT_BOUNDS.min && parsedLh <= LINE_HEIGHT_BOUNDS.max) {
                        partial.lineHeight = normalizeLineHeight(parsedLh);
                    }
                }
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

    function encodeCompactIndexRangeParts(indices) {
        if (!Array.isArray(indices) || indices.length === 0) return [];
        var sorted = indices.slice().sort(function (a, b) { return a - b; });
        var parts = [];
        var start = sorted[0];
        var prev = sorted[0];
        for (var i = 1; i < sorted.length; i++) {
            var cur = sorted[i];
            if (cur === prev) continue;
            if (cur === prev + 1) {
                prev = cur;
            } else {
                parts.push(start === prev ? String(start) : (start + '-' + prev));
                start = cur;
                prev = cur;
            }
        }
        parts.push(start === prev ? String(start) : (start + '-' + prev));
        return parts;
    }

    function encodeCompactIndexRanges(indices) {
        return encodeCompactIndexRangeParts(indices).join(',');
    }

    function encodeBoundedIndexRangeChunks(indices, maxRangeChars) {
        var parts = encodeCompactIndexRangeParts(indices);
        if (parts.length === 0) return [];
        var limit = (typeof maxRangeChars === 'number' && maxRangeChars >= 32) ? Math.floor(maxRangeChars) : 900;
        var chunks = [];
        var current = '';
        for (var i = 0; i < parts.length; i++) {
            var part = parts[i];
            if (!current) {
                current = part;
            } else if ((current.length + 1 + part.length) <= limit) {
                current += ',' + part;
            } else {
                chunks.push(current);
                current = part;
            }
        }
        if (current) chunks.push(current);
        return chunks;
    }

    function decodeCompactIndexRanges(raw, maxIndexLimit) {
        var result = Object.create(null);
        if (typeof raw !== 'string' || !raw.trim()) return result;
        var limit = typeof maxIndexLimit === 'number' && maxIndexLimit > 0 ? maxIndexLimit : 20000;
        var tokens = raw.trim().split(',');
        var maxTokens = Math.max(5000, limit);
        if (tokens.length > maxTokens) return result;
        var count = 0;
        for (var i = 0; i < tokens.length; i++) {
            var tok = tokens[i].trim();
            if (!tok) continue;
            var rangeMatch = /^(\d+)(?:-(\d+))?$/.exec(tok);
            if (!rangeMatch) continue;
            var a = parseInt(rangeMatch[1], 10);
            var b = rangeMatch[2] !== undefined ? parseInt(rangeMatch[2], 10) : a;
            if (!Number.isFinite(a) || !Number.isFinite(b) || a < 0 || b < a) continue;
            var end = Math.min(b, limit);
            for (var idx = a; idx <= end; idx++) {
                result[idx] = true;
                count++;
                if (count > limit) return result;
            }
        }
        return result;
    }

    function isRootScaffoldingDecls(rootRuleDecls, hasRoleRules) {
        if (!rootRuleDecls || !hasRoleRules) return false;
        var keys = Object.keys(rootRuleDecls);
        if (keys.length === 0) return false;
        for (var i = 0; i < keys.length; i++) {
            var k = keys[i];
            var v = String(rootRuleDecls[k] || '').trim().toLowerCase();
            if (k === 'background-color' && v === 'transparent') continue;
            if (k === 'line-height' && v === '0.9') continue;
            return false;
        }
        return true;
    }

    function extractManagedStyleBlock(styleLines) {
        var text = styleLines.join('\n');
        var markerLine = '';
        for (var mli = 0; mli < styleLines.length; mli++) {
            if (styleLines[mli].indexOf(MANAGED_STYLE_MARKER_PREFIX) >= 0) {
                markerLine = styleLines[mli];
                break;
            }
        }
        var hasTrackLockFlag = /\btrack-lock=1\b/.test(markerLine);
        var hasTrackStyleFlag = /\btrack-style=1\b/.test(markerLine);
        var explicitLockMatch = /\bcue-lock=([0-9,-]+)/.exec(markerLine);
        var explicitUnlockMatch = /\bcue-ul=([0-9,-]+)/.exec(markerLine);
        var result = {
            trackStyle: null,
            trackStyleActive: false,
            trackLocked: hasTrackLockFlag,
            explicitLockedIndices: explicitLockMatch ? decodeCompactIndexRanges(explicitLockMatch[1], 20000) : null,
            explicitUnlockedIndices: explicitUnlockMatch ? decodeCompactIndexRanges(explicitUnlockMatch[1], 20000) : null,
            cueStyles: {}
        };
        var ruleRe = /::cue(?:\(\.(kl-c(\d+)|kl-ul|kl-lock|kl-tr)\))?\s*\{([^}]*)\}/g;
        var match;
        var rootRuleDecls = null;
        var ulRuleDecls = null;
        var lockRuleDecls = null;
        var trRuleDecls = null;
        while ((match = ruleRe.exec(text)) !== null) {
            var selectorToken = match[1];
            var cueIdxStr = match[2];
            var decls = parseCssDeclarations(match[3]);
            if (selectorToken === undefined) {
                rootRuleDecls = decls;
            } else if (selectorToken === 'kl-ul') {
                ulRuleDecls = decls;
            } else if (selectorToken === 'kl-lock') {
                lockRuleDecls = decls;
            } else if (selectorToken === 'kl-tr') {
                trRuleDecls = decls;
            } else if (cueIdxStr !== undefined) {
                var idx = parseInt(cueIdxStr, 10);
                result.cueStyles[idx] = extractPartialStyleFromDeclarations(decls);
            }
        }

        // Legacy H1-H7A managed STYLE puts full trackStyle directly on ::cue { ... }.
        // H7B lock-aware managed STYLE puts scaffolding (transparent backdrop and/or 0.9 compact strut)
        // on ::cue and trackStyle on ::cue(.kl-ul) / ::cue(.kl-lock).
        // Unlocked tracks with per-cue line-height resets isolate track line-height on ::cue(.kl-tr)
        // so Chromium's root ::cue strut does not defeat ::cue(.kl-cN) { line-height: normal }.
        var rootKeys = rootRuleDecls ? Object.keys(rootRuleDecls) : [];
        var hasRoleRules = !!(ulRuleDecls || lockRuleDecls || trRuleDecls);
        var isRootScaffolding = isRootScaffoldingDecls(rootRuleDecls, hasRoleRules);

        if (rootRuleDecls && rootKeys.length > 0 && !isRootScaffolding) {
            var mergedTrackDecls = Object.assign({}, rootRuleDecls);
            if (trRuleDecls && trRuleDecls['line-height'] !== undefined) {
                mergedTrackDecls['line-height'] = trRuleDecls['line-height'];
            }
            result.trackStyle = extractStyleFromDeclarations(mergedTrackDecls, createDefaultStyle());
            result.trackStyle.authorLock = hasTrackLockFlag;
            result.trackStyleActive = true;
        } else if (hasTrackStyleFlag) {
            var sourceDecls = (ulRuleDecls && ulRuleDecls['font-family'])
                ? ulRuleDecls
                : (lockRuleDecls || {});
            result.trackStyle = extractStyleFromDeclarations(sourceDecls, createDefaultStyle());
            result.trackStyle.authorLock = hasTrackLockFlag;
            result.trackStyleActive = true;
        } else if (hasTrackLockFlag) {
            result.trackStyle = lockRuleDecls
                ? extractStyleFromDeclarations(lockRuleDecls, createDefaultStyle())
                : createDefaultStyle();
            result.trackStyle.authorLock = true;
            result.trackStyleActive = false;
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
        var parsedManagedEffects = null;
        var managedEffectsWarnings = [];
        var hasManagedLayerIntent = false;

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
                var isManagedLayerIntent = blockLines.length === 1 && headTrim === MANAGED_LAYER_INTENT_MARKER;
                if (isManagedLayerIntent) {
                    hasManagedLayerIntent = true;
                    blocks.push({ kind: 'NOTE', lines: blockLines, managed: true, managedLayerIntent: true });
                } else if (/^NOTE[ \t]+kiemlai-effects-v\d+(?:[ \t]|$)/.test(headTrim)) {
                    var parsedEffectsBlock = parseManagedEffectsNoteBlock(blockLines, managedEffectsWarnings);
                    if (parsedEffectsBlock && parsedEffectsBlock.supported) {
                        parsedManagedEffects = mergeParsedManagedEffects(parsedManagedEffects, parsedEffectsBlock);
                        blocks.push({ kind: 'NOTE', lines: blockLines, managed: true, managedEffects: true });
                    } else {
                        blocks.push({ kind: 'NOTE', lines: blockLines });
                    }
                } else {
                    blocks.push({ kind: 'NOTE', lines: blockLines });
                }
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
                var isManaged = blockLines.join('\n').indexOf(MANAGED_STYLE_MARKER_PREFIX) >= 0;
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
                managedClassIndex: stripped.managedClassIndex,
                managedLockState: stripped.managedLockState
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
            parsedManagedEffects: parsedManagedEffects,
            managedEffectsWarnings: managedEffectsWarnings,
            hasManagedLayerIntent: hasManagedLayerIntent,
            rawText: rawText
        };
    }

    function parseEffectDirectivePairs(tokens, startIndex, warningsOut, rawLine) {
        var partial = {};
        var seen = {};
        var hasAny = false;
        for (var i = startIndex; i < tokens.length; i++) {
            var tok = tokens[i];
            if (!tok) continue;
            var m = /^(fadeIn|fadeOut)=(\d+)$/.exec(tok);
            if (!m) {
                if (warningsOut) warningsOut.push({ code: 'MALFORMED_EFFECT_TOKEN', token: tok, line: rawLine });
                return null;
            }
            var fieldKey = m[1] === 'fadeIn' ? 'fadeInMs' : 'fadeOutMs';
            if (seen[fieldKey]) {
                if (warningsOut) warningsOut.push({ code: 'DUPLICATE_EFFECT_TOKEN', token: tok, line: rawLine });
                return null;
            }
            var parsedNum = parseInt(m[2], 10);
            var norm = normalizeEffectDurationMs(parsedNum);
            if (norm === null) {
                if (warningsOut) warningsOut.push({ code: 'OUT_OF_RANGE_EFFECT_DURATION', token: tok, line: rawLine });
                return null;
            }
            seen[fieldKey] = true;
            partial[fieldKey] = norm;
            hasAny = true;
        }
        return hasAny ? partial : null;
    }

    function parseManagedEffectsNoteBlock(blockLines, warningsOut) {
        if (!Array.isArray(blockLines) || blockLines.length === 0) return null;
        var headTrim = String(blockLines[0] || '').trim();
        var headMatch = MANAGED_EFFECTS_HEADER_RE.exec(headTrim);
        if (!headMatch) {
            if (/^NOTE[ \t]+kiemlai-effects-v\d+/.test(headTrim)) {
                if (warningsOut) warningsOut.push({ code: 'MALFORMED_EFFECTS_HEADER', line: headTrim });
            }
            return { recognized: true, supported: false, version: null };
        }
        var version = parseInt(headMatch[1], 10);
        if (version !== 1) {
            if (warningsOut) warningsOut.push({ code: 'UNSUPPORTED_EFFECTS_VERSION', version: version, line: headTrim });
            return { recognized: true, supported: false, version: version };
        }

        var trackEffect = null;
        var cueEffects = {};
        for (var i = 1; i < blockLines.length; i++) {
            var rawLine = String(blockLines[i] || '');
            var trimmed = rawLine.trim();
            if (!trimmed) continue;
            if (trimmed.indexOf('-->') >= 0 || /[\0\r\n]/.test(rawLine)
                || UNSAFE_PAYLOAD_RE.test(trimmed) || UNSAFE_STYLE_RE.test(trimmed)) {
                if (warningsOut) warningsOut.push({ code: 'UNSAFE_EFFECT_LINE', line: trimmed });
                continue;
            }
            var tokens = trimmed.split(/[ \t]+/);
            var kind = tokens[0];
            if (kind === 'track') {
                var parsedTrack = parseEffectDirectivePairs(tokens, 1, warningsOut, trimmed);
                if (!parsedTrack) continue;
                trackEffect = Object.assign(trackEffect || {}, parsedTrack);
            } else if (kind === 'cue') {
                if (tokens.length < 3 || !/^\d+(?:-\d+)?(?:,\d+(?:-\d+)?)*$/.test(tokens[1])) {
                    if (warningsOut) warningsOut.push({ code: 'MALFORMED_CUE_EFFECT_RANGE', line: trimmed });
                    continue;
                }
                var parsedCueEffect = parseEffectDirectivePairs(tokens, 2, warningsOut, trimmed);
                if (!parsedCueEffect) continue;
                var idxMap = decodeCompactIndexRanges(tokens[1], 25000);
                var idxKeys = Object.keys(idxMap);
                for (var k = 0; k < idxKeys.length; k++) {
                    var cIdx = parseInt(idxKeys[k], 10);
                    if (!Number.isInteger(cIdx) || cIdx < 0) continue;
                    cueEffects[cIdx] = Object.assign(cueEffects[cIdx] || {}, parsedCueEffect);
                }
            } else {
                if (warningsOut) warningsOut.push({ code: 'UNKNOWN_EFFECT_DIRECTIVE', line: trimmed });
            }
        }

        return {
            recognized: true,
            supported: true,
            version: 1,
            trackEffect: trackEffect,
            cueEffects: cueEffects
        };
    }

    function mergeParsedManagedEffects(base, next) {
        if (!next || !next.supported) return base;
        var merged = base ? {
            version: 1,
            trackEffect: base.trackEffect ? Object.assign({}, base.trackEffect) : null,
            cueEffects: clonePlain(base.cueEffects || {})
        } : {
            version: 1,
            trackEffect: null,
            cueEffects: {}
        };
        if (next.trackEffect) {
            merged.trackEffect = Object.assign(merged.trackEffect || {}, next.trackEffect);
        }
        if (next.cueEffects) {
            var keys = Object.keys(next.cueEffects);
            for (var i = 0; i < keys.length; i++) {
                var k = keys[i];
                merged.cueEffects[k] = Object.assign(merged.cueEffects[k] || {}, next.cueEffects[k]);
            }
        }
        return merged;
    }

    function buildManagedEffectsDirectiveLines(formattingState, orderedCues) {
        var state = formattingState || {};
        var trackRaw = state.trackEffect || {};
        var trackIn = normalizeEffectDurationMs(trackRaw.fadeInMs);
        var trackOut = normalizeEffectDurationMs(trackRaw.fadeOutMs);
        var trackFadeIn = trackIn !== null ? trackIn : 0;
        var trackFadeOut = trackOut !== null ? trackOut : 0;

        var lines = [];
        if (trackFadeIn > 0 || trackFadeOut > 0) {
            var tParts = ['track'];
            if (trackFadeIn > 0) tParts.push('fadeIn=' + trackFadeIn);
            if (trackFadeOut > 0) tParts.push('fadeOut=' + trackFadeOut);
            lines.push(tParts.join(' '));
        }

        var cueList = Array.isArray(orderedCues) ? orderedCues : [];
        var groupsBySpec = Object.create(null);
        var groupSpecsOrder = [];
        for (var i = 0; i < cueList.length; i++) {
            var ov = resolveCueOverride(state, cueList[i], i);
            if (!ov || !ov.effect || typeof ov.effect !== 'object') continue;
            var cParts = [];
            if (Object.prototype.hasOwnProperty.call(ov.effect, 'fadeInMs') && ov.effect.fadeInMs !== undefined) {
                var fi = normalizeEffectDurationMs(ov.effect.fadeInMs);
                if (fi !== null) cParts.push('fadeIn=' + fi);
            }
            if (Object.prototype.hasOwnProperty.call(ov.effect, 'fadeOutMs') && ov.effect.fadeOutMs !== undefined) {
                var fo = normalizeEffectDurationMs(ov.effect.fadeOutMs);
                if (fo !== null) cParts.push('fadeOut=' + fo);
            }
            if (cParts.length === 0) continue;
            var spec = cParts.join(' ');
            if (!groupsBySpec[spec]) {
                groupsBySpec[spec] = [];
                groupSpecsOrder.push(spec);
            }
            groupsBySpec[spec].push(i);
        }

        for (var g = 0; g < groupSpecsOrder.length; g++) {
            var gSpec = groupSpecsOrder[g];
            // Reserve space for 'cue ' + ' ' + gSpec so every emitted line stays <= MAX_MANAGED_EFFECTS_LINE_CHARS
            var maxRangeChars = Math.max(64, MAX_MANAGED_EFFECTS_LINE_CHARS - (5 + gSpec.length));
            var rangeChunks = encodeBoundedIndexRangeChunks(groupsBySpec[gSpec], maxRangeChars);
            for (var c = 0; c < rangeChunks.length; c++) {
                lines.push('cue ' + rangeChunks[c] + ' ' + gSpec);
            }
        }

        return lines;
    }

    function buildManagedEffectsNoteBlocks(formattingState, orderedCues) {
        var directiveLines = buildManagedEffectsDirectiveLines(formattingState, orderedCues);
        if (directiveLines.length === 0) {
            return [];
        }
        var maxDirectivesPerBlock = Math.max(1, MAX_MANAGED_EFFECTS_BLOCK_LINES - 1);
        var blocks = [];
        for (var start = 0; start < directiveLines.length; start += maxDirectivesPerBlock) {
            blocks.push([MANAGED_EFFECTS_NOTE_HEADER].concat(directiveLines.slice(start, start + maxDirectivesPerBlock)));
        }
        return blocks;
    }

    function buildManagedEffectsNoteLines(formattingState, orderedCues) {
        var directiveLines = buildManagedEffectsDirectiveLines(formattingState, orderedCues);
        if (directiveLines.length === 0) {
            return null;
        }
        return [MANAGED_EFFECTS_NOTE_HEADER].concat(directiveLines);
    }

    function deriveInitialFormattingState(parsedDoc) {
        var state = createDefaultFormattingState();
        if (!parsedDoc) return state;

        if (parsedDoc.parsedManagedStyle) {
            var trackLocked = Boolean(parsedDoc.parsedManagedStyle.trackLocked);
            if (parsedDoc.parsedManagedStyle.trackStyle) {
                state.trackStyle = clonePlain(parsedDoc.parsedManagedStyle.trackStyle);
                state.trackStyle.authorLock = trackLocked;
                if (parsedDoc.parsedManagedStyle.trackStyleActive) {
                    state.trackStyleActive = true;
                    state.presetId = 'custom';
                }
            } else if (trackLocked) {
                state.trackStyle.authorLock = true;
            }
            var cueStyles = parsedDoc.parsedManagedStyle.cueStyles || {};
            var explicitLockedMap = parsedDoc.parsedManagedStyle.explicitLockedIndices || null;
            var explicitUnlockedMap = parsedDoc.parsedManagedStyle.explicitUnlockedIndices || null;
            var cues = Array.isArray(parsedDoc.cues) ? parsedDoc.cues : [];
            var assignedIndices = {};
            for (var i = 0; i < cues.length; i++) {
                var cue = cues[i];
                var classIdx = cue.managedClassIndex != null ? cue.managedClassIndex : cue.index;
                var restoredStyle = null;
                if (cueStyles[classIdx] && Object.keys(cueStyles[classIdx]).length > 0) {
                    restoredStyle = clonePlain(cueStyles[classIdx]);
                    assignedIndices[classIdx] = true;
                }
                if (explicitLockedMap && explicitLockedMap[cue.index]) {
                    restoredStyle = restoredStyle || {};
                    restoredStyle.authorLock = true;
                } else if (explicitUnlockedMap && explicitUnlockedMap[cue.index]) {
                    restoredStyle = restoredStyle || {};
                    restoredStyle.authorLock = false;
                } else if (cue.managedLockState === 'locked' && !trackLocked) {
                    restoredStyle = restoredStyle || {};
                    restoredStyle.authorLock = true;
                } else if (cue.managedLockState === 'unlocked' && trackLocked) {
                    restoredStyle = restoredStyle || {};
                    restoredStyle.authorLock = false;
                }
                if (restoredStyle && Object.keys(restoredStyle).length > 0) {
                    state.cueOverrides[cue.index] = state.cueOverrides[cue.index] || {};
                    state.cueOverrides[cue.index].style = restoredStyle;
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

        // Restore managed fade effects (NOTE kiemlai-effects-v1) safely within actual cue count bounds
        if (parsedDoc.parsedManagedEffects) {
            var pme = parsedDoc.parsedManagedEffects;
            if (pme.trackEffect) {
                var tIn = normalizeEffectDurationMs(pme.trackEffect.fadeInMs);
                var tOut = normalizeEffectDurationMs(pme.trackEffect.fadeOutMs);
                state.trackEffect = {
                    fadeInMs: tIn !== null ? tIn : 0,
                    fadeOutMs: tOut !== null ? tOut : 0
                };
            }
            var cueEffMap = pme.cueEffects || {};
            var cueCount = Array.isArray(parsedDoc.cues) ? parsedDoc.cues.length : 0;
            var effKeys = Object.keys(cueEffMap);
            for (var ei = 0; ei < effKeys.length; ei++) {
                var eIdx = parseInt(effKeys[ei], 10);
                if (!Number.isInteger(eIdx) || eIdx < 0 || eIdx >= cueCount) continue;
                var rawCe = cueEffMap[effKeys[ei]];
                if (!rawCe || typeof rawCe !== 'object') continue;
                var cleanCe = {};
                if (Object.prototype.hasOwnProperty.call(rawCe, 'fadeInMs')) {
                    var cIn = normalizeEffectDurationMs(rawCe.fadeInMs);
                    if (cIn !== null) cleanCe.fadeInMs = cIn;
                }
                if (Object.prototype.hasOwnProperty.call(rawCe, 'fadeOutMs')) {
                    var cOut = normalizeEffectDurationMs(rawCe.fadeOutMs);
                    if (cOut !== null) cleanCe.fadeOutMs = cOut;
                }
                if (Object.keys(cleanCe).length > 0) {
                    state.cueOverrides[eIdx] = state.cueOverrides[eIdx] || {};
                    state.cueOverrides[eIdx].effect = cleanCe;
                }
            }
        }

        // Preserve any existing placement settings on cues without overwriting unless user explicitly edits them
        return state;
    }

    function buildCssDeclarationLines(styleObj, opts) {
        var s = styleObj || createDefaultStyle();
        var options = opts || {};
        var stack = getFontStackById(s.fontFamilyId);
        var sizePct = clampNumber(s.fontSizePercent, 70, 160, 100);
        var color = normalizeHexColor(s.color, '#ffffff');
        var bgCss = hexToRgba(s.backgroundColor, s.backgroundOpacity);
        var shadow = SHADOW_MODES[s.shadowMode] ? SHADOW_MODES[s.shadowMode].css : SHADOW_MODES.soft.css;

        var lines = [
            '  font-family: ' + stack.css + ';',
            '  font-size: ' + sizePct + '%;',
            '  font-weight: ' + (s.bold ? '700' : '400') + ';',
            '  font-style: ' + (s.italic ? 'italic' : 'normal') + ';',
            '  text-decoration: ' + (s.underline ? 'underline' : 'none') + ';',
            '  color: ' + color + ';',
            '  background-color: ' + bgCss + ';',
            '  text-shadow: ' + shadow + ';'
        ];
        if (options.rootCompactStrut) {
            lines.push('  line-height: 0.9;');
        } else if (!options.omitLineHeight) {
            if (s.lineHeight !== null && s.lineHeight !== undefined) {
                var lhStr = formatLineHeightNumber(s.lineHeight);
                if (lhStr) {
                    lines.push('  line-height: ' + lhStr + ';');
                }
            } else if (options.explicitNormalLineHeight) {
                lines.push('  line-height: normal;');
            }
        }
        return lines;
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
        if (s.lineHeight === null) {
            lines.push('  line-height: normal;');
        } else if (s.lineHeight !== undefined) {
            var lhStr = formatLineHeightNumber(s.lineHeight);
            if (lhStr) {
                lines.push('  line-height: ' + lhStr + ';');
            }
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

    function resolveEffectiveCueLock(formattingState, cueOverride) {
        if (cueOverride && cueOverride.style && typeof cueOverride.style.authorLock === 'boolean') {
            return cueOverride.style.authorLock;
        }
        return Boolean(formattingState && formattingState.trackStyle && formattingState.trackStyle.authorLock);
    }

    function analyzeLockStateForSerialization(formattingState, orderedCues) {
        var emitTrack = !!(formattingState && formattingState.trackStyleActive);
        var trackLocked = Boolean(formattingState && formattingState.trackStyle && formattingState.trackStyle.authorLock);
        var trackLineHeight = normalizeLineHeight(formattingState && formattingState.trackStyle ? formattingState.trackStyle.lineHeight : null);
        var hasLockedCue = trackLocked;
        var hasUnlockedCue = false;
        var explicitLockedIndices = [];
        var explicitUnlockedIndices = [];
        var hasCueLineHeightReset = false;
        var hasCueSmallerThanTrackLh = false;
        var hasCueCompactLh = false;
        var hasAnyCompactEffectiveLh = !!(emitTrack && trackLineHeight !== null && trackLineHeight < 1.35);
        var cueMeta = [];
        if (Array.isArray(orderedCues)) {
            for (var i = 0; i < orderedCues.length; i++) {
                var ov = resolveCueOverride(formattingState, orderedCues[i], i);
                var locked = resolveEffectiveCueLock(formattingState, ov);
                if (locked) hasLockedCue = true;
                else hasUnlockedCue = true;
                var ovStyle = (ov && ov.style && typeof ov.style === 'object') ? ov.style : null;
                if (ovStyle && typeof ovStyle.authorLock === 'boolean') {
                    if (ovStyle.authorLock) explicitLockedIndices.push(i);
                    else explicitUnlockedIndices.push(i);
                }
                if (ovStyle && Object.prototype.hasOwnProperty.call(ovStyle, 'lineHeight') && ovStyle.lineHeight !== undefined) {
                    if (ovStyle.lineHeight === null) {
                        hasCueLineHeightReset = true;
                    } else {
                        var normCueLh = normalizeLineHeight(ovStyle.lineHeight);
                        if (normCueLh !== null) {
                            if (normCueLh < 1.35) {
                                hasCueCompactLh = true;
                                hasAnyCompactEffectiveLh = true;
                            }
                            if (trackLineHeight !== null && normCueLh < trackLineHeight) {
                                hasCueSmallerThanTrackLh = true;
                            }
                        }
                    }
                }
                var ovDecls = (ovStyle && Object.keys(ovStyle).length > 0)
                    ? buildPartialCssDeclarationLines(ovStyle)
                    : [];
                cueMeta.push({
                    idx: i,
                    locked: locked,
                    decls: ovDecls,
                    hasCssRule: ovDecls.length > 0
                });
            }
        }
        var needsUnlockedLineHeightWrapper = !hasLockedCue && (
            (emitTrack && trackLineHeight !== null && (hasCueLineHeightReset || hasCueSmallerThanTrackLh))
            || ((!emitTrack || trackLineHeight === null) && hasCueCompactLh)
        );
        var needsCompactRootStrut = (hasLockedCue || needsUnlockedLineHeightWrapper) && hasAnyCompactEffectiveLh;
        return {
            trackLocked: trackLocked,
            trackLineHeight: trackLineHeight,
            hasAnyLockedCue: hasLockedCue,
            hasUnlockedCue: hasUnlockedCue,
            explicitLockedIndices: explicitLockedIndices,
            explicitUnlockedIndices: explicitUnlockedIndices,
            hasExplicitLockIntent: explicitLockedIndices.length > 0 || explicitUnlockedIndices.length > 0,
            needsUnlockedLineHeightWrapper: needsUnlockedLineHeightWrapper,
            needsCompactRootStrut: needsCompactRootStrut,
            cueMeta: cueMeta
        };
    }

    function buildManagedStyleMarkerLine(trackLocked, trackStyleActive, hasAnyLockedCue, analysis) {
        var flags = [];
        if (hasAnyLockedCue && trackLocked) flags.push('track-lock=1');
        if (hasAnyLockedCue && trackStyleActive) flags.push('track-style=1');
        if (analysis && Array.isArray(analysis.explicitLockedIndices) && analysis.explicitLockedIndices.length > 0) {
            flags.push('cue-lock=' + encodeCompactIndexRanges(analysis.explicitLockedIndices));
        }
        if (analysis && Array.isArray(analysis.explicitUnlockedIndices) && analysis.explicitUnlockedIndices.length > 0) {
            flags.push('cue-ul=' + encodeCompactIndexRanges(analysis.explicitUnlockedIndices));
        }
        if (flags.length === 0) {
            return MANAGED_STYLE_MARKER;
        }
        return MANAGED_STYLE_MARKER_PREFIX + '; ' + flags.join('; ') + ' */';
    }

    function buildManagedStyleBlockLines(formattingState, cuesOrCount, lockAnalysis) {
        var emitTrack = !!(formattingState && formattingState.trackStyleActive);
        var trackLocked = Boolean(formattingState && formattingState.trackStyle && formattingState.trackStyle.authorLock);
        var analysis = lockAnalysis || (Array.isArray(cuesOrCount) ? analyzeLockStateForSerialization(formattingState, cuesOrCount) : null);
        var hasAnyLockedCue = analysis ? analysis.hasAnyLockedCue : trackLocked;
        var hasExplicitLockIntent = !!(analysis && analysis.hasExplicitLockIntent);
        var needsUnlockedLhWrapper = !!(analysis && analysis.needsUnlockedLineHeightWrapper);
        var needsCompactStrut = !!(analysis && analysis.needsCompactRootStrut);
        var cueRules = [];

        if (analysis) {
            for (var ai = 0; ai < analysis.cueMeta.length; ai++) {
                if (analysis.cueMeta[ai].hasCssRule) {
                    cueRules.push({ idx: analysis.cueMeta[ai].idx, decls: analysis.cueMeta[ai].decls });
                }
            }
        } else if (Array.isArray(cuesOrCount)) {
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
        // explicit track-wide, lock, explicit lock intent, or per-cue style edits.
        if (!emitTrack && !hasAnyLockedCue && !hasExplicitLockIntent && cueRules.length === 0) {
            return null;
        }
        var lines = ['STYLE', buildManagedStyleMarkerLine(trackLocked, emitTrack, hasAnyLockedCue, analysis)];
        if (hasAnyLockedCue) {
            // Keep outer ::cue box backdrop transparent so locked cues with backgroundOpacity: 0
            // never suffer background bleed from browser defaults or unlocked viewer rules.
            lines.push('::cue {');
            lines.push('  background-color: transparent;');
            if (needsCompactStrut) {
                lines.push('  line-height: 0.9;');
            }
            lines.push('}');
            var trackDeclsLocked = buildCssDeclarationLines(formattingState.trackStyle, {
                explicitNormalLineHeight: needsCompactStrut
            });
            if (emitTrack) {
                lines.push('::cue(.kl-ul) {');
                for (var u1 = 0; u1 < trackDeclsLocked.length; u1++) {
                    lines.push(trackDeclsLocked[u1]);
                }
                lines.push('}');
            } else if (!analysis || analysis.hasUnlockedCue) {
                lines.push('::cue(.kl-ul) {');
                lines.push('  background-color: rgba(0, 0, 0, 0.8);');
                if (needsCompactStrut) {
                    lines.push('  line-height: normal;');
                }
                lines.push('}');
            }
            lines.push('::cue(.kl-lock) {');
            for (var l1 = 0; l1 < trackDeclsLocked.length; l1++) {
                lines.push(trackDeclsLocked[l1]);
            }
            lines.push('}');
        } else if (needsUnlockedLhWrapper) {
            // Isolate track line-height onto ::cue(.kl-tr) so Chromium's root ::cue strut
            // never defeats ::cue(.kl-cN) { line-height: normal } or compact per-cue spacing.
            if (emitTrack) {
                lines.push('::cue {');
                var trackDeclsNoLh = buildCssDeclarationLines(formattingState.trackStyle, {
                    omitLineHeight: true,
                    rootCompactStrut: needsCompactStrut
                });
                for (var t1 = 0; t1 < trackDeclsNoLh.length; t1++) {
                    lines.push(trackDeclsNoLh[t1]);
                }
                lines.push('}');
            } else if (needsCompactStrut) {
                lines.push('::cue {');
                lines.push('  line-height: 0.9;');
                lines.push('}');
            }
            lines.push('::cue(.kl-tr) {');
            var trLhStr = (emitTrack && analysis && analysis.trackLineHeight !== null)
                ? formatLineHeightNumber(analysis.trackLineHeight)
                : '';
            lines.push('  line-height: ' + (trLhStr || 'normal') + ';');
            lines.push('}');
        } else if (emitTrack) {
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
            var origNotes = collectNonCueBlockTexts(expectedDoc.blocks, 'NOTE', true);
            var nextNotes = collectNonCueBlockTexts(reparsed.blocks, 'NOTE', true);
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

        // 3. Managed STYLE block (emitted ONLY when track-wide style, author lock, or per-cue style overrides are active)
        var lockAnalysis = analyzeLockStateForSerialization(state, orderedCues);
        var managedStyleLines = buildManagedStyleBlockLines(state, orderedCues, lockAnalysis);
        if (managedStyleLines && managedStyleLines.length > 0) {
            sections.push(managedStyleLines.join(nl));
        }

        // 3b. Managed independent-layer intent marker (standard WebVTT NOTE comment):
        // Emitted when the track already carries explicit independent-layer intent OR has any
        // authored placement (track or per-cue), so placement-only authored tracks without a
        // managed STYLE block remain reliably eligible for Public Watch independent rendering.
        var hasAuthoredPlacement = Boolean(
            state.trackPlacement && state.trackPlacement.preset && state.trackPlacement.preset !== 'default'
        );
        if (!hasAuthoredPlacement) {
            for (var pc = 0; pc < orderedCues.length; pc++) {
                var pcOv = resolveCueOverride(state, orderedCues[pc], pc);
                if (pcOv && pcOv.placement && pcOv.placement.preset && pcOv.placement.preset !== 'default') {
                    hasAuthoredPlacement = true;
                    break;
                }
            }
        }
        var docHadLayerIntent = Boolean(parsedDoc.hasManagedLayerIntent);
        if (!docHadLayerIntent && Array.isArray(parsedDoc.blocks)) {
            for (var bi2 = 0; bi2 < parsedDoc.blocks.length; bi2++) {
                var blk2 = parsedDoc.blocks[bi2];
                if (blk2 && blk2.kind === 'NOTE'
                    && (blk2.managedLayerIntent || (Array.isArray(blk2.lines) && blk2.lines.length === 1 && String(blk2.lines[0]).trim() === MANAGED_LAYER_INTENT_MARKER))) {
                    docHadLayerIntent = true;
                    break;
                }
            }
        }
        var managedEffectsBlocks = buildManagedEffectsNoteBlocks(state, orderedCues);
        var hasAuthoredEffects = managedEffectsBlocks.length > 0;
        if (docHadLayerIntent || hasAuthoredPlacement || hasAuthoredEffects) {
            sections.push(MANAGED_LAYER_INTENT_MARKER);
        }
        for (var eb = 0; eb < managedEffectsBlocks.length; eb++) {
            sections.push(managedEffectsBlocks[eb].join(nl));
        }

        // 4. Preserved NOTE blocks & CUE blocks in exact document order
        var overriddenCueCount = 0;
        var outCueIndex = 0;
        for (var j = 0; j < parsedDoc.blocks.length; j++) {
            var block = parsedDoc.blocks[j];
            if (block.kind === 'NOTE') {
                if (block.managedLayerIntent
                    || block.managedEffects
                    || (Array.isArray(block.lines) && block.lines.length === 1 && String(block.lines[0]).trim() === MANAGED_LAYER_INTENT_MARKER)
                    || (Array.isArray(block.lines) && block.lines.length > 0 && MANAGED_EFFECTS_HEADER_RE.test(String(block.lines[0]).trim()) && parseInt(MANAGED_EFFECTS_HEADER_RE.exec(String(block.lines[0]).trim())[1], 10) === 1)) {
                    continue;
                }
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
            if (ov && (ov.style || ov.placement || ov.effect || ov.lines)) {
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

            var cueMeta = lockAnalysis.cueMeta[currentOutIdx] || { locked: false, hasCssRule: false };
            if (payloadLines.length > 0) {
                if (lockAnalysis.hasAnyLockedCue) {
                    var lockSuffix = cueMeta.locked ? 'kl-lock' : 'kl-ul';
                    var classChain = cueMeta.hasCssRule
                        ? ('kl-c' + currentOutIdx + '.' + lockSuffix)
                        : lockSuffix;
                    cueLines.push('<c.' + classChain + '>' + payloadLines.join(nl) + '</c>');
                } else if (lockAnalysis.needsUnlockedLineHeightWrapper) {
                    var trClassChain = cueMeta.hasCssRule
                        ? ('kl-c' + currentOutIdx + '.kl-tr')
                        : 'kl-tr';
                    cueLines.push('<c.' + trClassChain + '>' + payloadLines.join(nl) + '</c>');
                } else if (cueMeta.hasCssRule) {
                    cueLines.push('<c.kl-c' + currentOutIdx + '>' + payloadLines.join(nl) + '</c>');
                } else {
                    for (var p = 0; p < payloadLines.length; p++) {
                        cueLines.push(payloadLines[p]);
                    }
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

    function resolveEffectiveCueStyle(formattingState, cue, cueIndex) {
        var def = createDefaultStyle();
        var trackBase = (formattingState && formattingState.trackStyle)
            ? Object.assign({}, def, clonePlain(formattingState.trackStyle))
            : def;
        trackBase.lineHeight = (trackBase.lineHeight !== undefined) ? trackBase.lineHeight : null;
        trackBase.authorLock = Boolean(trackBase.authorLock);
        if (!cue) return trackBase;
        var ov = resolveCueOverride(formattingState, cue, cueIndex);
        var merged = (ov && ov.style) ? Object.assign({}, trackBase, clonePlain(ov.style)) : trackBase;
        merged.lineHeight = (merged.lineHeight !== undefined) ? merged.lineHeight : null;
        merged.authorLock = Boolean(merged.authorLock);
        return merged;
    }

    function resolveEffectiveCueEffect(formattingState, cue, cueIndex) {
        var rawTrack = (formattingState && formattingState.trackEffect && typeof formattingState.trackEffect === 'object')
            ? formattingState.trackEffect
            : null;
        var tIn = rawTrack ? normalizeEffectDurationMs(rawTrack.fadeInMs) : null;
        var tOut = rawTrack ? normalizeEffectDurationMs(rawTrack.fadeOutMs) : null;
        var effIn = tIn !== null ? tIn : 0;
        var effOut = tOut !== null ? tOut : 0;
        var hasOverride = false;

        if (cue) {
            var ov = resolveCueOverride(formattingState, cue, cueIndex);
            if (ov && ov.effect && typeof ov.effect === 'object') {
                if (Object.prototype.hasOwnProperty.call(ov.effect, 'fadeInMs') && ov.effect.fadeInMs !== undefined) {
                    var cIn = normalizeEffectDurationMs(ov.effect.fadeInMs);
                    if (cIn !== null) {
                        effIn = cIn;
                        hasOverride = true;
                    }
                }
                if (Object.prototype.hasOwnProperty.call(ov.effect, 'fadeOutMs') && ov.effect.fadeOutMs !== undefined) {
                    var cOut = normalizeEffectDurationMs(ov.effect.fadeOutMs);
                    if (cOut !== null) {
                        effOut = cOut;
                        hasOverride = true;
                    }
                }
            }
        }

        return {
            fadeInMs: effIn,
            fadeOutMs: effOut,
            mode: deriveEffectMode(effIn, effOut),
            hasOverride: hasOverride
        };
    }

    /**
     * Authoritative shared placement resolver matching exact WebVTT serialization precedence:
     * original cue.settingsMap -> trackPlacement -> cuePlacementOverride.
     * Shared by EditingCore, Admin Studio, and ScreenSubtitleLayerRenderer (and future Public Watch).
     * Never mutates inputs and never fabricates coordinates for default/unsupported tokens.
     */
    function resolveEffectiveCuePlacement(cue, trackPlacement, cuePlacementOverride) {
        var eff = { preset: 'default', line: null, lineAlign: null, position: null, positionAlign: null, align: null, size: null };
        var cmp = { preset: 'default', line: null, lineAlign: null, position: null, positionAlign: null, align: null, size: null };
        var hasEffectiveLine = false;
        var effectiveLineIsAuto = false;
        var hasEffectivePosition = false;

        var settings = (cue && cue.settingsMap && typeof cue.settingsMap === 'object') ? cue.settingsMap : null;
        if (settings) {
            var hasAnyOriginal = false;

            if (settings.line !== undefined && settings.line !== null && String(settings.line).trim() !== '') {
                hasAnyOriginal = true;
                var rawLine = String(settings.line).trim();
                var commaIdx = rawLine.indexOf(',');
                var lineValPart = commaIdx >= 0 ? rawLine.slice(0, commaIdx).trim() : rawLine;
                var lineAlignPart = commaIdx >= 0 ? rawLine.slice(commaIdx + 1).trim() : '';
                if (lineValPart) {
                    hasEffectiveLine = true;
                    if (lineValPart.toLowerCase() === 'auto') {
                        effectiveLineIsAuto = true;
                        eff.line = null;
                        cmp.line = 'raw:auto';
                    } else {
                        var linePctMatch = /^(\d+(?:\.\d+)?)%$/.exec(lineValPart);
                        var linePct = linePctMatch ? parseFloat(linePctMatch[1]) : NaN;
                        if (Number.isFinite(linePct) && linePct >= PLACEMENT_BOUNDS.lineMin && linePct <= PLACEMENT_BOUNDS.lineMax) {
                            eff.line = normalizeDecimalPercent(linePct, PLACEMENT_BOUNDS.lineMin, PLACEMENT_BOUNDS.lineMax, 88);
                            cmp.line = eff.line;
                        } else {
                            eff.line = null;
                            cmp.line = 'raw:' + lineValPart;
                        }
                    }
                }
                if (lineAlignPart) {
                    var normOrigAlign = normalizeLineAlign(lineAlignPart);
                    if (normOrigAlign) {
                        eff.lineAlign = normOrigAlign;
                        cmp.lineAlign = normOrigAlign;
                    } else {
                        eff.lineAlign = null;
                        cmp.lineAlign = 'raw:' + lineAlignPart;
                    }
                }
            }

            if (settings.position !== undefined && settings.position !== null && String(settings.position).trim() !== '') {
                hasAnyOriginal = true;
                var rawPos = String(settings.position).trim();
                var posCommaIdx = rawPos.indexOf(',');
                var posValPart = posCommaIdx >= 0 ? rawPos.slice(0, posCommaIdx).trim() : rawPos;
                var posAlignPart = posCommaIdx >= 0 ? rawPos.slice(posCommaIdx + 1).trim() : '';
                if (posValPart) {
                    hasEffectivePosition = true;
                    var posPctMatch = /^(\d+(?:\.\d+)?)%$/.exec(posValPart);
                    var posPct = posPctMatch ? parseFloat(posPctMatch[1]) : NaN;
                    if (Number.isFinite(posPct) && posPct >= PLACEMENT_BOUNDS.positionMin && posPct <= PLACEMENT_BOUNDS.positionMax) {
                        eff.position = normalizeDecimalPercent(posPct, PLACEMENT_BOUNDS.positionMin, PLACEMENT_BOUNDS.positionMax, 50);
                        cmp.position = eff.position;
                    } else {
                        eff.position = null;
                        cmp.position = 'raw:' + posValPart;
                    }
                }
                if (posAlignPart) {
                    var normOrigPosAlign = normalizePositionAlign(posAlignPart);
                    if (normOrigPosAlign) {
                        eff.positionAlign = normOrigPosAlign;
                        cmp.positionAlign = normOrigPosAlign;
                    } else {
                        eff.positionAlign = null;
                        cmp.positionAlign = 'raw:' + posAlignPart;
                    }
                }
            }

            if (settings.size !== undefined && settings.size !== null && String(settings.size).trim() !== '') {
                hasAnyOriginal = true;
                var rawSize = String(settings.size).trim();
                var sizePctMatch = /^(\d+(?:\.\d+)?)%$/.exec(rawSize);
                var sizePct = sizePctMatch ? parseFloat(sizePctMatch[1]) : NaN;
                if (Number.isFinite(sizePct) && sizePct >= PLACEMENT_BOUNDS.sizeMin && sizePct <= PLACEMENT_BOUNDS.sizeMax) {
                    eff.size = normalizeDecimalPercent(sizePct, PLACEMENT_BOUNDS.sizeMin, PLACEMENT_BOUNDS.sizeMax, 88);
                    cmp.size = eff.size;
                } else {
                    eff.size = null;
                    cmp.size = 'raw:' + rawSize;
                }
            }

            if (settings.align !== undefined && settings.align !== null && String(settings.align).trim() !== '') {
                hasAnyOriginal = true;
                var rawAlign = String(settings.align).trim().toLowerCase();
                if (/^(?:start|center|end|left|right)$/.test(rawAlign)) {
                    eff.align = rawAlign;
                    cmp.align = rawAlign;
                } else {
                    eff.align = null;
                    cmp.align = 'raw:' + String(settings.align).trim();
                }
            }

            if (hasAnyOriginal) {
                eff.preset = 'custom';
                cmp.preset = 'custom';
            }
        }

        function applyLayer(p) {
            if (!p || typeof p !== 'object') return;
            var explicitLineAlign = normalizeLineAlign(p.lineAlign);
            var explicitPositionAlign = normalizePositionAlign(p.positionAlign);
            if (p.preset === 'default' && p.line == null && explicitLineAlign == null
                && p.position == null && explicitPositionAlign == null
                && p.align == null && p.size == null) {
                return;
            }
            var appliedField = false;
            if (p.line !== null && p.line !== undefined && p.line !== '') {
                var clampedLine = normalizeDecimalPercent(p.line, PLACEMENT_BOUNDS.lineMin, PLACEMENT_BOUNDS.lineMax, 88);
                var resolvedLineAlign = explicitLineAlign;
                if (!resolvedLineAlign) {
                    if (p.preset === 'top') resolvedLineAlign = 'start';
                    else if (p.preset === 'middle') resolvedLineAlign = 'center';
                    else resolvedLineAlign = 'end';
                }
                eff.line = clampedLine;
                cmp.line = clampedLine;
                eff.lineAlign = resolvedLineAlign;
                cmp.lineAlign = resolvedLineAlign;
                hasEffectiveLine = true;
                effectiveLineIsAuto = false;
                appliedField = true;
            } else if (explicitLineAlign && hasEffectiveLine && !effectiveLineIsAuto) {
                eff.lineAlign = explicitLineAlign;
                cmp.lineAlign = explicitLineAlign;
                appliedField = true;
            }
            if (p.position !== null && p.position !== undefined && p.position !== '') {
                var clampedPos = normalizeDecimalPercent(p.position, PLACEMENT_BOUNDS.positionMin, PLACEMENT_BOUNDS.positionMax, 50);
                eff.position = clampedPos;
                cmp.position = clampedPos;
                hasEffectivePosition = true;
                if (explicitPositionAlign) {
                    eff.positionAlign = explicitPositionAlign;
                    cmp.positionAlign = explicitPositionAlign;
                } else if (Object.prototype.hasOwnProperty.call(p, 'positionAlign') && p.positionAlign === null) {
                    eff.positionAlign = null;
                    cmp.positionAlign = null;
                }
                appliedField = true;
            } else if (explicitPositionAlign && hasEffectivePosition) {
                eff.positionAlign = explicitPositionAlign;
                cmp.positionAlign = explicitPositionAlign;
                appliedField = true;
            }
            if (p.size !== null && p.size !== undefined && p.size !== '') {
                var clampedSize = normalizeDecimalPercent(p.size, PLACEMENT_BOUNDS.sizeMin, PLACEMENT_BOUNDS.sizeMax, 88);
                eff.size = clampedSize;
                cmp.size = clampedSize;
                appliedField = true;
            }
            if (p.align && /^(?:start|center|end|left|right)$/.test(p.align)) {
                eff.align = p.align;
                cmp.align = p.align;
                appliedField = true;
            }
            if (typeof p.preset === 'string' && p.preset) {
                eff.preset = p.preset;
                cmp.preset = p.preset;
            } else if (appliedField) {
                eff.preset = 'custom';
                cmp.preset = 'custom';
            }
        }

        applyLayer(trackPlacement);
        applyLayer(cuePlacementOverride);

        return { placement: eff, compare: cmp };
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
        MANAGED_LAYER_INTENT_MARKER: MANAGED_LAYER_INTENT_MARKER,
        MANAGED_EFFECTS_NOTE_HEADER: MANAGED_EFFECTS_NOTE_HEADER,
        MAX_MANAGED_EFFECTS_LINE_CHARS: MAX_MANAGED_EFFECTS_LINE_CHARS,
        MAX_MANAGED_EFFECTS_BLOCK_LINES: MAX_MANAGED_EFFECTS_BLOCK_LINES,
        EFFECT_BOUNDS: EFFECT_BOUNDS,
        EFFECT_MODES: EFFECT_MODES,
        LINE_HEIGHT_BOUNDS: LINE_HEIGHT_BOUNDS,
        FONT_STACKS: FONT_STACKS,
        SHADOW_MODES: SHADOW_MODES,
        PLACEMENT_BOUNDS: PLACEMENT_BOUNDS,
        LINE_ALIGN_MODES: LINE_ALIGN_MODES,
        POSITION_ALIGN_MODES: POSITION_ALIGN_MODES,
        PLACEMENT_PRESETS: PLACEMENT_PRESETS,
        QUICK_ANCHOR_PRESETS: QUICK_ANCHOR_PRESETS,
        BUILT_IN_PRESETS: BUILT_IN_PRESETS,
        getFontStackById: getFontStackById,
        isArtisticFontId: isArtisticFontId,
        normalizeLineHeight: normalizeLineHeight,
        formatLineHeightNumber: formatLineHeightNumber,
        createDefaultStyle: createDefaultStyle,
        createDefaultPlacement: createDefaultPlacement,
        normalizeEffectDurationMs: normalizeEffectDurationMs,
        createDefaultEffect: createDefaultEffect,
        deriveEffectMode: deriveEffectMode,
        createDefaultFormattingState: createDefaultFormattingState,
        normalizeDecimalPercent: normalizeDecimalPercent,
        formatPercentNumber: formatPercentNumber,
        parseCueLineSetting: parseCueLineSetting,
        parseCuePositionSetting: parseCuePositionSetting,
        resolveCueOverride: resolveCueOverride,
        resolveEffectiveCueStyle: resolveEffectiveCueStyle,
        resolveEffectiveCuePlacement: resolveEffectiveCuePlacement,
        resolveEffectiveCueEffect: resolveEffectiveCueEffect,
        parseManagedEffectsNoteBlock: parseManagedEffectsNoteBlock,
        buildManagedEffectsNoteBlocks: buildManagedEffectsNoteBlocks,
        buildManagedEffectsNoteLines: buildManagedEffectsNoteLines,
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
