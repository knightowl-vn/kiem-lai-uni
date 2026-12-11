/**
 * Public Watch Viewer Subtitle Appearance Preferences
 * (MS08-SUBTITLE-BOTTOM-ANCHOR-AND-VIEWER-PREFERENCES01 — VSP-01..VSP-15, Owner UX Revision).
 *
 * Simplified Netflix-inspired viewer preference model:
 * - Size presets:      small (80%), medium (100% — movie default), large (130%)
 * - Font presets:      default (movie default), sans (Không chân), serif (Có chân)
 * - Appearance presets: default (movie default), white-shadow, white-dark-bg, yellow-dark-bg
 * - Restore defaults:  clears all viewer overrides so authored WebVTT STYLE renders untouched.
 *
 * Design invariants:
 * - Zero backend/database persistence: stored strictly in validated client localStorage.
 * - Strictly scoped to public watch video (`video.screen-watch-video::cue`), never leaking into
 *   Admin Formatter preview or other videos.
 * - Never alters WebVTT cue placement (line/position/size/align), timing, dialogue, or line breaks.
 * - Size override targets `::-webkit-media-text-track-display` (child of the browser's live
 *   `::-webkit-media-text-track-container` base font-size) with a relative multiplier (80% / 130%)
 *   so every authored track-wide `::cue { font-size: X% }` and per-cue `::cue(.kl-cN) { font-size: Y% }`
 *   scales proportionally (`effective authored size × viewer scale`) without replacing authored sizes
 *   or clamping to authoring bounds, and never compounds on repeated changes.
 * - Font and Appearance overrides emit only the explicitly overridden properties so unedited
 *   authored properties remain inherited.
 */
(function (root, factory) {
    if (typeof define === 'function' && define.amd) {
        define([], factory);
    } else if (typeof module === 'object' && module.exports) {
        module.exports = factory();
    } else {
        root.ScreenSubtitlePreferences = factory();
    }
}(typeof globalThis !== 'undefined' ? globalThis : (typeof self !== 'undefined' ? self : this), function () {
    'use strict';

    var STORAGE_KEY = 'kiemlai.screen.subtitlePrefs.v1';
    var SCHEMA_VERSION = 1;
    var STYLE_ELEMENT_ID = 'klViewerSubtitlePrefStyle';
    var STYLE_DATA_ATTR = 'data-kl-viewer-subtitle-prefs';
    var DEFAULT_VIDEO_SELECTOR = 'video.screen-watch-video';
    var RELATIVE_SIZE_SELECTOR_QUERY = 'selector(video::-webkit-media-text-track-display)';
    var SIZE_UNSUPPORTED_MESSAGE = 'Trình duyệt hiện tại chưa hỗ trợ thay đổi cỡ chữ phụ đề.';

    var SIZE_PRESETS = {
        small: {
            id: 'small',
            label: 'Nhỏ',
            fontSizePercent: 80,
            scaleFactor: 0.8
        },
        medium: {
            id: 'medium',
            label: 'Vừa',
            fontSizePercent: 100,
            scaleFactor: 1.0
        },
        large: {
            id: 'large',
            label: 'Lớn',
            fontSizePercent: 130,
            scaleFactor: 1.3
        }
    };

    var FONT_PRESETS = {
        'default': {
            id: 'default',
            label: 'Mặc định phim',
            css: null
        },
        sans: {
            id: 'sans',
            label: 'Không chân',
            css: '"Be Vietnam Pro", "Noto Sans", "Segoe UI", "PingFang SC", "Microsoft YaHei", Arial, sans-serif'
        },
        serif: {
            id: 'serif',
            label: 'Có chân',
            css: '"Noto Serif", Georgia, "Times New Roman", "Songti SC", "SimSun", serif'
        }
    };

    var APPEARANCE_PRESETS = {
        'default': {
            id: 'default',
            label: 'Mặc định phim',
            color: null,
            backgroundColor: null,
            textShadow: null
        },
        'white-shadow': {
            id: 'white-shadow',
            label: 'Trắng viền bóng',
            color: '#ffffff',
            backgroundColor: 'transparent',
            textShadow: '-1px -1px 0 #000000, 1px -1px 0 #000000, -1px 1px 0 #000000, 1px 1px 0 #000000, 0 2px 6px rgba(0, 0, 0, 0.92)'
        },
        'white-dark-bg': {
            id: 'white-dark-bg',
            label: 'Trắng nền tối',
            color: '#ffffff',
            backgroundColor: 'rgba(0, 0, 0, 0.78)',
            textShadow: '0 1px 3px rgba(0, 0, 0, 0.85)'
        },
        'yellow-dark-bg': {
            id: 'yellow-dark-bg',
            label: 'Vàng nền tối',
            color: '#fde047',
            backgroundColor: 'rgba(0, 0, 0, 0.82)',
            textShadow: '0 1px 3px rgba(0, 0, 0, 0.9)'
        }
    };

    var DEFAULT_PREFERENCES = Object.freeze({
        size: 'medium',
        font: 'default',
        appearance: 'default'
    });

    function createDefaultPreferences() {
        return {
            size: DEFAULT_PREFERENCES.size,
            font: DEFAULT_PREFERENCES.font,
            appearance: DEFAULT_PREFERENCES.appearance
        };
    }

    function sanitizePreferences(raw) {
        var out = createDefaultPreferences();
        if (!raw || typeof raw !== 'object') {
            return out;
        }
        if (typeof raw.size === 'string' && Object.prototype.hasOwnProperty.call(SIZE_PRESETS, raw.size)) {
            out.size = raw.size;
        }
        if (typeof raw.font === 'string' && Object.prototype.hasOwnProperty.call(FONT_PRESETS, raw.font)) {
            out.font = raw.font;
        }
        if (typeof raw.appearance === 'string' && Object.prototype.hasOwnProperty.call(APPEARANCE_PRESETS, raw.appearance)) {
            out.appearance = raw.appearance;
        }
        return out;
    }

    function isDefaultPreferences(prefs) {
        var clean = sanitizePreferences(prefs);
        return clean.size === DEFAULT_PREFERENCES.size
            && clean.font === DEFAULT_PREFERENCES.font
            && clean.appearance === DEFAULT_PREFERENCES.appearance;
    }

    function loadPreferences(storage) {
        if (!storage || typeof storage.getItem !== 'function') {
            return createDefaultPreferences();
        }
        try {
            var raw = storage.getItem(STORAGE_KEY);
            if (!raw || typeof raw !== 'string') {
                return createDefaultPreferences();
            }
            var parsed = JSON.parse(raw);
            if (!parsed || typeof parsed !== 'object') {
                return createDefaultPreferences();
            }
            if (parsed.version !== undefined && parsed.version !== SCHEMA_VERSION) {
                return createDefaultPreferences();
            }
            return sanitizePreferences(parsed);
        } catch (_) {
            return createDefaultPreferences();
        }
    }

    function savePreferences(storage, prefs) {
        var clean = sanitizePreferences(prefs);
        if (!storage) {
            return { saved: false, cleared: false, preferences: clean };
        }
        try {
            if (isDefaultPreferences(clean)) {
                if (typeof storage.removeItem === 'function') {
                    storage.removeItem(STORAGE_KEY);
                }
                return { saved: true, cleared: true, preferences: clean };
            }
            if (typeof storage.setItem !== 'function') {
                return { saved: false, cleared: false, preferences: clean };
            }
            var payload = JSON.stringify({
                version: SCHEMA_VERSION,
                size: clean.size,
                font: clean.font,
                appearance: clean.appearance
            });
            storage.setItem(STORAGE_KEY, payload);
            return { saved: true, cleared: false, preferences: clean };
        } catch (_) {
            return { saved: false, cleared: false, preferences: clean };
        }
    }

    function clearPreferences(storage) {
        if (storage && typeof storage.removeItem === 'function') {
            try {
                storage.removeItem(STORAGE_KEY);
            } catch (_) {
                // Ignore blocked/quota storage errors
            }
        }
        return createDefaultPreferences();
    }

    /**
     * Capability check for native relative subtitle size scaling via
     * `::-webkit-media-text-track-display` (no user-agent sniffing).
     * Fails closed when `CSS.supports` is unavailable or throws.
     */
    function supportsRelativeSizeScaling(win) {
        try {
            var cssApi = (win && win.CSS)
                || (typeof CSS !== 'undefined' ? CSS : null);
            if (!cssApi || typeof cssApi.supports !== 'function') {
                return false;
            }
            return cssApi.supports(RELATIVE_SIZE_SELECTOR_QUERY) === true;
        } catch (_) {
            return false;
        }
    }

    /**
     * Builds minimal CSS override rules for the given viewer preferences.
     * Returns an empty string when preferences match movie defaults (or when only
     * unsupported size scaling is requested) so authored WebVTT STYLE stays untouched.
     */
    function buildViewerCueStyleCss(prefs, videoSelector, options) {
        var clean = sanitizePreferences(prefs);
        if (isDefaultPreferences(clean)) {
            return '';
        }
        var opts = (videoSelector && typeof videoSelector === 'object') ? videoSelector : (options || {});
        var rawSel = (typeof videoSelector === 'string') ? videoSelector : opts.videoSelector;
        var selector = (typeof rawSel === 'string' && rawSel.trim())
            ? rawSel.trim()
            : DEFAULT_VIDEO_SELECTOR;
        var relativeSizeSupported = opts.relativeSizeSupported !== false;
        var rules = [];

        // 1. Relative text size scaling targets `::-webkit-media-text-track-display` (kept in its
        //    own rule so engines ignoring this vendor pseudo-element still apply rule #2).
        //    Omitted when relative size scaling is unsupported so authored size is preserved.
        if (relativeSizeSupported && clean.size !== 'medium') {
            var sizeDef = SIZE_PRESETS[clean.size];
            if (sizeDef && typeof sizeDef.fontSizePercent === 'number') {
                rules.push(selector + '::-webkit-media-text-track-display { font-size: ' + sizeDef.fontSizePercent + '% !important; }');
            }
        }

        // 2. Font family and Appearance overrides target both ::cue and ::cue(*) so viewer
        //    legibility choices apply consistently across plain cues and per-cue styled spans,
        //    while leaving unedited authored properties (e.g., weight, italic, underline, size) intact.
        var sharedDecls = [];
        if (clean.font !== 'default') {
            var fontDef = FONT_PRESETS[clean.font];
            if (fontDef && fontDef.css) {
                sharedDecls.push('font-family: ' + fontDef.css + ' !important;');
            }
        }
        if (clean.appearance !== 'default') {
            var appDef = APPEARANCE_PRESETS[clean.appearance];
            if (appDef) {
                if (appDef.color) {
                    sharedDecls.push('color: ' + appDef.color + ' !important;');
                }
                if (appDef.backgroundColor) {
                    sharedDecls.push('background-color: ' + appDef.backgroundColor + ' !important;');
                }
                if (appDef.textShadow) {
                    sharedDecls.push('text-shadow: ' + appDef.textShadow + ' !important;');
                }
            }
        }

        if (sharedDecls.length > 0) {
            rules.push(selector + '::cue, ' + selector + '::cue(*) { ' + sharedDecls.join(' ') + ' }');
        }

        return rules.join('\n');
    }

    function findStyleElement(doc) {
        if (!doc) return null;
        if (typeof doc.getElementById === 'function') {
            var byId = doc.getElementById(STYLE_ELEMENT_ID);
            if (byId) return byId;
        }
        if (typeof doc.querySelector === 'function') {
            return doc.querySelector('style[' + STYLE_DATA_ATTR + '="true"]');
        }
        return null;
    }

    function removePreferencesFromDocument(doc) {
        var existing = findStyleElement(doc);
        if (existing && existing.parentNode && typeof existing.parentNode.removeChild === 'function') {
            existing.parentNode.removeChild(existing);
        }
    }

    function applyPreferencesToDocument(doc, prefs, options) {
        if (!doc) {
            return '';
        }
        var opts = options || {};
        var relativeSizeSupported = opts.relativeSizeSupported !== undefined
            ? Boolean(opts.relativeSizeSupported)
            : (doc.defaultView ? supportsRelativeSizeScaling(doc.defaultView) : true);
        var cssText = buildViewerCueStyleCss(prefs, opts.videoSelector, {
            relativeSizeSupported: relativeSizeSupported
        });
        if (!cssText) {
            removePreferencesFromDocument(doc);
            return '';
        }

        var styleEl = findStyleElement(doc);
        if (!styleEl) {
            if (typeof doc.createElement !== 'function') {
                return cssText;
            }
            var targetHead = doc.head || doc.documentElement || doc.body;
            if (!targetHead || typeof targetHead.appendChild !== 'function') {
                return cssText;
            }
            styleEl = doc.createElement('style');
            styleEl.id = STYLE_ELEMENT_ID;
            if (typeof styleEl.setAttribute === 'function') {
                styleEl.setAttribute(STYLE_DATA_ATTR, 'true');
            }
            targetHead.appendChild(styleEl);
        }
        if (styleEl.textContent !== cssText) {
            styleEl.textContent = cssText;
        }
        return cssText;
    }

    return {
        STORAGE_KEY: STORAGE_KEY,
        SCHEMA_VERSION: SCHEMA_VERSION,
        STYLE_ELEMENT_ID: STYLE_ELEMENT_ID,
        STYLE_DATA_ATTR: STYLE_DATA_ATTR,
        DEFAULT_VIDEO_SELECTOR: DEFAULT_VIDEO_SELECTOR,
        RELATIVE_SIZE_SELECTOR_QUERY: RELATIVE_SIZE_SELECTOR_QUERY,
        SIZE_UNSUPPORTED_MESSAGE: SIZE_UNSUPPORTED_MESSAGE,
        SIZE_PRESETS: SIZE_PRESETS,
        FONT_PRESETS: FONT_PRESETS,
        APPEARANCE_PRESETS: APPEARANCE_PRESETS,
        DEFAULT_PREFERENCES: DEFAULT_PREFERENCES,
        supportsRelativeSizeScaling: supportsRelativeSizeScaling,
        createDefaultPreferences: createDefaultPreferences,
        sanitizePreferences: sanitizePreferences,
        isDefaultPreferences: isDefaultPreferences,
        loadPreferences: loadPreferences,
        savePreferences: savePreferences,
        clearPreferences: clearPreferences,
        buildViewerCueStyleCss: buildViewerCueStyleCss,
        applyPreferencesToDocument: applyPreferencesToDocument,
        removePreferencesFromDocument: removePreferencesFromDocument
    };
}));
