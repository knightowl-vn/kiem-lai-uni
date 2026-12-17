/* ============================================================================
 * KIEM LAI UNIVERSE — UIUX-HOME06B.2 MOBILE & TABLET TOUCH CINEMA ENGINE
 * ============================================================================
 * Preserves locked HOME04 Mobile/Tablet touch-safe behavior:
 * - Native touch momentum ONLY (zero wheel/touch preventDefault interception,
 *   zero prototype URL scroll overrides)
 * - Generation-safe independent time-based timelines (TIMELINE_MS = 1000ms)
 * - Seam-aware adjacent departure re-arming (-72px resetIO + rearmDepartedScenes)
 * - Static -> Standard/Enhanced offscreen scene re-arm recovery
 * - Unified KiemLaiMediaPolicy (Save-Data & OS Reduced Motion enforced)
 * - Lazy single-active video (0 B video on initial Hero; landscape source on
 *   wide >= 900px coarse-pointer tablets only for touch-video-eligible scenes)
 * - bfcache pageshow recovery & AbortController-backed zero-leak destroy()
 * ============================================================================ */

(function (root, factory) {
  'use strict';
  if (typeof module === 'object' && typeof module.exports === 'object') {
    module.exports = factory();
  } else {
    root.KiemLaiMobileCinema = factory();
  }
})(typeof globalThis !== 'undefined' ? globalThis : typeof window !== 'undefined' ? window : this, function () {
  'use strict';

  const TIMELINE_MS = 1000;
  const SEAM_OVERLAP_PX = 72;
  const SNAP_MIN_DURATION_MS = 145;
  const SNAP_MAX_DURATION_MS = 205;
  const SNAP_TALL_TOLERANCE_PX = 24;
  const SNAP_JITTER_PX = 10;
  const SNAP_MICRO_SWIPE_PX = 18;
  const SNAP_VELOCITY_THRESHOLD_PX_MS = 0.22;
  const SNAP_HORIZONTAL_RATIO = 1.15;
  const SNAP_WHEEL_BURST_MIN_PX = 24;
  const SNAP_WHEEL_BURST_IDLE_MS = 65;
  const SNAP_WHEEL_BURST_TTL_MS = 450;
  const SNAP_PASSIVE_IDLE_MS = 110;

  function computeSnapDurationMs(distancePx, viewportHeight) {
    const vh = Math.max(320, Number(viewportHeight) || 844);
    const ratio = Math.min(1, Math.abs(Number(distancePx) || 0) / vh);
    return Math.round(Math.max(SNAP_MIN_DURATION_MS, Math.min(SNAP_MAX_DURATION_MS, 145 + ratio * 60)));
  }

  /**
   * Pure, deterministic target-scene resolver for Mobile (< 900px) micro-swipe,
   * wheel-burst, and release-to-snap completion (UIUX-HOME06C.2C-CLOSE08D.2).
   *
   * Guarantees:
   * - Tall scenes (> vh + 24px) never trap reading while viewport remains inside scene bounds
   *   and never get skipped over on a micro-swipe from the top of the tall scene.
   * - Footer never traps reading and clamps cleanly to maxScrollY.
   * - Small intentional upward/downward swipes (>= 18px vertical finger travel) advance or
   *   return exactly one ordinary scene immediately, even when native touch-slop absorbs scrollY.
   * - Accidental 0-9px jitter, horizontal swipes, and mid-gesture reversals stay on current scene.
   * - Bounded wheel bursts (>= 24px cumulative deltaY) advance/return one scene without
   *   preventDefault() interception or boundary bounce-back loops.
   */
  function resolveMobileSnapTarget(params) {
    const p = params || {};
    const metrics = Array.isArray(p.metrics) ? p.metrics : [];
    if (!metrics.length) return null;

    const currentY = Math.max(0, Number(p.currentY) || 0);
    const startY = Math.max(0, Number(p.startY !== undefined ? p.startY : currentY) || 0);
    const vh = Math.max(320, Number(p.viewportHeight) || 844);
    const maxScrollY = Math.max(0, Number(p.maxScrollY) || 0);
    const velocity = Number(p.velocityPxPerMs) || 0;
    const lastMoveDelta = Number(p.lastMoveDeltaPx) || 0;
    const source = p.source || 'touch';

    const hasFingerDeltaY = p.fingerDeltaY !== undefined && p.fingerDeltaY !== null;
    const fingerDeltaY = hasFingerDeltaY ? (Number(p.fingerDeltaY) || 0) : 0;
    const fingerDeltaX = Number(p.fingerDeltaX) || 0;
    const maxAbsX = Math.max(Math.abs(fingerDeltaX), Number(p.maxAbsX) || 0);
    const peakPosY = Math.max(0, Number(p.peakPosY) || 0);
    const peakNegY = Math.max(0, Number(p.peakNegY) || 0);
    const wheelBurstDeltaY = Number(p.wheelBurstDeltaY) || 0;
    const scrollDelta = currentY - startY;

    const effectiveDeltaY = hasFingerDeltaY
      ? (Math.sign(fingerDeltaY) === Math.sign(scrollDelta) && Math.abs(scrollDelta) > Math.abs(fingerDeltaY)
          ? scrollDelta
          : fingerDeltaY)
      : scrollDelta;

    function clampTarget(m) {
      if (!m) return null;
      const clampedTop = Math.min(Math.max(0, m.snapTop), maxScrollY);
      return clampedTop === m.snapTop ? m : Object.assign({}, m, { snapTop: clampedTop });
    }

    // 1. Tall-scene & Footer natural reading exceptions first (zero scroll traps)
    for (let i = 0; i < metrics.length; i++) {
      const m = metrics[i];
      if (m.isTall) {
        if (currentY > m.top + 8 && currentY < m.bottom - vh - 8) {
          return null;
        }
      }
      if (m.isFooter) {
        if (currentY >= m.snapTop - 2) {
          const intentionalExitUp =
            (source === 'touch' && effectiveDeltaY <= -SNAP_MICRO_SWIPE_PX && currentY <= m.snapTop + 24) ||
            (source === 'wheel-burst' && wheelBurstDeltaY <= -SNAP_WHEEL_BURST_MIN_PX && currentY <= m.snapTop + 24);
          if (!intentionalExitUp) {
            return null;
          }
        }
      }
    }

    // 2. Locate nearest boundary to currentY and starting anchor scene for startY
    let nearestIdx = 0;
    let nearestDist = Infinity;
    let startIdx = 0;
    let startDist = Infinity;
    for (let i = 0; i < metrics.length; i++) {
      const dCur = Math.abs(currentY - metrics[i].snapTop);
      if (dCur < nearestDist) {
        nearestDist = dCur;
        nearestIdx = i;
      }
      const dStart = Math.abs(startY - metrics[i].snapTop);
      if (dStart < startDist) {
        startDist = dStart;
        startIdx = i;
      }
    }

    // Mid-transition anchor: if gesture began between two scene boundaries (e.g. interrupting
    // an active snap), resolve directional step to the bounding pair so we never skip a scene.
    let stepNextIdx = Math.min(metrics.length - 1, startIdx + 1);
    let stepPrevIdx = Math.max(0, startIdx - 1);
    if (startDist > 24) {
      for (let i = 0; i < metrics.length - 1; i++) {
        if (startY > metrics[i].snapTop + 24 && startY < metrics[i + 1].snapTop - 24) {
          stepPrevIdx = i;
          stepNextIdx = i + 1;
          break;
        }
      }
    }

    const startScene = metrics[startIdx];

    // 3. Touch intent resolution (inspected BEFORE nearestDist <= 1.5 so touch-slop never suppresses micro-swipes)
    if (source === 'touch') {
      // 3a. Primarily horizontal swipe -> never navigate vertically
      if (maxAbsX >= 12 && maxAbsX > Math.abs(effectiveDeltaY) * SNAP_HORIZONTAL_RATIO) {
        return nearestDist > 1.5 ? clampTarget(metrics[startIdx]) : null;
      }

      // 3b. Accidental tiny tap / jitter (0-9px) -> stay on current scene
      if (Math.abs(effectiveDeltaY) < SNAP_JITTER_PX && Math.abs(velocity) < SNAP_VELOCITY_THRESHOLD_PX_MS) {
        return nearestDist > 1.5 ? clampTarget(metrics[startIdx]) : null;
      }

      // 3c. Tall-scene boundary guard: never jump over a tall scene from its top/bottom edge
      if (startScene && startScene.isTall) {
        if (effectiveDeltaY > 0) {
          if (currentY >= startScene.bottom - vh - 12) {
            return clampTarget(metrics[Math.min(metrics.length - 1, startIdx + 1)]);
          }
          return null;
        }
        if (effectiveDeltaY < 0) {
          if (currentY <= startScene.top + 12) {
            return clampTarget(metrics[Math.max(0, startIdx - 1)]);
          }
          return null;
        }
      }

      // 3d. Mid-gesture reversal detection (upward then pulled back downward, or vice versa)
      const reversedFromUp =
        (peakPosY >= SNAP_MICRO_SWIPE_PX && (lastMoveDelta <= -6 || effectiveDeltaY < Math.min(SNAP_MICRO_SWIPE_PX, peakPosY * 0.45)) && Math.abs(scrollDelta) < vh * 0.48) ||
        (effectiveDeltaY > 0 && lastMoveDelta <= -6 && Math.abs(scrollDelta) < vh * 0.48);
      const reversedFromDown =
        (peakNegY >= SNAP_MICRO_SWIPE_PX && (lastMoveDelta >= 6 || -effectiveDeltaY < Math.min(SNAP_MICRO_SWIPE_PX, peakNegY * 0.45)) && Math.abs(scrollDelta) < vh * 0.48) ||
        (effectiveDeltaY < 0 && lastMoveDelta >= 6 && Math.abs(scrollDelta) < vh * 0.48);

      if (reversedFromUp || reversedFromDown) {
        return nearestDist > 1.5 ? clampTarget(metrics[startIdx]) : null;
      }

      // 3e. Intentional upward micro-swipe -> advance exactly ONE ordinary scene (unless long fling already passed it)
      if (effectiveDeltaY >= SNAP_MICRO_SWIPE_PX || velocity >= SNAP_VELOCITY_THRESHOLD_PX_MS || (scrollDelta > 0 && currentY >= metrics[startIdx].snapTop + vh * 0.36)) {
        const nextMetric = metrics[stepNextIdx];
        if (stepNextIdx < metrics.length - 1 && currentY > nextMetric.snapTop + 84) {
          for (let j = stepNextIdx; j < metrics.length; j++) {
            if (metrics[j].snapTop >= currentY - 84) {
              return clampTarget(metrics[j]);
            }
          }
          return clampTarget(metrics[metrics.length - 1]);
        }
        const chosenUp = clampTarget(nextMetric);
        return chosenUp && Math.abs(chosenUp.snapTop - currentY) > 1.5 ? chosenUp : null;
      }

      // 3f. Intentional downward micro-swipe -> return exactly ONE ordinary scene
      if (effectiveDeltaY <= -SNAP_MICRO_SWIPE_PX || velocity <= -SNAP_VELOCITY_THRESHOLD_PX_MS || (scrollDelta < 0 && currentY <= metrics[startIdx].snapTop - vh * 0.36)) {
        const prevMetric = metrics[stepPrevIdx];
        if (stepPrevIdx > 0 && currentY < prevMetric.snapTop - 84) {
          for (let j = stepPrevIdx; j >= 0; j--) {
            if (metrics[j].snapTop <= currentY + 84) {
              return clampTarget(metrics[j]);
            }
          }
          return clampTarget(metrics[0]);
        }
        const chosenDown = clampTarget(prevMetric);
        return chosenDown && Math.abs(chosenDown.snapTop - currentY) > 1.5 ? chosenDown : null;
      }

      // 3g. Intermediate sub-threshold zone (10-17px, low velocity): align back to start scene if drifted
      return nearestDist > 1.5 ? clampTarget(metrics[startIdx]) : null;
    }

    // 4. Bounded wheel/trackpad burst (DevTools mobile emulation & desktop trackpads; ZERO wheel preventDefault)
    if (source === 'wheel-burst') {
      if (startScene && startScene.isTall) {
        if (wheelBurstDeltaY > 0) {
          if (currentY >= startScene.bottom - vh - 12) {
            return clampTarget(metrics[Math.min(metrics.length - 1, startIdx + 1)]);
          }
          return null;
        }
        if (wheelBurstDeltaY < 0) {
          if (currentY <= startScene.top + 12) {
            return clampTarget(metrics[Math.max(0, startIdx - 1)]);
          }
          return null;
        }
      }

      if (wheelBurstDeltaY >= SNAP_WHEEL_BURST_MIN_PX) {
        const chosenWheelUp = clampTarget(metrics[stepNextIdx]);
        return chosenWheelUp && Math.abs(chosenWheelUp.snapTop - currentY) > 1.5 ? chosenWheelUp : null;
      }
      if (wheelBurstDeltaY <= -SNAP_WHEEL_BURST_MIN_PX) {
        const chosenWheelDown = clampTarget(metrics[stepPrevIdx]);
        return chosenWheelDown && Math.abs(chosenWheelDown.snapTop - currentY) > 1.5 ? chosenWheelDown : null;
      }
      return nearestDist > 1.5 ? clampTarget(metrics[nearestIdx]) : null;
    }

    // 5. Passive non-touch idle fallback (only when drifted off boundary without an active wheel burst)
    if (nearestDist <= 1.5) return null;

    const passiveDir = Number(p.passiveDirection) || 0;
    if (passiveDir > 0) {
      for (let i = 0; i < metrics.length - 1; i++) {
        const a = metrics[i];
        const b = metrics[i + 1];
        if (currentY > a.snapTop && currentY < b.snapTop) {
          const span = Math.max(1, b.snapTop - a.snapTop);
          return clampTarget(((currentY - a.snapTop) / span >= 0.14) ? b : a);
        }
      }
    } else if (passiveDir < 0) {
      for (let i = 0; i < metrics.length - 1; i++) {
        const a = metrics[i];
        const b = metrics[i + 1];
        if (currentY > a.snapTop && currentY < b.snapTop) {
          const span = Math.max(1, b.snapTop - a.snapTop);
          return clampTarget(((b.snapTop - currentY) / span >= 0.14) ? a : b);
        }
      }
    }

    return clampTarget(metrics[nearestIdx]);
  }

  function resolveTouchVideoSrc(sc, viewportWidth) {
    if (!sc || typeof sc.getAttribute !== 'function') return null;
    const mobileSrc = sc.getAttribute('data-video-mobile');
    if (!mobileSrc) return null; // Guarantees 0 B initial Hero video and respects disallowed mobile slots
    if (Number(viewportWidth) >= 900) {
      return sc.getAttribute('data-video-desktop') || mobileSrc;
    }
    return mobileSrc;
  }

  function mountMobileCinema(options) {
    const opts = options || {};
    const d = opts.doc || (typeof document !== 'undefined' ? document : null);
    const w = opts.win || (typeof window !== 'undefined' ? window : null);
    if (!d || !w) return null;

    const scenes = Array.from(d.querySelectorAll('.kl-scene[data-scene-id]'));
    if (!scenes.length) return null;

    const ac = typeof AbortController === 'function' ? new AbortController() : null;
    const signal = ac ? ac.signal : undefined;
    const listenerOpts = signal ? { signal } : false;
    const passiveOpts = signal ? { passive: true, signal } : { passive: true };
    let destroyed = false;

    const policy = opts.mediaPolicy || w.KiemLaiMediaPolicy || null;

    function isReduced() {
      if (policy && typeof policy.isReducedMotion === 'function') return !!policy.isReducedMotion();
      if (d.documentElement && d.documentElement.getAttribute('data-reduced-motion') === 'true') return true;
      try {
        return !!(w.matchMedia && w.matchMedia('(prefers-reduced-motion: reduce)').matches);
      } catch (_err) {
        return false;
      }
    }

    function effectiveMediaMode() {
      return policy ? policy.getEffectiveMode() : (isReduced() ? 'static' : 'enhanced');
    }

    function canPlayVideo() {
      return !destroyed && (policy ? policy.canPlayVideo() : !isReduced());
    }

    let activeSceneId = opts.initialSceneId && scenes.some(function (s) { return s.id === opts.initialSceneId; })
      ? opts.initialSceneId
      : scenes[0].id;
    let activeVideoScene = null;
    let mediaToken = 0;
    let attachedVideoCount = 0;
    let autoplayBlockedCount = 0;
    let telemetryEnabled = typeof opts.onUpdate === 'function';

    const sceneMediaEls = new Map();
    const sceneVideoEls = new Map();
    const visRatios = new Map();
    const sceneStates = new Map();
    const sceneGen = new Map();
    const replayCounts = new Map();
    const timers = new Map();

    let parallaxRaf = 0;
    let settleTimer = 0;
    let bootMediaTimer = 0;
    let orientationTimer = 0;
    let mobileSnapEligible = false;
    let tallSceneIds = [];
    let cachedSceneMetrics = [];

    // Bounded Mobile micro-swipe & wheel-burst completion state (CLOSE08D.2)
    let isTouching = false;
    let touchInvalidated = false;
    let touchStartX = 0;
    let touchStartY = 0;
    let touchStartScrollY = 0;
    let lastTouchX = 0;
    let lastTouchY = 0;
    let lastTouchTime = 0;
    let touchPeakPosY = 0;
    let touchPeakNegY = 0;
    let touchMaxAbsX = 0;
    let lastMoveDeltaPx = 0;
    let recentVelocityPxPerMs = 0;
    let snapAnimRaf = 0;
    let snapAnimActive = false;
    let snapAnimTargetId = null;
    let snapAnimDirection = 0;
    let snapAnimReason = null;
    let snapAnimStartTime = 0;
    let snapAnimGen = 0;
    let passiveSnapTimer = 0;
    let wheelBurstTimer = 0;
    let wheelBurstDeltaY = 0;
    let wheelBurstStartY = 0;
    let wheelBurstLastTime = 0;
    let savedOverflowY = null;
    let overflowLocked = false;
    let lastObservedScrollY = Math.round(w.scrollY || 0);
    let lastPassiveDirection = 0;
    let suppressPassiveUntil = 0;

    function nowMs() {
      return (w.performance && typeof w.performance.now === 'function') ? w.performance.now() : Date.now();
    }

    function getMaxScrollY() {
      const vh = w.innerHeight || 844;
      const sh = d.documentElement ? (d.documentElement.scrollHeight || 0) : 0;
      return Math.max(0, sh - vh);
    }

    function isInteractiveOverlayOrInputActive() {
      if (typeof d.querySelector === 'function') {
        if (d.querySelector('#navbarNotificationsPanel:not([hidden]), #klMediaModeMenu:not([hidden]), .kl-navbar-drawer.is-open')) {
          return true;
        }
      }
      const ae = d.activeElement;
      if (ae && ae.tagName) {
        const tag = String(ae.tagName).toUpperCase();
        if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || ae.isContentEditable) {
          return true;
        }
      }
      return false;
    }

    function refreshSceneMetrics() {
      const vh = w.innerHeight || 844;
      const sy = w.scrollY || 0;
      const maxY = getMaxScrollY();
      const list = [];
      scenes.forEach(function (sc, idx) {
        const isFooter = !!(sc.classList && typeof sc.classList.contains === 'function' && sc.classList.contains('kl-scene--footer'));
        const isHero = idx === 0 || !!(sc.classList && typeof sc.classList.contains === 'function' && sc.classList.contains('kl-scene--hero'));
        const rect = typeof sc.getBoundingClientRect === 'function' ? sc.getBoundingClientRect() : null;
        const h = sc.offsetHeight || (rect ? rect.height : vh);
        const top = rect ? Math.round(rect.top + sy) : (idx * vh);
        const isTall = !isFooter && mobileSnapEligible && (h > (vh + SNAP_TALL_TOLERANCE_PX) || (sc.classList && typeof sc.classList.contains === 'function' && sc.classList.contains('kl-scene--pos-overflow-fallback')));
        const snapTop = isHero ? 0 : Math.min(Math.max(0, top), maxY);
        list.push({
          id: sc.id,
          el: sc,
          top,
          snapTop,
          bottom: top + Math.round(h),
          height: Math.round(h),
          isHero,
          isFooter,
          isTall
        });
      });
      cachedSceneMetrics = list;
      return list;
    }

    function unlockOverflowY() {
      if (!overflowLocked) return;
      overflowLocked = false;
      const root = d.documentElement;
      if (root && root.style) {
        root.style.overflowY = savedOverflowY !== null ? savedOverflowY : '';
      }
      savedOverflowY = null;
    }

    function lockOverflowYForOneCommit() {
      const root = d.documentElement;
      if (!root || !root.style || overflowLocked) return;
      savedOverflowY = root.style.overflowY;
      root.style.overflowY = 'hidden';
      overflowLocked = true;
    }

    function resetWheelBurst() {
      clearTimeout(wheelBurstTimer);
      wheelBurstTimer = 0;
      wheelBurstDeltaY = 0;
      wheelBurstLastTime = 0;
    }

    function cancelSnapAnimation() {
      unlockOverflowY();
      if (snapAnimRaf && typeof w.cancelAnimationFrame === 'function') {
        w.cancelAnimationFrame(snapAnimRaf);
      }
      snapAnimRaf = 0;
      snapAnimActive = false;
      snapAnimTargetId = null;
      snapAnimDirection = 0;
      snapAnimReason = null;
      snapAnimGen++;
      clearTimeout(passiveSnapTimer);
      passiveSnapTimer = 0;
    }

    function scrollToExact(y) {
      const clamped = Math.max(0, Math.min(getMaxScrollY(), Math.round(y)));
      if (typeof w.scrollTo === 'function') {
        try {
          w.scrollTo({ top: clamped, left: 0, behavior: 'instant' });
        } catch (_err) {
          w.scrollTo(0, clamped);
        }
      }
      lastObservedScrollY = clamped;
    }

    function animateSnapTo(targetMetric, reason) {
      if (destroyed || !mobileSnapEligible || !targetMetric) return;
      cancelSnapAnimation();
      const startPos = w.scrollY || 0;
      const targetPos = Math.max(0, Math.min(getMaxScrollY(), targetMetric.snapTop));
      const delta = targetPos - startPos;
      if (Math.abs(delta) <= 1.5) return;

      // Hold overflow-y: hidden across 1 compositor commit so Blink's compositor fling
      // is 100% terminated instead of coalesced away; always unlocked on frame 1 or touchstart/destroy.
      lockOverflowYForOneCommit();

      // Reduced Motion: single instant alignment with ZERO animated programmatic scrolling
      if (isReduced()) {
        const rmGen = ++snapAnimGen;
        suppressPassiveUntil = nowMs() + 260;
        scrollToExact(targetPos);
        if (targetMetric.id) activeSceneId = targetMetric.id;
        ensureVisibleScenesRevealed(reason || 'snap-reduced-instant');
        evaluatePrimaryScene();
        emitState({ lastEvent: 'snap-settled', lastSceneId: targetMetric.id });
        if (typeof w.requestAnimationFrame === 'function') {
          snapAnimRaf = w.requestAnimationFrame(function () {
            if (destroyed || isTouching || rmGen !== snapAnimGen) { unlockOverflowY(); snapAnimRaf = 0; return; }
            scrollToExact(targetPos);
            snapAnimRaf = w.requestAnimationFrame(function () {
              snapAnimRaf = 0;
              unlockOverflowY();
              if (destroyed || isTouching || rmGen !== snapAnimGen) return;
              scrollToExact(targetPos);
            });
          });
        } else {
          unlockOverflowY();
        }
        return;
      }

      scrollToExact(startPos);

      const durationMs = computeSnapDurationMs(delta, w.innerHeight || 844);
      const t0 = nowMs();
      const gen = ++snapAnimGen;
      snapAnimActive = true;
      snapAnimTargetId = targetMetric.id;
      snapAnimDirection = delta > 0 ? 1 : -1;
      snapAnimReason = reason || 'snap';
      snapAnimStartTime = t0;
      suppressPassiveUntil = t0 + durationMs + 220;
      let frameCount = 0;

      const step = function () {
        if (destroyed || !snapAnimActive || gen !== snapAnimGen) {
          unlockOverflowY();
          return;
        }
        frameCount++;
        // Unlock after 2nd frame once compositor commit has definitively canceled any pending fling
        if (frameCount === 2) {
          unlockOverflowY();
        }
        const elapsed = nowMs() - t0;
        const p = Math.min(1, Math.max(0, elapsed / durationMs));
        const eased = 1 - Math.pow(1 - p, 3); // decisive cubic ease-out
        const nextY = p >= 1 ? targetPos : (startPos + delta * eased);
        scrollToExact(nextY);
        if (p < 1 && typeof w.requestAnimationFrame === 'function') {
          snapAnimRaf = w.requestAnimationFrame(step);
        } else {
          unlockOverflowY();
          snapAnimRaf = 0;
          snapAnimActive = false;
          snapAnimTargetId = null;
          snapAnimDirection = 0;
          snapAnimReason = null;
          if (targetMetric.id) activeSceneId = targetMetric.id;
          if (effectiveMediaMode() !== 'static' && (w.innerWidth || 390) < 900) {
            updateSubtleParallax();
          }
          rearmDepartedScenes(activeSceneId);
          ensureVisibleScenesRevealed(reason || 'snap-settled');
          evaluatePrimaryScene();
          emitState({ lastEvent: 'snap-settled', lastSceneId: targetMetric.id });
        }
      };

      if (typeof w.requestAnimationFrame === 'function') {
        snapAnimRaf = w.requestAnimationFrame(step);
      } else {
        unlockOverflowY();
        scrollToExact(targetPos);
        snapAnimActive = false;
        snapAnimTargetId = null;
      }
    }

    function syncMobileSnapState() {
      const vw = w.innerWidth || 390;
      const vh = w.innerHeight || 844;
      mobileSnapEligible = vw < 900;
      const nextTall = [];
      scenes.forEach(function (sc) {
        const isFooter = sc.classList && typeof sc.classList.contains === 'function' && sc.classList.contains('kl-scene--footer');
        const h = sc.offsetHeight || (typeof sc.getBoundingClientRect === 'function' ? sc.getBoundingClientRect().height : 0);
        const isTall = !isFooter && mobileSnapEligible && h > (vh + SNAP_TALL_TOLERANCE_PX);
        if (isTall) {
          nextTall.push(sc.id);
          if (typeof sc.setAttribute === 'function') sc.setAttribute('data-scene-tall', 'true');
        } else if (typeof sc.removeAttribute === 'function') {
          sc.removeAttribute('data-scene-tall');
        }
      });
      tallSceneIds = nextTall;
      if (d.documentElement && typeof d.documentElement.setAttribute === 'function') {
        d.documentElement.setAttribute('data-mobile-snap', mobileSnapEligible ? 'true' : 'false');
      }
      if (mobileSnapEligible) {
        refreshSceneMetrics();
      } else {
        cancelSnapAnimation();
      }
    }

    scenes.forEach(function (sc) {
      sceneMediaEls.set(sc, typeof sc.querySelector === 'function' ? sc.querySelector('.kl-scene__media') : null);
      sceneVideoEls.set(sc, typeof sc.querySelector === 'function' ? sc.querySelector('video.kl-scene__video') : null);
      visRatios.set(sc, sc.id === activeSceneId ? 1 : 0);
      sceneStates.set(sc.id, 'waiting');
      sceneGen.set(sc.id, 0);
      replayCounts.set(sc.id, 0);
    });

    function getPlayingVideoCount() {
      let count = 0;
      sceneVideoEls.forEach(function (v) { if (v && !v.paused && !v.ended) count++; });
      return count;
    }

    // -------------------------------------------------------------------------
    // A. GENERATION-SAFE INDEPENDENT TIME-BASED TIMELINES (1000ms)
    // -------------------------------------------------------------------------
    function settleAllImmediately(reason) {
      scenes.forEach(function (sc) {
        clearTimeout(timers.get(sc.id));
        sceneGen.set(sc.id, (sceneGen.get(sc.id) || 0) + 1);
        sc.classList.remove('is-waiting', 'is-animating', 'is-holding');
        sceneStates.set(sc.id, 'settled');
      });
      emitState({ lastEvent: reason || 'settled-static' });
    }

    function triggerSceneEntrance(sc, reason, skipReflow) {
      if (destroyed || !sc) return;
      if (effectiveMediaMode() === 'static') {
        clearTimeout(timers.get(sc.id));
        sceneGen.set(sc.id, (sceneGen.get(sc.id) || 0) + 1);
        sc.classList.remove('is-waiting', 'is-animating', 'is-holding');
        sceneStates.set(sc.id, 'settled');
        emitState({ lastEvent: reason || 'static-instant', lastSceneId: sc.id });
        return;
      }

      clearTimeout(timers.get(sc.id));
      const gen = (sceneGen.get(sc.id) || 0) + 1;
      sceneGen.set(sc.id, gen);

      const wasAnimating = sc.classList.contains('is-animating');
      sc.classList.remove('is-waiting', 'is-holding');
      if (wasAnimating && !skipReflow) {
        sc.classList.remove('is-animating');
        void sc.offsetWidth;
      }
      sc.classList.add('is-animating');
      if (w.KiemLaiHomeTextMotion && typeof w.KiemLaiHomeTextMotion.activateScene === 'function') {
        w.KiemLaiHomeTextMotion.activateScene(sc, 'mobile');
      }
      sceneStates.set(sc.id, 'animating');
      replayCounts.set(sc.id, (replayCounts.get(sc.id) || 0) + 1);

      emitState({
        lastEvent: reason || 'viewport-entry',
        lastSceneId: sc.id,
        timelineDuration: TIMELINE_MS
      });

      const tid = setTimeout(function () {
        if (destroyed || sceneGen.get(sc.id) !== gen) return;
        sc.classList.remove('is-animating');
        if (effectiveMediaMode() !== 'static') sc.classList.add('is-holding');
        sceneStates.set(sc.id, 'settled');
        emitState({ lastEvent: 'timeline-completed', lastSceneId: sc.id });
      }, TIMELINE_MS);
      timers.set(sc.id, tid);
    }

    function resetSceneForReplay(sc) {
      if (destroyed || !sc || effectiveMediaMode() === 'static') return;
      if (d.activeElement && typeof sc.contains === 'function' && sc.contains(d.activeElement)) return;
      clearTimeout(timers.get(sc.id));
      sceneGen.set(sc.id, (sceneGen.get(sc.id) || 0) + 1);
      sc.classList.remove('is-animating', 'is-holding');
      sc.classList.add('is-waiting');
      if (w.KiemLaiHomeTextMotion && typeof w.KiemLaiHomeTextMotion.deactivateScene === 'function') {
        w.KiemLaiHomeTextMotion.deactivateScene(sc);
      }
      sceneStates.set(sc.id, 'waiting');
    }

    function rearmDepartedScenes(keepSceneId) {
      if (destroyed || effectiveMediaMode() === 'static') return;
      const vh = w.innerHeight || 844;
      scenes.forEach(function (sc) {
        if (sc.id === keepSceneId) return;
        if (sceneStates.get(sc.id) === 'waiting') return;
        const rect = sc.getBoundingClientRect();
        if (rect.bottom <= SEAM_OVERLAP_PX || rect.top >= vh - SEAM_OVERLAP_PX) {
          resetSceneForReplay(sc);
        }
      });
    }

    function ensureVisibleScenesRevealed(reason) {
      if (destroyed || effectiveMediaMode() === 'static') return;
      const vh = w.innerHeight || 844;
      scenes.forEach(function (sc) {
        if (sceneStates.get(sc.id) !== 'waiting') return;
        const rect = sc.getBoundingClientRect();
        if (rect.top < vh * 0.84 && rect.bottom > vh * 0.16) {
          triggerSceneEntrance(sc, reason || 'failsafe-visible', true);
        }
      });
    }

    const IO = w.IntersectionObserver || (typeof IntersectionObserver !== 'undefined' ? IntersectionObserver : null);
    const entryIO = IO ? new IO(function (entries) {
      if (destroyed) return;
      entries.forEach(function (entry) {
        const sc = entry.target;
        if (entry.isIntersecting && entry.intersectionRatio >= 0.12) {
          if (sceneStates.get(sc.id) === 'waiting') {
            triggerSceneEntrance(sc, 'viewport-entry', true);
          }
        }
      });
    }, { threshold: [0.12, 0.25, 0.40] }) : null;

    const resetIO = IO ? new IO(function (entries) {
      if (destroyed) return;
      entries.forEach(function (entry) {
        const sc = entry.target;
        if (!entry.isIntersecting && entry.intersectionRatio === 0) {
          if (sc.id !== activeSceneId && sceneStates.get(sc.id) !== 'waiting') {
            resetSceneForReplay(sc);
          }
        }
      });
    }, { rootMargin: '-' + SEAM_OVERLAP_PX + 'px 0px -' + SEAM_OVERLAP_PX + 'px 0px', threshold: 0 }) : null;

    // -------------------------------------------------------------------------
    // B. SINGLE-ACTIVE-VIDEO LIFECYCLE (LAZY ATTACH + POSTER CONTINUITY)
    // -------------------------------------------------------------------------
    function pauseAllVideosExcept(keepScene) {
      scenes.forEach(function (sc) {
        if (sc === keepScene) return;
        const v = sceneVideoEls.get(sc);
        sc.classList.remove('is-video-ready');
        if (v) {
          v.oncanplay = null;
          v.onplaying = null;
          v.onerror = null;
          if (!v.paused) { try { v.pause(); } catch (_err) {} }
        }
      });
    }

    function evaluatePrimaryScene() {
      if (destroyed) return;
      let bestScene = scenes[0];
      let bestRatio = -1;
      let bestVideoScene = null;
      let bestVideoScore = 0.35;
      const vw = w.innerWidth || 390;

      scenes.forEach(function (sc) {
        const r = visRatios.get(sc) || 0;
        if (r > bestRatio) {
          bestRatio = r;
          bestScene = sc;
        }
        if (resolveTouchVideoSrc(sc, vw)) {
          const score = r + (sc === activeVideoScene ? 0.12 : 0);
          if (r >= 0.30 && score > bestVideoScore) {
            bestVideoScore = score;
            bestVideoScene = sc;
          }
        }
      });

      const prevActiveId = activeSceneId;
      if (bestScene && bestRatio > 0) activeSceneId = bestScene.id;

      if (bestScene && prevActiveId !== activeSceneId) {
        rearmDepartedScenes(activeSceneId);
      }

      if (!canPlayVideo() || !bestVideoScene) {
        if (activeVideoScene) {
          activeVideoScene = null;
          pauseAllVideosExcept(null);
          emitState();
        } else if (prevActiveId !== activeSceneId) {
          emitState();
        }
        return;
      }

      const desiredSrc = resolveTouchVideoSrc(bestVideoScene, vw);
      const v = sceneVideoEls.get(bestVideoScene);
      if (!desiredSrc || !v) return;

      if (bestVideoScene === activeVideoScene && v.getAttribute('src') === desiredSrc) {
        if (v.paused && typeof v.play === 'function') {
          const pp = v.play();
          if (pp && typeof pp.catch === 'function') pp.catch(function () { autoplayBlockedCount++; });
        }
        if (prevActiveId !== activeSceneId) emitState();
        return;
      }

      activeVideoScene = bestVideoScene;
      const token = ++mediaToken;
      pauseAllVideosExcept(bestVideoScene);

      if (v.getAttribute('src') !== desiredSrc) {
        bestVideoScene.classList.remove('is-video-ready');
        v.setAttribute('src', desiredSrc);
        attachedVideoCount++;
      }

      const revealVideo = function () {
        if (destroyed || token !== mediaToken || activeVideoScene !== bestVideoScene || !canPlayVideo()) return;
        bestVideoScene.classList.add('is-video-ready');
        emitState({ lastEvent: 'video-playing', lastSceneId: bestVideoScene.id });
      };

      v.oncanplay = revealVideo;
      v.onplaying = revealVideo;
      v.onerror = function () { bestVideoScene.classList.remove('is-video-ready'); };

      if (typeof v.play === 'function') {
        const playPromise = v.play();
        if (playPromise && typeof playPromise.then === 'function') {
          playPromise
            .then(function () { if (v.readyState >= 2) revealVideo(); })
            .catch(function () {
              autoplayBlockedCount++;
              bestVideoScene.classList.remove('is-video-ready');
              emitState({ lastEvent: 'autoplay-fallback-poster', lastSceneId: bestVideoScene.id });
            });
        }
      }
      emitState();
    }

    const mediaIO = IO ? new IO(function (entries) {
      if (destroyed) return;
      entries.forEach(function (entry) { visRatios.set(entry.target, entry.intersectionRatio); });
      evaluatePrimaryScene();
    }, { threshold: [0, 0.08, 0.18, 0.30, 0.45, 0.65, 0.85] }) : null;

    // -------------------------------------------------------------------------
    // C. SUBTLE PASSIVE VERTICAL DEPTH PARALLAX (MAX +-14px, < 900px ONLY)
    // -------------------------------------------------------------------------
    function clearParallaxTransforms() {
      sceneMediaEls.forEach(function (m) {
        if (m && m.style && m.style.transform) m.style.transform = '';
      });
    }

    function updateSubtleParallax() {
      parallaxRaf = 0;
      if (destroyed || effectiveMediaMode() === 'static' || (w.innerWidth || 390) >= 900) {
        clearParallaxTransforms();
        return;
      }
      const vh = w.innerHeight || 844;
      scenes.forEach(function (sc) {
        const m = sceneMediaEls.get(sc);
        if (!m || !m.style) return;
        const rect = sc.getBoundingClientRect();
        if (rect.bottom < -40 || rect.top > vh + 40) return;
        const centerOffset = (rect.top + rect.height * 0.5 - vh * 0.5) / vh;
        const shiftY = Math.max(-14, Math.min(14, Math.round(centerOffset * -14 * 10) / 10));
        m.style.transform = 'translate3d(0,' + shiftY + 'px,0)';
      });
    }

    // -------------------------------------------------------------------------
    // D. ABORTCONTROLLER-MANAGED BINDINGS
    // -------------------------------------------------------------------------
    scenes.forEach(function (sc) {
      if (typeof sc.addEventListener === 'function') {
        sc.addEventListener('focusin', function () {
          if (sceneStates.get(sc.id) === 'waiting') triggerSceneEntrance(sc, 'keyboard-focus', true);
        }, listenerOpts);
      }
    });

    // Passive touch tracking for low-distance micro-swipe navigation (ZERO preventDefault!)
    function onTouchStart(ev) {
      if (destroyed || !mobileSnapEligible) return;
      cancelSnapAnimation();
      resetWheelBurst();
      if (!ev || !ev.touches || ev.touches.length !== 1) {
        // Multi-touch (pinch/zoom): invalidate gesture so finger lifts never trigger scene snaps
        isTouching = false;
        touchInvalidated = true;
        return;
      }
      if (isInteractiveOverlayOrInputActive()) {
        isTouching = false;
        touchInvalidated = true;
        return;
      }
      isTouching = true;
      touchInvalidated = false;
      touchStartX = Number(ev.touches[0].clientX) || 0;
      touchStartY = Number(ev.touches[0].clientY) || 0;
      touchStartScrollY = w.scrollY || 0;
      lastTouchX = touchStartX;
      lastTouchY = touchStartY;
      lastTouchTime = nowMs();
      touchPeakPosY = 0;
      touchPeakNegY = 0;
      touchMaxAbsX = 0;
      lastMoveDeltaPx = 0;
      recentVelocityPxPerMs = 0;
      refreshSceneMetrics();
    }

    function onTouchMove(ev) {
      if (destroyed || !isTouching) return;
      if (!ev || !ev.touches || ev.touches.length !== 1) {
        isTouching = false;
        touchInvalidated = true;
        return;
      }
      const cx = Number(ev.touches[0].clientX) || 0;
      const cy = Number(ev.touches[0].clientY) || 0;
      const t = nowMs();
      const dy = lastTouchY - cy; // positive when finger moves UP (scrolling down page)
      const totalFingerY = touchStartY - cy;
      const totalAbsX = Math.abs(cx - touchStartX);
      if (totalFingerY > touchPeakPosY) touchPeakPosY = totalFingerY;
      if (-totalFingerY > touchPeakNegY) touchPeakNegY = -totalFingerY;
      if (totalAbsX > touchMaxAbsX) touchMaxAbsX = totalAbsX;
      const dt = Math.max(1, t - lastTouchTime);
      if (Math.abs(dy) >= 0.5) {
        lastMoveDeltaPx = dy;
        const instantV = dy / dt;
        recentVelocityPxPerMs = recentVelocityPxPerMs * 0.45 + instantV * 0.55;
      }
      lastTouchX = cx;
      lastTouchY = cy;
      lastTouchTime = t;
    }

    function onTouchCancel() {
      const wasTouching = isTouching;
      isTouching = false;
      touchInvalidated = true;
      lastMoveDeltaPx = 0;
      recentVelocityPxPerMs = 0;
      lastPassiveDirection = 0;
      // Canceled gestures must NEVER advance to another scene; if native scroll drifted slightly
      // off an ordinary starting scene before cancellation, gently re-align back to that same scene.
      if (!destroyed && wasTouching && mobileSnapEligible && !isInteractiveOverlayOrInputActive()) {
        const metrics = cachedSceneMetrics.length ? cachedSceneMetrics : refreshSceneMetrics();
        if (metrics.length) {
          let startIdx = 0;
          let startDist = Infinity;
          for (let i = 0; i < metrics.length; i++) {
            const d0 = Math.abs(touchStartScrollY - metrics[i].snapTop);
            if (d0 < startDist) {
              startDist = d0;
              startIdx = i;
            }
          }
          const startScene = metrics[startIdx];
          const curY = w.scrollY || 0;
          const vh = w.innerHeight || 844;
          if (startScene && !startScene.isTall && !startScene.isFooter) {
            const drift = Math.abs(curY - startScene.snapTop);
            if (drift > 1.5 && drift < vh * 0.45) {
              animateSnapTo(startScene, 'touch-cancel-realign');
            }
          }
        }
      }
    }

    function onTouchEnd(ev) {
      if (destroyed || !isTouching) return;
      if (ev && ev.touches && ev.touches.length > 0) return;
      isTouching = false;
      if (touchInvalidated || !mobileSnapEligible || isInteractiveOverlayOrInputActive()) {
        touchInvalidated = false;
        return;
      }
      const t = nowMs();
      // Decay velocity if finger paused briefly before releasing, while preserving displacement intent
      const pauseMs = t - lastTouchTime;
      const effectiveVel = pauseMs > 70 ? 0 : recentVelocityPxPerMs;
      const fingerDeltaY = touchStartY - lastTouchY;
      const fingerDeltaX = touchStartX - lastTouchX;
      const metrics = cachedSceneMetrics.length ? cachedSceneMetrics : refreshSceneMetrics();
      const target = resolveMobileSnapTarget({
        metrics,
        currentY: w.scrollY || 0,
        startY: touchStartScrollY,
        viewportHeight: w.innerHeight || 844,
        maxScrollY: getMaxScrollY(),
        velocityPxPerMs: effectiveVel,
        lastMoveDeltaPx,
        fingerDeltaY,
        fingerDeltaX,
        peakPosY: touchPeakPosY,
        peakNegY: touchPeakNegY,
        maxAbsX: touchMaxAbsX,
        source: 'touch'
      });
      if (target) {
        animateSnapTo(target, 'touch-release-snap');
      }
    }

    w.addEventListener('touchstart', onTouchStart, passiveOpts);
    w.addEventListener('touchmove', onTouchMove, passiveOpts);
    w.addEventListener('touchend', onTouchEnd, passiveOpts);
    w.addEventListener('touchcancel', onTouchCancel, passiveOpts);

    // Passive wheel burst & key handling (NEVER call preventDefault() on Mobile!)
    w.addEventListener('wheel', function (ev) {
      if (destroyed || !mobileSnapEligible || isInteractiveOverlayOrInputActive()) return;
      if (!ev || typeof ev.deltaY !== 'number' || ev.deltaY === 0) return;
      const dir = ev.deltaY > 0 ? 1 : -1;
      const t = nowMs();

      // Suppress trailing same-direction trackpad inertia ticks during an active wheel-burst snap
      // so one logical burst never double-advances; opposite-direction or non-wheel animations cancel immediately.
      if (snapAnimActive) {
        if (snapAnimReason === 'wheel-burst' && dir === snapAnimDirection && (t - snapAnimStartTime) < 220) {
          return;
        }
        cancelSnapAnimation();
        resetWheelBurst();
      }

      if (wheelBurstDeltaY === 0 || (t - wheelBurstLastTime) > SNAP_WHEEL_BURST_TTL_MS || Math.sign(ev.deltaY) !== Math.sign(wheelBurstDeltaY)) {
        wheelBurstStartY = w.scrollY || 0;
        wheelBurstDeltaY = 0;
      }
      wheelBurstDeltaY = Math.max(-1200, Math.min(1200, wheelBurstDeltaY + ev.deltaY));
      wheelBurstLastTime = t;
      lastPassiveDirection = dir;

      clearTimeout(passiveSnapTimer);
      passiveSnapTimer = 0;
      clearTimeout(wheelBurstTimer);
      const waitMs = Math.abs(wheelBurstDeltaY) >= SNAP_WHEEL_BURST_MIN_PX ? SNAP_WHEEL_BURST_IDLE_MS : SNAP_PASSIVE_IDLE_MS;
      wheelBurstTimer = setTimeout(function () {
        wheelBurstTimer = 0;
        const burstDelta = wheelBurstDeltaY;
        const burstStartY = wheelBurstStartY;
        wheelBurstDeltaY = 0;
        if (destroyed || !mobileSnapEligible || isTouching || snapAnimActive || isInteractiveOverlayOrInputActive()) return;
        const metrics = refreshSceneMetrics();
        const target = resolveMobileSnapTarget({
          metrics,
          currentY: w.scrollY || 0,
          startY: burstStartY,
          viewportHeight: w.innerHeight || 844,
          maxScrollY: getMaxScrollY(),
          wheelBurstDeltaY: burstDelta,
          source: 'wheel-burst'
        });
        if (target) {
          animateSnapTo(target, 'wheel-burst');
        }
      }, waitMs);
    }, passiveOpts);

    w.addEventListener('keydown', function (ev) {
      if (destroyed || !mobileSnapEligible) return;
      const k = ev && ev.key;
      if (k === 'ArrowDown' || k === 'ArrowUp' || k === 'PageDown' || k === 'PageUp' || k === 'Home' || k === 'End' || k === ' ') {
        cancelSnapAnimation();
        resetWheelBurst();
        suppressPassiveUntil = nowMs() + 500;
      }
    }, passiveOpts);

    w.addEventListener('scroll', function () {
      if (destroyed) return;
      const curY = w.scrollY || 0;
      if (!snapAnimActive && !isTouching && curY !== lastObservedScrollY) {
        lastPassiveDirection = curY > lastObservedScrollY ? 1 : -1;
      }
      lastObservedScrollY = curY;
      if (!parallaxRaf && effectiveMediaMode() !== 'static' && (w.innerWidth || 390) < 900 && typeof w.requestAnimationFrame === 'function') {
        parallaxRaf = w.requestAnimationFrame(updateSubtleParallax);
      }
      clearTimeout(settleTimer);
      settleTimer = setTimeout(function () {
        if (destroyed) return;
        rearmDepartedScenes(activeSceneId);
        ensureVisibleScenesRevealed('scroll-settle');
        evaluatePrimaryScene();
      }, 150);

      // Passive non-touch idle settle fallback when no wheel-burst timer is active
      if (mobileSnapEligible && !isTouching && !snapAnimActive && !wheelBurstTimer && nowMs() >= suppressPassiveUntil && !isInteractiveOverlayOrInputActive()) {
        clearTimeout(passiveSnapTimer);
        passiveSnapTimer = setTimeout(function () {
          passiveSnapTimer = 0;
          if (destroyed || !mobileSnapEligible || isTouching || snapAnimActive || wheelBurstTimer || nowMs() < suppressPassiveUntil || isInteractiveOverlayOrInputActive()) return;
          const metrics = refreshSceneMetrics();
          const target = resolveMobileSnapTarget({
            metrics,
            currentY: w.scrollY || 0,
            startY: w.scrollY || 0,
            viewportHeight: w.innerHeight || 844,
            maxScrollY: getMaxScrollY(),
            passiveDirection: lastPassiveDirection,
            source: 'passive-idle'
          });
          if (target) {
            animateSnapTo(target, 'passive-idle-snap');
          }
        }, SNAP_PASSIVE_IDLE_MS);
      }
    }, passiveOpts);

    const onOrientationOrResize = function () {
      clearTimeout(orientationTimer);
      orientationTimer = setTimeout(function () {
        if (destroyed) return;
        syncMobileSnapState();
        if ((w.innerWidth || 390) >= 900) clearParallaxTransforms();
        else if (effectiveMediaMode() !== 'static') updateSubtleParallax();
        ensureVisibleScenesRevealed('orientation-change');
        evaluatePrimaryScene();
      }, 140);
    };
    w.addEventListener('orientationchange', onOrientationOrResize, passiveOpts);
    w.addEventListener('resize', onOrientationOrResize, passiveOpts);

    if (typeof d.querySelectorAll === 'function') {
      d.querySelectorAll('[data-scroll-to]').forEach(function (el) {
        el.addEventListener('click', function (e) {
          if (e && typeof e.preventDefault === 'function') e.preventDefault();
          const target = typeof d.getElementById === 'function' ? d.getElementById(el.getAttribute('data-scroll-to')) : null;
          if (!target) return;
          if (mobileSnapEligible) {
            const metrics = refreshSceneMetrics();
            const found = metrics.find(function (m) { return m.id === target.id; });
            if (found) {
              animateSnapTo(found, 'cta-scroll-to');
              return;
            }
          }
          if (typeof target.scrollIntoView !== 'function') return;
          target.scrollIntoView({
            behavior: effectiveMediaMode() === 'static' ? 'auto' : 'smooth',
            block: 'start'
          });
        }, listenerOpts);
      });
    }

    if (typeof d.addEventListener === 'function') {
      d.addEventListener('visibilitychange', function () {
        if (d.hidden) {
          pauseAllVideosExcept(null);
          emitState({ lastEvent: 'tab-hidden-pause' });
        } else {
          activeVideoScene = null;
          evaluatePrimaryScene();
        }
      }, listenerOpts);
    }

    w.addEventListener('pageshow', function (e) {
      if (destroyed) return;
      if (e && e.persisted) {
        ensureVisibleScenesRevealed('bfcache-pageshow');
        activeVideoScene = null;
        evaluatePrimaryScene();
      }
    }, listenerOpts);

    w.addEventListener('kl:mediapolicychange', function (e) {
      const prevEff = e && e.detail ? e.detail.prevEffective : null;
      const nextEff = effectiveMediaMode();
      if (nextEff === 'static') {
        pauseAllVideosExcept(null);
        activeVideoScene = null;
        settleAllImmediately('mode-static');
        clearParallaxTransforms();
      } else {
        updateSubtleParallax();
        if (prevEff === 'static') rearmDepartedScenes(activeSceneId);
        ensureVisibleScenesRevealed('mode-' + nextEff);
        activeVideoScene = null;
        evaluatePrimaryScene();
      }
      emitState({ lastEvent: 'media-mode-' + nextEff });
    }, listenerOpts);

    function replayScene(sceneId) {
      const target = typeof d.getElementById === 'function'
        ? d.getElementById(sceneId || activeSceneId)
        : null;
      if (target) triggerSceneEntrance(target, 'manual-replay', false);
    }

    function getState(stateOpts) {
      const includeLayout = !!(stateOpts && stateOpts.includeLayoutMetrics);
      const st = {
        mode: 'mobile',
        scrollVariant: 'native',
        mobileSnapEligible,
        snapAnimating: snapAnimActive,
        snapTargetId: snapAnimTargetId,
        tallSceneIds: tallSceneIds.slice(),
        requestedMediaMode: policy ? policy.getRequestedMode() : 'enhanced',
        effectiveMediaMode: effectiveMediaMode(),
        mediaReason: policy ? policy.getReason() : 'capable-default',
        saveDataActive: policy ? policy.isSaveDataActive() : false,
        activeSceneId,
        activeVideoId: activeVideoScene ? activeVideoScene.id : null,
        playingVideos: getPlayingVideoCount(),
        attachedVideos: attachedVideoCount,
        autoplayBlockedCount,
        timelineMs: TIMELINE_MS,
        scrollY: Math.round(w.scrollY || 0),
        sceneStates: Object.fromEntries(sceneStates.entries()),
        replayCounts: Object.fromEntries(replayCounts.entries()),
        reduced: isReduced()
      };
      if (includeLayout) {
        st.horizontalOverflow = d.documentElement ? d.documentElement.scrollWidth > (w.innerWidth || 390) : false;
        st.viewport = { width: w.innerWidth || 390, height: w.innerHeight || 844 };
      }
      return st;
    }

    function emitState(extra) {
      if (destroyed || !telemetryEnabled) return;
      const st = Object.assign(getState({ includeLayoutMetrics: true }), extra || {});
      if (typeof opts.onUpdate === 'function') opts.onUpdate(st);
      if (typeof w.dispatchEvent === 'function') {
        try {
          const Ctor = typeof w.CustomEvent === 'function' ? w.CustomEvent : (typeof CustomEvent === 'function' ? CustomEvent : null);
          if (Ctor) w.dispatchEvent(new Ctor('kl:mobilecinemastate', { detail: st }));
        } catch (_err) {}
      }
    }

    // -------------------------------------------------------------------------
    // E. BOOT (NATIVE SCROLL DEFAULT)
    // -------------------------------------------------------------------------
    if (d.documentElement) {
      d.documentElement.setAttribute('data-scroll-variant', 'native');
    }
    syncMobileSnapState();
    if (policy && typeof policy.syncControls === 'function') policy.syncControls();

    if ((opts.preservePosition || (activeSceneId && activeSceneId !== 'sceneHero')) && typeof d.getElementById === 'function') {
      const targetEl = d.getElementById(activeSceneId);
      if (targetEl && typeof targetEl.scrollIntoView === 'function') {
        targetEl.scrollIntoView({ behavior: 'auto', block: 'start' });
      }
    }

    const initialEff = effectiveMediaMode();
    const bootVh = w.innerHeight || 844;
    scenes.forEach(function (sc, idx) {
      sc.classList.remove('is-waiting', 'is-animating', 'is-holding', 'is-video-ready');
      if (entryIO) entryIO.observe(sc);
      if (resetIO) resetIO.observe(sc);
      if (mediaIO) mediaIO.observe(sc);
      if (initialEff === 'static') {
        sceneStates.set(sc.id, 'settled');
      } else if (opts.preservePosition && sc.id === activeSceneId) {
        sc.classList.add('is-holding');
        sceneStates.set(sc.id, 'settled');
      } else if (!opts.preservePosition && idx === 0 && activeSceneId === 'sceneHero') {
        triggerSceneEntrance(sc, 'initial-hero', true);
      } else {
        const rect = sc.getBoundingClientRect();
        if (rect.top < bootVh * 0.85 && rect.bottom > bootVh * 0.15) {
          triggerSceneEntrance(sc, 'initial-visible', true);
        } else {
          sc.classList.add('is-waiting');
          sceneStates.set(sc.id, 'waiting');
        }
      }
    });

    if (initialEff !== 'static' && (w.innerWidth || 390) < 900 && typeof w.requestAnimationFrame === 'function') {
      parallaxRaf = w.requestAnimationFrame(updateSubtleParallax);
    }
    bootMediaTimer = setTimeout(function () { evaluatePrimaryScene(); }, 250);

    function destroy() {
      if (destroyed) return activeSceneId;
      const lastSceneId = activeSceneId;
      destroyed = true;

      cancelSnapAnimation();
      resetWheelBurst();
      isTouching = false;
      touchInvalidated = false;
      if (ac) ac.abort();
      if (entryIO) entryIO.disconnect();
      if (resetIO) resetIO.disconnect();
      if (mediaIO) mediaIO.disconnect();

      if (parallaxRaf && typeof w.cancelAnimationFrame === 'function') {
        w.cancelAnimationFrame(parallaxRaf);
        parallaxRaf = 0;
      }
      clearTimeout(settleTimer);
      clearTimeout(bootMediaTimer);
      clearTimeout(orientationTimer);
      timers.forEach(function (t) { clearTimeout(t); });
      timers.clear();

      clearParallaxTransforms();
      mediaToken++;
      activeVideoScene = null;
      scenes.forEach(function (sc) {
        sceneGen.set(sc.id, (sceneGen.get(sc.id) || 0) + 1);
        sc.classList.remove('is-waiting', 'is-animating', 'is-holding', 'is-video-ready');
        if (w.KiemLaiHomeTextMotion && typeof w.KiemLaiHomeTextMotion.deactivateScene === 'function') {
          w.KiemLaiHomeTextMotion.deactivateScene(sc);
        }
        const v = sceneVideoEls.get(sc);
        if (v) {
          v.oncanplay = null;
          v.onplaying = null;
          v.onerror = null;
          try { if (typeof v.pause === 'function') v.pause(); } catch (_err) {}
          if (v.getAttribute('src')) {
            v.removeAttribute('src');
            try { if (typeof v.load === 'function') v.load(); } catch (_err) {}
          }
        }
      });

      if (d.documentElement) {
        d.documentElement.removeAttribute('data-scroll-variant');
        d.documentElement.removeAttribute('data-mobile-snap');
      }
      scenes.forEach(function (sc) {
        if (typeof sc.removeAttribute === 'function') sc.removeAttribute('data-scene-tall');
      });
      return lastSceneId;
    }

    return {
      mode: 'mobile',
      replayScene,
      getState,
      getActiveSceneId: function () { return activeSceneId; },
      destroy
    };
  }

  return {
    TIMELINE_MS,
    SEAM_OVERLAP_PX,
    SNAP_MIN_DURATION_MS,
    SNAP_MAX_DURATION_MS,
    SNAP_JITTER_PX,
    SNAP_MICRO_SWIPE_PX,
    SNAP_WHEEL_BURST_MIN_PX,
    computeSnapDurationMs,
    resolveMobileSnapTarget,
    resolveTouchVideoSrc,
    mountMobileCinema
  };
});
