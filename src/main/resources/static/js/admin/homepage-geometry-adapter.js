/* ==========================================================================
   Kiem Lai Universe — Admin Homepage Shared Geometry Adapter (Contract v1.2)
   Single integration bridge to window.KiemLaiHomeVisualRuntime
   (/js/home/home-content-position.js). Zero duplicate safe-area formulas.
   ========================================================================== */

(function (root, factory) {
    if (typeof module === 'object' && module.exports) {
        module.exports = factory(root, require('../home/home-content-position.js'));
    } else {
        root.KiemLaiAdminGeometryAdapter = factory(root, null);
    }
})(typeof globalThis !== 'undefined' ? globalThis : window, function (root, bundledRuntime) {
    'use strict';

    var LOGICAL_VIEWPORTS = Object.freeze({
        'desktop-16-10': Object.freeze({ key: 'desktop-16-10', width: 1280, height: 800, tier: 'desktop', label: 'Desktop 16:10 (1280×800)' }),
        'desktop-16-9':  Object.freeze({ key: 'desktop-16-9',  width: 1280, height: 720, tier: 'desktop', label: 'Desktop 16:9 (1280×720)' }),
        'tablet':        Object.freeze({ key: 'tablet',        width: 834,  height: 1024, tier: 'mobile',  label: 'Tablet (834×1024)' }),
        'mobile-390':    Object.freeze({ key: 'mobile-390',    width: 390,  height: 844, tier: 'mobile',  label: 'Mobile (390×844)' }),
        'mobile-375':    Object.freeze({ key: 'mobile-375',    width: 375,  height: 667, tier: 'mobile',  label: 'Mobile ngắn (375×667)' })
    });

    function activeRuntime(injected) {
        if (injected && typeof injected.getSafeBounds === 'function') {
            return injected;
        }
        if (root && root.KiemLaiHomeVisualRuntime && typeof root.KiemLaiHomeVisualRuntime.getSafeBounds === 'function') {
            return root.KiemLaiHomeVisualRuntime;
        }
        if (bundledRuntime && typeof bundledRuntime.getSafeBounds === 'function') {
            return bundledRuntime;
        }
        throw new Error('KiemLaiHomeVisualRuntime (/js/home/home-content-position.js) must be loaded before KiemLaiAdminGeometryAdapter.');
    }

    function computeVisualScale(logicalW, logicalH, availableW, availableH) {
        var lw = Math.max(1, Number(logicalW) || 1);
        var lh = Math.max(1, Number(logicalH) || 1);
        var aw = Math.max(40, Number(availableW) || lw);
        var ah = Math.max(40, Number(availableH) || lh);
        return Math.min(1, aw / lw, ah / lh);
    }

    function unscalePointerDelta(clientDeltaPx, stageScale) {
        var scale = Number(stageScale);
        if (!Number.isFinite(scale) || scale <= 0) {
            return Number(clientDeltaPx) || 0;
        }
        return (Number(clientDeltaPx) || 0) / scale;
    }

    function resolveWoff2HeadingWeight(fontFamily, weightToken, injected) {
        var rt = activeRuntime(injected);
        return typeof rt.resolveWoff2Weight === 'function'
            ? rt.resolveWoff2Weight(fontFamily, weightToken)
            : null;
    }

    return {
        SAFE_AREA_GEOMETRY_VERSION: (bundledRuntime && bundledRuntime.SAFE_AREA_GEOMETRY_VERSION)
            || (root && root.KiemLaiHomeVisualRuntime && root.KiemLaiHomeVisualRuntime.SAFE_AREA_GEOMETRY_VERSION)
            || 'symmetric-d10-m5-v12',
        LOGICAL_VIEWPORTS: LOGICAL_VIEWPORTS,
        isUsingSharedPublicRuntime: function (injected) {
            try {
                return !!activeRuntime(injected);
            } catch (_err) {
                return false;
            }
        },
        resolveLayoutTier: function (w, injected) {
            return activeRuntime(injected).resolveLayoutTier(w);
        },
        computeEffectiveSafeInsets: function (w, h, tier, opts, injected) {
            return activeRuntime(injected).computeEffectiveSafeInsets(w, h, tier, opts);
        },
        getSafeBounds: function (w, h, tier, opts, injected) {
            return activeRuntime(injected).getSafeBounds(w, h, tier, opts);
        },
        computeAvailableTravel: function (bounds, boxW, boxH, injected) {
            return activeRuntime(injected).computeAvailableTravel(bounds, boxW, boxH);
        },
        detectContentOverflow: function (bounds, boxW, boxH, injected) {
            return activeRuntime(injected).detectContentOverflow(bounds, boxW, boxH);
        },
        normalizedToRenderedPosition: function (bounds, boxW, boxH, cx, cy, injected) {
            var rt = activeRuntime(injected);
            return typeof rt.normalizedToRenderedPosition === 'function'
                ? rt.normalizedToRenderedPosition(bounds, boxW, boxH, cx, cy)
                : rt.computeContentPlacement(bounds, boxW, boxH, cx, cy);
        },
        renderedPositionToNormalized: function (bounds, boxW, boxH, leftPx, topPx, prev, injected) {
            return activeRuntime(injected).renderedPositionToNormalized(bounds, boxW, boxH, leftPx, topPx, prev);
        },
        computeTrueCenterCoord: function (bounds, boxSize, axis, prev, injected) {
            return activeRuntime(injected).computeTrueCenterCoord(bounds, boxSize, axis, prev);
        },
        computeSafeEdgeCoord: function (edge, bounds, boxSize, prev, injected) {
            return activeRuntime(injected).computeSafeEdgeCoord(edge, bounds, boxSize, prev);
        },
        computeVisualScale: computeVisualScale,
        unscalePointerDelta: unscalePointerDelta,
        resolveWoff2HeadingWeight: resolveWoff2HeadingWeight
    };
});
