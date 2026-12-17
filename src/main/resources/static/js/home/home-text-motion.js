/* ============================================================================
 * KIEM LAI UNIVERSE — SHARED HOMEPAGE TEXT ENTRANCE MOTION RUNTIME (v1.3)
 * ============================================================================
 * Shared between Public Homepage (home.html) and Admin Homepage Editor
 * (homepage-admin.js) so Admin preview and Public delivery match 1:1.
 *
 * Guarantees:
 * - Strict transform ownership separation: animates ONLY inner [data-motion-wrap]
 *   or semantic [data-motion-role] elements; NEVER mutates positioning transforms
 *   on .kl-hero-brand, .kl-scene__copy, or .hp-content-group.
 * - Core scenes with DEFAULT/absent config preserve native HOME04 CSS animations.
 * - STAGGER_REVEAL animates semantic roles only (no character splitting) and
 *   completes strictly within delayMs + durationMs.
 * - Per-page ONCE_PER_PAGE tracking is in-memory only (no localStorage/cookies).
 * - Immediate cancellation on rapid scene switch, drag, edit, or reduced motion.
 * ============================================================================ */
(function (root, factory) {
  'use strict';
  var api = factory(root);
  if (typeof module === 'object' && module.exports) {
    module.exports = api;
  }
  if (root) {
    root.KiemLaiHomeTextMotion = api;
  }
})(typeof globalThis !== 'undefined' ? globalThis : (typeof window !== 'undefined' ? window : this), function (root) {
  'use strict';

  var PRESETS = Object.freeze([
    'DEFAULT',
    'NONE',
    'FADE_IN',
    'FADE_UP',
    'FADE_DOWN',
    'SLIDE_RIGHT',
    'SLIDE_LEFT',
    'ZOOM_IN',
    'BLUR_REVEAL',
    'STAGGER_REVEAL'
  ]);

  var PRESET_LABELS_VI = Object.freeze({
    DEFAULT: 'Mặc định Kiếm Lai',
    NONE: 'Không hiệu ứng',
    FADE_IN: 'Hiện dần',
    FADE_UP: 'Hiện lên từ dưới',
    FADE_DOWN: 'Hiện xuống từ trên',
    SLIDE_RIGHT: 'Trượt từ trái sang',
    SLIDE_LEFT: 'Trượt từ phải sang',
    ZOOM_IN: 'Phóng nhẹ vào',
    BLUR_REVEAL: 'Rõ nét dần',
    STAGGER_REVEAL: 'Xuất hiện lần lượt'
  });

  var EASING_CURVES = Object.freeze({
    EASE_OUT: 'cubic-bezier(0.22, 1, 0.36, 1)',
    EASE_IN_OUT: 'cubic-bezier(0.42, 0, 0.2, 1)',
    CINEMATIC: 'cubic-bezier(0.16, 1, 0.3, 1)',
    LINEAR: 'linear'
  });

  var EASING_LABELS_VI = Object.freeze({
    EASE_OUT: 'Mượt dần về cuối (Ease Out)',
    EASE_IN_OUT: 'Êm hai đầu (Ease In-Out)',
    CINEMATIC: 'Điện ảnh (Cinematic)',
    LINEAR: 'Đều (Linear)'
  });

  var REPLAY_LABELS_VI = Object.freeze({
    EVERY_ENTRY: 'Mỗi lần vào phân cảnh',
    ONCE_PER_PAGE: 'Một lần mỗi lần tải trang'
  });

  var PRESETS_WITH_DISTANCE = Object.freeze({
    FADE_UP: true,
    FADE_DOWN: true,
    SLIDE_RIGHT: true,
    SLIDE_LEFT: true,
    BLUR_REVEAL: true,
    STAGGER_REVEAL: true
  });

  // Exact native HOME04 per-scene, per-device text choreography mirrored verbatim from
  // src/main/resources/static/css/home-cinema.css lines 1903-2029 (--kl-ease, --kl-home-scene-scale: 0.78).
  // Used by Admin DEFAULT preview so core scenes replay their authentic HOME04 motion instead of a generic substitute.
  var NATIVE_EASE = 'cubic-bezier(0.22, 1, 0.36, 1)';
  var DESK_SCALE = 0.78;
  function scaledDesk(ms) { return Math.round(ms * DESK_SCALE); }

  var NATIVE_HOME04_CHOREOGRAPHY = Object.freeze({
    desktop: Object.freeze({
      HERO: Object.freeze({
        heading: Object.freeze({ x: 0, y: 30, duration: scaledDesk(540), delay: scaledDesk(300), easing: NATIVE_EASE }),
        eyebrow: Object.freeze({ x: 0, y: 30, duration: scaledDesk(520), delay: scaledDesk(460), easing: NATIVE_EASE }),
        tagline: Object.freeze({ x: 0, y: 30, duration: scaledDesk(480), delay: scaledDesk(560), easing: NATIVE_EASE }),
        cta: Object.freeze({ x: 0, y: 30, duration: scaledDesk(500), delay: scaledDesk(680), easing: NATIVE_EASE })
      }),
      NOVEL: Object.freeze({
        heading: Object.freeze({ x: -44, y: 0, duration: scaledDesk(540), delay: scaledDesk(320), easing: NATIVE_EASE }),
        description: Object.freeze({ x: -44, y: 0, duration: scaledDesk(520), delay: scaledDesk(480), easing: NATIVE_EASE }),
        cta: Object.freeze({ x: -44, y: 0, duration: scaledDesk(500), delay: scaledDesk(660), easing: NATIVE_EASE })
      }),
      SCREEN: Object.freeze({
        heading: Object.freeze({ x: 44, y: 0, duration: scaledDesk(540), delay: scaledDesk(320), easing: NATIVE_EASE }),
        description: Object.freeze({ x: 44, y: 0, duration: scaledDesk(520), delay: scaledDesk(480), easing: NATIVE_EASE }),
        tagline: Object.freeze({ x: 44, y: 0, duration: scaledDesk(480), delay: scaledDesk(580), easing: NATIVE_EASE }),
        cta: Object.freeze({ x: 44, y: 0, duration: scaledDesk(500), delay: scaledDesk(700), easing: NATIVE_EASE })
      }),
      WIKI: Object.freeze({
        heading: Object.freeze({ x: 0, y: 30, duration: scaledDesk(540), delay: scaledDesk(300), easing: NATIVE_EASE }),
        description: Object.freeze({ x: 0, y: 30, duration: scaledDesk(520), delay: scaledDesk(460), easing: NATIVE_EASE }),
        tagline: Object.freeze({ x: 0, y: 30, duration: scaledDesk(480), delay: scaledDesk(560), easing: NATIVE_EASE }),
        cta: Object.freeze({ x: 0, y: 30, duration: scaledDesk(500), delay: scaledDesk(680), easing: NATIVE_EASE })
      }),
      COMMUNITY: Object.freeze({
        heading: Object.freeze({ x: 0, y: 30, duration: scaledDesk(540), delay: scaledDesk(300), easing: NATIVE_EASE }),
        description: Object.freeze({ x: 0, y: 30, duration: scaledDesk(520), delay: scaledDesk(460), easing: NATIVE_EASE }),
        cta: Object.freeze({ x: 0, y: 30, duration: scaledDesk(500), delay: scaledDesk(680), easing: NATIVE_EASE })
      })
    }),
    mobile: Object.freeze({
      HERO: Object.freeze({
        heading: Object.freeze({ x: 0, y: 18, duration: 520, delay: 200, easing: NATIVE_EASE }),
        eyebrow: Object.freeze({ x: 0, y: 18, duration: 480, delay: 330, easing: NATIVE_EASE }),
        tagline: Object.freeze({ x: 0, y: 18, duration: 440, delay: 410, easing: NATIVE_EASE }),
        cta: Object.freeze({ x: 0, y: 18, duration: 460, delay: 480, easing: NATIVE_EASE })
      }),
      NOVEL: Object.freeze({
        heading: Object.freeze({ x: -16, y: 0, duration: 520, delay: 220, easing: NATIVE_EASE }),
        description: Object.freeze({ x: 0, y: 18, duration: 480, delay: 330, easing: NATIVE_EASE }),
        cta: Object.freeze({ x: 0, y: 18, duration: 460, delay: 480, easing: NATIVE_EASE })
      }),
      SCREEN: Object.freeze({
        heading: Object.freeze({ x: 0, y: 18, duration: 520, delay: 200, easing: NATIVE_EASE }),
        description: Object.freeze({ x: 0, y: 18, duration: 480, delay: 330, easing: NATIVE_EASE }),
        tagline: Object.freeze({ x: 0, y: 18, duration: 440, delay: 410, easing: NATIVE_EASE }),
        cta: Object.freeze({ x: 0, y: 18, duration: 460, delay: 480, easing: NATIVE_EASE })
      }),
      WIKI: Object.freeze({
        heading: Object.freeze({ x: 0, y: 18, duration: 520, delay: 200, easing: NATIVE_EASE }),
        description: Object.freeze({ x: 0, y: 18, duration: 480, delay: 330, easing: NATIVE_EASE }),
        tagline: Object.freeze({ x: 0, y: 18, duration: 440, delay: 410, easing: NATIVE_EASE }),
        cta: Object.freeze({ x: 0, y: 18, duration: 460, delay: 480, easing: NATIVE_EASE })
      }),
      COMMUNITY: Object.freeze({
        heading: Object.freeze({ x: 0, y: 18, duration: 520, delay: 200, easing: NATIVE_EASE }),
        description: Object.freeze({ x: 0, y: 18, duration: 480, delay: 330, easing: NATIVE_EASE }),
        cta: Object.freeze({ x: 0, y: 18, duration: 460, delay: 480, easing: NATIVE_EASE })
      })
    })
  });

  var activeRegistry = typeof WeakMap === 'function' ? new WeakMap() : null;
  var playedOnceSceneIds = new Set();

  function clampInt(val, min, max, fallback) {
    if (val === null || val === undefined || typeof val === 'boolean') return fallback;
    if (typeof val === 'string' && val.trim() === '') return fallback;
    var n = Number(val);
    if (!Number.isFinite(n)) return fallback;
    return Math.round(Math.max(min, Math.min(max, n)));
  }

  function normalizeSceneKeyForNative(sceneKey) {
    if (!sceneKey || typeof sceneKey !== 'string') return null;
    var trimmed = sceneKey.trim();
    var upper = trimmed.toUpperCase();
    if (NATIVE_HOME04_CHOREOGRAPHY.desktop[upper]) return upper;
    if (trimmed === 'sceneHero') return 'HERO';
    if (trimmed === 'sceneNovel') return 'NOVEL';
    if (trimmed === 'sceneScreen') return 'SCREEN';
    if (trimmed === 'sceneWiki') return 'WIKI';
    if (trimmed === 'sceneCommunity') return 'COMMUNITY';
    return null;
  }

  function getNativeChoreography(sceneKey, mode) {
    var key = normalizeSceneKeyForNative(sceneKey);
    if (!key) return null;
    var bucket = mode === 'mobile' ? NATIVE_HOME04_CHOREOGRAPHY.mobile : NATIVE_HOME04_CHOREOGRAPHY.desktop;
    return bucket[key] || null;
  }

  function normalizeConfig(raw, isCustomScene) {
    var src = raw && typeof raw === 'object' ? raw : {};
    var preset = String(src.preset || 'DEFAULT').trim().toUpperCase();
    if (PRESETS.indexOf(preset) === -1) preset = 'DEFAULT';
    var easing = String(src.easing || 'EASE_OUT').trim().toUpperCase();
    if (!EASING_CURVES[easing]) easing = 'EASE_OUT';
    var replayMode = String(src.replayMode || 'EVERY_ENTRY').trim().toUpperCase();
    if (replayMode !== 'EVERY_ENTRY' && replayMode !== 'ONCE_PER_PAGE') replayMode = 'EVERY_ENTRY';

    return {
      preset: preset,
      effectivePreset: (preset === 'DEFAULT' && isCustomScene) ? 'FADE_UP' : preset,
      durationMs: clampInt(src.durationMs, 200, 2000, 1000),
      delayMs: clampInt(src.delayMs, 0, 800, 0),
      distancePx: clampInt(src.distancePx, 0, 80, 32),
      easing: easing,
      easingCss: EASING_CURVES[easing],
      replayMode: replayMode
    };
  }

  function readSceneMotionConfig(sceneEl, mode) {
    if (!sceneEl || !sceneEl.getAttribute) return normalizeConfig(null, false);
    var isCustom = sceneEl.getAttribute('data-scene-custom') === 'true';
    var prefix = mode === 'mobile' ? 'data-motion-mobile-' : 'data-motion-desktop-';
    var preset = sceneEl.getAttribute(prefix + 'preset');
    if (!preset && !isCustom) {
      return normalizeConfig(null, false);
    }
    return normalizeConfig({
      preset: preset || (isCustom ? 'FADE_UP' : 'DEFAULT'),
      durationMs: sceneEl.getAttribute(prefix + 'duration'),
      delayMs: sceneEl.getAttribute(prefix + 'delay'),
      distancePx: sceneEl.getAttribute(prefix + 'distance'),
      easing: sceneEl.getAttribute(prefix + 'easing'),
      replayMode: sceneEl.getAttribute(prefix + 'replay')
    }, isCustom);
  }

  function isMotionDisabledGlobally(doc) {
    var d = doc || (root && root.document);
    var html = d && d.documentElement;
    if (html) {
      if (html.getAttribute('data-reduced-motion') === 'true') return true;
      if (html.getAttribute('data-media-mode') === 'static') return true;
    }
    try {
      if (root && typeof root.matchMedia === 'function') {
        if (root.matchMedia('(prefers-reduced-motion: reduce)').matches) return true;
      }
    } catch (_err) {}
    return false;
  }

  function buildKeyframes(preset, distancePx) {
    var d = clampInt(distancePx, 0, 80, 32);
    switch (preset) {
      case 'FADE_IN':
        return [
          { opacity: 0 },
          { opacity: 1 }
        ];
      case 'FADE_UP':
        return [
          { opacity: 0, transform: 'translate3d(0, ' + d + 'px, 0)' },
          { opacity: 1, transform: 'translate3d(0, 0, 0)' }
        ];
      case 'FADE_DOWN':
        return [
          { opacity: 0, transform: 'translate3d(0, ' + (-d) + 'px, 0)' },
          { opacity: 1, transform: 'translate3d(0, 0, 0)' }
        ];
      case 'SLIDE_RIGHT':
        return [
          { opacity: 0, transform: 'translate3d(' + (-d) + 'px, 0, 0)' },
          { opacity: 1, transform: 'translate3d(0, 0, 0)' }
        ];
      case 'SLIDE_LEFT':
        return [
          { opacity: 0, transform: 'translate3d(' + d + 'px, 0, 0)' },
          { opacity: 1, transform: 'translate3d(0, 0, 0)' }
        ];
      case 'ZOOM_IN':
        return [
          { opacity: 0, transform: 'scale(0.94)' },
          { opacity: 1, transform: 'scale(1)' }
        ];
      case 'BLUR_REVEAL': {
        var blurDy = Math.min(d, 18);
        return [
          { opacity: 0, filter: 'blur(8px)', transform: 'translate3d(0, ' + blurDy + 'px, 0)' },
          { opacity: 1, filter: 'blur(0px)', transform: 'translate3d(0, 0, 0)' }
        ];
      }
      case 'STAGGER_REVEAL':
        return [
          { opacity: 0, transform: 'translate3d(0, ' + d + 'px, 0)' },
          { opacity: 1, transform: 'translate3d(0, 0, 0)' }
        ];
      default:
        return null;
    }
  }

  /**
   * Computes exact per-role timings for STAGGER_REVEAL so the final semantic element
   * finishes strictly at delayMs + durationMs (zero character splitting).
   */
  function computeStaggerSchedule(itemCount, durationMs, delayMs) {
    var count = Math.max(0, Number(itemCount) || 0);
    var dur = clampInt(durationMs, 200, 2000, 1000);
    var baseDelay = clampInt(delayMs, 0, 800, 0);
    if (count === 0) return [];
    if (count === 1) {
      return [{ delay: baseDelay, duration: dur, end: baseDelay + dur }];
    }
    var staggerWindow = Math.round(dur * 0.42);
    var step = Math.floor(staggerWindow / (count - 1));
    var totalSpread = step * (count - 1);
    var itemDuration = Math.max(120, dur - totalSpread);
    // Guarantee last item never exceeds baseDelay + dur
    if (totalSpread + itemDuration > dur) {
      step = Math.floor(Math.max(0, dur - itemDuration) / (count - 1));
    }
    var schedule = [];
    for (var i = 0; i < count; i++) {
      var d = baseDelay + i * step;
      var effectiveDur = (i === count - 1) ? Math.max(80, (baseDelay + dur) - d) : itemDuration;
      schedule.push({ delay: d, duration: effectiveDur, end: d + effectiveDur });
    }
    return schedule;
  }

  function findMotionTargets(containerEl) {
    if (!containerEl || !containerEl.querySelector) {
      return { wrap: null, roles: [] };
    }
    var wrap = containerEl.hasAttribute && containerEl.hasAttribute('data-motion-wrap')
      ? containerEl
      : containerEl.querySelector('[data-motion-wrap]');
    var roleHost = wrap || containerEl;
    var roleNodes = roleHost.querySelectorAll ? Array.prototype.slice.call(roleHost.querySelectorAll('[data-motion-role]')) : [];
    return { wrap: wrap, roles: roleNodes };
  }

  function clearInlineMotionStyles(el) {
    if (!el || !el.style) return;
    el.style.opacity = '';
    el.style.transform = '';
    el.style.filter = '';
    el.style.willChange = '';
  }

  function cancelTarget(hostEl) {
    if (!hostEl) return;
    var record = activeRegistry ? activeRegistry.get(hostEl) : hostEl.__klTextMotionRecord;
    if (record) {
      record.token += 1;
      for (var i = 0; i < record.animations.length; i++) {
        try { record.animations[i].cancel(); } catch (_err) {}
      }
      for (var j = 0; j < record.timers.length; j++) {
        try { clearTimeout(record.timers[j]); } catch (_err) {}
      }
      record.animations = [];
      record.timers = [];
    }
    var targets = findMotionTargets(hostEl);
    clearInlineMotionStyles(targets.wrap);
    for (var k = 0; k < targets.roles.length; k++) {
      clearInlineMotionStyles(targets.roles[k]);
    }
  }

  function getOrCreateRecord(hostEl) {
    var rec = activeRegistry ? activeRegistry.get(hostEl) : hostEl.__klTextMotionRecord;
    if (!rec) {
      rec = { token: 0, animations: [], timers: [] };
      if (activeRegistry) activeRegistry.set(hostEl, rec);
      else hostEl.__klTextMotionRecord = rec;
    }
    return rec;
  }

  function runAnimationOnElement(el, keyframes, options, record, runToken) {
    if (!el || !keyframes) return;
    if (typeof el.animate === 'function') {
      try {
        var anim = el.animate(keyframes, {
          duration: options.duration,
          delay: options.delay,
          easing: options.easing,
          fill: 'both'
        });
        record.animations.push(anim);
        var finishCleanup = function () {
          if (record.token !== runToken) return;
          try { anim.cancel(); } catch (_err) {}
          clearInlineMotionStyles(el);
        };
        if (anim.finished && typeof anim.finished.then === 'function') {
          anim.finished.then(finishCleanup, function () {});
        } else {
          anim.onfinish = finishCleanup;
        }
        return;
      } catch (_err) {
        clearInlineMotionStyles(el);
        return;
      }
    }
    // Graceful fallback when WAAPI is absent (e.g. minimal JSDOM)
    var first = keyframes[0];
    if (el.style && first) {
      if (first.opacity !== undefined) el.style.opacity = String(first.opacity);
      if (first.transform !== undefined) el.style.transform = String(first.transform);
      if (first.filter !== undefined) el.style.filter = String(first.filter);
    }
    var timerId = setTimeout(function () {
      if (record.token !== runToken) return;
      clearInlineMotionStyles(el);
    }, options.delay + options.duration);
    record.timers.push(timerId);
  }

  function playOnHost(hostEl, config, opts) {
    cancelTarget(hostEl);
    if (!hostEl) return { played: false, reason: 'no-host' };

    var preset = config.effectivePreset;
    if (preset === 'DEFAULT') {
      return { played: false, reason: 'native-default' };
    }
    if (preset === 'NONE') {
      return { played: false, reason: 'preset-none' };
    }
    if (!opts || !opts.ignoreReducedMotion) {
      if (isMotionDisabledGlobally(hostEl.ownerDocument)) {
        return { played: false, reason: 'reduced-motion' };
      }
    }

    var targets = findMotionTargets(hostEl);
    var keyframes = buildKeyframes(preset, config.distancePx);
    if (!keyframes) return { played: false, reason: 'no-keyframes' };

    var record = getOrCreateRecord(hostEl);
    var runToken = ++record.token;

    if (preset === 'STAGGER_REVEAL' && targets.roles.length > 0) {
      var schedule = computeStaggerSchedule(targets.roles.length, config.durationMs, config.delayMs);
      for (var i = 0; i < targets.roles.length; i++) {
        runAnimationOnElement(targets.roles[i], keyframes, {
          duration: schedule[i].duration,
          delay: schedule[i].delay,
          easing: config.easingCss
        }, record, runToken);
      }
      return { played: true, preset: preset, roleCount: targets.roles.length, totalEndMs: config.delayMs + config.durationMs };
    }

    var primaryTarget = targets.wrap || (targets.roles.length ? targets.roles[0] : null);
    if (!primaryTarget) return { played: false, reason: 'no-target' };

    runAnimationOnElement(primaryTarget, keyframes, {
      duration: config.durationMs,
      delay: config.delayMs,
      easing: config.easingCss
    }, record, runToken);

    return { played: true, preset: preset, roleCount: 1, totalEndMs: config.delayMs + config.durationMs };
  }

  /**
   * Synchronizes custom-motion attribute on a Public scene and plays entrance motion when active.
   */
  function activateScene(sceneEl, mode) {
    if (!sceneEl) return { played: false, reason: 'no-scene' };
    var config = readSceneMotionConfig(sceneEl, mode);
    var usesCustomRuntime = config.effectivePreset !== 'DEFAULT';

    if (usesCustomRuntime) {
      sceneEl.setAttribute('data-custom-text-motion', 'true');
    } else {
      sceneEl.removeAttribute('data-custom-text-motion');
      cancelTarget(sceneEl);
      return { played: false, reason: 'native-default' };
    }

    if (config.effectivePreset === 'NONE') {
      cancelTarget(sceneEl);
      return { played: false, reason: 'preset-none' };
    }

    var sceneId = sceneEl.getAttribute('data-scene-id') || sceneEl.id || '';
    if (config.replayMode === 'ONCE_PER_PAGE' && sceneId && playedOnceSceneIds.has(sceneId)) {
      cancelTarget(sceneEl);
      return { played: false, reason: 'already-played-once' };
    }

    var result = playOnHost(sceneEl, config, { ignoreReducedMotion: false });
    if (result.played && config.replayMode === 'ONCE_PER_PAGE' && sceneId) {
      playedOnceSceneIds.add(sceneId);
    }
    return result;
  }

  function deactivateScene(sceneEl) {
    if (!sceneEl) return;
    cancelTarget(sceneEl);
  }

  function syncSceneModeAttribute(sceneEl, mode) {
    if (!sceneEl) return;
    var config = readSceneMotionConfig(sceneEl, mode);
    if (config.effectivePreset !== 'DEFAULT') {
      sceneEl.setAttribute('data-custom-text-motion', 'true');
    } else {
      sceneEl.removeAttribute('data-custom-text-motion');
    }
  }

  function previewNativeDefault(hostEl, sceneKey, mode) {
    cancelTarget(hostEl);
    if (!hostEl) return { played: false, reason: 'no-host' };
    if (isMotionDisabledGlobally(hostEl.ownerDocument)) {
      return { played: false, reason: 'reduced-motion' };
    }
    var effectiveMode = mode === 'mobile' ? 'mobile' : 'desktop';
    var choreography = getNativeChoreography(sceneKey, effectiveMode);
    if (!choreography) {
      return { played: false, reason: 'unsupported-native-scene' };
    }

    var targets = findMotionTargets(hostEl);
    if (!targets.roles.length) {
      return { played: false, reason: 'no-target' };
    }

    var record = getOrCreateRecord(hostEl);
    var runToken = ++record.token;
    var animatedCount = 0;
    var maxEndMs = 0;

    for (var i = 0; i < targets.roles.length; i++) {
      var roleEl = targets.roles[i];
      var roleName = roleEl.getAttribute ? roleEl.getAttribute('data-motion-role') : null;
      var spec = (roleName && choreography[roleName]) || choreography.heading;
      if (!spec) continue;
      var keyframes = [
        { opacity: 0, transform: 'translate3d(' + spec.x + 'px, ' + spec.y + 'px, 0)' },
        { opacity: 1, transform: 'translate3d(0, 0, 0)' }
      ];
      runAnimationOnElement(roleEl, keyframes, {
        duration: spec.duration,
        delay: spec.delay,
        easing: spec.easing
      }, record, runToken);
      animatedCount += 1;
      if (spec.delay + spec.duration > maxEndMs) {
        maxEndMs = spec.delay + spec.duration;
      }
    }

    return {
      played: animatedCount > 0,
      preset: 'DEFAULT',
      nativeSceneKey: normalizeSceneKeyForNative(sceneKey),
      mode: effectiveMode,
      roleCount: animatedCount,
      totalEndMs: maxEndMs
    };
  }

  function preview(hostEl, rawConfig, optionsOrIsCustom) {
    var isObj = optionsOrIsCustom && typeof optionsOrIsCustom === 'object';
    var isCustomScene = isObj ? Boolean(optionsOrIsCustom.isCustomScene) : Boolean(optionsOrIsCustom);
    var sceneKey = isObj ? optionsOrIsCustom.sceneKey : null;
    var mode = isObj ? optionsOrIsCustom.mode : 'desktop';
    var config = normalizeConfig(rawConfig, isCustomScene);
    if (!isCustomScene && config.effectivePreset === 'DEFAULT') {
      if (sceneKey) {
        return previewNativeDefault(hostEl, sceneKey, mode);
      }
      return { played: false, reason: 'native-default' };
    }
    return playOnHost(hostEl, config, { ignoreReducedMotion: false });
  }

  function resetPageReplayState() {
    playedOnceSceneIds.clear();
  }

  function presetUsesDistance(preset) {
    return Boolean(PRESETS_WITH_DISTANCE[String(preset || '').toUpperCase()]);
  }

  return Object.freeze({
    PRESETS: PRESETS,
    PRESET_LABELS_VI: PRESET_LABELS_VI,
    EASING_CURVES: EASING_CURVES,
    EASING_LABELS_VI: EASING_LABELS_VI,
    REPLAY_LABELS_VI: REPLAY_LABELS_VI,
    NATIVE_HOME04_CHOREOGRAPHY: NATIVE_HOME04_CHOREOGRAPHY,
    clampInt: clampInt,
    normalizeConfig: normalizeConfig,
    readSceneMotionConfig: readSceneMotionConfig,
    getNativeChoreography: getNativeChoreography,
    buildKeyframes: buildKeyframes,
    computeStaggerSchedule: computeStaggerSchedule,
    presetUsesDistance: presetUsesDistance,
    isMotionDisabledGlobally: isMotionDisabledGlobally,
    syncSceneModeAttribute: syncSceneModeAttribute,
    activateScene: activateScene,
    deactivateScene: deactivateScene,
    previewNativeDefault: previewNativeDefault,
    preview: preview,
    cancel: cancelTarget,
    resetPageReplayState: resetPageReplayState
  });
});
