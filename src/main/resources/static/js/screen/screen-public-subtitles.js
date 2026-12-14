/**
 * Public Watch Shared Independent Subtitle Controller (MS08-H7C0B).
 *
 * Coordinates subtitle track discovery, bounded on-demand WebVTT fetching & caching,
 * conservative track eligibility evaluation, single-path presentation ownership
 * (independent custom layers vs native <track> fallback), viewer preference updates,
 * and surface-aware transitions (fullscreen, Document PiP, Native Video PiP).
 *
 * Reuses:
 * - ScreenWebVttFormatterCore (parseWebVtt, deriveInitialFormattingState)
 * - ScreenSubtitleLayerRenderer (evaluateTrackLayerEligibility, createSubtitleLayerRenderer)
 * - ScreenSubtitlePreferences (sanitizePreferences)
 */
(function (root, factory) {
    if (typeof define === 'function' && define.amd) {
        define([], function () {
            return factory(
                root.ScreenWebVttFormatterCore,
                root.ScreenSubtitleLayerRenderer,
                root.ScreenSubtitlePreferences
            );
        });
    } else if (typeof module === 'object' && module.exports) {
        var core = null;
        var layerRenderer = null;
        var prefs = null;
        try { core = require('./screen-webvtt-formatter-core.js'); } catch (_) {}
        try { layerRenderer = require('./screen-subtitle-layer-renderer.js'); } catch (_) {}
        try { prefs = require('./screen-subtitle-preferences.js'); } catch (_) {}
        module.exports = factory(core, layerRenderer, prefs);
    } else {
        root.ScreenPublicSubtitles = factory(
            root.ScreenWebVttFormatterCore,
            root.ScreenSubtitleLayerRenderer,
            root.ScreenSubtitlePreferences
        );
    }
}(typeof globalThis !== 'undefined' ? globalThis : (typeof self !== 'undefined' ? self : this), function (
    DefaultFormatterCore,
    DefaultLayerRenderer,
    DefaultSubtitlePrefs
) {
    'use strict';

    var MODES = Object.freeze({
        OFF: 'off',
        LOADING: 'loading',
        INDEPENDENT: 'independent',
        NATIVE_FALLBACK: 'native-fallback',
        ERROR: 'error'
    });

    var DEFAULT_MAX_CACHE_ENTRIES = 8;

    function isSubtitleTrackKind(kind) {
        return !kind || kind === 'subtitles' || kind === 'captions';
    }

    function normalizeTrackUrl(rawUrl) {
        if (!rawUrl || typeof rawUrl !== 'string') return '';
        return rawUrl.trim();
    }

    function createBoundedCache(maxEntries) {
        var limit = (typeof maxEntries === 'number' && maxEntries >= 1) ? Math.floor(maxEntries) : DEFAULT_MAX_CACHE_ENTRIES;
        var map = new Map();

        function get(key) {
            if (!key || !map.has(key)) return null;
            var val = map.get(key);
            // Refresh LRU recency
            map.delete(key);
            map.set(key, val);
            return val;
        }

        function set(key, value) {
            if (!key) return;
            if (map.has(key)) {
                map.delete(key);
            }
            map.set(key, value);
            while (map.size > limit) {
                var oldestKey = map.keys().next().value;
                map.delete(oldestKey);
            }
        }

        function clear() {
            map.clear();
        }

        return {
            get: get,
            set: set,
            has: function (key) { return Boolean(key && map.has(key)); },
            size: function () { return map.size; },
            clear: clear
        };
    }

    /**
     * Discovers subtitle tracks from <track> DOM elements and video.textTracks,
     * keeping exact alignment with video.textTracks indices used by native UI and Settings.
     */
    function discoverVideoSubtitleTracks(videoEl) {
        if (!videoEl) return [];
        var trackEls = [];
        if (typeof videoEl.querySelectorAll === 'function') {
            var rawEls = videoEl.querySelectorAll('track');
            for (var e = 0; e < rawEls.length; e++) {
                var el = rawEls[e];
                var elKind = (el && typeof el.getAttribute === 'function') ? el.getAttribute('kind') : (el && el.kind);
                if (isSubtitleTrackKind(elKind)) {
                    trackEls.push(el);
                }
            }
        }

        var textTracks = videoEl.textTracks;
        var results = [];
        var usedTrackElIndices = {};

        if (textTracks && typeof textTracks.length === 'number' && textTracks.length > 0) {
            var subIdx = 0;
            for (var i = 0; i < textTracks.length; i++) {
                var tt = textTracks[i];
                if (!tt || !isSubtitleTrackKind(tt.kind)) continue;

                // Match corresponding <track> DOM element by reference, then label/lang, then subtitle order
                var matchedEl = null;
                var matchedElIdx = -1;
                for (var j = 0; j < trackEls.length; j++) {
                    if (usedTrackElIndices[j]) continue;
                    if (trackEls[j].track && trackEls[j].track === tt) {
                        matchedEl = trackEls[j];
                        matchedElIdx = j;
                        break;
                    }
                }
                if (!matchedEl) {
                    for (var k = 0; k < trackEls.length; k++) {
                        if (usedTrackElIndices[k]) continue;
                        var elLabel = (typeof trackEls[k].getAttribute === 'function' ? trackEls[k].getAttribute('label') : trackEls[k].label) || '';
                        var elLang = (typeof trackEls[k].getAttribute === 'function' ? trackEls[k].getAttribute('srclang') : trackEls[k].srclang) || '';
                        if ((tt.label && elLabel === tt.label) && (!tt.language || !elLang || elLang === tt.language)) {
                            matchedEl = trackEls[k];
                            matchedElIdx = k;
                            break;
                        }
                    }
                }
                if (!matchedEl && subIdx < trackEls.length && !usedTrackElIndices[subIdx]) {
                    matchedEl = trackEls[subIdx];
                    matchedElIdx = subIdx;
                }
                if (matchedElIdx >= 0) {
                    usedTrackElIndices[matchedElIdx] = true;
                }

                var rawSrc = (matchedEl && typeof matchedEl.getAttribute === 'function' && matchedEl.getAttribute('src'))
                    || (matchedEl && matchedEl.src)
                    || tt.src
                    || '';
                var isDefault = Boolean(
                    (matchedEl && (matchedEl.default === true || (typeof matchedEl.hasAttribute === 'function' && matchedEl.hasAttribute('default'))))
                );
                var label = tt.label
                    || (matchedEl && typeof matchedEl.getAttribute === 'function' && matchedEl.getAttribute('label'))
                    || tt.language
                    || (matchedEl && typeof matchedEl.getAttribute === 'function' && matchedEl.getAttribute('srclang'))
                    || ('Phụ đề ' + (subIdx + 1));
                var lang = tt.language
                    || (matchedEl && typeof matchedEl.getAttribute === 'function' && matchedEl.getAttribute('srclang'))
                    || '';

                results.push({
                    index: subIdx,
                    textTrackIndex: i,
                    src: normalizeTrackUrl(rawSrc),
                    label: label,
                    language: lang,
                    isDefault: isDefault,
                    trackEl: matchedEl,
                    textTrack: tt
                });
                subIdx++;
            }
            return results;
        }

        // Fallback when video.textTracks is empty/unpopulated yet (e.g. before DOM/media upgrade)
        for (var t = 0; t < trackEls.length; t++) {
            var te = trackEls[t];
            var teSrc = (typeof te.getAttribute === 'function' && te.getAttribute('src')) || te.src || '';
            var teLabel = (typeof te.getAttribute === 'function' && te.getAttribute('label')) || te.label || '';
            var teLang = (typeof te.getAttribute === 'function' && te.getAttribute('srclang')) || te.srclang || '';
            var teDef = Boolean(te.default === true || (typeof te.hasAttribute === 'function' && te.hasAttribute('default')));
            results.push({
                index: t,
                textTrackIndex: t,
                src: normalizeTrackUrl(teSrc),
                label: teLabel || teLang || ('Phụ đề ' + (t + 1)),
                language: teLang,
                isDefault: teDef,
                trackEl: te,
                textTrack: te.track || null
            });
        }
        return results;
    }

    /**
     * Creates a single-owner Public Watch subtitle controller managing independent layers
     * and native <track> fallback with strict presentation exclusivity.
     */
    function createPublicSubtitleController(options) {
        var opts = options || {};
        var videoEl = opts.videoEl || null;
        var stageEl = opts.stageEl || null;
        var doc = opts.doc || (stageEl && stageEl.ownerDocument) || (typeof document !== 'undefined' ? document : null);
        var Core = opts.FormatterCore || DefaultFormatterCore;
        var LayerApi = opts.LayerRenderer || DefaultLayerRenderer;
        var PrefsApi = opts.SubtitlePreferences || DefaultSubtitlePrefs;
        var fetchFn = opts.fetchFn || (typeof fetch === 'function' ? fetch.bind(globalThis) : null);
        var AbortControllerCtor = opts.AbortControllerCtor || (typeof AbortController === 'function' ? AbortController : null);
        var getGeometryFn = typeof opts.getGeometry === 'function' ? opts.getGeometry : null;
        var onStateChange = typeof opts.onStateChange === 'function' ? opts.onStateChange : null;
        var onNativeFallbackSync = typeof opts.onNativeFallbackSync === 'function' ? opts.onNativeFallbackSync : null;

        var parsedCache = createBoundedCache(opts.maxCacheEntries || DEFAULT_MAX_CACHE_ENTRIES);
        var destroyed = false;
        var internalTrackMutation = false;
        var selectionToken = 0;
        var activeAbortController = null;

        var tracks = [];
        var selectedIndex = -1;
        var mode = MODES.OFF;
        var eligibility = null;
        var fallbackReason = null;
        var surfaceOverride = null; // null | 'native-pip' | 'native-fullscreen'
        var currentGeometry = getGeometryFn ? getGeometryFn() : null;
        var currentPrefs = (PrefsApi && typeof PrefsApi.sanitizePreferences === 'function')
            ? PrefsApi.sanitizePreferences(opts.initialPreferences)
            : (opts.initialPreferences || { size: 'medium', font: 'default', appearance: 'default' });

        var stats = {
            fetchCount: 0,
            cacheHitCount: 0,
            abortedCount: 0,
            staleIgnoredCount: 0,
            fallbackCount: 0,
            preferenceUpdateCount: 0
        };

        var win = opts.win || (doc && doc.defaultView) || (typeof window !== 'undefined' ? window : null);
        var layerRenderer = (stageEl && videoEl && LayerApi && typeof LayerApi.createSubtitleLayerRenderer === 'function')
            ? LayerApi.createSubtitleLayerRenderer({
                stageEl: stageEl,
                videoEl: videoEl,
                doc: doc,
                win: win,
                FormatterCore: Core,
                SubtitlePreferences: PrefsApi,
                maxActiveLayers: opts.maxActiveLayers,
                respectReducedMotion: opts.respectReducedMotion !== false,
                reducedMotion: opts.reducedMotion,
                getGeometry: function () {
                    if (currentGeometry && currentGeometry.width > 0 && currentGeometry.height > 0) {
                        return currentGeometry;
                    }
                    return getGeometryFn ? getGeometryFn() : null;
                }
            })
            : null;

        if (layerRenderer) {
            layerRenderer.setViewerPreferences(currentPrefs);
            layerRenderer.setVisible(false);
        }

        function abortActiveFetch() {
            if (activeAbortController) {
                try {
                    activeAbortController.abort();
                    stats.abortedCount++;
                } catch (_) {}
                activeAbortController = null;
            }
        }

        function applyNativeTrackModes(showingSubIndex) {
            internalTrackMutation = true;
            try {
                var ttList = videoEl && videoEl.textTracks;
                var showingTrack = (showingSubIndex >= 0 && showingSubIndex < tracks.length)
                    ? tracks[showingSubIndex].textTrack
                    : null;
                if (ttList && typeof ttList.length === 'number') {
                    for (var i = 0; i < ttList.length; i++) {
                        var tt = ttList[i];
                        if (!tt || !isSubtitleTrackKind(tt.kind)) continue;
                        var targetMode = (showingTrack && tt === showingTrack) ? 'showing' : 'disabled';
                        if (tt.mode !== targetMode) {
                            try { tt.mode = targetMode; } catch (_) {}
                        }
                    }
                }
                for (var t = 0; t < tracks.length; t++) {
                    var ref = tracks[t].textTrack;
                    if (!ref) continue;
                    var desired = (t === showingSubIndex) ? 'showing' : 'disabled';
                    if (ref.mode !== desired) {
                        try { ref.mode = desired; } catch (_) {}
                    }
                }
            } finally {
                internalTrackMutation = false;
            }
        }

        function buildStateSnapshot() {
            var selectedTrack = (selectedIndex >= 0 && selectedIndex < tracks.length) ? tracks[selectedIndex] : null;
            var rendererStats = (layerRenderer && typeof layerRenderer.getStats === 'function')
                ? layerRenderer.getStats()
                : { activeCount: 0, renderedLayerCount: 0, overflowCount: 0, boundaryTimerActive: false, fadeLoopActive: false, fadeFrameCount: 0, reducedMotionActive: false };
            return {
                mode: mode,
                selectedIndex: selectedIndex,
                selectedTrack: selectedTrack ? {
                    index: selectedTrack.index,
                    src: selectedTrack.src,
                    label: selectedTrack.label,
                    language: selectedTrack.language,
                    isDefault: selectedTrack.isDefault
                } : null,
                tracks: tracks.map(function (t) {
                    return {
                        index: t.index,
                        src: t.src,
                        label: t.label,
                        language: t.language,
                        isDefault: t.isDefault
                    };
                }),
                eligibility: eligibility,
                fallbackReason: fallbackReason,
                surfaceOverride: surfaceOverride,
                cacheSize: parsedCache.size(),
                fetchCount: stats.fetchCount,
                cacheHitCount: stats.cacheHitCount,
                abortedCount: stats.abortedCount,
                staleIgnoredCount: stats.staleIgnoredCount,
                fallbackCount: stats.fallbackCount,
                preferenceUpdateCount: stats.preferenceUpdateCount,
                activeLayerCount: rendererStats.activeCount,
                renderedLayerCount: rendererStats.renderedLayerCount,
                overflowCount: rendererStats.overflowCount,
                boundaryTimerActive: rendererStats.boundaryTimerActive,
                fadeLoopActive: Boolean(rendererStats.fadeLoopActive),
                fadeFrameCount: rendererStats.fadeFrameCount || 0,
                reducedMotionActive: Boolean(rendererStats.reducedMotionActive),
                destroyed: destroyed
            };
        }

        function notifyState() {
            if (destroyed || !onStateChange) return;
            try {
                onStateChange(buildStateSnapshot());
            } catch (_) {}
        }

        function invalidatePendingSelection() {
            abortActiveFetch();
            selectionToken++;
        }

        function isAsyncSelectionStillValid(myToken, expectedSrc) {
            if (destroyed || myToken !== selectionToken) {
                return false;
            }
            if (selectedIndex < 0 || selectedIndex >= tracks.length) {
                return false;
            }
            var liveTrack = tracks[selectedIndex];
            if (!liveTrack || liveTrack.src !== expectedSrc) {
                return false;
            }
            return true;
        }

        function enterOffState() {
            invalidatePendingSelection();
            mode = MODES.OFF;
            selectedIndex = -1;
            eligibility = null;
            fallbackReason = null;
            if (layerRenderer) {
                layerRenderer.clear();
                layerRenderer.setVisible(false);
            }
            applyNativeTrackModes(-1);
            if (onNativeFallbackSync) {
                try { onNativeFallbackSync(false); } catch (_) {}
            }
            notifyState();
        }

        function enterIndependentState(entry) {
            mode = MODES.INDEPENDENT;
            eligibility = entry.eligibility;
            fallbackReason = null;
            // Strict exclusivity: disable ALL native <track> rendering before revealing custom layers
            applyNativeTrackModes(-1);
            if (onNativeFallbackSync) {
                try { onNativeFallbackSync(false); } catch (_) {}
            }
            if (layerRenderer) {
                var geom = (currentGeometry && currentGeometry.width > 0 && currentGeometry.height > 0)
                    ? currentGeometry
                    : (getGeometryFn ? getGeometryFn() : null);
                if (geom && geom.width > 0 && geom.height > 0) {
                    currentGeometry = geom;
                    layerRenderer.setGeometry(geom);
                }
                layerRenderer.setViewerPreferences(currentPrefs);
                layerRenderer.setParsedDocument(entry.parsedDoc, entry.formattingState);
                layerRenderer.setVisible(true);
            }
            notifyState();
        }

        function enterNativeFallbackState(reason, eligObj) {
            var hasNativeTrack = selectedIndex >= 0 && selectedIndex < tracks.length && Boolean(tracks[selectedIndex].textTrack);
            mode = hasNativeTrack ? MODES.NATIVE_FALLBACK : MODES.ERROR;
            eligibility = eligObj || null;
            fallbackReason = reason || 'NATIVE_FALLBACK';
            stats.fallbackCount++;
            if (layerRenderer) {
                layerRenderer.clear();
                layerRenderer.setVisible(false);
            }
            applyNativeTrackModes(hasNativeTrack ? selectedIndex : -1);
            if (onNativeFallbackSync) {
                try { onNativeFallbackSync(hasNativeTrack); } catch (_) {}
            }
            notifyState();
        }

        function activateCachedEntry(entry) {
            if (surfaceOverride) {
                enterNativeFallbackState(surfaceOverride, entry.eligibility);
                return;
            }
            if (entry.eligibility && entry.eligibility.eligible && layerRenderer) {
                enterIndependentState(entry);
            } else {
                var reason = (entry.eligibility && Array.isArray(entry.eligibility.reasons) && entry.eligibility.reasons.length > 0)
                    ? entry.eligibility.reasons[0]
                    : 'INELIGIBLE';
                enterNativeFallbackState(reason, entry.eligibility);
            }
        }

        function selectTrack(index) {
            if (destroyed) return Promise.resolve(buildStateSnapshot());
            invalidatePendingSelection();
            var myToken = selectionToken;

            var targetIdx = (typeof index === 'number' && Number.isInteger(index)) ? index : -1;
            if (targetIdx < 0 || targetIdx >= tracks.length) {
                enterOffState();
                return Promise.resolve(buildStateSnapshot());
            }

            selectedIndex = targetIdx;
            var track = tracks[targetIdx];

            // If a native-only surface (Native PiP or native video-element fullscreen) is active,
            // route immediately to native fallback without firing an unnecessary fetch.
            if (surfaceOverride) {
                var cachedForSurface = track.src ? parsedCache.get(track.src) : null;
                enterNativeFallbackState(surfaceOverride, cachedForSurface ? cachedForSurface.eligibility : null);
                return Promise.resolve(buildStateSnapshot());
            }

            // Missing renderer, Core, fetchFn, or track URL -> fail closed to native fallback
            if (!layerRenderer || !Core || !LayerApi || !fetchFn || !track.src) {
                enterNativeFallbackState(!track.src ? 'NO_TRACK_URL' : 'RENDERER_UNAVAILABLE', null);
                return Promise.resolve(buildStateSnapshot());
            }

            // Cache hit: synchronous transition with zero network fetch and zero loading flicker
            var cached = parsedCache.get(track.src);
            if (cached) {
                stats.cacheHitCount++;
                activateCachedEntry(cached);
                return Promise.resolve(buildStateSnapshot());
            }

            // On-demand fetch for ONLY the currently selected track
            mode = MODES.LOADING;
            eligibility = null;
            fallbackReason = null;
            if (layerRenderer) {
                layerRenderer.clear();
                layerRenderer.setVisible(false);
            }
            // Keep native tracks disabled while loading so there is never a duplicate flash
            applyNativeTrackModes(-1);
            notifyState();

            var expectedSrc = track.src;
            var abortCtrl = AbortControllerCtor ? new AbortControllerCtor() : null;
            activeAbortController = abortCtrl;
            stats.fetchCount++;

            var fetchOptions = { credentials: 'same-origin' };
            if (abortCtrl && abortCtrl.signal) {
                fetchOptions.signal = abortCtrl.signal;
            }

            var reqPromise;
            try {
                reqPromise = Promise.resolve(fetchFn(expectedSrc, fetchOptions));
            } catch (syncErr) {
                if (activeAbortController === abortCtrl) activeAbortController = null;
                enterNativeFallbackState('FETCH_ERROR', null);
                return Promise.resolve(buildStateSnapshot());
            }

            return reqPromise.then(function (resp) {
                if (!isAsyncSelectionStillValid(myToken, expectedSrc)) {
                    if (activeAbortController === abortCtrl) activeAbortController = null;
                    stats.staleIgnoredCount++;
                    return buildStateSnapshot();
                }
                if (!resp || !resp.ok) {
                    if (activeAbortController === abortCtrl) activeAbortController = null;
                    enterNativeFallbackState('HTTP_ERROR', null);
                    return buildStateSnapshot();
                }
                return Promise.resolve(resp.text()).then(function (vttText) {
                    if (!isAsyncSelectionStillValid(myToken, expectedSrc)) {
                        if (activeAbortController === abortCtrl) activeAbortController = null;
                        stats.staleIgnoredCount++;
                        return buildStateSnapshot();
                    }
                    if (activeAbortController === abortCtrl) activeAbortController = null;
                    if (typeof vttText !== 'string' || !vttText.trim()) {
                        enterNativeFallbackState('EMPTY_RESPONSE', null);
                        return buildStateSnapshot();
                    }
                    var parsedDoc;
                    var formattingState;
                    var elig;
                    try {
                        parsedDoc = Core.parseWebVtt(vttText);
                        formattingState = (typeof Core.deriveInitialFormattingState === 'function')
                            ? Core.deriveInitialFormattingState(parsedDoc)
                            : Core.createDefaultFormattingState();
                        elig = LayerApi.evaluateTrackLayerEligibility(parsedDoc, { policy: 'conservative' });
                    } catch (_) {
                        enterNativeFallbackState('PARSE_ERROR', null);
                        return buildStateSnapshot();
                    }

                    var entry = {
                        parsedDoc: parsedDoc,
                        formattingState: formattingState,
                        eligibility: elig
                    };
                    parsedCache.set(expectedSrc, entry);
                    activateCachedEntry(entry);
                    return buildStateSnapshot();
                });
            }).catch(function () {
                if (!isAsyncSelectionStillValid(myToken, expectedSrc)) {
                    if (activeAbortController === abortCtrl) activeAbortController = null;
                    stats.staleIgnoredCount++;
                    return buildStateSnapshot();
                }
                if (activeAbortController === abortCtrl) activeAbortController = null;
                enterNativeFallbackState('FETCH_ERROR', null);
                return buildStateSnapshot();
            });
        }

        function setSurfaceOverride(nextOverride) {
            if (destroyed) return buildStateSnapshot();
            var normalized = (nextOverride === 'native-pip' || nextOverride === 'native-fullscreen')
                ? nextOverride
                : null;
            if (surfaceOverride === normalized) {
                return buildStateSnapshot();
            }
            surfaceOverride = normalized;
            if (selectedIndex < 0 || selectedIndex >= tracks.length) {
                notifyState();
                return buildStateSnapshot();
            }
            if (surfaceOverride) {
                // Entering native-only surface: suppress custom layers and hand back to native <track>
                invalidatePendingSelection();
                var curTrack = tracks[selectedIndex];
                var cached = curTrack && curTrack.src ? parsedCache.get(curTrack.src) : null;
                enterNativeFallbackState(surfaceOverride, cached ? cached.eligibility : eligibility);
            } else {
                // Leaving native-only surface: restore eligible independent mode immediately (cache hit -> 0 fetch)
                selectTrack(selectedIndex);
            }
            return buildStateSnapshot();
        }

        function setGeometry(geom) {
            if (destroyed) return;
            if (geom && geom.width > 0 && geom.height > 0) {
                currentGeometry = {
                    left: geom.left || 0,
                    top: geom.top || 0,
                    width: geom.width,
                    height: geom.height
                };
            } else {
                currentGeometry = null;
            }
            if (layerRenderer) {
                layerRenderer.setGeometry(currentGeometry);
            }
        }

        function setViewerPreferences(prefs) {
            if (destroyed) return;
            currentPrefs = (PrefsApi && typeof PrefsApi.sanitizePreferences === 'function')
                ? PrefsApi.sanitizePreferences(prefs)
                : (prefs || { size: 'medium', font: 'default', appearance: 'default' });
            stats.preferenceUpdateCount++;
            if (layerRenderer) {
                layerRenderer.setViewerPreferences(currentPrefs);
            }
        }

        function findMatchingTrackIndex(list, prevTrack) {
            if (!prevTrack || !Array.isArray(list) || list.length === 0) return -1;
            var p;
            if (prevTrack.src) {
                // Exact asset URL match first (preferring same TextTrack instance if multiple share URL)
                if (prevTrack.textTrack) {
                    for (p = 0; p < list.length; p++) {
                        if (list[p].src === prevTrack.src && list[p].textTrack === prevTrack.textTrack) {
                            return p;
                        }
                    }
                }
                for (p = 0; p < list.length; p++) {
                    if (list[p].src === prevTrack.src) {
                        return p;
                    }
                }
                // Asset URL changed/removed -> never falsely match by old numeric index or label
                return -1;
            }
            if (prevTrack.textTrack) {
                for (p = 0; p < list.length; p++) {
                    if (list[p].textTrack === prevTrack.textTrack) {
                        return p;
                    }
                }
            }
            if (prevTrack.label) {
                for (p = 0; p < list.length; p++) {
                    if (!list[p].src && list[p].label === prevTrack.label) {
                        return p;
                    }
                }
            }
            return -1;
        }

        function refreshTracks(optionsArg) {
            if (destroyed) return Promise.resolve(buildStateSnapshot());
            var rOpts = optionsArg || {};
            var prevTrack = (selectedIndex >= 0 && selectedIndex < tracks.length) ? tracks[selectedIndex] : null;
            var hadActiveOrLoadingTrack = Boolean(prevTrack && mode !== MODES.OFF);
            var hadExplicitOff = Boolean(mode === MODES.OFF && rOpts.preserveOff === true);

            tracks = discoverVideoSubtitleTracks(videoEl);
            if (tracks.length === 0) {
                enterOffState();
                return Promise.resolve(buildStateSnapshot());
            }

            // Preserve previous selection by stable asset identity (src / textTrack) across reorders & refreshes
            if (prevTrack) {
                var matchedIdx = findMatchingTrackIndex(tracks, prevTrack);
                if (matchedIdx >= 0) {
                    selectedIndex = matchedIdx;
                    if (mode === MODES.INDEPENDENT) {
                        applyNativeTrackModes(-1);
                        notifyState();
                        return Promise.resolve(buildStateSnapshot());
                    }
                    if (mode === MODES.NATIVE_FALLBACK) {
                        applyNativeTrackModes(matchedIdx);
                        notifyState();
                        return Promise.resolve(buildStateSnapshot());
                    }
                    if (mode === MODES.LOADING) {
                        applyNativeTrackModes(-1);
                        notifyState();
                        return Promise.resolve(buildStateSnapshot());
                    }
                    return selectTrack(matchedIdx);
                }
                // Previously selected track was removed or its asset URL was replaced ->
                // immediately invalidate any pending async fetch before re-evaluating remaining tracks
                if (hadActiveOrLoadingTrack) {
                    invalidatePendingSelection();
                }
                selectedIndex = -1;
            }

            if (hadExplicitOff) {
                applyNativeTrackModes(-1);
                notifyState();
                return Promise.resolve(buildStateSnapshot());
            }

            // Auto-selection: prefer currently 'showing' native track, then explicit [default] track
            var initialIdx = -1;
            for (var i = 0; i < tracks.length; i++) {
                if (tracks[i].textTrack && tracks[i].textTrack.mode === 'showing') {
                    initialIdx = i;
                    break;
                }
            }
            if (initialIdx < 0) {
                for (var d = 0; d < tracks.length; d++) {
                    if (tracks[d].isDefault) {
                        initialIdx = d;
                        break;
                    }
                }
            }

            if (initialIdx >= 0) {
                return selectTrack(initialIdx);
            }
            enterOffState();
            return Promise.resolve(buildStateSnapshot());
        }

        function onExternalTextTrackChange() {
            if (destroyed || internalTrackMutation) return;
            // Reconcile native TextTrack changes (e.g. native browser controls, Safari native fullscreen,
            // or browser-initiated reactivation) while enforcing single-path presentation exclusivity.
            var prevTrack = (selectedIndex >= 0 && selectedIndex < tracks.length) ? tracks[selectedIndex] : null;
            var latest = discoverVideoSubtitleTracks(videoEl);
            tracks = latest;
            if (prevTrack) {
                var remappedIdx = findMatchingTrackIndex(tracks, prevTrack);
                if (remappedIdx >= 0) {
                    selectedIndex = remappedIdx;
                } else {
                    invalidatePendingSelection();
                    selectedIndex = -1;
                }
            }

            var showingIndices = [];
            for (var i = 0; i < tracks.length; i++) {
                if (tracks[i].textTrack && tracks[i].textTrack.mode === 'showing') {
                    showingIndices.push(i);
                }
            }

            // If another track besides the currently selected one became 'showing', switch cleanly to it
            var switchedShowingIdx = -1;
            for (var s = 0; s < showingIndices.length; s++) {
                if (showingIndices[s] !== selectedIndex) {
                    switchedShowingIdx = showingIndices[s];
                    break;
                }
            }

            if (switchedShowingIdx >= 0) {
                selectTrack(switchedShowingIdx);
                return;
            }

            var showingIdx = showingIndices.length > 0 ? showingIndices[0] : -1;
            if (showingIdx >= 0) {
                if (mode === MODES.OFF || selectedIndex < 0) {
                    selectTrack(showingIdx);
                    return;
                }
                if (showingIdx === selectedIndex && (mode === MODES.INDEPENDENT || mode === MODES.LOADING) && !surfaceOverride) {
                    // H7C0B-B01: Same selected native track was externally reactivated while custom layers
                    // own presentation -> immediately re-disable native track to prevent duplicate subtitles
                    // with zero extra fetch, reparse, or event feedback loop.
                    applyNativeTrackModes(-1);
                    return;
                }
                if (mode === MODES.NATIVE_FALLBACK && showingIndices.length > 1) {
                    applyNativeTrackModes(selectedIndex);
                }
                return;
            }

            if (showingIdx < 0 && mode === MODES.NATIVE_FALLBACK && selectedIndex >= 0) {
                // User turned off subtitles via native browser controls while in native-fallback
                selectTrack(-1);
            }
        }

        function onExternalTracksListMutated() {
            if (destroyed || internalTrackMutation) return;
            refreshTracks({ preserveOff: true });
        }

        var textTracksRef = videoEl && videoEl.textTracks;
        if (textTracksRef && typeof textTracksRef.addEventListener === 'function') {
            textTracksRef.addEventListener('change', onExternalTextTrackChange);
            textTracksRef.addEventListener('addtrack', onExternalTracksListMutated);
            textTracksRef.addEventListener('removetrack', onExternalTracksListMutated);
        }

        function destroy() {
            if (destroyed) return;
            destroyed = true;
            invalidatePendingSelection();
            if (textTracksRef && typeof textTracksRef.removeEventListener === 'function') {
                try { textTracksRef.removeEventListener('change', onExternalTextTrackChange); } catch (_) {}
                try { textTracksRef.removeEventListener('addtrack', onExternalTracksListMutated); } catch (_) {}
                try { textTracksRef.removeEventListener('removetrack', onExternalTracksListMutated); } catch (_) {}
            }
            if (layerRenderer && typeof layerRenderer.destroy === 'function') {
                try { layerRenderer.destroy(); } catch (_) {}
            }
            layerRenderer = null;
            parsedCache.clear();
            tracks = [];
            selectedIndex = -1;
            mode = MODES.OFF;
            eligibility = null;
            fallbackReason = null;
            surfaceOverride = null;
        }

        return {
            refreshTracks: refreshTracks,
            selectTrack: selectTrack,
            setGeometry: setGeometry,
            setViewerPreferences: setViewerPreferences,
            setSurfaceOverride: setSurfaceOverride,
            getMode: function () { return mode; },
            getSelectedIndex: function () { return selectedIndex; },
            getState: buildStateSnapshot,
            getLayerRenderer: function () { return layerRenderer; },
            destroy: destroy
        };
    }

    return {
        MODES: MODES,
        DEFAULT_MAX_CACHE_ENTRIES: DEFAULT_MAX_CACHE_ENTRIES,
        discoverVideoSubtitleTracks: discoverVideoSubtitleTracks,
        createPublicSubtitleController: createPublicSubtitleController
    };
}));
