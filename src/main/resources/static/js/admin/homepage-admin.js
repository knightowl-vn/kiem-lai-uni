/* ==========================================================================
   Kiem Lai Universe — Production Admin Homepage Editor Controller (ADM-CLOSE01)
   Wired to /admin/homepage/api/** + CSRF-protected POST /admin/homepage/preview.
   Consumes KiemLaiAdminGeometryAdapter (Contract v1.2: logical-viewport scaling,
   symmetric Desktop 10%/10% & Mobile 5%/5%, zero-travel preservation, overflow check).
   ========================================================================== */

(function () {
    'use strict';

    const appEl = document.getElementById('hpAdminApp');
    if (!appEl) return;

    const geom = window.KiemLaiAdminGeometryAdapter;
    if (!geom) return;
    const textMotion = window.KiemLaiHomeTextMotion || null;
    const homeScrim = window.KiemLaiHomeScrim || null;

    const API_BASE = appEl.getAttribute('data-api-base') || '/admin/homepage/api';
    const PREVIEW_URL = appEl.getAttribute('data-preview-url') || '/admin/homepage/preview';
    const CSRF_TOKEN = document.querySelector('meta[name="_csrf"]')?.getAttribute('content') || '';
    const CSRF_HEADER = document.querySelector('meta[name="_csrf_header"]')?.getAttribute('content') || 'X-CSRF-TOKEN';

    const SCENE_META = [
        { key: 'HERO', domId: 'sceneHero', name: 'Hero', isCustom: false, supportsDesktopVideo: true, supportsMobileVideo: false, supportsContentPos: true, supportsTextMotion: true, isHero: true, defaultFocalD: [50, 48], defaultFocalM: [50, 42], defaultPosD: [50, 6], defaultPosM: [50, 96] },
        { key: 'NOVEL', domId: 'sceneNovel', name: 'Tiểu thuyết', isCustom: false, supportsDesktopVideo: true, supportsMobileVideo: true, supportsContentPos: true, supportsTextMotion: true, isHero: false, defaultFocalD: [64, 46], defaultFocalM: [50, 22], defaultPosD: [0, 50], defaultPosM: [0, 96] },
        { key: 'SCREEN', domId: 'sceneScreen', name: 'Phim', isCustom: false, supportsDesktopVideo: true, supportsMobileVideo: true, supportsContentPos: true, supportsTextMotion: true, isHero: false, defaultFocalD: [92, 34], defaultFocalM: [50, 8], defaultPosD: [100, 50], defaultPosM: [0, 96] },
        { key: 'WIKI', domId: 'sceneWiki', name: 'Wiki', isCustom: false, supportsDesktopVideo: true, supportsMobileVideo: false, supportsContentPos: true, supportsTextMotion: true, isHero: false, defaultFocalD: [56, 36], defaultFocalM: [50, 24], defaultPosD: [0, 94], defaultPosM: [0, 96] },
        { key: 'COMMUNITY', domId: 'sceneCommunity', name: 'Cộng đồng', isCustom: false, supportsDesktopVideo: true, supportsMobileVideo: false, supportsContentPos: true, supportsTextMotion: true, isHero: false, defaultFocalD: [54, 32], defaultFocalM: [50, 34], defaultPosD: [0, 94], defaultPosM: [0, 96] },
        { key: 'FOOTER', domId: 'sceneFooter', name: 'Chân trang', isCustom: false, supportsDesktopVideo: false, supportsMobileVideo: false, supportsContentPos: false, supportsTextMotion: false, isHero: false, defaultFocalD: [50, 42], defaultFocalM: [50, 42], defaultPosD: [null, null], defaultPosM: [null, null] }
    ];
    const SCENE_MAP = Object.fromEntries(SCENE_META.map((s) => [s.key, s]));
    const DEFAULT_DESTINATIONS = [
        { value: '', label: 'Không gắn liên kết (Sắp ra mắt)' },
        { value: '/novel', label: 'Tiểu thuyết (/novel)' },
        { value: '/screen', label: 'Phim (/screen)' },
        { value: '/wiki', label: 'Wiki (/wiki)' },
        { value: '/community', label: 'Cộng đồng (/community)' },
        { value: '/search', label: 'Tìm kiếm (/search)' },
        { value: '/wiki?type=character', label: 'Wiki · Nhân vật' },
        { value: '/wiki?type=realm', label: 'Wiki · Cảnh giới' },
        { value: '/wiki?type=faction', label: 'Wiki · Thế lực' },
        { value: '/wiki?type=location', label: 'Wiki · Địa danh' },
        { value: '/wiki?type=timeline-event', label: 'Wiki · Niên biểu' }
    ];

    function isCustomSceneKey(key) {
        return typeof key === 'string' && /^CUSTOM_[A-Z0-9]{8,32}$/.test(key);
    }

    function getSceneMeta(key, cfgOverride) {
        if (SCENE_MAP[key]) return SCENE_MAP[key];
        const cfg = cfgOverride || (state.workingScenes && state.workingScenes[key]) || {};
        return {
            key,
            domId: isCustomSceneKey(key) ? ('sceneCustom_' + key.slice('CUSTOM_'.length)) : key,
            name: cfg.adminName || cfg.heading || 'Phân cảnh tùy chỉnh',
            isCustom: true,
            supportsDesktopVideo: true,
            supportsMobileVideo: true,
            supportsContentPos: true,
            supportsTextMotion: true,
            isHero: false,
            defaultFocalD: [50, 50],
            defaultFocalM: [50, 45],
            defaultPosD: [24, 52],
            defaultPosM: [50, 66]
        };
    }

    function getMaxCustomScenes() {
        return (state.server && Number(state.server.maxCustomScenes)) || 4;
    }

    function getAllowedDestinations() {
        return (state.server && Array.isArray(state.server.allowedDestinations) && state.server.allowedDestinations.length)
            ? state.server.allowedDestinations
            : DEFAULT_DESTINATIONS;
    }

    function getCustomSceneCount() {
        return (state.workingOrder || []).filter(isCustomSceneKey).length;
    }

    function generateCustomSceneKey() {
        let hex = '';
        if (typeof window.crypto !== 'undefined' && typeof window.crypto.getRandomValues === 'function') {
            const bytes = new Uint8Array(6);
            window.crypto.getRandomValues(bytes);
            hex = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('').toUpperCase();
        } else {
            hex = (Date.now().toString(16) + Math.random().toString(16).slice(2)).replace(/[^0-9a-f]/gi, '').toUpperCase().slice(0, 12).padEnd(12, '0');
        }
        let candidate = 'CUSTOM_' + hex;
        while ((state.workingOrder || []).includes(candidate)) {
            candidate = 'CUSTOM_' + Math.random().toString(16).slice(2, 14).toUpperCase().padEnd(12, 'A');
        }
        return candidate;
    }

    const SWATCHES = ['#FAF7F0', '#0D161B', '#D6B98C', '#83AB9B', '#F4F1EC'];
    const SCRIM_SWATCHES = homeScrim ? homeScrim.SCRIM_SWATCHES : ['#0C1018', '#141210', '#0E1214', '#1E1B2E', '#F4F1EC'];
    const TEXT_BACKDROP_SWATCHES = homeScrim ? homeScrim.TEXT_BACKDROP_SWATCHES : ['#0C1018', '#141312', '#1B2230', '#ECF2F2', '#F4F1EC'];
    const DEFAULT_SCRIM_CONFIG = homeScrim ? homeScrim.DEFAULT_SCRIM_CONFIG : {
        enabled: true,
        color: '#0C1018',
        opacityPercent: 55,
        anchor: 'BOTTOM',
        heightPercent: 38,
        softnessPercent: 70,
        offsetPercent: 0
    };
    const DEFAULT_TEXT_BACKDROP_CONFIG = homeScrim ? homeScrim.DEFAULT_TEXT_BACKDROP_CONFIG : {
        enabled: true,
        color: '#0C1018',
        opacityPercent: 68,
        softnessPercent: 90,
        extentPercent: 35
    };

    function buildScrimCssBackground(scrim) {
        if (homeScrim) {
            return homeScrim.buildScrimCssBackground(scrim);
        }
        if (!scrim || scrim.enabled === false || Number(scrim.opacityPercent) <= 0) {
            return 'none';
        }
        const rawHex = String(scrim.color || '#0C1018').trim().toUpperCase();
        const safeHex = /^#[0-9A-F]{6}$/.test(rawHex) ? rawHex : '#0C1018';
        const r = parseInt(safeHex.slice(1, 3), 16);
        const g = parseInt(safeHex.slice(3, 5), 16);
        const b = parseInt(safeHex.slice(5, 7), 16);
        const safeOpacity = Math.max(0, Math.min(100, Math.round(Number(scrim.opacityPercent) || 0)));
        const safeHeight = Math.max(10, Math.min(85, Math.round(Number(scrim.heightPercent) || 38)));
        const safeSoftness = Math.max(0, Math.min(100, Math.round(Number(scrim.softnessPercent) ?? 70)));
        const safeOffset = Math.max(0, Math.min(30, Math.round(Number(scrim.offsetPercent) || 0)));
        const anchorUp = String(scrim.anchor || 'BOTTOM').trim().toUpperCase();
        const dir = anchorUp === 'TOP'
            ? '180deg'
            : (anchorUp === 'LEFT' ? '90deg' : (anchorUp === 'RIGHT' ? '270deg' : '0deg'));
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

    function resolveEffectiveEditorScrimCss(sceneKey, isMobile, scrimCfg, theme) {
        const activeTheme = theme || state.editorTheme || 'light';
        if (homeScrim) {
            return homeScrim.resolveEffectiveScrimCss(sceneKey, isMobile, activeTheme, scrimCfg);
        }
        if (scrimCfg) {
            return buildScrimCssBackground(scrimCfg);
        }
        if (sceneKey === 'FOOTER') return 'none';
        if (isMobile) {
            if (sceneKey === 'NOVEL') {
                return activeTheme === 'dark'
                    ? 'linear-gradient(0deg, rgba(18, 17, 16, 0.80) 0%, rgba(18, 17, 16, 0.44) 20%, rgba(18, 17, 16, 0.00) 40%, rgba(18, 17, 16, 0.00) 100%)'
                    : 'linear-gradient(0deg, rgba(244, 241, 236, 0.78) 0%, rgba(244, 241, 236, 0.42) 18%, rgba(244, 241, 236, 0.00) 38%, rgba(244, 241, 236, 0.00) 100%)';
            }
            return 'linear-gradient(0deg, rgba(8, 14, 18, 0.80) 0%, rgba(8, 14, 18, 0.40) 20%, rgba(8, 14, 18, 0.00) 42%, rgba(8, 14, 18, 0.00) 100%)';
        }
        if (sceneKey === 'HERO') {
            return 'radial-gradient(ellipse 44% 34% at 48% 24%, rgba(238, 243, 243, 0.46) 0%, rgba(226, 235, 235, 0.14) 56%, rgba(11, 18, 22, 0) 100%), linear-gradient(180deg, rgba(11, 18, 22, 0.08) 0%, rgba(11, 18, 22, 0) 22%, rgba(11, 18, 22, 0) 74%, rgba(10, 16, 20, 0.68) 100%)';
        }
        if (sceneKey === 'NOVEL') {
            return activeTheme === 'dark'
                ? 'linear-gradient(90deg, rgba(20, 19, 18, 0.92) 0%, rgba(20, 19, 18, 0.76) 30%, rgba(20, 19, 18, 0.20) 52%, rgba(20, 19, 18, 0.06) 100%), linear-gradient(180deg, rgba(20, 19, 18, 0.74) 0%, rgba(20, 19, 18, 0) 16%, rgba(20, 19, 18, 0) 84%, rgba(6, 8, 12, 0.62) 100%)'
                : 'linear-gradient(90deg, rgba(244, 241, 236, 0.94) 0%, rgba(244, 241, 236, 0.78) 28%, rgba(244, 241, 236, 0.18) 48%, rgba(244, 241, 236, 0) 68%), linear-gradient(180deg, rgba(244, 241, 236, 0.72) 0%, rgba(244, 241, 236, 0) 16%, rgba(244, 241, 236, 0) 84%, rgba(244, 241, 236, 0.45) 100%)';
        }
        return 'linear-gradient(90deg, rgba(9, 13, 18, 0.78) 0%, rgba(9, 13, 18, 0.42) 48%, rgba(9, 13, 18, 0.14) 100%)';
    }

    function resolveEditorVisualPalette(sceneKey, isMobile, theme) {
        const activeTheme = theme || state.editorTheme || 'light';
        if (homeScrim) {
            return homeScrim.resolveSceneVisualPalette(sceneKey, isMobile, activeTheme);
        }
        return {
            stageBg: '#0d121a',
            titleColor: '#FAF6EE',
            subColor: '#D6B98C',
            taglineColor: 'rgba(246, 242, 234, 0.90)',
            descColor: 'rgba(246, 242, 234, 0.90)',
            ruleColor: '#D6B98C',
            titleShadow: '0 2px 14px rgba(4, 10, 14, 0.56)',
            subShadow: 'none',
            taglineShadow: 'none',
            descShadow: 'none',
            ctaBg: 'rgba(12, 16, 22, 0.54)',
            ctaBorder: '#D6B98C',
            ctaColor: '#FAF6EE',
            ctaShadow: 'none',
            mediaFilter: 'none'
        };
    }

    function isSceneCustomPositioned(meta, cfg, isMobile) {
        if (!meta || !meta.supportsContentPos || !cfg) return false;
        const defPos = isMobile ? meta.defaultPosM : meta.defaultPosD;
        const cx = isMobile ? cfg.contentMobileX : cfg.contentDesktopX;
        const cy = isMobile ? cfg.contentMobileY : cfg.contentDesktopY;
        return cx !== defPos[0] || cy !== defPos[1];
    }

    function resolveEffectiveEditorTextBackdrop(sceneKey, meta, cfg, isMobile, theme) {
        const activeTheme = theme || state.editorTheme || 'light';
        const tbCfg = isMobile ? cfg?.textBackdropMobile : cfg?.textBackdropDesktop;
        const isCustomPos = isSceneCustomPositioned(meta, cfg, isMobile);
        if (homeScrim && typeof homeScrim.resolveEffectiveTextBackdropCss === 'function') {
            return homeScrim.resolveEffectiveTextBackdropCss(sceneKey, isMobile, activeTheme, isCustomPos, tbCfg);
        }
        return { active: false, mode: tbCfg && tbCfg.enabled === false ? 'off' : 'default', background: 'none', maskImage: 'none', inset: '0px', borderRadius: '0px' };
    }

    function getRecommendedTextBackdropForScene(sceneKey, isMobile, theme) {
        const activeTheme = theme || state.editorTheme || 'light';
        if (homeScrim && typeof homeScrim.getRecommendedCustomTextBackdrop === 'function') {
            return homeScrim.getRecommendedCustomTextBackdrop(sceneKey, isMobile, activeTheme);
        }
        return Object.assign({}, DEFAULT_TEXT_BACKDROP_CONFIG);
    }
    const SNAP_ENTER_DISPLAY_PX = 7;
    const SNAP_EXIT_DISPLAY_PX = 11;
    const MAX_UPLOAD_BYTES = 10 * 1024 * 1024;
    const MAX_DESKTOP_VIDEO_BYTES = 10 * 1024 * 1024;
    const MAX_MOBILE_VIDEO_BYTES = 5 * 1024 * 1024;
    const MAX_PREPARE_VIDEO_SOURCE_BYTES = 50 * 1024 * 1024;
    const ALLOWED_UPLOAD_MIMES = new Set(['image/jpeg', 'image/png', 'image/webp']);
    const ALLOWED_UPLOAD_EXTS = new Set(['jpg', 'jpeg', 'png', 'webp']);
    const ALLOWED_VIDEO_MIMES = new Set(['video/mp4']);
    const ALLOWED_VIDEO_EXTS = new Set(['mp4']);
    const VIDEO_SLOT_POLICIES = {
        DESKTOP_VIDEO: {
            label: 'Desktop',
            minW: 640, maxW: 1920, minH: 360, maxH: 1080,
            maxBytes: MAX_DESKTOP_VIDEO_BYTES, maxDuration: 15,
            aspects: [
                { id: 'NATIVE', label: 'Giữ tỷ lệ gốc', cssRatio: null },
                { id: '16:9', label: '16:9', cssRatio: '16 / 9' },
                { id: '16:10', label: '16:10', cssRatio: '16 / 10' }
            ],
            defaultCropAspect: '16:9'
        },
        MOBILE_VIDEO: {
            label: 'Mobile',
            minW: 360, maxW: 1080, minH: 480, maxH: 1920,
            maxBytes: MAX_MOBILE_VIDEO_BYTES, maxDuration: 12,
            aspects: [
                { id: 'NATIVE', label: 'Giữ tỷ lệ gốc', cssRatio: null },
                { id: '9:16', label: '9:16', cssRatio: '9 / 16' },
                { id: '3:4', label: '3:4', cssRatio: '3 / 4' }
            ],
            defaultCropAspect: '9:16'
        }
    };

    // VIS-AUDIT-01: Load existing self-hosted WOFF2 faces strictly for the Homepage editable canvas
    // via CSS Font Loading API (zero kl-ds-* stylesheet activation on Admin UI, zero CDN, zero duplicate binaries).
    const EDITABLE_CANVAS_FONT_FACES = [
        { family: 'Source Serif 4', weight: '400', style: 'normal', url: '/fonts/source-serif-4/SourceSerif4-Regular.ttf.woff2' },
        { family: 'Source Serif 4', weight: '600', style: 'normal', url: '/fonts/source-serif-4/SourceSerif4-Semibold.ttf.woff2' },
        { family: 'Source Serif 4', weight: '700', style: 'normal', url: '/fonts/source-serif-4/SourceSerif4-Bold.ttf.woff2' },
        { family: 'Be Vietnam Pro', weight: '400', style: 'normal', url: '/fonts/be-vietnam-pro/BeVietnamPro-Regular.woff2' },
        { family: 'Be Vietnam Pro', weight: '500', style: 'normal', url: '/fonts/be-vietnam-pro/BeVietnamPro-Medium.woff2' },
        { family: 'Be Vietnam Pro', weight: '700', style: 'normal', url: '/fonts/be-vietnam-pro/BeVietnamPro-Bold.woff2' }
    ];

    let canvasFontsRequested = false;

    function ensureEditableCanvasFontsLoaded() {
        if (canvasFontsRequested) return Promise.resolve();
        canvasFontsRequested = true;
        if (typeof window.FontFace !== 'function' || !document.fonts || typeof document.fonts.add !== 'function') {
            return Promise.resolve();
        }
        const loads = EDITABLE_CANVAS_FONT_FACES.map((spec) => {
            try {
                const face = new window.FontFace(
                    spec.family,
                    `url('${spec.url}') format('woff2')`,
                    { weight: spec.weight, style: spec.style, display: 'swap' }
                );
                document.fonts.add(face);
                return typeof face.load === 'function' ? face.load().catch(() => null) : Promise.resolve(face);
            } catch (_err) {
                return Promise.resolve(null);
            }
        });
        return Promise.allSettled(loads).then(() => {
            if (state.activeSceneKey) layoutEditorStage();
        });
    }

    const state = {
        server: null,
        workingOrder: SCENE_META.map((m) => m.key),
        workingScenes: null,
        mediaCatalog: { byVersion: {}, byAsset: {} },
        dirty: false,
        editSeq: 0,
        savingDraft: false,
        publishing: false,
        stateRequestSeq: 0,
        activeSceneKey: null,
        draggingRowKey: null,
        pendingDeleteSceneKey: null,
        openDisclosures: { focal: false },
        editorTab: 'background',
        editorTheme: 'light',
        device: 'desktop',
        editorDesktopViewport: 'desktop-16-10',
        editorMobileViewport: 'mobile-390',
        mode: 'image',
        snapEnabled: true,
        stageScale: 1,
        editorVideoPreviewActive: false,
        posterErrors: {},
        posterBusyKey: null,
        posterTaskSeq: 0,
        draftEpoch: 0,
        slotBackgroundGen: {},
        posterBusyKeys: {},
        picker: {
            open: false,
            tab: 'upload',
            sceneKey: null,
            slot: null,
            purpose: 'primary',
            allowVideo: false,
            mediaKind: 'IMAGE',
            candidates: [],
            selectedId: null,
            hasMore: false,
            upperBound: null,
            nextAfterCreatedAt: null,
            nextAfterAssetId: null,
            loadingLibrary: false,
            libraryLoaded: false,
            libraryError: null,
            resolvingPoster: false,
            selectedFile: null,
            previewObjectUrl: null,
            uploading: false,
            uploadPhase: 'idle',
            uploadProgress: null,
            uploadError: null,
            uploadErrorKind: null,
            videoMeta: null,
            serverDiagnostics: null,
            advancedOpen: false,
            activePreparing: false,
            prepareAspect: 'NATIVE',
            prepareFocalX: 50,
            prepareFocalY: 50,
            prepareFramingTouched: false,
            prepareTrimStart: 0,
            prepareTrimDuration: null,
            activeXhr: null,
            requestSeq: 0
        },
        preview: { device: 'desktop-16-10', theme: 'light', source: 'draft', revisionId: null, motion: 'standard' }
    };

    function isAuthoritativeDeliveryUrl(url) {
        if (typeof url !== 'string') return false;
        const trimmed = url.trim();
        return trimmed.startsWith('https://') && !trimmed.startsWith('blob:');
    }

    function sanitizeMediaRecord(raw) {
        if (!raw || !raw.assetId) return null;
        return {
            assetId: raw.assetId,
            currentVersionId: raw.currentVersionId || null,
            currentVersionNumber: raw.currentVersionNumber || 1,
            mediaType: raw.mediaType || null,
            visibility: raw.visibility || null,
            status: raw.status || null,
            originalFilename: raw.originalFilename || null,
            mimeType: raw.mimeType || null,
            sizeBytes: raw.sizeBytes || 0,
            publicDeliveryUrl: isAuthoritativeDeliveryUrl(raw.publicDeliveryUrl) ? raw.publicDeliveryUrl.trim() : null,
            thumbnailUrl: isAuthoritativeDeliveryUrl(raw.thumbnailUrl) ? raw.thumbnailUrl.trim() : null,
            protectedMediaSource: Boolean(raw.protectedMediaSource),
            rightsStatus: raw.rightsStatus || 'PENDING_RIGHTS',
            publishEligible: Boolean(raw.publishEligible)
        };
    }

    function registerMediaRecord(raw) {
        const clean = sanitizeMediaRecord(raw);
        if (!clean) return null;
        if (clean.currentVersionId) {
            state.mediaCatalog.byVersion[`${clean.assetId}:${clean.currentVersionId}`] = clean;
            if (state.server) {
                if (!state.server.referencedMediaByVersion) state.server.referencedMediaByVersion = {};
                state.server.referencedMediaByVersion[`${clean.assetId}:${clean.currentVersionId}`] = clean;
            }
        }
        state.mediaCatalog.byAsset[clean.assetId] = clean;
        if (state.server) {
            if (!state.server.referencedMedia) state.server.referencedMedia = {};
            state.server.referencedMedia[clean.assetId] = clean;
        }
        return clean;
    }

    function collectReferencedSlotKeysFromListOrMap(scenesSource, targetSet) {
        if (!scenesSource) return;
        const list = Array.isArray(scenesSource) ? scenesSource : Object.values(scenesSource);
        list.forEach((cfg) => {
            if (!cfg) return;
            if (cfg.desktopImageAssetId) {
                targetSet.add(cfg.desktopImageAssetId);
                if (cfg.desktopImageVersionId) targetSet.add(`${cfg.desktopImageAssetId}:${cfg.desktopImageVersionId}`);
            }
            if (cfg.mobileImageAssetId) {
                targetSet.add(cfg.mobileImageAssetId);
                if (cfg.mobileImageVersionId) targetSet.add(`${cfg.mobileImageAssetId}:${cfg.mobileImageVersionId}`);
            }
            if (cfg.desktopVideoAssetId) {
                targetSet.add(cfg.desktopVideoAssetId);
                if (cfg.desktopVideoVersionId) targetSet.add(`${cfg.desktopVideoAssetId}:${cfg.desktopVideoVersionId}`);
            }
            if (cfg.mobileVideoAssetId) {
                targetSet.add(cfg.mobileVideoAssetId);
                if (cfg.mobileVideoVersionId) targetSet.add(`${cfg.mobileVideoAssetId}:${cfg.mobileVideoVersionId}`);
            }
        });
    }

    function hydrateMediaCatalog(serverData, clearExisting) {
        if (clearExisting) {
            state.mediaCatalog = { byVersion: {}, byAsset: {} };
        }
        // Index exact (assetId:versionId) records FIRST so two versions of the same asset never overwrite each other
        const serverByVersion = serverData?.referencedMediaByVersion || {};
        Object.entries(serverByVersion).forEach(([compositeKey, entry]) => {
            const clean = sanitizeMediaRecord(entry);
            if (!clean) return;
            const exactKey = clean.currentVersionId ? `${clean.assetId}:${clean.currentVersionId}` : compositeKey;
            state.mediaCatalog.byVersion[exactKey] = clean;
            if (!state.mediaCatalog.byAsset[clean.assetId]) {
                state.mediaCatalog.byAsset[clean.assetId] = clean;
            }
        });
        const serverMedia = serverData?.referencedMedia || {};
        Object.values(serverMedia).forEach((entry) => {
            const clean = sanitizeMediaRecord(entry);
            if (!clean) return;
            if (clean.currentVersionId) {
                const k = `${clean.assetId}:${clean.currentVersionId}`;
                if (!state.mediaCatalog.byVersion[k]) {
                    state.mediaCatalog.byVersion[k] = clean;
                }
            }
            state.mediaCatalog.byAsset[clean.assetId] = clean;
        });

        if (!clearExisting) {
            const keepKeys = new Set();
            collectReferencedSlotKeysFromListOrMap(state.workingScenes, keepKeys);
            collectReferencedSlotKeysFromListOrMap(serverData?.draftPayload?.orderedScenes || serverData?.draftPayload?.scenes, keepKeys);
            collectReferencedSlotKeysFromListOrMap(serverData?.publishedPayload?.orderedScenes || serverData?.publishedPayload?.scenes, keepKeys);

            Object.keys(state.mediaCatalog.byVersion).forEach((k) => {
                if (!keepKeys.has(k)) delete state.mediaCatalog.byVersion[k];
            });
            Object.keys(state.mediaCatalog.byAsset).forEach((k) => {
                if (!keepKeys.has(k)) delete state.mediaCatalog.byAsset[k];
            });
        }

        if (serverData) {
            const hydratedByVer = Object.assign({}, serverByVersion);
            Object.keys(state.mediaCatalog.byVersion).forEach((k) => {
                if (!hydratedByVer[k]) hydratedByVer[k] = state.mediaCatalog.byVersion[k];
            });
            serverData.referencedMediaByVersion = hydratedByVer;

            const hydratedMap = Object.assign({}, serverMedia);
            Object.keys(state.mediaCatalog.byAsset).forEach((id) => {
                if (!hydratedMap[id]) hydratedMap[id] = state.mediaCatalog.byAsset[id];
            });
            serverData.referencedMedia = hydratedMap;
        }
    }

    /**
     * Exact-version media lookup (CLOSE01 §11 hardening):
     * When versionId is explicitly pinned, NEVER substitute a different version's metadata or URL.
     */
    function resolveMediaRecord(assetId, versionId) {
        if (!assetId) return null;
        if (versionId) {
            const compositeKey = `${assetId}:${versionId}`;
            const exact = state.mediaCatalog.byVersion[compositeKey]
                || state.server?.referencedMediaByVersion?.[compositeKey]
                || null;
            if (exact && exact.currentVersionId === versionId) {
                return exact;
            }
            const fromServer = state.server?.referencedMedia?.[assetId] || null;
            if (fromServer && fromServer.currentVersionId === versionId) {
                return fromServer;
            }
            return null;
        }
        return state.mediaCatalog.byAsset[assetId] || state.server?.referencedMedia?.[assetId] || null;
    }

    function cancelEditorTextMotion() {
        if (!textMotion) return;
        const grp = document.getElementById('hpContentGroup');
        if (grp) textMotion.cancel(grp);
    }

    function stopEditorVideoPreview() {
        state.editorVideoPreviewActive = false;
        const vid = document.getElementById('hpStageVideo');
        if (vid) {
            try { if (typeof vid.pause === 'function') vid.pause(); } catch (_err) {}
            try { vid.removeAttribute('src'); } catch (_err) {}
            try { if (typeof vid.load === 'function') vid.load(); } catch (_err) {}
        }
    }

    function escapeHtml(str) {
        return String(str == null ? '' : str)
            .replace(/&/g, '&amp;').replace(/</g, '&lt;')
            .replace(/>/g, '&gt;').replace(/"/g, '&quot;');
    }

    function clampPct(v) {
        return Math.round(Math.max(0, Math.min(100, Number(v) || 0)));
    }

    function showToast(msg) {
        const region = document.getElementById('hpToastRegion');
        if (!region) return;
        const el = document.createElement('div');
        el.className = 'hp-toast';
        el.textContent = msg;
        region.appendChild(el);
        setTimeout(() => el.remove(), 3400);
    }

    function showBanner(type, message) {
        const host = document.getElementById('hpBannerHost');
        if (!host) return;
        if (!message) {
            host.innerHTML = '';
            return;
        }
        host.innerHTML = `<div class="hp-banner hp-banner--${type}"><span>${escapeHtml(message)}</span></div>`;
    }

    async function apiFetch(path, options) {
        const opts = Object.assign({ headers: {} }, options);
        opts.headers['Accept'] = 'application/json';
        if (opts.method && opts.method !== 'GET') {
            opts.headers['Content-Type'] = 'application/json';
            if (CSRF_TOKEN) opts.headers[CSRF_HEADER] = CSRF_TOKEN;
        }
        const res = await fetch(API_BASE + path, opts);
        const data = await res.json().catch(() => null);
        if (!res.ok) {
            const err = new Error(data?.message || ('Lỗi máy chủ (' + res.status + ')'));
            err.status = res.status;
            err.payload = data;
            throw err;
        }
        return data;
    }

    function clonePayloadState(payload) {
        const order = [];
        const map = {};
        if (payload && Array.isArray(payload.orderedScenes) && payload.orderedScenes.length) {
            payload.orderedScenes.forEach((raw) => {
                if (!raw) return;
                const k = raw.sceneIdKey || raw.sceneKey;
                if (!k) return;
                const cloned = JSON.parse(JSON.stringify(raw));
                cloned.sceneIdKey = k;
                if (cloned.enabled === undefined || cloned.enabled === null) cloned.enabled = true;
                order.push(k);
                map[k] = cloned;
            });
        } else {
            SCENE_META.forEach((m) => {
                const raw = payload?.scenes?.[m.key];
                const cloned = raw ? JSON.parse(JSON.stringify(raw)) : {};
                cloned.sceneIdKey = m.key;
                cloned.custom = false;
                cloned.enabled = true;
                order.push(m.key);
                map[m.key] = cloned;
            });
        }
        return { order, map };
    }

    function getSlotBackgroundGen(sceneKey, device) {
        return state.slotBackgroundGen[`${sceneKey}:${device}`] || 0;
    }

    function bumpSlotBackgroundGen(sceneKey, device) {
        if (!sceneKey) return 0;
        const dev = device === 'mobile' ? 'mobile' : 'desktop';
        const k = `${sceneKey}:${dev}`;
        state.slotBackgroundGen[k] = (state.slotBackgroundGen[k] || 0) + 1;
        return state.slotBackgroundGen[k];
    }

    function bumpAllSlotBackgroundGens() {
        state.draftEpoch = (state.draftEpoch || 0) + 1;
        state.slotBackgroundGen = {};
        state.posterBusyKeys = {};
        state.posterErrors = {};
    }

    function applyServerDraftToWorking(draftPayload) {
        const cloned = clonePayloadState(draftPayload);
        state.workingOrder = cloned.order;
        state.workingScenes = cloned.map;
        bumpAllSlotBackgroundGens();
    }

    function buildOrderedScenesPayload() {
        return state.workingOrder
            .filter((k) => Boolean(state.workingScenes && state.workingScenes[k]))
            .map((k) => {
                const copy = JSON.parse(JSON.stringify(state.workingScenes[k]));
                copy.sceneIdKey = k;
                return copy;
            });
    }

    function getActiveEditorViewportSpec() {
        const key = state.device === 'mobile' ? state.editorMobileViewport : state.editorDesktopViewport;
        return geom.LOGICAL_VIEWPORTS[key] || geom.LOGICAL_VIEWPORTS['desktop-16-10'];
    }

    async function loadState() {
        const reqSeq = ++state.stateRequestSeq;
        try {
            const data = await apiFetch('/state', { method: 'GET' });
            if (reqSeq !== state.stateRequestSeq) return;
            state.server = data;
            applyServerDraftToWorking(data.draftPayload);
            hydrateMediaCatalog(data, true);
            state.dirty = false;
            showBanner(null, null);
            renderOverview();
            if (state.activeSceneKey) {
                if (state.workingScenes[state.activeSceneKey]) renderEditor();
                else closeEditor();
            }
        } catch (err) {
            if (reqSeq !== state.stateRequestSeq) return;
            showBanner('error', err.message || 'Không thể tải cấu hình trang chủ.');
        }
    }

    function renderOverview() {
        if (!state.server) return;
        const pubBadge = document.getElementById('hpPublishedBadge');
        const draftBadge = document.getElementById('hpDraftBadge');
        const btnSave = document.getElementById('btnSaveDraft');
        const listHost = document.getElementById('hpSceneListHost');
        const countBadge = document.getElementById('hpSceneCountBadge');
        const btnAddScene = document.getElementById('btnOpenAddScene');

        if (pubBadge) {
            pubBadge.textContent = state.server.hasPublishedRevision
                ? `Đang xuất bản · Phiên bản #${state.server.publishedRevisionNumber}`
                : 'Đang dùng cấu hình mặc định';
        }
        if (draftBadge) {
            draftBadge.hidden = !state.dirty && !state.server.hasDraftChanges;
            draftBadge.textContent = state.dirty ? 'Có thay đổi chưa lưu' : 'Bản nháp đã lưu';
        }
        if (btnSave) btnSave.disabled = !state.dirty;

        const maxCustom = getMaxCustomScenes();
        const customCount = getCustomSceneCount();
        const totalCount = state.workingOrder.length;
        const maxTotal = 6 + maxCustom;
        if (countBadge) {
            countBadge.textContent = `${totalCount}/${maxTotal} phân cảnh (${customCount}/${maxCustom} tùy chỉnh)`;
        }
        if (btnAddScene) {
            btnAddScene.disabled = customCount >= maxCustom;
            btnAddScene.title = customCount >= maxCustom
                ? `Đã đạt giới hạn tối đa ${maxCustom} phân cảnh tùy chỉnh.`
                : 'Thêm phân cảnh tùy chỉnh mới';
        }

        const blockersByScene = {};
        (state.server.publishValidation?.blockers || []).forEach((b) => {
            const k = b.sceneKey || 'GLOBAL';
            blockersByScene[k] = (blockersByScene[k] || 0) + 1;
        });

        listHost.innerHTML = state.workingOrder.map((sceneKey, idx) => {
            const cfg = state.workingScenes[sceneKey] || {};
            const meta = getSceneMeta(sceneKey, cfg);
            const isHidden = meta.isCustom && cfg.enabled === false;
            const deskMedia = resolveMediaRecord(cfg.desktopImageAssetId, cfg.desktopImageVersionId);
            const mobMedia = resolveMediaRecord(cfg.mobileImageAssetId, cfg.mobileImageVersionId);
            const deskThumb = deskMedia?.thumbnailUrl || deskMedia?.publicDeliveryUrl || null;
            const mobThumb = mobMedia?.thumbnailUrl || mobMedia?.publicDeliveryUrl || null;
            const blockerCount = blockersByScene[sceneKey] || 0;
            const statusPill = isHidden
                ? `<span class="hp-pill hp-pill--muted">Đang ẩn</span>`
                : (blockerCount > 0
                    ? `<span class="hp-pill hp-pill--danger">${blockerCount} cần hoàn thiện</span>`
                    : `<span class="hp-pill hp-pill--live">Sẵn sàng</span>`);

            const canMoveUp = meta.isCustom && idx > 1;
            const canMoveDown = meta.isCustom && idx < state.workingOrder.length - 2;
            const customBadge = meta.isCustom ? '<span class="hp-pill hp-pill--custom">Tùy chỉnh</span>' : '';
            const customActionsHtml = meta.isCustom ? `
                <button type="button" class="hp-icon-btn hp-icon-btn--xs" data-move-scene="${escapeHtml(sceneKey)}" data-move-dir="-1" ${canMoveUp ? '' : 'disabled'} title="Di chuyển lên" aria-label="Di chuyển phân cảnh lên">↑</button>
                <button type="button" class="hp-icon-btn hp-icon-btn--xs" data-move-scene="${escapeHtml(sceneKey)}" data-move-dir="1" ${canMoveDown ? '' : 'disabled'} title="Di chuyển xuống" aria-label="Di chuyển phân cảnh xuống">↓</button>
                <button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-toggle-scene="${escapeHtml(sceneKey)}">${isHidden ? 'Hiện' : 'Ẩn'}</button>
                <button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-duplicate-scene="${escapeHtml(sceneKey)}" ${customCount >= maxCustom ? 'disabled' : ''}>Nhân bản</button>
                <button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-delete-scene="${escapeHtml(sceneKey)}">Xóa</button>
            ` : '';

            return `
                <div class="hp-scene-row ${isHidden ? 'is-hidden-scene' : ''}"
                     data-scene-row="${escapeHtml(sceneKey)}"
                     data-scene-index="${idx}"
                     ${meta.isCustom ? 'draggable="true"' : ''}>
                    <div class="hp-drag-handle ${meta.isCustom ? 'is-movable' : ''}" title="${meta.isCustom ? 'Kéo để sắp xếp phân cảnh tùy chỉnh' : 'Phân cảnh cốt lõi cố định thứ tự'}" aria-hidden="true">${meta.isCustom ? '⋮⋮' : '•'}</div>
                    <div class="hp-scene-thumbs">
                        <div class="hp-thumb">${deskThumb ? `<img src="${escapeHtml(deskThumb)}" alt="" style="object-position:${cfg.focalDesktopX}% ${cfg.focalDesktopY}%">` : 'Desktop'}</div>
                        <div class="hp-thumb hp-thumb--mobile">${mobThumb ? `<img src="${escapeHtml(mobThumb)}" alt="" style="object-position:${cfg.focalMobileX}% ${cfg.focalMobileY}%">` : 'M'}</div>
                    </div>
                    <div style="min-width:0">
                        <div class="hp-scene-title-row">
                            <span class="hp-scene-title">${escapeHtml(meta.name)}</span>
                            ${customBadge}
                        </div>
                        <div class="hp-scene-sub">${escapeHtml(cfg.heading || '')}${cfg.tagline ? ' · ' + escapeHtml(cfg.tagline) : ''}${meta.isCustom && cfg.navLabel ? ' · Điều hướng: ' + escapeHtml(cfg.navLabel) : ''}</div>
                    </div>
                    <div>${statusPill}</div>
                    <div class="hp-scene-actions">
                        ${customActionsHtml}
                        <button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" data-edit-scene="${escapeHtml(sceneKey)}">Chỉnh sửa</button>
                    </div>
                </div>
            `;
        }).join('');
    }

    function openAddSceneModal() {
        if (getCustomSceneCount() >= getMaxCustomScenes()) {
            showToast(`Đã đạt giới hạn tối đa ${getMaxCustomScenes()} phân cảnh tùy chỉnh.`);
            return;
        }
        const destOptions = getAllowedDestinations().map((d) =>
            `<option value="${escapeHtml(d.value)}">${escapeHtml(d.label)}</option>`
        ).join('');
        const body = document.getElementById('hpAddSceneBody');
        body.innerHTML = `
            <div class="hp-form-stack">
                <label class="hp-field">
                    <span class="hp-field-head"><span>Tên phân cảnh (quản trị) *</span></span>
                    <input type="text" class="hp-input" id="hpNewSceneAdminName" maxlength="60" placeholder="Ví dụ: Truyện tranh">
                </label>
                <label class="hp-field">
                    <span class="hp-field-head"><span>Nhãn thanh điều hướng *</span></span>
                    <input type="text" class="hp-input" id="hpNewSceneNavLabel" maxlength="24" placeholder="Ví dụ: Truyện tranh">
                </label>
                <label class="hp-field">
                    <span class="hp-field-head"><span>Tiêu đề hiển thị *</span></span>
                    <input type="text" class="hp-input" id="hpNewSceneHeading" maxlength="80" placeholder="Ví dụ: Truyện tranh Kiếm Lai">
                </label>
                <label class="hp-field">
                    <span class="hp-field-head"><span>Mô tả ngắn *</span></span>
                    <textarea class="hp-textarea" id="hpNewSceneDescription" rows="3" maxlength="260" placeholder="Giới thiệu ngắn gọn về chuyên mục mới…"></textarea>
                </label>
                <label class="hp-field">
                    <span class="hp-field-head"><span>Phụ đề (tùy chọn)</span></span>
                    <input type="text" class="hp-input" id="hpNewSceneSubtitle" maxlength="60" placeholder="Ví dụ: Sắp ra mắt">
                </label>
                <label class="hp-field">
                    <span class="hp-field-head"><span>Nhãn nút CTA (tùy chọn)</span></span>
                    <input type="text" class="hp-input" id="hpNewSceneCtaLabel" maxlength="32" placeholder="Ví dụ: Khám phá ngay">
                </label>
                <label class="hp-field">
                    <span class="hp-field-head"><span>Đích liên kết nội bộ</span></span>
                    <select class="hp-select" id="hpNewSceneCtaDest">${destOptions}</select>
                </label>
                <div class="hp-muted">Phân cảnh mới sẽ được chèn ngay trước Chân trang và có thể kéo thả sắp xếp giữa các phân cảnh cốt lõi.</div>
            </div>
        `;
        document.getElementById('hpAddSceneModal').hidden = false;
    }

    function createCustomSceneFromModal() {
        if (getCustomSceneCount() >= getMaxCustomScenes()) {
            showToast(`Đã đạt giới hạn tối đa ${getMaxCustomScenes()} phân cảnh tùy chỉnh.`);
            return;
        }
        const adminName = (document.getElementById('hpNewSceneAdminName')?.value || '').trim();
        const navLabel = (document.getElementById('hpNewSceneNavLabel')?.value || '').trim() || adminName.slice(0, 24);
        const heading = (document.getElementById('hpNewSceneHeading')?.value || '').trim() || adminName;
        const description = (document.getElementById('hpNewSceneDescription')?.value || '').trim();
        const subtitle = (document.getElementById('hpNewSceneSubtitle')?.value || '').trim() || null;
        const ctaLabel = (document.getElementById('hpNewSceneCtaLabel')?.value || '').trim() || null;
        const ctaDestination = (document.getElementById('hpNewSceneCtaDest')?.value || '').trim() || null;

        if (!adminName) {
            showToast('Vui lòng nhập tên phân cảnh.');
            return;
        }
        if (!heading) {
            showToast('Vui lòng nhập tiêu đề hiển thị.');
            return;
        }
        if (!description) {
            showToast('Vui lòng nhập mô tả ngắn cho phân cảnh.');
            return;
        }

        const newKey = generateCustomSceneKey();
        const newCfg = {
            sceneIdKey: newKey,
            custom: true,
            enabled: true,
            adminName,
            navLabel,
            ctaDestination,
            desktopImageAssetId: null,
            desktopImageVersionId: null,
            mobileImageAssetId: null,
            mobileImageVersionId: null,
            desktopVideoEnabled: false,
            desktopVideoAssetId: null,
            desktopVideoVersionId: null,
            mobileVideoEnabled: false,
            mobileVideoAssetId: null,
            mobileVideoVersionId: null,
            focalDesktopX: 50,
            focalDesktopY: 50,
            focalMobileX: 50,
            focalMobileY: 45,
            contentDesktopX: 24,
            contentDesktopY: 52,
            contentMobileX: 50,
            contentMobileY: 66,
            heading,
            subtitle,
            tagline: null,
            description,
            ctaLabel,
            copyrightLine: null,
            altText: `Khung cảnh ${heading} Kiếm Lai Universe.`,
            typographyDesktop: null,
            typographyMobile: null,
            scrimDesktop: null,
            scrimMobile: null,
            textBackdropDesktop: null,
            textBackdropMobile: null,
            motionDesktop: { preset: 'FADE_UP', durationMs: 1000, delayMs: 0, distancePx: 32, easing: 'EASE_OUT', replayMode: 'EVERY_ENTRY' },
            motionMobile: { preset: 'FADE_UP', durationMs: 1000, delayMs: 0, distancePx: 32, easing: 'EASE_OUT', replayMode: 'EVERY_ENTRY' }
        };

        state.workingScenes[newKey] = newCfg;
        const footerIdx = state.workingOrder.indexOf('FOOTER');
        const insertIdx = footerIdx > 0 ? footerIdx : state.workingOrder.length;
        state.workingOrder.splice(insertIdx, 0, newKey);
        document.getElementById('hpAddSceneModal').hidden = true;
        markDirty();
        openEditor(newKey);
        showToast(`Đã thêm phân cảnh "${adminName}". Hãy chọn ảnh nền và lưu nháp.`);
    }

    function duplicateCustomScene(sourceKey) {
        if (!isCustomSceneKey(sourceKey)) return;
        if (getCustomSceneCount() >= getMaxCustomScenes()) {
            showToast(`Đã đạt giới hạn tối đa ${getMaxCustomScenes()} phân cảnh tùy chỉnh.`);
            return;
        }
        const sourceCfg = state.workingScenes[sourceKey];
        if (!sourceCfg) return;
        const newKey = generateCustomSceneKey();
        const copy = JSON.parse(JSON.stringify(sourceCfg));
        copy.sceneIdKey = newKey;
        const baseName = String(sourceCfg.adminName || sourceCfg.heading || 'Phân cảnh').trim();
        const suffix = ' (Bản sao)';
        copy.adminName = (baseName.length + suffix.length > 60)
            ? baseName.slice(0, 60 - suffix.length).trim() + suffix
            : baseName + suffix;
        state.workingScenes[newKey] = copy;
        const srcIdx = state.workingOrder.indexOf(sourceKey);
        const footerIdx = state.workingOrder.indexOf('FOOTER');
        const insertIdx = srcIdx >= 1 ? Math.min(srcIdx + 1, footerIdx > 0 ? footerIdx : state.workingOrder.length) : footerIdx;
        state.workingOrder.splice(insertIdx, 0, newKey);
        markDirty();
        showToast(`Đã nhân bản phân cảnh "${copy.adminName}".`);
    }

    function toggleCustomSceneEnabled(sceneKey) {
        if (!isCustomSceneKey(sceneKey)) return;
        const cfg = state.workingScenes[sceneKey];
        if (!cfg) return;
        cfg.enabled = cfg.enabled === false;
        markDirty();
        showToast(cfg.enabled ? `Đã hiện phân cảnh "${cfg.adminName || sceneKey}".` : `Đã ẩn phân cảnh "${cfg.adminName || sceneKey}".`);
    }

    function moveCustomSceneToIndex(sceneKey, targetIndex) {
        if (!isCustomSceneKey(sceneKey)) return;
        const currentIdx = state.workingOrder.indexOf(sceneKey);
        if (currentIdx < 1 || currentIdx >= state.workingOrder.length - 1) return;
        const clampedTarget = Math.max(1, Math.min(state.workingOrder.length - 2, targetIndex));
        if (clampedTarget === currentIdx) return;
        state.workingOrder.splice(currentIdx, 1);
        state.workingOrder.splice(clampedTarget, 0, sceneKey);
        markDirty();
    }

    function openDeleteSceneModal(sceneKey) {
        if (!isCustomSceneKey(sceneKey)) return;
        const cfg = state.workingScenes[sceneKey];
        if (!cfg) return;
        state.pendingDeleteSceneKey = sceneKey;
        const body = document.getElementById('hpDeleteSceneBody');
        body.innerHTML = `<p style="margin:0;font-size:13.5px;line-height:1.5;">Bạn có chắc muốn xóa phân cảnh tùy chỉnh <strong>${escapeHtml(cfg.adminName || cfg.heading || sceneKey)}</strong> khỏi bản nháp? Các tệp ảnh/video đã tải lên vẫn được giữ nguyên trong Thư viện Media.</p>`;
        document.getElementById('hpDeleteSceneModal').hidden = false;
    }

    function confirmDeleteCustomScene() {
        const key = state.pendingDeleteSceneKey;
        state.pendingDeleteSceneKey = null;
        document.getElementById('hpDeleteSceneModal').hidden = true;
        if (!isCustomSceneKey(key)) return;
        const cfg = state.workingScenes[key];
        const idx = state.workingOrder.indexOf(key);
        if (idx >= 0) state.workingOrder.splice(idx, 1);
        delete state.workingScenes[key];
        bumpSlotBackgroundGen(key, 'desktop');
        bumpSlotBackgroundGen(key, 'mobile');
        delete state.posterErrors[`${key}:desktop`];
        delete state.posterErrors[`${key}:mobile`];
        delete state.posterBusyKeys[`${key}:desktop`];
        delete state.posterBusyKeys[`${key}:mobile`];
        if (state.activeSceneKey === key) closeEditor();
        markDirty();
        showToast(`Đã xóa phân cảnh "${cfg?.adminName || key}".`);
    }

    function openEditor(sceneKey) {
        stopEditorVideoPreview();
        cancelEditorTextMotion();
        state.activeSceneKey = sceneKey;
        state.device = 'desktop';
        state.mode = 'image';
        state.editorTab = 'background';
        state.openDisclosures = { focal: false };
        const meta = getSceneMeta(sceneKey);
        document.getElementById('hpEditorTitle').textContent = `Chỉnh sửa · ${meta.name}`;
        document.getElementById('hpEditorBackdrop').hidden = false;
        document.getElementById('hpEditorDrawer').hidden = false;
        renderEditor();
    }

    function closeEditor() {
        stopEditorVideoPreview();
        cancelEditorTextMotion();
        state.activeSceneKey = null;
        document.getElementById('hpEditorBackdrop').hidden = true;
        document.getElementById('hpEditorDrawer').hidden = true;
    }

    function buildMotionEditorHtml(meta, cfg, isMobile) {
        if (!meta.supportsTextMotion) return '';
        const rawMotion = isMobile ? cfg.motionMobile : cfg.motionDesktop;
        const norm = textMotion
            ? textMotion.normalizeConfig(rawMotion, meta.isCustom)
            : Object.assign({ preset: meta.isCustom ? 'FADE_UP' : 'DEFAULT', durationMs: 1000, delayMs: 0, distancePx: 32, easing: 'EASE_OUT', replayMode: 'EVERY_ENTRY' }, rawMotion || {});
        const preset = rawMotion ? norm.preset : (meta.isCustom ? 'FADE_UP' : 'DEFAULT');
        const showParams = preset !== 'DEFAULT' && preset !== 'NONE';
        const showDistance = showParams && (!textMotion || textMotion.presetUsesDistance(preset));
        const presets = textMotion ? textMotion.PRESETS : ['DEFAULT', 'NONE', 'FADE_IN', 'FADE_UP', 'FADE_DOWN', 'SLIDE_RIGHT', 'SLIDE_LEFT', 'ZOOM_IN', 'BLUR_REVEAL', 'STAGGER_REVEAL'];
        const presetLabels = textMotion ? textMotion.PRESET_LABELS_VI : {};
        const easingLabels = textMotion ? textMotion.EASING_LABELS_VI : { EASE_OUT: 'Ease Out', EASE_IN_OUT: 'Ease In-Out', CINEMATIC: 'Cinematic', LINEAR: 'Linear' };
        const replayLabels = textMotion ? textMotion.REPLAY_LABELS_VI : { EVERY_ENTRY: 'Mỗi lần vào phân cảnh', ONCE_PER_PAGE: 'Một lần mỗi lần tải trang' };

        return `
            <section class="hp-insp-section" id="hpMotionSection" aria-label="Chuyển động chữ">
                <div class="hp-insp-section-head">
                    <h3 class="hp-insp-section-title">Chuyển động chữ</h3>
                    <button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-reset-motion="true">Đặt lại</button>
                </div>
                <div class="hp-field">
                    <span class="hp-field-head"><span>Hiệu ứng (${isMobile ? 'Mobile' : 'Desktop'})</span></span>
                    <select class="hp-select" id="hpMotionPreset">
                        ${presets.map((p) => `<option value="${p}" ${preset === p ? 'selected' : ''}>${escapeHtml(presetLabels[p] || p)}</option>`).join('')}
                    </select>
                </div>
                ${showParams ? `
                    <label class="hp-field">
                        <span class="hp-field-head"><span>Thời lượng</span><span id="hpMotionDurationVal">${norm.durationMs} ms</span></span>
                        <input type="range" min="200" max="2000" step="50" value="${norm.durationMs}" id="hpMotionDuration">
                    </label>
                    <label class="hp-field">
                        <span class="hp-field-head"><span>Độ trễ</span><span id="hpMotionDelayVal">${norm.delayMs} ms</span></span>
                        <input type="range" min="0" max="800" step="25" value="${norm.delayMs}" id="hpMotionDelay">
                    </label>
                    ${showDistance ? `
                        <label class="hp-field">
                            <span class="hp-field-head"><span>Khoảng cách</span><span id="hpMotionDistanceVal">${norm.distancePx} px</span></span>
                            <input type="range" min="0" max="80" step="4" value="${norm.distancePx}" id="hpMotionDistance">
                        </label>
                    ` : ''}
                    <div class="hp-field">
                        <span class="hp-field-head"><span>Nhịp độ</span></span>
                        <select class="hp-select" id="hpMotionEasing">
                            ${Object.keys(easingLabels).map((e) => `<option value="${e}" ${norm.easing === e ? 'selected' : ''}>${escapeHtml(easingLabels[e])}</option>`).join('')}
                        </select>
                    </div>
                    <div class="hp-field">
                        <span class="hp-field-head"><span>Phát lại</span></span>
                        <select class="hp-select" id="hpMotionReplay">
                            ${Object.keys(replayLabels).map((r) => `<option value="${r}" ${norm.replayMode === r ? 'selected' : ''}>${escapeHtml(replayLabels[r])}</option>`).join('')}
                        </select>
                    </div>
                ` : `
                    <div class="hp-muted">${preset === 'NONE'
                        ? 'Chữ hiển thị ngay lập tức, không chạy hiệu ứng xuất hiện.'
                        : (meta.isCustom ? 'Dùng hiệu ứng xuất hiện điện ảnh mặc định cho phân cảnh tùy chỉnh.' : 'Giữ nguyên nhịp chuyển động gốc của Kiếm Lai (HOME04).')}</div>
                `}
                <div class="hp-motion-actions">
                    <button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" id="btnPreviewTextMotion" ${preset === 'NONE' ? 'disabled' : ''}>Xem thử chuyển động</button>
                </div>
            </section>
        `;
    }

    function syncEditorHeaderControls(isMobile) {
        const host = document.getElementById('hpEditorHeaderControls');
        if (!host) return;
        const theme = state.editorTheme === 'dark' ? 'dark' : 'light';
        host.innerHTML = `
            <div class="hp-segmented" role="group" aria-label="Thiết bị chỉnh sửa">
                <button type="button" class="${!isMobile ? 'is-active' : ''}" data-ed-device="desktop">Desktop</button>
                <button type="button" class="${isMobile ? 'is-active' : ''}" data-ed-device="mobile">Mobile</button>
            </div>
            <div class="hp-segmented" role="group" aria-label="Chế độ xem sáng hoặc tối">
                <button type="button" class="${theme === 'light' ? 'is-active' : ''}" data-ed-theme="light">Sáng</button>
                <button type="button" class="${theme === 'dark' ? 'is-active' : ''}" data-ed-theme="dark">Tối</button>
            </div>
        `;
    }

    function renderEditor() {
        const key = state.activeSceneKey;
        if (!key || !state.workingScenes || !state.workingScenes[key]) return;
        const existingFocal = document.getElementById('hpFocalDisclosure');
        if (existingFocal) state.openDisclosures.focal = Boolean(existingFocal.open);
        const existingScroll = document.querySelector('#hpEditorBody .hp-inspector-scroll');
        const prevInspectorScrollTop = existingScroll ? existingScroll.scrollTop : 0;

        const cfg = state.workingScenes[key];
        const meta = getSceneMeta(key, cfg);
        const titleEl = document.getElementById('hpEditorTitle');
        if (titleEl) titleEl.textContent = `Chỉnh sửa · ${meta.name}`;

        if (!meta.supportsContentPos && state.editorTab === 'text') {
            state.editorTab = 'background';
        }
        const activeTab = state.editorTab || 'background';
        const isMobile = state.device === 'mobile';
        const deviceLabel = isMobile ? 'Mobile' : 'Desktop';
        const activeTheme = state.editorTheme === 'dark' ? 'dark' : 'light';
        const isContent = meta.supportsContentPos && state.mode === 'content';

        syncEditorHeaderControls(isMobile);

        const imgSlot = isMobile ? 'MOBILE_IMAGE' : 'DESKTOP_IMAGE';
        const imgId = isMobile ? cfg.mobileImageAssetId : cfg.desktopImageAssetId;
        const imgVerId = isMobile ? cfg.mobileImageVersionId : cfg.desktopImageVersionId;
        const imgMedia = resolveMediaRecord(imgId, imgVerId);
        const imgStageUrl = imgMedia?.publicDeliveryUrl || imgMedia?.thumbnailUrl || null;
        const imgMissingPinnedVersion = Boolean(imgId && imgVerId && !imgMedia);
        const posterProv = isMobile ? cfg.mobilePosterProvenance : cfg.desktopPosterProvenance;

        const supportsVideo = isMobile ? meta.supportsMobileVideo : meta.supportsDesktopVideo;
        const videoSlot = isMobile ? 'MOBILE_VIDEO' : 'DESKTOP_VIDEO';
        const videoEnabled = supportsVideo && Boolean(isMobile ? cfg.mobileVideoEnabled : cfg.desktopVideoEnabled);
        const videoId = supportsVideo ? (isMobile ? cfg.mobileVideoAssetId : cfg.desktopVideoAssetId) : null;
        const videoVerId = supportsVideo ? (isMobile ? cfg.mobileVideoVersionId : cfg.desktopVideoVersionId) : null;
        const videoMedia = resolveMediaRecord(videoId, videoVerId);
        const videoMissingPinnedVersion = Boolean(videoEnabled && videoId && videoVerId && !videoMedia);
        const canPreviewVideoMotion = supportsVideo && videoEnabled && Boolean(videoMedia && videoMedia.publicDeliveryUrl);
        if (!canPreviewVideoMotion) state.editorVideoPreviewActive = false;
        const slotStateKey = `${key}:${state.device}`;
        const posterError = state.posterErrors[slotStateKey] || null;
        const posterBusy = Boolean(state.posterBusyKeys[slotStateKey]);
        const scrimCfg = isMobile ? cfg.scrimMobile : cfg.scrimDesktop;
        const effectiveScrim = scrimCfg || DEFAULT_SCRIM_CONFIG;
        const stageScrimCss = resolveEffectiveEditorScrimCss(key, isMobile, scrimCfg, activeTheme);
        const tbCfg = isMobile ? cfg.textBackdropMobile : cfg.textBackdropDesktop;
        const tbMode = tbCfg == null ? 'default' : (tbCfg.enabled === false ? 'off' : 'custom');
        const effectiveTb = (tbMode === 'custom' && tbCfg) ? tbCfg : getRecommendedTextBackdropForScene(key, isMobile, activeTheme);
        const tbStatusText = tbMode === 'default' ? 'Mặc định' : (tbMode === 'off' ? 'Không nền' : escapeHtml(String(effectiveTb.color || '#0C1018').toUpperCase()));
        const palette = resolveEditorVisualPalette(key, isMobile, activeTheme);
        const scrimStatusText = scrimCfg
            ? (scrimCfg.enabled === false ? 'Tắt' : escapeHtml(scrimCfg.color))
            : 'Mặc định';

        const isVideoActive = Boolean(videoEnabled && videoId);
        const hasAnyBackground = Boolean(imgId || isVideoActive);
        const bgTypeLabel = isVideoActive ? 'Video chuyển động' : (imgId ? 'Ảnh tĩnh' : 'Chưa có nền');
        const bgTypePillClass = isVideoActive ? 'hp-pill--custom' : (imgId ? 'hp-pill--live' : 'hp-pill--neutral');
        const primaryName = isVideoActive
            ? (videoMedia
                ? `${videoMedia.originalFilename || videoId.slice(0, 8)}${videoVerId ? ' · v' + (videoMedia.currentVersionNumber || 1) : ''}`
                : (videoMissingPinnedVersion
                    ? `Không tìm thấy phiên bản video đã ghim (${videoVerId.slice(0, 8)})`
                    : `Video đã chọn (${videoId.slice(0, 8)})`))
            : (imgId
                ? (imgMedia
                    ? `${imgMedia.originalFilename || imgId.slice(0, 8)}${imgVerId ? ' · v' + (imgMedia.currentVersionNumber || 1) : ''}`
                    : (imgMissingPinnedVersion
                        ? `Không tìm thấy dữ liệu phiên bản ảnh đã ghim (${imgVerId.slice(0, 8)})`
                        : `Đã chọn ảnh (${imgId.slice(0, 8)})`))
                : `Chưa chọn nền ${deviceLabel}`);
        const posterVersionSuffix = imgVerId ? ' · v' + (imgMedia?.currentVersionNumber || 1) : '';
        const posterOriginLabel = posterProv && posterProv.source === 'EXPLICIT_VIDEO_FRAME' && typeof posterProv.timestampMs === 'number'
            ? `khung hình tại ${(posterProv.timestampMs / 1000).toFixed(1)}s`
            : (posterProv && posterProv.source === 'AUTO_VIDEO_FRAME'
                ? 'tự động từ video'
                : 'ảnh thủ công');
        const posterSummaryText = isVideoActive
            ? (imgId && imgMedia
                ? `Ảnh chờ: ${imgMedia.originalFilename || imgId.slice(0, 8)}${posterVersionSuffix} (${posterOriginLabel})`
                : 'Chưa có ảnh chờ (poster) — cần tạo poster hoặc chọn ảnh chờ để xuất bản')
            : '';
        const posterTsDefaultSec = posterProv && typeof posterProv.timestampMs === 'number'
            ? (posterProv.timestampMs / 1000).toFixed(1)
            : '1.0';
        const bgThumbHtml = imgStageUrl
            ? `<img src="${escapeHtml(imgStageUrl)}" alt="">`
            : (isVideoActive ? '<span>MP4</span>' : '<span>Trống</span>');
        const hasRevoked = (imgMedia && imgMedia.rightsStatus === 'REVOKED')
            || (isVideoActive && videoMedia && videoMedia.rightsStatus === 'REVOKED');
        const fx = isMobile ? cfg.focalMobileX : cfg.focalDesktopX;
        const fy = isMobile ? cfg.focalMobileY : cfg.focalDesktopY;
        const typo = (isMobile ? cfg.typographyMobile : cfg.typographyDesktop) || {};
        const hMax = isMobile ? 125 : 150;
        const sMax = isMobile ? 120 : 140;
        const vpSpec = getActiveEditorViewportSpec();

        const ratioButtonsHtml = isMobile
            ? `
                <div class="hp-segmented hp-segmented--dark" role="group" aria-label="Khung tỷ lệ Mobile">
                    <button type="button" class="${state.editorMobileViewport === 'mobile-390' ? 'is-active' : ''}" data-ed-vp="mobile-390">390×844</button>
                    <button type="button" class="${state.editorMobileViewport === 'mobile-375' ? 'is-active' : ''}" data-ed-vp="mobile-375">375×667</button>
                </div>
            `
            : `
                <div class="hp-segmented hp-segmented--dark" role="group" aria-label="Khung tỷ lệ Desktop">
                    <button type="button" class="${state.editorDesktopViewport === 'desktop-16-10' ? 'is-active' : ''}" data-ed-vp="desktop-16-10">1280×800</button>
                    <button type="button" class="${state.editorDesktopViewport === 'desktop-16-9' ? 'is-active' : ''}" data-ed-vp="desktop-16-9">1280×720</button>
                </div>
            `;

        const fallbackHeaderSwitchers = document.getElementById('hpEditorHeaderControls') ? '' : `
            <div class="hp-segmented hp-segmented--dark">
                <button type="button" class="${!isMobile ? 'is-active' : ''}" data-ed-device="desktop">Desktop</button>
                <button type="button" class="${isMobile ? 'is-active' : ''}" data-ed-device="mobile">Mobile</button>
            </div>
            <div class="hp-segmented hp-segmented--dark">
                <button type="button" class="${activeTheme === 'light' ? 'is-active' : ''}" data-ed-theme="light">Sáng</button>
                <button type="button" class="${activeTheme === 'dark' ? 'is-active' : ''}" data-ed-theme="dark">Tối</button>
            </div>
        `;

        const scrimControlsDisabled = effectiveScrim.enabled === false;
        const backgroundTabHtml = `
            <section class="hp-insp-section" aria-label="Nền phân cảnh">
                <div class="hp-insp-section-head">
                    <h3 class="hp-insp-section-title">Nền phân cảnh (${deviceLabel})</h3>
                    <span class="hp-pill ${bgTypePillClass}">${bgTypeLabel}</span>
                </div>
                <div class="hp-bg-summary-row">
                    <div class="hp-bg-thumb">${bgThumbHtml}</div>
                    <div class="hp-bg-meta">
                        <div class="hp-bg-meta-top">
                            ${hasRevoked ? '<span class="hp-pill hp-pill--danger">Đã thu hồi</span>' : ''}
                            ${imgMissingPinnedVersion || videoMissingPinnedVersion ? '<span class="hp-pill hp-pill--danger">Phiên bản đã ghim không khả dụng</span>' : ''}
                            ${isVideoActive && (!imgId || !imgMedia) ? '<span class="hp-pill hp-pill--danger">Thiếu ảnh chờ</span>' : ''}
                        </div>
                        <div class="hp-bg-filename">${escapeHtml(primaryName)}</div>
                        ${posterSummaryText ? `<div class="hp-muted">${escapeHtml(posterSummaryText)}</div>` : ''}
                    </div>
                </div>
                <div class="hp-bg-actions">
                    <button type="button" class="hp-btn hp-btn--primary hp-btn--sm" data-open-bg-picker="primary" ${posterBusy ? 'disabled' : ''}>Thay nền</button>
                    ${hasAnyBackground ? `<button type="button" class="hp-btn hp-btn--ghost-danger hp-btn--sm" data-clear-bg="device" ${posterBusy ? 'disabled' : ''}>Gỡ nền</button>` : ''}
                </div>
                ${posterError ? `
                    <div class="hp-banner hp-banner--error" role="alert">
                        <div>${escapeHtml(posterError)}</div>
                        <div style="margin-top:8px;display:flex;gap:8px;flex-wrap:wrap;">
                            ${isVideoActive ? `<button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" id="btnRetryVideoPoster" ${posterBusy ? 'disabled' : ''}>${posterBusy ? 'Đang tạo lại poster…' : 'Thử tạo lại poster'}</button>` : ''}
                            <button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-open-bg-picker="poster-only" ${posterBusy ? 'disabled' : ''}>Chọn ảnh chờ thủ công</button>
                        </div>
                    </div>
                ` : ''}
                ${!supportsVideo ? `
                    <div class="hp-muted">${
                        meta.key === 'FOOTER'
                            ? 'Chân trang chỉ dùng ảnh tĩnh và không hỗ trợ video nền.'
                            : `Phân cảnh này không hỗ trợ video nền trên ${deviceLabel} (chỉ dùng ảnh tĩnh).`
                    }</div>
                ` : ''}
            </section>

            ${isVideoActive ? `
                <section class="hp-insp-section hp-insp-section--subtle" id="hpVideoPosterSection" aria-label="Ảnh chờ video">
                    <div class="hp-insp-section-head">
                        <h3 class="hp-insp-section-title">Ảnh chờ video (Poster)</h3>
                        <button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-clear-slot="${videoSlot}" ${posterBusy ? 'disabled' : ''}>Gỡ video</button>
                    </div>
                    <div class="hp-bg-adv-actions">
                        <button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" data-open-bg-picker="poster-only" ${posterBusy ? 'disabled' : ''}>Đổi ảnh tĩnh</button>
                    </div>
                    <div class="hp-poster-frame-row">
                        <label class="hp-field">
                            <span class="hp-field-head"><span>Chọn khung hình (giây)</span></span>
                            <input type="number" class="hp-input" id="hpPosterTimestampSec" min="0" max="15" step="0.5" value="${escapeHtml(posterTsDefaultSec)}" ${posterBusy ? 'disabled' : ''}>
                        </label>
                        <button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" id="btnApplyPosterFrame" ${posterBusy ? 'disabled' : ''}>${posterBusy ? 'Đang trích xuất…' : 'Chọn khung hình'}</button>
                    </div>
                </section>
            ` : ''}

            ${meta.supportsContentPos ? `
                <section class="hp-insp-section" id="hpScrimSection" aria-label="Lớp phủ nền">
                    <div class="hp-insp-section-head">
                        <h3 class="hp-insp-section-title">Lớp phủ (${deviceLabel})</h3>
                        <div style="display:flex;align-items:center;gap:6px;">
                            <span class="hp-pill hp-pill--neutral" id="hpScrimStatusBadge">${scrimStatusText}</span>
                            <button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-reset-scrim="true">Đặt lại</button>
                        </div>
                    </div>
                    <label style="display:inline-flex;align-items:center;gap:8px;font-size:12.5px;font-weight:600;cursor:pointer;">
                        <input type="checkbox" id="hpScrimEnabled" ${effectiveScrim.enabled !== false ? 'checked' : ''}>
                        <span>Bật lớp phủ nền (${deviceLabel})</span>
                    </label>
                    ${!scrimControlsDisabled ? `
                        <div class="hp-field">
                            <span class="hp-field-head"><span>Vị trí neo</span></span>
                            <div class="hp-segmented hp-segmented--grid-2x2" role="group" aria-label="Vị trí neo lớp phủ">
                                <button type="button" class="${effectiveScrim.anchor === 'TOP' ? 'is-active' : ''}" data-scrim-anchor="TOP">Cạnh trên</button>
                                <button type="button" class="${(effectiveScrim.anchor || 'BOTTOM') === 'BOTTOM' ? 'is-active' : ''}" data-scrim-anchor="BOTTOM">Cạnh dưới</button>
                                <button type="button" class="${effectiveScrim.anchor === 'LEFT' ? 'is-active' : ''}" data-scrim-anchor="LEFT">Cạnh trái</button>
                                <button type="button" class="${effectiveScrim.anchor === 'RIGHT' ? 'is-active' : ''}" data-scrim-anchor="RIGHT">Cạnh phải</button>
                            </div>
                        </div>
                        <div class="hp-field">
                            <span class="hp-field-head"><span>Màu lớp phủ</span></span>
                            <div class="hp-swatch-row">
                                ${SCRIM_SWATCHES.map((hex) => `<button type="button" class="hp-swatch ${(effectiveScrim.color || '').toUpperCase() === hex ? 'is-active' : ''}" data-scrim-color="${hex}" style="background:${hex}" aria-label="Màu phủ ${hex}"></button>`).join('')}
                                <input type="color" class="hp-color-input" id="hpScrimColor" value="${escapeHtml(effectiveScrim.color || '#0C1018')}" title="Chọn màu lớp phủ" aria-label="Chọn màu lớp phủ">
                                <input type="text" class="hp-input" id="hpScrimColorHex" value="${escapeHtml(effectiveScrim.color || '#0C1018')}" maxlength="7" style="width:88px;padding:4px 8px;font-size:12px;" aria-label="Mã màu hex lớp phủ">
                            </div>
                        </div>
                        <label class="hp-field">
                            <span class="hp-field-head"><span>Độ mờ</span><span id="hpScrimOpacityVal">${effectiveScrim.opacityPercent ?? 55}%</span></span>
                            <input type="range" min="0" max="100" value="${effectiveScrim.opacityPercent ?? 55}" id="hpScrimOpacity">
                        </label>
                        <label class="hp-field">
                            <span class="hp-field-head"><span id="hpScrimSpanLabel">${(effectiveScrim.anchor === 'LEFT' || effectiveScrim.anchor === 'RIGHT') ? 'Chiều rộng vùng phủ' : 'Chiều cao vùng phủ'}</span><span id="hpScrimHeightVal">${effectiveScrim.heightPercent ?? 38}%</span></span>
                            <input type="range" min="10" max="85" value="${effectiveScrim.heightPercent ?? 38}" id="hpScrimHeight">
                        </label>
                        <label class="hp-field">
                            <span class="hp-field-head"><span>Độ chuyển mềm</span><span id="hpScrimSoftnessVal">${effectiveScrim.softnessPercent ?? 70}%</span></span>
                            <input type="range" min="0" max="100" value="${effectiveScrim.softnessPercent ?? 70}" id="hpScrimSoftness">
                        </label>
                        <label class="hp-field">
                            <span class="hp-field-head"><span>Dịch chuyển khỏi mép</span><span id="hpScrimOffsetVal">${effectiveScrim.offsetPercent ?? 0}%</span></span>
                            <input type="range" min="0" max="30" value="${effectiveScrim.offsetPercent ?? 0}" id="hpScrimOffset">
                        </label>
                    ` : '<div class="hp-muted">Lớp phủ đang tắt trên thiết bị này. Bật lại hoặc chọn Mặc định để khôi phục.</div>'}
                </section>
            ` : ''}

            <details class="hp-disclosure" id="hpFocalDisclosure" ${state.openDisclosures.focal ? 'open' : ''}>
                <summary>Tọa độ khung hình (X/Y)</summary>
                <div class="hp-disclosure-body">
                    <label class="hp-field">
                        <span class="hp-field-head"><span>Ngang (X)</span><span id="hpFocalXVal">${fx}%</span></span>
                        <input type="range" min="0" max="100" value="${fx}" id="hpFocalX">
                    </label>
                    <label class="hp-field">
                        <span class="hp-field-head"><span>Dọc (Y)</span><span id="hpFocalYVal">${fy}%</span></span>
                        <input type="range" min="0" max="100" value="${fy}" id="hpFocalY">
                    </label>
                    <div><button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-reset-focal="true">Đặt lại khung hình</button></div>
                </div>
            </details>
        `;

        const textTabHtml = meta.supportsContentPos ? `
            <section class="hp-insp-section" aria-label="Vị trí khối chữ">
                <div class="hp-insp-section-head">
                    <h3 class="hp-insp-section-title">Vị trí khối chữ</h3>
                    <button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-reset-pos="true">Đặt lại</button>
                </div>
                <div class="hp-align-bar">
                    <div class="hp-align-group" role="toolbar" aria-label="Căn chỉnh nhanh">
                        <button type="button" class="hp-align-btn" data-qalign="left" title="Căn trái" aria-label="Căn trái">⇤</button>
                        <button type="button" class="hp-align-btn" data-qalign="center-x" title="Căn giữa ngang" aria-label="Căn giữa ngang">↔</button>
                        <button type="button" class="hp-align-btn" data-qalign="right" title="Căn phải" aria-label="Căn phải">⇥</button>
                        <button type="button" class="hp-align-btn" data-qalign="top" title="Căn trên" aria-label="Căn trên">⤒</button>
                        <button type="button" class="hp-align-btn" data-qalign="center-y" title="Căn giữa dọc" aria-label="Căn giữa dọc">↕</button>
                        <button type="button" class="hp-align-btn" data-qalign="bottom" title="Căn dưới" aria-label="Căn dưới">⤓</button>
                    </div>
                    <button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" id="btnToggleSnap">${state.snapEnabled ? 'Hít: Bật' : 'Hít: Tắt'}</button>
                </div>
            </section>

            <section class="hp-insp-section" id="hpTypoSection" aria-label="Kiểu chữ">
                <div class="hp-insp-section-head">
                    <h3 class="hp-insp-section-title">Kiểu chữ (${deviceLabel})</h3>
                    <button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-reset-typo="true">Đặt lại</button>
                </div>
                <div class="hp-field">
                    <span class="hp-field-head"><span>Phông chữ</span></span>
                    <select class="hp-select" id="hpTypoFont">
                        <option value="" ${!typo.fontFamily ? 'selected' : ''}>Mặc định</option>
                        <option value="SOURCE_SERIF_4" ${typo.fontFamily === 'SOURCE_SERIF_4' ? 'selected' : ''}>Source Serif 4</option>
                        <option value="BE_VIETNAM_PRO" ${typo.fontFamily === 'BE_VIETNAM_PRO' ? 'selected' : ''}>Be Vietnam Pro</option>
                    </select>
                </div>
                <label class="hp-field">
                    <span class="hp-field-head"><span>Tiêu đề</span><span id="hpHeadingScaleVal">${typo.headingScale || 100}%</span></span>
                    <input type="range" min="75" max="${hMax}" value="${typo.headingScale || 100}" id="hpTypoHeadingScale">
                </label>
                ${meta.isHero ? `
                    <label class="hp-field">
                        <span class="hp-field-head"><span>Dòng phụ / Tagline</span><span id="hpSupportScaleVal">${typo.subtitleScale || 100}%</span></span>
                        <input type="range" min="75" max="${sMax}" value="${typo.subtitleScale || 100}" id="hpTypoSupportScale">
                    </label>
                ` : `
                    <label class="hp-field">
                        <span class="hp-field-head"><span>Mô tả</span><span id="hpSupportScaleVal">${typo.descriptionScale || 100}%</span></span>
                        <input type="range" min="75" max="${sMax}" value="${typo.descriptionScale || 100}" id="hpTypoSupportScale">
                    </label>
                `}
                <div class="hp-field">
                    <span class="hp-field-head"><span>Độ đậm</span></span>
                    <select class="hp-select" id="hpTypoWeight">
                        <option value="" ${!typo.fontWeight ? 'selected' : ''}>Mặc định</option>
                        <option value="REGULAR" ${typo.fontWeight === 'REGULAR' ? 'selected' : ''}>Thường</option>
                        <option value="MEDIUM" ${typo.fontWeight === 'MEDIUM' ? 'selected' : ''}>Vừa</option>
                        <option value="BOLD" ${typo.fontWeight === 'BOLD' ? 'selected' : ''}>Đậm</option>
                    </select>
                </div>
                <div class="hp-field">
                    <span class="hp-field-head"><span>Màu chữ</span></span>
                    <div class="hp-swatch-row">
                        <button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" data-typo-color="">Mặc định</button>
                        ${SWATCHES.map((hex) => `<button type="button" class="hp-swatch ${typo.textColor === hex ? 'is-active' : ''}" data-typo-color="${hex}" style="background:${hex}" aria-label="Màu ${hex}"></button>`).join('')}
                        <input type="color" class="hp-color-input" id="hpTypoCustomColor" value="${escapeHtml(typo.textColor || palette.titleColor)}" title="Chọn màu tùy chỉnh" aria-label="Chọn màu chữ tùy chỉnh">
                    </div>
                </div>
                <div class="hp-field">
                    <span class="hp-field-head"><span>Căn lề chữ</span></span>
                    <div class="hp-segmented">
                        <button type="button" class="${!typo.textAlign ? 'is-active' : ''}" data-typo-align="">Mặc định</button>
                        <button type="button" class="${typo.textAlign === 'LEFT' ? 'is-active' : ''}" data-typo-align="LEFT">Trái</button>
                        <button type="button" class="${typo.textAlign === 'CENTER' ? 'is-active' : ''}" data-typo-align="CENTER">Giữa</button>
                        <button type="button" class="${typo.textAlign === 'RIGHT' ? 'is-active' : ''}" data-typo-align="RIGHT">Phải</button>
                    </div>
                </div>
            </section>

            <section class="hp-insp-section" id="hpTextBackdropSection" aria-label="Nền chữ">
                <div class="hp-insp-section-head">
                    <h3 class="hp-insp-section-title">Nền chữ (${deviceLabel})</h3>
                    <div style="display:flex;align-items:center;gap:6px;">
                        <span class="hp-pill hp-pill--neutral" id="hpTbStatusBadge">${tbStatusText}</span>
                        <button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-reset-tb="true">Đặt lại</button>
                    </div>
                </div>
                <div class="hp-segmented" role="group" aria-label="Chế độ nền chữ">
                    <button type="button" class="${tbMode === 'default' ? 'is-active' : ''}" data-tb-mode="default">Mặc định</button>
                    <button type="button" class="${tbMode === 'off' ? 'is-active' : ''}" data-tb-mode="off">Không nền</button>
                    <button type="button" class="${tbMode === 'custom' ? 'is-active' : ''}" data-tb-mode="custom">Tùy chỉnh</button>
                </div>
                ${tbMode === 'custom' ? `
                    <div class="hp-field">
                        <span class="hp-field-head"><span>Màu nền chữ</span></span>
                        <div class="hp-swatch-row">
                            ${TEXT_BACKDROP_SWATCHES.map((hex) => `<button type="button" class="hp-swatch ${(effectiveTb.color || '').toUpperCase() === hex ? 'is-active' : ''}" data-tb-color="${hex}" style="background:${hex}" aria-label="Màu nền chữ ${hex}"></button>`).join('')}
                            <input type="color" class="hp-color-input" id="hpTbColor" value="${escapeHtml(effectiveTb.color || '#0C1018')}" title="Chọn màu nền chữ" aria-label="Chọn màu nền chữ">
                            <input type="text" class="hp-input" id="hpTbColorHex" value="${escapeHtml(effectiveTb.color || '#0C1018')}" maxlength="7" style="width:88px;padding:4px 8px;font-size:12px;" aria-label="Mã màu hex nền chữ">
                        </div>
                    </div>
                    <label class="hp-field">
                        <span class="hp-field-head"><span>Độ mờ</span><span id="hpTbOpacityVal">${effectiveTb.opacityPercent ?? 68}%</span></span>
                        <input type="range" min="0" max="100" value="${effectiveTb.opacityPercent ?? 68}" id="hpTbOpacity">
                    </label>
                    <label class="hp-field">
                        <span class="hp-field-head"><span>Độ chuyển mềm</span><span id="hpTbSoftnessVal">${effectiveTb.softnessPercent ?? 90}%</span></span>
                        <input type="range" min="0" max="100" value="${effectiveTb.softnessPercent ?? 90}" id="hpTbSoftness">
                    </label>
                    <label class="hp-field">
                        <span class="hp-field-head"><span>Độ lan rộng</span><span id="hpTbExtentVal">${effectiveTb.extentPercent ?? 35}%</span></span>
                        <input type="range" min="0" max="60" value="${effectiveTb.extentPercent ?? 35}" id="hpTbExtent">
                    </label>
                ` : `<div class="hp-muted">${tbMode === 'off'
                    ? 'Tắt hoàn toàn nền cục bộ sau khối chữ; lớp phủ toàn cảnh (Scrim) và kiểu chữ vẫn giữ nguyên.'
                    : 'Tự động theo mặc định của phân cảnh và giao diện Sáng/Tối khi khối chữ dùng vị trí tùy chỉnh.'}</div>`}
            </section>

            ${buildMotionEditorHtml(meta, cfg, isMobile)}
        ` : '';

        const contentTabHtml = `
            <section class="hp-insp-section" id="hpCopySection" aria-label="Nội dung phân cảnh">
                <div class="hp-insp-section-head">
                    <h3 class="hp-insp-section-title">Nội dung hiển thị</h3>
                </div>
                ${buildCopyFieldsHtml(meta, cfg)}
            </section>
        `;

        const activeTabBodyHtml = activeTab === 'text'
            ? textTabHtml
            : (activeTab === 'content' ? contentTabHtml : backgroundTabHtml);

        const body = document.getElementById('hpEditorBody');
        body.innerHTML = `
            <div class="hp-studio-layout">
                <div class="hp-studio-canvas-pane">
                    <div class="hp-canvas-toolbar">
                        <div class="hp-canvas-toolbar-group">
                            ${fallbackHeaderSwitchers}
                            <div class="hp-segmented hp-segmented--dark" role="group" aria-label="Chế độ tương tác canvas">
                                <button type="button" class="${!isContent ? 'is-active' : ''}" data-ed-mode="image">Căn nền</button>
                                ${meta.supportsContentPos ? `<button type="button" class="${isContent ? 'is-active' : ''}" data-ed-mode="content">Căn chữ</button>` : ''}
                            </div>
                            ${canPreviewVideoMotion ? `<button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" id="btnToggleEditorVideoPreview">${state.editorVideoPreviewActive ? 'Dừng video' : 'Xem thử video'}</button>` : ''}
                        </div>
                        <div class="hp-canvas-toolbar-group">
                            ${ratioButtonsHtml}
                        </div>
                    </div>
                    <div class="hp-stage-outer" id="hpStageOuter">
                        <div class="hp-stage-clip" id="hpStageClip">
                            <div class="hp-stage ${isMobile ? 'is-mobile' : ''}" id="hpStage"
                                 data-scene-key="${escapeHtml(key)}" data-theme="${activeTheme}"
                                 style="width:${vpSpec.width}px;height:${vpSpec.height}px;background:${escapeHtml(palette.stageBg)};">
                                ${imgStageUrl ? `<img id="hpStageImg" src="${escapeHtml(imgStageUrl)}" alt="" style="object-position:${fx}% ${fy}%;filter:${escapeHtml(palette.mediaFilter)};">` : ''}
                                ${state.editorVideoPreviewActive && canPreviewVideoMotion ? `<video id="hpStageVideo" class="hp-stage-video" src="${escapeHtml(videoMedia.publicDeliveryUrl)}" muted loop autoplay playsinline style="object-position:${fx}% ${fy}%;filter:${escapeHtml(palette.mediaFilter)};"></video>` : ''}
                                ${meta.supportsContentPos ? `<div class="hp-stage-scrim" id="hpStageScrim" aria-hidden="true" style="background:${escapeHtml(stageScrimCss)};"></div>` : ''}
                                ${meta.supportsContentPos ? `<div class="hp-stage-scrim-guide" id="hpStageScrimGuide" aria-hidden="true"></div>` : ''}
                                ${isContent ? `
                                    <div class="hp-safe-bounds" id="hpSafeBounds" aria-hidden="true"></div>
                                    <div class="hp-smart-guide hp-smart-guide--scene-x" id="hpGuideX" aria-hidden="true"></div>
                                    <div class="hp-smart-guide hp-smart-guide--scene-y" id="hpGuideY" aria-hidden="true"></div>
                                    <div class="hp-smart-guide hp-smart-guide--safe-y" id="hpGuideSafeY" aria-hidden="true"></div>
                                ` : ''}
                                ${meta.supportsContentPos ? `
                                    <div class="hp-content-group ${isContent ? 'is-draggable' : ''}" id="hpContentGroup" tabindex="${isContent ? '0' : '-1'}">
                                        <div class="hp-cg-motion-wrap" data-motion-wrap="true">
                                            ${!meta.isHero ? '<span class="hp-cg-rule" aria-hidden="true"></span>' : ''}
                                            ${meta.isCustom && cfg.subtitle ? `<div class="hp-cg-sub" data-motion-role="eyebrow">${escapeHtml(cfg.subtitle)}</div>` : ''}
                                            <div class="hp-cg-title" data-motion-role="heading">${escapeHtml(cfg.heading || '')}</div>
                                            ${!meta.isCustom && cfg.subtitle ? `<div class="hp-cg-sub" data-motion-role="eyebrow">${escapeHtml(cfg.subtitle)}</div>` : ''}
                                            ${cfg.tagline ? `<div class="hp-cg-tagline" data-motion-role="tagline">${escapeHtml(cfg.tagline)}</div>` : ''}
                                            ${cfg.description ? `<div class="hp-cg-desc" data-motion-role="description">${escapeHtml(cfg.description)}</div>` : ''}
                                            ${cfg.ctaLabel && !meta.isHero && (!meta.isCustom || cfg.ctaDestination) ? `<div class="hp-cg-cta" data-motion-role="cta">${escapeHtml(cfg.ctaLabel)}</div>` : ''}
                                        </div>
                                    </div>
                                ` : ''}
                                ${meta.isHero ? `<div class="hp-hero-cue-marker" id="hpHeroCueMarker">${escapeHtml(cfg.ctaLabel || 'Khám phá')}</div>` : ''}
                            </div>
                        </div>
                        <div class="hp-stage-overflow-pill" id="hpStageOverflowPill" hidden>Nội dung vượt vùng an toàn ở khung ${escapeHtml(vpSpec.label)} — hãy thu nhỏ chữ hoặc rút gọn nội dung.</div>
                        <div class="hp-stage-status" id="hpStageStatus">${isContent ? 'Kéo khối chữ hoặc dùng phím mũi tên để căn chỉnh' : 'Kéo trực tiếp trên khung hình để căn điểm lấy nét nền'} · ${activeTheme === 'dark' ? 'Giao diện Tối' : 'Giao diện Sáng'}</div>
                    </div>
                </div>
                <aside class="hp-studio-inspector-pane" aria-label="Bảng thuộc tính phân cảnh">
                    <div class="hp-inspector-tabs" role="tablist" aria-label="Nhóm công cụ chỉnh sửa">
                        <button type="button" role="tab" class="hp-inspector-tab ${activeTab === 'background' ? 'is-active' : ''}" data-ed-tab="background" aria-selected="${activeTab === 'background' ? 'true' : 'false'}">Nền</button>
                        ${meta.supportsContentPos ? `<button type="button" role="tab" class="hp-inspector-tab ${activeTab === 'text' ? 'is-active' : ''}" data-ed-tab="text" aria-selected="${activeTab === 'text' ? 'true' : 'false'}">Chữ</button>` : ''}
                        <button type="button" role="tab" class="hp-inspector-tab ${activeTab === 'content' ? 'is-active' : ''}" data-ed-tab="content" aria-selected="${activeTab === 'content' ? 'true' : 'false'}">Nội dung</button>
                    </div>
                    <div class="hp-inspector-scroll">
                        ${activeTabBodyHtml}
                    </div>
                </aside>
            </div>
        `;

        const newScroll = body.querySelector('.hp-inspector-scroll');
        if (newScroll && prevInspectorScrollTop > 0) {
            newScroll.scrollTop = prevInspectorScrollTop;
        }

        layoutEditorStage();
        syncEditorStageScrim();
        if (isContent) bindContentDrag();
        else bindImageFocalDrag();
    }

    function buildCopyFieldsHtml(meta, cfg) {
        const fields = [];
        if (meta.isCustom) {
            fields.push({ k: 'adminName', label: 'Tên phân cảnh (quản trị)', max: 60, area: false });
            fields.push({ k: 'navLabel', label: 'Nhãn thanh điều hướng', max: 24, area: false });
            fields.push({ k: 'heading', label: 'Tiêu đề', max: 80, area: false });
            fields.push({ k: 'subtitle', label: 'Phụ đề (tùy chọn)', max: 60, area: false });
            fields.push({ k: 'tagline', label: 'Khẩu hiệu (tùy chọn)', max: 80, area: false });
            fields.push({ k: 'description', label: 'Mô tả', max: 260, area: true });
            fields.push({ k: 'ctaLabel', label: 'Nhãn nút CTA (tùy chọn)', max: 32, area: false });
        } else {
            fields.push({ k: 'heading', label: 'Tiêu đề', max: meta.isHero ? 24 : (meta.key === 'FOOTER' ? 36 : 32), area: false });
            if (meta.isHero) {
                fields.push({ k: 'subtitle', label: 'Phụ đề', max: 24, area: false });
                fields.push({ k: 'tagline', label: 'Khẩu hiệu', max: 48, area: false });
                fields.push({ k: 'ctaLabel', label: 'Gợi ý cuộn', max: 20, area: false });
            } else if (meta.key === 'FOOTER') {
                fields.push({ k: 'tagline', label: 'Khẩu hiệu', max: 48, area: false });
                fields.push({ k: 'description', label: 'Mô tả', max: 180, area: true });
                fields.push({ k: 'copyrightLine', label: 'Bản quyền', max: 120, area: false });
            } else {
                fields.push({ k: 'description', label: 'Mô tả', max: 180, area: true });
                fields.push({ k: 'ctaLabel', label: 'Nhãn nút', max: 28, area: false });
            }
        }
        if (meta.key !== 'FOOTER') {
            fields.push({ k: 'altText', label: 'Mô tả ảnh (Alt)', max: 180, area: false });
        }

        const fieldsHtml = fields.map((f) => {
            const val = cfg[f.k] || '';
            const input = f.area
                ? `<textarea class="hp-textarea" rows="3" maxlength="${f.max}" data-copy-field="${f.k}">${escapeHtml(val)}</textarea>`
                : `<input class="hp-input" type="text" maxlength="${f.max}" value="${escapeHtml(val)}" data-copy-field="${f.k}">`;
            return `<label class="hp-field"><span class="hp-field-head"><span>${f.label}</span><span>${val.length}/${f.max}</span></span>${input}</label>`;
        }).join('');

        if (!meta.isCustom) return fieldsHtml;

        const currentDest = cfg.ctaDestination || '';
        const destOptions = getAllowedDestinations().map((d) =>
            `<option value="${escapeHtml(d.value)}" ${currentDest === d.value ? 'selected' : ''}>${escapeHtml(d.label)}</option>`
        ).join('');
        return fieldsHtml + `
            <label class="hp-field">
                <span class="hp-field-head"><span>Đích liên kết nội bộ</span></span>
                <select class="hp-select" id="hpCustomCtaDest">${destOptions}</select>
            </label>
        `;
    }

    /**
     * Contract v1.2 §3 4-step logical-viewport pipeline:
     * 1. Size inner stage at exact logical dimensions (1280×800, 1280×720, 390×844, 375×667).
     * 2. Compute safe bounds, content box size, placement & overflow at logical pixels via KiemLaiAdminGeometryAdapter.
     * 3. Visually scale stage afterward via CSS transform: scale(stageScale).
     */
    function layoutEditorStage() {
        const key = state.activeSceneKey;
        if (!key || !state.workingScenes || !state.workingScenes[key]) return null;
        const cfg = state.workingScenes[key];
        const meta = getSceneMeta(key, cfg);
        const outer = document.getElementById('hpStageOuter');
        const clip = document.getElementById('hpStageClip');
        const stage = document.getElementById('hpStage');
        if (!outer || !clip || !stage) return null;

        const vpSpec = getActiveEditorViewportSpec();
        const isMobile = vpSpec.tier === 'mobile';
        const availableW = Math.max(220, (outer.clientWidth || 560) - 32);
        const availableH = outer.clientHeight && outer.clientHeight > 120
            ? Math.max(180, outer.clientHeight - 52)
            : (isMobile ? 420 : 340);
        const scale = geom.computeVisualScale(vpSpec.width, vpSpec.height, availableW, availableH);
        state.stageScale = scale;

        stage.style.width = vpSpec.width + 'px';
        stage.style.height = vpSpec.height + 'px';
        stage.style.transform = `scale(${scale})`;
        clip.style.width = Math.round(vpSpec.width * scale) + 'px';
        clip.style.height = Math.round(vpSpec.height * scale) + 'px';

        const grp = document.getElementById('hpContentGroup');
        if (!grp || !meta.supportsContentPos) return null;

        // Apply authoritative Public scene visual palette (Light/Dark parity — CLOSE07-MASTER)
        const palette = resolveEditorVisualPalette(key, isMobile, state.editorTheme);
        stage.style.background = palette.stageBg;
        grp.style.setProperty('--ed-title-color', palette.titleColor);
        grp.style.setProperty('--ed-sub-color', palette.subColor);
        grp.style.setProperty('--ed-tagline-color', palette.taglineColor);
        grp.style.setProperty('--ed-desc-color', palette.descColor);
        grp.style.setProperty('--ed-rule-color', palette.ruleColor);
        grp.style.setProperty('--ed-title-shadow', palette.titleShadow);
        grp.style.setProperty('--ed-sub-shadow', palette.subShadow);
        grp.style.setProperty('--ed-tagline-shadow', palette.taglineShadow);
        grp.style.setProperty('--ed-desc-shadow', palette.descShadow);
        grp.style.setProperty('--ed-cta-bg', palette.ctaBg);
        grp.style.setProperty('--ed-cta-border', palette.ctaBorder);
        grp.style.setProperty('--ed-cta-color', palette.ctaColor);
        grp.style.setProperty('--ed-cta-shadow', palette.ctaShadow);

        // Apply active typography before measuring logical dimensions
        const typo = (isMobile ? cfg.typographyMobile : cfg.typographyDesktop) || {};
        grp.style.setProperty('--ed-h-scale', String((typo.headingScale || 100) / 100));
        grp.style.setProperty('--ed-sub-scale', String((typo.subtitleScale || 100) / 100));
        grp.style.setProperty('--ed-desc-scale', String((typo.descriptionScale || 100) / 100));
        if (typo.fontFamily === 'BE_VIETNAM_PRO') {
            grp.style.setProperty('--ed-font-heading', '"Be Vietnam Pro", system-ui, sans-serif');
            grp.style.setProperty('--ed-font-body', '"Be Vietnam Pro", system-ui, sans-serif');
        } else if (typo.fontFamily === 'SOURCE_SERIF_4') {
            grp.style.setProperty('--ed-font-heading', '"Source Serif 4", Georgia, serif');
            grp.style.setProperty('--ed-font-body', '"Source Serif 4", Georgia, serif');
        } else {
            grp.style.removeProperty('--ed-font-heading');
            grp.style.removeProperty('--ed-font-body');
        }
        const weightNum = geom.resolveWoff2HeadingWeight(typo.fontFamily, typo.fontWeight);
        if (weightNum) grp.style.setProperty('--ed-weight', String(weightNum));
        else grp.style.removeProperty('--ed-weight');

        if (typo.textColor) {
            grp.style.setProperty('--ed-custom-color', typo.textColor);
            grp.style.color = typo.textColor;
        } else {
            grp.style.removeProperty('--ed-custom-color');
            grp.style.color = palette.titleColor;
        }
        grp.classList.remove('is-align-left', 'is-align-center', 'is-align-right');
        const align = typo.textAlign || (meta.isHero ? 'CENTER' : 'LEFT');
        grp.classList.add(align === 'CENTER' ? 'is-align-center' : (align === 'RIGHT' ? 'is-align-right' : 'is-align-left'));

        const cueReserve = meta.isHero ? (isMobile ? 96 : 120) : 0;
        const bounds = geom.getSafeBounds(vpSpec.width, vpSpec.height, vpSpec.tier, {
            sceneId: meta.domId,
            cueReservePx: cueReserve
        });

        grp.style.maxWidth = bounds.maxGroupWidth + 'px';

        // Crisp 1px displayed strokes scaled inversely so guides stay razor-sharp
        const invStroke = Math.max(1, Math.round(1 / scale));
        const boundsEl = document.getElementById('hpSafeBounds');
        if (boundsEl) {
            boundsEl.style.left = Math.round(bounds.safeLeft) + 'px';
            boundsEl.style.top = Math.round(bounds.safeTop) + 'px';
            boundsEl.style.width = Math.round(bounds.safeW) + 'px';
            boundsEl.style.height = Math.round(bounds.safeH) + 'px';
            boundsEl.style.borderWidth = invStroke + 'px';
        }
        const gx = document.getElementById('hpGuideX');
        const gy = document.getElementById('hpGuideY');
        const gsy = document.getElementById('hpGuideSafeY');
        if (gx) { gx.style.left = Math.round(vpSpec.width / 2) + 'px'; gx.style.width = invStroke + 'px'; }
        if (gy) { gy.style.top = Math.round(vpSpec.height / 2) + 'px'; gy.style.height = invStroke + 'px'; }
        if (gsy) { gsy.style.top = Math.round(bounds.safeTop + bounds.safeH / 2) + 'px'; gsy.style.borderTopWidth = invStroke + 'px'; }

        const bw = grp.offsetWidth;
        const bh = grp.offsetHeight;
        const cx = isMobile ? cfg.contentMobileX : cfg.contentDesktopX;
        const cy = isMobile ? cfg.contentMobileY : cfg.contentDesktopY;
        const placement = geom.normalizedToRenderedPosition(bounds, bw, bh, cx, cy);

        grp.style.left = placement.left + 'px';
        grp.style.top = placement.top + 'px';
        grp.classList.toggle('is-overflowing', placement.overflows);

        syncEditorStageTextBackdrop();

        const overflowPill = document.getElementById('hpStageOverflowPill');
        if (overflowPill) overflowPill.hidden = !placement.overflows;

        return { bounds, bw, bh, placement, scale };
    }

    function showGuides(sx, sy) {
        const gx = document.getElementById('hpGuideX');
        const gy = document.getElementById('hpGuideY');
        const gsy = document.getElementById('hpGuideSafeY');
        const b = document.getElementById('hpSafeBounds');
        if (gx) gx.classList.toggle('is-visible', sx === 'scene-center-x');
        if (gy) gy.classList.toggle('is-visible', sy === 'scene-center-y');
        if (gsy) gsy.classList.toggle('is-visible', sy === 'safe-center-y');
        if (b) {
            b.classList.toggle('snap-left', sx === 'safe-left');
            b.classList.toggle('snap-right', sx === 'safe-right');
            b.classList.toggle('snap-top', sy === 'safe-top');
            b.classList.toggle('snap-bottom', sy === 'safe-bottom');
        }
    }

    function resolveSnap(rawLogical, currentId, targets, scale) {
        if (!state.snapEnabled || !targets.length) return { pos: rawLogical, snap: null };
        const enterLogical = SNAP_ENTER_DISPLAY_PX / Math.max(0.15, scale);
        const exitLogical = SNAP_EXIT_DISPLAY_PX / Math.max(0.15, scale);
        let best = null, bestDist = enterLogical + 0.001;
        for (const t of targets) {
            const d = Math.abs(rawLogical - t.pos);
            if (d < bestDist) { bestDist = d; best = t; }
        }
        if (best) return { pos: best.pos, snap: best };
        if (currentId) {
            const active = targets.find((t) => t.id === currentId);
            if (active && Math.abs(rawLogical - active.pos) <= exitLogical) return { pos: active.pos, snap: active };
        }
        return { pos: rawLogical, snap: null };
    }

    function bindContentDrag() {
        const grp = document.getElementById('hpContentGroup');
        if (!grp) return;
        let dragging = false, startX = 0, startY = 0, startL = 0, startT = 0, layout = null;
        let targetsX = [], targetsY = [], snapX = null, snapY = null;

        grp.addEventListener('pointerdown', (e) => {
            e.preventDefault();
            layout = layoutEditorStage();
            if (!layout) return;
            const { bounds, bw, bh, placement } = layout;

            targetsX = [];
            if (!placement.zeroTravelX) {
                const centerLeft = (bounds.width - bw) / 2;
                if (centerLeft >= bounds.safeLeft - 1 && centerLeft <= bounds.safeLeft + placement.travelX + 1) {
                    targetsX.push({ id: 'scene-center-x', pos: centerLeft });
                }
                targetsX.push({ id: 'safe-left', pos: bounds.safeLeft });
                targetsX.push({ id: 'safe-right', pos: bounds.safeLeft + placement.travelX });
            }
            targetsY = [];
            if (!placement.zeroTravelY) {
                const centerTop = (bounds.height - bh) / 2;
                const safeCenterTop = bounds.safeTop + placement.travelY / 2;
                if (centerTop >= bounds.safeTop - 1 && centerTop <= bounds.safeTop + placement.travelY + 1) {
                    targetsY.push({ id: 'scene-center-y', pos: centerTop });
                }
                if (Math.abs(safeCenterTop - centerTop) >= 12 / Math.max(0.2, layout.scale)) {
                    targetsY.push({ id: 'safe-center-y', pos: safeCenterTop });
                }
                targetsY.push({ id: 'safe-top', pos: bounds.safeTop });
                targetsY.push({ id: 'safe-bottom', pos: bounds.safeTop + placement.travelY });
            }
            dragging = true;
            cancelEditorTextMotion();
            startX = e.clientX; startY = e.clientY;
            startL = placement.left; startT = placement.top;
            grp.classList.add('is-dragging');
            grp.setPointerCapture(e.pointerId);
        });

        grp.addEventListener('pointermove', (e) => {
            if (!dragging || !layout) return;
            const cfg = state.workingScenes[state.activeSceneKey];
            const isMobile = state.device === 'mobile';
            const { bounds, bw, bh, placement, scale } = layout;

            // Step 4 of v1.2 §3: convert displayed client delta into logical viewport pixels
            const dxLogical = geom.unscalePointerDelta(e.clientX - startX, scale);
            const dyLogical = geom.unscalePointerDelta(e.clientY - startY, scale);
            const rawL = Math.max(bounds.safeLeft, Math.min(bounds.safeLeft + placement.travelX, startL + dxLogical));
            const rawT = Math.max(bounds.safeTop, Math.min(bounds.safeTop + placement.travelY, startT + dyLogical));

            const rx = resolveSnap(rawL, snapX, targetsX, scale);
            const ry = resolveSnap(rawT, snapY, targetsY, scale);
            snapX = rx.snap ? rx.snap.id : null;
            snapY = ry.snap ? ry.snap.id : null;

            const prev = isMobile
                ? { x: cfg.contentMobileX, y: cfg.contentMobileY }
                : { x: cfg.contentDesktopX, y: cfg.contentDesktopY };
            const norm = geom.renderedPositionToNormalized(bounds, bw, bh, rx.pos, ry.pos, prev);

            if (isMobile) { cfg.contentMobileX = norm.x; cfg.contentMobileY = norm.y; }
            else { cfg.contentDesktopX = norm.x; cfg.contentDesktopY = norm.y; }
            markDirty();
            layoutEditorStage();
            showGuides(snapX, snapY);
        });

        const end = () => {
            if (!dragging) return;
            dragging = false; snapX = null; snapY = null;
            grp.classList.remove('is-dragging');
            showGuides(null, null);
        };
        grp.addEventListener('pointerup', end);
        grp.addEventListener('pointercancel', end);

        grp.addEventListener('keydown', (e) => {
            if (!['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown'].includes(e.key)) return;
            e.preventDefault();
            const cfg = state.workingScenes[state.activeSceneKey];
            const isMobile = state.device === 'mobile';
            const step = e.shiftKey ? 10 : 3;
            let cx = isMobile ? cfg.contentMobileX : cfg.contentDesktopX;
            let cy = isMobile ? cfg.contentMobileY : cfg.contentDesktopY;
            if (e.key === 'ArrowLeft') cx = clampPct(cx - step);
            if (e.key === 'ArrowRight') cx = clampPct(cx + step);
            if (e.key === 'ArrowUp') cy = clampPct(cy - step);
            if (e.key === 'ArrowDown') cy = clampPct(cy + step);
            if (isMobile) { cfg.contentMobileX = cx; cfg.contentMobileY = cy; }
            else { cfg.contentDesktopX = cx; cfg.contentDesktopY = cy; }
            markDirty();
            layoutEditorStage();
        });
    }

    function bindImageFocalDrag() {
        const stage = document.getElementById('hpStage');
        const img = document.getElementById('hpStageImg');
        const vid = document.getElementById('hpStageVideo');
        if (!stage || (!img && !vid)) return;
        let dragging = false, startX = 0, startY = 0, startFx = 50, startFy = 50;

        stage.addEventListener('pointerdown', (e) => {
            if (e.target && e.target.closest && e.target.closest('.hp-content-group')) return;
            const cfg = state.workingScenes[state.activeSceneKey];
            const isMobile = state.device === 'mobile';
            dragging = true;
            cancelEditorTextMotion();
            startX = e.clientX; startY = e.clientY;
            startFx = isMobile ? cfg.focalMobileX : cfg.focalDesktopX;
            startFy = isMobile ? cfg.focalMobileY : cfg.focalDesktopY;
            if (typeof stage.setPointerCapture === 'function') stage.setPointerCapture(e.pointerId);
        });
        stage.addEventListener('pointermove', (e) => {
            if (!dragging) return;
            const rect = stage.getBoundingClientRect();
            if (!rect.width || !rect.height) return;
            const cfg = state.workingScenes[state.activeSceneKey];
            const isMobile = state.device === 'mobile';
            const nextX = clampPct(startFx - ((e.clientX - startX) / rect.width) * 100);
            const nextY = clampPct(startFy - ((e.clientY - startY) / rect.height) * 100);
            if (isMobile) { cfg.focalMobileX = nextX; cfg.focalMobileY = nextY; }
            else { cfg.focalDesktopX = nextX; cfg.focalDesktopY = nextY; }
            const pos = `${nextX}% ${nextY}%`;
            if (img) img.style.objectPosition = pos;
            if (vid) vid.style.objectPosition = pos;
            const rx = document.getElementById('hpFocalX');
            const ry = document.getElementById('hpFocalY');
            const vx = document.getElementById('hpFocalXVal');
            const vy = document.getElementById('hpFocalYVal');
            if (rx) rx.value = String(nextX);
            if (ry) ry.value = String(nextY);
            if (vx) vx.textContent = nextX + '%';
            if (vy) vy.textContent = nextY + '%';
            markDirty();
        });
        const end = () => { dragging = false; };
        stage.addEventListener('pointerup', end);
        stage.addEventListener('pointercancel', end);
    }

    function markDirty() {
        state.editSeq += 1;
        state.dirty = true;
        renderOverview();
    }

    async function saveDraft() {
        if (state.savingDraft || state.publishing || !state.server) return;
        state.savingDraft = true;
        const reqSeq = ++state.stateRequestSeq;
        const sentEditSeq = state.editSeq;
        try {
            const orderedPayload = buildOrderedScenesPayload();
            const updated = await apiFetch('/draft', {
                method: 'POST',
                body: JSON.stringify({
                    expectedStateVersion: state.server.stateVersion,
                    changeNote: null,
                    orderedScenes: orderedPayload,
                    scenes: state.workingScenes
                })
            });
            if (reqSeq !== state.stateRequestSeq) return;
            state.server = updated;
            // CLOSE01 §11 in-flight edit preservation: ONLY replace working state & clear dirty
            // if the administrator did not make newer edits while this save request was in flight.
            if (state.editSeq === sentEditSeq) {
                applyServerDraftToWorking(updated.draftPayload);
                hydrateMediaCatalog(updated, false);
                state.dirty = false;
                showBanner(null, null);
                renderOverview();
                if (state.activeSceneKey && state.workingScenes[state.activeSceneKey]) renderEditor();
                showToast('Đã lưu bản nháp.');
            } else {
                hydrateMediaCatalog(updated, false);
                state.dirty = true;
                showBanner(null, null);
                renderOverview();
                showToast('Đã lưu bản nháp trước đó; các chỉnh sửa mới hơn vẫn được giữ nguyên.');
            }
        } catch (err) {
            if (reqSeq !== state.stateRequestSeq) return;
            showBanner('error', err.message);
            showToast(err.message);
        } finally {
            state.savingDraft = false;
        }
    }

    function formatFileSize(bytes) {
        const n = Number(bytes) || 0;
        if (n >= 1024 * 1024) return (n / (1024 * 1024)).toFixed(2) + ' MB';
        if (n >= 1024) return Math.round(n / 1024) + ' KB';
        return n + ' B';
    }

    function getActiveVideoPolicy() {
        return state.picker.slot === 'MOBILE_VIDEO'
            ? VIDEO_SLOT_POLICIES.MOBILE_VIDEO
            : VIDEO_SLOT_POLICIES.DESKTOP_VIDEO;
    }

    function isNativeAspectCompatible(w, h, policy) {
        if (!w || !h || w < policy.minW || h < policy.minH || w > 4096 || h > 4096) return false;
        let tw = w & ~1;
        let th = h & ~1;
        if (tw > policy.maxW || th > policy.maxH) {
            const scale = Math.min(policy.maxW / tw, policy.maxH / th);
            tw = Math.max(0, Math.floor(tw * scale) & ~1);
            th = Math.max(0, Math.floor(th * scale) & ~1);
        }
        return tw >= policy.minW && th >= policy.minH && tw <= policy.maxW && th <= policy.maxH;
    }

    function evaluateVideoCompliance(p) {
        const policy = getActiveVideoPolicy();
        const file = p && p.selectedFile;
        const meta = p && p.videoMeta;
        const diag = p && p.serverDiagnostics;
        const issues = [];
        let unfixableReason = null;
        let blockedOnUserChoice = null;
        let needsPreparation = false;

        const w = (meta && meta.width) || (diag && diag.width) || 0;
        const h = (meta && meta.height) || (diag && diag.height) || 0;
        const dur = (meta && typeof meta.duration === 'number' && Number.isFinite(meta.duration))
            ? meta.duration
            : ((diag && typeof diag.durationSeconds === 'number') ? diag.durationSeconds : 0);

        const sizeExceeded = Boolean(file && file.size > policy.maxBytes);
        const dimTooSmall = w > 0 && h > 0 && (w < policy.minW || h < policy.minH);
        const dimTooLarge = w > 0 && h > 0 && (w > policy.maxW || h > policy.maxH);
        const dimAbovePrepareCeiling = w > 4096 || h > 4096;
        const durTooShort = dur > 0 && dur < 1;
        const durAbovePrepareCeiling = dur > 120;
        const durationExceeded = (dur > policy.maxDuration && !durAbovePrepareCeiling)
            || Boolean(diag && diag.durationExceeded && !durAbovePrepareCeiling);
        const nativeCompatible = (w > 0 && h > 0)
            ? isNativeAspectCompatible(w, h, policy)
            : (diag ? diag.nativeAspectCompatible !== false : true);
        const needsPhysicalCrop = !dimTooSmall && !dimAbovePrepareCeiling && !nativeCompatible;

        if (dimTooSmall) {
            unfixableReason = `Độ phân giải ${w}×${h} px thấp hơn mức tối thiểu ${policy.label} (${policy.minW}×${policy.minH} px). Hệ thống không tự phóng to video độ phân giải thấp.`;
            issues.push(unfixableReason);
        } else if (dimAbovePrepareCeiling) {
            unfixableReason = `Độ phân giải ${w}×${h} px vượt quá giới hạn tối đa 4096×4096 px để chuẩn hóa.`;
            issues.push(unfixableReason);
        } else if (dimTooLarge) {
            issues.push(`Độ phân giải ${w}×${h} px vượt giới hạn ${policy.label} (${policy.maxW}×${policy.maxH} px).`);
            needsPreparation = true;
        }
        if (durTooShort) {
            unfixableReason = unfixableReason || `Thời lượng ${dur.toFixed(1)} giây quá ngắn (tối thiểu 1 giây).`;
            issues.push(unfixableReason);
        } else if (durAbovePrepareCeiling) {
            unfixableReason = unfixableReason || `Thời lượng ${dur.toFixed(1)} giây vượt giới hạn chuẩn hóa (tối đa 120 giây).`;
            issues.push(unfixableReason);
        } else if (durationExceeded) {
            issues.push(`Thời lượng ${dur.toFixed(1)} giây vượt giới hạn ${policy.label} (tối đa ${policy.maxDuration} giây).`);
            needsPreparation = true;
        }
        if (sizeExceeded) {
            issues.push(`Dung lượng ${formatFileSize(file.size)} vượt giới hạn tải trực tiếp (${formatFileSize(policy.maxBytes)}).`);
            needsPreparation = true;
        }
        if (diag && diag.audioStreamCount > 0) {
            issues.push('Video có rãnh âm thanh (sẽ tự động tách âm thanh khi chuẩn hóa).');
            needsPreparation = true;
        }
        if (diag && diag.videoCodec && String(diag.videoCodec).toLowerCase() !== 'h264') {
            issues.push(`Codec hiện tại (${diag.videoCodec}) sẽ được chuyển sang H.264.`);
            needsPreparation = true;
        }
        if (diag && diag.preparable === false && !unfixableReason) {
            unfixableReason = 'Video nguồn không thể chuẩn hóa tự động. Hãy chuyển đổi MP4 (H.264, không âm thanh) trên thiết bị rồi tải lại.';
        } else if (diag && diag.preparable === true) {
            needsPreparation = true;
        }

        const hasPhysicalCrop = Boolean(p && p.prepareAspect && p.prepareAspect !== 'NATIVE');
        const hasExplicitTrim = Boolean(p && ((Number(p.prepareTrimStart) > 0) || (p.prepareTrimDuration != null && p.prepareTrimDuration > 0)));
        if (hasPhysicalCrop || hasExplicitTrim) {
            needsPreparation = true;
        }

        if (!unfixableReason) {
            if (durationExceeded) {
                const chosenDur = p && p.prepareTrimDuration != null ? Number(p.prepareTrimDuration) : 0;
                if (!(chosenDur >= 1 && chosenDur <= policy.maxDuration)) {
                    blockedOnUserChoice = `Video dài hơn ${policy.maxDuration} giây — hãy chọn độ dài đoạn cắt (1–${policy.maxDuration} giây) trong Tùy chỉnh nâng cao.`;
                }
            }
            if (!blockedOnUserChoice && needsPhysicalCrop && !hasPhysicalCrop) {
                blockedOnUserChoice = `Tỷ lệ gốc (${w}×${h} px) cần chọn tỷ lệ cắt (${policy.defaultCropAspect}) trong Tùy chỉnh nâng cao để vừa khung ${policy.label}.`;
            }
        }

        let conciseNotice = null;
        if (!unfixableReason && !blockedOnUserChoice && needsPreparation) {
            if (hasPhysicalCrop) {
                conciseNotice = `Khi tải lên, máy chủ sẽ cắt theo tỷ lệ ${p.prepareAspect} và chuẩn hóa MP4 (H.264, không âm thanh).`;
            } else if (hasExplicitTrim) {
                conciseNotice = 'Khi tải lên, máy chủ sẽ cắt đoạn thời gian đã chọn và chuẩn hóa MP4 (H.264, giữ nguyên tỷ lệ gốc).';
            } else {
                conciseNotice = 'Video sẽ tự động được chuẩn hóa an toàn (giữ nguyên tỷ lệ gốc, không âm thanh) khi bạn bấm tải lên.';
            }
        }

        return {
            policy, w, h, dur, issues, unfixableReason, blockedOnUserChoice,
            durationExceeded, needsPhysicalCrop, hasPhysicalCrop, hasExplicitTrim,
            needsPreparation: needsPreparation && !unfixableReason,
            conciseNotice
        };
    }

    function validateUploadFile(file) {
        const isVideo = state.picker.mediaKind === 'VIDEO';
        if (!file) return isVideo ? 'Vui lòng chọn tệp video MP4 hợp lệ.' : 'Vui lòng chọn một tệp ảnh hợp lệ.';
        if (!file.size || file.size <= 0) return isVideo ? 'Tệp video rỗng. Vui lòng chọn tệp MP4 khác.' : 'Tệp ảnh rỗng. Vui lòng chọn tệp khác.';
        const mime = String(file.type || '').trim().toLowerCase();
        const name = String(file.name || '').trim();
        const dotIdx = name.lastIndexOf('.');
        const ext = dotIdx >= 0 && dotIdx < name.length - 1 ? name.slice(dotIdx + 1).toLowerCase() : '';
        if (isVideo) {
            if (mime && !ALLOWED_VIDEO_MIMES.has(mime)) {
                return 'Chỉ hỗ trợ video định dạng MP4 (video/mp4).';
            }
            if (!ALLOWED_VIDEO_EXTS.has(ext)) {
                return 'Đuôi tệp không hợp lệ. Chỉ hỗ trợ video định dạng MP4 (.mp4).';
            }
            if (file.size > MAX_PREPARE_VIDEO_SOURCE_BYTES) {
                return 'Video nguồn vượt quá giới hạn tối đa 50 MB cho phép chuẩn hóa.';
            }
            return null;
        }
        if (file.size > MAX_UPLOAD_BYTES) return 'Ảnh tải lên vượt quá giới hạn tối đa 10 MB.';
        if (mime && !ALLOWED_UPLOAD_MIMES.has(mime)) {
            return 'Chỉ hỗ trợ ảnh định dạng JPG, PNG hoặc WEBP.';
        }
        if (!ALLOWED_UPLOAD_EXTS.has(ext)) {
            return 'Đuôi tệp không hợp lệ. Chỉ hỗ trợ JPG, PNG hoặc WEBP.';
        }
        return null;
    }

    function revokeUploadPreviewUrl() {
        if (state.picker.previewObjectUrl && typeof URL !== 'undefined' && typeof URL.revokeObjectURL === 'function') {
            try { URL.revokeObjectURL(state.picker.previewObjectUrl); } catch (_err) {}
        }
        state.picker.previewObjectUrl = null;
    }

    function formatPickerErrorMessage(err) {
        const status = err && typeof err.status === 'number' ? err.status : 0;
        const code = err && err.payload && typeof err.payload.code === 'string' ? err.payload.code : '';
        if (status === 401 || status === 403) {
            return 'Phiên quản trị không còn hợp lệ hoặc không đủ quyền truy cập thư viện Media. Vui lòng tải lại trang.';
        }
        if (status === 400 && code === 'INVALID_MEDIA_FILTER' && err.payload.message) {
            return err.payload.message;
        }
        return 'Không thể tải danh sách tài sản Media lúc này. Vui lòng thử lại sau.';
    }

    function formatUploadErrorMessage(status, payload) {
        const isVideo = state.picker.mediaKind === 'VIDEO';
        const code = payload && typeof payload.code === 'string' ? payload.code : '';
        if (status === 0) {
            return 'Mất kết nối mạng khi tải tệp lên. Vui lòng kiểm tra kết nối và thử tải lên lại.';
        }
        if (status === 401 || status === 403) {
            return 'Phiên quản trị không còn hợp lệ hoặc không đủ quyền tải tệp lên. Vui lòng tải lại trang.';
        }
        if (status === 413 || code === 'MEDIA_FILE_TOO_LARGE') {
            if (payload && payload.message) return payload.message;
            return isVideo ? 'Video tải lên vượt quá giới hạn dung lượng cho phép.' : 'Ảnh tải lên vượt quá giới hạn tối đa 10 MB.';
        }
        if (status === 429 || code === 'VIDEO_PREPARE_BUSY') {
            if (payload && payload.message) return payload.message;
            return 'Máy chủ đang chuẩn hóa một video khác. Vui lòng chờ vài giây rồi thử lại.';
        }
        if (status === 504 || code === 'VIDEO_PROBE_TIMEOUT' || code === 'VIDEO_PREPARE_TIMEOUT') {
            if (payload && payload.message) return payload.message;
            return 'Quá thời gian xử lý tệp video trên máy chủ. Vui lòng thử lại với đoạn ngắn hơn.';
        }
        if (status === 503 || code === 'VIDEO_PROBE_UNAVAILABLE' || code === 'VIDEO_PREPARE_UNAVAILABLE') {
            if (payload && payload.message) return payload.message;
            return 'Dịch vụ xử lý video trên máy chủ tạm thời không sẵn sàng. Vui lòng chuẩn hóa video cục bộ trước khi tải lên.';
        }
        if (status === 400 && (code === 'INVALID_MEDIA_FILE' || code === 'INVALID_VIDEO_SLOT') && payload && payload.message) {
            return payload.message;
        }
        if (code === 'MEDIA_UPLOAD_FAILED' && payload && payload.message) {
            return payload.message;
        }
        return isVideo ? 'Máy chủ gặp lỗi khi xử lý video tải lên. Vui lòng thử lại sau.' : 'Không thể tải ảnh lên lúc này. Vui lòng thử lại sau.';
    }

    function classifyUploadErrorKind(status, payload) {
        const code = payload && typeof payload.code === 'string' ? payload.code : '';
        if (status === 400 || status === 413 || code === 'INVALID_MEDIA_FILE' || code === 'INVALID_VIDEO_SLOT' || code === 'MEDIA_FILE_TOO_LARGE') {
            return 'validation';
        }
        return 'server';
    }

    function closeMediaPicker() {
        if (state.picker.activeXhr && typeof state.picker.activeXhr.abort === 'function') {
            try { state.picker.activeXhr.abort(); } catch (_err) {}
        }
        state.picker.activeXhr = null;
        state.picker.uploading = false;
        state.picker.uploadPhase = 'idle';
        state.picker.uploadProgress = null;
        state.picker.uploadError = null;
        state.picker.uploadErrorKind = null;
        state.picker.selectedFile = null;
        state.picker.videoMeta = null;
        state.picker.serverDiagnostics = null;
        state.picker.advancedOpen = false;
        state.picker.activePreparing = false;
        state.picker.resolvingPoster = false;
        state.picker.prepareAspect = 'NATIVE';
        state.picker.prepareFramingTouched = false;
        state.picker.prepareTrimStart = 0;
        state.picker.prepareTrimDuration = null;
        revokeUploadPreviewUrl();
        state.picker.open = false;
        state.picker.selectedId = null;
        state.picker.requestSeq += 1;

        const modal = document.getElementById('hpMediaModal');
        const confirmBtn = document.getElementById('btnConfirmMediaPick');
        const statusEl = document.getElementById('hpMediaModalStatus');
        if (confirmBtn) {
            confirmBtn.disabled = true;
            confirmBtn.textContent = 'Sử dụng nền này';
        }
        if (statusEl) statusEl.textContent = '';
        if (modal) modal.hidden = true;
    }

    function isEligibleHomepageImageRecord(imgMedia) {
        if (!imgMedia || !imgMedia.assetId) return false;
        if (imgMedia.rightsStatus === 'REVOKED' || imgMedia.publishEligible === false) return false;
        if (imgMedia.status && imgMedia.status !== 'ACTIVE') return false;
        if (imgMedia.visibility && imgMedia.visibility !== 'PUBLIC') return false;
        if (imgMedia.protectedMediaSource) return false;
        return Boolean(imgMedia.publicDeliveryUrl);
    }

    function shouldAutoGeneratePosterForSlot(cfg, isMobile) {
        if (!cfg) return true;
        const imgId = isMobile ? cfg.mobileImageAssetId : cfg.desktopImageAssetId;
        const imgVerId = isMobile ? cfg.mobileImageVersionId : cfg.desktopImageVersionId;
        const imgMedia = resolveMediaRecord(imgId, imgVerId);
        if (!imgId || !isEligibleHomepageImageRecord(imgMedia)) return true;
        const prov = isMobile ? cfg.mobilePosterProvenance : cfg.desktopPosterProvenance;
        return Boolean(prov && (prov.source === 'AUTO_VIDEO_FRAME' || prov.source === 'EXPLICIT_VIDEO_FRAME'));
    }

    function buildPickerKindAndNoticeHtml() {
        const p = state.picker;
        const isMobile = p.slot === 'MOBILE_IMAGE' || p.slot === 'MOBILE_VIDEO';
        const deviceLabel = isMobile ? 'Mobile' : 'Desktop';
        const cfg = p.sceneKey ? state.workingScenes[p.sceneKey] : null;
        const hasActiveVideo = Boolean(cfg && (isMobile ? (cfg.mobileVideoEnabled && cfg.mobileVideoAssetId) : (cfg.desktopVideoEnabled && cfg.desktopVideoAssetId)));

        let kindBarHtml = '';
        if (p.purpose === 'primary' && p.allowVideo) {
            kindBarHtml = `
                <div class="hp-bg-picker-kind-bar">
                    <div class="hp-segmented" role="group" aria-label="Loại nền phân cảnh">
                        <button type="button" class="${p.mediaKind === 'IMAGE' ? 'is-active' : ''}" data-picker-kind="IMAGE" ${p.uploading || p.resolvingPoster ? 'disabled' : ''}>Ảnh tĩnh</button>
                        <button type="button" class="${p.mediaKind === 'VIDEO' ? 'is-active' : ''}" data-picker-kind="VIDEO" ${p.uploading || p.resolvingPoster ? 'disabled' : ''}>Video chuyển động</button>
                    </div>
                    <span class="hp-muted">Áp dụng cho ${deviceLabel}</span>
                </div>`;
        } else if (p.purpose === 'poster-only') {
            kindBarHtml = `<div class="hp-bg-transition-notice">Chọn ảnh chờ (poster) thay thế cho video nền ${deviceLabel} — video hiện tại sẽ được giữ nguyên.</div>`;
        }

        let transitionNoticeHtml = '';
        if (p.purpose === 'primary' && p.mediaKind === 'IMAGE' && hasActiveVideo) {
            transitionNoticeHtml = `<div class="hp-bg-transition-notice" id="hpBgDetachVideoNotice">Chọn ảnh tĩnh làm nền chính sẽ gỡ video nền đang gắn ở ${deviceLabel} (video gốc vẫn được giữ trong Thư viện Media). Muốn chỉ thay ảnh chờ mà giữ video, hãy dùng mục <strong>Thay ảnh chờ</strong> trong Tùy chỉnh nâng cao.</div>`;
        } else if (p.purpose === 'primary' && p.mediaKind === 'VIDEO' && shouldAutoGeneratePosterForSlot(cfg, isMobile)) {
            transitionNoticeHtml = `<div class="hp-bg-transition-notice" id="hpBgAutoPosterNotice">Hệ thống sẽ tự động trích xuất ảnh chờ (poster) từ video để trang chủ sẵn sàng xuất bản.</div>`;
        }
        return kindBarHtml + transitionNoticeHtml;
    }

    function formatUploadPhaseStatus(p) {
        const isVideo = p && p.mediaKind === 'VIDEO';
        if (p.uploadPhase === 'validating') {
            return 'Đang kiểm tra tệp đã chọn…';
        }
        if (p.uploadPhase === 'processing') {
            if (isVideo && p.activePreparing) return 'Đang chuẩn hóa video trên máy chủ…';
            return isVideo ? 'Đang kiểm tra & xử lý video…' : 'Đang xử lý tài nguyên…';
        }
        if (p.uploadPhase === 'success') {
            return 'Tải lên thành công';
        }
        if (p.uploadPhase === 'uploading') {
            return typeof p.uploadProgress === 'number'
                ? `Đang tải lên… ${p.uploadProgress}%`
                : 'Đang tải lên…';
        }
        if (p.uploadPhase === 'error') {
            return p.uploadErrorKind === 'validation'
                ? 'Tệp không đạt yêu cầu — hãy đổi tệp khác'
                : 'Lỗi máy chủ khi xử lý — bạn có thể thử tải lên lại';
        }
        return '';
    }

    function buildVideoRequirementsHtml(isMobileVideo) {
        const slotLabel = isMobileVideo ? 'Mobile' : 'Desktop';
        const maxSize = isMobileVideo ? '5 MB' : '10 MB';
        const duration = isMobileVideo ? '1–12 giây' : '1–15 giây';
        const resolution = isMobileVideo ? '360×480 – 1080×1920 px' : '640×360 – 1920×1080 px';
        const bitrate = isMobileVideo ? '≤ 4 Mbps' : '≤ 8 Mbps';
        return `<div class="hp-video-specs-box" id="hpVideoSpecsBox">
            <div class="hp-video-specs-title">Yêu cầu video nền (${slotLabel})</div>
            <ul class="hp-video-specs-list">
                <li><strong>Định dạng:</strong> MP4 (H.264 / AVC), <strong>không âm thanh</strong></li>
                <li><strong>Dung lượng &amp; thời lượng:</strong> tối đa <strong>${maxSize}</strong> · <strong>${duration}</strong></li>
                <li><strong>Độ phân giải &amp; bitrate:</strong> <strong>${resolution}</strong> · <strong>${bitrate}</strong></li>
            </ul>
        </div>`;
    }

    function syncPickerTabsAndFooter() {
        const titleEl = document.getElementById('hpMediaModalTitle');
        const tabUpload = document.getElementById('tabPickerUpload');
        const tabLibrary = document.getElementById('tabPickerLibrary');
        const confirmBtn = document.getElementById('btnConfirmMediaPick');
        const statusEl = document.getElementById('hpMediaModalStatus');
        const isUpload = state.picker.tab === 'upload';
        const isVideo = state.picker.mediaKind === 'VIDEO';
        const isMobileSlot = state.picker.slot === 'MOBILE_VIDEO' || state.picker.slot === 'MOBILE_IMAGE';
        const isMobileVideo = state.picker.slot === 'MOBILE_VIDEO';

        if (titleEl) {
            titleEl.textContent = state.picker.purpose === 'poster-only'
                ? `Thay ảnh chờ (poster) · ${isMobileSlot ? 'Mobile' : 'Desktop'}`
                : `Thay nền · ${isMobileSlot ? 'Mobile' : 'Desktop'}`;
        }
        if (tabUpload) {
            tabUpload.textContent = 'Tải lên';
            tabUpload.classList.toggle('is-active', isUpload);
            tabUpload.setAttribute('aria-selected', isUpload ? 'true' : 'false');
        }
        if (tabLibrary) {
            tabLibrary.classList.toggle('is-active', !isUpload);
            tabLibrary.setAttribute('aria-selected', !isUpload ? 'true' : 'false');
        }
        if (confirmBtn) {
            if (isUpload) {
                const compliance = (isVideo && state.picker.selectedFile) ? evaluateVideoCompliance(state.picker) : null;
                const willPrepare = Boolean(compliance && compliance.needsPreparation);
                if (state.picker.uploading) {
                    confirmBtn.textContent = state.picker.uploadPhase === 'processing'
                        ? (state.picker.activePreparing ? 'Đang chuẩn hóa video…' : (isVideo ? 'Đang kiểm tra & xử lý video…' : 'Đang xử lý tài nguyên…'))
                        : 'Đang tải lên…';
                } else if (state.picker.uploadPhase === 'error' && state.picker.selectedFile) {
                    confirmBtn.textContent = willPrepare && !compliance.blockedOnUserChoice
                        ? 'Chuẩn hóa & tải lên'
                        : 'Thử tải lên lại';
                } else {
                    confirmBtn.textContent = willPrepare
                        ? 'Chuẩn hóa & tải lên'
                        : 'Tải lên & sử dụng';
                }
                confirmBtn.disabled = !state.picker.selectedFile
                    || state.picker.uploading
                    || Boolean(compliance && (compliance.unfixableReason || compliance.blockedOnUserChoice));
            } else {
                confirmBtn.textContent = state.picker.resolvingPoster ? 'Đang tạo ảnh chờ…' : 'Sử dụng nền này';
                confirmBtn.disabled = !state.picker.selectedId || state.picker.loadingLibrary || state.picker.resolvingPoster;
            }
        }
        if (statusEl) {
            if (isUpload) {
                if (state.picker.uploading || state.picker.uploadPhase === 'success' || state.picker.uploadPhase === 'validating' || state.picker.uploadPhase === 'error') {
                    statusEl.textContent = formatUploadPhaseStatus(state.picker);
                } else if (state.picker.selectedFile) {
                    statusEl.textContent = `${state.picker.selectedFile.name} (${formatFileSize(state.picker.selectedFile.size)})`;
                } else {
                    statusEl.textContent = isVideo
                        ? `MP4 (H.264, không âm thanh) · Tối đa ${isMobileVideo ? '5 MB · 1–12 giây' : '10 MB · 1–15 giây'}`
                        : 'JPG, PNG hoặc WEBP · Tối đa 10 MB';
                }
            } else if (state.picker.loadingLibrary && !state.picker.candidates.length) {
                statusEl.textContent = 'Đang tải…';
            } else if (state.picker.libraryError) {
                statusEl.textContent = 'Không thể tải danh sách';
            } else if (state.picker.selectedId) {
                const picked = state.picker.candidates.find((c) => c.assetId === state.picker.selectedId);
                statusEl.textContent = picked ? `Đã chọn: ${picked.originalFilename || picked.assetId.slice(0, 8)}` : '';
            } else if (state.picker.libraryLoaded) {
                statusEl.textContent = state.picker.candidates.length
                    ? `Tìm thấy ${state.picker.candidates.length} tài sản`
                    : '0 tài sản khả dụng';
            }
        }
    }

    function renderUploadTab() {
        const body = document.getElementById('hpMediaModalBody');
        if (!body) return;
        const p = state.picker;
        const isVideo = p.mediaKind === 'VIDEO';
        const isMobileVideo = p.slot === 'MOBILE_VIDEO';
        const errorHeading = p.uploadErrorKind === 'server'
            ? 'Lỗi máy chủ:'
            : 'Tệp không hợp lệ:';
        const errorBanner = p.uploadError
            ? `<div class="hp-banner hp-banner--error" role="alert"><strong>${errorHeading}</strong> ${escapeHtml(p.uploadError)}</div>`
            : '';
        const specsBox = isVideo ? buildVideoRequirementsHtml(isMobileVideo) : '';

        let mainContent = '';
        if (p.selectedFile) {
            const isDeterminate = p.uploadPhase === 'uploading' && typeof p.uploadProgress === 'number';
            let stateHtml = '';
            if (p.uploading || p.uploadPhase === 'success' || p.uploadPhase === 'validating') {
                stateHtml = `<div class="hp-upload-progress-wrap" data-upload-phase="${escapeHtml(p.uploadPhase)}">
                        <div class="hp-upload-progress-track">
                            <div class="hp-upload-progress-fill ${isDeterminate ? '' : 'is-indeterminate'}"
                                 style="${isDeterminate ? `width:${p.uploadProgress}%` : (p.uploadPhase === 'success' ? 'width:100%' : '')}"></div>
                        </div>
                        <span class="hp-muted">${escapeHtml(formatUploadPhaseStatus(p))}</span>
                   </div>`;
            } else if (p.uploadPhase === 'error') {
                stateHtml = `<div class="hp-muted" data-upload-phase="error">Tệp đã chọn vẫn được giữ lại. Bạn có thể bấm <strong>Thử tải lên lại</strong> hoặc chọn tệp khác.</div>`;
            } else {
                stateHtml = `<div class="hp-muted" data-upload-phase="ready">${
                    isVideo
                        ? 'Lưu trên Cloudflare R2 công khai · chỉ hiển thị ra Trang chủ khi bạn bấm Xuất bản.'
                        : 'Ảnh sẽ được lưu trên kho công khai Cloudinary và chỉ hiển thị ra Trang chủ khi bạn bấm Xuất bản.'
                }</div>`;
            }

            if (isVideo) {
                const compliance = evaluateVideoCompliance(p);
                const policy = compliance.policy;
                const aspectSpec = policy.aspects.find((a) => a.id === p.prepareAspect) || policy.aspects[0];
                const stageRatioStyle = aspectSpec.cssRatio
                    ? `aspect-ratio:${aspectSpec.cssRatio};`
                    : (compliance.w > 0 && compliance.h > 0
                        ? `aspect-ratio:${compliance.w} / ${compliance.h};`
                        : `aspect-ratio:${isMobileVideo ? '9 / 16' : '16 / 9'};`);
                const detectedParts = [];
                if (compliance.w > 0 && compliance.h > 0) detectedParts.push(`${compliance.w}×${compliance.h} px`);
                if (compliance.dur > 0) detectedParts.push(`${compliance.dur.toFixed(1)} giây`);
                detectedParts.push(formatFileSize(p.selectedFile.size));

                let noticeHtml = '';
                if (compliance.unfixableReason) {
                    noticeHtml = `<div class="hp-video-diag-box is-unfixable" id="hpVideoDiagBox">
                        <div class="hp-video-diag-title">Không thể chuẩn hóa video này</div>
                        <div>${escapeHtml(compliance.unfixableReason)}</div>
                    </div>`;
                } else if (compliance.blockedOnUserChoice) {
                    noticeHtml = `<div class="hp-video-diag-box" id="hpVideoDiagBox">
                        <div class="hp-video-diag-title">Cần chọn tùy chỉnh trước khi tải lên</div>
                        <div>${escapeHtml(compliance.blockedOnUserChoice)}</div>
                    </div>`;
                } else if (compliance.conciseNotice) {
                    noticeHtml = `<div class="hp-video-diag-box" id="hpVideoDiagBox">
                        <div>${escapeHtml(compliance.conciseNotice)}</div>
                    </div>`;
                }

                const maxTrimDur = policy.maxDuration;
                const trimDurVal = p.prepareTrimDuration != null ? String(p.prepareTrimDuration) : '';
                const shouldOpenAdvanced = Boolean(p.advancedOpen || compliance.durationExceeded || compliance.needsPhysicalCrop);

                mainContent = `
                    <div class="hp-video-frame-card">
                        <div class="hp-video-frame-preview-col">
                            <div class="hp-video-frame-stage" id="hpUploadVideoStage" style="${stageRatioStyle}">
                                ${p.previewObjectUrl ? `<video id="hpUploadPreviewVideo" src="${escapeHtml(p.previewObjectUrl)}" muted loop playsinline controls style="object-fit:cover;object-position:${p.prepareFocalX}% ${p.prepareFocalY}%"></video>` : ''}
                            </div>
                            <div class="hp-muted hp-video-frame-hint">Kéo khung xem trước hoặc chỉnh X/Y để canh vùng hiển thị (${policy.label}).</div>
                        </div>
                        <div class="hp-upload-preview-meta">
                            <div class="hp-upload-preview-name">${escapeHtml(p.selectedFile.name)}</div>
                            <div class="hp-muted" id="hpVideoDetectedMeta">${escapeHtml(detectedParts.join(' · '))}</div>
                            ${noticeHtml}
                            <div class="hp-video-framing-controls">
                                <div class="hp-video-prep-row">
                                    <label class="hp-field">
                                        <span class="hp-field-head"><span>Khung ngang (X)</span><span id="hpPrepFocalXVal">${p.prepareFocalX}%</span></span>
                                        <input type="range" min="0" max="100" value="${p.prepareFocalX}" id="hpPrepFocalX" ${p.uploading ? 'disabled' : ''}>
                                    </label>
                                    <label class="hp-field">
                                        <span class="hp-field-head"><span>Khung dọc (Y)</span><span id="hpPrepFocalYVal">${p.prepareFocalY}%</span></span>
                                        <input type="range" min="0" max="100" value="${p.prepareFocalY}" id="hpPrepFocalY" ${p.uploading ? 'disabled' : ''}>
                                    </label>
                                </div>
                                <div class="hp-video-framing-actions">
                                    <button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" id="btnResetPrepFraming" ${p.uploading ? 'disabled' : ''}>Đặt lại khung hình</button>
                                    <button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" id="btnChooseAnotherUpload" ${p.uploading ? 'disabled' : ''}>Đổi video khác</button>
                                </div>
                            </div>
                            <details class="hp-disclosure hp-video-advanced" id="hpVideoAdvancedDisclosure" ${shouldOpenAdvanced ? 'open' : ''}>
                                <summary>Tùy chỉnh nâng cao</summary>
                                <div class="hp-disclosure-body">
                                    <div class="hp-video-prep-row">
                                        <label class="hp-field">
                                            <span class="hp-field-head"><span>Bắt đầu cắt (giây)</span></span>
                                            <input type="number" class="hp-input" id="hpPrepTrimStart" min="0" step="0.5" value="${escapeHtml(String(p.prepareTrimStart || 0))}" ${p.uploading ? 'disabled' : ''}>
                                        </label>
                                        <label class="hp-field">
                                            <span class="hp-field-head"><span>Độ dài đoạn (1–${maxTrimDur} giây)</span></span>
                                            <input type="number" class="hp-input" id="hpPrepTrimDuration" min="1" max="${maxTrimDur}" step="0.5" placeholder="Giữ nguyên" value="${escapeHtml(trimDurVal)}" ${p.uploading ? 'disabled' : ''}>
                                        </label>
                                    </div>
                                    <div class="hp-field">
                                        <span class="hp-field-head"><span>Cắt khung vật lý (tùy chọn)</span></span>
                                        <div class="hp-segmented">
                                            ${policy.aspects.map((a) => `<button type="button" class="${p.prepareAspect === a.id ? 'is-active' : ''}" data-prep-aspect="${escapeHtml(a.id)}" ${p.uploading ? 'disabled' : ''}>${escapeHtml(a.label)}</button>`).join('')}
                                        </div>
                                        <span class="hp-muted">Mặc định giữ nguyên tỷ lệ gốc và canh khung bằng CSS (không cắt tệp). Chỉ chọn tỷ lệ cắt khi cần đổi tỷ lệ nguồn.</span>
                                    </div>
                                </div>
                            </details>
                            ${stateHtml}
                        </div>
                    </div>`;
            } else {
                const thumbHtml = p.previewObjectUrl
                    ? `<img src="${escapeHtml(p.previewObjectUrl)}" alt="">`
                    : '';
                mainContent = `
                    <div class="hp-upload-preview-card">
                        <div class="hp-upload-preview-thumb">${thumbHtml}</div>
                        <div class="hp-upload-preview-meta">
                            <div class="hp-upload-preview-name">${escapeHtml(p.selectedFile.name)}</div>
                            <div class="hp-muted">${escapeHtml(formatFileSize(p.selectedFile.size))}</div>
                            ${stateHtml}
                            <div>
                                <button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" id="btnChooseAnotherUpload" ${p.uploading ? 'disabled' : ''}>Đổi ảnh khác</button>
                            </div>
                        </div>
                    </div>`;
            }
        } else {
            mainContent = `
                <div class="hp-upload-dropzone" id="hpUploadDropzone" role="button" tabindex="0" aria-label="${isVideo ? 'Chọn video MP4 từ thiết bị hoặc kéo thả vào đây' : 'Chọn ảnh từ thiết bị hoặc kéo thả vào đây'}">
                    <div class="hp-upload-dropzone-title">${isVideo ? 'Kéo thả video MP4 vào đây hoặc chọn từ thiết bị' : 'Kéo thả ảnh vào đây hoặc chọn từ thiết bị'}</div>
                    <div class="hp-upload-dropzone-hint">${
                        isVideo
                            ? `MP4 (H.264, không âm thanh) · Tải trực tiếp ≤ ${isMobileVideo ? '5 MB (1–12 giây)' : '10 MB (1–15 giây)'} · Hỗ trợ chuẩn hóa nguồn ≤ 50 MB`
                            : 'Hỗ trợ JPG, PNG, WEBP · Tối đa 10 MB · Lưu kho công khai, không tự động xuất bản'
                    }</div>
                    <button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" id="btnTriggerFileInput">${isVideo ? 'Chọn video từ máy' : 'Chọn ảnh từ máy'}</button>
                </div>`;
        }

        const acceptAttr = p.purpose === 'primary' && p.allowVideo
            ? (isVideo ? 'video/mp4,.mp4,image/jpeg,image/png,image/webp,.jpg,.jpeg,.png,.webp' : 'image/jpeg,image/png,image/webp,.jpg,.jpeg,.png,.webp,video/mp4,.mp4')
            : (isVideo ? 'video/mp4,.mp4' : 'image/jpeg,image/png,image/webp,.jpg,.jpeg,.png,.webp');
        body.innerHTML = `<div class="hp-upload-panel">
            ${buildPickerKindAndNoticeHtml()}
            ${specsBox}
            ${errorBanner}
            ${mainContent}
            <input type="file" id="hpUploadFileInput" accept="${acceptAttr}" hidden>
        </div>`;
        if (isVideo && p.selectedFile) bindUploadVideoPreviewEvents();
        syncPickerTabsAndFooter();
    }

    function bindUploadVideoPreviewEvents() {
        const videoEl = document.getElementById('hpUploadPreviewVideo');
        const stageEl = document.getElementById('hpUploadVideoStage');
        if (videoEl && typeof videoEl.addEventListener === 'function') {
            videoEl.addEventListener('loadedmetadata', () => {
                if (!state.picker.open || !state.picker.selectedFile) return;
                const w = Number(videoEl.videoWidth) || 0;
                const h = Number(videoEl.videoHeight) || 0;
                const dur = Number.isFinite(videoEl.duration) ? videoEl.duration : 0;
                if (w > 0 && h > 0) {
                    const prev = state.picker.videoMeta;
                    if (!prev || prev.width !== w || prev.height !== h || Math.abs((prev.duration || 0) - dur) > 0.1) {
                        state.picker.videoMeta = { width: w, height: h, duration: dur };
                        const policy = getActiveVideoPolicy();
                        if (dur > policy.maxDuration || !isNativeAspectCompatible(w, h, policy)) {
                            state.picker.advancedOpen = true;
                        }
                        renderUploadTab();
                    }
                }
            });
        }
        const advEl = document.getElementById('hpVideoAdvancedDisclosure');
        if (advEl && typeof advEl.addEventListener === 'function') {
            advEl.addEventListener('toggle', () => {
                state.picker.advancedOpen = Boolean(advEl.open);
            });
        }
        if (stageEl && videoEl && typeof stageEl.addEventListener === 'function') {
            let dragging = false, startX = 0, startY = 0, startFx = 50, startFy = 50;
            stageEl.addEventListener('pointerdown', (e) => {
                if (state.picker.uploading) return;
                const rect = stageEl.getBoundingClientRect ? stageEl.getBoundingClientRect() : null;
                if (rect && rect.height > 72 && (e.clientY - rect.top) > rect.height - 38) return;
                dragging = true;
                startX = e.clientX;
                startY = e.clientY;
                startFx = state.picker.prepareFocalX;
                startFy = state.picker.prepareFocalY;
                if (typeof stageEl.setPointerCapture === 'function') stageEl.setPointerCapture(e.pointerId);
            });
            stageEl.addEventListener('pointermove', (e) => {
                if (!dragging) return;
                const rect = stageEl.getBoundingClientRect ? stageEl.getBoundingClientRect() : null;
                if (!rect || !rect.width || !rect.height) return;
                const nextX = clampPct(startFx - ((e.clientX - startX) / rect.width) * 100);
                const nextY = clampPct(startFy - ((e.clientY - startY) / rect.height) * 100);
                state.picker.prepareFocalX = nextX;
                state.picker.prepareFocalY = nextY;
                state.picker.prepareFramingTouched = true;
                videoEl.style.objectPosition = `${nextX}% ${nextY}%`;
                const rx = document.getElementById('hpPrepFocalX');
                const ry = document.getElementById('hpPrepFocalY');
                const vx = document.getElementById('hpPrepFocalXVal');
                const vy = document.getElementById('hpPrepFocalYVal');
                if (rx) rx.value = String(nextX);
                if (ry) ry.value = String(nextY);
                if (vx) vx.textContent = nextX + '%';
                if (vy) vy.textContent = nextY + '%';
            });
            const end = () => { dragging = false; };
            stageEl.addEventListener('pointerup', end);
            stageEl.addEventListener('pointercancel', end);
        }
    }

    function selectUploadFile(file) {
        if (state.picker.uploading || state.picker.resolvingPoster) return;
        const mime = String((file && file.type) || '').trim().toLowerCase();
        const fname = String((file && file.name) || '').trim();
        const dotIdx = fname.lastIndexOf('.');
        const ext = dotIdx >= 0 && dotIdx < fname.length - 1 ? fname.slice(dotIdx + 1).toLowerCase() : '';
        const isMobileSlot = state.picker.slot === 'MOBILE_IMAGE' || state.picker.slot === 'MOBILE_VIDEO';
        const looksLikeMp4 = mime === 'video/mp4' || ext === 'mp4';
        const looksLikeImage = ALLOWED_UPLOAD_MIMES.has(mime) || ALLOWED_UPLOAD_EXTS.has(ext);

        if (state.picker.purpose === 'primary') {
            if (looksLikeMp4) {
                if (!state.picker.allowVideo) {
                    revokeUploadPreviewUrl();
                    state.picker.selectedFile = null;
                    state.picker.uploadPhase = 'error';
                    state.picker.uploadErrorKind = 'validation';
                    state.picker.uploadError = `Phân cảnh này không hỗ trợ video nền trên ${isMobileSlot ? 'Mobile' : 'Desktop'}. Vui lòng chọn ảnh JPG, PNG hoặc WEBP.`;
                    renderUploadTab();
                    return;
                }
                state.picker.mediaKind = 'VIDEO';
                state.picker.slot = isMobileSlot ? 'MOBILE_VIDEO' : 'DESKTOP_VIDEO';
            } else if (looksLikeImage && state.picker.mediaKind === 'VIDEO') {
                state.picker.mediaKind = 'IMAGE';
                state.picker.slot = isMobileSlot ? 'MOBILE_IMAGE' : 'DESKTOP_IMAGE';
            }
        }

        state.picker.uploadPhase = 'validating';
        state.picker.uploadError = null;
        state.picker.uploadErrorKind = null;
        state.picker.videoMeta = null;
        state.picker.serverDiagnostics = null;
        state.picker.advancedOpen = false;
        state.picker.activePreparing = false;
        state.picker.prepareAspect = 'NATIVE';
        state.picker.prepareFramingTouched = false;
        state.picker.prepareTrimStart = 0;
        state.picker.prepareTrimDuration = null;
        syncPickerTabsAndFooter();

        const validationError = validateUploadFile(file);
        revokeUploadPreviewUrl();
        if (validationError) {
            state.picker.selectedFile = null;
            state.picker.uploadPhase = 'error';
            state.picker.uploadError = validationError;
            state.picker.uploadErrorKind = 'validation';
            renderUploadTab();
            return;
        }
        state.picker.selectedFile = file;
        state.picker.uploadPhase = 'idle';
        state.picker.uploadProgress = null;
        state.picker.uploadError = null;
        state.picker.uploadErrorKind = null;
        if (typeof URL !== 'undefined' && typeof URL.createObjectURL === 'function') {
            try { state.picker.previewObjectUrl = URL.createObjectURL(file); } catch (_err) { state.picker.previewObjectUrl = null; }
        }
        renderUploadTab();
    }

    function sendUploadMultipart(file, extraFields, endpointPath, onPhaseChange) {
        const url = API_BASE + endpointPath;
        const buildFormData = () => {
            const formData = new FormData();
            formData.append('file', file);
            if (extraFields) {
                Object.keys(extraFields).forEach((k) => {
                    if (extraFields[k] !== undefined && extraFields[k] !== null) {
                        formData.append(k, String(extraFields[k]));
                    }
                });
            }
            return formData;
        };

        if (typeof window.XMLHttpRequest === 'function') {
            return new Promise((resolve, reject) => {
                const xhr = new window.XMLHttpRequest();
                state.picker.activeXhr = xhr;
                xhr.open('POST', url, true);
                xhr.setRequestHeader('Accept', 'application/json');
                if (CSRF_TOKEN) xhr.setRequestHeader(CSRF_HEADER, CSRF_TOKEN);
                if (xhr.upload && typeof onPhaseChange === 'function') {
                    xhr.upload.onprogress = (ev) => {
                        if (ev && ev.lengthComputable && ev.total > 0) {
                            const pct = Math.max(0, Math.min(100, Math.round((ev.loaded / ev.total) * 100)));
                            if (ev.loaded >= ev.total || pct >= 100) {
                                onPhaseChange('processing', null);
                            } else {
                                onPhaseChange('uploading', pct);
                            }
                        } else {
                            onPhaseChange('uploading', null);
                        }
                    };
                    xhr.upload.onload = () => {
                        onPhaseChange('processing', null);
                    };
                }
                xhr.onload = () => {
                    state.picker.activeXhr = null;
                    let data = null;
                    try { data = JSON.parse(xhr.responseText || 'null'); } catch (_e) {}
                    if (xhr.status >= 200 && xhr.status < 300 && data && data.assetId) {
                        resolve(data);
                    } else {
                        const err = new Error(formatUploadErrorMessage(xhr.status, data));
                        err.status = xhr.status;
                        err.payload = data;
                        reject(err);
                    }
                };
                xhr.onerror = () => {
                    state.picker.activeXhr = null;
                    const err = new Error(formatUploadErrorMessage(0, null));
                    err.status = 0;
                    reject(err);
                };
                xhr.onabort = () => {
                    state.picker.activeXhr = null;
                    const err = new Error('ABORTED');
                    err.aborted = true;
                    reject(err);
                };
                xhr.send(buildFormData());
            });
        }
        const headers = { Accept: 'application/json' };
        if (CSRF_TOKEN) headers[CSRF_HEADER] = CSRF_TOKEN;
        return fetch(url, { method: 'POST', headers, body: buildFormData() }).then(async (res) => {
            const data = await res.json().catch(() => null);
            if (!res.ok || !data || !data.assetId) {
                const err = new Error(formatUploadErrorMessage(res.status, data));
                err.status = res.status;
                err.payload = data;
                throw err;
            }
            return data;
        });
    }

    function applySelectedMediaToSlot(cfg, slot, candidate, options) {
        if (!cfg || !candidate) return;
        const opts = options || {};
        const purpose = opts.purpose || 'primary';
        const sceneKey = opts.sceneKey || cfg.sceneIdKey || state.activeSceneKey;
        const isMobile = slot === 'MOBILE_IMAGE' || slot === 'MOBILE_VIDEO';
        const device = isMobile ? 'mobile' : 'desktop';
        const errKey = `${sceneKey}:${device}`;
        // CLOSE06: Any explicit media mutation on this slot invalidates older in-flight poster responses
        // for this slot without cancelling independent Desktop/Mobile operations.
        bumpSlotBackgroundGen(sceneKey, device);

        if (slot === 'DESKTOP_IMAGE') {
            cfg.desktopImageAssetId = candidate.assetId;
            cfg.desktopImageVersionId = candidate.currentVersionId;
            cfg.desktopPosterProvenance = { source: 'MANUAL', sourceVideoAssetId: null, sourceVideoVersionId: null, timestampMs: null };
            delete state.posterErrors[errKey];
            if (purpose === 'primary' && cfg.desktopVideoEnabled) {
                stopEditorVideoPreview();
                cfg.desktopVideoEnabled = false;
                cfg.desktopVideoAssetId = null;
                cfg.desktopVideoVersionId = null;
            }
        } else if (slot === 'MOBILE_IMAGE') {
            cfg.mobileImageAssetId = candidate.assetId;
            cfg.mobileImageVersionId = candidate.currentVersionId;
            cfg.mobilePosterProvenance = { source: 'MANUAL', sourceVideoAssetId: null, sourceVideoVersionId: null, timestampMs: null };
            delete state.posterErrors[errKey];
            if (purpose === 'primary' && cfg.mobileVideoEnabled) {
                stopEditorVideoPreview();
                cfg.mobileVideoEnabled = false;
                cfg.mobileVideoAssetId = null;
                cfg.mobileVideoVersionId = null;
            }
        } else if (slot === 'DESKTOP_VIDEO') {
            stopEditorVideoPreview();
            cfg.desktopVideoEnabled = true;
            cfg.desktopVideoAssetId = candidate.assetId;
            cfg.desktopVideoVersionId = candidate.currentVersionId;
            if (opts.generatedPoster && opts.generatedPoster.assetId) {
                const cleanPoster = registerMediaRecord(opts.generatedPoster) || opts.generatedPoster;
                if (isEligibleHomepageImageRecord(cleanPoster)) {
                    cfg.desktopImageAssetId = cleanPoster.assetId;
                    cfg.desktopImageVersionId = cleanPoster.currentVersionId;
                    cfg.desktopPosterProvenance = opts.posterProvenance || {
                        source: 'AUTO_VIDEO_FRAME',
                        sourceVideoAssetId: candidate.assetId,
                        sourceVideoVersionId: candidate.currentVersionId,
                        timestampMs: null
                    };
                    delete state.posterErrors[errKey];
                } else {
                    state.posterErrors[errKey] = 'Ảnh chờ trả về không đủ điều kiện hiển thị công khai. Vui lòng thử tạo lại hoặc chọn ảnh thủ công.';
                }
            } else if (opts.posterError) {
                state.posterErrors[errKey] = opts.posterError;
            }
        } else if (slot === 'MOBILE_VIDEO') {
            stopEditorVideoPreview();
            cfg.mobileVideoEnabled = true;
            cfg.mobileVideoAssetId = candidate.assetId;
            cfg.mobileVideoVersionId = candidate.currentVersionId;
            if (opts.generatedPoster && opts.generatedPoster.assetId) {
                const cleanPoster = registerMediaRecord(opts.generatedPoster) || opts.generatedPoster;
                if (isEligibleHomepageImageRecord(cleanPoster)) {
                    cfg.mobileImageAssetId = cleanPoster.assetId;
                    cfg.mobileImageVersionId = cleanPoster.currentVersionId;
                    cfg.mobilePosterProvenance = opts.posterProvenance || {
                        source: 'AUTO_VIDEO_FRAME',
                        sourceVideoAssetId: candidate.assetId,
                        sourceVideoVersionId: candidate.currentVersionId,
                        timestampMs: null
                    };
                    delete state.posterErrors[errKey];
                } else {
                    state.posterErrors[errKey] = 'Ảnh chờ trả về không đủ điều kiện hiển thị công khai. Vui lòng thử tạo lại hoặc chọn ảnh thủ công.';
                }
            } else if (opts.posterError) {
                state.posterErrors[errKey] = opts.posterError;
            }
        }
    }

    async function requestStoredVideoPoster(sceneKey, device, videoAssetId, videoVersionId, explicitTimestampMs) {
        const dev = device === 'mobile' ? 'mobile' : 'desktop';
        const slotKey = `${sceneKey}:${dev}`;
        const originDraftEpoch = state.draftEpoch;
        const originSlotGen = bumpSlotBackgroundGen(sceneKey, dev);
        state.posterBusyKeys[slotKey] = true;
        delete state.posterErrors[slotKey];
        renderEditor();

        try {
            const result = await apiFetch('/media-video-poster', {
                method: 'POST',
                body: JSON.stringify({
                    videoAssetId,
                    videoVersionId,
                    timestampMs: explicitTimestampMs != null ? explicitTimestampMs : null
                })
            });
            // Safe metadata caching even if response arrives late
            const cachedPoster = (result && result.poster && result.poster.assetId)
                ? (registerMediaRecord(result.poster) || result.poster)
                : null;

            // CLOSE06 ownership fence: reject mutation if draft reloaded/restored, manual image replaced,
            // video changed/removed, scene deleted, or a newer request superseded this slot.
            if (originDraftEpoch !== state.draftEpoch) return null;
            if (originSlotGen !== getSlotBackgroundGen(sceneKey, dev)) return null;
            const cfg = state.workingScenes && state.workingScenes[sceneKey];
            if (!cfg) return null;
            const isMobile = dev === 'mobile';
            const curVideoId = isMobile ? cfg.mobileVideoAssetId : cfg.desktopVideoAssetId;
            const curVideoVerId = isMobile ? cfg.mobileVideoVersionId : cfg.desktopVideoVersionId;
            const curVideoEnabled = isMobile ? cfg.mobileVideoEnabled : cfg.desktopVideoEnabled;
            if (!curVideoEnabled || curVideoId !== videoAssetId || (videoVersionId && curVideoVerId !== videoVersionId)) {
                return null;
            }
            if (cachedPoster) {
                if (!isEligibleHomepageImageRecord(cachedPoster)) {
                    state.posterErrors[slotKey] = 'Ảnh chờ trả về không đủ điều kiện hiển thị công khai. Vui lòng chọn ảnh chờ thủ công.';
                    return null;
                }
                const truthfulProv = result.provenance || {
                    source: explicitTimestampMs != null ? 'EXPLICIT_VIDEO_FRAME' : 'AUTO_VIDEO_FRAME',
                    sourceVideoAssetId: videoAssetId,
                    sourceVideoVersionId: videoVersionId,
                    timestampMs: explicitTimestampMs != null ? explicitTimestampMs : null
                };
                if (isMobile) {
                    cfg.mobileImageAssetId = cachedPoster.assetId;
                    cfg.mobileImageVersionId = cachedPoster.currentVersionId;
                    cfg.mobilePosterProvenance = truthfulProv;
                } else {
                    cfg.desktopImageAssetId = cachedPoster.assetId;
                    cfg.desktopImageVersionId = cachedPoster.currentVersionId;
                    cfg.desktopPosterProvenance = truthfulProv;
                }
                delete state.posterErrors[slotKey];
                markDirty();
                showToast(explicitTimestampMs != null
                    ? 'Đã cập nhật khung hình ảnh chờ từ video.'
                    : (result.reusedExisting ? 'Đã tái sử dụng ảnh chờ (poster) sẵn có cho video này.' : 'Đã tạo và gắn ảnh chờ tự động từ video.'));
            }
            return result;
        } catch (err) {
            if (originDraftEpoch !== state.draftEpoch || originSlotGen !== getSlotBackgroundGen(sceneKey, dev)) {
                return null;
            }
            state.posterErrors[slotKey] = (err && err.message)
                ? err.message
                : 'Không thể tạo ảnh chờ tự động cho video này. Bạn có thể thử lại hoặc chọn ảnh chờ thủ công.';
            return null;
        } finally {
            if (originDraftEpoch === state.draftEpoch && originSlotGen === getSlotBackgroundGen(sceneKey, dev)) {
                delete state.posterBusyKeys[slotKey];
            }
            if (state.activeSceneKey === sceneKey) renderEditor();
        }
    }

    async function submitDirectMediaUpload() {
        if (!state.picker.selectedFile || state.picker.uploading) return;
        const isVideo = state.picker.mediaKind === 'VIDEO';
        const compliance = isVideo ? evaluateVideoCompliance(state.picker) : null;
        if (compliance && (compliance.unfixableReason || compliance.blockedOnUserChoice)) return;

        const file = state.picker.selectedFile;
        const originSceneKey = state.picker.sceneKey;
        const originSlot = state.picker.slot;
        const originPurpose = state.picker.purpose || 'primary';
        const isMobileSlot = originSlot === 'MOBILE_VIDEO' || originSlot === 'MOBILE_IMAGE';
        const originCfg = originSceneKey ? state.workingScenes[originSceneKey] : null;
        const needAutoPoster = isVideo && shouldAutoGeneratePosterForSlot(originCfg, isMobileSlot);
        const reqSeq = state.picker.requestSeq;
        const framingTouched = state.picker.prepareFramingTouched;
        const framingX = state.picker.prepareFocalX;
        const framingY = state.picker.prepareFocalY;
        const selectedAspect = state.picker.prepareAspect || 'NATIVE';
        const useDirectPrepare = Boolean(isVideo && compliance && compliance.needsPreparation);

        const buildPrepareFields = (aspectMode) => {
            const physicalCrop = Boolean(aspectMode && aspectMode !== 'NATIVE');
            const fields = {
                sceneKey: originSceneKey,
                slot: originSlot,
                confirmPrepare: 'true',
                aspectMode: physicalCrop ? aspectMode : 'NATIVE',
                focalX: physicalCrop ? framingX : 50,
                focalY: physicalCrop ? framingY : 50,
                trimStartSeconds: state.picker.prepareTrimStart || 0
            };
            if (state.picker.prepareTrimDuration != null && state.picker.prepareTrimDuration > 0) {
                fields.trimDurationSeconds = state.picker.prepareTrimDuration;
            }
            if (needAutoPoster) {
                fields.generatePoster = 'true';
            }
            return fields;
        };

        let usedPrepare = useDirectPrepare;
        let usedPhysicalCrop = Boolean(useDirectPrepare && selectedAspect !== 'NATIVE');

        state.picker.uploading = true;
        state.picker.activePreparing = useDirectPrepare;
        state.picker.uploadPhase = 'uploading';
        state.picker.uploadProgress = 0;
        state.picker.uploadError = null;
        renderUploadTab();

        try {
            let uploaded = null;
            const onProgress = (phase, pct) => {
                if (!state.picker.open || state.picker.requestSeq !== reqSeq) return;
                state.picker.uploadPhase = phase;
                state.picker.uploadProgress = pct;
                renderUploadTab();
            };

            if (useDirectPrepare) {
                uploaded = await sendUploadMultipart(file, buildPrepareFields(selectedAspect), '/media-prepare-video', onProgress);
            } else if (isVideo) {
                try {
                    const fastFields = { sceneKey: originSceneKey, slot: originSlot };
                    if (needAutoPoster) fastFields.generatePoster = 'true';
                    uploaded = await sendUploadMultipart(file, fastFields, '/media-upload-video', onProgress);
                } catch (fastErr) {
                    if (fastErr && fastErr.aborted) throw fastErr;
                    if (!state.picker.open || state.picker.requestSeq !== reqSeq || state.activeSceneKey !== originSceneKey) return;
                    const details = fastErr && fastErr.payload && fastErr.payload.details && typeof fastErr.payload.details === 'object'
                        ? fastErr.payload.details
                        : null;
                    if (fastErr && fastErr.status === 400 && details) {
                        state.picker.serverDiagnostics = details;
                        if (!state.picker.videoMeta && details.width > 0 && details.height > 0) {
                            state.picker.videoMeta = {
                                width: details.width,
                                height: details.height,
                                duration: Number(details.durationSeconds) || 0
                            };
                        }
                        if (details.autoPreparable === true) {
                            usedPrepare = true;
                            usedPhysicalCrop = false;
                            state.picker.activePreparing = true;
                            state.picker.uploadPhase = 'processing';
                            state.picker.uploadProgress = null;
                            renderUploadTab();
                            uploaded = await sendUploadMultipart(file, buildPrepareFields('NATIVE'), '/media-prepare-video', onProgress);
                        } else {
                            if (details.durationExceeded || details.nativeAspectCompatible === false) {
                                state.picker.advancedOpen = true;
                            }
                            throw fastErr;
                        }
                    } else {
                        throw fastErr;
                    }
                }
            } else {
                uploaded = await sendUploadMultipart(file, null, '/media-upload', onProgress);
            }

            // Stale upload isolation: ignore if modal closed, cancelled, or user switched scenes
            if (!state.picker.open || state.picker.requestSeq !== reqSeq || state.activeSceneKey !== originSceneKey) {
                return;
            }

            state.picker.uploadPhase = 'success';
            state.picker.uploadProgress = 100;
            syncPickerTabsAndFooter();

            const cfg = state.workingScenes[originSceneKey];
            if (cfg) {
                const cleanUploaded = registerMediaRecord(uploaded) || uploaded;
                applySelectedMediaToSlot(cfg, originSlot, cleanUploaded, {
                    purpose: originPurpose,
                    sceneKey: originSceneKey,
                    generatedPoster: uploaded && uploaded.generatedPoster ? uploaded.generatedPoster : null,
                    posterProvenance: uploaded && uploaded.posterProvenance ? uploaded.posterProvenance : null,
                    posterError: uploaded && uploaded.posterError ? uploaded.posterError : null
                });
                if (isVideo) {
                    if (usedPhysicalCrop) {
                        if (originSlot === 'MOBILE_VIDEO') { cfg.focalMobileX = 50; cfg.focalMobileY = 50; }
                        else { cfg.focalDesktopX = 50; cfg.focalDesktopY = 50; }
                    } else if (framingTouched) {
                        if (originSlot === 'MOBILE_VIDEO') { cfg.focalMobileX = framingX; cfg.focalMobileY = framingY; }
                        else { cfg.focalDesktopX = framingX; cfg.focalDesktopY = framingY; }
                    }
                }
                markDirty();
            }

            closeMediaPicker();
            renderEditor();
            if (isVideo && uploaded && uploaded.posterError) {
                showToast('Video đã tải lên, nhưng chưa tạo được ảnh chờ tự động — bạn có thể thử tạo lại poster.');
            } else if (isVideo && uploaded && uploaded.generatedPoster) {
                showToast(usedPrepare
                    ? 'Chuẩn hóa & tải lên thành công kèm ảnh chờ tự động.'
                    : 'Tải lên thành công: đã gắn video nền và ảnh chờ tự động.');
            } else {
                showToast(usedPrepare
                    ? 'Chuẩn hóa & tải lên thành công: đã gắn video nền vào bản chỉnh sửa.'
                    : (isVideo
                        ? 'Tải lên thành công: đã gắn video nền vào bản chỉnh sửa.'
                        : (originPurpose === 'poster-only'
                            ? 'Tải lên thành công: đã cập nhật ảnh chờ (poster).'
                            : 'Tải lên thành công: đã gắn ảnh nền vào bản chỉnh sửa.')));
            }
        } catch (err) {
            if (err && err.aborted) return;
            if (!state.picker.open || state.picker.requestSeq !== reqSeq) return;
            state.picker.uploading = false;
            state.picker.activePreparing = false;
            state.picker.uploadPhase = 'error';
            state.picker.uploadProgress = null;
            if (isVideo && err && err.payload && err.payload.details && typeof err.payload.details === 'object') {
                state.picker.serverDiagnostics = err.payload.details;
                if (!state.picker.videoMeta && err.payload.details.width > 0 && err.payload.details.height > 0) {
                    state.picker.videoMeta = {
                        width: err.payload.details.width,
                        height: err.payload.details.height,
                        duration: Number(err.payload.details.durationSeconds) || 0
                    };
                }
            }
            state.picker.uploadErrorKind = classifyUploadErrorKind(err && err.status, err && err.payload);
            state.picker.uploadError = formatUploadErrorMessage(err && err.status, err && err.payload);
            renderUploadTab();
        }
    }

    function renderLibraryTab() {
        const body = document.getElementById('hpMediaModalBody');
        if (!body) return;
        const p = state.picker;
        const isVideo = p.mediaKind === 'VIDEO';
        const headerHtml = buildPickerKindAndNoticeHtml();
        if (p.loadingLibrary && !p.candidates.length) {
            body.innerHTML = `${headerHtml}<div class="hp-loading-row">Đang tải thư viện Media…</div>`;
            syncPickerTabsAndFooter();
            return;
        }
        if (p.libraryError && !p.candidates.length) {
            body.innerHTML = `${headerHtml}<div class="hp-banner hp-banner--error">${escapeHtml(p.libraryError)}</div>`;
            syncPickerTabsAndFooter();
            return;
        }
        if (!p.candidates.length) {
            body.innerHTML = `${headerHtml}<div class="hp-loading-row">
                <div>${isVideo ? 'Chưa có video nền nào gắn thẻ "homepage.video".' : 'Chưa có tài sản Media nào gắn thẻ "homepage".'}</div>
                <div style="margin-top:10px;"><button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" data-picker-tab="upload">${isVideo ? 'Tải video từ thiết bị' : 'Tải ảnh từ thiết bị'}</button></div>
            </div>`;
            syncPickerTabsAndFooter();
            return;
        }
        const errorNotice = p.libraryError
            ? `<div class="hp-banner hp-banner--error" style="margin-bottom:10px;">${escapeHtml(p.libraryError)}</div>`
            : '';
        const loadMoreHtml = p.hasMore
            ? `<div class="hp-media-load-more"><button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" id="btnLoadMoreMedia" ${p.loadingLibrary ? 'disabled' : ''}>${p.loadingLibrary ? 'Đang tải thêm…' : 'Tải thêm tài sản'}</button></div>`
            : '';
        body.innerHTML = `${headerHtml}${errorNotice}<div class="hp-media-grid">${p.candidates.map((m) => `
            <div class="hp-media-card ${m.assetId === p.selectedId ? 'is-selected' : ''}" data-pick-media="${escapeHtml(m.assetId)}">
                <div class="hp-media-card-thumb">${
                    isVideo
                        ? `<div class="hp-media-card-video-badge"><span>MP4</span><span>${escapeHtml(formatFileSize(m.sizeBytes))}</span></div>`
                        : (m.thumbnailUrl ? `<img src="${escapeHtml(m.thumbnailUrl)}" alt="">` : '')
                }</div>
                <div class="hp-media-card-meta">
                    <strong>${escapeHtml(m.originalFilename || m.assetId.slice(0, 8))}</strong>
                    <span class="hp-muted">v${m.currentVersionNumber || 1}${isVideo && m.sizeBytes ? ' · ' + escapeHtml(formatFileSize(m.sizeBytes)) : ''}</span>
                    ${m.rightsStatus === 'REVOKED' ? '<span class="hp-pill hp-pill--danger">Đã thu hồi</span>' : ''}
                </div>
            </div>
        `).join('')}</div>${loadMoreHtml}`;
        syncPickerTabsAndFooter();
    }

    async function loadLibraryPage(append) {
        const reqSeq = state.picker.requestSeq;
        const isVideo = state.picker.mediaKind === 'VIDEO';
        state.picker.loadingLibrary = true;
        state.picker.libraryError = null;
        if (state.picker.tab === 'library') renderLibraryTab();

        const params = new URLSearchParams();
        params.set('tag', isVideo ? 'homepage.video' : 'homepage');
        params.set('mediaType', isVideo ? 'VIDEO' : 'IMAGE');
        params.set('limit', '24');
        params.set('paged', 'true');
        if (append && state.picker.upperBound && state.picker.nextAfterCreatedAt && state.picker.nextAfterAssetId) {
            params.set('upperBound', state.picker.upperBound);
            params.set('afterCreatedAt', state.picker.nextAfterCreatedAt);
            params.set('afterAssetId', state.picker.nextAfterAssetId);
        }

        try {
            const payload = await apiFetch('/media-candidates?' + params.toString(), { method: 'GET' });
            if (!state.picker.open || state.picker.requestSeq !== reqSeq) return;

            const isPagedObj = payload && !Array.isArray(payload) && Array.isArray(payload.items);
            const items = isPagedObj ? payload.items : (Array.isArray(payload) ? payload : []);
            state.picker.candidates = append ? state.picker.candidates.concat(items) : items;
            state.picker.hasMore = isPagedObj ? Boolean(payload.hasMore) : false;
            state.picker.upperBound = isPagedObj ? (payload.upperBound || null) : null;
            state.picker.nextAfterCreatedAt = isPagedObj ? (payload.nextAfterCreatedAt || null) : null;
            state.picker.nextAfterAssetId = isPagedObj ? (payload.nextAfterAssetId || null) : null;
            state.picker.libraryLoaded = true;
            state.picker.loadingLibrary = false;
            if (state.picker.tab === 'library') renderLibraryTab();
        } catch (err) {
            if (!state.picker.open || state.picker.requestSeq !== reqSeq) return;
            state.picker.loadingLibrary = false;
            state.picker.libraryError = formatPickerErrorMessage(err);
            if (state.picker.tab === 'library') renderLibraryTab();
        }
    }

    function switchPickerTab(tab) {
        if (tab !== 'upload' && tab !== 'library') return;
        if (state.picker.uploading || state.picker.resolvingPoster) return;
        state.picker.tab = tab;
        if (tab === 'upload') {
            renderUploadTab();
        } else {
            if (!state.picker.libraryLoaded && !state.picker.loadingLibrary) {
                loadLibraryPage(false);
            } else {
                renderLibraryTab();
            }
        }
    }

    function switchPickerMediaKind(kind) {
        if (kind !== 'IMAGE' && kind !== 'VIDEO') return;
        if (state.picker.uploading || state.picker.resolvingPoster) return;
        if (kind === 'VIDEO' && !state.picker.allowVideo) return;
        if (state.picker.mediaKind === kind) return;
        const isMobile = state.picker.slot === 'MOBILE_IMAGE' || state.picker.slot === 'MOBILE_VIDEO';
        revokeUploadPreviewUrl();
        state.picker.mediaKind = kind;
        state.picker.slot = isMobile ? (kind === 'VIDEO' ? 'MOBILE_VIDEO' : 'MOBILE_IMAGE') : (kind === 'VIDEO' ? 'DESKTOP_VIDEO' : 'DESKTOP_IMAGE');
        state.picker.selectedFile = null;
        state.picker.selectedId = null;
        state.picker.candidates = [];
        state.picker.loadingLibrary = false;
        state.picker.libraryLoaded = false;
        state.picker.libraryError = null;
        state.picker.hasMore = false;
        state.picker.upperBound = null;
        state.picker.nextAfterCreatedAt = null;
        state.picker.nextAfterAssetId = null;
        state.picker.uploadError = null;
        state.picker.uploadErrorKind = null;
        state.picker.uploadPhase = 'idle';
        state.picker.videoMeta = null;
        state.picker.serverDiagnostics = null;
        state.picker.advancedOpen = false;
        state.picker.prepareAspect = 'NATIVE';
        state.picker.prepareTrimStart = 0;
        state.picker.prepareTrimDuration = null;
        state.picker.requestSeq += 1;
        if (state.picker.tab === 'library') {
            loadLibraryPage(false);
        } else {
            renderUploadTab();
        }
    }

    function openUnifiedBackgroundPicker(purpose) {
        const key = state.activeSceneKey;
        if (!key || !state.workingScenes || !state.workingScenes[key]) return;
        const cfg = state.workingScenes[key];
        const meta = getSceneMeta(key, cfg);
        const isMobile = state.device === 'mobile';
        const supportsVideo = isMobile ? meta.supportsMobileVideo : meta.supportsDesktopVideo;
        const effectivePurpose = purpose === 'poster-only' ? 'poster-only' : 'primary';
        const videoActive = supportsVideo && Boolean(isMobile ? (cfg.mobileVideoEnabled && cfg.mobileVideoAssetId) : (cfg.desktopVideoEnabled && cfg.desktopVideoAssetId));
        const initialKind = (effectivePurpose === 'primary' && videoActive) ? 'VIDEO' : 'IMAGE';
        const slot = isMobile
            ? (initialKind === 'VIDEO' ? 'MOBILE_VIDEO' : 'MOBILE_IMAGE')
            : (initialKind === 'VIDEO' ? 'DESKTOP_VIDEO' : 'DESKTOP_IMAGE');
        openMediaPicker(slot, { purpose: effectivePurpose, allowVideo: effectivePurpose === 'primary' && supportsVideo });
    }

    function openMediaPicker(slot, options) {
        const opts = options || {};
        const isVideo = slot === 'DESKTOP_VIDEO' || slot === 'MOBILE_VIDEO';
        const isMobile = slot === 'MOBILE_VIDEO' || slot === 'MOBILE_IMAGE';
        const cfg = state.activeSceneKey ? state.workingScenes[state.activeSceneKey] : null;
        const meta = state.activeSceneKey ? getSceneMeta(state.activeSceneKey, cfg) : null;
        const supportsVideo = meta ? (isMobile ? meta.supportsMobileVideo : meta.supportsDesktopVideo) : false;
        const purpose = opts.purpose || 'primary';
        const allowVideo = opts.allowVideo !== undefined ? Boolean(opts.allowVideo) : (purpose === 'primary' && supportsVideo);
        let currentAssetId = null;
        if (cfg) {
            if (slot === 'DESKTOP_IMAGE') currentAssetId = cfg.desktopImageAssetId;
            else if (slot === 'MOBILE_IMAGE') currentAssetId = cfg.mobileImageAssetId;
            else if (slot === 'DESKTOP_VIDEO') currentAssetId = cfg.desktopVideoEnabled ? cfg.desktopVideoAssetId : null;
            else if (slot === 'MOBILE_VIDEO') currentAssetId = cfg.mobileVideoEnabled ? cfg.mobileVideoAssetId : null;
        }
        const initialTab = currentAssetId ? 'library' : 'upload';

        revokeUploadPreviewUrl();
        const reqSeq = (state.picker.requestSeq || 0) + 1;
        state.picker = {
            open: true,
            tab: initialTab,
            sceneKey: state.activeSceneKey,
            slot,
            purpose,
            allowVideo,
            mediaKind: isVideo ? 'VIDEO' : 'IMAGE',
            candidates: [],
            selectedId: null,
            hasMore: false,
            upperBound: null,
            nextAfterCreatedAt: null,
            nextAfterAssetId: null,
            loadingLibrary: false,
            libraryLoaded: false,
            libraryError: null,
            resolvingPoster: false,
            selectedFile: null,
            previewObjectUrl: null,
            uploading: false,
            uploadPhase: 'idle',
            uploadProgress: null,
            uploadError: null,
            uploadErrorKind: null,
            videoMeta: null,
            serverDiagnostics: null,
            advancedOpen: false,
            activePreparing: false,
            prepareAspect: 'NATIVE',
            prepareFocalX: cfg ? (isMobile ? cfg.focalMobileX : cfg.focalDesktopX) : 50,
            prepareFocalY: cfg ? (isMobile ? cfg.focalMobileY : cfg.focalDesktopY) : 50,
            prepareFramingTouched: false,
            prepareTrimStart: 0,
            prepareTrimDuration: null,
            activeXhr: null,
            requestSeq: reqSeq
        };

        const modal = document.getElementById('hpMediaModal');
        if (modal) modal.hidden = false;
        if (initialTab === 'upload') {
            renderUploadTab();
        } else {
            loadLibraryPage(false);
        }
    }

    function openPreviewModal(initialSource, revisionId) {
        state.preview.revisionId = revisionId || null;
        if (revisionId) {
            state.preview.source = 'revision';
        } else if (initialSource) {
            state.preview.source = initialSource;
        } else {
            // ADM-F08: Never silently show saved draft when unsaved working changes exist
            state.preview.source = state.dirty ? 'working' : 'draft';
        }
        const btnWorking = document.getElementById('btnPreviewSourceWorking');
        if (btnWorking) btnWorking.hidden = !state.dirty;

        document.querySelectorAll('[data-preview-source]').forEach((b) => {
            b.classList.toggle('is-active', b.dataset.previewSource === state.preview.source);
        });
        document.getElementById('hpPreviewModal').hidden = false;
        syncPreviewFrame();
    }

    /**
     * ADM-F09: Renders preview iframe at exact logical dimensions (1280×800, 1280×720, 834×1024, 390×844, 375×667)
     * and scales visually to fit #hpPreviewStage via CSS transform: scale(...).
     * ADM-F08: Submits CSRF-protected POST form when previewing unsaved working state.
     */
    function syncPreviewFrame() {
        const vpSpec = geom.LOGICAL_VIEWPORTS[state.preview.device] || geom.LOGICAL_VIEWPORTS['desktop-16-10'];
        const stage = document.getElementById('hpPreviewStage');
        const shell = document.getElementById('hpPreviewFrameShell');
        const iframe = document.getElementById('hpPreviewIframe');
        if (!stage || !shell || !iframe) return;

        const availW = Math.max(320, stage.clientWidth - 32);
        const availH = Math.max(320, stage.clientHeight - 32);
        const scale = geom.computeVisualScale(vpSpec.width, vpSpec.height, availW, availH);

        iframe.style.width = vpSpec.width + 'px';
        iframe.style.height = vpSpec.height + 'px';
        iframe.style.transform = `scale(${scale})`;
        shell.style.width = Math.round(vpSpec.width * scale) + 'px';
        shell.style.height = Math.round(vpSpec.height * scale) + 'px';

        if (state.preview.source === 'working') {
            const form = document.getElementById('hpWorkingPreviewForm');
            const payloadInput = document.getElementById('hpWorkingPreviewPayload');
            const themeInput = document.getElementById('hpWorkingPreviewTheme');
            if (form && payloadInput && themeInput) {
                payloadInput.value = JSON.stringify({ orderedScenes: buildOrderedScenesPayload() });
                themeInput.value = state.preview.theme;
                form.submit();
                return;
            }
        }

        const params = new URLSearchParams();
        params.set('theme', state.preview.theme);
        if (state.preview.revisionId) {
            params.set('revisionId', state.preview.revisionId);
        } else {
            params.set('source', state.preview.source === 'published' ? 'published' : 'draft');
        }
        iframe.src = `${PREVIEW_URL}?${params.toString()}`;
    }

    function openHistoryDrawer() {
        const host = document.getElementById('hpHistoryBody');
        const list = state.server?.history || [];
        host.innerHTML = list.length ? list.map((rev) => `
            <div style="padding:12px;border:1px solid var(--border,#e8e9ed);border-radius:10px;display:flex;justify-content:space-between;align-items:center;gap:10px;">
                <div>
                    <strong>Phiên bản #${rev.revisionNumber}</strong>
                    <span class="hp-pill ${rev.status === 'PUBLISHED' ? 'hp-pill--live' : 'hp-pill--neutral'}">${rev.status === 'PUBLISHED' ? 'Đang xuất bản' : 'Đã lưu'}</span>
                    ${rev.changeNote ? `<div class="hp-muted" style="margin-top:4px;">${escapeHtml(rev.changeNote)}</div>` : ''}
                </div>
                <div style="display:flex;gap:6px;">
                    <button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-preview-rev="${escapeHtml(rev.revisionId)}">Xem</button>
                    <button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" data-restore-rev="${escapeHtml(rev.revisionId)}">Nạp vào nháp</button>
                </div>
            </div>
        `).join('') : '<div class="hp-muted">Chưa có lịch sử phiên bản đã xuất bản.</div>';

        document.getElementById('hpHistoryBackdrop').hidden = false;
        document.getElementById('hpHistoryDrawer').hidden = false;
    }

    function openPublishModal() {
        const blockers = state.server?.publishValidation?.blockers || [];
        const body = document.getElementById('hpPublishBody');
        const confirmBtn = document.getElementById('btnConfirmPublish');
        if (state.dirty) {
            body.innerHTML = '<div class="hp-banner hp-banner--error">Bạn có thay đổi chưa lưu. Hãy lưu bản nháp trước khi xuất bản.</div>';
            confirmBtn.disabled = true;
        } else if (blockers.length) {
            body.innerHTML = `<div class="hp-banner hp-banner--error"><div><strong>Không thể xuất bản (${blockers.length} vấn đề):</strong><ul style="margin:6px 0 0 18px;">${blockers.map((b) => `<li>${escapeHtml(b.message)}</li>`).join('')}</ul></div></div>`;
            confirmBtn.disabled = true;
        } else {
            body.innerHTML = `
                <label class="hp-field">
                    <span class="hp-field-head"><span>Ghi chú phiên bản (tùy chọn)</span></span>
                    <input type="text" class="hp-input" id="hpPublishNote" maxlength="140" placeholder="Ví dụ: Cập nhật ảnh nền Hero">
                </label>
            `;
            confirmBtn.disabled = false;
        }
        document.getElementById('hpPublishModal').hidden = false;
    }

    // Event delegation
    document.addEventListener('click', async (e) => {
        const t = e.target.closest('button, [data-pick-media], [data-close-modal], #hpUploadDropzone');
        if (!t) return;

        if (t.dataset.editScene) { openEditor(t.dataset.editScene); return; }
        if (t.id === 'btnOpenAddScene') { openAddSceneModal(); return; }
        if (t.id === 'btnCloseAddSceneModal' || t.id === 'btnCancelAddScene' || t.dataset.closeModal === 'add-scene') {
            document.getElementById('hpAddSceneModal').hidden = true; return;
        }
        if (t.id === 'btnConfirmAddScene') { createCustomSceneFromModal(); return; }
        if (t.dataset.duplicateScene) { duplicateCustomScene(t.dataset.duplicateScene); return; }
        if (t.dataset.toggleScene) { toggleCustomSceneEnabled(t.dataset.toggleScene); return; }
        if (t.dataset.deleteScene) { openDeleteSceneModal(t.dataset.deleteScene); return; }
        if (t.id === 'btnCloseDeleteSceneModal' || t.id === 'btnCancelDeleteScene' || t.dataset.closeModal === 'delete-scene') {
            state.pendingDeleteSceneKey = null;
            document.getElementById('hpDeleteSceneModal').hidden = true; return;
        }
        if (t.id === 'btnConfirmDeleteScene') { confirmDeleteCustomScene(); return; }
        if (t.dataset.moveScene) {
            const curIdx = state.workingOrder.indexOf(t.dataset.moveScene);
            const dir = Number(t.dataset.moveDir) || 0;
            if (curIdx >= 1 && dir !== 0) moveCustomSceneToIndex(t.dataset.moveScene, curIdx + dir);
            return;
        }
        if (t.id === 'btnCloseEditor') { closeEditor(); return; }
        if (t.id === 'btnSaveDraft' || t.id === 'btnEditorSaveDraft') { await saveDraft(); return; }
        if (t.id === 'btnOpenPreview') { openPreviewModal(null, null); return; }
        if (t.id === 'btnEditorPreview') {
            state.preview.theme = state.editorTheme === 'dark' ? 'dark' : 'light';
            document.querySelectorAll('[data-preview-theme]').forEach((b) => {
                b.classList.toggle('is-active', b.dataset.previewTheme === state.preview.theme);
            });
            openPreviewModal(null, null);
            return;
        }
        if (t.dataset.previewRev) { openPreviewModal('revision', t.dataset.previewRev); return; }
        if (t.id === 'btnClosePreviewModal' || t.dataset.closeModal === 'preview') {
            document.getElementById('hpPreviewModal').hidden = true;
            const iframe = document.getElementById('hpPreviewIframe');
            if (iframe) {
                try {
                    if (iframe.contentWindow && iframe.contentWindow.__klHome && typeof iframe.contentWindow.__klHome.destroy === 'function') {
                        iframe.contentWindow.__klHome.destroy();
                    }
                } catch (_err) {}
                iframe.src = 'about:blank';
            }
            return;
        }
        if (t.id === 'btnOpenHistory') { openHistoryDrawer(); return; }
        if (t.id === 'btnCloseHistory') { document.getElementById('hpHistoryBackdrop').hidden = true; document.getElementById('hpHistoryDrawer').hidden = true; return; }
        if (t.id === 'btnOpenPublish') { openPublishModal(); return; }
        if (t.id === 'btnClosePublishModal' || t.id === 'btnCancelPublish' || t.dataset.closeModal === 'publish') { document.getElementById('hpPublishModal').hidden = true; return; }
        if (t.id === 'btnCloseMediaModal' || t.id === 'btnCancelMediaPick' || t.dataset.closeModal === 'media') { closeMediaPicker(); return; }
        if (t.id === 'btnToggleEditorVideoPreview') {
            if (state.editorVideoPreviewActive) stopEditorVideoPreview();
            else state.editorVideoPreviewActive = true;
            renderEditor();
            return;
        }

        if (t.dataset.edDevice) { stopEditorVideoPreview(); cancelEditorTextMotion(); state.device = t.dataset.edDevice; renderEditor(); return; }
        if (t.dataset.edTheme) {
            state.editorTheme = t.dataset.edTheme === 'dark' ? 'dark' : 'light';
            renderEditor();
            return;
        }
        if (t.dataset.edTab && state.activeSceneKey) {
            const nextTab = t.dataset.edTab;
            const cfg = state.workingScenes[state.activeSceneKey];
            const meta = getSceneMeta(state.activeSceneKey, cfg);
            state.editorTab = (nextTab === 'text' && !meta.supportsContentPos) ? 'background' : nextTab;
            if (state.editorTab === 'text' && meta.supportsContentPos) {
                state.mode = 'content';
            } else if (state.editorTab === 'background') {
                state.mode = 'image';
            }
            renderEditor();
            return;
        }
        if (t.dataset.edMode) { cancelEditorTextMotion(); state.mode = t.dataset.edMode; renderEditor(); return; }
        if (t.dataset.edVp) {
            cancelEditorTextMotion();
            if (state.device === 'mobile') state.editorMobileViewport = t.dataset.edVp;
            else state.editorDesktopViewport = t.dataset.edVp;
            renderEditor(); return;
        }
        if (t.id === 'btnPreviewTextMotion' && state.activeSceneKey && textMotion) {
            const cfg = state.workingScenes[state.activeSceneKey];
            const meta = getSceneMeta(state.activeSceneKey, cfg);
            const grp = document.getElementById('hpContentGroup');
            const isMobile = state.device === 'mobile';
            const rawMotion = isMobile ? cfg.motionMobile : cfg.motionDesktop;
            const res = textMotion.preview(grp, rawMotion, {
                isCustomScene: meta.isCustom,
                sceneKey: state.activeSceneKey,
                mode: state.device
            });
            if (res && res.reason === 'reduced-motion') {
                showToast('Thiết bị đang bật chế độ Giảm chuyển động (Reduced Motion).');
            }
            return;
        }
        if (t.dataset.resetMotion && state.activeSceneKey) {
            cancelEditorTextMotion();
            const cfg = state.workingScenes[state.activeSceneKey];
            const meta = getSceneMeta(state.activeSceneKey, cfg);
            const resetVal = meta.isCustom
                ? { preset: 'FADE_UP', durationMs: 1000, delayMs: 0, distancePx: 32, easing: 'EASE_OUT', replayMode: 'EVERY_ENTRY' }
                : null;
            if (state.device === 'mobile') cfg.motionMobile = resetVal;
            else cfg.motionDesktop = resetVal;
            markDirty();
            renderEditor();
            return;
        }
        if (t.id === 'btnToggleSnap') { state.snapEnabled = !state.snapEnabled; renderEditor(); return; }

        if (t.dataset.openBgPicker) { openUnifiedBackgroundPicker(t.dataset.openBgPicker); return; }
        if (t.dataset.openPicker) { openMediaPicker(t.dataset.openPicker); return; }
        if (t.dataset.pickerKind) { switchPickerMediaKind(t.dataset.pickerKind); return; }
        if (t.dataset.pickerTab) { switchPickerTab(t.dataset.pickerTab); return; }
        if (t.id === 'btnRetryVideoPoster' && state.activeSceneKey) {
            const cfg = state.workingScenes[state.activeSceneKey];
            const isMobile = state.device === 'mobile';
            const vidId = isMobile ? cfg?.mobileVideoAssetId : cfg?.desktopVideoAssetId;
            const vidVerId = isMobile ? cfg?.mobileVideoVersionId : cfg?.desktopVideoVersionId;
            if (vidId) {
                await requestStoredVideoPoster(state.activeSceneKey, state.device, vidId, vidVerId, null);
            }
            return;
        }
        if (t.id === 'btnApplyPosterFrame' && state.activeSceneKey) {
            const cfg = state.workingScenes[state.activeSceneKey];
            const isMobile = state.device === 'mobile';
            const vidId = isMobile ? cfg?.mobileVideoAssetId : cfg?.desktopVideoAssetId;
            const vidVerId = isMobile ? cfg?.mobileVideoVersionId : cfg?.desktopVideoVersionId;
            const tsInput = document.getElementById('hpPosterTimestampSec');
            const sec = tsInput ? Number(tsInput.value) : 1;
            const tsMs = Number.isFinite(sec) && sec >= 0 ? Math.round(sec * 1000) : 1000;
            if (vidId) {
                await requestStoredVideoPoster(state.activeSceneKey, state.device, vidId, vidVerId, tsMs);
            }
            return;
        }
        if (t.id === 'btnTriggerFileInput' || t.id === 'btnChooseAnotherUpload' || t.id === 'hpUploadDropzone') {
            const input = document.getElementById('hpUploadFileInput');
            if (input && !state.picker.uploading) input.click();
            return;
        }
        if (t.dataset.prepAspect && state.picker.open && state.picker.mediaKind === 'VIDEO' && !state.picker.uploading) {
            state.picker.prepareAspect = t.dataset.prepAspect;
            state.picker.advancedOpen = true;
            state.picker.uploadPhase = 'idle';
            renderUploadTab();
            return;
        }
        if (t.id === 'btnResetPrepFraming' && state.picker.open && state.picker.mediaKind === 'VIDEO' && !state.picker.uploading) {
            state.picker.prepareAspect = 'NATIVE';
            state.picker.prepareFocalX = 50;
            state.picker.prepareFocalY = 50;
            state.picker.prepareFramingTouched = true;
            renderUploadTab();
            return;
        }
        if (t.id === 'btnLoadMoreMedia') {
            if (!state.picker.loadingLibrary && state.picker.hasMore) loadLibraryPage(true);
            return;
        }
        if (t.dataset.clearBg === 'device' && state.activeSceneKey) {
            const cfg = state.workingScenes[state.activeSceneKey];
            const isMobile = state.device === 'mobile';
            stopEditorVideoPreview();
            if (isMobile) {
                cfg.mobileImageAssetId = null; cfg.mobileImageVersionId = null; cfg.mobilePosterProvenance = null;
                cfg.mobileVideoEnabled = false; cfg.mobileVideoAssetId = null; cfg.mobileVideoVersionId = null;
                bumpSlotBackgroundGen(state.activeSceneKey, 'mobile');
                delete state.posterErrors[`${state.activeSceneKey}:mobile`];
                delete state.posterBusyKeys[`${state.activeSceneKey}:mobile`];
            } else {
                cfg.desktopImageAssetId = null; cfg.desktopImageVersionId = null; cfg.desktopPosterProvenance = null;
                cfg.desktopVideoEnabled = false; cfg.desktopVideoAssetId = null; cfg.desktopVideoVersionId = null;
                bumpSlotBackgroundGen(state.activeSceneKey, 'desktop');
                delete state.posterErrors[`${state.activeSceneKey}:desktop`];
                delete state.posterBusyKeys[`${state.activeSceneKey}:desktop`];
            }
            markDirty();
            renderEditor();
            showToast(`Đã gỡ nền ${isMobile ? 'Mobile' : 'Desktop'} khỏi phân cảnh (tệp gốc vẫn còn trong Thư viện Media).`);
            return;
        }
        if (t.dataset.clearSlot && state.activeSceneKey) {
            const cfg = state.workingScenes[state.activeSceneKey];
            if (t.dataset.clearSlot === 'DESKTOP_IMAGE') {
                cfg.desktopImageAssetId = null; cfg.desktopImageVersionId = null; cfg.desktopPosterProvenance = null;
                bumpSlotBackgroundGen(state.activeSceneKey, 'desktop');
                delete state.posterErrors[`${state.activeSceneKey}:desktop`];
                delete state.posterBusyKeys[`${state.activeSceneKey}:desktop`];
            } else if (t.dataset.clearSlot === 'MOBILE_IMAGE') {
                cfg.mobileImageAssetId = null; cfg.mobileImageVersionId = null; cfg.mobilePosterProvenance = null;
                bumpSlotBackgroundGen(state.activeSceneKey, 'mobile');
                delete state.posterErrors[`${state.activeSceneKey}:mobile`];
                delete state.posterBusyKeys[`${state.activeSceneKey}:mobile`];
            } else if (t.dataset.clearSlot === 'DESKTOP_VIDEO') {
                stopEditorVideoPreview(); cfg.desktopVideoEnabled = false; cfg.desktopVideoAssetId = null; cfg.desktopVideoVersionId = null;
                bumpSlotBackgroundGen(state.activeSceneKey, 'desktop');
                delete state.posterErrors[`${state.activeSceneKey}:desktop`];
                delete state.posterBusyKeys[`${state.activeSceneKey}:desktop`];
            } else if (t.dataset.clearSlot === 'MOBILE_VIDEO') {
                stopEditorVideoPreview(); cfg.mobileVideoEnabled = false; cfg.mobileVideoAssetId = null; cfg.mobileVideoVersionId = null;
                bumpSlotBackgroundGen(state.activeSceneKey, 'mobile');
                delete state.posterErrors[`${state.activeSceneKey}:mobile`];
                delete state.posterBusyKeys[`${state.activeSceneKey}:mobile`];
            }
            markDirty(); renderEditor(); return;
        }
        if (t.dataset.pickMedia) {
            const picked = state.picker.candidates.find((c) => c.assetId === t.dataset.pickMedia);
            if (!picked) return;
            state.picker.selectedId = picked.assetId;
            document.querySelectorAll('.hp-media-card').forEach((el) => el.classList.toggle('is-selected', el.dataset.pickMedia === state.picker.selectedId));
            syncPickerTabsAndFooter();
            return;
        }
        if (t.id === 'btnConfirmMediaPick') {
            if (state.picker.tab === 'upload') {
                await submitDirectMediaUpload();
                return;
            }
            if (!state.picker.selectedId || state.picker.resolvingPoster) return;
            const picked = state.picker.candidates.find((c) => c.assetId === state.picker.selectedId);
            const originSceneKey = state.picker.sceneKey;
            const originSlot = state.picker.slot;
            const originPurpose = state.picker.purpose || 'primary';
            const reqSeq = state.picker.requestSeq;
            const isVideoPick = originSlot === 'DESKTOP_VIDEO' || originSlot === 'MOBILE_VIDEO';
            const isMobileSlot = originSlot === 'MOBILE_VIDEO' || originSlot === 'MOBILE_IMAGE';

            if (picked && originSceneKey) {
                const cfg = state.workingScenes[originSceneKey];
                const cleanPicked = registerMediaRecord(picked) || picked;
                let posterOpts = { purpose: originPurpose, sceneKey: originSceneKey };
                const originDraftEpoch = state.draftEpoch;
                const originSlotGen = getSlotBackgroundGen(originSceneKey, isMobileSlot ? 'mobile' : 'desktop');

                if (isVideoPick && shouldAutoGeneratePosterForSlot(cfg, isMobileSlot)) {
                    state.picker.resolvingPoster = true;
                    syncPickerTabsAndFooter();
                    try {
                        const posterRes = await apiFetch('/media-video-poster', {
                            method: 'POST',
                            body: JSON.stringify({
                                videoAssetId: cleanPicked.assetId,
                                videoVersionId: cleanPicked.currentVersionId,
                                timestampMs: null
                            })
                        });
                        if (posterRes && posterRes.poster && posterRes.poster.assetId) {
                            registerMediaRecord(posterRes.poster);
                        }
                        if (!state.picker.open || state.picker.requestSeq !== reqSeq || state.activeSceneKey !== originSceneKey
                                || originDraftEpoch !== state.draftEpoch
                                || originSlotGen !== getSlotBackgroundGen(originSceneKey, isMobileSlot ? 'mobile' : 'desktop')) {
                            return;
                        }
                        if (posterRes && posterRes.poster) {
                            posterOpts.generatedPoster = posterRes.poster;
                            posterOpts.posterProvenance = posterRes.provenance || null;
                        }
                    } catch (posterErr) {
                        if (!state.picker.open || state.picker.requestSeq !== reqSeq || state.activeSceneKey !== originSceneKey
                                || originDraftEpoch !== state.draftEpoch
                                || originSlotGen !== getSlotBackgroundGen(originSceneKey, isMobileSlot ? 'mobile' : 'desktop')) {
                            return;
                        }
                        posterOpts.posterError = (posterErr && posterErr.message)
                            ? posterErr.message
                            : 'Đã chọn video nhưng chưa tạo được ảnh chờ tự động. Bạn có thể thử tạo lại poster hoặc chọn ảnh chờ thủ công.';
                    } finally {
                        state.picker.resolvingPoster = false;
                    }
                }

                applySelectedMediaToSlot(cfg, originSlot, cleanPicked, posterOpts);
                markDirty();
            }
            closeMediaPicker();
            renderEditor();
            return;
        }
        if (t.dataset.qalign && state.activeSceneKey) {
            const layout = layoutEditorStage();
            if (!layout) return;
            const cfg = state.workingScenes[state.activeSceneKey];
            const isMobile = state.device === 'mobile';
            const d = t.dataset.qalign;
            const isHoriz = d === 'left' || d === 'right' || d === 'center-x';
            const prev = isHoriz
                ? (isMobile ? cfg.contentMobileX : cfg.contentDesktopX)
                : (isMobile ? cfg.contentMobileY : cfg.contentDesktopY);
            const nextVal = geom.computeSafeEdgeCoord(d, layout.bounds, isHoriz ? layout.bw : layout.bh, prev);
            if (isHoriz) {
                if (isMobile) cfg.contentMobileX = nextVal; else cfg.contentDesktopX = nextVal;
            } else {
                if (isMobile) cfg.contentMobileY = nextVal; else cfg.contentDesktopY = nextVal;
            }
            markDirty(); layoutEditorStage(); return;
        }
        if (t.dataset.resetPos && state.activeSceneKey) {
            const cfg = state.workingScenes[state.activeSceneKey];
            const meta = getSceneMeta(state.activeSceneKey, cfg);
            if (state.device === 'mobile') { cfg.contentMobileX = meta.defaultPosM[0]; cfg.contentMobileY = meta.defaultPosM[1]; }
            else { cfg.contentDesktopX = meta.defaultPosD[0]; cfg.contentDesktopY = meta.defaultPosD[1]; }
            markDirty(); layoutEditorStage(); return;
        }
        if (t.dataset.resetFocal && state.activeSceneKey) {
            const cfg = state.workingScenes[state.activeSceneKey];
            const meta = getSceneMeta(state.activeSceneKey, cfg);
            if (state.device === 'mobile') { cfg.focalMobileX = meta.defaultFocalM[0]; cfg.focalMobileY = meta.defaultFocalM[1]; }
            else { cfg.focalDesktopX = meta.defaultFocalD[0]; cfg.focalDesktopY = meta.defaultFocalD[1]; }
            markDirty(); renderEditor(); return;
        }
        if (t.dataset.resetTypo && state.activeSceneKey) {
            const cfg = state.workingScenes[state.activeSceneKey];
            // Isolated typography reset: never alters focal, content position, or motion
            if (state.device === 'mobile') cfg.typographyMobile = null;
            else cfg.typographyDesktop = null;
            markDirty(); renderEditor(); return;
        }
        if (t.id === 'btnRestoreSceneDefault' && state.activeSceneKey) {
            cancelEditorTextMotion();
            const cfg = state.workingScenes[state.activeSceneKey];
            const meta = getSceneMeta(state.activeSceneKey, cfg);
            cfg.focalDesktopX = meta.defaultFocalD[0];
            cfg.focalDesktopY = meta.defaultFocalD[1];
            cfg.focalMobileX = meta.defaultFocalM[0];
            cfg.focalMobileY = meta.defaultFocalM[1];
            cfg.contentDesktopX = meta.defaultPosD[0];
            cfg.contentDesktopY = meta.defaultPosD[1];
            cfg.contentMobileX = meta.defaultPosM[0];
            cfg.contentMobileY = meta.defaultPosM[1];
            cfg.typographyDesktop = null;
            cfg.typographyMobile = null;
            cfg.scrimDesktop = null;
            cfg.scrimMobile = null;
            cfg.textBackdropDesktop = null;
            cfg.textBackdropMobile = null;
            bumpSlotBackgroundGen(state.activeSceneKey, 'desktop');
            bumpSlotBackgroundGen(state.activeSceneKey, 'mobile');
            cfg.motionDesktop = meta.isCustom
                ? { preset: 'FADE_UP', durationMs: 1000, delayMs: 0, distancePx: 32, easing: 'EASE_OUT', replayMode: 'EVERY_ENTRY' }
                : null;
            cfg.motionMobile = meta.isCustom
                ? { preset: 'FADE_UP', durationMs: 1000, delayMs: 0, distancePx: 32, easing: 'EASE_OUT', replayMode: 'EVERY_ENTRY' }
                : null;
            markDirty(); renderEditor();
            showToast('Đã khôi phục bố cục, kiểu chữ & chuyển động mặc định cho phân cảnh.');
            return;
        }
        if (t.dataset.typoColor !== undefined && state.activeSceneKey) {
            updateTypoField('textColor', t.dataset.typoColor || null);
            renderEditor(); return;
        }
        if (t.dataset.typoAlign !== undefined && state.activeSceneKey) {
            updateTypoField('textAlign', t.dataset.typoAlign || null);
            renderEditor(); return;
        }
        if (t.dataset.scrimAnchor && state.activeSceneKey) {
            updateScrimField('anchor', t.dataset.scrimAnchor);
            renderEditor(); return;
        }
        if (t.dataset.scrimColor && state.activeSceneKey) {
            updateScrimField('color', t.dataset.scrimColor);
            renderEditor(); return;
        }
        if (t.dataset.resetScrim && state.activeSceneKey) {
            const cfg = state.workingScenes[state.activeSceneKey];
            if (cfg) {
                if (state.device === 'mobile') cfg.scrimMobile = null;
                else cfg.scrimDesktop = null;
                markDirty();
                renderEditor();
            }
            return;
        }
        if (t.dataset.tbMode && state.activeSceneKey) {
            const cfg = state.workingScenes[state.activeSceneKey];
            const isMobile = state.device === 'mobile';
            const prop = isMobile ? 'textBackdropMobile' : 'textBackdropDesktop';
            if (cfg) {
                if (t.dataset.tbMode === 'default') {
                    cfg[prop] = null;
                } else if (t.dataset.tbMode === 'off') {
                    const prev = cfg[prop] || getRecommendedTextBackdropForScene(state.activeSceneKey, isMobile, state.editorTheme);
                    cfg[prop] = Object.assign({}, prev, { enabled: false });
                } else if (t.dataset.tbMode === 'custom') {
                    const base = (cfg[prop] && cfg[prop].color)
                        ? Object.assign({}, cfg[prop], { enabled: true })
                        : getRecommendedTextBackdropForScene(state.activeSceneKey, isMobile, state.editorTheme);
                    cfg[prop] = base;
                }
                markDirty();
                renderEditor();
            }
            return;
        }
        if (t.dataset.tbColor && state.activeSceneKey) {
            updateTextBackdropField('color', t.dataset.tbColor);
            renderEditor();
            return;
        }
        if (t.dataset.resetTb && state.activeSceneKey) {
            const cfg = state.workingScenes[state.activeSceneKey];
            if (cfg) {
                if (state.device === 'mobile') cfg.textBackdropMobile = null;
                else cfg.textBackdropDesktop = null;
                markDirty();
                renderEditor();
            }
            return;
        }
        if (t.id === 'btnConfirmPublish') {
            if (state.publishing) return;
            if (state.savingDraft) {
                showToast('Đang lưu bản nháp, vui lòng chờ hoàn tất rồi xuất bản.');
                return;
            }
            state.publishing = true;
            const prevBtnText = t.textContent;
            t.disabled = true;
            t.textContent = 'Đang xuất bản…';
            try {
                const note = document.getElementById('hpPublishNote')?.value || null;
                const res = await apiFetch('/publish', {
                    method: 'POST',
                    body: JSON.stringify({ expectedStateVersion: state.server.stateVersion, changeNote: note })
                });
                state.server = res.state;
                applyServerDraftToWorking(res.state.draftPayload);
                hydrateMediaCatalog(res.state, false);
                state.dirty = false;
                document.getElementById('hpPublishModal').hidden = true;
                renderOverview();
                if (state.activeSceneKey && state.workingScenes[state.activeSceneKey]) renderEditor();
                showToast(`Đã xuất bản phiên bản #${res.publishedRevisionNumber}.`);
            } catch (err) {
                showBanner('error', err.message);
                showToast(err.message);
                document.getElementById('hpPublishModal').hidden = true;
            } finally {
                state.publishing = false;
                t.disabled = false;
                t.textContent = prevBtnText;
            }
            return;
        }
        if (t.dataset.restoreRev) {
            try {
                const updated = await apiFetch('/restore-revision', {
                    method: 'POST',
                    body: JSON.stringify({ expectedStateVersion: state.server.stateVersion, sourceRevisionId: t.dataset.restoreRev })
                });
                state.server = updated;
                applyServerDraftToWorking(updated.draftPayload);
                hydrateMediaCatalog(updated, false);
                state.dirty = false;
                document.getElementById('hpHistoryBackdrop').hidden = true;
                document.getElementById('hpHistoryDrawer').hidden = true;
                renderOverview();
                if (state.activeSceneKey && state.workingScenes[state.activeSceneKey]) renderEditor();
                else closeEditor();
                showToast('Đã nạp phiên bản lịch sử vào bản nháp (giữ nguyên phiên bản media gốc, chưa xuất bản).');
            } catch (err) {
                showBanner('error', err.message);
            }
            return;
        }
        if (t.id === 'btnRestoreAllDefaults') {
            try {
                const updated = await apiFetch('/restore-defaults', {
                    method: 'POST',
                    body: JSON.stringify({ expectedStateVersion: state.server.stateVersion })
                });
                state.server = updated;
                applyServerDraftToWorking(updated.draftPayload);
                hydrateMediaCatalog(updated, false);
                state.dirty = false;
                document.getElementById('hpHistoryBackdrop').hidden = true;
                document.getElementById('hpHistoryDrawer').hidden = true;
                renderOverview();
                if (state.activeSceneKey && state.workingScenes[state.activeSceneKey]) renderEditor();
                else closeEditor();
                showToast('Đã khôi phục cấu hình mặc định vào bản nháp.');
            } catch (err) {
                showBanner('error', err.message);
            }
            return;
        }
        if (t.dataset.previewDevice) {
            state.preview.device = t.dataset.previewDevice;
            t.parentElement.querySelectorAll('button').forEach((b) => b.classList.toggle('is-active', b === t));
            syncPreviewFrame(); return;
        }
        if (t.dataset.previewTheme) {
            state.preview.theme = t.dataset.previewTheme;
            t.parentElement.querySelectorAll('button').forEach((b) => b.classList.toggle('is-active', b === t));
            syncPreviewFrame(); return;
        }
        if (t.dataset.previewSource) {
            state.preview.revisionId = null;
            state.preview.source = t.dataset.previewSource;
            t.parentElement.querySelectorAll('button').forEach((b) => b.classList.toggle('is-active', b === t));
            syncPreviewFrame(); return;
        }
        if (t.dataset.previewMotion) {
            state.preview.motion = t.dataset.previewMotion === 'enhanced' ? 'enhanced' : 'standard';
            t.parentElement.querySelectorAll('button').forEach((b) => b.classList.toggle('is-active', b === t));
            const iframe = document.getElementById('hpPreviewIframe');
            try {
                if (iframe && iframe.contentWindow && iframe.contentWindow.KiemLaiMediaPolicy
                        && typeof iframe.contentWindow.KiemLaiMediaPolicy.setMode === 'function') {
                    iframe.contentWindow.KiemLaiMediaPolicy.setMode(state.preview.motion, false, { allowSaveDataOverride: true });
                }
            } catch (_err) {}
            return;
        }
    });

    function updateScrimField(field, value) {
        const cfg = state.workingScenes[state.activeSceneKey];
        if (!cfg) return;
        const key = state.device === 'mobile' ? 'scrimMobile' : 'scrimDesktop';
        if (!cfg[key]) {
            cfg[key] = Object.assign({}, DEFAULT_SCRIM_CONFIG);
        }
        cfg[key][field] = value;
        markDirty();
        syncEditorStageScrim();
    }

    function syncEditorStageScrim() {
        const scrimEl = document.getElementById('hpStageScrim');
        if (!scrimEl || !state.activeSceneKey || !state.workingScenes[state.activeSceneKey]) return;
        const cfg = state.workingScenes[state.activeSceneKey];
        const isMobile = state.device === 'mobile';
        const scrimCfg = isMobile ? cfg.scrimMobile : cfg.scrimDesktop;
        scrimEl.style.background = resolveEffectiveEditorScrimCss(state.activeSceneKey, isMobile, scrimCfg, state.editorTheme);
        scrimEl.style.webkitMaskImage = '';
        scrimEl.style.maskImage = '';
        const badge = document.getElementById('hpScrimStatusBadge');
        if (badge) {
            badge.textContent = scrimCfg
                ? (scrimCfg.enabled === false ? 'Tắt' : String(scrimCfg.color || '#0C1018').toUpperCase())
                : 'Mặc định';
        }
        const guide = document.getElementById('hpStageScrimGuide');
        if (guide) {
            if (scrimCfg && scrimCfg.enabled !== false && Number(scrimCfg.opacityPercent) > 0) {
                const offset = Math.max(0, Math.min(30, Number(scrimCfg.offsetPercent) || 0));
                const span = Math.max(10, Math.min(85, Number(scrimCfg.heightPercent) || 38));
                const edgePct = Math.min(100, offset + span);
                const anchor = homeScrim ? homeScrim.normalizeAnchor(scrimCfg.anchor) : String(scrimCfg.anchor || 'BOTTOM').trim().toUpperCase();
                const isHorizontalAnchor = anchor === 'LEFT' || anchor === 'RIGHT';
                guide.classList.toggle('hp-stage-scrim-guide--vertical', isHorizontalAnchor);
                guide.classList.toggle('hp-stage-scrim-guide--horizontal', !isHorizontalAnchor);
                guide.setAttribute('data-guide-axis', isHorizontalAnchor ? 'vertical' : 'horizontal');
                guide.setAttribute('data-guide-anchor', anchor);
                if (anchor === 'TOP') {
                    guide.style.top = edgePct + '%';
                    guide.style.bottom = 'auto';
                    guide.style.left = '0';
                    guide.style.right = '0';
                } else if (anchor === 'LEFT') {
                    guide.style.left = edgePct + '%';
                    guide.style.right = 'auto';
                    guide.style.top = '0';
                    guide.style.bottom = '0';
                } else if (anchor === 'RIGHT') {
                    guide.style.left = 'auto';
                    guide.style.right = edgePct + '%';
                    guide.style.top = '0';
                    guide.style.bottom = '0';
                } else {
                    guide.style.top = 'auto';
                    guide.style.bottom = edgePct + '%';
                    guide.style.left = '0';
                    guide.style.right = '0';
                }
                guide.classList.add('is-visible');
            } else {
                guide.classList.remove('is-visible', 'hp-stage-scrim-guide--horizontal', 'hp-stage-scrim-guide--vertical');
                guide.removeAttribute('data-guide-axis');
                guide.removeAttribute('data-guide-anchor');
            }
        }
    }

    function updateTextBackdropField(field, value) {
        const cfg = state.workingScenes[state.activeSceneKey];
        if (!cfg) return;
        const isMobile = state.device === 'mobile';
        const prop = isMobile ? 'textBackdropMobile' : 'textBackdropDesktop';
        if (!cfg[prop]) {
            cfg[prop] = getRecommendedTextBackdropForScene(state.activeSceneKey, isMobile, state.editorTheme);
        }
        cfg[prop].enabled = true;
        cfg[prop][field] = value;
        markDirty();
        syncEditorStageTextBackdrop();
    }

    function syncEditorStageTextBackdrop() {
        const grp = document.getElementById('hpContentGroup');
        if (!grp || !state.activeSceneKey || !state.workingScenes[state.activeSceneKey]) return;
        const cfg = state.workingScenes[state.activeSceneKey];
        const meta = getSceneMeta(state.activeSceneKey, cfg);
        const isMobile = state.device === 'mobile';
        const tbCfg = isMobile ? cfg.textBackdropMobile : cfg.textBackdropDesktop;
        const eff = resolveEffectiveEditorTextBackdrop(state.activeSceneKey, meta, cfg, isMobile, state.editorTheme);
        if (eff.active) {
            grp.setAttribute('data-text-backdrop', eff.mode);
            grp.style.setProperty('--ed-tb-bg', eff.background);
            grp.style.setProperty('--ed-tb-mask', eff.maskImage || 'none');
            grp.style.setProperty('--ed-tb-inset', eff.inset);
            grp.style.setProperty('--ed-tb-radius', '0px');
        } else {
            grp.setAttribute('data-text-backdrop', tbCfg && tbCfg.enabled === false ? 'off' : 'none');
            grp.style.setProperty('--ed-tb-bg', 'none');
            grp.style.setProperty('--ed-tb-mask', 'none');
            grp.style.setProperty('--ed-tb-inset', '0px');
            grp.style.setProperty('--ed-tb-radius', '0px');
        }
        const badge = document.getElementById('hpTbStatusBadge');
        if (badge) {
            badge.textContent = tbCfg == null
                ? 'Mặc định'
                : (tbCfg.enabled === false ? 'Không nền' : String(tbCfg.color || '#0C1018').toUpperCase());
        }
    }

    function updateTypoField(field, value) {
        const cfg = state.workingScenes[state.activeSceneKey];
        const key = state.device === 'mobile' ? 'typographyMobile' : 'typographyDesktop';
        if (!cfg[key]) {
            cfg[key] = { fontFamily: null, headingScale: 100, subtitleScale: null, descriptionScale: null, fontWeight: null, textColor: null, textAlign: null };
        }
        cfg[key][field] = value;
        markDirty();
        layoutEditorStage();
    }

    function updateMotionField(field, value) {
        const cfg = state.workingScenes[state.activeSceneKey];
        if (!cfg) return;
        const meta = getSceneMeta(state.activeSceneKey, cfg);
        const key = state.device === 'mobile' ? 'motionMobile' : 'motionDesktop';
        if (!cfg[key]) {
            cfg[key] = {
                preset: meta.isCustom ? 'FADE_UP' : 'DEFAULT',
                durationMs: 1000,
                delayMs: 0,
                distancePx: 32,
                easing: 'EASE_OUT',
                replayMode: 'EVERY_ENTRY'
            };
        }
        cfg[key][field] = value;
        if (!meta.isCustom && field === 'preset' && value === 'DEFAULT') {
            cfg[key] = null;
        }
        cancelEditorTextMotion();
        markDirty();
    }

    document.addEventListener('input', (e) => {
        const el = e.target;
        if (state.picker.open && state.picker.mediaKind === 'VIDEO' && el) {
            if (el.id === 'hpPrepFocalX' || el.id === 'hpPrepFocalY') {
                const v = clampPct(el.value);
                if (el.id === 'hpPrepFocalX') {
                    state.picker.prepareFocalX = v;
                    const lbl = document.getElementById('hpPrepFocalXVal');
                    if (lbl) lbl.textContent = v + '%';
                } else {
                    state.picker.prepareFocalY = v;
                    const lbl = document.getElementById('hpPrepFocalYVal');
                    if (lbl) lbl.textContent = v + '%';
                }
                state.picker.prepareFramingTouched = true;
                const vid = document.getElementById('hpUploadPreviewVideo');
                if (vid) vid.style.objectPosition = `${state.picker.prepareFocalX}% ${state.picker.prepareFocalY}%`;
                return;
            }
            if (el.id === 'hpPrepTrimStart') {
                const n = Number(el.value);
                state.picker.prepareTrimStart = Number.isFinite(n) && n >= 0 ? n : 0;
                state.picker.advancedOpen = true;
                syncPickerTabsAndFooter();
                return;
            }
            if (el.id === 'hpPrepTrimDuration') {
                const raw = String(el.value || '').trim();
                const n = Number(raw);
                state.picker.prepareTrimDuration = (raw !== '' && Number.isFinite(n) && n > 0) ? n : null;
                state.picker.advancedOpen = true;
                syncPickerTabsAndFooter();
                return;
            }
        }
        if (!state.activeSceneKey || !state.workingScenes[state.activeSceneKey]) return;
        const cfg = state.workingScenes[state.activeSceneKey];
        const meta = getSceneMeta(state.activeSceneKey, cfg);
        const isMobile = state.device === 'mobile';

        if (el.id === 'hpMotionDuration') {
            const v = textMotion ? textMotion.clampInt(el.value, 200, 2000, 1000) : Math.max(200, Math.min(2000, Number(el.value)));
            const lbl = document.getElementById('hpMotionDurationVal');
            if (lbl) lbl.textContent = v + ' ms';
            updateMotionField('durationMs', v);
            return;
        }
        if (el.id === 'hpMotionDelay') {
            const v = textMotion ? textMotion.clampInt(el.value, 0, 800, 0) : Math.max(0, Math.min(800, Number(el.value)));
            const lbl = document.getElementById('hpMotionDelayVal');
            if (lbl) lbl.textContent = v + ' ms';
            updateMotionField('delayMs', v);
            return;
        }
        if (el.id === 'hpMotionDistance') {
            const v = textMotion ? textMotion.clampInt(el.value, 0, 80, 32) : Math.max(0, Math.min(80, Number(el.value)));
            const lbl = document.getElementById('hpMotionDistanceVal');
            if (lbl) lbl.textContent = v + ' px';
            updateMotionField('distancePx', v);
            return;
        }

        if (el.id === 'hpScrimOpacity') {
            const v = Math.max(0, Math.min(100, Math.round(Number(el.value) || 0)));
            const lbl = document.getElementById('hpScrimOpacityVal');
            if (lbl) lbl.textContent = v + '%';
            updateScrimField('opacityPercent', v);
            return;
        }
        if (el.id === 'hpScrimHeight') {
            const v = Math.max(10, Math.min(85, Math.round(Number(el.value) || 38)));
            const lbl = document.getElementById('hpScrimHeightVal');
            if (lbl) lbl.textContent = v + '%';
            updateScrimField('heightPercent', v);
            return;
        }
        if (el.id === 'hpScrimSoftness') {
            const v = Math.max(0, Math.min(100, Math.round(Number(el.value) || 0)));
            const lbl = document.getElementById('hpScrimSoftnessVal');
            if (lbl) lbl.textContent = v + '%';
            updateScrimField('softnessPercent', v);
            return;
        }
        if (el.id === 'hpScrimOffset') {
            const v = Math.max(0, Math.min(30, Math.round(Number(el.value) || 0)));
            const lbl = document.getElementById('hpScrimOffsetVal');
            if (lbl) lbl.textContent = v + '%';
            updateScrimField('offsetPercent', v);
            return;
        }
        if (el.id === 'hpScrimColor' || el.id === 'hpScrimColorHex') {
            const hex = String(el.value || '').trim().toUpperCase();
            if (/^#[0-9A-F]{6}$/.test(hex)) {
                updateScrimField('color', hex);
                const other = document.getElementById(el.id === 'hpScrimColor' ? 'hpScrimColorHex' : 'hpScrimColor');
                if (other && other.value !== hex) other.value = hex;
            }
            return;
        }
        if (el.id === 'hpTbOpacity') {
            const v = Math.max(0, Math.min(100, Math.round(Number(el.value) || 0)));
            const lbl = document.getElementById('hpTbOpacityVal');
            if (lbl) lbl.textContent = v + '%';
            updateTextBackdropField('opacityPercent', v);
            return;
        }
        if (el.id === 'hpTbSoftness') {
            const v = Math.max(0, Math.min(100, Math.round(Number(el.value) || 0)));
            const lbl = document.getElementById('hpTbSoftnessVal');
            if (lbl) lbl.textContent = v + '%';
            updateTextBackdropField('softnessPercent', v);
            return;
        }
        if (el.id === 'hpTbExtent') {
            const v = Math.max(0, Math.min(60, Math.round(Number(el.value) || 0)));
            const lbl = document.getElementById('hpTbExtentVal');
            if (lbl) lbl.textContent = v + '%';
            updateTextBackdropField('extentPercent', v);
            return;
        }
        if (el.id === 'hpTbColor' || el.id === 'hpTbColorHex') {
            const hex = String(el.value || '').trim().toUpperCase();
            if (/^#[0-9A-F]{6}$/.test(hex)) {
                updateTextBackdropField('color', hex);
                const other = document.getElementById(el.id === 'hpTbColor' ? 'hpTbColorHex' : 'hpTbColor');
                if (other && other.value !== hex) other.value = hex;
            }
            return;
        }
        if (el.id === 'hpFocalX' || el.id === 'hpFocalY') {
            const v = clampPct(el.value);
            if (el.id === 'hpFocalX') {
                if (isMobile) cfg.focalMobileX = v; else cfg.focalDesktopX = v;
                const lbl = document.getElementById('hpFocalXVal');
                if (lbl) lbl.textContent = v + '%';
            } else {
                if (isMobile) cfg.focalMobileY = v; else cfg.focalDesktopY = v;
                const lbl = document.getElementById('hpFocalYVal');
                if (lbl) lbl.textContent = v + '%';
            }
            const pos = `${isMobile ? cfg.focalMobileX : cfg.focalDesktopX}% ${isMobile ? cfg.focalMobileY : cfg.focalDesktopY}%`;
            const img = document.getElementById('hpStageImg');
            const vid = document.getElementById('hpStageVideo');
            if (img) img.style.objectPosition = pos;
            if (vid) vid.style.objectPosition = pos;
            markDirty();
            return;
        }
        if (el.id === 'hpTypoHeadingScale') {
            const v = Number(el.value);
            document.getElementById('hpHeadingScaleVal').textContent = v + '%';
            updateTypoField('headingScale', v);
            return;
        }
        if (el.id === 'hpTypoSupportScale') {
            const v = Number(el.value);
            document.getElementById('hpSupportScaleVal').textContent = v + '%';
            updateTypoField(meta.isHero ? 'subtitleScale' : 'descriptionScale', v);
            return;
        }
        if (el.id === 'hpTypoCustomColor') {
            const hex = String(el.value || '').trim().toUpperCase();
            if (/^#[0-9A-F]{6}$/.test(hex)) {
                updateTypoField('textColor', hex);
            }
            return;
        }
        if (el.dataset.copyField) {
            cancelEditorTextMotion();
            cfg[el.dataset.copyField] = el.value;
            markDirty();
            // Live-update stage text without destroying input focus
            const grp = document.getElementById('hpContentGroup');
            if (grp) {
                const titleEl = grp.querySelector('.hp-cg-title');
                const subEl = grp.querySelector('.hp-cg-sub');
                const tagEl = grp.querySelector('.hp-cg-tagline');
                const descEl = grp.querySelector('.hp-cg-desc');
                const ctaEl = grp.querySelector('.hp-cg-cta');
                if (el.dataset.copyField === 'heading' && titleEl) titleEl.textContent = el.value;
                if (el.dataset.copyField === 'subtitle' && subEl) subEl.textContent = el.value;
                if (el.dataset.copyField === 'tagline' && tagEl) tagEl.textContent = el.value;
                if (el.dataset.copyField === 'description' && descEl) descEl.textContent = el.value;
                if (el.dataset.copyField === 'ctaLabel' && ctaEl) ctaEl.textContent = el.value;
            }
            layoutEditorStage();
        }
    });

    document.addEventListener('change', (e) => {
        if (e.target && e.target.id === 'hpUploadFileInput') {
            const file = e.target.files && e.target.files[0] ? e.target.files[0] : null;
            if (file) selectUploadFile(file);
            return;
        }
        if (!state.activeSceneKey) return;
        if (e.target.id === 'hpScrimEnabled') {
            updateScrimField('enabled', Boolean(e.target.checked));
            renderEditor();
            return;
        }
        if (e.target.id === 'hpTypoFont') updateTypoField('fontFamily', e.target.value || null);
        if (e.target.id === 'hpTypoWeight') updateTypoField('fontWeight', e.target.value || null);
        if (e.target.id === 'hpMotionPreset') {
            updateMotionField('preset', e.target.value || 'DEFAULT');
            renderEditor();
            return;
        }
        if (e.target.id === 'hpMotionEasing') {
            updateMotionField('easing', e.target.value || 'EASE_OUT');
            return;
        }
        if (e.target.id === 'hpMotionReplay') {
            updateMotionField('replayMode', e.target.value || 'EVERY_ENTRY');
            return;
        }
        if (e.target.id === 'hpCustomCtaDest') {
            const cfg = state.workingScenes[state.activeSceneKey];
            if (cfg) {
                cfg.ctaDestination = e.target.value || null;
                markDirty();
                renderEditor();
            }
            return;
        }
    });

    document.addEventListener('dragstart', (e) => {
        const row = e.target && e.target.closest ? e.target.closest('.hp-scene-row[data-scene-row]') : null;
        if (!row) return;
        const key = row.dataset.sceneRow;
        if (!isCustomSceneKey(key)) {
            e.preventDefault();
            return;
        }
        state.draggingRowKey = key;
        row.classList.add('is-dragging-row');
        if (e.dataTransfer) {
            e.dataTransfer.effectAllowed = 'move';
            try { e.dataTransfer.setData('text/plain', key); } catch (_err) {}
        }
    });

    document.addEventListener('dragend', () => {
        state.draggingRowKey = null;
        document.querySelectorAll('.hp-scene-row.is-dragging-row, .hp-scene-row.is-drag-over').forEach((el) => {
            el.classList.remove('is-dragging-row', 'is-drag-over');
        });
    });

    document.addEventListener('dragover', (e) => {
        const dz = e.target && e.target.closest ? e.target.closest('#hpUploadDropzone, .hp-upload-preview-card, .hp-video-frame-card') : null;
        if (dz) {
            e.preventDefault();
            dz.classList.add('is-dragover');
            return;
        }
        if (state.draggingRowKey) {
            const row = e.target && e.target.closest ? e.target.closest('.hp-scene-row[data-scene-row]') : null;
            if (!row) return;
            const targetIdx = Number(row.dataset.sceneIndex);
            if (targetIdx >= 1 && targetIdx <= state.workingOrder.length - 1) {
                e.preventDefault();
                document.querySelectorAll('.hp-scene-row.is-drag-over').forEach((el) => el.classList.remove('is-drag-over'));
                row.classList.add('is-drag-over');
            }
        }
    });

    document.addEventListener('dragleave', (e) => {
        const dz = e.target && e.target.closest ? e.target.closest('#hpUploadDropzone, .hp-upload-preview-card, .hp-video-frame-card') : null;
        if (dz) {
            dz.classList.remove('is-dragover');
            return;
        }
        const row = e.target && e.target.closest ? e.target.closest('.hp-scene-row[data-scene-row]') : null;
        if (row) row.classList.remove('is-drag-over');
    });

    document.addEventListener('drop', (e) => {
        const dz = e.target && e.target.closest ? e.target.closest('#hpUploadDropzone, .hp-upload-preview-card, .hp-video-frame-card') : null;
        if (dz) {
            e.preventDefault();
            dz.classList.remove('is-dragover');
            const file = e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files[0] ? e.dataTransfer.files[0] : null;
            if (file) selectUploadFile(file);
            return;
        }
        if (state.draggingRowKey) {
            const row = e.target && e.target.closest ? e.target.closest('.hp-scene-row[data-scene-row]') : null;
            if (!row) return;
            e.preventDefault();
            row.classList.remove('is-drag-over');
            const draggedKey = state.draggingRowKey;
            state.draggingRowKey = null;
            const targetIdx = Number(row.dataset.sceneIndex);
            const boundedTarget = Math.max(1, Math.min(state.workingOrder.length - 2, targetIdx));
            moveCustomSceneToIndex(draggedKey, boundedTarget);
        }
    });

    window.addEventListener('resize', () => {
        if (state.activeSceneKey) layoutEditorStage();
        if (!document.getElementById('hpPreviewModal')?.hidden) syncPreviewFrame();
    });

    ensureEditableCanvasFontsLoaded();

    if (document.fonts && document.fonts.ready && typeof document.fonts.ready.then === 'function') {
        document.fonts.ready.then(() => {
            if (state.activeSceneKey) layoutEditorStage();
        }).catch(() => {});
    }

    loadState();
})();
