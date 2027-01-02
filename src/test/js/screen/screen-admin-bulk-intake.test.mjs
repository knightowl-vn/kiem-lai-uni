import test from 'node:test';
import assert from 'node:assert/strict';
import bulkUi from '../../../main/resources/static/js/screen/screen-admin-bulk-intake.js';

function createEl(tag = 'div', id = '') {
    const attrs = {};
    const listeners = {};
    return {
        tagName: tag.toUpperCase(),
        id,
        style: {},
        textContent: '',
        className: '',
        value: '',
        checked: false,
        disabled: false,
        children: [],
        setAttribute: (k, v) => { attrs[k] = String(v); },
        getAttribute: (k) => (k in attrs ? attrs[k] : null),
        appendChild(c) { this.children.push(c); return c; },
        replaceChildren(...args) { this.children = []; this.textContent = ''; args.forEach((a) => this.appendChild(a)); },
        addEventListener(ev, fn) { (listeners[ev] = listeners[ev] || []).push(fn); },
        dispatchEvent(ev) { (listeners[ev.type] || []).slice().forEach((fn) => fn(ev)); }
    };
}

test('Phase E Bulk Intake UI: requires preview before submit, shows detached confirmation, and preserves CSRF + idempotency key', async () => {
    const ids = [
        'bulkIntakeRoot', 'bulkAlert', 'bulkReloadSourcesBtn', 'bulkDefaultProfile',
        'bulkTier2160p', 'bulkTier1080p', 'bulkTier720p', 'bulkSourceFilterInput',
        'bulkSelectMatchedBtn', 'bulkClearSelectionBtn', 'bulkMappingBody', 'bulkPreviewBtn',
        'bulkPreviewSection', 'bulkPreviewSummaryGrid', 'bulkPreviewBody',
        'bulkCancelPreviewBtn', 'bulkConfirmSubmitBtn', 'bulkResultSection',
        'bulkDetachedConfirmBanner', 'bulkLocalWorkerRuntimeNote', 'bulkResultBody'
    ];
    const byId = {};
    ids.forEach((id) => { byId[id] = createEl('div', id); });
    byId.bulkIntakeRoot.setAttribute('data-api-base', '/admin/screen/titles/t1/bulk-intake/api');
    byId.bulkDefaultProfile.value = 'efficient-h264-v1';
    byId.bulkTier2160p.checked = true;

    const csrfMeta = createEl('meta'); csrfMeta.setAttribute('content', 'csrf-bulk-99');
    const csrfHdr = createEl('meta'); csrfHdr.setAttribute('content', 'X-CSRF-TOKEN');
    const doc = {
        getElementById: (id) => byId[id] || null,
        createElement: (t) => createEl(t),
        querySelector: (sel) => sel === 'meta[name="_csrf"]' ? csrfMeta : (sel === 'meta[name="_csrf_header"]' ? csrfHdr : null)
    };

    const calls = [];
    const fetchMock = async (url, init = {}) => {
        calls.push({ url, method: init.method || 'GET', headers: init.headers || {}, body: init.body ? JSON.parse(init.body) : null });
        if (url.endsWith('/sources')) {
            return {
                ok: true, status: 200,
                text: async () => JSON.stringify({
                    localFirstEnabled: true,
                    defaultEncodingProfile: 'efficient-h264-v1',
                    existingEntries: [{ entryId: 'e1', episodeNumber: 1, title: 'Tập 1', status: 'DRAFT', hasAttachedVideo: false }],
                    sources: [
                        { relativePath: 'Tap1_4K.mp4', filename: 'Tap1_4K.mp4', sizeBytes: 1_000_000, confidence: 'HIGH', suggestedTargetMode: 'EXISTING_ENTRY', suggestedEntryId: 'e1', suggestedEpisodeNumber: 1 },
                        { relativePath: 'Tap2_4K.mp4', filename: 'Tap2_4K.mp4', sizeBytes: 1_200_000, confidence: 'HIGH', suggestedTargetMode: 'CREATE_EPISODE', suggestedEpisodeNumber: 2, suggestedNewEpisodeTitle: 'Tập 2' }
                    ]
                })
            };
        }
        if (url.endsWith('/preview')) {
            return {
                ok: true, status: 200,
                text: async () => JSON.stringify({
                    totalSelected: 2, validCount: 2, invalidOrAmbiguousCount: 0, duplicateCount: 0,
                    existingPublishedCount: 0, episodesToCreateCount: 1, totalEstimatedSourceBytes: 2_200_000,
                    rows: [
                        { relativePath: 'Tap1_4K.mp4', episodeNumber: 1, episodeTitle: 'Tập 1', effectiveRenditions: ['2160p'], effectiveEncodingProfile: 'efficient-h264-v1', valid: true, message: 'OK' },
                        { relativePath: 'Tap2_4K.mp4', episodeNumber: 2, episodeTitle: 'Tập 2', effectiveRenditions: ['2160p'], effectiveEncodingProfile: 'efficient-h264-v1', valid: true, message: 'Sẽ tạo tập mới' }
                    ]
                })
            };
        }
        if (url.endsWith('/submit')) {
            return {
                ok: true, status: 202,
                text: async () => JSON.stringify({
                    totalSubmitted: 2, acceptedCount: 2, alreadyQueuedCount: 0, failedCount: 0,
                    items: [
                        { relativePath: 'Tap1_4K.mp4', entryTitle: 'Tập 1', status: 'ACCEPTED', episodeAdminUrl: '/admin/screen/titles/t1/entries/e1', message: 'Đã thêm' },
                        { relativePath: 'Tap2_4K.mp4', entryTitle: 'Tập 2', status: 'ACCEPTED', episodeAdminUrl: '/admin/screen/titles/t1/entries/e2', message: 'Đã tạo tập mới' }
                    ]
                })
            };
        }
        return { ok: false, status: 404, text: async () => '{}' };
    };

    const ctrl = bulkUi.initBulkIntakeAdmin(doc, { fetch: fetchMock });
    await new Promise((r) => setTimeout(r, 0));

    assert.equal(ctrl.state.rows.length, 2);
    assert.equal(byId.bulkPreviewBtn.disabled, true, 'Nothing selected initially');

    ctrl.state.rows[0].selected = true;
    ctrl.state.rows[1].selected = true;
    await ctrl.runPreview();

    assert.equal(byId.bulkPreviewSection.style.display, 'block');
    assert.equal(byId.bulkConfirmSubmitBtn.textContent, 'Thêm 2 tập vào hàng đợi');
    assert.equal(byId.bulkConfirmSubmitBtn.disabled, false);

    await ctrl.submitConfirmedBatch();
    const submitCall = calls.find((c) => c.url.endsWith('/submit'));
    assert.equal(submitCall.headers['X-CSRF-TOKEN'], 'csrf-bulk-99');
    assert.ok(submitCall.body.batchIdempotencyKey.startsWith('bulk-'));
    assert.equal(byId.bulkResultSection.style.display, 'block');
    assert.equal(
        byId.bulkDetachedConfirmBanner.textContent,
        'Đã thêm các tập vào hàng đợi. Bạn có thể đóng trình duyệt. Hệ thống sẽ tiếp tục xử lý tự động.'
    );
    assert.match(byId.bulkLocalWorkerRuntimeNote.textContent, /máy tính đang chạy ứng dụng\/Worker cục bộ/i);
});

test('HOTFIX01 Bulk Intake UI: discards stale preview responses after mapping edits and submits exact reviewed payload', async () => {
    const ids = [
        'bulkIntakeRoot', 'bulkAlert', 'bulkReloadSourcesBtn', 'bulkDefaultProfile',
        'bulkTier2160p', 'bulkTier1080p', 'bulkTier720p', 'bulkSourceFilterInput',
        'bulkSelectMatchedBtn', 'bulkClearSelectionBtn', 'bulkMappingBody', 'bulkPreviewBtn',
        'bulkPreviewSection', 'bulkPreviewSummaryGrid', 'bulkPreviewBody',
        'bulkCancelPreviewBtn', 'bulkConfirmSubmitBtn', 'bulkResultSection',
        'bulkDetachedConfirmBanner', 'bulkLocalWorkerRuntimeNote', 'bulkResultBody'
    ];
    const byId = {};
    ids.forEach((id) => { byId[id] = createEl('div', id); });
    byId.bulkIntakeRoot.setAttribute('data-api-base', '/admin/screen/titles/t1/bulk-intake/api');
    byId.bulkDefaultProfile.value = 'efficient-h264-v1';
    byId.bulkTier2160p.checked = true;

    const csrfMeta = createEl('meta'); csrfMeta.setAttribute('content', 'csrf-hotfix-1');
    const csrfHdr = createEl('meta'); csrfHdr.setAttribute('content', 'X-CSRF-TOKEN');
    const doc = {
        getElementById: (id) => byId[id] || null,
        createElement: (t) => createEl(t),
        querySelector: (sel) => sel === 'meta[name="_csrf"]' ? csrfMeta : (sel === 'meta[name="_csrf_header"]' ? csrfHdr : null)
    };

    let resolveStalePreview;
    let previewCalls = 0;
    const submittedBodies = [];

    const fetchMock = (url, init = {}) => {
        if (url.endsWith('/sources')) {
            return Promise.resolve({
                ok: true, status: 200,
                text: async () => JSON.stringify({
                    localFirstEnabled: true,
                    defaultEncodingProfile: 'efficient-h264-v1',
                    existingEntries: [
                        { entryId: 'e1', episodeNumber: 1, title: 'Tập 1', status: 'DRAFT', hasAttachedVideo: false },
                        { entryId: 'e2', episodeNumber: 2, title: 'Tập 2', status: 'DRAFT', hasAttachedVideo: false }
                    ],
                    sources: [
                        { relativePath: 'Tap1_4K.mp4', filename: 'Tap1_4K.mp4', sizeBytes: 1_000_000, confidence: 'HIGH', suggestedTargetMode: 'EXISTING_ENTRY', suggestedEntryId: 'e1', suggestedEpisodeNumber: 1 }
                    ]
                })
            });
        }
        if (url.endsWith('/preview')) {
            previewCalls += 1;
            const callNum = previewCalls;
            if (callNum === 1) {
                // Slow/stale preview #1 (mapped to e1)
                return new Promise((resolve) => {
                    resolveStalePreview = () => resolve({
                        ok: true, status: 200,
                        text: async () => JSON.stringify({
                            totalSelected: 1, validCount: 1, invalidOrAmbiguousCount: 0, duplicateCount: 0,
                            existingPublishedCount: 0, episodesToCreateCount: 0, totalEstimatedSourceBytes: 1_000_000,
                            rows: [{ relativePath: 'Tap1_4K.mp4', episodeNumber: 1, episodeTitle: 'Tập 1', effectiveRenditions: ['2160p'], effectiveEncodingProfile: 'efficient-h264-v1', valid: true, message: 'Stale preview 1' }]
                        })
                    });
                });
            }
            // Fresh preview #2 (mapped to e2)
            return Promise.resolve({
                ok: true, status: 200,
                text: async () => JSON.stringify({
                    totalSelected: 1, validCount: 1, invalidOrAmbiguousCount: 0, duplicateCount: 0,
                    existingPublishedCount: 0, episodesToCreateCount: 0, totalEstimatedSourceBytes: 1_000_000,
                    rows: [{ relativePath: 'Tap1_4K.mp4', episodeNumber: 2, episodeTitle: 'Tập 2', effectiveRenditions: ['2160p'], effectiveEncodingProfile: 'efficient-h264-v1', valid: true, message: 'Fresh preview 2' }]
                })
            });
        }
        if (url.endsWith('/submit')) {
            submittedBodies.push(JSON.parse(init.body));
            return Promise.resolve({
                ok: true, status: 202,
                text: async () => JSON.stringify({ totalSubmitted: 1, acceptedCount: 1, alreadyQueuedCount: 0, failedCount: 0, items: [] })
            });
        }
        return Promise.resolve({ ok: false, status: 404, text: async () => '{}' });
    };

    const ctrl = bulkUi.initBulkIntakeAdmin(doc, { fetch: fetchMock });
    await new Promise((r) => setTimeout(r, 0));

    ctrl.state.rows[0].selected = true;
    ctrl.state.rows[0].targetEntryId = 'e1';
    const stalePromise = ctrl.runPreview();

    // User modifies mapping while preview #1 is still in-flight (triggers change -> invalidatePreview)
    ctrl.state.rows[0].targetEntryId = 'e2';
    byId.bulkDefaultProfile.dispatchEvent({ type: 'change' });

    // Stale preview #1 resolves AFTER the edit -> MUST be ignored and MUST NOT enable submit!
    resolveStalePreview();
    const staleResult = await stalePromise;
    assert.equal(staleResult, null, 'Stale preview response must be discarded');
    assert.equal(ctrl.state.lastPreview, null);
    assert.equal(byId.bulkConfirmSubmitBtn.disabled, true);

    // Submitting without a fresh preview must be a no-op
    await ctrl.submitConfirmedBatch();
    assert.equal(submittedBodies.length, 0);

    // Run fresh preview #2 on e2 -> approved!
    const freshResult = await ctrl.runPreview();
    assert.ok(freshResult);
    assert.equal(byId.bulkConfirmSubmitBtn.disabled, false);

    // Even if in-memory row state is tampered without re-previewing, submission uses the exact frozen reviewed payload (e2)
    ctrl.state.rows[0].targetEntryId = 'e1';
    await ctrl.submitConfirmedBatch();
    assert.equal(submittedBodies.length, 1);
    assert.equal(submittedBodies[0].items[0].targetEntryId, 'e2');
});

test('FINAL01 FIX-05 Bulk Intake UI: detects incomplete remote uploads after browser reload and resumes from authoritative offset', async () => {
    const ids = [
        'bulkIntakeRoot', 'bulkAlert', 'bulkReloadSourcesBtn', 'bulkDefaultProfile',
        'bulkTier2160p', 'bulkTier1080p', 'bulkTier720p', 'bulkSourceFilterInput',
        'bulkSelectMatchedBtn', 'bulkClearSelectionBtn', 'bulkMappingBody', 'bulkPreviewBtn',
        'bulkPreviewSection', 'bulkPreviewSummaryGrid', 'bulkPreviewBody',
        'bulkCancelPreviewBtn', 'bulkConfirmSubmitBtn', 'bulkResultSection',
        'bulkDetachedConfirmBanner', 'bulkLocalWorkerRuntimeNote', 'bulkResultBody'
    ];
    const byId = {};
    ids.forEach((id) => { byId[id] = createEl('div', id); });
    byId.bulkIntakeRoot.setAttribute('data-api-base', '/admin/screen/titles/t1/bulk-intake/api');
    byId.bulkIntakeRoot.setAttribute('data-remote-upload-enabled', 'true');
    byId.bulkDefaultProfile.value = 'efficient-h264-v1';
    byId.bulkTier2160p.checked = true;

    const csrfMeta = createEl('meta'); csrfMeta.setAttribute('content', 'csrf-resume-1');
    const csrfHdr = createEl('meta'); csrfHdr.setAttribute('content', 'X-CSRF-TOKEN');
    const doc = {
        getElementById: (id) => byId[id] || null,
        createElement: (t) => createEl(t),
        querySelector: (sel) => sel === 'meta[name="_csrf"]' ? csrfMeta : (sel === 'meta[name="_csrf_header"]' ? csrfHdr : null)
    };

    let refreshCalled = 0;
    let startedCap = null;
    const fakeTusMod = {
        createTusUploadTask(opts) {
            startedCap = opts.capability;
            return {
                start: async () => ({ intakeId: opts.capability.intakeId, completed: true, offset: opts.file.size }),
                pause: () => {},
                cancelAndDelete: async () => {}
            };
        }
    };

    const fetchMock = async (url, init = {}) => {
        if (url.endsWith('/sources')) {
            return {
                ok: true, status: 200,
                text: async () => JSON.stringify({ localFirstEnabled: true, existingEntries: [], sources: [] })
            };
        }
        if (url.endsWith('/intakes')) {
            return {
                ok: true, status: 200,
                json: async () => ([{
                    intakeId: 'intake-r1',
                    batchId: 'batch-r1',
                    sourceMode: 'REMOTE_UPLOAD',
                    status: 'RECEIVING_SOURCE',
                    originalFilename: 'Tap2_HEVC_4K.mp4',
                    targetLabel: 'Tập 2',
                    declaredSizeBytes: 1000,
                    uploadedOffsetBytes: 400
                }])
            };
        }
        if (url.endsWith('/upload-sessions/intake-r1/refresh-token')) {
            refreshCalled += 1;
            return {
                ok: true, status: 200,
                text: async () => JSON.stringify({
                    intakeId: 'intake-r1',
                    uploadEndpointUrl: 'https://media.kiemlaiuni.com/api/worker/uploads',
                    bearerToken: 'v1.fresh.token',
                    chunkSizeBytes: 256,
                    currentOffsetBytes: 400
                })
            };
        }
        return { ok: true, status: 200, json: async () => [], text: async () => '[]' };
    };

    const ctrl = bulkUi.initBulkIntakeAdmin(doc, {
        fetch: fetchMock,
        tusUploader: fakeTusMod,
        setTimeout: () => 1,
        clearTimeout: () => {}
    });
    await new Promise((r) => setTimeout(r, 10));

    assert.equal(byId.bulkResultSection.style.display, 'block');
    assert.equal(ctrl.state.intakeItems.length, 1);
    assert.equal(ctrl.state.uploadProgressByIntakeId['intake-r1'].state, 'NEEDS_FILE_RESELECT');

    // Selecting wrong-size file is rejected immediately without calling refresh-token
    await ctrl.resumeIntakeWithFile(ctrl.state.intakeItems[0], { name: 'Wrong.mp4', size: 500 });
    assert.equal(refreshCalled, 0);
    assert.equal(ctrl.state.uploadProgressByIntakeId['intake-r1'].state, 'INTERRUPTED');

    // Selecting matching original file refreshes capability and resumes from authoritative offset 400
    await ctrl.resumeIntakeWithFile(ctrl.state.intakeItems[0], { name: 'Tap2_HEVC_4K.mp4', size: 1000 });
    assert.equal(refreshCalled, 1);
    assert.equal(startedCap.currentOffsetBytes, 400);
    assert.equal(startedCap.bearerToken, 'v1.fresh.token');
});

test('DEPLOYMENT-CLOSEOUT WEB_ONLY Multi-Admin Bulk Intake: defaults to REMOTE_UPLOAD and isolates per-Admin resume prompts', async () => {
    const ids = [
        'bulkIntakeRoot', 'bulkAlert', 'bulkReloadSourcesBtn', 'bulkPickDeviceFilesBtn',
        'bulkModeWorker', 'bulkModeDevice', 'bulkDefaultProfile',
        'bulkTier2160p', 'bulkTier1080p', 'bulkTier720p', 'bulkSourceFilterInput',
        'bulkSelectMatchedBtn', 'bulkClearSelectionBtn', 'bulkMappingBody', 'bulkPreviewBtn',
        'bulkPreviewSection', 'bulkPreviewSummaryGrid', 'bulkPreviewBody',
        'bulkCancelPreviewBtn', 'bulkConfirmSubmitBtn', 'bulkResultSection',
        'bulkDetachedConfirmBanner', 'bulkLocalWorkerRuntimeNote', 'bulkResultBody'
    ];
    const byId = {};
    ids.forEach((id) => { byId[id] = createEl('div', id); });
    byId.bulkIntakeRoot.setAttribute('data-api-base', '/admin/screen/titles/t1/bulk-intake/api');
    byId.bulkIntakeRoot.setAttribute('data-local-first-enabled', 'false');
    byId.bulkIntakeRoot.setAttribute('data-remote-upload-enabled', 'true');
    byId.bulkIntakeRoot.setAttribute('data-async-intake', 'true');
    byId.bulkIntakeRoot.setAttribute('data-current-actor', 'admin-b@kiemlai.vn');
    byId.bulkDefaultProfile.value = 'efficient-h264-v1';
    byId.bulkTier2160p.checked = true;

    const doc = {
        getElementById: (id) => byId[id] || null,
        createElement: (t) => createEl(t),
        querySelector: () => null
    };

    const fetchMock = async (url) => {
        if (url.endsWith('/sources')) {
            return {
                ok: true, status: 200,
                text: async () => JSON.stringify({ localFirstEnabled: false, existingEntries: [], sources: [] })
            };
        }
        if (url.endsWith('/intakes')) {
            return {
                ok: true, status: 200,
                json: async () => ([
                    {
                        intakeId: 'intake-admin-a',
                        batchId: 'batch-a',
                        actorPrincipal: 'admin-a@kiemlai.vn',
                        sourceMode: 'REMOTE_UPLOAD',
                        status: 'RECEIVING_SOURCE',
                        originalFilename: 'AdminA_Tap3.mp4',
                        targetLabel: 'Tập 3',
                        declaredSizeBytes: 2000,
                        uploadedOffsetBytes: 500
                    },
                    {
                        intakeId: 'intake-admin-b',
                        batchId: 'batch-b',
                        actorPrincipal: 'admin-b@kiemlai.vn',
                        sourceMode: 'REMOTE_UPLOAD',
                        status: 'WAITING_FOR_TRANSFER',
                        originalFilename: 'AdminB_Tap4.mp4',
                        targetLabel: 'Tập 4',
                        declaredSizeBytes: 3000,
                        uploadedOffsetBytes: 0
                    }
                ])
            };
        }
        return { ok: true, status: 200, json: async () => [], text: async () => '[]' };
    };

    const ctrl = bulkUi.initBulkIntakeAdmin(doc, {
        fetch: fetchMock,
        setTimeout: () => 1,
        clearTimeout: () => {}
    });
    await new Promise((r) => setTimeout(r, 10));

    assert.equal(ctrl.state.sourceMode, 'REMOTE_UPLOAD', 'WEB_ONLY must initialize directly in REMOTE_UPLOAD mode');
    assert.equal(byId.bulkPickDeviceFilesBtn.hidden, false);
    assert.equal(byId.bulkReloadSourcesBtn.hidden, true);
    assert.equal(ctrl.state.intakeItems.length, 1, 'Admin B must only receive resume prompts for their own pending transfer');
    assert.equal(ctrl.state.intakeItems[0].intakeId, 'intake-admin-b');
});


test('FINAL01 DEF-01/06/08/16 Bulk Intake UI: 5-file batch bounds client concurrency to 2, flags DRAFT existing-video conflict, updates rows in-place, and pauses polling when hidden', async () => {
    const ids = [
        'bulkIntakeRoot', 'bulkAlert', 'bulkReloadSourcesBtn', 'bulkDefaultProfile',
        'bulkTier2160p', 'bulkTier1080p', 'bulkTier720p', 'bulkSourceFilterInput',
        'bulkSelectMatchedBtn', 'bulkClearSelectionBtn', 'bulkMappingBody', 'bulkPreviewBtn',
        'bulkPreviewSection', 'bulkPreviewSummaryGrid', 'bulkPreviewBody',
        'bulkCancelPreviewBtn', 'bulkConfirmSubmitBtn', 'bulkResultSection',
        'bulkDetachedConfirmBanner', 'bulkLocalWorkerRuntimeNote', 'bulkResultBody',
        'bulkModeWorker', 'bulkModeDevice', 'bulkPickDeviceFilesBtn', 'bulkDeviceFileInput'
    ];
    const byId = {};
    ids.forEach((id) => { byId[id] = createEl('div', id); });
    byId.bulkIntakeRoot.setAttribute('data-api-base', '/admin/screen/titles/t1/bulk-intake/api');
    byId.bulkIntakeRoot.setAttribute('data-async-intake', 'true');
    byId.bulkIntakeRoot.setAttribute('data-local-first-enabled', 'false');
    byId.bulkIntakeRoot.setAttribute('data-remote-upload-enabled', 'true');
    byId.bulkDefaultProfile.value = 'efficient-h264-v1';
    byId.bulkTier2160p.checked = true;

    const csrfMeta = createEl('meta'); csrfMeta.setAttribute('content', 'csrf-final-01');
    const csrfHdr = createEl('meta'); csrfHdr.setAttribute('content', 'X-CSRF-TOKEN');
    const docListeners = {};
    const doc = {
        hidden: false,
        getElementById: (id) => byId[id] || null,
        createElement: (t) => createEl(t),
        querySelector: (sel) => sel === 'meta[name="_csrf"]' ? csrfMeta : (sel === 'meta[name="_csrf_header"]' ? csrfHdr : null),
        addEventListener: (ev, fn) => { (docListeners[ev] = docListeners[ev] || []).push(fn); }
    };

    let activeTasks = 0;
    let maxObservedConcurrent = 0;
    const deferredResolvers = [];
    const fakeTusUploader = {
        computeStreamingFullFileSha256Hex: async () => 'a'.repeat(64),
        createTusUploadTask: (opts) => ({
            start: () => new Promise((resolve) => {
                activeTasks += 1;
                maxObservedConcurrent = Math.max(maxObservedConcurrent, activeTasks);
                opts.onProgress({ intakeId: opts.capability.intakeId, state: 'HASHING_SOURCE', hashedBytes: 50, totalBytes: 100, percent: 50 });
                opts.onProgress({ intakeId: opts.capability.intakeId, state: 'RECEIVING_SOURCE', uploadedBytes: 50, totalBytes: 100, percent: 50, speedBytesPerSec: 1000 });
                deferredResolvers.push(() => {
                    activeTasks -= 1;
                    opts.onProgress({ intakeId: opts.capability.intakeId, state: 'SOURCE_RECEIVED', uploadedBytes: 100, totalBytes: 100, percent: 100, contentSha256: 'a'.repeat(64) });
                    resolve({ intakeId: opts.capability.intakeId, completed: true, offset: 100, contentSha256: 'a'.repeat(64) });
                });
            })
        })
    };

    const timers = [];
    const fetchMock = async (url, init = {}) => {
        if (url.endsWith('/sources')) {
            return {
                ok: true, status: 200,
                text: async () => JSON.stringify({
                    localFirstEnabled: false,
                    defaultEncodingProfile: 'efficient-h264-v1',
                    existingEntries: [
                        { entryId: 'e1', episodeNumber: 1, title: 'Tập 1', status: 'DRAFT', hasAttachedVideo: true },
                        { entryId: 'e2', episodeNumber: 2, title: 'Tập 2', status: 'DRAFT', hasAttachedVideo: false },
                        { entryId: 'e3', episodeNumber: 3, title: 'Tập 3', status: 'DRAFT', hasAttachedVideo: false },
                        { entryId: 'e4', episodeNumber: 4, title: 'Tập 4', status: 'DRAFT', hasAttachedVideo: false },
                        { entryId: 'e5', episodeNumber: 5, title: 'Tập 5', status: 'DRAFT', hasAttachedVideo: false }
                    ],
                    sources: []
                })
            };
        }
        if (url.endsWith('/intakes')) {
            return { ok: true, status: 200, json: async () => [] };
        }
        if (url.endsWith('/preview-remote')) {
            return { ok: false, status: 404, json: async () => ({}) };
        }
        if (url.endsWith('/upload-sessions')) {
            const body = JSON.parse(init.body);
            return {
                ok: true, status: 202,
                text: async () => JSON.stringify({
                    batchId: 'batch-5',
                    totalSubmitted: body.items.length,
                    acceptedCount: body.items.length,
                    alreadyQueuedCount: 0,
                    failedCount: 0,
                    items: body.items.map((it, idx) => ({
                        rowKey: it.rowKey,
                        sourceLabel: it.filename,
                        status: 'ACCEPTED',
                        entryTitle: 'Tập ' + (idx + 1),
                        intake: { intakeId: 'int-' + (idx + 1), status: 'WAITING_FOR_TRANSFER', originalFilename: it.filename, declaredSizeBytes: it.sizeBytes },
                        uploadCapability: { intakeId: 'int-' + (idx + 1), uploadEndpointUrl: 'https://media.kiemlaiuni.com/api/worker/uploads', bearerToken: 'tok-' + idx, chunkSizeBytes: 1024, currentOffsetBytes: 0 }
                    }))
                })
            };
        }
        return { ok: true, status: 200, json: async () => [] };
    };

    const ctrl = bulkUi.initBulkIntakeAdmin(doc, {
        fetch: fetchMock,
        TusUploader: fakeTusUploader,
        setTimeout: (fn, ms) => { const t = { id: timers.length + 1, fn, ms, cleared: false }; timers.push(t); return t.id; },
        clearTimeout: (id) => { const f = timers.find((x) => x.id === id); if (f) f.cleared = true; }
    });
    await new Promise((r) => setTimeout(r, 0));

    // Select 5 MP4 files; Episode 1 is DRAFT with existing video -> preview MUST flag invalid until action chosen!
    const files = [1, 2, 3, 4, 5].map((n) => ({ name: `Kiem_Lai_Tap_${n}.mp4`, size: 100, lastModified: 1000 + n }));
    ctrl.handleDeviceFilesSelected(files);
    ctrl.state.rows.forEach((r) => { r.selected = true; });
    const blockedPreview = await ctrl.runPreview();
    assert.equal(blockedPreview.invalidOrAmbiguousCount, 1, 'DRAFT entry with existing video must be flagged invalid before upload');

    // Choose explicit same-source relocation for Episode 1 -> preview passes
    ctrl.state.rows[0].sourceAction = 'RELOCATE_SAME_SOURCE';
    const validPreview = await ctrl.runPreview();
    assert.equal(validPreview.validCount, 5);

    const origReplaceChildren = byId.bulkResultBody.replaceChildren.bind(byId.bulkResultBody);
    let tableRebuilds = 0;
    byId.bulkResultBody.replaceChildren = (...args) => { tableRebuilds += 1; return origReplaceChildren(...args); };

    await ctrl.submitConfirmedBatch();
    await new Promise((r) => setTimeout(r, 0));

    // Verify bounded client concurrency (at most 2 active out of 5 files)
    assert.equal(maxObservedConcurrent, 2, '5-file batch must cap concurrent client uploads to 2');
    assert.equal(tableRebuilds, 1, 'Progress updates must patch rows in place without rebuilding tbody');
    assert.match(byId.bulkLocalWorkerRuntimeNote.textContent, /tab khác/i, 'Must clarify switching tabs is allowed');

    // Tab hidden pauses status polling while uploads keep completing
    doc.hidden = true;
    (docListeners.visibilitychange || []).forEach((fn) => fn());
    assert.ok(timers.every((t) => t.cleared), 'Hiding tab must pause nonessential status polling');

    // Drain all 5 uploads cleanly
    while (deferredResolvers.length > 0) {
        deferredResolvers.shift()();
        await new Promise((r) => setTimeout(r, 0));
    }
    assert.equal(maxObservedConcurrent, 2, 'Max concurrent uploads across entire 5-file drain must stay <= 2');
    assert.equal(byId.bulkDetachedConfirmBanner.style.display, 'block');
    assert.match(byId.bulkDetachedConfirmBanner.textContent, /Máy xử lý đã nhận đủ/);
});

test('UPLOAD03-4B/4C/4D/4E/4F: uses Web Worker SHA-256, blocks upload-session creation when preflight fails while allowing local mapping, renders retryReason without Bước X/4, isolates per-file failure, and supports cancel', async () => {
    const ids = [
        'bulkIntakeRoot', 'bulkAlert', 'bulkWorkerBar', 'bulkWorkerBadge',
        'bulkConnectivityBadge', 'bulkProbeConnectivityBtn', 'bulkReloadSourcesBtn',
        'bulkDefaultProfile', 'bulkTier2160p', 'bulkTier1080p', 'bulkTier720p',
        'bulkSourceFilterInput', 'bulkSelectMatchedBtn', 'bulkClearSelectionBtn',
        'bulkMappingBody', 'bulkPreviewBtn', 'bulkPreviewSection', 'bulkPreviewSummaryGrid',
        'bulkPreviewBody', 'bulkCancelPreviewBtn', 'bulkConfirmSubmitBtn',
        'bulkResultSection', 'bulkDetachedConfirmBanner', 'bulkLocalWorkerRuntimeNote',
        'bulkResultBody', 'bulkModeWorker', 'bulkModeDevice', 'bulkPickDeviceFilesBtn',
        'bulkDeviceFileInput'
    ];
    const byId = {};
    ids.forEach((id) => {
        const el = createEl('div', id);
        el.nodeType = 1;
        byId[id] = el;
    });
    byId.bulkIntakeRoot.setAttribute('data-api-base', '/admin/screen/titles/t1/bulk-intake/api');
    byId.bulkIntakeRoot.setAttribute('data-ops-url', '/admin/screen/media-operations');
    byId.bulkIntakeRoot.setAttribute('data-async-intake', 'true');
    byId.bulkIntakeRoot.setAttribute('data-local-first-enabled', 'false');
    byId.bulkIntakeRoot.setAttribute('data-remote-upload-enabled', 'true');
    byId.bulkIntakeRoot.setAttribute('data-upload-endpoint', 'https://media.kiemlaiuni.com/api/worker/uploads');
    byId.bulkIntakeRoot.setAttribute('data-initial-worker-state', 'ONLINE_IDLE');
    byId.bulkIntakeRoot.setAttribute('data-initial-worker-id', 'worker-kali-01');
    byId.bulkDefaultProfile.value = 'efficient-h264-v1';
    byId.bulkTier2160p.checked = true;

    const csrfMeta = createEl('meta'); csrfMeta.setAttribute('content', 'csrf-upload03');
    const csrfHdr = createEl('meta'); csrfHdr.setAttribute('content', 'X-CSRF-TOKEN');
    const doc = {
        hidden: false,
        getElementById: (id) => byId[id] || null,
        createElement: (t) => { const e = createEl(t); e.nodeType = 1; return e; },
        querySelector: (sel) => sel === 'meta[name="_csrf"]' ? csrfMeta : (sel === 'meta[name="_csrf_header"]' ? csrfHdr : null),
        addEventListener: () => {}
    };

    const flattenText = (node) => {
        if (!node) return '';
        return (node.textContent || '') + ' ' + (node.children || []).map(flattenText).join(' ');
    };

    let workerHasherCalls = 0;
    let mainThreadBypassCalls = 0;
    let probeReachable = false;
    let uploadSessionPosts = 0;
    let releaseEp6Failure = null;
    const cancelPosts = [];
    const tusTasks = {};

    const fakeTusMod = {
        computeSha256WithOptionalWebWorker: async (file, onProgress, isAborted) => {
            workerHasherCalls += 1;
            if (isAborted && isAborted()) return null;
            onProgress && onProgress(file.size, file.size);
            return 'b'.repeat(64);
        },
        computeStreamingFullFileSha256Hex: async () => {
            mainThreadBypassCalls += 1;
            return 'f'.repeat(64);
        },
        classifyUploadError: (err, status) => ({
            code: status === 530 ? 'HTTP_530' : 'OPAQUE_FETCH_ERROR',
            shortLabel: 'Không kết nối được máy xử lý',
            detail: status === 530 ? 'Máy chủ biên trả về HTTP 530.' : 'Không thể kết nối tới cổng tải lên.',
            observedHttpStatus: status || null
        }),
        probeUploadConnectivity: async () => (
            probeReachable
                ? { reachable: true, canProceed: true, classification: 'REACHABLE', shortLabel: 'Sẵn sàng', observedHttpStatus: 200 }
                : { reachable: false, canProceed: false, classification: 'HTTP_530', shortLabel: 'Không kết nối được máy xử lý', observedHttpStatus: 530 }
        ),
        createTusUploadTask: (opts) => {
            const id = opts.capability.intakeId;
            const task = {
                cancelled: false,
                start: async () => {
                    if (id === 'int-fail-1') {
                        // Emit WAITING_RETRY with classified retryReason + HTTP 530
                        opts.onProgress({
                            intakeId: id,
                            state: 'WAITING_RETRY',
                            uploadedBytes: 0,
                            totalBytes: opts.file.size,
                            percent: 0,
                            retryAttempt: 4,
                            maxRetries: 8,
                            retryReason: 'Không kết nối được máy xử lý',
                            retryCode: 'HTTP_530',
                            retryDetail: 'Cổng nhận tải lên trả về HTTP 530.',
                            observedHttpStatus: 530
                        });
                        // Wait deterministically for test inspection before transitioning to INTERRUPTED
                        await new Promise((r) => { releaseEp6Failure = r; });
                        const err = new Error('Không kết nối được máy xử lý');
                        err.status = 530;
                        throw err;
                    }
                    // Sibling file succeeds cleanly (per-file isolation!)
                    opts.onProgress({
                        intakeId: id,
                        state: 'SOURCE_RECEIVED',
                        uploadedBytes: opts.file.size,
                        totalBytes: opts.file.size,
                        percent: 100,
                        contentSha256: 'b'.repeat(64)
                    });
                    return { intakeId: id, completed: true, offset: opts.file.size, contentSha256: 'b'.repeat(64) };
                },
                cancelAndDelete: async () => { task.cancelled = true; }
            };
            tusTasks[id] = task;
            return task;
        }
    };

    const fetchMock = async (url, init = {}) => {
        if (url.endsWith('/sources')) {
            return {
                ok: true, status: 200,
                text: async () => JSON.stringify({
                    localFirstEnabled: false,
                    defaultEncodingProfile: 'efficient-h264-v1',
                    existingEntries: [
                        { entryId: 'e6', episodeNumber: 6, title: 'Tập 6', status: 'DRAFT', hasAttachedVideo: false },
                        { entryId: 'e7', episodeNumber: 7, title: 'Tập 7', status: 'DRAFT', hasAttachedVideo: false }
                    ],
                    sources: []
                })
            };
        }
        if (url.endsWith('/intakes')) {
            return { ok: true, status: 200, json: async () => [] };
        }
        if (url.endsWith('/preview-remote')) {
            return { ok: false, status: 404, json: async () => ({}) };
        }
        if (url.endsWith('/upload-sessions')) {
            uploadSessionPosts += 1;
            const body = JSON.parse(init.body);
            return {
                ok: true, status: 202,
                text: async () => JSON.stringify({
                    batchId: 'batch-u3',
                    totalSubmitted: body.items.length,
                    acceptedCount: body.items.length,
                    items: [
                        {
                            rowKey: body.items[0].rowKey,
                            status: 'ACCEPTED',
                            entryTitle: 'Tập 6',
                            intake: { intakeId: 'int-fail-1', status: 'WAITING_FOR_TRANSFER', originalFilename: 'Ep6.mp4', declaredSizeBytes: 500 },
                            uploadCapability: { intakeId: 'int-fail-1', uploadEndpointUrl: 'https://media.kiemlaiuni.com/api/worker/uploads', bearerToken: 'tok-6', chunkSizeBytes: 256, currentOffsetBytes: 0 }
                        },
                        {
                            rowKey: body.items[1].rowKey,
                            status: 'ACCEPTED',
                            entryTitle: 'Tập 7',
                            intake: { intakeId: 'int-ok-2', status: 'WAITING_FOR_TRANSFER', originalFilename: 'Ep7.mp4', declaredSizeBytes: 500 },
                            uploadCapability: { intakeId: 'int-ok-2', uploadEndpointUrl: 'https://media.kiemlaiuni.com/api/worker/uploads', bearerToken: 'tok-7', chunkSizeBytes: 256, currentOffsetBytes: 0 }
                        }
                    ]
                })
            };
        }
        if (url.includes('/cancel')) {
            cancelPosts.push({ url, headers: init.headers || {} });
            return { ok: true, status: 200, text: async () => '{}' };
        }
        return { ok: true, status: 200, json: async () => [] };
    };

    const timers = [];
    const ctrl = bulkUi.initBulkIntakeAdmin(doc, {
        fetch: fetchMock,
        TusUploader: fakeTusMod,
        isOnline: () => true,
        setTimeout: (fn, ms) => { timers.push({ fn, ms }); return timers.length; },
        clearTimeout: () => {}
    });
    await new Promise((r) => setTimeout(r, 5));

    // Zero continuous connectivity pollers on mount!
    assert.equal(timers.length, 0, 'Must NOT start any continuous connectivity poller on page load');

    // 1. Local file selection & episode mapping work even while Tunnel is unreachable (HTTP 530)!
    ctrl.handleDeviceFilesSelected([
        { name: 'Kiem_Lai_Tap_6.mp4', size: 500, lastModified: 10 },
        { name: 'Kiem_Lai_Tap_7.mp4', size: 500, lastModified: 20 }
    ]);
    assert.equal(ctrl.state.rows.length, 2);
    const preview = await ctrl.runPreview();
    assert.equal(preview.validCount, 2);
    assert.equal(byId.bulkConfirmSubmitBtn.textContent, 'Gửi 2 video');

    // 2. Submitting while preflight confirms HTTP 530 MUST block /upload-sessions AND avoid hashing!
    const blocked = await ctrl.submitConfirmedBatch();
    assert.equal(blocked, null);
    assert.equal(uploadSessionPosts, 0, 'Confirmed unreachable endpoint must NOT create durable upload sessions');
    assert.equal(workerHasherCalls, 0, 'Confirmed unreachable endpoint must NOT waste multi-GB SHA-256 hashing');
    assert.match(byId.bulkAlert.textContent, /HTTP 530/);

    // 3. Once Tunnel recovers -> submit succeeds, uses Web Worker SHA-256 (ZERO main-thread bypass!)
    probeReachable = true;
    await ctrl.submitConfirmedBatch();
    await new Promise((r) => setTimeout(r, 5));

    // Inspect live RETRYING row for Ep 6 BEFORE it transitions to INTERRUPTED!
    const retryingRowText = flattenText(byId.bulkResultBody.children[0]);
    assert.match(retryingRowText, /Đang kết nối lại/);
    assert.match(retryingRowText, /Không kết nối được máy xử lý · 0% đã lưu/, 'Must render retryReason visibly');
    assert.match(retryingRowText, /Chi tiết kỹ thuật/);
    assert.match(retryingRowText, /Lần thử 4\/8/);
    assert.match(retryingRowText, /HTTP 530/);
    assert.doesNotMatch(retryingRowText, /Bước \d\/4|1\/4|2\/4|3\/4|4\/4/, 'Must remove all technical stage numbering');

    // Wait for Ep 6 to hit INTERRUPTED while Ep 7 completes SOURCE_RECEIVED (per-file isolation!)
    releaseEp6Failure && releaseEp6Failure();
    await new Promise((r) => setTimeout(r, 10));
    assert.equal(workerHasherCalls, 2, 'Both files must hash via computeSha256WithOptionalWebWorker');
    assert.equal(mainThreadBypassCalls, 0, 'Must NEVER bypass Web Worker to main-thread hasher');

    const ep6FinalText = flattenText(byId.bulkResultBody.children[0]);
    const ep7FinalText = flattenText(byId.bulkResultBody.children[1]);
    assert.match(ep6FinalText, /Cần xử lý/);
    assert.match(ep6FinalText, /Thử lại/);
    assert.match(ep7FinalText, /Đã tiếp nhận/);
    assert.doesNotMatch(ep7FinalText, /Công khai|Sẵn sàng phát/, 'SOURCE_RECEIVED must not claim HLS READY or PUBLISHED');

    // 4. Cancel Ep 6 sends CSRF POST .../cancel and marks row Đã hủy
    await ctrl.cancelRemoteIntake(ctrl.state.intakeItems[0]);
    assert.equal(cancelPosts.length, 1);
    assert.match(cancelPosts[0].url, /\/intakes\/int-fail-1\/cancel$/);
    assert.equal(cancelPosts[0].headers['X-CSRF-TOKEN'], 'csrf-upload03');
    assert.equal(tusTasks['int-fail-1'].cancelled, true);
    assert.match(flattenText(byId.bulkResultBody.children[0]), /Đã hủy/);

    // 5. NEEDS_FILE_RESELECT must render "Chọn lại video", NEVER "Chờ máy xử lý"
    ctrl.state.intakeItems[0].intakeStatus = 'RECEIVING_SOURCE';
    ctrl.state.uploadProgressByIntakeId['int-fail-1'] = { state: 'NEEDS_FILE_RESELECT', uploadedBytes: 250, totalBytes: 500, percent: 50 };
    ctrl.state.intakeRowDomById = {};
    // Re-trigger via resume failure/reselect render
    await ctrl.loadResumableIntakes();
    // Simulate reselect state directly via render check
    byId.bulkResultBody.replaceChildren();
    ctrl.state.intakeItems = [{ intakeId: 'int-reselect', originalFilename: 'Ep8.mp4', entryTitle: 'Tập 8', intakeStatus: 'RECEIVING_SOURCE', status: 'ACCEPTED', declaredSizeBytes: 500 }];
    ctrl.state.uploadProgressByIntakeId['int-reselect'] = { state: 'NEEDS_FILE_RESELECT', uploadedBytes: 250, totalBytes: 500, percent: 50 };
    await ctrl.resumeIntakeWithFile(ctrl.state.intakeItems[0], { name: 'Wrong.mp4', size: 100 }); // triggers updateSingleIntakeRowInPlace -> rebuild
    // Switch back to NEEDS_FILE_RESELECT and verify label semantics via fresh loadResumableIntakes mock
    const reselectCtrl = bulkUi.initBulkIntakeAdmin(doc, {
        fetch: async (url) => {
            if (url.endsWith('/sources')) return { ok: true, status: 200, text: async () => JSON.stringify({ localFirstEnabled: false, existingEntries: [], sources: [] }) };
            if (url.endsWith('/intakes')) return { ok: true, status: 200, json: async () => [{ intakeId: 'int-rs', batchId: 'b-rs', sourceMode: 'REMOTE_UPLOAD', status: 'RECEIVING_SOURCE', originalFilename: 'Ep8.mp4', targetLabel: 'Tập 8', declaredSizeBytes: 1000, uploadedOffsetBytes: 500 }] };
            return { ok: true, status: 200, json: async () => [] };
        },
        TusUploader: fakeTusMod
    });
    await new Promise((r) => setTimeout(r, 10));
    const reselectRowText = flattenText(byId.bulkResultBody.children[0]);
    assert.match(reselectRowText, /Chọn lại video/);
    assert.doesNotMatch(reselectRowText, /Chờ máy xử lý/, 'File reselection must NEVER be labeled Chờ máy xử lý');
    assert.ok(reselectCtrl);
});

test('UPLOAD03-CORRECTIVE01: real TusUploader preflight uses origin-only URL, reuses in-flight probe, recovers from stale STORAGE_LOW, honors missing /healthz, rejects acceptingUploads=false/429, and prevents duplicate submission', async () => {
    const tusReal = (await import('../../../main/resources/static/js/screen/screen-admin-tus-uploader.js')).default;

    function buildEnv(initialWorkerState, endpointAttr) {
        const ids = [
            'bulkIntakeRoot', 'bulkAlert', 'bulkWorkerBar', 'bulkWorkerBadge',
            'bulkConnectivityBadge', 'bulkProbeConnectivityBtn', 'bulkReloadSourcesBtn',
            'bulkDefaultProfile', 'bulkTier2160p', 'bulkTier1080p', 'bulkTier720p',
            'bulkSourceFilterInput', 'bulkSelectMatchedBtn', 'bulkClearSelectionBtn',
            'bulkMappingBody', 'bulkPreviewBtn', 'bulkPreviewSection', 'bulkPreviewSummaryGrid',
            'bulkPreviewBody', 'bulkCancelPreviewBtn', 'bulkConfirmSubmitBtn',
            'bulkResultSection', 'bulkDetachedConfirmBanner', 'bulkLocalWorkerRuntimeNote',
            'bulkResultBody', 'bulkModeWorker', 'bulkModeDevice', 'bulkPickDeviceFilesBtn',
            'bulkDeviceFileInput'
        ];
        const byId = {};
        ids.forEach((id) => {
            const el = createEl('div', id);
            el.nodeType = 1;
            byId[id] = el;
        });
        byId.bulkIntakeRoot.setAttribute('data-api-base', '/admin/screen/titles/t1/bulk-intake/api');
        byId.bulkIntakeRoot.setAttribute('data-worker-health-api', '/admin/screen/worker-health/api/status');
        byId.bulkIntakeRoot.setAttribute('data-async-intake', 'true');
        byId.bulkIntakeRoot.setAttribute('data-local-first-enabled', 'false');
        byId.bulkIntakeRoot.setAttribute('data-remote-upload-enabled', 'true');
        byId.bulkIntakeRoot.setAttribute('data-upload-endpoint', endpointAttr);
        byId.bulkIntakeRoot.setAttribute('data-initial-worker-state', initialWorkerState);
        byId.bulkIntakeRoot.setAttribute('data-initial-worker-id', 'worker-kali-01');
        byId.bulkDefaultProfile.value = 'efficient-h264-v1';
        byId.bulkTier2160p.checked = true;

        const csrfMeta = createEl('meta'); csrfMeta.setAttribute('content', 'csrf-corr01');
        const csrfHdr = createEl('meta'); csrfHdr.setAttribute('content', 'X-CSRF-TOKEN');
        const doc = {
            hidden: false,
            getElementById: (id) => byId[id] || null,
            createElement: (t) => { const e = createEl(t); e.nodeType = 1; return e; },
            querySelector: (sel) => sel === 'meta[name="_csrf"]' ? csrfMeta : (sel === 'meta[name="_csrf_header"]' ? csrfHdr : null),
            addEventListener: () => {}
        };
        return { byId, doc };
    }

    const flattenText = (n) => !n ? '' : ((n.textContent || '') + ' ' + (n.children || []).map(flattenText).join(' '));

    // Scenario A: Concurrent manual probe + upload submission reuses 1 in-flight probe & NEVER bypasses preflight!
    {
        const { byId, doc } = buildEnv('ONLINE_IDLE', 'https://media.kiemlaiuni.com');
        let healthzCalls = 0;
        let uploadSessionPosts = 0;
        let resolveHealthz;

        const fetchMock = (url) => {
            if (url.endsWith('/sources')) {
                return Promise.resolve({
                    ok: true, status: 200,
                    text: async () => JSON.stringify({
                        localFirstEnabled: false, defaultEncodingProfile: 'efficient-h264-v1',
                        existingEntries: [{ entryId: 'e6', episodeNumber: 6, title: 'Tập 6', status: 'DRAFT', hasAttachedVideo: false }],
                        sources: []
                    })
                });
            }
            if (url.endsWith('/intakes')) return Promise.resolve({ ok: true, status: 200, json: async () => [] });
            if (url.endsWith('/preview-remote')) return Promise.resolve({ ok: false, status: 404, json: async () => ({}) });
            if (url.endsWith('/worker-health/api/status')) {
                return Promise.resolve({
                    ok: true, status: 200,
                    json: async () => ({ primary: { workerId: 'worker-kali-01', observedState: 'ONLINE_IDLE' } })
                });
            }
            if (url === 'https://media.kiemlaiuni.com/api/worker/healthz') {
                healthzCalls += 1;
                return new Promise((resolve) => { resolveHealthz = resolve; });
            }
            if (url.endsWith('/upload-sessions')) {
                uploadSessionPosts += 1;
                return Promise.resolve({ ok: true, status: 202, text: async () => JSON.stringify({ batchId: 'b1', items: [] }) });
            }
            return Promise.resolve({ ok: true, status: 200, json: async () => [] });
        };

        const ctrl = bulkUi.initBulkIntakeAdmin(doc, {
            fetch: fetchMock,
            TusUploader: tusReal,
            isOnline: () => true
        });
        await new Promise((r) => setTimeout(r, 5));
        ctrl.handleDeviceFilesSelected([{ name: 'Kiem_Lai_Tap_6.mp4', size: 1024, lastModified: 1 }]);
        await ctrl.runPreview();

        // Start manual probe (stays in flight), then immediately trigger submit while probe is active!
        const manualPromise = ctrl.probeConnectivity({ refreshWorkerHealth: true, announce: true });
        const submitPromise = ctrl.submitConfirmedBatch();
        const duplicateSubmitPromise = ctrl.submitConfirmedBatch();

        assert.equal(healthzCalls, 1, 'Concurrent manual probe + submit must share strictly 1 in-flight healthz request');
        assert.equal(uploadSessionPosts, 0, 'Submit must await in-flight probe before creating upload sessions');

        // Resolve shared probe with HTTP 200 acceptingUploads=false -> MUST block submit!
        resolveHealthz({
            ok: true, status: 200, type: 'cors',
            text: async () => JSON.stringify({ status: 'UP', workerId: 'worker-kali-01', protocolVersion: 1, acceptingUploads: false })
        });
        const [manualRes, submitRes, dupRes] = await Promise.all([manualPromise, submitPromise, duplicateSubmitPromise]);
        assert.equal(manualRes.canProceed, false);
        assert.equal(submitRes, null, 'acceptingUploads=false must reject submission');
        assert.equal(dupRes, null);
        assert.equal(uploadSessionPosts, 0, 'Confirmed rejection must create ZERO upload sessions');
        assert.doesNotMatch(flattenText(byId.bulkConnectivityBadge), /Sẵn sàng|OK/i, 'acceptingUploads=false must never display ready badge');
    }

    // Scenario B: Stale STORAGE_LOW refreshes on demand -> recovers to ONLINE_IDLE -> origin-only healthy JSON succeeds + duplicate submission blocked!
    {
        const { byId, doc } = buildEnv('STORAGE_LOW', 'https://media.kiemlaiuni.com/');
        let workerHealthCalls = 0;
        let capturedHealthzUrl = null;
        let uploadSessionPosts = 0;
        let liveWorkerState = 'ONLINE_IDLE';

        const fetchMock = async (url, init = {}) => {
            if (url.endsWith('/sources')) {
                return {
                    ok: true, status: 200,
                    text: async () => JSON.stringify({
                        localFirstEnabled: false, defaultEncodingProfile: 'efficient-h264-v1',
                        existingEntries: [{ entryId: 'e6', episodeNumber: 6, title: 'Tập 6', status: 'DRAFT', hasAttachedVideo: false }],
                        sources: []
                    })
                };
            }
            if (url.endsWith('/intakes')) return { ok: true, status: 200, json: async () => [] };
            if (url.endsWith('/preview-remote')) return { ok: false, status: 404, json: async () => ({}) };
            if (url.endsWith('/worker-health/api/status')) {
                workerHealthCalls += 1;
                return {
                    ok: true, status: 200,
                    json: async () => ({ primary: { workerId: 'worker-kali-01', observedState: liveWorkerState } })
                };
            }
            if (url.endsWith('/api/worker/healthz')) {
                capturedHealthzUrl = url;
                return {
                    ok: true, status: 200, type: 'cors',
                    text: async () => JSON.stringify({
                        status: 'UP', workerId: 'worker-kali-01', protocolVersion: 1, acceptingUploads: true, activeTransfers: 0
                    })
                };
            }
            if (url.endsWith('/upload-sessions')) {
                uploadSessionPosts += 1;
                const body = JSON.parse(init.body);
                return {
                    ok: true, status: 202,
                    text: async () => JSON.stringify({
                        batchId: 'batch-recovered',
                        items: body.items.map((it) => ({
                            rowKey: it.rowKey, status: 'ACCEPTED', entryTitle: 'Tập 6',
                            intake: { intakeId: 'int-rec-1', status: 'WAITING_FOR_TRANSFER', originalFilename: it.filename, declaredSizeBytes: it.sizeBytes }
                        }))
                    })
                };
            }
            return { ok: true, status: 200, json: async () => [] };
        };

        const ctrl = bulkUi.initBulkIntakeAdmin(doc, {
            fetch: fetchMock,
            TusUploader: tusReal,
            isOnline: () => true,
            setTimeout: () => 1,
            clearTimeout: () => {}
        });
        await new Promise((r) => setTimeout(r, 5));
        ctrl.handleDeviceFilesSelected([{ name: 'Kiem_Lai_Tap_6.mp4', size: 1024, lastModified: 2 }]);
        await ctrl.runPreview();

        // Double-submit concurrently while starting from stale SSR STORAGE_LOW
        const [first, second] = await Promise.all([ctrl.submitConfirmedBatch(), ctrl.submitConfirmedBatch()]);
        assert.equal(workerHealthCalls, 1, 'Stale STORAGE_LOW must trigger fresh on-demand worker-health check');
        assert.equal(capturedHealthzUrl, 'https://media.kiemlaiuni.com/api/worker/healthz', 'Origin-only with trailing slash must derive /api/worker/healthz');
        assert.ok(first && first.batchId === 'batch-recovered', 'Recovered worker must allow submission to proceed');
        assert.equal(second, null, 'Concurrent duplicate submit must be ignored');
        assert.equal(uploadSessionPosts, 1, 'Strictly 1 POST /upload-sessions for a confirmed batch');

        // Third submit after acceptance must also be a no-op (reviewed payload consumed!)
        const third = await ctrl.submitConfirmedBatch();
        assert.equal(third, null);
        assert.equal(uploadSessionPosts, 1);
    }

    // Scenario C: Missing optional /api/worker/healthz route (HTTP 404) preserves upload compatibility while HTTP 429 blocks cleanly!
    {
        const { byId, doc } = buildEnv('ONLINE_IDLE', 'https://media.kiemlaiuni.com');
        let healthzStatus = 429;
        let uploadSessionPosts = 0;

        const fetchMock = async (url, init = {}) => {
            if (url.endsWith('/sources')) {
                return {
                    ok: true, status: 200,
                    text: async () => JSON.stringify({
                        localFirstEnabled: false, defaultEncodingProfile: 'efficient-h264-v1',
                        existingEntries: [{ entryId: 'e6', episodeNumber: 6, title: 'Tập 6', status: 'DRAFT', hasAttachedVideo: false }],
                        sources: []
                    })
                };
            }
            if (url.endsWith('/intakes')) return { ok: true, status: 200, json: async () => [] };
            if (url.endsWith('/preview-remote')) return { ok: false, status: 404, json: async () => ({}) };
            if (url === 'https://media.kiemlaiuni.com/api/worker/healthz') {
                return { ok: false, status: healthzStatus, type: 'cors', text: async () => '' };
            }
            if (url.endsWith('/upload-sessions')) {
                uploadSessionPosts += 1;
                const body = JSON.parse(init.body);
                return {
                    ok: true, status: 202,
                    text: async () => JSON.stringify({
                        batchId: 'batch-404-compat',
                        items: body.items.map((it) => ({
                            rowKey: it.rowKey, status: 'ACCEPTED', entryTitle: 'Tập 6',
                            intake: { intakeId: 'int-404-1', status: 'WAITING_FOR_TRANSFER', originalFilename: it.filename, declaredSizeBytes: it.sizeBytes }
                        }))
                    })
                };
            }
            return { ok: true, status: 200, json: async () => [] };
        };

        const ctrl = bulkUi.initBulkIntakeAdmin(doc, {
            fetch: fetchMock,
            TusUploader: tusReal,
            isOnline: () => true,
            setTimeout: () => 1,
            clearTimeout: () => {}
        });
        await new Promise((r) => setTimeout(r, 5));
        ctrl.handleDeviceFilesSelected([{ name: 'Kiem_Lai_Tap_6.mp4', size: 1024, lastModified: 3 }]);
        await ctrl.runPreview();

        // 1. HTTP 429 on /healthz -> reachable=true, canProceed=false -> blocks session creation & never shows ready badge!
        const blocked429 = await ctrl.submitConfirmedBatch();
        assert.equal(blocked429, null);
        assert.equal(uploadSessionPosts, 0);
        assert.match(flattenText(byId.bulkConnectivityBadge), /429/);
        assert.doesNotMatch(flattenText(byId.bulkConnectivityBadge), /Sẵn sàng|OK/i);

        // 2. HTTP 404 (optional healthz route not exposed on tunnel) -> unknown badge, upload STILL proceeds!
        healthzStatus = 404;
        const allowed404 = await ctrl.submitConfirmedBatch();
        assert.ok(allowed404 && allowed404.batchId === 'batch-404-compat');
        assert.equal(uploadSessionPosts, 1);
        assert.match(flattenText(byId.bulkConnectivityBadge), /Chưa xác minh cổng tải lên/);
    }

    // Scenario D: Null probe result MUST NOT bypass preflight; persistent STORAGE_LOW after refresh MUST still block with 0 upload-sessions
    {
        const { byId, doc } = buildEnv('ONLINE_IDLE', 'https://media.kiemlaiuni.com');
        let uploadSessionPosts = 0;
        const ctrl = bulkUi.initBulkIntakeAdmin(doc, {
            fetch: async (url) => {
                if (url.endsWith('/sources')) {
                    return {
                        ok: true, status: 200,
                        text: async () => JSON.stringify({
                            localFirstEnabled: false, defaultEncodingProfile: 'efficient-h264-v1',
                            existingEntries: [{ entryId: 'e6', episodeNumber: 6, title: 'Tập 6', status: 'DRAFT', hasAttachedVideo: false }],
                            sources: []
                        })
                    };
                }
                if (url.endsWith('/upload-sessions')) { uploadSessionPosts += 1; }
                return { ok: true, status: 200, json: async () => [] };
            },
            probeUploadConnectivity: async () => null,
            isOnline: () => true
        });
        await new Promise((r) => setTimeout(r, 5));
        ctrl.handleDeviceFilesSelected([{ name: 'Kiem_Lai_Tap_6.mp4', size: 1024, lastModified: 4 }]);
        await ctrl.runPreview();
        const nullRes = await ctrl.submitConfirmedBatch();
        assert.equal(nullRes, null, 'Null probe result must NOT be treated as permission to proceed');
        assert.equal(uploadSessionPosts, 0);
        assert.match(byId.bulkAlert.textContent, /chưa tạo phiên gửi/i);
    }

    // Scenario E: Persistent STORAGE_LOW after fresh worker-health check blocks without creating upload sessions
    {
        const { byId, doc } = buildEnv('STORAGE_LOW', 'https://media.kiemlaiuni.com');
        let workerHealthCalls = 0;
        let uploadSessionPosts = 0;
        const ctrl = bulkUi.initBulkIntakeAdmin(doc, {
            fetch: async (url) => {
                if (url.endsWith('/sources')) {
                    return {
                        ok: true, status: 200,
                        text: async () => JSON.stringify({
                            localFirstEnabled: false, defaultEncodingProfile: 'efficient-h264-v1',
                            existingEntries: [{ entryId: 'e6', episodeNumber: 6, title: 'Tập 6', status: 'DRAFT', hasAttachedVideo: false }],
                            sources: []
                        })
                    };
                }
                if (url.endsWith('/worker-health/api/status')) {
                    workerHealthCalls += 1;
                    return { ok: true, status: 200, json: async () => ({ primary: { workerId: 'worker-kali-01', observedState: 'STORAGE_LOW' } }) };
                }
                if (url.endsWith('/upload-sessions')) { uploadSessionPosts += 1; }
                return { ok: true, status: 200, json: async () => [] };
            },
            TusUploader: tusReal,
            isOnline: () => true
        });
        await new Promise((r) => setTimeout(r, 5));
        ctrl.handleDeviceFilesSelected([{ name: 'Kiem_Lai_Tap_6.mp4', size: 1024, lastModified: 5 }]);
        await ctrl.runPreview();
        const blockedDisk = await ctrl.submitConfirmedBatch();
        assert.equal(workerHealthCalls, 1);
        assert.equal(blockedDisk, null);
        assert.equal(uploadSessionPosts, 0);
        assert.match(byId.bulkAlert.textContent, /đầy đĩa/i);
    }
});
