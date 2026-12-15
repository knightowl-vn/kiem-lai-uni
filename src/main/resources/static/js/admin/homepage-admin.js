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

    const API_BASE = appEl.getAttribute('data-api-base') || '/admin/homepage/api';
    const PREVIEW_URL = appEl.getAttribute('data-preview-url') || '/admin/homepage/preview';
    const CSRF_TOKEN = document.querySelector('meta[name="_csrf"]')?.getAttribute('content') || '';
    const CSRF_HEADER = document.querySelector('meta[name="_csrf_header"]')?.getAttribute('content') || 'X-CSRF-TOKEN';

    const SCENE_META = [
        { key: 'HERO', domId: 'sceneHero', name: 'Hero', supportsDesktopVideo: true, supportsMobileVideo: false, supportsContentPos: true, isHero: true, defaultFocalD: [50, 48], defaultFocalM: [50, 42], defaultPosD: [50, 6], defaultPosM: [50, 96] },
        { key: 'NOVEL', domId: 'sceneNovel', name: 'Tiểu thuyết', supportsDesktopVideo: true, supportsMobileVideo: true, supportsContentPos: true, isHero: false, defaultFocalD: [64, 46], defaultFocalM: [50, 22], defaultPosD: [0, 50], defaultPosM: [0, 96] },
        { key: 'SCREEN', domId: 'sceneScreen', name: 'Phim', supportsDesktopVideo: true, supportsMobileVideo: true, supportsContentPos: true, isHero: false, defaultFocalD: [92, 34], defaultFocalM: [50, 8], defaultPosD: [100, 50], defaultPosM: [0, 96] },
        { key: 'WIKI', domId: 'sceneWiki', name: 'Wiki', supportsDesktopVideo: true, supportsMobileVideo: false, supportsContentPos: true, isHero: false, defaultFocalD: [56, 36], defaultFocalM: [50, 24], defaultPosD: [0, 94], defaultPosM: [0, 96] },
        { key: 'COMMUNITY', domId: 'sceneCommunity', name: 'Cộng đồng', supportsDesktopVideo: true, supportsMobileVideo: false, supportsContentPos: true, isHero: false, defaultFocalD: [54, 32], defaultFocalM: [50, 34], defaultPosD: [0, 94], defaultPosM: [0, 96] },
        { key: 'FOOTER', domId: 'sceneFooter', name: 'Chân trang', supportsDesktopVideo: false, supportsMobileVideo: false, supportsContentPos: false, isHero: false, defaultFocalD: [50, 42], defaultFocalM: [50, 42], defaultPosD: [null, null], defaultPosM: [null, null] }
    ];
    const SCENE_MAP = Object.fromEntries(SCENE_META.map((s) => [s.key, s]));

    const SWATCHES = ['#FAF7F0', '#0D161B', '#D6B98C', '#83AB9B', '#F4F1EC'];
    const SNAP_ENTER_DISPLAY_PX = 7;
    const SNAP_EXIT_DISPLAY_PX = 11;

    const state = {
        server: null,
        workingScenes: null,
        dirty: false,
        activeSceneKey: null,
        device: 'desktop',
        editorDesktopViewport: 'desktop-16-10',
        editorMobileViewport: 'mobile-390',
        mode: 'image',
        snapEnabled: true,
        stageScale: 1,
        picker: { open: false, sceneKey: null, slot: null, candidates: [], selectedId: null },
        preview: { device: 'desktop-16-10', theme: 'light', source: 'draft', revisionId: null }
    };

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

    function cloneScenes(payload) {
        const out = {};
        SCENE_META.forEach((m) => {
            const raw = payload?.scenes?.[m.key];
            out[m.key] = raw ? JSON.parse(JSON.stringify(raw)) : {};
        });
        return out;
    }

    function getActiveEditorViewportSpec() {
        const key = state.device === 'mobile' ? state.editorMobileViewport : state.editorDesktopViewport;
        return geom.LOGICAL_VIEWPORTS[key] || geom.LOGICAL_VIEWPORTS['desktop-16-10'];
    }

    async function loadState() {
        try {
            const data = await apiFetch('/state', { method: 'GET' });
            state.server = data;
            state.workingScenes = cloneScenes(data.draftPayload);
            state.dirty = false;
            showBanner(null, null);
            renderOverview();
        } catch (err) {
            showBanner('error', err.message || 'Không thể tải cấu hình trang chủ.');
        }
    }

    function renderOverview() {
        if (!state.server) return;
        const pubBadge = document.getElementById('hpPublishedBadge');
        const draftBadge = document.getElementById('hpDraftBadge');
        const btnSave = document.getElementById('btnSaveDraft');
        const listHost = document.getElementById('hpSceneListHost');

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

        const blockersByScene = {};
        (state.server.publishValidation?.blockers || []).forEach((b) => {
            const k = b.sceneKey || 'GLOBAL';
            blockersByScene[k] = (blockersByScene[k] || 0) + 1;
        });

        const mediaMap = state.server.referencedMedia || {};

        listHost.innerHTML = SCENE_META.map((meta) => {
            const cfg = state.workingScenes[meta.key] || {};
            const deskMedia = cfg.desktopImageAssetId ? mediaMap[cfg.desktopImageAssetId] : null;
            const mobMedia = cfg.mobileImageAssetId ? mediaMap[cfg.mobileImageAssetId] : null;
            const blockerCount = blockersByScene[meta.key] || 0;
            const statusPill = blockerCount > 0
                ? `<span class="hp-pill hp-pill--danger">${blockerCount} cần hoàn thiện</span>`
                : `<span class="hp-pill hp-pill--live">Sẵn sàng</span>`;

            return `
                <div class="hp-scene-row">
                    <div class="hp-scene-thumbs">
                        <div class="hp-thumb">${deskMedia?.thumbnailUrl ? `<img src="${escapeHtml(deskMedia.thumbnailUrl)}" alt="" style="object-position:${cfg.focalDesktopX}% ${cfg.focalDesktopY}%">` : 'Desktop'}</div>
                        <div class="hp-thumb hp-thumb--mobile">${mobMedia?.thumbnailUrl ? `<img src="${escapeHtml(mobMedia.thumbnailUrl)}" alt="" style="object-position:${cfg.focalMobileX}% ${cfg.focalMobileY}%">` : 'M'}</div>
                    </div>
                    <div style="min-width:0">
                        <div class="hp-scene-title">${escapeHtml(meta.name)}</div>
                        <div class="hp-scene-sub">${escapeHtml(cfg.heading || '')}${cfg.tagline ? ' · ' + escapeHtml(cfg.tagline) : ''}</div>
                    </div>
                    <div>${statusPill}</div>
                    <div>
                        <button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" data-edit-scene="${meta.key}">Chỉnh sửa</button>
                    </div>
                </div>
            `;
        }).join('');
    }

    function openEditor(sceneKey) {
        state.activeSceneKey = sceneKey;
        state.device = 'desktop';
        state.mode = 'image';
        const meta = SCENE_MAP[sceneKey];
        document.getElementById('hpEditorTitle').textContent = `Chỉnh sửa · ${meta.name}`;
        document.getElementById('hpEditorBackdrop').hidden = false;
        document.getElementById('hpEditorDrawer').hidden = false;
        renderEditor();
    }

    function closeEditor() {
        state.activeSceneKey = null;
        document.getElementById('hpEditorBackdrop').hidden = true;
        document.getElementById('hpEditorDrawer').hidden = true;
    }

    function renderEditor() {
        const key = state.activeSceneKey;
        if (!key) return;
        const meta = SCENE_MAP[key];
        const cfg = state.workingScenes[key];
        const isMobile = state.device === 'mobile';
        const isContent = meta.supportsContentPos && state.mode === 'content';
        const mediaMap = state.server.referencedMedia || {};

        const imgId = isMobile ? cfg.mobileImageAssetId : cfg.desktopImageAssetId;
        const imgVerId = isMobile ? cfg.mobileImageVersionId : cfg.desktopImageVersionId;
        const imgMedia = imgId ? mediaMap[imgId] : null;
        const fx = isMobile ? cfg.focalMobileX : cfg.focalDesktopX;
        const fy = isMobile ? cfg.focalMobileY : cfg.focalDesktopY;
        const typo = (isMobile ? cfg.typographyMobile : cfg.typographyDesktop) || {};
        const hMax = isMobile ? 125 : 150;
        const sMax = isMobile ? 120 : 140;
        const vpSpec = getActiveEditorViewportSpec();

        const ratioButtonsHtml = isMobile
            ? `
                <div class="hp-segmented">
                    <button type="button" class="${state.editorMobileViewport === 'mobile-390' ? 'is-active' : ''}" data-ed-vp="mobile-390">390×844</button>
                    <button type="button" class="${state.editorMobileViewport === 'mobile-375' ? 'is-active' : ''}" data-ed-vp="mobile-375">375×667</button>
                </div>
            `
            : `
                <div class="hp-segmented">
                    <button type="button" class="${state.editorDesktopViewport === 'desktop-16-10' ? 'is-active' : ''}" data-ed-vp="desktop-16-10">1280×800</button>
                    <button type="button" class="${state.editorDesktopViewport === 'desktop-16-9' ? 'is-active' : ''}" data-ed-vp="desktop-16-9">1280×720</button>
                </div>
            `;

        const body = document.getElementById('hpEditorBody');
        body.innerHTML = `
            <div class="hp-block">
                <div class="hp-block-head">
                    <h3>Ảnh nền</h3>
                    <div class="hp-segmented">
                        <button type="button" class="${!isMobile ? 'is-active' : ''}" data-ed-device="desktop">Desktop</button>
                        <button type="button" class="${isMobile ? 'is-active' : ''}" data-ed-device="mobile">Mobile</button>
                    </div>
                </div>
                <div style="display:flex;align-items:center;justify-content:space-between;gap:10px;">
                    <span class="hp-muted">${
                        imgMedia
                            ? `${escapeHtml(imgMedia.originalFilename || imgMedia.assetId)}${imgVerId ? ' · v' + (imgMedia.currentVersionNumber || 1) : ''}`
                            : 'Chưa chọn ảnh ' + (isMobile ? 'Mobile' : 'Desktop')
                    }</span>
                    <div style="display:flex;gap:6px;">
                        <button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" data-open-picker="${isMobile ? 'MOBILE_IMAGE' : 'DESKTOP_IMAGE'}">Thay ảnh</button>
                        ${imgId ? `<button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-clear-slot="${isMobile ? 'MOBILE_IMAGE' : 'DESKTOP_IMAGE'}">Gỡ</button>` : ''}
                    </div>
                </div>
            </div>

            <div class="hp-block">
                <div class="hp-block-head">
                    <div class="hp-segmented">
                        <button type="button" class="${!isContent ? 'is-active' : ''}" data-ed-mode="image">Căn chỉnh ảnh</button>
                        ${meta.supportsContentPos ? `<button type="button" class="${isContent ? 'is-active' : ''}" data-ed-mode="content">Căn chỉnh chữ</button>` : ''}
                    </div>
                    ${ratioButtonsHtml}
                </div>
                <div class="hp-stage-outer" id="hpStageOuter">
                    <div class="hp-stage-clip" id="hpStageClip">
                        <div class="hp-stage ${isMobile ? 'is-mobile' : ''}" id="hpStage"
                             style="width:${vpSpec.width}px;height:${vpSpec.height}px;">
                            ${imgMedia?.publicDeliveryUrl ? `<img id="hpStageImg" src="${escapeHtml(imgMedia.publicDeliveryUrl)}" alt="" style="object-position:${fx}% ${fy}%">` : ''}
                            ${isContent ? `
                                <div class="hp-safe-bounds" id="hpSafeBounds" aria-hidden="true"></div>
                                <div class="hp-smart-guide hp-smart-guide--scene-x" id="hpGuideX" aria-hidden="true"></div>
                                <div class="hp-smart-guide hp-smart-guide--scene-y" id="hpGuideY" aria-hidden="true"></div>
                                <div class="hp-smart-guide hp-smart-guide--safe-y" id="hpGuideSafeY" aria-hidden="true"></div>
                            ` : ''}
                            ${meta.supportsContentPos ? `
                                <div class="hp-content-group ${isContent ? 'is-draggable' : ''}" id="hpContentGroup" tabindex="${isContent ? '0' : '-1'}">
                                    <div class="hp-cg-title">${escapeHtml(cfg.heading || '')}</div>
                                    ${cfg.subtitle ? `<div class="hp-cg-sub">${escapeHtml(cfg.subtitle)}</div>` : ''}
                                    ${cfg.tagline ? `<div class="hp-cg-tagline">${escapeHtml(cfg.tagline)}</div>` : ''}
                                    ${cfg.description ? `<div class="hp-cg-desc">${escapeHtml(cfg.description)}</div>` : ''}
                                    ${cfg.ctaLabel && !meta.isHero ? `<div class="hp-cg-cta">${escapeHtml(cfg.ctaLabel)}</div>` : ''}
                                </div>
                            ` : ''}
                            ${meta.isHero ? `<div class="hp-hero-cue-marker" id="hpHeroCueMarker">${escapeHtml(cfg.ctaLabel || 'Khám phá')}</div>` : ''}
                        </div>
                    </div>
                    <div class="hp-stage-overflow-pill" id="hpStageOverflowPill" hidden>Nội dung vượt vùng an toàn ở khung ${escapeHtml(vpSpec.label)} — hãy thu nhỏ chữ hoặc rút gọn nội dung.</div>
                    <div class="hp-stage-status" id="hpStageStatus">${isContent ? 'Kéo khung chữ hoặc dùng phím mũi tên để căn chỉnh' : 'Kéo ảnh trực tiếp hoặc chỉnh X/Y nâng cao'}</div>
                </div>

                ${isContent ? `
                    <div class="hp-align-bar">
                        <div class="hp-align-group" role="toolbar" aria-label="Căn chỉnh nhanh">
                            <button type="button" class="hp-align-btn" data-qalign="left" title="Căn trái" aria-label="Căn trái">⇤</button>
                            <button type="button" class="hp-align-btn" data-qalign="center-x" title="Căn giữa ngang" aria-label="Căn giữa ngang">↔</button>
                            <button type="button" class="hp-align-btn" data-qalign="right" title="Căn phải" aria-label="Căn phải">⇥</button>
                            <button type="button" class="hp-align-btn" data-qalign="top" title="Căn trên" aria-label="Căn trên">⤒</button>
                            <button type="button" class="hp-align-btn" data-qalign="center-y" title="Căn giữa dọc" aria-label="Căn giữa dọc">↕</button>
                            <button type="button" class="hp-align-btn" data-qalign="bottom" title="Căn dưới" aria-label="Căn dưới">⤓</button>
                        </div>
                        <div style="display:flex;gap:6px;">
                            <button type="button" class="hp-btn hp-btn--secondary hp-btn--sm" id="btnToggleSnap">${state.snapEnabled ? 'Hít: Bật' : 'Hít: Tắt'}</button>
                            <button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-reset-pos="true">Đặt lại vị trí chữ</button>
                        </div>
                    </div>
                ` : `
                    <details class="hp-disclosure">
                        <summary>Tùy chỉnh nâng cao (X/Y)</summary>
                        <div class="hp-disclosure-body">
                            <label class="hp-field">
                                <span class="hp-field-head"><span>Ngang (X)</span><span id="hpFocalXVal">${fx}%</span></span>
                                <input type="range" min="0" max="100" value="${fx}" id="hpFocalX">
                            </label>
                            <label class="hp-field">
                                <span class="hp-field-head"><span>Dọc (Y)</span><span id="hpFocalYVal">${fy}%</span></span>
                                <input type="range" min="0" max="100" value="${fy}" id="hpFocalY">
                            </label>
                            <div><button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-reset-focal="true">Đặt lại căn chỉnh ảnh</button></div>
                        </div>
                    </details>
                `}
            </div>

            ${meta.supportsContentPos ? `
                <details class="hp-disclosure">
                    <summary>Kiểu chữ</summary>
                    <div class="hp-disclosure-body">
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
                                <input type="color" class="hp-color-input" id="hpTypoCustomColor" value="${escapeHtml(typo.textColor || '#FAF7F0')}" title="Chọn màu tùy chỉnh" aria-label="Chọn màu chữ tùy chỉnh">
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
                        <div><button type="button" class="hp-btn hp-btn--ghost hp-btn--sm" data-reset-typo="true">Đặt lại kiểu chữ</button></div>
                    </div>
                </details>
            ` : ''}

            <div class="hp-block">
                <div class="hp-block-head"><h3>Video nền</h3></div>
                <span class="hp-muted">${
                    (isMobile ? meta.supportsMobileVideo : meta.supportsDesktopVideo)
                        ? 'Hỗ trợ video nền công khai (chọn và phân phối video nền đang chờ chốt nhà cung cấp công khai ở HOME06C).'
                        : 'Phân cảnh này không dùng video nền trên ' + (isMobile ? 'Mobile' : 'Desktop') + '.'
                }</span>
            </div>

            <details class="hp-disclosure">
                <summary>Nội dung</summary>
                <div class="hp-disclosure-body">
                    ${buildCopyFieldsHtml(meta, cfg)}
                </div>
            </details>
        `;

        layoutEditorStage();
        if (isContent) bindContentDrag();
        else bindImageFocalDrag();
    }

    function buildCopyFieldsHtml(meta, cfg) {
        const fields = [];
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
        if (meta.key !== 'FOOTER') {
            fields.push({ k: 'altText', label: 'Mô tả ảnh (Alt)', max: 180, area: false });
        }

        return fields.map((f) => {
            const val = cfg[f.k] || '';
            const input = f.area
                ? `<textarea class="hp-textarea" rows="3" maxlength="${f.max}" data-copy-field="${f.k}">${escapeHtml(val)}</textarea>`
                : `<input class="hp-input" type="text" maxlength="${f.max}" value="${escapeHtml(val)}" data-copy-field="${f.k}">`;
            return `<label class="hp-field"><span class="hp-field-head"><span>${f.label}</span><span>${val.length}/${f.max}</span></span>${input}</label>`;
        }).join('');
    }

    /**
     * Contract v1.2 §3 4-step logical-viewport pipeline:
     * 1. Size inner stage at exact logical dimensions (1280×800, 1280×720, 390×844, 375×667).
     * 2. Compute safe bounds, content box size, placement & overflow at logical pixels via KiemLaiAdminGeometryAdapter.
     * 3. Visually scale stage afterward via CSS transform: scale(stageScale).
     */
    function layoutEditorStage() {
        const key = state.activeSceneKey;
        if (!key) return null;
        const meta = SCENE_MAP[key];
        const cfg = state.workingScenes[key];
        const outer = document.getElementById('hpStageOuter');
        const clip = document.getElementById('hpStageClip');
        const stage = document.getElementById('hpStage');
        if (!outer || !clip || !stage) return null;

        const vpSpec = getActiveEditorViewportSpec();
        const isMobile = vpSpec.tier === 'mobile';
        const availableW = Math.max(220, outer.clientWidth - 24);
        const availableH = isMobile ? 420 : 340;
        const scale = geom.computeVisualScale(vpSpec.width, vpSpec.height, availableW, availableH);
        state.stageScale = scale;

        stage.style.width = vpSpec.width + 'px';
        stage.style.height = vpSpec.height + 'px';
        stage.style.transform = `scale(${scale})`;
        clip.style.width = Math.round(vpSpec.width * scale) + 'px';
        clip.style.height = Math.round(vpSpec.height * scale) + 'px';

        const grp = document.getElementById('hpContentGroup');
        if (!grp || !meta.supportsContentPos) return null;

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

        grp.style.color = typo.textColor || '';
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
        if (!stage || !img) return;
        let dragging = false, startX = 0, startY = 0, startFx = 50, startFy = 50;

        stage.addEventListener('pointerdown', (e) => {
            if (e.target.closest('.hp-content-group')) return;
            const cfg = state.workingScenes[state.activeSceneKey];
            const isMobile = state.device === 'mobile';
            dragging = true;
            startX = e.clientX; startY = e.clientY;
            startFx = isMobile ? cfg.focalMobileX : cfg.focalDesktopX;
            startFy = isMobile ? cfg.focalMobileY : cfg.focalDesktopY;
            stage.setPointerCapture(e.pointerId);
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
            img.style.objectPosition = `${nextX}% ${nextY}%`;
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
        state.dirty = true;
        renderOverview();
    }

    async function saveDraft() {
        try {
            const updated = await apiFetch('/draft', {
                method: 'POST',
                body: JSON.stringify({
                    expectedStateVersion: state.server.stateVersion,
                    changeNote: null,
                    scenes: state.workingScenes
                })
            });
            state.server = updated;
            state.workingScenes = cloneScenes(updated.draftPayload);
            state.dirty = false;
            showBanner(null, null);
            renderOverview();
            showToast('Đã lưu bản nháp.');
        } catch (err) {
            showBanner('error', err.message);
            showToast(err.message);
        }
    }

    async function openMediaPicker(slot) {
        state.picker = { open: true, sceneKey: state.activeSceneKey, slot, candidates: [], selectedId: null };
        document.getElementById('hpMediaModal').hidden = false;
        document.getElementById('hpMediaModalBody').innerHTML = '<div class="hp-loading-row">Đang tải thư viện Media…</div>';
        document.getElementById('btnConfirmMediaPick').disabled = true;
        try {
            const list = await apiFetch('/media-candidates?tag=homepage&limit=24', { method: 'GET' });
            state.picker.candidates = list;
            if (!list.length) {
                document.getElementById('hpMediaModalBody').innerHTML = '<div class="hp-loading-row">Chưa có tài sản Media nào gắn thẻ "homepage".</div>';
                return;
            }
            document.getElementById('hpMediaModalBody').innerHTML = `<div class="hp-media-grid">${list.map((m) => `
                <div class="hp-media-card" data-pick-media="${escapeHtml(m.assetId)}">
                    <div class="hp-media-card-thumb">${m.thumbnailUrl ? `<img src="${escapeHtml(m.thumbnailUrl)}" alt="">` : ''}</div>
                    <div class="hp-media-card-meta">
                        <strong>${escapeHtml(m.originalFilename || m.assetId.slice(0, 8))}</strong>
                        <span class="hp-muted">v${m.currentVersionNumber || 1}</span>
                        <span class="hp-pill ${m.publishEligible ? 'hp-pill--live' : 'hp-pill--warn'}">${
                            m.publishEligible ? 'Đủ điều kiện' : (m.rightsStatus === 'REVOKED' ? 'Đã thu hồi' : (m.visibility !== 'PUBLIC' ? 'Riêng tư' : 'Chờ duyệt bản quyền'))
                        }</span>
                    </div>
                </div>
            `).join('')}</div>`;
        } catch (err) {
            document.getElementById('hpMediaModalBody').innerHTML = `<div class="hp-banner hp-banner--error">${escapeHtml(err.message)}</div>`;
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
                payloadInput.value = JSON.stringify(state.workingScenes);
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
        const t = e.target.closest('button, [data-pick-media], [data-close-modal]');
        if (!t) return;

        if (t.dataset.editScene) { openEditor(t.dataset.editScene); return; }
        if (t.id === 'btnCloseEditor') { closeEditor(); return; }
        if (t.id === 'btnSaveDraft' || t.id === 'btnEditorSaveDraft') { await saveDraft(); return; }
        if (t.id === 'btnOpenPreview' || t.id === 'btnEditorPreview') { openPreviewModal(null, null); return; }
        if (t.dataset.previewRev) { openPreviewModal('revision', t.dataset.previewRev); return; }
        if (t.id === 'btnClosePreviewModal' || t.dataset.closeModal === 'preview') { document.getElementById('hpPreviewModal').hidden = true; return; }
        if (t.id === 'btnOpenHistory') { openHistoryDrawer(); return; }
        if (t.id === 'btnCloseHistory') { document.getElementById('hpHistoryBackdrop').hidden = true; document.getElementById('hpHistoryDrawer').hidden = true; return; }
        if (t.id === 'btnOpenPublish') { openPublishModal(); return; }
        if (t.id === 'btnClosePublishModal' || t.id === 'btnCancelPublish' || t.dataset.closeModal === 'publish') { document.getElementById('hpPublishModal').hidden = true; return; }
        if (t.id === 'btnCloseMediaModal' || t.id === 'btnCancelMediaPick' || t.dataset.closeModal === 'media') { document.getElementById('hpMediaModal').hidden = true; return; }

        if (t.dataset.edDevice) { state.device = t.dataset.edDevice; renderEditor(); return; }
        if (t.dataset.edMode) { state.mode = t.dataset.edMode; renderEditor(); return; }
        if (t.dataset.edVp) {
            if (state.device === 'mobile') state.editorMobileViewport = t.dataset.edVp;
            else state.editorDesktopViewport = t.dataset.edVp;
            renderEditor(); return;
        }
        if (t.id === 'btnToggleSnap') { state.snapEnabled = !state.snapEnabled; renderEditor(); return; }

        if (t.dataset.openPicker) { openMediaPicker(t.dataset.openPicker); return; }
        if (t.dataset.clearSlot && state.activeSceneKey) {
            const cfg = state.workingScenes[state.activeSceneKey];
            if (t.dataset.clearSlot === 'DESKTOP_IMAGE') { cfg.desktopImageAssetId = null; cfg.desktopImageVersionId = null; }
            else { cfg.mobileImageAssetId = null; cfg.mobileImageVersionId = null; }
            markDirty(); renderEditor(); return;
        }
        if (t.dataset.pickMedia) {
            state.picker.selectedId = t.dataset.pickMedia;
            document.querySelectorAll('.hp-media-card').forEach((el) => el.classList.toggle('is-selected', el.dataset.pickMedia === state.picker.selectedId));
            document.getElementById('btnConfirmMediaPick').disabled = false;
            return;
        }
        if (t.id === 'btnConfirmMediaPick' && state.picker.selectedId) {
            const picked = state.picker.candidates.find((c) => c.assetId === state.picker.selectedId);
            if (picked && state.picker.sceneKey) {
                const cfg = state.workingScenes[state.picker.sceneKey];
                // Explicit asset + version selection
                if (state.picker.slot === 'DESKTOP_IMAGE') { cfg.desktopImageAssetId = picked.assetId; cfg.desktopImageVersionId = picked.currentVersionId; }
                else { cfg.mobileImageAssetId = picked.assetId; cfg.mobileImageVersionId = picked.currentVersionId; }
                state.server.referencedMedia[picked.assetId] = picked;
                markDirty();
            }
            document.getElementById('hpMediaModal').hidden = true;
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
            const meta = SCENE_MAP[state.activeSceneKey];
            const cfg = state.workingScenes[state.activeSceneKey];
            if (state.device === 'mobile') { cfg.contentMobileX = meta.defaultPosM[0]; cfg.contentMobileY = meta.defaultPosM[1]; }
            else { cfg.contentDesktopX = meta.defaultPosD[0]; cfg.contentDesktopY = meta.defaultPosD[1]; }
            markDirty(); layoutEditorStage(); return;
        }
        if (t.dataset.resetFocal && state.activeSceneKey) {
            const meta = SCENE_MAP[state.activeSceneKey];
            const cfg = state.workingScenes[state.activeSceneKey];
            if (state.device === 'mobile') { cfg.focalMobileX = meta.defaultFocalM[0]; cfg.focalMobileY = meta.defaultFocalM[1]; }
            else { cfg.focalDesktopX = meta.defaultFocalD[0]; cfg.focalDesktopY = meta.defaultFocalD[1]; }
            markDirty(); renderEditor(); return;
        }
        if (t.dataset.resetTypo && state.activeSceneKey) {
            const cfg = state.workingScenes[state.activeSceneKey];
            // Isolated typography reset: never alters focal or content position
            if (state.device === 'mobile') cfg.typographyMobile = null;
            else cfg.typographyDesktop = null;
            markDirty(); renderEditor(); return;
        }
        if (t.id === 'btnRestoreSceneDefault' && state.activeSceneKey) {
            const meta = SCENE_MAP[state.activeSceneKey];
            const cfg = state.workingScenes[state.activeSceneKey];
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
            markDirty(); renderEditor();
            showToast('Đã khôi phục bố cục & kiểu chữ mặc định cho phân cảnh.');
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
        if (t.id === 'btnConfirmPublish') {
            try {
                const note = document.getElementById('hpPublishNote')?.value || null;
                const res = await apiFetch('/publish', {
                    method: 'POST',
                    body: JSON.stringify({ expectedStateVersion: state.server.stateVersion, changeNote: note })
                });
                state.server = res.state;
                state.workingScenes = cloneScenes(res.state.draftPayload);
                state.dirty = false;
                document.getElementById('hpPublishModal').hidden = true;
                renderOverview();
                showToast(`Đã xuất bản phiên bản #${res.publishedRevisionNumber}.`);
            } catch (err) {
                showBanner('error', err.message);
                document.getElementById('hpPublishModal').hidden = true;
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
                state.workingScenes = cloneScenes(updated.draftPayload);
                state.dirty = false;
                document.getElementById('hpHistoryBackdrop').hidden = true;
                document.getElementById('hpHistoryDrawer').hidden = true;
                renderOverview();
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
                state.workingScenes = cloneScenes(updated.draftPayload);
                state.dirty = false;
                document.getElementById('hpHistoryBackdrop').hidden = true;
                document.getElementById('hpHistoryDrawer').hidden = true;
                renderOverview();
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
    });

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

    document.addEventListener('input', (e) => {
        if (!state.activeSceneKey) return;
        const cfg = state.workingScenes[state.activeSceneKey];
        const meta = SCENE_MAP[state.activeSceneKey];
        const isMobile = state.device === 'mobile';
        const el = e.target;

        if (el.id === 'hpFocalX' || el.id === 'hpFocalY') {
            const v = clampPct(el.value);
            if (el.id === 'hpFocalX') {
                if (isMobile) cfg.focalMobileX = v; else cfg.focalDesktopX = v;
                document.getElementById('hpFocalXVal').textContent = v + '%';
            } else {
                if (isMobile) cfg.focalMobileY = v; else cfg.focalDesktopY = v;
                document.getElementById('hpFocalYVal').textContent = v + '%';
            }
            const img = document.getElementById('hpStageImg');
            if (img) img.style.objectPosition = `${isMobile ? cfg.focalMobileX : cfg.focalDesktopX}% ${isMobile ? cfg.focalMobileY : cfg.focalDesktopY}%`;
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
            cfg[el.dataset.copyField] = el.value;
            markDirty();
            layoutEditorStage();
        }
    });

    document.addEventListener('change', (e) => {
        if (!state.activeSceneKey) return;
        if (e.target.id === 'hpTypoFont') updateTypoField('fontFamily', e.target.value || null);
        if (e.target.id === 'hpTypoWeight') updateTypoField('fontWeight', e.target.value || null);
    });

    window.addEventListener('resize', () => {
        if (state.activeSceneKey) layoutEditorStage();
        if (!document.getElementById('hpPreviewModal')?.hidden) syncPreviewFrame();
    });

    loadState();
})();
