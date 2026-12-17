/* ============================================================================
 * KIEM LAI UNIVERSE — UIUX-HOME06B.2 DESKTOP FULLSCREEN VERTICAL SCROLL ENGINE
 * ============================================================================
 * Preserves locked HOME04 Desktop cinematic choreography:
 * - 740ms smooth vertical document travel, 520ms wheel cooldown, 105ms reversal,
 *   150ms settle debounce, 440ms settle glide, 1020ms entrance settlement
 * - Forward/reverse generation-safe scene entrance replay across adjacent scenes
 * - Right-edge navigation rail + deferred WebGL2 FBM ink-bleed seam (try/catch
 *   guarded, torn down on reduced-motion change or destroy)
 * - Production Stage04 integration:
 *   - Observes document.documentElement[data-theme] via MutationObserver (F-04)
 *   - Suspends wheel & keyboard interception when Stage04 navbar overlays or
 *     editable/menu/dialog elements are active (F-05)
 *   - Single-active decorative video via data-video-desktop & KiemLaiMediaPolicy
 *   - bfcache pageshow recovery & AbortController-backed zero-leak destroy()
 * ============================================================================ */

(function (root, factory) {
  'use strict';
  if (typeof module === 'object' && typeof module.exports === 'object') {
    module.exports = factory();
  } else {
    root.KiemLaiDesktopFullpage = factory();
  }
})(typeof globalThis !== 'undefined' ? globalThis : typeof window !== 'undefined' ? window : this, function () {
  'use strict';

  function cinematicEase(t) {
    const inOut = t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2;
    const outQuart = 1 - Math.pow(1 - t, 4);
    return 0.38 * inOut + 0.62 * outQuart;
  }

  function easeOutCubic(t) {
    return 1 - Math.pow(1 - t, 3);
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
        '#klMediaModeMenu:not([hidden])'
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

  function isInteractiveControlTarget(target) {
    if (!target) return false;
    const tag = target.tagName ? String(target.tagName).toLowerCase() : '';
    if (tag === 'input' || tag === 'textarea' || tag === 'select' || tag === 'option') return true;
    if (target.isContentEditable) return true;
    if (typeof target.closest === 'function') {
      if (target.closest('[role="dialog"], [role="menu"], .navbar-notifications-panel, .profile-dropdown, .kl-media-menu, .kl-mobile-nav-drawer')) {
        return true;
      }
    }
    return false;
  }

  function mountDesktopFullpage(options) {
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
    const activeWheelOpts = signal ? { passive: false, signal } : { passive: false };
    let destroyed = false;

    const mainEl = typeof d.getElementById === 'function' ? d.getElementById('mainContent') : null;
    const rail = typeof d.getElementById === 'function' ? d.getElementById('klDocRail') : null;
    const railLinks = rail && typeof rail.querySelectorAll === 'function'
      ? Array.from(rail.querySelectorAll('[data-rail-target]'))
      : [];

    // Locked HOME04 Desktop timing parameters
    const TRANSITION_MS = opts.transitionMs || 740;
    const SETTLE_MS = opts.settleMs || 440;
    const ENTRANCE_MS = opts.entranceMs || 1020;
    const WHEEL_COOLDOWN_MS = opts.wheelCooldownMs || 520;
    const REVERSE_THRESHOLD_MS = opts.reverseThresholdMs || 105;
    const SETTLE_DEBOUNCE_MS = opts.settleDebounceMs || 150;

    let activeIndex = 0;
    let committedSceneIndex = 0;
    let isAnimating = false;
    let animRaf = 0;
    let animDir = 0;
    let animStartTime = 0;
    let animTargetIndex = 0;
    let lastTransitionDurationMs = 0;

    let wheelCooldownUntil = 0;
    let wheelAccum = 0;
    let wheelResetTimer = 0;
    let settleTimer = 0;
    let resizeTimer = 0;
    let bootMediaTimer = 0;

    let activeVideoScene = null;
    let mediaToken = 0;
    let attachedVideoCount = 0;

    const sceneVideoEls = new Map();
    const visRatios = new Map();
    const sceneStates = new Map();
    const sceneGen = new Map();
    const entranceTimers = new Map();
    const replayCounts = new Map();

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

    function isStaticMode() {
      return policy ? policy.getEffectiveMode() === 'static' : isReduced();
    }

    function isFullpageActive() {
      return !destroyed && !isReduced();
    }

    function canPlayVideo() {
      return !destroyed && (policy ? policy.canPlayVideo() : !isReduced());
    }

    // -------------------------------------------------------------------------
    // DEFERRED WEBGL2 INK-BLEED SEAM (TRY/CATCH HARDENED + REDUCED-MOTION SAFE)
    // -------------------------------------------------------------------------
    let inkSeamStrip = null;
    let seamIdleHandle = 0;
    let seamTimeoutHandle = 0;
    const seamCanvas = typeof d.getElementById === 'function' ? d.getElementById('heroSeamCanvas') : null;
    const seamSvg = typeof d.getElementById === 'function' ? d.getElementById('heroSeamSvg') : null;

    function teardownInkSeam() {
      if (seamIdleHandle && typeof w.cancelIdleCallback === 'function') {
        w.cancelIdleCallback(seamIdleHandle);
        seamIdleHandle = 0;
      }
      clearTimeout(seamTimeoutHandle);
      seamTimeoutHandle = 0;
      if (inkSeamStrip) {
        try { inkSeamStrip.destroy(); } catch (_err) {}
        inkSeamStrip = null;
      }
      if (seamCanvas) {
        seamCanvas.hidden = true;
        seamCanvas.setAttribute('hidden', '');
      }
      if (seamSvg) {
        seamSvg.hidden = false;
        seamSvg.removeAttribute('hidden');
      }
    }

    function mountDeferredInkSeam() {
      if (destroyed || !seamCanvas || !w.KiemLaiInkSeam || isReduced()) return;
      try {
        seamCanvas.hidden = false;
        seamCanvas.removeAttribute('hidden');
        inkSeamStrip = w.KiemLaiInkSeam.createInkSeamStrip(seamCanvas, {
          paperVar: '--kl-home-novel-bg',
          win: w,
          doc: d,
          onContextLost: function () {
            teardownInkSeam();
          }
        });
        if (inkSeamStrip && inkSeamStrip.supported) {
          if (seamSvg) {
            seamSvg.hidden = true;
            seamSvg.setAttribute('hidden', '');
          }
        } else {
          teardownInkSeam();
        }
      } catch (_err) {
        teardownInkSeam();
      }
    }

    function scheduleInkSeamUpgrade() {
      if (!seamCanvas || isReduced()) return;
      const webglSrc = opts.webglScriptSrc
        || (mainEl && typeof mainEl.getAttribute === 'function' ? mainEl.getAttribute('data-script-webgl') : null);
      const runUpgrade = function () {
        seamIdleHandle = 0;
        seamTimeoutHandle = 0;
        if (destroyed || isReduced()) return;
        const loader = opts.loadScript
          || (w.KiemLaiResponsiveCoordinator && w.KiemLaiResponsiveCoordinator.loadScript);
        if (w.KiemLaiInkSeam) {
          mountDeferredInkSeam();
        } else if (webglSrc && typeof loader === 'function') {
          loader(webglSrc, function () { return !!w.KiemLaiInkSeam; }).then(function () {
            if (!destroyed && !isReduced()) mountDeferredInkSeam();
          }).catch(function () {
            teardownInkSeam();
          });
        }
      };

      seamTimeoutHandle = setTimeout(function () {
        seamTimeoutHandle = 0;
        if (destroyed || isReduced()) return;
        if (typeof w.requestIdleCallback === 'function') {
          seamIdleHandle = w.requestIdleCallback(runUpgrade, { timeout: 600 });
        } else {
          runUpgrade();
        }
      }, 260);
    }

    scenes.forEach(function (sc, idx) {
      sceneVideoEls.set(sc, typeof sc.querySelector === 'function' ? sc.querySelector('video.kl-scene__video') : null);
      visRatios.set(sc, idx === 0 ? 1 : 0);
      sceneStates.set(sc.id, 'waiting');
      sceneGen.set(sc.id, 0);
      replayCounts.set(sc.id, 0);
    });

    function getSceneTargetY(idx) {
      const clamped = Math.max(0, Math.min(scenes.length - 1, idx));
      if (clamped === 0) return 0; // Keep Stage04 60px navbar above Hero
      const el = scenes[clamped];
      const docTop = Math.round(el.getBoundingClientRect().top + (w.scrollY || 0));
      const maxScroll = Math.max(0, (d.documentElement ? d.documentElement.scrollHeight : 0) - (w.innerHeight || 900));
      return Math.min(maxScroll, Math.max(0, docTop));
    }

    function getNearestSceneIndex() {
      const y = w.scrollY || 0;
      let bestIdx = 0;
      let bestDist = Infinity;
      for (let i = 0; i < scenes.length; i++) {
        const dist = Math.abs(y - getSceneTargetY(i));
        if (dist < bestDist) {
          bestDist = dist;
          bestIdx = i;
        }
      }
      return bestIdx;
    }

    function getPlayingVideoCount() {
      let n = 0;
      sceneVideoEls.forEach(function (v) { if (v && !v.paused && !v.ended) n++; });
      return n;
    }

    // -------------------------------------------------------------------------
    // A. GENERATION-GUARDED SCENE ENTRANCE & DEPARTURE RE-ARMING
    // -------------------------------------------------------------------------
    function triggerSceneEntrance(sc) {
      if (destroyed || !sc) return;
      if (isStaticMode()) {
        clearTimeout(entranceTimers.get(sc.id));
        sceneGen.set(sc.id, (sceneGen.get(sc.id) || 0) + 1);
        sc.classList.remove('is-waiting', 'is-animating', 'is-holding');
        if (w.KiemLaiHomeTextMotion && typeof w.KiemLaiHomeTextMotion.deactivateScene === 'function') {
          w.KiemLaiHomeTextMotion.deactivateScene(sc);
        }
        sceneStates.set(sc.id, 'settled');
        return;
      }

      clearTimeout(entranceTimers.get(sc.id));
      const gen = (sceneGen.get(sc.id) || 0) + 1;
      sceneGen.set(sc.id, gen);

      sc.classList.remove('is-waiting', 'is-animating', 'is-holding');
      void sc.offsetWidth;
      sc.classList.add('is-animating');
      if (w.KiemLaiHomeTextMotion && typeof w.KiemLaiHomeTextMotion.activateScene === 'function') {
        w.KiemLaiHomeTextMotion.activateScene(sc, 'desktop');
      }
      sceneStates.set(sc.id, 'animating');
      replayCounts.set(sc.id, (replayCounts.get(sc.id) || 0) + 1);

      const tid = setTimeout(function () {
        if (destroyed || sceneGen.get(sc.id) !== gen) return;
        sc.classList.remove('is-animating');
        if (!isStaticMode()) sc.classList.add('is-holding');
        sceneStates.set(sc.id, 'settled');
        emitState('entrance-settled');
      }, ENTRANCE_MS);
      entranceTimers.set(sc.id, tid);
    }

    function resetSceneForReplay(sc) {
      if (destroyed || !sc || isStaticMode()) return;
      if (d.activeElement && typeof sc.contains === 'function' && sc.contains(d.activeElement)) return;
      clearTimeout(entranceTimers.get(sc.id));
      sceneGen.set(sc.id, (sceneGen.get(sc.id) || 0) + 1);
      sc.classList.remove('is-animating', 'is-holding');
      sc.classList.add('is-waiting');
      if (w.KiemLaiHomeTextMotion && typeof w.KiemLaiHomeTextMotion.deactivateScene === 'function') {
        w.KiemLaiHomeTextMotion.deactivateScene(sc);
      }
      sceneStates.set(sc.id, 'waiting');
    }

    function rearmDepartedScenes(keepIdx) {
      if (destroyed || isStaticMode()) return;
      const vh = w.innerHeight || 900;
      scenes.forEach(function (sc, i) {
        if (i === keepIdx) return;
        const rect = sc.getBoundingClientRect();
        if ((rect.bottom <= 4 || rect.top >= vh - 4) && sceneStates.get(sc.id) !== 'waiting') {
          resetSceneForReplay(sc);
        }
      });
    }

    const IO = w.IntersectionObserver || (typeof IntersectionObserver !== 'undefined' ? IntersectionObserver : null);
    const entryIO = IO ? new IO(function (entries) {
      if (destroyed) return;
      entries.forEach(function (entry) {
        const sc = entry.target;
        if (isAnimating && sc !== scenes[animTargetIndex]) return;
        if (entry.isIntersecting && entry.intersectionRatio >= 0.20) {
          if (sceneStates.get(sc.id) === 'waiting') {
            triggerSceneEntrance(sc);
          }
        }
      });
    }, { threshold: [0.20, 0.40] }) : null;

    const resetIO = IO ? new IO(function (entries) {
      if (destroyed) return;
      entries.forEach(function (entry) {
        const sc = entry.target;
        if (sc === scenes[activeIndex] || (isAnimating && sc === scenes[animTargetIndex])) return;
        if (!entry.isIntersecting && entry.intersectionRatio === 0) {
          if (sceneStates.get(sc.id) !== 'waiting') {
            resetSceneForReplay(sc);
          }
        }
      });
    }, { rootMargin: '0px', threshold: 0 }) : null;

    // -------------------------------------------------------------------------
    // B. SMOOTH VERTICAL DOCUMENT ANIMATOR (740ms)
    // -------------------------------------------------------------------------
    function cancelScrollAnim() {
      if (animRaf && typeof w.cancelAnimationFrame === 'function') {
        w.cancelAnimationFrame(animRaf);
      }
      animRaf = 0;
      isAnimating = false;
      animDir = 0;
    }

    function scrollToScene(targetIdx, durationOverride, useSettleCurve) {
      if (destroyed) return;
      const idx = Math.max(0, Math.min(scenes.length - 1, Number(targetIdx)));
      const targetY = getSceneTargetY(idx);
      const startY = w.scrollY || 0;
      const dist = targetY - startY;

      clearTimeout(settleTimer);
      cancelScrollAnim();

      activeIndex = idx;
      syncRailAppearance(scenes[idx]);

      if (Math.abs(dist) < 2 || isReduced() || typeof w.requestAnimationFrame !== 'function') {
        if (typeof w.scrollTo === 'function') w.scrollTo(0, targetY);
        committedSceneIndex = idx;
        lastTransitionDurationMs = 0;
        rearmDepartedScenes(idx);
        if (sceneStates.get(scenes[idx].id) === 'waiting') triggerSceneEntrance(scenes[idx]);
        emitState('settled');
        return;
      }

      const vh = w.innerHeight || 900;
      const targetRect = scenes[idx].getBoundingClientRect();
      if ((targetRect.bottom <= 4 || targetRect.top >= vh - 4) && sceneStates.get(scenes[idx].id) !== 'waiting') {
        resetSceneForReplay(scenes[idx]);
      }

      const dur = durationOverride || TRANSITION_MS;
      const easeFn = useSettleCurve ? easeOutCubic : cinematicEase;

      isAnimating = true;
      animDir = dist > 0 ? 1 : -1;
      animStartTime = nowMs();
      animTargetIndex = idx;
      emitState('traveling');

      function step(now) {
        if (destroyed) return;
        const elapsed = now - animStartTime;
        const t = Math.min(1, elapsed / dur);
        if (typeof w.scrollTo === 'function') {
          w.scrollTo(0, Math.round(startY + dist * easeFn(t)));
        }

        if (sceneStates.get(scenes[idx].id) === 'waiting') {
          const curVh = w.innerHeight || 900;
          const r = scenes[idx].getBoundingClientRect();
          if (r.top < curVh * 0.82 && r.bottom > curVh * 0.18) {
            triggerSceneEntrance(scenes[idx]);
          }
        }

        if (t < 1) {
          animRaf = w.requestAnimationFrame(step);
        } else {
          if (typeof w.scrollTo === 'function') w.scrollTo(0, targetY);
          lastTransitionDurationMs = Math.round(now - animStartTime);
          isAnimating = false;
          animRaf = 0;
          animDir = 0;
          activeIndex = idx;
          committedSceneIndex = idx;

          rearmDepartedScenes(idx);
          if (sceneStates.get(scenes[idx].id) === 'waiting') triggerSceneEntrance(scenes[idx]);

          syncRailAppearance(scenes[idx]);
          selectPrimaryVisibleScene();
          emitState('settled');
        }
      }

      animRaf = w.requestAnimationFrame(step);
    }

    function shouldAllowInternalScroll(scene, dir) {
      if (!scene) return false;
      const vh = w.innerHeight || 900;
      const rect = scene.getBoundingClientRect();
      if (scene.offsetHeight <= vh + 24) return false;
      if (dir > 0 && rect.bottom > vh + 14) return true;
      if (dir < 0 && rect.top < -14) return true;
      return false;
    }

    function onWheel(e) {
      if (!isFullpageActive() || !e || e.ctrlKey) return;
      if (isStage04OverlayOpen(d) || isInteractiveControlTarget(e.target)) return;
      const dir = e.deltaY > 0 ? 1 : (e.deltaY < 0 ? -1 : 0);
      if (!dir) return;

      const curIdx = isAnimating ? animTargetIndex : getNearestSceneIndex();
      if (!isAnimating && shouldAllowInternalScroll(scenes[curIdx], dir)) return;

      if (typeof e.preventDefault === 'function') e.preventDefault();
      clearTimeout(settleTimer);

      const now = nowMs();
      if (isAnimating) {
        if (dir === animDir) return;
        if (now - animStartTime < REVERSE_THRESHOLD_MS) return;
        const revIdx = Math.max(0, Math.min(scenes.length - 1, animTargetIndex + dir));
        if (revIdx !== animTargetIndex) {
          wheelCooldownUntil = now + 380;
          scrollToScene(revIdx, TRANSITION_MS);
        }
        return;
      }

      if (now < wheelCooldownUntil) return;

      wheelAccum += e.deltaY;
      clearTimeout(wheelResetTimer);
      wheelResetTimer = setTimeout(function () { wheelAccum = 0; }, 120);

      if (Math.abs(wheelAccum) >= 14) {
        const stepDir = wheelAccum > 0 ? 1 : -1;
        wheelAccum = 0;
        const nextIdx = Math.max(0, Math.min(scenes.length - 1, curIdx + stepDir));
        if (nextIdx !== curIdx) {
          wheelCooldownUntil = now + WHEEL_COOLDOWN_MS;
          scrollToScene(nextIdx, TRANSITION_MS);
        }
      }
    }

    function onKeyDown(e) {
      if (!isFullpageActive() || !e) return;
      if (isStage04OverlayOpen(d) || isInteractiveControlTarget(e.target)) return;

      const curIdx = isAnimating ? animTargetIndex : getNearestSceneIndex();
      if (e.key === 'ArrowDown' || e.key === 'PageDown') {
        if (shouldAllowInternalScroll(scenes[curIdx], 1)) return;
        if (typeof e.preventDefault === 'function') e.preventDefault();
        scrollToScene(curIdx + 1);
      } else if (e.key === 'ArrowUp' || e.key === 'PageUp') {
        if (shouldAllowInternalScroll(scenes[curIdx], -1)) return;
        if (typeof e.preventDefault === 'function') e.preventDefault();
        scrollToScene(curIdx - 1);
      } else if (e.key === 'Home') {
        if (typeof e.preventDefault === 'function') e.preventDefault();
        scrollToScene(0);
      } else if (e.key === 'End') {
        if (typeof e.preventDefault === 'function') e.preventDefault();
        scrollToScene(scenes.length - 1);
      }
    }

    function onNativeScroll() {
      if (destroyed || isAnimating) return;
      const nearest = getNearestSceneIndex();
      activeIndex = nearest;
      syncRailAppearance(scenes[nearest]);

      if (!isFullpageActive() || isStage04OverlayOpen(d)) return;
      clearTimeout(settleTimer);
      settleTimer = setTimeout(function () {
        if (destroyed || isAnimating || !isFullpageActive() || isStage04OverlayOpen(d)) return;
        const idx = getNearestSceneIndex();
        const sc = scenes[idx];
        if (sc && sc.offsetHeight > (w.innerHeight || 900) + 24) return;
        const targetY = getSceneTargetY(idx);
        if (Math.abs((w.scrollY || 0) - targetY) > 12) {
          scrollToScene(idx, SETTLE_MS, true);
        } else {
          committedSceneIndex = idx;
          rearmDepartedScenes(idx);
        }
      }, SETTLE_DEBOUNCE_MS);
    }

    // -------------------------------------------------------------------------
    // C. SINGLE-ACTIVE-VIDEO MANAGER (DESKTOP ASSETS ONLY) & RAIL SYNC
    // -------------------------------------------------------------------------
    function pauseAllExcept(keepScene) {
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

    function selectPrimaryVisibleScene() {
      if (destroyed) return;
      let bestVid = null;
      let bestScore = 0.35;

      scenes.forEach(function (sc) {
        const r = visRatios.get(sc) || 0;
        if (sc.getAttribute('data-video-desktop')) {
          const score = r + (sc === activeVideoScene ? 0.12 : 0);
          if (r >= 0.30 && score > bestScore) {
            bestScore = score;
            bestVid = sc;
          }
        }
      });

      if (policy && typeof policy.syncControls === 'function') policy.syncControls();
      if (!canPlayVideo() || !bestVid) {
        activeVideoScene = null;
        pauseAllExcept(null);
        return;
      }
      if (bestVid === activeVideoScene) {
        const v = sceneVideoEls.get(bestVid);
        if (v && v.paused && v.getAttribute('src') && typeof v.play === 'function') {
          const pp = v.play();
          if (pp && typeof pp.catch === 'function') pp.catch(function () {});
        }
        return;
      }

      activeVideoScene = bestVid;
      const token = ++mediaToken;
      pauseAllExcept(bestVid);

      const src = bestVid.getAttribute('data-video-desktop');
      const v = sceneVideoEls.get(bestVid);
      if (!src || !v) return;

      if (v.getAttribute('src') !== src) {
        v.setAttribute('src', src);
        attachedVideoCount++;
      }

      const revealVideo = function () {
        if (destroyed || token !== mediaToken || activeVideoScene !== bestVid || !canPlayVideo()) return;
        bestVid.classList.add('is-video-ready');
      };
      v.oncanplay = revealVideo;
      v.onplaying = revealVideo;
      v.onerror = function () { bestVid.classList.remove('is-video-ready'); };

      if (typeof v.play === 'function') {
        const p = v.play();
        if (p && typeof p.then === 'function') {
          p.then(function () { if (v.readyState >= 2) revealVideo(); })
            .catch(function () { bestVid.classList.remove('is-video-ready'); });
        }
      }
    }

    function syncRailAppearance(activeScene) {
      if (!rail || !activeScene) return;
      const theme = d.documentElement && d.documentElement.getAttribute('data-theme') === 'dark' ? 'dark' : 'light';
      let tone = activeScene.getAttribute('data-tone') || 'dark';
      if (tone === 'theme') tone = theme;
      if (tone === 'novel-adaptive') tone = theme === 'dark' ? 'dark' : 'light';
      rail.setAttribute('data-tone', tone);
      railLinks.forEach(function (a) {
        if (a.getAttribute('data-rail-target') === activeScene.id) a.setAttribute('aria-current', 'location');
        else a.removeAttribute('aria-current');
      });
    }

    const mediaIO = IO ? new IO(function (entries) {
      if (destroyed) return;
      entries.forEach(function (e) { visRatios.set(e.target, e.intersectionRatio); });
      selectPrimaryVisibleScene();
    }, { threshold: [0, 0.20, 0.40, 0.60, 0.80] }) : null;

    function getState(eventName) {
      return {
        mode: 'desktop',
        event: eventName || 'status',
        activeIndex,
        committedSceneIndex,
        activeSceneId: scenes[activeIndex] ? scenes[activeIndex].id : '',
        isAnimating,
        fullpageActive: isFullpageActive(),
        scrollY: Math.round(w.scrollY || 0),
        targetY: getSceneTargetY(activeIndex),
        alignmentErrorPx: Math.abs(Math.round(w.scrollY || 0) - getSceneTargetY(activeIndex)),
        lastTransitionDurationMs,
        config: { TRANSITION_MS, SETTLE_MS, ENTRANCE_MS, WHEEL_COOLDOWN_MS, REVERSE_THRESHOLD_MS, SETTLE_DEBOUNCE_MS },
        effectiveMediaMode: policy ? policy.getEffectiveMode() : 'enhanced',
        playingVideos: getPlayingVideoCount(),
        attachedVideos: attachedVideoCount,
        activeVideoId: activeVideoScene ? activeVideoScene.id : null,
        sceneStates: Object.fromEntries(sceneStates.entries()),
        replayCounts: Object.fromEntries(replayCounts.entries()),
        reduced: isReduced(),
        webglActive: !!(inkSeamStrip && inkSeamStrip.supported && !inkSeamStrip.isLost())
      };
    }

    function emitState(eventName) {
      if (destroyed || typeof w.dispatchEvent !== 'function') return;
      try {
        const Ctor = typeof w.CustomEvent === 'function' ? w.CustomEvent : (typeof CustomEvent === 'function' ? CustomEvent : null);
        if (Ctor) w.dispatchEvent(new Ctor('kl:fullpagestate', { detail: getState(eventName) }));
      } catch (_err) {}
    }

    // -------------------------------------------------------------------------
    // D. STAGE04 THEME OBSERVER (F-04) & ABORTCONTROLLER-MANAGED BINDINGS
    // -------------------------------------------------------------------------
    let themeObserver = null;
    function onThemeAttributeMutated() {
      if (destroyed) return;
      syncRailAppearance(scenes[activeIndex]);
      if (inkSeamStrip && inkSeamStrip.supported) {
        try { inkSeamStrip.render(0.38, 0); } catch (_err) { teardownInkSeam(); }
      }
    }
    const MO = w.MutationObserver || (typeof MutationObserver !== 'undefined' ? MutationObserver : null);
    if (MO && d.documentElement) {
      themeObserver = new MO(onThemeAttributeMutated);
      themeObserver.observe(d.documentElement, { attributes: true, attributeFilter: ['data-theme'] });
    }

    if (typeof d.querySelectorAll === 'function') {
      d.querySelectorAll('[data-scroll-to]').forEach(function (el) {
        el.addEventListener('click', function (e) {
          if (e && typeof e.preventDefault === 'function') e.preventDefault();
          const id = el.getAttribute('data-scroll-to');
          const idx = scenes.findIndex(function (s) { return s.id === id; });
          if (idx === -1) return;
          if (isFullpageActive()) scrollToScene(idx);
          else if (typeof scenes[idx].scrollIntoView === 'function') {
            scenes[idx].scrollIntoView({ behavior: isReduced() ? 'auto' : 'smooth', block: 'start' });
          }
        }, listenerOpts);
      });
    }

    scenes.forEach(function (sc) {
      if (typeof sc.addEventListener === 'function') {
        sc.addEventListener('focusin', function () {
          if (sceneStates.get(sc.id) === 'waiting') triggerSceneEntrance(sc);
        }, listenerOpts);
      }
    });

    w.addEventListener('wheel', onWheel, activeWheelOpts);
    w.addEventListener('keydown', onKeyDown, listenerOpts);
    w.addEventListener('scroll', onNativeScroll, passiveOpts);

    if (typeof d.addEventListener === 'function') {
      d.addEventListener('visibilitychange', function () {
        if (d.hidden) pauseAllExcept(null);
        else { activeVideoScene = null; selectPrimaryVisibleScene(); }
      }, listenerOpts);
    }

    w.addEventListener('pageshow', function (e) {
      if (destroyed) return;
      if (e && e.persisted) {
        const nearest = getNearestSceneIndex();
        activeIndex = nearest;
        if (sceneStates.get(scenes[nearest].id) === 'waiting') triggerSceneEntrance(scenes[nearest]);
        activeVideoScene = null;
        selectPrimaryVisibleScene();
      }
    }, listenerOpts);

    w.addEventListener('resize', function () {
      clearTimeout(resizeTimer);
      resizeTimer = setTimeout(function () {
        if (destroyed) return;
        if (isFullpageActive() && !isAnimating) {
          const sc = scenes[activeIndex];
          if (sc && sc.offsetHeight <= (w.innerHeight || 900) + 24 && typeof w.scrollTo === 'function') {
            w.scrollTo(0, getSceneTargetY(activeIndex));
          }
        }
        activeVideoScene = null;
        selectPrimaryVisibleScene();
      }, 120);
    }, passiveOpts);

    w.addEventListener('kl:mediapolicychange', function (e) {
      const prevEff = e && e.detail ? e.detail.prevEffective : null;
      const eff = policy ? policy.getEffectiveMode() : 'enhanced';
      if (isReduced()) {
        teardownInkSeam();
      }
      if (eff === 'static') {
        cancelScrollAnim();
        pauseAllExcept(null);
        activeVideoScene = null;
        scenes.forEach(function (sc) {
          clearTimeout(entranceTimers.get(sc.id));
          sceneGen.set(sc.id, (sceneGen.get(sc.id) || 0) + 1);
          sc.classList.remove('is-waiting', 'is-animating', 'is-holding');
          if (w.KiemLaiHomeTextMotion && typeof w.KiemLaiHomeTextMotion.deactivateScene === 'function') {
            w.KiemLaiHomeTextMotion.deactivateScene(sc);
          }
          sceneStates.set(sc.id, 'settled');
        });
      } else {
        if (prevEff === 'static') rearmDepartedScenes(activeIndex);
        activeVideoScene = null;
        selectPrimaryVisibleScene();
      }
    }, listenerOpts);

    // -------------------------------------------------------------------------
    // E. BOOT
    // -------------------------------------------------------------------------
    const initialIdx = opts.initialSceneId
      ? Math.max(0, scenes.findIndex(function (s) { return s.id === opts.initialSceneId; }))
      : 0;
    activeIndex = initialIdx;
    committedSceneIndex = initialIdx;

    if ((opts.preservePosition || initialIdx > 0) && typeof w.scrollTo === 'function') {
      w.scrollTo(0, getSceneTargetY(initialIdx));
    }

    scenes.forEach(function (sc, idx) {
      sc.classList.remove('is-waiting', 'is-animating', 'is-holding', 'is-video-ready');
      if (entryIO) entryIO.observe(sc);
      if (resetIO) resetIO.observe(sc);
      if (mediaIO) mediaIO.observe(sc);
      if (isStaticMode()) {
        sceneStates.set(sc.id, 'settled');
      } else if (idx === initialIdx) {
        if (opts.preservePosition) {
          sc.classList.add('is-holding');
          sceneStates.set(sc.id, 'settled');
        } else {
          triggerSceneEntrance(sc);
        }
      } else {
        const rect = sc.getBoundingClientRect();
        const vh = w.innerHeight || 900;
        if (rect.top < vh * 0.78 && rect.bottom > vh * 0.22) {
          triggerSceneEntrance(sc);
        } else {
          sc.classList.add('is-waiting');
          sceneStates.set(sc.id, 'waiting');
        }
      }
    });

    syncRailAppearance(scenes[initialIdx]);
    if (policy && typeof policy.syncControls === 'function') policy.syncControls();
    scheduleInkSeamUpgrade();
    bootMediaTimer = setTimeout(function () { selectPrimaryVisibleScene(); }, 320);

    function destroy() {
      if (destroyed) return scenes[activeIndex] ? scenes[activeIndex].id : 'sceneHero';
      const lastSceneId = scenes[activeIndex] ? scenes[activeIndex].id : 'sceneHero';
      destroyed = true;

      if (ac) ac.abort();
      if (themeObserver) {
        themeObserver.disconnect();
        themeObserver = null;
      }
      if (entryIO) entryIO.disconnect();
      if (resetIO) resetIO.disconnect();
      if (mediaIO) mediaIO.disconnect();

      cancelScrollAnim();
      clearTimeout(wheelResetTimer);
      clearTimeout(settleTimer);
      clearTimeout(resizeTimer);
      clearTimeout(bootMediaTimer);
      entranceTimers.forEach(function (t) { clearTimeout(t); });
      entranceTimers.clear();

      mediaToken++;
      activeVideoScene = null;
      scenes.forEach(function (sc) {
        sceneGen.set(sc.id, (sceneGen.get(sc.id) || 0) + 1);
        sc.classList.remove('is-waiting', 'is-animating', 'is-holding', 'is-video-ready');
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

      teardownInkSeam();
      return lastSceneId;
    }

    return {
      mode: 'desktop',
      scrollToScene,
      getState,
      getSceneTargetY,
      getActiveSceneId: function () { return scenes[activeIndex] ? scenes[activeIndex].id : 'sceneHero'; },
      simulateThemeChangeForTest: onThemeAttributeMutated,
      destroy
    };
  }

  return {
    cinematicEase,
    easeOutCubic,
    isStage04OverlayOpen,
    isInteractiveControlTarget,
    mountDesktopFullpage
  };
});
