/**
 * KiemLaiUni — Stage 5 Production Authentication Living Scene Engine (AUTH-PROD-MOTION01)
 * ============================================================================
 * Restores both owner-approved interactive authentication scenes in production:
 *
 * 1. DARK THEME ("Thanh Đăng Dạ Độc" — FINAL-R1 / INTERACT02-R4):
 *    - Pre-ignition breathing red wick ember -> natural flame ignition -> resting S1.
 *    - Continuous organic multi-layer procedural oil flame + 3-7 rising ember particles.
 *    - Progressive warm illumination & dark ink-mist clearing driven by Email (~10 chars -> S2;
 *      password NEVER leaks character count).
 *    - Instant Google Hover/Focus S2 illumination preview & smooth restore on leave (ZERO OAuth delay).
 *    - Seamless 28-strip curved ancient book page turn every ~5.0s eligible active time.
 *
 * 2. LIGHT THEME ("Trúc Ảnh Thần Quang — Clear Morning Light, Variant B" — AUTH-LIGHT03):
 *    - Oil lamp strictly extinguished (ZERO flame, ZERO ember, ZERO fire particles).
 *    - 4 ambient painterly sage bamboo leaves + 1 purposeful leaf descending into the 512x362 oil bowl.
 *    - Viscous 2-3 ring concentric elliptical oil ripples clipped 1:1 to inner oil meniscus,
 *      with floating leaf drifting gently off-center.
 *    - Reactive morning daylight reveal + delicate breeze/oil ripple on coarse Email milestones
 *      and Google Hover/Focus Full Morning Reveal (ZERO OAuth delay).
 *    - Seamless 4-spread daytime ancient book page turn every ~5.0s eligible active time.
 *
 * Performance, Lifecycle & Accessibility Guarantees:
 * - Active-theme-only lazy asset loading (ZERO inactive-theme image downloads on initial load).
 * - Single controlled requestAnimationFrame scheduler (zero duplicate loops/timers).
 * - Clean visibilitychange pause/resume (dt clamped <= 0.05s, zero catch-up bursts).
 * - Full prefers-reduced-motion: reduce coherent static fallback (no rAF loop, no bulk page-layer fetch).
 * - Live MutationObserver synchronization with html[data-theme] managed by theme.js.
 * - Zero mock auth, zero prototype debug panel, zero blocking of forms or Google OAuth.
 */
(function (root, factory) {
  "use strict";
  if (typeof module === "object" && typeof module.exports === "object") {
    module.exports = factory();
  } else {
    var api = factory();
    if (!root.KiemLai) {
      root.KiemLai = {};
    }
    root.KiemLai.AuthMotion = api;
    if (typeof document !== "undefined") {
      if (document.readyState === "loading") {
        document.addEventListener("DOMContentLoaded", function () {
          api.initAuthMotion(document, root);
        });
      } else {
        api.initAuthMotion(document, root);
      }
    }
  }
})(typeof globalThis !== "undefined" ? globalThis : typeof window !== "undefined" ? window : this, function () {
  "use strict";

  var EMAIL_REGEX = /^[^\s@]+@[^\s@]+\.[^\s@]{2,}$/;
  var STACKED_BREAKPOINT_PX = 1024;

  var FLAME_TUNING = Object.freeze({
    flameMotionAmplitude: 1.32,
    flameHeightVariance: 0.064,
    flameWidthVariance: 0.038,
    flameTipDrift: 1.34,
    flameFlickerSpeed: 1.12,
    flameCoreIntensity: 1.24,
    flameGlowResponse: 1.26,
    maxEmberParticles: 7
  });

  var IGNITION_CONFIG = Object.freeze({
    emberHoldEndSec: 0.90,
    ignitionEndSec: 1.55,
    ambientSettleEndSec: 2.65,
    preIgnitionBrightness: 0.02,
    s0Brightness: 0.24,
    restingBrightness: 0.57
  });

  var PAGE_TURN_CONFIG = Object.freeze({
    thresholdLight: 0.50,
    intervalSec: 5.0,
    durationSec: 1.00,
    totalSpreads: 4,
    strips: 28,
    canvasYOffset: 117
  });

  var BOOK_CURVES = Object.freeze({
    rightTop: [
      { x: 502.0, y: 76.0 },
      { x: 548.0, y: 28.0 },
      { x: 642.0, y: 56.0 },
      { x: 772.0, y: 114.0 }
    ],
    rightBot: [
      { x: 348.0, y: 322.0 },
      { x: 404.0, y: 268.0 },
      { x: 508.0, y: 296.0 },
      { x: 656.0, y: 366.0 }
    ],
    leftTop: [
      { x: 502.0, y: 76.0 },
      { x: 464.0, y: 16.0 },
      { x: 362.0, y: 16.0 },
      { x: 252.0, y: 32.0 }
    ],
    leftBot: [
      { x: 348.0, y: 322.0 },
      { x: 314.0, y: 246.0 },
      { x: 192.0, y: 260.0 },
      { x: 72.0, y: 248.0 }
    ]
  });

  var BOOK_LIGHT_RATIOS = Object.freeze({
    rightS0: [0.331, 0.306, 0.288],
    rightS1: [0.683, 0.664, 0.644],
    leftS0: [0.386, 0.355, 0.331],
    leftS1: [0.723, 0.702, 0.678]
  });

  var OIL_POOL = Object.freeze({
    cx: 212,
    cy: 131,
    rx: 138,
    ry: 45,
    aspect: 0.335
  });

  var TRANSITION_STATES = Object.freeze({
    STABLE_DARK: "STABLE_DARK",
    PREPARING_DARK_TO_LIGHT: "PREPARING_DARK_TO_LIGHT",
    TRANSITION_DARK_TO_LIGHT: "TRANSITION_DARK_TO_LIGHT",
    STABLE_LIGHT: "STABLE_LIGHT",
    PREPARING_LIGHT_TO_DARK: "PREPARING_LIGHT_TO_DARK",
    TRANSITION_LIGHT_TO_DARK: "TRANSITION_LIGHT_TO_DARK"
  });

  var TRANSITION_CONFIG = Object.freeze({
    darkToLightDurationSec: 2.65,
    lightToDarkDurationSec: 2.55,
    minReversalDurationSec: 0.85,
    prepareTimeoutMs: 4500,
    leadLeafTriggerProgress: 0.34,
    leadLeafFallDurationSec: 0.98
  });

  var WEIGHT_KEYS = Object.freeze([
    "flameScale",
    "wickEmber",
    "emberSpawn",
    "darkGlow",
    "darkMist",
    "lightPlates",
    "morningDesk",
    "sunShafts",
    "morningDust",
    "oilSurface",
    "leadLeaf",
    "ambientBamboo",
    "surfaceLight"
  ]);

  var STABLE_DARK_WEIGHTS = Object.freeze({
    flameScale: 1,
    wickEmber: 1,
    emberSpawn: 1,
    darkGlow: 1,
    darkMist: 1,
    lightPlates: 0,
    morningDesk: 0,
    sunShafts: 0,
    morningDust: 0,
    oilSurface: 0,
    leadLeaf: 0,
    ambientBamboo: 0,
    surfaceLight: 0
  });

  var STABLE_LIGHT_WEIGHTS = Object.freeze({
    flameScale: 0,
    wickEmber: 0,
    emberSpawn: 0,
    darkGlow: 0,
    darkMist: 0,
    lightPlates: 1,
    morningDesk: 1,
    sunShafts: 1,
    morningDust: 1,
    oilSurface: 1,
    leadLeaf: 1,
    ambientBamboo: 1,
    surfaceLight: 1
  });

  var BAMBOO_PALETTE = [
    [91, 119, 102],
    [110, 138, 120],
    [124, 150, 132],
    [82, 108, 93],
    [98, 126, 108]
  ];

  // Production Asset Registry (Light strictly locked to Variant B — Clear Morning Light)
  var ASSET_PATHS = Object.freeze({
    dark: Object.freeze({
      lampS0: "/images/auth/dark/light01r1-lamp-s0-dim.png",
      lampS1: "/images/auth/dark/light01r1-lamp-s1-awakening.png",
      lampS2: "/images/auth/dark/light01r1-lamp-s2-full.png",
      bookS0: "/images/auth/dark/light01r1-book-s0-dim.png",
      bookS1: "/images/auth/dark/light01r1-book-s1-awakening.png",
      bookS2: "/images/auth/dark/light01r1-book-s2-full.png",
      mistVeil: "/images/auth/dark/light01r1-diffuse-ink-mist-veil.png",
      bookLayersPrefix: "/images/auth/dark/book-layers/"
    }),
    light: Object.freeze({
      lampAmbient: "/images/auth/light/daylight-lamp-relight-b-ambient.png",
      lampReveal: "/images/auth/light/daylight-lamp-relight-b-reveal.png",
      bookAmbient: "/images/auth/light/daylight-book-ambient.png",
      bookReveal: "/images/auth/light/daylight-book-reveal.png",
      bookLayersPrefix: "/images/auth/light/book-layers/"
    })
  });

  function clamp(val, min, max) {
    return val < min ? min : val > max ? max : val;
  }

  function lerp(a, b, t) {
    return a + (b - a) * t;
  }

  function easeOutCubic(t) {
    var u = 1 - clamp(t, 0, 1);
    return 1 - u * u * u;
  }

  function easeInOutSine(t) {
    return 0.5 - 0.5 * Math.cos(Math.PI * clamp(t, 0, 1));
  }

  function easeInOutCubic(t) {
    var x = clamp(t, 0, 1);
    return x < 0.5 ? 4 * x * x * x : 1 - Math.pow(-2 * x + 2, 3) / 2;
  }

  function smoothstep(edge0, edge1, x) {
    var t = clamp((x - edge0) / (edge1 - edge0), 0, 1);
    return t * t * (3 - 2 * t);
  }

  function phaseRange(p, startP, endP) {
    return clamp((p - startP) / (endP - startP), 0, 1);
  }

  function cloneWeights(src) {
    var out = {};
    for (var i = 0; i < WEIGHT_KEYS.length; i++) {
      var k = WEIGHT_KEYS[i];
      out[k] = src && typeof src[k] === "number" ? src[k] : 0;
    }
    return out;
  }

  function computeTransitionTargetWeights(direction, progress) {
    var p = clamp(progress, 0, 1);
    if (direction === "dark-to-light") {
      return {
        flameScale: 1 - easeInOutCubic(phaseRange(p, 0.0, 0.30)),
        emberSpawn: 1 - smoothstep(0.0, 0.14, p),
        wickEmber: 1 - easeInOutSine(phaseRange(p, 0.24, 0.42)),
        darkGlow: 1 - easeInOutSine(phaseRange(p, 0.04, 0.40)),
        darkMist: 1 - easeInOutSine(phaseRange(p, 0.18, 0.56)),
        surfaceLight: easeInOutSine(phaseRange(p, 0.24, 0.62)),
        lightPlates: easeInOutSine(phaseRange(p, 0.24, 0.62)),
        morningDesk: easeOutCubic(phaseRange(p, 0.28, 0.66)),
        sunShafts: easeOutCubic(phaseRange(p, 0.30, 0.72)),
        oilSurface: easeOutCubic(phaseRange(p, 0.35, 0.56)),
        leadLeaf: easeOutCubic(phaseRange(p, 0.34, 0.44)),
        morningDust: easeOutCubic(phaseRange(p, 0.46, 0.88)),
        ambientBamboo: easeOutCubic(phaseRange(p, 0.62, 0.94))
      };
    }
    // light-to-dark: bamboo calms -> dust & sunbeams fade -> morning desk & plates darken WITH room -> wick ember awakens -> flame ignites
    return {
      ambientBamboo: 1 - easeInOutSine(phaseRange(p, 0.0, 0.34)),
      leadLeaf: 1 - easeInOutSine(phaseRange(p, 0.0, 0.30)),
      oilSurface: 1 - easeInOutSine(phaseRange(p, 0.06, 0.36)),
      morningDust: 1 - easeInOutSine(phaseRange(p, 0.12, 0.38)),
      sunShafts: 1 - easeInOutSine(phaseRange(p, 0.16, 0.48)),
      morningDesk: 1 - easeInOutSine(phaseRange(p, 0.20, 0.52)),
      lightPlates: 1 - easeInOutSine(phaseRange(p, 0.22, 0.56)),
      surfaceLight: 1 - easeInOutSine(phaseRange(p, 0.22, 0.58)),
      darkMist: easeInOutSine(phaseRange(p, 0.26, 0.60)),
      wickEmber: easeOutCubic(phaseRange(p, 0.46, 0.68)),
      flameScale: easeOutCubic(phaseRange(p, 0.58, 0.94)),
      emberSpawn: smoothstep(0.66, 0.88, p),
      darkGlow: easeInOutSine(phaseRange(p, 0.60, 0.96))
    };
  }

  // Monotonic per-channel re-anchored interpolation:
  // At p === 0, every channel equals startWeights[k] identically (zero snap on mid-flight reversal!).
  // At p === 1, every channel equals the canonical destination endpoint.
  // Because every channel follows its own choreographic curve monotonically from start -> dest,
  // reversing at any progress never flashes already-faded elements back upward.
  function blendTransitionWeights(startWeights, direction, progress) {
    var p = clamp(progress, 0, 1);
    var curve = computeTransitionTargetWeights(direction, p);
    var srcCanon = direction === "dark-to-light" ? STABLE_DARK_WEIGHTS : STABLE_LIGHT_WEIGHTS;
    var dstCanon = direction === "dark-to-light" ? STABLE_LIGHT_WEIGHTS : STABLE_DARK_WEIGHTS;
    var out = {};
    for (var i = 0; i < WEIGHT_KEYS.length; i++) {
      var k = WEIGHT_KEYS[i];
      var u = Math.abs(curve[k] - srcCanon[k]);
      var fromVal = startWeights && typeof startWeights[k] === "number" ? startWeights[k] : srcCanon[k];
      out[k] = clamp(lerp(fromVal, dstCanon[k], u), 0, 1);
    }
    return out;
  }

  function computeReversalDurationSec(startWeights, direction) {
    var dstCanon = direction === "dark-to-light" ? STABLE_LIGHT_WEIGHTS : STABLE_DARK_WEIGHTS;
    var baseDur =
      direction === "dark-to-light"
        ? TRANSITION_CONFIG.darkToLightDurationSec
        : TRANSITION_CONFIG.lightToDarkDurationSec;
    var sumDist = 0;
    var maxDist = 0;
    for (var i = 0; i < WEIGHT_KEYS.length; i++) {
      var k = WEIGHT_KEYS[i];
      var fromVal = startWeights && typeof startWeights[k] === "number" ? startWeights[k] : 1 - dstCanon[k];
      var d = Math.abs(dstCanon[k] - fromVal);
      sumDist += d;
      if (d > maxDist) maxDist = d;
    }
    var avgDist = sumDist / WEIGHT_KEYS.length;
    var distanceFactor = clamp(avgDist * 0.65 + maxDist * 0.35, 0, 1);
    return clamp(lerp(TRANSITION_CONFIG.minReversalDurationSec, baseDur, distanceFactor), TRANSITION_CONFIG.minReversalDurationSec, baseDur);
  }

  function easePageTurn(t) {
    var x = clamp(t, 0, 1);
    var cubic = x < 0.5 ? 4 * x * x * x : 1 - Math.pow(-2 * x + 2, 3) / 2;
    var sine = 0.5 - 0.5 * Math.cos(Math.PI * x);
    return lerp(sine, cubic, 0.52);
  }

  function evalCubicBezier(pts, u) {
    var m = 1 - u;
    var m2 = m * m;
    var m3 = m2 * m;
    var u2 = u * u;
    var u3 = u2 * u;
    return {
      x: m3 * pts[0].x + 3 * m2 * u * pts[1].x + 3 * m * u2 * pts[2].x + u3 * pts[3].x,
      y: m3 * pts[0].y + 3 * m2 * u * pts[1].y + 3 * m * u2 * pts[2].y + u3 * pts[3].y
    };
  }

  function computeIgnitionState(elapsedSec, reduced) {
    if (reduced) {
      return {
        wickPhase: "lit",
        flameBirth: 1.0,
        ambientBrightness: IGNITION_CONFIG.restingBrightness
      };
    }

    if (elapsedSec < IGNITION_CONFIG.emberHoldEndSec) {
      var prep = clamp(elapsedSec / IGNITION_CONFIG.emberHoldEndSec, 0, 1);
      return {
        wickPhase: "ember",
        flameBirth: 0.0,
        ambientBrightness: lerp(IGNITION_CONFIG.preIgnitionBrightness, 0.045, prep * prep)
      };
    }

    if (elapsedSec < IGNITION_CONFIG.ignitionEndSec) {
      var uIg =
        (elapsedSec - IGNITION_CONFIG.emberHoldEndSec) /
        (IGNITION_CONFIG.ignitionEndSec - IGNITION_CONFIG.emberHoldEndSec);
      var eased = easeOutCubic(uIg);
      return {
        wickPhase: "ignition",
        flameBirth: eased,
        ambientBrightness: lerp(0.045, IGNITION_CONFIG.s0Brightness, eased)
      };
    }

    if (elapsedSec < IGNITION_CONFIG.ambientSettleEndSec) {
      var uSettle =
        (elapsedSec - IGNITION_CONFIG.ignitionEndSec) /
        (IGNITION_CONFIG.ambientSettleEndSec - IGNITION_CONFIG.ignitionEndSec);
      return {
        wickPhase: "lit",
        flameBirth: 1.0,
        ambientBrightness: lerp(IGNITION_CONFIG.s0Brightness, IGNITION_CONFIG.restingBrightness, easeInOutSine(uSettle))
      };
    }

    return {
      wickPhase: "lit",
      flameBirth: 1.0,
      ambientBrightness: IGNITION_CONFIG.restingBrightness
    };
  }

  function computeEmailBrightness(nonSpaceCount, emailFocused) {
    if (nonSpaceCount <= 0) {
      return emailFocused ? 0.64 : 0.0;
    }
    if (nonSpaceCount >= 10) {
      return 1.0;
    }
    var t = clamp(nonSpaceCount / 10, 0, 1);
    var curved = Math.pow(t, 0.82);
    return Number(lerp(0.67, 1.0, curved).toFixed(4));
  }

  function computeDaylightTargets(nonSpaceCount, emailFocused, googlePreview) {
    if (googlePreview) {
      return { daylightTarget: 1.0, lifeResponseTarget: 1.0 };
    }
    if (nonSpaceCount >= 10) {
      return { daylightTarget: 1.0, lifeResponseTarget: 0.72 };
    }
    if (nonSpaceCount > 0) {
      var eProg = Math.pow(clamp(nonSpaceCount / 10, 0, 1), 0.85);
      return {
        daylightTarget: Number(eProg.toFixed(4)),
        lifeResponseTarget: Number((eProg * 0.72).toFixed(4))
      };
    }
    if (emailFocused) {
      return { daylightTarget: 0.24, lifeResponseTarget: 0.16 };
    }
    return { daylightTarget: 0.0, lifeResponseTarget: 0.0 };
  }

  // Morning window sunlight & suspended dust articulation strength:
  // - Ambient (daylightReveal = 0): crisp, natural early-morning shafts + visible fine dust (0.56)
  // - Email typing (0 -> 10 chars): progressive daylight clarity & dust prominence (0.56 -> 0.88)
  // - Google Hover / Focus (heroActive = true): clearest full morning illumination (1.00)
  function computeMorningRayStrength(daylightReveal, heroActive) {
    var dRev = clamp(typeof daylightReveal === "number" ? daylightReveal : 0, 0, 1);
    var base = lerp(0.56, 0.88, dRev);
    return Number((heroActive ? Math.max(base, 1.0) : base).toFixed(4));
  }

  // Exact analytical sunlight shaft geometry (3 naturally overlapping, irregular upper-left morning shafts)
  function getMorningSunShafts(stacked) {
    if (stacked) {
      return [
        // Broad primary lamp-to-tabletop morning shaft
        { x0: -45, y0: 20, x1: 420, y1: 770, w0: 150, w1: 285, weight: 0.96 },
        // Irregular narrow lattice sliver bridging lamp spout & left open book page
        { x0: 135, y0: -30, x1: 605, y1: 790, w0: 56, w1: 120, weight: 0.68 },
        // Broad secondary open-book morning shaft aimed squarely through mobile book (630, 657)
        { x0: 265, y0: -45, x1: 825, y1: 830, w0: 156, w1: 305, weight: 1.0 }
      ];
    }
    return [
      // Broad primary lamp shaft: enters upper-left window, kisses celadon lamp (292,475) & oil surface
      { x0: -45, y0: 45, x1: 485, y1: 785, w0: 154, w1: 305, weight: 0.96 },
      // Irregular narrow window-lattice sliver bridging lamp spout & left page
      { x0: 112, y0: -30, x1: 590, y1: 795, w0: 56, w1: 120, weight: 0.66 },
      // Broad open-book morning shaft: sweeps squarely across open book center (538,594) & calligraphy
      { x0: 205, y0: -45, x1: 705, y1: 835, w0: 152, w1: 300, weight: 1.0 }
    ];
  }

  // Evaluate local morning sunlight field intensity [0..1] at stage coordinates (x, y)
  // Used to couple airborne dust visibility strictly to illuminated sunbeams!
  function sampleSunbeamField(x, y, stacked) {
    var shafts = getMorningSunShafts(Boolean(stacked));
    var best = 0;
    for (var i = 0; i < shafts.length; i++) {
      var s = shafts[i];
      var dx = s.x1 - s.x0;
      var dy = s.y1 - s.y0;
      var len2 = dx * dx + dy * dy;
      if (len2 < 1) continue;
      var t = clamp(((x - s.x0) * dx + (y - s.y0) * dy) / len2, 0, 1);
      var px = s.x0 + dx * t;
      var py = s.y0 + dy * t;
      var dist = Math.hypot(x - px, y - py);
      var halfW = lerp(s.w0, s.w1, t) * 0.5;
      if (dist < halfW) {
        var radial = Math.cos((dist / halfW) * Math.PI * 0.5);
        // Gentle longitudinal attenuation along the beam
        var along = clamp(t / 0.14, 0, 1) * clamp((1.0 - t) / 0.24, 0, 1);
        var val = radial * radial * along * s.weight;
        if (val > best) best = val;
      }
    }
    return Number(clamp(best, 0, 1).toFixed(4));
  }

  function oilToStageCoords(ox, oy, isStackedViewport) {
    var u = ox / 512;
    var v = oy / 362;
    if (isStackedViewport) {
      return {
        x: (0.06667 + 0.34359 * u) * 960,
        y: (0.39683 + 0.37698 * v) * 900
      };
    }
    return {
      x: (0.16667 + 0.275 * u) * 960,
      y: (0.42444 + 0.20778 * v) * 900
    };
  }

  function isPageTurnEligible(params) {
    if (!params || params.reduced || params.paused || params.tabHidden || params.transitioning) {
      return false;
    }
    if (params.theme === "light") {
      return Boolean(params.dayBookLayersReady);
    }
    return Boolean(
      params.bookLayersReady &&
        params.wickPhase === "lit" &&
        params.flameBirth >= 0.98 &&
        params.currentLight > PAGE_TURN_CONFIG.thresholdLight
    );
  }

  function buildThemeAssetList(theme, includeBookLayers) {
    var urls = [];
    if (theme === "dark") {
      urls.push(
        ASSET_PATHS.dark.lampS0,
        ASSET_PATHS.dark.lampS1,
        ASSET_PATHS.dark.lampS2,
        ASSET_PATHS.dark.bookS0,
        ASSET_PATHS.dark.bookS1,
        ASSET_PATHS.dark.bookS2,
        ASSET_PATHS.dark.mistVeil
      );
      if (includeBookLayers) {
        var darkTags = ["s0", "s1", "s2"];
        for (var i = 0; i < PAGE_TURN_CONFIG.totalSpreads; i++) {
          urls.push(ASSET_PATHS.dark.bookLayersPrefix + "page-right-" + i + ".png");
          urls.push(ASSET_PATHS.dark.bookLayersPrefix + "page-left-" + i + ".png");
          for (var t = 0; t < darkTags.length; t++) {
            urls.push(ASSET_PATHS.dark.bookLayersPrefix + "plate-right-" + i + "-" + darkTags[t] + ".png");
            urls.push(ASSET_PATHS.dark.bookLayersPrefix + "plate-left-" + i + "-" + darkTags[t] + ".png");
          }
        }
      }
    } else {
      urls.push(
        ASSET_PATHS.light.lampAmbient,
        ASSET_PATHS.light.lampReveal,
        ASSET_PATHS.light.bookAmbient,
        ASSET_PATHS.light.bookReveal
      );
      if (includeBookLayers) {
        var dayTags = ["ambient", "reveal"];
        for (var j = 0; j < PAGE_TURN_CONFIG.totalSpreads; j++) {
          urls.push(ASSET_PATHS.light.bookLayersPrefix + "page-right-" + j + ".png");
          urls.push(ASSET_PATHS.light.bookLayersPrefix + "page-left-" + j + ".png");
          for (var d = 0; d < dayTags.length; d++) {
            urls.push(ASSET_PATHS.light.bookLayersPrefix + "plate-right-" + j + "-" + dayTags[d] + ".png");
            urls.push(ASSET_PATHS.light.bookLayersPrefix + "plate-left-" + j + "-" + dayTags[d] + ".png");
          }
        }
      }
    }
    return urls;
  }

  var activeController = null;

  function initAuthMotion(doc, win, options) {
    if (!doc || !win) {
      return null;
    }
    var opts = options || {};
    var prepareTimeoutMs =
      typeof opts.prepareTimeoutMs === "number" && opts.prepareTimeoutMs > 0
        ? opts.prepareTimeoutMs
        : TRANSITION_CONFIG.prepareTimeoutMs;
    var shell = doc.getElementById("authShell");
    var stage = doc.getElementById("stillLifeStage");
    var lampStack = doc.getElementById("lampStack");
    var bookStack = doc.getElementById("bookStack");
    if (!shell || !stage || !lampStack || !bookStack) {
      return null;
    }
    if (stage.dataset.motionMounted === "true" && activeController) {
      return activeController;
    }
    stage.dataset.motionMounted = "true";

    var rootEl = doc.documentElement;
    var bodyEl = doc.body;
    var shellAtmosphere = doc.getElementById("shellAtmosphere");
    var bookCastGroup = doc.getElementById("bookCastGroup");
    var authBrandHeader = doc.getElementById("authBrandHeader");
    var authBrandMark = doc.getElementById("authBrandMark");
    var authBrandName = doc.getElementById("authBrandName");

    var layerMorningWash = stage.querySelector(".layer-morning-wash");
    var layerMorningSun = stage.querySelector(".layer-morning-sun");
    var layerTabletopEmergence = stage.querySelector(".layer-tabletop-emergence");
    var layerTabletopRear = stage.querySelector(".layer-tabletop-rear");
    var layerRadiance = stage.querySelector(".layer-radiance");
    var layerPoolOuter = stage.querySelector(".layer-pool-outer");
    var layerPoolBeam = stage.querySelector(".layer-pool-beam");
    var layerLampShadows = stage.querySelector(".layer-lamp-shadows");
    var layerLampShadowsDay = stage.querySelector(".layer-lamp-shadows-day");
    var layerEdgeDissolve = stage.querySelector(".layer-edge-dissolve-mobile");

    // Mount shared lightweight decorative containers & canvases (NO inactive-theme <img> src mounted yet!)
    function createEl(tag, className, id) {
      var el = doc.createElement(tag);
      if (className) el.className = className;
      if (id) el.id = id;
      return el;
    }

    var layerWoodGrain = createEl("div", "layer-wood-grain", "layerWoodGrain");
    for (var gIdx = 1; gIdx <= 5; gIdx++) {
      layerWoodGrain.appendChild(createEl("span", "grain-line g" + gIdx));
    }
    if (layerPoolBeam && layerPoolBeam.parentNode === stage) {
      stage.insertBefore(layerWoodGrain, layerPoolBeam.nextSibling);
    } else {
      stage.appendChild(layerWoodGrain);
    }

    var layerMistBack = createEl("div", "layer-mist-back", "layerMistBack");
    layerMistBack.appendChild(createEl("div", "mist-ink-wash-back"));
    if (layerLampShadows && layerLampShadows.parentNode === stage) {
      stage.insertBefore(layerMistBack, layerLampShadows);
    } else {
      stage.appendChild(layerMistBack);
    }

    var lampDarkVeil = createEl("div", "lamp-dark-veil", "lampDarkVeil");
    lampStack.appendChild(lampDarkVeil);

    var lampOilRippleCanvas = createEl("canvas", "lamp-oil-ripple-canvas", "lampOilRippleCanvas");
    lampOilRippleCanvas.width = 512;
    lampOilRippleCanvas.height = 362;
    lampOilRippleCanvas.setAttribute("aria-hidden", "true");
    lampStack.appendChild(lampOilRippleCanvas);

    var layerOilReflection = createEl("div", "layer-oil-reflection", "layerOilReflection");
    var layerCeramicRim = createEl("div", "layer-ceramic-rim", "layerCeramicRim");
    if (lampStack.nextSibling) {
      stage.insertBefore(layerOilReflection, lampStack.nextSibling);
      stage.insertBefore(layerCeramicRim, layerOilReflection.nextSibling);
    } else {
      stage.appendChild(layerOilReflection);
      stage.appendChild(layerCeramicRim);
    }

    var bookPageCanvas = createEl("canvas", "book-page-canvas", "bookPageCanvas");
    bookPageCanvas.width = 836;
    bookPageCanvas.height = 567;
    bookPageCanvas.setAttribute("aria-hidden", "true");
    bookStack.appendChild(bookPageCanvas);

    var bookLeftCatchlight = createEl("div", "book-left-page-catchlight", "bookLeftCatchlight");
    var bookRightFill = createEl("div", "book-right-page-fill", "bookRightFill");
    var bookDarkVeil = createEl("div", "book-dark-veil", "bookDarkVeil");
    var bookMorningSheen = createEl("div", "book-morning-sheen", "bookMorningSheen");
    bookStack.appendChild(bookLeftCatchlight);
    bookStack.appendChild(bookRightFill);
    bookStack.appendChild(bookDarkVeil);
    bookStack.appendChild(bookMorningSheen);

    var morningAtmoCanvas = createEl("canvas", "layer-morning-atmo-canvas", "morningAtmoCanvas");
    morningAtmoCanvas.width = 960;
    morningAtmoCanvas.height = 900;
    morningAtmoCanvas.setAttribute("aria-hidden", "true");
    if (layerMorningSun && layerMorningSun.parentNode === stage) {
      stage.insertBefore(morningAtmoCanvas, layerMorningSun.nextSibling);
    } else {
      stage.insertBefore(morningAtmoCanvas, stage.firstChild);
    }

    var flameCanvas = createEl("canvas", "layer-flame-canvas", "flameCanvas");
    flameCanvas.width = 420;
    flameCanvas.height = 580;
    flameCanvas.setAttribute("aria-hidden", "true");

    var morningRaysCanvas = createEl("canvas", "layer-morning-rays-canvas", "morningRaysCanvas");
    morningRaysCanvas.width = 960;
    morningRaysCanvas.height = 900;
    morningRaysCanvas.setAttribute("aria-hidden", "true");

    var bambooCanvas = createEl("canvas", "layer-bamboo-canvas", "bambooCanvas");
    bambooCanvas.width = 960;
    bambooCanvas.height = 900;
    bambooCanvas.setAttribute("aria-hidden", "true");

    var layerMistFront = createEl("div", "layer-mist-front", "layerMistFront");
    layerMistFront.appendChild(createEl("div", "mist-ink-wash-front"));

    if (layerEdgeDissolve && layerEdgeDissolve.parentNode === stage) {
      stage.insertBefore(flameCanvas, layerEdgeDissolve);
      stage.insertBefore(morningRaysCanvas, layerEdgeDissolve);
      stage.insertBefore(bambooCanvas, layerEdgeDissolve);
      stage.insertBefore(layerMistFront, layerEdgeDissolve);
    } else {
      stage.appendChild(flameCanvas);
      stage.appendChild(morningRaysCanvas);
      stage.appendChild(bambooCanvas);
      stage.appendChild(layerMistFront);
    }

    var ctx = flameCanvas.getContext ? flameCanvas.getContext("2d") : null;
    var morningAtmoCtx = morningAtmoCanvas.getContext ? morningAtmoCanvas.getContext("2d") : null;
    var morningRaysCtx = morningRaysCanvas.getContext ? morningRaysCanvas.getContext("2d") : null;
    var bambooCtx = bambooCanvas.getContext ? bambooCanvas.getContext("2d") : null;
    var oilRippleCtx = lampOilRippleCanvas.getContext ? lampOilRippleCanvas.getContext("2d") : null;
    var bookCtx = bookPageCanvas.getContext ? bookPageCanvas.getContext("2d") : null;

    var pageScratch = doc.createElement("canvas");
    pageScratch.width = bookPageCanvas.width;
    pageScratch.height = bookPageCanvas.height;
    var scratchCtx = pageScratch.getContext ? pageScratch.getContext("2d") : null;

    // Lazy-mounted active-theme <img> references (strictly zero inactive-theme network requests)
    var darkDom = {
      mounted: false,
      baseLoaded: false,
      baseDecoded: false,
      mistBack: null,
      mistFront: null,
      lampS0: null,
      lampS1: null,
      lampS2: null,
      bookS0: null,
      bookS1: null,
      bookS2: null
    };

    var lightDom = {
      mounted: false,
      baseLoaded: false,
      baseDecoded: false,
      lampAmbient: null,
      lampReveal: null,
      bookAmbient: null,
      bookReveal: null
    };

    var bookLayers = {
      darkRequested: false,
      lightRequested: false,
      right: new Array(PAGE_TURN_CONFIG.totalSpreads).fill(null),
      left: new Array(PAGE_TURN_CONFIG.totalSpreads).fill(null),
      plateRight: Array.from({ length: PAGE_TURN_CONFIG.totalSpreads }, function () {
        return { s0: null, s1: null, s2: null };
      }),
      plateLeft: Array.from({ length: PAGE_TURN_CONFIG.totalSpreads }, function () {
        return { s0: null, s1: null, s2: null };
      }),
      ready: false,
      dayRight: new Array(PAGE_TURN_CONFIG.totalSpreads).fill(null),
      dayLeft: new Array(PAGE_TURN_CONFIG.totalSpreads).fill(null),
      dayPlateRight: Array.from({ length: PAGE_TURN_CONFIG.totalSpreads }, function () {
        return { ambient: null, reveal: null };
      }),
      dayPlateLeft: Array.from({ length: PAGE_TURN_CONFIG.totalSpreads }, function () {
        return { ambient: null, reveal: null };
      }),
      dayReady: false
    };

    function resolveEffectiveTheme() {
      var localOverride = rootEl.getAttribute("data-auth-theme");
      if (localOverride === "dark" || localOverride === "light") {
        return localOverride;
      }
      return rootEl.getAttribute("data-theme") === "dark" ? "dark" : "light";
    }

    var reducedMotionQuery =
      typeof win.matchMedia === "function" ? win.matchMedia("(prefers-reduced-motion: reduce)") : { matches: false };
    var initialTheme = resolveEffectiveTheme();
    var initialReduced = Boolean(reducedMotionQuery && reducedMotionQuery.matches);
    var saveDataEnabled = Boolean(win.navigator && win.navigator.connection && win.navigator.connection.saveData);

    var state = {
      theme: initialTheme,
      focusedField: null,
      daylightTarget: 0.0,
      daylightReveal: 0.0,
      morningRayStrength: 0.56,
      visibleDustMotes: 0,
      woodDeskRendered: false,
      lifeResponseTarget: 0.0,
      lifeResponse: 0.0,
      heroResponseActive: false,
      breezeImpulse: 0.0,
      lastEmailCoarseBucket: 0,
      lastEmailRippleTime: -10,
      lastHeroLeafTime: -10,
      activeBambooLeaves: 0,
      oilLeafTouchCount: 0,
      totalRipplesSpawned: 0,
      emailRipplesSpawned: 0,
      heroRipplesSpawned: 0,
      lastRippleStrength: 0,
      lastRippleKind: "none",

      ignitionElapsed: initialReduced ? IGNITION_CONFIG.ambientSettleEndSec : 0.0,
      wickPhase: initialReduced ? "lit" : "ember",
      flameBirth: initialReduced ? 1.0 : 0.0,
      ambientBrightness: initialReduced ? IGNITION_CONFIG.restingBrightness : IGNITION_CONFIG.preIgnitionBrightness,

      interactionBrightness: 0.0,
      googleHoverActive: false,
      googleFocusActive: false,
      googleActivatedPreview: false,
      googleImpulseElapsed: -1,

      formRevealReadiness: initialReduced ? 0.36 : 0.0,
      revealReadiness: initialReduced ? 0.36 : 0.0,
      emailNonSpaceLen: 0,

      effectiveTargetBrightness: initialReduced ? IGNITION_CONFIG.restingBrightness : IGNITION_CONFIG.preIgnitionBrightness,
      currentLight: initialReduced ? IGNITION_CONFIG.restingBrightness : IGNITION_CONFIG.preIgnitionBrightness,
      laggedLight: initialReduced ? IGNITION_CONFIG.restingBrightness : IGNITION_CONFIG.preIgnitionBrightness,
      currentReveal: initialReduced ? 0.36 : 0.0,
      stage: initialReduced ? "S1" : "PRE_IGNITION",

      pageIndex: 0,
      pageTurnState: "idle",
      pageTurnTheme: initialTheme,
      pageTurnProgress: 0.0,
      pageTurnCycleElapsed: 0.0,
      pageTurnEligible: false,
      dippedBelowDuringTurn: false,
      pageTurnCount: 0,
      pageTurnTriggeredAtLight: null,
      turnStartElapsedLog: [],

      ambientTime: 0.0,
      mistTime: 0.0,
      systemReducedMotion: initialReduced,
      tabHidden: doc.visibilityState === "hidden",
      destroyed: false,

      rafId: null,
      inFrame: false,
      lastFrameTs: 0,
      frameCount: 0,
      lastTipOffsetX: 0,
      lastFlameHeight: 0,
      lastEmberGlow: 0,
      inputDebounceTimer: null,
      blurDecayTimer: null,
      bookLayerTimer: null,
      prepareTimeoutId: null,
      isInternalThemeCommit: false,
      lastTransitionError: null,
      prepareFailureCount: 0
    };

    var transition = {
      mode: initialTheme === "dark" ? TRANSITION_STATES.STABLE_DARK : TRANSITION_STATES.STABLE_LIGHT,
      sourceTheme: initialTheme,
      targetTheme: initialTheme,
      direction: null,
      elapsedSec: 0,
      durationSec: 0,
      progress: 1,
      token: 0,
      leadLeafLaunched: false,
      surfaceCommitted: true,
      cleanupComplete: true,
      startWeights: cloneWeights(initialTheme === "dark" ? STABLE_DARK_WEIGHTS : STABLE_LIGHT_WEIGHTS),
      currentWeights: cloneWeights(initialTheme === "dark" ? STABLE_DARK_WEIGHTS : STABLE_LIGHT_WEIGHTS)
    };

    function isTransitionPreparing() {
      return (
        transition.mode === TRANSITION_STATES.PREPARING_DARK_TO_LIGHT ||
        transition.mode === TRANSITION_STATES.PREPARING_LIGHT_TO_DARK
      );
    }

    function isTransitionPlaying() {
      return (
        transition.mode === TRANSITION_STATES.TRANSITION_DARK_TO_LIGHT ||
        transition.mode === TRANSITION_STATES.TRANSITION_LIGHT_TO_DARK
      );
    }

    function isTransitionActive() {
      return isTransitionPreparing() || isTransitionPlaying();
    }

    function getActiveRenderWeights() {
      if (isTransitionPlaying()) {
        return transition.currentWeights;
      }
      return state.theme === "dark" ? STABLE_DARK_WEIGHTS : STABLE_LIGHT_WEIGHTS;
    }

    function clearPrepareTimeout() {
      if (state.prepareTimeoutId !== null) {
        win.clearTimeout(state.prepareTimeoutId);
        state.prepareTimeoutId = null;
      }
    }

    function dispatchThemeReconcile(theme, errorCode) {
      if (typeof win.dispatchEvent === "function" && typeof win.CustomEvent === "function") {
        win.dispatchEvent(
          new win.CustomEvent("kl:auth-theme-reconcile", {
            detail: { theme: theme, error: errorCode || null }
          })
        );
      }
    }

    function commitAuthThemeAttr(nextTheme) {
      state.isInternalThemeCommit = true;
      try {
        rootEl.setAttribute("data-auth-theme", nextTheme);
      } finally {
        state.isInternalThemeCommit = false;
      }
    }

    function clearInlineTransitionLayerStyles() {
      if (layerMorningWash && layerMorningWash.style) layerMorningWash.style.opacity = "";
      if (layerLampShadows && layerLampShadows.style) layerLampShadows.style.opacity = "";
      if (layerLampShadowsDay && layerLampShadowsDay.style) layerLampShadowsDay.style.opacity = "";
      if (layerTabletopEmergence && layerTabletopEmergence.style) layerTabletopEmergence.style.opacity = "";
      if (layerTabletopRear && layerTabletopRear.style) layerTabletopRear.style.opacity = "";
      if (layerEdgeDissolve && layerEdgeDissolve.style) layerEdgeDissolve.style.opacity = "";
      if (darkDom.lampS0 && darkDom.lampS0.style) darkDom.lampS0.style.opacity = "";
      if (darkDom.bookS0 && darkDom.bookS0.style) darkDom.bookS0.style.opacity = "";
      if (lightDom.lampAmbient && lightDom.lampAmbient.style) lightDom.lampAmbient.style.opacity = "";
      if (lightDom.bookAmbient && lightDom.bookAmbient.style) lightDom.bookAmbient.style.opacity = "";
    }

    var seed = 13379;
    function nextRand() {
      seed = (seed * 1664525 + 1013904223) >>> 0;
      return seed / 4294967296;
    }

    var particles = [];
    var particleSpawnCooldown = 0.25;

    var bambooLeaves = [
      { x: 748, y: 162, vx: -14.8, vy: 10.6, len: 37, wid: 8.4, rot: 0.42, rotSpd: 0.18, swayAmp: 11.5, swayFreq: 0.50, phase: 0.4, alpha: 0.48, color: BAMBOO_PALETTE[0], flipPhase: 0.2, flipFreq: 0.44 },
      { x: 565, y: 235, vx: -12.8, vy: 9.4, len: 30, wid: 7.0, rot: -0.35, rotSpd: -0.14, swayAmp: 9.5, swayFreq: 0.44, phase: 1.9, alpha: 0.40, color: BAMBOO_PALETTE[1], flipPhase: 1.3, flipFreq: 0.38 },
      { x: 822, y: 382, vx: -13.8, vy: 9.9, len: 40, wid: 8.8, rot: 0.18, rotSpd: -0.16, swayAmp: 13.0, swayFreq: 0.47, phase: 4.5, alpha: 0.44, color: BAMBOO_PALETTE[3], flipPhase: 0.8, flipFreq: 0.41 },
      { x: 192, y: 416, vx: -11.9, vy: 8.8, len: 31, wid: 7.2, rot: -0.48, rotSpd: 0.15, swayAmp: 10.5, swayFreq: 0.54, phase: 5.4, alpha: 0.36, color: BAMBOO_PALETTE[2], flipPhase: 3.9, flipFreq: 0.46 }
    ];

    var oilRipples = [];

    var oilLeaf = {
      phase: "waiting",
      elapsed: 0,
      waitTarget: 1.65,
      fallDuration: 2.85,
      touchDuration: 0.24,
      floatDuration: 4.10,
      fadeDuration: 1.30,
      sourceKind: "ambient",
      startStageX: 430,
      startStageY: 112,
      targetOx: 224,
      targetOy: 130,
      stageX: 430,
      stageY: 112,
      ox: 224,
      oy: 130,
      rot: 0.48,
      floatRot: -0.14,
      driftVx: -5.4,
      driftVy: 1.45,
      len: 35,
      wid: 8.0,
      color: BAMBOO_PALETTE[4],
      alpha: 0.0,
      nudgeElapsed: -1
    };

    function isReducedMotionActive() {
      return state.systemReducedMotion;
    }

    function isAmbientRunning() {
      return !state.destroyed && !isReducedMotionActive() && !state.tabHidden;
    }

    function isGooglePreviewActive() {
      return Boolean(state.googleHoverActive || state.googleFocusActive || state.googleActivatedPreview);
    }

    function isStackedViewport() {
      return (win.innerWidth || 1440) < STACKED_BREAKPOINT_PX;
    }

    function createArtImg(className, id, src, width, height) {
      var img = doc.createElement("img");
      img.className = className;
      if (id) img.id = id;
      if (width) img.width = width;
      if (height) img.height = height;
      img.alt = "";
      img.decoding = "async";
      img.draggable = false;
      img.src = src;
      return img;
    }

    function markHydratedForTheme(theme) {
      if (theme === "dark" && darkDom.baseLoaded) {
        stage.classList.add("is-dark-motion-hydrated");
      } else if (theme === "light" && lightDom.baseLoaded) {
        stage.classList.add("is-light-motion-hydrated");
      }
    }

    function mountDarkBasePlates(forceRetry) {
      if (!darkDom.mounted) {
        darkDom.mounted = true;

        darkDom.mistBack = createArtImg("mist-tex-dark", null, ASSET_PATHS.dark.mistVeil);
        layerMistBack.appendChild(darkDom.mistBack);
        darkDom.mistFront = createArtImg("mist-tex-dark", null, ASSET_PATHS.dark.mistVeil);
        layerMistFront.appendChild(darkDom.mistFront);

        darkDom.lampS0 = createArtImg("art-plate lamp-s0", "lampS0", ASSET_PATHS.dark.lampS0, 512, 362);
        darkDom.lampS1 = createArtImg("art-plate lamp-s1", "lampS1", ASSET_PATHS.dark.lampS1, 512, 362);
        darkDom.lampS2 = createArtImg("art-plate lamp-s2", "lampS2", ASSET_PATHS.dark.lampS2, 512, 362);
        lampStack.insertBefore(darkDom.lampS0, lampDarkVeil);
        lampStack.insertBefore(darkDom.lampS1, lampDarkVeil);
        lampStack.insertBefore(darkDom.lampS2, lampDarkVeil);

        darkDom.bookS0 = createArtImg("art-plate book-s0", "bookS0", ASSET_PATHS.dark.bookS0, 836, 450);
        darkDom.bookS1 = createArtImg("art-plate book-s1", "bookS1", ASSET_PATHS.dark.bookS1, 836, 450);
        darkDom.bookS2 = createArtImg("art-plate book-s2", "bookS2", ASSET_PATHS.dark.bookS2, 836, 450);
        bookStack.insertBefore(darkDom.bookS0, bookPageCanvas);
        bookStack.insertBefore(darkDom.bookS1, bookPageCanvas);
        bookStack.insertBefore(darkDom.bookS2, bookPageCanvas);

        var darkReq = [darkDom.lampS0, darkDom.lampS1, darkDom.lampS2, darkDom.bookS0, darkDom.bookS1, darkDom.bookS2, darkDom.mistBack];
        var checkBaseReady = function () {
          if (darkDom.lampS0.complete && darkDom.lampS0.naturalWidth > 0 && darkDom.bookS0.complete && darkDom.bookS0.naturalWidth > 0) {
            darkDom.baseLoaded = true;
            markHydratedForTheme("dark");
          }
          if (darkReq.every(function (im) { return im && im.complete && im.naturalWidth > 0; })) {
            darkDom.baseDecoded = true;
          }
        };
        for (var dr = 0; dr < darkReq.length; dr++) {
          darkReq[dr].addEventListener("load", checkBaseReady, { once: true });
        }
        checkBaseReady();
      } else if (forceRetry) {
        var retryDark = [
          [darkDom.mistBack, ASSET_PATHS.dark.mistVeil],
          [darkDom.mistFront, ASSET_PATHS.dark.mistVeil],
          [darkDom.lampS0, ASSET_PATHS.dark.lampS0],
          [darkDom.lampS1, ASSET_PATHS.dark.lampS1],
          [darkDom.lampS2, ASSET_PATHS.dark.lampS2],
          [darkDom.bookS0, ASSET_PATHS.dark.bookS0],
          [darkDom.bookS1, ASSET_PATHS.dark.bookS1],
          [darkDom.bookS2, ASSET_PATHS.dark.bookS2]
        ];
        for (var rd = 0; rd < retryDark.length; rd++) {
          var imgD = retryDark[rd][0];
          if (imgD && (!imgD.complete || imgD.naturalWidth === 0)) {
            imgD.src = retryDark[rd][1];
          }
        }
      }
    }

    function ensureDarkAssetsLoaded(includeBookLayers) {
      if (isReducedMotionActive()) {
        // Reduced motion keeps already-loaded static S1 lamp & book plates cleanly without bulk fetches
        return;
      }
      mountDarkBasePlates(false);

      if (includeBookLayers !== false && !bookLayers.darkRequested && !saveDataEnabled) {
        bookLayers.darkRequested = true;
        var tags = ["s0", "s1", "s2"];
        var total = PAGE_TURN_CONFIG.totalSpreads * (2 + 2 * tags.length);
        var loaded = 0;

        var onDarkBookReady = function () {
          loaded += 1;
          if (loaded === total) {
            bookLayers.ready = true;
            renderBookComposite(state.laggedLight, state.currentReveal);
          }
        };

        for (var i = 0; i < PAGE_TURN_CONFIG.totalSpreads; i++) {
          (function (idx) {
            var rImg = new win.Image();
            rImg.decoding = "async";
            rImg.onload = function () {
              bookLayers.right[idx] = rImg;
              onDarkBookReady();
            };
            rImg.src = ASSET_PATHS.dark.bookLayersPrefix + "page-right-" + idx + ".png";

            var lImg = new win.Image();
            lImg.decoding = "async";
            lImg.onload = function () {
              bookLayers.left[idx] = lImg;
              onDarkBookReady();
            };
            lImg.src = ASSET_PATHS.dark.bookLayersPrefix + "page-left-" + idx + ".png";

            for (var t = 0; t < tags.length; t++) {
              (function (tag) {
                var pr = new win.Image();
                pr.decoding = "async";
                pr.onload = function () {
                  bookLayers.plateRight[idx][tag] = pr;
                  onDarkBookReady();
                };
                pr.src = ASSET_PATHS.dark.bookLayersPrefix + "plate-right-" + idx + "-" + tag + ".png";

                var pl = new win.Image();
                pl.decoding = "async";
                pl.onload = function () {
                  bookLayers.plateLeft[idx][tag] = pl;
                  onDarkBookReady();
                };
                pl.src = ASSET_PATHS.dark.bookLayersPrefix + "plate-left-" + idx + "-" + tag + ".png";
              })(tags[t]);
            }
          })(i);
        }
      }
    }

    function mountLightBasePlates(forceRetry) {
      if (!lightDom.mounted) {
        lightDom.mounted = true;

        lightDom.lampAmbient = createArtImg("art-plate lamp-day-ambient", "lampDayAmbient", ASSET_PATHS.light.lampAmbient, 512, 362);
        lightDom.lampReveal = createArtImg("art-plate lamp-day-reveal", "lampDayReveal", ASSET_PATHS.light.lampReveal, 512, 362);
        lampStack.insertBefore(lightDom.lampAmbient, lampOilRippleCanvas);
        lampStack.insertBefore(lightDom.lampReveal, lampOilRippleCanvas);

        lightDom.bookAmbient = createArtImg("art-plate book-day-ambient", "bookDayAmbient", ASSET_PATHS.light.bookAmbient, 836, 450);
        lightDom.bookReveal = createArtImg("art-plate book-day-reveal", "bookDayReveal", ASSET_PATHS.light.bookReveal, 836, 450);
        bookStack.insertBefore(lightDom.bookAmbient, bookPageCanvas);
        bookStack.insertBefore(lightDom.bookReveal, bookPageCanvas);

        var lightReq = [lightDom.lampAmbient, lightDom.lampReveal, lightDom.bookAmbient, lightDom.bookReveal];
        var checkLightReady = function () {
          if (
            lightDom.lampAmbient.complete &&
            lightDom.lampAmbient.naturalWidth > 0 &&
            lightDom.bookAmbient.complete &&
            lightDom.bookAmbient.naturalWidth > 0
          ) {
            lightDom.baseLoaded = true;
            markHydratedForTheme("light");
          }
          if (lightReq.every(function (im) { return im && im.complete && im.naturalWidth > 0; })) {
            lightDom.baseDecoded = true;
          }
        };
        for (var lr = 0; lr < lightReq.length; lr++) {
          lightReq[lr].addEventListener("load", checkLightReady, { once: true });
        }
        checkLightReady();
      } else if (forceRetry) {
        var retryLight = [
          [lightDom.lampAmbient, ASSET_PATHS.light.lampAmbient],
          [lightDom.lampReveal, ASSET_PATHS.light.lampReveal],
          [lightDom.bookAmbient, ASSET_PATHS.light.bookAmbient],
          [lightDom.bookReveal, ASSET_PATHS.light.bookReveal]
        ];
        for (var rl = 0; rl < retryLight.length; rl++) {
          var imgL = retryLight[rl][0];
          if (imgL && (!imgL.complete || imgL.naturalWidth === 0)) {
            imgL.src = retryLight[rl][1];
          }
        }
      }
    }

    function ensureLightAssetsLoaded(includeBookLayers) {
      if (isReducedMotionActive()) {
        // Reduced motion keeps already-loaded static Variant B ambient plates cleanly without bulk fetches
        return;
      }
      mountLightBasePlates(false);

      if (includeBookLayers !== false && !bookLayers.lightRequested && !saveDataEnabled) {
        bookLayers.lightRequested = true;
        var dayTags = ["ambient", "reveal"];
        var dayTotal = PAGE_TURN_CONFIG.totalSpreads * (2 + 2 * dayTags.length);
        var dayLoaded = 0;

        var onDayBookReady = function () {
          dayLoaded += 1;
          if (dayLoaded === dayTotal) {
            bookLayers.dayReady = true;
            renderBookComposite(state.laggedLight, state.currentReveal);
          }
        };

        for (var i = 0; i < PAGE_TURN_CONFIG.totalSpreads; i++) {
          (function (idx) {
            var drImg = new win.Image();
            drImg.decoding = "async";
            drImg.onload = function () {
              bookLayers.dayRight[idx] = drImg;
              onDayBookReady();
            };
            drImg.src = ASSET_PATHS.light.bookLayersPrefix + "page-right-" + idx + ".png";

            var dlImg = new win.Image();
            dlImg.decoding = "async";
            dlImg.onload = function () {
              bookLayers.dayLeft[idx] = dlImg;
              onDayBookReady();
            };
            dlImg.src = ASSET_PATHS.light.bookLayersPrefix + "page-left-" + idx + ".png";

            for (var d = 0; d < dayTags.length; d++) {
              (function (dTag) {
                var dpr = new win.Image();
                dpr.decoding = "async";
                dpr.onload = function () {
                  bookLayers.dayPlateRight[idx][dTag] = dpr;
                  onDayBookReady();
                };
                dpr.src = ASSET_PATHS.light.bookLayersPrefix + "plate-right-" + idx + "-" + dTag + ".png";

                var dpl = new win.Image();
                dpl.decoding = "async";
                dpl.onload = function () {
                  bookLayers.dayPlateLeft[idx][dTag] = dpl;
                  onDayBookReady();
                };
                dpl.src = ASSET_PATHS.light.bookLayersPrefix + "plate-left-" + idx + "-" + dTag + ".png";
              })(dayTags[d]);
            }
          })(i);
        }
      }
    }

    function hasSpreadPlatesReady(theme, spreadIdx) {
      if (spreadIdx <= 0 || spreadIdx >= PAGE_TURN_CONFIG.totalSpreads) return true;
      if (theme === "light") {
        var dl = bookLayers.dayPlateLeft[spreadIdx];
        var dr = bookLayers.dayPlateRight[spreadIdx];
        return Boolean(dl && dl.ambient && dl.reveal && dr && dr.ambient && dr.reveal);
      }
      var kl = bookLayers.plateLeft[spreadIdx];
      var kr = bookLayers.plateRight[spreadIdx];
      return Boolean(kl && kl.s0 && kl.s1 && kl.s2 && kr && kr.s0 && kr.s1 && kr.s2);
    }

    function waitForImageReadyAndDecoded(img) {
      if (typeof opts.imageDecodeWaiter === "function") {
        return opts.imageDecodeWaiter(img);
      }
      if (!img) {
        return Promise.reject(new Error("asset-missing"));
      }
      var decodeIfSupported = function () {
        if (img.naturalWidth === 0) {
          return Promise.reject(new Error("asset-load-error"));
        }
        if (typeof img.decode === "function") {
          return Promise.resolve(img.decode()).catch(function () {
            throw new Error("asset-decode-error");
          });
        }
        return Promise.resolve();
      };
      if (img.complete) {
        if (img.naturalWidth > 0) {
          return decodeIfSupported();
        }
        return Promise.reject(new Error("asset-load-error"));
      }
      return new Promise(function (resolve, reject) {
        var settled = false;
        var onLoad = function () {
          if (settled) return;
          settled = true;
          decodeIfSupported().then(resolve, reject);
        };
        var onError = function () {
          if (settled) return;
          settled = true;
          reject(new Error("asset-load-error"));
        };
        img.addEventListener("load", onLoad, { once: true });
        img.addEventListener("error", onError, { once: true });
      });
    }

    function loadSingleSpreadPlates(theme, spreadIdx) {
      if (spreadIdx <= 0 || spreadIdx >= PAGE_TURN_CONFIG.totalSpreads || hasSpreadPlatesReady(theme, spreadIdx)) {
        return Promise.resolve();
      }
      var promises = [];
      if (theme === "light") {
        var dayTags = ["ambient", "reveal"];
        for (var dtIdx = 0; dtIdx < dayTags.length; dtIdx++) {
          (function (tag) {
            var pr = new win.Image();
            pr.decoding = "async";
            pr.src = ASSET_PATHS.light.bookLayersPrefix + "plate-right-" + spreadIdx + "-" + tag + ".png";
            promises.push(
              waitForImageReadyAndDecoded(pr).then(function () {
                bookLayers.dayPlateRight[spreadIdx][tag] = pr;
              })
            );
            var pl = new win.Image();
            pl.decoding = "async";
            pl.src = ASSET_PATHS.light.bookLayersPrefix + "plate-left-" + spreadIdx + "-" + tag + ".png";
            promises.push(
              waitForImageReadyAndDecoded(pl).then(function () {
                bookLayers.dayPlateLeft[spreadIdx][tag] = pl;
              })
            );
          })(dayTags[dtIdx]);
        }
      } else {
        var darkTags = ["s0", "s1", "s2"];
        for (var ktIdx = 0; ktIdx < darkTags.length; ktIdx++) {
          (function (tag) {
            var pr = new win.Image();
            pr.decoding = "async";
            pr.src = ASSET_PATHS.dark.bookLayersPrefix + "plate-right-" + spreadIdx + "-" + tag + ".png";
            promises.push(
              waitForImageReadyAndDecoded(pr).then(function () {
                bookLayers.plateRight[spreadIdx][tag] = pr;
              })
            );
            var pl = new win.Image();
            pl.decoding = "async";
            pl.src = ASSET_PATHS.dark.bookLayersPrefix + "plate-left-" + spreadIdx + "-" + tag + ".png";
            promises.push(
              waitForImageReadyAndDecoded(pl).then(function () {
                bookLayers.plateLeft[spreadIdx][tag] = pl;
              })
            );
          })(darkTags[ktIdx]);
        }
      }
      return Promise.all(promises).catch(function () {});
    }

    function prepareThemeBaseAssets(targetTheme, spreadIdxForContinuity, isReduced) {
      var requiredImgs = [];
      if (isReduced) {
        var staticLamp = doc.getElementById("staticLampPlate");
        var staticBook = doc.getElementById("staticBookPlate");
        var attr = targetTheme === "dark" ? "data-dark-src" : "data-light-src";
        var lampSrc = staticLamp ? staticLamp.getAttribute(attr) : targetTheme === "dark" ? ASSET_PATHS.dark.lampS1 : ASSET_PATHS.light.lampAmbient;
        var bookSrc = staticBook ? staticBook.getAttribute(attr) : targetTheme === "dark" ? ASSET_PATHS.dark.bookS1 : ASSET_PATHS.light.bookAmbient;
        var pLamp = new win.Image();
        pLamp.decoding = "async";
        pLamp.src = lampSrc;
        var pBook = new win.Image();
        pBook.decoding = "async";
        pBook.src = bookSrc;
        requiredImgs.push(pLamp, pBook);
      } else if (targetTheme === "light") {
        mountLightBasePlates(true);
        requiredImgs.push(lightDom.lampAmbient, lightDom.lampReveal, lightDom.bookAmbient, lightDom.bookReveal);
      } else {
        mountDarkBasePlates(true);
        requiredImgs.push(
          darkDom.lampS0,
          darkDom.lampS1,
          darkDom.lampS2,
          darkDom.bookS0,
          darkDom.bookS1,
          darkDom.bookS2,
          darkDom.mistBack
        );
      }

      var basePromise = Promise.all(requiredImgs.map(waitForImageReadyAndDecoded)).then(function () {
        if (!isReduced) {
          if (targetTheme === "light") {
            lightDom.baseLoaded = true;
            lightDom.baseDecoded = true;
            // Pre-render procedural morning wooden desk during PREPARING so frame p=0.20 has zero hitch!
            getMorningWoodDeskCanvas(isStackedViewport());
            markHydratedForTheme("light");
          } else {
            darkDom.baseLoaded = true;
            darkDom.baseDecoded = true;
            markHydratedForTheme("dark");
          }
        }
      });

      var combined =
        !isReduced && spreadIdxForContinuity > 0 && !saveDataEnabled
          ? Promise.all([basePromise, loadSingleSpreadPlates(targetTheme, spreadIdxForContinuity)])
          : basePromise;

      return new Promise(function (resolve, reject) {
        var done = false;
        clearPrepareTimeout();
        state.prepareTimeoutId = win.setTimeout(function () {
          if (done) return;
          done = true;
          state.prepareTimeoutId = null;
          reject(new Error("prepare-timeout"));
        }, prepareTimeoutMs);

        combined.then(
          function () {
            if (done) return;
            done = true;
            clearPrepareTimeout();
            resolve();
          },
          function (err) {
            if (done) return;
            done = true;
            clearPrepareTimeout();
            reject(err || new Error("asset-load-error"));
          }
        );
      });
    }

    function ensureActiveThemeAssets() {
      if (state.theme === "dark") {
        ensureDarkAssetsLoaded(true);
      } else {
        ensureLightAssetsLoaded(true);
      }
    }

    function getActiveEmailInput() {
      var forgotPanel = doc.getElementById("forgotFormPanel");
      if (forgotPanel && !forgotPanel.hidden) {
        return doc.getElementById("forgotEmail");
      }
      var resetValidPanel = doc.getElementById("resetValidPanel");
      if (resetValidPanel && !resetValidPanel.hidden) {
        return null;
      }
      var resetInvalidPanel = doc.getElementById("resetInvalidPanel");
      if (resetInvalidPanel && !resetInvalidPanel.hidden) {
        return null;
      }
      var registerPanel = doc.getElementById("registerFormPanel");
      var isRegister = Boolean(registerPanel && !registerPanel.hidden);
      if (isRegister) {
        return doc.getElementById("registerEmail") || doc.getElementById("username");
      }
      return doc.getElementById("username") || doc.getElementById("registerEmail");
    }

    function recomputeInteractiveTargets(fromFrame) {
      var activeEmail = getActiveEmailInput();
      var emailRaw = activeEmail && typeof activeEmail.value === "string" ? activeEmail.value.trim() : "";
      var emailNonSpace = emailRaw.replace(/\s+/g, "").length;
      var emailValid = EMAIL_REGEX.test(emailRaw);

      // PRIVACY INVARIANT: Password NEVER leaks character count or drives flame/daylight progression!
      state.emailNonSpaceLen = emailNonSpace;

      var googlePreview = isGooglePreviewActive();
      var dayTargets = computeDaylightTargets(emailNonSpace, state.focusedField === "email", googlePreview);
      state.daylightTarget = dayTargets.daylightTarget;
      state.lifeResponseTarget = dayTargets.lifeResponseTarget;
      state.heroResponseActive = Boolean((state.theme === "light" || transition.targetTheme === "light") && googlePreview);

      var coarseBucket =
        emailNonSpace >= 10 ? 4 : emailNonSpace >= 8 ? 3 : emailNonSpace >= 5 ? 2 : emailNonSpace >= 2 ? 1 : 0;
      if (state.theme === "light" && coarseBucket > state.lastEmailCoarseBucket && !isReducedMotionActive()) {
        state.breezeImpulse = Math.max(state.breezeImpulse, 0.42 + coarseBucket * 0.07);
        if (state.ambientTime - state.lastEmailRippleTime >= 0.95) {
          state.lastEmailRippleTime = state.ambientTime;
          var emailOx = OIL_POOL.cx + lerp(-24, 24, nextRand());
          var emailOy = OIL_POOL.cy + lerp(-9, 8, nextRand());
          var emailStr = lerp(0.32, 0.46, coarseBucket / 4);
          spawnOilRippleCluster(emailOx, emailOy, "email", emailStr, 2);
        }
      }
      state.lastEmailCoarseBucket = coarseBucket;

      var interBright = computeEmailBrightness(emailNonSpace, state.focusedField === "email");
      if (interBright === 0 && (state.focusedField === "password" || state.focusedField === "displayName")) {
        interBright = 0.62;
      }
      state.interactionBrightness = interBright;

      if (state.theme === "dark" && interBright > 0 && state.ignitionElapsed < IGNITION_CONFIG.ignitionEndSec) {
        state.ignitionElapsed = Math.max(state.ignitionElapsed, IGNITION_CONFIG.emberHoldEndSec + 0.35);
        var ig = computeIgnitionState(state.ignitionElapsed, isReducedMotionActive());
        state.wickPhase = ig.wickPhase;
        state.flameBirth = Math.max(state.flameBirth, ig.flameBirth);
        state.ambientBrightness = Math.max(state.ambientBrightness, ig.ambientBrightness);
      }

      var formReveal = 0.0;
      if (emailValid) {
        formReveal = 0.85;
      } else if (emailNonSpace >= 10) {
        formReveal = 0.82;
      } else if (emailNonSpace >= 7) {
        formReveal = 0.64;
      } else if (emailNonSpace >= 4) {
        formReveal = 0.52;
      } else if (emailNonSpace >= 1) {
        formReveal = 0.42;
      } else if (state.wickPhase === "ember") {
        formReveal = 0.0;
      } else if (state.wickPhase === "ignition") {
        formReveal = lerp(0.0, 0.16, state.flameBirth);
      } else {
        formReveal = lerp(
          0.16,
          0.38,
          clamp(
            (state.ambientBrightness - IGNITION_CONFIG.s0Brightness) /
              (IGNITION_CONFIG.restingBrightness - IGNITION_CONFIG.s0Brightness),
            0,
            1
          )
        );
      }
      state.formRevealReadiness = formReveal;

      var baseBrightness = Math.max(state.ambientBrightness, state.interactionBrightness);
      state.effectiveTargetBrightness = googlePreview ? 1.0 : clamp(baseBrightness, 0, 1.0);
      state.revealReadiness = googlePreview ? 1.0 : formReveal;

      if (googlePreview || state.effectiveTargetBrightness >= 0.99) {
        state.stage = "S2";
      } else if (state.wickPhase === "ember" && interBright === 0) {
        state.stage = "PRE_IGNITION";
      } else if (state.wickPhase === "ignition" && interBright === 0) {
        state.stage = "S0";
      } else {
        state.stage = "S1";
      }

      syncDataAttributes();

      if (!fromFrame) {
        if (isReducedMotionActive()) {
          // Single non-flickering coherent update without starting a continuous rAF loop
          state.currentLight = state.effectiveTargetBrightness;
          state.laggedLight = state.currentLight;
          state.currentReveal = state.revealReadiness;
          state.daylightReveal = state.daylightTarget;
          renderWickEmberAndFlame(state.currentLight, state.flameBirth, state.ambientTime, { lightDelta: 0, swayBoost: 0, heightBoost: 0 });
          stepAndRenderBambooLeaves(0, state.ambientTime, true);
          applySceneLighting(state.laggedLight, state.currentReveal, state.flameBirth, state.mistTime);
        } else {
          ensureFrameScheduled();
        }
      }
    }

    function scheduleCoarseRecompute(immediate) {
      if (state.inputDebounceTimer !== null) {
        win.clearTimeout(state.inputDebounceTimer);
        state.inputDebounceTimer = null;
      }
      if (immediate) {
        recomputeInteractiveTargets(false);
        return;
      }
      state.inputDebounceTimer = win.setTimeout(function () {
        state.inputDebounceTimer = null;
        recomputeInteractiveTargets(false);
      }, 75);
    }

    function computeOutcomeModulation() {
      var lightDelta = 0;
      var swayBoost = 0;
      var heightBoost = 0;
      if (state.googleImpulseElapsed >= 0) {
        var gu = clamp(state.googleImpulseElapsed / 0.36, 0, 1);
        var env = Math.sin(gu * Math.PI);
        lightDelta += 0.09 * env;
        heightBoost += 0.05 * env;
      }
      return { lightDelta: lightDelta, swayBoost: swayBoost, heightBoost: heightBoost };
    }

    // =========================================================================
    // Dark Theme: Subtle Rising Ember Particles + Living Oil Flame
    // =========================================================================

    function updateEmberParticles(dt, lightLevel, flameBirth, wickX, wickY, weights) {
      var w = weights || getActiveRenderWeights();
      var darkAlive = w.flameScale > 0.002 || w.wickEmber > 0.002 || particles.length > 0;
      if (!darkAlive || isReducedMotionActive()) {
        particles.length = 0;
        return;
      }

      for (var i = particles.length - 1; i >= 0; i--) {
        var p = particles[i];
        p.age += dt;
        if (p.age >= p.life) {
          particles.splice(i, 1);
          continue;
        }
        p.y -= p.vy * dt;
        p.x += (p.vx + Math.sin(p.age * p.swayFreq + p.phase) * p.swayAmp) * dt;
      }

      if (w.emberSpawn <= 0.05) {
        return;
      }

      var effFlame = flameBirth * w.flameScale;
      var targetMax = 0;
      if (effFlame < 0.05) {
        targetMax = 1;
      } else if (lightLevel < 0.35) {
        targetMax = 2;
      } else if (lightLevel < 0.85) {
        targetMax = 5;
      } else {
        targetMax = FLAME_TUNING.maxEmberParticles;
      }
      targetMax = Math.max(1, Math.round(targetMax * w.emberSpawn));

      particleSpawnCooldown -= dt;
      if (particles.length < targetMax && particleSpawnCooldown <= 0) {
        var isEmberOnly = effFlame < 0.1;
        var palette = isEmberOnly
          ? [
              [255, 134, 62],
              [236, 88, 34]
            ]
          : [
              [255, 224, 148],
              [248, 174, 78],
              [236, 118, 46],
              [218, 76, 30]
            ];
        var rgb = palette[Math.floor(nextRand() * palette.length)];
        var spawnY = isEmberOnly ? wickY - 4 : wickY - lerp(36, 118, clamp(lightLevel, 0, 1)) * effFlame;
        particles.push({
          x: wickX + (nextRand() - 0.5) * (isEmberOnly ? 10 : 28),
          y: spawnY + (nextRand() - 0.5) * 14,
          vx: (nextRand() - 0.52) * 8,
          vy: lerp(24, 48, nextRand()),
          swayFreq: lerp(1.4, 2.9, nextRand()),
          swayAmp: lerp(6, 16, nextRand()),
          phase: nextRand() * Math.PI * 2,
          radius: lerp(1.6, 3.1, nextRand()),
          life: lerp(2.3, 4.2, nextRand()),
          age: 0,
          maxAlpha: lerp(0.54, 0.86, nextRand()),
          rgb: rgb
        });
        particleSpawnCooldown = isEmberOnly ? lerp(0.9, 1.5, nextRand()) : lerp(0.42, 0.85, nextRand());
      }
    }

    function renderEmberParticles(ambientT) {
      if (!ctx || particles.length === 0) return;
      ctx.save();
      for (var i = 0; i < particles.length; i++) {
        var p = particles[i];
        var u = clamp(p.age / p.life, 0, 1);
        var fadeIn = clamp(u / 0.16, 0, 1);
        var fadeOut = 1 - Math.pow(clamp((u - 0.22) / 0.78, 0, 1), 1.45);
        var twinkle = 0.82 + 0.18 * Math.sin(ambientT * 6.5 + p.phase);
        var alpha = p.maxAlpha * fadeIn * fadeOut * twinkle;
        if (alpha <= 0.01) continue;

        var r = p.rgb[0];
        var g = p.rgb[1];
        var b = p.rgb[2];
        var glowR = p.radius * 3.1;
        var grad = ctx.createRadialGradient(p.x, p.y, 0.3, p.x, p.y, glowR);
        grad.addColorStop(0.0, "rgba(255, 244, 214, " + (alpha * 0.95).toFixed(3) + ")");
        grad.addColorStop(0.32, "rgba(" + r + ", " + g + ", " + b + ", " + (alpha * 0.75).toFixed(3) + ")");
        grad.addColorStop(1.0, "rgba(" + r + ", " + g + ", " + b + ", 0)");

        ctx.fillStyle = grad;
        ctx.beginPath();
        ctx.arc(p.x, p.y, glowR, 0, Math.PI * 2);
        ctx.fill();
      }
      ctx.restore();
    }

    function renderWickEmberAndFlame(lightLevel, flameBirth, ambientT, outcomeMod, weights) {
      if (!ctx) return;
      var w = flameCanvas.width;
      var h = flameCanvas.height;
      ctx.clearRect(0, 0, w, h);

      var rw = weights || getActiveRenderWeights();
      var emberWeight = clamp(rw.wickEmber, 0, 1);
      var effFlameBirth = clamp(flameBirth * clamp(rw.flameScale, 0, 1), 0, 1);

      // CRITICAL LIGHT-THEME INVARIANT: Oil lamp is 100% EXTINGUISHED once settled in STABLE_LIGHT
      if (effFlameBirth <= 0.002 && emberWeight <= 0.002 && particles.length === 0) {
        state.lastFlameHeight = 0;
        state.lastEmberGlow = 0;
        state.lastTipOffsetX = 0;
        return;
      }

      var wickX = w * 0.5;
      var wickY = h * 0.858;
      var reduced = isReducedMotionActive();
      var t = ambientT * FLAME_TUNING.flameFlickerSpeed;

      // A. Living Breathing Red Wick Ember (independently weighted for dying & awakening phases)
      var emberBreath = reduced ? 0.65 : 0.74 + 0.26 * (Math.sin(t * 2.15) * 0.65 + Math.cos(t * 3.8 + 0.9) * 0.35);
      var emberPresence = clamp(1 - effFlameBirth * 0.78, 0.22, 1.0);
      var emberStrength = emberBreath * emberPresence * emberWeight;
      state.lastEmberGlow = emberStrength;

      if (emberStrength > 0.005) {
        var emberHaloR = lerp(18, 30, emberBreath) * (effFlameBirth < 0.05 ? 1.1 : 0.75);
        var emberAura = ctx.createRadialGradient(wickX, wickY - 1, 1, wickX, wickY - 1, emberHaloR);
        emberAura.addColorStop(0.0, "rgba(255, 146, 62, " + (0.56 * emberStrength).toFixed(3) + ")");
        emberAura.addColorStop(0.38, "rgba(218, 66, 22, " + (0.34 * emberStrength).toFixed(3) + ")");
        emberAura.addColorStop(0.75, "rgba(142, 30, 10, " + (0.12 * emberStrength).toFixed(3) + ")");
        emberAura.addColorStop(1.0, "rgba(120, 24, 8, 0)");
        ctx.fillStyle = emberAura;
        ctx.beginPath();
        ctx.arc(wickX, wickY - 1, emberHaloR, 0, Math.PI * 2);
        ctx.fill();

        if (effFlameBirth < 0.65) {
          var coalAlpha = clamp(1 - effFlameBirth * 1.4, 0, 1) * emberBreath * emberWeight;
          var coalGrad = ctx.createRadialGradient(wickX, wickY - 1, 0.5, wickX, wickY - 1, 7.5);
          coalGrad.addColorStop(0.0, "rgba(255, 222, 148, " + (0.95 * coalAlpha).toFixed(3) + ")");
          coalGrad.addColorStop(0.35, "rgba(255, 112, 38, " + (0.92 * coalAlpha).toFixed(3) + ")");
          coalGrad.addColorStop(0.72, "rgba(186, 40, 14, " + (0.68 * coalAlpha).toFixed(3) + ")");
          coalGrad.addColorStop(1.0, "rgba(140, 22, 8, 0)");
          ctx.fillStyle = coalGrad;
          ctx.beginPath();
          ctx.ellipse(wickX, wickY - 1, 7.2, 5.2, -0.18, 0, Math.PI * 2);
          ctx.fill();
        }
      }

      if (effFlameBirth <= 0.005) {
        state.lastTipOffsetX = 0;
        state.lastFlameHeight = 0;
        renderEmberParticles(ambientT);
        return;
      }

      // B. Organic Living Oil Flame (diminishes flicker amplitude naturally as flameScale drops)
      var flickerDamp = lerp(0.32, 1.0, Math.pow(effFlameBirth, 0.6));
      var amp = FLAME_TUNING.flameMotionAmplitude * flickerDamp;
      var tipMult = FLAME_TUNING.flameTipDrift * flickerDamp;

      var swayPrimary = 0;
      var swayTip = 0;
      var breathH = 0;
      var breathW = 0;
      var corePulse = 0;
      var asymFactor = 0.06;

      if (!reduced) {
        var slowDraft = Math.sin(t * 0.53) * 0.52 + Math.cos(t * 0.91 + 1.15) * 0.48;
        swayPrimary =
          (Math.sin(t * 1.73) * 0.46 +
            Math.sin(t * 2.87 + 0.9) * 0.34 +
            Math.cos(t * 4.31 + 2.1) * 0.20 +
            slowDraft * 0.44) *
            amp +
          outcomeMod.swayBoost * 3.4 * flickerDamp;

        swayTip =
          swayPrimary * (1.28 * (tipMult / (amp || 1))) +
          (Math.sin(t * 5.71 + 0.45) * 0.34 + Math.cos(t * 7.19 + 1.65) * 0.19) * tipMult;

        breathH =
          (Math.sin(t * 2.11 + 0.3) * FLAME_TUNING.flameHeightVariance +
            Math.sin(t * 3.53 + 1.85) * (FLAME_TUNING.flameHeightVariance * 0.62) +
            Math.cos(t * 5.29 + 0.6) * (FLAME_TUNING.flameHeightVariance * 0.30)) *
          flickerDamp;

        breathW =
          -breathH * 0.44 +
          (Math.cos(t * 2.69 + 1.2) * FLAME_TUNING.flameWidthVariance +
            Math.sin(t * 4.17 + 0.4) * (FLAME_TUNING.flameWidthVariance * 0.45)) *
            flickerDamp;

        corePulse = (Math.sin(t * 3.17 + 0.7) * 0.048 + Math.cos(t * 5.47) * 0.028) * flickerDamp;
        asymFactor = Math.sin(t * 2.41 + 0.5) * 0.72 * amp + swayPrimary * 0.24;
      }

      var effectiveLight = clamp(lightLevel + outcomeMod.lightDelta, 0, 1.2);
      var L = clamp(effectiveLight, 0, 1);

      var targetHeight = lerp(66, 172, L) * (1 + breathH + outcomeMod.heightBoost);
      var targetWidth = lerp(22, 52, L) * (1 + breathW);
      var baseHeight = targetHeight * effFlameBirth;
      var baseWidth = targetWidth * Math.pow(effFlameBirth, 0.78);
      var tipX = wickX + swayTip * lerp(4.6, 8.8, L) * effFlameBirth;
      var tipY = wickY - baseHeight;

      state.lastTipOffsetX = tipX - wickX;
      state.lastFlameHeight = baseHeight;

      var haloRadius = lerp(56, 186, L) * effFlameBirth * (1 + corePulse * 0.24);
      var haloCenterY = wickY - baseHeight * 0.44;
      var haloGrad = ctx.createRadialGradient(
        wickX + swayPrimary * 2.4 * effFlameBirth,
        haloCenterY,
        2,
        wickX + swayPrimary * 2.4 * effFlameBirth,
        haloCenterY,
        Math.max(8, haloRadius)
      );
      var haloAlpha = clamp(lerp(0.28, 0.72, L) * effFlameBirth * (1 + corePulse * 0.16), 0, 0.78);
      haloGrad.addColorStop(0.0, "rgba(255, 232, 160, " + haloAlpha.toFixed(3) + ")");
      haloGrad.addColorStop(0.35, "rgba(244, 164, 66, " + (haloAlpha * 0.48).toFixed(3) + ")");
      haloGrad.addColorStop(0.7, "rgba(192, 102, 32, " + (haloAlpha * 0.15).toFixed(3) + ")");
      haloGrad.addColorStop(1.0, "rgba(186, 98, 30, 0)");
      ctx.fillStyle = haloGrad;
      ctx.beginPath();
      ctx.arc(wickX + swayPrimary * 2.4 * effFlameBirth, haloCenterY, Math.max(8, haloRadius), 0, Math.PI * 2);
      ctx.fill();

      function traceFlamePath(hScale, wScale, leanScale, bellyBias, asym, midLag) {
        var fh = baseHeight * hScale;
        var fw = baseWidth * wScale;
        var tx = wickX + (tipX - wickX) * leanScale;
        var ty = wickY - fh;
        var midSway = swayPrimary * lerp(2.5, 5.8, L) * leanScale * midLag * effFlameBirth;

        var leftW = fw * clamp(0.52 + asym * 0.075, 0.38, 0.68);
        var rightW = fw * clamp(0.52 - asym * 0.075, 0.38, 0.68);

        ctx.beginPath();
        ctx.moveTo(wickX, wickY + 2);
        ctx.bezierCurveTo(
          wickX + rightW * 0.94,
          wickY - fh * (0.14 + bellyBias * 0.045),
          wickX + rightW * 0.70 + midSway * 0.9,
          wickY - fh * 0.56,
          tx,
          ty
        );
        ctx.bezierCurveTo(
          wickX - leftW * 0.70 + midSway * 0.9,
          wickY - fh * 0.56,
          wickX - leftW * 0.94,
          wickY - fh * (0.14 - bellyBias * 0.045),
          wickX,
          wickY + 2
        );
        ctx.closePath();
      }

      ctx.save();
      ctx.globalAlpha = clamp(effFlameBirth * 1.25, 0, 1);
      ctx.shadowColor = "rgba(250, 170, 62, " + lerp(0.45, 0.84, L).toFixed(3) + ")";
      ctx.shadowBlur = lerp(10, 26, L);
      traceFlamePath(1.04, 1.08, 1.05, 0.28, asymFactor, 1.08);
      var outerGrad = ctx.createLinearGradient(wickX, wickY, tipX, tipY);
      outerGrad.addColorStop(0.0, "rgba(224, 128, 36, 0.78)");
      outerGrad.addColorStop(0.28, "rgba(248, 174, 70, 0.93)");
      outerGrad.addColorStop(0.68, "rgba(254, 214, 114, 0.84)");
      outerGrad.addColorStop(0.92, "rgba(238, 144, 48, 0.38)");
      outerGrad.addColorStop(1.0, "rgba(218, 110, 28, 0.02)");
      ctx.fillStyle = outerGrad;
      ctx.fill();
      ctx.restore();

      ctx.save();
      ctx.globalAlpha = clamp(effFlameBirth * 1.2, 0, 1);
      ctx.shadowColor = "rgba(255, 228, 148, 0.58)";
      ctx.shadowBlur = lerp(5, 11, L);
      traceFlamePath(0.92, 0.80, 0.95, -0.14, asymFactor * 0.58, 0.96);
      var midGrad = ctx.createLinearGradient(wickX, wickY, tipX, wickY - baseHeight * 0.92);
      midGrad.addColorStop(0.0, "rgba(250, 188, 86, 0.9)");
      midGrad.addColorStop(0.32, "rgba(255, 236, 168, 0.99)");
      midGrad.addColorStop(0.75, "rgba(255, 220, 132, 0.88)");
      midGrad.addColorStop(1.0, "rgba(246, 160, 60, 0.08)");
      ctx.fillStyle = midGrad;
      ctx.fill();
      ctx.restore();

      var coreHScale = 0.60 * (1 + corePulse * 0.65);
      var coreWScale = 0.49 * (1 - corePulse * 0.35);
      ctx.save();
      ctx.globalAlpha = clamp(effFlameBirth * 1.15, 0, 1);
      ctx.shadowColor = "rgba(255, 252, 236, " + clamp(0.72 * FLAME_TUNING.flameCoreIntensity, 0, 0.92).toFixed(2) + ")";
      ctx.shadowBlur = lerp(4, 8, L);
      traceFlamePath(coreHScale, coreWScale, 0.56, 0.08, asymFactor * 0.32, 0.82);
      var coreGrad = ctx.createLinearGradient(wickX, wickY, wickX, wickY - baseHeight * coreHScale);
      coreGrad.addColorStop(0.0, "rgba(255, 242, 198, 0.9)");
      coreGrad.addColorStop(0.35, "rgba(255, 255, 248, 1.0)");
      coreGrad.addColorStop(0.80, "rgba(255, 250, 224, 0.94)");
      coreGrad.addColorStop(1.0, "rgba(255, 232, 166, 0.12)");
      ctx.fillStyle = coreGrad;
      ctx.fill();
      ctx.restore();

      ctx.save();
      ctx.globalAlpha = clamp(effFlameBirth, 0, 1);
      var collarGrad = ctx.createRadialGradient(wickX, wickY + 1, 1, wickX, wickY + 1, lerp(9.5, 14, L));
      collarGrad.addColorStop(0.0, "rgba(38, 56, 88, 0.74)");
      collarGrad.addColorStop(0.6, "rgba(47, 65, 98, 0.36)");
      collarGrad.addColorStop(1.0, "rgba(47, 65, 98, 0)");
      ctx.fillStyle = collarGrad;
      ctx.beginPath();
      ctx.ellipse(wickX, wickY + 1, lerp(9.5, 14, L), lerp(5.5, 7.5, L), 0, 0, Math.PI * 2);
      ctx.fill();
      ctx.restore();

      renderEmberParticles(ambientT);
    }

    // =========================================================================
    // Light Theme: Bamboo Leaves, Purposeful Oil Landing & Viscous Oil Ripples
    // =========================================================================

    function spawnOilRippleCluster(ox, oy, kind, strength, ringCount) {
      var allowDuringTransition = transition.mode === TRANSITION_STATES.TRANSITION_DARK_TO_LIGHT;
      if ((state.theme !== "light" && !allowDuringTransition) || isReducedMotionActive()) return;
      var safeOx = clamp(ox, OIL_POOL.cx - OIL_POOL.rx * 0.62, OIL_POOL.cx + OIL_POOL.rx * 0.62);
      var safeOy = clamp(oy, OIL_POOL.cy - OIL_POOL.ry * 0.54, OIL_POOL.cy + OIL_POOL.ry * 0.54);
      var count = clamp(ringCount || 3, 1, 3);
      var rippleKind = kind || "leaf";
      var rippleStr = typeof strength === "number" ? strength : 0.54;
      var baseDelay = rippleKind === "hero" || rippleKind === "transition" ? 0.30 : rippleKind === "email" ? 0.34 : 0.38;
      var baseDur = rippleKind === "hero" || rippleKind === "transition" ? 3.35 : rippleKind === "email" ? 2.75 : 3.15;
      var baseRMax = rippleKind === "hero" ? 124 : rippleKind === "transition" ? 114 : rippleKind === "email" ? 88 : 108;

      for (var i = 0; i < count; i++) {
        if (oilRipples.length >= 9) {
          oilRipples.shift();
        }
        var ringDecay = 1 - i * 0.19;
        oilRipples.push({
          ox: safeOx,
          oy: safeOy,
          age: 0,
          delay: i * baseDelay,
          duration: baseDur + i * 0.26,
          rStart: 7 + i * 4.0,
          rMax: baseRMax * (1 - i * 0.12),
          strength: clamp(rippleStr * ringDecay, 0.16, 0.80),
          kind: rippleKind
        });
      }

      state.totalRipplesSpawned += count;
      if (rippleKind === "email") state.emailRipplesSpawned += count;
      if (rippleKind === "hero") state.heroRipplesSpawned += count;
      state.lastRippleStrength = Number(rippleStr.toFixed(3));
      state.lastRippleKind = rippleKind;
    }

    function launchOilFallingLeaf(sourceKind) {
      var isTransitionCue = sourceKind === "transition";
      if (!isTransitionCue && (state.theme !== "light" || isTransitionPlaying())) {
        return false;
      }
      if (isReducedMotionActive()) return false;
      var isHero = sourceKind === "hero";
      var stacked = isStackedViewport();

      var targetOx = isTransitionCue
        ? OIL_POOL.cx + 10
        : isHero
          ? OIL_POOL.cx + lerp(-12, 22, nextRand())
          : OIL_POOL.cx + lerp(-24, 28, nextRand());
      var targetOy = isTransitionCue ? OIL_POOL.cy + 1 : OIL_POOL.cy + lerp(-9, 8, nextRand());
      var landStage = oilToStageCoords(targetOx, targetOy, stacked);

      oilLeaf.phase = "falling";
      oilLeaf.elapsed = 0;
      oilLeaf.sourceKind = sourceKind || "ambient";
      oilLeaf.fallDuration = isTransitionCue
        ? TRANSITION_CONFIG.leadLeafFallDurationSec
        : isHero
          ? 1.05
          : lerp(2.65, 3.15, nextRand());
      oilLeaf.targetOx = targetOx;
      oilLeaf.targetOy = targetOy;
      oilLeaf.ox = targetOx;
      oilLeaf.oy = targetOy;
      oilLeaf.startStageX = landStage.x + (isTransitionCue ? (stacked ? 158 : 192) : isHero ? lerp(115, 165, nextRand()) : lerp(175, 250, nextRand()));
      oilLeaf.startStageY = isTransitionCue ? (stacked ? 102 : 120) : stacked ? lerp(95, 145, nextRand()) : lerp(110, 175, nextRand());
      oilLeaf.stageX = oilLeaf.startStageX;
      oilLeaf.stageY = oilLeaf.startStageY;
      oilLeaf.rot = isTransitionCue ? 0.52 : lerp(0.32, 0.64, nextRand());
      oilLeaf.floatRot = isTransitionCue ? -0.14 : lerp(-0.22, -0.06, nextRand());
      oilLeaf.driftVx = isTransitionCue ? -5.0 : -lerp(4.4, 6.8, nextRand());
      oilLeaf.driftVy = isTransitionCue ? 1.35 : lerp(0.9, 2.0, nextRand());
      oilLeaf.len = isTransitionCue ? 36 : isHero ? 36 : lerp(32, 38, nextRand());
      oilLeaf.wid = oilLeaf.len * 0.228;
      oilLeaf.color = BAMBOO_PALETTE[isTransitionCue || isHero ? 0 : Math.floor(nextRand() * BAMBOO_PALETTE.length)];
      oilLeaf.alpha = 0.0;
      oilLeaf.nudgeElapsed = -1;
      return true;
    }

    function triggerGoogleHeroResponse() {
      if (state.theme !== "light" || isReducedMotionActive()) return;
      state.breezeImpulse = Math.max(state.breezeImpulse, 0.68);
      var sinceLastHero = state.ambientTime - state.lastHeroLeafTime;
      if (sinceLastHero < 1.35) return;
      state.lastHeroLeafTime = state.ambientTime;

      spawnOilRippleCluster(OIL_POOL.cx + 6, OIL_POOL.cy, "hero", 0.36, 1);

      if (oilLeaf.phase === "waiting" || oilLeaf.phase === "fading") {
        launchOilFallingLeaf("hero");
      } else if (oilLeaf.phase === "floating") {
        oilLeaf.elapsed = Math.min(oilLeaf.elapsed, oilLeaf.floatDuration * 0.45);
        oilLeaf.nudgeElapsed = 0;
        spawnOilRippleCluster(oilLeaf.ox, oilLeaf.oy, "hero", 0.68, 3);
      } else if (oilLeaf.phase === "falling") {
        oilLeaf.sourceKind = "hero";
        oilLeaf.fallDuration = Math.min(oilLeaf.fallDuration, Math.max(oilLeaf.elapsed + 0.72, 1.15));
      }
    }

    function resetLightMotionState() {
      oilRipples.length = 0;
      oilLeaf.phase = "waiting";
      oilLeaf.elapsed = 0;
      oilLeaf.waitTarget = 1.65;
      oilLeaf.alpha = 0;
      oilLeaf.nudgeElapsed = -1;
      state.lifeResponseTarget = 0;
      state.lifeResponse = 0;
      state.heroResponseActive = false;
      state.lastEmailRippleTime = -10;
      state.lastHeroLeafTime = -10;
      if (oilRippleCtx) {
        oilRippleCtx.clearRect(0, 0, lampOilRippleCanvas.width, lampOilRippleCanvas.height);
      }
    }

    function respawnBambooLeaf(leaf) {
      var fromTop = nextRand() < 0.62;
      if (fromTop) {
        leaf.x = lerp(240, 880, nextRand());
        leaf.y = lerp(45, 110, nextRand());
      } else {
        leaf.x = lerp(825, 895, nextRand());
        leaf.y = lerp(110, 440, nextRand());
      }
      leaf.vx = -lerp(11.5, 16.0, nextRand());
      leaf.vy = lerp(8.0, 11.4, nextRand());
      leaf.len = lerp(26, 41, nextRand());
      leaf.wid = leaf.len * lerp(0.20, 0.24, nextRand());
      leaf.rot = lerp(-0.9, 1.1, nextRand());
      leaf.rotSpd = (nextRand() < 0.5 ? -1 : 1) * lerp(0.12, 0.21, nextRand());
      leaf.phase = nextRand() * Math.PI * 2;
      leaf.flipPhase = nextRand() * Math.PI * 2;
      leaf.alpha = lerp(0.32, 0.52, nextRand());
    }

    function drawPainterlyBambooLeaf(g, x, y, len, wid, rot, scaleY, color, alpha, withOilReflection) {
      var r = color[0];
      var gCol = color[1];
      var b = color[2];
      g.save();
      g.translate(x, y);
      g.rotate(rot);

      if (withOilReflection) {
        g.save();
        g.translate(1.8, 3.6);
        g.scale(1.03, scaleY * 0.92);
        g.fillStyle = "rgba(52, 46, 30, " + (alpha * 0.24).toFixed(3) + ")";
        g.beginPath();
        g.moveTo(-len * 0.52, 0.4);
        g.bezierCurveTo(-len * 0.18, -wid * 0.92, len * 0.22, -wid * 0.62, len * 0.54, -0.8);
        g.bezierCurveTo(len * 0.20, wid * 0.48, -len * 0.20, wid * 0.72, -len * 0.52, 0.4);
        g.closePath();
        g.fill();
        g.restore();
      }

      g.scale(1, scaleY);

      var grad = g.createLinearGradient(-len * 0.5, 0, len * 0.5, 0);
      grad.addColorStop(0.0, "rgba(" + (r - 12) + ", " + (gCol - 10) + ", " + (b - 8) + ", " + (alpha * 0.90).toFixed(3) + ")");
      grad.addColorStop(0.45, "rgba(" + r + ", " + gCol + ", " + b + ", " + alpha.toFixed(3) + ")");
      grad.addColorStop(1.0, "rgba(" + (r + 16) + ", " + (gCol + 16) + ", " + (b + 10) + ", " + (alpha * 0.78).toFixed(3) + ")");

      g.fillStyle = grad;
      g.beginPath();
      g.moveTo(-len * 0.52, 0.4);
      g.bezierCurveTo(-len * 0.18, -wid * 0.92, len * 0.22, -wid * 0.62, len * 0.54, -0.8);
      g.bezierCurveTo(len * 0.20, wid * 0.48, -len * 0.20, wid * 0.72, -len * 0.52, 0.4);
      g.closePath();
      g.fill();

      g.strokeStyle =
        "rgba(" +
        Math.min(255, r + 34) +
        ", " +
        Math.min(255, gCol + 34) +
        ", " +
        Math.min(255, b + 24) +
        ", " +
        (alpha * 0.48).toFixed(3) +
        ")";
      g.lineWidth = withOilReflection ? 1.05 : 0.85;
      g.beginPath();
      g.moveTo(-len * 0.44, 0.2);
      g.quadraticCurveTo(0, -wid * 0.12, len * 0.44, -0.5);
      g.stroke();

      if (withOilReflection) {
        g.strokeStyle = "rgba(255, 250, 232, " + (alpha * 0.38).toFixed(3) + ")";
        g.lineWidth = 0.8;
        g.beginPath();
        g.moveTo(-len * 0.42, -wid * 0.35);
        g.quadraticCurveTo(0, -wid * 0.78, len * 0.44, -wid * 0.25);
        g.stroke();
      }

      g.restore();
    }

    function stepOilLeafAndRipples(dt, ambientT, stacked) {
      for (var i = oilRipples.length - 1; i >= 0; i--) {
        var rp = oilRipples[i];
        if (dt > 0) {
          rp.age += dt;
        }
        if (rp.age >= rp.delay + rp.duration) {
          oilRipples.splice(i, 1);
        }
      }

      if (dt <= 0) return;
      oilLeaf.elapsed += dt;

      if (oilLeaf.phase === "waiting") {
        // Suppress automatic ambient leaf launches while transitioning (D->L launches its choreographed cue leaf explicitly;
        // L->D calms the bamboo wind cleanly).
        if (!isTransitionPlaying() && oilLeaf.elapsed >= oilLeaf.waitTarget) {
          launchOilFallingLeaf("ambient");
        }
        return;
      }

      if (oilLeaf.phase === "falling") {
        var u = clamp(oilLeaf.elapsed / oilLeaf.fallDuration, 0, 1);
        var easeY = 1 - Math.pow(1 - u, 2.05);
        var easeX = easeInOutSine(u);
        var landStage = oilToStageCoords(oilLeaf.targetOx, oilLeaf.targetOy, stacked);
        var lateralWave = Math.sin(u * Math.PI * 2.1) * (1 - u) * (oilLeaf.sourceKind === "hero" ? 26 : oilLeaf.sourceKind === "transition" ? 30 : 42);
        oilLeaf.stageX = lerp(oilLeaf.startStageX, landStage.x, easeX) + lateralWave;
        oilLeaf.stageY = lerp(oilLeaf.startStageY, landStage.y, easeY);
        var airSwayRot = Math.cos(u * Math.PI * 2.1) * (1 - u) * 0.32;
        oilLeaf.rot = lerp(0.45, oilLeaf.floatRot, Math.pow(u, 1.35)) + airSwayRot;
        oilLeaf.alpha = clamp(u / 0.16, 0, 1) * 0.76;

        if (u >= 1.0) {
          oilLeaf.phase = "touching";
          oilLeaf.elapsed = 0;
          oilLeaf.ox = oilLeaf.targetOx;
          oilLeaf.oy = oilLeaf.targetOy;
          oilLeaf.alpha = 0.78;
          state.oilLeafTouchCount += 1;
          var isHero = oilLeaf.sourceKind === "hero" || isGooglePreviewActive();
          var isTransitionLeaf = oilLeaf.sourceKind === "transition";
          var touchKind = isHero ? "hero" : isTransitionLeaf ? "transition" : "leaf";
          var touchStrength = isHero ? 0.72 : isTransitionLeaf ? 0.62 : lerp(0.50, 0.58, state.lifeResponse);
          if (transition.mode !== TRANSITION_STATES.TRANSITION_LIGHT_TO_DARK) {
            spawnOilRippleCluster(oilLeaf.ox, oilLeaf.oy, touchKind, touchStrength, 3);
          }
        }
        return;
      }

      if (oilLeaf.phase === "touching") {
        var uT = clamp(oilLeaf.elapsed / oilLeaf.touchDuration, 0, 1);
        oilLeaf.rot = lerp(oilLeaf.rot, oilLeaf.floatRot, 0.25);
        oilLeaf.alpha = 0.78;
        if (uT >= 1.0) {
          oilLeaf.phase = "floating";
          oilLeaf.elapsed = 0;
        }
        return;
      }

      if (oilLeaf.phase === "floating") {
        var uF = clamp(oilLeaf.elapsed / oilLeaf.floatDuration, 0, 1);
        var lifeBoost = 1.0 + state.lifeResponse * 0.28 + (oilLeaf.nudgeElapsed >= 0 ? 0.45 : 0);
        if (oilLeaf.nudgeElapsed >= 0) {
          oilLeaf.nudgeElapsed += dt;
          if (oilLeaf.nudgeElapsed > 1.1) oilLeaf.nudgeElapsed = -1;
        }
        var nextOx = oilLeaf.ox + (oilLeaf.driftVx * lifeBoost + Math.sin(ambientT * 1.15) * 1.1) * dt;
        var nextOy = oilLeaf.oy + (oilLeaf.driftVy * lifeBoost + Math.cos(ambientT * 0.92) * 0.45) * dt;
        var normD = Math.hypot((nextOx - OIL_POOL.cx) / (OIL_POOL.rx * 0.66), (nextOy - OIL_POOL.cy) / (OIL_POOL.ry * 0.56));
        if (normD < 1.0 && nextOx < OIL_POOL.cx + 76) {
          oilLeaf.ox = nextOx;
          oilLeaf.oy = nextOy;
        }
        oilLeaf.floatRot += Math.sin(ambientT * 0.85) * 0.03 * dt;
        oilLeaf.alpha = 0.76;

        if (uF >= 1.0) {
          oilLeaf.phase = "fading";
          oilLeaf.elapsed = 0;
        }
        return;
      }

      if (oilLeaf.phase === "fading") {
        var uFade = clamp(oilLeaf.elapsed / oilLeaf.fadeDuration, 0, 1);
        oilLeaf.ox += oilLeaf.driftVx * 0.45 * dt;
        oilLeaf.oy += oilLeaf.driftVy * 0.35 * dt;
        oilLeaf.alpha = 0.76 * (1 - easeInOutSine(uFade));
        if (uFade >= 1.0) {
          oilLeaf.phase = "waiting";
          oilLeaf.elapsed = 0;
          oilLeaf.waitTarget = lerp(8.2, 11.2, nextRand());
          oilLeaf.alpha = 0;
        }
      }
    }

    function renderOilSurfaceCanvas(ambientT, reduced, weights) {
      if (!oilRippleCtx) return;
      var w = lampOilRippleCanvas.width;
      var h = lampOilRippleCanvas.height;
      oilRippleCtx.clearRect(0, 0, w, h);

      var rw = weights || getActiveRenderWeights();
      var oilW = clamp(rw.oilSurface, 0, 1);
      if (oilW <= 0.002 || reduced) {
        return;
      }

      var dRev = clamp(state.daylightReveal, 0, 1);
      var hasRipples = oilRipples.length > 0;
      var showApproachShadow = oilLeaf.phase === "falling" && oilLeaf.elapsed / oilLeaf.fallDuration > 0.72;
      var showOilLeaf =
        oilLeaf.phase === "touching" || oilLeaf.phase === "floating" || (oilLeaf.phase === "fading" && oilLeaf.alpha > 0.015);

      if (!hasRipples && !showApproachShadow && !showOilLeaf && dRev < 0.04) {
        return;
      }

      oilRippleCtx.save();
      oilRippleCtx.globalAlpha = oilW;
      oilRippleCtx.beginPath();
      oilRippleCtx.ellipse(OIL_POOL.cx, OIL_POOL.cy, OIL_POOL.rx, OIL_POOL.ry, 0, 0, Math.PI * 2);
      oilRippleCtx.clip();

      if (dRev > 0.02 || hasRipples) {
        var sheenAlpha = clamp(0.02 + dRev * 0.08 + (hasRipples ? 0.03 : 0), 0, 0.13);
        var skyGrad = oilRippleCtx.createRadialGradient(
          OIL_POOL.cx - 28,
          OIL_POOL.cy - 10,
          8,
          OIL_POOL.cx,
          OIL_POOL.cy,
          OIL_POOL.rx * 0.92
        );
        skyGrad.addColorStop(0.0, "rgba(255, 251, 236, " + sheenAlpha.toFixed(3) + ")");
        skyGrad.addColorStop(0.55, "rgba(232, 224, 194, " + (sheenAlpha * 0.45).toFixed(3) + ")");
        skyGrad.addColorStop(1.0, "rgba(210, 200, 170, 0)");
        oilRippleCtx.fillStyle = skyGrad;
        oilRippleCtx.fillRect(0, 0, w, h);
      }

      for (var i = 0; i < oilRipples.length; i++) {
        var rp = oilRipples[i];
        var localAge = rp.age - rp.delay;
        if (localAge <= 0) continue;
        var u = clamp(localAge / rp.duration, 0, 1);
        var easeSpread = 1 - Math.pow(1 - u, 2.35);
        var rx = lerp(rp.rStart, rp.rMax, easeSpread);
        var ry = rx * OIL_POOL.aspect;

        var fadeIn = clamp(u / 0.12, 0, 1);
        var fadeOut = Math.pow(1 - u, 1.55);
        var rimDist = Math.hypot((rp.ox - OIL_POOL.cx) / OIL_POOL.rx, (rp.oy - OIL_POOL.cy) / OIL_POOL.ry);
        var wallDamp = clamp(1.18 - rimDist * 0.45, 0.55, 1.0);
        var alpha = rp.strength * fadeIn * fadeOut * wallDamp;
        if (alpha < 0.008) continue;

        oilRippleCtx.strokeStyle = "rgba(218, 206, 168, " + (alpha * 0.34).toFixed(3) + ")";
        oilRippleCtx.lineWidth = lerp(3.6, 1.5, u);
        oilRippleCtx.beginPath();
        oilRippleCtx.ellipse(rp.ox, rp.oy, rx, ry, 0, 0, Math.PI * 2);
        oilRippleCtx.stroke();

        oilRippleCtx.strokeStyle = "rgba(64, 54, 34, " + (alpha * 0.56).toFixed(3) + ")";
        oilRippleCtx.lineWidth = lerp(1.95, 0.85, u);
        oilRippleCtx.beginPath();
        oilRippleCtx.ellipse(rp.ox - 0.8, rp.oy - 0.5, Math.max(2, rx - 1.1), Math.max(1, ry - 0.4), 0, 0, Math.PI * 2);
        oilRippleCtx.stroke();

        oilRippleCtx.strokeStyle = "rgba(255, 252, 238, " + (alpha * 0.90).toFixed(3) + ")";
        oilRippleCtx.lineWidth = lerp(1.65, 0.7, u);
        oilRippleCtx.beginPath();
        oilRippleCtx.ellipse(rp.ox + 0.7, rp.oy + 0.45, rx + 0.7, ry + 0.25, 0, 0, Math.PI * 2);
        oilRippleCtx.stroke();
      }

      if (showApproachShadow) {
        var uS = clamp(oilLeaf.elapsed / oilLeaf.fallDuration, 0, 1);
        var near = clamp((uS - 0.72) / 0.28, 0, 1);
        oilRippleCtx.save();
        oilRippleCtx.translate(oilLeaf.targetOx, oilLeaf.targetOy + 2);
        oilRippleCtx.rotate(oilLeaf.floatRot);
        oilRippleCtx.fillStyle = "rgba(54, 48, 32, " + (near * 0.16).toFixed(3) + ")";
        oilRippleCtx.beginPath();
        oilRippleCtx.ellipse(0, 0, lerp(28, 18, near), lerp(8, 4.8, near), 0, 0, Math.PI * 2);
        oilRippleCtx.fill();
        oilRippleCtx.restore();
      }

      if (showOilLeaf) {
        var bobY = Math.sin(ambientT * 2.1) * (0.45 + state.lifeResponse * 0.35);
        var bowlLeafLen = oilLeaf.len * 1.56;
        var bowlLeafWid = oilLeaf.wid * 1.56;
        drawPainterlyBambooLeaf(
          oilRippleCtx,
          oilLeaf.ox,
          oilLeaf.oy + bobY,
          bowlLeafLen,
          bowlLeafWid,
          oilLeaf.floatRot,
          0.46,
          oilLeaf.color,
          oilLeaf.alpha,
          true
        );
      }

      oilRippleCtx.restore();
    }

    // Deterministic 48-mote multi-depth suspended airborne dust field (26-36 visibly lit inside sunbeams at any moment)
    // Depth tiers: 0 = far crisp micro-specks (~0.6-1.0 CSS px), 1 = mid sunlit motes (~1.0-1.4 CSS px), 2 = near soft bokeh
    var dustMotes = (function () {
      var list = [];
      var dSeed = 48271;
      function dRand() {
        dSeed = (dSeed * 1664525 + 1013904223) >>> 0;
        return dSeed / 4294967296;
      }
      var shafts = getMorningSunShafts(false);
      var total = 48;
      for (var i = 0; i < total; i++) {
        // Place motes organically along and near the 3 morning sunlight shafts so they drift into and out of beams
        var sh = shafts[i % shafts.length];
        var along = lerp(0.15, 0.84, dRand());
        var dx = sh.x1 - sh.x0;
        var dy = sh.y1 - sh.y0;
        var len = Math.hypot(dx, dy) || 1;
        var nx = -dy / len;
        var ny = dx / len;
        var halfW = lerp(sh.w0, sh.w1, along) * 0.48;
        var spread = (dRand() - 0.5) * 2 * halfW;

        var tier = i < 20 ? 0 : i < 38 ? 1 : 2;
        var depth = tier === 0 ? lerp(0.45, 0.72, dRand()) : tier === 1 ? lerp(0.75, 1.05, dRand()) : lerp(1.12, 1.38, dRand());
        var radius = tier === 0 ? lerp(0.85, 1.25, dRand()) : tier === 1 ? lerp(1.30, 1.90, dRand()) : lerp(2.4, 3.5, dRand());

        list.push({
          bx: clamp(sh.x0 + dx * along + nx * spread, 95, 795),
          by: clamp(sh.y0 + dy * along + ny * spread, 130, 710),
          tier: tier,
          depth: depth,
          radius: radius,
          // Independent slow irrational frequencies for organic air-current suspension
          fx1: lerp(0.11, 0.24, dRand()),
          fx2: lerp(0.06, 0.14, dRand()),
          fy1: lerp(0.09, 0.21, dRand()),
          fy2: lerp(0.05, 0.12, dRand()),
          ax: lerp(14, 32, dRand()) * depth,
          ay: lerp(9, 22, dRand()) * depth,
          px: dRand() * Math.PI * 2,
          py: dRand() * Math.PI * 2,
          twinkleFreq: lerp(0.45, 1.15, dRand()),
          twinklePhase: dRand() * Math.PI * 2,
          baseAlpha: tier === 0 ? lerp(0.62, 0.84, dRand()) : tier === 1 ? lerp(0.70, 0.92, dRand()) : lerp(0.36, 0.54, dRand()),
          staticVisible: i % 4 === 0 // ~10-12 quiet static motes kept under prefers-reduced-motion
        });
      }
      return list;
    })();

    function drawSoftBeamCorridor(g, x0, y0, x1, y1, w0, w1, stops, compositeOp) {
      var dx = x1 - x0;
      var dy = y1 - y0;
      var len = Math.hypot(dx, dy) || 1;
      var ux = dx / len;
      var uy = dy / len;
      var nx = -uy;
      var ny = ux;

      // Extend beam endpoints well beyond the 4-side feather mask so polygon caps NEVER cut across the wooden desk
      var extStart = 80;
      var extEnd = 360;
      var sx0 = x0 - ux * extStart;
      var sy0 = y0 - uy * extStart;
      var sx1 = x1 + ux * extEnd;
      var sy1 = y1 + uy * extEnd;
      var slope = (w1 - w0) / len;
      var sw0 = Math.max(12, w0 - slope * extStart);
      var sw1 = Math.max(12, w1 + slope * extEnd);

      var midX = (sx0 + sx1) * 0.5;
      var midY = (sy0 + sy1) * 0.5;
      var maxHalf = Math.max(sw0, sw1) * 0.5;

      g.save();
      g.globalCompositeOperation = compositeOp || "source-over";
      g.beginPath();
      g.moveTo(sx0 + nx * (sw0 * 0.5), sy0 + ny * (sw0 * 0.5));
      g.lineTo(sx1 + nx * (sw1 * 0.5), sy1 + ny * (sw1 * 0.5));
      g.lineTo(sx1 - nx * (sw1 * 0.5), sy1 - ny * (sw1 * 0.5));
      g.lineTo(sx0 - nx * (sw0 * 0.5), sy0 - ny * (sw0 * 0.5));
      g.closePath();

      var crossGrad = g.createLinearGradient(
        midX - nx * maxHalf,
        midY - ny * maxHalf,
        midX + nx * maxHalf,
        midY + ny * maxHalf
      );
      for (var i = 0; i < stops.length; i++) {
        crossGrad.addColorStop(stops[i][0], stops[i][1]);
      }
      g.fillStyle = crossGrad;
      g.fill();
      g.restore();
    }

    function applySoftFourSideMask(g, cw, ch, stacked) {
      g.save();
      g.globalCompositeOperation = "destination-in";
      var envGrad = g.createRadialGradient(
        stacked ? 430 : 415,
        stacked ? 485 : 475,
        stacked ? 135 : 150,
        stacked ? 450 : 435,
        stacked ? 500 : 490,
        stacked ? 465 : 445
      );
      envGrad.addColorStop(0.0, "rgba(255, 255, 255, 1.0)");
      envGrad.addColorStop(0.56, "rgba(255, 255, 255, 0.90)");
      envGrad.addColorStop(0.80, "rgba(255, 255, 255, 0.34)");
      envGrad.addColorStop(1.0, "rgba(255, 255, 255, 0.0)");
      g.fillStyle = envGrad;
      g.fillRect(0, 0, cw, ch);

      var topFeatherFrac = (stacked ? 88 : 168) / ch;
      var botFadeStart = (stacked ? 775 : 705) / ch;
      var botFadeEnd = (stacked ? 892 : 860) / ch;
      var vertFade = g.createLinearGradient(0, 0, 0, ch);
      vertFade.addColorStop(0.0, "rgba(255, 255, 255, 0.0)");
      vertFade.addColorStop(topFeatherFrac * 0.48, "rgba(255, 255, 255, 0.55)");
      vertFade.addColorStop(topFeatherFrac, "rgba(255, 255, 255, 1.0)");
      vertFade.addColorStop(botFadeStart, "rgba(255, 255, 255, 1.0)");
      vertFade.addColorStop(botFadeEnd, "rgba(255, 255, 255, 0.0)");
      vertFade.addColorStop(1.0, "rgba(255, 255, 255, 0.0)");
      g.fillStyle = vertFade;
      g.fillRect(0, 0, cw, ch);
      g.restore();
    }

    // Cached offscreen aged-elm / pale-walnut morning writing desk (rendered once per viewport mode = 0ms grain cost/frame)
    var woodDeskCache = { desktop: null, stacked: null };

    function getMorningWoodDeskCanvas(stacked) {
      var key = stacked ? "stacked" : "desktop";
      if (woodDeskCache[key]) {
        return woodDeskCache[key];
      }
      var c = doc.createElement("canvas");
      c.width = 960;
      c.height = 900;
      var g = c.getContext ? c.getContext("2d") : null;
      if (!g) return null;

      var w = c.width;
      var h = c.height;
      var horizonY = stacked ? 412 : 400;

      var wSeed = stacked ? 73939 : 91827;
      function wRand() {
        wSeed = (wSeed * 1664525 + 1013904223) >>> 0;
        return wSeed / 4294967296;
      }

      // 1. Subtle morning study-wall atmosphere behind the desk horizon (soft cool paper-sage depth)
      var wallGrad = g.createRadialGradient(
        stacked ? 420 : 395,
        horizonY - 82,
        40,
        stacked ? 460 : 425,
        horizonY - 25,
        stacked ? 495 : 455
      );
      wallGrad.addColorStop(0.0, "rgba(214, 220, 212, 0.30)");
      wallGrad.addColorStop(0.55, "rgba(226, 226, 218, 0.14)");
      wallGrad.addColorStop(1.0, "rgba(246, 245, 242, 0)");
      g.fillStyle = wallGrad;
      g.fillRect(0, 0, w, horizonY + 42);

      // 2. Build Aged Antique Elm / Pale-Walnut Tabletop on dedicated offscreen layer for soft rear-horizon feather
      var deskLayer = doc.createElement("canvas");
      deskLayer.width = w;
      deskLayer.height = h;
      var dg = deskLayer.getContext ? deskLayer.getContext("2d") : null;
      if (!dg) return null;

      // Rich muted weathered timber base (natural aged elm/pale-walnut — never shiny orange laminate, never faint mist)
      var woodBase = dg.createLinearGradient(85, horizonY, 790, h - 40);
      woodBase.addColorStop(0.0, "rgba(202, 182, 154, 0.86)");
      woodBase.addColorStop(0.32, "rgba(212, 194, 166, 0.94)");
      woodBase.addColorStop(0.68, "rgba(192, 171, 142, 0.90)");
      woodBase.addColorStop(1.0, "rgba(176, 155, 126, 0.72)");
      dg.fillStyle = woodBase;
      dg.fillRect(0, horizonY - 10, w, h - horizonY + 20);

      // Natural broad-plank tonal bands + subtle hand-planed join seams (classic scholar's writing table)
      var plankBands = [
        { y: horizonY + 62, bh: 118, col: "rgba(156, 132, 102, 0.16)" },
        { y: horizonY + 188, bh: 144, col: "rgba(234, 220, 196, 0.18)" },
        { y: horizonY + 324, bh: 130, col: "rgba(146, 122, 92, 0.15)" }
      ];
      for (var pi = 0; pi < plankBands.length; pi++) {
        var pb = plankBands[pi];
        var pg = dg.createLinearGradient(0, pb.y - pb.bh * 0.5, 0, pb.y + pb.bh * 0.5);
        pg.addColorStop(0.0, "rgba(160, 138, 110, 0)");
        pg.addColorStop(0.5, pb.col);
        pg.addColorStop(1.0, "rgba(160, 138, 110, 0)");
        dg.fillStyle = pg;
        dg.fillRect(0, pb.y - pb.bh * 0.5, w, pb.bh);
      }

      // Two subtle aged plank-join grooves with tiny warm bevel highlight
      var plankSeams = [horizonY + 124, horizonY + 266];
      for (var si = 0; si < plankSeams.length; si++) {
        var sy = plankSeams[si];
        var seamGrad = dg.createLinearGradient(70, sy, 850, sy);
        seamGrad.addColorStop(0.0, "rgba(110, 88, 62, 0)");
        seamGrad.addColorStop(0.24, "rgba(110, 88, 62, 0.14)");
        seamGrad.addColorStop(0.74, "rgba(110, 88, 62, 0.12)");
        seamGrad.addColorStop(1.0, "rgba(110, 88, 62, 0)");
        dg.strokeStyle = seamGrad;
        dg.lineWidth = 1.3;
        dg.beginPath();
        dg.moveTo(60, sy);
        dg.quadraticCurveTo(w * 0.46, sy + (si === 0 ? 2.2 : -1.8), w - 60, sy + 1.2);
        dg.stroke();

        dg.strokeStyle = "rgba(244, 234, 214, 0.10)";
        dg.lineWidth = 1.0;
        dg.beginPath();
        dg.moveTo(90, sy + 1.6);
        dg.quadraticCurveTo(w * 0.46, sy + (si === 0 ? 3.8 : -0.2), w - 90, sy + 2.8);
        dg.stroke();
      }

      // Organic hand-rubbed patina mottling across the wood planks
      for (var mi = 0; mi < 22; mi++) {
        var mx = lerp(65, 875, wRand());
        var my = lerp(horizonY + 16, h - 70, wRand());
        var rx = lerp(65, 200, wRand());
        var ry = lerp(15, 42, wRand());
        var isLight = wRand() > 0.50;
        var mGrad = dg.createRadialGradient(mx, my, 4, mx, my, rx);
        mGrad.addColorStop(
          0.0,
          isLight
            ? "rgba(242, 232, 212, " + lerp(0.08, 0.16, wRand()).toFixed(3) + ")"
            : "rgba(118, 94, 66, " + lerp(0.06, 0.14, wRand()).toFixed(3) + ")"
        );
        mGrad.addColorStop(1.0, "rgba(186, 166, 138, 0)");
        dg.save();
        dg.translate(mx, my);
        dg.scale(1, ry / rx);
        dg.fillStyle = mGrad;
        dg.beginPath();
        dg.arc(0, 0, rx, 0, Math.PI * 2);
        dg.fill();
        dg.restore();
      }

      // Crisp organic perspective wood-grain fibers (undulating hand-cut timber strokes — zero repetitive stripes)
      var fiberCount = stacked ? 84 : 118;
      for (var fi = 0; fi < fiberCount; fi++) {
        var depthU = Math.pow(wRand(), 0.90);
        var baseY = lerp(horizonY + 8, h - 55, depthU);
        var startX = lerp(20, 280, wRand());
        var span = lerp(260, 680, wRand());
        var endX = Math.min(w - 15, startX + span);
        var midX1 = lerp(startX, endX, 0.33);
        var midX2 = lerp(startX, endX, 0.67);
        var wave1 = (wRand() - 0.5) * lerp(4.0, 14, depthU);
        var wave2 = (wRand() - 0.5) * lerp(4.0, 14, depthU);
        var isHighlight = wRand() > 0.74;
        var alpha = (isHighlight ? lerp(0.06, 0.14, wRand()) : lerp(0.07, 0.18, wRand())) * lerp(0.65, 1.0, Math.sin(depthU * Math.PI));

        var fGrad = dg.createLinearGradient(startX, baseY, endX, baseY);
        var rgb = isHighlight ? "244, 234, 214" : "98, 76, 52";
        fGrad.addColorStop(0.0, "rgba(" + rgb + ", 0)");
        fGrad.addColorStop(0.20, "rgba(" + rgb + ", " + alpha.toFixed(4) + ")");
        fGrad.addColorStop(0.78, "rgba(" + rgb + ", " + (alpha * 0.85).toFixed(4) + ")");
        fGrad.addColorStop(1.0, "rgba(" + rgb + ", 0)");

        dg.strokeStyle = fGrad;
        dg.lineWidth = lerp(0.7, 2.05, depthU * wRand());
        dg.beginPath();
        dg.moveTo(startX, baseY);
        dg.bezierCurveTo(midX1, baseY + wave1, midX2, baseY + wave2, endX, baseY + (wRand() - 0.5) * 4.5);
        dg.stroke();
      }

      // Fine natural timber pore flecks & aged grain marks
      for (var ki = 0; ki < 68; ki++) {
        var kx = lerp(95, 835, wRand());
        var ky = lerp(horizonY + 20, h - 85, wRand());
        var kw = lerp(7, 24, wRand());
        dg.strokeStyle = "rgba(88, 68, 46, " + lerp(0.06, 0.13, wRand()).toFixed(3) + ")";
        dg.lineWidth = lerp(0.6, 1.2, wRand());
        dg.beginPath();
        dg.moveTo(kx, ky);
        dg.lineTo(kx + kw, ky + (wRand() - 0.5) * 1.4);
        dg.stroke();
      }

      // Soft rear desk-edge horizon catchlight + gentle ambient depth shading
      var edgeGrad = dg.createLinearGradient(0, horizonY - 4, 0, horizonY + 44);
      edgeGrad.addColorStop(0.0, "rgba(130, 108, 82, 0.28)");
      edgeGrad.addColorStop(0.24, "rgba(246, 238, 222, 0.26)");
      edgeGrad.addColorStop(1.0, "rgba(206, 188, 162, 0)");
      dg.fillStyle = edgeGrad;
      dg.fillRect(0, horizonY - 4, w, 50);

      // Grounded warm-umber wood-contact ambient shadow pools connecting lamp pedestal & ancient book
      var lampFootX = stacked ? 228 : 284;
      var lampFootY = stacked ? 670 : 558;
      var lampDeskShadow = dg.createRadialGradient(lampFootX + 26, lampFootY + 12, 10, lampFootX + 36, lampFootY + 14, stacked ? 172 : 164);
      lampDeskShadow.addColorStop(0.0, "rgba(58, 42, 26, 0.34)");
      lampDeskShadow.addColorStop(0.45, "rgba(78, 58, 38, 0.16)");
      lampDeskShadow.addColorStop(1.0, "rgba(110, 88, 62, 0)");
      dg.save();
      dg.translate(lampFootX + 28, lampFootY + 10);
      dg.scale(1.36, 0.42);
      dg.fillStyle = lampDeskShadow;
      dg.beginPath();
      dg.arc(0, 0, stacked ? 156 : 148, 0, Math.PI * 2);
      dg.fill();
      dg.restore();

      var bookBaseX = stacked ? 610 : 548;
      var bookBaseY = stacked ? 745 : 644;
      var bookDeskShadow = dg.createRadialGradient(bookBaseX + 22, bookBaseY + 10, 18, bookBaseX + 28, bookBaseY + 12, stacked ? 250 : 242);
      bookDeskShadow.addColorStop(0.0, "rgba(52, 38, 24, 0.32)");
      bookDeskShadow.addColorStop(0.50, "rgba(76, 58, 38, 0.14)");
      bookDeskShadow.addColorStop(1.0, "rgba(110, 88, 62, 0)");
      dg.save();
      dg.translate(bookBaseX + 18, bookBaseY + 8);
      dg.rotate(0.14);
      dg.scale(1.34, 0.44);
      dg.fillStyle = bookDeskShadow;
      dg.beginPath();
      dg.arc(0, 0, stacked ? 216 : 210, 0, Math.PI * 2);
      dg.fill();
      dg.restore();

      // Feather rear desk horizon gently (~16px out-of-focus rolloff) AND bottom edge smoothly well before canvas bottom
      dg.save();
      dg.globalCompositeOperation = "destination-in";
      var deskVertMask = dg.createLinearGradient(0, horizonY - 8, 0, h);
      deskVertMask.addColorStop(0.0, "rgba(255, 255, 255, 0.0)");
      deskVertMask.addColorStop(16 / (h - horizonY + 8), "rgba(255, 255, 255, 1.0)");
      deskVertMask.addColorStop((stacked ? 0.72 : 0.56), "rgba(255, 255, 255, 0.96)");
      deskVertMask.addColorStop((stacked ? 0.94 : 0.84), "rgba(255, 255, 255, 0.16)");
      deskVertMask.addColorStop((stacked ? 0.99 : 0.92), "rgba(255, 255, 255, 0.0)");
      deskVertMask.addColorStop(1.0, "rgba(255, 255, 255, 0.0)");
      dg.fillStyle = deskVertMask;
      dg.fillRect(0, horizonY - 8, w, h - horizonY + 8);
      dg.restore();

      // Composite feathered wood desk onto study canvas and dissolve smoothly on all 4 sides into #F6F5F2
      g.drawImage(deskLayer, 0, 0);

      g.save();
      g.globalCompositeOperation = "destination-in";
      var deskMask = g.createRadialGradient(
        stacked ? 450 : 435,
        stacked ? 580 : 540,
        stacked ? 175 : 180,
        stacked ? 460 : 440,
        stacked ? 585 : 548,
        stacked ? 465 : 440
      );
      deskMask.addColorStop(0.0, "rgba(255, 255, 255, 1.0)");
      deskMask.addColorStop(0.55, "rgba(255, 255, 255, 0.90)");
      deskMask.addColorStop(0.80, "rgba(255, 255, 255, 0.34)");
      deskMask.addColorStop(1.0, "rgba(255, 255, 255, 0.0)");
      g.fillStyle = deskMask;
      g.fillRect(0, 0, w, h);
      g.restore();

      woodDeskCache[key] = c;
      return c;
    }

    function renderMorningSunRays(ambientT, reduced, weights) {
      if (morningAtmoCtx) {
        morningAtmoCtx.clearRect(0, 0, morningAtmoCanvas.width, morningAtmoCanvas.height);
      }
      if (morningRaysCtx) {
        morningRaysCtx.clearRect(0, 0, morningRaysCanvas.width, morningRaysCanvas.height);
      }

      var rw = weights || getActiveRenderWeights();
      var deskW = clamp(rw.morningDesk, 0, 1);
      var shaftW = clamp(rw.sunShafts, 0, 1);
      var dustW = clamp(rw.morningDust, 0, 1);

      if (deskW <= 0.002 && shaftW <= 0.002 && dustW <= 0.002) {
        state.morningRayStrength = 0;
        state.visibleDustMotes = 0;
        state.woodDeskRendered = false;
        return;
      }

      var targetRay = computeMorningRayStrength(state.daylightReveal, state.heroResponseActive);
      state.morningRayStrength = targetRay * shaftW;
      var breath = reduced ? 1.0 : 0.975 + 0.025 * Math.sin(ambientT * 0.42 + 0.7);
      var S = clamp(targetRay * breath, 0.45, 1.05);
      var stacked = isStackedViewport();
      var shafts = getMorningSunShafts(stacked);

      // =====================================================================
      // LAYER 1 (BEHIND ARTWORK, z-index: 1):
      // - Aged Morning Wooden Writing Desk + Soft Study-Wall Depth (cached!)
      // - Dynamic Sunlit Wood Patches + Pure Ivory-White Morning Window Shafts
      // =====================================================================
      if (morningAtmoCtx && (deskW > 0.002 || shaftW > 0.002)) {
        var aw = morningAtmoCanvas.width;
        var ah = morningAtmoCanvas.height;
        var horizonY = stacked ? 412 : 400;

        if (deskW > 0.002) {
          morningAtmoCtx.save();
          morningAtmoCtx.globalAlpha = deskW;
          var coolShadeA = lerp(0.11, 0.17, S);
          var roomAir = morningAtmoCtx.createRadialGradient(
            stacked ? 330 : 320,
            stacked ? 280 : 285,
            40,
            stacked ? 420 : 410,
            stacked ? 360 : 365,
            stacked ? 440 : 410
          );
          roomAir.addColorStop(0.0, "rgba(204, 212, 208, " + coolShadeA.toFixed(4) + ")");
          roomAir.addColorStop(0.52, "rgba(216, 222, 218, " + (coolShadeA * 0.54).toFixed(4) + ")");
          roomAir.addColorStop(0.84, "rgba(232, 234, 228, " + (coolShadeA * 0.16).toFixed(4) + ")");
          roomAir.addColorStop(1.0, "rgba(246, 245, 242, 0)");
          morningAtmoCtx.fillStyle = roomAir;
          morningAtmoCtx.fillRect(0, 0, aw, ah);

          var deskCanvas = getMorningWoodDeskCanvas(stacked);
          if (deskCanvas) {
            morningAtmoCtx.drawImage(deskCanvas, 0, 0);
            state.woodDeskRendered = true;
          }
          morningAtmoCtx.restore();
        } else {
          state.woodDeskRendered = false;
        }

        if (shaftW > 0.002) {
          morningAtmoCtx.save();
          morningAtmoCtx.globalAlpha = shaftW;
          morningAtmoCtx.globalCompositeOperation = "screen";
          var deskSun = morningAtmoCtx.createRadialGradient(
            stacked ? 370 : 365,
            stacked ? 595 : 535,
            25,
            stacked ? 415 : 410,
            stacked ? 610 : 550,
            stacked ? 320 : 305
          );
          deskSun.addColorStop(0.0, "rgba(255, 246, 222, " + lerp(0.22, 0.40, S).toFixed(3) + ")");
          deskSun.addColorStop(0.54, "rgba(250, 236, 204, " + lerp(0.09, 0.19, S).toFixed(3) + ")");
          deskSun.addColorStop(1.0, "rgba(250, 236, 204, 0)");
          morningAtmoCtx.fillStyle = deskSun;
          morningAtmoCtx.fillRect(0, horizonY - 12, aw, ah - horizonY + 12);
          morningAtmoCtx.restore();

          for (var bi = 0; bi < shafts.length; bi++) {
            var sh = shafts[bi];
            var warmHaloA = lerp(0.20, 0.36, S) * sh.weight * shaftW;
            var ivoryCoreA = lerp(0.28, 0.50, S) * sh.weight * shaftW;

            drawSoftBeamCorridor(
              morningAtmoCtx,
              sh.x0,
              sh.y0,
              sh.x1,
              sh.y1,
              sh.w0 * 1.15,
              sh.w1 * 1.15,
              [
                [0.0, "rgba(255, 249, 232, 0)"],
                [0.24, "rgba(255, 248, 228, " + (warmHaloA * 0.52).toFixed(4) + ")"],
                [0.50, "rgba(255, 250, 234, " + warmHaloA.toFixed(4) + ")"],
                [0.76, "rgba(255, 248, 228, " + (warmHaloA * 0.52).toFixed(4) + ")"],
                [1.0, "rgba(255, 249, 232, 0)"]
              ],
              "screen"
            );

            drawSoftBeamCorridor(
              morningAtmoCtx,
              sh.x0,
              sh.y0,
              sh.x1,
              sh.y1,
              sh.w0 * 0.52,
              sh.w1 * 0.52,
              [
                [0.0, "rgba(255, 253, 244, 0)"],
                [0.28, "rgba(255, 253, 244, " + (ivoryCoreA * 0.62).toFixed(4) + ")"],
                [0.50, "rgba(255, 254, 248, " + ivoryCoreA.toFixed(4) + ")"],
                [0.72, "rgba(255, 253, 244, " + (ivoryCoreA * 0.62).toFixed(4) + ")"],
                [1.0, "rgba(255, 253, 244, 0)"]
              ],
              "screen"
            );
          }
        }

        applySoftFourSideMask(morningAtmoCtx, aw, ah, stacked);
      }

      // =====================================================================
      // LAYER 2 (IN FRONT OF ARTWORK, z-index: 4):
      // - Localized Physical Surface Highlights (screen ONLY — 0% ink washout!)
      // - Whisper-Thin Foreground Sunlit Air Veil (pure warm-white screen ONLY)
      // - Fine Suspended Airborne Dust Motes Coupled to Local Sunbeam Field
      // =====================================================================
      if (!morningRaysCtx || (shaftW <= 0.002 && dustW <= 0.002)) {
        state.visibleDustMotes = 0;
        return;
      }
      var cw = morningRaysCanvas.width;
      var ch = morningRaysCanvas.height;

      if (shaftW > 0.002) {
        for (var fi = 0; fi < shafts.length; fi++) {
          var fsh = shafts[fi];
          var veilA = lerp(0.045, 0.095, S) * fsh.weight * shaftW;
          drawSoftBeamCorridor(
            morningRaysCtx,
            fsh.x0,
            fsh.y0,
            fsh.x1,
            fsh.y1,
            fsh.w0 * 0.72,
            fsh.w1 * 0.74,
            [
              [0.0, "rgba(255, 254, 248, 0)"],
              [0.32, "rgba(255, 253, 245, " + (veilA * 0.55).toFixed(4) + ")"],
              [0.50, "rgba(255, 255, 250, " + veilA.toFixed(4) + ")"],
              [0.68, "rgba(255, 253, 245, " + (veilA * 0.55).toFixed(4) + ")"],
              [1.0, "rgba(255, 254, 248, 0)"]
            ],
            "screen"
          );
        }

        morningRaysCtx.save();
        morningRaysCtx.globalAlpha = shaftW;
        morningRaysCtx.globalCompositeOperation = "screen";

        morningRaysCtx.save();
        morningRaysCtx.translate(stacked ? 210 : 254, stacked ? 446 : 440);
        morningRaysCtx.rotate(-0.24);
        var lampRimG = morningRaysCtx.createRadialGradient(0, 0, 4, 0, 0, stacked ? 74 : 78);
        lampRimG.addColorStop(0.0, "rgba(255, 253, 244, " + lerp(0.11, 0.22, S).toFixed(3) + ")");
        lampRimG.addColorStop(0.52, "rgba(255, 248, 228, " + lerp(0.05, 0.10, S).toFixed(3) + ")");
        lampRimG.addColorStop(1.0, "rgba(255, 248, 228, 0)");
        morningRaysCtx.scale(1.32, 0.56);
        morningRaysCtx.fillStyle = lampRimG;
        morningRaysCtx.beginPath();
        morningRaysCtx.arc(0, 0, stacked ? 74 : 78, 0, Math.PI * 2);
        morningRaysCtx.fill();
        morningRaysCtx.restore();

        morningRaysCtx.save();
        morningRaysCtx.translate(stacked ? 540 : 472, stacked ? 596 : 558);
        morningRaysCtx.rotate(-0.30);
        var bookLeftG = morningRaysCtx.createRadialGradient(0, 0, 8, 0, 0, stacked ? 115 : 118);
        bookLeftG.addColorStop(0.0, "rgba(255, 253, 245, " + lerp(0.075, 0.155, S).toFixed(3) + ")");
        bookLeftG.addColorStop(0.55, "rgba(255, 249, 232, " + lerp(0.032, 0.068, S).toFixed(3) + ")");
        bookLeftG.addColorStop(1.0, "rgba(255, 249, 232, 0)");
        morningRaysCtx.scale(1.22, 0.72);
        morningRaysCtx.fillStyle = bookLeftG;
        morningRaysCtx.beginPath();
        morningRaysCtx.arc(0, 0, stacked ? 115 : 118, 0, Math.PI * 2);
        morningRaysCtx.fill();
        morningRaysCtx.restore();

        morningRaysCtx.save();
        morningRaysCtx.translate(stacked ? 685 : 596, stacked ? 645 : 592);
        morningRaysCtx.rotate(0.22);
        var bookRightG = morningRaysCtx.createRadialGradient(0, 0, 6, 0, 0, stacked ? 95 : 98);
        bookRightG.addColorStop(0.0, "rgba(255, 253, 245, " + lerp(0.05, 0.115, S).toFixed(3) + ")");
        bookRightG.addColorStop(0.55, "rgba(255, 249, 232, " + lerp(0.02, 0.05, S).toFixed(3) + ")");
        bookRightG.addColorStop(1.0, "rgba(255, 249, 232, 0)");
        morningRaysCtx.scale(1.18, 0.68);
        morningRaysCtx.fillStyle = bookRightG;
        morningRaysCtx.beginPath();
        morningRaysCtx.arc(0, 0, stacked ? 95 : 98, 0, Math.PI * 2);
        morningRaysCtx.fill();
        morningRaysCtx.restore();
        morningRaysCtx.restore();

        applySoftFourSideMask(morningRaysCtx, cw, ch, stacked);
      }

      var visibleCount = 0;
      if (dustW > 0.02) {
        var dustGain = lerp(0.76, 1.08, (S - 0.50) / 0.50);
        dustGain = clamp(dustGain, 0.72, 1.12);
        var mobileTrim = stacked && isTransitionPlaying();

        morningRaysCtx.save();
        for (var mi = 0; mi < dustMotes.length; mi++) {
          if (mobileTrim && mi % 3 === 2) continue;
          var m = dustMotes[mi];
          if (reduced && !m.staticVisible) continue;

          var mx = m.bx;
          var my = m.by;
          if (!reduced) {
            mx += Math.sin(ambientT * m.fx1 + m.px) * m.ax + Math.cos(ambientT * m.fx2 + m.py) * (m.ax * 0.42);
            my += Math.cos(ambientT * m.fy1 + m.py) * m.ay + Math.sin(ambientT * m.fy2 + m.px) * (m.ay * 0.38);
          }

          var beamVal = sampleSunbeamField(mx, my, stacked);
          if (beamVal < 0.08) continue;

          var edgeFade =
            clamp((mx - 70) / 90, 0, 1) *
            clamp((840 - mx) / 110, 0, 1) *
            clamp((my - (stacked ? 70 : 120)) / 95, 0, 1) *
            clamp((760 - my) / 110, 0, 1);
          if (edgeFade <= 0.04) continue;

          var beamFactor = Math.pow(beamVal, 0.92);
          var shimmerWave = reduced ? 0.88 : 0.74 + 0.26 * Math.sin(ambientT * m.twinkleFreq + m.twinklePhase);
          var alpha = clamp(m.baseAlpha * beamFactor * dustGain * shimmerWave * edgeFade * dustW, 0, 0.94);
          if (alpha < 0.04) continue;

          visibleCount += 1;

          if (m.tier === 2) {
            var nearR = m.radius * 2.5;
            var nearG = morningRaysCtx.createRadialGradient(mx, my, 0.2, mx, my, nearR);
            nearG.addColorStop(0.0, "rgba(255, 252, 236, " + (alpha * 0.92).toFixed(3) + ")");
            nearG.addColorStop(0.35, "rgba(196, 168, 108, " + (alpha * 0.56).toFixed(3) + ")");
            nearG.addColorStop(0.72, "rgba(218, 194, 142, " + (alpha * 0.22).toFixed(3) + ")");
            nearG.addColorStop(1.0, "rgba(218, 194, 142, 0)");
            morningRaysCtx.fillStyle = nearG;
            morningRaysCtx.beginPath();
            morningRaysCtx.arc(mx, my, nearR, 0, Math.PI * 2);
            morningRaysCtx.fill();
          } else {
            var haloR = m.radius * 2.55;
            var speckG = morningRaysCtx.createRadialGradient(mx, my, 0.15, mx, my, haloR);
            speckG.addColorStop(0.0, "rgba(255, 253, 242, " + alpha.toFixed(3) + ")");
            speckG.addColorStop(0.36, "rgba(186, 156, 94, " + (alpha * 0.78).toFixed(3) + ")");
            speckG.addColorStop(0.72, "rgba(214, 188, 132, " + (alpha * 0.30).toFixed(3) + ")");
            speckG.addColorStop(1.0, "rgba(214, 188, 132, 0)");
            morningRaysCtx.fillStyle = speckG;
            morningRaysCtx.beginPath();
            morningRaysCtx.arc(mx, my, haloR, 0, Math.PI * 2);
            morningRaysCtx.fill();

            morningRaysCtx.fillStyle = "rgba(174, 142, 82, " + (alpha * 0.68).toFixed(3) + ")";
            morningRaysCtx.beginPath();
            morningRaysCtx.arc(mx + 0.3, my + 0.3, Math.max(0.65, m.radius * 0.74), 0, Math.PI * 2);
            morningRaysCtx.fill();

            morningRaysCtx.fillStyle = "rgba(255, 254, 248, " + (alpha * 0.96).toFixed(3) + ")";
            morningRaysCtx.beginPath();
            morningRaysCtx.arc(mx - 0.2, my - 0.2, Math.max(0.55, m.radius * 0.58), 0, Math.PI * 2);
            morningRaysCtx.fill();
          }
        }
        morningRaysCtx.restore();
      }
      state.visibleDustMotes = visibleCount;
    }

    function stepAndRenderBambooLeaves(dt, ambientT, reduced, weights) {
      var rw = weights || getActiveRenderWeights();
      renderMorningSunRays(ambientT, reduced, rw);

      if (!bambooCtx) return;
      bambooCtx.clearRect(0, 0, bambooCanvas.width, bambooCanvas.height);

      var ambW = clamp(rw.ambientBamboo, 0, 1);
      var leadW = clamp(rw.leadLeaf, 0, 1);
      var oilW = clamp(rw.oilSurface, 0, 1);

      if ((ambW <= 0.002 && leadW <= 0.002 && oilW <= 0.002 && oilRipples.length === 0) || reduced) {
        state.activeBambooLeaves = 0;
        if (oilRippleCtx) {
          oilRippleCtx.clearRect(0, 0, lampOilRippleCanvas.width, lampOilRippleCanvas.height);
        }
        return;
      }

      var stacked = isStackedViewport();
      var lampCenterStage = oilToStageCoords(OIL_POOL.cx, OIL_POOL.cy, stacked);

      if (leadW > 0.002 || oilW > 0.002 || oilRipples.length > 0) {
        stepOilLeafAndRipples(dt, ambientT, stacked);
      }
      renderOilSurfaceCanvas(ambientT, reduced, rw);

      var life = clamp(state.lifeResponse, 0, 1);
      var breezeMul = 1.0 + state.breezeImpulse * 0.48 + life * 0.16;
      var visibleCount = 0;

      if (ambW > 0.005) {
        for (var i = 0; i < bambooLeaves.length; i++) {
          var leaf = bambooLeaves[i];
          var distToLamp = Math.hypot(leaf.x - lampCenterStage.x, leaf.y - lampCenterStage.y);
          var proximity = clamp(1 - distToLamp / 440, 0, 1);
          var localLifeSway = 1.0 + life * (0.14 + proximity * 0.24);

          if (dt > 0) {
            var swayX = Math.sin(ambientT * leaf.swayFreq * (1 + life * 0.12) + leaf.phase) * leaf.swayAmp * breezeMul * localLifeSway;
            var swayY = Math.cos(ambientT * leaf.swayFreq * 0.72 + leaf.phase) * (3.6 * localLifeSway);
            leaf.x += (leaf.vx * breezeMul + swayX * 0.42) * dt;
            leaf.y += (leaf.vy * (0.92 + state.breezeImpulse * 0.14) + swayY) * dt;
            leaf.rot += (leaf.rotSpd + Math.sin(ambientT * 0.85 + leaf.phase) * 0.08 * localLifeSway) * dt;

            if (leaf.x < 45 || leaf.y > 760) {
              respawnBambooLeaf(leaf);
            }
          }

          var edgeL = clamp((leaf.x - 55) / 110, 0, 1);
          var edgeR = clamp((895 - leaf.x) / 110, 0, 1);
          var edgeT = clamp((leaf.y - (stacked ? 135 : 72)) / 92, 0, 1);
          var edgeB = clamp((755 - leaf.y) / 120, 0, 1);
          var overBook = leaf.x > 340 && leaf.x < 750 && leaf.y > 475 && leaf.y < 695 ? 0.52 : 1.0;
          var wickCenterStage = oilToStageCoords(442, 68, stacked);
          var distToWick = Math.hypot(leaf.x - wickCenterStage.x, leaf.y - wickCenterStage.y);
          var wickClearance = clamp((distToWick - 44) / 42, 0, 1);

          var finalAlpha = leaf.alpha * edgeL * edgeR * edgeT * edgeB * overBook * wickClearance * ambW;
          if (finalAlpha <= 0.015) continue;
          visibleCount += 1;

          var tiltScale = 0.58 + 0.42 * Math.abs(Math.cos(ambientT * leaf.flipFreq + leaf.flipPhase));
          drawPainterlyBambooLeaf(bambooCtx, leaf.x, leaf.y, leaf.len, leaf.wid, leaf.rot, tiltScale, leaf.color, finalAlpha, false);
        }
      }

      if (oilLeaf.phase === "falling" && oilLeaf.alpha * leadW > 0.015) {
        var uFall = clamp(oilLeaf.elapsed / oilLeaf.fallDuration, 0, 1);
        var flutterTilt = lerp(0.68 + 0.28 * Math.abs(Math.cos(uFall * Math.PI * 2.4)), 0.48, Math.pow(uFall, 1.5));
        drawPainterlyBambooLeaf(
          bambooCtx,
          oilLeaf.stageX,
          oilLeaf.stageY,
          oilLeaf.len,
          oilLeaf.wid,
          oilLeaf.rot,
          flutterTilt,
          oilLeaf.color,
          oilLeaf.alpha * leadW,
          false
        );
        visibleCount += 1;
      } else if (
        oilW > 0.015 &&
        (oilLeaf.phase === "touching" || oilLeaf.phase === "floating" || (oilLeaf.phase === "fading" && oilLeaf.alpha > 0.02))
      ) {
        visibleCount += 1;
      }

      state.activeBambooLeaves = visibleCount;
    }

    // =========================================================================
    // Seamless 28-Strip Curved Ancient Book Compositing Engine (Dark & Light)
    // =========================================================================

    function drawTexturedTriangle(g, img, u0, v0, u1, v1, u2, v2, x0, y0, x1, y1, x2, y2) {
      var det = u0 * (v1 - v2) - v0 * (u1 - u2) + (u1 * v2 - u2 * v1);
      if (Math.abs(det) < 1e-4) return;

      var cx = (x0 + x1 + x2) / 3;
      var cy = (y0 + y1 + y2) / 3;
      function expand(px, py) {
        var dx = px - cx;
        var dy = py - cy;
        var len = Math.hypot(dx, dy) || 1;
        return [px + (dx / len) * 0.6, py + (dy / len) * 0.6];
      }
      var p0 = expand(x0, y0);
      var p1 = expand(x1, y1);
      var p2 = expand(x2, y2);

      g.save();
      g.beginPath();
      g.moveTo(p0[0], p0[1]);
      g.lineTo(p1[0], p1[1]);
      g.lineTo(p2[0], p2[1]);
      g.closePath();
      g.clip();

      var a = (x0 * (v1 - v2) - v0 * (x1 - x2) + (x1 * v2 - x2 * v1)) / det;
      var b = (y0 * (v1 - v2) - v0 * (y1 - y2) + (y1 * v2 - y2 * v1)) / det;
      var c = (u0 * (x1 - x2) - x0 * (u1 - u2) + (u1 * x2 - u2 * x1)) / det;
      var d = (u0 * (y1 - y2) - y0 * (u1 - u2) + (u1 * y2 - u2 * y1)) / det;
      var e = (u0 * (v1 * x2 - v2 * x1) - v0 * (u1 * x2 - u2 * x1) + x0 * (u1 * v2 - u2 * v1)) / det;
      var f = (u0 * (v1 * y2 - v2 * y1) - v0 * (u1 * y2 - u2 * y1) + y0 * (u1 * v2 - u2 * v1)) / det;

      g.transform(a, b, c, d, e, f);
      g.drawImage(img, 0, 0);
      g.restore();
    }

    function drawTexturedStrip(g, img, sx0, sx1, sy0, sy1, pTL, pTR, pBR, pBL) {
      drawTexturedTriangle(g, img, sx0, sy0, sx1, sy0, sx0, sy1, pTL.x, pTL.y, pTR.x, pTR.y, pBL.x, pBL.y);
      drawTexturedTriangle(g, img, sx1, sy0, sx1, sy1, sx0, sy1, pTR.x, pTR.y, pBR.x, pBR.y, pBL.x, pBL.y);
    }

    function fillQuad(g, pTL, pTR, pBR, pBL, fillStyle) {
      g.beginPath();
      g.moveTo(pTL.x, pTL.y);
      g.lineTo(pTR.x, pTR.y);
      g.lineTo(pBR.x, pBR.y);
      g.lineTo(pBL.x, pBL.y);
      g.closePath();
      g.fillStyle = fillStyle;
      g.fill();
    }

    function evalRestingPoint(side, u, v) {
      var yOff = PAGE_TURN_CONFIG.canvasYOffset;
      var topPts = side === "right" ? BOOK_CURVES.rightTop : BOOK_CURVES.leftTop;
      var botPts = side === "right" ? BOOK_CURVES.rightBot : BOOK_CURVES.leftBot;
      var ptT = evalCubicBezier(topPts, u);
      var ptB = evalCubicBezier(botPts, u);
      return {
        x: lerp(ptT.x, ptB.x, v),
        y: lerp(ptT.y, ptB.y, v) + yOff
      };
    }

    function traceCurvedPagePath(g, side, segments) {
      var seg = segments || 24;
      g.beginPath();
      for (var i = 0; i <= seg; i++) {
        var p = evalRestingPoint(side, i / seg, 0);
        if (i === 0) g.moveTo(p.x, p.y);
        else g.lineTo(p.x, p.y);
      }
      for (var j = seg; j >= 0; j--) {
        var pb = evalRestingPoint(side, j / seg, 1);
        g.lineTo(pb.x, pb.y);
      }
      g.closePath();
    }

    function computeSideRgbMultiplier(side, laggedL, revealVal) {
      var L01 = clamp(laggedL, 0, 1);
      var R01 = clamp(revealVal, 0, 1);
      var bookLevel = clamp(L01 * 0.86 + R01 * 0.14, 0, 1);
      var w1 = clamp((bookLevel - 0.08) / 0.44, 0, 1);
      var w2 = clamp((bookLevel - 0.46) / 0.54, 0, 1);

      var s0 = side === "right" ? BOOK_LIGHT_RATIOS.rightS0 : BOOK_LIGHT_RATIOS.leftS0;
      var s1 = side === "right" ? BOOK_LIGHT_RATIOS.rightS1 : BOOK_LIGHT_RATIOS.leftS1;
      return [
        (s0[0] * (1 - w1) + s1[0] * w1) * (1 - w2) + w2,
        (s0[1] * (1 - w1) + s1[1] * w1) * (1 - w2) + w2,
        (s0[2] * (1 - w1) + s1[2] * w1) * (1 - w2) + w2
      ];
    }

    function renderRestingBookPlate(targetCtx, side, spreadIdx, laggedL, revealVal, forceTheme, alphaMul) {
      if (!scratchCtx) return;
      var drawTheme = forceTheme || state.theme;
      var drawAlpha = typeof alphaMul === "number" ? clamp(alphaMul, 0, 1) : 1.0;
      if (drawAlpha <= 0.002) return;

      var yOff = PAGE_TURN_CONFIG.canvasYOffset;
      var w = pageScratch.width;
      var h = pageScratch.height;
      scratchCtx.clearRect(0, 0, w, h);

      if (drawTheme === "light") {
        var dayPlates = side === "right" ? bookLayers.dayPlateRight[spreadIdx] : bookLayers.dayPlateLeft[spreadIdx];
        if (!dayPlates || !dayPlates.ambient || !dayPlates.reveal) return;
        var dRev = clamp(state.daylightReveal, 0, 1);
        scratchCtx.save();
        scratchCtx.globalCompositeOperation = "source-over";
        scratchCtx.globalAlpha = 1.0;
        scratchCtx.drawImage(dayPlates.ambient, 0, yOff);
        if (dRev > 0.004) {
          scratchCtx.globalCompositeOperation = "source-atop";
          scratchCtx.globalAlpha = dRev;
          scratchCtx.drawImage(dayPlates.reveal, 0, yOff);
        }
        scratchCtx.restore();
        targetCtx.save();
        targetCtx.globalAlpha = drawAlpha;
        targetCtx.drawImage(pageScratch, 0, 0);
        targetCtx.restore();
        return;
      }

      var L01 = clamp(laggedL, 0, 1);
      var R01 = clamp(revealVal, 0, 1);
      var bookLevel = clamp(L01 * 0.86 + R01 * 0.14, 0, 1);
      var w1 = clamp((bookLevel - 0.08) / 0.44, 0, 1);
      var w2 = clamp((bookLevel - 0.46) / 0.54, 0, 1);

      var plates = side === "right" ? bookLayers.plateRight[spreadIdx] : bookLayers.plateLeft[spreadIdx];
      if (!plates || !plates.s0 || !plates.s1 || !plates.s2) return;

      scratchCtx.save();
      scratchCtx.globalCompositeOperation = "source-over";
      scratchCtx.globalAlpha = 1.0;
      scratchCtx.drawImage(plates.s0, 0, yOff);
      if (w1 > 0.002) {
        scratchCtx.globalCompositeOperation = "source-atop";
        scratchCtx.globalAlpha = w1;
        scratchCtx.drawImage(plates.s1, 0, yOff);
      }
      if (w2 > 0.002) {
        scratchCtx.globalCompositeOperation = "source-atop";
        scratchCtx.globalAlpha = w2;
        scratchCtx.drawImage(plates.s2, 0, yOff);
      }
      scratchCtx.restore();

      targetCtx.save();
      targetCtx.globalAlpha = drawAlpha;
      targetCtx.drawImage(pageScratch, 0, 0);
      targetCtx.restore();
    }

    function evalTurningPoint(u, v, pEase) {
      var S = evalRestingPoint("right", 0, v);
      var PR = evalRestingPoint("right", u, v);
      var PL = evalRestingPoint("left", u, v);

      var vRx = PR.x - S.x;
      var vRy = PR.y - S.y;
      var vLx = PL.x - S.x;
      var vLy = PL.y - S.y;

      var flightEnv = Math.sin(pEase * Math.PI);
      var curlDir = Math.cos(pEase * Math.PI);
      var cornerLead = (v - 0.36) * 0.21 * flightEnv * Math.pow(u, 0.78);
      var paperBend = Math.pow(u, 1.38) * (0.30 * curlDir * flightEnv + 0.06 * Math.sin(pEase * Math.PI * 2));
      var phi = clamp(pEase * Math.PI + cornerLead + paperBend, 0, Math.PI);

      var cosPhi = Math.cos(phi);
      var sinPhi = Math.sin(phi);

      var dx;
      var dy;
      if (cosPhi >= 0) {
        dx = vRx * cosPhi;
        dy = vRy * cosPhi;
      } else {
        dx = vLx * -cosPhi;
        dy = vLy * -cosPhi;
      }

      var liftHeight = (138 * u + 16 * Math.sin(u * Math.PI)) * sinPhi;
      var liftSkewX = -15 * u * sinPhi;

      return {
        x: S.x + dx + liftSkewX,
        y: S.y + dy - liftHeight,
        phi: phi
      };
    }

    function renderBookComposite(laggedL, revealVal, weights) {
      if (!bookCtx) return;
      var cw = bookPageCanvas.width;
      var ch = bookPageCanvas.height;
      bookCtx.clearRect(0, 0, cw, ch);

      var rw = weights || getActiveRenderWeights();
      var curIdx = state.pageIndex;
      var isTurning = state.pageTurnState === "turning";

      if (!isTurning && curIdx === 0) {
        return;
      }

      if (isTransitionPlaying() && !isTurning && curIdx > 0) {
        var darkSpreadOk = hasSpreadPlatesReady("dark", curIdx);
        var lightSpreadOk = hasSpreadPlatesReady("light", curIdx);
        var darkL = clamp(laggedL * clamp(rw.darkGlow, 0, 1), 0, 1);
        var darkR = clamp(revealVal * clamp(rw.darkGlow, 0, 1), 0, 1);
        var lp = clamp(rw.lightPlates, 0, 1);

        if (darkSpreadOk && lightSpreadOk) {
          if (lp < 0.998) {
            renderRestingBookPlate(bookCtx, "left", curIdx, darkL, darkR, "dark", 1.0);
            renderRestingBookPlate(bookCtx, "right", curIdx, darkL, darkR, "dark", 1.0);
          }
          if (lp > 0.002) {
            renderRestingBookPlate(bookCtx, "left", curIdx, darkL, darkR, "light", lp);
            renderRestingBookPlate(bookCtx, "right", curIdx, darkL, darkR, "light", lp);
          }
        } else if (darkSpreadOk) {
          renderRestingBookPlate(bookCtx, "left", curIdx, darkL, darkR, "dark", 1 - lp);
          renderRestingBookPlate(bookCtx, "right", curIdx, darkL, darkR, "dark", 1 - lp);
        } else if (lightSpreadOk) {
          renderRestingBookPlate(bookCtx, "left", curIdx, darkL, darkR, "light", lp);
          renderRestingBookPlate(bookCtx, "right", curIdx, darkL, darkR, "light", lp);
        }
        return;
      }

      var activeBookTheme = isTurning ? state.pageTurnTheme : state.theme;
      var isLight = activeBookTheme === "light";
      if (isLight ? !bookLayers.dayReady && !hasSpreadPlatesReady("light", curIdx) : !bookLayers.ready && !hasSpreadPlatesReady("dark", curIdx)) {
        return;
      }

      var nextIdx = (curIdx + 1) % PAGE_TURN_CONFIG.totalSpreads;
      var rightRgb = computeSideRgbMultiplier("right", laggedL, revealVal);
      var leftRgb = computeSideRgbMultiplier("left", laggedL, revealVal);
      var rightLum = isLight ? lerp(0.84, 0.96, state.daylightReveal) : (rightRgb[0] + rightRgb[1] + rightRgb[2]) / 3;
      var leftLum = isLight ? lerp(0.88, 0.98, state.daylightReveal) : (leftRgb[0] + leftRgb[1] + leftRgb[2]) / 3;

      if (curIdx !== 0) {
        renderRestingBookPlate(bookCtx, "left", curIdx, laggedL, revealVal, activeBookTheme, 1.0);
      }

      var rightPageToShow = isTurning ? nextIdx : curIdx;
      renderRestingBookPlate(bookCtx, "right", rightPageToShow, laggedL, revealVal, activeBookTheme, 1.0);

      if (!isTurning) {
        return;
      }

      var pEase = easePageTurn(state.pageTurnProgress);
      var flightEnv = Math.sin(pEase * Math.PI);

      bookCtx.save();
      traceCurvedPagePath(bookCtx, "right", 24);
      bookCtx.clip();
      var rSpineMid = evalRestingPoint("right", 0.0, 0.5);
      var rOuterMid = evalRestingPoint("right", 1.0, 0.5);
      var reach = clamp(0.18 + (1 - pEase) * 0.72, 0.16, 0.90);
      var shEndX = lerp(rSpineMid.x, rOuterMid.x, reach);
      var shEndY = lerp(rSpineMid.y, rOuterMid.y, reach);
      var shGrad = bookCtx.createLinearGradient(rSpineMid.x, rSpineMid.y, shEndX, shEndY);
      if (isLight) {
        var shStr = clamp(0.24 * Math.pow(flightEnv, 0.65), 0, 0.28);
        shGrad.addColorStop(0.0, "rgba(62, 54, 42, " + (shStr * 0.85).toFixed(3) + ")");
        shGrad.addColorStop(0.48, "rgba(74, 65, 52, " + (shStr * 0.40).toFixed(3) + ")");
        shGrad.addColorStop(1.0, "rgba(82, 74, 62, 0)");
      } else {
        var shStrength = clamp((0.36 + 0.22 * rightLum) * Math.pow(flightEnv, 0.62), 0, 0.56);
        shGrad.addColorStop(0.0, "rgba(6, 4, 3, " + (shStrength * 0.92).toFixed(3) + ")");
        shGrad.addColorStop(0.45, "rgba(7, 5, 3, " + (shStrength * 0.45).toFixed(3) + ")");
        shGrad.addColorStop(0.82, "rgba(8, 5, 4, " + (shStrength * 0.12).toFixed(3) + ")");
        shGrad.addColorStop(1.0, "rgba(8, 5, 4, 0)");
      }
      bookCtx.fillStyle = shGrad;
      bookCtx.fillRect(0, 0, cw, ch);
      bookCtx.restore();

      if (pEase > 0.48) {
        var settleU = clamp((pEase - 0.48) / 0.52, 0, 1);
        var settleEnv = Math.sin(settleU * Math.PI);
        bookCtx.save();
        traceCurvedPagePath(bookCtx, "left", 24);
        bookCtx.clip();
        var lSpineMid = evalRestingPoint("left", 0.0, 0.5);
        var lOuterMid = evalRestingPoint("left", 1.0, 0.5);
        var lReach = lerp(0.28, 0.98, settleU);
        var lEndX = lerp(lSpineMid.x, lOuterMid.x, lReach);
        var lEndY = lerp(lSpineMid.y, lOuterMid.y, lReach);
        var lGrad = bookCtx.createLinearGradient(lSpineMid.x, lSpineMid.y, lEndX, lEndY);
        if (isLight) {
          var lStr = clamp(0.14 * settleEnv, 0, 0.16);
          lGrad.addColorStop(0.0, "rgba(62, 54, 42, " + (lStr * 0.80).toFixed(3) + ")");
          lGrad.addColorStop(0.55, "rgba(74, 65, 52, " + (lStr * 0.30).toFixed(3) + ")");
          lGrad.addColorStop(1.0, "rgba(82, 74, 62, 0)");
        } else {
          var lStrength = clamp(0.26 * settleEnv * leftLum, 0, 0.28);
          lGrad.addColorStop(0.0, "rgba(10, 6, 4, " + (lStrength * 0.85).toFixed(3) + ")");
          lGrad.addColorStop(0.55, "rgba(12, 7, 4, " + (lStrength * 0.35).toFixed(3) + ")");
          lGrad.addColorStop(1.0, "rgba(12, 7, 4, 0)");
        }
        bookCtx.fillStyle = lGrad;
        bookCtx.fillRect(0, 0, cw, ch);
        bookCtx.restore();
      }

      var strips = PAGE_TURN_CONFIG.strips;
      var topPts = new Array(strips + 1);
      var botPts = new Array(strips + 1);
      for (var s = 0; s <= strips; s++) {
        var us = s / strips;
        topPts[s] = evalTurningPoint(us, 0, pEase);
        botPts[s] = evalTurningPoint(us, 1, pEase);
      }

      var frontTex = isLight ? bookLayers.dayRight[curIdx] : bookLayers.right[curIdx];
      var backTex = isLight ? bookLayers.dayLeft[nextIdx] : bookLayers.left[nextIdx];
      if (!frontTex || !backTex) return;
      var texW = frontTex.width;
      var texH = frontTex.height;

      var indices = [];
      for (var k = 0; k < strips; k++) indices.push(k);
      indices.sort(function (ia, ib) {
        var ya = (topPts[ia].y + botPts[ia].y + topPts[ia + 1].y + botPts[ia + 1].y) * 0.25;
        var yb = (topPts[ib].y + botPts[ib].y + topPts[ib + 1].y + botPts[ib + 1].y) * 0.25;
        var phiA = (topPts[ia].phi + botPts[ia].phi) * 0.5;
        var phiB = (topPts[ib].phi + botPts[ib].phi) * 0.5;
        var depthA = Math.sin(phiA) * (ia / strips) * 0.65 + ya * 0.0005;
        var depthB = Math.sin(phiB) * (ib / strips) * 0.65 + yb * 0.0005;
        return depthA - depthB;
      });

      for (var n = 0; n < indices.length; n++) {
        var idxStrip = indices[n];
        var u0 = idxStrip / strips;
        var u1 = (idxStrip + 1) / strips;
        var pTL = topPts[idxStrip];
        var pTR = topPts[idxStrip + 1];
        var pBR = botPts[idxStrip + 1];
        var pBL = botPts[idxStrip];

        var phiMid = (pTL.phi + pTR.phi + pBL.phi + pBR.phi) * 0.25;
        var v1x = pTR.x - pTL.x;
        var v1y = pTR.y - pTL.y;
        var v2x = pBL.x - pTL.x;
        var v2y = pBL.y - pTL.y;
        var crossZ = v1x * v2y - v1y * v2x;
        var showingBack = crossZ < 0 || phiMid > Math.PI * 0.51;

        var tex = showingBack ? backTex : frontTex;
        var lum = showingBack ? leftLum : rightLum;

        drawTexturedStrip(bookCtx, tex, u0 * texW, u1 * texW, 0, texH, pTL, pTR, pBR, pBL);

        if (isLight) {
          var ambientTrim = clamp((1 - state.daylightReveal) * 0.09, 0, 0.10);
          if (!showingBack) {
            var crestAngleL = Math.sin(clamp((phiMid / (Math.PI * 0.5)) * Math.PI, 0, Math.PI));
            if (ambientTrim > 0.005) {
              fillQuad(bookCtx, pTL, pTR, pBR, pBL, "rgba(74, 66, 54, " + (ambientTrim * (1 - crestAngleL * 0.4)).toFixed(3) + ")");
            }
            var sunCatch = (0.09 + 0.09 * state.daylightReveal) * crestAngleL * lerp(0.35, 1.0, u1);
            if (sunCatch > 0.006) {
              fillQuad(bookCtx, pTL, pTR, pBR, pBL, "rgba(255, 250, 236, " + sunCatch.toFixed(3) + ")");
            }
          } else {
            var settleUL = clamp((phiMid - Math.PI * 0.5) / (Math.PI * 0.5), 0, 1);
            var awayShadeL = Math.sin(settleUL * Math.PI) * 0.14 + ambientTrim * 0.7;
            if (awayShadeL > 0.005) {
              fillQuad(bookCtx, pTL, pTR, pBR, pBL, "rgba(68, 60, 48, " + awayShadeL.toFixed(3) + ")");
            }
          }
          var uMidL = (u0 + u1) * 0.5;
          if (uMidL < 0.16 && flightEnv > 0.02) {
            var creaseL = Math.pow(1 - uMidL / 0.16, 1.6) * 0.12 * flightEnv;
            fillQuad(bookCtx, pTL, pTR, pBR, pBL, "rgba(58, 50, 38, " + creaseL.toFixed(3) + ")");
          }
        } else {
          var darkMatch = clamp(1 - lum, 0, 0.74);
          if (!showingBack) {
            var crestAngle = Math.sin(clamp((phiMid / (Math.PI * 0.5)) * Math.PI, 0, Math.PI));
            var frontDark = darkMatch * lerp(1.0, 0.78, crestAngle);
            if (frontDark > 0.005) {
              fillQuad(bookCtx, pTL, pTR, pBR, pBL, "rgba(12, 8, 5, " + frontDark.toFixed(3) + ")");
            }
            var warmCatch = (0.10 + 0.20 * rightLum) * crestAngle * lerp(0.35, 1.0, u1);
            if (warmCatch > 0.006) {
              fillQuad(bookCtx, pTL, pTR, pBR, pBL, "rgba(255, 198, 114, " + warmCatch.toFixed(3) + ")");
            }
          } else {
            var settleUD = clamp((phiMid - Math.PI * 0.5) / (Math.PI * 0.5), 0, 1);
            var awayShade = Math.sin(settleUD * Math.PI) * 0.34;
            var backDark = clamp(darkMatch + awayShade * (1 - darkMatch * 0.45), 0, 0.80);
            if (backDark > 0.005) {
              fillQuad(bookCtx, pTL, pTR, pBR, pBL, "rgba(14, 9, 6, " + backDark.toFixed(3) + ")");
            }
            var rimGlow = Math.sin(settleUD * Math.PI) * Math.pow(u1, 2.0) * 0.12 * leftLum;
            if (rimGlow > 0.005) {
              fillQuad(bookCtx, pTL, pTR, pBR, pBL, "rgba(250, 192, 110, " + rimGlow.toFixed(3) + ")");
            }
          }
          var uMidD = (u0 + u1) * 0.5;
          if (uMidD < 0.16 && flightEnv > 0.02) {
            var creaseD = Math.pow(1 - uMidD / 0.16, 1.6) * 0.22 * flightEnv;
            fillQuad(bookCtx, pTL, pTR, pBR, pBL, "rgba(8, 5, 3, " + creaseD.toFixed(3) + ")");
          }
        }
      }

      if (flightEnv > 0.04) {
        bookCtx.save();
        var edgeAlpha = isLight
          ? clamp(0.28 * Math.pow(flightEnv, 1.2), 0, 0.32)
          : clamp((0.10 + 0.20 * rightLum) * Math.pow(flightEnv, 1.25), 0, 0.30);
        bookCtx.strokeStyle = isLight
          ? "rgba(255, 250, 238, " + edgeAlpha.toFixed(3) + ")"
          : "rgba(238, 204, 146, " + edgeAlpha.toFixed(3) + ")";
        bookCtx.lineWidth = 1.1;
        bookCtx.lineCap = "round";
        bookCtx.beginPath();
        bookCtx.moveTo(topPts[strips].x, topPts[strips].y);
        bookCtx.lineTo(botPts[strips].x, botPts[strips].y);
        bookCtx.stroke();
        bookCtx.restore();
      }
    }

    function stepPageTurnScheduler(dt, reduced) {
      if (reduced) {
        state.pageTurnEligible = false;
        if (state.pageTurnState === "turning") {
          state.pageIndex = (state.pageIndex + 1) % PAGE_TURN_CONFIG.totalSpreads;
          state.pageTurnState = "idle";
          state.pageTurnProgress = 0.0;
          state.pageTurnCount += 1;
        }
        state.pageTurnCycleElapsed = 0.0;
        state.dippedBelowDuringTurn = false;
        return;
      }

      if (state.tabHidden) {
        state.pageTurnEligible = false;
        return;
      }

      var eligible = isPageTurnEligible({
        theme: state.theme,
        reduced: reduced,
        paused: false,
        tabHidden: state.tabHidden,
        transitioning: isTransitionActive(),
        wickPhase: state.wickPhase,
        flameBirth: state.flameBirth,
        currentLight: state.currentLight,
        bookLayersReady: bookLayers.ready,
        dayBookLayersReady: bookLayers.dayReady
      });
      state.pageTurnEligible = eligible;

      if (state.pageTurnState === "turning") {
        if (!eligible) {
          state.dippedBelowDuringTurn = true;
          state.pageTurnCycleElapsed = 0.0;
        } else {
          state.pageTurnCycleElapsed += dt;
        }

        var turnSpeed = isTransitionActive() ? 2.5 : 1.0;
        state.pageTurnProgress = Math.min(1.0, state.pageTurnProgress + (dt * turnSpeed) / PAGE_TURN_CONFIG.durationSec);
        if (state.pageTurnProgress >= 1.0) {
          state.pageIndex = (state.pageIndex + 1) % PAGE_TURN_CONFIG.totalSpreads;
          state.pageTurnCount += 1;
          state.pageTurnState = "idle";
          state.pageTurnProgress = 0.0;
          if (state.dippedBelowDuringTurn || !eligible) {
            state.pageTurnCycleElapsed = 0.0;
            state.dippedBelowDuringTurn = false;
          }
          syncDataAttributes();
        }
        return;
      }

      if (!eligible) {
        state.pageTurnCycleElapsed = 0.0;
        return;
      }

      state.pageTurnCycleElapsed += dt;
      if (state.pageTurnCycleElapsed >= PAGE_TURN_CONFIG.intervalSec) {
        state.pageTurnState = "turning";
        state.pageTurnTheme = state.theme;
        state.pageTurnProgress = 0.0;
        state.pageTurnCycleElapsed = 0.0;
        state.dippedBelowDuringTurn = false;
        state.pageTurnTriggeredAtLight = Number(state.currentLight.toFixed(3));
        state.turnStartElapsedLog.push(Number(state.ambientTime.toFixed(3)));
        syncDataAttributes();
      }
    }

    // =========================================================================
    // Local Physical Scene Illumination, Mist & Subtle Brand Warmth
    // =========================================================================

    function updateBrandWarmth(light01) {
      if (!authBrandHeader || !authBrandName || !authBrandMark) return;
      if (isTransitionPlaying() || state.theme === "light") {
        // Let CSS handle smooth paint-only color transition during active transition & clean Light tokens
        authBrandName.style.color = "";
        authBrandMark.style.backgroundColor = "";
        authBrandMark.style.color = "";
        return;
      }
      var t = clamp(light01, 0, 1);
      var tr = Math.round(lerp(234, 241, t));
      var tg = Math.round(lerp(230, 233, t));
      var tb = Math.round(lerp(222, 218, t));
      var mr = Math.round(lerp(230, 237, t));
      var mg = Math.round(lerp(227, 230, t));
      var mb = Math.round(lerp(220, 216, t));
      authBrandName.style.color = "rgb(" + tr + ", " + tg + ", " + tb + ")";
      authBrandMark.style.backgroundColor = "rgb(" + mr + ", " + mg + ", " + mb + ")";
      authBrandMark.style.color = "#131418";
    }

    function applySceneLighting(laggedL, revealVal, flameBirth, mistT, weights) {
      var rw = weights || getActiveRenderWeights();
      var transitioning = isTransitionPlaying();

      if (!transitioning && state.theme === "light") {
        var dRev = clamp(state.daylightReveal, 0, 1);
        if (layerMorningSun) {
          layerMorningSun.style.opacity = lerp(0.42, 0.92, dRev).toFixed(4);
        }
        if (lightDom.lampAmbient) {
          lightDom.lampAmbient.style.opacity = "1";
        }
        if (lightDom.lampReveal) {
          lightDom.lampReveal.style.opacity = dRev.toFixed(4);
        }
        if (lightDom.bookAmbient) {
          lightDom.bookAmbient.style.opacity = "1";
        }
        if (lightDom.bookReveal) {
          lightDom.bookReveal.style.opacity = dRev.toFixed(4);
        }
        if (bookMorningSheen) {
          bookMorningSheen.style.opacity = lerp(0.16, 0.62, dRev).toFixed(4);
        }
        if (shellAtmosphere) {
          shellAtmosphere.style.opacity = lerp(0.58, 0.88, dRev).toFixed(4);
        }
        if (bookCastGroup) {
          bookCastGroup.setAttribute("opacity", lerp(0.42, 0.56, dRev).toFixed(3));
        }
        renderBookComposite(1.0, dRev, rw);
        updateBrandWarmth(0, rw);
        return;
      }

      var glowW = transitioning ? clamp(rw.darkGlow, 0, 1) : 1.0;
      var mistW = transitioning ? clamp(rw.darkMist, 0, 1) : 1.0;
      var effFlame = clamp(flameBirth * clamp(rw.flameScale, 0, 1), 0, 1);
      var lp = transitioning ? clamp(rw.lightPlates, 0, 1) : 0.0;
      var deskW = transitioning ? clamp(rw.morningDesk, 0, 1) : 0.0;
      var shaftW = transitioning ? clamp(rw.sunShafts, 0, 1) : 0.0;

      var L = clamp(laggedL * glowW, 0, 1.2);
      var L01 = clamp(L, 0, 1);
      var R01 = clamp(revealVal * glowW, 0, 1);

      var preIgniteFactor = clamp(1 - L01 * 3.8, 0, 1);
      lampDarkVeil.style.opacity = (0.76 * preIgniteFactor * clamp(1 - lp * 0.85, 0, 1)).toFixed(4);
      bookDarkVeil.style.opacity = (0.84 * clamp(1 - L01 * 2.2 - R01 * 0.45, 0, 1) * clamp(1 - lp, 0, 1)).toFixed(4);

      if (darkDom.lampS0) {
        darkDom.lampS0.style.opacity = lp >= 0.998 ? "0" : "1";
      }
      if (darkDom.lampS1 && darkDom.lampS2) {
        var lampW1 = clamp((L01 - 0.06) / 0.46, 0, 1) * glowW;
        var lampW2 = clamp((L01 - 0.46) / 0.54, 0, 1) * glowW;
        darkDom.lampS1.style.opacity = lampW1.toFixed(4);
        darkDom.lampS2.style.opacity = lampW2.toFixed(4);
      }

      if (darkDom.bookS0) {
        darkDom.bookS0.style.opacity = lp >= 0.998 ? "0" : "1";
      }
      if (darkDom.bookS1 && darkDom.bookS2) {
        var bookLevel = clamp(L01 * 0.86 + R01 * 0.14, 0, 1);
        var bookW1 = clamp((bookLevel - 0.08) / 0.44, 0, 1) * glowW;
        var bookW2 = clamp((bookLevel - 0.46) / 0.54, 0, 1) * glowW;
        darkDom.bookS1.style.opacity = bookW1.toFixed(4);
        darkDom.bookS2.style.opacity = bookW2.toFixed(4);
      }

      var boost = Math.max(0, L - 1.0);
      layerOilReflection.style.opacity = (clamp(lerp(0.02, 1.0, Math.pow(L01, 0.88)) * Math.max(0.15, effFlame) + boost * 0.3, 0, 1) * glowW).toFixed(4);
      layerCeramicRim.style.opacity = (clamp(lerp(0.0, 0.96, Math.pow(L01, 1.05)) * effFlame + boost * 0.3, 0, 1) * glowW).toFixed(4);
      bookLeftCatchlight.style.opacity = (clamp(lerp(0.0, 0.94, Math.pow(L01, 1.1)) * (0.72 + 0.28 * R01) + boost * 0.3, 0, 1) * glowW).toFixed(4);
      bookRightFill.style.opacity = (clamp(lerp(0.0, 0.76, Math.pow(L01, 1.25)) * (0.65 + 0.35 * R01), 0, 0.85) * glowW).toFixed(4);

      if (layerRadiance) {
        layerRadiance.style.opacity = (clamp(lerp(0.03, 1.0, Math.pow(L01, 0.9)) + boost * 0.25, 0, 1) * glowW).toFixed(4);
      }
      if (layerPoolOuter) {
        layerPoolOuter.style.opacity = (clamp(lerp(0.03, 1.0, Math.pow(L01, 0.92)) + boost * 0.25, 0, 1) * glowW).toFixed(4);
      }
      if (layerPoolBeam) {
        layerPoolBeam.style.opacity = (clamp(lerp(0.02, 1.0, Math.pow(L01, 0.95)) + boost * 0.25, 0, 1) * glowW).toFixed(4);
      }
      layerWoodGrain.style.opacity = (clamp(lerp(0.03, 1.0, L01) + boost * 0.2, 0, 1) * glowW).toFixed(4);

      var mistClearance = clamp(L01 * 0.70 + R01 * 0.30, 0, 1);
      layerMistBack.style.opacity = (lerp(0.95, 0.14, mistClearance) * mistW).toFixed(4);
      layerMistFront.style.opacity = (lerp(0.96, 0.09, mistClearance) * mistW).toFixed(4);

      var recedeX = lerp(0, 26, mistClearance);
      if (isReducedMotionActive()) {
        layerMistBack.style.transform = "translate3d(" + recedeX.toFixed(1) + "px, 0px, 0px)";
        layerMistFront.style.transform = "translate3d(" + recedeX.toFixed(1) + "px, 0px, 0px)";
      } else {
        var driftBackX = Math.sin(mistT * 0.12) * 12 + recedeX * 0.6;
        var driftFrontX = Math.sin(mistT * 0.16 + 0.9) * 15 + recedeX;
        var driftFrontY = Math.cos(mistT * 0.10) * 3;
        layerMistBack.style.transform = "translate3d(" + driftBackX.toFixed(2) + "px, 0px, 0px)";
        layerMistFront.style.transform = "translate3d(" + driftFrontX.toFixed(2) + "px, " + driftFrontY.toFixed(2) + "px, 0px)";
      }

      if (transitioning) {
        var dRevT = clamp(state.daylightReveal, 0, 1);
        var midDip = Math.abs(clamp(rw.surfaceLight, 0, 1) - 0.5) * 2;
        if (layerLampShadows) layerLampShadows.style.opacity = mistW.toFixed(4);
        if (layerTabletopEmergence) layerTabletopEmergence.style.opacity = midDip.toFixed(4);
        if (layerTabletopRear) layerTabletopRear.style.opacity = midDip.toFixed(4);
        if (layerEdgeDissolve) layerEdgeDissolve.style.opacity = midDip.toFixed(4);

        if (layerMorningWash) layerMorningWash.style.opacity = deskW.toFixed(4);
        if (layerLampShadowsDay) layerLampShadowsDay.style.opacity = deskW.toFixed(4);
        if (layerMorningSun) layerMorningSun.style.opacity = (lerp(0.42, 0.92, dRevT) * shaftW).toFixed(4);
        if (lightDom.lampAmbient) lightDom.lampAmbient.style.opacity = lp.toFixed(4);
        if (lightDom.lampReveal) lightDom.lampReveal.style.opacity = (lp * dRevT).toFixed(4);
        if (lightDom.bookAmbient) lightDom.bookAmbient.style.opacity = lp.toFixed(4);
        if (lightDom.bookReveal) lightDom.bookReveal.style.opacity = (lp * dRevT).toFixed(4);
        if (bookMorningSheen) bookMorningSheen.style.opacity = (lerp(0.16, 0.62, dRevT) * shaftW).toFixed(4);

        if (bookCastGroup) {
          var darkShadowOp = lerp(0.32, 0.86, L01);
          var lightShadowOp = lerp(0.42, 0.56, dRevT);
          bookCastGroup.setAttribute("opacity", lerp(darkShadowOp, lightShadowOp, deskW).toFixed(3));
        }
        if (shellAtmosphere) {
          shellAtmosphere.style.opacity = lerp(clamp(lerp(0.06, 0.92, L01), 0, 1), lerp(0.58, 0.88, dRevT), rw.surfaceLight).toFixed(4);
        }
      } else {
        if (bookCastGroup) {
          bookCastGroup.setAttribute("opacity", lerp(0.32, 0.86, L01).toFixed(3));
        }
        if (shellAtmosphere) {
          shellAtmosphere.style.opacity = clamp(lerp(0.06, 0.92, L01), 0, 1).toFixed(4);
        }
      }

      renderBookComposite(L, R01, rw);
      updateBrandWarmth(clamp(state.laggedLight * glowW, 0, 1), rw);
    }

    function syncDataAttributes() {
      if (!bodyEl) return;
      bodyEl.dataset.authStage =
        state.theme === "light" ? (state.daylightReveal >= 0.88 ? "MORNING_FULL" : "MORNING_AMBIENT") : state.stage;
      bodyEl.dataset.authWick = state.theme === "light" ? "extinguished" : state.wickPhase;
      bodyEl.dataset.authMotion = isReducedMotionActive() ? "reduced" : state.tabHidden ? "paused" : "live";
      bodyEl.dataset.authPageTurn = state.pageTurnState;
      bodyEl.dataset.authPageIndex = String(state.pageIndex);
      bodyEl.dataset.authTransitionState = transition.mode;
    }

    function settleTransitionToStable(targetTheme) {
      var safeTarget = targetTheme === "dark" ? "dark" : "light";
      clearPrepareTimeout();
      transition.mode = safeTarget === "dark" ? TRANSITION_STATES.STABLE_DARK : TRANSITION_STATES.STABLE_LIGHT;
      transition.sourceTheme = safeTarget;
      transition.targetTheme = safeTarget;
      transition.direction = null;
      transition.elapsedSec = transition.durationSec;
      transition.progress = 1;
      transition.surfaceCommitted = true;
      transition.cleanupComplete = true;
      transition.currentWeights = cloneWeights(safeTarget === "dark" ? STABLE_DARK_WEIGHTS : STABLE_LIGHT_WEIGHTS);
      transition.startWeights = cloneWeights(transition.currentWeights);

      state.theme = safeTarget;
      commitAuthThemeAttr(safeTarget);
      rootEl.removeAttribute("data-auth-transition");
      rootEl.removeAttribute("data-auth-theme-target");
      clearInlineTransitionLayerStyles();

      if (isReducedMotionActive() && typeof doc.querySelectorAll === "function") {
        var staticAttr = safeTarget === "dark" ? "data-dark-src" : "data-light-src";
        var staticPlates = doc.querySelectorAll(".auth-static-plate");
        for (var sp = 0; sp < staticPlates.length; sp++) {
          var nextStaticSrc = staticPlates[sp].getAttribute(staticAttr);
          if (nextStaticSrc && staticPlates[sp].getAttribute("src") !== nextStaticSrc) {
            staticPlates[sp].setAttribute("src", nextStaticSrc);
          }
        }
      }

      if (safeTarget === "light") {
        particles.length = 0;
        if (ctx) ctx.clearRect(0, 0, flameCanvas.width, flameCanvas.height);
        state.lastFlameHeight = 0;
        state.lastEmberGlow = 0;
        state.lastTipOffsetX = 0;
        if (oilLeaf.phase === "waiting" && oilLeaf.waitTarget > 20) {
          oilLeaf.waitTarget = 1.65;
          oilLeaf.elapsed = 0;
        }
        if (!isReducedMotionActive()) {
          ensureLightAssetsLoaded(true);
        }
        if (state.pageIndex > 0 && !hasSpreadPlatesReady("light", state.pageIndex) && !bookLayers.dayReady) {
          state.pageIndex = 0;
        }
      } else {
        if (morningAtmoCtx) morningAtmoCtx.clearRect(0, 0, morningAtmoCanvas.width, morningAtmoCanvas.height);
        if (morningRaysCtx) morningRaysCtx.clearRect(0, 0, morningRaysCanvas.width, morningRaysCanvas.height);
        if (bambooCtx) bambooCtx.clearRect(0, 0, bambooCanvas.width, bambooCanvas.height);
        resetLightMotionState();
        state.activeBambooLeaves = 0;
        state.morningRayStrength = 0;
        state.visibleDustMotes = 0;
        state.woodDeskRendered = false;

        state.ignitionElapsed = IGNITION_CONFIG.ambientSettleEndSec;
        state.wickPhase = "lit";
        state.flameBirth = 1.0;
        state.ambientBrightness = IGNITION_CONFIG.restingBrightness;
        if (!isReducedMotionActive()) {
          ensureDarkAssetsLoaded(true);
        }
        if (state.pageIndex > 0 && !hasSpreadPlatesReady("dark", state.pageIndex) && !bookLayers.ready) {
          state.pageIndex = 0;
        }
      }

      if (state.pageTurnState === "idle") {
        state.pageTurnCycleElapsed = Math.min(state.pageTurnCycleElapsed, PAGE_TURN_CONFIG.intervalSec - 0.5);
      }

      recomputeInteractiveTargets(true);
      dispatchThemeReconcile(safeTarget, null);
      syncDataAttributes();
    }

    function cancelPrepareAndPreserveSource(errorCode) {
      var preservedTheme = transition.sourceTheme === "dark" ? "dark" : "light";
      clearPrepareTimeout();
      transition.token += 1;
      transition.mode = preservedTheme === "dark" ? TRANSITION_STATES.STABLE_DARK : TRANSITION_STATES.STABLE_LIGHT;
      transition.targetTheme = preservedTheme;
      transition.direction = null;
      transition.elapsedSec = 0;
      transition.durationSec = 0;
      transition.progress = 1;
      transition.leadLeafLaunched = false;
      transition.surfaceCommitted = true;
      transition.cleanupComplete = true;
      transition.currentWeights = cloneWeights(preservedTheme === "dark" ? STABLE_DARK_WEIGHTS : STABLE_LIGHT_WEIGHTS);
      transition.startWeights = cloneWeights(transition.currentWeights);

      state.theme = preservedTheme;
      rootEl.removeAttribute("data-auth-transition");
      rootEl.removeAttribute("data-auth-theme-target");
      clearInlineTransitionLayerStyles();

      if (errorCode) {
        state.lastTransitionError = String(errorCode);
        state.prepareFailureCount += 1;
      }

      recomputeInteractiveTargets(false);
      dispatchThemeReconcile(preservedTheme, errorCode || null);
      syncDataAttributes();
    }

    function beginCinematicPlayback(direction, fromWeights, isReversal) {
      var isToLight = direction === "dark-to-light";
      transition.mode = isToLight ? TRANSITION_STATES.TRANSITION_DARK_TO_LIGHT : TRANSITION_STATES.TRANSITION_LIGHT_TO_DARK;
      transition.sourceTheme = isToLight ? "dark" : "light";
      transition.targetTheme = isToLight ? "light" : "dark";
      transition.direction = direction;
      transition.startWeights = cloneWeights(fromWeights);
      transition.currentWeights = cloneWeights(fromWeights);
      transition.elapsedSec = 0;
      transition.durationSec = isReversal
        ? computeReversalDurationSec(fromWeights, direction)
        : isToLight
          ? TRANSITION_CONFIG.darkToLightDurationSec
          : TRANSITION_CONFIG.lightToDarkDurationSec;
      transition.progress = 0;
      transition.leadLeafLaunched = false;
      transition.surfaceCommitted = false;
      transition.cleanupComplete = false;
      state.pageTurnEligible = false;
      state.lastTransitionError = null;

      if (isToLight) {
        if (isReversal && oilLeaf.phase !== "waiting" && oilLeaf.phase !== "fading") {
          transition.leadLeafLaunched = true;
        } else {
          oilLeaf.phase = "waiting";
          oilLeaf.elapsed = 0;
          oilLeaf.waitTarget = 999;
          oilLeaf.alpha = 0;
        }
      } else {
        state.ignitionElapsed = IGNITION_CONFIG.ambientSettleEndSec;
        state.wickPhase = "lit";
        state.flameBirth = 1.0;
        state.ambientBrightness = IGNITION_CONFIG.restingBrightness;
        recomputeInteractiveTargets(true);
        state.currentLight = Math.max(state.currentLight, state.effectiveTargetBrightness);
        state.laggedLight = Math.max(state.laggedLight, state.currentLight);
      }

      rootEl.setAttribute("data-auth-transition", direction);
      rootEl.setAttribute("data-auth-theme-target", transition.targetTheme);
      syncDataAttributes();
      ensureFrameScheduled();
    }

    function requestThemeTransition(nextTheme) {
      var safeTarget = nextTheme === "dark" ? "dark" : "light";
      if (state.destroyed) {
        return transition.mode;
      }

      if (isTransitionPreparing()) {
        if (safeTarget === transition.sourceTheme) {
          cancelPrepareAndPreserveSource(null);
          return transition.mode;
        }
        return transition.mode;
      }

      if (isTransitionPlaying()) {
        if (safeTarget === transition.targetTheme) {
          return transition.mode;
        }
        transition.token += 1;
        var reverseDir = safeTarget === "light" ? "dark-to-light" : "light-to-dark";
        beginCinematicPlayback(reverseDir, transition.currentWeights, true);
        return transition.mode;
      }

      if (state.theme === safeTarget) {
        return transition.mode;
      }

      var direction = safeTarget === "light" ? "dark-to-light" : "light-to-dark";
      var reduced = isReducedMotionActive();
      var reqToken = transition.token + 1;
      transition.token = reqToken;
      transition.sourceTheme = state.theme;
      transition.targetTheme = safeTarget;
      transition.direction = direction;
      transition.cleanupComplete = false;
      state.lastTransitionError = null;

      var spreadNeeded = state.pageTurnState === "turning" ? (state.pageIndex + 1) % PAGE_TURN_CONFIG.totalSpreads : state.pageIndex;
      var destBaseDecoded = safeTarget === "light" ? lightDom.baseDecoded : darkDom.baseDecoded;
      var spreadReady = spreadNeeded === 0 || hasSpreadPlatesReady(safeTarget, spreadNeeded) || saveDataEnabled;

      if (!reduced && destBaseDecoded && spreadReady) {
        var fromStable = safeTarget === "light" ? STABLE_DARK_WEIGHTS : STABLE_LIGHT_WEIGHTS;
        beginCinematicPlayback(direction, fromStable, false);
        return transition.mode;
      }

      transition.mode =
        safeTarget === "light" ? TRANSITION_STATES.PREPARING_DARK_TO_LIGHT : TRANSITION_STATES.PREPARING_LIGHT_TO_DARK;
      state.pageTurnEligible = false;
      rootEl.setAttribute("data-auth-theme-target", safeTarget);
      syncDataAttributes();

      prepareThemeBaseAssets(safeTarget, spreadNeeded, reduced).then(
        function () {
          if (state.destroyed || transition.token !== reqToken) {
            return;
          }
          if (isReducedMotionActive()) {
            settleTransitionToStable(safeTarget);
            renderWickEmberAndFlame(state.currentLight, state.flameBirth, state.ambientTime, { lightDelta: 0, swayBoost: 0, heightBoost: 0 }, getActiveRenderWeights());
            stepAndRenderBambooLeaves(0, state.ambientTime, true, getActiveRenderWeights());
            applySceneLighting(state.laggedLight, state.currentReveal, state.flameBirth, state.mistTime, getActiveRenderWeights());
            cancelScheduledFrame();
            return;
          }
          var initialW = safeTarget === "light" ? STABLE_DARK_WEIGHTS : STABLE_LIGHT_WEIGHTS;
          beginCinematicPlayback(direction, initialW, false);
        },
        function (err) {
          if (state.destroyed || transition.token !== reqToken) {
            return;
          }
          var code = err && err.message ? err.message : "asset-load-error";
          cancelPrepareAndPreserveSource(code);
        }
      );

      return transition.mode;
    }

    // =========================================================================
    // Single Controlled requestAnimationFrame Scheduler
    // =========================================================================

    function stepFrame(ts) {
      state.rafId = null;
      if (state.destroyed) return;
      state.inFrame = true;

      if (!state.lastFrameTs) {
        state.lastFrameTs = ts;
      }
      var dt = clamp((ts - state.lastFrameTs) / 1000, 0, 0.05);
      state.lastFrameTs = ts;

      var ambientActive = isAmbientRunning();
      var reduced = isReducedMotionActive();

      if (ambientActive) {
        state.ambientTime += dt;
        state.mistTime += dt;
        state.frameCount += 1;

        if (isTransitionPlaying()) {
          transition.elapsedSec = Math.min(transition.durationSec, transition.elapsedSec + dt);
          transition.progress = transition.durationSec > 0 ? clamp(transition.elapsedSec / transition.durationSec, 0, 1) : 1;
          transition.currentWeights = blendTransitionWeights(transition.startWeights, transition.direction, transition.progress);

          // Trigger GPU-composited CSS paint-only surface transition in exact lockstep with dawn/dusk lighting
          if (!transition.surfaceCommitted) {
            var shouldCommit =
              transition.direction === "dark-to-light"
                ? transition.progress >= 0.26 || transition.currentWeights.surfaceLight >= 0.15
                : transition.progress >= 0.24 || transition.currentWeights.surfaceLight <= 0.85;
            if (shouldCommit) {
              transition.surfaceCommitted = true;
              commitAuthThemeAttr(transition.targetTheme);
            }
          }

          if (
            transition.mode === TRANSITION_STATES.TRANSITION_DARK_TO_LIGHT &&
            !transition.leadLeafLaunched &&
            transition.progress >= TRANSITION_CONFIG.leadLeafTriggerProgress
          ) {
            transition.leadLeafLaunched = true;
            if (oilLeaf.phase === "waiting" || oilLeaf.phase === "fading") {
              launchOilFallingLeaf("transition");
            }
          }

          updateEmberParticles(dt, state.currentLight, state.flameBirth, flameCanvas.width * 0.5, flameCanvas.height * 0.858, transition.currentWeights);
          if (state.breezeImpulse > 0) {
            state.breezeImpulse = Math.max(0, state.breezeImpulse - dt * 0.62);
          }

          if (transition.progress >= 1.0) {
            settleTransitionToStable(transition.targetTheme);
          }
        } else if (state.theme === "dark") {
          if (state.ignitionElapsed < IGNITION_CONFIG.ambientSettleEndSec) {
            var igStep = dt;
            if (isGooglePreviewActive() && state.ignitionElapsed < IGNITION_CONFIG.ignitionEndSec) {
              if (state.ignitionElapsed < IGNITION_CONFIG.emberHoldEndSec) {
                state.ignitionElapsed = IGNITION_CONFIG.emberHoldEndSec;
              }
              igStep = dt * 4.2;
            }
            state.ignitionElapsed = Math.min(IGNITION_CONFIG.ambientSettleEndSec, state.ignitionElapsed + igStep);
            var ig = computeIgnitionState(state.ignitionElapsed, reduced);
            state.wickPhase = ig.wickPhase;
            state.flameBirth = ig.flameBirth;
            state.ambientBrightness = ig.ambientBrightness;
            recomputeInteractiveTargets(true);
          }
          updateEmberParticles(dt, state.currentLight, state.flameBirth, flameCanvas.width * 0.5, flameCanvas.height * 0.858, STABLE_DARK_WEIGHTS);
        } else {
          particles.length = 0;
          if (state.breezeImpulse > 0) {
            state.breezeImpulse = Math.max(0, state.breezeImpulse - dt * 0.62);
          }
        }
      }

      if (state.googleImpulseElapsed >= 0) {
        state.googleImpulseElapsed += dt;
        if (state.googleImpulseElapsed >= 0.36) {
          state.googleImpulseElapsed = -1;
        }
      }

      var outcomeMod = computeOutcomeModulation();
      var googlePreview = isGooglePreviewActive();

      if (reduced) {
        state.currentLight = state.effectiveTargetBrightness;
        state.currentReveal = state.revealReadiness;
        state.daylightReveal = state.daylightTarget;
        state.lifeResponse = 0;
        state.laggedLight = state.currentLight;
        state.breezeImpulse = 0;
        particles.length = 0;
        if (oilRipples.length > 0 || oilLeaf.phase !== "waiting") {
          resetLightMotionState();
        }
      } else {
        var tauDay = googlePreview ? 0.085 : state.daylightTarget >= state.daylightReveal ? 0.24 : 0.16;
        var dayAlpha = 1 - Math.exp(-dt / tauDay);
        state.daylightReveal = lerp(state.daylightReveal, state.daylightTarget, dayAlpha);
        if (Math.abs(state.daylightReveal - state.daylightTarget) < 0.002) {
          state.daylightReveal = state.daylightTarget;
        }

        var tauLife = googlePreview ? 0.10 : state.lifeResponseTarget >= state.lifeResponse ? 0.26 : 0.20;
        var lifeAlpha = 1 - Math.exp(-dt / tauLife);
        state.lifeResponse = lerp(state.lifeResponse, state.lifeResponseTarget, lifeAlpha);
        if (Math.abs(state.lifeResponse - state.lifeResponseTarget) < 0.002) {
          state.lifeResponse = state.lifeResponseTarget;
        }

        var safeTargetLight =
          state.flameBirth < 0.99
            ? Math.min(state.effectiveTargetBrightness, lerp(0.05, 1.0, Math.pow(state.flameBirth, 0.72)))
            : state.effectiveTargetBrightness;
        var safeTargetReveal =
          state.flameBirth < 0.99
            ? Math.min(state.revealReadiness, lerp(0.0, 1.0, state.flameBirth))
            : state.revealReadiness;

        var tauLight = safeTargetLight >= state.currentLight ? 0.34 : 0.48;
        var tauReveal = 0.42;
        var tauLag = 0.09;

        if (googlePreview) {
          tauLight = 0.072;
          tauReveal = 0.078;
          tauLag = 0.045;
        } else if (state.currentLight > safeTargetLight + 0.01) {
          tauLight = 0.145;
          tauReveal = 0.155;
          tauLag = 0.082;
        }

        var alphaL = 1 - Math.exp(-dt / tauLight);
        state.currentLight = lerp(state.currentLight, safeTargetLight, alphaL);

        var revealAlpha = 1 - Math.exp(-dt / tauReveal);
        state.currentReveal = lerp(state.currentReveal, safeTargetReveal, revealAlpha);

        var tf = state.ambientTime * FLAME_TUNING.flameFlickerSpeed;
        var ambientRipple =
          state.flameBirth *
          (Math.sin(tf * 2.11 + 0.3) * 0.028 + Math.cos(tf * 3.53 + 1.85) * 0.017) *
          lerp(0.65, 1.0, state.currentLight);

        var desiredSecondary = clamp(state.currentLight + outcomeMod.lightDelta + ambientRipple, 0, 1.2);
        var lagAlpha = 1 - Math.exp(-dt / tauLag);
        state.laggedLight = lerp(state.laggedLight, desiredSecondary, lagAlpha);
      }

      var activeWeights = getActiveRenderWeights();
      stepPageTurnScheduler(dt, reduced);
      renderWickEmberAndFlame(state.currentLight, state.flameBirth, state.ambientTime, outcomeMod, activeWeights);
      stepAndRenderBambooLeaves(ambientActive ? dt : 0, state.ambientTime, reduced, activeWeights);
      applySceneLighting(state.laggedLight, state.currentReveal, state.flameBirth, state.mistTime, activeWeights);

      state.inFrame = false;

      if (ambientActive && state.rafId === null) {
        state.rafId = win.requestAnimationFrame(stepFrame);
      }
    }

    function ensureFrameScheduled() {
      if (state.destroyed || isReducedMotionActive() || state.tabHidden) {
        return;
      }
      if (state.rafId === null && !state.inFrame && typeof win.requestAnimationFrame === "function") {
        state.lastFrameTs = 0;
        state.rafId = win.requestAnimationFrame(stepFrame);
      }
    }

    function cancelScheduledFrame() {
      if (state.rafId !== null && typeof win.cancelAnimationFrame === "function") {
        win.cancelAnimationFrame(state.rafId);
        state.rafId = null;
      }
    }

    // =========================================================================
    // Live Theme Switch Sync (Observes html[data-theme] owned by theme.js)
    // =========================================================================

    function syncTheme(nextTheme) {
      var safeTheme = nextTheme === "dark" ? "dark" : "light";
      var changed = state.theme !== safeTheme;
      clearPrepareTimeout();
      transition.token += 1;
      transition.mode = safeTheme === "dark" ? TRANSITION_STATES.STABLE_DARK : TRANSITION_STATES.STABLE_LIGHT;
      transition.sourceTheme = safeTheme;
      transition.targetTheme = safeTheme;
      transition.direction = null;
      transition.elapsedSec = 0;
      transition.durationSec = 0;
      transition.progress = 1;
      transition.leadLeafLaunched = false;
      transition.surfaceCommitted = true;
      transition.cleanupComplete = true;
      transition.currentWeights = cloneWeights(safeTheme === "dark" ? STABLE_DARK_WEIGHTS : STABLE_LIGHT_WEIGHTS);
      transition.startWeights = cloneWeights(transition.currentWeights);
      rootEl.removeAttribute("data-auth-transition");
      rootEl.removeAttribute("data-auth-theme-target");
      clearInlineTransitionLayerStyles();

      state.theme = safeTheme;

      ensureActiveThemeAssets();

      if (safeTheme === "light") {
        particles.length = 0;
        if (ctx) ctx.clearRect(0, 0, flameCanvas.width, flameCanvas.height);
        state.lastFlameHeight = 0;
        state.lastEmberGlow = 0;
        state.lastTipOffsetX = 0;
        if (changed) {
          resetLightMotionState();
        }
      } else {
        if (morningAtmoCtx) morningAtmoCtx.clearRect(0, 0, morningAtmoCanvas.width, morningAtmoCanvas.height);
        if (morningRaysCtx) morningRaysCtx.clearRect(0, 0, morningRaysCanvas.width, morningRaysCanvas.height);
        if (bambooCtx) bambooCtx.clearRect(0, 0, bambooCanvas.width, bambooCanvas.height);
        resetLightMotionState();
        state.activeBambooLeaves = 0;
        state.morningRayStrength = 0;
        state.visibleDustMotes = 0;
        if (changed && !isReducedMotionActive()) {
          // Ensure clean ember->flame transition or already-lit state without stale artifacts
          if (state.ignitionElapsed >= IGNITION_CONFIG.ambientSettleEndSec) {
            state.wickPhase = "lit";
            state.flameBirth = 1.0;
          }
        }
      }

      if (changed && state.pageTurnState === "idle") {
        state.pageTurnCycleElapsed = Math.min(state.pageTurnCycleElapsed, PAGE_TURN_CONFIG.intervalSec - 0.5);
      }

      recomputeInteractiveTargets(false);
      renderWickEmberAndFlame(state.currentLight, state.flameBirth, state.ambientTime, computeOutcomeModulation());
      stepAndRenderBambooLeaves(0, state.ambientTime, isReducedMotionActive());
      applySceneLighting(state.laggedLight, state.currentReveal, state.flameBirth, state.mistTime);
      syncDataAttributes();

      if (isAmbientRunning()) {
        ensureFrameScheduled();
      } else {
        cancelScheduledFrame();
      }
    }

    // =========================================================================
    // Real Production Input & Google OAuth Listeners (ZERO click interception!)
    // =========================================================================

    var cleanups = [];
    function listen(target, type, handler, options) {
      if (!target || typeof target.addEventListener !== "function") return;
      target.addEventListener(type, handler, options);
      cleanups.push(function () {
        target.removeEventListener(type, handler, options);
      });
    }

    function handleFieldFocus(fieldName) {
      if (state.blurDecayTimer !== null) {
        win.clearTimeout(state.blurDecayTimer);
        state.blurDecayTimer = null;
      }
      state.googleActivatedPreview = false;
      state.focusedField = fieldName;
      recomputeInteractiveTargets(false);
    }

    function handleFieldBlur() {
      if (state.blurDecayTimer !== null) {
        win.clearTimeout(state.blurDecayTimer);
      }
      state.blurDecayTimer = win.setTimeout(function () {
        state.blurDecayTimer = null;
        var active = doc.activeElement;
        if (active && (active.id === "username" || active.id === "registerEmail" || active.id === "forgotEmail")) {
          state.focusedField = "email";
        } else if (active && (active.id === "loginPassword" || active.id === "registerPassword")) {
          state.focusedField = "password";
        } else if (active && active.id === "displayName") {
          state.focusedField = "displayName";
        } else {
          state.focusedField = null;
        }
        recomputeInteractiveTargets(false);
      }, 150);
    }

    var emailFields = [
      doc.getElementById("username"),
      doc.getElementById("registerEmail"),
      doc.getElementById("forgotEmail")
    ];
    for (var ei = 0; ei < emailFields.length; ei++) {
      var ef = emailFields[ei];
      if (!ef) continue;
      listen(ef, "focus", function () { handleFieldFocus("email"); });
      listen(ef, "pointerdown", function () { handleFieldFocus("email"); });
      listen(ef, "blur", handleFieldBlur);
      listen(ef, "input", function () { scheduleCoarseRecompute(false); });
    }

    var passwordFields = [doc.getElementById("loginPassword"), doc.getElementById("registerPassword")];
    for (var pi = 0; pi < passwordFields.length; pi++) {
      var pf = passwordFields[pi];
      if (!pf) continue;
      listen(pf, "focus", function () { handleFieldFocus("password"); });
      listen(pf, "pointerdown", function () { handleFieldFocus("password"); });
      listen(pf, "blur", handleFieldBlur);
      // Intentionally NO input listener on password fields — zero password length leakage!
    }

    var displayNameField = doc.getElementById("displayName");
    if (displayNameField) {
      listen(displayNameField, "focus", function () { handleFieldFocus("displayName"); });
      listen(displayNameField, "pointerdown", function () { handleFieldFocus("displayName"); });
      listen(displayNameField, "blur", handleFieldBlur);
    }

    // Bind BOTH Login and Register Google OAuth anchors — NEVER preventDefault, NEVER delay click!
    var oauthBtns = shell.querySelectorAll(".oauth-btn");
    for (var oi = 0; oi < oauthBtns.length; oi++) {
      var gBtn = oauthBtns[oi];
      listen(gBtn, "mouseenter", function () {
        state.googleHoverActive = true;
        recomputeInteractiveTargets(false);
        triggerGoogleHeroResponse();
      });
      listen(gBtn, "mouseleave", function () {
        state.googleHoverActive = false;
        state.googleActivatedPreview = false;
        recomputeInteractiveTargets(false);
      });
      listen(gBtn, "focus", function () {
        state.googleFocusActive = true;
        recomputeInteractiveTargets(false);
        triggerGoogleHeroResponse();
      });
      listen(gBtn, "blur", function () {
        state.googleFocusActive = false;
        state.googleActivatedPreview = false;
        recomputeInteractiveTargets(false);
      });
      listen(gBtn, "pointerdown", function () {
        state.googleActivatedPreview = true;
        state.googleImpulseElapsed = 0;
        recomputeInteractiveTargets(false);
      });
    }

    // Recompute active email when user switches Auth Card mode (NEVER resets flame, book turn, leaves, or cinematic transition!)
    listen(win, "kl:auth-mode-change", function (event) {
      var nextMode = event && event.detail ? event.detail.mode : null;
      if (nextMode && nextMode !== "login" && nextMode !== "register") {
        state.googleHoverActive = false;
        state.googleFocusActive = false;
        state.googleActivatedPreview = false;
        if (state.focusedField === "password" || state.focusedField === "displayName") {
          state.focusedField = null;
        }
      }
      recomputeInteractiveTargets(false);
    });

    // Observe both page-scoped html[data-auth-theme] and authoritative html[data-theme] managed by theme.js
    // Internal transition commits set state.isInternalThemeCommit so MutationObserver never re-enters!
    var themeObserver = null;
    var ObserverCtor = win.MutationObserver || (typeof MutationObserver === "function" ? MutationObserver : null);
    if (typeof ObserverCtor === "function") {
      themeObserver = new ObserverCtor(function () {
        if (state.isInternalThemeCommit || isTransitionActive()) {
          return;
        }
        var nextTheme = resolveEffectiveTheme();
        if (nextTheme !== state.theme) {
          syncTheme(nextTheme);
        }
      });
      themeObserver.observe(rootEl, { attributes: true, attributeFilter: ["data-auth-theme", "data-theme"] });
    }

    // Reduced-motion live media listener
    if (reducedMotionQuery && typeof reducedMotionQuery.addEventListener === "function") {
      var onReducedChange = function (e) {
        state.systemReducedMotion = Boolean(e.matches);
        if (state.systemReducedMotion) {
          cancelScheduledFrame();
          if (isTransitionPreparing()) {
            cancelPrepareAndPreserveSource(null);
          } else if (isTransitionPlaying()) {
            transition.token += 1;
            settleTransitionToStable(transition.targetTheme);
          }
          particles.length = 0;
          resetLightMotionState();
          state.ignitionElapsed = IGNITION_CONFIG.ambientSettleEndSec;
          state.wickPhase = "lit";
          state.flameBirth = 1.0;
          state.ambientBrightness = IGNITION_CONFIG.restingBrightness;
          state.currentLight = Math.max(state.currentLight, IGNITION_CONFIG.restingBrightness);
          state.laggedLight = state.currentLight;
          if (state.pageTurnState === "turning") {
            state.pageIndex = (state.pageIndex + 1) % PAGE_TURN_CONFIG.totalSpreads;
            state.pageTurnState = "idle";
            state.pageTurnProgress = 0.0;
            state.pageTurnCount += 1;
          }
          state.pageTurnCycleElapsed = 0.0;
        } else {
          ensureActiveThemeAssets();
        }
        recomputeInteractiveTargets(false);
        var postW = getActiveRenderWeights();
        renderWickEmberAndFlame(state.currentLight, state.flameBirth, state.ambientTime, computeOutcomeModulation(), postW);
        stepAndRenderBambooLeaves(0, state.ambientTime, isReducedMotionActive(), postW);
        applySceneLighting(state.laggedLight, state.currentReveal, state.flameBirth, state.mistTime, postW);
        syncDataAttributes();
        if (isAmbientRunning()) {
          ensureFrameScheduled();
        }
      };
      reducedMotionQuery.addEventListener("change", onReducedChange);
      cleanups.push(function () {
        reducedMotionQuery.removeEventListener("change", onReducedChange);
      });
    }

    // Visibility pause/resume (strictly zero catch-up burst on tab return)
    listen(doc, "visibilitychange", function () {
      state.tabHidden = doc.visibilityState === "hidden";
      if (state.tabHidden) {
        cancelScheduledFrame();
      } else {
        state.lastFrameTs = 0;
        if (isAmbientRunning()) {
          ensureFrameScheduled();
        }
      }
      syncDataAttributes();
    });

    function getSnapshot() {
      return {
        theme: state.theme,
        stage: state.theme === "light" ? (state.daylightReveal >= 0.88 ? "MORNING_FULL" : "MORNING_AMBIENT") : state.stage,
        wickPhase: state.theme === "light" ? "extinguished" : state.wickPhase,
        flameBirth: state.theme === "light" ? 0 : Number(state.flameBirth.toFixed(3)),
        ignitionElapsed: Number(state.ignitionElapsed.toFixed(3)),
        ambientBrightness: Number(state.ambientBrightness.toFixed(3)),
        interactionBrightness: Number(state.interactionBrightness.toFixed(3)),
        effectiveTargetBrightness: Number(state.effectiveTargetBrightness.toFixed(3)),
        currentLight: Number(state.currentLight.toFixed(3)),
        laggedLight: Number(state.laggedLight.toFixed(3)),
        daylightTarget: Number(state.daylightTarget.toFixed(3)),
        daylightReveal: Number(state.daylightReveal.toFixed(3)),
        morningRayStrength: Number(state.morningRayStrength.toFixed(3)),
        visibleDustMotes: state.visibleDustMotes,
        woodDeskRendered: state.woodDeskRendered,
        lifeResponse: Number(state.lifeResponse.toFixed(3)),
        heroResponseActive: state.heroResponseActive,
        breezeImpulse: Number(state.breezeImpulse.toFixed(3)),
        activeBambooLeaves: state.activeBambooLeaves,
        oilLeafPhase: oilLeaf.phase,
        oilLeafPos: { ox: Number(oilLeaf.ox.toFixed(1)), oy: Number(oilLeaf.oy.toFixed(1)) },
        oilLeafTouchCount: state.oilLeafTouchCount,
        activeRipples: oilRipples.length,
        totalRipplesSpawned: state.totalRipplesSpawned,
        emailRipplesSpawned: state.emailRipplesSpawned,
        heroRipplesSpawned: state.heroRipplesSpawned,
        pageIndex: state.pageIndex,
        pageTurnState: state.pageTurnState,
        pageTurnProgress: Number(state.pageTurnProgress.toFixed(3)),
        pageTurnCycleElapsed: Number(state.pageTurnCycleElapsed.toFixed(3)),
        pageTurnEligible: state.pageTurnEligible,
        pageTurnCount: state.pageTurnCount,
        pageTurnTriggeredAtLight: state.pageTurnTriggeredAtLight,
        turnStartElapsedLog: state.turnStartElapsedLog.slice(),
        bookLayersReady: bookLayers.ready,
        dayBookLayersReady: bookLayers.dayReady,
        darkDomMounted: darkDom.mounted,
        lightDomMounted: lightDom.mounted,
        darkBaseDecoded: darkDom.baseDecoded,
        lightBaseDecoded: lightDom.baseDecoded,
        transitionState: transition.mode,
        transitionSourceTheme: transition.sourceTheme,
        transitionTargetTheme: transition.targetTheme,
        transitionDirection: transition.direction,
        transitionProgress: Number(transition.progress.toFixed(4)),
        transitionElapsedSec: Number(transition.elapsedSec.toFixed(4)),
        transitionDurationSec: Number(transition.durationSec.toFixed(4)),
        transitionToken: transition.token,
        leadLeafLaunched: transition.leadLeafLaunched,
        transitionCleanupComplete: transition.cleanupComplete,
        transitionWeights: cloneWeights(getActiveRenderWeights()),
        lastTransitionError: state.lastTransitionError,
        prepareFailureCount: state.prepareFailureCount,
        ambientTime: Number(state.ambientTime.toFixed(4)),
        frameCount: state.frameCount,
        activeRafCount: state.rafId !== null ? 1 : 0,
        lastTipOffsetX: Number(state.lastTipOffsetX.toFixed(3)),
        lastFlameHeight: Number(state.lastFlameHeight.toFixed(3)),
        lastEmberGlow: Number(state.lastEmberGlow.toFixed(3)),
        activeParticles: particles.length,
        reducedMotion: isReducedMotionActive(),
        tabHidden: state.tabHidden,
        googlePreviewActive: isGooglePreviewActive(),
        emailNonSpaceLen: state.emailNonSpaceLen
      };
    }

    function destroy() {
      state.destroyed = true;
      transition.token += 1;
      clearPrepareTimeout();
      cancelScheduledFrame();
      rootEl.removeAttribute("data-auth-transition");
      rootEl.removeAttribute("data-auth-theme-target");
      clearInlineTransitionLayerStyles();
      if (state.inputDebounceTimer !== null) win.clearTimeout(state.inputDebounceTimer);
      if (state.blurDecayTimer !== null) win.clearTimeout(state.blurDecayTimer);
      if (state.bookLayerTimer !== null) win.clearTimeout(state.bookLayerTimer);
      if (themeObserver) themeObserver.disconnect();
      for (var c = 0; c < cleanups.length; c++) {
        cleanups[c]();
      }
      cleanups.length = 0;
      delete stage.dataset.motionMounted;
      if (activeController && activeController._stage === stage) {
        activeController = null;
      }
    }

    // Boot active theme ONLY (zero inactive-theme asset downloads)
    rootEl.classList.add("kl-auth-motion-ready");
    syncTheme(state.theme);

    activeController = {
      _stage: stage,
      getSnapshot: getSnapshot,
      syncTheme: syncTheme,
      requestThemeTransition: requestThemeTransition,
      recompute: function () { recomputeInteractiveTargets(false); },
      destroy: destroy
    };

    return activeController;
  }

  return {
    FLAME_TUNING: FLAME_TUNING,
    IGNITION_CONFIG: IGNITION_CONFIG,
    PAGE_TURN_CONFIG: PAGE_TURN_CONFIG,
    OIL_POOL: OIL_POOL,
    ASSET_PATHS: ASSET_PATHS,
    STACKED_BREAKPOINT_PX: STACKED_BREAKPOINT_PX,
    TRANSITION_STATES: TRANSITION_STATES,
    TRANSITION_CONFIG: TRANSITION_CONFIG,
    STABLE_DARK_WEIGHTS: STABLE_DARK_WEIGHTS,
    STABLE_LIGHT_WEIGHTS: STABLE_LIGHT_WEIGHTS,
    computeIgnitionState: computeIgnitionState,
    computeEmailBrightness: computeEmailBrightness,
    computeDaylightTargets: computeDaylightTargets,
    computeMorningRayStrength: computeMorningRayStrength,
    sampleSunbeamField: sampleSunbeamField,
    oilToStageCoords: oilToStageCoords,
    isPageTurnEligible: isPageTurnEligible,
    buildThemeAssetList: buildThemeAssetList,
    computeTransitionTargetWeights: computeTransitionTargetWeights,
    blendTransitionWeights: blendTransitionWeights,
    computeReversalDurationSec: computeReversalDurationSec,
    initAuthMotion: initAuthMotion,
    requestThemeTransition: function (nextTheme) {
      return activeController ? activeController.requestThemeTransition(nextTheme) : null;
    },
    getSnapshot: function () {
      return activeController ? activeController.getSnapshot() : null;
    }
  };
});
