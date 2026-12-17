/* ============================================================================
 * KIEM LAI UNIVERSE — UIUX-HOME06B.2 UNIFIED DECORATIVE MEDIA POLICY
 * ============================================================================
 * Extracted from locked HOME04 shell.js with ZERO theme/navbar/toast duplication.
 * - Theme authority remains exclusively static/js/theme.js ('kiemlai-theme').
 * - Navbar shell & overlays remain exclusively navbar-*.js ('kl:overlay-open').
 * - Precedence:
 *     1) OS prefers-reduced-motion: reduce -> 'static' (0 B video, no WebGL)
 *     2) navigator.connection.saveData === true -> 'static' (until explicit user
 *        click override in current session)
 *     3) Constrained network (slow-2g/2g/3g) or hardwareConcurrency <= 2 -> 'standard'
 *     4) Capable default -> 'enhanced' (<= 1 active muted decorative video)
 * ============================================================================ */

(function (root, factory) {
  'use strict';
  if (typeof module === 'object' && typeof module.exports === 'object') {
    module.exports = factory();
  } else {
    const api = factory();
    root.KiemLaiHomeMediaPolicyFactory = api;
    if (typeof window !== 'undefined' && typeof document !== 'undefined') {
      root.KiemLaiMediaPolicy = api.createMediaPolicy(document, window);
    }
  }
})(typeof globalThis !== 'undefined' ? globalThis : typeof window !== 'undefined' ? window : this, function () {
  'use strict';

  const MEDIA_KEY = 'kiemlai-home-media-mode';
  const OVERLAY_EVENT = 'kl:overlay-open';
  const OVERLAY_SOURCE = 'home-media';

  const MODE_META = Object.freeze({
    static: Object.freeze({ short: 'Tĩnh', desc: 'Ảnh tĩnh tối ưu, tiết kiệm dữ liệu' }),
    standard: Object.freeze({ short: 'Chuẩn', desc: 'Hiệu ứng mỹ thuật nhẹ, không tải video' }),
    enhanced: Object.freeze({ short: 'Sống động', desc: 'Ảnh động & video nền chọn lọc (1 cảnh/lúc)' })
  });

  function dispatchCustom(target, win, name, detail) {
    if (!target || typeof target.dispatchEvent !== 'function') return;
    try {
      const Ctor = (win && typeof win.CustomEvent === 'function')
        ? win.CustomEvent
        : (typeof CustomEvent === 'function' ? CustomEvent : null);
      if (Ctor) {
        target.dispatchEvent(new Ctor(name, { detail }));
      } else {
        target.dispatchEvent({ type: name, detail });
      }
    } catch (_err) {
      target.dispatchEvent({ type: name, detail });
    }
  }

  function createMediaPolicy(doc, win) {
    const d = doc || (typeof document !== 'undefined' ? document : null);
    const w = win || (typeof window !== 'undefined' ? window : null);
    if (!d || !w) return null;

    const ac = typeof AbortController === 'function' ? new AbortController() : null;
    const signal = ac ? ac.signal : undefined;
    let destroyed = false;

    function isOsReducedMotion() {
      try {
        return !!(w.matchMedia && w.matchMedia('(prefers-reduced-motion: reduce)').matches);
      } catch (_err) {
        return false;
      }
    }

    function isReducedMotion() {
      const rootEl = d.documentElement;
      if (rootEl && typeof rootEl.getAttribute === 'function' && rootEl.getAttribute('data-reduced-motion') === 'true') {
        return true;
      }
      return isOsReducedMotion();
    }

    function isSaveDataActive() {
      const nav = w.navigator || (typeof navigator !== 'undefined' ? navigator : null);
      const conn = nav && (nav.connection || nav.mozConnection || nav.webkitConnection);
      return !!(conn && conn.saveData);
    }

    function detectRecommendedMediaMode() {
      if (isReducedMotion()) {
        return { mode: 'static', reason: 'prefers-reduced-motion' };
      }
      const nav = w.navigator || (typeof navigator !== 'undefined' ? navigator : null);
      const conn = nav && (nav.connection || nav.mozConnection || nav.webkitConnection);
      if (conn) {
        if (conn.saveData) return { mode: 'static', reason: 'save-data' };
        const et = String(conn.effectiveType || '').toLowerCase();
        if (et === 'slow-2g' || et === '2g' || et === '3g') {
          return { mode: 'standard', reason: 'constrained-network:' + et };
        }
      }
      if (nav && typeof nav.hardwareConcurrency === 'number' && nav.hardwareConcurrency <= 2) {
        return { mode: 'standard', reason: 'low-concurrency' };
      }
      return { mode: 'enhanced', reason: 'capable-default' };
    }

    const detected = detectRecommendedMediaMode();
    let requestedMediaMode = detected.mode;
    let mediaReason = detected.reason;
    let userOverrodeSaveData = false;

    function isAdminPreview() {
      const rootEl = d.documentElement;
      return !!(rootEl && typeof rootEl.getAttribute === 'function' && rootEl.getAttribute('data-admin-preview') === 'true');
    }

    function isAdminPreviewPosterFirst() {
      const rootEl = d.documentElement;
      return isAdminPreview() && rootEl.getAttribute('data-preview-poster-first') === 'true';
    }

    function resolveInitialPreference() {
      if (isReducedMotion()) {
        requestedMediaMode = 'static';
        mediaReason = 'reduced-motion-enforced';
        return;
      }
      if (isAdminPreviewPosterFirst()) {
        requestedMediaMode = 'standard';
        mediaReason = 'admin-preview-poster-first';
        return;
      }
      if (isSaveDataActive()) {
        requestedMediaMode = 'static';
        mediaReason = 'save-data-enforced';
        return;
      }
      try {
        const saved = w.localStorage && w.localStorage.getItem(MEDIA_KEY);
        if (saved && MODE_META[saved]) {
          requestedMediaMode = saved;
          mediaReason = 'user-saved';
        }
      } catch (_err) {
        // Ignore private-browsing storage denial
      }
    }

    resolveInitialPreference();

    function getEffectiveMediaMode() {
      if (isReducedMotion()) return 'static';
      if (isSaveDataActive() && !userOverrodeSaveData) return 'static';
      return requestedMediaMode;
    }

    function canPlayVideo() {
      return !destroyed && getEffectiveMediaMode() === 'enhanced' && !isReducedMotion() && !d.hidden;
    }

    function syncControls() {
      if (!d.documentElement) return;
      const eff = getEffectiveMediaMode();
      d.documentElement.setAttribute('data-media-mode', eff);
      d.documentElement.setAttribute('data-reduced-motion', isReducedMotion() ? 'true' : 'false');

      const mediaLabel = typeof d.getElementById === 'function' ? d.getElementById('klMediaModeLabel') : null;
      if (mediaLabel && MODE_META[eff]) {
        mediaLabel.textContent = MODE_META[eff].short;
      }
      if (typeof d.querySelectorAll === 'function') {
        d.querySelectorAll('[data-media-opt]').forEach(function (btn) {
          const val = btn.getAttribute('data-media-opt');
          btn.setAttribute('aria-checked', val === eff ? 'true' : 'false');
        });
      }

      const ambientBtn = typeof d.getElementById === 'function' ? d.getElementById('klAmbientToggle') : null;
      if (ambientBtn) {
        if (isReducedMotion()) {
          ambientBtn.hidden = true;
          ambientBtn.setAttribute('hidden', '');
        } else {
          ambientBtn.hidden = false;
          ambientBtn.removeAttribute('hidden');
          const paused = eff !== 'enhanced';
          const dot = typeof ambientBtn.querySelector === 'function' ? ambientBtn.querySelector('.kl-dot') : null;
          const lbl = typeof ambientBtn.querySelector === 'function' ? ambientBtn.querySelector('[data-ambient-label]') : null;
          ambientBtn.setAttribute('aria-pressed', paused ? 'true' : 'false');
          if (dot && dot.classList) dot.classList.toggle('kl-dot--live', !paused);
          if (lbl) lbl.textContent = paused ? 'Phát nền' : 'Tạm dừng nền';
        }
      }
    }

    function dispatchPolicyChange(trigger, prevEff) {
      dispatchCustom(w, w, 'kl:mediapolicychange', {
        trigger: trigger || 'update',
        prevEffective: prevEff || getEffectiveMediaMode(),
        effectiveMode: getEffectiveMediaMode(),
        requestedMode: requestedMediaMode,
        reason: mediaReason,
        saveDataActive: isSaveDataActive(),
        reduced: isReducedMotion()
      });
    }

    function setMode(mode, persist, opts) {
      if (!MODE_META[mode]) return getEffectiveMediaMode();
      const prevEff = getEffectiveMediaMode();
      const allowOverride = !!(opts && opts.allowSaveDataOverride);

      if (isReducedMotion()) {
        requestedMediaMode = 'static';
        mediaReason = 'reduced-motion-enforced';
      } else if (isSaveDataActive() && mode !== 'static' && !allowOverride) {
        requestedMediaMode = 'static';
        mediaReason = 'save-data-enforced';
      } else {
        if (isSaveDataActive() && mode !== 'static' && allowOverride) {
          userOverrodeSaveData = true;
        } else if (mode === 'static') {
          userOverrodeSaveData = false;
        }
        requestedMediaMode = mode;
        mediaReason = persist ? 'user-selected' : 'api-selected';
        if (persist && !isAdminPreview()) {
          try {
            if (w.localStorage) w.localStorage.setItem(MEDIA_KEY, mode);
          } catch (_err) {
            // Ignore storage restrictions
          }
        }
      }

      syncControls();
      dispatchPolicyChange('set-mode', prevEff);
      return getEffectiveMediaMode();
    }

    function toggleDesktopAmbientVideo() {
      const cur = getEffectiveMediaMode();
      const next = cur === 'enhanced' ? 'standard' : 'enhanced';
      return setMode(next, true, { allowSaveDataOverride: true });
    }

    function applyReducedMotion(enabled) {
      const prevEff = getEffectiveMediaMode();
      if (d.documentElement) {
        d.documentElement.setAttribute('data-reduced-motion', enabled ? 'true' : 'false');
      }
      if (!enabled && requestedMediaMode === 'static' && mediaReason === 'reduced-motion-enforced') {
        const rec = detectRecommendedMediaMode();
        requestedMediaMode = rec.mode;
        mediaReason = rec.reason;
      }
      dispatchCustom(w, w, 'kl:reducedmotionchange', {
        reduced: isReducedMotion(),
        osReduced: isOsReducedMotion()
      });
      syncControls();
      dispatchPolicyChange('reduced-motion', prevEff);
    }

    function closeMediaMenu(restoreFocus) {
      const mediaMenu = typeof d.getElementById === 'function' ? d.getElementById('klMediaModeMenu') : null;
      const mediaTrigger = typeof d.getElementById === 'function' ? d.getElementById('klMediaModeTrigger') : null;
      if (!mediaMenu || !mediaTrigger) return;
      const wasOpen = !mediaMenu.hidden && !mediaMenu.hasAttribute('hidden');
      mediaMenu.hidden = true;
      mediaMenu.setAttribute('hidden', '');
      mediaTrigger.setAttribute('aria-expanded', 'false');
      if (restoreFocus && wasOpen && typeof mediaTrigger.focus === 'function') {
        mediaTrigger.focus();
      }
    }

    function bindDomControls() {
      if (destroyed) return;
      syncControls();

      const listenerOpts = signal ? { signal } : false;
      const mediaTrigger = typeof d.getElementById === 'function' ? d.getElementById('klMediaModeTrigger') : null;
      const mediaMenu = typeof d.getElementById === 'function' ? d.getElementById('klMediaModeMenu') : null;
      const desktopAmbientBtn = typeof d.getElementById === 'function' ? d.getElementById('klAmbientToggle') : null;

      if (mediaTrigger && mediaMenu) {
        mediaTrigger.addEventListener('click', function (e) {
          if (e && typeof e.stopPropagation === 'function') e.stopPropagation();
          const willOpen = mediaMenu.hidden || mediaMenu.hasAttribute('hidden');
          if (willOpen) {
            dispatchCustom(d, w, OVERLAY_EVENT, { source: OVERLAY_SOURCE });
            mediaMenu.hidden = false;
            mediaMenu.removeAttribute('hidden');
            mediaTrigger.setAttribute('aria-expanded', 'true');
          } else {
            closeMediaMenu(false);
          }
        }, listenerOpts);

        if (typeof d.querySelectorAll === 'function') {
          d.querySelectorAll('[data-media-opt]').forEach(function (btn) {
            btn.addEventListener('click', function () {
              const chosen = btn.getAttribute('data-media-opt');
              setMode(chosen, true, { allowSaveDataOverride: true });
              closeMediaMenu(true);
            }, listenerOpts);
          });
        }
      }

      if (desktopAmbientBtn) {
        desktopAmbientBtn.addEventListener('click', function () {
          toggleDesktopAmbientVideo();
        }, listenerOpts);
      }

      // Participate in Stage04 shared overlay exclusivity (navbar-shell/search/notifications)
      if (typeof d.addEventListener === 'function') {
        d.addEventListener(OVERLAY_EVENT, function (e) {
          const source = e && e.detail ? e.detail.source : null;
          if (source && source !== OVERLAY_SOURCE) {
            closeMediaMenu(false);
          }
        }, listenerOpts);

        d.addEventListener('click', function (e) {
          if (!mediaMenu || mediaMenu.hidden || mediaMenu.hasAttribute('hidden')) return;
          const target = e && e.target;
          if (mediaTrigger && typeof mediaTrigger.contains === 'function' && mediaTrigger.contains(target)) return;
          if (typeof mediaMenu.contains === 'function' && mediaMenu.contains(target)) return;
          closeMediaMenu(false);
        }, listenerOpts);

        d.addEventListener('keydown', function (e) {
          if (!e || e.key !== 'Escape') return;
          if (mediaMenu && !mediaMenu.hidden && !mediaMenu.hasAttribute('hidden')) {
            closeMediaMenu(true);
          }
        }, listenerOpts);
      }
    }

    syncControls();
    if (d.readyState === 'loading' && typeof d.addEventListener === 'function') {
      d.addEventListener('DOMContentLoaded', bindDomControls, signal ? { signal } : false);
    } else {
      bindDomControls();
    }

    // Live OS prefers-reduced-motion listener
    let reducedMq = null;
    const onReducedChange = function (e) {
      applyReducedMotion(!!(e && e.matches));
    };
    if (typeof w.matchMedia === 'function') {
      try {
        reducedMq = w.matchMedia('(prefers-reduced-motion: reduce)');
        if (reducedMq && typeof reducedMq.addEventListener === 'function') {
          reducedMq.addEventListener('change', onReducedChange, signal ? { signal } : false);
        }
      } catch (_err) {
        // Ignore matchMedia limitations in mocks
      }
    }

    function destroy() {
      if (destroyed) return;
      destroyed = true;
      closeMediaMenu(false);
      if (ac) ac.abort();
      if (reducedMq && typeof reducedMq.removeEventListener === 'function') {
        reducedMq.removeEventListener('change', onReducedChange);
      }
    }

    return {
      MEDIA_KEY,
      MODE_META,
      OVERLAY_SOURCE,
      isOsReducedMotion,
      isReducedMotion,
      isSaveDataActive,
      detectRecommendedMediaMode,
      getRequestedMode: function () { return requestedMediaMode; },
      getEffectiveMode: getEffectiveMediaMode,
      getReason: function () { return mediaReason; },
      canPlayVideo,
      setMode,
      toggleDesktopAmbientVideo,
      applyReducedMotion,
      closeMediaMenu,
      syncControls,
      destroy
    };
  }

  return {
    MEDIA_KEY,
    MODE_META,
    OVERLAY_EVENT,
    OVERLAY_SOURCE,
    createMediaPolicy
  };
});
