/**
 * Shared Lightweight Independent Subtitle-Layer Renderer
 * (MS08-H7C0A-SUBTITLE-INDEPENDENT-LAYERS01).
 *
 * Reusable across Admin Subtitle Studio and future Public Watch integration:
 * - Renders each active cue as an independent DOM layer anchored strictly to the
 *   fitted actual video-content rectangle (zero collision avoidance, identical X/Y
 *   overlap fully supported, deterministic document-order stacking).
 * - Reuses ScreenWebVttFormatterCore for authoritative style/placement resolution
 *   and ScreenSubtitlePreferences tokens for Author Style Lock + relative scaling.
 * - Uses safe allowlisted DOM construction (zero innerHTML, single-pass WebVTT
 *   entity decoding, strict inline tag/class validation).
 * - Uses a prefix-max augmented sorted interval index for exact active-cue lookup
 *   (including arbitrary long-running overlapping intervals, forward/backward seeks,
 *   and exact boundary transitions) with bounded active-layer DOM and non-silent
 *   overflow handling.
 * - Zero external dependencies, zero network requests, UMD-compatible.
 */
(function (root, factory) {
    if (typeof define === 'function' && define.amd) {
        define([], factory);
    } else if (typeof module === 'object' && module.exports) {
        module.exports = factory(
            require('./screen-webvtt-formatter-core.js'),
            (function () {
                try { return require('./screen-subtitle-preferences.js'); } catch (_) { return null; }
            })()
        );
    } else {
        root.ScreenSubtitleLayerRenderer = factory(
            root.ScreenWebVttFormatterCore || null,
            root.ScreenSubtitlePreferences || null
        );
    }
}(typeof globalThis !== 'undefined' ? globalThis : (typeof window !== 'undefined' ? window : this), function (DefaultFormatterCore, DefaultSubtitlePrefs) {
    'use strict';

    var DEFAULT_MAX_ACTIVE_LAYERS = 24;
    var BASE_FONT_RATIO_OF_IMAGE_HEIGHT = 0.05;
    var MIN_FONT_BASE_PX = 9;
    var MAX_FONT_BASE_PX = 72;
    var MAX_INLINE_TAG_DEPTH = 8;
    var SAFE_INLINE_CLASS_RE = /^[a-zA-Z0-9_-]{1,40}$/;

    /**
     * Explicit, documented rendering contract for supported WebVTT features.
     * Unsupported constructs fail closed to native fallback rather than silently approximating.
     */
    var RENDERER_CONTRACT = Object.freeze({
        version: 'h7c0a-v1',
        supportedInlineTags: Object.freeze(['b', 'i', 'u', 'c']),
        supportedEntities: Object.freeze(['&amp;', '&lt;', '&gt;', '&lrm;', '&rlm;', '&nbsp;']),
        supportedSettings: Object.freeze(['line', 'position', 'size', 'align']),
        unsupportedFallbackTriggers: Object.freeze([
            'UNSUPPORTED_INLINE_CONSTRUCTS', // <v>, <ruby>, <rt>, <lang>, karaoke timestamps
            'UNSUPPORTED_VERTICAL_OR_REGION', // vertical:rl/lr, REGION blocks, region: settings
            'FOREIGN_STYLE_BLOCK' // non-managed STYLE blocks in conservative Public Watch mode
        ]),
        collisionAvoidance: false,
        defaultMaxActiveLayers: DEFAULT_MAX_ACTIVE_LAYERS
    });

    var FALLBACK_SIZE_SCALES = {
        small: 0.8,
        medium: 1.0,
        large: 1.3
    };

    var FALLBACK_FONT_PRESETS = {
        'default': null,
        sans: '"Be Vietnam Pro", "Noto Sans", "Segoe UI", "PingFang SC", "Microsoft YaHei", Arial, sans-serif',
        serif: '"Noto Serif", Georgia, "Times New Roman", "Songti SC", "SimSun", serif'
    };

    var FALLBACK_APPEARANCE_PRESETS = {
        'default': null,
        'white-shadow': {
            color: '#ffffff',
            backgroundColor: 'transparent',
            textShadow: '-1px -1px 0 #000000, 1px -1px 0 #000000, -1px 1px 0 #000000, 1px 1px 0 #000000, 0 2px 6px rgba(0, 0, 0, 0.92)'
        },
        'white-dark-bg': {
            color: '#ffffff',
            backgroundColor: 'rgba(0, 0, 0, 0.78)',
            textShadow: '0 1px 3px rgba(0, 0, 0, 0.85)'
        },
        'yellow-dark-bg': {
            color: '#fde047',
            backgroundColor: 'rgba(0, 0, 0, 0.82)',
            textShadow: '0 1px 3px rgba(0, 0, 0, 0.9)'
        }
    };

    var WEBVTT_ENTITY_MAP = {
        amp: '&',
        lt: '<',
        gt: '>',
        lrm: '\u200E',
        rlm: '\u200F',
        nbsp: '\u00A0'
    };

    function decodeWebVttEntities(text) {
        if (typeof text !== 'string' || text.indexOf('&') === -1) {
            return typeof text === 'string' ? text : '';
        }
        // Single-pass decoding guarantees &amp;lt; becomes "&lt;" and never double-unescapes to "<".
        return text.replace(/&(amp|lt|gt|lrm|rlm|nbsp);/g, function (match, name) {
            return Object.prototype.hasOwnProperty.call(WEBVTT_ENTITY_MAP, name)
                ? WEBVTT_ENTITY_MAP[name]
                : match;
        });
    }

    /**
     * Pure allowlist tokenizer for a single WebVTT cue line.
     * Supports only <b>, <i>, <u>, <c[.class1.class2]> and their closing tags.
     * Unknown or unsafe tags (e.g., <script>, <img>, <style>, attributes) are emitted verbatim as text.
     */
    function tokenizeSafeCueLine(line) {
        var str = typeof line === 'string' ? line : String(line == null ? '' : line);
        var tokens = [];
        var len = str.length;
        var pos = 0;

        while (pos < len) {
            var lt = str.indexOf('<', pos);
            if (lt === -1) {
                tokens.push({ type: 'text', value: decodeWebVttEntities(str.slice(pos)) });
                break;
            }
            if (lt > pos) {
                tokens.push({ type: 'text', value: decodeWebVttEntities(str.slice(pos, lt)) });
            }
            var gt = str.indexOf('>', lt + 1);
            if (gt === -1) {
                tokens.push({ type: 'text', value: decodeWebVttEntities(str.slice(lt)) });
                break;
            }
            var rawTag = str.slice(lt + 1, gt);
            var closeMatch = /^\/(b|i|u|c)$/i.exec(rawTag);
            if (closeMatch) {
                tokens.push({ type: 'close', tag: closeMatch[1].toLowerCase() });
                pos = gt + 1;
                continue;
            }
            var openSimpleMatch = /^(b|i|u)$/i.exec(rawTag);
            if (openSimpleMatch) {
                tokens.push({ type: 'open', tag: openSimpleMatch[1].toLowerCase(), classes: [] });
                pos = gt + 1;
                continue;
            }
            var openClassMatch = /^c((?:\.[a-zA-Z0-9_-]+)*)$/i.exec(rawTag);
            if (openClassMatch) {
                var rawClasses = openClassMatch[1] ? openClassMatch[1].slice(1).split('.') : [];
                var safeClasses = [];
                for (var ci = 0; ci < rawClasses.length; ci++) {
                    if (SAFE_INLINE_CLASS_RE.test(rawClasses[ci])) {
                        safeClasses.push(rawClasses[ci]);
                    }
                }
                tokens.push({ type: 'open', tag: 'c', classes: safeClasses });
                pos = gt + 1;
                continue;
            }
            // Any unrecognized or unsafe tag is kept strictly as literal text, never interpreted as HTML.
            tokens.push({ type: 'text', value: decodeWebVttEntities(str.slice(lt, gt + 1)) });
            pos = gt + 1;
        }
        return tokens;
    }

    /**
     * Builds a safe DOM DocumentFragment for multiline WebVTT cue payload lines.
     * Never uses innerHTML or outerHTML.
     */
    function renderSafeCueLinesToFragment(doc, lines) {
        var frag = doc.createDocumentFragment();
        var list = Array.isArray(lines) ? lines : [];
        var stack = [{ tag: 'root', node: frag }];

        for (var li = 0; li < list.length; li++) {
            if (li > 0) {
                stack[stack.length - 1].node.appendChild(doc.createElement('br'));
            }
            var tokens = tokenizeSafeCueLine(list[li]);
            for (var ti = 0; ti < tokens.length; ti++) {
                var tok = tokens[ti];
                if (tok.type === 'text') {
                    if (tok.value) {
                        stack[stack.length - 1].node.appendChild(doc.createTextNode(tok.value));
                    }
                } else if (tok.type === 'open') {
                    if (stack.length - 1 >= MAX_INLINE_TAG_DEPTH) {
                        continue;
                    }
                    var el;
                    if (tok.tag === 'c') {
                        el = doc.createElement('span');
                        var clsNames = ['kl-sub-inline'];
                        for (var c = 0; c < tok.classes.length; c++) {
                            clsNames.push('kl-sub-c-' + tok.classes[c]);
                        }
                        el.className = clsNames.join(' ');
                    } else {
                        el = doc.createElement(tok.tag);
                    }
                    stack[stack.length - 1].node.appendChild(el);
                    stack.push({ tag: tok.tag, node: el });
                } else if (tok.type === 'close') {
                    for (var si = stack.length - 1; si >= 1; si--) {
                        if (stack[si].tag === tok.tag) {
                            stack.length = si;
                            break;
                        }
                    }
                }
            }
        }
        return frag;
    }

    /**
     * Checks whether a raw WebVTT `line` cue setting uses an unsupported non-percentage
     * representation such as numeric snap-to-lines (`line:-1`, `line:0`, `line:5`, `line:-2,end`).
     * Absent, `auto`, and explicit 0%–100% percentage values (including decimals) are supported.
     */
    function isUnsupportedLineSetting(rawLine) {
        if (rawLine === undefined || rawLine === null) return false;
        var trimmed = String(rawLine).trim();
        if (!trimmed) return false;
        var commaIdx = trimmed.indexOf(',');
        var valPart = (commaIdx >= 0 ? trimmed.slice(0, commaIdx) : trimmed).trim();
        if (!valPart) return false;
        if (valPart.toLowerCase() === 'auto') return false;
        var pctMatch = /^(\d+(?:\.\d+)?|\.\d+)%$/.exec(valPart);
        if (pctMatch) {
            var pctNum = parseFloat(pctMatch[1]);
            return !(Number.isFinite(pctNum) && pctNum >= 0 && pctNum <= 100);
        }
        return true;
    }

    /**
     * Evaluates whether a parsed WebVTT document is eligible for the independent-layer
     * renderer or must fall back to native <track> rendering.
     *
     * Policies:
     * - 'studio' (Admin Subtitle Studio): eligible for supported standard and managed WebVTT
     *   documents; fails closed to native fallback for unsupported inline constructs, REGION,
     *   vertical writing mode, unsupported foreign STYLE blocks, and numeric snap-to-lines.
     * - 'conservative' (future Public Watch default): applies all Studio compatibility checks
     *   and additionally opts out unmanaged legacy tracks unless opts.allowUnmanagedStandard === true.
     */
    function evaluateTrackLayerEligibility(parsedDoc, options) {
        var opts = options || {};
        var policy = opts.policy === 'studio' ? 'studio' : 'conservative';
        var reasons = [];

        if (!parsedDoc || !Array.isArray(parsedDoc.cues)) {
            return {
                eligible: false,
                mode: 'native-fallback',
                policy: policy,
                reasons: ['INVALID_DOCUMENT'],
                hasForeignStyle: false,
                hasManagedStyle: false,
                hasManagedLayerIntent: false,
                hasSnapToLines: false
            };
        }

        if (parsedDoc.hasUnsupportedConstructs) {
            reasons.push('UNSUPPORTED_INLINE_CONSTRUCTS');
        }

        var hasRegionBlock = false;
        var hasForeignStyle = false;
        var hasManagedStyle = Boolean(parsedDoc.parsedManagedStyle);
        var hasManagedLayerIntent = Boolean(parsedDoc.hasManagedLayerIntent);
        var hasManagedEffects = Boolean(parsedDoc.parsedManagedEffects);
        var layerIntentMarker = (DefaultFormatterCore && DefaultFormatterCore.MANAGED_LAYER_INTENT_MARKER)
            || 'NOTE kiemlai-independent-layers-v1';
        var effectsHeader = (DefaultFormatterCore && DefaultFormatterCore.MANAGED_EFFECTS_NOTE_HEADER)
            || 'NOTE kiemlai-effects-v1';
        var blocks = Array.isArray(parsedDoc.blocks) ? parsedDoc.blocks : [];
        for (var bi = 0; bi < blocks.length; bi++) {
            var blk = blocks[bi];
            if (!blk) continue;
            if (blk.kind === 'REGION') {
                hasRegionBlock = true;
            } else if (blk.kind === 'STYLE') {
                if (blk.managed) hasManagedStyle = true;
                else hasForeignStyle = true;
            } else if (blk.kind === 'NOTE') {
                if (blk.managedLayerIntent
                    || (Array.isArray(blk.lines) && blk.lines.length === 1 && String(blk.lines[0]).trim() === layerIntentMarker)) {
                    hasManagedLayerIntent = true;
                }
                if (blk.managedEffects
                    || (Array.isArray(blk.lines) && blk.lines.length > 0 && String(blk.lines[0]).trim() === effectsHeader)) {
                    hasManagedEffects = true;
                }
            }
        }

        var hasVerticalOrCueRegion = false;
        var hasSnapToLines = false;
        for (var ci = 0; ci < parsedDoc.cues.length; ci++) {
            var sm = parsedDoc.cues[ci] && parsedDoc.cues[ci].settingsMap;
            if (!sm) continue;
            if (sm.vertical || sm.region) {
                hasVerticalOrCueRegion = true;
            }
            if (isUnsupportedLineSetting(sm.line)) {
                hasSnapToLines = true;
            }
            if (hasVerticalOrCueRegion && hasSnapToLines) {
                break;
            }
        }

        if (hasRegionBlock || hasVerticalOrCueRegion) {
            reasons.push('UNSUPPORTED_VERTICAL_OR_REGION');
        }

        if (hasSnapToLines) {
            reasons.push('UNSUPPORTED_SNAP_TO_LINES');
        }

        if (hasForeignStyle) {
            reasons.push('FOREIGN_STYLE_BLOCK');
        }

        var hasManagedAuthoring = hasManagedStyle || hasManagedLayerIntent || hasManagedEffects;

        if (policy === 'conservative' && !hasManagedAuthoring && !opts.allowUnmanagedStandard) {
            reasons.push('UNMANAGED_LEGACY_TRACK_OPT_OUT');
        }

        var eligible = reasons.length === 0;
        return {
            eligible: eligible,
            mode: eligible ? 'independent' : 'native-fallback',
            policy: policy,
            reasons: reasons,
            hasForeignStyle: hasForeignStyle,
            hasManagedStyle: hasManagedStyle,
            hasManagedLayerIntent: hasManagedLayerIntent,
            hasManagedEffects: hasManagedEffects,
            hasSnapToLines: hasSnapToLines
        };
    }

    /**
     * Builds a prefix-max augmented interval index over cues.
     * Supports arbitrary cue ordering and long-running overlapping intervals while
     * preserving original document order (`docIndex`) for deterministic stacking.
     */
    function buildCueIntervalIndex(cues) {
        var list = Array.isArray(cues) ? cues : [];
        var entries = [];
        for (var i = 0; i < list.length; i++) {
            var cue = list[i];
            if (!cue) continue;
            var startMs = Number(cue.startMs);
            var endMs = Number(cue.endMs);
            if (!Number.isFinite(startMs) || !Number.isFinite(endMs) || endMs <= startMs) {
                continue;
            }
            entries.push({
                cue: cue,
                cueKey: cue.cueKey || ('cue-idx-' + i),
                docIndex: i,
                startMs: startMs,
                endMs: endMs
            });
        }
        entries.sort(function (a, b) {
            if (a.startMs !== b.startMs) return a.startMs - b.startMs;
            return a.docIndex - b.docIndex;
        });

        var prefixMaxEndMs = new Array(entries.length);
        var runningMax = -1;
        for (var j = 0; j < entries.length; j++) {
            if (entries[j].endMs > runningMax) {
                runningMax = entries[j].endMs;
            }
            prefixMaxEndMs[j] = runningMax;
        }
        return {
            entries: entries,
            prefixMaxEndMs: prefixMaxEndMs,
            count: entries.length
        };
    }

    /**
     * Exact active-interval query using binary search + prefix-max early termination.
     * Always finds long-running overlapping earlier cues (never misses cues whose
     * startMs is far earlier than tMs) and returns matches sorted by `docIndex`.
     */
    function queryActiveCuesAtTimeMs(intervalIndex, timeMs) {
        if (!intervalIndex || intervalIndex.count === 0 || !Number.isFinite(timeMs) || timeMs < 0) {
            return [];
        }
        var entries = intervalIndex.entries;
        var prefixMax = intervalIndex.prefixMaxEndMs;

        // Binary search for rightmost entry with startMs <= timeMs
        var lo = 0;
        var hi = entries.length - 1;
        var rightIdx = -1;
        while (lo <= hi) {
            var mid = (lo + hi) >>> 1;
            if (entries[mid].startMs <= timeMs) {
                rightIdx = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        if (rightIdx < 0) {
            return [];
        }

        // Walk backward, stopping immediately as soon as prefixMax[i] < timeMs
        var matches = [];
        for (var i = rightIdx; i >= 0; i--) {
            if (prefixMax[i] < timeMs) {
                break;
            }
            if (entries[i].endMs >= timeMs) {
                matches.push(entries[i]);
            }
        }

        // Deterministic document-order stacking (ascending docIndex)
        matches.sort(function (a, b) {
            return a.docIndex - b.docIndex;
        });
        return matches;
    }

    /**
     * Computes the earliest cue start or end boundary strictly after `timeMs`
     * so playback can schedule one exact boundary timer instead of a continuous rAF loop.
     */
    function findNextBoundaryTimeMs(intervalIndex, timeMs) {
        if (!intervalIndex || intervalIndex.count === 0 || !Number.isFinite(timeMs)) {
            return null;
        }
        var entries = intervalIndex.entries;
        var prefixMax = intervalIndex.prefixMaxEndMs;
        var nextMs = Infinity;

        // 1. Earliest startMs strictly > timeMs via binary search
        var lo = 0;
        var hi = entries.length - 1;
        var firstAfter = entries.length;
        while (lo <= hi) {
            var mid = (lo + hi) >>> 1;
            if (entries[mid].startMs > timeMs) {
                firstAfter = mid;
                hi = mid - 1;
            } else {
                lo = mid + 1;
            }
        }
        if (firstAfter < entries.length) {
            nextMs = entries[firstAfter].startMs;
        }

        // 2. Earliest endMs > timeMs among cues with startMs <= timeMs (using prefixMax pruning)
        for (var i = firstAfter - 1; i >= 0; i--) {
            if (prefixMax[i] <= timeMs) {
                break;
            }
            var endCandidate = entries[i].endMs;
            if (endCandidate > timeMs && endCandidate < nextMs) {
                nextMs = endCandidate;
            }
        }
        return Number.isFinite(nextMs) ? nextMs : null;
    }

    function clampPercent(val, min, max, fallback) {
        var n = Number(val);
        if (!Number.isFinite(n)) return fallback;
        if (n < min) n = min;
        if (n > max) n = max;
        var rounded = Math.round(n * 10) / 10;
        return rounded === 0 ? 0 : rounded;
    }

    /**
     * Resolves independent-layer CSS anchor coordinates and transform offsets from effective placement.
     * Preserves 0% as an explicit valid coordinate and keeps textAlign independent from horizontal box anchor.
     */
    function resolveAnchorGeometry(placement) {
        var p = placement || {};
        var xPct = (p.position !== null && p.position !== undefined && p.position !== '')
            ? clampPercent(p.position, 0, 100, 50)
            : 50;
        var yPct = (p.line !== null && p.line !== undefined && p.line !== '')
            ? clampPercent(p.line, 0, 100, 88)
            : 88;
        var sizePct = (p.size !== null && p.size !== undefined && p.size !== '')
            ? clampPercent(p.size, 1, 100, 88)
            : 88;

        var textAlign = (p.align && /^(?:start|center|end|left|right)$/.test(String(p.align).toLowerCase()))
            ? String(p.align).toLowerCase()
            : 'center';

        var hAnchor = null;
        if (p.positionAlign === 'line-left' || p.positionAlign === 'center' || p.positionAlign === 'line-right') {
            hAnchor = p.positionAlign;
        } else if (textAlign === 'start' || textAlign === 'left') {
            hAnchor = 'line-left';
        } else if (textAlign === 'end' || textAlign === 'right') {
            hAnchor = 'line-right';
        } else {
            hAnchor = 'center';
        }

        // Preserve bottom-anchored upward growth for standard cues without explicit vertical anchor
        var vAnchor = (p.lineAlign === 'start' || p.lineAlign === 'center' || p.lineAlign === 'end')
            ? p.lineAlign
            : 'end';

        var tx = hAnchor === 'line-left' ? '0%' : (hAnchor === 'line-right' ? '-100%' : '-50%');
        var ty = vAnchor === 'start' ? '0%' : (vAnchor === 'center' ? '-50%' : '-100%');

        return {
            xPct: xPct,
            yPct: yPct,
            sizePct: sizePct,
            hAnchor: hAnchor,
            vAnchor: vAnchor,
            textAlign: textAlign,
            tx: tx,
            ty: ty
        };
    }

    /**
     * Shared reusable style resolver for Admin Studio and future Public Watch integration.
     *
     * Contract:
     * - Author Style Lock (`authorLock: true`): preserves authored fontFamily, color,
     *   backgroundColor/opacity, textShadow, weight, italic, underline, and lineHeight.
     * - Unlocked (`authorLock: false`): applies viewer font and appearance preferences when set.
     * - Relative viewer accessibility size scaling (80%/100%/130%) applies proportionally to BOTH.
     */
    function resolveRenderedCueStyle(effectiveAuthoredStyle, viewerPrefs, options) {
        var opts = options || {};
        var Core = opts.FormatterCore || DefaultFormatterCore;
        var Prefs = opts.SubtitlePreferences || DefaultSubtitlePrefs;
        var baseDef = (Core && typeof Core.createDefaultStyle === 'function')
            ? Core.createDefaultStyle()
            : {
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
            };

        var s = Object.assign({}, baseDef, effectiveAuthoredStyle || {});
        var authorLock = Boolean(s.authorLock);

        var fontStack = (Core && typeof Core.getFontStackById === 'function')
            ? Core.getFontStackById(s.fontFamilyId)
            : { id: 'system-sans', css: '"Be Vietnam Pro", "Segoe UI", "Noto Sans", Arial, sans-serif' };
        var fontFamilyCss = fontStack ? fontStack.css : '"Be Vietnam Pro", sans-serif';

        var shadowModes = (Core && Core.SHADOW_MODES) || {
            none: { css: 'none' },
            soft: { css: '0 2px 6px rgba(0, 0, 0, 0.85)' },
            outline: { css: '-1px -1px 0 #000000, 1px -1px 0 #000000, -1px 1px 0 #000000, 1px 1px 0 #000000, 0 2px 4px rgba(0, 0, 0, 0.9)' }
        };
        var textShadowCss = (shadowModes[s.shadowMode] && shadowModes[s.shadowMode].css) || shadowModes.soft.css;

        var bgCss = (Core && typeof Core.hexToRgba === 'function')
            ? Core.hexToRgba(s.backgroundColor, s.backgroundOpacity)
            : (s.backgroundOpacity <= 0 ? 'transparent' : 'rgba(0, 0, 0, 0.55)');

        var colorCss = (typeof s.color === 'string' && s.color.trim()) ? s.color.trim() : '#ffffff';
        var authoredSizePct = (typeof s.fontSizePercent === 'number' && Number.isFinite(s.fontSizePercent))
            ? Math.max(50, Math.min(200, Math.round(s.fontSizePercent)))
            : 100;

        var lineHeightCss = 'normal';
        if (typeof s.lineHeight === 'number' && Number.isFinite(s.lineHeight) && s.lineHeight >= 0.9 && s.lineHeight <= 2.0) {
            lineHeightCss = String(Math.round(s.lineHeight * 100) / 100);
        }

        // Resolve optional viewer preferences
        var cleanPrefs = null;
        if (viewerPrefs && typeof viewerPrefs === 'object') {
            cleanPrefs = (Prefs && typeof Prefs.sanitizePreferences === 'function')
                ? Prefs.sanitizePreferences(viewerPrefs)
                : {
                    size: Object.prototype.hasOwnProperty.call(FALLBACK_SIZE_SCALES, viewerPrefs.size) ? viewerPrefs.size : 'medium',
                    font: Object.prototype.hasOwnProperty.call(FALLBACK_FONT_PRESETS, viewerPrefs.font) ? viewerPrefs.font : 'default',
                    appearance: Object.prototype.hasOwnProperty.call(FALLBACK_APPEARANCE_PRESETS, viewerPrefs.appearance) ? viewerPrefs.appearance : 'default'
                };
        }

        var relativeSizeScale = 1.0;
        if (cleanPrefs && cleanPrefs.size) {
            var sizePreset = (Prefs && Prefs.SIZE_PRESETS && Prefs.SIZE_PRESETS[cleanPrefs.size]) || null;
            relativeSizeScale = (sizePreset && typeof sizePreset.scaleFactor === 'number')
                ? sizePreset.scaleFactor
                : (FALLBACK_SIZE_SCALES[cleanPrefs.size] || 1.0);
        }

        var viewerCustomized = false;
        if (!authorLock && cleanPrefs) {
            if (cleanPrefs.font && cleanPrefs.font !== 'default') {
                var fDef = (Prefs && Prefs.FONT_PRESETS && Prefs.FONT_PRESETS[cleanPrefs.font]) || null;
                var viewerFontCss = (fDef && fDef.css) || FALLBACK_FONT_PRESETS[cleanPrefs.font];
                if (viewerFontCss) {
                    fontFamilyCss = viewerFontCss;
                    viewerCustomized = true;
                }
            }
            if (cleanPrefs.appearance && cleanPrefs.appearance !== 'default') {
                var aDef = (Prefs && Prefs.APPEARANCE_PRESETS && Prefs.APPEARANCE_PRESETS[cleanPrefs.appearance])
                    || FALLBACK_APPEARANCE_PRESETS[cleanPrefs.appearance]
                    || null;
                if (aDef) {
                    if (aDef.color) colorCss = aDef.color;
                    if (aDef.backgroundColor) bgCss = aDef.backgroundColor;
                    if (aDef.textShadow) textShadowCss = aDef.textShadow;
                    viewerCustomized = true;
                }
            }
        }

        var frameHeight = (typeof opts.frameHeightPx === 'number' && Number.isFinite(opts.frameHeightPx) && opts.frameHeightPx > 0)
            ? opts.frameHeightPx
            : 360;
        var baseFontPx = Math.max(
            MIN_FONT_BASE_PX,
            Math.min(MAX_FONT_BASE_PX, frameHeight * BASE_FONT_RATIO_OF_IMAGE_HEIGHT)
        );
        var fontSizePx = Number(Math.max(8, baseFontPx * (authoredSizePct / 100) * relativeSizeScale).toFixed(2));

        return {
            fontFamily: fontFamilyCss,
            fontSizePx: fontSizePx,
            authoredSizePercent: authoredSizePct,
            relativeSizeScale: relativeSizeScale,
            lineHeight: lineHeightCss,
            fontWeight: s.bold ? '700' : '400',
            fontStyle: s.italic ? 'italic' : 'normal',
            textDecoration: s.underline ? 'underline' : 'none',
            color: colorCss,
            backgroundColor: bgCss,
            backgroundTransparent: bgCss === 'transparent',
            textShadow: textShadowCss,
            authorLock: authorLock,
            viewerCustomized: viewerCustomized
        };
    }

    /**
     * Pure media-time-synchronized linear fade envelope evaluator (MS08-H7C1).
     * Deterministic from media time alone — independent of DOM node creation time,
     * playback rate, pauses, or seeks. Proportionally normalizes effective runtime
     * fade durations when fadeInMs + fadeOutMs > (endMs - startMs) without mutating
     * authored durations.
     */
    function computeCueEffectOpacity(timeMsOrParams, startMsArg, endMsArg, fadeInMsArg, fadeOutMsArg, reducedMotionArg) {
        var timeMs;
        var startMs;
        var endMs;
        var fadeInMs;
        var fadeOutMs;
        var reducedMotion;
        if (timeMsOrParams && typeof timeMsOrParams === 'object') {
            timeMs = Number(timeMsOrParams.timeMs);
            startMs = Number(timeMsOrParams.startMs);
            endMs = Number(timeMsOrParams.endMs);
            fadeInMs = timeMsOrParams.fadeInMs;
            fadeOutMs = timeMsOrParams.fadeOutMs;
            reducedMotion = Boolean(timeMsOrParams.reducedMotion);
        } else {
            timeMs = Number(timeMsOrParams);
            startMs = Number(startMsArg);
            endMs = Number(endMsArg);
            fadeInMs = fadeInMsArg;
            fadeOutMs = fadeOutMsArg;
            reducedMotion = Boolean(reducedMotionArg);
        }

        if (!Number.isFinite(timeMs) || !Number.isFinite(startMs) || !Number.isFinite(endMs) || endMs <= startMs) {
            return {
                active: false,
                opacity: 0,
                phase: 'inactive',
                inTransition: false,
                effectiveFadeInMs: 0,
                effectiveFadeOutMs: 0,
                nextTransitionMs: null
            };
        }

        if (timeMs < startMs || timeMs > endMs) {
            return {
                active: false,
                opacity: 0,
                phase: 'inactive',
                inTransition: false,
                effectiveFadeInMs: 0,
                effectiveFadeOutMs: 0,
                nextTransitionMs: null
            };
        }

        var maxMs = (DefaultFormatterCore && DefaultFormatterCore.EFFECT_BOUNDS)
            ? DefaultFormatterCore.EFFECT_BOUNDS.maxMs
            : 2000;
        var rawIn = (typeof fadeInMs === 'number' && Number.isFinite(fadeInMs) && fadeInMs > 0)
            ? Math.min(maxMs, fadeInMs)
            : 0;
        var rawOut = (typeof fadeOutMs === 'number' && Number.isFinite(fadeOutMs) && fadeOutMs > 0)
            ? Math.min(maxMs, fadeOutMs)
            : 0;

        if (reducedMotion || (rawIn === 0 && rawOut === 0)) {
            return {
                active: true,
                opacity: 1,
                phase: 'static',
                inTransition: false,
                effectiveFadeInMs: 0,
                effectiveFadeOutMs: 0,
                nextTransitionMs: null
            };
        }

        var durationMs = endMs - startMs;
        var effIn = rawIn;
        var effOut = rawOut;
        var combined = rawIn + rawOut;
        if (combined > durationMs) {
            var scale = durationMs / combined;
            effIn = rawIn * scale;
            effOut = rawOut * scale;
        }

        var elapsed = timeMs - startMs;
        var remaining = endMs - timeMs;
        var inAlpha = effIn > 0 ? Math.max(0, Math.min(1, elapsed / effIn)) : 1;
        var outAlpha = effOut > 0 ? Math.max(0, Math.min(1, remaining / effOut)) : 1;
        var opacity = Math.max(0, Math.min(1, Math.min(inAlpha, outAlpha)));

        var fadeInEndMs = startMs + effIn;
        var fadeOutStartMs = endMs - effOut;
        var phase;
        var inTransition;
        var nextTransitionMs = null;

        if (effIn > 0 && timeMs < fadeInEndMs) {
            phase = 'fade-in';
            inTransition = true;
            nextTransitionMs = fadeInEndMs;
        } else if (effOut > 0 && timeMs >= fadeOutStartMs) {
            phase = 'fade-out';
            inTransition = timeMs < endMs;
            nextTransitionMs = timeMs < endMs ? endMs : null;
        } else {
            phase = 'steady';
            inTransition = false;
            nextTransitionMs = effOut > 0 ? fadeOutStartMs : null;
        }

        return {
            active: true,
            opacity: opacity,
            phase: phase,
            inTransition: inTransition,
            effectiveFadeInMs: effIn,
            effectiveFadeOutMs: effOut,
            nextTransitionMs: nextTransitionMs
        };
    }

    function formatOpacityCss(opacity) {
        if (!Number.isFinite(opacity) || opacity >= 0.9999) return '1';
        if (opacity <= 0.0001) return '0';
        return String(Math.round(opacity * 10000) / 10000);
    }

    /**
     * Deterministic document-order stacking (10 + docIndex) with an extensible hook
     * reserved for future H7C1 layer ordering without implementing H7C1 effects.
     */
    function resolveLayerZIndex(cue, docIndex, customResolver) {
        if (typeof customResolver === 'function') {
            var customVal = customResolver(cue, docIndex);
            if (typeof customVal === 'number' && Number.isFinite(customVal)) {
                return Math.round(customVal);
            }
        }
        return 10 + (typeof docIndex === 'number' && docIndex >= 0 ? docIndex : 0);
    }

    function boxesIntersect(a, b) {
        if (!a || !b) return false;
        return a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top;
    }

    /**
     * Creates a reusable independent subtitle-layer renderer controller.
     */
    function createSubtitleLayerRenderer(options) {
        var opts = options || {};
        var stageEl = opts.stageEl || null;
        var videoEl = opts.videoEl || null;
        var doc = opts.doc || (stageEl && stageEl.ownerDocument) || (typeof document !== 'undefined' ? document : null);
        var win = opts.win || (typeof window !== 'undefined' ? window : null);
        var Core = opts.FormatterCore || DefaultFormatterCore;
        var Prefs = opts.SubtitlePreferences || DefaultSubtitlePrefs;
        var maxActiveLayers = (typeof opts.maxActiveLayers === 'number' && Number.isFinite(opts.maxActiveLayers) && opts.maxActiveLayers >= 1)
            ? Math.floor(opts.maxActiveLayers)
            : DEFAULT_MAX_ACTIVE_LAYERS;
        var getGeometryFn = typeof opts.getGeometry === 'function' ? opts.getGeometry : null;
        var customLayerOrderResolver = typeof opts.resolveLayerOrder === 'function' ? opts.resolveLayerOrder : null;
        var onActiveCuesChange = typeof opts.onActiveCuesChange === 'function' ? opts.onActiveCuesChange : null;
        var onOverflow = typeof opts.onOverflow === 'function' ? opts.onOverflow : null;

        var destroyed = false;
        var visible = true;
        var currentGeometry = null;
        var currentViewerPrefs = opts.viewerPreferences || null;
        var studioSource = null;
        var parsedDocSource = null;
        var formattingStateSource = null;
        var intervalIndex = buildCueIntervalIndex([]);
        var lastIndexRevision = null;
        var lastIndexSignature = '';
        var lastTimeSec = -1;

        // Active rendered DOM layers keyed by cueKey:
        // { cueKey, docIndex, zIndex, el, contentEl, textSignature, styleSignature, placementSignature, anchorGeom }
        var activeLayersByKey = Object.create(null);
        var activeLayerOrder = [];
        var overflowEl = null;
        var lastOverflowCount = 0;

        // Transient drag preview overrides keyed by cueKey: { xPct, yPct, placement }
        var transientPositions = Object.create(null);

        // Boundary timer (scheduled ONLY while video is playing, zero continuous idle rAF!)
        var boundaryTimerId = null;

        // Bounded media-frame / rAF loop active ONLY while an active cue is inside a fade transition
        var respectReducedMotion = opts.respectReducedMotion !== false;
        var reducedMotionOverride = (typeof opts.reducedMotion === 'boolean') ? opts.reducedMotion : null;
        var mediaQueryReducedMotion = null;
        var systemReducedMotion = false;
        if (respectReducedMotion && win && typeof win.matchMedia === 'function') {
            try {
                mediaQueryReducedMotion = win.matchMedia('(prefers-reduced-motion: reduce)');
                systemReducedMotion = Boolean(mediaQueryReducedMotion && mediaQueryReducedMotion.matches);
            } catch (_) {
                mediaQueryReducedMotion = null;
            }
        }

        var fadeLoopActive = false;
        var fadeLoopKind = null; // 'rvfc' | 'raf' | null
        var fadeLoopHandle = null;
        var fadeLoopGeneration = 0;
        var lastKnownNextCueBoundaryMs = null;
        var lastRenderTimeMs = -1;

        var bufferingPaused = false;
        var stats = {
            reconcileCount: 0,
            transientMoveCount: 0,
            overflowCount: 0,
            fadeFrameCount: 0,
            opacityWriteCount: 0,
            domNodeCreateCount: 0
        };

        function isReducedMotionActive() {
            if (!respectReducedMotion) return false;
            if (reducedMotionOverride !== null) return reducedMotionOverride;
            return systemReducedMotion;
        }

        function isDocumentHidden() {
            var activeDoc = (stageEl && stageEl.ownerDocument) || doc;
            return Boolean(activeDoc && activeDoc.hidden === true);
        }

        function clearBoundaryTimer() {
            if (boundaryTimerId !== null) {
                clearTimeout(boundaryTimerId);
                boundaryTimerId = null;
            }
        }

        function stopFadeFrameLoop() {
            fadeLoopGeneration++;
            if (!fadeLoopActive && fadeLoopHandle === null) {
                return;
            }
            var handle = fadeLoopHandle;
            var kind = fadeLoopKind;
            fadeLoopActive = false;
            fadeLoopKind = null;
            fadeLoopHandle = null;
            if (handle !== null) {
                if (kind === 'rvfc' && videoEl && typeof videoEl.cancelVideoFrameCallback === 'function') {
                    try { videoEl.cancelVideoFrameCallback(handle); } catch (_) {}
                } else if (kind === 'raf' && win && typeof win.cancelAnimationFrame === 'function') {
                    try { win.cancelAnimationFrame(handle); } catch (_) {}
                }
            }
        }

        function readCurrentVideoTimeSec() {
            if (videoEl && typeof videoEl.currentTime === 'number' && Number.isFinite(videoEl.currentTime) && videoEl.currentTime >= 0) {
                return videoEl.currentTime;
            }
            return lastTimeSec >= 0 ? lastTimeSec : 0;
        }

        function applyLayerOpacity(rec, evalRes) {
            if (!rec || !rec.el) return;
            var op = evalRes ? evalRes.opacity : 1;
            var opStr = formatOpacityCss(op);
            var phase = evalRes ? evalRes.phase : 'static';
            rec.lastOpacity = op;
            rec.lastFadePhase = phase;
            if (rec.lastOpacityStr !== opStr) {
                rec.el.style.opacity = opStr === '1' ? '' : opStr;
                rec.lastOpacityStr = opStr;
                stats.opacityWriteCount++;
            }
        }

        function scheduleNextBoundaryIfPlaying(curTimeMs, nextFadeTransitionMs) {
            clearBoundaryTimer();
            if (destroyed || !visible || !videoEl || videoEl.paused || videoEl.ended || bufferingPaused || isDocumentHidden()) {
                return;
            }
            var nextBoundaryMs = findNextBoundaryTimeMs(intervalIndex, curTimeMs);
            lastKnownNextCueBoundaryMs = nextBoundaryMs;
            var targetMs = nextBoundaryMs;
            if (typeof nextFadeTransitionMs === 'number' && Number.isFinite(nextFadeTransitionMs) && nextFadeTransitionMs > curTimeMs) {
                if (targetMs === null || nextFadeTransitionMs < targetMs) {
                    targetMs = nextFadeTransitionMs;
                }
            }
            if (targetMs === null) {
                return;
            }
            var rate = (typeof videoEl.playbackRate === 'number' && Number.isFinite(videoEl.playbackRate) && videoEl.playbackRate > 0)
                ? videoEl.playbackRate
                : 1;
            var delayMs = Math.max(16, Math.min(30000, Math.ceil((targetMs - curTimeMs) / rate) + 4));
            boundaryTimerId = setTimeout(function () {
                boundaryTimerId = null;
                if (destroyed || !visible) return;
                renderAtTime(readCurrentVideoTimeSec(), false);
            }, delayMs);
        }

        function onFadeFrameTick(myGen, metadata) {
            if (destroyed || myGen !== fadeLoopGeneration || !visible || !currentGeometry || isReducedMotionActive()
                || !videoEl || videoEl.paused || videoEl.ended || bufferingPaused || isDocumentHidden()) {
                if (myGen === fadeLoopGeneration) {
                    fadeLoopActive = false;
                    fadeLoopKind = null;
                    fadeLoopHandle = null;
                }
                return;
            }
            fadeLoopActive = false;
            fadeLoopKind = null;
            fadeLoopHandle = null;
            stats.fadeFrameCount++;

            var curSec = (metadata && typeof metadata.mediaTime === 'number' && Number.isFinite(metadata.mediaTime) && metadata.mediaTime >= 0)
                ? metadata.mediaTime
                : readCurrentVideoTimeSec();
            var curMs = curSec * 1000;

            // If we crossed a cue start/end boundary or jumped backward, run full reconcile
            var crossedBoundary = (lastRenderTimeMs >= 0 && curMs < lastRenderTimeMs - 2)
                || (lastKnownNextCueBoundaryMs !== null && curMs >= lastKnownNextCueBoundaryMs);
            if (!crossedBoundary) {
                for (var bi = 0; bi < activeLayerOrder.length; bi++) {
                    var bRec = activeLayersByKey[activeLayerOrder[bi]];
                    if (!bRec || curMs < bRec.startMs || curMs > bRec.endMs) {
                        crossedBoundary = true;
                        break;
                    }
                }
            }
            if (crossedBoundary) {
                renderAtTime(curSec, false);
                return;
            }

            // Hot path: update ONLY opacity on active layers (zero DOM creation, zero layout/geometry reads)
            lastTimeSec = curSec;
            lastRenderTimeMs = curMs;
            var anyInTransition = false;
            var earliestNextFadeMs = null;
            for (var i = 0; i < activeLayerOrder.length; i++) {
                var rec = activeLayersByKey[activeLayerOrder[i]];
                if (!rec) continue;
                var evalRes = computeCueEffectOpacity(
                    curMs,
                    rec.startMs,
                    rec.endMs,
                    rec.effFadeInMs,
                    rec.effFadeOutMs,
                    false
                );
                applyLayerOpacity(rec, evalRes);
                if (evalRes.inTransition) {
                    anyInTransition = true;
                } else if (evalRes.nextTransitionMs !== null) {
                    if (earliestNextFadeMs === null || evalRes.nextTransitionMs < earliestNextFadeMs) {
                        earliestNextFadeMs = evalRes.nextTransitionMs;
                    }
                }
            }

            if (anyInTransition) {
                scheduleFadeFrameIfNeeded(true);
            } else {
                scheduleNextBoundaryIfPlaying(curMs, earliestNextFadeMs);
            }
        }

        function scheduleFadeFrameIfNeeded(hasActiveFadeTransition) {
            if (!hasActiveFadeTransition || destroyed || !visible || !currentGeometry || isReducedMotionActive()
                || !videoEl || videoEl.paused || videoEl.ended || bufferingPaused || isDocumentHidden()) {
                stopFadeFrameLoop();
                return;
            }
            if (fadeLoopActive) {
                return;
            }
            var myGen = ++fadeLoopGeneration;
            if (typeof videoEl.requestVideoFrameCallback === 'function') {
                try {
                    fadeLoopActive = true;
                    fadeLoopKind = 'rvfc';
                    fadeLoopHandle = videoEl.requestVideoFrameCallback(function (_now, metadata) {
                        onFadeFrameTick(myGen, metadata);
                    });
                    return;
                } catch (_) {
                    fadeLoopActive = false;
                    fadeLoopKind = null;
                    fadeLoopHandle = null;
                }
            }
            if (win && typeof win.requestAnimationFrame === 'function') {
                fadeLoopActive = true;
                fadeLoopKind = 'raf';
                fadeLoopHandle = win.requestAnimationFrame(function () {
                    onFadeFrameTick(myGen, null);
                });
            }
        }

        function computeTimingSignature(cues) {
            if (!Array.isArray(cues) || cues.length === 0) return '0';
            var parts = new Array(cues.length);
            for (var i = 0; i < cues.length; i++) {
                var c = cues[i];
                parts[i] = (c.cueKey || i) + ':' + c.startMs + '-' + c.endMs;
            }
            return parts.join('|');
        }

        function resolveCuesAndFormatting() {
            if (studioSource && typeof studioSource.getState === 'function') {
                var st = studioSource.getState();
                return {
                    cues: (st && Array.isArray(st.cues)) ? st.cues : [],
                    formattingState: (st && st.formattingState) || null,
                    revisionId: st ? st.revisionId : null,
                    studio: studioSource
                };
            }
            return {
                cues: (parsedDocSource && Array.isArray(parsedDocSource.cues)) ? parsedDocSource.cues : [],
                formattingState: formattingStateSource || null,
                revisionId: null,
                studio: null
            };
        }

        function ensureIntervalIndexFresh(resolved) {
            if (resolved.revisionId !== null && resolved.revisionId === lastIndexRevision) {
                return;
            }
            var sig = computeTimingSignature(resolved.cues);
            if (sig !== lastIndexSignature) {
                intervalIndex = buildCueIntervalIndex(resolved.cues);
                lastIndexSignature = sig;
            }
            lastIndexRevision = resolved.revisionId;
        }

        function resolveCueLines(cue, formattingState, docIndex) {
            var ov = (Core && typeof Core.resolveCueOverride === 'function')
                ? Core.resolveCueOverride(formattingState, cue, docIndex)
                : null;
            if (ov && Array.isArray(ov.lines) && ov.lines.length > 0) {
                return ov.lines;
            }
            return Array.isArray(cue.originalPlainLines) ? cue.originalPlainLines : [];
        }

        function resolveEffectivePlacementForCue(cue, formattingState, docIndex, studio) {
            if (studio && typeof studio.getEffectiveCuePlacement === 'function' && cue.cueKey) {
                return studio.getEffectiveCuePlacement(cue.cueKey);
            }
            var ov = (Core && typeof Core.resolveCueOverride === 'function')
                ? Core.resolveCueOverride(formattingState, cue, docIndex)
                : null;
            if (Core && typeof Core.resolveEffectiveCuePlacement === 'function') {
                return Core.resolveEffectiveCuePlacement(
                    cue,
                    formattingState ? formattingState.trackPlacement : null,
                    ov ? ov.placement : null
                ).placement;
            }
            return { preset: 'default', line: null, lineAlign: null, position: null, positionAlign: null, align: null, size: null };
        }

        function resolveEffectiveStyleForCue(cue, formattingState, docIndex, studio) {
            if (studio && typeof studio.getEffectiveCueStyle === 'function' && cue.cueKey) {
                return studio.getEffectiveCueStyle(cue.cueKey);
            }
            if (Core && typeof Core.resolveEffectiveCueStyle === 'function') {
                return Core.resolveEffectiveCueStyle(formattingState, cue, docIndex);
            }
            return Core && typeof Core.createDefaultStyle === 'function' ? Core.createDefaultStyle() : {};
        }

        function resolveEffectiveEffectForCue(cue, formattingState, docIndex, studio) {
            if (studio && typeof studio.getEffectiveCueEffect === 'function' && cue.cueKey) {
                return studio.getEffectiveCueEffect(cue.cueKey);
            }
            if (Core && typeof Core.resolveEffectiveCueEffect === 'function') {
                return Core.resolveEffectiveCueEffect(formattingState, cue, docIndex);
            }
            return { fadeInMs: 0, fadeOutMs: 0, mode: 'none', hasOverride: false };
        }

        function applyStageGeometryToDom(geom) {
            currentGeometry = (geom && geom.width > 0 && geom.height > 0)
                ? {
                    left: geom.left || 0,
                    top: geom.top || 0,
                    width: geom.width,
                    height: geom.height
                }
                : null;
            if (!stageEl) return;
            var shouldShow = Boolean(visible && currentGeometry);
            stageEl.hidden = !shouldShow;
            if (!shouldShow) return;
            stageEl.style.left = Math.round(currentGeometry.left) + 'px';
            stageEl.style.top = Math.round(currentGeometry.top) + 'px';
            stageEl.style.width = Math.max(1, Math.round(currentGeometry.width)) + 'px';
            stageEl.style.height = Math.max(1, Math.round(currentGeometry.height)) + 'px';
        }

        function applyLayerPlacementStyles(layerEl, anchorGeom) {
            layerEl.style.left = anchorGeom.xPct + '%';
            layerEl.style.top = anchorGeom.yPct + '%';
            layerEl.style.maxWidth = anchorGeom.sizePct + '%';
            layerEl.style.textAlign = anchorGeom.textAlign;
            layerEl.style.transform = 'translate(' + anchorGeom.tx + ', ' + anchorGeom.ty + ')';
            layerEl.setAttribute('data-anchor-x', String(anchorGeom.xPct));
            layerEl.setAttribute('data-anchor-y', String(anchorGeom.yPct));
            layerEl.setAttribute('data-h-anchor', anchorGeom.hAnchor);
            layerEl.setAttribute('data-v-anchor', anchorGeom.vAnchor);
        }

        function applyLayerTypographyStyles(layerEl, contentEl, renderedStyle) {
            layerEl.style.fontFamily = renderedStyle.fontFamily;
            layerEl.style.fontSize = renderedStyle.fontSizePx + 'px';
            layerEl.style.lineHeight = renderedStyle.lineHeight;
            layerEl.style.fontWeight = renderedStyle.fontWeight;
            layerEl.style.fontStyle = renderedStyle.fontStyle;
            layerEl.style.textDecoration = renderedStyle.textDecoration;
            layerEl.style.color = renderedStyle.color;
            layerEl.style.textShadow = renderedStyle.textShadow;
            contentEl.style.backgroundColor = renderedStyle.backgroundColor;
            if (layerEl.classList) {
                layerEl.classList.toggle('is-bg-transparent', renderedStyle.backgroundTransparent);
                layerEl.classList.toggle('is-author-locked', renderedStyle.authorLock);
            }
            layerEl.setAttribute('data-author-lock', renderedStyle.authorLock ? 'true' : 'false');
        }

        function clearOverflowDom() {
            if (overflowEl && overflowEl.parentNode) {
                overflowEl.parentNode.removeChild(overflowEl);
            }
            overflowEl = null;
            lastOverflowCount = 0;
            stats.overflowCount = 0;
        }

        function getActiveDoc() {
            return (stageEl && stageEl.ownerDocument) || doc;
        }

        function renderOverflowContainer(overflowEntries, formattingState) {
            var activeDoc = getActiveDoc();
            if (!stageEl || !activeDoc || !overflowEntries || overflowEntries.length === 0) {
                clearOverflowDom();
                return;
            }
            if (!overflowEl || (overflowEl.ownerDocument && overflowEl.ownerDocument !== activeDoc)) {
                if (overflowEl && overflowEl.parentNode) {
                    overflowEl.parentNode.removeChild(overflowEl);
                }
                overflowEl = activeDoc.createElement('div');
                overflowEl.className = 'kl-sub-overflow-layer';
                overflowEl.setAttribute('data-kl-sub-overflow', 'true');
                stageEl.appendChild(overflowEl);
            }
            overflowEl.replaceChildren();
            var badge = activeDoc.createElement('div');
            badge.className = 'kl-sub-overflow-badge';
            badge.textContent = '+' + overflowEntries.length + ' phụ đề đồng thời vượt giới hạn lớp riêng (' + maxActiveLayers + ')';
            overflowEl.appendChild(badge);

            var body = activeDoc.createElement('div');
            for (var oi = 0; oi < overflowEntries.length; oi++) {
                if (oi > 0) {
                    body.appendChild(activeDoc.createElement('br'));
                }
                var oLines = resolveCueLines(overflowEntries[oi].cue, formattingState, overflowEntries[oi].docIndex);
                body.appendChild(renderSafeCueLinesToFragment(activeDoc, oLines));
            }
            overflowEl.appendChild(body);
            lastOverflowCount = overflowEntries.length;
            stats.overflowCount = overflowEntries.length;
            if (onOverflow) {
                try {
                    onOverflow({
                        limit: maxActiveLayers,
                        overflowCount: overflowEntries.length,
                        totalActiveCount: maxActiveLayers + overflowEntries.length
                    });
                } catch (_) {}
            }
        }

        function clearAllDomLayers() {
            var keys = Object.keys(activeLayersByKey);
            for (var i = 0; i < keys.length; i++) {
                var rec = activeLayersByKey[keys[i]];
                if (rec && rec.el && rec.el.parentNode) {
                    rec.el.parentNode.removeChild(rec.el);
                }
            }
            activeLayersByKey = Object.create(null);
            activeLayerOrder = [];
            clearOverflowDom();
        }

        function renderAtTime(timeSeconds, forceRefresh) {
            if (destroyed || !stageEl || !doc) return [];
            var safeSec = (typeof timeSeconds === 'number' && Number.isFinite(timeSeconds) && timeSeconds >= 0)
                ? timeSeconds
                : 0;
            lastTimeSec = safeSec;

            if (!visible) {
                stageEl.hidden = true;
                clearBoundaryTimer();
                stopFadeFrameLoop();
                return [];
            }

            if (getGeometryFn) {
                applyStageGeometryToDom(getGeometryFn());
            }
            if (!currentGeometry) {
                stageEl.hidden = true;
                clearBoundaryTimer();
                stopFadeFrameLoop();
                return [];
            }

            var resolved = resolveCuesAndFormatting();
            ensureIntervalIndexFresh(resolved);

            var exactTimeMs = safeSec * 1000;
            var timeMs = Math.round(exactTimeMs);
            lastRenderTimeMs = exactTimeMs;
            var activeEntries = queryActiveCuesAtTimeMs(intervalIndex, timeMs);
            var layerEntries = activeEntries.length > maxActiveLayers
                ? activeEntries.slice(0, maxActiveLayers)
                : activeEntries;
            var overflowEntries = activeEntries.length > maxActiveLayers
                ? activeEntries.slice(maxActiveLayers)
                : [];

            var nextKeyMap = Object.create(null);
            for (var n = 0; n < layerEntries.length; n++) {
                nextKeyMap[layerEntries[n].cueKey] = true;
            }

            // Remove inactive DOM layers
            var existingKeys = Object.keys(activeLayersByKey);
            var activeSetChanged = false;
            for (var ek = 0; ek < existingKeys.length; ek++) {
                var oldKey = existingKeys[ek];
                if (!nextKeyMap[oldKey]) {
                    var oldRec = activeLayersByKey[oldKey];
                    if (oldRec && oldRec.el && oldRec.el.parentNode) {
                        oldRec.el.parentNode.removeChild(oldRec.el);
                    }
                    delete activeLayersByKey[oldKey];
                    activeSetChanged = true;
                }
            }

            var nextOrder = [];
            var reducedMotionNow = isReducedMotionActive();
            var anyActiveInFadeTransition = false;
            var earliestNextFadeTransitionMs = null;

            for (var i = 0; i < layerEntries.length; i++) {
                var entry = layerEntries[i];
                var cue = entry.cue;
                var cueKey = entry.cueKey;
                var docIdx = entry.docIndex;
                var zIdx = resolveLayerZIndex(cue, docIdx, customLayerOrderResolver);
                var lines = resolveCueLines(cue, resolved.formattingState, docIdx);
                var effPlacement = resolveEffectivePlacementForCue(cue, resolved.formattingState, docIdx, resolved.studio);

                // Honor active transient drag override without mutating committed document state
                var transient = transientPositions[cueKey] || null;
                var effectivePlacementForRender = transient
                    ? Object.assign({}, transient.placement || effPlacement, { position: transient.xPct, line: transient.yPct })
                    : effPlacement;
                var anchorGeom = resolveAnchorGeometry(effectivePlacementForRender);

                var effStyle = resolveEffectiveStyleForCue(cue, resolved.formattingState, docIdx, resolved.studio);
                var effEffect = resolveEffectiveEffectForCue(cue, resolved.formattingState, docIdx, resolved.studio);
                var renderedStyle = resolveRenderedCueStyle(effStyle, currentViewerPrefs, {
                    FormatterCore: Core,
                    SubtitlePreferences: Prefs,
                    frameHeightPx: currentGeometry.height
                });

                var textSig = lines.join('\n');
                var placementSig = anchorGeom.xPct + '|' + anchorGeom.yPct + '|' + anchorGeom.sizePct
                    + '|' + anchorGeom.hAnchor + '|' + anchorGeom.vAnchor + '|' + anchorGeom.textAlign + '|' + zIdx;
                var styleSig = renderedStyle.fontFamily + '|' + renderedStyle.fontSizePx + '|' + renderedStyle.lineHeight
                    + '|' + renderedStyle.fontWeight + '|' + renderedStyle.fontStyle + '|' + renderedStyle.textDecoration
                    + '|' + renderedStyle.color + '|' + renderedStyle.backgroundColor + '|' + renderedStyle.textShadow
                    + '|' + renderedStyle.authorLock;

                var activeDoc = getActiveDoc();
                var rec = activeLayersByKey[cueKey];
                if (!rec || (rec.el && rec.el.ownerDocument && rec.el.ownerDocument !== activeDoc)) {
                    if (rec && rec.el && rec.el.parentNode) {
                        rec.el.parentNode.removeChild(rec.el);
                    }
                    var layerEl = activeDoc.createElement('div');
                    layerEl.className = 'kl-sub-layer';
                    layerEl.setAttribute('data-cue-key', cueKey);
                    layerEl.setAttribute('data-cue-index', String(docIdx));
                    var contentEl = activeDoc.createElement('span');
                    contentEl.className = 'kl-sub-layer-content';
                    layerEl.appendChild(contentEl);
                    stageEl.appendChild(layerEl);
                    stats.domNodeCreateCount++;
                    rec = {
                        cueKey: cueKey,
                        docIndex: docIdx,
                        zIndex: zIdx,
                        startMs: entry.startMs,
                        endMs: entry.endMs,
                        effFadeInMs: 0,
                        effFadeOutMs: 0,
                        lastOpacity: 1,
                        lastOpacityStr: '1',
                        lastFadePhase: 'static',
                        el: layerEl,
                        contentEl: contentEl,
                        textSignature: null,
                        placementSignature: null,
                        styleSignature: null,
                        anchorGeom: anchorGeom
                    };
                    activeLayersByKey[cueKey] = rec;
                    activeSetChanged = true;
                }

                rec.docIndex = docIdx;
                rec.zIndex = zIdx;
                rec.startMs = entry.startMs;
                rec.endMs = entry.endMs;
                rec.effFadeInMs = effEffect ? effEffect.fadeInMs : 0;
                rec.effFadeOutMs = effEffect ? effEffect.fadeOutMs : 0;
                rec.anchorGeom = anchorGeom;
                rec.el.setAttribute('data-cue-index', String(docIdx));
                rec.el.style.zIndex = String(zIdx);

                if (forceRefresh || rec.textSignature !== textSig) {
                    rec.contentEl.replaceChildren(renderSafeCueLinesToFragment(activeDoc, lines));
                    rec.textSignature = textSig;
                }
                if (forceRefresh || rec.placementSignature !== placementSig) {
                    applyLayerPlacementStyles(rec.el, anchorGeom);
                    rec.placementSignature = placementSig;
                }
                if (forceRefresh || rec.styleSignature !== styleSig) {
                    applyLayerTypographyStyles(rec.el, rec.contentEl, renderedStyle);
                    rec.styleSignature = styleSig;
                }

                var opacityEval = computeCueEffectOpacity(
                    exactTimeMs,
                    rec.startMs,
                    rec.endMs,
                    rec.effFadeInMs,
                    rec.effFadeOutMs,
                    reducedMotionNow
                );
                applyLayerOpacity(rec, opacityEval);
                if (opacityEval.inTransition) {
                    anyActiveInFadeTransition = true;
                } else if (opacityEval.nextTransitionMs !== null) {
                    if (earliestNextFadeTransitionMs === null || opacityEval.nextTransitionMs < earliestNextFadeTransitionMs) {
                        earliestNextFadeTransitionMs = opacityEval.nextTransitionMs;
                    }
                }

                nextOrder.push(cueKey);
            }

            if (overflowEntries.length > 0) {
                renderOverflowContainer(overflowEntries, resolved.formattingState);
            } else if (overflowEl) {
                clearOverflowDom();
            }

            if (activeLayerOrder.join(',') !== nextOrder.join(',')) {
                activeSetChanged = true;
            }
            activeLayerOrder = nextOrder;
            stats.reconcileCount++;

            scheduleNextBoundaryIfPlaying(exactTimeMs, earliestNextFadeTransitionMs);
            scheduleFadeFrameIfNeeded(anyActiveInFadeTransition);

            if (activeSetChanged && onActiveCuesChange) {
                try {
                    onActiveCuesChange(activeLayerOrder.slice(), {
                        overflowCount: lastOverflowCount,
                        timeMs: timeMs
                    });
                } catch (_) {}
            }
            return activeLayerOrder.slice();
        }

        function setTransientCuePosition(cueKey, xPct, yPct, placement) {
            if (destroyed || !cueKey) return false;
            var safeX = clampPercent(xPct, 0, 100, 50);
            var safeY = clampPercent(yPct, 0, 100, 88);
            transientPositions[cueKey] = { xPct: safeX, yPct: safeY, placement: placement || null };
            stats.transientMoveCount++;

            // O(1) direct DOM update of ONLY the dragged cue layer: zero full reconcile,
            // zero serialization, zero mutation of sibling layers!
            var rec = activeLayersByKey[cueKey];
            if (rec && rec.el) {
                var mergedP = Object.assign({}, placement || {}, { position: safeX, line: safeY });
                var anchorGeom = resolveAnchorGeometry(mergedP);
                rec.anchorGeom = anchorGeom;
                applyLayerPlacementStyles(rec.el, anchorGeom);
                rec.placementSignature = anchorGeom.xPct + '|' + anchorGeom.yPct + '|' + anchorGeom.sizePct
                    + '|' + anchorGeom.hAnchor + '|' + anchorGeom.vAnchor + '|' + anchorGeom.textAlign + '|' + rec.zIndex;
                return true;
            }
            return false;
        }

        function clearTransientCuePosition(cueKey) {
            if (cueKey) {
                if (!transientPositions[cueKey]) return;
                delete transientPositions[cueKey];
            } else {
                transientPositions = Object.create(null);
            }
            if (!destroyed && visible) {
                renderAtTime(readCurrentVideoTimeSec(), false);
            }
        }

        function getRenderedCueBounds(cueKey) {
            if (destroyed || !cueKey || !stageEl) return null;
            var rec = activeLayersByKey[cueKey];
            if (!rec || !rec.el || typeof rec.el.getBoundingClientRect !== 'function' || typeof stageEl.getBoundingClientRect !== 'function') {
                return null;
            }
            var stageRect = stageEl.getBoundingClientRect();
            var cueRect = rec.el.getBoundingClientRect();
            if (!stageRect || !(stageRect.width > 0) || !(stageRect.height > 0)) {
                return null;
            }
            if (!cueRect || !(cueRect.width > 0) || !(cueRect.height > 0)) {
                return null;
            }
            var left = cueRect.left - stageRect.left;
            var top = cueRect.top - stageRect.top;
            var width = cueRect.width;
            var height = cueRect.height;
            var ag = rec.anchorGeom || { xPct: 50, yPct: 88 };
            return {
                left: Number(left.toFixed(2)),
                top: Number(top.toFixed(2)),
                width: Number(width.toFixed(2)),
                height: Number(height.toFixed(2)),
                right: Number((left + width).toFixed(2)),
                bottom: Number((top + height).toFixed(2)),
                anchorX: Number(((ag.xPct / 100) * stageRect.width).toFixed(2)),
                anchorY: Number(((ag.yPct / 100) * stageRect.height).toFixed(2)),
                zIndex: rec.zIndex,
                docIndex: rec.docIndex
            };
        }

        function findOverlappingActiveCueKeys(cueKey) {
            if (destroyed || !cueKey || activeLayerOrder.length < 2) return [];
            var targetBounds = getRenderedCueBounds(cueKey);
            if (!targetBounds) {
                // Fallback when running in non-layout DOM mocks: compare anchor coordinates directly
                var targetRec = activeLayersByKey[cueKey];
                if (!targetRec || !targetRec.anchorGeom) return [];
                var near = [];
                for (var fi = 0; fi < activeLayerOrder.length; fi++) {
                    var fk = activeLayerOrder[fi];
                    var fRec = activeLayersByKey[fk];
                    if (!fRec || !fRec.anchorGeom) continue;
                    if (Math.abs(fRec.anchorGeom.xPct - targetRec.anchorGeom.xPct) <= 25
                        && Math.abs(fRec.anchorGeom.yPct - targetRec.anchorGeom.yPct) <= 15) {
                        near.push(fk);
                    }
                }
                return near.length > 1 ? near : [];
            }
            var overlapping = [];
            for (var i = 0; i < activeLayerOrder.length; i++) {
                var k = activeLayerOrder[i];
                if (k === cueKey) {
                    overlapping.push(k);
                    continue;
                }
                var b = getRenderedCueBounds(k);
                if (b && boxesIntersect(targetBounds, b)) {
                    overlapping.push(k);
                }
            }
            return overlapping.length > 1 ? overlapping : [];
        }

        function findActiveCueKeysAtPoint(clientX, clientY) {
            if (destroyed || !stageEl || !Number.isFinite(clientX) || !Number.isFinite(clientY)) {
                return [];
            }
            if (typeof stageEl.getBoundingClientRect !== 'function') return [];
            var stageRect = stageEl.getBoundingClientRect();
            if (!stageRect || !(stageRect.width > 0) || !(stageRect.height > 0)) return [];
            var relX = clientX - stageRect.left;
            var relY = clientY - stageRect.top;
            var hits = [];
            for (var i = 0; i < activeLayerOrder.length; i++) {
                var k = activeLayerOrder[i];
                var b = getRenderedCueBounds(k);
                if (b && relX >= b.left && relX <= b.right && relY >= b.top && relY <= b.bottom) {
                    hits.push(k);
                }
            }
            return hits;
        }

        function onVideoTimeEvent() {
            if (destroyed || !visible) return;
            renderAtTime(readCurrentVideoTimeSec(), false);
        }

        function onVideoPlayingOrResume() {
            bufferingPaused = false;
            onVideoTimeEvent();
        }

        function onVideoBufferingOrStalled() {
            bufferingPaused = true;
            clearBoundaryTimer();
            stopFadeFrameLoop();
        }

        function onVideoPauseOrEnded() {
            bufferingPaused = false;
            clearBoundaryTimer();
            stopFadeFrameLoop();
            if (!destroyed && visible) {
                renderAtTime(readCurrentVideoTimeSec(), false);
            }
        }

        function onDocumentVisibilityChange() {
            if (destroyed) return;
            if (isDocumentHidden()) {
                clearBoundaryTimer();
                stopFadeFrameLoop();
            } else if (visible) {
                renderAtTime(readCurrentVideoTimeSec(), false);
            }
        }

        function onReducedMotionMediaChange(ev) {
            systemReducedMotion = Boolean(ev && ev.matches);
            if (!destroyed && visible) {
                if (isReducedMotionActive()) {
                    stopFadeFrameLoop();
                }
                renderAtTime(readCurrentVideoTimeSec(), false);
            }
        }

        var boundVideoListeners = [];
        function bindVideoEvents() {
            if (!videoEl || typeof videoEl.addEventListener !== 'function') return;
            var pairs = [
                ['timeupdate', onVideoTimeEvent],
                ['seeked', onVideoTimeEvent],
                ['loadedmetadata', onVideoTimeEvent],
                ['play', onVideoPlayingOrResume],
                ['playing', onVideoPlayingOrResume],
                ['ratechange', onVideoTimeEvent],
                ['waiting', onVideoBufferingOrStalled],
                ['stalled', onVideoBufferingOrStalled],
                ['pause', onVideoPauseOrEnded],
                ['ended', onVideoPauseOrEnded]
            ];
            for (var i = 0; i < pairs.length; i++) {
                videoEl.addEventListener(pairs[i][0], pairs[i][1]);
                boundVideoListeners.push(pairs[i]);
            }
        }
        bindVideoEvents();

        if (doc && typeof doc.addEventListener === 'function') {
            doc.addEventListener('visibilitychange', onDocumentVisibilityChange);
        }
        if (mediaQueryReducedMotion) {
            if (typeof mediaQueryReducedMotion.addEventListener === 'function') {
                mediaQueryReducedMotion.addEventListener('change', onReducedMotionMediaChange);
            } else if (typeof mediaQueryReducedMotion.addListener === 'function') {
                mediaQueryReducedMotion.addListener(onReducedMotionMediaChange);
            }
        }

        function setStudioSource(studio) {
            if (destroyed) return;
            stopFadeFrameLoop();
            studioSource = studio || null;
            parsedDocSource = null;
            formattingStateSource = null;
            lastIndexRevision = null;
            lastIndexSignature = '';
            transientPositions = Object.create(null);
            renderAtTime(readCurrentVideoTimeSec(), true);
        }

        function setParsedDocument(parsedDoc, formattingState) {
            if (destroyed) return;
            stopFadeFrameLoop();
            studioSource = null;
            parsedDocSource = parsedDoc || null;
            formattingStateSource = formattingState || null;
            lastIndexRevision = null;
            lastIndexSignature = '';
            transientPositions = Object.create(null);
            renderAtTime(readCurrentVideoTimeSec(), true);
        }

        function setGeometry(geom) {
            if (destroyed) return;
            applyStageGeometryToDom(geom);
            if (visible && currentGeometry) {
                renderAtTime(readCurrentVideoTimeSec(), false);
            }
        }

        function setViewerPreferences(prefs) {
            if (destroyed) return;
            currentViewerPrefs = prefs || null;
            if (visible && currentGeometry) {
                renderAtTime(readCurrentVideoTimeSec(), true);
            }
        }

        function setReducedMotion(nextOverride) {
            if (destroyed) return;
            reducedMotionOverride = (typeof nextOverride === 'boolean') ? nextOverride : null;
            if (isReducedMotionActive()) {
                stopFadeFrameLoop();
            }
            if (visible && currentGeometry) {
                renderAtTime(readCurrentVideoTimeSec(), false);
            }
        }

        function setVisible(nextVisible) {
            if (destroyed) return;
            var next = Boolean(nextVisible);
            if (visible === next) return;
            visible = next;
            if (!visible) {
                clearBoundaryTimer();
                stopFadeFrameLoop();
                clearAllDomLayers();
                if (stageEl) stageEl.hidden = true;
            } else {
                if (getGeometryFn) applyStageGeometryToDom(getGeometryFn());
                renderAtTime(readCurrentVideoTimeSec(), true);
            }
        }

        function clear() {
            clearBoundaryTimer();
            stopFadeFrameLoop();
            transientPositions = Object.create(null);
            studioSource = null;
            parsedDocSource = null;
            formattingStateSource = null;
            intervalIndex = buildCueIntervalIndex([]);
            lastIndexRevision = null;
            lastIndexSignature = '';
            lastKnownNextCueBoundaryMs = null;
            lastRenderTimeMs = -1;
            clearAllDomLayers();
            if (stageEl) stageEl.hidden = true;
        }

        function destroy() {
            if (destroyed) return;
            destroyed = true;
            clearBoundaryTimer();
            stopFadeFrameLoop();
            for (var i = 0; i < boundVideoListeners.length; i++) {
                try {
                    videoEl.removeEventListener(boundVideoListeners[i][0], boundVideoListeners[i][1]);
                } catch (_) {}
            }
            boundVideoListeners.length = 0;
            if (doc && typeof doc.removeEventListener === 'function') {
                try { doc.removeEventListener('visibilitychange', onDocumentVisibilityChange); } catch (_) {}
            }
            if (mediaQueryReducedMotion) {
                if (typeof mediaQueryReducedMotion.removeEventListener === 'function') {
                    try { mediaQueryReducedMotion.removeEventListener('change', onReducedMotionMediaChange); } catch (_) {}
                } else if (typeof mediaQueryReducedMotion.removeListener === 'function') {
                    try { mediaQueryReducedMotion.removeListener(onReducedMotionMediaChange); } catch (_) {}
                }
                mediaQueryReducedMotion = null;
            }
            clearAllDomLayers();
            transientPositions = Object.create(null);
            studioSource = null;
            parsedDocSource = null;
            formattingStateSource = null;
            if (stageEl) stageEl.hidden = true;
        }

        return {
            setStudioSource: setStudioSource,
            setParsedDocument: setParsedDocument,
            setGeometry: setGeometry,
            setViewerPreferences: setViewerPreferences,
            setReducedMotion: setReducedMotion,
            setVisible: setVisible,
            renderAtTime: renderAtTime,
            setTransientCuePosition: setTransientCuePosition,
            clearTransientCuePosition: clearTransientCuePosition,
            getRenderedCueBounds: getRenderedCueBounds,
            findOverlappingActiveCueKeys: findOverlappingActiveCueKeys,
            findActiveCueKeysAtPoint: findActiveCueKeysAtPoint,
            getActiveCueStates: function () {
                return activeLayerOrder.map(function (k) {
                    var rec = activeLayersByKey[k];
                    return {
                        cueKey: k,
                        docIndex: rec ? rec.docIndex : -1,
                        zIndex: rec ? rec.zIndex : 10,
                        opacity: rec ? rec.lastOpacity : 1,
                        fadePhase: rec ? rec.lastFadePhase : 'static',
                        effect: rec ? { fadeInMs: rec.effFadeInMs, fadeOutMs: rec.effFadeOutMs } : { fadeInMs: 0, fadeOutMs: 0 },
                        bounds: getRenderedCueBounds(k),
                        anchorGeom: rec ? rec.anchorGeom : null
                    };
                });
            },
            getStats: function () {
                return {
                    activeCount: activeLayerOrder.length + lastOverflowCount,
                    renderedLayerCount: activeLayerOrder.length,
                    overflowCount: lastOverflowCount,
                    reconcileCount: stats.reconcileCount,
                    transientMoveCount: stats.transientMoveCount,
                    fadeFrameCount: stats.fadeFrameCount,
                    opacityWriteCount: stats.opacityWriteCount,
                    domNodeCreateCount: stats.domNodeCreateCount,
                    fadeLoopActive: fadeLoopActive,
                    fadeLoopKind: fadeLoopKind,
                    reducedMotionActive: isReducedMotionActive(),
                    boundaryTimerActive: boundaryTimerId !== null,
                    visible: visible,
                    destroyed: destroyed
                };
            },
            clear: clear,
            destroy: destroy
        };
    }

    return {
        DEFAULT_MAX_ACTIVE_LAYERS: DEFAULT_MAX_ACTIVE_LAYERS,
        RENDERER_CONTRACT: RENDERER_CONTRACT,
        decodeWebVttEntities: decodeWebVttEntities,
        tokenizeSafeCueLine: tokenizeSafeCueLine,
        renderSafeCueLinesToFragment: renderSafeCueLinesToFragment,
        evaluateTrackLayerEligibility: evaluateTrackLayerEligibility,
        buildCueIntervalIndex: buildCueIntervalIndex,
        queryActiveCuesAtTimeMs: queryActiveCuesAtTimeMs,
        findNextBoundaryTimeMs: findNextBoundaryTimeMs,
        resolveAnchorGeometry: resolveAnchorGeometry,
        resolveRenderedCueStyle: resolveRenderedCueStyle,
        computeCueEffectOpacity: computeCueEffectOpacity,
        resolveLayerZIndex: resolveLayerZIndex,
        createSubtitleLayerRenderer: createSubtitleLayerRenderer
    };
}));
