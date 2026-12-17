/* ============================================================================
 * KIEM LAI UNIVERSE — UIUX-HOME06B-PUB-CLOSE01 SHARED GEOMETRY & TYPOGRAPHY RUNTIME
 * ============================================================================
 * Single reusable Public + Admin-Editor + Admin-Preview authority (Contract v1.2):
 * - Decouples layout breakpoint (>= 900px) from pointer-based interaction mode.
 * - Symmetric horizontal safe insets:
 *     Desktop (>= 900px): left = right = max(10% W, 118px)
 *     Mobile  (<  900px): left = right = max(5% W, 16px + max(safeAreaLeft, safeAreaRight))
 * - True horizontal scene center === horizontal safe-area center === X = 50.
 * - Pure reusable geometry helpers (insets, travel, normalized <-> rendered,
 *   true-center, safe-edge, overflow detection, zero-travel preservation).
 * - Safe bounds with detached Hero scroll-cue clearance (PUB-F03).
 * - Measured fit-content group sizing & accessible flow fallback (PUB-F02).
 * - Allowlisted per-device typography overrides (SOURCE_SERIF_4 / BE_VIETNAM_PRO,
 *   bounded scale multipliers, WOFF2-verified weights, #RRGGBB hex, alignment).
 * - Zero-regression CSS-native fast path when overrides are absent / default.
 * ============================================================================ */

(function (root, factory) {
  'use strict';
  if (typeof module === 'object' && typeof module.exports === 'object') {
    module.exports = factory();
  } else {
    root.KiemLaiHomeVisualRuntime = factory();
  }
})(typeof globalThis !== 'undefined' ? globalThis : typeof window !== 'undefined' ? window : this, function () {
  'use strict';

  const LAYOUT_BREAKPOINT = 900;
  const SAFE_AREA_GEOMETRY_VERSION = 'symmetric-d10-m5-v12';
  const HEX_COLOR_RE = /^#[0-9A-Fa-f]{6}$/;

  const SAFE_INSET_SPECS = Object.freeze({
    desktop: Object.freeze({
      xPct: 0.10,
      xMinPx: 118,
      topPct: 0.06,
      topMinPx: 24,
      bottomPct: 0.08,
      bottomMinPx: 64,
      heroBottomMinPx: 120
    }),
    mobile: Object.freeze({
      xPct: 0.05,
      xMinPx: 16,
      topPct: 0.05,
      topMinPx: 20,
      bottomPct: 0.11,
      bottomMinPx: 68,
      heroBottomMinPx: 96
    })
  });

  const ALLOWED_FONTS = Object.freeze({
    SOURCE_SERIF_4: 'SOURCE_SERIF_4',
    BE_VIETNAM_PRO: 'BE_VIETNAM_PRO'
  });

  const ALLOWED_WEIGHTS = Object.freeze({
    REGULAR: 'REGULAR',
    MEDIUM: 'MEDIUM',
    BOLD: 'BOLD'
  });

  const ALLOWED_ALIGNS = Object.freeze({
    LEFT: 'LEFT',
    CENTER: 'CENTER',
    RIGHT: 'RIGHT'
  });

  // Verified against self-hosted WOFF2 assets:
  // Source Serif 4 provides 400 / 600 / 700 (no 500 WOFF2); Be Vietnam Pro provides 400 / 500 / 600 / 700.
  const WOFF2_WEIGHT_MAP = Object.freeze({
    SOURCE_SERIF_4: Object.freeze({ REGULAR: 400, MEDIUM: 600, BOLD: 700 }),
    BE_VIETNAM_PRO: Object.freeze({ REGULAR: 400, MEDIUM: 500, BOLD: 700 })
  });

  const TYPO_BOUNDS = Object.freeze({
    desktop: Object.freeze({
      headingMin: 75, headingMax: 150,
      subtitleMin: 75, subtitleMax: 140,
      descriptionMin: 75, descriptionMax: 140
    }),
    mobile: Object.freeze({
      headingMin: 75, headingMax: 125,
      subtitleMin: 75, subtitleMax: 120,
      descriptionMin: 75, descriptionMax: 120
    })
  });

  // Exact locked HOME04 default restoration matrix (Shared Contract v1.1 §4.2)
  const HOME04_DEFAULTS = Object.freeze({
    sceneHero: Object.freeze({
      focalDesktop: Object.freeze({ x: 50, y: 48 }),
      focalMobile: Object.freeze({ x: 50, y: 42 }),
      contentDesktop: Object.freeze({ x: 50, y: 6 }),
      contentMobile: Object.freeze({ x: 50, y: 96 })
    }),
    sceneNovel: Object.freeze({
      focalDesktop: Object.freeze({ x: 64, y: 46 }),
      focalMobile: Object.freeze({ x: 50, y: 22 }),
      contentDesktop: Object.freeze({ x: 0, y: 50 }),
      contentMobile: Object.freeze({ x: 0, y: 96 })
    }),
    sceneScreen: Object.freeze({
      focalDesktop: Object.freeze({ x: 92, y: 34 }),
      focalMobile: Object.freeze({ x: 50, y: 8 }),
      contentDesktop: Object.freeze({ x: 100, y: 50 }),
      contentMobile: Object.freeze({ x: 0, y: 96 })
    }),
    sceneWiki: Object.freeze({
      focalDesktop: Object.freeze({ x: 56, y: 36 }),
      focalMobile: Object.freeze({ x: 50, y: 24 }),
      contentDesktop: Object.freeze({ x: 0, y: 94 }),
      contentMobile: Object.freeze({ x: 0, y: 96 })
    }),
    sceneCommunity: Object.freeze({
      focalDesktop: Object.freeze({ x: 54, y: 32 }),
      focalMobile: Object.freeze({ x: 50, y: 34 }),
      contentDesktop: Object.freeze({ x: 0, y: 94 }),
      contentMobile: Object.freeze({ x: 0, y: 96 })
    }),
    sceneFooter: Object.freeze({
      focalDesktop: Object.freeze({ x: 50, y: 42 }),
      focalMobile: Object.freeze({ x: 50, y: 42 }),
      contentDesktop: null,
      contentMobile: null
    })
  });

  function resolveLayoutTier(viewportWidth) {
    return Number(viewportWidth) >= LAYOUT_BREAKPOINT ? 'desktop' : 'mobile';
  }

  function clampInt(val, min, max) {
    const n = Number(val);
    if (!Number.isFinite(n)) return null;
    return Math.max(min, Math.min(max, Math.round(n)));
  }

  function parseNormalizedCoords(raw) {
    if (raw == null) return null;
    if (typeof raw === 'object' && raw !== null) {
      const x = clampInt(raw.x, 0, 100);
      const y = clampInt(raw.y, 0, 100);
      return (x !== null && y !== null) ? { x, y } : null;
    }
    const str = String(raw).trim();
    if (!str) return null;
    const parts = str.split(',');
    if (parts.length !== 2) return null;
    const x = clampInt(parts[0].trim(), 0, 100);
    const y = clampInt(parts[1].trim(), 0, 100);
    return (x !== null && y !== null) ? { x, y } : null;
  }

  function resolveWoff2Weight(fontFamily, fontWeight) {
    if (!fontWeight || !ALLOWED_WEIGHTS[fontWeight]) return null;
    const fam = fontFamily === ALLOWED_FONTS.BE_VIETNAM_PRO
      ? ALLOWED_FONTS.BE_VIETNAM_PRO
      : ALLOWED_FONTS.SOURCE_SERIF_4;
    return WOFF2_WEIGHT_MAP[fam][fontWeight];
  }

  function parseBoundedScale(raw, min, max) {
    if (raw == null || raw === '') return null;
    const n = Number(raw);
    if (!Number.isFinite(n)) return null;
    const rounded = Math.round(n);
    if (rounded < min || rounded > max) return null;
    return rounded === 100 ? null : rounded;
  }

  function normalizeTypographyConfig(raw, sceneId, layoutTier) {
    if (!raw || sceneId === 'sceneFooter') return null;
    const tier = layoutTier === 'desktop' ? 'desktop' : 'mobile';
    const b = TYPO_BOUNDS[tier];
    const isHero = sceneId === 'sceneHero';

    const fontRaw = raw.fontFamily ? String(raw.fontFamily).trim().toUpperCase() : null;
    const fontFamily = (fontRaw && ALLOWED_FONTS[fontRaw]) ? ALLOWED_FONTS[fontRaw] : null;

    const headingScale = parseBoundedScale(raw.headingScale, b.headingMin, b.headingMax);
    const subtitleScale = isHero ? parseBoundedScale(raw.subtitleScale, b.subtitleMin, b.subtitleMax) : null;
    const descriptionScale = !isHero ? parseBoundedScale(raw.descriptionScale, b.descriptionMin, b.descriptionMax) : null;

    const weightRaw = raw.fontWeight ? String(raw.fontWeight).trim().toUpperCase() : null;
    const fontWeight = (weightRaw && ALLOWED_WEIGHTS[weightRaw]) ? ALLOWED_WEIGHTS[weightRaw] : null;
    const numericWeight = resolveWoff2Weight(fontFamily, fontWeight);

    const colorRaw = raw.textColor ? String(raw.textColor).trim() : null;
    const textColor = (colorRaw && HEX_COLOR_RE.test(colorRaw)) ? colorRaw.toUpperCase() : null;

    const alignRaw = raw.textAlign ? String(raw.textAlign).trim().toUpperCase() : null;
    const textAlign = (alignRaw && ALLOWED_ALIGNS[alignRaw]) ? ALLOWED_ALIGNS[alignRaw] : null;

    if (!fontFamily && !headingScale && !subtitleScale && !descriptionScale && !fontWeight && !textColor && !textAlign) {
      return null;
    }

    return {
      fontFamily,
      headingScale,
      subtitleScale,
      descriptionScale,
      fontWeight,
      numericWeight,
      textColor,
      textAlign
    };
  }

  function getSceneMaxGroupWidth(sceneId, layoutTier, safeW) {
    const cap = layoutTier === 'desktop'
      ? (sceneId === 'sceneHero' ? 640 : (sceneId === 'sceneScreen' ? 416 : 510))
      : 510;
    return Math.max(0, Math.floor(Math.min(cap, safeW)));
  }

  function computeEffectiveSafeInsets(width, height, layoutTier, options) {
    const opts = options || {};
    const W = Math.max(0, Number(width) || 0);
    const H = Math.max(0, Number(height) || 0);
    const tier = layoutTier === 'desktop' ? 'desktop' : 'mobile';
    const spec = SAFE_INSET_SPECS[tier];
    const isHero = (opts.sceneId || '') === 'sceneHero';
    const safeAreaLeft = Math.max(0, Number(opts.safeAreaLeft) || 0);
    const safeAreaRight = Math.max(0, Number(opts.safeAreaRight) || 0);
    const safeAreaBottom = Math.max(0, Number(opts.safeAreaBottom) || 0);
    const measuredCueReserve = Math.max(0, Number(opts.cueReservePx) || 0);

    let horizontalInsetPx;
    let safeTop;
    let safeBottom;

    if (tier === 'desktop') {
      horizontalInsetPx = Math.max(spec.xPct * W, spec.xMinPx);
      safeTop = Math.max(spec.topPct * H, spec.topMinPx);
      safeBottom = isHero
        ? Math.max(spec.bottomPct * H, measuredCueReserve, spec.heroBottomMinPx)
        : Math.max(spec.bottomPct * H, spec.bottomMinPx);
    } else {
      const safeAreaX = Math.max(safeAreaLeft, safeAreaRight);
      horizontalInsetPx = Math.max(spec.xPct * W, spec.xMinPx + safeAreaX);
      safeTop = Math.max(spec.topPct * H, spec.topMinPx);
      safeBottom = isHero
        ? Math.max(spec.bottomPct * H, measuredCueReserve, spec.heroBottomMinPx + safeAreaBottom)
        : Math.max(spec.bottomPct * H, spec.bottomMinPx + safeAreaBottom);
    }

    return {
      safeLeft: horizontalInsetPx,
      safeRight: horizontalInsetPx,
      safeTop,
      safeBottom,
      horizontalInsetPx,
      horizontalSymmetric: true
    };
  }

  function getSafeBounds(width, height, layoutTier, options) {
    const opts = options || {};
    const W = Math.max(0, Number(width) || 0);
    const H = Math.max(0, Number(height) || 0);
    const tier = layoutTier === 'desktop' ? 'desktop' : 'mobile';
    const sceneId = opts.sceneId || '';
    const insets = computeEffectiveSafeInsets(W, H, tier, opts);

    const safeW = Math.max(0, W - insets.safeLeft - insets.safeRight);
    const safeH = Math.max(0, H - insets.safeTop - insets.safeBottom);
    const maxGroupWidth = getSceneMaxGroupWidth(sceneId, tier, safeW);

    return {
      width: W,
      height: H,
      layoutTier: tier,
      safeLeft: insets.safeLeft,
      safeRight: insets.safeRight,
      safeTop: insets.safeTop,
      safeBottom: insets.safeBottom,
      safeW,
      safeH,
      maxGroupWidth,
      horizontalSymmetric: true,
      geometryVersion: SAFE_AREA_GEOMETRY_VERSION
    };
  }

  function computeAvailableTravel(bounds, boxW, boxH) {
    const bw = Math.max(0, Number(boxW) || 0);
    const bh = Math.max(0, Number(boxH) || 0);
    const travelX = Math.max(0, (bounds ? bounds.safeW : 0) - bw);
    const travelY = Math.max(0, (bounds ? bounds.safeH : 0) - bh);
    return {
      travelX,
      travelY,
      zeroTravelX: travelX <= 1,
      zeroTravelY: travelY <= 1
    };
  }

  function detectContentOverflow(bounds, boxW, boxH) {
    const bw = Math.max(0, Number(boxW) || 0);
    const bh = Math.max(0, Number(boxH) || 0);
    const usableW = bounds ? bounds.safeW : 0;
    const usableH = bounds ? bounds.safeH : 0;
    const overflowX = usableW <= 0 || bw > usableW + 1;
    const overflowY = usableH <= 0 || bh > usableH + 1;
    return {
      overflows: overflowX || overflowY,
      overflowX,
      overflowY,
      usableW,
      usableH
    };
  }

  function normalizedToRenderedPosition(bounds, boxW, boxH, coordX, coordY) {
    const bw = Math.max(0, Number(boxW) || 0);
    const bh = Math.max(0, Number(boxH) || 0);
    const cx = clampInt(coordX, 0, 100);
    const cy = clampInt(coordY, 0, 100);
    const safeX = cx !== null ? cx : 0;
    const safeY = cy !== null ? cy : 0;

    const overflow = detectContentOverflow(bounds, bw, bh);
    const travel = computeAvailableTravel(bounds, bw, bh);

    const rawLeft = travel.zeroTravelX
      ? bounds.safeLeft + Math.max(0, (bounds.safeW - bw) / 2)
      : bounds.safeLeft + (safeX / 100) * travel.travelX;

    const rawTop = travel.zeroTravelY
      ? bounds.safeTop + Math.max(0, (bounds.safeH - bh) / 2)
      : bounds.safeTop + (safeY / 100) * travel.travelY;

    const roundedLeft = Math.round(rawLeft);
    const roundedTop = Math.round(rawTop);
    const scrimCx = bounds.width > 0
      ? Math.round(((roundedLeft + bw / 2) / bounds.width) * 100)
      : 50;
    const scrimCy = bounds.height > 0
      ? Math.round(((roundedTop + bh / 2) / bounds.height) * 100)
      : 50;

    return {
      overflows: overflow.overflows,
      overflowX: overflow.overflowX,
      overflowY: overflow.overflowY,
      left: roundedLeft,
      top: roundedTop,
      rawLeft,
      rawTop,
      travelX: travel.travelX,
      travelY: travel.travelY,
      zeroTravelX: travel.zeroTravelX,
      zeroTravelY: travel.zeroTravelY,
      coordX: safeX,
      coordY: safeY,
      scrimCx: Math.max(0, Math.min(100, scrimCx)),
      scrimCy: Math.max(0, Math.min(100, scrimCy))
    };
  }

  function computeContentPlacement(bounds, boxW, boxH, coordX, coordY) {
    return normalizedToRenderedPosition(bounds, boxW, boxH, coordX, coordY);
  }

  function renderedPositionToNormalized(bounds, boxW, boxH, leftPx, topPx, previousCoords) {
    const bw = Math.max(0, Number(boxW) || 0);
    const bh = Math.max(0, Number(boxH) || 0);
    const prev = previousCoords || {};
    const travel = computeAvailableTravel(bounds, bw, bh);

    let x;
    if (travel.zeroTravelX) {
      const prevX = clampInt(prev.x, 0, 100);
      x = prevX !== null ? prevX : 50;
    } else {
      const rawL = Number(leftPx);
      const clampedL = Number.isFinite(rawL)
        ? Math.max(bounds.safeLeft, Math.min(bounds.safeLeft + travel.travelX, rawL))
        : bounds.safeLeft;
      x = clampInt(((clampedL - bounds.safeLeft) / travel.travelX) * 100, 0, 100);
    }

    let y;
    if (travel.zeroTravelY) {
      const prevY = clampInt(prev.y, 0, 100);
      y = prevY !== null ? prevY : 50;
    } else {
      const rawT = Number(topPx);
      const clampedT = Number.isFinite(rawT)
        ? Math.max(bounds.safeTop, Math.min(bounds.safeTop + travel.travelY, rawT))
        : bounds.safeTop;
      y = clampInt(((clampedT - bounds.safeTop) / travel.travelY) * 100, 0, 100);
    }

    return {
      x,
      y,
      zeroTravelX: travel.zeroTravelX,
      zeroTravelY: travel.zeroTravelY
    };
  }

  function computeTrueCenterCoord(bounds, boxSize, axis, previousCoord) {
    const isX = axis === 'x';
    const safeStart = isX ? bounds.safeLeft : bounds.safeTop;
    const safeSpan = isX ? bounds.safeW : bounds.safeH;
    const fullSpan = isX ? bounds.width : bounds.height;
    const size = Math.max(0, Number(boxSize) || 0);
    const travel = Math.max(0, safeSpan - size);
    if (travel <= 1) {
      const prev = clampInt(previousCoord, 0, 100);
      return prev !== null ? prev : 50;
    }
    if (isX && Math.abs(bounds.safeLeft - bounds.safeRight) < 0.001) {
      return 50;
    }
    const rawStart = (fullSpan - size) / 2;
    const clamped = Math.max(safeStart, Math.min(safeStart + travel, rawStart));
    return clampInt(((clamped - safeStart) / travel) * 100, 0, 100);
  }

  function computeSafeEdgeCoord(edge, bounds, boxSize, previousCoord) {
    const key = String(edge || '').trim().toLowerCase();
    const isX = key === 'left' || key === 'right' || key === 'center-x';
    const safeSpan = isX ? bounds.safeW : bounds.safeH;
    const size = Math.max(0, Number(boxSize) || 0);
    const travel = Math.max(0, safeSpan - size);
    if (travel <= 1) {
      const prev = clampInt(previousCoord, 0, 100);
      return prev !== null ? prev : 50;
    }
    if (key === 'left' || key === 'top') return 0;
    if (key === 'right' || key === 'bottom') return 100;
    if (key === 'center-x') return computeTrueCenterCoord(bounds, size, 'x', previousCoord);
    if (key === 'center-y') return computeTrueCenterCoord(bounds, size, 'y', previousCoord);
    const prev = clampInt(previousCoord, 0, 100);
    return prev !== null ? prev : 50;
  }

  function readTypographyFromAttributes(sceneEl, layoutTier) {
    const prefix = layoutTier === 'desktop' ? 'data-typo-desktop-' : 'data-typo-mobile-';
    return {
      fontFamily: sceneEl.getAttribute(prefix + 'font'),
      headingScale: sceneEl.getAttribute(prefix + 'heading-scale'),
      subtitleScale: sceneEl.getAttribute(prefix + 'subtitle-scale'),
      descriptionScale: sceneEl.getAttribute(prefix + 'description-scale'),
      fontWeight: sceneEl.getAttribute(prefix + 'weight'),
      textColor: sceneEl.getAttribute(prefix + 'color'),
      textAlign: sceneEl.getAttribute(prefix + 'align')
    };
  }

  function clearTypographyAttributes(sceneEl) {
    const attrs = [
      'data-typo-font', 'data-typo-h-scale', 'data-typo-sub-scale',
      'data-typo-desc-scale', 'data-typo-weight', 'data-typo-color', 'data-typo-align'
    ];
    attrs.forEach(function (a) { sceneEl.removeAttribute(a); });
    if (sceneEl.style && typeof sceneEl.style.removeProperty === 'function') {
      ['--kl-h-scale', '--kl-sub-scale', '--kl-desc-scale', '--kl-typo-weight', '--kl-typo-color']
        .forEach(function (p) { sceneEl.style.removeProperty(p); });
    }
  }

  function applySceneTypography(sceneEl, layoutTier, directConfig) {
    if (!sceneEl) return null;
    const sceneId = sceneEl.getAttribute('data-scene-id') || sceneEl.id || '';
    clearTypographyAttributes(sceneEl);
    if (sceneId === 'sceneFooter') return null;

    const raw = directConfig !== undefined ? directConfig : readTypographyFromAttributes(sceneEl, layoutTier);
    const normalized = normalizeTypographyConfig(raw, sceneId, layoutTier);
    if (!normalized) return null;

    if (normalized.fontFamily) {
      sceneEl.setAttribute('data-typo-font', normalized.fontFamily);
    }
    if (normalized.headingScale !== null) {
      sceneEl.setAttribute('data-typo-h-scale', String(normalized.headingScale));
      sceneEl.style.setProperty('--kl-h-scale', String(normalized.headingScale / 100));
    }
    if (normalized.subtitleScale !== null) {
      sceneEl.setAttribute('data-typo-sub-scale', String(normalized.subtitleScale));
      sceneEl.style.setProperty('--kl-sub-scale', String(normalized.subtitleScale / 100));
    }
    if (normalized.descriptionScale !== null) {
      sceneEl.setAttribute('data-typo-desc-scale', String(normalized.descriptionScale));
      sceneEl.style.setProperty('--kl-desc-scale', String(normalized.descriptionScale / 100));
    }
    if (normalized.fontWeight && normalized.numericWeight) {
      sceneEl.setAttribute('data-typo-weight', normalized.fontWeight);
      sceneEl.style.setProperty('--kl-typo-weight', String(normalized.numericWeight));
    }
    if (normalized.textColor) {
      sceneEl.setAttribute('data-typo-color', normalized.textColor);
      sceneEl.style.setProperty('--kl-typo-color', normalized.textColor);
    }
    if (normalized.textAlign) {
      sceneEl.setAttribute('data-typo-align', normalized.textAlign);
    }
    return normalized;
  }

  function clearCustomPosition(sceneEl) {
    if (!sceneEl) return;
    if (sceneEl.classList) {
      sceneEl.classList.remove(
        'kl-scene--custom-pos-desktop',
        'kl-scene--custom-pos-mobile',
        'kl-scene--pos-overflow-fallback'
      );
    }
    sceneEl.removeAttribute('data-pos-fallback');
    if (sceneEl.style && typeof sceneEl.style.removeProperty === 'function') {
      ['--kl-pos-left', '--kl-pos-top', '--kl-content-max-w', '--kl-scrim-cx', '--kl-scrim-cy']
        .forEach(function (p) { sceneEl.style.removeProperty(p); });
    }
  }

  function measureHeroCueReserve(sceneEl) {
    const cueWrap = typeof sceneEl.querySelector === 'function'
      ? sceneEl.querySelector('.kl-hero-cue-wrap')
      : null;
    if (!cueWrap || typeof cueWrap.getBoundingClientRect !== 'function' || typeof sceneEl.getBoundingClientRect !== 'function') {
      return 0;
    }
    const sr = sceneEl.getBoundingClientRect();
    const cr = cueWrap.getBoundingClientRect();
    if (!cr || cr.height <= 0 || sr.height <= 0) return 0;
    // Normalize out any visual CSS transform scale applied by an Admin preview host
    const logicalH = sceneEl.clientHeight || sr.height;
    const scaleY = logicalH > 0 ? (sr.height / logicalH) : 1;
    const logicalDelta = (sr.bottom - cr.top) / (scaleY > 0.05 ? scaleY : 1);
    const logicalCueH = cr.height / (scaleY > 0.05 ? scaleY : 1);
    const reserve = Math.ceil(logicalDelta) + 20;
    return reserve > 0 && reserve < logicalH * 0.45 ? reserve : Math.ceil(logicalCueH) + 64;
  }

  function applyScenePosition(sceneEl, layoutTier, directCoords) {
    if (!sceneEl) return { active: false, fallback: false };
    const sceneId = sceneEl.getAttribute('data-scene-id') || sceneEl.id || '';
    clearCustomPosition(sceneEl);
    if (sceneId === 'sceneFooter') return { active: false, fallback: false };

    const attrName = layoutTier === 'desktop' ? 'data-content-pos-desktop' : 'data-content-pos-mobile';
    const raw = directCoords !== undefined ? directCoords : sceneEl.getAttribute(attrName);
    const coords = parseNormalizedCoords(raw);
    if (!coords) {
      return { active: false, fallback: false };
    }

    const group = typeof sceneEl.querySelector === 'function'
      ? (sceneId === 'sceneHero' ? sceneEl.querySelector('.kl-hero-brand') : sceneEl.querySelector('.kl-scene__copy'))
      : null;
    if (!group) return { active: false, fallback: false };

    const cls = layoutTier === 'desktop' ? 'kl-scene--custom-pos-desktop' : 'kl-scene--custom-pos-mobile';
    sceneEl.classList.add(cls);

    const sceneW = sceneEl.clientWidth || (typeof sceneEl.getBoundingClientRect === 'function' ? sceneEl.getBoundingClientRect().width : 0);
    const sceneH = sceneEl.clientHeight || (typeof sceneEl.getBoundingClientRect === 'function' ? sceneEl.getBoundingClientRect().height : 0);
    const cueReservePx = sceneId === 'sceneHero' ? measureHeroCueReserve(sceneEl) : 0;

    const bounds = getSafeBounds(sceneW, sceneH, layoutTier, { sceneId, cueReservePx });
    if (bounds.maxGroupWidth > 0) {
      sceneEl.style.setProperty('--kl-content-max-w', bounds.maxGroupWidth + 'px');
    }

    // Measure rendered box dimensions AFTER typography & max-width are active
    const rect = typeof group.getBoundingClientRect === 'function' ? group.getBoundingClientRect() : null;
    const boxW = group.offsetWidth || (rect ? rect.width : 0);
    const boxH = group.offsetHeight || (rect ? rect.height : 0);

    const placement = computeContentPlacement(bounds, boxW, boxH, coords.x, coords.y);
    if (placement.overflows) {
      sceneEl.classList.add('kl-scene--pos-overflow-fallback');
      sceneEl.setAttribute('data-pos-fallback', 'flow');
      return { active: true, fallback: true, bounds, placement };
    }

    sceneEl.style.setProperty('--kl-pos-left', placement.left + 'px');
    sceneEl.style.setProperty('--kl-pos-top', placement.top + 'px');
    sceneEl.style.setProperty('--kl-scrim-cx', placement.scrimCx + '%');
    sceneEl.style.setProperty('--kl-scrim-cy', placement.scrimCy + '%');

    return { active: true, fallback: false, bounds, placement };
  }

  function mountVisualRuntime(doc, win) {
    const d = doc || (typeof document !== 'undefined' ? document : null);
    const w = win || (typeof window !== 'undefined' ? window : null);
    if (!d || !w) return null;

    const ac = typeof AbortController === 'function' ? new AbortController() : null;
    const signal = ac ? ac.signal : undefined;
    let destroyed = false;
    let recalcRaf = 0;
    let ro = null;
    let lastRecalcWidth = 0;
    let lastRecalcHeight = 0;

    function getCurrentLayoutTier() {
      return resolveLayoutTier(w.innerWidth || (d.documentElement && d.documentElement.clientWidth) || 390);
    }

    function hasAnySceneOverride(scenes) {
      for (let i = 0; i < scenes.length; i++) {
        const sc = scenes[i];
        if (!sc || typeof sc.getAttribute !== 'function') continue;
        if (
          sc.getAttribute('data-content-pos-desktop') ||
          sc.getAttribute('data-content-pos-mobile') ||
          sc.getAttribute('data-typo-desktop-font') ||
          sc.getAttribute('data-typo-desktop-heading-scale') ||
          sc.getAttribute('data-typo-desktop-subtitle-scale') ||
          sc.getAttribute('data-typo-desktop-description-scale') ||
          sc.getAttribute('data-typo-desktop-weight') ||
          sc.getAttribute('data-typo-desktop-color') ||
          sc.getAttribute('data-typo-desktop-align') ||
          sc.getAttribute('data-typo-mobile-font') ||
          sc.getAttribute('data-typo-mobile-heading-scale') ||
          sc.getAttribute('data-typo-mobile-subtitle-scale') ||
          sc.getAttribute('data-typo-mobile-description-scale') ||
          sc.getAttribute('data-typo-mobile-weight') ||
          sc.getAttribute('data-typo-mobile-color') ||
          sc.getAttribute('data-typo-mobile-align')
        ) {
          return true;
        }
      }
      return false;
    }

    function recalculateAll() {
      recalcRaf = 0;
      if (destroyed) return null;
      const vw = w.innerWidth || (d.documentElement && d.documentElement.clientWidth) || 390;
      const vh = w.innerHeight || (d.documentElement && d.documentElement.clientHeight) || 844;
      const tier = resolveLayoutTier(vw);
      if (d.documentElement) {
        d.documentElement.setAttribute('data-home-layout', tier);
      }
      const scenes = typeof d.querySelectorAll === 'function'
        ? Array.from(d.querySelectorAll('.kl-scene[data-scene-id]'))
        : [];
      lastRecalcWidth = vw;
      lastRecalcHeight = vh;
      const summary = {};
      scenes.forEach(function (sc) {
        const id = sc.getAttribute('data-scene-id') || sc.id;
        // Apply typography FIRST so content-position measurement reflects active font/scale
        const typo = applySceneTypography(sc, tier);
        const pos = applyScenePosition(sc, tier);
        summary[id] = { layoutTier: tier, typography: typo, positioning: pos };
      });
      return summary;
    }

    function scheduleRecalc() {
      if (destroyed || recalcRaf) return;
      const vw = w.innerWidth || (d.documentElement && d.documentElement.clientWidth) || 390;
      const vh = w.innerHeight || (d.documentElement && d.documentElement.clientHeight) || 844;
      const widthChanged = vw !== lastRecalcWidth;
      if (!widthChanged) {
        // Ignore dynamic browser toolbar height jitter during active touch/scroll when width is unchanged
        const touchActive = d.documentElement && typeof d.documentElement.getAttribute === 'function'
          && d.documentElement.getAttribute('data-touch-active') === 'true';
        if (touchActive && Math.abs(vh - lastRecalcHeight) < 140) {
          return;
        }
        const scenes = typeof d.querySelectorAll === 'function'
          ? Array.from(d.querySelectorAll('.kl-scene[data-scene-id]'))
          : [];
        if (lastRecalcWidth > 0 && !hasAnySceneOverride(scenes)) {
          lastRecalcHeight = vh;
          return;
        }
      }
      if (typeof w.requestAnimationFrame === 'function') {
        recalcRaf = w.requestAnimationFrame(recalculateAll);
      } else {
        recalculateAll();
      }
    }

    recalculateAll();

    const listenerOpts = signal ? { passive: true, signal } : { passive: true };
    if (typeof w.addEventListener === 'function') {
      w.addEventListener('resize', scheduleRecalc, listenerOpts);
      w.addEventListener('orientationchange', scheduleRecalc, listenerOpts);
    }
    if (w.visualViewport && typeof w.visualViewport.addEventListener === 'function') {
      w.visualViewport.addEventListener('resize', scheduleRecalc, listenerOpts);
    }
    if (d.fonts && d.fonts.ready && typeof d.fonts.ready.then === 'function') {
      d.fonts.ready.then(function () {
        if (!destroyed) recalculateAll();
      }).catch(function () {});
    }
    if (typeof w.ResizeObserver === 'function' && typeof d.querySelectorAll === 'function') {
      ro = new w.ResizeObserver(scheduleRecalc);
      d.querySelectorAll('.kl-scene[data-scene-id]').forEach(function (sc) {
        if (sc.getAttribute('data-scene-id') !== 'sceneFooter') ro.observe(sc);
      });
    }

    function destroy() {
      if (destroyed) return;
      destroyed = true;
      if (recalcRaf && typeof w.cancelAnimationFrame === 'function') {
        w.cancelAnimationFrame(recalcRaf);
        recalcRaf = 0;
      }
      if (ac) ac.abort();
      if (ro) {
        ro.disconnect();
        ro = null;
      }
    }

    return {
      getLayoutTier: getCurrentLayoutTier,
      recalculateAll,
      applySceneTypography,
      applyScenePosition,
      destroy
    };
  }

  return {
    LAYOUT_BREAKPOINT,
    SAFE_AREA_GEOMETRY_VERSION,
    SAFE_INSET_SPECS,
    ALLOWED_FONTS,
    ALLOWED_WEIGHTS,
    ALLOWED_ALIGNS,
    WOFF2_WEIGHT_MAP,
    TYPO_BOUNDS,
    HOME04_DEFAULTS,
    resolveLayoutTier,
    parseNormalizedCoords,
    resolveWoff2Weight,
    normalizeTypographyConfig,
    getSceneMaxGroupWidth,
    computeEffectiveSafeInsets,
    getSafeBounds,
    computeAvailableTravel,
    detectContentOverflow,
    normalizedToRenderedPosition,
    computeContentPlacement,
    renderedPositionToNormalized,
    computeTrueCenterCoord,
    computeSafeEdgeCoord,
    applySceneTypography,
    applyScenePosition,
    clearTypographyAttributes,
    clearCustomPosition,
    mountVisualRuntime
  };
});
