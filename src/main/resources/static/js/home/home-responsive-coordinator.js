/* ============================================================================
 * KIEM LAI UNIVERSE — UIUX-HOME06B.2 RESPONSIVE INTERACTION COORDINATOR
 * ============================================================================
 * Single Authoritative Eligibility, Conditional Engine Loading & Lifecycle:
 * - Desktop fullpage activates ONLY when:
 *     (min-width: 900px) AND (pointer: fine) AND (hover: hover)
 * - Layout tier (data-home-layout="desktop|mobile") stays independently bound
 *   to viewport width >= 900px via KiemLaiHomeVisualRuntime.
 * - Closes Risk A (F-01):
 *   - Removes failed <script> DOM node & evicts promise cache on error.
 *   - Requires dataset.klLoaded === 'true' + verified engine global registration.
 *   - Bounded safe retries; NEVER mounts Mobile engine in Desktop mode.
 *   - Restores full visible static content (removes kl-js-enhanced) on failure.
 * - Closes Risk B (F-02):
 *   - Preserves pendingPreservedSceneId across overlapping async switches.
 *   - Computes findMostVisibleSceneId() unconditionally on switches.
 *   - Generation fencing (switchGen) discards stale async completions.
 * - Reads Thymeleaf-resolved script URLs from #mainContent data-script-*.
 * - Supports initial location.hash scene & bfcache pageshow recovery.
 * - Zero prototype URL query overrides in production.
 * ============================================================================ */

(function (root, factory) {
  'use strict';
  if (typeof module === 'object' && typeof module.exports === 'object') {
    module.exports = factory();
  } else {
    const api = factory();
    root.KiemLaiResponsiveCoordinator = api;
    if (typeof window !== 'undefined' && typeof document !== 'undefined') {
      const boot = function () {
        if (!window.__klHome) {
          window.__klHome = api.mount();
        }
      };
      if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', boot);
      } else {
        boot();
      }
    }
  }
})(typeof globalThis !== 'undefined' ? globalThis : typeof window !== 'undefined' ? window : this, function () {
  'use strict';

  const DESKTOP_ELIGIBLE_QUERY = '(min-width: 900px) and (pointer: fine) and (hover: hover)';
  const MAX_SCRIPT_RETRIES = 2;
  const CORE_SCENE_IDS = new Set([
    'sceneHero', 'sceneNovel', 'sceneScreen', 'sceneWiki', 'sceneCommunity', 'sceneFooter'
  ]);
  const CUSTOM_SCENE_ID_PATTERN = /^sceneCustom_[A-Z0-9]{8,32}$/;

  function isValidSceneId(candidate, doc) {
    if (!candidate || typeof candidate !== 'string') return false;
    if (!CORE_SCENE_IDS.has(candidate) && !CUSTOM_SCENE_ID_PATTERN.test(candidate)) return false;
    if (doc && typeof doc.getElementById === 'function') {
      const el = doc.getElementById(candidate);
      if (el) return true;
      // Allow core IDs in lightweight unit tests without full DOM, require DOM presence for custom IDs
      return CORE_SCENE_IDS.has(candidate);
    }
    return true;
  }

  function resolveHashSceneId(win, doc) {
    if (!win || !win.location || !win.location.hash) return null;
    const raw = String(win.location.hash).replace(/^#/, '').trim();
    return isValidSceneId(raw, doc || (win && win.document)) ? raw : null;
  }

  function resolveHomeMode(win) {
    const w = win || (typeof window !== 'undefined' ? window : null);
    if (!w) return 'mobile';
    if (typeof w.matchMedia === 'function') {
      try {
        return w.matchMedia(DESKTOP_ELIGIBLE_QUERY).matches ? 'desktop' : 'mobile';
      } catch (_err) {
        // Fallback below
      }
    }
    return (w.innerWidth || 0) >= 900 ? 'desktop' : 'mobile';
  }

  function createScriptLoader(doc) {
    const d = doc || (typeof document !== 'undefined' ? document : null);
    const loadedScripts = new Map();
    const retryCounts = new Map();

    function loadScript(src, verifyRegistered) {
      if (!src || !d) return Promise.reject(new Error('Missing script src or document'));
      if (typeof verifyRegistered === 'function' && verifyRegistered()) {
        return Promise.resolve();
      }
      if (loadedScripts.has(src)) {
        return loadedScripts.get(src);
      }

      const attemptLoad = function () {
        return new Promise(function (resolve, reject) {
          const existing = typeof d.querySelector === 'function'
            ? d.querySelector('script[src="' + src + '"]')
            : null;
          if (existing && (
            (existing.dataset && existing.dataset.klLoaded === 'true') ||
            (typeof existing.getAttribute === 'function' && existing.getAttribute('data-kl-loaded') === 'true')
          )) {
            if (typeof verifyRegistered !== 'function' || verifyRegistered()) {
              resolve();
              return;
            }
          }
          // Remove any stale/failed unverified script node before retrying (Risk A fix)
          if (existing && existing.parentNode) {
            existing.parentNode.removeChild(existing);
          }

          const s = d.createElement('script');
          s.src = src;
          s.async = false;

          s.onload = function () {
            if (s.dataset) {
              s.dataset.klLoaded = 'true';
            } else if (typeof s.setAttribute === 'function') {
              s.setAttribute('data-kl-loaded', 'true');
            }
            if (typeof verifyRegistered === 'function' && !verifyRegistered()) {
              if (s.parentNode) s.parentNode.removeChild(s);
              loadedScripts.delete(src);
              reject(new Error('Script loaded without registering expected engine: ' + src));
              return;
            }
            retryCounts.delete(src);
            resolve();
          };

          s.onerror = function () {
            if (s.parentNode) s.parentNode.removeChild(s);
            loadedScripts.delete(src);
            reject(new Error('Failed to load script: ' + src));
          };

          (d.head || d.documentElement || d.body).appendChild(s);
        });
      };

      const p = attemptLoad().catch(function (err) {
        const count = (retryCounts.get(src) || 0) + 1;
        retryCounts.set(src, count);
        loadedScripts.delete(src);
        if (count < MAX_SCRIPT_RETRIES) {
          return loadScript(src, verifyRegistered);
        }
        throw err;
      });

      loadedScripts.set(src, p);
      return p;
    }

    return {
      loadScript,
      getLoadedKeys: function () { return Array.from(loadedScripts.keys()); },
      clearForTest: function () { loadedScripts.clear(); retryCounts.clear(); }
    };
  }

  function findMostVisibleSceneId(doc, win) {
    const d = doc || (typeof document !== 'undefined' ? document : null);
    const w = win || (typeof window !== 'undefined' ? window : null);
    if (!d || typeof d.querySelectorAll !== 'function') return null;
    const scenes = Array.from(d.querySelectorAll('.kl-scene[data-scene-id]'));
    if (!scenes.length) return null;
    const vh = (w && w.innerHeight) || 844;
    let bestId = null;
    let bestVisiblePx = 0;
    scenes.forEach(function (sc) {
      const r = sc.getBoundingClientRect();
      const vis = Math.max(0, Math.min(r.bottom, vh) - Math.max(r.top, 0));
      if (vis > bestVisiblePx) {
        bestVisiblePx = vis;
        bestId = sc.id;
      }
    });
    return bestId;
  }

  function mount(options) {
    const opts = options || {};
    const d = opts.doc || (typeof document !== 'undefined' ? document : null);
    const w = opts.win || (typeof window !== 'undefined' ? window : null);
    if (!d || !w) return null;

    const mainEl = typeof d.getElementById === 'function' ? d.getElementById('mainContent') : null;
    const scriptDesktop = opts.desktopScriptSrc
      || (mainEl && typeof mainEl.getAttribute === 'function' ? mainEl.getAttribute('data-script-desktop') : null)
      || '/js/home/home-desktop-fullpage.js';
    const scriptMobile = opts.mobileScriptSrc
      || (mainEl && typeof mainEl.getAttribute === 'function' ? mainEl.getAttribute('data-script-mobile') : null)
      || '/js/home/home-mobile-cinema.js';
    const scriptWebgl = opts.webglScriptSrc
      || (mainEl && typeof mainEl.getAttribute === 'function' ? mainEl.getAttribute('data-script-webgl') : null)
      || '/js/home/home-webgl-ink-seam.js';

    const loaderObj = opts.scriptLoader || createScriptLoader(d);
    const loadScript = loaderObj.loadScript;
    const coordAc = typeof AbortController === 'function' ? new AbortController() : null;
    const signal = coordAc ? coordAc.signal : undefined;
    const listenerOpts = signal ? { signal } : false;
    const passiveOpts = signal ? { passive: true, signal } : { passive: true };

    let visualRuntime = null;
    if (w.KiemLaiHomeVisualRuntime && typeof w.KiemLaiHomeVisualRuntime.mountVisualRuntime === 'function') {
      visualRuntime = w.KiemLaiHomeVisualRuntime.mountVisualRuntime(d, w);
    }

    // Mark JS enhancement active ONLY once coordinator is running (restored on unrecoverable failure)
    if (d.documentElement && d.documentElement.classList) {
      d.documentElement.classList.add('kl-js-enhanced');
    }

    let activeMode = null;
    let pendingMode = null;
    let activeController = null;
    let pendingPreservedSceneId = opts.initialSceneId || resolveHashSceneId(w) || 'sceneHero';
    let switchGen = 0;
    let mountCount = 0;
    let destroyCount = 0;
    let switchCount = 0;
    let failureCount = 0;
    let reconcileTimer = 0;
    let destroyed = false;

    function isEngineRegistered(mode) {
      if (mode === 'desktop') {
        return !!(w.KiemLaiDesktopFullpage && typeof w.KiemLaiDesktopFullpage.mountDesktopFullpage === 'function');
      }
      return !!(w.KiemLaiMobileCinema && typeof w.KiemLaiMobileCinema.mountMobileCinema === 'function');
    }

    function ensureModeEngine(mode) {
      if (isEngineRegistered(mode)) return Promise.resolve();
      const src = mode === 'desktop' ? scriptDesktop : scriptMobile;
      return loadScript(src, function () { return isEngineRegistered(mode); });
    }

    function restoreStaticVisibleFallback() {
      if (d.documentElement) {
        if (d.documentElement.classList) d.documentElement.classList.remove('kl-js-enhanced');
        d.documentElement.removeAttribute('data-home-mode');
      }
      if (typeof d.querySelectorAll === 'function') {
        d.querySelectorAll('.kl-scene[data-scene-id]').forEach(function (sc) {
          sc.classList.remove('is-waiting', 'is-animating', 'is-holding', 'is-video-ready');
        });
      }
    }

    function activateMode(nextMode, isSwitch) {
      if (destroyed) return Promise.resolve();
      if (nextMode === activeMode && activeController && !pendingMode) return Promise.resolve();
      if (nextMode === pendingMode) return Promise.resolve();

      const myGen = ++switchGen;
      pendingMode = nextMode;

      // Risk B fix: capture current visible/active scene unconditionally BEFORE destroying controller
      if (isSwitch) {
        const visibleId = findMostVisibleSceneId(d, w);
        const ctrlId = activeController && typeof activeController.getActiveSceneId === 'function'
          ? activeController.getActiveSceneId()
          : null;
        pendingPreservedSceneId = visibleId || ctrlId || pendingPreservedSceneId || 'sceneHero';
      } else {
        pendingPreservedSceneId = opts.initialSceneId || resolveHashSceneId(w, d) || pendingPreservedSceneId || 'sceneHero';
      }

      if (activeController) {
        try {
          activeController.destroy();
          destroyCount++;
        } catch (_err) {}
        activeController = null;
      }

      if (d.documentElement) {
        if (d.documentElement.classList) d.documentElement.classList.add('kl-js-enhanced');
        d.documentElement.setAttribute('data-home-mode', nextMode);
      }

      if (w.KiemLaiHomeTextMotion && typeof w.KiemLaiHomeTextMotion.syncSceneModeAttribute === 'function'
          && typeof d.querySelectorAll === 'function') {
        Array.from(d.querySelectorAll('.kl-scene[data-scene-id]')).forEach(function (sc) {
          w.KiemLaiHomeTextMotion.syncSceneModeAttribute(sc, nextMode);
        });
      }

      return ensureModeEngine(nextMode).then(function () {
        if (destroyed || myGen !== switchGen) return; // Stale async completion fenced off (Risk B)

        // Risk A fix: strictly match exact requested mode — NEVER fall back to Mobile engine in Desktop mode!
        if (!isEngineRegistered(nextMode)) {
          throw new Error('Expected engine global missing after script load for mode: ' + nextMode);
        }

        pendingMode = null;
        activeMode = nextMode;
        const targetSceneId = pendingPreservedSceneId || 'sceneHero';

        if (nextMode === 'desktop') {
          activeController = w.KiemLaiDesktopFullpage.mountDesktopFullpage({
            doc: d,
            win: w,
            mediaPolicy: opts.mediaPolicy || w.KiemLaiMediaPolicy || null,
            loadScript,
            webglScriptSrc: scriptWebgl,
            initialSceneId: targetSceneId,
            preservePosition: !!isSwitch
          });
        } else {
          activeController = w.KiemLaiMobileCinema.mountMobileCinema({
            doc: d,
            win: w,
            mediaPolicy: opts.mediaPolicy || w.KiemLaiMediaPolicy || null,
            initialSceneId: targetSceneId,
            preservePosition: !!isSwitch
          });
        }

        if (!activeController) {
          throw new Error('Engine mount returned null for mode: ' + nextMode);
        }

        if (visualRuntime) visualRuntime.recalculateAll();

        mountCount++;
        if (isSwitch) switchCount++;

        if (typeof w.dispatchEvent === 'function') {
          try {
            const Ctor = typeof w.CustomEvent === 'function' ? w.CustomEvent : (typeof CustomEvent === 'function' ? CustomEvent : null);
            if (Ctor) {
              w.dispatchEvent(new Ctor('kl:homemodechange', {
                detail: {
                  mode: activeMode,
                  preservedSceneId: targetSceneId,
                  mountCount,
                  destroyCount,
                  switchCount
                }
              }));
            }
          } catch (_err) {}
        }
      }).catch(function () {
        if (destroyed || myGen !== switchGen) return;
        failureCount++;
        pendingMode = null;
        activeMode = null;
        activeController = null;
        // Risk A fallback: guarantee 100% visible static scenes with native scrolling on script failure
        restoreStaticVisibleFallback();
      });
    }

    function reconcile() {
      if (destroyed) return;
      if (visualRuntime) visualRuntime.recalculateAll();
      const desired = resolveHomeMode(w);
      if (desired !== (pendingMode || activeMode) || (!activeController && !pendingMode)) {
        activateMode(desired, true);
      }
    }

    function scheduleReconcile() {
      clearTimeout(reconcileTimer);
      reconcileTimer = setTimeout(reconcile, 90);
    }

    // Boot single initial controller
    const bootPromise = activateMode(resolveHomeMode(w), false);

    if (typeof w.matchMedia === 'function') {
      const queries = [DESKTOP_ELIGIBLE_QUERY, '(min-width: 900px)', '(pointer: fine)', '(hover: hover)'];
      queries.forEach(function (q) {
        try {
          const mq = w.matchMedia(q);
          if (mq && typeof mq.addEventListener === 'function') {
            mq.addEventListener('change', scheduleReconcile, listenerOpts);
          }
        } catch (_err) {}
      });
    }

    w.addEventListener('resize', scheduleReconcile, passiveOpts);
    w.addEventListener('orientationchange', scheduleReconcile, passiveOpts);
    w.addEventListener('pageshow', function (e) {
      if (destroyed) return;
      if (e && e.persisted) {
        const policy = opts.mediaPolicy || w.KiemLaiMediaPolicy;
        if (policy && typeof policy.syncControls === 'function') policy.syncControls();
        if (visualRuntime) visualRuntime.recalculateAll();
        reconcile();
      }
    }, listenerOpts);

    return {
      DESKTOP_ELIGIBLE_QUERY,
      resolveHomeMode: function () { return resolveHomeMode(w); },
      loadScript,
      bootPromise,
      getMode: function () { return activeMode || pendingMode; },
      getController: function () { return activeController; },
      getVisualRuntime: function () { return visualRuntime; },
      reconcile,
      activateMode,
      getState: function (stateOpts) {
        const ctrlState = activeController && typeof activeController.getState === 'function'
          ? activeController.getState(stateOpts)
          : null;
        const policy = opts.mediaPolicy || w.KiemLaiMediaPolicy;
        return {
          activeMode: activeMode || pendingMode,
          layoutTier: visualRuntime ? visualRuntime.getLayoutTier() : null,
          activeControllers: activeController ? 1 : 0,
          preservedSceneId: pendingPreservedSceneId,
          mountCount,
          destroyCount,
          switchCount,
          failureCount,
          loadedScripts: loaderObj.getLoadedKeys ? loaderObj.getLoadedKeys() : [],
          theme: d.documentElement ? d.documentElement.getAttribute('data-theme') : null,
          effectiveMediaMode: policy ? policy.getEffectiveMode() : null,
          viewport: { width: w.innerWidth || 0, height: w.innerHeight || 0 },
          controller: ctrlState
        };
      },
      destroy: function () {
        destroyed = true;
        switchGen++;
        clearTimeout(reconcileTimer);
        if (coordAc) coordAc.abort();
        if (activeController) {
          try { activeController.destroy(); } catch (_err) {}
          destroyCount++;
          activeController = null;
        }
        if (visualRuntime) {
          try { visualRuntime.destroy(); } catch (_err) {}
          visualRuntime = null;
        }
        activeMode = null;
        pendingMode = null;
        restoreStaticVisibleFallback();
      }
    };
  }

  return {
    DESKTOP_ELIGIBLE_QUERY,
    MAX_SCRIPT_RETRIES,
    resolveHomeMode,
    resolveHashSceneId,
    createScriptLoader,
    findMostVisibleSceneId,
    mount
  };
});
