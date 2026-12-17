/* ============================================================================
 * KIEM LAI UNIVERSE — UIUX-POLISH01B-S1 MOBILE & IPAD ONE-SCENE CINEMA ENGINE
 * ============================================================================
 * Authoritative Contract: ONE INTENTIONAL GESTURE = AT MOST ONE ADJACENT SCENE
 * Applies uniformly to phones (< 900px) and coarse-pointer tablets (including
 * iPad Portrait 768-899px, iPad Landscape 1024-1366px, and iPad Pro).
 *
 * Key Guarantees:
 * - Deterministic touch state machine:
 *     IDLE -> TRACKING -> OWNED_VERTICAL | NATIVE_PASSTHROUGH | NATIVE_ABORTED -> ANIMATING -> IDLE
 * - Scoped pre-slop vertical touch claim ({ passive: false } on #mainContent)
 *   with strict ev.cancelable checks and fail-safe native fallback (zero
 *   overflow-y: hidden lock hack, zero competing passive-idle snap timers).
 * - Preserves Pull-to-Refresh at Hero top, pinch-zoom, horizontal swipe,
 *   text selection, interactive controls, Stage04 overlays, tall-scene &
 *   Footer natural reading, and non-gesture scene navigation (#klDocRail on
 *   tablets >= 768px, #klTouchSceneDock on phones < 768px, plus keyboard).
 * - Subtle live damped finger-drag feedback -> 580ms cinematicEase glide with
 *   proactive mid-glide scene entrance triggers and anti-thumb-roll reversal.
 * - Preserves unified KiemLaiMediaPolicy (enhanced default, Save-Data & OS
 *   Reduced Motion enforced, <= 1 active touch video, 0 B Hero/Wiki/Community).
 * - AbortController-backed zero-leak destroy() and bfcache pageshow recovery.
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

  const TIMELINE_MS = 680;
  const SEAM_OVERLAP_PX = 72;
  const TRANSITION_MS = 580;
  const SETTLE_BACK_MS = 220;
  const AXIS_LOCK_PX = 6;
  const JITTER_MAX_PX = 10;
  const NAV_COMMIT_PX = 18;
  const VELOCITY_COMMIT_PX_MS = 0.28;
  const VELOCITY_WINDOW_MS = 80;
  const VELOCITY_PAUSE_DECAY_MS = 85;
  const HORIZONTAL_RATIO = 1.15;
  const REVERSAL_MIN_PULLBACK_PX = 24;
  const REVERSAL_PEAK_RATIO = 0.45;
  const RAPID_NEXT_GUARD_MS = 110;
  const REVERSE_GUARD_MS = 90;
  const WHEEL_ACCUM_THRESHOLD = 18;
  const WHEEL_COOLDOWN_MS = 520;
  const TALL_TOLERANCE_PX = 24;
  const BOUNDARY_TOLERANCE_PX = 10;
  const DRAG_PREVIEW_MAX_PX = 44;
  const VIDEO_DETACH_DISTANCE_SCENES = 2;
  const OVERLAY_EVENT = 'kl:overlay-open';
  const SCENE_NAV_OVERLAY_SOURCE = 'home-scene-nav';

  function cinematicEase(t) {
    const inOut = t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2;
    const outQuart = 1 - Math.pow(1 - t, 4);
    return 0.38 * inOut + 0.62 * outQuart;
  }

  function easeOutCubic(t) {
    return 1 - Math.pow(1 - t, 3);
  }

  function computeDragPreviewOffset(dy) {
    const absDy = Math.abs(Number(dy) || 0);
    if (absDy < AXIS_LOCK_PX) return 0;
    const mag = Math.min(DRAG_PREVIEW_MAX_PX, Math.pow(absDy - AXIS_LOCK_PX + 1, 0.78));
    return Math.round((dy > 0 ? 1 : -1) * mag);
  }

  function computeRollingVelocity(samples, now) {
    if (!Array.isArray(samples) || samples.length < 2) return 0;
    const latest = samples[samples.length - 1];
    if (now - latest.t > VELOCITY_PAUSE_DECAY_MS) return 0;
    let oldest = samples[0];
    for (let i = samples.length - 2; i >= 0; i--) {
      if (latest.t - samples[i].t <= VELOCITY_WINDOW_MS) {
        oldest = samples[i];
      } else {
        break;
      }
    }
    const dt = latest.t - oldest.t;
    if (dt < 8) return 0;
    // Positive velocity = finger moving UP (clientY decreasing -> forward +1 scene)
    return (oldest.y - latest.y) / dt;
  }

  function isStage04OverlayOpen(doc) {
    if (!doc) return false;
    if (doc.body && doc.body.classList) {
      if (doc.body.classList.contains('kl-mobile-nav-open') || doc.body.classList.contains('notifications-panel-open')) {
        return true;
      }
    }
    if (typeof doc.querySelector === 'function') {
      const checks = [
        '#navbarNotificationsPanel:not([hidden])',
        '.profile-menu.is-open',
        '#navbarWikiSearch.is-open',
        '#klMobileNavDrawer:not([hidden])',
        '#klMediaModeMenu:not([hidden])',
        '#klTouchSceneMenu:not([hidden])'
      ];
      for (let i = 0; i < checks.length; i++) {
        const el = doc.querySelector(checks[i]);
        if (el && !el.hidden && !(typeof el.hasAttribute === 'function' && el.hasAttribute('hidden'))) {
          return true;
        }
      }
    }
    return false;
  }

  function isInteractiveControlTarget(target, doc) {
    if (target) {
      const tag = target.tagName ? String(target.tagName).toLowerCase() : '';
      if (tag === 'input' || tag === 'textarea' || tag === 'select' || tag === 'option') return true;
      if (target.isContentEditable) return true;
      if (typeof target.closest === 'function') {
        if (target.closest('[role="dialog"], [role="menu"], .navbar-notifications-panel, .profile-dropdown, .kl-media-dock, .kl-scene-nav-dock, .kl-doc-rail, .kl-mobile-nav-drawer, .kl-navbar')) {
          return true;
        }
      }
    }
    const ae = doc && doc.activeElement;
    if (ae && ae.tagName) {
      const activeTag = String(ae.tagName).toLowerCase();
      if (activeTag === 'input' || activeTag === 'textarea' || activeTag === 'select' || ae.isContentEditable) {
        return true;
      }
    }
    return false;
  }

  function hasActiveTextSelection(win) {
    if (!win || typeof win.getSelection !== 'function') return false;
    try {
      const sel = win.getSelection();
      return !!(sel && typeof sel.toString === 'function' && sel.toString().trim().length > 0);
    } catch (_err) {
      return false;
    }
  }

  /**
   * Pure, deterministic target resolver for ONE INTENTIONAL GESTURE = AT MOST
   * ONE ADJACENT SCENE across phones and coarse-pointer iPads (all widths).
   *
   * Rules:
   * - Accidental jitter (<= 10px) never navigates.
   * - Deliberate gesture >= 18px (or > 10px with velocity >= 0.28 px/ms)
   *   advances or returns strictly +/-1 adjacent scene, regardless of total
   *   drag length (18px, 40px, 140px, 400px).
   * - True reversal requires pullback >= max(24px, 45% of peak) or crossing
   *   origin; realistic 6-12px thumb-roll on finger lift never false-reverses.
   * - Mid-flight rapid same-direction gesture after >= 110ms advances from
   *   interruptedTargetIdx; opposite-direction gesture reverses cleanly back.
   * - Canceled gestures (touchcancel), horizontal swipes, and tall-scene
   *   interior drags never skip or trap.
   */
  function resolveTouchGestureTarget(params) {
    const p = params || {};
    const metrics = Array.isArray(p.metrics) ? p.metrics : [];
    if (!metrics.length) return { action: 'none', targetIndex: 0, reason: 'no-metrics' };

    const lastIdx = metrics.length - 1;
    const baseIdx = Math.max(0, Math.min(lastIdx, Number(p.baseIndex) || 0));
    const currentY = Math.max(0, Number(p.currentY) || 0);
    const startScrollY = p.startScrollY !== undefined ? Math.max(0, Number(p.startScrollY) || 0) : null;
    const vh = Math.max(320, Number(p.viewportHeight) || 844);
    const netDy = Number(p.netDy) || 0;
    const peakPosY = Math.max(0, Number(p.peakPosY) || 0);
    const peakNegY = Math.max(0, Number(p.peakNegY) || 0);
    const maxAbsX = Math.max(0, Number(p.maxAbsX) || 0);
    const velocity = Number(p.releaseVelocity) || 0;
    const wasCanceled = !!p.wasCanceled;
    const interrupted = !!p.interrupted;
    const interruptedDir = Number(p.interruptedDir) || 0;
    const interruptedElapsedMs = Math.max(0, Number(p.interruptedElapsedMs) || 0);
    const interruptedTargetIdx = Math.max(0, Math.min(lastIdx, Number(p.interruptedTargetIndex !== undefined ? p.interruptedTargetIndex : baseIdx)));
    const baseMetric = metrics[baseIdx];

    function settleBack(reason) {
      const settleY = (baseMetric && (baseMetric.isTall || baseMetric.isFooter) && startScrollY !== null && !interrupted)
        ? startScrollY
        : baseMetric.snapTop;
      const drift = Math.abs(currentY - settleY);
      return drift > 2
        ? { action: 'settle-back', targetIndex: baseIdx, targetMetric: baseMetric, targetScrollY: settleY, reason }
        : { action: 'none', targetIndex: baseIdx, targetMetric: baseMetric, targetScrollY: settleY, reason };
    }

    // 1. Canceled gesture must NEVER advance scenes
    if (wasCanceled) {
      return settleBack('touchcancel');
    }

    // 2. Horizontal dominance never triggers vertical scene transitions
    if (maxAbsX >= 12 && maxAbsX > Math.abs(netDy) * HORIZONTAL_RATIO) {
      return settleBack('horizontal');
    }

    // 3. Tall scene or Footer interior protection (zero scroll traps)
    if (baseMetric && (baseMetric.isTall || baseMetric.isFooter)) {
      if (netDy > 0 && currentY < baseMetric.bottom - vh - BOUNDARY_TOLERANCE_PX) {
        return { action: 'none', targetIndex: baseIdx, targetMetric: baseMetric, reason: 'tall-interior-down' };
      }
      if (netDy < 0 && currentY > baseMetric.snapTop + BOUNDARY_TOLERANCE_PX) {
        return { action: 'none', targetIndex: baseIdx, targetMetric: baseMetric, reason: 'tall-interior-up' };
      }
    }

    // 4. Accidental jitter (<= 10px) must NEVER change scenes even if instantaneous velocity spikes
    if (Math.abs(netDy) <= JITTER_MAX_PX) {
      return settleBack('jitter');
    }

    // 5. Deliberate reversal detection (immune to realistic 6-12px thumb-roll on release)
    const upPullBack = peakPosY - netDy;
    const downPullBack = peakNegY - (-netDy);
    const reversedFromUp = peakPosY >= NAV_COMMIT_PX
      && netDy > -NAV_COMMIT_PX
      && (netDy <= 0 || upPullBack >= Math.max(REVERSAL_MIN_PULLBACK_PX, peakPosY * REVERSAL_PEAK_RATIO));
    const reversedFromDown = peakNegY >= NAV_COMMIT_PX
      && netDy < NAV_COMMIT_PX
      && (netDy >= 0 || downPullBack >= Math.max(REVERSAL_MIN_PULLBACK_PX, peakNegY * REVERSAL_PEAK_RATIO));

    if (reversedFromUp || reversedFromDown) {
      return settleBack('reversed');
    }

    // 6. Determine single-step directional intent (+1 forward, -1 backward)
    let stepDir = 0;
    if (netDy >= NAV_COMMIT_PX || (netDy > JITTER_MAX_PX && velocity >= VELOCITY_COMMIT_PX_MS)) {
      stepDir = 1;
    } else if (netDy <= -NAV_COMMIT_PX || (netDy < -JITTER_MAX_PX && velocity <= -VELOCITY_COMMIT_PX_MS)) {
      stepDir = -1;
    }

    if (stepDir === 0) {
      return settleBack('sub-threshold');
    }

    // 7. Mid-flight interrupted gesture resolution (deterministic rapid double/triple swipes & reversal)
    if (interrupted && interruptedDir !== 0) {
      if (stepDir === interruptedDir) {
        if (interruptedElapsedMs >= RAPID_NEXT_GUARD_MS) {
          const nextRapidIdx = Math.max(0, Math.min(lastIdx, interruptedTargetIdx + stepDir));
          return {
            action: 'navigate',
            targetIndex: nextRapidIdx,
            targetMetric: metrics[nextRapidIdx],
            direction: stepDir,
            reason: 'rapid-next'
          };
        }
        return {
          action: 'navigate',
          targetIndex: interruptedTargetIdx,
          targetMetric: metrics[interruptedTargetIdx],
          direction: interruptedDir,
          reason: 'rapid-debounced-complete'
        };
      }
      // Opposite direction mid-flight -> reverse cleanly back toward origin scene
      const revIdx = Math.max(0, Math.min(lastIdx, interruptedTargetIdx + stepDir));
      return {
        action: 'navigate',
        targetIndex: revIdx,
        targetMetric: metrics[revIdx],
        direction: stepDir,
        reason: 'mid-flight-reverse'
      };
    }

    // 8. Ordinary single-scene step: strictly +/-1 adjacent scene regardless of swipe length (18px..400px)
    const nextIdx = Math.max(0, Math.min(lastIdx, baseIdx + stepDir));
    if (nextIdx === baseIdx) {
      return settleBack('boundary-edge');
    }

    return {
      action: 'navigate',
      targetIndex: nextIdx,
      targetMetric: metrics[nextIdx],
      direction: stepDir,
      reason: 'touch-step'
    };
  }

  function resolveTouchVideoSrc(sc, viewportWidth) {
    if (!sc || typeof sc.getAttribute !== 'function') return null;
    const mobileSrc = sc.getAttribute('data-video-mobile');
    if (!mobileSrc) return null; // Guarantees 0 B initial Hero/Wiki/Community video on touch devices
    if (Number(viewportWidth) >= 900) {
      return sc.getAttribute('data-video-desktop') || mobileSrc;
    }
    return mobileSrc;
  }

  function dispatchCustom(target, win, name, detail) {
    if (!target || typeof target.dispatchEvent !== 'function') return;
    try {
      const Ctor = (win && typeof win.CustomEvent === 'function')
        ? win.CustomEvent
        : (typeof CustomEvent === 'function' ? CustomEvent : null);
      if (Ctor) target.dispatchEvent(new Ctor(name, { detail }));
      else target.dispatchEvent({ type: name, detail });
    } catch (_err) {
      try { target.dispatchEvent({ type: name, detail }); } catch (_e) {}
    }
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
    const activeTouchOpts = signal ? { passive: false, signal } : { passive: false };
    let destroyed = false;

    const mainEl = typeof d.getElementById === 'function' ? d.getElementById('mainContent') : null;
    const gestureRoot = (mainEl && typeof mainEl.addEventListener === 'function') ? mainEl : w;
    const rail = typeof d.getElementById === 'function' ? d.getElementById('klDocRail') : null;
    const railLinks = rail && typeof rail.querySelectorAll === 'function'
      ? Array.from(rail.querySelectorAll('[data-rail-target]'))
      : [];
    const touchNavTrigger = typeof d.getElementById === 'function' ? d.getElementById('klTouchSceneTrigger') : null;
    const touchNavLabel = typeof d.getElementById === 'function' ? d.getElementById('klTouchSceneLabel') : null;
    const touchNavMenu = typeof d.getElementById === 'function' ? d.getElementById('klTouchSceneMenu') : null;
    const touchNavPrev = typeof d.getElementById === 'function' ? d.getElementById('klTouchScenePrev') : null;
    const touchNavNext = typeof d.getElementById === 'function' ? d.getElementById('klTouchSceneNext') : null;
    const touchNavOpts = touchNavMenu && typeof touchNavMenu.querySelectorAll === 'function'
      ? Array.from(touchNavMenu.querySelectorAll('[data-scene-nav-target]'))
      : [];

    const policy = opts.mediaPolicy || w.KiemLaiMediaPolicy || null;

    function nowMs() {
      return (w.performance && typeof w.performance.now === 'function') ? w.performance.now() : Date.now();
    }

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

    const initialIdx = opts.initialSceneId
      ? Math.max(0, scenes.findIndex(function (s) { return s.id === opts.initialSceneId; }))
      : 0;

    let activeIndex = initialIdx;
    let committedIndex = initialIdx;
    let activeSceneId = scenes[initialIdx].id;
    let activeVideoScene = null;
    let mediaToken = 0;
    let attachedVideoCount = 0;
    let autoplayBlockedCount = 0;
    let telemetryEnabled = typeof opts.onUpdate === 'function';

    const sceneVideoEls = new Map();
    const visRatios = new Map();
    const sceneStates = new Map();
    const sceneGen = new Map();
    const replayCounts = new Map();
    const timers = new Map();

    let settleTimer = 0;
    let bootMediaTimer = 0;
    let orientationTimer = 0;
    let tallSceneIds = [];

    // Explicit One-Scene Touch State Machine
    // States: 'IDLE' | 'TRACKING' | 'OWNED_VERTICAL' | 'NATIVE_PASSTHROUGH' | 'NATIVE_ABORTED' | 'ANIMATING'
    let gestureState = 'IDLE';
    let touchStartX = 0;
    let touchStartY = 0;
    let lastTouchX = 0;
    let lastTouchY = 0;
    let touchStartScrollY = 0;
    let touchPeakPosY = 0;
    let touchPeakNegY = 0;
    let touchMaxAbsX = 0;
    let touchSamples = [];
    let touchBaseIndex = initialIdx;
    let touchInterrupted = false;
    let touchInterruptedDir = 0;
    let touchInterruptedElapsedMs = 0;
    let touchInterruptedTargetIdx = initialIdx;

    let animRaf = 0;
    let animActive = false;
    let animTargetIndex = initialIdx;
    let animTargetId = null;
    let animDir = 0;
    let animStartTime = 0;
    let animGen = 0;
    let lastTransitionDurationMs = 0;

    // Hybrid trackpad/mouse wheel support on coarse-pointer tablets & DevTools
    let wheelAccum = 0;
    let wheelResetTimer = 0;
    let wheelCooldownUntil = 0;

    function setTouchActiveFlag(active) {
      if (d.documentElement && typeof d.documentElement.setAttribute === 'function') {
        if (active) d.documentElement.setAttribute('data-touch-active', 'true');
        else d.documentElement.removeAttribute('data-touch-active');
      }
    }

    // Forward-compatible with S2 Global Sticky Navbar (returns 0 while navbar is position: relative in S1)
    function getStickyNavbarOffset() {
      if (typeof d.querySelector !== 'function' || typeof w.getComputedStyle !== 'function') return 0;
      const nav = d.querySelector('.main-navbar.kl-navbar');
      if (!nav) return 0;
      try {
        const cs = w.getComputedStyle(nav);
        if (cs && (cs.position === 'sticky' || cs.position === 'fixed')) {
          const rect = typeof nav.getBoundingClientRect === 'function' ? nav.getBoundingClientRect() : null;
          return Math.max(0, Math.round((rect && rect.height) || nav.offsetHeight || 0));
        }
      } catch (_err) {}
      return 0;
    }

    function getViewportHeight() {
      return Math.max(320, Number(w.innerHeight) || 844);
    }

    function getMaxScrollY() {
      const vh = getViewportHeight();
      const sh = d.documentElement ? (d.documentElement.scrollHeight || 0) : 0;
      return Math.max(0, sh - vh);
    }

    function measureSceneMetrics() {
      const vh = getViewportHeight();
      const sy = w.scrollY || 0;
      const maxY = getMaxScrollY();
      const navOffset = getStickyNavbarOffset();
      const stageHeight = Math.max(240, vh - navOffset);
      const nextTall = [];
      const list = [];

      scenes.forEach(function (sc, idx) {
        const isFooter = !!(sc.classList && typeof sc.classList.contains === 'function' && sc.classList.contains('kl-scene--footer'));
        const isHero = idx === 0 || !!(sc.classList && typeof sc.classList.contains === 'function' && sc.classList.contains('kl-scene--hero'));
        const rect = typeof sc.getBoundingClientRect === 'function' ? sc.getBoundingClientRect() : null;
        const h = sc.offsetHeight || (rect ? rect.height : stageHeight);
        const top = rect ? Math.round(rect.top + sy) : (idx * vh);
        const hasFallback = !!(sc.classList && typeof sc.classList.contains === 'function' && sc.classList.contains('kl-scene--pos-overflow-fallback'));
        const isTall = !isFooter && (h > (stageHeight + TALL_TOLERANCE_PX) || hasFallback);
        const snapTop = isHero ? 0 : Math.min(Math.max(0, top - navOffset), maxY);

        if (isTall) {
          nextTall.push(sc.id);
          if (typeof sc.setAttribute === 'function') sc.setAttribute('data-scene-tall', 'true');
        } else if (typeof sc.removeAttribute === 'function') {
          sc.removeAttribute('data-scene-tall');
        }

        list.push({
          index: idx,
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

      tallSceneIds = nextTall;
      return list;
    }

    function findNearestSceneIndex(metrics) {
      const m = metrics || measureSceneMetrics();
      const y = w.scrollY || 0;
      const maxY = getMaxScrollY();
      if (m.length > 1 && maxY > 0 && y >= maxY - 4) {
        return m.length - 1;
      }
      let bestIdx = 0;
      let bestDist = Infinity;
      for (let i = 0; i < m.length; i++) {
        // Prefer containing tall/footer scene when scrolled inside its vertical span
        if ((m[i].isTall || m[i].isFooter) && y >= m[i].snapTop - 4 && y <= m[i].bottom - getViewportHeight() + 4) {
          return i;
        }
        const dist = Math.abs(y - m[i].snapTop);
        if (dist < bestDist) {
          bestDist = dist;
          bestIdx = i;
        }
      }
      return bestIdx;
    }

    function canScrollInsideScene(metric, dir, currentY, vh) {
      if (!metric || (!metric.isTall && !metric.isFooter)) return false;
      if (dir > 0) {
        return currentY < (metric.bottom - vh - BOUNDARY_TOLERANCE_PX);
      }
      if (dir < 0) {
        return currentY > (metric.snapTop + BOUNDARY_TOLERANCE_PX);
      }
      return false;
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
    }

    // -------------------------------------------------------------------------
    // A. NON-GESTURE NAVIGATION SYNC (#klDocRail on tablets + #klTouchSceneDock on phones)
    // -------------------------------------------------------------------------
    function getSceneDisplayLabel(sc) {
      if (!sc) return '';
      const navMatch = touchNavOpts.find(function (btn) { return btn.getAttribute('data-scene-nav-target') === sc.id; });
      if (navMatch && navMatch.textContent) return navMatch.textContent.trim();
      const railMatch = railLinks.find(function (a) { return a.getAttribute('data-rail-target') === sc.id; });
      if (railMatch && railMatch.textContent) return railMatch.textContent.trim();
      return sc.id;
    }

    function closeTouchSceneMenu(restoreFocus) {
      if (!touchNavMenu || !touchNavTrigger) return;
      const wasOpen = !touchNavMenu.hidden && !(typeof touchNavMenu.hasAttribute === 'function' && touchNavMenu.hasAttribute('hidden'));
      touchNavMenu.hidden = true;
      if (typeof touchNavMenu.setAttribute === 'function') touchNavMenu.setAttribute('hidden', '');
      if (typeof touchNavTrigger.setAttribute === 'function') touchNavTrigger.setAttribute('aria-expanded', 'false');
      if (restoreFocus && wasOpen && typeof touchNavTrigger.focus === 'function') {
        touchNavTrigger.focus();
      }
    }

    function syncNavigationControls(idx) {
      const clamped = Math.max(0, Math.min(scenes.length - 1, idx));
      const sc = scenes[clamped];
      if (!sc) return;

      if (rail) {
        const theme = d.documentElement && d.documentElement.getAttribute('data-theme') === 'dark' ? 'dark' : 'light';
        let tone = sc.getAttribute('data-tone') || 'dark';
        if (tone === 'theme') tone = theme;
        if (tone === 'novel-adaptive') tone = theme === 'dark' ? 'dark' : 'light';
        rail.setAttribute('data-tone', tone);
        railLinks.forEach(function (a) {
          if (a.getAttribute('data-rail-target') === sc.id) a.setAttribute('aria-current', 'location');
          else a.removeAttribute('aria-current');
        });
      }

      const compactIndex = (clamped + 1) + '/' + scenes.length;
      if (touchNavLabel) {
        touchNavLabel.textContent = compactIndex;
      }
      if (touchNavTrigger && typeof touchNavTrigger.setAttribute === 'function') {
        touchNavTrigger.setAttribute('aria-label', 'Phân cảnh ' + compactIndex + ': ' + getSceneDisplayLabel(sc) + ' — Mở danh sách phân cảnh');
      }
      if (touchNavPrev) {
        touchNavPrev.disabled = clamped <= 0;
      }
      if (touchNavNext) {
        touchNavNext.disabled = clamped >= scenes.length - 1;
      }
      touchNavOpts.forEach(function (btn) {
        if (btn.getAttribute('data-scene-nav-target') === sc.id) btn.setAttribute('aria-current', 'location');
        else btn.removeAttribute('aria-current');
      });
    }

    // -------------------------------------------------------------------------
    // B. GENERATION-SAFE SCENE ENTRANCE TIMELINES & RE-ARMING
    // -------------------------------------------------------------------------
    scenes.forEach(function (sc) {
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

    function settleAllImmediately(reason) {
      scenes.forEach(function (sc) {
        clearTimeout(timers.get(sc.id));
        sceneGen.set(sc.id, (sceneGen.get(sc.id) || 0) + 1);
        sc.classList.remove('is-waiting', 'is-animating', 'is-holding');
        if (w.KiemLaiHomeTextMotion && typeof w.KiemLaiHomeTextMotion.deactivateScene === 'function') {
          w.KiemLaiHomeTextMotion.deactivateScene(sc);
        }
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
        if (w.KiemLaiHomeTextMotion && typeof w.KiemLaiHomeTextMotion.deactivateScene === 'function') {
          w.KiemLaiHomeTextMotion.deactivateScene(sc);
        }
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
      const vh = getViewportHeight();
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
      const vh = getViewportHeight();
      scenes.forEach(function (sc) {
        if (sceneStates.get(sc.id) !== 'waiting') return;
        const rect = sc.getBoundingClientRect();
        if (rect.top < vh * 0.85 && rect.bottom > vh * 0.15) {
          triggerSceneEntrance(sc, reason || 'failsafe-visible', true);
        }
      });
    }

    const IO = w.IntersectionObserver || (typeof IntersectionObserver !== 'undefined' ? IntersectionObserver : null);
    const entryIO = IO ? new IO(function (entries) {
      if (destroyed) return;
      entries.forEach(function (entry) {
        const sc = entry.target;
        if (animActive && sc !== scenes[animTargetIndex]) return;
        if (entry.isIntersecting && entry.intersectionRatio >= 0.12) {
          if (sceneStates.get(sc.id) === 'waiting') {
            triggerSceneEntrance(sc, 'viewport-entry', true);
          }
        }
      });
    }, { rootMargin: '0px', threshold: [0.12, 0.25] }) : null;

    const resetIO = IO ? new IO(function (entries) {
      if (destroyed) return;
      entries.forEach(function (entry) {
        const sc = entry.target;
        if (!entry.isIntersecting && entry.intersectionRatio === 0) {
          if (sc.id !== activeSceneId && (!animActive || sc !== scenes[animTargetIndex]) && sceneStates.get(sc.id) !== 'waiting') {
            resetSceneForReplay(sc);
          }
        }
      });
    }, { rootMargin: '-' + SEAM_OVERLAP_PX + 'px 0px -' + SEAM_OVERLAP_PX + 'px 0px', threshold: 0 }) : null;

    // -------------------------------------------------------------------------
    // C. CINEMATIC GLIDE ANIMATOR (ZERO overflow-y LOCK, PROACTIVE MID-GLIDE ENTRANCE)
    // -------------------------------------------------------------------------
    function cancelGlide(nextState) {
      if (animRaf && typeof w.cancelAnimationFrame === 'function') {
        w.cancelAnimationFrame(animRaf);
      }
      animRaf = 0;
      animActive = false;
      animTargetId = null;
      animDir = 0;
      animGen++;
      if (nextState) {
        gestureState = nextState;
      } else if (gestureState === 'ANIMATING') {
        gestureState = 'IDLE';
      }
      setTouchActiveFlag(gestureState === 'TRACKING' || gestureState === 'OWNED_VERTICAL' || gestureState === 'ANIMATING');
    }

    function navigateToSceneIndex(targetIdx, navOpts) {
      if (destroyed) return;
      const o = navOpts || {};
      const metrics = measureSceneMetrics();
      const idx = Math.max(0, Math.min(metrics.length - 1, Number(targetIdx)));
      const targetMetric = metrics[idx];
      const targetScene = scenes[idx];
      const startY = w.scrollY || 0;
      const targetY = (o.settleBack && typeof o.targetScrollY === 'number')
        ? Math.max(0, Math.min(getMaxScrollY(), Math.round(o.targetScrollY)))
        : targetMetric.snapTop;
      const dist = targetY - startY;

      cancelGlide('IDLE');
      activeIndex = idx;
      activeSceneId = targetScene.id;
      syncNavigationControls(idx);

      // Reduced motion or no movement or missing rAF: instant accessible 1-scene navigation
      if (Math.abs(dist) < 2 || isReduced() || typeof w.requestAnimationFrame !== 'function') {
        scrollToExact(targetY);
        committedIndex = idx;
        lastTransitionDurationMs = 0;
        gestureState = 'IDLE';
        setTouchActiveFlag(false);
        rearmDepartedScenes(activeSceneId);
        if (sceneStates.get(targetScene.id) === 'waiting') {
          triggerSceneEntrance(targetScene, o.reason || 'instant-step', true);
        }
        syncVisibilityRatiosFromGeometry();
        evaluatePrimaryScene();
        emitState({ lastEvent: 'scene-settled', lastSceneId: targetScene.id });
        return;
      }

      // Re-arm offscreen target scene before gliding in so entrance replays cleanly
      const vh = getViewportHeight();
      const targetRect = targetScene.getBoundingClientRect();
      if ((targetRect.bottom <= 4 || targetRect.top >= vh - 4) && sceneStates.get(targetScene.id) !== 'waiting') {
        resetSceneForReplay(targetScene);
      }

      const durationMs = o.durationMs || (o.settleBack ? SETTLE_BACK_MS : TRANSITION_MS);
      const easeFn = o.settleBack ? easeOutCubic : cinematicEase;
      const myGen = ++animGen;

      animActive = true;
      animTargetIndex = idx;
      animTargetId = targetScene.id;
      animDir = dist > 0 ? 1 : -1;
      animStartTime = nowMs();
      gestureState = 'ANIMATING';
      setTouchActiveFlag(true);
      emitState({ lastEvent: 'scene-traveling', lastSceneId: targetScene.id });

      const step = function (rafNow) {
        if (destroyed || !animActive || myGen !== animGen) return;
        const now = typeof rafNow === 'number' ? rafNow : nowMs();
        const elapsed = Math.max(0, now - animStartTime);
        const t = Math.min(1, elapsed / durationMs);
        const nextY = t >= 1 ? targetY : (startY + dist * easeFn(t));
        scrollToExact(nextY);

        // Proactive mid-glide scene entrance trigger (mirrors Desktop smoothness!)
        if (sceneStates.get(targetScene.id) === 'waiting') {
          const curVh = getViewportHeight();
          const r = targetScene.getBoundingClientRect();
          if (r.top < curVh * 0.85 && r.bottom > curVh * 0.15) {
            triggerSceneEntrance(targetScene, 'glide-entry', true);
          }
        }

        if (t < 1) {
          animRaf = w.requestAnimationFrame(step);
        } else {
          scrollToExact(targetY);
          lastTransitionDurationMs = Math.round(now - animStartTime);
          animRaf = 0;
          animActive = false;
          animTargetId = null;
          animDir = 0;
          activeIndex = idx;
          committedIndex = idx;
          activeSceneId = targetScene.id;
          gestureState = 'IDLE';
          setTouchActiveFlag(false);

          rearmDepartedScenes(activeSceneId);
          if (sceneStates.get(targetScene.id) === 'waiting') {
            triggerSceneEntrance(targetScene, 'glide-settled', true);
          }
          syncNavigationControls(idx);
          syncVisibilityRatiosFromGeometry();
          evaluatePrimaryScene();
          emitState({ lastEvent: 'scene-settled', lastSceneId: targetScene.id });
        }
      };

      animRaf = w.requestAnimationFrame(step);
    }

    // -------------------------------------------------------------------------
    // D. SINGLE-ACTIVE-VIDEO LIFECYCLE + MOBILE DECODER MEMORY DETACH
    // -------------------------------------------------------------------------
    function syncVisibilityRatiosFromGeometry() {
      const vh = getViewportHeight();
      scenes.forEach(function (sc) {
        const r = sc.getBoundingClientRect();
        const visible = Math.max(0, Math.min(r.bottom, vh) - Math.max(r.top, 0));
        const denom = Math.max(1, Math.min(r.height || vh, vh));
        visRatios.set(sc, Math.max(0, Math.min(1, visible / denom)));
      });
    }

    function pauseAllVideosExcept(keepScene) {
      const keepIdx = keepScene ? scenes.indexOf(keepScene) : activeIndex;
      scenes.forEach(function (sc, idx) {
        if (sc === keepScene) return;
        const v = sceneVideoEls.get(sc);
        sc.classList.remove('is-video-ready');
        if (v) {
          v.oncanplay = null;
          v.onplaying = null;
          v.onerror = null;
          if (!v.paused) { try { v.pause(); } catch (_err) {} }
          // Release hardware decoder buffers when >= 2 scenes away from active scene
          if (keepIdx >= 0 && Math.abs(idx - keepIdx) >= VIDEO_DETACH_DISTANCE_SCENES && v.getAttribute('src')) {
            v.removeAttribute('src');
            try { if (typeof v.load === 'function') v.load(); } catch (_err) {}
          }
        }
      });
    }

    function evaluatePrimaryScene() {
      if (destroyed) return;
      let bestScene = scenes[activeIndex] || scenes[0];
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
      if (!animActive && bestScene && bestRatio > 0) {
        activeSceneId = bestScene.id;
        const foundIdx = scenes.indexOf(bestScene);
        if (foundIdx >= 0) {
          activeIndex = foundIdx;
          syncNavigationControls(foundIdx);
        }
      }

      if (bestScene && prevActiveId !== activeSceneId && !animActive) {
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
    // E. TOUCH STATE MACHINE HANDLERS (SCOPED TO #mainContent)
    // -------------------------------------------------------------------------
    function resetTouchTracking() {
      touchPeakPosY = 0;
      touchPeakNegY = 0;
      touchMaxAbsX = 0;
      touchSamples = [];
      touchInterrupted = false;
      touchInterruptedDir = 0;
      touchInterruptedElapsedMs = 0;
    }

    function onTouchStart(ev) {
      if (destroyed) return;
      if (!ev || !ev.touches || ev.touches.length !== 1) {
        // Multi-touch (pinch-zoom): release immediately to native browser handling
        if (gestureState === 'TRACKING' || gestureState === 'OWNED_VERTICAL') {
          gestureState = 'NATIVE_PASSTHROUGH';
          setTouchActiveFlag(false);
        }
        return;
      }
      if (isStage04OverlayOpen(d) || isInteractiveControlTarget(ev.target, d) || hasActiveTextSelection(w)) {
        gestureState = 'NATIVE_PASSTHROUGH';
        setTouchActiveFlag(false);
        return;
      }

      const wasAnimating = animActive;
      const prevDir = animDir;
      const prevElapsed = wasAnimating ? Math.max(0, nowMs() - animStartTime) : 0;
      const prevTargetIdx = animTargetIndex;

      if (wasAnimating) {
        cancelGlide('TRACKING');
      }

      const metrics = measureSceneMetrics();
      const nearestIdx = findNearestSceneIndex(metrics);

      resetTouchTracking();
      touchInterrupted = wasAnimating;
      touchInterruptedDir = prevDir;
      touchInterruptedElapsedMs = prevElapsed;
      touchInterruptedTargetIdx = prevTargetIdx;
      touchBaseIndex = wasAnimating ? prevTargetIdx : nearestIdx;

      const t = nowMs();
      touchStartX = Number(ev.touches[0].clientX) || 0;
      touchStartY = Number(ev.touches[0].clientY) || 0;
      lastTouchX = touchStartX;
      lastTouchY = touchStartY;
      touchStartScrollY = w.scrollY || 0;
      touchSamples = [{ t, y: touchStartY }];

      gestureState = 'TRACKING';
      setTouchActiveFlag(true);
    }

    function onTouchMove(ev) {
      if (destroyed) return;
      if (gestureState !== 'TRACKING' && gestureState !== 'OWNED_VERTICAL') return;

      if (!ev || !ev.touches || ev.touches.length !== 1) {
        gestureState = 'NATIVE_PASSTHROUGH';
        setTouchActiveFlag(false);
        return;
      }
      if (isStage04OverlayOpen(d) || hasActiveTextSelection(w)) {
        gestureState = 'NATIVE_PASSTHROUGH';
        setTouchActiveFlag(false);
        return;
      }

      const cx = Number(ev.touches[0].clientX) || 0;
      const cy = Number(ev.touches[0].clientY) || 0;
      const t = nowMs();
      const dx = cx - touchStartX;
      const dy = touchStartY - cy; // positive = finger UP -> forward (+1 scene)
      const absX = Math.abs(dx);
      const absY = Math.abs(dy);

      lastTouchX = cx;
      lastTouchY = cy;
      if (dy > touchPeakPosY) touchPeakPosY = dy;
      if (-dy > touchPeakNegY) touchPeakNegY = -dy;
      if (absX > touchMaxAbsX) touchMaxAbsX = absX;
      touchSamples.push({ t, y: cy });
      if (touchSamples.length > 10) touchSamples.shift();

      if (gestureState === 'TRACKING') {
        if (Math.hypot(dx, dy) < AXIS_LOCK_PX) {
          return; // Still inside 6px axis-classification zone
        }

        // 1. Horizontal gesture -> yield to native browser (carousels / swipe-back)
        if (absX > absY * HORIZONTAL_RATIO) {
          gestureState = 'NATIVE_PASSTHROUGH';
          setTouchActiveFlag(false);
          return;
        }

        // 2. Pull-to-Refresh at very top of Hero -> yield cleanly to native OS PTR
        if (!touchInterrupted && touchBaseIndex === 0 && dy < 0 && (w.scrollY || 0) <= 2) {
          gestureState = 'NATIVE_PASSTHROUGH';
          setTouchActiveFlag(false);
          return;
        }

        // 3. Tall scene or Footer internal scrolling -> yield natively while scroll room remains
        const metrics = measureSceneMetrics();
        const baseMetric = metrics[touchBaseIndex];
        const moveDir = dy > 0 ? 1 : -1;
        if (!touchInterrupted && canScrollInsideScene(baseMetric, moveDir, w.scrollY || 0, getViewportHeight())) {
          gestureState = 'NATIVE_PASSTHROUGH';
          setTouchActiveFlag(false);
          return;
        }

        // 4. Critical WebKit/Blink safety check: only claim ownership when event is cancelable
        if (ev.cancelable === false) {
          gestureState = 'NATIVE_ABORTED';
          setTouchActiveFlag(false);
          return;
        }

        if (typeof ev.preventDefault === 'function') ev.preventDefault();
        gestureState = 'OWNED_VERTICAL';
      } else if (gestureState === 'OWNED_VERTICAL') {
        if (ev.cancelable === false) {
          gestureState = 'NATIVE_ABORTED';
          setTouchActiveFlag(false);
          return;
        }
        if (typeof ev.preventDefault === 'function') ev.preventDefault();
      }

      // Live damped visual drag feedback during OWNED_VERTICAL (unless Reduced Motion)
      if (gestureState === 'OWNED_VERTICAL' && !isReduced()) {
        const previewOffset = computeDragPreviewOffset(dy);
        scrollToExact(touchStartScrollY + previewOffset);
      }
    }

    function finishTouchGesture(ev, wasCanceled) {
      if (destroyed) return;
      if (!wasCanceled && ev && ev.touches && ev.touches.length > 0) return;

      const prevState = gestureState;
      if (prevState === 'IDLE' || prevState === 'ANIMATING') return;

      if (prevState === 'NATIVE_PASSTHROUGH' || prevState === 'NATIVE_ABORTED') {
        gestureState = 'IDLE';
        setTouchActiveFlag(false);
        const metrics = measureSceneMetrics();
        const nearest = findNearestSceneIndex(metrics);
        activeIndex = nearest;
        committedIndex = nearest;
        activeSceneId = scenes[nearest].id;
        syncNavigationControls(nearest);
        return;
      }

      const t = nowMs();
      const netDy = touchStartY - lastTouchY;
      const releaseVelocity = computeRollingVelocity(touchSamples, t);
      const metrics = measureSceneMetrics();

      const decision = resolveTouchGestureTarget({
        metrics,
        baseIndex: touchBaseIndex,
        currentY: w.scrollY || 0,
        startScrollY: touchStartScrollY,
        viewportHeight: getViewportHeight(),
        netDy,
        peakPosY: touchPeakPosY,
        peakNegY: touchPeakNegY,
        maxAbsX: touchMaxAbsX,
        releaseVelocity,
        wasCanceled: !!wasCanceled,
        interrupted: touchInterrupted,
        interruptedDir: touchInterruptedDir,
        interruptedElapsedMs: touchInterruptedElapsedMs,
        interruptedTargetIndex: touchInterruptedTargetIdx
      });

      if (decision.action === 'navigate') {
        navigateToSceneIndex(decision.targetIndex, { reason: decision.reason });
      } else if (decision.action === 'settle-back') {
        navigateToSceneIndex(decision.targetIndex, {
          settleBack: true,
          targetScrollY: decision.targetScrollY,
          reason: decision.reason
        });
      } else {
        gestureState = 'IDLE';
        setTouchActiveFlag(false);
      }
    }

    function onTouchEnd(ev) {
      finishTouchGesture(ev, false);
    }

    function onTouchCancel(ev) {
      finishTouchGesture(ev, true);
    }

    gestureRoot.addEventListener('touchstart', onTouchStart, passiveOpts);
    gestureRoot.addEventListener('touchmove', onTouchMove, activeTouchOpts);
    gestureRoot.addEventListener('touchend', onTouchEnd, passiveOpts);
    gestureRoot.addEventListener('touchcancel', onTouchCancel, passiveOpts);

    // -------------------------------------------------------------------------
    // F. HYBRID TRACKPAD / WHEEL & KEYBOARD NAVIGATION (ONE-SCENE PARITY)
    // -------------------------------------------------------------------------
    function onWheel(ev) {
      if (destroyed || !ev || ev.ctrlKey) return;
      if (isStage04OverlayOpen(d) || isInteractiveControlTarget(ev.target, d)) return;
      const dir = ev.deltaY > 0 ? 1 : (ev.deltaY < 0 ? -1 : 0);
      if (!dir) return;

      const metrics = measureSceneMetrics();
      const curIdx = animActive ? animTargetIndex : findNearestSceneIndex(metrics);
      if (!animActive && canScrollInsideScene(metrics[curIdx], dir, w.scrollY || 0, getViewportHeight())) {
        return;
      }

      if (ev.cancelable !== false && typeof ev.preventDefault === 'function') {
        ev.preventDefault();
      }

      const now = nowMs();
      if (animActive) {
        if (dir === animDir) return;
        if (now - animStartTime < REVERSE_GUARD_MS) return;
        const revIdx = Math.max(0, Math.min(metrics.length - 1, animTargetIndex + dir));
        if (revIdx !== animTargetIndex) {
          wheelCooldownUntil = now + 380;
          navigateToSceneIndex(revIdx, { reason: 'wheel-reverse' });
        }
        return;
      }

      if (now < wheelCooldownUntil) return;

      wheelAccum += ev.deltaY;
      clearTimeout(wheelResetTimer);
      wheelResetTimer = setTimeout(function () { wheelAccum = 0; }, 120);

      if (Math.abs(wheelAccum) >= WHEEL_ACCUM_THRESHOLD) {
        const stepDir = wheelAccum > 0 ? 1 : -1;
        wheelAccum = 0;
        const nextIdx = Math.max(0, Math.min(metrics.length - 1, curIdx + stepDir));
        if (nextIdx !== curIdx) {
          wheelCooldownUntil = now + WHEEL_COOLDOWN_MS;
          navigateToSceneIndex(nextIdx, { reason: 'wheel-step' });
        }
      }
    }

    function onKeyDown(ev) {
      if (destroyed || !ev) return;
      if (ev.key === 'Escape') {
        closeTouchSceneMenu(true);
        return;
      }
      if (isStage04OverlayOpen(d) || isInteractiveControlTarget(ev.target, d)) return;

      const metrics = measureSceneMetrics();
      const curIdx = animActive ? animTargetIndex : findNearestSceneIndex(metrics);

      if (ev.key === 'ArrowDown' || ev.key === 'PageDown') {
        if (canScrollInsideScene(metrics[curIdx], 1, w.scrollY || 0, getViewportHeight())) return;
        if (typeof ev.preventDefault === 'function') ev.preventDefault();
        navigateToSceneIndex(curIdx + 1, { reason: 'key-next' });
      } else if (ev.key === 'ArrowUp' || ev.key === 'PageUp') {
        if (canScrollInsideScene(metrics[curIdx], -1, w.scrollY || 0, getViewportHeight())) return;
        if (typeof ev.preventDefault === 'function') ev.preventDefault();
        navigateToSceneIndex(curIdx - 1, { reason: 'key-prev' });
      } else if (ev.key === 'Home') {
        if (typeof ev.preventDefault === 'function') ev.preventDefault();
        navigateToSceneIndex(0, { reason: 'key-home' });
      } else if (ev.key === 'End') {
        if (typeof ev.preventDefault === 'function') ev.preventDefault();
        navigateToSceneIndex(metrics.length - 1, { reason: 'key-end' });
      }
    }

    gestureRoot.addEventListener('wheel', onWheel, activeTouchOpts);
    w.addEventListener('keydown', onKeyDown, listenerOpts);

    // -------------------------------------------------------------------------
    // G. NON-GESTURE CONTROLS, SCROLL SETTLE, ORIENTATION & THEME SYNC
    // -------------------------------------------------------------------------
    if (touchNavPrev) {
      touchNavPrev.addEventListener('click', function () {
        closeTouchSceneMenu(false);
        navigateToSceneIndex(Math.max(0, activeIndex - 1), { reason: 'nav-prev-btn' });
      }, listenerOpts);
    }

    if (touchNavNext) {
      touchNavNext.addEventListener('click', function () {
        closeTouchSceneMenu(false);
        navigateToSceneIndex(Math.min(scenes.length - 1, activeIndex + 1), { reason: 'nav-next-btn' });
      }, listenerOpts);
    }

    if (touchNavTrigger && touchNavMenu) {
      touchNavTrigger.addEventListener('click', function (e) {
        if (e && typeof e.stopPropagation === 'function') e.stopPropagation();
        const willOpen = touchNavMenu.hidden || (typeof touchNavMenu.hasAttribute === 'function' && touchNavMenu.hasAttribute('hidden'));
        if (willOpen) {
          dispatchCustom(d, w, OVERLAY_EVENT, { source: SCENE_NAV_OVERLAY_SOURCE });
          touchNavMenu.hidden = false;
          if (typeof touchNavMenu.removeAttribute === 'function') touchNavMenu.removeAttribute('hidden');
          if (typeof touchNavTrigger.setAttribute === 'function') touchNavTrigger.setAttribute('aria-expanded', 'true');
        } else {
          closeTouchSceneMenu(false);
        }
      }, listenerOpts);
    }

    if (typeof d.addEventListener === 'function') {
      d.addEventListener(OVERLAY_EVENT, function (e) {
        const source = e && e.detail ? e.detail.source : null;
        if (source && source !== SCENE_NAV_OVERLAY_SOURCE) {
          closeTouchSceneMenu(false);
        }
      }, listenerOpts);

      d.addEventListener('click', function (e) {
        if (!touchNavMenu || touchNavMenu.hidden || (typeof touchNavMenu.hasAttribute === 'function' && touchNavMenu.hasAttribute('hidden'))) return;
        const target = e && e.target;
        if (touchNavTrigger && typeof touchNavTrigger.contains === 'function' && touchNavTrigger.contains(target)) return;
        if (typeof touchNavMenu.contains === 'function' && touchNavMenu.contains(target)) return;
        closeTouchSceneMenu(false);
      }, listenerOpts);
    }

    if (typeof d.querySelectorAll === 'function') {
      d.querySelectorAll('[data-scroll-to]').forEach(function (el) {
        el.addEventListener('click', function (e) {
          if (e && typeof e.preventDefault === 'function') e.preventDefault();
          closeTouchSceneMenu(false);
          const id = el.getAttribute('data-scroll-to');
          const idx = scenes.findIndex(function (s) { return s.id === id; });
          if (idx === -1) return;
          navigateToSceneIndex(idx, { reason: 'cta-scroll-to' });
        }, listenerOpts);
      });
    }

    scenes.forEach(function (sc) {
      if (typeof sc.addEventListener === 'function') {
        sc.addEventListener('focusin', function () {
          if (sceneStates.get(sc.id) === 'waiting') triggerSceneEntrance(sc, 'keyboard-focus', true);
        }, listenerOpts);
      }
    });

    w.addEventListener('scroll', function () {
      if (destroyed) return;
      clearTimeout(settleTimer);
      settleTimer = setTimeout(function () {
        if (destroyed || animActive || gestureState === 'TRACKING' || gestureState === 'OWNED_VERTICAL') return;
        const metrics = measureSceneMetrics();
        const nearest = findNearestSceneIndex(metrics);
        activeIndex = nearest;
        committedIndex = nearest;
        activeSceneId = scenes[nearest].id;
        syncNavigationControls(nearest);
        rearmDepartedScenes(activeSceneId);
        ensureVisibleScenesRevealed('scroll-settle');
        syncVisibilityRatiosFromGeometry();
        evaluatePrimaryScene();
      }, 150);
    }, passiveOpts);

    let lastLayoutWidth = w.innerWidth || 390;
    const onOrientationOrResize = function () {
      clearTimeout(orientationTimer);
      orientationTimer = setTimeout(function () {
        if (destroyed) return;
        const curWidth = w.innerWidth || 390;
        const widthChanged = curWidth !== lastLayoutWidth;
        lastLayoutWidth = curWidth;
        const metrics = measureSceneMetrics();
        // Re-align active non-tall scene cleanly on orientation/width change (not during URL-bar height jitter)
        if (widthChanged && !animActive && gestureState === 'IDLE') {
          const curMetric = metrics[activeIndex];
          if (curMetric && !curMetric.isTall && !curMetric.isFooter) {
            scrollToExact(curMetric.snapTop);
          }
        }
        syncNavigationControls(activeIndex);
        ensureVisibleScenesRevealed('orientation-change');
        syncVisibilityRatiosFromGeometry();
        evaluatePrimaryScene();
      }, 140);
    };
    w.addEventListener('orientationchange', onOrientationOrResize, passiveOpts);
    w.addEventListener('resize', onOrientationOrResize, passiveOpts);

    let themeObserver = null;
    const MO = w.MutationObserver || (typeof MutationObserver !== 'undefined' ? MutationObserver : null);
    if (MO && d.documentElement) {
      themeObserver = new MO(function () {
        if (!destroyed) syncNavigationControls(activeIndex);
      });
      themeObserver.observe(d.documentElement, { attributes: true, attributeFilter: ['data-theme'] });
    }

    if (typeof d.addEventListener === 'function') {
      d.addEventListener('visibilitychange', function () {
        if (d.hidden) {
          cancelGlide('IDLE');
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
        cancelGlide('IDLE');
        ensureVisibleScenesRevealed('bfcache-pageshow');
        activeVideoScene = null;
        evaluatePrimaryScene();
      }
    }, listenerOpts);

    w.addEventListener('kl:mediapolicychange', function (e) {
      const prevEff = e && e.detail ? e.detail.prevEffective : null;
      const nextEff = effectiveMediaMode();
      if (nextEff === 'static') {
        cancelGlide('IDLE');
        pauseAllVideosExcept(null);
        activeVideoScene = null;
        settleAllImmediately('mode-static');
      } else {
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
        scrollVariant: 'controlled-one-scene',
        oneSceneActive: true,
        gestureState,
        animating: animActive,
        animTargetId,
        activeIndex,
        committedIndex,
        activeSceneId,
        tallSceneIds: tallSceneIds.slice(),
        lastTransitionDurationMs,
        requestedMediaMode: policy ? policy.getRequestedMode() : 'enhanced',
        effectiveMediaMode: effectiveMediaMode(),
        mediaReason: policy ? policy.getReason() : 'capable-default',
        saveDataActive: policy ? policy.isSaveDataActive() : false,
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
        st.viewport = { width: w.innerWidth || 390, height: getViewportHeight() };
      }
      return st;
    }

    function emitState(extra) {
      if (destroyed || !telemetryEnabled) return;
      const st = Object.assign(getState({ includeLayoutMetrics: true }), extra || {});
      if (typeof opts.onUpdate === 'function') opts.onUpdate(st);
      dispatchCustom(w, w, 'kl:mobilecinemastate', st);
    }

    // -------------------------------------------------------------------------
    // H. BOOT
    // -------------------------------------------------------------------------
    if (d.documentElement) {
      d.documentElement.setAttribute('data-scroll-variant', 'controlled-one-scene');
    }
    const bootMetrics = measureSceneMetrics();
    if (policy && typeof policy.syncControls === 'function') policy.syncControls();

    if (opts.preservePosition || initialIdx > 0) {
      scrollToExact(bootMetrics[initialIdx].snapTop);
    }

    const initialEff = effectiveMediaMode();
    const bootVh = getViewportHeight();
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
      } else if (!opts.preservePosition && idx === initialIdx) {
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

    syncNavigationControls(initialIdx);
    bootMediaTimer = setTimeout(function () { evaluatePrimaryScene(); }, 250);

    function destroy() {
      if (destroyed) return activeSceneId;
      const lastSceneId = activeSceneId;
      destroyed = true;

      cancelGlide('IDLE');
      closeTouchSceneMenu(false);
      setTouchActiveFlag(false);
      clearTimeout(wheelResetTimer);
      clearTimeout(settleTimer);
      clearTimeout(bootMediaTimer);
      clearTimeout(orientationTimer);
      timers.forEach(function (t) { clearTimeout(t); });
      timers.clear();

      if (ac) ac.abort();
      if (themeObserver) {
        themeObserver.disconnect();
        themeObserver = null;
      }
      if (entryIO) entryIO.disconnect();
      if (resetIO) resetIO.disconnect();
      if (mediaIO) mediaIO.disconnect();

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
        d.documentElement.removeAttribute('data-touch-active');
      }
      scenes.forEach(function (sc) {
        if (typeof sc.removeAttribute === 'function') sc.removeAttribute('data-scene-tall');
      });
      return lastSceneId;
    }

    return {
      mode: 'mobile',
      navigateToSceneIndex,
      replayScene,
      getState,
      getActiveSceneId: function () { return activeSceneId; },
      destroy
    };
  }

  return {
    TIMELINE_MS,
    SEAM_OVERLAP_PX,
    TRANSITION_MS,
    SETTLE_BACK_MS,
    AXIS_LOCK_PX,
    JITTER_MAX_PX,
    NAV_COMMIT_PX,
    VELOCITY_COMMIT_PX_MS,
    REVERSAL_MIN_PULLBACK_PX,
    RAPID_NEXT_GUARD_MS,
    REVERSE_GUARD_MS,
    cinematicEase,
    easeOutCubic,
    computeDragPreviewOffset,
    computeRollingVelocity,
    isStage04OverlayOpen,
    isInteractiveControlTarget,
    resolveTouchGestureTarget,
    resolveTouchVideoSrc,
    mountMobileCinema
  };
});
