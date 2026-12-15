/* ==========================================================================
   Kiem Lai Universe — Admin Homepage Shared Geometry Adapter (Contract v1.2)
   Single integration point for KiemLaiHomeVisualRuntime (home-content-position.js).

   HOME06B-INT CONVERGENCE NOTE:
   When Public Track's /js/home/home-content-position.js is loaded on the Admin
   page in HOME06B-INT, this adapter delegates directly to window.KiemLaiHomeVisualRuntime.
   Until merge, TEMPORARY_PRE_INT_V12_RUNTIME mirrors GEOMETRY_INTEGRATION_CONTRACT.md
   v1.2 (symmetric-d10-m5-v12) verbatim and MUST be removed once unified.
   ========================================================================== */

(function (root, factory) {
    if (typeof module === 'object' && module.exports) {
        module.exports = factory(root);
    } else {
        root.KiemLaiAdminGeometryAdapter = factory(root);
    }
})(typeof globalThis !== 'undefined' ? globalThis : window, function (root) {
    'use strict';

    var SAFE_AREA_GEOMETRY_VERSION = 'symmetric-d10-m5-v12';

    var LOGICAL_VIEWPORTS = Object.freeze({
        'desktop-16-10': Object.freeze({ key: 'desktop-16-10', width: 1280, height: 800, tier: 'desktop', label: 'Desktop 16:10 (1280×800)' }),
        'desktop-16-9':  Object.freeze({ key: 'desktop-16-9',  width: 1280, height: 720, tier: 'desktop', label: 'Desktop 16:9 (1280×720)' }),
        'tablet':        Object.freeze({ key: 'tablet',        width: 834,  height: 1024, tier: 'mobile',  label: 'Tablet (834×1024)' }),
        'mobile-390':    Object.freeze({ key: 'mobile-390',    width: 390,  height: 844, tier: 'mobile',  label: 'Mobile (390×844)' }),
        'mobile-375':    Object.freeze({ key: 'mobile-375',    width: 375,  height: 667, tier: 'mobile',  label: 'Mobile ngắn (375×667)' })
    });

    var SCENE_CAP_DESKTOP = Object.freeze({
        sceneHero: 640,
        HERO: 640,
        sceneScreen: 416,
        SCREEN: 416
    });

    function clampNum(v, min, max) {
        var n = Number(v);
        if (!Number.isFinite(n)) return min;
        return Math.max(min, Math.min(max, n));
    }

    function clampInt(v, min, max) {
        return Math.round(clampNum(v, min, max));
    }

    function isHeroScene(sceneId) {
        return sceneId === 'sceneHero' || sceneId === 'HERO';
    }

    /* ----------------------------------------------------------------------
       TEMPORARY_PRE_INT_V12_RUNTIME
       Mirrors GEOMETRY_INTEGRATION_CONTRACT.md (v1.2) verbatim when
       window.KiemLaiHomeVisualRuntime is not yet loaded in standalone branch.
       Remove fallback once /js/home/home-content-position.js is merged at HOME06B-INT.
       ---------------------------------------------------------------------- */
    var TEMPORARY_PRE_INT_V12_RUNTIME = {
        SAFE_AREA_GEOMETRY_VERSION: SAFE_AREA_GEOMETRY_VERSION,

        resolveLayoutTier: function (viewportWidth) {
            return Number(viewportWidth) >= 900 ? 'desktop' : 'mobile';
        },

        computeEffectiveSafeInsets: function (width, height, layoutTier, options) {
            var w = Math.max(0, Number(width) || 0);
            var h = Math.max(0, Number(height) || 0);
            var tier = layoutTier || this.resolveLayoutTier(w);
            var opts = options || {};
            var hero = isHeroScene(opts.sceneId);
            var cueReserve = Math.max(0, Number(opts.cueReservePx) || 0);

            if (tier === 'desktop') {
                var insetX = Math.max(w * 0.10, 118);
                var safeTop = Math.max(h * 0.06, 24);
                var safeBottom = hero
                    ? Math.max(h * 0.08, cueReserve, 120)
                    : Math.max(h * 0.08, 64);
                return {
                    safeLeft: insetX,
                    safeRight: insetX,
                    safeTop: safeTop,
                    safeBottom: safeBottom,
                    horizontalInsetPx: insetX,
                    horizontalSymmetric: true
                };
            }

            var safeAreaLeft = Math.max(0, Number(opts.safeAreaLeft) || 0);
            var safeAreaRight = Math.max(0, Number(opts.safeAreaRight) || 0);
            var safeAreaBottom = Math.max(0, Number(opts.safeAreaBottom) || 0);
            var safeAreaX = Math.max(safeAreaLeft, safeAreaRight);
            var mobInsetX = Math.max(w * 0.05, 16 + safeAreaX);
            var mobTop = Math.max(h * 0.05, 20);
            var mobBottom = hero
                ? Math.max(h * 0.11, cueReserve, 96 + safeAreaBottom)
                : Math.max(h * 0.11, 68 + safeAreaBottom);
            return {
                safeLeft: mobInsetX,
                safeRight: mobInsetX,
                safeTop: mobTop,
                safeBottom: mobBottom,
                horizontalInsetPx: mobInsetX,
                horizontalSymmetric: true
            };
        },

        getSafeBounds: function (width, height, layoutTier, options) {
            var w = Math.max(0, Number(width) || 0);
            var h = Math.max(0, Number(height) || 0);
            var tier = layoutTier || this.resolveLayoutTier(w);
            var opts = options || {};
            var insets = this.computeEffectiveSafeInsets(w, h, tier, opts);
            var safeW = Math.max(0, w - insets.safeLeft - insets.safeRight);
            var safeH = Math.max(0, h - insets.safeTop - insets.safeBottom);
            var sceneCap = tier === 'desktop'
                ? (SCENE_CAP_DESKTOP[opts.sceneId] || 510)
                : 510;
            return {
                width: w,
                height: h,
                layoutTier: tier,
                safeLeft: insets.safeLeft,
                safeRight: insets.safeRight,
                safeTop: insets.safeTop,
                safeBottom: insets.safeBottom,
                safeW: safeW,
                safeH: safeH,
                maxGroupWidth: Math.max(0, Math.floor(Math.min(sceneCap, safeW))),
                horizontalSymmetric: true,
                geometryVersion: SAFE_AREA_GEOMETRY_VERSION
            };
        },

        computeAvailableTravel: function (bounds, boxW, boxH) {
            var travelX = Math.max(0, bounds.safeW - Math.max(0, Number(boxW) || 0));
            var travelY = Math.max(0, bounds.safeH - Math.max(0, Number(boxH) || 0));
            return {
                travelX: travelX,
                travelY: travelY,
                zeroTravelX: travelX <= 1,
                zeroTravelY: travelY <= 1
            };
        },

        detectContentOverflow: function (bounds, boxW, boxH) {
            var bw = Math.max(0, Number(boxW) || 0);
            var bh = Math.max(0, Number(boxH) || 0);
            var overflowX = bounds.safeW <= 0 || bw > bounds.safeW + 1;
            var overflowY = bounds.safeH <= 0 || bh > bounds.safeH + 1;
            return {
                overflows: overflowX || overflowY,
                overflowX: overflowX,
                overflowY: overflowY,
                usableW: bounds.safeW,
                usableH: bounds.safeH
            };
        },

        normalizedToRenderedPosition: function (bounds, boxW, boxH, coordX, coordY) {
            var bw = Math.max(0, Number(boxW) || 0);
            var bh = Math.max(0, Number(boxH) || 0);
            var travel = this.computeAvailableTravel(bounds, bw, bh);
            var overflow = this.detectContentOverflow(bounds, bw, bh);
            var safeX = clampInt(coordX, 0, 100);
            var safeY = clampInt(coordY, 0, 100);

            var rawLeft = travel.zeroTravelX
                ? bounds.safeLeft + Math.max(0, (bounds.safeW - bw) / 2)
                : bounds.safeLeft + (safeX / 100) * travel.travelX;
            var rawTop = travel.zeroTravelY
                ? bounds.safeTop + Math.max(0, (bounds.safeH - bh) / 2)
                : bounds.safeTop + (safeY / 100) * travel.travelY;

            var left = Math.round(rawLeft);
            var top = Math.round(rawTop);
            var scrimCx = bounds.width > 0 ? Math.round(((left + bw / 2) / bounds.width) * 100) : 50;
            var scrimCy = bounds.height > 0 ? Math.round(((top + bh / 2) / bounds.height) * 100) : 50;

            return {
                left: left,
                top: top,
                rawLeft: rawLeft,
                rawTop: rawTop,
                travelX: travel.travelX,
                travelY: travel.travelY,
                zeroTravelX: travel.zeroTravelX,
                zeroTravelY: travel.zeroTravelY,
                overflows: overflow.overflows,
                overflowX: overflow.overflowX,
                overflowY: overflow.overflowY,
                scrimCx: scrimCx,
                scrimCy: scrimCy,
                coordX: safeX,
                coordY: safeY
            };
        },

        renderedPositionToNormalized: function (bounds, boxW, boxH, leftPx, topPx, previousCoords) {
            var bw = Math.max(0, Number(boxW) || 0);
            var bh = Math.max(0, Number(boxH) || 0);
            var travel = this.computeAvailableTravel(bounds, bw, bh);
            var prev = previousCoords || {};

            var x;
            if (travel.zeroTravelX) {
                x = prev.x != null ? clampInt(prev.x, 0, 100) : 50;
            } else {
                var clampedLeft = clampNum(leftPx, bounds.safeLeft, bounds.safeLeft + travel.travelX);
                x = clampInt(((clampedLeft - bounds.safeLeft) / travel.travelX) * 100, 0, 100);
            }

            var y;
            if (travel.zeroTravelY) {
                y = prev.y != null ? clampInt(prev.y, 0, 100) : 50;
            } else {
                var clampedTop = clampNum(topPx, bounds.safeTop, bounds.safeTop + travel.travelY);
                y = clampInt(((clampedTop - bounds.safeTop) / travel.travelY) * 100, 0, 100);
            }

            return {
                x: x,
                y: y,
                zeroTravelX: travel.zeroTravelX,
                zeroTravelY: travel.zeroTravelY
            };
        },

        computeTrueCenterCoord: function (bounds, boxSize, axis, previousCoord) {
            var size = Math.max(0, Number(boxSize) || 0);
            if (axis === 'x') {
                var travelX = Math.max(0, bounds.safeW - size);
                if (travelX <= 1) {
                    return previousCoord != null ? clampInt(previousCoord, 0, 100) : 50;
                }
                if (Math.abs(bounds.safeLeft - bounds.safeRight) <= 0.5) {
                    return 50;
                }
                var rawLeft = clampNum((bounds.width - size) / 2, bounds.safeLeft, bounds.safeLeft + travelX);
                return clampInt(((rawLeft - bounds.safeLeft) / travelX) * 100, 0, 100);
            }
            var travelY = Math.max(0, bounds.safeH - size);
            if (travelY <= 1) {
                return previousCoord != null ? clampInt(previousCoord, 0, 100) : 50;
            }
            var rawTop = clampNum((bounds.height - size) / 2, bounds.safeTop, bounds.safeTop + travelY);
            return clampInt(((rawTop - bounds.safeTop) / travelY) * 100, 0, 100);
        },

        computeSafeEdgeCoord: function (edge, bounds, boxSize, previousCoord) {
            var isHorizontal = edge === 'left' || edge === 'right' || edge === 'center-x';
            var axis = isHorizontal ? 'x' : 'y';
            var span = isHorizontal ? bounds.safeW : bounds.safeH;
            var travel = Math.max(0, span - Math.max(0, Number(boxSize) || 0));
            if (travel <= 1) {
                return previousCoord != null ? clampInt(previousCoord, 0, 100) : 50;
            }
            if (edge === 'left' || edge === 'top') return 0;
            if (edge === 'right' || edge === 'bottom') return 100;
            return this.computeTrueCenterCoord(bounds, boxSize, axis, previousCoord);
        }
    };

    function activeRuntime(injected) {
        if (injected && typeof injected.getSafeBounds === 'function') {
            return injected;
        }
        if (root && root.KiemLaiHomeVisualRuntime && typeof root.KiemLaiHomeVisualRuntime.getSafeBounds === 'function') {
            return root.KiemLaiHomeVisualRuntime;
        }
        return TEMPORARY_PRE_INT_V12_RUNTIME;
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

    function resolveWoff2HeadingWeight(fontFamily, weightToken) {
        if (!weightToken) return null;
        if (weightToken === 'REGULAR') return 400;
        if (weightToken === 'BOLD') return 700;
        if (weightToken === 'MEDIUM') {
            return fontFamily === 'BE_VIETNAM_PRO' ? 500 : 600;
        }
        return null;
    }

    return {
        SAFE_AREA_GEOMETRY_VERSION: SAFE_AREA_GEOMETRY_VERSION,
        LOGICAL_VIEWPORTS: LOGICAL_VIEWPORTS,
        isUsingSharedPublicRuntime: function (injected) {
            return activeRuntime(injected) !== TEMPORARY_PRE_INT_V12_RUNTIME;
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
