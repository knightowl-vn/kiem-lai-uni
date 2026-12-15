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
        if (entry.isIntersecting && entry.intersectionRatio >= 0.18) {
          if (sceneStates.get(sc.id) === 'waiting') {
            triggerSceneEntrance(sc, 'viewport-entry', true);
          }
        }
      });
    }, { threshold: [0.18, 0.35] }) : null;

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

    w.addEventListener('scroll', function () {
      if (destroyed) return;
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
    }, passiveOpts);

    const onOrientationOrResize = function () {
      clearTimeout(orientationTimer);
      orientationTimer = setTimeout(function () {
        if (destroyed) return;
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
          if (!target || typeof target.scrollIntoView !== 'function') return;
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
      }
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
    resolveTouchVideoSrc,
    mountMobileCinema
  };
});
