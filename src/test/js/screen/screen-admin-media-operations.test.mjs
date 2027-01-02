import test from 'node:test';
import assert from 'node:assert/strict';
import progressUi from '../../../main/resources/static/js/screen/screen-admin-hls-progress.js';
import opsUi from '../../../main/resources/static/js/screen/screen-admin-media-operations.js';

function createEl(tag = 'div', id = '') {
    const classes = new Set();
    const attrs = {};
    const listeners = {};
    return {
        tagName: tag.toUpperCase(),
        id,
        style: {},
        textContent: '',
        className: '',
        value: '',
        disabled: false,
        children: [],
        classList: {
            add: (c) => classes.add(c),
            remove: (c) => classes.delete(c),
            contains: (c) => classes.has(c)
        },
        setAttribute: (k, v) => { attrs[k] = String(v); },
        getAttribute: (k) => (k in attrs ? attrs[k] : null),
        appendChild(c) { this.children.push(c); return c; },
        replaceChildren(...args) { this.children = []; args.forEach((a) => this.appendChild(a)); },
        addEventListener(ev, fn) { (listeners[ev] = listeners[ev] || []).push(fn); },
        removeEventListener(ev, fn) { if (listeners[ev]) listeners[ev] = listeners[ev].filter((x) => x !== fn); },
        dispatchEvent(ev) {
            const type = typeof ev === 'string' ? ev : ev.type;
            (listeners[type] || []).slice().forEach((fn) => fn(ev));
        }
    };
}

test('Phase D Queue UI: renders summary + jobs, polls while active, stops when idle, and attaches CSRF on cancel/retry', async () => {
    const ids = [
        'mediaOperationsRoot', 'opsAlert', 'opsWorkerBadge', 'opsWorkerMeta',
        'opsActiveCount', 'opsWaitingCount', 'opsFailedCount', 'opsCompletedCount',
        'opsStorageBadge', 'opsStorageMeta', 'opsPollingNote', 'opsTableBody',
        'opsPageSummary', 'opsPrevPageBtn', 'opsNextPageBtn', 'opsRefreshBtn',
        'opsSearchForm', 'opsSearchInput'
    ];
    const byId = {};
    ids.forEach((id) => { byId[id] = createEl('div', id); });
    byId.mediaOperationsRoot.setAttribute('data-api-base', '/admin/screen/media-operations/api/jobs');

    const csrfMeta = createEl('meta'); csrfMeta.setAttribute('content', 'csrf-ops-123');
    const csrfHdr = createEl('meta'); csrfHdr.setAttribute('content', 'X-CSRF-TOKEN');
    const docListeners = {};
    const doc = {
        hidden: false,
        getElementById: (id) => byId[id] || null,
        createElement: (t) => createEl(t),
        querySelector: (sel) => sel === 'meta[name="_csrf"]' ? csrfMeta : (sel === 'meta[name="_csrf_header"]' ? csrfHdr : null),
        querySelectorAll: () => [],
        addEventListener: (ev, fn) => { (docListeners[ev] = docListeners[ev] || []).push(fn); },
        removeEventListener: (ev, fn) => { if (docListeners[ev]) docListeners[ev] = docListeners[ev].filter((x) => x !== fn); },
        dispatchEvent: (ev) => { (docListeners[ev.type] || []).slice().forEach((fn) => fn(ev)); }
    };

    const timers = [];
    const calls = [];
    let pollPhase = 'ACTIVE';

    const fetchMock = async (url, init = {}) => {
        calls.push({ url, method: init.method || 'GET', headers: init.headers || {} });
        if (url.includes('/cancel')) {
            return { ok: true, status: 200, text: async () => JSON.stringify({ jobId: 'j1', cancelled: true }) };
        }
        if (url.includes('/retry')) {
            return { ok: true, status: 202, text: async () => JSON.stringify({ outcome: 'ENQUEUED', jobId: 'j3' }) };
        }
        const summary = pollPhase === 'ACTIVE'
            ? { workerHealthState: 'ONLINE', workerConcurrency: 1, activeCount: 1, waitingCount: 2, failedCount: 1, recentCompletedCount: 4, storageHealthState: 'HEALTHY' }
            : { workerHealthState: 'ONLINE', workerConcurrency: 1, activeCount: 0, waitingCount: 0, failedCount: 0, recentCompletedCount: 5, storageHealthState: 'HEALTHY' };
        const items = pollPhase === 'ACTIVE'
            ? [
                { jobId: 'j1', assetId: 'a1', titleName: 'Kiếm Lai', entryTitle: 'Tập 1', episodeNumber: 1, episodeAdminUrl: '/admin/screen/titles/t1/entries/e1', sourceFilename: 'Kiem_Lai_Tap1.mp4', requestedRenditions: ['2160p'], operationKind: 'INITIAL_PUBLICATION', status: 'LEASED', encodingProfile: 'efficient-h264-v1', attemptCount: 1, maxAttempts: 3, cancellable: true, retryEligible: false, checkpointRetained: false, progress: { phase: 'ENCODING_VIDEO', encodePercent: 52 } },
                { jobId: 'j2', assetId: 'a2', titleName: 'Kiếm Lai', entryTitle: 'Tập 2', episodeNumber: 2, episodeAdminUrl: '/admin/screen/titles/t1/entries/e2', sourceFilename: 'Kiem_Lai_Tap2.mp4', requestedRenditions: ['2160p'], operationKind: 'INITIAL_PUBLICATION', status: 'FAILED', encodingProfile: 'efficient-h264-v1', attemptCount: 1, maxAttempts: 3, cancellable: false, retryEligible: true, checkpointRetained: true, lastError: 'R2 403' }
            ]
            : [];
        return { ok: true, status: 200, text: async () => JSON.stringify({ summary, items, page: 0, size: 20, totalElements: items.length, totalPages: items.length > 0 ? 1 : 0 }) };
    };

    const ctrl = opsUi.initMediaOperationsQueue(doc, {
        fetch: fetchMock,
        HlsProgressUi: progressUi,
        confirm: () => true,
        setTimeout: (fn, ms) => { const t = { id: timers.length + 1, fn, ms, cleared: false }; timers.push(t); return t.id; },
        clearTimeout: (id) => { const f = timers.find((x) => x.id === id); if (f) f.cleared = true; }
    });
    await new Promise((r) => setTimeout(r, 0));

    assert.equal(byId.opsActiveCount.textContent, '1');
    assert.equal(byId.opsWaitingCount.textContent, '2');
    assert.match(byId.opsWorkerBadge.textContent, /Đang hoạt động/);
    assert.equal(byId.opsTableBody.children.length, 2);
    assert.equal(timers.length, 1, 'Active queue must schedule consolidated poll');

    // Cancel & Retry attach CSRF headers
    await ctrl.cancelJob({ jobId: 'j1', checkpointRetained: false });
    await ctrl.retryJob({ jobId: 'j2', checkpointRetained: true });
    const cancelCall = calls.find((c) => c.url.includes('/j1/cancel'));
    const retryCall = calls.find((c) => c.url.includes('/j2/retry'));
    assert.equal(cancelCall.headers['X-CSRF-TOKEN'], 'csrf-ops-123');
    assert.equal(retryCall.headers['X-CSRF-TOKEN'], 'csrf-ops-123');

    // Transition to idle -> polling stops completely
    pollPhase = 'IDLE';
    const beforeCount = timers.length;
    await ctrl.loadPage({ isPoll: false });
    assert.equal(timers.length, beforeCount, 'Idle queue must NOT schedule new polls');
    assert.match(byId.opsPollingNote.textContent, /rảnh|dừng/i);
    ctrl.destroy();
});

test('HOTFIX01 Queue UI: ALREADY_SATISFIED retry response shows truthful informational message without claiming a new job was enqueued', async () => {
    const ids = [
        'mediaOperationsRoot', 'opsAlert', 'opsWorkerBadge', 'opsWorkerMeta',
        'opsActiveCount', 'opsWaitingCount', 'opsFailedCount', 'opsCompletedCount',
        'opsStorageBadge', 'opsStorageMeta', 'opsPollingNote', 'opsTableBody',
        'opsPageSummary', 'opsPrevPageBtn', 'opsNextPageBtn', 'opsRefreshBtn',
        'opsSearchForm', 'opsSearchInput'
    ];
    const byId = {};
    ids.forEach((id) => { byId[id] = createEl('div', id); });
    byId.mediaOperationsRoot.setAttribute('data-api-base', '/admin/screen/media-operations/api/jobs');

    const csrfMeta = createEl('meta'); csrfMeta.setAttribute('content', 'csrf-ops-456');
    const csrfHdr = createEl('meta'); csrfHdr.setAttribute('content', 'X-CSRF-TOKEN');
    const doc = {
        hidden: false,
        getElementById: (id) => byId[id] || null,
        createElement: (t) => createEl(t),
        querySelector: (sel) => sel === 'meta[name="_csrf"]' ? csrfMeta : (sel === 'meta[name="_csrf_header"]' ? csrfHdr : null),
        querySelectorAll: () => [],
        addEventListener: () => {},
        removeEventListener: () => {}
    };

    const fetchMock = async (url) => {
        if (url.includes('/retry')) {
            return {
                ok: true, status: 200,
                text: async () => JSON.stringify({
                    outcome: 'ALREADY_SATISFIED',
                    detail: 'Tất cả mức chất lượng yêu cầu đã sẵn sàng trên gói HLS hiện tại — không cần xử lý lại.'
                })
            };
        }
        return {
            ok: true, status: 200,
            text: async () => JSON.stringify({
                summary: { workerHealthState: 'ONLINE', workerConcurrency: 1, activeCount: 0, waitingCount: 0, failedCount: 1, recentCompletedCount: 1, storageHealthState: 'HEALTHY' },
                items: [], page: 0, size: 20, totalElements: 0, totalPages: 0
            })
        };
    };

    const ctrl = opsUi.initMediaOperationsQueue(doc, { fetch: fetchMock, HlsProgressUi: progressUi });
    await new Promise((r) => setTimeout(r, 0));

    await ctrl.retryJob({ jobId: 'j-noop', checkpointRetained: false });
    assert.match(byId.opsAlert.className, /hls-alert-info/);
    assert.match(byId.opsAlert.textContent, /đã sẵn sàng/i);
    ctrl.destroy();
});

test('DEPLOYMENT-CLOSEOUT Queue UI: renders sourceMode REMOTE_UPLOAD, WAITING_FOR_TRANSFER label, and gates retry strictly to INTAKE_FAILED', async () => {
    const ids = [
        'mediaOperationsRoot', 'opsAlert', 'opsWorkerBadge', 'opsWorkerMeta',
        'opsActiveCount', 'opsWaitingCount', 'opsFailedCount', 'opsCompletedCount',
        'opsStorageBadge', 'opsStorageMeta', 'opsPollingNote',
        'opsIntakesSection', 'opsIntakesBody',
        'opsTableBody', 'opsPageSummary', 'opsPrevPageBtn', 'opsNextPageBtn',
        'opsRefreshBtn', 'opsSearchForm', 'opsSearchInput'
    ];
    const byId = {};
    ids.forEach((id) => { byId[id] = createEl('div', id); });
    byId.mediaOperationsRoot.setAttribute('data-api-base', '/admin/screen/media-operations/api/jobs');
    byId.mediaOperationsRoot.setAttribute('data-intakes-api', '/admin/screen/media-operations/api/intakes');

    const doc = {
        hidden: false,
        getElementById: (id) => byId[id] || null,
        createElement: (t) => createEl(t),
        querySelector: () => null,
        querySelectorAll: () => [],
        addEventListener: () => {},
        removeEventListener: () => {}
    };

    const fetchMock = async (url) => {
        if (url.endsWith('/api/intakes')) {
            const payload = [
                {
                    intakeId: 'int-wait',
                    sourceMode: 'REMOTE_UPLOAD',
                    originalFilename: 'Ep3_HEVC.mp4',
                    status: 'WAITING_FOR_TRANSFER',
                    retryEligible: false
                },
                {
                    intakeId: 'int-fail',
                    sourceMode: 'REMOTE_UPLOAD',
                    originalFilename: 'Ep4_HEVC.mp4',
                    status: 'INTAKE_FAILED',
                    retryEligible: true,
                    failureReason: 'Transient probe timeout'
                }
            ];
            return {
                ok: true, status: 200,
                json: async () => payload,
                text: async () => JSON.stringify(payload)
            };
        }
        return {
            ok: true, status: 200,
            text: async () => JSON.stringify({
                summary: { workerHealthState: 'ONLINE', workerConcurrency: 1, activeCount: 0, waitingCount: 0, failedCount: 0, recentCompletedCount: 0, storageHealthState: 'HEALTHY' },
                items: [], page: 0, size: 20, totalElements: 0, totalPages: 0
            })
        };
    };

    const ctrl = opsUi.initMediaOperationsQueue(doc, { fetch: fetchMock, HlsProgressUi: progressUi });
    await new Promise((r) => setTimeout(r, 10));

    assert.equal(byId.opsIntakesSection.hidden, false);
    assert.equal(byId.opsIntakesBody.children.length, 2);

    const rowWait = byId.opsIntakesBody.children[0];
    assert.equal(rowWait.children[1].textContent, 'Tải từ thiết bị');
    assert.equal(rowWait.children[2].children[0].children[1].textContent, 'Chờ truyền tệp');
    assert.equal(rowWait.children[3].children.length, 1, 'WAITING_FOR_TRANSFER row must only show Cancel, never Retry');
    assert.equal(rowWait.children[3].children[0].textContent, 'Hủy');

    const rowFail = byId.opsIntakesBody.children[1];
    assert.equal(rowFail.children[1].textContent, 'Tải từ thiết bị');
    assert.equal(rowFail.children[3].children.length, 2, 'Unresolved failed intake exposes retry + safe Archive');
    assert.equal(rowFail.children[3].children[0].textContent, 'Tiếp tục / Thử lại');
    assert.equal(rowFail.children[3].children[1].textContent, 'Lưu trữ');
    ctrl.destroy();
});


test('FINAL01 DEF-09/15 Queue UI: combines intake error/active counts truthfully, keeps polling for active intakes, preserves real DOM status dots, and strips UUIDs', async () => {
    const ids = [
        'mediaOperationsRoot', 'opsAlert', 'opsWorkerBadge', 'opsWorkerMeta',
        'opsActiveCount', 'opsWaitingCount', 'opsFailedCount', 'opsCompletedCount',
        'opsStorageBadge', 'opsStorageMeta', 'opsPollingNote', 'opsIntakesSection',
        'opsIntakesBody', 'opsTableBody', 'opsPageSummary', 'opsPrevPageBtn',
        'opsNextPageBtn', 'opsRefreshBtn', 'opsSearchForm', 'opsSearchInput'
    ];
    const byId = {};
    ids.forEach((id) => {
        const el = createEl('div', id);
        el.nodeType = 1; // Simulate real browser DOM node
        byId[id] = el;
    });
    byId.mediaOperationsRoot.setAttribute('data-api-base', '/admin/screen/media-operations/api/jobs');
    byId.mediaOperationsRoot.setAttribute('data-intakes-api', '/admin/screen/media-operations/api/intakes');

    const csrfMeta = createEl('meta'); csrfMeta.setAttribute('content', 'csrf-ops-final01');
    const csrfHdr = createEl('meta'); csrfHdr.setAttribute('content', 'X-CSRF-TOKEN');
    const doc = {
        hidden: false,
        getElementById: (id) => byId[id] || null,
        createElement: (t) => { const e = createEl(t); e.nodeType = 1; return e; },
        querySelector: (sel) => sel === 'meta[name="_csrf"]' ? csrfMeta : (sel === 'meta[name="_csrf_header"]' ? csrfHdr : null),
        querySelectorAll: () => [],
        addEventListener: () => {},
        removeEventListener: () => {}
    };

    const timers = [];
    const fetchMock = async (url) => {
        if (url.endsWith('/api/intakes')) {
            return {
                ok: true, status: 200,
                json: async () => [
                    {
                        intakeId: 'bd85754c-28cd-42fc-b681-77c58e8fa5f2',
                        sourceMode: 'REMOTE_UPLOAD',
                        originalFilename: 'Tap4.mp4',
                        sourceRelativePath: 'uploads/Tap4-bd85754c.mp4',
                        verifiedSha256: 'b'.repeat(64),
                        status: 'INTAKE_FAILED',
                        failureCode: 'SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED',
                        failureReason: 'ScreenEntry [11111111-2222-3333-4444-555555555555] đã có video media asset [66666666-7777-8888-9999-000000000000] được gắn.',
                        retryEligible: false
                    },
                    {
                        intakeId: 'd32b46e5-1747-4577-8cac-e1e307c08b66',
                        sourceMode: 'REMOTE_UPLOAD',
                        originalFilename: 'Tap3.mp4',
                        status: 'RECEIVING_SOURCE',
                        retryEligible: false
                    }
                ]
            };
        }
        return {
            ok: true, status: 200,
            text: async () => JSON.stringify({
                summary: { workerHealthState: 'ONLINE', workerConcurrency: 1, activeCount: 0, waitingCount: 0, failedCount: 0, recentCompletedCount: 1, storageHealthState: 'HEALTHY' },
                items: [], page: 0, size: 20, totalElements: 0, totalPages: 0
            })
        };
    };

    const ctrl = opsUi.initMediaOperationsQueue(doc, {
        fetch: fetchMock,
        HlsProgressUi: progressUi,
        setTimeout: (fn, ms) => { const t = { id: timers.length + 1, fn, ms, cleared: false }; timers.push(t); return t.id; },
        clearTimeout: (id) => { const f = timers.find((x) => x.id === id); if (f) f.cleared = true; }
    });
    await new Promise((r) => setTimeout(r, 10));

    assert.equal(byId.opsFailedCount.textContent, '1', 'Failed intake must be reflected in Error counter (not Lỗi: 0)');
    assert.equal(byId.opsActiveCount.textContent, '1', 'Active transferring intake must be reflected in Active counter');
    assert.ok(timers.length >= 1, 'Polling must remain active while an intake is RECEIVING_SOURCE even when packaging activeCount == 0');
    assert.equal(byId.opsWorkerBadge.children.length, 2, 'Real DOM status badge must preserve both dot and label spans');
    assert.equal(byId.opsWorkerBadge.children[0].className, 'kl-dot is-success');
    const sanitized = opsUi.sanitizeText('ScreenEntry [11111111-2222-3333-4444-555555555555] đã có video.');
    assert.ok(!sanitized.includes('11111111-2222'), 'UUIDs must be stripped from default error summary');
    ctrl.destroy();
});

test('SIMPLIFY01 Queue UI: hides superseded failures from errors/active table into collapsed history, keeps genuine failures visible, and wires safe Archive POST with CSRF', async () => {
    const ids = [
        'mediaOperationsRoot', 'opsAlert', 'opsWorkerBadge', 'opsWorkerMeta',
        'opsActiveCount', 'opsWaitingCount', 'opsFailedCount', 'opsCompletedCount',
        'opsStorageBadge', 'opsStorageMeta', 'opsPollingNote',
        'opsIntakesSection', 'opsIntakesBody',
        'opsIntakeHistorySection', 'opsIntakeHistorySummary', 'opsIntakeHistoryBody',
        'opsTableBody', 'opsPageSummary', 'opsPrevPageBtn', 'opsNextPageBtn',
        'opsRefreshBtn', 'opsSearchForm', 'opsSearchInput'
    ];
    const byId = {};
    ids.forEach((id) => {
        const el = createEl('div', id);
        el.nodeType = 1;
        byId[id] = el;
    });
    byId.mediaOperationsRoot.setAttribute('data-api-base', '/admin/screen/media-operations/api/jobs');
    byId.mediaOperationsRoot.setAttribute('data-intakes-api', '/admin/screen/media-operations/api/intakes');

    const csrfMeta = createEl('meta'); csrfMeta.setAttribute('content', 'csrf-simplify-01');
    const csrfHdr = createEl('meta'); csrfHdr.setAttribute('content', 'X-CSRF-TOKEN');
    const doc = {
        hidden: false,
        getElementById: (id) => byId[id] || null,
        createElement: (t) => { const e = createEl(t); e.nodeType = 1; return e; },
        querySelector: (sel) => sel === 'meta[name="_csrf"]' ? csrfMeta : (sel === 'meta[name="_csrf_header"]' ? csrfHdr : null),
        querySelectorAll: () => [],
        addEventListener: () => {},
        removeEventListener: () => {}
    };

    let scenario = 'EP3_EP4_RESOLVED';
    const archiveCalls = [];
    const fetchMock = async (url, init = {}) => {
        if (url.includes('/archive')) {
            archiveCalls.push({ url, method: init.method, headers: init.headers || {} });
            const respObj = { intakeId: 'ep7-unresolved', status: 'CANCELLED', failureCode: 'ARCHIVED_BY_ADMIN', resolved: true };
            return { ok: true, status: 200, text: async () => JSON.stringify(respObj) };
        }
        if (url.endsWith('/api/intakes')) {
            const payload = scenario === 'EP3_EP4_RESOLVED'
                ? [
                    {
                        intakeId: 'd32b46e5-1747-4577-8cac-e1e307c08b66',
                        episodeNumber: 3, targetLabel: 'Tập 3', sourceMode: 'REMOTE_UPLOAD',
                        originalFilename: 'Ep3.mp4', status: 'INTAKE_FAILED',
                        failureCode: 'SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED',
                        resolved: true, resolvedByIntakeId: 'afd13445-2dc1-4831-bb63-587128e3c007',
                        updatedAt: '2026-12-29T13:56:00Z'
                    },
                    {
                        intakeId: 'bd85754c-28cd-42fc-b681-77c58e8fa5f2',
                        episodeNumber: 4, targetLabel: 'Tập 4', sourceMode: 'REMOTE_UPLOAD',
                        originalFilename: 'Ep4.mp4', status: 'INTAKE_FAILED',
                        failureCode: 'SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED',
                        resolved: true, resolvedByIntakeId: '8e7b7d35-81d9-44df-948d-a186501e02f2',
                        updatedAt: '2026-12-29T13:56:00Z'
                    },
                    {
                        intakeId: 'afd13445-2dc1-4831-bb63-587128e3c007',
                        episodeNumber: 3, targetLabel: 'Tập 3', sourceMode: 'REMOTE_UPLOAD',
                        originalFilename: 'Ep3.mp4', status: 'PACKAGING_JOB_CREATED',
                        resolved: true, completedAt: '2026-12-30T03:08:00Z'
                    },
                    {
                        intakeId: '8e7b7d35-81d9-44df-948d-a186501e02f2',
                        episodeNumber: 4, targetLabel: 'Tập 4', sourceMode: 'REMOTE_UPLOAD',
                        originalFilename: 'Ep4.mp4', status: 'PACKAGING_JOB_CREATED',
                        resolved: true, completedAt: '2026-12-30T03:08:00Z'
                    }
                ]
                : [
                    {
                        intakeId: 'ep7-unresolved',
                        episodeNumber: 7, targetLabel: 'Tập 7', sourceMode: 'REMOTE_UPLOAD',
                        originalFilename: 'Ep7.mp4', sourceRelativePath: 'uploads/Ep7.mp4',
                        verifiedSha256: 'c'.repeat(64),
                        status: 'INTAKE_FAILED', failureCode: 'SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED',
                        resolved: false, retryEligible: false
                    }
                ];
            return { ok: true, status: 200, json: async () => payload, text: async () => JSON.stringify(payload) };
        }
        return {
            ok: true, status: 200,
            text: async () => JSON.stringify({
                summary: { workerHealthState: 'ONLINE', workerConcurrency: 1, activeCount: 1, waitingCount: 1, failedCount: 0, recentCompletedCount: 1, storageHealthState: 'HEALTHY' },
                items: [], page: 0, size: 20, totalElements: 0, totalPages: 0
            })
        };
    };

    const ctrl = opsUi.initMediaOperationsQueue(doc, {
        fetch: fetchMock,
        HlsProgressUi: progressUi,
        confirm: () => true,
        setTimeout: () => 1,
        clearTimeout: () => {}
    });
    await new Promise((r) => setTimeout(r, 15));

    // Live incident regression: Ep 3 encoding, Ep 4 waiting, superseded Ep 3/4 failures -> Errors MUST be 0!
    assert.equal(byId.opsActiveCount.textContent, '1');
    assert.equal(byId.opsWaitingCount.textContent, '1');
    assert.equal(byId.opsFailedCount.textContent, '0', 'Resolved historical failures must not inflate actionable Error count');
    assert.equal(byId.opsIntakesSection.hidden, true, 'No actionable intakes -> section hidden cleanly');
    assert.equal(byId.opsIntakeHistorySection.hidden, false, 'Collapsed history disclosure retains resolved records');
    assert.equal(byId.opsIntakeHistoryBody.children.length, 4);
    assert.equal(byId.opsIntakeHistorySummary.textContent, 'Lịch sử tiếp nhận nguồn (4)');

    // Genuine unresolved error alongside active job MUST stay visible and expose Archive action
    scenario = 'GENUINE_UNRESOLVED';
    await ctrl.loadPage({ isPoll: false });
    await new Promise((r) => setTimeout(r, 15));

    assert.equal(byId.opsFailedCount.textContent, '1', 'Genuine unresolved failure must remain counted even while another job runs');
    assert.equal(byId.opsIntakesSection.hidden, false);
    assert.equal(byId.opsIntakesBody.children.length, 1);
    const actionsCell = byId.opsIntakesBody.children[0].children[3];
    assert.equal(actionsCell.children[0].textContent, 'Dùng lại cùng tệp');
    assert.equal(actionsCell.children[1].textContent, 'Lưu trữ');

    // Trigger Archive action -> calls POST .../archive with CSRF
    await ctrl.archiveIntake({ intakeId: 'ep7-unresolved' });
    assert.equal(archiveCalls.length, 1);
    assert.match(archiveCalls[0].url, /\/api\/intakes\/ep7-unresolved\/archive$/);
    assert.equal(archiveCalls[0].method, 'POST');
    assert.equal(archiveCalls[0].headers['X-CSRF-TOKEN'], 'csrf-simplify-01');
    ctrl.destroy();
});

test('CONSOLIDATE01 Worker presentation: truthfully distinguishes all 8 operational states without fabricating healthy telemetry', () => {
    const idle = opsUi.resolveWorkerHealthPresentation({
        workerId: 'worker-kali-01', observedState: 'ONLINE_IDLE',
        activePackagingJobs: 0, maxPackagingConcurrency: 1, activeSourceTransfers: 0, activeSourceValidations: 0,
        sourceFreeBytes: 120 * 1073741824, sourceTotalBytes: 500 * 1073741824,
        r2HealthState: 'HEALTHY', storageAlertActive: false
    });
    assert.equal(idle.label, 'Đang hoạt động (rảnh)');
    assert.equal(idle.dot, 'success');
    assert.equal(idle.hasIssue, false);
    assert.equal(idle.diskText, 'Đĩa trống: 120.0 / 500.0 GB');
    assert.equal(idle.storageMeta.text, 'Bình thường');

    const busy = opsUi.resolveWorkerHealthPresentation({
        workerId: 'worker-kali-01', observedState: 'ONLINE_BUSY',
        activePackagingJobs: 1, maxPackagingConcurrency: 1, activeSourceTransfers: 2, activeSourceValidations: 1,
        r2HealthState: 'HEALTHY'
    });
    assert.equal(busy.label, 'Đang hoạt động (đang xử lý)');
    assert.equal(busy.dot, 'success');
    assert.equal(busy.hasIssue, false);
    assert.match(busy.workloadText, /Mã hóa: 1\/1 · Tải lên: 2 · Xác minh: 1/);

    const stale = opsUi.resolveWorkerHealthPresentation({
        workerId: 'worker-kali-01', observedState: 'STALE', r2HealthState: 'HEALTHY',
        actionableNotice: 'Tín hiệu máy xử lý đang chậm'
    });
    assert.equal(stale.label, 'Tín hiệu chậm');
    assert.equal(stale.dot, 'warning');
    assert.equal(stale.hasIssue, true);

    const offline = opsUi.resolveWorkerHealthPresentation({
        workerId: 'worker-kali-01', observedState: 'OFFLINE', r2HealthState: 'UNKNOWN'
    });
    assert.equal(offline.label, 'Ngoại tuyến');
    assert.equal(offline.dot, 'danger');
    assert.equal(offline.severity, 'danger');
    assert.equal(offline.hasIssue, true);

    const noWorker = opsUi.resolveWorkerHealthPresentation({
        workerId: null, observedState: 'OFFLINE', pendingPackagingJobs: 2, r2HealthState: 'UNKNOWN'
    });
    assert.equal(noWorker.label, 'Chưa có máy xử lý đăng ký');
    assert.equal(noWorker.dot, 'neutral');
    assert.equal(noWorker.hasIssue, true);
    assert.equal(noWorker.diskText, 'Đĩa trống: Chưa có dữ liệu');

    const unavailable = opsUi.resolveWorkerHealthPresentation(null);
    assert.equal(unavailable.label, 'Chưa xác minh');
    assert.equal(unavailable.dot, 'neutral');
    assert.equal(unavailable.hasIssue, true);
    assert.match(unavailable.notice, /Không thể đọc dữ liệu trạng thái máy xử lý/);

    const lowDisk = opsUi.resolveWorkerHealthPresentation({
        workerId: 'worker-kali-01', observedState: 'STORAGE_LOW', storageAlertActive: true,
        sourceFreeBytes: 0.2 * 1073741824, sourceTotalBytes: 500 * 1073741824, r2HealthState: 'HEALTHY'
    });
    assert.equal(lowDisk.label, 'Dung lượng đĩa thấp');
    assert.equal(lowDisk.dot, 'warning');
    assert.equal(lowDisk.hasIssue, true);

    const degradedR2 = opsUi.resolveWorkerHealthPresentation({
        workerId: 'worker-kali-01', observedState: 'ONLINE_IDLE',
        r2HealthState: 'DEGRADED_OPEN', r2HealthReason: 'R2 503 timeout'
    });
    assert.equal(degradedR2.storageMeta.text, 'Tạm ngắt bảo vệ R2');
    assert.equal(degradedR2.storageMeta.dot, 'danger');
    assert.equal(degradedR2.hasIssue, true);
    assert.equal(degradedR2.severity, 'danger');
    assert.match(degradedR2.notice, /R2 503 timeout/);

    // Queue summary mapping distinguishes no-worker vs registered offline
    assert.equal(opsUi.resolveQueueSummaryWorkerMeta({ workerHealthState: 'OFFLINE', workerId: null }).text, 'Chưa có máy xử lý đăng ký');
    assert.equal(opsUi.resolveQueueSummaryWorkerMeta({ workerHealthState: 'OFFLINE', workerId: 'worker-kali-01' }).text, 'Ngoại tuyến');
    assert.equal(opsUi.resolveQueueSummaryWorkerMeta(null).text, 'Chưa xác minh');
});

test('CONSOLIDATE01 Worker details: zero continuous worker-health polling; bounded on-demand fetch only on expand or manual refresh', async () => {
    const ids = [
        'mediaOperationsRoot', 'opsAlert', 'opsWorkerBadge', 'opsWorkerMeta', 'opsWorkerDisk',
        'opsWorkerNotice', 'opsWorkerDetails', 'opsWhLoadState', 'opsWhIdentity',
        'opsWhHeartbeat', 'opsWhVersion', 'opsWhWorkload', 'opsWhStorage', 'opsWhReadiness',
        'opsActiveCount', 'opsWaitingCount', 'opsFailedCount', 'opsCompletedCount',
        'opsStorageBadge', 'opsStorageMeta', 'opsPollingNote',
        'opsTableBody', 'opsPageSummary', 'opsPrevPageBtn', 'opsNextPageBtn',
        'opsRefreshBtn', 'opsSearchForm', 'opsSearchInput'
    ];
    const byId = {};
    ids.forEach((id) => {
        const el = createEl(id === 'opsWorkerDetails' ? 'details' : 'div', id);
        el.nodeType = 1;
        el.open = false;
        byId[id] = el;
    });
    byId.mediaOperationsRoot.setAttribute('data-api-base', '/admin/screen/media-operations/api/jobs');
    byId.mediaOperationsRoot.setAttribute('data-worker-health-api', '/admin/screen/worker-health/api/status');
    byId.mediaOperationsRoot.setAttribute('data-initial-worker-state', 'ONLINE_IDLE');

    const doc = {
        hidden: false,
        getElementById: (id) => byId[id] || null,
        createElement: (t) => { const e = createEl(t); e.nodeType = 1; return e; },
        querySelector: () => null,
        querySelectorAll: () => [],
        addEventListener: () => {},
        removeEventListener: () => {}
    };

    const timers = [];
    const requestedUrls = [];
    let workerHealthFail = false;

    const fetchMock = async (url) => {
        requestedUrls.push(url);
        if (url === '/admin/screen/worker-health/api/status') {
            if (workerHealthFail) {
                return { ok: false, status: 503, text: async () => '' };
            }
            return {
                ok: true, status: 200,
                text: async () => JSON.stringify({
                    primary: {
                        workerId: 'worker-kali-01',
                        displayName: 'Kali Media Worker',
                        runtimeRole: 'MEDIA_WORKER',
                        observedState: 'ONLINE_BUSY',
                        softwareVersion: 'ms08-next05-06',
                        protocolVersion: 1,
                        versionCompatible: true,
                        acceptingUploads: true,
                        activePackagingJobs: 1,
                        maxPackagingConcurrency: 1,
                        pendingPackagingJobs: 2,
                        activeSourceTransfers: 1,
                        activeSourceValidations: 0,
                        sourceFreeBytes: 112 * 1073741824,
                        sourceTotalBytes: 500 * 1073741824,
                        scratchFreeBytes: 55 * 1073741824,
                        scratchTotalBytes: 100 * 1073741824,
                        checkpointUsedBytes: 1.5 * 1073741824,
                        checkpointCount: 2,
                        r2HealthState: 'HEALTHY',
                        dbHealthState: 'HEALTHY',
                        ffmpegReady: true,
                        lastHeartbeatAt: '2026-12-30T10:00:00Z',
                        storageAlertActive: false,
                        actionableNotice: null
                    },
                    workers: []
                })
            };
        }
        return {
            ok: true, status: 200,
            text: async () => JSON.stringify({
                summary: {
                    workerHealthState: 'ONLINE',
                    workerId: 'worker-kali-01',
                    workerConcurrency: 1,
                    activeCount: 1,
                    waitingCount: 1,
                    failedCount: 0,
                    recentCompletedCount: 2,
                    storageHealthState: 'HEALTHY'
                },
                items: [], page: 0, size: 20, totalElements: 0, totalPages: 0
            })
        };
    };

    const ctrl = opsUi.initMediaOperationsQueue(doc, {
        fetch: fetchMock,
        HlsProgressUi: progressUi,
        setTimeout: (fn, ms) => { const t = { id: timers.length + 1, fn, ms, cleared: false }; timers.push(t); return t.id; },
        clearTimeout: (id) => { const f = timers.find((x) => x.id === id); if (f) f.cleared = true; }
    });
    await new Promise((r) => setTimeout(r, 15));

    // Initial load + 2 active queue poll ticks MUST NOT call /worker-health/api/status
    assert.equal(requestedUrls.filter((u) => u.includes('/worker-health/api/status')).length, 0);
    await ctrl.loadPage({ isPoll: true });
    await ctrl.loadPage({ isPoll: true });
    assert.equal(requestedUrls.filter((u) => u.includes('/worker-health/api/status')).length, 0,
        'Continuous queue polling must NEVER poll /worker-health/api/status');

    // Expanding Chi tiết kỹ thuật triggers 1 bounded on-demand read
    byId.opsWorkerDetails.open = true;
    byId.opsWorkerDetails.dispatchEvent('toggle');
    await new Promise((r) => setTimeout(r, 15));

    assert.equal(requestedUrls.filter((u) => u.includes('/worker-health/api/status')).length, 1);
    assert.match(byId.opsWhIdentity.textContent, /Kali Media Worker \(worker-kali-01\)/);
    assert.match(byId.opsWhVersion.textContent, /ms08-next05-06 · giao thức v1 \(tương thích\)/);
    assert.match(byId.opsWhStorage.textContent, /112\.0\/500\.0 GB trống/);
    assert.match(byId.opsWorkerDisk.textContent, /112\.0 \/ 500\.0 GB/);
    assert.match(byId.opsWhReadiness.textContent, /FFmpeg: Sẵn sàng/);

    // Manual Refresh triggers 1 bounded worker-health refresh; if endpoint fails, shows truthful error
    workerHealthFail = true;
    byId.opsRefreshBtn.dispatchEvent('click');
    await new Promise((r) => setTimeout(r, 15));
    assert.equal(requestedUrls.filter((u) => u.includes('/worker-health/api/status')).length, 2);
    assert.match(byId.opsWhLoadState.textContent, /Không thể cập nhật thông số máy xử lý/);
    ctrl.destroy();
});

test('TIMELINE02 Unified Workspace UI: SSR hydration avoids duplicate initial fetch, polls via 1 /api/workspace request, updates worker freshness atomically, and fences out-of-order responses', async () => {
    const ids = [
        'mediaOperationsRoot', 'opsAlert', 'opsWorkerBadge', 'opsWorkerMeta', 'opsWorkerDisk',
        'opsWorkerObserved', 'opsWorkerNotice', 'opsWorkerDetails', 'opsWhLoadState', 'opsWhIdentity',
        'opsWhHeartbeat', 'opsWhVersion', 'opsWhWorkload', 'opsWhStorage', 'opsWhReadiness',
        'opsActiveCount', 'opsWaitingCount', 'opsFailedCount', 'opsCompletedCount',
        'opsStorageBadge', 'opsStorageMeta', 'opsPollingNote',
        'opsUnifiedList', 'opsHistorySection', 'opsHistorySummary', 'opsHistoryList',
        'opsPageSummary', 'opsPrevPageBtn', 'opsNextPageBtn', 'opsRefreshBtn',
        'opsSearchForm', 'opsSearchInput', 'opsInitialWorkspace'
    ];
    const byId = {};
    ids.forEach((id) => {
        const el = createEl(id === 'opsWorkerDetails' || id === 'opsHistorySection' ? 'details' : 'div', id);
        el.nodeType = 1;
        el.open = false;
        byId[id] = el;
    });
    byId.mediaOperationsRoot.setAttribute('data-workspace-api', '/admin/screen/media-operations/api/workspace');
    byId.mediaOperationsRoot.setAttribute('data-api-base', '/admin/screen/media-operations/api/jobs');
    byId.mediaOperationsRoot.setAttribute('data-intakes-api', '/admin/screen/media-operations/api/intakes');

    const initialSnapshot = {
        observedAt: '2027-01-01T14:00:00Z',
        workerHealth: {
            telemetryAvailable: true,
            metricsStaleOrOffline: false,
            primary: {
                workerId: 'worker-kali-01', displayName: 'Kali Worker', runtimeRole: 'MEDIA_WORKER',
                observedState: 'ONLINE_BUSY', softwareVersion: 'ms08-timeline02', protocolVersion: 1,
                versionCompatible: true, acceptingUploads: true,
                activePackagingJobs: 1, maxPackagingConcurrency: 1, pendingPackagingJobs: 1,
                activeSourceTransfers: 0, activeSourceValidations: 0,
                sourceFreeBytes: 120 * 1073741824, sourceTotalBytes: 500 * 1073741824,
                scratchFreeBytes: 60 * 1073741824, scratchTotalBytes: 120 * 1073741824,
                checkpointUsedBytes: 1.5 * 1073741824, checkpointCount: 2,
                r2HealthState: 'HEALTHY', dbHealthState: 'HEALTHY', ffmpegReady: true,
                lastHeartbeatAt: '2027-01-01T13:59:50Z', storageAlertActive: false, actionableNotice: null
            },
            totalWorkers: 1,
            observedAt: '2027-01-01T14:00:00Z'
        },
        summary: { activeCount: 1, waitingCount: 2, needsAttentionCount: 1, recentCompletedCount: 3, historyCount: 1, hasActiveWork: true, countsExact: true },
        items: [
            {
                operationId: 'JOB:j1', operationType: 'PACKAGING_JOB', sourceAction: 'INITIAL_ATTACH',
                titleName: 'Kiếm Lai', entryTitle: 'Tập 5', episodeNumber: 5,
                episodePublicationStatus: 'DRAFT', episodePublicationLabel: 'Bản nháp',
                packagingJobId: 'j1', requestedRenditions: ['2160p'], originalFilename: 'Ep5.mp4',
                operatorStatusCode: 'PROCESSING', operatorStatusLabel: 'Đang xử lý', statusTone: 'active',
                statusExplanation: 'Đang mã hóa', progressPercent: 55, etaSeconds: 300,
                actions: { primaryAction: 'OPEN_EPISODE', episodeAdminUrl: '/admin/screen/titles/t1/entries/e5', canCancelJob: true },
                diagnostics: { rawJobStatus: 'LEASED', progressPhase: 'ENCODING_VIDEO', attemptCount: 1, maxAttempts: 3, createdAt: '2027-01-01T13:50:00Z' },
                createdAt: '2027-01-01T13:50:00Z', updatedAt: '2027-01-01T13:59:00Z', attemptStartedAt: '2027-01-01T13:51:00Z'
            },
            {
                operationId: 'REPL:r1', operationType: 'STAGED_REPLACEMENT', sourceAction: 'STAGED_REPLACEMENT',
                titleName: 'Kiếm Lai', entryTitle: 'Tập 2', episodeNumber: 2,
                episodePublicationStatus: 'PUBLISHED', episodePublicationLabel: 'Công khai', liveVideoProtected: true,
                replacementId: 'r1', requestedRenditions: ['2160p', '1080p'], originalFilename: 'Ep2_remaster.mp4',
                operatorStatusCode: 'READY', operatorStatusLabel: 'Sẵn sàng', statusTone: 'success',
                statusExplanation: 'Chờ xác nhận chuyển đổi — video đang phát công khai chưa thay đổi.',
                awaitingCutoverConfirmation: true,
                actions: { primaryAction: 'OPEN_CUTOVER', cutoverUrl: '/admin/screen/titles/t1/entries/e2#stagedReplacementSection', episodeAdminUrl: '/admin/screen/titles/t1/entries/e2' },
                diagnostics: { rawReplacementStatus: 'READY_FOR_CUTOVER', rawJobStatus: 'SUCCEEDED', createdAt: '2027-01-01T13:00:00Z' },
                createdAt: '2027-01-01T13:00:00Z', updatedAt: '2027-01-01T13:55:00Z'
            }
        ],
        history: [
            {
                operationId: 'INT:h1', operationType: 'INTAKE', sourceAction: 'INITIAL_ATTACH',
                titleName: 'Kiếm Lai', entryTitle: 'Tập 1', episodeNumber: 1,
                operatorStatusCode: 'ARCHIVED', operatorStatusLabel: 'Đã lưu trữ', statusTone: 'neutral',
                statusExplanation: 'Bản ghi lỗi đã lưu trữ.',
                actions: { primaryAction: 'OPEN_EPISODE', episodeAdminUrl: '/admin/screen/titles/t1/entries/e1', canArchiveIntake: false, canRetryIntake: false },
                diagnostics: { rawIntakeStatus: 'CANCELLED', failureCode: 'ARCHIVED_BY_ADMIN', createdAt: '2027-01-01T12:00:00Z' },
                createdAt: '2027-01-01T12:00:00Z', completedAt: '2027-01-01T12:10:00Z'
            }
        ],
        page: 0, size: 20, totalElements: 2, totalPages: 1, paginationBounded: false, statusFilter: 'ALL', searchQuery: ''
    };
    byId.opsInitialWorkspace.textContent = JSON.stringify(initialSnapshot);

    const doc = {
        hidden: false,
        getElementById: (id) => byId[id] || null,
        createElement: (t) => { const e = createEl(t); e.nodeType = 1; return e; },
        querySelector: () => null,
        querySelectorAll: () => [],
        addEventListener: () => {},
        removeEventListener: () => {}
    };

    const timers = [];
    const requestedUrls = [];
    const deferredResolvers = [];

    const fetchMock = (url) => {
        requestedUrls.push(url);
        return new Promise((resolve) => {
            deferredResolvers.push(resolve);
        });
    };

    const ctrl = opsUi.initMediaOperationsQueue(doc, {
        fetch: fetchMock,
        HlsProgressUi: progressUi,
        setTimeout: (fn, ms) => { const t = { id: timers.length + 1, fn, ms, cleared: false }; timers.push(t); return t.id; },
        clearTimeout: (id) => { const f = timers.find((x) => x.id === id); if (f) f.cleared = true; }
    });

    // 1. SSR hydration avoids redundant immediate fetch on mount!
    assert.equal(requestedUrls.length, 0, 'Unified mode with SSR JSON must perform 0 redundant initial fetches');
    assert.equal(byId.opsActiveCount.textContent, '1');
    assert.equal(byId.opsWaitingCount.textContent, '2');
    assert.equal(byId.opsFailedCount.textContent, '1');
    assert.equal(byId.opsUnifiedList.children.length, 2);
    assert.equal(byId.opsHistorySection.hidden, false);
    assert.equal(byId.opsHistoryList.children.length, 1);
    assert.equal(timers.length, 1, 'Active work schedules 1 adaptive poll');

    // 2. Out-of-order response fencing + atomic Worker offline/unavailable transitions
    const pSlowOlder = ctrl.loadWorkspace({ isPoll: false });
    const pFastNewer = ctrl.loadWorkspace({ isPoll: false });
    assert.equal(requestedUrls.length, 2);
    assert.ok(requestedUrls.every((u) => u.startsWith('/admin/screen/media-operations/api/workspace')),
        'Unified mode must ONLY fetch /api/workspace (never /api/jobs or /api/intakes or /worker-health/api/status)');

    // Newer response arrives first: Worker transitions to OFFLINE (last-known label applied!)
    const newerOfflineWs = structuredClone(initialSnapshot);
    newerOfflineWs.workerHealth.metricsStaleOrOffline = true;
    newerOfflineWs.workerHealth.primary.observedState = 'OFFLINE';
    newerOfflineWs.workerHealth.primary.actionableNotice = 'Máy xử lý ngoại tuyến.';
    deferredResolvers[1]({ ok: true, status: 200, text: async () => JSON.stringify(newerOfflineWs) });
    await pFastNewer;

    assert.match(byId.opsWorkerMeta.textContent, /Ghi nhận lần cuối/);
    assert.match(byId.opsWorkerDisk.textContent, /Đĩa \(lần cuối\)/);
    assert.match(byId.opsWhWorkload.textContent, /\(Ghi nhận lần cuối\)/);

    // Slower older response arrives later with ONLINE_BUSY -> MUST be ignored!
    deferredResolvers[0]({ ok: true, status: 200, text: async () => JSON.stringify(initialSnapshot) });
    await pSlowOlder;
    assert.match(byId.opsWorkerMeta.textContent, /Ghi nhận lần cuối/, 'Older response must NEVER overwrite newer Worker state');

    // 3. Telemetry becomes unavailable after a previously valid refresh -> switches truthfully to Chưa xác minh
    const pUnavailable = ctrl.loadWorkspace({ isPoll: false });
    const unavailableWs = structuredClone(initialSnapshot);
    unavailableWs.workerHealth = { telemetryAvailable: false, metricsStaleOrOffline: true, primary: null, totalWorkers: 0, observedAt: '2027-01-01T14:02:00Z' };
    unavailableWs.summary.hasActiveWork = false;
    unavailableWs.summary.activeCount = 0;
    unavailableWs.summary.waitingCount = 0;
    deferredResolvers[2]({ ok: true, status: 200, text: async () => JSON.stringify(unavailableWs) });
    await pUnavailable;

    assert.equal(byId.opsWhIdentity.textContent, 'Chưa xác minh');
    assert.match(byId.opsWhLoadState.textContent, /Không thể đọc thông số máy xử lý/);
    ctrl.destroy();
});

test('CORRECTIVE01 P1-A, P2-A & P2-B Unified UI: bounded pagination stays navigable across reachablePages, renders scopeNotice + activityUnconfirmed last-known progress, and skips history on collapsed poll until expand', async () => {
    const ids = [
        'mediaOperationsRoot', 'opsAlert', 'opsWorkerBadge', 'opsWorkerMeta', 'opsWorkerDisk',
        'opsWorkerObserved', 'opsWorkerNotice', 'opsWorkerDetails', 'opsWhLoadState', 'opsWhIdentity',
        'opsWhHeartbeat', 'opsWhVersion', 'opsWhWorkload', 'opsWhStorage', 'opsWhReadiness',
        'opsActiveCount', 'opsWaitingCount', 'opsFailedCount', 'opsCompletedCount',
        'opsStorageBadge', 'opsStorageMeta', 'opsPollingNote', 'opsScopeNotice',
        'opsUnifiedList', 'opsHistorySection', 'opsHistorySummary', 'opsHistoryList',
        'opsPageSummary', 'opsPrevPageBtn', 'opsNextPageBtn', 'opsRefreshBtn',
        'opsSearchForm', 'opsSearchInput'
    ];
    const byId = {};
    ids.forEach((id) => {
        const el = createEl(id === 'opsWorkerDetails' || id === 'opsHistorySection' ? 'details' : 'div', id);
        el.nodeType = 1;
        el.open = false;
        byId[id] = el;
    });
    byId.mediaOperationsRoot.setAttribute('data-workspace-api', '/admin/screen/media-operations/api/workspace');
    byId.mediaOperationsRoot.setAttribute('data-api-base', '/admin/screen/media-operations/api/jobs');

    const doc = {
        hidden: false,
        getElementById: (id) => byId[id] || null,
        createElement: (t) => { const e = createEl(t); e.nodeType = 1; return e; },
        querySelector: () => null,
        querySelectorAll: () => [],
        addEventListener: () => {},
        removeEventListener: () => {}
    };

    const requestedUrls = [];
    const buildWs = (page, includeHistory) => ({
        observedAt: '2027-01-01T14:00:00Z',
        workerHealth: {
            telemetryAvailable: true,
            metricsStaleOrOffline: true,
            primary: {
                workerId: 'worker-kali-01', displayName: 'Kali Worker', runtimeRole: 'MEDIA_WORKER',
                observedState: 'STALE', softwareVersion: 'ms08-corrective01', protocolVersion: 1,
                versionCompatible: true, acceptingUploads: false,
                activePackagingJobs: 1, maxPackagingConcurrency: 1, pendingPackagingJobs: 200,
                activeSourceTransfers: 0, activeSourceValidations: 0,
                sourceFreeBytes: 120 * 1073741824, sourceTotalBytes: 500 * 1073741824,
                r2HealthState: 'HEALTHY', dbHealthState: 'HEALTHY', ffmpegReady: true,
                lastHeartbeatAt: '2027-01-01T13:57:00Z', storageAlertActive: false,
                actionableNotice: 'Tín hiệu máy xử lý đang chậm.'
            },
            totalWorkers: 1,
            observedAt: '2027-01-01T14:00:00Z'
        },
        summary: { activeCount: 1, waitingCount: 200, needsAttentionCount: 0, recentCompletedCount: 0, historyCount: 7, hasActiveWork: true, countsExact: true },
        items: [
            {
                operationId: 'JOB:stale-1', operationType: 'PACKAGING_JOB', sourceAction: 'INITIAL_ATTACH',
                titleName: 'Kiếm Lai', entryTitle: 'Tập 9', episodeNumber: 9,
                episodePublicationStatus: 'DRAFT', episodePublicationLabel: 'Bản nháp',
                packagingJobId: 'stale-1', requestedRenditions: ['2160p'], originalFilename: 'Ep9.mp4',
                operatorStatusCode: 'PROCESSING_UNCONFIRMED', operatorStatusLabel: 'Chờ máy xử lý', statusTone: 'warning',
                statusExplanation: 'Không thể xác nhận đang chạy — tín hiệu máy xử lý chậm/ngoại tuyến (Đang mã hóa, tiến độ ghi nhận lần cuối).',
                progressPercent: 64, etaSeconds: null, activityUnconfirmed: true,
                actions: { primaryAction: 'OPEN_EPISODE', episodeAdminUrl: '/admin/screen/titles/t1/entries/e9', canCancelJob: true },
                diagnostics: { rawJobStatus: 'LEASED', progressPhase: 'ENCODING_VIDEO', attemptCount: 1, maxAttempts: 3, createdAt: '2027-01-01T13:40:00Z' },
                createdAt: '2027-01-01T13:40:00Z', updatedAt: '2027-01-01T13:57:00Z'
            }
        ],
        history: includeHistory ? [
            {
                operationId: 'INT:hist-1', operationType: 'INTAKE', sourceAction: 'INITIAL_ATTACH',
                titleName: 'Kiếm Lai', entryTitle: 'Tập 1', episodeNumber: 1,
                operatorStatusCode: 'COMPLETED', operatorStatusLabel: 'Đã hoàn tất', statusTone: 'neutral',
                statusExplanation: 'Đã chuyển sang đóng gói.',
                actions: { primaryAction: 'OPEN_EPISODE', episodeAdminUrl: '/admin/screen/titles/t1/entries/e1' },
                diagnostics: { rawIntakeStatus: 'PACKAGING_JOB_CREATED', createdAt: '2027-01-01T12:00:00Z' },
                createdAt: '2027-01-01T12:00:00Z', completedAt: '2027-01-01T12:10:00Z'
            }
        ] : [],
        page, size: 20, totalElements: 201, totalPages: 11, paginationBounded: true,
        reachableElements: 200, reachablePages: 10, searchBounded: false,
        historyLoaded: includeHistory,
        scopeNotice: 'Đang duyệt tối đa 200/201 thao tác gần nhất trong cửa sổ hàng đợi — hãy dùng bộ lọc trạng thái hoặc tìm kiếm để xem các thao tác cũ hơn.',
        statusFilter: 'ALL', searchQuery: ''
    });

    const fetchMock = async (url) => {
        requestedUrls.push(url);
        const includeHistory = !url.includes('includeHistory=false');
        const pageMatch = url.match(/page=(\d+)/);
        const page = pageMatch ? Number(pageMatch[1]) : 0;
        return { ok: true, status: 200, text: async () => JSON.stringify(buildWs(page, includeHistory)) };
    };

    const ctrl = opsUi.initMediaOperationsQueue(doc, {
        fetch: fetchMock,
        HlsProgressUi: progressUi,
        setTimeout: () => 1,
        clearTimeout: () => {}
    });
    await new Promise((r) => setTimeout(r, 15));

    // 1. P1-A: Page 0 of 201 bounded to 200 (10 reachable pages) -> Next MUST stay enabled on page 0 and show truthful 1/10 + scopeNotice!
    assert.equal(byId.opsNextPageBtn.disabled, false, 'Page 0 must allow navigating to reachable pages 1..9 even when paginationBounded=true');
    assert.match(byId.opsPageSummary.textContent, /Trang 1\/10 · 200\/201 tác vụ/);
    assert.equal(byId.opsScopeNotice.hidden, false);
    assert.match(byId.opsScopeNotice.textContent, /200\/201/);

    // At the last reachable page (page 9 = Trang 10/10), Next disables cleanly (no empty unreachable page 11!)
    ctrl.state.page = 9;
    await ctrl.loadWorkspace({ isPoll: false });
    assert.equal(byId.opsNextPageBtn.disabled, true, 'At page 9 (10/10 reachable), Next must disable cleanly');
    assert.match(byId.opsPageSummary.textContent, /Trang 10\/10/);

    // 2. P2-A: activityUnconfirmed renders "64% (ghi nhận lần cuối)" + unconfirmed diagnostic cue without live ETA!
    const flattenText = (node) => {
        if (!node) return '';
        return (node.textContent || '') + ' ' + (node.children || []).map(flattenText).join(' ');
    };
    const cardText = flattenText(byId.opsUnifiedList.children[0]);
    assert.match(cardText, /64% \(ghi nhận lần cuối\)/);
    assert.match(cardText, /Ghi nhận gần nhất:/);
    assert.match(cardText, /Chưa thể xác nhận đang chạy/);

    // 3. P2-B: Background poll with history collapsed sends includeHistory=false and preserves historyCount header!
    ctrl.state.page = 0;
    await ctrl.loadWorkspace({ isPoll: true });
    assert.ok(requestedUrls[requestedUrls.length - 1].includes('includeHistory=false'),
        'Collapsed history on background poll must request includeHistory=false');
    assert.equal(byId.opsHistorySection.hidden, false);
    assert.equal(byId.opsHistorySummary.textContent, 'Lịch sử gần đây (7)');

    // Expanding history triggers 1 bounded on-demand fetch WITH history!
    const beforeExpandCount = requestedUrls.length;
    byId.opsHistorySection.open = true;
    byId.opsHistorySection.dispatchEvent('toggle');
    await new Promise((r) => setTimeout(r, 15));
    assert.equal(requestedUrls.length, beforeExpandCount + 1);
    assert.ok(!requestedUrls[requestedUrls.length - 1].includes('includeHistory=false'),
        'Expanding history must fetch full bounded history');
    assert.equal(byId.opsHistoryList.children.length, 1);
    ctrl.destroy();
});

test('UPLOAD03-4A Distilled Hàng đợi UI: renders 4-column grid, hides redundant polling/healthy worker metadata inline, and moves filename + timestamps into Chi tiết kỹ thuật', () => {
    const ids = [
        'mediaOperationsRoot', 'opsAlert', 'opsWorkerBadge', 'opsWorkerMeta', 'opsWorkerDisk',
        'opsWorkerObserved', 'opsWorkerNotice', 'opsWorkerDetails', 'opsWhLoadState', 'opsWhIdentity',
        'opsWhHeartbeat', 'opsWhVersion', 'opsWhWorkload', 'opsWhStorage', 'opsWhReadiness',
        'opsActiveCount', 'opsWaitingCount', 'opsFailedCount', 'opsCompletedCount',
        'opsStorageBadge', 'opsStorageMeta', 'opsPollingNote', 'opsScopeNotice',
        'opsUnifiedList', 'opsHistorySection', 'opsHistorySummary', 'opsHistoryList',
        'opsPageSummary', 'opsPrevPageBtn', 'opsNextPageBtn', 'opsRefreshBtn',
        'opsSearchForm', 'opsSearchInput', 'opsInitialWorkspace'
    ];
    const byId = {};
    ids.forEach((id) => {
        const el = createEl(id === 'opsWorkerDetails' || id === 'opsHistorySection' ? 'details' : 'div', id);
        el.nodeType = 1;
        el.open = false;
        byId[id] = el;
    });
    byId.mediaOperationsRoot.setAttribute('data-workspace-api', '/admin/screen/media-operations/api/workspace');
    byId.opsInitialWorkspace.textContent = JSON.stringify({
        observedAt: '2027-01-01T14:00:00Z',
        workerHealth: {
            telemetryAvailable: true,
            metricsStaleOrOffline: false,
            primary: {
                workerId: 'worker-kali-01', displayName: 'Kali Worker', runtimeRole: 'MEDIA_WORKER',
                observedState: 'ONLINE_BUSY', softwareVersion: 'ms08', protocolVersion: 1,
                versionCompatible: true, acceptingUploads: true,
                activePackagingJobs: 1, maxPackagingConcurrency: 1, pendingPackagingJobs: 0,
                activeSourceTransfers: 0, activeSourceValidations: 0,
                sourceFreeBytes: 120 * 1073741824, sourceTotalBytes: 500 * 1073741824,
                r2HealthState: 'HEALTHY', dbHealthState: 'HEALTHY', ffmpegReady: true,
                lastHeartbeatAt: '2027-01-01T13:59:50Z', storageAlertActive: false, actionableNotice: null
            }
        },
        summary: { activeCount: 1, waitingCount: 0, needsAttentionCount: 0, recentCompletedCount: 1, historyCount: 0, hasActiveWork: true, countsExact: true },
        items: [
            {
                operationId: 'JOB:j-distill', operationType: 'PACKAGING_JOB', sourceAction: 'INITIAL_ATTACH',
                titleName: 'Kiếm Lai', entryTitle: 'Tập 5', episodeNumber: 5,
                episodePublicationStatus: 'DRAFT', episodePublicationLabel: 'Bản nháp',
                packagingJobId: 'j-distill', requestedRenditions: ['2160p', '1080p'],
                originalFilename: 'Very_Long_Source_Filename_Kiem_Lai_Tap5_Master_4K.mp4',
                operatorStatusCode: 'PROCESSING', operatorStatusLabel: 'Đang xử lý', statusTone: 'active',
                statusExplanation: 'Đang mã hóa', progressPercent: 55, etaSeconds: 300,
                actions: { primaryAction: 'OPEN_EPISODE', episodeAdminUrl: '/admin/screen/titles/t1/entries/e5', canCancelJob: true },
                diagnostics: { rawJobStatus: 'LEASED', progressPhase: 'ENCODING_VIDEO', attemptCount: 1, maxAttempts: 3, createdAt: '2027-01-01T13:50:00Z' },
                createdAt: '2027-01-01T13:50:00Z', updatedAt: '2027-01-01T13:59:00Z'
            }
        ],
        history: [],
        page: 0, size: 20, totalElements: 1, totalPages: 1, paginationBounded: false, statusFilter: 'ALL', searchQuery: ''
    });

    const doc = {
        hidden: false,
        getElementById: (id) => byId[id] || null,
        createElement: (t) => { const e = createEl(t); e.nodeType = 1; return e; },
        querySelector: () => null,
        querySelectorAll: () => [],
        addEventListener: () => {},
        removeEventListener: () => {}
    };

    const ctrl = opsUi.initMediaOperationsQueue(doc, {
        fetch: async () => ({ ok: true, status: 200, text: async () => '{}' }),
        HlsProgressUi: progressUi,
        setTimeout: () => 1,
        clearTimeout: () => {}
    });

    // Healthy worker keeps verbose inline metadata hidden (remains inside Chi tiết kỹ thuật)
    assert.equal(byId.opsWorkerMeta.hidden, true);
    assert.equal(byId.opsWorkerDisk.hidden, true);
    assert.equal(byId.opsWorkerObserved.hidden, true);
    assert.equal(byId.opsStorageBadge.hidden, true);
    assert.equal(byId.opsPollingNote.hidden, true, 'Normal active polling note stays hidden in unified mode');

    // Operation row has 4 grid columns (Episode | Quality | Status | Actions) + collapsed Chi tiết kỹ thuật
    const article = byId.opsUnifiedList.children[0];
    const grid = article.children[0];
    const details = article.children[1];
    assert.equal(grid.children.length, 4, 'Unified row must use distilled 4-column grid');
    const flattenText = (n) => (n.textContent || '') + ' ' + (n.children || []).map(flattenText).join(' ');
    const mainRowText = flattenText(grid);
    const detailsText = flattenText(details);
    assert.doesNotMatch(mainRowText, /Very_Long_Source_Filename/, 'Long filename must be moved out of main row');
    assert.doesNotMatch(mainRowText, /Lần 1\/3/, 'Retry count must be moved out of main row');
    assert.match(detailsText, /Very_Long_Source_Filename/, 'Filename must remain inspectable in Chi tiết kỹ thuật');
    assert.match(detailsText, /Lần 1\/3/, 'Attempt metadata must remain inspectable in Chi tiết kỹ thuật');
    ctrl.destroy();
});
