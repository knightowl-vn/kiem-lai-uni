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
        replaceChildren(...args) { this.children = []; args.forEach((a) => this.appendChild(a)); },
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
