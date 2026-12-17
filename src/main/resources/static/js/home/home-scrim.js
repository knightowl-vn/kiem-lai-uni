/* ==========================================================================
   Kiem Lai Universe — Authoritative Shared Scrim & Scene Visual Contract
   UIUX-HOME06C.2C-CLOSE07-MASTER

   Single JS source of truth shared across Admin Editor Canvas & Tests.
   Mathematical parity with Java PublicHomepageScrimDTO.toCssBackground()
   and Public home-cinema.css scene palettes (Light & Dark, Desktop & Mobile).
   ========================================================================== */

(function (root, factory) {
    const api = factory();
    if (typeof module === 'object' && module.exports) {
        module.exports = api;
    }
    if (root) {
        root.KiemLaiHomeScrim = api;
    }
})(typeof globalThis !== 'undefined' ? globalThis : (typeof window !== 'undefined' ? window : this), function () {
    'use strict';

    const HEX_RE = /^#[0-9A-F]{6}$/;

    const DEFAULT_SCRIM_CONFIG = Object.freeze({
        enabled: true,
        color: '#0C1018',
        opacityPercent: 55,
        anchor: 'BOTTOM',
        heightPercent: 38,
        softnessPercent: 70,
        offsetPercent: 0
    });

    const SCRIM_SWATCHES = Object.freeze([
        '#0C1018',
        '#141210',
        '#0E1214',
        '#1E1B2E',
        '#F4F1EC'
    ]);

    const DEFAULT_TEXT_BACKDROP_CONFIG = Object.freeze({
        enabled: true,
        color: '#0C1018',
        opacityPercent: 68,
        softnessPercent: 90,
        extentPercent: 35
    });

    const TEXT_BACKDROP_SWATCHES = Object.freeze([
        '#0C1018',
        '#141312',
        '#1B2230',
        '#ECF2F2',
        '#F4F1EC'
    ]);

    function clampInt(val, min, max, fallback) {
        if (val === null || val === undefined || val === '') {
            return fallback;
        }
        const n = Number(val);
        if (!Number.isFinite(n)) {
            return fallback;
        }
        return Math.max(min, Math.min(max, Math.round(n)));
    }

    function sanitizeHex(raw, fallback) {
        const fb = fallback || '#0C1018';
        if (typeof raw !== 'string') return fb;
        const trimmed = raw.trim().toUpperCase();
        return HEX_RE.test(trimmed) ? trimmed : fb;
    }

    function normalizeAnchor(raw) {
        const up = String(raw || 'BOTTOM').trim().toUpperCase();
        if (up === 'TOP' || up === 'BOTTOM' || up === 'LEFT' || up === 'RIGHT') {
            return up;
        }
        return 'BOTTOM';
    }

    function normalizeScrim(raw) {
        if (!raw || typeof raw !== 'object') {
            return null;
        }
        return {
            enabled: raw.enabled !== false,
            color: sanitizeHex(raw.color, DEFAULT_SCRIM_CONFIG.color),
            opacityPercent: clampInt(raw.opacityPercent, 0, 100, DEFAULT_SCRIM_CONFIG.opacityPercent),
            anchor: normalizeAnchor(raw.anchor),
            heightPercent: clampInt(raw.heightPercent, 10, 85, DEFAULT_SCRIM_CONFIG.heightPercent),
            softnessPercent: clampInt(raw.softnessPercent, 0, 100, DEFAULT_SCRIM_CONFIG.softnessPercent),
            offsetPercent: clampInt(raw.offsetPercent, 0, 30, DEFAULT_SCRIM_CONFIG.offsetPercent)
        };
    }

    /**
     * Exact formula parity with Java PublicHomepageScrimDTO.toCssBackground().
     * Deterministic, injection-safe CSS background value.
     */
    function buildScrimCssBackground(raw) {
        const scrim = normalizeScrim(raw);
        if (!scrim || scrim.enabled === false || scrim.opacityPercent <= 0) {
            return 'none';
        }
        const safeHex = scrim.color;
        const r = parseInt(safeHex.slice(1, 3), 16);
        const g = parseInt(safeHex.slice(3, 5), 16);
        const b = parseInt(safeHex.slice(5, 7), 16);

        const safeOpacity = scrim.opacityPercent;
        const safeHeight = scrim.heightPercent;
        const safeSoftness = scrim.softnessPercent;
        const safeOffset = scrim.offsetPercent;
        const dir = scrim.anchor === 'TOP'
            ? '180deg'
            : (scrim.anchor === 'LEFT'
                ? '90deg'
                : (scrim.anchor === 'RIGHT' ? '270deg' : '0deg'));
        const peakAlpha = (safeOpacity / 100).toFixed(3);
        const midAlpha = ((safeOpacity / 100) * 0.38).toFixed(3);
        const end = Math.min(100, safeOffset + safeHeight);
        const feather = safeHeight * (safeSoftness / 100);
        const solidEnd = Math.max(safeOffset, end - feather);
        const mid = solidEnd + (end - solidEnd) * 0.55;

        if (safeOffset === 0) {
            return `linear-gradient(${dir}, rgba(${r},${g},${b},${peakAlpha}) 0%, rgba(${r},${g},${b},${peakAlpha}) ${solidEnd.toFixed(1)}%, rgba(${r},${g},${b},${midAlpha}) ${mid.toFixed(1)}%, rgba(${r},${g},${b},0) ${end.toFixed(1)}%, rgba(${r},${g},${b},0) 100%)`;
        }
        const leadIn = Math.max(0, safeOffset - 2);
        return `linear-gradient(${dir}, rgba(${r},${g},${b},0) 0%, rgba(${r},${g},${b},0) ${leadIn.toFixed(1)}%, rgba(${r},${g},${b},${peakAlpha}) ${safeOffset}%, rgba(${r},${g},${b},${peakAlpha}) ${solidEnd.toFixed(1)}%, rgba(${r},${g},${b},${midAlpha}) ${mid.toFixed(1)}%, rgba(${r},${g},${b},0) ${end.toFixed(1)}%, rgba(${r},${g},${b},0) 100%)`;
    }

    /**
     * Exact parity with Public home-cinema.css default scrim rules
     * across sceneKey, viewport tier (Desktop/Mobile), and theme (light/dark).
     */
    function resolveDefaultScrimCss(sceneKey, isMobile, theme) {
        const key = String(sceneKey || '').toUpperCase();
        const isDark = String(theme || 'light').toLowerCase() === 'dark';
        if (key === 'FOOTER') {
            return 'none';
        }
        if (isMobile) {
            if (key === 'HERO') {
                return 'linear-gradient(180deg, rgba(8, 16, 18, 0.14) 0%, rgba(8, 16, 18, 0.00) 20%, rgba(8, 16, 18, 0.00) 56%, rgba(8, 17, 19, 0.42) 69%, rgba(7, 15, 18, 0.80) 82%, rgba(7, 14, 17, 0.94) 94%, rgba(7, 14, 17, 0.98) 100%)';
            }
            if (key === 'NOVEL') {
                return isDark
                    ? 'linear-gradient(0deg, rgba(18, 17, 16, 0.80) 0%, rgba(18, 17, 16, 0.44) 20%, rgba(18, 17, 16, 0.00) 40%, rgba(18, 17, 16, 0.00) 100%)'
                    : 'linear-gradient(0deg, rgba(244, 241, 236, 0.78) 0%, rgba(244, 241, 236, 0.42) 18%, rgba(244, 241, 236, 0.00) 38%, rgba(244, 241, 236, 0.00) 100%)';
            }
            if (key === 'SCREEN') {
                return 'linear-gradient(0deg, rgba(6, 8, 12, 0.82) 0%, rgba(6, 8, 12, 0.44) 20%, rgba(6, 8, 12, 0.00) 42%, rgba(6, 8, 12, 0.00) 100%)';
            }
            if (key === 'WIKI') {
                return 'linear-gradient(0deg, rgba(11, 15, 17, 0.82) 0%, rgba(11, 15, 17, 0.42) 20%, rgba(11, 15, 17, 0.00) 42%, rgba(11, 15, 17, 0.00) 100%)';
            }
            if (key === 'COMMUNITY') {
                return 'linear-gradient(0deg, rgba(16, 12, 10, 0.80) 0%, rgba(16, 12, 10, 0.40) 20%, rgba(16, 12, 10, 0.00) 42%, rgba(16, 12, 10, 0.00) 100%)';
            }
            return 'linear-gradient(0deg, rgba(9, 13, 18, 0.78) 0%, rgba(9, 13, 18, 0.38) 20%, rgba(9, 13, 18, 0.00) 40%, rgba(9, 13, 18, 0.00) 100%)';
        }

        // Desktop (>= 900px)
        if (key === 'HERO') {
            return 'radial-gradient(ellipse 44% 34% at 48% 24%, rgba(238, 243, 243, 0.46) 0%, rgba(226, 235, 235, 0.14) 56%, rgba(11, 18, 22, 0) 100%), linear-gradient(180deg, rgba(11, 18, 22, 0.08) 0%, rgba(11, 18, 22, 0) 22%, rgba(11, 18, 22, 0) 74%, rgba(10, 16, 20, 0.68) 100%)';
        }
        if (key === 'NOVEL') {
            return isDark
                ? 'linear-gradient(90deg, rgba(20, 19, 18, 0.92) 0%, rgba(20, 19, 18, 0.76) 30%, rgba(20, 19, 18, 0.20) 52%, rgba(20, 19, 18, 0.06) 100%), linear-gradient(180deg, rgba(20, 19, 18, 0.74) 0%, rgba(20, 19, 18, 0) 16%, rgba(20, 19, 18, 0) 84%, rgba(6, 8, 12, 0.62) 100%)'
                : 'linear-gradient(90deg, rgba(244, 241, 236, 0.94) 0%, rgba(244, 241, 236, 0.78) 28%, rgba(244, 241, 236, 0.18) 48%, rgba(244, 241, 236, 0) 68%), linear-gradient(180deg, rgba(244, 241, 236, 0.72) 0%, rgba(244, 241, 236, 0) 16%, rgba(244, 241, 236, 0) 84%, rgba(244, 241, 236, 0.45) 100%)';
        }
        if (key === 'SCREEN') {
            return 'linear-gradient(270deg, rgba(6, 8, 12, 0.92) 0%, rgba(6, 8, 12, 0.76) 30%, rgba(6, 8, 12, 0.16) 50%, rgba(6, 8, 12, 0) 68%), linear-gradient(180deg, rgba(6, 8, 12, 0.36) 0%, rgba(6, 8, 12, 0) 16%, rgba(6, 8, 12, 0) 84%, rgba(8, 11, 14, 0.68) 100%)';
        }
        if (key === 'WIKI') {
            return 'radial-gradient(ellipse 64% 60% at 18% 82%, rgba(10, 14, 16, 0.86) 0%, rgba(10, 14, 16, 0.56) 48%, rgba(10, 14, 16, 0.04) 100%), linear-gradient(180deg, rgba(10, 14, 16, 0.48) 0%, rgba(10, 14, 16, 0) 20%, rgba(10, 14, 16, 0) 66%, rgba(14, 18, 20, 0.84) 100%)';
        }
        if (key === 'COMMUNITY') {
            return 'radial-gradient(ellipse 66% 56% at 22% 86%, rgba(16, 13, 11, 0.88) 0%, rgba(16, 13, 11, 0.52) 50%, rgba(16, 13, 11, 0.02) 100%), linear-gradient(180deg, rgba(16, 14, 13, 0.44) 0%, rgba(16, 13, 11, 0) 20%, rgba(16, 13, 11, 0) 64%, rgba(16, 13, 11, 0.84) 100%)';
        }
        return 'linear-gradient(90deg, rgba(9, 13, 18, 0.78) 0%, rgba(9, 13, 18, 0.42) 48%, rgba(9, 13, 18, 0.14) 100%)';
    }

    function resolveEffectiveScrimCss(sceneKey, isMobile, theme, scrimCfg) {
        if (scrimCfg) {
            return buildScrimCssBackground(scrimCfg);
        }
        return resolveDefaultScrimCss(sceneKey, isMobile, theme);
    }

    function normalizeTextBackdrop(raw) {
        if (!raw || typeof raw !== 'object') {
            return null;
        }
        return {
            enabled: raw.enabled !== false,
            color: sanitizeHex(raw.color, DEFAULT_TEXT_BACKDROP_CONFIG.color),
            opacityPercent: clampInt(raw.opacityPercent, 0, 100, DEFAULT_TEXT_BACKDROP_CONFIG.opacityPercent),
            softnessPercent: clampInt(raw.softnessPercent, 0, 100, DEFAULT_TEXT_BACKDROP_CONFIG.softnessPercent),
            extentPercent: clampInt(raw.extentPercent, 0, 60, DEFAULT_TEXT_BACKDROP_CONFIG.extentPercent)
        };
    }

    function buildRectangularFeatherMask(softnessPercent) {
        const safeSoftness = clampInt(softnessPercent, 0, 100, 0);
        if (safeSoftness <= 0) {
            return 'none';
        }
        const feather = (safeSoftness / 100) * 32;
        const mid = feather * 0.45;
        const endInner = 100 - feather;
        const endMid = 100 - mid;
        const fStr = feather.toFixed(1);
        const mStr = mid.toFixed(1);
        const eiStr = endInner.toFixed(1);
        const emStr = endMid.toFixed(1);
        return `linear-gradient(90deg, rgba(0,0,0,0) 0%, rgba(0,0,0,0.42) ${mStr}%, rgba(0,0,0,1) ${fStr}%, rgba(0,0,0,1) ${eiStr}%, rgba(0,0,0,0.42) ${emStr}%, rgba(0,0,0,0) 100%), linear-gradient(180deg, rgba(0,0,0,0) 0%, rgba(0,0,0,0.42) ${mStr}%, rgba(0,0,0,1) ${fStr}%, rgba(0,0,0,1) ${eiStr}%, rgba(0,0,0,0.42) ${emStr}%, rgba(0,0,0,0) 100%)`;
    }

    /**
     * Exact formula parity with Java PublicHomepageTextBackdropDTO (CLOSE08A).
     * Exclusively renders a rectangular translucent card with square corners (borderRadius = '0px').
     * Softness 0% = crisp rectangle (maskImage = 'none').
     * Softness 1..100% = progressive rectangular perimeter feathering via two-axis linear mask.
     */
    function buildTextBackdropCss(raw, isMobile) {
        const tb = normalizeTextBackdrop(raw);
        if (!tb || tb.enabled === false || tb.opacityPercent <= 0) {
            return {
                active: false,
                mode: (tb && tb.enabled === false) ? 'off' : 'custom',
                background: 'none',
                maskImage: 'none',
                inset: '0px',
                borderRadius: '0px'
            };
        }
        const safeHex = tb.color;
        const r = parseInt(safeHex.slice(1, 3), 16);
        const g = parseInt(safeHex.slice(3, 5), 16);
        const b = parseInt(safeHex.slice(5, 7), 16);

        const peakAlpha = (tb.opacityPercent / 100).toFixed(3);
        const padY = isMobile
            ? Math.round(12 + tb.extentPercent * 1.0)
            : Math.round(16 + tb.extentPercent * 1.4);
        const padX = isMobile
            ? Math.round(16 + tb.extentPercent * 1.2)
            : Math.round(22 + tb.extentPercent * 1.6);
        const inset = `-${padY}px -${padX}px`;

        return {
            active: true,
            mode: 'custom',
            background: `linear-gradient(0deg, rgba(${r},${g},${b},${peakAlpha}), rgba(${r},${g},${b},${peakAlpha}))`,
            maskImage: buildRectangularFeatherMask(tb.softnessPercent),
            inset,
            borderRadius: '0px'
        };
    }

    function getRecommendedCustomTextBackdrop(sceneKey, isMobile, theme) {
        const key = String(sceneKey || '').toUpperCase();
        const isDark = String(theme || 'light').toLowerCase() === 'dark';
        if (key === 'NOVEL') {
            return isDark
                ? { enabled: true, color: '#141312', opacityPercent: 72, softnessPercent: 45, extentPercent: 28 }
                : { enabled: true, color: '#F4F1EC', opacityPercent: 78, softnessPercent: 45, extentPercent: 28 };
        }
        if (key === 'HERO' && !isMobile) {
            return { enabled: true, color: '#ECF2F2', opacityPercent: 52, softnessPercent: 45, extentPercent: 28 };
        }
        return { enabled: true, color: '#0A0E12', opacityPercent: 60, softnessPercent: 45, extentPercent: 28 };
    }

    /**
     * Exact parity with Public home-cinema.css inherited custom-position rectangular text backdrops (CLOSE08A).
     * Returns active=false for native default positioning (HOME04 untouched) and FOOTER.
     */
    function resolveDefaultTextBackdropCss(sceneKey, isMobile, theme, isCustomPosition) {
        const key = String(sceneKey || '').toUpperCase();
        if (!isCustomPosition || key === 'FOOTER') {
            return { active: false, mode: 'default', background: 'none', maskImage: 'none', inset: '0px', borderRadius: '0px' };
        }
        const isDark = String(theme || 'light').toLowerCase() === 'dark';
        const inset = isMobile ? '-34px -38px' : '-44px -48px';
        const maskImage = buildRectangularFeatherMask(45);
        if (key === 'HERO' && !isMobile) {
            return {
                active: true,
                mode: 'default',
                background: 'linear-gradient(0deg, rgba(236,242,242,0.520), rgba(236,242,242,0.520))',
                maskImage,
                inset,
                borderRadius: '0px'
            };
        }
        if (key === 'NOVEL') {
            if (isDark) {
                return {
                    active: true,
                    mode: 'default',
                    background: 'linear-gradient(0deg, rgba(20,19,18,0.720), rgba(20,19,18,0.720))',
                    maskImage,
                    inset,
                    borderRadius: '0px'
                };
            }
            return {
                active: true,
                mode: 'default',
                background: 'linear-gradient(0deg, rgba(244,241,236,0.780), rgba(244,241,236,0.780))',
                maskImage,
                inset,
                borderRadius: '0px'
            };
        }
        return {
            active: true,
            mode: 'default',
            background: 'linear-gradient(0deg, rgba(10,14,18,0.580), rgba(10,14,18,0.580))',
            maskImage,
            inset,
            borderRadius: '0px'
        };
    }

    function resolveEffectiveTextBackdropCss(sceneKey, isMobile, theme, isCustomPosition, textBackdropCfg) {
        if (String(sceneKey || '').toUpperCase() === 'FOOTER') {
            return { active: false, mode: 'off', background: 'none', maskImage: 'none', inset: '0px', borderRadius: '0px' };
        }
        if (textBackdropCfg === null || textBackdropCfg === undefined) {
            return resolveDefaultTextBackdropCss(sceneKey, isMobile, theme, isCustomPosition);
        }
        if (textBackdropCfg.enabled === false) {
            return { active: false, mode: 'off', background: 'none', maskImage: 'none', inset: '0px', borderRadius: '0px' };
        }
        return buildTextBackdropCss(textBackdropCfg, isMobile);
    }

    /**
     * Exact parity with Public home-cinema.css scene typography, accent rule,
     * and CTA tokens across sceneKey, viewport tier, and theme (light/dark).
     */
    function resolveSceneVisualPalette(sceneKey, isMobile, theme) {
        const key = String(sceneKey || '').toUpperCase();
        const isDark = String(theme || 'light').toLowerCase() === 'dark';

        if (key === 'HERO') {
            if (!isMobile) {
                return {
                    stageBg: '#081214',
                    titleColor: '#0D161B',
                    subColor: '#1D2F36',
                    taglineColor: '#152329',
                    descColor: '#152329',
                    ruleColor: 'rgba(20, 34, 40, 0.38)',
                    titleShadow: '0 2px 30px rgba(244, 248, 248, 0.88), 0 1px 10px rgba(244, 248, 248, 0.62)',
                    subShadow: '0 1px 14px rgba(246, 249, 249, 0.90)',
                    taglineShadow: '0 1px 16px rgba(246, 249, 249, 0.92)',
                    descShadow: 'none',
                    ctaBg: 'rgba(11, 17, 21, 0.46)',
                    ctaBorder: 'rgba(244, 240, 232, 0.24)',
                    ctaColor: '#FAF6EE',
                    ctaShadow: 'none',
                    mediaFilter: 'none'
                };
            }
            return {
                stageBg: '#081214',
                titleColor: '#FAF7F0',
                subColor: '#DFC79D',
                taglineColor: 'rgba(248, 244, 236, 0.94)',
                descColor: 'rgba(248, 244, 236, 0.94)',
                ruleColor: 'rgba(223, 199, 157, 0.56)',
                titleShadow: '0 4px 24px rgba(4, 10, 12, 0.72)',
                subShadow: 'none',
                taglineShadow: '0 2px 14px rgba(4, 10, 12, 0.68)',
                descShadow: 'none',
                ctaBg: 'rgba(8, 16, 19, 0.54)',
                ctaBorder: 'rgba(235, 228, 214, 0.28)',
                ctaColor: '#FAF6EE',
                ctaShadow: 'none',
                mediaFilter: 'none'
            };
        }

        if (key === 'NOVEL') {
            if (isDark) {
                return {
                    stageBg: '#141312',
                    titleColor: '#EFECE6',
                    subColor: '#C4A482',
                    taglineColor: 'rgba(236, 231, 223, 0.90)',
                    descColor: 'rgba(236, 231, 223, 0.88)',
                    ruleColor: '#C4A482',
                    titleShadow: 'none',
                    subShadow: 'none',
                    taglineShadow: 'none',
                    descShadow: 'none',
                    ctaBg: 'rgba(20, 19, 18, 0.74)',
                    ctaBorder: '#C4A482',
                    ctaColor: '#FAF6EE',
                    ctaShadow: 'inset 0 1px 0 rgba(255, 255, 255, 0.08)',
                    mediaFilter: isMobile ? 'brightness(0.86) contrast(1.05)' : 'none'
                };
            }
            return {
                stageBg: '#F4F1EC',
                titleColor: '#1D1C1A',
                subColor: '#6C584C',
                taglineColor: '#433F39',
                descColor: '#433F39',
                ruleColor: '#6C584C',
                titleShadow: 'none',
                subShadow: 'none',
                taglineShadow: 'none',
                descShadow: 'none',
                ctaBg: '#1F1E1C',
                ctaBorder: '#1F1E1C',
                ctaColor: '#FAF9F6',
                ctaShadow: '0 6px 18px rgba(31, 30, 28, 0.14)',
                mediaFilter: 'none'
            };
        }

        if (key === 'SCREEN') {
            return {
                stageBg: '#06080C',
                titleColor: '#FAF6EE',
                subColor: '#D4A14B',
                taglineColor: 'rgba(246, 242, 234, 0.90)',
                descColor: 'rgba(246, 242, 234, 0.90)',
                ruleColor: '#D4A14B',
                titleShadow: '0 2px 14px rgba(4, 10, 14, 0.56)',
                subShadow: 'none',
                taglineShadow: 'none',
                descShadow: '0 1px 10px rgba(4, 10, 14, 0.45)',
                ctaBg: isMobile ? 'rgba(12, 16, 22, 0.62)' : 'rgba(12, 16, 22, 0.54)',
                ctaBorder: '#D4A14B',
                ctaColor: '#FAF6EE',
                ctaShadow: 'none',
                mediaFilter: 'none'
            };
        }

        if (key === 'WIKI') {
            return {
                stageBg: '#0B0F11',
                titleColor: '#FAF6EE',
                subColor: '#83AB9B',
                taglineColor: 'rgba(246, 242, 234, 0.90)',
                descColor: 'rgba(246, 242, 234, 0.90)',
                ruleColor: '#83AB9B',
                titleShadow: '0 2px 14px rgba(4, 10, 14, 0.56)',
                subShadow: 'none',
                taglineShadow: 'none',
                descShadow: '0 1px 10px rgba(4, 10, 14, 0.45)',
                ctaBg: isMobile ? 'rgba(12, 16, 22, 0.62)' : 'rgba(12, 16, 22, 0.54)',
                ctaBorder: '#83AB9B',
                ctaColor: '#FAF6EE',
                ctaShadow: 'none',
                mediaFilter: 'none'
            };
        }

        if (key === 'COMMUNITY') {
            return {
                stageBg: '#120F0D',
                titleColor: '#FAF6EE',
                subColor: '#D6B98C',
                taglineColor: 'rgba(246, 242, 234, 0.90)',
                descColor: 'rgba(246, 242, 234, 0.90)',
                ruleColor: '#D6B98C',
                titleShadow: '0 2px 14px rgba(4, 10, 14, 0.56)',
                subShadow: 'none',
                taglineShadow: 'none',
                descShadow: '0 1px 10px rgba(4, 10, 14, 0.45)',
                ctaBg: isMobile ? 'rgba(12, 16, 22, 0.62)' : 'rgba(12, 16, 22, 0.54)',
                ctaBorder: '#D6B98C',
                ctaColor: '#FAF6EE',
                ctaShadow: 'none',
                mediaFilter: 'none'
            };
        }

        if (key === 'FOOTER') {
            return {
                stageBg: isDark ? '#141312' : '#FAF9F6',
                titleColor: isDark ? '#EFECE6' : '#1D1C1A',
                subColor: isDark ? '#A6A9B1' : '#555962',
                taglineColor: isDark ? '#A6A9B1' : '#555962',
                descColor: isDark ? '#C5C2BC' : '#433F39',
                ruleColor: isDark ? '#3A3734' : '#D9D5CE',
                titleShadow: 'none',
                subShadow: 'none',
                taglineShadow: 'none',
                descShadow: 'none',
                ctaBg: 'transparent',
                ctaBorder: 'transparent',
                ctaColor: isDark ? '#EFECE6' : '#1D1C1A',
                ctaShadow: 'none',
                mediaFilter: 'none'
            };
        }

        // Custom cinematic scene
        return {
            stageBg: '#0D1218',
            titleColor: '#F4F0E8',
            subColor: '#D6B98C',
            taglineColor: 'rgba(244, 240, 232, 0.90)',
            descColor: 'rgba(244, 240, 232, 0.90)',
            ruleColor: '#D6B98C',
            titleShadow: '0 2px 14px rgba(4, 10, 14, 0.56)',
            subShadow: 'none',
            taglineShadow: 'none',
            descShadow: '0 1px 10px rgba(4, 10, 14, 0.45)',
            ctaBg: isMobile ? 'rgba(12, 16, 22, 0.62)' : 'rgba(12, 16, 22, 0.54)',
            ctaBorder: '#D6B98C',
            ctaColor: '#FAF6EE',
            ctaShadow: 'none',
            mediaFilter: 'none'
        };
    }

    return {
        DEFAULT_SCRIM_CONFIG,
        SCRIM_SWATCHES,
        DEFAULT_TEXT_BACKDROP_CONFIG,
        TEXT_BACKDROP_SWATCHES,
        clampInt,
        sanitizeHex,
        normalizeAnchor,
        normalizeScrim,
        buildScrimCssBackground,
        resolveDefaultScrimCss,
        resolveEffectiveScrimCss,
        normalizeTextBackdrop,
        buildRectangularFeatherMask,
        buildTextBackdropCss,
        getRecommendedCustomTextBackdrop,
        resolveDefaultTextBackdropCss,
        resolveEffectiveTextBackdropCss,
        resolveSceneVisualPalette
    };
});
