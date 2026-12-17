import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';

const adminJsPath = path.resolve(
    process.cwd(),
    'src/main/resources/static/js/admin/homepage-admin.js'
);
const scrimJsPath = path.resolve(
    process.cwd(),
    'src/main/resources/static/js/home/home-scrim.js'
);
const adminJsCode = fs.readFileSync(adminJsPath, 'utf8');
const scrimJsCode = fs.readFileSync(scrimJsPath, 'utf8');

function createHarness(fetchImpl, options = {}) {
    const elements = new Map();
    const clickListeners = [];
    const changeListeners = [];
    const inputListeners = [];
    const dropListeners = [];
    const loadedFontFaces = [];
    let layoutRecalcCount = 0;

    function makeEl(id, extra = {}) {
        const el = {
            id,
            hidden: extra.hidden ?? false,
            disabled: extra.disabled ?? false,
            innerHTML: '',
            textContent: '',
            value: '',
            files: [],
            dataset: extra.dataset || {},
            attrs: {},
            style: { setProperty() {}, removeProperty() {} },
            clientWidth: 1000,
            clientHeight: 700,
            src: '',
            classList: {
                _set: new Set(),
                add(c) { this._set.add(c); },
                remove(c) { this._set.delete(c); },
                toggle(c, on) { if (on) this._set.add(c); else this._set.delete(c); },
                contains(c) { return this._set.has(c); }
            },
            setAttribute(k, v) { this.attrs[k] = v; },
            getAttribute(name) {
                if (name === 'data-api-base') return '/admin/homepage/api';
                if (name === 'data-preview-url') return '/admin/homepage/preview';
                if (name === 'data-can-manage-rights') return options.canManageRights ? 'true' : 'false';
                if (name === 'content') return extra.content || '';
                return this.attrs[name] || null;
            },
            removeAttribute(name) { delete this.attrs[name]; },
            pause() { this.paused = true; },
            load() { this.loadedCleared = true; },
            appendChild(child) { this.lastAppended = child; },
            remove() {},
            click() {},
            submit() { this.submitted = true; },
            addEventListener() {},
            querySelector() { return null; },
            querySelectorAll() { return []; },
            closest(sel) {
                if (sel.includes('[data-pick-media]') && this.dataset.pickMedia) return this;
                if (sel.includes('#hpUploadDropzone') && (this.id === 'hpUploadDropzone' || this.className === 'hp-video-frame-card' || this.className === 'hp-upload-preview-card')) return this;
                if (sel.includes('button') && (this.id || this.dataset.openPicker || this.dataset.openBgPicker || this.dataset.pickerKind || this.dataset.editScene || this.dataset.pickerTab || this.dataset.edDevice || this.dataset.edTheme || this.dataset.edTab || this.dataset.edMode || this.dataset.edVp || this.dataset.clearSlot || this.dataset.clearBg || this.dataset.openRightsAsset || this.dataset.prepAspect || this.dataset.resetFocal || this.dataset.scrimAnchor || this.dataset.scrimColor || this.dataset.resetScrim || this.dataset.tbMode || this.dataset.tbColor || this.dataset.resetTb || this.dataset.duplicateScene)) return this;
                if (sel.includes('[data-close-modal]') && this.dataset.closeModal) return this;
                return null;
            }
        };
        if (id) elements.set(id, el);
        return el;
    }

    const ids = [
        'hpAdminApp', 'hpPublishedBadge', 'hpDraftBadge', 'hpSummaryTimestamp',
        'btnSaveDraft', 'hpBannerHost', 'hpSceneListHost', 'hpEditorBackdrop',
        'hpEditorDrawer', 'hpEditorTitle', 'hpEditorHeaderControls', 'hpEditorBody', 'hpMediaModal',
        'hpMediaModalTitle', 'hpMediaModalBody', 'hpMediaModalStatus', 'btnConfirmMediaPick',
        'btnCancelMediaPick', 'btnCloseMediaModal', 'tabPickerUpload', 'tabPickerLibrary',
        'hpUploadFileInput', 'hpToastRegion', 'hpPreviewModal',
        'hpPreviewStage', 'hpPreviewFrameShell', 'hpPreviewIframe',
        'hpWorkingPreviewForm', 'hpWorkingPreviewPayload', 'hpWorkingPreviewTheme',
        'btnPreviewSourceWorking', 'btnEditorSaveDraft', 'btnCloseEditor',
        'btnOpenPreview', 'btnEditorPreview'
    ];
    ids.forEach((id) => makeEl(id, {
        hidden: id.includes('Modal') || id.includes('Drawer') || id.includes('Backdrop'),
        disabled: id === 'btnConfirmMediaPick' || id === 'btnSaveDraft',
        dataset: id === 'tabPickerUpload'
            ? { pickerTab: 'upload' }
            : (id === 'tabPickerLibrary' ? { pickerTab: 'library' } : {})
    }));

    const document = {
        getElementById: (id) => elements.get(id) || null,
        querySelector: (sel) => {
            if (sel === 'meta[name="_csrf"]') return { getAttribute: () => 'csrf-tok' };
            if (sel === 'meta[name="_csrf_header"]') return { getAttribute: () => 'X-CSRF-TOKEN' };
            return null;
        },
        querySelectorAll: () => [],
        createElement: () => makeEl(''),
        addEventListener: (type, fn) => {
            if (type === 'click') clickListeners.push(fn);
            if (type === 'change') changeListeners.push(fn);
            if (type === 'input') inputListeners.push(fn);
            if (type === 'drop') dropListeners.push(fn);
        },
        fonts: {
            add: (face) => { loadedFontFaces.push(face); },
            ready: Promise.resolve()
        }
    };

    class MockFontFace {
        constructor(family, source, descriptors) {
            this.family = family;
            this.source = source;
            this.descriptors = descriptors;
            this.loaded = false;
        }
        async load() {
            this.loaded = true;
            return this;
        }
    }

    const windowObj = {
        FontFace: MockFontFace,
        XMLHttpRequest: options.XMLHttpRequest || undefined,
        KiemLaiAdminGeometryAdapter: {
            LOGICAL_VIEWPORTS: { 'desktop-16-10': { width: 1280, height: 800 }, 'mobile-390': { width: 390, height: 844 } },
            computeVisualScale: () => { layoutRecalcCount += 1; return 0.5; },
            computeSafeBounds: () => ({ safeLeft: 128, safeRight: 128, safeTop: 80, safeBottom: 80, width: 1280, height: 800 }),
            computePlacement: () => ({ left: 128, top: 80, travelX: 500, travelY: 300, overflowX: false, overflowY: false }),
            computeSnapTargets: () => ({ x: [], y: [] })
        },
        addEventListener: () => {}
    };

    class MockFormData {
        constructor() { this.entries = []; }
        append(k, v) { this.entries.push([k, v]); }
    }

    const revokedUrls = [];
    const ctx = vm.createContext({
        window: windowObj,
        document,
        fetch: fetchImpl,
        FormData: MockFormData,
        URL: {
            createObjectURL: () => 'blob:mock-preview-1',
            revokeObjectURL: (u) => revokedUrls.push(u)
        },
        URLSearchParams,
        setTimeout: () => 0,
        clearTimeout: () => {},
        console
    });
    vm.runInContext(scrimJsCode, ctx);
    vm.runInContext(adminJsCode, ctx);

    async function click(targetEl) {
        for (const fn of clickListeners) {
            await fn({ target: targetEl });
        }
        await new Promise((r) => setImmediate(r));
    }

    async function selectFile(file) {
        const input = elements.get('hpUploadFileInput');
        input.files = [file];
        for (const fn of changeListeners) {
            await fn({ target: input });
        }
        await new Promise((r) => setImmediate(r));
    }

    async function changeEl(el) {
        for (const fn of changeListeners) {
            await fn({ target: el });
        }
        await new Promise((r) => setImmediate(r));
    }

    async function inputEl(el) {
        for (const fn of inputListeners) {
            await fn({ target: el });
        }
        await new Promise((r) => setImmediate(r));
    }

    async function dropFile(targetEl, file) {
        let prevented = false;
        for (const fn of dropListeners) {
            await fn({
                target: targetEl,
                preventDefault() { prevented = true; },
                dataTransfer: { files: [file] }
            });
        }
        await new Promise((r) => setImmediate(r));
        return prevented;
    }

    return { elements, makeEl, click, selectFile, changeEl, inputEl, dropFile, loadedFontFaces, revokedUrls, getLayoutRecalcCount: () => layoutRecalcCount };
}

function defaultStatePayload(heroDeskAssetId = null, heroMobAssetId = null) {
    const scenes = {};
    for (const k of ['HERO', 'NOVEL', 'SCREEN', 'WIKI', 'COMMUNITY', 'FOOTER']) {
        scenes[k] = {
            desktopImageAssetId: k === 'HERO' ? heroDeskAssetId : null,
            desktopImageVersionId: null,
            mobileImageAssetId: k === 'HERO' ? heroMobAssetId : null,
            mobileImageVersionId: null,
            focalDesktopX: 50, focalDesktopY: 48, focalMobileX: 50, focalMobileY: 42,
            contentDesktopX: k === 'FOOTER' ? null : 50,
            contentDesktopY: k === 'FOOTER' ? null : 10,
            contentMobileX: k === 'FOOTER' ? null : 50,
            contentMobileY: k === 'FOOTER' ? null : 96,
            heading: k, subtitle: '', tagline: '', description: '', ctaLabel: '', altText: ''
        };
    }
    return {
        stateVersion: 1,
        publishedRevisionNumber: 0,
        usingBuiltInDefaults: true,
        draftPayload: { scenes },
        referencedMedia: {},
        history: [],
        publishValidation: { blockers: [], warnings: [] }
    };
}

test('VIS-AUDIT-01: loads all 6 self-hosted WOFF2 faces for Source Serif 4 (400/600/700) and Be Vietnam Pro (400/500/700) with zero external URLs or kl-ds-* links', async () => {
    const h = createHarness(async () => ({ ok: true, status: 200, json: async () => defaultStatePayload() }));
    await new Promise((r) => setImmediate(r));

    assert.equal(h.loadedFontFaces.length, 6);
    const specs = h.loadedFontFaces.map((f) => `${f.family}|${f.descriptors.weight}|${f.descriptors.style}`);
    assert.deepEqual(specs, [
        'Source Serif 4|400|normal',
        'Source Serif 4|600|normal',
        'Source Serif 4|700|normal',
        'Be Vietnam Pro|400|normal',
        'Be Vietnam Pro|500|normal',
        'Be Vietnam Pro|700|normal'
    ]);
    for (const face of h.loadedFontFaces) {
        assert.match(face.source, /^url\('\/fonts\/(source-serif-4|be-vietnam-pro)\/[^']+\.woff2'\) format\('woff2'\)$/);
        assert.doesNotMatch(face.source, /https?:\/\//);
        assert.equal(face.loaded, true);
    }
    assert.doesNotMatch(adminJsCode, /kl-ds-(tokens|fonts|foundation|components)\.css/);
});

test('SMOKE-F01 / HOME06C1 picker UX: empty slot defaults to Upload tab; switching to Library shows clear Vietnamese empty state', async () => {
    let mediaFetchCalls = 0;
    const h = createHarness(async (url) => {
        if (url.endsWith('/state')) {
            return { ok: true, status: 200, json: async () => defaultStatePayload() };
        }
        if (url.includes('/media-candidates')) {
            mediaFetchCalls += 1;
            return { ok: true, status: 200, json: async () => ({ items: [], hasMore: false, upperBound: '2026-12-16T10:00:00Z' }) };
        }
        throw new Error('Unexpected URL: ' + url);
    });
    await new Promise((r) => setImmediate(r));

    await h.click(h.makeEl('', { dataset: { editScene: 'HERO' } }));
    await h.click(h.makeEl('', { dataset: { openPicker: 'DESKTOP_IMAGE' } }));

    // Empty slot defaults to Upload tab without triggering any upload or premature library fetch
    assert.equal(h.elements.get('hpMediaModal').hidden, false);
    assert.equal(h.elements.get('tabPickerUpload').classList.contains('is-active'), true);
    assert.equal(h.elements.get('btnConfirmMediaPick').disabled, true);
    assert.equal(mediaFetchCalls, 0);

    // Switch to Library tab -> fetches paginated candidates and displays empty state
    await h.click(h.elements.get('tabPickerLibrary'));
    assert.equal(mediaFetchCalls, 1);
    assert.match(h.elements.get('hpMediaModalBody').innerHTML, /Chưa có tài sản Media nào gắn thẻ "homepage"/);
    assert.equal(h.elements.get('hpMediaModalStatus').textContent, '0 tài sản khả dụng');
    assert.equal(h.elements.get('btnConfirmMediaPick').disabled, true);

    await h.click(h.elements.get('btnCancelMediaPick'));
    assert.equal(h.elements.get('hpMediaModal').hidden, true);
    assert.equal(h.elements.get('btnConfirmMediaPick').disabled, true);
});

test('SMOKE-F01 picker UX: server 500 with raw Java exception message displays safe Vietnamese feedback, never raw NPE', async () => {
    const h = createHarness(async (url) => {
        if (url.endsWith('/state')) {
            return { ok: true, status: 200, json: async () => defaultStatePayload('existing-asset-id') };
        }
        if (url.includes('/media-candidates')) {
            return {
                ok: false,
                status: 500,
                json: async () => ({ message: 'Created before upper bound cannot be null.' })
            };
        }
        throw new Error('Unexpected URL: ' + url);
    });
    await new Promise((r) => setImmediate(r));

    await h.click(h.makeEl('', { dataset: { editScene: 'HERO' } }));
    await h.click(h.makeEl('', { dataset: { openPicker: 'DESKTOP_IMAGE' } }));

    const bodyHtml = h.elements.get('hpMediaModalBody').innerHTML;
    assert.doesNotMatch(bodyHtml, /Created before upper bound/i);
    assert.doesNotMatch(bodyHtml, /NullPointerException/i);
    assert.match(bodyHtml, /Không thể tải danh sách tài sản Media/);
    assert.equal(h.elements.get('hpMediaModalStatus').textContent, 'Không thể tải danh sách');
    assert.equal(h.elements.get('btnConfirmMediaPick').disabled, true);
});

test('HOME06C1 upload UX: file validation, non-auto-upload selection, CSRF upload with progress, working-state attach without auto-save/publish, and stale isolation', async () => {
    const uploadRequests = [];
    let draftSaved = false;
    let published = false;
    const uploadedDto = {
        assetId: 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        currentVersionId: 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb',
        currentVersionNumber: 1,
        originalFilename: 'hero-new.webp',
        thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/v1/hero-new.webp',
        publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/hero-new.webp',
        visibility: 'PUBLIC',
        rightsStatus: 'PENDING_RIGHTS',
        publishEligible: false
    };

    class MockXhr {
        constructor() {
            this.headers = {};
            this.upload = {};
            this.aborted = false;
        }
        open(method, url) { this.method = method; this.url = url; }
        setRequestHeader(k, v) { this.headers[k] = v; }
        abort() { this.aborted = true; if (this.onabort) this.onabort(); }
        send(body) {
            uploadRequests.push({ method: this.method, url: this.url, headers: this.headers, body });
            if (this.upload.onprogress) this.upload.onprogress({ lengthComputable: true, loaded: 50, total: 100 });
            this.status = 201;
            this.responseText = JSON.stringify(uploadedDto);
            if (this.onload) this.onload();
        }
    }

    const mobileAssetId = '99999999-9999-9999-9999-999999999999';
    const h = createHarness(async (url) => {
        if (url.endsWith('/state')) return { ok: true, status: 200, json: async () => defaultStatePayload(null, mobileAssetId) };
        if (url.endsWith('/draft')) { draftSaved = true; return { ok: true, status: 200, json: async () => defaultStatePayload() }; }
        if (url.endsWith('/publish')) { published = true; return { ok: true, status: 200, json: async () => ({}) }; }
        throw new Error('Unexpected URL: ' + url);
    }, { XMLHttpRequest: MockXhr });
    await new Promise((r) => setImmediate(r));

    await h.click(h.makeEl('', { dataset: { editScene: 'HERO' } }));
    await h.click(h.makeEl('', { dataset: { openPicker: 'DESKTOP_IMAGE' } }));

    // 1. Invalid file rejected client-side without calling server
    await h.selectFile({ name: 'bad.gif', type: 'image/gif', size: 1200 });
    assert.match(h.elements.get('hpMediaModalBody').innerHTML, /Chỉ hỗ trợ ảnh định dạng JPG, PNG hoặc WEBP/);
    assert.equal(h.elements.get('btnConfirmMediaPick').disabled, true);
    assert.equal(uploadRequests.length, 0);

    // 2. Valid file selection enables confirm button WITHOUT auto-uploading
    await h.selectFile({ name: 'hero-new.webp', type: 'image/webp', size: 120000 });
    assert.equal(h.elements.get('btnConfirmMediaPick').disabled, false);
    assert.equal(uploadRequests.length, 0);

    // 3. Explicit confirm uploads with CSRF header, closes modal, marks dirty, preserves Mobile slot, never auto-saves/publishes
    await h.click(h.elements.get('btnConfirmMediaPick'));
    assert.equal(uploadRequests.length, 1);
    assert.equal(uploadRequests[0].method, 'POST');
    assert.equal(uploadRequests[0].url, '/admin/homepage/api/media-upload');
    assert.equal(uploadRequests[0].headers['X-CSRF-TOKEN'], 'csrf-tok');
    assert.equal(h.elements.get('hpMediaModal').hidden, true);
    assert.equal(h.elements.get('btnSaveDraft').disabled, false);
    assert.equal(draftSaved, false);
    assert.equal(published, false);
    assert.ok(h.revokedUrls.includes('blob:mock-preview-1'));
    // Verify Hero Desktop updated while Hero Mobile remained intact
    assert.match(h.elements.get('hpEditorBody').innerHTML, /hero-new\.webp/);
    assert.doesNotMatch(h.elements.get('hpEditorBody').innerHTML, /Chưa có ảnh Mobile/);
});

test('HOME06C1 upload failure & stale isolation: 502 error shows safe Vietnamese feedback; stale upload after modal close does not attach to another scene', async () => {
    let pendingXhr = null;
    class ControlledXhr {
        constructor() {
            this.headers = {};
            this.upload = {};
            this.aborted = false;
        }
        open(method, url) { this.method = method; this.url = url; }
        setRequestHeader(k, v) { this.headers[k] = v; }
        abort() { this.aborted = true; if (this.onabort) this.onabort(); }
        send() { pendingXhr = this; }
        finish(status, body) {
            this.status = status;
            this.responseText = JSON.stringify(body);
            if (this.onload) this.onload();
        }
    }

    const h = createHarness(async (url) => {
        if (url.endsWith('/state')) return { ok: true, status: 200, json: async () => defaultStatePayload() };
        throw new Error('Unexpected URL: ' + url);
    }, { XMLHttpRequest: ControlledXhr });
    await new Promise((r) => setImmediate(r));

    await h.click(h.makeEl('', { dataset: { editScene: 'HERO' } }));
    await h.click(h.makeEl('', { dataset: { openPicker: 'DESKTOP_IMAGE' } }));
    await h.selectFile({ name: 'fail.png', type: 'image/png', size: 2048 });
    const firstUploadDone = h.click(h.elements.get('btnConfirmMediaPick'));
    await new Promise((r) => setImmediate(r));
    assert.ok(pendingXhr);

    // Simulate 502 failure from provider
    pendingXhr.finish(502, { code: 'MEDIA_UPLOAD_FAILED', message: 'Không thể tải ảnh lên kho lưu trữ Media lúc này.' });
    await firstUploadDone;
    assert.equal(h.elements.get('hpMediaModal').hidden, false);
    assert.match(h.elements.get('hpMediaModalBody').innerHTML, /Không thể tải ảnh lên kho lưu trữ Media/);
    assert.equal(h.elements.get('btnSaveDraft').disabled, true);

    // Retry upload, then close modal & switch to NOVEL before response returns -> stale response must be ignored
    const secondUploadDone = h.click(h.elements.get('btnConfirmMediaPick'));
    await new Promise((r) => setImmediate(r));
    const staleXhr = pendingXhr;
    await h.click(h.elements.get('btnCancelMediaPick'));
    await secondUploadDone;
    assert.equal(staleXhr.aborted, true);
    await h.click(h.makeEl('', { dataset: { editScene: 'NOVEL' } }));

    // Even if a late onload fires after abort/switch, NOVEL and draft dirty state remain untouched
    staleXhr.finish(201, {
        assetId: 'dddddddd-dddd-dddd-dddd-dddddddddddd',
        currentVersionId: 'eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee',
        currentVersionNumber: 1,
        originalFilename: 'late-hero.webp',
        thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/late.webp',
        visibility: 'PUBLIC',
        rightsStatus: 'PENDING_RIGHTS',
        publishEligible: false
    });
    await new Promise((r) => setImmediate(r));
    assert.equal(h.elements.get('btnSaveDraft').disabled, true);
    assert.doesNotMatch(h.elements.get('hpEditorBody').innerHTML, /late-hero\.webp/);
});

test('HOME06C1 library pagination: Load More fetches page 2 using exact keyset cursor and allows selection', async () => {
    const requestedUrls = [];
    const c1 = { assetId: '11111111-1111-1111-1111-111111111111', currentVersionId: '22222222-2222-2222-2222-222222222222', currentVersionNumber: 1, originalFilename: 'older.webp', thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/older.webp', visibility: 'PUBLIC', rightsStatus: 'PUBLIC_RIGHTS_APPROVED', publishEligible: true };
    const c2 = { assetId: '33333333-3333-3333-3333-333333333333', currentVersionId: '44444444-4444-4444-4444-444444444444', currentVersionNumber: 1, originalFilename: 'newer.webp', thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/newer.webp', visibility: 'PUBLIC', rightsStatus: 'PENDING_RIGHTS', publishEligible: false };

    const h = createHarness(async (url) => {
        requestedUrls.push(url);
        if (url.endsWith('/state')) return { ok: true, status: 200, json: async () => defaultStatePayload(c1.assetId) };
        if (url.includes('afterAssetId=')) {
            return { ok: true, status: 200, json: async () => ({ items: [c2], hasMore: false, upperBound: '2026-12-16T10:00:00Z', nextAfterCreatedAt: null, nextAfterAssetId: null }) };
        }
        if (url.includes('/media-candidates')) {
            return { ok: true, status: 200, json: async () => ({ items: [c1], hasMore: true, upperBound: '2026-12-16T10:00:00Z', nextAfterCreatedAt: '2026-12-16T09:00:00Z', nextAfterAssetId: c1.assetId }) };
        }
        throw new Error('Unexpected URL: ' + url);
    });
    await new Promise((r) => setImmediate(r));

    await h.click(h.makeEl('', { dataset: { editScene: 'HERO' } }));
    await h.click(h.makeEl('', { dataset: { openPicker: 'DESKTOP_IMAGE' } }));
    assert.match(h.elements.get('hpMediaModalBody').innerHTML, /older\.webp/);
    assert.match(h.elements.get('hpMediaModalBody').innerHTML, /btnLoadMoreMedia/);

    await h.click(h.makeEl('btnLoadMoreMedia'));
    assert.match(h.elements.get('hpMediaModalBody').innerHTML, /newer\.webp/);
    assert.ok(requestedUrls.some((u) => u.includes('afterAssetId=' + c1.assetId)));

    await h.click(h.makeEl('', { dataset: { pickMedia: c2.assetId } }));
    assert.equal(h.elements.get('btnConfirmMediaPick').disabled, false);
    assert.match(h.elements.get('hpMediaModalStatus').textContent, /newer\.webp/);
});

test('HOME06C2B V3 video UX: capability matrix, public-storage ack gate, MP4 upload, poster preservation, detach-only Xóa video, and motion preview cleanup', async () => {
    const uploadCalls = [];
    const fetchedUrls = [];
    const videoDto = {
        assetId: 'vvvvvvvv-1111-1111-1111-111111111111',
        currentVersionId: 'vvvvvvvv-2222-2222-2222-222222222222',
        currentVersionNumber: 1,
        mediaType: 'VIDEO',
        visibility: 'PUBLIC',
        status: 'ACTIVE',
        originalFilename: 'hero-loop.mp4',
        mimeType: 'video/mp4',
        sizeBytes: 1_500_000,
        publicDeliveryUrl: 'https://home-media.kiemlaiuni.com/homepage/videos/hero-v1',
        thumbnailUrl: null,
        protectedMediaSource: false,
        rightsStatus: 'PENDING_RIGHTS',
        publishEligible: false
    };

    class VideoMockXhr {
        constructor() { this.headers = {}; this.upload = {}; }
        open(method, url) { this.method = method; this.url = url; }
        setRequestHeader(k, v) { this.headers[k] = v; }
        abort() {}
        send(body) {
            uploadCalls.push({ method: this.method, url: this.url, headers: this.headers, entries: body.entries });
            this.status = 201;
            this.responseText = JSON.stringify(videoDto);
            if (this.onload) this.onload();
        }
    }

    const posterId = '11111111-aaaa-aaaa-aaaa-aaaaaaaaaaaa';
    const baseState = defaultStatePayload(posterId, null);
    baseState.referencedMedia[posterId] = {
        assetId: posterId, currentVersionId: '22222222-aaaa-aaaa-aaaa-aaaaaaaaaaaa', currentVersionNumber: 1,
        mediaType: 'IMAGE', visibility: 'PUBLIC', status: 'ACTIVE', originalFilename: 'hero-poster.webp',
        publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/hero-poster.webp',
        rightsStatus: 'PUBLIC_RIGHTS_APPROVED', publishEligible: true
    };

    const h = createHarness(async (url) => {
        fetchedUrls.push(url);
        if (url.endsWith('/state')) return { ok: true, status: 200, json: async () => baseState };
        if (url.includes('/media-candidates')) return { ok: true, status: 200, json: async () => ({ items: [videoDto], hasMore: false }) };
        throw new Error('Unexpected URL: ' + url);
    }, { XMLHttpRequest: VideoMockXhr });
    await new Promise((r) => setImmediate(r));

    // 1. FOOTER never exposes video option inside unified Thay nền modal
    await h.click(h.makeEl('', { dataset: { editScene: 'FOOTER' } }));
    assert.match(h.elements.get('hpEditorBody').innerHTML, /data-open-bg-picker="primary"/);
    assert.doesNotMatch(h.elements.get('hpEditorBody').innerHTML, /data-open-picker="DESKTOP_VIDEO"/);
    await h.click(h.makeEl('', { dataset: { openBgPicker: 'primary' } }));
    assert.doesNotMatch(h.elements.get('hpMediaModalBody').innerHTML, /data-picker-kind="VIDEO"/);
    await h.click(h.elements.get('btnCancelMediaPick'));

    // 2. HERO Desktop supports video via unified Thay nền; HERO Mobile does NOT
    await h.click(h.makeEl('', { dataset: { editScene: 'HERO' } }));
    assert.match(h.elements.get('hpEditorBody').innerHTML, /data-open-bg-picker="primary"/);
    await h.click(h.makeEl('', { dataset: { edDevice: 'mobile' } }));
    await h.click(h.makeEl('', { dataset: { openBgPicker: 'primary' } }));
    assert.doesNotMatch(h.elements.get('hpMediaModalBody').innerHTML, /data-picker-kind="VIDEO"/);
    await h.click(h.elements.get('btnCancelMediaPick'));
    await h.click(h.makeEl('', { dataset: { edDevice: 'desktop' } }));

    // 3. Open unified Thay nền picker -> switch to Video chuyển động -> Library queries mediaType=VIDEO&tag=homepage.video
    await h.click(h.makeEl('', { dataset: { openBgPicker: 'primary' } }));
    assert.equal(h.elements.get('tabPickerUpload').textContent, 'Tải lên');
    assert.match(h.elements.get('hpMediaModalBody').innerHTML, /data-picker-kind="VIDEO"/);
    await h.click(h.makeEl('', { dataset: { pickerKind: 'VIDEO' } }));
    await h.click(h.elements.get('tabPickerLibrary'));
    assert.ok(fetchedUrls.some((u) => u.includes('mediaType=VIDEO') && u.includes('tag=homepage.video')));
    await h.click(h.elements.get('tabPickerUpload'));

    // 4. Rejects non-MP4 (GIF) and enables confirm directly once valid MP4 selected (no manual rights checkbox)
    await h.selectFile({ name: 'bad.gif', type: 'image/gif', size: 1000 });
    assert.match(h.elements.get('hpMediaModalBody').innerHTML, /Chỉ hỗ trợ video định dạng MP4/);
    await h.selectFile({ name: 'hero-loop.mp4', type: 'video/mp4', size: 1_500_000 });
    assert.equal(h.elements.get('btnConfirmMediaPick').disabled, false);

    // 5. Upload succeeds to /media-upload-video, attaches video, preserves manual poster (generatePoster NOT sent), shows NO pending-approval pill
    await h.click(h.elements.get('btnConfirmMediaPick'));
    assert.equal(uploadCalls.length, 1);
    assert.equal(uploadCalls[0].url, '/admin/homepage/api/media-upload-video');
    assert.ok(!uploadCalls[0].entries.some(([k, v]) => k === 'generatePoster' && v === 'true'));
    const editorHtml = h.elements.get('hpEditorBody').innerHTML;
    assert.match(editorHtml, /hero-loop\.mp4/);
    assert.match(editorHtml, /hero-poster\.webp/);
    assert.doesNotMatch(editorHtml, /Chờ duyệt quyền sử dụng/);
    assert.doesNotMatch(editorHtml, /Quyền sử dụng/);
    assert.match(editorHtml, /Xem thử video/);

    // 6. Toggle motion preview renders single muted <video>; Xóa video detaches cleanly while keeping poster intact
    await h.click(h.makeEl('btnToggleEditorVideoPreview'));
    assert.match(h.elements.get('hpEditorBody').innerHTML, /<video id="hpStageVideo"[^>]*muted loop autoplay playsinline/);
    await h.click(h.makeEl('', { dataset: { clearSlot: 'DESKTOP_VIDEO' } }));
    assert.doesNotMatch(h.elements.get('hpEditorBody').innerHTML, /hero-loop\.mp4/);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /hero-poster\.webp/);
});

test('HOME06C2B-CLOSE01 Addendum: no manual rights-approval UI; REVOKED indicator remains visible; upload progress distinguishes transfer vs server processing', async () => {
    let capturedXhr = null;
    class ControllableXhr {
        constructor() { this.headers = {}; this.upload = {}; capturedXhr = this; }
        open(method, url) { this.method = method; this.url = url; }
        setRequestHeader(k, v) { this.headers[k] = v; }
        abort() { this.aborted = true; }
        send(body) { this.body = body; }
    }

    const revokedId = 'rrrrrrrr-1111-1111-1111-111111111111';
    const revokedVer = 'rrrrrrrr-2222-2222-2222-222222222222';
    const baseState = defaultStatePayload(revokedId, null);
    baseState.draftPayload.scenes.HERO.desktopImageVersionId = revokedVer;
    baseState.referencedMedia[revokedId] = {
        assetId: revokedId, currentVersionId: revokedVer, currentVersionNumber: 1,
        mediaType: 'IMAGE', visibility: 'PUBLIC', status: 'ACTIVE', originalFilename: 'revoked-hero.jpg',
        publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/revoked-hero.jpg',
        thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/v1/revoked-hero.jpg',
        rightsStatus: 'REVOKED', publishEligible: false
    };

    const h = createHarness(async (url) => {
        if (url.endsWith('/state')) return { ok: true, status: 200, json: async () => baseState };
        if (url.includes('/media-candidates')) return { ok: true, status: 200, json: async () => ({ items: [], hasMore: false }) };
        throw new Error('Unexpected URL: ' + url);
    }, { XMLHttpRequest: ControllableXhr });
    await new Promise((r) => setImmediate(r));

    // 1. Revoked asset shows concise Đã thu hồi indicator, NEVER Quyền sử dụng button or modal
    await h.click(h.makeEl('', { dataset: { editScene: 'HERO' } }));
    assert.match(h.elements.get('hpEditorBody').innerHTML, /Đã thu hồi/);
    assert.doesNotMatch(h.elements.get('hpEditorBody').innerHTML, /Quyền sử dụng/);
    assert.doesNotMatch(h.elements.get('hpEditorBody').innerHTML, /data-open-rights-asset/);

    // 2. Upload progress transitions: 45% transfer -> 100% / upload.onload = Đang xử lý tài nguyên… (NOT success yet!) -> HTTP 201 = Tải lên thành công
    await h.click(h.makeEl('', { dataset: { openPicker: 'DESKTOP_IMAGE' } }));
    await h.click(h.elements.get('tabPickerUpload'));
    await h.selectFile({ name: 'hero-390kb.jpg', type: 'image/jpeg', size: 399360 });
    const uploadClickPromise = h.click(h.elements.get('btnConfirmMediaPick'));
    await new Promise((r) => setImmediate(r));

    // Transfer at 45%
    capturedXhr.upload.onprogress({ lengthComputable: true, loaded: 45, total: 100 });
    assert.match(h.elements.get('hpMediaModalStatus').textContent, /Đang tải lên… 45%/);
    assert.equal(h.elements.get('btnConfirmMediaPick').disabled, true);

    // Browser finishes sending 100% -> must enter server-processing state, NOT claim success!
    capturedXhr.upload.onprogress({ lengthComputable: true, loaded: 100, total: 100 });
    assert.equal(h.elements.get('hpMediaModalStatus').textContent, 'Đang xử lý tài nguyên…');
    assert.doesNotMatch(h.elements.get('hpMediaModalBody').innerHTML, /Tải lên thành công/);
    assert.equal(h.elements.get('hpMediaModal').hidden, false);

    // Server returns HTTP 201 -> attaches asset & shows success toast
    capturedXhr.status = 201;
    capturedXhr.responseText = JSON.stringify({
        assetId: '7c10c7a3-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: '99999999-2222-4444-8888-bbbbbbbbbbbb',
        currentVersionNumber: 1,
        mediaType: 'IMAGE', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'hero-390kb.jpg', mimeType: 'image/jpeg', sizeBytes: 399360,
        publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/hero-390kb.jpg',
        thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/v1/hero-390kb.jpg',
        protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    });
    capturedXhr.onload();
    await uploadClickPromise;

    assert.equal(h.elements.get('hpMediaModal').hidden, true);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /hero-390kb\.jpg/);
    assert.match(h.elements.get('hpToastRegion').lastAppended.textContent, /Tải lên thành công/);
});

test('HOME06C2B-CLOSE01 Artwork & Video Lifecycle: Upload -> Select -> Save Draft -> Overview -> Reopen -> Saved Draft Preview -> Reload -> Reopen preserves metadata and artwork', async () => {
    const heroDeskId = '7c10c7a3-1111-4444-8888-aaaaaaaaaaaa';
    const heroDeskVer = '99999999-2222-4444-8888-bbbbbbbbbbbb';
    const heroMobId = 'mmmmmmmm-1111-4444-8888-cccccccccccc';
    const heroMobVer = 'mmmmmmmm-2222-4444-8888-dddddddddddd';
    const heroVidId = 'vvvvvvvv-1111-4444-8888-eeeeeeeeeeee';
    const heroVidVer = 'vvvvvvvv-2222-4444-8888-ffffffffffff';
    const novelId = 'nnnnnnnn-1111-4444-8888-111111111111';
    const novelVer = 'nnnnnnnn-2222-4444-8888-222222222222';

    const uploadedImgDto = {
        assetId: heroDeskId, currentVersionId: heroDeskVer, currentVersionNumber: 1,
        mediaType: 'IMAGE', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'hero-sky-390kb.jpg', mimeType: 'image/jpeg', sizeBytes: 399360,
        publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/hero-sky-390kb.jpg',
        thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/v1/hero-sky-390kb.jpg',
        protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };
    const uploadedVidDto = {
        assetId: heroVidId, currentVersionId: heroVidVer, currentVersionNumber: 1,
        mediaType: 'VIDEO', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'hero-loop.mp4', mimeType: 'video/mp4', sizeBytes: 1_500_000,
        publicDeliveryUrl: 'https://home-media.kiemlaiuni.com/homepage/videos/hero-loop-v1',
        thumbnailUrl: null,
        protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };

    // Initial persisted DB state has HERO Mobile + NOVEL Desktop; HERO Desktop is empty
    let persistedDraftScenes = defaultStatePayload(null, heroMobId).draftPayload.scenes;
    persistedDraftScenes.HERO.mobileImageVersionId = heroMobVer;
    persistedDraftScenes.NOVEL.desktopImageAssetId = novelId;
    persistedDraftScenes.NOVEL.desktopImageVersionId = novelVer;
    let stateVersion = 1;

    const fullMediaDb = {
        [heroDeskId]: uploadedImgDto,
        [heroMobId]: {
            assetId: heroMobId, currentVersionId: heroMobVer, currentVersionNumber: 1,
            mediaType: 'IMAGE', visibility: 'PUBLIC', status: 'ACTIVE', originalFilename: 'hero-mobile.webp',
            publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/hero-mobile.webp',
            thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/v1/hero-mobile.webp',
            protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
        },
        [heroVidId]: uploadedVidDto,
        [novelId]: {
            assetId: novelId, currentVersionId: novelVer, currentVersionNumber: 1,
            mediaType: 'IMAGE', visibility: 'PUBLIC', status: 'ACTIVE', originalFilename: 'novel-bg.webp',
            publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/novel-bg.webp',
            thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/v1/novel-bg.webp',
            protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
        }
    };

    const buildServerState = (omitPinnedMetadataForEdgeCase = false) => {
        const refMedia = {};
        if (!omitPinnedMetadataForEdgeCase) {
            Object.values(persistedDraftScenes).forEach((s) => {
                [s.desktopImageAssetId, s.mobileImageAssetId, s.desktopVideoAssetId, s.mobileVideoAssetId]
                    .filter(Boolean)
                    .forEach((id) => { if (fullMediaDb[id]) refMedia[id] = fullMediaDb[id]; });
            });
        }
        return {
            stateVersion, hasPublishedRevision: false, hasDraftChanges: true,
            draftPayload: { schemaVersion: 2, scenes: JSON.parse(JSON.stringify(persistedDraftScenes)) },
            publishedPayload: defaultStatePayload().publishedPayload,
            publishValidation: { blockers: [], warnings: [] },
            referencedMedia: refMedia,
            history: []
        };
    };

    class LifecycleMockXhr {
        constructor() { this.headers = {}; this.upload = {}; }
        open(m, url) { this.url = url; }
        setRequestHeader(k, v) { this.headers[k] = v; }
        abort() {}
        send() {
            this.status = 201;
            this.responseText = JSON.stringify(this.url.endsWith('/media-upload-video') ? uploadedVidDto : uploadedImgDto);
            if (this.onload) this.onload();
        }
    }

    const savedBodies = [];
    // Edge case: first save returns persisted draft with ONLY pinned (assetId, versionId) and empty referencedMedia;
    // subsequent reload returns full server-hydrated referencedMedia.
    const makeFetch = () => async (url, opts) => {
        if (url.endsWith('/state')) return { ok: true, status: 200, json: async () => buildServerState(false) };
        if (url.endsWith('/draft') && opts?.method === 'POST') {
            const parsed = JSON.parse(opts.body);
            savedBodies.push(parsed);
            persistedDraftScenes = JSON.parse(JSON.stringify(parsed.scenes));
            stateVersion += 1;
            const omitMeta = savedBodies.length === 1;
            return { ok: true, status: 200, json: async () => buildServerState(omitMeta) };
        }
        throw new Error('Unexpected URL: ' + url);
    };

    const h1 = createHarness(makeFetch(), { XMLHttpRequest: LifecycleMockXhr });
    await new Promise((r) => setImmediate(r));

    // 1. Open HERO editor, upload Desktop JPEG & Desktop MP4
    await h1.click(h1.makeEl('', { dataset: { editScene: 'HERO' } }));
    await h1.click(h1.makeEl('', { dataset: { openPicker: 'DESKTOP_IMAGE' } }));
    await h1.selectFile({ name: 'hero-sky-390kb.jpg', type: 'image/jpeg', size: 399360 });
    await h1.click(h1.elements.get('btnConfirmMediaPick'));

    await h1.click(h1.makeEl('', { dataset: { openPicker: 'DESKTOP_VIDEO' } }));
    await h1.selectFile({ name: 'hero-loop.mp4', type: 'video/mp4', size: 1_500_000 });
    await h1.click(h1.elements.get('btnConfirmMediaPick'));

    // 2. Save draft from inside open editor (edge case: server returns pinned refs only without referencedMedia)
    await h1.click(h1.elements.get('btnEditorSaveDraft'));
    assert.equal(savedBodies.length, 1);
    assert.equal(savedBodies[0].scenes.HERO.desktopImageAssetId, heroDeskId);
    assert.equal(savedBodies[0].scenes.HERO.desktopImageVersionId, heroDeskVer);
    assert.equal(savedBodies[0].scenes.HERO.mobileImageAssetId, heroMobId);
    assert.equal(savedBodies[0].scenes.HERO.desktopVideoAssetId, heroVidId);
    assert.equal(savedBodies[0].scenes.HERO.desktopVideoVersionId, heroVidVer);
    assert.equal(savedBodies[0].scenes.NOVEL.desktopImageAssetId, novelId);
    assert.doesNotMatch(JSON.stringify(savedBodies[0]), /blob:/);

    // 3. After Save Draft: editable canvas, filename, video & overview thumbnail MUST remain visible (NEVER "Chưa chọn ảnh Desktop"!)
    const editorAfterSave = h1.elements.get('hpEditorBody').innerHTML;
    assert.match(editorAfterSave, /id="hpStageImg"[^>]*https:\/\/res\.cloudinary\.com\/demo\/image\/upload\/v1\/hero-sky-390kb\.jpg/);
    assert.match(editorAfterSave, /hero-sky-390kb\.jpg · v1/);
    assert.match(editorAfterSave, /hero-loop\.mp4 · v1/);
    assert.doesNotMatch(editorAfterSave, /Chưa chọn ảnh Desktop/);
    assert.doesNotMatch(editorAfterSave, /blob:/);
    assert.match(h1.elements.get('hpSceneListHost').innerHTML, /w_600\/v1\/hero-sky-390kb\.jpg/);
    assert.match(h1.elements.get('hpSceneListHost').innerHTML, /w_600\/v1\/hero-mobile\.webp/);
    assert.match(h1.elements.get('hpSceneListHost').innerHTML, /w_600\/v1\/novel-bg\.webp/);

    // 4. Close and reopen editor -> artwork & video still intact; Mobile slot independent
    await h1.click(h1.elements.get('btnCloseEditor'));
    await h1.click(h1.makeEl('', { dataset: { editScene: 'HERO' } }));
    assert.match(h1.elements.get('hpEditorBody').innerHTML, /hero-sky-390kb\.jpg · v1/);
    assert.match(h1.elements.get('hpEditorBody').innerHTML, /id="hpStageImg"/);
    await h1.click(h1.makeEl('', { dataset: { edDevice: 'mobile' } }));
    assert.match(h1.elements.get('hpEditorBody').innerHTML, /hero-mobile\.webp · v1/);

    // 5. Saved draft preview targets /admin/homepage/preview?theme=light&source=draft
    await h1.click(h1.elements.get('btnOpenPreview'));
    assert.match(h1.elements.get('hpPreviewIframe').src, /\/admin\/homepage\/preview\?theme=light&source=draft/);

    // 6. Full page reload (fresh JS runtime with empty client memory) -> restores saved artwork & video from server /state!
    const hReloaded = createHarness(makeFetch(), { XMLHttpRequest: LifecycleMockXhr });
    await new Promise((r) => setImmediate(r));
    assert.match(hReloaded.elements.get('hpSceneListHost').innerHTML, /w_600\/v1\/hero-sky-390kb\.jpg/);
    await hReloaded.click(hReloaded.makeEl('', { dataset: { editScene: 'HERO' } }));
    const reloadedEditorHtml = hReloaded.elements.get('hpEditorBody').innerHTML;
    assert.match(reloadedEditorHtml, /id="hpStageImg"[^>]*https:\/\/res\.cloudinary\.com\/demo\/image\/upload\/v1\/hero-sky-390kb\.jpg/);
    assert.match(reloadedEditorHtml, /hero-sky-390kb\.jpg · v1/);
    assert.match(reloadedEditorHtml, /hero-loop\.mp4 · v1/);
    assert.doesNotMatch(reloadedEditorHtml, /Chưa chọn ảnh Desktop/);
});

test('HOME06C2C-CLOSE02 video picker UX: displays Desktop/Mobile requirements before selection, distinguishes processing vs 504 server timeout, preserves selected file and allows 1-click retry', async () => {
    let currentXhr = null;
    let attemptCount = 0;
    class RetryableVideoXhr {
        constructor() { this.headers = {}; this.upload = {}; currentXhr = this; }
        open(method, url) { this.method = method; this.url = url; }
        setRequestHeader(k, v) { this.headers[k] = v; }
        abort() { this.aborted = true; }
        send(body) {
            attemptCount += 1;
            this.body = body;
        }
    }

    const uploadedVideo = {
        assetId: 'cccccccc-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: 'cccccccc-2222-4444-8888-bbbbbbbbbbbb',
        currentVersionNumber: 1,
        mediaType: 'VIDEO', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: '剑来 from rednote web.mp4', mimeType: 'video/mp4', sizeBytes: 1_580_000,
        publicDeliveryUrl: 'https://home-media.kiemlaiuni.com/homepage/videos/retry-ok-v1',
        thumbnailUrl: null, protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };

    const h = createHarness(async (url) => {
        if (url.endsWith('/state')) return { ok: true, status: 200, json: async () => defaultStatePayload() };
        throw new Error('Unexpected URL: ' + url);
    }, { XMLHttpRequest: RetryableVideoXhr });
    await new Promise((r) => setImmediate(r));

    // 1. Desktop video picker displays clear Desktop requirements BEFORE file selection
    await h.click(h.makeEl('', { dataset: { editScene: 'HERO' } }));
    await h.click(h.makeEl('', { dataset: { openPicker: 'DESKTOP_VIDEO' } }));
    const desktopHtml = h.elements.get('hpMediaModalBody').innerHTML;
    assert.match(desktopHtml, /Yêu cầu video nền \(Desktop\)/);
    assert.match(desktopHtml, /H\.264/);
    assert.match(desktopHtml, /không âm thanh/);
    assert.match(desktopHtml, /10 MB/);
    assert.match(desktopHtml, /1–15 giây/);
    assert.match(desktopHtml, /640×360 – 1920×1080 px/);
    assert.match(desktopHtml, /≤ 8 Mbps/);

    // 2. Select valid MP4 and trigger upload -> transfer -> processing state
    await h.selectFile({ name: '剑来 from rednote web.mp4', type: 'video/mp4', size: 1_580_000 });
    const firstAttempt = h.click(h.elements.get('btnConfirmMediaPick'));
    await new Promise((r) => setImmediate(r));
    assert.equal(attemptCount, 1);

    currentXhr.upload.onprogress({ lengthComputable: true, loaded: 100, total: 100 });
    assert.equal(h.elements.get('hpMediaModalStatus').textContent, 'Đang kiểm tra & xử lý video…');

    // 3. Server returns HTTP 504 VIDEO_PROBE_TIMEOUT -> displays server error (NOT oversized video), preserves file, enables retry button
    currentXhr.status = 504;
    currentXhr.responseText = JSON.stringify({
        code: 'VIDEO_PROBE_TIMEOUT',
        message: 'Quá thời gian phân tích tệp video trên máy chủ. Vui lòng thử tải lên lại sau giây lát.'
    });
    currentXhr.onload();
    await firstAttempt;

    assert.equal(h.elements.get('hpMediaModal').hidden, false);
    const errorHtml = h.elements.get('hpMediaModalBody').innerHTML;
    assert.match(errorHtml, /Lỗi máy chủ:/);
    assert.match(errorHtml, /Quá thời gian phân tích tệp video trên máy chủ/);
    assert.doesNotMatch(errorHtml, /ngắn và nhẹ hơn/);
    assert.match(errorHtml, /剑来 from rednote web\.mp4/);
    assert.equal(h.elements.get('btnConfirmMediaPick').disabled, false);
    assert.equal(h.elements.get('btnConfirmMediaPick').textContent, 'Thử tải lên lại');

    // 4. Click 1-click retry without re-selecting file -> succeeds and attaches video
    const retryAttempt = h.click(h.elements.get('btnConfirmMediaPick'));
    await new Promise((r) => setImmediate(r));
    assert.equal(attemptCount, 2);
    currentXhr.status = 201;
    currentXhr.responseText = JSON.stringify(uploadedVideo);
    currentXhr.onload();
    await retryAttempt;

    assert.equal(h.elements.get('hpMediaModal').hidden, true);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /剑来 from rednote web\.mp4/);

    // 5. Mobile video picker (NOVEL Mobile) displays Mobile-specific limits
    await h.click(h.makeEl('', { dataset: { editScene: 'NOVEL' } }));
    await h.click(h.makeEl('', { dataset: { edDevice: 'mobile' } }));
    await h.click(h.makeEl('', { dataset: { openPicker: 'MOBILE_VIDEO' } }));
    const mobileHtml = h.elements.get('hpMediaModalBody').innerHTML;
    assert.match(mobileHtml, /Yêu cầu video nền \(Mobile\)/);
    assert.match(mobileHtml, /5 MB/);
    assert.match(mobileHtml, /1–12 giây/);
    assert.match(mobileHtml, /360×480 – 1080×1920 px/);
    assert.match(mobileHtml, /≤ 4 Mbps/);
});

test('HOME06C2C-CLOSE04 simplified video UX: single upload button (no redundant checkboxes), zero auto-upload on select, 1922x1080 auto-normalization preserving native aspect, Desktop 16:10/16:9 single-asset viewport switching without dirty state, and framing persistence', async () => {
    const sentRequests = [];
    let currentXhr = null;
    class Close04MockXhr {
        constructor() { this.headers = {}; this.upload = {}; currentXhr = this; }
        open(method, url) { this.method = method; this.url = url; }
        setRequestHeader(k, v) { this.headers[k] = v; }
        abort() { this.aborted = true; }
        send(body) {
            sentRequests.push({ method: this.method, url: this.url, headers: this.headers, entries: body.entries });
        }
    }

    let persistedDraftScenes = defaultStatePayload().draftPayload.scenes;
    let stateVersion = 1;
    const savedBodies = [];
    const preparedVideoDto = {
        assetId: 'dddddddd-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: 'dddddddd-2222-4444-8888-bbbbbbbbbbbb',
        currentVersionNumber: 1,
        mediaType: 'VIDEO', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'hero-1922x1080.mp4', mimeType: 'video/mp4', sizeBytes: 1_120_000,
        publicDeliveryUrl: 'https://home-media.kiemlaiuni.com/homepage/videos/prepared-v1',
        thumbnailUrl: null, protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };

    const makeFetch = () => async (url, opts) => {
        if (url.endsWith('/state')) {
            return {
                ok: true, status: 200,
                json: async () => ({
                    stateVersion, publishedRevisionNumber: 0, usingBuiltInDefaults: false,
                    draftPayload: { schemaVersion: 2, scenes: JSON.parse(JSON.stringify(persistedDraftScenes)) },
                    referencedMedia: { [preparedVideoDto.assetId]: preparedVideoDto },
                    history: [], publishValidation: { blockers: [], warnings: [] }
                })
            };
        }
        if (url.endsWith('/draft') && opts?.method === 'POST') {
            const parsed = JSON.parse(opts.body);
            savedBodies.push(parsed);
            persistedDraftScenes = JSON.parse(JSON.stringify(parsed.scenes));
            stateVersion += 1;
            return {
                ok: true, status: 200,
                json: async () => ({
                    stateVersion, publishedRevisionNumber: 0, usingBuiltInDefaults: false,
                    draftPayload: { schemaVersion: 2, scenes: JSON.parse(JSON.stringify(persistedDraftScenes)) },
                    referencedMedia: { [preparedVideoDto.assetId]: preparedVideoDto },
                    history: [], publishValidation: { blockers: [], warnings: [] }
                })
            };
        }
        throw new Error('Unexpected URL: ' + url);
    };

    const h = createHarness(makeFetch(), { XMLHttpRequest: Close04MockXhr });
    await new Promise((r) => setImmediate(r));

    // 1. Open HERO Desktop video picker and drop file -> ZERO auto-upload, ZERO redundant confirmation checkbox or toggle!
    await h.click(h.makeEl('', { dataset: { editScene: 'HERO' } }));
    await h.click(h.makeEl('', { dataset: { openPicker: 'DESKTOP_VIDEO' } }));
    const dropzone = h.makeEl('hpUploadDropzone');
    const prevented = await h.dropFile(dropzone, { name: 'hero-1922x1080.mp4', type: 'video/mp4', size: 1_270_000 });
    assert.equal(prevented, true);
    assert.equal(sentRequests.length, 0);
    const modalHtml = h.elements.get('hpMediaModalBody').innerHTML;
    assert.doesNotMatch(modalHtml, /hpConfirmVideoPrepare/);
    assert.doesNotMatch(modalHtml, /hpToggleVideoPrepare/);
    assert.match(modalHtml, /<details[^>]*id="hpVideoAdvancedDisclosure"[^>]*>/);
    assert.doesNotMatch(modalHtml, /id="hpVideoAdvancedDisclosure" open/);
    assert.equal(h.elements.get('btnConfirmMediaPick').disabled, false);

    // Adjust CSS focal framing Y to 28% before clicking upload
    const prepFocalY = h.makeEl('hpPrepFocalY'); prepFocalY.value = '28';
    await h.inputEl(prepFocalY);

    // 2. Click single upload button -> fast path gets 400 with 1922x1080 autoPreparable=true -> automatically continues ONCE to /media-prepare-video with confirmPrepare=true & aspectMode=NATIVE!
    const uploadFlow = h.click(h.elements.get('btnConfirmMediaPick'));
    await new Promise((r) => setImmediate(r));
    assert.equal(sentRequests.length, 1);
    assert.equal(sentRequests[0].url, '/admin/homepage/api/media-upload-video');

    currentXhr.status = 400;
    currentXhr.responseText = JSON.stringify({
        code: 'INVALID_MEDIA_FILE',
        message: 'Kích thước video Desktop hiện là 1922×1080 px (yêu cầu trong khoảng 640×360 đến 1920×1080 px).',
        details: { width: 1922, height: 1080, durationSeconds: 5.5, videoCodec: 'h264', audioStreamCount: 0, sizeBytes: 1_270_000, preparable: true, autoPreparable: true, nativeAspectCompatible: true, durationExceeded: false, failedChecks: ['DIMENSIONS'] }
    });
    currentXhr.onload();
    await new Promise((r) => setImmediate(r));

    assert.equal(sentRequests.length, 2);
    assert.equal(sentRequests[1].url, '/admin/homepage/api/media-prepare-video');
    const prepEntries = Object.fromEntries(sentRequests[1].entries.filter(([k]) => k !== 'file'));
    assert.equal(prepEntries.confirmPrepare, 'true');
    assert.equal(prepEntries.aspectMode, 'NATIVE');
    assert.equal(prepEntries.focalX, '50');
    assert.equal(prepEntries.focalY, '50');
    assert.equal(h.elements.get('hpMediaModalStatus').textContent, 'Đang chuẩn hóa video trên máy chủ…');

    currentXhr.status = 201;
    currentXhr.responseText = JSON.stringify(preparedVideoDto);
    currentXhr.onload();
    await uploadFlow;

    // 3. CSS framing Y=28% carried over without double-crop, Mobile remains untouched, Save Draft persists!
    await h.click(h.makeEl('btnToggleEditorVideoPreview'));
    assert.match(h.elements.get('hpEditorBody').innerHTML, /id="hpStageVideo"[^>]*object-position:50% 28%/);
    await h.click(h.elements.get('btnEditorSaveDraft'));
    assert.equal(savedBodies.length, 1);
    assert.equal(savedBodies[0].scenes.HERO.focalDesktopY, 28);
    assert.equal(savedBodies[0].scenes.HERO.focalMobileY, 42);
    assert.equal(h.elements.get('btnSaveDraft').disabled, true);

    // 4. Switch Desktop viewport 16:10 (1280x800) <-> 16:9 (1280x720): reuses exact same asset/version & focal, triggers 0 uploads, does NOT mark dirty!
    await h.click(h.makeEl('', { dataset: { edVp: 'desktop-16-9' } }));
    assert.equal(sentRequests.length, 2);
    assert.equal(h.elements.get('btnSaveDraft').disabled, true);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /hero-1922x1080\.mp4/);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /id="hpStageVideo"[^>]*object-position:50% 28%/);
    await h.click(h.makeEl('', { dataset: { edVp: 'desktop-16-10' } }));
    assert.equal(h.elements.get('btnSaveDraft').disabled, true);

    // 5. Full reload preserves saved video and framing; Reset framing restores default (50% 48%)
    const hReloaded = createHarness(makeFetch(), { XMLHttpRequest: Close04MockXhr });
    await new Promise((r) => setImmediate(r));
    await hReloaded.click(hReloaded.makeEl('', { dataset: { editScene: 'HERO' } }));
    await hReloaded.click(hReloaded.makeEl('btnToggleEditorVideoPreview'));
    assert.match(hReloaded.elements.get('hpEditorBody').innerHTML, /id="hpStageVideo"[^>]*object-position:50% 28%/);
    await hReloaded.click(hReloaded.makeEl('', { dataset: { resetFocal: 'true' } }));
    assert.match(hReloaded.elements.get('hpEditorBody').innerHTML, /id="hpStageVideo"[^>]*object-position:50% 48%/);
});

test('HOME06C2C-CLOSE04 safety paths: long duration opens Advanced trim without silent slicing, 503 disabled fails safely without retry loop, stale abort prevents duplicate upload, and physical crop avoids double offset', async () => {
    const sentRequests = [];
    let currentXhr = null;
    class SafetyMockXhr {
        constructor() { this.headers = {}; this.upload = {}; currentXhr = this; }
        open(method, url) { this.method = method; this.url = url; }
        setRequestHeader(k, v) { this.headers[k] = v; }
        abort() { this.aborted = true; if (this.onabort) this.onabort(); }
        send(body) {
            sentRequests.push({ method: this.method, url: this.url, entries: body.entries });
        }
    }

    const h = createHarness(async (url) => {
        if (url.endsWith('/state')) return { ok: true, status: 200, json: async () => defaultStatePayload() };
        throw new Error('Unexpected URL: ' + url);
    }, { XMLHttpRequest: SafetyMockXhr });
    await new Promise((r) => setImmediate(r));

    await h.click(h.makeEl('', { dataset: { editScene: 'HERO' } }));
    await h.click(h.makeEl('', { dataset: { openPicker: 'DESKTOP_VIDEO' } }));
    await h.selectFile({ name: 'long-25s.mp4', type: 'video/mp4', size: 2_000_000 });

    // 1. Server reports durationExceeded=true (autoPreparable=false) -> does NOT silently slice; opens Advanced trim and disables submit until user picks trim duration
    const firstTry = h.click(h.elements.get('btnConfirmMediaPick'));
    await new Promise((r) => setImmediate(r));
    assert.equal(sentRequests.length, 1);
    currentXhr.status = 400;
    currentXhr.responseText = JSON.stringify({
        code: 'INVALID_MEDIA_FILE',
        message: 'Thời lượng video nền Desktop hiện là 25.0 giây (yêu cầu trong khoảng 1–15 giây).',
        details: { width: 1280, height: 720, durationSeconds: 25.0, videoCodec: 'h264', audioStreamCount: 0, sizeBytes: 2_000_000, preparable: true, autoPreparable: false, nativeAspectCompatible: true, durationExceeded: true, failedChecks: ['DURATION'] }
    });
    currentXhr.onload();
    await firstTry;

    assert.equal(sentRequests.length, 1);
    assert.match(h.elements.get('hpMediaModalBody').innerHTML, /id="hpVideoAdvancedDisclosure" open/);
    assert.equal(h.elements.get('btnConfirmMediaPick').disabled, true);

    // User enters explicit trim duration (8s) -> enables button, submits ONCE to /media-prepare-video
    const trimStart = h.makeEl('hpPrepTrimStart'); trimStart.value = '3';
    await h.inputEl(trimStart);
    const trimDur = h.makeEl('hpPrepTrimDuration'); trimDur.value = '8';
    await h.inputEl(trimDur);
    assert.equal(h.elements.get('btnConfirmMediaPick').disabled, false);

    const prepTry = h.click(h.elements.get('btnConfirmMediaPick'));
    await new Promise((r) => setImmediate(r));
    assert.equal(sentRequests.length, 2);
    assert.equal(sentRequests[1].url, '/admin/homepage/api/media-prepare-video');

    // 2. Server preparation disabled (503 VIDEO_PREPARE_UNAVAILABLE) -> fails safely with clear guidance, NO automatic retry loop!
    currentXhr.status = 503;
    currentXhr.responseText = JSON.stringify({
        code: 'VIDEO_PREPARE_UNAVAILABLE',
        message: 'Tính năng chuẩn hóa video trực tiếp trên máy chủ hiện đang tắt.'
    });
    currentXhr.onload();
    await prepTry;
    assert.equal(sentRequests.length, 2);
    assert.match(h.elements.get('hpMediaModalBody').innerHTML, /đang tắt/);

    // 3. Stale cancel during auto-prepare transition never triggers duplicate upload
    await h.click(h.elements.get('btnCancelMediaPick'));
    await h.click(h.makeEl('', { dataset: { openPicker: 'DESKTOP_VIDEO' } }));
    await h.selectFile({ name: 'portrait.mp4', type: 'video/mp4', size: 1_200_000 });
    const aspectBtn = h.makeEl('', { dataset: { prepAspect: '16:9' } });
    await h.click(aspectBtn);
    const fy = h.makeEl('hpPrepFocalY'); fy.value = '20';
    await h.inputEl(fy);

    const cropUpload = h.click(h.elements.get('btnConfirmMediaPick'));
    await new Promise((r) => setImmediate(r));
    assert.equal(sentRequests.length, 3);
    const cropEntries = Object.fromEntries(sentRequests[2].entries.filter(([k]) => k !== 'file'));
    assert.equal(cropEntries.aspectMode, '16:9');
    assert.equal(cropEntries.focalY, '20');
    currentXhr.status = 201;
    currentXhr.responseText = JSON.stringify({
        assetId: 'eeeeeeee-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: 'eeeeeeee-2222-4444-8888-bbbbbbbbbbbb',
        currentVersionNumber: 1,
        mediaType: 'VIDEO', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'portrait.mp4', mimeType: 'video/mp4', sizeBytes: 900_000,
        publicDeliveryUrl: 'https://home-media.kiemlaiuni.com/homepage/videos/cropped-v1',
        thumbnailUrl: null, protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    });
    currentXhr.onload();
    await cropUpload;
    // Physical crop baked Y=20 into output video -> scene CSS focal resets to centered 50% 50% (no double crop!)
    await h.click(h.makeEl('btnToggleEditorVideoPreview'));
    assert.match(h.elements.get('hpEditorBody').innerHTML, /id="hpStageVideo"[^>]*object-position:50% 50%/);
});

test('HOME06C2C-CLOSE05-MASTER: unified Thay nền auto-detects file type, auto-generates & refreshes video poster, supports explicit frame, poster-only override, image-replaces-video detach, and survives save/reload', async () => {
    const sentXhrs = [];
    const posterCalls = [];
    const savedPayloads = [];
    let currentState = defaultStatePayload(null, null);

    const video1 = {
        assetId: '10000001-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: '10000002-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionNumber: 1,
        mediaType: 'VIDEO', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'scene-loop-1.mp4', mimeType: 'video/mp4', sizeBytes: 1_200_000,
        publicDeliveryUrl: 'https://home-media.kiemlaiuni.com/homepage/videos/v1',
        thumbnailUrl: null, protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };
    const autoPoster1 = {
        assetId: '20000001-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: '20000002-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionNumber: 1,
        mediaType: 'IMAGE', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'scene-loop-1-poster-1000ms.jpg', mimeType: 'image/jpeg', sizeBytes: 42_000,
        publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/kiemlai/homepage/p1.jpg',
        thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/v1/kiemlai/homepage/p1.jpg',
        protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };
    const explicitPoster = {
        assetId: '20000003-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: '20000004-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionNumber: 1,
        mediaType: 'IMAGE', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'scene-loop-1-poster-2500ms.jpg', mimeType: 'image/jpeg', sizeBytes: 45_000,
        publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/kiemlai/homepage/p2500.jpg',
        thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/v1/kiemlai/homepage/p2500.jpg',
        protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };
    const manualImage = {
        assetId: '30000001-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: '30000002-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionNumber: 1,
        mediaType: 'IMAGE', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'manual-hero.webp', mimeType: 'image/webp', sizeBytes: 88_000,
        publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/kiemlai/homepage/manual.webp',
        thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/v1/kiemlai/homepage/manual.webp',
        protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };
    const video2 = {
        assetId: '10000009-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: '10000010-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionNumber: 1,
        mediaType: 'VIDEO', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'scene-loop-2.mp4', mimeType: 'video/mp4', sizeBytes: 1_100_000,
        publicDeliveryUrl: 'https://home-media.kiemlaiuni.com/homepage/videos/v2',
        thumbnailUrl: null, protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };
    const autoPoster2 = {
        assetId: '20000009-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: '20000010-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionNumber: 1,
        mediaType: 'IMAGE', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'scene-loop-2-poster-1000ms.jpg', mimeType: 'image/jpeg', sizeBytes: 40_000,
        publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/kiemlai/homepage/p2.jpg',
        thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/v1/kiemlai/homepage/p2.jpg',
        protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };

    class UnifiedMockXhr {
        constructor() { this.headers = {}; this.upload = {}; }
        open(method, url) { this.method = method; this.url = url; }
        setRequestHeader(k, v) { this.headers[k] = v; }
        abort() {}
        send(body) {
            const entries = Object.fromEntries(body.entries.filter(([k]) => k !== 'file'));
            sentXhrs.push({ url: this.url, entries });
            this.status = 201;
            if (this.url.endsWith('/media-upload-video')) {
                const isV2 = sentXhrs.filter((r) => r.url.endsWith('/media-upload-video')).length === 2;
                const v = isV2 ? video2 : video1;
                const p = isV2 ? autoPoster2 : autoPoster1;
                this.responseText = JSON.stringify({
                    ...v,
                    generatedPoster: entries.generatePoster === 'true' ? p : null,
                    posterProvenance: entries.generatePoster === 'true'
                        ? { source: 'AUTO_VIDEO_FRAME', sourceVideoAssetId: v.assetId, sourceVideoVersionId: v.currentVersionId, timestampMs: 1000 }
                        : null,
                    posterReused: false
                });
            } else {
                this.responseText = JSON.stringify(manualImage);
            }
            if (this.onload) this.onload();
        }
    }

    const fetchImpl = async (url, init = {}) => {
        if (url.endsWith('/state')) return { ok: true, status: 200, json: async () => currentState };
        if (url.endsWith('/media-video-poster')) {
            const req = JSON.parse(init.body);
            posterCalls.push(req);
            if (req.timestampMs != null) {
                return {
                    ok: true, status: 200,
                    json: async () => ({
                        poster: explicitPoster,
                        provenance: { source: 'EXPLICIT_VIDEO_FRAME', sourceVideoAssetId: req.videoAssetId, sourceVideoVersionId: req.videoVersionId, timestampMs: req.timestampMs },
                        reusedExisting: false
                    })
                };
            }
            return {
                ok: true, status: 200,
                json: async () => ({
                    poster: autoPoster2,
                    provenance: { source: 'AUTO_VIDEO_FRAME', sourceVideoAssetId: req.videoAssetId, sourceVideoVersionId: req.videoVersionId, timestampMs: 1000 },
                    reusedExisting: true
                })
            };
        }
        if (url.includes('/media-candidates')) {
            const isVideo = url.includes('mediaType=VIDEO');
            return { ok: true, status: 200, json: async () => ({ items: isVideo ? [video2] : [manualImage], hasMore: false }) };
        }
        if (url.endsWith('/draft')) {
            const body = JSON.parse(init.body);
            savedPayloads.push(body);
            currentState = {
                ...currentState,
                stateVersion: currentState.stateVersion + 1,
                draftPayload: { schemaVersion: 3, scenes: body.scenes },
                referencedMedia: {
                    ...currentState.referencedMedia,
                    [video1.assetId]: video1,
                    [video2.assetId]: video2,
                    [autoPoster1.assetId]: autoPoster1,
                    [autoPoster2.assetId]: autoPoster2,
                    [explicitPoster.assetId]: explicitPoster,
                    [manualImage.assetId]: manualImage
                }
            };
            return { ok: true, status: 200, json: async () => currentState };
        }
        throw new Error('Unexpected URL: ' + url);
    };

    const h = createHarness(fetchImpl, { XMLHttpRequest: UnifiedMockXhr });
    await new Promise((r) => setImmediate(r));

    // 1. Open HERO Desktop (initially empty): ONE primary Thay nền button, no separate Thay ảnh / Thay video buttons
    await h.click(h.makeEl('', { dataset: { editScene: 'HERO' } }));
    assert.match(h.elements.get('hpEditorBody').innerHTML, /data-open-bg-picker="primary"/);
    assert.doesNotMatch(h.elements.get('hpEditorBody').innerHTML, /Thay video/);

    // 2. Open unified Thay nền (defaults to Ảnh tĩnh), drop/select an MP4 directly -> auto-switches to Video chuyển động! No auto-upload!
    await h.click(h.makeEl('', { dataset: { openBgPicker: 'primary' } }));
    await h.selectFile({ name: 'scene-loop-1.mp4', type: 'video/mp4', size: 1_200_000 });
    assert.equal(sentXhrs.length, 0);
    assert.match(h.elements.get('hpMediaModalBody').innerHTML, /tự động trích xuất ảnh chờ/);

    // 3. Explicit upload -> sends generatePoster=true, attaches video1 + autoPoster1 + AUTO_VIDEO_FRAME provenance!
    await h.click(h.elements.get('btnConfirmMediaPick'));
    assert.equal(sentXhrs.length, 1);
    assert.equal(sentXhrs[0].url, '/admin/homepage/api/media-upload-video');
    assert.equal(sentXhrs[0].entries.generatePoster, 'true');
    assert.match(h.elements.get('hpEditorBody').innerHTML, /scene-loop-1\.mp4/);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /tự động từ video/);

    // 4. Explicit frame timestamp selection under Advanced updates ONLY poster (video1 unchanged)
    const tsInput = h.makeEl('hpPosterTimestampSec'); tsInput.value = '2.5';
    await h.inputEl(tsInput);
    await h.click(h.makeEl('btnApplyPosterFrame'));
    assert.equal(posterCalls.length, 1);
    assert.equal(posterCalls[0].videoAssetId, video1.assetId);
    assert.equal(posterCalls[0].timestampMs, 2500);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /scene-loop-1\.mp4/);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /khung hình tại 2\.5s/);

    // 5. Replacing video when current poster is video-derived automatically refreshes poster for new video!
    await h.click(h.makeEl('', { dataset: { openBgPicker: 'primary' } }));
    await h.click(h.elements.get('tabPickerUpload'));
    await h.selectFile({ name: 'scene-loop-2.mp4', type: 'video/mp4', size: 1_100_000 });
    await h.click(h.elements.get('btnConfirmMediaPick'));
    assert.equal(sentXhrs.length, 2);
    assert.equal(sentXhrs[1].entries.generatePoster, 'true');
    assert.match(h.elements.get('hpEditorBody').innerHTML, /scene-loop-2\.mp4/);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /scene-loop-2-poster-1000ms\.jpg/);

    // 6. Save Draft persists video2 + autoPoster2 + desktopPosterProvenance cleanly; viewport switch 16:10 <-> 16:9 stays clean!
    await h.click(h.elements.get('btnEditorSaveDraft'));
    assert.equal(savedPayloads.length, 1);
    assert.equal(savedPayloads[0].scenes.HERO.desktopVideoAssetId, video2.assetId);
    assert.equal(savedPayloads[0].scenes.HERO.desktopImageAssetId, autoPoster2.assetId);
    assert.equal(savedPayloads[0].scenes.HERO.desktopPosterProvenance.source, 'AUTO_VIDEO_FRAME');
    await h.click(h.makeEl('', { dataset: { edVp: 'desktop-16-9' } }));
    assert.equal(h.elements.get('btnSaveDraft').disabled, true);

    // 7. Poster-only override replaces ONLY fallback image while keeping video2 active!
    await h.click(h.makeEl('', { dataset: { openBgPicker: 'poster-only' } }));
    assert.doesNotMatch(h.elements.get('hpMediaModalBody').innerHTML, /data-picker-kind="VIDEO"/);
    await h.click(h.elements.get('tabPickerLibrary'));
    await h.click(h.makeEl('', { dataset: { pickMedia: manualImage.assetId } }));
    await h.click(h.elements.get('btnConfirmMediaPick'));
    assert.match(h.elements.get('hpEditorBody').innerHTML, /scene-loop-2\.mp4/);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /manual-hero\.webp/);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /ảnh thủ công/);

    // 8. Choosing Ảnh tĩnh from primary Thay nền detaches active VIDEO cleanly (without deleting it)
    await h.click(h.makeEl('', { dataset: { openBgPicker: 'primary' } }));
    await h.click(h.makeEl('', { dataset: { pickerKind: 'IMAGE' } }));
    assert.match(h.elements.get('hpMediaModalBody').innerHTML, /Chọn ảnh tĩnh làm nền chính sẽ gỡ video nền/);
    await h.click(h.elements.get('tabPickerLibrary'));
    await h.click(h.makeEl('', { dataset: { pickMedia: manualImage.assetId } }));
    await h.click(h.elements.get('btnConfirmMediaPick'));
    assert.doesNotMatch(h.elements.get('hpEditorBody').innerHTML, /scene-loop-2\.mp4/);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /manual-hero\.webp/);

    // 9. Selecting existing VIDEO from Media Library reuses poster via /media-video-poster (zero video re-upload)
    await h.click(h.makeEl('', { dataset: { openBgPicker: 'primary' } }));
    await h.click(h.makeEl('', { dataset: { pickerKind: 'VIDEO' } }));
    await h.click(h.elements.get('tabPickerLibrary'));
    await h.click(h.makeEl('', { dataset: { pickMedia: video2.assetId } }));
    await h.click(h.elements.get('btnConfirmMediaPick'));
    // Because manualImage is already an eligible manual image, existing manual poster is preserved!
    assert.match(h.elements.get('hpEditorBody').innerHTML, /scene-loop-2\.mp4/);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /manual-hero\.webp/);
    assert.equal(posterCalls.length, 1);

    // 10. Clear image first, then select video2 from Media Library -> triggers /media-video-poster reuse!
    await h.click(h.makeEl('', { dataset: { clearSlot: 'DESKTOP_VIDEO' } }));
    await h.click(h.makeEl('', { dataset: { clearSlot: 'DESKTOP_IMAGE' } }));
    await h.click(h.makeEl('', { dataset: { openBgPicker: 'primary' } }));
    await h.click(h.makeEl('', { dataset: { pickerKind: 'VIDEO' } }));
    await h.click(h.elements.get('tabPickerLibrary'));
    await h.click(h.makeEl('', { dataset: { pickMedia: video2.assetId } }));
    await h.click(h.elements.get('btnConfirmMediaPick'));
    assert.equal(posterCalls.length, 2);
    assert.equal(posterCalls[1].videoAssetId, video2.assetId);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /scene-loop-2-poster-1000ms\.jpg/);
});

test('HOME06C2C-CLOSE05-MASTER resilience: poster failure preserves video + 1-click retry without video re-upload, and rapid scene switch fences late poster response', async () => {
    let videoUploads = 0;
    let resolveLatePoster = null;
    const video1 = {
        assetId: '50000001-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: '50000002-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionNumber: 1,
        mediaType: 'VIDEO', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'retry-loop.mp4', mimeType: 'video/mp4', sizeBytes: 1_000_000,
        publicDeliveryUrl: 'https://home-media.kiemlaiuni.com/homepage/videos/retry-v1',
        thumbnailUrl: null, protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };
    const recoveredPoster = {
        assetId: '60000001-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: '60000002-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionNumber: 1,
        mediaType: 'IMAGE', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'retry-loop-poster-1000ms.jpg', mimeType: 'image/jpeg', sizeBytes: 38_000,
        publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/kiemlai/homepage/retry-p.jpg',
        thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/v1/kiemlai/homepage/retry-p.jpg',
        protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };

    class PosterFailXhr {
        constructor() { this.headers = {}; this.upload = {}; }
        open(method, url) { this.method = method; this.url = url; }
        setRequestHeader(k, v) { this.headers[k] = v; }
        abort() {}
        send() {
            videoUploads += 1;
            this.status = 201;
            this.responseText = JSON.stringify({
                ...video1,
                generatedPoster: null,
                posterProvenance: null,
                posterError: 'Quá thời gian trích xuất ảnh chờ từ video trên máy chủ.'
            });
            if (this.onload) this.onload();
        }
    }

    let posterCallIndex = 0;
    const h = createHarness(async (url) => {
        if (url.endsWith('/state')) return { ok: true, status: 200, json: async () => defaultStatePayload(null, null) };
        if (url.endsWith('/media-video-poster')) {
            posterCallIndex += 1;
            if (posterCallIndex === 1) {
                return {
                    ok: true, status: 200,
                    json: async () => ({
                        poster: recoveredPoster,
                        provenance: { source: 'AUTO_VIDEO_FRAME', sourceVideoAssetId: video1.assetId, sourceVideoVersionId: video1.currentVersionId, timestampMs: 1000 },
                        reusedExisting: false
                    })
                };
            }
            // Second call stalls so we can switch scenes before it resolves (stale-response fencing test)
            return new Promise((resolve) => {
                resolveLatePoster = () => resolve({
                    ok: true, status: 200,
                    json: async () => ({
                        poster: recoveredPoster,
                        provenance: { source: 'EXPLICIT_VIDEO_FRAME', sourceVideoAssetId: video1.assetId, sourceVideoVersionId: video1.currentVersionId, timestampMs: 3000 },
                        reusedExisting: false
                    })
                });
            });
        }
        throw new Error('Unexpected URL: ' + url);
    }, { XMLHttpRequest: PosterFailXhr });
    await new Promise((r) => setImmediate(r));

    // 1. Upload video when poster extraction fails -> video1 IS attached & preserved, retry button shown!
    await h.click(h.makeEl('', { dataset: { editScene: 'HERO' } }));
    await h.click(h.makeEl('', { dataset: { openBgPicker: 'primary' } }));
    await h.selectFile({ name: 'retry-loop.mp4', type: 'video/mp4', size: 1_000_000 });
    await h.click(h.elements.get('btnConfirmMediaPick'));
    assert.equal(videoUploads, 1);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /retry-loop\.mp4/);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /btnRetryVideoPoster/);

    // 2. Click 1-click retry -> calls /media-video-poster WITHOUT re-uploading video!
    await h.click(h.makeEl('btnRetryVideoPoster'));
    assert.equal(videoUploads, 1);
    assert.equal(posterCallIndex, 1);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /retry-loop-poster-1000ms\.jpg/);
    assert.doesNotMatch(h.elements.get('hpEditorBody').innerHTML, /btnRetryVideoPoster/);

    // 3. Start explicit poster extraction then switch scene to NOVEL before response arrives -> NOVEL must NOT receive HERO's poster!
    const tsInput = h.makeEl('hpPosterTimestampSec'); tsInput.value = '3';
    await h.inputEl(tsInput);
    const pendingClick = h.click(h.makeEl('btnApplyPosterFrame'));
    await new Promise((r) => setImmediate(r));
    await h.click(h.makeEl('', { dataset: { editScene: 'NOVEL' } }));
    assert.ok(typeof resolveLatePoster === 'function');
    resolveLatePoster();
    await pendingClick;
    assert.doesNotMatch(h.elements.get('hpEditorBody').innerHTML, /retry-loop-poster-1000ms\.jpg/);
});

test('HOME06C2C-CLOSE06 async ownership: late poster response NEVER overwrites newer manual poster for same video, independent Desktop/Mobile poster tasks never cancel each other, and failed replacement never relabels old poster', async () => {
    const deferredPosterResolvers = [];
    const video1 = {
        assetId: '70000001-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: '70000002-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionNumber: 1,
        mediaType: 'VIDEO', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'hero-v1.mp4', mimeType: 'video/mp4', sizeBytes: 1_100_000,
        publicDeliveryUrl: 'https://home-media.kiemlaiuni.com/homepage/videos/v1',
        thumbnailUrl: null, protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };
    const video2 = {
        assetId: '70000009-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: '70000010-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionNumber: 1,
        mediaType: 'VIDEO', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'hero-v2.mp4', mimeType: 'video/mp4', sizeBytes: 1_100_000,
        publicDeliveryUrl: 'https://home-media.kiemlaiuni.com/homepage/videos/v2',
        thumbnailUrl: null, protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };
    const manualPoster = {
        assetId: '80000001-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: '80000002-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionNumber: 1,
        mediaType: 'IMAGE', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'manual-override.webp', mimeType: 'image/webp', sizeBytes: 55_000,
        publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/kiemlai/homepage/manual.webp',
        thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/v1/kiemlai/homepage/manual.webp',
        protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };
    const lateAutoPoster = {
        assetId: '90000001-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: '90000002-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionNumber: 1,
        mediaType: 'IMAGE', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'late-auto-poster-2000ms.jpg', mimeType: 'image/jpeg', sizeBytes: 40_000,
        publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/kiemlai/homepage/late.jpg',
        thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/v1/kiemlai/homepage/late.jpg',
        protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };
    const mobileAutoPoster = {
        assetId: '91000001-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionId: '91000002-1111-4444-8888-aaaaaaaaaaaa',
        currentVersionNumber: 1,
        mediaType: 'IMAGE', visibility: 'PUBLIC', status: 'ACTIVE',
        originalFilename: 'mobile-poster-1500ms.jpg', mimeType: 'image/jpeg', sizeBytes: 36_000,
        publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/kiemlai/homepage/mob.jpg',
        thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/w_600/v1/kiemlai/homepage/mob.jpg',
        protectedMediaSource: false, rightsStatus: 'PENDING_RIGHTS', publishEligible: true
    };

    const baseState = defaultStatePayload(null, null);
    baseState.draftPayload.scenes.NOVEL.desktopVideoEnabled = true;
    baseState.draftPayload.scenes.NOVEL.desktopVideoAssetId = video1.assetId;
    baseState.draftPayload.scenes.NOVEL.desktopVideoVersionId = video1.currentVersionId;
    baseState.draftPayload.scenes.NOVEL.mobileVideoEnabled = true;
    baseState.draftPayload.scenes.NOVEL.mobileVideoAssetId = video2.assetId;
    baseState.draftPayload.scenes.NOVEL.mobileVideoVersionId = video2.currentVersionId;
    baseState.referencedMedia[video1.assetId] = video1;
    baseState.referencedMedia[video2.assetId] = video2;

    const h = createHarness(async (url, init = {}) => {
        if (url.endsWith('/state')) return { ok: true, status: 200, json: async () => baseState };
        if (url.includes('/media-candidates')) {
            return { ok: true, status: 200, json: async () => ({ items: [manualPoster], hasMore: false }) };
        }
        if (url.endsWith('/media-video-poster')) {
            const req = JSON.parse(init.body);
            return new Promise((resolve) => {
                deferredPosterResolvers.push({ req, resolve });
            });
        }
        throw new Error('Unexpected URL: ' + url);
    });
    await new Promise((r) => setImmediate(r));

    // 1. Start Desktop explicit poster extraction on NOVEL (video1) -> stays in flight
    await h.click(h.makeEl('', { dataset: { editScene: 'NOVEL' } }));
    const tsDesk = h.makeEl('hpPosterTimestampSec'); tsDesk.value = '2';
    await h.inputEl(tsDesk);
    const deskPending = h.click(h.makeEl('btnApplyPosterFrame'));
    await new Promise((r) => setImmediate(r));
    assert.equal(deferredPosterResolvers.length, 1);

    // 2. While Desktop poster is in flight, start an INDEPENDENT Mobile poster request on NOVEL (video2)
    await h.click(h.makeEl('', { dataset: { edDevice: 'mobile' } }));
    const tsMob = h.makeEl('hpPosterTimestampSec'); tsMob.value = '1.5';
    await h.inputEl(tsMob);
    const mobPending = h.click(h.makeEl('btnApplyPosterFrame'));
    await new Promise((r) => setImmediate(r));
    assert.equal(deferredPosterResolvers.length, 2);

    // 3. Switch back to Desktop and manually override fallback image via poster-only (video1 UNCHANGED!)
    await h.click(h.makeEl('', { dataset: { edDevice: 'desktop' } }));
    await h.click(h.makeEl('', { dataset: { openBgPicker: 'poster-only' } }));
    await h.click(h.elements.get('tabPickerLibrary'));
    await h.click(h.makeEl('', { dataset: { pickMedia: manualPoster.assetId } }));
    await h.click(h.elements.get('btnConfirmMediaPick'));
    assert.match(h.elements.get('hpEditorBody').innerHTML, /manual-override\.webp/);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /ảnh thủ công/);

    // 4. Now resolve BOTH deferred poster promises:
    //    - Desktop lateAutoPoster MUST BE FENCED (manual-override.webp stays untouched!)
    //    - Mobile mobileAutoPoster MUST SUCCEED (independent device was NOT cancelled!)
    deferredPosterResolvers[0].resolve({
        ok: true, status: 200,
        json: async () => ({
            poster: lateAutoPoster,
            provenance: { source: 'EXPLICIT_VIDEO_FRAME', sourceVideoAssetId: video1.assetId, sourceVideoVersionId: video1.currentVersionId, timestampMs: 2000 },
            reusedExisting: false
        })
    });
    deferredPosterResolvers[1].resolve({
        ok: true, status: 200,
        json: async () => ({
            poster: mobileAutoPoster,
            provenance: { source: 'EXPLICIT_VIDEO_FRAME', sourceVideoAssetId: video2.assetId, sourceVideoVersionId: video2.currentVersionId, timestampMs: 1500 },
            reusedExisting: false
        })
    });
    await Promise.all([deskPending, mobPending]);

    // Desktop STILL has manual-override.webp (late poster fenced!)
    assert.match(h.elements.get('hpEditorBody').innerHTML, /manual-override\.webp/);
    assert.doesNotMatch(h.elements.get('hpEditorBody').innerHTML, /late-auto-poster-2000ms\.jpg/);

    // Mobile RECEIVED its independent poster cleanly!
    await h.click(h.makeEl('', { dataset: { edDevice: 'mobile' } }));
    assert.match(h.elements.get('hpEditorBody').innerHTML, /mobile-poster-1500ms\.jpg/);
});

test('HOME06C2C-CLOSE06 Addendum Scrim UX: collapsed by default, Mobile 390x844 has no oversized white wash, live preview updates TOP/BOTTOM/color/off, Desktop & Mobile independent, and survives Save/Reload', async () => {
    const savedBodies = [];
    let serverState = defaultStatePayload(null, null);

    const fetchImpl = async (url, init = {}) => {
        if (url.endsWith('/state')) return { ok: true, status: 200, json: async () => serverState };
        if (url.endsWith('/draft')) {
            const body = JSON.parse(init.body);
            savedBodies.push(body);
            serverState = {
                ...serverState,
                stateVersion: serverState.stateVersion + 1,
                draftPayload: { schemaVersion: 3, scenes: body.scenes }
            };
            return { ok: true, status: 200, json: async () => serverState };
        }
        throw new Error('Unexpected URL: ' + url);
    };

    const h = createHarness(fetchImpl);
    await new Promise((r) => setImmediate(r));

    // 1. Open NOVEL on Mobile (390x844): inline Lớp phủ (Mobile) inside Nền tab (zero accordion!), restrained <=38% default scrim
    await h.click(h.makeEl('', { dataset: { editScene: 'NOVEL' } }));
    await h.click(h.makeEl('', { dataset: { edDevice: 'mobile' } }));
    const mobileHtml = h.elements.get('hpEditorBody').innerHTML;
    assert.match(mobileHtml, /id="hpScrimSection"/);
    assert.doesNotMatch(mobileHtml, /id="hpScrimDisclosure"/);
    assert.match(mobileHtml, /id="hpStageScrim"/);
    assert.doesNotMatch(mobileHtml, /rgba\(244, 241, 236, 0\.99\)/);

    // 2. Customize Mobile scrim: TOP anchor, custom color #3A245B, opacity 65%, height 45%, softness 80%, offset 10%
    await h.click(h.makeEl('', { dataset: { scrimAnchor: 'TOP' } }));
    const colorEl = h.makeEl('hpScrimColor'); colorEl.value = '#3a245b';
    await h.inputEl(colorEl);
    const opEl = h.makeEl('hpScrimOpacity'); opEl.value = '65';
    await h.inputEl(opEl);
    const hEl = h.makeEl('hpScrimHeight'); hEl.value = '45';
    await h.inputEl(hEl);
    const sEl = h.makeEl('hpScrimSoftness'); sEl.value = '80';
    await h.inputEl(sEl);
    const oEl = h.makeEl('hpScrimOffset'); oEl.value = '10';
    await h.inputEl(oEl);

    // Re-render to inspect serialized stage scrim style
    await h.click(h.makeEl('', { dataset: { edDevice: 'desktop' } }));
    // Desktop scrim remains independent (still Mặc định!)
    assert.match(h.elements.get('hpEditorBody').innerHTML, /Lớp phủ \(Desktop\)/);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /id="hpScrimStatusBadge">Mặc định</);
    // Turn Desktop scrim explicitly OFF
    const toggleDesk = h.makeEl('hpScrimEnabled'); toggleDesk.checked = false;
    await h.changeEl(toggleDesk);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /id="hpScrimStatusBadge">Tắt</);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /id="hpStageScrim"[^>]*style="background:none;"/);

    // 3. Save Draft persists independent scrimDesktop (disabled) & scrimMobile (TOP #3A245B 65%)!
    await h.click(h.elements.get('btnEditorSaveDraft'));
    assert.equal(savedBodies.length, 1);
    assert.equal(savedBodies[0].scenes.NOVEL.scrimDesktop.enabled, false);
    assert.equal(savedBodies[0].scenes.NOVEL.scrimMobile.enabled, true);
    assert.equal(savedBodies[0].scenes.NOVEL.scrimMobile.anchor, 'TOP');
    assert.equal(savedBodies[0].scenes.NOVEL.scrimMobile.color, '#3A245B');
    assert.equal(savedBodies[0].scenes.NOVEL.scrimMobile.opacityPercent, 65);
    assert.equal(savedBodies[0].scenes.NOVEL.scrimMobile.heightPercent, 45);
    assert.equal(savedBodies[0].scenes.NOVEL.scrimMobile.softnessPercent, 80);
    assert.equal(savedBodies[0].scenes.NOVEL.scrimMobile.offsetPercent, 10);

    // 4. Reload restores persisted scrims identically on Mobile & Desktop!
    const hReloaded = createHarness(fetchImpl);
    await new Promise((r) => setImmediate(r));
    await hReloaded.click(hReloaded.makeEl('', { dataset: { editScene: 'NOVEL' } }));
    assert.match(hReloaded.elements.get('hpEditorBody').innerHTML, /id="hpScrimStatusBadge">Tắt</);
    await hReloaded.click(hReloaded.makeEl('', { dataset: { edDevice: 'mobile' } }));
    assert.match(hReloaded.elements.get('hpEditorBody').innerHTML, /#3A245B/);
    assert.match(hReloaded.elements.get('hpEditorBody').innerHTML, /rgba\(58,36,91,0\.650\)/);
    assert.doesNotMatch(hReloaded.elements.get('hpEditorBody').innerHTML, /id="hpStageScrim"[^>]*mask-image/);

    // 5. CLOSE08C/CLOSE08D UAT-F01: All 4 anchor buttons (TOP, BOTTOM, LEFT, RIGHT) selectable; LEFT/RIGHT switch coverage label with zero cross-axis mask
    assert.match(hReloaded.elements.get('hpEditorBody').innerHTML, /data-scrim-anchor="LEFT"/);
    assert.match(hReloaded.elements.get('hpEditorBody').innerHTML, /data-scrim-anchor="RIGHT"/);
    await hReloaded.click(hReloaded.makeEl('', { dataset: { scrimAnchor: 'LEFT' } }));
    const leftHtml = hReloaded.elements.get('hpEditorBody').innerHTML;
    assert.match(leftHtml, /id="hpScrimSpanLabel">Chiều rộng vùng phủ</);
    assert.match(leftHtml, /linear-gradient\(90deg, rgba\(58,36,91,/);
    assert.doesNotMatch(leftHtml, /id="hpStageScrim"[^>]*mask-image/);
    await hReloaded.click(hReloaded.makeEl('', { dataset: { scrimAnchor: 'RIGHT' } }));
    const rightHtml = hReloaded.elements.get('hpEditorBody').innerHTML;
    assert.match(rightHtml, /id="hpScrimSpanLabel">Chiều rộng vùng phủ</);
    assert.match(rightHtml, /linear-gradient\(270deg, rgba\(58,36,91,/);
    await hReloaded.click(hReloaded.elements.get('btnEditorSaveDraft'));
    assert.equal(savedBodies[savedBodies.length - 1].scenes.NOVEL.scrimMobile.anchor, 'RIGHT');
});

test('CLOSE07-MASTER: Canvas-first 3-tab studio, direct Gỡ nền, contextual video poster controls, and non-dirty Light/Dark theme parity', async () => {
    const deskImgId = '77777777-7777-7777-7777-777777777701';
    const deskImgVer = '77777777-7777-7777-7777-777777777702';
    const mobImgId = '77777777-7777-7777-7777-777777777703';
    const mobImgVer = '77777777-7777-7777-7777-777777777704';
    const serverState = defaultStatePayload(null, null);
    serverState.draftPayload.scenes.NOVEL.desktopImageAssetId = deskImgId;
    serverState.draftPayload.scenes.NOVEL.desktopImageVersionId = deskImgVer;
    serverState.draftPayload.scenes.NOVEL.mobileImageAssetId = mobImgId;
    serverState.draftPayload.scenes.NOVEL.mobileImageVersionId = mobImgVer;
    serverState.referencedMedia = {
        [deskImgId]: {
            assetId: deskImgId, currentVersionId: deskImgVer, currentVersionNumber: 1,
            mediaType: 'IMAGE', originalFilename: 'novel-desk.webp',
            publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/novel-desk.webp',
            thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/v1/novel-desk.webp',
            rightsStatus: 'APPROVED', publishEligible: true
        },
        [mobImgId]: {
            assetId: mobImgId, currentVersionId: mobImgVer, currentVersionNumber: 1,
            mediaType: 'IMAGE', originalFilename: 'novel-mob.webp',
            publicDeliveryUrl: 'https://res.cloudinary.com/demo/image/upload/v1/novel-mob.webp',
            thumbnailUrl: 'https://res.cloudinary.com/demo/image/upload/v1/novel-mob.webp',
            rightsStatus: 'APPROVED', publishEligible: true
        }
    };

    const fetchImpl = async (url) => {
        if (url.endsWith('/state')) return { ok: true, status: 200, json: async () => serverState };
        throw new Error('Unexpected URL: ' + url);
    };

    const h = createHarness(fetchImpl);
    await new Promise((r) => setImmediate(r));

    // 1. Open NOVEL -> split-pane layout, 3 tabs (Nền / Chữ / Nội dung), direct Thay nền & Gỡ nền (no hidden advanced disclosure!)
    await h.click(h.makeEl('', { dataset: { editScene: 'NOVEL' } }));
    const bgHtml = h.elements.get('hpEditorBody').innerHTML;
    assert.match(bgHtml, /class="hp-studio-layout"/);
    assert.match(bgHtml, /data-ed-tab="background"/);
    assert.match(bgHtml, /data-ed-tab="text"/);
    assert.match(bgHtml, /data-ed-tab="content"/);
    assert.match(bgHtml, /data-open-bg-picker="primary"[^>]*>Thay nền</);
    assert.match(bgHtml, /data-clear-bg="device"[^>]*>Gỡ nền</);
    assert.doesNotMatch(bgHtml, /id="hpBgAdvancedDisclosure"/);
    assert.doesNotMatch(bgHtml, /id="hpVideoPosterSection"/); // no video -> no poster panel!

    // 2. Switching theme (Sáng <-> Tối), viewport, and tabs NEVER marks draft dirty and updates theme scrim!
    assert.equal(h.elements.get('hpDraftBadge').hidden, true);
    assert.match(bgHtml, /rgba\(244, 241, 236, 0\.94\)/); // NOVEL Light scrim
    await h.click(h.makeEl('', { dataset: { edTheme: 'dark' } }));
    assert.equal(h.elements.get('hpDraftBadge').hidden, true);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /rgba\(20, 19, 18, 0\.92\)/); // NOVEL Dark scrim
    await h.click(h.makeEl('', { dataset: { edVp: 'desktop-16-9' } }));
    await h.click(h.makeEl('', { dataset: { edTab: 'text' } }));
    assert.equal(h.elements.get('hpDraftBadge').hidden, true);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /id="hpTypoSection"/);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /id="hpMotionSection"/);
    await h.click(h.makeEl('', { dataset: { edTab: 'content' } }));
    assert.equal(h.elements.get('hpDraftBadge').hidden, true);
    assert.match(h.elements.get('hpEditorBody').innerHTML, /id="hpCopySection"/);

    // 3. Direct Gỡ nền detaches ONLY Desktop background, leaves Mobile intact, and marks dirty
    await h.click(h.makeEl('', { dataset: { edTab: 'background' } }));
    await h.click(h.makeEl('', { dataset: { clearBg: 'device' } }));
    assert.equal(h.elements.get('hpDraftBadge').hidden, false);
    assert.doesNotMatch(h.elements.get('hpEditorBody').innerHTML, /novel-desk\.webp/);
    assert.doesNotMatch(h.elements.get('hpEditorBody').innerHTML, /data-clear-bg="device"/);
    await h.click(h.makeEl('', { dataset: { edDevice: 'mobile' } }));
    assert.match(h.elements.get('hpEditorBody').innerHTML, /novel-mob\.webp/);

    // 4. FOOTER renders reduced 2-tab set (Nền | Nội dung) and omits Chữ & Scrim
    await h.click(h.makeEl('', { dataset: { editScene: 'FOOTER' } }));
    const footerHtml = h.elements.get('hpEditorBody').innerHTML;
    assert.match(footerHtml, /data-ed-tab="background"/);
    assert.match(footerHtml, /data-ed-tab="content"/);
    assert.doesNotMatch(footerHtml, /data-ed-tab="text"/);
    assert.doesNotMatch(footerHtml, /id="hpScrimSection"/);
    assert.doesNotMatch(footerHtml, /id="hpTextBackdropSection"/);
});

test('CLOSE08-TEXT-BACKDROP: Nền chữ 3 modes (Mặc định/Không nền/Tùy chỉnh), independent Desktop/Mobile, explicit 0, isolated reset, Save/Reload & custom-scene duplication', async () => {
    const savedBodies = [];
    let serverState = defaultStatePayload(null, null);
    // Add a custom scene to test duplication preservation
    const customKey = 'CUSTOM_C088C088C088';
    const customScene = {
        sceneIdKey: customKey, sceneKey: customKey, custom: true, enabled: true,
        adminName: 'Truyện tranh', navLabel: 'Truyện tranh', ctaDestination: '/novel',
        focalDesktopX: 50, focalDesktopY: 50, focalMobileX: 50, focalMobileY: 45,
        contentDesktopX: 24, contentDesktopY: 52, contentMobileX: 50, contentMobileY: 66,
        heading: 'Truyện tranh', description: 'Chuyển thể màu', ctaLabel: 'Xem ngay',
        textBackdropDesktop: { enabled: true, color: '#1B2230', opacityPercent: 72, softnessPercent: 85, extentPercent: 30 },
        textBackdropMobile: { enabled: false, color: '#0C1018', opacityPercent: 0, softnessPercent: 90, extentPercent: 0 }
    };
    serverState.draftPayload.scenes[customKey] = customScene;
    serverState.draftPayload.orderedScenes = ['HERO', 'NOVEL', 'SCREEN', 'WIKI', 'COMMUNITY'].map((k) => ({
        ...serverState.draftPayload.scenes[k],
        sceneIdKey: k
    })).concat([
        customScene,
        { ...serverState.draftPayload.scenes.FOOTER, sceneIdKey: 'FOOTER' }
    ]);

    const fetchImpl = async (url, init = {}) => {
        if (url.endsWith('/state')) return { ok: true, status: 200, json: async () => serverState };
        if (url.endsWith('/draft')) {
            const body = JSON.parse(init.body);
            savedBodies.push(body);
            serverState = {
                ...serverState,
                stateVersion: serverState.stateVersion + 1,
                draftPayload: { schemaVersion: 3, orderedScenes: body.orderedScenes, scenes: body.scenes }
            };
            return { ok: true, status: 200, json: async () => serverState };
        }
        throw new Error('Unexpected URL: ' + url);
    };

    const h = createHarness(fetchImpl);
    await new Promise((r) => setImmediate(r));

    // 1. Open NOVEL -> Chữ tab -> Nền chữ section defaults to Mặc định without dirtying draft
    await h.click(h.makeEl('', { dataset: { editScene: 'NOVEL' } }));
    await h.click(h.makeEl('', { dataset: { edTab: 'text' } }));
    assert.equal(h.elements.get('hpDraftBadge').hidden, true);
    const textTabHtml = h.elements.get('hpEditorBody').innerHTML;
    assert.match(textTabHtml, /id="hpTextBackdropSection"/);
    assert.match(textTabHtml, /id="hpTbStatusBadge">Mặc định</);

    // 2. Desktop -> Tùy chỉnh with explicit custom color, opacity 0 -> 82, softness 0, extent 45
    await h.click(h.makeEl('', { dataset: { tbMode: 'custom' } }));
    assert.equal(h.elements.get('hpDraftBadge').hidden, false);
    const cEl = h.makeEl('hpTbColorHex'); cEl.value = '#1b2230';
    await h.inputEl(cEl);
    const oEl = h.makeEl('hpTbOpacity'); oEl.value = '0';
    await h.inputEl(oEl);
    const sEl = h.makeEl('hpTbSoftness'); sEl.value = '0';
    await h.inputEl(sEl);
    const eEl = h.makeEl('hpTbExtent'); eEl.value = '45';
    await h.inputEl(eEl);

    // 3. Switch to Mobile -> set explicit Không nền (independent of Desktop!)
    await h.click(h.makeEl('', { dataset: { edDevice: 'mobile' } }));
    assert.match(h.elements.get('hpEditorBody').innerHTML, /id="hpTbStatusBadge">Mặc định</);
    await h.click(h.makeEl('', { dataset: { tbMode: 'off' } }));
    assert.match(h.elements.get('hpEditorBody').innerHTML, /id="hpTbStatusBadge">Không nền</);

    // 4. Duplicate custom scene preserves both Desktop custom & Mobile off textBackdrop
    await h.click(h.makeEl('', { dataset: { duplicateScene: customKey } }));

    // 5. Save Draft & assert exact serialized fields (preserving explicit 0 and false!)
    await h.click(h.elements.get('btnEditorSaveDraft'));
    assert.equal(savedBodies.length, 1);
    const savedNovel = savedBodies[0].scenes.NOVEL;
    assert.equal(savedNovel.textBackdropDesktop.enabled, true);
    assert.equal(savedNovel.textBackdropDesktop.color, '#1B2230');
    assert.equal(savedNovel.textBackdropDesktop.opacityPercent, 0);
    assert.equal(savedNovel.textBackdropDesktop.softnessPercent, 0);
    assert.equal(savedNovel.textBackdropDesktop.extentPercent, 45);
    assert.equal(savedNovel.textBackdropMobile.enabled, false);

    // Duplicated custom scene retained textBackdropDesktop & textBackdropMobile
    const dupScenes = savedBodies[0].orderedScenes.filter((s) => s.custom && s.sceneIdKey !== customKey);
    assert.equal(dupScenes.length, 1);
    assert.equal(dupScenes[0].textBackdropDesktop.color, '#1B2230');
    assert.equal(dupScenes[0].textBackdropMobile.enabled, false);

    // 6. Reload restores persisted Desktop custom & Mobile off, and isolated Đặt lại resets ONLY Desktop!
    const h2 = createHarness(fetchImpl);
    await new Promise((r) => setImmediate(r));
    await h2.click(h2.makeEl('', { dataset: { editScene: 'NOVEL' } }));
    await h2.click(h2.makeEl('', { dataset: { edTab: 'text' } }));
    assert.match(h2.elements.get('hpEditorBody').innerHTML, /#1B2230/);
    await h2.click(h2.makeEl('', { dataset: { resetTb: 'true' } }));
    assert.match(h2.elements.get('hpEditorBody').innerHTML, /id="hpTbStatusBadge">Mặc định</);
    await h2.click(h2.makeEl('', { dataset: { edDevice: 'mobile' } }));
    assert.match(h2.elements.get('hpEditorBody').innerHTML, /id="hpTbStatusBadge">Không nền</);
});

test('CLOSE08D UAT-F04 & UAT-F01: Publish in-flight guard blocks double-submit & concurrent draft save; HTTP 409 surfaces safely without retry; Admin Scrim emits zero cross-axis mask', async () => {
    const publishCalls = [];
    let resolvePublish = null;
    let resolveSave = null;
    const baseState = {
        stateVersion: 7,
        draftRevisionId: 'rev-draft',
        publishedRevisionNumber: 3,
        hasDraftChanges: false,
        canPublish: true,
        draftPayload: { schemaVersion: 3, orderedScenes: [], scenes: {} },
        publishedPayload: { schemaVersion: 3, orderedScenes: [], scenes: {} },
        referencedMedia: {},
        history: [],
        publishValidation: { blockers: [], warnings: [] }
    };

    const fetchImpl = async (url) => {
        if (url.endsWith('/state')) return { ok: true, status: 200, json: async () => baseState };
        if (url.endsWith('/draft')) {
            return new Promise((resolve) => {
                resolveSave = () => resolve({ ok: true, status: 200, json: async () => Object.assign({}, baseState, { stateVersion: 8 }) });
            });
        }
        if (url.endsWith('/publish')) {
            publishCalls.push(url);
            if (publishCalls.length === 1) {
                return new Promise((resolve) => {
                    resolvePublish = () => resolve({
                        ok: false,
                        status: 409,
                        json: async () => ({
                            code: 'OPTIMISTIC_LOCK_CONFLICT',
                            message: 'Cấu hình trang chủ đã bị thay đổi đồng thời bởi phiên khác. Vui lòng tải lại.'
                        })
                    });
                });
            }
            return {
                ok: true,
                status: 200,
                json: async () => ({ publishedRevisionNumber: 4, state: Object.assign({}, baseState, { stateVersion: 9, publishedRevisionNumber: 4 }) })
            };
        }
        throw new Error('Unexpected URL: ' + url);
    };

    const h = createHarness(fetchImpl);
    await new Promise((r) => setImmediate(r));

    // 1. UAT-F01: Admin canvas Scrim renders all 4 anchors WITHOUT cross-axis mask-image
    await h.click(h.makeEl('', { dataset: { editScene: 'NOVEL' } }));
    await h.click(h.makeEl('', { dataset: { scrimMode: 'custom' } }));
    await h.click(h.makeEl('', { dataset: { scrimAnchor: 'LEFT' } }));
    const editorHtml = h.elements.get('hpEditorBody').innerHTML;
    assert.match(editorHtml, /id="hpStageScrim"[^>]*linear-gradient\(90deg,/);
    assert.doesNotMatch(editorHtml, /id="hpStageScrim"[^>]*mask-image/);

    // 2. UAT-F04: Double-clicking btnConfirmPublish while in-flight fires ONLY ONE /publish request, and HTTP 409 surfaces banner with zero auto-retry
    h.makeEl('hpPublishModal');
    const pubBtn = h.makeEl('btnConfirmPublish');
    pubBtn.textContent = 'Xuất bản ngay';
    const p1 = h.click(pubBtn);
    const p2 = h.click(pubBtn); // must be ignored while state.publishing === true
    await new Promise((r) => setImmediate(r));
    assert.equal(publishCalls.length, 1);
    assert.equal(pubBtn.disabled, true);
    resolvePublish();
    await Promise.all([p1, p2]);
    assert.equal(pubBtn.disabled, false);
    assert.equal(publishCalls.length, 1); // ZERO automatic retries on 409 conflict!
    assert.match(h.elements.get('hpBannerHost').innerHTML, /thay đổi đồng thời/);

    // 3. UAT-F04: Clicking btnConfirmPublish while saveDraft is in-flight is blocked cleanly (prevents client-side concurrent version collision)
    const savePromise = h.click(h.makeEl('btnSaveDraft'));
    await new Promise((r) => setImmediate(r));
    await h.click(pubBtn);
    assert.equal(publishCalls.length, 1); // still 1 — publish was blocked while saveDraft was in flight
    resolveSave();
    await savePromise;
});
